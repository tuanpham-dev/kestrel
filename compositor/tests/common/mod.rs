//! Test harness: a compositor with the headless backend on its own thread, and a small
//! wayland-client application with the objects the protocol tests need.
#![allow(dead_code)]

use std::{
    os::{
        fd::{AsFd, FromRawFd, OwnedFd},
        unix::net::UnixStream,
    },
    sync::{mpsc, Arc, Mutex},
    thread,
    time::Duration,
};

use kestrel_compositor::{backend::headless::{Headless, Record}, scene::Scene, Kestrel, Server};
use wayland_client::{
    event_created_child,
    globals::{registry_queue_init, GlobalListContents},
    protocol::{
        wl_buffer, wl_callback, wl_compositor, wl_data_device, wl_data_device_manager, wl_data_offer, wl_data_source,
        wl_keyboard, wl_output, wl_pointer, wl_registry, wl_touch, wl_seat, wl_shm, wl_shm_pool, wl_subcompositor, wl_subsurface,
        wl_surface,
    },
    Connection, Dispatch, EventQueue, Proxy, QueueHandle,
};
use wayland_protocols::{
    wp::viewporter::client::{wp_viewport, wp_viewporter},
    xdg::shell::client::{xdg_popup, xdg_positioner, xdg_surface, xdg_toplevel, xdg_wm_base},
};

type Cmd = Box<dyn FnOnce(&mut Kestrel) + Send>;

pub struct TestServer {
    cmds: mpsc::Sender<(Cmd, mpsc::Sender<()>)>,
    clients: mpsc::Sender<UnixStream>,
    pub record: Arc<Mutex<Record>>,
    stop: Arc<std::sync::atomic::AtomicBool>,
    thread: Option<thread::JoinHandle<()>>,
}

impl TestServer {
    pub fn start() -> TestServer {
        let (ctx, crx) = mpsc::channel::<(Cmd, mpsc::Sender<()>)>();
        let (stx, srx) = mpsc::channel::<UnixStream>();
        let (rtx, rrx) = mpsc::channel();
        let stop = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let stop2 = stop.clone();
        let thread = thread::spawn(move || {
            let (backend, record) = Headless::new(1280, 800);
            let mut server = Server::new(Box::new(backend)).unwrap();
            rtx.send(record).unwrap();
            while !stop2.load(std::sync::atomic::Ordering::Relaxed) {
                while let Ok(s) = srx.try_recv() {
                    server.add_client(s).unwrap();
                }
                while let Ok((cmd, done)) = crx.try_recv() {
                    cmd(&mut server.state);
                    server.state.dh.flush_clients().unwrap();
                    let _ = done.send(());
                }
                server.dispatch(Some(Duration::from_millis(2))).unwrap();
            }
        });
        let record = rrx.recv().unwrap();
        TestServer { cmds: ctx, clients: stx, record, stop, thread: Some(thread) }
    }

    /// Runs `f` on the compositor thread and waits for it.
    pub fn run(&self, f: impl FnOnce(&mut Kestrel) + Send + 'static) {
        let (tx, rx) = mpsc::channel();
        self.cmds.send((Box::new(f), tx)).unwrap();
        rx.recv_timeout(Duration::from_secs(5)).expect("compositor command timed out");
    }

    pub fn connect(&self) -> Client {
        let (a, b) = UnixStream::pair().unwrap();
        self.clients.send(a).unwrap();
        Client::new(Connection::from_socket(b).unwrap())
    }

    pub fn ime_events(&self) -> Vec<kestrel_compositor::ime::ImeEvent> {
        self.record.lock().unwrap().ime_events.clone()
    }

    pub fn window_events(&self) -> Vec<kestrel_compositor::backend::WindowEvent> {
        self.record.lock().unwrap().window_events.clone()
    }

    pub fn captures(&self) -> Vec<Option<u32>> {
        self.record.lock().unwrap().captures.clone()
    }
    pub fn focus_apps(&self) -> Vec<(String, String, u8)> {
        self.record.lock().unwrap().focus_apps.clone()
    }
    pub fn gestures(&self) -> Vec<kestrel_compositor::backend::GestureEvent> {
        self.record.lock().unwrap().gestures.clone()
    }
    pub fn host_cursors(&self) -> Vec<Option<&'static str>> {
        self.record.lock().unwrap().host_cursors.clone()
    }
    pub fn cursor_images(&self) -> Vec<kestrel_compositor::backend::CursorImage> {
        self.record.lock().unwrap().cursor_images.clone()
    }

    /// The headless display changes size (the Activity's window rotated or resized); the output follows.
    pub fn set_size(&self, width: i32, height: i32) {
        self.run(move |k| {
            k.with_backend(|b| b.as_any().downcast_mut::<Headless>().expect("headless backend").set_size(width, height));
        });
    }

    pub fn last_scene(&self) -> Scene {
        self.record.lock().unwrap().scenes.last().cloned().unwrap_or_default()
    }
}

