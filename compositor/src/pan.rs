//! Pan of an app wider than the screen. In the Touch shell at phone width a main
//! window is maximized to the screen, but an app with a larger minimum width is wider than it.
//! The front window is drawn shifted left by `Pan::x`; input follows because it is hit-tested
//! against what was drawn. Two fingers moving mostly sideways (direct touch) or the pointer held
//! against the left or right edge (trackpad or mouse, not a tap of direct touch) move it; two fingers moving mostly up or down still
//! reach the app as they are. The position goes to the shell (`$XDG_RUNTIME_DIR/pan`, "x total
//! view" in logical px) which shows its 3 dp bar.

use crate::state::Kestrel;

/// A screen narrower than this (logical px) is a phone.
const PHONE_WIDTH: i32 = 600;
/// How far two fingers move before the direction decides what they are doing.
const DECIDE: f64 = 12.0;
/// Nothing is decided for two fingers until this long after the second one landed (a third
/// finger of a keyboard gesture may still follow; the same hold-back as gesture.rs).
const HOLD_MS: u32 = 100;
/// The pointer is "at the edge" within this many logical px of it.
const EDGE: f64 = 4.0;
/// Panning speed while the pointer rests at the edge (logical px per second), after a short dwell
/// so sweeping the pointer across does not pan.
const EDGE_SPEED: f64 = 450.0;
const EDGE_DWELL: std::time::Duration = std::time::Duration::from_millis(250);

#[derive(Default)]
pub struct Pan {
    /// How far the front window is shifted left (logical px).
    pub x: i32,
    /// The window `x` belongs to.
    window: Option<u32>,
    gesture: Option<Gesture>,
    /// What the shell was last told: (x, total, view).
    written: Option<(i32, i32, i32)>,
    /// The pointer rests within the edge zone: -1 left, 1 right, 0 not.
    edge: i32,
    /// When it came there, and the last step's time (None: no step yet, or at the end of the range).
    edge_since: Option<std::time::Instant>,
    edge_last: Option<std::time::Instant>,
    /// The fraction of a pixel not yet panned.
    edge_acc: f64,
}

struct Gesture {
    /// The two fingers' centre when they went down.
    start: (f64, f64),
    /// The centre's x at the last step.
    last_x: f64,
    /// The fingers pan (they moved sideways).
    active: bool,
    /// When the second finger landed (clock ms).
    t2: u32,
}

/// What a touch event means for the pan.
pub(crate) enum PanTouch {
    /// Not ours: goes to the app.
    Pass,
    /// Ours: swallowed.
    Consumed,
    /// The fingers started to pan: the app's touches are cancelled, this one is swallowed.
    Started,
}

impl Kestrel {
    /// How far the front window is panned (logical px).
    pub fn pan_x(&self) -> i32 {
        self.pan.x
    }

    /// The front main window and its width, when the pan applies (Touch shell, phone width).
    fn pan_front(&self) -> Option<(u32, i32)> {
        use smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::State as TState;
        if !self.touch || self.per_app || self.nested || self.output_size().w >= PHONE_WIDTH {
            return None;
        }
        let ws = self.workspaces.active;
        let w = self.windows.iter().rev().find(|w| w.mapped && !w.minimized && w.workspace == ws)?;
        if !w.has_state(TState::Maximized) {
            return None;
        }
        let surface = w.wl_surface()?;
        Some((w.id, self.window_rect(&surface)?.size.w))
    }

    /// How far the front window may be panned.
    fn pan_limit(&self) -> i32 {
        self.pan_front().map(|(_, w)| (w - self.usable_area().size.w).max(0)).unwrap_or(0)
    }

    /// Brings the pan in line with the windows (a new front window starts at 0, a narrower one
    /// shrinks the range) and tells the shell; returns the front window's id and shift for drawing.
    pub(crate) fn pan_prepare(&mut self) -> (Option<u32>, i32) {
        let front = self.pan_front();
        let id = front.map(|(id, _)| id);
        if self.pan.window != id {
            self.pan.window = id;
            self.pan.x = 0;
            self.pan.gesture = None;
        }
        let limit = self.pan_limit();
        self.pan_edge_tick(limit);
        self.pan.x = self.pan.x.clamp(0, limit);
        self.pan_publish(limit);
        (id, self.pan.x)
    }

    fn pan_publish(&mut self, limit: i32) {
        let view = self.usable_area().size.w;
        let now = (self.pan.x, limit + view, view);
        let was = self.pan.written.replace(now);
        if was == Some(now) || (was.is_none() && limit == 0) {
            return;
        }
        let Some(dir) = std::env::var_os("XDG_RUNTIME_DIR") else { return };
        let dir = std::path::PathBuf::from(dir);
        let text = if limit == 0 { "0 0 0\n".to_string() } else { format!("{} {} {}\n", now.0, now.1, now.2) };
        let tmp = dir.join(".pan.tmp");
        if std::fs::write(&tmp, text).is_ok() && std::fs::rename(&tmp, dir.join("pan")).is_err() {
            let _ = std::fs::remove_file(&tmp);
        }
    }

