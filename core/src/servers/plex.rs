//! Plex. Audiobooks live in its music libraries: an album is a book, and its tracks are the files.
//!
//! Plex keeps a place per track, and only in libraries with "Store track progress" turned on. It
//! ignores places in a track's first minute, and forgets the place once a track is about 90% played.

use super::*;

const PLEX_TV: &str = "https://plex.tv/api/v2";
/// How much later than the play here a place on the server must be to come from another device.
pub(super) const CLOCK_SLACK_SECS: i64 = 45;
/// Short of the point where Plex calls the track played and drops the place.
const LAST_KEPT_PLACE: f64 = 0.89;
/// Past the first minute, whose places Plex ignores.
const SURELY_KEPT_MS: i64 = 65_000;

#[derive(Debug, Clone, PartialEq)]
pub(super) struct Track {
    key: String,
    title: String,
    file: String,
    start_secs: f64,
    duration_secs: f64,
    place_secs: Option<f64>,
    played: bool,
    last_played: i64,
}

fn bad() -> ServerError {
    ServerError::BadResponse { kind: ServerKind::Plex.name() }
}

pub(super) fn headers(device_id: &str, token: Option<&str>) -> Vec<(&'static str, String)> {
    let mut h = vec![
        ("X-Plex-Client-Identifier", device_id.to_owned()),
        ("X-Plex-Product", "Talewind".to_owned()),
        ("X-Plex-Version", APP_VERSION.to_owned()),
        ("X-Plex-Platform", "Android".to_owned()),
    ];
    h.extend(token.map(|t| ("X-Plex-Token", t.to_owned())));
    h
}

/// A code to enter at plex.tv/link.
pub(super) struct Pin {
    agent: Agent,
    id: i64,
    /// The address the person typed, if any.
    address: Option<String>,
    extra: Vec<ServerHeader>,
    device_id: String,
    /// Ids of the servers the person has here already.
    have: Vec<String>,
}

impl Pin {
    pub(super) fn start(address: &str, extra: Vec<ServerHeader>, device_id: String, have: Vec<String>) -> Result<(String, Self)> {
        let address = if address.trim().is_empty() { None } else { Some(normalize_address(address)?) };
        let agent = agent();
        let v = plex_tv(&agent, Method::POST, "/pins", &device_id, None)?;
        let id = v["id"].as_i64().ok_or_else(bad)?;
        Ok((text(&v["code"]).ok_or_else(bad)?, Self { agent, id, address, extra, device_id, have }))
    }

    pub(super) fn poll(&self) -> Result<Option<ServerSession>> {
        let v = match plex_tv(&self.agent, Method::GET, &format!("/pins/{}", self.id), &self.device_id, None) {
            Err(ServerError::NotFound) => return Err(ServerError::CodeExpired),
            other => other?,
        };
        let Some(token) = text(&v["authToken"]) else { return Ok(None) };
        let user = plex_tv(&self.agent, Method::GET, "/user", &self.device_id, Some(&token))?;
        let servers = plex_tv(&self.agent, Method::GET, "/resources?includeHttps=1&includeRelay=1", &self.device_id, Some(&token))?;
        let (server_url, addresses, server_id, access_token) = self.choose(&servers)?;
        Ok(Some(ServerSession {
            kind: ServerKind::Plex,
            server_url,
            addresses,
            server_id: Some(server_id),
            user_id: text(&user["uuid"]).ok_or_else(bad)?,
            username: text(&user["username"]).or_else(|| text(&user["title"])).unwrap_or_default(),
            access_token,
            refresh_token: None,
            headers: self.extra.clone(),
            device_id: self.device_id.clone(),
        }))
    }

