//! Protocol tests against the headless backend.
mod common;

use std::io::Read;
use std::os::fd::AsFd;

use common::TestServer;
use wayland_client::Proxy;
use wayland_protocols::xdg::shell::client::xdg_positioner;

fn id<P: Proxy>(p: &P) -> u32 {
    p.id().protocol_id()
}

#[test]
fn globals_advertised() {
    let srv = TestServer::start();
    let c = srv.connect();
    for g in ["wl_compositor", "wl_subcompositor", "xdg_wm_base", "wl_seat", "wl_data_device_manager", "wl_output", "zxdg_output_manager_v1", "wp_viewporter", "wl_shm", "zwp_linux_dmabuf_v1"] {
        assert!(c.globals.iter().any(|x| x == g), "missing global {g}: {:?}", c.globals);
    }
}

#[test]
fn map_toplevel() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(200, 100, 0x00ff0000);
    let scene = srv.last_scene();
    assert_eq!(scene.layers.len(), 1, "{scene:?}");
    let l = &scene.layers[0];
    assert_eq!(l.surface.protocol_id(), id(&t.surface));
    assert_eq!((l.dst.size.w, l.dst.size.h), (200, 100));
    let px = srv.record.lock().unwrap().first_pixel.last().unwrap().1;
    assert_eq!(px, 0x00ff0000);
    // the mapped window got keyboard focus
    assert_eq!(c.app.keyboard_enter.last(), Some(&id(&t.surface)));
    // a frame callback is answered after the next presentation
    t.surface.frame(&c.qh, ());
    let b = c.buffer(200, 100, 0x0000ff00);
    t.surface.attach(Some(&b), 0, 0);
    t.surface.commit();
    c.roundtrip();
    c.roundtrip();
    assert_eq!(c.app.done_callbacks, 1);
    // the first buffer is released once replaced
    assert!(!c.app.released.is_empty());
}

#[test]
fn resize_by_configure() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(200, 100, 0xff);
    let sid = id(&t.surface);
    srv.run(move |k| {
        use smithay::reexports::wayland_server::Resource;
        let s = k.windows.iter().filter_map(|w| w.wl_surface()).find(|s| s.id().protocol_id() == sid).unwrap();
        k.configure_window(&s, (640, 480).into());
    });
    c.roundtrip();
    assert_eq!(c.app.toplevel_sizes.last().map(|s| (s.1, s.2)), Some((640, 480)));
    let serial = c.last_configure(&t.xdg).unwrap();
    t.xdg.ack_configure(serial);
    let b = c.buffer(640, 480, 0xff);
    t.surface.attach(Some(&b), 0, 0);
    t.surface.commit();
    c.roundtrip();
    let l = srv.last_scene().layers[0].clone();
    assert_eq!((l.dst.size.w, l.dst.size.h), (640, 480));
}

#[test]
fn popup_placed_relative_to_parent_and_above_it() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(400, 300, 0xff);
    let parent_loc = srv.last_scene().layers[0].dst.loc;

    let pos = c.wm.create_positioner(&c.qh, ());
    pos.set_size(120, 80);
    pos.set_anchor_rect(10, 20, 1, 1);
    pos.set_anchor(xdg_positioner::Anchor::BottomRight);
    pos.set_gravity(xdg_positioner::Gravity::BottomRight);
    let ps = c.compositor.create_surface(&c.qh, ());
    let pxdg = c.wm.get_xdg_surface(&ps, &c.qh, ());
    let popup = pxdg.get_popup(Some(&t.xdg), &pos, &c.qh, ());
    ps.commit();
    c.roundtrip();
    let conf = *c.app.popup_configures.iter().rev().find(|p| p.0 == id(&popup)).expect("popup configure");
    assert_eq!((conf.1, conf.2, conf.3, conf.4), (11, 21, 120, 80));
    pxdg.ack_configure(c.last_configure(&pxdg).unwrap());
    let b = c.buffer(120, 80, 0xffff);
    ps.attach(Some(&b), 0, 0);
    ps.commit();
    c.roundtrip();
    let scene = srv.last_scene();
    assert_eq!(scene.layers.len(), 2);
    assert_eq!(scene.layers[0].surface.protocol_id(), id(&t.surface));
    let p = &scene.layers[1];
    assert_eq!(p.surface.protocol_id(), id(&ps));
    assert_eq!((p.dst.loc.x, p.dst.loc.y), (parent_loc.x + 11, parent_loc.y + 21));

    // a popup that would leave the output is moved back inside (flip / slide)
    let pos2 = c.wm.create_positioner(&c.qh, ());
    pos2.set_size(300, 300);
    pos2.set_anchor_rect(390, 290, 1, 1);
    pos2.set_anchor(xdg_positioner::Anchor::BottomRight);
    pos2.set_gravity(xdg_positioner::Gravity::BottomRight);
    pos2.set_constraint_adjustment(xdg_positioner::ConstraintAdjustment::FlipX | xdg_positioner::ConstraintAdjustment::FlipY);
    let s2 = c.compositor.create_surface(&c.qh, ());
    let x2 = c.wm.get_xdg_surface(&s2, &c.qh, ());
    let p2 = x2.get_popup(Some(&t.xdg), &pos2, &c.qh, ());
    s2.commit();
    c.roundtrip();
    let conf2 = *c.app.popup_configures.iter().rev().find(|p| p.0 == id(&p2)).unwrap();
    // the output is 1280x800 and the window sits near the top-left, so nothing needs flipping here;
    // what matters is that the popup ends up fully inside the output
    let (ox, oy) = (parent_loc.x + conf2.1, parent_loc.y + conf2.2);
    assert!(ox >= 0 && oy >= 0 && ox + conf2.3 <= 1280 && oy + conf2.4 <= 800, "{conf2:?} at {ox},{oy}");
}

