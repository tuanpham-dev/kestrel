//! Per-app windows: in DeX or on an external display every toplevel, Wayland or X11,
//! is its own Android window. The compositor tells the host to open, retitle and close them
//! (`Backend::window_event`); the host lends each one's surface and reports its size; input
//! from a window is handled against that window's layers only.

use std::time::{Duration, Instant};

use smithay::reexports::wayland_server::Resource;

use smithay::{
    reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::State as TState,
    reexports::wayland_server::protocol::wl_surface::WlSurface,
    utils::{Logical, Size},
};

use crate::{backend::WindowEvent, input::InputEvent, state::Kestrel, window::Kind};

/// How long after its Android window closed a toplevel that is still there gets a new one.
const REOPEN_AFTER: Duration = Duration::from_millis(500);

/// A window that is a dialog by what its client said: a modal hint or an X11 dialog window type. The
/// host places one that names no parent over its program's main window (Thunar's Preferences sets no
/// parent at all) and keeps it out of the program's remembered place. A fixed size alone is told
/// apart (`WindowEvent::Open::fixed`): a game's or a tool's main window can have one too.
fn window_is_dialog(w: &crate::window::Window) -> bool {
    w.is_modal()
        || matches!(&w.kind, Kind::X11(x) if x.window_type() == Some(smithay::xwayland::xwm::WmWindowType::Dialog))
}

impl Kestrel {
    /// Switches between one desktop and per-app windows (DeX connected or not).
    /// A full desktop's own compositor runs nested (KDE Plasma, GNOME): every toplevel fills the
    /// output, as a fullscreen window (its size follows the output's).
    pub fn set_nested(&mut self, on: bool) {
        if self.nested == on {
            return;
        }
        // a window switch ends as with Esc (a nested desktop has its own)
        self.switcher_cancel();
        self.nested = on;
        self.update_decoration_modes();
        let surfaces: Vec<_> = self.windows.iter().filter_map(|w| w.wl_surface()).collect();
        for s in surfaces {
            self.set_fullscreen(&s, on);
        }
    }

    /// The touch shell's session: main windows open maximized.
    pub fn set_touch(&mut self, on: bool) {
        self.touch = on;
        // pictures of minimised windows are kept for the Touch shell only
        if !on {
            self.switcher.kept.clear();
        }
        self.update_decoration_modes();
    }

    pub fn set_per_app(&mut self, on: bool) {
        if self.per_app == on {
            return;
        }
        // a window switch ends as with Esc (app-window mode has none)
        self.switcher_cancel();
        self.per_app = on;
        self.pending_reopen.clear();
        self.update_decoration_modes();
        for w in &mut self.windows {
            w.set_tiled(on);
        }
        if on {
            for i in 0..self.windows.len() {
                // a window minimized on the desktop is shown in its own window (Android
                // minimizes it there if the user wants)
                self.windows[i].minimized = false;
                // the Touch shell maximized its main windows by its own rule, not the user's: they
                // open where their app's window was last (Android remembers it), not maximized
                if self.touch && self.windows[i].mapped && self.touch_main_window(i) {
                    self.windows[i].restore = None;
                    self.windows[i].set_state(TState::Maximized, false);
                }
                // an X11 desktop window (XFCE's desktop) gets no Android window of its own
                if self.windows[i].mapped && !crate::xwayland::is_desktop_bg(&self.windows[i]) {
                    self.open_app_window(i);
                }
            }
        } else {
            // every Android window asked for goes, sized or not yet
            let ids: Vec<u32> = self.opened.iter().copied().collect();
            for id in ids {
                self.close_app_window(id);
            }
            self.app_windows.clear();
            // back on the desktop: maximized and fullscreen windows take the desktop's area,
            // the others are placed like new windows at their own size; in the Touch shell a main
            // window fills the area between the bars again (it opened at its own size in app windows)
            for i in 0..self.windows.len() {
                // the X11 desktop window is fitted to the output below, not placed as a window
                if crate::xwayland::is_desktop_bg(&self.windows[i]) {
                    continue;
                }
                let Some(s) = self.windows[i].wl_surface() else { continue };
                let (maxd, full) = (self.windows[i].has_state(TState::Maximized), self.windows[i].has_state(TState::Fullscreen));
                self.windows[i].restore = None;
                self.windows[i].restore_full = None;
                if full || maxd {
                    let st = if full { TState::Fullscreen } else { TState::Maximized };
                    self.windows[i].set_state(st, false);
                    if full { self.set_fullscreen(&s, true) } else { self.set_maximized(&s, true) }
                } else if self.touch && self.touch_main_window(i) {
                    self.set_maximized(&s, true);
                } else {
                    self.windows[i].loc = self.place_window(&s);
                    self.windows[i].request_size(None);
                    self.windows[i].send_configure();
                }
            }
            self.fit_desktop_windows();
            self.keep_desktop_bottom();
            // the Touch shell shows the app that has the focus between its bars: the top window
            // gets it again (in app windows the desktop window's focus took it from the apps)
            if self.touch {
                let ws = self.workspaces.active;
                let top = self.windows.iter().rev().find(|w| w.mapped && !w.minimized && w.workspace == ws && !crate::xwayland::is_desktop_bg(w)).and_then(|w| w.wl_surface());
                self.focus_hand_on(top.as_ref());
            }
        }
        self.mark_dirty();
    }

