//! Listening history: when each book played and where it was, to find the way back to where you fell asleep.

use crate::library::{BookLibrary, LibraryError};
use rusqlite::{params, Connection, OptionalExtension};

/// Short stretches of listening. One is never longer than [`MARK_EVERY`], so its start is a place to
/// jump back to. The time stays when its book is removed.
pub(crate) const SCHEMA: &str = "
CREATE TABLE IF NOT EXISTS listening (
  id INTEGER PRIMARY KEY,
  book_id INTEGER REFERENCES books(id) ON DELETE SET NULL,
  started_at INTEGER NOT NULL,
  ended_at INTEGER NOT NULL,
  from_secs REAL NOT NULL,
  to_secs REAL NOT NULL
);
CREATE INDEX IF NOT EXISTS listening_by_book ON listening(book_id, started_at);
";

/// Seconds of listening between two places in a session.
const MARK_EVERY: i64 = 300;
/// The app reports more often than this while a book plays, so a longer silence wasn't listening.
const LONGEST_REPORT_GAP: i64 = 60;
/// A pause up to this long stays within one session,
const LONGEST_PAUSE: i64 = 600;
/// and so does a jump up to this far, such as a skip or the step back after a pause.
const FARTHEST_SKIP: f64 = 120.0;
/// Less than this was only a look into the book.
const SHORTEST_SESSION: i64 = 30;

/// Where a book was at some moment.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ListeningMark {
    /// Seconds since 1970.
    pub at: i64,
    pub position_secs: f64,
}

/// One sitting with a book. The marks run from its start to its end, about five minutes apart.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ListeningSession {
    pub marks: Vec<ListeningMark>,
}

struct Stretch {
    started_at: i64,
    ended_at: i64,
    from: f64,
    to: f64,
}

fn sessions(stretches: &[Stretch]) -> Vec<ListeningSession> {
    let mut groups: Vec<Vec<&Stretch>> = Vec::new();
    // A stretch without any time is only where playing started or landed.
    for s in stretches.iter().filter(|s| s.ended_at > s.started_at) {
        match groups.last_mut() {
            Some(g) if g.last().is_some_and(|l| goes_on(l, s)) => g.push(s),
            _ => groups.push(vec![s]),
        }
    }
    groups
        .iter()
        .filter(|g| g.iter().map(|s| s.ended_at - s.started_at).sum::<i64>() >= SHORTEST_SESSION)
        .map(|g| {
            let mut marks: Vec<ListeningMark> = Vec::new();
            for s in g {
                // Skipping about makes many short stretches, which would bury the useful places.
                if marks.last().is_none_or(|m| s.started_at - m.at >= MARK_EVERY) {
                    marks.push(ListeningMark { at: s.started_at, position_secs: s.from });
                }
            }
            let end = g[g.len() - 1];
            marks.push(ListeningMark { at: end.ended_at, position_secs: end.to });
            ListeningSession { marks }
        })
        .collect()
}

fn goes_on(last: &Stretch, next: &Stretch) -> bool {
    (0..=LONGEST_PAUSE).contains(&(next.started_at - last.ended_at)) && (next.from - last.to).abs() <= FARTHEST_SKIP
}

/// Joining or splitting books moves what was heard along, like the bookmarks.
pub(crate) fn move_to_joined(c: &Connection, part: i64, joined: i64, offset: f64) -> rusqlite::Result<()> {
    c.execute(
        "UPDATE listening SET book_id = ?2, from_secs = from_secs + ?3, to_secs = to_secs + ?3 WHERE book_id = ?1",
        params![part, joined, offset],
    )?;
    Ok(())
}

pub(crate) fn move_to_part(c: &Connection, joined: i64, part: i64, start: f64, end: f64, is_last: bool) -> rusqlite::Result<()> {
    c.execute(
        "UPDATE listening SET book_id = ?2, from_secs = MAX(from_secs - ?3, 0), to_secs = MAX(MIN(to_secs, ?4) - ?3, 0)
         WHERE book_id = ?1 AND (from_secs < ?4 OR ?5)",
        params![joined, part, start, end, is_last],
    )?;
    Ok(())
}

#[uniffi::export]
impl BookLibrary {
    /// Notes that a book plays at `position_secs` now. `fresh` means it has just started or jumped
    /// there; otherwise it has played on since the last note.
    pub fn note_listening(&self, book_id: i64, position_secs: f64, now_epoch: i64, fresh: bool) -> Result<(), LibraryError> {
        let c = self.conn();
        let last = c
            .query_row(
                "SELECT id, started_at, ended_at, to_secs FROM listening WHERE book_id = ?1 ORDER BY id DESC LIMIT 1",
                [book_id],
                |r| Ok((r.get::<_, i64>(0)?, r.get::<_, i64>(1)?, r.get::<_, i64>(2)?, r.get::<_, f64>(3)?)),
            )
            .optional()?;
        let (mut from_time, mut from) = (now_epoch, position_secs);
        if let Some((id, started_at, ended_at, to)) = last {
            if !fresh && (0..=LONGEST_REPORT_GAP).contains(&(now_epoch - ended_at)) && position_secs >= to {
                if now_epoch - started_at <= MARK_EVERY {
                    c.execute("UPDATE listening SET ended_at = ?2, to_secs = ?3 WHERE id = ?1", params![id, now_epoch, position_secs])?;
                    return Ok(());
                }
                (from_time, from) = (ended_at, to);
            }
        }
        // A book removed while it plays gets no more history.
        c.execute(
            "INSERT INTO listening (book_id, started_at, ended_at, from_secs, to_secs) SELECT id, ?2, ?3, ?4, ?5 FROM books WHERE id = ?1",
            params![book_id, from_time, now_epoch, from, position_secs],
        )?;
        Ok(())
    }

