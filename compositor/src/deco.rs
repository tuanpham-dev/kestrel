//! Server-side title bars for the one-window desktop (XFCE on Kestrel): Kestrel is the window
//! manager there, so a toplevel that asks for server-side decorations (or is known to draw none
//! of its own, Chromium) gets a simple bar above its window geometry: title, minimise, maximise
//! and close, and a drag to move it. The bar is a bitmap drawn here ([`render`]) and handed to
//! the backend as a [`SceneDeco`]; presses on it never reach clients (`deco_down`/`deco_release`).
//! Per-app Android windows (Android draws the frame), nested desktops and the Touch shell never
//! get one.

use std::collections::HashMap;
use std::sync::{Arc, OnceLock};

use ab_glyph::{Font, FontVec, PxScale, ScaleFont};
use smithay::{
    reexports::{
        wayland_protocols::xdg::shell::server::xdg_toplevel::{ResizeEdge, State as TState},
        wayland_server::Resource,
    },
    utils::{Logical, Point, Rectangle},
};

use crate::{scene::{DecoImage, Scene, SceneDeco}, state::Kestrel, window::Kind};

/// Bar height in logical units (a touch target of at least 40 dp).
pub const BAR_H: i32 = 40;
/// Width of each of the three buttons.
const BTN_W: i32 = 48;
const CORNER: f64 = 8.0;
/// A second press on the bar within this long of the first toggles maximise.
const DOUBLE_MS: u128 = 450;
/// A press on the title moves the window only after the finger or pointer travelled this far
/// (logical px), so a tap or a double-click never moves, un-maximises or jolts the window.
pub const MOVE_SLOP: f64 = 8.0;
/// The bar's left part (background and title) is drawn in buckets of this many pixels and
/// cropped, so a window being resized does not draw and upload a new image on every width.
const BUCKET: u32 = 64;

/// How far the resize band reaches outside the frame (bar and window) and inside it (logical px).
pub const EDGE_OUT: i32 = 8;
pub const EDGE_IN: i32 = 3;
/// How far from a corner, along an edge, the corner's zone reaches.
pub const EDGE_CORNER: i32 = 16;

/// The resize edge at `p` for a frame (the bar and the window under it), None away from its
/// edges: a band `EDGE_OUT` outside and `EDGE_IN` inside, corners `EDGE_CORNER` long.
pub fn edge_zone(frame: Rectangle<i32, Logical>, p: Point<f64, Logical>) -> Option<ResizeEdge> {
    let (l, t) = (frame.loc.x as f64, frame.loc.y as f64);
    let (r, b) = (l + frame.size.w as f64, t + frame.size.h as f64);
    let (o, i, c) = (EDGE_OUT as f64, EDGE_IN as f64, EDGE_CORNER as f64);
    if p.x < l - o || p.x >= r + o || p.y < t - o || p.y >= b + o {
        return None;
    }
    let in_x = p.x >= l - o && p.x < r + o;
    let in_y = p.y >= t - o && p.y < b + o;
    // the band of each edge: `o` outside its line, `i` inside
    let hx = if p.x < l + i && in_x { Some(false) } else if p.x >= r - i && in_x { Some(true) } else { None };
    let vy = if p.y < t + i && in_y { Some(false) } else if p.y >= b - i && in_y { Some(true) } else { None };
    // along an edge, the corner's zone: within `c` of the other edge's line
    let hx = hx.or_else(|| if vy.is_some() && p.x < l + c { Some(false) } else if vy.is_some() && p.x >= r - c { Some(true) } else { None });
    let vy = vy.or_else(|| if hx.is_some() && p.y < t + c { Some(false) } else if hx.is_some() && p.y >= b - c { Some(true) } else { None });
    Some(match (hx, vy) {
        (None, None) => return None,
        (Some(false), None) => ResizeEdge::Left,
        (Some(true), None) => ResizeEdge::Right,
        (None, Some(false)) => ResizeEdge::Top,
        (None, Some(true)) => ResizeEdge::Bottom,
        (Some(false), Some(false)) => ResizeEdge::TopLeft,
        (Some(true), Some(false)) => ResizeEdge::TopRight,
        (Some(false), Some(true)) => ResizeEdge::BottomLeft,
        (Some(true), Some(true)) => ResizeEdge::BottomRight,
    })
}

