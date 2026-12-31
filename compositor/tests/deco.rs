//! Server-side title bars (deco.rs): hit testing, the press on a bar, and the layout rules around it.
mod common;

use common::{Client, TestServer, Toplevel};
use kestrel_compositor::{
    deco::{bar_width, button_at, edge_cursor, edge_zone, left_image_width, wants_server_bar, Btn, BAR_H, MOVE_SLOP},
    input::{InputEvent, TouchKind, BTN_LEFT, BTN_RIGHT},
};
use wayland_client::Proxy;
use wayland_protocols::xdg::{
    decoration::zv1::client::{zxdg_decoration_manager_v1::ZxdgDecorationManagerV1, zxdg_toplevel_decoration_v1::Mode},
    shell::client::xdg_toplevel::State,
};

fn send(srv: &TestServer, ev: InputEvent) {
    srv.run(move |k| k.handle_input(ev));
}

fn query<T: Send + 'static>(srv: &TestServer, f: impl FnOnce(&mut kestrel_compositor::Kestrel) -> T + Send + 'static) -> T {
    let (tx, rx) = std::sync::mpsc::channel();
    srv.run(move |k| tx.send(f(k)).unwrap());
    rx.recv().unwrap()
}

/// Maps a toplevel that bound xdg-decoration (asking `ask`, if anything) under `app_id`.
fn map_with_deco(c: &mut Client, w: i32, h: i32, app_id: &str, ask: Option<Mode>) -> Toplevel {
    let m: ZxdgDecorationManagerV1 = c.registry.bind(&c.qh, 1..=1, ()).unwrap();
    let surface = c.compositor.create_surface(&c.qh, ());
    let xdg = c.wm.get_xdg_surface(&surface, &c.qh, ());
    let top = xdg.get_toplevel(&c.qh, ());
    top.set_app_id(app_id.into());
    let deco = m.get_toplevel_decoration(&top, &c.qh, ());
    if let Some(mode) = ask {
        deco.set_mode(mode);
    }
    surface.commit();
    c.roundtrip();
    let serial = c.last_configure(&xdg).expect("initial configure");
    xdg.ack_configure(serial);
    let b = c.buffer(w, h, 0xff);
    surface.attach(Some(&b), 0, 0);
    surface.damage_buffer(0, 0, w, h);
    surface.commit();
    c.roundtrip();
    Toplevel { surface, xdg, toplevel: top }
}

fn map_ssd(c: &mut Client, w: i32, h: i32) -> Toplevel {
    map_with_deco(c, w, h, "test.app", Some(Mode::ServerSide))
}

/// (x, y, w, h) of the window at `i`.
fn geo(srv: &TestServer, i: usize) -> (i32, i32, i32, i32) {
    query(srv, move |k| {
        let s = k.windows[i].wl_surface().unwrap();
        let r = k.window_rect(&s).unwrap();
        (r.loc.x, r.loc.y, r.size.w, r.size.h)
    })
}

fn maximized(srv: &TestServer, i: usize) -> bool {
    query(srv, move |k| k.windows[i].has_state(smithay_state::Maximized))
}

mod smithay_state {
    pub use smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::State::*;
}

/// Lets the client see the compositor's configure, then follows it.
fn follow(c: &mut Client, t: &Toplevel, fallback: (i32, i32)) {
    c.roundtrip();
    c.follow_configure(t, fallback);
}

fn wait_out_double_click() {
    std::thread::sleep(std::time::Duration::from_millis(500));
}

fn tap(srv: &TestServer, id: i32, x: f64, y: f64, t: u32) {
    send(srv, InputEvent::Touch { kind: TouchKind::Down, id, x, y, time: t });
    send(srv, InputEvent::TouchFrame);
    send(srv, InputEvent::Touch { kind: TouchKind::Up, id, x, y, time: t + 1 });
    send(srv, InputEvent::TouchFrame);
}

