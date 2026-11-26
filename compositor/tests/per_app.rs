//! Per-app windows (DeX).
mod common;

use common::TestServer;
use kestrel_compositor::{backend::WindowEvent, input::InputEvent};
use wayland_client::Proxy;

fn open_ids(srv: &TestServer) -> Vec<u32> {
    srv.window_events().iter().filter_map(|e| if let WindowEvent::Open { id, .. } = e { Some(*id) } else { None }).collect()
}

#[test]
fn each_toplevel_gets_its_own_host_window() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let a = c.map_toplevel(300, 200, 0x00ff0000);
    let ids = open_ids(&srv);
    assert_eq!(ids.len(), 1);
    let ida = ids[0];
    assert!(srv.last_scene().layers.is_empty(), "nothing shown before the host window exists");
    // the host window appears at 800x600: the toplevel is told that size
    srv.run(move |k| k.app_window_size(ida, (800, 600)));
    c.roundtrip();
    assert_eq!(c.app.toplevel_sizes.last().map(|s| (s.1, s.2)), Some((800, 600)));
    c.follow_configure(&a, (0, 0));
    let l = srv.last_scene().layers[0].clone();
    assert_eq!((l.root, l.dst.loc.x, l.dst.loc.y, l.dst.size.w, l.dst.size.h), (ida, 0, 0, 800, 600));
    // a second window: its own id, also at (0, 0) in its own window
    let b = c.map_toplevel(200, 100, 0x0000ff00);
    let idb = *open_ids(&srv).last().unwrap();
    assert_ne!(ida, idb);
    srv.run(move |k| k.app_window_size(idb, (400, 300)));
    c.roundtrip();
    c.follow_configure(&b, (0, 0));
    let scene = srv.last_scene();
    let lb = scene.layers.iter().find(|l| l.surface.protocol_id() == b.surface.id().protocol_id()).unwrap();
    assert_eq!((lb.root, lb.dst.loc.x, lb.dst.loc.y), (idb, 0, 0));
    // input from window b reaches b, though a is at the same coordinates in its own window
    srv.run(move |k| k.handle_input_from(idb, InputEvent::PointerMotion { x: 10.0, y: 10.0, time: 1 }));
    c.roundtrip();
    assert_eq!(c.app.pointer_enter.last().map(|e| e.0), Some(b.surface.id().protocol_id()));
    srv.run(move |k| k.handle_input_from(ida, InputEvent::PointerMotion { x: 10.0, y: 10.0, time: 2 }));
    c.roundtrip();
    assert_eq!(c.app.pointer_enter.last().map(|e| e.0), Some(a.surface.id().protocol_id()));
    // a title change reaches the host; the host's close button asks the client to close
    a.toplevel.set_title("Editor".into());
    a.surface.commit();
    c.roundtrip();
    assert!(srv.window_events().contains(&WindowEvent::Title { id: ida, title: "Editor".into() }));
    srv.run(move |k| k.app_window_close(ida));
    c.roundtrip();
    assert_eq!(c.app.closes, vec![a.toplevel.id().protocol_id()]);
    // destroying b closes its host window
    b.toplevel.destroy();
    b.xdg.destroy();
    b.surface.destroy();
    c.roundtrip();
    assert!(srv.window_events().contains(&WindowEvent::Close { id: idb }));
    // back to one desktop: a's host window closes and a returns to the desktop root
    srv.run(|k| k.set_per_app(false));
    a.surface.commit();
    c.roundtrip();
    assert!(srv.window_events().contains(&WindowEvent::Close { id: ida }));
    c.follow_configure(&a, (300, 200));
    let l = srv.last_scene().layers.iter().find(|l| l.surface.protocol_id() == a.surface.id().protocol_id()).cloned().unwrap();
    assert_eq!(l.root, 0);
}

