//! Clipboard bridge: Wayland clipboard ↔ the host's (Android `ClipboardManager`).
//!
//! Host → Linux: [`Kestrel::set_host_clipboard`] offers the text as a compositor-owned selection;
//! clients read it through `send_selection`. Linux → host: when a client sets the clipboard,
//! the text is read from it on a helper thread and passed to `clipboard_sink`. The last text seen
//! in either direction is remembered so a copy does not bounce back and forth.

use std::{
    io::{Read, Write},
    os::fd::{FromRawFd, OwnedFd},
    sync::{Arc, Mutex},
    thread,
};

use smithay::{
    input::Seat,
    wayland::selection::{
        data_device::{
            clear_data_device_selection, current_data_device_selection_userdata, request_data_device_client_selection, set_data_device_selection,
        },
        primary_selection::{clear_primary_selection, current_primary_selection_userdata, request_primary_client_selection, set_primary_selection},
        SelectionHandler, SelectionSource, SelectionTarget,
    },
};

use crate::state::Kestrel;

pub const TEXT_TYPES: [&str; 5] = ["text/plain;charset=utf-8", "text/plain", "UTF8_STRING", "TEXT", "STRING"];
/// Larger clipboard contents are not mirrored (they stay usable inside Linux).
pub const MAX_BYTES: usize = 16 << 20;

/// The selection text is capped here for the bubble (a selection longer than this gets none).
pub const MAX_SELECTION_BYTES: usize = 64 << 10;
/// After a selection gesture ends, the primary selection may still change for this long (an app
/// that sets it only once the button is up).
pub const SELECTION_WAIT_MS: u32 = 150;
/// The same for a nested desktop, whose selection comes through its helper's file.
pub const NESTED_SELECTION_WAIT_MS: u32 = 400;

pub type Sink = Arc<dyn Fn(String) + Send + Sync>;
/// `(root, x, y, text)`: a selection finished by a gesture, at output pixel (x, y) of host window `root`.
pub type SelectionSink = Arc<dyn Fn(u32, i32, i32, String) + Send + Sync>;

/// What a compositor-set selection holds: text to write, or "the X11 side owns it".
#[derive(Clone)]
pub enum SelData {
    Bytes(Arc<Vec<u8>>),
    X11,
}

/// A selection gesture that ended and waits for the primary selection to change.
#[derive(Clone, Copy, Debug)]
pub struct SelectionWait {
    pub root: u32,
    pub x: i32,
    pub y: i32,
    /// When the gesture began and when the wait is over (the compositor's clock, ms).
    pub began: u32,
    pub deadline: u32,
}

#[derive(Default, Clone)]
pub struct ClipboardBridge {
    pub sink: Option<Sink>,
    pub selection_sink: Option<SelectionSink>,
    last: Arc<Mutex<Option<String>>>,
    /// A client set the clipboard: read it (in this mime type) after the current dispatch.
    pending: Option<String>,
    /// The primary selection last changed to text: when (the compositor's clock, ms) and the type.
    pub primary: Option<(u32, String)>,
    pub wait: Option<SelectionWait>,
    /// An X11 window has the keyboard focus / lost it at this time (the compositor's clock, ms).
    x11_focused: bool,
    x11_left_at: Option<u32>,
    /// What X11 clients should see of the Wayland side's clipboard / primary selection (types
    /// offered by a non-X11 owner), replayed when the window manager starts or restarts.
    x11_offers: [Option<Vec<String>>; 2],
}

/// An X11 client may read the Wayland side's selections while an X11 window has the focus, and
/// for this long after (a menu or dialog taking the focus away mid-paste).
const X11_ACCESS_GRACE_MS: u32 = 3000;

impl ClipboardBridge {
    fn slot(ty: SelectionTarget) -> usize {
        match ty {
            SelectionTarget::Clipboard => 0,
            SelectionTarget::Primary => 1,
        }
    }

    /// The types selection `ty` is to be offered to X11 in (`None`: nothing, or X11 owns it).
    pub fn x11_offer(&self, ty: SelectionTarget) -> Option<Vec<String>> {
        self.x11_offers[Self::slot(ty)].clone()
    }

    /// Keyboard focus moved to an X11 window (`on_x11`) or away from them.
    pub fn x11_focus_changed(&mut self, on_x11: bool, now: u32) {
        if self.x11_focused && !on_x11 {
            self.x11_left_at = Some(now);
        }
        self.x11_focused = on_x11;
    }

