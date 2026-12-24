//! Hardcover (hardcover.app), where people keep track of the books they read. Books linked to it get
//! their status and progress there as they're listened to.

use crate::library::{BookLibrary, LibraryError};
use crate::servers::{agent, text};
use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Value};
use std::sync::Mutex;
use ureq::Agent;

const ADDRESS: &str = "https://api.hardcover.app/v1/graphql";

/// Hardcover's numbers for where a book is on someone's shelves.
const READING: i64 = 2;
const READ: i64 = 3;
/// Its number for audiobook editions.
const AUDIOBOOK: i64 = 2;

#[derive(Debug, Clone, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum HardcoverError {
    #[error("Hardcover didn't accept the API key. Copy it again, or make a new one on Hardcover's website.")]
    BadKey,
    #[error("Can't reach Hardcover.")]
    Unreachable { detail: String },
    #[error("Hardcover is getting too many requests. Try again in a minute.")]
    TooMany,
    #[error("Hardcover refused the request.")]
    Refused { detail: String },
    #[error("Talewind's library couldn't be updated.")]
    Library { detail: String },
}

type Result<T> = std::result::Result<T, HardcoverError>;

impl From<LibraryError> for HardcoverError {
    fn from(e: LibraryError) -> Self {
        HardcoverError::Library { detail: e.to_string() }
    }
}

impl From<rusqlite::Error> for HardcoverError {
    fn from(e: rusqlite::Error) -> Self {
        HardcoverError::Library { detail: e.to_string() }
    }
}

/// A book on Hardcover.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct HardcoverBook {
    pub id: i64,
    pub title: String,
    pub author: Option<String>,
    pub cover_url: Option<String>,
}

pub(crate) fn prepare(c: &Connection) -> rusqlite::Result<()> {
    c.execute_batch(
        "CREATE TABLE IF NOT EXISTS hardcover_links (
           book_id INTEGER PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE,
           hardcover_id INTEGER NOT NULL,
           title TEXT NOT NULL,
           author TEXT,
           sent_status INTEGER NOT NULL DEFAULT 0,
           sent_percent INTEGER NOT NULL DEFAULT 0
         );",
    )
}

/// A linked book with something to tell Hardcover.
struct News {
    book: i64,
    hardcover: i64,
    status: i64,
    percent: i64,
    sent_status: i64,
    sent_percent: i64,
}

#[uniffi::export]
impl BookLibrary {
    /// The book on Hardcover that this one is linked to.
    pub fn hardcover_link(&self, book: i64) -> std::result::Result<Option<HardcoverBook>, LibraryError> {
        Ok(self
            .conn()
            .query_row("SELECT hardcover_id, title, author FROM hardcover_links WHERE book_id = ?1", [book], |r| {
                Ok(HardcoverBook { id: r.get(0)?, title: r.get(1)?, author: r.get(2)?, cover_url: None })
            })
            .optional()?)
    }

    /// Links a book to one on Hardcover, or to none. What's on Hardcover stays there.
    pub fn link_hardcover(&self, book: i64, to: Option<HardcoverBook>) -> std::result::Result<(), LibraryError> {
        let mut c = self.conn();
        let tx = c.transaction()?;
        tx.execute("DELETE FROM hardcover_links WHERE book_id = ?1", [book])?;
        if let Some(h) = to {
            tx.execute("INSERT INTO hardcover_links (book_id, hardcover_id, title, author) VALUES (?1, ?2, ?3, ?4)", params![book, h.id, h.title, h.author])?;
        }
        tx.commit()?;
        Ok(())
    }

    /// For another account, which hasn't heard about any of the books.
    pub fn forget_sent_to_hardcover(&self) -> std::result::Result<(), LibraryError> {
        self.conn().execute("UPDATE hardcover_links SET sent_status = 0, sent_percent = 0", [])?;
        Ok(())
    }
}

