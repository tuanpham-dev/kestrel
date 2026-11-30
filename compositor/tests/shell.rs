//! Window management.
mod common;

use common::TestServer;
use kestrel_compositor::input::{InputEvent, TouchKind, BTN_LEFT};
use wayland_client::Proxy;
use wayland_protocols::xdg::shell::client::xdg_toplevel::{ResizeEdge, State};
use wayland_protocols_wlr::layer_shell::v1::client::{zwlr_layer_shell_v1, zwlr_layer_surface_v1};

fn send(srv: &TestServer, ev: InputEvent) {
    srv.run(move |k| k.handle_input(ev));
}
fn rect(srv: &TestServer, s: &wayland_client::protocol::wl_surface::WlSurface) -> (i32, i32, i32, i32) {
    let l = srv.last_scene().layers.into_iter().find(|l| l.surface.protocol_id() == s.id().protocol_id()).expect("layer");
    (l.dst.loc.x, l.dst.loc.y, l.dst.size.w, l.dst.size.h)
}
const ACT: u32 = State::Activated as u32;

#[test]
fn new_window_centred_and_activated() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(400, 200, 0);
    assert_eq!(rect(&srv, &t.surface), ((1280 - 400) / 2, (800 - 200) / 2, 400, 200));
    c.roundtrip();
    assert!(c.states_of(&t).contains(&ACT));
}

#[test]
fn drag_moves_window_with_mouse_and_with_touch() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(400, 200, 0);
    let (x, y, _, _) = rect(&srv, &t.surface);
    send(&srv, InputEvent::PointerMotion { x: x as f64 + 10.0, y: y as f64 + 10.0, time: 1 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 2 });
    c.roundtrip();
    t.toplevel._move(&c.seat, c.app.pointer_enter_serial);
    c.roundtrip();
    send(&srv, InputEvent::PointerMotion { x: x as f64 + 110.0, y: y as f64 + 60.0, time: 3 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 4 });
    srv.run(|k| k.render_if_dirty());
    { let r = rect(&srv, &t.surface); assert_eq!((r.0, r.1), (x + 100, y + 50)); }
    // the release ended the move: further motion does not move the window
    send(&srv, InputEvent::PointerMotion { x: x as f64 + 300.0, y: y as f64 + 300.0, time: 5 });
    srv.run(|k| k.render_if_dirty());
    { let r = rect(&srv, &t.surface); assert_eq!((r.0, r.1), (x + 100, y + 50)); }
    // touch: a finger on the title bar
    let (x, y, _, _) = rect(&srv, &t.surface);
    send(&srv, InputEvent::Touch { kind: TouchKind::Down, id: 3, x: x as f64 + 20.0, y: y as f64 + 5.0, time: 6 });
    send(&srv, InputEvent::TouchFrame);
    c.roundtrip();
    t.toplevel._move(&c.seat, 0);
    c.roundtrip();
    send(&srv, InputEvent::Touch { kind: TouchKind::Motion, id: 3, x: x as f64 - 30.0, y: y as f64 + 45.0, time: 7 });
    send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 3, x: 0.0, y: 0.0, time: 8 });
    srv.run(|k| k.render_if_dirty());
    { let r = rect(&srv, &t.surface); assert_eq!((r.0, r.1), (x - 50, y + 40)); }
}

#[test]
fn move_without_a_held_button_is_ignored() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(400, 200, 0);
    let before = rect(&srv, &t.surface);
    t.toplevel._move(&c.seat, 0);
    c.roundtrip();
    send(&srv, InputEvent::PointerMotion { x: 900.0, y: 700.0, time: 1 });
    srv.run(|k| k.render_if_dirty());
    assert_eq!(rect(&srv, &t.surface), before);
}

