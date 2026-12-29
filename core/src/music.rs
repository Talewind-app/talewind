//! Music files on the phone, sorted into artists and albums. The app reads the list; nothing is stored here.

use std::cmp::Ordering;
use std::collections::{HashMap, HashSet};

use crate::chapters::natural_cmp;
use crate::cloud::decode;
use crate::library::{BookLibrary, LibraryError};
use crate::servers::subsonic::{MusicAlbum, MusicAlbumPage, MusicArtist, MusicFound, MusicOrder, MusicSong};

/// Ids of songs on the phone start with this, so that they never mix with a server's.
const PHONE: &str = "phone:";

/// A music file, as the phone's own list has it.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct PhoneSong {
    pub id: i64,
    /// Where the file is, such as "/storage/emulated/0/Music/Song.mp3".
    pub path: String,
    pub title: Option<String>,
    pub artist: Option<String>,
    pub album_artist: Option<String>,
    pub album: Option<String>,
    pub album_id: i64,
    /// The number as Android has it: disc 2, track 3 is 2003.
    pub track: Option<u32>,
    pub year: Option<u32>,
    pub duration_secs: f64,
    /// When it came onto the phone, in seconds since 1970.
    pub added_at: i64,
    pub mime_type: Option<String>,
}

/// The music on the phone, without the files that are in the book library.
#[derive(uniffi::Object)]
pub struct PhoneMusic {
    songs: Vec<MusicSong>,
    /// By name.
    albums: Vec<(MusicAlbum, i64)>,
}

#[uniffi::export]
impl BookLibrary {
    pub fn phone_music(&self, songs: Vec<PhoneSong>) -> Result<PhoneMusic, LibraryError> {
        let c = self.conn();
        let mut s = c.prepare("SELECT uri FROM books UNION SELECT uri FROM book_files")?;
        let books = s.query_map([], |r| r.get(0))?.collect::<Result<Vec<String>, _>>()?;
        Ok(PhoneMusic::new(songs, &books))
    }
}

#[uniffi::export]
impl PhoneMusic {
    /// By name, and those without a name last.
    pub fn artists(&self) -> Vec<MusicArtist> {
        let mut all: HashMap<&str, MusicArtist> = HashMap::new();
        for (a, _) in &self.albums {
            let id = a.artist_id.as_deref().unwrap_or_default();
            let new = || MusicArtist { id: id.into(), name: a.artist.clone().unwrap_or_else(|| "Unknown artist".into()), albums: Some(0), cover: a.cover.clone() };
            let artist = all.entry(id).or_insert_with(new);
            artist.albums = artist.albums.map(|n| n + 1);
        }
        let mut all: Vec<_> = all.into_values().collect();
        all.sort_by(|a, b| a.id.is_empty().cmp(&b.id.is_empty()).then_with(|| natural_cmp(&a.name, &b.name)));
        all
    }

    /// An artist's albums, oldest first.
    pub fn artist_albums(&self, artist_id: String) -> Vec<MusicAlbum> {
        let mut albums: Vec<_> = self.albums.iter().map(|a| &a.0).filter(|a| a.artist_id.as_deref().unwrap_or_default() == artist_id).cloned().collect();
        albums.sort_by_key(|a| a.year.unwrap_or(u32::MAX));
        albums
    }

    pub fn albums(&self, order: MusicOrder, page: u32, limit: u32) -> MusicAlbumPage {
        let mut all: Vec<_> = self.albums.iter().collect();
        if order == MusicOrder::Newest {
            all.sort_by_key(|a| std::cmp::Reverse(a.1));
        }
        let start = page as usize * limit as usize;
        MusicAlbumPage { has_more: all.len() > start + limit as usize, albums: all.into_iter().skip(start).take(limit as usize).map(|a| a.0.clone()).collect() }
    }

    /// The songs of an album, in play order.
    pub fn songs(&self, album_id: String) -> Vec<MusicSong> {
        self.songs.iter().filter(|s| s.album_id.as_ref() == Some(&album_id)).cloned().collect()
    }

    /// Every song, by name.
    pub fn all_songs(&self) -> Vec<MusicSong> {
        let mut all = self.songs.clone();
        all.sort_by(|a, b| natural_cmp(&a.title, &b.title));
        all
    }

    /// What has all the words of `query`, in any order.
    pub fn search(&self, query: String) -> MusicFound {
        let query = query.to_lowercase();
        let words: Vec<_> = query.split_whitespace().collect();
        let has = |parts: &[Option<&str>]| {
            let text = parts.iter().flatten().map(|p| p.to_lowercase()).collect::<Vec<_>>().join(" ");
            !words.is_empty() && words.iter().all(|w| text.contains(w))
        };
        MusicFound {
            artists: self.artists().into_iter().filter(|a| has(&[Some(&a.name)])).take(20).collect(),
            albums: self.albums.iter().map(|a| &a.0).filter(|a| has(&[Some(&a.name), a.artist.as_deref()])).take(20).cloned().collect(),
            songs: self.all_songs().into_iter().filter(|s| has(&[Some(&s.title), s.artist.as_deref(), s.album.as_deref()])).take(50).collect(),
        }
    }
}

