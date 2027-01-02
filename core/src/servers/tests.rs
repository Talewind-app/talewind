use super::*;
use serde_json::json;
use std::collections::HashMap;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::TcpListener;

/// A stand-in server with Audiobookshelf's answers and its rules for tokens and progress.
#[derive(Default)]
struct Fake {
    /// Refresh tokens handed out so far; only the latest works.
    rotation: u32,
    progress: HashMap<String, Value>,
    requests: Vec<String>,
    legacy: bool,
    /// Turns away requests without a service token, as Cloudflare Access does.
    gated: bool,
    /// Somebody else's server.
    stranger: bool,
}

fn jwt(kind: &str, n: u32, exp: i64) -> String {
    format!("h.{}.{kind}{n}", URL_SAFE_NO_PAD.encode(json!({ "exp": exp }).to_string()))
}

impl Fake {
    fn access(&self) -> String {
        jwt("access", self.rotation, now_secs() + 3600)
    }

    fn answer(&mut self, method: &str, path: &str, headers: &HashMap<String, String>, body: Value) -> (u16, Value) {
        self.requests.push(format!("{method} {path}"));
        if self.stranger && headers.contains_key("x-refresh-token") {
            return (401, Value::Null);
        }
        let route = path.split('?').next().unwrap();
        if self.gated && headers.get("cf-access-client-id").map(String::as_str) != Some("id.access") {
            return (403, json!("Forbidden. You don't have permission to view this. Cloudflare Access"));
        }
        match (method, route) {
            ("GET", "/status") => return (200, json!({ "isInit": true, "authMethods": ["local"] })),
            ("POST", "/login") => {
                if body["password"] != "right" {
                    return (401, Value::Null);
                }
                let mut user = json!({ "id": "u1", "username": "reader", "token": "permanent" });
                if !self.legacy {
                    assert_eq!(headers["x-return-tokens"], "true");
                    user["accessToken"] = json!(self.access());
                    user["refreshToken"] = json!(format!("refresh{}", self.rotation));
                }
                return (200, json!({ "user": user }));
            }
            ("POST", "/auth/refresh") => {
                if headers.get("x-refresh-token") != Some(&format!("refresh{}", self.rotation)) {
                    return (401, Value::Null);
                }
                self.rotation += 1;
                return (200, json!({ "user": { "accessToken": self.access(), "refreshToken": format!("refresh{}", self.rotation) } }));
            }
            _ => {}
        }
        let suffix = format!(".access{}", self.rotation);
        let auth = headers.get("authorization").cloned().unwrap_or_default();
        if !(auth.ends_with(&suffix) || (self.legacy && auth == "Bearer permanent")) {
            return (401, Value::Null);
        }
        let book = json!({ "id": "b1", "mediaType": "book", "media": { "duration": 100.0, "metadata": { "title": "Dune", "authorName": "Frank Herbert", "seriesName": "Dune #1" } } });
        let ebook = json!({ "id": "e1", "mediaType": "book", "media": { "duration": 0, "metadata": { "title": "Ebook" } } });
        match (method, route) {
            ("GET", "/api/me") => (200, json!({ "id": if self.stranger { "u2" } else { "u1" }, "mediaProgress": [
                { "libraryItemId": "p1", "isFinished": true }, { "libraryItemId": "p2", "isFinished": false }] })),
            ("GET", "/api/libraries") => (200, json!({ "libraries": [
                { "id": "l1", "name": "Books", "mediaType": "book" }, { "id": "l2", "name": "Pods", "mediaType": "podcast" }] })),
            // "au 1" and "s1" in base64.
            ("GET", "/api/libraries/l1/items") if path.contains("filter=authors.YXUgMQ%3D%3D&") => (200, json!({ "results": [book], "total": 1 })),
            ("GET", "/api/libraries/l1/items") if path.contains("sort=sequence&filter=series.czE%3D&") => {
                let part = |id: &str, n: Value| json!({ "id": id, "mediaType": "book", "media": { "duration": 9,
                    "metadata": { "title": id, "series": { "id": "s1", "name": "Dune", "sequence": n } } } });
                (200, json!({ "results": [part("p1", json!("1")), part("p2", json!("1.5")), part("p3", Value::Null)], "total": 5 }))
            }
            ("GET", "/api/libraries/l1/items") if path.contains("sort=sequence&filter=series.bG9uZw%3D%3D&") => {
                let part = |id: &str, n: Value| json!({ "id": id, "mediaType": "book", "media": { "duration": 9,
                    "metadata": { "title": id, "series": { "id": "long", "name": "Long", "sequence": n } } } });
                let all = [part("n0", Value::Null), part("n1", json!("1")), part("n1b", json!("1")), part("p1", json!("2")), part("n3", json!("3"))];
                (200, json!({ "results": all, "total": 5 }))
            }
            ("GET", "/api/items/n0") => (200, json!({ "libraryId": "l1", "media": { "metadata": { "series": [{ "id": "long", "name": "Long", "sequence": null }] } } })),
            ("GET", "/api/items/n1") => (200, json!({ "libraryId": "l1", "media": { "metadata": { "series": [{ "id": "long", "name": "Long", "sequence": "1" }] } } })),
            ("GET", "/api/items/n3") => (200, json!({ "libraryId": "l1", "media": { "metadata": { "series": [{ "id": "long", "name": "Long", "sequence": "3" }] } } })),
            ("GET", "/api/libraries/l1/personalized") => (200, json!([
                { "id": "continue-listening", "label": "Continue Listening", "type": "book", "entities": [book] },
                { "id": "continue-series", "label": "Continue Series", "type": "book", "entities": [book, ebook] },
                { "id": "recent-series", "label": "Recent Series", "type": "series", "entities": [{ "id": "s1" }] },
                { "id": "discover", "label": "Discover", "type": "book", "entities": [ebook] }])),
            // "not-started" in base64.
            ("GET", "/api/libraries/l1/items") if path.contains("filter=progress.bm90LXN0YXJ0ZWQ%3D&") => (200, json!({ "results": [book], "total": 1 })),
            ("GET", "/api/libraries/l1/authors") => (200, json!({ "results": [
                { "id": "au 1", "name": "Frank Herbert", "numBooks": 2 }, { "id": "au2", "name": "Gone", "numBooks": 0 }], "total": 3 })),
            ("GET", "/api/libraries/old/authors") => (200, json!({ "authors": [{ "id": "a", "name": "A", "numBooks": 1 }] })),
            ("GET", "/api/libraries/l1/series") => (200, json!({ "results": [
                { "id": "s1", "name": "Dune", "books": [book, ebook] }, { "id": "s2", "name": "Only ebooks", "books": [ebook] }], "total": 2 })),
            ("GET", "/api/libraries/l1/items") => (200, json!({ "results": [book, ebook], "total": 3 })),
            ("GET", "/api/libraries/l1/search") => {
                assert!(path.contains("q=a%2Bb%20%26c"), "{path}");
                (200, json!({ "book": [{ "libraryItem": { "id": "b2", "mediaType": "book",
                    "media": { "duration": 5, "metadata": { "title": "X", "authors": [{ "name": "A" }, { "name": "B" }] } } } }] }))
            }
            ("GET", "/api/items/b1") => (200, json!({ "libraryId": "l1", "media": { "tags": ["Owned"],
                "metadata": { "genres": ["Fantasy"], "series": [{ "id": "s1", "name": "Dune", "sequence": "1" }, { "id": "s2", "name": "Sand", "sequence": null }] }, "tracks": [
                { "ino": "11", "startOffset": 0, "duration": 60.0 }, { "ino": "12", "startOffset": 60.0, "duration": 40.0 }],
                "duration": 100.0, "chapters": [{ "start": 0, "title": "One" }, { "start": 30.5, "title": "" }] }, "libraryFiles": [
                { "ino": "11", "metadata": { "filename": "a.mp3" } }, { "ino": "13", "metadata": { "filename": "Maps.PDF" } }] })),
            ("GET", p) if p.starts_with("/api/me/progress/") => match self.progress.get(&p[17..]) {
                Some(v) => (200, v.clone()),
                None => (404, Value::Null),
            },
            ("PATCH", p) if p.starts_with("/api/me/progress/") => {
                let entry = self.progress.entry(p[17..].to_owned()).or_insert(json!({ "isFinished": false }));
                for (k, v) in body.as_object().unwrap() {
                    entry[k] = v.clone();
                }
                (200, Value::Null)
            }
            _ => (404, Value::Null),
        }
    }
}

