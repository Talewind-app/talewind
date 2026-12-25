//! What encourages listening: types of books, books finished over time, and milestones.

use crate::library::{row_to_book, Book, BookLibrary, LibraryError, BOOK_COLS, ONLY_BOOKS};
use rusqlite::{params, Connection, OptionalExtension};

/// `books.genre_from`: where a book's genre comes from.
const NOT_LOOKED: i64 = 0;
const FROM_METADATA: i64 = 1;
/// The person chose it, or didn't want to.
const FROM_PERSON: i64 = 2;

/// A book heard for less than this isn't asked about.
const ASK_AFTER: i64 = 600;

/// Runs once the columns are there.  Finishing is noted by the database itself, as it happens in many places.
pub(crate) fn prepare(c: &Connection) -> rusqlite::Result<()> {
    if !c.query_row("SELECT EXISTS (SELECT 1 FROM pragma_table_info('listening') WHERE name = 'genre')", [], |r| r.get(0))? {
        c.execute_batch("ALTER TABLE listening ADD COLUMN genre TEXT")?;
    }
    if !c.query_row("SELECT EXISTS (SELECT 1 FROM sqlite_master WHERE name = 'finishes')", [], |r| r.get(0))? {
        // Books finished before this was kept count from when they were last played.
        c.execute_batch(
            "BEGIN;
             CREATE TABLE finishes (
               id INTEGER PRIMARY KEY,
               book_id INTEGER REFERENCES books(id) ON DELETE SET NULL,
               finished_at INTEGER NOT NULL
             );
             INSERT INTO finishes (book_id, finished_at) SELECT id, last_played_at FROM books WHERE finished AND last_played_at IS NOT NULL;
             COMMIT;",
        )?;
    }
    // Going back a little from the end and finishing again is still the same time.
    c.execute_batch(
        "DROP TRIGGER IF EXISTS book_finished;
         -- Episodes of podcasts aren't finished books.
         CREATE TRIGGER book_finished AFTER UPDATE OF finished ON books WHEN NEW.finished AND NOT OLD.finished AND NEW.uri NOT LIKE 'episode:%'
         BEGIN
           INSERT INTO finishes (book_id, finished_at)
             SELECT NEW.id, COALESCE(NEW.last_played_at, CAST(strftime('%s', 'now') AS INTEGER))
             WHERE NOT EXISTS (SELECT 1 FROM finishes WHERE book_id = NEW.id
               AND finished_at > COALESCE(NEW.last_played_at, CAST(strftime('%s', 'now') AS INTEGER)) - 86400);
         END;
         CREATE TRIGGER IF NOT EXISTS book_removed BEFORE DELETE ON books
         BEGIN UPDATE listening SET genre = OLD.genre WHERE book_id = OLD.id; END;",
    )
}

/// The parts of a joined book weren't books of their own.  The joined one takes the genre.
pub(crate) fn forget_part(c: &Connection, part: i64, joined: i64) -> rusqlite::Result<()> {
    c.execute("DELETE FROM finishes WHERE book_id = ?1", [part])?;
    c.execute(
        "UPDATE books SET (genre, genre_from) = (SELECT genre, genre_from FROM books WHERE id = ?1) WHERE id = ?2 AND genre IS NULL",
        [part, joined],
    )?;
    Ok(())
}

pub(crate) fn take_back_finish(c: &Connection, book: i64) -> rusqlite::Result<()> {
    c.execute("DELETE FROM finishes WHERE id = (SELECT MAX(id) FROM finishes WHERE book_id = ?1) AND EXISTS (SELECT 1 FROM books WHERE id = ?1 AND finished)", [book])?;
    Ok(())
}

