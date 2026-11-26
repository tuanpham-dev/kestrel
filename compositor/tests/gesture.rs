//! Host tests of the gesture recogniser: the touch tables
//! ("One finger in direct touch", "Two fingers with Kestrel's gestures") row by row.

use kestrel_compositor::gesture::{Action, Action as A, Handling, Handling as H, Recognizer, THREE_HOLD_MS, THREE_WINDOW_MS};
use kestrel_compositor::input::TouchKind as K;

/// A recogniser with a clock; every call feeds the actions it returns into `log`.
struct Rig {
    r: Recognizer,
    h: Handling,
    log: Vec<(u32, Action)>,
}

impl Rig {
    fn new(h: Handling) -> Rig {
        Rig { r: Recognizer::new(), h, log: Vec::new() }
    }
    fn put(&mut self, t: u32, v: Vec<Action>) -> Vec<Action> {
        self.log.extend(v.iter().map(|a| (t, *a)));
        v
    }
    fn ev(&mut self, k: K, id: i32, x: f64, y: f64, t: u32) -> Vec<Action> {
        let h = self.h;
        let v = self.r.touch(k, id, (x, y), t, move || h);
        self.put(t, v)
    }
    fn down(&mut self, id: i32, x: f64, y: f64, t: u32) -> Vec<Action> {
        self.ev(K::Down, id, x, y, t)
    }
    fn mv(&mut self, id: i32, x: f64, y: f64, t: u32) -> Vec<Action> {
        self.ev(K::Motion, id, x, y, t)
    }
    fn up(&mut self, id: i32, x: f64, y: f64, t: u32) -> Vec<Action> {
        self.ev(K::Up, id, x, y, t)
    }
    fn cancel(&mut self, t: u32) -> Vec<Action> {
        self.ev(K::Cancel, 0, 0.0, 0.0, t)
    }
    fn poll(&mut self, t: u32) -> Vec<Action> {
        let v = self.r.poll(t);
        self.put(t, v)
    }
    fn all(&self) -> Vec<Action> {
        self.log.iter().map(|(_, a)| *a).collect()
    }
    fn count(&self, f: impl Fn(&Action) -> bool) -> usize {
        self.log.iter().filter(|(_, a)| f(a)).count()
    }
}

/// One Android input frame of two fingers (ids 1 and 2): both report at `t`.
fn frame(r: &mut Rig, t: u32, a: (f64, f64), b: (f64, f64)) -> Vec<Action> {
    let mut v = r.mv(1, a.0, a.1, t);
    v.extend(r.mv(2, b.0, b.1, t));
    v
}

fn is_touch(a: &Action) -> bool {
    matches!(a, A::Touch { .. })
}
fn is_scroll(a: &Action) -> bool {
    matches!(a, A::Scroll { .. })
}
fn is_zoom(a: &Action) -> bool {
    matches!(a, A::Zoom { .. })
}
fn touches(v: &[Action]) -> Vec<(K, i32, (f64, f64), u32)> {
    v.iter()
        .filter_map(|a| match a {
            A::Touch { kind, id, at, time } => Some((*kind, *id, *at, *time)),
            _ => None,
        })
        .collect()
}
/// Nothing but touch actions and frames.
fn nothing_else_than_touch(v: &[Action]) -> bool {
    v.iter().all(|a| matches!(a, A::Touch { .. }))
}

const ALL: [Handling; 6] = [H::Kestrel, H::Own, H::Plain, H::Skip, H::Pointer, H::Header];

// ---- one finger, table rows ----

/// Row 1: down, up before 250 ms, still: a click, in every handling.
#[test]
fn quick_tap_clicks_in_every_handling() {
    for h in ALL {
        let mut r = Rig::new(h);
        assert!(r.down(1, 100.0, 100.0, 1000).is_empty(), "{h:?}: touch held back");
        let v = r.up(1, 101.0, 100.0, 1100);
        assert_eq!(v[0], A::Click { at: (100.0, 100.0), double_at: None }, "{h:?}");
        assert!(r.all().iter().all(|a| !is_touch(a) && !matches!(a, A::Ring { .. })), "{h:?}");
        assert_eq!(r.r.deadline(), None);
    }
}

/// Row 1, second part: a second quick tap is a double click, where the first one was.
#[test]
fn double_tap_pairs_at_first_position() {
    for h in ALL {
        let mut r = Rig::new(h);
        r.down(1, 100.0, 100.0, 1000);
        r.up(1, 100.0, 100.0, 1050);
        r.down(2, 110.0, 108.0, 1250);
        let v = r.up(2, 110.0, 108.0, 1300);
        assert_eq!(v[0], A::Click { at: (110.0, 108.0), double_at: Some((100.0, 100.0)) }, "{h:?}");
        // the pairing is used up: a third tap is a fresh single click
        r.down(3, 110.0, 108.0, 1400);
        let v = r.up(3, 110.0, 108.0, 1450);
        assert_eq!(v[0], A::Click { at: (110.0, 108.0), double_at: None }, "{h:?}");
    }
}

#[test]
fn taps_too_late_or_too_far_do_not_pair() {
    let mut r = Rig::new(H::Kestrel);
    r.down(1, 100.0, 100.0, 1000);
    r.up(1, 100.0, 100.0, 1050);
    r.down(2, 100.0, 100.0, 1400); // 350 ms after the first lift
    let v = r.up(2, 100.0, 100.0, 1450);
    assert_eq!(v[0], A::Click { at: (100.0, 100.0), double_at: None });
    r.down(3, 200.0, 100.0, 1500); // 100 px away
    let v = r.up(3, 200.0, 100.0, 1550);
    assert_eq!(v[0], A::Click { at: (200.0, 100.0), double_at: None });
}

/// Row 2: down, moves before 250 ms: the touch goes from where and when it began.
#[test]
fn move_before_250_is_touch_from_the_press() {
    for h in [H::Kestrel, H::Own, H::Plain, H::Skip] {
        let mut r = Rig::new(h);
        assert!(r.down(1, 100.0, 100.0, 1000).is_empty());
        assert!(r.mv(1, 104.0, 100.0, 1020).is_empty(), "{h:?}: inside the slop");
        let v = r.mv(1, 120.0, 100.0, 1050);
        assert!(nothing_else_than_touch(&v), "{h:?} {v:?}");
        assert_eq!(
            touches(&v),
            vec![(K::Down, 1, (100.0, 100.0), 1000), (K::Motion, 1, (120.0, 100.0), 1050)],
            "{h:?}"
        );
        let v = r.mv(1, 130.0, 100.0, 1060);
        assert_eq!(touches(&v), vec![(K::Motion, 1, (130.0, 100.0), 1060)]);
        let v = r.up(1, 130.0, 100.0, 1100);
        assert_eq!(touches(&v), vec![(K::Up, 1, (130.0, 100.0), 1100)]);
        assert_eq!(r.count(|a| matches!(a, A::Click { .. } | A::Ring { .. })), 0, "{h:?}");
        assert_eq!(r.r.deadline(), None);
    }
}

