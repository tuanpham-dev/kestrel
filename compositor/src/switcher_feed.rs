//! What the session gives the window switcher: the cycling options, the desktop theme's colours,
//! the windows' icons and their titles drawn by the desktop's own text engine.
//!
//! A helper in the session (`kestrel-switcher`) does the work; the files live in
//! `$XDG_RUNTIME_DIR/switcher/` (created here, mode 700; every file is written to `NAME.tmp`
//! and renamed):
//!
//! ```text
//! windows   (written here)  v1
//!                           scale=2.5 icon=120 title_w=250 title_h=50 font=33 touch=0
//!                           <id>\t<X11 window id, 0 for Wayland>\t<app id>\t<title>
//! wake      (helper)        a FIFO the helper holds open; a line is written after each new `windows`
//! config    (helper)        v1, then key=value lines: cycle_hidden, cycle_minimized, cycle_workspaces,
//!                           cycle_apps_only, cycle_tabwin_mode, cycle_draw_frame, cycle_raise,
//!                           cycle_preview (0 or 1); bg, fg, sel_bg, sel_fg (#RRGGBB, left out when unknown)
//! icon-<id> (helper)        a 20-byte header (little-endian): "KSW1", u32 kind (1 icon, 2 title),
//! title-<id>                u32 width, u32 height, u32 tag; then width*height*4 bytes of
//!                           premultiplied BGRA
//! ```
//!
//! An icon is `icon` pixels square, its tag the FNV-1a hash of `<app id>\t<X11 id>\t<icon>`; a title
//! picture is `title_w` wide and two `title_h` rows high (the normal text colour above, the
//! selection's below), its tag the hash of `<title>\t<title_w>\t<font>`, the fields as `windows`
//! spells them. What the session writes is not trusted: every file is size-limited, read without
//! following links or blocking on a pipe, and ignored unless it is exactly what was asked for, so a
//! picture of an old title, app or scale never shows. While no helper holds `wake` open, the
//! switcher uses xfwm4's defaults, Android's colours, lettered tiles and Kestrel's own font.

use std::collections::HashMap;
use std::ffi::CString;
use std::fs::File;
use std::io::{Read, Write};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::{DirBuilderExt, MetadataExt};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime};

use crate::switcher::Options;
use crate::switcher_draw::{Colours, Pic};

/// The largest `config` read.
pub const MAX_CONFIG: u64 = 4096;
/// The largest `windows` written, and the most windows in it.
pub const MAX_WINDOWS_FILE: usize = 64 * 1024;
pub const MAX_WINDOWS: usize = 256;
/// The largest icon side, and the largest title picture (one row).
pub const MAX_ICON: u32 = 256;
pub const MAX_TITLE_W: u32 = 2048;
pub const MAX_TITLE_H: u32 = 128;
pub const KIND_ICON: u8 = 1;
pub const KIND_TITLE: u8 = 2;
const HEADER: usize = 20;
/// The longest app id and title (bytes) put in `windows`.
const MAX_APP: usize = 128;
const MAX_TITLE: usize = 200;

/// FNV-1a, 32 bits.
pub fn fnv1a(bytes: &[u8]) -> u32 {
    bytes.iter().fold(0x811c_9dc5u32, |h, b| (h ^ *b as u32).wrapping_mul(0x0100_0193))
}

/// `s` with Tab, CR and LF made spaces, cut to at most `max` bytes (at a character boundary).
pub fn field(s: &str, max: usize) -> String {
    let mut out = String::with_capacity(s.len().min(max));
    for c in s.chars() {
        let c = if matches!(c, '\t' | '\r' | '\n') { ' ' } else { c };
        if out.len() + c.len_utf8() > max {
            break;
        }
        out.push(c);
    }
    out
}

/// A window as `windows` lists it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Entry {
    pub id: u32,
    pub x11: u32,
    /// The app id and title as written (see [`field`]).
    pub app: String,
    pub title: String,
}

impl Entry {
    pub fn new(id: u32, x11: u32, app: &str, title: &str) -> Entry {
        Entry { id, x11, app: field(app, MAX_APP), title: field(title, MAX_TITLE) }
    }
}

/// The picture sizes asked for (pixels of the layout in use).
#[derive(Debug, Clone, Copy, Default, PartialEq)]
pub struct Sizes {
    pub scale: f64,
    pub icon: u32,
    pub title_w: u32,
    pub title_h: u32,
    pub font: u32,
    pub touch: bool,
}

/// The tag an icon of `e` at `icon` pixels carries.
pub fn icon_tag(e: &Entry, icon: u32) -> u32 {
    fnv1a(format!("{}\t{}\t{}", e.app, e.x11, icon).as_bytes())
}

