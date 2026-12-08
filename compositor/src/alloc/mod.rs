//! Buffer allocator service (wire format in `protocols/alloc-socket.md`).
//!
//! Guest Mesa (patches 0003/0004) connects to the socket in `KESTREL_ALLOC_SOCKET` once per
//! buffer and sends `u32 magic 0x41584e44, u32 version 1, u32 width, u32 height, u32 drm_format`
//! (little-endian). The reply is `i32 status (0 or -errno), u32 stride_bytes, u64 size` with the
//! dma-buf fd attached (SCM_RIGHTS) on success. The connection stays open while the client uses
//! the buffer.
//!
//! Lifetime: every buffer is an `Arc<Entry>`. The table holds one reference while the connection
//! is open; the compositor takes more when a client's `linux-dmabuf` buffer is matched to an
//! entry ([`Allocator::lookup`], by the dma-buf's `(st_dev, st_ino)`) and keeps them while a
//! `wl_buffer` or an on-screen layer uses it. The backing memory is freed when the last reference
//! goes. A buffer whose connection closed while nobody else held it goes to a small pool and is
//! handed out again for a request of the same size and format within [`Limits::pool_ttl`], but
//! not before [`Limits::pool_grace`]: the client's GPU may still have work queued on the buffer
//! when it closes the connection (Turnip on KGSL attaches no fences, so nothing here can wait for
//! it), and the next buffer of that size would share its memory. Rootless Xwayland keeps every
//! pixmap in such a buffer: X11 programs drew one icon in place of another and windows and menus
//! in pieces. Dropping a pooled buffer is always safe (the client's own dma-buf reference keeps the
//! memory), so the pool's caps still release the oldest first. Buffers under
//! [`Limits::pool_min_bytes`] (icons, small pixmaps) are not pooled: they are cheap to make, and
//! a stream of them would push the large window buffers the pool is for out of it.
//!
//! One thread polls the listening socket and every connection.

#[cfg(target_os = "android")]
pub mod ahb;
pub mod memfd;

use std::{
    collections::{HashMap, VecDeque},
    io,
    os::{
        fd::{AsFd, AsRawFd, BorrowedFd, FromRawFd, OwnedFd, RawFd},
        unix::net::{UnixListener, UnixStream},
    },
    sync::{Arc, Mutex},
    thread,
    time::{Duration, Instant},
};

pub const MAGIC: u32 = 0x4158_4e44; // "DNXA"
pub const VERSION: u32 = 1;
pub const DRM_ARGB8888: u32 = 0x3432_5241; // AR24
pub const DRM_XRGB8888: u32 = 0x3432_5258; // XR24
pub const DRM_ABGR8888: u32 = 0x3432_4241; // AB24
pub const DRM_XBGR8888: u32 = 0x3432_4258; // XB24
pub const FORMATS: [u32; 4] = [DRM_ARGB8888, DRM_XRGB8888, DRM_ABGR8888, DRM_XBGR8888];

/// Where buffer memory comes from: `AHardwareBuffer` on Android, memfd elsewhere (tests).
pub trait Backing: Send + Sync + 'static {
    /// Releases the memory when dropped.
    type Buf: Send + Sync + 'static;
    /// `rows` is what the client asked for (Mesa already adds its own padding rows).
    fn alloc(&self, width: u32, rows: u32, drm_format: u32) -> Result<Allocated<Self::Buf>, i32>;
}

pub struct Allocated<B> {
    pub buf: B,
    pub fd: OwnedFd,
    pub stride: u32,
    pub size: u64,
}

pub struct Entry<B> {
    pub buf: B,
    pub fd: OwnedFd,
    pub width: u32,
    pub rows: u32,
    pub format: u32,
    pub stride: u32,
    pub size: u64,
    pub key: (u64, u64),
}

#[derive(Clone, Copy, Debug)]
pub struct Limits {
    pub max_dim: u32,
    /// Per client process (peer pid of the connection).
    pub max_buffers_per_client: usize,
    pub max_bytes_per_client: u64,
    pub max_bytes_total: u64,
    pub pool_entries: usize,
    pub pool_bytes: u64,
    pub pool_ttl: Duration,
    /// A returned buffer is not handed out again before this (see the module text).
    pub pool_grace: Duration,
    /// Smaller buffers are freed when returned, not pooled.
    pub pool_min_bytes: u64,
}