#[test]
fn buttons_by_position() {
    // a bar 400 wide: three 48-wide buttons at its right end
    assert_eq!(button_at(400, 399), Some(Btn::Close));
    assert_eq!(button_at(400, 352), Some(Btn::Close));
    assert_eq!(button_at(400, 351), Some(Btn::Maximize));
    assert_eq!(button_at(400, 304), Some(Btn::Maximize));
    assert_eq!(button_at(400, 303), Some(Btn::Minimize));
    assert_eq!(button_at(400, 256), Some(Btn::Minimize));
    assert_eq!(button_at(400, 255), None);
    assert_eq!(button_at(400, 0), None);
}

#[test]
fn known_apps_by_id() {
    for yes in ["chromium", "Chromium", "google-chrome", "chromium-browser", "code", "code-oss", "Code", "org.chromium.Chromium", "com.google.Chrome", "com.visualstudio.code", "com.brave.Browser.brave", "electron"] {
        assert!(wants_server_bar(yes), "{yes}");
    }
    for no in ["firefox", "org.mozilla.firefox", "org.gnome.Nautilus", "xfce4-terminal", "decode", "codec-viewer", "org.xfce.mousepad", ""] {
        assert!(!wants_server_bar(no), "{no}");
    }
}

#[test]
fn bar_width_stays_on_screen_and_holds_the_buttons() {
    assert_eq!(bar_width(400, 100, 1280), 400);
    assert_eq!(bar_width(2000, 100, 1280), 1180); // a window wider than the screen
    assert_eq!(bar_width(100, 0, 1280), 144); // narrower than the three buttons
    assert_eq!(bar_width(300, 1250, 1280), 144);
    // the left image comes in 64 px buckets
    assert_eq!(left_image_width(1), 64);
    assert_eq!(left_image_width(64), 64);
    assert_eq!(left_image_width(65), 128);
}

#[test]
fn explicit_client_side_wins_over_the_known_list() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    // Chromium that asks for server-side, or for nothing: the bar
    let _a = map_with_deco(&mut c, 300, 200, "chromium", Some(Mode::ServerSide));
    assert_eq!(c.app.decoration_modes.last(), Some(&u32::from(Mode::ServerSide)));
    let _b = map_with_deco(&mut c, 300, 200, "org.chromium.Chromium", None);
    assert_eq!(c.app.decoration_modes.last(), Some(&u32::from(Mode::ServerSide)));
    let _c = map_with_deco(&mut c, 300, 200, "com.visualstudio.code", None);
    assert_eq!(c.app.decoration_modes.last(), Some(&u32::from(Mode::ServerSide)));
    // a frameless editor that asks for client-side keeps it
    let _d = map_with_deco(&mut c, 300, 200, "code", Some(Mode::ClientSide));
    assert_eq!(c.app.decoration_modes.last(), Some(&u32::from(Mode::ClientSide)));
    assert_eq!(query(&srv, |k| k.windows.iter().map(|w| w.deco_server).collect::<Vec<_>>()), vec![true, true, true, false]);
}

#[test]
fn wide_window_is_fitted_to_the_desktop_on_map() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = map_ssd(&mut c, 2000, 300);
    c.roundtrip();
    let id = t.toplevel.id().protocol_id();
    let (_, w, _) = c.app.toplevel_sizes.iter().rev().find(|s| s.0 == id).map(|s| (s.0, s.1, s.2)).unwrap();
    assert_eq!(w, 1280);
    // one that cannot be narrower keeps its size, its bar clamped to the screen
    follow(&mut c, &t, (2000, 300));
    let (x, y, _, _) = geo(&srv, 0);
    assert!(y >= BAR_H && x >= 0);
}

#[test]
fn keep_bar_reachable_moves_the_bar_into_the_area() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let _t = map_ssd(&mut c, 400, 300);
    let at = |srv: &TestServer, x: i32, y: i32| {
        query(srv, move |k| {
            k.windows[0].loc = (x, y).into();
            k.keep_bar_reachable(0, (400, 300).into());
            (k.windows[0].loc.x, k.windows[0].loc.y)
        })
    };
    assert_eq!(at(&srv, -50, -10), (0, BAR_H));
    assert_eq!(at(&srv, 1200, 100), (880, 100));
    assert_eq!(at(&srv, 100, 100), (100, 100));
}

