//! Audiobookshelf. Servers from 2.26 hand out access tokens that last an hour plus a refresh token
//! that changes on every use; older ones hand out one permanent token.

use super::*;
use base64::engine::general_purpose::STANDARD;
use crate::cloud::answer_in;
use serde_json::json;
use sha2::{Digest, Sha256};

/// Refresh a token this long before it expires.
const EXPIRY_MARGIN_SECS: i64 = 120;
/// Where the browser goes after signing in. The app's manifest has it too, and a server's admin has to allow it.
pub(super) const REDIRECT: &str = "talewind://audiobookshelf";
const MAX_AUTHORS_SEARCHED: usize = 3;

fn bad() -> ServerError {
    ServerError::BadResponse { kind: ServerKind::Audiobookshelf.name() }
}

/// What the server says about itself.
pub(super) fn probe(door: &mut Door, timeout: Duration) -> Result<Value> {
    let status = door.fetch("/status", timeout)?;
    if status.get("isInit").is_none() {
        return Err(ServerError::WrongServer { kind: door.kind.name() });
    }
    Ok(status)
}

pub(super) fn sign_in(mut door: Door, username: &str, password: &str) -> Result<ServerSession> {
    let status = probe(&mut door, TIMEOUT)?;
    let methods = status["authMethods"].as_array().map(Vec::as_slice).unwrap_or_default();
    if !methods.is_empty() && !methods.iter().any(|m| m == "local") {
        return Err(ServerError::PasswordSignInDisabled);
    }
    let reply = door.post("/login", &[("x-return-tokens", "true".into())], json!({ "username": username, "password": password }))?;
    match reply.status.as_u16() {
        200..=299 => {}
        401 => return Err(ServerError::BadCredentials),
        status => return Err(ServerError::Refused { kind: door.kind.name(), status }),
    }
    signed_in(door, &reply.body)
}

/// The session in the server's answer to a sign-in.
fn signed_in(door: Door, body: &str) -> Result<ServerSession> {
    let body: Value = serde_json::from_str(body).map_err(|_| bad())?;
    let user = &body["user"];
    let refresh_token = text(&user["refreshToken"]);
    // Without a refresh token the hourly one is no use: older servers' permanent token is.
    let access_token = match refresh_token {
        Some(_) => text(&user["accessToken"]),
        None => text(&user["token"]).or_else(|| text(&user["accessToken"])),
    };
    let mut session = door.session(
        text(&user["id"]).ok_or_else(bad)?,
        text(&user["username"]).unwrap_or_default(),
        access_token.ok_or_else(bad)?,
    );
    session.refresh_token = refresh_token;
    Ok(session)
}

/// Asks the server where to sign in. It remembers the sign-in by its cookies for ten minutes.
pub(super) fn start_browser(mut door: Door, addresses: &[String], headers: &[ServerHeader]) -> Result<BrowserSignIn> {
    let status = probe(&mut door, TIMEOUT)?;
    if !status["authMethods"].as_array().is_some_and(|all| all.iter().any(|m| m == "openid")) {
        return Err(ServerError::SingleSignOnDisabled);
    }
    let (verifier, state) = (random()?, random()?);
    let challenge = URL_SAFE_NO_PAD.encode(Sha256::digest(&verifier));
    let url = format!(
        "{}/auth/openid?response_type=code&code_challenge_method=S256&code_challenge={challenge}&redirect_uri={}&state={state}",
        door.base,
        encode(REDIRECT)
    );
    let reply = exchange(&door.agent, door.kind.name(), Method::GET, &url, &door.headers, &[], None, TIMEOUT)?;
    if reply.status == StatusCode::BAD_REQUEST && reply.body.contains("redirect_uri") {
        return Err(ServerError::AppNotAllowed { address: REDIRECT });
    }
    let url = match reply.location {
        // Whatever the server says, only a web page may open.
        Some(l) if l.starts_with("https://") || l.starts_with("http://") => l,
        _ => return Err(ServerError::Refused { kind: door.kind.name(), status: reply.status.as_u16() }),
    };
    let pairs = |all: &[ServerHeader]| all.iter().map(|h| json!([h.name, h.value])).collect::<Vec<_>>();
    let pending = json!({
        "base": door.base, "device": door.device_id, "door_headers": pairs(&door.headers),
        "addresses": addresses, "headers": pairs(headers),
        "cookies": reply.cookies.join("; "), "verifier": verifier, "state": state,
    });
    Ok(BrowserSignIn { url, pending: pending.to_string() })
}

