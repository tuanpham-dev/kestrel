//! Android presentation: one `ASurfaceControl` per Wayland surface under a root layer
//! made from the Activity's window, updated by one `ASurfaceTransaction` per scene.
//!
//! Buffers:
//! - allocator dmabufs (found by inode through [`Allocator::lookup`]) are shown directly;
//! - `wl_shm` buffers and foreign dmabufs are copied into a per-surface ring of 3
//!   `AHardwareBuffer`s, and the client's buffer is released at once.
//!
//! A buffer that was on screen is released (the client's `wl_buffer.release`, or its ring slot
//! freed) only after SurfaceFlinger's previous-release fence for that layer has signalled: the
//! transaction's completion callback (a binder thread) hands the fences to a waiter thread, which
//! queues the releases and wakes the compositor thread through an eventfd.
//!
//! Every layer is reparented to null before its `ASurfaceControl` is released, on every path:
//! leftover layers force SurfaceFlinger into GPU composition for the whole display.

mod sys;
mod timing;

/// The fences of the GPU work still writing a client's dmabuf, as a sync file
/// (`DMA_BUF_IOCTL_EXPORT_SYNC_FILE`, kernel 6.0 and newer or backported); -1 when the kernel has no
/// such ioctl or the buffer has no pending work. Without it SurfaceFlinger may read a buffer the
/// client's GPU has not finished: partial frames (tearing).
fn dmabuf_read_fence(dmabuf: RawFd) -> RawFd {
    use std::sync::atomic::{AtomicU8, Ordering};
    // 0 untried, 1 works, 2 unsupported
    static STATE: AtomicU8 = AtomicU8::new(0);
    if STATE.load(Ordering::Relaxed) == 2 {
        wait_implicit(dmabuf);
        return -1;
    }
    #[repr(C)]
    struct ExportSyncFile {
        flags: u32,
        fd: i32,
    }
    // _IOWR('b', 2, struct dma_buf_export_sync_file); DMA_BUF_SYNC_READ = 1
    const DMA_BUF_IOCTL_EXPORT_SYNC_FILE: libc::c_ulong = 0xC008_6202;
    let mut req = ExportSyncFile { flags: 1, fd: -1 };
    let r = unsafe { libc::ioctl(dmabuf, DMA_BUF_IOCTL_EXPORT_SYNC_FILE as _, &mut req as *mut ExportSyncFile) };
    if r == 0 {
        if STATE.swap(1, Ordering::Relaxed) == 0 {
            log::info!("dmabuf acquire fences: sync-file export works");
        }
        req.fd
    } else {
        let e = std::io::Error::last_os_error();
        if matches!(e.raw_os_error(), Some(libc::ENOTTY) | Some(libc::EINVAL) | Some(libc::ENOSYS)) {
            if STATE.swap(2, Ordering::Relaxed) == 0 {
                log::warn!("dmabuf acquire fences: no sync-file export ({e}); buffers are shown without a fence");
            }
        } else {
            // anything else (EACCES from SELinux, EBADF...) is retried for every buffer: say so once
            static LOGGED: AtomicU8 = AtomicU8::new(0);
            if LOGGED.swap(1, Ordering::Relaxed) == 0 {
                log::warn!("dmabuf acquire fences: sync-file export failed unexpectedly ({e}); retried for every buffer");
            }
        }
        wait_implicit(dmabuf);
        -1
    }
}

use crate::dmabuf_cpu::{sync as dmabuf_sync, READ_END as DMA_BUF_SYNC_END, READ_START as DMA_BUF_SYNC_START};

/// Without sync-file export: waits at most 8 ms for the GPU work still writing the dmabuf.
fn wait_implicit(dmabuf: RawFd) {
    crate::dmabuf_cpu::wait_ready(dmabuf, 8);
}

use std::{
    collections::HashMap,
    ffi::{c_void, CString},
    os::fd::{AsFd, AsRawFd, FromRawFd, OwnedFd, RawFd},
    ptr,
    sync::{mpsc, Arc, Mutex},
    thread,
};

use smithay::reexports::wayland_server::{backend::ObjectId, protocol::wl_buffer::WlBuffer, Resource};

use super::{Backend, Events};
use crate::{
    alloc::{
        ahb::{Ahb, AhbBacking},
        Allocator, Entry,
    },
    scene::{BufferKind, Scene},
};

const RING: usize = 3;
/// The ring grows to this many copy buffers before a frame is dropped (slots free only after
/// SurfaceFlinger's release fence, which can trail the next latch).
const RING_MAX: usize = 6;
/// SurfaceFlinger composited 12 layers in hardware on the tablet and held 120 Hz with GPU
/// composition up to 16. Above that a merge pass is needed (not built yet).
const LAYER_WARN: usize = 16;

/// Something that must wait for SurfaceFlinger to stop reading a buffer.
enum Release {
    /// A client's allocator buffer: send `wl_buffer.release`, drop our reference.
    Client(Arc<Entry<Ahb>>, WlBuffer),
    /// One of our copy buffers: free the ring slot.
    Slot(ObjectId, usize),
    /// Scene `seq` reached the display at this CLOCK_MONOTONIC time (None: unknown), read from
    /// the transaction's present fence (presentation-time feedback).
    Presented(u64, Option<std::time::Duration>),
}
// WlBuffer and Arc<Entry<Ahb>> are Send; ObjectId too.

struct Completion {
    /// (layer, what it showed before this transaction); a null layer means "no fence to wait for".
    releases: Vec<(*mut sys::ASurfaceControl, Release)>,
    waiter: mpsc::Sender<(Option<OwnedFd>, Release)>,
    /// Layers released by this transaction (reparented to null): released after completion.
    dead: Vec<*mut sys::ASurfaceControl>,
    /// The scene this transaction shows.
    seq: u64,
}

