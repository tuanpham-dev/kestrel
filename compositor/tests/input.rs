//! Input routed from Android events to clients.
mod common;

use common::TestServer;
use kestrel_compositor::{
    backend::GestureEvent,
    input::{InputEvent, TouchKind, BTN_LEFT, BTN_RIGHT},
};
use wayland_client::Proxy;
use wayland_protocols::xdg::shell::client::xdg_positioner;

fn send(srv: &TestServer, ev: InputEvent) {
    srv.run(move |k| k.handle_input(ev));
}

#[test]
fn keys_go_to_focused_window() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = c.map_toplevel(100, 100, 0);
    send(&srv, InputEvent::Key { code: 30, pressed: true, time: 1 });
    send(&srv, InputEvent::Key { code: 30, pressed: false, time: 2 });
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(30, true), (30, false)]);
}

#[test]
fn focus_lost_releases_held_keys() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = c.map_toplevel(100, 100, 0);
    send(&srv, InputEvent::Key { code: 42, pressed: true, time: 1 }); // shift held
    send(&srv, InputEvent::FocusLost { time: 2 });
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(42, true), (42, false)]);
}

#[test]
fn pointer_enter_motion_buttons_and_click_to_raise() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let a = c.map_toplevel(300, 300, 1); // at (32,32)? placement cascades
    let b = c.map_toplevel(300, 300, 2);
    let scene = srv.last_scene();
    let la = scene.layers.iter().find(|l| l.surface.protocol_id() == a.surface.id().protocol_id()).unwrap().dst;
    let lb = scene.layers.iter().find(|l| l.surface.protocol_id() == b.surface.id().protocol_id()).unwrap().dst;
    // a point inside a but not b (b is cascaded down-right of a)
    let (x, y) = (la.loc.x as f64 + 5.0, la.loc.y as f64 + 5.0);
    assert!(!lb.to_f64().contains((x, y)));
    send(&srv, InputEvent::PointerMotion { x, y, time: 1 });
    c.roundtrip();
    assert_eq!(c.app.pointer_enter.last().map(|e| (e.0, e.1, e.2)), Some((a.surface.id().protocol_id(), 5.0, 5.0)));
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 2 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 3 });
    a.surface.commit();
    c.roundtrip();
    assert_eq!(c.app.buttons, vec![(BTN_LEFT, true), (BTN_LEFT, false)]);
    assert_eq!(srv.last_scene().layers.last().unwrap().surface.protocol_id(), a.surface.id().protocol_id(), "clicked window raised");
    assert_eq!(c.app.keyboard_enter.last(), Some(&a.surface.id().protocol_id()), "and focused");
}

#[test]
fn scroll_direction_and_notches() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(200, 200, 0);
    let p = srv.last_scene().layers[0].dst.loc;
    send(&srv, InputEvent::PointerMotion { x: p.x as f64 + 10.0, y: p.y as f64 + 10.0, time: 1 });
    // Android: vertical +1 = wheel up -> Wayland negative (scroll up)
    send(&srv, InputEvent::Scroll { horizontal: 0.0, vertical: 1.0, continuous: false, time: 2 });
    c.roundtrip();
    let _ = t;
    assert_eq!(c.app.axis.last(), Some(&(0, -15.0)));
    assert_eq!(c.app.axis_v120.last(), Some(&(0, -120)));
}

/// A finger down, then up, at `(x, y)`; `Up` at `t + ms`.
fn tap(srv: &TestServer, id: i32, x: f64, y: f64, t: u32, ms: u32) {
    send(srv, InputEvent::Touch { kind: TouchKind::Down, id, x, y, time: t });
    send(srv, InputEvent::TouchFrame);
    send(srv, InputEvent::Touch { kind: TouchKind::Up, id, x, y, time: t + ms });
    send(srv, InputEvent::TouchFrame);
}

fn touch(srv: &TestServer, kind: TouchKind, id: i32, x: f64, y: f64, time: u32) {
    send(srv, InputEvent::Touch { kind, id, x, y, time });
    send(srv, InputEvent::TouchFrame);
}

/// The window's left edge in output pixels (3x): where the test's fingers start.
fn origin_x(srv: &TestServer) -> f64 {
    srv.last_scene().layers[0].dst.loc.x as f64 * 3.0
}

fn poll(srv: &TestServer, ms: u32) {
    srv.run(move |k| k.gesture_poll_at(ms));
}

#[test]
fn touch_tap_is_a_click() {
    // 5 px of travel (under the slop) and up at 2 ms: a tap, which goes as a mouse click
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = c.map_toplevel(200, 200, 0);
    let p = srv.last_scene().layers[0].dst.loc;
    let (x, y) = (p.x as f64 + 20.0, p.y as f64 + 30.0);
    send(&srv, InputEvent::Touch { kind: TouchKind::Down, id: 0, x, y, time: 1 });
    send(&srv, InputEvent::TouchFrame);
    send(&srv, InputEvent::Touch { kind: TouchKind::Motion, id: 0, x: x + 5.0, y, time: 2 });
    send(&srv, InputEvent::TouchFrame);
    send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 0, x: 0.0, y: 0.0, time: 3 });
    send(&srv, InputEvent::TouchFrame);
    c.roundtrip();
    assert_eq!(c.app.buttons, vec![(BTN_LEFT, true), (BTN_LEFT, false)]);
    assert!(c.app.touch.is_empty(), "no touch for a tap: {:?}", c.app.touch);
    assert_eq!(c.app.pointer_motion.last(), Some(&(20.0, 30.0)), "at the press, not where it lifted");
}

#[test]
fn touch_down_motion_up() {
    // a finger that moves 30 px goes to the app as touch, from where and when it went down
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = c.map_toplevel(200, 200, 0);
    let p = srv.last_scene().layers[0].dst.loc;
    let (x, y) = (p.x as f64 + 20.0, p.y as f64 + 30.0);
    send(&srv, InputEvent::Touch { kind: TouchKind::Down, id: 0, x, y, time: 1 });
    send(&srv, InputEvent::TouchFrame);
    send(&srv, InputEvent::Touch { kind: TouchKind::Motion, id: 0, x: x + 30.0, y, time: 2 });
    send(&srv, InputEvent::TouchFrame);
    send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 0, x: 0.0, y: 0.0, time: 3 });
    send(&srv, InputEvent::TouchFrame);
    c.roundtrip();
    let kinds: Vec<_> = c.app.touch.iter().map(|t| t.0.as_str()).collect();
    assert_eq!(kinds, vec!["down", "motion", "up"]);
    assert_eq!((c.app.touch[0].2, c.app.touch[0].3), (20.0, 30.0));
    assert_eq!(c.app.touch[1].2, 50.0);
    assert!(c.app.buttons.is_empty());
}

/// Q.F6: the cancel of a touch the app holds (a three-finger hold takes the fingers over) is a release, never a
/// `cancel`: GTK 3's rubber band (xfdesktop's icons) and Xwayland's emulated button only end on a release and stayed stuck
/// after a cancel. A finger that did not move first moves away (out of its window), so the release is no tap and clicks nothing.
fn held_touch_then_cancel(move_by: f64) -> common::Client {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = mapped_app(&srv, &mut c, "own.app", 300);
    let ox = origin_x(&srv);
    srv.run(|k| k.set_touch_choices("own.app\tplain"));
    let (x, y) = (ox + 150.0, 600.0);
    send(&srv, InputEvent::Touch { kind: TouchKind::Down, id: 0, x, y, time: 1000 });
    send(&srv, InputEvent::TouchFrame);
    poll(&srv, 1250); // plain: the touch goes at 250 ms
    if move_by != 0.0 {
        send(&srv, InputEvent::Touch { kind: TouchKind::Motion, id: 0, x: x + move_by, y, time: 1300 });
        send(&srv, InputEvent::TouchFrame);
    }
    send(&srv, InputEvent::Touch { kind: TouchKind::Cancel, id: 0, x: 0.0, y: 0.0, time: 1400 });
    send(&srv, InputEvent::TouchFrame);
    c.roundtrip();
    c
}

#[test]
fn a_cancelled_touch_that_did_not_move_moves_away_and_is_released() {
    let c = held_touch_then_cancel(0.0);
    let kinds: Vec<_> = c.app.touch.iter().map(|t| t.0.as_str()).collect();
    assert_eq!(kinds, vec!["down", "motion", "up"], "{:?}", c.app.touch);
    assert!((c.app.touch[1].2 - c.app.touch[0].2).abs() >= 16.0, "past the slop: {:?}", c.app.touch);
    // away is outside the window (a GTK 3 icon or button opens on a release over what was pressed)
    assert!(c.app.touch[1].2 < 0.0 || c.app.touch[1].2 > 100.0 || c.app.touch[1].3 < 0.0 || c.app.touch[1].3 > 133.0, "outside the surface: {:?}", c.app.touch);
    assert_eq!(c.app.touch_cancels, 0);
    assert!(c.app.buttons.is_empty());
}

#[test]
fn a_cancelled_touch_that_moved_is_released_where_it_is() {
    let c = held_touch_then_cancel(60.0);
    let kinds: Vec<_> = c.app.touch.iter().map(|t| t.0.as_str()).collect();
    assert_eq!(kinds, vec!["down", "motion", "up"], "released, so the rubber band ends: {:?}", c.app.touch);
    assert_eq!(c.app.touch_cancels, 0);
}

/// Three fingers landing on an app that takes touch itself (Own) and taken over by the app side (a cancel)
/// must leave the app with no press: Thunar selected the file under the first finger, and a drag-and-drop or a stroke
/// could follow from the release path. The fingers' downs are held back until the takeover can no longer come.
#[test]
fn a_three_finger_takeover_leaves_an_own_app_no_press() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = mapped_app(&srv, &mut c, "own.app", 300);
    let ox = origin_x(&srv);
    let (x, y) = (ox + 150.0, 600.0);
    for (i, dx) in [(0, 0.0), (1, 120.0), (2, 240.0)] {
        send(&srv, InputEvent::Touch { kind: TouchKind::Down, id: i, x: x + dx, y, time: 1000 + 10 * i as u32 });
        send(&srv, InputEvent::TouchFrame);
    }
    poll(&srv, 1060);
    send(&srv, InputEvent::Touch { kind: TouchKind::Cancel, id: 0, x: 0.0, y: 0.0, time: 1070 });
    send(&srv, InputEvent::TouchFrame);
    poll(&srv, 1400);
    for i in 0..3 {
        send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: i, x: 0.0, y: 0.0, time: 1500 + i as u32 });
        send(&srv, InputEvent::TouchFrame);
    }
    poll(&srv, 1700);
    c.roundtrip();
    assert!(c.app.touch.is_empty(), "no press, no move, no release: {:?}", c.app.touch);
    assert_eq!(c.app.touch_cancels, 0);
    assert!(c.app.buttons.is_empty());
}

/// The same fingers with no takeover (the gestures are off): the touch goes once the hold-back is over.
#[test]
fn three_fingers_without_a_takeover_reach_an_own_app_after_the_hold_back() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = mapped_app(&srv, &mut c, "own.app", 300);
    let ox = origin_x(&srv);
    let (x, y) = (ox + 150.0, 600.0);
    for (i, dx) in [(0, 0.0), (1, 120.0)] {
        send(&srv, InputEvent::Touch { kind: TouchKind::Down, id: i, x: x + dx, y, time: 1000 + 10 * i as u32 });
        send(&srv, InputEvent::TouchFrame);
    }
    poll(&srv, 1300);
    c.roundtrip();
    assert!(c.app.touch.is_empty(), "held back at 300 ms: {:?}", c.app.touch);
    poll(&srv, 1360);
    c.roundtrip();
    let kinds: Vec<_> = c.app.touch.iter().map(|t| t.0.as_str()).collect();
    assert_eq!(kinds, vec!["down", "down"], "{:?}", c.app.touch);
}

