//! Compositor state: the Smithay protocol states, the window stack, and scene building.

use std::{sync::Mutex, time::Duration};

use smithay::{
    desktop::{layer_map_for_output, WindowSurfaceType},
    reexports::wayland_protocols::wp::presentation_time::server::wp_presentation_feedback,
    wayland::{presentation::{PresentationFeedbackCachedState, Refresh}, shell::wlr_layer::Layer as WlrLayer},
};

use smithay::{
    input::{Seat, SeatHandler, SeatState},
    output::{Mode, Output, PhysicalProperties, Subpixel},
    reexports::wayland_server::{
        backend::{ClientData, ClientId, DisconnectReason},
        protocol::{wl_buffer::WlBuffer, wl_output::Transform, wl_seat, wl_surface::WlSurface},
        Client, DisplayHandle, Resource,
    },
    utils::{Logical, Point, Rectangle, Serial, Size, SERIAL_COUNTER},
    wayland::{
        buffer::BufferHandler,
        compositor::{
            get_parent, is_sync_subsurface, with_states, with_surface_tree_downward, with_surface_tree_upward, BufferAssignment,
            CompositorClientState, CompositorHandler, CompositorState, SubsurfaceCachedState, SurfaceAttributes,
            TraversalAction,
        },
        output::{OutputHandler, OutputManagerState},
        selection::{
            data_device::{set_data_device_focus, DataDeviceHandler, DataDeviceState, WaylandDndGrabHandler},
        },
        shell::xdg::{
            PopupSurface, PositionerState, SurfaceCachedState, ToplevelSurface, XdgShellHandler, XdgShellState,
        },
        shm::{with_buffer_contents, ShmHandler, ShmState},
        viewporter::{ViewportCachedState, ViewporterState},
    },
};

use crate::{
    backend::Backend,
    scene::{BufferKind, Layer, Scene},
};

/// Per-client data every client inserted into the display must carry.
#[derive(Default)]
pub struct ClientState {
    pub compositor_state: CompositorClientState,
}
impl ClientData for ClientState {
    fn initialized(&self, _client_id: ClientId) {}
    fn disconnected(&self, _client_id: ClientId, _reason: DisconnectReason) {}
}

/// The buffer a surface currently shows, kept in the surface's data map. Smithay hands the
/// attached buffer over once per applied commit; this keeps it until the next attach.
#[derive(Default)]
struct SurfaceBuffer(Mutex<Option<(WlBuffer, BufferKind, Size<i32, Logical>, bool)>>);

pub use crate::window::{Kind, Window};

struct Popup {
    surface: PopupSurface,
    /// The client asked for a grab (a menu): tooltips and hints do not, and Back does not close them.
    grabbed: bool,
}

pub struct Kestrel {
    pub dh: DisplayHandle,
    pub compositor_state: CompositorState,
    pub xdg_shell_state: XdgShellState,
    pub shm_state: ShmState,
    pub output_manager_state: OutputManagerState,
    pub viewporter_state: ViewporterState,
    pub data_device_state: DataDeviceState,
    pub dmabuf_state: smithay::wayland::dmabuf::DmabufState,
    pub seat_state: SeatState<Kestrel>,
    pub seat: Seat<Kestrel>,
    pub output: Output,
    pub protocols: crate::protocols::Protocols,
    pub clipboard: crate::clipboard::ClipboardBridge,
    pub(crate) foreign: crate::foreign_toplevel::ForeignToplevelState,
    pub workspaces: crate::workspaces::Workspaces,
    _screencopy: (),
    pub xwayland: Option<crate::xwayland::XwaylandState>,
    pub xwayland_shell: smithay::wayland::xwayland_shell::XWaylandShellState,
    pub(crate) x11_grabs: crate::xwayland::X11Grabs,
    /// Bottom to top.
    pub windows: Vec<Window>,
    popups: Vec<Popup>,
    /// A top or overlay layer surface with exclusive keyboard interactivity that is mapped (the
    /// Touch shell's switcher): it holds the keyboard until it unmaps.
    excl_layer: Option<WlSurface>,
    /// What the keyboard goes back to when `excl_layer` lets go: the surface focus was asked for
    /// since it took the keyboard, or the one that had it before.
    excl_prev: Option<WlSurface>,
    /// [`Kestrel::overlay_under_for_keyboard`] when the keyboard was last given out by it.
    overlay_under: bool,
    pub(crate) backend: Box<dyn Backend>,
    pub(crate) dirty: bool,
    /// Shown surfaces whose frame callbacks wait for the next vsync (paced backends).
    frame_pending: Vec<WlSurface>,
    /// Scenes handed to the backend so far (its `present` calls).
    scene_seq: u64,
    /// Presentation feedback waiting for the display to show its scene (backends that report
    /// presentation): (scene, callbacks), oldest first.
    feedback_pending: std::collections::VecDeque<(u64, Vec<smithay::wayland::presentation::PresentationFeedbackCallback>)>,
    /// Surfaces of the last presented scene and where they were, back to front (hit testing).
    hit: Vec<(WlSurface, Rectangle<i32, Logical>)>,
    /// The last presented scene (screen capture composes from it).
    pub(crate) last_scene: Scene,
    /// Per-app windows (DeX): each toplevel in its own Android window. Off: one desktop.
    pub per_app: bool,
    /// A per-app window got Android's focus before its surface existed (X11 windows).
    pub(crate) focus_pending: Option<u32>,
    /// A nested desktop compositor (KWin, Mutter) is the client: its windows fill the output.
    pub nested: bool,
    /// What the nested cursor's size log last said (it logs on change only).
    cursor_logged: Option<(i32, i32, i32, bool, i32, i32)>,
    /// Which one: `plasma` or `gnome` (empty: not told), and what its helper says (nested.rs).
    pub(crate) nested_name: String,
    pub(crate) nested_data: std::cell::RefCell<crate::nested::Nested>,
    /// The desktop's own shortcuts, bound by its helper in the session (user_shortcuts.rs).
    pub(crate) user_shortcuts: crate::user_shortcuts::UserShortcuts,
    /// The app last reported to the host as having the focus while nested (id, title, kind).
    pub(crate) nested_reported: Option<(String, String, u8)>,
    /// The touch shell's session: apps open maximized, one in front at a time.
    pub touch: bool,
    /// Android's dark mode (the server-side title bars follow it).
    pub dark: bool,
    /// Server-side title bars (deco.rs): their bitmaps and the press on one.
    pub(crate) deco: std::cell::RefCell<crate::deco::DecoState>,
    /// Pan of the front app wider than the screen in the Touch shell.
    pub(crate) pan: crate::pan::Pan,
    /// When each per-app window last asked Android to bring it to the front.
    pub(crate) last_activate: std::collections::HashMap<u32, std::time::Instant>,
    /// The S Pen's last state and its tablet objects.
    pub(crate) pen: crate::tablet::PenState,
    /// A text field has the Android keyboard: a focus change takes it away.
    pub(crate) ime_on: bool,
    /// A field enabled in the commit being applied, shown when it is done (ime.rs).
    pub(crate) ime_pending: Option<crate::ime::Field>,
    /// The field shown untapped because it came with neither text nor cursor (ime.rs).
    pub(crate) ime_bare: Option<crate::ime::Field>,
    /// A field shown untapped whose app takes touch, with what is known of its text and caret (see `Kestrel::ime_tap`).
    pub(crate) ime_untapped: Option<crate::ime::Untapped>,
    /// When such a field that was tapped counts as tapped, unless the app answers before.
    pub(crate) ime_tap_due: Option<(std::time::Instant, crate::ime::Field)>,
    /// The app of the last press or release (touch, click, pen tip) and when (ime.rs `note_press`).
    pub(crate) last_press: Option<(smithay::reexports::wayland_server::backend::ClientId, std::time::Instant, smithay::utils::Point<f64, smithay::utils::Logical>)>,
    /// Keycodes lent to X11 clients for typing characters the layout lacks (see `type_text`), and which typing call
    /// may take them back.
    pub(crate) typing_x: Option<crate::ime::TypingX>,
    pub(crate) typing_gen: u64,
    /// The host window asked to capture the mouse for a pointer lock.
    pub(crate) capture_root: Option<u32>,
    /// The host took the pointer back (focus or capture lost): no constraint activates until the next click.
    pub(crate) constraint_released: bool,
    /// Per-app windows whose Android window closed while the client kept the toplevel (a
    /// refused close: "Save changes?" → Cancel): opened again when due.
    pub(crate) pending_reopen: Vec<(u32, std::time::Instant)>,
    /// Host windows asked for with `Open` and not closed since (per-app mode).
    pub(crate) opened: std::collections::HashSet<u32>,
    /// The icon of the drag in progress (drawn under the pointer on the desktop).
    pub(crate) dnd_icon: Option<WlSurface>,
    /// A drag and drop carried by touch is under way (its grab ends on a `cancel`, drops on an `up`).
    pub(crate) touch_dnd: bool,
    /// The surface cursor image last given to the host (per-app windows: Android draws it).
    pub(crate) host_cursor_image: Option<crate::backend::CursorImage>,
    /// Per-app windows the host has a surface for, and their sizes in logical units.
    /// Per-app windows' sizes as the host reported them, in output pixels.
    pub app_windows: std::collections::HashMap<u32, (i32, i32)>,
    /// The Kestrel window that has Android's focus (0: the desktop window).
    pub(crate) focused_root: u32,
    /// The root the input being handled came from (0 = desktop).
    pub(crate) input_root: u32,
    /// Hit list roots, parallel to `hit`.
    hit_roots: Vec<u32>,
    /// Per-app windows drawn scaled down to fit their Android window (desktop_mode.rs): the
    /// factor and the picture's offset in the window (logical), for the input that comes back.
    pub(crate) app_fit: std::collections::HashMap<u32, (f64, Point<f64, Logical>)>,
    /// Menus drawn smaller than their size (taller than their Android window), by this factor:
    /// input on them is scaled back (`surface_under`).
    pub(crate) hit_scale: Vec<(smithay::reexports::wayland_server::backend::ObjectId, f64)>,
    /// Titles last sent to the host per window.
    sent_titles: std::collections::HashMap<u32, String>,
    pub pointer_loc: Point<f64, Logical>,
    /// What the focused client wants as cursor.
    cursor: smithay::input::pointer::CursorImageStatus,
    /// The cursor is drawn only while a mouse is in use (not after touch input).
    pub(crate) cursor_visible: bool,
    /// The pointer was moved by a relative delta (the gamepad's look area), not by a mouse: in per-app windows, where
    /// Android draws the mouse's pointer, the compositor draws this one into the window.
    pub(crate) synthetic_pointer: bool,
    pub(crate) grab: Option<crate::shell::Grab>,
    /// The resize edge the mouse hovers (a Kestrel-drawn frame), whose cursor the host shows.
    pub(crate) edge_hover: Option<smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::ResizeEdge>,
    pub(crate) resize_anchor: Option<(WlSurface, smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::ResizeEdge, Rectangle<i32, Logical>)>,
    pub(crate) buttons_down: u32,
    /// Touch points currently down and where they are.
    pub(crate) touch_points: Vec<(i32, Point<f64, Logical>)>,
    /// The touch point that went down last (the one a move/resize request belongs to).
    pub(crate) active_touch: Option<i32>,
    /// The finger that goes as the mouse over GNOME's development kit window (input.rs touch_as_pointer).
    pub(crate) pointer_touch: Option<i32>,
    /// Two fingers scrolling over it.
    /// How far the devkit window's pointer priming got (input.rs devkit_prime), and when.
    pub(crate) devkit_primed: (u8, std::time::Instant),
    pub(crate) devkit_scroll: Option<crate::input::DevkitScroll>,
    /// The last press came from touch (not a mouse button): a move/resize follows that finger.
    pub(crate) last_press_touch: bool,
    pub(crate) start: std::time::Instant,
    /// Layer surfaces that hear wl_output.done again once they ack the configure an output change
    /// sent them: a serial taken just before it (see `after_output_change`).
    pub(crate) layers_redone: Vec<(WlSurface, smithay::utils::Serial)>,
    /// New windows asked at their first map for a smaller size, with the size they first had:
    /// placed again once they draw another.
    pub(crate) place_pending: Vec<(WlSurface, Size<i32, Logical>)>,
    /// Windows moved inside a smaller output, with where they were (`keep_windows_on_screen`),
    /// and the output size they were last checked against.
    pub(crate) screen_places: Vec<ScreenPlace>,
    pub(crate) places_output: Size<i32, Logical>,
    /// The touch gesture recogniser (gesture.rs) and what feeds it.
    pub(crate) gestures: crate::gesture::Recognizer,
    /// Per-app touch choices: app id → `Kestrel` or `Plain` (`nativeSetTouchChoices`).
    pub(crate) touch_choices: std::collections::HashMap<String, crate::gesture::Handling>,
    /// The event loop's handle, for the gesture timer; None where the clock is synthetic (tests).
    pub(crate) loop_handle: Option<smithay::reexports::calloop::LoopHandle<'static, Kestrel>>,
    /// A timer for [`Kestrel::watch_idle_rates`] is running.
    rate_timer: bool,
    /// A pointer constraint went away: [`Kestrel::update_constraint`] runs after this dispatch.
    pub(crate) constraint_recheck: bool,
    /// CLOCK_MONOTONIC in ms, the clock of the events' times.
    pub(crate) clock: Box<dyn Fn() -> u32 + Send>,
    pub(crate) gesture_timer: Option<smithay::reexports::calloop::RegistrationToken>,
    /// The host window the running gesture started in (one gesture at a time across windows).
    pub(crate) gesture_root: Option<u32>,
    /// Ctrl is held by a pinch.
    pub(crate) ctrl_down: bool,
    /// A pinch changed the keyboard focus at this time (ms): its Ctrl waits for the focus to take.
    pub(crate) zoom_wait: Option<u32>,
    /// The left button is held by a long-press drag.
    pub(crate) drag_pressed: bool,
    /// Touch events went to the app since the last `wl_touch.frame`.
    pub(crate) touch_dirty: bool,
    /// Fingers the app has a touch for (after `down`, before `up`), with their last position.
    pub(crate) app_touch: Vec<(i32, Point<f64, Logical>)>,
    /// Where each of those landed, to tell a finger that moved from one that did not when the touch is cancelled.
    pub(crate) app_touch_start: Vec<(i32, Point<f64, Logical>)>,
    /// A touch cancel was sent for the batch of gesture actions being applied.
    pub(crate) touch_cancelled: bool,
    /// A pointer lock took the gesture's fingers: they pass as raw touch until they lift.
    pub(crate) gesture_raw: bool,
    /// The gesture under way began with the pointer lock engaged.
    pub(crate) gesture_locked: bool,
    /// The touch slop the app sent, in output pixels (re-applied when the scale changes).
    pub(crate) slop_px: Option<f64>,
    /// RMLVO layout name of the user's keymap (`us` at start; the debug layout command sets it).
    pub(crate) layout_name: String,
    /// The temporary keymap of `type_with_keymap` is active: no labels go to the app for it.
    pub(crate) typing_keymap: bool,
    /// Caps Lock and Num Lock as last reported to the app.
    pub(crate) last_locks: Option<(bool, bool)>,
    /// The window switcher (Alt+Tab) and the windows' recently-used order (switcher.rs).
    pub(crate) switcher: crate::switcher::Switcher,
}

