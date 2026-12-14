//! JNI entry points for `app.kestrel.linux.Compositor` and the compositor thread.
//!
//! The compositor runs on its own thread for the life of the session service. The Activity's
//! surface comes and goes (rotation, background); the thread is told through a channel.

use std::{
    ffi::c_void,
    sync::Mutex,
    thread,
    time::Duration,
};

use jni::{
    objects::{JClass, JObject, JString},
    JNIEnv,
};

use smithay::reexports::calloop::channel;

use crate::{backend::android::AndroidBackend, Server};

enum Cmd {
    Surface(Option<Win>),
    AppSurface(u32, Option<Win>),
    AppSize(u32, i32, i32),
    AppClose(u32),
    AppFocus(u32),
    AppGone(u32),
    PerApp(bool),
    Dark(bool),
    Nested(bool),
    NestedDesktop(String),
    Touch(bool),
    SwitcherInset(i32, i32),
    OpenSwitcher,
    InputFrom(u32, crate::input::InputEvent),
    Scale(f64),
    Refresh(i32),
    Ime(u32, u32, Option<String>, Option<(String, i32, i32)>),
    Stylus(u32, crate::tablet::Stylus),
    TypeText(String),
    CaptureLost,
    TouchSlop(f64),
    TouchChoices(String),
    Clipboard(String),
    Paste(String),
    Layout(String),
    WindowIcon(u32, std::sync::mpsc::Sender<Option<std::sync::Arc<crate::window::OwnIcon>>>),
    Input(crate::input::InputEvent),
    Stop,
}

/// For calling back into `app.kestrel.linux.Compositor` from the compositor thread.
pub(crate) static JVM: std::sync::OnceLock<(jni::JavaVM, jni::objects::GlobalRef)> = std::sync::OnceLock::new();

/// `Compositor.onWindowEvent(kind, id, title, appId, w, h, parent)`: open (0), retitle (1), close (2) or
/// minimize (3) a per-app window; a drag starts (4) or ends (5); to the front (6); maximize (7); own icon changed (8); the window looks like a dialog by its own hints (9, sent before its open; w 1: modal or a dialog type, 0: only a fixed size).
pub(crate) fn host_window_event(ev: crate::backend::WindowEvent) {
    use crate::backend::WindowEvent as W;
    // parent: the parent window's id, or 0; negative when the dialog is modal
    let (kind, id, title, app_id, w, h, parent) = match ev {
        W::Open { id, title, app_id, size, parent, modal, dialog, fixed } => {
            // a dialog by its own hints is told first (9), so the host knows it when the open (0) comes
            if dialog || fixed {
                call_window_event(9, id, String::new(), String::new(), dialog as i32, 0, 0);
            }
            let p = parent.unwrap_or(0) as i32;
            (0, id, title, app_id, size.0, size.1, if modal { -p } else { p })
        }
        W::Title { id, title } => (1, id, title, String::new(), 0, 0, 0),
        W::Close { id } => (2, id, String::new(), String::new(), 0, 0, 0),
        W::Minimize { id } => (3, id, String::new(), String::new(), 0, 0, 0),
        W::Activate { id } => (6, id, String::new(), String::new(), 0, 0, 0),
        // touch: the touch point id + 1 in w (0: the mouse)
        W::DragStart { root, touch } => (4, root, String::new(), String::new(), touch.map(|t| t + 1).unwrap_or(0), 0, 0),
        W::DragEnd => (5, 0, String::new(), String::new(), 0, 0, 0),
        // w: 1 to maximize, 0 to restore
        W::Maximize { id, on } => (7, id, String::new(), String::new(), on as i32, 0, 0),
        // the window's own icon was set or changed
        W::Icon { id } => (8, id, String::new(), String::new(), 0, 0, 0),
    };
    call_window_event(kind, id, title, app_id, w, h, parent);
}

fn call_window_event(kind: i32, id: u32, title: String, app_id: String, w: i32, h: i32, parent: i32) {
    let Some((vm, class)) = JVM.get() else { return };
    let Ok(mut env) = vm.attach_current_thread_permanently() else { return };
    let _ = env.with_local_frame(4, |env| -> jni::errors::Result<()> {
        let t = env.new_string(&title)?;
        let a = env.new_string(&app_id)?;
        let class: &JClass = class.as_obj().into();
        let args = [kind.into(), (id as i32).into(), (&t).into(), (&a).into(), w.into(), h.into(), parent.into()];
        if env.call_static_method(class, "onWindowEvent", "(IILjava/lang/String;Ljava/lang/String;III)V", &args).is_err() {
            let _ = env.exception_clear();
        }
        Ok(())
    });
}