/// A window of app `app` on a 3x output narrower than a phone, at (0, 0).
fn mapped_app(srv: &TestServer, c: &mut common::Client, app: &'static str, w: i32) -> common::Toplevel {
    srv.run(|k| k.set_scale(3.0));
    c.map_toplevel_with(w, 400, 0, |t| t.set_app_id(app.into()))
}

#[test]
fn kestrel_choice_two_fingers_scroll_and_unset_wayland_gets_touch() {
    // The automatic X11 rule needs Xwayland (no X11 windows here): a Wayland window given
    // `kestrel` through the per-app choices stands in for it.
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = mapped_app(&srv, &mut c, "scroll.app", 300);
    let ox = origin_x(&srv);
    srv.run(|k| k.set_touch_choices("scroll.app\tkestrel"));
    // output pixels: 3x
    touch(&srv, TouchKind::Down, 0, ox + 150.0, 600.0, 1000);
    touch(&srv, TouchKind::Down, 1, ox + 300.0, 600.0, 1010);
    touch(&srv, TouchKind::Motion, 0, ox + 150.0, 450.0, 1120);
    touch(&srv, TouchKind::Motion, 1, ox + 300.0, 450.0, 1121);
    touch(&srv, TouchKind::Motion, 0, ox + 150.0, 300.0, 1140);
    touch(&srv, TouchKind::Up, 0, ox + 150.0, 300.0, 1150);
    touch(&srv, TouchKind::Up, 1, ox + 300.0, 300.0, 1151);
    c.roundtrip();
    assert!(c.app.touch.is_empty(), "no touch for Kestrel's gestures: {:?}", c.app.touch);
    let vertical: Vec<f64> = c.app.axis.iter().filter(|a| a.0 == 0).map(|a| a.1).collect();
    assert!(!vertical.is_empty(), "wheel events");
    assert!(vertical.iter().filter(|v| **v != 0.0).all(|v| *v > 0.0), "fingers up scroll down: {vertical:?}");
    drop(t);

    // an app with no choice (Wayland: its own touch) gets the touches
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = mapped_app(&srv, &mut c, "own.app", 300);
    let ox = origin_x(&srv);
    touch(&srv, TouchKind::Down, 0, ox + 150.0, 600.0, 1000);
    touch(&srv, TouchKind::Down, 1, ox + 300.0, 600.0, 1010);
    touch(&srv, TouchKind::Motion, 0, ox + 150.0, 450.0, 1120);
    touch(&srv, TouchKind::Up, 0, ox + 150.0, 450.0, 1150);
    touch(&srv, TouchKind::Up, 1, ox + 300.0, 600.0, 1151);
    c.roundtrip();
    let kinds: Vec<_> = c.app.touch.iter().map(|t| t.0.as_str()).collect();
    assert_eq!(kinds, vec!["down", "down", "motion", "up", "up"]);
    assert!(c.app.axis.is_empty());
}

#[test]
fn plain_choice_releases_the_touch_at_250_ms() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = mapped_app(&srv, &mut c, "plain.app", 300);
    let ox = origin_x(&srv);
    srv.run(|k| k.set_touch_choices("plain.app\tplain"));
    touch(&srv, TouchKind::Down, 0, ox + 150.0, 600.0, 1000);
    poll(&srv, 1200);
    c.roundtrip();
    assert!(c.app.touch.is_empty(), "held back before 250 ms");
    poll(&srv, 1250);
    c.roundtrip();
    let kinds: Vec<_> = c.app.touch.iter().map(|t| t.0.as_str()).collect();
    assert_eq!(kinds, vec!["down"]);
    assert!(srv.gestures().is_empty(), "no ring for plain touch");
}

#[test]
fn hold_shows_the_ring_then_right_clicks_without_touch() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = mapped_app(&srv, &mut c, "hold.app", 300);
    let ox = origin_x(&srv);
    touch(&srv, TouchKind::Down, 0, ox + 150.0, 600.0, 1000);
    assert!(srv.gestures().is_empty());
    poll(&srv, 1250);
    assert_eq!(srv.gestures(), vec![GestureEvent::Ring { root: 0, x: ox as i32 + 150, y: 600, start_ms: 1250, full_ms: 1600 }]);
    poll(&srv, 1600);
    touch(&srv, TouchKind::Up, 0, ox + 150.0, 600.0, 1700);
    c.roundtrip();
    assert_eq!(srv.gestures(), vec![GestureEvent::Ring { root: 0, x: ox as i32 + 150, y: 600, start_ms: 1250, full_ms: 1600 }, GestureEvent::RingOff, GestureEvent::Tick { kind: 0 }]);
    assert_eq!(c.app.buttons, vec![(BTN_RIGHT, true), (BTN_RIGHT, false)]);
    assert!(c.app.touch.is_empty());
}

#[test]
fn hold_on_a_title_bar_shows_no_ring() {
    use wayland_protocols::xdg::decoration::zv1::client::{zxdg_decoration_manager_v1::ZxdgDecorationManagerV1, zxdg_toplevel_decoration_v1::Mode};
    let srv = TestServer::start();
    let mut c = srv.connect();
    let m: ZxdgDecorationManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let surface = c.compositor.create_surface(&c.qh, ());
    let xdg = c.wm.get_xdg_surface(&surface, &c.qh, ());
    let top = xdg.get_toplevel(&c.qh, ());
    top.set_app_id("bar.app".into());
    let deco = m.get_toplevel_decoration(&top, &c.qh, ());
    deco.set_mode(Mode::ServerSide);
    surface.commit();
    c.roundtrip();
    xdg.ack_configure(c.last_configure(&xdg).unwrap());
    let b = c.buffer(400, 300, 0xff);
    surface.attach(Some(&b), 0, 0);
    surface.damage_buffer(0, 0, 400, 300);
    surface.commit();
    c.roundtrip();
    let loc = srv.last_scene().layers[0].dst.loc;
    // the bar is above the window
    let (x, y) = (loc.x as f64 + 60.0, loc.y as f64 - 10.0);
    touch(&srv, TouchKind::Down, 0, x, y, 1000);
    poll(&srv, 1250);
    poll(&srv, 1600);
    touch(&srv, TouchKind::Up, 0, x, y, 1700);
    c.roundtrip();
    assert!(srv.gestures().is_empty(), "no ring on a bar: {:?}", srv.gestures());
    assert!(c.app.buttons.is_empty() && c.app.touch.is_empty(), "nothing reaches the client");
}

#[test]
fn wide_app_pan_and_scroll_still_work_with_the_recogniser() {
    // A wide Wayland window set to `kestrel` on a 427 px wide (logical) output in the Touch shell:
    // two fingers sideways pan it (no wheel events), two fingers up scroll it (no pan).
    for sideways in [true, false] {
        let srv = TestServer::start();
        let mut c = srv.connect();
        srv.run(|k| {
            k.set_touch(true);
            k.set_scale(3.0);
        });
        let t = c.map_toplevel_with(900, 400, 0, |t| {
            t.set_app_id("wide.app".into());
            t.set_maximized();
        });
        c.roundtrip();
        // the app is wider than it was told (its minimum width): its buffer stays 900 wide
        t.xdg.ack_configure(c.last_configure(&t.xdg).unwrap());
        let b = c.buffer(900, 400, 0);
        t.surface.attach(Some(&b), 0, 0);
        t.surface.commit();
        c.roundtrip();
        let ox = origin_x(&srv);
        srv.run(|k| k.set_touch_choices("wide.app\tkestrel"));
        let (dx, dy) = if sideways { (-150.0, 0.0) } else { (0.0, -150.0) };
        touch(&srv, TouchKind::Down, 0, ox + 600.0, 600.0, 1000);
        touch(&srv, TouchKind::Down, 1, ox + 750.0, 600.0, 1010);
        for (n, f) in [0.5, 1.0].into_iter().enumerate() {
            let t = 1120 + n as u32 * 20;
            touch(&srv, TouchKind::Motion, 0, ox + 600.0 + dx * f, 600.0 + dy * f, t);
            touch(&srv, TouchKind::Motion, 1, ox + 750.0 + dx * f, 600.0 + dy * f, t + 1);
        }
        touch(&srv, TouchKind::Up, 0, ox + 600.0 + dx, 600.0 + dy, 1200);
        touch(&srv, TouchKind::Up, 1, ox + 750.0 + dx, 600.0 + dy, 1201);
        c.roundtrip();
        let (tx, rx) = std::sync::mpsc::channel();
        srv.run(move |k| tx.send(k.pan_x()).unwrap());
        let pan = rx.recv().unwrap();
        let wheel = c.app.axis.len();
        assert!(c.app.touch.is_empty());
        if sideways {
            assert!(pan > 0, "panned");
            assert_eq!(wheel, 0, "no wheel events");
        } else {
            assert_eq!(pan, 0, "not panned");
            assert!(wheel > 0, "scrolled");
        }
    }
}

#[test]
fn gnome_viewer_takes_touch_as_the_mouse() {
    let viewer = |srv: &TestServer, c: &mut common::Client| {
        let _ = srv;
        c.map_toplevel_with(600, 400, 0, |t| t.set_app_id("org.gnome.Mutter.Mdk".into()))
    };
    // two taps 200 ms apart: two press/release pairs, the second where the first was
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = viewer(&srv, &mut c);
    let p = srv.last_scene().layers[0].dst.loc;
    let (x, y) = (p.x as f64 + 100.0, p.y as f64 + 100.0);
    tap(&srv, 0, x, y, 1000, 50);
    tap(&srv, 1, x + 6.0, y + 4.0, 1250, 50);
    c.roundtrip();
    assert_eq!(c.app.buttons, vec![(BTN_LEFT, true), (BTN_LEFT, false), (BTN_LEFT, true), (BTN_LEFT, false)]);
    assert_eq!(c.app.pointer_motion.last(), Some(&(100.0, 100.0)), "the second click is where the first was");
    assert!(c.app.touch.is_empty());

    // a 700 ms hold: one right-button pair
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = viewer(&srv, &mut c);
    let p = srv.last_scene().layers[0].dst.loc;
    let (x, y) = (p.x as f64 + 100.0, p.y as f64 + 100.0);
    touch(&srv, TouchKind::Down, 0, x, y, 2000);
    poll(&srv, 2250);
    poll(&srv, 2600);
    touch(&srv, TouchKind::Up, 0, x, y, 2700);
    c.roundtrip();
    assert_eq!(c.app.buttons, vec![(BTN_RIGHT, true), (BTN_RIGHT, false)]);

    // a second finger at 300 ms: no right-click, continuous scroll
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = viewer(&srv, &mut c);
    let p = srv.last_scene().layers[0].dst.loc;
    let (x, y) = (p.x as f64 + 100.0, p.y as f64 + 100.0);
    touch(&srv, TouchKind::Down, 0, x, y, 3000);
    poll(&srv, 3250);
    touch(&srv, TouchKind::Down, 1, x + 60.0, y, 3300);
    poll(&srv, 3700);
    touch(&srv, TouchKind::Motion, 0, x, y + 40.0, 3710);
    touch(&srv, TouchKind::Motion, 1, x + 60.0, y + 40.0, 3711);
    touch(&srv, TouchKind::Up, 0, x, y + 40.0, 3800);
    touch(&srv, TouchKind::Up, 1, x + 60.0, y + 40.0, 3801);
    c.roundtrip();
    assert!(c.app.buttons.iter().all(|b| b.0 != BTN_RIGHT), "no right-click: {:?}", c.app.buttons);
    assert!(c.app.axis.iter().any(|a| a.1 != 0.0), "scrolled: {:?}", c.app.axis);
    assert_eq!(srv.gestures().last(), Some(&GestureEvent::RingOff));
}

