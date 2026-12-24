//! The sleep timer: BookPlayer's off / countdown / end-of-chapter model, how it fades out, when it
//! starts by itself, and telling a shake of the phone from a bump.

use std::sync::Mutex;

use crate::Chapter;

#[derive(Debug, Clone, PartialEq, uniffi::Enum)]
pub enum SleepTimer {
    Off,
    Countdown { remaining_secs: u32 },
    /// Stops when this many chapters have ended.
    EndOfChapters { count: u32 },
}

impl SleepTimer {
    /// Advances a countdown by one second. Returns true when playback should pause.
    pub fn tick(&mut self) -> bool {
        if let SleepTimer::Countdown { remaining_secs } = self {
            *remaining_secs = remaining_secs.saturating_sub(1);
            if *remaining_secs == 0 {
                *self = SleepTimer::Off;
                return true;
            }
        }
        false
    }
}

/// Kotlin-friendly tick: returns the new state and whether to pause.
#[derive(uniffi::Record)]
pub struct TickResult {
    pub state: SleepTimer,
    pub should_pause: bool,
}

#[uniffi::export]
pub fn sleep_timer_tick(state: SleepTimer) -> TickResult {
    let mut s = state;
    let should_pause = s.tick();
    TickResult { state: s, should_pause }
}

/// How loud to play with `left_secs` to go, fading over the last `fade_secs`. Never quite silent, so
/// it can still be heard that the book is about to stop.
#[uniffi::export]
pub fn sleep_volume(left_secs: f64, fade_secs: f64) -> f32 {
    if fade_secs <= 0.0 || left_secs >= fade_secs {
        return 1.0;
    }
    (left_secs / fade_secs).max(0.05) as f32
}

/// Where an end-of-chapter timer stops: the `count`th chapter end after `position_secs`. None when
/// that's the end of the book or past it, because the book stops there by itself.
#[uniffi::export]
pub fn sleep_chapter_end(chapters: &[Chapter], position_secs: f64, count: u32) -> Option<f64> {
    chapters.iter().map(|c| c.start).filter(|&s| s > position_secs).nth(count.max(1) as usize - 1)
}

/// How many chapters end until the timer stops, for a stop from [`sleep_chapter_end`].
#[uniffi::export]
pub fn sleep_chapters_left(chapters: &[Chapter], position_secs: f64, stop_secs: Option<f64>) -> u32 {
    let ends = chapters.iter().filter(|c| c.start > position_secs && stop_secs.is_none_or(|at| c.start < at)).count();
    ends as u32 + 1
}

/// Whether an hour of the day falls in the hours the timer starts by itself, which may go past
/// midnight. The same hour twice means all day.
#[uniffi::export]
pub fn in_sleep_hours(hour: u32, from: u32, until: u32) -> bool {
    if from < until { (from..until).contains(&hour) } else { hour >= from || hour < until }
}

/// Tells a shake from a bump or a step: strong pushes back and forth, quickly after each other.
#[derive(uniffi::Object)]
pub struct ShakeDetector {
    state: Mutex<Shaking>,
}

#[derive(Default)]
struct Shaking {
    /// The steady part of what the sensor feels, which is gravity.
    gravity: Option<[f32; 3]>,
    last_push: [f32; 3],
    /// When the current run of pushes started and last went on, and how many there were.
    started_ms: i64,
    pushed_ms: i64,
    pushes: u32,
    quiet_until_ms: i64,
}

#[uniffi::export]
impl ShakeDetector {
    #[uniffi::constructor]
    pub fn new() -> Self {
        Self { state: Mutex::default() }
    }

