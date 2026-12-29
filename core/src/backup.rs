//! The library and the settings in one file, to keep somewhere safe or take to another phone.
//!
//! The audio isn't in it.  On another phone the same files have other addresses, so a restored book waits for its
//! file: when the person adds it again, the book is recognized and goes on from its place.

use crate::chapters::AudioFile;
use crate::library::{BookLibrary, LibraryError, ONLY_BOOKS};
use crate::linked::book_uri;
use rusqlite::{backup::Backup, params, Connection, OpenFlags, OptionalExtension};
use serde_json::{json, Value};
use std::collections::HashMap;
use std::fs::File;
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::time::Duration;
use zip::{write::SimpleFileOptions, ZipArchive, ZipWriter};

/// Goes up when an older Talewind couldn't make sense of the file any more.
const FORMAT: u64 = 1;
const ABOUT: &str = "talewind.json";
const LIBRARY: &str = "library.db";
/// More than any real library, so that a broken file can't fill the phone.
const MOST_BYTES: u64 = 2 << 30;
const MOST_ABOUT_BYTES: u64 = 4 << 20;

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum BackupError {
    #[error("This file isn't a Talewind backup.")]
    NotABackup,
    #[error("This backup is damaged.")]
    Damaged,
    #[error("This backup was made by a newer Talewind.  Update the app first.")]
    TooNew,
    #[error("The backup couldn't be read or written: {reason}")]
    Failed { reason: String },
}

fn failed(e: impl std::fmt::Display) -> BackupError {
    BackupError::Failed { reason: e.to_string() }
}

/// What the person sees before they restore a backup.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct BackupInfo {
    pub made_at: i64,
    pub books: u32,
    pub podcasts: u32,
    pub bookmarks: u32,
    /// The settings, as the app wrote them.
    pub settings: String,
}

pub(crate) fn prepare(c: &Connection) -> rusqlite::Result<()> {
    c.execute_batch(
        "CREATE TABLE IF NOT EXISTS awaiting_files (book_id INTEGER PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE);
         -- What a cloud book's folder (-1) and files were called when it was added.  Downloading them can change their titles.
         CREATE TABLE IF NOT EXISTS cloud_names (
           book_id INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE,
           idx INTEGER NOT NULL,
           name TEXT NOT NULL,
           PRIMARY KEY (book_id, idx)
         ) WITHOUT ROWID;",
    )
}

pub(crate) fn note_names(c: &Connection, book: i64, title: &str, files: &[AudioFile]) -> rusqlite::Result<()> {
    let mut s = c.prepare("INSERT OR REPLACE INTO cloud_names (book_id, idx, name) VALUES (?1, ?2, ?3)")?;
    s.execute(params![book, -1, title])?;
    for (i, f) in files.iter().enumerate() {
        s.execute(params![book, i as i64, f.title])?;
    }
    Ok(())
}

fn same(a: &str, b: &str) -> bool {
    a.trim().to_lowercase() == b.trim().to_lowercase()
}

/// A book that waits for its files, as far as it takes to recognize them.
struct Waiting {
    id: i64,
    titles: Vec<String>,
    /// For each file, the names it had and how long it is.
    files: Vec<(Vec<String>, f64)>,
}

fn waiting(c: &Connection) -> rusqlite::Result<Vec<Waiting>> {
    let books = c
        .prepare("SELECT id, title, duration FROM books WHERE id IN (SELECT book_id FROM awaiting_files)")?
        .query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))?
        .collect::<rusqlite::Result<Vec<(i64, String, f64)>>>()?;
    let mut files_of = c.prepare("SELECT title, duration FROM book_files WHERE book_id = ?1 ORDER BY idx")?;
    let mut names_of = c.prepare("SELECT idx, name FROM cloud_names WHERE book_id = ?1")?;
    books
        .into_iter()
        .map(|(id, title, duration)| {
            let mut files: Vec<(Vec<String>, f64)> =
                files_of.query_map([id], |r| Ok((vec![r.get(0)?], r.get(1)?)))?.collect::<rusqlite::Result<_>>()?;
            if files.is_empty() {
                files.push((vec![title.clone()], duration));
            }
            let mut titles = vec![title];
            for row in names_of.query_map([id], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?)))? {
                let (i, name) = row?;
                match files.get_mut(i as usize) {
                    Some(f) if i >= 0 => f.0.push(name),
                    _ => titles.push(name),
                }
            }
            Ok(Waiting { id, titles, files })
        })
        .collect()
}

