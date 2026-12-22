//! The Android on-screen keyboard for Wayland apps. The compositor is the input
//! method of its seat (text-input v3): when the focused client enables a text field, the host
//! shows Android's keyboard for that window with the field's content type, and is told the
//! field's surrounding text and cursor rectangle; what the keyboard does (composition, commits,
//! deletions) comes back through [`Kestrel::ime_update`] as preedit, commit and delete requests.

use smithay::{
    reexports::wayland_protocols::wp::text_input::zv3::server::zwp_text_input_v3::{ContentHint, ContentPurpose},
    utils::{Logical, Rectangle},
    wayland::text_input::{TextInputActivation, TextInputSeat},
};

use crate::state::Kestrel;

/// What the host is told about the focused text field.
#[derive(Debug, Clone, PartialEq)]
pub enum ImeEvent {
    /// A text field in host window `root` (0: the desktop) wants the keyboard. `purpose` is
    /// text-input v3's content purpose and `hint` its hint bits. `tapped`: a press (touch, click,
    /// pen) on the field's app came just before, so the person asked for the field; without one
    /// the field is only recorded and the keyboard stays down (SDL enables text input for every
    /// window at start, and games got the keyboard over them).
    Show { root: u32, purpose: u32, hint: u32, tapped: bool },
    Hide,
    /// The field's text around the cursor; `cursor` and `anchor` are byte offsets into `text`.
    Surrounding { text: String, cursor: u32, anchor: u32 },
    /// The cursor's rectangle in output pixels, relative to host window `root`.
    Cursor { root: u32, x: i32, y: i32, w: i32, h: i32 },
}

/// How long after a press (or its release: GTK asks for the keyboard on the release of a tap)
/// on an app a text field it enables counts as asked for by that press.
pub const FIELD_TAP_MS: u128 = 1500;

/// How far above or below a caret (logical pixels, at least its own height) a press still counts as on its line.
const CARET_SLACK: f64 = 24.0;

/// A text field an app enabled: the host window it is in and its content type.
#[derive(Debug, Clone, Copy, PartialEq)]
pub(crate) struct Field {
    root: u32,
    purpose: u32,
    hint: u32,
}

/// How long a finger may stay down and how far it may move (logical pixels) to be a tap on a field, and how long the app
/// then has to answer it itself.
const TAP_HOLD_MS: u128 = 500;
const TAP_MOVE: f64 = 12.0;
const TAP_ANSWER_MS: u64 = 150;

/// A field that was enabled without a press (it had the focus when the window opened) and is still the active one.
#[derive(Debug, Clone, Copy, PartialEq)]
pub(crate) struct Untapped {
    field: Field,
    /// The field told its text, with the cursor at its start (true) or further on.
    at_start: Option<bool>,
    /// The caret, relative to the focused surface.
    caret: Option<Rectangle<i32, Logical>>,
}

impl Kestrel {
    /// A finger went up at `p` after a touch that began at `start` and was given to the app as such; called before the
    /// release is noted (see [`Self::ime_tap`]).
    pub(crate) fn ime_touch_up(&mut self, start: smithay::utils::Point<f64, Logical>, p: smithay::utils::Point<f64, Logical>) {
        let held = self.last_press.as_ref().map_or(u128::MAX, |(_, at, _)| at.elapsed().as_millis());
        if held <= TAP_HOLD_MS && (p.x - start.x).hypot(p.y - start.y) <= TAP_MOVE {
            self.ime_tap(p);
        }
    }

