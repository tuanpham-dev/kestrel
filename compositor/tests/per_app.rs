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
/// it is tiled (no shadow), its maximize request goes to the host (the size changes only when
/// Android's window does), and minimize goes to the host. Back on the desktop the tiled states go away.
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
    // maximize is Android's business: the size stays until Android's window changes
    a.toplevel.set_maximized();
    c.roundtrip();
    assert_eq!(c.app.toplevel_sizes.last().map(|s| (s.1, s.2)), Some((800, 600)));
    assert!(srv.window_events().contains(&WindowEvent::Maximize { id, on: true }));
    c.follow_configure(&a, (0, 0));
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

/// A toplevel that names no parent but is fixed in size (Thunar's Preferences: `set_parent(nil)`, then min = max)
/// is told to the host as fixed, before its open, so the host can place it over its program's main window; a
/// resizable one is not.
#[test]
fn a_parentless_fixed_size_toplevel_is_told_as_fixed() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let _main = c.map_toplevel(400, 300, 0x00ff0000);
    let _dlg = c.map_toplevel_with(150, 100, 0x0000ff00, |t| {
        t.set_min_size(150, 100);
        t.set_max_size(150, 100);
    });
    // a fixed size alone is told as such, not as a dialog: the host decides by whether the
    // program has a main window open (a game's main window can be fixed too)
    let opens: Vec<_> = srv.window_events().into_iter().filter_map(|e| if let WindowEvent::Open { parent, dialog, fixed, .. } = e { Some((parent, dialog, fixed)) } else { None }).collect();
    assert_eq!(opens, vec![(None, false, false), (None, false, true)]);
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

/// The configures `t` was sent, as (width, height).
fn sizes_of(c: &common::Client, t: &common::Toplevel) -> Vec<(i32, i32)> {
    let id = t.toplevel.id().protocol_id();
    c.app.toplevel_sizes.iter().filter(|s| s.0 == id).map(|s| (s.1, s.2)).collect()
}

/// A program that takes its Android window's size and then draws at a size of its own (Notepad++
/// puts back the size it saved once it is up) is asked for the window's size again, so it fills
/// the window rather than leave black beside it or be cut off. Asked once per size it draws: a
/// client that keeps its size is not asked on every commit.
#[test]
fn a_client_that_draws_another_size_is_asked_for_its_window_size_again() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let a = c.map_toplevel(300, 200, 0x00ff0000);
    let id = open_ids(&srv)[0];
    srv.run(move |k| k.app_window_size(id, (800, 600)));
    c.roundtrip();
    c.follow_configure(&a, (0, 0));
    let before = sizes_of(&c, &a).len();
    // its own size, without a configure asking for it
    let b = c.buffer(500, 700, 0xff);
    a.surface.attach(Some(&b), 0, 0);
    a.surface.commit();
    c.roundtrip();
    let sizes = sizes_of(&c, &a);
    assert_eq!(sizes.len(), before + 1, "asked again: {sizes:?}");
    assert_eq!(sizes.last(), Some(&(800, 600)));
    // it does not follow and draws that size again: not asked again
    let b = c.buffer(500, 700, 0xff);
    a.surface.attach(Some(&b), 0, 0);
    a.surface.commit();
    c.roundtrip();
    assert_eq!(sizes_of(&c, &a).len(), before + 1, "asked once for that size");
    // it follows; a later size of its own is asked about again
    c.follow_configure(&a, (0, 0));
    let b = c.buffer(400, 300, 0xff);
    a.surface.attach(Some(&b), 0, 0);
    a.surface.commit();
    c.roundtrip();
    assert_eq!(sizes_of(&c, &a).len(), before + 2);
    // while the window is being resized, the client's old size is no reason to ask: it has not
    // taken the new size yet
    c.follow_configure(&a, (0, 0));
    srv.run(move |k| k.app_window_size(id, (700, 500)));
    c.roundtrip();
    let n = sizes_of(&c, &a).len();
    let b = c.buffer(800, 600, 0xff);
    a.surface.attach(Some(&b), 0, 0);
    a.surface.commit();
    c.roundtrip();
    assert_eq!(sizes_of(&c, &a).len(), n, "not asked before it took the new size");
}