/// The tag a title picture of `e` carries.
pub fn title_tag(e: &Entry, title_w: u32, font: u32) -> u32 {
    fnv1a(format!("{}\t{}\t{}", e.title, title_w, font).as_bytes())
}

/// The text of `windows` (at most [`MAX_WINDOWS`] windows and [`MAX_WINDOWS_FILE`] bytes: the
/// rest are left out and keep their lettered tiles).
pub fn windows_text(sizes: &Sizes, entries: &[Entry]) -> String {
    let mut s = format!(
        "v1\nscale={} icon={} title_w={} title_h={} font={} touch={}\n",
        sizes.scale, sizes.icon, sizes.title_w, sizes.title_h, sizes.font, sizes.touch as u8
    );
    for e in entries.iter().take(MAX_WINDOWS) {
        let line = format!("{}\t{}\t{}\t{}\n", e.id, e.x11, e.app, e.title);
        if s.len() + line.len() > MAX_WINDOWS_FILE {
            break;
        }
        s.push_str(&line);
    }
    s
}

/// The options and colours of a `config` file; None when it is not a `v1` file of at most
/// [`MAX_CONFIG`] bytes. A missing or malformed value keeps its default; the colours come only
/// when all four are given.
pub fn parse_config(bytes: &[u8]) -> Option<(Options, Option<Colours>)> {
    if bytes.len() as u64 > MAX_CONFIG {
        return None;
    }
    let text = std::str::from_utf8(bytes).ok()?;
    let mut lines = text.lines();
    if lines.next()?.trim_end() != "v1" {
        return None;
    }
    let mut o = Options::default();
    let mut col: [Option<u32>; 4] = [None; 4];
    for l in lines {
        let Some((k, v)) = l.trim_end().split_once('=') else { continue };
        let flag = match v {
            "0" => Some(false),
            "1" => Some(true),
            _ => None,
        };
        let rgb = v.strip_prefix('#').filter(|h| h.len() == 6 && h.bytes().all(|b| b.is_ascii_hexdigit())).and_then(|h| u32::from_str_radix(h, 16).ok());
        let slot = match k {
            "cycle_hidden" => Some(&mut o.hidden),
            "cycle_minimized" => Some(&mut o.minimized_mru),
            "cycle_workspaces" => Some(&mut o.workspaces),
            "cycle_apps_only" => Some(&mut o.apps_only),
            "cycle_tabwin_mode" => Some(&mut o.list),
            "cycle_draw_frame" => Some(&mut o.frame),
            "cycle_raise" => Some(&mut o.raise),
            "cycle_preview" => Some(&mut o.preview),
            _ => None,
        };
        if let (Some(slot), Some(f)) = (slot, flag) {
            *slot = f;
            continue;
        }
        let at = match k {
            "bg" => 0,
            "fg" => 1,
            "sel_bg" => 2,
            "sel_fg" => 3,
            _ => continue,
        };
        if rgb.is_some() {
            col[at] = rgb;
        }
    }
    let colours = match col {
        [Some(bg), Some(fg), Some(sel_bg), Some(sel_fg)] => Some(Colours { bg, fg, sel_bg, sel_fg }),
        _ => None,
    };
    Some((o, colours))
}

/// A picture file of `kind`: the header's magic and kind, its sizes within the limits and the
/// length exactly the header's; None for anything else. No colour channel exceeds alpha after.
pub fn parse_pic(bytes: &[u8], kind: u8) -> Option<Pic> {
    if bytes.len() < HEADER || &bytes[..4] != b"KSW1" {
        return None;
    }
    let u = |i: usize| u32::from_le_bytes([bytes[i], bytes[i + 1], bytes[i + 2], bytes[i + 3]]);
    let (k, w, h, tag) = (u(4), u(8), u(12), u(16));
    if k != kind as u32 || w == 0 || h == 0 {
        return None;
    }
    let ok = match kind {
        KIND_ICON => w == h && w <= MAX_ICON,
        KIND_TITLE => w <= MAX_TITLE_W && h % 2 == 0 && h / 2 <= MAX_TITLE_H,
        _ => false,
    };
    if !ok || bytes.len() != HEADER + (w * h * 4) as usize {
        return None;
    }
    let mut px = bytes[HEADER..].to_vec();
    for p in px.chunks_exact_mut(4) {
        let a = p[3];
        p[0] = p[0].min(a);
        p[1] = p[1].min(a);
        p[2] = p[2].min(a);
    }
    Some(Pic { w, h, tag, px })
}

/// The largest file of `kind` (header included).
fn max_len(kind: u8) -> u64 {
    match kind {
        KIND_ICON => HEADER as u64 + (MAX_ICON * MAX_ICON * 4) as u64,
        _ => HEADER as u64 + (MAX_TITLE_W * 2 * MAX_TITLE_H * 4) as u64,
    }
}

