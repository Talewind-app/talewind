//! Sleep timer state, mirroring BookPlayer's off / countdown / end-of-chapter model.

#[derive(Debug, Clone, PartialEq, uniffi::Enum)]
pub enum SleepTimer {
    Off,
    Countdown { remaining_secs: u32 },
    EndOfChapter,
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
