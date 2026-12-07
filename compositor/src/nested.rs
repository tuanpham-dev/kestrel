//! What the helper inside a nested desktop (KDE Plasma, GNOME Shell) says about its windows.
//!
//! The helper (a KWin script with a receiver, or Kestrel's GNOME Shell extension) writes
//! `$XDG_RUNTIME_DIR/nested` atomically:
//!
//! ```text
//! v1 <CLOCK_MONOTONIC ms> [<desktop logical width> <height>]
//! pid <helper pid>
//! w <x> <y> <width> <height> <x11|wayland> <app id>      one per window, top first
//! popup 0|1
//! sel <stamp ms> <base64 of the primary selection>       when there was one
//! ack <seq>                                              the last text command applied
//! ```
//!
//! The way back (copy and paste into the desktop): `$XDG_RUNTIME_DIR/nested-cmd`, one line
//! `v1 <seq> <c|cp> <base64 text>` written atomically; the helper puts the text on the clipboard
//! (`c`) or on the clipboard and the primary selection (`cp`) and says `ack <seq>`.
//!
//! The data is used while the file exists and its `pid` is alive: a desktop nobody touches writes
//! nothing for minutes and is still right. The helper deletes the file when it exits; a dead pid
//! with the file still there (a crash) means no data, and the caller keeps the reduced set (one
//! choice for the whole desktop, Back is only the Back key, no selection bubble).

use std::io::Read;
use std::path::PathBuf;
use std::time::{Duration, Instant, SystemTime};

/// The file is looked at most this often.
const READ_EVERY: Duration = Duration::from_millis(50);
/// The helper's process is looked at most this often.
const PID_EVERY: Duration = Duration::from_secs(1);
/// The most of the file that is read; a bigger one is not a helper's file.
const MAX_FILE: u64 = 256 * 1024;
/// The most windows taken from one file.
const MAX_WINDOWS: usize = 256;
/// The most of a selection that is kept (decoded), as the helpers cut it.
const MAX_SEL: usize = 64 * 1024;
/// The most text sent to a helper to put on its clipboard.
const MAX_SEND: usize = 192 * 1024;

/// A window of the nested desktop, in its own logical pixels.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NWin {
    pub x: i32,
    pub y: i32,
    pub w: i32,
    pub h: i32,
    pub x11: bool,
    pub app: String,
}

/// One parsed file.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Report {
    pub pid: i32,
    pub windows: Vec<NWin>,
    pub popup: bool,
    /// The desktop's size in its own logical pixels, when the helper says.
    pub size: Option<(i32, i32)>,
    /// The focused text field's caret (left, bottom) in the desktop's own logical pixels (KDE: KWin's
    /// overlay input panel of kestrel-im sits there).
    pub spot: Option<(i32, i32)>,
    /// The last text command the helper applied.
    pub ack: Option<u64>,
    /// When the selection changed (the helper's CLOCK_MONOTONIC ms) and what it holds.
    pub sel: Option<(u64, String)>,
}

