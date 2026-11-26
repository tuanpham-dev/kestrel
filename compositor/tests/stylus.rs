//! The S Pen as a tablet-v2 tool, and as a mouse for clients without tablet support.
mod common;

use common::TestServer;
use kestrel_compositor::tablet::Stylus;
use wayland_protocols::wp::tablet::zv2::client::zwp_tablet_manager_v2::ZwpTabletManagerV2;

fn pen(x: f64, y: f64, near: bool, touching: bool, pressure: f64, time: u32) -> Stylus {
    Stylus { x, y, pressure, tilt_x: 30.0, tilt_y: -10.0, near, touching, button: false, eraser: false, time }
}

#[test]
fn pen_strokes_reach_a_tablet_client_with_pressure_and_tilt() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let tm: ZwpTabletManagerV2 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let _ts = tm.get_tablet_seat(&c.seat, &c.qh, ());
    c.roundtrip();
    let _t = c.map_toplevel(300, 200, 0x00ff0000);
    let l = srv.last_scene().layers[0].dst;
    let (x, y) = ((l.loc.x + 50) as f64, (l.loc.y + 50) as f64);
    srv.run(move |k| k.handle_stylus(0, pen(x, y, true, false, 0.0, 1)));
    c.roundtrip();
    srv.run(move |k| k.handle_stylus(0, pen(x + 5.0, y, true, true, 0.5, 2)));
    srv.run(move |k| k.handle_stylus(0, pen(x + 10.0, y, true, false, 0.0, 3)));
    srv.run(move |k| k.handle_stylus(0, pen(x + 10.0, y, false, false, 0.0, 4)));
    c.roundtrip();
    let ev = &c.app.tablet_events;
    for want in ["in", "down", "up", "out"] {
        assert!(ev.iter().any(|e| e == want), "{want} in {ev:?}");
    }
    assert!(ev.iter().any(|e| e == "pressure 32767"), "half pressure: {ev:?}");
    assert!(ev.iter().any(|e| e == "tilt 30 -10"), "{ev:?}");
    assert!(c.app.buttons.is_empty(), "no pointer buttons for a tablet client");
}

#[test]
fn pen_is_a_mouse_for_clients_without_tablet_support() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = c.map_toplevel(300, 200, 0x00ff0000);
    let l = srv.last_scene().layers[0].dst;
    let (x, y) = ((l.loc.x + 50) as f64, (l.loc.y + 50) as f64);
    srv.run(move |k| k.handle_stylus(0, pen(x, y, true, false, 0.0, 1)));
    srv.run(move |k| k.handle_stylus(0, pen(x, y, true, true, 0.7, 2)));
    srv.run(move |k| k.handle_stylus(0, pen(x, y, true, false, 0.0, 3)));
    c.roundtrip();
    assert_eq!(c.app.buttons, vec![(0x110, true), (0x110, false)]);
}