fn serve(fake: Fake) -> (String, Arc<Mutex<Fake>>) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    let fake = Arc::new(Mutex::new(fake));
    let shared = fake.clone();
    std::thread::spawn(move || {
        for stream in listener.incoming() {
            let (mut stream, shared) = (stream.unwrap(), shared.clone());
            std::thread::spawn(move || {
                let mut r = BufReader::new(stream.try_clone().unwrap());
                let mut line = String::new();
                r.read_line(&mut line).unwrap();
                let mut first = line.split_whitespace().map(str::to_owned);
                let (Some(method), Some(path)) = (first.next(), first.next()) else { return };
                let mut headers = HashMap::new();
                loop {
                    let mut h = String::new();
                    r.read_line(&mut h).unwrap();
                    let Some((k, v)) = h.trim().split_once(": ") else { break };
                    headers.insert(k.to_ascii_lowercase(), v.to_owned());
                }
                let mut body = vec![0; headers.get("content-length").map_or(0, |l| l.parse().unwrap())];
                r.read_exact(&mut body).unwrap();
                let body = serde_json::from_slice(&body).unwrap_or(Value::Null);
                let (status, answer) = shared.lock().unwrap().answer(&method, &path, &headers, body);
                let text = if answer.is_null() { "OK".to_owned() } else { answer.to_string() };
                write!(stream, "HTTP/1.1 {status} X\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{text}", text.len()).unwrap();
            });
        }
    });
    (url, fake)
}

