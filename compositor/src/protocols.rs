//! Protocols Smithay provides, wired to the compositor state.
//!
//! Policy kept simple until the parts that own it land: decorations are server-side in per-app
//! windows (Android draws the frame, so the app's own title bar and shadow would be a second
//! frame); on the one-window desktop a client keeps its own frame unless it asks for a
//! server-side one (or is Chromium), and then Kestrel draws a bar (deco.rs); keyboard shortcut
//! inhibitors are granted, activation requests younger than 10 s raise and focus, fractional
//! scale is 1, text input is wired to the on-screen keyboard (ime.rs).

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
    /// KDE decoration objects, told the mode again when per-app mode changes.
    pub kde_decorations: Vec<OrgKdeKwinServerDecoration>,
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
                self.raise(&surface);
                self.focus(Some(&surface));
                // its own Android window comes to the front
                let id = self.windows[i].id;
                // at most once a second per window: a client minting its own tokens cannot keep
                // reordering Android's tasks
                let now = std::time::Instant::now();
                let recent = self.last_activate.get(&id).map(|t| now.duration_since(*t).as_millis() < 1000).unwrap_or(false);
                if self.per_app && self.opened.contains(&id) && !recent {
                    self.last_activate.insert(id, now);
                    self.with_backend(|b| b.window_event(crate::backend::WindowEvent::Activate { id }));
                }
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
        self.protocols.kde_decorations.retain(|d| d.is_alive());
        for d in &self.protocols.kde_decorations {
            d.mode(kde);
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

impl KdeDecorationHandler for Kestrel {
    fn kde_decoration_state(&self) -> &KdeDecorationState {
        &self.protocols.kde_decoration
    }
    fn new_decoration(&mut self, _surface: &WlSurface, decoration: &OrgKdeKwinServerDecoration) {
        self.protocols.kde_decorations.retain(|d| d.is_alive());
        self.protocols.kde_decorations.push(decoration.clone());
    }
    /// The compositor's policy wins; the client is told it (no reply to a matching request, so
    /// there is no loop).
    fn request_mode(&mut self, _surface: &WlSurface, decoration: &OrgKdeKwinServerDecoration, mode: WEnum<KdeDecoMode>) {
        let want = if self.per_app { KdeDecoMode::Server } else { KdeDecoMode::Client };
        if mode != WEnum::Value(want) {
            decoration.mode(want);
        }
    }
    fn release(&mut self, decoration: &OrgKdeKwinServerDecoration, _surface: &WlSurface) {
        self.protocols.kde_decorations.retain(|d| d != decoration && d.is_alive());
    }
}

impl FractionalScaleHandler for Kestrel {
    fn new_fractional_scale(&mut self, surface: WlSurface) {
        let scale = self.output.current_scale().fractional_scale();
        with_states(&surface, |states| with_fractional_scale(states, |fs| fs.set_preferred_scale(scale)));
    }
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
        self.update_constraint();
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