/// `Compositor.onGesture(kind, root, x, y, a, b)`: ring on (0: x, y = the finger, a = ms elapsed
/// since the ring's start, b = ms until it is full), ring off (1), tick (2: a = 0 right-click,
/// 1 drag start).
pub(crate) fn host_gesture(ev: crate::backend::GestureEvent) {
    use crate::backend::GestureEvent as G;
    let (kind, root, x, y, a, b) = match ev {
        G::Ring { root, x, y, start_ms, full_ms } => {
            let now = crate::state::monotonic_ms();
            (0, root as i32, x, y, (now.wrapping_sub(start_ms) as i32).max(0), (full_ms.wrapping_sub(now) as i32).max(0))
        }
        G::RingOff => (1, 0, 0, 0, 0, 0),
        G::Tick { kind } => (2, 0, 0, 0, kind as i32, 0),
    };
    let Some((vm, class)) = JVM.get() else { return };
    let Ok(mut env) = vm.attach_current_thread_permanently() else { return };
    let class: &JClass = class.as_obj().into();
    let args = [kind.into(), root.into(), x.into(), y.into(), a.into(), b.into()];
    if env.call_static_method(class, "onGesture", "(IIIIII)V", &args).is_err() {
        let _ = env.exception_clear();
    }
}

/// `Compositor.onFocusApp(appId, title, kind)`: the app whose window got the keyboard (kind 0
/// Wayland, 1 X11).
pub(crate) fn host_focus_app(app_id: &str, title: &str, kind: u8) {
    let Some((vm, class)) = JVM.get() else { return };
    let Ok(mut env) = vm.attach_current_thread_permanently() else { return };
    let _ = env.with_local_frame(6, |env| -> jni::errors::Result<()> {
        let a = env.new_string(app_id).map(JObject::from).unwrap_or(JObject::null());
        let t = env.new_string(title).map(JObject::from).unwrap_or(JObject::null());
        let class: &JClass = class.as_obj().into();
        let args = [(&a).into(), (&t).into(), (kind as i32).into()];
        if env.call_static_method(class, "onFocusApp", "(Ljava/lang/String;Ljava/lang/String;I)V", &args).is_err() {
            let _ = env.exception_clear();
        }
        Ok(())
    });
}

/// `Compositor.onCursor(name)`: the shape Android should draw, or null to hide its pointer.
pub(crate) fn host_cursor(name: Option<&str>) {
    call_static_string("onCursor", name);
}

/// `Compositor.onCursorImage(pixels, width, height, hotX, hotY)`: a client-drawn cursor.
pub(crate) fn host_cursor_image(img: &crate::backend::CursorImage) {
    let Some((vm, class)) = JVM.get() else { return };
    let Ok(mut env) = vm.attach_current_thread_permanently() else { return };
    let _ = env.with_local_frame(4, |env| -> jni::errors::Result<()> {
        let arr = env.new_int_array(img.pixels.len() as i32)?;
        let px: Vec<i32> = img.pixels.iter().map(|p| *p as i32).collect();
        env.set_int_array_region(&arr, 0, &px)?;
        let class: &JClass = class.as_obj().into();
        let args = [(&arr).into(), img.width.into(), img.height.into(), img.hotspot.0.into(), img.hotspot.1.into()];
        if env.call_static_method(class, "onCursorImage", "([IIIII)V", &args).is_err() {
            let _ = env.exception_clear();
        }
        Ok(())
    });
}

/// `Compositor.onIme(kind, root, text, a, b, c, d)`: show (0: a = purpose, b = hint, c = 1 when a press
/// on the app came just before: `ImeEvent::Show`'s `tapped`), hide (1),
/// surrounding text (2: a = cursor, b = anchor, byte offsets), cursor rectangle (3: a, b, c, d =
/// x, y, w, h in pixels of host window `root`).
pub(crate) fn host_ime_event(ev: crate::ime::ImeEvent) {
    use crate::ime::ImeEvent as E;
    let (kind, root, text, a, b, c, d) = match ev {
        E::Show { root, purpose, hint, tapped } => (0, root, String::new(), purpose as i32, hint as i32, tapped as i32, 0),
        E::Hide => (1, 0, String::new(), 0, 0, 0, 0),
        E::Surrounding { text, cursor, anchor } => (2, 0, text, cursor as i32, anchor as i32, 0, 0),
        E::Cursor { root, x, y, w, h } => (3, root, String::new(), x, y, w, h),
    };
    let Some((vm, class)) = JVM.get() else { return };
    let Ok(mut env) = vm.attach_current_thread_permanently() else { return };
    let _ = env.with_local_frame(4, |env| -> jni::errors::Result<()> {
        let t = env.new_string(&text)?;
        let class: &JClass = class.as_obj().into();
        let args = [kind.into(), (root as i32).into(), (&t).into(), a.into(), b.into(), c.into(), d.into()];
        if env.call_static_method(class, "onIme", "(IILjava/lang/String;IIII)V", &args).is_err() {
            let _ = env.exception_clear();
        }
        Ok(())
    });
}