impl BookLibrary {
    /// A finished book has no more news: hearing it again doesn't take it off the shelf of read books.
    fn hardcover_news(&self) -> Result<Vec<News>> {
        let c = self.conn();
        let mut s = c.prepare(
            "SELECT * FROM (
               SELECT l.book_id, l.hardcover_id, b.finished,
                      CASE WHEN b.duration > 0 THEN MIN(CAST(b.position * 100 / b.duration AS INTEGER), 100) ELSE 0 END AS percent,
                      l.sent_status, l.sent_percent
               FROM hardcover_links l JOIN books b ON b.id = l.book_id)
             WHERE sent_status < 3 AND (finished OR percent >= 1 AND (sent_status < 2 OR percent > sent_percent))",
        )?;
        let news = s
            .query_map([], |r| {
                let status = if r.get(2)? { READ } else { READING };
                Ok(News { book: r.get(0)?, hardcover: r.get(1)?, status, percent: r.get(3)?, sent_status: r.get(4)?, sent_percent: r.get(5)? })
            })?
            .collect::<rusqlite::Result<_>>()?;
        Ok(news)
    }

    fn sent_to_hardcover(&self, n: &News, status: i64, percent: i64) -> Result<()> {
        // It may have been linked to another book in the meantime.
        self.conn().execute(
            "UPDATE hardcover_links SET sent_status = ?3, sent_percent = ?4 WHERE book_id = ?1 AND hardcover_id = ?2",
            params![n.book, n.hardcover, status, percent],
        )?;
        Ok(())
    }
}

/// Someone's Hardcover account. Calls block, so not on the main thread.
#[derive(uniffi::Object)]
pub struct HardcoverClient {
    agent: Agent,
    address: String,
    key: String,
    user: Mutex<Option<i64>>,
}

#[uniffi::export]
impl HardcoverClient {
    /// `address` is only for tests.
    #[uniffi::constructor]
    pub fn new(key: String, address: Option<String>) -> Self {
        let key = key.trim();
        // Hardcover's site used to show keys with the scheme in front.
        let bare = match key.split_once(char::is_whitespace) {
            Some((scheme, rest)) if scheme.eq_ignore_ascii_case("bearer") => rest.trim(),
            _ => key,
        };
        Self { agent: agent(), address: address.unwrap_or_else(|| ADDRESS.into()), key: bare.into(), user: Mutex::default() }
    }

    /// The account's name. Shows that the key works.
    pub fn username(&self) -> Result<String> {
        let v = self.ask("query Me { me { id username } }", json!({}))?;
        let me = &v["me"][0];
        *self.user.lock().unwrap() = me["id"].as_i64();
        text(&me["username"]).ok_or(HardcoverError::BadKey)
    }

    pub fn search(&self, query: String) -> Result<Vec<HardcoverBook>> {
        let v = self.ask(
            "query Find($query: String!) { search(query: $query, query_type: \"book\", per_page: 15, page: 1) { results } }",
            json!({ "query": query }),
        )?;
        let book = |d: &Value| {
            Some(HardcoverBook {
                id: d["id"].as_i64().or_else(|| d["id"].as_str()?.parse().ok())?,
                title: text(&d["title"])?,
                author: text(&d["author_names"][0]),
                cover_url: text(&d["image"]["url"]).filter(|u| u.starts_with("https://")),
            })
        };
        Ok(v["search"]["results"]["hits"].as_array().into_iter().flatten().filter_map(|h| book(&h["document"])).collect())
    }

    /// Tells Hardcover what's new about the linked books.
    pub fn send_news(&self, library: &BookLibrary) -> Result<()> {
        let mut problem = None;
        for n in library.hardcover_news()? {
            match self.send(library, &n) {
                // Only this book: it may have been taken off Hardcover.
                Err(e @ HardcoverError::Refused { .. }) => problem = Some(e),
                other => other?,
            }
        }
        problem.map_or(Ok(()), Err)
    }
}