/// Title-only changes of the window list are written at most this often (an animated title
/// would otherwise wake the helper ten times a second).
const TITLES_EVERY: Duration = Duration::from_secs(1);

/// The switcher's directory, opened once: every file in it is reached through this descriptor, so
/// a link put in place of the directory (or of a file in it) never sends a read, a write or a
/// rename elsewhere.
#[derive(Debug)]
struct Dir {
    path: PathBuf,
    fd: OwnedFd,
}

/// A NUL-terminated file name (names here are fixed or `icon-<number>`).
fn cname(name: &str) -> CString {
    CString::new(name).unwrap_or_default()
}

impl Dir {
    /// Creates (mode 700) and opens `path`: a directory, not a link, of this user; None otherwise.
    fn open(path: &Path) -> Option<Dir> {
        if let Err(e) = std::fs::DirBuilder::new().mode(0o700).create(path) {
            if e.kind() != std::io::ErrorKind::AlreadyExists {
                log::warn!("switcher: {}: {e}", path.display());
                return None;
            }
        }
        let c = CString::new(path.as_os_str().as_bytes()).ok()?;
        // SAFETY: a valid C string; the descriptor is owned below
        let fd = unsafe { libc::open(c.as_ptr(), libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC) };
        if fd < 0 {
            log::warn!("switcher: {} is not a directory of its own: {}", path.display(), std::io::Error::last_os_error());
            return None;
        }
        // SAFETY: just opened, not owned elsewhere
        let fd = unsafe { OwnedFd::from_raw_fd(fd) };
        let mut st: libc::stat = unsafe { std::mem::zeroed() };
        // SAFETY: a valid descriptor and a stat buffer
        if unsafe { libc::fstat(fd.as_raw_fd(), &mut st) } != 0 || st.st_mode & libc::S_IFMT != libc::S_IFDIR || st.st_uid != unsafe { libc::geteuid() } {
            log::warn!("switcher: {} is not this user's directory", path.display());
            return None;
        }
        // SAFETY: a valid descriptor
        unsafe { libc::fchmod(fd.as_raw_fd(), 0o700) };
        Some(Dir { path: path.to_path_buf(), fd })
    }

    /// (mtime, length, inode) of regular file `name`, without following a link.
    fn stamp(&self, name: &str) -> Option<(SystemTime, u64, u64)> {
        let c = cname(name);
        let mut st: libc::stat = unsafe { std::mem::zeroed() };
        // SAFETY: a valid descriptor, C string and stat buffer
        if unsafe { libc::fstatat(self.fd.as_raw_fd(), c.as_ptr(), &mut st, libc::AT_SYMLINK_NOFOLLOW) } != 0 || st.st_mode & libc::S_IFMT != libc::S_IFREG {
            return None;
        }
        let mtime = SystemTime::UNIX_EPOCH + Duration::new(st.st_mtime as u64, st.st_mtime_nsec as u32);
        Some((mtime, st.st_size as u64, st.st_ino as u64))
    }

    fn open_at(&self, name: &str, flags: i32, mode: u32) -> Option<File> {
        let c = cname(name);
        // SAFETY: a valid descriptor and C string; the new descriptor is owned by the File
        let fd = unsafe { libc::openat(self.fd.as_raw_fd(), c.as_ptr(), flags | libc::O_NOFOLLOW | libc::O_CLOEXEC, mode) };
        (fd >= 0).then(|| unsafe { File::from_raw_fd(fd) })
    }

    /// Regular file `name`'s bytes when it holds at most `limit`, with its stamp; nothing blocks on a
    /// pipe swapped in after the check.
    fn read(&self, name: &str, limit: u64) -> Option<(Vec<u8>, (SystemTime, u64, u64))> {
        let st = self.stamp(name)?;
        if st.1 > limit {
            return None;
        }
        let f = self.open_at(name, libc::O_RDONLY | libc::O_NONBLOCK, 0)?;
        let m = f.metadata().ok()?;
        if !m.file_type().is_file() {
            return None;
        }
        let mut buf = Vec::new();
        f.take(limit + 1).read_to_end(&mut buf).ok()?;
        if buf.len() as u64 > limit {
            return None;
        }
        Some((buf, (m.modified().ok()?, m.len(), m.ino())))
    }