#[test]
fn press_on_a_maximised_bar_keeps_it_maximised_until_it_travels() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = map_ssd(&mut c, 400, 300);
    srv.run(|k| {
        let s = k.windows[0].wl_surface().unwrap();
        k.set_maximized(&s, true);
    });
    follow(&mut c, &t, (1280, 760));
    assert_eq!(geo(&srv, 0), (0, BAR_H, 1280, 760));
    // a tap, and a press with a little wobble (later than a double-click's interval): still maximised
    tap(&srv, 1, 100.0, 20.0, 1);
    assert!(maximized(&srv, 0));
    wait_out_double_click();
    send(&srv, InputEvent::Touch { kind: TouchKind::Down, id: 2, x: 100.0, y: 20.0, time: 1000 });
    send(&srv, InputEvent::Touch { kind: TouchKind::Motion, id: 2, x: 100.0 + MOVE_SLOP - 2.0, y: 20.0, time: 1001 });
    assert!(maximized(&srv, 0));
    // past the slop it moves (and restores)
    send(&srv, InputEvent::Touch { kind: TouchKind::Motion, id: 2, x: 160.0, y: 80.0, time: 1002 });
    assert!(!maximized(&srv, 0));
    send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 2, x: 160.0, y: 80.0, time: 1003 });
    // the mouse: the same
    srv.run(|k| {
        let s = k.windows[0].wl_surface().unwrap();
        k.set_maximized(&s, true);
    });
    follow(&mut c, &t, (1280, 760));
    wait_out_double_click();
    send(&srv, InputEvent::PointerMotion { x: 100.0, y: 20.0, time: 2000 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 2001 });
    assert!(maximized(&srv, 0));
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 2002 });
    assert!(maximized(&srv, 0));
}

#[test]
fn double_click_on_the_bar_toggles_maximise_without_moving() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = map_ssd(&mut c, 400, 300);
    let before = geo(&srv, 0);
    // the bar: above the window, over its left part
    let (x, y) = (before.0 as f64 + 20.0, before.1 as f64 - 20.0);
    tap(&srv, 1, x, y, 1);
    tap(&srv, 2, x, y, 100);
    assert!(maximized(&srv, 0));
    follow(&mut c, &t, (1280, 760));
    assert_eq!(geo(&srv, 0), (0, BAR_H, 1280, 760));
    // and again: back (a press that wobbles after the double click does not start a move)
    wait_out_double_click();
    tap(&srv, 3, 100.0, 20.0, 2000);
    send(&srv, InputEvent::Touch { kind: TouchKind::Down, id: 4, x: 100.0, y: 20.0, time: 2100 });
    send(&srv, InputEvent::Touch { kind: TouchKind::Motion, id: 4, x: 300.0, y: 200.0, time: 2101 });
    send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 4, x: 300.0, y: 200.0, time: 2102 });
    assert!(!maximized(&srv, 0));
    follow(&mut c, &t, (400, 300));
    let after = geo(&srv, 0);
    assert_eq!((after.0, after.1), (before.0, before.1));
}

#[test]
fn touch_cancel_and_focus_loss_end_a_bar_press() {
    for how in 0..3 {
        let srv = TestServer::start();
        let mut c = srv.connect();
        let _t = map_ssd(&mut c, 400, 300);
        let (x, y, w, _) = geo(&srv, 0);
        let close = (x as f64 + w as f64 - 10.0, y as f64 - 20.0);
        send(&srv, InputEvent::Touch { kind: TouchKind::Down, id: 1, x: close.0, y: close.1, time: 1 });
        match how {
            0 => send(&srv, InputEvent::Touch { kind: TouchKind::Cancel, id: 1, x: 0.0, y: 0.0, time: 2 }),
            1 => send(&srv, InputEvent::FocusLost { time: 2 }),
            _ => {
                // the bars go (a nested desktop), then come back
                srv.run(|k| k.set_nested(true));
                srv.run(|k| k.set_nested(false));
            }
        }
        // the next touch works: its release is the bar's, and closes the window
        tap(&srv, 2, close.0, close.1, 10);
        c.roundtrip();
        assert_eq!(c.app.closes.len(), 1, "case {how}");
    }
}

