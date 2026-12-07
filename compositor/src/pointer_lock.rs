//! Pointer lock and confinement for games and 3D apps.
//!
//! A client asks with `zwp_pointer_constraints_v1`; the compositor decides when the constraint
//! holds: while the client's surface has pointer focus and the pointer is inside the
//! constraint's region (the whole surface when it gave none). While a lock holds, the pointer
//! stays where it is and only relative motion (`zwp_relative_pointer_v1`) reaches the client;
//! while a confinement holds, the pointer cannot leave the region.
//!
//! An Android mouse stops at the screen edge, so a lock also asks the host to capture the mouse
//! ([`crate::backend::Backend::pointer_capture`]): Android then reports raw movement, which comes
//! in as [`crate::input::InputEvent::PointerRelative`].

use smithay::{
    backend::input::InputTime,
    input::pointer::{MotionEvent, RelativeMotionEvent},
    reexports::wayland_server::protocol::wl_surface::WlSurface,
    utils::{Logical, Point, SERIAL_COUNTER},
    wayland::{
        compositor::get_parent,
        pointer_constraints::{with_pointer_constraint, PointerConstraint},
    },
};

use crate::state::Kestrel;

/// The constraint on the focused surface, as far as motion is concerned.
enum Hold {
    None,
    Locked,
    /// Confined to this region (surface-local), or to the surface when None.
    Confined(Option<smithay::wayland::compositor::RegionAttributes>),
}

impl Kestrel {
    /// The surface with pointer focus and its origin in the output.
    fn pointer_focus(&self) -> Option<(WlSurface, Point<f64, Logical>)> {
        let ptr = self.seat.get_pointer()?;
        let s = ptr.current_focus()?;
        let origin = self.hit_list().iter().rev().find(|(h, _)| *h == s).map(|(_, r)| r.loc.to_f64())?;
        Some((s, origin))
    }

    fn hold(&self) -> (Hold, Option<(WlSurface, Point<f64, Logical>)>) {
        let Some((s, origin)) = self.pointer_focus() else { return (Hold::None, None) };
        let ptr = self.seat.get_pointer().unwrap();
        let h = with_pointer_constraint(&s, &ptr, |c| match c.as_deref() {
            Some(c @ PointerConstraint::Locked(_)) if c.is_active() => Hold::Locked,
            Some(c @ PointerConstraint::Confined(_)) if c.is_active() => Hold::Confined(c.region().cloned()),
            _ => Hold::None,
        });
        (h, Some((s, origin)))
    }

    /// Absolute motion to `want`: sends the relative motion and returns where the pointer goes
    /// (`want`, or unchanged while locked, or kept inside a confinement).
    pub(crate) fn constrain_motion(&mut self, want: Point<f64, Logical>, time: u32) -> Point<f64, Logical> {
        let from = self.pointer_loc;
        self.relative(want - from, time);
        self.constrained_target(from, want)
    }

    pub(crate) fn constrained_target(&self, from: Point<f64, Logical>, want: Point<f64, Logical>) -> Point<f64, Logical> {
        match self.hold() {
            (Hold::Locked, _) => from,
            (Hold::Confined(region), Some((s, origin))) => {
                let local = want - origin;
                let inside = match &region {
                    Some(r) => r.contains(local.to_i32_floor()),
                    None => self.hit_list().iter().any(|(h, r)| *h == s && r.to_f64().contains(want)),
                };
                if inside {
                    return want;
                }
                // slide along an edge where possible: keep the axis that stays inside
                for t in [(want.x, from.y), (from.x, want.y)] {
                    let p: Point<f64, Logical> = t.into();
                    let ok = match &region {
                        Some(r) => r.contains((p - origin).to_i32_floor()),
                        None => self.hit_list().iter().any(|(h, r)| *h == s && r.to_f64().contains(p)),
                    };
                    if ok {
                        return p;
                    }
                }
                from
            }
            _ => want,
        }
    }

    fn relative(&mut self, d: Point<f64, Logical>, time: u32) {
        if d.x == 0.0 && d.y == 0.0 {
            return;
        }
        let Some(ptr) = self.seat.get_pointer() else { return };
        let focus = self.pointer_focus();
        ptr.relative_motion(self, focus, &RelativeMotionEvent { delta: d, delta_unaccel: d, time: InputTime::from_millis(time) });
    }