#[test]
fn resize_from_left_edge_keeps_right_edge() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(400, 200, 0);
    let (x, y, w, _) = rect(&srv, &t.surface);
    send(&srv, InputEvent::PointerMotion { x: x as f64 + 1.0, y: y as f64 + 100.0, time: 1 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 2 });
    c.roundtrip();
    t.toplevel.resize(&c.seat, c.app.pointer_enter_serial, ResizeEdge::Left);
    c.roundtrip();
    send(&srv, InputEvent::PointerMotion { x: x as f64 - 99.0, y: y as f64 + 100.0, time: 3 });
    c.roundtrip();
    assert_eq!(c.app.toplevel_sizes.last().map(|s| (s.1, s.2)), Some((500, 200)));
    assert!(c.states_of(&t).contains(&(State::Resizing as u32)));
    c.follow_configure(&t, (400, 200));
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 4 });
    c.roundtrip();
    let (nx, _, nw, _) = rect(&srv, &t.surface);
    assert_eq!(nw, 500);
    assert_eq!(nx + nw, x + w, "right edge stays");
    assert!(!c.states_of(&t).contains(&(State::Resizing as u32)));
}

#[test]
fn maximize_fills_usable_area_and_restores() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let shell: zwlr_layer_shell_v1::ZwlrLayerShellV1 = c.registry.bind(&c.qh, 1..=4, ()).unwrap();
    let ps = c.compositor.create_surface(&c.qh, ());
    let layer = shell.get_layer_surface(&ps, None, zwlr_layer_shell_v1::Layer::Top, "panel".into(), &c.qh, ());
    layer.set_anchor(zwlr_layer_surface_v1::Anchor::Top | zwlr_layer_surface_v1::Anchor::Left | zwlr_layer_surface_v1::Anchor::Right);
    layer.set_size(0, 30);
    layer.set_exclusive_zone(30);
    ps.commit();
    c.roundtrip();
    layer.ack_configure(c.app.layer_configures.last().unwrap().0);
    let b = c.buffer(1280, 30, 0);
    ps.attach(Some(&b), 0, 0);
    ps.commit();
    c.roundtrip();
    let t = c.map_toplevel(400, 200, 0);
    let before = rect(&srv, &t.surface);
    t.toplevel.set_maximized();
    c.roundtrip();
    assert_eq!(c.app.toplevel_sizes.last().map(|s| (s.1, s.2)), Some((1280, 770)));
    assert!(c.states_of(&t).contains(&(State::Maximized as u32)));
    c.follow_configure(&t, (0, 0));
    assert_eq!(rect(&srv, &t.surface), (0, 30, 1280, 770));
    t.toplevel.unset_maximized();
    c.roundtrip();
    c.follow_configure(&t, (0, 0));
    assert_eq!(rect(&srv, &t.surface), before);
}

#[test]
fn fullscreen_covers_panel() {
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
    let t = c.map_toplevel(400, 200, 0);
    t.toplevel.set_fullscreen(None);
    c.roundtrip();
    c.follow_configure(&t, (0, 0));
    let scene = srv.last_scene();
    assert_eq!(scene.layers.last().unwrap().surface.protocol_id(), t.surface.id().protocol_id(), "fullscreen above the panel");
    assert_eq!(rect(&srv, &t.surface), (0, 0, 1280, 800));
}

#[test]
fn minimize_hides_and_moves_focus() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let a = c.map_toplevel(200, 200, 0);
    let b = c.map_toplevel(200, 200, 0);
    b.toplevel.set_minimized();
    a.surface.commit();
    c.roundtrip();
    let scene = srv.last_scene();
    assert!(scene.layers.iter().all(|l| l.surface.protocol_id() != b.surface.id().protocol_id()));
    assert_eq!(c.app.keyboard_enter.last(), Some(&a.surface.id().protocol_id()));
}

