//! Listening stats, added up from the listening history.  The app says when days and months begin,
//! as that depends on the time zone.

use crate::library::{BookLibrary, LibraryError};
use std::collections::HashMap;

/// A day with less than this doesn't count as a day of listening.
const SHORTEST_DAY: i64 = 60;

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct BookTime {
    /// None for all the books that have been removed, together.
    pub book_id: Option<i64>,
    pub title: Option<String>,
    pub secs: i64,
}

/// The time spent on one type of book.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct GenreTime {
    /// None when it isn't known.
    pub genre: Option<String>,
    pub secs: i64,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ListeningTime {
    /// Seconds of listening in each period.
    pub periods: Vec<i64>,
    /// The time of each book in all the periods together, longest first.
    pub books: Vec<BookTime>,
    /// The same by type of book, longest first, with the unknown ones last.
    pub genres: Vec<GenreTime>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ListeningStreaks {
    /// Days in a row up to today.  Today doesn't break it while there's still time to listen.
    pub now: u32,
    pub longest: u32,
}

/// Adds the part of a stretch that falls in each period.  Returns the seconds added.
fn share(bounds: &[i64], periods: &mut [i64], from: i64, to: i64) -> i64 {
    let mut added = 0;
    let first = bounds.partition_point(|b| *b <= from).saturating_sub(1);
    for (i, secs) in periods.iter_mut().enumerate().skip(first) {
        if bounds[i] >= to {
            break;
        }
        let part = (to.min(bounds[i + 1]) - from.max(bounds[i])).max(0);
        *secs += part;
        added += part;
    }
    added
}

#[uniffi::export]
impl BookLibrary {
    /// When listening was first noted.
    pub fn first_listened_at(&self) -> Result<Option<i64>, LibraryError> {
        Ok(self.conn().query_row("SELECT MIN(started_at) FROM listening WHERE ended_at > started_at", [], |r| r.get(0))?)
    }

    /// Time spent listening, whatever the speed.  Each period runs from one of `bounds` to the next,
    /// in seconds since 1970.
    pub fn listening_time(&self, bounds: Vec<i64>) -> Result<ListeningTime, LibraryError> {
        let mut periods = vec![0; bounds.len().saturating_sub(1)];
        let (Some(start), Some(end)) = (bounds.first(), bounds.last()) else { return Ok(ListeningTime { periods, books: Vec::new(), genres: Vec::new() }) };
        let c = self.conn();
        let mut s = c.prepare(
            "SELECT l.book_id, b.title, l.started_at, l.ended_at, COALESCE(b.genre, l.genre) FROM listening l LEFT JOIN books b ON b.id = l.book_id
             WHERE l.ended_at > ?1 AND l.started_at < ?2 AND l.ended_at > l.started_at",
        )?;
        let mut books: HashMap<Option<i64>, BookTime> = HashMap::new();
        let mut genres: HashMap<Option<String>, i64> = HashMap::new();
        let mut rows = s.query([start, end])?;
        while let Some(r) = rows.next()? {
            let book_id = r.get(0)?;
            let title = r.get(1)?;
            let secs = share(&bounds, &mut periods, r.get(2)?, r.get(3)?);
            books.entry(book_id).or_insert(BookTime { book_id, title, secs: 0 }).secs += secs;
            *genres.entry(r.get(4)?).or_default() += secs;
        }
        let mut books: Vec<_> = books.into_values().collect();
        books.sort_by(|a, b| b.secs.cmp(&a.secs).then_with(|| a.title.cmp(&b.title)));
        let mut genres: Vec<_> = genres.into_iter().map(|(genre, secs)| GenreTime { genre, secs }).collect();
        genres.sort_by(|a, b| (a.genre.is_none(), b.secs, &a.genre).cmp(&(b.genre.is_none(), a.secs, &b.genre)));
        Ok(ListeningTime { periods, books, genres })
    }

    /// `days` holds the start of each day from the first one with listening, today, and tomorrow.
    pub fn listening_streaks(&self, days: Vec<i64>) -> Result<ListeningStreaks, LibraryError> {
        let secs = self.listening_time(days)?.periods;
        let (mut run, mut longest, mut before_today) = (0, 0, 0);
        for s in secs {
            before_today = run;
            run = if s >= SHORTEST_DAY { run + 1 } else { 0 };
            longest = longest.max(run);
        }
        Ok(ListeningStreaks { now: if run > 0 { run } else { before_today }, longest })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const DAY: i64 = 86_400;

    fn heard(l: &BookLibrary, book: i64, from: i64, secs: i64) {
        l.conn()
            .execute("INSERT INTO listening (book_id, started_at, ended_at, from_secs, to_secs) VALUES (?1, ?2, ?3, 0, 1)", [book, from, from + secs])
            .unwrap();
    }

    fn lib() -> (BookLibrary, i64, i64) {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let a = l.add_book("A".into(), None, "a".into(), 1000.0).unwrap().id;
        let b = l.add_book("B".into(), None, "b".into(), 1000.0).unwrap().id;
        (l, a, b)
    }

    #[test]
    fn adds_up_days_and_books() {
        let (l, a, b) = lib();
        assert_eq!(l.first_listened_at().unwrap(), None);
        heard(&l, a, DAY - 500, 100); // before the first period
        heard(&l, a, 2 * DAY - 100, 300); // over midnight
        heard(&l, b, 2 * DAY + 1000, 250);
        heard(&l, b, 3 * DAY - 40, 100); // goes on after the last period
        let t = l.listening_time(vec![DAY, 2 * DAY, 3 * DAY]).unwrap();
        assert_eq!(t.periods, [100, 490]);
        let books: Vec<_> = t.books.iter().map(|b| (b.title.as_deref(), b.secs)).collect();
        assert_eq!(books, [(Some("A"), 300), (Some("B"), 290)]);
        assert_eq!(l.first_listened_at().unwrap(), Some(DAY - 500));
        assert_eq!(l.listening_time(vec![]).unwrap().periods, Vec::<i64>::new());
    }

    #[test]
    fn removed_books_count_together() {
        let (l, a, b) = lib();
        heard(&l, a, 10, 100);
        heard(&l, b, 200, 100);
        l.delete_book(a).unwrap();
        l.delete_book(b).unwrap();
        assert_eq!(l.listening_time(vec![0, DAY]).unwrap().books, [BookTime { book_id: None, title: None, secs: 200 }]);
    }

    #[test]
    fn counts_days_in_a_row() {
        let (l, a, _) = lib();
        let days = |n: i64| (0..=n).map(|d| d * DAY).collect::<Vec<_>>();
        let streaks = |n| l.listening_streaks(days(n)).map(|s| (s.now, s.longest)).unwrap();
        assert_eq!(streaks(3), (0, 0));
        for d in [0, 1, 2, 4, 5] {
            heard(&l, a, d * DAY + 50, 600);
        }
        heard(&l, a, 3 * DAY + 50, 30); // too short
        assert_eq!(streaks(6), (2, 3));
        assert_eq!(streaks(7), (2, 3)); // nothing yet today
        assert_eq!(streaks(8), (0, 3));
    }
}
