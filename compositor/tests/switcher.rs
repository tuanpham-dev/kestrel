//! The window switcher (Alt+Tab): order, keys, focus, the picture, pointer and touch.
mod common;

use std::sync::{Arc, Mutex};

use common::{Client, TestServer, Toplevel};
use kestrel_compositor::{
    input::{InputEvent, TouchKind, BTN_LEFT, BTN_MIDDLE},
    switcher::{Options, FRAME_KEYS, FRAME_LINE_KEYS, SELECTION_KEY, SWITCHER_KEY},
    Kestrel,
};
use wayland_client::Proxy;

const ALT: u32 = 56;
const TAB: u32 = 15;
const SHIFT: u32 = 42;
const ESC: u32 = 1;
const Q: u32 = 16;
const LEFT: u32 = 105;
const RIGHT: u32 = 106;
const KEY_F4: u32 = 62;
/// xkb's Mod1 (Alt) in wl_keyboard.modifiers.
const MOD_ALT: u32 = 8;

fn send(srv: &TestServer, ev: InputEvent) {
    srv.run(move |k| k.handle_input(ev));
}
fn key(srv: &TestServer, code: u32, pressed: bool, time: u32) {
    send(srv, InputEvent::Key { code, pressed, time });
}
fn tap(srv: &TestServer, code: u32, time: u32) {
    key(srv, code, true, time);
    key(srv, code, false, time);
}
fn query<T: Send + 'static>(srv: &TestServer, f: impl FnOnce(&mut Kestrel) -> T + Send + 'static) -> T {
    let out = Arc::new(Mutex::new(None));
    let o = out.clone();
    srv.run(move |k| *o.lock().unwrap() = Some(f(k)));
    let v = out.lock().unwrap().take().unwrap();
    v
}
fn state(srv: &TestServer) -> Option<(Vec<u32>, usize, bool)> {
    query(srv, |k| k.switcher_state())
}
fn tick(srv: &TestServer, ms: u32) {
    srv.run(move |k| {
        k.switcher_tick(ms);
        k.render_if_dirty();
    });
    frames_until_shown(srv);
}
fn render(srv: &TestServer) {
    srv.run(|k| {
        k.mark_dirty();
        k.render_if_dirty();
    });
    frames_until_shown(srv);
}
/// The frames that follow while a picture due waits for its window pictures (a few at most).
fn frames_until_shown(srv: &TestServer) {
    for _ in 0..20 {
        let waiting = state(srv).is_some_and(|s| s.2) && !srv.last_scene().decos.iter().any(|d| d.key == SWITCHER_KEY);
        if !waiting {
            return;
        }
        srv.run(|k| {
            k.mark_dirty();
            k.render_if_dirty();
        });
    }
}
/// Window ids, bottom of the stack first.
fn stack(srv: &TestServer) -> Vec<u32> {
    query(srv, |k| k.windows.iter().map(|w| w.id).collect())
}
/// (id, minimised, workspace) of every window, and the shown workspace.
fn snapshot(srv: &TestServer) -> (Vec<(u32, bool, usize)>, usize) {
    query(srv, |k| (k.windows.iter().map(|w| (w.id, w.minimized, w.workspace)).collect(), k.workspaces.active))
}
fn sid(t: &Toplevel) -> u32 {
    t.surface.id().protocol_id()
}
fn has_panel(srv: &TestServer) -> bool {
    srv.last_scene().decos.iter().any(|d| d.key == SWITCHER_KEY)
}
/// Maps `n` windows one after the other (each takes the focus): ids in the order mapped.
fn windows(srv: &TestServer, c: &mut Client, n: usize) -> (Vec<Toplevel>, Vec<u32>) {
    let mut ts = Vec::new();
    let mut ids = Vec::new();
    for i in 0..n {
        ts.push(c.map_toplevel(200, 200, 0x00102030 * (i as u32 + 1)));
        ids.push(*stack(srv).last().unwrap());
    }
    c.roundtrip();
    (ts, ids)
}
/// The focused client's last enter: its keys, and the modifiers it was given after it.
fn last_enter(c: &Client) -> (Vec<u32>, u32) {
    (c.app.enter_keys.last().cloned().unwrap_or_default(), c.app.modifiers.last().map(|m| m.0).unwrap_or(0))
}
fn no_switch_keys(c: &Client) {
    for code in [TAB, ESC, Q] {
        assert!(!c.app.keys.iter().any(|(k, _)| *k == code), "the client got key {code}: {:?}", c.app.keys);
    }
}

#[test]
fn quick_switch_goes_back_and_forth_and_further_with_two_tabs() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 3);
    let (a, b, cc) = (&t[0], &t[1], &t[2]);
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(cc)));
    // C in use: Alt+Tab goes to B
    key(&srv, ALT, true, 10);
    tap(&srv, TAB, 11);
    key(&srv, ALT, false, 12);
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(b)));
    assert_eq!(last_enter(&c), (vec![], 0), "nothing held at the end");
    // again: back to C
    key(&srv, ALT, true, 20);
    tap(&srv, TAB, 21);
    key(&srv, ALT, false, 22);
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(cc)));
    // two Tabs from C: A
    key(&srv, ALT, true, 30);
    tap(&srv, TAB, 31);
    tap(&srv, TAB, 32);
    key(&srv, ALT, false, 33);
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(a)));
    assert_eq!(last_enter(&c), (vec![], 0));
    no_switch_keys(&c);
    // the Alt press went to the window that had the keyboard; its release (it had left) to no one
    assert!(c.app.keys.contains(&(ALT, true)) && !c.app.keys.contains(&(ALT, false)));
}

#[test]
fn shift_tab_and_arrows_move_and_wrap() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (_, ids) = windows(&srv, &mut c, 3);
    // order: C, B, A
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 2);
    assert_eq!(state(&srv).map(|s| (s.0, s.1)), Some((vec![ids[2], ids[1], ids[0]], 1)));
    tap(&srv, TAB, 3);
    assert_eq!(state(&srv).unwrap().1, 2);
    tap(&srv, TAB, 4);
    assert_eq!(state(&srv).unwrap().1, 0, "Tab wraps");
    key(&srv, SHIFT, true, 5);
    tap(&srv, TAB, 6);
    assert_eq!(state(&srv).unwrap().1, 2, "Shift+Tab goes back, wrapping");
    key(&srv, SHIFT, false, 7);
    tap(&srv, LEFT, 8);
    assert_eq!(state(&srv).unwrap().1, 1);
    tap(&srv, RIGHT, 9);
    tap(&srv, RIGHT, 10);
    assert_eq!(state(&srv).unwrap().1, 0, "Right wraps");
    key(&srv, ESC, true, 11);
    assert!(state(&srv).is_none());
    key(&srv, ESC, false, 12);
    key(&srv, ALT, false, 13);
    c.roundtrip();
    no_switch_keys(&c);
    assert!(!c.app.keys.iter().any(|(k, _)| [LEFT, RIGHT].contains(k)), "arrows stayed with the switcher");
    assert_eq!(c.app.keys.iter().filter(|k| **k == (SHIFT, true)).count(), 0, "keys pressed during a switch are the switcher's");
}

#[test]
fn a_modifier_pressed_during_a_switch_and_held_after_it_is_told_and_released() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 2);
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 2);
    key(&srv, SHIFT, true, 3);
    key(&srv, ALT, false, 4);
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[0])));
    assert_eq!(last_enter(&c), (vec![SHIFT], 1), "Shift is held, and said to be");
    key(&srv, SHIFT, false, 5);
    c.roundtrip();
    assert_eq!(c.app.keys.last(), Some(&(SHIFT, false)));
    assert_eq!(c.app.modifiers.last().map(|m| m.0), Some(0));
}

#[test]
fn shift_alt_tab_starts_backwards() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 3);
    key(&srv, ALT, true, 1);
    key(&srv, SHIFT, true, 2);
    tap(&srv, TAB, 3);
    assert_eq!(state(&srv).unwrap().1, 2);
    key(&srv, SHIFT, false, 4);
    key(&srv, ALT, false, 5);
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[0])));
}

#[test]
fn with_no_window_focused_the_most_recent_one_is_picked() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 3);
    srv.run(|k| k.focus(None));
    c.roundtrip();
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 2);
    assert_eq!(state(&srv).unwrap().1, 0);
    key(&srv, ALT, false, 3);
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[2])));
}

#[test]
fn a_held_tab_repeats_after_500_ms_then_every_100() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (_, _) = windows(&srv, &mut c, 6);
    key(&srv, ALT, true, 1000);
    key(&srv, TAB, true, 1000);
    assert_eq!(state(&srv).unwrap().1, 1);
    tick(&srv, 1499);
    assert_eq!(state(&srv).unwrap().1, 1);
    tick(&srv, 1500);
    assert_eq!(state(&srv).unwrap().1, 2);
    tick(&srv, 1599);
    assert_eq!(state(&srv).unwrap().1, 2);
    tick(&srv, 1600);
    assert_eq!(state(&srv).unwrap().1, 3);
    tick(&srv, 1700);
    assert_eq!(state(&srv).unwrap().1, 4);
    key(&srv, TAB, false, 1750);
    tick(&srv, 2500);
    assert_eq!(state(&srv).unwrap().1, 4, "released: no more moves");
    key(&srv, ALT, false, 2600);
}

#[test]
fn a_held_tab_repeats_the_way_it_was_pressed_whatever_shift_does_later() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _ = windows(&srv, &mut c, 6);
    key(&srv, ALT, true, 0);
    key(&srv, TAB, true, 0);
    key(&srv, SHIFT, true, 100);
    tick(&srv, 500);
    assert_eq!(state(&srv).unwrap().1, 2, "forward, as the Tab press went");
    key(&srv, TAB, false, 550);
    // Shift+Tab pressed and held: back, and the repeat goes back too
    key(&srv, TAB, true, 600);
    assert_eq!(state(&srv).unwrap().1, 1);
    tick(&srv, 1100);
    assert_eq!(state(&srv).unwrap().1, 0);
    key(&srv, TAB, false, 1150);
    key(&srv, SHIFT, false, 1160);
    key(&srv, ALT, false, 1170);
}

#[test]
fn a_quick_switch_draws_nothing_a_held_one_after_150_ms() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _ = windows(&srv, &mut c, 3);
    let before = srv.record.lock().unwrap().scenes.len();
    key(&srv, ALT, true, 1000);
    tap(&srv, TAB, 1000);
    tick(&srv, 1100);
    render(&srv);
    key(&srv, ALT, false, 1120);
    render(&srv);
    {
        let rec = srv.record.lock().unwrap();
        assert!(rec.scenes.len() > before);
        assert!(rec.scenes[before..].iter().all(|s| !s.decos.iter().any(|d| d.key == SWITCHER_KEY)), "nothing drawn for a quick switch");
    }
    // held past 150 ms
    key(&srv, ALT, true, 2000);
    tap(&srv, TAB, 2000);
    tick(&srv, 2149);
    assert!(!has_panel(&srv));
    tick(&srv, 2150);
    assert!(has_panel(&srv));
    let d = srv.last_scene().decos.into_iter().find(|d| d.key == SWITCHER_KEY).unwrap();
    assert_eq!(d.order, 1);
    assert_eq!(d.before, srv.last_scene().layers.len(), "above every surface");
    let sel = srv.last_scene().decos.into_iter().find(|d| d.key == SELECTION_KEY).unwrap();
    assert_eq!((sel.order, sel.before), (2, d.before), "the selected tile over the panel");
    key(&srv, ALT, false, 2200);
    render(&srv);
    assert!(!has_panel(&srv), "gone when the switch ends");
    // a second Tab shows it at once
    key(&srv, ALT, true, 3000);
    tap(&srv, TAB, 3000);
    tap(&srv, TAB, 3010);
    render(&srv);
    assert!(has_panel(&srv));
    key(&srv, ALT, false, 3020);
}

#[test]
fn esc_leaves_everything_as_it_was_and_alt_is_still_held() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 3);
    t[0].toplevel.set_minimized();
    c.roundtrip();
    // C has the keyboard; A is minimised
    let snap = snapshot(&srv);
    let pointer = (610.0, 370.0);
    send(&srv, InputEvent::PointerMotion { x: pointer.0, y: pointer.1, time: 1 });
    key(&srv, ALT, true, 2);
    tap(&srv, TAB, 3);
    tap(&srv, TAB, 4);
    let leaves = c.app.keyboard_leaves;
    c.roundtrip();
    assert_eq!(c.app.keyboard_leaves, leaves + 1, "the window lost the keyboard during the switch");
    tap(&srv, ESC, 5);
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[2])));
    assert_eq!(last_enter(&c), (vec![ALT], MOD_ALT), "told Alt is still held");
    assert_eq!(snapshot(&srv), snap, "stack, minimised states and workspace unchanged");
    key(&srv, ALT, false, 6);
    c.roundtrip();
    assert_eq!(c.app.keys.last(), Some(&(ALT, false)), "the Alt release arrives");
    no_switch_keys(&c);
    // a click at rest reaches the window under the pointer
    render(&srv);
    let n = c.app.buttons.len();
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 7 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 8 });
    c.roundtrip();
    assert_eq!(c.app.buttons[n..], [(BTN_LEFT, true), (BTN_LEFT, false)]);
    assert_eq!(c.app.pointer_enter.last().map(|e| e.0), Some(sid(&t[2])));
}

#[test]
fn a_click_after_a_switch_reaches_the_window_now_on_top() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 3);
    // inside all three windows
    send(&srv, InputEvent::PointerMotion { x: 610.0, y: 370.0, time: 1 });
    c.roundtrip();
    assert_eq!(c.app.pointer_enter.last().map(|e| e.0), Some(sid(&t[2])));
    key(&srv, ALT, true, 2);
    tap(&srv, TAB, 3);
    key(&srv, ALT, false, 4);
    // B is raised; the pointer enters it once the new stack is shown
    render(&srv);
    c.roundtrip();
    assert_eq!(c.app.pointer_enter.last().map(|e| e.0), Some(sid(&t[1])));
    let n = c.app.buttons.len();
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 5 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 6 });
    c.roundtrip();
    assert_eq!(c.app.buttons[n..], [(BTN_LEFT, true), (BTN_LEFT, false)]);
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[1])));
}

#[test]
fn a_single_window_comes_back_with_no_key_held_twice_in_a_row() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 1);
    for base in [10, 20] {
        key(&srv, ALT, true, base);
        tap(&srv, TAB, base + 1);
        assert_eq!(state(&srv).map(|s| s.1), Some(0));
        key(&srv, ALT, false, base + 2);
        c.roundtrip();
        assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[0])));
        assert_eq!(last_enter(&c), (vec![], 0));
    }
    // the next letter is typed
    tap(&srv, 30, 40);
    c.roundtrip();
    assert_eq!(c.app.keys[c.app.keys.len() - 2..], [(30, true), (30, false)]);
    no_switch_keys(&c);
}

#[test]
fn losing_android_focus_cancels_and_a_held_tab_is_not_released_to_the_window() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 3);
    let snap = snapshot(&srv);
    key(&srv, ALT, true, 1);
    key(&srv, TAB, true, 2);
    send(&srv, InputEvent::FocusLost { time: 3 });
    c.roundtrip();
    assert!(state(&srv).is_none());
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[2])));
    assert_eq!(last_enter(&c), (vec![], 0), "everything was let go");
    assert_eq!(snapshot(&srv), snap);
    no_switch_keys(&c);
    // focus back: Tab reaches the window, press and release
    tap(&srv, TAB, 10);
    c.roundtrip();
    assert_eq!(c.app.keys[c.app.keys.len() - 2..], [(TAB, true), (TAB, false)]);
}

#[test]
fn app_window_mode_cancels_a_switch() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 3);
    let order = stack(&srv);
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 2);
    srv.run(|k| k.set_per_app(true));
    c.roundtrip();
    assert!(state(&srv).is_none());
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[2])));
    assert_eq!(last_enter(&c), (vec![ALT], MOD_ALT));
    assert_eq!(stack(&srv), order);
    key(&srv, ALT, false, 3);
    c.roundtrip();
    assert_eq!(c.app.keys.last(), Some(&(ALT, false)));
    no_switch_keys(&c);
}

#[test]
fn a_press_outside_the_panel_cancels_and_reaches_no_window() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 3);
    // A is at (540, 300): this corner is inside it and outside the panel
    send(&srv, InputEvent::PointerMotion { x: 545.0, y: 305.0, time: 1 });
    key(&srv, ALT, true, 2);
    tap(&srv, TAB, 2);
    tick(&srv, 200);
    assert!(has_panel(&srv));
    let n = c.app.buttons.len();
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 300 });
    assert!(state(&srv).is_none(), "cancelled");
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 301 });
    c.roundtrip();
    assert_eq!(c.app.buttons.len(), n, "no button for any window");
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[2])), "focus as before");
    // touch: down outside the panel cancels; nothing reaches the window
    tap(&srv, TAB, 400);
    tick(&srv, 600);
    let touches = c.app.touch.len();
    send(&srv, InputEvent::Touch { kind: TouchKind::Down, id: 4, x: 545.0, y: 305.0, time: 700 });
    send(&srv, InputEvent::TouchFrame);
    assert!(state(&srv).is_none());
    send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 4, x: 545.0, y: 305.0, time: 710 });
    send(&srv, InputEvent::TouchFrame);
    c.roundtrip();
    assert_eq!(c.app.touch.len(), touches, "no touch for any window");
    key(&srv, ALT, false, 800);
    // the next click is a plain click again
    let n = c.app.buttons.len();
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 900 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 901 });
    c.roundtrip();
    assert_eq!(c.app.buttons[n..], [(BTN_LEFT, true), (BTN_LEFT, false)]);
}

