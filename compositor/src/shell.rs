//! Window management: interactive move and resize (mouse or touch), maximize,
//! fullscreen, minimize, the activated state, placement, and keyboard shortcuts.
//!
//! Move and resize are a small state machine in the compositor rather than Smithay pointer grabs,
//! so the same code serves a mouse drag and a finger on a title bar: while one is active, motion
//! moves or resizes the window and is not sent to clients; the release ends it and is swallowed.

use smithay::{
    reexports::{
        wayland_protocols::xdg::shell::server::xdg_toplevel::{ResizeEdge, State as TState},
        wayland_server::protocol::wl_surface::WlSurface,
    },
    utils::{Logical, Point, Rectangle, Size},
};

use crate::state::Kestrel;

#[derive(Debug, Clone)]
pub enum Grab {
    Move { surface: WlSurface, start: Point<f64, Logical>, initial: Point<i32, Logical>, touch: Option<i32> },
    Resize { surface: WlSurface, edges: ResizeEdge, start: Point<f64, Logical>, initial: Rectangle<i32, Logical>, touch: Option<i32> },
}

/// Keyboard shortcuts the compositor handles itself (not sent to clients).
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Shortcut {
    /// Alt+Tab in per-app windows: the next window comes forward (the one desktop has the
    /// window switcher, switcher.rs).
    CycleWindows,
    WorkspaceLeft,
    WorkspaceRight,
    Close,
    ToggleMaximize,
    Minimize,
}

const MIN_SIZE: i32 = 64;

impl Kestrel {

    /// Window geometry (position and size) in output coordinates.
    pub fn window_rect(&self, surface: &WlSurface) -> Option<Rectangle<i32, Logical>> {
        let i = self.window_index(surface)?;
        let geo = crate::state::window_geometry(surface);
        let size = if geo.size.w > 0 { geo.size } else { crate::state::surface_size(surface) };
        Some(Rectangle::new(self.windows[i].loc, size))
    }

    pub(crate) fn start_move(&mut self, surface: &WlSurface) {
        self.start_move_at(surface, self.grab_point(), self.grab_touch());
    }

    /// Starts moving `surface` by the pointer or finger `touch`, which was at `start` when the
    /// drag began (the window follows its travel from there).
    pub(crate) fn start_move_at(&mut self, surface: &WlSurface, start: Point<f64, Logical>, touch: Option<i32>) {
        // per-app windows: Android moves and sizes the window (its caption bar and edges)
        if self.per_app || !self.input_held() {
            return;
        }
        let Some(i) = self.window_index(surface) else { return };
        // touch shell: main windows stay where they are
        if self.touch && self.windows[i].parent_id(&self.windows).is_none() {
            return;
        }
        // dragging a maximized window restores it under the pointer
        if self.windows[i].has_state(TState::Maximized) {
            self.set_maximized(surface, false);
        }
        let initial = self.windows[i].loc;
        self.grab = Some(Grab::Move { surface: surface.clone(), start, initial, touch });
    }

    pub(crate) fn start_resize(&mut self, surface: &WlSurface, edges: ResizeEdge) {
        if self.per_app || !self.input_held() {
            return;
        }
        let Some(rect) = self.window_rect(surface) else { return };
        if let Some(i) = self.window_index(surface) {
            self.windows[i].set_state(TState::Resizing, true);
        }
        self.resize_anchor = Some((surface.clone(), edges, rect));
        self.grab = Some(Grab::Resize { surface: surface.clone(), edges, start: self.grab_point(), initial: rect, touch: self.grab_touch() });
    }

    /// The finger a move/resize follows, or None when it was started with a mouse button.
    fn grab_touch(&self) -> Option<i32> {
        if self.last_press_touch { self.active_touch } else { None }
    }

    /// Where the input that started a grab is now: the touch point, or the pointer.
    fn grab_point(&self) -> Point<f64, Logical> {
        self.grab_touch().and_then(|id| self.touch_points.iter().find(|(i, _)| *i == id).map(|(_, p)| *p)).unwrap_or(self.pointer_loc)
    }