impl Report {
    /// None when the text is not a `v1` file with a liveness line.
    pub fn parse(text: &str) -> Option<Report> {
        let mut lines = text.lines();
        let head = lines.next()?;
        let mut h = head.split_whitespace();
        if h.next() != Some("v1") {
            return None;
        }
        let mut r = Report::default();
        // `v1 <ms> <w> <h>`: the size is used only when both are sane
        if let (Some(_), Some(w), Some(hh)) = (h.next(), h.next().and_then(|v| v.parse::<i32>().ok()), h.next().and_then(|v| v.parse::<i32>().ok())) {
            if (1..=65536).contains(&w) && (1..=65536).contains(&hh) {
                r.size = Some((w, hh));
            }
        }
        let mut has_pid = false;
        for l in lines {
            let (key, rest) = l.split_once(' ').unwrap_or((l, ""));
            match key {
                "pid" => {
                    r.pid = rest.trim().parse().ok()?;
                    has_pid = true;
                }
                "w" => {
                    let f: Vec<&str> = rest.splitn(6, ' ').collect();
                    if f.len() == 6 && r.windows.len() < MAX_WINDOWS {
                        let n = |s: &str| s.parse::<i32>().ok();
                        if let (Some(x), Some(y), Some(w), Some(h)) = (n(f[0]), n(f[1]), n(f[2]), n(f[3])) {
                            r.windows.push(NWin { x, y, w, h, x11: f[4] == "x11", app: f[5].trim().to_string() });
                        }
                    }
                }
                "popup" => r.popup = rest.trim() == "1",
                "spot" => {
                    let mut f = rest.split_whitespace().map(|v| v.parse::<i32>().ok());
                    if let (Some(Some(x)), Some(Some(y))) = (f.next(), f.next()) {
                        if (-100_000..=100_000).contains(&x) && (-100_000..=100_000).contains(&y) {
                            r.spot = Some((x, y));
                        }
                    }
                }
                "ack" => r.ack = rest.trim().parse().ok(),
                "sel" => {
                    let (stamp, b64) = rest.split_once(' ').unwrap_or((rest, ""));
                    // a selection above 64 KiB is dropped (the helpers cut theirs there)
                    if let (Ok(stamp), true) = (stamp.trim().parse::<u64>(), b64.len() <= MAX_SEL / 3 * 4 + 8) {
                        let raw = base64_decode(b64.trim());
                        if raw.len() <= MAX_SEL {
                            r.sel = Some((stamp, String::from_utf8_lossy(&raw).into_owned()));
                        }
                    }
                }
                _ => {}
            }
        }
        has_pid.then_some(r)
    }
}

/// Standard base64, padding optional, unknown characters skipped.
fn base64_decode(s: &str) -> Vec<u8> {
    let mut out = Vec::with_capacity(s.len() / 4 * 3);
    let (mut acc, mut bits) = (0u32, 0u32);
    for c in s.bytes() {
        let v = match c {
            b'A'..=b'Z' => c - b'A',
            b'a'..=b'z' => c - b'a' + 26,
            b'0'..=b'9' => c - b'0' + 52,
            b'+' | b'-' => 62,
            b'/' | b'_' => 63,
            _ => continue,
        } as u32;
        acc = (acc << 6) | v;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((acc >> bits) as u8);
            acc &= (1 << bits) - 1;
        }
    }
    out
}

fn base64_encode(data: &[u8]) -> String {
    const T: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(data.len().div_ceil(3) * 4);
    for c in data.chunks(3) {
        let n = (c[0] as u32) << 16 | (*c.get(1).unwrap_or(&0) as u32) << 8 | *c.get(2).unwrap_or(&0) as u32;
        for i in 0..4 {
            if i <= c.len() {
                out.push(T[(n >> (18 - 6 * i) & 63) as usize] as char);
            } else {
                out.push('=');
            }
        }
    }
    out
}

/// The file's text when it is a regular file (not a link, FIFO or device) of at most 256 KiB.
fn read_file(path: &std::path::Path) -> Option<String> {
    use std::os::unix::fs::OpenOptionsExt;
    let m = std::fs::symlink_metadata(path).ok()?;
    if !m.file_type().is_file() || m.len() > MAX_FILE {
        return None;
    }
    // no link followed and no blocking on a pipe swapped in since the check
    let f = std::fs::OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK).open(path).ok()?;
    if !f.metadata().ok()?.file_type().is_file() {
        return None;
    }
    let mut buf = Vec::new();
    f.take(MAX_FILE + 1).read_to_end(&mut buf).ok()?;
    if buf.len() as u64 > MAX_FILE {
        return None;
    }
    String::from_utf8(buf).ok()
}

/// Whether process `pid` exists (it may belong to another user).
fn pid_alive(pid: i32) -> bool {
    if pid <= 0 {
        return false;
    }
    // SAFETY: signal 0 only checks that the process exists
    let ok = unsafe { libc::kill(pid, 0) } == 0;
    // EPERM / EACCES: the process exists, another user's (or another namespace's) to signal
    ok || matches!(std::io::Error::last_os_error().raw_os_error(), Some(libc::EPERM) | Some(libc::EACCES))
}

