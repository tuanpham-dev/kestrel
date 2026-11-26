//! The compositor as input method (text-input v3) for Android's on-screen keyboard.
mod common;

use common::TestServer;
use kestrel_compositor::ime::ImeEvent;
use wayland_protocols::wp::text_input::zv3::client::{
    zwp_text_input_manager_v3::ZwpTextInputManagerV3,
    zwp_text_input_v3::{ContentHint, ContentPurpose},
};

#[test]
fn keyboard_shows_for_a_text_field_and_types_into_it() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = c.map_toplevel(300, 200, 0x00ff0000);
    let m: ZwpTextInputManagerV3 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let ti = m.get_text_input(&c.seat, &c.qh, ());
    c.roundtrip();
    assert!(c.app.text_input_events.contains(&"enter".to_string()), "focused text input entered: {:?}", c.app.text_input_events);
    // the app focuses a field: enable, its content and cursor, commit
    ti.enable();
    ti.set_content_type(ContentHint::Lowercase, ContentPurpose::Email);
    ti.set_surrounding_text("hello wörld".into(), 6, 6);
    ti.set_cursor_rectangle(10, 20, 2, 16);
    ti.commit();
    c.roundtrip();
    let ev = srv.ime_events();
    assert!(matches!(ev.first(), Some(ImeEvent::Show { root: 0, purpose: 6, .. })), "{ev:?}");
    assert!(ev.contains(&ImeEvent::Surrounding { text: "hello wörld".into(), cursor: 6, anchor: 6 }), "{ev:?}");
    assert!(ev.iter().any(|e| matches!(e, ImeEvent::Cursor { root: 0, w: 2, h: 16, .. })), "{ev:?}");
    // the keyboard composes, then commits replacing a word before the cursor
    c.app.text_input_events.clear();
    srv.run(|k| k.ime_update(0, 0, None, Some(("xin".into(), 3, 3))));
    c.roundtrip();
    srv.run(|k| k.ime_update(6, 0, Some("xin chào".into()), None));
    c.roundtrip();
    let got = c.app.text_input_events.clone();
    assert_eq!(got, vec![
        "preedit Some(\"xin\") 3 3", "done",
        "delete 6 0", "commit Some(\"xin chào\")", "preedit None 0 0", "done",
    ]);
    // the field loses focus: the keyboard hides
    ti.disable();
    ti.commit();
    c.roundtrip();
    assert_eq!(srv.ime_events().last(), Some(&ImeEvent::Hide));
}

/// Text for an app without text-input is typed as keys through a temporary keymap, and the
/// user's keymap comes back.
#[test]
fn text_is_typed_as_keys_with_a_temporary_keymap() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = c.map_toplevel(300, 200, 0x00ff0000);
    c.roundtrip();
    let (maps, keys) = (c.app.keymaps, c.app.keys.len());
    srv.run(|k| k.type_text("aé日é"));
    c.roundtrip();
    // three distinct characters on keycodes 9, 10, 11 (evdev 1, 2, 3); é twice
    assert_eq!(c.app.keys[keys..], [(1, true), (1, false), (2, true), (2, false), (3, true), (3, false), (2, true), (2, false)]);
    assert_eq!(c.app.keymaps, maps + 2, "temporary keymap, then the user's again");
}

/// Focus moving to another client takes the keyboard away from the field that had it.
#[test]
fn keyboard_hides_when_focus_moves_to_another_client() {
    let srv = TestServer::start();
    let mut a = srv.connect();
    let mut b = srv.connect();
    let _ta = a.map_toplevel(300, 200, 0x00ff0000);
    let m: ZwpTextInputManagerV3 = a.registry.bind(&a.qh, 1..=1, ()).unwrap();
    let ti = m.get_text_input(&a.seat, &a.qh, ());
    a.roundtrip();
    ti.enable();
    ti.commit();
    a.roundtrip();
    assert!(matches!(srv.ime_events().last(), Some(ImeEvent::Show { .. })));
    // another app's window maps and takes the focus
    let _tb = b.map_toplevel(200, 100, 0x0000ff00);
    b.roundtrip();
    assert_eq!(srv.ime_events().last(), Some(&ImeEvent::Hide));
}

/// Text the layout has is typed with the layout's own keys (Shift for capitals), without a
/// keymap change, so X11 apps (which apply keymaps asynchronously) get it right.
#[test]
fn plain_text_uses_the_layouts_keys() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = c.map_toplevel(300, 200, 0x00ff0000);
    c.roundtrip();
    let (maps, keys) = (c.app.keymaps, c.app.keys.len());
    srv.run(|k| k.type_text("Ab"));
    c.roundtrip();
    assert_eq!(c.app.keys[keys..], [(42, true), (30, true), (30, false), (42, false), (48, true), (48, false)]);
    assert_eq!(c.app.keymaps, maps, "no keymap change");
}

