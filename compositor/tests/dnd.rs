//! Drag and drop between windows, on the desktop and across per-app windows.
mod common;

use common::TestServer;
use kestrel_compositor::{backend::WindowEvent, input::{InputEvent, BTN_LEFT}};
use wayland_client::Proxy;

/// A drag from window A dropped on window B: B is offered the data and gets the drop; the
/// source learns the drop was performed.
#[test]
fn drag_from_one_window_drops_on_another() {
    let srv = TestServer::start();
    let mut a = srv.connect();
    let mut b = srv.connect();
    let ta = a.map_toplevel(200, 200, 0x00ff0000);
    let tb = b.map_toplevel(200, 200, 0x0000ff00);
    // side by side: b (mapped last, so last in the stack) moved to the right of a
    srv.run(move |k| {
        let i = k.windows.len() - 1;
        k.windows[i].loc.x += 300;
        k.mark_dirty();
        k.render_if_dirty();
    });
    // the two clients' surfaces can share a protocol id: take the layers in stack order
    let scene = srv.last_scene();
    let (la, lb) = (scene.layers[scene.layers.len() - 2].dst, scene.layers[scene.layers.len() - 1].dst);
    // b is placed offset from a; pick points only inside each (b is on top where they overlap)
    let pa = (la.loc.x as f64 + 5.0, la.loc.y as f64 + 5.0);
    let pb = ((lb.loc.x + lb.size.w) as f64 - 5.0, (lb.loc.y + lb.size.h) as f64 - 5.0);
    let db = b.ddm.get_data_device(&b.seat, &b.qh, ());
    let da = a.ddm.get_data_device(&a.seat, &a.qh, ());
    b.roundtrip(); // b's data device must exist before the drag reaches it
    srv.run(move |k| k.handle_input(InputEvent::PointerMotion { x: pa.0, y: pa.1, time: 1 }));
    srv.run(|k| k.handle_input(InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 2 }));
    a.roundtrip();
    b.roundtrip();
    let src = a.ddm.create_data_source(&a.qh, ());
    src.offer("text/plain".into());
    src.set_actions(wayland_client::protocol::wl_data_device_manager::DndAction::Copy);
    da.start_drag(Some(&src), &ta.surface, None, a.app.button_serial);
    a.roundtrip();
    srv.run(move |k| k.handle_input(InputEvent::PointerMotion { x: pb.0, y: pb.1, time: 3 }));
    b.roundtrip();
    assert_eq!(b.app.dnd_enters.last(), Some(&tb.surface.id().protocol_id()), "b entered");
    assert!(b.app.offers.iter().any(|(_, m)| m.contains(&"text/plain".to_string())), "b offered text/plain");
    // b accepts, then the button is released over it
    let offer = b.app.offers.last().unwrap().0.clone();
    offer.accept(0, Some("text/plain".into()));
    offer.set_actions(wayland_client::protocol::wl_data_device_manager::DndAction::Copy, wayland_client::protocol::wl_data_device_manager::DndAction::Copy);
    b.roundtrip();
    srv.run(|k| k.handle_input(InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 4 }));
    b.roundtrip();
    a.roundtrip();
    assert_eq!(b.app.dnd_drops, 1, "dropped on b");
    assert!(a.app.source_events.contains(&"performed"), "source told: {:?}", a.app.source_events);
    let _ = db;
}