/// The centre of entry `i`'s tile.
fn tile_centre(srv: &TestServer, i: usize) -> (f64, f64) {
    let tiles = query(srv, |k| k.switcher_tiles());
    let t = tiles[i];
    (t.loc.x as f64 + t.size.w as f64 / 2.0, t.loc.y as f64 + t.size.h as f64 / 2.0)
}

#[test]
fn a_click_or_a_tap_on_a_tile_picks_it() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 3);
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 1);
    tick(&srv, 200);
    // entries C, B, A: click A's tile
    let (x, y) = tile_centre(&srv, 2);
    send(&srv, InputEvent::PointerMotion { x, y, time: 300 });
    assert_eq!(state(&srv).unwrap().1, 1, "hovering selects nothing");
    let n = c.app.buttons.len();
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 301 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 302 });
    c.roundtrip();
    assert!(state(&srv).is_none());
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[0])));
    assert_eq!(c.app.buttons.len(), n, "the click was the switcher's");
    // Alt still held: the window is told so
    assert_eq!(last_enter(&c), (vec![ALT], MOD_ALT));
    key(&srv, ALT, false, 303);
    // a tap: A, C, B now; tap B's tile
    key(&srv, ALT, true, 400);
    tap(&srv, TAB, 400);
    tick(&srv, 600);
    let (x, y) = tile_centre(&srv, 2);
    let touches = c.app.touch.len();
    send(&srv, InputEvent::Touch { kind: TouchKind::Down, id: 1, x, y, time: 700 });
    send(&srv, InputEvent::TouchFrame);
    assert!(state(&srv).is_some(), "picked when the finger lifts");
    send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 1, x: 0.0, y: 0.0, time: 710 });
    send(&srv, InputEvent::TouchFrame);
    c.roundtrip();
    assert!(state(&srv).is_none());
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[1])));
    assert_eq!(c.app.touch.len(), touches);
    key(&srv, ALT, false, 800);
}

#[test]
fn middle_click_and_alt_q_close_and_the_switch_ends_with_the_last_entry() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, ids) = windows(&srv, &mut c, 3);
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 1);
    tick(&srv, 200);
    // middle click on A's tile (entry 2): A is asked to close, the switch stays
    let (x, y) = tile_centre(&srv, 2);
    send(&srv, InputEvent::PointerMotion { x, y, time: 300 });
    send(&srv, InputEvent::PointerButton { button: BTN_MIDDLE, pressed: true, time: 301 });
    send(&srv, InputEvent::PointerButton { button: BTN_MIDDLE, pressed: false, time: 302 });
    c.roundtrip();
    assert_eq!(c.app.closes, vec![t[0].toplevel.id().protocol_id()]);
    assert!(state(&srv).is_some());
    // Alt+Q: the selected one, B
    tap(&srv, Q, 400);
    c.roundtrip();
    assert_eq!(c.app.closes[1..], [t[1].toplevel.id().protocol_id()]);
    assert!(state(&srv).is_some(), "the switcher stays open");
    // B goes: the selection moves to the next entry, A
    t[1].toplevel.destroy();
    t[1].xdg.destroy();
    t[1].surface.destroy();
    c.roundtrip();
    srv.run(|_| {});
    assert_eq!(state(&srv).map(|s| (s.0, s.1)), Some((vec![ids[2], ids[0]], 1)));
    for w in [&t[0], &t[2]] {
        w.toplevel.destroy();
        w.xdg.destroy();
        w.surface.destroy();
    }
    c.roundtrip();
    srv.run(|_| {});
    assert!(state(&srv).is_none(), "no entry left: closed");
    key(&srv, ALT, false, 500);
    c.roundtrip();
    no_switch_keys(&c);
}

#[test]
fn retitling_or_closing_another_window_keeps_the_selection() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, ids) = windows(&srv, &mut c, 3);
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 1);
    tick(&srv, 200);
    let img = srv.last_scene().decos.into_iter().find(|d| d.key == SWITCHER_KEY).unwrap().img.id;
    t[0].toplevel.set_title("Renamed".into());
    t[0].surface.commit();
    c.roundtrip();
    srv.run(|_| {});
    render(&srv);
    assert_eq!(state(&srv).map(|s| s.0[s.1]), Some(ids[1]));
    let img2 = srv.last_scene().decos.into_iter().find(|d| d.key == SWITCHER_KEY).unwrap().img.id;
    assert_ne!(img, img2, "drawn again with the new title");
    t[2].toplevel.destroy();
    t[2].xdg.destroy();
    t[2].surface.destroy();
    c.roundtrip();
    srv.run(|_| {});
    assert_eq!(state(&srv).map(|s| (s.0.clone(), s.0[s.1])), Some((vec![ids[1], ids[0]], ids[1])));
    key(&srv, ALT, false, 300);
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[1])));
}

#[test]
fn a_window_that_opens_during_a_switch_is_the_first_entry_and_gets_the_focus_after_esc() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, ids) = windows(&srv, &mut c, 2);
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 1);
    // B, A: A selected
    assert_eq!(state(&srv).map(|s| s.0[s.1]), Some(ids[0]));
    let enters = c.app.keyboard_enter.len();
    let n = c.map_toplevel(200, 200, 0x00ffffff);
    c.roundtrip();
    srv.run(|_| {});
    let new_id = *stack(&srv).last().unwrap();
    let (entries, sel, _) = state(&srv).unwrap();
    assert_eq!(entries[0], new_id, "the new window is the first entry");
    assert_eq!(entries[sel], ids[0], "the selection stays on A");
    assert_eq!(c.app.keyboard_enter.len(), enters, "no keyboard for it until the end");
    tap(&srv, ESC, 2);
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&n)));
    key(&srv, ALT, false, 3);
    let _ = t;
}

#[test]
fn a_window_on_another_workspace_or_minimised_with_hidden_off_is_not_listed() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (_, ids) = windows(&srv, &mut c, 3);
    let (a, b) = (ids[0], ids[1]);
    srv.run(move |k| {
        for w in &mut k.windows {
            if w.id == a {
                w.workspace = 1;
            }
            if w.id == b {
                w.minimized = true;
            }
        }
        k.set_switcher_options(Options { hidden: false, ..Default::default() });
    });
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 1);
    assert_eq!(state(&srv).map(|s| s.0), Some(vec![ids[2]]));
    tap(&srv, ESC, 2);
    key(&srv, ALT, false, 3);
    // the Touch shell lists minimised windows whatever the option says
    srv.run(|k| k.set_touch(true));
    key(&srv, ALT, true, 4);
    tap(&srv, TAB, 4);
    assert_eq!(state(&srv).map(|s| s.0), Some(vec![ids[2], b]));
    tap(&srv, ESC, 5);
    key(&srv, ALT, false, 6);
}

#[test]
fn starting_a_switch_closes_a_menu_and_ends_a_move() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, ids) = windows(&srv, &mut c, 2);
    // a move of B by the mouse
    send(&srv, InputEvent::PointerMotion { x: 590.0, y: 340.0, time: 1 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 2 });
    c.roundtrip();
    t[1].toplevel._move(&c.seat, c.app.pointer_enter_serial);
    c.roundtrip();
    // and a menu on B
    let pos = c.wm.create_positioner(&c.qh, ());
    pos.set_size(50, 50);
    pos.set_anchor_rect(0, 0, 10, 10);
    let px = c.compositor.create_surface(&c.qh, ());
    let pxdg = c.wm.get_xdg_surface(&px, &c.qh, ());
    let _popup = pxdg.get_popup(Some(&t[1].xdg), &pos, &c.qh, ());
    px.commit();
    c.roundtrip();
    let menus = c.app.popup_done;
    let b = ids[1];
    let loc = query(&srv, move |k| k.windows.iter().find(|w| w.id == b).unwrap().loc);
    key(&srv, ALT, true, 3);
    tap(&srv, TAB, 3);
    c.roundtrip();
    assert!(c.app.popup_done > menus, "the menu was dismissed");
    send(&srv, InputEvent::PointerMotion { x: 690.0, y: 440.0, time: 4 });
    assert_eq!(query(&srv, move |k| k.windows.iter().find(|w| w.id == b).unwrap().loc), loc, "the move ended");
    tap(&srv, ESC, 5);
    key(&srv, ALT, false, 6);
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 7 });
    send(&srv, InputEvent::PointerMotion { x: 700.0, y: 450.0, time: 8 });
    assert_eq!(query(&srv, move |k| k.windows.iter().find(|w| w.id == b).unwrap().loc), loc);
}

#[test]
fn starting_a_switch_releases_a_pointer_lock() {
    use wayland_protocols::wp::pointer_constraints::zv1::client::zwp_pointer_constraints_v1;
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 2);
    send(&srv, InputEvent::PointerMotion { x: 600.0, y: 370.0, time: 1 });
    c.roundtrip();
    let pc: zwp_pointer_constraints_v1::ZwpPointerConstraintsV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let _lock: wayland_protocols::wp::pointer_constraints::zv1::client::zwp_locked_pointer_v1::ZwpLockedPointerV1 =
        pc.lock_pointer(&t[1].surface, &c.pointer, None, zwp_pointer_constraints_v1::Lifetime::Persistent, &c.qh, ());
    t[1].surface.commit();
    c.roundtrip();
    assert_eq!(c.app.constraint_events, vec!["locked"]);
    key(&srv, ALT, true, 2);
    tap(&srv, TAB, 2);
    c.roundtrip();
    assert_eq!(c.app.constraint_events, vec!["locked", "unlocked"]);
    tap(&srv, ESC, 3);
    key(&srv, ALT, false, 4);
}

#[test]
fn starting_a_switch_cancels_a_drag_and_drop() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 2);
    let dd = c.ddm.get_data_device(&c.seat, &c.qh, ());
    c.roundtrip();
    send(&srv, InputEvent::PointerMotion { x: 600.0, y: 370.0, time: 1 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 2 });
    c.roundtrip();
    let src = c.ddm.create_data_source(&c.qh, ());
    src.offer("text/plain".into());
    src.set_actions(wayland_client::protocol::wl_data_device_manager::DndAction::Copy);
    dd.start_drag(Some(&src), &t[1].surface, None, c.app.button_serial);
    c.roundtrip();
    assert!(query(&srv, |k| k.seat.get_pointer().unwrap().is_grabbed()));
    key(&srv, ALT, true, 3);
    tap(&srv, TAB, 3);
    c.roundtrip();
    assert!(c.app.source_events.contains(&"cancelled"), "{:?}", c.app.source_events);
    assert!(!query(&srv, |k| k.seat.get_pointer().unwrap().is_grabbed()));
    tap(&srv, ESC, 4);
    key(&srv, ALT, false, 5);
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 6 });
}

#[test]
fn picking_a_minimised_window_restores_it() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, ids) = windows(&srv, &mut c, 3);
    t[1].toplevel.set_minimized();
    c.roundtrip();
    srv.run(|_| {});
    // C, A, then the minimised B
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 1);
    assert_eq!(state(&srv).map(|s| s.0), Some(vec![ids[2], ids[0], ids[1]]));
    tap(&srv, TAB, 2);
    key(&srv, ALT, false, 3);
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[1])));
    let b = ids[1];
    let (min, top) = query(&srv, move |k| (k.windows.iter().find(|w| w.id == b).unwrap().minimized, k.windows.last().unwrap().id));
    assert!(!min);
    assert_eq!(top, ids[1], "raised");
}

#[test]
fn picking_a_window_on_another_workspace_shows_it_with_no_third_window_focused() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, ids) = windows(&srv, &mut c, 2);
    srv.run(|k| {
        k.set_switcher_options(Options { workspaces: true, ..Default::default() });
        k.activate_workspace(1);
    });
    let other = c.map_toplevel(200, 200, 0x00abcdef);
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&other)));
    // workspace 2's window, then B and A on workspace 1: pick A
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 1);
    tap(&srv, TAB, 2);
    assert_eq!(state(&srv).map(|s| s.0[s.1]), Some(ids[0]));
    let enters = c.app.keyboard_enter.len();
    key(&srv, ALT, false, 3);
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.len(), enters + 1, "only A got the keyboard");
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[0])));
    assert_eq!(query(&srv, |k| k.workspaces.active), 0);
    // a quick Alt+Tab goes back to where it came from
    key(&srv, ALT, true, 4);
    tap(&srv, TAB, 4);
    key(&srv, ALT, false, 5);
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&other)));
    assert_eq!(query(&srv, |k| k.workspaces.active), 1);
}

/// A layer surface with exclusive keyboard interactivity, mapped.
fn exclusive_layer(c: &mut Client) -> wayland_client::protocol::wl_surface::WlSurface {
    use wayland_protocols_wlr::layer_shell::v1::client::{zwlr_layer_shell_v1, zwlr_layer_surface_v1};
    let shell: zwlr_layer_shell_v1::ZwlrLayerShellV1 = c.registry.bind(&c.qh, 1..=4, ()).unwrap();
    let ps = c.compositor.create_surface(&c.qh, ());
    let layer = shell.get_layer_surface(&ps, None, zwlr_layer_shell_v1::Layer::Overlay, "apps".into(), &c.qh, ());
    layer.set_size(300, 200);
    layer.set_keyboard_interactivity(zwlr_layer_surface_v1::KeyboardInteractivity::Exclusive);
    ps.commit();
    c.roundtrip();
    layer.ack_configure(c.app.layer_configures.last().unwrap().0);
    let b = c.buffer(300, 200, 0);
    ps.attach(Some(&b), 0, 0);
    ps.commit();
    c.roundtrip();
    ps
}

#[test]
fn an_exclusive_layer_with_the_keyboard_gets_alt_tab() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _ = windows(&srv, &mut c, 2);
    let ls = exclusive_layer(&mut c);
    assert_eq!(c.app.keyboard_enter.last(), Some(&ls.id().protocol_id()));
    let n = c.app.keys.len();
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 2);
    key(&srv, ALT, false, 3);
    c.roundtrip();
    assert!(state(&srv).is_none());
    assert_eq!(c.app.keys[n..], [(ALT, true), (TAB, true), (TAB, false), (ALT, false)]);
}

#[test]
fn an_exclusive_layer_mapping_during_a_switch_ends_it_and_takes_the_keyboard() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 2);
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 1);
    let ls = exclusive_layer(&mut c);
    srv.run(|_| {});
    assert!(state(&srv).is_none());
    assert_eq!(c.app.keyboard_enter.last(), Some(&ls.id().protocol_id()));
    key(&srv, ALT, false, 2);
    // the layer goes: the keyboard returns to the window that had it
    ls.attach(None, 0, 0);
    ls.commit();
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[1])));
    no_switch_keys(&c);
}

#[test]
fn a_switch_over_a_fullscreen_window_with_a_covered_exclusive_overlay_carries_on() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_switcher_options(Options { raise: true, ..Default::default() }));
    let (t, _) = windows(&srv, &mut c, 2);
    // the window on top goes fullscreen; an overlay surface asking for the keyboard maps under it
    t[1].toplevel.set_fullscreen(None);
    c.roundtrip();
    c.follow_configure(&t[1], (0, 0));
    let ls = exclusive_layer(&mut c);
    render(&srv);
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[1])));
    // a held switch shows the other (not fullscreen) window raised: the overlay is drawn again,
    // but the keyboard stays where it was and the switch goes on
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 1);
    tick(&srv, 200);
    render(&srv);
    assert!(query(&srv, |k| !k.overlay_under_fullscreen()), "the preview uncovers the overlay");
    assert!(state(&srv).is_some(), "the switch is still on");
    c.roundtrip();
    assert_ne!(c.app.keyboard_enter.last(), Some(&ls.id().protocol_id()));
    // let go: the picked window is on top and gets the keyboard; with no fullscreen window over
    // it the overlay surface then takes it, as it would without a switch
    key(&srv, ALT, false, 2);
    render(&srv);
    c.roundtrip();
    assert!(state(&srv).is_none());
    assert!(c.app.keyboard_enter.contains(&sid(&t[0])), "the picked window got the keyboard");
    assert_eq!(c.app.keyboard_enter.last(), Some(&ls.id().protocol_id()));
    no_switch_keys(&c);
}