#[test]
fn click_outside_popup_dismisses_it() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(400, 300, 0);
    let pos = c.wm.create_positioner(&c.qh, ());
    pos.set_size(100, 50);
    pos.set_anchor_rect(0, 0, 1, 1);
    pos.set_anchor(xdg_positioner::Anchor::BottomRight);
    pos.set_gravity(xdg_positioner::Gravity::BottomRight);
    let ps = c.compositor.create_surface(&c.qh, ());
    let px = c.wm.get_xdg_surface(&ps, &c.qh, ());
    let _popup = px.get_popup(Some(&t.xdg), &pos, &c.qh, ());
    ps.commit();
    c.roundtrip();
    px.ack_configure(c.last_configure(&px).unwrap());
    let b = c.buffer(100, 50, 0xff);
    ps.attach(Some(&b), 0, 0);
    ps.commit();
    c.roundtrip();
    let wloc = srv.last_scene().layers[0].dst.loc;
    // inside the popup: stays open
    send(&srv, InputEvent::PointerMotion { x: wloc.x as f64 + 10.0, y: wloc.y as f64 + 10.0, time: 1 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 2 });
    c.roundtrip();
    assert_eq!(c.app.popup_done, 0);
    // in the window, outside the popup: closed
    send(&srv, InputEvent::PointerMotion { x: wloc.x as f64 + 300.0, y: wloc.y as f64 + 200.0, time: 3 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 4 });
    c.roundtrip();
    assert_eq!(c.app.popup_done, 1);
}

#[test]
fn client_cursor_drawn_on_top_while_mouse_in_use() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = c.map_toplevel(200, 200, 0);
    let p = srv.last_scene().layers[0].dst.loc;
    send(&srv, InputEvent::PointerMotion { x: p.x as f64 + 50.0, y: p.y as f64 + 60.0, time: 1 });
    c.roundtrip();
    let serial = c.app.pointer_enter_serial;
    let cs = c.compositor.create_surface(&c.qh, ());
    let b = c.buffer(24, 24, 0xffffffff);
    cs.attach(Some(&b), 0, 0);
    cs.commit();
    c.pointer.set_cursor(serial, Some(&cs), 4, 2);
    c.roundtrip();
    send(&srv, InputEvent::PointerMotion { x: p.x as f64 + 51.0, y: p.y as f64 + 60.0, time: 2 });
    c.roundtrip();
    let top = srv.last_scene().layers.last().unwrap().clone();
    assert_eq!(top.surface.protocol_id(), cs.id().protocol_id(), "cursor on top");
    assert_eq!((top.dst.loc.x, top.dst.loc.y), (p.x + 51 - 4, p.y + 60 - 2));
    // touch hides it
    send(&srv, InputEvent::Touch { kind: TouchKind::Down, id: 0, x: p.x as f64 + 5.0, y: p.y as f64 + 5.0, time: 3 });
    send(&srv, InputEvent::TouchFrame);
    srv.run(|k| k.render_if_dirty());
    assert_ne!(srv.last_scene().layers.last().unwrap().surface.protocol_id(), cs.id().protocol_id());
}



// ---- what the recogniser must not change

#[test]
fn trackpad_mode_pointer_events_show_no_ring_and_no_tick() {
    // Trackpad mode sends no touches: the app moves a pointer and presses buttons itself.
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = mapped_app(&srv, &mut c, "pad.app", 300);
    let ox = origin_x(&srv);
    send(&srv, InputEvent::PointerMotion { x: ox + 150.0, y: 600.0, time: 1000 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 1001 });
    // held far longer than a ring or a right-click needs
    poll(&srv, 1250);
    poll(&srv, 1700);
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 1800 });
    send(&srv, InputEvent::Scroll { horizontal: 0.0, vertical: 1.0, continuous: true, time: 1900 });
    c.roundtrip();
    assert!(srv.gestures().is_empty(), "no ring or tick: {:?}", srv.gestures());
    assert_eq!(c.app.buttons, vec![(BTN_LEFT, true), (BTN_LEFT, false)], "the app's own buttons only");
    assert!(c.app.touch.is_empty());
}

#[test]
fn touch_drag_on_a_title_bar_still_moves_the_window() {
    use wayland_protocols::xdg::decoration::zv1::client::{zxdg_decoration_manager_v1::ZxdgDecorationManagerV1, zxdg_toplevel_decoration_v1::Mode};
    let srv = TestServer::start();
    let mut c = srv.connect();
    let m: ZxdgDecorationManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let surface = c.compositor.create_surface(&c.qh, ());
    let xdg = c.wm.get_xdg_surface(&surface, &c.qh, ());
    let top = xdg.get_toplevel(&c.qh, ());
    top.set_app_id("drag.app".into());
    let deco = m.get_toplevel_decoration(&top, &c.qh, ());
    deco.set_mode(Mode::ServerSide);
    surface.commit();
    c.roundtrip();
    xdg.ack_configure(c.last_configure(&xdg).unwrap());
    let b = c.buffer(400, 300, 0xff);
    surface.attach(Some(&b), 0, 0);
    surface.damage_buffer(0, 0, 400, 300);
    surface.commit();
    c.roundtrip();
    let before = srv.last_scene().layers[0].dst.loc;
    let (x, y) = (before.x as f64 + 60.0, before.y as f64 - 10.0);
    touch(&srv, TouchKind::Down, 0, x, y, 1000);
    for n in 1..=5 {
        touch(&srv, TouchKind::Motion, 0, x + 12.0 * n as f64, y + 8.0 * n as f64, 1000 + n * 16);
    }
    touch(&srv, TouchKind::Up, 0, x + 60.0, y + 40.0, 1100);
    c.roundtrip();
    let after = srv.last_scene().layers[0].dst.loc;
    assert_eq!((after.x - before.x, after.y - before.y), (60, 40), "the window followed the finger");
    assert!(srv.gestures().iter().all(|g| !matches!(g, GestureEvent::Ring { .. })), "no ring: {:?}", srv.gestures());
    assert!(c.app.touch.is_empty());
}

#[test]
fn two_fingers_over_the_gnome_viewer_take_its_own_scroll_path() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = c.map_toplevel_with(600, 400, 0, |t| t.set_app_id("org.gnome.Mutter.Mdk".into()));
    let p = srv.last_scene().layers[0].dst.loc;
    let (x, y) = (p.x as f64 + 100.0, p.y as f64 + 100.0);
    touch(&srv, TouchKind::Down, 0, x, y, 1000);
    touch(&srv, TouchKind::Down, 1, x + 60.0, y, 1010);
    // moving at once, inside the recogniser's 100 ms hold-back: the viewer's own scroll answers
    for n in 1..=4 {
        let t = 1020 + n * 16;
        touch(&srv, TouchKind::Motion, 0, x, y + 15.0 * n as f64, t);
        touch(&srv, TouchKind::Motion, 1, x + 60.0, y + 15.0 * n as f64, t + 1);
    }
    touch(&srv, TouchKind::Up, 0, x, y + 60.0, 1200);
    touch(&srv, TouchKind::Up, 1, x + 60.0, y + 60.0, 1201);
    c.roundtrip();
    assert!(c.app.axis.iter().any(|a| a.1 != 0.0), "scrolled by the viewer's own path: {:?}", c.app.axis);
    assert!(c.app.buttons.iter().all(|b| b.0 != BTN_RIGHT), "no right-click: {:?}", c.app.buttons);
    assert!(c.app.touch.is_empty(), "no touch reaches the viewer");
}

#[test]
fn focus_reports_the_app_and_its_kind_to_the_host() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = c.map_toplevel_with(300, 200, 0, |t| {
        t.set_app_id("focus.app".into());
        t.set_title("Focus me".into());
    });
    c.roundtrip();
    let (tx, rx) = std::sync::mpsc::channel();
    srv.run(move |k| tx.send(k.windows.len()).unwrap());
    assert_eq!(rx.recv().unwrap(), 1);
    assert_eq!(srv.focus_apps().last(), Some(&("focus.app".to_string(), "Focus me".to_string(), 0u8)));
}

// ---- touch frames, pointer locks, right-click and pinch focus, shell layers ----

fn send_from(srv: &TestServer, root: u32, ev: InputEvent) {
    srv.run(move |k| k.handle_input_from(root, ev));
}

fn buttons_down(srv: &TestServer) -> u32 {
    let (tx, rx) = std::sync::mpsc::channel();
    srv.run(move |k| tx.send(k.buttons_down()).unwrap());
    rx.recv().unwrap()
}

/// Both fingers (ids 0 and 1) move in one Android event: two touch events, one frame.
fn two_move(srv: &TestServer, a: (f64, f64), b: (f64, f64), t: u32) {
    send(srv, InputEvent::Touch { kind: TouchKind::Motion, id: 0, x: a.0, y: a.1, time: t });
    send(srv, InputEvent::Touch { kind: TouchKind::Motion, id: 1, x: b.0, y: b.1, time: t });
    send(srv, InputEvent::TouchFrame);
}

/// Both fingers of one event share one `wl_touch.frame`, and an event that sent nothing sends
/// none (Smithay warns about "frame called without prior events").
#[test]
fn two_fingers_of_one_event_share_one_touch_frame() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = mapped_app(&srv, &mut c, "own.app", 300); // Own: the touches go to the app
    let ox = origin_x(&srv);
    // a held-back first finger: nothing went out, so no frame
    touch(&srv, TouchKind::Down, 0, ox + 150.0, 600.0, 1000);
    c.roundtrip();
    assert_eq!((c.app.touch.len(), c.app.touch_frames), (0, 0));
    // the second finger lands; the end of the hold-back releases both downs: one frame
    touch(&srv, TouchKind::Down, 1, ox + 300.0, 600.0, 1010);
    poll(&srv, 1360);
    c.roundtrip();
    assert_eq!(c.app.touch.iter().filter(|t| t.0 == "down").count(), 2);
    assert_eq!(c.app.touch_frames, 1);
    // both fingers move in one event: one more
    two_move(&srv, (ox + 150.0, 500.0), (ox + 300.0, 500.0), 1340);
    c.roundtrip();
    assert_eq!(c.app.touch.iter().filter(|t| t.0 == "motion").count(), 2);
    assert_eq!(c.app.touch_frames, 2, "one frame for two fingers");
    // both lift in one event
    send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 0, x: 0.0, y: 0.0, time: 1200 });
    send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 1, x: 0.0, y: 0.0, time: 1200 });
    send(&srv, InputEvent::TouchFrame);
    c.roundtrip();
    assert_eq!(c.app.touch_frames, 3);
    // a cancel after it has nothing to cancel: no frame
    touch(&srv, TouchKind::Cancel, 0, 0.0, 0.0, 1300);
    c.roundtrip();
    assert_eq!(c.app.touch_frames, 3);
}

/// A touch the timer releases (plain, 250 ms) is framed without an Android event.
#[test]
fn a_timer_released_touch_is_framed() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = mapped_app(&srv, &mut c, "plain.app", 300);
    let ox = origin_x(&srv);
    srv.run(|k| k.set_touch_choices("plain.app\tplain"));
    touch(&srv, TouchKind::Down, 0, ox + 150.0, 600.0, 1000);
    poll(&srv, 1250);
    c.roundtrip();
    assert_eq!(c.app.touch.len(), 1);
    assert_eq!(c.app.touch_frames, 1);
}

/// A window of app `app` that has the pointer lock requested (not yet engaged).
fn lock_request(c: &mut common::Client, t: &common::Toplevel) -> wayland_protocols::wp::pointer_constraints::zv1::client::zwp_locked_pointer_v1::ZwpLockedPointerV1 {
    use wayland_protocols::wp::pointer_constraints::zv1::client::zwp_pointer_constraints_v1::{self, ZwpPointerConstraintsV1};
    let pc: ZwpPointerConstraintsV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let lock = pc.lock_pointer(&t.surface, &c.pointer, None, zwp_pointer_constraints_v1::Lifetime::Persistent, &c.qh, ());
    t.surface.commit();
    c.roundtrip();
    lock
}