    /// Writes `name` whole: to `name.tmp`, renamed into place.
    fn write(&self, name: &str, data: &[u8]) -> std::io::Result<()> {
        let tmp = format!("{name}.tmp");
        let ct = cname(&tmp);
        // SAFETY: a valid descriptor and C string (whatever was left there, even a link, goes)
        unsafe { libc::unlinkat(self.fd.as_raw_fd(), ct.as_ptr(), 0) };
        let mut f = self.open_at(&tmp, libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL, 0o600).ok_or_else(std::io::Error::last_os_error)?;
        f.write_all(data)?;
        let cn = cname(name);
        // SAFETY: a valid descriptor and C strings
        if unsafe { libc::renameat(self.fd.as_raw_fd(), ct.as_ptr(), self.fd.as_raw_fd(), cn.as_ptr()) } != 0 {
            return Err(std::io::Error::last_os_error());
        }
        Ok(())
    }
}

/// The session's side of the switcher: what was asked of the helper and what it gave.
#[derive(Debug, Default)]
pub struct Feed {
    dir: Option<Dir>,
    /// The `windows` text last written, and the sizes it asked for.
    last_windows: String,
    asked: Sizes,
    /// When `windows` was last written, and the windows it listed.
    written_at: Option<Instant>,
    last_entries: Vec<Entry>,
    /// The config file read last (its stamp), its options and colours.
    config_stamp: Option<(SystemTime, u64, u64)>,
    options: Options,
    colours: Option<Colours>,
    /// (kind, window id) -> the file's stamp and its picture.
    pics: HashMap<(u8, u32), ((SystemTime, u64, u64), Arc<Pic>)>,
    /// Changes whenever anything above does (the picture is drawn again).
    generation: u64,
    /// Whether the helper held `wake` open at the last look, and a wake line is still owed.
    was_alive: bool,
    wake_owed: bool,
    /// Window id -> its own icon made a picture (for windows the session found no icon for).
    own: std::sync::Mutex<HashMap<u32, Arc<Pic>>>,
}

/// The window list without its titles (a change of only these is held back).
fn untitled(entries: &[Entry]) -> Vec<(u32, u32, &str)> {
    entries.iter().map(|e| (e.id, e.x11, e.app.as_str())).collect()
}

impl Feed {
    /// The switcher's directory (None: no helper, defaults only). It is created, mode 700; one
    /// that is a link or not this user's is not used.
    pub fn set_dir(&mut self, dir: Option<&Path>) {
        *self = Feed { generation: self.generation + 1, ..Default::default() };
        self.dir = dir.and_then(Dir::open);
    }

    pub fn dir(&self) -> Option<&Path> {
        self.dir.as_ref().map(|d| d.path.as_path())
    }

    pub fn options(&self) -> Options {
        self.options
    }

    pub fn colours(&self) -> Option<Colours> {
        self.colours
    }

    pub fn generation(&self) -> u64 {
        self.generation
    }

    /// The sizes the last `windows` asked for.
    pub fn asked(&self) -> Sizes {
        self.asked
    }

    /// Window `id`'s picture of `kind`, as the helper last gave it.
    pub fn pic(&self, kind: u8, id: u32) -> Option<Arc<Pic>> {
        self.pics.get(&(kind, id)).map(|p| p.1.clone())
    }

    /// The icon a tile of window `id` shows at `side` pixels: the session's (`helper`, already
    /// checked against the window), else the one the window gave itself (made a picture once per
    /// icon and side). The session's wins: its icon is the one the desktop shows for that app,
    /// and a missing one is how the session says it has none.
    pub fn tile_icon(&self, id: u32, helper: Option<Arc<Pic>>, own: Option<&crate::window::OwnIcon>, side: u32) -> Option<Arc<Pic>> {
        if helper.is_some() {
            return helper;
        }
        let own = own?;
        let mut cache = self.own.lock().unwrap();
        let tag = fnv1a(&[own.hash.to_le_bytes(), side.max(1).to_le_bytes()].concat());
        if let Some(p) = cache.get(&id).filter(|p| p.tag == tag) {
            return Some(p.clone());
        }
        // windows that went no longer keep theirs (a few at most: one per window shown)
        if cache.len() >= MAX_WINDOWS {
            cache.clear();
        }
        let p = Arc::new(crate::switcher_draw::own_icon_pic(own, side));
        cache.insert(id, p.clone());
        Some(p)
    }

    /// Whether a helper holds `wake` open (it reads what is written there).
    pub fn helper_alive(&self) -> bool {
        self.open_wake().is_some()
    }

    fn open_wake(&self) -> Option<File> {
        // opening a FIFO for writing without blocking fails (ENXIO) while nobody reads it
        let f = self.dir.as_ref()?.open_at("wake", libc::O_WRONLY | libc::O_NONBLOCK, 0)?;
        f.metadata().ok().filter(|m| std::os::unix::fs::FileTypeExt::is_fifo(&m.file_type()))?;
        Some(f)
    }

    /// Tells the helper `windows` changed; false when no helper reads.
    fn wake(&self) -> bool {
        let Some(mut f) = self.open_wake() else { return false };
        match f.write(b"\n") {
            Ok(_) => true,
            // the helper has lines waiting already: it reads the file then
            Err(e) => e.kind() == std::io::ErrorKind::WouldBlock,
        }
    }