#[derive(Default)]
struct Saved(Mutex<Vec<ServerSession>>);
impl ServerSessionStore for Saved {
    fn save(&self, session: ServerSession) {
        self.0.lock().unwrap().push(session);
    }
}

fn abs(url: String, user: &str, password: &str) -> Result<ServerSession> {
    server_sign_in(ServerKind::Audiobookshelf, vec![url], user.into(), password.into(), vec![], "device".into())
}

fn sign_in(fake: Fake) -> (ServerClient, Arc<Mutex<Fake>>, Arc<Saved>) {
    let (url, fake) = serve(fake);
    let session = abs(url, "reader", "right").ok().unwrap();
    let saved = Arc::new(Saved::default());
    (ServerClient::new(session.kind.scheme().into(), session, saved.clone()), fake, saved)
}

fn library_with_book() -> (Arc<BookLibrary>, i64) {
    let lib = Arc::new(BookLibrary::open(":memory:".into()).unwrap());
    let id = lib.add_remote_book("abs".into(), "b1".into(), "Dune".into(), None, 100.0).unwrap().id;
    (lib, id)
}

#[test]
fn wrong_password_and_wrong_server() {
    let (url, _) = serve(Fake::default());
    assert!(matches!(abs(url.clone(), "reader", "wrong"), Err(ServerError::BadCredentials)));
    assert!(matches!(abs(format!("{url}/elsewhere"), "reader", "right"), Err(ServerError::WrongServer { .. })));
    assert!(matches!(abs("http://127.0.0.1:1".into(), "a", "b"), Err(ServerError::Unreachable { .. })));
}

#[test]
fn browses_by_author_and_series() {
    let (c, _, _) = sign_in(Fake::default());
    assert!(c.has_series());
    let authors = c.groups("l1".into(), ServerGrouping::Author, 0, 2).unwrap();
    assert_eq!(authors.groups, vec![ServerGroup { id: "au 1".into(), name: "Frank Herbert".into(), books: Some(2) }]);
    assert!(authors.has_more);
    assert!(!c.groups("l1".into(), ServerGrouping::Author, 1, 2).unwrap().has_more);
    let old = c.groups("old".into(), ServerGrouping::Author, 0, 2).unwrap();
    assert_eq!((old.groups.len(), old.has_more), (1, false));
    let books = c.group_items("l1".into(), ServerGrouping::Author, "au 1".into(), 0, 2).unwrap();
    assert_eq!((books.items[0].title.as_str(), books.has_more), ("Dune", false));

    // Ebooks don't count, and a series of only ebooks is left out.
    let series = c.groups("l1".into(), ServerGrouping::Series, 0, 2).unwrap();
    assert_eq!(series.groups, vec![ServerGroup { id: "s1".into(), name: "Dune".into(), books: Some(1) }]);
    let books = c.group_items("l1".into(), ServerGrouping::Series, "s1".into(), 0, 3).unwrap();
    assert!(books.has_more);
    let numbers: Vec<_> = books.items.iter().map(|b| b.series_number.as_deref()).collect();
    assert_eq!(numbers, [Some("1"), Some("1.5"), None]);
}

#[test]
fn finds_unread_books_and_the_series_of_a_book() {
    let (c, _, _) = sign_in(Fake::default());
    assert!(c.has_unread());
    let unread = c.unread("l1".into(), 0, 2).unwrap();
    assert_eq!((unread.items.len(), unread.has_more), (1, false));
    assert_eq!(c.finished().unwrap(), ["p1"]);
    assert_eq!(unread.items[0].series.as_deref(), Some("Dune #1"));
    assert_eq!(c.shelves("l1".into()).unwrap(), vec![ServerShelf { name: "Continue Series".into(), items: unread.items }]);
    let series = c.series_of("b1".into()).unwrap();
    let dune = ServerGroup { id: "s1".into(), name: "Dune".into(), books: None };
    assert_eq!(series[0], ServerSeries { library_id: "l1".into(), group: dune, number: Some("1".into()) });
    assert_eq!((series.len(), &series[1].number), (2, &None));
}

#[test]
fn finds_the_next_book_in_a_series() {
    let (c, _, _) = sign_in(Fake::default());
    let next = |id: &str, finished| c.next_in_series(id.into(), finished).unwrap().map(|b| b.id);
    // Not the other edition of book 1.
    assert_eq!(next("n1", true).as_deref(), Some("p1"));
    assert_eq!(next("n1", false).as_deref(), Some("n3"));
    assert_eq!(next("n3", true), None);
    assert_eq!(next("n0", true), None);
}

