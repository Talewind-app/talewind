//! Folders linked to the library: on the phone, or in a cloud storage app that shares its folders.
//! They're checked again for new books. What a check has already seen is remembered, so a book the
//! person removed, moved, joined or split isn't added a second time.
//!
//! Cloud books are listed by name alone, because reading a file there can mean fetching all of it.
//! Their lengths, chapters and authors come once they've been downloaded.

use crate::chapters::{chapters_of_files, is_one_book, AudioFile};
use crate::library::{Book, BookLibrary, LibraryError};
use crate::shelves::{files_of, get_book, write_chapters};
use rusqlite::{params, Connection, OptionalExtension};
use std::collections::HashSet;

pub(crate) const SCHEMA: &str = "
CREATE TABLE IF NOT EXISTS linked_folders (
  id INTEGER PRIMARY KEY,
  uri TEXT NOT NULL UNIQUE,
  name TEXT NOT NULL,
  cloud INTEGER NOT NULL,
  folder_id INTEGER REFERENCES folders(id) ON DELETE SET NULL,
  checked_at INTEGER
);
CREATE TABLE IF NOT EXISTS linked_seen (
  link_id INTEGER NOT NULL REFERENCES linked_folders(id) ON DELETE CASCADE,
  uri TEXT NOT NULL,
  folder_id INTEGER REFERENCES folders(id) ON DELETE SET NULL,
  PRIMARY KEY (link_id, uri)
);
CREATE TABLE IF NOT EXISTS cloud_covers (
  book_id INTEGER PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE,
  uri TEXT NOT NULL
);
";

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct LinkedFolder {
    pub id: i64,
    /// Platform URI of the folder.
    pub uri: String,
    pub name: String,
    /// Its files have to be downloaded before they play.
    pub cloud: bool,
    /// The library folder its books go in, or `None` for the top level.
    pub folder_id: Option<i64>,
    /// When it was last checked all the way through.
    pub checked_at: Option<i64>,
}

/// A file or folder that a check has already dealt with.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct SeenEntry {
    pub uri: String,
    /// For a folder, the library folder made for it.
    pub folder_id: Option<i64>,
}

const COLS: &str = "id, uri, name, cloud, folder_id, checked_at";

fn row_to_link(r: &rusqlite::Row) -> rusqlite::Result<LinkedFolder> {
    Ok(LinkedFolder { id: r.get(0)?, uri: r.get(1)?, name: r.get(2)?, cloud: r.get(3)?, folder_id: r.get(4)?, checked_at: r.get(5)? })
}

/// The book's address: its file's, or one made from the first of several.
pub(crate) fn book_uri(files: &[AudioFile]) -> String {
    let first = files.first().map_or("", |f| f.uri.as_str());
    if files.len() == 1 { first.to_owned() } else { format!("volume:{first}") }
}

fn write_files(c: &Connection, book_id: i64, files: &[AudioFile]) -> rusqlite::Result<()> {
    c.execute("DELETE FROM book_files WHERE book_id = ?1", [book_id])?;
    let mut s = c.prepare("INSERT INTO book_files (book_id, idx, uri, title, duration) VALUES (?1, ?2, ?3, ?4, ?5)")?;
    for (i, f) in files.iter().enumerate() {
        s.execute(params![book_id, i as i64, f.uri, f.title, f.duration_secs])?;
    }
    // Chapters need to know where each file starts.
    let known = files.iter().all(|f| f.duration_secs > 0.0);
    let chapters = match files {
        [one] => one.chapters.clone(),
        _ if known => chapters_of_files(files),
        _ => Vec::new(),
    };
    write_chapters(c, book_id, &chapters)?;
    crate::cue::apply(c, book_id)?;
    Ok(())
}

fn total(files: &[AudioFile]) -> f64 {
    if files.iter().all(|f| f.duration_secs > 0.0) { files.iter().map(|f| f.duration_secs).sum() } else { 0.0 }
}

#[uniffi::export]
impl BookLibrary {
    /// Links a folder, or returns the link it already has.
    pub fn link_folder(&self, uri: String, name: String, cloud: bool, folder: Option<i64>) -> Result<LinkedFolder, LibraryError> {
        let c = self.conn();
        c.execute("INSERT OR IGNORE INTO linked_folders (uri, name, cloud, folder_id) VALUES (?1, ?2, ?3, ?4)", params![uri, name, cloud, folder])?;
        Ok(c.query_row(&format!("SELECT {COLS} FROM linked_folders WHERE uri = ?1"), [uri], row_to_link)?)
    }

