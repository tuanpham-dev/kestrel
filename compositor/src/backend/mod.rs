//! Presentation backends. The compositor core builds a [`Scene`](crate::scene::Scene) after
//! every applied commit; a backend shows it (Android: one `ASurfaceControl` per layer) or,
//! for tests, records it (`headless`).

pub mod headless;
#[cfg(target_os = "android")]
pub mod android;

use crate::scene::Scene;

/// What draws the guest's graphics this session: the app's one recorded choice (the `Driver` ordinals of the
/// app's session package: software 0, Turnip 1, Venus 2). Anything else reads as software.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Driver {
    Software,
    Turnip,
    Venus,
}

impl Driver {
    pub fn from_ordinal(n: i32) -> Driver {
        match n {
            1 => Driver::Turnip,
            2 => Driver::Venus,
            _ => Driver::Software,
        }
    }

    /// The device node whose `dev_t` `linux-dmabuf` feedback names for this driver: the KGSL device (Turnip's
    /// dmabufs are allocated there); none for Venus and software: with the dma-heap as main device Mesa's EGL DRM
    /// path fails and its fallback drops Zink, so a Venus session offers no `linux-dmabuf` global and clients
    /// present through shm (Vulkan WSI `MESA_VK_WSI_DEBUG=sw`).
    pub fn dmabuf_node(self) -> Option<&'static std::ffi::CStr> {
        match self {
            Driver::Turnip => Some(c"/dev/kgsl-3d0"),
            Driver::Venus | Driver::Software => None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::Driver;

    #[test]
    fn ordinals_follow_the_app_enum() {
        assert_eq!(Driver::from_ordinal(0), Driver::Software);
        assert_eq!(Driver::from_ordinal(1), Driver::Turnip);
        assert_eq!(Driver::from_ordinal(2), Driver::Venus);
        assert_eq!(Driver::from_ordinal(7), Driver::Software);
        assert_eq!(Driver::from_ordinal(-1), Driver::Software);
    }

    #[test]
    fn dmabuf_node_per_driver() {
        assert_eq!(Driver::Turnip.dmabuf_node().unwrap().to_bytes(), b"/dev/kgsl-3d0");
        assert!(Driver::Venus.dmabuf_node().is_none());
        assert!(Driver::Software.dmabuf_node().is_none());
    }
}

/// What the compositor needs from whatever shows its output.
pub trait Backend {
    /// Output size in physical pixels and refresh rate in mHz.
    fn mode(&self) -> ((i32, i32), i32);
    /// Shows a new scene. The backend owns buffer release from here: it calls
    /// `WlBuffer::release` on a layer's buffer once it no longer reads from it.
    fn present(&mut self, scene: &Scene);
    /// Whether host window `root` (0: the desktop) has a surface to show layers on now.
    fn has_root(&self, _root: u32) -> bool {
        true
    }
    /// For reaching backend-specific controls (the Android window) through the trait object.
    fn as_any(&mut self) -> &mut dyn std::any::Any;
    /// `dev_t` named as the main device in `linux-dmabuf` feedback; None: no `linux-dmabuf` global.
    fn dmabuf_device(&self) -> Option<u64> {
        None
    }
    /// A file descriptor that becomes readable when [`Backend::dispatch`] has work (buffer
    /// releases signalled by the display system). Read once, at startup.
    fn wake_fd(&self) -> Option<std::os::fd::RawFd> {
        None
    }
    /// Handles what `wake_fd` announced.
    fn dispatch(&mut self) -> Events {
        Events::default()
    }
    /// True when frame callbacks follow the display ([`Events::vsync_ms`]) rather than going out
    /// right after each presentation.
    fn paces_frames(&self) -> bool {
        false
    }
    /// True when [`Events::presented`] reports when each scene reached the display:
    /// presentation-time feedback then waits for it instead of reporting the latch.
    fn reports_presentation(&self) -> bool {
        false
    }
    /// False while there is nowhere to present (no Android window): scenes wait, no timers run.
    fn presenting(&self) -> bool {
        true
    }
    /// Whether a new scene can be presented now (a paced backend holds a new scene until the
    /// previous one has been latched by the display system).
    fn ready(&self) -> bool {
        true
    }
    /// When to call [`Backend::drop_idle_rates`]: Some while a surface holds a frame rate request
    /// that ends when it stops drawing.
    fn rate_check_after(&self) -> Option<std::time::Duration> {
        None
    }
    /// Withdraws the requests of surfaces that stopped; when to check again, None: none are left.
    fn drop_idle_rates(&mut self) -> Option<std::time::Duration> {
        None
    }
    /// Asks for (or stops) vsync events; an idle display should not wake the compositor.
    fn want_vsync(&mut self, _want: bool) {}
    /// The cursor the host should show: a named shape (`cursor-shape` names, e.g. "default",
    /// "text", "pointer"), or None when the compositor draws the client's cursor itself or the
    /// cursor is hidden.
    fn set_host_cursor(&mut self, _name: Option<&'static str>) {}
    /// Per-app windows to open, retitle or close.
    fn window_event(&mut self, _ev: WindowEvent) {}
    /// The focused text field changed: show or hide the on-screen keyboard, its text, its
    /// cursor.
    fn ime_event(&mut self, _ev: crate::ime::ImeEvent) {}
    /// The labels of the user's keymap changed (see `keylabels`): for the app's PC keyboard.
    fn keymap(&mut self, _text: String) {}
    /// Caps Lock and Num Lock changed.
    fn key_locks(&mut self, _caps: bool, _num: bool) {}
    /// The display's refresh rate changed (mHz), e.g. the window moved to another display.
    fn set_refresh(&mut self, _mhz: i32) {}
    /// Show this client-drawn cursor (replaces any named cursor until the next one).
    fn set_host_cursor_image(&mut self, _img: &CursorImage) {}
    /// Capture the mouse for host window `root` (raw movement, no Android pointer) while a game
    /// holds a pointer lock there, or stop capturing (None).
    fn pointer_capture(&mut self, _root: Option<u32>) {}
    /// What the host draws for a touch gesture: the press-and-hold ring and the haptic tick.
    fn gesture(&mut self, _ev: GestureEvent) {}
    /// Keyboard focus moved to a window of app `app_id` (kind 0 Wayland, 1 X11).
    fn focus_app(&mut self, _app_id: &str, _title: &str, _kind: u8) {}
    /// True when events carry the real CLOCK_MONOTONIC and the gesture timer (a calloop timer for
    /// the recogniser's deadlines) may be armed. Tests use synthetic event times and do not.
    fn real_clock(&self) -> bool {
        false
    }
    /// Reads the pixels the backend shows for `surface` from its own copy of them (premultiplied
    /// B,G,R,A rows): `f(pixels, width, height, stride)`. None: it keeps no copy of that surface's
    /// pixels, and the client's buffer, which it still holds, is read instead. Some(false): its
    /// copy could not be read (the client's buffer is not to be read: it was released).
    fn read_copy(&mut self, _surface: &smithay::reexports::wayland_server::backend::ObjectId, _f: &mut dyn FnMut(&[u8], usize, usize, usize)) -> Option<bool> {
        None
    }
    /// Whether the backend still holds `buffer` from a scene and will release it itself (a
    /// buffer it shows or reads in place). The core then never releases it: a buffer presented,
    /// attached again and replaced before the next scene would otherwise be released twice.
    fn holds(&self, _buffer: &smithay::reexports::wayland_server::protocol::wl_buffer::WlBuffer) -> bool {
        false
    }
}

/// Drawing and feedback for the touch gestures. Positions are
/// output pixels; times are CLOCK_MONOTONIC ms.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum GestureEvent {
    /// The ring appears at `start_ms` and is full at `full_ms`, over host window `root`.
    Ring { root: u32, x: i32, y: i32, start_ms: u32, full_ms: u32 },
    RingOff,
    /// A haptic tick; `kind` 0: right-click, 1: drag start.
    Tick { kind: u8 },
}

/// A client-drawn cursor for the host to show (per-app windows): straight-alpha 0xAARRGGBB
/// pixels, row by row, and the hotspot in pixels.
#[derive(Debug, Clone, PartialEq)]
pub struct CursorImage {
    pub width: i32,
    pub height: i32,
    pub hotspot: (i32, i32),
    pub pixels: Vec<u32>,
}

/// What the host must do with per-app windows.
#[derive(Debug, Clone, PartialEq)]
pub enum WindowEvent {
    /// A toplevel needs its own Android window. `size` is the client's own size in output
    /// pixels (0×0 when it has not drawn yet).
    /// `parent` is the window it is a dialog of (shown over it); a `modal` one stays above it.
    /// `dialog`: the window is a dialog by what the client said (modal, X11 dialog type), whether or
    /// not it names a parent: the host places one without a parent over the program's main window.
    /// `fixed`: it cannot be resized (min = max), which a dialog often is and a game's or a tool's
    /// main window can be too: the host takes it for a dialog only when its program has a main
    /// window open.
    Open { id: u32, title: String, app_id: String, size: (i32, i32), parent: Option<u32>, modal: bool, dialog: bool, fixed: bool },
    Title { id: u32, title: String },
    Close { id: u32 },
    /// The client asked to be minimized.
    Minimize { id: u32 },
    /// The client asked to be brought to the front (xdg-activation: a notification's action,
    /// another app handing over).
    Activate { id: u32 },
    /// A drag started from host window `root` (0: the desktop), with the pointer or touch point
    /// `touch`: the host carries it across its windows until [`WindowEvent::DragEnd`].
    DragStart { root: u32, touch: Option<i32> },
    DragEnd,
    /// The client asked to be maximized (`on`) or restored: its Android window takes the
    /// screen's usable area, or goes back to where it was (not full screen).
    Maximize { id: u32, on: bool },
    /// An open app window's own icon was set or changed (xdg-toplevel-icon, `_NET_WM_ICON`): the
    /// host fetches it again.
    Icon { id: u32 },
}

#[derive(Debug, Default, Clone)]
pub struct Events {
    /// A transaction was latched: the backend may be ready for the next scene.
    pub latched: bool,
    /// A vsync happened; frame-callback time in milliseconds.
    pub vsync_ms: Option<u32>,
    /// Scenes that reached the display (the n-th `present` call, counted from 1) and when
    /// (CLOCK_MONOTONIC; None: unknown), in order. Only from backends that
    /// [`Backend::reports_presentation`].
    pub presented: Vec<(u64, Option<std::time::Duration>)>,
}