#[test]
fn app_window_mode_keeps_alt_tab_as_it_was() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_per_app(true));
    let (t, _) = windows(&srv, &mut c, 2);
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[1])));
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 2);
    assert!(state(&srv).is_none(), "no switch");
    c.roundtrip();
    // the bottom-most window comes forward, at once
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[0])));
    key(&srv, ALT, false, 3);
    render(&srv);
    assert!(!has_panel(&srv));
    no_switch_keys(&c);
}

#[test]
fn a_nested_desktop_filling_the_screen_gets_the_keys() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_nested(true));
    let t = c.map_toplevel(1280, 800, 0);
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t)));
    let n = c.app.keys.len();
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 2);
    key(&srv, ALT, false, 3);
    c.roundtrip();
    assert!(state(&srv).is_none());
    assert_eq!(c.app.keys[n..], [(ALT, true), (TAB, true), (TAB, false), (ALT, false)]);
}

#[test]
fn alt_f4_still_closes_outside_a_switch() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 2);
    key(&srv, ALT, true, 1);
    tap(&srv, KEY_F4, 2);
    key(&srv, ALT, false, 3);
    c.roundtrip();
    assert_eq!(c.app.closes, vec![t[1].toplevel.id().protocol_id()]);
}

#[test]
fn the_recently_used_order_follows_every_focus() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (_, ids) = windows(&srv, &mut c, 3);
    assert_eq!(query(&srv, |k| k.switcher_mru()), vec![ids[2], ids[1], ids[0]]);
    // a click on A (bottom, at 540,300; the others start at 572,332)
    send(&srv, InputEvent::PointerMotion { x: 545.0, y: 305.0, time: 1 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 2 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 3 });
    assert_eq!(query(&srv, |k| k.switcher_mru()), vec![ids[0], ids[2], ids[1]]);
}

#[test]
fn a_window_created_before_the_switch_and_shown_during_it_is_listed() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (_, ids) = windows(&srv, &mut c, 2);
    // the toplevel exists (configured, no buffer yet) before Alt+Tab
    let surface = c.compositor.create_surface(&c.qh, ());
    let xdg = c.wm.get_xdg_surface(&surface, &c.qh, ());
    let toplevel = xdg.get_toplevel(&c.qh, ());
    surface.commit();
    c.roundtrip();
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 1);
    assert_eq!(state(&srv).map(|s| s.0), Some(vec![ids[1], ids[0]]));
    // its first buffer arrives during the switch
    xdg.ack_configure(c.last_configure(&xdg).unwrap());
    let b = c.buffer(200, 200, 0x00ffffff);
    surface.attach(Some(&b), 0, 0);
    surface.commit();
    c.roundtrip();
    srv.run(|_| {});
    let new_id = *stack(&srv).last().unwrap();
    let (entries, sel, _) = state(&srv).unwrap();
    assert_eq!(entries, vec![new_id, ids[1], ids[0]]);
    assert_eq!(entries[sel], ids[0], "the selection stays");
    tap(&srv, ESC, 2);
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&surface.id().protocol_id()), "Esc gives it the keyboard");
    key(&srv, ALT, false, 3);
    let _ = toplevel;
}

#[test]
fn a_button_held_when_the_switch_starts_is_not_released_to_any_window() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 2);
    send(&srv, InputEvent::PointerMotion { x: 610.0, y: 370.0, time: 1 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 2 });
    key(&srv, ALT, true, 3);
    tap(&srv, TAB, 3);
    key(&srv, ALT, false, 4);
    render(&srv);
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 5 });
    c.roundtrip();
    assert_eq!(c.app.buttons, vec![(BTN_LEFT, true)], "the release went to no window");
    assert_eq!(query(&srv, |k| k.buttons_down()), 0);
    // the next click is a plain click on the window now under the pointer
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 6 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 7 });
    c.roundtrip();
    assert_eq!(c.app.buttons[1..], [(BTN_LEFT, true), (BTN_LEFT, false)]);
    assert!(!query(&srv, |k| k.seat.get_pointer().unwrap().is_grabbed()), "no click grab left behind");
    let _ = t;
}

#[test]
fn each_button_taken_has_its_own_release_taken() {
    const BTN_RIGHT: u32 = 0x111;
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _ = windows(&srv, &mut c, 2);
    send(&srv, InputEvent::PointerMotion { x: 610.0, y: 370.0, time: 1 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 2 });
    key(&srv, ALT, true, 3);
    tap(&srv, TAB, 3);
    // the right press cancels; then the left and the right are let go, in that order
    send(&srv, InputEvent::PointerButton { button: BTN_RIGHT, pressed: true, time: 4 });
    assert!(state(&srv).is_none());
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 5 });
    send(&srv, InputEvent::PointerButton { button: BTN_RIGHT, pressed: false, time: 6 });
    key(&srv, ALT, false, 7);
    c.roundtrip();
    assert_eq!(c.app.buttons, vec![(BTN_LEFT, true)]);
    assert_eq!(query(&srv, |k| k.buttons_down()), 0);
}

#[test]
fn a_desktop_shortcut_key_let_go_during_a_switch_is_typed_normally_afterwards() {
    const KEY_E: u32 = 18;
    let dir = std::env::temp_dir().join(format!("kestrel-switcher-shortcuts-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(dir.join("shortcuts"), "v1\n<Alt>e\n").unwrap();
    let fifo = dir.join("shortcut-run");
    let c_fifo = std::ffi::CString::new(fifo.to_str().unwrap()).unwrap();
    assert_eq!(unsafe { libc::mkfifo(c_fifo.as_ptr(), 0o600) }, 0);
    let fd = unsafe { libc::open(c_fifo.as_ptr(), libc::O_RDONLY | libc::O_NONBLOCK) };
    assert!(fd >= 0);
    let srv = TestServer::start();
    let d = dir.clone();
    srv.run(move |k| k.set_user_shortcuts_dir(Some(&d)));
    let mut c = srv.connect();
    let _ = windows(&srv, &mut c, 2);
    // Alt+E (bound: the helper's), Tab while E is still held, E let go, Alt let go
    key(&srv, ALT, true, 1);
    key(&srv, KEY_E, true, 2);
    tap(&srv, TAB, 3);
    assert!(state(&srv).is_some());
    key(&srv, KEY_E, false, 4);
    key(&srv, ALT, false, 5);
    c.roundtrip();
    assert!(!c.app.keys.iter().any(|(k, _)| *k == KEY_E));
    // a plain E is the window's
    tap(&srv, KEY_E, 6);
    c.roundtrip();
    assert_eq!(c.app.keys[c.app.keys.len() - 2..], [(KEY_E, true), (KEY_E, false)]);
    unsafe { libc::close(fd) };
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn a_finger_down_when_the_switch_starts_is_ended_for_its_window_and_taken_until_it_lifts() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _ = windows(&srv, &mut c, 2);
    // a finger that moved on the window (the window has its touch)
    send(&srv, InputEvent::Touch { kind: TouchKind::Down, id: 3, x: 610.0, y: 370.0, time: 1 });
    send(&srv, InputEvent::TouchFrame);
    send(&srv, InputEvent::Touch { kind: TouchKind::Motion, id: 3, x: 610.0, y: 420.0, time: 1 });
    send(&srv, InputEvent::TouchFrame);
    c.roundtrip();
    assert!(c.app.touch.iter().any(|t| t.0 == "down" && t.1 == 3), "{:?}", c.app.touch);
    key(&srv, ALT, true, 2);
    tap(&srv, TAB, 2);
    c.roundtrip();
    assert_eq!(c.app.touch.last().map(|t| (t.0.as_str(), t.1)), Some(("up", 3)), "the window's touch ended: {:?}", c.app.touch);
    let n = c.app.touch.len();
    // it moves during the switch, the switch ends, then it lifts: nothing for any window
    send(&srv, InputEvent::Touch { kind: TouchKind::Motion, id: 3, x: 640.0, y: 390.0, time: 3 });
    send(&srv, InputEvent::TouchFrame);
    key(&srv, ALT, false, 4);
    send(&srv, InputEvent::Touch { kind: TouchKind::Motion, id: 3, x: 650.0, y: 400.0, time: 5 });
    send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 3, x: 650.0, y: 400.0, time: 6 });
    send(&srv, InputEvent::TouchFrame);
    c.roundtrip();
    assert_eq!(c.app.touch.len(), n, "{:?}", &c.app.touch[n..]);
    assert_eq!(query(&srv, |k| k.buttons_down()), 0);
    // the next touch reaches the window as usual
    send(&srv, InputEvent::Touch { kind: TouchKind::Down, id: 4, x: 610.0, y: 370.0, time: 10 });
    send(&srv, InputEvent::TouchFrame);
    send(&srv, InputEvent::Touch { kind: TouchKind::Motion, id: 4, x: 610.0, y: 420.0, time: 15 });
    send(&srv, InputEvent::TouchFrame);
    send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 4, x: 610.0, y: 420.0, time: 20 });
    send(&srv, InputEvent::TouchFrame);
    c.roundtrip();
    assert!(c.app.touch[n..].iter().any(|t| t.0 == "down" && t.1 == 4), "{:?}", &c.app.touch[n..]);
}

#[test]
fn a_nested_desktop_starting_cancels_a_switch() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 2);
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 1);
    srv.run(|k| k.set_nested(true));
    c.roundtrip();
    assert!(state(&srv).is_none());
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[1])));
    assert_eq!(last_enter(&c), (vec![ALT], MOD_ALT));
}

#[test]
fn android_back_during_a_switch_cancels_it_as_esc_does() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 3);
    let order = stack(&srv);
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 1);
    send(&srv, InputEvent::Back { time: 2 });
    c.roundtrip();
    assert!(state(&srv).is_none());
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[2])));
    assert_eq!(stack(&srv), order);
    key(&srv, ALT, false, 3);
    c.roundtrip();
    assert!(!c.app.keys.iter().any(|(k, _)| *k == 158 || *k == ESC), "{:?}", c.app.keys);
}

#[test]
fn moving_the_selection_draws_only_the_selected_tile() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _ = windows(&srv, &mut c, 4);
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 1);
    tap(&srv, TAB, 2);
    // the window pictures are all made (they can take a few frames)
    settle(&srv);
    let find = |srv: &TestServer, key: u32| srv.last_scene().decos.into_iter().find(|d| d.key == key).unwrap();
    let (panel, sel) = (find(&srv, SWITCHER_KEY), find(&srv, SELECTION_KEY));
    let tiles = query(&srv, |k| k.switcher_tiles());
    assert_eq!(sel.dst, tiles[2], "the selected tile's picture sits on its tile");
    tap(&srv, TAB, 3);
    render(&srv);
    let (panel2, sel2) = (find(&srv, SWITCHER_KEY), find(&srv, SELECTION_KEY));
    assert_eq!(panel2.img.id, panel.img.id, "the panel is not drawn again");
    assert_eq!(sel2.dst, tiles[3], "it moved to the next tile");
    let _ = sel2.img.id;
    tap(&srv, ESC, 4);
    key(&srv, ALT, false, 5);
}

// ---- what the session's helper gives: options, colours, icons, titles ----

use kestrel_compositor::switcher_feed::{icon_tag, title_tag, Entry};

/// A switcher directory with a helper's FIFO, held open for reading while the "helper" runs.
struct Helper {
    dir: std::path::PathBuf,
    fd: i32,
}

impl Helper {
    fn start(srv: &TestServer, name: &str) -> Helper {
        let dir = std::env::temp_dir().join(format!("kestrel-switcher-test-{}-{name}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let d = dir.clone();
        srv.run(move |k| k.set_switcher_dir(Some(&d)));
        let wake = std::ffi::CString::new(dir.join("wake").to_str().unwrap()).unwrap();
        assert_eq!(unsafe { libc::mkfifo(wake.as_ptr(), 0o600) }, 0);
        let mut h = Helper { dir, fd: -1 };
        h.resume();
        h
    }
    fn resume(&mut self) {
        let wake = std::ffi::CString::new(self.dir.join("wake").to_str().unwrap()).unwrap();
        self.fd = unsafe { libc::open(wake.as_ptr(), libc::O_RDONLY | libc::O_NONBLOCK) };
        assert!(self.fd >= 0);
    }
    fn stop(&mut self) {
        if self.fd >= 0 {
            unsafe { libc::close(self.fd) };
        }
        self.fd = -1;
    }
    /// Wake lines waiting in the FIFO.
    fn wakes(&self) -> usize {
        let mut buf = [0u8; 256];
        let n = unsafe { libc::read(self.fd, buf.as_mut_ptr().cast(), buf.len()) };
        if n > 0 { buf[..n as usize].iter().filter(|b| **b == b'\n').count() } else { 0 }
    }
    /// Writes a file as the helper does (a new file renamed into place).
    fn write(&self, name: &str, bytes: &[u8]) {
        let tmp = self.dir.join(format!("{name}.tmp"));
        std::fs::write(&tmp, bytes).unwrap();
        std::fs::rename(&tmp, self.dir.join(name)).unwrap();
    }
    fn config(&self, text: &str) {
        self.write("config", text.as_bytes());
    }
    /// The `windows` file: its size line's values and the entries.
    fn windows(&self) -> (std::collections::HashMap<String, String>, Vec<Entry>) {
        let text = std::fs::read_to_string(self.dir.join("windows")).unwrap_or_default();
        let mut lines = text.lines();
        assert_eq!(lines.next(), Some("v1"));
        let sizes = lines.next().unwrap().split(' ').filter_map(|kv| kv.split_once('=')).map(|(a, b)| (a.to_string(), b.to_string())).collect();
        let entries = lines
            .map(|l| {
                let f: Vec<&str> = l.splitn(4, '\t').collect();
                Entry { id: f[0].parse().unwrap(), x11: f[1].parse().unwrap(), app: f[2].to_string(), title: f[3].to_string() }
            })
            .collect();
        (sizes, entries)
    }
}

impl Drop for Helper {
    fn drop(&mut self) {
        self.stop();
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}

/// A picture file: header and `w*h` pixels of one premultiplied BGRA colour (`rows` colours
/// stacked in equal bands).
fn pic_file(kind: u32, w: u32, h: u32, tag: u32, rows: &[[u8; 4]]) -> Vec<u8> {
    let mut b = b"KSW1".to_vec();
    for v in [kind, w, h, tag] {
        b.extend(v.to_le_bytes());
    }
    for y in 0..h {
        let c = rows[(y * rows.len() as u32 / h) as usize];
        for _ in 0..w {
            b.extend(c);
        }
    }
    b
}

/// Waits (up to 2 s) until the compositor has written a `windows` file listing `n` windows.
fn wait_windows(h: &Helper, n: usize) -> (std::collections::HashMap<String, String>, Vec<Entry>) {
    for _ in 0..200 {
        if h.dir.join("windows").exists() {
            let w = h.windows();
            if w.1.len() == n {
                return w;
            }
        }
        std::thread::sleep(std::time::Duration::from_millis(10));
    }
    panic!("no windows file with {n} windows");
}

/// The colour (0xRRGGBB) of the switcher's panel picture at logical point (x, y).
fn panel_px(srv: &TestServer, key: u32, x: i32, y: i32) -> u32 {
    let d = srv.last_scene().decos.into_iter().find(|d| d.key == key).expect("the picture is shown");
    let k = d.img.w as f64 / d.dst.size.w as f64;
    let (px, py) = (((x - d.dst.loc.x) as f64 * k) as u32, ((y - d.dst.loc.y) as f64 * k) as u32);
    let o = ((py * d.img.w + px) * 4) as usize;
    let p = &d.img.pixels;
    (p[o + 2] as u32) << 16 | (p[o + 1] as u32) << 8 | p[o] as u32
}

fn alt_tab_shown(srv: &TestServer, t: u32) -> Option<(Vec<u32>, usize, bool)> {
    key(srv, ALT, true, t);
    tap(srv, TAB, t);
    tick(srv, t + 200);
    state(srv)
}
fn esc_alt_up(srv: &TestServer, t: u32) {
    tap(srv, ESC, t);
    key(srv, ALT, false, t);
}

#[test]
fn the_helpers_options_filter_the_entries_and_the_touch_shell_lists_minimised_windows() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    // apps: "Term" and "term" (one application), two with no id, one other
    let mut ids = Vec::new();
    for app in ["Term", "term", "", "", "edit"] {
        let app = app.to_string();
        c.map_toplevel_with(200, 200, 0x00203040, |t| {
            if !app.is_empty() {
                t.set_app_id(app);
            }
        });
        ids.push(*stack(&srv).last().unwrap());
    }
    c.roundtrip();
    let h = Helper::start(&srv, "filters");
    // recently used: edit, "", "", term, Term
    let all: Vec<u32> = ids.iter().rev().copied().collect();
    assert_eq!(alt_tab_shown(&srv, 1).unwrap().0, all, "defaults");
    esc_alt_up(&srv, 300);
    h.config("v1\ncycle_apps_only=1\n");
    assert_eq!(alt_tab_shown(&srv, 400).unwrap().0, vec![ids[4], ids[3], ids[2], ids[1]], "one entry for Term and term; each window with no id its own");
    esc_alt_up(&srv, 700);
    // minimised: listed last by default, in the recently-used order with cycle_minimized, not at all with cycle_hidden off
    let m = ids[3];
    srv.run(move |k| {
        for w in &mut k.windows {
            if w.id == m {
                w.minimized = true;
            }
        }
    });
    h.config("v1\n");
    assert_eq!(alt_tab_shown(&srv, 800).unwrap().0, vec![ids[4], ids[2], ids[1], ids[0], m]);
    esc_alt_up(&srv, 1100);
    h.config("v1\ncycle_minimized=1\n");
    assert_eq!(alt_tab_shown(&srv, 1200).unwrap().0, all);
    esc_alt_up(&srv, 1500);
    h.config("v1\ncycle_hidden=0\n");
    assert_eq!(alt_tab_shown(&srv, 1600).unwrap().0, vec![ids[4], ids[2], ids[1], ids[0]]);
    esc_alt_up(&srv, 1900);
    // the Touch shell lists minimised windows although the option is off
    srv.run(|k| k.set_touch(true));
    assert_eq!(alt_tab_shown(&srv, 2000).unwrap().0, vec![ids[4], ids[2], ids[1], ids[0], m]);
    esc_alt_up(&srv, 2300);
    srv.run(|k| k.set_touch(false));
    // another workspace: listed only with cycle_workspaces
    let o = ids[0];
    srv.run(move |k| {
        for w in &mut k.windows {
            if w.id == o {
                w.workspace = 1;
            }
        }
    });
    h.config("v1\n");
    assert_eq!(alt_tab_shown(&srv, 2400).unwrap().0, vec![ids[4], ids[2], ids[1], m]);
    esc_alt_up(&srv, 2700);
    h.config("v1\ncycle_workspaces=1\n");
    assert_eq!(alt_tab_shown(&srv, 2800).unwrap().0, vec![ids[4], ids[2], ids[1], ids[0], m]);
    esc_alt_up(&srv, 3100);
}

#[test]
fn the_list_layout_and_the_sizes_asked_for_follow_the_option() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _ = windows(&srv, &mut c, 3);
    let h = Helper::start(&srv, "list");
    let (grid, _) = wait_windows(&h, 3);
    assert_eq!(grid["icon"], "48");
    assert_eq!(grid["touch"], "0");
    h.config("v1\ncycle_tabwin_mode=1\n");
    let (_, _, _) = alt_tab_shown(&srv, 1).unwrap();
    let tiles = query(&srv, |k| k.switcher_tiles());
    assert!(tiles.iter().all(|t| t.loc.x == tiles[0].loc.x && t.size.h == 40), "one column of rows: {tiles:?}");
    assert!(tiles.windows(2).all(|p| p[1].loc.y > p[0].loc.y));
    esc_alt_up(&srv, 300);
    // the next window list asks for the list's icon size
    for _ in 0..200 {
        if h.windows().0["icon"] == "24" {
            break;
        }
        std::thread::sleep(std::time::Duration::from_millis(10));
    }
    assert_eq!(h.windows().0["icon"], "24");
}

#[test]
fn bad_session_data_is_ignored_and_the_switcher_still_opens() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (_, ids) = windows(&srv, &mut c, 2);
    let h = Helper::start(&srv, "bad");
    let mut big = b"v1\ncycle_tabwin_mode=1\n".to_vec();
    big.extend(std::iter::repeat(b'x').take(5000));
    let mut x = 99u32;
    let random: Vec<u8> = (0..3000)
        .map(|_| {
            x ^= x << 13;
            x ^= x >> 17;
            x ^= x << 5;
            x as u8
        })
        .collect();
    let mut t = 1;
    for bytes in [b"v".to_vec(), big, b"v2\ncycle_tabwin_mode=1\n".to_vec(), random.clone()] {
        h.write("config", &bytes);
        h.write(&format!("icon-{}", ids[0]), &random);
        h.write(&format!("title-{}", ids[0]), &bytes);
        let s = alt_tab_shown(&srv, t).expect("the switcher opens");
        assert_eq!(s.0.len(), 2);
        assert!(query(&srv, |k| k.switcher_tiles()).iter().all(|r| r.size.h != 40), "the default grid, not the list");
        esc_alt_up(&srv, t + 300);
        t += 400;
    }
}