/// `Compositor.onKeymap(text)`: what the keys of the user's keymap print (`keylabels`).
pub(crate) fn host_keymap(text: &str) {
    call_static_string("onKeymap", Some(text));
}

/// `Compositor.onKeyLocks(caps, num)`: Caps Lock and Num Lock state.
pub(crate) fn host_key_locks(caps: bool, num: bool) {
    let Some((vm, class)) = JVM.get() else { return };
    let Ok(mut env) = vm.attach_current_thread_permanently() else { return };
    let class: &JClass = class.as_obj().into();
    if env.call_static_method(class, "onKeyLocks", "(ZZ)V", &[caps.into(), num.into()]).is_err() {
        let _ = env.exception_clear();
    }
}

/// `Compositor.onPointerCapture(root)`: capture the mouse in host window `root` for a pointer
/// lock, or stop capturing (-1).
pub(crate) fn host_pointer_capture(root: Option<u32>) {
    let Some((vm, class)) = JVM.get() else { return };
    let Ok(mut env) = vm.attach_current_thread_permanently() else { return };
    let class: &JClass = class.as_obj().into();
    let r = root.map(|r| r as i32).unwrap_or(-1);
    if env.call_static_method(class, "onPointerCapture", "(I)V", &[r.into()]).is_err() {
        let _ = env.exception_clear();
    }
}

/// Calls a static `()V` method of `Compositor` from any thread.
fn call_static_void(method: &str) {
    let Some((vm, class)) = JVM.get() else { return };
    let Ok(mut env) = vm.attach_current_thread_permanently() else { return };
    let class: &JClass = class.as_obj().into();
    if env.call_static_method(class, method, "()V", &[]).is_err() {
        let _ = env.exception_clear();
    }
}

/// `Compositor.onSelection(root, x, y, text)`: a touch gesture selected `text`; (x, y) are output
/// pixels of host window `root`.
fn host_selection(root: u32, x: i32, y: i32, text: String) {
    let Some((vm, class)) = JVM.get() else { return };
    let Ok(mut env) = vm.attach_current_thread_permanently() else { return };
    let _ = env.with_local_frame(4, |env| -> jni::errors::Result<()> {
        let t = env.new_string(&text)?;
        let class: &JClass = class.as_obj().into();
        let args = [(root as i32).into(), x.into(), y.into(), (&t).into()];
        if env.call_static_method(class, "onSelection", "(IIILjava/lang/String;)V", &args).is_err() {
            let _ = env.exception_clear();
        }
        Ok(())
    });
}

/// Calls a static `(String)V` method of `Compositor` from any thread.
fn call_static_string(method: &str, value: Option<&str>) {
    let Some((vm, class)) = JVM.get() else { return };
    let Ok(mut env) = vm.attach_current_thread_permanently() else { return };
    // a local frame: threads stay attached, so local references must not pile up
    let _ = env.with_local_frame(4, |env| -> jni::errors::Result<()> {
        let arg = match value {
            Some(n) => env.new_string(n).map(JObject::from).unwrap_or(JObject::null()),
            None => JObject::null(),
        };
        let class: &JClass = class.as_obj().into();
        if env.call_static_method(class, method, "(Ljava/lang/String;)V", &[(&arg).into()]).is_err() {
            let _ = env.exception_clear();
        }
        Ok(())
    });
}

static CMDS: Mutex<Option<channel::Sender<Cmd>>> = Mutex::new(None);
/// A surface handed over before the compositor thread runs (the Activity can win the race).
static PENDING_WINDOW: Mutex<Option<Win>> = Mutex::new(None);