/// A fixed-size window (minimum = maximum) keeps its own size: it is not asked again.
#[test]
fn a_fixed_size_window_is_not_asked_for_its_window_size_again() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let a = c.map_toplevel_with(300, 200, 0x00ff0000, |t| {
        t.set_min_size(300, 200);
        t.set_max_size(300, 200);
    });
    let id = open_ids(&srv)[0];
    srv.run(move |k| k.app_window_size(id, (320, 220)));
    c.roundtrip();
    let serial = c.last_configure(&a.xdg).unwrap();
    a.xdg.ack_configure(serial);
    let b = c.buffer(300, 200, 0xff);
    a.surface.attach(Some(&b), 0, 0);
    a.surface.commit();
    c.roundtrip();
    let n = sizes_of(&c, &a).len();
    let b = c.buffer(300, 200, 0xff);
    a.surface.attach(Some(&b), 0, 0);
    a.surface.commit();
    c.roundtrip();
    assert_eq!(sizes_of(&c, &a).len(), n);
}

/// Wine names no parent for a window a program's window owns (Notepad++'s Find dialog): a
/// further window of a Windows program from the same client opens as a window of the program's
/// window, so Android opens it at its own size over that window and not at the place remembered
/// for the program's main window. Other apps' further windows stay main windows.
#[test]
fn a_windows_programs_further_window_opens_over_its_window() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let a = c.map_toplevel_with(500, 400, 0x00ff0000, |t| t.set_app_id("notepad++.exe".into()));
    let ida = open_ids(&srv)[0];
    srv.run(move |k| k.app_window_size(ida, (500, 400)));
    c.roundtrip();
    c.follow_configure(&a, (0, 0));
    let _d = c.map_toplevel_with(450, 330, 0x0000ff00, |t| t.set_app_id("notepad++.exe".into()));
    let opens: Vec<_> = srv.window_events().into_iter().filter_map(|e| if let WindowEvent::Open { id, parent, size, .. } = e { Some((id, parent, size)) } else { None }).collect();
    assert_eq!(opens.len(), 2);
    assert_eq!(opens[1].1, Some(ida), "the dialog's window is over the program's");
    assert_eq!(opens[1].2, (450, 330), "at its own size");
    // another client's window of the same name (a second program instance) is its own main window
    let mut c2 = srv.connect();
    let _e = c2.map_toplevel_with(300, 200, 0x000000ff, |t| t.set_app_id("notepad++.exe".into()));
    let parent = srv.window_events().iter().rev().find_map(|e| if let WindowEvent::Open { parent, .. } = e { Some(*parent) } else { None });
    assert_eq!(parent, Some(None));
    // a Linux app's second window too
    let t1 = c2.map_toplevel_with(300, 200, 0x000000ff, |t| t.set_app_id("org.xfce.mousepad".into()));
    let _ = t1;
    let _t2 = c2.map_toplevel_with(300, 200, 0x000000ff, |t| t.set_app_id("org.xfce.mousepad".into()));
    let parent = srv.window_events().iter().rev().find_map(|e| if let WindowEvent::Open { parent, .. } = e { Some(*parent) } else { None });
    assert_eq!(parent, Some(None));
}

/// A client's maximize request in a per-app window asks the host to maximize the Android window
/// and is answered at once with the state and the window's present size; the larger size follows
/// when Android reports it. Restoring asks the host to restore. Wine maximizes its window to the
/// display's size and waits for that answer; without it the program went on with a layout the
/// window did not show, and its caption buttons no longer answered taps.
#[test]
fn a_maximize_request_in_a_per_app_window_maximizes_the_android_window() {
    const MAXIMIZED: u32 = 1;
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let a = c.map_toplevel(300, 200, 0x00ff0000);
    let id = open_ids(&srv)[0];
    srv.run(move |k| k.app_window_size(id, (800, 600)));
    c.roundtrip();
    c.follow_configure(&a, (0, 0));
    let n = sizes_of(&c, &a).len();
    a.toplevel.set_maximized();
    c.roundtrip();
    assert!(srv.window_events().contains(&WindowEvent::Maximize { id, on: true }));
    let sizes = sizes_of(&c, &a);
    assert_eq!(sizes.len(), n + 1, "answered");
    assert_eq!(sizes.last(), Some(&(800, 600)));
    assert!(c.states_of(&a).contains(&MAXIMIZED));
    c.follow_configure(&a, (0, 0));
    // Android maximized the window: the client gets its size, still maximized
    srv.run(move |k| k.app_window_size(id, (1200, 760)));
    c.roundtrip();
    assert_eq!(sizes_of(&c, &a).last(), Some(&(1200, 760)));
    assert!(c.states_of(&a).contains(&MAXIMIZED));
    c.follow_configure(&a, (0, 0));
    a.toplevel.unset_maximized();
    c.roundtrip();
    assert!(srv.window_events().contains(&WindowEvent::Maximize { id, on: false }));
    assert!(!c.states_of(&a).contains(&MAXIMIZED));
    // asking again while maximized sends no second event
    c.follow_configure(&a, (0, 0));
    a.toplevel.set_maximized();
    a.toplevel.set_maximized();
    c.roundtrip();
    assert_eq!(srv.window_events().iter().filter(|e| matches!(e, WindowEvent::Maximize { .. })).count(), 3);
}

