//! Which places in a book were sent to its server.
//!
//! On a bad connection a request that seemed lost can still arrive minutes later, after a newer one, and the
//! server then goes back to the older place.  Knowing what was sent tells that apart from listening elsewhere.

use crate::library::{BookLibrary, LibraryError};
use rusqlite::{params, Connection};

/// Seconds to remember a place for.  Nothing arrives later than that.
const KEEP: i64 = 7 * 24 * 3600;

pub(crate) fn prepare(c: &Connection) -> rusqlite::Result<()> {
    c.execute_batch(
        "CREATE TABLE IF NOT EXISTS sent_places (
           book_id INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE,
           played_at INTEGER NOT NULL,
           PRIMARY KEY (book_id, played_at)
         ) WITHOUT ROWID;",
    )
}

impl BookLibrary {
    /// Call before sending, because a request without an answer is the one that can arrive late.
    pub(crate) fn note_sending(&self, book: i64, played_at: i64) -> Result<(), LibraryError> {
        let c = self.conn();
        c.execute("DELETE FROM sent_places WHERE book_id = ?1 AND played_at < ?2", params![book, played_at - KEEP])?;
        c.execute("INSERT OR IGNORE INTO sent_places (book_id, played_at) VALUES (?1, ?2)", params![book, played_at])?;
        Ok(())
    }

    pub(crate) fn was_sent(&self, book: i64, played_at: i64) -> Result<bool, LibraryError> {
        Ok(self.conn().query_row("SELECT EXISTS (SELECT 1 FROM sent_places WHERE book_id = ?1 AND played_at = ?2)", params![book, played_at], |r| r.get(0))?)
    }
}