impl Waiting {
    fn is_called(&self, title: &str) -> bool {
        self.titles.iter().any(|t| same(t, title))
    }

    /// Whether these could be its files, and if so whether the names agree too.
    fn fits(&self, title: &str, files: &[AudioFile]) -> Option<bool> {
        if self.files.len() != files.len() {
            return None;
        }
        let named = files.iter().zip(&self.files).all(|(f, (names, _))| names.iter().any(|n| same(n, &f.title)));
        let called = self.is_called(title);
        if files.iter().zip(&self.files).all(|(f, (_, secs))| f.duration_secs > 0.0 && *secs > 0.0) {
            let apart = files.iter().zip(&self.files).map(|(f, (_, secs))| (f.duration_secs - secs).abs()).fold(0.0, f64::max);
            let long = files.iter().map(|f| f.duration_secs).sum::<f64>() >= 600.0;
            return if apart <= 1.0 && (called || named) {
                Some(true)
            } else {
                // Renamed since: two long recordings are hardly ever equally long to a tenth of a second.
                (apart <= 0.1 && long).then_some(false)
            };
        }
        // Files in the cloud don't say how long they are.  Parts are often just called "01" and "02", so the book has to match as well.
        (named && (files.len() == 1 || called)).then_some(true)
    }
}

/// Gives a restored book its files back, if these new ones are the ones it waits for.  Returns the book.
pub(crate) fn reunite(c: &Connection, title: &str, files: &[AudioFile], cloud: bool) -> rusqlite::Result<Option<i64>> {
    if !c.query_row("SELECT EXISTS (SELECT 1 FROM awaiting_files)", [], |r| r.get::<_, bool>(0))? {
        return Ok(None);
    }
    let uri = book_uri(files);
    // Also when the address turns out to be the same as before.
    if let Some(id) = c.query_row("SELECT id FROM books WHERE uri = ?1", [&uri], |r| r.get::<_, i64>(0)).optional()? {
        c.execute("DELETE FROM awaiting_files WHERE book_id = ?1", [id])?;
        return Ok(None);
    }
    let all = waiting(c)?;
    let fitting: Vec<(i64, bool)> = all.iter().filter_map(|w| w.fits(title, files).map(|sure| (w.id, sure))).collect();
    // Only when it's clear which one is meant: a book with somebody else's place would be worse than a new one.
    let sure: Vec<i64> = fitting.iter().filter(|f| f.1).map(|f| f.0).collect();
    let id = match (sure.as_slice(), fitting.as_slice()) {
        ([id], _) => *id,
        ([], [(id, _)]) => *id,
        _ => return Ok(None),
    };
    c.execute("UPDATE books SET uri = ?2, cloud = ?3 WHERE id = ?1", params![id, uri, cloud])?;
    for (i, f) in files.iter().enumerate() {
        c.execute("UPDATE book_files SET uri = ?3 WHERE book_id = ?1 AND idx = ?2", params![id, i as i64, f.uri])?;
    }
    c.execute("DELETE FROM cloud_covers WHERE book_id = ?1", [id])?;
    c.execute("DELETE FROM awaiting_files WHERE book_id = ?1", [id])?;
    if cloud {
        note_names(c, id, title, files)?;
    }
    Ok(Some(id))
}

/// What each row of the books stands for.  The same number can be another book in another library.
fn identities(c: &Connection) -> rusqlite::Result<HashMap<i64, String>> {
    c.prepare(
        "SELECT b.id, COALESCE((SELECT 'episode ' || p.url || ' ' || e.guid FROM episodes e JOIN podcasts p ON p.id = e.podcast_id
                                WHERE b.uri = 'episode:' || e.id), b.uri) FROM books b",
    )?
    .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
    .collect()
}

fn count(c: &Connection, sql: &str) -> rusqlite::Result<u32> {
    c.query_row(sql, [], |r| r.get(0))
}

/// A file beside `path` that's gone when this is.
struct Temp(PathBuf);

impl Temp {
    fn beside(path: &str) -> Self {
        let t = Temp(Path::new(path).with_extension("part.db"));
        t.clear();
        t
    }