#[test]
fn a_link_or_a_fifo_in_place_of_a_file_is_ignored_without_blocking() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (_, ids) = windows(&srv, &mut c, 2);
    let h = Helper::start(&srv, "links");
    let real = h.dir.join("real-config");
    std::fs::write(&real, "v1\ncycle_tabwin_mode=1\n").unwrap();
    std::os::unix::fs::symlink(&real, h.dir.join("config")).unwrap();
    for name in [format!("icon-{}", ids[0]), format!("title-{}", ids[1])] {
        let p = std::ffi::CString::new(h.dir.join(name).to_str().unwrap()).unwrap();
        assert_eq!(unsafe { libc::mkfifo(p.as_ptr(), 0o600) }, 0);
    }
    alt_tab_shown(&srv, 1).expect("the switcher opens");
    assert!(query(&srv, |k| k.switcher_tiles()).iter().all(|r| r.size.h != 40), "the linked config is not read");
    esc_alt_up(&srv, 300);
}

#[test]
fn a_window_without_a_session_icon_shows_the_icon_it_gave_itself() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let mut ids = Vec::new();
    for (app, title) in [("first", "One"), ("second", "Two"), ("third", "Three")] {
        let (app, title) = (app.to_string(), title.to_string());
        c.map_toplevel_with(200, 200, 0x00203040, |t| {
            t.set_app_id(app);
            t.set_title(title);
        });
        ids.push(*stack(&srv).last().unwrap());
    }
    c.roundtrip();
    let h = Helper::start(&srv, "ownicon");
    h.config("v1\ncycle_preview=0\n");
    srv.run(|k| k.switcher_publish());
    let (_, entries) = wait_windows(&h, 3);
    let (a, b) = (ids[0], ids[1]);
    assert!(entries.iter().any(|e| e.id == a) && entries.iter().any(|e| e.id == b));
    // A gave itself a green icon (a program whose menu entry names an icon the theme lacks: the
    // session wrote no icon file for it); B has none
    let rgba = [0u8, 255, 0, 255].repeat(16);
    let own = std::sync::Arc::new(kestrel_compositor::window::OwnIcon { w: 4, h: 4, hash: 7, rgba });
    srv.run(move |k| {
        if let Some(w) = k.windows.iter_mut().find(|w| w.id == a) {
            w.own_icon = Some(own);
        }
    });
    let s = alt_tab_shown(&srv, 1).unwrap();
    assert_eq!(s.0, vec![ids[2], ids[1], ids[0]]);
    let tiles = query(&srv, |k| k.switcher_tiles());
    let icon_at = |t: smithay::utils::Rectangle<i32, smithay::utils::Logical>| (t.loc.x + 56, t.loc.y + 38);
    let (x, y) = icon_at(tiles[2]);
    assert_eq!(panel_px(&srv, SWITCHER_KEY, x, y), 0x00FF00, "A's own icon");
    // B (selected) has none: no green
    let (x, y) = icon_at(tiles[1]);
    assert_ne!(panel_px(&srv, SELECTION_KEY, x, y), 0x00FF00);
    esc_alt_up(&srv, 300);
}

#[test]
fn a_changed_own_icon_shows_at_once_and_at_the_next_switch() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let mut ids = Vec::new();
    // an X11 program without a menu entry: the session finds no icon for it and writes no icon file
    for (app, title) in [("flicker", "Flicker"), ("other", "Other")] {
        let (app, title) = (app.to_string(), title.to_string());
        c.map_toplevel_with(200, 200, 0x00203040, |t| {
            t.set_app_id(app);
            t.set_title(title);
        });
        ids.push(*stack(&srv).last().unwrap());
    }
    c.roundtrip();
    let h = Helper::start(&srv, "iconchange");
    h.config("v1\ncycle_preview=0\n");
    srv.run(|k| k.switcher_publish());
    wait_windows(&h, 2);
    let a = ids[0];
    let set_icon = move |srv: &TestServer, rgb: [u8; 3], hash: u32| {
        let rgba = [rgb[0], rgb[1], rgb[2], 255].repeat(16);
        let own = std::sync::Arc::new(kestrel_compositor::window::OwnIcon { w: 4, h: 4, hash, rgba });
        srv.run(move |k| {
            if let Some(w) = k.windows.iter_mut().find(|w| w.id == a) {
                w.own_icon = Some(own);
            }
            k.mark_dirty();
        });
    };
    let icon_at = |t: smithay::utils::Rectangle<i32, smithay::utils::Logical>| (t.loc.x + 56, t.loc.y + 38);
    set_icon(&srv, [255, 0, 0], 1);
    // the first switch: A (not selected) in its first, red icon
    let s = alt_tab_shown(&srv, 1).unwrap();
    assert_eq!(s.0, vec![ids[1], ids[0]]);
    let (x, y) = icon_at(query(&srv, |k| k.switcher_tiles())[1]);
    assert_eq!(panel_px(&srv, SWITCHER_KEY, x, y), 0xFF0000);
    // the window changes its icon while the switcher shows: the tile follows
    set_icon(&srv, [0, 255, 0], 2);
    tick(&srv, 300);
    assert_eq!(panel_px(&srv, SWITCHER_KEY, x, y), 0x00FF00, "the new icon while shown");
    esc_alt_up(&srv, 400);
    // and again between two switches
    set_icon(&srv, [0, 0, 255], 3);
    let s = alt_tab_shown(&srv, 600).unwrap();
    assert_eq!(s.0, vec![ids[1], ids[0]]);
    let (x, y) = icon_at(query(&srv, |k| k.switcher_tiles())[1]);
    assert_eq!(panel_px(&srv, SWITCHER_KEY, x, y), 0x0000FF, "the latest icon at the next switch");
    esc_alt_up(&srv, 900);
}

#[test]
fn icons_titles_and_colours_show_when_they_are_the_ones_asked_for() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let mut ids = Vec::new();
    for (app, title) in [("first", "One"), ("second", "Two"), ("third", "Three")] {
        let (app, title) = (app.to_string(), title.to_string());
        c.map_toplevel_with(200, 200, 0x00203040, |t| {
            t.set_app_id(app);
            t.set_title(title);
        });
        ids.push(*stack(&srv).last().unwrap());
    }
    c.roundtrip();
    let h = Helper::start(&srv, "pics");
    // icons, not window pictures: the tiles as they are without previews
    h.config("v1\ncycle_preview=0\n");
    srv.run(|k| k.switcher_publish());
    let (sizes, entries) = wait_windows(&h, 3);
    let n = |k: &str| sizes[k].parse::<u32>().unwrap();
    let (icon, tw, th, font) = (n("icon"), n("title_w"), n("title_h"), n("font"));
    let e = |id: u32| entries.iter().find(|e| e.id == id).unwrap().clone();
    // A (ids[0]) gets a green icon and a red / blue title; B the same with wrong tags
    const GREEN: [u8; 4] = [0, 255, 0, 255];
    const RED: [u8; 4] = [0, 0, 255, 255];
    const BLUE: [u8; 4] = [255, 0, 0, 255];
    let (a, b) = (e(ids[0]), e(ids[1]));
    h.write(&format!("icon-{}", a.id), &pic_file(1, icon, icon, icon_tag(&a, icon), &[GREEN]));
    h.write(&format!("title-{}", a.id), &pic_file(2, tw, 2 * th, title_tag(&a, tw, font), &[RED, BLUE]));
    h.write(&format!("icon-{}", b.id), &pic_file(1, icon, icon, icon_tag(&a, icon), &[GREEN]));
    h.write(&format!("title-{}", b.id), &pic_file(2, tw, 2 * th, title_tag(&b, tw, font) ^ 1, &[RED, BLUE]));
    h.config("v1\ncycle_preview=0\nbg=#102030\nfg=#e0e0e0\nsel_bg=#405060\nsel_fg=#ffffff\n");
    // entries: C, B, A; B selected; A and C drawn in the panel
    let s = alt_tab_shown(&srv, 1).unwrap();
    assert_eq!(s.0, vec![ids[2], ids[1], ids[0]]);
    let tiles = query(&srv, |k| k.switcher_tiles());
    // in the wide grid a 112x104 tile has its 48-unit icon 14 units from the top, the title 8 under it
    let icon_at = |t: smithay::utils::Rectangle<i32, smithay::utils::Logical>| (t.loc.x + 56, t.loc.y + 38);
    let title_at = |t: smithay::utils::Rectangle<i32, smithay::utils::Logical>| (t.loc.x + 56, t.loc.y + 80);
    let (x, y) = icon_at(tiles[2]);
    assert_eq!(panel_px(&srv, SWITCHER_KEY, x, y), 0x00FF00, "A's icon");
    let (x, y) = title_at(tiles[2]);
    assert_eq!(panel_px(&srv, SWITCHER_KEY, x, y), 0xFF0000, "A's title in the text colour's row");
    let d = srv.last_scene().decos.into_iter().find(|d| d.key == SWITCHER_KEY).unwrap();
    assert_eq!(panel_px(&srv, SWITCHER_KEY, d.dst.loc.x + d.dst.size.w / 2, d.dst.loc.y + 2), 0x102030, "the theme's background");
    // B (selected): its icon's tag is A's, its title's is off by one: neither is used
    let (x, y) = icon_at(tiles[1]);
    assert_ne!(panel_px(&srv, SELECTION_KEY, x, y), 0x00FF00);
    let (x, y) = title_at(tiles[1]);
    assert_ne!(panel_px(&srv, SELECTION_KEY, x, y), 0x0000FF);
    // A selected: the title's selection row
    tap(&srv, TAB, 300);
    render(&srv);
    let (x, y) = title_at(tiles[2]);
    assert_eq!(panel_px(&srv, SELECTION_KEY, x, y), 0x0000FF, "A's title in the selection's row");
    esc_alt_up(&srv, 400);
    // a picture of another size than asked is ignored
    h.write(&format!("icon-{}", a.id), &pic_file(1, icon + 2, icon + 2, icon_tag(&a, icon), &[GREEN]));
    alt_tab_shown(&srv, 500).unwrap();
    let (x, y) = icon_at(tiles[2]);
    assert_ne!(panel_px(&srv, SWITCHER_KEY, x, y), 0x00FF00, "an icon of another size");
    esc_alt_up(&srv, 800);
}

#[test]
fn a_retitled_window_drops_its_title_picture() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let mut ts = Vec::new();
    let mut ids = Vec::new();
    for title in ["One", "Two"] {
        let title = title.to_string();
        ts.push(c.map_toplevel_with(200, 200, 0x00203040, |t| t.set_title(title)));
        ids.push(*stack(&srv).last().unwrap());
    }
    c.roundtrip();
    let h = Helper::start(&srv, "retitle");
    // icons, not window pictures: the tiles as they are without previews
    h.config("v1\ncycle_preview=0\n");
    srv.run(|k| k.switcher_publish());
    let (sizes, entries) = wait_windows(&h, 2);
    let n = |k: &str| sizes[k].parse::<u32>().unwrap();
    let a = entries.iter().find(|e| e.id == ids[0]).unwrap().clone();
    h.write(&format!("title-{}", a.id), &pic_file(2, n("title_w"), 2 * n("title_h"), title_tag(&a, n("title_w"), n("font")), &[[0, 0, 255, 255], [255, 0, 0, 255]]));
    h.config("v1\ncycle_preview=0\nbg=#102030\nfg=#e0e0e0\nsel_bg=#405060\nsel_fg=#ffffff\n");
    // entries B, A: A selected
    alt_tab_shown(&srv, 1).unwrap();
    let t = query(&srv, |k| k.switcher_tiles())[1];
    assert_eq!(panel_px(&srv, SELECTION_KEY, t.loc.x + 56, t.loc.y + 80), 0x0000FF);
    ts[0].toplevel.set_title("Renamed".into());
    c.roundtrip();
    render(&srv);
    assert_ne!(panel_px(&srv, SELECTION_KEY, t.loc.x + 56, t.loc.y + 80), 0x0000FF, "Kestrel's font until the new title's picture");
    esc_alt_up(&srv, 300);
}

