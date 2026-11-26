//! The compositor tells the app what the keys print and the lock state.
mod common;

use common::TestServer;

#[test]
fn keymap_reported_once_at_start_and_not_for_the_typing_keymap() {
    let srv = TestServer::start();
    srv.run(|_| {});
    {
        let r = srv.record.lock().unwrap();
        assert_eq!(r.keymaps.len(), 1, "one keymap at start");
        assert!(r.keymaps[0].starts_with("layout us level3="), "{}", r.keymaps[0]);
        assert!(r.keymaps[0].lines().count() > 48);
        assert_eq!(r.key_locks.last(), Some(&(false, false)));
    }
    // characters the layout lacks go through a temporary keymap: no new labels
    srv.run(|k| k.type_text("日本"));
    assert_eq!(srv.record.lock().unwrap().keymaps.len(), 1);
}

#[test]
fn caps_lock_is_reported() {
    let srv = TestServer::start();
    srv.run(|k| {
        k.handle_input(kestrel_compositor::input::InputEvent::Key { code: 58, pressed: true, time: 1 });
        k.handle_input(kestrel_compositor::input::InputEvent::Key { code: 58, pressed: false, time: 2 });
    });
    assert_eq!(srv.record.lock().unwrap().key_locks.last(), Some(&(true, false)));
    srv.run(|k| {
        k.handle_input(kestrel_compositor::input::InputEvent::Key { code: 58, pressed: true, time: 3 });
        k.handle_input(kestrel_compositor::input::InputEvent::Key { code: 58, pressed: false, time: 4 });
    });
    assert_eq!(srv.record.lock().unwrap().key_locks.last(), Some(&(false, false)));
}