    pub(crate) fn open_app_window(&mut self, i: usize) {
        let w = &mut self.windows[i];
        w.loc = (0, 0).into();
        w.set_tiled(true);
        let (title, app_id) = w.title_and_app_id();
        // the window geometry (no client-side shadow), else the whole surface
        let size = match &w.kind {
            // an X11 window has its X geometry before Xwayland associates a surface
            Kind::X11(x) => x.geometry().size,
            Kind::Wayland(_) => w
                .wl_surface()
                .map(|s| {
                    let g = crate::state::window_geometry(&s).size;
                    if g.w > 0 && g.h > 0 { g } else { crate::state::surface_size(&s) }
                })
                .unwrap_or_default(),
        };
        let id = w.id;
        let k = self.scale();
        let px = ((size.w as f64 * k).round() as i32, (size.h as f64 * k).round() as i32);
        let parent = self.windows[i].parent_id(&self.windows).or_else(|| self.windows_program_owner(i, &app_id));
        let modal = self.windows[i].is_modal();
        let dialog = window_is_dialog(&self.windows[i]);
        let fixed = self.windows[i].is_fixed_size();
        self.windows[i].host_size_asked = None;
        let maxd = matches!(self.windows[i].kind, Kind::Wayland(_)) && self.windows[i].has_state(TState::Maximized);
        let ev = WindowEvent::Open { id, title: title.clone(), app_id, size: px, parent, modal, dialog, fixed };
        self.sent_titles_insert(id, title);
        self.opened.insert(id);
        self.pending_reopen.retain(|(p, _)| *p != id);
        self.with_backend(|b| b.window_event(ev));
        // maximized before it was shown (a program that starts maximized): so is its Android window
        if maxd {
            self.with_backend(|b| b.window_event(WindowEvent::Maximize { id, on: true }));
        }
    }

    /// Window `i`'s Android window is brought to the front (app windows only; a window not open yet
    /// is not). At most once a second per window: a client minting its own activation tokens, or
    /// sending foreign-toplevel activates, cannot keep reordering Android's tasks.
    pub(crate) fn app_window_to_front(&mut self, i: usize, why: &str) {
        let id = self.windows[i].id;
        if !self.per_app || !self.opened.contains(&id) {
            return;
        }
        let now = Instant::now();
        if self.last_activate.get(&id).is_some_and(|t| now.duration_since(*t) < Duration::from_secs(1)) {
            return;
        }
        self.last_activate.insert(id, now);
        log::info!("app window {id} to the front: {why}");
        self.with_backend(|b| b.window_event(WindowEvent::Activate { id }));
    }

    /// Window `i`'s own icon was set or changed: when it is open as an app window, the host is told
    /// to fetch it again (a window not open yet is fetched at its open).
    pub(crate) fn own_icon_changed(&mut self, i: usize) {
        let id = self.windows[i].id;
        if self.per_app && self.opened.contains(&id) {
            self.with_backend(|b| b.window_event(WindowEvent::Icon { id }));
        }
    }