#[test]
fn leaving_fullscreen_while_maximised_keeps_the_room_for_the_bar() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = map_ssd(&mut c, 400, 300);
    srv.run(|k| {
        let s = k.windows[0].wl_surface().unwrap();
        k.set_maximized(&s, true);
    });
    follow(&mut c, &t, (1280, 760));
    srv.run(|k| {
        let s = k.windows[0].wl_surface().unwrap();
        k.set_fullscreen(&s, true);
    });
    follow(&mut c, &t, (1280, 800));
    assert_eq!(geo(&srv, 0), (0, 0, 1280, 800));
    srv.run(|k| {
        let s = k.windows[0].wl_surface().unwrap();
        k.set_fullscreen(&s, false);
    });
    follow(&mut c, &t, (1280, 760));
    assert_eq!(geo(&srv, 0), (0, BAR_H, 1280, 760));
    let st = c.states_of(&t);
    assert!(st.contains(&(State::Maximized as u32)) && !st.contains(&(State::Fullscreen as u32)));
}

#[test]
fn other_buttons_hover_and_scroll_over_a_bar_stay_with_the_bar() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let below = map_with_deco(&mut c, 600, 500, "plain", None); // no bar
    let _ = &below;
    let _t = map_ssd(&mut c, 300, 200);
    // the bar window sits over the other one's content
    let (bx, by) = query(&srv, |k| {
        let o = k.windows[0].loc;
        k.windows[1].loc = (o.x + 50, o.y + 100).into();
        (o.x + 50, o.y + 100)
    });
    let top_id = query(&srv, |k| k.windows[1].id);
    let p = (bx as f64 + 20.0, by as f64 - 20.0); // on the bar, over the first window
    send(&srv, InputEvent::PointerMotion { x: p.0, y: p.1, time: 1 });
    assert!(query(&srv, |k| k.seat.get_pointer().unwrap().current_focus().is_none()));
    send(&srv, InputEvent::Scroll { horizontal: 0.0, vertical: 1.0, continuous: false, time: 2 });
    send(&srv, InputEvent::PointerButton { button: BTN_RIGHT, pressed: true, time: 3 });
    send(&srv, InputEvent::PointerButton { button: BTN_RIGHT, pressed: false, time: 4 });
    c.roundtrip();
    // the window under the bar was not raised over the one with the bar
    assert_eq!(query(&srv, |k| k.windows.last().unwrap().id), top_id);
    assert_eq!(query(&srv, |k| k.windows[1].id), top_id);
}

#[test]
fn bar_images_are_reused_while_the_width_stays_in_a_bucket() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = map_ssd(&mut c, 500, 300);
    let images = |srv: &TestServer| {
        srv.run(|k| k.render_if_dirty());
        srv.last_scene().decos.iter().map(|d| (d.key, d.img.id, d.img.w, d.crop_w)).collect::<Vec<_>>()
    };
    let a = images(&srv);
    assert_eq!(a.len(), 2, "{a:?}"); // the title part and the buttons
    // a window a few pixels wider: the same images, cropped differently
    let left_visible = |i: &[(u32, u64, u32, u32)]| i.iter().find(|d| d.0 % 2 == 0).unwrap().3;
    let b0 = c.buffer(505, 300, 0xff);
    t.surface.attach(Some(&b0), 0, 0);
    t.surface.damage_buffer(0, 0, 505, 300);
    t.surface.commit();
    c.roundtrip();
    let b = images(&srv);
    assert_eq!(a.iter().map(|d| d.1).collect::<Vec<_>>(), b.iter().map(|d| d.1).collect::<Vec<_>>());
    assert_eq!(left_visible(&b), left_visible(&a) + 5);
    // one that crosses the bucket gets a new left image, the buttons keep theirs
    let b1 = c.buffer(700, 300, 0xff);
    t.surface.attach(Some(&b1), 0, 0);
    t.surface.damage_buffer(0, 0, 700, 300);
    t.surface.commit();
    c.roundtrip();
    let n = images(&srv);
    let id = |i: &[(u32, u64, u32, u32)], right: bool| i.iter().find(|d| d.0 % 2 == right as u32).unwrap().1;
    assert_ne!(id(&n, false), id(&b, false));
    assert_eq!(id(&n, true), id(&b, true));
}

