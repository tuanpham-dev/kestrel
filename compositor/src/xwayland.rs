//! Xwayland: started by the compositor inside the guest, managed by Smithay's X11
//! window manager, its windows in the same stack as Wayland windows.
//!
//! Smithay's own `XWayland::spawn` runs a host `Xwayland` binary with sockets in the host's
//! /tmp; here Xwayland runs inside the guest root filesystem through the runtime launcher, so
//! this module does the same work itself: it binds the X socket in the guest's /tmp
//! (`<rootfs>/tmp/.X11-unix/X0` on the host side), makes the Wayland and window-manager socket
//! pairs, and passes all of them to Xwayland as inherited file descriptors. The Xwayland client is
//! inserted with `XWaylandClientData` (Smithay patch 0001) so `xwayland_shell` associates its
//! surfaces. When Xwayland reports ready on `-displayfd`, the window manager connects.
//!
//! Access control is off (`-ac`): Xwayland's per-user check compares SO_PEERCRED (the real
//! Android app uid) with its own uid as the runtime emulates it, which never match. The socket is
//! in the app's private directory and only passed as `-listenfd`, so only this app's processes
//! can reach it.

use std::{
    io::Read,
    os::{
        fd::{AsRawFd, FromRawFd, OwnedFd, RawFd},
        unix::{net::{UnixListener, UnixStream}, process::CommandExt},
    },
    path::PathBuf,
    process::{Child, Command, Stdio},
    sync::Arc,
};

use smithay::{
    input::Seat,
    reexports::{
        calloop::{generic::Generic, Interest, LoopHandle, Mode, PostAction},
        wayland_protocols::xwayland::keyboard_grab::zv1::server::zwp_xwayland_keyboard_grab_v1::ZwpXwaylandKeyboardGrabV1,
        wayland_server::{protocol::wl_surface::WlSurface, DisplayHandle, Resource},
    },
    utils::{Logical, Rectangle},
    wayland::{
        selection::SelectionTarget,
        xwayland_keyboard_grab::{XWaylandKeyboardGrab, XWaylandKeyboardGrabHandler, XWaylandKeyboardGrabState},
        xwayland_shell::{XWaylandShellHandler, XWaylandShellState},
    },
    xwayland::{
        xwm::{Reorder, ResizeEdge, XwmId},
        X11Surface, X11Wm, XWaylandClientData, XwmHandler,
    },
};

use crate::state::{Kestrel, Kind, Window};

/// How to run guest programs: the launcher and the guest's directories (host paths).
#[derive(Clone, Debug)]
pub struct GuestLaunch {
    pub launcher: PathBuf,
    pub rootfs: PathBuf,
    pub state: PathBuf,
    pub run: PathBuf,
    /// The desktop user Xwayland runs as.
    pub user: String,
    /// The unpacked guest tools bundle (host path; its `etc/environment.<driver>` overlays the guest environment); empty: none.
    pub tools: PathBuf,
}

pub struct XwaylandState {
    /// The usable area X11 programs were told last (`_NET_WORKAREA`).
    work_area: Option<Rectangle<i32, Logical>>,
    pub child: Option<Child>,
    pub wm: Option<X11Wm>,
    /// The X display's socket on the host's side of the guest's /tmp (typing opens its own connection).
    pub sock: std::path::PathBuf,
    /// Override-redirect windows (menus, tooltips): drawn above windows at their own position.
    pub override_redirect: Vec<X11Surface>,
    /// Kestrel's own connection for the X keyboard focus, and the window that has it (see `x11_focus`).
    pub focus: Option<XFocus>,
    pub focused: Option<u32>,
    /// X11 desktop windows that take the whole output (the desktop itself, not a widget of the
    /// desktop type such as conky): X window ids.
    pub full_desktop: Vec<u32>,
    /// Fullscreen and maximized states asked for before Kestrel knew the window's surface: set in
    /// _NET_WM_STATE before the map (taken at the map request), or requested right after it (GTK
    /// and SDL do): X window id, which state, on or off. Applied once the window is mapped and
    /// its surface known.
    pub early_state: Vec<(u32, EarlyState, bool)>,
    /// X windows whose `_NET_WM_ICON` changed and is read again once [`ICON_SETTLE_MS`] passed.
    pub icon_due: Vec<u32>,
}

/// A program that changes its icon often (a progress or an unread count drawn into it) is read
/// once in this time, not on every change.
const ICON_SETTLE_MS: u64 = 250;

/// A size state an X11 window asks for (see `XwaylandState::early_state`).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum EarlyState {
    Fullscreen,
    Maximized,
}

/// What an X11 window asked for state `kind` before Kestrel knew its surface: the last of its
/// requests for that state (its state before the map counts as the first), or nothing.
pub(crate) fn early_state_wanted(requests: &[(EarlyState, bool)], kind: EarlyState) -> Option<bool> {
    requests.iter().rev().find(|r| r.0 == kind).map(|r| r.1)
}

/// A connection of Kestrel's own to the X server, for the X keyboard focus, with its two atoms.
pub struct XFocus {
    conn: smithay::reexports::x11rb::rust_connection::RustConnection,
    wm_protocols: u32,
    wm_take_focus: u32,
    net_wm_icon: u32,
}

impl XFocus {
    /// Tells X11 programs the area the panels leave (`_NET_WORKAREA`; X and Kestrel's logical pixels are the same): an X11
    /// xfdesktop (Fedora's) places its icons there, GTK its menus. GTK reads it only when `_NET_SUPPORTED` names it.
    /// `first`: it is not named there yet.
    fn set_work_area(&self, r: Rectangle<i32, Logical>, first: bool) -> Result<(), Box<dyn std::error::Error>> {
        use smithay::reexports::x11rb::{
            connection::Connection,
            protocol::xproto::{AtomEnum, ConnectionExt, PropMode},
            wrapper::ConnectionExt as _,
        };
        let root = self.conn.setup().roots.first().ok_or("no screen")?.root;
        let area = self.conn.intern_atom(false, b"_NET_WORKAREA")?.reply()?.atom;
        if first {
            let supported = self.conn.intern_atom(false, b"_NET_SUPPORTED")?.reply()?.atom;
            self.conn.change_property32(PropMode::APPEND, root, supported, AtomEnum::ATOM, &[area])?;
        }
        let v = [r.loc.x, r.loc.y, r.size.w, r.size.h].map(|n| n.max(0) as u32);
        self.conn.change_property32(PropMode::REPLACE, root, area, AtomEnum::CARDINAL, &v)?;
        self.conn.flush()?;
        Ok(())
    }
}