impl HardcoverClient {
    fn send(&self, library: &BookLibrary, n: &News) -> Result<()> {
        let user = self.user()?;
        let v = self.ask(
            "query Entry($user: Int!, $book: Int!) {
               user_books(where: {user_id: {_eq: $user}, book_id: {_eq: $book}}) { id status_id }
               books_by_pk(id: $book) {
                 editions(where: {reading_format_id: {_eq: 2}, audio_seconds: {_gt: 0}}, order_by: {users_count: desc}, limit: 1) { id }
               }
             }",
            json!({ "user": user, "book": n.hardcover }),
        )?;
        let entry = &v["user_books"][0];
        let there = entry["status_id"].as_i64();
        if there == Some(READ) && n.status == READING {
            // Read before, and marked so by the person: that stays.
            return library.sent_to_hardcover(n, READ, 100);
        }
        if n.sent_status < n.status && there != Some(n.status) {
            let mut object = json!({ "book_id": n.hardcover, "status_id": n.status });
            // By itself Hardcover adds a printed edition, which counts pages.
            if let (None, Some(edition)) = (there, v["books_by_pk"]["editions"][0]["id"].as_i64()) {
                object["edition_id"] = edition.into();
            }
            let done = self.ask("mutation Shelve($object: UserBookCreateInput!) { insert_user_book(object: $object) { id } }", json!({ "object": object }))?;
            if done["insert_user_book"]["id"].is_null() {
                return Err(HardcoverError::Refused { detail: "book not added".into() });
            }
        }
        library.sent_to_hardcover(n, n.status, n.sent_percent)?;
        if n.status == READING {
            self.send_progress(user, n)?;
            library.sent_to_hardcover(n, READING, n.percent)?;
        }
        Ok(())
    }

    /// As a share of the edition there, which can be a longer or shorter recording, or a printed book.
    fn send_progress(&self, user: i64, n: &News) -> Result<()> {
        let v = self.ask(
            "query Reading($user: Int!, $book: Int!) {
               user_books(where: {user_id: {_eq: $user}, book_id: {_eq: $book}}) {
                 user_book_reads(where: {finished_at: {_is_null: true}}, order_by: {id: desc}, limit: 1) {
                   id progress_pages progress_seconds edition { pages audio_seconds reading_format_id }
                 }
               }
             }",
            json!({ "user": user, "book": n.hardcover }),
        )?;
        let read = &v["user_books"][0]["user_book_reads"][0];
        let edition = &read["edition"];
        let (field, length) = if edition["reading_format_id"].as_i64() == Some(AUDIOBOOK) { ("progress_seconds", "audio_seconds") } else { ("progress_pages", "pages") };
        let (Some(id), Some(whole)) = (read["id"].as_i64(), edition[length].as_i64()) else { return Ok(()) };
        let now = whole * n.percent / 100;
        // Someone who reads along in print may be further there.
        if now <= read[field].as_i64().unwrap_or(0) {
            return Ok(());
        }
        let done = self.ask(
            "mutation Progress($id: Int!, $object: DatesReadInput!) { update_user_book_read(id: $id, object: $object) { error } }",
            json!({ "id": id, "object": { field: now } }),
        )?;
        match text(&done["update_user_book_read"]["error"]) {
            Some(detail) => Err(HardcoverError::Refused { detail }),
            None => Ok(()),
        }
    }

    fn user(&self) -> Result<i64> {
        if self.user.lock().unwrap().is_none() {
            self.username()?;
        }
        self.user.lock().unwrap().ok_or(HardcoverError::BadKey)
    }

    fn ask(&self, query: &str, variables: Value) -> Result<Value> {
        // A key with a line break in it can't be sent at all.
        if self.key.is_empty() || !self.key.bytes().all(|b| b.is_ascii_graphic()) {
            return Err(HardcoverError::BadKey);
        }
        let unreachable = |e: ureq::Error| HardcoverError::Unreachable { detail: e.to_string() };
        let body = json!({ "query": query, "variables": variables }).to_string();
        let mut res = self
            .agent
            .post(&self.address)
            .header("Content-Type", "application/json")
            .header("Authorization", format!("Bearer {}", self.key))
            .send(body)
            .map_err(unreachable)?;
        let status = res.status().as_u16();
        let answer: Value = serde_json::from_str(&res.body_mut().read_to_string().map_err(unreachable)?).unwrap_or(Value::Null);
        match status {
            200..=299 => {}
            401 | 403 => return Err(HardcoverError::BadKey),
            429 => return Err(HardcoverError::TooMany),
            500.. => return Err(HardcoverError::Unreachable { detail: status.to_string() }),
            _ => return Err(HardcoverError::Refused { detail: status.to_string() }),
        }
        if let Some(e) = answer["errors"].get(0) {
            let detail = text(&e["message"]).unwrap_or_default();
            let about_key = ["jwt", "token", "unauthorized", "authorization"].iter().any(|w| detail.to_lowercase().contains(w));
            return Err(if about_key { HardcoverError::BadKey } else { HardcoverError::Refused { detail } });
        }
        if answer["data"].is_null() {
            return Err(HardcoverError::Refused { detail: "no data".into() });
        }
        Ok(answer["data"].clone())
    }
}

