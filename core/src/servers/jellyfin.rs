//! Jellyfin 10.9 and later. As in BookPlayer, every audio file is a book of its own: that's how
//! Jellyfin lists the files of a book in several parts.

use super::*;
use serde_json::json;
use time::{format_description::well_known::Rfc3339, OffsetDateTime};

/// Jellyfin counts time in ticks of 100 ns.
const TICKS: f64 = 10_000_000.0;
const MAX_FOLDERS_SEARCHED: usize = 5;
const FIELDS: &str = "enableImages=false&recursive=true&includeItemTypes=AudioBook";

fn bad() -> ServerError {
    ServerError::BadResponse { kind: ServerKind::Jellyfin.name() }
}

pub(super) fn authorization(device_id: &str, token: Option<&str>) -> String {
    let token = token.map(|t| format!(", Token=\"{t}\"")).unwrap_or_default();
    format!("MediaBrowser Client=\"Talewind\", Device=\"Android\", DeviceId=\"{device_id}\", Version=\"{APP_VERSION}\"{token}")
}

fn probe(door: &mut Door) -> Result<()> {
    let info = door.probe("/System/Info/Public")?;
    if text(&info["Id"]).is_none() || text(&info["Version"]).is_none() {
        return Err(ServerError::WrongServer { kind: door.kind.name() });
    }
    Ok(())
}

pub(super) fn sign_in(mut door: Door, username: &str, password: &str) -> Result<ServerSession> {
    probe(&mut door)?;
    finish(door, "/Users/AuthenticateByName", json!({ "Username": username, "Pw": password }))
}

fn finish(door: Door, path: &str, body: Value) -> Result<ServerSession> {
    let reply = door.post(path, &[("Authorization", authorization(&door.device_id, None))], body)?;
    match reply.status.as_u16() {
        200..=299 => {}
        401 => return Err(ServerError::BadCredentials),
        status => return Err(ServerError::Refused { kind: door.kind.name(), status }),
    }
    let v: Value = serde_json::from_str(&reply.body).map_err(|_| bad())?;
    Ok(door.session(
        text(&v["User"]["Id"]).ok_or_else(bad)?,
        text(&v["User"]["Name"]).unwrap_or_default(),
        text(&v["AccessToken"]).ok_or_else(bad)?,
    ))
}

pub(super) struct QuickConnect {
    door: Door,
    secret: String,
}

impl QuickConnect {
    pub(super) fn start(mut door: Door) -> Result<(String, Self)> {
        probe(&mut door)?;
        let reply = door.post("/QuickConnect/Initiate", &[("Authorization", authorization(&door.device_id, None))], json!({}))?;
        if !reply.status.is_success() {
            return Err(ServerError::CodeSignInDisabled);
        }
        let v: Value = serde_json::from_str(&reply.body).map_err(|_| bad())?;
        let secret = text(&v["Secret"]).ok_or_else(bad)?;
        Ok((text(&v["Code"]).ok_or_else(bad)?, Self { door, secret }))
    }

    pub(super) fn poll(&self) -> Result<Option<ServerSession>> {
        let d = &self.door;
        let url = format!("{}/QuickConnect/Connect?secret={}", d.base, encode(&self.secret));
        let reply = exchange(&d.agent, d.kind, Method::GET, &url, &d.headers, &[], None, TIMEOUT)?;
        if reply.status.as_u16() == 404 {
            return Err(ServerError::CodeExpired);
        }
        let v: Value = serde_json::from_str(&reply.body).map_err(|_| bad())?;
        if v["Authenticated"] != true {
            return Ok(None);
        }
        let door = Door { kind: d.kind, agent: d.agent.clone(), base: d.base.clone(), headers: d.headers.clone(), device_id: d.device_id.clone() };
        finish(door, "/Users/AuthenticateWithQuickConnect", json!({ "Secret": self.secret })).map(Some)
    }
}