#[test]
fn when_the_helper_stops_options_colours_and_pictures_go_back_to_the_fallbacks() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (_, ids) = windows(&srv, &mut c, 3);
    let m = ids[0];
    srv.run(move |k| {
        for w in &mut k.windows {
            if w.id == m {
                w.minimized = true;
            }
        }
    });
    let mut h = Helper::start(&srv, "gone");
    h.config("v1\ncycle_hidden=0\nbg=#102030\nfg=#e0e0e0\nsel_bg=#405060\nsel_fg=#ffffff\n");
    assert_eq!(alt_tab_shown(&srv, 1).unwrap().0.len(), 2);
    let top = |srv: &TestServer| {
        let d = srv.last_scene().decos.into_iter().find(|d| d.key == SWITCHER_KEY).unwrap();
        panel_px(srv, SWITCHER_KEY, d.dst.loc.x + d.dst.size.w / 2, d.dst.loc.y + 2)
    };
    assert_eq!(top(&srv), 0x102030);
    // the helper goes while the switcher shows: within the next look (250 ms) Android's colours
    h.stop();
    tick(&srv, 500);
    assert_ne!(top(&srv), 0x102030);
    esc_alt_up(&srv, 600);
    // and the defaults: minimised windows are listed again
    assert_eq!(alt_tab_shown(&srv, 700).unwrap().0.len(), 3);
    esc_alt_up(&srv, 1000);
    // back: its options again
    h.resume();
    assert_eq!(alt_tab_shown(&srv, 1100).unwrap().0.len(), 2);
    assert_eq!(top(&srv), 0x102030);
    esc_alt_up(&srv, 1400);
}

#[test]
fn the_helper_is_woken_for_a_new_list_and_again_when_it_appears_after_the_last_change() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (ts, _) = windows(&srv, &mut c, 1);
    let mut h = Helper::start(&srv, "wake");
    wait_windows(&h, 1);
    std::thread::sleep(std::time::Duration::from_millis(50));
    assert!(h.wakes() >= 1, "woken for the first list");
    // a change while nobody reads: the list is written, the wake is owed
    h.stop();
    ts[0].toplevel.set_title("Changed".into());
    c.roundtrip();
    for _ in 0..200 {
        if h.windows().1.first().is_some_and(|e| e.title == "Changed") {
            break;
        }
        std::thread::sleep(std::time::Duration::from_millis(10));
    }
    assert_eq!(h.windows().1[0].title, "Changed");
    // the helper comes back with nothing changed since: it is woken all the same
    h.resume();
    let mut got = 0;
    for _ in 0..200 {
        got += h.wakes();
        if got > 0 {
            break;
        }
        std::thread::sleep(std::time::Duration::from_millis(10));
    }
    assert!(got >= 1, "woken when it appeared");
}

#[test]
fn a_minimise_hands_the_focus_on_without_changing_the_recently_used_order() {
    // the Touch shell's Home minimises every app, one after the other, in either order
    for order in [[0usize, 1], [1, 0]] {
        let srv = TestServer::start();
        srv.run(|k| k.set_touch(true));
        let mut c = srv.connect();
        let (t, ids) = windows(&srv, &mut c, 2);
        // A then B focused: B is the app left last
        assert_eq!(query(&srv, |k| k.switcher_mru()), vec![ids[1], ids[0]]);
        for i in order {
            t[i].toplevel.set_minimized();
            c.roundtrip();
        }
        assert_eq!(query(&srv, |k| k.switcher_mru()), vec![ids[1], ids[0]], "minimising in the order {order:?} keeps B first");
        // nothing has the keyboard: a quick Alt+Tab goes to B
        key(&srv, ALT, true, 10);
        tap(&srv, TAB, 11);
        key(&srv, ALT, false, 12);
        c.roundtrip();
        assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[1])), "order {order:?}");
    }
}

#[test]
fn a_window_closing_hands_the_focus_on_without_changing_the_recently_used_order() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, ids) = windows(&srv, &mut c, 3);
    // focused A, B, C; C closes: B gets the keyboard but A, B's order stays as used
    srv.run({
        let a = ids[0];
        move |k| {
            let s = k.windows.iter().find(|w| w.id == a).and_then(|w| w.wl_surface());
            k.focus(s.as_ref());
        }
    });
    assert_eq!(query(&srv, |k| k.switcher_mru()), vec![ids[0], ids[2], ids[1]]);
    // A loses the keyboard to C again, then C closes: the top window, B, is handed the keyboard
    srv.run({
        let cc = ids[2];
        move |k| {
            let s = k.windows.iter().find(|w| w.id == cc).and_then(|w| w.wl_surface());
            k.focus(s.as_ref());
        }
    });
    t[2].toplevel.destroy();
    t[2].xdg.destroy();
    t[2].surface.destroy();
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[1])));
    assert_eq!(query(&srv, |k| k.switcher_mru()), vec![ids[0], ids[1]], "B, handed the keyboard, is not moved before A");
}

#[test]
fn a_config_left_by_a_helper_that_is_gone_is_not_applied_and_nothing_is_redrawn() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _ = windows(&srv, &mut c, 3);
    let mut h = Helper::start(&srv, "stale");
    h.config("v1\ncycle_tabwin_mode=1\nbg=#102030\nfg=#e0e0e0\nsel_bg=#405060\nsel_fg=#ffffff\n");
    // killed: its FIFO is there, nobody reads it, its config stays
    h.stop();
    let s = alt_tab_shown(&srv, 1).expect("the switcher opens");
    assert_eq!(s.0.len(), 3);
    assert!(query(&srv, |k| k.switcher_tiles()).iter().all(|r| r.size.h != 40), "the grid, not the config's list");
    let panel = |srv: &TestServer| srv.last_scene().decos.into_iter().find(|d| d.key == SWITCHER_KEY).unwrap();
    let d = panel(&srv);
    assert_ne!(panel_px(&srv, SWITCHER_KEY, d.dst.loc.x + d.dst.size.w / 2, d.dst.loc.y + 2), 0x102030, "Android's colours");
    // the dispatches between the looks every 250 ms publish the window list: the picture is not drawn again
    let id = d.img.id;
    for t in [450, 700, 950] {
        std::thread::sleep(std::time::Duration::from_millis(20));
        tick(&srv, t);
        assert_eq!(panel(&srv).img.id, id, "drawn again at {t} ms");
    }
    esc_alt_up(&srv, 1000);
    // no FIFO at all: the same
    std::fs::remove_file(h.dir.join("wake")).unwrap();
    alt_tab_shown(&srv, 1100).unwrap();
    assert!(query(&srv, |k| k.switcher_tiles()).iter().all(|r| r.size.h != 40));
    esc_alt_up(&srv, 1400);
}

#[test]
fn the_panel_stays_in_the_part_the_keyboard_leaves_in_view() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _ = windows(&srv, &mut c, 12);
    let scale = query(&srv, |k| k.scale());
    let h = query(&srv, |k| k.output_size().h);
    for (top, bottom, list) in [(0, 400, false), (0, 400, true), (300, 200, false), (300, 200, true)] {
        let o = Options { list, ..Default::default() };
        srv.run(move |k| {
            k.set_switcher_options(o);
            k.set_switcher_inset(top, bottom);
        });
        alt_tab_shown(&srv, 1).unwrap();
        let d = srv.last_scene().decos.into_iter().find(|d| d.key == SWITCHER_KEY).unwrap();
        let (y0, y1) = ((top as f64 / scale).ceil() as i32, h - (bottom as f64 / scale).ceil() as i32);
        assert!(d.dst.loc.y >= y0 && d.dst.loc.y + d.dst.size.h <= y1, "inset {top}/{bottom} list {list}: panel {:?} in {y0}..{y1}", d.dst);
        for t in query(&srv, |k| k.switcher_tiles()).into_iter().filter(|t| t.size.w > 0) {
            assert!(t.loc.y >= y0 && t.loc.y + t.size.h <= y1, "tile {t:?}");
        }
        // a tap on the selected tile, where it is drawn, picks it
        let tiles = query(&srv, |k| k.switcher_tiles());
        let sel = state(&srv).unwrap().1;
        assert!(tiles[sel].size.w > 0, "the selection is in view");
        esc_alt_up(&srv, 300);
    }
    // too little left in view: the whole usable area
    srv.run(move |k| k.set_switcher_inset(0, h * 10));
    alt_tab_shown(&srv, 400).unwrap();
    let d = srv.last_scene().decos.into_iter().find(|d| d.key == SWITCHER_KEY).unwrap();
    assert!(d.dst.loc.y >= 0 && d.dst.loc.y + d.dst.size.h <= h);
    esc_alt_up(&srv, 700);
}

/// Maps a toplevel that asks for a server-side title bar.
fn map_ssd(c: &mut Client, color: u32) -> Toplevel {
    use wayland_protocols::xdg::decoration::zv1::client::{zxdg_decoration_manager_v1::ZxdgDecorationManagerV1, zxdg_toplevel_decoration_v1::Mode};
    let m: ZxdgDecorationManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let surface = c.compositor.create_surface(&c.qh, ());
    let xdg = c.wm.get_xdg_surface(&surface, &c.qh, ());
    let top = xdg.get_toplevel(&c.qh, ());
    m.get_toplevel_decoration(&top, &c.qh, ()).set_mode(Mode::ServerSide);
    surface.commit();
    c.roundtrip();
    let serial = c.last_configure(&xdg).expect("initial configure");
    xdg.ack_configure(serial);
    let b = c.buffer(240, 160, color);
    surface.attach(Some(&b), 0, 0);
    surface.damage_buffer(0, 0, 240, 160);
    surface.commit();
    c.roundtrip();
    Toplevel { surface, xdg, toplevel: top }
}

/// The outline's strips in the last scene.
fn frame_decos(srv: &TestServer) -> Vec<kestrel_compositor::scene::SceneDeco> {
    srv.last_scene().decos.into_iter().filter(|d| FRAME_KEYS.contains(&d.key)).collect()
}

/// What the last scene shows: surfaces with where they go, then the bitmaps.
fn picture(srv: &TestServer) -> (Vec<(u32, (i32, i32, i32, i32))>, Vec<(u32, usize, (i32, i32, i32, i32))>) {
    let s = srv.last_scene();
    let r = |r: smithay::utils::Rectangle<i32, smithay::utils::Logical>| (r.loc.x, r.loc.y, r.size.w, r.size.h);
    (s.layers.iter().map(|l| (l.surface.protocol_id(), r(l.dst))).collect(), s.decos.iter().map(|d| (d.key, d.before, r(d.dst))).collect())
}

/// The window surfaces of the last scene, bottom first (subsurfaces and the cursor left out).
fn scene_windows(srv: &TestServer, ts: &[&Toplevel]) -> Vec<u32> {
    let ids: Vec<u32> = ts.iter().map(|t| sid(t)).collect();
    srv.last_scene().layers.iter().map(|l| l.surface.protocol_id()).filter(|i| ids.contains(i)).collect()
}

#[test]
fn the_frame_outlines_the_selected_window_and_its_bar_under_the_panel_and_not_a_minimised_one() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t: Vec<Toplevel> = (0..3).map(|i| map_ssd(&mut c, 0x00203040 * (i + 1))).collect();
    t[0].toplevel.set_minimized();
    c.roundtrip();
    render(&srv);
    // C, B, then the minimised A: B is selected
    let (entries, sel, _) = alt_tab_shown(&srv, 1).unwrap();
    assert_eq!(entries.len(), 3);
    let b = entries[sel];
    let frame = query(&srv, move |k| {
        let i = k.windows.iter().position(|w| w.id == b).unwrap();
        let r = k.window_rect(&k.windows[i].wl_surface().unwrap()).unwrap();
        (k.window_ssd(i), r.loc.x, r.loc.y - kestrel_compositor::deco::BAR_H, r.size.w, r.size.h + kestrel_compositor::deco::BAR_H)
    });
    assert!(frame.0, "the window has a title bar");
    let (x, y, w, h) = (frame.1, frame.2, frame.3, frame.4);
    let d = frame_decos(&srv);
    assert_eq!(d.iter().map(|d| d.key).collect::<Vec<_>>(), FRAME_KEYS);
    // four 3-unit strips whose outer edge is the window's rectangle with its bar
    let r = |i: usize| (d[i].dst.loc.x, d[i].dst.loc.y, d[i].dst.size.w, d[i].dst.size.h);
    assert_eq!([r(0), r(1), r(2), r(3)], [(x, y, w, 3), (x, y + h - 3, w, 3), (x, y + 3, 3, h - 6), (x + w - 3, y + 3, 3, h - 6)]);
    // and inside them a 2-unit line in the selection's text colour (white here)
    let lines: Vec<_> = srv.last_scene().decos.into_iter().filter(|d| FRAME_LINE_KEYS.contains(&d.key)).collect();
    let lr = |i: usize| (lines[i].dst.loc.x, lines[i].dst.loc.y, lines[i].dst.size.w, lines[i].dst.size.h);
    let (ix, iy, iw, ih) = (x + 3, y + 3, w - 6, h - 6);
    assert_eq!([lr(0), lr(1), lr(2), lr(3)], [(ix, iy, iw, 2), (ix, iy + ih - 2, iw, 2), (ix, iy + 2, 2, ih - 4), (ix + iw - 2, iy + 2, 2, ih - 4)]);
    assert_eq!(&lines[0].img.pixels[..4], &[0xFF, 0xFF, 0xFF, 0xFF]);
    assert!(lines.iter().all(|l| l.before == d[0].before && l.order == d[0].order));
    // above every window and its bar, under the panel and the selected tile
    let scene = srv.last_scene();
    let z = |d: &kestrel_compositor::scene::SceneDeco| d.before * 4 + d.order as usize;
    let panel = scene.decos.iter().find(|d| d.key == SWITCHER_KEY).unwrap();
    let selected = scene.decos.iter().find(|d| d.key == SELECTION_KEY).unwrap();
    let windows_top = scene.layers.iter().map(|l| l.surface.protocol_id()).enumerate().filter(|(_, s)| t.iter().any(|t| sid(t) == *s)).map(|(i, _)| i * 4 + 3).max().unwrap();
    for f in &d {
        assert!(z(f) > windows_top && z(f) < z(panel) && z(panel) < z(selected), "frame {} panel {} selected {}", z(f), z(panel), z(selected));
        assert_eq!(f.before, scene.layers.len().min(panel.before));
    }
    // the outline is the selection's colour (Android's, no theme here)
    let px = &d[0].img.pixels;
    assert_eq!(px[3], 0xFF);
    // the minimised A selected: no outline (it is not on the desktop without raise)
    tap(&srv, TAB, 2);
    render(&srv);
    assert_eq!(state(&srv).map(|s| s.0[s.1]), Some(entries[2]));
    assert!(frame_decos(&srv).is_empty());
    // the frame option off: none for B either
    tap(&srv, TAB, 3);
    tap(&srv, TAB, 4);
    srv.run(|k| k.set_switcher_options(Options { frame: false, ..Default::default() }));
    render(&srv);
    assert_eq!(state(&srv).map(|s| s.0[s.1]), Some(b));
    assert!(frame_decos(&srv).is_empty());
    esc_alt_up(&srv, 5);
    render(&srv);
    assert!(frame_decos(&srv).is_empty(), "gone when the switch ends");
}

#[test]
fn raise_draws_the_selected_window_on_top_and_changes_nothing_else() {
    use wayland_protocols::ext::workspace::v1::client::ext_workspace_manager_v1::ExtWorkspaceManagerV1;
    use wayland_protocols_wlr::foreign_toplevel::v1::client::zwlr_foreign_toplevel_manager_v1::ZwlrForeignToplevelManagerV1;
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t: Vec<Toplevel> = (0..3).map(|i| map_ssd(&mut c, 0x00203040 * (i + 1))).collect();
    t[0].toplevel.set_minimized();
    c.roundtrip();
    srv.run(|k| k.set_switcher_options(Options { raise: true, ..Default::default() }));
    // a panel watching windows and workspaces
    let mut panel = srv.connect();
    let _m: ZwlrForeignToplevelManagerV1 = panel.registry.bind(&panel.qh, 1..=3, ()).unwrap();
    let _w: ExtWorkspaceManagerV1 = panel.registry.bind(&panel.qh, 1..=1, ()).unwrap();
    panel.roundtrip();
    panel.roundtrip();
    assert_eq!(panel.app.ftl.len(), 3);
    let ws_dones = || common::WS.lock().unwrap().as_ref().map(|w| w.dones).unwrap_or(0);
    let ws_states = || common::WS.lock().unwrap().as_ref().map(|w| w.handles.iter().map(|h| h.2).collect::<Vec<_>>()).unwrap_or_default();
    render(&srv);
    let before = picture(&srv);
    let all: Vec<&Toplevel> = t.iter().collect();
    assert_eq!(scene_windows(&srv, &all), [sid(&t[1]), sid(&t[2])], "B under C, A minimised");
    let (ftl_events, dones, wss, mru) = (panel.app.ftl_events, ws_dones(), ws_states(), query(&srv, |k| k.switcher_mru()));
    let snap = snapshot(&srv);
    // a quick switch shows nothing raised
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 1);
    render(&srv);
    assert_eq!(picture(&srv), before, "nothing is drawn before the picture shows");
    c.roundtrip();
    let (enters, leaves) = (c.app.keyboard_enter.len(), c.app.keyboard_leaves);
    // the picture shows: B, selected, is drawn above C
    tick(&srv, 200);
    assert_eq!(scene_windows(&srv, &all), [sid(&t[2]), sid(&t[1])]);
    // its title bar follows it
    let bars: Vec<usize> = srv.last_scene().decos.iter().filter(|d| d.key < 0xFFFF_0000).map(|d| d.before).collect();
    let top = srv.last_scene().layers.iter().position(|l| l.surface.protocol_id() == sid(&t[1])).unwrap();
    assert!(bars.contains(&top), "B's bar goes with it: {bars:?} / {top}");
    // the minimised A, selected, is drawn on top, with its bar
    tap(&srv, TAB, 300);
    render(&srv);
    assert_eq!(scene_windows(&srv, &all), [sid(&t[1]), sid(&t[2]), sid(&t[0])]);
    assert_eq!(frame_decos(&srv).len(), 4, "a raised window has its outline");
    // nothing but the picture changed
    c.roundtrip();
    panel.roundtrip();
    assert_eq!((c.app.keyboard_enter.len(), c.app.keyboard_leaves), (enters, leaves), "no keyboard enter or leave");
    assert_eq!(panel.app.ftl_events, ftl_events, "no window state sent to the panel");
    assert_eq!((ws_dones(), ws_states()), (dones, wss), "no workspace state sent");
    assert_eq!(query(&srv, |k| k.switcher_mru()), mru);
    assert_eq!(snapshot(&srv), snap, "stack, minimised states and workspace unchanged");
    // Esc: the picture is the one before
    tap(&srv, ESC, 400);
    render(&srv);
    assert_eq!(picture(&srv), before);
    key(&srv, ALT, false, 401);
    c.roundtrip();
    panel.roundtrip();
    assert_eq!(panel.app.ftl_events, ftl_events, "nothing sent to the panel after Esc either");
    assert_eq!(query(&srv, |k| k.switcher_mru()), mru);
}