/// A reference to an `ANativeWindow` (from `ANativeWindow_fromSurface`), released when dropped
/// unless handed to the backend with [`Win::into_raw`]: a command that is never processed
/// (queued after Stop, a failed send) cannot leak it.
pub(crate) struct Win(usize);

impl Win {
    fn into_raw(self) -> *mut c_void {
        let p = self.0 as *mut c_void;
        std::mem::forget(self);
        p
    }
}

impl Drop for Win {
    fn drop(&mut self) {
        unsafe { ndk_sys::ANativeWindow_release(self.0 as *mut _) };
    }
}

// the pointer is only used by the compositor thread once received
unsafe impl Send for Win {}

fn window_of(env: &JNIEnv, surface: &JObject) -> Option<Win> {
    (!surface.is_null()).then(|| Win(unsafe { ndk_sys::ANativeWindow_fromSurface(env.get_raw() as *mut _, surface.as_raw() as *mut _) } as usize))
}

/// The xkb data the guest's /usr/share/X11/xkb names. Arch makes it an absolute link to
/// /usr/share/xkeyboard-config-2, which here (outside the guest) points at the host's path and
/// leads nowhere: the seat then had no keyboard at all and no text field could take focus. An
/// absolute link is read inside the guest's root instead.
fn resolve_xkb_root(xkb_root: &str, rootfs: Option<&std::path::Path>) -> String {
    let p = std::path::Path::new(xkb_root);
    if p.join("rules").exists() {
        return xkb_root.to_string();
    }
    if let (Ok(target), Some(root)) = (std::fs::read_link(p), rootfs) {
        if let Ok(rel) = target.strip_prefix("/") {
            let inside = root.join(rel);
            if inside.join("rules").exists() {
                return inside.to_string_lossy().into_owned();
            }
        }
    }
    xkb_root.to_string()
}