/// CLOCK_MONOTONIC in ms truncated to u32: the clock of Android's `eventTime`.
pub(crate) fn monotonic_ms() -> u32 {
    let mut ts = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    // SAFETY: `ts` is a valid timespec
    unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut ts) };
    (ts.tv_sec as u64).wrapping_mul(1000).wrapping_add(ts.tv_nsec as u64 / 1_000_000) as u32
}

impl Kestrel {
    pub fn new(dh: &DisplayHandle, backend: Box<dyn Backend>) -> Kestrel {
        let compositor_state = CompositorState::new::<Kestrel>(dh);
        let xdg_shell_state = XdgShellState::new::<Kestrel>(dh);
        let shm_state = ShmState::new::<Kestrel>(dh, vec![]);
        let output_manager_state = OutputManagerState::new_with_xdg_output::<Kestrel>(dh);
        let viewporter_state = ViewporterState::new::<Kestrel>(dh);
        let data_device_state = DataDeviceState::new::<Kestrel>(dh);
        let mut dmabuf_state = smithay::wayland::dmabuf::DmabufState::new();
        if let Some(dev) = backend.dmabuf_device() {
            use smithay::backend::allocator::{Format, Fourcc, Modifier};
            // LINEAR only: the allocator's AHardwareBuffers are linear; v4 feedback names the GPU
            // NV12: decoded video from the VA-API driver, shown by the display hardware
            let formats = [Fourcc::Argb8888, Fourcc::Xrgb8888, Fourcc::Abgr8888, Fourcc::Xbgr8888, Fourcc::Nv12].map(|code| Format { code, modifier: Modifier::Linear });
            match smithay::wayland::dmabuf::DmabufFeedbackBuilder::new(dev, formats).build() {
                Ok(fb) => {
                    dmabuf_state.create_global_with_default_feedback::<Kestrel>(dh, &fb);
                }
                Err(e) => log::error!("linux-dmabuf feedback: {e}"),
            }
        }
        let mut seat_state = SeatState::new();
        let mut seat = seat_state.new_wl_seat(dh, "seat0");
        // Keymap from the default rules (data from $XKB_CONFIG_ROOT: on Android the guest's
        // /usr/share/X11/xkb). The layout is set later from Android settings.
        if let Err(e) = seat.add_keyboard(Default::default(), 400, 30) {
            log::error!("no keyboard: xkb keymap failed ({e:?}); is XKB_CONFIG_ROOT set?");
        }
        seat.add_pointer();
        seat.add_touch();

        let ((w, h), refresh) = backend.mode();
        let output = Output::new(
            "KESTREL-1".into(),
            PhysicalProperties { size: (0, 0).into(), subpixel: Subpixel::Unknown, make: "Kestrel".into(), model: "Android display".into(), serial_number: String::new() },
        );
        let mode = Mode { size: (w, h).into(), refresh };
        output.change_current_state(Some(mode), Some(smithay::utils::Transform::Normal), None, Some((0, 0).into()));
        output.set_preferred(mode);
        output.create_global::<Kestrel>(dh);

        let mut k = Kestrel {
            dh: dh.clone(),
            compositor_state,
            xdg_shell_state,
            shm_state,
            output_manager_state,
            viewporter_state,
            data_device_state,
            dmabuf_state,
            seat_state,
            seat,
            output,
            protocols: crate::protocols::Protocols::new(dh),
            clipboard: Default::default(),
            foreign: crate::foreign_toplevel::ForeignToplevelState::new(dh),
            workspaces: crate::workspaces::Workspaces::new(dh),
            _screencopy: crate::screencopy::init(dh),
            xwayland: None,
            xwayland_shell: smithay::wayland::xwayland_shell::XWaylandShellState::new::<Kestrel>(dh),
            x11_grabs: crate::xwayland::X11Grabs::new(dh),
            windows: Vec::new(),
            popups: Vec::new(),
            excl_layer: None,
            overlay_under: false,
            excl_prev: None,
            backend,
            dirty: false,
            frame_pending: Vec::new(),
            scene_seq: 0,
            feedback_pending: std::collections::VecDeque::new(),
            hit: Vec::new(),
            last_scene: Scene::default(),
            per_app: false,
            focus_pending: None,
            nested: false,
            cursor_logged: None,
            nested_name: String::new(),
            nested_data: Default::default(),
            user_shortcuts: Default::default(),
            nested_reported: None,
            touch: false,
            dark: false,
            deco: Default::default(),
            pan: Default::default(),
            last_activate: Default::default(),
            pen: Default::default(),
            ime_on: false,
            ime_pending: None,
            ime_bare: None,
            ime_untapped: None,
            ime_tap_due: None,
            last_press: None,
            typing_x: None,
            typing_gen: 0,
            capture_root: None,
            constraint_released: false,
            pending_reopen: Vec::new(),
            opened: std::collections::HashSet::new(),
            dnd_icon: None,
            touch_dnd: false,
            host_cursor_image: None,
            app_windows: Default::default(),
            focused_root: 0,
            input_root: 0,
            hit_roots: Vec::new(),
            app_fit: Default::default(),
            hit_scale: Vec::new(),
            sent_titles: Default::default(),
            pointer_loc: (0.0, 0.0).into(),
            cursor: smithay::input::pointer::CursorImageStatus::default_named(),
            cursor_visible: false,
            synthetic_pointer: false,
            grab: None,
            resize_anchor: None,
            edge_hover: None,
            buttons_down: 0,
            touch_points: Vec::new(),
            active_touch: None,
            pointer_touch: None,
            devkit_scroll: None,
            devkit_primed: (0, std::time::Instant::now()),
            last_press_touch: false,
            start: std::time::Instant::now(),
            layers_redone: Vec::new(),
            place_pending: Vec::new(),
            screen_places: Vec::new(),
            places_output: Size::from((0, 0)),
            gestures: crate::gesture::Recognizer::new(),
            touch_choices: Default::default(),
            loop_handle: None,
            rate_timer: false,
            constraint_recheck: false,
            clock: Box::new(monotonic_ms),
            gesture_timer: None,
            gesture_root: None,
            ctrl_down: false,
            zoom_wait: None,
            drag_pressed: false,
            touch_dirty: false,
            app_touch: Vec::new(),
            app_touch_start: Vec::new(),
            touch_cancelled: false,
            gesture_raw: false,
            gesture_locked: false,
            slop_px: None,
            layout_name: "us".to_string(),
            typing_keymap: false,
            last_locks: None,
            switcher: Default::default(),
        };
        k.init_ime();
        k.report_keymap();
        k
    }

    pub fn output_size(&self) -> Size<i32, Logical> {
        let mode = self.output.current_mode().unwrap();
        mode.size.to_f64().to_logical(self.output.current_scale().fractional_scale()).to_i32_round()
    }

    pub fn window_index(&self, surface: &WlSurface) -> Option<usize> {
        self.windows.iter().position(|w| w.is(surface))
    }

    /// Asks a window to take a new size (the client answers with a matching buffer).
    pub fn configure_window(&mut self, surface: &WlSurface, size: Size<i32, Logical>) {
        if let Some(i) = self.window_index(surface) {
            let w = &self.windows[i];
            w.request_size(Some(size));
            if let Some(t) = w.toplevel() {
                t.send_configure();
            } else {
                w.send_configure();
            }
        }
    }

    pub fn focus(&mut self, surface: Option<&WlSurface>) {
        // a switch under way keeps the keyboard from every window until it ends: a window that
        // maps (or hands the focus on as it closes) only becomes what a cancel goes back to
        if let Some(sw) = self.switcher.active.as_mut() {
            sw.pending_focus = surface.cloned();
            return;
        }
        // an exclusive layer surface keeps the keyboard: a window that maps (or is raised) under
        // it only becomes what the keyboard returns to
        if let Some(l) = self.excl_layer.clone().filter(|l| l.is_alive()) {
            if surface != Some(&l) {
                self.excl_prev = surface.cloned();
                return;
            }
        }
        self.focus_now(surface);
    }

    pub(crate) fn focus_now(&mut self, surface: Option<&WlSurface>) {
        self.switcher_note_focus(surface);
        if let Some(kb) = self.seat.get_keyboard() {
            let changed = kb.current_focus().as_ref() != surface;
            // the field that had the Android keyboard loses it with the focus (Smithay's
            // text-input leave does not report a deactivation)
            if changed {
                self.ime_forget();
            }
            if changed && self.ime_on {
                self.ime_on = false;
                self.with_backend(|b| b.ime_event(crate::ime::ImeEvent::Hide));
            }
            kb.set_focus(self, surface.cloned(), SERIAL_COUNTER.next_serial());
        }
        self.x11_focus(surface);
        self.update_activated(surface);
        // the app that got the keyboard, for the quick menu's per-app touch choice (layer surfaces: nothing)
        if self.nested && !self.per_app {
            // the nested desktop's own window is not an app: its helper (or the desktop as a whole) is
            self.nested_report_focus();
        } else if let Some(i) = surface.and_then(|s| self.window_index(s)) {
            let (title, app) = self.windows[i].title_and_app_id();
            let kind = u8::from(matches!(self.windows[i].kind, crate::window::Kind::X11(_)));
            self.with_backend(|b| b.focus_app(&app, &title, kind));
        }
        // a pointer lock belongs to the window with the keyboard
        self.update_constraint();
    }