    /// A tap at `p`, whether the app got it as a touch or as a click; its press is noted. An app whose field
    /// has the focus already may say nothing when it is tapped (Chromium's address bar, focused when its window opens), so a
    /// tap on the line of the field's caret, not left of a caret at the text's start (the buttons before an address bar),
    /// counts as a tap on the field. It waits a moment: the app may close the field, or enable one itself.
    pub(crate) fn ime_tap(&mut self, p: smithay::utils::Point<f64, Logical>) {
        let Some(u) = self.ime_untapped else { return };
        let (Some(at_start), Some(caret)) = (u.at_start, u.caret) else { return };
        if !self.focus_tapped() {
            return;
        }
        let Some(focus) = self.seat.get_keyboard().and_then(|k| k.current_focus()) else { return };
        let caret = self.caret_on_output(&focus, caret);
        if !self.press_on_caret(caret) || (at_start && p.x < caret.loc.x - caret.size.h) {
            return;
        }
        self.ime_tap_due = Some((std::time::Instant::now() + std::time::Duration::from_millis(TAP_ANSWER_MS), u.field));
    }

    /// The app had its moment to answer a tap on its field ([`Self::ime_tap`]); the field still stands as it was.
    fn ime_tap_answered(&mut self) {
        let Some((due, field)) = self.ime_tap_due else { return };
        if std::time::Instant::now() < due {
            return;
        }
        self.ime_tap_due = None;
        if self.ime_on && self.ime_untapped.is_some_and(|now| now.field == field) {
            self.show_field(field, true);
        }
    }

    /// A caret of `focus`, relative to that surface, in output coordinates.
    fn caret_on_output(&self, focus: &smithay::reexports::wayland_server::protocol::wl_surface::WlSurface, rect: Rectangle<i32, Logical>) -> Rectangle<f64, Logical> {
        let origin = self.windows.iter().find(|w| w.is(focus)).map(|w| w.loc - w.geometry_offset()).unwrap_or_default();
        Rectangle::new(
            ((origin.x + rect.loc.x) as f64, (origin.y + rect.loc.y) as f64).into(),
            (rect.size.w as f64, rect.size.h as f64).into(),
        )
    }

    /// A press or release at `p` (touch, mouse button, pen tip): its app may enable a text field
    /// in answer (see [`ImeEvent::Show`]).
    pub(crate) fn note_press(&mut self, p: smithay::utils::Point<f64, Logical>) {
        use smithay::reexports::wayland_server::Resource;
        let client = self.surface_under(p).and_then(|(s, _)| self.dh.get_client(s.id()).ok());
        self.last_press = client.map(|c| (c.id(), std::time::Instant::now(), p));
    }

    /// Whether the focused app was pressed on within [`FIELD_TAP_MS`].
    fn focus_tapped(&self) -> bool {
        use smithay::reexports::wayland_server::Resource;
        let Some((id, at, _)) = &self.last_press else { return false };
        if at.elapsed().as_millis() > FIELD_TAP_MS {
            return false;
        }
        let focus = self.seat.get_keyboard().and_then(|k| k.current_focus());
        focus.and_then(|s| self.dh.get_client(s.id()).ok()).is_some_and(|c| c.id() == *id)
    }

    /// Whether the last press on the focused app landed on the line of `caret` (output coordinates): a
    /// Windows program shows a caret wherever its focus goes, so a press counts for the caret only when
    /// it was on that text (a tap into a field or a text area moves the caret to the tap); a press on a
    /// button that opens a page with a text box, or on a list beside a field, does not.
    fn press_on_caret(&self, caret: Rectangle<f64, Logical>) -> bool {
        let Some((_, _, at)) = &self.last_press else { return false };
        if caret.size.h <= 0.0 {
            return false; // no caret (Wine's empty rectangle when a window takes the keyboard)
        }
        let slack = caret.size.h.max(CARET_SLACK);
        at.y >= caret.loc.y - slack && at.y <= caret.loc.y + caret.size.h + slack
    }

    /// The compositor acts as the seat's input method (no zwp_input_method_v2 client).
    pub(crate) fn init_ime(&self) {
        self.seat.text_input().set_compositor_input_method(true);
    }

    /// The host window the focused surface is shown in (0: the desktop).
    fn focused_root(&self) -> u32 {
        if !self.per_app {
            return 0;
        }
        let focus = self.seat.get_keyboard().and_then(|k| k.current_focus());
        focus.and_then(|s| self.windows.iter().find(|w| w.is(&s)).map(|w| w.id)).unwrap_or(0)
    }

