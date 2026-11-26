//! Hardware video decoding for Linux (wire format in `protocols/video-socket.md`).
//!
//! The guest's VA-API driver (`guest/va-driver/`) connects to the socket in
//! `KESTREL_VIDEO_SOCKET` once per decoding context and sends whole compressed pictures; each is
//! decoded by Android's `MediaCodec` into an `AImageReader`'s `AHardwareBuffer`s, and the picture
//! goes back as the buffer's dma-buf (NV12, linear) with its plane layout. The image stays
//! acquired until the guest releases it (its VA surface is reused or destroyed), so the guest can
//! keep sampling it; the reader's image count bounds what a client holds.
//!
//! One thread per connection; the codec runs in asynchronous mode and its callbacks only queue
//! indices and wake the thread through an eventfd, as does the reader's image listener.

use std::{
    collections::{HashMap, VecDeque},
    ffi::{c_void, CString},
    io::{self, Read, Write},
    os::{
        fd::{AsRawFd, FromRawFd, OwnedFd, RawFd},
        unix::net::{UnixListener, UnixStream},
    },
    ptr,
    sync::{
        atomic::{AtomicUsize, Ordering},
        Arc, Mutex,
    },
    thread,
};

use ndk_sys as sys;

pub const MAGIC: u32 = 0x4449_564b; // "KVID"
pub const VERSION: u32 = 1;

pub const OPEN: u32 = 1;
pub const DECODE: u32 = 2;
pub const RELEASE: u32 = 3;
pub const FLUSH: u32 = 4;
pub const OPENED: u32 = 101;
pub const FRAME: u32 = 102;
pub const ERROR: u32 = 103;
pub const FLUSHED: u32 = 104;
pub const EVICTED: u32 = 105;

pub const DRM_NV12: u32 = 0x3231_564e; // NV12
pub const DRM_NV21: u32 = 0x3132_564e; // NV21

const MAX_SESSIONS: usize = 8;
/// Pictures received but not yet in the codec: past this the socket is not read (the client
/// waits on its own sends), so a client cannot pile them up in the app.
const MAX_QUEUED: usize = 16;
const MAX_QUEUED_BYTES: usize = 64 << 20;
const MAX_PICTURE: usize = 32 << 20;
const MAX_HELD: u32 = 40;
const AIMAGE_FORMAT_YUV_420_888: i32 = 0x23;
/// Qualcomm's linear NV12 (`HAL_PIXEL_FORMAT_YCbCr_420_SP_VENUS`); asking for it as the output
/// colour format keeps the decoder from writing its compressed (UBWC) layout.
const HAL_NV12_VENUS: u32 = 0x7fa3_0c04;

fn mime(codec: u32) -> Option<&'static str> {
    Some(match codec {
        1 => "video/x-vnd.on2.vp9",
        2 => "video/av01",
        3 => "video/avc",
        4 => "video/hevc",
        _ => return None,
    })
}

/// An Android system property (development switches), if set.
fn prop(name: &str) -> Option<String> {
    let n = CString::new(name).ok()?;
    let mut v = [0u8; 92];
    let len = unsafe { libc::__system_property_get(n.as_ptr(), v.as_mut_ptr() as *mut _) };
    (len > 0).then(|| String::from_utf8_lossy(&v[..len as usize]).into_owned())
}

static SESSIONS: AtomicUsize = AtomicUsize::new(0);

type VideoEntry = crate::alloc::Entry<crate::alloc::ahb::Ahb>;

/// Decoder buffers by dma-buf identity, for the compositor to show a client's NV12 `wl_buffer`
/// (mpv `--vo=dmabuf-wayland`) as the `AHardwareBuffer` itself. Sessions own the entries.
static BUFFERS: Mutex<Option<HashMap<(u64, u64), std::sync::Weak<VideoEntry>>>> = Mutex::new(None);

pub fn lookup(fd: std::os::fd::BorrowedFd) -> Option<Arc<VideoEntry>> {
    let key = crate::alloc::key_of(fd)?;
    BUFFERS.lock().unwrap().as_ref()?.get(&key)?.upgrade()
}