/// The helper's file, read when it changes.
#[derive(Default)]
pub struct Nested {
    path: Option<PathBuf>,
    report: Option<Report>,
    /// (mtime, length, inode) of the file the report was read from.
    seen: Option<(SystemTime, u64, u64)>,
    checked: Option<Instant>,
    pid_checked: Option<Instant>,
    alive: bool,
    /// The last command's number (the next one is a different one).
    seq: u64,
    /// Counts the files read that held a caret different from the one before.
    spot_gen: u64,
    /// The generation already forwarded to the host.
    spot_sent: u64,
}

impl Nested {
    /// Where the file is (None: no helper is looked for); forgets what was read.
    pub fn set_path(&mut self, path: Option<PathBuf>) {
        *self = Nested { path, ..Default::default() };
    }

    /// Re-reads the file if it changed (at most every 50 ms) and checks the helper's process (at
    /// most once a second). True when the data can be used.
    pub fn refresh(&mut self, now: Instant) -> bool {
        let Some(path) = self.path.clone() else { return false };
        if self.checked.is_none_or(|t| now.duration_since(t) >= READ_EVERY) {
            self.checked = Some(now);
            match std::fs::symlink_metadata(&path) {
                Err(_) => {
                    self.report = None;
                    self.seen = None;
                }
                Ok(m) => {
                    use std::os::unix::fs::MetadataExt;
                    let id = (m.modified().unwrap_or(SystemTime::UNIX_EPOCH), m.len(), m.ino());
                    if self.seen != Some(id) {
                        self.seen = Some(id);
                        let before = self.report.as_ref().and_then(|r| r.spot);
                        self.report = read_file(&path).and_then(|t| Report::parse(&t));
                        let after = self.report.as_ref().and_then(|r| r.spot);
                        if after.is_some() && after != before {
                            self.spot_gen += 1;
                        }
                        // a new writer: its process is looked at again
                        self.pid_checked = None;
                    }
                }
            }
        }
        let Some(pid) = self.report.as_ref().map(|r| r.pid) else { return false };
        if self.pid_checked.is_none_or(|t| now.duration_since(t) >= PID_EVERY) {
            self.pid_checked = Some(now);
            self.alive = pid_alive(pid);
        }
        self.alive
    }

    /// The data, when [`refresh`](Self::refresh) found it usable.
    fn live(&self) -> Option<&Report> {
        self.report.as_ref().filter(|_| self.alive)
    }

    /// The topmost window at `(x, y)` in the nested desktop's pixels.
    pub fn at(&self, x: f64, y: f64) -> Option<&NWin> {
        self.live()?.windows.iter().find(|w| {
            x >= w.x as f64 && y >= w.y as f64 && x < w.x.saturating_add(w.w) as f64 && y < w.y.saturating_add(w.h) as f64
        })
    }

    /// The window the person is working in: the topmost one that is an app (not the panel or a
    /// popup of no app).
    pub fn front(&self) -> Option<&NWin> {
        self.live()?.windows.iter().find(|w| !matches!(w.app.as_str(), "" | "?" | "plasmashell"))
    }

    /// A menu, popup or dialog of the front app is open.
    pub fn popup(&self) -> bool {
        self.live().is_some_and(|r| r.popup)
    }

    /// The nested desktop's logical size, when the helper says.
    pub fn size(&self) -> Option<(i32, i32)> {
        self.live()?.size
    }

    /// The caret, once for each time it changed (None: unchanged since last asked, or unknown).
    pub fn take_spot(&mut self) -> Option<(i32, i32)> {
        if self.spot_gen == self.spot_sent {
            return None;
        }
        self.spot_sent = self.spot_gen;
        self.live()?.spot
    }

    /// The last text command the helper applied.
    pub fn ack(&self) -> Option<u64> {
        self.live()?.ack
    }