    /// The exclusive layer surface holding the keyboard, if it is still alive.
    pub(crate) fn excl_layer_alive(&self) -> Option<&WlSurface> {
        self.excl_layer.as_ref().filter(|l| l.is_alive())
    }

    /// A move or resize may start only while a button or finger that could have asked for it is down.
    pub(crate) fn input_held(&self) -> bool {
        self.buttons_down > 0 || !self.touch_points.is_empty()
    }

    pub fn raise(&mut self, surface: &WlSurface) {
        if let Some(i) = self.window_index(surface) {
            let w = self.windows.remove(i);
            self.windows.push(w);
            // an X11 desktop window stays at the bottom
            self.keep_desktop_bottom();
            self.dirty = true;
        }
    }

    /// The backend paces frames to a real display (read only: no redraw).
    pub fn paced(&self) -> bool {
        self.backend.paces_frames()
    }

    /// Mapped windows (minimized or not): the window bookkeeping runs again when this changes.
    pub fn window_count(&self) -> usize {
        self.windows.iter().filter(|w| w.mapped).count() + (self.windows.len() << 16)
    }

    pub fn with_backend<T>(&mut self, f: impl FnOnce(&mut dyn Backend) -> T) -> T {
        let r = f(self.backend.as_mut());
        self.update_output_mode();
        self.dirty = true;
        r
    }

    /// A scene is waiting for the backend (it re-checks readiness on a timer, in case a latch
    /// notification is lost), a closed app window is about to be opened again, or a tapped field is about to count.
    pub fn waiting(&self) -> bool {
        (self.dirty && self.backend.presenting() && !self.backend.ready()) || !self.pending_reopen.is_empty() || self.ime_tap_due.is_some()
    }

    /// A surface that stops drawing sends nothing more: a timer withdraws its frame rate request.
    fn watch_idle_rates(&mut self) {
        use smithay::reexports::calloop::timer::{TimeoutAction, Timer};
        if self.rate_timer {
            return;
        }
        let (Some(after), Some(handle)) = (self.backend.rate_check_after(), self.loop_handle.clone()) else { return };
        self.rate_timer = handle
            .insert_source(Timer::from_duration(after), |_, _, k: &mut Kestrel| match k.backend.drop_idle_rates() {
                Some(next) => TimeoutAction::ToDuration(next),
                None => {
                    k.rate_timer = false;
                    TimeoutAction::Drop
                }
            })
            .is_ok();
    }

    /// Lets the backend handle its own events: buffer releases, latched transactions, vsync.
    pub fn dispatch_backend(&mut self) {
        let ev = self.backend.dispatch();
        // scenes the display showed at the same moment (latched together): only the newest was
        // seen, the older ones are discarded by scene_presented
        for (i, (seq, at)) in ev.presented.iter().enumerate() {
            let merged = at.is_some() && ev.presented.get(i + 1).map(|(_, next)| next == at).unwrap_or(false);
            if !merged {
                self.scene_presented(*seq, *at);
            }
        }
        if ev.latched && self.backend.ready() {
            // the scene that showed these surfaces' last frames is latched (at a vsync): clients
            // may draw the next one now, giving them a whole refresh period
            if !self.frame_pending.is_empty() {
                let pending = std::mem::take(&mut self.frame_pending);
                self.frame_done(&pending, self.start.elapsed().as_millis() as u32);
            }
            self.render_if_dirty();
        }
        if !self.backend.presenting() {
            // nothing on screen (the Activity is gone): no vsync wakeups, no frame callbacks
            self.backend.want_vsync(false);
        }
        if let Some(time) = ev.vsync_ms {
            if self.backend.ready() {
                let pending = std::mem::take(&mut self.frame_pending);
                self.frame_done(&pending, time);
            }
            if self.frame_pending.is_empty() {
                self.backend.want_vsync(false);
            }
        }
    }

    pub(crate) fn sent_titles_insert(&mut self, id: u32, t: String) {
        self.sent_titles.insert(id, t);
    }
    pub(crate) fn sent_titles_remove(&mut self, id: u32) {
        self.sent_titles.remove(&id);
    }
    pub(crate) fn sent_titles_get(&self, id: u32) -> Option<&String> {
        self.sent_titles.get(&id)
    }

    pub fn last_scene(&self) -> Scene {
        self.last_scene.clone()
    }

    /// Output size in pixels and refresh (mHz).
    pub fn backend_mode(&self) -> ((i32, i32), i32) {
        self.backend.mode()
    }

    pub fn scale(&self) -> f64 {
        self.output.current_scale().fractional_scale()
    }

    /// Hands the event loop to the compositor for the gesture timer, on backends whose event
    /// times are the real clock.
    pub fn set_loop_handle(&mut self, handle: smithay::reexports::calloop::LoopHandle<'static, Kestrel>) {
        if self.backend.real_clock() {
            self.loop_handle = Some(handle);
        }
    }

    /// The distance a finger must move to count as moved, in output pixels (8 dp).
    pub fn set_touch_slop(&mut self, px: f64) {
        self.slop_px = Some(px);
        self.gestures.set_slop(px / self.scale());
    }

    /// Mouse buttons the compositor counts as held (host tests).
    pub fn buttons_down(&self) -> u32 {
        self.buttons_down
    }

    /// Per-app touch choices: lines `<app id>\t<kestrel|plain>`; replaces the map.
    pub fn set_touch_choices(&mut self, text: &str) {
        use crate::gesture::Handling;
        self.touch_choices = text
            .lines()
            .filter_map(|l| {
                let (app, choice) = l.split_once('\t')?;
                let h = match choice.trim() {
                    "kestrel" => Handling::Kestrel,
                    "plain" => Handling::Plain,
                    _ => return None,
                };
                Some((app.to_string(), h))
            })
            .collect();
    }

    /// Sets the output scale (1.0–3.0). Clients hear it through wl_output (rounded up)
    /// and fractional-scale; panels are re-arranged and maximized/fullscreen windows resized.
    pub fn set_scale(&mut self, scale: f64) {
        let scale = (scale.clamp(1.0, 3.0) * 4.0).round() / 4.0;
        if (self.scale() - scale).abs() < 1e-6 {
            return;
        }
        self.note_output_size();
        self.output.change_current_state(None, None, Some(smithay::output::Scale::Fractional(scale)), None);
        self.after_output_change();
    }

    /// The display the desktop window shows on has this refresh rate (mHz): wl_output's mode and
    /// presentation feedback follow it (a window moved to an external display).
    pub fn set_refresh(&mut self, mhz: i32) {
        self.backend.set_refresh(mhz);
        self.update_output_mode();
    }

    /// Everything that depends on the output's logical size or scale.
    fn after_output_change(&mut self) {
        let scale = self.scale();
        if let Some(px) = self.slop_px {
            self.gestures.set_slop(px / scale);
        }
        for root in self.windows.iter().filter_map(|w| w.wl_surface()) {
            smithay::wayland::compositor::with_surface_tree_downward(
                &root,
                (),
                |_, _, _| TraversalAction::DoChildren(()),
                |_, states, _| {
                    smithay::wayland::fractional_scale::with_fractional_scale(states, |fs| fs.set_preferred_scale(scale));
                },
                |_, _, _| true,
            );
        }
        // A panel that lays itself out on the configure of its new size may still use the output's
        // old geometry: XFCE's panel kept its margins for the old width (centred dock as wide as
        // the old screen allowed) until the pointer passed over it. Once it has acked the configure
        // this change sent it, its client hears wl_output.done again (twice, so a client that
        // applies the geometry on every second done applies it once), and lays itself out with the
        // new one. Smithay's arrange sends a configure exactly to the layers whose size changed,
        // with a serial newer than `mark`; layers it sent none to are not waited for.
        {
            let mut map = layer_map_for_output(&self.output);
            // the size arrange last asked each layer for (it sends a configure when that changes)
            let sizes = |m: &smithay::desktop::LayerMap| -> Vec<(WlSurface, Option<Size<i32, Logical>>)> {
                m.layers().map(|l| (l.wl_surface().clone(), l.layer_surface().with_pending_state(|p| p.size))).collect()
            };
            let before = sizes(&map);
            let mark = smithay::utils::SERIAL_COUNTER.next_serial();
            map.arrange();
            for (s, size) in sizes(&map) {
                let changed = before.iter().find(|(b, _)| *b == s).map_or(true, |(_, b)| *b != size);
                let configured = with_states(&s, |st| {
                    st.data_map.get::<smithay::wayland::shell::wlr_layer::LayerSurfaceData>().is_some_and(|d| d.lock().unwrap().initial_configure_sent)
                });
                if changed && configured {
                    self.layers_redone.retain(|(l, _)| *l != s);
                    self.layers_redone.push((s, mark));
                }
            }
            self.layers_redone.retain(|(l, _)| l.is_alive());
        }
        self.fit_desktop_windows();
        self.keep_windows_on_screen();
        self.reconfigure_app_windows();
        self.relayout_maximized();
        self.dirty = true;
    }

    /// The output's logical size before its first change, for `keep_windows_on_screen`.
    fn note_output_size(&mut self) {
        if self.places_output.w <= 0 && self.output.current_mode().is_some() {
            self.places_output = self.output_size();
        }
    }

    /// A layer surface committed: if it answered the configure of an output change, its client's
    /// outputs send done again (see `after_output_change`).
    fn layer_redone(&mut self, surface: &WlSurface) {
        let Some(i) = self.layers_redone.iter().position(|(s, _)| s == surface) else { return };
        let mark = self.layers_redone[i].1;
        if !last_acked_serial(surface).is_some_and(|a| a > mark) {
            return;
        }
        self.layers_redone.swap_remove(i);
        let Some(client) = surface.client() else { return };
        for o in self.output.client_outputs(&client) {
            if o.version() >= 2 {
                o.done();
                o.done();
            }
        }
    }

    /// Maximized and fullscreen windows take the area again (the output or the panels changed).
    pub(crate) fn relayout_maximized(&mut self) {
        use smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::State as TState;
        let targets: Vec<(WlSurface, bool, bool)> = self
            .windows
            .iter()
            .filter_map(|w| Some((w.wl_surface()?, w.has_state(TState::Maximized), w.has_state(TState::Fullscreen))))
            .collect();
        for (s, maxd, full) in targets {
            if full {
                self.set_fullscreen(&s, true);
            } else if maxd {
                self.set_maximized(&s, true);
            }
        }
    }

    /// Follows the backend's mode (the Activity's window can change size). The output lists only
    /// the mode in force: the one before is deleted, so a client that binds later hears one mode,
    /// not every size the window ever had.
    fn update_output_mode(&mut self) {
        let ((w, h), refresh) = self.backend.mode();
        let mode = Mode { size: (w, h).into(), refresh };
        let old = self.output.current_mode();
        if old != Some(mode) {
            self.note_output_size();
            // preferred before the change, so bound clients hear the new mode flagged current and
            // preferred (the flags are sent with the change)
            self.output.add_mode(mode);
            self.output.set_preferred(mode);
            self.output.change_current_state(Some(mode), None, None, None);
            if let Some(old) = old {
                self.output.delete_mode(old);
            }
            self.after_output_change();
        }
    }

    /// Builds and presents the scene if anything changed since the last call.
    /// The window the switcher shows on top while it picks one (a mapped window), if any.
    fn raised_id(&self) -> Option<u32> {
        self.switcher_show().filter(|id| self.windows.iter().any(|w| w.id == *id && w.mapped))
    }

    /// The windows the one desktop shows, back to front: the active workspace's; while the
    /// switcher raises a window, that window's workspace with it last (even minimised).
    fn desktop_stack(&self, raised_id: Option<u32>) -> Vec<&Window> {
        let raised = raised_id.and_then(|id| self.windows.iter().find(|w| w.id == id));
        let ws = raised.map(|w| w.workspace).unwrap_or(self.workspaces.active);
        // an X11 desktop window is under every workspace's windows
        let mut visible: Vec<&Window> = self
            .windows
            .iter()
            .filter(|w| w.mapped && !w.minimized && (w.workspace == ws || crate::xwayland::is_desktop_bg(w)) && Some(w.id) != raised.map(|r| r.id))
            .collect();
        visible.extend(raised);
        visible
    }

