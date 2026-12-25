//! Chapters from .cue files, the small text files that come with audiobooks cut from CDs.

use crate::library::{BookLibrary, LibraryError};
use crate::pdfs::{bare, NamedFile};
use crate::shelves::{files_of, get_book, read_chapters_of, write_chapters};
use crate::Chapter;
use rusqlite::{params, Connection, OptionalExtension};
use std::collections::BTreeMap;

#[derive(Debug, Clone, uniffi::Record)]
pub struct CueFile {
    pub uri: String,
    pub name: String,
    pub data: Vec<u8>,
}

/// A chapter's start in one of the book's files.
#[derive(Debug, Clone, PartialEq)]
struct Mark {
    file: usize,
    title: String,
    start: f64,
}

/// One FILE of a .cue: its name, and the titles and starts of its tracks.
type Sheet = Vec<(String, Vec<(String, f64)>)>;

/// How a book uses its .cue files: found next to it, picked by the person, or turned off by them.
const FOUND: i64 = 0;
const PICKED: i64 = 1;
const OFF: i64 = 2;

pub(crate) fn prepare(c: &Connection) -> rusqlite::Result<()> {
    c.execute_batch(
        "CREATE TABLE IF NOT EXISTS book_cues (
           book_id INTEGER PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE,
           name TEXT NOT NULL,
           marks TEXT NOT NULL,
           -- The chapters the book had without the .cue; null while the .cue isn't used.
           own TEXT,
           kind INTEGER NOT NULL
         );
         CREATE TABLE IF NOT EXISTS cue_files (
           uri TEXT PRIMARY KEY,
           book_id INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE
         );",
    )
}

/// Call after the book's chapters were written anew.  Returns whether they now come from the .cue.
pub(crate) fn apply(c: &Connection, book_id: i64) -> rusqlite::Result<bool> {
    let row = c
        .query_row("SELECT marks, kind FROM book_cues WHERE book_id = ?1", [book_id], |r| Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?)))
        .optional()?;
    let (Some((marks, kind)), Some(book)) = (row, get_book(c, book_id)?) else { return Ok(false) };
    let own = read_chapters_of(c, book_id)?;
    let files: Vec<(String, f64)> = files_of(c, &book)?.into_iter().map(|f| (f.title, f.duration_secs)).collect();
    let chapters = chapters_from(&marks_from(&marks), &files);
    // One that was only found doesn't replace better chapters.
    let used = kind != OFF && !chapters.is_empty() && (kind == PICKED || chapters.len() > own.len());
    if used {
        write_chapters(c, book_id, &chapters)?;
    }
    let own = used.then(|| serde_json::to_string(&own.iter().map(|o| (&o.title, o.start, o.duration)).collect::<Vec<_>>()).unwrap_or_default());
    c.execute("UPDATE book_cues SET own = ?2 WHERE book_id = ?1", params![book_id, own])?;
    Ok(used)
}

/// Puts back the chapters the book had by itself.
fn restore(c: &Connection, book_id: i64) -> rusqlite::Result<()> {
    let own: Option<Option<String>> = c.query_row("SELECT own FROM book_cues WHERE book_id = ?1", [book_id], |r| r.get(0)).optional()?;
    if let Some(own) = own.flatten() {
        let own: Vec<(String, f64, f64)> = serde_json::from_str(&own).unwrap_or_default();
        let own: Vec<Chapter> = own.into_iter().map(|(title, start, duration)| Chapter { title, start, duration }).collect();
        write_chapters(c, book_id, &own)?;
        c.execute("UPDATE book_cues SET own = NULL WHERE book_id = ?1", [book_id])?;
    }
    Ok(())
}

fn marks_from(kept: &str) -> Vec<Mark> {
    let all: Vec<(usize, String, f64)> = serde_json::from_str(kept).unwrap_or_default();
    all.into_iter().map(|(file, title, start)| Mark { file, title, start }).collect()
}

fn keep(c: &Connection, book_id: i64, cues: &[CueFile], marks: &[Mark], kind: i64) -> rusqlite::Result<bool> {
    restore(c, book_id)?;
    let name = if cues.len() == 1 { cues[0].name.clone() } else { format!("{} .cue files", cues.len()) };
    let marks: Vec<_> = marks.iter().map(|m| (m.file, &m.title, m.start)).collect();
    let marks = serde_json::to_string(&marks).unwrap_or_default();
    c.execute("INSERT OR REPLACE INTO book_cues (book_id, name, marks, kind) VALUES (?1, ?2, ?3, ?4)", params![book_id, name, marks, kind])?;
    apply(c, book_id)
}