unsafe extern "C" fn on_complete(ctx: *mut c_void, stats: *mut sys::ASurfaceTransactionStats) {
    let c = Box::from_raw(ctx as *mut Completion);
    for (sc, r) in c.releases {
        let fence = if sc.is_null() {
            None
        } else {
            let fd = sys::ASurfaceTransactionStats_getPreviousReleaseFenceFd(stats, sc);
            (fd >= 0).then(|| OwnedFd::from_raw_fd(fd))
        };
        let _ = c.waiter.send((fence, r));
    }
    for sc in c.dead {
        sys::ASurfaceControl_release(sc);
    }
    let fd = sys::ASurfaceTransactionStats_getPresentFenceFd(stats);
    let _ = c.waiter.send(((fd >= 0).then(|| OwnedFd::from_raw_fd(fd)), Release::Presented(c.seq, None)));
}

/// When a signalled sync file signalled (CLOCK_MONOTONIC): the latest of its fences' timestamps
/// (`SYNC_IOC_FILE_INFO`).
fn fence_time(fd: std::os::fd::RawFd) -> Option<std::time::Duration> {
    #[repr(C)]
    struct FileInfo { name: [u8; 32], status: i32, flags: u32, num_fences: u32, pad: u32, sync_fence_info: u64 }
    #[repr(C)]
    #[derive(Clone, Copy)]
    struct FenceInfo { obj_name: [u8; 32], driver_name: [u8; 32], status: i32, flags: u32, timestamp_ns: u64 }
    const SYNC_IOC_FILE_INFO: libc::c_int = 0xC038_3E04u32 as libc::c_int; // _IOWR('>', 4, 56 bytes)
    let mut info: FileInfo = unsafe { std::mem::zeroed() };
    if unsafe { libc::ioctl(fd, SYNC_IOC_FILE_INFO as _, &mut info) } < 0 || info.status != 1 || info.num_fences == 0 || info.num_fences > 16 {
        return None;
    }
    let mut fences = vec![unsafe { std::mem::zeroed::<FenceInfo>() }; info.num_fences as usize];
    info.sync_fence_info = fences.as_mut_ptr() as u64;
    if unsafe { libc::ioctl(fd, SYNC_IOC_FILE_INFO as _, &mut info) } < 0 {
        return None;
    }
    fences.iter().map(|f| f.timestamp_ns).max().filter(|t| *t > 0).map(std::time::Duration::from_nanos)
}

struct RingBuf {
    ahb: Ahb,
    width: u32,
    height: u32,
    stride_px: u32,
    busy: bool,
}

/// What a layer currently shows.
enum Shown {
    Client(Arc<Entry<Ahb>>, WlBuffer),
    Slot(usize),
}

struct Root {
    window: *mut c_void,
    sc: *mut sys::ASurfaceControl,
}

/// `ADATASPACE_BT709`: BT.709 primaries and transfer, limited range.
const ADATASPACE_BT709: i32 = 281_083_904;

struct Surf {
    sc: *mut sys::ASurfaceControl,
    /// The root it is parented to (u32::MAX: none, its window went away).
    root: u32,
    /// The surface, to drop the layer once the client destroys it.
    wl: smithay::reexports::wayland_server::protocol::wl_surface::WlSurface,
    shown: Option<Shown>,
    ring: Vec<Option<RingBuf>>,
    /// Hidden because it left the scene (minimized window, cursor after touch); content kept.
    hidden: bool,
    /// Geometry (source, destination), z-order and opacity last set on the layer: only changes
    /// are sent (a transaction carries per-layer state for every layer it touches).
    props: Option<([i32; 8], i32, bool)>,
    /// Frame rate voted for the layer (mHz), 0: none.
    rate: i32,
    /// Shows decoded video (BT.709 YUV): its buffers' data space is set.
    video: bool,
    /// How quickly its new buffers come: a game asks for the full rate.
    pace: crate::pace::Pace,
}

/// A compositor-drawn bar (a window's server-side title bar) on its own layer.
struct DecoSurf {
    sc: *mut sys::ASurfaceControl,
    root: u32,
    /// The image shown (`DecoImage::id`).
    image: u64,
    /// Geometry and z-order last set (None: hidden, or not set yet).
    props: Option<([i32; 8], i32)>,
}

pub struct AndroidBackend {
    /// What draws the guest's graphics: decides the `linux-dmabuf` main device.
    driver: crate::backend::Driver,
    /// Matches clients' dmabufs to AHardwareBuffers.
    pub allocator: Arc<Allocator<AhbBacking>>,
    /// Root layers by host window: 0 = the desktop Activity, others = per-app windows.
    roots: HashMap<u32, Root>,
    size: (i32, i32),
    /// Refresh of the display the desktop window is on (mHz), from the app.
    refresh: i32,
    surfaces: HashMap<ObjectId, Surf>,
    decos: HashMap<u32, DecoSurf>,
    waiter: mpsc::Sender<(Option<OwnedFd>, Release)>,
    inbox: Arc<Mutex<Vec<Release>>>,
    wake: OwnedFd,
    presented: u64,
    copies: u64,
    direct: u64,
    clock: Arc<timing::Clock>,
    last_apply: std::time::Instant,
    last_log: std::time::Instant,
    logged_layers: Vec<(u32, i32, i32)>,
    dispatches: u64,
    seen_latches: u32,
    host_cursor: Option<&'static str>,
}

unsafe extern "C" fn on_commit(ctx: *mut c_void, _stats: *mut sys::ASurfaceTransactionStats) {
    let clock = Arc::from_raw(ctx as *const timing::Clock);
    clock.latched();
}