    /// Whether the overlay layer goes under the window on top: on the one desktop (not per-app
    /// windows, where the Android window is the frame) when that window is fullscreen, but not in
    /// the Touch shell, whose bars, edge strips and switcher live on that layer and must stay
    /// reachable over a fullscreen app. Drawing and pointer input follow it, including the window
    /// the switcher shows on top while it picks one.
    pub fn overlay_under_fullscreen(&self) -> bool {
        self.overlay_covered(self.raised_id())
    }

    /// [`Kestrel::overlay_under_fullscreen`] for the keyboard: decided by the real window on top,
    /// not by the switcher's preview, so a switch moving its highlight never hands the keyboard
    /// to (and gets ended by) an exclusive overlay surface the preview happens to uncover.
    pub(crate) fn overlay_under_for_keyboard(&self) -> bool {
        self.overlay_covered(None)
    }

    fn overlay_covered(&self, raised_id: Option<u32>) -> bool {
        use smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::State as TState;
        !self.per_app && !self.touch && self.desktop_stack(raised_id).last().is_some_and(|w| w.has_state(TState::Fullscreen))
    }

    /// Whether `surface` is (part of) an overlay-layer surface: the layer surface itself, its
    /// subsurfaces or its popups.
    pub(crate) fn is_overlay_layer(&self, surface: &WlSurface) -> bool {
        let mut root = surface.clone();
        while let Some(p) = get_parent(&root) {
            root = p;
        }
        if let Some(p) = self.popups.iter().find(|p| p.surface.wl_surface() == &root) {
            match popup_root(&p.surface) {
                Some(r) => root = r,
                None => return false,
            }
        }
        let map = layer_map_for_output(&self.output);
        map.layer_for_surface(&root, smithay::desktop::WindowSurfaceType::TOPLEVEL).is_some_and(|l| l.layer() == WlrLayer::Overlay)
    }

    pub fn render_if_dirty(&mut self) {
        // a paced backend takes one scene at a time: the rest waits until it says it is ready
        if !self.dirty || !self.backend.ready() {
            return;
        }
        self.dirty = false;
        // the window on top went fullscreen or stopped being so: the overlay layer's keyboard follows
        if self.overlay_under_for_keyboard() != self.overlay_under {
            self.layer_focus_sync();
        }
        self.devkit_prime();
        let mut scene = Scene { layers: Vec::new(), decos: Vec::new(), output_size: self.output_size(), scale: self.scale(), keep_decos: self.switcher_active() };
        let mut shown = Vec::new();
        // a window the switcher shows on top (resolved once: the scene and the bars agree)
        let raised_id = self.raised_id();
        // where the switcher's outline goes: under the panels, unless a fullscreen window covers them
        let mut frame_at = None;
        // the Touch shell's front app wider than the screen is shifted left by the pan
        let (pan_id, pan_x) = self.pan_prepare();
        // back to front: background and bottom layer surfaces, windows, top and overlay layers;
        // each followed by its popups
        let layers: Vec<(WlrLayer, WlSurface, Point<i32, Logical>)> = {
            let map = layer_map_for_output(&self.output);
            [WlrLayer::Background, WlrLayer::Bottom, WlrLayer::Top, WlrLayer::Overlay]
                .into_iter()
                .flat_map(|l| map.layers_on(l).filter_map(|ls| map.layer_geometry(ls).map(|g| (l, ls.wl_surface().clone(), g.loc))).collect::<Vec<_>>())
                .collect()
        };
        let add = |root: &WlSurface, origin: Point<i32, Logical>, scene: &mut Scene, shown: &mut Vec<WlSurface>| {
            collect_tree(root, origin, &mut scene.layers, shown);
            for p in self.popups.iter().filter(|p| popup_root(&p.surface).as_ref() == Some(root)) {
                if let Some(o) = self.popup_origin(&p.surface) {
                    collect_tree(p.surface.wl_surface(), o, &mut scene.layers, shown);
                }
            }
        };
        let mut menu_scale = Vec::new();
        if self.per_app {
            // the desktop window keeps the wallpaper and panels (its menu launches apps); an X11
            // desktop (xfdesktop where it has no Wayland support) lies between the background
            // layers and the panels, as on the one-window desktop: it has no Android window
            for (_, s, loc) in layers.iter().filter(|l| matches!(l.0, WlrLayer::Background | WlrLayer::Bottom)) {
                add(s, *loc, &mut scene, &mut shown);
            }
            for w in self.windows.iter().filter(|w| w.mapped && crate::xwayland::is_desktop_bg(w)) {
                if let Some(root) = w.wl_surface() {
                    add(&root, w.loc - w.geometry_offset(), &mut scene, &mut shown);
                }
            }
            for (_, s, loc) in layers.iter().filter(|l| matches!(l.0, WlrLayer::Top | WlrLayer::Overlay)) {
                add(s, *loc, &mut scene, &mut shown);
            }
            // each toplevel in its own Android window, at that window's origin
            for w in self.windows.iter().filter(|w| w.mapped && !w.minimized && self.app_windows.contains_key(&w.id)) {
                if let Some(root) = w.wl_surface() {
                    let start = scene.layers.len();
                    add(&root, w.loc - w.geometry_offset(), &mut scene, &mut shown);
                    for l in &mut scene.layers[start..] {
                        l.root = w.id;
                    }
                    menu_scale.extend(self.keep_menus_in_app_window(w.id, &root, &mut scene.layers[start..]));
                }
            }
            // X11 menus and tooltips go with the focused X11 window, else the newest one (every X11
            // window is at the X root's origin here, so their coordinates are that window's)
            let shown_x11 = |w: &&Window| matches!(w.kind, Kind::X11(_)) && w.mapped && self.app_windows.contains_key(&w.id);
            let focused = self.seat.get_keyboard().and_then(|k| k.current_focus());
            let owner = self.windows.iter().filter(shown_x11).find(|w| focused.as_ref().map(|f| w.is(f)).unwrap_or(false)).or_else(|| self.windows.iter().rev().find(shown_x11));
            // the X11 desktop's own menus (its right-click menu) go with the desktop window, when
            // the input came from there or no X11 app window is open
            let desktop_x11 = self.windows.iter().any(|w| w.mapped && crate::xwayland::is_desktop_bg(w));
            if desktop_x11 && (self.input_root == 0 || owner.is_none()) {
                for (s, g) in self.x11_overlays() {
                    add(&s, g.loc, &mut scene, &mut shown);
                }
            } else if let Some(xid) = owner.map(|w| w.id) {
                for (s, g) in self.x11_overlays() {
                    let start = scene.layers.len();
                    add(&s, g.loc, &mut scene, &mut shown);
                    for l in &mut scene.layers[start..] {
                        l.root = xid;
                    }
                }
            }
        } else {
        for (_, s, loc) in layers.iter().filter(|l| matches!(l.0, WlrLayer::Background | WlrLayer::Bottom)) {
            add(s, *loc, &mut scene, &mut shown);
        }
        use smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::State as TState;
        // a window the switcher shows on top: drawn last, even minimised, with its workspace's
        // windows under it; only the picture changes (no window, focus or workspace state)
        let visible = self.desktop_stack(raised_id);
        // a fullscreen window on top covers the panels too, and (but in the Touch shell) the
        // overlay layer: an overlay surface that misses the change (XFCE's panel plugins) or
        // that comes later (a notification) does not show over a game
        let top_fullscreen = visible.last().map(|w| w.has_state(TState::Fullscreen)).unwrap_or(false);
        let overlay_under = self.overlay_under_fullscreen();
        let (below, over) = visible.split_at(if top_fullscreen { visible.len() - 1 } else { visible.len() });
        for w in below {
            if let Some(root) = w.wl_surface() {
                let pan = if Some(w.id) == pan_id { pan_x } else { 0 };
                add(&root, w.loc - w.geometry_offset() - smithay::utils::Point::<i32, Logical>::from((pan, 0)), &mut scene, &mut shown);
            }
        }
        if !top_fullscreen {
            frame_at = Some(scene.layers.len());
        }
        for (_, s, loc) in layers.iter().filter(|l| matches!(l.0, WlrLayer::Top) || (overlay_under && matches!(l.0, WlrLayer::Overlay))) {
            add(s, *loc, &mut scene, &mut shown);
        }
        for w in over {
            if let Some(root) = w.wl_surface() {
                let pan = if Some(w.id) == pan_id { pan_x } else { 0 };
                add(&root, w.loc - w.geometry_offset() - smithay::utils::Point::<i32, Logical>::from((pan, 0)), &mut scene, &mut shown);
            }
        }
        // X11 menus and tooltips (override-redirect) above every window
        for (s, g) in self.x11_overlays() {
            add(&s, g.loc, &mut scene, &mut shown);
        }
        if !overlay_under {
            for (_, s, loc) in layers.iter().filter(|l| matches!(l.0, WlrLayer::Overlay)) {
                add(s, *loc, &mut scene, &mut shown);
            }
        }
        }
        // a nested desktop's compositor window (KWin) covers the whole output, whatever buffer
        // scale it labels its picture with: KWin sizes the picture by its own output scale
        // (Kestrel's 1.75) but labels it with the host's whole-number scale (2), which would show
        // it at 1.75/2 of the window. Its input coordinates are the window's, so only this changes.
        if self.nested && !self.per_app {
            use smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::State as TState;
            let full = Rectangle::new((0, 0).into(), self.output_size());
            let nested = self.windows.iter().find(|w| matches!(w.kind, Kind::Wayland(_)) && w.has_state(TState::Fullscreen)).and_then(|w| w.wl_surface());
            if let Some(root) = nested {
                let id = root.id();
                for l in scene.layers.iter_mut().filter(|l| l.surface == id) {
                    l.dst = full;
                }
            }
        }
        // layers of host windows that have no surface now (a minimized Android window, the
        // desktop window in the background) are left out: their new buffers wait for the window
        // to come back, and their clients get no frame callbacks meanwhile (they idle)
        let keep: Vec<bool> = scene.layers.iter().map(|l| self.backend.has_root(l.root)).collect();
        if keep.contains(&false) {
            frame_at = frame_at.map(|f| f - keep[..f.min(keep.len())].iter().filter(|k| !**k).count());
            let mut it = keep.iter();
            scene.layers.retain(|_| *it.next().unwrap());
            let mut it = keep.iter();
            shown.retain(|_| *it.next().unwrap());
        }
        // server-side title bars of the one-window desktop (a switch's draw time includes them:
        // a raised window can bring bars of another workspace)
        let decos_start = std::time::Instant::now();
        if !self.per_app && !self.nested {
            scene.decos = self.build_decos(&scene, raised_id);
        }
        // the window switcher's pictures, above every window and panel (but under the pointer)
        let switcher = self.switcher_decos(&scene, frame_at, decos_start);
        scene.decos.extend(switcher);
        // the hit list ends here: the cursor never receives input
        self.switcher.shown_raise = raised_id.is_some();
        self.hit = shown.iter().cloned().zip(scene.layers.iter().map(|l| l.dst)).collect();
        self.hit_scale = menu_scale;
        self.hit_roots = scene.layers.iter().map(|l| l.root).collect();
        // per-app windows: Android draws the pointer, a client's cursor surface as a bitmap
        if self.per_app {
            self.update_host_cursor_image();
        }
        if let Some(icon) = self.dnd_icon.clone().filter(|i| i.is_alive() && !self.per_app) {
            let at = self.touch_points.first().map(|(_, p)| *p).unwrap_or(self.pointer_loc).to_i32_round();
            collect_tree(&icon, at, &mut scene.layers, &mut shown);
        }
        if self.cursor_visible && (!self.per_app || self.synthetic_pointer) && self.edge_hover.is_none() {
            if let smithay::input::pointer::CursorImageStatus::Surface(cs) = &self.cursor {
                if cs.is_alive() {
                    let hotspot = with_states(cs, |st| {
                        st.data_map
                            .get::<smithay::input::pointer::CursorImageSurfaceData>()
                            .map(|d| d.lock().unwrap().hotspot)
                            .unwrap_or_default()
                    });
                    let at = self.pointer_loc.to_i32_round() - hotspot;
                    let first = scene.layers.len();
                    collect_tree(cs, at, &mut scene.layers, &mut shown);
                    if self.per_app {
                        for l in &mut scene.layers[first..] {
                            l.root = self.input_root;
                        }
                    }
                    let cs = cs.clone();
                    self.fit_nested_cursor(&cs, first, hotspot, &mut scene);
                }
            }
        }
        // per-app windows: a pointer the gamepad's look area moved has no Android mouse to draw it, and a client's named
        // cursor shape is no surface: the compositor draws an arrow in that window
        if self.per_app
            && self.synthetic_pointer
            && self.cursor_visible
            && self.edge_hover.is_none()
            && matches!(self.cursor, smithay::input::pointer::CursorImageStatus::Named(_))
            && self.app_windows.contains_key(&self.input_root)
        {
            let k = self.scale().max(1.0);
            let size = (((ARROW_W as f64) / k).round() as i32, ((ARROW_H as f64) / k).round() as i32);
            scene.decos.push(crate::scene::SceneDeco {
                key: SYNTH_POINTER_KEY,
                root: self.input_root,
                before: scene.layers.len(),
                order: 0,
                dst: Rectangle::new(self.pointer_loc.to_i32_round(), size.into()),
                crop_w: ARROW_W,
                img: pointer_arrow(),
            });
        }
        // per-app windows larger than their Android window, fitted into it (after the hit list:
        // input is mapped back in handle_input_from)
        self.fit_app_windows(&mut scene);
        for s in &shown {
            self.output.enter(s);
        }
        self.backend.present(&scene);
        self.watch_idle_rates();
        self.scene_seq += 1;
        self.switcher_log_draw();
        if self.backend.reports_presentation() {
            // the feedback of the content in this scene is answered when it is on the display
            let mut fbs = Vec::new();
            for s in shown.iter().filter(|s| s.is_alive()) {
                with_states(s, |states| fbs.extend(states.cached_state.get::<PresentationFeedbackCachedState>().current().callbacks.drain(..)));
            }
            if !fbs.is_empty() {
                self.feedback_pending.push_back((self.scene_seq, fbs));
                // a backend that stopped reporting (no window) must not hold them forever
                while self.feedback_pending.len() > 16 {
                    for fb in self.feedback_pending.pop_front().unwrap().1 {
                        fb.discarded();
                    }
                }
            }
        }
        self.last_scene = scene.clone();
        // a switch that just ended: the pointer enters what is under it in this scene
        self.switcher_repick_after_scene();
        if self.backend.paces_frames() {
            // frame callbacks go out on the display's next vsync after this scene is latched
            for s in &shown {
                if !self.frame_pending.contains(s) {
                    self.frame_pending.push(s.clone());
                }
            }
            self.backend.want_vsync(true);
        } else {
            let time = self.start.elapsed().as_millis() as u32;
            self.frame_done(&shown, time);
        }
        // the new_buffer flag is per presentation
        for s in &shown {
            with_states(s, |states| {
                if let Some(b) = states.data_map.get::<SurfaceBuffer>() {
                    if let Some(e) = b.0.lock().unwrap().as_mut() {
                        e.3 = false;
                    }
                }
            });
        }
    }