/// The types to choose from, with words that tell them apart.  Earlier ones win.
const GENRES: [(&str, &[&str]); 21] = [
    ("LitRPG", &["litrpg", "gamelit", "progression fantasy"]),
    ("Fantasy", &["fantasy", "fairy tale"]),
    ("Science fiction", &["science fiction", "sci-fi", "scifi", "sf", "space opera", "dystopia"]),
    ("Horror", &["horror", "ghost"]),
    ("True crime", &["true crime"]),
    ("Mystery and thriller", &["mystery", "mysteries", "thriller", "crime", "suspense", "detective"]),
    ("Romance", &["romance", "love stories"]),
    ("Historical fiction", &["historical fiction", "historical novel"]),
    ("Children", &["children", "kids", "juvenile"]),
    ("Young adult", &["young adult", "teen", "ya"]),
    ("Biography and memoir", &["biograph", "autobiograph", "memoir"]),
    ("Religion and spirituality", &["religio", "spiritual", "christian", "faith"]),
    ("Self-help and health", &["self-help", "self help", "health", "wellness", "personal development", "psychology"]),
    ("Business", &["business", "money", "finance", "econom", "career"]),
    ("Science and technology", &["science", "technology", "engineering", "computer", "nature"]),
    ("History", &["history"]),
    ("Politics and society", &["politic", "social", "society"]),
    ("Humor", &["humor", "humour", "comedy"]),
    ("Classics", &["classic"]),
    ("Other nonfiction", &["nonfiction", "non-fiction", "non fiction"]),
    ("Other fiction", &["fiction", "literature", "novel", "action", "adventure", "western", "drama", "poetry"]),
];

fn has_word(text: &str, word: &str) -> bool {
    text.match_indices(word).any(|(i, _)| {
        let starts = !text[..i].ends_with(char::is_alphanumeric);
        // Short ones would be found inside other words.
        starts && (word.len() > 3 || !text[i + word.len()..].starts_with(char::is_alphanumeric))
    })
}

fn genres_in(tag: &str) -> Vec<&'static str> {
    let tag = tag.to_lowercase();
    // "Science fiction" isn't science, and neither it nor nonfiction is "fiction" alone.
    let mut rest = tag;
    let mut found = Vec::new();
    for (name, words) in GENRES {
        if words.iter().any(|w| has_word(&rest, w)) {
            found.push(name);
            for w in words {
                rest = rest.replace(w, " ");
            }
        }
    }
    found
}

/// The type of book that tags such as "Audiobook; Fantasy/Epic" stand for, if they say.  A tag with one
/// meaning tells more than one like "Science Fiction & Fantasy".
fn genre_of(tags: &[String]) -> Option<&'static str> {
    let found: Vec<Vec<&str>> = tags.iter().flat_map(|t| t.split(['/', ';', ',', '|', '>', '\0'])).map(genres_in).filter(|g| !g.is_empty()).collect();
    let rank = |g: &str| GENRES.iter().position(|(n, _)| *n == g);
    let clear = found.iter().filter(|g| g.len() == 1).map(|g| g[0]).min_by_key(|g| rank(g));
    match clear {
        // "Fiction" next to "Science Fiction & Fantasy" says less.
        Some(g) if !g.starts_with("Other") => Some(g),
        _ => found.iter().flatten().copied().min_by_key(|g| rank(g)),
    }
}

/// The types of books to choose from.
#[uniffi::export]
pub fn book_genres() -> Vec<String> {
    let mut all: Vec<String> = GENRES.iter().map(|(n, _)| n.to_string()).collect();
    all.sort_by_key(|n| (n.starts_with("Other"), n.clone()));
    all
}

#[derive(Debug, Clone, Copy, PartialEq, uniffi::Enum)]
pub enum MilestoneKind {
    Hours,
    DaysInARow,
    BooksFinished,
    TypesOfBooks,
}

/// How far someone has come with one kind of milestone.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Milestone {
    pub kind: MilestoneKind,
    pub now: u32,
    /// The highest one reached.
    pub reached: Option<u32>,
    pub next: Option<u32>,
}

#[uniffi::export]
impl BookLibrary {
    pub fn genre(&self, book: i64) -> Result<Option<String>, LibraryError> {
        Ok(self.conn().query_row("SELECT genre FROM books WHERE id = ?1", [book], |r| r.get(0)).optional()?.flatten())
    }

    /// The person's choice; None if they'd rather not say.  It stays, whatever the metadata says.
    pub fn set_genre(&self, books: &[i64], genre: Option<String>) -> Result<(), LibraryError> {
        let c = self.conn();
        for b in books {
            c.execute("UPDATE books SET genre = ?2, genre_from = ?3 WHERE id = ?1", params![b, genre, FROM_PERSON])?;
        }
        Ok(())
    }

    /// Takes the type of book from its file's or server's genre tags, which may say nothing useful.
    pub fn note_genre(&self, book: i64, tags: &[String]) -> Result<(), LibraryError> {
        self.conn().execute(
            "UPDATE books SET genre = COALESCE(?2, genre), genre_from = ?3 WHERE id = ?1 AND genre_from <> ?4",
            params![book, genre_of(tags), FROM_METADATA, FROM_PERSON],
        )?;
        Ok(())
    }

