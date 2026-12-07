//! The window switcher (Alt+Tab) on Kestrel's own desktop (XFCE and the Touch shell).
//!
//! Kestrel keeps the windows' recently-used order. Alt+Tab starts a switch: from then until it
//! ends no client has the keyboard (the focus is cleared on the seat directly, so windows keep
//! their activated look and the panel hears nothing), and no key, click or touch reaches a
//! window. Each Tab, Shift+Tab or arrow moves the selection; letting go of Alt picks the selected
//! window, Esc (or losing Android's focus) gives the focus back as it was. The picture, a panel
//! of tiles drawn by the compositor (switcher_draw.rs), shows only once Alt has been held for a
//! moment, so a quick Alt+Tab switches without anything flashing.
//!
//! A switch can also be opened by touch (the quick panel's Switch windows button): its picture
//! shows at once with the first entry selected, and it stays open with no key held until a tile
//! is tapped or it is cancelled. Letting go of Alt does not end it (Alt did not open it); Tab and
//! the arrows move the selection, Enter picks the selected window, Esc cancels.
//!
//! Keys: only the keys whose press the switcher took have their release taken; every other
//! release is forwarded (to no one, while the focus is cleared), and so are presses of modifiers,
//! so the keys Smithay tells the window that gets the focus at the end are the keys really held.

use smithay::{
    input::{
        keyboard::{KeysymHandle, ModifiersState},
        pointer::MotionEvent,
    },
    reexports::{calloop::RegistrationToken, wayland_server::{protocol::wl_surface::WlSurface, Resource}},
    utils::{Logical, Point, SERIAL_COUNTER},
    backend::input::InputTime,
};

use crate::state::Kestrel;

/// Shift, Ctrl, Alt and Super (left and right), Caps Lock and Num Lock (evdev codes).
const MODIFIER_CODES: [u32; 10] = [42, 54, 29, 97, 56, 100, 125, 126, 58, 69];

/// The scene key of the switcher's panel.
pub const SWITCHER_KEY: u32 = 0xFFFF_FF10;
/// The scene key of the selected tile, drawn over the panel.
pub const SELECTION_KEY: u32 = 0xFFFF_FF15;
/// The scene keys of the outline around the selected window (top, bottom, left, right).
pub const FRAME_KEYS: [u32; 4] = [0xFFFF_FF11, 0xFFFF_FF12, 0xFFFF_FF13, 0xFFFF_FF14];
/// The scene keys of the line in the selection's text colour just inside that outline (it shows
/// the outline on window colours close to the selection's).
pub const FRAME_LINE_KEYS: [u32; 4] = [0xFFFF_FF16, 0xFFFF_FF17, 0xFFFF_FF18, 0xFFFF_FF19];
/// How thick that outline and the line inside it are (logical units).
const FRAME_W: i32 = 3;
const FRAME_LINE_W: i32 = 2;
/// How often what the session's helper wrote is looked at while a switch is on (ms).
const FEED_EVERY: u32 = 250;
/// Time given to making window pictures in each frame while pictures of the rows in view are
/// missing (ms). The picture first shows once they are all made (so none pops in), or when it
/// has waited [`PICS_HOLD_MS`] after it was due (with icons for the rest). Pictures that took
/// longer than [`PICS_SAME_FRAME_MS`] to make show in the next frame, which makes none.
const PICS_FRAME_MS: f64 = 8.0;
const PICS_HOLD_MS: f64 = 220.0;
const PICS_SAME_FRAME_MS: f64 = 3.0;
/// Time given to them in a frame while the picture waits for them (nothing of it shows yet).
const PICS_HELD_FRAME_MS: f64 = 14.0;

/// How the switcher lists and shows windows (xfwm4's cycling options, at xfwm4's defaults).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Options {
    /// Minimised windows are listed.
    pub hidden: bool,
    /// Minimised windows take their place in the recently-used order (else they come last).
    pub minimized_mru: bool,
    /// Windows of every workspace are listed (else only the shown one's).
    pub workspaces: bool,
    /// One entry per application (its most recently used window).
    pub apps_only: bool,
    /// A list instead of the grid.
    pub list: bool,
    /// An outline around the selected window while cycling.
    pub frame: bool,
    /// The selected window drawn above the others while cycling.
    pub raise: bool,
    /// Window pictures in place of icons.
    pub preview: bool,
}

impl Default for Options {
    fn default() -> Self {
        Options { hidden: true, minimized_mru: false, workspaces: false, apps_only: false, list: false, frame: true, raise: false, preview: true }
    }
}

/// What a key asked for, run after the keyboard has finished with the key (the filter that sees
/// it cannot change the keyboard focus).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Act {
    /// Alt+Tab with no switch: start one, the selection moving this way (+1 or -1).
    Start(i32),
    /// Move the selection by this many entries.
    Step(i32),
    /// Move the selection by a row of the grid, this way.
    Row(i32),
    /// Ask the selected window to close.
    Close,
    Cancel,
    Commit,
}

/// A held Tab or arrow: it moves again at `next` (ms).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct Repeat {
    pub code: u32,
    pub delta: i32,
    pub row: bool,
    pub next: u32,
}

/// A switch under way.
#[derive(Debug, Clone)]
pub(crate) struct Switch {
    /// Window ids, in the order shown.
    pub entries: Vec<u32>,
    pub selected: usize,
    /// The picture is shown.
    pub visible: bool,
    /// Opened by touch, not Alt+Tab: Alt's release does not end it, Enter picks.
    pub by_touch: bool,
    /// When the picture shows if Alt is still held (ms).
    pub show_at: Option<u32>,
    pub repeat: Option<Repeat>,
    /// What had the keyboard when the switch started (`Some(None)`: nothing had it).
    pub prev_focus: Option<Option<WlSurface>>,
    /// The focus asked for meanwhile (a window that closed hands it on), given at a cancel.
    pub pending_focus: Option<WlSurface>,
    /// Windows that opened during the switch, oldest first.
    pub opened: Vec<u32>,
    /// The first row of the grid shown (many windows: the rows scroll).
    pub scroll_row: usize,
    /// Every window id there was when the switch started (any other is one that opened since).
    pub seen: Vec<u32>,
    /// What the entries' titles and states were at the last check (a change redraws).
    pub sig: u64,
    /// The layout of the picture last built (clicks and taps are tested against it).
    pub layout: Option<crate::switcher_draw::Layout>,
    /// When what the session's helper wrote is looked at again (ms).
    pub feed_at: Option<u32>,
    /// When the picture was due (the delay's end, or a second Tab): the time from then to its
    /// first frame, and to the frame with the window pictures of the rows in view, is logged.
    pub due_at: Option<std::time::Instant>,
    /// What was logged of those: 0 nothing, 1 the first frame, 2 the window pictures too.
    pub logged: u8,
    /// The windows' pictures (previews), each taken once per switch when its row first shows:
    /// window id and picture (None: the window has none, its icon shows).
    pub thumbs: Vec<(u32, Option<std::sync::Arc<crate::switcher_draw::Pic>>)>,
    /// Windows whose picture the panel last drawn shows.
    pub thumbs_shown: Vec<u32>,
    /// Pictures of rows in view are still to be made (in the next frames).
    pub thumbs_pending: bool,
    /// The longest time making pictures took in one frame (ms).
    pub thumbs_max_ms: f64,
    /// When the next frame is asked for while pictures are still to be made (ms).
    pub thumbs_at: Option<u32>,
}