    /// Whether an X11 client may read the selections now: an X11 window has, or just had,
    /// the keyboard focus. A Wayland terminal's `xclip -o` is the exception: it gets nothing.
    pub fn x11_may_read(&self, now: u32) -> bool {
        self.x11_focused || self.x11_left_at.is_some_and(|t| now.wrapping_sub(t) < X11_ACCESS_GRACE_MS)
    }
}

/// `a` is at or after `b` on the wrapping ms clock.
fn at_or_after(a: u32, b: u32) -> bool {
    a.wrapping_sub(b) < u32::MAX / 2
}

/// The first of `TEXT_TYPES` that `offered` has.
fn text_type(offered: &[String]) -> Option<String> {
    TEXT_TYPES.iter().find(|t| offered.iter().any(|o| o == *t)).map(|t| t.to_string())
}

impl Kestrel {
    /// The host's clipboard changed (or the desktop gained focus): offer its text to Linux.
    pub fn set_host_clipboard(&mut self, text: String) {
        {
            let mut last = self.clipboard.last.lock().unwrap();
            if last.as_deref() == Some(text.as_str()) {
                return;
            }
            *last = Some(text.clone());
        }
        // a nested desktop keeps its own clipboard: its helper writes the text there
        self.nested_send_text(&text, false);
        let seat = self.seat.clone();
        let types: Vec<String> = TEXT_TYPES.iter().map(|s| s.to_string()).collect();
        set_data_device_selection(&self.dh, &seat, types.clone(), SelData::Bytes(Arc::new(text.into_bytes())));
        // X11 clients hear of it from the window manager, not from Wayland
        self.x11_selection(SelectionTarget::Clipboard, Some(types));
    }

    /// Text to paste (the bubble's Paste): offered on the clipboard and the primary selection, then
    /// Shift+Insert, which pastes whichever one the app reads.
    pub fn paste_text(&mut self, text: String) {
        if text.is_empty() {
            return;
        }
        *self.clipboard.last.lock().unwrap() = Some(text.clone());
        // a nested desktop: its helper puts the text on the desktop's own clipboard and primary
        // selection, and the keys follow once it says so
        let sent = self.nested_send_text(&text, true);
        let seat = self.seat.clone();
        let types: Vec<String> = TEXT_TYPES.iter().map(|s| s.to_string()).collect();
        let data = SelData::Bytes(Arc::new(text.into_bytes()));
        set_data_device_selection(&self.dh, &seat, types.clone(), data.clone());
        set_primary_selection(&self.dh, &seat, types.clone(), data);
        self.x11_selection(SelectionTarget::Clipboard, Some(types.clone()));
        self.x11_selection(SelectionTarget::Primary, Some(types));
        match sent {
            Some(seq) => self.nested_paste_when_acked(seq),
            None => self.paste_keys(),
        }
    }

    /// Shift+Insert, which pastes whichever selection the app reads. Modifiers held (Ctrl latched
    /// on the key row) are let go for the press and pressed again after, so it is never
    /// Ctrl+Shift+Insert (as `back_input` does for Back).
    fn paste_keys(&mut self) {
        const KEY_LEFTSHIFT: u32 = 42;
        const KEY_INSERT: u32 = 110;
        // evdev: Ctrl, Shift, Alt, Meta, left and right
        const MODS: [u32; 8] = [29, 97, 42, 54, 56, 100, 125, 126];
        let held: Vec<u32> = self
            .seat
            .get_keyboard()
            .map(|kb| kb.pressed_keys().into_iter().map(|k| k.raw() - 8).filter(|k| MODS.contains(k)).collect())
            .unwrap_or_default();
        let now = (self.clock)();
        for k in &held {
            self.key_input(*k, false, now);
        }
        self.key_input(KEY_LEFTSHIFT, true, now);
        self.key_input(KEY_INSERT, true, now);
        self.key_input(KEY_INSERT, false, now);
        self.key_input(KEY_LEFTSHIFT, false, now);
        for k in &held {
            self.key_input(*k, true, now);
        }
        self.report_locks();
    }

    /// The keys wait for the helper's `ack` of command `seq` (at most 600 ms: then they go anyway,
    /// the text is on the Wayland selection too).
    fn nested_paste_when_acked(&mut self, seq: u64) {
        use smithay::reexports::calloop::timer::{Timer, TimeoutAction};
        if self.nested_acked(seq) {
            return self.paste_keys();
        }
        let Some(handle) = self.loop_handle.clone() else { return self.paste_keys() };
        let step = std::time::Duration::from_millis(15);
        let deadline = std::time::Instant::now() + std::time::Duration::from_millis(600);
        let timer = Timer::from_duration(step);
        let _ = handle.insert_source(timer, move |_, _, k: &mut Kestrel| {
            if k.nested_acked(seq) || std::time::Instant::now() >= deadline {
                k.paste_keys();
                TimeoutAction::Drop
            } else {
                TimeoutAction::ToDuration(step)
            }
        });
    }