    /// Raw movement from a captured mouse: relative motion for the client; the pointer itself
    /// moves only when no lock holds (and stays inside a confinement).
    pub(crate) fn captured_motion(&mut self, d: Point<f64, Logical>, time: u32) {
        let from = self.pointer_loc;
        self.relative(d, time);
        let unlocked = matches!(self.hold().0, Hold::None);
        let mut to = self.constrained_target(from, from + d);
        if unlocked && to != from {
            // an unlocked pointer moved by a delta (the gamepad's look area, a captured mouse) stays inside the
            // window it was made in (the output, or that per-app window), shows the cursor and then goes through the
            // same steps as a mouse's motion; in a per-app window, where Android draws no pointer for it, the
            // compositor draws the cursor itself
            let o = if self.per_app { self.app_window_logical(self.input_root).unwrap_or_else(|| self.output_size()) } else { self.output_size() };
            to = (to.x.clamp(0.0, (o.w - 1).max(0) as f64), to.y.clamp(0.0, (o.h - 1).max(0) as f64)).into();
            self.set_cursor_visible(true);
            self.synthetic_pointer = true;
            self.pointer_motion_tail(to, time, false, false);
            return;
        }
        if to != from {
            self.pointer_loc = to;
            let focus = self.surface_under(to);
            let ptr = self.seat.get_pointer().unwrap();
            ptr.motion(self, focus, &MotionEvent { location: to, serial: SERIAL_COUNTER.next_serial(), time: InputTime::from_millis(time) });
            self.mark_dirty_if_cursor();
        }
        self.seat.get_pointer().unwrap().frame(self);
        self.update_constraint();
    }

    /// The update a removed constraint asked for (see `remove_constraint`), outside any pointer call.
    pub fn constraint_flush(&mut self) {
        if std::mem::take(&mut self.constraint_recheck) {
            self.update_constraint();
        }
    }

    /// After pointer focus or position changed, or a constraint was made: activates the focused
    /// surface's constraint when the pointer is inside its region, and tells the host whether to
    /// capture the mouse.
    pub(crate) fn update_constraint(&mut self) {
        let mut capture = None;
        if let Some((s, origin)) = self.pointer_focus() {
            let ptr = self.seat.get_pointer().unwrap();
            let local = self.pointer_loc - origin;
            // only the window the user is working in may take the pointer
            let focused = self.seat.get_keyboard().and_then(|k| k.current_focus()).map(|k| root_surface(&k) == root_surface(&s)).unwrap_or(false);
            let released = self.constraint_released;
            let locked = with_pointer_constraint(&s, &ptr, |c| {
                let c = c?;
                if c.is_active() && !focused {
                    // the keyboard went to another window (Alt+Tab, a new dialog): the user
                    // needs the pointer there
                    c.deactivate();
                    return Some(false);
                }
                if !c.is_active() && focused && !released && c.region().map(|r| r.contains(local.to_i32_floor())).unwrap_or(true) {
                    c.activate();
                }
                Some(c.is_active() && matches!(&*c, PointerConstraint::Locked(_)))
            });
            if locked == Some(true) {
                capture = self.root_of(&s);
            }
        }
        if capture != self.capture_root {
            self.capture_root = capture;
            self.with_backend(|b| b.pointer_capture(capture));
            if capture.is_some() {
                // a gesture under way (a held drag, a pinch's Ctrl) ends: the app has the pointer now
                let now = (self.clock)();
                self.gesture_lock_cut(now);
            }
        }
    }

    /// Ends whatever constraint holds (the host lost the capture, the window lost focus): the
    /// user always gets the pointer back.
    pub(crate) fn release_constraint(&mut self) {
        // stays released until the user clicks in a window again (hovering must not re-lock)
        self.constraint_released = true;
        if let Some((s, _)) = self.pointer_focus() {
            let ptr = self.seat.get_pointer().unwrap();
            with_pointer_constraint(&s, &ptr, |c| {
                if let Some(c) = c {
                    c.deactivate();
                }
            });
        }
        if self.capture_root.is_some() {
            self.capture_root = None;
            self.with_backend(|b| b.pointer_capture(None));
        }
    }

    /// The host window a surface is shown in (0: the desktop); None when it is in no window.
    fn root_of(&self, s: &WlSurface) -> Option<u32> {
        if !self.per_app {
            return Some(0);
        }
        let top = root_surface(s);
        self.windows.iter().find(|w| w.is(&top)).map(|w| w.id)
    }
}

fn root_surface(s: &WlSurface) -> WlSurface {
    let mut s = s.clone();
    while let Some(p) = get_parent(&s) {
        s = p;
    }
    s
}
