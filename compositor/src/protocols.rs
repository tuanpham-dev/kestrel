//! Protocols Smithay provides, wired to the compositor state.
//!
//! Policy kept simple until the parts that own it land: decorations are server-side in per-app
//! windows (Android draws the frame, so the app's own title bar and shadow would be a second
//! frame); on the one-window desktop a client keeps its own frame unless it asks for a
//! server-side one (or is Chromium), and then Kestrel draws a bar (deco.rs); keyboard shortcut
//! inhibitors are granted, activation requests younger than 10 s raise and focus, fractional
//! scale is 1, text input is wired to the on-screen keyboard (ime.rs); a toplevel's own icon
//! (xdg-toplevel-icon, pixels only) is kept for windows no desktop entry names.

use smithay::{
    desktop::{layer_map_for_output, LayerSurface as DesktopLayer},
    input::{pointer::PointerHandle, tablet::TabletSeatHandler, Seat},
    reexports::{
        wayland_protocols::xdg::decoration::zv1::server::zxdg_toplevel_decoration_v1::Mode as XdgDecoMode,
        wayland_protocols_misc::server_decoration::server::org_kde_kwin_server_decoration_manager::Mode as KdeMode,
        wayland_protocols_misc::server_decoration::server::org_kde_kwin_server_decoration::{Mode as KdeDecoMode, OrgKdeKwinServerDecoration},
        wayland_server::{protocol::{wl_output::WlOutput, wl_surface::WlSurface}, DisplayHandle, Resource, WEnum},
    },
    utils::{Logical, Point},
    wayland::{
        compositor::with_states,
        cursor_shape::CursorShapeManagerState,
        fractional_scale::{with_fractional_scale, FractionalScaleHandler, FractionalScaleManagerState},
        idle_inhibit::{IdleInhibitHandler, IdleInhibitManagerState},
        keyboard_shortcuts_inhibit::{KeyboardShortcutsInhibitHandler, KeyboardShortcutsInhibitState, KeyboardShortcutsInhibitor},
        pointer_constraints::PointerConstraintsState,
        pointer_gestures::PointerGesturesState,
        presentation::PresentationState,
        relative_pointer::RelativePointerManagerState,
        selection::primary_selection::{PrimarySelectionHandler, PrimarySelectionState},
        shell::{
            kde::decoration::{KdeDecorationHandler, KdeDecorationState},
            wlr_layer::{Layer, LayerSurface, WlrLayerShellHandler, WlrLayerShellState},
            xdg::{decoration::{XdgDecorationHandler, XdgDecorationState}, ToplevelSurface},
        },
        single_pixel_buffer::SinglePixelBufferState,
        tablet_manager::TabletManagerState,
        text_input::TextInputManagerState,
        xdg_activation::{XdgActivationHandler, XdgActivationState, XdgActivationToken, XdgActivationTokenData},
        xdg_toplevel_icon::{ToplevelIconCachedState, XdgToplevelIconHandler, XdgToplevelIconManager},
    },
};

use crate::state::Kestrel;

pub struct Protocols {
    pub activation: XdgActivationState,
    pub xdg_decoration: XdgDecorationState,
    pub kde_decoration: KdeDecorationState,
    pub dialog: smithay::wayland::shell::xdg::dialog::XdgDialogState,
    pub fractional_scale: FractionalScaleManagerState,
    pub cursor_shape: CursorShapeManagerState,
    pub layer_shell: WlrLayerShellState,
    pub pointer_constraints: PointerConstraintsState,
    pub relative_pointer: RelativePointerManagerState,
    pub pointer_gestures: PointerGesturesState,
    pub keyboard_shortcuts_inhibit: KeyboardShortcutsInhibitState,
    pub tablet: TabletManagerState,
    pub primary_selection: PrimarySelectionState,
    pub idle_inhibit: IdleInhibitManagerState,
    pub text_input: TextInputManagerState,
    pub presentation: PresentationState,
    pub single_pixel_buffer: SinglePixelBufferState,
    pub toplevel_icon: XdgToplevelIconManager,
    /// Toplevels that set an icon, and its pixels copied when it was set, taken in at their next
    /// commit (the icon is double-buffered).
    pub icon_pending: Vec<(WlSurface, Option<crate::window::OwnIcon>)>,
    /// KDE decoration objects, told the mode again when per-app mode changes.
    pub kde_decorations: Vec<KdeDeco>,
    /// Clients whose first KDE decoration asked for the server's frame in app windows (true) or not. GTK 3 chooses once,
    /// from the default mode it got when it connected, and keeps to it for every later window.
    pub kde_first_ask: Vec<(smithay::reexports::wayland_server::backend::ClientId, bool)>,
    /// Surfaces asking the screen to stay on (the Android screen stays awake while any).
    pub idle_inhibitors: Vec<WlSurface>,
}

