//! Podcasts: reading their feeds, and which ones you follow.  They have tables of their own, apart from the books.

use crate::cue::decode;
use crate::ebook::{attr, reader, squeezed, words};
use crate::library::{row_to_book, Book, BookLibrary, LibraryError, BOOK_COLS};
use quick_xml::events::{BytesStart, Event};
use rusqlite::{params, Connection, OptionalExtension};
use std::collections::HashSet;
use std::time::Duration;
use time::{format_description::well_known::Rfc3339, Date, Month, OffsetDateTime, Time, UtcOffset};
use ureq::Agent;

const TIMEOUT: Duration = Duration::from_secs(30);
/// Feeds of daily shows with years of episodes run to tens of megabytes.
const MAX_FEED: u64 = 64 << 20;

#[derive(Debug, Clone, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum PodcastError {
    #[error("That isn't a web address.")]
    InvalidAddress,
    // The address stays out of `detail`: those of paid podcasts work like a password.
    #[error("Can't reach that podcast. Check the address and your connection.")]
    Unreachable { detail: String },
    #[error("The podcast's website refused the request ({status}).")]
    Refused { status: u16 },
    #[error("There's no podcast at that address.")]
    NotAFeed,
    #[error("Talewind's library couldn't be updated.")]
    Library { detail: String },
}