impl AndroidBackend {
    /// Fails (instead of aborting the process on an invalid descriptor) when the system refuses a
    /// descriptor, as a session that starts and ends at once can leave it short of them.
    pub fn new(allocator: Arc<Allocator<AhbBacking>>, driver: crate::backend::Driver) -> std::io::Result<Self> {
        let wake = unsafe { libc::eventfd(0, libc::EFD_CLOEXEC | libc::EFD_NONBLOCK) };
        if wake < 0 {
            return Err(std::io::Error::last_os_error());
        }
        let wake = unsafe { OwnedFd::from_raw_fd(wake) };
        let inbox = Arc::new(Mutex::new(Vec::new()));
        let (tx, rx) = mpsc::channel::<(Option<OwnedFd>, Release)>();
        let (inbox2, wake2) = (inbox.clone(), wake.try_clone()?);
        thread::Builder::new()
            .name("kestrel-fences".into())
            .spawn(move || {
                // fences signal in submission order closely enough that waiting one by one is fine
                for (fence, mut r) in rx {
                    if let Some(f) = &fence {
                        // a present report must not hold buffer releases queued behind it for long
                        let timeout = if matches!(r, Release::Presented(..)) { 100 } else { 2000 };
                        let mut p = libc::pollfd { fd: f.as_raw_fd(), events: libc::POLLIN, revents: 0 };
                        while unsafe { libc::poll(&mut p, 1, timeout) } < 0 && std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {}
                    }
                    if let Release::Presented(seq, _) = r {
                        r = Release::Presented(seq, fence.as_ref().and_then(|f| fence_time(f.as_raw_fd())));
                    }
                    inbox2.lock().unwrap().push(r);
                    unsafe { libc::eventfd_write(wake2.as_raw_fd(), 1) };
                }
            })
            .unwrap();
        let clock = timing::Clock::start(wake.try_clone()?)?;
        Ok(AndroidBackend {
            driver,
            clock,
            last_apply: std::time::Instant::now(),
            refresh: 60_000,
            last_log: std::time::Instant::now(),
            logged_layers: Vec::new(),
            dispatches: 0,
            seen_latches: 0,
            host_cursor: Some("default"),
            allocator,
            roots: HashMap::new(),
            size: (1920, 1080),
            surfaces: HashMap::new(),
            decos: HashMap::new(),
            waiter: tx,
            inbox,
            wake,
            presented: 0,
            copies: 0,
            direct: 0,
        })
    }

    /// The desktop Activity's window (root 0).
    pub fn set_window(&mut self, window: Option<*mut c_void>) {
        self.set_root(0, window);
    }

    /// Takes ownership of a window reference (from `ANativeWindow_fromSurface`) for host window
    /// `id`, or None when it went away. Its layers move to the new root in one transaction.
    pub fn set_root(&mut self, id: u32, window: Option<*mut c_void>) {
        unsafe {
            let new_sc = match window {
                Some(w) => {
                    let (wd, ht) = (ndk_sys::ANativeWindow_getWidth(w as *mut _), ndk_sys::ANativeWindow_getHeight(w as *mut _));
                    if id == 0 && wd > 0 && ht > 0 {
                        self.size = (wd, ht);
                    }
                    log::info!("window {id}: {wd}x{ht}");
                    let name = CString::new(format!("kestrel-root-{id}")).unwrap();
                    sys::ASurfaceControl_createFromWindow(w as *mut _, name.as_ptr())
                }
                None => ptr::null_mut(),
            };
            let t = sys::ASurfaceTransaction_create();
            let mut stale: Vec<*mut sys::ASurfaceControl> = Vec::new();
            for s in self.surfaces.values_mut().filter(|s| s.root == id) {
                sys::ASurfaceTransaction_reparent(t, s.sc, new_sc);
                if new_sc.is_null() {
                    s.root = u32::MAX;
                }
            }
            // bars follow their root too; with no root left they go
            for d in self.decos.values_mut().filter(|d| d.root == id) {
                sys::ASurfaceTransaction_reparent(t, d.sc, new_sc);
            }
            if new_sc.is_null() {
                let gone: Vec<u32> = self.decos.iter().filter(|(_, d)| d.root == id).map(|(k, _)| *k).collect();
                for k in gone {
                    if let Some(d) = self.decos.remove(&k) {
                        stale.push(d.sc);
                    }
                }
            }
            let old = self.roots.remove(&id);
            if let Some(o) = &old {
                sys::ASurfaceTransaction_reparent(t, o.sc, ptr::null_mut());
            }
            sys::ASurfaceTransaction_apply(t);
            sys::ASurfaceTransaction_delete(t);
            for sc in stale {
                sys::ASurfaceControl_release(sc);
            }
            if let Some(o) = old {
                sys::ASurfaceControl_release(o.sc);
                ndk_sys::ANativeWindow_release(o.window as *mut _);
            }
            if let Some(w) = window {
                self.roots.insert(id, Root { window: w, sc: new_sc });
            }
        }
    }

    /// The layer for a surface, created under its host window's root on first use (never without
    /// a root: ASurfaceControl_create aborts on a null parent) and reparented when it moves to
    /// another host window. None when that window has no surface right now.
    fn surf(&mut self, t: *mut sys::ASurfaceTransaction, id: &ObjectId, wl: &smithay::reexports::wayland_server::protocol::wl_surface::WlSurface, root: u32) -> Option<*mut sys::ASurfaceControl> {
        let parent = self.roots.get(&root)?.sc;
        let s = self.surfaces.entry(id.clone()).or_insert_with(|| {
            let name = CString::new(format!("kestrel-{}", id.protocol_id())).unwrap();
            let sc = unsafe { sys::ASurfaceControl_create(parent, name.as_ptr()) };
            Surf { sc, root, wl: wl.clone(), shown: None, ring: (0..RING).map(|_| None).collect(), hidden: false, props: None, rate: 0, video: false, pace: Default::default() }
        });
        if s.root != root {
            unsafe { sys::ASurfaceTransaction_reparent(t, s.sc, parent) };
            s.root = root;
        }
        Some(s.sc)
    }