#[test]
fn browses_and_finds_the_files() {
    let (c, _, _) = sign_in(Fake::default());
    assert_eq!(c.libraries().unwrap(), vec![ServerLibrary { id: "l1".into(), name: "Books".into() }]);
    let page = c.items("l1".into(), 0, 2).unwrap();
    assert_eq!(page.items.len(), 1);
    assert_eq!(page.items[0].author.as_deref(), Some("Frank Herbert"));
    assert!(page.has_more);
    assert!(!c.items("l1".into(), 1, 2).unwrap().has_more);
    assert_eq!(c.search("l1".into(), "a+b &c".into()).unwrap()[0].author.as_deref(), Some("A, B"));

    assert_eq!(c.genres("b1".into()).unwrap(), ["Fantasy", "Owned"]);
    let pdfs = c.pdfs("b1".into()).unwrap();
    assert_eq!((pdfs.len(), pdfs[0].name.as_str()), (1, "Maps.PDF"));
    assert!(c.pdf_url("b1".into(), pdfs[0].uri.clone()).unwrap().ends_with("/api/items/b1/file/13"));
    assert_eq!(c.pdf_url("b1".into(), "content://x".into()), None);
    let tracks = c.tracks("b1".into()).unwrap();
    assert!(tracks[1].url.ends_with("/api/items/b1/file/12"));
    assert_eq!(c.request_headers(tracks[1].url.clone()).unwrap().len(), 1);
    assert!(c.request_headers(format!("{}.evil.example/x", c.server_url())).unwrap().is_empty());
    let chapters = c.chapters("b1".into()).unwrap();
    assert_eq!((chapters[0].duration, chapters[1].title.as_str(), chapters[1].duration), (30.5, "Chapter 2", 69.5));
    assert!(matches!(c.tracks("gone".into()), Err(ServerError::NotFound)));
}

#[test]
fn refreshes_a_rejected_token_once_for_all_requests() {
    let (c, fake, saved) = sign_in(Fake::default());
    let c = Arc::new(c);
    // The server stops taking the current access token while the refresh token is still good.
    c.session.lock().unwrap().access_token = "revoked".into();
    let threads: Vec<_> = (0..4).map(|_| { let c = c.clone(); std::thread::spawn(move || c.libraries().unwrap()) }).collect();
    threads.into_iter().for_each(|t| { t.join().unwrap(); });
    assert_eq!(fake.lock().unwrap().requests.iter().filter(|r| r.contains("refresh")).count(), 1);
    assert_eq!(saved.0.lock().unwrap()[0].refresh_token.as_deref(), Some("refresh1"));
}

#[test]
fn refreshes_before_expiry_and_reports_a_dead_session() {
    let (c, _, saved) = sign_in(Fake::default());
    c.session.lock().unwrap().access_token = jwt("access", 0, now_secs() + 30);
    assert!(c.fresh_session().ok().unwrap().access_token.ends_with("access1"));
    assert_eq!(saved.0.lock().unwrap().len(), 1);
    {
        let mut s = c.session.lock().unwrap();
        s.access_token = "revoked".into();
        s.refresh_token = Some("spent".into());
    }
    assert!(matches!(c.libraries(), Err(ServerError::SessionExpired { .. })));
}

#[test]
fn the_address_is_there_while_tokens_refresh() {
    let (c, _, _) = sign_in(Fake::default());
    // A server that takes the connection and never answers.
    let silent = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    {
        let mut s = c.session.lock().unwrap();
        s.server_url = format!("http://{}", silent.local_addr().unwrap());
        s.access_token = jwt("access", 0, now_secs() + 30);
    }
    let c = Arc::new(c);
    let refreshing = c.clone();
    std::thread::spawn(move || refreshing.libraries());
    let _connection = silent.accept().unwrap();
    let asked = std::time::Instant::now();
    c.cover_url("b1".into());
    assert!(asked.elapsed() < Duration::from_secs(1));
}

#[test]
fn older_servers_use_their_permanent_token() {
    let (c, _, _) = sign_in(Fake { legacy: true, ..Default::default() });
    assert_eq!(c.fresh_session().ok().unwrap().access_token, "permanent");
    assert_eq!(c.libraries().unwrap().len(), 1);
}

#[test]
fn progress_goes_both_ways_and_the_latest_play_wins() {
    let (c, fake, _) = sign_in(Fake::default());
    let (lib, id) = library_with_book();

    // Never played anywhere: nothing to send.
    c.sync_book(lib.clone(), id).unwrap();
    assert!(fake.lock().unwrap().progress.is_empty());

    lib.save_position(id, 40.0, 100.0, 1000).unwrap();
    c.push_progress(lib.clone(), id).unwrap();
    let sent = fake.lock().unwrap().progress["b1"].clone();
    assert_eq!((&sent["currentTime"], &sent["progress"], &sent["lastUpdate"]), (&json!(40.0), &json!(0.4), &json!(1_000_000)));
    assert!(!lib.book(id).unwrap().unwrap().sync_pending);

    // Listened further in the browser.
    fake.lock().unwrap().progress.insert("b1".into(), json!({ "currentTime": 70.0, "isFinished": false, "lastUpdate": 2_000_500 }));
    assert_eq!(c.sync_book(lib.clone(), id).unwrap().position_secs, 70.0);

    // Listened offline here, later than the server knows.
    lib.save_position(id, 80.0, 100.0, 3000).unwrap();
    c.sync_all(lib.clone(), None).unwrap();
    assert_eq!(fake.lock().unwrap().progress["b1"]["currentTime"], json!(80.0));

    // Unsent progress here, but another device played later.
    lib.save_position(id, 85.0, 100.0, 4000).unwrap();
    fake.lock().unwrap().progress.insert("b1".into(), json!({ "currentTime": 20.0, "isFinished": false, "lastUpdate": 5_000_000 }));
    c.sync_all(lib.clone(), Some(id)).unwrap();
    assert_eq!(lib.book(id).unwrap().unwrap().position_secs, 85.0);
    c.sync_all(lib.clone(), None).unwrap();
    assert_eq!(lib.book(id).unwrap().unwrap().position_secs, 20.0);
}

