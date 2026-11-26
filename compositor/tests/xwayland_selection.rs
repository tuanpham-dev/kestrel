//! The X11 selection bridge, as far as it needs no Xwayland (the host harness starts none;
//! the two end-to-end directions are tablet checks).
mod common;

use std::{
    io::Read,
    os::fd::AsFd,
    sync::{mpsc, Arc, Mutex},
    time::Duration,
};

use common::TestServer;
use kestrel_compositor::clipboard::SelData;
use smithay::wayland::selection::{
    data_device::current_data_device_selection_userdata, primary_selection::current_primary_selection_userdata, SelectionTarget,
};

fn types(t: &[&str]) -> Vec<String> {
    t.iter().map(|s| s.to_string()).collect()
}

#[test]
fn x11_primary_selection_sets_the_state_the_bubble_reads() {
    let srv = TestServer::start();
    let (tx, rx) = mpsc::channel();
    srv.run(move |k| {
        let before = k.clipboard.primary.clone();
        k.selection_changed(SelectionTarget::Primary, types(&["TARGETS", "UTF8_STRING", "STRING"]), true);
        k.x11_set(SelectionTarget::Primary, types(&["UTF8_STRING", "STRING"]));
        let owned = matches!(current_primary_selection_userdata(&k.seat).as_deref(), Some(SelData::X11));
        tx.send((before.is_none(), k.clipboard.primary.clone().map(|p| p.1), owned)).unwrap();
    });
    let (was_none, mime, owned) = rx.recv().unwrap();
    assert!(was_none);
    assert_eq!(mime.as_deref(), Some("UTF8_STRING"));
    assert!(owned, "the X11 side owns the Wayland-side primary selection");
}

#[test]
fn a_selection_without_text_types_is_not_remembered() {
    let srv = TestServer::start();
    let (tx, rx) = mpsc::channel();
    srv.run(move |k| {
        k.selection_changed(SelectionTarget::Primary, types(&["image/png"]), true);
        k.selection_changed(SelectionTarget::Primary, Vec::new(), true);
        tx.send(k.clipboard.primary.is_none()).unwrap();
    });
    assert!(rx.recv().unwrap());
}

#[test]
fn x11_clear_drops_only_what_x11_set() {
    let srv = TestServer::start();
    let (tx, rx) = mpsc::channel();
    srv.run(move |k| {
        k.x11_set(SelectionTarget::Clipboard, types(&["UTF8_STRING"]));
        let set = matches!(current_data_device_selection_userdata(&k.seat).as_deref(), Some(SelData::X11));
        k.x11_cleared(SelectionTarget::Clipboard);
        let cleared = current_data_device_selection_userdata(&k.seat).is_none();
        // the compositor's own text is not X11's to clear
        k.set_host_clipboard("host".into());
        k.x11_cleared(SelectionTarget::Clipboard);
        let kept = matches!(current_data_device_selection_userdata(&k.seat).as_deref(), Some(SelData::Bytes(_)));
        tx.send((set, cleared, kept)).unwrap();
    });
    assert_eq!(rx.recv().unwrap(), (true, true, true));
}

#[test]
fn a_wayland_client_reading_an_x11_selection_gets_end_of_file_without_a_window_manager() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let dev = c.ddm.get_data_device(&c.seat, &c.qh, ());
    let _ = dev;
    let _t = c.map_toplevel(100, 100, 0);
    srv.run(|k| k.x11_set(SelectionTarget::Clipboard, types(&["UTF8_STRING"])));
    c.roundtrip();
    let offer = c.app.selection.clone().expect("the X11 selection is offered to Wayland clients");
    let (mut rd, wr) = std::os::unix::net::UnixStream::pair().unwrap();
    offer.receive("UTF8_STRING".into(), wr.as_fd());
    drop(wr);
    c.roundtrip();
    rd.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
    let mut got = String::new();
    rd.read_to_string(&mut got).unwrap();
    assert_eq!(got, "", "nothing to ask: no X11 window manager in the host harness, and no hang");
}

#[test]
fn bytes_selections_are_written_to_an_x11_reader() {
    let srv = TestServer::start();
    let (rd, wr) = std::os::unix::net::UnixStream::pair().unwrap();
    let wr = Mutex::new(Some(std::os::fd::OwnedFd::from(wr)));
    let wr = Arc::new(wr);
    srv.run(move |k| {
        k.set_host_clipboard("from Android".into());
        let fd = wr.lock().unwrap().take().unwrap();
        k.serve_x11_read(SelectionTarget::Clipboard, "UTF8_STRING".into(), fd);
    });
    let mut rd = rd;
    rd.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
    let mut got = String::new();
    rd.read_to_string(&mut got).unwrap();
    assert_eq!(got, "from Android");
}

#[test]
fn x11_clients_read_selections_only_with_or_just_after_x11_focus() {
    use kestrel_compositor::clipboard::ClipboardBridge;
    let mut b = ClipboardBridge::default();
    assert!(!b.x11_may_read(1000), "no X11 window was ever focused");
    b.x11_focus_changed(true, 1000);
    assert!(b.x11_may_read(60_000), "while focused, however long");
    b.x11_focus_changed(false, 2000);
    assert!(b.x11_may_read(4000), "just after");
    assert!(!b.x11_may_read(6000), "not once the grace is over");
}

#[test]
fn selections_set_before_the_window_manager_are_remembered_for_it() {
    let srv = TestServer::start();
    let (tx, rx) = mpsc::channel();
    srv.run(move |k| {
        // no X11 window manager yet (Xwayland starts later): the host's clipboard and a paste
        k.set_host_clipboard("early".into());
        let clip = k.clipboard.x11_offer(SelectionTarget::Clipboard);
        let prim_before = k.clipboard.x11_offer(SelectionTarget::Primary);
        k.paste_text("pasted".into());
        let prim = k.clipboard.x11_offer(SelectionTarget::Primary);
        // an X11-owned selection is not offered back to X11 when the window manager restarts
        k.x11_set(SelectionTarget::Clipboard, types(&["UTF8_STRING"]));
        let x11_owned = k.clipboard.x11_offer(SelectionTarget::Clipboard);
        // announcing without a window manager is harmless
        k.x11_wm_ready();
        tx.send((clip, prim_before, prim, x11_owned)).unwrap();
    });
    let (clip, prim_before, prim, x11_owned) = rx.recv().unwrap();
    assert!(clip.is_some_and(|t| t.iter().any(|m| m == "UTF8_STRING")), "the clipboard is offered to X11 once it can be");
    assert!(prim_before.is_none());
    assert!(prim.is_some_and(|t| t.iter().any(|m| m == "UTF8_STRING")), "so is the primary selection");
    assert!(x11_owned.is_none());
}

#[test]
fn a_wayland_clients_selection_is_remembered_for_the_window_manager_and_its_clearing_too() {
    let srv = TestServer::start();
    srv.run(|k| k.selection_changed(SelectionTarget::Primary, types(&["text/plain"]), false));
    let (tx, rx) = mpsc::channel();
    let tx2 = tx.clone();
    srv.run(move |k| {
        tx.send(k.clipboard.x11_offer(SelectionTarget::Primary)).unwrap();
        k.selection_changed(SelectionTarget::Primary, Vec::new(), false);
        tx2.send(k.clipboard.x11_offer(SelectionTarget::Primary)).unwrap();
    });
    assert_eq!(rx.recv().unwrap(), Some(types(&["text/plain"])));
    assert_eq!(rx.recv().unwrap(), None);
}