impl Default for Limits {
    fn default() -> Self {
        Limits {
            max_dim: 16384,
            max_buffers_per_client: 512,
            max_bytes_per_client: 1536 << 20,
            max_bytes_total: 3 << 30,
            pool_entries: 8,
            pool_bytes: 256 << 20,
            pool_ttl: Duration::from_secs(3),
            pool_grace: Duration::from_secs(1),
            pool_min_bytes: 256 << 10,
        }
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Stats {
    /// Buffers whose connection is open.
    pub live: usize,
    pub pooled: usize,
    /// Bytes held by live and pooled buffers (not counting ones only the compositor still holds).
    pub bytes: u64,
    pub allocated_total: u64,
    pub reused_total: u64,
    pub refused_total: u64,
}

struct Table<B> {
    by_key: HashMap<(u64, u64), Arc<Entry<B>>>,
    pool: VecDeque<(Instant, Arc<Entry<B>>)>,
    per_client: HashMap<i32, (usize, u64)>,
    stats: Stats,
}

struct Shared<K: Backing> {
    backing: K,
    limits: Limits,
    table: Mutex<Table<K::Buf>>,
}

pub struct Allocator<K: Backing> {
    shared: Arc<Shared<K>>,
    wake: OwnedFd,
    thread: Option<thread::JoinHandle<()>>,
}

pub fn key_of(fd: BorrowedFd) -> Option<(u64, u64)> {
    let mut st: libc::stat = unsafe { std::mem::zeroed() };
    if unsafe { libc::fstat(fd.as_raw_fd(), &mut st) } != 0 {
        return None;
    }
    Some((st.st_dev as u64, st.st_ino as u64))
}

impl<K: Backing> Allocator<K> {
    /// Binds `path` (removing a stale socket) and starts the service thread.
    pub fn start(path: &str, backing: K, limits: Limits) -> io::Result<Allocator<K>> {
        if path.len() >= 108 {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "socket path must be under 108 bytes"));
        }
        let _ = std::fs::remove_file(path);
        let listener = UnixListener::bind(path)?;
        listener.set_nonblocking(true)?;
        let shared = Arc::new(Shared {
            backing,
            limits,
            table: Mutex::new(Table { by_key: HashMap::new(), pool: VecDeque::new(), per_client: HashMap::new(), stats: Stats::default() }),
        });
        let mut p = [0; 2];
        if unsafe { libc::pipe2(p.as_mut_ptr(), libc::O_CLOEXEC | libc::O_NONBLOCK) } != 0 {
            return Err(io::Error::last_os_error());
        }
        let (wake_r, wake_w) = unsafe { (OwnedFd::from_raw_fd(p[0]), OwnedFd::from_raw_fd(p[1])) };
        let s2 = shared.clone();
        let thread = thread::Builder::new().name("kestrel-alloc".into()).spawn(move || serve(s2, listener, wake_r))?;
        log::info!("allocator listening on {path}");
        Ok(Allocator { shared, wake: wake_w, thread: Some(thread) })
    }

    /// The allocator buffer behind a client's dma-buf fd, if it came from this allocator.
    pub fn lookup(&self, fd: BorrowedFd) -> Option<Arc<Entry<K::Buf>>> {
        let key = key_of(fd)?;
        self.shared.table.lock().unwrap().by_key.get(&key).cloned()
    }

    pub fn stats(&self) -> Stats {
        let t = self.shared.table.lock().unwrap();
        let mut s = t.stats;
        s.live = t.by_key.len();
        s.pooled = t.pool.len();
        s
    }
}