#[test]
fn finishing_is_sent_and_replaying_never_sends_not_finished() {
    let (c, fake, _) = sign_in(Fake::default());
    let (lib, id) = library_with_book();
    lib.save_position(id, 100.0, 100.0, 1000).unwrap();
    c.push_progress(lib.clone(), id).unwrap();
    assert_eq!(fake.lock().unwrap().progress.remove("b1").unwrap()["isFinished"], json!(true));
    lib.save_position(id, 10.0, 100.0, 2000).unwrap();
    // The fake only holds false because that's its default for a new entry; the body must not carry it.
    let book = lib.book(id).unwrap().unwrap();
    assert!(!book.finished);
    fake.lock().unwrap().progress.insert("b1".into(), json!({ "isFinished": "untouched" }));
    c.push_progress(lib, id).unwrap();
    assert_eq!(fake.lock().unwrap().progress["b1"]["isFinished"], json!("untouched"));
}

#[test]
fn addresses() {
    let ok = |s: &str| normalize_address(s).unwrap();
    assert_eq!(ok(" 192.168.1.5:13378/ "), "http://192.168.1.5:13378");
    assert_eq!(ok("nas:13378"), "http://nas:13378");
    assert_eq!(ok("Books.Example.com"), "https://books.example.com");
    assert_eq!(ok("https://example.com/audiobookshelf/login"), "https://example.com/audiobookshelf");
    assert_eq!(ok("http://books.example.com"), "http://books.example.com");
    assert_eq!(ok("8.8.8.8:80"), "https://8.8.8.8:80");
    for bad in ["", "ftp://x", "http://", "https://user@host", "two words"] {
        assert!(normalize_address(bad).is_err(), "{bad}");
    }
}

fn header(name: &str, value: &str) -> ServerHeader {
    ServerHeader { name: name.into(), value: value.into() }
}

#[test]
fn passes_cloudflare_access_with_its_headers() {
    let (url, _) = serve(Fake { gated: true, ..Default::default() });
    assert!(matches!(abs(url.clone(), "reader", "right"), Err(ServerError::CloudflareAccess)));
    let headers = vec![header(" CF-Access-Client-Id ", "id.access"), header("", ""), header("CF-Access-Client-Secret", "s")];
    let session = server_sign_in(ServerKind::Audiobookshelf, vec![url.clone()], "reader".into(), "right".into(), headers, "d".into()).ok().unwrap();
    let saved = Arc::new(Saved::default());
    let c = ServerClient::new(session.kind.scheme().into(), session, saved.clone());
    c.libraries().unwrap();
    let sent = c.request_headers(format!("{url}/x")).unwrap();
    assert_eq!((sent["CF-Access-Client-Id"].as_str(), sent.len()), ("id.access", 3));
    // Refreshing the token goes through the same gate.
    c.session.lock().unwrap().access_token = "revoked".into();
    c.libraries().unwrap();
    c.set_connection(vec![], vec![]).unwrap();
    assert!(saved.0.lock().unwrap().last().unwrap().headers.is_empty());
    assert!(matches!(c.libraries(), Err(ServerError::CloudflareAccess)));
}

/// Takes connections and never answers.
fn silent() -> String {
    let listener = Box::leak(Box::new(TcpListener::bind("127.0.0.1:0").unwrap()));
    format!("http://{}", listener.local_addr().unwrap())
}