#[derive(Default)]
pub(crate) struct Switcher {
    /// Window ids, most recently focused first.
    pub mru: Vec<u32>,
    pub options: Options,
    pub active: Option<Switch>,
    pub pending_act: Option<Act>,
    /// Keys whose press the switcher took: their release is taken too.
    pub swallow_keys: Vec<u32>,
    /// Buttons whose release is the switcher's: those it took the press of, and those held when
    /// the switch started.
    pub swallow_buttons: Vec<u32>,
    /// Mouse buttons held now (every press and release passes here first).
    pub held_buttons: Vec<u32>,
    /// Fingers that went down during a switch, or were down when it started: their motion and
    /// lift are taken too.
    pub swallow_touch: Vec<i32>,
    /// A finger that went down on a tile: (finger, window id, where it is now).
    pub touch_press: Option<(i32, u32, Point<f64, Logical>)>,
    pub timer: Option<RegistrationToken>,
    /// The panel last drawn (every tile unselected): what it shows (a hash) and the image.
    pub image: Option<(u64, std::sync::Arc<crate::scene::DecoImage>)>,
    /// Panel pictures no longer shown (two at most): their memory is drawn in again once nothing
    /// else holds it (kept between switches: the picture of a switch's first frame is still in
    /// the last scene when the one with the window pictures is drawn).
    pub spare: Vec<std::sync::Arc<crate::scene::DecoImage>>,
    /// The selected tile last drawn, and the entry the pictures last showed selected.
    pub sel_image: Option<(u64, std::sync::Arc<crate::scene::DecoImage>)>,
    pub shown_sel: Option<usize>,
    /// The last scene drew a window on top that is not on top (the raise option).
    pub shown_raise: bool,
    /// The outline's one-colour images, and the colours they have.
    pub frame_images: Vec<(u32, std::sync::Arc<crate::scene::DecoImage>)>,
    /// In the Touch shell: how minimised windows last looked (taken as they were minimised),
    /// shown as their pictures; dropped when the window goes or the Touch shell is left.
    pub kept: std::collections::HashMap<u32, std::sync::Arc<crate::switcher_draw::Pic>>,
    pub next_image: u64,
    /// The scene being built redrew the picture, starting then (the draw time is logged once
    /// the backend has it).
    pub drawn_at: Option<std::time::Instant>,
    /// Pictures drawn in this switch (the first one's time is logged at info level), and the
    /// slowest (logged when the switch ends).
    pub draws: u32,
    pub draw_max_ms: f64,
    /// The pointer focus is to be picked again once the next scene is built.
    pub repick: bool,
    /// The focus being given is handed on (a window minimised or gone), not chosen: it does not
    /// enter the recently-used order.
    pub hand_on: bool,
    /// How long making one window picture took lately (ms; 0: not known yet).
    pub pic_ms: f64,
    /// Output pixels of the desktop's picture out of view at its top and bottom (the on-screen
    /// keyboard covers the bottom; the picture may be slid up above it).
    pub inset: (i32, i32),
    /// The options, colours, icons and titles from the session (switcher_feed.rs).
    pub feed: crate::switcher_feed::Feed,
}

impl Switcher {
    /// Keeps a panel picture's memory for a later one (the oldest kept goes).
    fn spare_keep(&mut self, img: std::sync::Arc<crate::scene::DecoImage>) {
        self.spare.push(img);
        if self.spare.len() > 2 {
            self.spare.remove(0);
        }
    }
}

/// What [`order`] needs of a window.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Info {
    pub id: u32,
    pub mapped: bool,
    pub listable: bool,
    pub workspace: usize,
    pub minimized: bool,
    pub app_key: String,
}

/// The switcher's entries: `infos` in stack order (bottom to top), `mru` most recent first,
/// `ws` the shown workspace. Listed are mapped, listable windows, on `ws` unless
/// `opts.workspaces`, minimised ones only with `opts.hidden` or in the Touch shell. Order: by
/// `mru`, windows not in it last (top of the stack first); minimised after the rest unless
/// `opts.minimized_mru`; with `opts.apps_only` the first window of each application (a window
/// with no app key is always its own entry).
pub fn order(infos: &[Info], mru: &[u32], opts: &Options, touch: bool, ws: usize) -> Vec<u32> {
    let mut list: Vec<(usize, &Info)> = infos
        .iter()
        .enumerate()
        .filter(|(_, w)| w.mapped && w.listable && (opts.workspaces || w.workspace == ws) && (!w.minimized || opts.hidden || touch))
        .collect();
    // (in the order: position in mru; else after it, top of the stack first)
    let rank = |(stack, w): &(usize, &Info)| match mru.iter().position(|m| *m == w.id) {
        Some(p) => (0usize, p),
        None => (1, infos.len() - stack),
    };
    list.sort_by_key(rank);
    if !opts.minimized_mru {
        // stable: each part keeps its order
        list.sort_by_key(|(_, w)| w.minimized);
    }
    let mut apps: Vec<&str> = Vec::new();
    let mut out = Vec::new();
    for (_, w) in list {
        if opts.apps_only && !w.app_key.is_empty() {
            if apps.contains(&w.app_key.as_str()) {
                continue;
            }
            apps.push(&w.app_key);
        }
        out.push(w.id);
    }
    out
}

/// `a` is at or after `b` on the wrapping millisecond clock.
fn reached(now: u32, at: u32) -> bool {
    (now.wrapping_sub(at) as i32) >= 0
}

/// The selection after moving `delta` rows in a grid of `n` entries, `cols` a row, from `sel`:
/// past the last row it comes back to the first, before the first it goes to the last (the
/// same column, or the last entry when that row is shorter).
fn row_step(sel: usize, delta: i32, n: usize, cols: usize) -> usize {
    let cols = cols.max(1);
    if n == 0 {
        return 0;
    }
    if delta > 0 {
        if sel + cols < n { sel + cols } else { sel % cols }
    } else if sel >= cols {
        sel - cols
    } else {
        let last_row = (n - 1) / cols * cols;
        let t = last_row + sel;
        if t < n { t } else if t >= cols { t - cols } else { n - 1 }
    }
}

impl Kestrel {
    /// Whether Alt+Tab starts a switch: on the one desktop (not per-app windows, not a nested
    /// desktop filling the screen) while no layer surface holds the keyboard exclusively.
    pub(crate) fn switcher_wanted(&self) -> bool {
        !self.per_app && !self.nested && self.excl_layer_alive().is_none()
    }

    /// The options in effect: in the Touch shell minimised windows are always listed, and there
    /// is no frame and no raise.
    pub(crate) fn switcher_opts(&self) -> Options {
        let mut o = self.switcher.options;
        if self.touch {
            o.hidden = true;
            o.frame = false;
            o.raise = false;
        }
        o
    }

    /// The window drawn above the others while the picture shows (the raise option), if any.
    /// Only the scene follows it: no window, focus or workspace state changes until a pick.
    pub(crate) fn switcher_show(&self) -> Option<u32> {
        let sw = self.switcher.active.as_ref().filter(|s| s.visible)?;
        if !self.switcher_opts().raise {
            return None;
        }
        sw.entries.get(sw.selected).copied()
    }

    /// The outline around the selected window (the frame option), when the picture shows and
    /// that window is in `scene`: four strips just inside its rectangle, title bar included,
    /// above every window, under layer `at` (the first panel above the windows; the top of the
    /// scene when a fullscreen window covers the panels) and under the switcher's picture.
    fn switcher_frame(&mut self, scene: &crate::scene::Scene, at: usize, colour: u32, line: u32) -> Vec<crate::scene::SceneDeco> {
        let Some(sw) = self.switcher.active.as_ref().filter(|s| s.visible) else { return Vec::new() };
        if !self.switcher_opts().frame {
            return Vec::new();
        }
        let Some(i) = sw.entries.get(sw.selected).and_then(|id| self.windows.iter().position(|w| w.id == *id && w.mapped)) else { return Vec::new() };
        let Some(root) = self.windows[i].wl_surface() else { return Vec::new() };
        if !scene.layers.iter().any(|l| l.surface == root.id()) {
            return Vec::new();
        }
        let Some(mut r) = self.window_rect(&root) else { return Vec::new() };
        if self.window_ssd(i) {
            if let Some(bar) = self.bar_rect(i) {
                r = r.merge(bar);
            }
        }
        let band = self.switcher_solid(colour);
        let inner = self.switcher_solid(line);
        let (x, y, w, h) = (r.loc.x, r.loc.y, r.size.w, r.size.h);
        // strips (top, bottom, left, right) `t` thick just inside the rectangle (x, y, w, h)
        let strips = |x: i32, y: i32, w: i32, h: i32, t: i32| {
            let t = t.min(w / 2).min(h / 2).max(1);
            [(x, y, w, t), (x, y + h - t, w, t), (x, y + t, t, h - 2 * t), (x + w - t, y + t, t, h - 2 * t)]
        };
        let t = FRAME_W.min(w / 2).min(h / 2).max(1);
        let outer = strips(x, y, w, h, FRAME_W);
        let lines = strips(x + t, y + t, w - 2 * t, h - 2 * t, FRAME_LINE_W);
        let deco = |key: u32, (x, y, w, h): (i32, i32, i32, i32), img: &std::sync::Arc<crate::scene::DecoImage>| crate::scene::SceneDeco {
            key,
            root: 0,
            before: at,
            order: 0,
            dst: smithay::utils::Rectangle::new((x, y).into(), (w, h).into()),
            crop_w: img.w,
            img: img.clone(),
        };
        let mut out: Vec<_> = FRAME_KEYS.iter().zip(outer).filter(|(_, s)| s.2 > 0 && s.3 > 0).map(|(k, s)| deco(*k, s, &band)).collect();
        if w > 2 * t && h > 2 * t {
            out.extend(FRAME_LINE_KEYS.iter().zip(lines).filter(|(_, s)| s.2 > 0 && s.3 > 0).map(|(k, s)| deco(*k, s, &inner)));
        }
        out
    }