    /// Tells the X window manager of a selection X11 clients cannot see otherwise (`None`: cleared).
    pub(crate) fn x11_selection(&mut self, ty: SelectionTarget, mime_types: Option<Vec<String>>) {
        // remembered: Xwayland may start (or restart) after the selection was set
        self.clipboard.x11_offers[ClipboardBridge::slot(ty)] = mime_types.clone();
        let Some(wm) = self.xwayland.as_mut().and_then(|x| x.wm.as_mut()) else { return };
        if let Err(e) = wm.new_selection(ty, mime_types) {
            log::warn!("X11 selection {ty:?}: {e}");
        }
    }

    /// The X window manager is ready (it started, or restarted): X11 clients hear of the
    /// selections set meanwhile. The ones the old X11 side owned are dropped.
    pub fn x11_wm_ready(&mut self) {
        for ty in [SelectionTarget::Clipboard, SelectionTarget::Primary] {
            // an X11 owner died with the old Xwayland
            self.x11_cleared(ty);
            if let Some(types) = self.clipboard.x11_offer(ty) {
                self.x11_selection(ty, Some(types));
            }
        }
    }

    /// A selection changed: a client set it (`new_selection`) or an X11 client did (`from_x11`).
    /// The clipboard's text is read after the dispatch for the host; the primary selection's change
    /// is remembered for the selection gestures. Empty `mime_types`: it was cleared.
    pub fn selection_changed(&mut self, ty: SelectionTarget, mime_types: Vec<String>, from_x11: bool) {
        let text = text_type(&mime_types);
        match ty {
            SelectionTarget::Clipboard => {
                if self.clipboard.sink.is_some() && !mime_types.is_empty() {
                    self.clipboard.pending = text;
                }
            }
            SelectionTarget::Primary => {
                if let Some(mime) = text {
                    self.clipboard.primary = Some(((self.clock)(), mime));
                }
            }
        }
        if !from_x11 {
            self.x11_selection(ty, (!mime_types.is_empty()).then_some(mime_types));
        }
    }

    /// True when the X11 side owns selection `ty` (a `SelData::X11` set by the window manager).
    fn x11_owns(&self, ty: SelectionTarget) -> bool {
        match ty {
            SelectionTarget::Clipboard => current_data_device_selection_userdata(&self.seat).is_some_and(|d| matches!(*d, SelData::X11)),
            SelectionTarget::Primary => current_primary_selection_userdata(&self.seat).is_some_and(|d| matches!(*d, SelData::X11)),
        }
    }

    /// Has the owner of selection `ty` write it, in `mime`, to `fd`: the X11 side through the window
    /// manager, a Wayland client through its source. False when it cannot (nothing set, or the
    /// compositor's own text, which the host already has).
    fn read_selection(&mut self, ty: SelectionTarget, mime: String, fd: OwnedFd) -> bool {
        if self.x11_owns(ty) {
            let Some(wm) = self.xwayland.as_mut().and_then(|x| x.wm.as_mut()) else { return false };
            return wm.send_selection(ty, mime, fd).is_ok();
        }
        match ty {
            SelectionTarget::Clipboard => request_data_device_client_selection(&self.seat, mime, fd).is_ok(),
            SelectionTarget::Primary => request_primary_client_selection(&self.seat, mime, fd).is_ok(),
        }
    }

    /// An X11 client reads the Wayland side's selection `ty` (the compositor's text, or a Wayland
    /// client's).
    pub fn serve_x11_read(&mut self, ty: SelectionTarget, mime: String, fd: OwnedFd) {
        let bytes = match ty {
            SelectionTarget::Clipboard => current_data_device_selection_userdata(&self.seat).map(|d| d.clone()),
            SelectionTarget::Primary => current_primary_selection_userdata(&self.seat).map(|d| d.clone()),
        };
        match bytes {
            Some(SelData::Bytes(b)) => write_bytes(fd, b),
            Some(SelData::X11) => {}
            None => {
                let _ = self.read_selection(ty, mime, fd);
            }
        }
    }