    /// Surface origin of a popup in output coordinates.
    fn popup_origin(&self, popup: &PopupSurface) -> Option<Point<i32, Logical>> {
        let parent = popup.get_parent_surface()?;
        let parent_geo_origin = self.geometry_origin(&parent)?;
        let geo = popup.with_pending_state(|s| s.geometry);
        Some(parent_geo_origin + geo.loc - window_geometry(popup.wl_surface()).loc)
    }

    /// Output position of the window-geometry origin of a toplevel or popup surface.
    fn geometry_origin(&self, surface: &WlSurface) -> Option<Point<i32, Logical>> {
        if let Some(w) = self.windows.iter().find(|w| w.is(surface)) {
            return Some(w.loc);
        }
        {
            let map = layer_map_for_output(&self.output);
            if let Some(l) = map.layer_for_surface(surface, WindowSurfaceType::TOPLEVEL) {
                return map.layer_geometry(l).map(|g| g.loc);
            }
        }
        let p = self.popups.iter().find(|p| p.surface.wl_surface() == surface)?;
        let o = self.popup_origin(&p.surface)?;
        Some(o + window_geometry(surface).loc)
    }

    /// The window to focus after the focused one went away: the top visible window on the active
    /// workspace. In per-app mode none: Android decides which window has focus next and says so.
    pub(crate) fn next_focus(&self) -> Option<WlSurface> {
        if self.per_app {
            return None;
        }
        let ws = self.workspaces.active;
        self.windows.iter().rev().find(|w| w.mapped && !w.minimized && w.workspace == ws).and_then(|w| w.wl_surface())
    }

    pub fn mark_dirty(&mut self) {
        self.dirty = true;
    }

    /// The hit list of the root the current input came from.
    /// A nested desktop's compositor window is mapped (the one fullscreen window in nested mode).
    pub(crate) fn nested_window_present(&self) -> bool {
        use smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::State as TState;
        self.windows.iter().any(|w| w.has_state(TState::Fullscreen))
    }

    /// Forgets what the last scene showed where (input finds nothing until the next scene).
    pub(crate) fn clear_hit_list(&mut self) {
        self.hit.clear();
        self.hit_roots.clear();
    }

    pub(crate) fn hit_list(&self) -> Vec<(WlSurface, Rectangle<i32, Logical>)> {
        self.hit.iter().zip(self.hit_roots.iter()).filter(|(_, r)| **r == self.input_root).map(|(h, _)| h.clone()).collect()
    }

    /// Pointer motion moves a drawn cursor: present again.
    pub(crate) fn mark_dirty_if_cursor(&mut self) {
        if matches!(self.cursor, smithay::input::pointer::CursorImageStatus::Surface(_)) || (self.per_app && self.synthetic_pointer) {
            self.dirty = true;
        }
    }

    pub(crate) fn set_cursor_visible(&mut self, visible: bool) {
        if !visible {
            self.synthetic_pointer = false;
        }
        if self.cursor_visible != visible {
            self.cursor_visible = visible;
            self.dirty = true;
        }
    }

    pub(crate) fn show_host_cursor(&mut self, name: &'static str) {
        self.backend.set_host_cursor(Some(name));
    }

    /// The host's cursor back to the client's own after a resize cursor.
    pub(crate) fn restore_host_cursor(&mut self) {
        use smithay::input::pointer::CursorImageStatus as C;
        let name = match &self.cursor {
            C::Named(icon) => Some(icon.name()),
            C::Hidden | C::Surface(_) => None,
        };
        self.backend.set_host_cursor(name);
    }

    /// The cursor the focused client asked for (a named shape is for the Android pointer).
    pub fn cursor(&self) -> &smithay::input::pointer::CursorImageStatus {
        &self.cursor
    }

    /// The surface a popup hangs on, when `surface` is a popup's.
    pub(crate) fn popup_parent_of(&self, surface: &WlSurface) -> Option<WlSurface> {
        self.popups.iter().find(|p| p.surface.wl_surface() == surface).and_then(|p| p.surface.get_parent_surface())
    }

    /// A grabbed popup (a menu) hangs on `focus`, directly or through other popups: what Back closes.
    pub(crate) fn has_grabbed_popup_of(&self, focus: &WlSurface) -> bool {
        self.popups.iter().any(|p| p.grabbed && p.surface.alive() && popup_root(&p.surface).as_ref() == Some(focus))
    }

    pub(crate) fn is_popup(&self, surface: &WlSurface) -> bool {
        self.popups.iter().any(|p| p.surface.wl_surface() == surface)
    }

    /// Closes every open popup (a press outside them).
    pub(crate) fn dismiss_popups(&mut self) {
        // innermost first, as xdg-shell requires
        for p in self.popups.iter().rev() {
            p.surface.send_popup_done();
        }
    }

