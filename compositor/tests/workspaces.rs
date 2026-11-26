//! Workspaces and ext-workspace-v1.
mod common;

use common::{TestServer, WS};
use kestrel_compositor::input::InputEvent;
use wayland_client::Proxy;
use wayland_protocols::ext::workspace::v1::client::ext_workspace_manager_v1::ExtWorkspaceManagerV1;

fn ids(srv: &TestServer) -> Vec<u32> {
    srv.last_scene().layers.iter().map(|l| l.surface.protocol_id()).collect()
}

#[test]
fn panel_switches_workspaces_and_windows_stay_on_theirs() {
    *WS.lock().unwrap() = None;
    let srv = TestServer::start();
    let mut c = srv.connect();
    let m: ExtWorkspaceManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    c.roundtrip();
    c.roundtrip();
    {
        let w = WS.lock().unwrap();
        let w = w.as_ref().unwrap();
        assert_eq!(w.handles.iter().map(|h| h.1.as_str()).collect::<Vec<_>>(), ["1", "2", "3", "4"]);
        assert_eq!(w.handles.iter().map(|h| h.2).collect::<Vec<_>>(), [1, 0, 0, 0]); // 1 = active
        assert!(w.dones >= 1);
    }
    let a = c.map_toplevel(200, 100, 0);
    assert_eq!(ids(&srv), [a.surface.id().protocol_id()]);
    // the panel activates workspace 2
    let h2 = WS.lock().unwrap().as_ref().unwrap().handles[1].0.clone();
    h2.activate();
    m.commit();
    c.roundtrip();
    a.surface.commit();
    c.roundtrip();
    assert!(ids(&srv).is_empty(), "workspace 2 is empty");
    assert_eq!(WS.lock().unwrap().as_ref().unwrap().handles.iter().map(|h| h.2).collect::<Vec<_>>(), [0, 1, 0, 0]);
    let b = c.map_toplevel(200, 100, 0);
    assert_eq!(ids(&srv), [b.surface.id().protocol_id()]);
    // Ctrl (29) + Alt (56) + Left (105) goes back to workspace 1
    for (code, p) in [(29, true), (56, true), (105, true), (105, false), (56, false), (29, false)] {
        srv.run(move |k| k.handle_input(InputEvent::Key { code, pressed: p, time: 1 }));
    }
    a.surface.commit();
    c.roundtrip();
    assert_eq!(ids(&srv), [a.surface.id().protocol_id()]);
    assert_eq!(c.app.keyboard_enter.last(), Some(&a.surface.id().protocol_id()));
}