    /// An X11 client cleared selection `ty`: the Wayland side drops it too when it was theirs.
    pub fn x11_cleared(&mut self, ty: SelectionTarget) {
        if !self.x11_owns(ty) {
            return;
        }
        let seat = self.seat.clone();
        match ty {
            SelectionTarget::Clipboard => clear_data_device_selection(&self.dh, &seat),
            SelectionTarget::Primary => clear_primary_selection(&self.dh, &seat),
        }
    }

    /// An X11 client set selection `ty`: it becomes the Wayland side's, served through the window manager.
    pub fn x11_set(&mut self, ty: SelectionTarget, mime_types: Vec<String>) {
        let seat = self.seat.clone();
        self.clipboard.x11_offers[ClipboardBridge::slot(ty)] = None;
        match ty {
            SelectionTarget::Clipboard => set_data_device_selection(&self.dh, &seat, mime_types.clone(), SelData::X11),
            SelectionTarget::Primary => set_primary_selection(&self.dh, &seat, mime_types.clone(), SelData::X11),
        }
        self.selection_changed(ty, mime_types, true);
    }

    /// A touch selection gesture ended at output pixel (`x`, `y`) of host window `root`; it began
    /// `began_ago` ms ago. The bubble is offered when the primary selection changed since (read
    /// in `flush_clipboard`, which waits up to [`SELECTION_WAIT_MS`] for an app that sets it late).
    pub(crate) fn selection_gesture(&mut self, root: u32, x: i32, y: i32, began_ago: u32) {
        let now = (self.clock)();
        // a nested desktop's selection reaches Kestrel through its helper's file, later than a client's
        let wait_ms = if self.nested && !self.per_app { NESTED_SELECTION_WAIT_MS } else { SELECTION_WAIT_MS };
        self.clipboard.wait = Some(SelectionWait { root, x, y, began: now.wrapping_sub(began_ago), deadline: now.wrapping_add(wait_ms) });
        // a nested desktop's selection arrives in the helper's file, which wakes nobody: look now
        // and then until the wait is over
        if self.nested && !self.per_app {
            self.nested_selection_poll();
        }
    }

    fn nested_selection_poll(&mut self) {
        self.flush_selection_gesture();
        if self.clipboard.wait.is_none() {
            return;
        }
        let Some(handle) = self.loop_handle.clone() else { return };
        let timer = smithay::reexports::calloop::timer::Timer::from_duration(std::time::Duration::from_millis(25));
        let _ = handle.insert_source(timer, |_, _, k: &mut Kestrel| {
            k.flush_selection_gesture();
            if k.clipboard.wait.is_some() {
                smithay::reexports::calloop::timer::TimeoutAction::ToDuration(std::time::Duration::from_millis(25))
            } else {
                smithay::reexports::calloop::timer::TimeoutAction::Drop
            }
        });
    }
}

impl Kestrel {
    /// Reads a clipboard a client just set and passes it to the host (called after each dispatch).
    pub fn flush_clipboard(&mut self) {
        self.flush_selection_gesture();
        let Some(mime) = self.clipboard.pending.take() else { return };
        let Some(sink) = self.clipboard.sink.clone() else { return };
        let Some((rd, wr)) = pipe() else { return };
        if !self.read_selection(SelectionTarget::Clipboard, mime, wr) {
            return;
        }
        let last = self.clipboard.last.clone();
        // the client writes when it next dispatches: read on a thread, never in the event loop
        thread::spawn(move || {
            let mut f = std::fs::File::from(rd);
            let mut buf = Vec::new();
            let mut chunk = [0u8; 65536];
            loop {
                if !wait_fd(&f, libc::POLLIN, PEER_TIMEOUT_MS) {
                    return;
                }
                match f.read(&mut chunk) {
                    Ok(0) => break,
                    Ok(n) => buf.extend_from_slice(&chunk[..n]),
                    Err(_) => return,
                }
                if buf.len() > MAX_BYTES {
                    return;
                }
            }
            let text = String::from_utf8_lossy(&buf).into_owned();
            {
                let mut l = last.lock().unwrap();
                if l.as_deref() == Some(text.as_str()) {
                    return;
                }
                *l = Some(text.clone());
            }
            sink(text);
        });
    }
}

