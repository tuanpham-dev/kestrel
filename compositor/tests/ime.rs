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

/// A field that reports its text twice for one update (cursor rectangle and text on separate commits) and none for another:
/// each report reaches the host, in order, as it was made, so the host can match them to its updates by their text.
#[test]
fn every_report_of_the_fields_text_reaches_the_host_in_order() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = c.map_toplevel(300, 200, 0x00ff0000);
    let m: ZwpTextInputManagerV3 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let ti = m.get_text_input(&c.seat, &c.qh, ());
    c.roundtrip();
    ti.enable();
    ti.set_surrounding_text("".into(), 0, 0);
    ti.commit();
    c.roundtrip();
    let surrounding = |srv: &TestServer| -> Vec<(String, u32)> {
        srv.ime_events().into_iter().filter_map(|e| match e {
            ImeEvent::Surrounding { text, cursor, .. } => Some((text, cursor)),
            _ => None,
        }).collect()
    };
    let before = surrounding(&srv).len();
    // update one: the keyboard composes "h"; the field answers with its text twice
    srv.run(|k| k.ime_update(0, 0, Some("h".into()), None));
    c.roundtrip();
    ti.set_surrounding_text("h".into(), 1, 1);
    ti.commit();
    ti.set_surrounding_text("h".into(), 1, 1);
    ti.set_cursor_rectangle(12, 20, 2, 16);
    ti.commit();
    // update two: no answer at all; then the field's own change
    srv.run(|k| k.ime_update(0, 0, Some("e".into()), None));
    c.roundtrip();
    ti.set_surrounding_text("hello".into(), 5, 5);
    ti.commit();
    c.roundtrip();
    let got = surrounding(&srv)[before..].to_vec();
    assert_eq!(got, vec![("h".to_string(), 1), ("h".to_string(), 1), ("hello".to_string(), 5)]);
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

/// Forty letters typed in one burst, one call per letter and then all in one call, reach the app as
/// forty presses and releases in the order they were typed: nothing lost, doubled or swapped, and no
/// keymap change in between. (Delivery time is a device check; this guards the order.)
#[test]
fn forty_letters_in_one_burst_keep_their_order() {
    // evdev codes of a to z on the US layout
    let code = |ch: char| -> u32 {
        const ROWS: [(&str, u32); 3] = [("qwertyuiop", 16), ("asdfghjkl", 30), ("zxcvbnm", 44)];
        ROWS.iter().find_map(|(row, first)| row.find(ch).map(|i| first + i as u32)).unwrap()
    };
    let text: String = ('a'..='z').chain('a'..='n').collect();
    assert_eq!(text.len(), 40);
    let want: Vec<(u32, bool)> = text.chars().flat_map(|ch| [(code(ch), true), (code(ch), false)]).collect();
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = c.map_toplevel(300, 200, 0x00ff0000);
    c.roundtrip();
    let (maps, keys) = (c.app.keymaps, c.app.keys.len());
    for ch in text.chars() {
        srv.run(move |k| k.type_text(&ch.to_string()));
    }
    c.roundtrip();
    assert_eq!(c.app.keys[keys..], want[..], "one call per letter");
    let keys = c.app.keys.len();
    srv.run({ let t = text.clone(); move |k| k.type_text(&t) });
    c.roundtrip();
    assert_eq!(c.app.keys[keys..], want[..], "all in one call");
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
    // (GTK sends where the field's cursor is with the enable)
    ti.enable();
    ti.set_cursor_rectangle(10, 20, 2, 16);
    ti.commit();
    c.roundtrip();
    assert!(srv.ime_events().iter().any(|e| matches!(e, ImeEvent::Show { tapped: true, .. })), "{:?}", srv.ime_events());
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

/// Clicks the middle-ish of the newest window (its top-left plus 10 units).
fn click_newest(srv: &TestServer, time: u32) {
    use kestrel_compositor::input::{InputEvent, BTN_LEFT};
    let (tx, rx) = std::sync::mpsc::channel();
    srv.run(move |k| tx.send(k.windows.last().map(|w| ((w.loc.x as f64 + 10.0) * k.scale(), (w.loc.y as f64 + 10.0) * k.scale()))).unwrap());
    let (x, y) = rx.recv().unwrap().unwrap();
    srv.run(move |k| k.handle_input(InputEvent::PointerMotion { x, y, time }));
    srv.run(move |k| k.handle_input(InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: time + 1 }));
    srv.run(move |k| k.handle_input(InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: time + 2 }));
}