    /// Scene `seq` reached the display at `at` (CLOCK_MONOTONIC): its presentation feedback is
    /// answered with that time; feedback of earlier scenes that never reached it is discarded
    /// (a newer scene replaced them before the display showed them).
    fn scene_presented(&mut self, seq: u64, at: Option<Duration>) {
        let refresh = self.output.current_mode().map(|m| m.refresh).unwrap_or(60_000).max(1);
        let period = Duration::from_nanos(1_000_000_000_000 / refresh as u64);
        use wp_presentation_feedback::Kind;
        // a time read from the display's fence is a hardware time; otherwise "now", flagged as such
        let (at, kind) = match at {
            Some(t) => (t, Kind::Vsync | Kind::HwClock | Kind::HwCompletion),
            None => {
                let mut ts: libc::timespec = unsafe { std::mem::zeroed() };
                unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut ts) };
                (Duration::new(ts.tv_sec as u64, ts.tv_nsec as u32), Kind::Vsync)
            }
        };
        // the protocol's seq counts refreshes (MSC), not scenes
        let msc = (at.as_nanos() / period.as_nanos().max(1)) as u64;
        while self.feedback_pending.front().map(|(s, _)| *s <= seq).unwrap_or(false) {
            let (s, fbs) = self.feedback_pending.pop_front().unwrap();
            for fb in fbs {
                if s == seq {
                    fb.presented(&self.output, at, Refresh::Fixed(period), msc, kind);
                } else {
                    fb.discarded();
                }
            }
        }
    }

    /// Frame callbacks and presentation feedback for surfaces whose content was just shown.
    fn frame_done(&self, surfaces: &[WlSurface], time: u32) {
        let refresh = self.output.current_mode().map(|m| m.refresh).unwrap_or(60_000).max(1);
        let period = Duration::from_nanos(1_000_000_000_000 / refresh as u64);
        let mut ts: libc::timespec = unsafe { std::mem::zeroed() };
        unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut ts) };
        let now = Duration::new(ts.tv_sec as u64, ts.tv_nsec as u32);
        for s in surfaces.iter().filter(|s| s.is_alive()) {
            with_states(s, |states| {
                for cb in states.cached_state.get::<SurfaceAttributes>().current().frame_callbacks.drain(..) {
                    cb.done(time);
                }
                if !self.backend.reports_presentation() {
                    for fb in states.cached_state.get::<PresentationFeedbackCachedState>().current().callbacks.drain(..) {
                        fb.presented(&self.output, now, Refresh::Fixed(period), 0, wp_presentation_feedback::Kind::Vsync);
                    }
                }
            });
        }
    }

    /// Registers a popup (xdg or layer-shell parent) and places it inside the output.
    pub(crate) fn track_popup(&mut self, surface: PopupSurface) {
        let positioner = surface.with_pending_state(|s| s.positioner);
        let target = surface.get_parent_surface().map(|p| self.popup_target(&p));
        let geo = match target {
            Some(t) => positioner.get_unconstrained_geometry(t),
            None => positioner.get_geometry(),
        };
        surface.with_pending_state(|s| s.geometry = geo);
        // a layer-shell popup is reported twice (as an xdg popup, then when the layer surface
        // takes it, which is when its parent becomes known): the second report only re-places it
        if !self.popups.iter().any(|p| p.surface == surface) {
            self.popups.push(Popup { surface, grabbed: false });
        }
    }

    fn handle_shell_commit(&mut self, surface: &WlSurface) {
        if let Some(i) = self.window_index(surface) {
            let Some(t) = self.windows[i].toplevel().cloned() else {
                // X11 windows are mapped by the X11 window manager; commits only move resize anchors
                self.apply_resize_anchor(surface);
                return;
            };
            if !t.is_initial_configure_sent() {
                // touch shell: a main window opens maximized (dialogs and fixed-size windows keep
                // their own size)
                let (min, max) = with_states(surface, |s| {
                    let mut c = s.cached_state.get::<SurfaceCachedState>();
                    let c = c.current();
                    (c.min_size, c.max_size)
                });
                let fixed = max.w > 0 && max.h > 0 && min == max;
                if self.touch && !self.per_app && t.parent().is_none() && !fixed {
                    self.set_maximized(surface, true);
                }
                if !t.is_initial_configure_sent() {
                    t.send_configure();
                }
                return;
            }
            let has_buffer = surface_has_buffer(surface);
            if has_buffer && !self.windows[i].mapped {
                self.windows[i].mapped = true;
                self.windows[i].workspace = self.workspaces.active;
                self.touch_release_fixed(surface);
                use smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::State as TState;
                let (maxd, full) = t.with_pending_state(|s| (s.states.contains(TState::Maximized), s.states.contains(TState::Fullscreen)));
                // a window wider than the desktop (its bar's buttons would be off the screen) is
                // asked for the desktop's width; one that cannot be that narrow keeps its minimum.
                // On Kestrel's own desktop this holds for client-drawn bars too, and for the height
                // (a window opened on a phone-sized screen fits it); a fixed-size window is not
                // asked. It is placed again once it has drawn the size it was asked for.
                let own_desktop = !(self.per_app || self.nested || self.touch);
                if !maxd && !full && (self.window_ssd(i) || own_desktop) && !self.windows[i].is_fixed_size() {
                    if let Some(r) = self.window_rect(surface) {
                        let area = self.usable_area();
                        let bar = if self.window_ssd(i) { crate::deco::BAR_H } else { 0 };
                        let min = self.window_min_size(i);
                        let ah = if own_desktop { (area.size.h - bar).max(1) } else { r.size.h };
                        let size: Size<i32, Logical> = (r.size.w.min(area.size.w).max(min.w), r.size.h.min(ah).max(min.h)).into();
                        if size != r.size {
                            self.windows[i].request_size(Some(size));
                            self.windows[i].send_configure();
                            self.place_pending.retain(|(s, _)| s.is_alive() && s != surface);
                            self.place_pending.push((surface.clone(), r.size));
                        }
                    }
                }
                if !maxd && !full {
                    self.windows[i].loc = self.place_window(surface);
                }
                let w = self.windows.remove(i);
                self.windows.push(w);
                self.keep_desktop_bottom();
                // opened maximized: the window sits under the bar, which the client's own request
                // (made before the bar was known) did not allow for
                if maxd && !full && self.window_ssd(self.windows.len() - 1) {
                    self.set_maximized(surface, true);
                }
                self.focus(Some(surface));
                if self.per_app {
                    let last = self.windows.len() - 1;
                    self.open_app_window(last);
                }
            } else if !has_buffer && self.windows[i].mapped {
                self.windows[i].mapped = false;
                let id = self.windows[i].id;
                self.close_app_window(id);
            } else {
                if self.windows[i].mapped {
                    self.touch_release_fixed(surface);
                }
                self.apply_resize_anchor(surface);
                if self.windows[i].mapped {
                    self.hold_app_window_size(i);
                }
                // it drew the size it was asked for at its first map: centred again for that size
                if let Some(k) = self.place_pending.iter().position(|(s, _)| s == surface) {
                    let first = self.place_pending[k].1;
                    if self.window_rect(surface).is_some_and(|r| r.size != first) {
                        self.place_pending.swap_remove(k);
                        if let Some(i) = self.window_index(surface) {
                            if !self.windows[i].has_state(smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::State::Maximized) && !self.windows[i].has_state(smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::State::Fullscreen) {
                                self.windows[i].loc = self.place_window(surface);
                            }
                        }
                    }
                }
            }
            return;
        }
        if let Some(p) = self.popups.iter().find(|p| p.surface.wl_surface() == surface) {
            if !p.surface.is_initial_configure_sent() {
                let _ = p.surface.send_configure();
            }
            return;
        }
        let mut map = layer_map_for_output(&self.output);
        if let Some(l) = map.layer_for_surface(surface, WindowSurfaceType::TOPLEVEL).cloned() {
            let initial = !with_states(surface, |s| {
                s.data_map.get::<smithay::wayland::shell::wlr_layer::LayerSurfaceData>().map(|d| d.lock().unwrap().initial_configure_sent).unwrap_or(true)
            });
            let before = map.non_exclusive_zone();
            map.arrange();
            let after = map.non_exclusive_zone();
            if initial {
                l.layer_surface().send_configure();
            }
            drop(map);
            self.layer_redone(surface);
            self.layer_focus_sync();
            // a panel's exclusive zone changed the usable area: maximized windows follow it
            if before != after {
                self.relayout_maximized();
            }
            self.dirty = true;
        }
    }

    /// Gives the keyboard to a mapped top or overlay layer surface that asked for exclusive
    /// interactivity, and takes it back to the earlier surface when that surface unmaps or lets go.
    pub(crate) fn layer_focus_sync(&mut self) {
        use smithay::wayland::shell::wlr_layer::KeyboardInteractivity;
        // an overlay surface under a fullscreen window does not hold the keyboard (it gets it back
        // when the window stops being on top)
        let under = self.overlay_under_for_keyboard();
        self.overlay_under = under;
        let want = {
            let map = layer_map_for_output(&self.output);
            map.layers()
                .filter(|l| {
                    let ls = l.layer_surface();
                    let (layer, ki) = ls.with_cached_state(|c| (c.layer, c.keyboard_interactivity));
                    let shown_over = match layer {
                        WlrLayer::Top => true,
                        WlrLayer::Overlay => !under,
                        _ => false,
                    };
                    shown_over && ki == KeyboardInteractivity::Exclusive && ls.alive() && surface_has_buffer(l.wl_surface())
                })
                .last()
                .map(|l| l.wl_surface().clone())
        };
        if want == self.excl_layer {
            return;
        }
        match want {
            Some(l) => {
                // a switch under way ends (no focus change): the keyboard comes back to what the
                // switch would have given it back to
                if let Some(back) = self.switcher_yield() {
                    self.excl_prev = back;
                } else if self.excl_layer.is_none() {
                    self.excl_prev = self.seat.get_keyboard().and_then(|k| k.current_focus());
                }
                self.excl_layer = Some(l.clone());
                self.focus_now(Some(&l));
            }
            None => {
                self.excl_layer = None;
                let prev = self.excl_prev.take().filter(|s| s.is_alive() && self.window_index(s).map(|i| self.windows[i].mapped && !self.windows[i].minimized).unwrap_or(true));
                let back = prev.or_else(|| self.next_focus());
                self.focus_now(back.as_ref());
            }
        }
    }

    /// The part of the output not reserved by panels (layer surfaces with an exclusive zone).
    pub fn usable_area(&self) -> Rectangle<i32, Logical> {
        layer_map_for_output(&self.output).non_exclusive_zone()
    }


    /// The target area a popup must stay inside, relative to its parent's geometry origin.
    /// The area a popup must stay inside, relative to its parent's geometry origin: the output,
    /// or in per-app mode its toplevel's Android window (content past the window's edge would be
    /// cut off and could not be touched).
    fn popup_target(&self, parent: &WlSurface) -> Rectangle<i32, Logical> {
        let origin = self.geometry_origin(parent).unwrap_or_default();
        let area = self.per_app.then(|| self.host_window_size_of(parent)).flatten().unwrap_or_else(|| self.output_size());
        Rectangle::new((-origin.x, -origin.y).into(), area)
    }

    /// The size of the Android window a surface (toplevel or popup of one) is shown in.
    fn host_window_size_of(&self, surface: &WlSurface) -> Option<Size<i32, Logical>> {
        let root = match self.popups.iter().find(|p| p.surface.wl_surface() == surface) {
            Some(p) => popup_root(&p.surface)?,
            None => surface.clone(),
        };
        let id = self.windows.iter().find(|w| w.is(&root))?.id;
        self.app_window_logical(id)
    }
}

pub(crate) fn window_geometry(surface: &WlSurface) -> Rectangle<i32, Logical> {
    with_states(surface, |s| s.cached_state.get::<SurfaceCachedState>().current().geometry).unwrap_or_default()
}

impl Kestrel {
    /// A nested desktop (KWin) draws its cursor for its own output scale (Kestrel's, fractional) but
    /// labels the buffer with scale 1 (measured on the phone: an 80 px buffer, scale 1, at 2.5), so the
    /// size the labels give is wrong. The cursor is `buffer pixels / Kestrel scale` logical: the cursor's
    /// logical size times the output scale in display pixels, never more. The sizes seen go to the log
    /// when they change.
    fn fit_nested_cursor(&mut self, cs: &WlSurface, first: usize, hotspot: Point<i32, Logical>, scene: &mut Scene) {
        // only the nested desktop's own cursor (not a client of the helper's) and only where the buffer's pixels
        // are known: a viewport destination sets the logical size, so `dst.size x buffer_scale` is no pixel count
        if !self.nested || self.nested_name.is_empty() {
            return;
        }
        let scale = self.scale();
        let id = cs.id();
        for l in scene.layers[first..].iter_mut() {
            if l.wl.id() != id || with_states(&l.wl, |st| st.cached_state.get::<ViewportCachedState>().current().dst.is_some()) {
                continue;
            }
            let drawn = cursor_logical(l.dst.size, l.buffer_scale, scale);
            let seen = (l.dst.size.w, l.dst.size.h, l.buffer_scale, l.src.is_some(), drawn.w, drawn.h);
            if l.surface == id && self.cursor_logged != Some(seen) {
                self.cursor_logged = Some(seen);
                log::info!(
                    "cursor surface: labelled logical {}x{}, buffer_scale {}, viewport src {}, hotspot {:?}, output scale {}; fitted {}x{}",
                    l.dst.size.w, l.dst.size.h, l.buffer_scale, seen.3, (hotspot.x, hotspot.y), scale, drawn.w, drawn.h
                );
            }
            // the hotspot is in the labelled units too
            let k = l.buffer_scale.max(1) as f64 / scale.max(1.0);
            let hot = Point::<f64, Logical>::from((hotspot.x as f64 * k, hotspot.y as f64 * k)).to_i32_round();
            l.dst = Rectangle::new(self.pointer_loc.to_i32_round() - hot, drawn);
        }
    }

    /// A client cursor the host cannot show as an image: Android's arrow, once.
    fn host_cursor_fallback(&mut self) {
        if self.host_cursor_image.is_none() {
            self.backend.set_host_cursor(Some("default"));
        }
    }

    /// Gives the host the client's cursor surface as pixels when they changed (per-app windows,
    /// where the compositor draws no cursor). Only wl_shm cursors; others stay a plain arrow.
    fn update_host_cursor_image(&mut self) {
        let smithay::input::pointer::CursorImageStatus::Surface(cs) = &self.cursor else { return };
        if !cs.is_alive() {
            return;
        }
        let (hotspot, scale) = with_states(cs, |st| {
            let h = st.data_map.get::<smithay::input::pointer::CursorImageSurfaceData>().map(|d| d.lock().unwrap().hotspot).unwrap_or_default();
            (h, st.cached_state.get::<SurfaceAttributes>().current().buffer_scale.max(1))
        });
        let buffer = with_states(cs, |st| st.data_map.get::<SurfaceBuffer>().and_then(|b| b.0.lock().unwrap().as_ref().map(|e| e.0.clone())));
        let Some(buffer) = buffer else { return self.host_cursor_fallback() };
        let img = smithay::wayland::shm::with_buffer_contents(&buffer, |ptr, len, d| {
            let (w, h, st) = (d.width as usize, d.height as usize, d.stride as usize);
            let off = d.offset as usize;
            if w == 0 || h == 0 || w > 256 || h > 256 || st < w * 4 || off + st * (h - 1) + w * 4 > len {
                return None;
            }
            let alpha = matches!(d.format, smithay::reexports::wayland_server::protocol::wl_shm::Format::Argb8888);
            let mut px = Vec::with_capacity(w * h);
            for y in 0..h {
                let row = unsafe { std::slice::from_raw_parts(ptr.add(off + y * st), w * 4) };
                for p in row.chunks_exact(4) {
                    // premultiplied B,G,R,A → straight 0xAARRGGBB (Android's bitmap colours)
                    let a = if alpha { p[3] as u32 } else { 255 };
                    let un = |c: u8| if a == 0 { 0 } else { (c as u32 * 255 / a).min(255) };
                    px.push(a << 24 | un(p[2]) << 16 | un(p[1]) << 8 | un(p[0]));
                }
            }
            let hot = (hotspot.x.saturating_mul(scale).clamp(0, w as i32 - 1), hotspot.y.saturating_mul(scale).clamp(0, h as i32 - 1));
            Some(crate::backend::CursorImage { width: w as i32, height: h as i32, hotspot: hot, pixels: px })
        })
        .ok()
        .flatten();
        // not a 32-bit wl_shm image up to 256 px (a dmabuf cursor, another format): an arrow
        let Some(img) = img else { return self.host_cursor_fallback() };
        if self.host_cursor_image.as_ref() != Some(&img) {
            self.backend.set_host_cursor_image(&img);
            self.host_cursor_image = Some(img);
        }
    }
}