// ---- resize edges ----

use smithay::{reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::ResizeEdge as E, utils::Rectangle};

#[test]
fn edge_zones_and_cursor_names() {
    // a frame (bar and window) at (100, 100), 400 x 340
    let f = Rectangle::new((100, 100).into(), (400, 340).into());
    let z = |x: f64, y: f64| edge_zone(f, (x, y).into());
    assert_eq!(z(300.0, 270.0), None);
    assert_eq!(z(300.0, 50.0), None);
    assert_eq!(z(95.0, 270.0), Some(E::Left));
    assert_eq!(z(101.0, 270.0), Some(E::Left));
    assert_eq!(z(503.0, 270.0), Some(E::Right));
    assert_eq!(z(300.0, 95.0), Some(E::Top));
    assert_eq!(z(300.0, 445.0), Some(E::Bottom));
    assert_eq!(z(95.0, 95.0), Some(E::TopLeft));
    assert_eq!(z(110.0, 95.0), Some(E::TopLeft));
    assert_eq!(z(95.0, 110.0), Some(E::TopLeft));
    assert_eq!(z(495.0, 95.0), Some(E::TopRight));
    assert_eq!(z(95.0, 435.0), Some(E::BottomLeft));
    assert_eq!(z(505.0, 445.0), Some(E::BottomRight));
    // past the band
    assert_eq!(z(90.0, 270.0), None);
    assert_eq!(z(300.0, 449.0), None);
    for (e, n) in [
        (E::Top, "n-resize"), (E::Bottom, "s-resize"), (E::Left, "w-resize"), (E::Right, "e-resize"),
        (E::TopLeft, "nw-resize"), (E::TopRight, "ne-resize"), (E::BottomLeft, "sw-resize"), (E::BottomRight, "se-resize"),
    ] {
        assert_eq!(edge_cursor(e), n);
    }
}