#[test]
fn raise_of_a_window_on_another_workspace_shows_that_workspace_and_esc_brings_this_one_back() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, ids) = windows(&srv, &mut c, 2);
    srv.run(|k| {
        k.set_switcher_options(Options { workspaces: true, raise: true, ..Default::default() });
        k.activate_workspace(1);
    });
    let other = c.map_toplevel(200, 200, 0x00abcdef);
    let other2 = c.map_toplevel(200, 200, 0x00fedcba);
    c.roundtrip();
    render(&srv);
    let before = picture(&srv);
    let all = [&t[0], &t[1], &other, &other2];
    assert_eq!(scene_windows(&srv, &all), [sid(&other), sid(&other2)]);
    // other2, other, then B and A of the first workspace: B
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 1);
    tap(&srv, TAB, 2);
    render(&srv);
    assert_eq!(state(&srv).map(|s| s.0[s.1]), Some(ids[1]));
    assert_eq!(scene_windows(&srv, &all), [sid(&t[0]), sid(&t[1])], "the first workspace's windows, B on top");
    assert_eq!(query(&srv, |k| k.workspaces.active), 1, "the shown workspace is not changed");
    tap(&srv, ESC, 3);
    key(&srv, ALT, false, 3);
    render(&srv);
    assert_eq!(picture(&srv), before);
}

#[test]
fn the_touch_shell_has_neither_frame_nor_raise() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 3);
    srv.run(|k| {
        k.set_switcher_options(Options { frame: true, raise: true, ..Default::default() });
        k.set_touch(true);
    });
    render(&srv);
    let all: Vec<&Toplevel> = t.iter().collect();
    let shown = scene_windows(&srv, &all);
    let (_, sel, visible) = alt_tab_shown(&srv, 1).unwrap();
    assert!(visible && sel == 1);
    assert!(has_panel(&srv));
    assert!(frame_decos(&srv).is_empty(), "no outline");
    assert_eq!(scene_windows(&srv, &all), shown, "no window raised");
    esc_alt_up(&srv, 300);
}

/// Puts window `id` at (x, y).
fn place(srv: &TestServer, id: u32, x: i32, y: i32) {
    srv.run(move |k| {
        if let Some(w) = k.windows.iter_mut().find(|w| w.id == id) {
            w.loc = (x, y).into();
        }
        k.mark_dirty();
        k.render_if_dirty();
    });
}

/// The scene without the switcher's own pictures: surfaces and where they go, bars by key.
fn windows_picture(srv: &TestServer) -> (Vec<(u32, (i32, i32, i32, i32))>, Vec<(u32, usize, (i32, i32, i32, i32))>) {
    let (l, d) = picture(srv);
    let mut d: Vec<_> = d.into_iter().filter(|d| d.0 < 0xFFFF_FF00).collect();
    d.sort();
    (l, d)
}

/// A raised window's switch: Alt held, Tab `tabs` times, the picture shown.
fn raised_switch(srv: &TestServer, tabs: usize, t: u32) -> (Vec<u32>, usize) {
    key(srv, ALT, true, t);
    for _ in 0..tabs {
        tap(srv, TAB, t);
    }
    tick(srv, t + 200);
    let (e, s, v) = state(srv).unwrap();
    assert!(v);
    (e, s)
}

/// Three plain windows: A minimised at (1000, 550), B and C at (50, 100); raise on.
fn raise_setup(srv: &TestServer, c: &mut Client) -> (Vec<Toplevel>, Vec<u32>) {
    let (t, ids) = windows(srv, c, 3);
    place(srv, ids[0], 1000, 550);
    place(srv, ids[1], 50, 100);
    place(srv, ids[2], 50, 100);
    t[0].toplevel.set_minimized();
    c.roundtrip();
    srv.run(|k| k.set_switcher_options(Options { raise: true, ..Default::default() }));
    render(srv);
    (t, ids)
}

#[test]
fn committing_a_raised_window_shows_what_the_raise_showed() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t: Vec<Toplevel> = (0..3).map(|i| map_ssd(&mut c, 0x00203040 * (i + 1))).collect();
    t[0].toplevel.set_minimized();
    c.roundtrip();
    srv.run(|k| k.set_switcher_options(Options { raise: true, frame: false, ..Default::default() }));
    for tabs in [1, 2] {
        // B (stacked under C), then the minimised A
        raised_switch(&srv, tabs, 10 * tabs as u32);
        let raised = windows_picture(&srv);
        key(&srv, ALT, false, 10 * tabs as u32 + 300);
        render(&srv);
        assert_eq!(windows_picture(&srv), raised, "after {tabs} Tab(s) the pick looks as its raise did");
    }
}

#[test]
fn losing_focus_or_back_while_raised_brings_the_picture_back() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (_t, ids) = raise_setup(&srv, &mut c);
    let before = picture(&srv);
    let snap = snapshot(&srv);
    for (n, ev) in [InputEvent::FocusLost { time: 3 }, InputEvent::Back { time: 3 }].into_iter().enumerate() {
        let (e, s) = raised_switch(&srv, 2, 1000 * n as u32);
        assert_eq!(e[s], ids[0], "the minimised A is raised");
        assert_ne!(picture(&srv), before);
        send(&srv, ev);
        key(&srv, ALT, false, 1000 * n as u32 + 300);
        render(&srv);
        assert!(state(&srv).is_none());
        assert_eq!(picture(&srv), before);
        assert_eq!(snapshot(&srv), snap, "A still minimised, the stack as it was");
    }
}

#[test]
fn a_raised_window_that_closes_leaves_the_picture_and_the_next_one_is_raised() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, ids) = raise_setup(&srv, &mut c);
    let all: Vec<&Toplevel> = t.iter().collect();
    // B raised over C
    let (e, s) = raised_switch(&srv, 1, 1);
    assert_eq!(e[s], ids[1]);
    assert_eq!(scene_windows(&srv, &all).last(), Some(&sid(&t[1])));
    t[1].toplevel.destroy();
    t[1].surface.destroy();
    c.roundtrip();
    srv.run(|k| {
        k.switcher_sync();
        k.render_if_dirty();
    });
    // the next entry, the minimised A, is selected and raised
    let (e, s, _) = state(&srv).unwrap();
    assert_eq!(e[s], ids[0]);
    assert_eq!(scene_windows(&srv, &all), [sid(&t[2]), sid(&t[0])]);
    tap(&srv, ESC, 400);
    key(&srv, ALT, false, 400);
    render(&srv);
    assert_eq!(scene_windows(&srv, &all), [sid(&t[2])]);
}

#[test]
fn frames_of_client_decorated_maximised_and_fullscreen_windows_follow_their_rectangles() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let plain = c.map_toplevel(200, 200, 0x00102030);
    let max = map_ssd(&mut c, 0x00203040);
    max.toplevel.set_maximized();
    c.roundtrip();
    c.follow_configure(&max, (240, 160));
    let full = map_ssd(&mut c, 0x00304050);
    full.toplevel.set_fullscreen(None);
    c.roundtrip();
    c.follow_configure(&full, (240, 160));
    let (pid, mid, fid) = (sid(&plain), sid(&max), sid(&full));
    let frame_of = move |k: &mut Kestrel, s: u32| {
        let i = k.windows.iter().position(|w| w.wl_surface().is_some_and(|x| smithay::reexports::wayland_server::Resource::id(&x).protocol_id() == s)).unwrap();
        let r = k.window_rect(&k.windows[i].wl_surface().unwrap()).unwrap();
        let bar = if k.window_ssd(i) { kestrel_compositor::deco::BAR_H } else { 0 };
        (r.loc.x, r.loc.y - bar, r.size.w, r.size.h + bar, k.output_size())
    };
    let outline = |srv: &TestServer| {
        let d = frame_decos(srv);
        assert_eq!(d.len(), 4);
        let (x0, y0) = (d.iter().map(|d| d.dst.loc.x).min().unwrap(), d.iter().map(|d| d.dst.loc.y).min().unwrap());
        let (x1, y1) = (d.iter().map(|d| d.dst.loc.x + d.dst.size.w).max().unwrap(), d.iter().map(|d| d.dst.loc.y + d.dst.size.h).max().unwrap());
        (x0, y0, x1 - x0, y1 - y0)
    };
    // the fullscreen window has the focus: Max, then the plain window, after it
    let (e, s) = raised_switch(&srv, 1, 1);
    let want = query(&srv, move |k| frame_of(k, mid));
    assert!(want.1 >= 0 && want.3 > 200, "maximised, with its bar: {want:?}");
    assert_eq!(outline(&srv), (want.0, want.1, want.2, want.3));
    tap(&srv, TAB, 300);
    render(&srv);
    let want = query(&srv, move |k| frame_of(k, pid));
    assert_eq!(outline(&srv), (want.0, want.1, want.2, want.3), "no bar: the window's own rectangle");
    tap(&srv, TAB, 301);
    render(&srv);
    let want = query(&srv, move |k| frame_of(k, fid));
    assert_eq!(outline(&srv), (0, 0, want.4.w, want.4.h), "fullscreen: the whole output");
    let _ = (e, s);
    tap(&srv, ESC, 302);
    key(&srv, ALT, false, 302);
}

/// A panel: a layer surface on the Top layer along the top edge.
fn top_panel(c: &mut Client) -> wayland_client::protocol::wl_surface::WlSurface {
    use wayland_protocols_wlr::layer_shell::v1::client::{zwlr_layer_shell_v1, zwlr_layer_surface_v1::Anchor};
    let shell: zwlr_layer_shell_v1::ZwlrLayerShellV1 = c.registry.bind(&c.qh, 1..=4, ()).unwrap();
    let ps = c.compositor.create_surface(&c.qh, ());
    let layer = shell.get_layer_surface(&ps, None, zwlr_layer_shell_v1::Layer::Top, "panel".into(), &c.qh, ());
    layer.set_size(0, 30);
    layer.set_anchor(Anchor::Top | Anchor::Left | Anchor::Right);
    ps.commit();
    c.roundtrip();
    layer.ack_configure(c.app.layer_configures.last().unwrap().0);
    let b = c.buffer(1280, 30, 0);
    ps.attach(Some(&b), 0, 0);
    ps.commit();
    c.roundtrip();
    ps
}

#[test]
fn the_frame_goes_under_the_panels_unless_a_fullscreen_window_covers_them() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let panel = top_panel(&mut c);
    let a = c.map_toplevel(200, 200, 0x00102030);
    let b = c.map_toplevel(200, 200, 0x00203040);
    c.roundtrip();
    let index = |srv: &TestServer, s: u32| srv.last_scene().layers.iter().position(|l| l.surface.protocol_id() == s).unwrap();
    let pid = panel.id().protocol_id();
    // no raise: A's frame is under the panel
    raised_switch(&srv, 1, 1);
    assert_eq!(state(&srv).map(|s| s.0[s.1]), query(&srv, |k| k.windows.first().map(|w| w.id)));
    let at = index(&srv, pid);
    assert!(frame_decos(&srv).iter().all(|d| d.before == at && d.order == 0), "under the panel, at {at}");
    tap(&srv, ESC, 300);
    key(&srv, ALT, false, 300);
    // B fullscreen on top: the panels are covered, so A's frame goes over everything
    b.toplevel.set_fullscreen(None);
    c.roundtrip();
    c.follow_configure(&b, (200, 200));
    render(&srv);
    assert!(index(&srv, sid(&b)) > index(&srv, pid), "the fullscreen window covers the panel");
    raised_switch(&srv, 1, 400);
    let n = srv.last_scene().layers.len();
    assert!(frame_decos(&srv).iter().all(|d| d.before == n), "over the fullscreen window");
    tap(&srv, ESC, 700);
    key(&srv, ALT, false, 700);
    // with raise: A shown above the fullscreen B goes under the panel again, and its frame too
    srv.run(|k| k.set_switcher_options(Options { raise: true, ..Default::default() }));
    raised_switch(&srv, 1, 800);
    let (ai, bi, pi) = (index(&srv, sid(&a)), index(&srv, sid(&b)), index(&srv, pid));
    assert!(bi < ai && ai < pi, "B, then A, then the panel: {bi} {ai} {pi}");
    assert!(frame_decos(&srv).iter().all(|d| d.before == pi));
    tap(&srv, ESC, 1100);
    key(&srv, ALT, false, 1100);
    // B raised from under A: fullscreen again, over the panel, the frame on top
    b.toplevel.unset_fullscreen();
    c.roundtrip();
    c.follow_configure(&b, (200, 200));
    srv.run(|k| {
        let s = k.windows.first().unwrap().wl_surface().unwrap();
        k.focus(Some(&s));
        k.raise(&s);
    });
    b.toplevel.set_fullscreen(None);
    c.roundtrip();
    c.follow_configure(&b, (200, 200));
    render(&srv);
    assert!(index(&srv, sid(&a)) > index(&srv, sid(&b)), "A on top of the fullscreen B");
    let (e, s) = raised_switch(&srv, 1, 1200);
    assert_eq!(e[s], query(&srv, |k| k.windows.iter().find(|w| w.mapped).map(|w| w.id).unwrap()));
    let (bi, pi, n) = (index(&srv, sid(&b)), index(&srv, pid), srv.last_scene().layers.len());
    assert!(bi > pi, "the raised fullscreen B covers the panel");
    assert!(frame_decos(&srv).iter().all(|d| d.before == n));
    tap(&srv, ESC, 1500);
    key(&srv, ALT, false, 1500);
}

#[test]
fn after_a_raise_the_pointer_enters_only_what_is_really_there() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, ids) = raise_setup(&srv, &mut c);
    // the pointer rests where only the minimised A would be
    send(&srv, InputEvent::PointerMotion { x: 1050.0, y: 600.0, time: 1 });
    c.roundtrip();
    let a = sid(&t[0]);
    let enters_a = |c: &Client| c.app.pointer_enter.iter().filter(|e| e.0 == a).count();
    let n = enters_a(&c);
    let (e, s) = raised_switch(&srv, 2, 2);
    assert_eq!(e[s], ids[0]);
    // the pointer moving over the raised A during the switch enters nothing
    send(&srv, InputEvent::PointerMotion { x: 1060.0, y: 610.0, time: 300 });
    tap(&srv, ESC, 301);
    key(&srv, ALT, false, 301);
    c.roundtrip();
    assert_eq!(enters_a(&c), n, "the raised window got no pointer enter");
    // a click before the next picture reaches no window and changes nothing
    let buttons = c.app.buttons.len();
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 302 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 303 });
    render(&srv);
    send(&srv, InputEvent::PointerMotion { x: 1061.0, y: 611.0, time: 304 });
    c.roundtrip();
    assert_eq!(c.app.buttons.len(), buttons);
    assert_eq!(enters_a(&c), n);
    assert!(query(&srv, move |k| k.windows.iter().find(|w| w.id == ids[0]).unwrap().minimized), "A is still minimised");
}

fn pen(x: f64, y: f64, near: bool, touching: bool, time: u32) -> kestrel_compositor::tablet::Stylus {
    kestrel_compositor::tablet::Stylus { x, y, pressure: if touching { 0.5 } else { 0.0 }, tilt_x: 0.0, tilt_y: 0.0, near, touching, button: false, eraser: false, time }
}
fn stylus(srv: &TestServer, s: kestrel_compositor::tablet::Stylus) {
    srv.run(move |k| k.handle_stylus(0, s));
}