    /// The server to use and all its addresses: the one at the typed address, else the first
    /// that answers, new ones first, then own ones.
    fn choose(&self, resources: &Value) -> Result<(String, Vec<String>, String, String)> {
        let mut servers: Vec<_> = resources
            .as_array()
            .ok_or_else(bad)?
            .iter()
            .filter(|r| r["provides"].as_str().is_some_and(|p| p.split(',').any(|p| p == "server")))
            .filter_map(|r| Some((r["owned"] == true, text(&r["clientIdentifier"])?, text(&r["accessToken"])?, addresses(&r["connections"]))))
            .collect();
        servers.sort_by_key(|s| (self.have.contains(&s.1), !s.0));
        for (_, id, token, mut urls) in servers {
            if let Some(typed) = &self.address {
                urls.retain(|u| u != typed);
                if first_reachable(&self.agent, std::slice::from_ref(typed), &id, &self.extra).is_some() {
                    urls.insert(0, typed.clone());
                    return Ok((typed.clone(), urls, id, token));
                }
            } else if let Some(url) = first_reachable(&self.agent, &urls, &id, &self.extra) {
                return Ok((url, urls, id, token));
            }
        }
        match self.address {
            Some(_) => Err(ServerError::WrongServer { kind: ServerKind::Plex.name() }),
            None => Err(ServerError::NoPlexServer),
        }
    }
}

fn plex_tv(agent: &Agent, method: Method, path: &str, device_id: &str, token: Option<&str>) -> Result<Value> {
    let kind = ServerKind::Plex;
    // The person's extra headers are for their own server, never for plex.tv.
    let reply = exchange(agent, kind.name(), method, &format!("{PLEX_TV}{path}"), &[], &headers(device_id, token), None, TIMEOUT)?;
    match reply.status.as_u16() {
        200..=299 => serde_json::from_str(&reply.body).map_err(|_| bad()),
        404 => Err(ServerError::NotFound),
        status => Err(ServerError::Refused { kind: kind.name(), status }),
    }
}

/// A server's addresses, best first: at home, from outside, then through Plex's slow relay.
fn addresses(connections: &Value) -> Vec<String> {
    let list = connections.as_array().map(Vec::as_slice).unwrap_or_default();
    let rank = |c: &Value| if c["relay"] == true { 2 } else if c["local"] == true { 0 } else { 1 };
    let mut found: Vec<(u8, String)> = list.iter().filter_map(|c| Some((rank(c), text(&c["uri"])?.trim_end_matches('/').to_owned()))).collect();
    // Many routers refuse to look up Plex's https names for home addresses. Plain http works there.
    for c in list.iter().filter(|c| rank(c) == 0) {
        if let (Some(host), Some(port)) = (text(&c["address"]).filter(|a| is_home_host(a)), c["port"].as_u64()) {
            found.push((0, format!("http://{host}:{port}")));
        }
    }
    found.sort_by_key(|f| f.0);
    let mut urls: Vec<String> = found.into_iter().map(|f| f.1).collect();
    let mut seen = std::collections::HashSet::new();
    urls.retain(|u| seen.insert(u.clone()));
    urls
}

/// The first of `urls` where the server with this id answers. They're all asked at once.
fn first_reachable(agent: &Agent, urls: &[String], server_id: &str, extra: &[ServerHeader]) -> Option<String> {
    std::thread::scope(|s| {
        let ask = |url: &String| {
            let mut door = Door { kind: ServerKind::Plex, agent: agent.clone(), base: url.clone(), headers: extra.to_vec(), device_id: String::new() };
            s.spawn(move || is_server(&mut door, Some(server_id)))
        };
        let asked: Vec<_> = urls.iter().map(ask).collect();
        asked.into_iter().zip(urls).find_map(|(t, url)| t.join().unwrap_or(false).then(|| url.clone()))
    })
}

/// Whether the server with this id is behind `door`.
pub(super) fn is_server(door: &mut Door, server_id: Option<&str>) -> bool {
    let id = door.fetch("/identity", FIND_TIMEOUT).ok().and_then(|v| text(&v["MediaContainer"]["machineIdentifier"]));
    id.is_some() && id.as_deref() == server_id
}

/// Plex numbers items per server, so a book's id here is `<server id>:<number>`.
pub(super) fn rating_key(item_id: &str) -> &str {
    item_id.rsplit(':').next().unwrap_or(item_id)
}

fn key_on(c: &ServerClient, item_id: &str) -> Result<String> {
    let server = c.session.lock().unwrap().server_id.clone().unwrap_or_default();
    match item_id.split_once(':') {
        Some((s, key)) if s == server => Ok(encode(key)),
        _ => Err(ServerError::NotFound),
    }
}