fn no_cloexec(fd: RawFd) -> std::io::Result<()> {
    let flags = unsafe { libc::fcntl(fd, libc::F_GETFD) };
    if flags < 0 || unsafe { libc::fcntl(fd, libc::F_SETFD, flags & !libc::FD_CLOEXEC) } < 0 {
        return Err(std::io::Error::last_os_error());
    }
    Ok(())
}

/// `NAME=VALUE` lines of the guest's /etc/kestrel/environment (Mesa for glamor, etc.).
fn guest_env(rootfs: &std::path::Path) -> Vec<(String, String)> {
    std::fs::read_to_string(rootfs.join("etc/kestrel/environment"))
        .unwrap_or_default()
        .lines()
        .map(str::trim)
        .filter(|l| !l.is_empty() && !l.starts_with('#') && !l.starts_with('-'))
        .filter_map(|l| l.split_once('=').map(|(k, v)| (k.to_string(), v.to_string())))
        .collect()
}

/// Applies an environment overlay (`NAME=VALUE` sets, `-NAME` removes, `#` comments) to `env`, in order: the merge
/// kestrel-init's loader does for the files of the tools bundle.
fn apply_overlay(mut env: Vec<(String, String)>, overlay: &str) -> Vec<(String, String)> {
    for l in overlay.lines().map(str::trim).filter(|l| !l.is_empty() && !l.starts_with('#')) {
        if let Some(name) = l.strip_prefix('-') {
            env.retain(|(k, _)| k != name);
        } else if let Some((k, v)) = l.split_once('=') {
            env.retain(|(n, _)| n != k);
            env.push((k.to_string(), v.to_string()));
        }
    }
    env
}

/// The environment of Xwayland in a Venus session: the guest's environment as the GPU launch reads it, then the Venus
/// overlay (the tools bundle's `etc/environment.venus`, else the system's own copy) as kestrel-init applies it to services.
/// No overlay anywhere: no environment at all, as a software session's Xwayland (never the Turnip environment, which
/// names a render node and an allocator a Venus session does not have).
fn venus_env(g: &GuestLaunch) -> Vec<(String, String)> {
    let overlay = std::fs::read_to_string(g.tools.join("etc/environment.venus"))
        .or_else(|_| std::fs::read_to_string(g.rootfs.join("etc/kestrel/environment.venus")));
    match overlay {
        Ok(o) => {
            let base = guest_env(&g.rootfs).into_iter().filter(|(k, _)| k != "WAYLAND_DISPLAY").collect();
            apply_overlay(base, &o)
        }
        Err(e) => {
            log::error!("Xwayland: no Venus environment overlay ({e}): Xwayland starts with the software environment");
            Vec::new()
        }
    }
}