#[uniffi::export]
impl BookLibrary {
    /// Whether any of these .cue files still has to be read.
    pub fn has_new_cues(&self, uris: Vec<String>) -> Result<bool, LibraryError> {
        let c = self.conn();
        let mut s = c.prepare("SELECT 1 FROM cue_files WHERE uri = ?1")?;
        for u in uris {
            if !s.exists([u])? {
                return Ok(true);
            }
        }
        Ok(false)
    }

    /// Takes chapters from .cue files in the same folder as these audio files.
    pub fn note_cues_beside(&self, audio: Vec<NamedFile>, cues: Vec<CueFile>) -> Result<(), LibraryError> {
        let mut c = self.conn();
        let tx = c.transaction()?;
        let mut books: BTreeMap<i64, Vec<(usize, String)>> = BTreeMap::new();
        for a in &audio {
            let place: Option<(i64, usize)> = tx
                .query_row(
                    "SELECT book_id, (SELECT COUNT(*) FROM book_files b WHERE b.book_id = f.book_id AND b.idx < f.idx) FROM book_files f WHERE uri = ?1
                     UNION SELECT id, 0 FROM books WHERE uri = ?1",
                    [&a.uri],
                    |r| Ok((r.get(0)?, r.get::<_, i64>(1)? as usize)),
                )
                .optional()?;
            if let Some((book, file)) = place {
                books.entry(book).or_default().push((file, a.name.clone()));
            }
        }
        let alone = books.len() == 1;
        for (book, files) in books {
            let mut used = Vec::new();
            let mut marks = Vec::new();
            for cue in &cues {
                let found = marks_in(cue, &files, alone);
                if !found.is_empty() {
                    marks.extend(found);
                    used.push(cue.clone());
                }
            }
            if used.is_empty() {
                continue;
            }
            for cue in &used {
                tx.execute("INSERT OR REPLACE INTO cue_files (uri, book_id) VALUES (?1, ?2)", params![cue.uri, book])?;
            }
            let kind: Option<i64> = tx.query_row("SELECT kind FROM book_cues WHERE book_id = ?1", [book], |r| r.get(0)).optional()?;
            if kind.is_none_or(|k| k == FOUND) {
                keep(&tx, book, &used, &marks, FOUND)?;
            }
        }
        tx.commit()?;
        Ok(())
    }

    /// Takes chapters from .cue files the person picked.  `names` are the names of the book's audio files, in
    /// order.  False, and nothing changes, when they don't fit the book.
    pub fn use_cues(&self, book: i64, names: Vec<String>, cues: Vec<CueFile>) -> Result<bool, LibraryError> {
        let files: Vec<_> = names.into_iter().enumerate().collect();
        let marks: Vec<Mark> = cues.iter().flat_map(|cue| marks_in(cue, &files, true)).collect();
        if marks.is_empty() {
            return Ok(false);
        }
        let mut c = self.conn();
        let tx = c.transaction()?;
        let fits = keep(&tx, book, &cues, &marks, PICKED)?;
        if fits {
            tx.commit()?;
        }
        Ok(fits)
    }

    /// The name of the .cue file the book's chapters come from; null when they're its own.
    pub fn cue_in_use(&self, book: i64) -> Result<Option<String>, LibraryError> {
        Ok(self.conn().query_row("SELECT name FROM book_cues WHERE book_id = ?1 AND own IS NOT NULL", [book], |r| r.get(0)).optional()?)
    }

    /// Goes back to the book's own chapters, for good.
    pub fn drop_cues(&self, book: i64) -> Result<(), LibraryError> {
        let mut c = self.conn();
        let tx = c.transaction()?;
        restore(&tx, book)?;
        tx.execute("UPDATE book_cues SET kind = ?2 WHERE book_id = ?1", [book, OFF])?;
        tx.commit()?;
        Ok(())
    }
}