fn run(runtime_dir: String, xkb_root: String, guest: Option<crate::xwayland::GuestLaunch>, driver: crate::backend::Driver, rx: channel::Channel<Cmd>) -> Result<(), Box<dyn std::error::Error>> {
    std::env::set_var("XDG_RUNTIME_DIR", &runtime_dir);
    let xkb_root = resolve_xkb_root(&xkb_root, guest.as_ref().map(|g| g.rootfs.as_path()));
    log::info!("xkb data: {xkb_root}");
    std::env::set_var("XKB_CONFIG_ROOT", &xkb_root);
    let alloc_path = format!("{runtime_dir}/kestrel-alloc");
    let allocator = std::sync::Arc::new(crate::alloc::Allocator::start(&alloc_path, crate::alloc::ahb::AhbBacking::new(), Default::default())?);
    // hardware video decoding for the guest's VA-API driver
    if let Err(e) = crate::video::start(&format!("{runtime_dir}/kestrel-video")) {
        log::error!("video service: {e}");
    }
    let mut server = Server::new(Box::new(AndroidBackend::new(allocator.clone(), driver)?))?;
    if let Some(w) = PENDING_WINDOW.lock().unwrap().take() {
        server.state.with_backend(|b| b.as_any().downcast_mut::<AndroidBackend>().unwrap().set_window(Some(w.into_raw())));
    }
    server.state.clipboard.sink = Some(std::sync::Arc::new(|text: String| call_static_string("onClipboard", Some(&text))));
    server.state.clipboard.selection_sink = Some(std::sync::Arc::new(host_selection));
    // a helper's file of an earlier session is not this session's
    let nested_file = std::path::Path::new(&runtime_dir).join("nested");
    let _ = std::fs::remove_file(&nested_file);
    let _ = std::fs::remove_file(nested_file.with_file_name("nested-cmd"));
    server.state.set_nested_path(Some(nested_file));
    server.state.set_user_shortcuts_dir(Some(std::path::Path::new(&runtime_dir)));
    server.state.set_switcher_dir(Some(std::path::Path::new(&runtime_dir).join("switcher").as_path()));
    server.listen("wayland-0")?;
    log::info!("listening on {runtime_dir}/wayland-0");
    if let Some(g) = guest {
        if let Err(e) = server.start_xwayland(&g, driver) {
            log::error!("Xwayland: {e}");
        }
    }
    // commands arrive through the event loop: an idle compositor sleeps until a client, the
    // backend or the app needs it
    let stop = std::rc::Rc::new(std::cell::Cell::new(false));
    let stop2 = stop.clone();
    server.event_loop.handle().insert_source(rx, move |ev, _, state| match ev {
        channel::Event::Msg(Cmd::Surface(w)) => state.with_backend(|b| {
            b.as_any().downcast_mut::<AndroidBackend>().unwrap().set_window(w.map(Win::into_raw))
        }),
        channel::Event::Msg(Cmd::Input(ev)) => state.handle_input_from(0, ev),
        channel::Event::Msg(Cmd::InputFrom(root, ev)) => state.handle_input_from(root, ev),
        channel::Event::Msg(Cmd::AppSurface(id, w)) => state.with_backend(|b| {
            b.as_any().downcast_mut::<AndroidBackend>().unwrap().set_root(id, w.map(Win::into_raw))
        }),
        channel::Event::Msg(Cmd::AppSize(id, w, h)) => state.app_window_size(id, (w, h)),
        channel::Event::Msg(Cmd::AppClose(id)) => state.app_window_close(id),
        channel::Event::Msg(Cmd::AppFocus(id)) => state.app_window_focus(id),
        channel::Event::Msg(Cmd::AppGone(id)) => state.app_window_gone(id),
        channel::Event::Msg(Cmd::PerApp(on)) => state.set_per_app(on),
        channel::Event::Msg(Cmd::Dark(on)) => state.set_dark(on),
        channel::Event::Msg(Cmd::Nested(on)) => state.set_nested(on),
        channel::Event::Msg(Cmd::NestedDesktop(name)) => state.set_nested_name(&name),
        channel::Event::Msg(Cmd::Touch(on)) => state.set_touch(on),
        channel::Event::Msg(Cmd::SwitcherInset(top, bottom)) => state.set_switcher_inset(top, bottom),
        channel::Event::Msg(Cmd::OpenSwitcher) => {
            let now = (state.clock)();
            let opened = state.switcher_open_by_touch(now);
            log::info!("switcher: opened by touch: {opened}");
        }
        channel::Event::Msg(Cmd::Scale(k)) => state.set_scale(k),
        channel::Event::Msg(Cmd::Refresh(mhz)) => state.set_refresh(mhz),
        channel::Event::Msg(Cmd::Ime(before, after, commit, preedit)) => state.ime_update(before, after, commit, preedit),
        channel::Event::Msg(Cmd::Stylus(root, s)) => state.handle_stylus(root, s),
        channel::Event::Msg(Cmd::TypeText(t)) => state.type_text(&t),
        channel::Event::Msg(Cmd::CaptureLost) => state.release_constraint(),
        channel::Event::Msg(Cmd::TouchSlop(px)) => state.set_touch_slop(px),
        channel::Event::Msg(Cmd::TouchChoices(t)) => state.set_touch_choices(&t),
        channel::Event::Msg(Cmd::Clipboard(t)) => state.set_host_clipboard(t),
        channel::Event::Msg(Cmd::Paste(t)) => state.paste_text(t),
        channel::Event::Msg(Cmd::Layout(n)) => state.set_layout(&n),
        channel::Event::Msg(Cmd::WindowIcon(id, reply)) => {
            let _ = reply.send(state.windows.iter().find(|w| w.id == id).and_then(|w| w.own_icon.clone()));
        }
        channel::Event::Msg(Cmd::Stop) | channel::Event::Closed => stop2.set(true),
    })?;
    while !stop.get() {
        server.dispatch(None)?;
    }
    log::info!("compositor stopping; allocator {:?}", allocator.stats());
    server.state.stop_xwayland();
    Ok(())
}