fn user(c: &ServerClient) -> String {
    encode(&c.session.lock().unwrap().user_id)
}

pub(super) fn libraries(c: &ServerClient) -> Result<Vec<ServerLibrary>> {
    let v = c.get(&format!("/UserViews?userId={}", user(c)))?;
    Ok(v["Items"]
        .as_array()
        .ok_or_else(bad)?
        .iter()
        // A library of mixed content has no type.
        .filter(|l| l["CollectionType"].is_null() || l["CollectionType"] == "books")
        .filter_map(|l| Some(ServerLibrary { id: text(&l["Id"])?, name: text(&l["Name"])? }))
        .collect())
}

pub(super) fn items(c: &ServerClient, library: &str, page: u32, limit: u32) -> Result<ServerPage> {
    listed(c, library, "", page, limit)
}

fn listed(c: &ServerClient, library: &str, filter: &str, page: u32, limit: u32) -> Result<ServerPage> {
    let start = page as u64 * limit as u64;
    let v = c.get(&format!(
        "/Items?userId={}&parentId={}&{FIELDS}&sortBy=Album,SortName&startIndex={start}&limit={limit}{filter}",
        user(c),
        encode(library)
    ))?;
    Ok(ServerPage { items: books_in(&v)?, has_more: start + (limit as u64) < v["TotalRecordCount"].as_u64().unwrap_or(0) })
}

pub(super) fn authors(c: &ServerClient, library: &str, page: u32, limit: u32) -> Result<ServerGroupPage> {
    let start = page as u64 * limit as u64;
    let v = c.get(&format!(
        "/Artists/AlbumArtists?userId={}&parentId={}&enableImages=false&includeItemTypes=AudioBook&sortBy=SortName&startIndex={start}&limit={limit}",
        user(c),
        encode(library)
    ))?;
    let list = v["Items"].as_array().ok_or_else(bad)?;
    let groups = list.iter().filter_map(|a| Some(ServerGroup { id: text(&a["Id"])?, name: text(&a["Name"])?, books: None })).collect();
    Ok(ServerGroupPage { groups, has_more: start + (limit as u64) < v["TotalRecordCount"].as_u64().unwrap_or(0) })
}

pub(super) fn author_items(c: &ServerClient, library: &str, author: &str, page: u32, limit: u32) -> Result<ServerPage> {
    listed(c, library, &format!("&albumArtistIds={}", encode(author)), page, limit)
}

/// Jellyfin only looks at the names of files, often just "Part 1", so this also looks at the names of
/// the folders they're in, which are usually the author and the book.
pub(super) fn search(c: &ServerClient, library: &str, query: &str) -> Result<Vec<ServerItem>> {
    let user = user(c);
    let v = c.get(&format!(
        "/Items?userId={user}&parentId={}&enableImages=false&recursive=true&includeItemTypes=AudioBook,Folder&limit=50&searchTerm={}",
        encode(library),
        encode(query)
    ))?;
    let (folders, files): (Vec<_>, Vec<_>) = v["Items"].as_array().ok_or_else(bad)?.iter().cloned().partition(|i| i["Type"] == "Folder");
    let mut found = books_in(&json!({ "Items": files }))?;
    for id in folders.iter().filter_map(|f| text(&f["Id"])).take(MAX_FOLDERS_SEARCHED) {
        for b in books_in(&c.get(&format!("/Items?userId={user}&parentId={}&{FIELDS}&sortBy=Album,SortName&limit=50", encode(&id)))?)? {
            if !found.contains(&b) {
                found.push(b);
            }
        }
    }
    Ok(found)
}

pub(super) fn in_progress(c: &ServerClient) -> Result<Vec<ServerItem>> {
    books_in(&c.get(&format!("/Items?userId={}&{FIELDS}&filters=IsResumable&sortBy=DatePlayed&sortOrder=Descending&limit=25", user(c)))?)
}

