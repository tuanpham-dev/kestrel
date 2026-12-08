//! wlr-foreign-toplevel-management for panels.
mod common;

use common::TestServer;
use wayland_client::Proxy;
use wayland_protocols_wlr::foreign_toplevel::v1::client::{zwlr_foreign_toplevel_handle_v1::State, zwlr_foreign_toplevel_manager_v1::ZwlrForeignToplevelManagerV1};

#[test]
fn panel_lists_controls_and_sees_windows_close() {
    let srv = TestServer::start();
    let mut app = srv.connect();
    let a = app.map_toplevel(200, 100, 0);
    a.toplevel.set_title("Terminal".into());
    a.toplevel.set_app_id("xfce4-terminal".into());
    a.surface.commit();
    app.roundtrip();
    // the panel binds after the window exists
    let mut panel = srv.connect();
    let _m: ZwlrForeignToplevelManagerV1 = panel.registry.bind(&panel.qh, 1..=3, ()).unwrap();
    panel.roundtrip();
    panel.roundtrip();
    assert_eq!(panel.app.ftl.len(), 1);
    assert_eq!((panel.app.ftl[0].1.as_str(), panel.app.ftl[0].2.as_str()), ("Terminal", "xfce4-terminal"));
    assert!(panel.app.ftl[0].3.contains(&(State::Activated as u32)));
    // a second window is announced; a title change is resent
    let b = app.map_toplevel(200, 100, 0);
    b.toplevel.set_title("Files".into());
    b.surface.commit();
    app.roundtrip();
    a.toplevel.set_title("Terminal - root".into());
    a.surface.commit();
    app.roundtrip();
    panel.roundtrip();
    assert_eq!(panel.app.ftl.len(), 2);
    assert_eq!(panel.app.ftl[0].1, "Terminal - root");
    assert_eq!(panel.app.ftl[1].1, "Files");
    // minimize b from the panel: hidden and marked minimized
    let hb = panel.app.ftl[1].0.clone();
    hb.set_minimized();
    panel.roundtrip();
    app.roundtrip();
    panel.roundtrip();
    assert!(srv.last_scene().layers.iter().all(|l| l.surface.protocol_id() != b.surface.id().protocol_id()));
    assert!(panel.app.ftl[1].3.contains(&(State::Minimized as u32)));
    // activate restores, raises and focuses it
    hb.activate(&panel.seat);
    panel.roundtrip();
    app.roundtrip();
    panel.roundtrip();
    assert_eq!(srv.last_scene().layers.last().unwrap().surface.protocol_id(), b.surface.id().protocol_id());
    assert!(panel.app.ftl[1].3.contains(&(State::Activated as u32)));
    assert!(!panel.app.ftl[1].3.contains(&(State::Minimized as u32)));
    // close asks the client; destroying the window closes the handle
    let ha = panel.app.ftl[0].0.clone();
    ha.close();
    panel.roundtrip();
    app.roundtrip();
    assert_eq!(app.app.closes, vec![a.toplevel.id().protocol_id()]);
    a.toplevel.destroy();
    a.xdg.destroy();
    a.surface.destroy();
    app.roundtrip();
    panel.roundtrip();
    assert!(panel.app.ftl[0].4, "handle closed");
}

/// In app windows (DeX) a task list in the desktop window (XFCE's panel, the Touch shell's Apps)
/// brings the picked window's Android window to the front; at most once a second per window.
#[test]
fn activate_in_app_windows_brings_the_android_window_forward() {
    use kestrel_compositor::backend::WindowEvent;
    let srv = TestServer::start();
    let mut app = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let _a = app.map_toplevel(200, 100, 0);
    let _b = app.map_toplevel(200, 100, 0);
    app.roundtrip();
    let ids: Vec<u32> = srv.window_events().iter().filter_map(|e| if let WindowEvent::Open { id, .. } = e { Some(*id) } else { None }).collect();
    assert_eq!(ids.len(), 2);
    let mut panel = srv.connect();
    let _m: ZwlrForeignToplevelManagerV1 = panel.registry.bind(&panel.qh, 1..=3, ()).unwrap();
    panel.roundtrip();
    panel.roundtrip();
    assert_eq!(panel.app.ftl.len(), 2);
    let activates = |srv: &TestServer| srv.window_events().iter().filter(|e| matches!(e, WindowEvent::Activate { .. })).cloned().collect::<Vec<_>>();
    let ha = panel.app.ftl[0].0.clone();
    ha.activate(&panel.seat);
    panel.roundtrip();
    assert_eq!(activates(&srv), vec![WindowEvent::Activate { id: ids[0] }]);
    // again at once: not sent twice within a second
    ha.activate(&panel.seat);
    panel.roundtrip();
    assert_eq!(activates(&srv).len(), 1);
    // one desktop: nothing to bring forward
    srv.run(|k| k.set_per_app(false));
    let hb = panel.app.ftl[1].0.clone();
    hb.activate(&panel.seat);
    panel.roundtrip();
    assert_eq!(activates(&srv).len(), 1);
}