    /// A one-colour image (cached per colour).
    fn switcher_solid(&mut self, colour: u32) -> std::sync::Arc<crate::scene::DecoImage> {
        if let Some((_, img)) = self.switcher.frame_images.iter().find(|f| f.0 == colour) {
            return img.clone();
        }
        let px = [(colour & 0xFF) as u8, (colour >> 8 & 0xFF) as u8, (colour >> 16 & 0xFF) as u8, 0xFF];
        self.switcher.next_image += 1;
        let id = 0x5357_0000_0000_0000 | self.switcher.next_image;
        let img = std::sync::Arc::new(crate::scene::DecoImage { id, w: 4, h: 4, pixels: px.repeat(16) });
        self.switcher.frame_images.push((colour, img.clone()));
        if self.switcher.frame_images.len() > 4 {
            self.switcher.frame_images.remove(0);
        }
        img
    }

    /// The windows a switch lists, in its order.
    pub(crate) fn switcher_entries(&self) -> Vec<u32> {
        let infos: Vec<Info> = self
            .windows
            .iter()
            // an X11 window is mapped before Xwayland gives it a surface: it cannot take the
            // keyboard until then
            .map(|w| Info { id: w.id, mapped: w.mapped && w.wl_surface().is_some(), listable: w.listable(), workspace: w.workspace, minimized: w.minimized, app_key: w.app_key() })
            .collect();
        order(&infos, &self.switcher.mru, &self.switcher_opts(), self.touch, self.workspaces.active)
    }

    /// A switch is under way.
    pub fn switcher_active(&self) -> bool {
        self.switcher.active.is_some()
    }

    /// The switch under way: its entries (window ids), the selected index and whether its
    /// picture shows.
    pub fn switcher_state(&self) -> Option<(Vec<u32>, usize, bool)> {
        self.switcher.active.as_ref().map(|s| (s.entries.clone(), s.selected, s.visible))
    }

    /// The tiles of the picture last built (logical output coordinates), one per entry.
    pub fn switcher_tiles(&self) -> Vec<smithay::utils::Rectangle<i32, Logical>> {
        self.switcher.active.as_ref().and_then(|s| s.layout.as_ref()).map(|l| l.tiles.clone()).unwrap_or_default()
    }

    /// Sets the cycling options.
    pub fn set_switcher_options(&mut self, options: Options) {
        self.switcher.options = options;
    }

    /// How many pictures of minimised windows are kept (Touch shell).
    pub fn switcher_kept_count(&self) -> usize {
        self.switcher.kept.len()
    }

    /// Window ids, most recently focused first.
    pub fn switcher_mru(&self) -> Vec<u32> {
        self.switcher.mru.clone()
    }

    /// `surface` got the keyboard: a window moves to the front of the recently-used order, unless
    /// the focus was only handed on to it ([`Kestrel::focus_hand_on`]).
    pub(crate) fn switcher_note_focus(&mut self, surface: Option<&WlSurface>) {
        self.switcher_forget_gone();
        if self.switcher.hand_on {
            return;
        }
        if let Some(i) = surface.and_then(|s| self.window_index(s)) {
            let id = self.windows[i].id;
            self.switcher.mru.retain(|m| *m != id);
            self.switcher.mru.insert(0, id);
        }
    }

    /// Forgets windows that are gone: in the recently-used order, and their kept pictures.
    pub(crate) fn switcher_forget_gone(&mut self) {
        let ids: Vec<u32> = self.windows.iter().map(|w| w.id).collect();
        self.switcher.mru.retain(|id| ids.contains(id));
        self.switcher.kept.retain(|id, _| ids.contains(id));
    }

    /// Window `i` is about to be minimised: in the Touch shell (which minimises every app that
    /// is not in front) its picture as it looks now is kept, to show while it is minimised.
    pub(crate) fn switcher_keep_picture(&mut self, i: usize) {
        if !self.touch || self.per_app || self.windows[i].minimized || !self.switcher_opts().preview {
            return;
        }
        let id = self.windows[i].id;
        let l = crate::switcher_draw::layout(1, 0, self.switcher_area(), false, true);
        let box_px = crate::switcher_draw::pic_box(&l, self.scale());
        if let Some(p) = self.switcher_thumb(id, box_px) {
            self.switcher.kept.insert(id, p);
        }
    }

    /// The part of the desktop's picture that is in view while the on-screen keyboard is up:
    /// `top` and `bottom` output pixels are out of view (the Android side says on every change).
    /// Only the switcher uses it; windows keep their size.
    pub fn set_switcher_inset(&mut self, top: i32, bottom: i32) {
        let v = (top.max(0), bottom.max(0));
        if self.switcher.inset != v {
            self.switcher.inset = v;
            if self.switcher.active.is_some() {
                self.mark_dirty();
            }
        }
    }

    /// Where the switcher's panel goes: the usable area less what is out of view (the on-screen
    /// keyboard), unless too little would be left.
    pub(crate) fn switcher_area(&self) -> smithay::utils::Rectangle<i32, Logical> {
        let a = self.usable_area();
        let (t, b) = self.switcher.inset;
        if (t, b) == (0, 0) {
            return a;
        }
        let k = self.scale().max(0.1);
        let top = (t as f64 / k).ceil() as i32;
        let bottom = self.output_size().h - (b as f64 / k).ceil() as i32;
        let (y0, y1) = (a.loc.y.max(top), (a.loc.y + a.size.h).min(bottom));
        if y1 - y0 < 120 {
            return a;
        }
        smithay::utils::Rectangle::new((a.loc.x, y0).into(), (a.size.w, y1 - y0).into())
    }

    /// Gives the focus on because the window that had it was minimised or went: the window that
    /// gets it was not chosen, so the recently-used order keeps its place (the Touch shell minimises
    /// every app on Home, one after the other, and the app left last must stay first).
    pub(crate) fn focus_hand_on(&mut self, surface: Option<&WlSurface>) {
        self.switcher.hand_on = true;
        self.focus(surface);
        self.switcher.hand_on = false;
    }

    /// The keyboard filter's part: `Some(true)` the key is taken, `Some(false)` it goes on to
    /// the focused client (no one during a switch), `None` it is not the switcher's (the other
    /// shortcuts decide). Asks for what is to run in `switcher.pending_act`.
    pub(crate) fn switcher_key(&mut self, code: u32, pressed: bool, mods: &ModifiersState, sym: &KeysymHandle<'_>) -> Option<bool> {
        use smithay::input::keyboard::keysyms as k;
        // a press starts afresh: an entry left from before never takes a later release
        let swallowed = if pressed {
            self.switcher.swallow_keys.retain(|c| *c != code);
            false
        } else {
            let at = self.switcher.swallow_keys.iter().position(|c| *c == code);
            at.map(|n| self.switcher.swallow_keys.remove(n)).is_some()
        };
        let s = sym.modified_sym().raw();
        let tab = s == k::KEY_Tab || s == k::KEY_ISO_Left_Tab;
        if let Some(sw) = self.switcher.active.as_mut() {
            let by_touch = sw.by_touch;
            if !pressed {
                if sw.repeat.is_some_and(|r| r.code == code) {
                    sw.repeat = None;
                }
                // the last Alt let go: the switch picks the selected window (not in one opened by
                // touch, which no Alt opened)
                if !mods.alt && !by_touch {
                    self.switcher.pending_act = Some(Act::Commit);
                }
                // a desktop shortcut's key (its press was taken before the switch) is let go
                let shortcut = self.user_shortcuts.release(code);
                return Some(swallowed || shortcut);
            }
            // a modifier or lock goes on (to no one): the window that gets the keyboard at the
            // end is told it is held, and hears its release
            if MODIFIER_CODES.contains(&code) {
                return Some(false);
            }
            self.switcher.swallow_keys.push(code);
            let q = {
                let mut syms = vec![sym.modified_sym()];
                syms.extend(sym.raw_latin_sym_or_raw_current_sym());
                syms.extend(sym.raw_syms());
                syms.iter().any(|x| x.raw() == k::KEY_q || x.raw() == k::KEY_Q)
            };
            let act = if tab {
                Some(Act::Step(if mods.shift { -1 } else { 1 }))
            } else if s == k::KEY_Left || s == k::KEY_KP_Left {
                Some(Act::Step(-1))
            } else if s == k::KEY_Right || s == k::KEY_KP_Right {
                Some(Act::Step(1))
            } else if s == k::KEY_Up || s == k::KEY_KP_Up {
                Some(Act::Row(-1))
            } else if s == k::KEY_Down || s == k::KEY_KP_Down {
                Some(Act::Row(1))
            } else if s == k::KEY_Escape {
                Some(Act::Cancel)
            } else if by_touch && (s == k::KEY_Return || s == k::KEY_KP_Enter) {
                Some(Act::Commit)
            } else if q {
                Some(Act::Close)
            } else {
                None
            };
            if act.is_some() {
                self.switcher.pending_act = act;
            }
            return Some(true);
        }
        if swallowed {
            self.user_shortcuts.release(code);
            return Some(true);
        }
        if pressed && tab && mods.alt && self.switcher_wanted() {
            self.switcher.swallow_keys.push(code);
            self.switcher.pending_act = Some(Act::Start(if mods.shift { -1 } else { 1 }));
            return Some(true);
        }
        None
    }