#[test]
fn slop_is_settable() {
    let mut r = Rig::new(H::Own);
    r.r.set_slop(20.0);
    r.down(1, 0.0, 0.0, 0);
    assert!(r.mv(1, 15.0, 0.0, 10).is_empty());
    assert!(!r.mv(1, 25.0, 0.0, 20).is_empty());
}

/// Row 3: still for 250 ms: the ring appears and fills (Kestrel, Own, Pointer); Plain and Skip
/// hand the touch to the app.
#[test]
fn still_for_250_shows_the_ring() {
    for h in [H::Kestrel, H::Own, H::Pointer] {
        let mut r = Rig::new(h);
        r.down(1, 50.0, 60.0, 1000);
        assert_eq!(r.r.deadline(), Some(1250));
        assert!(r.poll(1249).is_empty());
        let v = r.poll(1250);
        assert_eq!(v, vec![A::Ring { at: (50.0, 60.0), start_ms: 1250, full_ms: 1600 }], "{h:?}");
        assert_eq!(r.r.deadline(), Some(1600));
        assert!(r.all().iter().all(|a| !is_touch(a)), "{h:?}: the touch is still held back");
    }
    for h in [H::Plain, H::Skip] {
        let mut r = Rig::new(h);
        r.down(1, 50.0, 60.0, 1000);
        let v = r.poll(1250);
        assert_eq!(touches(&v), vec![(K::Down, 1, (50.0, 60.0), 1000)], "{h:?}");
        assert_eq!(r.count(|a| matches!(a, A::Ring { .. })), 0);
        // today's tap behaviour: the rest of the touch goes on as it is
        let v = r.mv(1, 80.0, 60.0, 1300);
        assert_eq!(touches(&v), vec![(K::Motion, 1, (80.0, 60.0), 1300)]);
        let v = r.up(1, 80.0, 60.0, 1400);
        assert_eq!(touches(&v), vec![(K::Up, 1, (80.0, 60.0), 1400)]);
        assert_eq!(r.count(|a| matches!(a, A::Click { .. } | A::RightClick { .. })), 0);
    }
}

/// Row 4: ring showing, finger lifts: a single click at the press position.
#[test]
fn lift_with_ring_showing_clicks_once() {
    for h in [H::Kestrel, H::Own, H::Pointer] {
        let mut r = Rig::new(h);
        r.down(1, 50.0, 60.0, 1000);
        r.poll(1250);
        let v = r.up(1, 52.0, 61.0, 1400);
        assert_eq!(v[0], A::RingOff);
        assert_eq!(v[1], A::Click { at: (50.0, 60.0), double_at: None }, "{h:?}");
        assert_eq!(r.count(|a| matches!(a, A::Click { .. })), 1);
        assert_eq!(r.count(is_touch), 0);
    }
}

/// A lift at 400 ms with no poll in between still gets its ring first, then the click.
#[test]
fn late_event_runs_the_deadlines_first() {
    let mut r = Rig::new(H::Kestrel);
    r.down(1, 50.0, 60.0, 1000);
    let v = r.up(1, 50.0, 60.0, 1400);
    assert!(matches!(v[0], A::Ring { .. }));
    assert_eq!(v[1], A::RingOff);
    assert!(matches!(v[2], A::Click { .. }));
}

/// Row 5, Kestrel: ring showing, finger moves: tick, a mouse drag from the press position.
#[test]
fn held_drag_kestrel() {
    let mut r = Rig::new(H::Kestrel);
    r.down(1, 50.0, 60.0, 1000);
    r.poll(1250);
    r.mv(1, 52.0, 60.0, 1300); // inside the slop: nothing
    let v = r.mv(1, 80.0, 70.0, 1350);
    assert_eq!(
        v,
        vec![A::RingOff, A::Tick, A::DragStart { at: (50.0, 60.0) }, A::DragMove { at: (80.0, 70.0) }]
    );
    assert_eq!(r.mv(1, 90.0, 70.0, 1360), vec![A::DragMove { at: (90.0, 70.0) }]);
    let v = r.up(1, 90.0, 70.0, 1400);
    assert_eq!(v[0], A::DragEnd);
    assert_eq!(r.count(is_touch), 0);
    assert_eq!(r.count(|a| matches!(a, A::RightClick { .. })), 0);
    assert_eq!(r.r.deadline(), None);
}

/// Row 5, Own: the touch from the press position and time, no tick.
#[test]
fn hold_then_move_own_is_touch_from_the_press() {
    let mut r = Rig::new(H::Own);
    r.down(1, 50.0, 60.0, 1000);
    r.poll(1250);
    let v = r.mv(1, 80.0, 70.0, 1350);
    assert_eq!(v[0], A::RingOff);
    assert_eq!(
        touches(&v),
        vec![(K::Down, 1, (50.0, 60.0), 1000), (K::Motion, 1, (80.0, 70.0), 1350)]
    );
    assert!(!v.contains(&A::Tick));
    let v = r.up(1, 80.0, 70.0, 1400);
    assert_eq!(touches(&v), vec![(K::Up, 1, (80.0, 70.0), 1400)]);
    assert_eq!(r.count(|a| matches!(a, A::DragStart { .. })), 0);
}

/// Row 6: still until 600 ms: tick, right-click at the press position, lift ignored.
#[test]
fn hold_to_600_right_clicks() {
    for h in [H::Kestrel, H::Own, H::Pointer] {
        let mut r = Rig::new(h);
        r.down(1, 50.0, 60.0, 1000);
        r.poll(1250);
        assert!(r.poll(1599).is_empty());
        let v = r.poll(1600);
        assert_eq!(v[..3], [A::RingOff, A::Tick, A::RightClick { at: (50.0, 60.0) }], "{h:?}");
        assert_eq!(r.r.deadline(), None);
        // the finger may move and lift: nothing more
        let before = r.all().len();
        r.mv(1, 120.0, 60.0, 1700);
        r.up(1, 120.0, 60.0, 1800);
        assert_eq!(r.all().len(), before, "{h:?}");
        assert_eq!(r.count(|a| matches!(a, A::RightClick { .. })), 1);
        assert_eq!(r.count(is_touch), 0);
        // and the recogniser is ready for the next gesture
        r.down(1, 10.0, 10.0, 2000);
        let v = r.up(1, 10.0, 10.0, 2050);
        assert!(matches!(v[0], A::Click { .. }));
    }
}

