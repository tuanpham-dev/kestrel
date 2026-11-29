//! The desktop's own keyboard shortcuts (XFCE's Settings → Keyboard → Application Shortcuts).
//!
//! On X11 the desktop's settings daemon grabs these keys; on Kestrel's compositor only the
//! compositor sees the keyboard, so a helper in the session (`kestrel-shortcuts`) says which keys are
//! bound and runs the command. It writes `$XDG_RUNTIME_DIR/shortcuts` atomically:
//!
//! ```text
//! v1
//! <Super>t                one GTK accelerator per line
//! <Primary><Alt>Delete
//! Print
//! ```
//!
//! and holds the FIFO `$XDG_RUNTIME_DIR/shortcut-run` open for reading. A press of a bound key is
//! taken from the client and its accelerator, as the file spells it, is written to the FIFO on a
//! line of its own. While no helper holds the FIFO (none started, or it exited), nothing is bound:
//! the keys go to the clients as before.
//!
//! Kestrel's own window shortcuts (input.rs: Alt+Tab, Super+arrows, Ctrl+Alt+arrows and the others)
//! come first. A modifier alone (`Super_L`) is not taken: it would take Super from every Super shortcut.

use std::io::Write;
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant, SystemTime};

use smithay::input::keyboard::{xkb, Keysym, ModifiersState};

/// The file is looked at most this often.
const READ_EVERY: Duration = Duration::from_millis(250);
/// The most of the file that is read; a bigger one is not the helper's file.
const MAX_FILE: u64 = 64 * 1024;
/// The most bindings taken from one file.
const MAX_BINDS: usize = 512;
/// The longest accelerator taken.
const MAX_ACCEL: usize = 128;

/// The modifiers a binding needs, all of them and no others (Caps Lock and Num Lock do not count).
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct Mods {
    pub ctrl: bool,
    pub alt: bool,
    pub shift: bool,
    pub logo: bool,
}

impl Mods {
    pub fn of(m: &ModifiersState) -> Mods {
        Mods { ctrl: m.ctrl, alt: m.alt, shift: m.shift, logo: m.logo }
    }
}

/// One binding: its keys and the accelerator as the helper spelled it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Bind {
    pub mods: Mods,
    pub sym: Keysym,
    pub accel: String,
}

/// A GTK accelerator (`<Primary><Alt>t`, `<Super>Return`, `XF86Mail`): its modifiers and key. None
/// for one Kestrel cannot take (an unknown modifier or key name, a modifier key alone).
pub fn parse_accel(s: &str) -> Option<(Mods, Keysym)> {
    let mut m = Mods::default();
    let mut rest = s;
    while let Some(r) = rest.strip_prefix('<') {
        let end = r.find('>')?;
        match r[..end].to_ascii_lowercase().as_str() {
            "primary" | "control" | "ctrl" | "ctl" => m.ctrl = true,
            "shift" | "shft" => m.shift = true,
            // X's Meta is on Alt's modifier with the usual keymaps
            "alt" | "mod1" | "meta" => m.alt = true,
            "super" | "mod4" | "hyper" => m.logo = true,
            // Num Lock's modifier: never part of a match
            "mod2" => {}
            _ => return None,
        }
        rest = &r[end + 1..];
    }
    if rest.is_empty() {
        return None;
    }
    let mut sym = xkb::keysym_from_name(rest, xkb::KEYSYM_NO_FLAGS);
    if sym.raw() == 0 {
        sym = xkb::keysym_from_name(rest, xkb::KEYSYM_CASE_INSENSITIVE);
    }
    if sym.raw() == 0 || sym.is_modifier_key() {
        return None;
    }
    Some((m, sym))
}

/// The same key whatever the case of its letter (GTK names `<Shift>t` what X types as `T`).
fn same_key(a: Keysym, b: Keysym) -> bool {
    if a == b {
        return true;
    }
    match (a.key_char(), b.key_char()) {
        (Some(x), Some(y)) => x.to_lowercase().eq(y.to_lowercase()),
        _ => false,
    }
}

/// The bindings in a file's text: None when it is not a `v1` file.
pub fn parse_file(text: &str) -> Option<Vec<Bind>> {
    let mut lines = text.lines();
    if lines.next()?.trim() != "v1" {
        return None;
    }
    let mut out = Vec::new();
    for l in lines {
        let accel = l.trim();
        if accel.is_empty() || accel.len() > MAX_ACCEL || accel.chars().any(|c| c.is_whitespace() || c.is_control()) {
            continue;
        }
        if let Some((mods, sym)) = parse_accel(accel) {
            out.push(Bind { mods, sym, accel: accel.to_string() });
            if out.len() >= MAX_BINDS {
                break;
            }
        }
    }
    Some(out)
}

/// The binding for a press: `mods` held, the key's symbols (the typed one first, then the
/// unshifted ones) in `syms`.
pub fn find<'a>(binds: &'a [Bind], mods: Mods, syms: &[Keysym]) -> Option<&'a Bind> {
    binds.iter().find(|b| b.mods == mods && syms.iter().any(|s| same_key(*s, b.sym)))
}

