use super::*;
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
        let route = path.split('?').next().unwrap();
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
        let book = json!({ "id": "b1", "mediaType": "book", "media": { "duration": 100.0, "metadata": { "title": "Dune", "authorName": "Frank Herbert" } } });
        let ebook = json!({ "id": "e1", "mediaType": "book", "media": { "duration": 0, "metadata": { "title": "Ebook" } } });
        match (method, route) {
            ("GET", "/api/libraries") => (200, json!({ "libraries": [
                { "id": "l1", "name": "Books", "mediaType": "book" }, { "id": "l2", "name": "Pods", "mediaType": "podcast" }] })),
            ("GET", "/api/libraries/l1/items") => (200, json!({ "results": [book, ebook], "total": 3 })),
            ("GET", "/api/libraries/l1/search") => {
                assert!(path.contains("q=a%2Bb%20%26c"), "{path}");
                (200, json!({ "book": [{ "libraryItem": { "id": "b2", "mediaType": "book",
                    "media": { "duration": 5, "metadata": { "title": "X", "authors": [{ "name": "A" }, { "name": "B" }] } } } }] }))
            }
            ("GET", "/api/items/b1") => (200, json!({ "media": { "tracks": [
                { "ino": "11", "startOffset": 0, "duration": 60.0 }, { "ino": "12", "startOffset": 60.0, "duration": 40.0 }],
                "chapters": [{ "id": 0, "start": 0, "end": 30.5, "title": "One" }, { "id": 1, "start": 30.5, "end": 100, "title": "Two" }] } })),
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
struct Saved(Mutex<Vec<AbsSession>>);
impl AbsSessionStore for Saved {
    fn save(&self, session: AbsSession) {
        self.0.lock().unwrap().push(session);
    }
}

fn sign_in(fake: Fake) -> (AbsClient, Arc<Mutex<Fake>>, Arc<Saved>) {
    let (url, fake) = serve(fake);
    let session = abs_sign_in(url, "reader".into(), "right".into()).ok().unwrap();
    let saved = Arc::new(Saved::default());
    (AbsClient::new(session, saved.clone()), fake, saved)
}

fn library_with_book() -> (Arc<BookLibrary>, i64) {
    let lib = Arc::new(BookLibrary::open(":memory:".into()).unwrap());
    let id = lib.add_remote_book("b1".into(), "Dune".into(), None, 100.0).unwrap().id;
    (lib, id)
}

#[test]
fn wrong_password_and_wrong_server() {
    let (url, _) = serve(Fake::default());
    assert!(matches!(abs_sign_in(url.clone(), "reader".into(), "wrong".into()), Err(AbsError::BadCredentials)));
    assert!(matches!(abs_sign_in(format!("{url}/elsewhere"), "reader".into(), "right".into()), Err(AbsError::NotAudiobookshelf)));
    assert!(matches!(abs_sign_in("http://127.0.0.1:1".into(), "a".into(), "b".into()), Err(AbsError::Unreachable { .. })));
}

#[test]
fn browses_and_finds_the_files() {
    let (c, _, _) = sign_in(Fake::default());
    assert_eq!(c.libraries().unwrap(), vec![AbsLibrary { id: "l1".into(), name: "Books".into() }]);
    let page = c.items("l1".into(), 0, 2).unwrap();
    assert_eq!(page.items.len(), 1);
    assert_eq!(page.items[0].author.as_deref(), Some("Frank Herbert"));
    assert!(page.has_more);
    assert!(!c.items("l1".into(), 1, 2).unwrap().has_more);
    assert_eq!(c.search("l1".into(), "a+b &c".into()).unwrap()[0].author.as_deref(), Some("A, B"));

    let chapters = c.chapters("b1".into()).unwrap();
    assert_eq!(chapters[1], Chapter { title: "Two".into(), start: 30.5, duration: 69.5 });
    let tracks = c.tracks("b1".into()).unwrap();
    assert!(tracks[1].url.ends_with("/api/items/b1/file/12"));
    assert!(c.owns_url(tracks[1].url.clone()));
    assert!(!c.owns_url(format!("{}.evil.example/x", c.server_url())));
    assert_eq!(track_at(&tracks, 59.0), TrackPosition { index: 0, offset_secs: 59.0 });
    assert_eq!(track_at(&tracks, 60.0), TrackPosition { index: 1, offset_secs: 0.0 });
    assert_eq!(track_at(&tracks, 500.0), TrackPosition { index: 1, offset_secs: 40.0 });
    assert!(matches!(c.tracks("gone".into()), Err(AbsError::NotFound)));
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
    assert!(c.access_token().unwrap().ends_with("access1"));
    assert_eq!(saved.0.lock().unwrap().len(), 1);
    {
        let mut s = c.session.lock().unwrap();
        s.access_token = "revoked".into();
        s.refresh_token = Some("spent".into());
    }
    assert!(matches!(c.libraries(), Err(AbsError::SessionExpired)));
}

#[test]
fn older_servers_use_their_permanent_token() {
    let (c, _, _) = sign_in(Fake { legacy: true, ..Default::default() });
    assert_eq!(c.access_token().unwrap(), "permanent");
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