/// What to look for on Hardcover: the title without what file names add, and the author.
#[uniffi::export]
pub fn hardcover_query(title: String, author: Option<String>) -> String {
    let mut depth = 0;
    let bare: String = title
        .chars()
        .filter(|c| {
            match c {
                '(' | '[' => depth += 1,
                ')' | ']' => depth -= 1,
                _ => return depth <= 0,
            }
            false
        })
        .collect();
    // "03 - Title" and "3. Title", but not "1984" or "2001: A Space Odyssey".
    let rest = bare.trim().trim_start_matches(|c: char| c.is_ascii_digit());
    let numbered = rest.len() < bare.trim().len() && [" - ", ". ", "- "].iter().any(|s| rest.starts_with(s));
    let clean = if numbered { rest.trim_start_matches([' ', '-', '.']) } else { bare.trim() };
    let clean = clean.split_whitespace().collect::<Vec<_>>().join(" ");
    [if clean.is_empty() { title.trim() } else { &clean }, author.as_deref().unwrap_or_default().trim()].join(" ").trim().to_owned()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{BufRead, BufReader, Read, Write};
    use std::sync::Arc;

    /// A stand-in for Hardcover with one shelf.
    #[derive(Default)]
    struct Fake {
        status: Option<i64>,
        seconds: i64,
        printed: bool,
        asked: Vec<Value>,
    }

    impl Fake {
        fn answer(&mut self, body: &Value) -> Value {
            let (q, v) = (body["query"].as_str().unwrap(), &body["variables"]);
            self.asked.push(body.clone());
            if q.starts_with("query Me") {
                json!({ "me": [{ "id": 7, "username": "listener" }] })
            } else if q.starts_with("query Find") {
                json!({ "search": { "results": { "hits": [
                    { "document": { "id": "42", "title": "A Book", "author_names": ["Someone"], "image": { "url": "https://x/c.jpg" } } },
                    { "document": { "id": 43, "title": "Another", "author_names": [], "image": null } }] } } })
            } else if q.starts_with("query Entry") {
                let entries: Vec<_> = self.status.iter().map(|s| json!({ "id": 1, "status_id": s })).collect();
                json!({ "user_books": entries, "books_by_pk": { "editions": [{ "id": 99 }] } })
            } else if q.starts_with("mutation Shelve") {
                self.status = v["object"]["status_id"].as_i64();
                json!({ "insert_user_book": { "id": 1 } })
            } else if q.starts_with("query Reading") {
                let edition = if self.printed { json!({ "pages": 200, "audio_seconds": null, "reading_format_id": 1 }) } else { json!({ "pages": null, "audio_seconds": 2000, "reading_format_id": 2 }) };
                json!({ "user_books": [{ "user_book_reads": [{ "id": 5, "progress_pages": null, "progress_seconds": self.seconds, "edition": edition }] }] })
            } else {
                self.seconds = v["object"]["progress_seconds"].as_i64().unwrap_or(self.seconds);
                json!({ "update_user_book_read": { "error": null } })
            }
        }

        fn count(&self, start: &str) -> usize {
            self.asked.iter().filter(|b| b["query"].as_str().unwrap().starts_with(start)).count()
        }
    }

    fn serve(fake: Fake) -> (HardcoverClient, Arc<Mutex<Fake>>) {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap());
        let fake = Arc::new(Mutex::new(fake));
        let shared = fake.clone();
        std::thread::spawn(move || {
            for stream in listener.incoming() {
                let mut stream = stream.unwrap();
                let mut r = BufReader::new(stream.try_clone().unwrap());
                let (mut length, mut allowed) = (0, false);
                loop {
                    let mut h = String::new();
                    r.read_line(&mut h).unwrap();
                    let h = h.trim().to_lowercase();
                    if h.is_empty() { break }
                    if let Some(n) = h.strip_prefix("content-length: ") { length = n.parse().unwrap() }
                    allowed |= h == "authorization: bearer good";
                }
                let mut body = vec![0; length];
                r.read_exact(&mut body).unwrap();
                let (status, reply) = if allowed { (200, json!({ "data": shared.lock().unwrap().answer(&serde_json::from_slice(&body).unwrap()) })) } else { (401, json!({})) };
                let reply = reply.to_string();
                write!(stream, "HTTP/1.1 {status} X\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{reply}", reply.len()).unwrap();
            }
        });
        (HardcoverClient::new(" Bearer good\n".into(), Some(url)), fake)
    }

    /// One look at the stand-in: locking it twice in a statement would wait forever.
    fn seen<T>(f: &Mutex<Fake>, look: impl Fn(&Fake) -> T) -> T {
        look(&f.lock().unwrap())
    }

    fn linked() -> (BookLibrary, i64) {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let id = l.add_book("A Book".into(), None, "a".into(), 1000.0).unwrap().id;
        l.link_hardcover(id, Some(HardcoverBook { id: 42, title: "A Book".into(), author: None, cover_url: None })).unwrap();
        (l, id)
    }

    #[test]
    fn checks_the_key_and_searches() {
        let (c, _) = serve(Fake::default());
        assert_eq!(c.username().unwrap(), "listener");
        let found = c.search("a book".into()).unwrap();
        assert_eq!((found[0].id, found[0].author.as_deref(), found[1].id, &found[1].author), (42, Some("Someone"), 43, &None));
        for key in ["bad", "", "two\nlines"] {
            assert!(matches!(HardcoverClient::new(key.into(), Some(c.address.clone())).username(), Err(HardcoverError::BadKey)));
        }
    }

    #[test]
    fn sends_a_book_from_start_to_finish() {
        let ((c, f), (l, id)) = (serve(Fake::default()), linked());
        c.send_news(&l).unwrap();
        assert!(f.lock().unwrap().asked.is_empty()); // not started
        l.save_position(id, 105.0, 1000.0, 1).unwrap();
        c.send_news(&l).unwrap();
        assert_eq!(seen(&f, |f| (f.status, f.seconds)), (Some(READING), 200));
        let shelved = f.lock().unwrap().asked.iter().find(|b| b["query"].as_str().unwrap().starts_with("mutation Shelve")).unwrap()["variables"]["object"].clone();
        assert_eq!(shelved, json!({ "book_id": 42, "status_id": 2, "edition_id": 99 }));
        let before = f.lock().unwrap().asked.len();
        l.save_position(id, 109.0, 1000.0, 2).unwrap();
        c.send_news(&l).unwrap();
        assert_eq!(f.lock().unwrap().asked.len(), before); // the same percent
        l.save_position(id, 50.0, 1000.0, 3).unwrap();
        c.send_news(&l).unwrap();
        l.save_position(id, 500.0, 1000.0, 4).unwrap();
        c.send_news(&l).unwrap();
        assert_eq!(seen(&f, |f| (f.seconds, f.count("mutation Shelve"))), (1000, 1));
        l.save_position(id, 1000.0, 1000.0, 5).unwrap();
        c.send_news(&l).unwrap();
        assert_eq!(f.lock().unwrap().status, Some(READ));
        // Heard again: nothing changes there.
        l.save_position(id, 100.0, 1000.0, 6).unwrap();
        c.send_news(&l).unwrap();
        assert_eq!(f.lock().unwrap().status, Some(READ));
    }

    #[test]
    fn leaves_what_is_further_or_read_there() {
        let ((c, f), (l, id)) = (serve(Fake { status: Some(READ), ..Fake::default() }), linked());
        l.save_position(id, 100.0, 1000.0, 1).unwrap();
        c.send_news(&l).unwrap();
        assert_eq!(seen(&f, |f| (f.status, f.count("mutation"))), (Some(READ), 0));
        let ((c, f), (l, id)) = (serve(Fake { status: Some(READING), seconds: 1500, ..Fake::default() }), linked());
        l.save_position(id, 100.0, 1000.0, 1).unwrap();
        c.send_news(&l).unwrap();
        assert_eq!(seen(&f, |f| (f.seconds, f.count("mutation"))), (1500, 0));
    }

    #[test]
    fn counts_pages_for_a_printed_edition() {
        let ((c, f), (l, id)) = (serve(Fake { status: Some(READING), printed: true, ..Fake::default() }), linked());
        l.save_position(id, 250.0, 1000.0, 1).unwrap();
        c.send_news(&l).unwrap();
        assert_eq!(f.lock().unwrap().asked.last().unwrap()["variables"]["object"], json!({ "progress_pages": 50 }));
    }

    #[test]
    fn links_can_change_and_go_with_the_book() {
        let (l, id) = linked();
        assert_eq!(l.hardcover_link(id).unwrap().unwrap().id, 42);
        l.link_hardcover(id, None).unwrap();
        assert_eq!(l.hardcover_link(id).unwrap(), None);
        let (l, id) = linked();
        l.delete_book(id).unwrap();
        assert_eq!(l.hardcover_link(id).unwrap(), None);
    }

    #[test]
    fn looks_for_the_plain_title() {
        let q = |t: &str| hardcover_query(t.into(), Some("Someone".into()));
        assert_eq!(q("03 - The Title (Unabridged)"), "The Title Someone");
        assert_eq!(q("3. The  Title [128k]"), "The Title Someone");
        assert_eq!(q("1984"), "1984 Someone");
        assert_eq!(q("2001: A Space Odyssey"), "2001: A Space Odyssey Someone");
        assert_eq!(hardcover_query("(Untitled)".into(), None), "(Untitled)");
    }
}