    /// Takes one accelerometer reading in m/s², and returns true once when it completes a shake.
    /// `strength` is how hard each push must be, without gravity.
    pub fn feel(&self, x: f32, y: f32, z: f32, at_ms: i64, strength: f32) -> bool {
        const PUSHES: u32 = 4;
        const WITHIN_MS: i64 = 1500;
        const PAUSE_MS: i64 = 500;
        const QUIET_MS: i64 = 2000;
        let mut s = self.state.lock().unwrap();
        let now = [x, y, z];
        let gravity = s.gravity.get_or_insert(now);
        for i in 0..3 {
            gravity[i] += 0.05 * (now[i] - gravity[i]);
        }
        let push: [f32; 3] = std::array::from_fn(|i| now[i] - gravity[i]);
        let dot = |a: [f32; 3], b: [f32; 3]| a.iter().zip(b).map(|(a, b)| a * b).sum::<f32>();
        if at_ms < s.quiet_until_ms || dot(push, push) < strength * strength {
            return false;
        }
        if s.pushes == 0 || at_ms - s.pushed_ms > PAUSE_MS || at_ms - s.started_ms > WITHIN_MS {
            s.pushes = 1;
            s.started_ms = at_ms;
        } else if dot(push, s.last_push) < 0.0 {
            s.pushes += 1;
        } else {
            return false; // Still the same push.
        }
        s.last_push = push;
        s.pushed_ms = at_ms;
        if s.pushes < PUSHES {
            return false;
        }
        s.pushes = 0;
        s.quiet_until_ms = at_ms + QUIET_MS;
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn countdown_ends() {
        let mut t = SleepTimer::Countdown { remaining_secs: 2 };
        assert!(!t.tick());
        assert!(t.tick());
        assert_eq!(t, SleepTimer::Off);
    }

    #[test]
    fn fades_over_the_last_seconds() {
        assert_eq!(sleep_volume(31.0, 30.0), 1.0);
        assert_eq!(sleep_volume(15.0, 30.0), 0.5);
        assert_eq!(sleep_volume(0.0, 30.0), 0.05);
        assert_eq!(sleep_volume(1.0, 0.0), 1.0);
    }

    #[test]
    fn stops_after_as_many_chapters_as_asked() {
        let chapters: Vec<Chapter> =
            [0.0, 100.0, 200.0].map(|start| Chapter { title: String::new(), start, duration: 100.0 }).into();
        assert_eq!(sleep_chapter_end(&chapters, 95.0, 1), Some(100.0));
        assert_eq!(sleep_chapter_end(&chapters, 95.0, 2), Some(200.0));
        assert_eq!(sleep_chapter_end(&chapters, 95.0, 3), None);
        assert_eq!(sleep_chapter_end(&chapters, 100.0, 1), Some(200.0));
        assert_eq!(sleep_chapter_end(&chapters, 250.0, 1), None);

        assert_eq!(sleep_chapters_left(&chapters, 95.0, Some(200.0)), 2);
        assert_eq!(sleep_chapters_left(&chapters, 100.0, Some(200.0)), 1);
        assert_eq!(sleep_chapters_left(&chapters, 95.0, None), 3);
        assert_eq!(sleep_chapters_left(&chapters, 250.0, None), 1);
    }

    #[test]
    fn hours_can_pass_midnight() {
        assert!(in_sleep_hours(23, 21, 6) && in_sleep_hours(5, 21, 6));
        assert!(!in_sleep_hours(6, 21, 6) && !in_sleep_hours(20, 21, 6));
        assert!(in_sleep_hours(13, 13, 15) && !in_sleep_hours(15, 13, 15));
        assert!(in_sleep_hours(3, 8, 8));
    }

    /// Feeds 3 seconds of readings, 50 a second, and counts the shakes.
    fn shakes(strength: f32, feel: impl Fn(f32) -> [f32; 3]) -> usize {
        let d = ShakeDetector::new();
        (0..150).filter(|i| { let [x, y, z] = feel(*i as f32 / 50.0); d.feel(x, y, z, i * 20, strength) }).count()
    }

    #[test]
    fn a_shake_counts_and_everyday_movement_does_not() {
        use std::f32::consts::TAU;
        let wave = |size: f32, per_sec: f32| move |t: f32| [size * (TAU * per_sec * t).sin(), 0.0, 9.8];
        assert!(shakes(10.0, wave(20.0, 4.0)) >= 1);
        assert_eq!(shakes(10.0, wave(6.0, 2.0)), 0); // Walking.
        assert_eq!(shakes(10.0, |_| [0.0, 0.0, 9.8]), 0); // Lying still.
        assert_eq!(shakes(10.0, |t| if t < 0.1 { [30.0, 0.0, 9.8] } else { [0.0, 0.0, 9.8] }), 0); // One bump.
        assert_eq!(shakes(10.0, |t| if t < 1.0 { [0.0, 0.0, 9.8] } else { [0.0, 9.8, 0.0] }), 0); // Turned over.
    }
}