/// Starts Xwayland on display :0 inside the guest. The window manager connects when it is ready.
pub fn start_xwayland(state: &mut Kestrel, handle: &LoopHandle<'static, Kestrel>, g: &GuestLaunch, driver: crate::backend::Driver) -> std::io::Result<()> {
    use crate::backend::Driver;
    let xdir = g.rootfs.join("tmp/.X11-unix");
    std::fs::create_dir_all(&xdir)?;
    unsafe { libc::chmod(std::ffi::CString::new(xdir.as_os_str().as_encoded_bytes()).unwrap().as_ptr(), 0o1777) };
    let sock = xdir.join("X0");
    let _ = std::fs::remove_file(&sock);
    let _ = std::fs::remove_file(g.rootfs.join("tmp/.X0-lock"));
    let listener = UnixListener::bind(&sock)?;
    let (wm_x11, wm_me) = UnixStream::pair()?;
    let (wl_x11, wl_me) = UnixStream::pair()?;
    let mut p = [0; 2];
    if unsafe { libc::pipe2(p.as_mut_ptr(), libc::O_CLOEXEC | libc::O_NONBLOCK) } != 0 {
        return Err(std::io::Error::last_os_error());
    }
    let (ready_rd, ready_wr) = unsafe { (OwnedFd::from_raw_fd(p[0]), OwnedFd::from_raw_fd(p[1])) };
    let fds = [wm_x11.as_raw_fd(), wl_x11.as_raw_fd(), ready_wr.as_raw_fd(), listener.as_raw_fd()];

    let mut cmd = Command::new(&g.launcher);
    cmd.args(["--backend", "trap"]).arg("--rootfs").arg(&g.rootfs).arg("--state").arg(&g.state).arg("--run").arg(&g.run);
    // Turnip's GPU launch binds the render node and the allocator; Venus's socket arrives with the run-folder bind
    if driver == Driver::Turnip {
        cmd.arg("--gpu");
    }
    // the video entry node (dma-heap as a render node): Venus sessions only, as the main launch
    if driver == Driver::Venus {
        cmd.arg("--va");
    }
    cmd.args(["--", "/usr/sbin/runuser", "-u", &g.user, "--", "/usr/bin/Xwayland", ":0", "-rootless", "-nolisten", "tcp", "-ac"])
        .arg("-wm").arg(fds[0].to_string())
        .arg("-displayfd").arg(fds[2].to_string())
        .arg("-listenfd").arg(fds[3].to_string())
        .env_clear()
        .env("PATH", "/usr/sbin:/usr/bin:/sbin:/bin:/system/bin")
        .env("XDG_RUNTIME_DIR", "/run/kestrel")
        .env("WAYLAND_SOCKET", fds[1].to_string())
        .stdin(Stdio::null());
    match driver {
        Driver::Turnip => {
            cmd.envs(guest_env(&g.rootfs).into_iter().filter(|(k, _)| k != "WAYLAND_DISPLAY"));
        }
        Driver::Venus => {
            cmd.envs(venus_env(g));
        }
        Driver::Software => {}
    }
    // every other inherited descriptor (the app's pipes among them) closes on exec: a held write
    // end would keep a reader in the app from ever seeing end of file. The list is read here, not
    // in the child (no allocation after fork). `close_range` is not used: Android 12's app seccomp
    // filter has no entry for it (SIGSYS, the child dies before exec: "exited before ready").
    let others: Vec<RawFd> = std::fs::read_dir("/proc/self/fd")
        .map(|d| d.filter_map(|e| e.ok()?.file_name().to_str()?.parse::<RawFd>().ok()).filter(|&fd| fd > 2 && !fds.contains(&fd)).collect())
        .unwrap_or_default();
    unsafe {
        cmd.pre_exec(move || {
            for &fd in &others {
                let flags = libc::fcntl(fd, libc::F_GETFD);
                if flags >= 0 {
                    libc::fcntl(fd, libc::F_SETFD, flags | libc::FD_CLOEXEC);
                }
            }
            for fd in fds {
                no_cloexec(fd)?;
            }
            Ok(())
        });
    }
    let child = cmd.spawn()?;
    drop((wm_x11, wl_x11, ready_wr, listener)); // the child has them
    log::info!("Xwayland started (pid {})", child.id());
    // display :0 is taken: the X lock file other X servers check (a nested desktop's KWin or
    // Mutter starting its own Xwayland then picks :1); the pid is alive while Xwayland runs
    if let Err(e) = std::fs::write(g.rootfs.join("tmp/.X0-lock"), format!("{:>10}\n", child.id())) {
        log::warn!("X lock file: {e}");
    }

    let client = state.dh.insert_client(wl_me, Arc::new(XWaylandClientData::new(Default::default()))).map_err(std::io::Error::other)?;
    state.xwayland = Some(XwaylandState { child: Some(child), wm: None, sock: sock.clone(), override_redirect: Vec::new(), focus: None, focused: None, full_desktop: Vec::new(), early_state: Vec::new(), icon_due: Vec::new(), work_area: None });

    // ready: Xwayland writes the display number to -displayfd
    let mut wm_me = Some(wm_me);
    let h2 = handle.clone();
    handle
        .insert_source(Generic::new(ready_rd, Interest::READ, Mode::Level), move |_, fd, state: &mut Kestrel| {
            let mut buf = [0u8; 16];
            let mut f = unsafe { std::fs::File::from_raw_fd(fd.as_raw_fd()) };
            let n = f.read(&mut buf).unwrap_or(0);
            std::mem::forget(f);
            let Some(stream) = wm_me.take() else { return Ok(PostAction::Remove) };
            if n == 0 {
                log::error!("Xwayland exited before it was ready");
                return Ok(PostAction::Remove);
            }
            log::info!("Xwayland ready on :{}", String::from_utf8_lossy(&buf[..n]).trim());
            match X11Wm::start_wm(h2.clone(), &state.dh.clone(), stream, client.clone()) {
                Ok(wm) => {
                    if let Some(x) = state.xwayland.as_mut() {
                        x.wm = Some(wm);
                    }
                    // selections set before Xwayland was up (Android's clipboard at session start)
                    state.x11_wm_ready();
                }
                Err(e) => log::error!("X11 window manager: {e}"),
            }
            Ok(PostAction::Remove)
        })
        .map_err(|e| std::io::Error::other(e.to_string()))?;
    Ok(())
}

fn x11rb_current_time() -> u32 {
    smithay::reexports::x11rb::CURRENT_TIME
}

/// A timestamp for X requests that must carry one (`WM_TAKE_FOCUS`; ICCCM forbids CurrentTime
/// there, and a program then sets no focus): the X server's time is the shared monotonic clock in
/// milliseconds. The coarse clock is never ahead of the one the server reads, and a time ahead of
/// the server's is ignored.
fn x11_now() -> u32 {
    let mut ts = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC_COARSE, &mut ts) };
    (ts.tv_sec as u64 * 1000 + ts.tv_nsec as u64 / 1_000_000) as u32
}

/// Whether a window is an X11 desktop window (`_NET_WM_WINDOW_TYPE_DESKTOP`: a file manager's
/// icons and background, XFCE's `xfdesktop`). It lies under every other window on every
/// workspace, takes the whole output, has no title bar and is in no window list.
pub fn is_desktop_bg(w: &crate::window::Window) -> bool {
    matches!(&w.kind, crate::window::Kind::X11(x)
        if !x.is_override_redirect() && x.window_type() == Some(smithay::xwayland::xwm::WmWindowType::Desktop))
}

/// Whether a new X11 desktop window is made as large as the output: the first one (the desktop
/// itself), or one asking for at least three quarters of the output each way; a smaller one (a
/// desktop widget such as conky) keeps its own size and place.
pub fn desktop_takes_output(first: bool, size: smithay::utils::Size<i32, Logical>, out: smithay::utils::Size<i32, Logical>) -> bool {
    first || (size.w * 4 >= out.w * 3 && size.h * 4 >= out.h * 3)
}

/// Moves the entries `is_bg` picks to the bottom of the stack (index 0 first), the rest keeping
/// their order: what "below every other window" means for `Kestrel::windows`.
pub fn desktop_to_bottom<T>(v: &mut Vec<T>, is_bg: impl Fn(&T) -> bool) {
    let (mut bg, mut rest): (Vec<T>, Vec<T>) = std::mem::take(v).into_iter().partition(|w| is_bg(w));
    bg.append(&mut rest);
    *v = bg;
}

