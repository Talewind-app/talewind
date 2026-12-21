//! Talewind core: platform-independent audiobook logic.

pub mod sleep_timer;

/// A chapter within a book, in seconds.
#[derive(Debug, Clone, PartialEq)]
pub struct Chapter {
    pub title: String,
    pub start: f64,
    pub duration: f64,
}

/// Returns the index of the chapter containing `time`.
pub fn chapter_at(chapters: &[Chapter], time: f64) -> Option<usize> {
    chapters
        .iter()
        .position(|c| time >= c.start && time < c.start + c.duration)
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