/// A pointer lock that engages while the held drag has the left button down releases it.
#[test]
fn a_lock_taken_on_drag_start_releases_the_button() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = mapped_app(&srv, &mut c, "lock.app", 300);
    let ox = origin_x(&srv);
    srv.run(|k| k.set_touch_choices("lock.app\tkestrel"));
    touch(&srv, TouchKind::Down, 0, ox + 150.0, 600.0, 1000);
    poll(&srv, 1250);
    touch(&srv, TouchKind::Motion, 0, ox + 250.0, 600.0, 1300);
    c.roundtrip();
    assert_eq!(c.app.buttons, vec![(BTN_LEFT, true)], "the drag pressed");
    assert_eq!(buttons_down(&srv), 1);
    let _lock = lock_request(&mut c, &t);
    assert_eq!(c.app.constraint_events, vec!["locked"]);
    assert_eq!(c.app.buttons, vec![(BTN_LEFT, true), (BTN_LEFT, false)], "released when the lock engaged");
    assert_eq!(buttons_down(&srv), 0);
    // the finger is still down; its lift sends nothing more and no click
    touch(&srv, TouchKind::Up, 0, ox + 250.0, 600.0, 1400);
    c.roundtrip();
    assert_eq!(c.app.buttons.len(), 2);
    assert_eq!(buttons_down(&srv), 0);
}

/// Under a pointer lock a short tap still clicks.
#[test]
fn a_tap_under_a_lock_clicks() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = mapped_app(&srv, &mut c, "lock.app", 300);
    let ox = origin_x(&srv);
    send(&srv, InputEvent::PointerMotion { x: ox + 150.0, y: 600.0, time: 1 });
    c.roundtrip();
    let _lock = lock_request(&mut c, &t);
    assert_eq!(c.app.constraint_events, vec!["locked"]);
    tap(&srv, 0, ox + 150.0, 600.0, 2000, 60);
    c.roundtrip();
    assert_eq!(c.app.buttons, vec![(BTN_LEFT, true), (BTN_LEFT, false)]);
    assert!(c.app.touch.is_empty());
}

/// `!direct`: a lock that engages after the touch went to the app: the finger's lift still
/// reaches the app as touch, so nothing stays down in it.
#[test]
fn a_lock_during_a_forwarded_touch_lets_the_fingers_end_as_touch() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = mapped_app(&srv, &mut c, "lock.app", 300);
    let ox = origin_x(&srv);
    srv.run(|k| k.set_touch_choices("lock.app\tkestrel"));
    send(&srv, InputEvent::PointerMotion { x: ox + 150.0, y: 600.0, time: 1 });
    touch(&srv, TouchKind::Down, 0, ox + 150.0, 600.0, 1000);
    touch(&srv, TouchKind::Motion, 0, ox + 200.0, 600.0, 1050);
    c.roundtrip();
    let _lock = lock_request(&mut c, &t);
    touch(&srv, TouchKind::Motion, 0, ox + 230.0, 600.0, 1100);
    touch(&srv, TouchKind::Up, 0, ox + 230.0, 600.0, 1150);
    c.roundtrip();
    let kinds: Vec<_> = c.app.touch.iter().map(|t| t.0.as_str()).collect();
    assert_eq!(kinds, vec!["down", "motion", "motion", "up"]);
}

/// The 600 ms right-click lands in the window the gesture began in, though another host
/// window's event came in between.
#[test]
fn per_app_right_click_and_coast_stay_in_the_gestures_window() {
    for coast in [false, true] {
        let srv = TestServer::start();
        let mut c = srv.connect();
        srv.run(|k| k.set_per_app(true));
        let a = c.map_toplevel_with(800, 600, 0, |t| t.set_app_id("pa.app".into()));
        let ida = common_open_id(&srv, 0);
        srv.run(move |k| k.app_window_size(ida, (800, 600)));
        c.roundtrip();
        c.follow_configure(&a, (0, 0));
        let b = c.map_toplevel_with(400, 300, 0, |t| t.set_app_id("pb.app".into()));
        let idb = common_open_id(&srv, 1);
        srv.run(move |k| k.app_window_size(idb, (400, 300)));
        c.roundtrip();
        c.follow_configure(&b, (0, 0));
        srv.run(|k| k.set_touch_choices("pa.app\tkestrel\npb.app\tkestrel"));
        let (aid, bid) = (a.surface.id().protocol_id(), b.surface.id().protocol_id());
        let ev = |kind, id, x, y, time| InputEvent::Touch { kind, id, x, y, time };
        if !coast {
            send_from(&srv, ida, ev(TouchKind::Down, 0, 100.0, 100.0, 1000));
            send_from(&srv, ida, InputEvent::TouchFrame);
            // the mouse is over the other window meanwhile
            send_from(&srv, idb, InputEvent::PointerMotion { x: 10.0, y: 10.0, time: 1100 });
            c.roundtrip();
            assert_eq!(c.app.pointer_enter.last().map(|e| e.0), Some(bid));
            srv.run(|k| k.gesture_poll_at(1600));
            c.roundtrip();
            assert_eq!(c.app.pointer_enter.last().map(|e| e.0), Some(aid), "the click went to the gesture's window");
            assert_eq!(c.app.buttons, vec![(BTN_RIGHT, true), (BTN_RIGHT, false)]);
            assert!(srv.gestures().iter().any(|g| matches!(g, GestureEvent::Ring { root, .. } if *root == ida)));
        } else {
            // a fast two-finger scroll in a, lifted: it coasts
            send_from(&srv, ida, ev(TouchKind::Down, 0, 100.0, 500.0, 1000));
            send_from(&srv, ida, ev(TouchKind::Down, 1, 300.0, 500.0, 1000));
            for k in 1..=40u32 {
                let y = 500.0 - 10.0 * k as f64;
                send_from(&srv, ida, ev(TouchKind::Motion, 0, 100.0, y, 1000 + 10 * k));
                send_from(&srv, ida, ev(TouchKind::Motion, 1, 300.0, y, 1000 + 10 * k));
                send_from(&srv, ida, InputEvent::TouchFrame);
            }
            send_from(&srv, ida, ev(TouchKind::Up, 0, 100.0, 100.0, 1410));
            send_from(&srv, ida, ev(TouchKind::Up, 1, 300.0, 100.0, 1410));
            send_from(&srv, idb, InputEvent::PointerMotion { x: 10.0, y: 10.0, time: 1420 });
            c.roundtrip();
            assert_eq!(c.app.pointer_enter.last().map(|e| e.0), Some(bid));
            let before = c.app.axis.len();
            srv.run(|k| k.gesture_poll_at(1450));
            c.roundtrip();
            assert!(c.app.axis.len() > before, "the coast step was sent");
            assert_eq!(c.app.pointer_enter.last().map(|e| e.0), Some(aid), "to the gesture's window");
        }
    }
}

fn common_open_id(srv: &TestServer, n: usize) -> u32 {
    use kestrel_compositor::backend::WindowEvent;
    srv.window_events().iter().filter_map(|e| if let WindowEvent::Open { id, .. } = e { Some(*id) } else { None }).nth(n).unwrap()
}

/// A pinch over a window that is not focused focuses it first, so the Ctrl and the wheel
/// reach it.
#[test]
fn a_pinch_over_an_unfocused_window_focuses_it_first() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let a = c.map_toplevel_with(300, 300, 1, |t| t.set_app_id("pinch.app".into()));
    let b = c.map_toplevel_with(300, 300, 2, |t| t.set_app_id("other.app".into()));
    srv.run(|k| k.set_touch_choices("pinch.app\tkestrel"));
    let scene = srv.last_scene();
    let la = scene.layers.iter().find(|l| l.surface.protocol_id() == a.surface.id().protocol_id()).unwrap().dst;
    let lb = scene.layers.iter().find(|l| l.surface.protocol_id() == b.surface.id().protocol_id()).unwrap().dst;
    let (x, y) = (la.loc.x as f64 + 5.0, la.loc.y as f64 + 5.0);
    assert!(!lb.to_f64().contains((x, y)) && !lb.to_f64().contains((x + 100.0, y)), "the pinch is over a only");
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&b.surface.id().protocol_id()), "b has the focus");
    touch(&srv, TouchKind::Down, 0, x, y, 1000);
    touch(&srv, TouchKind::Down, 1, x + 50.0, y, 1000);
    for k in 1..=10u32 {
        two_move(&srv, (x, y), (x + 50.0 + 5.0 * k as f64, y), 1000 + 20 * k);
    }
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&a.surface.id().protocol_id()), "a took the focus");
    // an X11 window takes the focus a moment later than the key travels, so the Ctrl of
    // the pinch must not go with the focus change: neither Ctrl nor wheel yet
    assert!(c.app.keys.is_empty(), "no Ctrl in the frame that changed the focus: {:?}", c.app.keys);
    assert!(c.app.axis_v120.is_empty(), "no wheel without the Ctrl: {:?}", c.app.axis_v120);
    std::thread::sleep(std::time::Duration::from_millis(100));
    for k in 11..=20u32 {
        two_move(&srv, (x, y), (x + 50.0 + 5.0 * k as f64, y), 1000 + 20 * k);
    }
    c.roundtrip();
    assert_eq!(c.app.keys.first(), Some(&(29, true)), "Ctrl went to a");
    assert!(c.app.axis_v120.iter().any(|v| v.1 < 0), "zoom in is a wheel up: {:?}", c.app.axis_v120);
    send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 0, x, y, time: 1300 });
    send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 1, x, y, time: 1300 });
    c.roundtrip();
    assert_eq!(c.app.keys.last(), Some(&(29, false)));
}

/// A Ctrl held on the keyboard is not released at the end of a pinch.
#[test]
fn a_pinch_leaves_a_held_ctrl_alone() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = mapped_app(&srv, &mut c, "pinch.app", 300);
    let ox = origin_x(&srv);
    srv.run(|k| k.set_touch_choices("pinch.app\tkestrel"));
    send(&srv, InputEvent::Key { code: 29, pressed: true, time: 1 });
    touch(&srv, TouchKind::Down, 0, ox + 100.0, 600.0, 1000);
    touch(&srv, TouchKind::Down, 1, ox + 250.0, 600.0, 1000);
    for k in 1..=8u32 {
        two_move(&srv, (ox + 100.0, 600.0), (ox + 250.0 + 20.0 * k as f64, 600.0), 1000 + 20 * k);
    }
    send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 0, x: 0.0, y: 0.0, time: 1300 });
    send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 1, x: 0.0, y: 0.0, time: 1300 });
    c.roundtrip();
    assert!(!c.app.axis_v120.is_empty(), "the pinch zoomed");
    assert_eq!(c.app.keys, vec![(29, true)], "one press: the user's");
}

/// The Touch shell's layer namespace takes none of the gestures (Skip); another layer does.
#[test]
fn kestrel_shell_surfaces_show_no_ring() {
    use wayland_protocols_wlr::layer_shell::v1::client::{zwlr_layer_shell_v1, zwlr_layer_surface_v1};
    for (namespace, ring) in [("kestrel-shell", false), ("other-panel", true)] {
        let srv = TestServer::start();
        let mut c = srv.connect();
        let shell: zwlr_layer_shell_v1::ZwlrLayerShellV1 = c.registry.bind(&c.qh, 1..=4, ()).unwrap();
        let ps = c.compositor.create_surface(&c.qh, ());
        let layer = shell.get_layer_surface(&ps, None, zwlr_layer_shell_v1::Layer::Top, namespace.into(), &c.qh, ());
        layer.set_anchor(zwlr_layer_surface_v1::Anchor::Top | zwlr_layer_surface_v1::Anchor::Left | zwlr_layer_surface_v1::Anchor::Right);
        layer.set_size(0, 200);
        ps.commit();
        c.roundtrip();
        layer.ack_configure(c.app.layer_configures.last().unwrap().0);
        let b = c.buffer(1280, 200, 0);
        ps.attach(Some(&b), 0, 0);
        ps.commit();
        c.roundtrip();
        touch(&srv, TouchKind::Down, 0, 100.0, 100.0, 1000);
        poll(&srv, 1250);
        poll(&srv, 1600);
        touch(&srv, TouchKind::Up, 0, 100.0, 100.0, 1700);
        c.roundtrip();
        let rang = srv.gestures().iter().any(|g| matches!(g, GestureEvent::Ring { .. }));
        assert_eq!(rang, ring, "{namespace}: {:?}", srv.gestures());
        if !ring {
            assert!(!c.app.buttons.iter().any(|b| b.0 == BTN_RIGHT), "no right-click on a shell surface");
        }
    }
}

