//! Audiobookshelf client: sign-in, browsing, streaming addresses and two-way progress sync.
//!
//! Calls block, so run them off the UI thread. Servers from 2.26 hand out access tokens that last
//! an hour plus a refresh token that changes on every use; older ones hand out one permanent token.

use crate::library::{Book, BookLibrary, LibraryError};
use crate::Chapter;
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use serde_json::{json, Value};
use std::net::IpAddr;
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use ureq::http::{Method, Request};
use ureq::{Agent, ResponseExt};

const TIMEOUT: Duration = Duration::from_secs(20);
/// Looking a book's progress up holds playback, so it gives up sooner.
const PROGRESS_TIMEOUT: Duration = Duration::from_secs(5);
/// Refresh a token this long before it expires.
const EXPIRY_MARGIN_SECS: i64 = 120;
/// Expanded items of long books (hundreds of files) run to several megabytes.
const MAX_BODY: u64 = 64 * 1024 * 1024;

#[derive(Debug, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum AbsError {
    #[error("That server address isn't valid.")]
    InvalidAddress,
    #[error("No Audiobookshelf server answered at that address.")]
    NotAudiobookshelf,
    #[error("The username or password is wrong.")]
    BadCredentials,
    #[error("This server only allows single sign-on, which Talewind doesn't support yet.")]
    PasswordSignInDisabled,
    #[error("Your Audiobookshelf sign-in has expired. Sign in again.")]
    SessionExpired,
    #[error("Can't reach the Audiobookshelf server.")]
    Unreachable { detail: String },
    #[error("The book is no longer on the server.")]
    NotFound,
    #[error("The Audiobookshelf server refused the request ({status}).")]
    Refused { status: u16 },
    #[error("The Audiobookshelf server sent an answer Talewind doesn't understand.")]
    BadResponse,
    #[error("Talewind's library couldn't be updated.")]
    Library { detail: String },
}

impl From<LibraryError> for AbsError {
    fn from(e: LibraryError) -> Self {
        AbsError::Library { detail: e.to_string() }
    }
}

/// A signed-in account. Holds secrets: keep it in encrypted storage. (No `Debug`, so it can't be logged.)
#[derive(Clone, PartialEq, uniffi::Record)]
pub struct AbsSession {
    pub server_url: String,
    pub user_id: String,
    pub username: String,
    pub access_token: String,
    /// Missing on servers older than 2.26, whose access token never expires.
    pub refresh_token: Option<String>,
}