    pub fn linked_folders(&self) -> Result<Vec<LinkedFolder>, LibraryError> {
        let c = self.conn();
        let mut s = c.prepare(&format!("SELECT {COLS} FROM linked_folders ORDER BY name COLLATE NOCASE, id"))?;
        let rows = s.query_map([], row_to_link)?.collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    }

    pub fn set_link_checked(&self, id: i64, now_epoch: i64) -> Result<(), LibraryError> {
        self.conn().execute("UPDATE linked_folders SET checked_at = ?2 WHERE id = ?1", params![id, now_epoch])?;
        Ok(())
    }

    pub fn seen_entries(&self, link: i64) -> Result<Vec<SeenEntry>, LibraryError> {
        let c = self.conn();
        let mut s = c.prepare("SELECT uri, folder_id FROM linked_seen WHERE link_id = ?1")?;
        let rows = s.query_map([link], |r| Ok(SeenEntry { uri: r.get(0)?, folder_id: r.get(1)? }))?.collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    }

    /// The library folder made for a folder found in a linked one.
    pub fn seen_folder(&self, link: i64, uri: String) -> Result<Option<i64>, LibraryError> {
        let c = self.conn();
        let found: Option<Option<i64>> = c.query_row("SELECT folder_id FROM linked_seen WHERE link_id = ?1 AND uri = ?2", params![link, uri], |r| r.get(0)).optional()?;
        Ok(found.flatten())
    }

    /// Addresses of every file in the library, however it got there.
    pub fn known_files(&self) -> Result<Vec<String>, LibraryError> {
        let c = self.conn();
        let mut s = c.prepare("SELECT uri FROM books UNION SELECT uri FROM book_files")?;
        let rows = s.query_map([], |r| r.get(0))?.collect::<Result<Vec<_>, _>>()?;
        Ok(rows)
    }

