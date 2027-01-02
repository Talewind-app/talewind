//! Audiobook servers: Audiobookshelf, Jellyfin and Plex.
//!
//! One client type covers all three, so the app has one way to sign in, browse, stream and sync.
//! What each server does its own way is in its module. Music servers have a client of their own, in
//! `subsonic`, because songs have no progress, chapters or series. Calls block, so run them off the UI thread.

mod audiobookshelf;
mod jellyfin;
mod plex;
pub(crate) mod subsonic;

use crate::library::{Book, BookLibrary, LibraryError};
use crate::pdfs::NamedFile;
use crate::Chapter;
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use serde_json::Value;
use std::collections::HashMap;
use std::net::IpAddr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use ureq::http::{HeaderName, HeaderValue, Method, Request, StatusCode};
use ureq::Agent;

const TIMEOUT: Duration = Duration::from_secs(20);
/// Looking a book's progress up holds playback, so it gives up sooner.
const PROGRESS_TIMEOUT: Duration = Duration::from_secs(5);
/// For finding out which address a server answers at. Just after a change of network, looking up a name
/// can take several seconds by itself.
const FIND_TIMEOUT: Duration = Duration::from_secs(12);
/// How much longer a better address gets once another has answered.
const BETTER_WAIT: Duration = Duration::from_secs(1);
/// Servers out of reach often don't refuse a connection but leave it hanging.
const CONNECT_TIMEOUT: Duration = Duration::from_secs(8);
/// Expanded items of long books (hundreds of files) run to several megabytes.
const MAX_BODY: u64 = 64 * 1024 * 1024;
const APP_VERSION: &str = env!("CARGO_PKG_VERSION");

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, uniffi::Enum)]
pub enum ServerKind {
    Audiobookshelf,
    Jellyfin,
    Plex,
}

impl ServerKind {
    pub(crate) const ALL: [ServerKind; 3] = [ServerKind::Audiobookshelf, ServerKind::Jellyfin, ServerKind::Plex];

    /// The kind of the account with this id: `abs` for the first Audiobookshelf server, and
    /// `abs-<something>` for more of them.
    pub(crate) fn of_account(account: &str) -> Option<Self> {
        let scheme = account.split('-').next();
        Self::ALL.into_iter().find(|k| Some(k.scheme()) == scheme)
    }

    /// The id of the first account of this kind. Its books have it in their library address, as in `abs:<item id>`.
    pub(crate) fn scheme(self) -> &'static str {
        match self {
            ServerKind::Audiobookshelf => "abs",
            ServerKind::Jellyfin => "jellyfin",
            ServerKind::Plex => "plex",
        }
    }

    fn name(self) -> &'static str {
        match self {
            ServerKind::Audiobookshelf => "Audiobookshelf",
            ServerKind::Jellyfin => "Jellyfin",
            ServerKind::Plex => "Plex",
        }
    }
}

