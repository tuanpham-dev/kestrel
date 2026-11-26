//! The clipboard bridge.
mod common;

use std::{io::Read, os::fd::AsFd, sync::{mpsc, Arc, Mutex}, time::Duration};

use common::TestServer;

#[test]
fn host_text_reaches_linux_and_linux_copy_reaches_host_without_echo() {
    let srv = TestServer::start();
    let (tx, rx) = mpsc::channel::<String>();
    let tx = Mutex::new(tx);
    srv.run(move |k| k.clipboard.sink = Some(Arc::new(move |t| { let _ = tx.lock().unwrap().send(t); })));
    let mut c = srv.connect();
    let dev = c.ddm.get_data_device(&c.seat, &c.qh, ());
    let _t = c.map_toplevel(100, 100, 0);
    // Android -> Linux
    srv.run(|k| k.set_host_clipboard("từ Android 📋".into()));
    c.roundtrip();
    let offer = c.app.selection.clone().expect("selection offered");
    let mimes = c.app.offers.iter().find(|(o, _)| o == &offer).unwrap().1.clone();
    assert!(mimes.iter().any(|m| m == "text/plain;charset=utf-8"));
    let (mut rd, wr) = std::os::unix::net::UnixStream::pair().unwrap();
    offer.receive("text/plain;charset=utf-8".into(), wr.as_fd());
    drop(wr);
    c.roundtrip();
    let mut got = String::new();
    rd.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
    rd.read_to_string(&mut got).unwrap();
    assert_eq!(got, "từ Android 📋");
    assert!(rx.try_recv().is_err(), "a host offer is not sent back to the host");
    // Linux -> Android
    let src = c.ddm.create_data_source(&c.qh, ());
    src.offer("text/plain;charset=utf-8".into());
    c.app.source_payload = "from Linux".as_bytes().to_vec();
    dev.set_selection(Some(&src), 0);
    c.roundtrip();
    c.roundtrip(); // answers the compositor's send request
    assert_eq!(rx.recv_timeout(Duration::from_secs(5)).unwrap(), "from Linux");
    // the host echoing it back (focus regained) does not replace the client's selection
    let before = c.app.selection_events;
    srv.run(|k| k.set_host_clipboard("from Linux".into()));
    c.roundtrip();
    assert_eq!(c.app.selection_events, before);
}

// ---- the selection gesture and paste ----

use kestrel_compositor::input::{InputEvent, TouchKind};
use wayland_protocols::wp::primary_selection::zv1::client::zwp_primary_selection_device_manager_v1::ZwpPrimarySelectionDeviceManagerV1;

fn touch(srv: &TestServer, kind: TouchKind, id: i32, x: f64, y: f64, time: u32) {
    srv.run(move |k| {
        k.handle_input(InputEvent::Touch { kind, id, x, y, time });
        k.handle_input(InputEvent::TouchFrame);
    });
}

/// Two quick taps at the window's top left: a double tap (output pixels: the tests' scale is 3).
fn double_tap(srv: &TestServer) {
    let p = srv.last_scene().layers[0].dst.loc;
    let (x, y) = (p.x as f64 * 3.0 + 60.0, p.y as f64 * 3.0 + 60.0);
    touch(srv, TouchKind::Down, 1, x, y, 1000);
    touch(srv, TouchKind::Up, 1, x, y, 1040);
    touch(srv, TouchKind::Down, 2, x, y, 1120);
    touch(srv, TouchKind::Up, 2, x, y, 1160);
}

struct Primary {
    c: common::Client,
    pdm: ZwpPrimarySelectionDeviceManagerV1,
    dev: wayland_protocols::wp::primary_selection::zv1::client::zwp_primary_selection_device_v1::ZwpPrimarySelectionDeviceV1,
}

fn primary_client(srv: &TestServer) -> Primary {
    let mut c = srv.connect();
    let pdm: ZwpPrimarySelectionDeviceManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let dev = pdm.get_device(&c.seat, &c.qh, ());
    let _t = c.map_toplevel(200, 200, 0);
    Primary { c, pdm, dev }
}

impl Primary {
    /// The app selects text: it offers it as the primary selection.
    fn select(&mut self, text: &str) {
        let src = self.pdm.create_source(&self.c.qh, ());
        src.offer("text/plain;charset=utf-8".into());
        self.c.app.source_payload = text.as_bytes().to_vec();
        self.dev.set_selection(Some(&src), 0);
        self.c.roundtrip();
    }
}

fn selection_events(srv: &TestServer) -> mpsc::Receiver<(u32, i32, i32, String)> {
    let (tx, rx) = mpsc::channel();
    let tx = Mutex::new(tx);
    srv.run(move |k| k.clipboard.selection_sink = Some(Arc::new(move |r, x, y, t| { let _ = tx.lock().unwrap().send((r, x, y, t)); })));
    rx
}

#[test]
fn a_selection_made_during_a_double_tap_gives_one_event_with_its_text() {
    let srv = TestServer::start();
    let rx = selection_events(&srv);
    let mut p = primary_client(&srv);
    double_tap(&srv);
    p.c.roundtrip(); // the app got the double click and selects the word
    p.select("word");
    p.c.roundtrip();
    let (_, x, y, text) = rx.recv_timeout(Duration::from_secs(5)).expect("a selection event");
    assert_eq!(text, "word");
    assert!(x > 0 && y > 0);
    assert!(rx.recv_timeout(Duration::from_millis(300)).is_err(), "exactly one");
}

