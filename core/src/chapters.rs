//! Chapters inside audio files (MP4/M4B chapter tracks and lists, ID3 `CHAP` frames in MP3s), and
//! what the player needs to know about them.

use crate::Chapter;
use std::io::{Read, Seek, SeekFrom};

/// One audio file of a book, with the chapters found inside it.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct AudioFile {
    pub uri: String,
    pub title: String,
    pub duration_secs: f64,
    /// Relative to the start of the file.
    pub chapters: Vec<Chapter>,
}

/// Reads the chapters of an open audio file. Takes ownership of `fd` and closes it. A file without
/// chapters, that can't be read or that can't seek (some cloud providers) gives an empty list.
#[cfg(unix)]
#[uniffi::export]
pub fn read_chapters(fd: i32, duration_secs: f64) -> Vec<Chapter> {
    use std::os::fd::FromRawFd;
    if fd < 0 {
        return Vec::new();
    }
    // SAFETY: the caller hands the descriptor over (`detachFd` on Android).
    let file = unsafe { std::fs::File::from_raw_fd(fd) };
    chapters_in(&mut std::io::BufReader::new(file), duration_secs)
}

fn chapters_in(reader: &mut (impl Read + Seek), duration_secs: f64) -> Vec<Chapter> {
    let mut head = [0u8; 12];
    if reader.seek(SeekFrom::Start(0)).and_then(|_| reader.read_exact(&mut head)).and_then(|_| reader.rewind()).is_err() {
        return Vec::new();
    }
    let starts = if &head[4..8] == b"ftyp" { mp4_starts(reader) } else if &head[..3] == b"ID3" { id3_starts(reader) } else { Vec::new() };
    from_starts(starts, duration_secs)
}

fn mp4_starts(reader: &mut (impl Read + Seek)) -> Vec<(f64, String)> {
    let cfg = mp4ameta::ReadConfig { read_meta_items: false, read_image_data: false, ..mp4ameta::ReadConfig::DEFAULT };
    let Ok(tag) = mp4ameta::Tag::read_with(reader, &cfg) else { return Vec::new() };
    // The track is what Apple's own tools write; the older list stops at 255 chapters.
    let found = if tag.chapter_track().len() >= tag.chapter_list().len() { tag.chapter_track() } else { tag.chapter_list() };
    found.iter().map(|c| (c.start.as_secs_f64(), c.title.clone())).collect()
}

fn id3_starts(reader: &mut (impl Read + Seek)) -> Vec<(f64, String)> {
    let Ok(tag) = id3::Tag::read_from2(reader) else { return Vec::new() };
    tag.chapters()
        .map(|c| {
            let title = c.frames.iter().find(|f| f.id() == "TIT2").and_then(|f| f.content().text()).unwrap_or_default();
            (c.start_time as f64 / 1000.0, title.to_owned())
        })
        .collect()
}

/// Turns start times into chapters that cover the file without gaps, so there's always a current one.
fn from_starts(mut starts: Vec<(f64, String)>, duration_secs: f64) -> Vec<Chapter> {
    starts.sort_by(|a, b| a.0.total_cmp(&b.0));
    if duration_secs > 0.0 {
        starts.retain(|s| s.0 < duration_secs - 0.05);
    }
    starts.dedup_by(|b, a| b.0 - a.0 < 0.05);
    if let Some(first) = starts.first_mut() {
        first.0 = 0.0;
    }
    let ends: Vec<f64> = starts.iter().skip(1).map(|s| s.0).chain([duration_secs]).collect();
    starts
        .into_iter()
        .zip(ends)
        .enumerate()
        .map(|(i, ((start, title), end))| {
            let title = title.trim_matches(|c: char| c.is_whitespace() || c == '\0').to_owned();
            Chapter { title: if title.is_empty() { format!("Chapter {}", i + 1) } else { title }, start, duration: (end - start).max(0.0) }
        })
        .collect()
}

/// The chapters of a book made of several files: each file's own chapters, or the file as one chapter.
pub(crate) fn chapters_of_files(files: &[AudioFile]) -> Vec<Chapter> {
    let mut offset = 0.0;
    let mut all = Vec::new();
    for f in files {
        if f.chapters.len() > 1 {
            all.extend(f.chapters.iter().map(|c| Chapter { start: c.start + offset, ..c.clone() }));
        } else {
            all.push(Chapter { title: f.title.clone(), start: offset, duration: f.duration_secs });
        }
        offset += f.duration_secs;
    }
    // One file without chapters of its own has nothing to choose between.
    if all.len() > 1 { all } else { Vec::new() }
}

/// How far to step back when playback resumes: BookPlayer's smart rewind. It grows with the time away
/// (all of `max_secs` after an hour), and never goes before the chapter or past the time away.
#[uniffi::export]
pub fn smart_rewind(position_secs: f64, chapter_start_secs: f64, away_secs: f64, max_secs: f64) -> f64 {
    const THRESHOLD: f64 = 3600.0;
    const MIN: f64 = 2.0;
    if max_secs <= 0.0 {
        return 0.0;
    }
    let away = away_secs.max(0.0);
    let eased = 1.0 - (1.0 - away.min(THRESHOLD) / THRESHOLD).powi(4);
    let rewind = (eased * max_secs).max(MIN).min(away).min(position_secs - chapter_start_secs);
    if rewind < 0.1 { 0.0 } else { rewind }
}

/// Whether the files of one folder are the parts of one book: they share an album tag, or only the
/// numbers in their names differ.
#[uniffi::export]
pub fn is_one_book(names: &[String], albums: &[String]) -> bool {
    if names.len() < 2 {
        return false;
    }
    let same = |v: &[String]| v.len() == names.len() && !v[0].trim().is_empty() && v.iter().all(|s| s == &v[0]);
    let stems: Vec<String> = names.iter().map(|n| n.chars().filter(|c| c.is_alphabetic()).flat_map(char::to_lowercase).collect()).collect();
    // Names that are only numbers ("01.mp3") have no letters left but their extension.
    same(albums) || stems.iter().all(|s| s == &stems[0])
}

