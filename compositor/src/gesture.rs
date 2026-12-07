//! The touch gesture recogniser.
//!
//! A pure state machine: touch events and a clock go in, [`Action`]s come out. It knows nothing of
//! Smithay or of surfaces; the caller says how the window under the first finger is handled
//! ([`Handling`]) and replays the actions. Positions are logical px, times are CLOCK_MONOTONIC ms
//! truncated to `u32` (the clock of Android's `eventTime`); wrap-around is handled.
//!
//! Timers do not need frames: [`Recognizer::deadline`] says when [`Recognizer::poll`] has
//! something to do, and every `touch` first runs the deadlines that fell before the event.
//!
//! One finger in direct touch: the touch is held back until it is clearly
//! not a tap. Lifted before `TAP_MS`: a click (a second quick tap clicks where the first did).
//! Moved before `TAP_MS`: the touch goes on from where and when it began. Still for `RING_MS`: a
//! ring, filling until `FULL_MS`, when a right-click is sent. Lifted with the ring showing: a
//! click. Moved with the ring showing: a mouse drag (`Kestrel`, `Pointer`) or the touch from the
//! press position (`Own`). Two fingers in `Kestrel`: a scroll or a pinch, nothing sent in the
//! first `TWO_HOLD_MS` after the second finger landed. In `Own`, `Plain` and `Skip` a second
//! finger releases the held first one and everything passes as touch.

use crate::input::TouchKind;

/// A tap: down and up within this (longer is a touch or a ring).
pub const TAP_MS: u32 = 250;
/// The ring appears this long after the press.
pub const RING_MS: u32 = 250;
/// The ring is full, and the right-click goes, this long after the press.
pub const FULL_MS: u32 = 600;
/// Two taps: the second within this of the first lift.
pub const DOUBLE_MS: u32 = 350;
/// The second tap of a pair is still "at the same place" within this (logical px).
pub const PAIR_SLOP: f64 = 24.0;
/// Two fingers become a scroll or a pinch after this much travel of the midpoint or distance.
pub const TWO_START: f64 = 12.0;
/// Nothing is sent for two fingers until this long after the second one landed.
pub const TWO_HOLD_MS: u32 = 100;
/// One wheel notch per this fraction of change of the distance between two fingers.
pub const PINCH_STEP: f64 = 0.12;
/// A scroll lifted faster than this (px/s) coasts.
pub const COAST_MIN: f64 = 300.0;
/// A coast ends after this long.
pub const COAST_MAX_MS: u32 = 1500;

/// `Own` and `Skip` (the Touch shell; `Plain` apps keep their three fingers, the app side takes none over): a second finger landing soon after the first may be the start of three fingers (the app side takes those
/// over: a menu, the panel), so the downs of the first two wait for a cancel until this long after the first finger
/// landed: the app side's candidate window (`THREE_WINDOW_MS`, the third finger lands within it) and a margin of 60 ms, for a third
/// finger at the end of the window whose event or cancel arrives late under load.
/// A finger that moves or lifts ends the wait at once, so only two fingers resting still are delayed.
pub const THREE_HOLD_MS: u32 = 360;
/// The third finger of such a gesture lands within this of the first (the app side's candidate window).
pub const THREE_WINDOW_MS: u32 = 300;

/// A second finger this soon after the first one's touch went still makes two fingers.
const LATE_SECOND_MS: u32 = 60;
const COAST_STEP_MS: u32 = 8;
const COAST_DECAY: f64 = 0.95;
const COAST_STOP: f64 = 30.0;
/// Velocity of a lift is measured over this window.
const VELOCITY_MS: u32 = 100;

type P = (f64, f64);

/// How the window under the first finger takes touch; fixed when that finger lands.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Handling {
    /// Kestrel's gestures: click, ring, mouse drag, two-finger scroll and pinch.
    Kestrel,
    /// The app's own touch handling, plus the ring and the click rules.
    Own,
    /// None of the gestures: touch is released at `TAP_MS`, taps click.
    Plain,
    /// Touch shell surfaces and Kestrel's title bars: no ring, touches pass, taps click.
    Skip,
    /// A window that takes no touch (GNOME's viewer): everything goes out as mouse.
    Pointer,
    /// A header bar of a nested desktop's window, or a window whose app takes no touch (Wine's): one finger
    /// goes as the mouse (as `Pointer`), a second one makes two fingers (scroll, pinch) as in `Kestrel`.
    Header,
}

