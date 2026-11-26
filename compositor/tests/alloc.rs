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
    let a = Allocator::start(&p, Memfd, Limits::default()).unwrap();
    let r = alloc(&p, 640, 480);
    let key = key_of(r.fd.as_ref().unwrap().as_fd());
    drop(r);
    wait_until(|| a.stats().live == 0);
    assert_eq!(a.stats().pooled, 1);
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
    let a = Allocator::start(&p, Memfd, Limits::default()).unwrap();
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