    /// Asks the live helper to put `text` on the desktop's clipboard (and primary selection when
    /// `primary`); its number, or None without a live helper or for text too big to send.
    pub fn send_text(&mut self, text: &str, primary: bool) -> Option<u64> {
        if self.live().is_none() || text.len() > MAX_SEND {
            return None;
        }
        let path = self.path.as_ref()?.with_file_name("nested-cmd");
        let mut ts = libc::timespec { tv_sec: 0, tv_nsec: 0 };
        // SAFETY: plain clock read into a local
        unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut ts) };
        let stamp = ts.tv_sec as u64 * 1000 + ts.tv_nsec as u64 / 1_000_000;
        self.seq = stamp.max(self.seq + 1);
        let line = format!("v1 {} {} {}\n", self.seq, if primary { "cp" } else { "c" }, base64_encode(text.as_bytes()));
        let tmp = path.with_extension("tmp");
        std::fs::write(&tmp, line).and_then(|_| std::fs::rename(&tmp, &path)).ok()?;
        Some(self.seq)
    }

    /// The selection and when it changed.
    pub fn sel(&self) -> Option<&(u64, String)> {
        self.live()?.sel.as_ref()
    }
}

use crate::gesture::Handling;

/// How far down a window's top its header bar reaches, in the nested desktop's logical pixels (GTK 4's is 47).
const HEADER_PX: f64 = 50.0;
use crate::state::Kestrel;

/// The app id of the nested desktop as a whole in the touch choices (`nativeSetTouchChoices`).
pub fn desktop_key(name: &str) -> String {
    format!("desktop:{name}")
}

impl Kestrel {
    /// Which desktop runs nested (`plasma`, `gnome`); the choices for it live under `desktop:<name>`.
    pub fn set_nested_name(&mut self, name: &str) {
        self.nested_name = name.to_string();
        self.nested_reported = None;
        self.nested_report_focus();
    }

    /// Where the helper's file is (None: none is looked for).
    pub fn set_nested_path(&mut self, path: Option<std::path::PathBuf>) {
        self.nested_data.borrow_mut().set_path(path);
        self.nested_reported = None;
    }

    /// A nested desktop whose helper is running: its window list can be used.
    pub(crate) fn nested_fresh(&self) -> bool {
        self.nested && !self.per_app && self.nested_data.borrow_mut().refresh(std::time::Instant::now())
    }

    /// The nested desktop's front app is a Windows program: Wine's Wayland driver names a window
    /// by its program's file name (`notepad++.exe`), and so does X11's class of an .exe.
    pub(crate) fn nested_front_is_windows_program(&self) -> bool {
        self.nested_fresh()
            && self.nested_data.borrow().front().is_some_and(|w| w.app.to_ascii_lowercase().ends_with(".exe"))
    }

    /// Mutter's viewer window takes no touch: the person's choice changes nothing there.
    pub(crate) fn nested_viewer(&self) -> bool {
        self.windows.iter().any(|w| w.title_and_app_id().1 == "org.gnome.Mutter.Mdk")
    }

    /// How the app under `p` (the nested desktop's pixels) takes touch: its own choice and the
    /// automatic rule with the helper's data, else the choice for the whole desktop.
    pub(crate) fn nested_handling(&self, p: smithay::utils::Point<f64, smithay::utils::Logical>) -> Handling {
        if self.nested_fresh() {
            let d = self.nested_data.borrow();
            // the desktop's own logical pixels: its scale need not be Kestrel's (Plasma at 150 % in a 175 % window)
            let p = match d.size() {
                Some((nw, nh)) => {
                    let ours = self.output_size();
                    smithay::utils::Point::from((p.x * nw as f64 / ours.w.max(1) as f64, p.y * nh as f64 / ours.h.max(1) as f64))
                }
                None => p,
            };
            // a menu names its own class, not its app's: while one is open the front app is the app
            let hit = if d.popup() { d.front() } else { d.at(p.x, p.y) };
            if let Some(w) = hit {
                if let Some(choice) = self.touch_choices.get(&w.app) {
                    return *choice;
                }
                if w.x11 {
                    return Handling::Kestrel;
                }
                // A finger on the header of a nested GNOME's Wayland window is the mouse: GTK asks its compositor to move
                // the window for a touch, and mutter on Xwayland never ends a move a touch began, so the desktop stayed
                // in it (every click ignored, only Esc ended it). A press and drag with the mouse ends. KDE ends its
                // moves itself. A second finger makes two fingers (scroll, pinch).
                if self.nested_name == "gnome" && !self.nested_viewer() && !d.popup() && p.y - (w.y as f64) < HEADER_PX {
                    return Handling::Header;
                }
                return Handling::Own;
            }
        }
        self.touch_choices.get(&desktop_key(&self.nested_name)).copied().unwrap_or(Handling::Own)
    }