    /// Remembers entries of a linked folder. Does nothing once it's no longer linked.
    pub fn mark_seen(&self, link: i64, entries: &[SeenEntry]) -> Result<(), LibraryError> {
        let mut c = self.conn();
        let tx = c.transaction()?;
        for e in entries {
            tx.execute(
                "INSERT OR REPLACE INTO linked_seen (link_id, uri, folder_id) SELECT id, ?2, ?3 FROM linked_folders WHERE id = ?1",
                params![link, e.uri, e.folder_id],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    /// Stops checking a folder. Its books stay, or are removed along with the library folders this
    /// empties; returns the removed books.
    pub fn unlink_folder(&self, id: i64, with_books: bool) -> Result<Vec<i64>, LibraryError> {
        let mut c = self.conn();
        let tx = c.transaction()?;
        let mut removed = Vec::new();
        if with_books {
            removed = tx
                .prepare(
                    "SELECT id FROM books WHERE uri IN (SELECT uri FROM linked_seen WHERE link_id = ?1)
                     OR id IN (SELECT book_id FROM book_files WHERE uri IN (SELECT uri FROM linked_seen WHERE link_id = ?1))",
                )?
                .query_map([id], |r| r.get(0))?
                .collect::<Result<Vec<i64>, _>>()?;
            for b in &removed {
                tx.execute("DELETE FROM books WHERE id = ?1", [b])?;
            }
            // Innermost first: each round can empty the ones around them.
            while tx.execute(
                "DELETE FROM folders WHERE id IN (SELECT folder_id FROM linked_seen WHERE link_id = ?1)
                   AND id NOT IN (SELECT folder_id FROM books WHERE folder_id IS NOT NULL)
                   AND id NOT IN (SELECT parent_id FROM folders WHERE parent_id IS NOT NULL)",
                [id],
            )? > 0
            {}
        }
        tx.execute("DELETE FROM linked_folders WHERE id = ?1", [id])?;
        tx.commit()?;
        Ok(removed)
    }

    /// Adds a book from cloud storage, or returns the one it already is.
    pub fn add_cloud_book(&self, title: String, files: &[AudioFile], folder: Option<i64>) -> Result<Book, LibraryError> {
        let mut c = self.conn();
        let tx = c.transaction()?;
        let uri = book_uri(files);
        crate::backup::reunite(&tx, &title, files, true)?;
        let added = tx.execute("INSERT OR IGNORE INTO books (title, uri, folder_id, cloud) VALUES (?1, ?2, ?3, 1)", params![title, uri, folder])? > 0;
        let id: i64 = tx.query_row("SELECT id FROM books WHERE uri = ?1", [&uri], |r| r.get(0))?;
        if added {
            write_files(&tx, id, files)?;
            crate::backup::note_names(&tx, id, &title, files)?;
        }
        let book = get_book(&tx, id)?.ok_or(rusqlite::Error::QueryReturnedNoRows)?;
        tx.commit()?;
        Ok(book)
    }

    /// Remembers where a cloud book's picture is, to be fetched once the book is on screen.
    pub fn set_cloud_cover(&self, book: i64, uri: String) -> Result<(), LibraryError> {
        self.conn().execute("INSERT OR REPLACE INTO cloud_covers (book_id, uri) SELECT id, ?2 FROM books WHERE id = ?1", params![book, uri])?;
        Ok(())
    }

    pub fn cloud_cover(&self, book: i64) -> Result<Option<String>, LibraryError> {
        Ok(self.conn().query_row("SELECT uri FROM cloud_covers WHERE book_id = ?1", [book], |r| r.get(0)).optional()?)
    }

    /// Makes the books that consist of these files cloud books, keeping everything about them. Talewind
    /// used to add books from cloud folders like those on the phone, and streamed them.
    pub fn move_to_cloud(&self, uris: Vec<String>) -> Result<(), LibraryError> {
        let mut c = self.conn();
        let tx = c.transaction()?;
        let all: HashSet<&str> = uris.iter().map(String::as_str).collect();
        for uri in &uris {
            let ids = tx
                .prepare("SELECT id FROM books WHERE uri = ?1 UNION SELECT book_id FROM book_files WHERE uri = ?1")?
                .query_map([uri], |r| r.get(0))?
                .collect::<Result<Vec<i64>, _>>()?;
            for id in ids {
                let Some(book) = get_book(&tx, id)?.filter(|b| !b.cloud) else { continue };
                if files_of(&tx, &book)?.iter().all(|f| all.contains(f.uri.as_str())) {
                    tx.execute("UPDATE books SET cloud = 1 WHERE id = ?1", [id])?;
                }
            }
        }
        tx.commit()?;
        Ok(())
    }

    /// Fills in what a cloud book's downloaded files say about it. A title or author the person gave
    /// it stays.
    pub fn set_cloud_details(&self, id: i64, title: Option<String>, author: Option<String>, files: &[AudioFile]) -> Result<(), LibraryError> {
        let mut c = self.conn();
        let tx = c.transaction()?;
        // It may have been removed while it downloaded.
        let Some(book) = get_book(&tx, id)?.filter(|b| b.cloud) else { return Ok(()) };
        // A single file's book starts out under the file's name.
        let named = matches!(files_of(&tx, &book)?.as_slice(), [f] if f.title == book.title);
        let title = title.filter(|_| named).unwrap_or(book.title);
        tx.execute(
            "UPDATE books SET title = ?2, author = COALESCE(author, ?3), duration = CASE WHEN ?4 > 0 THEN ?4 ELSE duration END WHERE id = ?1",
            params![id, title, author, total(files)],
        )?;
        write_files(&tx, id, files)?;
        tx.commit()?;
        Ok(())
    }

    /// The book made of some of these files and no others: one that more of its files turned up for.
    pub fn book_within(&self, uris: Vec<String>) -> Result<Option<Book>, LibraryError> {
        let c = self.conn();
        let all: HashSet<&str> = uris.iter().map(String::as_str).collect();
        let mut s = c.prepare("SELECT id FROM books WHERE uri = ?1 UNION SELECT book_id FROM book_files WHERE uri = ?1")?;
        for uri in &uris {
            let Some(id) = s.query_row([uri], |r| r.get::<_, i64>(0)).optional()? else { continue };
            let Some(book) = get_book(&c, id)? else { continue };
            return Ok(files_of(&c, &book)?.iter().all(|f| all.contains(f.uri.as_str())).then_some(book));
        }
        Ok(None)
    }

    /// Gives a book its files anew, keeping its place, bookmarks and title.
    pub fn set_files(&self, id: i64, files: &[AudioFile]) -> Result<(), LibraryError> {
        let mut c = self.conn();
        let tx = c.transaction()?;
        tx.execute("UPDATE books SET uri = ?2, duration = ?3, finished = 0 WHERE id = ?1", params![id, book_uri(files), total(files)])?;
        write_files(&tx, id, files)?;
        tx.commit()?;
        Ok(())
    }
}

/// Whether the files of one folder are the parts of one book, going by their names alone: besides
/// what [`is_one_book`] accepts, "01 - Loomings.mp3" and "02 - The Carpet-Bag.mp3" are. M4B files
/// usually hold a whole book each, so numbers in front of those are taken for a series.
#[uniffi::export]
pub fn is_one_book_by_name(names: &[String]) -> bool {
    if is_one_book(names, &[]) {
        return true;
    }
    if names.len() < 2 || names.iter().any(|n| n.to_lowercase().ends_with(".m4b")) {
        return false;
    }
    let names: Vec<Vec<char>> = names.iter().map(|n| n.to_lowercase().chars().collect()).collect();
    let mut shared = (0..names[0].len()).take_while(|&i| names.iter().all(|n| n.get(i) == Some(&names[0][i]))).count();
    // "10" and "11" share a digit that belongs to the number.
    while shared > 0 && names[0][shared - 1].is_ascii_digit() {
        shared -= 1;
    }
    let numbers: HashSet<String> = names.iter().map(|n| n[shared..].iter().take_while(|c| c.is_ascii_digit()).collect()).collect();
    numbers.len() == names.len() && !numbers.contains("")
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::shelves::{BookFilter, SortBy};
    use crate::Chapter;

    fn file(name: &str, secs: f64) -> AudioFile {
        AudioFile { uri: format!("content:{name}"), title: name.into(), duration_secs: secs, chapters: vec![] }
    }

    fn seen(uri: &str, folder_id: Option<i64>) -> SeenEntry {
        SeenEntry { uri: uri.into(), folder_id }
    }

    #[test]
    fn numbered_files_are_one_book() {
        let one = |v: &[&str]| is_one_book_by_name(&v.iter().map(|s| s.to_string()).collect::<Vec<_>>());
        assert!(one(&["01 - Loomings.mp3", "02 - The Carpet-Bag.mp3"]));
        assert!(one(&["Moby Dick 10 Stubb.mp3", "Moby Dick 11 Queen Mab.mp3", "Moby Dick 9 Ahab.mp3"]));
        assert!(one(&["Part 1.m4b", "Part 2.m4b"]));
        assert!(!one(&["1 - Dune.m4b", "2 - Dune Messiah.m4b"]));
        assert!(!one(&["Dune.mp3", "Emma.mp3"]));
        assert!(!one(&["01 - Dune.mp3", "Emma.mp3"]));
        assert!(!one(&["01.mp3"]));
    }

    #[test]
    fn cloud_books_learn_their_details_from_the_download() {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let one = l.add_cloud_book("dune".into(), &[file("dune", 0.0)], None).unwrap();
        assert!(one.cloud && one.duration_secs == 0.0);
        l.set_cloud_cover(one.id, "content:cover".into()).unwrap();
        l.set_cloud_cover(99, "content:gone".into()).unwrap();
        assert_eq!((l.cloud_cover(one.id).unwrap().as_deref(), l.cloud_cover(99).unwrap()), (Some("content:cover"), None));
        assert_eq!(l.add_cloud_book("dune".into(), &[file("dune", 0.0)], None).unwrap().id, one.id);
        let inner = vec![Chapter { title: "a".into(), start: 0.0, duration: 4.0 }, Chapter { title: "b".into(), start: 4.0, duration: 6.0 }];
        let got = AudioFile { title: "Dune".into(), chapters: inner.clone(), ..file("dune", 10.0) };
        l.set_cloud_details(one.id, Some("Dune".into()), Some("Herbert".into()), &[got.clone()]).unwrap();
        let b = l.book(one.id).unwrap().unwrap();
        assert_eq!((b.title.as_str(), b.author.as_deref(), b.duration_secs), ("Dune", Some("Herbert"), 10.0));
        assert_eq!(l.chapters(b.id).unwrap(), inner);
        // Downloaded again after the person renamed it.
        l.rename_book(b.id, "Mine".into(), Some("Me".into())).unwrap();
        l.set_cloud_details(b.id, Some("Dune".into()), Some("Herbert".into()), &[got]).unwrap();
        let b = l.book(one.id).unwrap().unwrap();
        assert_eq!((b.title.as_str(), b.author.as_deref()), ("Mine", Some("Me")));

        let two = l.add_cloud_book("Emma".into(), &[file("1", 0.0), file("2", 0.0)], None).unwrap();
        assert!(l.chapters(two.id).unwrap().is_empty());
        l.set_cloud_details(two.id, Some("no".into()), None, &[file("1", 5.0), file("2", 7.0)]).unwrap();
        assert_eq!((l.book(two.id).unwrap().unwrap().title.as_str(), l.chapters(two.id).unwrap()[1].start), ("Emma", 5.0));
        assert_eq!(l.combine(&[one.id, two.id], "x".into()).unwrap(), None);
        assert_eq!(l.split_volume(two.id).unwrap(), None);
    }

    #[test]
    fn a_book_grows_when_more_parts_turn_up() {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let b = l.add_book("Part 1".into(), None, "content:1".into(), 5.0).unwrap();
        l.save_position(b.id, 5.0, 5.0, 1).unwrap();
        let uris = vec!["content:2".to_string(), "content:1".into()];
        assert_eq!(l.book_within(uris).unwrap().unwrap().id, b.id);
        l.set_files(b.id, &[file("1", 5.0), file("2", 7.0)]).unwrap();
        let b = l.book(b.id).unwrap().unwrap();
        assert_eq!((b.uri.as_str(), b.position_secs, b.duration_secs, b.finished), ("volume:content:1", 5.0, 12.0, false));
        // Joined with something from elsewhere, it isn't this folder's to change.
        assert_eq!(l.book_within(vec!["content:1".into(), "content:3".into()]).unwrap(), None);
        assert_eq!(l.book_within(vec!["content:3".into()]).unwrap(), None);
        assert_eq!(l.known_files().unwrap(), ["content:1", "content:2", "volume:content:1"]);
    }

    #[test]
    fn streamed_books_become_cloud_books() {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let one = l.add_book("Dune".into(), Some("Herbert".into()), "content:1".into(), 50.0).unwrap();
        let two = l.add_volume("Emma".into(), None, &[file("2", 5.0), file("3", 7.0)], None).unwrap();
        l.save_position(one.id, 9.0, 50.0, 1).unwrap();
        // Part of the second book is elsewhere.
        l.move_to_cloud(vec!["content:1".into(), "content:2".into()]).unwrap();
        let b = l.book(one.id).unwrap().unwrap();
        assert_eq!((b.cloud, b.position_secs, b.duration_secs, b.author.as_deref()), (true, 9.0, 50.0, Some("Herbert")));
        assert!(!l.book(two.id).unwrap().unwrap().cloud);
        l.move_to_cloud(vec!["content:2".into(), "content:3".into()]).unwrap();
        assert!(l.book(two.id).unwrap().unwrap().cloud);
        assert_eq!(l.chapters(two.id).unwrap().len(), 2);
    }

    #[test]
    fn unlinking_keeps_or_removes_the_books() {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let other = l.add_book("Other".into(), None, "content:other".into(), 5.0).unwrap();
        for with_books in [false, true] {
            let link = l.link_folder("tree".into(), "Cloud".into(), true, None).unwrap();
            assert_eq!(l.link_folder("tree".into(), "Cloud".into(), true, None).unwrap(), link);
            let outer = l.create_folder("Outer".into(), None).unwrap();
            let inner = l.create_folder("Inner".into(), Some(outer)).unwrap();
            let one = l.add_cloud_book("1".into(), &[file("1", 0.0)], Some(inner)).unwrap();
            let two = l.add_cloud_book("2".into(), &[file("2", 0.0), file("3", 0.0)], None).unwrap();
            l.mark_seen(link.id, &[seen("dir", Some(outer)), seen("sub", Some(inner)), seen("content:1", None), seen("content:2", None), seen("content:3", None)]).unwrap();
            assert_eq!(l.seen_entries(link.id).unwrap().len(), 5);
            let removed = l.unlink_folder(link.id, with_books).unwrap();
            assert!(l.linked_folders().unwrap().is_empty());
            assert!(l.seen_entries(link.id).unwrap().is_empty());
            l.mark_seen(link.id, &[seen("late", None)]).unwrap();
            if with_books {
                assert_eq!(removed, [one.id, two.id]);
                assert_eq!(l.books().unwrap(), [l.book(other.id).unwrap().unwrap()]);
                // The folders from the first round no longer belong to any link.
                assert_eq!(l.shelf(None, SortBy::Title, BookFilter::All, "".into()).unwrap().folders.len(), 1);
            } else {
                assert!(removed.is_empty());
                assert_eq!(l.books().unwrap().len(), 3);
                l.delete_book(one.id).unwrap();
                l.delete_book(two.id).unwrap();
            }
        }
    }
}
