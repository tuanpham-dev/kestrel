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

/// The Touch shell in app windows (DeX): each app gets its own Android window, not maximized by the
/// shell's rule (one the shell had maximized opens where its app's window was last, at its own size
/// for a new one); back in one window, main windows fill the area again and a dialog keeps its size.
#[test]
fn touch_shell_apps_get_their_own_windows_and_fill_the_shell_again_after() {
    use kestrel_compositor::backend::WindowEvent;
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_touch(true));
    // open in the shell: maximized there
    let old = c.map_toplevel(300, 200, 0);
    c.roundtrip();
    c.follow_configure(&old, (300, 200));
    assert!(c.states_of(&old).contains(&(State::Maximized as u32)));
    // DeX on
    srv.run(|k| k.set_per_app(true));
    c.roundtrip();
    let opened = |srv: &TestServer| -> Vec<(u32, (i32, i32))> {
        srv.window_events().iter().filter_map(|e| if let WindowEvent::Open { id, size, .. } = e { Some((*id, *size)) } else { None }).collect()
    };
    let maximized = |srv: &TestServer| srv.window_events().iter().any(|e| matches!(e, WindowEvent::Maximize { on: true, .. }));
    assert_eq!(opened(&srv).len(), 1, "the open app gets its own Android window");
    assert!(!maximized(&srv), "not maximized there by the shell's rule");
    // a new app: its own window at its own size
    let t = c.map_toplevel(300, 200, 0);
    c.roundtrip();
    let o = opened(&srv);
    assert_eq!(o.len(), 2);
    assert_eq!(o[1].1, (300, 200), "at its own size");
    assert!(!maximized(&srv));
    assert!(!c.states_of(&t).contains(&(State::Maximized as u32)));
    for (id, _) in o {
        srv.run(move |k| k.app_window_size(id, (500, 400)));
    }
    c.roundtrip();
    assert!(!c.states_of(&old).contains(&(State::Maximized as u32)), "told it is no longer maximized");
    c.follow_configure(&old, (300, 200));
    c.follow_configure(&t, (300, 200));
    let d = c.map_toplevel_with(200, 100, 0, |x| { x.set_min_size(200, 100); x.set_max_size(200, 100); });
    c.roundtrip();
    // the desktop window (the shell's Home) takes the focus from the apps, then DeX goes off
    srv.run(|k| k.app_window_focus(0));
    c.roundtrip();
    assert!(!c.states_of(&d).contains(&ACT));
    srv.run(|k| k.set_per_app(false));
    c.roundtrip();
    for w in [&old, &t] {
        c.follow_configure(w, (300, 200));
        assert!(c.states_of(w).contains(&(State::Maximized as u32)));
        assert_eq!(rect(&srv, &w.surface), (0, 0, 1280, 800), "a main window fills the area");
    }
    c.follow_configure(&d, (200, 100));
    assert!(!c.states_of(&d).contains(&(State::Maximized as u32)));
    assert_eq!((rect(&srv, &d.surface).2, rect(&srv, &d.surface).3), (200, 100), "a fixed-size window keeps its size");
    // the top window has the focus again: the shell shows it as the app in front
    assert!(c.states_of(&d).contains(&ACT), "the top window is activated");
}

/// A dialog that cannot be resized is centred in the area, not left at its top-left: when its size
/// hints are there before the first commit, and when they come after it (GTK 3).
#[test]
fn touch_shell_centres_a_fixed_dialog() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_touch(true));
    // hints first
    let d = c.map_toplevel_with(400, 200, 0, |t| { t.set_min_size(400, 200); t.set_max_size(400, 200); });
    c.roundtrip();
    assert!(!c.states_of(&d).contains(&(State::Maximized as u32)));
    assert_eq!(rect(&srv, &d.surface), (440, 300, 400, 200));
    // hints after the first commit: first maximized by the rule, then let go and centred
    let surface = c.compositor.create_surface(&c.qh, ());
    let xdg = c.wm.get_xdg_surface(&surface, &c.qh, ());
    let toplevel = xdg.get_toplevel(&c.qh, ());
    surface.commit();
    c.roundtrip();
    let serial = c.last_configure(&xdg).unwrap();
    xdg.ack_configure(serial);
    toplevel.set_min_size(300, 100);
    toplevel.set_max_size(300, 100);
    let b = c.buffer(300, 100, 0);
    surface.attach(Some(&b), 0, 0);
    surface.damage_buffer(0, 0, 300, 100);
    surface.commit();
    c.roundtrip();
    let late = common::Toplevel { surface, xdg, toplevel };
    c.follow_configure(&late, (300, 100));
    assert!(!c.states_of(&late).contains(&(State::Maximized as u32)));
    assert_eq!(rect(&srv, &late.surface), (490, 350, 300, 100));
    // a main window still fills the area
    let m = c.map_toplevel(300, 200, 0);
    c.roundtrip();
    c.follow_configure(&m, (0, 0));
    assert_eq!(rect(&srv, &m.surface), (0, 0, 1280, 800));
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