    /// Back to the defaults (no helper): true when anything changed.
    fn reset(&mut self) -> bool {
        let changed = self.options != Options::default() || self.colours.is_some() || !self.pics.is_empty();
        self.options = Options::default();
        self.colours = None;
        self.pics.clear();
        self.config_stamp = None;
        changed
    }

    /// Reads `config` again when it changed. True when the options or colours changed.
    fn read_config(&mut self) -> bool {
        let Some(dir) = self.dir.as_ref() else { return false };
        let st = dir.stamp("config");
        if st.is_some() && st == self.config_stamp {
            return false;
        }
        let read = dir.read("config", MAX_CONFIG);
        self.config_stamp = read.as_ref().map(|r| r.1);
        let (o, c) = read.and_then(|r| parse_config(&r.0)).unwrap_or((Options::default(), None));
        let changed = (o, c) != (self.options, self.colours);
        self.options = o;
        self.colours = c;
        changed
    }

    /// The options in `config` (read again when it changed), for the layout `windows` asks for;
    /// xfwm4's defaults while no helper runs (a file a helper left behind is not its word).
    pub fn config_options(&mut self) -> Options {
        if self.dir.is_none() {
            return self.options;
        }
        if !self.helper_alive() {
            if self.reset() {
                self.generation += 1;
            }
            return self.options;
        }
        if self.read_config() {
            self.generation += 1;
        }
        self.options
    }

    /// Writes `windows` when its text changed (a change of titles alone at most every second,
    /// unless `now_all`), and wakes the helper when the text changed, the last wake found no
    /// reader, or a helper appeared since the last call.
    pub fn publish(&mut self, sizes: Sizes, entries: &[Entry], now: Instant, now_all: bool) {
        if self.dir.is_none() {
            return;
        }
        let text = windows_text(&sizes, entries);
        let mut changed = text != self.last_windows;
        let titles_only = self.asked == sizes && untitled(entries) == untitled(&self.last_entries);
        if changed && !now_all && titles_only && self.written_at.is_some_and(|t| now.duration_since(t) < TITLES_EVERY) {
            // written once the second is up (the next call after it)
            changed = false;
        }
        if changed {
            if let Err(e) = self.dir.as_ref().unwrap().write("windows", text.as_bytes()) {
                log::warn!("switcher: writing the window list: {e}");
                return;
            }
            self.last_windows = text;
            self.asked = sizes;
            self.written_at = Some(now);
            self.last_entries = entries.to_vec();
        }
        let alive = self.helper_alive();
        if changed || self.wake_owed || (alive && !self.was_alive) {
            self.wake_owed = !self.wake();
        }
        self.was_alive = alive;
    }

    /// Takes in what the helper wrote: with no helper, the defaults (no colours, no pictures);
    /// else `config` and the pictures of windows `ids` that changed. Pictures of other windows
    /// are dropped. True when anything changed.
    pub fn refresh(&mut self, ids: &[u32]) -> bool {
        if self.dir.is_none() {
            return false;
        }
        let mut changed = false;
        if !self.helper_alive() {
            changed = self.reset();
        } else {
            changed |= self.read_config();
            let before = self.pics.len();
            self.pics.retain(|(_, id), _| ids.contains(id));
            changed |= self.pics.len() != before;
            for id in ids {
                for (kind, name) in [(KIND_ICON, "icon"), (KIND_TITLE, "title")] {
                    let name = format!("{name}-{id}");
                    let dir = self.dir.as_ref().unwrap();
                    let st = dir.stamp(&name);
                    let have = self.pics.get(&(kind, *id)).map(|p| p.0);
                    if st.is_some() && st == have {
                        continue;
                    }
                    let pic = dir.read(&name, max_len(kind)).and_then(|(b, st)| Some((st, parse_pic(&b, kind)?))).filter(|(_, p)| self.fits(kind, p));
                    match pic {
                        Some((st, p)) => {
                            self.pics.insert((kind, *id), (st, Arc::new(p)));
                            changed = true;
                        }
                        None => changed |= self.pics.remove(&(kind, *id)).is_some(),
                    }
                }
            }
        }
        if changed {
            self.generation += 1;
        }
        changed
    }

    /// A picture is of the size the last `windows` asked for.
    fn fits(&self, kind: u8, p: &Pic) -> bool {
        match kind {
            KIND_ICON => p.w == self.asked.icon,
            _ => p.w == self.asked.title_w && p.h == 2 * self.asked.title_h,
        }
    }
}

impl crate::state::Kestrel {
    /// The directory the switcher's session files are in (None: none, xfwm4's defaults only).
    pub fn set_switcher_dir(&mut self, dir: Option<&Path>) {
        self.switcher.feed.set_dir(dir);
        self.mark_dirty();
    }

