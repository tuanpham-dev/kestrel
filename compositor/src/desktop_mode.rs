//! Per-app windows: in DeX or on an external display every toplevel, Wayland or X11,
//! is its own Android window. The compositor tells the host to open, retitle and close them
//! (`Backend::window_event`); the host lends each one's surface and reports its size; input
//! from a window is handled against that window's layers only.

use std::time::{Duration, Instant};

use smithay::{
    reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::State as TState,
    reexports::wayland_server::protocol::wl_surface::WlSurface,
    utils::{Logical, Size},
};

use crate::{backend::WindowEvent, input::InputEvent, state::Kestrel, window::Kind};

/// How long after its Android window closed a toplevel that is still there gets a new one.
const REOPEN_AFTER: Duration = Duration::from_millis(500);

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
                if self.windows[i].mapped {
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
            // the others are placed like new windows at their own size
            for i in 0..self.windows.len() {
                let Some(s) = self.windows[i].wl_surface() else { continue };
                let (maxd, full) = (self.windows[i].has_state(TState::Maximized), self.windows[i].has_state(TState::Fullscreen));
                self.windows[i].restore = None;
                self.windows[i].restore_full = None;
                if full || maxd {
                    let st = if full { TState::Fullscreen } else { TState::Maximized };
                    self.windows[i].set_state(st, false);
                    if full { self.set_fullscreen(&s, true) } else { self.set_maximized(&s, true) }
                } else {
                    self.windows[i].loc = self.place_window(&s);
                    self.windows[i].request_size(None);
                    self.windows[i].send_configure();
                }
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
        let (parent, modal) = (self.windows[i].parent_id(&self.windows), self.windows[i].is_modal());
        let ev = WindowEvent::Open { id, title: title.clone(), app_id, size: px, parent, modal };
        self.sent_titles_insert(id, title);
        self.opened.insert(id);
        self.pending_reopen.retain(|(p, _)| *p != id);
        self.with_backend(|b| b.window_event(ev));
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

    pub fn window_id_of(&self, s: &WlSurface) -> Option<u32> {
        self.windows.iter().find(|w| w.is(s)).map(|w| w.id)
    }
}
