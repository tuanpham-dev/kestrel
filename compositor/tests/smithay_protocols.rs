//! Every protocol Smithay provides is advertised and does its round trip.
mod common;

use common::TestServer;
use wayland_client::Proxy;
use wayland_protocols::{
    wp::{
        cursor_shape::v1::client::wp_cursor_shape_manager_v1::WpCursorShapeManagerV1,
        fractional_scale::v1::client::wp_fractional_scale_manager_v1::WpFractionalScaleManagerV1,
        idle_inhibit::zv1::client::zwp_idle_inhibit_manager_v1::ZwpIdleInhibitManagerV1,
        keyboard_shortcuts_inhibit::zv1::client::zwp_keyboard_shortcuts_inhibit_manager_v1::ZwpKeyboardShortcutsInhibitManagerV1,
        pointer_constraints::zv1::client::{zwp_pointer_constraints_v1, zwp_pointer_constraints_v1::ZwpPointerConstraintsV1},
        pointer_gestures::zv1::client::zwp_pointer_gestures_v1::ZwpPointerGesturesV1,
        presentation_time::client::wp_presentation::WpPresentation,
        primary_selection::zv1::client::zwp_primary_selection_device_manager_v1::ZwpPrimarySelectionDeviceManagerV1,
        relative_pointer::zv1::client::zwp_relative_pointer_manager_v1::ZwpRelativePointerManagerV1,
        single_pixel_buffer::v1::client::wp_single_pixel_buffer_manager_v1::WpSinglePixelBufferManagerV1,
        tablet::zv2::client::zwp_tablet_manager_v2::ZwpTabletManagerV2,
        text_input::zv3::client::zwp_text_input_manager_v3::ZwpTextInputManagerV3,
    },
    xdg::{
        activation::v1::client::xdg_activation_v1::XdgActivationV1,
        decoration::zv1::client::{zxdg_decoration_manager_v1::ZxdgDecorationManagerV1, zxdg_toplevel_decoration_v1},
    },
};
use wayland_protocols_wlr::layer_shell::v1::client::{zwlr_layer_shell_v1, zwlr_layer_surface_v1};

#[test]
fn smithay_globals_advertised() {
    let srv = TestServer::start();
    let c = srv.connect();
    for g in [
        "xdg_activation_v1",
        "zxdg_decoration_manager_v1",
        "org_kde_kwin_server_decoration_manager",
        "wp_fractional_scale_manager_v1",
        "wp_cursor_shape_manager_v1",
        "zwlr_layer_shell_v1",
        "zwp_pointer_constraints_v1",
        "zwp_relative_pointer_manager_v1",
        "zwp_pointer_gestures_v1",
        "zwp_keyboard_shortcuts_inhibit_manager_v1",
        "zwp_tablet_manager_v2",
        "zwp_primary_selection_device_manager_v1",
        "zwp_idle_inhibit_manager_v1",
        "zwp_text_input_manager_v3",
        "wp_presentation",
        "wp_single_pixel_buffer_manager_v1",
    ] {
        assert!(c.globals.iter().any(|x| x == g), "missing {g}");
    }
}

#[test]
fn decorations_follow_the_request() {
    // a client asking for server-side gets Kestrel's title bar (deco.rs); one asking for client-side keeps its own
    let srv = TestServer::start();
    let mut c = srv.connect();
    let m: ZxdgDecorationManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let surface = c.compositor.create_surface(&c.qh, ());
    let xdg = c.wm.get_xdg_surface(&surface, &c.qh, ());
    let top = xdg.get_toplevel(&c.qh, ());
    let deco = m.get_toplevel_decoration(&top, &c.qh, ());
    deco.set_mode(zxdg_toplevel_decoration_v1::Mode::ClientSide);
    surface.commit();
    c.roundtrip();
    assert_eq!(c.app.decoration_modes.last(), Some(&u32::from(zxdg_toplevel_decoration_v1::Mode::ClientSide)));
    deco.set_mode(zxdg_toplevel_decoration_v1::Mode::ServerSide);
    c.roundtrip();
    assert_eq!(c.app.decoration_modes.last(), Some(&u32::from(zxdg_toplevel_decoration_v1::Mode::ServerSide)));
}

