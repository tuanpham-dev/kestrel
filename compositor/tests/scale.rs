//! Output scale.
mod common;

use common::TestServer;
use kestrel_compositor::input::InputEvent;
use wayland_client::Proxy;
use wayland_protocols::wp::fractional_scale::v1::client::wp_fractional_scale_manager_v1::WpFractionalScaleManagerV1;

#[test]
fn scale_two_halves_logical_size_and_maps_input() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let fsm: WpFractionalScaleManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let t = c.map_toplevel(200, 100, 0);
    let _fs = fsm.get_fractional_scale(&t.surface, &c.qh, ());
    c.roundtrip();
    t.toplevel.set_maximized();
    c.roundtrip();
    c.follow_configure(&t, (0, 0));
    assert_eq!(c.app.toplevel_sizes.last().map(|s| (s.1, s.2)), Some((1280, 800)));
    srv.run(|k| k.set_scale(2.0));
    c.roundtrip();
    // logical output 640x400: the maximized window is told so
    assert_eq!(c.app.toplevel_sizes.last().map(|s| (s.1, s.2)), Some((640, 400)));
    assert_eq!(c.app.preferred_scales.last(), Some(&240));
    c.follow_configure(&t, (0, 0));
    let scene = srv.last_scene();
    assert_eq!(scene.scale, 2.0);
    assert_eq!((scene.output_size.w, scene.output_size.h), (640, 400));
    // a touch at output pixel (200, 100) lands at logical (100, 50) in the window
    srv.run(|k| k.handle_input(InputEvent::PointerMotion { x: 200.0, y: 100.0, time: 1 }));
    c.roundtrip();
    assert_eq!(c.app.pointer_enter.last().map(|e| (e.0, e.1, e.2)), Some((t.surface.id().protocol_id(), 100.0, 50.0)));
    // steps of 25%, clamped to 1..3
    srv.run(|k| {
        k.set_scale(1.3);
        assert_eq!(k.scale(), 1.25);
        k.set_scale(9.0);
        assert_eq!(k.scale(), 3.0);
    });
}

/// The output's refresh follows the display the desktop window is on (an external monitor
/// at 60 Hz after the tablet's 120 Hz): clients hear the new mode.
#[test]
fn output_refresh_follows_the_display() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    c.roundtrip();
    let first = *c.app.output_modes.last().expect("initial mode");
    srv.run(|k| k.set_refresh(144_000));
    c.roundtrip();
    let now = *c.app.output_modes.last().unwrap();
    assert_eq!((now.0, now.1, now.2), (first.0, first.1, 144_000));
}

/// The output lists only the mode in force: after the display changed size and refresh ten
/// times, a client that binds hears one mode, the current one.
#[test]
fn output_lists_one_mode_after_size_changes() {
    let srv = TestServer::start();
    let sizes = [(800, 1280), (1280, 800), (393, 851), (1280, 800), (1000, 700), (1280, 800), (800, 1280), (900, 900), (1691, 1056)];
    for (w, h) in sizes {
        srv.set_size(w, h);
    }
    let mut bound = srv.connect();
    bound.roundtrip();
    srv.run(|k| k.set_refresh(120_000));
    bound.roundtrip();
    let mut c = srv.connect();
    c.roundtrip();
    assert_eq!(c.app.output_modes, vec![(1691, 1056, 120_000)]);
    assert_eq!(c.app.output_mode_flags, vec![3], "current and preferred");
    // a client bound before the change hears the new mode flagged current and preferred
    assert_eq!(bound.app.output_modes.last(), Some(&(1691, 1056, 120_000)));
    assert_eq!(bound.app.output_mode_flags.last(), Some(&3));
}

/// A client with xdg-output 3 hears wl_output.done twice per output change (libxfce4windowing
/// before 4.20.6 applies a monitor's geometry only on every second done: xfdesktop's background
/// kept the size from the change before); a client without xdg-output hears it once.
#[test]
fn output_change_sends_a_second_done_to_xdg_output_clients() {
    use wayland_protocols::xdg::xdg_output::zv1::client::zxdg_output_manager_v1::ZxdgOutputManagerV1;
    let srv = TestServer::start();
    let mut xfw = srv.connect();
    let mut plain = srv.connect();
    let mgr: ZxdgOutputManagerV1 = xfw.registry.bind(&xfw.qh, 3..=3, ()).unwrap();
    let wo: wayland_client::protocol::wl_output::WlOutput = xfw.registry.bind(&xfw.qh, 4..=4, ()).unwrap();
    let _xo = mgr.get_xdg_output(&wo, &xfw.qh, ());
    xfw.roundtrip();
    plain.roundtrip();
    let id = wo.id().protocol_id();
    let dones = |c: &common::Client, id: u32| c.app.output_dones.iter().filter(|&&d| d == id).count();
    // at bind: one for the wl_output's properties, one after the xdg_output's (unchanged)
    assert_eq!(dones(&xfw, id), 2);
    let plain_id = plain.output.id().protocol_id();
    let (x0, p0) = (dones(&xfw, id), dones(&plain, plain_id));
    let changes: [Box<dyn FnOnce(&mut kestrel_compositor::Kestrel) + Send>; 3] =
        [Box::new(|k| k.set_scale(2.0)), Box::new(|k| k.set_refresh(90_000)), Box::new(|k| k.set_scale(1.0))];
    for (i, f) in changes.into_iter().enumerate() {
        srv.run(f);
        xfw.roundtrip();
        plain.roundtrip();
        assert_eq!(dones(&xfw, id), x0 + 2 * (i + 1), "change {i}: xdg-output client");
        assert_eq!(dones(&plain, plain_id), p0 + i + 1, "change {i}: plain client");
    }
    assert_eq!(xfw.app.xdg_output_sizes.last(), Some(&(1280, 800)));
}