/// A program whose window is larger than its Android window opens a menu as a subsurface (Wine's
/// window menu): its commits, and the window's, go on being handled.
#[test]
fn a_subsurface_of_an_oversized_app_window_commits() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let a = c.map_toplevel(300, 200, 0x00ff0000);
    let id = open_ids(&srv)[0];
    srv.run(move |k| k.app_window_size(id, (800, 600)));
    c.roundtrip();
    c.follow_configure(&a, (0, 0));
    let big = c.buffer(1700, 1060, 0xff);
    a.surface.attach(Some(&big), 0, 0);
    a.surface.commit();
    c.roundtrip();
    let child = c.compositor.create_surface(&c.qh, ());
    let sub = c.subcompositor.get_subsurface(&child, &a.surface, &c.qh, ());
    sub.set_desync();
    sub.set_position(3, 42);
    let b = c.buffer(190, 190, 0xff00);
    child.attach(Some(&b), 0, 0);
    child.commit();
    let big = c.buffer(1700, 1060, 0xff);
    a.surface.attach(Some(&big), 0, 0);
    a.surface.commit();
    c.roundtrip();
    a.toplevel.set_maximized();
    c.roundtrip();
    let b = c.buffer(190, 190, 0xff00);
    child.attach(Some(&b), 0, 0);
    child.commit();
    c.roundtrip();
    srv.run(|k| k.render_if_dirty());
    assert!(srv.last_scene().layers.iter().any(|l| l.surface.protocol_id() == child.id().protocol_id()));
}

/// A menu a program draws as a subsurface of its window (Wine's menus) that reaches past the
/// bottom of the Android window is moved up into it, so its last items can be reached; a press
/// there reaches the menu at the item drawn under it.
#[test]
fn a_menu_reaching_past_the_android_window_is_moved_into_it() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let a = c.map_toplevel(400, 300, 0x00ff0000);
    let id = open_ids(&srv)[0];
    srv.run(move |k| k.app_window_size(id, (400, 300)));
    c.roundtrip();
    c.follow_configure(&a, (0, 0));
    // a 100x150 menu under a menu title near the bottom: 100 px of it past the window
    let menu = c.compositor.create_surface(&c.qh, ());
    let sub = c.subcompositor.get_subsurface(&menu, &a.surface, &c.qh, ());
    sub.set_desync();
    sub.set_position(20, 250);
    let b = c.buffer(100, 150, 0xff00);
    menu.attach(Some(&b), 0, 0);
    menu.commit();
    a.surface.commit();
    c.roundtrip();
    srv.run(|k| k.render_if_dirty());
    let l = srv.last_scene().layers.iter().find(|l| l.surface.protocol_id() == menu.id().protocol_id()).cloned().unwrap();
    assert_eq!((l.dst.loc.x, l.dst.loc.y, l.dst.size.w, l.dst.size.h), (20, 150, 100, 150), "moved up just enough");
    // its last item, at the window's bottom edge
    srv.run(move |k| k.handle_input_from(id, InputEvent::PointerMotion { x: 30.0, y: 290.0, time: 1 }));
    c.roundtrip();
    let e = *c.app.pointer_enter.last().unwrap();
    assert_eq!((e.0, e.1, e.2), (menu.id().protocol_id(), 10.0, 140.0));
    // a subsurface inside the window (a program's client area) stays where it is
    let inner = c.compositor.create_surface(&c.qh, ());
    let sub2 = c.subcompositor.get_subsurface(&inner, &a.surface, &c.qh, ());
    sub2.set_desync();
    sub2.set_position(10, 10);
    let b = c.buffer(50, 50, 0xff);
    inner.attach(Some(&b), 0, 0);
    inner.commit();
    a.surface.commit();
    c.roundtrip();
    srv.run(|k| k.render_if_dirty());
    let l = srv.last_scene().layers.iter().find(|l| l.surface.protocol_id() == inner.id().protocol_id()).cloned().unwrap();
    assert_eq!((l.dst.loc.x, l.dst.loc.y), (10, 10));
}