/// Compares names the way people number files: "Part 2" before "Part 10".
pub(crate) fn natural_cmp(a: &str, b: &str) -> std::cmp::Ordering {
    use std::cmp::Ordering::Equal;
    let (a, b) = (a.to_lowercase(), b.to_lowercase());
    let (mut x, mut y) = (a.as_str(), b.as_str());
    loop {
        let (Some(cx), Some(cy)) = (x.chars().next(), y.chars().next()) else { return x.len().cmp(&y.len()) };
        if cx.is_ascii_digit() && cy.is_ascii_digit() {
            let split = |s: &str| s.find(|c: char| !c.is_ascii_digit()).unwrap_or(s.len());
            let ((nx, rx), (ny, ry)) = (x.split_at(split(x)), y.split_at(split(y)));
            let (tx, ty) = (nx.trim_start_matches('0'), ny.trim_start_matches('0'));
            match tx.len().cmp(&ty.len()).then_with(|| tx.cmp(ty)) {
                Equal => (x, y) = (rx, ry),
                o => return o,
            }
        } else if cx == cy {
            (x, y) = (&x[cx.len_utf8()..], &y[cy.len_utf8()..]);
        } else {
            return cx.cmp(&cy);
        }
    }
}

/// Puts file names in the order they play.
#[uniffi::export]
pub fn play_order(names: &[String]) -> Vec<u32> {
    let mut order: Vec<u32> = (0..names.len() as u32).collect();
    order.sort_by(|&a, &b| natural_cmp(&names[a as usize], &names[b as usize]));
    order
}

#[cfg(test)]
mod tests {
    use super::*;
    use id3::TagLike;
    use std::io::Cursor;

    fn strings(v: &[&str]) -> Vec<String> {
        v.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn reads_id3_chapters() {
        let mut tag = id3::Tag::new();
        for (i, (start, end)) in [(0, 60_000), (60_000, 100_000)].into_iter().enumerate() {
            let mut frames = Vec::new();
            if i == 0 {
                frames.push(id3::Frame::text("TIT2", "Opening"));
            }
            tag.add_frame(id3::frame::Chapter { element_id: format!("c{i}"), start_time: start, end_time: end, start_offset: 0, end_offset: 0, frames });
        }
        let mut file = Vec::new();
        tag.write_to(&mut file, id3::Version::Id3v24).unwrap();
        file.extend([0xFF, 0xFB, 0, 0]);
        let ch = chapters_in(&mut Cursor::new(file), 100.0);
        assert_eq!(ch, vec![
            Chapter { title: "Opening".into(), start: 0.0, duration: 60.0 },
            Chapter { title: "Chapter 2".into(), start: 60.0, duration: 40.0 },
        ]);
    }

    #[test]
    fn unreadable_files_have_no_chapters() {
        assert!(chapters_in(&mut Cursor::new(b"abc".to_vec()), 10.0).is_empty());
        assert!(chapters_in(&mut Cursor::new(b"\0\0\0\x18ftypM4B \0\0\0\0junkjunkjunk".to_vec()), 10.0).is_empty());
        assert!(chapters_in(&mut Cursor::new(b"ID3\x04\0\0\0\0\0\0\0\0\0\0".to_vec()), 10.0).is_empty());
    }

    #[test]
    fn files_become_chapters() {
        let f = |t: &str, d, chapters| AudioFile { uri: t.into(), title: t.into(), duration_secs: d, chapters };
        let inner = from_starts(vec![(0.0, "x".into()), (4.0, "y".into())], 10.0);
        let all = chapters_of_files(&[f("a", 5.0, vec![]), f("b", 10.0, inner), f("c", 1.0, vec![])]);
        let got: Vec<_> = all.iter().map(|c| (c.title.as_str(), c.start, c.duration)).collect();
        assert_eq!(got, [("a", 0.0, 5.0), ("x", 5.0, 4.0), ("y", 9.0, 6.0), ("c", 15.0, 1.0)]);
        assert!(chapters_of_files(&[f("a", 5.0, vec![])]).is_empty());
    }

    #[test]
    fn rewinds_more_after_longer_breaks() {
        assert_eq!(smart_rewind(100.0, 0.0, 1.0, 30.0), 1.0);
        assert_eq!(smart_rewind(100.0, 0.0, 20.0, 30.0), 2.0);
        assert_eq!(smart_rewind(100.0, 0.0, 9999.0, 30.0), 30.0);
        assert_eq!(smart_rewind(100.0, 95.0, 9999.0, 30.0), 5.0);
        assert_eq!(smart_rewind(95.01, 95.0, 9999.0, 30.0), 0.0);
        assert_eq!(smart_rewind(100.0, 0.0, 9999.0, 0.0), 0.0);
    }

    #[test]
    fn orders_and_groups_names() {
        assert_eq!(play_order(&strings(&["Part 10.mp3", "part 2.mp3", "Part 01.mp3"])), [2, 1, 0]);
        assert!(is_one_book(&strings(&["01.mp3", "02.mp3"]), &strings(&["", ""])));
        assert!(is_one_book(&strings(&["Intro.mp3", "End.mp3"]), &strings(&["Dune", "Dune"])));
        assert!(!is_one_book(&strings(&["Dune.m4b", "Emma.m4b"]), &strings(&["Dune", "Emma"])));
        assert!(!is_one_book(&strings(&["Dune.m4b"]), &strings(&["Dune"])));
    }
}