#[test]
fn the_pen_during_a_switch_picks_a_tile_or_ends_it_and_reaches_no_window() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, ids) = raise_setup(&srv, &mut c);
    let order = stack(&srv);
    let a = sid(&t[0]);
    let enters_a = |c: &Client| c.app.pointer_enter.iter().filter(|e| e.0 == a).count();
    c.roundtrip();
    let n = enters_a(&c);
    let buttons = c.app.buttons.len();
    // A raised; the pen hovers over it and lands there: the switch ends, nothing reaches A
    raised_switch(&srv, 2, 1);
    stylus(&srv, pen(1050.0, 600.0, true, false, 300));
    stylus(&srv, pen(1050.0, 600.0, true, true, 301));
    assert!(state(&srv).is_none(), "the pen landing off the tiles ends the switch");
    stylus(&srv, pen(1055.0, 605.0, true, true, 302));
    stylus(&srv, pen(1055.0, 605.0, true, false, 303));
    key(&srv, ALT, false, 304);
    c.roundtrip();
    assert_eq!(c.app.buttons.len(), buttons, "no click for any window");
    assert_eq!(enters_a(&c), n, "the hidden window got no pointer enter");
    assert_eq!(stack(&srv), order, "nothing raised");
    assert!(query(&srv, move |k| k.windows.iter().find(|w| w.id == ids[0]).unwrap().minimized));
    // the pen landing on a tile picks it
    raised_switch(&srv, 1, 400);
    let (x, y) = tile_centre(&srv, 2);
    stylus(&srv, pen(x, y, true, true, 700));
    c.roundtrip();
    assert!(state(&srv).is_none());
    assert_eq!(c.app.keyboard_enter.last(), Some(&a), "A picked");
    stylus(&srv, pen(x, y, true, false, 701));
    key(&srv, ALT, false, 702);
    c.roundtrip();
    assert_eq!(c.app.buttons.len(), buttons, "the lift reaches no window either");
}

#[test]
fn a_pen_stroke_under_way_when_a_switch_starts_ends_for_its_window() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 2);
    let l = srv.last_scene().layers.iter().find(|l| l.surface.protocol_id() == sid(&t[1])).unwrap().dst;
    let (x, y) = ((l.loc.x + 20) as f64, (l.loc.y + 20) as f64);
    stylus(&srv, pen(x, y, true, false, 1));
    stylus(&srv, pen(x, y, true, true, 2));
    c.roundtrip();
    assert_eq!(c.app.buttons.last(), Some(&(BTN_LEFT, true)));
    raised_switch(&srv, 1, 3);
    c.roundtrip();
    assert_eq!(c.app.buttons.last(), Some(&(BTN_LEFT, false)), "the press is let go at the start");
    let n = c.app.buttons.len();
    // the stroke goes on and lifts: taken, and it does not end the switch
    stylus(&srv, pen(x + 30.0, y, true, true, 300));
    stylus(&srv, pen(x + 30.0, y, true, false, 301));
    assert!(state(&srv).is_some());
    tap(&srv, ESC, 302);
    key(&srv, ALT, false, 302);
    c.roundtrip();
    assert_eq!(c.app.buttons.len(), n);
    // the next stroke is the window's again
    render(&srv);
    stylus(&srv, pen(x, y, true, false, 400));
    stylus(&srv, pen(x, y, true, true, 401));
    stylus(&srv, pen(x, y, true, false, 402));
    c.roundtrip();
    assert_eq!(c.app.buttons[n..], [(BTN_LEFT, true), (BTN_LEFT, false)]);
}

#[test]
fn bars_shown_again_during_a_switch_keep_their_pictures_and_bars_follow_the_scene() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let a = map_ssd(&mut c, 0x00102030);
    let b = map_ssd(&mut c, 0x00203040);
    srv.run(|k| {
        k.set_switcher_options(Options { workspaces: true, raise: true, frame: false, ..Default::default() });
        k.activate_workspace(1);
    });
    let other = map_ssd(&mut c, 0x00304050);
    c.roundtrip();
    render(&srv);
    let bars = |srv: &TestServer| -> Vec<(u32, u64)> {
        let s = srv.last_scene();
        let mut v: Vec<(u32, u64)> = s.decos.iter().filter(|d| d.key < 0xFFFF_FF00).map(|d| (d.key, d.img.id)).collect();
        v.sort();
        v
    };
    // other (shown), B, A: B raised shows the first workspace's bars
    let (e, s) = raised_switch(&srv, 1, 1);
    let bid = e[s];
    assert!(srv.last_scene().keep_decos, "a switch keeps bitmaps that leave the scene");
    let first = bars(&srv);
    assert_eq!(first.len(), 4, "A's and B's bars");
    // to the window of the second workspace and back: the same pictures
    tap(&srv, TAB, 300);
    tap(&srv, TAB, 301);
    render(&srv);
    assert_eq!(bars(&srv).len(), 2, "only the second workspace's bar");
    tap(&srv, TAB, 302);
    render(&srv);
    assert_eq!(state(&srv).map(|s| s.0[s.1]), Some(bid));
    assert_eq!(bars(&srv), first, "no bar drawn again");
    // the raised window gone before the switch hears of it: the shown workspace's bars stay
    srv.run(move |k| {
        let i = k.windows.iter().position(|w| w.id == bid).unwrap();
        k.windows[i].mapped = false;
        k.mark_dirty();
        k.render_if_dirty();
        k.windows[i].mapped = true;
    });
    let s = srv.last_scene();
    let ids: Vec<u32> = s.layers.iter().map(|l| l.surface.protocol_id()).collect();
    assert_eq!(ids, [sid(&other)]);
    assert_eq!(bars(&srv).len(), 2, "the shown window keeps its bar");
    tap(&srv, ESC, 400);
    key(&srv, ALT, false, 400);
    render(&srv);
    assert!(!srv.last_scene().keep_decos);
    let _ = (a, b);
}

#[test]
fn a_pen_over_a_tablet_client_leaves_it_when_a_switch_starts_and_is_not_heard_during_it() {
    use wayland_protocols::wp::tablet::zv2::client::zwp_tablet_manager_v2::ZwpTabletManagerV2;
    let srv = TestServer::start();
    let mut c = srv.connect();
    let tm: ZwpTabletManagerV2 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let _ts = tm.get_tablet_seat(&c.seat, &c.qh, ());
    c.roundtrip();
    let (t, _) = windows(&srv, &mut c, 2);
    let l = srv.last_scene().layers.iter().find(|l| l.surface.protocol_id() == sid(&t[1])).unwrap().dst;
    let (x, y) = ((l.loc.x + 20) as f64, (l.loc.y + 20) as f64);
    stylus(&srv, pen(x, y, true, false, 1));
    stylus(&srv, pen(x, y, true, true, 2));
    c.roundtrip();
    assert_eq!(c.app.tablet_events.iter().filter(|e| *e == "down").count(), 1);
    raised_switch(&srv, 1, 3);
    c.roundtrip();
    let ev = c.app.tablet_events.clone();
    let tail: Vec<&str> = ev.iter().map(|e| e.as_str()).filter(|e| ["in", "down", "up", "out"].contains(e)).collect();
    assert_eq!(tail.last(), Some(&"out"), "{ev:?}");
    assert!(tail.ends_with(&["up", "out"]), "lifted, then out of range: {tail:?}");
    let n = c.app.tablet_events.len();
    stylus(&srv, pen(x + 5.0, y, true, true, 300));
    stylus(&srv, pen(x + 5.0, y, true, false, 301));
    stylus(&srv, pen(x + 5.0, y, false, false, 302));
    c.roundtrip();
    assert_eq!(c.app.tablet_events.len(), n, "nothing of the pen during the switch");
    tap(&srv, ESC, 303);
    key(&srv, ALT, false, 303);
    render(&srv);
    stylus(&srv, pen(x, y, true, false, 400));
    c.roundtrip();
    assert_eq!(c.app.tablet_events.get(n).map(|e| e.as_str()), Some("in"), "in range again after the switch");
}

/// Every colour (0xRRGGBB) in the switcher's pictures (the panel and the selected tile).
fn picture_colours(srv: &TestServer) -> std::collections::HashSet<u32> {
    let mut out = std::collections::HashSet::new();
    for d in srv.last_scene().decos.into_iter().filter(|d| d.key == SWITCHER_KEY || d.key == SELECTION_KEY) {
        for p in d.img.pixels.chunks_exact(4) {
            out.insert((p[2] as u32) << 16 | (p[1] as u32) << 8 | p[0] as u32);
        }
    }
    out
}

/// Maps windows of the given colours one after the other (each takes the focus).
fn coloured_windows(srv: &TestServer, c: &mut Client, colours: &[u32]) -> (Vec<Toplevel>, Vec<u32>) {
    let mut ts = Vec::new();
    let mut ids = Vec::new();
    for col in colours {
        ts.push(c.map_toplevel(300, 200, *col));
        ids.push(*stack(srv).last().unwrap());
    }
    c.roundtrip();
    (ts, ids)
}

const PREVIEW_COLOURS: [u32; 3] = [0xC81E64, 0x1EC864, 0x641EC8];

/// Frames until every window picture of the rows in view is made and shown (a frame makes them
/// for a limited time).
fn settle(srv: &TestServer) {
    for _ in 0..20 {
        render(srv);
    }
}

/// Where a 300x200 window's picture point (x, y) (window units) is in its tile of the wide
/// preview grid: the 152x96 box sits 5 units from the tile's top, the 144x96 picture 4 units
/// inside it, at 0.48 of the window's size.
fn in_picture(t: smithay::utils::Rectangle<i32, smithay::utils::Logical>, x: f64, y: f64) -> (i32, i32) {
    (t.loc.x + 12 + (x * 0.48) as i32, t.loc.y + 5 + (y * 0.48) as i32)
}

#[test]
fn previews_show_the_windows_and_a_minimised_one_its_icon() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, ids) = coloured_windows(&srv, &mut c, &PREVIEW_COLOURS);
    t[0].toplevel.set_minimized();
    c.roundtrip();
    render(&srv);
    // entries: the last two in recently-used order, then the minimised first one; the second selected
    let s = alt_tab_shown(&srv, 1).expect("the switcher opens");
    assert_eq!(s.0, vec![ids[2], ids[1], ids[0]]);
    settle(&srv);
    let tiles = query(&srv, |k| k.switcher_tiles());
    assert_eq!(tiles[0].size, (168, 132).into(), "tiles with room for a picture");
    // the picture box (152x96) sits 5 units from the tile's top: its middle shows the window
    let mid = |r: smithay::utils::Rectangle<i32, smithay::utils::Logical>| (r.loc.x + 84, r.loc.y + 53);
    let (x, y) = mid(tiles[0]);
    assert_eq!(panel_px(&srv, SWITCHER_KEY, x, y), PREVIEW_COLOURS[2], "the window in use's picture");
    let (x, y) = mid(tiles[1]);
    assert_eq!(panel_px(&srv, SELECTION_KEY, x, y), PREVIEW_COLOURS[1], "the selected window's picture");
    // the minimised window: its icon (a lettered tile), no picture
    let (x, y) = mid(tiles[2]);
    assert_ne!(panel_px(&srv, SWITCHER_KEY, x, y), PREVIEW_COLOURS[0]);
    assert!(!picture_colours(&srv).contains(&PREVIEW_COLOURS[0]), "nothing of the minimised window's contents");
    // the picture keeps the window's shape (300x200 in a 152x96 box: 144x96), with its app's
    // icon in the picture's bottom-right corner
    // (the picture spans x 12..156, y 5..101 of the tile; the 24-unit chip sits 2 units inside
    // its corner, the 20-unit icon 2 units inside the chip)
    let (tx, ty) = (tiles[0].loc.x, tiles[0].loc.y);
    let d = srv.last_scene().decos.into_iter().find(|d| d.key == SWITCHER_KEY).unwrap();
    let panel_bg = panel_px(&srv, SWITCHER_KEY, d.dst.loc.x + d.dst.size.w / 2, d.dst.loc.y + 2);
    assert_ne!(panel_px(&srv, SWITCHER_KEY, tx + 142, ty + 87), PREVIEW_COLOURS[2], "the corner icon over the picture");
    assert_eq!(panel_px(&srv, SWITCHER_KEY, tx + 130, ty + 87), panel_bg, "on a chip of the panel's colour");
    assert_eq!(panel_px(&srv, SWITCHER_KEY, tx + 155, ty + 100), PREVIEW_COLOURS[2], "the picture's corner outside the chip");
    assert_eq!(panel_px(&srv, SWITCHER_KEY, tx + 100, ty + 90), PREVIEW_COLOURS[2]);
    // moving the selection keeps the pictures taken when the switcher showed
    tap(&srv, TAB, 300);
    render(&srv);
    let (x, y) = mid(tiles[1]);
    assert_eq!(panel_px(&srv, SWITCHER_KEY, x, y), PREVIEW_COLOURS[1]);
    esc_alt_up(&srv, 400);
}

#[test]
fn with_previews_off_or_in_the_list_the_tiles_show_icons() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    coloured_windows(&srv, &mut c, &PREVIEW_COLOURS);
    render(&srv);
    srv.run(|k| k.set_switcher_options(Options { preview: false, ..Default::default() }));
    alt_tab_shown(&srv, 1).expect("the switcher opens");
    assert!(query(&srv, |k| k.switcher_tiles()).iter().all(|t| t.size == (112, 104).into()), "the icon grid's tiles");
    let colours = picture_colours(&srv);
    assert!(PREVIEW_COLOURS.iter().all(|c| !colours.contains(c)), "no window's contents");
    esc_alt_up(&srv, 300);
    srv.run(|k| k.set_switcher_options(Options { list: true, preview: true, ..Default::default() }));
    alt_tab_shown(&srv, 400).expect("the switcher opens");
    assert!(query(&srv, |k| k.switcher_tiles()).iter().all(|t| t.size.h == 40), "the list's rows");
    let colours = picture_colours(&srv);
    assert!(PREVIEW_COLOURS.iter().all(|c| !colours.contains(c)), "no window's contents in the list");
    esc_alt_up(&srv, 700);
}

#[test]
fn a_picture_has_the_windows_subsurfaces_and_not_its_popups() {
    use wayland_protocols::xdg::shell::client::xdg_positioner;
    const MAIN: u32 = 0x2050A0;
    const CHILD: u32 = 0xE0C020;
    const POPUP: u32 = 0x20E0E0;
    let srv = TestServer::start();
    let mut c = srv.connect();
    c.map_toplevel(300, 200, 0x00808080);
    let t = c.map_toplevel(300, 200, MAIN);
    let child = c.compositor.create_surface(&c.qh, ());
    let sub = c.subcompositor.get_subsurface(&child, &t.surface, &c.qh, ());
    sub.set_position(20, 20);
    let b = c.buffer(100, 80, CHILD);
    child.attach(Some(&b), 0, 0);
    child.commit();
    t.surface.commit();
    c.roundtrip();
    let pos = c.wm.create_positioner(&c.qh, ());
    pos.set_size(60, 40);
    pos.set_anchor_rect(150, 100, 1, 1);
    pos.set_anchor(xdg_positioner::Anchor::BottomRight);
    pos.set_gravity(xdg_positioner::Gravity::BottomRight);
    let ps = c.compositor.create_surface(&c.qh, ());
    let pxdg = c.wm.get_xdg_surface(&ps, &c.qh, ());
    let _popup = pxdg.get_popup(Some(&t.xdg), &pos, &c.qh, ());
    ps.commit();
    c.roundtrip();
    pxdg.ack_configure(c.last_configure(&pxdg).unwrap());
    let pb = c.buffer(60, 40, POPUP);
    ps.attach(Some(&pb), 0, 0);
    ps.commit();
    c.roundtrip();
    render(&srv);
    assert_eq!(srv.last_scene().layers.len(), 4, "two windows, the subsurface and the popup");
    let s = alt_tab_shown(&srv, 1).expect("the switcher opens");
    settle(&srv);
    let tiles = query(&srv, |k| k.switcher_tiles());
    assert_eq!(s.1, 1);
    // the window in use is the first entry (drawn in the panel)
    let (x, y) = in_picture(tiles[0], 70.0, 60.0);
    assert_eq!(panel_px(&srv, SWITCHER_KEY, x, y), CHILD, "the subsurface in the picture");
    let (x, y) = in_picture(tiles[0], 200.0, 170.0);
    assert_eq!(panel_px(&srv, SWITCHER_KEY, x, y), MAIN);
    assert!(!picture_colours(&srv).contains(&POPUP), "no popup in the picture");
    esc_alt_up(&srv, 300);
}