    /// A window as `windows` lists it.
    pub(crate) fn switcher_feed_entry(&self, w: &crate::window::Window) -> Entry {
        let (title, app) = w.title_and_app_id();
        Entry::new(w.id, w.x11_id(), &app, &title)
    }

    /// The windows `windows` lists: mapped windows that may be listed, whatever the filters.
    fn switcher_feed_windows(&self) -> Vec<&crate::window::Window> {
        let mut ws: Vec<&crate::window::Window> = self.windows.iter().filter(|w| w.mapped && w.wl_surface().is_some() && w.listable()).collect();
        // by id: a window raised changes nothing in the file
        ws.sort_by_key(|w| w.id);
        ws
    }

    /// Tells the session's helper which windows there are and the picture sizes the layout in use
    /// needs (after each dispatch's bookkeeping, on the one desktop).
    pub fn switcher_publish(&mut self) {
        self.switcher_publish_with(false);
    }

    /// As [`Kestrel::switcher_publish`]; `all`: a change of titles alone is written at once too.
    pub(crate) fn switcher_publish_with(&mut self, all: bool) {
        if self.switcher.feed.dir().is_none() {
            return;
        }
        let generation = self.switcher.feed.generation();
        let o = self.switcher.feed.config_options();
        let l = crate::switcher_draw::layout(1, 0, self.switcher_area(), o.list, o.preview);
        let (icon, title_w, title_h, font) = crate::switcher_draw::pic_sizes(&l, self.scale());
        let sizes = Sizes {
            scale: self.scale(),
            icon: icon.min(MAX_ICON),
            title_w: title_w.min(MAX_TITLE_W),
            title_h: title_h.min(MAX_TITLE_H),
            font,
            touch: self.touch,
        };
        let entries: Vec<Entry> = self.switcher_feed_windows().into_iter().map(|w| self.switcher_feed_entry(w)).collect();
        self.switcher.feed.publish(sizes, &entries, std::time::Instant::now(), all);
        // the options were read again (or the helper went): a picture shown is drawn again
        if self.switcher.feed.generation() != generation {
            self.switcher.options = self.switcher.feed.options();
            if self.switcher.active.is_some() {
                self.mark_dirty();
            }
        }
    }