/// Plain: the app's own long press; nothing of ours at 600 ms.
#[test]
fn plain_has_no_ring_or_right_click() {
    let mut r = Rig::new(H::Plain);
    r.down(1, 50.0, 60.0, 1000);
    r.poll(1250);
    r.poll(1700);
    assert_eq!(r.count(|a| matches!(a, A::Ring { .. } | A::RightClick { .. } | A::Tick)), 0);
    assert_eq!(r.r.deadline(), None);
}

/// Row 7, Own, Plain and Skip: a second finger passes both as touch, the held first one released. (Own and Skip: a second finger
/// that lands after `THREE_WINDOW_MS` cannot start three fingers, so nothing is held back.)
#[test]
fn second_finger_passes_as_touch_in_own_and_plain() {
    for h in [H::Own, H::Plain, H::Skip] {
        let mut r = Rig::new(h);
        r.down(1, 50.0, 60.0, 1000);
        if h == H::Own {
            r.poll(1250);
        }
        let v = r.down(2, 150.0, 60.0, 1310);
        assert_eq!(
            touches(&v),
            vec![(K::Down, 1, (50.0, 60.0), 1000), (K::Down, 2, (150.0, 60.0), 1310)],
            "{h:?}"
        );
        if h == H::Own {
            assert_eq!(v[0], A::RingOff);
        }
        let v = r.mv(2, 160.0, 60.0, 1320);
        assert_eq!(touches(&v), vec![(K::Motion, 2, (160.0, 60.0), 1320)]);
        let v = r.down(3, 10.0, 10.0, 1330);
        assert_eq!(touches(&v), vec![(K::Down, 3, (10.0, 10.0), 1330)]);
        r.up(3, 10.0, 10.0, 1340);
        r.up(2, 160.0, 60.0, 1350);
        let v = r.up(1, 50.0, 60.0, 1360);
        assert_eq!(touches(&v), vec![(K::Up, 1, (50.0, 60.0), 1360)]);
        assert_eq!(r.count(|a| matches!(a, A::Click { .. } | A::Scroll { .. } | A::Zoom { .. })), 0);
    }
}

/// Three fingers that land together in an `Own` app (Thunar: a press selects a file) must not reach the app
/// as a press before the app side has taken them over, so the downs of the first two wait `THREE_HOLD_MS`.
#[test]
fn own_holds_back_the_downs_of_fingers_that_may_be_three() {
  for h in [H::Own, H::Skip] {
    let mut r = Rig::new(h);
    assert!(r.down(1, 50.0, 60.0, 1000).is_empty());
    assert!(r.down(2, 150.0, 60.0, 1030).is_empty(), "held, not passed");
    assert!(r.down(3, 250.0, 60.0, 1050).is_empty());
    assert_eq!(r.r.deadline(), Some(1000 + THREE_HOLD_MS), "from the first finger");
    // the takeover (the app side's cancel) lands inside the hold-back: the app never heard of the fingers
    let v = r.cancel(1070);
    assert!(touches(&v).is_empty(), "{v:?}");
    assert_eq!(r.count(is_touch), 0);
    assert!(r.up(1, 50.0, 60.0, 1700).is_empty() && r.up(2, 150.0, 60.0, 1700).is_empty() && r.up(3, 250.0, 60.0, 1700).is_empty());
    assert_eq!(r.count(|a| matches!(a, A::Click { .. })), 0);
    assert_eq!(r.r.deadline(), None);
  }
}

/// Without a takeover (the three-finger gestures are off) the held-back fingers go on as touch, from where and when
/// they landed; the cost is the wait until `THREE_HOLD_MS` after the first one.
#[test]
fn own_releases_the_held_back_downs_after_the_hold_back() {
    let mut r = Rig::new(H::Own);
    r.down(1, 50.0, 60.0, 1000);
    r.down(2, 150.0, 60.0, 1030);
    r.down(3, 250.0, 60.0, 1050);
    assert!(r.poll(1000 + THREE_HOLD_MS - 1).is_empty());
    let v = r.poll(1000 + THREE_HOLD_MS);
    assert_eq!(
        touches(&v),
        vec![(K::Down, 1, (50.0, 60.0), 1000), (K::Down, 2, (150.0, 60.0), 1030), (K::Down, 3, (250.0, 60.0), 1050)]
    );
    let v = r.mv(2, 160.0, 60.0, 1200);
    assert_eq!(touches(&v), vec![(K::Motion, 2, (160.0, 60.0), 1200)]);
    assert_eq!(r.r.deadline(), None);
}

/// A finger that moves (a two-finger touch gesture, a pinch) or lifts ends the hold-back at once.
#[test]
fn own_hold_back_ends_with_a_move_or_a_lift() {
    let mut r = Rig::new(H::Own);
    r.down(1, 50.0, 60.0, 1000);
    r.down(2, 150.0, 60.0, 1030);
    assert!(r.mv(2, 152.0, 60.0, 1040).is_empty(), "under the slop");
    let v = r.mv(2, 170.0, 60.0, 1050);
    assert_eq!(touches(&v), vec![(K::Down, 1, (50.0, 60.0), 1000), (K::Down, 2, (150.0, 60.0), 1030), (K::Motion, 2, (170.0, 60.0), 1050)]);

    let mut r = Rig::new(H::Own);
    r.down(1, 50.0, 60.0, 1000);
    r.down(2, 150.0, 60.0, 1030);
    let v = r.up(2, 150.0, 60.0, 1060);
    assert_eq!(touches(&v), vec![(K::Down, 1, (50.0, 60.0), 1000), (K::Down, 2, (150.0, 60.0), 1030), (K::Up, 2, (150.0, 60.0), 1060)]);
}

/// Skip behaves like Plain: no ring, touches pass at 250 ms, taps click.
#[test]
fn skip_never_shows_the_ring() {
    let mut r = Rig::new(H::Skip);
    r.down(1, 5.0, 5.0, 0);
    r.poll(300);
    r.poll(900);
    assert_eq!(r.count(|a| matches!(a, A::Ring { .. } | A::RightClick { .. })), 0);
}