/// `FocusLost` at compositor level lets go of what the gestures hold: Ctrl of a pinch and the
/// button of a held drag.
#[test]
fn focus_lost_releases_a_pinchs_ctrl_and_a_drags_button() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = mapped_app(&srv, &mut c, "fl.app", 300);
    let ox = origin_x(&srv);
    srv.run(|k| k.set_touch_choices("fl.app\tkestrel"));
    // a pinch
    touch(&srv, TouchKind::Down, 0, ox + 100.0, 600.0, 1000);
    touch(&srv, TouchKind::Down, 1, ox + 250.0, 600.0, 1000);
    for k in 1..=8u32 {
        two_move(&srv, (ox + 100.0, 600.0), (ox + 250.0 + 20.0 * k as f64, 600.0), 1000 + 20 * k);
    }
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(29, true)]);
    send(&srv, InputEvent::FocusLost { time: 1300 });
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(29, true), (29, false)], "Ctrl released once");
    // fingers of that gesture are gone; a held drag next
    send(&srv, InputEvent::TouchFrame);
    touch(&srv, TouchKind::Down, 2, ox + 150.0, 400.0, 2000);
    poll(&srv, 2250);
    touch(&srv, TouchKind::Motion, 2, ox + 250.0, 400.0, 2300);
    c.roundtrip();
    assert_eq!(c.app.buttons, vec![(BTN_LEFT, true)]);
    send(&srv, InputEvent::FocusLost { time: 2400 });
    c.roundtrip();
    assert_eq!(c.app.buttons, vec![(BTN_LEFT, true), (BTN_LEFT, false)]);
    assert_eq!(buttons_down(&srv), 0);
}

/// Two fingers that lift inside the 100 ms hold-back still scroll what they travelled, and a
/// fast flick coasts.
#[test]
fn a_flick_lifted_inside_the_hold_back_scrolls_and_coasts() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = mapped_app(&srv, &mut c, "flick.app", 300);
    let ox = origin_x(&srv);
    srv.run(|k| k.set_touch_choices("flick.app\tkestrel"));
    touch(&srv, TouchKind::Down, 0, ox + 100.0, 900.0, 1000);
    touch(&srv, TouchKind::Down, 1, ox + 300.0, 900.0, 1000);
    two_move(&srv, (ox + 100.0, 400.0), (ox + 300.0, 400.0), 1030);
    c.roundtrip();
    assert!(c.app.axis.is_empty(), "nothing inside the hold-back");
    send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 0, x: 0.0, y: 0.0, time: 1060 });
    send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 1, x: 0.0, y: 0.0, time: 1060 });
    c.roundtrip();
    let first = c.app.axis.len();
    assert!(first > 0, "the travel arrives at the lift");
    poll(&srv, 1100);
    c.roundtrip();
    assert!(c.app.axis.len() > first, "and it coasts");
}

/// Back is KEY_BACK on a plain toplevel, Esc with a popup open or in a child dialog.
#[test]
fn back_is_key_back_on_a_plain_toplevel() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = c.map_toplevel(100, 100, 0);
    send(&srv, InputEvent::Back { time: 1 });
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(158, true), (158, false)]);
}

#[test]
fn back_is_esc_with_a_popup_open() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(400, 300, 0);
    let pos = c.wm.create_positioner(&c.qh, ());
    pos.set_size(100, 50);
    pos.set_anchor_rect(0, 0, 1, 1);
    pos.set_anchor(xdg_positioner::Anchor::BottomRight);
    pos.set_gravity(xdg_positioner::Gravity::BottomRight);
    let ps = c.compositor.create_surface(&c.qh, ());
    let px = c.wm.get_xdg_surface(&ps, &c.qh, ());
    let popup = px.get_popup(Some(&t.xdg), &pos, &c.qh, ());
    popup.grab(&c.seat, 1);
    ps.commit();
    c.roundtrip();
    send(&srv, InputEvent::Back { time: 1 });
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(1, true), (1, false)]);
}

/// A popup the client did not grab (a tooltip) is not a menu: Back stays KEY_BACK.
#[test]
fn back_is_key_back_with_an_ungrabbed_popup() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(400, 300, 0);
    let pos = c.wm.create_positioner(&c.qh, ());
    pos.set_size(100, 50);
    pos.set_anchor_rect(0, 0, 1, 1);
    pos.set_anchor(xdg_positioner::Anchor::BottomRight);
    pos.set_gravity(xdg_positioner::Gravity::BottomRight);
    let ps = c.compositor.create_surface(&c.qh, ());
    let px = c.wm.get_xdg_surface(&ps, &c.qh, ());
    let _popup = px.get_popup(Some(&t.xdg), &pos, &c.qh, ());
    ps.commit();
    c.roundtrip();
    send(&srv, InputEvent::Back { time: 1 });
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(158, true), (158, false)]);
}

/// Ctrl held (latched on the key row) is let go for the Back key and pressed again after.
#[test]
fn back_lets_go_of_held_modifiers_for_its_key() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = c.map_toplevel(100, 100, 0);
    send(&srv, InputEvent::Key { code: 29, pressed: true, time: 1 });
    send(&srv, InputEvent::Back { time: 2 });
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(29, true), (29, false), (158, true), (158, false), (29, true)]);
    send(&srv, InputEvent::Key { code: 29, pressed: false, time: 3 });
    c.roundtrip();
    assert_eq!(c.app.keys.last(), Some(&(29, false)), "Ctrl still down afterwards, and releasable");
}

#[test]
fn back_is_esc_in_a_child_dialog() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let parent = c.map_toplevel(300, 200, 0);
    let _child = c.map_toplevel_with(100, 100, 0, |t| t.set_parent(Some(&parent.toplevel)));
    send(&srv, InputEvent::Back { time: 1 });
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(1, true), (1, false)]);
}

/// A layer surface on `layer` with exclusive keyboard interactivity, mapped with a buffer.
fn exclusive_layer(c: &mut common::Client, exclusive: bool) -> (wayland_client::protocol::wl_surface::WlSurface, wayland_protocols_wlr::layer_shell::v1::client::zwlr_layer_surface_v1::ZwlrLayerSurfaceV1) {
    use wayland_protocols_wlr::layer_shell::v1::client::{zwlr_layer_shell_v1, zwlr_layer_surface_v1};
    let shell: zwlr_layer_shell_v1::ZwlrLayerShellV1 = c.registry.bind(&c.qh, 1..=4, ()).unwrap();
    let ps = c.compositor.create_surface(&c.qh, ());
    let layer = shell.get_layer_surface(&ps, None, zwlr_layer_shell_v1::Layer::Overlay, "switcher".into(), &c.qh, ());
    layer.set_size(300, 200);
    if exclusive {
        layer.set_keyboard_interactivity(zwlr_layer_surface_v1::KeyboardInteractivity::Exclusive);
    }
    ps.commit();
    c.roundtrip();
    layer.ack_configure(c.app.layer_configures.last().unwrap().0);
    let b = c.buffer(300, 200, 0);
    ps.attach(Some(&b), 0, 0);
    ps.commit();
    c.roundtrip();
    (ps, layer)
}

/// An exclusive layer surface takes the keyboard when it maps; a toplevel that maps under
/// it does not; when it unmaps the keyboard goes to the toplevel that mapped last.
#[test]
fn exclusive_layer_holds_the_keyboard_until_it_unmaps() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let a = c.map_toplevel(200, 200, 0);
    let (ls, _layer) = exclusive_layer(&mut c, true);
    assert_eq!(c.app.keyboard_enter.last(), Some(&ls.id().protocol_id()), "the layer has the keyboard");
    send(&srv, InputEvent::Key { code: 30, pressed: true, time: 1 });
    send(&srv, InputEvent::Key { code: 30, pressed: false, time: 2 });
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(30, true), (30, false)]);
    let enters = c.app.keyboard_enter.len();
    // a toplevel maps under the open layer: no focus change
    let b = c.map_toplevel(200, 200, 0);
    assert_eq!(c.app.keyboard_enter.len(), enters, "b did not take the keyboard");
    assert_eq!(c.app.keyboard_enter.last(), Some(&ls.id().protocol_id()));
    assert!(!c.states_of(&b).contains(&(wayland_protocols::xdg::shell::client::xdg_toplevel::State::Activated as u32)));
    // unmap the layer: the keyboard goes to b, the window that mapped meanwhile
    ls.attach(None, 0, 0);
    ls.commit();
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&b.surface.id().protocol_id()));
    let _ = a;
}

#[test]
fn exclusive_layer_gives_the_keyboard_back_to_the_earlier_toplevel() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let a = c.map_toplevel(200, 200, 0);
    let (ls, layer) = exclusive_layer(&mut c, true);
    assert_eq!(c.app.keyboard_enter.last(), Some(&ls.id().protocol_id()));
    layer.destroy();
    ls.commit();
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&a.surface.id().protocol_id()));
}

#[test]
fn a_layer_without_exclusive_interactivity_leaves_the_keyboard() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let a = c.map_toplevel(200, 200, 0);
    let (_ls, _layer) = exclusive_layer(&mut c, false);
    assert_eq!(c.app.keyboard_enter.last(), Some(&a.surface.id().protocol_id()));
}

/// Back while the exclusive layer (the switcher) has the keyboard goes to it as KEY_BACK.
#[test]
fn back_reaches_the_exclusive_layer_as_key_back() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _a = c.map_toplevel(200, 200, 0);
    let (ls, _layer) = exclusive_layer(&mut c, true);
    assert_eq!(c.app.keyboard_enter.last(), Some(&ls.id().protocol_id()));
    send(&srv, InputEvent::Back { time: 1 });
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(158, true), (158, false)]);
}

/// A layer that drops exclusivity while mapped gives the keyboard back.
#[test]
fn dropping_exclusivity_while_mapped_gives_the_keyboard_back() {
    use wayland_protocols_wlr::layer_shell::v1::client::zwlr_layer_surface_v1::KeyboardInteractivity;
    let srv = TestServer::start();
    let mut c = srv.connect();
    let a = c.map_toplevel(200, 200, 0);
    let (ls, layer) = exclusive_layer(&mut c, true);
    assert_eq!(c.app.keyboard_enter.last(), Some(&ls.id().protocol_id()));
    layer.set_keyboard_interactivity(KeyboardInteractivity::None);
    ls.commit();
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&a.surface.id().protocol_id()));
}