/// Per-app windows: Android draws the frame and owns size and position, so the client is told
/// it is tiled (no shadow), its maximize request does not move or resize it, and minimize goes
/// to the host. Back on the desktop the tiled states go away.
#[test]
fn per_app_windows_are_tiled_and_host_managed() {
    const TILED: [u32; 4] = [5, 6, 7, 8];
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let a = c.map_toplevel(300, 200, 0x00ff0000);
    let id = open_ids(&srv)[0];
    srv.run(move |k| k.app_window_size(id, (800, 600)));
    c.roundtrip();
    let st = c.states_of(&a);
    assert!(TILED.iter().all(|t| st.contains(t)), "tiled on all edges: {st:?}");
    c.follow_configure(&a, (0, 0));
    // maximize is Android's business: size and place stay
    a.toplevel.set_maximized();
    c.roundtrip();
    assert_eq!(c.app.toplevel_sizes.last().map(|s| (s.1, s.2)), Some((800, 600)));
    assert!(!c.states_of(&a).contains(&1), "not maximized");
    // minimize goes to the host
    a.toplevel.set_minimized();
    c.roundtrip();
    assert!(srv.window_events().contains(&WindowEvent::Minimize { id }));
    let l = srv.last_scene().layers[0].clone();
    assert_eq!((l.root, l.dst.loc.x, l.dst.loc.y), (id, 0, 0), "still drawn into its window");
    // back to the desktop: no longer tiled
    srv.run(|k| k.set_per_app(false));
    c.roundtrip();
    let st = c.states_of(&a);
    assert!(TILED.iter().all(|t| !st.contains(t)), "tiled cleared: {st:?}");
}

/// Per-app windows: the compositor draws no cursor, so a client's cursor surface reaches the
/// host as pixels with its hotspot (otherwise GTK apps would have no pointer at all).
#[test]
fn client_cursor_surface_goes_to_the_host() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let a = c.map_toplevel(300, 200, 0x00ff0000);
    let id = open_ids(&srv)[0];
    srv.run(move |k| k.app_window_size(id, (300, 200)));
    c.roundtrip();
    c.follow_configure(&a, (0, 0));
    srv.run(move |k| k.handle_input_from(id, InputEvent::PointerMotion { x: 10.0, y: 10.0, time: 1 }));
    c.roundtrip();
    let serial = c.app.pointer_enter_serial;
    let cs = c.compositor.create_surface(&c.qh, ());
    let b = c.buffer(24, 16, 0x00336699);
    cs.attach(Some(&b), 0, 0);
    cs.commit();
    c.pointer.set_cursor(serial, Some(&cs), 4, 2);
    c.roundtrip();
    srv.run(|k| k.render_if_dirty());
    let imgs = srv.cursor_images();
    let img = imgs.last().expect("cursor image sent");
    assert_eq!((img.width, img.height, img.hotspot), (24, 16, (4, 2)));
    assert_eq!(img.pixels[0], 0xff336699, "XRGB is opaque, straight alpha");
    assert!(srv.last_scene().layers.iter().all(|l| l.surface.protocol_id() != cs.id().protocol_id()), "not drawn by the compositor");
    // unchanged pixels are not sent again
    srv.run(move |k| k.handle_input_from(id, InputEvent::PointerMotion { x: 12.0, y: 10.0, time: 2 }));
    srv.run(|k| k.render_if_dirty());
    assert_eq!(srv.cursor_images().len(), imgs.len());
}

