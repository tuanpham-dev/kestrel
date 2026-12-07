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

/// Releases of one buffer the client has seen.
fn releases(c: &common::Client, b: &wayland_client::protocol::wl_buffer::WlBuffer) -> usize {
    c.app.released.iter().filter(|r| **r == id(b)).count()
}

#[test]
fn buffer_replaced_before_presented_is_released() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(200, 100, 0xff);
    // two commits in one batch: the first buffer never reaches a scene
    let a = c.buffer(200, 100, 0xff00);
    let b = c.buffer(200, 100, 0xff0000);
    t.surface.attach(Some(&a), 0, 0);
    t.surface.commit();
    t.surface.attach(Some(&b), 0, 0);
    t.surface.commit();
    c.roundtrip();
    c.roundtrip();
    assert_eq!(releases(&c, &a), 1, "{:?}", c.app.released);
}

#[test]
fn buffer_presented_attached_again_and_replaced_is_released_once() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(200, 100, 0xff);
    let a = c.buffer(200, 100, 0xff00);
    t.surface.attach(Some(&a), 0, 0);
    t.surface.commit();
    c.roundtrip();
    c.roundtrip();
    assert!(srv.last_scene().layers.iter().any(|l| smithay::reexports::wayland_server::Resource::id(&l.buffer).protocol_id() == id(&a)), "a is shown");
    assert_eq!(releases(&c, &a), 0);
    // a again (new damage), then b, before the next scene
    let b = c.buffer(200, 100, 0xff0000);
    t.surface.attach(Some(&a), 0, 0);
    t.surface.commit();
    t.surface.attach(Some(&b), 0, 0);
    t.surface.commit();
    c.roundtrip();
    c.roundtrip();
    // and further scenes after it
    let d = c.buffer(200, 100, 0xff);
    t.surface.attach(Some(&d), 0, 0);
    t.surface.commit();
    c.roundtrip();
    c.roundtrip();
    assert_eq!(releases(&c, &a), 1, "{:?}", c.app.released);
    assert_eq!(releases(&c, &b), 1, "{:?}", c.app.released);
}

#[test]
fn buffer_unmapped_before_presented_is_released() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(200, 100, 0xff);
    // a buffer, then no buffer, before any scene shows it (a client hiding its window at once)
    let a = c.buffer(200, 100, 0xff00);
    t.surface.attach(Some(&a), 0, 0);
    t.surface.commit();
    t.surface.attach(None, 0, 0);
    t.surface.commit();
    c.roundtrip();
    c.roundtrip();
    assert_eq!(releases(&c, &a), 1, "{:?}", c.app.released);
}

#[test]
fn buffer_of_destroyed_surface_is_released() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = c.map_toplevel(200, 100, 0xff);
    // the surface goes with a buffer no scene showed; the client keeps the buffer for its next surface
    let a = c.buffer(200, 100, 0xff00);
    t.surface.attach(Some(&a), 0, 0);
    t.surface.commit();
    t.toplevel.destroy();
    t.xdg.destroy();
    t.surface.destroy();
    c.roundtrip();
    c.roundtrip();
    assert_eq!(releases(&c, &a), 1, "{:?}", c.app.released);
}

mod toplevel_icon {
    use super::common::{App, TestServer};
    use wayland_client::{Connection, Dispatch, QueueHandle};
    use wayland_protocols::xdg::toplevel_icon::v1::client::{
        xdg_toplevel_icon_manager_v1::{self, XdgToplevelIconManagerV1},
        xdg_toplevel_icon_v1::XdgToplevelIconV1,
    };

    // the sizes the manager announced, kept per test thread
    std::thread_local! { static SIZES: std::cell::RefCell<Vec<i32>> = const { std::cell::RefCell::new(Vec::new()) }; }

    impl Dispatch<XdgToplevelIconManagerV1, ()> for App {
        fn event(_: &mut Self, _: &XdgToplevelIconManagerV1, e: xdg_toplevel_icon_manager_v1::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
            if let xdg_toplevel_icon_manager_v1::Event::IconSize { size } = e {
                SIZES.with(|s| s.borrow_mut().push(size));
            }
        }
    }
    impl Dispatch<XdgToplevelIconV1, ()> for App {
        fn event(_: &mut Self, _: &XdgToplevelIconV1, _: <XdgToplevelIconV1 as wayland_client::Proxy>::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {}
    }

    /// The own icon of the one window: side and first pixel (RGBA).
    fn own_icon(srv: &TestServer) -> Option<(u32, [u8; 4])> {
        let (tx, rx) = std::sync::mpsc::channel();
        srv.run(move |k| {
            let i = k.windows.first().and_then(|w| w.own_icon.clone()).map(|i| (i.w, [i.rgba[0], i.rgba[1], i.rgba[2], i.rgba[3]]));
            tx.send(i).unwrap();
        });
        rx.recv().unwrap()
    }