    /// Copies `rows` rows of `width` BGRA/RGBA pixels into a free ring slot; returns the slot.
    fn copy_in(&mut self, id: &ObjectId, width: u32, height: u32, src: *const u8, src_stride: usize, swap_rb: bool) -> Option<usize> {
        let s = self.surfaces.get_mut(id)?;
        // a size change drops the free slots of the old size (busy ones are freed on release)
        if s.ring.iter().flatten().any(|b| b.width != width || b.height != height) {
            for slot in s.ring.iter_mut() {
                if slot.as_ref().map(|b| !b.busy).unwrap_or(false) {
                    *slot = None;
                }
            }
        }
        let free = s.ring.iter().position(|b| matches!(b, Some(b) if !b.busy && b.width == width && b.height == height))
            .or_else(|| s.ring.iter().position(|b| b.is_none()));
        let i = match free {
            Some(i) => i,
            None if s.ring.len() < RING_MAX => {
                s.ring.push(None);
                s.ring.len() - 1
            }
            None => {
                log::warn!("copy ring full ({RING_MAX}): frame dropped");
                return None;
            }
        };
        if s.ring[i].is_none() {
            // read back rarely: the window switcher's pictures of copied windows
            let usage = ndk_sys::AHardwareBuffer_UsageFlags::AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN.0
                | ndk_sys::AHardwareBuffer_UsageFlags::AHARDWAREBUFFER_USAGE_CPU_READ_RARELY.0
                | ndk_sys::AHardwareBuffer_UsageFlags::AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE.0
                | ndk_sys::AHardwareBuffer_UsageFlags::AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY.0;
            // 5 = B8G8R8A8: wl_shm's ARGB8888 byte order, so no swizzle
            let desc = ndk_sys::AHardwareBuffer_Desc { width, height, layers: 1, format: 5, usage: usage as u64, stride: 0, rfu0: 0, rfu1: 0 };
            let mut raw = ptr::null_mut();
            if unsafe { ndk_sys::AHardwareBuffer_allocate(&desc, &mut raw) } != 0 {
                log::warn!("copy buffer {width}x{height}: allocation failed");
                return None;
            }
            let mut d = unsafe { std::mem::zeroed::<ndk_sys::AHardwareBuffer_Desc>() };
            unsafe { ndk_sys::AHardwareBuffer_describe(raw, &mut d) };
            s.ring[i] = Some(RingBuf { ahb: Ahb(raw), width, height, stride_px: d.stride, busy: false });
        }
        let b = s.ring[i].as_mut().unwrap();
        let mut dst: *mut c_void = ptr::null_mut();
        let usage = ndk_sys::AHardwareBuffer_UsageFlags::AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN.0 as u64;
        if unsafe { ndk_sys::AHardwareBuffer_lock(b.ahb.0, usage, -1, ptr::null(), &mut dst) } != 0 {
            return None;
        }
        let row = width as usize * 4;
        for y in 0..height as usize {
            unsafe {
                let s_row = src.add(y * src_stride);
                let d_row = (dst as *mut u8).add(y * b.stride_px as usize * 4);
                if swap_rb {
                    for x in 0..width as usize {
                        let p = s_row.add(x * 4);
                        let q = d_row.add(x * 4);
                        *q = *p.add(2);
                        *q.add(1) = *p.add(1);
                        *q.add(2) = *p;
                        *q.add(3) = *p.add(3);
                    }
                } else {
                    ptr::copy_nonoverlapping(s_row, d_row, row);
                }
            }
        }
        unsafe { ndk_sys::AHardwareBuffer_unlock(b.ahb.0, ptr::null_mut()) };
        b.busy = true;
        self.copies += 1;
        Some(i)
    }

    /// A new buffer holding a compositor-drawn bitmap (premultiplied BGRA).
    fn deco_buffer(img: &crate::scene::DecoImage) -> Option<Ahb> {
        let usage = ndk_sys::AHardwareBuffer_UsageFlags::AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN.0
            | ndk_sys::AHardwareBuffer_UsageFlags::AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE.0
            | ndk_sys::AHardwareBuffer_UsageFlags::AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY.0;
        let desc = ndk_sys::AHardwareBuffer_Desc { width: img.w, height: img.h, layers: 1, format: 5, usage: usage as u64, stride: 0, rfu0: 0, rfu1: 0 };
        let mut raw = ptr::null_mut();
        if unsafe { ndk_sys::AHardwareBuffer_allocate(&desc, &mut raw) } != 0 {
            return None;
        }
        let ahb = Ahb(raw);
        let mut d = unsafe { std::mem::zeroed::<ndk_sys::AHardwareBuffer_Desc>() };
        unsafe { ndk_sys::AHardwareBuffer_describe(raw, &mut d) };
        let mut dst: *mut c_void = ptr::null_mut();
        let wusage = ndk_sys::AHardwareBuffer_UsageFlags::AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN.0 as u64;
        if unsafe { ndk_sys::AHardwareBuffer_lock(raw, wusage, -1, ptr::null(), &mut dst) } != 0 {
            return None;
        }
        let row = img.w as usize * 4;
        for y in 0..img.h as usize {
            unsafe { ptr::copy_nonoverlapping(img.pixels.as_ptr().add(y * row), (dst as *mut u8).add(y * d.stride as usize * 4), row) };
        }
        unsafe { ndk_sys::AHardwareBuffer_unlock(raw, ptr::null_mut()) };
        Some(ahb)
    }

    fn release_now(&mut self, r: Release) {
        match r {
            Release::Client(entry, wl) => {
                if wl.is_alive() {
                    wl.release();
                }
                drop(entry);
            }
            Release::Slot(id, i) => {
                if let Some(Some(b)) = self.surfaces.get_mut(&id).and_then(|s| s.ring.get_mut(i)) {
                    b.busy = false;
                }
            }
            Release::Presented(..) => {}
        }
    }

    fn release_of(&self, id: &ObjectId, shown: Shown) -> Release {
        match shown {
            Shown::Client(e, wl) => Release::Client(e, wl),
            Shown::Slot(i) => Release::Slot(id.clone(), i),
        }
    }
}

impl Drop for AndroidBackend {
    fn drop(&mut self) {
        self.clock.stop();
        unsafe {
            let t = sys::ASurfaceTransaction_create();
            for s in self.surfaces.values() {
                sys::ASurfaceTransaction_reparent(t, s.sc, ptr::null_mut());
            }
            for r in self.roots.values() {
                sys::ASurfaceTransaction_reparent(t, r.sc, ptr::null_mut());
            }
            sys::ASurfaceTransaction_apply(t);
            sys::ASurfaceTransaction_delete(t);
            for (_, s) in self.surfaces.drain() {
                sys::ASurfaceControl_release(s.sc);
            }
            for (_, r) in self.roots.drain() {
                sys::ASurfaceControl_release(r.sc);
                ndk_sys::ANativeWindow_release(r.window as *mut _);
            }
        }
    }
}

