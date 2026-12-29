//! When an alarm goes off next.

/// In how many days an alarm at `at` goes off, when it's `now` on `today`.  Both times are in minutes after midnight, and
/// `today` counts from Monday as 0.  `days` has a bit for each day it may go off on, Monday the lowest; none means the next chance.
#[uniffi::export]
pub fn days_until_alarm(today: u32, now: u32, at: u32, days: u32) -> u32 {
    let first = if at > now { 0 } else { 1 };
    // A week from today is the same day again.
    (first..=7).find(|d| days & 127 == 0 || days >> ((today + d) % 7) & 1 == 1).unwrap_or(first)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn finds_the_next_day() {
        let (monday, sunday, weekdays) = (0, 6, 0b0011111);
        assert_eq!(days_until_alarm(monday, 100, 420, 0), 0);
        assert_eq!(days_until_alarm(monday, 420, 420, 0), 1);
        assert_eq!(days_until_alarm(4, 500, 420, weekdays), 3);
        assert_eq!(days_until_alarm(4, 100, 420, weekdays), 0);
        assert_eq!(days_until_alarm(sunday, 500, 420, weekdays), 1);
        // Only on this day, and it's over for today.
        assert_eq!(days_until_alarm(sunday, 500, 420, 1 << sunday), 7);
    }
}