impl XwaylandState {
    /// Makes sure Kestrel's own X connection (`focus`) is there; false when it cannot be made.
    fn connect(&mut self) -> bool {
        use smithay::reexports::x11rb::{
            protocol::xproto::ConnectionExt,
            rust_connection::{DefaultStream, RustConnection},
        };
        if self.focus.is_some() {
            return true;
        }
        let conn = std::os::unix::net::UnixStream::connect(&self.sock)
            .map_err(|e| e.to_string())
            .and_then(|s| DefaultStream::from_unix_stream(s).map_err(|e| e.to_string()))
            .and_then(|(s, _)| RustConnection::connect_to_stream(s, 0).map_err(|e| e.to_string()));
        let atoms = |c: &RustConnection| -> Option<(u32, u32, u32)> {
            let a = c.intern_atom(false, b"WM_PROTOCOLS").ok()?.reply().ok()?.atom;
            let b = c.intern_atom(false, b"WM_TAKE_FOCUS").ok()?.reply().ok()?.atom;
            let i = c.intern_atom(false, b"_NET_WM_ICON").ok()?.reply().ok()?.atom;
            Some((a, b, i))
        };
        match conn {
            Ok(conn) => match atoms(&conn) {
                Some((wm_protocols, wm_take_focus, net_wm_icon)) => {
                    self.focus = Some(XFocus { conn, wm_protocols, wm_take_focus, net_wm_icon });
                    true
                }
                None => {
                    log::warn!("x11 focus: atoms not interned");
                    false
                }
            },
            Err(e) => {
                log::warn!("x11 focus: no X connection: {e}");
                false
            }
        }
    }

    /// The `_NET_WM_ICON` of X window `win` as an own icon (the window's sizes, see
    /// [`crate::window::own_icon_from_net_wm_icon`]); None when it has none. Only the sizes'
    /// headers and then the pixels of the size kept are read (at most [`crate::window::OWN_ICON_MAX`]
    /// square), not the whole property, which can hold megabytes. A broken connection is dropped,
    /// to be made again.
    fn read_icon(&mut self, win: u32) -> Option<crate::window::OwnIcon> {
        use smithay::reexports::x11rb::{
            errors::ReplyError,
            protocol::xproto::{AtomEnum, ConnectionExt},
        };
        use crate::window::OWN_ICON_MAX;
        if !self.connect() {
            return None;
        }
        let f = self.focus.as_ref()?;
        // Err(true): the connection broke; Err(false): no such window or property
        let words = |at: u32, n: u32| -> Result<(Vec<u32>, u32), bool> {
            match f.conn.get_property(false, win, f.net_wm_icon, AtomEnum::CARDINAL, at, n).map(|c| c.reply()) {
                Ok(Ok(r)) if r.format == 32 => Ok((r.value.chunks_exact(4).map(|c| u32::from_ne_bytes([c[0], c[1], c[2], c[3]])).collect(), r.bytes_after)),
                Ok(Ok(_)) | Ok(Err(ReplyError::X11Error(_))) => Err(false),
                _ => Err(true),
            }
        };
        // (offset of the pixels in words, side) of each square size that fits
        let mut sizes: Vec<(u32, i32)> = Vec::new();
        let mut at = 0u32;
        for _ in 0..32 {
            let (head, after) = match words(at, 2) {
                Ok(v) => v,
                Err(broken) => {
                    if broken {
                        self.focus = None;
                        self.focused = None;
                    }
                    return None;
                }
            };
            let (Some(&w), Some(&h)) = (head.first(), head.get(1)) else { break };
            let n = w as u64 * h as u64;
            // a size cut short ends the list
            if w == 0 || h == 0 || n * 4 > after as u64 {
                break;
            }
            if w == h && w <= OWN_ICON_MAX as u32 {
                sizes.push((at + 2, w as i32));
            }
            if n * 4 == after as u64 {
                break;
            }
            at = at + 2 + n as u32;
        }
        let k = crate::window::pick_own_icon(&sizes.iter().map(|s| s.1).collect::<Vec<_>>())?;
        let (off, side) = sizes[k];
        let px = match words(off, (side * side) as u32) {
            Ok((px, _)) => px,
            Err(broken) => {
                if broken {
                    self.focus = None;
                    self.focused = None;
                }
                return None;
            }
        };
        let mut data = vec![side as u32, side as u32];
        data.extend(px);
        crate::window::own_icon_from_net_wm_icon(&data)
    }
}

impl Kestrel {
    /// Reads X window `window`'s `_NET_WM_ICON` into its window's own icon; an open app window
    /// is told when it changed.
    fn x11_icon(&mut self, window: &X11Surface) {
        let Some(i) = self.x11_index(window) else { return };
        let Some(xs) = self.xwayland.as_mut() else { return };
        let icon = xs.read_icon(window.window_id()).map(std::sync::Arc::new);
        if self.windows[i].own_icon != icon {
            self.windows[i].own_icon = icon;
            self.own_icon_changed(i);
            self.mark_dirty();
        }
    }

    /// `_NET_WM_ICON` of X window `win` changed: read again once it settled ([`ICON_SETTLE_MS`]);
    /// read at once where there is no event loop (tests).
    fn x11_icon_changed(&mut self, win: u32) {
        let Some(xs) = self.xwayland.as_mut() else { return };
        if xs.icon_due.contains(&win) {
            return;
        }
        let Some(handle) = self.loop_handle.clone() else {
            if let Some(x) = self.x11_window_by_id(win) {
                self.x11_icon(&x);
            }
            return;
        };
        xs.icon_due.push(win);
        let timer = smithay::reexports::calloop::timer::Timer::from_duration(std::time::Duration::from_millis(ICON_SETTLE_MS));
        let _ = handle.insert_source(timer, move |_, _, k: &mut Kestrel| {
            if let Some(xs) = k.xwayland.as_mut() {
                xs.icon_due.retain(|&w| w != win);
            }
            if let Some(x) = k.x11_window_by_id(win) {
                k.x11_icon(&x);
            }
            smithay::reexports::calloop::timer::TimeoutAction::Drop
        });
    }

    fn x11_window_by_id(&self, win: u32) -> Option<X11Surface> {
        self.windows.iter().find_map(|w| match &w.kind {
            Kind::X11(x) if x.window_id() == win => Some(x.clone()),
            _ => None,
        })
    }