    /// Back in a nested desktop: Esc while its helper reports a menu or dialog, else the Back key.
    pub(crate) fn nested_back_code(&self) -> u32 {
        const KEY_ESC: u32 = 1;
        const KEY_BACK: u32 = 158;
        if self.nested_fresh() && self.nested_data.borrow().popup() { KEY_ESC } else { KEY_BACK }
    }

    /// The selection the helper saw change at or after `began` and not after `deadline` (the
    /// compositor's clock, ms): the text, or None.
    pub(crate) fn nested_selection(&self, began: u32, deadline: u32) -> Option<String> {
        if !self.nested_fresh() {
            return None;
        }
        let d = self.nested_data.borrow();
        let (stamp, text) = d.sel()?;
        let at = *stamp as u32;
        // an empty text is the selection being cleared (GTK clears it, then sets the word): the gesture
        // keeps waiting for the real one instead of ending on it (the GNOME image viewer's bubble)
        (at.wrapping_sub(began) < u32::MAX / 2 && deadline.wrapping_sub(at) < u32::MAX / 2 && !text.trim().is_empty()).then(|| text.clone())
    }

    /// Puts `text` on the nested desktop's clipboard (and primary selection when `primary`)
    /// through its helper; the command's number, or None when no live helper can (the caller
    /// then relies on the Wayland selection it offers anyway).
    pub(crate) fn nested_send_text(&mut self, text: &str, primary: bool) -> Option<u64> {
        if !self.nested || self.per_app || !self.nested_fresh() {
            return None;
        }
        self.nested_data.borrow_mut().send_text(text, primary)
    }

    /// The nested text field's caret (KDE: where KWin put kestrel-im's overlay panel) to the host as
    /// the text cursor, so the keyboard lifts the picture only as far as the caret needs.
    /// KWin's pixels are its own logical ones (its scale need not be Kestrel's), the nested desktop
    /// covers the whole output, and the helper gives the caret's bottom left: the rectangle is one
    /// text line (22 px, as for X11's spot) above it.
    pub(crate) fn nested_report_cursor(&mut self) {
        if !self.nested || self.per_app || !self.nested_fresh() {
            return;
        }
        let (spot, size) = {
            let mut d = self.nested_data.borrow_mut();
            (d.take_spot(), d.size())
        };
        let Some((x, y)) = spot else { return };
        let ours = self.output_size();
        let (fx, fy) = match size {
            Some((nw, nh)) => (ours.w as f64 / nw.max(1) as f64, ours.h as f64 / nh.max(1) as f64),
            None => (1.0, 1.0),
        };
        let k = self.scale();
        let px = |v: f64| (v * k).round() as i32;
        let (lx, ly) = (x as f64 * fx, y as f64 * fy);
        self.with_backend(|b| b.ime_event(crate::ime::ImeEvent::Cursor { root: 0, x: px(lx), y: px(ly - 18.0), w: px(2.0), h: px(22.0) }));
    }

    /// Whether the helper applied command `seq`.
    pub(crate) fn nested_acked(&self, seq: u64) -> bool {
        self.nested_fresh() && self.nested_data.borrow().ack() == Some(seq)
    }