/// Binds `path` and serves connections until the process ends.
pub fn start(path: &str) -> io::Result<()> {
    if path.len() >= 108 {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "socket path must be under 108 bytes"));
    }
    let _ = std::fs::remove_file(path);
    let listener = UnixListener::bind(path)?;
    thread::Builder::new().name("kestrel-video".into()).spawn(move || {
        for c in listener.incoming() {
            let Ok(c) = c else { continue };
            if SESSIONS.load(Ordering::SeqCst) >= MAX_SESSIONS {
                log::warn!("video: too many decoding sessions");
                continue;
            }
            let slot = SessionSlot::take();
            let _ = thread::Builder::new().name("kestrel-vdec".into()).spawn(move || {
                let _slot = slot;
                if let Err(e) = Session::serve(c) {
                    log::info!("video session ended: {e}");
                }
            });
        }
    })?;
    Ok(())
}

/// One of the MAX_SESSIONS places, given back however the session ends (or fails to start).
struct SessionSlot;
impl SessionSlot {
    fn take() -> SessionSlot {
        SESSIONS.fetch_add(1, Ordering::SeqCst);
        SessionSlot
    }
}
impl Drop for SessionSlot {
    fn drop(&mut self) {
        SESSIONS.fetch_sub(1, Ordering::SeqCst);
    }
}

fn le32(b: &[u8], i: usize) -> u32 {
    u32::from_le_bytes(b[i..i + 4].try_into().unwrap())
}
fn le64(b: &[u8], i: usize) -> u64 {
    u64::from_le_bytes(b[i..i + 8].try_into().unwrap())
}

fn send(s: &UnixStream, ty: u32, payload: &[u8], fd: Option<RawFd>) -> io::Result<()> {
    let mut msg = Vec::with_capacity(8 + payload.len());
    msg.extend_from_slice(&ty.to_le_bytes());
    msg.extend_from_slice(&(payload.len() as u32).to_le_bytes());
    msg.extend_from_slice(payload);
    let Some(fd) = fd else { return (&*s).write_all(&msg) };
    let mut iov = libc::iovec { iov_base: msg.as_ptr() as *mut _, iov_len: msg.len() };
    let mut control = [0u8; 64];
    let mut m: libc::msghdr = unsafe { std::mem::zeroed() };
    m.msg_iov = &mut iov;
    m.msg_iovlen = 1;
    m.msg_control = control.as_mut_ptr() as *mut _;
    m.msg_controllen = unsafe { libc::CMSG_SPACE(4) } as _;
    unsafe {
        let c = libc::CMSG_FIRSTHDR(&m);
        (*c).cmsg_level = libc::SOL_SOCKET;
        (*c).cmsg_type = libc::SCM_RIGHTS;
        (*c).cmsg_len = libc::CMSG_LEN(4) as _;
        (libc::CMSG_DATA(c) as *mut i32).write_unaligned(fd);
    }
    let n = unsafe { libc::sendmsg(s.as_raw_fd(), &m, libc::MSG_NOSIGNAL) };
    if n < 0 {
        return Err(io::Error::last_os_error());
    }
    if (n as usize) < msg.len() {
        (&*s).write_all(&msg[n as usize..])?;
    }
    Ok(())
}

/// What the codec's and the reader's callbacks hand to the session thread.
#[derive(Default)]
struct Events {
    inputs: VecDeque<usize>,
    outputs: VecDeque<(usize, i64, u32)>,
    images: usize,
    error: Option<i32>,
    format_changed: bool,
}

struct Shared {
    ev: Mutex<Events>,
    wake: OwnedFd,
}

impl Shared {
    fn wake(&self) {
        let one: u64 = 1;
        unsafe { libc::write(self.wake.as_raw_fd(), &one as *const u64 as *const _, 8) };
    }
}

unsafe extern "C" fn on_input(_: *mut sys::AMediaCodec, ud: *mut c_void, index: i32) {
    let s = &*(ud as *const Shared);
    s.ev.lock().unwrap().inputs.push_back(index as usize);
    s.wake();
}
unsafe extern "C" fn on_output(_: *mut sys::AMediaCodec, ud: *mut c_void, index: i32, info: *mut sys::AMediaCodecBufferInfo) {
    let s = &*(ud as *const Shared);
    let i = &*info;
    s.ev.lock().unwrap().outputs.push_back((index as usize, i.presentationTimeUs, i.flags));
    s.wake();
}
unsafe extern "C" fn on_format(_: *mut sys::AMediaCodec, ud: *mut c_void, _: *mut sys::AMediaFormat) {
    let s = &*(ud as *const Shared);
    s.ev.lock().unwrap().format_changed = true;
    s.wake();
}
unsafe extern "C" fn on_error(_: *mut sys::AMediaCodec, ud: *mut c_void, err: sys::media_status_t, _action: i32, _detail: *const libc::c_char) {
    let s = &*(ud as *const Shared);
    s.ev.lock().unwrap().error = Some(err.0);
    s.wake();
}
unsafe extern "C" fn on_image(ctx: *mut c_void, _: *mut sys::AImageReader) {
    let s = &*(ctx as *const Shared);
    s.ev.lock().unwrap().images += 1;
    s.wake();
}