impl PhoneMusic {
    fn new(songs: Vec<PhoneSong>, books: &[String]) -> Self {
        let books: HashSet<String> = books.iter().filter_map(|b| book_file(b)).collect();
        let is_book = |s: &PhoneSong| s.path.to_lowercase().ends_with(".m4b") || books.contains(&s.id.to_string()) || books.contains(&place(&s.path));

        let mut by_album: HashMap<i64, Vec<PhoneSong>> = HashMap::new();
        for s in songs.into_iter().filter(|s| !is_book(s)) {
            by_album.entry(s.album_id).or_default().push(s);
        }
        let (mut songs, mut albums) = (vec![], vec![]);
        for (id, mut all) in by_album {
            all.sort_by(in_album);
            let id = format!("{PHONE}{id}");
            let first = |f: fn(&PhoneSong) -> Option<String>| all.iter().find_map(f);
            // Without an album artist, songs by different people make a collection.
            let artist = first(|s| known(&s.album_artist)).or_else(|| {
                let one = known(&all[0].artist);
                let same = all.iter().all(|s| known(&s.artist).map(|a| a.to_lowercase()) == one.as_ref().map(|a| a.to_lowercase()));
                if same { one } else { Some("Various artists".into()) }
            });
            let album = MusicAlbum {
                name: first(|s| known(&s.album)).unwrap_or_else(|| "Unknown album".into()),
                artist_id: artist.as_ref().map(|a| a.to_lowercase()),
                artist: artist.clone(),
                year: all.iter().filter_map(|s| s.year).filter(|y| *y > 0).max(),
                songs: all.len() as u32,
                duration_secs: all.iter().map(|s| s.duration_secs).sum(),
                cover: Some(id.clone()),
                id: id.clone(),
            };
            albums.push((album.clone(), all.iter().map(|s| s.added_at).max().unwrap_or(0)));
            songs.extend(all.into_iter().map(|s| {
                let track = s.track.unwrap_or(0);
                MusicSong {
                    id: format!("{PHONE}{}", s.id),
                    title: known(&s.title).unwrap_or_else(|| file_name(&s.path)),
                    artist: known(&s.artist),
                    album: Some(album.name.clone()),
                    album_id: Some(id.clone()),
                    disc: (track / 1000).max(1),
                    track: Some(track % 1000).filter(|t| *t > 0),
                    duration_secs: s.duration_secs,
                    cover: Some(id.clone()),
                    mime_type: s.mime_type,
                }
            }));
        }
        albums.sort_by(|a, b| natural_cmp(&a.0.name, &b.0.name).then_with(|| a.0.id.cmp(&b.0.id)));
        Self { songs, albums }
    }
}

/// By disc and track. When a number is missing, by file name, which often starts with one.
fn in_album(a: &PhoneSong, b: &PhoneSong) -> Ordering {
    let number = |s: &PhoneSong| s.track.filter(|t| t % 1000 > 0).map(|t| ((t / 1000).max(1), t % 1000));
    match (number(a), number(b)) {
        (Some(x), Some(y)) => x.cmp(&y).then_with(|| natural_cmp(&a.path, &b.path)),
        // Numbered songs first: mixing both rules could contradict itself.
        (x, y) => y.is_some().cmp(&x.is_some()).then_with(|| natural_cmp(&a.path, &b.path)),
    }
}

/// Android writes "<unknown>" when a file doesn't say.
fn known(s: &Option<String>) -> Option<String> {
    s.as_deref().map(str::trim).filter(|s| !s.is_empty() && *s != "<unknown>").map(Into::into)
}

fn file_name(path: &str) -> String {
    let name = path.rsplit('/').next().unwrap_or(path);
    name.rsplit_once('.').map_or(name, |(n, _)| n).into()
}

/// A path as Android's file picker names it: "primary:music/song.mp3". The phone's storage ignores case.
fn place(path: &str) -> String {
    let rest = path.strip_prefix("/storage/").unwrap_or(path);
    let (volume, file) = match rest.strip_prefix("emulated/").and_then(|r| r.split_once('/')) {
        Some((_user, file)) => ("primary", file),
        None => rest.split_once('/').unwrap_or(("", rest)),
    };
    format!("{volume}:{file}").to_lowercase()
}