/// The chapters a .cue gives for these files of one book.  `alone` when it can't be about another book.
fn marks_in(cue: &CueFile, files: &[(usize, String)], alone: bool) -> Vec<Mark> {
    let sheet = parse(&decode(&cue.data));
    let named = |name: &str| files.iter().find(|(_, f)| bare(f) == bare(name)).map(|f| f.0);
    let mut marks = Vec::new();
    for (i, (name, tracks)) in sheet.iter().enumerate() {
        // The name inside is often from before the book was converted or renamed.
        let file = named(name).or_else(|| match sheet.len() {
            1 => named(&cue.name).or((alone && files.len() == 1).then(|| files[0].0)),
            n => (alone && n == files.len()).then_some(i),
        });
        if let Some(file) = file {
            marks.extend(tracks.iter().map(|(title, start)| Mark { file, title: title.clone(), start: *start }));
        }
    }
    marks
}

/// Whole-book chapters.  Empty when the marks are for another recording, or while a file's length isn't known.
fn chapters_from(marks: &[Mark], files: &[(String, f64)]) -> Vec<Chapter> {
    if marks.is_empty() || files.iter().any(|f| f.1 <= 0.0) || marks.iter().any(|m| files.get(m.file).is_none_or(|f| m.start >= f.1)) {
        return Vec::new();
    }
    let mut starts: Vec<(String, f64)> = Vec::new();
    let mut offset = 0.0;
    for (i, (title, duration)) in files.iter().enumerate() {
        let mut own: Vec<&Mark> = marks.iter().filter(|m| m.file == i).collect();
        own.sort_by(|a, b| a.start.total_cmp(&b.start));
        own.dedup_by(|b, a| b.start - a.start < 0.5);
        // The first one often starts a moment into the file.
        let late = own.first().is_none_or(|m| m.start > 5.0);
        if late {
            starts.push((title.clone(), offset));
        }
        starts.extend(own.iter().enumerate().map(|(n, m)| (m.title.clone(), offset + if n == 0 && !late { 0.0 } else { m.start })));
        offset += duration;
    }
    let ends: Vec<f64> = starts.iter().skip(1).map(|s| s.1).chain([offset]).collect();
    starts
        .into_iter()
        .zip(ends)
        .enumerate()
        .map(|(i, ((title, start), end))| Chapter { title: if title.is_empty() { format!("Chapter {}", i + 1) } else { title }, start, duration: end - start })
        .collect()
}

fn parse(text: &str) -> Sheet {
    let mut sheet: Sheet = Vec::new();
    let mut title = String::new();
    for line in text.lines().map(str::trim) {
        let (word, rest) = line.split_once(char::is_whitespace).unwrap_or((line, ""));
        match word.to_ascii_uppercase().as_str() {
            "FILE" => {
                let name = quoted(rest).unwrap_or_else(|| rest.rsplit_once(' ').map_or(rest, |r| r.0));
                sheet.push((name.rsplit(['/', '\\']).next().unwrap_or(name).to_string(), Vec::new()));
            }
            "TRACK" => title.clear(),
            "TITLE" => title = quoted(rest).unwrap_or(rest).trim().to_string(),
            "INDEX" => {
                let mut parts = rest.split_whitespace();
                let first = parts.next().and_then(|n| n.parse::<u32>().ok()) == Some(1);
                if let (true, Some(at), Some(file)) = (first, parts.next().and_then(time), sheet.last_mut()) {
                    file.1.push((std::mem::take(&mut title), at));
                }
            }
            _ => {}
        }
    }
    sheet.retain(|f| !f.1.is_empty());
    sheet
}

fn quoted(s: &str) -> Option<&str> {
    let (from, to) = (s.find('"')?, s.rfind('"')?);
    s.get(from + 1..to)
}

/// Minutes, seconds, and frames of which 75 make a second.
fn time(s: &str) -> Option<f64> {
    let parts: Vec<u32> = s.split(':').map(|p| p.parse().ok()).collect::<Option<_>>()?;
    match parts[..] {
        [m, s, f] => Some(m as f64 * 60.0 + s as f64 + f as f64 / 75.0),
        _ => None,
    }
}