fn shows(srv: &TestServer) -> Vec<bool> {
    srv.ime_events().iter().filter_map(|e| if let ImeEvent::Show { tapped, .. } = e { Some(*tapped) } else { None }).collect()
}

/// Wine (no wl_touch) enables a field for every window that takes the keyboard, with no text and
/// no cursor: a press that only focuses the window (a list, a game) does not bring the keyboard.
/// A real field shows a caret (the cursor rectangle) right after: then the press counts, once.
#[test]
fn a_bare_field_is_tapped_only_once_it_shows_a_cursor() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    c.touch.release();
    let _t = c.map_toplevel(300, 200, 0x00ff0000);
    let m: ZwpTextInputManagerV3 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let ti = m.get_text_input(&c.seat, &c.qh, ());
    c.roundtrip();
    click_newest(&srv, 10);
    ti.enable();
    ti.set_content_type(ContentHint::None, ContentPurpose::Normal);
    ti.commit();
    c.roundtrip();
    assert_eq!(shows(&srv), vec![false], "recorded, keyboard down: {:?}", srv.ime_events());
    // the caret appears: the press just before asked for this field
    ti.set_cursor_rectangle(40, 30, 1, 18);
    ti.commit();
    c.roundtrip();
    assert_eq!(shows(&srv), vec![false, true], "{:?}", srv.ime_events());
    let ev = srv.ime_events();
    let show = ev.iter().rposition(|e| matches!(e, ImeEvent::Show { .. })).unwrap();
    assert!(ev[show..].iter().any(|e| matches!(e, ImeEvent::Cursor { h: 18, .. })), "the cursor follows the show: {ev:?}");
    // the caret moves on: no more shows
    ti.set_cursor_rectangle(60, 30, 1, 18);
    ti.commit();
    c.roundtrip();
    assert_eq!(shows(&srv), vec![false, true]);
    // the field goes and comes back bare after another press: recorded only, until a caret
    ti.disable();
    ti.commit();
    c.roundtrip();
    assert_eq!(srv.ime_events().last(), Some(&ImeEvent::Hide));
    click_newest(&srv, 20);
    ti.enable();
    ti.commit();
    c.roundtrip();
    assert_eq!(shows(&srv), vec![false, true, false]);
}

/// A Windows program shows a caret wherever its keyboard focus goes. A press elsewhere (on Next, after which the
/// installer's licence box gets the focus and a caret; on a folder in a Save-as dialog's tree beside the file-name
/// box) brings no keyboard: the press must have landed on the caret's line. A tap on the text itself still does.
#[test]
fn a_caret_away_from_the_press_brings_no_keyboard() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    c.touch.release();
    let _t = c.map_toplevel(300, 200, 0x00ff0000);
    let m: ZwpTextInputManagerV3 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let ti = m.get_text_input(&c.seat, &c.qh, ());
    c.roundtrip();
    // the press lands 10 units into the window; the caret shows 120 units lower (another control)
    click_newest(&srv, 10);
    ti.enable();
    ti.commit();
    c.roundtrip();
    ti.set_cursor_rectangle(40, 130, 1, 18);
    ti.commit();
    c.roundtrip();
    assert_eq!(shows(&srv), vec![false], "a caret away from the press: {:?}", srv.ime_events());
    // an empty rectangle is no caret either
    ti.set_cursor_rectangle(0, 0, 0, 0);
    ti.commit();
    c.roundtrip();
    assert_eq!(shows(&srv), vec![false], "an empty rectangle: {:?}", srv.ime_events());
    // a tap on the text: the caret moves to the tap's line, the keyboard comes
    click_newest(&srv, 100);
    ti.set_cursor_rectangle(40, 4, 1, 18);
    ti.commit();
    c.roundtrip();
    assert_eq!(shows(&srv), vec![false, true], "a caret at the press: {:?}", srv.ime_events());
}