/// A buffer's NV12 layout, read once per buffer (the reader cycles through a fixed set).
#[derive(Clone, Copy)]
struct Layout {
    fourcc: u32,
    offsets: [u32; 2],
    pitches: [u32; 2],
    size: u64,
}

struct Session {
    sock: UnixStream,
    shared: Arc<Shared>,
    codec: *mut sys::AMediaCodec,
    reader: *mut sys::AImageReader,
    /// Pictures waiting for an input buffer: (pts, bytes), and their bytes.
    queued: VecDeque<(i64, Vec<u8>)>,
    queued_bytes: usize,
    /// Decode timestamp → the guest's tag.
    tags: HashMap<i64, u64>,
    next_pts: i64,
    /// Images the guest holds, by tag (with their buffer's key), and their tags oldest first.
    held: HashMap<u64, (*mut sys::AImage, (u64, u64))>,
    /// Images given back while the compositor still shows their buffer: deleted (back to the
    /// decoder, which writes the next picture into it) once it no longer does.
    deferred: Vec<(*mut sys::AImage, (u64, u64))>,
    held_order: VecDeque<u64>,
    /// At most this many held: the reader needs free images for the codec to write into.
    max_held: usize,
    layouts: HashMap<(u64, u64), (Layout, Arc<VideoEntry>)>,
    /// Pictures dropped by a flush come back from the codec with these timestamps or older.
    flushed_below: i64,
    get_native_handle: Option<unsafe extern "C" fn(*const sys::AHardwareBuffer) -> *const i32>,
    /// pictures received, given to the codec, decoded, sent back
    counts: [u64; 4],
}

impl Drop for Session {
    fn drop(&mut self) {
        log::info!("video: session closed: {} pictures in, {} to the codec, {} decoded, {} sent; {} waiting, {} held", self.counts[0], self.counts[1], self.counts[2], self.counts[3], self.queued.len(), self.held.len());
        unsafe {
            if !self.codec.is_null() {
                sys::AMediaCodec_stop(self.codec);
                sys::AMediaCodec_delete(self.codec);
            }
            for (_, (img, _)) in self.held.drain() {
                sys::AImage_delete(img);
            }
            for (img, _) in self.deferred.drain(..) {
                sys::AImage_delete(img);
            }
            if !self.reader.is_null() {
                sys::AImageReader_delete(self.reader);
            }
        }
        if let Some(m) = BUFFERS.lock().unwrap().as_mut() {
            for k in self.layouts.keys() {
                m.remove(k);
            }
        }
    }
}

