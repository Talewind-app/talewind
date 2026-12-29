//! Organizing the library: folders, volumes (a book made of several files), sorting, searching and
//! the actions of the library screen.

use crate::chapters::{chapters_of_files, natural_cmp, AudioFile};
use crate::library::{row_to_book, Book, BookLibrary, LibraryError, BOOK_COLS, ONLY_BOOKS};
use crate::Chapter;
use rusqlite::{params, Connection, OptionalExtension, Transaction};
use std::collections::{HashMap, HashSet};
use unicode_normalization::{char::is_combining_mark, UnicodeNormalization};

pub(crate) const SCHEMA: &str = "
CREATE TABLE IF NOT EXISTS folders (
  id INTEGER PRIMARY KEY,
  name TEXT NOT NULL,
  parent_id INTEGER REFERENCES folders(id) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS chapters (
  book_id INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE,
  idx INTEGER NOT NULL,
  title TEXT NOT NULL,
  start REAL NOT NULL,
  duration REAL NOT NULL,
  PRIMARY KEY (book_id, idx)
);
CREATE TABLE IF NOT EXISTS book_files (
  book_id INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE,
  idx INTEGER NOT NULL,
  uri TEXT NOT NULL,
  title TEXT NOT NULL,
  duration REAL NOT NULL,
  PRIMARY KEY (book_id, idx)
);
-- The order made by hand, for each level of the library (0 is the top).  A book can be in two: the top
-- also shows books from linked folders.
CREATE TABLE IF NOT EXISTS book_order (
  level INTEGER NOT NULL,
  book_id INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE,
  place INTEGER NOT NULL,
  PRIMARY KEY (level, book_id)
);
CREATE TABLE IF NOT EXISTS folder_order (
  level INTEGER NOT NULL,
  folder_id INTEGER NOT NULL REFERENCES folders(id) ON DELETE CASCADE,
  place INTEGER NOT NULL,
  PRIMARY KEY (level, folder_id)
);
";

#[derive(Debug, Clone, Copy, PartialEq, uniffi::Enum)]
pub enum SortBy {
    Recent,
    Title,
    Author,
    Added,
    Duration,
    /// As arranged by hand.  What hasn't been given a place yet comes after the rest, by title.
    Manual,
}

#[derive(Debug, Clone, Copy, PartialEq, uniffi::Enum)]
pub enum BookFilter {
    All,
    NotStarted,
    InProgress,
    Finished,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Folder {
    pub id: i64,
    pub name: String,
    pub parent_id: Option<i64>,
    /// Books in it and in the folders inside it.
    pub book_count: u32,
    /// How much of its listening time is done, 0 to 1.
    pub progress: f64,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Shelf {
    pub folders: Vec<Folder>,
    pub books: Vec<Book>,
}

fn sort_books(books: &mut [Book], by: SortBy) {
    let title = |a: &Book, b: &Book| natural_cmp(&a.title, &b.title).then(a.id.cmp(&b.id));
    books.sort_by(|a, b| match by {
        SortBy::Recent => b.last_played_at.cmp(&a.last_played_at).then_with(|| title(a, b)),
        SortBy::Title | SortBy::Manual => title(a, b),
        // Books without an author go last.
        SortBy::Author => a
            .author
            .is_none()
            .cmp(&b.author.is_none())
            .then_with(|| natural_cmp(a.author.as_deref().unwrap_or(""), b.author.as_deref().unwrap_or("")))
            .then_with(|| title(a, b)),
        SortBy::Added => b.id.cmp(&a.id),
        SortBy::Duration => b.duration_secs.total_cmp(&a.duration_secs).then_with(|| title(a, b)),
    });
}

fn places(c: &Connection, sql: &str, level: Option<i64>) -> rusqlite::Result<HashMap<i64, i64>> {
    c.prepare(sql)?.query_map([level.unwrap_or(0)], |r| Ok((r.get(0)?, r.get(1)?)))?.collect()
}

fn sort_level_books(c: &Connection, books: &mut [Book], level: Option<i64>, by: SortBy) -> rusqlite::Result<()> {
    sort_books(books, by);
    if by == SortBy::Manual {
        let places = places(c, "SELECT book_id, place FROM book_order WHERE level = ?1", level)?;
        books.sort_by_key(|b| places.get(&b.id).copied().unwrap_or(i64::MAX));
    }
    Ok(())
}

fn sort_level(c: &Connection, folders: &mut [Folder], books: &mut [Book], level: Option<i64>, by: SortBy) -> rusqlite::Result<()> {
    folders.sort_by(|a, b| natural_cmp(&a.name, &b.name));
    if by == SortBy::Manual {
        let places = places(c, "SELECT folder_id, place FROM folder_order WHERE level = ?1", level)?;
        folders.sort_by_key(|f| places.get(&f.id).copied().unwrap_or(i64::MAX));
    }
    sort_level_books(c, books, level, by)
}

fn matches(b: &Book, filter: BookFilter) -> bool {
    match filter {
        BookFilter::All => true,
        BookFilter::NotStarted => !b.finished && b.position_secs < 1.0,
        BookFilter::InProgress => !b.finished && b.position_secs >= 1.0,
        BookFilter::Finished => b.finished,
    }
}

fn all_folders(c: &Connection) -> rusqlite::Result<Vec<Folder>> {
    let mut s = c.prepare("SELECT id, name, parent_id FROM folders")?;
    let rows = s.query_map([], |r| Ok(Folder { id: r.get(0)?, name: r.get(1)?, parent_id: r.get(2)?, book_count: 0, progress: 0.0 }))?;
    rows.collect()
}

fn all_books(c: &Connection) -> rusqlite::Result<Vec<Book>> {
    c.prepare(&format!("SELECT {BOOK_COLS} FROM books WHERE {ONLY_BOOKS}"))?.query_map([], row_to_book)?.collect()
}

pub(crate) fn get_book(c: &Connection, id: i64) -> rusqlite::Result<Option<Book>> {
    c.query_row(&format!("SELECT {BOOK_COLS} FROM books WHERE id = ?1"), [id], row_to_book).optional()
}

/// `id` and every folder it's in, innermost first.
fn ancestry(parents: &HashMap<i64, Option<i64>>, id: Option<i64>) -> Vec<i64> {
    std::iter::successors(id, |f| parents.get(f).copied().flatten()).take(parents.len() + 1).collect()
}

fn fill_totals(folders: &mut [Folder], books: &[Book]) {
    let parents: HashMap<i64, Option<i64>> = folders.iter().map(|f| (f.id, f.parent_id)).collect();
    // Per folder: books, seconds in all, seconds heard.
    let mut totals: HashMap<i64, (u32, f64, f64)> = HashMap::new();
    for b in books {
        let done = if b.finished { b.duration_secs } else { b.position_secs.min(b.duration_secs) };
        for f in ancestry(&parents, b.folder_id) {
            let t = totals.entry(f).or_default();
            *t = (t.0 + 1, t.1 + b.duration_secs, t.2 + done);
        }
    }
    for f in folders {
        if let Some((count, all, done)) = totals.get(&f.id) {
            f.book_count = *count;
            f.progress = if *all > 0.0 { done / all } else { 0.0 };
        }
    }
}

pub(crate) fn write_chapters(c: &Connection, book_id: i64, chapters: &[Chapter]) -> rusqlite::Result<()> {
    c.execute("DELETE FROM chapters WHERE book_id = ?1", [book_id])?;
    let mut s = c.prepare("INSERT INTO chapters (book_id, idx, title, start, duration) VALUES (?1, ?2, ?3, ?4, ?5)")?;
    for (i, ch) in chapters.iter().enumerate() {
        s.execute(params![book_id, i as i64, ch.title, ch.start, ch.duration])?;
    }
    Ok(())
}

pub(crate) fn read_chapters_of(c: &Connection, book_id: i64) -> rusqlite::Result<Vec<Chapter>> {
    let mut s = c.prepare("SELECT title, start, duration FROM chapters WHERE book_id = ?1 ORDER BY idx")?;
    let rows = s.query_map([book_id], |r| Ok(Chapter { title: r.get(0)?, start: r.get(1)?, duration: r.get(2)? }))?;
    rows.collect()
}

/// The book's files with their own chapters, relative to each file.
pub(crate) fn files_of(c: &Connection, book: &Book) -> rusqlite::Result<Vec<AudioFile>> {
    let mut s = c.prepare("SELECT uri, title, duration FROM book_files WHERE book_id = ?1 ORDER BY idx")?;
    let rows = s.query_map([book.id], |r| Ok(AudioFile { uri: r.get(0)?, title: r.get(1)?, duration_secs: r.get(2)?, chapters: vec![] }))?;
    let mut files = rows.collect::<Result<Vec<_>, _>>()?;
    let chapters = read_chapters_of(c, book.id)?;
    if files.is_empty() {
        return Ok(vec![AudioFile { uri: book.uri.clone(), title: book.title.clone(), duration_secs: book.duration_secs, chapters }]);
    }
    let mut start = 0.0;
    for f in &mut files {
        let end = start + f.duration_secs;
        f.chapters = chapters
            .iter()
            .filter(|ch| ch.start >= start - 0.01 && ch.start < end - 0.01)
            .map(|ch| Chapter { start: (ch.start - start).max(0.0), ..ch.clone() })
            .collect();
        start = end;
    }
    Ok(files)
}

fn insert_volume(tx: &Transaction, title: &str, author: Option<&str>, files: &[AudioFile], folder: Option<i64>) -> rusqlite::Result<(i64, bool)> {
    let uri = format!("volume:{}", files.first().map_or("", |f| f.uri.as_str()));
    let duration: f64 = files.iter().map(|f| f.duration_secs).sum();
    if let Some(id) = crate::backup::reunite(tx, title, files, false)? {
        return Ok((id, false));
    }
    let added = tx.execute(
        "INSERT OR IGNORE INTO books (title, author, uri, duration, folder_id) VALUES (?1, ?2, ?3, ?4, ?5)",
        params![title, author, uri, duration, folder],
    )? > 0;
    let id = tx.query_row("SELECT id FROM books WHERE uri = ?1", [&uri], |r| r.get(0))?;
    if added {
        for (i, f) in files.iter().enumerate() {
            tx.execute(
                "INSERT INTO book_files (book_id, idx, uri, title, duration) VALUES (?1, ?2, ?3, ?4, ?5)",
                params![id, i as i64, f.uri, f.title, f.duration_secs],
            )?;
        }
        write_chapters(tx, id, &chapters_of_files(files))?;
    }
    Ok((id, added))
}

/// Text as searches compare it: "Gamma" finds "Gämma", and the other way around.
fn search_key(text: &str) -> String {
    text.nfd().filter(|c| !is_combining_mark(*c)).flat_map(char::to_lowercase).collect()
}

#[uniffi::export]
impl BookLibrary {
    /// What one level of the library shows. With a search or a filter, it shows the books found
    /// anywhere below it, so a started book turns up under "In progress" whatever folder it's in.
    pub fn shelf(&self, folder: Option<i64>, sort: SortBy, filter: BookFilter, query: String) -> Result<Shelf, LibraryError> {
        let (mut folders, mut books) = {
            let c = self.conn();
            (all_folders(&c)?, all_books(&c)?)
        };
        fill_totals(&mut folders, &books);
        let query = search_key(query.trim());
        if query.is_empty() && filter == BookFilter::All {
            folders.retain(|f| f.parent_id == folder);
            books.retain(|b| b.folder_id == folder);
        } else {
            let parents: HashMap<i64, Option<i64>> = folders.iter().map(|f| (f.id, f.parent_id)).collect();
            let below = |parent: Option<i64>| folder.is_none_or(|f| ancestry(&parents, parent).contains(&f));
            let found = |text: &str| search_key(text).contains(&query);
            folders.retain(|f| filter == BookFilter::All && below(f.parent_id) && found(&f.name));
            books.retain(|b| below(b.folder_id) && (found(&b.title) || b.author.as_deref().is_some_and(found)));
        }
        books.retain(|b| matches(b, filter));
        sort_level(&self.conn(), &mut folders, &mut books, folder, sort)?;
        Ok(Shelf { folders, books })
    }

    /// The top level of the library without the folders in `apart` (linked folders), which are opened from a
    /// menu of their own. Of their books, it shows the ones being listened to and the `kept` ones (downloads).
    /// A search still finds everything.
    pub fn main_shelf(&self, apart: &[i64], kept: &[i64], sort: SortBy, filter: BookFilter, query: String) -> Result<Shelf, LibraryError> {
        if apart.is_empty() || !query.trim().is_empty() {
            return self.shelf(None, sort, filter, query);
        }
        let (mut folders, mut books) = {
            let c = self.conn();
            (all_folders(&c)?, all_books(&c)?)
        };
        fill_totals(&mut folders, &books);
        let parents: HashMap<i64, Option<i64>> = folders.iter().map(|f| (f.id, f.parent_id)).collect();
        let kept: HashSet<i64> = kept.iter().copied().collect();
        books.retain(|b| {
            let shown = if ancestry(&parents, b.folder_id).iter().any(|f| apart.contains(f)) {
                kept.contains(&b.id) || matches(b, BookFilter::InProgress) || filter == BookFilter::Finished
            } else {
                b.folder_id.is_none() || filter != BookFilter::All
            };
            shown && matches(b, filter)
        });
        folders.retain(|f| filter == BookFilter::All && f.parent_id.is_none() && !apart.contains(&f.id));
        sort_level(&self.conn(), &mut folders, &mut books, None, sort)?;
        Ok(Shelf { folders, books })
    }

    /// Keeps the order made by hand for one level of the library, given everything on it in that order.
    pub fn arrange(&self, level: Option<i64>, folders: &[i64], books: &[i64]) -> Result<(), LibraryError> {
        let mut c = self.conn();
        let tx = c.transaction()?;
        let level = level.unwrap_or(0);
        for (table, of, ids) in [("folder_order", "folder", folders), ("book_order", "book", books)] {
            tx.execute(&format!("DELETE FROM {table} WHERE level = ?1"), [level])?;
            // One removed in the meantime gets no place.
            let mut s = tx.prepare(&format!("INSERT INTO {table} (level, {of}_id, place) SELECT ?1, id, ?3 FROM {of}s WHERE id = ?2"))?;
            for (i, id) in ids.iter().enumerate() {
                s.execute(params![level, id, i as i64])?;
            }
        }
        tx.commit()?;
        Ok(())
    }

    pub fn is_arranged(&self, level: Option<i64>) -> Result<bool, LibraryError> {
        let sql = "SELECT EXISTS (SELECT 1 FROM book_order WHERE level = ?1) OR EXISTS (SELECT 1 FROM folder_order WHERE level = ?1)";
        Ok(self.conn().query_row(sql, [level.unwrap_or(0)], |r| r.get(0))?)
    }

    /// Every folder, with the ones around it in its name ("Series / Part 1"), for choosing one.
    pub fn folder_paths(&self) -> Result<Vec<Folder>, LibraryError> {
        let mut folders = all_folders(&self.conn())?;
        let parents: HashMap<i64, Option<i64>> = folders.iter().map(|f| (f.id, f.parent_id)).collect();
        let names: HashMap<i64, String> = folders.iter().map(|f| (f.id, f.name.clone())).collect();
        for f in &mut folders {
            f.name = ancestry(&parents, Some(f.id)).iter().rev().map(|i| names[i].as_str()).collect::<Vec<_>>().join(" / ");
        }
        folders.sort_by(|a, b| natural_cmp(&a.name, &b.name));
        Ok(folders)
    }

    pub fn folder(&self, id: i64) -> Result<Option<Folder>, LibraryError> {
        let c = self.conn();
        let mut folders = all_folders(&c)?;
        fill_totals(&mut folders, &all_books(&c)?);
        Ok(folders.into_iter().find(|f| f.id == id))
    }

    /// The folder called `name` directly inside `parent`, if there is one.
    pub fn folder_named(&self, name: String, parent: Option<i64>) -> Result<Option<i64>, LibraryError> {
        let c = self.conn();
        Ok(c.query_row("SELECT id FROM folders WHERE name = ?1 AND parent_id IS ?2 ORDER BY id LIMIT 1", params![name, parent], |r| r.get(0)).optional()?)
    }

    pub fn create_folder(&self, name: String, parent_id: Option<i64>) -> Result<i64, LibraryError> {
        let c = self.conn();
        c.execute("INSERT INTO folders (name, parent_id) VALUES (?1, ?2)", params![name, parent_id])?;
        Ok(c.last_insert_rowid())
    }

    pub fn rename_folder(&self, id: i64, name: String) -> Result<(), LibraryError> {
        self.conn().execute("UPDATE folders SET name = ?2 WHERE id = ?1", params![id, name])?;
        Ok(())
    }

    /// Removes a folder. What's inside moves up a level, or is removed too; returns the removed books.
    pub fn delete_folder(&self, id: i64, with_contents: bool) -> Result<Vec<i64>, LibraryError> {
        let mut c = self.conn();
        let tx = c.transaction()?;
        let mut removed = Vec::new();
        if with_contents {
            let parents = all_folders(&tx)?.into_iter().map(|f| (f.id, f.parent_id)).collect();
            removed.extend(all_books(&tx)?.into_iter().filter(|b| ancestry(&parents, b.folder_id).contains(&id)).map(|b| b.id));
            for b in &removed {
                tx.execute("DELETE FROM books WHERE id = ?1", [b])?;
            }
        } else {
            tx.execute("UPDATE books SET folder_id = (SELECT parent_id FROM folders WHERE id = ?1) WHERE folder_id = ?1", [id])?;
            tx.execute("UPDATE folders SET parent_id = (SELECT parent_id FROM folders WHERE id = ?1) WHERE parent_id = ?1", [id])?;
        }
        tx.execute("DELETE FROM folders WHERE id = ?1", [id])?;
        tx.commit()?;
        Ok(removed)
    }

    /// Moves books and folders into `to` (or the top level). A folder never moves into itself.
    pub fn move_items(&self, books: &[i64], folders: &[i64], to: Option<i64>) -> Result<(), LibraryError> {
        let mut c = self.conn();
        let tx = c.transaction()?;
        for b in books {
            tx.execute("UPDATE books SET folder_id = ?2 WHERE id = ?1", params![b, to])?;
        }
        for f in folders {
            let parents = all_folders(&tx)?.into_iter().map(|f| (f.id, f.parent_id)).collect();
            if !ancestry(&parents, to).contains(f) {
                tx.execute("UPDATE folders SET parent_id = ?2 WHERE id = ?1", params![f, to])?;
            }
        }
        tx.commit()?;
        Ok(())
    }

    pub fn rename_book(&self, id: i64, title: String, author: Option<String>) -> Result<(), LibraryError> {
        self.conn().execute("UPDATE books SET title = ?2, author = ?3 WHERE id = ?1", params![id, title, author])?;
        Ok(())
    }

    /// Marks books finished or not. A book marked unfinished keeps its place, unless that's the end.
    pub fn set_finished(&self, books: &[i64], finished: bool, now_epoch: i64) -> Result<(), LibraryError> {
        let c = self.conn();
        for b in books {
            if !finished {
                crate::goals::take_back_finish(&c, *b)?;
            }
            // A server only takes "unfinished" as a changed position, so a server book steps back a second.
            c.execute(
                "UPDATE books SET finished = ?2,
                   position = CASE WHEN ?2 THEN position
                                   WHEN position >= duration - 1 THEN 0
                                   WHEN remote_item IS NOT NULL THEN MAX(position - 1, 0)
                                   ELSE position END,
                   last_played_at = CASE WHEN remote_item IS NOT NULL THEN ?3 ELSE last_played_at END,
                   sync_pending = remote_item IS NOT NULL
                 WHERE id = ?1 AND finished <> ?2",
                params![b, finished, now_epoch],
            )?;
        }
        Ok(())
    }

    pub fn jump_to_start(&self, books: &[i64], now_epoch: i64) -> Result<(), LibraryError> {
        let c = self.conn();
        for b in books {
            c.execute(
                "UPDATE books SET finished = 0, position = 0,
                   last_played_at = CASE WHEN remote_item IS NOT NULL THEN ?2 ELSE last_played_at END,
                   sync_pending = remote_item IS NOT NULL
                 WHERE id = ?1",
                params![b, now_epoch],
            )?;
        }
        Ok(())
    }

    /// The book to go on with after `id`, among those in the same folder.
    pub fn next_book(&self, id: i64, sort: SortBy, include_finished: bool) -> Result<Option<Book>, LibraryError> {
        let c = self.conn();
        let Some(current) = get_book(&c, id)? else { return Ok(None) };
        let mut books = all_books(&c)?;
        books.retain(|b| b.folder_id == current.folder_id);
        // The book that just played is always first in this order: follow the titles instead.
        sort_level_books(&c, &mut books, current.folder_id, if sort == SortBy::Recent { SortBy::Title } else { sort })?;
        Ok(books.into_iter().skip_while(|b| b.id != id).skip(1).find(|b| include_finished || !b.finished))
    }

    pub fn chapters(&self, book_id: i64) -> Result<Vec<Chapter>, LibraryError> {
        Ok(read_chapters_of(&self.conn(), book_id)?)
    }

    /// Replaces the book's chapters, as read from its file or given by its server.
    pub fn set_chapters(&self, book_id: i64, chapters: &[Chapter]) -> Result<(), LibraryError> {
        let mut c = self.conn();
        let tx = c.transaction()?;
        // The book may have been removed while its chapters were being fetched.
        if get_book(&tx, book_id)?.is_some() {
            write_chapters(&tx, book_id, chapters)?;
            crate::cue::apply(&tx, book_id)?;
        }
        tx.commit()?;
        Ok(())
    }

    /// The book's audio files in play order: one, unless it's a volume.
    pub fn files(&self, book_id: i64) -> Result<Vec<AudioFile>, LibraryError> {
        let c = self.conn();
        match get_book(&c, book_id)? {
            Some(b) => Ok(files_of(&c, &b)?),
            None => Ok(Vec::new()),
        }
    }

    /// Adds one book made of several files, or returns the one already made from them.
    pub fn add_volume(&self, title: String, author: Option<String>, files: &[AudioFile], folder: Option<i64>) -> Result<Book, LibraryError> {
        let mut c = self.conn();
        let tx = c.transaction()?;
        let (id, _) = insert_volume(&tx, &title, author.as_deref(), files, folder)?;
        let book = get_book(&tx, id)?.ok_or(rusqlite::Error::QueryReturnedNoRows)?;
        tx.commit()?;
        Ok(book)
    }

    /// Joins local books into one, in the order given, keeping bookmarks and the place in the one
    /// played last. Server and cloud books can't be joined. Returns `None` when there's nothing to join.
    pub fn combine(&self, books: &[i64], title: String) -> Result<Option<Book>, LibraryError> {
        let mut c = self.conn();
        let tx = c.transaction()?;
        let mut parts = Vec::new();
        for id in books {
            match get_book(&tx, *id)? {
                Some(b) if b.remote_item.is_none() && !b.cloud => parts.push(b),
                _ => return Ok(None),
            }
        }
        if parts.len() < 2 {
            return Ok(None);
        }
        let mut files = Vec::new();
        let mut offsets = Vec::new();
        let mut offset = 0.0;
        for b in &parts {
            let own = files_of(&tx, b)?;
            offsets.push(offset);
            offset += own.iter().map(|f| f.duration_secs).sum::<f64>();
            files.extend(own);
        }
        // Joining a volume with more files starts from the same first file: free its address.
        tx.execute("UPDATE books SET uri = 'joining:' || uri WHERE id = ?1", [parts[0].id])?;
        let (id, added) = insert_volume(&tx, &title, parts[0].author.as_deref(), &files, parts[0].folder_id)?;
        if !added {
            return Ok(None);
        }
        let last = (0..parts.len()).filter(|&i| parts[i].last_played_at.is_some()).max_by_key(|&i| parts[i].last_played_at);
        if let Some(i) = last {
            tx.execute(
                "UPDATE books SET position = ?2, last_played_at = ?3, speed = ?4, finished = ?5 WHERE id = ?1",
                params![id, offsets[i] + parts[i].position_secs, parts[i].last_played_at, parts[i].speed, parts.iter().all(|b| b.finished)],
            )?;
        }
        for (b, offset) in parts.iter().zip(&offsets) {
            tx.execute("UPDATE bookmarks SET book_id = ?2, time = time + ?3 WHERE book_id = ?1", params![b.id, id, offset])?;
            crate::history::move_to_joined(&tx, b.id, id, *offset)?;
            crate::goals::forget_part(&tx, b.id, id)?;
            crate::pdfs::copy_to(&tx, b.id, id)?;
            crate::ebook::copy_to(&tx, b.id, id)?;
            crate::skips::copy_to(&tx, b.id, id)?;
            tx.execute("DELETE FROM books WHERE id = ?1", [b.id])?;
        }
        let book = get_book(&tx, id)?;
        tx.commit()?;
        Ok(book)
    }

    /// Turns a volume back into a folder with one book per file, keeping the place and the bookmarks.
    /// Returns the folder, or `None` if the book isn't a volume or is in the cloud.
    pub fn split_volume(&self, id: i64) -> Result<Option<i64>, LibraryError> {
        let mut c = self.conn();
        let tx = c.transaction()?;
        let Some(book) = get_book(&tx, id)?.filter(|b| b.uri.starts_with("volume:") && !b.cloud) else { return Ok(None) };
        tx.execute("INSERT INTO folders (name, parent_id) VALUES (?1, ?2)", params![book.title, book.folder_id])?;
        let folder = tx.last_insert_rowid();
        let files = files_of(&tx, &book)?;
        let mut start = 0.0;
        for (i, f) in files.iter().enumerate() {
            let end = start + f.duration_secs;
            let heard = book.finished || book.position_secs >= end;
            let position = if heard { f.duration_secs } else { (book.position_secs - start).max(0.0) };
            tx.execute(
                "INSERT OR IGNORE INTO books (title, author, uri, duration, position, speed, finished, last_played_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)",
                params![f.title, book.author, f.uri, f.duration_secs, position, book.speed, heard, book.last_played_at.filter(|_| position > 0.0 && !heard)],
            )?;
            let part: i64 = tx.query_row("SELECT id FROM books WHERE uri = ?1", [&f.uri], |r| r.get(0))?;
            tx.execute(
                "UPDATE books SET folder_id = ?2, (genre, genre_from) = (SELECT genre, genre_from FROM books WHERE id = ?3) WHERE id = ?1",
                params![part, folder, id],
            )?;
            if f.chapters.len() > 1 {
                write_chapters(&tx, part, &f.chapters)?;
            }
            tx.execute(
                "UPDATE bookmarks SET book_id = ?2, time = MAX(time - ?3, 0) WHERE book_id = ?1 AND (time < ?4 OR ?5)",
                params![id, part, start, end, i == files.len() - 1],
            )?;
            if i == 0 {
                crate::pdfs::copy_to(&tx, id, part)?;
                crate::ebook::copy_to(&tx, id, part)?;
            }
            crate::skips::copy_to(&tx, id, part)?;
            crate::history::move_to_part(&tx, id, part, start, end, i == files.len() - 1)?;
            start = end;
        }
        tx.execute("DELETE FROM books WHERE id = ?1", [id])?;
        tx.commit()?;
        Ok(Some(folder))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn lib() -> BookLibrary {
        BookLibrary::open(":memory:".into()).unwrap()
    }

    fn add(l: &BookLibrary, title: &str, secs: f64) -> i64 {
        l.add_book(title.into(), None, format!("file:{title}"), secs).unwrap().id
    }

    fn titles(s: &Shelf) -> Vec<&str> {
        s.books.iter().map(|b| b.title.as_str()).collect()
    }

    #[test]
    fn main_shelf_keeps_linked_folders_apart() {
        let l = lib();
        let linked = l.create_folder("Linked".into(), None).unwrap();
        let author = l.create_folder("Author".into(), Some(linked)).unwrap();
        let own = l.create_folder("Own".into(), None).unwrap();
        let [started, kept, idle, done, _loose, inside] = ["started", "kept", "idle", "done", "loose", "inside"].map(|t| add(&l, t, 100.0));
        l.move_items(&[started, kept, idle, done], &[], Some(author)).unwrap();
        l.move_items(&[inside], &[], Some(own)).unwrap();
        l.save_position(started, 50.0, 100.0, 10).unwrap();
        l.set_finished(&[done], true, 20).unwrap();
        let shelf = |filter, query: &str| l.main_shelf(&[linked], &[kept], SortBy::Recent, filter, query.into()).unwrap();

        let all = shelf(BookFilter::All, "");
        assert_eq!(titles(&all), ["started", "kept", "loose"]);
        assert_eq!(all.folders.iter().map(|f| f.name.as_str()).collect::<Vec<_>>(), ["Own"]);
        assert_eq!(titles(&shelf(BookFilter::InProgress, "")), ["started"]);
        assert_eq!(titles(&shelf(BookFilter::NotStarted, "")), ["inside", "kept", "loose"]);
        assert_eq!(titles(&shelf(BookFilter::Finished, "")), ["done"]);
        assert_eq!(titles(&shelf(BookFilter::All, "idle")), ["idle"]);
        assert_eq!(l.shelf(Some(author), SortBy::Title, BookFilter::All, "".into()).unwrap().books.len(), 4);
    }

    #[test]
    fn finds_a_folder_by_name() {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let a = l.create_folder("A".into(), None).unwrap();
        let b = l.create_folder("B".into(), Some(a)).unwrap();
        assert_eq!(l.folder_named("A".into(), None).unwrap(), Some(a));
        assert_eq!(l.folder_named("B".into(), Some(a)).unwrap(), Some(b));
        assert_eq!(l.folder_named("B".into(), None).unwrap(), None);
    }

    #[test]
    fn folders_hold_books_and_total_them() {
        let l = lib();
        let (a, b) = (add(&l, "Book 10", 100.0), add(&l, "Book 2", 300.0));
        let outer = l.create_folder("Series".into(), None).unwrap();
        let inner = l.create_folder("Part 1".into(), Some(outer)).unwrap();
        l.move_items(&[a], &[], Some(inner)).unwrap();
        l.move_items(&[b], &[], Some(outer)).unwrap();
        l.save_position(a, 100.0, 100.0, 5).unwrap();
        let top = l.shelf(None, SortBy::Title, BookFilter::All, "".into()).unwrap();
        assert!(top.books.is_empty());
        assert_eq!((top.folders[0].book_count, top.folders[0].progress), (2, 0.25));
        // Looked up by itself, as cars do with linked folders, it says the same.
        assert_eq!(l.folder(top.folders[0].id).unwrap().unwrap(), top.folders[0]);
        // Search looks through the folders below, a folder can't go into itself.
        assert_eq!(titles(&l.shelf(None, SortBy::Title, BookFilter::All, "book".into()).unwrap()), ["Book 2", "Book 10"]);
        assert_eq!(titles(&l.shelf(Some(inner), SortBy::Title, BookFilter::All, "book".into()).unwrap()), ["Book 10"]);
        assert_eq!(titles(&l.shelf(None, SortBy::Title, BookFilter::Finished, "book".into()).unwrap()), ["Book 10"]);
        // Found from the top, inside its folders, and without the folders themselves.
        let finished = l.shelf(None, SortBy::Title, BookFilter::Finished, "".into()).unwrap();
        assert_eq!((titles(&finished), finished.folders.len()), (vec!["Book 10"], 0));
        l.move_items(&[], &[outer], Some(inner)).unwrap();
        assert_eq!(l.folder(outer).unwrap().unwrap().parent_id, None);
        assert_eq!(l.folder_paths().unwrap()[1].name, "Series / Part 1");
        // Only the folder goes: its contents move up.
        l.delete_folder(outer, false).unwrap();
        assert_eq!(l.book(b).unwrap().unwrap().folder_id, None);
        assert_eq!(l.folder(inner).unwrap().unwrap().parent_id, None);
        assert_eq!(l.delete_folder(inner, true).unwrap(), [a]);
        assert_eq!(l.books().unwrap().len(), 1);
    }

    #[test]
    fn search_ignores_accents_and_case() {
        let l = lib();
        // The second title spells its accent as a separate character, as some files do.
        add(&l, "Gämma Störy", 1.0);
        add(&l, "Cafe\u{301} Noir", 1.0);
        let find = |q: &str| l.shelf(None, SortBy::Title, BookFilter::All, q.into()).unwrap().books.len();
        for q in ["gamma story", "GÄMMA", "gämma", "café", "CAFE"] {
            assert_eq!(find(q), 1, "{q}");
        }
        assert_eq!(find("delta"), 0);
    }

    #[test]
    fn combines_and_splits_without_losing_the_place() {
        let l = lib();
        let ids = [add(&l, "One", 100.0), add(&l, "Two", 200.0), add(&l, "Three", 50.0)];
        l.save_position(ids[0], 100.0, 100.0, 1).unwrap();
        l.save_position(ids[1], 30.0, 200.0, 2).unwrap();
        l.add_bookmark(ids[1], 20.0, Some("here".into())).unwrap();
        let inner = [Chapter { title: "a".into(), start: 0.0, duration: 20.0 }, Chapter { title: "b".into(), start: 20.0, duration: 30.0 }];
        l.set_chapters(ids[2], &inner).unwrap();

        let v = l.combine(&ids, "All".into()).unwrap().unwrap();
        assert_eq!((v.duration_secs, v.position_secs, v.finished), (350.0, 130.0, false));
        assert_eq!(l.books().unwrap().len(), 1);
        assert_eq!(l.bookmarks(v.id).unwrap()[0].time_secs, 120.0);
        let starts: Vec<f64> = l.chapters(v.id).unwrap().iter().map(|c| c.start).collect();
        assert_eq!(starts, [0.0, 100.0, 300.0, 320.0]);
        // A volume joins with more files too.
        let four = add(&l, "Four", 10.0);
        let v = l.combine(&[v.id, four], "More".into()).unwrap().unwrap();
        assert_eq!(l.files(v.id).unwrap().len(), 4);

        let folder = l.split_volume(v.id).unwrap().unwrap();
        let s = l.shelf(Some(folder), SortBy::Added, BookFilter::All, "".into()).unwrap();
        assert_eq!(titles(&s), ["Four", "Three", "Two", "One"]);
        assert_eq!(l.chapters(s.books[1].id).unwrap(), inner);
        assert_eq!((s.books[2].position_secs, s.books[2].finished, s.books[3].finished), (30.0, false, true));
        assert_eq!(l.bookmarks(s.books[2].id).unwrap()[0].time_secs, 20.0);
        assert_eq!(l.split_volume(four).unwrap(), None);
    }

    #[test]
    fn server_books_stay_out_of_volumes() {
        let l = lib();
        let a = add(&l, "A", 1.0);
        let r = l.add_remote_book(crate::servers::ServerKind::Audiobookshelf, "i".into(), "R".into(), None, 1.0).unwrap().id;
        assert_eq!(l.combine(&[a, r], "x".into()).unwrap(), None);
        assert_eq!(l.books().unwrap().len(), 2);
    }

    #[test]
    fn finishing_and_the_next_book() {
        let l = lib();
        let (a, b, c) = (add(&l, "A", 100.0), add(&l, "B", 100.0), add(&l, "C", 100.0));
        l.set_finished(&[b], true, 9).unwrap();
        assert_eq!(l.next_book(a, SortBy::Recent, false).unwrap().unwrap().id, c);
        assert_eq!(l.next_book(a, SortBy::Title, true).unwrap().unwrap().id, b);
        assert_eq!(l.next_book(c, SortBy::Title, true).unwrap(), None);
        let r = l.add_remote_book(crate::servers::ServerKind::Audiobookshelf, "i".into(), "R".into(), None, 100.0).unwrap().id;
        l.save_position(r, 50.0, 100.0, 1).unwrap();
        l.set_finished(&[r], true, 2).unwrap();
        l.set_finished(&[r], false, 3).unwrap();
        let r = l.book(r).unwrap().unwrap();
        assert_eq!((r.position_secs, r.finished, r.sync_pending, r.last_played_at), (49.0, false, true, Some(3)));
    }

    #[test]
    fn keeps_an_order_made_by_hand() {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let folder = l.create_folder("F".into(), None).unwrap();
        let other = l.create_folder("G".into(), None).unwrap();
        let ids: Vec<i64> = ["A", "B", "C"].iter().map(|t| l.add_book(t.to_string(), None, t.to_string(), 10.0).unwrap().id).collect();
        let titles = |level| -> String { l.shelf(level, SortBy::Manual, BookFilter::All, "".into()).unwrap().books.iter().map(|b| b.title.as_str()).collect() };
        assert!(!l.is_arranged(None).unwrap());
        assert_eq!(titles(None), "ABC");
        l.arrange(None, &[other, folder], &[ids[2], ids[0], ids[1]]).unwrap();
        assert!(l.is_arranged(None).unwrap());
        assert_eq!(titles(None), "CAB");
        assert_eq!(l.main_shelf(&[folder], &[], SortBy::Manual, BookFilter::All, "".into()).unwrap().books[0].title, "C");
        assert_eq!(l.shelf(None, SortBy::Manual, BookFilter::All, "".into()).unwrap().folders[0].id, other);
        assert_eq!(l.shelf(None, SortBy::Title, BookFilter::All, "".into()).unwrap().folders[0].id, folder);
        // The next book follows it, and a new one goes last.
        assert_eq!(l.next_book(ids[2], SortBy::Manual, true).unwrap().unwrap().title, "A");
        l.add_book("0".into(), None, "0".into(), 10.0).unwrap();
        assert_eq!(titles(None), "CAB0");
        // Each level has its own.
        l.move_items(&ids, &[], Some(folder)).unwrap();
        assert_eq!(titles(Some(folder)), "ABC");
        l.arrange(Some(folder), &[], &[ids[1], ids[0], ids[2], 999]).unwrap();
        l.delete_book(ids[0]).unwrap();
        assert_eq!(titles(Some(folder)), "BC");
        l.move_items(&ids[1..], &[], None).unwrap();
        assert_eq!(titles(None), "CB0");
    }
}
