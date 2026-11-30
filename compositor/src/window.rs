//! A managed window: an xdg-shell toplevel or an X11 window (through Xwayland). The window
//! stack, focus, move/resize and the panel's task list work on this type and never need to know
//! which protocol is behind it.

use smithay::{
    reexports::{
        wayland_protocols::xdg::shell::server::xdg_toplevel::State as TState,
        wayland_server::{protocol::wl_surface::WlSurface, Resource},
    },
    utils::{Logical, Point, Rectangle, Size},
    wayland::{compositor::with_states, shell::xdg::{ToplevelSurface, XdgToplevelSurfaceData}},
    xwayland::X11Surface,
};

#[derive(Debug, Clone, PartialEq)]
pub enum Kind {
    Wayland(ToplevelSurface),
    X11(X11Surface),
}

pub struct Window {
    pub kind: Kind,
    /// Top-left of the window geometry in output coordinates.
    pub loc: Point<i32, Logical>,
    pub mapped: bool,
    pub minimized: bool,
    /// Geometry to return to after maximize.
    pub restore: Option<Rectangle<i32, Logical>>,
    /// Geometry to return to after fullscreen.
    pub restore_full: Option<Rectangle<i32, Logical>>,
    /// The workspace it belongs to (set when it maps).
    pub workspace: usize,
    /// Stable id, also the per-app window's id on the host.
    pub id: u32,
    /// A modal dialog (xdg-dialog-v1 hint; X11 reads its own state).
    pub modal_hint: bool,
    /// What a client that bound xdg-decoration asked for: Some(true) server-side, Some(false)
    /// client-side; None: it did not bind it (it draws its own frame or none).
    pub deco_req: Option<bool>,
    /// The client asked for client-side itself (not just bound xdg-decoration): that wins over
    /// the known-app list.
    pub deco_client_asked: bool,
    /// The compositor told it server-side (and draws its bar, see deco.rs).
    pub deco_server: bool,
    /// An X11 window's maximized state before per-app mode maximized it (given back after).
    pre_tile_maximized: Option<bool>,
}

impl Window {
    pub fn new(kind: Kind) -> Window {
        Window { kind, loc: (0, 0).into(), mapped: false, minimized: false, restore: None, restore_full: None, workspace: 0, id: next_id(), modal_hint: false, deco_req: None, deco_client_asked: false, deco_server: false, pre_tile_maximized: None }
    }

    /// The surface the window's content is on (an X11 window gets one once Xwayland associates it).
    pub fn wl_surface(&self) -> Option<WlSurface> {
        match &self.kind {
            Kind::Wayland(t) => Some(t.wl_surface().clone()),
            Kind::X11(x) => x.wl_surface(),
        }
    }

    pub fn is(&self, s: &WlSurface) -> bool {
        match &self.kind {
            Kind::Wayland(t) => t.wl_surface() == s,
            Kind::X11(x) => x.wl_surface().as_ref() == Some(s),
        }
    }

    pub fn alive(&self) -> bool {
        match &self.kind {
            Kind::Wayland(t) => t.alive(),
            Kind::X11(x) => x.alive(),
        }
    }

    pub fn has_state(&self, st: TState) -> bool {
        match &self.kind {
            Kind::Wayland(t) => t.with_pending_state(|s| s.states.contains(st)),
            Kind::X11(x) => match st {
                TState::Maximized => x.is_maximized(),
                TState::Fullscreen => x.is_fullscreen(),
                TState::Activated => x.is_activated(),
                _ => false,
            },
        }
    }

    /// Sets or clears a state; true when it changed. Call [`Window::send_configure`] after.
    pub fn set_state(&self, st: TState, on: bool) -> bool {
        if self.has_state(st) == on {
            return false;
        }
        match &self.kind {
            Kind::Wayland(t) => {
                t.with_pending_state(|s| if on { s.states.set(st) } else { s.states.unset(st) });
            }
            Kind::X11(x) => {
                let _ = match st {
                    TState::Maximized => x.set_maximized(on),
                    TState::Fullscreen => x.set_fullscreen(on),
                    TState::Activated => x.set_activated(on),
                    _ => Ok(()),
                };
            }
        }
        true
    }

    /// Tiled on all four edges (per-app windows): the client draws no shadow or rounded
    /// corners, the Android window's edge is its edge.
    pub fn set_tiled(&mut self, on: bool) {
        match &self.kind {
            Kind::Wayland(t) => t.with_pending_state(|s| {
                for st in [TState::TiledLeft, TState::TiledRight, TState::TiledTop, TState::TiledBottom] {
                    if on { s.states.set(st); } else { s.states.unset(st); }
                }
            }),
            // X11 has no tiled state; maximized is what makes X11 toolkits drop the shadow. The
            // state it had before is given back afterwards.
            Kind::X11(x) => {
                if on {
                    if self.pre_tile_maximized.is_none() {
                        self.pre_tile_maximized = Some(x.is_maximized());
                    }
                    let _ = x.set_maximized(true);
                } else if let Some(was) = self.pre_tile_maximized.take() {
                    let _ = x.set_maximized(was);
                }
            }
        }
    }

    /// The size the compositor asks for (None: the client chooses).
    pub fn request_size(&self, size: Option<Size<i32, Logical>>) {
        match &self.kind {
            Kind::Wayland(t) => t.with_pending_state(|s| s.size = size),
            Kind::X11(x) => {
                if let Some(sz) = size {
                    let _ = x.configure(Rectangle::new(self.loc, sz));
                }
            }
        }
    }

