//! Talewind core: platform-independent audiobook logic.

uniffi::setup_scaffolding!();

pub mod audiobookshelf;
pub mod library;
pub mod sleep_timer;

/// A chapter within a book, in seconds.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Chapter {
    pub title: String,
    pub start: f64,
    pub duration: f64,
}

/// Returns the index of the chapter containing `time`.
#[uniffi::export]
pub fn chapter_at(chapters: &[Chapter], time: f64) -> Option<u32> {
    chapters
        .iter()
        .position(|c| time >= c.start && time < c.start + c.duration)
        .map(|i| i as u32)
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
        assert_eq!(chapter_at(&ch, 25.0), None);
    }
}