impl From<rusqlite::Error> for PodcastError {
    fn from(e: rusqlite::Error) -> Self {
        PodcastError::Library { detail: e.to_string() }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Podcast {
    pub id: i64,
    pub url: String,
    pub title: String,
    pub author: Option<String>,
    pub about: String,
    pub picture: Option<String>,
    pub episodes: u32,
    /// Episodes that came in since you last looked.
    pub fresh: u32,
    /// When the newest episode came out, in Unix seconds.
    pub latest: Option<i64>,
    /// Whether new episodes download by themselves.
    pub auto_download: bool,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Episode {
    pub id: i64,
    pub podcast_id: i64,
    pub title: String,
    pub about: String,
    pub audio: String,
    pub video: bool,
    /// In Unix seconds.
    pub published: Option<i64>,
    /// What the feed says, which isn't always right.  0 if it doesn't say.
    pub duration_secs: f64,
    pub picture: Option<String>,
    pub fresh: bool,
    /// Once it has been played, what the player and the library know it by.
    pub book_id: Option<i64>,
    pub position_secs: f64,
    pub finished: bool,
}

pub(crate) fn prepare(c: &Connection) -> rusqlite::Result<()> {
    c.execute_batch(
        "CREATE TABLE IF NOT EXISTS podcasts (
           id INTEGER PRIMARY KEY,
           url TEXT NOT NULL UNIQUE,
           title TEXT NOT NULL,
           author TEXT,
           about TEXT NOT NULL,
           picture TEXT,
           etag TEXT,
           modified TEXT,
           auto_download INTEGER NOT NULL DEFAULT 0
         );
         CREATE TABLE IF NOT EXISTS episodes (
           id INTEGER PRIMARY KEY,
           podcast_id INTEGER NOT NULL REFERENCES podcasts(id) ON DELETE CASCADE,
           guid TEXT NOT NULL,
           title TEXT NOT NULL,
           about TEXT NOT NULL,
           audio TEXT NOT NULL,
           video INTEGER NOT NULL,
           published INTEGER,
           duration REAL NOT NULL,
           picture TEXT,
           fresh INTEGER NOT NULL,
           UNIQUE (podcast_id, guid)
         );",
    )?;
    // Test builds had podcasts before they could download.
    if !c.prepare("SELECT 1 FROM pragma_table_info('podcasts') WHERE name = 'auto_download'")?.exists([])? {
        c.execute_batch("ALTER TABLE podcasts ADD COLUMN auto_download INTEGER NOT NULL DEFAULT 0")?;
    }
    Ok(())
}

const PODCAST: &str = "SELECT id, url, title, author, about, picture,
    (SELECT COUNT(*) FROM episodes WHERE podcast_id = p.id),
    (SELECT COUNT(*) FROM episodes WHERE podcast_id = p.id AND fresh),
    (SELECT MAX(published) FROM episodes WHERE podcast_id = p.id) AS latest, auto_download
  FROM podcasts p";

fn row_to_podcast(r: &rusqlite::Row) -> rusqlite::Result<Podcast> {
    Ok(Podcast {
        id: r.get(0)?,
        url: r.get(1)?,
        title: r.get(2)?,
        author: r.get(3)?,
        about: r.get(4)?,
        picture: r.get(5)?,
        episodes: r.get(6)?,
        fresh: r.get(7)?,
        latest: r.get(8)?,
        auto_download: r.get(9)?,
    })
}

/// What the player found out about an episode is better than what the feed says.
const EPISODE: &str = "SELECT e.id, e.podcast_id, e.title, e.about, e.audio, e.video, e.published,
    CASE WHEN b.duration > 0 THEN b.duration ELSE e.duration END, COALESCE(e.picture, p.picture), e.fresh, b.id, COALESCE(b.position, 0), COALESCE(b.finished, 0)
  FROM episodes e JOIN podcasts p ON p.id = e.podcast_id LEFT JOIN books b ON b.uri = 'episode:' || e.id";

fn row_to_episode(r: &rusqlite::Row) -> rusqlite::Result<Episode> {
    Ok(Episode {
        id: r.get(0)?,
        podcast_id: r.get(1)?,
        title: r.get(2)?,
        about: r.get(3)?,
        audio: r.get(4)?,
        video: r.get(5)?,
        published: r.get(6)?,
        duration_secs: r.get(7)?,
        picture: r.get(8)?,
        fresh: r.get(9)?,
        book_id: r.get(10)?,
        position_secs: r.get(11)?,
        finished: r.get(12)?,
    })
}

// These two wait for the network.  Run them off the UI thread.
#[uniffi::export]
impl BookLibrary {
    /// Follows the podcast at an address, or returns it if it's followed already.  The address of a web page
    /// that names its podcast works too.
    pub fn follow_podcast(&self, address: String) -> Result<Podcast, PodcastError> {
        let mut url = tidy(&address)?;
        if let Some(p) = self.podcast_at(&url)? {
            return Ok(p);
        }
        let agent = agent();
        let mut answer = fetch(&agent, &url, None, None)?.ok_or(PodcastError::NotAFeed)?;
        let feed = match read_feed(&answer.text) {
            Some(feed) => feed,
            None => {
                url = named_feed(&answer.text, &url).ok_or(PodcastError::NotAFeed)?;
                if let Some(p) = self.podcast_at(&url)? {
                    return Ok(p);
                }
                answer = fetch(&agent, &url, None, None)?.ok_or(PodcastError::NotAFeed)?;
                read_feed(&answer.text).ok_or(PodcastError::NotAFeed)?
            }
        };
        {
            let mut c = self.conn();
            let t = c.transaction()?;
            t.execute(
                "INSERT OR IGNORE INTO podcasts (url, title, author, about, picture) VALUES (?1, ?2, ?3, ?4, ?5)",
                params![url, feed.title, feed.author, feed.about, feed.picture],
            )?;
            let id = t.query_row("SELECT id FROM podcasts WHERE url = ?1", [&url], |r| r.get(0))?;
            // Nothing is new in a podcast that itself is new to you.
            store(&t, id, &feed, &answer, false)?;
            t.commit()?;
        }
        self.podcast_at(&url)?.ok_or(PodcastError::NotAFeed)
    }

    /// Looks for new episodes, and returns them, newest first.
    pub fn refresh_podcast(&self, id: i64) -> Result<Vec<Episode>, PodcastError> {
        type Known = (String, Option<String>, Option<String>);
        let known: Option<Known> = self
            .conn()
            .query_row("SELECT url, etag, modified FROM podcasts WHERE id = ?1", [id], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))
            .optional()?;
        let Some((url, etag, modified)) = known else { return Ok(vec![]) };
        let Some(answer) = fetch(&agent(), &url, etag.as_deref(), modified.as_deref())? else { return Ok(vec![]) };
        let feed = read_feed(&answer.text).ok_or(PodcastError::NotAFeed)?;
        let mut c = self.conn();
        let t = c.transaction()?;
        // It may have been unfollowed while the feed was on its way.
        let still: bool = t.query_row("SELECT EXISTS (SELECT 1 FROM podcasts WHERE id = ?1)", [id], |r| r.get(0))?;
        let before: i64 = t.query_row("SELECT COALESCE(MAX(id), 0) FROM episodes WHERE podcast_id = ?1", [id], |r| r.get(0))?;
        if still {
            store(&t, id, &feed, &answer, true)?;
        }
        let new = t
            .prepare(&format!("{EPISODE} WHERE e.podcast_id = ?1 AND e.id > ?2 ORDER BY e.published IS NULL, e.published DESC, e.id"))?
            .query_map([id, before], row_to_episode)?
            .collect::<Result<_, _>>()?;
        t.commit()?;
        Ok(new)
    }
}

#[uniffi::export]
impl BookLibrary {
    /// Forgets the podcast and the places in its episodes.  Returns the ids those had in the player.
    pub fn unfollow_podcast(&self, id: i64) -> Result<Vec<i64>, LibraryError> {
        let mut c = self.conn();
        let t = c.transaction()?;
        let played = t
            .prepare("DELETE FROM books WHERE uri IN (SELECT 'episode:' || id FROM episodes WHERE podcast_id = ?1) RETURNING id")?
            .query_map([id], |r| r.get(0))?
            .collect::<Result<_, _>>()?;
        t.execute("DELETE FROM podcasts WHERE id = ?1", [id])?;
        t.commit()?;
        Ok(played)
    }

    /// The episode as the player knows it, with its place, speed and bookmarks.
    pub fn book_of_episode(&self, episode_id: i64) -> Result<Option<Book>, LibraryError> {
        let c = self.conn();
        c.execute(
            "INSERT OR IGNORE INTO books (title, author, uri)
             SELECT e.title, p.title, 'episode:' || e.id FROM episodes e JOIN podcasts p ON p.id = e.podcast_id WHERE e.id = ?1",
            [episode_id],
        )?;
        let sql = format!("SELECT {BOOK_COLS} FROM books WHERE uri = 'episode:' || ?1");
        Ok(c.query_row(&sql, [episode_id], row_to_book).optional()?)
    }

    /// The episode behind something in the player, or None if that's a book.
    pub fn episode_of_book(&self, book_id: i64) -> Result<Option<Episode>, LibraryError> {
        Ok(self.conn().query_row(&format!("{EPISODE} WHERE b.id = ?1"), [book_id], row_to_episode).optional()?)
    }