    /// Runs what the key filter asked for (after the keyboard finished with key `code`).
    pub(crate) fn switcher_run_pending(&mut self, code: u32, time: u32) {
        let Some(act) = self.switcher.pending_act.take() else { return };
        match act {
            Act::Start(d) => self.switcher_start(code, d, time),
            Act::Step(d) => self.switcher_step(d, false, code, time),
            Act::Row(d) => self.switcher_step(d, true, code, time),
            Act::Close => self.switcher_close_selected(),
            Act::Cancel => self.switcher_cancel(),
            Act::Commit => self.switcher_commit(),
        }
    }

    /// Starts a switch (Alt+Tab, key `code`): the selection goes `delta` from the window in use.
    pub(crate) fn switcher_start(&mut self, code: u32, delta: i32, time: u32) {
        self.switcher_begin(Some(code), delta, time);
    }

    /// Opens the switcher by touch (the quick panel's button): the picture shows at once with the
    /// first entry selected, and the switch stays open until a tile is picked or it is cancelled.
    /// Nothing happens where Alt+Tab would not start one, while one is on, or with no window to
    /// list. True when it opened.
    pub fn switcher_open_by_touch(&mut self, time: u32) -> bool {
        if self.switcher.active.is_some() || !self.switcher_wanted() {
            return false;
        }
        self.switcher_begin(None, 0, time)
    }

    /// Starts a switch: by Alt+Tab (key `code`, the selection `delta` from the window in use, the
    /// picture after a moment), or by touch (no key: the first entry selected, the picture at once).
    fn switcher_begin(&mut self, code: Option<u32>, delta: i32, time: u32) -> bool {
        // the helper hears of the windows as they are now; the options and pictures it gave since
        // the last switch are taken in
        self.switcher_publish_with(true);
        self.switcher_refresh();
        let entries = self.switcher_entries();
        if entries.is_empty() {
            return false;
        }
        let Some(kb) = self.seat.get_keyboard() else { return false };
        let focused = kb.current_focus();
        let n = entries.len() as i32;
        let at = focused.as_ref().and_then(|f| self.window_index(f)).map(|i| self.windows[i].id).and_then(|id| entries.iter().position(|e| *e == id));
        let selected = match at {
            _ if code.is_none() => 0,
            Some(p) => (p as i32 + delta).rem_euclid(n) as usize,
            None if delta < 0 => (n - 1) as usize,
            None => 0,
        };
        // the font loads now (once), not in the frame of the first picture
        let _ = crate::deco::font();
        // what a press, a drag or a lock holds ends first, as when Android's focus goes
        self.gesture_cancel(time);
        self.grab = None;
        self.deco_cancel();
        self.pan_cancel();
        self.dismiss_popups();
        self.release_constraint();
        let t = InputTime::from_millis(time);
        let mut dragging = false;
        if let Some(ptr) = self.seat.get_pointer().filter(|p| p.is_grabbed()) {
            ptr.unset_grab(self, SERIAL_COUNTER.next_serial(), t);
            dragging = true;
        }
        if let Some(touch) = self.seat.get_touch().filter(|t| t.is_grabbed()) {
            touch.unset_grab(self);
            dragging = true;
        }
        if dragging || self.dnd_icon.is_some() {
            self.end_drag();
        }
        // the pen leaves the window it is over (a stroke under way is the switcher's)
        self.pen_leave_for_switch(time);
        // what the windows still have of fingers that are down ends; those fingers and the
        // buttons held are the switcher's until they lift
        self.cancel_app_touch();
        for (id, _) in self.touch_points.clone() {
            if !self.switcher.swallow_touch.contains(&id) {
                self.switcher.swallow_touch.push(id);
            }
        }
        let held = self.switcher.held_buttons.clone();
        for b in &held {
            if !self.switcher.swallow_buttons.contains(b) {
                self.switcher.swallow_buttons.push(*b);
            }
        }
        // a window that is there but not shown yet (no buffer) is one that opens during the switch
        let seen = self.windows.iter().filter(|w| w.mapped && w.wl_surface().is_some()).map(|w| w.id).collect();
        self.switcher.active = Some(Switch {
            entries,
            selected,
            visible: false,
            by_touch: code.is_none(),
            show_at: Some(time.wrapping_add(150)),
            repeat: code.map(|code| Repeat { code, delta, row: false, next: time.wrapping_add(500) }),
            prev_focus: Some(focused),
            pending_focus: None,
            opened: Vec::new(),
            scroll_row: 0,
            seen,
            sig: 0,
            layout: None,
            feed_at: Some(time.wrapping_add(FEED_EVERY)),
            due_at: None,
            logged: 0,
            thumbs: Vec::new(),
            thumbs_shown: Vec::new(),
            thumbs_pending: false,
            thumbs_max_ms: 0.0,
            thumbs_at: None,
        });
        self.switcher.draws = 0;
        self.switcher.draw_max_ms = 0.0;
        self.switcher.repick = false;
        let sig = self.switcher_sig();
        if let Some(sw) = self.switcher.active.as_mut() {
            sw.sig = sig;
            // opened by touch: no quick switch to keep from flashing, the picture shows now
            if sw.by_touch {
                Self::show(sw, 0);
            }
        }
        if code.is_none() {
            self.mark_dirty();
        }
        // no client has the keyboard or the pointer until the switch ends
        kb.set_focus(self, None, SERIAL_COUNTER.next_serial());
        if let Some(ptr) = self.seat.get_pointer() {
            ptr.motion(self, None, &MotionEvent { location: self.pointer_loc, serial: SERIAL_COUNTER.next_serial(), time: t });
            ptr.frame(self);
            // the held buttons are let go in the seat (to no one: nothing has the pointer), so its
            // state is clean; their real releases are taken later
            for b in held {
                ptr.button(self, &smithay::input::pointer::ButtonEvent { serial: SERIAL_COUNTER.next_serial(), time: t, button: b, state: smithay::backend::input::ButtonState::Released });
            }
            ptr.frame(self);
        }
        self.switcher_rearm();
        true
    }

    /// Moves the selection `delta` entries (or rows, `row`) with wrap; the picture shows, and
    /// key `code` held repeats the move.
    pub(crate) fn switcher_step(&mut self, delta: i32, row: bool, code: u32, time: u32) {
        let cols = self.switcher_cols();
        let Some(sw) = self.switcher.active.as_mut() else { return };
        sw.repeat = Some(Repeat { code, delta, row, next: time.wrapping_add(500) });
        Self::move_selection(sw, delta, row, cols);
        self.mark_dirty();
        self.switcher_rearm();
    }

    /// Entries per row of the picture (Up and Down move by it; 1 in the list).
    fn switcher_cols(&self) -> usize {
        let Some(sw) = self.switcher.active.as_ref() else { return 1 };
        let o = self.switcher_opts();
        crate::switcher_draw::layout(sw.entries.len(), sw.selected, self.switcher_area(), o.list, o.preview).cols
    }