/// A bare field with no press before it stays recorded even when it shows a caret (a program
/// putting its caret in a field by itself), and a field enabled with its cursor in the same
/// commit after a press is shown once, tapped, before its cursor.
#[test]
fn a_caret_without_a_press_brings_no_keyboard() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    c.touch.release();
    let _t = c.map_toplevel(300, 200, 0x00ff0000);
    let m: ZwpTextInputManagerV3 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let ti = m.get_text_input(&c.seat, &c.qh, ());
    c.roundtrip();
    ti.enable();
    ti.commit();
    c.roundtrip();
    ti.set_cursor_rectangle(40, 30, 1, 18);
    ti.commit();
    c.roundtrip();
    assert_eq!(shows(&srv), vec![false], "{:?}", srv.ime_events());
    ti.disable();
    ti.commit();
    c.roundtrip();
    click_newest(&srv, 30);
    ti.enable();
    ti.set_cursor_rectangle(40, 30, 1, 18);
    ti.commit();
    c.roundtrip();
    assert_eq!(shows(&srv), vec![false, true], "{:?}", srv.ime_events());
    let ev = srv.ime_events();
    let show = ev.iter().rposition(|e| matches!(e, ImeEvent::Show { .. })).unwrap();
    assert!(matches!(ev.last(), Some(ImeEvent::Cursor { .. })) && show + 1 == ev.len() - 1, "show, then cursor: {ev:?}");
}

/// An app that takes touch itself (SDL, a browser) may enable its field on a tap with neither
/// text nor cursor, ever: the press just before counts at once. Without a press the field is
/// shown untapped, and a caret after it changes nothing (that hold-back is for apps without touch).
#[test]
fn a_bare_field_of_an_app_with_touch_is_tapped_by_the_press_before_it() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = c.map_toplevel(300, 200, 0x00ff0000);
    let m: ZwpTextInputManagerV3 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let ti = m.get_text_input(&c.seat, &c.qh, ());
    c.roundtrip();
    // enabled at start, no press: keyboard down, and a caret later does not bring it up
    ti.enable();
    ti.commit();
    c.roundtrip();
    ti.set_cursor_rectangle(40, 30, 1, 18);
    ti.commit();
    c.roundtrip();
    assert_eq!(shows(&srv), vec![false], "{:?}", srv.ime_events());
    ti.disable();
    ti.commit();
    c.roundtrip();
    // a tap on a text field: the app enables it, bare
    click_newest(&srv, 10);
    ti.enable();
    ti.commit();
    c.roundtrip();
    assert_eq!(shows(&srv), vec![false, true], "{:?}", srv.ime_events());
}

/// A nested desktop (KDE Plasma, GNOME) takes touch and passes on the fields of its apps. When its
/// helper says the front app is a Windows program, a bare field after a tap (the next page of an
/// installer, its button focused) brings no keyboard; the program's real field, whose caret comes
/// after a press, still does. Another front app keeps the touch rule (the press counts at once).
#[test]
fn a_windows_program_inside_a_nested_desktop_holds_its_bare_field_back() {
    let file = std::env::temp_dir().join(format!("kestrel-nested-ime-{}", std::process::id()));
    let write = |app: &str| {
        let tmp = file.with_extension("tmp");
        std::fs::write(&tmp, format!("v1 1\npid {}\nw 0 0 400 300 wayland {app}\npopup 0\n", std::process::id())).unwrap();
        std::fs::rename(&tmp, &file).unwrap();
    };
    for (app, want_bare) in [("npp.8.9.9.1.installer.x64.exe", vec![false, true]), ("firefox", vec![true])] {
        write(app);
        let srv = TestServer::start();
        let mut c = srv.connect();
        let _t = c.map_toplevel(300, 200, 0x00ff0000);
        let path = Some(file.clone());
        srv.run(move |k| {
            k.set_nested(true);
            k.set_nested_name("plasma");
            k.set_nested_path(path);
        });
        let m: ZwpTextInputManagerV3 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
        let ti = m.get_text_input(&c.seat, &c.qh, ());
        c.roundtrip();
        // a tap on the installer's Next: the new page's button takes the focus, the field comes bare
        click_newest(&srv, 10);
        ti.enable();
        ti.commit();
        c.roundtrip();
        if app.ends_with(".exe") {
            assert_eq!(shows(&srv), vec![false], "{app}: held back: {:?}", srv.ime_events());
            // a tap into the program's text field: its caret follows the press
            click_newest(&srv, 100);
            ti.set_cursor_rectangle(40, 30, 1, 18);
            ti.commit();
            c.roundtrip();
        }
        assert_eq!(shows(&srv), want_bare, "{app}: {:?}", srv.ime_events());
    }
    let _ = std::fs::remove_file(&file);
}