impl wayland_client::Dispatch<wayland_client::protocol::wl_region::WlRegion, ()> for common::App {
    fn event(_: &mut Self, _: &wayland_client::protocol::wl_region::WlRegion, _: wayland_client::protocol::wl_region::Event, _: &(), _: &wayland_client::Connection, _: &wayland_client::QueueHandle<Self>) {}
}

/// A 300x200 layer surface at the output's top-left on `layer`, mapped (`exclusive`: it asks
/// for the keyboard).
fn layer_at_corner(c: &mut common::Client, layer: zwlr_layer_shell_v1::Layer, exclusive: bool) -> wayland_client::protocol::wl_surface::WlSurface {
    let shell: zwlr_layer_shell_v1::ZwlrLayerShellV1 = c.registry.bind(&c.qh, 1..=4, ()).unwrap();
    let ps = c.compositor.create_surface(&c.qh, ());
    let l = shell.get_layer_surface(&ps, None, layer, "plugin".into(), &c.qh, ());
    l.set_anchor(zwlr_layer_surface_v1::Anchor::Top | zwlr_layer_surface_v1::Anchor::Left);
    l.set_size(300, 200);
    if exclusive {
        l.set_keyboard_interactivity(zwlr_layer_surface_v1::KeyboardInteractivity::Exclusive);
    }
    ps.commit();
    c.roundtrip();
    l.ack_configure(c.app.layer_configures.last().unwrap().0);
    let b = c.buffer(300, 200, 0);
    ps.attach(Some(&b), 0, 0);
    ps.commit();
    c.roundtrip();
    ps
}

/// The scene's surfaces, back to front (protocol ids).
fn order(srv: &TestServer) -> Vec<u32> {
    srv.last_scene().layers.iter().map(|l| l.surface.protocol_id()).collect()
}

fn under(srv: &TestServer) -> bool {
    let (tx, rx) = std::sync::mpsc::channel();
    srv.run(move |k| tx.send(k.overlay_under_fullscreen()).unwrap());
    rx.recv().unwrap()
}

/// What input at output point (x, y) goes to (protocol id).
fn hit_at(srv: &TestServer, x: f64, y: f64) -> Option<u32> {
    let (tx, rx) = std::sync::mpsc::channel();
    srv.run(move |k| {
        use smithay::reexports::wayland_server::Resource;
        tx.send(k.surface_under((x, y).into()).map(|(s, _)| s.id().protocol_id())).unwrap()
    });
    rx.recv().unwrap()
}