impl Backend for AndroidBackend {
    fn mode(&self) -> ((i32, i32), i32) {
        (self.size, self.refresh)
    }
    /// A client buffer shown directly is released when the display is done with it.
    fn holds(&self, buffer: &WlBuffer) -> bool {
        self.surfaces.values().any(|s| matches!(&s.shown, Some(Shown::Client(_, wl)) if wl == buffer))
    }

    fn dmabuf_device(&self) -> Option<u64> {
        // the node is stat'd here, Android-side: a guest's view of /dev has neither device
        let node = self.driver.dmabuf_node()?;
        let mut st: libc::stat = unsafe { std::mem::zeroed() };
        let ok = unsafe { libc::stat(node.as_ptr(), &mut st) } == 0;
        if !ok {
            log::warn!("linux-dmabuf: no {} ({}), no dmabuf global", node.to_string_lossy(), std::io::Error::last_os_error());
        }
        ok.then_some(st.st_rdev as u64)
    }

    fn wake_fd(&self) -> Option<RawFd> {
        Some(self.wake.as_raw_fd())
    }

    fn dispatch(&mut self) -> Events {
        let mut v = [0u8; 8];
        unsafe { libc::read(self.wake.as_raw_fd(), v.as_mut_ptr() as *mut _, 8) };
        let items: Vec<Release> = std::mem::take(&mut *self.inbox.lock().unwrap());
        let mut presented = Vec::new();
        for r in items {
            match r {
                Release::Presented(seq, t) => presented.push((seq, t)),
                r => self.release_now(r),
            }
        }
        let ns = self.clock.vsync_ns.swap(0, std::sync::atomic::Ordering::SeqCst);
        let latches = self.clock.latches.load(std::sync::atomic::Ordering::SeqCst);
        let latched = latches != self.seen_latches;
        self.seen_latches = latches;
        self.dispatches += 1;
        if self.last_log.elapsed().as_secs() >= 2 {
            self.last_log = std::time::Instant::now();
            use std::sync::atomic::Ordering::Relaxed;
            log::info!("timing: presented {} vsyncs {} latches {} in_flight {}", self.presented, self.clock.vsyncs.load(Relaxed), self.clock.latches.load(Relaxed), self.clock.in_flight.load(Relaxed));
        }
        Events { latched, vsync_ms: (ns > 0).then(|| (ns / 1_000_000) as u32), presented }
    }

    fn paces_frames(&self) -> bool {
        true
    }

    fn reports_presentation(&self) -> bool {
        true
    }

    fn presenting(&self) -> bool {
        !self.roots.is_empty()
    }

    fn ready(&self) -> bool {
        // a window to present on; one transaction in flight at a time; never wait more than ~6
        // refreshes for a lost callback
        !self.roots.is_empty()
            && (self.clock.in_flight.load(std::sync::atomic::Ordering::SeqCst) == 0 || self.last_apply.elapsed().as_millis() > 50)
    }

    fn set_host_cursor(&mut self, name: Option<&'static str>) {
        if self.host_cursor != name {
            self.host_cursor = name;
            crate::android::host_cursor(name);
        }
    }

    fn rate_check_after(&self) -> Option<std::time::Duration> {
        self.surfaces.values().any(|s| !s.video && s.rate != 0).then_some(crate::pace::PAUSE)
    }

    fn drop_idle_rates(&mut self) -> Option<std::time::Duration> {
        let now = std::time::Instant::now();
        let t = unsafe { sys::ASurfaceTransaction_create() };
        for s in self.surfaces.values_mut() {
            if !s.video && s.rate != 0 && s.pace.idle(now) {
                s.rate = 0;
                unsafe { sys::ASurfaceTransaction_setFrameRate(t, s.sc, 0.0, sys::FRAME_RATE_COMPATIBILITY_DEFAULT) };
            }
        }
        unsafe {
            sys::ASurfaceTransaction_apply(t);
            sys::ASurfaceTransaction_delete(t);
        }
        self.rate_check_after()
    }

    fn want_vsync(&mut self, want: bool) {
        self.clock.want(want);
    }

    fn ime_event(&mut self, ev: crate::ime::ImeEvent) {
        crate::android::host_ime_event(ev);
    }

    fn keymap(&mut self, text: String) {
        crate::android::host_keymap(&text);
    }

    fn key_locks(&mut self, caps: bool, num: bool) {
        crate::android::host_key_locks(caps, num);
    }

    fn pointer_capture(&mut self, root: Option<u32>) {
        crate::android::host_pointer_capture(root);
    }

    fn gesture(&mut self, ev: crate::backend::GestureEvent) {
        crate::android::host_gesture(ev);
    }

    fn focus_app(&mut self, app_id: &str, title: &str, kind: u8) {
        crate::android::host_focus_app(app_id, title, kind);
    }

    fn real_clock(&self) -> bool {
        true
    }

    fn has_root(&self, root: u32) -> bool {
        self.roots.contains_key(&root)
    }

    fn set_refresh(&mut self, mhz: i32) {
        self.refresh = mhz.clamp(10_000, 1_000_000);
    }

    fn set_host_cursor_image(&mut self, img: &crate::backend::CursorImage) {
        // the next named cursor must be sent even if it equals the last one
        self.host_cursor = Some("");
        crate::android::host_cursor_image(img);
    }

    fn window_event(&mut self, ev: crate::backend::WindowEvent) {
        crate::android::host_window_event(ev);
    }

    fn read_copy(&mut self, surface: &ObjectId, f: &mut dyn FnMut(&[u8], usize, usize, usize)) -> Option<bool> {
        // a surface never shown has no pixels here, and its client's buffer may be released
        let Some(s) = self.surfaces.get(surface) else { return Some(false) };
        let i = match &s.shown {
            // a client's buffer shown directly: held until the next one replaces it
            Some(Shown::Client(..)) => return None,
            Some(Shown::Slot(i)) => *i,
            None => return Some(false),
        };
        let Some(b) = s.ring.get(i).and_then(|b| b.as_ref()).filter(|b| b.width > 0 && b.height > 0) else { return Some(false) };
        let mut src: *mut c_void = ptr::null_mut();
        let usage = ndk_sys::AHardwareBuffer_UsageFlags::AHARDWAREBUFFER_USAGE_CPU_READ_RARELY.0 as u64;
        if unsafe { ndk_sys::AHardwareBuffer_lock(b.ahb.0, usage, -1, ptr::null(), &mut src) } != 0 || src.is_null() {
            return Some(false);
        }
        let stride = b.stride_px as usize * 4;
        let len = stride * (b.height as usize - 1) + b.width as usize * 4;
        f(unsafe { std::slice::from_raw_parts(src as *const u8, len) }, b.width as usize, b.height as usize, stride);
        unsafe { ndk_sys::AHardwareBuffer_unlock(b.ahb.0, ptr::null_mut()) };
        Some(true)
    }