    /// Handles motion during a grab; returns true when the motion was consumed.
    pub(crate) fn grab_motion(&mut self, p: Point<f64, Logical>, touch: Option<i32>) -> bool {
        let Some(grab) = self.grab.clone() else { return false };
        match grab {
            Grab::Move { surface, start, initial, touch: gt } => {
                if gt != touch {
                    return gt.is_some() || touch.is_some();
                }
                let d = p - start;
                if let Some(i) = self.window_index(&surface) {
                    let mut loc = initial + d.to_i32_round();
                    // keep the title bar reachable: never above the usable area's top
                    let area = self.usable_area();
                    loc.y = loc.y.max(area.loc.y + if self.window_ssd(i) { crate::deco::BAR_H } else { 0 });
                    self.windows[i].loc = loc;
                    self.mark_dirty();
                }
                true
            }
            Grab::Resize { surface, edges, start, initial, touch: gt } => {
                if gt != touch {
                    return gt.is_some() || touch.is_some();
                }
                let d = (p - start).to_i32_round::<i32>();
                let (mut w, mut h) = (initial.size.w, initial.size.h);
                let e = edges as u32;
                if e & (ResizeEdge::Left as u32) != 0 {
                    w -= d.x;
                } else if e & (ResizeEdge::Right as u32) != 0 {
                    w += d.x;
                }
                if e & (ResizeEdge::Top as u32) != 0 {
                    h -= d.y;
                } else if e & (ResizeEdge::Bottom as u32) != 0 {
                    h += d.y;
                }
                let size: Size<i32, Logical> = (w.max(MIN_SIZE), h.max(MIN_SIZE)).into();
                if let Some(i) = self.window_index(&surface) {
                    self.windows[i].request_size(Some(size));
                    self.windows[i].send_configure();
                }
                true
            }
        }
    }

    /// Ends a grab when its button or touch point is released; true when it was a grab release.
    pub(crate) fn grab_end(&mut self, touch: Option<i32>) -> bool {
        let ends = match &self.grab {
            Some(Grab::Move { touch: t, .. }) | Some(Grab::Resize { touch: t, .. }) => *t == touch,
            None => false,
        };
        if !ends {
            return false;
        }
        if let Some(Grab::Resize { surface, .. }) = self.grab.take() {
            if let Some(i) = self.window_index(&surface) {
                self.windows[i].set_state(TState::Resizing, false);
                self.windows[i].send_configure();
            }
        }
        self.grab = None;
        true
    }

    /// Keeps the edge opposite to the dragged one in place while the client resizes.
    pub(crate) fn apply_resize_anchor(&mut self, surface: &WlSurface) {
        let Some((s, edges, initial)) = self.resize_anchor.clone() else { return };
        if &s != surface {
            return;
        }
        let Some(rect) = self.window_rect(surface) else { return };
        let Some(i) = self.window_index(surface) else { return };
        let e = edges as u32;
        let mut loc = initial.loc;
        if e & (ResizeEdge::Left as u32) != 0 {
            loc.x = initial.loc.x + initial.size.w - rect.size.w;
        }
        if e & (ResizeEdge::Top as u32) != 0 {
            loc.y = initial.loc.y + initial.size.h - rect.size.h;
        }
        self.windows[i].loc = loc;
        if self.grab.is_none() {
            self.resize_anchor = None;
        }
    }

    pub fn set_maximized(&mut self, surface: &WlSurface, on: bool) {
        // a per-app window: its Android window is maximized or restored, and the client is
        // answered at once with the window's present size (desktop_mode.rs)
        if self.per_app {
            self.app_window_maximize(surface, on);
            return;
        }
        // touch shell: a main window stays maximized (it has nowhere else to be)
        if !on && self.touch && self.window_index(surface).map(|i| self.windows[i].parent_id(&self.windows).is_none()).unwrap_or(false) {
            return;
        }
        let mut area = self.usable_area();
        // a server-side bar sits above the window: the window takes what is under it
        if self.window_index(surface).map(|i| self.window_ssd(i)).unwrap_or(false) {
            area.loc.y += crate::deco::BAR_H;
            area.size.h = (area.size.h - crate::deco::BAR_H).max(MIN_SIZE);
        }
        self.set_size_state(surface, TState::Maximized, on, area);
    }

    pub fn set_fullscreen(&mut self, surface: &WlSurface, on: bool) {
        // touch shell: fullscreen leaves the bars (Home, Apps, Close) in reach
        let all = if self.touch { self.usable_area() } else { Rectangle::new((0, 0).into(), self.output_size()) };
        self.set_size_state(surface, TState::Fullscreen, on, all);
    }

    /// Maximized/fullscreen: take `area` (remembering the old geometry), or give it back. Each
    /// state remembers its own geometry, so maximized → fullscreen → back ends maximized.
    fn set_size_state(&mut self, surface: &WlSurface, st: TState, on: bool, area: Rectangle<i32, Logical>) {
        // per-app windows take the Android window's size, whatever the client asks
        if self.per_app {
            return;
        }
        let Some(i) = self.window_index(surface) else { return };
        let full = st == TState::Fullscreen;
        if on {
            let rect = self.window_rect(surface);
            let slot = if full { &mut self.windows[i].restore_full } else { &mut self.windows[i].restore };
            if slot.is_none() {
                *slot = rect;
            }
            self.windows[i].loc = area.loc;
            self.windows[i].set_state(st, true);
            self.windows[i].request_size(Some(area.size));
        } else {
            let restore = if full { self.windows[i].restore_full.take() } else { self.windows[i].restore.take() };
            self.windows[i].set_state(st, false);
            if full && self.windows[i].has_state(TState::Maximized) {
                // still maximized underneath: the maximized area, which has room for a bar
                self.set_maximized(surface, true);
                return;
            } else {
                if let Some(r) = restore {
                    self.windows[i].loc = r.loc;
                    // the remembered place may be one it never had (a window that opened maximized
                    // is remembered at the corner, bar above the screen)
                    self.keep_bar_reachable(i, r.size);
                }
                self.windows[i].request_size(restore.map(|r| r.size));
            }
        }
        self.windows[i].send_configure();
        self.mark_dirty();
    }