    fn move_selection(sw: &mut Switch, delta: i32, row: bool, cols: usize) {
        let n = sw.entries.len();
        if n == 0 {
            return;
        }
        sw.selected = if row { row_step(sw.selected, delta, n, cols) } else { (sw.selected as i32 + delta).rem_euclid(n as i32) as usize };
        Self::show(sw, 0);
    }

    /// The picture is to show from now; it was due `late` ms ago.
    fn show(sw: &mut Switch, late: u32) {
        if !sw.visible {
            let now = std::time::Instant::now();
            sw.due_at = Some(now.checked_sub(std::time::Duration::from_millis(late as u64)).unwrap_or(now));
        }
        sw.visible = true;
        sw.show_at = None;
    }

    /// Asks the selected window to close; the switch goes on (its tile goes with the window).
    pub(crate) fn switcher_close_selected(&mut self) {
        let Some(id) = self.switcher.active.as_ref().and_then(|s| s.entries.get(s.selected).copied()) else { return };
        if let Some(w) = self.windows.iter().find(|w| w.id == id) {
            w.close();
        }
    }

    /// Asks window `id` (an entry) to close.
    pub(crate) fn switcher_close(&mut self, id: u32) {
        if let Some(w) = self.windows.iter().find(|w| w.id == id) {
            w.close();
        }
    }

    /// Ends the switch on window `id` (a clicked or tapped tile).
    pub(crate) fn switcher_pick(&mut self, id: u32) {
        if let Some(sw) = self.switcher.active.as_mut() {
            if let Some(p) = sw.entries.iter().position(|e| *e == id) {
                sw.selected = p;
            }
        }
        self.switcher_commit();
    }

    /// Ends the switch on the selected window: un-minimised, its workspace shown, raised, focused.
    pub(crate) fn switcher_commit(&mut self) {
        let Some(id) = self.switcher.active.as_ref().and_then(|s| s.entries.get(s.selected).copied()) else { return self.switcher_cancel() };
        let Some(i) = self.windows.iter().position(|w| w.id == id && w.mapped) else { return self.switcher_cancel() };
        let Some(surface) = self.windows[i].wl_surface() else { return self.switcher_cancel() };
        // with the switch still on, the focus `activate_workspace` asks for is only remembered:
        // no third window gets the keyboard or enters the recently-used order
        self.windows[i].minimized = false;
        let ws = self.windows[i].workspace;
        self.activate_workspace(ws);
        self.raise(&surface);
        self.switcher_end();
        self.focus_now(Some(&surface));
        self.switcher_repick();
        self.mark_dirty();
    }

    /// Ends the switch without switching: the focus goes back to where it was (or to the newest
    /// window that opened meanwhile).
    pub fn switcher_cancel(&mut self) {
        let Some(target) = self.switcher_cancel_target() else { return };
        self.switcher_end();
        self.focus_now(target.as_ref());
        self.switcher_repick();
        self.mark_dirty();
    }

    /// Where the keyboard goes when the switch ends without a pick; None when no switch is on.
    pub(crate) fn switcher_cancel_target(&self) -> Option<Option<WlSurface>> {
        let sw = self.switcher.active.as_ref()?;
        let opened = sw.opened.iter().rev().find_map(|id| self.windows.iter().find(|w| w.id == *id && w.mapped).and_then(|w| w.wl_surface()));
        if let Some(s) = opened {
            return Some(Some(s));
        }
        let ws = self.workspaces.active;
        match &sw.prev_focus {
            Some(None) => return Some(None),
            Some(Some(s)) if s.is_alive() => {
                let ok = self.window_index(s).map(|i| {
                    let w = &self.windows[i];
                    w.mapped && !w.minimized && w.workspace == ws
                });
                if ok.unwrap_or(true) {
                    return Some(Some(s.clone()));
                }
            }
            _ => {}
        }
        if let Some(p) = sw.pending_focus.as_ref().filter(|p| p.is_alive()) {
            return Some(Some(p.clone()));
        }
        Some(self.next_focus())
    }

    /// Forgets the switch (no focus change) and its timer.
    pub(crate) fn switcher_end(&mut self) {
        if self.switcher.active.is_some() && self.switcher.draws > 1 {
            log::info!("switcher: {} selection moves drawn, slowest {:.1} ms", self.switcher.draws - 1, self.switcher.draw_max_ms);
        }
        self.switcher.active = None;
        self.switcher.pending_act = None;
        // what was under the pointer in a picture with a window raised is not what is there:
        // nothing is, until the next scene is built
        if std::mem::take(&mut self.switcher.shown_raise) {
            self.clear_hit_list();
        }
        self.switcher.touch_press = None;
        if let Some((_, img)) = self.switcher.image.take() {
            self.switcher.spare_keep(img);
        }
        self.switcher.sel_image = None;
        self.switcher.shown_sel = None;
        if let (Some(h), Some(t)) = (self.loop_handle.clone(), self.switcher.timer.take()) {
            h.remove(t);
        }
        self.mark_dirty();
    }

    /// The pointer focus, cleared while the switch ran, is picked again (now, and once the next
    /// scene is built, whose stack the pick must follow).
    pub(crate) fn switcher_repick(&mut self) {
        let time = (self.clock)();
        self.pointer_motion_tail(self.pointer_loc, time, false, false);
        self.switcher.repick = true;
    }

    /// After the scene a switch's end changed is built: the pointer enters what is under it.
    pub(crate) fn switcher_repick_after_scene(&mut self) {
        if std::mem::take(&mut self.switcher.repick) && self.switcher.active.is_none() {
            let time = (self.clock)();
            self.pointer_motion_tail(self.pointer_loc, time, false, false);
        }
    }

    /// What the entries' titles and states are now (a change redraws the picture).
    fn switcher_sig(&self) -> u64 {
        use std::hash::{Hash, Hasher};
        let Some(sw) = self.switcher.active.as_ref() else { return 0 };
        let mut h = std::collections::hash_map::DefaultHasher::new();
        for id in &sw.entries {
            if let Some(w) = self.windows.iter().find(|w| w.id == *id) {
                let (t, a) = w.title_and_app_id();
                (t, a, w.minimized).hash(&mut h);
            }
        }
        h.finish()
    }

    /// Follows the windows during a switch (after each dispatch): a window that opened is added
    /// as the first entry, one that went (or no longer qualifies) is dropped, a retitled one is
    /// drawn again; the selection stays on its window.
    pub fn switcher_sync(&mut self) {
        if self.switcher.active.is_none() {
            return;
        }
        let now = self.switcher_entries();
        let sw = self.switcher.active.as_mut().unwrap();
        let before = sw.entries.clone();
        let sel_id = before.get(sw.selected).copied();
        let mut entries: Vec<u32> = before.iter().copied().filter(|id| now.contains(id)).collect();
        // a new window is not in the recently-used order (its focus waits for the end): `now`
        // has the new ones in stack order, top first, and the top one becomes the first entry
        for id in now.iter().rev() {
            if !sw.seen.contains(id) {
                sw.seen.push(*id);
                sw.opened.push(*id);
                entries.insert(0, *id);
            }
        }
        let changed = entries != before;
        if entries.is_empty() {
            self.switcher_cancel();
            return;
        }
        if changed {
            let sel = match sel_id.and_then(|id| entries.iter().position(|e| *e == id)) {
                Some(p) => p,
                None => {
                    // the selected window went: the next one still there, wrapping
                    let n = before.len();
                    (1..=n)
                        .map(|k| before[(sw.selected + k) % n])
                        .find_map(|id| entries.iter().position(|e| *e == id))
                        .unwrap_or(0)
                }
            };
            sw.entries = entries;
            sw.selected = sel;
        }
        let sig = self.switcher_sig();
        let sw = self.switcher.active.as_mut().unwrap();
        if changed || sig != sw.sig {
            sw.sig = sig;
            self.mark_dirty();
        }
    }

    /// The switcher's deadlines up to `now` (ms): the picture shows 150 ms after the start, a
    /// held Tab or arrow moves after 500 ms, then every 100 ms. The timer calls it; tests call it
    /// with their own clock.
    pub fn switcher_tick(&mut self, now: u32) {
        let cols = self.switcher_cols();
        let Some(sw) = self.switcher.active.as_mut() else { return };
        let mut dirty = false;
        if let Some(t) = sw.show_at.filter(|t| reached(now, *t)) {
            Self::show(sw, now.wrapping_sub(t));
            dirty = true;
        }
        if sw.thumbs_at.is_some_and(|t| reached(now, t)) {
            sw.thumbs_at = None;
            dirty = true;
        }
        if let Some(r) = sw.repeat.filter(|r| reached(now, r.next)) {
            Self::move_selection(sw, r.delta, r.row, cols);
            sw.repeat = Some(Repeat { next: now.wrapping_add(100), ..r });
            dirty = true;
        }
        if sw.feed_at.is_some_and(|t| reached(now, t)) {
            sw.feed_at = Some(now.wrapping_add(FEED_EVERY));
            dirty |= self.switcher_refresh();
        }
        if dirty {
            self.mark_dirty();
        }
        self.switcher_rearm();
    }