fn item(c: &ServerClient, id: &str) -> Result<Value> {
    c.get(&format!("/Items/{}?userId={}", encode(id), user(c)))
}

fn duration(v: &Value) -> f64 {
    v["RunTimeTicks"].as_f64().or_else(|| v["MediaSources"][0]["RunTimeTicks"].as_f64()).unwrap_or(0.0) / TICKS
}

pub(super) fn genres(c: &ServerClient, id: &str) -> Result<Vec<String>> {
    Ok(item(c, id)?["Genres"].as_array().into_iter().flatten().filter_map(text).collect())
}

pub(super) fn tracks(c: &ServerClient, id: &str) -> Result<Vec<ServerTrack>> {
    let v = item(c, id)?;
    // `static` asks for the file as it is, which only needs permission to play, not to download.
    let url = format!("{}/Audio/{}/stream?static=true", c.server_url(), encode(id));
    Ok(vec![ServerTrack { url, start_secs: 0.0, duration_secs: duration(&v) }])
}

pub(super) fn chapters(c: &ServerClient, id: &str) -> Result<Vec<Chapter>> {
    let v = item(c, id)?;
    let list = v["Chapters"].as_array().map(Vec::as_slice).unwrap_or_default();
    let starts = list
        .iter()
        .filter_map(|x| Some((text(&x["Name"]).unwrap_or_default(), x["StartPositionTicks"].as_f64()? / TICKS)))
        .collect();
    Ok(chapters_from_starts(starts, duration(&v)))
}

pub(super) fn progress(c: &ServerClient, id: &str) -> Result<Option<RemoteProgress>> {
    let v = c.get_within(&format!("/UserItems/{}/UserData?userId={}", encode(id), user(c)), PROGRESS_TIMEOUT)?;
    let position_secs = v["PlaybackPositionTicks"].as_f64().unwrap_or(0.0) / TICKS;
    let finished = v["Played"].as_bool().unwrap_or(false);
    let updated = v["LastPlayedDate"].as_str().and_then(|d| OffsetDateTime::parse(d, &Rfc3339).ok());
    // Every item has this record, played or not.
    if updated.is_none() && position_secs == 0.0 && !finished {
        return Ok(None);
    }
    Ok(Some(RemoteProgress { position_secs, finished, updated_ms: updated.map_or(0, |t| (t.unix_timestamp_nanos() / 1_000_000) as i64) }))
}

pub(super) fn push(c: &ServerClient, book: &Book, id: &str) -> Result<()> {
    let played = OffsetDateTime::from_unix_timestamp(book.last_played_at.unwrap_or_else(now_secs)).ok().and_then(|t| t.format(&Rfc3339).ok());
    // A finished item has no place to resume, as when Jellyfin finishes it itself.
    let position = if book.finished { 0.0 } else { book.position_secs };
    let body = json!({ "PlaybackPositionTicks": (position * TICKS) as i64, "Played": book.finished, "LastPlayedDate": played });
    c.send(Method::POST, &format!("/UserItems/{}/UserData?userId={}", encode(id), user(c)), Some(&body))
}

fn books_in(v: &Value) -> Result<Vec<ServerItem>> {
    let list = v["Items"].as_array().ok_or_else(bad)?;
    Ok(list
        .iter()
        .filter_map(|i| {
            let name = text(&i["Name"]).unwrap_or_else(|| "Untitled".into());
            // Parts of a book are often just "Part 1", so say of which book.
            let title = match text(&i["Album"]) {
                Some(album) if !name.to_lowercase().contains(&album.to_lowercase()) => format!("{album}: {name}"),
                _ => name,
            };
            Some(ServerItem {
                id: text(&i["Id"])?,
                title,
                author: text(&i["AlbumArtist"]).or_else(|| text(&i["Artists"][0])),
                duration_secs: duration(i),
                series_number: None,
            })
        })
        .collect())
}