/// The fingers of a pinch land on window b while a still has the focus; a's loss of focus
/// arrives after they landed (Android reports the old window's loss first). The pinch goes on in
/// b: Ctrl and wheel reach it.
#[test]
fn another_windows_focus_loss_does_not_end_a_pinch() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let a = c.map_toplevel_with(800, 600, 0, |t| t.set_app_id("pa.app".into()));
    let ida = common_open_id(&srv, 0);
    srv.run(move |k| k.app_window_size(ida, (800, 600)));
    c.roundtrip();
    c.follow_configure(&a, (0, 0));
    let b = c.map_toplevel_with(800, 600, 0, |t| t.set_app_id("pb.app".into()));
    let idb = common_open_id(&srv, 1);
    srv.run(move |k| k.app_window_size(idb, (800, 600)));
    c.roundtrip();
    c.follow_configure(&b, (0, 0));
    srv.run(|k| k.set_touch_choices("pa.app\tkestrel\npb.app\tkestrel"));
    srv.run(move |k| k.app_window_focus(ida));
    let ev = |kind, id, x, y, time| InputEvent::Touch { kind, id, x, y, time };
    let (x, y) = (300.0, 300.0);
    send_from(&srv, idb, ev(TouchKind::Down, 0, x, y, 1000));
    send_from(&srv, idb, InputEvent::TouchFrame);
    send_from(&srv, idb, ev(TouchKind::Down, 1, x + 50.0, y, 1000));
    send_from(&srv, idb, InputEvent::TouchFrame);
    for k in 1..=5u32 {
        send_from(&srv, idb, ev(TouchKind::Motion, 1, x + 50.0 + 5.0 * k as f64, y, 1000 + 20 * k));
        send_from(&srv, idb, InputEvent::TouchFrame);
    }
    // a loses the focus, then b has it
    send_from(&srv, ida, InputEvent::FocusLost { time: 1110 });
    srv.run(move |k| k.app_window_focus(idb));
    std::thread::sleep(std::time::Duration::from_millis(100));
    for k in 6..=20u32 {
        send_from(&srv, idb, ev(TouchKind::Motion, 1, x + 50.0 + 5.0 * k as f64, y, 1000 + 20 * k));
        send_from(&srv, idb, InputEvent::TouchFrame);
    }
    c.roundtrip();
    assert_eq!(c.app.keys.first(), Some(&(29, true)), "Ctrl went to b: {:?}", c.app.keys);
    assert!(c.app.axis_v120.iter().any(|v| v.1 < 0), "the pinch zoomed: {:?}", c.app.axis_v120);
}

/// A sideways two-finger swipe (the fingers apart along the swipe) is a horizontal scroll
/// only: no Ctrl, no vertical wheel. GIMP zooming on it is GIMP's own binding.
#[test]
fn a_sideways_two_finger_swipe_sends_horizontal_scroll_and_no_ctrl() {
    for dir in [-1.0f64, 1.0] {
        let srv = TestServer::start();
        let mut c = srv.connect();
        let _t = mapped_app(&srv, &mut c, "side.app", 300);
        let ox = origin_x(&srv);
        srv.run(|k| k.set_touch_choices("side.app\tkestrel"));
        let (x0, y) = (ox + 300.0, 600.0);
        touch(&srv, TouchKind::Down, 0, x0, y, 1000);
        touch(&srv, TouchKind::Down, 1, x0 + 120.0, y, 1000);
        for k in 1..=37u32 {
            let d = dir * 250.0 * k as f64 / 37.0;
            two_move(&srv, (x0 + d, y), (x0 + 120.0 + d, y), 1000 + 8 * k);
        }
        send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 0, x: 0.0, y: 0.0, time: 1300 });
        send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 1, x: 0.0, y: 0.0, time: 1300 });
        c.roundtrip();
        assert!(c.app.keys.is_empty(), "no Ctrl: {:?}", c.app.keys);
        assert!(!c.app.axis.is_empty(), "scrolled");
        assert!(c.app.axis_v120.is_empty(), "continuous axis only: {:?}", c.app.axis_v120);
        assert!(c.app.axis.iter().all(|a| a.0 == 1), "horizontal only: {:?}", c.app.axis);
    }
}

/// A fixed-size toplevel with no parent (GTK 3's restore dialog before its main window
/// exists) is a dialog: Back is Esc.
#[test]
fn back_is_esc_in_a_fixed_size_dialog_without_a_parent() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _d = c.map_toplevel_with(300, 150, 0, |t| {
        t.set_min_size(300, 150);
        t.set_max_size(300, 150);
    });
    send(&srv, InputEvent::Back { time: 1 });
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(1, true), (1, false)]);
}

// ---- the hold-back at compositor level ----

/// Two fingers moving fast right after the second landed send no wheel, no touch and no key
/// (Ctrl) in the first 100 ms, for a scroll and for a pinch; the scroll starts after them.
#[test]
fn fast_two_fingers_send_nothing_in_the_first_100ms() {
    for pinch in [false, true] {
        let srv = TestServer::start();
        let mut c = srv.connect();
        let _t = mapped_app(&srv, &mut c, "hold.app", 300);
        let ox = origin_x(&srv);
        srv.run(|k| k.set_touch_choices("hold.app\tkestrel"));
        touch(&srv, TouchKind::Down, 0, ox + 150.0, 600.0, 1000);
        touch(&srv, TouchKind::Down, 1, ox + 300.0, 600.0, 1010);
        for (i, dt) in [10u32, 30, 50, 70, 90].into_iter().enumerate() {
            let d = 40.0 * (i as f64 + 1.0);
            let (a, b) = if pinch { ((ox + 150.0 - d, 600.0), (ox + 300.0 + d, 600.0)) } else { ((ox + 150.0, 600.0 - d), (ox + 300.0, 600.0 - d)) };
            two_move(&srv, a, b, 1010 + dt);
        }
        c.roundtrip();
        assert!(c.app.axis.is_empty(), "pinch={pinch}: no wheel yet: {:?}", c.app.axis);
        assert!(c.app.touch.is_empty(), "pinch={pinch}: no touch: {:?}", c.app.touch);
        assert!(c.app.keys.is_empty(), "pinch={pinch}: no Ctrl yet: {:?}", c.app.keys);
        assert!(c.app.buttons.is_empty());
        assert!(srv.gestures().iter().all(|g| !matches!(g, GestureEvent::Ring { .. })), "{:?}", srv.gestures());
        // the clock releases what was kept
        poll(&srv, 1110);
        c.roundtrip();
        assert!(!c.app.axis.is_empty() || !c.app.keys.is_empty(), "pinch={pinch}: output follows after 100 ms");
    }
}

/// A cancel at 60 ms (the app took the three fingers for itself) leaves nothing sent and no
/// stuck Ctrl or button, and the next touch starts fresh.
#[test]
fn a_cancel_at_60ms_leaves_nothing_sent_and_no_stuck_ctrl() {
    for pinch in [false, true] {
        let srv = TestServer::start();
        let mut c = srv.connect();
        let _t = mapped_app(&srv, &mut c, "hold.app", 300);
        let ox = origin_x(&srv);
        srv.run(|k| k.set_touch_choices("hold.app\tkestrel"));
        touch(&srv, TouchKind::Down, 0, ox + 150.0, 600.0, 1000);
        touch(&srv, TouchKind::Down, 1, ox + 300.0, 600.0, 1010);
        let (a, b) = if pinch { ((ox + 100.0, 600.0), (ox + 350.0, 600.0)) } else { ((ox + 150.0, 500.0), (ox + 300.0, 500.0)) };
        two_move(&srv, a, b, 1040);
        touch(&srv, TouchKind::Cancel, 0, 0.0, 0.0, 1070);
        poll(&srv, 1300);
        c.roundtrip();
        assert!(c.app.axis.is_empty(), "pinch={pinch}: {:?}", c.app.axis);
        assert!(c.app.touch.is_empty(), "pinch={pinch}: {:?}", c.app.touch);
        assert!(c.app.keys.is_empty(), "pinch={pinch}: no Ctrl pressed, so none to stick: {:?}", c.app.keys);
        assert!(c.app.buttons.is_empty(), "pinch={pinch}");
        assert_eq!(buttons_down(&srv), 0);
        // a new gesture works
        touch(&srv, TouchKind::Down, 0, ox + 150.0, 600.0, 2000);
        touch(&srv, TouchKind::Down, 1, ox + 300.0, 600.0, 2010);
        two_move(&srv, (ox + 150.0, 400.0), (ox + 300.0, 400.0), 2150);
        c.roundtrip();
        assert!(!c.app.axis.is_empty(), "pinch={pinch}: a later two-finger scroll still works");
    }
}

// ---- nested desktops ----

/// A scratch file for the helper's report, removed on drop.
struct HelperFile(std::path::PathBuf);

impl HelperFile {
    fn new(name: &str) -> HelperFile {
        HelperFile(std::env::temp_dir().join(format!("kestrel-nested-{}-{name}", std::process::id())))
    }

    /// Atomic rewrite, as the helper does; the compositor looks at the file at most every 50 ms.
    fn write(&self, text: &str) {
        let tmp = self.0.with_extension("tmp");
        std::fs::write(&tmp, text).unwrap();
        std::fs::rename(&tmp, &self.0).unwrap();
    }
}

impl Drop for HelperFile {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.0);
    }
}

/// A nested `plasma` desktop whose one window fills the output; `file` is where its helper
/// would write.
fn nested_server(file: Option<&HelperFile>) -> (TestServer, common::Client, common::Toplevel) {
    nested_server_of("plasma", file)
}

fn nested_server_of(desktop: &'static str, file: Option<&HelperFile>) -> (TestServer, common::Client, common::Toplevel) {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = mapped_app(&srv, &mut c, "kwin.app", 300);
    let path = file.map(|f| f.0.clone());
    srv.run(move |k| {
        k.set_nested(true);
        k.set_nested_name(desktop);
        k.set_nested_path(path);
    });
    c.roundtrip();
    (srv, c, t)
}

fn scroll_two_fingers(srv: &TestServer, x: f64, t0: u32) {
    touch(srv, TouchKind::Down, 0, x, 300.0, t0);
    touch(srv, TouchKind::Down, 1, x + 90.0, 300.0, t0 + 10);
    touch(srv, TouchKind::Motion, 0, x, 200.0, t0 + 120);
    touch(srv, TouchKind::Motion, 1, x + 90.0, 200.0, t0 + 121);
    touch(srv, TouchKind::Motion, 0, x, 100.0, t0 + 140);
    touch(srv, TouchKind::Up, 0, x, 100.0, t0 + 150);
    touch(srv, TouchKind::Up, 1, x + 90.0, 100.0, t0 + 151);
}

/// CLOCK_MONOTONIC in ms, the helper's stamp clock.
fn monotonic_ms() -> u64 {
    let mut ts = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut ts) };
    ts.tv_sec as u64 * 1000 + ts.tv_nsec as u64 / 1_000_000
}

fn pid_line() -> String {
    format!("pid {}\n", std::process::id())
}

#[test]
fn nested_without_a_helper_the_whole_desktop_has_one_choice() {
    // no choice: the desktop's own touch; `desktop:plasma` = kestrel: two fingers scroll
    let (srv, mut c, _t) = nested_server(None);
    scroll_two_fingers(&srv, 60.0, 1000);
    c.roundtrip();
    assert!(c.app.axis.is_empty(), "{:?}", c.app.axis);
    assert!(!c.app.touch.is_empty());

    let (srv, mut c, _t) = nested_server(None);
    srv.run(|k| k.set_touch_choices("desktop:plasma\tkestrel"));
    scroll_two_fingers(&srv, 60.0, 1000);
    c.roundtrip();
    assert!(c.app.touch.is_empty(), "{:?}", c.app.touch);
    assert!(c.app.axis.iter().any(|a| a.0 == 0 && a.1 != 0.0), "wheel events: {:?}", c.app.axis);
}

#[test]
fn nested_without_a_helper_back_is_only_the_back_key() {
    let (srv, mut c, _t) = nested_server(None);
    send(&srv, InputEvent::Back { time: 1 });
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(158, true), (158, false)]);
}

#[test]
fn nested_without_a_helper_the_host_hears_the_desktop_as_the_app() {
    let (srv, mut c, _t) = nested_server(None);
    c.roundtrip();
    std::thread::sleep(std::time::Duration::from_millis(30));
    assert_eq!(srv.focus_apps().last(), Some(&("desktop:plasma".to_string(), "KDE Plasma".to_string(), 0u8)));
}

#[test]
fn nested_the_helpers_windows_give_each_app_its_choice() {
    let f = HelperFile::new("windows");
    // left half an app with a choice, right half one without; the desktop's own choice is not used
    f.write(&format!("v1 1\n{}w 0 0 70 266 wayland left.app\nw 70 0 356 266 wayland right.app\npopup 0\n", pid_line()));
    let (srv, mut c, _t) = nested_server(Some(&f));
    srv.run(|k| k.set_touch_choices("left.app\tkestrel"));
    scroll_two_fingers(&srv, 60.0, 1000); // 60 px = 20 logical: the left app
    c.roundtrip();
    assert!(c.app.touch.is_empty(), "left: no touch: {:?}", c.app.touch);
    assert!(c.app.axis.iter().any(|a| a.1 != 0.0), "left: wheel {:?}", c.app.axis);

    let (srv, mut c, _t) = nested_server(Some(&f));
    srv.run(|k| k.set_touch_choices("left.app\tkestrel"));
    scroll_two_fingers(&srv, 600.0, 1000); // 200 logical: the right app, automatic for Wayland
    c.roundtrip();
    assert!(c.app.axis.is_empty(), "right: {:?}", c.app.axis);
    assert!(!c.app.touch.is_empty(), "right: touch");
}

