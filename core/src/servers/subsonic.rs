//! Music servers that speak the Subsonic protocol, such as Navidrome, Gonic and Airsonic.
//!
//! Every request carries the username and a hash of the password with a random word, so the password
//! itself is neither sent nor kept. Servers answer with status 200 even when something is wrong; what
//! went wrong is in the answer. Calls block, so run them off the UI thread.

use super::*;
use md5::{Digest, Md5};

const NAME: &str = "music";
/// The first version that takes a hash instead of the password.
const API_VERSION: &str = "1.13.0";

/// A signed-in music account. Holds secrets: keep it in encrypted storage. (No `Debug`, so it can't be logged.)
#[derive(Clone, PartialEq, uniffi::Record)]
pub struct MusicSession {
    pub server_url: String,
    pub username: String,
    /// The hash of the password and `salt`. It works until the password changes.
    pub token: String,
    pub salt: String,
    pub headers: Vec<ServerHeader>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct MusicArtist {
    pub id: String,
    pub name: String,
    /// Unknown when the server doesn't say.
    pub albums: Option<u32>,
    /// For `MusicClient::cover_url`.
    pub cover: Option<String>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct MusicAlbum {
    pub id: String,
    pub name: String,
    pub artist: Option<String>,
    pub artist_id: Option<String>,
    pub year: Option<u32>,
    pub songs: u32,
    pub duration_secs: f64,
    pub cover: Option<String>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct MusicSong {
    pub id: String,
    pub title: String,
    pub artist: Option<String>,
    pub album: Option<String>,
    pub album_id: Option<String>,
    /// 1 when the server doesn't say.
    pub disc: u32,
    pub track: Option<u32>,
    pub duration_secs: f64,
    pub cover: Option<String>,
    /// Such as "audio/flac".
    pub mime_type: Option<String>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct MusicAlbumPage {
    pub albums: Vec<MusicAlbum>,
    pub has_more: bool,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct MusicFound {
    pub artists: Vec<MusicArtist>,
    pub albums: Vec<MusicAlbum>,
    pub songs: Vec<MusicSong>,
}

#[derive(Debug, Clone, Copy, PartialEq, uniffi::Enum)]
pub enum MusicOrder {
    Name,
    /// The ones added last come first.
    Newest,
}

/// Signs in to a music server. `address` may leave out `http://` or `https://`.
#[uniffi::export]
pub fn music_sign_in(address: String, username: String, password: String, headers: Vec<ServerHeader>) -> Result<MusicSession> {
    let mut salt = [0; 12];
    getrandom::fill(&mut salt).map_err(|_| ServerError::TokenSignInRefused)?;
    let salt = hex(&salt);
    let base = normalize_address(&address)?;
    let mut session = MusicSession {
        // Navidrome's web app is at /app.
        server_url: base.strip_suffix("/app").unwrap_or(&base).to_owned(),
        username: username.trim().to_owned(),
        token: hex(&Md5::digest(format!("{password}{salt}"))),
        salt,
        headers: clean_headers(headers)?,
    };
    let agent = agent();
    // As with the book servers, http:// that's sent on to https:// is replaced for good.
    for _ in 0..3 {
        let reply = ask(&agent, &session, "ping", "")?;
        let url = address_of(&session, "ping", "");
        if let Some(next) = reply.location.as_deref().and_then(|l| same_host_base(&url, l, "/rest/ping.view")) {
            session.server_url = next;
            continue;
        }
        return match answer(&reply) {
            Ok(_) => Ok(session),
            Err(ServerError::SessionExpired { .. }) => Err(ServerError::BadCredentials),
            Err(ServerError::BadResponse { .. } | ServerError::Refused { status: 300.., .. }) => Err(ServerError::WrongServer { kind: NAME }),
            Err(e) => Err(e),
        };
    }
    Err(ServerError::WrongServer { kind: NAME })
}

/// A signed-in music server.
#[derive(uniffi::Object)]
pub struct MusicClient {
    agent: Agent,
    session: MusicSession,
}

#[uniffi::export]
impl MusicClient {
    #[uniffi::constructor]
    pub fn new(session: MusicSession) -> Self {
        Self { agent: agent(), session }
    }

    /// Everyone with an album, in the server's order.
    pub fn artists(&self) -> Result<Vec<MusicArtist>> {
        let v = self.get("getArtists", "")?;
        Ok(list(&v["artists"]["index"]).flat_map(|i| list(&i["artist"])).filter_map(artist).collect())
    }

    /// An artist's albums, the oldest first.
    pub fn artist_albums(&self, artist_id: String) -> Result<Vec<MusicAlbum>> {
        let v = self.get("getArtist", &format!("&id={}", encode(&artist_id)))?;
        let mut albums: Vec<_> = list(&v["artist"]["album"]).filter_map(album).collect();
        albums.sort_by_key(|a| a.year.unwrap_or(u32::MAX));
        Ok(albums)
    }

    /// All albums, a page at a time. `page` starts at 0, and servers give at most 500 at once.
    pub fn albums(&self, order: MusicOrder, page: u32, limit: u32) -> Result<MusicAlbumPage> {
        let order = match order {
            MusicOrder::Name => "alphabeticalByName",
            MusicOrder::Newest => "newest",
        };
        let limit = limit.clamp(1, 500);
        let v = self.get("getAlbumList2", &format!("&type={order}&size={limit}&offset={}", page as u64 * limit as u64))?;
        let all = &v["albumList2"]["album"];
        // The server doesn't say how many there are, so a full page may be the last.
        Ok(MusicAlbumPage { has_more: list(all).count() >= limit as usize, albums: list(all).filter_map(album).collect() })
    }

    /// The songs of an album, in play order.
    pub fn songs(&self, album_id: String) -> Result<Vec<MusicSong>> {
        let v = self.get("getAlbum", &format!("&id={}", encode(&album_id)))?;
        let mut songs: Vec<_> = list(&v["album"]["song"]).filter_map(song).collect();
        // Without all the numbers, the server's order is the best there is.
        if songs.iter().all(|s| s.track.is_some()) {
            songs.sort_by_key(|s| (s.disc, s.track));
        }
        Ok(songs)
    }

    pub fn search(&self, query: String) -> Result<MusicFound> {
        let v = self.get("search3", &format!("&artistCount=20&albumCount=20&songCount=50&query={}", encode(&query)))?;
        let found = &v["searchResult3"];
        Ok(MusicFound {
            artists: list(&found["artist"]).filter_map(artist).collect(),
            albums: list(&found["album"]).filter_map(album).collect(),
            songs: list(&found["song"]).filter_map(song).collect(),
        })
    }

    /// Where a song plays from, as the file it is. Holds the sign-in, so don't store or log it.
    pub fn stream_url(&self, song_id: String) -> String {
        address_of(&self.session, "stream", &format!("&format=raw&id={}", encode(&song_id)))
    }

    /// Holds the sign-in, like `stream_url`: keep pictures by their `cover`, not by this.
    pub fn cover_url(&self, cover: String) -> String {
        address_of(&self.session, "getCoverArt", &format!("&size=400&id={}", encode(&cover)))
    }

    /// The extra headers a song or cover needs, or none when `url` isn't on this server.
    pub fn request_headers(&self, url: String) -> HashMap<String, String> {
        if !url.strip_prefix(&self.session.server_url).is_some_and(|rest| rest.starts_with('/')) {
            return HashMap::new();
        }
        self.session.headers.iter().map(|h| (h.name.clone(), h.value.clone())).collect()
    }
}

impl MusicClient {
    fn get(&self, call: &str, query: &str) -> Result<Value> {
        answer(&ask(&self.agent, &self.session, call, query)?)
    }
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn address_of(s: &MusicSession, call: &str, query: &str) -> String {
    // Old servers only know the names that end in .view.
    let (user, token, salt) = (encode(&s.username), &s.token, &s.salt);
    format!("{}/rest/{call}.view?u={user}&t={token}&s={salt}&v={API_VERSION}&c=Talewind&f=json{query}", s.server_url)
}

fn ask(agent: &Agent, s: &MusicSession, call: &str, query: &str) -> Result<Reply> {
    exchange(agent, NAME, Method::GET, &address_of(s, call, query), &s.headers, &[], None, TIMEOUT)
}

/// What the server says, or what it says is wrong.
fn answer(reply: &Reply) -> Result<Value> {
    if !reply.status.is_success() {
        return Err(ServerError::Refused { kind: NAME, status: reply.status.as_u16() });
    }
    let mut all: Value = serde_json::from_str(&reply.body).map_err(|_| ServerError::BadResponse { kind: NAME })?;
    let v = all["subsonic-response"].take();
    match (v["status"].as_str(), v["error"]["code"].as_u64().unwrap_or(0)) {
        (Some("ok"), _) => Ok(v),
        (Some("failed"), 40 | 44) => Err(ServerError::SessionExpired { kind: NAME }),
        (Some("failed"), 20 | 30 | 41..=43) => Err(ServerError::TokenSignInRefused),
        (Some("failed"), 70) => Err(ServerError::MusicNotFound),
        (Some("failed"), code) => Err(ServerError::Refused { kind: NAME, status: code as u16 }),
        _ => Err(ServerError::BadResponse { kind: NAME }),
    }
}

/// Some servers leave out an empty list, and the brackets around a single entry.
fn list(v: &Value) -> impl Iterator<Item = &Value> {
    match v {
        Value::Array(all) => all.as_slice(),
        Value::Null => &[],
        one => std::slice::from_ref(one),
    }
    .iter()
}

/// Ids are numbers on some servers.
fn id(v: &Value) -> Option<String> {
    text(v).or_else(|| v.as_u64().map(|n| n.to_string()))
}

/// A number that's there and not 0.
fn number(v: &Value) -> Option<u32> {
    v.as_u64().and_then(|n| u32::try_from(n).ok()).filter(|n| *n > 0)
}

fn artist(v: &Value) -> Option<MusicArtist> {
    Some(MusicArtist { id: id(&v["id"])?, name: text(&v["name"])?, albums: number(&v["albumCount"]), cover: id(&v["coverArt"]) })
}

fn album(v: &Value) -> Option<MusicAlbum> {
    Some(MusicAlbum {
        id: id(&v["id"])?,
        name: text(&v["name"]).unwrap_or_else(|| "Untitled".into()),
        artist: text(&v["artist"]),
        artist_id: id(&v["artistId"]),
        year: number(&v["year"]),
        songs: number(&v["songCount"]).unwrap_or(0),
        duration_secs: v["duration"].as_f64().unwrap_or(0.0),
        cover: id(&v["coverArt"]),
    })
}

fn song(v: &Value) -> Option<MusicSong> {
    Some(MusicSong {
        id: id(&v["id"])?,
        title: text(&v["title"]).unwrap_or_else(|| "Untitled".into()),
        artist: text(&v["artist"]),
        album: text(&v["album"]),
        album_id: id(&v["albumId"]),
        disc: number(&v["discNumber"]).unwrap_or(1),
        track: number(&v["track"]),
        duration_secs: v["duration"].as_f64().unwrap_or(0.0),
        cover: id(&v["coverArt"]),
        mime_type: text(&v["contentType"]),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    use std::io::{BufRead, BufReader, Write};
    use std::net::TcpListener;

    /// Answers one request per entry, in order, and hands back the addresses that were asked for.
    fn serve(answers: Vec<(&'static str, Value)>) -> (String, std::thread::JoinHandle<Vec<String>>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let asked = std::thread::spawn(move || {
            let mut asked = Vec::new();
            for (head, body) in answers {
                let (mut stream, _) = listener.accept().unwrap();
                let mut lines = BufReader::new(stream.try_clone().unwrap()).lines().map(|l| l.unwrap());
                asked.push(lines.next().unwrap().split(' ').nth(1).unwrap().to_owned());
                while !lines.next().unwrap().is_empty() {}
                let body = body.to_string();
                write!(stream, "HTTP/1.1 {head}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}", body.len()).unwrap();
            }
            asked
        });
        (base, asked)
    }

    fn ok(mut with: Value) -> (&'static str, Value) {
        with["status"] = json!("ok");
        ("200 OK", json!({ "subsonic-response": with }))
    }

    fn failed(code: u32) -> (&'static str, Value) {
        ("200 OK", json!({ "subsonic-response": { "status": "failed", "error": { "code": code } } }))
    }

    fn client(server_url: String) -> MusicClient {
        // The example from Subsonic's own documentation.
        let token = hex(&Md5::digest("sesamec19b2d"));
        assert_eq!(token, "26719a1196d2a940705a59634eb18eab");
        MusicClient::new(MusicSession { server_url, username: "a&b".into(), token, salt: "c19b2d".into(), headers: vec![] })
    }

    fn sign_in(address: &str) -> Result<MusicSession> {
        music_sign_in(address.into(), "ann ".into(), "pä ss&1".into(), vec![])
    }

    #[test]
    fn signs_in_without_sending_the_password() {
        let (base, asked) = serve(vec![("302 Found\r\nLocation: /music/rest/ping.view?u=x", Value::Null), ok(json!({}))]);
        let s = sign_in(&format!("{base}/app/")).ok().unwrap();
        assert_eq!((s.server_url, s.username.as_str()), (format!("{base}/music"), "ann"));
        assert_eq!(s.token, hex(&Md5::digest(format!("pä ss&1{}", s.salt))));
        let asked = asked.join().unwrap();
        assert!(asked[0].starts_with("/rest/ping.view?u=ann&t="));
        assert!(asked[1].starts_with("/music/rest/ping.view?") && !asked[1].contains("ss%261"));
    }

    #[test]
    fn says_why_a_sign_in_fails() {
        let why = |answer| sign_in(&serve(vec![answer]).0).err().unwrap();
        assert!(matches!(why(failed(40)), ServerError::BadCredentials));
        assert!(matches!(why(failed(41)), ServerError::TokenSignInRefused));
        assert!(matches!(why(("200 OK", json!({ "hello": 1 }))), ServerError::WrongServer { .. }));
        assert!(matches!(why(("404 Not Found", Value::Null)), ServerError::WrongServer { .. }));
        assert!(matches!(why(("302 Found\r\nLocation: https://example.com/rest/ping.view", Value::Null)), ServerError::WrongServer { .. }));
    }

    #[test]
    fn browses_and_puts_songs_in_order() {
        let (base, asked) = serve(vec![
            ok(json!({ "artists": { "index": [{ "artist": [{ "id": "1", "name": "Ana", "albumCount": 2 }] }, { "artist": { "id": 7, "name": "Bo" } }] } })),
            ok(json!({ "artist": { "album": [{ "id": "n", "name": "New", "year": 2004 }, { "id": "o", "name": "Old", "year": 1999, "songCount": 3, "duration": 61, "coverArt": "al-o" }] } })),
            ok(json!({ "albumList2": { "album": [{ "id": "n", "name": "New" }, { "id": "o", "name": "Old" }] } })),
            ok(json!({ "albumList2": {} })),
            ok(json!({ "album": { "song": [
                { "id": "c", "title": "C", "discNumber": 2, "track": 1 }, { "id": "b", "title": "B", "track": 10 }, { "id": "a", "title": "A", "discNumber": 1, "track": 9 }] } })),
            ok(json!({ "album": { "song": [{ "id": "c", "title": "C", "track": 3 }, { "id": "b", "title": "B" }] } })),
            ok(json!({ "searchResult3": { "song": { "id": "a", "title": "A", "contentType": "audio/flac" } } })),
            failed(70),
            failed(40),
        ]);
        let c = client(base.clone());
        let artists = c.artists().unwrap();
        assert_eq!(artists.iter().map(|a| (a.id.as_str(), a.albums)).collect::<Vec<_>>(), [("1", Some(2)), ("7", None)]);
        let albums = c.artist_albums("a/1".into()).unwrap();
        assert_eq!(albums.iter().map(|a| a.name.as_str()).collect::<Vec<_>>(), ["Old", "New"]);
        assert_eq!((albums[0].songs, albums[0].duration_secs, albums[0].cover.as_deref()), (3, 61.0, Some("al-o")));
        assert!(c.albums(MusicOrder::Name, 1, 2).unwrap().has_more);
        assert_eq!(c.albums(MusicOrder::Newest, 0, 2).unwrap(), MusicAlbumPage { albums: vec![], has_more: false });
        let titles = |s: Vec<MusicSong>| s.into_iter().map(|s| s.title).collect::<String>();
        assert_eq!(titles(c.songs("x".into()).unwrap()), "ABC");
        assert_eq!(titles(c.songs("x".into()).unwrap()), "CB");
        let found = c.search("a+b".into()).unwrap();
        assert_eq!((found.artists.len(), found.songs[0].mime_type.as_deref()), (0, Some("audio/flac")));
        assert!(matches!(c.songs("gone".into()), Err(ServerError::MusicNotFound)));
        assert!(matches!(c.artists(), Err(ServerError::SessionExpired { .. })));
        let asked = asked.join().unwrap();
        assert!(asked[0].starts_with("/rest/getArtists.view?u=a%26b&t=26719a1196d2a940705a59634eb18eab&s=c19b2d&v=1.13.0&"));
        assert!(asked[1].ends_with("&id=a%2F1"));
        assert!(asked[2].ends_with("&type=alphabeticalByName&size=2&offset=2"));
        assert!(asked[6].ends_with("&query=a%2Bb"));
    }

    #[test]
    fn extra_headers_only_go_to_the_server() {
        let mut c = client("https://music.example.com".into());
        c.session.headers = vec![ServerHeader { name: "X-Gate".into(), value: "1".into() }];
        assert_eq!(c.request_headers(c.stream_url("s".into())).len(), 1);
        assert!(c.stream_url("s 1".into()).ends_with("&f=json&format=raw&id=s%201"));
        assert!(c.request_headers("https://music.example.com.evil.net/x".into()).is_empty());
    }

    /// Needs a music server, so it's only run by hand: TALEWIND_MUSIC="address|username|password".
    #[test]
    #[ignore]
    fn works_with_a_real_server() {
        let at = std::env::var("TALEWIND_MUSIC").unwrap();
        let [address, username, password] = at.split('|').collect::<Vec<_>>()[..] else { panic!("address|username|password") };
        assert!(matches!(music_sign_in(address.into(), username.into(), "wrong".into(), vec![]), Err(ServerError::BadCredentials)));
        let c = MusicClient::new(music_sign_in(address.into(), username.into(), password.into(), vec![]).ok().unwrap());
        let first = c.artists().unwrap().remove(0);
        let albums = c.artist_albums(first.id).unwrap();
        println!("{}: {albums:?}", first.name);
        let songs = c.songs(albums[0].id.clone()).unwrap();
        println!("{:?}", songs.iter().map(|s| (s.disc, s.track, &s.title)).collect::<Vec<_>>());
        assert!(c.albums(MusicOrder::Name, 0, 1).unwrap().has_more);
        assert!(!c.albums(MusicOrder::Newest, 9999, 500).unwrap().has_more);
        assert!(c.search(songs[0].title.clone()).unwrap().songs.iter().any(|s| s.id == songs[0].id));
        assert!(matches!(c.songs("nope".into()), Err(ServerError::MusicNotFound)));
        let sound = agent().get(c.stream_url(songs[0].id.clone())).header("Range", "bytes=0-99").call().unwrap();
        assert_eq!((sound.status().as_u16(), sound.headers()["content-type"].to_str().unwrap()), (206, songs[0].mime_type.as_deref().unwrap()));
    }
}
