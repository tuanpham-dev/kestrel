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
    /// The icon the client gave the window itself (xdg-toplevel-icon), for windows no desktop
    /// entry names.
    pub own_icon: Option<std::sync::Arc<OwnIcon>>,
    /// Per-app window: the size the client last drew instead of its Android window's size, after
    /// it had taken that size and was asked for it again (it is not asked twice for one size).
    pub host_size_asked: Option<Size<i32, Logical>>,
}

/// Icon sides (logical) the compositor asks clients for.
pub const OWN_ICON_SIZES: [i32; 4] = [32, 48, 64, 128];
/// The side of the icon kept when a client offers several: the largest not above it.
pub const OWN_ICON_WANT: i32 = 256;
/// No icon buffer larger than this is read.
pub const OWN_ICON_MAX: i32 = 512;

/// A window's own icon: premultiplied RGBA, rows packed.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct OwnIcon {
    pub w: u32,
    pub h: u32,
    pub rgba: Vec<u8>,
    /// FNV-1a of the size and pixels: a changed icon is drawn again.
    pub hash: u32,
}

/// Which of the icon buffers of sides `sides` to keep: the largest at most
/// [`OWN_ICON_WANT`], else the smallest at most [`OWN_ICON_MAX`].
pub fn pick_own_icon(sides: &[i32]) -> Option<usize> {
    let ok = |s: i32| s > 0 && s <= OWN_ICON_MAX;
    let small = sides.iter().enumerate().filter(|(_, s)| ok(**s) && **s <= OWN_ICON_WANT).max_by_key(|(_, s)| **s);
    let big = || sides.iter().enumerate().filter(|(_, s)| ok(**s)).min_by_key(|(_, s)| **s);
    small.or_else(big).map(|(i, _)| i)
}

/// An icon copied from wl_shm pixels (`px` from the buffer's offset to the pool's end): ARGB8888
/// or, `opaque`, XRGB8888 (little-endian, so B, G, R, A bytes). None when the size is out of
/// range, the stride is not exactly one row, or the pool is too short.
pub fn own_icon_from_shm(px: &[u8], w: i32, h: i32, stride: i32, opaque: bool) -> Option<OwnIcon> {
    if w <= 0 || h <= 0 || w > OWN_ICON_MAX || h > OWN_ICON_MAX || stride != w * 4 {
        return None;
    }
    let len = (stride as usize).checked_mul(h as usize)?;
    let src = px.get(..len)?;
    let mut rgba = Vec::with_capacity(len);
    for p in src.chunks_exact(4) {
        rgba.extend_from_slice(&[p[2], p[1], p[0], if opaque { 255 } else { p[3] }]);
    }
    let mut head = (w as u32).to_le_bytes().to_vec();
    head.extend((h as u32).to_le_bytes());
    let hash = crate::switcher_feed::fnv1a(&[head, rgba.clone()].concat());
    Some(OwnIcon { w: w as u32, h: h as u32, rgba, hash })
}

/// An icon from an X11 window's `_NET_WM_ICON` (`data`: width, height and width*height ARGB words,
/// again for each further size, not premultiplied): the size [`pick_own_icon`] keeps. None when no
/// size is usable.
pub fn own_icon_from_net_wm_icon(data: &[u32]) -> Option<OwnIcon> {
    // (offset of the pixels, width, height); a size cut short ends the list
    let mut sizes: Vec<(usize, i32, i32)> = Vec::new();
    let mut at = 0usize;
    while let (Some(&w), Some(&h)) = (data.get(at), data.get(at + 1)) {
        let n = (w as usize).checked_mul(h as usize)?;
        if w == 0 || h == 0 || at + 2 + n > data.len() {
            break;
        }
        if w == h && w <= OWN_ICON_MAX as u32 {
            sizes.push((at + 2, w as i32, h as i32));
        }
        at += 2 + n;
    }
    let k = pick_own_icon(&sizes.iter().map(|s| s.1).collect::<Vec<_>>())?;
    let (off, w, h) = sizes[k];
    let mut px = Vec::with_capacity((w * h * 4) as usize);
    for &v in &data[off..off + (w * h) as usize] {
        let a = v >> 24;
        // premultiplied, as the pictures of Wayland icons are; bytes in wl_shm's B, G, R, A order
        let m = |c: u32| ((c * a + 127) / 255) as u8;
        px.extend_from_slice(&[m(v & 0xff), m((v >> 8) & 0xff), m((v >> 16) & 0xff), a as u8]);
    }
    own_icon_from_shm(&px, w, h, w * 4, false)
}