/// A window as large as the display (a fullscreen Windows program; Wine sizes its picture for
/// the whole display) in a smaller Android window is drawn scaled down to fit it, centred with
/// even bars, not cut off; input from the Android window reaches the window's own coordinates.
#[test]
fn a_display_sized_window_is_fitted_into_its_android_window() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let out = srv.last_scene().output_size;
    let a = c.map_toplevel(out.w, out.h, 0x00ff0000);
    let id = open_ids(&srv)[0];
    // an Android window 3/4 as wide and 5/8 as high (bars left and right)
    let (hw, hh) = (out.w * 3 / 4, out.h * 5 / 8);
    srv.run(move |k| k.app_window_size(id, (hw, hh)));
    c.roundtrip();
    // it keeps the display's size
    let serial = c.last_configure(&a.xdg).unwrap();
    a.xdg.ack_configure(serial);
    let b = c.buffer(out.w, out.h, 0xff);
    a.surface.attach(Some(&b), 0, 0);
    a.surface.commit();
    c.roundtrip();
    srv.run(|k| k.render_if_dirty());
    let l = srv.last_scene().layers.iter().find(|l| l.surface.protocol_id() == a.surface.id().protocol_id()).cloned().unwrap();
    let f = 5.0 / 8.0;
    let w = (out.w as f64 * f).round() as i32;
    assert_eq!((l.dst.size.w, l.dst.size.h), (w, hh), "fitted whole");
    assert_eq!(l.dst.loc.y, 0);
    let left = l.dst.loc.x;
    let right = hw - (left + l.dst.size.w);
    assert!((left - right).abs() <= 1, "even bars: {left} and {right}");
    // the Android window's centre is the window's centre
    let (cx, cy) = (hw as f64 / 2.0, hh as f64 / 2.0);
    srv.run(move |k| k.handle_input_from(id, InputEvent::PointerMotion { x: cx, y: cy, time: 1 }));
    c.roundtrip();
    let e = *c.app.pointer_enter.last().unwrap();
    assert!((e.1 - out.w as f64 / 2.0).abs() <= 1.0 && (e.2 - out.h as f64 / 2.0).abs() <= 1.0, "{e:?}");
    // a window that fits is drawn as it is
    let d = c.map_toplevel(300, 200, 0x0000ff00);
    let idd = *open_ids(&srv).last().unwrap();
    srv.run(move |k| k.app_window_size(idd, (300, 200)));
    c.roundtrip();
    c.follow_configure(&d, (0, 0));
    srv.run(|k| k.render_if_dirty());
    let l = srv.last_scene().layers.iter().find(|l| l.surface.protocol_id() == d.surface.id().protocol_id()).cloned().unwrap();
    assert_eq!((l.dst.loc.x, l.dst.loc.y, l.dst.size.w, l.dst.size.h), (0, 0, 300, 200));
}