    /// Gives the X keyboard focus to the X11 window of `surface`, or to none when the keyboard
    /// went to anything else. Kestrel's keyboard focus is the Wayland surface, which only tells
    /// Xwayland; the X focus (`SetInputFocus`, `WM_TAKE_FOCUS` by the window's input model) is the
    /// window manager's to set, and without it X11 programs never hear FocusIn: GTK 3 then keeps
    /// the window in its unfocused look and never redraws it whole, so a dialog whose first
    /// picture was lost stays in pieces, and keys go to whatever window is under the pointer.
    pub(crate) fn x11_focus(&mut self, surface: Option<&WlSurface>) {
        use smithay::reexports::x11rb::{
            connection::Connection,
            protocol::xproto::{ClientMessageEvent, ConnectionExt, EventMask, InputFocus},
        };
        use smithay::xwayland::xwm::WmInputModel;
        let target = surface.and_then(|s| {
            self.windows.iter().find(|w| w.is(s) && !is_desktop_bg(w)).and_then(|w| match &w.kind {
                Kind::X11(x) if !x.is_override_redirect() => Some((x.window_id(), x.input_model())),
                _ => None,
            })
        });
        let Some(xs) = self.xwayland.as_mut() else { return };
        if xs.wm.is_none() || (target.is_none() && xs.focused.is_none()) {
            return;
        }
        if !xs.connect() {
            return;
        }
        let f = xs.focus.as_ref().unwrap();
        // the window Kestrel last gave the focus to: sent again unless the server says it still
        // has it (a program can move the X focus itself)
        if let (Some((win, _)), Some(had)) = (target, xs.focused) {
            if had == win && f.conn.get_input_focus().ok().and_then(|c| c.reply().ok()).is_some_and(|r| r.focus == win) {
                return;
            }
        }
        let ok = match target {
            Some((win, model)) => {
                let (set, take) = match model {
                    WmInputModel::None => (false, false),
                    WmInputModel::Passive => (true, false),
                    WmInputModel::LocallyActive => (true, true),
                    WmInputModel::GloballyActive => (false, true),
                };
                let mut ok = true;
                if set {
                    ok &= f.conn.set_input_focus(InputFocus::NONE, win, x11rb_current_time()).is_ok();
                }
                if take {
                    let ev = ClientMessageEvent::new(32, win, f.wm_protocols, [f.wm_take_focus, x11_now(), 0, 0, 0]);
                    ok &= f.conn.send_event(false, win, EventMask::NO_EVENT, ev).is_ok();
                }
                ok
            }
            None => f.conn.set_input_focus(InputFocus::NONE, 0u32, x11rb_current_time()).is_ok(),
        };
        let ok = ok && f.conn.flush().is_ok();
        if ok {
            xs.focused = target.map(|t| t.0);
        } else {
            // the X server went away (or restarted): connect again next time
            xs.focus = None;
            xs.focused = None;
        }
    }

    fn x11_index(&self, w: &X11Surface) -> Option<usize> {
        self.windows.iter().position(|x| x.is_x11(w))
    }

    /// A request for `kind` from a window whose surface is not known yet: kept for
    /// `x11_apply_early_state`.
    fn x11_early(&mut self, window: &X11Surface, kind: EarlyState, on: bool) {
        if let Some(x) = self.xwayland.as_mut() {
            x.early_state.push((window.window_id(), kind, on));
        }
    }

    /// Once a mapped window's surface is known: the fullscreen and maximized state it set before
    /// its map (_NET_WM_STATE), or asked for since, is given to it (a game that starts fullscreen).
    /// The X11 window's own state already says so (it is read from _NET_WM_STATE), so the size and
    /// place are what is applied here.
    fn x11_apply_early_state(&mut self, window: &X11Surface) {
        use smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::State as TState;
        let Some(s) = window.wl_surface() else { return };
        if self.x11_index(window).is_none() {
            return;
        }
        let id = window.window_id();
        let mut reqs = Vec::new();
        if let Some(x) = self.xwayland.as_mut() {
            x.early_state.retain(|e| if e.0 == id { reqs.push((e.1, e.2)); false } else { true });
        }
        for (kind, st) in [(EarlyState::Maximized, TState::Maximized), (EarlyState::Fullscreen, TState::Fullscreen)] {
            let has = self.x11_index(window).is_some_and(|i| self.windows[i].has_state(st));
            let want = match early_state_wanted(&reqs, kind) {
                Some(true) => true,
                Some(false) if has => false,
                _ => continue,
            };
            match kind {
                EarlyState::Maximized => self.set_maximized(&s, want),
                EarlyState::Fullscreen => self.set_fullscreen(&s, want),
            }
        }
    }

    /// Desktop windows stay at the bottom of the stack (a raise or a new window put on top of
    /// them does not change that).
    pub(crate) fn keep_desktop_bottom(&mut self) {
        if self.windows.iter().any(is_desktop_bg) {
            desktop_to_bottom(&mut self.windows, is_desktop_bg);
        }
    }

    /// Whether the X11 desktop window `x` takes the whole output (see `full_desktop`).
    pub(crate) fn is_full_desktop(&self, x: &X11Surface) -> bool {
        self.xwayland.as_ref().is_some_and(|s| s.full_desktop.contains(&x.window_id()))
    }

    /// The desktop windows that fill the output take the whole output (it changed size, or they
    /// asked for another).
    pub(crate) fn fit_desktop_windows(&mut self) {
        let full = Rectangle::new((0, 0).into(), self.output_size());
        let ids = self.xwayland.as_ref().map(|s| s.full_desktop.clone()).unwrap_or_default();
        for w in self.windows.iter_mut().filter(|w| is_desktop_bg(w) && matches!(&w.kind, Kind::X11(x) if ids.contains(&x.window_id()))) {
            w.loc = full.loc;
            if let Kind::X11(x) = &w.kind {
                let _ = x.configure(full);
            }
        }
    }

    /// After each dispatch: X11 programs hear of a changed usable area (a panel came, went or grew, the output changed).
    pub(crate) fn sync_x11_work_area(&mut self) {
        let area = self.usable_area();
        let Some(x) = self.xwayland.as_mut().filter(|x| x.wm.is_some() && x.work_area != Some(area)) else { return };
        // (noted before it is tried: a failure is not tried again on every dispatch)
        let first = x.work_area.replace(area).is_none();
        if x.connect() {
            if let Some(Err(e)) = x.focus.as_ref().map(|f| f.set_work_area(area, first)) {
                log::warn!("x11 work area: {e}");
            }
        }
    }

