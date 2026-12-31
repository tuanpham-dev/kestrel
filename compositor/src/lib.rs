//! Kestrel's Wayland compositor.
//!
//! `state` holds the protocol states and the window stack; after each applied commit it builds a
//! [`scene::Scene`] (back-to-front layers) and hands it to a [`backend::Backend`]. The Android
//! backend maps layers to `ASurfaceControl`s; the `headless` backend records them for tests.

#[cfg(target_os = "android")]
mod android;
pub mod alloc;
pub mod backend;
pub mod clipboard;
pub mod deco;
pub mod desktop_mode;
pub mod dmabuf_cpu;
pub mod ime;
pub mod nested;
pub mod pace;
pub mod foreign_toplevel;
pub mod gesture;
pub mod input;
pub mod keylabels;
pub mod pan;
pub mod pointer_lock;
pub mod protocols;
pub mod scene;
pub mod screencopy;
pub mod tablet;
pub mod user_shortcuts;
#[cfg(target_os = "android")]
pub mod video;
pub mod shell;
pub mod state;
pub mod switcher;
pub mod switcher_draw;
pub mod switcher_feed;
pub mod window;
pub mod workspaces;
pub mod xwayland;

use std::{sync::Arc, time::Duration};

use smithay::reexports::{
    calloop::{generic::Generic, EventLoop, Interest, LoopSignal, Mode, PostAction},
    wayland_server::Display,
};

pub use state::{ClientState, Kestrel};

/// A compositor with its event loop. `run` dispatches until `signal().stop()`.
pub struct Server {
    pub event_loop: EventLoop<'static, Kestrel>,
    pub state: Kestrel,
    /// When the window bookkeeping (task list, app window titles) last ran, and the window
    /// count then (not on every frame).
    housekeeping: (std::time::Instant, usize),
    housekeeping_pending: bool,
}

impl Server {
    pub fn new(backend: Box<dyn backend::Backend>) -> Result<Server, Box<dyn std::error::Error>> {
        let event_loop: EventLoop<Kestrel> = EventLoop::try_new()?;
        let display: Display<Kestrel> = Display::new()?;
        let wake = backend.wake_fd();
        let mut state = Kestrel::new(&display.handle(), backend);
        state.set_loop_handle(event_loop.handle());
        if let Some(fd) = wake {
            // SAFETY: the backend owns the fd and outlives the event loop's use of it
            let fd = unsafe { std::os::fd::BorrowedFd::borrow_raw(fd) };
            let fd = fd.try_clone_to_owned()?;
            event_loop.handle().insert_source(Generic::new(fd, Interest::READ, Mode::Level), |_, _, state: &mut Kestrel| {
                state.dispatch_backend();
                Ok(PostAction::Continue)
            })?;
        }
        event_loop.handle().insert_source(Generic::new(display, Interest::READ, Mode::Level), |_, display, state| {
            // SAFETY: the display is not dropped while the event loop runs
            // an error here is one client's (it is disconnected); the compositor keeps serving the rest
            if let Err(e) = unsafe { display.get_mut().dispatch_clients(state) } {
                log::error!("dispatching clients: {e}");
            }
            Ok(PostAction::Continue)
        })?;
        Ok(Server { event_loop, state, housekeeping: (std::time::Instant::now(), usize::MAX), housekeeping_pending: false })
    }

    /// Adds a client connected over an already-open Unix socket.
    pub fn add_client(&mut self, stream: std::os::unix::net::UnixStream) -> std::io::Result<()> {
        self.state.dh.insert_client(stream, Arc::new(ClientState::default())).map(|_| ()).map_err(std::io::Error::other)
    }

    /// Listens on `$XDG_RUNTIME_DIR/<name>`.
    pub fn listen(&mut self, name: &str) -> Result<(), Box<dyn std::error::Error>> {
        let socket = smithay::wayland::socket::ListeningSocketSource::with_name(name)?;
        self.event_loop.handle().insert_source(socket, |stream, _, state: &mut Kestrel| {
            if let Err(e) = state.dh.insert_client(stream, Arc::new(ClientState::default())) {
                log::warn!("insert_client: {e}");
            }
        })?;
        Ok(())
    }

    /// Starts Xwayland inside the guest; X11 apps can connect to :0 once it is ready.
    pub fn start_xwayland(&mut self, guest: &xwayland::GuestLaunch, driver: backend::Driver) -> std::io::Result<()> {
        let handle = self.event_loop.handle();
        xwayland::start_xwayland(&mut self.state, &handle, guest, driver)
    }

    pub fn signal(&self) -> LoopSignal {
        self.event_loop.get_signal()
    }

    /// One iteration: dispatch client requests, present if anything changed, flush events.
    pub fn dispatch(&mut self, timeout: Option<Duration>) -> std::io::Result<()> {
        let mut timeout = if self.state.waiting() { Some(timeout.map_or(Duration::from_millis(16), |t| t.min(Duration::from_millis(16)))) } else { timeout };
        // a skipped bookkeeping pass runs when its 100 ms are up, even if nothing else wakes us
        if self.housekeeping_pending {
            let left = Duration::from_millis(100).saturating_sub(self.housekeeping.0.elapsed());
            timeout = Some(timeout.map_or(left, |t| t.min(left)));
        }
        self.event_loop.dispatch(timeout, &mut self.state)?;
        // a text field enabled bare in this dispatch is shown now (ime.rs)
        self.state.ime_flush();
        self.state.sync_x11_work_area();
        // a pointer constraint removed in this dispatch (pointer_lock.rs)
        self.state.constraint_flush();
        // the window bookkeeping reads every window's title and state: at once when windows come
        // or go, else at most every 100 ms on a paced (real) display, where a client drawing at
        // 120 fps would otherwise run it a few hundred times a second
        let count = self.state.window_count();
        let paced = self.state.paced();
        if !paced || count != self.housekeeping.1 || self.housekeeping.0.elapsed() >= Duration::from_millis(100) {
            self.housekeeping = (std::time::Instant::now(), count);
            self.housekeeping_pending = false;
            self.state.refresh_foreign_toplevels();
            self.state.refresh_app_window_titles();
            self.state.reopen_app_windows();
            // the window switcher's helper in the session hears of new, gone and retitled windows
            if self.state.switcher_wanted() {
                self.state.switcher_publish();
            }
        } else {
            self.housekeeping_pending = true;
        }
        // a switch under way follows windows that opened, closed or changed title
        self.state.switcher_sync();
        self.state.apply_pending_focus();
        self.state.nested_report_focus();
        self.state.flush_clipboard();
        self.state.render_if_dirty();
        self.state.dh.flush_clients()?;
        Ok(())
    }
}