#[test]
fn nested_the_desktops_size_scales_the_touch_point() {
    // the desktop's logical size is twice Kestrel's window (Plasma at a bigger scale than Kestrel's
    // 1x here): a touch at 43 logical px is at 86 px of the desktop, in the right app (from 70)
    let f = HelperFile::new("scale");
    f.write(&format!("v1 1 852 532\n{}w 0 0 70 532 wayland left.app\nw 70 0 782 532 wayland right.app\npopup 0\n", pid_line()));
    let (srv, mut c, _t) = nested_server(Some(&f));
    srv.run(|k| k.set_touch_choices("left.app\tkestrel"));
    scroll_two_fingers(&srv, 130.0, 1000);
    c.roundtrip();
    assert!(c.app.axis.is_empty(), "right app (automatic, Wayland): {:?}", c.app.axis);
    assert!(!c.app.touch.is_empty());

    // without the size the same touch lands in the left app
    f.write(&format!("v1 2\n{}w 0 0 70 532 wayland left.app\nw 70 0 782 532 wayland right.app\npopup 0\n", pid_line()));
    let (srv, mut c, _t) = nested_server(Some(&f));
    srv.run(|k| k.set_touch_choices("left.app\tkestrel"));
    scroll_two_fingers(&srv, 130.0, 1000);
    c.roundtrip();
    assert!(c.app.touch.is_empty(), "left app: {:?}", c.app.touch);
}

#[test]
fn nested_paste_text_goes_to_the_helper() {
    let f = HelperFile::new("cmd");
    f.write(&format!("v1 1\n{}w 0 0 426 266 wayland a.app\npopup 0\n", pid_line()));
    let cmd = f.0.with_file_name("nested-cmd");
    let _ = std::fs::remove_file(&cmd);
    let (srv, mut c, _t) = nested_server(Some(&f));
    srv.run(|k| k.paste_text("héllo".to_string()));
    std::thread::sleep(std::time::Duration::from_millis(60));
    c.roundtrip();
    let line = std::fs::read_to_string(&cmd).expect("command file");
    let f4: Vec<&str> = line.trim().split(' ').collect();
    assert_eq!((f4[0], f4[2], f4[3]), ("v1", "cp", "aMOpbGxv"), "{line}");
    // (the wait for the ack runs on the event loop's timer, which the headless backend has not: there the keys go at once; the wait is checked on the tablet)
    assert!(c.app.keys.contains(&(110, true)), "Shift+Insert: {:?}", c.app.keys);
    let _ = std::fs::remove_file(&cmd);
}

/// A one-finger drag from `y` of a nested desktop's one Wayland window: what the app got.
fn nested_drag(y: f64, choices: &str) -> common::Client {
    nested_drag_in("gnome", y, choices)
}

fn nested_drag_in(desktop: &'static str, y: f64, choices: &str) -> common::Client {
    let f = HelperFile::new(&format!("header{desktop}{y}{}", choices.len()));
    f.write(&format!("v1 1\n{}w 0 0 426 266 wayland a.app\npopup 0\n", pid_line()));
    let (srv, mut c, _t) = nested_server_of(desktop, Some(&f));
    let choices = choices.to_string();
    srv.run(move |k| k.set_touch_choices(&choices));
    touch(&srv, TouchKind::Down, 0, 200.0, y, 1000);
    for n in 1..=6 {
        touch(&srv, TouchKind::Motion, 0, 200.0, y + 20.0 * n as f64, 1000 + 16 * n);
    }
    touch(&srv, TouchKind::Up, 0, 200.0, y + 120.0, 1120);
    poll(&srv, 1400);
    c.roundtrip();
    c
}

/// A touch that began a window move in the nested GNOME was never ended there (mutter on Xwayland): every click
/// after a drag on a header bar was ignored until Esc. A finger on the header is the mouse (a press, the drag, a
/// release), so the move ends with the release; the same drag in the window's body stays touch.
#[test]
fn nested_a_finger_on_a_wayland_header_is_the_mouse_and_ends_what_it_began() {
    let c = nested_drag(20.0, "");
    assert!(c.app.touch.is_empty(), "no touch for the header: {:?}", c.app.touch);
    assert_eq!(c.app.buttons.iter().filter(|b| b.0 == BTN_LEFT).map(|b| b.1).collect::<Vec<_>>(), vec![true, false], "press then release: {:?}", c.app.buttons);

    let c = nested_drag(300.0, "");
    assert!(c.app.buttons.is_empty(), "{:?}", c.app.buttons);
    let kinds: Vec<_> = c.app.touch.iter().map(|t| t.0.as_str()).collect();
    assert_eq!((kinds.first(), kinds.last()), (Some(&"down"), Some(&"up")), "{kinds:?}");

    // the person's own choice for the app wins
    let c = nested_drag(20.0, "a.app\tplain");
    assert!(c.app.buttons.is_empty(), "{:?}", c.app.buttons);
    assert!(!c.app.touch.is_empty());

    // KDE ends its own moves: the header is a window like any other there
    let c = nested_drag_in("plasma", 20.0, "");
    assert!(c.app.buttons.is_empty(), "{:?}", c.app.buttons);
    assert!(!c.app.touch.is_empty());
}

/// A second finger on a nested GNOME's header makes two fingers (a scroll), not a dead gesture.
#[test]
fn nested_a_second_finger_on_a_header_scrolls() {
    let f = HelperFile::new("header2");
    f.write(&format!("v1 1\n{}w 0 0 426 266 wayland a.app\npopup 0\n", pid_line()));
    let (srv, mut c, _t) = nested_server_of("gnome", Some(&f));
    touch(&srv, TouchKind::Down, 0, 100.0, 20.0, 1000);
    touch(&srv, TouchKind::Down, 1, 190.0, 20.0, 1010);
    touch(&srv, TouchKind::Motion, 0, 100.0, 40.0, 1120);
    touch(&srv, TouchKind::Motion, 1, 190.0, 40.0, 1121);
    touch(&srv, TouchKind::Motion, 0, 100.0, 80.0, 1140);
    touch(&srv, TouchKind::Up, 0, 100.0, 80.0, 1150);
    c.roundtrip();
    assert!(c.app.touch.is_empty(), "{:?}", c.app.touch);
    assert!(c.app.axis.iter().any(|a| a.1 != 0.0), "two fingers scroll: {:?}", c.app.axis);
}

#[test]
fn nested_an_x11_window_is_automatically_kestrels() {
    let f = HelperFile::new("x11");
    f.write(&format!("v1 1\n{}w 0 0 426 266 x11 old.app\npopup 0\n", pid_line()));
    let (srv, mut c, _t) = nested_server(Some(&f));
    scroll_two_fingers(&srv, 60.0, 1000);
    c.roundtrip();
    assert!(c.app.touch.is_empty());
    assert!(c.app.axis.iter().any(|a| a.1 != 0.0));
}

#[test]
fn nested_back_is_esc_while_the_helper_says_a_popup_is_open() {
    let f = HelperFile::new("popup");
    f.write(&format!("v1 1\n{}w 0 0 426 266 wayland a.app\npopup 1\n", pid_line()));
    let (srv, mut c, _t) = nested_server(Some(&f));
    send(&srv, InputEvent::Back { time: 1 });
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(1, true), (1, false)], "Esc");
    // the menu closed: the next report says so
    std::thread::sleep(std::time::Duration::from_millis(80));
    f.write(&format!("v1 2\n{}w 0 0 426 266 wayland a.app\npopup 0\n", pid_line()));
    std::thread::sleep(std::time::Duration::from_millis(60)); // the file is looked at every 50 ms
    c.app.keys.clear();
    send(&srv, InputEvent::Back { time: 2 });
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(158, true), (158, false)], "Back");
}

#[test]
fn nested_the_front_window_is_the_app_the_host_hears_of() {
    let f = HelperFile::new("front");
    f.write(&format!("v1 1\n{}w 0 0 426 30 wayland plasmashell\nw 0 30 426 236 x11 org.kde.kcalc\npopup 0\n", pid_line()));
    let (srv, mut c, _t) = nested_server(Some(&f));
    c.roundtrip();
    std::thread::sleep(std::time::Duration::from_millis(30));
    assert_eq!(srv.focus_apps().last(), Some(&("org.kde.kcalc".to_string(), String::new(), 1u8)));
}

#[test]
fn nested_a_dead_helper_means_the_reduced_set() {
    let f = HelperFile::new("dead");
    // a crash: the file stays, its process is gone
    f.write("v1 1\npid 2147483647\nw 0 0 70 266 wayland left.app\npopup 1\n");
    let (srv, mut c, _t) = nested_server(Some(&f));
    srv.run(|k| k.set_touch_choices("left.app\tkestrel"));
    send(&srv, InputEvent::Back { time: 1 });
    scroll_two_fingers(&srv, 60.0, 1000);
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(158, true), (158, false)], "no Esc from stale data");
    assert!(c.app.axis.is_empty(), "left.app's choice is not used: {:?}", c.app.axis);
    assert_eq!(srv.focus_apps().last().map(|a| a.0.clone()), Some("desktop:plasma".to_string()));
}

#[test]
fn nested_a_helper_that_goes_away_is_noticed_within_two_seconds() {
    let f = HelperFile::new("gone");
    f.write(&format!("v1 1\n{}w 0 0 426 266 wayland a.app\npopup 1\n", pid_line()));
    let (srv, mut c, _t) = nested_server(Some(&f));
    send(&srv, InputEvent::Back { time: 1 });
    c.roundtrip();
    assert_eq!(c.app.keys.last(), Some(&(1, false)));
    c.app.keys.clear();
    std::fs::remove_file(&f.0).unwrap();
    std::thread::sleep(std::time::Duration::from_millis(1100));
    send(&srv, InputEvent::Back { time: 2 });
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(158, true), (158, false)]);
}

#[test]
fn nested_a_missing_file_is_the_reduced_set() {
    let f = HelperFile::new("missing");
    let (srv, mut c, _t) = nested_server(Some(&f));
    send(&srv, InputEvent::Back { time: 1 });
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(158, true), (158, false)]);
}

#[test]
fn nested_an_idle_desktop_stays_right() {
    // nothing is written for a while (the file's age says nothing): the data is used while its process lives
    let f = HelperFile::new("idle");
    f.write(&format!("v1 1\n{}w 0 0 70 266 wayland left.app\npopup 0\n", pid_line()));
    let (srv, mut c, _t) = nested_server(Some(&f));
    srv.run(|k| k.set_touch_choices("left.app\tkestrel"));
    std::thread::sleep(std::time::Duration::from_millis(1200));
    scroll_two_fingers(&srv, 60.0, 1000);
    c.roundtrip();
    assert!(c.app.touch.is_empty());
    assert!(c.app.axis.iter().any(|a| a.1 != 0.0));
}

