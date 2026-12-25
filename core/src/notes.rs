//! A book's bookmarks and notes as text, to keep somewhere else.

use crate::library::{Bookmark, BookmarkKind};
use crate::{chapter_at, Chapter};

/// The person's own bookmarks, with the chapter, the time and the note of each. `None` without any.
#[uniffi::export]
pub fn bookmarks_as_text(title: String, author: Option<String>, bookmarks: Vec<Bookmark>, chapters: Vec<Chapter>) -> Option<String> {
    let mut out = title.trim().to_string();
    if let Some(a) = author.as_deref().map(str::trim).filter(|a| !a.is_empty()) {
        out += &format!("\nby {a}");
    }
    out += "\n";
    let mut own: Vec<_> = bookmarks.into_iter().filter(|b| b.kind == BookmarkKind::User).collect();
    if own.is_empty() {
        return None;
    }
    own.sort_by(|a, b| a.time_secs.total_cmp(&b.time_secs));
    for b in own {
        out += &format!("\n{}", clock(b.time_secs));
        if let Some(i) = chapter_at(&chapters, b.time_secs) {
            let name = chapters[i as usize].title.trim();
            out += &if name.is_empty() { format!(", Chapter {}", i + 1) } else { format!(", {name}") };
        }
        out += "\n";
        if let Some(n) = b.note.as_deref().map(str::trim).filter(|n| !n.is_empty()) {
            out += &format!("{n}\n");
        }
    }
    Some(out)
}

fn clock(secs: f64) -> String {
    let s = secs.max(0.0) as u64;
    if s >= 3600 { format!("{}:{:02}:{:02}", s / 3600, s / 60 % 60, s % 60) } else { format!("{}:{:02}", s / 60, s % 60) }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mark(time_secs: f64, note: Option<&str>, kind: BookmarkKind) -> Bookmark {
        Bookmark { id: 0, book_id: 1, time_secs, note: note.map(Into::into), kind }
    }

    #[test]
    fn writes_own_bookmarks_in_order() {
        let chapters = [("The Pier", 0.0), (" ", 60.0)].map(|(t, start)| Chapter { title: t.into(), start, duration: 60.0 });
        let marks = vec![
            mark(3725.9, Some(" Two\nlines "), BookmarkKind::User),
            mark(5.0, None, BookmarkKind::User),
            mark(7.0, None, BookmarkKind::Skip),
            mark(8.0, None, BookmarkKind::Sleep),
        ];
        let text = bookmarks_as_text("Harbor".into(), Some("Ann".into()), marks, chapters.to_vec()).unwrap();
        assert_eq!(text, "Harbor\nby Ann\n\n0:05, The Pier\n\n1:02:05, Chapter 2\nTwo\nlines\n");
    }

    #[test]
    fn works_without_chapters_or_an_author_and_says_when_there_is_nothing() {
        let text = bookmarks_as_text("Harbor".into(), Some(" ".into()), vec![mark(61.0, Some("Hm"), BookmarkKind::User)], vec![]);
        assert_eq!(text.unwrap(), "Harbor\n\n1:01\nHm\n");
        assert_eq!(bookmarks_as_text("Harbor".into(), None, vec![mark(1.0, None, BookmarkKind::Skip)], vec![]), None);
    }
}
