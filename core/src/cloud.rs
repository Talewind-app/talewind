//! Cloud storage that Talewind signs in to itself, because their own Android apps don't share folders:
//! Dropbox and OneDrive. This lists the folders and finds where to download the files.
//!
//! Files and folders go by their path, `/` between names and empty for the top. Calls block, so run
//! them off the UI thread.

use crate::servers::{agent, encode, now_secs, text};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::Duration;
use ureq::http::Request;
use ureq::Agent;

const DROPBOX_API: &str = "https://api.dropboxapi.com";
const DROPBOX_SIGN_IN: &str = "https://www.dropbox.com/oauth2/authorize";
/// Where the browser sends the person back to. The same address is registered with Dropbox and
/// in the Android manifest.
const DROPBOX_REDIRECT: &str = "talewind://dropbox";
const ONEDRIVE_API: &str = "https://graph.microsoft.com/v1.0";
/// `common` takes personal accounts as well as those of work and school.
const ONEDRIVE_SIGN_IN: &str = "https://login.microsoftonline.com/common/oauth2/v2.0";
const ONEDRIVE_REDIRECT: &str = "talewind://onedrive";
/// Reading the person's own files, and staying signed in.
const ONEDRIVE_SCOPE: &str = "Files.Read offline_access";
/// A folder with thousands of files runs to several megabytes.
const MAX_BODY: u64 = 64 * 1024 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, uniffi::Enum)]
pub enum CloudKind {
    Dropbox,
    OneDrive,
}

impl CloudKind {
    fn name(self) -> &'static str {
        match self {
            CloudKind::Dropbox => "Dropbox",
            CloudKind::OneDrive => "OneDrive",
        }
    }

    fn redirect(self) -> &'static str {
        match self {
            CloudKind::Dropbox => DROPBOX_REDIRECT,
            CloudKind::OneDrive => ONEDRIVE_REDIRECT,
        }
    }

    fn api(self) -> &'static str {
        match self {
            CloudKind::Dropbox => DROPBOX_API,
            CloudKind::OneDrive => ONEDRIVE_API,
        }
    }

    /// Where to get tokens. Microsoft hands them out at another address than the files.
    fn token_url(self, api: &str) -> String {
        match self {
            CloudKind::OneDrive if api == ONEDRIVE_API => format!("{ONEDRIVE_SIGN_IN}/token"),
            _ => format!("{api}/oauth2/token"),
        }
    }
}