    /// The latest `limit` sittings with a book, newest first.
    pub fn listening_history(&self, book_id: i64, limit: u32) -> Result<Vec<ListeningSession>, LibraryError> {
        let c = self.conn();
        let mut s = c.prepare("SELECT started_at, ended_at, from_secs, to_secs FROM listening WHERE book_id = ?1 ORDER BY id")?;
        let stretches = s
            .query_map([book_id], |r| Ok(Stretch { started_at: r.get(0)?, ended_at: r.get(1)?, from: r.get(2)?, to: r.get(3)? }))?
            .collect::<Result<Vec<_>, _>>()?;
        let mut all = sessions(&stretches);
        all.reverse();
        all.truncate(limit as usize);
        Ok(all)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn lib() -> (BookLibrary, i64) {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let id = l.add_book("A".into(), None, "a".into(), 36_000.0).unwrap().id;
        (l, id)
    }

    /// Plays for `secs` at normal speed, reporting every 10 seconds like the app.
    fn play(l: &BookLibrary, id: i64, at: i64, from: f64, secs: i64) {
        l.note_listening(id, from, at, true).unwrap();
        for t in (10..=secs).step_by(10) {
            l.note_listening(id, from + t as f64, at + t, false).unwrap();
        }
    }

    fn marks(l: &BookLibrary, id: i64) -> Vec<Vec<(i64, f64)>> {
        l.listening_history(id, 50).unwrap().iter().map(|s| s.marks.iter().map(|m| (m.at, m.position_secs)).collect()).collect()
    }

    #[test]
    fn marks_every_five_minutes() {
        let (l, id) = lib();
        play(&l, id, 1000, 50.0, 720);
        assert_eq!(marks(&l, id), [[(1000, 50.0), (1300, 350.0), (1600, 650.0), (1720, 770.0)]]);
    }

    #[test]
    fn short_pauses_and_skips_stay_in_one_session() {
        let (l, id) = lib();
        play(&l, id, 1000, 0.0, 100);
        play(&l, id, 1200, 95.0, 100); // paused, and stepped back
        play(&l, id, 1300, 225.0, 100); // skipped 30 seconds
        assert_eq!(marks(&l, id), [[(1000, 0.0), (1300, 225.0), (1400, 325.0)]]);
    }

    #[test]
    fn long_pauses_and_far_jumps_start_a_session() {
        let (l, id) = lib();
        play(&l, id, 1000, 0.0, 60);
        play(&l, id, 1060, 5000.0, 60);
        play(&l, id, 9000, 5060.0, 60);
        let starts: Vec<_> = marks(&l, id).iter().map(|s| s[0]).collect();
        assert_eq!(starts, [(9000, 5060.0), (1060, 5000.0), (1000, 0.0)]);
        assert_eq!(l.listening_history(id, 2).unwrap().len(), 2);
    }

    #[test]
    fn leaves_out_a_look_into_the_book() {
        let (l, id) = lib();
        play(&l, id, 1000, 0.0, 20);
        assert!(marks(&l, id).is_empty());
    }

    #[test]
    fn silence_isnt_listening() {
        let (l, id) = lib();
        play(&l, id, 1000, 0.0, 60);
        // The app was stopped without a last note, and the clock was set back once.
        l.note_listening(id, 60.0, 5000, false).unwrap();
        l.note_listening(id, 70.0, 5010, false).unwrap();
        l.note_listening(id, 80.0, 100, false).unwrap();
        assert_eq!(marks(&l, id), [[(1000, 0.0), (1060, 60.0)]]);
    }

    #[test]
    fn goes_with_its_book() {
        let (l, id) = lib();
        play(&l, id, 1000, 0.0, 60);
        l.delete_book(id).unwrap();
        l.note_listening(id, 70.0, 1070, false).unwrap();
        assert!(marks(&l, id).is_empty());
        let kept: i64 = l.conn().query_row("SELECT SUM(ended_at - started_at) FROM listening WHERE book_id IS NULL", [], |r| r.get(0)).unwrap();
        assert_eq!(kept, 60);
    }

    #[test]
    fn follows_joined_and_split_books() {
        let (l, a) = lib();
        let b = l.add_book("B".into(), None, "b".into(), 1000.0).unwrap().id;
        play(&l, b, 1000, 100.0, 60);
        move_to_joined(&l.conn(), b, a, 500.0).unwrap();
        assert_eq!(marks(&l, a), [[(1000, 600.0), (1060, 660.0)]]);
        move_to_part(&l.conn(), a, b, 500.0, 1500.0, true).unwrap();
        assert_eq!(marks(&l, b), [[(1000, 100.0), (1060, 160.0)]]);
    }
}