/// Kestrel with the touch already forwarded (moved before 250 ms): a second finger is ignored.
#[test]
fn kestrel_forwarded_touch_ignores_a_second_finger() {
    let mut r = Rig::new(H::Kestrel);
    r.down(1, 0.0, 0.0, 0);
    r.mv(1, 30.0, 0.0, 50);
    let before = r.all().len();
    r.down(2, 100.0, 0.0, 150);
    r.mv(2, 120.0, 0.0, 160);
    r.up(2, 120.0, 0.0, 170);
    assert_eq!(r.all().len(), before);
    let v = r.up(1, 30.0, 0.0, 180);
    assert_eq!(touches(&v), vec![(K::Up, 1, (30.0, 0.0), 180)]);
}

// ---- Handling::Pointer ----

#[test]
fn pointer_tap_is_a_click_and_two_taps_pair() {
    let mut r = Rig::new(H::Pointer);
    r.down(1, 100.0, 100.0, 1000);
    let v = r.up(1, 100.0, 100.0, 1050);
    assert_eq!(v[0], A::Click { at: (100.0, 100.0), double_at: None });
    r.down(1, 104.0, 100.0, 1200);
    let v = r.up(1, 104.0, 100.0, 1250);
    assert_eq!(v[0], A::Click { at: (104.0, 100.0), double_at: Some((100.0, 100.0)) });
    assert_eq!(r.count(is_touch), 0);
}

#[test]
fn pointer_move_at_100ms_drags_from_the_press_position() {
    let mut r = Rig::new(H::Pointer);
    r.down(1, 100.0, 100.0, 1000);
    let v = r.mv(1, 130.0, 100.0, 1100);
    assert_eq!(v, vec![A::DragStart { at: (100.0, 100.0) }, A::DragMove { at: (130.0, 100.0) }]);
    assert_eq!(r.mv(1, 140.0, 100.0, 1110), vec![A::DragMove { at: (140.0, 100.0) }]);
    let v = r.up(1, 140.0, 100.0, 1200);
    assert_eq!(v[0], A::DragEnd);
    assert_eq!(r.count(|a| matches!(a, A::Ring { .. })), 0);
    assert_eq!(r.r.deadline(), None);
}

#[test]
fn pointer_hold_rings_then_right_clicks() {
    let mut r = Rig::new(H::Pointer);
    r.down(1, 100.0, 100.0, 1000);
    assert!(matches!(r.poll(1250)[0], A::Ring { .. }));
    let v = r.poll(1600);
    assert!(v.contains(&A::RightClick { at: (100.0, 100.0) }));
    assert_eq!(r.count(|a| matches!(a, A::RightClick { .. })), 1);
}

#[test]
fn pointer_second_finger_at_300ms_cancels_for_good() {
    let mut r = Rig::new(H::Pointer);
    r.down(1, 100.0, 100.0, 1000);
    r.poll(1250);
    let v = r.down(2, 200.0, 100.0, 1300);
    assert_eq!(v, vec![A::RingOff]);
    assert_eq!(r.r.deadline(), None);
    assert!(r.poll(1700).is_empty());
    assert!(r.mv(1, 140.0, 100.0, 1750).is_empty());
    assert!(r.up(2, 200.0, 100.0, 1800).is_empty());
    assert!(r.up(1, 140.0, 100.0, 1850).is_empty());
    assert_eq!(r.count(|a| matches!(a, A::RightClick { .. } | A::Click { .. } | A::DragStart { .. })), 0);
}

#[test]
fn pointer_second_finger_during_drag_releases_the_button() {
    let mut r = Rig::new(H::Pointer);
    r.down(1, 100.0, 100.0, 1000);
    r.mv(1, 130.0, 100.0, 1100);
    let v = r.down(2, 200.0, 100.0, 1150);
    assert_eq!(v[0], A::DragEnd);
    assert!(r.mv(1, 150.0, 100.0, 1200).is_empty());
    assert!(r.up(1, 150.0, 100.0, 1250).is_empty());
}

/// On a header (nested GNOME) one finger is the mouse, but a second one makes two fingers, where
/// `Pointer` (the viewer, which takes no touch) goes dead.
#[test]
fn header_second_finger_makes_two_fingers() {
    let mut r = Rig::new(H::Header);
    r.down(1, 100.0, 20.0, 1000);
    r.down(2, 190.0, 20.0, 1010);
    let mut v = r.mv(1, 100.0, 60.0, 1120);
    v.extend(r.mv(2, 190.0, 60.0, 1121));
    v.extend(r.mv(1, 100.0, 100.0, 1140));
    assert!(v.iter().any(is_scroll), "{v:?}");
    assert_eq!(r.count(|a| matches!(a, A::DragStart { .. })), 0);
    // a single finger still drags as the mouse
    let mut r = Rig::new(H::Header);
    r.down(1, 100.0, 20.0, 1000);
    let v = r.mv(1, 130.0, 20.0, 1100);
    assert_eq!(v, vec![A::DragStart { at: (100.0, 20.0) }, A::DragMove { at: (130.0, 20.0) }]);
}

/// A third finger 40 ms before the hold-back ends (a late event under load) still finds the downs held.
#[test]
fn hold_back_has_margin_after_the_third_finger_window() {
    assert!(THREE_HOLD_MS >= THREE_WINDOW_MS + 60);
    let mut r = Rig::new(H::Own);
    r.down(1, 50.0, 60.0, 1000);
    r.down(2, 150.0, 60.0, 1030);
    assert!(r.down(3, 250.0, 60.0, 1295).is_empty());
    assert!(r.poll(1000 + THREE_WINDOW_MS + 50).is_empty(), "still held 50 ms after the window");
    assert!(touches(&r.cancel(1000 + THREE_WINDOW_MS + 50)).is_empty());
    assert_eq!(r.count(is_touch), 0);
}

// ---- only the clock ----

#[test]
fn a_still_finger_needs_only_the_clock() {
    let mut r = Rig::new(H::Kestrel);
    r.down(1, 10.0, 10.0, 5000);
    assert_eq!(r.r.deadline(), Some(5250));
    assert_eq!(r.poll(5250).len(), 1);
    assert_eq!(r.r.deadline(), Some(5600));
    assert!(r.poll(5400).is_empty());
    assert_eq!(r.r.deadline(), Some(5600));
    let v = r.poll(5600);
    assert!(v.contains(&A::RightClick { at: (10.0, 10.0) }));
    assert_eq!(r.r.deadline(), None);
}

#[test]
fn the_clock_wraps() {
    let t = u32::MAX - 100;
    let mut r = Rig::new(H::Kestrel);
    r.down(1, 10.0, 10.0, t);
    assert_eq!(r.r.deadline(), Some(t.wrapping_add(250)));
    assert!(r.poll(t.wrapping_add(249)).is_empty());
    assert!(matches!(r.poll(t.wrapping_add(250))[0], A::Ring { .. }));
    assert!(r.poll(t.wrapping_add(600)).contains(&A::RightClick { at: (10.0, 10.0) }));
}

