//! Skipping what every file of a book starts and ends with, such as a jingle or the publisher's name.

use crate::library::{BookLibrary, LibraryError};
use rusqlite::{params, Connection, OptionalExtension};

/// Seconds to leave out at the start and the end of each of the book's files.
#[derive(Debug, Clone, Copy, PartialEq, Default, uniffi::Record)]
pub struct Skips {
    pub start_secs: u32,
    pub end_secs: u32,
}

/// The part of a file that plays, from its start.
#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct Span {
    pub from_secs: f64,
    pub to_secs: f64,
}

pub(crate) fn prepare(c: &Connection) -> rusqlite::Result<()> {
    c.execute_batch(
        "CREATE TABLE IF NOT EXISTS book_skips (
           book_id INTEGER PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE,
           start INTEGER NOT NULL,
           end INTEGER NOT NULL
         );",
    )
}

/// Books that are joined or split keep skipping.
pub(crate) fn copy_to(c: &Connection, from: i64, to: i64) -> rusqlite::Result<()> {
    c.execute("INSERT OR IGNORE INTO book_skips SELECT ?2, start, end FROM book_skips WHERE book_id = ?1", [from, to])?;
    Ok(())
}

/// What to play of a file.  A file that would lose half of itself or more plays whole: it's too short to have
/// the same start and end as the others.
#[uniffi::export]
pub fn span_to_play(duration_secs: f64, skips: Skips) -> Span {
    let (start, end) = (skips.start_secs as f64, skips.end_secs as f64);
    if start + end >= duration_secs / 2.0 {
        return Span { from_secs: 0.0, to_secs: duration_secs };
    }
    Span { from_secs: start, to_secs: duration_secs - end }
}

#[uniffi::export]
impl BookLibrary {
    pub fn skips(&self, book: i64) -> Result<Skips, LibraryError> {
        let found = self
            .conn()
            .query_row("SELECT start, end FROM book_skips WHERE book_id = ?1", [book], |r| Ok(Skips { start_secs: r.get(0)?, end_secs: r.get(1)? }))
            .optional()?;
        Ok(found.unwrap_or_default())
    }

    pub fn set_skips(&self, books: Vec<i64>, skips: Skips) -> Result<(), LibraryError> {
        let c = self.conn();
        for b in books {
            if skips == Skips::default() {
                c.execute("DELETE FROM book_skips WHERE book_id = ?1", [b])?;
            } else {
                c.execute("INSERT OR REPLACE INTO book_skips (book_id, start, end) VALUES (?1, ?2, ?3)", params![b, skips.start_secs, skips.end_secs])?;
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn leaves_out_both_ends_unless_the_file_is_short() {
        let s = Skips { start_secs: 20, end_secs: 10 };
        assert_eq!(span_to_play(600.0, s), Span { from_secs: 20.0, to_secs: 590.0 });
        assert_eq!(span_to_play(60.0, s), Span { from_secs: 0.0, to_secs: 60.0 });
        assert_eq!(span_to_play(600.0, Skips::default()), Span { from_secs: 0.0, to_secs: 600.0 });
    }

    #[test]
    fn each_book_has_its_own_and_joining_keeps_it() {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let ids: Vec<i64> = ["a", "b", "c"].iter().map(|n| l.add_book(n.to_string(), None, format!("u:{n}"), 100.0).unwrap().id).collect();
        let s = Skips { start_secs: 7, end_secs: 0 };
        l.set_skips(ids[..2].to_vec(), s).unwrap();
        assert_eq!((l.skips(ids[1]).unwrap(), l.skips(ids[2]).unwrap()), (s, Skips::default()));
        let whole = l.combine(&ids, "Whole".into()).unwrap().unwrap().id;
        assert_eq!(l.skips(whole).unwrap(), s);
        l.set_skips(vec![whole], Skips::default()).unwrap();
        assert_eq!(l.skips(whole).unwrap(), Skips::default());
    }
}