#[test]
fn hovering_an_edge_shows_its_cursor_and_dragging_resizes() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = map_ssd(&mut c, 400, 300);
    let (x, y, w, h) = geo(&srv, 0);
    let (xf, yf, wf, hf) = (x as f64, y as f64, w as f64, h as f64);
    // the window's inside: no resize cursor
    send(&srv, InputEvent::PointerMotion { x: xf + 100.0, y: yf + 100.0, time: 1 });
    assert!(!srv.host_cursors().contains(&Some("e-resize")));
    // right edge, then the bottom-right corner, then back inside
    send(&srv, InputEvent::PointerMotion { x: xf + wf + 4.0, y: yf + 100.0, time: 2 });
    assert_eq!(srv.host_cursors().last(), Some(&Some("e-resize")));
    send(&srv, InputEvent::PointerMotion { x: xf + wf + 4.0, y: yf + hf + 4.0, time: 3 });
    assert_eq!(srv.host_cursors().last(), Some(&Some("se-resize")));
    send(&srv, InputEvent::PointerMotion { x: xf + 100.0, y: yf + 100.0, time: 4 });
    assert_ne!(srv.host_cursors().last(), Some(&Some("se-resize")));
    // the left edge in the bar's height
    send(&srv, InputEvent::PointerMotion { x: xf - 4.0, y: yf - 20.0, time: 5 });
    assert_eq!(srv.host_cursors().last(), Some(&Some("w-resize")));
    // drag the bottom-right corner by (60, 40)
    send(&srv, InputEvent::PointerMotion { x: xf + wf + 4.0, y: yf + hf + 4.0, time: 6 });
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: true, time: 7 });
    send(&srv, InputEvent::PointerMotion { x: xf + wf + 64.0, y: yf + hf + 44.0, time: 8 });
    c.roundtrip();
    let id = t.toplevel.id().protocol_id();
    let (_, cw, ch) = c.app.toplevel_sizes.iter().rev().find(|s| s.0 == id).map(|s| (s.0, s.1, s.2)).unwrap();
    assert_eq!((cw, ch), (460, 340));
    send(&srv, InputEvent::PointerButton { button: BTN_LEFT, pressed: false, time: 9 });
    // the cursor stays through the drag, and goes after leaving
    assert_eq!(srv.host_cursors().last(), Some(&Some("se-resize")));
    send(&srv, InputEvent::PointerMotion { x: xf + 100.0, y: yf + 100.0, time: 10 });
    assert_ne!(srv.host_cursors().last(), Some(&Some("se-resize")));
}

#[test]
fn fixed_size_maximised_and_touch_have_no_edges() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = map_ssd(&mut c, 400, 300);
    let (x, y, w, _) = geo(&srv, 0);
    let (xf, yf, wf) = (x as f64, y as f64, w as f64);
    // a finger on the band does not resize
    send(&srv, InputEvent::Touch { kind: TouchKind::Down, id: 1, x: xf + wf + 4.0, y: yf + 100.0, time: 1 });
    send(&srv, InputEvent::Touch { kind: TouchKind::Motion, id: 1, x: xf + wf + 80.0, y: yf + 100.0, time: 2 });
    send(&srv, InputEvent::Touch { kind: TouchKind::Up, id: 1, x: xf + wf + 80.0, y: yf + 100.0, time: 3 });
    c.roundtrip();
    assert_eq!(geo(&srv, 0), (x, y, w, geo(&srv, 0).3));
    let id = t.toplevel.id().protocol_id();
    assert!(c.app.toplevel_sizes.iter().all(|s| s.0 != id || s.1 <= 400));
    // maximised
    srv.run(|k| {
        let s = k.windows[0].wl_surface().unwrap();
        k.set_maximized(&s, true);
    });
    follow(&mut c, &t, (1280, 760));
    assert_eq!(query(&srv, |k| k.edge_at((1.0, 300.0).into()).is_none()), true);
    // fixed size: min = max
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = map_ssd(&mut c, 400, 300);
    t.toplevel.set_min_size(400, 300);
    t.toplevel.set_max_size(400, 300);
    t.surface.commit();
    c.roundtrip();
    let (x, y, w, _) = geo(&srv, 0);
    let p = (x as f64 + w as f64 + 4.0, y as f64 + 100.0);
    assert_eq!(query(&srv, move |k| k.edge_at(p.into()).is_none()), true);
}

#[test]
fn x11_windows_get_the_bar_unless_they_draw_their_own_or_are_menus() {
    use kestrel_compositor::deco::{bar_wanted, BarAsk};
    let x11 = |client_drawn, override_redirect, framed_type| BarAsk::X11 { client_drawn, override_redirect, framed_type };
    // a dialog with no frame of its own (XFCE's Keyboard and Mouse settings on X11)
    assert!(bar_wanted(x11(false, false, true), false));
    // it draws its own frame or asks for none (GTK header bar, a splash screen)
    assert!(!bar_wanted(x11(true, false, true), false));
    // menus and tooltips (override-redirect)
    assert!(!bar_wanted(x11(false, true, true), false));
    // a dock, toolbar, splash or the desktop
    assert!(!bar_wanted(x11(false, false, false), false));
    // a fullscreen X11 game
    assert!(!bar_wanted(x11(false, false, true), true));
    // Wayland windows as before
    assert!(bar_wanted(BarAsk::Wayland { server: true }, false));
    assert!(!bar_wanted(BarAsk::Wayland { server: false }, false));
    assert!(!bar_wanted(BarAsk::Wayland { server: true }, true));
}