    /// Takes in what the helper wrote since the last look (at a switch's start, and every 250 ms
    /// while one shows); the options follow it. True when anything changed.
    pub(crate) fn switcher_refresh(&mut self) -> bool {
        if self.switcher.feed.dir().is_none() {
            return false;
        }
        let ids: Vec<u32> = self.switcher_feed_windows().iter().map(|w| w.id).collect();
        let changed = self.switcher.feed.refresh(&ids);
        self.switcher.options = self.switcher.feed.options();
        changed
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;

    fn pic_bytes(kind: u32, w: u32, h: u32, tag: u32) -> Vec<u8> {
        let mut b = b"KSW1".to_vec();
        for v in [kind, w, h, tag] {
            b.extend(v.to_le_bytes());
        }
        b.extend(std::iter::repeat([10u8, 20, 200, 100]).take((w * h) as usize).flatten());
        b
    }

    #[test]
    fn config_values_and_defaults() {
        let (o, c) = parse_config(b"v1\ncycle_hidden=0\ncycle_tabwin_mode=1\ncycle_raise=1\nbg=#102030\nfg=#ffffff\nsel_bg=#3584E4\nsel_fg=#000000\nfuture=7\n").unwrap();
        assert_eq!(o, Options { hidden: false, list: true, raise: true, ..Default::default() });
        assert_eq!(c, Some(Colours { bg: 0x102030, fg: 0xFFFFFF, sel_bg: 0x3584E4, sel_fg: 0 }));
        // a bad value keeps the default; three colours are no colours
        let (o, c) = parse_config(b"v1\ncycle_hidden=yes\ncycle_draw_frame=0\nbg=#102030\nfg=#fff\nsel_bg=#000000\nsel_fg=#000000").unwrap();
        assert_eq!(o, Options { frame: false, ..Default::default() });
        assert_eq!(c, None);
        assert_eq!(parse_config(b"v1\n").unwrap(), (Options::default(), None));
    }

    #[test]
    fn config_rejected() {
        assert_eq!(parse_config(b""), None);
        assert_eq!(parse_config(b"v2\ncycle_hidden=0\n"), None, "another version");
        assert_eq!(parse_config(b"cycle_hidden=0\n"), None, "no version");
        let mut big = b"v1\n".to_vec();
        big.extend(std::iter::repeat(b'#').take(MAX_CONFIG as usize));
        assert_eq!(parse_config(&big), None, "oversized");
        assert_eq!(parse_config(&[0xff, 0xfe, 0x00, 0x80]), None, "not text");
        // random bytes: no panic
        let mut x = 0x1234_5678u32;
        for n in 0..200 {
            let b: Vec<u8> = (0..n * 7)
                .map(|_| {
                    x ^= x << 13;
                    x ^= x >> 17;
                    x ^= x << 5;
                    x as u8
                })
                .collect();
            let _ = parse_config(&b);
            let _ = parse_pic(&b, KIND_ICON);
            let _ = parse_pic(&b, KIND_TITLE);
        }
    }

    #[test]
    fn pictures() {
        let p = parse_pic(&pic_bytes(1, 4, 4, 77), KIND_ICON).unwrap();
        assert_eq!((p.w, p.h, p.tag, p.px.len()), (4, 4, 77, 64));
        // a channel above alpha is clamped
        assert_eq!(&p.px[..4], &[10, 20, 100, 100]);
        assert!(parse_pic(&pic_bytes(2, 30, 20, 1), KIND_TITLE).is_some());
        // wrong kind, either way
        assert!(parse_pic(&pic_bytes(1, 4, 4, 0), KIND_TITLE).is_none());
        assert!(parse_pic(&pic_bytes(2, 30, 20, 0), KIND_ICON).is_none());
        // truncated, or a byte too many
        let b = pic_bytes(1, 4, 4, 0);
        assert!(parse_pic(&b[..b.len() - 1], KIND_ICON).is_none());
        let mut long = b.clone();
        long.push(0);
        assert!(parse_pic(&long, KIND_ICON).is_none());
        assert!(parse_pic(&b[..10], KIND_ICON).is_none());
        // oversized, not square, an odd title height, a title row too high, zero
        assert!(parse_pic(&pic_bytes(1, 257, 257, 0), KIND_ICON).is_none());
        assert!(parse_pic(&pic_bytes(1, 4, 5, 0), KIND_ICON).is_none());
        assert!(parse_pic(&pic_bytes(2, 30, 21, 0), KIND_TITLE).is_none());
        assert!(parse_pic(&pic_bytes(2, 30, 258, 0), KIND_TITLE).is_none());
        assert!(parse_pic(&pic_bytes(2, 2049, 2, 0), KIND_TITLE).is_none());
        assert!(parse_pic(&pic_bytes(1, 0, 0, 0), KIND_ICON).is_none());
        // a header that claims more than any limit: no allocation, no panic
        let mut huge = b"KSW1".to_vec();
        for v in [1u32, u32::MAX, u32::MAX, 0] {
            huge.extend(v.to_le_bytes());
        }
        assert!(parse_pic(&huge, KIND_ICON).is_none());
        let mut bad = b.clone();
        bad[0] = b'X';
        assert!(parse_pic(&bad, KIND_ICON).is_none());
    }

    fn temp_dir(name: &str) -> PathBuf {
        let d = std::env::temp_dir().join(format!("kestrel-feed-test-{}-{name}", std::process::id()));
        let _ = std::fs::remove_dir_all(&d);
        d
    }

    #[test]
    fn titles_alone_are_written_at_most_every_second() {
        let d = temp_dir("titles");
        let mut f = Feed::default();
        f.set_dir(Some(&d));
        let s = Sizes { scale: 1.0, icon: 48, title_w: 100, title_h: 20, font: 13, touch: false };
        let read = || std::fs::read_to_string(d.join("windows")).unwrap();
        let t0 = Instant::now();
        f.publish(s, &[Entry::new(1, 0, "a", "10%")], t0, false);
        assert!(read().ends_with("\ta\t10%\n"));
        // a new percentage within the second: held back
        f.publish(s, &[Entry::new(1, 0, "a", "11%")], t0 + Duration::from_millis(100), false);
        assert!(read().ends_with("\t10%\n"));
        // a window opening is written at once, whatever its title
        f.publish(s, &[Entry::new(1, 0, "a", "12%"), Entry::new(2, 0, "b", "B")], t0 + Duration::from_millis(200), false);
        assert!(read().contains("\t12%\n2\t"));
        f.publish(s, &[Entry::new(1, 0, "a", "13%"), Entry::new(2, 0, "b", "B")], t0 + Duration::from_millis(300), false);
        assert!(read().contains("\t12%\n"));
        // the next call after the second is up writes the latest
        f.publish(s, &[Entry::new(1, 0, "a", "14%"), Entry::new(2, 0, "b", "B")], t0 + Duration::from_millis(1250), false);
        assert!(read().contains("\t14%\n"));
        // a switch starting: at once
        f.publish(s, &[Entry::new(1, 0, "a", "15%"), Entry::new(2, 0, "b", "B")], t0 + Duration::from_millis(1300), true);
        assert!(read().contains("\t15%\n"));
        let _ = std::fs::remove_dir_all(&d);
    }

    #[test]
    fn a_linked_directory_or_file_is_never_followed() {
        let real = temp_dir("real");
        std::fs::create_dir_all(&real).unwrap();
        let link = temp_dir("link");
        std::os::unix::fs::symlink(&real, &link).unwrap();
        let mut f = Feed::default();
        f.set_dir(Some(&link));
        assert!(f.dir().is_none(), "a link in place of the directory is not used");
        let s = Sizes { scale: 1.0, icon: 48, title_w: 100, title_h: 20, font: 13, touch: false };
        f.publish(s, &[Entry::new(1, 0, "a", "A")], Instant::now(), true);
        assert!(!real.join("windows").exists());
        // in the directory itself, a link left as windows.tmp is replaced, not written through
        let d = temp_dir("own");
        f.set_dir(Some(&d));
        let outside = real.join("outside");
        std::fs::write(&outside, "untouched").unwrap();
        std::os::unix::fs::symlink(&outside, d.join("windows.tmp")).unwrap();
        f.publish(s, &[Entry::new(1, 0, "a", "A")], Instant::now(), true);
        assert_eq!(std::fs::read_to_string(&outside).unwrap(), "untouched");
        assert!(std::fs::read_to_string(d.join("windows")).unwrap().starts_with("v1\n"));
        assert_eq!(std::fs::metadata(&d).unwrap().permissions().mode() & 0o777, 0o700);
        for p in [&real, &d] {
            let _ = std::fs::remove_dir_all(p);
        }
        let _ = std::fs::remove_file(&link);
    }

    #[test]
    fn windows_lines_and_tags() {
        let e = Entry::new(7, 0x400003, "org.Example\tApp", "a\nb\rc\td");
        assert_eq!((e.app.as_str(), e.title.as_str()), ("org.Example App", "a b c d"));
        let s = Sizes { scale: 2.5, icon: 120, title_w: 250, title_h: 50, font: 33, touch: true };
        let t = windows_text(&s, &[e.clone()]);
        assert_eq!(t, "v1\nscale=2.5 icon=120 title_w=250 title_h=50 font=33 touch=1\n7\t4194307\torg.Example App\ta b c d\n");
        assert_eq!(icon_tag(&e, 120), fnv1a(b"org.Example App\t4194307\t120"));
        assert_eq!(title_tag(&e, 250, 33), fnv1a(b"a b c d\t250\t33"));
        // FNV-1a's published values
        assert_eq!(fnv1a(b""), 0x811c9dc5);
        assert_eq!(fnv1a(b"a"), 0xe40c292c);
        // long titles are cut at a character boundary; the file stays within its limits
        let long = Entry::new(1, 0, &"x".repeat(500), &"é".repeat(500));
        assert!(long.title.len() <= MAX_TITLE && long.app.len() <= MAX_APP);
        let many: Vec<Entry> = (0..1000).map(|i| Entry { id: i, ..long.clone() }).collect();
        let t = windows_text(&s, &many);
        assert!(t.len() <= MAX_WINDOWS_FILE && t.lines().count() <= MAX_WINDOWS + 2);
    }
    #[test]
    fn own_icon_only_where_the_session_has_none() {
        let f = Feed::default();
        let rgba = [10u8, 20, 30, 255].repeat(4);
        let own = crate::window::OwnIcon { w: 2, h: 2, rgba: rgba.clone(), hash: fnv1a(&rgba) };
        let helper = Arc::new(Pic { w: 48, h: 48, tag: 5, px: vec![0; 48 * 48 * 4] });
        // the session's icon wins
        assert_eq!(f.tile_icon(1, Some(helper.clone()), Some(&own), 48), Some(helper));
        // none from the session: the window's own, made once
        let a = f.tile_icon(1, None, Some(&own), 48).unwrap();
        assert_eq!((a.w, a.h, &a.px[..4]), (48, 48, &[30u8, 20, 10, 255][..]));
        assert!(Arc::ptr_eq(&a, &f.tile_icon(1, None, Some(&own), 48).unwrap()));
        // a changed icon or size is made again
        let rgba2 = [1u8, 2, 3, 255].repeat(4);
        let own2 = crate::window::OwnIcon { w: 2, h: 2, rgba: rgba2.clone(), hash: fnv1a(&rgba2) };
        let b = f.tile_icon(1, None, Some(&own2), 48).unwrap();
        assert_ne!(a.tag, b.tag);
        assert_eq!(f.tile_icon(1, None, Some(&own2), 40).unwrap().w, 40);
        // neither: the lettered tile
        assert_eq!(f.tile_icon(2, None, None, 48), None);
    }
}