    pub fn set_minimized(&mut self, surface: &WlSurface, on: bool) {
        let Some(i) = self.window_index(surface) else { return };
        if self.per_app {
            // Android minimizes its window; the toplevel stays drawn into it
            if on {
                let id = self.windows[i].id;
                self.with_backend(|b| b.window_event(crate::backend::WindowEvent::Minimize { id }));
            }
            return;
        }
        if on {
            self.switcher_keep_picture(i);
        }
        self.windows[i].minimized = on;
        if on {
            let ws = self.workspaces.active;
            let next = self.windows.iter().rev().find(|w| w.mapped && !w.minimized && w.workspace == ws).and_then(|w| w.wl_surface());
            self.focus_hand_on(next.as_ref());
        } else {
            // restoring a window of another workspace shows that workspace
            let w = self.windows[i].workspace;
            self.activate_workspace(w);
            self.raise(surface);
            self.focus(Some(surface));
        }
        self.mark_dirty();
    }

    /// Sends the activated state to the focused window and clears it on the others.
    pub(crate) fn update_activated(&mut self, focused: Option<&WlSurface>) {
        for w in &self.windows {
            let on = focused.map(|f| w.is(f)).unwrap_or(false);
            if w.set_state(TState::Activated, on) {
                w.send_configure();
            }
        }
    }

    /// Moves window `i` (of `size`) so that its server-side bar, above the window, is inside the
    /// usable area: not above its top, not past its sides (as far as the window's width allows).
    pub fn keep_bar_reachable(&mut self, i: usize, size: Size<i32, Logical>) {
        if !self.window_ssd(i) {
            return;
        }
        let area = self.usable_area();
        let loc = self.windows[i].loc;
        let x = loc.x.min(area.loc.x + area.size.w - size.w).max(area.loc.x);
        let y = loc.y.max(area.loc.y + crate::deco::BAR_H);
        self.windows[i].loc = (x, y).into();
    }

    /// New windows: centred in the usable area, offset while that spot is taken.
    pub(crate) fn place_window(&self, surface: &WlSurface) -> Point<i32, Logical> {
        let mut area = self.usable_area();
        // room for a server-side bar above the window
        if self.window_index(surface).map(|i| self.window_ssd(i)).unwrap_or(false) {
            area.loc.y += crate::deco::BAR_H;
            area.size.h = (area.size.h - crate::deco::BAR_H).max(0);
        }
        let size = self.window_rect(surface).map(|r| r.size).unwrap_or_default();
        let mut loc: Point<i32, Logical> = (area.loc.x + ((area.size.w - size.w) / 2).max(0), area.loc.y + ((area.size.h - size.h) / 2).max(0)).into();
        for _ in 0..10 {
            if !self.windows.iter().any(|w| w.mapped && !w.is(surface) && w.loc == loc) {
                break;
            }
            loc += Point::from((32, 32));
        }
        loc
    }

    pub(crate) fn run_shortcut(&mut self, s: Shortcut) {
        let focused = self.seat.get_keyboard().and_then(|k| k.current_focus());
        match s {
            Shortcut::WorkspaceLeft => self.workspace_relative(-1),
            Shortcut::WorkspaceRight => self.workspace_relative(1),
            Shortcut::CycleWindows => {
                // bottom-most visible window of this workspace comes to the top
                let ws = self.workspaces.active;
                let next = self.windows.iter().find(|w| w.mapped && !w.minimized && w.workspace == ws).and_then(|w| w.wl_surface());
                if let Some(n) = next {
                    self.raise(&n);
                    self.focus(Some(&n));
                }
            }
            Shortcut::Close => {
                if let Some(i) = focused.as_ref().and_then(|f| self.window_index(f)) {
                    self.windows[i].close();
                }
            }
            Shortcut::ToggleMaximize => {
                if let Some(f) = focused {
                    let max = self.window_index(&f).map(|i| self.windows[i].has_state(TState::Maximized)).unwrap_or(false);
                    self.set_maximized(&f, !max);
                }
            }
            Shortcut::Minimize => {
                if let Some(f) = focused {
                    self.set_minimized(&f, true);
                }
            }
        }
    }
}
