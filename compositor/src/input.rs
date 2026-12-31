//! Input from Android: keys as evdev codes, mouse, touch and scroll, routed to Wayland
//! clients through the seat. Positions are in output pixels (= logical units at scale 1).
//!
//! Focus: the topmost surface under the pointer gets pointer focus (hit test against the last
//! presented scene); a press or touch-down raises and keyboard-focuses the window it lands in, and
//! dismisses open popups when it lands outside them.

use smithay::wayland::keyboard_shortcuts_inhibit::KeyboardShortcutsInhibitorSeat;
use smithay::{
    backend::input::{Axis, AxisSource, ButtonState, InputTime, KeyState, TouchSlot},
    input::{
        keyboard::{FilterResult, Keycode},
        pointer::{AxisFrame, ButtonEvent, MotionEvent},
        touch::{DownEvent, MotionEvent as TouchMotion, UpEvent},
    },
    reexports::wayland_server::{protocol::wl_surface::WlSurface, Resource},
    utils::{Logical, Point, SERIAL_COUNTER},
    wayland::compositor::get_parent,
};

use crate::{
    backend::GestureEvent,
    gesture::{Action, Handling},
    pan::PanTouch,
    shell::Shortcut,
    state::Kestrel,
};

pub const BTN_LEFT: u32 = 0x110;
pub const BTN_RIGHT: u32 = 0x111;
pub const BTN_MIDDLE: u32 = 0x112;
pub const BTN_SIDE: u32 = 0x113;
pub const BTN_EXTRA: u32 = 0x114;
const KEY_LEFTCTRL: u32 = 29;
const KEY_RIGHTCTRL: u32 = 97;
const KEY_ESC: u32 = 1;
/// How long a pinch waits after it changed the keyboard focus before its Ctrl goes (ms).
const ZOOM_FOCUS_MS: u32 = 60;
const KEY_BACK: u32 = 158;

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum TouchKind {
    Down,
    Motion,
    Up,
    Cancel,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum InputEvent {
    /// `code` is a Linux evdev key code (KEY_A = 30); `time` in ms.
    Key { code: u32, pressed: bool, time: u32 },
    /// Absolute pointer position (mouse, stylus hover) in output pixels.
    PointerMotion { x: f64, y: f64, time: u32 },
    /// Relative motion while the pointer is captured (games, 3D apps).
    PointerRelative { dx: f64, dy: f64, time: u32 },
    PointerButton { button: u32, pressed: bool, time: u32 },
    /// Scroll in wheel notches as Android reports them (positive vertical = up, positive
    /// horizontal = right); `continuous` for touchpads.
    Scroll { horizontal: f32, vertical: f32, continuous: bool, time: u32 },
    Touch { kind: TouchKind, id: i32, x: f64, y: f64, time: u32 },
    /// The end of one Android MotionEvent's touch points.
    TouchFrame,
    /// The window lost input focus: release every key held so nothing stays pressed.
    FocusLost { time: u32 },
    /// A tap went as a mouse click: the pointer it moved stays hidden, as for touch.
    HidePointer,
    /// Android's Back (input kind 9): Esc when something is open that Esc closes, else KEY_BACK.
    Back { time: u32 },
}

/// A two-finger scroll over the devkit window (see `touch_as_pointer`).
pub(crate) struct DevkitScroll {
    /// The fingers: the first two scroll; later ones are swallowed.
    pub ids: Vec<i32>,
    /// The first two fingers' centre at the last step (logical px).
    pub last: Point<f64, Logical>,
    /// A finger of the pair has lifted: the scroll stopped.
    pub ended: bool,
}

impl Kestrel {
    /// `ev` positions are in output pixels; the compositor works in logical units.
    pub fn handle_input(&mut self, ev: InputEvent) {
        let k = self.scale();
        let ev = match ev {
            InputEvent::PointerMotion { x, y, time } => InputEvent::PointerMotion { x: x / k, y: y / k, time },
            InputEvent::PointerRelative { dx, dy, time } => InputEvent::PointerRelative { dx: dx / k, dy: dy / k, time },
            InputEvent::Touch { kind, id, x, y, time } => InputEvent::Touch { kind, id, x: x / k, y: y / k, time },
            other => other,
        };
        if let InputEvent::Touch { kind, id, x, y, time } = ev {
            // during a window switch no touch reaches a window
            if self.switcher_touch(kind, id, (x, y).into()) {
                return;
            }
            if self.touch_as_pointer(kind, id, (x, y).into(), time) {
                return;
            }
            self.touch_entry(kind, id, (x, y).into(), time);
            return;
        }
        match ev {
            InputEvent::Key { code, pressed, time } => self.key_input(code, pressed, time),
            InputEvent::PointerMotion { x, y, time } => {
                self.synthetic_pointer = false;
                self.pointer_motion((x, y).into(), time, false)
            }
            // (a switch released the pointer lock; nothing moves for a client until it ends)
            InputEvent::PointerRelative { .. } if self.switcher_active() => {}
            InputEvent::PointerRelative { dx, dy, time } => self.captured_motion((dx, dy).into(), time),
            InputEvent::PointerButton { button, pressed, time } => self.pointer_button(button, pressed, time),
            InputEvent::Scroll { horizontal, vertical, continuous, time } => self.send_scroll(horizontal, vertical, continuous, time),
            // taken above
            InputEvent::Touch { .. } => {}
            // one frame per Android event, and only when something went out (Smithay warns about
            // a frame without events)
            InputEvent::TouchFrame => self.touch_frame_flush(),
            InputEvent::HidePointer => {
                self.synthetic_pointer = false;
                self.set_cursor_visible(false)
            }
            InputEvent::Back { time } => self.back_input(time),
            InputEvent::FocusLost { time } => {
                // what the gestures hold (a drag's button, a pinch's Ctrl) goes first, with the right releases
                self.gesture_cancel(time);
                // releases may never arrive: forget everything held
                self.buttons_down = 0;
                self.touch_points.clear();
                self.active_touch = None;
                self.grab = None;
                self.deco_cancel();
                self.pan_cancel();
                // the user went to another (Android or per-app) window: open menus close, as they
                // would on a press outside them
                self.dismiss_popups();
                // and gets the pointer back from a game holding it
                self.release_constraint();
                let Some(kb) = self.seat.get_keyboard() else { return };
                for code in kb.pressed_keys() {
                    kb.input::<(), _>(self, code, KeyState::Released, SERIAL_COUNTER.next_serial(), InputTime::from_millis(time), |_, _, _| FilterResult::Forward);
                }
                // a window switch ends as with Esc
                self.switcher_focus_lost();
            }
        }
    }

    /// Whether Back should be an Esc: a grabbed popup (a menu) of the focused window is open, or
    /// the focused window is a child, modal or fixed-size dialog, or (X11 focused) one of its own X11 or Wine
    /// menus is open. Tooltips and other windows' popups do not count.
    fn back_is_escape(&self) -> bool {
        let Some(f) = self.seat.get_keyboard().and_then(|k| k.current_focus()) else { return false };
        if self.has_grabbed_popup_of(&f) {
            return true;
        }
        let Some(i) = self.window_index(&f) else { return false };
        let w = &self.windows[i];
        if w.parent_id(&self.windows).is_some() || w.is_modal() || w.is_fixed_size() {
            return true;
        }
        if let crate::window::Kind::X11(fx) = &w.kind {
            use smithay::xwayland::xwm::WmWindowType as T;
            // X ids carry the client in their high bits: a menu of another client is not ours
            let client = |id: u32| id >> 21;
            // menus, not tooltips or drag icons; a window with no type counts when it hangs on a parent
            return self.xwayland.as_ref().map(|x| {
                x.override_redirect.iter().any(|o| {
                    client(o.window_id()) == client(fx.window_id())
                        && match o.window_type() {
                            Some(T::Menu | T::PopupMenu | T::DropdownMenu | T::Combo) => true,
                            None => o.is_transient_for().is_some(),
                            _ => false,
                        }
                })
            }).unwrap_or(false);
        }
        false
    }

    /// Android's Back, straight to the keyboard (no shortcuts). Held modifiers (Ctrl latched on
    /// the key row) are let go for the press, so Back is never Ctrl+Back, and pressed again after.
    fn back_input(&mut self, time: u32) {
        // during a window switch Back ends it as Esc does
        if self.switcher_active() {
            self.switcher_cancel();
            return;
        }
        let Some(kb) = self.seat.get_keyboard() else { return };
        let code = if self.back_is_escape() { KEY_ESC } else { KEY_BACK };
        // a nested desktop: Esc only where its helper says a menu or dialog is open (no popup knowledge otherwise)
        let code = if self.nested && !self.per_app { self.nested_back_code() } else { code };
        log::debug!("back: {} (focus {:?})", if code == KEY_ESC { "Esc" } else { "Back" }, kb.current_focus().map(|f| f.id()));
        // evdev: Ctrl, Shift, Alt, Meta, left and right
        const MODS: [u32; 8] = [29, 97, 42, 54, 56, 100, 125, 126];
        let held: Vec<Keycode> = kb.pressed_keys().into_iter().filter(|k| MODS.contains(&(k.raw() - 8))).collect();
        let t = InputTime::from_millis(time);
        for k in &held {
            kb.input::<(), _>(self, *k, KeyState::Released, SERIAL_COUNTER.next_serial(), t, |_, _, _| FilterResult::Forward);
        }
        for state in [KeyState::Pressed, KeyState::Released] {
            kb.input::<(), _>(self, Keycode::new(code + 8), state, SERIAL_COUNTER.next_serial(), t, |_, _, _| FilterResult::Forward);
        }
        for k in &held {
            kb.input::<(), _>(self, *k, KeyState::Pressed, SERIAL_COUNTER.next_serial(), t, |_, _, _| FilterResult::Forward);
        }
        self.report_locks();
    }

    pub(crate) fn key_input(&mut self, code: u32, pressed: bool, time: u32) {
        let Some(kb) = self.seat.get_keyboard() else { return };
        let state = if pressed { KeyState::Pressed } else { KeyState::Released };
        // a window that records a shortcut or shows another computer asks for every key (GTK's keyboard grab does)
        let asked = kb.current_focus().is_some_and(|s| {
            self.seat.keyboard_shortcuts_inhibitor_for_surface(&s).is_some_and(|i| i.is_active()) || self.x11_grabs.hold(&s)
        });
        let own = handles_shortcuts(self.nested, self.per_app) && !asked;
        let action = kb.input(self, Keycode::new(code + 8), state, SERIAL_COUNTER.next_serial(), InputTime::from_millis(time), |st, mods, sym| {
            use smithay::input::keyboard::keysyms as k;
            // the window switcher first: while a switch is on it has every key
            match st.switcher_key(code, pressed, mods, &sym) {
                Some(true) => return FilterResult::Intercept(None),
                Some(false) => return FilterResult::Forward,
                None => {}
            }
            let s = sym.modified_sym().raw();
            let hit = if !own {
                // a nested desktop that fills the screen has its own shortcuts
                None
            } else if mods.ctrl && mods.alt && s == k::KEY_Left {
                Some(Shortcut::WorkspaceLeft)
            } else if mods.ctrl && mods.alt && s == k::KEY_Right {
                Some(Shortcut::WorkspaceRight)
            } else if mods.alt && s == k::KEY_Tab && st.per_app {
                // per-app windows: the next one comes forward (the one desktop has the switcher)
                Some(Shortcut::CycleWindows)
            } else if mods.alt && s == k::KEY_F4 {
                Some(Shortcut::Close)
            } else if mods.logo && s == k::KEY_Up {
                Some(Shortcut::ToggleMaximize)
            } else if mods.logo && s == k::KEY_Down {
                Some(Shortcut::Minimize)
            } else {
                None
            };
            match hit {
                // the press runs it; its release is swallowed too
                Some(sc) => FilterResult::Intercept(if pressed { Some(sc) } else { None }),
                // the desktop's own shortcuts (user_shortcuts.rs): the helper runs the command
                None if !pressed => if st.user_shortcuts.release(code) { FilterResult::Intercept(None) } else { FilterResult::Forward },
                None if !own => FilterResult::Forward,
                None if st.user_shortcuts.held(code) => FilterResult::Intercept(None),
                None => {
                    let us = &mut st.user_shortcuts;
                    us.refresh(std::time::Instant::now());
                    // the typed symbol, then the key's Latin one (another layout), then its unshifted ones
                    let mut syms = vec![sym.modified_sym()];
                    syms.extend(sym.raw_latin_sym_or_raw_current_sym());
                    syms.extend(sym.raw_syms());
                    let accel = crate::user_shortcuts::find(us.binds(), crate::user_shortcuts::Mods::of(mods), &syms).map(|b| b.accel.clone());
                    if accel.is_some_and(|a| us.fire(&a)) {
                        us.take(code);
                        FilterResult::Intercept(None)
                    } else {
                        FilterResult::Forward
                    }
                }
            }
        });
        if let Some(Some(sc)) = action {
            self.run_shortcut(sc);
        }
        self.switcher_run_pending(code, time);
        self.report_locks();
    }

    /// The pointer moves to `want` (logical px). `gesture`: a recogniser's output, not a mouse: the
    /// pointer stays hidden and the pan at the screen edge is left alone.
    fn pointer_motion(&mut self, want: Point<f64, Logical>, time: u32, gesture: bool) {
        // during a window switch the pointer moves for no client (hovering selects nothing)
        if self.switcher_active() {
            if !gesture {
                self.set_cursor_visible(true);
            }
            self.pointer_loc = want;
            self.mark_dirty_if_cursor();
            return;
        }
        if !gesture {
            self.set_cursor_visible(true);
            self.pan_pointer(want.x);
        }
        self.pointer_motion_tail(want, time, gesture, true);
    }

    /// What a pointer moved to `want` does after the cursor and pan bookkeeping: a title bar or a window grab, the
    /// resize cursor, the bars that hide the pointer from clients, then the lock or confinement and the client's motion.
    /// `relative`: the relative motion for the client still has to be sent (false when the caller sent it already,
    /// as an unlocked captured motion does).
    pub(crate) fn pointer_motion_tail(&mut self, want: Point<f64, Logical>, time: u32, gesture: bool, relative: bool) {
        self.deco_motion(want, None);
        if self.grab_motion(want, None) {
            self.pointer_loc = want;
            self.mark_dirty_if_cursor();
            return;
        }
        // a mouse over a frame edge shows the resize cursor (not for a gesture's pointer)
        if !gesture {
            self.edge_hover_update(want);
        }
        // over a title bar or a resize band (or pressing a bar) no client sees the pointer
        if self.deco_covers_pointer(want) {
            self.pointer_loc = want;
            let ptr = self.seat.get_pointer().unwrap();
            if ptr.current_focus().is_some() {
                ptr.motion(self, None, &MotionEvent { location: want, serial: SERIAL_COUNTER.next_serial(), time: InputTime::from_millis(time) });
                ptr.frame(self);
            }
            self.mark_dirty_if_cursor();
            return;
        }
        // relative motion for the client; a lock or confinement decides where the pointer goes
        let from = self.pointer_loc;
        let loc = if relative { self.constrain_motion(want, time) } else { self.constrained_target(from, want) };
        if loc == from && want != from {
            // held by a lock or a confinement edge: only the relative motion, which
            // clients (Xwayland) apply on the frame
            self.seat.get_pointer().unwrap().frame(self);
            return;
        }
        self.pointer_loc = loc;
        let focus = self.surface_under(loc);
        let ptr = self.seat.get_pointer().unwrap();
        let entered = focus.as_ref().map(|f| &f.0) != ptr.current_focus().as_ref();
        ptr.motion(self, focus.clone(), &MotionEvent { location: loc, serial: SERIAL_COUNTER.next_serial(), time: InputTime::from_millis(time) });
        ptr.frame(self);
        if entered && focus.is_some() {
            // A client that takes the pointer's position from motion, not from the enter (GNOME's devkit
            // window), kept (0,0) for a tap's press that followed at once: the hot corner opened. So the
            // first position after an enter goes as a motion too.
            ptr.motion(self, focus, &MotionEvent { location: loc, serial: SERIAL_COUNTER.next_serial(), time: InputTime::from_millis(time) });
            ptr.frame(self);
        }
        self.update_constraint();
        self.mark_dirty_if_cursor();
    }

    fn pointer_button(&mut self, button: u32, pressed: bool, time: u32) {
        // a press during a window switch is the switcher's, and so is its release
        if self.switcher_button(button, pressed) {
            return;
        }
        self.note_press(self.pointer_loc);
        if pressed {
            self.buttons_down += 1;
            self.last_press_touch = false;
            // a server-side title bar takes the press (deco.rs)
            if button == BTN_LEFT && self.deco_down(self.pointer_loc, None) {
                return;
            }
            // the other buttons over a bar are the bar's too, and raise nothing
            if button != BTN_LEFT && self.deco_swallow_button(button, true) {
                return;
            }
            self.click_focus(self.pointer_loc);
        } else {
            self.buttons_down = self.buttons_down.saturating_sub(1);
            if (button == BTN_LEFT && self.deco_release(None)) || (button != BTN_LEFT && self.deco_swallow_button(button, false)) {
                return;
            }
            if self.buttons_down == 0 && self.grab_end(None) {
                return;
            }
        }
        let ptr = self.seat.get_pointer().unwrap();
        let state = if pressed { ButtonState::Pressed } else { ButtonState::Released };
        ptr.button(self, &ButtonEvent { serial: SERIAL_COUNTER.next_serial(), time: InputTime::from_millis(time), button, state });
        ptr.frame(self);
        // a click can focus a window whose lock now holds, and ends a release
        if pressed {
            self.constraint_released = false;
            self.update_constraint();
        }
    }

    /// An axis frame at the pointer, in wheel notches as `InputEvent::Scroll` counts them.
    fn send_scroll(&mut self, horizontal: f32, vertical: f32, continuous: bool, time: u32) {
        if self.deco_covers_pointer(self.pointer_loc) || self.switcher_active() {
            return;
        }
        let ptr = self.seat.get_pointer().unwrap();
        let mut f = AxisFrame::new(InputTime::from_millis(time)).source(if continuous { AxisSource::Finger } else { AxisSource::Wheel });
        // 15 logical units per notch, the usual libinput wheel distance
        if vertical != 0.0 {
            f = f.value(Axis::Vertical, -vertical as f64 * 15.0);
            if !continuous {
                f = f.v120(Axis::Vertical, (-vertical * 120.0).round() as i32);
            }
        }
        if horizontal != 0.0 {
            f = f.value(Axis::Horizontal, horizontal as f64 * 15.0);
            if !continuous {
                f = f.v120(Axis::Horizontal, (horizontal * 120.0).round() as i32);
            }
        }
        ptr.axis(self, f);
        ptr.frame(self);
    }

    // ---- touch ----

    /// One raw touch event (positions logical). The raw bookkeeping (points, cursor, pan) runs
    /// here for every event, whatever the handling; what reaches the app, and when, is the
    /// recogniser's call (gesture.rs), replayed by `apply_gestures`.
    fn touch_entry(&mut self, kind: TouchKind, id: i32, loc: Point<f64, Logical>, time: u32) {
        if self.seat.get_touch().is_none() {
            return;
        }
        // a game holds the pointer, or a drag is carried across windows: touches go as they are
        let grabbed = self.seat.get_touch().is_some_and(|t| t.is_grabbed());
        // a pointer lock found a gesture under way: its recogniser part ends, the fingers go on raw
        if kind == TouchKind::Down && self.touch_points.is_empty() {
            self.gesture_locked = self.capture_root.is_some();
        }
        if self.capture_root.is_some() && !grabbed && !self.gesture_locked && !self.gesture_raw && self.gestures.active() {
            self.gesture_lock_cut(time);
        }
        let direct = !grabbed && !self.gesture_raw;
        if direct && kind != TouchKind::Cancel {
            // one gesture at a time across host windows, as `touch_points` is today
            match self.gesture_root {
                Some(r) if r != self.input_root && !self.touch_points.is_empty() => return,
                _ if kind == TouchKind::Down && self.touch_points.is_empty() => self.gesture_root = Some(self.input_root),
                _ => {}
            }
        }
        let mut lifted = None;
        match kind {
            TouchKind::Down => {
                self.touch_points.retain(|(i, _)| *i != id);
                self.touch_points.push((id, loc));
                self.active_touch = Some(id);
                // hidden at once, even while the touch is held back
                self.last_press_touch = true;
                self.set_cursor_visible(false);
                // a third finger during a pan: nothing for the app
                if let PanTouch::Consumed = self.pan_touch_down(time) {
                    return;
                }
            }
            TouchKind::Motion => {
                if let Some(p) = self.touch_points.iter_mut().find(|(i, _)| *i == id) {
                    p.1 = loc;
                }
                match self.pan_touch_motion(time) {
                    PanTouch::Consumed => return,
                    // sideways with two fingers: what the app got ends, the pan has the fingers now
                    PanTouch::Started => {
                        self.gesture_cancel(time);
                        return;
                    }
                    PanTouch::Pass => {}
                }
            }
            TouchKind::Up => {
                lifted = self.touch_points.iter().find(|(i, _)| *i == id).copied();
                self.touch_points.retain(|(i, _)| *i != id);
                if self.active_touch == Some(id) {
                    self.active_touch = None;
                }
                self.grab_end(Some(id));
                if self.pan_touch_up() {
                    return;
                }
            }
            TouchKind::Cancel => {
                self.touch_points.clear();
                self.active_touch = None;
                self.grab = None;
                self.deco_cancel();
                self.pan_cancel();
                // the recogniser's own `Touch` cancel does it once for a direct touch
                if !direct {
                    self.cancel_app_touch();
                }
            }
        }
        if !direct {
            self.deliver_touch(kind, id, loc, time);
            if matches!(kind, TouchKind::Up | TouchKind::Cancel) && self.touch_points.is_empty() {
                // whatever the recogniser still held for these fingers is over (a pressed drag
                // button, Ctrl, a ring)
                self.gesture_cut(time);
                self.gesture_raw = false;
                self.gesture_root = None;
            }
            return;
        }
        let actions = self.gesture_feed(kind, id, loc, time);
        // the lifted finger's last position stays readable for the release (a title bar's button)
        if let Some(p) = lifted {
            self.touch_points.push(p);
        }
        self.apply_gestures(actions);
        if lifted.is_some() {
            self.touch_points.retain(|(i, _)| *i != id);
        }
        if self.touch_points.is_empty() {
            self.gesture_raw = false;
            // a coast goes on in the window the gesture began in
            if !self.gestures.coasting() {
                self.gesture_root = None;
            }
        }
    }

    /// Runs `f` with the host window of the gesture as the input root: timer and cancel output
    /// belongs to the window the fingers began in, not to the last window that sent an event.
    fn at_gesture_root(&mut self, f: impl FnOnce(&mut Self)) {
        let saved = self.input_root;
        if let Some(r) = self.gesture_root {
            self.input_root = r;
        }
        f(self);
        self.input_root = saved;
    }

    /// Frames what `deliver_touch` sent since the last frame, if anything (output the timers or
    /// a cancel produced has no Android event to frame it).
    fn touch_frame_flush(&mut self) {
        if std::mem::take(&mut self.touch_dirty) {
            if let Some(touch) = self.seat.get_touch() {
                touch.frame(self);
            }
        }
    }

    /// Ends the recogniser's gesture without cancelling touches the app got (the fingers go on
    /// raw, or are over): the drag button, Ctrl, the ring and the scroll end.
    fn gesture_cut(&mut self, time: u32) {
        let actions: Vec<Action> = self.gestures.cancel(time).into_iter().filter(|a| !matches!(a, Action::Touch { kind: TouchKind::Cancel, .. })).collect();
        self.at_gesture_root(|k| k.apply_gestures(actions));
        self.touch_frame_flush();
        self.gesture_rearm();
    }

    /// The pointer lock engaged during a gesture: [`gesture_cut`], and the fingers still down
    /// pass as touch until they lift.
    pub(crate) fn gesture_lock_cut(&mut self, time: u32) {
        if self.gestures.active() && !self.gesture_locked {
            self.gesture_cut(time);
            self.gesture_raw = !self.touch_points.is_empty();
        }
    }

    /// Feeds the recogniser and re-arms its timer.
    fn gesture_feed(&mut self, kind: TouchKind, id: i32, loc: Point<f64, Logical>, time: u32) -> Vec<Action> {
        // the recogniser asks for the handling while it is borrowed: take it out meanwhile
        let mut g = std::mem::take(&mut self.gestures);
        // under a pointer lock (a game) the app's own touch and taps as clicks, as without gestures
        let locked = self.capture_root.is_some();
        let actions = g.touch(kind, id, (loc.x, loc.y), time, || if locked { Handling::Plain } else { self.handling_at(loc) });
        self.gestures = g;
        self.gesture_rearm();
        actions
    }

    /// Ends every gesture (focus lost, the pan took the fingers, the viewer's own scroll).
    pub(crate) fn gesture_cancel(&mut self, time: u32) {
        let actions = self.gestures.cancel(time);
        self.at_gesture_root(|k| k.apply_gestures(actions));
        self.touch_frame_flush();
        self.gesture_rearm();
    }

    /// Runs the recogniser's deadlines up to `ms` (what the timer does with the real clock).
    /// Host tests use it, with their synthetic times, instead of a timer.
    pub fn gesture_poll_at(&mut self, ms: u32) {
        // the pan decides at the same moment (its hold-back ends with the recogniser's)
        match self.pan_touch_motion(ms) {
            PanTouch::Consumed => return,
            PanTouch::Started => return self.gesture_cancel(ms),
            PanTouch::Pass => {}
        }
        let actions = self.gestures.poll(ms);
        self.at_gesture_root(|k| k.apply_gestures(actions));
        self.touch_frame_flush();
        // the coast is over and no finger is down: the window is free
        if self.touch_points.is_empty() && !self.gestures.coasting() {
            self.gesture_root = None;
        }
        self.gesture_rearm();
    }

    /// Arms the calloop timer for the recogniser's next deadline (not where the clock is
    /// synthetic): a still finger gets its ring and its right-click with no frames drawn.
    fn gesture_rearm(&mut self) {
        let Some(handle) = self.loop_handle.clone() else { return };
        if let Some(t) = self.gesture_timer.take() {
            handle.remove(t);
        }
        let Some(deadline) = self.gestures.deadline() else { return };
        let wait = deadline.wrapping_sub((self.clock)()) as i32;
        let timer = smithay::reexports::calloop::timer::Timer::from_duration(std::time::Duration::from_millis(wait.max(0) as u64));
        self.gesture_timer = handle
            .insert_source(timer, |_, _, k: &mut Kestrel| {
                k.gesture_timer = None;
                let now = (k.clock)();
                k.gesture_poll_at(now);
                smithay::reexports::calloop::timer::TimeoutAction::Drop
            })
            .ok();
    }

    /// How the window under the first finger at `p` takes touch (gesture.rs).
    fn handling_at(&self, p: Point<f64, Logical>) -> Handling {
        if self.deco_covers_pointer(p) {
            return Handling::Skip;
        }
        let Some((hit, hit_at)) = self.surface_under(p) else { return Handling::Own };
        let mut root = hit.clone();
        for _ in 0..8 {
            while let Some(parent) = get_parent(&root) {
                root = parent;
            }
            // a menu or popup takes the handling of the window it belongs to
            match self.popup_parent_of(&root) {
                Some(parent) => root = parent,
                None => break,
            }
        }
        // the Touch shell's own surfaces
        let shell = smithay::desktop::layer_map_for_output(&self.output)
            .layer_for_surface(&root, smithay::desktop::WindowSurfaceType::TOPLEVEL)
            .is_some_and(|l| l.namespace() == "kestrel-shell");
        if shell {
            return Handling::Skip;
        }
        let choice = |app: &str| self.touch_choices.get(app).copied();
        // a menu or dropdown of an X11 app is a window of its own, with no toplevel to look up
        let menu = self.xwayland.as_ref().is_some_and(|x| x.override_redirect.iter().any(|w| w.wl_surface().as_ref() == Some(&root)));
        if menu {
            let focused = self.seat.get_keyboard().and_then(|k| k.current_focus()).and_then(|s| self.window_index(&s));
            return focused
                .filter(|i| matches!(self.windows[*i].kind, crate::window::Kind::X11(_)))
                .and_then(|i| choice(&self.windows[i].title_and_app_id().1))
                .unwrap_or(Handling::Kestrel);
        }
        let Some(i) = self.window_index(&root) else { return Handling::Own };
        let app = self.windows[i].title_and_app_id().1;
        if app == "org.gnome.Mutter.Mdk" {
            return Handling::Pointer;
        }
        if self.nested && !self.per_app {
            // the nested compositor's window is one window of Kestrel's: what is inside it is the helper's to say
            let origin = if hit == root { hit_at } else { (0.0, 0.0).into() };
            return self.nested_handling(p - origin);
        }
        choice(&app).unwrap_or(match self.windows[i].kind {
            crate::window::Kind::X11(_) => Handling::Kestrel,
            // a client that never asked for touch (Wine's Wayland driver) would get none of a
            // drag: one finger goes as the mouse, as on a header bar, two still scroll and pinch
            crate::window::Kind::Wayland(_) if !self.client_takes_touch(&root) => Handling::Header,
            crate::window::Kind::Wayland(_) => Handling::Own,
        })
    }

    /// Whether the client of `surface` holds a wl_touch (it handles touch itself).
    pub(crate) fn client_takes_touch(&self, surface: &WlSurface) -> bool {
        use smithay::reexports::wayland_server::Resource;
        let (Some(touch), Ok(client)) = (self.seat.get_touch(), self.dh.get_client(surface.id())) else { return true };
        let any = touch.client_touch(&client).next().is_some();
        any
    }

    /// Replays the recogniser's output.
    fn apply_gestures(&mut self, actions: Vec<Action>) {
        self.touch_cancelled = false;
        for (n, a) in actions.iter().enumerate() {
            // a tick tells a right-click from a drag start by what follows it
            let drag_next = matches!(actions.get(n + 1), Some(Action::DragStart { .. }));
            self.apply_gesture(*a, drag_next);
        }
    }

    fn apply_gesture(&mut self, a: Action, drag_next: bool) {
        let now = (self.clock)();
        match a {
            Action::Touch { kind, id, at, time } => {
                if kind == TouchKind::Cancel {
                    // the fingers' own bookkeeping was done with the raw event; one cancel
                    // covers every finger of the batch
                    if !std::mem::replace(&mut self.touch_cancelled, true) {
                        self.cancel_app_touch();
                    }
                } else {
                    self.deliver_touch(kind, id, at.into(), time);
                }
            }
            Action::Click { at, double_at } => {
                self.gesture_pointer(double_at.unwrap_or(at).into(), now);
                self.pointer_button(BTN_LEFT, true, now);
                self.pointer_button(BTN_LEFT, false, now);
                self.ime_tap(at.into());
            }
            Action::RightClick { at } => {
                self.gesture_pointer(at.into(), now);
                self.pointer_button(BTN_RIGHT, true, now);
                self.pointer_button(BTN_RIGHT, false, now);
            }
            Action::DragStart { at } => {
                self.gesture_pointer(at.into(), now);
                self.pointer_button(BTN_LEFT, true, now);
                self.drag_pressed = true;
            }
            Action::DragMove { at } => self.gesture_pointer(at.into(), now),
            Action::DragEnd => {
                if std::mem::take(&mut self.drag_pressed) {
                    self.pointer_button(BTN_LEFT, false, now);
                }
            }
            Action::Scroll { at, dx, dy } => {
                // a scroll is the fingers', not the pan's
                self.pan_cancel();
                self.gesture_pointer(at.into(), now);
                // the content follows the fingers: down is up (notches: up and right positive)
                self.send_scroll((-dx / 15.0) as f32, (dy / 15.0) as f32, true, now);
            }
            Action::ScrollStop => self.devkit_axis_stop(now),
            // the steps come from `poll`
            Action::Coast { .. } => {}
            Action::Zoom { at, notches } => {
                self.pan_cancel();
                self.gesture_pointer(at.into(), now);
                // an X11 window takes the keyboard focus a moment after the focus change (the
                // window manager's request travels another way than the keys): a Ctrl sent
                // with it goes to the window that had the focus. The wheel waits for it too.
                if let Some(since) = self.zoom_wait {
                    if now.wrapping_sub(since) < ZOOM_FOCUS_MS {
                        return;
                    }
                    self.zoom_wait = None;
                }
                if !self.ctrl_down {
                    // a Ctrl held on a keyboard is the user's: the wheel goes with it, and
                    // `CtrlUp` leaves it alone
                    let held = self.seat.get_keyboard().is_some_and(|kb| {
                        let pressed = kb.pressed_keys();
                        pressed.contains(&Keycode::new(KEY_LEFTCTRL + 8)) || pressed.contains(&Keycode::new(KEY_RIGHTCTRL + 8))
                    });
                    if !held {
                        // the window under the fingers takes the keys (an unfocused X11 window)
                        let before = self.seat.get_keyboard().and_then(|kb| kb.current_focus());
                        self.click_focus(at.into());
                        if self.seat.get_keyboard().and_then(|kb| kb.current_focus()) != before {
                            self.zoom_wait = Some(now);
                            return;
                        }
                        self.ctrl_down = true;
                        self.key_input(KEY_LEFTCTRL, true, now);
                    }
                }
                self.send_scroll(0.0, notches as f32, false, now);
            }
            Action::CtrlUp => {
                self.zoom_wait = None;
                if std::mem::take(&mut self.ctrl_down) {
                    self.key_input(KEY_LEFTCTRL, false, now);
                }
            }
            Action::Ring { at, start_ms, full_ms } => {
                let k = self.scale();
                let (root, x, y) = (self.gesture_root.unwrap_or(self.input_root), (at.0 * k).round() as i32, (at.1 * k).round() as i32);
                self.with_backend(|b| b.gesture(GestureEvent::Ring { root, x, y, start_ms, full_ms }));
            }
            Action::RingOff => self.with_backend(|b| b.gesture(GestureEvent::RingOff)),
            Action::Tick => self.with_backend(|b| b.gesture(GestureEvent::Tick { kind: drag_next as u8 })),
            Action::HidePointer => self.set_cursor_visible(false),
            Action::SelectionGesture { at, began_ms, end_ms } => {
                let k = self.scale();
                let root = self.gesture_root.unwrap_or(self.input_root);
                self.selection_gesture(root, (at.0 * k).round() as i32, (at.1 * k).round() as i32, end_ms.wrapping_sub(began_ms));
            }
        }
    }

    /// The pointer for a gesture: moves where the recogniser says, focus and enter as for the
    /// mouse, but the cursor stays hidden and the pan at the edge is left alone.
    fn gesture_pointer(&mut self, loc: Point<f64, Logical>, time: u32) {
        self.pointer_motion(loc, time, true);
    }

    /// A touch for the app, in the order the pan and the title bars expect (the raw bookkeeping
    /// has been done).
    fn deliver_touch(&mut self, kind: TouchKind, id: i32, loc: Point<f64, Logical>, time: u32) {
        let Some(touch) = self.seat.get_touch() else { return };
        let slot = TouchSlot::from(Some(id as u32));
        let t = InputTime::from_millis(time);
        match kind {
            TouchKind::Down => {
                if self.deco_down(loc, Some(id)) {
                    return;
                }
                self.click_focus(loc);
                self.note_press(loc);
                let focus = self.surface_under(loc);
                touch.down(self, focus, &DownEvent { slot, location: loc, serial: SERIAL_COUNTER.next_serial(), time: t });
                self.touch_dirty = true;
                self.app_touch.retain(|(i, _)| *i != id);
                self.app_touch.push((id, loc));
                self.app_touch_start.retain(|(i, _)| *i != id);
                self.app_touch_start.push((id, loc));
            }
            TouchKind::Motion => {
                self.deco_motion(loc, Some(id));
                if self.grab_motion(loc, Some(id)) || self.deco_touch_swallow(id) {
                    return;
                }
                let focus = self.surface_under(loc);
                touch.motion(self, focus, &TouchMotion { slot, location: loc, time: t });
                self.touch_dirty = true;
                if let Some(p) = self.app_touch.iter_mut().find(|(i, _)| *i == id) {
                    p.1 = loc;
                }
            }
            TouchKind::Up => {
                if self.deco_release(Some(id)) {
                    return;
                }
                if let Some((_, at)) = self.app_touch.iter().find(|(i, _)| *i == id).copied() {
                    if let ([_], Some((_, start))) = (&self.app_touch[..], self.app_touch_start.iter().find(|(i, _)| *i == id).copied()) {
                        self.ime_touch_up(start, at);
                    }
                    self.note_press(at);
                }
                touch.up(self, &UpEvent { slot, serial: SERIAL_COUNTER.next_serial(), time: t });
                self.touch_dirty = true;
                self.app_touch.retain(|(i, _)| *i != id);
                self.app_touch_start.retain(|(i, _)| *i != id);
            }
            TouchKind::Cancel => self.cancel_app_touch(),
        }
    }

    /// Ends what the app got of the touch, once and only when it got some (a three-finger hold or a pan took the
    /// fingers over). Not a `cancel`: GTK 3 (xfdesktop's icons, Thunar) and Xwayland's emulated left button only
    /// end a rubber band or a press on a release, and stayed stuck after a cancel. While a touch drag and drop
    /// runs (a grab) it is a `cancel`: a release would drop. Otherwise each finger ends with
    /// an `up`; one that has not moved since it landed first moves away by twice the slop, so that the release is
    /// the end of a drag and never a tap that clicks.
    pub(crate) fn cancel_app_touch(&mut self) {
        let Some(touch) = self.seat.get_touch() else { return };
        // a drag and drop carried by the touch: a release is a drop, only a cancel ends it without one
        if self.touch_dnd {
            self.app_touch_start.clear();
            self.app_touch.clear();
            touch.cancel(self);
            self.touch_dirty = false;
            return;
        }
        let slop = self.slop_px.map_or(8.0, |px| px / self.scale());
        let starts = std::mem::take(&mut self.app_touch_start);
        let live = std::mem::take(&mut self.app_touch);
        if live.is_empty() {
            return;
        }
        let now = InputTime::from_millis((self.clock)());
        let mut away = false;
        for (id, loc) in &live {
            let moved = starts.iter().find(|(i, _)| i == id).is_some_and(|(_, p)| (loc.x - p.x).hypot(loc.y - p.y) >= slop);
            if !moved {
                // Away is out of the surface, past its nearest edge: a GTK 3 icon view or button activates on a release
                // over what was pressed (a step of the slop stayed inside a large icon or button and opened it).
                let hit = self.input_hit(*loc);
                let (focus, to) = match hit {
                    Some((s, r)) => {
                        let (l, t) = (loc.x - r.loc.x as f64, loc.y - r.loc.y as f64);
                        let (rr, bb) = (r.size.w as f64 - l, r.size.h as f64 - t);
                        let out = 2.0 * slop;
                        let to: Point<f64, Logical> = if l.min(rr) <= t.min(bb) {
                            (if l <= rr { r.loc.x as f64 - out } else { (r.loc.x + r.size.w) as f64 + out }, loc.y).into()
                        } else {
                            (loc.x, if t <= bb { r.loc.y as f64 - out } else { (r.loc.y + r.size.h) as f64 + out }).into()
                        };
                        (Some((s, r.loc.to_f64())), to)
                    }
                    None => (None, (loc.x + 2.0 * slop, loc.y).into()),
                };
                touch.motion(self, focus, &TouchMotion { slot: TouchSlot::from(Some(*id as u32)), location: to, time: now });
                away = true;
            }
        }
        if away || self.touch_dirty {
            touch.frame(self);
        }
        for (id, _) in &live {
            touch.up(self, &UpEvent { slot: TouchSlot::from(Some(*id as u32)), serial: SERIAL_COUNTER.next_serial(), time: now });
        }
        touch.frame(self);
        self.touch_dirty = false;
    }

    /// GNOME's development kit window (mutter-devkit, the viewer of GNOME Shell 50 and newer here) does not pass
    /// touch on to the shell: a drag by touch moved no window and scrolled nothing, while taps (which go as
    /// clicks) worked. Over that window one finger goes as the mouse instead: it presses where it lands, moves
    /// the pointer, and releases. True when the event was taken.
    fn touch_as_pointer(&mut self, kind: TouchKind, id: i32, loc: Point<f64, Logical>, time: u32) -> bool {
        match kind {
            TouchKind::Down => {
                if let Some(sc) = self.devkit_scroll.as_mut() {
                    // a third finger: nothing for anyone
                    sc.ids.push(id);
                    self.touch_points.retain(|(i, _)| *i != id);
                    self.touch_points.push((id, loc));
                    return true;
                }
                if let Some(first) = self.pointer_touch.take() {
                    // a second finger: what the first one started ends (a ring, a pending right-click,
                    // a pressed button), and the two scroll
                    self.gesture_cancel(time);
                    self.touch_points.retain(|(i, _)| *i != id);
                    self.touch_points.push((id, loc));
                    let at = self.touch_points.iter().find(|(i, _)| *i == first).map(|p| p.1).unwrap_or(loc);
                    let centre: Point<f64, Logical> = ((at.x + loc.x) / 2.0, (at.y + loc.y) / 2.0).into();
                    self.devkit_scroll = Some(DevkitScroll { ids: vec![first, id], last: centre, ended: false });
                    self.handle_input(InputEvent::PointerMotion { x: centre.x * self.scale(), y: centre.y * self.scale(), time });
                    self.set_cursor_visible(false);
                    return true;
                }
                let Some((hit, _)) = self.surface_under(loc) else { return false };
                let mut root = hit;
                while let Some(parent) = get_parent(&root) {
                    root = parent;
                }
                let devkit = self.window_index(&root).map(|i| self.windows[i].title_and_app_id().1 == "org.gnome.Mutter.Mdk").unwrap_or(false);
                if !devkit {
                    return false;
                }
                // the recogniser (`Handling::Pointer`) does the clicking, the ring and the drag
                self.pointer_touch = Some(id);
                false
            }
            TouchKind::Motion => {
                if self.devkit_scroll.as_ref().is_some_and(|sc| sc.ids.contains(&id)) {
                    self.devkit_scroll_motion(id, loc, time);
                    return true;
                }
                false
            }
            TouchKind::Up => {
                if let Some(sc) = self.devkit_scroll.as_mut().filter(|sc| sc.ids.contains(&id)) {
                    sc.ids.retain(|i| *i != id);
                    let first_up = !sc.ended;
                    sc.ended = true;
                    if sc.ids.is_empty() {
                        self.devkit_scroll = None;
                    }
                    self.touch_points.retain(|(i, _)| *i != id);
                    if self.active_touch == Some(id) {
                        self.active_touch = None;
                    }
                    if first_up {
                        // a fling: the client (GTK) carries on with its own kinetic scroll after the stop
                        self.devkit_axis_stop(time);
                    }
                    return true;
                }
                if self.pointer_touch == Some(id) {
                    self.pointer_touch = None;
                }
                false
            }
            TouchKind::Cancel => {
                if self.devkit_scroll.take().is_some() {
                    self.touch_points.clear();
                    self.active_touch = None;
                    self.devkit_axis_stop(time);
                    return true;
                }
                self.pointer_touch = None;
                false
            }
        }
    }

    /// GNOME's devkit window (the viewer) took the first pointer events after its pointer enter with one
    /// coordinate lost (a tap at (x, y) pressed at (x, 0) or (0, y): the Overview closed, or the hot corner opened).
    /// Later events were right. So once the window is up, the pointer enters it at its centre and moves a pixel a
    /// moment later, before any user's tap needs it.
    pub(crate) fn devkit_prime(&mut self) {
        let (phase, at) = self.devkit_primed;
        if phase >= 2 || !self.nested || self.hit_list().is_empty() {
            return;
        }
        if !self.windows.iter().any(|w| w.mapped && w.title_and_app_id().1 == "org.gnome.Mutter.Mdk") {
            return;
        }
        let now = std::time::Instant::now();
        if phase == 1 && now.duration_since(at) < std::time::Duration::from_millis(300) {
            self.dirty = true; // a frame when the wait is over
            return;
        }
        let k = self.scale();
        let size = self.output_size();
        let (x, y) = (size.w as f64 / 2.0 + phase as f64, size.h as f64 / 2.0);
        let visible = self.cursor_visible;
        let time = self.start.elapsed().as_millis() as u32;
        self.handle_input(InputEvent::PointerMotion { x: x * k, y: y * k, time });
        self.set_cursor_visible(visible);
        self.devkit_primed = (phase + 1, now);
        self.dirty = true;
    }

    pub(crate) fn devkit_axis_stop(&mut self, time: u32) {
        let ptr = self.seat.get_pointer().unwrap();
        let f = AxisFrame::new(InputTime::from_millis(time)).source(AxisSource::Finger).stop(Axis::Vertical).stop(Axis::Horizontal);
        ptr.axis(self, f);
        ptr.frame(self);
    }

    /// A finger of a two-finger scroll over the devkit window moved: the fingers' centre's travel goes as
    /// continuous scroll (the content follows the fingers).
    fn devkit_scroll_motion(&mut self, id: i32, loc: Point<f64, Logical>, time: u32) {
        if let Some(p) = self.touch_points.iter_mut().find(|(i, _)| *i == id) {
            p.1 = loc;
        }
        let Some(sc) = self.devkit_scroll.as_ref() else { return };
        if sc.ended || sc.ids.len() < 2 || !sc.ids[..2].contains(&id) {
            return;
        }
        let pos = |i: i32| self.touch_points.iter().find(|(j, _)| *j == i).map(|p| p.1);
        let (Some(a), Some(b)) = (pos(sc.ids[0]), pos(sc.ids[1])) else { return };
        let centre: Point<f64, Logical> = ((a.x + b.x) / 2.0, (a.y + b.y) / 2.0).into();
        let (dx, dy) = (centre.x - sc.last.x, centre.y - sc.last.y);
        self.devkit_scroll.as_mut().unwrap().last = centre;
        if dx == 0.0 && dy == 0.0 {
            return;
        }
        // the Scroll event counts 15 units a notch (up/right positive): fingers up scroll down
        self.handle_input(InputEvent::Scroll { horizontal: (-dx / 15.0) as f32, vertical: (dy / 15.0) as f32, continuous: true, time });
    }

    /// Topmost surface under a point that takes input there, and that surface's origin. A surface
    /// whose input region leaves the point out lets it through to what is below (Firefox draws its
    /// pages in a subsurface with an empty input region: touch and clicks went to that surface,
    /// which GTK does not know, and were lost).
    /// An overlay-layer surface drawn under a fullscreen window takes no input at all, not even
    /// where the window's input region lets a point through.
    pub fn surface_under(&self, p: Point<f64, Logical>) -> Option<(WlSurface, Point<f64, Logical>)> {
        self.input_hit(p).map(|(s, r)| {
            // a menu drawn smaller than its size: the origin that gives the position on it at its
            // own size (desktop_mode.rs, keep_menus_in_app_window)
            let origin = r.loc.to_f64();
            let f = self.hit_scale.iter().find(|(id, _)| *id == s.id()).map(|(_, f)| *f);
            let origin = match f {
                Some(f) if f > 0.0 => p - (p - origin).downscale(f),
                _ => origin,
            };
            (s, origin)
        })
    }

    /// [`Kestrel::surface_under`] with the surface's whole rectangle: the one lookup every input
    /// target comes from.
    fn input_hit(&self, p: Point<f64, Logical>) -> Option<(WlSurface, smithay::utils::Rectangle<i32, Logical>)> {
        let covered = self.overlay_under_fullscreen();
        self.hit_list()
            .iter()
            .rev()
            .find(|(s, r)| s.is_alive() && r.to_f64().contains(p) && takes_input(s, p - r.loc.to_f64()) && !(covered && self.is_overlay_layer(s)))
            .map(|(s, r)| (s.clone(), *r))
    }

    /// Raise and focus the window under `p`; dismiss popups if the press lands outside them.
    fn click_focus(&mut self, p: Point<f64, Logical>) {
        let hit = self.surface_under(p).map(|(s, _)| s);
        let mut root = hit.clone();
        while let Some(parent) = root.as_ref().and_then(get_parent) {
            root = Some(parent);
        }
        let in_popup = root.as_ref().map(|r| self.is_popup(r)).unwrap_or(false);
        if !in_popup {
            self.dismiss_popups();
        }
        if let Some(r) = root {
            if self.window_index(&r).is_some() {
                self.raise(&r);
                self.focus(Some(&r));
            } else if smithay::desktop::layer_map_for_output(&self.output)
                .layer_for_surface(&r, smithay::desktop::WindowSurfaceType::TOPLEVEL)
                .map(|l| l.can_receive_keyboard_focus())
                .unwrap_or(false)
            {
                // a panel or shell surface that takes the keyboard (a search field)
                self.focus(Some(&r));
            }
        }
    }
}

/// Whether `surface` takes input at `local` (surface coordinates): inside its input region, or
/// anywhere when it set none.
fn takes_input(surface: &WlSurface, local: Point<f64, Logical>) -> bool {
    smithay::wayland::compositor::with_states(surface, |st| {
        st.cached_state
            .get::<smithay::wayland::compositor::SurfaceAttributes>()
            .current()
            .input_region
            .as_ref()
            .map(|r| r.contains(local.to_i32_floor()))
            .unwrap_or(true)
    })
}

/// Whether Kestrel runs its own window shortcuts (Alt+Tab, Alt+F4, Super+arrows, Ctrl+Alt+arrows).
/// A nested desktop that fills the screen (not one in a per-app window) has its own, so the keys
/// go to it untouched.
pub(crate) fn handles_shortcuts(nested: bool, per_app: bool) -> bool {
    !(nested && !per_app)
}

#[cfg(test)]
mod shortcut_tests {
    use super::handles_shortcuts;

    #[test]
    fn handles_shortcuts_cases() {
        assert!(handles_shortcuts(false, false)); // plain desktop (XFCE)
        assert!(handles_shortcuts(false, true)); // per-app window
        assert!(handles_shortcuts(true, true)); // nested desktop in a per-app window
        assert!(!handles_shortcuts(true, false)); // nested desktop fills the screen
    }
}