#[test]
fn alt_tab_cycles_and_alt_f4_closes() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let a = c.map_toplevel(200, 200, 0);
    let b = c.map_toplevel(200, 200, 0);
    assert_eq!(c.app.keyboard_enter.last(), Some(&b.surface.id().protocol_id()));
    // Alt (56) + Tab (15)
    send(&srv, InputEvent::Key { code: 56, pressed: true, time: 1 });
    send(&srv, InputEvent::Key { code: 15, pressed: true, time: 2 });
    send(&srv, InputEvent::Key { code: 15, pressed: false, time: 3 });
    // the window switcher picks a when Alt is let go
    send(&srv, InputEvent::Key { code: 56, pressed: false, time: 3 });
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&a.surface.id().protocol_id()));
    assert!(!c.app.keys.contains(&(15, true)), "the shortcut is not sent to the client");
    // Alt + F4 (62)
    send(&srv, InputEvent::Key { code: 56, pressed: true, time: 4 });
    send(&srv, InputEvent::Key { code: 62, pressed: true, time: 4 });
    send(&srv, InputEvent::Key { code: 62, pressed: false, time: 5 });
    send(&srv, InputEvent::Key { code: 56, pressed: false, time: 6 });
    c.roundtrip();
    assert_eq!(c.app.closes, vec![a.toplevel.id().protocol_id()]);
    // focus moved: a deactivated, b... a was focused, b is not activated
    assert!(c.states_of(&a).contains(&ACT));
    assert!(!c.states_of(&b).contains(&ACT));
}

#[test]
fn mouse_drag_works_after_a_touch() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(400, 200, 0);
    let (x, y, _, _) = rect(&srv, &t.surface);
    // a tap first (leaves touch state behind before the fix)
    send(&srv, InputEvent::Touch { kind: TouchKind::Down, id: 7, x: x as f64 + 50.0, y: y as f64 + 50.0, time: 1 });
    send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 7, x: 0.0, y: 0.0, time: 2 });
    send(&srv, InputEvent::TouchFrame);
    // then a mouse drag of the title bar
    send(&srv, InputEvent::PointerMotion { x: x as f64 + 10.0, y: y as f64 + 10.0, time: 3 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 4 });
    c.roundtrip();
    t.toplevel._move(&c.seat, c.app.pointer_enter_serial);
    c.roundtrip();
    send(&srv, InputEvent::PointerMotion { x: x as f64 + 70.0, y: y as f64 + 40.0, time: 5 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 6 });
    srv.run(|k| k.render_if_dirty());
    let r = rect(&srv, &t.surface);
    assert_eq!((r.0, r.1), (x + 60, y + 30));
    // and the pointer is live again for the client afterwards
    let before = c.app.pointer_motion.len();
    send(&srv, InputEvent::PointerMotion { x: x as f64 + 75.0, y: y as f64 + 45.0, time: 7 });
    c.roundtrip();
    assert!(c.app.pointer_motion.len() > before);
}

#[test]
fn maximized_then_fullscreen_then_back_is_maximized() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(400, 200, 0);
    let normal = rect(&srv, &t.surface);
    t.toplevel.set_maximized();
    c.roundtrip();
    c.follow_configure(&t, (0, 0));
    t.toplevel.set_fullscreen(None);
    c.roundtrip();
    c.follow_configure(&t, (0, 0));
    assert_eq!(rect(&srv, &t.surface), (0, 0, 1280, 800));
    t.toplevel.unset_fullscreen();
    c.roundtrip();
    c.follow_configure(&t, (0, 0));
    assert_eq!(rect(&srv, &t.surface), (0, 0, 1280, 800), "maximized again (no panel: whole output)");
    assert!(c.states_of(&t).contains(&(State::Maximized as u32)));
    t.toplevel.unset_maximized();
    c.roundtrip();
    c.follow_configure(&t, (0, 0));
    assert_eq!(rect(&srv, &t.surface), normal);
}