    /// A per-app window's client asked to be maximized or restored (Wine's maximize button and
    /// its window menu). Its Android window is asked to take the screen's usable area, or to go
    /// back (the host's `Maximize` event; Android reports the new size, which the client then
    /// gets). The client is answered at once, with the state and the window's present size:
    /// Wine maximizes its window to the display's size first and waits for this answer, and
    /// without one it went on with a layout the window did not show (its caption buttons no
    /// longer answered taps). A window not shown yet keeps its own state until it is.
    pub(crate) fn app_window_maximize(&mut self, surface: &WlSurface, on: bool) {
        let Some(i) = self.window_index(surface) else { return };
        let id = self.windows[i].id;
        let Some(size) = self.app_window_logical(id) else {
            // not shown yet (a program that starts maximized): its window opens maximized
            if matches!(self.windows[i].kind, Kind::Wayland(_)) {
                self.windows[i].set_state(TState::Maximized, on);
            }
            return;
        };
        if self.windows[i].set_state(TState::Maximized, on) {
            self.with_backend(|b| b.window_event(WindowEvent::Maximize { id, on }));
        }
        if let Some(t) = self.windows[i].toplevel().cloned() {
            if t.is_initial_configure_sent() {
                t.with_pending_state(|s| s.size = Some(size));
                t.send_configure();
            }
        }
    }

    /// The window a Windows program's further window belongs to. Wine's Wayland driver names no
    /// parent for the windows a program's window owns (its Find dialog, a tool window), so without
    /// this one would open as a main window, at the place and size Android remembers for the
    /// program's main window instead of its own size. A window of a program (`app_id` ends in
    /// ".exe") opened while the same client has another window in an Android window belongs to
    /// the topmost of those.
    fn windows_program_owner(&self, i: usize, app_id: &str) -> Option<u32> {
        if !app_id.to_ascii_lowercase().ends_with(".exe") {
            return None;
        }
        let client = |w: &crate::window::Window| match &w.kind {
            Kind::Wayland(t) => smithay::reexports::wayland_server::Resource::client(t.wl_surface()).map(|c| c.id()),
            Kind::X11(_) => None,
        };
        let me = client(&self.windows[i])?;
        self.windows
            .iter()
            .enumerate()
            .rev()
            .find(|(j, w)| *j != i && w.mapped && self.opened.contains(&w.id) && client(w).as_ref() == Some(&me))
            .map(|(_, w)| w.id)
    }

    /// A per-app window whose client drew at another size than its Android window's after it had
    /// taken that size (a program that puts back a size it saved once it is up, as Notepad++ does)
    /// is asked for the Android window's size again; the window cannot change its size from the
    /// Android side, so without this it would show black beside the program or cut it off. Asked
    /// once for each size it draws instead, so a client that cannot be that size is not asked
    /// on every commit. Fixed-size and fullscreen windows keep their own size.
    pub(crate) fn hold_app_window_size(&mut self, i: usize) {
        if !self.per_app {
            return;
        }
        let id = self.windows[i].id;
        let Some(host) = self.app_window_logical(id) else { return };
        let Kind::Wayland(t) = &self.windows[i].kind else { return };
        let t = t.clone();
        // the size it last took (acked, then committed with): not yet the host's, it is still
        // on its way to it
        let taken = t.with_committed_state(|s| s.map(|s| (s.size, s.states.contains(TState::Fullscreen))));
        let Some((Some(taken), false)) = taken else { return };
        if taken != host || self.windows[i].is_fixed_size() {
            return;
        }
        let s = t.wl_surface();
        let g = crate::state::window_geometry(s).size;
        let drawn = if g.w > 0 && g.h > 0 { g } else { crate::state::surface_size(s) };
        // a pixel off is the rounding of a fractional scale, not a size of its own
        let near = (drawn.w - host.w).abs() <= 1 && (drawn.h - host.h).abs() <= 1;
        if near || drawn.w <= 0 || drawn.h <= 0 {
            self.windows[i].host_size_asked = None;
            return;
        }
        if self.windows[i].host_size_asked == Some(drawn) {
            return;
        }
        self.windows[i].host_size_asked = Some(drawn);
        t.with_pending_state(|s| s.size = Some(host));
        t.send_configure();
    }