    /// Tells the host which app the person is in (the quick menu's "Touch in ..." row): the
    /// helper's front window, else the nested desktop as a whole, none in Mutter's viewer.
    pub(crate) fn nested_report_focus(&mut self) {
        if !self.nested || self.per_app {
            self.nested_reported = None;
            return;
        }
        let desktop = match self.nested_name.as_str() {
            "plasma" => Some(("KDE Plasma", 0u8)),
            "gnome" => Some(("GNOME", 0)),
            _ => None,
        };
        let want = match desktop {
            Some((title, kind)) if !self.nested_viewer() => {
                let fresh = self.nested_fresh();
                let front = if fresh { self.nested_data.borrow().front().map(|w| (w.app.clone(), String::new(), w.x11 as u8)) } else { None };
                front.unwrap_or((desktop_key(&self.nested_name), title.to_string(), kind))
            }
            _ => (String::new(), String::new(), 0),
        };
        self.nested_report_cursor();
        if self.nested_reported.as_ref() != Some(&want) {
            let (app, title, kind) = want.clone();
            self.nested_reported = Some(want);
            self.with_backend(|b| b.focus_app(&app, &title, kind));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_the_file() {
        let r = Report::parse("v1 12\npid 42\nw 0 0 100 50 x11 org.kde.kcalc\nw 5 5 10 10 wayland a b\npopup 1\nsel 77 aGVsbG8=\n").unwrap();
        assert_eq!(r.pid, 42);
        assert_eq!(r.windows.len(), 2);
        assert!(r.windows[0].x11 && r.windows[0].app == "org.kde.kcalc");
        assert_eq!(r.windows[1].app, "a b");
        assert!(r.popup);
        assert_eq!(r.sel, Some((77, "hello".to_string())));
    }

    #[test]
    fn the_spot_line() {
        let r = Report::parse("v1 12 1366 683\npid 42\nspot 120 340\n").unwrap();
        assert_eq!(r.spot, Some((120, 340)));
        assert_eq!(Report::parse("v1 12\npid 5\n").unwrap().spot, None);
        assert_eq!(Report::parse("v1 12\npid 5\nspot x 3\n").unwrap().spot, None);
    }

    #[test]
    fn a_file_without_pid_or_version_is_refused() {
        assert!(Report::parse("v1 1\npopup 0\n").is_none());
        assert!(Report::parse("pid 1\n").is_none());
    }

    fn tmp(name: &str) -> PathBuf {
        std::env::temp_dir().join(format!("kestrel-nested-unit-{}-{name}", std::process::id()))
    }

    #[test]
    fn a_new_caret_is_taken_once() {
        let p = tmp("spot");
        let pid = std::process::id();
        let mut n = Nested::default();
        n.set_path(Some(p.clone()));
        let t0 = Instant::now();
        std::fs::write(&p, format!("v1 1 100 100\npid {pid}\nw 0 0 9 9 wayland a\n")).unwrap();
        assert!(n.refresh(t0));
        assert_eq!(n.take_spot(), None, "no caret");
        std::fs::write(&p, format!("v1 2 100 100\npid {pid}\nspot 10 20\n")).unwrap();
        assert!(n.refresh(t0 + std::time::Duration::from_secs(1)));
        assert_eq!(n.take_spot(), Some((10, 20)));
        assert_eq!(n.take_spot(), None, "told once");
        std::fs::write(&p, format!("v1 3 100 100\npid {pid}\nspot 10 144\n")).unwrap();
        assert!(n.refresh(t0 + std::time::Duration::from_secs(2)));
        assert_eq!(n.take_spot(), Some((10, 144)));
        let _ = std::fs::remove_file(&p);
    }

    #[test]
    fn oversize_files_are_refused() {
        let p = tmp("big");
        std::fs::write(&p, format!("v1 1\npid 1\n{}", "w 0 0 1 1 wayland a\n".repeat(20000))).unwrap();
        assert!(std::fs::metadata(&p).unwrap().len() > MAX_FILE);
        assert!(read_file(&p).is_none());
        std::fs::write(&p, "v1 1\npid 1\n").unwrap();
        assert!(read_file(&p).is_some());
        let _ = std::fs::remove_file(&p);
    }

    #[test]
    fn links_and_pipes_are_refused() {
        let real = tmp("real");
        let link = tmp("link");
        std::fs::write(&real, "v1 1\npid 1\n").unwrap();
        let _ = std::fs::remove_file(&link);
        std::os::unix::fs::symlink(&real, &link).unwrap();
        assert!(read_file(&link).is_none());
        let fifo = tmp("fifo");
        let c = std::ffi::CString::new(fifo.to_str().unwrap()).unwrap();
        // SAFETY: a valid NUL-terminated path
        assert_eq!(unsafe { libc::mkfifo(c.as_ptr(), 0o600) }, 0);
        assert!(read_file(&fifo).is_none(), "a pipe is not read (and does not block)");
        for f in [&real, &link, &fifo] {
            let _ = std::fs::remove_file(f);
        }
    }

    #[test]
    fn the_window_count_is_capped() {
        let mut t = String::from("v1 1\npid 1\n");
        for _ in 0..1000 {
            t += "w 0 0 1 1 wayland a\n";
        }
        assert_eq!(Report::parse(&t).unwrap().windows.len(), MAX_WINDOWS);
    }

    #[test]
    fn malformed_lines_are_skipped() {
        let r = Report::parse("v1 1\npid 5\nw x y 1 1 wayland a\nw 1 2 3\nw 0 0 9 9 wayland ok\npopup\nsel nope zz\nbogus line\nw 99999999999 0 1 1 wayland big\n").unwrap();
        assert_eq!(r.windows.len(), 1);
        assert_eq!(r.windows[0].app, "ok");
        assert!(!r.popup && r.sel.is_none());
        assert!(Report::parse("").is_none());
        assert!(Report::parse("v1 1\npid nope\n").is_none());
    }

    #[test]
    fn a_selection_over_64_kib_is_dropped() {
        let big = base64_encode(&vec![b'a'; MAX_SEL + 1]);
        let r = Report::parse(&format!("v1 1\npid 5\nsel 7 {big}\n")).unwrap();
        assert!(r.sel.is_none());
        let ok = base64_encode(&vec![b'a'; MAX_SEL]);
        assert_eq!(Report::parse(&format!("v1 1\npid 5\nsel 7 {ok}\n")).unwrap().sel.map(|s| s.1.len()), Some(MAX_SEL));
    }

    #[test]
    fn bad_base64_gives_what_decodes() {
        let r = Report::parse("v1 1\npid 5\nsel 7 !!!!\n").unwrap();
        assert_eq!(r.sel, Some((7, String::new())));
        // unknown characters are skipped, what decodes is kept
        let r = Report::parse("v1 1\npid 5\nsel 7 aG*k=\n").unwrap();
        assert_eq!(r.sel.unwrap().1, "hi");
    }

    #[test]
    fn geometry_does_not_overflow() {
        let mut n = Nested { report: Some(Report::parse("v1 1\npid 1\nw 2147483000 0 2147483647 10 wayland a\n").unwrap()), alive: true, ..Default::default() };
        assert!(n.at(2147483100.0, 5.0).is_some());
        assert!(n.at(1.0, 5.0).is_none());
        n.alive = false;
        assert!(n.at(2147483100.0, 5.0).is_none());
    }

    #[test]
    fn the_size_and_ack_lines() {
        let r = Report::parse("v1 12 1366 683\npid 5\nack 99\n").unwrap();
        assert_eq!(r.size, Some((1366, 683)));
        assert_eq!(r.ack, Some(99));
        assert_eq!(Report::parse("v1 12\npid 5\n").unwrap().size, None);
        assert_eq!(Report::parse("v1 12 0 -5\npid 5\n").unwrap().size, None);
    }

    #[test]
    fn base64_round_trip() {
        for s in ["", "a", "ab", "abc", "abcd", "héllo wörld"] {
            assert_eq!(base64_decode(&base64_encode(s.as_bytes())), s.as_bytes());
        }
        assert_eq!(base64_encode(b"hi"), "aGk=");
    }

    #[test]
    fn base64_without_padding() {
        assert_eq!(base64_decode("aGk"), b"hi");
        assert_eq!(base64_decode(""), b"");
    }
}