    #[test]
    fn window_takes_the_icon_it_sets() {
        let srv = TestServer::start();
        let mut c = srv.connect();
        let m: XdgToplevelIconManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
        c.roundtrip();
        let mut sizes = SIZES.with(|s| s.borrow().clone());
        sizes.sort();
        assert_eq!(sizes, vec![32, 48, 64, 128]);
        let t = c.map_toplevel(200, 100, 0xff);
        assert_eq!(own_icon(&srv), None);
        // two sizes: the larger is kept; XRGB 0x00102030 is R 0x10, G 0x20, B 0x30, opaque
        let icon = m.create_icon(&c.qh, ());
        let small = c.buffer(32, 32, 0x00ff0000);
        let big = c.buffer(64, 64, 0x00102030);
        icon.add_buffer(&small, 1);
        icon.add_buffer(&big, 1);
        m.set_icon(&t.toplevel, Some(&icon));
        // the client may let go of the icon at once; it applies with the next commit
        icon.destroy();
        c.roundtrip();
        assert_eq!(own_icon(&srv), None, "double-buffered");
        t.surface.commit();
        c.roundtrip();
        assert_eq!(own_icon(&srv), Some((64, [0x10, 0x20, 0x30, 0xff])));
        // a name only: no pixels, no icon
        let named = m.create_icon(&c.qh, ());
        named.set_name("wine".into());
        m.set_icon(&t.toplevel, Some(&named));
        t.surface.commit();
        c.roundtrip();
        assert_eq!(own_icon(&srv), None);
        // unset
        let again = m.create_icon(&c.qh, ());
        again.add_buffer(&small, 1);
        m.set_icon(&t.toplevel, Some(&again));
        t.surface.commit();
        c.roundtrip();
        assert_eq!(own_icon(&srv).map(|i| i.0), Some(32));
        m.set_icon(&t.toplevel, None);
        t.surface.commit();
        c.roundtrip();
        assert_eq!(own_icon(&srv), None);
    }
    #[test]
    fn a_buffer_destroyed_before_its_icon_is_no_error() {
        let srv = TestServer::start();
        let mut c = srv.connect();
        let m: XdgToplevelIconManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
        let t = c.map_toplevel(200, 100, 0xff);
        // as Wine 11 does: the icon is set, then its buffer goes while the icon object lives;
        // the commit that applies it comes after
        let icon = m.create_icon(&c.qh, ());
        let b = c.buffer(48, 48, 0x00102030);
        icon.add_buffer(&b, 1);
        m.set_icon(&t.toplevel, Some(&icon));
        b.destroy();
        assert_eq!(c.try_roundtrip(), Ok(()), "no protocol error");
        t.surface.commit();
        assert_eq!(c.try_roundtrip(), Ok(()));
        // the pixels were copied when the icon was set
        assert_eq!(own_icon(&srv), Some((48, [0x10, 0x20, 0x30, 0xff])));
        // a buffer destroyed before the icon is set: no icon, still no error
        let icon2 = m.create_icon(&c.qh, ());
        let b2 = c.buffer(32, 32, 0xff);
        icon2.add_buffer(&b2, 1);
        b2.destroy();
        m.set_icon(&t.toplevel, Some(&icon2));
        t.surface.commit();
        assert_eq!(c.try_roundtrip(), Ok(()));
        assert_eq!(own_icon(&srv), None);
        // more buffers added to an icon after one of its buffers went: one of another size (the
        // dead one is looked at), then one of the dead one's size (it takes the dead one's place)
        let icon3 = m.create_icon(&c.qh, ());
        let b3 = c.buffer(48, 48, 0xff);
        icon3.add_buffer(&b3, 1);
        b3.destroy();
        assert_eq!(c.try_roundtrip(), Ok(()));
        let b4 = c.buffer(32, 32, 0xff);
        icon3.add_buffer(&b4, 1);
        let b5 = c.buffer(48, 48, 0x00405060);
        icon3.add_buffer(&b5, 1);
        assert_eq!(c.try_roundtrip(), Ok(()), "no protocol error, the compositor still answers");
        m.set_icon(&t.toplevel, Some(&icon3));
        t.surface.commit();
        assert_eq!(c.try_roundtrip(), Ok(()));
        assert_eq!(own_icon(&srv), Some((48, [0x40, 0x50, 0x60, 0xff])));
        icon.destroy();
        icon2.destroy();
        icon3.destroy();
        assert_eq!(c.try_roundtrip(), Ok(()));
    }
}