/// Newer ones are UTF-8 or UTF-16, older ones are in the Western Windows alphabet.
pub(crate) fn decode(data: &[u8]) -> String {
    let wide = |d: &[u8], f: fn([u8; 2]) -> u16| String::from_utf16_lossy(&d.chunks_exact(2).map(|p| f([p[0], p[1]])).collect::<Vec<_>>());
    match data {
        [0xFF, 0xFE, rest @ ..] => wide(rest, u16::from_le_bytes),
        [0xFE, 0xFF, rest @ ..] => wide(rest, u16::from_be_bytes),
        _ => {
            let data = data.strip_prefix(&[0xEF, 0xBB, 0xBF]).unwrap_or(data);
            const SPECIAL: &str = "€\u{81}‚ƒ„…†‡ˆ‰Š‹Œ\u{8D}Ž\u{8F}\u{90}‘’“”•–—˜™š›œ\u{9D}žŸ";
            std::str::from_utf8(data).map(str::to_string).unwrap_or_else(|_| {
                data.iter().map(|&b| if (0x80..0xA0).contains(&b) { SPECIAL.chars().nth(b as usize - 0x80).unwrap_or('?') } else { b as char }).collect()
            })
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::chapters::AudioFile;

    const DUNE: &str = "REM GENRE Speech\nPERFORMER \"Frank Herbert\"\nTITLE \"Dune\"\nFILE \"D:\\rips\\Dune.wav\" WAVE\n  TRACK 01 AUDIO\n    TITLE \"The \"Box\"\"\n    INDEX 01 00:00:33\n  TRACK 02 AUDIO\n    TITLE \"Arrakis\"\n    INDEX 00 01:29:00\n    INDEX 01 01:30:00\n  TRACK 03 AUDIO\n    INDEX 01 100:00:15\n";

    fn cue(name: &str, text: &str) -> CueFile {
        CueFile { uri: format!("u:{name}"), name: name.into(), data: text.into() }
    }

    fn named(n: &str) -> NamedFile {
        NamedFile { uri: format!("u:{n}"), name: n.into() }
    }

    fn file(n: &str, secs: f64) -> AudioFile {
        AudioFile { uri: format!("u:{n}"), title: n.into(), duration_secs: secs, chapters: vec![] }
    }

    fn library(names: &[&str]) -> (BookLibrary, Vec<i64>) {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let ids = names.iter().map(|n| l.add_book(n.to_string(), None, format!("u:{n}"), 7000.0).unwrap().id).collect();
        (l, ids)
    }

    fn list(l: &BookLibrary, id: i64) -> Vec<(String, f64, f64)> {
        l.chapters(id).unwrap().into_iter().map(|c| (c.title, c.start, c.duration)).collect()
    }

    fn two(name: &str) -> String {
        format!("FILE \"{name}\" MP3\nTRACK 01 AUDIO\nTITLE \"A\"\nINDEX 01 00:00:00\nTRACK 02 AUDIO\nTITLE \"B\"\nINDEX 01 00:10:00")
    }

    #[test]
    fn a_cue_next_to_a_book_gives_its_chapters() {
        let (l, ids) = library(&["Dune (converted).m4b"]);
        let c = cue("Dune.cue", DUNE);
        assert!(l.has_new_cues(vec![c.uri.clone()]).unwrap());
        l.note_cues_beside(vec![named("Dune (converted).m4b")], vec![c.clone()]).unwrap();
        let want: [(String, f64, f64); 3] = [("The \"Box\"".into(), 0.0, 90.0), ("Arrakis".into(), 90.0, 5910.2), ("Chapter 3".into(), 6000.2, 999.8)];
        for (got, want) in list(&l, ids[0]).iter().zip(&want) {
            assert!(got.0 == want.0 && (got.1 - want.1).abs() < 0.01 && (got.2 - want.2).abs() < 0.01, "{got:?} {want:?}");
        }
        assert_eq!(list(&l, ids[0]).len(), 3);
        assert!(!l.has_new_cues(vec![c.uri]).unwrap());
        assert_eq!(l.cue_in_use(ids[0]).unwrap().as_deref(), Some("Dune.cue"));
    }

    #[test]
    fn better_chapters_stay_and_refreshing_keeps_the_cue() {
        let (l, ids) = library(&["Dune.m4b"]);
        let own: Vec<Chapter> = (0..5).map(|i| Chapter { title: format!("Own {i}"), start: i as f64 * 100.0, duration: 100.0 }).collect();
        l.set_chapters(ids[0], &own).unwrap();
        l.note_cues_beside(vec![named("Dune.m4b")], vec![cue("Dune.cue", DUNE)]).unwrap();
        assert_eq!((list(&l, ids[0]).len(), l.cue_in_use(ids[0]).unwrap()), (5, None));
        // Read from the file again, without chapters this time.
        l.set_chapters(ids[0], &own[..1]).unwrap();
        assert_eq!(list(&l, ids[0]).len(), 3);
        l.drop_cues(ids[0]).unwrap();
        assert_eq!(list(&l, ids[0])[0].0, "Own 0");
        l.note_cues_beside(vec![named("Dune.m4b")], vec![cue("Dune.cue", DUNE)]).unwrap();
        l.set_chapters(ids[0], &own).unwrap();
        assert_eq!(list(&l, ids[0]).len(), 5);
        // Picked by the person, it does replace them.  Another pick doesn't lose the book's own.
        for _ in 0..2 {
            assert!(l.use_cues(ids[0], vec!["Dune.m4b".into()], vec![cue("x.cue", DUNE)]).unwrap());
        }
        assert_eq!(list(&l, ids[0]).len(), 3);
        l.drop_cues(ids[0]).unwrap();
        assert_eq!(list(&l, ids[0]).len(), 5);
    }

    #[test]
    fn one_for_another_recording_changes_nothing() {
        let l = BookLibrary::open(":memory:".into()).unwrap();
        let id = l.add_book("Short".into(), None, "u:Short.mp3".into(), 60.0).unwrap().id;
        for text in [DUNE, "not a cue", ""] {
            assert!(!l.use_cues(id, vec!["Short.mp3".into()], vec![cue("a.cue", text)]).unwrap());
        }
        assert!(list(&l, id).is_empty() && l.cue_in_use(id).unwrap().is_none());
    }

    #[test]
    fn names_tell_books_in_one_folder_apart() {
        let (l, ids) = library(&["One.mp3", "Two.mp3", "Three.mp3"]);
        let audio = ["One.mp3", "Two.mp3", "Three.mp3"].map(named).to_vec();
        l.note_cues_beside(audio, vec![cue("a.cue", &two("two.wav")), cue("ONE.cue", &two("image.bin")), cue("b.cue", &two("zzz.wav"))]).unwrap();
        assert_eq!(ids.iter().map(|&i| list(&l, i).len()).collect::<Vec<_>>(), [2, 2, 0]);
    }

    #[test]
    fn books_in_several_files() {
        let (l, ids) = library(&["01.mp3", "02.mp3", "03.mp3"]);
        let id = l.combine(&ids, "Whole".into()).unwrap().unwrap().id;
        l.set_files(id, &[file("01.mp3", 100.0), file("02.mp3", 200.0), file("03.mp3", 50.0)]).unwrap();
        let audio = ["01.mp3", "02.mp3", "03.mp3"].map(named).to_vec();
        l.note_cues_beside(audio, vec![cue("02.cue", &two("02.wav")), cue("01.cue", &two("01.wav"))]).unwrap();
        let got: Vec<(String, f64)> = list(&l, id).into_iter().map(|c| (c.0, c.1)).collect();
        assert_eq!(got[..4], [("A".into(), 0.0), ("B".into(), 10.0), ("A".into(), 100.0), ("B".into(), 110.0)]);
        assert_eq!((got.len(), got[4].1), (5, 300.0));
        // One .cue that lists every file under older names.
        let all = ["x.wav", "y.wav", "z.wav"].map(two).join("\n");
        let names = || vec!["01.mp3".into(), "02.mp3".into(), "03.mp3".into()];
        assert!(l.use_cues(id, names(), vec![cue("all.cue", &all)]).unwrap());
        assert_eq!(list(&l, id).len(), 6);
    }

    #[test]
    fn reads_old_and_new_alphabets() {
        let text = "FILE a.wav WAVE\nTRACK 01 AUDIO\nTITLE \"Élan – fin\"\nINDEX 01 00:00:00";
        let wide: Vec<u8> = [0xFF, 0xFE].into_iter().chain(text.encode_utf16().flat_map(u16::to_le_bytes)).collect();
        let old: Vec<u8> = text.chars().map(|c| if c == '–' { 0x96 } else { c as u32 as u8 }).collect();
        for data in [wide, old, text.as_bytes().to_vec(), [&[0xEF, 0xBB, 0xBF], text.as_bytes()].concat()] {
            assert_eq!(parse(&decode(&data)), [("a.wav".to_string(), vec![("Élan – fin".to_string(), 0.0)])]);
        }
    }
}