/// A menu taller than the Android window (Notepad++'s File menu in a small window) is drawn
/// smaller to fit it, and a press on it reaches the item drawn under it.
#[test]
fn a_menu_taller_than_the_android_window_is_drawn_to_fit_it() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let a = c.map_toplevel(400, 300, 0x00ff0000);
    let id = open_ids(&srv)[0];
    srv.run(move |k| k.app_window_size(id, (400, 300)));
    c.roundtrip();
    c.follow_configure(&a, (0, 0));
    let menu = c.compositor.create_surface(&c.qh, ());
    let sub = c.subcompositor.get_subsurface(&menu, &a.surface, &c.qh, ());
    sub.set_desync();
    sub.set_position(10, 20);
    let b = c.buffer(100, 600, 0xff00);
    menu.attach(Some(&b), 0, 0);
    menu.commit();
    a.surface.commit();
    c.roundtrip();
    srv.run(|k| k.render_if_dirty());
    let l = srv.last_scene().layers.iter().find(|l| l.surface.protocol_id() == menu.id().protocol_id()).cloned().unwrap();
    assert_eq!((l.dst.loc.x, l.dst.loc.y, l.dst.size.w, l.dst.size.h), (10, 0, 50, 300), "half size, at the top");
    // the press at its drawn bottom is its own bottom item
    srv.run(move |k| k.handle_input_from(id, InputEvent::PointerMotion { x: 35.0, y: 295.0, time: 1 }));
    c.roundtrip();
    let e = *c.app.pointer_enter.last().unwrap();
    assert_eq!(e.0, menu.id().protocol_id());
    assert!((e.1 - 50.0).abs() < 0.01 && (e.2 - 590.0).abs() < 0.01, "{e:?}");
}

/// A program that is maximized before it is shown (Notepad++ restores a maximized window) opens
/// in a maximized Android window.
#[test]
fn a_window_maximized_before_it_is_shown_opens_maximized() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let _a = c.map_toplevel_with(600, 400, 0x00ff0000, |t| t.set_maximized());
    let id = open_ids(&srv)[0];
    let evs = srv.window_events();
    let open = evs.iter().position(|e| matches!(e, WindowEvent::Open { .. })).unwrap();
    let max = evs.iter().position(|e| *e == WindowEvent::Maximize { id, on: true }).expect("maximized");
    assert!(max > open);
}

mod own_icon {
    use super::common::{App, TestServer};
    use super::WindowEvent;
    use wayland_client::{Connection, Dispatch, QueueHandle};
    use wayland_protocols::xdg::toplevel_icon::v1::client::{
        xdg_toplevel_icon_manager_v1::XdgToplevelIconManagerV1,
        xdg_toplevel_icon_v1::XdgToplevelIconV1,
    };

    impl Dispatch<XdgToplevelIconManagerV1, ()> for App {
        fn event(_: &mut Self, _: &XdgToplevelIconManagerV1, _: <XdgToplevelIconManagerV1 as wayland_client::Proxy>::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {}
    }
    impl Dispatch<XdgToplevelIconV1, ()> for App {
        fn event(_: &mut Self, _: &XdgToplevelIconV1, _: <XdgToplevelIconV1 as wayland_client::Proxy>::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {}
    }

    fn icon_events(srv: &TestServer, id: u32) -> usize {
        srv.window_events().iter().filter(|e| **e == WindowEvent::Icon { id }).count()
    }

    #[test]
    fn an_icon_set_after_the_app_window_opened_is_announced() {
        let srv = TestServer::start();
        let mut c = srv.connect();
        srv.run(|k| k.set_per_app(true));
        let m: XdgToplevelIconManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
        c.roundtrip();
        let t = c.map_toplevel(200, 100, 0xff);
        let id = super::open_ids(&srv)[0];
        assert_eq!(icon_events(&srv, id), 0);
        // an icon set later: one event; the same icon again: none; a different one: another
        let set = |c: &mut super::common::Client, color: u32| {
            let icon = m.create_icon(&c.qh, ());
            icon.add_buffer(&c.buffer(48, 48, color), 1);
            m.set_icon(&t.toplevel, Some(&icon));
            icon.destroy();
            t.surface.commit();
            c.roundtrip();
        };
        set(&mut c, 0x00102030);
        assert_eq!(icon_events(&srv, id), 1);
        set(&mut c, 0x00102030);
        assert_eq!(icon_events(&srv, id), 1, "unchanged");
        set(&mut c, 0x00405060);
        assert_eq!(icon_events(&srv, id), 2);
        // taken away: the host is told as well
        m.set_icon(&t.toplevel, None);
        t.surface.commit();
        c.roundtrip();
        assert_eq!(icon_events(&srv, id), 3);
    }
}