/// Where the app keeps the session. Called whenever the server replaces the tokens: the old
/// refresh token stops working soon after, so the new session must be stored right away.
#[uniffi::export(with_foreign)]
pub trait AbsSessionStore: Send + Sync {
    fn save(&self, session: AbsSession);
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct AbsLibrary {
    pub id: String,
    pub name: String,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct AbsItem {
    pub id: String,
    pub title: String,
    pub author: Option<String>,
    pub duration_secs: f64,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct AbsPage {
    pub items: Vec<AbsItem>,
    pub has_more: bool,
}

/// One audio file of a book, in play order.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct AbsTrack {
    pub url: String,
    /// Where the file starts within the whole book.
    pub start_secs: f64,
    pub duration_secs: f64,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct TrackPosition {
    pub index: u32,
    pub offset_secs: f64,
}

/// The file, and the place in it, for a position in the whole book.
#[uniffi::export]
pub fn track_at(tracks: &[AbsTrack], book_secs: f64) -> TrackPosition {
    let index = tracks.iter().rposition(|t| book_secs >= t.start_secs).unwrap_or(0);
    let offset_secs = tracks.get(index).map_or(0.0, |t| (book_secs - t.start_secs).clamp(0.0, t.duration_secs.max(0.0)));
    TrackPosition { index: index as u32, offset_secs }
}

/// Signs in with a username and password. `address` may leave out `http://` or `https://`.
#[uniffi::export]
pub fn abs_sign_in(address: String, username: String, password: String) -> Result<AbsSession, AbsError> {
    let agent = agent();
    let base = normalize_address(&address)?;

    let probe = Request::get(format!("{base}/status")).body(()).map_err(|_| AbsError::InvalidAddress)?;
    let mut res = agent.run(probe).map_err(unreachable)?;
    // A proxy may have sent http:// on to https://. Use the address that answered from here on, so
    // the password and the audio requests don't depend on a redirect.
    let base = res.get_uri().to_string().split(['?', '#']).next().and_then(|u| u.strip_suffix("/status")).map(str::to_owned).unwrap_or(base);
    if !res.status().is_success() {
        return Err(AbsError::NotAudiobookshelf);
    }
    let status = res.body_mut().read_json::<Value>().map_err(|_| AbsError::NotAudiobookshelf)?;
    if status.get("isInit").is_none() {
        return Err(AbsError::NotAudiobookshelf);
    }
    let methods = status["authMethods"].as_array().map(Vec::as_slice).unwrap_or_default();
    if !methods.is_empty() && !methods.iter().any(|m| m == "local") {
        return Err(AbsError::PasswordSignInDisabled);
    }

    let mut res = agent
        .post(format!("{base}/login"))
        .header("x-return-tokens", "true")
        .send_json(json!({ "username": username, "password": password }))
        .map_err(unreachable)?;
    match res.status().as_u16() {
        200..=299 => {}
        401 => return Err(AbsError::BadCredentials),
        status => return Err(AbsError::Refused { status }),
    }
    let body: Value = res.body_mut().with_config().limit(MAX_BODY).read_json().map_err(|_| AbsError::BadResponse)?;
    session_from(&body["user"], base)
}

fn session_from(user: &Value, server_url: String) -> Result<AbsSession, AbsError> {
    let refresh_token = text(&user["refreshToken"]);
    // Without a refresh token the hourly one is no use: older servers' permanent token is.
    let access_token = match refresh_token {
        Some(_) => text(&user["accessToken"]),
        None => text(&user["token"]).or_else(|| text(&user["accessToken"])),
    };
    Ok(AbsSession {
        server_url,
        user_id: text(&user["id"]).ok_or(AbsError::BadResponse)?,
        username: text(&user["username"]).unwrap_or_default(),
        access_token: access_token.ok_or(AbsError::BadResponse)?,
        refresh_token,
    })
}

#[derive(uniffi::Object)]
pub struct AbsClient {
    agent: Agent,
    server_url: String,
    /// Held during a refresh, so requests that expire together refresh once.
    session: Mutex<AbsSession>,
    store: Arc<dyn AbsSessionStore>,
}

#[uniffi::export]
impl AbsClient {
    #[uniffi::constructor]
    pub fn new(session: AbsSession, store: Arc<dyn AbsSessionStore>) -> Self {
        Self { agent: agent(), server_url: session.server_url.clone(), session: Mutex::new(session), store }
    }

    pub fn server_url(&self) -> String {
        self.server_url.clone()
    }

    /// A token good for at least the next couple of minutes, for the `Authorization: Bearer` header
    /// of audio requests. Only for addresses where `owns_url` is true.
    pub fn access_token(&self) -> Result<String, AbsError> {
        let mut s = self.session.lock().unwrap();
        if token_expiry(&s.access_token).is_some_and(|exp| exp - now_secs() < EXPIRY_MARGIN_SECS) {
            self.refresh(&mut s)?;
        }
        Ok(s.access_token.clone())
    }

    /// Whether `url` is on this server, so it may be sent the token.
    pub fn owns_url(&self, url: String) -> bool {
        url.strip_prefix(&self.server_url).is_some_and(|rest| rest.starts_with('/'))
    }

    pub fn cover_url(&self, item_id: String) -> String {
        format!("{}/api/items/{}/cover?width=400", self.server_url, encode(&item_id))
    }

    /// The server's book libraries (podcast libraries are left out).
    pub fn libraries(&self) -> Result<Vec<AbsLibrary>, AbsError> {
        let v = self.get("/api/libraries")?;
        Ok(v["libraries"]
            .as_array()
            .ok_or(AbsError::BadResponse)?
            .iter()
            .filter(|l| l["mediaType"] == "book")
            .filter_map(|l| Some(AbsLibrary { id: text(&l["id"])?, name: text(&l["name"])? }))
            .collect())
    }

    /// One page of a library, by title. Pages count from 0.
    pub fn items(&self, library_id: String, page: u32, limit: u32) -> Result<AbsPage, AbsError> {
        let v = self.get(&format!(
            "/api/libraries/{}/items?minified=1&sort=media.metadata.title&limit={limit}&page={page}",
            encode(&library_id)
        ))?;
        let results = v["results"].as_array().ok_or(AbsError::BadResponse)?;
        let total = v["total"].as_u64().unwrap_or(0);
        Ok(AbsPage { items: books_in(results.iter()), has_more: (page as u64 + 1) * (limit as u64) < total })
    }

    pub fn search(&self, library_id: String, query: String) -> Result<Vec<AbsItem>, AbsError> {
        let v = self.get(&format!("/api/libraries/{}/search?limit=50&q={}", encode(&library_id), encode(&query)))?;
        Ok(books_in(v["book"].as_array().ok_or(AbsError::BadResponse)?.iter().map(|m| &m["libraryItem"])))
    }

    /// Books this account has started and not finished, most recent first.
    pub fn in_progress(&self) -> Result<Vec<AbsItem>, AbsError> {
        let v = self.get("/api/me/items-in-progress?limit=25")?;
        Ok(books_in(v["libraryItems"].as_array().ok_or(AbsError::BadResponse)?.iter()))
    }

    /// The book's audio files. Ask right before playing: a file's address changes when it's replaced.
    pub fn tracks(&self, item_id: String) -> Result<Vec<AbsTrack>, AbsError> {
        let id = encode(&item_id);
        let v = self.get(&format!("/api/items/{id}?expanded=1"))?;
        let mut start = 0.0;
        let mut tracks = Vec::new();
        for t in v["media"]["tracks"].as_array().ok_or(AbsError::BadResponse)? {
            let ino = text(&t["ino"]).ok_or(AbsError::BadResponse)?;
            let duration_secs = t["duration"].as_f64().unwrap_or(0.0);
            tracks.push(AbsTrack {
                url: format!("{}/api/items/{id}/file/{}", self.server_url, encode(&ino)),
                start_secs: t["startOffset"].as_f64().unwrap_or(start),
                duration_secs,
            });
            start += duration_secs;
        }
        if tracks.is_empty() { Err(AbsError::NotFound) } else { Ok(tracks) }
    }

    /// The book's chapters, over the whole book.
    pub fn chapters(&self, item_id: String) -> Result<Vec<Chapter>, AbsError> {
        let v = self.get(&format!("/api/items/{}?expanded=1", encode(&item_id)))?;
        Ok(v["media"]["chapters"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(|c| {
                let (start, end) = (c["start"].as_f64()?, c["end"].as_f64()?);
                Some(Chapter { title: c["title"].as_str().unwrap_or_default().trim().to_owned(), start, duration: (end - start).max(0.0) })
            })
            .collect())
    }

    /// Settles one book with the server and returns it as it now stands. Progress made here that the
    /// server hasn't seen is sent, unless the book was played later on another device, whose place
    /// then wins. Books that aren't from the server come back unchanged.
    pub fn sync_book(&self, library: Arc<BookLibrary>, book_id: i64) -> Result<Book, AbsError> {
        let book = library.book(book_id)?.ok_or(AbsError::NotFound)?;
        let Some(item_id) = book.remote_item.clone() else { return Ok(book) };
        match decide(&book, self.progress(&item_id)?) {
            SyncAction::Push => self.push(&library, &book, &item_id)?,
            SyncAction::Pull(r) => library.apply_remote(&book, r.position_secs, r.finished, r.updated_ms / 1000)?,
            SyncAction::Nothing => {}
        }
        library.book(book_id)?.ok_or(AbsError::NotFound)
    }

    /// Settles every server book except `playing`, whose place the player owns. A book the server no
    /// longer has is skipped; any other failure stops, and the rest waits for the next sync.
    pub fn sync_all(&self, library: Arc<BookLibrary>, playing: Option<i64>) -> Result<(), AbsError> {
        for b in library.books()? {
            if b.remote_item.is_none() || Some(b.id) == playing {
                continue;
            }
            match self.sync_book(library.clone(), b.id) {
                Ok(_) | Err(AbsError::NotFound) | Err(AbsError::Refused { .. }) => {}
                Err(e) => return Err(e),
            }
        }
        Ok(())
    }

    /// Sends the position of the book being played, if it changed since the last send.
    pub fn push_progress(&self, library: Arc<BookLibrary>, book_id: i64) -> Result<(), AbsError> {
        let Some(book) = library.book(book_id)?.filter(|b| b.sync_pending) else { return Ok(()) };
        match &book.remote_item {
            Some(item_id) => self.push(&library, &book, item_id),
            None => Ok(()),
        }
    }

    /// Ends the session on the server. Signing out goes ahead here even if this fails.
    pub fn sign_out(&self) -> Result<(), AbsError> {
        let s = self.session.lock().unwrap();
        let mut req = self.agent.post(format!("{}/logout", self.server_url)).header("Authorization", bearer(&s.access_token));
        if let Some(r) = &s.refresh_token {
            req = req.header("x-refresh-token", r);
        }
        req.send_empty().map_err(unreachable)?;
        Ok(())
    }
}

impl AbsClient {
    fn get(&self, path: &str) -> Result<Value, AbsError> {
        self.request(Method::GET, path, None, TIMEOUT)
    }

    /// Sends a signed-in request; on a 401 it refreshes the token and tries once more.
    fn request(&self, method: Method, path: &str, body: Option<&Value>, timeout: Duration) -> Result<Value, AbsError> {
        let mut token = self.access_token()?;
        for attempt in 0..2 {
            let req = Request::builder()
                .method(method.clone())
                .uri(format!("{}{path}", self.server_url))
                .header("Authorization", bearer(&token))
                .header("Content-Type", "application/json")
                .body(body.map(Value::to_string).unwrap_or_default())
                .map_err(|_| AbsError::InvalidAddress)?;
            // GET must go out without a body, not with an empty one.
            let sent = if body.is_some() {
                self.agent.run(self.agent.configure_request(req).timeout_global(Some(timeout)).build())
            } else {
                self.agent.run(self.agent.configure_request(req.map(|_| ())).timeout_global(Some(timeout)).build())
            };
            let mut res = sent.map_err(unreachable)?;
            match res.status().as_u16() {
                // PATCH answers a plain "OK".
                200..=299 if body.is_some() => return Ok(Value::Null),
                200..=299 => return res.body_mut().with_config().limit(MAX_BODY).read_json().map_err(|_| AbsError::BadResponse),
                401 if attempt == 0 => token = self.replace_token(&token)?,
                401 => break,
                404 => return Err(AbsError::NotFound),
                status => return Err(AbsError::Refused { status }),
            }
        }
        Err(AbsError::SessionExpired)
    }

    /// The token to use after the server rejected `rejected`.
    fn replace_token(&self, rejected: &str) -> Result<String, AbsError> {
        let mut s = self.session.lock().unwrap();
        // Another request may have refreshed it meanwhile.
        if s.access_token == rejected {
            self.refresh(&mut s)?;
        }
        Ok(s.access_token.clone())
    }

    fn refresh(&self, s: &mut AbsSession) -> Result<(), AbsError> {
        let old = s.refresh_token.as_deref().ok_or(AbsError::SessionExpired)?;
        let mut res = self
            .agent
            .post(format!("{}/auth/refresh", self.server_url))
            .header("x-refresh-token", old)
            .send_empty()
            .map_err(unreachable)?;
        match res.status().as_u16() {
            200..=299 => {}
            401 => return Err(AbsError::SessionExpired),
            status => return Err(AbsError::Refused { status }),
        }
        let body: Value = res.body_mut().with_config().limit(MAX_BODY).read_json().map_err(|_| AbsError::BadResponse)?;
        s.access_token = text(&body["user"]["accessToken"]).ok_or(AbsError::BadResponse)?;
        if let Some(r) = text(&body["user"]["refreshToken"]) {
            s.refresh_token = Some(r);
        }
        self.store.save(s.clone());
        Ok(())
    }

    /// The account's progress on an item; `None` if it was never started.
    fn progress(&self, item_id: &str) -> Result<Option<RemoteProgress>, AbsError> {
        match self.request(Method::GET, &format!("/api/me/progress/{}", encode(item_id)), None, PROGRESS_TIMEOUT) {
            Ok(v) => Ok(Some(RemoteProgress {
                position_secs: v["currentTime"].as_f64().unwrap_or(0.0),
                finished: v["isFinished"].as_bool().unwrap_or(false),
                updated_ms: v["lastUpdate"].as_i64().ok_or(AbsError::BadResponse)?,
            })),
            Err(AbsError::NotFound) => Ok(None),
            Err(e) => Err(e),
        }
    }

    fn push(&self, library: &BookLibrary, book: &Book, item_id: &str) -> Result<(), AbsError> {
        let mut body = json!({
            "currentTime": book.position_secs,
            "duration": book.duration_secs,
            "progress": book.progress(),
            "lastUpdate": book.last_played_at.unwrap_or_else(now_secs) * 1000,
        });
        // Never send `false`: for a finished book the server answers it by going back to 0:00 and
        // ignoring currentTime. A new currentTime is enough to un-finish it.
        if book.finished {
            body["isFinished"] = json!(true);
        }
        self.request(Method::PATCH, &format!("/api/me/progress/{}", encode(item_id)), Some(&body), TIMEOUT)?;
        Ok(library.mark_synced(book)?)
    }
}

#[derive(Debug, Clone, PartialEq)]
struct RemoteProgress {
    position_secs: f64,
    finished: bool,
    updated_ms: i64,
}

#[derive(Debug, PartialEq)]
enum SyncAction {
    Push,
    Pull(RemoteProgress),
    Nothing,
}

fn decide(local: &Book, remote: Option<RemoteProgress>) -> SyncAction {
    match remote {
        None if local.sync_pending => SyncAction::Push,
        None => SyncAction::Nothing,
        // The server keeps milliseconds, this library whole seconds.
        Some(r) if local.sync_pending && local.last_played_at.is_some_and(|t| t >= r.updated_ms / 1000) => SyncAction::Push,
        // Nothing unsent here, so the server is right whatever the two clocks say.
        Some(r) => SyncAction::Pull(r),
    }
}

fn agent() -> Agent {
    Agent::config_builder()
        .timeout_global(Some(TIMEOUT))
        .http_status_as_error(false)
        .user_agent("Talewind")
        .build()
        .into()
}

fn unreachable(e: ureq::Error) -> AbsError {
    AbsError::Unreachable { detail: e.to_string() }
}

fn bearer(token: &str) -> String {
    format!("Bearer {token}")
}

fn now_secs() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_secs() as i64)
}

fn text(v: &Value) -> Option<String> {
    v.as_str().filter(|s| !s.is_empty()).map(str::to_owned)
}

/// Percent-encodes everything but unreserved characters (`+` in a query would arrive as a space).
fn encode(s: &str) -> String {
    s.bytes()
        .map(|b| match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'.' | b'_' | b'~' => (b as char).to_string(),
            _ => format!("%{b:02X}"),
        })
        .collect()
}

/// When a JWT expires; `None` for tokens that don't.
fn token_expiry(token: &str) -> Option<i64> {
    let payload = URL_SAFE_NO_PAD.decode(token.split('.').nth(1)?).ok()?;
    serde_json::from_slice::<Value>(&payload).ok()?["exp"].as_i64()
}

/// Books with audio among the server's items (minified or expanded); ebooks and podcasts are left out.
fn books_in<'a>(items: impl Iterator<Item = &'a Value>) -> Vec<AbsItem> {
    items
        .filter(|i| i["mediaType"] == "book")
        .filter_map(|i| {
            let (media, meta) = (&i["media"], &i["media"]["metadata"]);
            let duration_secs = media["duration"].as_f64().filter(|d| *d > 0.0)?;
            let author = text(&meta["authorName"]).or_else(|| {
                let names: Vec<_> = meta["authors"].as_array()?.iter().filter_map(|a| text(&a["name"])).collect();
                (!names.is_empty()).then(|| names.join(", "))
            });
            Some(AbsItem { id: text(&i["id"])?, title: text(&meta["title"]).unwrap_or_else(|| "Untitled".into()), author, duration_secs })
        })
        .collect()
}