impl Protocols {
    pub fn new(dh: &DisplayHandle) -> Protocols {
        Protocols {
            activation: XdgActivationState::new::<Kestrel>(dh),
            xdg_decoration: XdgDecorationState::new::<Kestrel>(dh),
            kde_decoration: KdeDecorationState::new::<Kestrel>(dh, KdeMode::Client),
            kde_decorations: Vec::new(),
            kde_first_ask: Vec::new(),
            dialog: smithay::wayland::shell::xdg::dialog::XdgDialogState::new::<Kestrel>(dh),
            fractional_scale: FractionalScaleManagerState::new::<Kestrel>(dh),
            cursor_shape: CursorShapeManagerState::new::<Kestrel>(dh),
            layer_shell: WlrLayerShellState::new::<Kestrel>(dh),
            pointer_constraints: PointerConstraintsState::new::<Kestrel>(dh),
            relative_pointer: RelativePointerManagerState::new::<Kestrel>(dh),
            pointer_gestures: PointerGesturesState::new::<Kestrel>(dh),
            keyboard_shortcuts_inhibit: KeyboardShortcutsInhibitState::new::<Kestrel>(dh),
            tablet: TabletManagerState::new::<Kestrel>(dh),
            primary_selection: PrimarySelectionState::new::<Kestrel>(dh),
            idle_inhibit: IdleInhibitManagerState::new::<Kestrel>(dh),
            text_input: TextInputManagerState::new::<Kestrel>(dh),
            presentation: PresentationState::new::<Kestrel>(dh, libc::CLOCK_MONOTONIC as u32),
            single_pixel_buffer: SinglePixelBufferState::new::<Kestrel>(dh),
            toplevel_icon: {
                let mut m = XdgToplevelIconManager::new::<Kestrel>(dh);
                for size in crate::window::OWN_ICON_SIZES {
                    m.add_icon_size(size);
                }
                m
            },
            icon_pending: Vec::new(),
            idle_inhibitors: Vec::new(),
        }
    }
}

impl XdgActivationHandler for Kestrel {
    fn activation_state(&mut self) -> &mut XdgActivationState {
        &mut self.protocols.activation
    }
    fn request_activation(&mut self, _token: XdgActivationToken, data: XdgActivationTokenData, surface: WlSurface) {
        if data.timestamp.elapsed().as_secs() < 10 {
            if let Some(i) = self.window_index(&surface) {
                // a window on another workspace: show that workspace
                let ws = self.windows[i].workspace;
                if !self.per_app {
                    self.activate_workspace(ws);
                }
                self.windows[i].minimized = false;
                // its own Android window comes to the front (before the raise, which gives windows other indexes)
                self.app_window_to_front(i, "xdg-activation");
                self.raise(&surface);
                self.focus(Some(&surface));
            }
        }
    }
}

impl Kestrel {
    /// Tells every client the decoration mode again (the window mode changed); the callers send
    /// the xdg configures with the window's other changes.
    pub(crate) fn update_decoration_modes(&mut self) {
        // the bars go: a press on one has no release to wait for
        if !self.ssd_enabled() {
            self.deco_cancel();
            // and so is a finger the recogniser holds back on one
            let now = (self.clock)();
            self.gesture_cancel(now);
        }
        let (default, kde) = if self.per_app { (KdeMode::Server, KdeDecoMode::Server) } else { (KdeMode::Client, KdeDecoMode::Client) };
        self.protocols.kde_decoration.set_default_mode(default);
        self.protocols.kde_decorations.retain(|d| d.object.is_alive());
        let bars = self.ssd_enabled();
        for d in &self.protocols.kde_decorations {
            // a window without a frame of its own keeps the server's: Kestrel's bar on the desktop
            d.object.mode(if d.frameless && bars { KdeDecoMode::Server } else { kde });
        }
        let tops: Vec<ToplevelSurface> = self.windows.iter().filter_map(|w| w.toplevel().cloned()).collect();
        for t in tops {
            self.refresh_deco_mode(&t);
        }
    }