#[test]
fn a_client_decorated_window_is_cut_to_its_geometry() {
    const SHADOW: u32 = 0x602030;
    const INSIDE: u32 = 0x30A050;
    let srv = TestServer::start();
    let mut c = srv.connect();
    c.map_toplevel(300, 200, 0x00808080);
    let t = c.map_toplevel(340, 240, SHADOW);
    let (b, map) = c.buffer_mapped(340, 240);
    let p = map.as_ptr() as *mut u32;
    for y in 0..240 {
        for x in 0..340 {
            let inside = (20..320).contains(&x) && (20..220).contains(&y);
            unsafe { *p.add(y * 340 + x) = if inside { INSIDE } else { SHADOW } };
        }
    }
    t.xdg.set_window_geometry(20, 20, 300, 200);
    t.surface.attach(Some(&b), 0, 0);
    t.surface.damage_buffer(0, 0, 340, 240);
    t.surface.commit();
    c.roundtrip();
    render(&srv);
    alt_tab_shown(&srv, 1).expect("the switcher opens");
    settle(&srv);
    let tiles = query(&srv, |k| k.switcher_tiles());
    let colours = picture_colours(&srv);
    assert!(colours.contains(&INSIDE), "the window's inside");
    assert!(!colours.contains(&SHADOW), "nothing of the shadow around its geometry");
    // the picture fills the box as the 300x200 window does
    for (px, py) in [(1.0, 1.0), (150.0, 100.0), (298.0, 198.0)] {
        let (x, y) = in_picture(tiles[0], px, py);
        assert_eq!(panel_px(&srv, SWITCHER_KEY, x, y), INSIDE, "at {px},{py}");
    }
    esc_alt_up(&srv, 300);
}

#[test]
fn a_window_whose_contents_cannot_be_read_shows_its_icon() {
    use wayland_client::protocol::wl_output::Transform;
    const TURNED: u32 = 0xB03070;
    let srv = TestServer::start();
    let mut c = srv.connect();
    c.map_toplevel(300, 200, 0x00808080);
    // a rotated buffer: not read
    let t = c.map_toplevel(200, 300, TURNED);
    t.surface.set_buffer_transform(Transform::_90);
    let b = c.buffer(200, 300, TURNED);
    t.surface.attach(Some(&b), 0, 0);
    t.surface.damage_buffer(0, 0, 200, 300);
    t.surface.commit();
    c.roundtrip();
    render(&srv);
    alt_tab_shown(&srv, 1).expect("the switcher opens");
    settle(&srv);
    assert!(!picture_colours(&srv).contains(&TURNED), "no picture of the rotated window");
    // the other window (selected) has its picture
    assert!(picture_colours(&srv).contains(&0x808080));
    esc_alt_up(&srv, 300);
}

#[test]
fn a_window_on_another_workspace_shows_its_icon_with_all_workspaces_on() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (_, ids) = coloured_windows(&srv, &mut c, &PREVIEW_COLOURS);
    let a = ids[0];
    srv.run(move |k| {
        for w in &mut k.windows {
            if w.id == a {
                w.workspace = 1;
            }
        }
        k.set_switcher_options(Options { workspaces: true, ..Default::default() });
        k.mark_dirty();
        k.render_if_dirty();
    });
    let s = alt_tab_shown(&srv, 1).expect("the switcher opens");
    settle(&srv);
    assert!(s.0.contains(&a), "listed");
    let colours = picture_colours(&srv);
    assert!(!colours.contains(&PREVIEW_COLOURS[0]), "nothing of the other workspace's window");
    assert!(colours.contains(&PREVIEW_COLOURS[1]) && colours.contains(&PREVIEW_COLOURS[2]));
    esc_alt_up(&srv, 300);
}

#[test]
fn a_narrow_screen_at_scale_three_has_the_small_preview_tiles() {
    let srv = TestServer::start();
    srv.run(|k| k.set_scale(3.0));
    let mut c = srv.connect();
    coloured_windows(&srv, &mut c, &PREVIEW_COLOURS[..2]);
    render(&srv);
    alt_tab_shown(&srv, 1).expect("the switcher opens");
    settle(&srv);
    let tiles = query(&srv, |k| k.switcher_tiles());
    assert_eq!(tiles[0].size, (120, 104).into(), "under 600 units: the small tiles");
    // the 104x64 box 6 units from the tile's top (104 - (64 + 6 + 18)) / 2 + ... : its middle
    let (x, y) = (tiles[0].loc.x + 60, tiles[0].loc.y + 8 + 32);
    assert_eq!(panel_px(&srv, SWITCHER_KEY, x, y), PREVIEW_COLOURS[1], "the window in use's picture");
    let (x, y) = (tiles[1].loc.x + 60, tiles[1].loc.y + 8 + 32);
    assert_eq!(panel_px(&srv, SELECTION_KEY, x, y), PREVIEW_COLOURS[0]);
    esc_alt_up(&srv, 300);
}

#[test]
fn fine_detail_shrunk_more_than_twice_is_averaged() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    c.map_toplevel(300, 200, 0x00808080);
    // one-pixel black and white columns: picked one by one, the picture would be all black or white
    let t = c.map_toplevel(300, 200, 0);
    let (b, map) = c.buffer_mapped(300, 200);
    let p = map.as_ptr() as *mut u32;
    for y in 0..200 {
        for x in 0..300 {
            unsafe { *p.add(y * 300 + x) = if x % 2 == 0 { 0xFFFFFF } else { 0 } };
        }
    }
    t.surface.attach(Some(&b), 0, 0);
    t.surface.damage_buffer(0, 0, 300, 200);
    t.surface.commit();
    c.roundtrip();
    render(&srv);
    alt_tab_shown(&srv, 1).expect("the switcher opens");
    settle(&srv);
    let tiles = query(&srv, |k| k.switcher_tiles());
    for i in 0..20 {
        let (x, y) = in_picture(tiles[0], 20.0 + i as f64 * 12.0, 100.0);
        let v = panel_px(&srv, SWITCHER_KEY, x, y);
        assert!(v != 0xFFFFFF && v != 0, "grey, not a picked column: {v:06x} at {x},{y}");
    }
    esc_alt_up(&srv, 300);
}

#[test]
fn the_picture_first_shows_with_the_window_pictures_in_it() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    coloured_windows(&srv, &mut c, &PREVIEW_COLOURS);
    render(&srv);
    key(&srv, ALT, true, 1);
    tap(&srv, TAB, 1);
    // frame by frame from the delay's end: no scene has the panel without the pictures
    srv.run(|k| {
        k.switcher_tick(200);
        k.render_if_dirty();
    });
    for _ in 0..20 {
        if has_panel(&srv) {
            break;
        }
        srv.run(|k| {
            k.mark_dirty();
            k.render_if_dirty();
        });
    }
    assert!(has_panel(&srv));
    let colours = picture_colours(&srv);
    assert!(colours.contains(&PREVIEW_COLOURS[2]) && colours.contains(&PREVIEW_COLOURS[0]), "the first panel already has the pictures");
    esc_alt_up(&srv, 300);
}

#[test]
fn in_the_touch_shell_minimised_apps_show_how_they_looked_undimmed() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    srv.run(|k| k.set_touch(true));
    let (t, ids) = coloured_windows(&srv, &mut c, &PREVIEW_COLOURS[..2]);
    render(&srv);
    // the shell minimises the app in front (Home): its picture is kept as it goes
    let b = ids[1];
    srv.run(move |k| {
        let surf = k.windows.iter().find(|w| w.id == b).unwrap().wl_surface().unwrap();
        k.set_minimized(&surf, true);
        k.mark_dirty();
        k.render_if_dirty();
    });
    let s = alt_tab_shown(&srv, 1).expect("the switcher opens");
    settle(&srv);
    assert!(s.0.contains(&ids[1]));
    let colours = picture_colours(&srv);
    assert!(colours.contains(&PREVIEW_COLOURS[1]), "the minimised app's picture as it last looked");
    // not dimmed: its picture is drawn at full strength
    let tiles = query(&srv, |k| k.switcher_tiles());
    let i = s.0.iter().position(|id| *id == ids[1]).unwrap();
    let key = if i == s.1 { SELECTION_KEY } else { SWITCHER_KEY };
    let (x, y) = in_picture(tiles[i], 100.0, 60.0);
    assert_eq!(panel_px(&srv, key, x, y), PREVIEW_COLOURS[1]);
    esc_alt_up(&srv, 300);
    // gone with the window
    t[1].toplevel.destroy();
    t[1].surface.destroy();
    c.roundtrip();
    let kept = query(&srv, |k| k.switcher_kept_count());
    assert_eq!(kept, 0);
    // and only in the Touch shell: none kept on the desktop
    srv.run(|k| k.set_touch(false));
    let a = ids[0];
    srv.run(move |k| {
        let surf = k.windows.iter().find(|w| w.id == a).unwrap().wl_surface().unwrap();
        k.set_minimized(&surf, true);
    });
    assert_eq!(query(&srv, |k| k.switcher_kept_count()), 0);
}

const ENTER: u32 = 28;

/// Opens the switcher by touch (the quick panel's button) at `time`; true when it opened.
fn open_by_touch(srv: &TestServer, time: u32) -> bool {
    query(srv, move |k| k.switcher_open_by_touch(time))
}
fn finger_tap(srv: &TestServer, id: i32, (x, y): (f64, f64), time: u32) {
    send(srv, InputEvent::Touch { kind: TouchKind::Down, id, x, y, time });
    send(srv, InputEvent::TouchFrame);
    send(srv, InputEvent::Touch { kind: TouchKind::Up, id, x, y, time: time + 10 });
    send(srv, InputEvent::TouchFrame);
}

#[test]
fn opened_by_touch_it_shows_at_once_with_the_first_entry_selected() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, ids) = windows(&srv, &mut c, 3);
    let leaves = c.app.keyboard_leaves;
    assert!(open_by_touch(&srv, 10));
    let (entries, sel, visible) = state(&srv).unwrap();
    assert_eq!(entries, vec![ids[2], ids[1], ids[0]]);
    assert_eq!(sel, 0, "the first entry");
    assert!(visible, "no delay");
    render(&srv);
    assert!(has_panel(&srv), "drawn in the first frame, no tick");
    c.roundtrip();
    assert_eq!(c.app.keyboard_leaves, leaves + 1, "no window has the keyboard during the switch");
    // a second open while one is on changes nothing
    assert!(!open_by_touch(&srv, 20));
    assert_eq!(state(&srv).unwrap().1, 0);
    // the time passing does not end it (no Alt to let go)
    tick(&srv, 5000);
    assert!(state(&srv).is_some_and(|s| s.2 && s.1 == 0));
    tap(&srv, ESC, 5001);
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[2])));
    assert_eq!(last_enter(&c), (vec![], 0));
}

#[test]
fn opened_by_touch_a_tap_on_a_tile_switches_to_it() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, ids) = windows(&srv, &mut c, 3);
    assert!(open_by_touch(&srv, 10));
    render(&srv);
    let touches = c.app.touch.len();
    // entries C, B, A: tap A's tile
    finger_tap(&srv, 1, tile_centre(&srv, 2), 20);
    c.roundtrip();
    assert!(state(&srv).is_none());
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[0])));
    assert_eq!(last_enter(&c), (vec![], 0), "no key held");
    assert_eq!(*stack(&srv).last().unwrap(), ids[0], "raised");
    assert_eq!(c.app.touch.len(), touches, "the tap was the switcher's");
    render(&srv);
    assert!(!has_panel(&srv));
    // the next click is a plain click again
    let n = c.app.buttons.len();
    send(&srv, InputEvent::PointerMotion { x: 545.0, y: 305.0, time: 100 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 101 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 102 });
    c.roundtrip();
    assert_eq!(c.app.buttons[n..], [(BTN_LEFT, true), (BTN_LEFT, false)]);
}

#[test]
fn opened_by_touch_a_tap_outside_back_and_esc_cancel_with_nothing_changed() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 3);
    t[0].toplevel.set_minimized();
    c.roundtrip();
    let snap = snapshot(&srv);
    let touches = c.app.touch.len();
    // a tap outside the panel (inside window A's place)
    assert!(open_by_touch(&srv, 10));
    render(&srv);
    finger_tap(&srv, 1, (545.0, 305.0), 20);
    c.roundtrip();
    assert!(state(&srv).is_none(), "cancelled");
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[2])));
    assert_eq!(snapshot(&srv), snap);
    assert_eq!(c.app.touch.len(), touches, "no touch for any window");
    // Android's Back
    assert!(open_by_touch(&srv, 100));
    send(&srv, InputEvent::Back { time: 101 });
    c.roundtrip();
    assert!(state(&srv).is_none());
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[2])));
    assert_eq!(snapshot(&srv), snap);
    // Esc, after moving the selection
    assert!(open_by_touch(&srv, 200));
    tap(&srv, TAB, 201);
    assert_eq!(state(&srv).unwrap().1, 1);
    tap(&srv, ESC, 202);
    c.roundtrip();
    assert!(state(&srv).is_none());
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[2])));
    assert_eq!(last_enter(&c), (vec![], 0));
    assert_eq!(snapshot(&srv), snap);
    assert!(!c.app.keys.iter().any(|(k, _)| *k == 158), "no Back for the window: {:?}", c.app.keys);
    no_switch_keys(&c);
    // losing Android's focus and app-window mode cancel too
    assert!(open_by_touch(&srv, 300));
    send(&srv, InputEvent::FocusLost { time: 301 });
    assert!(state(&srv).is_none());
    assert!(open_by_touch(&srv, 400));
    srv.run(|k| k.set_per_app(true));
    c.roundtrip();
    assert!(state(&srv).is_none());
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[2])));
}

#[test]
fn opened_by_touch_alt_pressed_and_let_go_does_not_pick() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 3);
    assert!(open_by_touch(&srv, 10));
    key(&srv, ALT, true, 11);
    key(&srv, ALT, false, 12);
    assert!(state(&srv).is_some_and(|s| s.1 == 0), "still open, the selection where it was");
    // Alt+Tab moves it on, letting go of Alt still does not pick
    key(&srv, ALT, true, 20);
    tap(&srv, TAB, 21);
    key(&srv, ALT, false, 22);
    assert_eq!(state(&srv).unwrap().1, 1);
    // nor does any other key's release
    tap(&srv, RIGHT, 30);
    assert_eq!(state(&srv).unwrap().1, 2);
    tap(&srv, LEFT, 31);
    assert_eq!(state(&srv).unwrap().1, 1);
    tap(&srv, ESC, 40);
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[2])), "nothing was picked");
    no_switch_keys(&c);
}

#[test]
fn opened_by_touch_enter_picks_the_selected_window() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, _) = windows(&srv, &mut c, 3);
    assert!(open_by_touch(&srv, 10));
    tap(&srv, TAB, 11);
    tap(&srv, TAB, 12);
    let n = c.app.keys.len();
    key(&srv, ENTER, true, 13);
    assert!(state(&srv).is_none(), "picked on the press");
    key(&srv, ENTER, false, 14);
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[0])));
    assert_eq!(last_enter(&c), (vec![], 0), "Enter is not held for the window");
    assert!(!c.app.keys[n..].iter().any(|(k, _)| *k == ENTER), "Enter's release was the switcher's: {:?}", c.app.keys);
    // Enter during an Alt+Tab switch is not a pick (letting go of Alt is)
    key(&srv, ALT, true, 20);
    tap(&srv, TAB, 21);
    tap(&srv, ENTER, 22);
    assert!(state(&srv).is_some());
    key(&srv, ALT, false, 23);
    assert!(state(&srv).is_none());
}

#[test]
fn opened_by_touch_with_nothing_to_list_or_where_alt_tab_does_not_switch_nothing_opens() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    assert!(!open_by_touch(&srv, 10), "no window");
    assert!(state(&srv).is_none());
    render(&srv);
    assert!(!has_panel(&srv));
    let (t, _) = windows(&srv, &mut c, 2);
    srv.run(|k| k.set_per_app(true));
    assert!(!open_by_touch(&srv, 20), "app-window mode");
    srv.run(|k| {
        k.set_per_app(false);
        k.set_nested(true);
    });
    assert!(!open_by_touch(&srv, 30), "a nested desktop");
    srv.run(|k| k.set_nested(false));
    render(&srv);
    assert!(!has_panel(&srv));
    c.roundtrip();
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[1])), "the focus stayed");
    assert!(open_by_touch(&srv, 40));
    tap(&srv, ESC, 41);
}

#[test]
fn opened_by_touch_in_the_touch_shell_from_home_lists_the_minimised_apps() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let (t, ids) = windows(&srv, &mut c, 2);
    srv.run(|k| k.set_touch(true));
    // Home: every app minimised, none focused
    for w in &t {
        w.toplevel.set_minimized();
    }
    c.roundtrip();
    assert!(open_by_touch(&srv, 10));
    let (entries, sel, visible) = state(&srv).unwrap();
    assert_eq!(entries, vec![ids[1], ids[0]]);
    assert!(visible && sel == 0);
    render(&srv);
    assert!(has_panel(&srv));
    assert!(frame_decos(&srv).is_empty(), "no outline in the Touch shell");
    finger_tap(&srv, 1, tile_centre(&srv, 1), 20);
    c.roundtrip();
    assert!(state(&srv).is_none());
    assert_eq!(c.app.keyboard_enter.last(), Some(&sid(&t[0])));
    assert!(!snapshot(&srv).0.iter().find(|w| w.0 == ids[0]).unwrap().1, "un-minimised");
}