impl Window {
    pub fn new(kind: Kind) -> Window {
        Window { kind, loc: (0, 0).into(), mapped: false, minimized: false, restore: None, restore_full: None, workspace: 0, id: next_id(), modal_hint: false, deco_req: None, deco_client_asked: false, deco_server: false, pre_tile_maximized: None, own_icon: None, host_size_asked: None }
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

#[cfg(test)]
mod own_icon_tests {
    use super::*;

    #[test]
    fn net_wm_icon_takes_the_best_size_and_premultiplies() {
        // 2x2 half-transparent red, then a 4x4 opaque green: the larger is kept
        let mut d = vec![2, 2];
        d.extend([0x80ff0000u32; 4]);
        d.extend([4, 4]);
        d.extend([0xff00ff00u32; 16]);
        let i = own_icon_from_net_wm_icon(&d).unwrap();
        assert_eq!((i.w, i.h), (4, 4));
        assert_eq!(&i.rgba[..4], &[0, 255, 0, 255]);
        let only = own_icon_from_net_wm_icon(&d[..6]).unwrap();
        assert_eq!((only.w, &only.rgba[..4]), (2, &[128u8, 0, 0, 128][..]));
        // the second size cut short: the first is used; non-square, empty: none
        assert_eq!(own_icon_from_net_wm_icon(&d[..12]).unwrap().w, 2);
        assert!(own_icon_from_net_wm_icon(&d[..5]).is_none());
        assert!(own_icon_from_net_wm_icon(&[2, 3, 0, 0, 0, 0, 0, 0]).is_none());
        assert!(own_icon_from_net_wm_icon(&[]).is_none());
    }

    #[test]
    fn the_largest_up_to_256_else_the_smallest_up_to_512() {
        assert_eq!(pick_own_icon(&[32, 256, 48]), Some(1));
        assert_eq!(pick_own_icon(&[16, 300, 128]), Some(2));
        // none small enough: the smallest that is readable at all
        assert_eq!(pick_own_icon(&[512, 300, 1024]), Some(1));
        assert_eq!(pick_own_icon(&[1024, 513]), None);
        assert_eq!(pick_own_icon(&[0, -4]), None);
        assert_eq!(pick_own_icon(&[]), None);
    }

    #[test]
    fn shm_pixels_become_rgba() {
        // two pixels a row, two rows: B, G, R, A bytes
        let px = [1, 2, 3, 128, 4, 5, 6, 255, 7, 8, 9, 0, 10, 11, 12, 64];
        let i = own_icon_from_shm(&px, 2, 2, 8, false).unwrap();
        assert_eq!((i.w, i.h), (2, 2));
        assert_eq!(i.rgba, vec![3, 2, 1, 128, 6, 5, 4, 255, 9, 8, 7, 0, 12, 11, 10, 64]);
        // XRGB: alpha is whatever the byte says, the icon is opaque
        let x = own_icon_from_shm(&px, 2, 2, 8, true).unwrap();
        assert!(x.rgba.chunks(4).all(|p| p[3] == 255));
        assert_ne!(i.hash, x.hash, "other pixels, other hash");
        // the pool may run on past the icon
        let mut long = px.to_vec();
        long.extend([0; 32]);
        assert_eq!(own_icon_from_shm(&long, 2, 2, 8, false).unwrap(), i);
    }

    #[test]
    fn bad_shm_icons_are_refused() {
        let px = vec![0u8; 16 * 16 * 4 + 64];
        assert!(own_icon_from_shm(&px, 16, 16, 64, false).is_some());
        assert!(own_icon_from_shm(&px, 16, 16, 68, false).is_none(), "padded rows");
        assert!(own_icon_from_shm(&px, 16, 16, 60, false).is_none(), "stride below a row");
        assert!(own_icon_from_shm(&px[..16 * 16 * 4 - 1], 16, 16, 64, false).is_none(), "pool too short");
        assert!(own_icon_from_shm(&px, 0, 0, 0, false).is_none());
        let big = vec![0u8; 513 * 513 * 4];
        assert!(own_icon_from_shm(&big, 513, 513, 513 * 4, false).is_none(), "above 512");
        assert!(own_icon_from_shm(&big, 512, 512, 512 * 4, false).is_some());
    }
}