    /// Books whose tags haven't been read for their genre yet.
    pub fn books_without_look(&self) -> Result<Vec<Book>, LibraryError> {
        let c = self.conn();
        let mut s = c.prepare(&format!("SELECT {BOOK_COLS} FROM books WHERE genre_from = ?1 AND {ONLY_BOOKS} ORDER BY last_played_at DESC"))?;
        let books = s.query_map([NOT_LOOKED], row_to_book)?.collect::<Result<_, _>>()?;
        Ok(books)
    }

    /// The book to ask the person about: heard for a while, and nothing says what type it is.
    pub fn book_to_ask_about(&self) -> Result<Option<Book>, LibraryError> {
        let c = self.conn();
        let sql = format!(
            "SELECT {BOOK_COLS} FROM books WHERE genre IS NULL AND genre_from = ?1 AND {ONLY_BOOKS}
               AND (SELECT SUM(ended_at - started_at) FROM listening WHERE book_id = books.id) >= ?2
             ORDER BY last_played_at DESC LIMIT 1"
        );
        Ok(c.query_row(&sql, [FROM_METADATA, ASK_AFTER], row_to_book).optional()?)
    }

    /// How many times a book was finished in this time, in seconds since 1970.
    pub fn finished_between(&self, from: i64, to: i64) -> Result<u32, LibraryError> {
        Ok(self.conn().query_row("SELECT COUNT(*) FROM finishes WHERE finished_at >= ?1 AND finished_at < ?2", [from, to], |r| r.get(0))?)
    }