/// With Caps Lock on, letters need the opposite Shift; after a temporary keymap, Caps Lock is
/// still on (it used to be reset).
#[test]
fn caps_lock_is_honoured_and_kept() {
    use kestrel_compositor::input::InputEvent;
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = c.map_toplevel(300, 200, 0x00ff0000);
    c.roundtrip();
    srv.run(|k| k.handle_input(InputEvent::Key { code: 58, pressed: true, time: 1 }));
    srv.run(|k| k.handle_input(InputEvent::Key { code: 58, pressed: false, time: 2 }));
    c.roundtrip();
    let keys = c.app.keys.len();
    srv.run(|k| k.type_text("Ab"));
    c.roundtrip();
    // A: no Shift (Caps gives the capital); b: Shift (Caps would give B)
    assert_eq!(c.app.keys[keys..], [(30, true), (30, false), (42, true), (48, true), (48, false), (42, false)]);
    srv.run(|k| k.type_text("é"));
    let caps = std::sync::Arc::new(std::sync::Mutex::new(false));
    let c2 = caps.clone();
    srv.run(move |k| *c2.lock().unwrap() = k.seat.get_keyboard().unwrap().modifier_state().caps_lock);
    assert!(*caps.lock().unwrap(), "Caps Lock survives the temporary keymap");
}

/// A text field enabled without a press on its app just before (SDL enables text input for every
/// window at start) is shown untapped: the host records it and keeps the keyboard down. A press
/// on the app (a click here; a touch or the pen the same) then a new enable is tapped.
#[test]
fn only_a_field_enabled_after_a_press_on_its_app_is_tapped() {
    use kestrel_compositor::input::{InputEvent, BTN_LEFT};
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = c.map_toplevel(300, 200, 0x00ff0000);
    let m: ZwpTextInputManagerV3 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let ti = m.get_text_input(&c.seat, &c.qh, ());
    c.roundtrip();
    ti.enable();
    ti.commit();
    c.roundtrip();
    assert!(matches!(srv.ime_events().last(), Some(ImeEvent::Show { tapped: false, .. })), "{:?}", srv.ime_events());
    // a click on the window, then the app enables the field again (GTK does on the release of a tap)
    let (tx, rx) = std::sync::mpsc::channel();
    srv.run(move |k| tx.send(k.windows.last().map(|w| ((w.loc.x as f64 + 10.0) * k.scale(), (w.loc.y as f64 + 10.0) * k.scale()))).unwrap());
    let (x, y) = rx.recv().unwrap().unwrap();
    srv.run(move |k| k.handle_input(InputEvent::PointerMotion { x, y, time: 10 }));
    srv.run(|k| k.handle_input(InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 11 }));
    srv.run(|k| k.handle_input(InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 12 }));
    ti.enable();
    ti.commit();
    c.roundtrip();
    assert!(matches!(srv.ime_events().last(), Some(ImeEvent::Show { tapped: true, .. })), "{:?}", srv.ime_events());
    // a press on another app does not count for this one
    let mut b = srv.connect();
    let _tb = b.map_toplevel(100, 100, 0x0000ff00);
    b.roundtrip();
    let (tx, rx) = std::sync::mpsc::channel();
    srv.run(move |k| {
        let w = k.windows.last();
        tx.send(w.map(|w| ((w.loc.x as f64 + 10.0) * k.scale(), (w.loc.y as f64 + 10.0) * k.scale(), w.wl_surface()))).unwrap();
    });
    let (x, y, sb) = rx.recv().unwrap().unwrap();
    srv.run(move |k| k.handle_input(InputEvent::PointerMotion { x, y, time: 20 }));
    srv.run(|k| k.handle_input(InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 21 }));
    srv.run(|k| k.handle_input(InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 22 }));
    let (tx, rx) = std::sync::mpsc::channel();
    srv.run(move |k| tx.send(k.seat.get_keyboard().and_then(|kb| kb.current_focus()) == sb).unwrap());
    assert!(rx.recv().unwrap(), "the click focused the second app");
    // the first app's field, focused again by the program and not by a press
    srv.run(|k| { let s = k.windows.first().and_then(|w| w.wl_surface()); k.focus(s.as_ref()); });
    ti.enable();
    ti.commit();
    c.roundtrip();
    assert!(matches!(srv.ime_events().last(), Some(ImeEvent::Show { tapped: false, .. })), "{:?}", srv.ime_events());
}