#[test]
fn decorations_server_side_requested_first() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let m: ZxdgDecorationManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let surface = c.compositor.create_surface(&c.qh, ());
    let xdg = c.wm.get_xdg_surface(&surface, &c.qh, ());
    let top = xdg.get_toplevel(&c.qh, ());
    let deco = m.get_toplevel_decoration(&top, &c.qh, ());
    deco.set_mode(zxdg_toplevel_decoration_v1::Mode::ServerSide);
    surface.commit();
    c.roundtrip();
    assert_eq!(c.app.decoration_modes.last(), Some(&u32::from(zxdg_toplevel_decoration_v1::Mode::ServerSide)));
}

#[test]
fn fractional_scale_preferred() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let m: WpFractionalScaleManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let t = c.map_toplevel(50, 50, 0);
    let _fs = m.get_fractional_scale(&t.surface, &c.qh, ());
    c.roundtrip();
    assert_eq!(c.app.preferred_scales.last(), Some(&120)); // scale 1.0 in 1/120 units
}

#[test]
fn panel_layer_reserves_space_and_stays_on_top() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let shell: zwlr_layer_shell_v1::ZwlrLayerShellV1 = c.registry.bind(&c.qh, 1..=4, ()).unwrap();
    let ps = c.compositor.create_surface(&c.qh, ());
    let layer = shell.get_layer_surface(&ps, None, zwlr_layer_shell_v1::Layer::Top, "panel".into(), &c.qh, ());
    layer.set_anchor(zwlr_layer_surface_v1::Anchor::Top | zwlr_layer_surface_v1::Anchor::Left | zwlr_layer_surface_v1::Anchor::Right);
    layer.set_size(0, 40);
    layer.set_exclusive_zone(40);
    ps.commit();
    c.roundtrip();
    let (serial, w, h) = *c.app.layer_configures.last().expect("layer configure");
    assert_eq!((w, h), (1280, 40));
    layer.ack_configure(serial);
    let b = c.buffer(1280, 40, 0xff336699);
    ps.attach(Some(&b), 0, 0);
    ps.commit();
    c.roundtrip();
    // a window mapped afterwards is placed below the panel, and the panel draws over it
    let t = c.map_toplevel(300, 200, 0xff);
    let scene = srv.last_scene();
    assert_eq!(scene.layers.len(), 2, "{scene:?}");
    assert_eq!(scene.layers[0].surface.protocol_id(), t.surface.id().protocol_id());
    assert_eq!(scene.layers[1].surface.protocol_id(), ps.id().protocol_id());
    assert_eq!((scene.layers[1].dst.loc.x, scene.layers[1].dst.loc.y), (0, 0));
    assert!(scene.layers[0].dst.loc.y >= 40, "{:?}", scene.layers[0].dst);
    srv.run(|k| assert_eq!(k.usable_area().loc.y, 40));
}

#[test]
fn presentation_feedback_presented() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let p: WpPresentation = c.registry.bind(&c.qh, 1..=2, ()).unwrap();
    let t = c.map_toplevel(50, 50, 0);
    let _fb = p.feedback(&t.surface, &c.qh, ());
    let b = c.buffer(50, 50, 1);
    t.surface.attach(Some(&b), 0, 0);
    t.surface.commit();
    c.roundtrip();
    c.roundtrip();
    assert_eq!((c.app.presented, c.app.discarded), (1, 0));
}

#[test]
fn shortcuts_inhibitor_granted_and_idle_inhibitor_tracked() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let ki: ZwpKeyboardShortcutsInhibitManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let ii: ZwpIdleInhibitManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let t = c.map_toplevel(50, 50, 0);
    let _k = ki.inhibit_shortcuts(&t.surface, &c.seat, &c.qh, ());
    let inh = ii.create_inhibitor(&t.surface, &c.qh, ());
    c.roundtrip();
    assert_eq!(c.app.inhibitor_active, 1);
    srv.run(|k| assert_eq!(k.protocols.idle_inhibitors.len(), 1));
    inh.destroy();
    c.roundtrip();
    srv.run(|k| assert_eq!(k.protocols.idle_inhibitors.len(), 0));
}

