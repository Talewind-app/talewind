//! Cloud storage that Talewind signs in to itself: Dropbox and pCloud. Their own Android apps can't
//! be counted on to share folders, so this lists the folders and finds where to download the files.
//!
//! Files and folders go by their path, `/` between names and empty for the top. Calls block, so run
//! them off the UI thread.

use crate::servers::{agent, encode, now_secs, text};
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use ureq::http::Request;
use ureq::Agent;

const DROPBOX_API: &str = "https://api.dropboxapi.com";
const DROPBOX_SIGN_IN: &str = "https://www.dropbox.com/oauth2/authorize";
const PCLOUD_SIGN_IN: &str = "https://my.pcloud.com/oauth2/authorize";
/// Where the browser sends the person back to. The same addresses are registered with each service
/// and in the Android manifest.
const DROPBOX_REDIRECT: &str = "talewind://dropbox";
const PCLOUD_REDIRECT: &str = "pcloud-oauth://app.talewind";
/// A folder with thousands of files runs to several megabytes.
const MAX_BODY: u64 = 64 * 1024 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, uniffi::Enum)]
pub enum CloudKind {
    Dropbox,
    PCloud,
}

impl CloudKind {
    fn name(self) -> &'static str {
        match self {
            CloudKind::Dropbox => "Dropbox",
            CloudKind::PCloud => "pCloud",
        }
    }

    fn redirect(self) -> &'static str {
        match self {
            CloudKind::Dropbox => DROPBOX_REDIRECT,
            CloudKind::PCloud => PCLOUD_REDIRECT,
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
    /// Where the account lives: pCloud keeps American and European accounts apart.
    pub api: String,
    /// The account's e-mail address, to show to the person.
    pub account: String,
    pub access_token: String,
    /// Dropbox only. pCloud's tokens don't expire.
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
    match kind {
        CloudKind::Dropbox => {
            let challenge = URL_SAFE_NO_PAD.encode(Sha256::digest(verifier));
            format!(
                "{DROPBOX_SIGN_IN}?response_type=code&token_access_type=offline&code_challenge_method=S256\
                 &code_challenge={challenge}&client_id={id}&redirect_uri={back}&state={state}"
            )
        }
        CloudKind::PCloud => format!("{PCLOUD_SIGN_IN}?response_type=token&client_id={id}&redirect_uri={back}&state={state}"),
    }
}

/// Which service a browser came back from, or `None` if the address is something else.
#[uniffi::export]
pub fn cloud_kind_of_redirect(url: String) -> Option<CloudKind> {
    [CloudKind::Dropbox, CloudKind::PCloud].into_iter().find(|k| {
        // Browsers may add a slash.
        url.strip_prefix(k.redirect()).is_some_and(|rest| rest.is_empty() || rest.starts_with(['/', '?', '#']))
    })
}

/// Turns the address the browser came back with into a session.
#[uniffi::export]
pub fn cloud_finish_sign_in(kind: CloudKind, client_id: String, url: String, verifier: String, state: String) -> Result<CloudSession> {
    finish(kind, client_id, &url, &verifier, &state, DROPBOX_API)
}

fn finish(kind: CloudKind, client_id: String, url: &str, verifier: &str, state: &str, dropbox: &str) -> Result<CloudSession> {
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
        api: dropbox.to_owned(),
        account: String::new(),
        access_token: String::new(),
        refresh_token: None,
        expires_at: None,
    };
    match kind {
        CloudKind::Dropbox => {
            let code = get("code").ok_or_else(|| failed(&get("error").unwrap_or_default()))?;
            let form = [
                ("grant_type", "authorization_code"),
                ("code", &code),
                ("code_verifier", verifier),
                ("client_id", &session.client_id.clone()),
                ("redirect_uri", kind.redirect()),
            ];
            let (status, body) = send(&agent, kind, &format!("{dropbox}/oauth2/token"), None, Body::Form(&form))?;
            if status != 200 {
                return Err(failed(&body.to_string()));
            }
            take_tokens(&mut session, &body)?;
        }
        CloudKind::PCloud => {
            session.access_token = get("access_token").ok_or_else(|| failed(&get("error").unwrap_or_default()))?;
            let host = get("hostname").unwrap_or_else(|| "api.pcloud.com".into());
            if !host.ends_with(".pcloud.com") || host.contains(['/', '@', ':', '?', '#']) {
                return Err(failed("wrong host"));
            }
            session.api = format!("https://{host}");
        }
    }
    let client = CloudClient { agent, session: Mutex::new(session), store: None };
    let account = client.account()?;
    let mut session = client.session.into_inner().unwrap();
    session.account = account;
    Ok(session)
}

/// What a redirect says, in its query (Dropbox) or behind the `#` (pCloud).
fn answer_in(url: &str) -> HashMap<String, String> {
    let rest = url.split_once(['?', '#']).map_or("", |(_, r)| r);
    rest.split(['&', '#', '?'])
        .filter_map(|pair| pair.split_once('='))
        .map(|(k, v)| (k.to_owned(), decode(v)))
        .collect()
}