impl Kestrel {
    /// A selection gesture waits for the primary selection to change: when it has, the text is read
    /// (capped at 64 KiB) and handed to the selection sink, none when it is empty.
    fn flush_selection_gesture(&mut self) {
        let Some(w) = self.clipboard.wait else { return };
        let now = (self.clock)();
        if self.nested && !self.per_app {
            // a nested desktop: the helper's `sel` line, when its stamp falls in the gesture; no
            // helper, no bubble (the selection inside it is not Kestrel's to read)
            if let Some(text) = self.nested_selection(w.began, w.deadline) {
                self.clipboard.wait = None;
                if let Some(sink) = self.clipboard.selection_sink.clone().filter(|_| !text.trim().is_empty()) {
                    sink(w.root, w.x, w.y, text);
                }
            } else if at_or_after(now, w.deadline) || !self.nested_fresh() {
                self.clipboard.wait = None;
            }
            return;
        }
        let changed = self.clipboard.primary.clone().filter(|(at, _)| at_or_after(*at, w.began) && at_or_after(w.deadline, *at));
        let Some((_, mime)) = changed else {
            if at_or_after(now, w.deadline) {
                self.clipboard.wait = None;
            }
            return;
        };
        self.clipboard.wait = None;
        let Some(sink) = self.clipboard.selection_sink.clone() else { return };
        let Some((rd, wr)) = pipe() else { return };
        if !self.read_selection(SelectionTarget::Primary, mime, wr) {
            return;
        }
        thread::spawn(move || {
            let mut f = std::fs::File::from(rd);
            let mut buf = Vec::new();
            let mut chunk = [0u8; 4096];
            loop {
                if !wait_fd(&f, libc::POLLIN, PEER_TIMEOUT_MS) {
                    return;
                }
                match f.read(&mut chunk) {
                    Ok(0) => break,
                    Ok(n) => buf.extend_from_slice(&chunk[..n]),
                    Err(_) => return,
                }
                if buf.len() > MAX_SELECTION_BYTES {
                    return;
                }
            }
            let text = String::from_utf8_lossy(&buf).into_owned();
            if !text.trim().is_empty() {
                sink(w.root, w.x, w.y, text);
            }
        });
    }
}

/// Waits up to `ms` for `fd` to be ready for `events`; false on timeout or error.
fn wait_fd(fd: &impl std::os::fd::AsRawFd, events: i16, ms: i32) -> bool {
    let mut p = libc::pollfd { fd: fd.as_raw_fd(), events, revents: 0 };
    unsafe { libc::poll(&mut p, 1, ms) == 1 }
}

/// A peer that never reads or writes must not hold a thread forever.
const PEER_TIMEOUT_MS: i32 = 5000;

fn pipe() -> Option<(OwnedFd, OwnedFd)> {
    let mut p = [0; 2];
    (unsafe { libc::pipe2(p.as_mut_ptr(), libc::O_CLOEXEC) } == 0).then(|| unsafe { (OwnedFd::from_raw_fd(p[0]), OwnedFd::from_raw_fd(p[1])) })
}

impl SelectionHandler for Kestrel {
    type SelectionUserData = SelData;

    fn new_selection(&mut self, ty: SelectionTarget, source: Option<SelectionSource>, _seat: Seat<Self>) {
        // Smithay records the new selection after this call returns: read it after the dispatch
        let offered = source.map(|s| s.mime_types()).unwrap_or_default();
        self.selection_changed(ty, offered, false);
    }

    fn send_selection(&mut self, ty: SelectionTarget, mime: String, fd: OwnedFd, _seat: Seat<Self>, data: &SelData) {
        match data {
            SelData::Bytes(b) => write_bytes(fd, b.clone()),
            SelData::X11 => {
                let Some(wm) = self.xwayland.as_mut().and_then(|x| x.wm.as_mut()) else { return };
                if let Err(e) = wm.send_selection(ty, mime, fd) {
                    log::warn!("X11 -> Wayland {ty:?}: {e}");
                }
            }
        }
    }
}

/// Writes `data` to `fd` on a thread (the reader may be slow, and never reads at all if it died).
fn write_bytes(fd: OwnedFd, data: Arc<Vec<u8>>) {
    thread::spawn(move || {
        let mut f = std::fs::File::from(fd);
        unsafe {
            let fl = libc::fcntl(std::os::fd::AsRawFd::as_raw_fd(&f), libc::F_GETFL);
            libc::fcntl(std::os::fd::AsRawFd::as_raw_fd(&f), libc::F_SETFL, fl | libc::O_NONBLOCK);
        }
        let mut off = 0;
        while off < data.len() {
            if !wait_fd(&f, libc::POLLOUT, PEER_TIMEOUT_MS) {
                return;
            }
            match f.write(&data[off..]) {
                Ok(n) if n > 0 => off += n,
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => continue,
                _ => return,
            }
        }
    });
}