    /// Arms the timer for the switch's next deadline (not where the clock is synthetic).
    fn switcher_rearm(&mut self) {
        let Some(handle) = self.loop_handle.clone() else { return };
        if let Some(t) = self.switcher.timer.take() {
            handle.remove(t);
        }
        let Some(sw) = self.switcher.active.as_ref() else { return };
        let now = (self.clock)();
        let Some(wait) = [sw.show_at, sw.repeat.map(|r| r.next), sw.feed_at, sw.thumbs_at].into_iter().flatten().map(|t| t.wrapping_sub(now) as i32).min() else { return };
        let timer = smithay::reexports::calloop::timer::Timer::from_duration(std::time::Duration::from_millis(wait.max(0) as u64));
        self.switcher.timer = handle
            .insert_source(timer, |_, _, k: &mut Kestrel| {
                k.switcher.timer = None;
                let now = (k.clock)();
                k.switcher_tick(now);
                smithay::reexports::calloop::timer::TimeoutAction::Drop
            })
            .ok();
    }

    /// Android's focus went (after the held keys were let go): the switch ends as with Esc, and
    /// nothing held is waited for any more.
    pub(crate) fn switcher_focus_lost(&mut self) {
        self.switcher_cancel();
        self.switcher.swallow_keys.clear();
        self.switcher.swallow_buttons.clear();
        self.switcher.held_buttons.clear();
        self.switcher.swallow_touch.clear();
        self.switcher.touch_press = None;
    }

    /// A layer surface takes the keyboard exclusively during a switch: the switch ends without
    /// a focus change; what the keyboard would have gone back to is returned.
    pub(crate) fn switcher_yield(&mut self) -> Option<Option<WlSurface>> {
        let target = self.switcher_cancel_target()?;
        self.switcher_end();
        self.switcher.repick = true;
        Some(target)
    }

    /// A mouse button during a switch (true: taken). A left press on a tile picks it, a middle
    /// press closes its window, any other press ends the switch as Esc does; the release of a
    /// press taken is taken too.
    pub(crate) fn switcher_button(&mut self, button: u32, pressed: bool) -> bool {
        if !pressed {
            self.switcher.held_buttons.retain(|b| *b != button);
            if let Some(n) = self.switcher.swallow_buttons.iter().position(|b| *b == button) {
                self.switcher.swallow_buttons.remove(n);
                self.buttons_down = self.buttons_down.saturating_sub(1);
                return true;
            }
            return false;
        }
        if !self.switcher.held_buttons.contains(&button) {
            self.switcher.held_buttons.push(button);
        }
        if self.switcher.active.is_none() {
            // a stale entry never takes the release of a later press
            self.switcher.swallow_buttons.retain(|b| *b != button);
            return false;
        }
        self.buttons_down += 1;
        if !self.switcher.swallow_buttons.contains(&button) {
            self.switcher.swallow_buttons.push(button);
        }
        let tile = self.switcher_tile_at(self.pointer_loc);
        match (button, tile) {
            (crate::input::BTN_LEFT, Some(id)) => self.switcher_pick(id),
            (crate::input::BTN_MIDDLE, Some(id)) => self.switcher_close(id),
            _ => self.switcher_cancel(),
        }
        true
    }

    /// A touch during a switch (true: taken). A finger down on a tile picks it when it lifts
    /// there; down anywhere else ends the switch as Esc does. Fingers already down when the
    /// switch started are taken until they lift.
    pub(crate) fn switcher_touch(&mut self, kind: crate::input::TouchKind, id: i32, loc: Point<f64, Logical>) -> bool {
        use crate::input::TouchKind as K;
        let active = self.switcher.active.is_some();
        let mine = self.switcher.swallow_touch.contains(&id);
        if !active && !mine {
            return false;
        }
        match kind {
            K::Down => {
                self.switcher.swallow_touch.push(id);
                if !active {
                    return true;
                }
                match self.switcher_tile_at(loc) {
                    Some(w) => self.switcher.touch_press = Some((id, w, loc)),
                    None => self.switcher_cancel(),
                }
            }
            K::Motion => {
                if let Some(p) = self.switcher.touch_press.as_mut().filter(|p| p.0 == id) {
                    p.2 = loc;
                }
            }
            K::Up => {
                self.switcher.swallow_touch.retain(|i| *i != id);
                self.touch_points.retain(|(i, _)| *i != id);
                if self.active_touch == Some(id) {
                    self.active_touch = None;
                }
                // the last finger up: the next touch starts a gesture afresh
                if self.touch_points.is_empty() {
                    self.gesture_raw = false;
                    self.gesture_root = None;
                }
                if let Some((_, w, at)) = self.switcher.touch_press.filter(|p| p.0 == id) {
                    self.switcher.touch_press = None;
                    if self.switcher_active() {
                        if self.switcher_tile_at(at) == Some(w) {
                            self.switcher_pick(w);
                        } else {
                            self.switcher_cancel();
                        }
                    }
                }
            }
            K::Cancel => {
                self.switcher.swallow_touch.clear();
                self.switcher.touch_press = None;
                self.touch_points.clear();
                self.active_touch = None;
            }
        }
        true
    }