    /// Sends pending states and size (xdg: once the initial configure went out; X11: position too).
    pub fn send_configure(&self) {
        match &self.kind {
            Kind::Wayland(t) => {
                if t.is_initial_configure_sent() {
                    t.send_pending_configure();
                }
            }
            Kind::X11(x) => {
                let g = x.geometry();
                let _ = x.configure(Rectangle::new(self.loc, g.size));
            }
        }
    }

    pub fn close(&self) {
        match &self.kind {
            Kind::Wayland(t) => t.send_close(),
            Kind::X11(x) => {
                let _ = x.close();
            }
        }
    }

    /// The window this one is a dialog or child of, if any (`windows` is the window list).
    pub fn parent_id(&self, windows: &[Window]) -> Option<u32> {
        match &self.kind {
            Kind::Wayland(t) => {
                let p = t.parent()?;
                windows.iter().find(|w| w.is(&p)).map(|w| w.id)
            }
            Kind::X11(x) => {
                let p = x.is_transient_for()?;
                windows.iter().find(|w| matches!(&w.kind, Kind::X11(o) if o.window_id() == p)).map(|w| w.id)
            }
        }
    }

    /// A fixed-size window (min = max): a dialog that has no parent or modal hint (GTK 3's
    /// message dialogs over a main window that is not there yet), which Back closes like one.
    pub fn is_fixed_size(&self) -> bool {
        match &self.kind {
            Kind::Wayland(t) => with_states(t.wl_surface(), |s| {
                let mut c = s.cached_state.get::<smithay::wayland::shell::xdg::SurfaceCachedState>();
                let c = c.current();
                c.max_size.w > 0 && c.max_size.h > 0 && c.min_size == c.max_size
            }),
            Kind::X11(x) => matches!((x.min_size(), x.max_size()), (Some(a), Some(b)) if a == b && b.w > 0),
        }
    }

    pub fn is_modal(&self) -> bool {
        match &self.kind {
            Kind::Wayland(_) => self.modal_hint,
            Kind::X11(x) => x.is_modal(),
        }
    }

    pub fn title_and_app_id(&self) -> (String, String) {
        match &self.kind {
            Kind::Wayland(t) => with_states(t.wl_surface(), |s| {
                s.data_map
                    .get::<XdgToplevelSurfaceData>()
                    .map(|d| {
                        let d = d.lock().unwrap();
                        (d.title.clone().unwrap_or_default(), d.app_id.clone().unwrap_or_default())
                    })
                    .unwrap_or_default()
            }),
            Kind::X11(x) => (x.title(), x.class()),
        }
    }

    /// Where the surface's origin is relative to the window geometry's (xdg window geometry).
    pub fn geometry_offset(&self) -> Point<i32, Logical> {
        match (&self.kind, self.wl_surface()) {
            (Kind::Wayland(_), Some(s)) => crate::state::window_geometry(&s).loc,
            _ => (0, 0).into(),
        }
    }

    pub fn is_wayland(&self, t: &ToplevelSurface) -> bool {
        matches!(&self.kind, Kind::Wayland(x) if x == t)
    }

    pub fn is_x11(&self, w: &X11Surface) -> bool {
        matches!(&self.kind, Kind::X11(x) if x == w)
    }

    pub fn toplevel(&self) -> Option<&ToplevelSurface> {
        match &self.kind {
            Kind::Wayland(t) => Some(t),
            Kind::X11(_) => None,
        }
    }

    /// Whether the window belongs in window lists (the switcher): an X11 window that asks to stay
    /// out of the taskbar, a utility, splash, dock or desktop window, or an override-redirect
    /// one does not; every Wayland toplevel does.
    pub fn listable(&self) -> bool {
        match &self.kind {
            Kind::Wayland(_) => true,
            Kind::X11(x) => x11_listable(x.is_skip_taskbar(), x.window_type(), x.is_override_redirect()),
        }
    }

    /// What tells two windows of one application apart from others: the app id (Wayland) or the
    /// window class (X11), lower-cased; empty when it has neither.
    pub fn app_key(&self) -> String {
        self.title_and_app_id().1.to_lowercase()
    }

    /// The X11 window id, 0 for a Wayland window.
    pub fn x11_id(&self) -> u32 {
        match &self.kind {
            Kind::Wayland(_) => 0,
            Kind::X11(x) => x.window_id(),
        }
    }

    #[allow(dead_code)]
    fn _id(&self) -> Option<u32> {
        self.wl_surface().map(|s| s.id().protocol_id())
    }
}

fn next_id() -> u32 {
    static NEXT: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(1);
    NEXT.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
}

/// The decision behind [`Window::listable`] for an X11 window.
pub fn x11_listable(skip_taskbar: bool, ty: Option<smithay::xwayland::xwm::WmWindowType>, override_redirect: bool) -> bool {
    use smithay::xwayland::xwm::WmWindowType as T;
    !skip_taskbar && !override_redirect && !matches!(ty, Some(T::Utility | T::Splash | T::Dock | T::Desktop))
}

#[cfg(test)]
mod listable_tests {
    use super::x11_listable;
    use smithay::xwayland::xwm::WmWindowType as T;

    #[test]
    fn x11_listable_cases() {
        assert!(x11_listable(false, None, false));
        assert!(x11_listable(false, Some(T::Normal), false));
        assert!(x11_listable(false, Some(T::Dialog), false));
        assert!(!x11_listable(true, Some(T::Normal), false), "skip-taskbar");
        assert!(!x11_listable(false, Some(T::Normal), true), "override-redirect");
        for t in [T::Utility, T::Splash, T::Dock, T::Desktop] {
            assert!(!x11_listable(false, Some(t), false), "{t:?}");
        }
    }
}