/// A base address without a trailing slash. With no scheme typed, home-network addresses get
/// `http://` and anything else `https://`, so a password never goes over the internet in the clear
/// unless the person typed `http://` themselves.
fn normalize_address(input: &str) -> Result<String, AbsError> {
    let input = input.trim();
    let lower = input.to_ascii_lowercase();
    let full = if lower.starts_with("http://") || lower.starts_with("https://") {
        input.to_owned()
    } else if input.contains("://") {
        return Err(AbsError::InvalidAddress);
    } else {
        format!("{}://{input}", if is_home_host(input) { "http" } else { "https" })
    };
    let uri: ureq::http::Uri = full.parse().map_err(|_| AbsError::InvalidAddress)?;
    let authority = uri.authority().filter(|a| !a.host().is_empty() && !a.as_str().contains('@')).ok_or(AbsError::InvalidAddress)?;
    let scheme = uri.scheme_str().ok_or(AbsError::InvalidAddress)?;
    let path = uri.path().trim_end_matches('/');
    let path = path.strip_suffix("/login").unwrap_or(path);
    Ok(format!("{scheme}://{}{path}", authority.as_str().to_ascii_lowercase()))
}

fn is_home_host(address: &str) -> bool {
    let authority = address.split('/').next().unwrap_or_default();
    let host = match authority.strip_prefix('[') {
        Some(v6) => v6.split(']').next().unwrap_or_default(),
        None => authority.split(':').next().unwrap_or_default(),
    };
    match host.parse::<IpAddr>() {
        // 100.64.0.0/10 is what Tailscale uses.
        Ok(IpAddr::V4(ip)) => {
            ip.is_private() || ip.is_loopback() || ip.is_link_local() || (ip.octets()[0] == 100 && ip.octets()[1] & 0xC0 == 64)
        }
        Ok(IpAddr::V6(ip)) => ip.is_loopback() || (ip.segments()[0] & 0xFE00) == 0xFC00 || (ip.segments()[0] & 0xFFC0) == 0xFE80,
        Err(_) => !host.contains('.') || host.ends_with(".local") || host.ends_with(".lan"),
    }
}

#[cfg(test)]
#[path = "audiobookshelf_tests.rs"]
mod tests;