    /// Override-redirect X11 windows to draw above everything, with their positions.
    pub(crate) fn x11_overlays(&self) -> Vec<(WlSurface, Rectangle<i32, Logical>)> {
        self.xwayland
            .as_ref()
            // position from the last ConfigureNotify (`geometry()` is the buffer's size at 0,0)
            .map(|x| x.override_redirect.iter().filter_map(|w| Some((w.wl_surface()?, Rectangle::new(w.last_configure().loc, w.geometry().size)))).collect())
            .unwrap_or_default()
    }

    pub fn stop_xwayland(&mut self) {
        if let Some(mut x) = self.xwayland.take() {
            if let Some(mut c) = x.child.take() {
                let _ = c.kill();
                let _ = c.wait();
            }
        }
    }
}

impl XwmHandler for Kestrel {
    fn xwm_state(&mut self, _xwm: XwmId) -> &mut X11Wm {
        self.xwayland.as_mut().and_then(|x| x.wm.as_mut()).expect("xwm")
    }

    fn new_window(&mut self, _xwm: XwmId, _window: X11Surface) {}
    fn new_override_redirect_window(&mut self, _xwm: XwmId, _window: X11Surface) {}

    fn map_window_request(&mut self, _xwm: XwmId, window: X11Surface) {
        if window.set_mapped(true).is_err() {
            return;
        }
        // XFCE's desktop (Fedora's xfdesktop has no Wayland support): under every window, the
        // whole output, and it does not take the keyboard; in app-window mode it gets no Android
        // window. Only the first desktop window, or one asking for about the output's size, is
        // made full size: a desktop widget (conky) keeps its own size and place.
        if !window.is_override_redirect() && window.window_type() == Some(smithay::xwayland::xwm::WmWindowType::Desktop) {
            let out = self.output_size();
            let g = window.geometry();
            let first = !self.windows.iter().any(is_desktop_bg);
            let mut w = Window::new(Kind::X11(window.clone()));
            w.mapped = true;
            w.workspace = self.workspaces.active;
            w.loc = g.loc;
            self.windows.insert(0, w);
            if desktop_takes_output(first, g.size, out) {
                if let Some(x) = self.xwayland.as_mut() {
                    x.full_desktop.push(window.window_id());
                }
            } else {
                let _ = window.configure(g);
            }
            self.fit_desktop_windows();
            self.keep_desktop_bottom();
            self.mark_dirty();
            return;
        }
        // the state it set before the map (a game starting fullscreen) is given once its surface is known
        if window.is_maximized() {
            self.x11_early(&window, EarlyState::Maximized, true);
        }
        if window.is_fullscreen() {
            self.x11_early(&window, EarlyState::Fullscreen, true);
        }
        let mut size = window.geometry().size;
        let mut w = Window::new(Kind::X11(window.clone()));
        w.mapped = true;
        w.workspace = self.workspaces.active;
        let area = self.usable_area();
        let fixed = matches!((window.min_size(), window.max_size()), (Some(a), Some(b)) if a == b && b.w > 0);
        // on Kestrel's own desktop a window larger than the usable area opens at the area's size
        // (not below its minimum), as Wayland windows do
        // a window with Kestrel's bar fits under it, and is centred in what the bar leaves
        let bar = if self.x11_ssd(&window) { crate::deco::BAR_H } else { 0 };
        if !(self.per_app || self.nested || self.touch) {
            let min = window.min_size().unwrap_or_default();
            size = crate::shell::fit_rect(Rectangle::new(area.loc, size), area, bar, fixed, min).size;
        }
        let under_bar = Rectangle::new((area.loc.x, area.loc.y + bar).into(), (area.size.w, (area.size.h - bar).max(0)).into());
        w.loc = crate::shell::centred_in(under_bar, size);
        if self.per_app {
            w.loc = (0, 0).into(); // its own Android window
        }
        if self.touch && !self.per_app && crate::shell::touch_maximizes_x11(window.is_transient_for().is_some(), fixed, window.window_type()) {
            // touch shell: a main window opens maximized in the area the bars leave
            w.loc = area.loc;
            size = area.size;
            let _ = window.set_maximized(true);
            w.set_state(smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::State::Maximized, true);
        }
        if self.nested && !self.nested_window_present() {
            // a nested desktop's compositor (GNOME's Mutter is an X11 window): the whole output
            w.loc = (0, 0).into();
            size = self.output_size();
            let _ = window.set_fullscreen(true);
            w.set_state(smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::State::Fullscreen, true);
        }
        let _ = window.configure(Rectangle::new(w.loc, size));
        let id = w.id;
        self.windows.push(w);
        // its own icon, before an app window opens (which fetches it)
        self.x11_icon(&window);
        // a window with Kestrel's bar (X11 windows that draw no frame of their own) is placed so
        // the bar is on screen
        let i = self.windows.len() - 1;
        let before = self.windows[i].loc;
        self.keep_bar_reachable(i, size);
        if self.windows[i].loc != before {
            let _ = window.configure(Rectangle::new(self.windows[i].loc, size));
        }
        self.keep_desktop_bottom();
        if self.per_app {
            // found by id: keeping the desktop at the bottom may have moved it
            if let Some(i) = self.windows.iter().position(|w| w.id == id) {
                self.open_app_window(i);
            }
        }
        self.x11_apply_early_state(&window);
        if let Some(s) = window.wl_surface() {
            self.focus(Some(&s));
        }
        self.mark_dirty();
    }

    fn property_notify(&mut self, _xwm: XwmId, window: X11Surface, property: smithay::xwayland::xwm::WmWindowProperty) {
        // the icon (a program changing it later; Smithay reports atoms it does not know as `Other`)
        if let smithay::xwayland::xwm::WmWindowProperty::Other(atom) = property {
            if self.xwayland.as_ref().and_then(|x| x.focus.as_ref()).is_some_and(|f| f.net_wm_icon == atom) {
                self.x11_icon_changed(window.window_id());
            }
        }
    }

    fn mapped_override_redirect_window(&mut self, _xwm: XwmId, window: X11Surface) {
        if let Some(x) = self.xwayland.as_mut() {
            if !x.override_redirect.contains(&window) {
                x.override_redirect.push(window);
            }
        }
        self.mark_dirty();
    }