    /// The xdg-decoration mode of a toplevel that bound it: server-side in per-app windows
    /// (Android's frame), on the one-window desktop when it asked for it (it draws no frame, so
    /// Kestrel's bar, deco.rs) or is an app known to draw a frame that fails without GNOME's
    /// settings (Chromium); client-side otherwise (GTK, Firefox draw their own).
    pub(crate) fn refresh_deco_mode(&mut self, t: &ToplevelSurface) {
        let Some(i) = self.windows.iter().position(|w| w.is_wayland(t)) else { return };
        let Some(req) = self.windows[i].deco_req else { return };
        let app = self.windows[i].title_and_app_id().1;
        let bar = self.ssd_enabled() && (req || (!self.windows[i].deco_client_asked && crate::deco::wants_server_bar(&app)));
        let server = self.per_app || bar;
        let flipped = self.windows[i].deco_server != server;
        self.windows[i].deco_server = server;
        let m = if server { XdgDecoMode::ServerSide } else { XdgDecoMode::ClientSide };
        t.with_pending_state(|s| s.decoration_mode = Some(m));
        if t.is_initial_configure_sent() {
            t.send_pending_configure();
        }
        // a mapped window gains or loses its bar: lay it out again (under the bar, or back on it)
        if flipped && self.windows[i].mapped && !self.windows[i].has_state(smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::State::Fullscreen) {
            let s = t.wl_surface().clone();
            if self.windows[i].has_state(smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::State::Maximized) {
                self.set_maximized(&s, true);
            } else if let Some(r) = self.window_rect(&s) {
                self.keep_bar_reachable(i, r.size);
            }
        }
        self.mark_dirty();
    }
}

impl XdgDecorationHandler for Kestrel {
    fn new_decoration(&mut self, toplevel: ToplevelSurface) {
        if let Some(w) = self.windows.iter_mut().find(|w| w.is_wayland(&toplevel)) {
            w.deco_req = Some(false);
        }
        self.refresh_deco_mode(&toplevel);
    }
    fn request_mode(&mut self, toplevel: ToplevelSurface, mode: XdgDecoMode) {
        if let Some(w) = self.windows.iter_mut().find(|w| w.is_wayland(&toplevel)) {
            w.deco_req = Some(mode == XdgDecoMode::ServerSide);
            w.deco_client_asked = mode == XdgDecoMode::ClientSide;
        }
        self.refresh_deco_mode(&toplevel);
    }
    fn unset_mode(&mut self, toplevel: ToplevelSurface) {
        // no preference: as if nothing was asked
        if let Some(w) = self.windows.iter_mut().find(|w| w.is_wayland(&toplevel)) {
            w.deco_req = Some(false);
            w.deco_client_asked = false;
        }
        self.refresh_deco_mode(&toplevel);
    }
    fn decoration_destroyed(&mut self, _toplevel: ToplevelSurface) {}
}

impl smithay::wayland::shell::xdg::dialog::XdgDialogHandler for Kestrel {
    fn dialog_hint_changed(&mut self, toplevel: ToplevelSurface, hint: smithay::wayland::shell::xdg::dialog::ToplevelDialogHint) {
        if let Some(w) = self.windows.iter_mut().find(|w| w.is_wayland(&toplevel)) {
            w.modal_hint = hint == smithay::wayland::shell::xdg::dialog::ToplevelDialogHint::Modal;
        }
    }
}

/// A client's KDE decoration object and the surface it is for.
pub struct KdeDeco {
    object: OrgKdeKwinServerDecoration,
    surface: WlSurface,
    /// The client draws no frame here because the server's was the default (app windows, where Android has one): GTK 3
    /// decides that when it makes a window and does not go back, so on the desktop the window gets Kestrel's bar.
    frameless: bool,
}

impl Kestrel {
    /// Whether `surface`'s client left its frame to the server for good (see [`KdeDeco::frameless`]).
    pub(crate) fn kde_frameless(&self, surface: &WlSurface) -> bool {
        self.protocols.kde_decorations.iter().any(|d| d.frameless && d.surface == *surface && d.object.is_alive())
    }
}