    /// What the keyboard did since the last update, applied atomically (text-input v3 order:
    /// the old preedit goes, `delete_before`/`delete_after` bytes around the cursor go, `commit`
    /// is inserted, the new preedit shows with its cursor at the given byte offsets).
    pub fn ime_update(&mut self, delete_before: u32, delete_after: u32, commit: Option<String>, preedit: Option<(String, i32, i32)>) {
        let ti = self.seat.text_input();
        ti.with_active_text_input(|t, _| {
            if delete_before > 0 || delete_after > 0 {
                t.delete_surrounding_text(delete_before, delete_after);
            }
            if let Some(c) = &commit {
                t.commit_string(Some(c.clone()));
            }
            match &preedit {
                Some((p, b, e)) => t.preedit_string(Some(p.clone()), *b, *e),
                None => t.preedit_string(None, 0, 0),
            }
        });
        ti.done(false);
    }

    fn ime_event(&mut self, ev: ImeEvent) {
        self.with_backend(|b| b.ime_event(ev));
    }
}

/// A connection to Xwayland that holds keycodes lent to X11 clients while text the layout lacks is typed.
pub struct TypingX {
    conn: smithay::reexports::x11rb::rust_connection::RustConnection,
    /// The lent keycodes and the character each stands for.
    lent: Vec<(u8, char)>,
}

/// How long lent keycodes stay mapped after the last typing call: X clients read the keycode table when they next
/// need it (a MappingNotify only says it changed), so it must outlast them.
const LEND_HOLD_MS: u64 = 400;

impl Kestrel {
    /// Types `text` as key presses into the focused app (for apps without text-input:
    /// X11 apps through Xwayland, terminals, older toolkits). Characters the layout may not have
    /// are typed through a temporary keymap holding exactly them (as wtype does); the user's
    /// keymap comes back right after. Wayland clients apply keymap changes in order with the keys.
    /// A client with a text field open (text-input) gets the text committed to the field instead. X11
    /// clients do not follow the keymap Xwayland is sent (it is not applied while it runs as an app
    /// of the guest, and clients read it late anyway): the characters the layout lacks are lent
    /// unused keycodes on the X server itself (`ChangeKeyboardMapping`, as xdotool does) and the
    /// keys are sent as ordinary key events.
    pub fn type_text(&mut self, text: &str) {
        use smithay::input::keyboard::xkb;
        let Some(kb) = self.seat.get_keyboard() else { return };
        let chars: Vec<char> = text.chars().filter(|c| !c.is_control() || *c == '\n' || *c == '\t').collect();
        if chars.is_empty() {
            return;
        }
        if self.ime_on {
            self.commit_text(&chars);
            return;
        }
        // where each character is on the layout in use (not just the first): (keycode, needs Shift)
        let caps = kb.modifier_state().caps_lock;
        let found: Vec<Option<(u32, bool)>> = kb.with_xkb_state(self, |ctx| {
            let xkb_guard = ctx.xkb().lock().unwrap();
            let keymap = unsafe { xkb_guard.keymap() };
            let layout = unsafe { xkb_guard.state() }.serialize_layout(xkb::STATE_LAYOUT_EFFECTIVE);
            chars
                .iter()
                .map(|c| {
                    let want = match c {
                        '\n' => xkb::Keysym::Return,
                        '\t' => xkb::Keysym::Tab,
                        c => xkb::utf32_to_keysym(*c as u32),
                    };
                    let (min, max) = (keymap.min_keycode().raw(), keymap.max_keycode().raw());
                    for level in 0..2u32 {
                        for kc in min..=max {
                            let k = xkb::Keycode::new(kc);
                            if keymap.key_get_syms_by_level(k, layout, level).contains(&want) {
                                // Caps Lock swaps the levels of letter keys only (xkb's
                                // ALPHABETIC type: a lower and an upper case of one letter),
                                // not of keys like AZERTY's é/2
                                let ch = |l: u32| keymap.key_get_syms_by_level(k, layout, l).first().and_then(|s| char::from_u32(xkb::keysym_to_utf32(*s)));
                                let letter_key = match (ch(0), ch(1)) {
                                    (Some(a), Some(b)) => a != b && a.is_lowercase() && a.to_uppercase().eq(std::iter::once(b)),
                                    _ => false,
                                };
                                return Some((kc, (level == 1) != (caps && letter_key)));
                            }
                        }
                    }
                    None
                })
                .collect()
        });
        if found.iter().all(|f| f.is_some()) {
            // all on the layout (most text): the user's own keys, no keymap change, so X11 apps
            // (which take a keymap change asynchronously) get them right too
            for (kc, shift) in found.into_iter().flatten() {
                self.press_key(kc, shift);
            }
            return;
        }
        if self.focus_is_x11() && self.type_on_x(&chars, &found) {
            return;
        }
        // a temporary keymap holds at most 200 characters: longer text goes in pieces
        let mut start = 0;
        while start < chars.len() {
            let mut unique: Vec<char> = Vec::new();
            let mut end = start;
            while end < chars.len() && (unique.contains(&chars[end]) || unique.len() < 200) {
                if !unique.contains(&chars[end]) {
                    unique.push(chars[end]);
                }
                end += 1;
            }
            self.type_with_keymap(&chars[start..end]);
            start = end;
        }
    }