pub(super) fn finish_browser(pending: &str, url: &str) -> Result<ServerSession> {
    let failed = || ServerError::SingleSignOnFailed;
    let p: Value = serde_json::from_str(pending).map_err(|_| failed())?;
    let own = |name: &str| text(&p[name]).ok_or_else(failed);
    let got = answer_in(url);
    let state = own("state")?;
    // Another app could open this address too, to have its own account used here.
    if got.get("state") != Some(&state) {
        return Err(failed());
    }
    let code = got.get("code").filter(|c| !c.is_empty() && *c != "undefined").ok_or_else(failed)?;
    let headers = |name: &str| -> Vec<ServerHeader> {
        let all = p[name].as_array().map(Vec::as_slice).unwrap_or_default();
        all.iter().filter_map(|h| Some(ServerHeader { name: text(&h[0])?, value: text(&h[1])? })).collect()
    };
    let door = Door::new(ServerKind::Audiobookshelf, &own("base")?, headers("door_headers"), own("device")?)?;
    let url = format!("{}/auth/openid/callback?state={}&code={}&code_verifier={}", door.base, encode(&state), encode(code), own("verifier")?);
    let reply = exchange(&door.agent, door.kind.name(), Method::GET, &url, &door.headers, &[("Cookie", own("cookies")?)], None, TIMEOUT)?;
    // A sign-in that didn't work is sent on to the server's own sign-in page.
    if !reply.status.is_success() {
        return Err(failed());
    }
    let addresses: Vec<String> = p["addresses"].as_array().into_iter().flatten().filter_map(text).collect();
    with_addresses(signed_in(door, &reply.body)?, &addresses, headers("headers"))
}

fn random() -> Result<String> {
    let mut bytes = [0u8; 32];
    getrandom::fill(&mut bytes).map_err(|_| ServerError::SingleSignOnFailed)?;
    Ok(URL_SAFE_NO_PAD.encode(bytes))
}

pub(super) fn expires_soon(s: &ServerSession) -> bool {
    token_expiry(&s.access_token).is_some_and(|exp| exp - now_secs() < EXPIRY_MARGIN_SECS)
}

/// New access and refresh tokens. The server may leave the refresh token as it was.
pub(super) fn refresh(c: &ServerClient, s: &ServerSession) -> Result<(String, Option<String>)> {
    let expired = || ServerError::SessionExpired { kind: c.kind.name() };
    let old = s.refresh_token.clone().ok_or_else(expired)?;
    let url = format!("{}/auth/refresh", s.server_url);
    let reply = exchange(&c.agent(), c.kind.name(), Method::POST, &url, s.extra(&s.server_url), &[("x-refresh-token", old)], None, TIMEOUT)?;
    match reply.status.as_u16() {
        200..=299 => {}
        401 => return Err(expired()),
        status => return Err(ServerError::Refused { kind: c.kind.name(), status }),
    }
    let body: Value = serde_json::from_str(&reply.body).map_err(|_| bad())?;
    Ok((text(&body["user"]["accessToken"]).ok_or_else(bad)?, text(&body["user"]["refreshToken"])))
}

pub(super) fn sign_out(c: &ServerClient) -> Result<()> {
    let s = c.session.lock().unwrap().clone();
    let mut own = own_headers(&s);
    own.extend(s.refresh_token.clone().map(|r| ("x-refresh-token", r)));
    exchange(&c.agent(), c.kind.name(), Method::POST, &format!("{}/logout", s.server_url), s.extra(&s.server_url), &own, None, TIMEOUT).map(|_| ())
}

pub(super) fn libraries(c: &ServerClient) -> Result<Vec<ServerLibrary>> {
    let v = c.get("/api/libraries")?;
    Ok(v["libraries"]
        .as_array()
        .ok_or_else(bad)?
        .iter()
        .filter(|l| l["mediaType"] == "book")
        .filter_map(|l| Some(ServerLibrary { id: text(&l["id"])?, name: text(&l["name"])? }))
        .collect())
}

fn has_more(v: &Value, page: u32, limit: u32) -> bool {
    (page as u64 + 1) * (limit as u64) < v["total"].as_u64().unwrap_or(0)
}

fn listed(c: &ServerClient, library: &str, query: &str, page: u32, limit: u32) -> Result<ServerPage> {
    let v = c.get(&format!("/api/libraries/{}/items?minified=1&{query}&limit={limit}&page={page}", encode(library)))?;
    let results = v["results"].as_array().ok_or_else(bad)?;
    Ok(ServerPage { items: books_in(results.iter()), has_more: has_more(&v, page, limit) })
}

pub(super) fn items(c: &ServerClient, library: &str, page: u32, limit: u32) -> Result<ServerPage> {
    listed(c, library, "sort=media.metadata.title", page, limit)
}