#[test]
fn handling_is_asked_once_per_gesture() {
    let mut r = Recognizer::new();
    let mut asked = 0;
    r.touch(K::Down, 1, (0.0, 0.0), 0, || {
        asked += 1;
        H::Kestrel
    });
    r.touch(K::Down, 2, (50.0, 0.0), 10, || panic!("asked for the second finger"));
    assert_eq!(asked, 1);
}

// ---- two fingers, Kestrel ----

fn two_down(r: &mut Rig, t: u32) {
    r.down(1, 100.0, 200.0, t);
    r.down(2, 200.0, 200.0, t + 10);
}

/// Nothing is emitted in the first 100 ms after the second finger, however fast they move.
#[test]
fn two_fingers_send_nothing_for_100ms() {
    let mut r = Rig::new(H::Kestrel);
    two_down(&mut r, 1000);
    let t2 = 1010;
    let mut out = Vec::new();
    for (i, dt) in [20u32, 40, 60, 80, 99].into_iter().enumerate() {
        let d = 30.0 * (i as f64 + 1.0);
        out.extend(r.mv(1, 100.0, 200.0 - d, t2 + dt));
        out.extend(r.mv(2, 200.0, 200.0 - d, t2 + dt));
    }
    assert!(out.is_empty(), "{out:?}");
    assert_eq!(r.r.deadline(), Some(t2 + 100), "the kind is fixed, the output is due");
    // the clock alone releases what the hold-back kept: the whole travel so far
    let v = r.poll(t2 + 100);
    assert_eq!(v, vec![A::Scroll { at: (150.0, 50.0), dx: 0.0, dy: -150.0 }]);
    assert_eq!(r.r.deadline(), None);
}

/// A cancel at 60 ms leaves nothing sent and no stuck Ctrl.
#[test]
fn cancel_at_60ms_sends_nothing() {
    let mut r = Rig::new(H::Kestrel);
    two_down(&mut r, 1000);
    r.mv(1, 100.0, 150.0, 1050);
    r.mv(2, 200.0, 150.0, 1050);
    assert!(r.cancel(1070).is_empty());
    assert!(r.all().is_empty());
    assert_eq!(r.r.deadline(), None);
    assert!(r.poll(1200).is_empty());
}

/// Third fingers at 30 / 60 / 120 ms: the recogniser's part is that nothing came out in the first
/// 100 ms, that the third finger changes nothing, and that after 100 ms the scroll runs.
#[test]
fn late_third_finger_cases() {
    for third_at in [30u32, 60, 120] {
        let mut r = Rig::new(H::Kestrel);
        two_down(&mut r, 1000);
        let t2 = 1010;
        let mut early = 0;
        for k in 1..=10u32 {
            let t = t2 + k * 10;
            let d = 8.0 * k as f64;
            let mut v = r.mv(1, 100.0, 200.0 - d, t);
            v.extend(r.mv(2, 200.0, 200.0 - d, t));
            if k * 10 < 100 {
                early += v.len();
            }
            if k * 10 == third_at.min(100) / 10 * 10 && third_at < 100 || (third_at == 120 && k == 10) {
                v.extend(r.down(3, 300.0, 200.0, t));
            }
        }
        assert_eq!(early, 0, "third at {third_at}");
        // the third finger came and the first output did not change: it is ignored
        let scrolls = r.count(is_scroll);
        assert!(scrolls >= 1, "third at {third_at}: scroll runs after 100 ms");
        let before = r.all().len();
        r.mv(3, 310.0, 200.0, t2 + 130);
        r.up(3, 310.0, 200.0, t2 + 140);
        assert_eq!(r.all().len(), before, "the third finger is ignored");
    }
}

/// A third finger after 300 ms changes nothing.
#[test]
fn third_finger_after_300ms_changes_nothing() {
    let mut r = Rig::new(H::Kestrel);
    two_down(&mut r, 1000);
    for k in 1..=40u32 {
        r.mv(1, 100.0, 200.0 - 5.0 * k as f64, 1010 + 10 * k);
        r.mv(2, 200.0, 200.0 - 5.0 * k as f64, 1010 + 10 * k);
    }
    let n = r.count(is_scroll);
    assert!(n > 0);
    assert!(r.down(3, 300.0, 200.0, 1420).is_empty());
    assert!(r.mv(3, 330.0, 200.0, 1430).is_empty());
    assert!(r.up(3, 330.0, 200.0, 1440).is_empty());
    assert_eq!(r.count(is_scroll), n);
    assert_eq!(r.count(is_touch), 0);
}

/// Scroll: the kind is fixed by 12 px of midpoint travel; Scroll carries the travel.
#[test]
fn two_finger_scroll_follows_the_fingers() {
    let mut r = Rig::new(H::Kestrel);
    two_down(&mut r, 1000);
    // 11 px: not yet
    assert!(frame(&mut r, 1200, (100.0, 189.0), (200.0, 189.0)).is_empty());
    assert_eq!(r.r.deadline(), None);
    // 12 px: it is a scroll, sent from the start, after the hold-back
    let v = frame(&mut r, 1210, (100.0, 188.0), (200.0, 188.0));
    let total: f64 = [v, frame(&mut r, 1220, (100.0, 178.0), (200.0, 178.0))]
        .iter()
        .flatten()
        .filter_map(|a| if let A::Scroll { dy, .. } = a { Some(*dy) } else { None })
        .sum();
    assert!((-(total) - 22.0 - 0.0).abs() < 11.0 + 1e-9, "{total}");
    let sum_all: f64 = r.all().iter().filter_map(|a| if let A::Scroll { dy, .. } = a { Some(*dy) } else { None }).sum();
    assert!((sum_all - -22.0).abs() < 1e-9, "all of the travel arrives: {sum_all}");
    // horizontal too
    let v = frame(&mut r, 1230, (120.0, 178.0), (220.0, 178.0));
    assert!(v.iter().any(|a| matches!(a, A::Scroll { dx, .. } if *dx == 20.0)), "{v:?}");
    // slow lift: no coast, scroll stopped
    frame(&mut r, 1500, (120.0, 178.0), (220.0, 178.0));
    let v = r.up(1, 120.0, 178.0, 1700);
    assert!(v.contains(&A::ScrollStop), "{v:?}");
    assert_eq!(r.count(|a| matches!(a, A::Coast { .. })), 0);
    r.up(2, 220.0, 178.0, 1710);
    assert_eq!(r.count(is_zoom), 0);
}