    /// The ones with the newest episodes first.
    pub fn podcasts(&self) -> Result<Vec<Podcast>, LibraryError> {
        let c = self.conn();
        let mut s = c.prepare(&format!("{PODCAST} ORDER BY latest IS NULL, latest DESC, title COLLATE NOCASE"))?;
        let all = s.query_map([], row_to_podcast)?.collect::<Result<_, _>>()?;
        Ok(all)
    }

    pub fn podcast(&self, id: i64) -> Result<Option<Podcast>, LibraryError> {
        Ok(self.conn().query_row(&format!("{PODCAST} WHERE id = ?1"), [id], row_to_podcast).optional()?)
    }

    /// Newest first.
    pub fn episodes(&self, podcast_id: i64) -> Result<Vec<Episode>, LibraryError> {
        let c = self.conn();
        let mut s = c.prepare(&format!("{EPISODE} WHERE e.podcast_id = ?1 ORDER BY e.published IS NULL, e.published DESC, e.id"))?;
        let all = s.query_map([podcast_id], row_to_episode)?.collect::<Result<_, _>>()?;
        Ok(all)
    }

    pub fn set_podcast_auto_download(&self, id: i64, on: bool) -> Result<(), LibraryError> {
        self.conn().execute("UPDATE podcasts SET auto_download = ?2 WHERE id = ?1", params![id, on])?;
        Ok(())
    }