pub(super) fn libraries(c: &ServerClient) -> Result<Vec<ServerLibrary>> {
    let v = c.get("/library/sections")?;
    let list = v["MediaContainer"]["Directory"].as_array().map(Vec::as_slice).unwrap_or_default();
    let mut found: Vec<_> = list
        .iter()
        .filter(|l| l["type"] == "artist")
        .filter_map(|l| Some(ServerLibrary { id: text(&l["key"])?, name: text(&l["title"])? }))
        .collect();
    // Music libraries look the same to Plex, so open the one that says it's for books.
    found.sort_by_key(|l| !l.name.to_lowercase().contains("book"));
    Ok(found)
}

fn albums(c: &ServerClient, library: &str, query: &str) -> Result<(Vec<ServerItem>, u64)> {
    let v = c.get(&format!("/library/sections/{}/all?type=9&{query}", encode(library)))?;
    let server = c.session.lock().unwrap().server_id.clone().unwrap_or_default();
    let m = &v["MediaContainer"];
    // An empty list is left out of the answer.
    let list = m["Metadata"].as_array().map(Vec::as_slice).unwrap_or_default();
    let items = list
        .iter()
        .filter_map(|a| {
            Some(ServerItem {
                id: format!("{server}:{}", text(&a["ratingKey"])?),
                title: text(&a["title"]).unwrap_or_else(|| "Untitled".into()),
                author: text(&a["parentTitle"]),
                duration_secs: 0.0,
                series_number: None,
                series: None,
            })
        })
        .collect();
    Ok((items, m["totalSize"].as_u64().unwrap_or(0)))
}

fn window(start: u64, size: u32) -> String {
    format!("X-Plex-Container-Start={start}&X-Plex-Container-Size={size}")
}

pub(super) fn items(c: &ServerClient, library: &str, page: u32, limit: u32) -> Result<ServerPage> {
    listed(c, library, "", page, limit)
}

fn listed(c: &ServerClient, library: &str, filter: &str, page: u32, limit: u32) -> Result<ServerPage> {
    let start = page as u64 * limit as u64;
    let (items, total) = albums(c, library, &format!("sort=titleSort&{filter}{}", window(start, limit)))?;
    Ok(ServerPage { items, has_more: start + (limit as u64) < total })
}

/// In a library of audiobooks the artists are the authors.
pub(super) fn authors(c: &ServerClient, library: &str, page: u32, limit: u32) -> Result<ServerGroupPage> {
    let start = page as u64 * limit as u64;
    let v = c.get(&format!("/library/sections/{}/all?type=8&sort=titleSort&{}", encode(library), window(start, limit)))?;
    let m = &v["MediaContainer"];
    let list = m["Metadata"].as_array().map(Vec::as_slice).unwrap_or_default();
    let groups = list.iter().filter_map(|a| Some(ServerGroup { id: text(&a["ratingKey"])?, name: text(&a["title"])?, books: None })).collect();
    Ok(ServerGroupPage { groups, has_more: start + (limit as u64) < m["totalSize"].as_u64().unwrap_or(0) })
}

pub(super) fn author_items(c: &ServerClient, library: &str, author: &str, page: u32, limit: u32) -> Result<ServerPage> {
    listed(c, library, &format!("artist.id={}&", encode(author)), page, limit)
}

/// Books whose title or author matches, titles first.
pub(super) fn search(c: &ServerClient, library: &str, query: &str) -> Result<Vec<ServerItem>> {
    let q = encode(query);
    let (mut found, _) = albums(c, library, &format!("title={q}&{}", window(0, 50)))?;
    for by_author in albums(c, library, &format!("artist.title={q}&{}", window(0, 50)))?.0 {
        if !found.contains(&by_author) {
            found.push(by_author);
        }
    }
    Ok(found)
}

pub(super) fn in_progress(c: &ServerClient) -> Result<Vec<ServerItem>> {
    let mut found = Vec::new();
    for l in libraries(c)?.iter().filter(|l| l.name.to_lowercase().contains("book")) {
        found.extend(albums(c, &l.id, &format!("sort=lastViewedAt:desc&album.lastViewedAt%3E%3E=1&{}", window(0, 10)))?.0);
    }
    Ok(found)
}