    /// The switcher's pictures for the scene being built (none while it does not show): the
    /// panel with every tile unselected, and over it the selected tile on its own. Each is drawn
    /// again only when what it shows changed, so moving the selection draws one tile.
    pub(crate) fn switcher_decos(&mut self, scene: &crate::scene::Scene, frame_at: Option<usize>, start: std::time::Instant) -> Vec<crate::scene::SceneDeco> {
        use crate::switcher_draw::{image_size, layout_scrolled, pic_box, pic_sizes, render_into, render_selected, tile_size, Colours, Tile};
        use crate::switcher_feed::{icon_tag, title_tag, KIND_ICON, KIND_TITLE};
        use std::hash::{Hash, Hasher};
        let Some(sw) = self.switcher.active.as_ref().filter(|s| s.visible) else { return Vec::new() };
        let k = scene.scale;
        let opts = self.switcher_opts();
        let layout = layout_scrolled(sw.entries.len(), sw.selected, sw.scroll_row, self.switcher_area(), opts.list, opts.preview);
        // the windows' pictures, once per switch for each, as rows come into view; the picture
        // first shows once those of the rows in view are made (none pops in), or when it has
        // waited long enough
        let first_show = self.switcher.image.is_none();
        if layout.pic_w > 0 {
            self.switcher_make_thumbs(&layout, pic_box(&layout, k));
            let Some(sw) = self.switcher.active.as_mut() else { return Vec::new() };
            let waited = sw.due_at.map_or(f64::MAX, |t| t.elapsed().as_secs_f64() * 1000.0);
            if first_show && sw.thumbs_pending && waited < PICS_HOLD_MS {
                sw.layout = Some(layout);
                return Vec::new();
            }
        }
        let Some(sw) = self.switcher.active.as_ref() else { return Vec::new() };
        let feed = &self.switcher.feed;
        let theme = feed.colours();
        // every text readable on what is behind it; titles the session drew keep the theme's
        // text colours, so they are used only while those stand
        let (colours, text_changed) = theme.unwrap_or_else(|| Colours::android(self.dark)).readable();
        let touch = self.touch;
        let (icon_px, title_w, title_h, font) = pic_sizes(&layout, k);
        let asked_icon = feed.asked().icon;
        let tiles: Vec<Tile> = sw
            .entries
            .iter()
            .map(|id| {
                let w = self.windows.iter().find(|w| w.id == *id);
                let (title, app) = w.map(|w| w.title_and_app_id()).unwrap_or_default();
                // the Touch shell minimises every app not in front: they are not drawn as minimised
                let mut tile = Tile { title, app, minimized: !touch && w.is_some_and(|w| w.minimized), ..Default::default() };
                // pictures made in later frames show together, once the rows in view have theirs
                if layout.pic_w > 0 && (first_show || !sw.thumbs_pending || sw.thumbs_shown.contains(id)) {
                    tile.thumb = sw.thumbs.iter().find(|(i, _)| i == id).and_then(|(_, p)| p.clone());
                }
                if let Some(w) = w {
                    // only a picture of this window's app, title and sizes as they are now
                    let e = self.switcher_feed_entry(w);
                    let helper = feed.pic(KIND_ICON, *id).filter(|p| p.tag == icon_tag(&e, asked_icon));
                    tile.icon = feed.tile_icon(*id, helper, w.own_icon.as_deref(), icon_px.min(crate::switcher_feed::MAX_ICON));
                    // titles are drawn in the theme's text colours: only with its panel colours
                    tile.title_pic = feed
                        .pic(KIND_TITLE, *id)
                        .filter(|p| theme.is_some() && !text_changed && p.w == title_w && p.h == 2 * title_h && p.tag == title_tag(&e, title_w, font));
                }
                tile
            })
            .collect();
        let shown: Vec<u32> = sw.entries.iter().zip(&tiles).filter(|(_, t)| t.thumb.is_some()).map(|(id, _)| *id).collect();
        let generation = feed.generation();
        let selected = sw.selected;
        let hash = |f: &dyn Fn(&mut std::collections::hash_map::DefaultHasher)| {
            let mut h = std::collections::hash_map::DefaultHasher::new();
            f(&mut h);
            h.finish()
        };
        let panel_key = hash(&|h| {
            (&sw.entries, layout.first_row, layout.panel.loc.x, layout.panel.loc.y, layout.panel.size.w, layout.panel.size.h, colours, k.to_bits(), generation).hash(h);
            for t in &tiles {
                (&t.title, &t.app, t.minimized, t.icon.as_ref().map(|p| p.tag), t.title_pic.is_some(), t.thumb.is_some()).hash(h);
            }
        });
        let mut drew = false;
        if self.switcher.image.as_ref().map(|i| i.0) != Some(panel_key) {
            // the memory of a panel no longer shown, when nothing holds it now; the one replaced
            // here is still in the last scene: the next one
            let old = self.switcher.image.take().map(|i| i.1);
            let free = self.switcher.spare.iter().position(|i| std::sync::Arc::strong_count(i) == 1);
            let buf = free.and_then(|i| std::sync::Arc::try_unwrap(self.switcher.spare.remove(i)).ok()).map(|img| img.pixels).unwrap_or_default();
            if let Some(o) = old {
                self.switcher.spare_keep(o);
            }
            let pixels = render_into(buf, &layout, &tiles, usize::MAX, colours, k);
            let (w, h) = image_size(&layout, k);
            self.switcher.next_image += 1;
            let id = 0x5357_0000_0000_0000 | self.switcher.next_image;
            self.switcher.image = Some((panel_key, std::sync::Arc::new(crate::scene::DecoImage { id, w, h, pixels })));
            drew = true;
        }
        let rect = layout.tiles.get(selected).copied().filter(|r| r.size.w > 0);
        // the outline goes under the panels (order 0 where it shares a position with the picture)
        let mut out = self.switcher_frame(scene, frame_at.unwrap_or(scene.layers.len()).min(scene.layers.len()), colours.sel_bg, colours.sel_fg);
        let panel = self.switcher.image.as_ref().map(|i| i.1.clone());
        if let Some(img) = panel {
            out.push(crate::scene::SceneDeco { key: SWITCHER_KEY, root: 0, before: scene.layers.len(), order: 1, dst: layout.panel, crop_w: img.w, img });
        }
        if let (Some(rect), Some(tile)) = (rect, tiles.get(selected)) {
            let sel_key = hash(&|h| (&tile.title, &tile.app, tile.minimized, rect.size.w, rect.size.h, layout.list, colours, k.to_bits(), generation, (tile.icon.as_ref().map(|p| p.tag), tile.title_pic.is_some(), tile.thumb.is_some(), layout.pic_w)).hash(h));
            if self.switcher.sel_image.as_ref().map(|i| i.0) != Some(sel_key) {
                let pixels = render_selected(&layout, tile, rect, colours, k);
                let (w, h) = tile_size(rect, k);
                self.switcher.next_image += 1;
                let id = 0x5357_0000_0000_0000 | self.switcher.next_image;
                self.switcher.sel_image = Some((sel_key, std::sync::Arc::new(crate::scene::DecoImage { id, w, h, pixels })));
                drew = true;
            }
            if let Some(img) = self.switcher.sel_image.as_ref().map(|i| i.1.clone()) {
                out.push(crate::scene::SceneDeco { key: SELECTION_KEY, root: 0, before: scene.layers.len(), order: 2, dst: rect, crop_w: img.w, img });
            }
        }
        // a moved selection over the same pictures costs nothing to draw, but is timed too
        if drew || self.switcher.shown_sel != Some(selected) {
            self.switcher.drawn_at = Some(start);
        }
        self.switcher.shown_sel = Some(selected);
        if let Some(sw) = self.switcher.active.as_mut() {
            sw.scroll_row = layout.first_row;
            sw.layout = Some(layout);
            sw.thumbs_shown = shown;
        }
        out
    }

    /// Makes the window pictures still missing for the rows in view of `layout`, each fitting
    /// `box_px` pixels, for as long as this frame allows; the rest in the next frames.
    fn switcher_make_thumbs(&mut self, layout: &crate::switcher_draw::Layout, box_px: (u32, u32)) {
        let Some(sw) = self.switcher.active.as_ref() else { return };
        // the rows in view and the one peeking in
        let in_view = sw.entries.iter().zip(&layout.tiles).filter(|(_, t)| t.size.w > 0).map(|(id, _)| *id);
        let peeking = layout.peek.iter().filter_map(|(i, _)| sw.entries.get(*i).copied());
        let todo: Vec<u32> = in_view.chain(peeking).filter(|id| !sw.thumbs.iter().any(|(i, _)| i == id)).collect();
        let start = std::time::Instant::now();
        let mut made = Vec::new();
        let mut pending = false;
        let known = self.switcher.pic_ms;
        let budget = if self.switcher.image.is_none() { PICS_HELD_FRAME_MS } else { PICS_FRAME_MS };
        for id in todo {
            let spent = start.elapsed().as_secs_f64() * 1000.0;
            // one more is made only if it is likely to end within the frame's time
            let next = if made.is_empty() { known } else { spent / made.len() as f64 }.max(known);
            if (spent + next > budget && !made.is_empty()) || spent >= budget {
                pending = true;
                break;
            }
            made.push((id, self.switcher_thumb(id, box_px)));
        }
        let ms = start.elapsed().as_secs_f64() * 1000.0;
        if !made.is_empty() {
            let each = ms / made.len() as f64;
            self.switcher.pic_ms = if known > 0.0 { known * 0.7 + each * 0.3 } else { each };
        }
        // pictures that took long to make show in the next frame, which makes none
        if !pending && ms > PICS_SAME_FRAME_MS {
            pending = true;
        }
        let now = (self.clock)();
        let Some(sw) = self.switcher.active.as_mut() else { return };
        sw.thumbs.extend(made);
        sw.thumbs_pending = pending;
        sw.thumbs_max_ms = sw.thumbs_max_ms.max(ms);
        if pending {
            // the next frame goes on with them
            sw.thumbs_at = Some(now.wrapping_add(1));
            self.switcher_rearm();
        }
    }

    /// After the backend took a scene whose switcher picture was drawn again: how long drawing
    /// and handing it over took (the first picture of a switch at info level).
    pub(crate) fn switcher_log_draw(&mut self) {
        let Some(t) = self.switcher.drawn_at.take() else { return };
        let ms = t.elapsed().as_secs_f64() * 1000.0;
        self.switcher.draws += 1;
        if self.switcher.draws > 1 {
            self.switcher.draw_max_ms = self.switcher.draw_max_ms.max(ms);
        }
        let size = self.switcher.image.as_ref().map(|i| (i.1.w, i.1.h)).unwrap_or_default();
        let level = if self.switcher.draws == 1 { log::Level::Info } else { log::Level::Debug };
        log::log!(level, "switcher: draw {ms:.1} ms (panel {}x{} px)", size.0, size.1);
        // from the moment the picture was due (the delay's end, or a second Tab) to its first
        // frame, and to the frame with the window pictures of the rows in view, being handed to
        // the backend
        let Some(sw) = self.switcher.active.as_mut() else { return };
        let Some(due) = sw.due_at else { return };
        let ms = due.elapsed().as_secs_f64() * 1000.0;
        let pics = sw.thumbs_shown.len();
        if sw.logged == 0 {
            sw.logged = 1;
            log::info!("switcher: first picture handed to the backend {ms:.1} ms after it was due ({} windows, {pics} window pictures)", sw.entries.len());
        }
        if sw.logged == 1 && !sw.thumbs_pending && sw.layout.as_ref().is_some_and(|l| l.pic_w > 0) {
            sw.logged = 2;
            log::info!("switcher: window pictures of the rows in view handed to the backend {ms:.1} ms after the picture was due ({pics} pictures, at most {:.1} ms of making them per frame)", sw.thumbs_max_ms);
        }
    }