    /// You've looked at its episodes, so none of them are new any more.
    pub fn podcast_seen(&self, id: i64) -> Result<(), LibraryError> {
        self.conn().execute("UPDATE episodes SET fresh = 0 WHERE podcast_id = ?1 AND fresh", [id])?;
        Ok(())
    }
}

impl BookLibrary {
    fn podcast_at(&self, url: &str) -> Result<Option<Podcast>, PodcastError> {
        Ok(self.conn().query_row(&format!("{PODCAST} WHERE url = ?1"), [url], row_to_podcast).optional()?)
    }
}

/// Episodes that are no longer in the feed stay: many feeds only list the latest ones.
fn store(c: &Connection, id: i64, feed: &Feed, answer: &Answer, fresh: bool) -> rusqlite::Result<()> {
    c.execute(
        "UPDATE podcasts SET title = ?2, author = ?3, about = ?4, picture = ?5, etag = ?6, modified = ?7 WHERE id = ?1",
        params![id, feed.title, feed.author, feed.about, feed.picture, answer.etag, answer.modified],
    )?;
    let mut s = c.prepare(
        "INSERT INTO episodes (podcast_id, guid, title, about, audio, video, published, duration, picture, fresh)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)
         ON CONFLICT (podcast_id, guid) DO UPDATE SET title = excluded.title, about = excluded.about, audio = excluded.audio,
           video = excluded.video, published = excluded.published, duration = excluded.duration, picture = excluded.picture",
    )?;
    for e in &feed.episodes {
        s.execute(params![id, e.guid, e.title, e.about, e.audio, e.video, e.published, e.duration_secs, e.picture, fresh])?;
    }
    Ok(())
}

struct Answer {
    text: String,
    etag: Option<String>,
    modified: Option<String>,
}

fn agent() -> Agent {
    Agent::config_builder().timeout_global(Some(TIMEOUT)).http_status_as_error(false).max_redirects(8).user_agent("Talewind").build().into()
}

/// None if it's still the same as the one with this `etag` or from this time.
fn fetch(agent: &Agent, url: &str, etag: Option<&str>, modified: Option<&str>) -> Result<Option<Answer>, PodcastError> {
    let unreachable = |e: ureq::Error| PodcastError::Unreachable { detail: e.to_string().replace(url, "(address)") };
    let mut ask = agent.get(url).header("Accept", "application/rss+xml, application/atom+xml, application/xml, text/xml, */*;q=0.5");
    if let Some(v) = etag {
        ask = ask.header("If-None-Match", v);
    }
    if let Some(v) = modified {
        ask = ask.header("If-Modified-Since", v);
    }
    let mut res = ask.call().map_err(unreachable)?;
    match res.status().as_u16() {
        304 => return Ok(None),
        200..=299 => {}
        404 | 410 => return Err(PodcastError::NotAFeed),
        status => return Err(PodcastError::Refused { status }),
    }
    let header = |name: &str| res.headers().get(name).and_then(|v| v.to_str().ok()).map(str::to_owned);
    let (etag, modified) = (header("etag"), header("last-modified"));
    let bytes = res.body_mut().with_config().limit(MAX_FEED).read_to_vec().map_err(unreachable)?;
    Ok(Some(Answer { text: decode(&bytes), etag, modified }))
}

/// Podcast websites hand out addresses in several forms.
pub(crate) fn tidy(address: &str) -> Result<String, PodcastError> {
    let a = address.trim();
    let (scheme, rest) = match a.split_once("://") {
        Some((s, rest)) => (s.to_ascii_lowercase(), rest),
        None => (String::new(), a.strip_prefix("feed:").unwrap_or(a)),
    };
    let scheme = match scheme.as_str() {
        "http" => "http",
        "" | "https" | "feed" | "podcast" | "pcast" | "itpc" | "rss" => "https",
        _ => return Err(PodcastError::InvalidAddress),
    };
    let host = rest.split(['/', '?', '#']).next().unwrap_or_default();
    let (name, port) = host.rsplit_once(':').unwrap_or((host, ""));
    let known = (name.contains('.') || name == "localhost") && port.bytes().all(|b| b.is_ascii_digit());
    let url = format!("{scheme}://{}", rest.split('#').next().unwrap_or_default());
    if !known || url.contains(char::is_whitespace) || url.parse::<ureq::http::Uri>().is_err() {
        return Err(PodcastError::InvalidAddress);
    }
    Ok(url)
}

/// The feed that a web page says belongs to it.
fn named_feed(page: &str, at: &str) -> Option<String> {
    let mut r = reader(page);
    // Web pages aren't XML, so this carries on after what it can't read, as long as it gets further.
    let mut last = 0;
    loop {
        match r.read_event() {
            Ok(Event::Start(e) | Event::Empty(e)) if e.local_name().as_ref().eq_ignore_ascii_case(b"link") => {
                let kind = attr(&e, "type").unwrap_or_default().to_ascii_lowercase();
                if kind == "application/rss+xml" || kind == "application/atom+xml" {
                    if let Some(href) = attr(&e, "href") {
                        return joined(at, href.trim());
                    }
                }
            }
            Ok(Event::Eof) => return None,
            Ok(_) => {}
            Err(_) if r.buffer_position() > last => last = r.buffer_position(),
            Err(_) => return None,
        }
    }
}

fn joined(at: &str, href: &str) -> Option<String> {
    let (scheme, rest) = at.split_once("://")?;
    let host = rest.split(['/', '?']).next()?;
    if let Some(other) = href.strip_prefix("//") {
        return tidy(&format!("{scheme}://{other}")).ok();
    }
    if href.contains("://") {
        return tidy(href).ok();
    }
    if href.starts_with('/') {
        return tidy(&format!("{scheme}://{host}{href}")).ok();
    }
    let path = rest.split('?').next()?;
    let folder = path.rfind('/').map_or(host, |i| &path[..i]);
    tidy(&format!("{scheme}://{folder}/{href}")).ok()
}

#[derive(Debug, Default, PartialEq)]
struct Feed {
    title: String,
    author: Option<String>,
    about: String,
    picture: Option<String>,
    episodes: Vec<Item>,
}

#[derive(Debug, Default, Clone, PartialEq)]
struct Item {
    guid: String,
    title: String,
    about: String,
    audio: String,
    video: bool,
    published: Option<i64>,
    duration_secs: f64,
    picture: Option<String>,
}

/// Reads RSS and Atom.  None if it's neither.  From a damaged feed, it keeps the episodes before the damage.
fn read_feed(text: &str) -> Option<Feed> {
    let mut r = reader(text);
    let mut feed = Feed::default();
    let mut is_feed = false;
    let mut item: Option<Item> = None;
    // The names of the elements around this point, and the words in the innermost one.
    let mut path: Vec<String> = vec![];
    let mut said = String::new();
    let mut seen = HashSet::new();
    let mut last = 0;
    loop {
        let event = match r.read_event() {
            Ok(event) => event,
            Err(_) if r.buffer_position() > last => {
                last = r.buffer_position();
                continue;
            }
            Err(_) => break,
        };
        match &event {
            Event::Start(e) | Event::Empty(e) => {
                let name = full_name(e);
                match name.as_str() {
                    "rss" | "rdf:rdf" | "feed" if path.is_empty() => is_feed = true,
                    // An episode that starts inside another one: the first was never closed.
                    "item" | "entry" => {
                        keep(&mut feed, item.take(), &mut seen);
                        path.retain(|p| p != "item" && p != "entry");
                        item = Some(Item::default());
                    }
                    _ => {}
                }
                match &mut item {
                    Some(item) => note_item(item, &name, e),
                    None if name == "itunes:image" => feed.picture = attr(e, "href").or(feed.picture.take()),
                    None => {}
                }
                if matches!(event, Event::Start(_)) {
                    path.push(name);
                    said.clear();
                }
            }
            Event::End(e) => {
                let name = String::from_utf8_lossy(e.name().as_ref()).to_ascii_lowercase();
                // Close whatever was left open inside it.  One that never started is let pass.
                let Some(depth) = path.iter().rposition(|p| *p == name) else { continue };
                path.truncate(depth);
                let parent = path.last().map_or("", String::as_str);
                let words = std::mem::take(&mut said);
                if name == "item" || name == "entry" {
                    keep(&mut feed, item.take(), &mut seen);
                } else if let Some(item) = &mut item {
                    say_item(item, &name, parent, &words);
                } else {
                    say_feed(&mut feed, &name, parent, &words);
                }
            }
            Event::Eof => break,
            other => said.extend(words(other)),
        }
    }
    keep(&mut feed, item, &mut seen);
    if feed.title.is_empty() {
        feed.title = "Untitled podcast".into();
    }
    is_feed.then_some(feed)
}

fn full_name(e: &BytesStart) -> String {
    String::from_utf8_lossy(e.name().as_ref()).to_ascii_lowercase()
}

fn say_feed(feed: &mut Feed, name: &str, parent: &str, words: &str) {
    let text = squeezed(words);
    if text.is_empty() {
        return;
    }
    match (name, parent) {
        // An image has a title and an address of its own.
        ("url", "image") => feed.picture = feed.picture.take().or(Some(text)),
        (_, "image" | "itunes:owner" | "textinput") => {}
        ("title", _) => feed.title = plain(words).replace('\n', " "),
        ("itunes:author", _) | ("name", "author") => feed.author = Some(text),
        ("description" | "subtitle", _) => feed.about = plain(words),
        ("itunes:summary", _) if feed.about.is_empty() => feed.about = plain(words),
        ("logo", _) => feed.picture = feed.picture.take().or(Some(text)),
        _ => {}
    }
}

/// What an episode's elements say in their attributes.
fn note_item(item: &mut Item, name: &str, e: &BytesStart) {
    let (address, kind) = match name {
        "enclosure" => (attr(e, "url"), attr(e, "type")),
        "link" if attr(e, "rel").as_deref() == Some("enclosure") => (attr(e, "href"), attr(e, "type")),
        "itunes:image" => {
            item.picture = attr(e, "href");
            return;
        }
        _ => return,
    };
    let Some(address) = address.map(|a| a.trim().to_owned()).filter(|a| a.starts_with("http://") || a.starts_with("https://")) else { return };
    let kind = kind.unwrap_or_default().to_ascii_lowercase();
    let file = address.split(['?', '#']).next().unwrap_or_default().to_ascii_lowercase();
    let ends = |all: &[&str]| all.iter().any(|x| file.ends_with(x));
    let video = kind.starts_with("video/") || (!kind.starts_with("audio/") && ends(&[".mp4", ".m4v", ".mov", ".webm"]));
    let audio = kind.starts_with("audio/") || ends(&[".mp3", ".m4a", ".m4b", ".aac", ".ogg", ".opus", ".wav", ".flac"]);
    // Audio wins if an episode has both.
    if (audio || video) && (item.audio.is_empty() || (item.video && !video)) {
        item.audio = address;
        item.video = video;
    }
}

fn say_item(item: &mut Item, name: &str, parent: &str, words: &str) {
    let text = squeezed(words);
    if text.is_empty() || !matches!(parent, "item" | "entry") {
        return;
    }
    match name {
        "title" => item.title = plain(words).replace('\n', " "),
        "itunes:title" if item.title.is_empty() => item.title = text,
        "guid" | "id" => item.guid = text,
        // The same thing at several lengths: the longest says the most.
        "description" | "content:encoded" | "itunes:summary" | "summary" | "content" => {
            let about = plain(words);
            if about.len() > item.about.len() {
                item.about = about;
            }
        }
        "pubdate" | "published" | "dc:date" => item.published = when(&text).or(item.published),
        "updated" if item.published.is_none() => item.published = when(&text),
        "itunes:duration" => item.duration_secs = length(&text),
        _ => {}
    }
}

fn keep(feed: &mut Feed, item: Option<Item>, seen: &mut HashSet<String>) {
    let Some(mut item) = item.filter(|i| !i.audio.is_empty()) else { return };
    // Some feeds give all their episodes the same id.
    if item.guid.is_empty() || seen.contains(&item.guid) {
        item.guid = item.audio.clone();
    }
    if !seen.insert(item.guid.clone()) {
        return;
    }
    if item.title.is_empty() {
        item.title = "Untitled episode".into();
    }
    feed.episodes.push(item);
}

/// Seconds, or hours, minutes and seconds with colons.
fn length(s: &str) -> f64 {
    let parts: Option<Vec<f64>> = s.split(':').map(|p| p.trim().parse().ok().filter(|n: &f64| n.is_finite() && *n >= 0.0)).collect();
    parts.filter(|p| p.len() <= 3).map_or(0.0, |p| p.iter().fold(0.0, |sum, n| sum * 60.0 + n))
}

/// Unix seconds.  Dates in feeds are often a little wrong, such as the wrong day of the week.
fn when(s: &str) -> Option<i64> {
    if let Ok(t) = OffsetDateTime::parse(s, &Rfc3339) {
        return Some(t.unix_timestamp());
    }
    let s = s.split_once(',').map_or(s, |(_, rest)| rest);
    let mut w = s.split_whitespace().skip_while(|w| w.starts_with(|c: char| c.is_alphabetic()));
    let day = w.next()?.parse().ok()?;
    let months = ["jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"];
    let month = w.next()?.to_ascii_lowercase();
    let month = months.iter().position(|m| month.starts_with(m))? as u8 + 1;
    let year = match w.next()?.parse().ok()? {
        y @ 0..=69 => y + 2000,
        y @ 70..=99 => y + 1900,
        y => y,
    };
    let date = Date::from_calendar_date(year, Month::try_from(month).ok()?, day).ok()?;
    let clock: Vec<u8> = w.next().unwrap_or("0:0").split(':').map_while(|p| p.parse().ok()).collect();
    let at = |i: usize| clock.get(i).copied().unwrap_or(0);
    let time = Time::from_hms(at(0), at(1), at(2).min(59)).ok()?;
    let zone = w.next().unwrap_or("GMT");
    let minutes = match zone.to_ascii_uppercase().as_str() {
        "EST" | "CDT" => -300,
        "EDT" => -240,
        "CST" | "MDT" => -360,
        "MST" | "PDT" => -420,
        "PST" => -480,
        z => {
            let n = z.trim_start_matches(['+', '-']).replace(':', "").parse::<i32>().unwrap_or(0);
            (n / 100 * 60 + n % 100) * if z.starts_with('-') { -1 } else { 1 }
        }
    };
    let offset = UtcOffset::from_whole_seconds(minutes * 60).unwrap_or(UtcOffset::UTC);
    Some(date.with_time(time).assume_offset(offset).unix_timestamp())
}

/// Web text without its markup, with a line for each paragraph.
fn plain(html: &str) -> String {
    let mut out = String::new();
    let mut rest = html;
    // A line break only means something in text without markup.
    let marked = html.contains("</") || html.contains("<br") || html.contains("<p");
    while let Some(i) = rest.find('<') {
        let (before, tag) = rest.split_at(i);
        out.push_str(&if marked { before.replace(['\n', '\r'], " ") } else { before.to_owned() });
        let is_tag = tag[1..].starts_with(|c: char| c.is_ascii_alphabetic() || c == '/' || c == '!');
        match tag.find('>').filter(|_| is_tag) {
            Some(end) => {
                let name: String = tag[1..end].trim_start_matches('/').chars().take_while(char::is_ascii_alphanumeric).collect();
                if matches!(name.to_ascii_lowercase().as_str(), "p" | "br" | "div" | "li" | "ul" | "ol" | "tr" | "h1" | "h2" | "h3" | "h4" | "h5" | "h6") {
                    out.push('\n');
                }
                rest = &tag[end + 1..];
            }
            None => {
                out.push('<');
                rest = &tag[1..];
            }
        }
    }
    out.push_str(&if marked { rest.replace(['\n', '\r'], " ") } else { rest.to_owned() });
    let out = entities(&out);
    out.lines().map(squeezed).filter(|l| !l.is_empty()).collect::<Vec<_>>().join("\n")
}

/// Turns `&amp;` and the like into what they stand for, and leaves alone what only looks like one.
fn entities(s: &str) -> String {
    let mut out = String::new();
    let mut rest = s;
    while let Some(i) = rest.find('&') {
        out.push_str(&rest[..i]);
        rest = &rest[i..];
        let end = rest.char_indices().take(12).find(|(_, c)| *c == ';').map(|(i, _)| i);
        let known = end.and_then(|end| quick_xml::escape::unescape_with(&rest[..=end], quick_xml::escape::resolve_html5_entity).ok());
        match (known, end) {
            (Some(c), Some(end)) => {
                out.push_str(&c);
                rest = &rest[end + 1..];
            }
            _ => {
                out.push('&');
                rest = &rest[1..];
            }
        }
    }
    out + rest
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{BufRead, BufReader, Write};
    use std::sync::{Arc, Mutex};

    fn rss(items: &str) -> String {
        format!(
            "<?xml version=\"1.0\"?><rss xmlns:itunes=\"i\" version=\"2.0\"><channel><title>Harbor &amp; Fog</title>\
             <itunes:author>Ada Quill</itunes:author><description><![CDATA[<p>Stories</p><p>from the pier</p>]]></description>\
             <image><url>https://x.test/small.png</url><title>Not this</title></image><itunes:image href=\"https://x.test/big.png\"/>{items}</channel></rss>"
        )
    }

    fn item(n: u32) -> String {
        format!("<item><title>Episode {n}</title><guid>g{n}</guid><enclosure url=\"https://x.test/{n}.mp3\" type=\"audio/mpeg\" length=\"5\"/><pubDate>Thu, 0{n} Jan 2026 10:00:00 GMT</pubDate><itunes:duration>1:02:0{n}</itunes:duration></item>")
    }

    #[test]
    fn reads_an_rss_feed() {
        let f = read_feed(&rss(&item(1))).unwrap();
        assert_eq!((f.title.as_str(), f.author.as_deref(), f.about.as_str()), ("Harbor & Fog", Some("Ada Quill"), "Stories\nfrom the pier"));
        assert_eq!(f.picture.as_deref(), Some("https://x.test/big.png"));
        let e = &f.episodes[0];
        assert_eq!((e.title.as_str(), e.guid.as_str(), e.audio.as_str(), e.duration_secs), ("Episode 1", "g1", "https://x.test/1.mp3", 3721.0));
        assert_eq!(e.published, Some(1767261600));
    }

    #[test]
    fn reads_an_atom_feed() {
        let f = read_feed(
            "<feed xmlns=\"http://www.w3.org/2005/Atom\"><title>Fog</title><author><name>Ada</name></author><entry><id>a</id><title>One</title>\
             <published>2026-01-01T10:00:00Z</published><link rel=\"alternate\" href=\"https://x.test/one\"/>\
             <link rel=\"enclosure\" type=\"audio/mpeg\" href=\"https://x.test/one.mp3\"/></entry></feed>",
        )
        .unwrap();
        assert_eq!((f.title.as_str(), f.author.as_deref()), ("Fog", Some("Ada")));
        assert_eq!((f.episodes[0].audio.as_str(), f.episodes[0].published), ("https://x.test/one.mp3", Some(1767261600)));
    }

    #[test]
    fn keeps_what_it_can_of_a_damaged_feed() {
        // Cut off in the third episode.
        let whole = rss(&(item(1) + &item(2) + &item(3)));
        let f = read_feed(&whole[..whole.find("https://x.test/3").unwrap()]).unwrap();
        assert_eq!(f.episodes.len(), 2);
        // An episode that's never closed, a stray end, a bare ampersand and an unknown entity.
        let f = read_feed(&rss(&(item(1).replace("</item>", "") + "</b>" + &item(2).replace("Episode 2", "Salt & Tar &nope;")))).unwrap();
        assert_eq!(f.episodes.iter().map(|e| e.title.as_str()).collect::<Vec<_>>(), ["Episode 1", "Salt & Tar &nope;"]);
        assert_eq!(read_feed("<html><body>Hello</body></html>"), None);
        assert_eq!(read_feed("not a feed"), None);
        assert_eq!(read_feed(""), None);
    }

    #[test]
    fn leaves_out_what_cant_be_played_and_tells_same_ids_apart() {
        let text = "<item><title>Only words</title></item>".to_owned()
            + "<item><enclosure url=\"https://x.test/a.pdf\" type=\"application/pdf\"/></item>"
            + "<item><enclosure url=\"file:///etc/x.mp3\" type=\"audio/mpeg\"/></item>"
            + &item(1)
            + &item(2).replace("g2", "g1")
            + &item(1);
        let f = read_feed(&rss(&text)).unwrap();
        assert_eq!(f.episodes.iter().map(|e| e.guid.as_str()).collect::<Vec<_>>(), ["g1", "https://x.test/2.mp3", "https://x.test/1.mp3"]);
    }

    #[test]
    fn reads_dates_lengths_and_web_text() {
        let ten = Some(1767261600);
        for s in ["Thu, 01 Jan 2026 10:00:00 GMT", "Mon, 1 January 2026 10:00 +0000", "01 Jan 26 05:00:00 EST", "Thu, 01 Jan 2026 11:30:00 +0130", "Thu, 01 Jan 2026 02:00:00 -0800"] {
            assert_eq!(when(s), ten, "{s}");
        }
        assert_eq!(when("yesterday"), None);
        assert_eq!(when("99 Jan 2026"), None);
        assert_eq!((length("90"), length("1:30"), length("1:00:01"), length("soon"), length("-5")), (90.0, 90.0, 3601.0, 0.0, 0.0));
        assert_eq!(plain("<p>One &amp; two</p>\n<ul><li>5 &lt; 6</li></ul>"), "One & two\n5 < 6");
        assert_eq!(plain("a < b\nAT&T"), "a < b\nAT&T");
    }

    #[test]
    fn tidies_addresses() {
        assert_eq!(tidy(" example.com/feed ").unwrap(), "https://example.com/feed");
        assert_eq!(tidy("feed://example.com/a?b=1#c").unwrap(), "https://example.com/a?b=1");
        assert_eq!(tidy("http://example.com").unwrap(), "http://example.com");
        for bad in ["", "hello", "two words.com", "ftp://example.com", "javascript:alert(1)"] {
            assert!(tidy(bad).is_err(), "{bad}");
        }
        assert_eq!(joined("https://x.test/shows/fog?a=1", "feed.xml").unwrap(), "https://x.test/shows/feed.xml");
        assert_eq!(joined("https://x.test", "/feed.xml").unwrap(), "https://x.test/feed.xml");
    }

    /// Answers `/feed` with what's in the mutex, or 304 if it was asked for with the same tag, and `/` with a page that names it.
    fn site(feed: Arc<Mutex<String>>) -> String {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        std::thread::spawn(move || {
            for stream in listener.incoming() {
                let mut stream = stream.unwrap();
                let mut head = String::new();
                let mut r = BufReader::new(stream.try_clone().unwrap());
                while r.read_line(&mut head).unwrap() > 2 {}
                let body = feed.lock().unwrap().clone();
                let tag = format!("\"{}\"", body.len());
                let (status, body) = match head.split(' ').nth(1).unwrap() {
                    "/feed" if head.contains(&tag) => ("304 Not Modified", String::new()),
                    "/feed" => ("200 OK", body),
                    "/" => ("200 OK", "<!DOCTYPE html><html><head><meta charset=utf-8><link rel=alternate type=\"application/rss+xml\" href=\"/feed\"></head><body>a < b</body></html>".into()),
                    "/plain" => ("200 OK", "<html><body>Hi</body></html>".into()),
                    _ => ("404 Not Found", String::new()),
                };
                write!(stream, "HTTP/1.1 {status}\r\nETag: {tag}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}", body.len()).unwrap();
            }
        });
        base
    }

    #[test]
    fn follows_and_finds_new_episodes() {
        let feed = Arc::new(Mutex::new(rss(&(item(1) + &item(2)))));
        let base = site(feed.clone());
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let p = l.follow_podcast(format!("{base}/")).unwrap();
        assert_eq!((p.url.clone(), p.episodes, p.fresh, p.latest), (format!("{base}/feed"), 2, 0, Some(1767348000)));
        assert_eq!(l.follow_podcast(format!("{base}/feed")).unwrap(), p);
        assert_eq!(l.refresh_podcast(p.id).unwrap().len(), 0);

        // The oldest drops out of the feed, one gets another name, and one is new.
        *feed.lock().unwrap() = rss(&(item(2).replace("Episode 2", "Second") + &item(3)));
        assert_eq!(l.refresh_podcast(p.id).unwrap().len(), 1);
        let all = l.episodes(p.id).unwrap();
        assert_eq!(all.iter().map(|e| (e.title.as_str(), e.fresh)).collect::<Vec<_>>(), [("Episode 3", true), ("Second", false), ("Episode 1", false)]);
        assert_eq!(l.podcasts().unwrap()[0].fresh, 1);
        l.podcast_seen(p.id).unwrap();
        assert_eq!(l.podcast(p.id).unwrap().unwrap().fresh, 0);

        // A broken answer takes nothing away.
        *feed.lock().unwrap() = "<html>Down for maintenance</html>".into();
        assert!(matches!(l.refresh_podcast(p.id), Err(PodcastError::NotAFeed)));
        assert_eq!(l.episodes(p.id).unwrap().len(), 3);

        l.unfollow_podcast(p.id).unwrap();
        assert!(l.podcasts().unwrap().is_empty() && l.episodes(p.id).unwrap().is_empty() && l.books().unwrap().is_empty());
        assert_eq!(l.refresh_podcast(p.id).unwrap().len(), 0);
    }

    #[test]
    fn libraries_from_before_downloads_open() {
        let c = Connection::open_in_memory().unwrap();
        c.execute_batch("CREATE TABLE podcasts (id INTEGER PRIMARY KEY, url TEXT NOT NULL UNIQUE, title TEXT NOT NULL, author TEXT, about TEXT NOT NULL, picture TEXT, etag TEXT, modified TEXT);
            INSERT INTO podcasts (url, title, about) VALUES ('u', 'Old', '');").unwrap();
        prepare(&c).unwrap();
        prepare(&c).unwrap();
        assert!(!c.query_row("SELECT auto_download FROM podcasts", [], |r| r.get::<_, bool>(0)).unwrap());
    }

    #[test]
    fn tells_which_episodes_are_new() {
        let feed = Arc::new(Mutex::new(rss(&item(1))));
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let p = l.follow_podcast(format!("{}/feed", site(feed.clone()))).unwrap();
        assert!(!p.auto_download);
        l.set_podcast_auto_download(p.id, true).unwrap();
        *feed.lock().unwrap() = rss(&(item(1) + &item(2) + &item(3)));
        let new: Vec<_> = l.refresh_podcast(p.id).unwrap().into_iter().map(|e| (e.title, e.fresh)).collect();
        assert_eq!(new, [("Episode 3".to_string(), true), ("Episode 2".to_string(), true)]);
        // Reading the feed again keeps the choice.
        assert!(l.podcast(p.id).unwrap().unwrap().auto_download);
        assert_eq!(l.refresh_podcast(p.id).unwrap(), []);
    }

    #[test]
    fn played_episodes_keep_their_place_apart_from_the_books() {
        let base = site(Arc::new(Mutex::new(rss(&(item(1) + &item(2))))));
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let book = l.add_book("Dune".into(), None, "u:dune".into(), 100.0).unwrap();
        l.save_position(book.id, 5.0, 100.0, 10).unwrap();
        let p = l.follow_podcast(format!("{base}/feed")).unwrap();
        let e = l.episodes(p.id).unwrap()[0].clone();
        assert_eq!((e.book_id, e.position_secs, e.picture.as_deref()), (None, 0.0, Some("https://x.test/big.png")));
        let played = l.book_of_episode(e.id).unwrap().unwrap();
        assert_eq!((played.title.as_str(), played.author.as_deref()), ("Episode 2", Some("Harbor & Fog")));
        assert_eq!(l.book_of_episode(e.id).unwrap().unwrap().id, played.id);
        l.save_position(played.id, 40.0, 60.0, 20).unwrap();

        // It's the last thing played, and shows nowhere among the books.
        assert_eq!(l.last_book().unwrap().unwrap().id, played.id);
        assert_eq!(l.books().unwrap().len(), 1);
        assert_eq!(l.books_without_look().unwrap().len(), 1);
        assert_eq!(l.next_book(played.id, crate::shelves::SortBy::Title, true).unwrap(), None);
        let now = l.episode_of_book(played.id).unwrap().unwrap();
        assert_eq!((now.id, now.position_secs, now.duration_secs, now.finished), (e.id, 40.0, 60.0, false));
        assert_eq!(l.episode_of_book(book.id).unwrap(), None);

        // Finishing it isn't finishing a book.
        l.save_position(played.id, 60.0, 60.0, 30).unwrap();
        assert!(l.episodes(p.id).unwrap()[0].finished);
        assert_eq!(l.finished_between(0, i64::MAX).unwrap(), 0);
        assert_eq!(l.last_book().unwrap().unwrap().id, book.id);

        assert_eq!(l.unfollow_podcast(p.id).unwrap(), [played.id]);
        assert_eq!((l.book(played.id).unwrap(), l.books().unwrap().len()), (None, 1));
        assert_eq!(l.book_of_episode(e.id).unwrap(), None);
    }

    #[test]
    fn says_what_is_wrong_with_an_address() {
        let base = site(Arc::new(Mutex::new(rss(""))));
        let l = BookLibrary::open(":memory:".into()).unwrap();
        assert!(matches!(l.follow_podcast(format!("{base}/plain")), Err(PodcastError::NotAFeed)));
        assert!(matches!(l.follow_podcast(format!("{base}/gone")), Err(PodcastError::NotAFeed)));
        assert!(matches!(l.follow_podcast("nothing here".into()), Err(PodcastError::InvalidAddress)));
        assert!(matches!(l.follow_podcast("http://127.0.0.1:1/feed".into()), Err(PodcastError::Unreachable { .. })));
        assert!(l.podcasts().unwrap().is_empty());
    }
}