#[derive(Debug, Clone, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum ServerError {
    #[error("That server address isn't valid.")]
    InvalidAddress,
    #[error("\"{name}\" isn't a valid header name, or its value has characters a header can't hold.")]
    InvalidHeader { name: String },
    #[error("No {kind} server answered at that address.")]
    WrongServer { kind: &'static str },
    #[error("Cloudflare Access is blocking this server. It needs two headers, CF-Access-Client-Id and CF-Access-Client-Secret, with the values of your service token.")]
    CloudflareAccess,
    #[error("The username or password is wrong.")]
    BadCredentials,
    #[error("This server only allows single sign-on, so use the button for that.")]
    PasswordSignInDisabled,
    #[error("Single sign-on is turned off on this server. Use your username and password.")]
    SingleSignOnDisabled,
    #[error("The server doesn't know Talewind yet. Its admin has to add {address} to \"Allowed Mobile Redirect URIs\" in Audiobookshelf's authentication settings.")]
    AppNotAllowed { address: &'static str },
    #[error("The sign-in didn't work, or took too long. Try again.")]
    SingleSignOnFailed,
    #[error("Quick Connect is turned off on this server. Use your username and password.")]
    CodeSignInDisabled,
    #[error("The code has expired. Get a new one.")]
    CodeExpired,
    #[error("This Plex account has no server Talewind can reach.")]
    NoPlexServer,
    #[error("Your {kind} sign-in has expired. Sign in again.")]
    SessionExpired { kind: &'static str },
    #[error("Can't reach the {kind} server.")]
    Unreachable { kind: &'static str, detail: String },
    #[error("This is another {kind} server, or it doesn't accept your sign-in.")]
    OtherServer { kind: &'static str },
    #[error("Plex isn't keeping your place. Turn on \"Store track progress\" in the library's advanced settings in Plex.")]
    PlaceNotKept,
    #[error("The book is no longer on the server.")]
    NotFound,
    #[error("That's no longer on the server.")]
    MusicNotFound,
    #[error("This server doesn't let apps sign in with a username and password in the safe way Talewind needs.")]
    TokenSignInRefused,
    #[error("The {kind} server refused the request ({status}).")]
    Refused { kind: &'static str, status: u16 },
    #[error("The {kind} server sent an answer Talewind doesn't understand.")]
    BadResponse { kind: &'static str },
    #[error("Talewind's library couldn't be updated.")]
    Library { detail: String },
}

type Result<T> = std::result::Result<T, ServerError>;

impl From<LibraryError> for ServerError {
    fn from(e: LibraryError) -> Self {
        ServerError::Library { detail: e.to_string() }
    }
}

/// An extra header for every request to a server, such as a Cloudflare Access service token.
/// (No `Debug`: the value is usually a secret.)
#[derive(Clone, PartialEq, uniffi::Record)]
pub struct ServerHeader {
    pub name: String,
    pub value: String,
}

/// A signed-in account. Holds secrets: keep it in encrypted storage. (No `Debug`, so it can't be logged.)
#[derive(Clone, PartialEq, uniffi::Record)]
pub struct ServerSession {
    pub kind: ServerKind,
    /// The one of `addresses` in use.
    pub server_url: String,
    /// All the addresses of the server, the preferred one first: at home and away, say.
    pub addresses: Vec<String>,
    /// Plex's id for the server. Its item ids are only unique within one server.
    pub server_id: Option<String>,
    pub user_id: String,
    pub username: String,
    pub access_token: String,
    /// Only Audiobookshelf 2.26 and later.
    pub refresh_token: Option<String>,
    pub headers: Vec<ServerHeader>,
    /// Identifies this installation to Jellyfin and Plex. The token belongs to it.
    pub device_id: String,
}

impl ServerSession {
    /// The extra headers for requests to `base`. They're for the gate in front of an outside address, so
    /// a server that has one doesn't get them at a home address, where they'd often go unencrypted.
    fn extra(&self, base: &str) -> &[ServerHeader] {
        let gated_elsewhere = is_home_url(base) && self.addresses.iter().any(|a| !is_home_url(a));
        if gated_elsewhere { &[] } else { &self.headers }
    }
}

/// The kind of server an account id is for, if it is one.
#[uniffi::export]
pub fn server_account_kind(account: String) -> Option<ServerKind> {
    ServerKind::of_account(&account)
}

/// An id for another account of this kind: the plain one if it's free, which is what every account had
/// when there could only be one of each kind, and otherwise one with `unique` in it.
#[uniffi::export]
pub fn new_server_account(kind: ServerKind, taken: Vec<String>, unique: String) -> String {
    let first = kind.scheme();
    if taken.iter().any(|t| t == first) { format!("{first}-{unique}") } else { first.to_owned() }
}

/// How an address of a server did when it was tried.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct AddressCheck {
    /// Complete, and moved on to where the server said it is.
    pub address: String,
    /// Null when the server answered there.
    pub problem: Option<String>,
}

/// Where the app keeps the session. Called whenever the server replaces the tokens: the old
/// refresh token stops working soon after, so the new session must be stored right away.
#[uniffi::export(with_foreign)]
pub trait ServerSessionStore: Send + Sync {
    fn save(&self, session: ServerSession);
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ServerLibrary {
    pub id: String,
    pub name: String,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ServerItem {
    pub id: String,
    pub title: String,
    pub author: Option<String>,
    /// 0 when the server's lists don't say (Plex).
    pub duration_secs: f64,
    /// The book's number in the series being listed, as the server writes it ("2", "1.5").
    pub series_number: Option<String>,
    /// The series it's in, with its number in each, as in "Dune #1, Classics". Only Audiobookshelf says.
    pub series: Option<String>,
}

/// Books that a server suggests, such as the next ones in series the person has started.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ServerShelf {
    pub name: String,
    pub items: Vec<ServerItem>,
}

#[derive(Debug, Clone, Copy, PartialEq, uniffi::Enum)]
pub enum ServerGrouping {
    Author,
    Series,
}

/// An author or a series.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ServerGroup {
    pub id: String,
    pub name: String,
    /// Unknown when the server's lists don't say.
    pub books: Option<u32>,
}

/// A series that a book is in.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ServerSeries {
    pub library_id: String,
    pub group: ServerGroup,
    /// The book's number in it, as the server writes it.
    pub number: Option<String>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ServerGroupPage {
    pub groups: Vec<ServerGroup>,
    pub has_more: bool,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ServerPage {
    pub items: Vec<ServerItem>,
    pub has_more: bool,
}

/// One audio file of a book, in play order.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ServerTrack {
    pub url: String,
    /// Where the file starts within the whole book.
    pub start_secs: f64,
    pub duration_secs: f64,
}

#[derive(Debug, Clone, PartialEq)]
struct RemoteProgress {
    position_secs: f64,
    finished: bool,
    updated_ms: i64,
}

/// What a sign-in talks to before there is a session.
#[derive(Clone)]
struct Door {
    kind: ServerKind,
    agent: Agent,
    base: String,
    headers: Vec<ServerHeader>,
    device_id: String,
}

impl Door {
    fn new(kind: ServerKind, address: &str, headers: Vec<ServerHeader>, device_id: String) -> Result<Self> {
        Ok(Self { kind, agent: agent(), base: normalize_address(address)?, headers: clean_headers(headers)?, device_id })
    }

    /// Makes sure that the right kind of server is behind it.
    fn probe(&mut self, timeout: Duration) -> Result<()> {
        match self.kind {
            ServerKind::Audiobookshelf => audiobookshelf::probe(self, timeout).map(|_| ()),
            ServerKind::Jellyfin => jellyfin::probe(self, timeout),
            ServerKind::Plex => self.fetch("/identity", timeout).map(|_| ()),
        }
    }

    /// Fetches a page that says what the server is. If the server sends http:// on to https://, later
    /// requests go there directly, so neither the password nor the audio depends on a redirect.
    fn fetch(&mut self, path: &str, timeout: Duration) -> Result<Value> {
        for _ in 0..3 {
            let url = format!("{}{path}", self.base);
            let reply = exchange(&self.agent, self.kind.name(), Method::GET, &url, &self.headers, &[], None, timeout)?;
            if let Some(next) = reply.location.as_deref().and_then(|l| same_host_base(&url, l, path)) {
                self.base = next;
                continue;
            }
            if !reply.status.is_success() {
                break;
            }
            return serde_json::from_str(&reply.body).map_err(|_| ServerError::WrongServer { kind: self.kind.name() });
        }
        Err(ServerError::WrongServer { kind: self.kind.name() })
    }

    fn post(&self, path: &str, own: &[(&str, String)], body: Value) -> Result<Reply> {
        exchange(&self.agent, self.kind.name(), Method::POST, &format!("{}{path}", self.base), &self.headers, own, Some(&body), TIMEOUT)
    }

    fn session(self, user_id: String, username: String, access_token: String) -> ServerSession {
        ServerSession {
            kind: self.kind,
            addresses: vec![self.base.clone()],
            server_url: self.base,
            server_id: None,
            user_id,
            username,
            access_token,
            refresh_token: None,
            headers: self.headers,
            device_id: self.device_id,
        }
    }
}

/// The door that opens, for a server with one or more addresses, and all the addresses. With several,
/// the first that answers is used, and the door only has the headers that are meant for its address.
fn find_door(kind: ServerKind, addresses: &[String], headers: Vec<ServerHeader>, device_id: &str) -> Result<(Door, Vec<String>)> {
    let mut doors = Vec::new();
    for a in addresses.iter().filter(|a| !a.trim().is_empty()) {
        doors.push(Door::new(kind, a, headers.clone(), device_id.to_owned())?);
    }
    let Some(first) = doors.first().cloned() else { return Err(ServerError::InvalidAddress) };
    if doors.len() == 1 {
        return Ok((first.clone(), vec![first.base]));
    }
    let outside = doors.iter().any(|d| !is_home_url(&d.base));
    let mut all: Vec<String> = doors.iter().map(|d| d.base.clone()).collect();
    let (tell, answers) = std::sync::mpsc::channel();
    for (i, mut d) in doors.into_iter().enumerate() {
        if outside && is_home_url(&d.base) {
            d.headers.clear();
        }
        let tell = tell.clone();
        // As long as a sign-in with one address gets.
        std::thread::spawn(move || {
            let _ = tell.send((i, d.probe(TIMEOUT), d));
        });
    }
    drop(tell);
    let mut waiting = vec![true; all.len()];
    let mut best: Option<(usize, Door)> = None;
    // The address that only needs a fix says more than the one that's out of reach.
    let mut problem = None;
    let mut until = Instant::now() + TIMEOUT * 2;
    while let Ok((i, result, door)) = answers.recv_timeout(until.saturating_duration_since(Instant::now())) {
        waiting[i] = false;
        all[i] = door.base.clone();
        match result {
            Ok(()) => {
                if best.is_none() {
                    until = Instant::now() + BETTER_WAIT;
                }
                if best.as_ref().is_none_or(|(b, _)| i < *b) {
                    best = Some((i, door));
                }
            }
            Err(e) if problem.is_none() || matches!(problem, Some(ServerError::Unreachable { .. })) => problem = Some(e),
            Err(_) => {}
        }
        if best.as_ref().is_some_and(|(b, _)| !waiting[..*b].contains(&true)) {
            break;
        }
    }
    if let Some((_, door)) = best {
        return Ok((door, distinct(all)));
    }
    Err(problem.unwrap_or(ServerError::InvalidAddress))
}

fn distinct(addresses: impl IntoIterator<Item = String>) -> Vec<String> {
    let mut all: Vec<String> = Vec::new();
    for a in addresses {
        if !all.contains(&a) {
            all.push(a);
        }
    }
    all
}

/// Signs in with a username and password (Audiobookshelf and Jellyfin). `addresses` are those of one
/// server, the preferred one first, and may leave out `http://` or `https://`. `device_id` is a random
/// id the app keeps for as long as it's installed.
#[uniffi::export]
pub fn server_sign_in(
    kind: ServerKind,
    addresses: Vec<String>,
    username: String,
    password: String,
    headers: Vec<ServerHeader>,
    device_id: String,
) -> Result<ServerSession> {
    let (door, all) = find_door(kind, &addresses, headers.clone(), &device_id)?;
    let session = match kind {
        ServerKind::Audiobookshelf => audiobookshelf::sign_in(door, &username, &password),
        ServerKind::Jellyfin => jellyfin::sign_in(door, &username, &password),
        ServerKind::Plex => Err(ServerError::PasswordSignInDisabled),
    }?;
    with_addresses(session, &all, headers)
}

/// A sign-in that goes on in the browser.
#[derive(Clone, uniffi::Record)]
pub struct BrowserSignIn {
    /// The page to open.
    pub url: String,
    /// What finishing needs. Holds secrets: keep it in encrypted storage, as Android may close the app meanwhile.
    pub pending: String,
}

/// Starts signing in to Audiobookshelf through the service that the server leaves that to.
#[uniffi::export]
pub fn browser_sign_in(addresses: Vec<String>, headers: Vec<ServerHeader>, device_id: String) -> Result<BrowserSignIn> {
    let (door, all) = find_door(ServerKind::Audiobookshelf, &addresses, headers.clone(), &device_id)?;
    audiobookshelf::start_browser(door, &all, &clean_headers(headers)?)
}

/// Whether the browser came back to this address from such a sign-in.
#[uniffi::export]
pub fn is_browser_sign_in(url: String) -> bool {
    // Browsers may add a slash.
    url.strip_prefix(audiobookshelf::REDIRECT).is_some_and(|rest| rest.is_empty() || rest.starts_with(['/', '?', '#']))
}

/// Turns the address the browser came back with into a session.
#[uniffi::export]
pub fn finish_browser_sign_in(pending: String, url: String) -> Result<ServerSession> {
    audiobookshelf::finish_browser(&pending, &url)
}

/// The rest of what was filled in, for a session that only knows the door it came through.
fn with_addresses(mut session: ServerSession, addresses: &[String], headers: Vec<ServerHeader>) -> Result<ServerSession> {
    session.headers = clean_headers(headers)?;
    if addresses.len() > 1 {
        session.addresses = addresses.to_vec();
    }
    Ok(session)
}

/// Signing in by entering a short code somewhere you're already signed in: Plex's link page, or
/// Jellyfin's Quick Connect.
#[derive(uniffi::Object)]
pub struct CodeSignIn {
    code: String,
    pending: Pending,
    addresses: Vec<String>,
    headers: Vec<ServerHeader>,
}

enum Pending {
    Jellyfin(jellyfin::QuickConnect),
    Plex(plex::Pin),
}

#[uniffi::export]
impl CodeSignIn {
    /// Asks for a code. Plex needs no address, because the account knows its servers. `have` are the ids of
    /// the Plex servers that are signed in already: another one is picked if there is one.
    #[uniffi::constructor]
    pub fn start(kind: ServerKind, addresses: Vec<String>, headers: Vec<ServerHeader>, device_id: String, have: Vec<String>) -> Result<Self> {
        let mut known = Vec::new();
        let (code, pending) = match kind {
            ServerKind::Jellyfin => {
                let (door, all) = find_door(kind, &addresses, headers.clone(), &device_id)?;
                known = all;
                let (code, q) = jellyfin::QuickConnect::start(door)?;
                (code, Pending::Jellyfin(q))
            }
            ServerKind::Plex => {
                let (code, p) = plex::Pin::start(addresses.first().map_or("", String::as_str), clean_headers(headers.clone())?, device_id, have)?;
                (code, Pending::Plex(p))
            }
            ServerKind::Audiobookshelf => return Err(ServerError::CodeSignInDisabled),
        };
        Ok(Self { code, pending, addresses: known, headers })
    }

    pub fn code(&self) -> String {
        self.code.clone()
    }

    /// Whether the code has been entered; ask every few seconds. `None` means not yet.
    pub fn poll(&self) -> Result<Option<ServerSession>> {
        match &self.pending {
            Pending::Jellyfin(q) => q.poll()?.map(|s| with_addresses(s, &self.addresses, self.headers.clone())).transpose(),
            Pending::Plex(p) => p.poll(),
        }
    }
}

#[derive(uniffi::Object)]
pub struct ServerClient {
    account: String,
    /// Replaced when the phone changes networks.
    agent: Mutex<Agent>,
    kind: ServerKind,
    /// Only ever held for a moment: screens read the server's address from it.
    session: Mutex<ServerSession>,
    /// Held during a token refresh, so requests that expire together refresh once. Keeps how the last
    /// failed one ended, which is the answer for everyone who waited for it.
    refreshing: Mutex<Option<(Instant, ServerError)>>,
    /// Held while storing the session, so the latest one is stored last.
    saving: Mutex<()>,
    /// Held while looking for the address that answers.
    finding: Mutex<()>,
    store: Arc<dyn ServerSessionStore>,
    /// Plex's tracks by book, which progress is kept on.
    plex_tracks: Mutex<HashMap<String, Vec<plex::Track>>>,
    /// Seen Plex give a place back, which it only does in libraries set up for it.
    plex_keeps_places: AtomicBool,
}

#[uniffi::export]
impl ServerClient {
    /// `account` tells this server's books in the library from those of others.
    #[uniffi::constructor]
    pub fn new(account: String, session: ServerSession, store: Arc<dyn ServerSessionStore>) -> Self {
        Self { account, agent: Mutex::new(agent()), kind: session.kind, session: Mutex::new(session), refreshing: Mutex::default(), saving: Mutex::default(), finding: Mutex::default(), store, plex_tracks: Mutex::default(), plex_keeps_places: AtomicBool::new(false) }
    }

    pub fn kind(&self) -> ServerKind {
        self.kind
    }

    pub fn account(&self) -> String {
        self.account.clone()
    }

    pub fn server_url(&self) -> String {
        self.session.lock().unwrap().server_url.clone()
    }

    /// Tries the addresses with these headers, before they're saved. An empty list is for a server that
    /// knows its own addresses (Plex). Fails only if one of them, or a header, can't be right anywhere.
    pub fn check_addresses(&self, addresses: Vec<String>, headers: Vec<ServerHeader>) -> Result<Vec<AddressCheck>> {
        let mut s = self.session();
        s.headers = clean_headers(headers)?;
        s.addresses = addresses.iter().filter(|a| !a.trim().is_empty()).map(|a| normalize_address(a)).collect::<Result<_>>()?;
        if s.addresses.is_empty() && self.kind != ServerKind::Plex {
            return Err(ServerError::InvalidAddress);
        }
        let tries: Vec<_> = s
            .addresses
            .iter()
            .map(|a| {
                let (agent, s, a) = (agent(), s.clone(), a.clone());
                std::thread::spawn(move || {
                    let mut door = door_to(agent, &s, &a);
                    let problem = door.probe(FIND_TIMEOUT).and_then(|()| same_account(&door, &s)).err();
                    AddressCheck { address: door.base, problem: problem.map(|e| e.to_string()) }
                })
            })
            .collect();
        Ok(tries.into_iter().filter_map(|t| t.join().ok()).collect())
    }

    /// Replaces the addresses, unless `checks` is empty, and the extra headers (Cloudflare Access and the
    /// like), and stores them. The first address without a problem is used from now on.
    pub fn set_connection(&self, checks: Vec<AddressCheck>, headers: Vec<ServerHeader>) -> Result<()> {
        let headers = clean_headers(headers)?;
        {
            let mut s = self.session.lock().unwrap();
            s.headers = headers;
            if let Some(c) = checks.iter().find(|c| c.problem.is_none()).or(checks.first()) {
                s.server_url = c.address.clone();
                s.addresses = distinct(checks.into_iter().map(|c| c.address));
            }
        }
        self.save_session();
        Ok(())
    }

    /// For when the phone changes networks: goes over to the preferred one of the server's addresses that
    /// answers. Nothing changes if none do.
    pub fn find_address(&self) {
        // Connections kept from the old network would only hang.
        *self.agent.lock().unwrap() = agent();
        let before = self.server_url();
        let _ = self.move_address(&before, true);
    }

    /// `url` as it is on the address in use now, for a file that was looked up on another network.
    pub fn current_url(&self, url: String) -> String {
        let s = self.session.lock().unwrap();
        match base_of(&s, &url) {
            Some(base) if *base != s.server_url => format!("{}{}", s.server_url, &url[base.len()..]),
            _ => url,
        }
    }

    /// The headers an audio or cover request needs, or none when `url` isn't on this server. Fresh
    /// for at least the next couple of minutes, so ask for every connection.
    pub fn request_headers(&self, url: String) -> Result<HashMap<String, String>> {
        if !self.owns_url(&url) {
            return Ok(HashMap::new());
        }
        let s = self.fresh_session()?;
        let mut all: HashMap<_, _> = s.extra(base_of(&s, &url).unwrap_or(&s.server_url)).iter().map(|h| (h.name.clone(), h.value.clone())).collect();
        all.extend(own_headers(&s).into_iter().map(|(k, v)| (k.to_owned(), v)));
        Ok(all)
    }

    pub fn cover_url(&self, item_id: String) -> String {
        let id = encode(plex::rating_key(&item_id));
        let path = match self.kind {
            ServerKind::Audiobookshelf => format!("/api/items/{id}/cover?width=400"),
            ServerKind::Jellyfin => format!("/Items/{id}/Images/Primary?fillWidth=400&quality=90"),
            ServerKind::Plex => format!("/library/metadata/{id}/thumb"),
        };
        self.server_url() + &path
    }

    /// The libraries that can hold audiobooks.
    pub fn libraries(&self) -> Result<Vec<ServerLibrary>> {
        match self.kind {
            ServerKind::Audiobookshelf => audiobookshelf::libraries(self),
            ServerKind::Jellyfin => jellyfin::libraries(self),
            ServerKind::Plex => plex::libraries(self),
        }
    }

    /// One page of a library, by title. Pages count from 0.
    pub fn items(&self, library_id: String, page: u32, limit: u32) -> Result<ServerPage> {
        match self.kind {
            ServerKind::Audiobookshelf => audiobookshelf::items(self, &library_id, page, limit),
            ServerKind::Jellyfin => jellyfin::items(self, &library_id, page, limit),
            ServerKind::Plex => plex::items(self, &library_id, page, limit),
        }
    }

    /// Whether this kind of server can list only the books that the person hasn't started.
    pub fn has_unread(&self) -> bool {
        self.kind == ServerKind::Audiobookshelf
    }

    /// One page of the books in a library that the person hasn't started, by title. Pages count from 0.
    pub fn unread(&self, library_id: String, page: u32, limit: u32) -> Result<ServerPage> {
        match self.kind {
            ServerKind::Audiobookshelf => audiobookshelf::unread(self, &library_id, page, limit),
            ServerKind::Jellyfin | ServerKind::Plex => Ok(ServerPage { items: Vec::new(), has_more: false }),
        }
    }

    /// The ids of the books the person has finished, in any library; empty where that isn't known.
    pub fn finished(&self) -> Result<Vec<String>> {
        match self.kind {
            ServerKind::Audiobookshelf => audiobookshelf::finished(self),
            ServerKind::Jellyfin | ServerKind::Plex => Ok(Vec::new()),
        }
    }

    /// What the server suggests from a library, without the books that `in_progress` has.
    pub fn shelves(&self, library_id: String) -> Result<Vec<ServerShelf>> {
        match self.kind {
            ServerKind::Audiobookshelf => audiobookshelf::shelves(self, &library_id),
            ServerKind::Jellyfin | ServerKind::Plex => Ok(Vec::new()),
        }
    }

    /// The series that a book is in.
    pub fn series_of(&self, item_id: String) -> Result<Vec<ServerSeries>> {
        match self.kind {
            ServerKind::Audiobookshelf => audiobookshelf::series_of(self, &item_id),
            ServerKind::Jellyfin | ServerKind::Plex => Ok(Vec::new()),
        }
    }

    /// The book after this one in its series, by number, if the server knows their numbers.
    pub fn next_in_series(&self, item_id: String, include_finished: bool) -> Result<Option<ServerItem>> {
        let in_series = self.series_of(item_id.clone())?;
        let finished = if include_finished || in_series.is_empty() { Vec::new() } else { self.finished()? };
        for s in in_series {
            // Without numbers nobody knows the order.
            let Some(number) = s.number else { continue };
            let (mut page, mut passed) = (0, false);
            loop {
                let books = self.group_items(s.library_id.clone(), ServerGrouping::Series, s.group.id.clone(), page, 100)?;
                for b in books.items {
                    if b.id == item_id {
                        passed = true;
                    } else if passed && !finished.contains(&b.id) && b.series_number.as_ref().is_some_and(|n| *n != number) {
                        // The same number is another edition of the same book.
                        return Ok(Some(b));
                    }
                }
                if !books.has_more {
                    break;
                }
                page += 1;
            }
        }
        Ok(None)
    }

    /// Whether this kind of server can list a library's series.  All of them can list its authors.
    pub fn has_series(&self) -> bool {
        self.kind == ServerKind::Audiobookshelf
    }

    /// One page of a library's authors or series, by name.  Pages count from 0.
    pub fn groups(&self, library_id: String, by: ServerGrouping, page: u32, limit: u32) -> Result<ServerGroupPage> {
        match (self.kind, by) {
            (ServerKind::Audiobookshelf, _) => audiobookshelf::groups(self, &library_id, by, page, limit),
            (ServerKind::Jellyfin, ServerGrouping::Author) => jellyfin::authors(self, &library_id, page, limit),
            (ServerKind::Plex, ServerGrouping::Author) => plex::authors(self, &library_id, page, limit),
            (_, ServerGrouping::Series) => Ok(ServerGroupPage { groups: Vec::new(), has_more: false }),
        }
    }

    /// One page of the books of an author, by title, or of a series, in its order.
    pub fn group_items(&self, library_id: String, by: ServerGrouping, group_id: String, page: u32, limit: u32) -> Result<ServerPage> {
        match (self.kind, by) {
            (ServerKind::Audiobookshelf, _) => audiobookshelf::group_items(self, &library_id, by, &group_id, page, limit),
            (ServerKind::Jellyfin, ServerGrouping::Author) => jellyfin::author_items(self, &library_id, &group_id, page, limit),
            (ServerKind::Plex, ServerGrouping::Author) => plex::author_items(self, &library_id, &group_id, page, limit),
            (_, ServerGrouping::Series) => Ok(ServerPage { items: Vec::new(), has_more: false }),
        }
    }

    pub fn search(&self, library_id: String, query: String) -> Result<Vec<ServerItem>> {
        match self.kind {
            ServerKind::Audiobookshelf => audiobookshelf::search(self, &library_id, &query),
            ServerKind::Jellyfin => jellyfin::search(self, &library_id, &query),
            ServerKind::Plex => plex::search(self, &library_id, &query),
        }
    }

    /// Books this account has started, most recent first. Plex can't leave out finished ones.
    pub fn in_progress(&self) -> Result<Vec<ServerItem>> {
        match self.kind {
            ServerKind::Audiobookshelf => audiobookshelf::in_progress(self),
            ServerKind::Jellyfin => jellyfin::in_progress(self),
            ServerKind::Plex => plex::in_progress(self),
        }
    }

    /// What the server says about the type of book, for `note_genre`.
    pub fn genres(&self, item_id: String) -> Result<Vec<String>> {
        match self.kind {
            ServerKind::Audiobookshelf => audiobookshelf::genres(self, &item_id),
            ServerKind::Jellyfin => jellyfin::genres(self, &item_id),
            ServerKind::Plex => plex::genres(self, &item_id),
        }
    }

    /// The PDFs that come with a book, for `note_pdfs`.  Only Audiobookshelf keeps them with their book.
    pub fn pdfs(&self, item_id: String) -> Result<Vec<NamedFile>> {
        match self.kind {
            ServerKind::Audiobookshelf => audiobookshelf::pdfs(self, &item_id),
            ServerKind::Jellyfin | ServerKind::Plex => Ok(Vec::new()),
        }
    }

    /// Where to get a PDF of this server; null if it's another kind of address.
    pub fn pdf_url(&self, item_id: String, uri: String) -> Option<String> {
        let file = uri.strip_prefix("server:")?;
        Some(audiobookshelf::file_url(self, &item_id, file))
    }

    /// The book's audio files. Ask right before playing: a file's address can change.
    pub fn tracks(&self, item_id: String) -> Result<Vec<ServerTrack>> {
        let tracks = match self.kind {
            ServerKind::Audiobookshelf => audiobookshelf::tracks(self, &item_id)?,
            ServerKind::Jellyfin => jellyfin::tracks(self, &item_id)?,
            ServerKind::Plex => plex::tracks(self, &item_id)?,
        };
        if tracks.is_empty() { Err(ServerError::NotFound) } else { Ok(tracks) }
    }

    /// The book's chapters in whole-book time; empty when the server has none.
    pub fn chapters(&self, item_id: String) -> Result<Vec<Chapter>> {
        match self.kind {
            ServerKind::Audiobookshelf => audiobookshelf::chapters(self, &item_id),
            ServerKind::Jellyfin => jellyfin::chapters(self, &item_id),
            ServerKind::Plex => plex::chapters(self, &item_id),
        }
    }

    /// Settles one book with the server and returns it as it now stands. Progress made here that the
    /// server hasn't seen is sent, unless the book was played later on another device, whose place
    /// then wins. Books that aren't from this server come back unchanged.
    pub fn sync_book(&self, library: Arc<BookLibrary>, book_id: i64) -> Result<Book> {
        let book = library.book(book_id)?.ok_or(ServerError::NotFound)?;
        let (Some(item_id), true) = (book.remote_item.clone(), book.account.as_ref() == Some(&self.account)) else { return Ok(book) };
        let remote = self.progress(&item_id)?;
        let late = match &remote {
            Some(r) => library.was_sent(book_id, r.updated_ms / 1000)?,
            None => false,
        };
        match decide(&book, remote, late) {
            SyncAction::Push => self.push(&library, &book, &item_id)?,
            SyncAction::Pull(r) => {
                let position = if r.finished { book.duration_secs } else { r.position_secs };
                library.apply_remote(&book, position, r.finished, r.updated_ms / 1000, now_secs())?;
            }
            SyncAction::Nothing => library.mark_synced(&book, now_secs())?,
        }
        library.book(book_id)?.ok_or(ServerError::NotFound)
    }

    /// Settles every book from this server except `playing`, whose place the player owns. A book the
    /// server no longer has is skipped; any other failure stops, and the rest waits for the next sync.
    pub fn sync_all(&self, library: Arc<BookLibrary>, playing: Option<i64>) -> Result<()> {
        for b in library.books()? {
            if b.account.as_ref() != Some(&self.account) || Some(b.id) == playing {
                continue;
            }
            match self.sync_book(library.clone(), b.id) {
                Ok(_) | Err(ServerError::NotFound) | Err(ServerError::Refused { .. }) => {}
                Err(e) => return Err(e),
            }
        }
        Ok(())
    }

    /// Sends the position of the book being played, if it changed since the last send.
    pub fn push_progress(&self, library: Arc<BookLibrary>, book_id: i64) -> Result<()> {
        let Some(book) = library.book(book_id)?.filter(|b| b.sync_pending && b.account.as_ref() == Some(&self.account)) else { return Ok(()) };
        match &book.remote_item {
            Some(item_id) => self.push(&library, &book, item_id),
            None => Ok(()),
        }
    }

    /// Ends the session on the server. Signing out goes ahead here even if this fails.
    pub fn sign_out(&self) -> Result<()> {
        match self.kind {
            ServerKind::Audiobookshelf => audiobookshelf::sign_out(self),
            ServerKind::Jellyfin => self.send(Method::POST, "/Sessions/Logout", None),
            // The token belongs to the person's Plex account, which lists and removes devices itself.
            ServerKind::Plex => Ok(()),
        }
    }
}

impl ServerClient {
    fn owns_url(&self, url: &str) -> bool {
        base_of(&self.session.lock().unwrap(), url).is_some()
    }

    fn fresh_session(&self) -> Result<ServerSession> {
        let s = self.session();
        if self.kind == ServerKind::Audiobookshelf && audiobookshelf::expires_soon(&s) { self.renew(&s.access_token) } else { Ok(s) }
    }

    fn session(&self) -> ServerSession {
        self.session.lock().unwrap().clone()
    }

    fn save_session(&self) {
        let _one_at_a_time = self.saving.lock().unwrap();
        self.store.save(self.session());
    }

    /// Trades the refresh token for new ones, unless another request has just replaced `old`.
    fn renew(&self, old: &str) -> Result<ServerSession> {
        let asked = Instant::now();
        let mut last_failure = self.refreshing.lock().unwrap();
        let s = self.session();
        if s.access_token != old {
            return Ok(s);
        }
        if let Some((_, e)) = last_failure.as_ref().filter(|(at, _)| *at > asked) {
            return Err(e.clone());
        }
        let (base, (access, refresh)) = self.refresh(s).inspect_err(|e| *last_failure = Some((Instant::now(), e.clone())))?;
        {
            let mut s = self.session.lock().unwrap();
            s.server_url = base;
            s.access_token = access;
            if refresh.is_some() {
                s.refresh_token = refresh;
            }
        }
        self.save_session();
        Ok(self.session())
    }

    /// New tokens, and the address they came from. A home address can belong to someone else's server on
    /// another network, so being turned away at one address isn't the end if there are more.
    fn refresh(&self, mut s: ServerSession) -> Result<(String, (String, Option<String>))> {
        let turned_away = match audiobookshelf::refresh(self, &s) {
            Err(e @ ServerError::SessionExpired { .. }) => e,
            other => return other.map(|tokens| (s.server_url, tokens)),
        };
        let used = s.server_url.clone();
        for base in s.addresses.clone().into_iter().filter(|a| *a != used) {
            s.server_url = base;
            if let Ok(tokens) = audiobookshelf::refresh(self, &s) {
                return Ok((s.server_url, tokens));
            }
        }
        Err(turned_away)
    }

    fn agent(&self) -> Agent {
        self.agent.lock().unwrap().clone()
    }

    fn progress(&self, item_id: &str) -> Result<Option<RemoteProgress>> {
        match self.kind {
            ServerKind::Audiobookshelf => audiobookshelf::progress(self, item_id),
            ServerKind::Jellyfin => jellyfin::progress(self, item_id),
            ServerKind::Plex => plex::progress(self, item_id),
        }
    }

    fn push(&self, library: &BookLibrary, book: &Book, item_id: &str) -> Result<()> {
        if let Some(played_at) = book.last_played_at {
            library.note_sending(book.id, played_at)?;
        }
        match self.kind {
            ServerKind::Audiobookshelf => audiobookshelf::push(self, book, item_id)?,
            ServerKind::Jellyfin => jellyfin::push(self, book, item_id)?,
            ServerKind::Plex => plex::push(self, book, item_id)?,
        }
        Ok(library.mark_synced(book, now_secs())?)
    }

    fn get(&self, path: &str) -> Result<Value> {
        self.get_within(path, TIMEOUT)
    }

    fn get_within(&self, path: &str, timeout: Duration) -> Result<Value> {
        serde_json::from_str(&self.request(Method::GET, path, None, timeout)?).map_err(|_| self.bad_response())
    }

    /// For requests whose answer says nothing useful.
    fn send(&self, method: Method, path: &str, body: Option<&Value>) -> Result<()> {
        self.request(method, path, body, TIMEOUT).map(|_| ())
    }

    fn bad_response(&self) -> ServerError {
        ServerError::BadResponse { kind: self.kind.name() }
    }

    /// Sends a signed-in request. It tries once more after a 401 that new tokens may fix, and after
    /// finding the server at another of its addresses.
    fn request(&self, method: Method, path: &str, body: Option<&Value>, timeout: Duration) -> Result<String> {
        let (mut refreshed, mut moved) = (false, false);
        loop {
            let tried = self.server_url();
            let sent = self.fresh_session().and_then(|s| {
                let url = format!("{}{path}", s.server_url);
                Ok((exchange(&self.agent(), self.kind.name(), method.clone(), &url, s.extra(&s.server_url), &own_headers(&s), body, timeout)?, s))
            });
            let (reply, s) = match sent {
                Err(e @ ServerError::Unreachable { .. }) if !moved => {
                    moved = true;
                    match self.move_address(&tried, false) {
                        Ok(()) => continue,
                        Err(problem) => return Err(problem.unwrap_or(e)),
                    }
                }
                other => other?,
            };
            match reply.status.as_u16() {
                200..=299 => return Ok(reply.body),
                401 if !refreshed && self.kind == ServerKind::Audiobookshelf => {
                    refreshed = true;
                    self.renew(&s.access_token)?;
                }
                401 => return Err(ServerError::SessionExpired { kind: self.kind.name() }),
                404 => return Err(ServerError::NotFound),
                status => return Err(ServerError::Refused { kind: self.kind.name(), status }),
            }
        }
    }

    /// Switches from `tried` to the preferred address that answers. That can only be another one unless
    /// `again` is set. If there is none, fails with the reason when that's something to put right.
    fn move_address(&self, tried: &str, again: bool) -> std::result::Result<(), Option<ServerError>> {
        let _one_at_a_time = self.finding.lock().unwrap();
        let s = self.session();
        if s.server_url != tried {
            return Ok(()); // Another request has just found one.
        }
        let choices: Vec<String> = s.addresses.iter().filter(|a| again || *a != tried).cloned().collect();
        if s.addresses.len() < 2 {
            return Err(None);
        }
        let found = first_reachable(&s, &choices)?;
        if found == tried {
            return Ok(());
        }
        self.session.lock().unwrap().server_url = found;
        self.save_session();
        Ok(())
    }
}

/// Which of the server's addresses a URL is on.
fn base_of<'a>(s: &'a ServerSession, url: &str) -> Option<&'a String> {
    std::iter::once(&s.server_url).chain(&s.addresses).find(|base| url.strip_prefix(base.as_str()).is_some_and(|rest| rest.starts_with('/')))
}

fn door_to(agent: Agent, s: &ServerSession, base: &str) -> Door {
    Door { kind: s.kind, agent, base: base.to_owned(), headers: s.extra(base).to_vec(), device_id: s.device_id.clone() }
}

/// Makes sure the account on the server behind `door` is the one that's signed in here.
fn same_account(door: &Door, s: &ServerSession) -> Result<()> {
    let (path, id) = match s.kind {
        ServerKind::Audiobookshelf => ("/api/me", "id"),
        ServerKind::Jellyfin => ("/Users/Me", "Id"),
        ServerKind::Plex => return Ok(()),
    };
    let reply = exchange(&door.agent, s.kind.name(), Method::GET, &format!("{}{path}", door.base), &door.headers, &own_headers(s), None, FIND_TIMEOUT)?;
    // An expired token says nothing about whose server it is.
    if reply.status.as_u16() == 401 && token_expiry(&s.access_token).is_some_and(|exp| exp <= now_secs()) {
        return Ok(());
    }
    let user: Value = serde_json::from_str(&reply.body).unwrap_or_default();
    if user[id] == s.user_id.as_str() { Ok(()) } else { Err(ServerError::OtherServer { kind: s.kind.name() }) }
}

/// The best of `choices`, which are in order, where this account's server answers. They're all asked at
/// once, and the ones before an answer get a moment longer.
fn first_reachable(s: &ServerSession, choices: &[String]) -> std::result::Result<String, Option<ServerError>> {
    let (tell, answers) = std::sync::mpsc::channel();
    for (i, address) in choices.iter().enumerate() {
        let (tell, mut door, s) = (tell.clone(), door_to(agent(), s, address), s.clone());
        std::thread::spawn(move || {
            let answer = match door.kind {
                ServerKind::Plex => plex::is_server(&mut door, s.server_id.as_deref()).then_some(()).ok_or(None),
                _ => door.probe(FIND_TIMEOUT).and_then(|()| same_account(&door, &s)).map_err(Some),
            };
            let _ = tell.send((i, answer));
        });
    }
    drop(tell);
    let mut waiting: Vec<bool> = vec![true; choices.len()];
    let mut best: Option<usize> = None;
    let mut problem = None;
    let mut until = Instant::now() + FIND_TIMEOUT * 2;
    while let Ok((i, answer)) = answers.recv_timeout(until.saturating_duration_since(Instant::now())) {
        waiting[i] = false;
        if let Err(Some(e @ (ServerError::CloudflareAccess | ServerError::OtherServer { .. }))) = &answer {
            problem = Some(e.clone());
        }
        if answer.is_ok() && best.is_none_or(|b| i < b) {
            if best.is_none() {
                until = Instant::now() + BETTER_WAIT;
            }
            best = Some(i);
        }
        if best.is_some_and(|b| !waiting[..b].contains(&true)) {
            break;
        }
    }
    best.map(|i| choices[i].clone()).ok_or(problem)
}

#[derive(Debug, PartialEq)]
enum SyncAction {
    Push,
    Pull(RemoteProgress),
    Nothing,
}

/// `ours` says that the server's place was sent from here.
fn decide(local: &Book, remote: Option<RemoteProgress>, ours: bool) -> SyncAction {
    let played = local.last_played_at.unwrap_or(0);
    match remote {
        None if local.sync_pending => SyncAction::Push,
        None => SyncAction::Nothing,
        // Servers keep milliseconds, this library whole seconds.
        Some(r) if local.sync_pending && played >= r.updated_ms / 1000 => SyncAction::Push,
        // An older place from here arrived late and replaced the newest one.
        Some(r) if ours && played > r.updated_ms / 1000 => SyncAction::Push,
        // Plex drops places in a file's first minute, and stamps what it's sent with its own clock. So
        // its answer only counts when it's clearly from a later play than the one here.
        Some(r) if local.server == Some(ServerKind::Plex) && r.updated_ms / 1000 <= played + plex::CLOCK_SLACK_SECS => {
            if local.sync_pending { SyncAction::Push } else { SyncAction::Nothing }
        }
        // Nothing unsent here, so the server is right whatever the two clocks say.
        Some(r) => SyncAction::Pull(r),
    }
}

/// The headers that identify the account and the app to the server.
fn own_headers(s: &ServerSession) -> Vec<(&'static str, String)> {
    match s.kind {
        ServerKind::Audiobookshelf => vec![("Authorization", format!("Bearer {}", s.access_token))],
        ServerKind::Jellyfin => vec![("Authorization", jellyfin::authorization(&s.device_id, Some(&s.access_token)))],
        ServerKind::Plex => plex::headers(&s.device_id, Some(&s.access_token)),
    }
}

struct Reply {
    status: StatusCode,
    location: Option<String>,
    /// As `name=value`.
    cookies: Vec<String>,
    body: String,
}

/// One request. Redirects aren't followed: they would carry the extra headers to another site.
#[allow(clippy::too_many_arguments)]
fn exchange(
    agent: &Agent,
    kind: &'static str,
    method: Method,
    url: &str,
    extra: &[ServerHeader],
    own: &[(&str, String)],
    body: Option<&Value>,
    timeout: Duration,
) -> Result<Reply> {
    let unreachable = |e: ureq::Error| ServerError::Unreachable { kind, detail: e.to_string() };
    let mut req = Request::builder().method(method.clone()).uri(url).header("Accept", "application/json");
    for h in extra {
        req = req.header(&h.name, &h.value);
    }
    for (k, v) in own {
        req = req.header(*k, v);
    }
    let sent = if body.is_some() || method == Method::POST || method == Method::PATCH {
        let text = body.map(Value::to_string).unwrap_or_default();
        let req = req.header("Content-Type", "application/json").body(text).map_err(|_| ServerError::InvalidAddress)?;
        agent.run(agent.configure_request(req).timeout_global(Some(timeout)).build())
    } else {
        let req = req.body(()).map_err(|_| ServerError::InvalidAddress)?;
        agent.run(agent.configure_request(req).timeout_global(Some(timeout)).build())
    };
    let mut res = sent.map_err(unreachable)?;
    let header = |name: &str| res.headers().get(name).and_then(|v| v.to_str().ok()).map(str::to_owned);
    let location = header("location").filter(|_| res.status().is_redirection());
    let cookies = res.headers().get_all("set-cookie").iter().filter_map(|v| v.to_str().ok()?.split(';').next().map(|c| c.trim().to_owned())).collect();
    let asks_cloudflare = header("www-authenticate").is_some_and(|v| v.contains("Cloudflare-Access"));
    let status = res.status();
    let body = res.body_mut().with_config().limit(MAX_BODY).read_to_string().map_err(unreachable)?;
    // Cloudflare can also be the service a server's own single sign-on goes through.
    if location.as_deref().is_some_and(|l| l.contains(".cloudflareaccess.com/") && !l.contains("/access/sso/oidc/"))
        || (matches!(status.as_u16(), 401 | 403) && (asks_cloudflare || body.contains("Cloudflare Access") || body.contains("cloudflareaccess.com")))
    {
        return Err(ServerError::CloudflareAccess);
    }
    Ok(Reply { status, location, cookies, body })
}

pub(crate) fn agent() -> Agent {
    Agent::config_builder()
        .timeout_global(Some(TIMEOUT))
        .timeout_connect(Some(CONNECT_TIMEOUT))
        .http_status_as_error(false)
        .max_redirects(0)
        .max_redirects_will_error(false)
        .user_agent("Talewind")
        .build()
        .into()
}

/// The base address a probe was sent on to, if that's the same host (http to https, or a subpath).
fn same_host_base(from: &str, location: &str, path: &str) -> Option<String> {
    let from: ureq::http::Uri = from.parse().ok()?;
    let to: ureq::http::Uri = if location.starts_with('/') {
        format!("{}://{}{location}", from.scheme_str()?, from.authority()?).parse().ok()?
    } else {
        location.parse().ok()?
    };
    let downgrade = from.scheme_str() == Some("https") && to.scheme_str() != Some("https");
    if from.host() != to.host() || downgrade {
        return None;
    }
    Some(format!("{}://{}{}", to.scheme_str()?, to.authority()?, to.path().strip_suffix(path)?))
}

/// The headers in copied text: one "Name: value" on each line. Other lines are left out.
#[uniffi::export]
pub fn read_headers(text: String) -> Vec<ServerHeader> {
    text.lines().filter_map(header_line).collect()
}

/// A header typed into two fields. It's read exactly as if "Name: value" had been pasted, also when either
/// field got such a whole line, which is what Cloudflare's copy buttons give.
#[uniffi::export]
pub fn read_header(name: String, value: String) -> ServerHeader {
    let line = header_line(&name);
    let (name, own) = match line {
        Some(h) => (h.name, h.value),
        None => (visible(&name).trim_end_matches(':').trim().to_owned(), String::new()),
    };
    let (name, value) = match header_line(&value) {
        Some(h) if name.is_empty() => (h.name, h.value),
        Some(h) if h.name.eq_ignore_ascii_case(&name) => (name, h.value),
        _ => (name, visible(&value)),
    };
    ServerHeader { name, value: if value.is_empty() { own } else { value } }
}

fn header_line(line: &str) -> Option<ServerHeader> {
    let line = visible(line);
    let (name, value) = line.split_once(':')?;
    let (name, value) = (name.trim(), value.trim());
    // A web address isn't a header.
    let fine = HeaderName::from_bytes(name.as_bytes()).is_ok() && !value.is_empty() && !value.starts_with("//");
    fine.then(|| ServerHeader { name: name.to_owned(), value: value.to_owned() })
}

/// Without the spaces around it, and the characters nobody can see that come along when copying from a page.
fn visible(text: &str) -> String {
    text.replace(['\u{200b}', '\u{200c}', '\u{200d}', '\u{2060}', '\u{feff}'], "").trim().to_owned()
}

/// Drops empty rows, and refuses what can't be sent or would break the server's own sign-in.
fn clean_headers(headers: Vec<ServerHeader>) -> Result<Vec<ServerHeader>> {
    let mut clean: Vec<ServerHeader> = Vec::new();
    for h in headers {
        let (name, value) = (h.name.trim().to_owned(), h.value.trim().to_owned());
        if name.is_empty() && value.is_empty() {
            continue;
        }
        let lower = name.to_ascii_lowercase();
        let reserved = ["authorization", "accept", "content-type", "content-length", "host", "connection", "transfer-encoding", "range"];
        let valid = HeaderName::from_bytes(name.as_bytes()).is_ok() && HeaderValue::from_str(&value).is_ok() && value.is_ascii();
        if !valid || value.is_empty() || reserved.contains(&lower.as_str()) || lower.starts_with("x-plex-") {
            return Err(ServerError::InvalidHeader { name });
        }
        // The last one wins, as in BookPlayer.
        clean.retain(|c| !c.name.eq_ignore_ascii_case(&name));
        clean.push(ServerHeader { name, value });
    }
    Ok(clean)
}

pub(crate) fn now_secs() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_secs() as i64)
}

pub(crate) fn text(v: &Value) -> Option<String> {
    v.as_str().filter(|s| !s.is_empty()).map(str::to_owned)
}

/// Percent-encodes everything but unreserved characters (`+` in a query would arrive as a space).
pub(crate) fn encode(s: &str) -> String {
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

/// Turns chapter starts into chapters that each run to the next one, the last to `end`.
fn chapters_from_starts(mut starts: Vec<(String, f64)>, end: f64) -> Vec<Chapter> {
    starts.retain(|(_, start)| *start < end);
    starts.sort_by(|a, b| a.1.total_cmp(&b.1));
    let ends: Vec<f64> = starts.iter().skip(1).map(|s| s.1).chain([end]).collect();
    starts
        .into_iter()
        .zip(ends)
        .enumerate()
        .filter(|(_, ((_, start), end))| end > start)
        .map(|(i, ((title, start), end))| Chapter {
            title: if title.trim().is_empty() { format!("Chapter {}", i + 1) } else { title },
            start,
            duration: end - start,
        })
        .collect()
}

/// A base address without a trailing slash. With no scheme typed, home-network addresses get
/// `http://` and anything else `https://`, so a password never goes over the internet in the clear
/// unless the person typed `http://` themselves.
fn normalize_address(input: &str) -> Result<String> {
    let input = input.trim();
    let lower = input.to_ascii_lowercase();
    let full = if lower.starts_with("http://") || lower.starts_with("https://") {
        input.to_owned()
    } else if input.contains("://") {
        return Err(ServerError::InvalidAddress);
    } else {
        format!("{}://{input}", if is_home_host(input) { "http" } else { "https" })
    };
    let uri: ureq::http::Uri = full.parse().map_err(|_| ServerError::InvalidAddress)?;
    let authority =
        uri.authority().filter(|a| !a.host().is_empty() && !a.as_str().contains('@')).ok_or(ServerError::InvalidAddress)?;
    let scheme = uri.scheme_str().ok_or(ServerError::InvalidAddress)?;
    let path = uri.path().trim_end_matches('/');
    // What the address bar shows in a browser: ABS's sign-in page, Jellyfin's and Plex's web apps.
    let path = ["/login", "/web/index.html", "/web"].iter().find_map(|s| path.strip_suffix(s)).unwrap_or(path);
    Ok(format!("{scheme}://{}{path}", authority.as_str().to_ascii_lowercase()))
}

fn is_home_url(url: &str) -> bool {
    is_home_host(url.split_once("://").map_or(url, |(_, rest)| rest))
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
mod tests;