/// The size the surface is shown at (logical units): what its viewport asks for, else that of its current buffer; zero
/// without a buffer.
pub(crate) fn surface_size(surface: &WlSurface) -> Size<i32, Logical> {
    if !surface_has_buffer(surface) {
        return Size::default();
    }
    with_states(surface, |s| {
        let (src, dst) = {
            let mut v = s.cached_state.get::<ViewportCachedState>();
            let v = v.current();
            (v.src, v.dst)
        };
        if let Some(size) = dst.or(src.map(|r| r.size.to_i32_round())) {
            return size;
        }
        let scale = s.cached_state.get::<SurfaceAttributes>().current().buffer_scale.max(1);
        s.data_map.get::<SurfaceBuffer>().and_then(|b| b.0.lock().unwrap().as_ref().map(|e| e.2)).map(|sz| sz.to_f64().downscale(scale as f64).to_i32_round()).unwrap_or_default()
    })
}

fn surface_has_buffer(surface: &WlSurface) -> bool {
    with_states(surface, |s| s.data_map.get::<SurfaceBuffer>().map(|b| b.0.lock().unwrap().is_some()).unwrap_or(false))
}

fn popup_root(popup: &PopupSurface) -> Option<WlSurface> {
    let mut s = popup.get_parent_surface()?;
    loop {
        let next = with_states(&s, |st| {
            st.data_map
                .get::<smithay::wayland::shell::xdg::XdgPopupSurfaceData>()
                .and_then(|d| d.lock().unwrap().parent.clone())
        });
        match next {
            Some(p) => s = p,
            None => return Some(s),
        }
    }
}

/// Takes the buffers attached by the commit that was just applied, for a whole surface tree.
fn take_buffers(root: &WlSurface, backend: &dyn Backend) {
    with_surface_tree_downward(
        root,
        (),
        |_, _, _| TraversalAction::DoChildren(()),
        |_, states, _| {
            states.data_map.insert_if_missing_threadsafe(SurfaceBuffer::default);
            let mut attrs = states.cached_state.get::<SurfaceAttributes>();
            let slot = states.data_map.get::<SurfaceBuffer>().unwrap();
            match attrs.current().buffer.take() {
                Some(BufferAssignment::NewBuffer(buffer)) => {
                    let (kind, size) = if let Ok(d) = smithay::wayland::dmabuf::get_dmabuf(&buffer) {
                        use smithay::backend::allocator::Buffer;
                        let sz = d.size();
                        (BufferKind::Dmabuf(d.clone()), Size::from((sz.w, sz.h)))
                    } else {
                        with_buffer_contents(&buffer, |_, _, d| {
                            (BufferKind::Shm { width: d.width, height: d.height, stride: d.stride, format: d.format }, Size::from((d.width, d.height)))
                        })
                        .unwrap_or((BufferKind::Other, Size::from((0, 0))))
                    };
                    let mut cur = slot.0.lock().unwrap();
                    // replaced before it was ever presented: nothing reads it any more
                    let old = cur.replace((buffer.clone(), kind, size, true));
                    release_unpresented(old, Some(&buffer), backend);
                }
                // unmapped (attach of no buffer) before the last buffer was presented
                Some(BufferAssignment::Removed) => release_unpresented(slot.0.lock().unwrap().take(), None, backend),
                None => {}
            }
        },
        |_, _, _| true,
    );
}

/// Gives a buffer that left a surface back to its client when no backend has seen it: a
/// presented buffer is released by the backend (an shm copy at once, a directly shown dmabuf
/// when the display is done with it), one that never reached a scene only here. A client
/// that waits for its buffers (Wine draws a window into at most three) stops for good if
/// one is never released. `keep` is the buffer that replaces it: the same buffer attached
/// again stays the client's loan. A buffer the backend still holds from an earlier scene
/// (presented, then attached again) is the backend's to release.
fn release_unpresented(old: Option<(WlBuffer, BufferKind, Size<i32, Logical>, bool)>, keep: Option<&WlBuffer>, backend: &dyn Backend) {
    if let Some((old, _, _, true)) = old {
        if Some(&old) != keep && old.is_alive() && !backend.holds(&old) {
            old.release();
        }
    }
}

/// Back to front (Smithay's "upward" walk visits the bottom-most surface first).
fn collect_tree(root: &WlSurface, origin: Point<i32, Logical>, out: &mut Vec<Layer>, shown: &mut Vec<WlSurface>) {
    let offset = |states: &smithay::wayland::compositor::SurfaceData, loc: Point<i32, Logical>| {
        if states.role == Some("subsurface") {
            loc + states.cached_state.get::<SubsurfaceCachedState>().current().location
        } else {
            loc
        }
    };
    with_surface_tree_upward(
        root,
        origin,
        |_, states, loc| TraversalAction::DoChildren(offset(states, *loc)),
        |surface, states, loc| {
            let loc = offset(states, *loc);
            let Some(slot) = states.data_map.get::<SurfaceBuffer>() else { return };
            let Some((buffer, kind, size, new_buffer)) = slot.0.lock().unwrap().clone() else { return };
            let mut attrs = states.cached_state.get::<SurfaceAttributes>();
            let a = attrs.current();
            let (scale, transform) = (a.buffer_scale.max(1), a.buffer_transform);
            let mut vp = states.cached_state.get::<ViewportCachedState>();
            let vp = vp.current();
            let mut logical = size.to_f64().downscale(scale as f64).to_i32_round::<i32>();
            if matches!(transform, Transform::_90 | Transform::_270 | Transform::Flipped90 | Transform::Flipped270) {
                logical = (logical.h, logical.w).into();
            }
            let dst_size = vp.dst.or_else(|| vp.src.map(|s| s.size.to_i32_round())).unwrap_or(logical);
            let opaque = match &kind {
                BufferKind::Shm { format, .. } => matches!(format, smithay::reexports::wayland_server::protocol::wl_shm::Format::Xrgb8888 | smithay::reexports::wayland_server::protocol::wl_shm::Format::Xbgr8888),
                BufferKind::Dmabuf(d) => {
                    use smithay::backend::allocator::{Buffer, Fourcc};
                    matches!(d.format().code, Fourcc::Xrgb8888 | Fourcc::Xbgr8888)
                }
                BufferKind::Other => false,
            };
            // a surface is shown once per scene, whatever reaches it twice
            if shown.contains(surface) {
                return;
            }
            out.push(Layer {
                opaque,
                root: 0,
                wl: surface.clone(),
                surface: surface.id(),
                buffer,
                kind,
                new_buffer,
                dst: Rectangle::new(loc, dst_size),
                src: vp.src,
                buffer_scale: scale,
                transform,
            });
            shown.push(surface.clone());
        },
        |_, _, _| true,
    );
}

impl CompositorHandler for Kestrel {
    fn compositor_state(&mut self) -> &mut CompositorState {
        &mut self.compositor_state
    }
    fn client_compositor_state<'a>(&self, client: &'a Client) -> &'a CompositorClientState {
        if let Some(x) = client.get_data::<smithay::xwayland::XWaylandClientData>() {
            return &x.compositor_state;
        }
        &client.get_data::<ClientState>().unwrap().compositor_state
    }
    fn destroyed(&mut self, surface: &WlSurface) {
        self.protocols.icon_pending.retain(|(s, _)| s != surface);
        // Smithay releases what it still holds; the buffer taken into the slot is ours to release
        with_states(surface, |s| {
            if let Some(slot) = s.data_map.get::<SurfaceBuffer>() {
                release_unpresented(slot.0.lock().unwrap().take(), None, &*self.backend);
            }
        });
    }
    fn commit(&mut self, surface: &WlSurface) {
        // A synchronized subsurface's state is applied with its parent's next commit.
        if is_sync_subsurface(surface) {
            return;
        }
        let mut root = surface.clone();
        while let Some(p) = get_parent(&root) {
            root = p;
        }
        take_buffers(surface, &*self.backend);
        self.apply_toplevel_icon(surface);
        self.handle_shell_commit(&root);
        self.dirty = true;
    }
}

impl BufferHandler for Kestrel {
    fn buffer_destroyed(&mut self, _buffer: &WlBuffer) {}
}

impl ShmHandler for Kestrel {
    fn shm_state(&self) -> &ShmState {
        &self.shm_state
    }
}

impl XdgShellHandler for Kestrel {
    fn xdg_shell_state(&mut self) -> &mut XdgShellState {
        &mut self.xdg_shell_state
    }
    fn new_toplevel(&mut self, surface: ToplevelSurface) {
        let s = surface.wl_surface().clone();
        let mut w = Window::new(Kind::Wayland(surface));
        w.set_tiled(self.per_app);
        // a nested desktop: its compositor's window fills the output; anything else that reaches
        // Kestrel directly (an app started before the desktop was up) floats above it, never
        // covering it
        let first = self.nested && !self.nested_window_present();
        self.windows.insert(0, w);
        if first {
            self.set_fullscreen(&s, true);
        }
    }
    fn move_request(&mut self, surface: ToplevelSurface, _seat: wl_seat::WlSeat, _serial: Serial) {
        self.start_move(surface.wl_surface());
    }
    fn resize_request(&mut self, surface: ToplevelSurface, _seat: wl_seat::WlSeat, _serial: Serial, edges: smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::ResizeEdge) {
        self.start_resize(surface.wl_surface(), edges);
    }
    fn maximize_request(&mut self, surface: ToplevelSurface) {
        self.set_maximized(surface.wl_surface(), true);
    }
    fn unmaximize_request(&mut self, surface: ToplevelSurface) {
        self.set_maximized(surface.wl_surface(), false);
    }
    fn fullscreen_request(&mut self, surface: ToplevelSurface, _output: Option<smithay::reexports::wayland_server::protocol::wl_output::WlOutput>) {
        self.set_fullscreen(surface.wl_surface(), true);
    }
    fn unfullscreen_request(&mut self, surface: ToplevelSurface) {
        // a nested desktop's compositor window stays fullscreen: KWin 6.6 (Ubuntu) asks to leave
        // it as soon as it is created, which let the window float, centred, at its first size
        if self.nested && !self.per_app && self.windows.iter().any(|w| w.is_wayland(&surface) && w.has_state(smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::State::Fullscreen)) {
            return;
        }
        self.set_fullscreen(surface.wl_surface(), false);
    }
    fn minimize_request(&mut self, surface: ToplevelSurface) {
        self.set_minimized(surface.wl_surface(), true);
    }
    fn app_id_changed(&mut self, surface: ToplevelSurface) {
        // an app known to draw its own frame is told server-side (deco.rs)
        self.refresh_deco_mode(&surface);
    }
    fn toplevel_destroyed(&mut self, surface: ToplevelSurface) {
        if matches!(&self.grab, Some(crate::shell::Grab::Move { surface: s, .. }) | Some(crate::shell::Grab::Resize { surface: s, .. }) if s == surface.wl_surface()) {
            self.grab = None;
        }
        if let Some(id) = self.windows.iter().find(|w| w.is_wayland(&surface)).map(|w| w.id) {
            self.close_app_window(id);
        }
        self.windows.retain(|w| !w.is_wayland(&surface));
        self.switcher_forget_gone();
        let top = self.next_focus();
        self.focus_hand_on(top.as_ref());
        self.dirty = true;
    }
    fn new_popup(&mut self, surface: PopupSurface, positioner: PositionerState) {
        surface.with_pending_state(|s| s.positioner = positioner);
        self.track_popup(surface);
    }
    fn popup_destroyed(&mut self, surface: PopupSurface) {
        self.popups.retain(|p| p.surface != surface);
        self.dirty = true;
    }
    fn reposition_request(&mut self, surface: PopupSurface, positioner: PositionerState, token: u32) {
        let target = surface.get_parent_surface().map(|p| self.popup_target(&p));
        let geo = match target {
            Some(t) => positioner.get_unconstrained_geometry(t),
            None => positioner.get_geometry(),
        };
        surface.with_pending_state(|s| {
            s.geometry = geo;
            s.positioner = positioner;
        });
        surface.send_repositioned(token);
        self.dirty = true;
    }
    // The grab itself (dismiss on outside click) is `dismiss_popups`; here it only marks the popup
    // as a menu for Back.
    fn grab(&mut self, surface: PopupSurface, _seat: wl_seat::WlSeat, _serial: Serial) {
        if let Some(p) = self.popups.iter_mut().find(|p| p.surface == surface) {
            p.grabbed = true;
        }
    }
}