#[test]
fn overlay_goes_under_a_fullscreen_window_on_the_desktop() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let panel = layer_at_corner(&mut c, zwlr_layer_shell_v1::Layer::Top, false);
    let plugin = layer_at_corner(&mut c, zwlr_layer_shell_v1::Layer::Overlay, false);
    let t = c.map_toplevel(400, 200, 0);
    let (p, o, w) = (panel.id().protocol_id(), plugin.id().protocol_id(), t.surface.id().protocol_id());
    // a window that is not fullscreen: panels and the overlay above it
    assert!(!under(&srv));
    assert_eq!(order(&srv), vec![w, p, o]);
    // fullscreen: the window covers both (and the overlay comes after the panel, under the window)
    t.toplevel.set_fullscreen(None);
    c.roundtrip();
    c.follow_configure(&t, (0, 0));
    assert!(under(&srv));
    assert_eq!(order(&srv), vec![p, o, w]);
    assert_eq!(hit_at(&srv, 10.0, 10.0), Some(w));
    // where the window lets input through, the covered overlay still takes none (the panel does,
    // as it did before)
    let empty = c.compositor.create_region(&c.qh, ());
    t.surface.set_input_region(Some(&empty));
    t.surface.commit();
    c.roundtrip();
    assert_eq!(hit_at(&srv, 10.0, 10.0), Some(p));
    // back from fullscreen: as before
    t.surface.set_input_region(None);
    t.toplevel.unset_fullscreen();
    c.roundtrip();
    c.follow_configure(&t, (0, 0));
    assert!(!under(&srv));
    assert_eq!(*order(&srv).last().unwrap(), o);
    assert_eq!(hit_at(&srv, 10.0, 10.0), Some(o));
    // a fullscreen window that is not on top covers nothing
    t.toplevel.set_fullscreen(None);
    c.roundtrip();
    c.follow_configure(&t, (0, 0));
    assert!(under(&srv));
    let other = c.map_toplevel(200, 100, 0);
    assert!(!under(&srv));
    assert_eq!(*order(&srv).last().unwrap(), o);
    let _ = other;
}

#[test]
fn touch_shell_overlay_stays_over_a_fullscreen_window() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_touch(true));
    let bar = layer_at_corner(&mut c, zwlr_layer_shell_v1::Layer::Overlay, false);
    let t = c.map_toplevel(400, 200, 0);
    c.roundtrip();
    c.follow_configure(&t, (0, 0));
    t.toplevel.set_fullscreen(None);
    c.roundtrip();
    c.follow_configure(&t, (0, 0));
    assert!(!under(&srv));
    assert_eq!(*order(&srv).last().unwrap(), bar.id().protocol_id());
    assert_eq!(hit_at(&srv, 10.0, 10.0), Some(bar.id().protocol_id()));
    // the shell's switcher (exclusive) opens over it and takes the keyboard
    let switcher = layer_at_corner(&mut c, zwlr_layer_shell_v1::Layer::Overlay, true);
    assert_eq!(c.app.keyboard_enter.last(), Some(&switcher.id().protocol_id()));
    assert_eq!(*order(&srv).last().unwrap(), switcher.id().protocol_id());
}

#[test]
fn covered_overlay_gets_the_keyboard_only_once_uncovered() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(400, 200, 0);
    t.toplevel.set_fullscreen(None);
    c.roundtrip();
    c.follow_configure(&t, (0, 0));
    let w = t.surface.id().protocol_id();
    assert_eq!(c.app.keyboard_enter.last(), Some(&w));
    // an overlay surface asking for the keyboard maps under the fullscreen window: keys stay with it
    let ls = layer_at_corner(&mut c, zwlr_layer_shell_v1::Layer::Overlay, true);
    assert_eq!(c.app.keyboard_enter.last(), Some(&w));
    send(&srv, InputEvent::Key { code: 30, pressed: true, time: 1 });
    send(&srv, InputEvent::Key { code: 30, pressed: false, time: 2 });
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(30, true), (30, false)]);
    // the window leaves fullscreen: the overlay surface is on top and takes the keyboard
    t.toplevel.unset_fullscreen();
    c.roundtrip();
    c.follow_configure(&t, (0, 0));
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&ls.id().protocol_id()));
    // fullscreen again: the keyboard goes back to the window
    t.toplevel.set_fullscreen(None);
    c.roundtrip();
    c.follow_configure(&t, (0, 0));
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&w));
}

