//! Pointer lock and confinement for games (zwp_pointer_constraints_v1, zwp_relative_pointer_v1).
mod common;

use common::TestServer;
use kestrel_compositor::input::{InputEvent, BTN_LEFT};
use wayland_client::Proxy;
use wayland_protocols::wp::{
    pointer_constraints::zv1::client::{zwp_confined_pointer_v1, zwp_locked_pointer_v1, zwp_pointer_constraints_v1},
    relative_pointer::zv1::client::{zwp_relative_pointer_manager_v1, zwp_relative_pointer_v1},
};

fn send(srv: &TestServer, ev: InputEvent) {
    srv.run(move |k| k.handle_input(ev));
}

/// A focused 200×200 window under the pointer at (20, 20) inside it; returns its output origin.
fn setup(srv: &TestServer, c: &mut common::Client) -> (common::Toplevel, f64, f64) {
    let t = c.map_toplevel(200, 200, 0);
    let p = srv.last_scene().layers.iter().find(|l| l.surface.protocol_id() == t.surface.id().protocol_id()).unwrap().dst.loc;
    let (ox, oy) = (p.x as f64, p.y as f64);
    send(srv, InputEvent::PointerMotion { x: ox + 20.0, y: oy + 20.0, time: 1 });
    c.roundtrip();
    (t, ox, oy)
}

fn relative(c: &mut common::Client) -> zwp_relative_pointer_v1::ZwpRelativePointerV1 {
    let m: zwp_relative_pointer_manager_v1::ZwpRelativePointerManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    m.get_relative_pointer(&c.pointer, &c.qh, ())
}

#[test]
fn lock_holds_pointer_still_sends_relative_and_asks_for_capture() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, ox, oy) = setup(&srv, &mut c);
    let _rel = relative(&mut c);
    let pc: zwp_pointer_constraints_v1::ZwpPointerConstraintsV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let _lock: zwp_locked_pointer_v1::ZwpLockedPointerV1 =
        pc.lock_pointer(&t.surface, &c.pointer, None, zwp_pointer_constraints_v1::Lifetime::Persistent, &c.qh, ());
    t.surface.commit();
    c.roundtrip();
    assert_eq!(c.app.constraint_events, vec!["locked"]);
    assert_eq!(srv.captures(), vec![Some(0)], "the desktop window captures the mouse");

    // captured mouse: raw movement only, the pointer stays at (20, 20)
    let before = c.app.pointer_motion.len();
    send(&srv, InputEvent::PointerRelative { dx: 7.0, dy: -3.0, time: 2 });
    // an absolute position (mouse not yet captured) does not move it either
    send(&srv, InputEvent::PointerMotion { x: ox + 90.0, y: oy + 50.0, time: 3 });
    c.roundtrip();
    assert_eq!(c.app.relative, vec![(7.0, -3.0), (70.0, 30.0)]);
    assert_eq!(c.app.pointer_motion.len(), before, "no wl_pointer motion while locked");

    // the window losing focus gives the pointer back and ends the capture
    send(&srv, InputEvent::FocusLost { time: 4 });
    c.roundtrip();
    assert_eq!(c.app.constraint_events, vec!["locked", "unlocked"]);
    assert_eq!(srv.captures(), vec![Some(0), None]);
    send(&srv, InputEvent::PointerMotion { x: ox + 30.0, y: oy + 30.0, time: 5 });
    c.roundtrip();
    assert_eq!(c.app.pointer_motion.last(), Some(&(30.0, 30.0)), "moves again");
    assert_eq!(c.app.constraint_events, vec!["locked", "unlocked"], "hovering does not lock again");
    assert_eq!(srv.captures(), vec![Some(0), None]);
    // a persistent lock comes back once the user works in the window again
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 6 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 7 });
    c.roundtrip();
    assert_eq!(c.app.constraint_events, vec!["locked", "unlocked", "locked"]);
    assert_eq!(srv.captures().last(), Some(&Some(0)));
}

#[test]
fn destroying_the_lock_ends_the_capture() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _, _) = setup(&srv, &mut c);
    let pc: zwp_pointer_constraints_v1::ZwpPointerConstraintsV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let lock = pc.lock_pointer(&t.surface, &c.pointer, None, zwp_pointer_constraints_v1::Lifetime::Oneshot, &c.qh, ());
    c.roundtrip();
    assert_eq!(srv.captures(), vec![Some(0)]);
    lock.destroy();
    c.roundtrip();
    assert_eq!(srv.captures(), vec![Some(0), None]);
}