pub(super) fn unread(c: &ServerClient, library: &str, page: u32, limit: u32) -> Result<ServerPage> {
    let filter = encode(&STANDARD.encode("not-started"));
    listed(c, library, &format!("sort=media.metadata.title&filter=progress.{filter}"), page, limit)
}

pub(super) fn finished(c: &ServerClient) -> Result<Vec<String>> {
    let v = c.get("/api/me")?;
    let all = v["mediaProgress"].as_array().into_iter().flatten();
    Ok(all.filter(|p| p["isFinished"] == true).filter_map(|p| text(&p["libraryItemId"])).collect())
}

pub(super) fn groups(c: &ServerClient, library: &str, by: ServerGrouping, page: u32, limit: u32) -> Result<ServerGroupPage> {
    let list = match by {
        ServerGrouping::Author => "authors",
        ServerGrouping::Series => "series",
    };
    let v = c.get(&format!("/api/libraries/{}/{list}?minified=1&sort=name&limit={limit}&page={page}", encode(library)))?;
    // Older servers send all the authors at once, under another name.
    let found = v["results"].as_array().or_else(|| v[list].as_array()).ok_or_else(bad)?;
    let groups = found
        .iter()
        .filter_map(|g| {
            let books = match g["books"].as_array() {
                Some(books) => books_in(books.iter()).len() as u32,
                None => g["numBooks"].as_u64()? as u32,
            };
            // The server also lists authors whose books are gone.
            (books > 0).then_some(())?;
            Some(ServerGroup { id: text(&g["id"])?, name: text(&g["name"])?, books: Some(books) })
        })
        .collect();
    Ok(ServerGroupPage { groups, has_more: has_more(&v, page, limit) })
}

pub(super) fn group_items(c: &ServerClient, library: &str, by: ServerGrouping, group: &str, page: u32, limit: u32) -> Result<ServerPage> {
    let id = encode(&STANDARD.encode(group));
    let query = match by {
        ServerGrouping::Author => format!("sort=media.metadata.title&filter=authors.{id}"),
        ServerGrouping::Series => format!("sort=sequence&filter=series.{id}"),
    };
    listed(c, library, &query, page, limit)
}

pub(super) fn search(c: &ServerClient, library: &str, query: &str) -> Result<Vec<ServerItem>> {
    let v = c.get(&format!("/api/libraries/{}/search?limit=50&q={}", encode(library), encode(query)))?;
    let mut found = books_in(v["book"].as_array().ok_or_else(bad)?.iter().map(|m| &m["libraryItem"]));
    // The server lists authors apart from books.
    for id in v["authors"].as_array().into_iter().flatten().filter_map(|a| text(&a["id"])).take(MAX_AUTHORS_SEARCHED) {
        let filter = encode(&STANDARD.encode(id));
        let v = c.get(&format!(
            "/api/libraries/{}/items?minified=1&sort=media.metadata.title&limit=100&filter=authors.{filter}",
            encode(library)
        ))?;
        for b in books_in(v["results"].as_array().ok_or_else(bad)?.iter()) {
            if !found.iter().any(|f| f.id == b.id) {
                found.push(b);
            }
        }
    }
    Ok(found)
}

pub(super) fn in_progress(c: &ServerClient) -> Result<Vec<ServerItem>> {
    let v = c.get("/api/me/items-in-progress?limit=25")?;
    Ok(books_in(v["libraryItems"].as_array().ok_or_else(bad)?.iter()))
}

fn expanded(c: &ServerClient, item: &str) -> Result<Value> {
    c.get(&format!("/api/items/{}?expanded=1", encode(item)))
}

pub(super) fn shelves(c: &ServerClient, library: &str) -> Result<Vec<ServerShelf>> {
    let v = c.get(&format!("/api/libraries/{}/personalized?limit=15", encode(library)))?;
    Ok(v.as_array()
        .ok_or_else(bad)?
        .iter()
        // The rest are authors, whole series, and ebooks.
        .filter(|s| s["type"] == "book" && !matches!(s["id"].as_str(), Some("continue-listening" | "continue-reading" | "read-again")))
        .filter_map(|s| Some(ServerShelf { name: text(&s["label"])?, items: books_in(s["entities"].as_array()?.iter()) }))
        .filter(|s| !s.items.is_empty())
        .collect())
}

pub(super) fn series_of(c: &ServerClient, item: &str) -> Result<Vec<ServerSeries>> {
    let v = expanded(c, item)?;
    let Some(library_id) = text(&v["libraryId"]) else { return Ok(Vec::new()) };
    let all = v["media"]["metadata"]["series"].as_array().into_iter().flatten();
    Ok(all
        .filter_map(|s| {
            let group = ServerGroup { id: text(&s["id"])?, name: text(&s["name"])?, books: None };
            Some(ServerSeries { library_id: library_id.clone(), group, number: text(&s["sequence"]) })
        })
        .collect())
}