fn decode(s: &str) -> String {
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

/// Reads Dropbox's answer to a sign-in or a refresh. A refresh keeps the refresh token.
fn take_tokens(s: &mut CloudSession, body: &Value) -> Result<()> {
    s.access_token = text(&body["access_token"]).ok_or(CloudError::BadResponse { kind: s.kind.name() })?;
    s.refresh_token = text(&body["refresh_token"]).or(s.refresh_token.take());
    s.expires_at = body["expires_in"].as_i64().map(|secs| now_secs() + secs);
    Ok(())
}

enum Body<'a> {
    None,
    Json(Value),
    Form(&'a [(&'a str, &'a str)]),
}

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
        let kind = self.kind();
        let mut entries = Vec::new();
        match kind {
            CloudKind::Dropbox => {
                let mut page = self.dropbox("/2/files/list_folder", json!({ "path": path, "limit": 2000 }))?;
                loop {
                    for e in page["entries"].as_array().ok_or(CloudError::BadResponse { kind: kind.name() })? {
                        entries.extend(entry(&path, e, e[".tag"] == "folder"));
                    }
                    if page["has_more"] != true {
                        break;
                    }
                    page = self.dropbox("/2/files/list_folder/continue", json!({ "cursor": page["cursor"] }))?;
                }
            }
            CloudKind::PCloud => {
                let folder = self.pcloud("listfolder", if path.is_empty() { "/" } else { &path })?;
                for e in folder["metadata"]["contents"].as_array().ok_or(CloudError::BadResponse { kind: kind.name() })? {
                    entries.extend(entry(&path, e, e["isfolder"] == true));
                }
            }
        }
        Ok(entries)
    }

    /// Looks up one file.
    pub fn file(&self, path: String) -> Result<CloudEntry> {
        let found = match self.kind() {
            CloudKind::Dropbox => self.dropbox("/2/files/get_metadata", json!({ "path": path }))?,
            CloudKind::PCloud => self.pcloud("stat", &path)?["metadata"].take(),
        };
        let folder = path.rsplit_once('/').map_or("", |(f, _)| f);
        entry(folder, &found, false).ok_or(CloudError::BadResponse { kind: self.kind().name() })
    }

    /// An address the file can be downloaded from, without signing in, for the next few hours. Ask
    /// again for each download.
    pub fn download_url(&self, path: String) -> Result<String> {
        let bad = CloudError::BadResponse { kind: self.kind().name() };
        match self.kind() {
            CloudKind::Dropbox => text(&self.dropbox("/2/files/get_temporary_link", json!({ "path": path }))?["link"]).ok_or(bad),
            CloudKind::PCloud => {
                let link = self.pcloud("getfilelink", &path)?;
                match (text(&link["hosts"][0]), text(&link["path"])) {
                    (Some(host), Some(path)) => Ok(format!("https://{host}{path}")),
                    _ => Err(bad),
                }
            }
        }
    }

    /// Makes the service forget this sign-in. The app forgets it whether or not this works.
    pub fn sign_out(&self) -> Result<()> {
        match self.kind() {
            CloudKind::Dropbox => self.dropbox("/2/auth/token/revoke", Value::Null).map(|_| ()),
            CloudKind::PCloud => self.pcloud("logout", "").map(|_| ()),
        }
    }
}

impl CloudClient {
    fn kind(&self) -> CloudKind {
        self.session.lock().unwrap().kind
    }

    fn account(&self) -> Result<String> {
        let email = match self.kind() {
            CloudKind::Dropbox => self.dropbox("/2/users/get_current_account", Value::Null)?["email"].take(),
            CloudKind::PCloud => self.pcloud("userinfo", "")?["email"].take(),
        };
        Ok(text(&email).unwrap_or_default())
    }

    fn dropbox(&self, call: &str, args: Value) -> Result<Value> {
        let name = self.kind().name();
        let mut refreshed = false;
        loop {
            let s = self.fresh_session()?;
            let (status, body) = send(&self.agent, s.kind, &format!("{}{call}", s.api), Some(&s.access_token), Body::Json(args.clone()))?;
            let why = body["error_summary"].as_str().unwrap_or_default();
            match status {
                200 => return Ok(body),
                401 if why.starts_with("expired_access_token") && !refreshed => {
                    refreshed = true;
                    let mut current = self.session.lock().unwrap();
                    // Another request may have refreshed it meanwhile.
                    if current.access_token == s.access_token {
                        self.refresh(&mut current)?;
                    }
                }
                401 => return Err(CloudError::SignedOut { kind: name }),
                409 if why.contains("not_found") => return Err(CloudError::NotFound { kind: name }),
                _ => return Err(CloudError::Refused { kind: name, code: status.into() }),
            }
        }
    }