/// A bottom panel stretched between the edges follows a size change of the display with no
/// pointer over it: it gets a configure with the new width, its frame callback is answered once
/// it commits, and its client hears wl_output.done again after it answered that configure (a
/// panel that lays itself out on the configure with the output's old geometry then does so again).
#[test]
fn panel_follows_a_size_change_without_input() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let shell: zwlr_layer_shell_v1::ZwlrLayerShellV1 = c.registry.bind(&c.qh, 1..=4, ()).unwrap();
    let ps = c.compositor.create_surface(&c.qh, ());
    let layer = shell.get_layer_surface(&ps, None, zwlr_layer_shell_v1::Layer::Top, "panel".into(), &c.qh, ());
    layer.set_anchor(zwlr_layer_surface_v1::Anchor::Bottom | zwlr_layer_surface_v1::Anchor::Left | zwlr_layer_surface_v1::Anchor::Right);
    layer.set_size(0, 30);
    ps.commit();
    c.roundtrip();
    layer.ack_configure(c.app.layer_configures.last().unwrap().0);
    let b = c.buffer(1280, 30, 0);
    ps.attach(Some(&b), 0, 0);
    ps.commit();
    c.roundtrip();
    let out = c.output.id().protocol_id();
    let dones = |c: &common::Client| c.app.output_dones.iter().filter(|&&d| d == out).count();
    for (w, h) in [(800, 1280), (1280, 800)] {
        srv.set_size(w, h);
        c.roundtrip();
        let (serial, cw, _) = *c.app.layer_configures.last().unwrap();
        assert_eq!(cw, w as u32, "configure with the new width");
        let before = dones(&c);
        let frames = c.app.done_callbacks;
        layer.ack_configure(serial);
        let b = c.buffer(w, 30, 0);
        ps.attach(Some(&b), 0, 0);
        ps.frame(&c.qh, ());
        ps.commit();
        c.roundtrip();
        c.roundtrip();
        assert_eq!(c.app.done_callbacks, frames + 1, "frame callback after the commit");
        assert_eq!(dones(&c), before + 2, "wl_output.done again once the configure was answered");
        assert_eq!(rect(&srv, &ps), (0, h - 30, w, 30));
        // a later commit (no new configure) hears nothing more
        ps.attach(Some(&b), 0, 0);
        ps.commit();
        c.roundtrip();
        assert_eq!(dones(&c), before + 2);
    }
    assert!(c.app.pointer_enter.is_empty() && c.app.pointer_motion.is_empty());
}

/// The display shrinks (a phone-sized window): windows that no longer fit are moved inside the
/// usable area, and asked for its size when larger; back at the old size they return to their
/// places, but a window moved while small stays where it was put. A window opened while small
/// is placed inside.
#[test]
fn windows_stay_on_screen_when_the_display_shrinks() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let a = c.map_toplevel(600, 400, 0);
    let b = c.map_toplevel(300, 200, 0);
    let (ra, rb) = (rect(&srv, &a.surface), rect(&srv, &b.surface));
    let inside = |r: (i32, i32, i32, i32), w: i32, h: i32| r.0 >= 0 && r.1 >= 0 && r.0 + r.2 <= w && r.1 + r.3 <= h;
    srv.set_size(400, 700);
    c.roundtrip();
    c.follow_configure(&a, (600, 400));
    c.follow_configure(&b, (300, 200));
    srv.run(|k| k.render_if_dirty());
    let (sa, sb) = (rect(&srv, &a.surface), rect(&srv, &b.surface));
    assert!(inside(sa, 400, 700), "{sa:?}");
    assert!(inside(sb, 400, 700), "{sb:?}");
    assert_eq!((sa.2, sa.3), (400, 400), "the wider window was asked for the area's width");
    // a window opened now, wider than the area, is asked for its width and placed inside
    let n = c.map_toplevel(500, 150, 0);
    c.roundtrip();
    c.follow_configure(&n, (500, 150));
    srv.run(|k| k.render_if_dirty());
    let rn = rect(&srv, &n.surface);
    assert!(inside(rn, 400, 700), "{rn:?}");
    // the user moves b while the display is small
    let (x, y) = (sb.0 as f64 + 10.0, sb.1 as f64 + 10.0);
    send(&srv, InputEvent::PointerMotion { x, y, time: 1 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 2 });
    c.roundtrip();
    b.toplevel._move(&c.seat, c.app.pointer_enter_serial);
    c.roundtrip();
    send(&srv, InputEvent::PointerMotion { x: x - 10.0, y: y + 50.0, time: 3 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 4 });
    srv.run(|k| k.render_if_dirty());
    let moved = rect(&srv, &b.surface);
    assert_eq!((moved.0, moved.1), (sb.0 - 10, sb.1 + 50));
    srv.set_size(1280, 800);
    c.roundtrip();
    c.follow_configure(&a, (600, 400));
    c.follow_configure(&b, (300, 200));
    srv.run(|k| k.render_if_dirty());
    assert_eq!(rect(&srv, &a.surface), ra, "back at its place and size");
    assert_eq!(rect(&srv, &b.surface), moved, "moved while small: stays where it was put");
    // two changes in quick succession (a size, then a density change), and back the same way,
    // with the clients answering only at the end: a goes back to its place
    srv.set_size(700, 700);
    srv.set_size(400, 700);
    c.roundtrip();
    srv.set_size(700, 700);
    srv.set_size(1280, 800);
    c.roundtrip();
    c.follow_configure(&a, (600, 400));
    srv.run(|k| k.render_if_dirty());
    assert_eq!(rect(&srv, &a.surface), ra, "back after quick changes");
    let _ = rb;
}