#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeStart(
    mut env: JNIEnv,
    class: JClass,
    runtime_dir: JString,
    xkb_root: JString,
    launcher: JString,
    rootfs: JString,
    state_dir: JString,
    driver: jni::sys::jint,
    user: JString,
    tools: JString,
) {
    if JVM.get().is_none() {
        if let (Ok(vm), Ok(cls)) = (env.get_java_vm(), env.new_global_ref(&class)) {
            let _ = JVM.set((vm, cls));
        }
    }
    android_logger::init_once(android_logger::Config::default().with_tag("kestrel-compositor").with_max_level(log::LevelFilter::Info));
    std::panic::set_hook(Box::new(|info| log::error!("panic: {info}")));
    let mut cmds = CMDS.lock().unwrap();
    if cmds.is_some() {
        return;
    }
    let dir: String = env.get_string(&runtime_dir).map(Into::into).unwrap_or_default();
    let xkb: String = env.get_string(&xkb_root).map(Into::into).unwrap_or_default();
    let mut s = |j: &JString| -> String { env.get_string(j).map(Into::into).unwrap_or_default() };
    let (launcher, rootfs, state_dir, tools) = (s(&launcher), s(&rootfs), s(&state_dir), s(&tools));
    // the desktop user is the account of uid 70000, whatever it is called after a rename;
    // the app resolves it from the guest's passwd and passes it here
    let user = s(&user);
    let user = if user.is_empty() { "kestrel".to_string() } else { user };
    let guest = (!launcher.is_empty()).then(|| crate::xwayland::GuestLaunch {
        launcher: launcher.into(),
        rootfs: rootfs.into(),
        state: state_dir.into(),
        run: dir.clone().into(),
        user,
        tools: tools.into(),
    });
    let driver = crate::backend::Driver::from_ordinal(driver);
    log::info!("graphics driver: {driver:?}");
    let (tx, rx) = channel::channel();
    *cmds = Some(tx);
    thread::Builder::new()
        .name("kestrel-compositor".into())
        .spawn(move || {
            // attached once, up front: the JVM renames a thread it attaches ("Thread-N"), so the
            // name goes back afterwards (profiles and top show which thread is the compositor)
            if let Some((vm, _)) = JVM.get() {
                let _ = vm.attach_current_thread_permanently();
            }
            unsafe { libc::prctl(libc::PR_SET_NAME, c"kestrel-comp".as_ptr() as libc::c_ulong, 0, 0, 0) };
            // whatever happens (error or panic), the slot is cleared so the app can start again
            let r = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| run(dir, xkb, guest, driver, rx)));
            match r {
                Ok(Err(e)) => log::error!("compositor stopped: {e}"),
                Err(_) => log::error!("compositor panicked; it can be started again"),
                Ok(Ok(())) => {}
            }
            *CMDS.lock().unwrap() = None;
            // its per-app windows (and a drag it carried) end with it
            call_static_void("onStopped");
        })
        .unwrap();
}

#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeSetSurface(env: JNIEnv, _class: JClass, surface: JObject) {
    // the window reference is released by the backend when replaced, or by Win's drop
    let window = window_of(&env, &surface);
    let cmds = CMDS.lock().unwrap();
    if let Some(tx) = cmds.as_ref() {
        let _ = tx.send(Cmd::Surface(window));
    } else {
        // no compositor yet: keep the newest surface for when it starts (the old one drops)
        *PENDING_WINDOW.lock().unwrap() = window;
    }
}

#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeStop(_env: JNIEnv, _class: JClass) {
    if let Some(tx) = CMDS.lock().unwrap().as_ref() {
        let _ = tx.send(Cmd::Stop);
    }
    // wait (briefly) for the thread to clear the slot so a following start works
    for _ in 0..100 {
        if CMDS.lock().unwrap().is_none() {
            return;
        }
        thread::sleep(Duration::from_millis(10));
    }
}

/// `nativeInput(kind, a, b, x, y, time)`: one Android input event, see `Compositor.kt` for kinds.
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeInput(_env: JNIEnv, _class: JClass, kind: i32, a: i32, b: i32, x: f32, y: f32, time: i64) {
    if let Some(ev) = decode_input(kind, a, b, x, y, time) {
        send(Cmd::Input(ev));
    }
}

fn decode_input(kind: i32, a: i32, b: i32, x: f32, y: f32, time: i64) -> Option<crate::input::InputEvent> {
    use crate::input::{InputEvent as E, TouchKind as T};
    let t = time as u32;
    Some(match kind {
        0 => E::Key { code: a as u32, pressed: b != 0, time: t },
        1 => E::PointerMotion { x: x as f64, y: y as f64, time: t },
        2 => E::PointerButton { button: a as u32, pressed: b != 0, time: t },
        3 => E::Scroll { horizontal: x, vertical: y, continuous: a != 0, time: t },
        4 => E::Touch { kind: [T::Down, T::Motion, T::Up, T::Cancel][(a as usize).min(3)], id: b, x: x as f64, y: y as f64, time: t },
        5 => E::TouchFrame,
        6 => E::PointerRelative { dx: x as f64, dy: y as f64, time: t },
        7 => E::FocusLost { time: t },
        8 => E::HidePointer,
        9 => E::Back { time: t },
        _ => return None,
    })
}

/// Presented scenes so far (the app's overlay derives frames per second from it).
pub(crate) static PRESENTED: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