impl Handling {
    /// One finger goes out as the mouse.
    fn mouse(self) -> bool {
        matches!(self, Handling::Pointer | Handling::Header)
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Action {
    /// A touch for the app: `at` and `time` of this event (of the press for a released one).
    Touch { kind: TouchKind, id: i32, at: P, time: u32 },
    /// A left click. `at` is where this tap landed; when `double_at` is `Some(p)` this is the
    /// second tap of a pair and the click goes to `p`, where the first one did.
    Click { at: P, double_at: Option<P> },
    RightClick { at: P },
    /// A left-button drag: press at `at` (the press position), then moves, then release.
    DragStart { at: P },
    DragMove { at: P },
    DragEnd,
    /// Scroll by this much midpoint travel (positive: the fingers went right / down; the content
    /// follows them); `at` is the midpoint, where the pointer should be.
    Scroll { at: P, dx: f64, dy: f64 },
    /// The scroll ended (or was cancelled): axis stop.
    ScrollStop,
    /// The scroll was lifted at this velocity (px/s) and now coasts: `poll` sends the steps.
    Coast { vx: f64, vy: f64 },
    /// Ctrl + wheel, this many notches (positive: fingers apart, zoom in), at the midpoint.
    Zoom { at: P, notches: i32 },
    /// Release Ctrl (the pinch ended or was cancelled).
    CtrlUp,
    /// Show the ring at `at`; it appears at `start_ms` and is full at `full_ms` (clock ms).
    Ring { at: P, start_ms: u32, full_ms: u32 },
    RingOff,
    /// A haptic tick.
    Tick,
    HidePointer,
    /// A double tap or a held drag ended at `at`: it may have selected text (the bubble).
    /// `began_ms` is when it began (the first tap's lift, or the press of the drag) and `end_ms`
    /// when it ended, on the recogniser's clock.
    SelectionGesture { at: P, began_ms: u32, end_ms: u32 },
}

#[derive(Debug, Clone, Copy, PartialEq)]
enum TwoKind {
    Scroll,
    Pinch,
}

#[derive(Debug)]
struct Two {
    a: i32,
    b: i32,
    /// When the second finger landed.
    t2: u32,
    start_mid: P,
    start_dist: f64,
    kind: Option<TwoKind>,
    /// The hold-back is over and the kind is fixed: the first output has been considered.
    flushed: bool,
    /// The input frame being collected: its time, which fingers have reported at that time
    /// (bit 0: `a`, bit 1: `b`), and whether it still waits for the other finger. Scroll and zoom
    /// are decided once per frame, from both fingers' positions at that time, never from one
    /// finger having moved and the other not yet.
    frame_time: u32,
    frame_seen: u8,
    frame_open: bool,
    sent_mid: P,
    zoom_sent: i32,
    scrolled: bool,
    zoomed: bool,
    samples: Vec<(u32, P)>,
}

#[derive(Debug)]
enum State {
    Idle,
    /// One finger, its touch held back. `ring`: the ring is showing.
    Held { id: i32, down: P, t0: u32, ring: bool },
    /// `Own` or `Skip`, two or more fingers landed soon enough to be the start of three: their downs are held back (until
    /// `until`, `THREE_HOLD_MS` after the first landed) so that a takeover reaches the app with no press.
    Pending { downs: Vec<(i32, P, u32)>, until: u32 },
    /// Touches pass. `only`: just that finger (the others are ignored); `None`: all.
    Forward { only: Option<i32> },
    /// A mouse drag follows this finger.
    Drag { id: i32, t0: u32 },
    Two(Box<Two>),
    /// Nothing more is emitted until every finger has lifted.
    Dead,
}

#[derive(Debug)]
struct Coast {
    vx: f64,
    vy: f64,
    at: P,
    last: u32,
    start: u32,
}

#[derive(Debug)]
pub struct Recognizer {
    slop: f64,
    state: State,
    handling: Handling,
    fingers: Vec<(i32, P)>,
    last_tap: Option<(u32, P)>,
    coast: Option<Coast>,
    last_time: u32,
    /// When a single finger's held touch was released (it moved) in `Kestrel`: a second finger
    /// landing soon after is still a two-finger gesture.
    released_at: u32,
}

impl Default for Recognizer {
    fn default() -> Self {
        Self::new()
    }
}

fn dist(a: P, b: P) -> f64 {
    (a.0 - b.0).hypot(a.1 - b.1)
}

fn mid(a: P, b: P) -> P {
    ((a.0 + b.0) / 2.0, (a.1 + b.1) / 2.0)
}

/// `now` is at or past `t` (clock wrap-around safe).
fn reached(now: u32, t: u32) -> bool {
    now.wrapping_sub(t) as i32 >= 0
}

fn since(now: u32, t: u32) -> u32 {
    now.wrapping_sub(t)
}

fn touch_action(out: &mut Vec<Action>, kind: TouchKind, id: i32, at: P, time: u32) {
    out.push(Action::Touch { kind, id, at, time });
}

impl Recognizer {
    pub fn new() -> Self {
        Recognizer {
            slop: 8.0,
            state: State::Idle,
            handling: Handling::Plain,
            fingers: Vec::new(),
            last_tap: None,
            coast: None,
            last_time: 0,
            released_at: 0,
        }
    }

    /// A gesture is in progress or coasting (fingers down, a coast running).
    pub fn active(&self) -> bool {
        !self.fingers.is_empty() || self.coast.is_some() || !matches!(self.state, State::Idle)
    }

    /// A coast is running (it outlives the fingers).
    pub fn coasting(&self) -> bool {
        self.coast.is_some()
    }

    /// The movement that makes a finger "moved", in logical px (8 dp, scaled by the caller).
    pub fn set_slop(&mut self, logical_px: f64) {
        self.slop = logical_px;
    }

    /// The next time `poll` has something to do, if any.
    pub fn deadline(&self) -> Option<u32> {
        if let Some(c) = &self.coast {
            return Some(c.last.wrapping_add(COAST_STEP_MS));
        }
        match &self.state {
            State::Held { t0, ring, .. } => Some(t0.wrapping_add(if *ring { FULL_MS } else { TAP_MS })),
            State::Two(t) if t.kind.is_some() && !t.flushed => Some(t.t2.wrapping_add(TWO_HOLD_MS)),
            State::Pending { until, .. } => Some(*until),
            _ => None,
        }
    }

    /// Runs the deadlines up to `time_ms`: the ring, the right-click, a held touch released, the
    /// first output of two fingers, coasting steps.
    pub fn poll(&mut self, time_ms: u32) -> Vec<Action> {
        let mut out = Vec::new();
        self.last_time = time_ms;
        self.advance(time_ms, &mut out);
        out
    }

    /// Ends everything as a `TouchKind::Cancel` does (focus lost, the pan took the fingers):
    /// ring off, drag, Ctrl and scroll ended, forwarded touches cancelled.
    pub fn cancel(&mut self, time_ms: u32) -> Vec<Action> {
        let mut out = Vec::new();
        self.last_time = time_ms;
        self.reset(time_ms, &mut out);
        out
    }

    /// One touch event. `handling` is asked once, when the first finger lands, and kept for the
    /// gesture.
    pub fn touch(
        &mut self,
        kind: TouchKind,
        id: i32,
        at: (f64, f64),
        time_ms: u32,
        handling: impl FnOnce() -> Handling,
    ) -> Vec<Action> {
        let mut out = Vec::new();
        self.last_time = time_ms;
        self.advance(time_ms, &mut out);
        match kind {
            TouchKind::Cancel => self.reset(time_ms, &mut out),
            TouchKind::Down => self.down(id, at, time_ms, handling, &mut out),
            TouchKind::Motion => self.motion(id, at, time_ms, &mut out),
            TouchKind::Up => self.up(id, at, time_ms, &mut out),
        }
        out
    }

    fn pos(&self, id: i32) -> Option<P> {
        self.fingers.iter().find(|f| f.0 == id).map(|f| f.1)
    }

    fn capable(&self) -> bool {
        !matches!(self.handling, Handling::Plain | Handling::Skip)
    }

    fn advance(&mut self, now: u32, out: &mut Vec<Action>) {
        loop {
            let (down, t0, ring) = match self.state {
                State::Held { down, t0, ring, .. } => (down, t0, ring),
                State::Two(_) => {
                    self.flush_frame(now, out);
                    self.flush_two(now, out);
                    break;
                }
                State::Pending { until, .. } => {
                    if reached(now, until) {
                        self.flush_pending(out);
                    }
                    break;
                }
                _ => break,
            };
            if !ring && reached(now, t0.wrapping_add(TAP_MS)) {
                if self.capable() {
                    if let State::Held { ring, .. } = &mut self.state {
                        *ring = true;
                    }
                    out.push(Action::Ring { at: down, start_ms: t0.wrapping_add(RING_MS), full_ms: t0.wrapping_add(FULL_MS) });
                } else {
                    // not a tap after all: the touch goes, from where and when it began
                    let id = self.first_id();
                    touch_action(out, TouchKind::Down, id, down, t0);
                    self.state = State::Forward { only: None };
                }
            } else if ring && reached(now, t0.wrapping_add(FULL_MS)) {
                out.extend([Action::RingOff, Action::Tick, Action::RightClick { at: down }, Action::HidePointer]);
                self.state = State::Dead;
            } else {
                break;
            }
        }
        self.step_coast(now, out);
    }

    /// The held-back downs go to the app (the window passed, a finger moved or lifted, or the hold-back ended).
    fn flush_pending(&mut self, out: &mut Vec<Action>) {
        if !matches!(self.state, State::Pending { .. }) {
            return;
        }
        if let State::Pending { downs, .. } = std::mem::replace(&mut self.state, State::Forward { only: None }) {
            for (id, at, time) in downs {
                touch_action(out, TouchKind::Down, id, at, time);
            }
        }
    }

    fn first_id(&self) -> i32 {
        match self.state {
            State::Held { id, .. } => id,
            _ => self.fingers.first().map_or(0, |f| f.0),
        }
    }

    fn step_coast(&mut self, now: u32, out: &mut Vec<Action>) {
        let Some(c) = &mut self.coast else { return };
        let (mut dx, mut dy, mut stop) = (0.0, 0.0, false);
        while reached(now, c.last.wrapping_add(COAST_STEP_MS)) {
            c.last = c.last.wrapping_add(COAST_STEP_MS);
            c.vx *= COAST_DECAY;
            c.vy *= COAST_DECAY;
            dx += c.vx * COAST_STEP_MS as f64 / 1000.0;
            dy += c.vy * COAST_STEP_MS as f64 / 1000.0;
            if c.vx.hypot(c.vy) < COAST_STOP || since(c.last, c.start) >= COAST_MAX_MS {
                stop = true;
                break;
            }
        }
        if dx != 0.0 || dy != 0.0 {
            out.push(Action::Scroll { at: c.at, dx, dy });
        }
        if stop {
            out.push(Action::ScrollStop);
            self.coast = None;
        }
    }

    /// A frame that only one finger reported is decided once time has moved on.
    fn flush_frame(&mut self, now: u32, out: &mut Vec<Action>) {
        let State::Two(t) = &mut self.state else { return };
        if !t.frame_open || now == t.frame_time {
            return;
        }
        t.frame_open = false;
        let (a, b, ft) = (t.a, t.b, t.frame_time);
        let (Some(pa), Some(pb)) = (self.pos(a), self.pos(b)) else { return };
        if let State::Two(t) = &mut self.state {
            two_update(t, pa, pb, ft, false, out);
        }
    }

    fn flush_two(&mut self, now: u32, out: &mut Vec<Action>) {
        let State::Two(t) = &mut self.state else { return };
        if t.kind.is_none() || t.flushed {
            return;
        }
        let (a, b) = (t.a, t.b);
        let (Some(pa), Some(pb)) = (self.pos(a), self.pos(b)) else { return };
        let State::Two(t) = &mut self.state else { return };
        two_update(t, pa, pb, now, false, out);
    }

    fn down(&mut self, id: i32, at: P, time: u32, handling: impl FnOnce() -> Handling, out: &mut Vec<Action>) {
        if self.pos(id).is_some() {
            return self.motion(id, at, time, out);
        }
        if self.coast.take().is_some() {
            out.push(Action::ScrollStop);
        }
        if self.fingers.is_empty() {
            self.state = State::Idle;
        }
        self.fingers.push((id, at));
        if matches!(self.state, State::Idle) {
            self.handling = handling();
            self.state = State::Held { id, down: at, t0: time, ring: false };
            return;
        }
        let st = std::mem::replace(&mut self.state, State::Dead);
        self.state = match st {
            State::Held { id: first, down, t0, ring } => {
                if ring {
                    out.push(Action::RingOff);
                }
                match self.handling {
                    Handling::Kestrel | Handling::Header => {
                        let p = self.pos(first).unwrap_or(down);
                        State::Two(Box::new(new_two(first, id, time, p, at)))
                    }
                    Handling::Pointer => State::Dead,
                    Handling::Own | Handling::Skip if since(time, t0) <= THREE_WINDOW_MS => State::Pending { downs: vec![(first, down, t0), (id, at, time)], until: t0.wrapping_add(THREE_HOLD_MS) },
                    Handling::Own | Handling::Plain | Handling::Skip => {
                        touch_action(out, TouchKind::Down, first, down, t0);
                        touch_action(out, TouchKind::Down, id, at, time);
                        State::Forward { only: None }
                    }
                }
            }
            State::Pending { mut downs, until } => {
                downs.push((id, at, time));
                State::Pending { downs, until }
            }
            State::Forward { only: None } => {
                touch_action(out, TouchKind::Down, id, at, time);
                State::Forward { only: None }
            }
            // a second finger right after the first one's touch went (a two-finger gesture whose
            // fingers did not land together): the touch is cancelled and the two scroll or pinch
            State::Forward { only: Some(first) } if self.handling == Handling::Kestrel && since(time, self.released_at) <= LATE_SECOND_MS => {
                let p = self.pos(first).unwrap_or(at);
                touch_action(out, TouchKind::Cancel, first, p, time);
                State::Two(Box::new(new_two(first, id, time, p, at)))
            }
            State::Drag { id: d, .. } if self.handling.mouse() => {
                let _ = d;
                out.extend([Action::DragEnd, Action::HidePointer]);
                State::Dead
            }
            other @ (State::Forward { .. } | State::Drag { .. } | State::Two(_)) => other,
            State::Idle | State::Dead => State::Dead,
        };
    }

    fn motion(&mut self, id: i32, at: P, time: u32, out: &mut Vec<Action>) {
        let Some(f) = self.fingers.iter_mut().find(|f| f.0 == id) else { return };
        f.1 = at;
        // a finger that moves is no hold: the touch goes on
        if let State::Pending { downs, .. } = &self.state {
            if downs.iter().any(|(i, p, _)| *i == id && dist(at, *p) >= self.slop) {
                self.flush_pending(out);
            }
        }
        match &self.state {
            State::Held { id: first, down, t0, ring } if *first == id => {
                let (down, t0, ring) = (*down, *t0, *ring);
                if dist(at, down) < self.slop {
                    return;
                }
                match self.handling {
                    Handling::Kestrel | Handling::Pointer | Handling::Header if ring || self.handling.mouse() => {
                        if ring {
                            out.extend([Action::RingOff, Action::Tick]);
                        }
                        out.extend([Action::DragStart { at: down }, Action::DragMove { at }]);
                        self.state = State::Drag { id, t0 };
                    }
                    _ => {
                        if ring {
                            out.push(Action::RingOff);
                        }
                        touch_action(out, TouchKind::Down, id, down, t0);
                        touch_action(out, TouchKind::Motion, id, at, time);
                        let only = (self.handling == Handling::Kestrel).then_some(id);
                        self.released_at = time;
                        self.state = State::Forward { only };
                    }
                }
            }
            State::Forward { only } if only.map_or(true, |o| o == id) => {
                touch_action(out, TouchKind::Motion, id, at, time);
            }
            State::Drag { id: d, .. } if *d == id => out.push(Action::DragMove { at }),
            State::Two(t) if t.a == id || t.b == id => {
                let (a, b) = (t.a, t.b);
                let (Some(pa), Some(pb)) = (self.pos(a), self.pos(b)) else { return };
                if let State::Two(t) = &mut self.state {
                    // decided once both fingers have reported this time (or when time moves on)
                    if !t.frame_open {
                        t.frame_open = true;
                        t.frame_time = time;
                        t.frame_seen = 0;
                    }
                    t.frame_seen |= if a == id { 1 } else { 2 };
                    if t.frame_seen == 3 {
                        t.frame_open = false;
                        two_update(t, pa, pb, time, false, out);
                    }
                }
            }
            _ => {}
        }
    }

    fn up(&mut self, id: i32, at: P, time: u32, out: &mut Vec<Action>) {
        let Some(lifted) = self.pos(id) else { return };
        let _ = at;
        // a lift ends the hold-back: the fingers were a tap or a two-finger touch
        self.flush_pending(out);
        // the other finger of a two-finger gesture, while this one is still in `fingers`
        let st = std::mem::replace(&mut self.state, State::Dead);
        self.fingers.retain(|f| f.0 != id);
        self.state = match st {
            State::Held { id: first, down, ring, .. } if first == id => {
                if ring {
                    out.push(Action::RingOff);
                }
                // a lift with the ring showing is a single click; a quick tap pairs
                let paired = if ring {
                    None
                } else {
                    self.last_tap.filter(|(t, p)| since(time, *t) < DOUBLE_MS && dist(down, *p) < PAIR_SLOP)
                };
                out.push(Action::Click { at: down, double_at: paired.map(|(_, p)| p) });
                out.push(Action::HidePointer);
                if let Some((first, p)) = paired {
                    out.push(Action::SelectionGesture { at: p, began_ms: first, end_ms: time });
                }
                self.last_tap = if ring || paired.is_some() { None } else { Some((time, down)) };
                st_finish(&self.fingers)
            }
            State::Forward { only } => {
                if only.map_or(true, |o| o == id) {
                    touch_action(out, TouchKind::Up, id, lifted, time);
                }
                if self.fingers.is_empty() {
                    State::Idle
                } else if only == Some(id) {
                    State::Dead
                } else {
                    State::Forward { only }
                }
            }
            State::Drag { id: d, t0 } if d == id => {
                out.extend([Action::DragEnd, Action::HidePointer, Action::SelectionGesture { at: lifted, began_ms: t0, end_ms: time }]);
                st_finish(&self.fingers)
            }
            State::Two(mut t) if t.a == id || t.b == id => {
                let other = if t.a == id { t.b } else { t.a };
                if let Some(po) = self.pos(other) {
                    let (pa, pb) = if t.a == id { (lifted, po) } else { (po, lifted) };
                    self.end_two(&mut t, pa, pb, time, out);
                }
                st_finish(&self.fingers)
            }
            State::Idle | State::Dead => st_finish(&self.fingers),
            other => {
                if self.fingers.is_empty() {
                    State::Idle
                } else {
                    other
                }
            }
        };
    }

    /// The first of two fingers lifted: flush what the hold-back kept, then coast, stop or
    /// release Ctrl.
    fn end_two(&mut self, t: &mut Two, pa: P, pb: P, now: u32, out: &mut Vec<Action>) {
        match t.kind {
            Some(TwoKind::Scroll) => {
                two_update(t, pa, pb, now, true, out);
                let m = mid(pa, pb);
                let (vx, vy) = velocity(t, now);
                if t.scrolled && vx.hypot(vy) > COAST_MIN {
                    out.push(Action::Coast { vx, vy });
                    self.coast = Some(Coast { vx, vy, at: m, last: now, start: now });
                } else if t.scrolled {
                    out.push(Action::ScrollStop);
                }
            }
            Some(TwoKind::Pinch) => {
                two_update(t, pa, pb, now, true, out);
                if t.zoomed {
                    out.push(Action::CtrlUp);
                }
            }
            None => {}
        }
    }

    /// `TouchKind::Cancel` and `cancel`: everything ends, nothing is left pressed.
    fn reset(&mut self, time: u32, out: &mut Vec<Action>) {
        match std::mem::replace(&mut self.state, State::Idle) {
            State::Held { ring: true, .. } => out.push(Action::RingOff),
            State::Forward { only } => {
                let ids: Vec<(i32, P)> = self.fingers.iter().filter(|f| only.map_or(true, |o| o == f.0)).copied().collect();
                for (id, at) in ids {
                    touch_action(out, TouchKind::Cancel, id, at, time);
                }
            }
            State::Drag { .. } => out.extend([Action::DragEnd, Action::HidePointer]),
            State::Two(t) => {
                if t.zoomed {
                    out.push(Action::CtrlUp);
                }
                if t.scrolled {
                    out.push(Action::ScrollStop);
                }
            }
            _ => {}
        }
        if self.coast.take().is_some() {
            out.push(Action::ScrollStop);
        }
        self.fingers.clear();
    }
}

fn st_finish(fingers: &[(i32, P)]) -> State {
    if fingers.is_empty() {
        State::Idle
    } else {
        State::Dead
    }
}

/// Fixes the kind of two fingers once one of the thresholds is crossed, and (after the hold-back,
/// or when `force`d at a lift) sends what is due.
fn two_update(t: &mut Two, pa: P, pb: P, now: u32, force: bool, out: &mut Vec<Action>) {
    let m = mid(pa, pb);
    let d = dist(pa, pb);
    if t.kind.is_none() {
        let travel = dist(m, t.start_mid);
        let change = (d - t.start_dist).abs();
        if travel >= TWO_START || change >= TWO_START {
            t.kind = Some(if change > travel { TwoKind::Pinch } else { TwoKind::Scroll });
        }
    }
    let Some(kind) = t.kind else { return };
    // a sample is a move (a poll or a lift at the same place is not one: it must not read as a pause)
    if kind == TwoKind::Scroll && !force && t.samples.last().map_or(m != t.start_mid, |(_, p)| *p != m) {
        t.samples.push((now, m));
        t.samples.retain(|(s, _)| since(now, *s) <= 3 * VELOCITY_MS);
    }
    if !force && !reached(now, t.t2.wrapping_add(TWO_HOLD_MS)) {
        return;
    }
    t.flushed = true;
    match kind {
        TwoKind::Scroll => {
            let (dx, dy) = (m.0 - t.sent_mid.0, m.1 - t.sent_mid.1);
            if dx != 0.0 || dy != 0.0 {
                out.push(Action::Scroll { at: m, dx, dy });
                t.scrolled = true;
                t.sent_mid = m;
            }
        }
        TwoKind::Pinch => {
            if t.start_dist > 0.0 {
                let r = (d / t.start_dist - 1.0) / PINCH_STEP;
                let total = (r + r.signum() * 1e-9).trunc() as i32;
                if total != t.zoom_sent {
                    out.push(Action::Zoom { at: m, notches: total - t.zoom_sent });
                    t.zoom_sent = total;
                    t.zoomed = true;
                }
            }
        }
    }
}

fn new_two(a: i32, b: i32, t2: u32, pa: P, pb: P) -> Two {
    Two {
        a,
        b,
        t2,
        start_mid: mid(pa, pb),
        start_dist: dist(pa, pb),
        kind: None,
        flushed: false,
        frame_time: 0,
        frame_seen: 0,
        frame_open: false,
        sent_mid: mid(pa, pb),
        zoom_sent: 0,
        scrolled: false,
        zoomed: false,
        samples: Vec::new(),
    }
}

/// Midpoint velocity (px/s) over the last `VELOCITY_MS` before a lift at `now`; zero when the
/// fingers had paused. When the samples share one timestamp (a flick inside one input event) the
/// travel since the second finger landed over the time since then stands in.
fn velocity(t: &Two, now: u32) -> (f64, f64) {
    let samples = &t.samples;
    let Some(&(last_t, last_p)) = samples.last() else { return (0.0, 0.0) };
    if since(now, last_t) > VELOCITY_MS / 2 {
        return (0.0, 0.0);
    }
    let first = samples.iter().find(|(s, _)| since(now, *s) <= VELOCITY_MS).copied();
    let (first_t, first_p) = match first {
        Some((ft, fp)) if ft != last_t => (ft, fp),
        _ => (t.t2, t.start_mid),
    };
    let dt = since(last_t, first_t);
    if dt == 0 || dt > 3 * VELOCITY_MS {
        // the same instant as the landing, or no sample near: travel over the time up to the lift
        let dt = since(now, t.t2);
        if dt == 0 {
            return (0.0, 0.0);
        }
        let s = dt as f64 / 1000.0;
        return ((last_p.0 - t.start_mid.0) / s, (last_p.1 - t.start_mid.1) / s);
    }
    let s = dt as f64 / 1000.0;
    ((last_p.0 - first_p.0) / s, (last_p.1 - first_p.1) / s)
}