impl KdeDecorationHandler for Kestrel {
    fn kde_decoration_state(&self) -> &KdeDecorationState {
        &self.protocols.kde_decoration
    }
    fn new_decoration(&mut self, surface: &WlSurface, decoration: &OrgKdeKwinServerDecoration) {
        self.protocols.kde_decorations.retain(|d| d.object.is_alive());
        self.protocols.kde_decorations.push(KdeDeco { object: decoration.clone(), surface: surface.clone(), frameless: false });
    }
    /// The compositor's policy wins; the client is told it (no reply to a matching request, so
    /// there is no loop).
    fn request_mode(&mut self, surface: &WlSurface, decoration: &OrgKdeKwinServerDecoration, mode: WEnum<KdeDecoMode>) {
        let server = mode == WEnum::Value(KdeDecoMode::Server);
        let from_app_windows = self.dh.get_client(surface.id()).is_ok_and(|c| {
            let asks = &mut self.protocols.kde_first_ask;
            asks.retain(|(id, _)| self.dh.backend_handle().get_client_data(id.clone()).is_ok());
            match asks.iter().find(|(id, _)| *id == c.id()) {
                Some((_, first)) => *first,
                None => {
                    asks.push((c.id(), server && self.per_app));
                    server && self.per_app
                }
            }
        });
        // (a window without a frame in a program that draws its frames otherwise is meant to have none)
        let frameless = server && from_app_windows;
        if let Some(d) = self.protocols.kde_decorations.iter_mut().find(|d| d.object == *decoration) {
            d.frameless = frameless;
        }
        let want = if self.per_app || (frameless && self.ssd_enabled()) { KdeDecoMode::Server } else { KdeDecoMode::Client };
        if mode != WEnum::Value(want) {
            decoration.mode(want);
        }
    }
    fn release(&mut self, decoration: &OrgKdeKwinServerDecoration, _surface: &WlSurface) {
        self.protocols.kde_decorations.retain(|d| d.object != *decoration && d.object.is_alive());
    }
}

impl FractionalScaleHandler for Kestrel {
    fn new_fractional_scale(&mut self, surface: WlSurface) {
        let scale = self.output.current_scale().fractional_scale();
        with_states(&surface, |states| with_fractional_scale(states, |fs| fs.set_preferred_scale(scale)));
    }
}

impl XdgToplevelIconHandler for Kestrel {
    /// The pixels are copied now: a client may destroy an icon's buffers before the commit that
    /// applies it (Wine does), and they are not read later.
    fn set_icon(&mut self, _toplevel: smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::XdgToplevel, wl_surface: WlSurface) {
        let buffers: Vec<_> = with_states(&wl_surface, |s| s.cached_state.get::<ToplevelIconCachedState>().pending().buffers().iter().map(|(b, _)| b.clone()).collect());
        let icon = own_icon_of(&buffers);
        self.protocols.icon_pending.retain(|(s, _)| s != &wl_surface && s.is_alive());
        self.protocols.icon_pending.push((wl_surface, icon));
    }
}

impl Kestrel {
    /// A toplevel's own icon (xdg-toplevel-icon), taken in when the commit after `set_icon`
    /// applies it: the pixels of one of its buffers, copied at `set_icon`. An icon by name only,
    /// or one with no usable buffer, leaves the window without one.
    pub(crate) fn apply_toplevel_icon(&mut self, surface: &WlSurface) {
        let Some(at) = self.protocols.icon_pending.iter().position(|(s, _)| s == surface) else { return };
        let (_, icon) = self.protocols.icon_pending.swap_remove(at);
        if let Some(i) = self.window_index(surface) {
            let icon = icon.map(std::sync::Arc::new);
            if self.windows[i].own_icon != icon {
                self.windows[i].own_icon = icon;
                self.own_icon_changed(i);
                self.mark_dirty();
            }
        }
    }
}