/// The cursor name (CSS/xcursor style, as the host takes it) for resizing at `edge`.
pub fn edge_cursor(edge: ResizeEdge) -> &'static str {
    match edge {
        ResizeEdge::Top => "n-resize",
        ResizeEdge::Bottom => "s-resize",
        ResizeEdge::Left => "w-resize",
        ResizeEdge::Right => "e-resize",
        ResizeEdge::TopLeft => "nw-resize",
        ResizeEdge::TopRight => "ne-resize",
        ResizeEdge::BottomLeft => "sw-resize",
        ResizeEdge::BottomRight => "se-resize",
        _ => "default",
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Btn {
    Minimize,
    Maximize,
    Close,
}

/// What a press on a bar started.
#[derive(Debug, Clone)]
pub(crate) struct DecoPress {
    pub touch: Option<i32>,
    pub id: u32,
    pub button: Option<Btn>,
    /// Where it landed.
    pub start: Point<f64, Logical>,
    /// The press has done its job (a double-click toggled maximise, a move started): no move
    /// starts from it.
    pub spent: bool,
}

/// What the image of a bar depends on.
#[derive(Debug, Clone, PartialEq)]
pub(crate) struct DecoKey {
    /// The right part (the three buttons) rather than the left (background and title).
    right: bool,
    /// The image's width (a bucket for the left part).
    w: u32,
    h: u32,
    title: String,
    focused: bool,
    maximized: bool,
    dark: bool,
}

#[derive(Default)]
pub(crate) struct DecoState {
    pub cache: HashMap<u32, (DecoKey, Arc<DecoImage>)>,
    pub press: Option<DecoPress>,
    pub last_click: Option<(std::time::Instant, u32)>,
    pub next_image: u64,
    /// Touches and buttons that went down on a bar while another press held it: their moves and
    /// releases are the bar's too.
    pub swallowed_touch: Vec<i32>,
    pub swallowed_btn: Vec<u32>,
}

/// Which button of a bar `width` wide is at `x` (bar-local), None: the title.
pub fn button_at(width: i32, x: i32) -> Option<Btn> {
    if x >= width - BTN_W {
        Some(Btn::Close)
    } else if x >= width - 2 * BTN_W {
        Some(Btn::Maximize)
    } else if x >= width - 3 * BTN_W {
        Some(Btn::Minimize)
    } else {
        None
    }
}

/// The width (px) of the image the left part of a bar `visible` px wide is cut from: the next
/// bucket up.
pub fn left_image_width(visible: i32) -> u32 {
    (visible.max(1) as u32).div_ceil(BUCKET) * BUCKET
}

/// The bar's width: the window's, but within the screen (a window wider than it, its minimum
/// size, keeps the buttons on the screen) and never narrower than the three buttons.
pub fn bar_width(window_w: i32, x: i32, output_w: i32) -> i32 {
    window_w.min(output_w - x).max(3 * BTN_W)
}

/// Clients known to draw a frame of their own, which is then told server-side when it bound
/// xdg-decoration but did not ask for either (one that asks for client-side keeps its frame: a
/// frameless editor, a PWA with window-controls overlay). Chromium draws caption buttons from
/// GTK's layout, which a session without GNOME's settings leaves empty or close-only. The app id
/// is a plain name (`chromium`, `code-oss`) or reverse-DNS (`org.chromium.Chromium`).
pub fn wants_server_bar(app_id: &str) -> bool {
    const KNOWN: [&str; 9] = ["chromium", "google-chrome", "chrome", "brave", "vivaldi", "microsoft-edge", "opera", "code", "electron"];
    let a = app_id.to_ascii_lowercase();
    let hit = |a: &str, p: &str| a == p || a.starts_with(&format!("{p}-")) || a.starts_with(&format!("{p}."));
    KNOWN.iter().any(|p| hit(&a, p) || (a.contains('.') && a.split('.').skip(1).any(|seg| hit(seg, p))))
}

/// What a window says about its title bar, for [`bar_wanted`].
#[derive(Clone, Copy, Debug)]
pub enum BarAsk {
    /// A Wayland toplevel; `server`: it took server-side decorations.
    Wayland { server: bool },
    /// An X11 window. `client_drawn`: its Motif hints ask for no decorations (it draws its own
    /// frame or none: GTK header bars, splash screens). `override_redirect`: menus, tooltips,
    /// drop-downs. `framed_type`: a normal window, a dialog, or one with no type.
    X11 { client_drawn: bool, override_redirect: bool, framed_type: bool },
}

/// Whether a window on Kestrel's own desktop gets Kestrel's title bar: a Wayland window that took
/// server-side decorations, and an X11 window (Kestrel is also the X window manager, and draws the
/// only frame X11 windows get) that is not a menu or tooltip, does not draw its own frame and is
/// a normal window or a dialog; never while fullscreen.
fn x11_bar_ask(x: &smithay::xwayland::X11Surface) -> BarAsk {
    use smithay::xwayland::xwm::WmWindowType as T;
    BarAsk::X11 {
        client_drawn: x.is_decorated(),
        override_redirect: x.is_override_redirect(),
        // the desktop (a window of the desktop type) is not framed
        framed_type: matches!(x.window_type(), None | Some(T::Normal) | Some(T::Dialog)),
    }
}

pub fn bar_wanted(ask: BarAsk, fullscreen: bool) -> bool {
    !fullscreen
        && match ask {
            BarAsk::Wayland { server } => server,
            BarAsk::X11 { client_drawn, override_redirect, framed_type } => !client_drawn && !override_redirect && framed_type,
        }
}

impl Kestrel {
    /// Server-side bars are the compositor's job on the one-window desktop only.
    pub(crate) fn ssd_enabled(&self) -> bool {
        !self.per_app && !self.nested && !self.touch
    }

    /// Whether window `i` has a bar now.
    pub fn window_ssd(&self, i: usize) -> bool {
        let w = &self.windows[i];
        let ask = match &w.kind {
            Kind::Wayland(t) => BarAsk::Wayland { server: w.deco_server || (!w.deco_client_asked && self.kde_frameless(t.wl_surface())) },
            Kind::X11(x) => x11_bar_ask(x),
        };
        self.ssd_enabled() && bar_wanted(ask, w.has_state(TState::Fullscreen))
    }

    /// Whether an X11 window about to be mapped gets Kestrel's bar (as [`Self::window_ssd`] will
    /// say once it is in the window list).
    pub(crate) fn x11_ssd(&self, x: &smithay::xwayland::X11Surface) -> bool {
        self.ssd_enabled() && bar_wanted(x11_bar_ask(x), x.is_fullscreen())
    }

    /// The bar's rectangle: above the window geometry, output coordinates.
    pub(crate) fn bar_rect(&self, i: usize) -> Option<Rectangle<i32, Logical>> {
        let s = self.windows[i].wl_surface()?;
        let r = self.window_rect(&s)?;
        // a window wider than the screen (its minimum size) keeps the buttons on the screen
        let w = bar_width(r.size.w, r.loc.x, self.output_size().w);
        Some(Rectangle::new((r.loc.x, r.loc.y - BAR_H).into(), (w, BAR_H).into()))
    }

    /// The bars of the visible windows, with the index of the layer each goes under. A bar is two
    /// images side by side: the left (background and title, drawn in [`BUCKET`]s of width and
    /// cropped to fit, so resizing a window rarely draws a new one) and the right (the three
    /// buttons, a fixed size). `raised`: a window the window switcher shows on top, whose
    /// workspace is the one shown and which has its bar even when minimised.
    pub(crate) fn build_decos(&self, scene: &Scene, raised: Option<u32>) -> Vec<SceneDeco> {
        let mut out = Vec::new();
        if !self.ssd_enabled() {
            return out;
        }
        let ws = raised.and_then(|id| self.windows.iter().find(|w| w.id == id)).map(|w| w.workspace).unwrap_or(self.workspaces.active);
        let focused = self.seat.get_keyboard().and_then(|k| k.current_focus());
        let k = scene.scale;
        let mut cache = self.deco.borrow_mut();
        let px = |v: i32| (v as f64 * k).round() as i32;
        for i in 0..self.windows.len() {
            let w = &self.windows[i];
            if !(w.mapped && ((!w.minimized && w.workspace == ws) || Some(w.id) == raised)) || !self.window_ssd(i) {
                continue;
            }
            let (Some(root), Some(rect)) = (w.wl_surface(), self.bar_rect(i)) else { continue };
            let Some(before) = scene.layers.iter().position(|l| l.surface == root.id()) else { continue };
            let h = (BAR_H as f64 * k).round().max(1.0) as u32;
            let (is_focused, maximized) = (focused.as_ref().map(|f| w.is(f)).unwrap_or(false), w.has_state(TState::Maximized));
            let title = w.title_and_app_id().0;
            let lw = rect.size.w - 3 * BTN_W;
            let right_x = rect.loc.x + lw;
            // visible widths in px: the two parts meet at one pixel edge
            let (x0, x1, x2) = (px(rect.loc.x), px(right_x), px(rect.loc.x + rect.size.w));
            let parts = [
                // (right part, image width, visible width, rectangle)
                (false, left_image_width(x1 - x0), (x1 - x0).max(0) as u32, Rectangle::new(rect.loc, (lw, BAR_H).into())),
                (true, px(3 * BTN_W).max(1) as u32, (x2 - x1).max(0) as u32, Rectangle::new((right_x, rect.loc.y).into(), (3 * BTN_W, BAR_H).into())),
            ];
            for (right, img_w, crop_w, dst) in parts {
                if crop_w == 0 || dst.size.w <= 0 {
                    continue;
                }
                let key = DecoKey { right, w: img_w, h, title: if right { String::new() } else { title.clone() }, focused: is_focused, maximized, dark: self.dark };
                let ckey = w.id * 2 + right as u32;
                let entry = cache.cache.entry(ckey).or_insert_with(|| (DecoKey { w: 0, ..key.clone() }, Arc::new(DecoImage::default())));
                if entry.0 != key {
                    cache.next_image += 1;
                    let id = cache.next_image;
                    let pixels = render(&key, k);
                    let entry = cache.cache.get_mut(&ckey).unwrap();
                    *entry = (key.clone(), Arc::new(DecoImage { id, w: key.w, h: key.h, pixels }));
                }
                let img = cache.cache[&ckey].1.clone();
                out.push(SceneDeco { key: ckey, root: 0, before, order: 0, dst, crop_w: crop_w.min(img.w), img });
            }
        }
        // during a window switch bars of windows shown for a moment come back: they are kept
        if self.switcher.active.is_none() {
            let live: Vec<u32> = out.iter().map(|d| d.key).collect();
            cache.cache.retain(|id, _| live.contains(id));
        }
        out
    }

    /// The topmost window whose bar holds `p` (None when another window or a panel covers it).
    fn bar_at(&self, p: Point<f64, Logical>) -> Option<(usize, Rectangle<i32, Logical>)> {
        let ws = self.workspaces.active;
        let covering = self.surface_under(p).and_then(|(s, _)| {
            let mut root = s;
            while let Some(parent) = smithay::wayland::compositor::get_parent(&root) {
                root = parent;
            }
            Some(root)
        });
        let cover_idx = covering.as_ref().and_then(|r| self.window_index(r));
        let covered_by_layer = covering.as_ref().map(|r| {
            smithay::desktop::layer_map_for_output(&self.output)
                .layer_for_surface(r, smithay::desktop::WindowSurfaceType::TOPLEVEL)
                .map(|l| matches!(l.layer(), smithay::wayland::shell::wlr_layer::Layer::Top | smithay::wayland::shell::wlr_layer::Layer::Overlay))
                .unwrap_or(false)
        }) == Some(true);
        if covered_by_layer {
            return None;
        }
        for i in (0..self.windows.len()).rev() {
            let w = &self.windows[i];
            if !(w.mapped && !w.minimized && w.workspace == ws) || !self.window_ssd(i) {
                continue;
            }
            let Some(rect) = self.bar_rect(i) else { continue };
            if rect.to_f64().contains(p) {
                // a window above this one that holds p hides the bar
                if cover_idx.map(|c| c > i).unwrap_or(false) {
                    return None;
                }
                return Some((i, rect));
            }
        }
        None
    }

    /// The window of a bar-decorated one-window desktop whose resize band holds `p`, and the
    /// edge: the topmost resizable window (not maximized, fullscreen or fixed-size) with nothing
    /// above it at `p`.
    pub fn edge_at(&self, p: Point<f64, Logical>) -> Option<(usize, ResizeEdge)> {
        if !self.ssd_enabled() {
            return None;
        }
        let ws = self.workspaces.active;
        for i in (0..self.windows.len()).rev() {
            let w = &self.windows[i];
            if !(w.mapped && !w.minimized && w.workspace == ws) || !self.window_ssd(i) {
                continue;
            }
            let (Some(bar), Some(s)) = (self.bar_rect(i), w.wl_surface()) else { continue };
            let Some(win) = self.window_rect(&s) else { continue };
            let frame = Rectangle::new(bar.loc, (win.size.w, win.size.h + BAR_H).into());
            let Some(edge) = edge_zone(frame, p) else { continue };
            if w.has_state(TState::Maximized) || w.is_fixed_size() {
                return None;
            }
            // a window or panel above this one that holds p hides its band
            let above = self.surface_under(p).and_then(|(s, _)| {
                let mut root = s;
                while let Some(parent) = smithay::wayland::compositor::get_parent(&root) {
                    root = parent;
                }
                Some(root)
            });
            if above.as_ref().map(|r| self.window_index(r).map(|c| c > i).unwrap_or(true) && !w.is(r)).unwrap_or(false) {
                return None;
            }
            if self.bar_at(p).map(|(b, _)| b > i).unwrap_or(false) {
                return None;
            }
            return Some((i, edge));
        }
        None
    }

    /// Hover at `p` (mouse): the host shows the resize cursor over a band, and the client's own
    /// again after it. True while over a band (no client sees the pointer there).
    pub(crate) fn edge_hover_update(&mut self, p: Point<f64, Logical>) -> bool {
        let hit = self.edge_at(p).map(|(_, e)| e);
        if hit == self.edge_hover {
            return hit.is_some();
        }
        self.edge_hover = hit;
        match hit {
            Some(e) => self.show_host_cursor(edge_cursor(e)),
            None => self.restore_host_cursor(),
        }
        self.mark_dirty();
        hit.is_some()
    }

    /// A press (mouse button 1 or a touch) at `p`: true when it landed on a bar and is ours.
    pub(crate) fn deco_down(&mut self, p: Point<f64, Logical>, touch: Option<i32>) -> bool {
        if !self.ssd_enabled() {
            return false;
        }
        // a mouse press on a frame edge starts a resize (a finger does not: no new touch behaviour)
        if touch.is_none() && self.cursor_visible && self.deco.borrow().press.is_none() {
            if let Some((i, edge)) = self.edge_at(p) {
                if let Some(surface) = self.windows[i].wl_surface() {
                    self.dismiss_popups();
                    self.raise(&surface);
                    self.focus(Some(&surface));
                    self.start_resize(&surface, edge);
                    return true;
                }
            }
        }
        let Some((i, rect)) = self.bar_at(p) else { return false };
        if self.deco.borrow().press.is_some() {
            // another press holds the bar: this one is the bar's too, and no window's
            let mut d = self.deco.borrow_mut();
            match touch {
                Some(t) => d.swallowed_touch.push(t),
                None => d.swallowed_btn.push(crate::input::BTN_LEFT),
            }
            return true;
        }
        let Some(surface) = self.windows[i].wl_surface() else { return false };
        let id = self.windows[i].id;
        self.dismiss_popups();
        self.raise(&surface);
        self.focus(Some(&surface));
        let button = button_at(rect.size.w, (p.x - rect.loc.x as f64) as i32);
        let mut press = DecoPress { touch, id, button, start: p, spent: false };
        if button.is_none() {
            // a double-click toggles maximise; a single press only arms a move, which starts
            // after MOVE_SLOP of travel (`deco_motion`): a press on a maximised window's bar
            // leaves it maximised
            let now = std::time::Instant::now();
            let double = matches!(self.deco.borrow().last_click, Some((t, w)) if w == id && now.duration_since(t).as_millis() < DOUBLE_MS);
            if double {
                self.deco.borrow_mut().last_click = None;
                press.spent = true;
                let max = self.windows[i].has_state(TState::Maximized);
                self.set_maximized(&surface, !max);
            } else {
                self.deco.borrow_mut().last_click = Some((now, id));
            }
        }
        self.deco.borrow_mut().press = Some(press);
        true
    }

    /// Motion of the pointer or finger `touch` that pressed a bar's title: past the slop it
    /// starts moving the window (the caller then runs the grab's motion).
    pub(crate) fn deco_motion(&mut self, p: Point<f64, Logical>, touch: Option<i32>) {
        let press = match self.deco.borrow().press.clone() {
            Some(pr) if pr.touch == touch && pr.button.is_none() && !pr.spent => pr,
            _ => return,
        };
        let d = p - press.start;
        if d.x.hypot(d.y) < MOVE_SLOP {
            return;
        }
        if let Some(pr) = self.deco.borrow_mut().press.as_mut() {
            pr.spent = true;
        }
        self.deco.borrow_mut().last_click = None;
        let Some(surface) = self.windows.iter().find(|w| w.id == press.id).and_then(|w| w.wl_surface()) else { return };
        self.start_move_at(&surface, press.start, touch);
    }

    /// The release that ends a press `deco_down` took; true when it was ours.
    pub(crate) fn deco_release(&mut self, touch: Option<i32>) -> bool {
        {
            let mut d = self.deco.borrow_mut();
            let swallowed = match touch {
                Some(t) => d.swallowed_touch.iter().position(|x| *x == t).map(|n| d.swallowed_touch.remove(n)).is_some(),
                None => d.swallowed_btn.iter().position(|x| *x == crate::input::BTN_LEFT).map(|n| d.swallowed_btn.remove(n)).is_some(),
            };
            if swallowed {
                return true;
            }
        }
        let press = match self.deco.borrow().press.clone() {
            Some(p) if p.touch == touch => p,
            _ => return false,
        };
        self.deco.borrow_mut().press = None;
        self.grab_end(touch);
        let Some(btn) = press.button else { return true };
        let Some(i) = self.windows.iter().position(|w| w.id == press.id) else { return true };
        // a mouse release must still be on the button; a finger that moved off it cancels too
        let at = match touch {
            Some(t) => self.touch_points.iter().find(|(id, _)| *id == t).map(|(_, p)| *p),
            None => Some(self.pointer_loc),
        };
        if let (Some(at), Some(rect)) = (at, self.bar_rect(i)) {
            if !rect.to_f64().contains(at) || button_at(rect.size.w, (at.x - rect.loc.x as f64) as i32) != Some(btn) {
                return true;
            }
        }
        let Some(surface) = self.windows[i].wl_surface() else { return true };
        match btn {
            Btn::Close => self.windows[i].close(),
            Btn::Maximize => {
                let max = self.windows[i].has_state(TState::Maximized);
                self.set_maximized(&surface, !max);
            }
            Btn::Minimize => self.set_minimized(&surface, true),
        }
        true
    }

    /// Forgets a press and everything swallowed with it: the input was interrupted (a touch
    /// cancel, the window lost focus) or the bars went away, and no release may come.
    pub(crate) fn deco_cancel(&mut self) {
        let press = {
            let mut d = self.deco.borrow_mut();
            d.swallowed_touch.clear();
            d.swallowed_btn.clear();
            d.last_click = None;
            d.press.take()
        };
        if let Some(p) = press {
            self.grab_end(p.touch);
        }
    }

    /// Motion of a finger that pressed a bar (or went down on one under another press): nothing
    /// for the client.
    pub(crate) fn deco_touch_swallow(&self, id: i32) -> bool {
        let d = self.deco.borrow();
        matches!(&d.press, Some(p) if p.touch == Some(id)) || d.swallowed_touch.contains(&id)
    }

    /// A button other than the first (or the first, during another press) at a bar: the bar's.
    /// `pressed`: the button went down; else it came up. True when it is not for any client.
    pub(crate) fn deco_swallow_button(&mut self, button: u32, pressed: bool) -> bool {
        if !self.ssd_enabled() {
            return false;
        }
        if pressed {
            if self.bar_at(self.pointer_loc).is_some() {
                self.deco.borrow_mut().swallowed_btn.push(button);
                return true;
            }
            return false;
        }
        let mut d = self.deco.borrow_mut();
        match d.swallowed_btn.iter().position(|b| *b == button) {
            Some(n) => {
                d.swallowed_btn.remove(n);
                true
            }
            None => false,
        }
    }

    /// Whether the pointer at `p` is over a bar or a resize band or holds a press on a bar: hover,
    /// scroll and motion there are for no client.
    pub(crate) fn deco_covers_pointer(&self, p: Point<f64, Logical>) -> bool {
        self.ssd_enabled() && (self.edge_hover.is_some() || matches!(&self.deco.borrow().press, Some(pr) if pr.touch.is_none()) || self.bar_at(p).is_some())
    }

    /// Android's dark mode: the bars follow it.
    pub fn set_dark(&mut self, on: bool) {
        if self.dark != on {
            self.dark = on;
            self.mark_dirty();
        }
    }
}

// ---- drawing ----

pub(crate) fn font() -> Option<&'static FontVec> {
    static FONT: OnceLock<Option<FontVec>> = OnceLock::new();
    FONT.get_or_init(|| {
        for p in [
            "/system/fonts/Roboto-Regular.ttf",
            "/system/fonts/RobotoStatic-Regular.ttf",
            "/system/fonts/Roboto[wdth,wght].ttf",
            "/system/fonts/SamsungOne-400.ttf",
            "/system/fonts/NotoSans-Regular.ttf",
            "/system/fonts/DroidSans.ttf",
        ] {
            if let Ok(data) = std::fs::read(p) {
                if let Ok(f) = FontVec::try_from_vec(data) {
                    return Some(f);
                }
            }
        }
        None
    })
    .as_ref()
}