/// Pinch: one notch per 12% of the distance, apart is positive; Ctrl is released at the end.
#[test]
fn pinch_one_notch_per_12_percent() {
    let mut r = Rig::new(H::Kestrel);
    r.down(1, 100.0, 200.0, 1000);
    r.down(2, 200.0, 200.0, 1000); // distance 100
    // apart by 11 px: below both thresholds; by 13 px: the kind is a pinch after the hold-back
    let total = std::cell::Cell::new(0);
    let zoom = |v: Vec<Action>| {
        for a in v {
            if let A::Zoom { notches: n, .. } = a {
                total.set(total.get() + n);
            }
        }
    };
    zoom(frame(&mut r, 1050, (100.0, 200.0), (211.0, 200.0)));
    assert_eq!(r.r.deadline(), None);
    zoom(frame(&mut r, 1060, (100.0, 200.0), (213.0, 200.0)));
    assert_eq!(r.r.deadline(), Some(1100));
    zoom(r.poll(1100));
    assert_eq!(total.get(), 1, "13% is one notch");
    zoom(frame(&mut r, 1120, (100.0, 200.0), (223.0, 200.0)));
    assert_eq!(total.get(), 1, "23%");
    zoom(frame(&mut r, 1130, (100.0, 200.0), (224.0, 200.0)));
    assert_eq!(total.get(), 2, "24%");
    zoom(frame(&mut r, 1140, (100.0, 200.0), (250.0, 200.0)));
    assert_eq!(total.get(), 4, "50%");
    // back together: notches go negative
    zoom(frame(&mut r, 1150, (100.0, 200.0), (200.0, 200.0))); // 0%
    assert_eq!(total.get(), 0);
    zoom(frame(&mut r, 1160, (100.0, 200.0), (180.0, 200.0))); // -20%
    assert_eq!(total.get(), -1);
    let v = r.up(2, 180.0, 200.0, 1200);
    assert_eq!(v, vec![A::CtrlUp]);
    r.up(1, 100.0, 200.0, 1210);
    assert_eq!(r.count(|a| matches!(a, A::CtrlUp)), 1);
    assert_eq!(r.count(is_scroll), 0, "the kind is fixed until both lift");
}

#[test]
fn pinch_cancel_releases_ctrl() {
    let mut r = Rig::new(H::Kestrel);
    r.down(1, 100.0, 200.0, 1000);
    r.down(2, 200.0, 200.0, 1000);
    frame(&mut r, 1150, (100.0, 200.0), (260.0, 200.0));
    assert!(r.all().iter().any(is_zoom));
    let v = r.cancel(1160);
    assert_eq!(v, vec![A::CtrlUp]);
    assert!(frame(&mut r, 1170, (100.0, 200.0), (300.0, 200.0)).is_empty());
    assert!(r.cancel(1180).is_empty());
}

#[test]
fn the_kind_stays_until_both_lift() {
    let mut r = Rig::new(H::Kestrel);
    r.down(1, 100.0, 200.0, 1000);
    r.down(2, 200.0, 200.0, 1000);
    r.mv(1, 100.0, 150.0, 1150);
    r.mv(2, 200.0, 150.0, 1150); // scroll
    assert!(r.all().iter().any(is_scroll));
    // now they spread a lot: still a scroll, no zoom
    frame(&mut r, 1200, (100.0, 150.0), (300.0, 150.0));
    frame(&mut r, 1210, (100.0, 150.0), (400.0, 150.0));
    assert_eq!(r.count(is_zoom), 0);
}

#[test]
fn ring_disappears_when_a_second_finger_lands_in_kestrel() {
    let mut r = Rig::new(H::Kestrel);
    r.down(1, 100.0, 200.0, 1000);
    r.poll(1250);
    let v = r.down(2, 200.0, 200.0, 1300);
    assert_eq!(v, vec![A::RingOff]);
    assert_eq!(r.r.deadline(), None);
    assert!(r.poll(1700).is_empty(), "no right-click");
}

#[test]
fn two_finger_tap_does_nothing() {
    let mut r = Rig::new(H::Kestrel);
    two_down(&mut r, 1000);
    r.up(1, 100.0, 200.0, 1080);
    r.up(2, 200.0, 200.0, 1090);
    assert!(r.all().is_empty());
}

// ---- coasting ----

fn fast_scroll(r: &mut Rig) -> u32 {
    r.down(1, 100.0, 800.0, 1000);
    r.down(2, 200.0, 800.0, 1000);
    // 1 px per ms upward (1000 px/s), well after the hold-back
    let mut t = 1000;
    for k in 1..=40 {
        t = 1000 + k * 10;
        r.mv(1, 100.0, 800.0 - 10.0 * k as f64, t);
        r.mv(2, 200.0, 800.0 - 10.0 * k as f64, t);
    }
    t
}

#[test]
fn fast_lift_coasts_and_stops_within_1500ms() {
    let mut r = Rig::new(H::Kestrel);
    let t = fast_scroll(&mut r);
    let v = r.up(1, 100.0, 400.0, t + 10);
    let Some(A::Coast { vx, vy }) = v.iter().find(|a| matches!(a, A::Coast { .. })).copied() else {
        panic!("{v:?}")
    };
    assert!(vx.abs() < 1.0 && (vy + 1000.0).abs() < 100.0, "{vx} {vy}");
    r.up(2, 200.0, 400.0, t + 12);
    let lift = t + 10;
    assert_eq!(r.r.deadline(), Some(lift + 8));
    let mut sent = 0.0;
    let mut stop_at = None;
    let mut now = lift;
    while now < lift + 3000 {
        now += 8;
        for a in r.poll(now) {
            match a {
                A::Scroll { dy, .. } => {
                    assert!(dy < 0.0, "same direction");
                    sent += dy;
                }
                A::ScrollStop => stop_at = Some(now - lift),
                _ => {}
            }
        }
        if stop_at.is_some() {
            break;
        }
    }
    let ms = stop_at.expect("coast stops");
    assert!(ms <= COAST_MAX, "stopped at {ms} ms");
    assert!(sent < -50.0, "it coasted: {sent}");
    assert_eq!(r.r.deadline(), None);
    assert!(r.poll(now + 100).is_empty());
}
const COAST_MAX: u32 = kestrel_compositor::gesture::COAST_MAX_MS;

#[test]
fn coast_with_one_big_late_poll_still_ends() {
    let mut r = Rig::new(H::Kestrel);
    let t = fast_scroll(&mut r);
    r.up(1, 100.0, 400.0, t + 10);
    let v = r.poll(t + 10 + 5000);
    assert!(v.contains(&A::ScrollStop));
    assert_eq!(r.r.deadline(), None);
}