impl Session {
    fn serve(sock: UnixStream) -> io::Result<()> {
        // a client that never says OPEN, or stops reading, cannot hold a session for ever
        sock.set_read_timeout(Some(std::time::Duration::from_secs(5)))?;
        sock.set_write_timeout(Some(std::time::Duration::from_secs(5)))?;
        let mut hdr = [0u8; 8];
        (&sock).read_exact(&mut hdr)?;
        let (ty, size) = (le32(&hdr, 0), le32(&hdr, 4) as usize);
        if ty != OPEN || !(24..=256).contains(&size) {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "expected OPEN"));
        }
        let mut p = vec![0u8; size];
        (&sock).read_exact(&mut p)?;
        let (magic, version, codec, width, height, want) = (le32(&p, 0), le32(&p, 4), le32(&p, 8), le32(&p, 12), le32(&p, 16), le32(&p, 20));
        let fail = |sock: &UnixStream, st: i32| {
            let mut r = Vec::new();
            r.extend_from_slice(&st.to_le_bytes());
            r.extend_from_slice(&0u32.to_le_bytes());
            let _ = send(sock, OPENED, &r, None);
        };
        if magic != MAGIC || version != VERSION {
            fail(&sock, -libc::EPROTO);
            return Err(io::Error::new(io::ErrorKind::InvalidData, "bad magic or version"));
        }
        let Some(mime) = mime(codec) else {
            fail(&sock, -libc::ENOTSUP);
            return Ok(());
        };
        if width == 0 || height == 0 || width > 8192 || height > 8192 {
            fail(&sock, -libc::EINVAL);
            return Ok(());
        }
        let held = want.clamp(4, MAX_HELD);
        let wake = unsafe { libc::eventfd(0, libc::EFD_CLOEXEC | libc::EFD_NONBLOCK) };
        if wake < 0 {
            fail(&sock, -libc::EMFILE);
            return Err(io::Error::last_os_error());
        }
        let shared = Arc::new(Shared { ev: Mutex::new(Events::default()), wake: unsafe { OwnedFd::from_raw_fd(wake) } });
        let gnh = unsafe {
            let lib = libc::dlopen(c"libnativewindow.so".as_ptr(), libc::RTLD_NOW);
            let f = if lib.is_null() { ptr::null_mut() } else { libc::dlsym(lib, c"AHardwareBuffer_getNativeHandle".as_ptr()) };
            (!f.is_null()).then(|| std::mem::transmute::<*mut c_void, unsafe extern "C" fn(*const sys::AHardwareBuffer) -> *const i32>(f))
        };
        let mut s = Session {
            sock,
            shared,
            codec: ptr::null_mut(),
            reader: ptr::null_mut(),
            queued: VecDeque::new(),
            queued_bytes: 0,
            tags: HashMap::new(),
            next_pts: 1000,
            held: HashMap::new(),
            deferred: Vec::new(),
            held_order: VecDeque::new(),
            max_held: held as usize,
            layouts: HashMap::new(),
            flushed_below: 0,
            get_native_handle: gnh,
            counts: [0; 4],
        };
        if let Err(st) = s.open(mime, width as i32, height as i32, held as i32) {
            fail(&s.sock, st);
            return Ok(());
        }
        let mut r = Vec::new();
        r.extend_from_slice(&0i32.to_le_bytes());
        r.extend_from_slice(&held.to_le_bytes());
        send(&s.sock, OPENED, &r, None)?;
        log::info!("video: {mime} {width}x{height}, {held} images");
        s.run()
    }

    fn open(&mut self, mime: &str, w: i32, h: i32, held: i32) -> Result<(), i32> {
        unsafe {
            // the decoder keeps its own references in the reader's buffers too: room for them
            let usage = prop("debug.kestrel.vusage").and_then(|v| u64::from_str_radix(v.trim_start_matches("0x"), 16).ok()).unwrap_or(
                sys::AHardwareBuffer_UsageFlags::AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE.0 as u64
                    | sys::AHardwareBuffer_UsageFlags::AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN.0 as u64,
            );
            let rfmt = prop("debug.kestrel.vfmt").and_then(|v| i32::from_str_radix(v.trim_start_matches("0x"), 16).ok()).unwrap_or(AIMAGE_FORMAT_YUV_420_888);
            if sys::AImageReader_newWithUsage(w, h, rfmt, usage, held + 2, &mut self.reader) != sys::media_status_t::AMEDIA_OK {
                return Err(-libc::ENOMEM);
            }
            let mut l = sys::AImageReader_ImageListener { context: Arc::as_ptr(&self.shared) as *mut c_void, onImageAvailable: Some(on_image) };
            sys::AImageReader_setImageListener(self.reader, &mut l);
            let mut win = ptr::null_mut();
            sys::AImageReader_getWindow(self.reader, &mut win);
            let m = CString::new(mime).unwrap();
            self.codec = match prop("debug.kestrel.vname") {
                Some(n) => sys::AMediaCodec_createCodecByName(CString::new(n).unwrap().as_ptr()),
                None => sys::AMediaCodec_createDecoderByType(m.as_ptr()),
            };
            if self.codec.is_null() {
                return Err(-libc::ENOTSUP);
            }
            let mut name = ptr::null_mut();
            let mut qcom = false;
            if sys::AMediaCodec_getName(self.codec, &mut name) == sys::media_status_t::AMEDIA_OK && !name.is_null() {
                let n = std::ffi::CStr::from_ptr(name).to_string_lossy().into_owned();
                qcom = n.starts_with("c2.qti.") || n.starts_with("OMX.qcom.");
                log::info!("video: decoder {n}");
                sys::AMediaCodec_releaseName(self.codec, name);
            }
            // H.264 relies on Qualcomm's decode-order output (a picture is its surface's content
            // right after decoding); elsewhere pictures could be held back for reordering, so the
            // player decodes it in software instead
            if !qcom && (mime == "video/avc" || mime == "video/hevc") {
                return Err(-libc::ENOTSUP);
            }
            let f = sys::AMediaFormat_new();
            sys::AMediaFormat_setString(f, sys::AMEDIAFORMAT_KEY_MIME, m.as_ptr());
            sys::AMediaFormat_setInt32(f, sys::AMEDIAFORMAT_KEY_WIDTH, w);
            sys::AMediaFormat_setInt32(f, sys::AMEDIAFORMAT_KEY_HEIGHT, h);
            sys::AMediaFormat_setInt32(f, sys::AMEDIAFORMAT_KEY_MAX_INPUT_SIZE, (w * h).max(2 << 20));
            // pictures come out as soon as they are decoded (VP9 and AV1 never reorder)
            sys::AMediaFormat_setInt32(f, sys::AMEDIAFORMAT_KEY_LOW_LATENCY, 1);
            if qcom {
                // pictures out in decode order, as soon as decoded (VA's model: a picture is its
                // surface's content right after decoding), never held back for reordering
                sys::AMediaFormat_setInt32(f, c"vendor.qti-ext-dec-picture-order.enable".as_ptr(), 1);
                // linear NV12 rather than the compressed (UBWC) layout only Qualcomm hardware reads
                let color = prop("debug.kestrel.vcolor").and_then(|v| i64::from_str_radix(v.trim_start_matches("0x"), 16).ok()).unwrap_or(HAL_NV12_VENUS as i64);
                sys::AMediaFormat_setInt32(f, sys::AMEDIAFORMAT_KEY_COLOR_FORMAT, color as i32);
            }
            // a picture not yet taken from the reader must never be replaced by the next one
            sys::AMediaFormat_setInt32(f, c"allow-frame-drop".as_ptr(), 0);
            if let Some(kv) = prop("debug.kestrel.vkey") {
                if let Some((k, v)) = kv.split_once('=') {
                    let k = CString::new(k).unwrap();
                    sys::AMediaFormat_setInt32(f, k.as_ptr(), v.parse().unwrap_or(0));
                }
            }
            let cb = sys::AMediaCodecOnAsyncNotifyCallback {
                onAsyncInputAvailable: Some(on_input),
                onAsyncOutputAvailable: Some(on_output),
                onAsyncFormatChanged: Some(on_format),
                onAsyncError: Some(on_error),
            };
            if sys::AMediaCodec_setAsyncNotifyCallback(self.codec, cb, Arc::as_ptr(&self.shared) as *mut c_void) != sys::media_status_t::AMEDIA_OK {
                sys::AMediaFormat_delete(f);
                return Err(-libc::ENOTSUP);
            }
            let st = sys::AMediaCodec_configure(self.codec, f, win, ptr::null_mut(), 0);
            sys::AMediaFormat_delete(f);
            if st != sys::media_status_t::AMEDIA_OK || sys::AMediaCodec_start(self.codec) != sys::media_status_t::AMEDIA_OK {
                return Err(-libc::EIO);
            }
        }
        Ok(())
    }

    fn run(&mut self) -> io::Result<()> {
        let mut rbuf: Vec<u8> = Vec::new();
        loop {
            let full = self.queued.len() >= MAX_QUEUED || self.queued_bytes >= MAX_QUEUED_BYTES;
            let mut fds = [
                libc::pollfd { fd: self.sock.as_raw_fd(), events: if full { 0 } else { libc::POLLIN }, revents: 0 },
                libc::pollfd { fd: self.shared.wake.as_raw_fd(), events: libc::POLLIN, revents: 0 },
            ];
            // images kept for the compositor: looked at again shortly
            let timeout = if self.deferred.is_empty() { -1 } else { 16 };
            if unsafe { libc::poll(fds.as_mut_ptr(), 2, timeout) } < 0 {
                let e = io::Error::last_os_error();
                if e.kind() == io::ErrorKind::Interrupted {
                    continue;
                }
                return Err(e);
            }
            if fds[1].revents != 0 {
                let mut v = 0u64;
                unsafe { libc::read(self.shared.wake.as_raw_fd(), &mut v as *mut u64 as *mut _, 8) };
            }
            if !full && fds[0].revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR) != 0 {
                let mut tmp = [0u8; 65536];
                let n = (&self.sock).read(&mut tmp)?;
                if n == 0 {
                    return Ok(());
                }
                rbuf.extend_from_slice(&tmp[..n]);
                while rbuf.len() >= 8 {
                    let (ty, size) = (le32(&rbuf, 0), le32(&rbuf, 4) as usize);
                    if size > MAX_PICTURE + 64 {
                        return Err(io::Error::new(io::ErrorKind::InvalidData, "message too large"));
                    }
                    if rbuf.len() < 8 + size {
                        break;
                    }
                    let msg: Vec<u8> = rbuf.drain(..8 + size).skip(8).collect();
                    self.message(ty, &msg)?;
                }
            }
            self.pump()?;
        }
    }

    fn message(&mut self, ty: u32, p: &[u8]) -> io::Result<()> {
        match ty {
            DECODE if p.len() >= 16 => {
                let tag = le64(p, 0);
                let pts = self.next_pts;
                self.next_pts += 1000;
                // tag 0: a picture that shows nothing (a VP9 hidden frame)
                if tag != 0 {
                    self.tags.insert(pts, tag);
                }
                self.queued_bytes += p.len() - 16;
                self.queued.push_back((pts, p[16..].to_vec()));
                self.counts[0] += 1;
            }
            RELEASE if p.len() >= 8 => {
                let tag = le64(p, 0);
                if let Some(h) = self.held.remove(&tag) {
                    self.give_back(h);
                    self.held_order.retain(|t| *t != tag);
                }
            }
            FLUSH => {
                // pictures queued and in the codec are dropped; the codec gives its input
                // buffers back through callbacks after start
                self.queued.clear();
                self.queued_bytes = 0;
                self.tags.clear();
                self.flushed_below = self.next_pts;
                unsafe {
                    sys::AMediaCodec_flush(self.codec);
                    let mut e = self.shared.ev.lock().unwrap();
                    e.inputs.clear();
                    e.outputs.clear();
                    drop(e);
                    sys::AMediaCodec_start(self.codec);
                }
                send(&self.sock, FLUSHED, &[], None)?;
            }
            _ => return Err(io::Error::new(io::ErrorKind::InvalidData, format!("unexpected message {ty}"))),
        }
        Ok(())
    }

    fn pump(&mut self) -> io::Result<()> {
        let (inputs, outputs, images, error) = {
            let mut e = self.shared.ev.lock().unwrap();
            let n = e.inputs.len().min(self.queued.len());
            let ins: Vec<usize> = e.inputs.drain(..n).collect();
            let outs: Vec<_> = e.outputs.drain(..).collect();
            let imgs = std::mem::take(&mut e.images);
            if std::mem::take(&mut e.format_changed) {
                // the decoder may have new buffers (a new size): forget the ones no longer used
                let used: std::collections::HashSet<(u64, u64)> = self.held.values().map(|h| h.1).chain(self.deferred.iter().map(|h| h.1)).collect();
                let gone: Vec<(u64, u64)> = self.layouts.keys().filter(|k| !used.contains(k)).copied().collect();
                let mut reg = BUFFERS.lock().unwrap();
                for k in gone {
                    self.layouts.remove(&k);
                    if let Some(m) = reg.as_mut() {
                        m.remove(&k);
                    }
                }
            }
            (ins, outs, imgs, e.error.take())
        };
        // images the compositor has let go of go back to the decoder
        let layouts = &self.layouts;
        self.deferred.retain(|(img, key)| {
            let shown = layouts.get(key).map(|(_, e)| Arc::strong_count(e) > 1).unwrap_or(false);
            if !shown {
                unsafe { sys::AImage_delete(*img) };
            }
            shown
        });
        if let Some(err) = error {
            send(&self.sock, ERROR, &err.to_le_bytes(), None)?;
            return Err(io::Error::other(format!("codec error {err}")));
        }
        for idx in inputs {
            let (pts, data) = self.queued.pop_front().unwrap();
            self.queued_bytes -= data.len();
            unsafe {
                let mut cap = 0usize;
                let buf = sys::AMediaCodec_getInputBuffer(self.codec, idx, &mut cap);
                if buf.is_null() || data.len() > cap {
                    // cut short it would decode as garbage: the player falls back instead
                    log::warn!("video: picture of {} bytes, input buffer {cap}", data.len());
                    send(&self.sock, ERROR, &(-libc::E2BIG).to_le_bytes(), None)?;
                    return Err(io::Error::other("picture larger than the decoder's input buffer"));
                }
                ptr::copy_nonoverlapping(data.as_ptr(), buf, data.len());
                sys::AMediaCodec_queueInputBuffer(self.codec, idx, 0, data.len(), pts as u64, 0);
                self.counts[1] += 1;
            }
        }
        for (idx, pts, _flags) in outputs {
            // shown at its own timestamp: the image's timestamp names the picture
            let keep = pts >= self.flushed_below && self.tags.contains_key(&pts);
            self.counts[2] += 1;
            unsafe {
                if keep {
                    sys::AMediaCodec_releaseOutputBufferAtTime(self.codec, idx, pts * 1000);
                } else {
                    sys::AMediaCodec_releaseOutputBuffer(self.codec, idx, false);
                }
            }
        }
        for _ in 0..images.max(1) {
            if !self.take_image()? {
                break;
            }
        }
        // tags of pictures that will never come out (hidden frames) would pile up
        if self.tags.len() > 256 {
            let mut k: Vec<i64> = self.tags.keys().copied().collect();
            k.sort_unstable();
            for p in &k[..k.len() - 128] {
                self.tags.remove(p);
            }
        }
        Ok(())
    }

    /// Acquires the next decoded image, if any, and sends it.
    fn take_image(&mut self) -> io::Result<bool> {
        let mut img = ptr::null_mut();
        let st = unsafe { sys::AImageReader_acquireNextImage(self.reader, &mut img) };
        if st != sys::media_status_t::AMEDIA_OK || img.is_null() {
            return Ok(false);
        }
        let mut ts = 0i64;
        unsafe { sys::AImage_getTimestamp(img, &mut ts) };
        let Some(tag) = self.tags.remove(&(ts / 1000)) else {
            unsafe { sys::AImage_delete(img) };
            return Ok(true);
        };
        match self.frame_of(img) {
            Some((fd, l, w, h, key)) => {
                let mut p = Vec::with_capacity(48);
                p.extend_from_slice(&tag.to_le_bytes());
                for v in [w, h, l.fourcc, l.offsets[0], l.offsets[1], l.pitches[0], l.pitches[1], 0] {
                    p.extend_from_slice(&v.to_le_bytes());
                }
                p.extend_from_slice(&l.size.to_le_bytes());
                if let Some(old) = self.held.insert(tag, (img, key)) {
                    self.give_back(old);
                }
                self.held_order.retain(|t| *t != tag);
                self.held_order.push_back(tag);
                send(&self.sock, FRAME, &p, Some(fd.as_raw_fd()))?;
                // the client keeps pictures in surfaces it no longer shows (pools, references,
                // which Android keeps itself): the oldest goes back to the codec, so it can go
                // on; never one the compositor is showing
                while self.held.len() > self.max_held {
                    let pos = self.held_order.iter().position(|t| self.held.get(t).map(|h| !self.on_screen(h.1)).unwrap_or(true));
                    let Some(old) = pos.and_then(|i| self.held_order.remove(i)) else { break };
                    if let Some(h) = self.held.remove(&old) {
                        self.give_back(h);
                        send(&self.sock, EVICTED, &old.to_le_bytes(), None)?;
                    }
                }
                self.counts[3] += 1;
            }
            None => {
                // a buffer whose layout cannot be read: no picture of this session would ever
                // show; ending it lets the player decode in software
                unsafe { sys::AImage_delete(img) };
                send(&self.sock, ERROR, &(-libc::ENOTSUP).to_le_bytes(), None)?;
                return Err(io::Error::other("decoder output layout unknown"));
            }
        }
        Ok(true)
    }

    /// Whether the compositor holds the buffer (a client's `wl_buffer` on screen).
    fn on_screen(&self, key: (u64, u64)) -> bool {
        self.layouts.get(&key).map(|(_, e)| Arc::strong_count(e) > 1).unwrap_or(false)
    }

    /// An image the client gave up: back to the decoder, or kept until the screen lets it go.
    fn give_back(&mut self, (img, key): (*mut sys::AImage, (u64, u64))) {
        if self.on_screen(key) {
            self.deferred.push((img, key));
        } else {
            unsafe { sys::AImage_delete(img) };
        }
    }

    fn frame_of(&mut self, img: *mut sys::AImage) -> Option<(OwnedFd, Layout, u32, u32, (u64, u64))> {
        unsafe {
            let mut ahb = ptr::null_mut();
            if sys::AImage_getHardwareBuffer(img, &mut ahb) != sys::media_status_t::AMEDIA_OK || ahb.is_null() {
                return None;
            }
            let gnh = self.get_native_handle?;
            let nh = gnh(ahb);
            if nh.is_null() || *nh.add(1) < 1 {
                return None;
            }
            let fd = libc::fcntl(*nh.add(3), libc::F_DUPFD_CLOEXEC, 0);
            if fd < 0 {
                return None;
            }
            let fd = OwnedFd::from_raw_fd(fd);
            let mut crop = sys::AImageCropRect { left: 0, top: 0, right: 0, bottom: 0 };
            sys::AImage_getCropRect(img, &mut crop);
            let (w, h) = ((crop.right - crop.left).max(0) as u32, (crop.bottom - crop.top).max(0) as u32);
            let key = crate::alloc::key_of(std::os::fd::AsFd::as_fd(&fd))?;
            let l = match self.layouts.get(&key) {
                Some((l, _)) => *l,
                None => {
                    let l = Self::layout(ahb, &fd)?;
                    sys::AHardwareBuffer_acquire(ahb);
                    let mut d = std::mem::zeroed::<sys::AHardwareBuffer_Desc>();
                    sys::AHardwareBuffer_describe(ahb, &mut d);
                    let dup = libc::fcntl(fd.as_raw_fd(), libc::F_DUPFD_CLOEXEC, 0);
                    if dup < 0 {
                        sys::AHardwareBuffer_release(ahb);
                        return None;
                    }
                    let dup = OwnedFd::from_raw_fd(dup);
                    let e = Arc::new(VideoEntry { buf: crate::alloc::ahb::Ahb(ahb), fd: dup, width: d.width, rows: d.height, format: DRM_NV12, stride: l.pitches[0], size: l.size, key });
                    BUFFERS.lock().unwrap().get_or_insert_with(HashMap::new).insert(key, Arc::downgrade(&e));
                    self.layouts.insert(key, (l, e));
                    l
                }
            };
            Some((fd, l, w, h, key))
        }
    }

    /// The plane layout from the buffer's CPU view (planes are offsets into one mapping).
    unsafe fn layout(ahb: *mut sys::AHardwareBuffer, fd: &OwnedFd) -> Option<Layout> {
        let mut desc = std::mem::zeroed::<sys::AHardwareBuffer_Desc>();
        sys::AHardwareBuffer_describe(ahb, &mut desc);
        let mut pl = std::mem::zeroed::<sys::AHardwareBuffer_Planes>();
        let usage = sys::AHardwareBuffer_UsageFlags::AHARDWAREBUFFER_USAGE_CPU_READ_RARELY.0 as u64;
        let r = sys::AHardwareBuffer_lockPlanes(ahb, usage, -1, ptr::null(), &mut pl);
        if r != 0 {
            log::warn!("video: cannot read the layout of format {:#x} {}x{} usage {:#x}: {r}", desc.format, desc.width, desc.height, desc.usage);
            return None;
        }
        let mut fence = -1;
        sys::AHardwareBuffer_unlock(ahb, &mut fence);
        if fence >= 0 {
            libc::close(fence);
        }
        let p = &pl.planes;
        let size = libc::lseek(fd.as_raw_fd(), 0, libc::SEEK_END);
        if size <= 0 {
            return None;
        }
        let size = size as u64;
        if desc.format == HAL_NV12_VENUS && pl.planeCount == 1 {
            // Qualcomm's linear NV12: rows padded to 32, the chroma plane right after
            let pitch = if p[0].rowStride > 0 { p[0].rowStride } else { (desc.width + 127) & !127 };
            let off = pitch as u64 * ((desc.height as u64 + 31) & !31);
            if off + pitch as u64 * (desc.height as u64 / 2) > size {
                return None;
            }
            log::info!("video: Venus NV12 {}x{} pitch {pitch} chroma at {off}, buffer {size} bytes", desc.width, desc.height);
            return Some(Layout { fourcc: DRM_NV12, offsets: [0, off as u32], pitches: [pitch, pitch], size });
        }
        if pl.planeCount != 3 || p[1].pixelStride != 2 || p[2].pixelStride != 2 || p[1].rowStride != p[2].rowStride {
            log::warn!("video: decoder output is not semi-planar (format {:#x}, {} planes, pixel strides {} {})", desc.format, pl.planeCount, p[1].pixelStride, p[2].pixelStride);
            return None;
        }
        let (y, u, v) = (p[0].data as isize, p[1].data as isize, p[2].data as isize);
        let (fourcc, uv) = if v == u + 1 { (DRM_NV12, u) } else if u == v + 1 { (DRM_NV21, v) } else { return None };
        let off = (uv - y) as u64;
        if uv < y || off >= size {
            return None;
        }
        log::info!("video: format {:#x} {}x{}: {} pitch {} chroma at {off}, buffer {size} bytes", desc.format, desc.width, desc.height, if fourcc == DRM_NV12 { "NV12" } else { "NV21" }, p[0].rowStride);
        Some(Layout { fourcc, offsets: [0, off as u32], pitches: [p[0].rowStride, p[1].rowStride], size })
    }
}