    /// Whether the keyboard focus is an X11 window.
    fn focus_is_x11(&self) -> bool {
        let Some(s) = self.seat.get_keyboard().and_then(|k| k.current_focus()) else { return false };
        self.windows.iter().any(|w| w.is(&s) && matches!(w.kind, crate::window::Kind::X11(_)))
    }

    /// Commits `chars` to the focused text field (text-input v3) in runs; Enter and Tab stay keys (a terminal or a
    /// form wants the key, not a control character in the text).
    fn commit_text(&mut self, chars: &[char]) {
        let mut run = String::new();
        for c in chars {
            if *c == '\n' || *c == '\t' {
                if !run.is_empty() {
                    self.ime_update(0, 0, Some(std::mem::take(&mut run)), None);
                }
                // X keycodes of evdev Return (28) and Tab (15)
                self.press_key(if *c == '\n' { 36 } else { 23 }, false);
            } else {
                run.push(*c);
            }
        }
        if !run.is_empty() {
            self.ime_update(0, 0, Some(run), None);
        }
    }

    /// Types `chars` into an X11 client: those the layout has (`found`) as its own keys, the others on keycodes lent
    /// by the X server. False when Xwayland cannot be reached (the caller falls back to the temporary keymap).
    fn type_on_x(&mut self, chars: &[char], found: &[Option<(u32, bool)>]) -> bool {
        use smithay::reexports::x11rb::{connection::Connection, protocol::xproto::ConnectionExt, rust_connection::{DefaultStream, RustConnection}};
        use smithay::input::keyboard::xkb;
        if self.typing_x.is_none() {
            let Some(path) = self.xwayland.as_ref().map(|x| x.sock.clone()) else { return false };
            let conn = std::os::unix::net::UnixStream::connect(&path)
                .and_then(DefaultStream::from_unix_stream)
                .map_err(|e| e.to_string())
                .and_then(|(s, _)| RustConnection::connect_to_stream(s, 0).map_err(|e| e.to_string()));
            match conn {
                Ok(conn) => self.typing_x = Some(TypingX { conn, lent: Vec::new() }),
                Err(e) => {
                    log::warn!("typing: no X connection: {e}");
                    return false;
                }
            }
        }
        let tx = self.typing_x.as_mut().unwrap();
        // the characters that need a keycode, and the keycodes the X server has no key for
        let mut need: Vec<char> = Vec::new();
        for (c, f) in chars.iter().zip(found) {
            if f.is_none() && !need.contains(c) && !tx.lent.iter().any(|(_, l)| l == c) {
                need.push(*c);
            }
        }
        if !need.is_empty() {
            let setup = tx.conn.setup();
            let (min, max) = (setup.min_keycode, setup.max_keycode);
            let table = match tx.conn.get_keyboard_mapping(min, max - min + 1).map_err(|e| e.to_string()).and_then(|c| c.reply().map_err(|e| e.to_string())) {
                Ok(t) => t,
                Err(e) => {
                    log::warn!("typing: keyboard mapping: {e}");
                    return false;
                }
            };
            let per = table.keysyms_per_keycode.max(1) as usize;
            let mut free = (min..=max).rev().filter(|k| {
                let i = (*k - min) as usize * per;
                table.keysyms.get(i..i + per).is_some_and(|s| s.iter().all(|x| *x == 0)) // lent ones are mapped: not free
            });
            for c in need {
                let Some(k) = free.next() else {
                    log::warn!("typing: no free keycode");
                    return false;
                };
                let sym = xkb::utf32_to_keysym(c as u32).raw();
                // the keysym twice: one alone on a key is taken for a letter with a lower and an upper case (Đ would come out as đ)
                if tx.conn.change_keyboard_mapping(1, k, 2, &[sym, sym]).is_err() {
                    return false;
                }
                tx.lent.push((k, c));
            }
            // the server has the new table before the first key goes to Xwayland
            if tx.conn.get_input_focus().map_err(|e| e.to_string()).and_then(|c| c.reply().map_err(|e| e.to_string())).is_err() {
                return false;
            }
        }
        let lent: Vec<(u8, char)> = tx.lent.clone();
        for (c, f) in chars.iter().zip(found) {
            match f {
                Some((kc, shift)) => self.press_key(*kc, *shift),
                None => {
                    if let Some((k, _)) = lent.iter().find(|(_, l)| l == c) {
                        self.press_key(*k as u32, false);
                    }
                }
            }
        }
        // the keycodes go back to the server once the clients have read them
        self.typing_gen = self.typing_gen.wrapping_add(1);
        let gen = self.typing_gen;
        use smithay::reexports::calloop::timer::{TimeoutAction, Timer};
        let Some(handle) = self.loop_handle.clone() else { return true };
        let _ = handle.insert_source(Timer::from_duration(std::time::Duration::from_millis(LEND_HOLD_MS)), move |_, _, k: &mut Kestrel| {
            if k.typing_gen == gen {
                if let Some(tx) = k.typing_x.take() {
                    for (kc, _) in &tx.lent {
                        let _ = tx.conn.change_keyboard_mapping(1, *kc, 2, &[0, 0]);
                    }
                    let _ = tx.conn.flush();
                }
            }
            TimeoutAction::Drop
        });
        true
    }