    pub(crate) fn close_app_window(&mut self, id: u32) {
        self.app_windows.remove(&id);
        self.pending_reopen.retain(|(p, _)| *p != id);
        self.sent_titles_remove(id);
        if self.opened.remove(&id) {
            self.with_backend(|b| b.window_event(WindowEvent::Close { id }));
        }
    }

    /// A per-app window's size in logical units (the host reports pixels; the scale can change).
    pub(crate) fn app_window_logical(&self, id: u32) -> Option<Size<i32, Logical>> {
        let (w, h) = *self.app_windows.get(&id)?;
        let k = self.scale();
        Some(((w as f64 / k).round() as i32, (h as f64 / k).round() as i32).into())
    }

    /// The host's window for `id` exists (or was resized) at `size` output pixels.
    pub fn app_window_size(&mut self, id: u32, size_px: (i32, i32)) {
        // a late report from a window asked for before the mode switched back, or never asked for
        if !self.per_app || !self.opened.contains(&id) {
            return;
        }
        self.app_windows.insert(id, size_px);
        self.configure_app_window(id);
        self.mark_dirty();
    }

    fn configure_app_window(&mut self, id: u32) {
        let Some(size) = self.app_window_logical(id) else { return };
        if let Some(i) = self.windows.iter().position(|w| w.id == id) {
            self.windows[i].loc = (0, 0).into();
            self.windows[i].request_size(Some(size));
            self.windows[i].send_configure();
        }
    }

    /// The output scale changed: per-app windows keep their pixel size, so their logical size
    /// changes.
    pub(crate) fn reconfigure_app_windows(&mut self) {
        let ids: Vec<u32> = self.app_windows.keys().copied().collect();
        for id in ids {
            self.configure_app_window(id);
        }
    }

    /// The user closed the host window: ask the client to close.
    pub fn app_window_close(&mut self, id: u32) {
        if let Some(w) = self.windows.iter().find(|w| w.id == id) {
            w.close();
        }
    }

    /// Host window `id` gained focus: keyboard to its toplevel. 0 is the desktop window: the
    /// keyboard leaves the apps (a panel menu takes it when it opens).
    pub fn app_window_focus(&mut self, id: u32) {
        self.focused_root = id;
        if id == 0 {
            // on the desktop the windows are inside the desktop window: its focus changes nothing
            if self.per_app {
                self.focus(None);
            }
            return;
        }
        self.focus_pending = None;
        if let Some(i) = self.windows.iter().position(|w| w.id == id) {
            self.windows[i].minimized = false;
            if let Some(s) = self.windows[i].wl_surface() {
                self.raise(&s);
                self.focus(Some(&s));
            } else {
                // an X11 window whose surface Xwayland has not attached yet: focused when it has
                self.focus_pending = Some(id);
            }
        }
    }

    /// A focus asked for before the window had its surface (see [`Self::app_window_focus`]).
    pub fn apply_pending_focus(&mut self) {
        let Some(id) = self.focus_pending else { return };
        let Some(i) = self.windows.iter().position(|w| w.id == id) else { self.focus_pending = None; return };
        if let Some(s) = self.windows[i].wl_surface() {
            self.focus_pending = None;
            if self.focused_root == id {
                self.raise(&s);
                self.focus(Some(&s));
            }
        }
    }

    /// The host window is gone (task removed, Activity finished): forget its surface. If the
    /// toplevel is still there (its client refused to close), it gets a new window shortly.
    pub fn app_window_gone(&mut self, id: u32) {
        self.app_windows.remove(&id);
        if self.opened.remove(&id) && self.per_app && self.windows.iter().any(|w| w.id == id && w.mapped && w.alive()) {
            self.pending_reopen.push((id, Instant::now() + REOPEN_AFTER));
        }
        self.mark_dirty();
    }