/// The helper's bindings, read again when its file changes.
#[derive(Debug, Default)]
pub struct UserShortcuts {
    list: Option<PathBuf>,
    fifo: Option<PathBuf>,
    checked: Option<Instant>,
    stamp: Option<(SystemTime, u64)>,
    binds: Vec<Bind>,
    /// Keys whose press ran a binding (their releases are not the client's either).
    taken: Vec<u32>,
}

impl UserShortcuts {
    /// The session's runtime directory, where the helper's files are (None: no bindings).
    pub fn set_dir(&mut self, dir: Option<&Path>) {
        self.list = dir.map(|d| d.join("shortcuts"));
        self.fifo = dir.map(|d| d.join("shortcut-run"));
        self.checked = None;
        self.stamp = None;
        self.binds.clear();
    }

    /// Reads the file again when it changed (looked at no more often than `READ_EVERY`).
    pub fn refresh(&mut self, now: Instant) {
        if self.checked.is_some_and(|t| now.duration_since(t) < READ_EVERY) {
            return;
        }
        self.checked = Some(now);
        let Some(path) = &self.list else { return };
        let meta = match std::fs::metadata(path) {
            Ok(m) if m.is_file() && m.len() <= MAX_FILE => m,
            _ => {
                self.stamp = None;
                self.binds.clear();
                return;
            }
        };
        let stamp = (meta.modified().unwrap_or(SystemTime::UNIX_EPOCH), meta.len());
        if self.stamp == Some(stamp) {
            return;
        }
        self.stamp = Some(stamp);
        self.binds = std::fs::read_to_string(path).ok().and_then(|t| parse_file(&t)).unwrap_or_default();
        log::info!("desktop shortcuts: {} bound", self.binds.len());
    }

    pub fn binds(&self) -> &[Bind] {
        &self.binds
    }

    /// Hands `accel` to the helper. False when no helper holds the FIFO: the key is then the client's.
    pub fn fire(&self, accel: &str) -> bool {
        let Some(fifo) = &self.fifo else { return false };
        // opening a FIFO for writing without blocking fails (ENXIO) while nobody reads it
        let f = std::fs::OpenOptions::new().write(true).custom_flags(libc::O_NONBLOCK | libc::O_CLOEXEC).open(fifo);
        let Ok(mut f) = f else { return false };
        if !f.metadata().map(|m| std::os::unix::fs::FileTypeExt::is_fifo(&m.file_type())).unwrap_or(false) {
            return false;
        }
        // one line, shorter than PIPE_BUF: written whole or not at all
        f.write_all(format!("{accel}\n").as_bytes()).is_ok()
    }

    /// The press of `code` was taken: its release is taken too.
    pub fn take(&mut self, code: u32) {
        if !self.taken.contains(&code) {
            self.taken.push(code);
        }
    }

    /// Whether a press of `code` was taken and is still held (a repeated press runs nothing again).
    pub fn held(&self, code: u32) -> bool {
        self.taken.contains(&code)
    }

    /// Whether the release of `code` ends a press that was taken (and forgets that press).
    pub fn release(&mut self, code: u32) -> bool {
        let Some(i) = self.taken.iter().position(|c| *c == code) else { return false };
        self.taken.swap_remove(i);
        true
    }
}