#[test]
fn no_new_or_an_empty_selection_gives_no_event() {
    let srv = TestServer::start();
    let rx = selection_events(&srv);
    let mut p = primary_client(&srv);
    // set before the gesture, not by it
    p.select("old");
    // longer than the double tap's own span (the tests' event times are made up)
    std::thread::sleep(Duration::from_millis(250));
    double_tap(&srv);
    p.c.roundtrip();
    assert!(rx.recv_timeout(Duration::from_millis(400)).is_err(), "a selection older than the gesture");
    // an empty selection made by the next gesture
    touch(&srv, TouchKind::Down, 3, 100.0, 100.0, 5000);
    touch(&srv, TouchKind::Up, 3, 100.0, 100.0, 5040);
    touch(&srv, TouchKind::Down, 4, 100.0, 100.0, 5120);
    touch(&srv, TouchKind::Up, 4, 100.0, 100.0, 5160);
    p.select("");
    assert!(rx.recv_timeout(Duration::from_millis(400)).is_err(), "an empty selection");
}

#[test]
fn a_selection_that_comes_a_little_after_the_gesture_is_still_seen() {
    let srv = TestServer::start();
    let rx = selection_events(&srv);
    let mut p = primary_client(&srv);
    double_tap(&srv);
    std::thread::sleep(Duration::from_millis(80));
    p.select("late");
    assert_eq!(rx.recv_timeout(Duration::from_secs(5)).unwrap().3, "late");
}

#[test]
fn a_selection_long_after_the_gesture_is_not() {
    let srv = TestServer::start();
    let rx = selection_events(&srv);
    let mut p = primary_client(&srv);
    double_tap(&srv);
    std::thread::sleep(Duration::from_millis(400));
    p.select("too late");
    assert!(rx.recv_timeout(Duration::from_millis(400)).is_err());
}

#[test]
fn paste_text_offers_both_selections_and_sends_shift_insert() {
    let srv = TestServer::start();
    let mut p = primary_client(&srv);
    let dev = p.c.ddm.get_data_device(&p.c.seat, &p.c.qh, ());
    let _ = dev;
    p.c.roundtrip();
    let (tx, rx) = mpsc::channel();
    srv.run(move |k| {
        k.paste_text("pasted ✓".into());
        use smithay::wayland::selection::{data_device::current_data_device_selection_userdata as cd, primary_selection::current_primary_selection_userdata as cp};
        let both = matches!(cd(&k.seat).as_deref(), Some(kestrel_compositor::clipboard::SelData::Bytes(b)) if b.as_slice() == "pasted ✓".as_bytes())
            && matches!(cp(&k.seat).as_deref(), Some(kestrel_compositor::clipboard::SelData::Bytes(b)) if b.as_slice() == "pasted ✓".as_bytes());
        tx.send(both).unwrap();
    });
    assert!(rx.recv().unwrap(), "the text is on the clipboard and the primary selection");
    p.c.roundtrip();
    assert_eq!(p.c.app.keys, vec![(42, true), (110, true), (110, false), (42, false)]);
    // and a Wayland client can read the clipboard
    let offer = p.c.app.selection.clone().expect("clipboard offered");
    let (mut rd, wr) = std::os::unix::net::UnixStream::pair().unwrap();
    offer.receive("text/plain;charset=utf-8".into(), wr.as_fd());
    drop(wr);
    p.c.roundtrip();
    let mut got = String::new();
    rd.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
    rd.read_to_string(&mut got).unwrap();
    assert_eq!(got, "pasted ✓");
}

#[test]
fn paste_text_lets_go_of_held_modifiers() {
    let srv = TestServer::start();
    let mut p = primary_client(&srv);
    let dev = p.c.ddm.get_data_device(&p.c.seat, &p.c.qh, ());
    let _ = dev;
    p.c.roundtrip();
    // Ctrl (29) is held, as latched on the key row
    srv.run(|k| {
        k.handle_input(kestrel_compositor::input::InputEvent::Key { code: 29, pressed: true, time: 1 });
        k.paste_text("x".into());
    });
    p.c.roundtrip();
    let keys = p.c.app.keys.clone();
    let i = keys.iter().position(|k| *k == (42, true)).expect("Shift down");
    // Ctrl is released before Shift goes down and pressed again after Shift is up
    assert!(keys[..i].contains(&(29, false)), "{keys:?}");
    assert_eq!(&keys[i..i + 4], &[(42, true), (110, true), (110, false), (42, false)], "{keys:?}");
    assert_eq!(keys.last(), Some(&(29, true)), "{keys:?}");
}

#[test]
fn a_second_gesture_inside_the_wait_takes_over_the_event() {
    let srv = TestServer::start();
    let rx = selection_events(&srv);
    let mut p = primary_client(&srv);
    double_tap(&srv);
    std::thread::sleep(Duration::from_millis(50));
    // a second double tap, further along, before the first one's wait is over
    let q = srv.last_scene().layers[0].dst.loc;
    let (x, y) = (q.x as f64 * 3.0 + 150.0, q.y as f64 * 3.0 + 150.0);
    touch(&srv, TouchKind::Down, 5, x, y, 1300);
    touch(&srv, TouchKind::Up, 5, x, y, 1340);
    touch(&srv, TouchKind::Down, 6, x, y, 1420);
    touch(&srv, TouchKind::Up, 6, x, y, 1460);
    p.select("second");
    let (_, ex, ey, text) = rx.recv_timeout(Duration::from_secs(5)).expect("an event");
    assert_eq!(text, "second");
    assert!(ex >= q.x * 3 + 120 && ey >= q.y * 3 + 120, "at the second gesture ({ex}, {ey})");
    assert!(rx.recv_timeout(Duration::from_millis(400)).is_err(), "exactly one");
}