    fn pan_by(&mut self, dx: i32) {
        let limit = self.pan_limit();
        let x = (self.pan.x + dx).clamp(0, limit);
        if x != self.pan.x {
            self.pan.x = x;
            self.mark_dirty();
        }
    }

    /// The first two touch points' centre.
    fn pan_centre(&self) -> Option<(f64, f64)> {
        let mut it = self.touch_points.iter();
        let (a, b) = (it.next()?, it.next()?);
        Some(((a.1.x + b.1.x) / 2.0, (a.1.y + b.1.y) / 2.0))
    }

    /// A finger went down (already in `touch_points`).
    pub(crate) fn pan_touch_down(&mut self, time: u32) -> PanTouch {
        self.pan_edge_stop();
        if self.pan.gesture.as_ref().is_some_and(|g| g.active) {
            return PanTouch::Consumed;
        }
        self.pan.gesture = None;
        if self.touch_points.len() == 2 && self.pan_limit() > 0 {
            if let Some(c) = self.pan_centre() {
                self.pan.gesture = Some(Gesture { start: c, last_x: c.0, active: false, t2: time });
            }
        }
        PanTouch::Pass
    }

    /// A finger moved (already in `touch_points`).
    pub(crate) fn pan_touch_motion(&mut self, time: u32) -> PanTouch {
        // a pan that has begun keeps every touch until the last finger is up, also the one left
        // after the other lifted
        if self.pan.gesture.as_ref().is_some_and(|g| g.active) && self.pan_centre().is_none() {
            return PanTouch::Consumed;
        }
        let Some(c) = self.pan_centre() else { return PanTouch::Pass };
        let Some(g) = self.pan.gesture.as_mut() else { return PanTouch::Pass };
        if g.active {
            let dx = (c.0 - g.last_x).round() as i32;
            if dx != 0 {
                g.last_x += dx as f64;
                // the content follows the fingers
                self.pan_by(-dx);
            }
            return PanTouch::Consumed;
        }
        if time.wrapping_sub(g.t2) < HOLD_MS || (time.wrapping_sub(g.t2) as i32) < 0 {
            return PanTouch::Pass;
        }
        let (dx, dy) = (c.0 - g.start.0, c.1 - g.start.1);
        if dx.abs() > DECIDE && dx.abs() > dy.abs() * 1.5 {
            g.active = true;
            g.last_x = c.0;
            return PanTouch::Started;
        }
        if dy.abs() > DECIDE && dy.abs() > dx.abs() {
            // up or down: the app scrolls
            self.pan.gesture = None;
        }
        PanTouch::Pass
    }

    /// A finger went up (already out of `touch_points`): true when the event is swallowed.
    pub(crate) fn pan_touch_up(&mut self) -> bool {
        match self.pan.gesture.as_ref() {
            Some(g) if g.active => {
                if self.touch_points.is_empty() {
                    self.pan.gesture = None;
                }
                true
            }
            Some(_) => {
                self.pan.gesture = None;
                false
            }
            None => false,
        }
    }

    pub(crate) fn pan_cancel(&mut self) {
        self.pan.gesture = None;
        self.pan_edge_stop();
    }

    fn pan_edge_stop(&mut self) {
        self.pan.edge = 0;
        self.pan.edge_since = None;
        self.pan.edge_last = None;
        self.pan.edge_acc = 0.0;
    }

    /// While the pointer rests in the edge zone the pan runs with time, one step per frame. Not
    /// while a finger touches (a tap of direct touch moves the pointer too, and hides it).
    fn pan_edge_tick(&mut self, limit: i32) {
        if self.pan.edge == 0 {
            return;
        }
        if limit == 0 || !self.cursor_visible || !self.touch_points.is_empty() {
            self.pan_edge_stop();
            return;
        }
        let now = std::time::Instant::now();
        let since = *self.pan.edge_since.get_or_insert(now);
        if now.duration_since(since) < EDGE_DWELL {
            self.dirty = true; // a frame at the end of the dwell
            return;
        }
        let dt = self.pan.edge_last.replace(now).map(|t| now.duration_since(t).as_secs_f64().min(0.05)).unwrap_or(0.0);
        self.pan.edge_acc += self.pan.edge as f64 * EDGE_SPEED * dt;
        let step = self.pan.edge_acc.trunc();
        self.pan.edge_acc -= step;
        let x = (self.pan.x + step as i32).clamp(0, limit);
        self.pan.x = x;
        if (self.pan.edge < 0 && x > 0) || (self.pan.edge > 0 && x < limit) {
            self.dirty = true; // the next frame goes on
        } else {
            self.pan.edge_last = None;
        }
    }

    /// The pointer moved to `x` (logical px): held against the left or right edge it pans (see
    /// `pan_edge_tick`).
    pub(crate) fn pan_pointer(&mut self, x: f64) {
        let w = self.output_size().w as f64;
        let dir = if self.pan_limit() == 0 {
            0
        } else if x <= EDGE {
            -1
        } else if x >= w - 1.0 - EDGE {
            1
        } else {
            0
        };
        if dir != self.pan.edge {
            self.pan_edge_stop();
            self.pan.edge = dir;
            if dir != 0 {
                self.mark_dirty();
            }
        }
    }
}
