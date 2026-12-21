//! Sleep timer state, mirroring BookPlayer's off / countdown / end-of-chapter model.

#[derive(Debug, Clone, PartialEq)]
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