#[test]
fn activation_raises_window() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let act: XdgActivationV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let a = c.map_toplevel(100, 100, 1);
    let _b = c.map_toplevel(100, 100, 2);
    assert_eq!(srv.last_scene().layers.last().unwrap().surface.protocol_id(), _b.surface.id().protocol_id());
    let tok = act.get_activation_token(&c.qh, ());
    tok.commit();
    c.roundtrip();
    let token = c.app.activation_tokens.last().cloned().expect("token");
    act.activate(token, &a.surface);
    a.surface.commit(); // something to present
    c.roundtrip();
    assert_eq!(srv.last_scene().layers.last().unwrap().surface.protocol_id(), a.surface.id().protocol_id());
}

/// In app windows (DeX) the window that asked comes to the front, not one that was open above it.
#[test]
fn activation_in_app_windows_brings_that_window_forward() {
    use kestrel_compositor::backend::WindowEvent;
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let act: XdgActivationV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let a = c.map_toplevel(100, 100, 1);
    let _b = c.map_toplevel(100, 100, 2);
    let _c = c.map_toplevel(100, 100, 3);
    c.roundtrip();
    let first = srv.window_events().iter().find_map(|e| if let WindowEvent::Open { id, .. } = e { Some(*id) } else { None }).unwrap();
    let tok = act.get_activation_token(&c.qh, ());
    tok.commit();
    c.roundtrip();
    let token = c.app.activation_tokens.last().cloned().expect("token");
    act.activate(token, &a.surface);
    c.roundtrip();
    let forward: Vec<_> = srv.window_events().iter().filter(|e| matches!(e, WindowEvent::Activate { .. })).cloned().collect();
    assert_eq!(forward, vec![WindowEvent::Activate { id: first }]);
}

#[test]
fn input_protocol_objects_round_trip() {
    // pointer-constraints, relative-pointer, gestures, tablet, cursor-shape, text-input v3,
    // primary selection and single-pixel buffers: objects create without protocol errors
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(50, 50, 0);
    let pointer = c.pointer.clone();
    let pc: ZwpPointerConstraintsV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    pc.lock_pointer(&t.surface, &pointer, None, zwp_pointer_constraints_v1::Lifetime::Persistent, &c.qh, ());
    let rp: ZwpRelativePointerManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    rp.get_relative_pointer(&pointer, &c.qh, ());
    let pg: ZwpPointerGesturesV1 = c.registry.bind(&c.qh, 1..=3, ()).unwrap();
    pg.get_swipe_gesture(&pointer, &c.qh, ());
    pg.get_pinch_gesture(&pointer, &c.qh, ());
    pg.get_hold_gesture(&pointer, &c.qh, ());
    let tm: ZwpTabletManagerV2 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    tm.get_tablet_seat(&c.seat, &c.qh, ());
    let cs: WpCursorShapeManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    cs.get_pointer(&pointer, &c.qh, ());
    let ti: ZwpTextInputManagerV3 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let input = ti.get_text_input(&c.seat, &c.qh, ());
    input.enable();
    input.commit();
    let ps: ZwpPrimarySelectionDeviceManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let dev = ps.get_device(&c.seat, &c.qh, ());
    let src = ps.create_source(&c.qh, ());
    src.offer("text/plain".into());
    dev.set_selection(Some(&src), 0);
    let sp: WpSinglePixelBufferManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let px = sp.create_u32_rgba_buffer(u32::MAX, 0, 0, u32::MAX, &c.qh, ());
    let s2 = c.compositor.create_surface(&c.qh, ());
    let sub = c.subcompositor.get_subsurface(&s2, &t.surface, &c.qh, ());
    sub.set_desync();
    s2.attach(Some(&px), 0, 0);
    s2.commit();
    c.roundtrip();
    c.roundtrip();
    assert!(c.conn.protocol_error().is_none(), "{:?}", c.conn.protocol_error());
}

