//! Whether a surface is redrawing quickly enough to ask for the display's full refresh rate.
//!
//! Left to itself Android lowers the panel to 60 Hz while a game draws fewer than 60 frames a
//! second, and a client waiting for frame callbacks then gets only about 30 of them through.
//! A surface is quick after [`FRAMES`] new buffers within [`ENTER`]; it stays so while they fit
//! in [`STAY`]; a pause of [`PAUSE`] (a blinking cursor, a page that stopped) forgets it all.

use std::{
    collections::VecDeque,
    time::{Duration, Instant},
};

const FRAMES: usize = 20;
const ENTER: Duration = Duration::from_secs(1);
const STAY: Duration = Duration::from_secs(2);
pub const PAUSE: Duration = Duration::from_millis(400);

#[derive(Default)]
pub struct Pace {
    times: VecDeque<Instant>,
    quick: bool,
}

impl Pace {
    /// A new buffer shown at `now`: whether the surface is redrawing quickly.
    pub fn buffer(&mut self, now: Instant) -> bool {
        if self.times.back().is_some_and(|&last| now.duration_since(last) >= PAUSE) {
            self.times.clear();
            self.quick = false;
        }
        if self.times.len() == FRAMES {
            self.times.pop_front();
        }
        self.times.push_back(now);
        let limit = if self.quick { STAY } else { ENTER };
        self.quick = self.times.len() == FRAMES && now.duration_since(self.times[0]) <= limit;
        self.quick
    }

    /// Whether no buffer has come for [`PAUSE`] by `now`: then it all starts again.
    pub fn idle(&mut self, now: Instant) -> bool {
        let idle = self.times.back().is_none_or(|&last| now.duration_since(last) >= PAUSE);
        if idle {
            self.times.clear();
            self.quick = false;
        }
        idle
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// `n` buffers, `ms` apart, starting `ms` after `*t`; the last answer.
    fn feed(p: &mut Pace, t: &mut Instant, n: usize, ms: u64) -> bool {
        let mut quick = false;
        for _ in 0..n {
            *t += Duration::from_millis(ms);
            quick = p.buffer(*t);
        }
        quick
    }

    #[test]
    fn a_game_is_quick_after_enough_frames() {
        let (mut p, mut t) = (Pace::default(), Instant::now());
        assert!(!feed(&mut p, &mut t, FRAMES - 1, 30));
        assert!(feed(&mut p, &mut t, 1, 30));
    }

    #[test]
    fn typing_and_a_blinking_cursor_are_not_quick() {
        let (mut p, mut t) = (Pace::default(), Instant::now());
        assert!(!feed(&mut p, &mut t, 100, 100));
        assert!(!feed(&mut p, &mut t, 100, 500));
    }

    #[test]
    fn a_pause_forgets_it() {
        let (mut p, mut t) = (Pace::default(), Instant::now());
        assert!(feed(&mut p, &mut t, FRAMES, 16));
        assert!(!feed(&mut p, &mut t, 1, 500));
        assert!(!feed(&mut p, &mut t, FRAMES - 2, 16));
        assert!(feed(&mut p, &mut t, 1, 16));
    }

    #[test]
    fn a_surface_that_stops_is_idle() {
        let (mut p, mut t) = (Pace::default(), Instant::now());
        assert!(feed(&mut p, &mut t, FRAMES, 16));
        assert!(!p.idle(t + Duration::from_millis(100)));
        assert!(p.idle(t + PAUSE));
        assert!(!feed(&mut p, &mut t, 1, 16));
    }

    #[test]
    fn a_hitch_or_a_slower_spell_keeps_it() {
        let (mut p, mut t) = (Pace::default(), Instant::now());
        assert!(feed(&mut p, &mut t, FRAMES, 30));
        assert!(feed(&mut p, &mut t, 1, 300));
        assert!(feed(&mut p, &mut t, 100, 80));
        assert!(!feed(&mut p, &mut t, 100, 150));
    }
}