impl Drop for TestServer {
    fn drop(&mut self) {
        self.stop.store(true, std::sync::atomic::Ordering::Relaxed);
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

#[derive(Default)]
pub struct App {
    pub configures: Vec<(u32, u32)>,          // xdg_surface protocol id, serial
    pub toplevel_sizes: Vec<(u32, i32, i32)>, // xdg_toplevel id, width, height
    pub popup_configures: Vec<(u32, i32, i32, i32, i32)>,
    pub released: Vec<u32>, // wl_buffer ids
    pub keyboard_enter: Vec<u32>, // wl_surface ids
    pub offers: Vec<(wl_data_offer::WlDataOffer, Vec<String>)>,
    pub selection: Option<wl_data_offer::WlDataOffer>,
    pub selection_events: u32,
    pub source_payload: Vec<u8>,
    pub source_sends: Vec<String>,
    pub done_callbacks: u32,
    pub decoration_modes: Vec<u32>,
    pub preferred_scales: Vec<u32>,
    pub layer_configures: Vec<(u32, u32, u32)>, // serial, w, h
    pub presented: u32,
    pub discarded: u32,
    pub inhibitor_active: u32,
    pub activation_tokens: Vec<String>,
    /// wl_keyboard keymap events received.
    pub keymaps: usize,
    pub keys: Vec<(u32, bool)>,                 // evdev code, pressed
    /// The keys each wl_keyboard.enter said were held (evdev codes), in order.
    pub enter_keys: Vec<Vec<u32>>,
    /// wl_keyboard.modifiers: depressed, latched, locked, group, in order.
    pub modifiers: Vec<(u32, u32, u32, u32)>,
    /// wl_keyboard.leave events received.
    pub keyboard_leaves: usize,
    pub pointer_enter: Vec<(u32, f64, f64)>,    // surface id, x, y
    pub pointer_motion: Vec<(f64, f64)>,
    pub buttons: Vec<(u32, bool)>,
    pub axis: Vec<(u32, f64)>,                  // axis, value
    pub axis_v120: Vec<(u32, i32)>,
    pub touch: Vec<(String, i32, f64, f64)>,    // down/motion/up, id, x, y
    /// wl_touch.frame events received.
    pub touch_frames: usize,
    /// wl_touch.cancel events received.
    pub touch_cancels: usize,
    pub popup_done: u32,
    pub pointer_enter_serial: u32,
    /// Tablet tool events, as short strings ("in", "down", "pressure 32768", "frame").
    pub tablet_events: Vec<String>,
    /// zwp_text_input_v3 events, as short strings ("enter", "commit Some(\"x\")", "done").
    pub text_input_events: Vec<String>,
    /// wl_output modes announced: width, height, refresh (mHz).
    pub output_modes: Vec<(i32, i32, i32)>,
    /// wl_output.mode flags (current 1, preferred 2), one per `output_modes` entry.
    pub output_mode_flags: Vec<u32>,
    /// wl_output.done events received: the wl_output's protocol id each time.
    pub output_dones: Vec<u32>,
    /// zxdg_output_v1 logical sizes announced.
    pub xdg_output_sizes: Vec<(i32, i32)>,
    /// Serial of the last button press (for start_drag).
    pub button_serial: u32,
    /// Serial of the last touch down (for start_drag).
    pub touch_serial: u32,
    /// Drag and drop seen by this client's data device: surfaces entered, drops.
    pub dnd_enters: Vec<u32>,
    pub dnd_drops: usize,
    /// Data source events: "performed", "finished", "cancelled".
    pub source_events: Vec<&'static str>,
    pub toplevel_states: Vec<(u32, Vec<u32>)>,
    pub closes: Vec<u32>,
    /// wlr foreign toplevel handles: (handle, title, app_id, states, closed)
    /// zwp_relative_pointer_v1 motion (dx, dy) and lock/confine events ("locked", "unlocked", "confined", "unconfined").
    pub relative: Vec<(f64, f64)>,
    pub constraint_events: Vec<&'static str>,
    pub ftl: Vec<(wayland_protocols_wlr::foreign_toplevel::v1::client::zwlr_foreign_toplevel_handle_v1::ZwlrForeignToplevelHandleV1, String, String, Vec<u32>, bool)>,
    /// Events of any kind on those handles.
    pub ftl_events: usize,
}

pub struct Client {
    pub conn: Connection,
    pub queue: EventQueue<App>,
    pub qh: QueueHandle<App>,
    pub app: App,
    pub compositor: wl_compositor::WlCompositor,
    pub subcompositor: wl_subcompositor::WlSubcompositor,
    pub shm: wl_shm::WlShm,
    pub wm: xdg_wm_base::XdgWmBase,
    pub seat: wl_seat::WlSeat,
    pub ddm: wl_data_device_manager::WlDataDeviceManager,
    pub viewporter: wp_viewporter::WpViewporter,
    pub globals: Vec<String>,
    pub registry: wayland_client::globals::GlobalList,
    pub pointer: wl_pointer::WlPointer,
    pub output: wl_output::WlOutput,
    /// The seat's touch (a test releases it to be a client without touch).
    pub touch: wl_touch::WlTouch,
}

pub struct Toplevel {
    pub surface: wl_surface::WlSurface,
    pub xdg: xdg_surface::XdgSurface,
    pub toplevel: xdg_toplevel::XdgToplevel,
}

impl Client {
    /// Acks the latest configure and commits a buffer of the size it asked for (or `fallback`).
    pub fn follow_configure(&mut self, t: &Toplevel, fallback: (i32, i32)) {
        let serial = self.last_configure(&t.xdg).unwrap();
        t.xdg.ack_configure(serial);
        let id = t.toplevel.id().protocol_id();
        let (w, h) = self.app.toplevel_sizes.iter().rev().find(|s| s.0 == id).map(|s| (s.1, s.2)).filter(|s| s.0 > 0).unwrap_or(fallback);
        let b = self.buffer(w, h, 0xff);
        t.surface.attach(Some(&b), 0, 0);
        t.surface.commit();
        self.roundtrip();
    }

    pub fn states_of(&self, t: &Toplevel) -> Vec<u32> {
        let id = t.toplevel.id().protocol_id();
        self.app.toplevel_states.iter().rev().find(|s| s.0 == id).map(|s| s.1.clone()).unwrap_or_default()
    }

    fn new(conn: Connection) -> Client {
        let (globals, mut queue) = registry_queue_init::<App>(&conn).unwrap();
        let qh = queue.handle();
        let names = globals.contents().clone_list().into_iter().map(|g| g.interface).collect();
        let compositor = globals.bind(&qh, 4..=6, ()).unwrap();
        let subcompositor = globals.bind(&qh, 1..=1, ()).unwrap();
        let shm = globals.bind(&qh, 1..=1, ()).unwrap();
        let wm = globals.bind(&qh, 1..=6, ()).unwrap();
        let seat: wl_seat::WlSeat = globals.bind(&qh, 1..=9, ()).unwrap();
        let ddm = globals.bind(&qh, 3..=3, ()).unwrap();
        let viewporter = globals.bind(&qh, 1..=1, ()).unwrap();
        let output: wl_output::WlOutput = globals.bind(&qh, 1..=4, ()).unwrap();
        seat.get_keyboard(&qh, ());
        let touch = seat.get_touch(&qh, ());
        let pointer = seat.get_pointer(&qh, ());
        let mut app = App::default();
        queue.roundtrip(&mut app).unwrap();
        Client { conn, queue, qh, app, compositor, subcompositor, shm, wm, seat, ddm, viewporter, globals: names, registry: globals, pointer, output, touch }
    }

    pub fn roundtrip(&mut self) {
        self.queue.roundtrip(&mut self.app).unwrap();
    }

    /// A roundtrip that may end in a protocol error (returned as its message).
    pub fn try_roundtrip(&mut self) -> Result<(), String> {
        self.queue.roundtrip(&mut self.app).map(|_| ()).map_err(|e| e.to_string())
    }

    /// A `w`×`h` XRGB8888 shm buffer filled with `color`.
    pub fn buffer(&mut self, w: i32, h: i32, color: u32) -> wl_buffer::WlBuffer {
        let size = (w * h * 4) as usize;
        let fd = unsafe {
            let fd = libc::memfd_create(c"kestrel-test".as_ptr(), libc::MFD_CLOEXEC);
            assert!(fd >= 0);
            assert_eq!(libc::ftruncate(fd, size as i64), 0);
            let p = libc::mmap(std::ptr::null_mut(), size, libc::PROT_READ | libc::PROT_WRITE, libc::MAP_SHARED, fd, 0) as *mut u32;
            for i in 0..(w * h) as usize {
                *p.add(i) = color;
            }
            libc::munmap(p as *mut _, size);
            OwnedFd::from_raw_fd(fd)
        };
        let pool = self.shm.create_pool(fd.as_fd(), size as i32, &self.qh, ());
        let b = pool.create_buffer(0, w, h, w * 4, wl_shm::Format::Xrgb8888, &self.qh, ());
        pool.destroy();
        b
    }

    /// An empty `w`×`h` XRGB8888 shm buffer and its mapping (kept for the test's lifetime).
    pub fn buffer_mapped(&mut self, w: i32, h: i32) -> (wl_buffer::WlBuffer, &'static [u8]) {
        let size = (w * h * 4) as usize;
        let (fd, map) = unsafe {
            let fd = libc::memfd_create(c"kestrel-test".as_ptr(), libc::MFD_CLOEXEC);
            assert_eq!(libc::ftruncate(fd, size as i64), 0);
            let p = libc::mmap(std::ptr::null_mut(), size, libc::PROT_READ | libc::PROT_WRITE, libc::MAP_SHARED, fd, 0) as *const u8;
            (OwnedFd::from_raw_fd(fd), std::slice::from_raw_parts(p, size))
        };
        let pool = self.shm.create_pool(fd.as_fd(), size as i32, &self.qh, ());
        let b = pool.create_buffer(0, w, h, w * 4, wl_shm::Format::Xrgb8888, &self.qh, ());
        pool.destroy();
        (b, map)
    }

    pub fn last_configure(&self, xdg: &xdg_surface::XdgSurface) -> Option<u32> {
        let id = xdg.id().protocol_id();
        self.app.configures.iter().rev().find(|(i, _)| *i == id).map(|(_, s)| *s)
    }

    /// Creates a toplevel, does the initial configure dance and maps it with a buffer.
    pub fn map_toplevel(&mut self, w: i32, h: i32, color: u32) -> Toplevel {
        self.map_toplevel_with(w, h, color, |_| {})
    }

    /// As [`Client::map_toplevel`], with `setup` run on the toplevel before its first commit.
    pub fn map_toplevel_with(&mut self, w: i32, h: i32, color: u32, setup: impl FnOnce(&xdg_toplevel::XdgToplevel)) -> Toplevel {
        let surface = self.compositor.create_surface(&self.qh, ());
        let xdg = self.wm.get_xdg_surface(&surface, &self.qh, ());
        let toplevel = xdg.get_toplevel(&self.qh, ());
        setup(&toplevel);
        surface.commit();
        self.roundtrip();
        let serial = self.last_configure(&xdg).expect("initial configure");
        xdg.ack_configure(serial);
        let b = self.buffer(w, h, color);
        surface.attach(Some(&b), 0, 0);
        surface.damage_buffer(0, 0, w, h);
        surface.commit();
        self.roundtrip();
        Toplevel { surface, xdg, toplevel }
    }
}

impl Dispatch<wl_registry::WlRegistry, GlobalListContents> for App {
    fn event(_: &mut Self, _: &wl_registry::WlRegistry, _: wl_registry::Event, _: &GlobalListContents, _: &Connection, _: &QueueHandle<Self>) {}
}
impl Dispatch<xdg_wm_base::XdgWmBase, ()> for App {
    fn event(_: &mut Self, wm: &xdg_wm_base::XdgWmBase, e: xdg_wm_base::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let xdg_wm_base::Event::Ping { serial } = e {
            wm.pong(serial);
        }
    }
}
impl Dispatch<xdg_surface::XdgSurface, ()> for App {
    fn event(app: &mut Self, s: &xdg_surface::XdgSurface, e: xdg_surface::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let xdg_surface::Event::Configure { serial } = e {
            app.configures.push((s.id().protocol_id(), serial));
        }
    }
}
impl Dispatch<xdg_toplevel::XdgToplevel, ()> for App {
    fn event(app: &mut Self, t: &xdg_toplevel::XdgToplevel, e: xdg_toplevel::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        match e {
            xdg_toplevel::Event::Configure { width, height, states } => {
                app.toplevel_sizes.push((t.id().protocol_id(), width, height));
                let st = states.chunks_exact(4).map(|c| u32::from_ne_bytes([c[0], c[1], c[2], c[3]])).collect();
                app.toplevel_states.push((t.id().protocol_id(), st));
            }
            xdg_toplevel::Event::Close => app.closes.push(t.id().protocol_id()),
            _ => {}
        }
    }
}
impl Dispatch<xdg_popup::XdgPopup, ()> for App {
    fn event(app: &mut Self, p: &xdg_popup::XdgPopup, e: xdg_popup::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        match e {
            xdg_popup::Event::Configure { x, y, width, height } => app.popup_configures.push((p.id().protocol_id(), x, y, width, height)),
            xdg_popup::Event::PopupDone => app.popup_done += 1,
            _ => {}
        }
    }
}
impl Dispatch<wl_buffer::WlBuffer, ()> for App {
    fn event(app: &mut Self, b: &wl_buffer::WlBuffer, e: wl_buffer::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let wl_buffer::Event::Release = e {
            app.released.push(b.id().protocol_id());
        }
    }
}
impl Dispatch<wl_keyboard::WlKeyboard, ()> for App {
    fn event(app: &mut Self, _: &wl_keyboard::WlKeyboard, e: wl_keyboard::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        match e {
            wl_keyboard::Event::Enter { surface, keys, .. } => {
                app.keyboard_enter.push(surface.id().protocol_id());
                app.enter_keys.push(keys.chunks_exact(4).map(|c| u32::from_ne_bytes([c[0], c[1], c[2], c[3]])).collect());
            }
            wl_keyboard::Event::Leave { .. } => app.keyboard_leaves += 1,
            wl_keyboard::Event::Modifiers { mods_depressed, mods_latched, mods_locked, group, .. } => app.modifiers.push((mods_depressed, mods_latched, mods_locked, group)),
            wl_keyboard::Event::Key { key, state, .. } => app.keys.push((key, state == wayland_client::WEnum::Value(wl_keyboard::KeyState::Pressed))),
            wl_keyboard::Event::Keymap { .. } => app.keymaps += 1,
            _ => {}
        }
    }
}
impl Dispatch<wl_pointer::WlPointer, ()> for App {
    fn event(app: &mut Self, _: &wl_pointer::WlPointer, e: wl_pointer::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        match e {
            wl_pointer::Event::Enter { serial, surface, surface_x, surface_y } => {
                app.pointer_enter_serial = serial;
                app.pointer_enter.push((surface.id().protocol_id(), surface_x, surface_y));
            }
            wl_pointer::Event::Motion { surface_x, surface_y, .. } => app.pointer_motion.push((surface_x, surface_y)),
            wl_pointer::Event::Button { button, state, serial, .. } => {
                let pressed = state == wayland_client::WEnum::Value(wl_pointer::ButtonState::Pressed);
                if pressed {
                    app.button_serial = serial;
                }
                app.buttons.push((button, pressed))
            }
            wl_pointer::Event::Axis { axis, value, .. } => app.axis.push((u32::from(axis), value)),
            wl_pointer::Event::AxisValue120 { axis, value120 } => app.axis_v120.push((u32::from(axis), value120)),
            _ => {}
        }
    }
}
impl Dispatch<wl_touch::WlTouch, ()> for App {
    fn event(app: &mut Self, _: &wl_touch::WlTouch, e: wl_touch::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        match e {
            wl_touch::Event::Down { id, x, y, serial, .. } => {
                app.touch_serial = serial;
                app.touch.push(("down".into(), id, x, y))
            }
            wl_touch::Event::Motion { id, x, y, .. } => app.touch.push(("motion".into(), id, x, y)),
            wl_touch::Event::Up { id, .. } => app.touch.push(("up".into(), id, 0.0, 0.0)),
            wl_touch::Event::Frame => app.touch_frames += 1,
            wl_touch::Event::Cancel => app.touch_cancels += 1,
            _ => {}
        }
    }
}
impl Dispatch<wl_data_device::WlDataDevice, ()> for App {
    fn event(app: &mut Self, _: &wl_data_device::WlDataDevice, e: wl_data_device::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        match e {
            wl_data_device::Event::DataOffer { id } => app.offers.push((id, Vec::new())),
            wl_data_device::Event::Selection { id } => {
                app.selection = id;
                app.selection_events += 1;
            }
            wl_data_device::Event::Enter { surface, .. } => app.dnd_enters.push(surface.id().protocol_id()),
            wl_data_device::Event::Drop => app.dnd_drops += 1,
            _ => {}
        }
    }
    event_created_child!(App, wl_data_device::WlDataDevice, [
        wl_data_device::EVT_DATA_OFFER_OPCODE => (wl_data_offer::WlDataOffer, ()),
    ]);
}
impl Dispatch<wl_data_offer::WlDataOffer, ()> for App {
    fn event(app: &mut Self, o: &wl_data_offer::WlDataOffer, e: wl_data_offer::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let wl_data_offer::Event::Offer { mime_type } = e {
            if let Some(entry) = app.offers.iter_mut().find(|(x, _)| x == o) {
                entry.1.push(mime_type);
            }
        }
    }
}
impl Dispatch<wl_data_source::WlDataSource, ()> for App {
    fn event(app: &mut Self, _: &wl_data_source::WlDataSource, e: wl_data_source::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        match e {
            wl_data_source::Event::Send { mime_type, fd } => {
                app.source_sends.push(mime_type);
                let mut f = std::fs::File::from(fd);
                std::io::Write::write_all(&mut f, &app.source_payload).unwrap();
            }
            wl_data_source::Event::DndDropPerformed => app.source_events.push("performed"),
            wl_data_source::Event::DndFinished => app.source_events.push("finished"),
            wl_data_source::Event::Cancelled => app.source_events.push("cancelled"),
            _ => {}
        }
    }
}
impl Dispatch<wl_callback::WlCallback, ()> for App {
    fn event(app: &mut Self, _: &wl_callback::WlCallback, e: wl_callback::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let wl_callback::Event::Done { .. } = e {
            app.done_callbacks += 1;
        }
    }
}

wayland_client::delegate_noop!(App: ignore wl_compositor::WlCompositor);
wayland_client::delegate_noop!(App: ignore wl_subcompositor::WlSubcompositor);
wayland_client::delegate_noop!(App: ignore wl_subsurface::WlSubsurface);
wayland_client::delegate_noop!(App: ignore wl_surface::WlSurface);
wayland_client::delegate_noop!(App: ignore wl_shm::WlShm);
wayland_client::delegate_noop!(App: ignore wl_shm_pool::WlShmPool);
wayland_client::delegate_noop!(App: ignore wl_seat::WlSeat);
impl Dispatch<wl_output::WlOutput, ()> for App {
    fn event(app: &mut Self, o: &wl_output::WlOutput, e: wl_output::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        match e {
            wl_output::Event::Mode { flags, width, height, refresh } => {
                app.output_modes.push((width, height, refresh));
                app.output_mode_flags.push(flags.into());
            }
            wl_output::Event::Done => app.output_dones.push(o.id().protocol_id()),
            _ => {}
        }
    }
}
wayland_client::delegate_noop!(App: ignore wayland_protocols::xdg::xdg_output::zv1::client::zxdg_output_manager_v1::ZxdgOutputManagerV1);
impl Dispatch<wayland_protocols::xdg::xdg_output::zv1::client::zxdg_output_v1::ZxdgOutputV1, ()> for App {
    fn event(app: &mut Self, _: &wayland_protocols::xdg::xdg_output::zv1::client::zxdg_output_v1::ZxdgOutputV1, e: wayland_protocols::xdg::xdg_output::zv1::client::zxdg_output_v1::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let wayland_protocols::xdg::xdg_output::zv1::client::zxdg_output_v1::Event::LogicalSize { width, height } = e {
            app.xdg_output_sizes.push((width, height));
        }
    }
}
wayland_client::delegate_noop!(App: ignore wl_data_device_manager::WlDataDeviceManager);
wayland_client::delegate_noop!(App: ignore xdg_positioner::XdgPositioner);
wayland_client::delegate_noop!(App: ignore wp_viewporter::WpViewporter);
wayland_client::delegate_noop!(App: ignore wp_viewport::WpViewport);

use wayland_protocols::{
    wp::{
        fractional_scale::v1::client::{wp_fractional_scale_manager_v1, wp_fractional_scale_v1},
        presentation_time::client::{wp_presentation, wp_presentation_feedback},
        keyboard_shortcuts_inhibit::zv1::client::{zwp_keyboard_shortcuts_inhibit_manager_v1, zwp_keyboard_shortcuts_inhibitor_v1},
        idle_inhibit::zv1::client::{zwp_idle_inhibit_manager_v1, zwp_idle_inhibitor_v1},
        relative_pointer::zv1::client::{zwp_relative_pointer_manager_v1, zwp_relative_pointer_v1},
        pointer_gestures::zv1::client::{zwp_pointer_gestures_v1, zwp_pointer_gesture_swipe_v1, zwp_pointer_gesture_pinch_v1, zwp_pointer_gesture_hold_v1},
        pointer_constraints::zv1::client::{zwp_pointer_constraints_v1, zwp_locked_pointer_v1, zwp_confined_pointer_v1},
        tablet::zv2::client::{zwp_tablet_manager_v2, zwp_tablet_pad_v2, zwp_tablet_seat_v2, zwp_tablet_tool_v2, zwp_tablet_v2},
        cursor_shape::v1::client::{wp_cursor_shape_manager_v1, wp_cursor_shape_device_v1},
        text_input::zv3::client::{zwp_text_input_manager_v3, zwp_text_input_v3},
        primary_selection::zv1::client::{zwp_primary_selection_device_manager_v1, zwp_primary_selection_device_v1, zwp_primary_selection_source_v1, zwp_primary_selection_offer_v1},
        single_pixel_buffer::v1::client::wp_single_pixel_buffer_manager_v1,
    },
    xdg::{
        decoration::zv1::client::{zxdg_decoration_manager_v1, zxdg_toplevel_decoration_v1},
        activation::v1::client::{xdg_activation_v1, xdg_activation_token_v1},
    },
};
use wayland_protocols_wlr::layer_shell::v1::client::{zwlr_layer_shell_v1, zwlr_layer_surface_v1};

impl Dispatch<zxdg_toplevel_decoration_v1::ZxdgToplevelDecorationV1, ()> for App {
    fn event(app: &mut Self, _: &zxdg_toplevel_decoration_v1::ZxdgToplevelDecorationV1, e: zxdg_toplevel_decoration_v1::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let zxdg_toplevel_decoration_v1::Event::Configure { mode } = e {
            app.decoration_modes.push(u32::from(mode));
        }
    }
}
impl Dispatch<wp_fractional_scale_v1::WpFractionalScaleV1, ()> for App {
    fn event(app: &mut Self, _: &wp_fractional_scale_v1::WpFractionalScaleV1, e: wp_fractional_scale_v1::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let wp_fractional_scale_v1::Event::PreferredScale { scale } = e {
            app.preferred_scales.push(scale);
        }
    }
}
impl Dispatch<zwlr_layer_surface_v1::ZwlrLayerSurfaceV1, ()> for App {
    fn event(app: &mut Self, _: &zwlr_layer_surface_v1::ZwlrLayerSurfaceV1, e: zwlr_layer_surface_v1::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let zwlr_layer_surface_v1::Event::Configure { serial, width, height } = e {
            app.layer_configures.push((serial, width, height));
        }
    }
}
impl Dispatch<wp_presentation_feedback::WpPresentationFeedback, ()> for App {
    fn event(app: &mut Self, _: &wp_presentation_feedback::WpPresentationFeedback, e: wp_presentation_feedback::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        match e {
            wp_presentation_feedback::Event::Presented { .. } => app.presented += 1,
            wp_presentation_feedback::Event::Discarded => app.discarded += 1,
            _ => {}
        }
    }
}
impl Dispatch<zwp_keyboard_shortcuts_inhibitor_v1::ZwpKeyboardShortcutsInhibitorV1, ()> for App {
    fn event(app: &mut Self, _: &zwp_keyboard_shortcuts_inhibitor_v1::ZwpKeyboardShortcutsInhibitorV1, e: zwp_keyboard_shortcuts_inhibitor_v1::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let zwp_keyboard_shortcuts_inhibitor_v1::Event::Active = e {
            app.inhibitor_active += 1;
        }
    }
}
impl Dispatch<xdg_activation_token_v1::XdgActivationTokenV1, ()> for App {
    fn event(app: &mut Self, _: &xdg_activation_token_v1::XdgActivationTokenV1, e: xdg_activation_token_v1::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let xdg_activation_token_v1::Event::Done { token } = e {
            app.activation_tokens.push(token);
        }
    }
}
impl Dispatch<zwp_primary_selection_device_v1::ZwpPrimarySelectionDeviceV1, ()> for App {
    fn event(_: &mut Self, _: &zwp_primary_selection_device_v1::ZwpPrimarySelectionDeviceV1, _: zwp_primary_selection_device_v1::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {}
    event_created_child!(App, zwp_primary_selection_device_v1::ZwpPrimarySelectionDeviceV1, [
        zwp_primary_selection_device_v1::EVT_DATA_OFFER_OPCODE => (zwp_primary_selection_offer_v1::ZwpPrimarySelectionOfferV1, ()),
    ]);
}
impl Dispatch<zwp_tablet_seat_v2::ZwpTabletSeatV2, ()> for App {
    fn event(_: &mut Self, _: &zwp_tablet_seat_v2::ZwpTabletSeatV2, _: zwp_tablet_seat_v2::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {}
    event_created_child!(App, zwp_tablet_seat_v2::ZwpTabletSeatV2, [
        zwp_tablet_seat_v2::EVT_TABLET_ADDED_OPCODE => (zwp_tablet_v2::ZwpTabletV2, ()),
        zwp_tablet_seat_v2::EVT_TOOL_ADDED_OPCODE => (zwp_tablet_tool_v2::ZwpTabletToolV2, ()),
        zwp_tablet_seat_v2::EVT_PAD_ADDED_OPCODE => (zwp_tablet_pad_v2::ZwpTabletPadV2, ()),
    ]);
}
impl Dispatch<zwp_tablet_tool_v2::ZwpTabletToolV2, ()> for App {
    fn event(app: &mut Self, _: &zwp_tablet_tool_v2::ZwpTabletToolV2, e: zwp_tablet_tool_v2::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        use zwp_tablet_tool_v2::Event as E;
        let s = match e {
            E::Type { tool_type } => format!("type {:?}", tool_type),
            E::ProximityIn { .. } => "in".into(),
            E::ProximityOut => "out".into(),
            E::Down { .. } => "down".into(),
            E::Up => "up".into(),
            E::Pressure { pressure } => format!("pressure {pressure}"),
            E::Tilt { tilt_x, tilt_y } => format!("tilt {tilt_x:.0} {tilt_y:.0}"),
            E::Button { button, state, .. } => format!("button {button:#x} {:?}", state),
            E::Motion { .. } => "motion".into(),
            E::Frame { .. } => "frame".into(),
            _ => return,
        };
        app.tablet_events.push(s);
    }
}
wayland_client::delegate_noop!(App: ignore zwp_tablet_v2::ZwpTabletV2);
wayland_client::delegate_noop!(App: ignore zwp_tablet_pad_v2::ZwpTabletPadV2);
wayland_client::delegate_noop!(App: ignore wayland_protocols_misc::server_decoration::client::org_kde_kwin_server_decoration_manager::OrgKdeKwinServerDecorationManager);
wayland_client::delegate_noop!(App: ignore wayland_protocols_misc::server_decoration::client::org_kde_kwin_server_decoration::OrgKdeKwinServerDecoration);
wayland_client::delegate_noop!(App: ignore zxdg_decoration_manager_v1::ZxdgDecorationManagerV1);
wayland_client::delegate_noop!(App: ignore wp_fractional_scale_manager_v1::WpFractionalScaleManagerV1);
wayland_client::delegate_noop!(App: ignore zwlr_layer_shell_v1::ZwlrLayerShellV1);
wayland_client::delegate_noop!(App: ignore wp_presentation::WpPresentation);
wayland_client::delegate_noop!(App: ignore zwp_keyboard_shortcuts_inhibit_manager_v1::ZwpKeyboardShortcutsInhibitManagerV1);
wayland_client::delegate_noop!(App: ignore zwp_idle_inhibit_manager_v1::ZwpIdleInhibitManagerV1);
wayland_client::delegate_noop!(App: ignore zwp_idle_inhibitor_v1::ZwpIdleInhibitorV1);
wayland_client::delegate_noop!(App: ignore zwp_relative_pointer_manager_v1::ZwpRelativePointerManagerV1);
impl Dispatch<zwp_relative_pointer_v1::ZwpRelativePointerV1, ()> for App {
    fn event(app: &mut Self, _: &zwp_relative_pointer_v1::ZwpRelativePointerV1, e: zwp_relative_pointer_v1::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let zwp_relative_pointer_v1::Event::RelativeMotion { dx, dy, .. } = e {
            app.relative.push((dx, dy));
        }
    }
}
wayland_client::delegate_noop!(App: ignore zwp_pointer_gestures_v1::ZwpPointerGesturesV1);
wayland_client::delegate_noop!(App: ignore zwp_pointer_gesture_swipe_v1::ZwpPointerGestureSwipeV1);
wayland_client::delegate_noop!(App: ignore zwp_pointer_gesture_pinch_v1::ZwpPointerGesturePinchV1);
wayland_client::delegate_noop!(App: ignore zwp_pointer_gesture_hold_v1::ZwpPointerGestureHoldV1);
wayland_client::delegate_noop!(App: ignore zwp_pointer_constraints_v1::ZwpPointerConstraintsV1);
impl Dispatch<zwp_locked_pointer_v1::ZwpLockedPointerV1, ()> for App {
    fn event(app: &mut Self, _: &zwp_locked_pointer_v1::ZwpLockedPointerV1, e: zwp_locked_pointer_v1::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        match e {
            zwp_locked_pointer_v1::Event::Locked => app.constraint_events.push("locked"),
            zwp_locked_pointer_v1::Event::Unlocked => app.constraint_events.push("unlocked"),
            _ => {}
        }
    }
}
impl Dispatch<zwp_confined_pointer_v1::ZwpConfinedPointerV1, ()> for App {
    fn event(app: &mut Self, _: &zwp_confined_pointer_v1::ZwpConfinedPointerV1, e: zwp_confined_pointer_v1::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        match e {
            zwp_confined_pointer_v1::Event::Confined => app.constraint_events.push("confined"),
            zwp_confined_pointer_v1::Event::Unconfined => app.constraint_events.push("unconfined"),
            _ => {}
        }
    }
}
wayland_client::delegate_noop!(App: ignore zwp_tablet_manager_v2::ZwpTabletManagerV2);
wayland_client::delegate_noop!(App: ignore wp_cursor_shape_manager_v1::WpCursorShapeManagerV1);
wayland_client::delegate_noop!(App: ignore wp_cursor_shape_device_v1::WpCursorShapeDeviceV1);
wayland_client::delegate_noop!(App: ignore zwp_text_input_manager_v3::ZwpTextInputManagerV3);
impl Dispatch<zwp_text_input_v3::ZwpTextInputV3, ()> for App {
    fn event(app: &mut Self, _: &zwp_text_input_v3::ZwpTextInputV3, e: zwp_text_input_v3::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        let s = match e {
            zwp_text_input_v3::Event::Enter { .. } => "enter".to_string(),
            zwp_text_input_v3::Event::Leave { .. } => "leave".to_string(),
            zwp_text_input_v3::Event::PreeditString { text, cursor_begin, cursor_end } => format!("preedit {:?} {cursor_begin} {cursor_end}", text),
            zwp_text_input_v3::Event::CommitString { text } => format!("commit {:?}", text),
            zwp_text_input_v3::Event::DeleteSurroundingText { before_length, after_length } => format!("delete {before_length} {after_length}"),
            zwp_text_input_v3::Event::Done { .. } => "done".to_string(),
            _ => return,
        };
        app.text_input_events.push(s);
    }
}
wayland_client::delegate_noop!(App: ignore zwp_primary_selection_device_manager_v1::ZwpPrimarySelectionDeviceManagerV1);
impl Dispatch<zwp_primary_selection_source_v1::ZwpPrimarySelectionSourceV1, ()> for App {
    fn event(app: &mut Self, _: &zwp_primary_selection_source_v1::ZwpPrimarySelectionSourceV1, e: zwp_primary_selection_source_v1::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let zwp_primary_selection_source_v1::Event::Send { mime_type, fd } = e {
            app.source_sends.push(mime_type);
            let mut f = std::fs::File::from(fd);
            std::io::Write::write_all(&mut f, &app.source_payload).unwrap();
        }
    }
}
wayland_client::delegate_noop!(App: ignore zwp_primary_selection_offer_v1::ZwpPrimarySelectionOfferV1);
wayland_client::delegate_noop!(App: ignore wp_single_pixel_buffer_manager_v1::WpSinglePixelBufferManagerV1);
wayland_client::delegate_noop!(App: ignore xdg_activation_v1::XdgActivationV1);

use wayland_protocols_wlr::foreign_toplevel::v1::client::{zwlr_foreign_toplevel_handle_v1 as fth, zwlr_foreign_toplevel_manager_v1 as ftm};
impl Dispatch<ftm::ZwlrForeignToplevelManagerV1, ()> for App {
    fn event(app: &mut Self, _: &ftm::ZwlrForeignToplevelManagerV1, e: ftm::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        if let ftm::Event::Toplevel { toplevel } = e {
            app.ftl.push((toplevel, String::new(), String::new(), Vec::new(), false));
        }
    }
    event_created_child!(App, ftm::ZwlrForeignToplevelManagerV1, [
        ftm::EVT_TOPLEVEL_OPCODE => (fth::ZwlrForeignToplevelHandleV1, ()),
    ]);
}
impl Dispatch<fth::ZwlrForeignToplevelHandleV1, ()> for App {
    fn event(app: &mut Self, h: &fth::ZwlrForeignToplevelHandleV1, e: fth::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        app.ftl_events += 1;
        let Some(entry) = app.ftl.iter_mut().find(|x| &x.0 == h) else { return };
        match e {
            fth::Event::Title { title } => entry.1 = title,
            fth::Event::AppId { app_id } => entry.2 = app_id,
            fth::Event::State { state } => entry.3 = state.chunks_exact(4).map(|c| u32::from_ne_bytes([c[0], c[1], c[2], c[3]])).collect(),
            fth::Event::Closed => entry.4 = true,
            _ => {}
        }
    }
}

use wayland_protocols::ext::workspace::v1::client::{ext_workspace_group_handle_v1 as wsg, ext_workspace_handle_v1 as wsh, ext_workspace_manager_v1 as wsm};
#[derive(Default)]
pub struct WsInfo { pub handles: Vec<(wsh::ExtWorkspaceHandleV1, String, u32)>, pub dones: u32 }
pub static WS: std::sync::Mutex<Option<WsInfo>> = std::sync::Mutex::new(None);
impl Dispatch<wsm::ExtWorkspaceManagerV1, ()> for App {
    fn event(_: &mut Self, _: &wsm::ExtWorkspaceManagerV1, e: wsm::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        let mut g = WS.lock().unwrap();
        let w = g.get_or_insert_with(Default::default);
        match e {
            wsm::Event::Workspace { workspace } => w.handles.push((workspace, String::new(), 0)),
            wsm::Event::Done => w.dones += 1,
            _ => {}
        }
    }
    event_created_child!(App, wsm::ExtWorkspaceManagerV1, [
        wsm::EVT_WORKSPACE_GROUP_OPCODE => (wsg::ExtWorkspaceGroupHandleV1, ()),
        wsm::EVT_WORKSPACE_OPCODE => (wsh::ExtWorkspaceHandleV1, ()),
    ]);
}
impl Dispatch<wsh::ExtWorkspaceHandleV1, ()> for App {
    fn event(_: &mut Self, h: &wsh::ExtWorkspaceHandleV1, e: wsh::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        let mut g = WS.lock().unwrap();
        let w = g.get_or_insert_with(Default::default);
        let Some(entry) = w.handles.iter_mut().find(|x| &x.0 == h) else { return };
        match e {
            wsh::Event::Name { name } => entry.1 = name,
            wsh::Event::State { state } => entry.2 = state.into_result().map(|s| s.bits()).unwrap_or(0),
            _ => {}
        }
    }
}
wayland_client::delegate_noop!(App: ignore wsg::ExtWorkspaceGroupHandleV1);

use wayland_protocols_wlr::screencopy::v1::client::{zwlr_screencopy_frame_v1 as scf, zwlr_screencopy_manager_v1 as scm};
#[derive(Default, Debug, Clone)]
pub struct CopyInfo { pub size: Option<(u32, u32, u32)>, pub buffer_done: bool, pub ready: bool, pub failed: bool }
pub static COPY: std::sync::Mutex<Option<CopyInfo>> = std::sync::Mutex::new(None);
impl Dispatch<scf::ZwlrScreencopyFrameV1, ()> for App {
    fn event(_: &mut Self, _: &scf::ZwlrScreencopyFrameV1, e: scf::Event, _: &(), _: &Connection, _: &QueueHandle<Self>) {
        let mut g = COPY.lock().unwrap();
        let c = g.get_or_insert_with(Default::default);
        match e {
            scf::Event::Buffer { width, height, stride, .. } => c.size = Some((width, height, stride)),
            scf::Event::BufferDone => c.buffer_done = true,
            scf::Event::Ready { .. } => c.ready = true,
            scf::Event::Failed => c.failed = true,
            _ => {}
        }
    }
}
wayland_client::delegate_noop!(App: ignore scm::ZwlrScreencopyManagerV1);