impl crate::state::Kestrel {
    /// Where the desktop's shortcut helper keeps its files: the session's runtime directory (None: no bindings).
    pub fn set_user_shortcuts_dir(&mut self, dir: Option<&Path>) {
        self.user_shortcuts.set_dir(dir);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use smithay::input::keyboard::keysyms as k;

    fn ks(raw: u32) -> Keysym {
        Keysym::new(raw)
    }

    #[test]
    fn accelerators() {
        let super_t = parse_accel("<Super>t").unwrap();
        assert_eq!(super_t, (Mods { logo: true, ..Default::default() }, ks(k::KEY_t)));
        let (m, s) = parse_accel("<Primary><Alt>Delete").unwrap();
        assert_eq!((m.ctrl, m.alt, m.shift, m.logo), (true, true, false, false));
        assert_eq!(s, ks(k::KEY_Delete));
        assert_eq!(parse_accel("Print").unwrap(), (Mods::default(), ks(k::KEY_Print)));
        assert_eq!(parse_accel("<Shift>Print").unwrap().0, Mods { shift: true, ..Default::default() });
        assert_eq!(parse_accel("XF86Mail").unwrap().1, ks(k::KEY_XF86Mail));
        assert_eq!(parse_accel("<Alt><Super>s").unwrap().0, Mods { alt: true, logo: true, ..Default::default() });
        assert_eq!(parse_accel("<Control>KP_1").unwrap().1, ks(k::KEY_KP_1));
        // spellings GTK and X also write
        assert_eq!(parse_accel("<Ctrl><Mod4>return").unwrap(), (Mods { ctrl: true, logo: true, ..Default::default() }, ks(k::KEY_Return)));
        assert_eq!(parse_accel("<Mod2><Super>e").unwrap().0, Mods { logo: true, ..Default::default() });
        // not taken: a modifier alone, an unknown modifier or key, no key
        assert_eq!(parse_accel("Super_L"), None);
        assert_eq!(parse_accel("<Alt>Shift_L"), None);
        assert_eq!(parse_accel("<Release>t"), None);
        assert_eq!(parse_accel("<Super>nosuchkey"), None);
        assert_eq!(parse_accel("<Super>"), None);
        assert_eq!(parse_accel("<Super"), None);
        assert_eq!(parse_accel(""), None);
    }

    #[test]
    fn file() {
        assert_eq!(parse_file(""), None);
        assert_eq!(parse_file("v2\n<Super>t\n"), None);
        let b = parse_file("v1\n<Super>t\n\nSuper_L\n<Super>e with space\n<Primary><Alt>t\n").unwrap();
        let names: Vec<&str> = b.iter().map(|b| b.accel.as_str()).collect();
        assert_eq!(names, ["<Super>t", "<Primary><Alt>t"]);
        assert_eq!(parse_file("v1\n").unwrap(), vec![]);
    }

    #[test]
    fn matching() {
        let b = parse_file("v1\n<Super>t\n<Primary><Shift>Escape\n<Shift>Print\nXF86Mail\n").unwrap();
        let logo = Mods { logo: true, ..Default::default() };
        let hit = |m: Mods, syms: &[u32]| find(&b, m, &syms.iter().map(|s| ks(*s)).collect::<Vec<_>>()).map(|b| b.accel.clone());
        assert_eq!(hit(logo, &[k::KEY_t]).as_deref(), Some("<Super>t"));
        // modifiers must be exactly those
        assert_eq!(hit(Mods::default(), &[k::KEY_t]), None);
        assert_eq!(hit(Mods { logo: true, shift: true, ..Default::default() }, &[k::KEY_T, k::KEY_t]), None);
        assert_eq!(hit(Mods { logo: true, alt: true, ..Default::default() }, &[k::KEY_t]), None);
        // Shift types the capital: the key still matches
        assert_eq!(hit(Mods { ctrl: true, shift: true, ..Default::default() }, &[k::KEY_Escape]).as_deref(), Some("<Primary><Shift>Escape"));
        assert_eq!(hit(Mods { shift: true, ..Default::default() }, &[k::KEY_Print]).as_deref(), Some("<Shift>Print"));
        assert_eq!(hit(Mods::default(), &[k::KEY_XF86Mail]).as_deref(), Some("XF86Mail"));
        // a layout whose key types another letter: the unshifted Latin symbol after the typed one matches
        assert_eq!(hit(logo, &[k::KEY_Cyrillic_ie, k::KEY_t]).as_deref(), Some("<Super>t"));
        assert!(same_key(ks(k::KEY_T), ks(k::KEY_t)));
        assert!(same_key(ks(k::KEY_Adiaeresis), ks(k::KEY_adiaeresis)));
        assert!(!same_key(ks(k::KEY_a), ks(k::KEY_b)));
    }

    #[test]
    fn taken_presses() {
        let mut u = UserShortcuts::default();
        assert!(!u.release(28));
        u.take(28);
        u.take(28);
        assert!(u.held(28));
        assert!(u.release(28));
        assert!(!u.held(28));
        assert!(!u.release(28));
    }

    #[test]
    fn fifo_and_file() {
        let dir = std::env::temp_dir().join(format!("kestrel-shortcuts-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let mut u = UserShortcuts::default();
        u.set_dir(Some(&dir));
        let t0 = Instant::now();
        u.refresh(t0);
        assert!(u.binds().is_empty());
        std::fs::write(dir.join("shortcuts"), "v1\n<Super>t\n").unwrap();
        // looked at again only after READ_EVERY
        u.refresh(t0 + Duration::from_millis(10));
        assert!(u.binds().is_empty());
        u.refresh(t0 + READ_EVERY);
        assert_eq!(u.binds().len(), 1);
        // no FIFO, then a FIFO nobody reads: not handed over
        assert!(!u.fire("<Super>t"));
        let fifo = dir.join("shortcut-run");
        let c = std::ffi::CString::new(fifo.to_str().unwrap()).unwrap();
        assert_eq!(unsafe { libc::mkfifo(c.as_ptr(), 0o600) }, 0);
        assert!(!u.fire("<Super>t"));
        // a reader: the line arrives
        let fd = unsafe { libc::open(c.as_ptr(), libc::O_RDONLY | libc::O_NONBLOCK) };
        assert!(fd >= 0);
        assert!(u.fire("<Super>t"));
        let mut buf = [0u8; 64];
        let n = unsafe { libc::read(fd, buf.as_mut_ptr().cast(), buf.len()) };
        assert_eq!(&buf[..n as usize], b"<Super>t\n");
        unsafe { libc::close(fd) };
        // a regular file in its place is not the helper's FIFO
        std::fs::remove_file(&fifo).unwrap();
        std::fs::write(&fifo, "").unwrap();
        assert!(!u.fire("<Super>t"));
        // the helper's file goes: nothing is bound
        std::fs::remove_file(dir.join("shortcuts")).unwrap();
        u.refresh(t0 + READ_EVERY * 2);
        assert!(u.binds().is_empty());
        let _ = std::fs::remove_dir_all(&dir);
    }
}