    fn unmapped_window(&mut self, _xwm: XwmId, window: X11Surface) {
        // the X server dropped its focus with the window: a focus given to it again (a dialog
        // shown again) is sent again
        if let Some(x) = self.xwayland.as_mut() {
            if x.focused == Some(window.window_id()) {
                x.focused = None;
            }
        }
        if let Some(i) = self.x11_index(&window) {
            let id = self.windows[i].id;
            self.close_app_window(id);
            self.windows.remove(i);
            let top = self.next_focus();
            self.focus_hand_on(top.as_ref());
        }
        if let Some(x) = self.xwayland.as_mut() {
            x.override_redirect.retain(|w| w != &window);
            x.full_desktop.retain(|&id| id != window.window_id());
            x.early_state.retain(|e| e.0 != window.window_id());
            x.icon_due.retain(|&id| id != window.window_id());
        }
        if !window.is_override_redirect() {
            let _ = window.set_mapped(false);
        }
        self.mark_dirty();
    }

    fn destroyed_window(&mut self, xwm: XwmId, window: X11Surface) {
        self.unmapped_window(xwm, window);
    }

    fn configure_request(&mut self, _xwm: XwmId, window: X11Surface, _x: Option<i32>, _y: Option<i32>, w: Option<u32>, h: Option<u32>, _reorder: Option<Reorder>) {
        // size changes are granted, except in a per-app window, whose size is the Android
        // window's; the position stays the compositor's
        let mut g = window.geometry();
        let mut host = None;
        if let Some(i) = self.x11_index(&window) {
            g.loc = self.windows[i].loc;
            host = self.per_app.then(|| self.app_window_logical(self.windows[i].id)).flatten();
        }
        if let Some(w) = w {
            g.size.w = w as i32;
        }
        if let Some(h) = h {
            g.size.h = h as i32;
        }
        if let Some(size) = host {
            g.size = size;
        }
        // a desktop window that fills the output keeps the whole output
        if self.is_full_desktop(&window) {
            g = Rectangle::new((0, 0).into(), self.output_size());
        }
        let _ = window.configure(g);
    }

    fn configure_notify(&mut self, _xwm: XwmId, _window: X11Surface, _geometry: Rectangle<i32, Logical>, _above: Option<u32>) {
        self.mark_dirty();
    }

    fn maximize_request(&mut self, _xwm: XwmId, window: X11Surface) {
        match window.wl_surface() {
            Some(s) => self.set_maximized(&s, true),
            None => self.x11_early(&window, EarlyState::Maximized, true),
        }
    }
    fn unmaximize_request(&mut self, _xwm: XwmId, window: X11Surface) {
        match window.wl_surface() {
            Some(s) => self.set_maximized(&s, false),
            None => self.x11_early(&window, EarlyState::Maximized, false),
        }
    }
    fn fullscreen_request(&mut self, _xwm: XwmId, window: X11Surface) {
        match window.wl_surface() {
            Some(s) => self.set_fullscreen(&s, true),
            None => self.x11_early(&window, EarlyState::Fullscreen, true),
        }
    }
    fn unfullscreen_request(&mut self, _xwm: XwmId, window: X11Surface) {
        match window.wl_surface() {
            Some(s) => self.set_fullscreen(&s, false),
            None => self.x11_early(&window, EarlyState::Fullscreen, false),
        }
    }
    fn minimize_request(&mut self, _xwm: XwmId, window: X11Surface) {
        if let Some(s) = window.wl_surface() {
            self.set_minimized(&s, true);
        }
    }
    fn unminimize_request(&mut self, _xwm: XwmId, window: X11Surface) {
        if let Some(s) = window.wl_surface() {
            self.set_minimized(&s, false);
        }
    }

    fn resize_request(&mut self, _xwm: XwmId, window: X11Surface, _button: u32, edge: ResizeEdge) {
        use smithay::reexports::wayland_protocols::xdg::shell::server::xdg_toplevel::ResizeEdge as E;
        let e = match edge {
            ResizeEdge::Top => E::Top,
            ResizeEdge::Bottom => E::Bottom,
            ResizeEdge::Left => E::Left,
            ResizeEdge::Right => E::Right,
            ResizeEdge::TopLeft => E::TopLeft,
            ResizeEdge::TopRight => E::TopRight,
            ResizeEdge::BottomLeft => E::BottomLeft,
            ResizeEdge::BottomRight => E::BottomRight,
        };
        if let Some(s) = window.wl_surface() {
            self.start_resize(&s, e);
        }
    }

    fn move_request(&mut self, _xwm: XwmId, window: X11Surface, _button: u32) {
        if let Some(s) = window.wl_surface() {
            self.start_move(&s);
        }
    }

    // selections: the X side's clipboard and primary selection are the Wayland side's too
    fn allow_selection_access(&mut self, _xwm: XwmId, _selection: SelectionTarget) -> bool {
        // while an X11 window has the keyboard focus, or just had it; `xclip -o` run from a
        // Wayland terminal is the exception and reads nothing (a known limit)
        let now = (self.clock)();
        self.clipboard.x11_may_read(now)
    }

    fn send_selection(&mut self, _xwm: XwmId, selection: SelectionTarget, mime_type: String, fd: std::os::fd::OwnedFd) {
        self.serve_x11_read(selection, mime_type, fd);
    }

    fn new_selection(&mut self, _xwm: XwmId, selection: SelectionTarget, mime_types: Vec<String>) {
        self.x11_set(selection, mime_types);
    }

    fn cleared_selection(&mut self, _xwm: XwmId, selection: SelectionTarget) {
        self.x11_cleared(selection);
    }

    fn active_window_request(&mut self, _xwm: XwmId, window: X11Surface, _timestamp: u32, _current: Option<X11Surface>) {
        // the desktop asking to be active neither rises nor takes the keyboard from an app
        if self.x11_index(&window).is_some_and(|i| is_desktop_bg(&self.windows[i])) {
            return;
        }
        if let Some(s) = window.wl_surface() {
            self.raise(&s);
            self.focus(Some(&s));
        }
    }
}

/// The keyboard grabs X11 programs hold (XGrabKeyboard), as Xwayland tells them. The focus is left alone, Xwayland hands the
/// keys to the right program itself; they only keep the desktop's shortcuts off the keys (input.rs).
pub(crate) struct X11Grabs {
    _global: XWaylandKeyboardGrabState,
    held: Vec<ZwpXwaylandKeyboardGrabV1>,
}

