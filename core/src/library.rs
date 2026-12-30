//! Local library: books stored in SQLite, with saved positions and bookmarks.

use crate::servers::ServerKind;
use crate::chapters::AudioFile;
use rusqlite::{params, Connection, OptionalExtension};
use std::sync::{Mutex, MutexGuard};

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum LibraryError {
    #[error("database error: {0}")]
    Db(String),
}

impl From<rusqlite::Error> for LibraryError {
    fn from(e: rusqlite::Error) -> Self {
        LibraryError::Db(e.to_string())
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Book {
    pub id: i64,
    pub title: String,
    pub author: Option<String>,
    /// Platform URI or path of the audio file.
    pub uri: String,
    pub duration_secs: f64,
    pub position_secs: f64,
    pub speed: f32,
    pub finished: bool,
    pub last_played_at: Option<i64>,
    /// The server a streamed book comes from; `None` for a local file.
    pub server: Option<ServerKind>,
    /// Which of the person's servers that is: the start of `uri`, as in `abs:<item id>`.
    pub account: Option<String>,
    /// The server's id for the book.
    pub remote_item: Option<String>,
    /// The position changed here and the server hasn't been told yet.
    pub sync_pending: bool,
    /// When this book and the server last agreed on the place.
    pub last_synced_at: Option<i64>,
    /// The folder it's in, or `None` at the top level.
    pub folder_id: Option<i64>,
    /// It's in cloud storage, and plays once it's downloaded.
    pub cloud: bool,
}

impl Book {
    pub fn progress(&self) -> f64 {
        if self.duration_secs <= 0.0 { 0.0 } else { (self.position_secs / self.duration_secs).min(1.0) }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Bookmark {
    pub id: i64,
    pub book_id: i64,
    pub time_secs: f64,
    pub note: Option<String>,
    pub kind: BookmarkKind,
}

/// Who made a bookmark. The automatic ones keep the last place before a jump or a sleep timer, and
/// each book has one of each.
#[derive(Debug, Clone, Copy, PartialEq, uniffi::Enum)]
pub enum BookmarkKind {
    User,
    Skip,
    Sleep,
}

#[derive(uniffi::Object)]
pub struct BookLibrary {
    conn: Mutex<Connection>,
}

const SCHEMA: &str = "
CREATE TABLE IF NOT EXISTS books (
  id INTEGER PRIMARY KEY,
  title TEXT NOT NULL,
  author TEXT,
  uri TEXT NOT NULL UNIQUE,
  duration REAL NOT NULL DEFAULT 0,
  position REAL NOT NULL DEFAULT 0,
  speed REAL NOT NULL DEFAULT 1,
  finished INTEGER NOT NULL DEFAULT 0,
  last_played_at INTEGER
);
CREATE TABLE IF NOT EXISTS bookmarks (
  id INTEGER PRIMARY KEY,
  book_id INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE,
  time REAL NOT NULL,
  note TEXT
);
PRAGMA foreign_keys = ON;
PRAGMA journal_mode = WAL;
PRAGMA synchronous = NORMAL;
";

pub(crate) fn row_to_book(r: &rusqlite::Row) -> rusqlite::Result<Book> {
    let uri: String = r.get(3)?;
    let remote_item: Option<String> = r.get(9)?;
    let account = remote_item.as_ref().and_then(|_| uri.split(':').next()).map(str::to_owned);
    Ok(Book {
        id: r.get(0)?,
        server: account.as_deref().and_then(ServerKind::of_account),
        account,
        title: r.get(1)?,
        author: r.get(2)?,
        uri,
        duration_secs: r.get(4)?,
        position_secs: r.get(5)?,
        speed: r.get(6)?,
        finished: r.get::<_, i64>(7)? != 0,
        last_played_at: r.get(8)?,
        remote_item,
        sync_pending: r.get::<_, i64>(10)? != 0,
        last_synced_at: r.get(11)?,
        folder_id: r.get(12)?,
        cloud: r.get(13)?,
    })
}

/// Adds the columns that databases from earlier versions don't have.
fn migrate(conn: &Connection) -> rusqlite::Result<()> {
    for (name, kind) in [
        ("remote_item", "TEXT"),
        ("sync_pending", "INTEGER NOT NULL DEFAULT 0"),
        ("last_synced_at", "INTEGER"),
        ("cloud", "INTEGER NOT NULL DEFAULT 0"),
        ("genre", "TEXT"),
        ("genre_from", "INTEGER NOT NULL DEFAULT 0"),
    ] {
        let exists: bool = conn.query_row("SELECT EXISTS (SELECT 1 FROM pragma_table_info('books') WHERE name = ?1)", [name], |r| r.get(0))?;
        if !exists {
            conn.execute_batch(&format!("ALTER TABLE books ADD COLUMN {name} {kind}"))?;
        }
    }
    let has_folder: bool =
        conn.query_row("SELECT EXISTS (SELECT 1 FROM pragma_table_info('books') WHERE name = 'folder_id')", [], |r| r.get(0))?;
    if !has_folder {
        conn.execute_batch(
            "BEGIN;
             ALTER TABLE books ADD COLUMN folder_id INTEGER REFERENCES folders(id) ON DELETE SET NULL;
             ALTER TABLE bookmarks ADD COLUMN kind INTEGER NOT NULL DEFAULT 0;
             COMMIT;",
        )?;
    }
    Ok(())
}

/// Makes a new database, or brings one from an earlier version up to date.
pub(crate) fn prepare(conn: &Connection) -> rusqlite::Result<()> {
    conn.execute_batch(SCHEMA)?;
    conn.execute_batch(crate::shelves::SCHEMA)?;
    conn.execute_batch(crate::linked::SCHEMA)?;
    conn.execute_batch(crate::history::SCHEMA)?;
    migrate(conn)?;
    crate::goals::prepare(conn)?;
    crate::hardcover::prepare(conn)?;
    crate::pdfs::prepare(conn)?;
    crate::sends::prepare(conn)?;
    crate::skips::prepare(conn)?;
    crate::cue::prepare(conn)?;
    crate::ebook::prepare(conn)?;
    crate::podcasts::prepare(conn)?;
    crate::backup::prepare(conn)
}

pub(crate) const BOOK_COLS: &str = "id, title, author, uri, duration, position, speed, finished, last_played_at, remote_item, sync_pending, \
     last_synced_at, folder_id, cloud";

/// A podcast episode that was played has a row among the books too, for its place, speed and bookmarks.  This leaves those out.
pub(crate) const ONLY_BOOKS: &str = "uri NOT LIKE 'episode:%'";

#[uniffi::export]
impl BookLibrary {
    /// Opens (or creates) the library database at `path`. Use ":memory:" for tests.
    #[uniffi::constructor]
    pub fn open(path: String) -> Result<Self, LibraryError> {
        let conn = Connection::open(path)?;
        prepare(&conn)?;
        Ok(Self { conn: Mutex::new(conn) })
    }

    /// Adds a book, or returns the existing one with the same URI.
    pub fn add_book(&self, title: String, author: Option<String>, uri: String, duration_secs: f64) -> Result<Book, LibraryError> {
        let c = self.conn();
        let file = AudioFile { uri: uri.clone(), title: title.clone(), duration_secs, chapters: vec![] };
        crate::backup::reunite(&c, &title, std::slice::from_ref(&file), false)?;
        c.execute(
            "INSERT OR IGNORE INTO books (title, author, uri, duration) VALUES (?1, ?2, ?3, ?4)",
            params![title, author, uri, duration_secs],
        )?;
        Ok(c.query_row(&format!("SELECT {BOOK_COLS} FROM books WHERE uri = ?1"), [uri], row_to_book)?)
    }

    /// Adds a book streamed from a server, or returns the one already added for that item.
    pub fn add_remote_book(&self, account: String, item_id: String, title: String, author: Option<String>, duration_secs: f64) -> Result<Book, LibraryError> {
        let uri = format!("{account}:{item_id}");
        let c = self.conn();
        c.execute(
            "INSERT OR IGNORE INTO books (title, author, uri, duration, remote_item) VALUES (?1, ?2, ?3, ?4, ?5)",
            params![title, author, uri, duration_secs, item_id],
        )?;
        Ok(c.query_row(&format!("SELECT {BOOK_COLS} FROM books WHERE uri = ?1"), [uri], row_to_book)?)
    }

    /// Forgets unsent progress, for an account that was signed out.
    pub fn clear_pending_sync(&self, account: String) -> Result<(), LibraryError> {
        self.conn().execute(
            "UPDATE books SET sync_pending = 0, last_synced_at = NULL WHERE remote_item IS NOT NULL AND uri LIKE ?1",
            [format!("{account}:%")],
        )?;
        Ok(())
    }

    /// All books, most recently played first, then by title.
    pub fn books(&self) -> Result<Vec<Book>, LibraryError> {
        let c = self.conn();
        let mut s = c.prepare(&format!(
            "SELECT {BOOK_COLS} FROM books WHERE {ONLY_BOOKS} ORDER BY last_played_at IS NULL, last_played_at DESC, title COLLATE NOCASE"
        ))?;
        let rows = s.query_map([], row_to_book)?.collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    }

    /// The book or episode that goes on when the person just presses play.
    pub fn last_book(&self) -> Result<Option<Book>, LibraryError> {
        let sql = format!("SELECT {BOOK_COLS} FROM books WHERE last_played_at IS NOT NULL AND NOT finished ORDER BY last_played_at DESC, title COLLATE NOCASE LIMIT 1");
        Ok(self.conn().query_row(&sql, [], row_to_book).optional()?)
    }

    pub fn book(&self, id: i64) -> Result<Option<Book>, LibraryError> {
        let c = self.conn();
        let mut s = c.prepare(&format!("SELECT {BOOK_COLS} FROM books WHERE id = ?1"))?;
        let mut it = s.query_map([id], row_to_book)?;
        Ok(it.next().transpose()?)
    }

    /// Saves the playback position; marks the book finished within 1 s of the end.
    pub fn save_position(&self, id: i64, position_secs: f64, duration_secs: f64, now_epoch: i64) -> Result<(), LibraryError> {
        // Without a duration (0), the one already saved decides: a book left at its end stays finished.
        self.conn().execute(
            "UPDATE books SET position = ?2,
               duration = CASE WHEN ?3 > 0 THEN ?3 ELSE duration END,
               finished = CASE WHEN ?3 > 0 THEN ?2 >= ?3 - 1 ELSE duration > 0 AND ?2 >= duration - 1 END,
               last_played_at = ?4, sync_pending = remote_item IS NOT NULL
             WHERE id = ?1",
            params![id, position_secs, duration_secs, now_epoch],
        )?;
        Ok(())
    }

    pub fn set_speed(&self, id: i64, speed: f32) -> Result<(), LibraryError> {
        self.conn().execute("UPDATE books SET speed = ?2 WHERE id = ?1", params![id, speed])?;
        Ok(())
    }

    pub fn delete_book(&self, id: i64) -> Result<(), LibraryError> {
        self.conn().execute("DELETE FROM books WHERE id = ?1", [id])?;
        Ok(())
    }

    pub fn add_bookmark(&self, book_id: i64, time_secs: f64, note: Option<String>) -> Result<Bookmark, LibraryError> {
        let c = self.conn();
        c.execute("INSERT INTO bookmarks (book_id, time, note) VALUES (?1, ?2, ?3)", params![book_id, time_secs, note])?;
        Ok(Bookmark { id: c.last_insert_rowid(), book_id, time_secs, note, kind: BookmarkKind::User })
    }

    /// Keeps the place before a jump or a sleep timer, replacing the last one of its kind.
    pub fn set_auto_bookmark(&self, book_id: i64, time_secs: f64, kind: BookmarkKind) -> Result<(), LibraryError> {
        let mut c = self.conn();
        let tx = c.transaction()?;
        tx.execute("DELETE FROM bookmarks WHERE book_id = ?1 AND kind = ?2 AND kind <> 0", params![book_id, kind as i64])?;
        // A book removed while it plays takes no more bookmarks.
        tx.execute(
            "INSERT INTO bookmarks (book_id, time, kind) SELECT id, ?2, ?3 FROM books WHERE id = ?1",
            params![book_id, time_secs, kind as i64],
        )?;
        tx.commit()?;
        Ok(())
    }

    pub fn set_bookmark_note(&self, id: i64, note: Option<String>) -> Result<(), LibraryError> {
        self.conn().execute("UPDATE bookmarks SET note = ?2 WHERE id = ?1", params![id, note])?;
        Ok(())
    }

    pub fn delete_bookmark(&self, id: i64) -> Result<(), LibraryError> {
        self.conn().execute("DELETE FROM bookmarks WHERE id = ?1", [id])?;
        Ok(())
    }

    pub fn bookmarks(&self, book_id: i64) -> Result<Vec<Bookmark>, LibraryError> {
        let c = self.conn();
        let mut s = c.prepare("SELECT id, book_id, time, note, kind FROM bookmarks WHERE book_id = ?1 ORDER BY time")?;
        let rows = s
            .query_map([book_id], |r| {
                let kind = match r.get::<_, i64>(4)? {
                    1 => BookmarkKind::Skip,
                    2 => BookmarkKind::Sleep,
                    _ => BookmarkKind::User,
                };
                Ok(Bookmark { id: r.get(0)?, book_id: r.get(1)?, time_secs: r.get(2)?, note: r.get(3)?, kind })
            })?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    }
}

impl BookLibrary {
    /// A panic while the library was in use must not lock it for good: SQLite rolled back whatever was
    /// half done, so the connection is fine to use again.
    pub(crate) fn conn(&self) -> MutexGuard<'_, Connection> {
        self.conn.lock().unwrap_or_else(|stuck| stuck.into_inner())
    }

    /// Marks `sent` as known to the server at `now`, unless the book has moved on since it was read.
    pub(crate) fn mark_synced(&self, sent: &Book, now: i64) -> Result<(), LibraryError> {
        let c = self.conn();
        c.execute("UPDATE books SET last_synced_at = ?2 WHERE id = ?1", params![sent.id, now])?;
        c.execute(
            "UPDATE books SET sync_pending = 0 WHERE id = ?1 AND position = ?2 AND last_played_at IS ?3",
            params![sent.id, sent.position_secs, sent.last_played_at],
        )?;
        Ok(())
    }

    /// Takes the server's progress, unless the book was played here since `seen` was read.
    pub(crate) fn apply_remote(&self, seen: &Book, position_secs: f64, finished: bool, played_at: i64, now: i64) -> Result<(), LibraryError> {
        self.conn().execute(
            "UPDATE books SET position = ?2, finished = ?3, last_played_at = ?4, sync_pending = 0, last_synced_at = ?6
             WHERE id = ?1 AND last_played_at IS ?5",
            params![seen.id, position_secs, finished as i64, played_at, seen.last_played_at, now],
        )?;
        Ok(())
    }
}

/// Where playback should resume: a finished book starts over, others rewind a little (smart rewind).
#[uniffi::export]
pub fn resume_position(book: &Book, rewind_secs: f64) -> f64 {
    if book.finished { 0.0 } else { (book.position_secs - rewind_secs).max(0.0) }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn works_again_after_a_panic_while_in_use() {
        let lib = std::sync::Arc::new(BookLibrary::open(":memory:".into()).unwrap());
        let b = lib.add_book("Dune".into(), None, "content:a".into(), 100.0).unwrap();
        let held = lib.clone();
        let broke = std::thread::spawn(move || {
            let _c = held.conn();
            panic!("on purpose");
        })
        .join();
        assert!(broke.is_err());
        lib.save_position(b.id, 42.0, 100.0, 1).unwrap();
        assert_eq!(lib.book(b.id).unwrap().unwrap().position_secs, 42.0);
    }

    #[test]
    fn add_list_save() {
        let lib = BookLibrary::open(":memory:".into()).unwrap();
        let a = lib.add_book("A".into(), None, "u1".into(), 100.0).unwrap();
        let again = lib.add_book("A".into(), None, "u1".into(), 100.0).unwrap();
        assert_eq!(a.id, again.id);
        lib.add_book("B".into(), None, "u2".into(), 50.0).unwrap();
        lib.save_position(a.id, 99.5, 100.0, 1).unwrap();
        let books = lib.books().unwrap();
        assert_eq!(books[0].title, "A");
        assert!(books[0].finished);
        lib.save_position(a.id, 100.0, 0.0, 2).unwrap();
        assert!(lib.book(a.id).unwrap().unwrap().finished);
        assert_eq!(resume_position(&books[0], 5.0), 0.0);
        lib.add_bookmark(a.id, 12.0, Some("x".into())).unwrap();
        lib.set_auto_bookmark(a.id, 20.0, BookmarkKind::Skip).unwrap();
        lib.set_auto_bookmark(a.id, 5.0, BookmarkKind::Skip).unwrap();
        let marks = lib.bookmarks(a.id).unwrap();
        assert_eq!(marks.iter().map(|m| (m.time_secs, m.kind)).collect::<Vec<_>>(), [(5.0, BookmarkKind::Skip), (12.0, BookmarkKind::User)]);
        lib.delete_book(a.id).unwrap();
        assert_eq!(lib.books().unwrap().len(), 1);
    }

    #[test]
    fn upgrades_a_database_from_before_audiobookshelf() {
        let path = std::env::temp_dir().join(format!("talewind-migrate-{}.db", std::process::id()));
        let _ = std::fs::remove_file(&path);
        {
            let c = Connection::open(&path).unwrap();
            c.execute_batch(SCHEMA).unwrap();
            c.execute("INSERT INTO books (title, uri, position) VALUES ('Old', 'u', 42)", []).unwrap();
        }
        for _ in 0..2 {
            let lib = BookLibrary::open(path.to_str().unwrap().into()).unwrap();
            let b = &lib.books().unwrap()[0];
            assert_eq!((b.position_secs, b.remote_item.clone(), b.sync_pending), (42.0, None, false));
        }
        std::fs::remove_file(&path).unwrap();
    }

    #[test]
    fn servers_of_one_kind_keep_their_books_apart() {
        let lib = BookLibrary::open(":memory:".into()).unwrap();
        let add = |account: &str| lib.add_remote_book(account.into(), "m:1".into(), "R".into(), None, 100.0).unwrap();
        let (first, second) = (add("plex"), add("plex-1f"));
        assert_ne!(first.id, second.id);
        assert_eq!((second.server, second.account.as_deref(), second.remote_item.as_deref()), (Some(ServerKind::Plex), Some("plex-1f"), Some("m:1")));
        for b in [&first, &second] {
            lib.save_position(b.id, 5.0, 100.0, 1).unwrap();
        }
        lib.clear_pending_sync("plex".into()).unwrap();
        assert!(!lib.book(first.id).unwrap().unwrap().sync_pending);
        assert!(lib.book(second.id).unwrap().unwrap().sync_pending);
    }

    #[test]
    fn only_server_books_wait_for_sync() {
        let lib = BookLibrary::open(":memory:".into()).unwrap();
        let local = lib.add_book("L".into(), None, "u".into(), 100.0).unwrap();
        let remote = lib.add_remote_book("abs".into(), "item".into(), "R".into(), None, 100.0).unwrap();
        assert_eq!(lib.add_remote_book("abs".into(), "item".into(), "R".into(), None, 100.0).unwrap().id, remote.id);
        lib.save_position(local.id, 5.0, 100.0, 1).unwrap();
        lib.save_position(remote.id, 5.0, 100.0, 1).unwrap();
        assert!(!lib.book(local.id).unwrap().unwrap().sync_pending);
        let sent = lib.book(remote.id).unwrap().unwrap();
        assert!(sent.sync_pending);
        // Played on while the push was in flight: still waiting.
        lib.save_position(remote.id, 15.0, 100.0, 11).unwrap();
        lib.mark_synced(&sent, 20).unwrap();
        lib.apply_remote(&sent, 1.0, false, 99, 99).unwrap();
        let now = lib.book(remote.id).unwrap().unwrap();
        assert!(now.sync_pending);
        assert_eq!((now.position_secs, now.last_synced_at, now.server), (15.0, Some(20), Some(ServerKind::Audiobookshelf)));
    }
}