fn load(c: &ServerClient, item_id: &str, timeout: Duration) -> Result<Vec<Track>> {
    let v = c.get_within(&format!("/library/metadata/{}/children", key_on(c, item_id)?), timeout)?;
    let mut start_secs = 0.0;
    let mut tracks = Vec::new();
    for t in v["MediaContainer"]["Metadata"].as_array().map(Vec::as_slice).unwrap_or_default() {
        let part = &t["Media"][0]["Part"][0];
        let duration_secs = t["duration"].as_f64().or_else(|| part["duration"].as_f64()).unwrap_or(0.0) / 1000.0;
        tracks.push(Track {
            key: text(&t["ratingKey"]).ok_or_else(bad)?,
            title: text(&t["title"]).unwrap_or_default(),
            file: text(&part["key"]).ok_or_else(bad)?,
            start_secs,
            duration_secs,
            place_secs: t["viewOffset"].as_f64().map(|ms| ms / 1000.0),
            played: t["viewCount"].as_i64().unwrap_or(0) > 0,
            last_played: t["lastViewedAt"].as_i64().unwrap_or(0),
        });
        start_secs += duration_secs;
    }
    c.plex_tracks.lock().unwrap().insert(item_id.to_owned(), tracks.clone());
    Ok(tracks)
}

pub(super) fn genres(c: &ServerClient, item_id: &str) -> Result<Vec<String>> {
    let v = c.get(&format!("/library/metadata/{}", key_on(c, item_id)?))?;
    let album = &v["MediaContainer"]["Metadata"][0];
    Ok([&album["Genre"], &album["Style"]].iter().filter_map(|l| l.as_array()).flatten().filter_map(|g| text(&g["tag"])).collect())
}

pub(super) fn tracks(c: &ServerClient, item_id: &str) -> Result<Vec<ServerTrack>> {
    let found = load(c, item_id, TIMEOUT)?;
    let base = c.server_url();
    Ok(found.into_iter().map(|t| ServerTrack { url: format!("{base}{}", t.file), start_secs: t.start_secs, duration_secs: t.duration_secs }).collect())
}

pub(super) fn chapters(c: &ServerClient, item_id: &str) -> Result<Vec<Chapter>> {
    let tracks = load(c, item_id, TIMEOUT)?;
    let end = tracks.last().map_or(0.0, |t| t.start_secs + t.duration_secs);
    if let [only] = tracks.as_slice() {
        let v = c.get(&format!("/library/metadata/{}?includeChapters=1", encode(&only.key)))?;
        let list = v["MediaContainer"]["Metadata"][0]["Chapter"].as_array().map(Vec::as_slice).unwrap_or_default();
        let starts = list
            .iter()
            .filter_map(|x| Some((text(&x["tag"]).or_else(|| text(&x["title"])).unwrap_or_default(), x["startTimeOffset"].as_f64()? / 1000.0)))
            .collect();
        return Ok(chapters_from_starts(starts, end));
    }
    Ok(chapters_from_starts(tracks.into_iter().map(|t| (t.title, t.start_secs)).collect(), end))
}

pub(super) fn progress(c: &ServerClient, item_id: &str) -> Result<Option<RemoteProgress>> {
    Ok(place_in(&load(c, item_id, PROGRESS_TIMEOUT)?))
}

/// The place in the book: where the track played last was left, or the start of the one after it.
fn place_in(tracks: &[Track]) -> Option<RemoteProgress> {
    let started = tracks.iter().enumerate().filter(|(_, t)| t.place_secs.is_some() || t.played);
    // Of tracks marked played together, the last one counts.
    let (i, t) = started.max_by_key(|(i, t)| (t.last_played, *i))?;
    let end = t.start_secs + t.duration_secs;
    Some(RemoteProgress {
        position_secs: t.place_secs.map_or(end, |p| t.start_secs + p),
        finished: t.place_secs.is_none() && i + 1 == tracks.len(),
        updated_ms: t.last_played * 1000,
    })
}