/// Chromium's address bar has the focus when its window opens (a field without a press) and says nothing when it is tapped
/// then: a tap on the caret's line brings the keyboard; one elsewhere, one on the buttons left of the text, a drag and a
/// field that never told its text (a game's) do not, and neither does a tap the app answers by closing the field.
#[test]
fn a_tap_on_a_field_focused_from_the_start_brings_the_keyboard() {
    use kestrel_compositor::input::{InputEvent, TouchKind};
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = c.map_toplevel(600, 300, 0x00ff0000);
    let m: ZwpTextInputManagerV3 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let ti = m.get_text_input(&c.seat, &c.qh, ());
    c.roundtrip();
    let now = std::cell::Cell::new(0u32);
    let drag = |from: (f64, f64), to: (f64, f64)| {
        now.set(now.get() + 2000);
        let t = now.get();
        srv.run(move |k| {
            let (o, s) = (k.windows[0].loc, k.scale());
            let at = |p: (f64, f64)| ((o.x as f64 + p.0) * s, (o.y as f64 + p.1) * s);
            let ((x, y), (x2, y2)) = (at(from), at(to));
            k.handle_input(InputEvent::Touch { id: 0, kind: TouchKind::Down, x, y, time: t });
            if from != to {
                k.handle_input(InputEvent::Touch { id: 0, kind: TouchKind::Motion, x: x2, y: y2, time: t + 10 });
            }
            k.handle_input(InputEvent::Touch { id: 0, kind: TouchKind::Up, x: x2, y: y2, time: t + 50 });
        });
    };
    let wait = || std::thread::sleep(std::time::Duration::from_millis(260));
    let field = |text: bool| {
        ti.enable();
        if text {
            ti.set_surrounding_text("about:blank".into(), 0, 11);
        }
        ti.set_cursor_rectangle(180, 72, 1, 20);
        ti.commit();
    };
    // a game's field: no text
    field(false);
    c.roundtrip();
    drag((300.0, 80.0), (300.0, 80.0));
    wait();
    assert_eq!(shows(&srv), vec![false], "{:?}", srv.ime_events());
    ti.disable();
    ti.commit();
    c.roundtrip();
    wait();
    std::thread::sleep(std::time::Duration::from_millis(1400)); // the press before it is no longer this field's
    field(true);
    c.roundtrip();
    for (a, b) in [((300.0, 250.0), (300.0, 250.0)), ((40.0, 80.0), (40.0, 80.0)), ((300.0, 80.0), (400.0, 80.0))] {
        drag(a, b);
        wait();
        assert_eq!(shows(&srv), vec![false, false], "{a:?} {:?}", srv.ime_events());
    }
    drag((300.0, 80.0), (300.0, 80.0));
    wait();
    assert_eq!(shows(&srv), vec![false, false, true], "{:?}", srv.ime_events());
    // only once: the keyboard closed by hand stays the app's and Android's matter
    drag((300.0, 80.0), (300.0, 80.0));
    wait();
    assert_eq!(shows(&srv).len(), 3);
}