/// Two size changes in quick succession: the panel hears the repeated done only once it acked
/// the configure of the last one; a layer whose size did not change (no configure) is not waited
/// for and hears nothing extra.
#[test]
fn panel_redone_waits_for_the_last_configure() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let shell: zwlr_layer_shell_v1::ZwlrLayerShellV1 = c.registry.bind(&c.qh, 1..=4, ()).unwrap();
    let mk = |c: &mut common::Client, anchor, w, h| {
        let s = c.compositor.create_surface(&c.qh, ());
        let l = shell.get_layer_surface(&s, None, zwlr_layer_shell_v1::Layer::Top, "panel".into(), &c.qh, ());
        l.set_anchor(anchor);
        l.set_size(w, h);
        s.commit();
        c.roundtrip();
        l.ack_configure(c.app.layer_configures.last().unwrap().0);
        let b = c.buffer(if w == 0 { 1280 } else { w as i32 }, h as i32, 0);
        s.attach(Some(&b), 0, 0);
        s.commit();
        c.roundtrip();
        (s, l)
    };
    use zwlr_layer_surface_v1::Anchor;
    let (ps, pl) = mk(&mut c, Anchor::Bottom | Anchor::Left | Anchor::Right, 0, 30);
    let (bs, _bl) = mk(&mut c, Anchor::Top | Anchor::Left, 40, 40);
    let out = c.output.id().protocol_id();
    let dones = |c: &common::Client| c.app.output_dones.iter().filter(|&&d| d == out).count();
    let n0 = c.app.layer_configures.len();
    srv.set_size(800, 1280);
    srv.set_size(1000, 700);
    c.roundtrip();
    let cfg: Vec<(u32, u32, u32)> = c.app.layer_configures[n0..].to_vec();
    assert_eq!(cfg.len(), 2, "one configure per change for the panel only: {cfg:?}");
    let before = dones(&c);
    // the button-sized layer commits: it got no configure, nothing extra
    bs.commit();
    c.roundtrip();
    assert_eq!(dones(&c), before);
    // the panel answers the first configure only: not yet
    pl.ack_configure(cfg[0].0);
    ps.commit();
    c.roundtrip();
    assert_eq!(dones(&c), before);
    // then the last one: twice
    pl.ack_configure(cfg[1].0);
    ps.commit();
    c.roundtrip();
    assert_eq!(dones(&c), before + 2);
}

/// Android's keyboard (or the key row) makes the display shorter only: no window moves or is
/// asked for another size, and nothing moves when it goes.
#[test]
fn a_shorter_display_moves_no_window() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let a = c.map_toplevel(600, 500, 0);
    let ra = rect(&srv, &a.surface);
    let sizes = c.app.toplevel_sizes.len();
    srv.set_size(1280, 400);
    c.roundtrip();
    srv.run(|k| k.render_if_dirty());
    assert_eq!(rect(&srv, &a.surface), ra);
    assert_eq!(c.app.toplevel_sizes.len(), sizes, "no configure with a new size");
    srv.set_size(1280, 800);
    c.roundtrip();
    srv.run(|k| k.render_if_dirty());
    assert_eq!(rect(&srv, &a.surface), ra);
}