/// `nativeFrames()`: scenes presented since the compositor started.
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeFrames(_env: JNIEnv, _class: JClass) -> i64 {
    PRESENTED.load(std::sync::atomic::Ordering::Relaxed) as i64
}

fn send(cmd: Cmd) {
    if let Some(tx) = CMDS.lock().unwrap().as_ref() {
        let _ = tx.send(cmd);
    }
}

/// `nativeSetAppSurface(id, surface)`: a per-app window's surface, or null when it went away.
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeSetAppSurface(env: JNIEnv, _class: JClass, id: i32, surface: JObject) {
    // not sent (no compositor): dropped, and with it the window reference
    send(Cmd::AppSurface(id as u32, window_of(&env, &surface)));
}

#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeAppWindowSize(_env: JNIEnv, _class: JClass, id: i32, w: i32, h: i32) {
    send(Cmd::AppSize(id as u32, w, h));
}

#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeAppWindowClose(_env: JNIEnv, _class: JClass, id: i32) {
    send(Cmd::AppClose(id as u32));
}

#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeAppWindowFocus(_env: JNIEnv, _class: JClass, id: i32) {
    send(Cmd::AppFocus(id as u32));
}

#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeAppWindowGone(_env: JNIEnv, _class: JClass, id: i32) {
    send(Cmd::AppGone(id as u32));
}