impl<K: Backing> Drop for Allocator<K> {
    fn drop(&mut self) {
        unsafe { libc::write(self.wake.as_raw_fd(), [1u8].as_ptr() as *const _, 1) };
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

enum ConnState {
    /// Waiting for the 20-byte request.
    Request(Vec<u8>),
    /// Serving a buffer until the client closes the connection.
    Serving { key: (u64, u64), bytes: u64 },
}

struct Conn {
    stream: UnixStream,
    pid: i32,
    state: ConnState,
    since: Instant,
}

fn peer_pid(s: &UnixStream) -> i32 {
    let mut cred: libc::ucred = unsafe { std::mem::zeroed() };
    let mut len = std::mem::size_of::<libc::ucred>() as libc::socklen_t;
    let r = unsafe { libc::getsockopt(s.as_raw_fd(), libc::SOL_SOCKET, libc::SO_PEERCRED, &mut cred as *mut _ as *mut _, &mut len) };
    if r == 0 { cred.pid } else { -1 }
}

fn send_reply(s: &UnixStream, status: i32, stride: u32, size: u64, fd: Option<RawFd>) {
    let mut b = [0u8; 16];
    b[0..4].copy_from_slice(&status.to_le_bytes());
    b[4..8].copy_from_slice(&stride.to_le_bytes());
    b[8..16].copy_from_slice(&size.to_le_bytes());
    let mut iov = libc::iovec { iov_base: b.as_mut_ptr() as *mut _, iov_len: b.len() };
    let mut msg: libc::msghdr = unsafe { std::mem::zeroed() };
    msg.msg_iov = &mut iov;
    msg.msg_iovlen = 1;
    let space = unsafe { libc::CMSG_SPACE(std::mem::size_of::<RawFd>() as u32) } as usize;
    let mut control = vec![0u8; space];
    if let Some(fd) = fd {
        msg.msg_control = control.as_mut_ptr() as *mut _;
        msg.msg_controllen = space as _;
        unsafe {
            let c = libc::CMSG_FIRSTHDR(&msg);
            (*c).cmsg_level = libc::SOL_SOCKET;
            (*c).cmsg_type = libc::SCM_RIGHTS;
            (*c).cmsg_len = libc::CMSG_LEN(std::mem::size_of::<RawFd>() as u32) as _;
            (libc::CMSG_DATA(c) as *mut RawFd).write_unaligned(fd);
        }
    }
    // the stream is non-blocking; a 16-byte reply fits any socket buffer
    unsafe { libc::sendmsg(s.as_raw_fd(), &msg, libc::MSG_NOSIGNAL) };
}

fn serve<K: Backing>(shared: Arc<Shared<K>>, listener: UnixListener, wake: OwnedFd) {
    let mut conns: Vec<Conn> = Vec::new();
    loop {
        let mut fds = vec![
            libc::pollfd { fd: wake.as_raw_fd(), events: libc::POLLIN, revents: 0 },
            libc::pollfd { fd: listener.as_raw_fd(), events: libc::POLLIN, revents: 0 },
        ];
        fds.extend(conns.iter().map(|c| libc::pollfd { fd: c.stream.as_raw_fd(), events: libc::POLLIN, revents: 0 }));
        // a timer only while something can expire: pooled buffers or unanswered connections
        let timed = !shared.table.lock().unwrap().pool.is_empty() || conns.iter().any(|c| matches!(c.state, ConnState::Request(_)));
        let n = unsafe { libc::poll(fds.as_mut_ptr(), fds.len() as _, if timed { 1000 } else { -1 }) };
        if n < 0 && io::Error::last_os_error().kind() != io::ErrorKind::Interrupted {
            log::error!("allocator poll: {}", io::Error::last_os_error());
            return;
        }
        if fds[0].revents != 0 {
            // stopping: every connection closes; buffers the compositor still holds stay alive
            drop(conns);
            return;
        }
        if fds[1].revents & libc::POLLIN != 0 {
            while let Ok((s, _)) = listener.accept() {
                if s.set_nonblocking(true).is_ok() {
                    let pid = peer_pid(&s);
                    conns.push(Conn { stream: s, pid, state: ConnState::Request(Vec::with_capacity(20)), since: Instant::now() });
                }
            }
        }
        let mut closed = Vec::new();
        for (i, pfd) in fds[2..].iter().enumerate() {
            if pfd.revents == 0 {
                continue;
            }
            if !handle_readable(&shared, &mut conns[i]) {
                closed.push(i);
            }
        }
        // requests must arrive promptly; a silent connection does not hold a slot forever
        for (i, c) in conns.iter().enumerate() {
            if matches!(c.state, ConnState::Request(_)) && c.since.elapsed() > Duration::from_secs(5) && !closed.contains(&i) {
                closed.push(i);
            }
        }
        closed.sort_unstable();
        for i in closed.into_iter().rev() {
            let c = conns.swap_remove(i);
            close_conn(&shared, c);
        }
        expire_pool(&shared);
    }
}

/// Returns false when the connection is finished.
fn handle_readable<K: Backing>(shared: &Shared<K>, c: &mut Conn) -> bool {
    let mut tmp = [0u8; 64];
    loop {
        let n = unsafe { libc::recv(c.stream.as_raw_fd(), tmp.as_mut_ptr() as *mut _, tmp.len(), 0) };
        if n == 0 {
            return false;
        }
        if n < 0 {
            return io::Error::last_os_error().kind() == io::ErrorKind::WouldBlock;
        }
        match &mut c.state {
            ConnState::Request(buf) => {
                buf.extend_from_slice(&tmp[..n as usize]);
                if buf.len() > 20 {
                    send_reply(&c.stream, -libc::EPROTO, 0, 0, None);
                    return false;
                }
                if buf.len() == 20 {
                    let req = std::mem::take(buf);
                    match handle_request(shared, &c.stream, c.pid, &req) {
                        Some((key, bytes)) => c.state = ConnState::Serving { key, bytes },
                        None => return false,
                    }
                }
            }
            // anything after the request is ignored; only the close matters
            ConnState::Serving { .. } => {}
        }
    }
}

fn handle_request<K: Backing>(shared: &Shared<K>, s: &UnixStream, pid: i32, req: &[u8]) -> Option<((u64, u64), u64)> {
    let u = |i: usize| u32::from_le_bytes(req[i * 4..i * 4 + 4].try_into().unwrap());
    let (magic, ver, w, rows, fmt) = (u(0), u(1), u(2), u(3), u(4));
    let lim = shared.limits;
    let refuse = |errno: i32| {
        shared.table.lock().unwrap().stats.refused_total += 1;
        send_reply(s, -errno, 0, 0, None);
        None
    };
    if magic != MAGIC || ver != VERSION {
        return refuse(libc::EPROTO);
    }
    if !FORMATS.contains(&fmt) || w == 0 || rows == 0 || w > lim.max_dim || rows > lim.max_dim + 4096 {
        return refuse(libc::EINVAL);
    }
    let estimate = w as u64 * rows as u64 * 4;
    {
        let t = shared.table.lock().unwrap();
        let (count, bytes) = t.per_client.get(&pid).copied().unwrap_or((0, 0));
        if count >= lim.max_buffers_per_client || bytes + estimate > lim.max_bytes_per_client || total_bytes(&t) + estimate > lim.max_bytes_total {
            drop(t);
            log::warn!("allocator: refusing {w}x{rows} for pid {pid} ({count} buffers, {bytes} bytes)");
            return refuse(libc::ENOMEM);
        }
    }
    // reuse a pooled buffer of the same shape whose grace is over
    let pooled = {
        let mut t = shared.table.lock().unwrap();
        let i = t.pool.iter().position(|(at, e)| at.elapsed() >= lim.pool_grace && e.width == w && e.rows == rows && e.format == fmt);
        i.and_then(|i| t.pool.remove(i)).map(|(_, e)| e)
    };
    let entry = match pooled {
        Some(e) => {
            shared.table.lock().unwrap().stats.reused_total += 1;
            e
        }
        None => match shared.backing.alloc(w, rows, fmt) {
            Ok(a) => {
                let key = key_of(a.fd.as_fd())?;
                shared.table.lock().unwrap().stats.allocated_total += 1;
                Arc::new(Entry { buf: a.buf, fd: a.fd, width: w, rows, format: fmt, stride: a.stride, size: a.size, key })
            }
            Err(errno) => return refuse(errno),
        },
    };
    // record the buffer before replying: the client may hand it to the compositor at once
    let (r, fd, stride, size) = ((entry.key, entry.size), entry.fd.as_raw_fd(), entry.stride, entry.size);
    {
        let mut t = shared.table.lock().unwrap();
        let e = t.per_client.entry(pid).or_insert((0, 0));
        e.0 += 1;
        e.1 += entry.size;
        t.by_key.insert(entry.key, entry);
    }
    // the table keeps the entry (and its fd) alive: only this thread removes entries
    send_reply(s, 0, stride, size, Some(fd));
    Some(r)
}

fn total_bytes<B>(t: &Table<B>) -> u64 {
    t.by_key.values().map(|e| e.size).sum::<u64>() + t.pool.iter().map(|(_, e)| e.size).sum::<u64>()
}

fn close_conn<K: Backing>(shared: &Shared<K>, c: Conn) {
    let ConnState::Serving { key, bytes } = c.state else { return };
    let mut t = shared.table.lock().unwrap();
    if let Some(e) = t.per_client.get_mut(&c.pid) {
        e.0 = e.0.saturating_sub(1);
        e.1 = e.1.saturating_sub(bytes);
        if e.0 == 0 {
            t.per_client.remove(&c.pid);
        }
    }
    let Some(entry) = t.by_key.remove(&key) else { return };
    // pool it only if nobody else (a wl_buffer, a layer on screen) still uses it; over the caps
    // the oldest go first (freeing is safe at any time, reuse only after the grace)
    let lim = shared.limits;
    if Arc::strong_count(&entry) == 1 && lim.pool_entries > 0 && entry.size >= lim.pool_min_bytes && entry.size <= lim.pool_bytes {
        t.pool.push_back((Instant::now(), entry));
        while t.pool.len() > lim.pool_entries || t.pool.iter().map(|(_, e)| e.size).sum::<u64>() > lim.pool_bytes {
            t.pool.pop_front();
        }
    }
}

fn expire_pool<K: Backing>(shared: &Shared<K>) {
    let ttl = shared.limits.pool_ttl;
    let mut t = shared.table.lock().unwrap();
    while t.pool.front().map(|(at, _)| at.elapsed() > ttl).unwrap_or(false) {
        t.pool.pop_front();
    }
}