    fn clear(&self) {
        for end in ["", "-wal", "-shm", "-journal"] {
            let mut name = self.0.clone().into_os_string();
            name.push(end);
            let _ = std::fs::remove_file(name);
        }
    }

    fn text(&self) -> String {
        self.0.to_string_lossy().into_owned()
    }
}

impl Drop for Temp {
    fn drop(&mut self) {
        self.clear();
    }
}

fn open_zip(path: &str) -> Result<(ZipArchive<File>, Value), BackupError> {
    let mut zip = ZipArchive::new(File::open(path).map_err(failed)?).map_err(|_| BackupError::NotABackup)?;
    let mut text = String::new();
    zip.by_name(ABOUT).map_err(|_| BackupError::NotABackup)?.take(MOST_ABOUT_BYTES).read_to_string(&mut text).map_err(|_| BackupError::Damaged)?;
    let about: Value = serde_json::from_str(&text).map_err(|_| BackupError::Damaged)?;
    match about["talewind_backup"].as_u64() {
        None => Err(BackupError::NotABackup),
        Some(f) if f > FORMAT => Err(BackupError::TooNew),
        Some(_) => Ok((zip, about)),
    }
}

/// Reads what's in a backup without changing anything.
#[uniffi::export]
pub fn read_backup(path: String) -> Result<BackupInfo, BackupError> {
    let (_, about) = open_zip(&path)?;
    let number = |name: &str| about[name].as_u64().unwrap_or(0) as u32;
    Ok(BackupInfo {
        made_at: about["made_at"].as_i64().unwrap_or(0),
        books: number("books"),
        podcasts: number("podcasts"),
        bookmarks: number("bookmarks"),
        settings: about["settings"].as_str().unwrap_or("{}").to_owned(),
    })
}

#[uniffi::export]
impl BookLibrary {
    /// Writes everything in the library to a new file at `path`, with the app's `settings`.
    pub fn save_backup(&self, path: String, settings: String, now_epoch: i64) -> Result<(), BackupError> {
        let copy = Temp::beside(&path);
        let about = {
            let c = self.conn();
            c.execute("VACUUM INTO ?1", [copy.text()]).map_err(failed)?;
            json!({
                "talewind_backup": FORMAT,
                "made_at": now_epoch,
                "books": count(&c, &format!("SELECT COUNT(*) FROM books WHERE {ONLY_BOOKS}")).map_err(failed)?,
                "podcasts": count(&c, "SELECT COUNT(*) FROM podcasts").map_err(failed)?,
                "bookmarks": count(&c, "SELECT COUNT(*) FROM bookmarks WHERE kind = 0").map_err(failed)?,
                "settings": settings,
            })
        };
        let mut zip = ZipWriter::new(File::create(&path).map_err(failed)?);
        let options = SimpleFileOptions::default();
        zip.start_file(ABOUT, options).map_err(failed)?;
        zip.write_all(about.to_string().as_bytes()).map_err(failed)?;
        zip.start_file(LIBRARY, options).map_err(failed)?;
        std::io::copy(&mut File::open(&copy.0).map_err(failed)?, &mut zip).map_err(failed)?;
        zip.finish().map_err(failed)?.sync_all().map_err(failed)?;
        Ok(())
    }

