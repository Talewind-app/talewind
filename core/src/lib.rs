//! Talewind core: platform-independent audiobook logic.

uniffi::setup_scaffolding!();

pub mod backup;
pub mod chapters;
pub mod cloud;
pub mod goals;
pub mod alarm;
pub mod hardcover;
pub mod history;
pub mod stats;
pub mod cue;
pub mod ebook;
pub mod library;
pub mod music;
pub mod sends;
pub mod skips;
pub mod pdfs;
pub mod notes;
pub mod opml;
pub mod podcasts;
pub mod linked;
pub mod report;
pub mod servers;
pub mod shelves;
pub mod sleep_timer;
pub mod stretch;

/// A chapter within a book, in seconds.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Chapter {
    pub title: String,
    pub start: f64,
    pub duration: f64,
}

/// Returns the index of the chapter playing at `time`: the last one that has started. `None` only
/// without chapters.
#[uniffi::export]
pub fn chapter_at(chapters: &[Chapter], time: f64) -> Option<u32> {
    if chapters.is_empty() {
        return None;
    }
    Some(chapters.iter().rposition(|c| time >= c.start).unwrap_or(0) as u32)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn finds_chapter() {
        let ch = vec![
            Chapter { title: "1".into(), start: 0.0, duration: 10.0 },
            Chapter { title: "2".into(), start: 10.0, duration: 10.0 },
        ];
        assert_eq!(chapter_at(&ch, 10.0), Some(1));
        assert_eq!(chapter_at(&ch, 25.0), Some(1));
        assert_eq!(chapter_at(&[], 25.0), None);
    }
}