/// The file behind a book's address, as [`place`] or as its number in the phone's list of media.
fn book_file(uri: &str) -> Option<String> {
    // A plus sign means itself here, not a space.
    let uri = &uri.replace('+', "%2B");
    if let Some(path) = uri.strip_prefix("file://") {
        return Some(place(&decode(path)));
    }
    let rest = uri.strip_prefix("content://")?;
    if rest.starts_with("media/") {
        return rest.rsplit('/').next().map(Into::into);
    }
    if !rest.starts_with("com.android.") {
        return None;
    }
    let id = decode(rest.rsplit_once("/document/")?.1);
    let (kind, name) = id.split_once(':')?;
    Some(match kind {
        "raw" => place(name),
        "msf" | "msd" | "audio" => name.into(),
        "home" => format!("primary:documents/{name}").to_lowercase(),
        _ => id.to_lowercase(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn song(id: i64, path: &str, artist: &str, album: (i64, &str), track: u32) -> PhoneSong {
        PhoneSong {
            id,
            path: format!("/storage/emulated/0/{path}"),
            title: None,
            artist: Some(artist.into()),
            album_artist: None,
            album: Some(album.1.into()),
            album_id: album.0,
            track: Some(track),
            year: None,
            duration_secs: 60.0,
            added_at: id,
            mime_type: None,
        }
    }
    fn titles(songs: &[MusicSong]) -> Vec<&str> {
        songs.iter().map(|s| s.title.as_str()).collect()
    }

    #[test]
    fn sorts_songs_into_albums_and_artists() {
        let low = (1, "Low Water");
        let mut guest = song(5, "Music/g.mp3", "Ana & Guest", (2, "Album 10"), 1);
        guest.album_artist = Some("ana".into());
        let m = PhoneMusic::new(
            vec![
                song(1, "Music/x2.mp3", "Ana", low, 2001),
                song(2, "Music/x1.mp3", "Ana", low, 2),
                song(3, "Music/x3.mp3", "Ana", low, 1001),
                guest,
                song(6, "Music/a.mp3", "Bo", (3, "Album 9"), 0),
                song(7, "Music/b.mp3", "Cy", (3, "Album 9"), 0),
                song(8, "Download/Tune 10.mp3", "<unknown>", (4, "Download"), 0),
                song(9, "Download/Tune 9.mp3", "<unknown>", (4, "Download"), 0),
            ],
            &[],
        );
        let artists: Vec<_> = m.artists().into_iter().map(|a| (a.name, a.albums.unwrap())).collect();
        assert_eq!(artists.len(), 3);
        assert_eq!(artists[0].0.to_lowercase(), "ana");
        assert_eq!((artists[0].1, artists[1].clone(), artists[2].clone()), (2, ("Various artists".into(), 1), ("Unknown artist".into(), 1)));
        assert_eq!(m.artist_albums("ana".into()).len(), 2);
        assert_eq!(m.artist_albums(String::new())[0].name, "Download");

        let first = m.albums(MusicOrder::Name, 0, 3);
        assert_eq!(first.albums.iter().map(|a| a.name.as_str()).collect::<Vec<_>>(), ["Album 9", "Album 10", "Download"]);
        assert!(first.has_more);
        assert!(!m.albums(MusicOrder::Name, 1, 3).has_more);
        assert_eq!(m.albums(MusicOrder::Newest, 0, 1).albums[0].name, "Download");

        let songs = m.songs("phone:1".into());
        assert_eq!(songs.iter().map(|s| (s.disc, s.track.unwrap())).collect::<Vec<_>>(), [(1, 1), (1, 2), (2, 1)]);
        assert_eq!(titles(&m.songs("phone:4".into())), ["Tune 9", "Tune 10"]);
        assert_eq!(m.all_songs().len(), 8);

        assert_eq!(titles(&m.search("TUNE download".into()).songs), ["Tune 9", "Tune 10"]);
        assert_eq!(m.search("low".into()).albums.len(), 1);
        assert_eq!(m.search(" ".into()).songs.len(), 0);
    }

    #[test]
    fn leaves_out_books() {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let docs = "content://com.android.externalstorage.documents";
        for (i, uri) in [
            format!("{docs}/tree/primary%3ABooks/document/primary%3ABooks%2FOne+%20%C3%A4.mp3"),
            format!("{docs}/document/1A2B-3C4D%3Atwo.mp3"),
            "content://com.android.providers.downloads.documents/document/raw%3A%2Fstorage%2Femulated%2F0%2FDownload%2Fthree.mp3".into(),
            "content://com.android.providers.media.documents/document/audio%3A4".into(),
            "content://com.example.cloud/document/primary%3AMusic%2Fsong.mp3".into(),
        ]
        .into_iter()
        .enumerate()
        {
            l.add_book(format!("Book {i}"), None, uri, 1.0).unwrap();
        }
        let a = (1, "A");
        let mut card = song(2, "", "x", a, 0);
        card.path = "/storage/1A2B-3C4D/Two.mp3".into();
        let all = vec![
            song(1, "Books/One+ ä.mp3", "x", a, 0),
            card,
            song(3, "Download/three.mp3", "x", a, 0),
            song(4, "Music/four.mp3", "x", a, 0),
            song(5, "Music/five.m4b", "x", a, 0),
            song(6, "Music/song.mp3", "x", a, 0),
        ];
        assert_eq!(titles(&l.phone_music(all).unwrap().all_songs()), ["song"]);
    }
}