#[test]
fn a_touch_stops_the_coast() {
    let mut r = Rig::new(H::Kestrel);
    let t = fast_scroll(&mut r);
    r.up(1, 100.0, 400.0, t + 10);
    r.up(2, 200.0, 400.0, t + 12);
    r.poll(t + 50);
    let v = r.down(1, 300.0, 300.0, t + 60);
    assert!(v.contains(&A::ScrollStop), "{v:?}");
    assert_eq!(r.r.deadline(), Some(t + 60 + 250), "a new gesture, not a coast");
    assert!(r.poll(t + 120).is_empty());
}

#[test]
fn a_cancel_stops_the_coast() {
    let mut r = Rig::new(H::Kestrel);
    let t = fast_scroll(&mut r);
    r.up(1, 100.0, 400.0, t + 10);
    let v = r.cancel(t + 30);
    assert!(v.contains(&A::ScrollStop));
    assert_eq!(r.r.deadline(), None);
}

#[test]
fn slow_lift_does_not_coast() {
    let mut r = Rig::new(H::Kestrel);
    r.down(1, 100.0, 800.0, 1000);
    r.down(2, 200.0, 800.0, 1000);
    // 100 px/s: 1 px per 10 ms
    for k in 1..=40 {
        let t = 1000 + k * 10;
        r.mv(1, 100.0, 800.0 - k as f64, t);
        r.mv(2, 200.0, 800.0 - k as f64, t);
    }
    let v = r.up(1, 100.0, 760.0, 1410);
    assert!(v.contains(&A::ScrollStop));
    assert_eq!(r.count(|a| matches!(a, A::Coast { .. })), 0);
}

#[test]
fn paused_then_lifted_does_not_coast() {
    let mut r = Rig::new(H::Kestrel);
    let t = fast_scroll(&mut r);
    let v = r.up(1, 100.0, 400.0, t + 200);
    assert!(v.contains(&A::ScrollStop));
}

// ---- cancel ----

#[test]
fn cancel_cancels_forwarded_touches() {
    for h in [H::Kestrel, H::Own, H::Plain] {
        let mut r = Rig::new(h);
        r.down(1, 0.0, 0.0, 0);
        r.mv(1, 30.0, 0.0, 40);
        let v = r.cancel(60);
        assert_eq!(touches(&v), vec![(K::Cancel, 1, (30.0, 0.0), 60)], "{h:?}");
        assert!(r.r.deadline().is_none());
    }
    // two fingers passed as touch: both are cancelled
    let mut r = Rig::new(H::Plain);
    r.down(1, 0.0, 0.0, 0);
    r.down(2, 50.0, 0.0, 20);
    let v = r.cancel(60);
    assert_eq!(touches(&v).len(), 2);
    // Own holds the first two back: nothing was passed, nothing to cancel
    let mut r = Rig::new(H::Own);
    r.down(1, 0.0, 0.0, 0);
    r.down(2, 50.0, 0.0, 20);
    assert!(touches(&r.cancel(60)).is_empty());
}

#[test]
fn cancel_while_held_forwards_nothing() {
    for h in ALL {
        let mut r = Rig::new(h);
        r.down(1, 0.0, 0.0, 0);
        assert!(r.cancel(40).is_empty(), "{h:?}");
        assert!(r.up(1, 0.0, 0.0, 50).is_empty(), "no click after the cancel");
        assert_eq!(r.r.deadline(), None);
    }
}

#[test]
fn cancel_ends_ring_and_drag() {
    let mut r = Rig::new(H::Kestrel);
    r.down(1, 0.0, 0.0, 0);
    r.poll(250);
    assert_eq!(r.cancel(300), vec![A::RingOff]);
    assert_eq!(r.r.deadline(), None);

    let mut r = Rig::new(H::Kestrel);
    r.down(1, 0.0, 0.0, 0);
    r.poll(250);
    r.mv(1, 40.0, 0.0, 300);
    let v = r.cancel(310);
    assert_eq!(v[0], A::DragEnd);
}

#[test]
fn cancel_ends_a_scroll() {
    let mut r = Rig::new(H::Kestrel);
    r.down(1, 100.0, 200.0, 0);
    r.down(2, 200.0, 200.0, 0);
    frame(&mut r, 150, (100.0, 100.0), (200.0, 100.0));
    assert_eq!(r.cancel(160), vec![A::ScrollStop]);
}

/// After a cancel the next finger starts a fresh gesture and asks for the handling again.
#[test]
fn after_cancel_a_new_gesture_starts() {
    let mut r = Rig::new(H::Kestrel);
    r.down(1, 0.0, 0.0, 0);
    r.cancel(10);
    r.down(1, 5.0, 5.0, 100);
    let v = r.up(1, 5.0, 5.0, 150);
    assert_eq!(v[0], A::Click { at: (5.0, 5.0), double_at: None });
}

// ---- two-finger decisions per input frame ----

/// Fingers 120 px apart, each one 170 px step at the same time, lifted at 60 ms: a scroll and a
/// coast (not a pinch, which the half-moved midpoint of the first finger alone would have been).
#[test]
fn fast_flick_at_60ms_scrolls_and_coasts() {
    let mut r = Rig::new(H::Kestrel);
    r.down(1, 100.0, 600.0, 1000);
    r.down(2, 220.0, 600.0, 1000);
    frame(&mut r, 1030, (100.0, 430.0), (220.0, 430.0));
    let mut v = r.up(1, 100.0, 430.0, 1060);
    v.extend(r.up(2, 220.0, 430.0, 1060));
    assert!(v.iter().any(|a| matches!(a, A::Scroll { .. })), "{v:?}");
    let sum: f64 = r.all().iter().filter_map(|a| if let A::Scroll { dy, .. } = a { Some(*dy) } else { None }).sum();
    assert!((sum + 170.0).abs() < 1e-9, "all of the travel: {sum}");
    assert!(v.iter().any(|a| matches!(a, A::Coast { vy, .. } if *vy < -1000.0)), "{v:?}");
    assert_eq!(r.count(is_zoom), 0);
    assert!(!v.contains(&A::CtrlUp));
}

/// A flick inside one input event (every sample at the landing's timestamp): the travel since the
/// landing stands in for the velocity.
#[test]
fn one_motion_event_flick_coasts() {
    let mut r = Rig::new(H::Kestrel);
    r.down(1, 100.0, 600.0, 1000);
    r.down(2, 220.0, 600.0, 1000);
    frame(&mut r, 1000, (100.0, 430.0), (220.0, 430.0));
    let mut v = r.up(1, 100.0, 430.0, 1040);
    v.extend(r.up(2, 220.0, 430.0, 1040));
    assert!(v.iter().any(|a| matches!(a, A::Coast { vy, .. } if *vy < -1000.0)), "{v:?}");
}