    /// pCloud answers 200 to everything, and says in `result` how it went.
    fn pcloud(&self, call: &str, path: &str) -> Result<Value> {
        let s = self.session.lock().unwrap().clone();
        let name = s.kind.name();
        let query = if path.is_empty() { String::new() } else { format!("?path={}", encode(path)) };
        let (status, body) = send(&self.agent, s.kind, &format!("{}/{call}{query}", s.api), Some(&s.access_token), Body::None)?;
        match body["result"].as_i64() {
            Some(0) => Ok(body),
            Some(1000 | 2000 | 2094) => Err(CloudError::SignedOut { kind: name }),
            Some(2002 | 2005 | 2009 | 2055) => Err(CloudError::NotFound { kind: name }),
            Some(code @ 4000..=5999) => Err(CloudError::Unreachable { kind: name, detail: code.to_string() }),
            Some(code) => Err(CloudError::Refused { kind: name, code }),
            None if status == 401 => Err(CloudError::SignedOut { kind: name }),
            None => Err(CloudError::BadResponse { kind: name }),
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
        let (status, body) = send(&self.agent, s.kind, &format!("{}/oauth2/token", s.api), None, Body::Form(&form))?;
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

/// Both services call these fields the same.
fn entry(folder: &str, e: &Value, is_folder: bool) -> Option<CloudEntry> {
    let name = text(&e["name"])?;
    let path = format!("{folder}/{name}");
    Some(CloudEntry { name, path, is_folder, size: e["size"].as_i64().unwrap_or(0) })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{BufRead, BufReader, Read, Write};
    use std::net::TcpListener;

    /// Answers one request per entry, in order, and hands back what was asked.
    fn serve(answers: Vec<(u16, Value)>) -> (String, std::thread::JoinHandle<Vec<String>>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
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
    fn sign_in_pages_carry_what_each_service_needs() {
        // The example from RFC 7636.
        let url = cloud_sign_in_url(CloudKind::Dropbox, "k".into(), "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk".into(), "s".into());
        assert!(url.contains("code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM&"));
        assert!(url.contains("redirect_uri=talewind%3A%2F%2Fdropbox&state=s"));
        assert!(cloud_sign_in_url(CloudKind::PCloud, "k".into(), "v".into(), "s".into()).contains("response_type=token&client_id=k&redirect_uri=pcloud-oauth%3A%2F%2Fapp.talewind"));
        assert_eq!(cloud_kind_of_redirect("talewind://dropbox?code=1".into()), Some(CloudKind::Dropbox));
        assert_eq!(cloud_kind_of_redirect("pcloud-oauth://app.talewind/#a=1".into()), Some(CloudKind::PCloud));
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
        for host in ["evil.example", "evil.example/.pcloud.com", "evil.example%23.pcloud.com"] {
            let url = format!("pcloud-oauth://app.talewind#access_token=t&state=st&hostname={host}");
            assert!(matches!(end(CloudKind::PCloud, &url, "st"), CloudError::SignInFailed { .. }));
        }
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
            (401, json!({ "error_summary": "expired_access_token/" })),
            (400, json!({ "error": "invalid_grant" })),
        ]);
        let (c, _) = client(CloudKind::Dropbox, base);
        assert!(matches!(c.download_url("/x".into()), Err(CloudError::NotFound { .. })));
        assert!(matches!(c.file("/x".into()), Err(CloudError::Unreachable { .. })));
        assert!(matches!(c.list("".into()), Err(CloudError::SignedOut { .. })));
    }

    #[test]
    fn reads_pcloud() {
        let (base, asked) = serve(vec![
            (200, json!({ "result": 0, "metadata": { "contents": [{ "name": "A & B", "isfolder": true }, { "name": "c.mp3", "isfolder": false, "size": 5 }] } })),
            (200, json!({ "result": 0, "metadata": { "name": "c.mp3", "size": 5, "isfolder": false } })),
            (200, json!({ "result": 0, "hosts": ["c1.pcloud.com"], "path": "/h/c.mp3" })),
            (200, json!({ "result": 2009 })),
            (200, json!({ "result": 2094 })),
            (200, json!({ "result": 5000 })),
        ]);
        let (c, _) = client(CloudKind::PCloud, base);
        let found = c.list("".into()).unwrap();
        assert_eq!((found[0].path.as_str(), found[0].is_folder, found[1].size), ("/A & B", true, 5));
        assert_eq!(c.file("/A & B/c.mp3".into()).unwrap().path, "/A & B/c.mp3");
        assert_eq!(c.download_url("/A & B/c.mp3".into()).unwrap(), "https://c1.pcloud.com/h/c.mp3");
        assert!(matches!(c.file("/x".into()), Err(CloudError::NotFound { .. })));
        assert!(matches!(c.file("/x".into()), Err(CloudError::SignedOut { .. })));
        assert!(matches!(c.file("/x".into()), Err(CloudError::Unreachable { .. })));
        let asked = asked.join().unwrap();
        assert!(asked[0].starts_with("GET /listfolder?path=%2F "));
        assert!(asked[1].starts_with("GET /stat?path=%2FA%20%26%20B%2Fc.mp3 "));
    }
}