#[test]
fn uses_the_preferred_address_that_answers() {
    let (home, fake) = serve(Fake::default());
    let away = home.replace("127.0.0.1", "localhost");
    let sign_in = |addresses: Vec<String>| server_sign_in(ServerKind::Audiobookshelf, addresses, "reader".into(), "right".into(), vec![], "d".into()).ok().unwrap();
    assert_eq!(sign_in(vec!["127.0.0.1:1".into(), home.clone()]).server_url, home);
    let session = sign_in(vec![home.clone(), " ".into(), away.clone()]);
    assert_eq!((&session.server_url, &session.addresses), (&home, &vec![home.clone(), away.clone()]));

    // Away: the home address is dead, for renewing the token too.
    let dead = "http://127.0.0.1:1".to_owned();
    let saved = Arc::new(Saved::default());
    let c = ServerClient::new(session.kind.scheme().into(), session, saved.clone());
    {
        let mut s = c.session.lock().unwrap();
        (s.server_url, s.addresses) = (dead.clone(), vec![dead.clone(), away.clone()]);
        s.access_token = jwt("access", 0, now_secs() + 30);
    }
    assert_eq!(c.current_url(format!("{away}/x")), format!("{dead}/x"));
    c.libraries().unwrap();
    assert_eq!((c.server_url(), &saved.0.lock().unwrap()[0].server_url), (away.clone(), &away));
    assert_eq!(c.current_url(format!("{dead}/api/x")), format!("{away}/api/x"));
    assert_eq!(c.current_url("http://127.0.0.1:12/x".into()), "http://127.0.0.1:12/x");

    // Home again. An address that hangs doesn't hold up the one that answers for long.
    c.session.lock().unwrap().addresses = vec![home.clone(), away.clone()];
    c.find_address();
    assert_eq!(c.server_url(), home);
    let hangs = silent();
    {
        let mut s = c.session.lock().unwrap();
        (s.server_url, s.addresses) = (hangs.clone(), vec![hangs, away.clone()]);
    }
    let asked = Instant::now();
    c.find_address();
    assert!(c.server_url() == away && asked.elapsed() < Duration::from_secs(3));
    assert!(!fake.lock().unwrap().requests.is_empty());
}

#[test]
fn signs_in_through_a_slow_second_address() {
    let (inner, _) = serve(Fake::default());
    // Passes each connection on, but the first one only after a while.
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let slow = format!("http://localhost:{}", listener.local_addr().unwrap().port());
    let target = inner.trim_start_matches("http://").to_owned();
    std::thread::spawn(move || {
        let mut first = true;
        for stream in listener.incoming() {
            if std::mem::take(&mut first) {
                std::thread::sleep(Duration::from_secs(7));
            }
            let (from, to) = (stream.unwrap(), std::net::TcpStream::connect(&target).unwrap());
            let (mut a, mut b, mut c, mut d) = (from.try_clone().unwrap(), to.try_clone().unwrap(), to, from);
            std::thread::spawn(move || std::io::copy(&mut a, &mut b));
            std::thread::spawn(move || {
                let _ = std::io::copy(&mut c, &mut d);
                let _ = d.shutdown(std::net::Shutdown::Both);
            });
        }
    });
    let home = silent();
    let asked = Instant::now();
    let s = server_sign_in(ServerKind::Audiobookshelf, vec![home.clone(), slow.clone()], "reader".into(), "right".into(), vec![], "d".into()).ok().unwrap();
    assert_eq!((s.server_url, s.addresses), (slow.clone(), vec![home, slow]));
    assert!(asked.elapsed() < Duration::from_secs(12));
}

#[test]
fn never_moves_to_somebody_elses_server() {
    let (c, _, _) = sign_in(Fake::default());
    let own = c.server_url();
    let (other, _) = serve(Fake { stranger: true, ..Default::default() });
    c.session.lock().unwrap().addresses = vec![other.clone(), own.clone()];
    c.find_address();
    assert_eq!(c.server_url(), own);

    // An expired token can't tell whose server it is, but renewing it can.
    {
        let mut s = c.session.lock().unwrap();
        (s.server_url, s.access_token) = (other.clone(), jwt("access", 0, now_secs() - 30));
    }
    c.libraries().unwrap();
    assert_eq!(c.server_url(), own);

    // The reason that can be put right is told, rather than that nothing answers.
    {
        let mut s = c.session.lock().unwrap();
        let dead = "http://127.0.0.1:1".to_owned();
        (s.server_url, s.addresses) = (dead.clone(), vec![dead, serve(Fake { gated: true, ..Default::default() }).0]);
    }
    assert!(matches!(c.libraries(), Err(ServerError::CloudflareAccess)));
}

#[test]
fn checks_addresses_before_they_are_saved() {
    let (c, _, saved) = sign_in(Fake::default());
    let home = c.server_url();
    let (gated, _) = serve(Fake { gated: true, ..Default::default() });
    let (other, _) = serve(Fake { rotation: 7, ..Default::default() });
    let checks = c.check_addresses(vec![home.clone(), "127.0.0.1:1".into(), gated, other], vec![]).unwrap();
    let problems: Vec<_> = checks.iter().map(|k| k.problem.as_deref().unwrap_or("fine").split(' ').next().unwrap()).collect();
    assert_eq!(problems, ["fine", "Can't", "Cloudflare", "This"]);
    assert!(matches!(c.check_addresses(vec!["".into()], vec![]), Err(ServerError::InvalidAddress)));
    assert!(saved.0.lock().unwrap().is_empty());

    c.set_connection(vec![checks[1].clone(), checks[0].clone()], vec![header("X-A", "1")]).unwrap();
    let s = saved.0.lock().unwrap().last().cloned().unwrap();
    assert!(s.server_url == home && s.addresses == ["http://127.0.0.1:1".to_owned(), home] && s.headers.len() == 1);
}

