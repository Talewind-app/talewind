//! PDFs that belong to books, such as the maps and tables an audiobook refers to.

use crate::library::{BookLibrary, LibraryError};
use rusqlite::{params, Connection, OptionalExtension};
use std::collections::BTreeSet;

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct BookPdf {
    pub id: i64,
    pub book_id: i64,
    /// Where it is: an address on the phone, or `server:` and the server's name for the file.
    pub uri: String,
    pub name: String,
    /// The page it was last open at, from 0.
    pub page: u32,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct NamedFile {
    pub uri: String,
    pub name: String,
}

pub(crate) fn prepare(c: &Connection) -> rusqlite::Result<()> {
    c.execute_batch(
        "CREATE TABLE IF NOT EXISTS book_pdfs (
           id INTEGER PRIMARY KEY AUTOINCREMENT,
           book_id INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE,
           uri TEXT NOT NULL,
           name TEXT NOT NULL,
           page INTEGER NOT NULL DEFAULT 0,
           removed INTEGER NOT NULL DEFAULT 0,
           UNIQUE (book_id, uri)
         );",
    )
}

/// Books that are joined or split keep their PDFs.
pub(crate) fn copy_to(c: &Connection, from: i64, to: i64) -> rusqlite::Result<()> {
    c.execute("INSERT OR IGNORE INTO book_pdfs (book_id, uri, name, page, removed) SELECT ?2, uri, name, page, removed FROM book_pdfs WHERE book_id = ?1", [from, to])?;
    Ok(())
}

const COLUMNS: &str = "SELECT id, book_id, uri, name, page FROM book_pdfs";

fn row(r: &rusqlite::Row) -> rusqlite::Result<BookPdf> {
    Ok(BookPdf { id: r.get(0)?, book_id: r.get(1)?, uri: r.get(2)?, name: r.get(3)?, page: r.get(4)? })
}

#[uniffi::export]
impl BookLibrary {
    pub fn pdfs(&self, book: i64) -> Result<Vec<BookPdf>, LibraryError> {
        let c = self.conn();
        let mut s = c.prepare(&format!("{COLUMNS} WHERE book_id = ?1 AND NOT removed ORDER BY name COLLATE NOCASE, id"))?;
        let all = s.query_map([book], row)?.collect::<Result<_, _>>()?;
        Ok(all)
    }

    /// Those of every book.
    pub fn all_pdfs(&self) -> Result<Vec<BookPdf>, LibraryError> {
        let c = self.conn();
        let mut s = c.prepare(&format!("{COLUMNS} WHERE NOT removed"))?;
        let all = s.query_map([], row)?.collect::<Result<_, _>>()?;
        Ok(all)
    }

    /// PDFs the person picked for a book.
    pub fn add_pdf(&self, book: i64, file: NamedFile) -> Result<(), LibraryError> {
        self.conn().execute(
            "INSERT INTO book_pdfs (book_id, uri, name) VALUES (?1, ?2, ?3) ON CONFLICT (book_id, uri) DO UPDATE SET removed = 0",
            params![book, file.uri, file.name],
        )?;
        Ok(())
    }

    /// PDFs that were found with a book.  Ones the person removed don't come back.
    pub fn note_pdfs(&self, book: i64, files: Vec<NamedFile>) -> Result<(), LibraryError> {
        let c = self.conn();
        for f in files {
            c.execute("INSERT OR IGNORE INTO book_pdfs (book_id, uri, name) VALUES (?1, ?2, ?3)", params![book, f.uri, f.name])?;
        }
        Ok(())
    }

    /// PDFs in the same folder as these audio files.  With several books there, only names tell which one they belong to.
    pub fn note_pdfs_beside(&self, audio: Vec<NamedFile>, pdfs: Vec<NamedFile>) -> Result<(), LibraryError> {
        let mut owners = Vec::new();
        {
            let c = self.conn();
            let mut s = c.prepare("SELECT id FROM books WHERE uri = ?1 UNION SELECT book_id FROM book_files WHERE uri = ?1")?;
            for a in &audio {
                if let Some(id) = s.query_row([&a.uri], |r| r.get::<_, i64>(0)).optional()? {
                    owners.push((id, bare(&a.name)));
                }
            }
        }
        let books: BTreeSet<i64> = owners.iter().map(|o| o.0).collect();
        for p in pdfs {
            let name = bare(&p.name);
            let owner = if books.len() == 1 {
                books.first().copied()
            } else {
                // "Dune 2 maps" belongs to "Dune 2", not to "Dune".
                owners.iter().filter(|(_, a)| !a.is_empty() && name.starts_with(a.as_str())).max_by_key(|(_, a)| a.len()).map(|o| o.0)
            };
            if let Some(id) = owner {
                self.note_pdfs(id, vec![p])?;
            }
        }
        Ok(())
    }

