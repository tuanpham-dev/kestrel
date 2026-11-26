//! Regression tests: per-app window lifecycle, screencopy in per-app mode,
//! focus on hidden workspaces.
mod common;

use common::{TestServer, COPY};
use kestrel_compositor::{backend::WindowEvent, input::InputEvent};

fn open_ids(srv: &TestServer) -> Vec<u32> {
    srv.window_events().iter().filter_map(|e| if let WindowEvent::Open { id, .. } = e { Some(*id) } else { None }).collect()
}

/// Back to one desktop before the host window reported its size: the Android window is still
/// closed, and its late size report does not resize the desktop window.
#[test]
fn switch_back_before_the_host_window_exists() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let a = c.map_toplevel(300, 200, 0x00ff0000);
    let id = open_ids(&srv)[0];
    srv.run(|k| k.set_per_app(false));
    c.roundtrip();
    assert!(srv.window_events().contains(&WindowEvent::Close { id }), "Close sent for the unsized window");
    srv.run(move |k| k.app_window_size(id, (800, 600)));
    c.roundtrip();
    assert_ne!(c.app.toplevel_sizes.last().map(|s| (s.1, s.2)), Some((800, 600)), "late size ignored");
    c.follow_configure(&a, (300, 200));
    let (tx, rx) = std::sync::mpsc::channel();
    srv.run(move |k| tx.send(k.app_windows.contains_key(&id)).unwrap());
    assert!(!rx.recv().unwrap());
}

/// A window minimized on the desktop shows in its own window in per-app mode.
#[test]
fn minimized_window_is_shown_in_per_app_mode() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let a = c.map_toplevel(300, 200, 0x00ff0000);
    a.toplevel.set_minimized();
    c.roundtrip();
    srv.run(|k| k.set_per_app(true));
    let id = open_ids(&srv)[0];
    srv.run(move |k| k.app_window_size(id, (800, 600)));
    c.roundtrip();
    c.follow_configure(&a, (0, 0));
    assert!(srv.last_scene().layers.iter().any(|l| l.root == id), "drawn in its host window");
}

/// The desktop capture in per-app mode does not include the apps' windows (they are in their
/// own Android windows, in their own coordinates).
#[test]
fn screencopy_in_per_app_mode_is_the_desktop_only() {
    use wayland_protocols_wlr::screencopy::v1::client::zwlr_screencopy_manager_v1::ZwlrScreencopyManagerV1;
    *COPY.lock().unwrap() = None;
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let a = c.map_toplevel(300, 200, 0x00ff0000);
    let id = open_ids(&srv)[0];
    srv.run(move |k| k.app_window_size(id, (300, 200)));
    c.roundtrip();
    c.follow_configure(&a, (0, 0));
    let m: ZwlrScreencopyManagerV1 = c.registry.bind(&c.qh, 1..=3, ()).unwrap();
    let f = m.capture_output(0, &c.output, &c.qh, ());
    c.roundtrip();
    let (b, map) = c.buffer_mapped(1280, 800);
    f.copy(&b);
    c.roundtrip();
    let i = 40 * 1280 * 4 + 10 * 4;
    let p = u32::from_le_bytes([map[i], map[i + 1], map[i + 2], map[i + 3]]) & 0xffffff;
    assert_ne!(p, 0xff0000, "the app window's pixels are not on the desktop capture");
}

/// The user closes the Android window and the client keeps its toplevel ("unsaved changes" →
/// Cancel): it gets a new Android window.
#[test]
fn refused_close_reopens_the_window() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let a = c.map_toplevel(300, 200, 0x00ff0000);
    let id = open_ids(&srv)[0];
    srv.run(move |k| k.app_window_size(id, (300, 200)));
    c.roundtrip();
    c.follow_configure(&a, (0, 0));
    srv.run(move |k| {
        k.app_window_close(id);
        k.app_window_gone(id);
    });
    c.roundtrip();
    assert_eq!(c.app.closes.len(), 1);
    std::thread::sleep(std::time::Duration::from_millis(700));
    let b = c.buffer(300, 200, 0x000000ff);
    a.surface.attach(Some(&b), 0, 0);
    a.surface.commit();
    c.roundtrip();
    assert_eq!(open_ids(&srv), vec![id, id], "opened again");
}

/// Closing the last window of a workspace does not give the keyboard to a window on a hidden
/// workspace.
#[test]
fn focus_stays_on_the_visible_workspace() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _a = c.map_toplevel(300, 200, 0x00ff0000);
    srv.run(|k| k.activate_workspace(1));
    let b = c.map_toplevel(200, 100, 0x0000ff00);
    c.roundtrip();
    b.toplevel.destroy();
    b.xdg.destroy();
    b.surface.destroy();
    c.roundtrip();
    let before = c.app.keys.len();
    srv.run(|k| k.handle_input(InputEvent::Key { code: 30, pressed: true, time: 1 }));
    c.roundtrip();
    assert_eq!(c.app.keys.len(), before, "no keys to the hidden window");
}