pub(crate) struct Canvas {
    pub w: usize,
    pub h: usize,
    /// Premultiplied BGRA.
    pub px: Vec<u8>,
}

impl Canvas {
    /// Blends `rgb` (0xRRGGBB) at coverage `c` (0..1) over pixel (x, y).
    pub(crate) fn blend(&mut self, x: i32, y: i32, rgb: u32, c: f64) {
        if x < 0 || y < 0 || x as usize >= self.w || y as usize >= self.h || c <= 0.0 {
            return;
        }
        let c = c.min(1.0);
        let o = (y as usize * self.w + x as usize) * 4;
        let (r, g, b) = (((rgb >> 16) & 255) as f64, ((rgb >> 8) & 255) as f64, (rgb & 255) as f64);
        let inv = 1.0 - c;
        self.px[o] = (b * c + self.px[o] as f64 * inv).round() as u8;
        self.px[o + 1] = (g * c + self.px[o + 1] as f64 * inv).round() as u8;
        self.px[o + 2] = (r * c + self.px[o + 2] as f64 * inv).round() as u8;
        self.px[o + 3] = (255.0 * c + self.px[o + 3] as f64 * inv).round() as u8;
    }

    /// A line segment of width `t` with round caps, anti-aliased.
    pub(crate) fn line(&mut self, x0: f64, y0: f64, x1: f64, y1: f64, t: f64, rgb: u32) {
        let pad = t + 1.0;
        let (minx, maxx) = (x0.min(x1) - pad, x0.max(x1) + pad);
        let (miny, maxy) = (y0.min(y1) - pad, y0.max(y1) + pad);
        let (dx, dy) = (x1 - x0, y1 - y0);
        let len2 = (dx * dx + dy * dy).max(1e-9);
        for y in miny.floor() as i32..=maxy.ceil() as i32 {
            for x in minx.floor() as i32..=maxx.ceil() as i32 {
                let (px, py) = (x as f64 + 0.5, y as f64 + 0.5);
                let u = (((px - x0) * dx + (py - y0) * dy) / len2).clamp(0.0, 1.0);
                let (cx, cy) = (x0 + u * dx, y0 + u * dy);
                let d = ((px - cx).powi(2) + (py - cy).powi(2)).sqrt();
                self.blend(x, y, rgb, (t / 2.0 + 0.5 - d).clamp(0.0, 1.0));
            }
        }
    }
}