    /// Presses and releases X keycode `kc`, with Shift (evdev 42) held around it if `shift`.
    fn press_key(&mut self, kc: u32, shift: bool) {
        use smithay::{backend::input::KeyState, input::keyboard::FilterResult, utils::SERIAL_COUNTER};
        let Some(kb) = self.seat.get_keyboard() else { return };
        let time = smithay::backend::input::InputTime::from_millis(self.start.elapsed().as_millis() as u32);
        let press = |kb: &smithay::input::keyboard::KeyboardHandle<Kestrel>, this: &mut Kestrel, code: u32, state: KeyState| {
            kb.input::<(), _>(this, smithay::input::keyboard::Keycode::new(code), state, SERIAL_COUNTER.next_serial(), time, |_, _, _| FilterResult::Forward);
        };
        const SHIFT: u32 = 42 + 8;
        // a Shift already held (the key row's, a hardware one) stays held: pressing and releasing
        // it here would release the user's
        let held = kb.pressed_keys().iter().any(|k| k.raw() == SHIFT || k.raw() == 54 + 8);
        let shift = shift && !held;
        if shift {
            press(&kb, self, SHIFT, KeyState::Pressed);
        }
        press(&kb, self, kc, KeyState::Pressed);
        press(&kb, self, kc, KeyState::Released);
        if shift {
            press(&kb, self, SHIFT, KeyState::Released);
        }
    }