pub(super) fn genres(c: &ServerClient, item: &str) -> Result<Vec<String>> {
    let v = expanded(c, item)?;
    // Tags are often a genre too, and other ones are left out later.
    Ok([&v["media"]["metadata"]["genres"], &v["media"]["tags"]].iter().filter_map(|l| l.as_array()).flatten().filter_map(text).collect())
}

pub(super) fn file_url(c: &ServerClient, item: &str, ino: &str) -> String {
    format!("{}/api/items/{}/file/{}", c.server_url(), encode(item), encode(ino))
}

pub(super) fn pdfs(c: &ServerClient, item: &str) -> Result<Vec<NamedFile>> {
    let v = expanded(c, item)?;
    let files = v["libraryFiles"].as_array().into_iter().flatten();
    Ok(files
        .filter_map(|f| Some((text(&f["ino"])?, text(&f["metadata"]["filename"])?)))
        .filter(|(_, name)| name.to_lowercase().ends_with(".pdf"))
        .map(|(ino, name)| NamedFile { uri: format!("server:{ino}"), name })
        .collect())
}

pub(super) fn tracks(c: &ServerClient, item: &str) -> Result<Vec<ServerTrack>> {
    let v = expanded(c, item)?;
    let mut start = 0.0;
    let mut tracks = Vec::new();
    for t in v["media"]["tracks"].as_array().ok_or_else(bad)? {
        let ino = text(&t["ino"]).ok_or_else(bad)?;
        let duration_secs = t["duration"].as_f64().unwrap_or(0.0);
        tracks.push(ServerTrack {
            url: file_url(c, item, &ino),
            start_secs: t["startOffset"].as_f64().unwrap_or(start),
            duration_secs,
        });
        start += duration_secs;
    }
    Ok(tracks)
}

pub(super) fn chapters(c: &ServerClient, item: &str) -> Result<Vec<Chapter>> {
    let v = expanded(c, item)?;
    let named = |list: &Value, start: &str| -> Vec<(String, f64)> {
        let list = list.as_array().map(Vec::as_slice).unwrap_or_default();
        list.iter().filter_map(|x| Some((text(&x["title"]).unwrap_or_default(), x[start].as_f64()?))).collect()
    };
    let media = &v["media"];
    let mut starts = named(&media["chapters"], "start");
    let files = media["tracks"].as_array().map_or(0, Vec::len);
    if starts.is_empty() && files > 1 {
        starts = named(&media["tracks"], "startOffset");
    }
    Ok(chapters_from_starts(starts, media["duration"].as_f64().unwrap_or(0.0)))
}

pub(super) fn progress(c: &ServerClient, item: &str) -> Result<Option<RemoteProgress>> {
    match c.get_within(&format!("/api/me/progress/{}", encode(item)), PROGRESS_TIMEOUT) {
        Ok(v) => Ok(Some(RemoteProgress {
            position_secs: v["currentTime"].as_f64().unwrap_or(0.0),
            finished: v["isFinished"].as_bool().unwrap_or(false),
            updated_ms: v["lastUpdate"].as_i64().ok_or_else(bad)?,
        })),
        Err(ServerError::NotFound) => Ok(None),
        Err(e) => Err(e),
    }
}

pub(super) fn push(c: &ServerClient, book: &Book, item: &str) -> Result<()> {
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
    c.send(Method::PATCH, &format!("/api/me/progress/{}", encode(item)), Some(&body))
}

/// Books with audio among the server's items (minified or expanded); ebooks and podcasts are left out.
fn books_in<'a>(items: impl Iterator<Item = &'a Value>) -> Vec<ServerItem> {
    items
        .filter(|i| i["mediaType"] == "book")
        .filter_map(|i| {
            let (media, meta) = (&i["media"], &i["media"]["metadata"]);
            let duration_secs = media["duration"].as_f64().filter(|d| *d > 0.0)?;
            let author = text(&meta["authorName"]).or_else(|| {
                let names: Vec<_> = meta["authors"].as_array()?.iter().filter_map(|a| text(&a["name"])).collect();
                (!names.is_empty()).then(|| names.join(", "))
            });
            Some(ServerItem {
                id: text(&i["id"])?,
                title: text(&meta["title"]).unwrap_or_else(|| "Untitled".into()),
                author,
                duration_secs,
                // Only there when listing one series.
                series_number: text(&meta["series"]["sequence"]),
                series: text(&meta["seriesName"]).filter(|s| !s.is_empty()),
            })
        })
        .collect()
}