#[test]
fn nested_desktop_window_fills_the_output() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_nested(true));
    // KWin's window, the first toplevel
    let t = c.map_toplevel(1400, 900, 0);
    c.roundtrip();
    c.follow_configure(&t, (0, 0));
    assert_eq!(rect(&srv, &t.surface), (0, 0, 1280, 800));
    assert!(c.states_of(&t).contains(&(State::Fullscreen as u32)));
    // an app that reached Kestrel itself floats above it, not covering it
    let stray = c.map_toplevel(300, 200, 0);
    c.roundtrip();
    assert!(!c.states_of(&stray).contains(&(State::Fullscreen as u32)));
    assert_eq!((rect(&srv, &stray.surface).2, rect(&srv, &stray.surface).3), (300, 200));
}

#[test]
fn touch_shell_opens_main_windows_maximized() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_touch(true));
    let t = c.map_toplevel(300, 200, 0);
    c.roundtrip();
    c.follow_configure(&t, (0, 0));
    assert!(c.states_of(&t).contains(&(State::Maximized as u32)));
    assert_eq!(rect(&srv, &t.surface), (0, 0, 1280, 800));
}

#[test]
fn touch_shell_windows_follow_the_bars_and_keep_them_in_reach() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_touch(true));
    // an app maximized before the shell's bar is up
    let t = c.map_toplevel(300, 200, 0);
    c.roundtrip();
    c.follow_configure(&t, (0, 0));
    assert_eq!(rect(&srv, &t.surface), (0, 0, 1280, 800));
    let shell: zwlr_layer_shell_v1::ZwlrLayerShellV1 = c.registry.bind(&c.qh, 1..=4, ()).unwrap();
    let ps = c.compositor.create_surface(&c.qh, ());
    let layer = shell.get_layer_surface(&ps, None, zwlr_layer_shell_v1::Layer::Top, "bar".into(), &c.qh, ());
    layer.set_anchor(zwlr_layer_surface_v1::Anchor::Bottom | zwlr_layer_surface_v1::Anchor::Left | zwlr_layer_surface_v1::Anchor::Right);
    layer.set_size(0, 56);
    layer.set_exclusive_zone(56);
    ps.commit();
    c.roundtrip();
    layer.ack_configure(c.app.layer_configures.last().unwrap().0);
    let b = c.buffer(1280, 56, 0);
    ps.attach(Some(&b), 0, 0);
    ps.commit();
    c.roundtrip();
    // the bar arrived: the window gives it room
    c.follow_configure(&t, (0, 0));
    assert_eq!(rect(&srv, &t.surface), (0, 0, 1280, 744));
    // fullscreen keeps the bar, and a main window does not unmaximize
    t.toplevel.set_fullscreen(None);
    c.roundtrip();
    c.follow_configure(&t, (0, 0));
    assert_eq!(rect(&srv, &t.surface), (0, 0, 1280, 744));
    t.toplevel.unset_fullscreen();
    t.toplevel.unset_maximized();
    c.roundtrip();
    c.follow_configure(&t, (0, 0));
    assert!(c.states_of(&t).contains(&(State::Maximized as u32)));
    assert_eq!(rect(&srv, &t.surface), (0, 0, 1280, 744));
}

#[test]
fn nested_mode_fills_a_window_already_there() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let before = c.map_toplevel(300, 200, 0);
    srv.run(|k| k.set_nested(true));
    c.roundtrip();
    c.follow_configure(&before, (0, 0));
    assert_eq!(rect(&srv, &before.surface), (0, 0, 1280, 800));
}

#[test]
fn nested_desktop_picture_covers_the_output_whatever_its_buffer_scale() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_nested(true));
    let t = c.map_toplevel(1400, 900, 0);
    c.roundtrip();
    // KWin at a fractional scale: the picture labelled with a whole-number scale, so its
    // logical size is short of the window's (here half of it)
    let serial = c.last_configure(&t.xdg).unwrap();
    t.xdg.ack_configure(serial);
    let b = c.buffer(1280, 800, 0);
    t.surface.set_buffer_scale(2);
    t.surface.attach(Some(&b), 0, 0);
    t.surface.commit();
    c.roundtrip();
    assert_eq!(rect(&srv, &t.surface), (0, 0, 1280, 800));
}