    /// Characters the layout lacks: a temporary keymap holding exactly them (as wtype does),
    /// the user's keymap back right after. Wayland clients apply it in order with the keys.
    fn type_with_keymap(&mut self, chars: &[char]) {
        use smithay::{backend::input::KeyState, input::keyboard::FilterResult, utils::SERIAL_COUNTER};
        let Some(kb) = self.seat.get_keyboard() else { return };
        let mut unique: Vec<char> = Vec::new();
        for c in chars {
            if !unique.contains(c) {
                unique.push(*c);
            }
        }
        // the user's keymap, active layout and locks (Caps, Num Lock) come back afterwards
        let (original, depressed_mods, locked_mods, locked_layout) = kb.with_xkb_state(self, |ctx| {
            let x = ctx.xkb().lock().unwrap();
            let st = unsafe { x.state() };
            (
                x.keymap_as_string(),
                st.serialize_mods(smithay::input::keyboard::xkb::STATE_MODS_DEPRESSED),
                st.serialize_mods(smithay::input::keyboard::xkb::STATE_MODS_LOCKED),
                st.serialize_layout(smithay::input::keyboard::xkb::STATE_LAYOUT_EFFECTIVE),
            )
        });
        let mut codes = String::new();
        let mut syms = String::new();
        for (i, c) in unique.iter().enumerate() {
            codes += &format!("    <K{i}> = {};\n", 9 + i);
            let sym = match c {
                '\n' => "Return".to_string(),
                '\t' => "Tab".to_string(),
                c => format!("U{:04X}", *c as u32),
            };
            syms += &format!("    key <K{i}> {{ [ {sym} ] }};\n");
        }
        let keymap = format!(
            "xkb_keymap {{\n  xkb_keycodes \"kestrel\" {{\n    minimum = 8;\n    maximum = 255;\n{codes}  }};\n  xkb_types \"kestrel\" {{ include \"complete\" }};\n  xkb_compatibility \"kestrel\" {{ include \"complete\" }};\n  xkb_symbols \"kestrel\" {{\n{syms}  }};\n}};\n"
        );
        // no labels for this keymap: the user's own comes back below
        self.typing_keymap = true;
        if let Err(e) = kb.set_keymap_from_string(self, keymap) {
            log::warn!("typing keymap: {e:?}");
            self.typing_keymap = false;
            return;
        }
        let time = self.start.elapsed().as_millis() as u32;
        for c in chars {
            let Some(i) = unique.iter().position(|u| u == c) else { continue };
            let code = smithay::input::keyboard::Keycode::new(9 + i as u32);
            for state in [KeyState::Pressed, KeyState::Released] {
                kb.input::<(), _>(self, code, state, SERIAL_COUNTER.next_serial(), smithay::backend::input::InputTime::from_millis(time), |_, _, _| FilterResult::Forward);
            }
        }
        let restored = kb.set_keymap_from_string(self, original);
        self.typing_keymap = false;
        if let Err(e) = restored {
            log::warn!("restoring the keymap: {e:?}");
            return;
        }
        // the modifiers still held (the key row's Ctrl, a hardware Shift) come back too
        kb.with_xkb_state(self, |mut ctx| ctx.set_modifier_mask(depressed_mods, 0, locked_mods, locked_layout));
        self.report_locks();
    }
}

impl Kestrel {
    fn show_field(&mut self, f: Field, tapped: bool) {
        self.ime_on = true;
        let touch = self.seat.get_keyboard().and_then(|k| k.current_focus()).is_some_and(|s| self.client_takes_touch(&s));
        self.ime_untapped = (!tapped && touch).then_some(Untapped { field: f, at_start: None, caret: None });
        self.ime_event(ImeEvent::Show { root: f.root, purpose: f.purpose, hint: f.hint, tapped });
    }