    /// Replaces the whole library with the one in a backup, or changes nothing if that fails.  Returns the numbers that
    /// belonged to a book which is gone or is another one now, so that what the app keeps for them can go too.
    pub fn restore_backup(&self, path: String) -> Result<Vec<i64>, BackupError> {
        let (mut zip, _) = open_zip(&path)?;
        let copy = Temp::beside(&path);
        {
            let mut from = zip.by_name(LIBRARY).map_err(|_| BackupError::Damaged)?;
            if from.size() > MOST_BYTES {
                return Err(BackupError::Damaged);
            }
            let mut to = File::create(&copy.0).map_err(failed)?;
            // Also checks the file's checksum at the end.
            std::io::copy(&mut (&mut from).take(MOST_BYTES), &mut to).map_err(|_| BackupError::Damaged)?;
        }
        let damaged = |_| BackupError::Damaged;
        {
            let c = Connection::open_with_flags(&copy.0, OpenFlags::SQLITE_OPEN_READ_WRITE).map_err(damaged)?;
            let fine: String = c.query_row("PRAGMA quick_check(1)", [], |r| r.get(0)).map_err(damaged)?;
            let known: bool = c
                .query_row(
                    "SELECT EXISTS (SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'books')
                       AND NOT EXISTS (SELECT 1 FROM sqlite_master WHERE type = 'view')",
                    [],
                    |r| r.get(0),
                )
                .map_err(damaged)?;
            if fine != "ok" || !known {
                return Err(BackupError::Damaged);
            }
            // Talewind makes its own again below, so nothing in the file can run by itself.
            let triggers = c
                .prepare("SELECT name FROM sqlite_master WHERE type = 'trigger'")
                .and_then(|mut s| s.query_map([], |r| r.get::<_, String>(0))?.collect::<rusqlite::Result<Vec<_>>>())
                .map_err(damaged)?;
            for t in triggers {
                c.execute_batch(&format!("DROP TRIGGER \"{}\"", t.replace('"', "\"\""))).map_err(damaged)?;
            }
            // An older version's library is brought up to date here, where nothing can be lost.
            crate::library::prepare(&c).map_err(damaged)?;
            c.execute_batch("PRAGMA wal_checkpoint(TRUNCATE); PRAGMA journal_mode = DELETE;").map_err(damaged)?;
        }
        let from = Connection::open_with_flags(&copy.0, OpenFlags::SQLITE_OPEN_READ_ONLY).map_err(damaged)?;
        let mut c = self.conn();
        let before = identities(&c).map_err(failed)?;
        Backup::new(&from, &mut c).and_then(|b| b.run_to_completion(1000, Duration::from_millis(5), None)).map_err(failed)?;
        crate::library::prepare(&c).map_err(failed)?;
        let after = identities(&c).map_err(failed)?;
        Ok(before.into_iter().filter(|(id, what)| after.get(id) != Some(what)).map(|(id, _)| id).collect())
    }

    /// Call after a restore with the books whose files this phone can't open.  They wait for the person to add them again.
    pub fn await_files(&self, books: &[i64]) -> Result<(), LibraryError> {
        let mut c = self.conn();
        let tx = c.transaction()?;
        tx.execute("DELETE FROM awaiting_files", [])?;
        for b in books {
            tx.execute("INSERT OR IGNORE INTO awaiting_files (book_id) SELECT id FROM books WHERE id = ?1", [b])?;
        }
        tx.commit()?;
        Ok(())
    }