/// The icon in one of `buffers` (see [`crate::window::pick_own_icon`]); buffers already destroyed
/// or not readable are left out.
fn own_icon_of(buffers: &[smithay::reexports::wayland_server::protocol::wl_buffer::WlBuffer]) -> Option<crate::window::OwnIcon> {
    use smithay::reexports::wayland_server::protocol::wl_shm::Format;
    use smithay::wayland::shm::with_buffer_contents;
    // the sizes of the buffers in a format the icon can be read from
    let usable: Vec<(usize, i32)> = buffers
        .iter()
        .enumerate()
        .filter(|(_, b)| b.is_alive())
        .filter_map(|(i, b)| with_buffer_contents(b, |_, _, d| matches!(d.format, Format::Argb8888 | Format::Xrgb8888).then_some((i, d.width))).ok().flatten())
        .collect();
    let sides: Vec<i32> = usable.iter().map(|u| u.1).collect();
    let k = crate::window::pick_own_icon(&sides)?;
    with_buffer_contents(&buffers[usable[k].0], |ptr, len, d| {
        let off = usize::try_from(d.offset).ok().filter(|o| *o <= len)?;
        let px = unsafe { std::slice::from_raw_parts(ptr.add(off), len - off) };
        crate::window::own_icon_from_shm(px, d.width, d.height, d.stride, d.format == Format::Xrgb8888)
    })
    .ok()
    .flatten()
}

impl WlrLayerShellHandler for Kestrel {
    fn shell_state(&mut self) -> &mut WlrLayerShellState {
        &mut self.protocols.layer_shell
    }
    fn new_layer_surface(&mut self, surface: LayerSurface, _output: Option<WlOutput>, _layer: Layer, namespace: String) {
        // one output: every layer surface goes on it
        let mut map = layer_map_for_output(&self.output);
        if let Err(e) = map.map_layer(&DesktopLayer::new(surface, namespace)) {
            log::warn!("layer surface: {e:?}");
        }
    }
    fn layer_destroyed(&mut self, surface: LayerSurface) {
        let mut map = layer_map_for_output(&self.output);
        let found = map.layers().find(|l| l.layer_surface() == &surface).cloned();
        let before = map.non_exclusive_zone();
        if let Some(l) = found {
            map.unmap_layer(&l);
        }
        let changed = map.non_exclusive_zone() != before;
        drop(map);
        if changed {
            self.relayout_maximized();
        }
        self.layer_focus_sync();
        self.mark_dirty();
    }
    fn new_popup(&mut self, _parent: LayerSurface, popup: smithay::wayland::shell::xdg::PopupSurface) {
        // positioned like any popup once its parent's place is known (see Kestrel::popup_origin)
        self.track_popup(popup);
    }
}

impl smithay::wayland::pointer_constraints::PointerConstraintsHandler for Kestrel {
    // see pointer_lock.rs
    fn new_constraint(&mut self, _surface: &WlSurface, _pointer: &PointerHandle<Self>) {
        self.update_constraint();
    }
    fn remove_constraint(&mut self, _surface: &WlSurface, _pointer: &PointerHandle<Self>, _why: smithay::wayland::pointer_constraints::ConstraintRemove) {
        // smithay reports a constraint the pointer leaves from inside the pointer's motion, with
        // the pointer locked: reading its focus here waited on that lock for ever (the compositor
        // stopped). The update runs once this dispatch is done.
        self.constraint_recheck = true;
    }
    fn cursor_position_hint(&mut self, _surface: &WlSurface, _pointer: &PointerHandle<Self>, _location: Point<f64, Logical>) {}
}

impl KeyboardShortcutsInhibitHandler for Kestrel {
    fn keyboard_shortcuts_inhibit_state(&mut self) -> &mut KeyboardShortcutsInhibitState {
        &mut self.protocols.keyboard_shortcuts_inhibit
    }
    fn new_inhibitor(&mut self, inhibitor: KeyboardShortcutsInhibitor) {
        inhibitor.activate();
    }
}

impl TabletSeatHandler for Kestrel {
    type ToolFocus = WlSurface;
}


impl PrimarySelectionHandler for Kestrel {
    fn primary_selection_state(&mut self) -> &mut PrimarySelectionState {
        &mut self.protocols.primary_selection
    }
}

impl IdleInhibitHandler for Kestrel {
    fn inhibit(&mut self, surface: WlSurface) {
        self.protocols.idle_inhibitors.push(surface);
    }
    fn uninhibit(&mut self, surface: WlSurface) {
        self.protocols.idle_inhibitors.retain(|s| s != &surface);
    }
}

#[allow(dead_code)]
fn _seat_type_check(_s: &Seat<Kestrel>) {}