#[test]
fn headers_stay_off_the_home_address_when_there_is_an_outside_one() {
    let (c, _, _) = sign_in(Fake::default());
    let mut s = c.session();
    s.headers = vec![header("X-A", "1")];
    let home = s.server_url.clone();
    assert_eq!(s.extra(&home).len(), 1);
    s.addresses.push("https://books.example.com".into());
    assert_eq!((s.extra(&home).len(), s.extra("https://books.example.com").len()), (0, 1));

    let outside = "http://books.invalid".to_owned();
    let (door, _) = find_door(ServerKind::Audiobookshelf, &[home.clone(), outside.clone()], s.headers.clone(), "d").ok().unwrap();
    assert!(door.base == home && door.headers.is_empty());
    let session = server_sign_in(ServerKind::Audiobookshelf, vec![home, outside], "reader".into(), "right".into(), s.headers, "d".into()).ok().unwrap();
    assert_eq!(session.headers.len(), 1);
}

#[test]
fn refuses_headers_that_cant_be_sent() {
    for (n, v) in [("Authorization", "x"), ("bad name", "x"), ("X-Ok", ""), ("X-Ok", "a\nb"), ("", "x"), ("X-Plex-Token", "x")] {
        assert!(matches!(clean_headers(vec![header(n, v)]), Err(ServerError::InvalidHeader { .. })), "{n}");
    }
    let last = clean_headers(vec![header("X-A", "1"), header("x-a", "2")]).ok().unwrap();
    assert!(last.len() == 1 && last[0].value == "2");
}

#[test]
fn follows_only_the_same_host() {
    let f = |to| same_host_base("http://h.example/status", to, "/status");
    assert_eq!(f("https://h.example/status").as_deref(), Some("https://h.example"));
    assert_eq!(f("/abs/status").as_deref(), Some("http://h.example/abs"));
    assert_eq!(f("https://login.example/status"), None);
    assert_eq!(same_host_base("https://h.example/status", "http://h.example/status", "/status"), None);
}

#[test]
fn plex_only_wins_when_clearly_later() {
    let lib = BookLibrary::open(":memory:".into()).unwrap();
    let id = lib.add_remote_book("plex".into(), "m:1".into(), "P".into(), None, 100.0).unwrap().id;
    lib.save_position(id, 10.0, 100.0, 1000).unwrap();
    let at = |secs: i64| Some(RemoteProgress { position_secs: 5.0, finished: false, updated_ms: secs * 1000 });
    let pending = lib.book(id).unwrap().unwrap();
    assert_eq!(decide(&pending, at(1010), false), SyncAction::Push);
    assert!(matches!(decide(&pending, at(2000), false), SyncAction::Pull(_)));
    lib.mark_synced(&pending, 1001).unwrap();
    let settled = lib.book(id).unwrap().unwrap();
    assert_eq!(decide(&settled, at(1002), false), SyncAction::Nothing);
}

#[test]
fn a_late_arrival_of_an_older_place_is_put_right() {
    let (c, fake, _) = sign_in(Fake::default());
    let (lib, id) = library_with_book();
    let stamp = |secs: i64, at: f64| json!({ "currentTime": at, "isFinished": false, "lastUpdate": secs * 1000 });
    for (at, place) in [(1000, 40.0), (1060, 80.0)] {
        lib.save_position(id, place, 100.0, at).unwrap();
        c.push_progress(lib.clone(), id).unwrap();
    }
    // The first one was still on its way.
    fake.lock().unwrap().progress.insert("b1".into(), stamp(1000, 40.0));
    assert_eq!(c.sync_book(lib.clone(), id).unwrap().position_secs, 80.0);
    assert_eq!(fake.lock().unwrap().progress["b1"]["currentTime"], json!(80.0));

    // Another player's place still counts, even when its clock is behind.
    fake.lock().unwrap().progress.insert("b1".into(), stamp(1030, 20.0));
    assert_eq!(c.sync_book(lib.clone(), id).unwrap().position_secs, 20.0);
}