/// `nativeWindowIcon(id)`: the icon window `id` gave itself (xdg-toplevel-icon), as its width and
/// height (big-endian 32-bit) and then premultiplied RGBA rows; null when it has none (or the
/// compositor does not answer within half a second). Called off the UI thread.
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeWindowIcon(env: JNIEnv, _class: JClass, id: i32) -> jni::sys::jbyteArray {
    let (tx, rx) = std::sync::mpsc::channel();
    send(Cmd::WindowIcon(id as u32, tx));
    let Ok(Some(icon)) = rx.recv_timeout(Duration::from_millis(500)) else { return std::ptr::null_mut() };
    let mut bytes = Vec::with_capacity(8 + icon.rgba.len());
    bytes.extend((icon.w as i32).to_be_bytes());
    bytes.extend((icon.h as i32).to_be_bytes());
    bytes.extend_from_slice(&icon.rgba);
    env.byte_array_from_slice(&bytes).map(|a| a.into_raw()).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeSetPerApp(_env: JNIEnv, _class: JClass, on: jni::sys::jboolean) {
    send(Cmd::PerApp(on != 0));
}

/// Android's dark mode: the compositor's title bars follow it.
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeSetDark(_env: JNIEnv, _class: JClass, on: jni::sys::jboolean) {
    send(Cmd::Dark(on != 0));
}

/// A full desktop (KDE Plasma, GNOME) runs its own compositor nested in the desktop window.
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeSetNested(_env: JNIEnv, _class: JClass, on: jni::sys::jboolean) {
    send(Cmd::Nested(on != 0));
}

/// `nativeSetNestedDesktop(name)`: which desktop runs nested (`plasma`, `gnome`), for the touch
/// choice that applies to the whole desktop.
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeSetNestedDesktop(mut env: JNIEnv, _class: JClass, name: JString) {
    let Ok(n) = env.get_string(&name).map(String::from) else { return };
    send(Cmd::NestedDesktop(n));
}

/// The touch shell's session: main windows open maximized.
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeSetTouch(_env: JNIEnv, _class: JClass, on: jni::sys::jboolean) {
    send(Cmd::Touch(on != 0));
}

/// `nativeInputFrom(root, kind, a, b, x, y, time)`: as nativeInput, from per-app window `root`.
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeInputFrom(_env: JNIEnv, _class: JClass, root: i32, kind: i32, a: i32, b: i32, x: f32, y: f32, time: i64) {
    if let Some(ev) = decode_input(kind, a, b, x, y, time) {
        send(Cmd::InputFrom(root as u32, ev));
    }
}

/// `nativeImeUpdate(deleteBefore, deleteAfter, commit, preedit, preeditBegin, preeditEnd)`: what
/// the on-screen keyboard did (byte lengths and offsets; null strings: none).
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeImeUpdate(mut env: JNIEnv, _class: JClass, before: i32, after: i32, commit: JString, preedit: JString, pb: i32, pe: i32) {
    let mut s = |j: &JString| -> Option<String> { (!j.is_null()).then(|| env.get_string(j).map(Into::into).ok()).flatten() };
    let commit = s(&commit);
    let preedit = s(&preedit).map(|p| (p, pb, pe));
    send(Cmd::Ime(before.max(0) as u32, after.max(0) as u32, commit, preedit));
}

/// `nativeStylus(root, x, y, pressure, tiltX, tiltY, flags, time)`: the S Pen's state over host
/// window `root` (pixels; tilt in degrees; flags: 1 near, 2 touching, 4 side button, 8 eraser).
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeStylus(_env: JNIEnv, _class: JClass, root: i32, x: f32, y: f32, pressure: f32, tilt_x: f32, tilt_y: f32, flags: i32, time: i64) {
    let s = crate::tablet::Stylus {
        x: x as f64,
        y: y as f64,
        pressure: (pressure as f64).clamp(0.0, 1.0),
        tilt_x: (tilt_x as f64).clamp(-90.0, 90.0),
        tilt_y: (tilt_y as f64).clamp(-90.0, 90.0),
        near: flags & 1 != 0,
        touching: flags & 2 != 0,
        button: flags & 4 != 0,
        eraser: flags & 8 != 0,
        time: time as u32,
    };
    send(Cmd::Stylus(root.max(0) as u32, s));
}

/// `nativeCaptureLost()`: Android ended the mouse capture; the pointer lock ends with it.
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeCaptureLost(_env: JNIEnv, _class: JClass) {
    send(Cmd::CaptureLost);
}

/// `nativeTypeText(text)`: text typed as key presses into the focused app.
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeTypeText(mut env: JNIEnv, _class: JClass, text: JString) {
    if let Ok(t) = env.get_string(&text) {
        let t: String = t.into();
        send(Cmd::TypeText(t.chars().take(1000).collect()));
    }
}

/// `nativeSetRefresh(hz)`: the refresh rate of the display the desktop window is on.
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeSetRefresh(_env: JNIEnv, _class: JClass, hz: f32) {
    if hz.is_finite() && hz > 0.0 {
        send(Cmd::Refresh((hz * 1000.0).round() as i32));
    }
}

/// `nativeSetScale(scale)`: output scale (1.0-3.0, 0.25 steps).
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeSetScale(_env: JNIEnv, _class: JClass, scale: f32) {
    send(Cmd::Scale(scale as f64));
}

/// `nativeSetClipboard(text)`: Android's clipboard text, offered to Linux.
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeSetClipboard(mut env: JNIEnv, _class: JClass, text: JString) {
    let Ok(t) = env.get_string(&text).map(String::from) else { return };
    send(Cmd::Clipboard(t));
}

/// `nativePaste(text)`: the bubble's Paste: `text` on the clipboard and the primary selection, then Shift+Insert.
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativePaste(mut env: JNIEnv, _class: JClass, text: JString) {
    let Ok(t) = env.get_string(&text).map(String::from) else { return };
    send(Cmd::Paste(t));
}

/// `nativeSetLayout(name)`: the keyboard layout (an xkb layout name such as `us`, `de`), debug.
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeSetLayout(mut env: JNIEnv, _class: JClass, name: JString) {
    let Ok(n) = env.get_string(&name).map(String::from) else { return };
    send(Cmd::Layout(n));
}

/// `nativeSetSwitcherInset(top, bottom)`: output pixels of the desktop's picture out of view at its
/// top and bottom while the on-screen keyboard is up (the window switcher is placed in the rest).
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeSetSwitcherInset(_env: JNIEnv, _class: JClass, top: i32, bottom: i32) {
    send(Cmd::SwitcherInset(top, bottom));
}

/// `nativeOpenSwitcher()`: the window switcher opens by touch (the quick panel's button); nothing
/// happens where it is not wanted or no window is listed.
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeOpenSwitcher(_env: JNIEnv, _class: JClass) {
    send(Cmd::OpenSwitcher);
}

/// `nativeSetTouchSlop(px)`: the distance a finger must move to count as moved, in output pixels
/// (8 dp).
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeSetTouchSlop(_env: JNIEnv, _class: JClass, px: f32) {
    if px.is_finite() && px > 0.0 {
        send(Cmd::TouchSlop(px as f64));
    }
}

/// `nativeSetTouchChoices(text)`: the per-app touch choices, lines `<app id>\t<kestrel|plain>`.
#[no_mangle]
pub extern "system" fn Java_app_kestrel_linux_Compositor_nativeSetTouchChoices(mut env: JNIEnv, _class: JClass, text: JString) {
    let Ok(t) = env.get_string(&text).map(String::from) else { return };
    send(Cmd::TouchChoices(t));
}