impl X11Grabs {
    pub fn new(dh: &DisplayHandle) -> Self {
        X11Grabs { _global: XWaylandKeyboardGrabState::new::<Kestrel>(dh), held: Vec::new() }
    }

    /// Whether an X11 program grabs the keys that go to `focus`.
    pub fn hold(&mut self, focus: &WlSurface) -> bool {
        self.held.retain(|g| g.is_alive());
        self.held.iter().any(|g| g.id().same_client_as(&focus.id()))
    }
}

impl XWaylandKeyboardGrabHandler for Kestrel {
    fn grab(&mut self, _surface: WlSurface, _seat: Seat<Self>, grab: XWaylandKeyboardGrab<Self>) {
        self.x11_grabs.held.retain(|g| g.is_alive());
        self.x11_grabs.held.push(grab.grab().clone());
    }
    fn keyboard_focus_for_xsurface(&self, surface: &WlSurface) -> Option<WlSurface> {
        Some(surface.clone())
    }
}

impl XWaylandShellHandler for Kestrel {
    fn xwayland_shell_state(&mut self) -> &mut XWaylandShellState {
        &mut self.xwayland_shell
    }

    fn surface_associated(&mut self, _xwm: XwmId, wl_surface: WlSurface, window: X11Surface) {
        // a window mapped before its surface arrived gets focus now
        if let Some(i) = self.x11_index(&window) {
            if i + 1 == self.windows.len() {
                self.focus(Some(&wl_surface));
            }
        }
        self.x11_apply_early_state(&window);
        self.mark_dirty();
    }
}

#[cfg(test)]
mod desktop_tests {
    use super::{apply_overlay, desktop_takes_output, desktop_to_bottom, early_state_wanted, EarlyState};

    #[test]
    fn early_state_the_last_request_of_a_state_counts() {
        use EarlyState::{Fullscreen as F, Maximized as M};
        // nothing asked: nothing to apply
        assert_eq!(early_state_wanted(&[], F), None);
        // set before the map (taken at the map request) or requested right after it
        assert_eq!(early_state_wanted(&[(F, true)], F), Some(true));
        // the last request of that state counts; another state's requests do not
        assert_eq!(early_state_wanted(&[(F, true), (M, true), (F, false)], F), Some(false));
        assert_eq!(early_state_wanted(&[(F, true), (M, true), (F, false)], M), Some(true));
        assert_eq!(early_state_wanted(&[(F, true)], M), None);
    }

    #[test]
    fn only_the_desktop_itself_takes_the_whole_output() {
        let out = (1691, 1056).into();
        // the first desktop window, whatever it asks for
        assert!(desktop_takes_output(true, (200, 300).into(), out));
        // a later one asking for about the output's size
        assert!(desktop_takes_output(false, (1691, 1056).into(), out));
        assert!(desktop_takes_output(false, (1300, 800).into(), out));
        // a widget of the desktop type (conky) keeps its size
        assert!(!desktop_takes_output(false, (300, 600).into(), out));
        assert!(!desktop_takes_output(false, (1691, 400).into(), out));
    }

    #[test]
    fn desktop_windows_go_under_the_others_in_order() {
        // (name, is the desktop)
        let mut v = vec![("a", false), ("bg", true), ("b", false), ("c", false)];
        desktop_to_bottom(&mut v, |w| w.1);
        assert_eq!(v.iter().map(|w| w.0).collect::<Vec<_>>(), ["bg", "a", "b", "c"]);
        // a raise (the desktop moved to the top) is undone
        let bg = v.remove(0);
        v.push(bg);
        desktop_to_bottom(&mut v, |w| w.1);
        assert_eq!(v.iter().map(|w| w.0).collect::<Vec<_>>(), ["bg", "a", "b", "c"]);
        // nothing to move
        let mut none = vec![("a", false), ("b", false)];
        desktop_to_bottom(&mut none, |w| w.1);
        assert_eq!(none, [("a", false), ("b", false)]);
    }

    #[test]
    fn overlay_sets_replaces_and_removes() {
        let base = vec![("A".to_string(), "1".to_string()), ("B".to_string(), "2".to_string()), ("C".to_string(), "3".to_string())];
        let out = apply_overlay(base, "# comment\nA=9\n-B\n\nD=4\n-NOPE\n");
        let names: Vec<_> = out.iter().map(|(k, v)| format!("{k}={v}")).collect();
        assert_eq!(names, ["C=3", "A=9", "D=4"]);
    }

    #[test]
    fn shipped_venus_overlay_leaves_the_venus_set() {
        let overlay = include_str!("../../guest/session/environment.venus");
        let base = include_str!("../../guest/session/environment");
        let base: Vec<_> = base.lines().map(str::trim).filter(|l| !l.is_empty() && !l.starts_with('#') && !l.starts_with('-'))
            .filter_map(|l| l.split_once('=').map(|(k, v)| (k.to_string(), v.to_string()))).collect();
        let mut with_kwin = base.clone();
        with_kwin.push(("KWIN_RENDER_NODES".into(), "/dev/dri/renderD128".into()));
        let out = apply_overlay(with_kwin, overlay);
        let get = |n: &str| out.iter().find(|(k, _)| k == n).map(|(_, v)| v.as_str());
        assert_eq!(get("VK_DRIVER_FILES"), Some("/opt/kestrel/mesa/share/vulkan/icd.d/virtio_icd.aarch64.json"));
        assert_eq!(get("VTEST_SOCKET_NAME"), Some("/run/kestrel/venus-vtest"));
        assert_eq!(get("VN_PERF"), Some("no_fence_feedback"));
        assert_eq!(get("MESA_VK_WSI_DEBUG"), Some("sw"));
        assert_eq!(get("KESTREL_ALLOC_SOCKET"), None);
        assert_eq!(get("KWIN_RENDER_NODES"), None);
        assert_eq!(get("GALLIUM_DRIVER"), Some("zink"));
        assert!(get("LD_LIBRARY_PATH").unwrap().starts_with("/opt/kestrel/mesa/lib/aarch64-linux-gnu"));
    }
}