/// A server with single sign-on: `methods` is what it says it allows, and `known` whether its admin allowed Talewind.
fn sso_server(methods: &'static str, known: bool) -> (String, Arc<Mutex<Vec<String>>>) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    let seen = Arc::new(Mutex::new(Vec::new()));
    let log = seen.clone();
    std::thread::spawn(move || {
        for stream in listener.incoming() {
            let mut stream = stream.unwrap();
            let mut r = BufReader::new(stream.try_clone().unwrap());
            let mut request = String::new();
            while r.read_line(&mut request).unwrap() > 2 {}
            let path = request.split_whitespace().nth(1).unwrap_or_default().to_owned();
            log.lock().unwrap().push(request.clone());
            let (status, headers, body) = if path == "/status" {
                (200, String::new(), format!(r#"{{"isInit":true,"authMethods":[{methods}]}}"#))
            } else if path.starts_with("/auth/openid?") {
                if known {
                    (302, "Location: https://team.cloudflareaccess.com/cdn-cgi/access/sso/oidc/1/authorization?x=1\r\nSet-Cookie: connect.sid=s1; Path=/; HttpOnly\r\nSet-Cookie: auth_method=openid-mobile; Max-Age=9\r\n".into(), String::new())
                } else {
                    (400, String::new(), "Invalid redirect_uri".into())
                }
            } else if request.to_ascii_lowercase().contains("cookie: connect.sid=s1; auth_method=openid-mobile") && path.contains("&code=c%2F1&code_verifier=") {
                (200, String::new(), r#"{"user":{"id":"u1","username":"reader","accessToken":"a","refreshToken":"r"}}"#.into())
            } else {
                (302, "Location: /login?error=Unauthorized\r\n".into(), String::new())
            };
            write!(stream, "HTTP/1.1 {status} X\r\n{headers}Content-Length: {}\r\nConnection: close\r\n\r\n{body}", body.len()).unwrap();
        }
    });
    (url, seen)
}

#[test]
fn signs_in_through_the_browser() {
    let (url, seen) = sso_server(r#""openid""#, true);
    let headers = vec![ServerHeader { name: "X-Team".into(), value: "blue".into() }];
    let start = browser_sign_in(vec![url.clone()], headers, "dev".into()).unwrap();
    assert!(start.url.starts_with("https://team.cloudflareaccess.com/"));
    let asked = seen.lock().unwrap()[1].clone();
    assert!(asked.contains("redirect_uri=talewind%3A%2F%2Faudiobookshelf") && asked.to_ascii_lowercase().contains("x-team: blue"));
    let state = asked.split("&state=").nth(1).unwrap().split(' ').next().unwrap().to_owned();
    let back = |q: String| format!("talewind://audiobookshelf?{q}");
    assert!(is_browser_sign_in(back("code=1".into())) && !is_browser_sign_in("talewind://dropbox?code=1".into()));

    let s = finish_browser_sign_in(start.pending.clone(), back(format!("code=c%2F1&state={state}"))).unwrap();
    assert_eq!((s.server_url.as_str(), s.username.as_str(), s.access_token.as_str(), s.refresh_token.as_deref()), (url.as_str(), "reader", "a", Some("r")));
    assert_eq!(s.headers[0].value, "blue");
    let before = seen.lock().unwrap().len();
    for q in ["code=c%2F1&state=other".to_owned(), format!("state={state}"), format!("code=undefined&state={state}")] {
        assert!(matches!(finish_browser_sign_in(start.pending.clone(), back(q)), Err(ServerError::SingleSignOnFailed)));
    }
    assert_eq!(seen.lock().unwrap().len(), before);
    assert!(matches!(finish_browser_sign_in(start.pending, back(format!("code=no&state={state}"))), Err(ServerError::SingleSignOnFailed)));
}

#[test]
fn says_why_single_sign_on_cant_start() {
    let dev = || "dev".to_owned();
    let (off, _) = sso_server(r#""local""#, true);
    assert!(matches!(browser_sign_in(vec![off], vec![], dev()), Err(ServerError::SingleSignOnDisabled)));
    let (unknown, _) = sso_server(r#""local","openid""#, false);
    let e = browser_sign_in(vec![unknown], vec![], dev()).err().unwrap();
    assert!(e.to_string().contains("talewind://audiobookshelf"));
}

#[test]
fn the_first_account_of_a_kind_keeps_the_plain_id() {
    let id = |taken: &[&str]| new_server_account(ServerKind::Audiobookshelf, taken.iter().map(|t| t.to_string()).collect(), "1f".into());
    assert_eq!((id(&["plex"]), id(&["abs"])), ("abs".into(), "abs-1f".into()));
    assert_eq!(ServerKind::of_account("abs-1f"), Some(ServerKind::Audiobookshelf));
    assert_eq!(ServerKind::of_account("https"), None);
}

#[test]
fn typed_headers_are_the_same_as_pasted_ones() {
    let pair = |h: ServerHeader| (h.name, h.value);
    let pasted: Vec<_> = read_headers("My token\n CF-Access-Client-Id: 1f.access \r\nhttps://example.com\nCF-Access-Client-Secret : a:b=\n".into()).into_iter().map(pair).collect();
    let id = ("CF-Access-Client-Id".to_owned(), "1f.access".to_owned());
    assert_eq!(pasted, [id.clone(), ("CF-Access-Client-Secret".into(), "a:b=".into())]);
    let typed = |n: &str, v: &str| pair(read_header(n.into(), v.into()));
    for (n, v) in [
        ("CF-Access-Client-Id", "1f.access"),
        (" CF-Access-Client-Id: ", " 1f.access\u{200b}"),
        ("CF-Access-Client-Id", "CF-Access-Client-Id: 1f.access"),
        ("CF-Access-Client-Id: 1f.access", ""),
        ("", "CF-Access-Client-Id: 1f.access"),
        ("CF-Access-Client-Id: 1f.access", "CF-Access-Client-Id: 1f.access"),
    ] {
        assert_eq!(typed(n, v), id, "{n:?} {v:?}");
    }
    assert_eq!(typed("CF-Access-Client-Secret", "a:b="), pasted[1]);
}