pub(super) fn push(c: &ServerClient, book: &Book, item_id: &str) -> Result<()> {
    const LIBRARY: &str = "identifier=com.plexapp.plugins.library";
    let album = key_on(c, item_id)?;
    let mark_all = |played: bool| -> Result<()> {
        let verb = if played { "scrobble" } else { "unscrobble" };
        c.send(Method::GET, &format!("/:/{verb}?key={album}&{LIBRARY}"), None)?;
        for t in c.plex_tracks.lock().unwrap().get_mut(item_id).into_iter().flatten() {
            t.played = played;
        }
        Ok(())
    };
    if book.finished {
        return mark_all(true);
    }
    let known = c.plex_tracks.lock().unwrap().get(item_id).cloned();
    let tracks = match known {
        Some(t) => t,
        None => load(c, item_id, TIMEOUT)?,
    };
    // Playing a finished book again: without this the tracks after the place stay marked as played.
    if tracks.iter().all(|t| t.played) {
        mark_all(false)?;
    }
    let Some(i) = tracks.iter().rposition(|t| book.position_secs >= t.start_secs) else { return Err(ServerError::NotFound) };
    // The file before this one was played to its end, which a place alone doesn't say.
    if let Some(before) = i.checked_sub(1).map(|b| &tracks[b]).filter(|b| !b.played || tracks.iter().all(|t| t.played)) {
        c.send(Method::GET, &format!("/:/scrobble?key={}&{LIBRARY}", encode(&before.key)), None)?;
        if let Some(t) = c.plex_tracks.lock().unwrap().get_mut(item_id).and_then(|all| all.get_mut(i - 1)) {
            t.played = true;
        }
    }
    let t = &tracks[i];
    let ms = ((book.position_secs - t.start_secs).min(t.duration_secs * LAST_KEPT_PLACE) * 1000.0) as i64;
    c.send(Method::GET, &format!("/:/progress?key={}&{LIBRARY}&time={}&state=stopped", encode(&t.key), ms.max(1)), None)?;
    // Plex says yes even when the library is set not to keep places, so look once.
    let telling = ms >= SURELY_KEPT_MS && !c.plex_keeps_places.load(Ordering::Relaxed);
    if telling {
        if load(c, item_id, TIMEOUT)?.get(i).is_some_and(|t| t.place_secs.is_none()) {
            return Err(ServerError::PlaceNotKept);
        }
        c.plex_keeps_places.store(true, Ordering::Relaxed);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn track(start: f64, place: Option<f64>, played: bool, at: i64) -> Track {
        Track { key: "1".into(), title: "".into(), file: "/f".into(), start_secs: start, duration_secs: 100.0, place_secs: place, played, last_played: at }
    }

    #[test]
    fn finds_the_place_in_the_book() {
        assert_eq!(place_in(&[track(0.0, None, false, 0), track(100.0, None, false, 0)]), None);
        let left = place_in(&[track(0.0, Some(70.0), false, 5), track(100.0, Some(80.0), false, 9)]).unwrap();
        assert_eq!((left.position_secs, left.finished, left.updated_ms), (180.0, false, 9000));
        let between = place_in(&[track(0.0, None, true, 9), track(100.0, None, false, 0)]).unwrap();
        assert_eq!((between.position_secs, between.finished), (100.0, false));
        assert!(place_in(&[track(0.0, None, true, 9), track(100.0, None, true, 9)]).unwrap().finished);
        // Started again from the front.
        assert_eq!(place_in(&[track(0.0, Some(70.0), true, 20), track(100.0, None, true, 9)]).unwrap().position_secs, 70.0);
    }

    #[test]
    fn prefers_home_then_outside_then_relay() {
        let c = json!([
            { "uri": "https://relay.plex.direct:8443", "relay": true, "local": false, "address": "5.5.5.5", "port": 8443 },
            { "uri": "https://1-2-3-4.x.plex.direct:32400", "relay": false, "local": false, "address": "1.2.3.4", "port": 32400 },
            { "uri": "https://192-168-1-9.x.plex.direct:32400", "relay": false, "local": true, "address": "192.168.1.9", "port": 32400 },
        ]);
        assert_eq!(
            addresses(&c),
            ["https://192-168-1-9.x.plex.direct:32400", "http://192.168.1.9:32400", "https://1-2-3-4.x.plex.direct:32400", "https://relay.plex.direct:8443"]
        );
    }
}