    /// A picture of window `id` as the last scene showed it, made to fit `box_px` pixels: the
    /// window's own surfaces (a browser draws its page in a subsurface) without its popups, cut to
    /// the window's rectangle, read from the backend's own copy where it keeps one. None for a
    /// window that is minimised or not in that scene, or when neither its main surface nor most
    /// of its rectangle could be read (its icon shows).
    fn switcher_thumb(&mut self, id: u32, (bw, bh): (u32, u32)) -> Option<std::sync::Arc<crate::switcher_draw::Pic>> {
        use smithay::wayland::compositor::{with_surface_tree_downward, TraversalAction};
        if bw == 0 || bh == 0 {
            return None;
        }
        let w = self.windows.iter().find(|w| w.id == id && w.mapped)?;
        if w.minimized {
            // in the Touch shell: how it looked when it was minimised
            return self.switcher.kept.get(&id).filter(|_| self.touch).cloned();
        }
        let root = w.wl_surface()?;
        let top = self.last_scene.layers.iter().find(|l| l.root == 0 && l.surface == root.id())?;
        let rect = self.window_rect(&root)?;
        let r = smithay::utils::Rectangle::<i32, Logical>::new(top.dst.loc + w.geometry_offset(), rect.size);
        if r.size.w <= 0 || r.size.h <= 0 {
            return None;
        }
        let mut tree = Vec::new();
        with_surface_tree_downward(&root, (), |_, _, _| TraversalAction::DoChildren(()), |s, _, _| tree.push(s.id()), |_, _, _| true);
        // placed relative to the window's rectangle: its edges fall on the picture's pixels
        let mut layers: Vec<crate::scene::Layer> = self.last_scene.layers.iter().filter(|l| l.root == 0 && tree.contains(&l.surface)).cloned().collect();
        for l in &mut layers {
            l.dst.loc -= r.loc;
        }
        let main = layers.iter().position(|l| l.surface == root.id())?;
        let s = (bw as f64 / r.size.w as f64).min(bh as f64 / r.size.h as f64);
        let tw = ((r.size.w as f64 * s).round() as u32).clamp(1, bw);
        let th = ((r.size.h as f64 * s).round() as u32).clamp(1, bh);
        let mini = crate::scene::Scene { layers, decos: Vec::new(), output_size: self.last_scene.output_size, scale: s, keep_decos: false };
        let mut px = vec![0u8; (tw * th * 4) as usize];
        let region = (0, 0, tw as i32, th as i32);
        let backend = &mut self.backend;
        let done = crate::screencopy::compose_with(&mini, &mut px, region, tw as usize * 4, true, &mut |l, f| {
            let alpha = !l.opaque;
            // the backend's copy (the client's buffer was released when it was copied), else the
            // client's buffer the backend still holds
            if backend.read_copy(&l.surface, &mut |p, w, h, st| f(p, w, h, st, alpha, false)).is_none() {
                crate::screencopy::read_client(l, f);
            }
        });
        // a picture mostly of black where nothing could be read is no picture of the window
        if !done.read[main] && done.covered * 2 < (tw * th) as usize {
            return None;
        }
        Some(std::sync::Arc::new(crate::switcher_draw::Pic { w: tw, h: th, tag: 0, px }))
    }

    /// The window whose tile is at `p` in the picture shown (none while it is not shown).
    pub(crate) fn switcher_tile_at(&self, p: Point<f64, Logical>) -> Option<u32> {
        let sw = self.switcher.active.as_ref().filter(|s| s.visible)?;
        let i = crate::switcher_draw::hit(sw.layout.as_ref()?, p)?;
        sw.entries.get(i).copied()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn info(id: u32, ws: usize, minimized: bool, app: &str) -> Info {
        Info { id, mapped: true, listable: true, workspace: ws, minimized, app_key: app.to_string() }
    }

    #[test]
    fn mru_order_then_stack_order() {
        // stack bottom to top: 1, 2, 3, 4; mru knows 2 and 1
        let infos = [info(1, 0, false, "a"), info(2, 0, false, "b"), info(3, 0, false, "c"), info(4, 0, false, "d")];
        let o = Options::default();
        assert_eq!(order(&infos, &[2, 1], &o, false, 0), vec![2, 1, 4, 3]);
        assert_eq!(order(&infos, &[], &o, false, 0), vec![4, 3, 2, 1]);
    }

    #[test]
    fn unmapped_and_unlistable_are_left_out() {
        let mut infos = vec![info(1, 0, false, "a"), info(2, 0, false, "b"), info(3, 0, false, "c")];
        infos[0].mapped = false;
        infos[1].listable = false;
        assert_eq!(order(&infos, &[1, 2, 3], &Options::default(), false, 0), vec![3]);
    }

    #[test]
    fn minimised_filter_and_place() {
        let infos = [info(1, 0, true, "a"), info(2, 0, false, "b"), info(3, 0, false, "c")];
        let mru = [1, 2, 3];
        // default: listed, after the others
        assert_eq!(order(&infos, &mru, &Options::default(), false, 0), vec![2, 3, 1]);
        // in the recently-used order
        let o = Options { minimized_mru: true, ..Default::default() };
        assert_eq!(order(&infos, &mru, &o, false, 0), vec![1, 2, 3]);
        // excluded
        let o = Options { hidden: false, ..Default::default() };
        assert_eq!(order(&infos, &mru, &o, false, 0), vec![2, 3]);
        // the Touch shell lists them whatever the option says
        assert_eq!(order(&infos, &mru, &o, true, 0), vec![2, 3, 1]);
    }

    #[test]
    fn workspace_filter() {
        let infos = [info(1, 0, false, "a"), info(2, 1, false, "b"), info(3, 0, false, "c")];
        let mru = [2, 1, 3];
        assert_eq!(order(&infos, &mru, &Options::default(), false, 0), vec![1, 3]);
        assert_eq!(order(&infos, &mru, &Options::default(), false, 1), vec![2]);
        let o = Options { workspaces: true, ..Default::default() };
        assert_eq!(order(&infos, &mru, &o, false, 0), vec![2, 1, 3]);
    }

    #[test]
    fn one_entry_per_application() {
        // app keys are already lower-cased: "term" and "term" are one app; "" are each their own
        let infos = [info(1, 0, false, "term"), info(2, 0, false, "term"), info(3, 0, false, ""), info(4, 0, false, ""), info(5, 0, false, "edit")];
        let mru = [2, 3, 1, 5, 4];
        let o = Options { apps_only: true, ..Default::default() };
        assert_eq!(order(&infos, &mru, &o, false, 0), vec![2, 3, 5, 4]);
        assert_eq!(order(&infos, &mru, &Options::default(), false, 0), vec![2, 3, 1, 5, 4]);
    }

    #[test]
    fn rows_wrap() {
        // 7 entries, 3 a row: 0 1 2 / 3 4 5 / 6
        assert_eq!(row_step(1, 1, 7, 3), 4);
        assert_eq!(row_step(4, 1, 7, 3), 1, "past the last full row of that column: back to the top");
        assert_eq!(row_step(3, 1, 7, 3), 6);
        assert_eq!(row_step(6, 1, 7, 3), 0);
        assert_eq!(row_step(0, -1, 7, 3), 6);
        assert_eq!(row_step(1, -1, 7, 3), 4, "the last row has no column 1: the row above");
        assert_eq!(row_step(4, -1, 7, 3), 1);
        assert_eq!(row_step(0, 1, 1, 1), 0);
    }

    #[test]
    fn wrapping_clock() {
        assert!(reached(10, 10));
        assert!(reached(11, 10));
        assert!(!reached(9, 10));
        assert!(reached(5, u32::MAX - 5));
    }
}