    fn present(&mut self, scene: &Scene) {
        self.presented += 1;
        crate::android::PRESENTED.store(self.presented, std::sync::atomic::Ordering::Relaxed);
        if scene.layers.len() > LAYER_WARN && self.presented % 600 == 1 {
            log::warn!("{} layers: above the display's comfortable budget ({LAYER_WARN}); merge pass not built", scene.layers.len());
        }
        let mut releases: Vec<(*mut sys::ASurfaceControl, Release)> = Vec::new();
        let mut dead = Vec::new();
        let t = unsafe { sys::ASurfaceTransaction_create() };

        // layers whose surface was destroyed: removed for good
        let dead_ids: Vec<ObjectId> = self.surfaces.iter().filter(|(_, s)| !s.wl.is_alive()).map(|(id, _)| id.clone()).collect();
        for id in dead_ids {
            let mut s = self.surfaces.remove(&id).unwrap();
            unsafe { sys::ASurfaceTransaction_reparent(t, s.sc, ptr::null_mut()) };
            if let Some(Shown::Client(e, wl)) = s.shown.take() {
                releases.push((ptr::null_mut(), Release::Client(e, wl)));
            }
            dead.push(s.sc);
        }
        // layers that left the scene but whose surface lives (minimized, unmapped, a cursor after
        // touch): hidden, content kept for when they come back
        for (id, s) in self.surfaces.iter_mut() {
            let hide = scene.layer_for(id).is_none();
            if hide != s.hidden {
                s.hidden = hide;
                unsafe { sys::ASurfaceTransaction_setVisibility(t, s.sc, if hide { sys::VISIBILITY_HIDE } else { sys::VISIBILITY_SHOW }) };
            }
        }

        for (z, layer) in scene.layers.iter().enumerate() {
            let Some(sc) = self.surf(t, &layer.surface, &layer.wl, layer.root) else {
                // its host window has no surface now: nothing reads this buffer
                if layer.new_buffer {
                    layer.buffer.release();
                }
                continue;
            };
            let (mut bw, mut bh) = (0u32, 0u32);
            if layer.new_buffer {
                // the client's GPU work on a directly shown buffer: SurfaceFlinger waits for this fence
                // before it reads the buffer (-1: none)
                let mut acquire: RawFd = -1;
                let next: Option<(Shown, *mut ndk_sys::AHardwareBuffer)> = match &layer.kind {
                    BufferKind::Dmabuf(d) => {
                        use smithay::backend::allocator::Buffer;
                        let fd = d.handles().next();
                        let is_yuv = d.format().code == smithay::backend::allocator::Fourcc::Nv12;
                        let found = fd.and_then(|fd| if is_yuv { crate::video::lookup(fd.as_fd()) } else { self.allocator.lookup(fd.as_fd()) });
                        // a client's size must fit the decoder's buffer
                        let found = found.filter(|e| !is_yuv || (d.size().w as u32 <= e.width && d.size().h as u32 <= e.rows));
                        match found {
                            Some(entry) => {
                                let p = entry.buf.0;
                                self.direct += 1;
                                if !is_yuv {
                                    if let Some(fd) = fd {
                                        acquire = dmabuf_read_fence(fd.as_raw_fd());
                                    }
                                }
                                Some((Shown::Client(entry, layer.buffer.clone()), p))
                            }
                            None if is_yuv => {
                                // only Android's decoder buffers are shown (by the display hardware)
                                log::warn!("NV12 buffer not from the video decoder: not shown");
                                layer.buffer.release();
                                None
                            }
                            None => {
                                // foreign dmabuf: map it and copy
                                let (w, h) = (d.size().w as u32, d.size().h as u32);

                                let stride = d.strides().next().unwrap_or(w * 4) as usize;
                                let off = d.offsets().next().unwrap_or(0) as usize;
                                // the client sets stride, offset and size: everything read must be inside the dmabuf
                                let need = off.checked_add(stride.checked_mul(h.saturating_sub(1) as usize).unwrap_or(usize::MAX)).and_then(|v| v.checked_add(w as usize * 4));
                                let r = fd.and_then(|fd| {
                                    let size = unsafe { libc::lseek(fd.as_raw_fd(), 0, libc::SEEK_END) };
                                    let len = match need {
                                        Some(n) if stride >= w as usize * 4 && h > 0 && size >= 0 && n <= size as usize => size as usize,
                                        _ => {
                                            log::warn!("foreign dmabuf {w}x{h} stride {stride} offset {off} does not fit its {size} bytes: not shown");
                                            return None;
                                        }
                                    };
                                    let m = unsafe { libc::mmap(ptr::null_mut(), len, libc::PROT_READ, libc::MAP_SHARED, fd.as_raw_fd(), 0) };
                                    if m == libc::MAP_FAILED {
                                        return None;
                                    }
                                    // the client's GPU wrote this memory: wait for its fences, and have the kernel
                                    // invalidate the CPU caches for the read (stale lines show as old pieces of
                                    // the previous frame)
                                    wait_implicit(fd.as_raw_fd());
                                    dmabuf_sync(fd.as_raw_fd(), DMA_BUF_SYNC_START);
                                    use smithay::backend::allocator::Fourcc;
                                    let swap = matches!(d.format().code, Fourcc::Abgr8888 | Fourcc::Xbgr8888);
                                    let slot = self.copy_in(&layer.surface, w, h, unsafe { (m as *const u8).add(off) }, stride, swap);
                                    dmabuf_sync(fd.as_raw_fd(), DMA_BUF_SYNC_END);
                                    unsafe { libc::munmap(m, len) };
                                    slot
                                });
                                layer.buffer.release();
                                r.map(|i| {
                                    let p = self.surfaces[&layer.surface].ring[i].as_ref().unwrap().ahb.0;
                                    (Shown::Slot(i), p)
                                })
                            }
                        }
                    }
                    BufferKind::Shm { width, height, stride, format } => {
                        use smithay::reexports::wayland_server::protocol::wl_shm::Format;
                        let swap = matches!(format, Format::Abgr8888 | Format::Xbgr8888);
                        let supported = matches!(format, Format::Argb8888 | Format::Xrgb8888 | Format::Abgr8888 | Format::Xbgr8888);
                        let (w, h, st) = (*width as u32, *height as u32, *stride as usize);
                        let mut slot = None;
                        if supported {
                            let _ = smithay::wayland::shm::with_buffer_contents(&layer.buffer, |ptr, len, d| {
                                // the client sets stride and offset: every row read must be inside the pool
                                let last = (d.offset as usize).checked_add(st.checked_mul(h.saturating_sub(1) as usize).unwrap_or(usize::MAX)).and_then(|v| v.checked_add(w as usize * 4));
                                if st >= w as usize * 4 && h > 0 && d.offset >= 0 && last.map(|l| l <= len).unwrap_or(false) {
                                    slot = self.copy_in(&layer.surface, w, h, unsafe { ptr.add(d.offset as usize) }, st, swap);
                                }
                            });
                        }
                        layer.buffer.release();
                        slot.map(|i| {
                            let p = self.surfaces[&layer.surface].ring[i].as_ref().unwrap().ahb.0;
                            (Shown::Slot(i), p)
                        })
                    }
                    BufferKind::Other => {
                        layer.buffer.release();
                        None
                    }
                };
                if next.is_none() && acquire >= 0 {
                    unsafe { libc::close(acquire) };
                }
                if let Some((shown, ahb)) = next {
                    // the transaction owns the fence fd
                    unsafe { sys::ASurfaceTransaction_setBuffer(t, sc, ahb, acquire) };
                    let s = self.surfaces.get_mut(&layer.surface).unwrap();
                    let video = matches!(&shown, Shown::Client(e, _) if e.format == crate::video::DRM_NV12);
                    if video != s.video {
                        s.video = video;
                        // BT.709, limited range (what VA-API decoders give players); others: unset
                        unsafe { sys::ASurfaceTransaction_setBufferDataSpace(t, sc, if video { ADATASPACE_BT709 } else { 0 }) };
                    }
                    match s.shown.replace(shown) {
                        // the same client buffer attached again: still shown, released once when replaced
                        Some(Shown::Client(_, wl)) if matches!(&s.shown, Some(Shown::Client(_, now)) if *now == wl) => {}
                        Some(prev) => {
                            let r = self.release_of(&layer.surface, prev);
                            releases.push((sc, r));
                        }
                        None => {}
                    }
                }
            }
            // geometry: source = the buffer's visible pixels, destination = layer rect on the output
            match &layer.kind {
                BufferKind::Dmabuf(d) => {
                    use smithay::backend::allocator::Buffer;
                    bw = d.size().w as u32;
                    bh = d.size().h as u32;
                }
                BufferKind::Shm { width, height, .. } => {
                    bw = *width as u32;
                    bh = *height as u32;
                }
                BufferKind::Other => {}
            }
            let src = match layer.src {
                Some(r) => {
                    let s = layer.buffer_scale as f64;
                    ndk_sys::ARect { left: (r.loc.x * s) as i32, top: (r.loc.y * s) as i32, right: ((r.loc.x + r.size.w) * s) as i32, bottom: ((r.loc.y + r.size.h) * s) as i32 }
                }
                None => ndk_sys::ARect { left: 0, top: 0, right: bw as i32, bottom: bh as i32 },
            };
            // logical -> output pixels; edges rounded separately so neighbours stay seamless
            let k = scene.scale;
            let px = |v: i32| (v as f64 * k).round() as i32;
            let dst = ndk_sys::ARect { left: px(layer.dst.loc.x), top: px(layer.dst.loc.y), right: px(layer.dst.loc.x + layer.dst.size.w), bottom: px(layer.dst.loc.y + layer.dst.size.h) };
            // only what changed since the last scene (visibility is handled above)
            let geo_ok = bw > 0 && bh > 0 && dst.right > dst.left && dst.bottom > dst.top && src.right > src.left && src.bottom > src.top;
            let geo = if geo_ok { [src.left, src.top, src.right, src.bottom, dst.left, dst.top, dst.right, dst.bottom] } else { [0; 8] };
            let props = (geo, z as i32 * 4 + 3, layer.opaque);
            let s = self.surfaces.get_mut(&layer.surface).unwrap();
            let old = s.props.replace(props);
            unsafe {
                if geo_ok && old.map(|o| o.0) != Some(geo) {
                    // crop + scale + position, not setGeometry: setGeometry clips a destination
                    // left of or above the parent to its edge and draws the whole source there, so
                    // a client-side shadow (xdg window geometry at a negative offset) showed in
                    // per-app windows and their far edges were cut off
                    let (sw, sh) = ((src.right - src.left).max(1) as f32, (src.bottom - src.top).max(1) as f32);
                    let (sx, sy) = ((dst.right - dst.left) as f32 / sw, (dst.bottom - dst.top) as f32 / sh);
                    sys::ASurfaceTransaction_setCrop(t, sc, &src);
                    sys::ASurfaceTransaction_setScale(t, sc, sx, sy);
                    sys::ASurfaceTransaction_setPosition(t, sc, (dst.left as f32 - src.left as f32 * sx).round() as i32, (dst.top as f32 - src.top as f32 * sy).round() as i32);
                }
                if old.map(|o| o.1) != Some(z as i32 * 4 + 3) {
                    sys::ASurfaceTransaction_setZOrder(t, sc, z as i32 * 4 + 3);
                }
                if old.map(|o| o.2) != Some(layer.opaque) {
                    sys::ASurfaceTransaction_setBufferTransparency(t, sc, if layer.opaque { sys::TRANSPARENCY_OPAQUE } else { sys::TRANSPARENCY_TRANSLUCENT });
                }
                // video shown directly and a surface redrawing quickly (a game) ask for the panel's
                // full rate: left to itself Android lowers it to 60 Hz under a game drawing fewer
                // frames, which then gets only half through. Other layers ask nothing, so
                // SurfaceFlinger paces the panel by how often they change and lets it idle down
                // (a vote on every layer kept a blinking cursor at the full rate)
                let quick = layer.new_buffer && s.pace.buffer(std::time::Instant::now());
                let want = if s.video || quick { self.refresh } else { 0 };
                if layer.new_buffer && s.rate != want {
                    s.rate = want;
                    sys::ASurfaceTransaction_setFrameRate(t, sc, want as f32 / 1000.0, sys::FRAME_RATE_COMPATIBILITY_DEFAULT);
                }
            }
        }

        // compositor-drawn bitmaps, each just under layer `before` (a bar: the first layer of its
        // window), those with the same `before` by `order`: Z 4n + order under layer n's 4n + 3
        let gone: Vec<u32> = self.decos.keys().filter(|k| !scene.decos.iter().any(|d| d.key == **k)).copied().collect();
        for key in gone {
            if scene.keep_decos {
                // hidden with its picture kept: shown again with no new surface or upload
                let d = self.decos.get_mut(&key).unwrap();
                if d.props.take().is_some() {
                    unsafe { sys::ASurfaceTransaction_setVisibility(t, d.sc, sys::VISIBILITY_HIDE) };
                }
                continue;
            }
            let d = self.decos.remove(&key).unwrap();
            unsafe { sys::ASurfaceTransaction_reparent(t, d.sc, ptr::null_mut()) };
            dead.push(d.sc);
        }
        for d in &scene.decos {
            let Some(parent) = self.roots.get(&d.root).map(|r| r.sc) else { continue };
            let entry = self.decos.entry(d.key).or_insert_with(|| {
                let name = CString::new(format!("kestrel-bar-{}", d.key)).unwrap();
                DecoSurf { sc: unsafe { sys::ASurfaceControl_create(parent, name.as_ptr()) }, root: d.root, image: 0, props: None }
            });
            let sc = entry.sc;
            if entry.image != d.img.id {
                if let Some(ahb) = Self::deco_buffer(&d.img) {
                    // the transaction takes its own reference to the buffer
                    unsafe {
                        sys::ASurfaceTransaction_setBuffer(t, sc, ahb.0, -1);
                        sys::ASurfaceTransaction_setBufferTransparency(t, sc, sys::TRANSPARENCY_TRANSLUCENT);
                    }
                    entry.image = d.img.id;
                }
            }
            let k = scene.scale;
            let px = |v: i32| (v as f64 * k).round() as i32;
            let dst = ndk_sys::ARect { left: px(d.dst.loc.x), top: px(d.dst.loc.y), right: px(d.dst.loc.x + d.dst.size.w), bottom: px(d.dst.loc.y + d.dst.size.h) };
            let src = ndk_sys::ARect { left: 0, top: 0, right: d.crop_w as i32, bottom: d.img.h as i32 };
            let geo = [src.left, src.top, src.right, src.bottom, dst.left, dst.top, dst.right, dst.bottom];
            let z = d.before as i32 * 4 + d.order.min(2) as i32;
            let old = entry.props.replace((geo, z));
            unsafe {
                if old.map(|o| o.0) != Some(geo) {
                    let (sw, sh) = ((src.right - src.left).max(1) as f32, (src.bottom - src.top).max(1) as f32);
                    let (sx, sy) = ((dst.right - dst.left) as f32 / sw, (dst.bottom - dst.top) as f32 / sh);
                    sys::ASurfaceTransaction_setCrop(t, sc, &src);
                    sys::ASurfaceTransaction_setScale(t, sc, sx, sy);
                    sys::ASurfaceTransaction_setPosition(t, sc, dst.left, dst.top);
                }
                if old.map(|o| o.1) != Some(z) {
                    sys::ASurfaceTransaction_setZOrder(t, sc, z);
                }
                if old.is_none() {
                    sys::ASurfaceTransaction_setVisibility(t, sc, sys::VISIBILITY_SHOW);
                }
            }
        }

        if self.roots.is_empty() {
            // nothing on screen: apply (keeps SurfaceControls consistent) and release at once
            unsafe {
                sys::ASurfaceTransaction_apply(t);
                sys::ASurfaceTransaction_delete(t);
                for sc in dead {
                    sys::ASurfaceControl_release(sc);
                }
            }
            for (_, r) in releases {
                self.release_now(r);
            }
        } else {
            let c = Box::new(Completion { releases, waiter: self.waiter.clone(), dead, seq: self.presented });
            self.clock.in_flight.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
            self.last_apply = std::time::Instant::now();
            unsafe {
                sys::ASurfaceTransaction_setOnCommit(t, Arc::into_raw(self.clock.clone()) as *mut c_void, on_commit);
                sys::ASurfaceTransaction_setOnComplete(t, Box::into_raw(c) as *mut c_void, on_complete);
                sys::ASurfaceTransaction_apply(t);
                sys::ASurfaceTransaction_delete(t);
            }
        }
        if self.last_log.elapsed().as_secs() >= 2 {
            self.last_log = std::time::Instant::now();
            log::info!("scene {}: {} layer(s), {} direct, {} copied, allocator {:?}", self.presented, scene.layers.len(), self.direct, self.copies, self.allocator.stats());
            // the layer list when it changed (rare), for diagnosing what is on screen
            let sig: Vec<(u32, i32, i32)> = scene.layers.iter().map(|l| (l.root, l.dst.size.w, l.dst.size.h)).collect();
            if sig != self.logged_layers {
                self.logged_layers = sig;
                for l in &scene.layers {
                    log::info!("  layer {:?} root {} dst {:?}", l.surface, l.root, l.dst);
                }
            }
        }
    }

    fn as_any(&mut self) -> &mut dyn std::any::Any {
        self
    }
}

// Raw SurfaceControl pointers are only used from the compositor thread and the completion
// callback, which only releases them.
unsafe impl Send for Completion {}