impl SeatHandler for Kestrel {
    type KeyboardFocus = WlSurface;
    type PointerFocus = WlSurface;
    type TouchFocus = WlSurface;
    fn seat_state(&mut self) -> &mut SeatState<Kestrel> {
        &mut self.seat_state
    }
    fn cursor_image(&mut self, _seat: &Seat<Self>, image: smithay::input::pointer::CursorImageStatus) {
        use smithay::input::pointer::CursorImageStatus as C;
        let name = match &image {
            C::Named(icon) => Some(icon.name()),
            C::Hidden | C::Surface(_) => None,
        };
        self.cursor = image;
        // over a resize band the host keeps showing the resize cursor
        if self.edge_hover.is_none() {
            self.backend.set_host_cursor(name);
        }
        // a surface cursor's pixels go to the host again at the next render (per-app windows)
        self.host_cursor_image = None;
        self.dirty = true;
    }
    fn focus_changed(&mut self, seat: &Seat<Self>, focused: Option<&WlSurface>) {
        let client = focused.and_then(|s| self.dh.get_client(s.id()).ok());
        // the primary selection has its own focus: without it no client is ever offered one
        smithay::wayland::selection::primary_selection::set_primary_focus(&self.dh, seat, client.clone());
        set_data_device_focus(&self.dh, seat, client);
        let on_x11 = focused.is_some_and(|f| self.windows.iter().any(|w| matches!(w.kind, crate::window::Kind::X11(_)) && w.is(f)));
        let now = (self.clock)();
        self.clipboard.x11_focus_changed(on_x11, now);
    }
}

impl DataDeviceHandler for Kestrel {
    fn data_device_state(&mut self) -> &mut DataDeviceState {
        &mut self.data_device_state
    }
}
impl smithay::input::dnd::DndGrabHandler for Kestrel {
    fn dropped(&mut self, _target: Option<smithay::input::dnd::DndTarget<'_, Self>>, _validated: bool, _seat: Seat<Self>, _location: Point<f64, Logical>) {
        self.end_drag();
    }
    fn cancelled(&mut self, _seat: Seat<Self>, _location: Point<f64, Logical>) {
        self.end_drag();
    }
}

/// Drag and drop: a client's drag becomes a pointer or touch grab that offers its data to
/// the surface under the pointer. In per-app mode the host carries the drag across Android
/// windows (it starts an Android drag and feeds its positions back as input from each window).
impl WaylandDndGrabHandler for Kestrel {
    fn dnd_requested<S: smithay::input::dnd::Source>(&mut self, source: S, icon: Option<WlSurface>, seat: Seat<Self>, serial: Serial, type_: smithay::input::dnd::GrabType) {
        use smithay::input::dnd::{DnDGrab, GrabType};
        let touch = match type_ {
            GrabType::Pointer => {
                let Some(pointer) = seat.get_pointer() else { return source.cancel() };
                let Some(start) = pointer.grab_start_data() else { return source.cancel() };
                pointer.set_grab(self, DnDGrab::new_pointer(&self.dh, start, source, seat.clone()), serial, smithay::input::pointer::Focus::Keep);
                None
            }
            GrabType::Touch => {
                let Some(t) = seat.get_touch() else { return source.cancel() };
                let Some(start) = t.grab_start_data() else { return source.cancel() };
                t.set_grab(self, DnDGrab::new_touch(&self.dh, start, source, seat.clone()), serial);
                Some(self.active_touch.unwrap_or(0))
            }
        };
        self.dnd_icon = icon;
        self.touch_dnd = touch.is_some();
        if self.per_app {
            let root = self.input_root;
            self.with_backend(|b| b.window_event(crate::backend::WindowEvent::DragStart { root, touch }));
        }
        self.dirty = true;
    }
}

impl Kestrel {
    pub(crate) fn end_drag(&mut self) {
        self.dnd_icon = None;
        self.touch_dnd = false;
        if self.per_app {
            self.with_backend(|b| b.window_event(crate::backend::WindowEvent::DragEnd));
        }
        self.dirty = true;
    }
}
impl OutputHandler for Kestrel {}

impl smithay::wayland::dmabuf::DmabufHandler for Kestrel {
    fn dmabuf_state(&mut self) -> &mut smithay::wayland::dmabuf::DmabufState {
        &mut self.dmabuf_state
    }
    fn dmabuf_imported(
        &mut self,
        _global: &smithay::wayland::dmabuf::DmabufGlobal,
        dmabuf: smithay::backend::allocator::dmabuf::Dmabuf,
        notifier: smithay::wayland::dmabuf::ImportNotifier,
    ) {
        use smithay::backend::allocator::Buffer;
        // linear, one plane (two for NV12): the backend shows allocator and decoder buffers
        // directly and copies other RGB ones
        let linear = dmabuf.format().modifier == smithay::backend::allocator::Modifier::Linear;
        let planes = if dmabuf.format().code == smithay::backend::allocator::Fourcc::Nv12 { 2 } else { 1 };
        if dmabuf.num_planes() == planes && linear {
            let _ = notifier.successful::<Kestrel>();
        } else {
            notifier.failed();
        }
    }
}

smithay::delegate_dispatch2!(Kestrel);

/// The logical size of a nested desktop's cursor layer: its buffer's pixels (the labelled logical
/// size times the labelled buffer scale) over Kestrel's output scale.
pub(crate) fn cursor_logical(labelled: Size<i32, Logical>, buffer_scale: i32, scale: f64) -> Size<i32, Logical> {
    let k = buffer_scale.max(1) as f64 / scale.max(1.0);
    ((labelled.w as f64 * k).round().max(1.0) as i32, (labelled.h as f64 * k).round().max(1.0) as i32).into()
}

#[cfg(test)]
mod cursor_fit_tests {
    use super::*;

    #[test]
    fn cursor_is_buffer_pixels_over_scale() {
        // 60 px buffer labelled scale 3 (20 logical) at scale 2.5: 24 logical, 60 display px
        assert_eq!(cursor_logical((20, 20).into(), 3, 2.5), (24, 24).into());
        // 60 px buffer labelled scale 1: 24, not 60
        assert_eq!(cursor_logical((60, 60).into(), 1, 2.5), (24, 24).into());
        // the phone's measurement: an 80 px buffer labelled scale 1 at 2.5 is 32 logical
        assert_eq!(cursor_logical((80, 80).into(), 1, 2.5), (32, 32).into());
        // consistent labels at an integer scale stay as they are
        assert_eq!(cursor_logical((24, 24).into(), 2, 2.0), (24, 24).into());
        // a scale below 1 never enlarges
        assert_eq!(cursor_logical((24, 24).into(), 1, 0.5), (24, 24).into());
    }
}

impl Kestrel {
    /// Tells the app what the keys of the user's keymap print. Not while the temporary
    /// typing keymap is active.
    pub(crate) fn report_keymap(&mut self) {
        use smithay::input::keyboard::xkb;
        if self.typing_keymap {
            return;
        }
        let Some(kb) = self.seat.get_keyboard() else { return };
        let name = self.layout_name.clone();
        let text = kb.with_xkb_state(self, |ctx| {
            let x = ctx.xkb().lock().unwrap();
            let layout = unsafe { x.state() }.serialize_layout(xkb::STATE_LAYOUT_EFFECTIVE);
            crate::keylabels::describe(unsafe { x.keymap() }, layout, &name)
        });
        self.with_backend(|b| b.keymap(text));
        self.report_locks();
    }

    /// Reports Caps Lock and Num Lock to the app when either changed since the last report.
    pub(crate) fn report_locks(&mut self) {
        if self.typing_keymap {
            return;
        }
        let Some(kb) = self.seat.get_keyboard() else { return };
        let m = kb.modifier_state();
        let now = (m.caps_lock, m.num_lock);
        if self.last_locks != Some(now) {
            self.last_locks = Some(now);
            self.with_backend(|b| b.key_locks(now.0, now.1));
        }
    }

    /// Switches the user's keyboard layout to the RMLVO layout `name` (debug command).
    pub fn set_layout(&mut self, name: &str) {
        use smithay::input::keyboard::XkbConfig;
        let Some(kb) = self.seat.get_keyboard() else { return };
        let cfg = XkbConfig { layout: name, ..Default::default() };
        if let Err(e) = kb.set_xkb_config(self, cfg) {
            log::warn!("layout {name}: {e:?}");
            return;
        }
        self.layout_name = name.to_string();
        self.report_keymap();
    }
}

const SYNTH_POINTER_KEY: u32 = 0xFFFF_FF01;
const ARROW_W: u32 = 24;
const ARROW_H: u32 = 36;

/// A black arrow with a white edge, premultiplied BGRA, for a pointer that has no Android mouse behind it.
fn pointer_arrow() -> std::sync::Arc<crate::scene::DecoImage> {
    thread_local! { static ARROW: std::sync::Arc<crate::scene::DecoImage> = std::sync::Arc::new(make_arrow()); }
    ARROW.with(|a| a.clone())
}

fn make_arrow() -> crate::scene::DecoImage {
    const POLY: [(f32, f32); 7] = [(2.0, 2.0), (2.0, 30.0), (9.0, 23.0), (14.0, 34.0), (18.0, 32.0), (13.0, 21.0), (22.0, 21.0)];
    let inside = |x: f32, y: f32| {
        let mut c = false;
        let mut j = POLY.len() - 1;
        for i in 0..POLY.len() {
            let (xi, yi) = POLY[i];
            let (xj, yj) = POLY[j];
            if (yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi {
                c = !c;
            }
            j = i;
        }
        c
    };
    let mut pixels = vec![0u8; (ARROW_W * ARROW_H * 4) as usize];
    for y in 0..ARROW_H {
        for x in 0..ARROW_W {
            let (fx, fy) = (x as f32 + 0.5, y as f32 + 0.5);
            let v: Option<u8> = if inside(fx, fy) {
                Some(0)
            } else if [(-2.0, 0.0), (2.0, 0.0), (0.0, -2.0), (0.0, 2.0), (-1.5, -1.5), (1.5, 1.5), (-1.5, 1.5), (1.5, -1.5)].iter().any(|(dx, dy)| inside(fx + dx, fy + dy)) {
                Some(255)
            } else {
                None
            };
            if let Some(c) = v {
                let o = ((y * ARROW_W + x) * 4) as usize;
                pixels[o..o + 4].copy_from_slice(&[c, c, c, 255]);
            }
        }
    }
    crate::scene::DecoImage { id: 0x5059_0001, w: ARROW_W, h: ARROW_H, pixels }
}

/// The serial of the last configure a layer surface acked.
fn last_acked_serial(surface: &WlSurface) -> Option<smithay::utils::Serial> {
    with_states(surface, |s| {
        s.data_map
            .get::<smithay::wayland::shell::wlr_layer::LayerSurfaceData>()
            .and_then(|d| d.lock().unwrap().last_acked.as_ref().map(|c| c.serial))
    })
}

/// A window moved inside a narrower output: its place and size (`was`) when the output was
/// `width` wide, and where it was put (`now`; a window found elsewhere was moved since).
pub(crate) struct ScreenPlace {
    pub id: u32,
    pub width: i32,
    pub was: Rectangle<i32, Logical>,
    pub now: Point<i32, Logical>,
}