    /// `secs` is all the time listened, and `longest_run` the most days in a row.
    pub fn milestones(&self, secs: i64, longest_run: u32) -> Result<Vec<Milestone>, LibraryError> {
        let c = self.conn();
        let finished = c.query_row("SELECT COUNT(*) FROM finishes", [], |r| r.get(0))?;
        let types = c.query_row(
            "SELECT COUNT(DISTINCT COALESCE(b.genre, l.genre)) FROM listening l LEFT JOIN books b ON b.id = l.book_id WHERE l.ended_at > l.started_at",
            [],
            |r| r.get(0),
        )?;
        let of = |kind, now: u32, steps: &[u32]| Milestone {
            kind,
            now,
            reached: steps.iter().copied().take_while(|s| *s <= now).last(),
            next: steps.iter().copied().find(|s| *s > now),
        };
        Ok(vec![
            of(MilestoneKind::Hours, (secs.max(0) / 3600) as u32, &[1, 10, 25, 50, 100, 250, 500, 1000, 2500, 5000]),
            of(MilestoneKind::DaysInARow, longest_run, &[3, 7, 14, 30, 60, 100, 200, 365]),
            of(MilestoneKind::BooksFinished, finished, &[1, 5, 10, 25, 50, 100, 250, 500]),
            of(MilestoneKind::TypesOfBooks, types, &[3, 5, 10]),
        ])
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn lib() -> (BookLibrary, i64) {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let id = l.add_book("A".into(), None, "a".into(), 1000.0).unwrap().id;
        (l, id)
    }

    fn heard(l: &BookLibrary, book: i64, secs: i64) {
        l.conn().execute("INSERT INTO listening (book_id, started_at, ended_at, from_secs, to_secs) VALUES (?1, 0, ?2, 0, 1)", [book, secs]).unwrap();
    }

    #[test]
    fn understands_tags() {
        let genre = |t: &[&str]| genre_of(&t.iter().map(|t| t.to_string()).collect::<Vec<_>>());
        assert_eq!(genre(&["Audiobook"]), None);
        assert_eq!(genre(&["Speech", "(101)", ""]), None);
        assert_eq!(genre(&["Audiobook; Fantasy/Epic"]), Some("Fantasy"));
        assert_eq!(genre(&["Fiction", "Science Fiction & Fantasy", "Fantasy"]), Some("Fantasy"));
        assert_eq!(genre(&["Fiction", "Science Fiction & Fantasy"]), Some("Fantasy"));
        assert_eq!(genre(&["Science Fiction"]), Some("Science fiction"));
        assert_eq!(genre(&["Non-Fiction"]), Some("Other nonfiction"));
        assert_eq!(genre(&["Nonfiction", "History"]), Some("History"));
        assert_eq!(genre(&["Fiction"]), Some("Other fiction"));
        assert_eq!(genre(&["LitRPG", "Fantasy"]), Some("LitRPG"));
        assert_eq!(genre(&["Biographies & Memoirs"]), Some("Biography and memoir"));
        assert_eq!(genre(&["True Crime"]), Some("True crime"));
        assert_eq!(genre(&["Popular Science"]), Some("Science and technology"));
        assert_eq!(genre(&["Prehistory music"]), None);
    }

    #[test]
    fn asks_once_about_a_book_that_doesnt_say() {
        let (l, a) = lib();
        heard(&l, a, 700);
        assert_eq!(l.books_without_look().unwrap().len(), 1);
        assert_eq!(l.book_to_ask_about().unwrap(), None); // nobody has looked yet
        l.note_genre(a, &["Audiobook".into()]).unwrap();
        assert!(l.books_without_look().unwrap().is_empty());
        assert_eq!(l.book_to_ask_about().unwrap().unwrap().id, a);
        l.set_genre(&[a], None).unwrap();
        assert_eq!(l.book_to_ask_about().unwrap(), None);
        l.set_genre(&[a], Some("Horror".into())).unwrap();
        l.note_genre(a, &["Fantasy".into()]).unwrap();
        assert_eq!(l.genre(a).unwrap().as_deref(), Some("Horror"));
        // Its time stays with its type when it's removed.
        l.delete_book(a).unwrap();
        let t = l.listening_time(vec![0, 1000]).unwrap();
        assert_eq!((t.genres[0].genre.as_deref(), t.genres[0].secs), (Some("Horror"), 700));
        assert_eq!(l.milestones(0, 0).unwrap()[3].now, 1);
    }

    #[test]
    fn counts_finished_books() {
        let (l, a) = lib();
        let all = || l.finished_between(0, i64::MAX).unwrap();
        l.save_position(a, 1000.0, 1000.0, 50_000).unwrap();
        l.save_position(a, 990.0, 1000.0, 50_010).unwrap();
        l.save_position(a, 1000.0, 1000.0, 50_020).unwrap();
        assert_eq!((all(), l.finished_between(0, 50_000).unwrap()), (1, 0));
        // Heard again, months later.
        l.save_position(a, 0.0, 1000.0, 9_000_000).unwrap();
        l.save_position(a, 1000.0, 1000.0, 9_001_000).unwrap();
        assert_eq!(all(), 2);
        l.set_finished(&[a], false, 9_002_000).unwrap();
        l.set_finished(&[a], false, 9_002_000).unwrap();
        assert_eq!(all(), 1);
        l.delete_book(a).unwrap();
        assert_eq!(all(), 1);
    }

    #[test]
    fn a_joined_book_counts_once() {
        let (l, a) = lib();
        let b = l.add_book("B".into(), None, "b".into(), 1000.0).unwrap().id;
        l.note_genre(a, &["Horror".into()]).unwrap();
        l.save_position(a, 1000.0, 1000.0, 5).unwrap();
        l.save_position(b, 1000.0, 1000.0, 6).unwrap();
        let joined = l.combine(&[a, b], "AB".into()).unwrap().unwrap();
        assert!(joined.finished);
        assert_eq!(l.finished_between(0, i64::MAX).unwrap(), 1);
        assert_eq!(l.genre(joined.id).unwrap().as_deref(), Some("Horror"));
    }

    #[test]
    fn older_libraries_get_their_finished_books() {
        let c = Connection::open_in_memory().unwrap();
        c.execute_batch(
            "CREATE TABLE books (id INTEGER PRIMARY KEY, finished INTEGER, last_played_at INTEGER, genre TEXT);
             CREATE TABLE listening (id INTEGER PRIMARY KEY, book_id INTEGER);
             INSERT INTO books VALUES (1, 1, 77, NULL), (2, 0, 88, NULL), (3, 1, NULL, NULL);",
        )
        .unwrap();
        prepare(&c).unwrap();
        prepare(&c).unwrap();
        assert_eq!(c.query_row("SELECT group_concat(finished_at) FROM finishes", [], |r| r.get::<_, String>(0)).unwrap(), "77");
    }

    #[test]
    fn milestones_show_the_last_and_the_next() {
        let (l, _) = lib();
        let m = l.milestones(26 * 3600, 2).unwrap();
        assert_eq!((m[0].now, m[0].reached, m[0].next), (26, Some(25), Some(50)));
        assert_eq!((m[1].reached, m[1].next), (None, Some(3)));
    }
}
