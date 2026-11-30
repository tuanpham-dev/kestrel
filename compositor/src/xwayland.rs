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
    reexports::{
        calloop::{generic::Generic, Interest, LoopHandle, Mode, PostAction},
        wayland_server::protocol::wl_surface::WlSurface,
    },
    utils::{Logical, Rectangle},
    wayland::{
        selection::SelectionTarget,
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
}

pub struct XwaylandState {
    pub child: Option<Child>,
    pub wm: Option<X11Wm>,
    /// The X display's socket on the host's side of the guest's /tmp (typing opens its own connection).
    pub sock: std::path::PathBuf,
    /// Override-redirect windows (menus, tooltips): drawn above windows at their own position.
    pub override_redirect: Vec<X11Surface>,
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

/// Starts Xwayland on display :0 inside the guest. The window manager connects when it is ready.
pub fn start_xwayland(state: &mut Kestrel, handle: &LoopHandle<'static, Kestrel>, g: &GuestLaunch, gpu: bool) -> std::io::Result<()> {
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
    if gpu {
        cmd.arg("--gpu");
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
    if gpu {
        cmd.envs(guest_env(&g.rootfs).into_iter().filter(|(k, _)| k != "WAYLAND_DISPLAY"));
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
    state.xwayland = Some(XwaylandState { child: Some(child), wm: None, sock: sock.clone(), override_redirect: Vec::new() });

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

impl Kestrel {
    fn x11_index(&self, w: &X11Surface) -> Option<usize> {
        self.windows.iter().position(|x| x.is_x11(w))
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
        let mut size = window.geometry().size;
        let mut w = Window::new(Kind::X11(window.clone()));
        w.mapped = true;
        w.workspace = self.workspaces.active;
        let area = self.usable_area();
        w.loc = (area.loc.x + ((area.size.w - size.w) / 2).max(0), area.loc.y + ((area.size.h - size.h) / 2).max(0)).into();
        if self.per_app {
            w.loc = (0, 0).into(); // its own Android window
        }
        let fixed = matches!((window.min_size(), window.max_size()), (Some(a), Some(b)) if a == b && b.w > 0);
        if self.touch && !self.per_app && window.is_transient_for().is_none() && !fixed
            && matches!(window.window_type(), None | Some(smithay::xwayland::xwm::WmWindowType::Normal))
        {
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
        self.windows.push(w);
        if self.per_app {
            let last = self.windows.len() - 1;
            self.open_app_window(last);
        }
        if let Some(s) = window.wl_surface() {
            self.focus(Some(&s));
        }
        self.mark_dirty();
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
        if let Some(i) = self.x11_index(&window) {
            let id = self.windows[i].id;
            self.close_app_window(id);
            self.windows.remove(i);
            let top = self.next_focus();
            self.focus_hand_on(top.as_ref());
        }
        if let Some(x) = self.xwayland.as_mut() {
            x.override_redirect.retain(|w| w != &window);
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
        let _ = window.configure(g);
    }

    fn configure_notify(&mut self, _xwm: XwmId, _window: X11Surface, _geometry: Rectangle<i32, Logical>, _above: Option<u32>) {
        self.mark_dirty();
    }

    fn maximize_request(&mut self, _xwm: XwmId, window: X11Surface) {
        if let Some(s) = window.wl_surface() {
            self.set_maximized(&s, true);
        }
    }
    fn unmaximize_request(&mut self, _xwm: XwmId, window: X11Surface) {
        if let Some(s) = window.wl_surface() {
            self.set_maximized(&s, false);
        }
    }
    fn fullscreen_request(&mut self, _xwm: XwmId, window: X11Surface) {
        if let Some(s) = window.wl_surface() {
            self.set_fullscreen(&s, true);
        }
    }
    fn unfullscreen_request(&mut self, _xwm: XwmId, window: X11Surface) {
        if let Some(s) = window.wl_surface() {
            self.set_fullscreen(&s, false);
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
        if let Some(s) = window.wl_surface() {
            self.raise(&s);
            self.focus(Some(&s));
        }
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
        self.mark_dirty();
    }
}