    /// How many restored books still wait for their files.
    pub fn awaiting_files(&self) -> Result<u32, LibraryError> {
        Ok(count(&self.conn(), "SELECT COUNT(*) FROM awaiting_files")?)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Dir(PathBuf);

    impl Dir {
        fn new(name: &str) -> Self {
            let d = std::env::temp_dir().join(format!("talewind-backup-{name}-{}", std::process::id()));
            let _ = std::fs::remove_dir_all(&d);
            std::fs::create_dir_all(&d).unwrap();
            Dir(d)
        }

        fn at(&self, name: &str) -> String {
            self.0.join(name).to_string_lossy().into_owned()
        }
    }

    impl Drop for Dir {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    fn file(uri: &str, title: &str, secs: f64) -> AudioFile {
        AudioFile { uri: uri.into(), title: title.into(), duration_secs: secs, chapters: vec![] }
    }

    #[test]
    fn a_backup_replaces_the_library() {
        let d = Dir::new("replace");
        let old = BookLibrary::open(d.at("old.db")).unwrap();
        let a = old.add_book("Emma".into(), None, "content:emma".into(), 900.0).unwrap();
        let shelf = old.create_folder("Classics".into(), None).unwrap();
        old.move_items(&[a.id], &[], Some(shelf)).unwrap();
        old.save_position(a.id, 321.0, 900.0, 7).unwrap();
        old.add_bookmark(a.id, 12.0, Some("here".into())).unwrap();
        old.save_backup(d.at("b.zip"), r#"{"skipBack":15}"#.into(), 99).unwrap();
        let info = read_backup(d.at("b.zip")).unwrap();
        assert_eq!((info.made_at, info.books, info.bookmarks, info.podcasts, info.settings.as_str()), (99, 1, 1, 0, r#"{"skipBack":15}"#));

        let new = BookLibrary::open(d.at("new.db")).unwrap();
        let other = new.add_book("Dune".into(), None, "content:dune".into(), 50.0).unwrap();
        assert_eq!(other.id, a.id);
        assert_eq!(new.restore_backup(d.at("b.zip")).unwrap(), [other.id]);
        let got = new.books().unwrap();
        assert_eq!(got.len(), 1);
        assert_eq!((got[0].title.as_str(), got[0].position_secs, got[0].folder_id), ("Emma", 321.0, Some(shelf)));
        assert_eq!(new.bookmarks(a.id).unwrap()[0].note.as_deref(), Some("here"));
        // Nothing was another book this time.
        assert_eq!(new.restore_backup(d.at("b.zip")).unwrap(), Vec::<i64>::new());
        // The restored library keeps track of finished books by itself, as any other does.
        let triggers: u32 = new.conn().query_row("SELECT COUNT(*) FROM sqlite_master WHERE type = 'trigger'", [], |r| r.get(0)).unwrap();
        assert_eq!(triggers, 2);
        // It's really on the disk, and no working files stay behind.
        drop(new);
        assert_eq!(BookLibrary::open(d.at("new.db")).unwrap().books().unwrap().len(), 1);
        assert!(!std::fs::read_dir(&d.0).unwrap().any(|f| f.unwrap().file_name().to_string_lossy().contains("part")));
    }

    #[test]
    fn bad_files_change_nothing() {
        let d = Dir::new("bad");
        let l = BookLibrary::open(d.at("l.db")).unwrap();
        l.add_book("Emma".into(), None, "u".into(), 900.0).unwrap();
        std::fs::write(d.at("text.zip"), "hello").unwrap();
        assert!(matches!(l.restore_backup(d.at("text.zip")), Err(BackupError::NotABackup)));
        let make = |name: &str, about: &str, db: &[u8]| {
            let mut z = ZipWriter::new(File::create(d.at(name)).unwrap());
            z.start_file(ABOUT, SimpleFileOptions::default()).unwrap();
            z.write_all(about.as_bytes()).unwrap();
            z.start_file(LIBRARY, SimpleFileOptions::default()).unwrap();
            z.write_all(db).unwrap();
            z.finish().unwrap();
        };
        make("other.zip", "{}", b"");
        make("new.zip", r#"{"talewind_backup":2}"#, b"");
        make("empty.zip", r#"{"talewind_backup":1}"#, b"");
        make("junk.zip", r#"{"talewind_backup":1}"#, &[7; 9000]);
        assert!(matches!(l.restore_backup(d.at("other.zip")), Err(BackupError::NotABackup)));
        assert!(matches!(read_backup(d.at("new.zip")), Err(BackupError::TooNew)));
        assert!(matches!(l.restore_backup(d.at("empty.zip")), Err(BackupError::Damaged)));
        assert!(matches!(l.restore_backup(d.at("junk.zip")), Err(BackupError::Damaged)));
        l.save_backup(d.at("cut.zip"), "{}".into(), 1).unwrap();
        let whole = std::fs::read(d.at("cut.zip")).unwrap();
        std::fs::write(d.at("cut.zip"), &whole[..whole.len() / 2]).unwrap();
        assert!(l.restore_backup(d.at("cut.zip")).is_err());
        assert_eq!(l.books().unwrap()[0].title, "Emma");
    }

    #[test]
    fn a_library_from_an_older_version_still_works() {
        let d = Dir::new("older");
        {
            let c = Connection::open(d.at("o.db")).unwrap();
            c.execute_batch(
                "CREATE TABLE books (id INTEGER PRIMARY KEY, title TEXT NOT NULL, author TEXT, uri TEXT NOT NULL UNIQUE, duration REAL NOT NULL DEFAULT 0,
                   position REAL NOT NULL DEFAULT 0, speed REAL NOT NULL DEFAULT 1, finished INTEGER NOT NULL DEFAULT 0, last_played_at INTEGER);
                 CREATE TABLE bookmarks (id INTEGER PRIMARY KEY, book_id INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE, time REAL NOT NULL, note TEXT);
                 INSERT INTO books (title, uri, position) VALUES ('Old', 'u', 42);",
            )
            .unwrap();
        }
        let mut z = ZipWriter::new(File::create(d.at("o.zip")).unwrap());
        z.start_file(ABOUT, SimpleFileOptions::default()).unwrap();
        z.write_all(br#"{"talewind_backup":1}"#).unwrap();
        z.start_file(LIBRARY, SimpleFileOptions::default()).unwrap();
        z.write_all(&std::fs::read(d.at("o.db")).unwrap()).unwrap();
        z.finish().unwrap();
        let l = BookLibrary::open(d.at("l.db")).unwrap();
        l.restore_backup(d.at("o.zip")).unwrap();
        assert_eq!(l.books().unwrap()[0].position_secs, 42.0);
    }

    #[test]
    fn books_find_their_files_again() {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let emma = l.add_book("Emma".into(), None, "content:1".into(), 900.0).unwrap();
        let parts = [file("content:2", "Loomings", 300.0), file("content:3", "The Carpet-Bag", 400.0)];
        let moby = l.add_volume("Moby Dick".into(), None, &parts, None).unwrap();
        let dune = l.add_cloud_book("dune (unabridged)".into(), &[file("cloud:4", "dune (unabridged)", 0.0)], None).unwrap();
        l.set_cloud_details(dune.id, Some("Dune".into()), None, &[file("cloud:4", "Dune", 1000.0)]).unwrap();
        let tales = l.add_cloud_book("Tales".into(), &[file("cloud:5", "01", 0.0), file("cloud:6", "02", 0.0)], None).unwrap();
        for b in [&emma, &moby, &dune, &tales] {
            l.save_position(b.id, 77.0, 0.0, 5).unwrap();
        }
        l.rename_book(emma.id, "My Emma".into(), None).unwrap();
        // Nothing waits, so the same file elsewhere is another book.
        assert_ne!(l.add_book("Emma".into(), None, "content:copy".into(), 900.0).unwrap().id, emma.id);
        l.delete_book(l.books().unwrap().iter().find(|b| b.uri == "content:copy").unwrap().id).unwrap();

        l.await_files(&[emma.id, moby.id, dune.id, tales.id, 999]).unwrap();
        assert_eq!(l.awaiting_files().unwrap(), 4);
        let place = |b: crate::library::Book| (b.id, b.position_secs, b.uri);
        assert_eq!(place(l.add_book("Emma".into(), None, "content:10".into(), 900.02).unwrap()), (emma.id, 77.0, "content:10".into()));
        let moved = [file("content:20", "Loomings", 300.0), file("content:30", "The Carpet-Bag", 400.4)];
        assert_eq!(place(l.add_volume("Moby Dick".into(), None, &moved, None).unwrap()), (moby.id, 77.0, "volume:content:20".into()));
        assert_eq!(l.files(moby.id).unwrap()[1].uri, "content:30");
        assert_eq!(place(l.add_cloud_book("Dune (Unabridged)".into(), &[file("cloud:40", "Dune (Unabridged)", 0.0)], None).unwrap()), (dune.id, 77.0, "cloud:40".into()));
        // What was known about the files stays, as nothing has been downloaded here yet.
        assert_eq!((l.book(dune.id).unwrap().unwrap().duration_secs, l.files(dune.id).unwrap()[0].uri.as_str()), (1000.0, "cloud:40"));
        // Parts called the same in a folder with another name are another book.
        let other = [file("cloud:50", "01", 0.0), file("cloud:60", "02", 0.0)];
        assert_ne!(l.add_cloud_book("Fables".into(), &other, None).unwrap().id, tales.id);
        let own = [file("cloud:51", "01", 0.0), file("cloud:61", "02", 0.0)];
        assert_eq!(l.add_cloud_book("Tales".into(), &own, None).unwrap().id, tales.id);
        assert_eq!(l.awaiting_files().unwrap(), 0);
    }

    #[test]
    fn doubtful_files_stay_new_books() {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let a = l.add_book("Part 1".into(), None, "a".into(), 700.0).unwrap();
        let b = l.add_book("Part 1".into(), None, "b".into(), 700.0).unwrap();
        let c = l.add_book("Emma".into(), None, "c".into(), 800.0).unwrap();
        l.await_files(&[a.id, b.id, c.id]).unwrap();
        let old = [a.id, b.id, c.id];
        assert!(!old.contains(&l.add_book("Part 1".into(), None, "x".into(), 700.0).unwrap().id));
        assert!(!old.contains(&l.add_book("Emma".into(), None, "y".into(), 950.0).unwrap().id));
        // The same address needs no guessing.
        assert_eq!(l.add_book("Part 1".into(), None, "b".into(), 700.0).unwrap().id, b.id);
        assert_eq!(l.awaiting_files().unwrap(), 2);
    }
}