/// Fingers that spread and travel at once: the zoom follows the distance alone, never a stray
/// notch from one finger having moved before the other.
#[test]
fn a_translating_pinch_sends_no_spurious_zoom() {
    let mut r = Rig::new(H::Kestrel);
    r.down(1, 100.0, 300.0, 1000);
    r.down(2, 200.0, 300.0, 1000);
    // spread 3 px per frame each side, and travel 4 px right, over 12 frames: 72% apart
    for k in 1..=12u32 {
        let d = 3.0 * k as f64;
        let m = 4.0 * k as f64;
        frame(&mut r, 1000 + 20 * k, (100.0 - d + m, 300.0), (200.0 + d + m, 300.0));
    }
    let notches: Vec<i32> = r.all().iter().filter_map(|a| if let A::Zoom { notches, .. } = a { Some(*notches) } else { None }).collect();
    assert!(notches.iter().all(|n| *n > 0), "{notches:?}");
    assert_eq!(notches.iter().sum::<i32>(), 6, "72% is six notches: {notches:?}");
    assert_eq!(r.count(is_scroll), 0);
}

/// A frame is decided once both fingers have reported: after the first finger alone, nothing.
#[test]
fn a_frame_waits_for_both_fingers() {
    let mut r = Rig::new(H::Kestrel);
    two_down(&mut r, 1000);
    r.mv(1, 100.0, 100.0, 1200);
    assert_eq!(r.count(|a| matches!(a, A::Scroll { .. } | A::Zoom { .. })), 0);
    let v = r.mv(2, 200.0, 100.0, 1200);
    assert!(matches!(v[..], [A::Scroll { dy, .. }] if dy == -100.0), "{v:?}");
}

/// A second finger 40 ms after the first one's touch went: the touch is cancelled and the two
/// fingers scroll.
#[test]
fn second_finger_40ms_after_a_moving_first_scrolls() {
    let mut r = Rig::new(H::Kestrel);
    r.down(1, 100.0, 400.0, 1000);
    let v = r.mv(1, 100.0, 380.0, 1010);
    assert_eq!(touches(&v).len(), 2, "the touch went: down and motion");
    let v = r.down(2, 200.0, 380.0, 1050);
    assert_eq!(touches(&v), vec![(K::Cancel, 1, (100.0, 380.0), 1050)]);
    for k in 1..=10u32 {
        frame(&mut r, 1050 + 20 * k, (100.0, 380.0 - 10.0 * k as f64), (200.0, 380.0 - 10.0 * k as f64));
    }
    assert!(r.count(is_scroll) >= 1);
    assert_eq!(r.count(is_zoom), 0);
    // nothing of it went on as touch
    assert_eq!(r.count(is_touch), 3);
}

// ---- the hold-back, for the three-finger gestures ----

/// Two fingers that spread fast (a pinch) send no zoom, no Ctrl and no wheel in the first 100 ms
/// after the second landed; a cancel at 60 ms then leaves no output at all and no stuck Ctrl.
#[test]
fn fast_pinch_and_cancel_at_60ms_send_nothing_and_leave_no_ctrl() {
    let mut r = Rig::new(H::Kestrel);
    r.down(1, 200.0, 200.0, 1000);
    r.down(2, 300.0, 200.0, 1010);
    let t2 = 1010;
    let mut out = Vec::new();
    for (i, dt) in [10u32, 30, 50].into_iter().enumerate() {
        let d = 40.0 * (i as f64 + 1.0);
        out.extend(frame(&mut r, t2 + dt, (200.0 - d, 200.0), (300.0 + d, 200.0)));
    }
    assert!(out.is_empty(), "nothing before 100 ms: {out:?}");
    assert!(r.cancel(t2 + 60).is_empty(), "no CtrlUp for a Ctrl that was never pressed");
    assert!(r.all().is_empty(), "{:?}", r.all());
    assert!(r.poll(t2 + 200).is_empty());
    assert_eq!(r.count(|a| matches!(a, A::CtrlUp | A::Zoom { .. } | A::Scroll { .. } | A::Touch { .. })), 0);
}

/// The same fast two-finger movement in every handling that holds back: no touch, wheel or pan in the first 100 ms.
#[test]
fn nothing_is_sent_in_the_first_100ms_in_any_handling_that_holds_back() {
    for h in [H::Kestrel, H::Pointer] {
        let mut r = Rig::new(h);
        two_down(&mut r, 1000);
        let mut out = Vec::new();
        for k in 1..=9u32 {
            out.extend(frame(&mut r, 1010 + k * 10, (100.0, 200.0 - 20.0 * k as f64), (200.0, 200.0 - 20.0 * k as f64)));
        }
        assert!(out.iter().all(|a| !matches!(a, A::Scroll { .. } | A::Zoom { .. } | A::Touch { .. })), "{h:?}: {out:?}");
    }
}

/// A double tap and a held drag each end with one `SelectionGesture`; a single tap and a
/// cancelled drag do not.
#[test]
fn selection_gesture_ends_a_double_tap_and_a_held_drag() {
    let mut r = Rig::new(H::Kestrel);
    r.down(1, 100.0, 100.0, 1000);
    let v = r.up(1, 100.0, 100.0, 1050);
    assert!(!v.iter().any(|a| matches!(a, A::SelectionGesture { .. })), "one tap");
    r.down(2, 104.0, 100.0, 1200);
    let v = r.up(2, 104.0, 100.0, 1250);
    assert_eq!(v.last(), Some(&A::SelectionGesture { at: (100.0, 100.0), began_ms: 1050, end_ms: 1250 }));
    // held 300 ms (ring), then dragged
    r.down(3, 50.0, 50.0, 3000);
    r.poll(3300);
    r.mv(3, 120.0, 50.0, 3400);
    let v = r.up(3, 200.0, 50.0, 3600);
    assert_eq!(v.last(), Some(&A::SelectionGesture { at: (120.0, 50.0), began_ms: 3000, end_ms: 3600 }));
    // a cancelled drag selects nothing
    r.down(4, 50.0, 50.0, 6000);
    r.poll(6300);
    r.mv(4, 120.0, 50.0, 6400);
    let n = r.count(|a| matches!(a, A::SelectionGesture { .. }));
    r.cancel(6500);
    assert_eq!(r.count(|a| matches!(a, A::SelectionGesture { .. })), n);
}