    /// The enabled field says where it is (its text or its cursor): a field held back since its
    /// enable is shown now, tapped by a press as before; one shown bare is shown again as tapped
    /// when a press on its app came just before (a Windows program's caret after a tap: Wine
    /// enables a field for every window that takes the keyboard, a real one shows a caret) and,
    /// when the caret is known, landed on the caret's line ([`Kestrel::press_on_caret`]).
    fn field_located(&mut self, caret: Option<Rectangle<f64, Logical>>) {
        if let Some(f) = self.ime_pending.take() {
            let tapped = self.focus_tapped();
            self.show_field(f, tapped);
        } else if self.ime_bare.is_some() && self.focus_tapped() && caret.is_none_or(|c| self.press_on_caret(c)) {
            let f = self.ime_bare.take().unwrap();
            self.show_field(f, true);
        }
    }

    /// After each dispatch: a field enabled with neither text nor cursor. From an app that never
    /// asked for touch (Wine's Wayland driver, which enables a field for every window that takes
    /// the keyboard) it is shown untapped, so the keyboard stays down until the field shows a
    /// cursor after a press, or is opened by hand. Other apps (SDL, browsers, Qt) may enable a
    /// field on a tap without ever saying where it is: a press on them just before counts at once.
    ///
    /// A nested desktop (KDE Plasma, GNOME) takes touch itself and passes on the fields of the
    /// apps inside it: when its helper says the front app is a Windows program (Wine's app id is
    /// the program's .exe name), the field is held back as for Wine on Kestrel's own display, so
    /// focus moving to a button of an installer's next page brings no keyboard.
    pub fn ime_flush(&mut self) {
        self.ime_tap_answered();
        if let Some(f) = self.ime_pending.take() {
            let focus = self.seat.get_keyboard().and_then(|k| k.current_focus());
            if focus.is_some_and(|s| self.client_takes_touch(&s)) && !self.nested_front_is_windows_program() {
                let tapped = self.focus_tapped();
                self.show_field(f, tapped);
            } else {
                self.show_field(f, false);
                self.ime_bare = Some(f);
            }
        }
    }

    /// The keyboard focus moved: no field of the old focus is shown later.
    pub(crate) fn ime_forget(&mut self) {
        self.ime_pending = None;
        self.ime_bare = None;
        self.ime_untapped = None;
        self.ime_tap_due = None;
    }
}

impl TextInputActivation for Kestrel {
    /// The field is shown once the client's commit is done (its text and cursor come after the
    /// enable in the same commit), or at the end of the dispatch ([`Kestrel::ime_flush`]).
    fn activated(&mut self, content_type: Option<(ContentHint, ContentPurpose)>) {
        let (hint, purpose) = content_type.unwrap_or((ContentHint::empty(), ContentPurpose::Normal));
        let root = self.focused_root();
        self.ime_bare = None;
        self.ime_pending = Some(Field { root, purpose: purpose as u32, hint: hint.bits() });
    }

    fn deactivated(&mut self) {
        self.ime_forget();
        if self.ime_on {
            self.ime_on = false;
            self.ime_event(ImeEvent::Hide);
        }
    }

    fn surrounding_text(&mut self, text: &str, cursor: u32, anchor: u32) {
        self.field_located(None);
        if let Some(u) = &mut self.ime_untapped {
            u.at_start = Some(cursor.min(anchor) == 0);
        }
        self.ime_event(ImeEvent::Surrounding { text: text.to_string(), cursor, anchor });
    }

    fn cursor_rectangle(&mut self, rect: Rectangle<i32, Logical>) {
        let Some(focus) = self.seat.get_keyboard().and_then(|k| k.current_focus()) else {
            self.field_located(None);
            return;
        };
        // surface-local → output, then relative to its host window
        let origin = self.windows.iter().find(|w| w.is(&focus)).map(|w| w.loc - w.geometry_offset()).unwrap_or_default();
        self.field_located(Some(self.caret_on_output(&focus, rect)));
        if let Some(u) = &mut self.ime_untapped {
            u.caret = Some(rect);
        }
        let k = self.scale();
        let px = |v: i32| (v as f64 * k).round() as i32;
        let root = self.focused_root();
        self.ime_event(ImeEvent::Cursor { root, x: px(origin.x + rect.loc.x), y: px(origin.y + rect.loc.y), w: px(rect.size.w), h: px(rect.size.h) });
    }
}