/// Per-app windows: the host is told when a drag starts (from which window) and ends; input
/// from the window it moves into carries it there.
#[test]
fn per_app_drag_is_carried_by_the_host() {
    let srv = TestServer::start();
    let mut a = srv.connect();
    let mut b = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let ta = a.map_toplevel(200, 200, 0x00ff0000);
    let tb = b.map_toplevel(200, 200, 0x0000ff00);
    let ids: Vec<u32> = srv.window_events().iter().filter_map(|e| if let WindowEvent::Open { id, .. } = e { Some(*id) } else { None }).collect();
    let (ida, idb) = (ids[0], ids[1]);
    srv.run(move |k| k.app_window_size(ida, (200, 200)));
    srv.run(move |k| k.app_window_size(idb, (200, 200)));
    a.roundtrip();
    b.roundtrip();
    a.follow_configure(&ta, (0, 0));
    b.follow_configure(&tb, (0, 0));
    let db = b.ddm.get_data_device(&b.seat, &b.qh, ());
    let da = a.ddm.get_data_device(&a.seat, &a.qh, ());
    b.roundtrip(); // b's data device must exist before the drag reaches it
    srv.run(move |k| k.handle_input_from(ida, InputEvent::PointerMotion { x: 50.0, y: 50.0, time: 1 }));
    srv.run(move |k| k.handle_input_from(ida, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 2 }));
    a.roundtrip();
    let src = a.ddm.create_data_source(&a.qh, ());
    src.offer("text/plain".into());
    da.start_drag(Some(&src), &ta.surface, None, a.app.button_serial);
    a.roundtrip();
    assert!(srv.window_events().contains(&WindowEvent::DragStart { root: ida, touch: None }));
    // the host's drag reaches window b: motion from b's window enters b's surface
    srv.run(move |k| k.handle_input_from(idb, InputEvent::PointerMotion { x: 60.0, y: 60.0, time: 3 }));
    b.roundtrip();
    assert_eq!(b.app.dnd_enters.last(), Some(&tb.surface.id().protocol_id()));
    srv.run(move |k| k.handle_input_from(idb, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 4 }));
    b.roundtrip();
    assert!(srv.window_events().contains(&WindowEvent::DragEnd));
    let _ = db;
}

/// A touch cancelled during a touch drag aborts it; a release would have dropped it.
#[test]
fn a_cancelled_touch_aborts_a_touch_drag_instead_of_dropping() {
    use kestrel_compositor::input::TouchKind;
    let srv = TestServer::start();
    let mut a = srv.connect();
    let ta = a.map_toplevel(200, 200, 0x00ff0000);
    let da = a.ddm.get_data_device(&a.seat, &a.qh, ());
    let p = srv.last_scene().layers[0].dst.loc;
    let (x, y) = (p.x as f64 + 20.0, p.y as f64 + 30.0);
    let send = |kind, x, y, time| {
        srv.run(move |k| k.handle_input(InputEvent::Touch { kind, id: 0, x, y, time }));
        srv.run(|k| k.handle_input(InputEvent::TouchFrame));
    };
    send(TouchKind::Down, x, y, 1);
    send(TouchKind::Motion, x + 30.0, y, 2);
    a.roundtrip();
    assert!(a.app.touch.iter().any(|t| t.0 == "down"), "the app got the touch: {:?}", a.app.touch);
    let src = a.ddm.create_data_source(&a.qh, ());
    src.offer("text/plain".into());
    src.set_actions(wayland_client::protocol::wl_data_device_manager::DndAction::Copy);
    da.start_drag(Some(&src), &ta.surface, None, a.app.touch_serial);
    a.roundtrip();
    // the window under the finger is offered the data and accepts it: a release would drop there
    send(TouchKind::Motion, x + 40.0, y, 3);
    a.roundtrip();
    let offer = a.app.offers.last().expect("offered").0.clone();
    offer.accept(0, Some("text/plain".into()));
    offer.set_actions(wayland_client::protocol::wl_data_device_manager::DndAction::Copy, wayland_client::protocol::wl_data_device_manager::DndAction::Copy);
    a.roundtrip();
    send(TouchKind::Cancel, 0.0, 0.0, 4);
    a.roundtrip();
    assert!(a.app.source_events.contains(&"cancelled"), "{:?}", a.app.source_events);
    assert!(!a.app.source_events.contains(&"performed"), "{:?}", a.app.source_events);
}
