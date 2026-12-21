//! Local library: books stored in SQLite, with saved positions and bookmarks.

use rusqlite::{params, Connection};
use std::sync::Mutex;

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
";

fn row_to_book(r: &rusqlite::Row) -> rusqlite::Result<Book> {
    Ok(Book {
        id: r.get(0)?,
        title: r.get(1)?,
        author: r.get(2)?,
        uri: r.get(3)?,
        duration_secs: r.get(4)?,
        position_secs: r.get(5)?,
        speed: r.get(6)?,
        finished: r.get::<_, i64>(7)? != 0,
        last_played_at: r.get(8)?,
    })
}

const BOOK_COLS: &str = "id, title, author, uri, duration, position, speed, finished, last_played_at";

#[uniffi::export]
impl BookLibrary {
    /// Opens (or creates) the library database at `path`. Use ":memory:" for tests.
    #[uniffi::constructor]
    pub fn open(path: String) -> Result<Self, LibraryError> {
        let conn = Connection::open(path)?;
        conn.execute_batch(SCHEMA)?;
        Ok(Self { conn: Mutex::new(conn) })
    }

    /// Adds a book, or returns the existing one with the same URI.
    pub fn add_book(&self, title: String, author: Option<String>, uri: String, duration_secs: f64) -> Result<Book, LibraryError> {
        let c = self.conn.lock().unwrap();
        c.execute(
            "INSERT OR IGNORE INTO books (title, author, uri, duration) VALUES (?1, ?2, ?3, ?4)",
            params![title, author, uri, duration_secs],
        )?;
        Ok(c.query_row(&format!("SELECT {BOOK_COLS} FROM books WHERE uri = ?1"), [uri], row_to_book)?)
    }

    /// All books, most recently played first, then by title.
    pub fn books(&self) -> Result<Vec<Book>, LibraryError> {
        let c = self.conn.lock().unwrap();
        let mut s = c.prepare(&format!(
            "SELECT {BOOK_COLS} FROM books ORDER BY last_played_at IS NULL, last_played_at DESC, title COLLATE NOCASE"
        ))?;
        let rows = s.query_map([], row_to_book)?.collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    }

    pub fn book(&self, id: i64) -> Result<Option<Book>, LibraryError> {
        let c = self.conn.lock().unwrap();
        let mut s = c.prepare(&format!("SELECT {BOOK_COLS} FROM books WHERE id = ?1"))?;
        let mut it = s.query_map([id], row_to_book)?;
        Ok(it.next().transpose()?)
    }

    /// Saves the playback position; marks the book finished within 1 s of the end.
    pub fn save_position(&self, id: i64, position_secs: f64, duration_secs: f64, now_epoch: i64) -> Result<(), LibraryError> {
        let finished = duration_secs > 0.0 && position_secs >= duration_secs - 1.0;
        self.conn.lock().unwrap().execute(
            "UPDATE books SET position = ?2, duration = CASE WHEN ?3 > 0 THEN ?3 ELSE duration END, finished = ?4, last_played_at = ?5 WHERE id = ?1",
            params![id, position_secs, duration_secs, finished as i64, now_epoch],
        )?;
        Ok(())
    }

    pub fn set_speed(&self, id: i64, speed: f32) -> Result<(), LibraryError> {
        self.conn.lock().unwrap().execute("UPDATE books SET speed = ?2 WHERE id = ?1", params![id, speed])?;
        Ok(())
    }

    pub fn delete_book(&self, id: i64) -> Result<(), LibraryError> {
        self.conn.lock().unwrap().execute("DELETE FROM books WHERE id = ?1", [id])?;
        Ok(())
    }

    pub fn add_bookmark(&self, book_id: i64, time_secs: f64, note: Option<String>) -> Result<Bookmark, LibraryError> {
        let c = self.conn.lock().unwrap();
        c.execute("INSERT INTO bookmarks (book_id, time, note) VALUES (?1, ?2, ?3)", params![book_id, time_secs, note])?;
        Ok(Bookmark { id: c.last_insert_rowid(), book_id, time_secs, note })
    }

    pub fn bookmarks(&self, book_id: i64) -> Result<Vec<Bookmark>, LibraryError> {
        let c = self.conn.lock().unwrap();
        let mut s = c.prepare("SELECT id, book_id, time, note FROM bookmarks WHERE book_id = ?1 ORDER BY time")?;
        let rows = s
            .query_map([book_id], |r| Ok(Bookmark { id: r.get(0)?, book_id: r.get(1)?, time_secs: r.get(2)?, note: r.get(3)? }))?
            .collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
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
        assert_eq!(resume_position(&books[0], 5.0), 0.0);
        lib.add_bookmark(a.id, 12.0, Some("x".into())).unwrap();
        assert_eq!(lib.bookmarks(a.id).unwrap().len(), 1);
        lib.delete_book(a.id).unwrap();
        assert_eq!(lib.books().unwrap().len(), 1);
    }
}