#[test]
fn nested_selection_changed_during_a_gesture_reaches_the_sink() {
    use std::sync::{mpsc, Arc, Mutex};
    use std::time::Duration;
    let f = HelperFile::new("sel");
    f.write(&format!("v1 1\n{}w 0 0 426 266 wayland a.app\npopup 0\n", pid_line()));
    let (srv, mut c, _t) = nested_server(Some(&f));
    let (tx, rx) = mpsc::channel();
    let tx = Mutex::new(tx);
    srv.run(move |k| k.clipboard.selection_sink = Some(Arc::new(move |r, x, y, t| { let _ = tx.lock().unwrap().send((r, x, y, t)); })));
    // a double tap; the word is selected a moment after it (b64 of "hello")
    for (id, t) in [(1, 1000), (2, 1120)] {
        touch(&srv, TouchKind::Down, id, 60.0, 60.0, t);
        touch(&srv, TouchKind::Up, id, 60.0, 60.0, t + 40);
    }
    let now = monotonic_ms();
    f.write(&format!("v1 2\n{}w 0 0 426 266 wayland a.app\npopup 0\nsel {} aGVsbG8=\n", pid_line(), now));
    let (_, _, _, text) = rx.recv_timeout(Duration::from_secs(5)).expect("a selection event");
    assert_eq!(text, "hello");
    c.roundtrip();
}

#[test]
fn nested_selection_without_a_helper_or_before_the_gesture_gives_no_bubble() {
    use std::sync::{mpsc, Arc, Mutex};
    use std::time::Duration;
    for helper in [false, true] {
        let f = HelperFile::new("nosel");
        // an old selection (stamp 1): not from this gesture
        f.write(&format!("v1 1\n{}w 0 0 426 266 wayland a.app\npopup 0\nsel 1 b2xk\n", pid_line()));
        let (srv, _c, _t) = nested_server(helper.then_some(&f));
        let (tx, rx) = mpsc::channel();
        let tx = Mutex::new(tx);
        srv.run(move |k| k.clipboard.selection_sink = Some(Arc::new(move |r, x, y, t| { let _ = tx.lock().unwrap().send((r, x, y, t)); })));
        for (id, t) in [(1, 1000), (2, 1120)] {
            touch(&srv, TouchKind::Down, id, 60.0, 60.0, t);
            touch(&srv, TouchKind::Up, id, 60.0, 60.0, t + 40);
        }
        assert!(rx.recv_timeout(Duration::from_millis(500)).is_err(), "helper={helper}");
    }
}

#[test]
fn nested_a_cleared_selection_before_the_word_does_not_end_the_wait() {
    use std::sync::{mpsc, Arc, Mutex};
    use std::time::Duration;
    let f = HelperFile::new("selclear");
    f.write(&format!("v1 1\n{}w 0 0 426 266 wayland a.app\npopup 0\n", pid_line()));
    let (srv, _c, _t) = nested_server(Some(&f));
    let (tx, rx) = mpsc::channel();
    let tx = Mutex::new(tx);
    srv.run(move |k| k.clipboard.selection_sink = Some(Arc::new(move |r, x, y, t| { let _ = tx.lock().unwrap().send((r, x, y, t)); })));
    for (id, t) in [(1, 1000), (2, 1120)] {
        touch(&srv, TouchKind::Down, id, 60.0, 60.0, t);
        touch(&srv, TouchKind::Up, id, 60.0, 60.0, t + 40);
    }
    // GTK clears the selection, then sets the word: the empty text comes first
    f.write(&format!("v1 2\n{}w 0 0 426 266 wayland a.app\npopup 0\nsel {} \n", pid_line(), monotonic_ms()));
    std::thread::sleep(Duration::from_millis(70));
    f.write(&format!("v1 3\n{}w 0 0 426 266 wayland a.app\npopup 0\nsel {} aGVsbG8=\n", pid_line(), monotonic_ms()));
    assert_eq!(rx.recv_timeout(Duration::from_secs(5)).expect("the word's event").3, "hello");
}

/// A key the desktop's helper bound (XFCE's application shortcuts) goes to the helper, not to the window;
/// with no helper reading, or another key, the window gets it.
#[test]
fn desktop_shortcut_goes_to_its_helper() {
    let dir = std::env::temp_dir().join(format!("kestrel-input-shortcuts-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(dir.join("shortcuts"), "v1\n<Super>t\n").unwrap();
    let fifo = dir.join("shortcut-run");
    let c_fifo = std::ffi::CString::new(fifo.to_str().unwrap()).unwrap();
    assert_eq!(unsafe { libc::mkfifo(c_fifo.as_ptr(), 0o600) }, 0);
    let srv = TestServer::start();
    let d = dir.clone();
    srv.run(move |k| k.set_user_shortcuts_dir(Some(&d)));
    let mut c = srv.connect();
    let _t = c.map_toplevel(100, 100, 0);
    // Super (125) + T (20), no helper reading: the window gets every key
    for (code, pressed, time) in [(125, true, 1), (20, true, 2), (20, false, 3), (125, false, 4)] {
        send(&srv, InputEvent::Key { code, pressed, time });
    }
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(125, true), (20, true), (20, false), (125, false)]);
    c.app.keys.clear();
    // the helper reads: T's press (and a repeat of it) and its release are not the window's, one line arrives
    let fd = unsafe { libc::open(c_fifo.as_ptr(), libc::O_RDONLY | libc::O_NONBLOCK) };
    assert!(fd >= 0);
    for (code, pressed, time) in [(125, true, 5), (20, true, 6), (20, true, 7), (20, false, 8), (125, false, 9)] {
        send(&srv, InputEvent::Key { code, pressed, time });
    }
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(125, true), (125, false)]);
    let mut buf = [0u8; 64];
    let n = unsafe { libc::read(fd, buf.as_mut_ptr().cast(), buf.len()) };
    assert_eq!(&buf[..n.max(0) as usize], b"<Super>t\n");
    c.app.keys.clear();
    // T alone is not bound
    send(&srv, InputEvent::Key { code: 20, pressed: true, time: 10 });
    send(&srv, InputEvent::Key { code: 20, pressed: false, time: 11 });
    c.roundtrip();
    assert_eq!(c.app.keys, vec![(20, true), (20, false)]);
    unsafe { libc::close(fd) };
    let _ = std::fs::remove_dir_all(&dir);
}

/// A window that asked for every key (XFCE's dialog that records a shortcut) gets one the desktop bound, and Kestrel's
/// own, until it lets go; the release of a key taken before it asked is still not its.
#[test]
fn a_window_that_records_a_shortcut_gets_a_bound_one() {
    use wayland_protocols::wp::keyboard_shortcuts_inhibit::zv1::client::zwp_keyboard_shortcuts_inhibit_manager_v1::ZwpKeyboardShortcutsInhibitManagerV1;
    let dir = std::env::temp_dir().join(format!("kestrel-input-record-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(dir.join("shortcuts"), "v1\n<Super>t\n").unwrap();
    let c_fifo = std::ffi::CString::new(dir.join("shortcut-run").to_str().unwrap()).unwrap();
    assert_eq!(unsafe { libc::mkfifo(c_fifo.as_ptr(), 0o600) }, 0);
    let fd = unsafe { libc::open(c_fifo.as_ptr(), libc::O_RDONLY | libc::O_NONBLOCK) };
    assert!(fd >= 0);
    let srv = TestServer::start();
    let d = dir.clone();
    srv.run(move |k| k.set_user_shortcuts_dir(Some(&d)));
    let mut c = srv.connect();
    let ki: ZwpKeyboardShortcutsInhibitManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let t = c.map_toplevel(100, 100, 0);
    let keys = |c: &mut common::Client, l: &[(u32, bool)]| {
        for (code, pressed) in l {
            send(&srv, InputEvent::Key { code: *code, pressed: *pressed, time: 1 });
        }
        c.roundtrip();
        std::mem::take(&mut c.app.keys)
    };
    // the dialog opens while T is held
    assert_eq!(keys(&mut c, &[(125, true), (20, true)]), vec![(125, true)]);
    let inhibitor = ki.inhibit_shortcuts(&t.surface, &c.seat, &c.qh, ());
    c.roundtrip();
    assert_eq!(keys(&mut c, &[(20, false), (125, false)]), vec![(125, false)]);
    let all = [(125, true), (20, true), (20, false), (103, true), (103, false), (125, false)];
    assert_eq!(keys(&mut c, &all), all.to_vec());
    inhibitor.destroy();
    c.roundtrip();
    assert_eq!(keys(&mut c, &all), vec![(125, true), (125, false)]);
    let mut buf = [0u8; 64];
    let n = unsafe { libc::read(fd, buf.as_mut_ptr().cast(), buf.len()) };
    assert_eq!(&buf[..n.max(0) as usize], b"<Super>t\n<Super>t\n");
    unsafe { libc::close(fd) };
    let _ = std::fs::remove_dir_all(&dir);
}

/// A Wayland app that takes no touch (no wl_touch: Wine's Wayland driver) gets a one-finger drag
/// as the mouse: a press where the finger landed, motion, a release. Before, the drag went out as
/// touch and reached nobody, so a Windows program's title bar could not be dragged.
#[test]
fn an_app_without_touch_gets_a_finger_drag_as_the_mouse() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    c.touch.release();
    let _t = c.map_toplevel(200, 200, 0);
    let p = srv.last_scene().layers[0].dst.loc;
    let (x, y) = (p.x as f64 + 20.0, p.y as f64 + 30.0);
    touch(&srv, TouchKind::Down, 0, x, y, 1);
    touch(&srv, TouchKind::Motion, 0, x + 30.0, y, 2);
    touch(&srv, TouchKind::Motion, 0, x + 60.0, y, 3);
    touch(&srv, TouchKind::Up, 0, x + 60.0, y, 4);
    c.roundtrip();
    assert!(c.app.touch.is_empty(), "no touch: {:?}", c.app.touch);
    assert_eq!(c.app.buttons, vec![(BTN_LEFT, true), (BTN_LEFT, false)]);
    assert_eq!(c.app.pointer_enter.first().map(|e| (e.1, e.2)), Some((20.0, 30.0)), "pressed where the finger landed");
    assert_eq!(c.app.pointer_motion.last(), Some(&(80.0, 30.0)));
    // a tap is still a click
    c.app.buttons.clear();
    tap(&srv, 0, x, y, 400, 2);
    c.roundtrip();
    assert_eq!(c.app.buttons, vec![(BTN_LEFT, true), (BTN_LEFT, false)]);
}

/// Wine's title bar: a press there, then `xdg_toplevel.move` with that press's serial; the finger
/// that pressed moves the window.
#[test]
fn a_finger_drags_the_title_bar_of_an_app_without_touch() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    c.touch.release();
    let t = c.map_toplevel(200, 200, 0);
    let p = srv.last_scene().layers[0].dst.loc;
    let (x, y) = (p.x as f64 + 20.0, p.y as f64 + 10.0);
    touch(&srv, TouchKind::Down, 0, x, y, 1);
    touch(&srv, TouchKind::Motion, 0, x + 30.0, y, 2);
    c.roundtrip();
    assert_eq!(c.app.buttons, vec![(BTN_LEFT, true)]);
    t.toplevel._move(&c.seat, c.app.button_serial);
    c.roundtrip();
    touch(&srv, TouchKind::Motion, 0, x + 130.0, y + 50.0, 3);
    touch(&srv, TouchKind::Up, 0, x + 130.0, y + 50.0, 4);
    c.roundtrip();
    let q = srv.last_scene().layers[0].dst.loc;
    assert!(q.x - p.x >= 90 && q.y - p.y >= 40, "moved by the finger: {p:?} -> {q:?}");
}

/// An app with touch (GTK, Qt) still gets a drag as touch.
#[test]
fn an_app_with_touch_still_gets_a_drag_as_touch() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = c.map_toplevel(200, 200, 0);
    let p = srv.last_scene().layers[0].dst.loc;
    let (x, y) = (p.x as f64 + 20.0, p.y as f64 + 30.0);
    touch(&srv, TouchKind::Down, 0, x, y, 1);
    touch(&srv, TouchKind::Motion, 0, x + 30.0, y, 2);
    touch(&srv, TouchKind::Up, 0, x + 30.0, y, 3);
    c.roundtrip();
    assert_eq!(c.app.touch.iter().map(|t| t.0.as_str()).collect::<Vec<_>>(), vec!["down", "motion", "up"]);
    assert!(c.app.buttons.is_empty());
}
