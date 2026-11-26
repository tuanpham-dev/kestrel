//! wlr-screencopy composes the last scene into the client's buffer.
mod common;

use common::{TestServer, COPY};
use wayland_client::Proxy;
use wayland_protocols_wlr::screencopy::v1::client::zwlr_screencopy_manager_v1::ZwlrScreencopyManagerV1;

fn px(map: &[u8], w: usize, x: usize, y: usize) -> u32 {
    let i = (y * w + x) * 4;
    u32::from_le_bytes([map[i], map[i + 1], map[i + 2], map[i + 3]]) & 0x00ff_ffff
}

#[test]
fn captures_output_and_region() {
    *COPY.lock().unwrap() = None;
    let srv = TestServer::start();
    let mut c = srv.connect();
    let red = c.map_toplevel(200, 100, 0x00ff0000);
    let green = c.map_toplevel(100, 50, 0x0000ff00);
    let scene = srv.last_scene();
    let r = scene.layers.iter().find(|l| l.surface.protocol_id() == red.surface.id().protocol_id()).unwrap().dst;
    let g = scene.layers.iter().find(|l| l.surface.protocol_id() == green.surface.id().protocol_id()).unwrap().dst;
    let m: ZwlrScreencopyManagerV1 = c.registry.bind(&c.qh, 1..=3, ()).unwrap();
    let f = m.capture_output(0, &c.output, &c.qh, ());
    c.roundtrip();
    let info = COPY.lock().unwrap().clone().unwrap();
    assert_eq!(info.size, Some((1280, 800, 1280 * 4)));
    assert!(info.buffer_done);
    let (b, map) = c.buffer_mapped(1280, 800);
    f.copy(&b);
    c.roundtrip();
    assert!(COPY.lock().unwrap().as_ref().unwrap().ready);
    assert_eq!(px(map, 1280, (g.loc.x + 10) as usize, (g.loc.y + 10) as usize), 0x00ff00, "green on top");
    assert_eq!(px(map, 1280, (r.loc.x + 2) as usize, (r.loc.y + 2) as usize), 0xff0000, "red visible outside green");
    assert_eq!(px(map, 1280, 2, 2), 0, "background");
    // a region: the 20x10 logical pixels at the red window's corner
    *COPY.lock().unwrap() = None;
    let f2 = m.capture_output_region(0, &c.output, r.loc.x, r.loc.y, 20, 10, &c.qh, ());
    c.roundtrip();
    assert_eq!(COPY.lock().unwrap().as_ref().unwrap().size, Some((20, 10, 80)));
    let (b2, map2) = c.buffer_mapped(20, 10);
    f2.copy(&b2);
    c.roundtrip();
    assert!(COPY.lock().unwrap().as_ref().unwrap().ready);
    assert_eq!(px(map2, 20, 0, 0), 0xff0000);
    assert_eq!(px(map2, 20, 19, 9), 0xff0000);
    // a wrong-sized buffer is the protocol's invalid_buffer error (on its own connection: the
    // error ends it)
    let mut c2 = srv.connect();
    let m2: ZwlrScreencopyManagerV1 = c2.registry.bind(&c2.qh, 1..=3, ()).unwrap();
    let f3 = m2.capture_output(0, &c2.output, &c2.qh, ());
    c2.roundtrip();
    let (b3, _) = c2.buffer_mapped(10, 10);
    f3.copy(&b3);
    let err = c2.try_roundtrip().expect_err("invalid_buffer");
    assert!(err.contains("does not match"), "{err}");
    // a frame is copied once
    let mut c3 = srv.connect();
    let m3: ZwlrScreencopyManagerV1 = c3.registry.bind(&c3.qh, 1..=3, ()).unwrap();
    let f4 = m3.capture_output(0, &c3.output, &c3.qh, ());
    c3.roundtrip();
    let (b4, _) = c3.buffer_mapped(1280, 800);
    f4.copy(&b4);
    c3.roundtrip();
    f4.copy(&b4);
    let err = c3.try_roundtrip().expect_err("already_used");
    assert!(err.contains("already copied"), "{err}");
}