    /// Opens again the windows whose reopen is due (after each dispatch).
    pub fn reopen_app_windows(&mut self) {
        if self.pending_reopen.is_empty() {
            return;
        }
        let now = Instant::now();
        let due: Vec<u32> = self.pending_reopen.iter().filter(|(_, t)| *t <= now).map(|(id, _)| *id).collect();
        self.pending_reopen.retain(|(_, t)| *t > now);
        for id in due {
            if let Some(i) = self.windows.iter().position(|w| w.id == id && w.mapped && w.alive()) {
                if !self.opened.contains(&id) {
                    self.open_app_window(i);
                }
            }
        }
    }

    /// Input from host window `root` (0 = the desktop), positions relative to it.
    pub fn handle_input_from(&mut self, root: u32, ev: InputEvent) {
        // focus left a window that is no longer the focused one (another Kestrel window took
        // focus first): its loss must not reset the input the other window just started
        if matches!(ev, InputEvent::FocusLost { .. }) && root != self.focused_root {
            return;
        }
        // a gesture began in another window than the one losing focus (the fingers landed on a
        // window that is about to take the focus, and Android reports the old one's loss
        // first): the loss must not end the gesture, whose Ctrl or drag is the new window's
        if matches!(ev, InputEvent::FocusLost { .. }) && !self.touch_points.is_empty() && self.gesture_root.is_some_and(|g| g != root) {
            return;
        }
        self.input_root = root;
        // a window fitted into its Android window gets positions in its own coordinates
        let ev = match ev {
            InputEvent::PointerMotion { x, y, time } => {
                let (x, y) = self.unfit(root, x, y);
                InputEvent::PointerMotion { x, y, time }
            }
            InputEvent::Touch { kind, id, x, y, time } => {
                let (x, y) = self.unfit(root, x, y);
                InputEvent::Touch { kind, id, x, y, time }
            }
            ev => ev,
        };
        self.handle_input(ev);
    }

    /// Titles changed since last sent are passed to the host (after each dispatch).
    pub fn refresh_app_window_titles(&mut self) {
        if !self.per_app {
            return;
        }
        let changed: Vec<(u32, String)> = self
            .windows
            .iter()
            .filter(|w| w.mapped && self.opened.contains(&w.id))
            .filter_map(|w| {
                let (t, _) = w.title_and_app_id();
                (self.sent_titles_get(w.id) != Some(&t)).then_some((w.id, t))
            })
            .collect();
        for (id, title) in changed {
            self.sent_titles_insert(id, title.clone());
            self.with_backend(|b| b.window_event(WindowEvent::Title { id, title }));
        }
    }

    /// A per-app window's menus (Wine draws a program's menus as subsurfaces of its window,
    /// placed for the whole display) that reach past the Android window are moved inside it, so
    /// their last items can be reached: as far as needed, and no further; one taller or wider than
    /// the Android window is also drawn smaller to fit it. Input finds them where they are drawn
    /// (the hit list comes from the scene), and a client reads a press on a menu in the menu's
    /// own coordinates; for a menu drawn smaller the factor is returned for the input
    /// (`surface_under`). Not for a window drawn larger than its Android window (it is fitted
    /// whole instead, [`Self::fit_app_windows`]).
    pub(crate) fn keep_menus_in_app_window(&self, id: u32, root: &WlSurface, layers: &mut [crate::scene::Layer]) -> Vec<(smithay::reexports::wayland_server::backend::ObjectId, f64)> {
        let mut scaled = Vec::new();
        let Some(host) = self.app_window_logical(id) else { return scaled };
        let rid = root.id();
        let Some(win) = layers.iter().find(|l| l.surface == rid).map(|l| l.dst) else { return scaled };
        if self.fit_of(id, win.size).is_some() || host.w <= 0 || host.h <= 0 {
            return scaled;
        }
        let inside = |r: smithay::utils::Rectangle<i32, Logical>, o: smithay::utils::Rectangle<i32, Logical>| {
            r.loc.x >= o.loc.x && r.loc.y >= o.loc.y && r.loc.x + r.size.w <= o.loc.x + o.size.w && r.loc.y + r.size.h <= o.loc.y + o.size.h
        };
        let area = smithay::utils::Rectangle::<i32, Logical>::new((0, 0).into(), host);
        for l in layers.iter_mut().filter(|l| l.surface != rid) {
            let r = l.dst;
            // part of the window's own content (its client area), or already in reach
            if inside(r, win) || inside(r, area) || r.size.w <= 0 || r.size.h <= 0 {
                continue;
            }
            let f = (host.w as f64 / r.size.w as f64).min(host.h as f64 / r.size.h as f64).min(1.0);
            let size: Size<i32, Logical> = ((r.size.w as f64 * f).floor() as i32, (r.size.h as f64 * f).floor() as i32).into();
            l.dst.size = size;
            l.dst.loc.x = r.loc.x.clamp(0, host.w - size.w);
            l.dst.loc.y = r.loc.y.clamp(0, host.h - size.h);
            if f < 1.0 {
                scaled.push((l.surface.clone(), f));
            }
        }
        scaled
    }