/// A window whose buffer a viewport scales down (SuperTuxKart: 2240x1260 pixels shown at 1280x720) without a window
/// geometry of its own has the shown size: its bar was as wide as its buffer.
#[test]
fn a_viewport_gives_the_window_its_size() {
    let srv = TestServer::start();
    let mut c = srv.connect();
    let t = map_ssd(&mut c, 600, 400);
    let vp = c.viewporter.get_viewport(&t.surface, &c.qh, ());
    vp.set_destination(300, 200);
    t.surface.commit();
    c.roundtrip();
    let (tx, rx) = std::sync::mpsc::channel();
    srv.run(move |k| {
        let s = k.windows[0].wl_surface().unwrap();
        tx.send(k.window_rect(&s).unwrap().size).unwrap();
    });
    assert_eq!(rx.recv().unwrap(), (300, 200).into());
    // only a source: that part's size
    vp.set_destination(-1, -1);
    vp.set_source(0.0, 0.0, 120.0, 80.0);
    t.surface.commit();
    c.roundtrip();
    let (tx, rx) = std::sync::mpsc::channel();
    srv.run(move |k| {
        let s = k.windows[0].wl_surface().unwrap();
        tx.send(k.window_rect(&s).unwrap().size).unwrap();
    });
    assert_eq!(rx.recv().unwrap(), (120, 80).into());
}

/// GTK 3 decides from the KDE protocol's default mode, once, whether it draws a window's frame. A window made in app
/// windows (DeX) has none, and neither have the later ones of that program: back on the desktop they get Kestrel's bar. A
/// program started on the desktop draws its own, and a window it leaves bare is meant to be so.
#[test]
fn a_window_made_without_a_frame_in_app_windows_gets_the_bar_on_the_desktop() {
    use wayland_protocols_misc::server_decoration::client::{
        org_kde_kwin_server_decoration::Mode as Kde, org_kde_kwin_server_decoration_manager::OrgKdeKwinServerDecorationManager as Manager,
    };
    fn map(c: &mut Client, m: &Manager, mode: Kde) -> Toplevel {
        let t = c.map_toplevel(300, 200, 0xff);
        m.create(&t.surface, &c.qh, ()).request_mode(mode);
        c.roundtrip();
        t
    }
    let srv = TestServer::start();
    let bars = |srv: &TestServer| query(srv, |k| (0..k.windows.len()).map(|i| k.window_ssd(i)).collect::<Vec<_>>());
    let mut desk = srv.connect();
    let dm: Manager = desk.registry.bind(&desk.qh, 1..=1, ()).unwrap();
    let _d = map(&mut desk, &dm, Kde::Client);
    srv.run(|k| k.set_per_app(true));
    let mut dex = srv.connect();
    let xm: Manager = dex.registry.bind(&dex.qh, 1..=1, ()).unwrap();
    let _a = map(&mut dex, &xm, Kde::Server);
    let _bare = map(&mut desk, &dm, Kde::Server);
    assert_eq!(bars(&srv), vec![false, false, false], "Android frames app windows");
    srv.run(|k| k.set_per_app(false));
    assert_eq!(bars(&srv), vec![false, true, false]);
    // its bar is on the screen
    assert!(geo(&srv, 1).1 >= BAR_H, "{:?}", geo(&srv, 1));
    // the program's next window on the desktop
    let _b = map(&mut dex, &xm, Kde::Server);
    assert_eq!(bars(&srv).last(), Some(&true));
    srv.run(|k| k.set_per_app(true));
    assert!(bars(&srv).iter().all(|b| !b));
}