#[test]
fn synchronized_subsurface_applies_with_parent() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(300, 200, 0xff);
    let child = c.compositor.create_surface(&c.qh, ());
    let sub = c.subcompositor.get_subsurface(&child, &t.surface, &c.qh, ());
    sub.set_position(15, 25);
    let b = c.buffer(50, 40, 0xff00);
    child.attach(Some(&b), 0, 0);
    child.commit();
    c.roundtrip();
    // synchronized (the default): nothing shows until the parent commits
    assert_eq!(srv.last_scene().layers.len(), 1);
    t.surface.commit();
    c.roundtrip();
    let scene = srv.last_scene();
    assert_eq!(scene.layers.len(), 2, "{scene:?}");
    let parent = scene.layers[0].dst.loc;
    let l = scene.layers.iter().find(|l| l.surface.protocol_id() == id(&child)).unwrap();
    assert_eq!((l.dst.loc.x - parent.x, l.dst.loc.y - parent.y), (15, 25));
    assert_eq!((l.dst.size.w, l.dst.size.h), (50, 40));

    // a new position is also applied only with the parent's commit
    sub.set_position(30, 35);
    child.commit();
    c.roundtrip();
    let l = srv.last_scene().layers.iter().find(|l| l.surface.protocol_id() == id(&child)).unwrap().clone();
    assert_eq!((l.dst.loc.x - parent.x, l.dst.loc.y - parent.y), (15, 25));
    t.surface.commit();
    c.roundtrip();
    let l = srv.last_scene().layers.iter().find(|l| l.surface.protocol_id() == id(&child)).unwrap().clone();
    assert_eq!((l.dst.loc.x - parent.x, l.dst.loc.y - parent.y), (30, 35));

    // desynchronized: the child's own commit applies at once
    sub.set_desync();
    let b2 = c.buffer(70, 60, 0xff00);
    child.attach(Some(&b2), 0, 0);
    child.commit();
    c.roundtrip();
    let l = srv.last_scene().layers.iter().find(|l| l.surface.protocol_id() == id(&child)).unwrap().clone();
    assert_eq!((l.dst.size.w, l.dst.size.h), (70, 60));
}

#[test]
fn viewport_scales_surface() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(200, 100, 0xff);
    let vp = c.viewporter.get_viewport(&t.surface, &c.qh, ());
    vp.set_destination(400, 200);
    t.surface.commit();
    c.roundtrip();
    let l = srv.last_scene().layers[0].clone();
    assert_eq!((l.dst.size.w, l.dst.size.h), (400, 200));
}

#[test]
fn copy_paste_between_clients() {
    let srv = TestServer::start();
    let mut a = srv.connect();
    let mut b = srv.connect();
    let da = a.ddm.get_data_device(&a.seat, &a.qh, ());
    let db = b.ddm.get_data_device(&b.seat, &b.qh, ());
    let _ta = a.map_toplevel(100, 100, 0xff);
    // a has keyboard focus: it sets the selection
    let src = a.ddm.create_data_source(&a.qh, ());
    src.offer("text/plain;charset=utf-8".into());
    a.app.source_payload = "xin chào, 日本語".as_bytes().to_vec();
    let serial = 1; // any serial: smithay checks keyboard focus, not the serial
    da.set_selection(Some(&src), serial);
    a.roundtrip();
    // b maps a window, gets focus and with it the selection
    let _tb = b.map_toplevel(100, 100, 0xff00);
    b.roundtrip();
    let offer = b.app.selection.clone().expect("selection offer on focus");
    let mimes = b.app.offers.iter().find(|(o, _)| o == &offer).unwrap().1.clone();
    assert!(mimes.iter().any(|m| m == "text/plain;charset=utf-8"), "{mimes:?}");
    let (mut rd, wr) = std::os::unix::net::UnixStream::pair().unwrap();
    offer.receive("text/plain;charset=utf-8".into(), wr.as_fd());
    drop(wr);
    b.roundtrip();
    // a answers the send request
    a.roundtrip();
    assert_eq!(a.app.source_sends, vec!["text/plain;charset=utf-8".to_string()]);
    let mut got = String::new();
    rd.set_read_timeout(Some(std::time::Duration::from_secs(5))).unwrap();
    rd.read_to_string(&mut got).unwrap();
    assert_eq!(got, "xin chào, 日本語");
    let _ = db;
}