/// A window the user resized while the display was narrow stays as the user left it when the
/// display is wide again; a maximized window's place to go back to is brought inside.
#[test]
fn resized_or_maximized_while_narrow_is_not_put_back() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let a = c.map_toplevel(600, 400, 0);
    let m = c.map_toplevel(500, 300, 0);
    m.toplevel.set_maximized();
    c.roundtrip();
    c.follow_configure(&m, (500, 300));
    srv.set_size(400, 700);
    c.roundtrip();
    c.follow_configure(&a, (600, 400));
    c.follow_configure(&m, (500, 300));
    srv.run(|k| k.render_if_dirty());
    let (x, y, w, h) = rect(&srv, &a.surface);
    assert_eq!((w, h), (400, 400));
    // the user drags a's right edge 50 to the left (its place stays: only its size tells)
    send(&srv, InputEvent::PointerMotion { x: (x + w) as f64 - 1.0, y: (y + h / 2) as f64, time: 1 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 2 });
    c.roundtrip();
    a.toplevel.resize(&c.seat, c.app.pointer_enter_serial, ResizeEdge::Right);
    c.roundtrip();
    send(&srv, InputEvent::PointerMotion { x: (x + w) as f64 - 51.0, y: (y + h / 2) as f64, time: 3 });
    c.roundtrip();
    c.follow_configure(&a, (400, 400));
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 4 });
    c.roundtrip();
    srv.run(|k| k.render_if_dirty());
    let user = rect(&srv, &a.surface);
    assert_eq!(user.2, 350);
    srv.set_size(1280, 800);
    c.roundtrip();
    c.follow_configure(&a, (350, 400));
    c.follow_configure(&m, (500, 300));
    srv.run(|k| k.render_if_dirty());
    assert_eq!(rect(&srv, &a.surface), user, "resized while narrow: stays");
    // m was maximized all along: narrow again, then unmaximized, it comes back inside the area
    srv.set_size(400, 700);
    c.roundtrip();
    c.follow_configure(&m, (500, 300));
    m.toplevel.unset_maximized();
    c.roundtrip();
    c.follow_configure(&m, (500, 300));
    srv.run(|k| k.render_if_dirty());
    let rm = rect(&srv, &m.surface);
    assert!(rm.0 >= 0 && rm.1 >= 0 && rm.0 + rm.2 <= 400 && rm.1 + rm.3 <= 700, "{rm:?}");
}

/// First map on a small display: a fixed-size window is not asked for another size; a window
/// is not asked below its minimum; a window that draws another size than its first is centred
/// again for it.
#[test]
fn first_map_on_a_small_display() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.set_size(400, 700);
    let n = c.app.toplevel_sizes.len();
    let f = c.map_toplevel_with(500, 300, 0, |t| { t.set_min_size(500, 300); t.set_max_size(500, 300); });
    c.roundtrip();
    assert!(c.app.toplevel_sizes[n..].iter().all(|s| s.0 != f.toplevel.id().protocol_id() || s.1 == 0), "fixed: not asked");
    let m = c.map_toplevel_with(600, 300, 0, |t| t.set_min_size(450, 100));
    c.roundtrip();
    assert_eq!(c.app.toplevel_sizes.last().map(|s| (s.1, s.2)), Some((450, 300)), "not below its minimum");
    let _ = m;
    // asked 400 x 700 for its 600 x 900, it draws 300 x 500: centred for that
    let g = c.map_toplevel(600, 900, 0);
    c.roundtrip();
    assert_eq!(c.app.toplevel_sizes.last().map(|s| (s.1, s.2)), Some((400, 700)));
    let serial = c.last_configure(&g.xdg).unwrap();
    g.xdg.ack_configure(serial);
    let b = c.buffer(300, 500, 0);
    g.surface.attach(Some(&b), 0, 0);
    g.surface.commit();
    c.roundtrip();
    srv.run(|k| k.render_if_dirty());
    let r = rect(&srv, &g.surface);
    assert_eq!((r.2, r.3), (300, 500));
    assert_eq!((r.0, r.1), ((400 - 300) / 2, (700 - 500) / 2));
}