#[test]
fn confinement_keeps_pointer_in_the_surface() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, ox, oy) = setup(&srv, &mut c);
    let pc: zwp_pointer_constraints_v1::ZwpPointerConstraintsV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let _conf: zwp_confined_pointer_v1::ZwpConfinedPointerV1 =
        pc.confine_pointer(&t.surface, &c.pointer, None, zwp_pointer_constraints_v1::Lifetime::Persistent, &c.qh, ());
    c.roundtrip();
    assert_eq!(c.app.constraint_events, vec!["confined"]);
    assert!(srv.captures().is_empty(), "a confinement needs no capture");
    // inside: moves
    send(&srv, InputEvent::PointerMotion { x: ox + 150.0, y: oy + 40.0, time: 2 });
    // past the right edge: slides along it (y follows, x stays)
    send(&srv, InputEvent::PointerMotion { x: ox + 260.0, y: oy + 60.0, time: 3 });
    c.roundtrip();
    assert_eq!(c.app.pointer_motion.last(), Some(&(150.0, 60.0)));
    assert!(c.app.pointer_enter.len() == 1, "never left the surface");
}

#[test]
fn lock_ends_when_the_keyboard_goes_to_another_window() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _, _) = setup(&srv, &mut c);
    let pc: zwp_pointer_constraints_v1::ZwpPointerConstraintsV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let _lock = pc.lock_pointer(&t.surface, &c.pointer, None, zwp_pointer_constraints_v1::Lifetime::Persistent, &c.qh, ());
    c.roundtrip();
    assert_eq!(c.app.constraint_events, vec!["locked"]);
    // another app maps a window, which takes the keyboard
    let mut d = srv.connect();
    let _other = d.map_toplevel(100, 100, 0x00ff00);
    d.roundtrip();
    c.roundtrip();
    assert_eq!(c.app.constraint_events, vec!["locked", "unlocked"]);
    assert_eq!(srv.captures(), vec![Some(0), None]);
}

/// The pointer leaving a surface whose confinement is active, onto a subsurface over it (Wine's
/// window menu over a window that clips the cursor): smithay reports the removal from inside the
/// pointer's motion, which holds the pointer's lock. Taking the pointer's focus there again waited
/// on that lock for ever and the compositor stopped. The input goes on being handled.
#[test]
fn leaving_a_confined_surface_for_its_subsurface_does_not_stop_the_compositor() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, ox, oy) = setup(&srv, &mut c);
    let pc: zwp_pointer_constraints_v1::ZwpPointerConstraintsV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let _conf: zwp_confined_pointer_v1::ZwpConfinedPointerV1 =
        pc.confine_pointer(&t.surface, &c.pointer, None, zwp_pointer_constraints_v1::Lifetime::Oneshot, &c.qh, ());
    c.roundtrip();
    assert_eq!(c.app.constraint_events, vec!["confined"]);
    let child = c.compositor.create_surface(&c.qh, ());
    let sub = c.subcompositor.get_subsurface(&child, &t.surface, &c.qh, ());
    sub.set_desync();
    sub.set_position(50, 50);
    let b = c.buffer(100, 100, 0xff00);
    child.attach(Some(&b), 0, 0);
    child.commit();
    t.surface.commit();
    c.roundtrip();
    srv.run(|k| k.render_if_dirty());
    // onto the menu: the window's confinement ends, the menu has the pointer
    let (tx, rx) = std::sync::mpsc::channel();
    std::thread::scope(|s| {
        s.spawn(|| {
            send(&srv, InputEvent::PointerMotion { x: ox + 80.0, y: oy + 80.0, time: 2 });
            srv.run(|_| {});
            let _ = tx.send(());
        });
        let done = rx.recv_timeout(std::time::Duration::from_secs(5)).is_ok();
        if !done {
            // the server thread is stuck and cannot be joined: end the test process (a failure)
            eprintln!("the compositor stopped handling input");
            std::process::abort();
        }
    });
    c.roundtrip();
    assert_eq!(c.app.constraint_events, vec!["confined", "unconfined"]);
    assert_eq!(c.app.pointer_enter.last().map(|e| e.0), Some(child.id().protocol_id()));
}