    /// How window `id`, drawn at `drawn`, is fitted into its Android window: a window as large as
    /// the display or larger (a fullscreen Windows program, whose picture Wine sizes for the whole
    /// display, or a program Wine keeps at the display's size) that does not fit its Android
    /// window is scaled down to fit it, centred, with even bars, rather than cut off at the
    /// right and bottom. The factor and the picture's offset (logical).
    pub(crate) fn fit_of(&self, id: u32, drawn: Size<i32, Logical>) -> Option<(f64, smithay::utils::Point<f64, Logical>)> {
        let host = self.app_window_logical(id)?;
        let out = self.output_size();
        if drawn.w < out.w || drawn.h < out.h || (drawn.w <= host.w && drawn.h <= host.h) || host.w <= 0 || host.h <= 0 {
            return None;
        }
        let f = (host.w as f64 / drawn.w as f64).min(host.h as f64 / drawn.h as f64);
        let off = ((host.w as f64 - drawn.w as f64 * f) / 2.0, (host.h as f64 - drawn.h as f64 * f) / 2.0);
        Some((f, off.into()))
    }

    /// Scales the layers (and bitmaps) of per-app windows that are fitted ([`Self::fit_of`]) and
    /// remembers the fit for their input.
    pub(crate) fn fit_app_windows(&mut self, scene: &mut crate::scene::Scene) {
        self.app_fit.clear();
        if !self.per_app {
            return;
        }
        for w in self.windows.iter().filter(|w| w.mapped && self.app_windows.contains_key(&w.id)) {
            let Some(root) = w.wl_surface() else { continue };
            let rid = root.id();
            let Some(win) = scene.layers.iter().find(|l| l.surface == rid && l.root == w.id).map(|l| l.dst) else { continue };
            if let Some(fit) = self.fit_of(w.id, win.size) {
                self.app_fit.insert(w.id, fit);
            }
        }
        let map = |r: smithay::utils::Rectangle<i32, Logical>, (f, off): (f64, smithay::utils::Point<f64, Logical>)| {
            let x0 = off.x + r.loc.x as f64 * f;
            let y0 = off.y + r.loc.y as f64 * f;
            let x1 = off.x + (r.loc.x + r.size.w) as f64 * f;
            let y1 = off.y + (r.loc.y + r.size.h) as f64 * f;
            smithay::utils::Rectangle::<i32, Logical>::new((x0.round() as i32, y0.round() as i32).into(), ((x1.round() - x0.round()) as i32, (y1.round() - y0.round()) as i32).into())
        };
        for l in scene.layers.iter_mut() {
            if let Some(fit) = self.app_fit.get(&l.root) {
                l.dst = map(l.dst, *fit);
            }
        }
        for d in scene.decos.iter_mut() {
            if let Some(fit) = self.app_fit.get(&d.root) {
                d.dst = map(d.dst, *fit);
            }
        }
    }

    /// A position (output pixels, from Android) in a fitted per-app window, as the window's own.
    pub(crate) fn unfit(&self, root: u32, x: f64, y: f64) -> (f64, f64) {
        let Some((f, off)) = self.app_fit.get(&root) else { return (x, y) };
        let k = self.scale();
        ((x - off.x * k) / f, (y - off.y * k) / f)
    }

    pub fn window_id_of(&self, s: &WlSurface) -> Option<u32> {
        self.windows.iter().find(|w| w.is(s)).map(|w| w.id)
    }
}
