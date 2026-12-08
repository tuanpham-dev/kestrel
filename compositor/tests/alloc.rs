//! Allocator service tests (memfd backing).
use std::{
    io::Write,
    os::{
        fd::{AsFd, AsRawFd, FromRawFd, OwnedFd},
        unix::net::UnixStream,
    },
    time::Duration,
};

use kestrel_compositor::alloc::{key_of, memfd::Memfd, Allocator, Limits, DRM_ARGB8888, MAGIC};

fn sock(name: &str) -> String {
    let dir = std::env::temp_dir().join(format!("kestrel-alloc-test-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    dir.join(name).to_str().unwrap().to_string()
}

struct Reply {
    status: i32,
    stride: u32,
    size: u64,
    fd: Option<OwnedFd>,
    _conn: UnixStream,
}

fn request(path: &str, words: [u32; 5]) -> Reply {
    let mut s = UnixStream::connect(path).unwrap();
    let mut b = Vec::new();
    for w in words {
        b.extend_from_slice(&w.to_le_bytes());
    }
    s.write_all(&b).unwrap();
    s.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
    let mut data = [0u8; 16];
    let mut iov = libc::iovec { iov_base: data.as_mut_ptr() as *mut _, iov_len: 16 };
    let mut control = [0u8; 64];
    let mut msg: libc::msghdr = unsafe { std::mem::zeroed() };
    msg.msg_iov = &mut iov;
    msg.msg_iovlen = 1;
    msg.msg_control = control.as_mut_ptr() as *mut _;
    msg.msg_controllen = control.len() as _;
    let n = unsafe { libc::recvmsg(s.as_raw_fd(), &mut msg, libc::MSG_WAITALL | libc::MSG_CMSG_CLOEXEC) };
    assert_eq!(n, 16, "reply size");
    let mut fd = None;
    unsafe {
        let c = libc::CMSG_FIRSTHDR(&msg);
        if !c.is_null() && (*c).cmsg_type == libc::SCM_RIGHTS {
            fd = Some(OwnedFd::from_raw_fd((libc::CMSG_DATA(c) as *const i32).read_unaligned()));
        }
    }
    Reply {
        status: i32::from_le_bytes(data[0..4].try_into().unwrap()),
        stride: u32::from_le_bytes(data[4..8].try_into().unwrap()),
        size: u64::from_le_bytes(data[8..16].try_into().unwrap()),
        fd,
        _conn: s,
    }
}

fn alloc(path: &str, w: u32, h: u32) -> Reply {
    request(path, [MAGIC, 1, w, h, DRM_ARGB8888])
}

fn wait_until(mut f: impl FnMut() -> bool) {
    for _ in 0..500 {
        if f() {
            return;
        }
        std::thread::sleep(Duration::from_millis(2));
    }
    panic!("condition not reached");
}

fn open_fds() -> usize {
    std::fs::read_dir("/proc/self/fd").unwrap().count()
}

#[test]
fn allocates_and_finds_by_inode() {
    let p = sock("a");
    let a = Allocator::start(&p, Memfd, Limits::default()).unwrap();
    let r = alloc(&p, 260, 300);
    assert_eq!(r.status, 0);
    assert_eq!(r.stride, 1088); // 260*4 rounded up to 64
    assert!(r.size >= 1088 * 300);
    let fd = r.fd.as_ref().unwrap();
    let e = a.lookup(fd.as_fd()).expect("lookup by inode");
    assert_eq!((e.width, e.rows, e.format), (260, 300, DRM_ARGB8888));
    assert_eq!(Some(e.key), key_of(fd.as_fd()));
    // a second buffer is a different inode
    let r2 = alloc(&p, 260, 300);
    let e2 = a.lookup(r2.fd.as_ref().unwrap().as_fd()).unwrap();
    assert_ne!(e.key, e2.key);
    assert_eq!(a.stats().live, 2);
    // an fd from elsewhere is not found
    let other = unsafe { OwnedFd::from_raw_fd(libc::memfd_create(c"x".as_ptr(), 0)) };
    assert!(a.lookup(other.as_fd()).is_none());
}

#[test]
fn rejects_bad_requests() {
    let p = sock("b");
    let a = Allocator::start(&p, Memfd, Limits::default()).unwrap();
    assert_eq!(request(&p, [0xdead, 1, 10, 10, DRM_ARGB8888]).status, -libc::EPROTO);
    assert_eq!(request(&p, [MAGIC, 2, 10, 10, DRM_ARGB8888]).status, -libc::EPROTO);
    assert_eq!(request(&p, [MAGIC, 1, 10, 10, 0x3231_564e]).status, -libc::EINVAL); // NV12
    assert_eq!(request(&p, [MAGIC, 1, 0, 10, DRM_ARGB8888]).status, -libc::EINVAL);
    assert_eq!(request(&p, [MAGIC, 1, 100_000, 10, DRM_ARGB8888]).status, -libc::EINVAL);
    assert!(request(&p, [MAGIC, 1, 0, 10, DRM_ARGB8888]).fd.is_none());
    assert_eq!(a.stats().refused_total, 6);
    assert_eq!(a.stats().live, 0);
}

#[test]
fn closed_buffer_is_pooled_and_reused() {
    let p = sock("c");
    let a = Allocator::start(&p, Memfd, Limits { pool_grace: Duration::from_millis(100), ..Limits::default() }).unwrap();
    let r = alloc(&p, 640, 480);
    let key = key_of(r.fd.as_ref().unwrap().as_fd());
    drop(r);
    wait_until(|| a.stats().live == 0);
    assert_eq!(a.stats().pooled, 1);
    std::thread::sleep(Duration::from_millis(150));
    let r2 = alloc(&p, 640, 480);
    assert_eq!(key_of(r2.fd.as_ref().unwrap().as_fd()), key, "same buffer handed out again");
    assert_eq!(a.stats().reused_total, 1);
    // a different shape is a new buffer
    let r3 = alloc(&p, 641, 480);
    assert_ne!(key_of(r3.fd.as_ref().unwrap().as_fd()), key);
}

#[test]
fn buffer_in_use_by_compositor_outlives_connection_and_is_not_pooled() {
    let p = sock("d");
    let a = Allocator::start(&p, Memfd, Limits::default()).unwrap();
    let r = alloc(&p, 100, 100);
    let held = a.lookup(r.fd.as_ref().unwrap().as_fd()).unwrap();
    drop(r);
    wait_until(|| a.stats().live == 0);
    assert_eq!(a.stats().pooled, 0, "a buffer on screen must not be handed to another client");
    // the compositor's reference keeps the memory (its fd) alive
    assert!(key_of(held.fd.as_fd()).is_some());
    drop(held);
    // a new request allocates fresh
    let _r = alloc(&p, 100, 100);
    assert_eq!(a.stats().reused_total, 0);
}

#[test]
fn per_client_limit() {
    let p = sock("e");
    let a = Allocator::start(&p, Memfd, Limits { max_buffers_per_client: 3, ..Limits::default() }).unwrap();
    let keep: Vec<_> = (0..3).map(|_| alloc(&p, 64, 64)).collect();
    assert!(keep.iter().all(|r| r.status == 0));
    assert_eq!(alloc(&p, 64, 64).status, -libc::ENOMEM);
    drop(keep);
    wait_until(|| a.stats().live == 0);
    assert_eq!(alloc(&p, 64, 64).status, 0);
}

#[test]
fn thousand_cycles_do_not_leak() {
    let p = sock("f");
    // no grace, so the pool is exercised as fast as the requests come
    let a = Allocator::start(&p, Memfd, Limits { pool_grace: Duration::ZERO, pool_min_bytes: 0, ..Limits::default() }).unwrap();
    let fds_before = open_fds();
    for i in 0..1000u32 {
        // varying sizes defeat the pool most of the time; every 4th repeats a size
        let w = if i % 4 == 0 { 256 } else { 200 + (i % 97) };
        let r = alloc(&p, w, 128);
        assert_eq!(r.status, 0);
        let e = a.lookup(r.fd.as_ref().unwrap().as_fd()).expect("lookup");
        assert_eq!(e.width, w);
        drop(e);
        drop(r);
    }
    wait_until(|| a.stats().live == 0);
    let s = a.stats();
    assert!(s.pooled <= 8, "{s:?}");
    assert!(s.reused_total > 0, "{s:?}");
    assert_eq!(s.allocated_total + s.reused_total, 1000);
    // file descriptors held by the service: only pooled buffers
    wait_until(|| open_fds() <= fds_before + 8);
}

#[test]
fn garbage_after_partial_request_is_refused() {
    let p = sock("g");
    let _a = Allocator::start(&p, Memfd, Limits::default()).unwrap();
    let mut s = UnixStream::connect(&p).unwrap();
    s.write_all(&[0u8; 24]).unwrap();
    s.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
    let mut b = [0u8; 16];
    std::io::Read::read_exact(&mut s, &mut b).unwrap();
    let status = i32::from_le_bytes(b[0..4].try_into().unwrap());
    assert!(status == -libc::EPROTO, "{status}");
}

/// Rootless Xwayland frees a pixmap's buffer while its last draws may still be queued on the GPU
/// (no fences on KGSL): the same memory must not go to the next request of that size at once.
#[test]
fn freed_buffer_is_not_handed_out_again_within_the_grace() {
    let p = sock("h");
    // small buffers are pooled here so the grace is what keeps them apart
    let a = Allocator::start(&p, Memfd, Limits { pool_min_bytes: 0, ..Limits::default() }).unwrap();
    assert!(Limits::default().pool_grace >= Duration::from_millis(500));
    let mut keys = Vec::new();
    let mut keep = Vec::new();
    // an icon-sized buffer freed and asked for again, ten times in a row
    for _ in 0..10 {
        let r = alloc(&p, 16, 24);
        assert_eq!(r.status, 0);
        let key = key_of(r.fd.as_ref().unwrap().as_fd()).unwrap();
        assert!(!keys.contains(&key), "a buffer freed within the grace was handed out again");
        keys.push(key);
        // the client keeps its dma-buf (its GPU import) after closing the connection
        let Reply { fd, _conn, .. } = r;
        drop(_conn);
        keep.push(fd);
        let live = keys.len();
        wait_until(|| a.stats().live == 0 && a.stats().pooled >= live.min(8));
    }
    assert_eq!(a.stats().reused_total, 0);
}

#[test]
fn freed_buffer_is_reused_after_the_grace() {
    let p = sock("i");
    let a = Allocator::start(&p, Memfd, Limits { pool_grace: Duration::from_millis(200), pool_min_bytes: 0, ..Limits::default() }).unwrap();
    let r = alloc(&p, 32, 32);
    let key = key_of(r.fd.as_ref().unwrap().as_fd());
    drop(r);
    wait_until(|| a.stats().live == 0 && a.stats().pooled == 1);
    let early = alloc(&p, 32, 32);
    assert_ne!(key_of(early.fd.as_ref().unwrap().as_fd()), key, "within the grace");
    std::thread::sleep(Duration::from_millis(250));
    let late = alloc(&p, 32, 32);
    assert_eq!(key_of(late.fd.as_ref().unwrap().as_fd()), key, "after the grace");
    assert_eq!(a.stats().reused_total, 1);
}

/// Buffers held for their grace are bounded: over the pool's caps the oldest are released first.
#[test]
fn held_buffers_are_capped_oldest_first() {
    let p = sock("j");
    let a = Allocator::start(&p, Memfd, Limits { pool_entries: 3, pool_grace: Duration::from_millis(200), pool_min_bytes: 0, ..Limits::default() }).unwrap();
    let fds_before = open_fds();
    let mut keys = Vec::new();
    for w in [40u32, 41, 42, 43, 44] {
        let r = alloc(&p, w, 40);
        keys.push(key_of(r.fd.as_ref().unwrap().as_fd()));
        drop(r);
        wait_until(|| a.stats().live == 0);
    }
    let s = a.stats();
    assert_eq!(s.pooled, 3, "{s:?}");
    wait_until(|| open_fds() <= fds_before + 3);
    std::thread::sleep(Duration::from_millis(250));
    // the oldest (40, 41) were released; the newest (44) is still there
    let old = alloc(&p, 40, 40);
    assert_ne!(key_of(old.fd.as_ref().unwrap().as_fd()), keys[0]);
    let new = alloc(&p, 44, 40);
    assert_eq!(key_of(new.fd.as_ref().unwrap().as_fd()), keys[4]);
}

/// Icon-sized buffers are freed when returned: a stream of them must not push the large window
/// buffers out of the pool.
#[test]
fn small_buffers_are_not_pooled_and_do_not_push_large_ones_out() {
    let p = sock("k");
    let a = Allocator::start(&p, Memfd, Limits { pool_grace: Duration::from_millis(50), ..Limits::default() }).unwrap();
    let big = alloc(&p, 1280, 800);
    let key = key_of(big.fd.as_ref().unwrap().as_fd());
    drop(big);
    wait_until(|| a.stats().live == 0 && a.stats().pooled == 1);
    for _ in 0..40 {
        let r = alloc(&p, 16, 16);
        assert_eq!(r.status, 0);
        drop(r);
    }
    wait_until(|| a.stats().live == 0);
    assert_eq!(a.stats().pooled, 1, "{:?}", a.stats());
    std::thread::sleep(Duration::from_millis(80));
    let again = alloc(&p, 1280, 800);
    assert_eq!(key_of(again.fd.as_ref().unwrap().as_fd()), key, "the large buffer is still pooled");
}

/// A client at its buffer cap that keeps freeing and asking (Xwayland's icons and pixmaps) is
/// never refused with the shipped grace: returned buffers stop counting against the client at once.
#[test]
fn churn_at_the_client_cap_is_not_refused_with_the_shipped_grace() {
    let p = sock("l");
    let lim = Limits { max_buffers_per_client: 32, ..Limits::default() };
    assert_eq!(lim.pool_grace, Limits::default().pool_grace);
    let a = Allocator::start(&p, Memfd, lim).unwrap();
    let fds_before = open_fds();
    // the cap less two: one for the buffer in flight, one for a close the service has not read yet
    let held: Vec<_> = (0..30).map(|_| alloc(&p, 64, 64)).collect();
    assert!(held.iter().all(|r| r.status == 0));
    for i in 0..1000u32 {
        let w = if i % 2 == 0 { 16 } else { 600 };
        let r = alloc(&p, w, w);
        assert_eq!(r.status, 0, "refused at cycle {i}: {:?}", a.stats());
        drop(r);
    }
    assert_eq!(a.stats().refused_total, 0);
    drop(held);
    wait_until(|| a.stats().live == 0);
    assert!(a.stats().pooled <= Limits::default().pool_entries);
    wait_until(|| open_fds() <= fds_before + Limits::default().pool_entries);
}