/// One part of a bar's pixels: premultiplied BGRA, `key.w` x `key.h`, drawn at output scale `k`.
/// The left part holds the background and the title (cut to fit the bucket's narrowest window),
/// the right part the three buttons.
fn render(key: &DecoKey, k: f64) -> Vec<u8> {
    let (w, h) = (key.w as usize, key.h as usize);
    let mut c = Canvas { w, h, px: vec![0; w * h * 4] };
    let (bg, fg, dim) = if key.dark {
        (if key.focused { 0x2E2E33 } else { 0x26262A }, 0xE8E8EC, 0x9A9AA0)
    } else {
        (if key.focused { 0xE6E6EB } else { 0xF0F0F4 }, 0x1C1C21, 0x6A6A70)
    };
    let text = if key.focused { fg } else { dim };
    // background with rounded top corners (square when maximized)
    let r = if key.maximized { 0.0 } else { CORNER * k };
    for y in 0..h {
        for x in 0..w {
            let (px, py) = (x as f64 + 0.5, y as f64 + 0.5);
            let mut cov = 1.0;
            if r > 0.0 && py < r {
                let cx = if !key.right && px < r { r } else if key.right && px > w as f64 - r { w as f64 - r } else { px };
                if cx != px {
                    let d = ((px - cx).powi(2) + (py - r).powi(2)).sqrt();
                    cov = (r - d + 0.5).clamp(0.0, 1.0);
                }
            }
            c.blend(x as i32, y as i32, bg, cov);
        }
    }
    // a hairline under the bar
    for x in 0..w {
        c.blend(x as i32, h as i32 - 1, if key.dark { 0x000000 } else { 0x9A9AA2 }, 0.35);
    }
    // buttons: minimise, maximise (restore when maximized), close
    let bw = w as f64 / 3.0;
    let (cy, half, t) = (h as f64 / 2.0, 6.0 * k, 1.6 * k);
    let x_close = w as f64 - bw / 2.0;
    let x_max = x_close - bw;
    let x_min = x_max - bw;
    if key.right {
    c.line(x_min - half, cy, x_min + half, cy, t, text);
    if key.maximized {
        let s = half * 0.8;
        // two squares: the front one and the back one's visible corner
        c.line(x_max - s, cy - s + 2.0 * k, x_max + s - 2.0 * k, cy - s + 2.0 * k, t, text);
        c.line(x_max + s - 2.0 * k, cy - s + 2.0 * k, x_max + s - 2.0 * k, cy + s, t, text);
        c.line(x_max + s - 2.0 * k, cy + s, x_max - s, cy + s, t, text);
        c.line(x_max - s, cy + s, x_max - s, cy - s + 2.0 * k, t, text);
        c.line(x_max - s + 2.0 * k, cy - s + 2.0 * k, x_max - s + 2.0 * k, cy - s, t, text);
        c.line(x_max - s + 2.0 * k, cy - s, x_max + s, cy - s, t, text);
        c.line(x_max + s, cy - s, x_max + s, cy + s - 2.0 * k, t, text);
        c.line(x_max + s, cy + s - 2.0 * k, x_max + s - 2.0 * k, cy + s - 2.0 * k, t, text);
    } else {
        c.line(x_max - half, cy - half, x_max + half, cy - half, t, text);
        c.line(x_max + half, cy - half, x_max + half, cy + half, t, text);
        c.line(x_max + half, cy + half, x_max - half, cy + half, t, text);
        c.line(x_max - half, cy + half, x_max - half, cy - half, t, text);
    }
    c.line(x_close - half * 0.85, cy - half * 0.85, x_close + half * 0.85, cy + half * 0.85, t, text);
    c.line(x_close - half * 0.85, cy + half * 0.85, x_close + half * 0.85, cy - half * 0.85, t, text);
    }
    // title
    if let Some(f) = font().filter(|_| !key.right) {
        let px = 14.0 * k as f32;
        let sf = f.as_scaled(PxScale::from(px));
        let avail = (w as f64 - BUCKET as f64 - 28.0 * k).max(0.0);
        let base = cy + (sf.ascent() as f64 + sf.descent() as f64) / 2.0;
        draw_text(&mut c, &key.title, 14.0 * k, base, px, avail, text);
    }
    c.px
}

