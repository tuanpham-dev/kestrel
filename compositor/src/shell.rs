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
        if self.is_desktop_surface(surface) {
            return;
        }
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
        if self.is_desktop_surface(surface) {
            return;
        }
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
        match self.grab.take() {
            Some(Grab::Resize { surface, .. }) => {
                if let Some(i) = self.window_index(&surface) {
                    self.windows[i].set_state(TState::Resizing, false);
                    self.windows[i].send_configure();
                    self.forget_screen_places(i);
                }
            }
            Some(Grab::Move { surface, .. }) => {
                if let Some(i) = self.window_index(&surface) {
                    self.forget_screen_places(i);
                }
            }
            None => {}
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

    /// Whether `surface` is an X11 desktop window (XFCE's desktop on X11): it is never minimized,
    /// maximized, made fullscreen, moved, resized or closed by a shortcut, a bar or a request,
    /// whatever window has the keyboard (a tap on the wallpaper gives it the keyboard).
    pub(crate) fn is_desktop_surface(&self, surface: &WlSurface) -> bool {
        self.window_index(surface).is_some_and(|i| crate::xwayland::is_desktop_bg(&self.windows[i]))
    }

    pub fn set_maximized(&mut self, surface: &WlSurface, on: bool) {
        if self.is_desktop_surface(surface) {
            return;
        }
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
        if self.is_desktop_surface(surface) {
            return;
        }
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
            self.forget_screen_places(i);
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
        if crate::xwayland::is_desktop_bg(&self.windows[i]) {
            return;
        }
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

    /// The output changed width, on Kestrel's own desktop (not app windows, a nested desktop or
    /// the Touch shell): a window that no longer lies inside the usable area (its server-side bar
    /// included) is moved inside, and first asked for the area's size if it is larger and can be
    /// resized (not below its minimum). Its place and size are remembered for the width it was
    /// in: when the output has that width again and the window was not moved, resized, maximized
    /// or made fullscreen since, it goes back there. Maximized and fullscreen windows keep their
    /// state; the place they return to is brought inside the same way. A change of the height
    /// alone (Android's keyboard or the key row lifting the picture) moves nothing: the windows
    /// are in view again once it goes.
    pub(crate) fn keep_windows_on_screen(&mut self) {
        let out = self.output_size();
        let before = std::mem::replace(&mut self.places_output, out);
        if self.per_app || self.nested || self.touch || before.w == out.w || before.w <= 0 || before.h <= 0 {
            return;
        }
        // a window moved since it was put inside (or gone) loses its remembered places; a resize,
        // maximize or fullscreen by the user drops them where it happens (`forget_screen_places`).
        // Its size is not compared: clients round the size they are asked for (a terminal to
        // whole character cells) and answer late when changes come in quick succession
        let now: Vec<(u32, Point<i32, Logical>)> = self.windows.iter().map(|w| (w.id, w.loc)).collect();
        self.screen_places.retain(|p| now.iter().any(|&(id, loc)| id == p.id && loc == p.now));
        let area = self.usable_area();
        for i in 0..self.windows.len() {
            let w = &self.windows[i];
            if !w.mapped || crate::xwayland::is_desktop_bg(w) {
                continue;
            }
            let (id, fixed, min) = (w.id, w.is_fixed_size(), self.window_min_size(i));
            let bar = if self.window_ssd(i) { crate::deco::BAR_H } else { 0 };
            if w.has_state(TState::Maximized) || w.has_state(TState::Fullscreen) {
                // where it goes back to when it stops being so
                let fit = |r: Option<Rectangle<i32, Logical>>| r.map(|r| fit_rect(r, area, bar, fixed, min));
                let (r1, r2) = (fit(self.windows[i].restore), fit(self.windows[i].restore_full));
                self.windows[i].restore = r1;
                self.windows[i].restore_full = r2;
                continue;
            }
            let Some(s) = w.wl_surface() else { continue };
            let Some(r) = self.window_rect(&s) else { continue };
            let back = self.screen_places.iter().position(|p| p.id == id && p.width == out.w);
            let target = if let Some(k) = back {
                self.screen_places.remove(k).was
            } else {
                let t = fit_rect(r, area, bar, fixed, min);
                if t == r {
                    continue;
                }
                if !self.screen_places.iter().any(|p| p.id == id && p.width == before.w) {
                    self.screen_places.push(crate::state::ScreenPlace { id, width: before.w, was: r, now: t.loc });
                }
                t
            };
            self.windows[i].loc = target.loc;
            for p in self.screen_places.iter_mut().filter(|p| p.id == id) {
                p.now = target.loc;
            }
            // asked even when it has that size drawn: an earlier ask it has not answered yet may
            // name another
            if !fixed {
                self.windows[i].request_size(Some(target.size));
            }
            self.windows[i].send_configure();
        }
    }

    /// The user moved, resized, maximized or made fullscreen window `i`: where it was before a
    /// smaller output moved it is no longer where it belongs.
    pub(crate) fn forget_screen_places(&mut self, i: usize) {
        let id = self.windows[i].id;
        self.screen_places.retain(|p| p.id != id);
    }

    /// The smallest size window `i` accepts (0 where it names none).
    pub(crate) fn window_min_size(&self, i: usize) -> Size<i32, Logical> {
        match &self.windows[i].kind {
            crate::window::Kind::Wayland(t) => smithay::wayland::compositor::with_states(t.wl_surface(), |s| {
                s.cached_state.get::<smithay::wayland::shell::xdg::SurfaceCachedState>().current().min_size
            }),
            crate::window::Kind::X11(x) => x.min_size().unwrap_or_default(),
        }
    }

    /// New windows: centred in the usable area, offset while that spot is taken.
    /// Touch shell: a main window that turns out not to be resizable (GTK 3 sets the size hints of
    /// its dialogs after the first commit, when the shell has already maximized it) is let go: it
    /// keeps its own size and is centred in the area between the bars. True when it was.
    pub(crate) fn touch_release_fixed(&mut self, surface: &WlSurface) -> bool {
        use smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::State as TState;
        if !self.touch || self.per_app {
            return false;
        }
        let Some(i) = self.window_index(surface) else { return false };
        let w = &self.windows[i];
        if w.toplevel().is_none() || w.parent_id(&self.windows).is_some() || !w.is_fixed_size() || !w.has_state(TState::Maximized) || w.has_state(TState::Fullscreen) {
            return false;
        }
        self.windows[i].restore = None;
        self.windows[i].set_state(TState::Maximized, false);
        self.windows[i].request_size(None);
        self.windows[i].send_configure();
        self.windows[i].loc = self.place_window(surface);
        true
    }

    pub(crate) fn place_window(&self, surface: &WlSurface) -> Point<i32, Logical> {
        let mut area = self.usable_area();
        // room for a server-side bar above the window
        if self.window_index(surface).map(|i| self.window_ssd(i)).unwrap_or(false) {
            area.loc.y += crate::deco::BAR_H;
            area.size.h = (area.size.h - crate::deco::BAR_H).max(0);
        }
        let size = self.window_rect(surface).map(|r| r.size).unwrap_or_default();
        let mut loc = centred_in(area, size);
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
                // the desktop is not closed by its shortcut (it would leave no wallpaper until a restart)
                if let Some(i) = focused.as_ref().and_then(|f| self.window_index(f)).filter(|&i| !crate::xwayland::is_desktop_bg(&self.windows[i])) {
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

/// `r` moved, and unless `fixed` made no larger than the area (but not smaller than `min`), so
/// that it lies inside `area` with `bar` above it for a server-side title bar; as far as its size
/// allows, the top-left corner (and so the bar) stays in view.
pub(crate) fn fit_rect(r: Rectangle<i32, Logical>, area: Rectangle<i32, Logical>, bar: i32, fixed: bool, min: Size<i32, Logical>) -> Rectangle<i32, Logical> {
    let (ax, ay, aw, ah) = (area.loc.x, area.loc.y + bar, area.size.w, (area.size.h - bar).max(0));
    let size: Size<i32, Logical> = if fixed { r.size } else { (r.size.w.min(aw).max(min.w), r.size.h.min(ah).max(min.h)).into() };
    let x = r.loc.x.min(ax + aw - size.w).max(ax);
    let y = r.loc.y.min(ay + ah - size.h).max(ay);
    Rectangle::new((x, y).into(), size)
}

#[cfg(test)]
mod tests {
    use super::fit_rect;
    use smithay::utils::{Logical, Rectangle, Size};

    fn r(x: i32, y: i32, w: i32, h: i32) -> Rectangle<i32, Logical> {
        Rectangle::new((x, y).into(), (w, h).into())
    }

    /// The clamp X11 windows get at their map and windows get when the output narrows.
    #[test]
    fn fit_rect_keeps_windows_inside() {
        let area = r(0, 30, 400, 670);
        let none: Size<i32, Logical> = (0, 0).into();
        assert_eq!(fit_rect(r(500, 100, 600, 300), area, 0, false, none), r(0, 100, 400, 300));
        assert_eq!(fit_rect(r(500, 100, 600, 300), area, 0, false, (450, 0).into()), r(0, 100, 450, 300), "not below its minimum");
        assert_eq!(fit_rect(r(500, 100, 600, 300), area, 0, true, none), r(0, 100, 600, 300), "fixed keeps its size");
        assert_eq!(fit_rect(r(10, 0, 200, 900), area, 24, false, none), r(10, 54, 200, 646), "room for the bar");
        assert_eq!(fit_rect(r(10, 100, 200, 100), area, 0, false, none), r(10, 100, 200, 100), "inside: unchanged");
    }
}

/// Where a window of `size` sits centred in `area`; one larger than the area starts at the
/// area's top-left, so its title stays reachable.
pub(crate) fn centred_in(area: Rectangle<i32, Logical>, size: Size<i32, Logical>) -> Point<i32, Logical> {
    (area.loc.x + ((area.size.w - size.w) / 2).max(0), area.loc.y + ((area.size.h - size.h) / 2).max(0)).into()
}

impl Kestrel {
    /// Touch shell: whether window `i` is a main window, which the shell keeps maximized (no
    /// parent, resizable; X11 by its window type as [`touch_maximizes_x11`] says).
    pub(crate) fn touch_main_window(&self, i: usize) -> bool {
        let w = &self.windows[i];
        if w.parent_id(&self.windows).is_some() || w.is_fixed_size() {
            return false;
        }
        match &w.kind {
            crate::window::Kind::Wayland(_) => true,
            crate::window::Kind::X11(x) => touch_maximizes_x11(false, false, x.window_type()),
        }
    }
}

/// Touch shell, X11: whether a window opens maximized: a main window (no parent, not fixed)
/// of a kind that is a window of its own, dialogs that can be resized included.
pub(crate) fn touch_maximizes_x11(has_parent: bool, fixed: bool, ty: Option<smithay::xwayland::xwm::WmWindowType>) -> bool {
    use smithay::xwayland::xwm::WmWindowType as T;
    !has_parent && !fixed && matches!(ty, None | Some(T::Normal) | Some(T::Dialog))
}

#[cfg(test)]
mod placement_tests {
    use super::*;
    use smithay::xwayland::xwm::WmWindowType as T;

    #[test]
    fn centred_and_clamped() {
        let area = Rectangle::new((0, 58).into(), (1280, 700).into());
        assert_eq!(centred_in(area, (400, 200).into()), (440, 308).into());
        assert_eq!(centred_in(area, (1500, 900).into()), (0, 58).into());
    }

    #[test]
    fn x11_touch_maximize_rule() {
        assert!(touch_maximizes_x11(false, false, Some(T::Dialog)));
        assert!(touch_maximizes_x11(false, false, None));
        assert!(!touch_maximizes_x11(true, false, Some(T::Dialog)));
        assert!(!touch_maximizes_x11(false, true, Some(T::Dialog)));
        assert!(!touch_maximizes_x11(false, false, Some(T::Splash)));
    }
}