/// In a per-app window a menu must stay inside that Android window (past its edge it is
/// cut off and cannot be touched): the positioner is unconstrained against the window, not the
/// output. A dialog's host window learns its parent.
#[test]
fn popups_stay_inside_the_host_window_and_dialogs_know_their_parent() {
    use wayland_protocols::xdg::shell::client::xdg_positioner;
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let a = c.map_toplevel(400, 300, 0x00ff0000);
    let id = open_ids(&srv)[0];
    srv.run(move |k| k.app_window_size(id, (400, 300)));
    c.roundtrip();
    c.follow_configure(&a, (0, 0));
    // a 200x200 menu anchored near the bottom-right corner: on the 1280x800 output it would
    // fit as asked; in the 400x300 window it has to flip up and left
    let pos = c.wm.create_positioner(&c.qh, ());
    pos.set_size(200, 200);
    pos.set_anchor_rect(390, 290, 1, 1);
    pos.set_anchor(xdg_positioner::Anchor::BottomRight);
    pos.set_gravity(xdg_positioner::Gravity::BottomRight);
    pos.set_constraint_adjustment(xdg_positioner::ConstraintAdjustment::FlipX | xdg_positioner::ConstraintAdjustment::FlipY);
    let ps = c.compositor.create_surface(&c.qh, ());
    let pxdg = c.wm.get_xdg_surface(&ps, &c.qh, ());
    let popup = pxdg.get_popup(Some(&a.xdg), &pos, &c.qh, ());
    ps.commit();
    c.roundtrip();
    let conf = *c.app.popup_configures.iter().rev().find(|p| p.0 == popup.id().protocol_id()).expect("popup configure");
    assert_eq!((conf.1, conf.2, conf.3, conf.4), (190, 90, 200, 200), "flipped into the window");
    // a dialog of a: its Open names a as the parent
    let d = c.map_toplevel_with(150, 100, 0x0000ff00, |t| t.set_parent(Some(&a.toplevel)));
    let _ = d;
    let parent = srv.window_events().iter().rev().find_map(|e| if let WindowEvent::Open { parent, .. } = e { Some(*parent) } else { None });
    assert_eq!(parent, Some(Some(id)));
}

/// Going to another window (focus loss reported by the host) closes open menus.
#[test]
fn focus_loss_closes_popups() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let a = c.map_toplevel(400, 300, 0x00ff0000);
    let id = open_ids(&srv)[0];
    srv.run(move |k| k.app_window_size(id, (400, 300)));
    c.roundtrip();
    c.follow_configure(&a, (0, 0));
    let pos = c.wm.create_positioner(&c.qh, ());
    pos.set_size(100, 100);
    pos.set_anchor_rect(10, 10, 1, 1);
    let ps = c.compositor.create_surface(&c.qh, ());
    let pxdg = c.wm.get_xdg_surface(&ps, &c.qh, ());
    let _popup = pxdg.get_popup(Some(&a.xdg), &pos, &c.qh, ());
    ps.commit();
    c.roundtrip();
    assert_eq!(c.app.popup_done, 0);
    // the window had Android's focus, then lost it
    srv.run(move |k| k.app_window_focus(id));
    srv.run(move |k| k.handle_input_from(id, InputEvent::FocusLost { time: 5 }));
    c.roundtrip();
    assert_eq!(c.app.popup_done, 1);
}

/// A focus loss from a window that no longer has focus (another Kestrel window took it first)
/// does not close the menu that window just opened.
#[test]
fn stale_focus_loss_is_ignored() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let a = c.map_toplevel(400, 300, 0x00ff0000);
    let b = c.map_toplevel(400, 300, 0x0000ff00);
    let ids = open_ids(&srv);
    let (ida, idb) = (ids[0], ids[1]);
    srv.run(move |k| k.app_window_size(ida, (400, 300)));
    srv.run(move |k| k.app_window_size(idb, (400, 300)));
    c.roundtrip();
    c.follow_configure(&a, (0, 0));
    c.follow_configure(&b, (0, 0));
    srv.run(move |k| k.app_window_focus(ida));
    // b takes focus and opens a menu; a's focus loss arrives afterwards
    srv.run(move |k| k.app_window_focus(idb));
    let pos = c.wm.create_positioner(&c.qh, ());
    pos.set_size(100, 100);
    pos.set_anchor_rect(10, 10, 1, 1);
    let ps = c.compositor.create_surface(&c.qh, ());
    let pxdg = c.wm.get_xdg_surface(&ps, &c.qh, ());
    let _popup = pxdg.get_popup(Some(&b.xdg), &pos, &c.qh, ());
    ps.commit();
    c.roundtrip();
    srv.run(move |k| k.handle_input_from(ida, InputEvent::FocusLost { time: 5 }));
    c.roundtrip();
    assert_eq!(c.app.popup_done, 0, "b's menu stays open");
}