    /// The file itself stays where it is.
    pub fn remove_pdf(&self, id: i64) -> Result<(), LibraryError> {
        self.conn().execute("UPDATE book_pdfs SET removed = 1 WHERE id = ?1", [id])?;
        Ok(())
    }

    pub fn set_pdf_page(&self, id: i64, page: u32) -> Result<(), LibraryError> {
        self.conn().execute("UPDATE book_pdfs SET page = ?2 WHERE id = ?1", params![id, page])?;
        Ok(())
    }
}

/// A file name for comparing: no ending, spaces or punctuation.
pub(crate) fn bare(name: &str) -> String {
    let stem = name.rsplit_once('.').map_or(name, |(s, _)| s);
    stem.chars().filter(|c| c.is_alphanumeric()).flat_map(char::to_lowercase).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn f(name: &str) -> NamedFile {
        NamedFile { uri: format!("u:{name}"), name: name.into() }
    }

    fn library(names: &[&str]) -> (BookLibrary, Vec<i64>) {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let ids = names.iter().map(|n| l.add_book(n.to_string(), None, format!("u:{n}"), 10.0).unwrap().id).collect();
        (l, ids)
    }

    fn names(l: &BookLibrary, id: i64) -> Vec<String> {
        l.pdfs(id).unwrap().into_iter().map(|p| p.name).collect()
    }

    #[test]
    fn a_single_book_gets_every_pdf_beside_it() {
        let (l, ids) = library(&["Dune.m4b"]);
        for _ in 0..2 {
            l.note_pdfs_beside(vec![f("Dune.m4b"), f("unknown.mp3")], vec![f("maps.pdf"), f("Appendix.pdf")]).unwrap();
        }
        assert_eq!(names(&l, ids[0]), ["Appendix.pdf", "maps.pdf"]);
    }

    #[test]
    fn names_tell_books_in_one_folder_apart() {
        let (l, ids) = library(&["Dune.m4b", "Dune 2.m4b", "Emma.mp3"]);
        let audio = || vec![f("Dune.m4b"), f("Dune 2.m4b"), f("Emma.mp3")];
        l.note_pdfs_beside(audio(), vec![f("dune-2 maps.pdf"), f("Dune.pdf"), f("Read me.pdf")]).unwrap();
        assert_eq!((names(&l, ids[0]), names(&l, ids[1]), names(&l, ids[2])), (vec!["Dune.pdf".into()], vec!["dune-2 maps.pdf".into()], vec![]));
    }

    #[test]
    fn removed_ones_only_come_back_by_hand() {
        let (l, ids) = library(&["Dune.m4b"]);
        l.note_pdfs(ids[0], vec![f("maps.pdf")]).unwrap();
        let pdf = l.pdfs(ids[0]).unwrap().remove(0);
        l.set_pdf_page(pdf.id, 4).unwrap();
        l.remove_pdf(pdf.id).unwrap();
        l.note_pdfs(ids[0], vec![f("maps.pdf")]).unwrap();
        assert!(names(&l, ids[0]).is_empty() && l.all_pdfs().unwrap().is_empty());
        l.add_pdf(ids[0], f("maps.pdf")).unwrap();
        assert_eq!(l.pdfs(ids[0]).unwrap(), [BookPdf { page: 4, ..pdf }]);
        l.delete_book(ids[0]).unwrap();
        assert!(l.all_pdfs().unwrap().is_empty());
    }

    #[test]
    fn joined_books_keep_theirs() {
        let (l, ids) = library(&["One.mp3", "Two.mp3"]);
        l.note_pdfs(ids[0], vec![f("a.pdf"), f("both.pdf")]).unwrap();
        l.note_pdfs(ids[1], vec![f("b.pdf"), f("both.pdf")]).unwrap();
        let joined = l.combine(&ids, "Whole".into()).unwrap().unwrap();
        assert_eq!(names(&l, joined.id), ["a.pdf", "b.pdf", "both.pdf"]);
    }
}