/// The width (px) of `text` in the compositor's font at `px` pixels (0 without a font).
pub(crate) fn text_width(text: &str, px: f32) -> f64 {
    let Some(f) = font() else { return 0.0 };
    let sf = f.as_scaled(PxScale::from(px));
    text.chars().map(|ch| sf.h_advance(sf.glyph_id(ch)) as f64).sum()
}

/// Draws one line of `text` in the compositor's font at `px` pixels, starting at `x` on
/// `baseline`, cut with an ellipsis to `max_w` px. False when the font has no glyph for any of
/// its characters (or there is no font): nothing readable was drawn.
pub(crate) fn draw_text(c: &mut Canvas, text: &str, x: f64, baseline: f64, px: f32, max_w: f64, rgb: u32) -> bool {
    let Some(f) = font() else { return false };
    let scale = PxScale::from(px);
    let sf = f.as_scaled(scale);
    let mut chars: Vec<(char, f64)> = text.chars().map(|ch| (ch, sf.h_advance(sf.glyph_id(ch)) as f64)).collect();
    let drawable = chars.iter().any(|(ch, _)| !ch.is_whitespace() && f.glyph_id(*ch).0 != 0);
    let mut width: f64 = chars.iter().map(|c| c.1).sum();
    if width > max_w {
        let ell = sf.h_advance(sf.glyph_id('\u{2026}')) as f64;
        while let Some((_, a)) = chars.last().copied().filter(|_| width + ell > max_w) {
            chars.pop();
            width -= a;
        }
        chars.push(('\u{2026}', ell));
    }
    let mut x = x;
    for (ch, adv) in chars {
        let id = sf.glyph_id(ch);
        // glyphs are drawn once per size and quarter-pixel position, then copied
        let (fx, fy) = ((x * 4.0).round() / 4.0, (baseline * 4.0).round() / 4.0);
        let (ix, iy) = (fx.floor(), fy.floor());
        let key = (id.0, px.to_bits(), ((fx - ix) * 4.0) as u8, ((fy - iy) * 4.0) as u8);
        let glyph = GLYPHS.with(|g| {
            let mut g = g.borrow_mut();
            if g.len() > 4096 {
                g.clear();
            }
            g.entry(key)
                .or_insert_with(|| {
                    let pos = ab_glyph::point((fx - ix) as f32, (fy - iy) as f32);
                    f.outline_glyph(id.with_scale_and_position(scale, pos)).map(|o| {
                        let b = o.px_bounds();
                        let (w, h) = (b.width() as usize, b.height() as usize);
                        let mut cov = vec![0u8; w * h];
                        o.draw(|gx, gy, v| {
                            if let Some(p) = cov.get_mut(gy as usize * w + gx as usize) {
                                *p = (v.clamp(0.0, 1.0) * 255.0).round() as u8;
                            }
                        });
                        std::rc::Rc::new((b.min.x as i32, b.min.y as i32, w, cov))
                    })
                })
                .clone()
        });
        if let Some(gl) = glyph {
            let (dx, dy, w, cov) = &*gl;
            for (i, v) in cov.iter().enumerate().filter(|(_, v)| **v > 0) {
                c.blend(ix as i32 + dx + (i % w) as i32, iy as i32 + dy + (i / w) as i32, rgb, *v as f64 / 255.0);
            }
        }
        x += adv;
    }
    drawable
}

type Glyph = Option<std::rc::Rc<(i32, i32, usize, Vec<u8>)>>;
thread_local! {
    /// Drawn glyphs: (glyph, size, quarter-pixel x and y) → offset from the pen, width, coverage.
    static GLYPHS: std::cell::RefCell<HashMap<(u16, u32, u8, u8), Glyph>> = std::cell::RefCell::new(HashMap::new());
}