#[test]
fn layer_popup_shown_once_and_released_once() {
    use wayland_protocols::xdg::shell::client::xdg_positioner;
    let srv = TestServer::start();
    let mut c = srv.connect();
    let shell: zwlr_layer_shell_v1::ZwlrLayerShellV1 = c.registry.bind(&c.qh, 1..=4, ()).unwrap();
    let ps = c.compositor.create_surface(&c.qh, ());
    let layer = shell.get_layer_surface(&ps, None, zwlr_layer_shell_v1::Layer::Top, "panel".into(), &c.qh, ());
    layer.set_anchor(zwlr_layer_surface_v1::Anchor::Top | zwlr_layer_surface_v1::Anchor::Left | zwlr_layer_surface_v1::Anchor::Right);
    layer.set_size(0, 30);
    ps.commit();
    c.roundtrip();
    layer.ack_configure(c.app.layer_configures.last().unwrap().0);
    let b = c.buffer(1280, 30, 0);
    ps.attach(Some(&b), 0, 0);
    ps.commit();
    c.roundtrip();
    // a menu: xdg popup with no parent, then given to the layer surface (as GTK does)
    let pos = c.wm.create_positioner(&c.qh, ());
    pos.set_size(100, 200);
    pos.set_anchor_rect(0, 0, 50, 30);
    pos.set_anchor(xdg_positioner::Anchor::BottomLeft);
    pos.set_gravity(xdg_positioner::Gravity::BottomRight);
    let ms = c.compositor.create_surface(&c.qh, ());
    let mx = c.wm.get_xdg_surface(&ms, &c.qh, ());
    let popup = mx.get_popup(None, &pos, &c.qh, ());
    layer.get_popup(&popup);
    ms.commit();
    c.roundtrip();
    mx.ack_configure(c.last_configure(&mx).unwrap());
    let mb = c.buffer(100, 200, 0xff);
    ms.attach(Some(&mb), 0, 0);
    ms.commit();
    c.roundtrip();
    let scene = srv.last_scene();
    let n = scene.layers.iter().filter(|l| l.surface.protocol_id() == ms.id().protocol_id()).count();
    assert_eq!(n, 1, "menu shown once: {scene:?}");
    let m = scene.layers.iter().find(|l| l.surface.protocol_id() == ms.id().protocol_id()).unwrap();
    assert_eq!((m.dst.loc.x, m.dst.loc.y), (0, 30), "placed under the panel");
    // a new frame for the menu: the old buffer is released exactly once
    let mb2 = c.buffer(100, 200, 0xfe);
    ms.attach(Some(&mb2), 0, 0);
    ms.commit();
    c.roundtrip();
    c.roundtrip();
    let releases = c.app.released.iter().filter(|id| **id == mb.id().protocol_id()).count();
    assert_eq!(releases, 1);
}

/// With a backend that reports when scenes reach the display, feedback waits for that
/// report; a scene replaced before it was shown gets `discarded`.
#[test]
fn presentation_feedback_waits_for_the_display() {
    let srv = TestServer::start();
    srv.record.lock().unwrap().reports_presentation = true;
    let mut c = srv.connect();
    let p: WpPresentation = c.registry.bind(&c.qh, 1..=2, ()).unwrap();
    let t = c.map_toplevel(50, 50, 0);
    let frame = |c: &mut common::Client, color| {
        let _fb = p.feedback(&t.surface, &c.qh, ());
        let b = c.buffer(50, 50, color);
        t.surface.attach(Some(&b), 0, 0);
        t.surface.damage(0, 0, 50, 50);
        t.surface.commit();
        c.roundtrip();
        c.roundtrip();
        srv.record.lock().unwrap().presents
    };
    let first = frame(&mut c, 1);
    let second = frame(&mut c, 2);
    assert!(second > first, "two scenes");
    assert_eq!((c.app.presented, c.app.discarded), (0, 0), "nothing before the display reports");
    // the display showed the second scene only: the first frame's feedback is discarded
    srv.record.lock().unwrap().presented.push((second, Some(std::time::Duration::from_millis(12345))));
    srv.run(|k| k.dispatch_backend());
    c.roundtrip();
    assert_eq!((c.app.presented, c.app.discarded), (1, 1));
}