#[derive(Debug, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum CloudError {
    #[error("{kind} didn't sign you in. Try again.")]
    SignInFailed { kind: &'static str, detail: String },
    #[error("Your {kind} sign-in no longer works. Sign in again in the settings.")]
    SignedOut { kind: &'static str },
    #[error("Can't reach {kind}.")]
    Unreachable { kind: &'static str, detail: String },
    #[error("This is no longer in your {kind}.")]
    NotFound { kind: &'static str },
    #[error("{kind} refused the request ({code}).")]
    Refused { kind: &'static str, code: i64 },
    #[error("{kind} sent an answer Talewind doesn't understand.")]
    BadResponse { kind: &'static str },
}

type Result<T> = std::result::Result<T, CloudError>;

/// A signed-in account. Holds secrets: keep it in encrypted storage. (No `Debug`, so it can't be logged.)
#[derive(Clone, PartialEq, uniffi::Record)]
pub struct CloudSession {
    pub kind: CloudKind,
    /// Talewind's registration with the service, which the tokens belong to.
    pub client_id: String,
    /// The address of the service.
    pub api: String,
    /// The account's e-mail address, to show to the person.
    pub account: String,
    pub access_token: String,
    pub refresh_token: Option<String>,
    pub expires_at: Option<i64>,
}

/// Where the app keeps the session. Called whenever it gets a new access token.
#[uniffi::export(with_foreign)]
pub trait CloudSessionStore: Send + Sync {
    fn save(&self, session: CloudSession);
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct CloudEntry {
    pub name: String,
    pub path: String,
    pub is_folder: bool,
    /// In bytes; 0 for folders.
    pub size: i64,
}

/// The page where the person signs in, to be opened in a browser. `verifier` and `state` are random,
/// at least 43 letters and digits each, and kept until the browser comes back.
#[uniffi::export]
pub fn cloud_sign_in_url(kind: CloudKind, client_id: String, verifier: String, state: String) -> String {
    let (id, back, state) = (encode(&client_id), encode(kind.redirect()), encode(&state));
    let challenge = URL_SAFE_NO_PAD.encode(Sha256::digest(verifier));
    let page = match kind {
        CloudKind::Dropbox => format!("{DROPBOX_SIGN_IN}?token_access_type=offline"),
        // Without the question which account, a browser that's signed in to one would take that.
        CloudKind::OneDrive => {
            format!("{ONEDRIVE_SIGN_IN}/authorize?response_mode=query&prompt=select_account&scope={}", encode(ONEDRIVE_SCOPE))
        }
    };
    format!(
        "{page}&response_type=code&code_challenge_method=S256&code_challenge={challenge}\
         &client_id={id}&redirect_uri={back}&state={state}"
    )
}

/// Which service a browser came back from, or `None` if the address is something else.
#[uniffi::export]
pub fn cloud_kind_of_redirect(url: String) -> Option<CloudKind> {
    [CloudKind::Dropbox, CloudKind::OneDrive].into_iter().find(|k| {
        // Browsers may add a slash.
        url.strip_prefix(k.redirect()).is_some_and(|rest| rest.is_empty() || rest.starts_with(['/', '?', '#']))
    })
}

/// Turns the address the browser came back with into a session.
#[uniffi::export]
pub fn cloud_finish_sign_in(kind: CloudKind, client_id: String, url: String, verifier: String, state: String) -> Result<CloudSession> {
    finish(kind, client_id, &url, &verifier, &state, kind.api())
}

fn finish(kind: CloudKind, client_id: String, url: &str, verifier: &str, state: &str, api: &str) -> Result<CloudSession> {
    let failed = |detail: &str| CloudError::SignInFailed { kind: kind.name(), detail: detail.to_owned() };
    let got = answer_in(url);
    let get = |name: &str| got.get(name).filter(|v| !v.is_empty()).cloned();
    // Another app could open this address too, to have its own account used here.
    if state.is_empty() || get("state").as_deref() != Some(state) {
        return Err(failed("wrong state"));
    }
    let agent = agent();
    let mut session = CloudSession {
        kind,
        client_id,
        api: api.to_owned(),
        account: String::new(),
        access_token: String::new(),
        refresh_token: None,
        expires_at: None,
    };
    let code = get("code").ok_or_else(|| failed(&get("error").unwrap_or_default()))?;
    let form = [
        ("grant_type", "authorization_code"),
        ("code", &code),
        ("code_verifier", verifier),
        ("client_id", &session.client_id.clone()),
        ("redirect_uri", kind.redirect()),
    ];
    let (status, body) = send(&agent, kind, &kind.token_url(api), None, Body::Form(&form))?;
    if status != 200 {
        return Err(failed(&body.to_string()));
    }
    take_tokens(&mut session, &body)?;
    let client = CloudClient { agent, session: Mutex::new(session), store: None };
    let account = client.account()?;
    let mut session = client.session.into_inner().unwrap();
    session.account = account;
    Ok(session)
}

/// What a redirect says in its query.
pub(crate) fn answer_in(url: &str) -> HashMap<String, String> {
    let rest = url.split_once('?').map_or("", |(_, r)| r);
    rest.split(['&', '#'])
        .filter_map(|pair| pair.split_once('='))
        .map(|(k, v)| (k.to_owned(), decode(v)))
        .collect()
}

pub(crate) fn decode(s: &str) -> String {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        let byte = (b[i] == b'%').then(|| s.get(i + 1..i + 3)).flatten().and_then(|h| u8::from_str_radix(h, 16).ok());
        out.push(byte.unwrap_or(if b[i] == b'+' { b' ' } else { b[i] }));
        i += if byte.is_some() { 3 } else { 1 };
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// Reads the answer to a sign-in or a refresh. After a refresh, Dropbox keeps the refresh token and
/// Microsoft sends a new one.
fn take_tokens(s: &mut CloudSession, body: &Value) -> Result<()> {
    s.access_token = text(&body["access_token"]).ok_or(CloudError::BadResponse { kind: s.kind.name() })?;
    s.refresh_token = text(&body["refresh_token"]).or(s.refresh_token.take());
    s.expires_at = body["expires_in"].as_i64().map(|secs| now_secs() + secs);
    Ok(())
}

enum Body<'a> {
    /// Only asks.
    None,
    Json(Value),
    Form(&'a [(&'a str, &'a str)]),
}

#[cfg(not(test))]
const BUSY_WAITS: [Duration; 4] = [Duration::from_secs(1), Duration::from_secs(3), Duration::from_secs(10), Duration::from_secs(20)];
#[cfg(test)]
const BUSY_WAITS: [Duration; 1] = [Duration::from_millis(1)];

/// One request; returns the status and the JSON it came with, or null.
fn send(agent: &Agent, kind: CloudKind, url: &str, token: Option<&str>, body: Body) -> Result<(u16, Value)> {
    let unreachable = |e: ureq::Error| CloudError::Unreachable { kind: kind.name(), detail: e.to_string() };
    let bad = |_| CloudError::BadResponse { kind: kind.name() };
    let mut req = Request::builder().uri(url).header("Accept", "application/json");
    if let Some(t) = token {
        req = req.header("Authorization", format!("Bearer {t}"));
    }
    let sent = match body {
        Body::None => agent.run(req.method("GET").body(()).map_err(bad)?),
        Body::Json(v) => agent.run(req.method("POST").header("Content-Type", "application/json").body(v.to_string()).map_err(bad)?),
        Body::Form(fields) => {
            let text = fields.iter().map(|(k, v)| format!("{k}={}", encode(v))).collect::<Vec<_>>().join("&");
            agent.run(req.method("POST").header("Content-Type", "application/x-www-form-urlencoded").body(text).map_err(bad)?)
        }
    };
    let mut res = sent.map_err(unreachable)?;
    let status = res.status().as_u16();
    let text = res.body_mut().with_config().limit(MAX_BODY).read_to_string().map_err(unreachable)?;
    // Too many requests, or trouble on their side: both pass.
    if status == 429 || status >= 500 {
        return Err(CloudError::Unreachable { kind: kind.name(), detail: status.to_string() });
    }
    Ok((status, serde_json::from_str(&text).unwrap_or(Value::Null)))
}

/// A signed-in account's files. Keep one per account, so a new access token reaches everyone.
#[derive(uniffi::Object)]
pub struct CloudClient {
    agent: Agent,
    session: Mutex<CloudSession>,
    store: Option<Arc<dyn CloudSessionStore>>,
}

#[uniffi::export]
impl CloudClient {
    #[uniffi::constructor]
    pub fn new(session: CloudSession, store: Arc<dyn CloudSessionStore>) -> Self {
        Self { agent: agent(), session: Mutex::new(session), store: Some(store) }
    }

    /// Everything in a folder.
    pub fn list(&self, path: String) -> Result<Vec<CloudEntry>> {
        match self.kind() {
            CloudKind::Dropbox => self.list_dropbox(&path),
            CloudKind::OneDrive => self.list_onedrive(&path),
        }
    }

    /// Looks up one file.
    pub fn file(&self, path: String) -> Result<CloudEntry> {
        let folder = path.rsplit_once('/').map_or("", |(f, _)| f);
        let found = match self.kind() {
            CloudKind::Dropbox => entry(folder, &self.post("/2/files/get_metadata", json!({ "path": path }))?),
            CloudKind::OneDrive => onedrive_entry(folder, &self.get(&onedrive_item(&path))?),
        };
        found.ok_or_else(|| self.bad_response())
    }

    /// An address the file can be downloaded from, without signing in, for the next hour or so. Ask
    /// again for each download.
    pub fn download_url(&self, path: String) -> Result<String> {
        let link = match self.kind() {
            CloudKind::Dropbox => text(&self.post("/2/files/get_temporary_link", json!({ "path": path }))?["link"]),
            CloudKind::OneDrive => text(&self.get(&onedrive_item(&path))?["@microsoft.graph.downloadUrl"]),
        };
        link.ok_or_else(|| self.bad_response())
    }

    /// Makes the service forget this sign-in. The app forgets it whether or not this works.
    /// Microsoft has no way for an app to do this; people can in their account's settings.
    pub fn sign_out(&self) -> Result<()> {
        match self.kind() {
            CloudKind::Dropbox => self.post("/2/auth/token/revoke", Value::Null).map(|_| ()),
            CloudKind::OneDrive => Ok(()),
        }
    }
}

impl CloudClient {
    fn kind(&self) -> CloudKind {
        self.session.lock().unwrap().kind
    }

    fn bad_response(&self) -> CloudError {
        CloudError::BadResponse { kind: self.kind().name() }
    }

    fn account(&self) -> Result<String> {
        Ok(match self.kind() {
            CloudKind::Dropbox => text(&self.post("/2/users/get_current_account", Value::Null)?["email"]),
            // Says whose files these are without asking to read the person's profile too.
            CloudKind::OneDrive => {
                let user = &self.get("/me/drive")?["owner"]["user"];
                text(&user["email"]).or_else(|| text(&user["displayName"]))
            }
        }
        .unwrap_or_default())
    }

    fn list_dropbox(&self, path: &str) -> Result<Vec<CloudEntry>> {
        let mut entries = Vec::new();
        let mut page = self.post("/2/files/list_folder", json!({ "path": path, "limit": 2000 }))?;
        loop {
            for e in page["entries"].as_array().ok_or_else(|| self.bad_response())? {
                entries.extend(entry(path, e));
            }
            if page["has_more"] != true {
                return Ok(entries);
            }
            page = self.post("/2/files/list_folder/continue", json!({ "cursor": page["cursor"] }))?;
        }
    }

    fn list_onedrive(&self, path: &str) -> Result<Vec<CloudEntry>> {
        let mut entries = Vec::new();
        let colon = if path.is_empty() { "" } else { ":" };
        let mut call = format!("{}{colon}/children?$top=1000&$select=name,size,file,folder,remoteItem,specialFolder", onedrive_item(path));
        loop {
            let page = self.get(&call)?;
            entries.extend(page["value"].as_array().ok_or_else(|| self.bad_response())?.iter().filter_map(|e| onedrive_entry(path, e)));
            let Some(next) = text(&page["@odata.nextLink"]) else { return Ok(entries) };
            // A whole address. The sign-in goes along, so it mustn't lead anywhere else.
            let api = self.session.lock().unwrap().api.clone();
            call = next.strip_prefix(&api).filter(|rest| rest.starts_with('/')).ok_or_else(|| self.bad_response())?.to_owned();
        }
    }

    fn post(&self, call: &str, args: Value) -> Result<Value> {
        self.ask(call, Some(&args))
    }

    fn get(&self, call: &str) -> Result<Value> {
        self.ask(call, None)
    }

    /// Asks the service, again after a moment if it's busy, as going through a big folder can make it.
    fn ask(&self, call: &str, args: Option<&Value>) -> Result<Value> {
        let mut waits = BUSY_WAITS.iter();
        loop {
            match (self.ask_once(call, args), waits.next()) {
                (Err(CloudError::Unreachable { detail, .. }), Some(wait)) if detail.parse::<u16>().is_ok() => std::thread::sleep(*wait),
                (answer, _) => return answer,
            }
        }
    }

    fn ask_once(&self, call: &str, args: Option<&Value>) -> Result<Value> {
        let kind = self.kind();
        let name = kind.name();
        let mut refreshed = false;
        loop {
            let s = self.fresh_session()?;
            let body = args.map_or(Body::None, |a| Body::Json(a.clone()));
            let (status, body) = send(&self.agent, kind, &format!("{}{call}", s.api), Some(&s.access_token), body)?;
            let why = body["error_summary"].as_str().unwrap_or_default();
            match status {
                200 => return Ok(body),
                401 if (kind == CloudKind::OneDrive || why.starts_with("expired_access_token")) && !refreshed => {
                    refreshed = true;
                    let mut current = self.session.lock().unwrap();
                    // Another request may have refreshed it meanwhile.
                    if current.access_token == s.access_token {
                        self.refresh(&mut current)?;
                    }
                }
                401 => return Err(CloudError::SignedOut { kind: name }),
                404 if kind == CloudKind::OneDrive => return Err(CloudError::NotFound { kind: name }),
                409 if why.contains("not_found") => return Err(CloudError::NotFound { kind: name }),
                _ => return Err(CloudError::Refused { kind: name, code: status.into() }),
            }
        }
    }

    /// The session, with a new access token if the old one is about to run out.
    fn fresh_session(&self) -> Result<CloudSession> {
        let mut s = self.session.lock().unwrap();
        if s.expires_at.is_some_and(|at| at < now_secs() + 60) {
            self.refresh(&mut s)?;
        }
        Ok(s.clone())
    }

    fn refresh(&self, s: &mut CloudSession) -> Result<()> {
        let signed_out = CloudError::SignedOut { kind: s.kind.name() };
        let Some(token) = &s.refresh_token else { return Err(signed_out) };
        let form = [("grant_type", "refresh_token"), ("refresh_token", token), ("client_id", &s.client_id)];
        let (status, body) = send(&self.agent, s.kind, &s.kind.token_url(&s.api), None, Body::Form(&form))?;
        match status {
            200 => take_tokens(s, &body)?,
            400 | 401 => return Err(signed_out),
            code => return Err(CloudError::Refused { kind: s.kind.name(), code: code.into() }),
        }
        if let Some(store) = &self.store {
            store.save(s.clone());
        }
        Ok(())
    }
}

fn entry(folder: &str, e: &Value) -> Option<CloudEntry> {
    let name = text(&e["name"])?;
    let path = format!("{folder}/{name}");
    Some(CloudEntry { name, path, is_folder: e[".tag"] == "folder", size: e["size"].as_i64().unwrap_or(0) })
}

/// Where Microsoft keeps a file or folder.
fn onedrive_item(path: &str) -> String {
    let names: String = path.split('/').filter(|n| !n.is_empty()).map(|n| format!("/{}", encode(n))).collect();
    if names.is_empty() { "/me/drive/root".into() } else { format!("/me/drive/root:{names}") }
}

/// `None` for what can't be opened by its path or isn't a file: folders shared by others, notebooks,
/// and the Personal Vault, which is locked for apps and would end the look through the whole drive.
fn onedrive_entry(folder: &str, e: &Value) -> Option<CloudEntry> {
    let name = text(&e["name"])?;
    let is_folder = !e["folder"].is_null();
    let vault = e["specialFolder"]["name"] == "vault" || (folder.is_empty() && is_folder && name == "Personal Vault");
    if vault || !e["remoteItem"].is_null() || (!is_folder && e["file"].is_null()) {
        return None;
    }
    let path = format!("{folder}/{name}");
    Some(CloudEntry { name, path, is_folder, size: if is_folder { 0 } else { e["size"].as_i64().unwrap_or(0) } })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{BufRead, BufReader, Read, Write};
    use std::net::TcpListener;

    /// Answers one request per entry, in order, and hands back what was asked.
    fn serve(answers: Vec<(u16, Value)>) -> (String, std::thread::JoinHandle<Vec<String>>) {
        serve_at("127.0.0.1:0", answers)
    }

    fn serve_at(address: &str, answers: Vec<(u16, Value)>) -> (String, std::thread::JoinHandle<Vec<String>>) {
        let listener = TcpListener::bind(address).unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let asked = std::thread::spawn(move || {
            answers
                .into_iter()
                .map(|(status, body)| {
                    let (mut stream, _) = listener.accept().unwrap();
                    let mut r = BufReader::new(stream.try_clone().unwrap());
                    let (mut seen, mut length) = (String::new(), 0);
                    loop {
                        let mut line = String::new();
                        r.read_line(&mut line).unwrap();
                        if line.trim().is_empty() {
                            break;
                        }
                        let lower = line.to_lowercase();
                        if let Some(n) = lower.strip_prefix("content-length:") {
                            length = n.trim().parse().unwrap();
                        }
                        if seen.is_empty() || lower.starts_with("authorization:") {
                            seen += &line;
                        }
                    }
                    let mut sent = vec![0; length];
                    r.read_exact(&mut sent).unwrap();
                    let body = body.to_string();
                    write!(stream, "HTTP/1.1 {status} X\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}", body.len()).unwrap();
                    seen + &String::from_utf8(sent).unwrap()
                })
                .collect()
        });
        (base, asked)
    }

    #[derive(Default)]
    struct Saved(Mutex<Vec<String>>);
    impl CloudSessionStore for Saved {
        fn save(&self, s: CloudSession) {
            self.0.lock().unwrap().push(s.access_token);
        }
    }

    fn client(kind: CloudKind, api: String) -> (CloudClient, Arc<Saved>) {
        let session = CloudSession {
            kind,
            client_id: "app".into(),
            api,
            account: "".into(),
            access_token: "old".into(),
            refresh_token: Some("r/1".into()),
            expires_at: None,
        };
        let saved = Arc::new(Saved::default());
        (CloudClient::new(session, saved.clone()), saved)
    }

    #[test]
    fn the_sign_in_page_gets_what_dropbox_needs() {
        // The example from RFC 7636.
        let url = cloud_sign_in_url(CloudKind::Dropbox, "k".into(), "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk".into(), "s".into());
        assert!(url.contains("code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM&"));
        assert!(url.contains("redirect_uri=talewind%3A%2F%2Fdropbox&state=s"));
        assert_eq!(cloud_kind_of_redirect("talewind://dropbox?code=1".into()), Some(CloudKind::Dropbox));
        assert_eq!(cloud_kind_of_redirect("talewind://dropboxes".into()), None);
    }

    #[test]
    fn signs_in_to_dropbox() {
        let (base, asked) = serve(vec![
            (200, json!({ "access_token": "a", "refresh_token": "r", "expires_in": 14400 })),
            (200, json!({ "email": "me@example.com" })),
        ]);
        let s = finish(CloudKind::Dropbox, "app".into(), "talewind://dropbox?code=c%2F1&state=st", "ver", "st", &base).ok().unwrap();
        assert_eq!((s.account.as_str(), s.access_token.as_str(), s.refresh_token.as_deref()), ("me@example.com", "a", Some("r")));
        assert!(s.expires_at.unwrap() > now_secs() + 14000);
        let asked = asked.join().unwrap();
        assert!(asked[0].contains("code=c%2F1&code_verifier=ver&client_id=app"));
        assert!(asked[1].to_lowercase().contains("authorization: bearer a"));
    }

    #[test]
    fn refuses_answers_it_did_not_ask_for() {
        let end = |kind, url: &str, state: &str| finish(kind, "app".into(), url, "v", state, "http://127.0.0.1:1").err().unwrap();
        for url in ["talewind://dropbox?code=1", "talewind://dropbox?code=1&state=other", "talewind://dropbox?error=access_denied&state=st"] {
            assert!(matches!(end(CloudKind::Dropbox, url, "st"), CloudError::SignInFailed { .. }));
        }
        assert!(matches!(end(CloudKind::Dropbox, "talewind://dropbox?code=1&state=", ""), CloudError::SignInFailed { .. }));
    }

    #[test]
    fn lists_a_long_dropbox_folder_and_renews_the_token() {
        let (base, asked) = serve(vec![
            (401, json!({ "error_summary": "expired_access_token/.." })),
            (200, json!({ "access_token": "new", "expires_in": 14400 })),
            (200, json!({ "entries": [{ ".tag": "folder", "name": "Dune" }], "has_more": true, "cursor": "cur" })),
            (200, json!({ "entries": [{ ".tag": "file", "name": "é #1.m4b", "size": 7 }], "has_more": false })),
        ]);
        let (c, saved) = client(CloudKind::Dropbox, base);
        let found = c.list("/Books".into()).unwrap();
        assert_eq!(
            found,
            [
                CloudEntry { name: "Dune".into(), path: "/Books/Dune".into(), is_folder: true, size: 0 },
                CloudEntry { name: "é #1.m4b".into(), path: "/Books/é #1.m4b".into(), is_folder: false, size: 7 },
            ]
        );
        let asked = asked.join().unwrap();
        assert!(asked[1].contains("refresh_token=r%2F1&client_id=app"));
        assert!(asked[2].to_lowercase().contains("bearer new"));
        assert!(asked[3].contains(r#"{"cursor":"cur"}"#));
        assert_eq!(*saved.0.lock().unwrap(), ["new"]);
        assert_eq!(c.session.lock().unwrap().refresh_token.as_deref(), Some("r/1"));
    }

    #[test]
    fn dropbox_says_why_it_fails() {
        let (base, _) = serve(vec![
            (409, json!({ "error_summary": "path/not_found/." })),
            (429, Value::Null),
            (200, json!({ "name": "x", ".tag": "file" })),
            (429, Value::Null),
            (503, Value::Null),
            (401, json!({ "error_summary": "expired_access_token/" })),
            (400, json!({ "error": "invalid_grant" })),
        ]);
        let (c, _) = client(CloudKind::Dropbox, base);
        assert!(matches!(c.download_url("/x".into()), Err(CloudError::NotFound { .. })));
        assert_eq!(c.file("/x".into()).unwrap().name, "x");
        assert!(matches!(c.file("/x".into()), Err(CloudError::Unreachable { .. })));
        assert!(matches!(c.list("".into()), Err(CloudError::SignedOut { .. })));
    }

    #[test]
    fn signs_in_to_onedrive() {
        let url = cloud_sign_in_url(CloudKind::OneDrive, "k".into(), "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk".into(), "s".into());
        assert!(url.starts_with("https://login.microsoftonline.com/common/oauth2/v2.0/authorize?"));
        assert!(url.contains("scope=Files.Read%20offline_access&"));
        assert!(url.contains("code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM&"));
        assert!(url.contains("redirect_uri=talewind%3A%2F%2Fonedrive&state=s"));
        assert_eq!(cloud_kind_of_redirect("talewind://onedrive/?code=1".into()), Some(CloudKind::OneDrive));
        assert_eq!(CloudKind::OneDrive.token_url(ONEDRIVE_API), "https://login.microsoftonline.com/common/oauth2/v2.0/token");

        let (base, asked) = serve(vec![
            (200, json!({ "access_token": "a", "refresh_token": "r", "expires_in": 3600 })),
            (200, json!({ "owner": { "user": { "displayName": "Ann", "email": "ann@example.com" } } })),
        ]);
        let s = finish(CloudKind::OneDrive, "app".into(), "talewind://onedrive?code=c&state=st", "ver", "st", &base).ok().unwrap();
        assert_eq!((s.account.as_str(), s.access_token.as_str(), s.refresh_token.as_deref()), ("ann@example.com", "a", Some("r")));
        assert!(asked.join().unwrap()[1].starts_with("GET /me/drive "));
    }

    /// Like `serve`, for answers that have to name the server's own address, as `BASE`.
    fn serve_pages(answers: Vec<(u16, String)>) -> (String, std::thread::JoinHandle<Vec<String>>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        drop(listener);
        let answers = answers.into_iter().map(|(status, body)| (status, serde_json::from_str(&body.replace("BASE", &base)).unwrap())).collect();
        serve_at(&base["http://".len()..], answers)
    }

    #[test]
    fn lists_a_long_onedrive_folder_and_keeps_the_new_refresh_token() {
        let (base, asked) = serve_pages(vec![
            (401, r#"{ "error": { "code": "InvalidAuthenticationToken" } }"#.into()),
            (200, r#"{ "access_token": "new", "refresh_token": "r2", "expires_in": 3600 }"#.into()),
            (200, r#"{ "value": [{ "name": "Dune", "size": 99, "folder": {} }, { "name": "Notes", "package": {} },
                { "name": "Theirs", "folder": {}, "remoteItem": {} }], "@odata.nextLink": "BASE/me/more?$skiptoken=x" }"#.into()),
            (200, r#"{ "value": [{ "name": "é #1.m4b", "size": 7, "file": {} }] }"#.into()),
        ]);
        let (c, saved) = client(CloudKind::OneDrive, base);
        assert_eq!(
            c.list("/My Books/50%".into()).unwrap(),
            [
                CloudEntry { name: "Dune".into(), path: "/My Books/50%/Dune".into(), is_folder: true, size: 0 },
                CloudEntry { name: "é #1.m4b".into(), path: "/My Books/50%/é #1.m4b".into(), is_folder: false, size: 7 },
            ]
        );
        let asked = asked.join().unwrap();
        assert!(asked[0].starts_with("GET /me/drive/root:/My%20Books/50%25:/children?$top=1000&"));
        assert!(asked[2].to_lowercase().contains("bearer new"));
        assert!(asked[3].starts_with("GET /me/more?$skiptoken=x "));
        assert_eq!(*saved.0.lock().unwrap(), ["new"]);
        assert_eq!(c.session.lock().unwrap().refresh_token.as_deref(), Some("r2"));
    }

    #[test]
    fn onedrive_keeps_the_sign_in_to_itself_and_says_why_it_fails() {
        let (base, asked) = serve(vec![
            (200, json!({ "value": [{ "name": "Personal Vault", "folder": {} }, { "name": "Tresor", "folder": {}, "specialFolder": { "name": "vault" } }] })),
            (200, json!({ "value": [], "@odata.nextLink": "https://example.com/me/more" })),
            (200, json!({ "name": "x.mp3", "file": {}, "@microsoft.graph.downloadUrl": "https://example.com/x" })),
            (404, json!({ "error": { "code": "itemNotFound" } })),
            (403, json!({ "error": { "code": "accessDenied" } })),
        ]);
        let (c, _) = client(CloudKind::OneDrive, base);
        assert_eq!(c.list("".into()).unwrap(), []);
        assert!(matches!(c.list("".into()), Err(CloudError::BadResponse { .. })));
        assert_eq!(c.download_url("/x.mp3".into()).unwrap(), "https://example.com/x");
        assert!(matches!(c.file("/gone.mp3".into()), Err(CloudError::NotFound { .. })));
        assert!(matches!(c.file("/no.mp3".into()), Err(CloudError::Refused { code: 403, .. })));
        assert!(asked.join().unwrap()[0].starts_with("GET /me/drive/root/children?"));
    }
}
