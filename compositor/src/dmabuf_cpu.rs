//! Reading a client's dmabuf with the CPU: the GPU work still writing it is waited for (for a
//! bounded time: a stuck client must not stall the compositor), and the read is bracketed with
//! `DMA_BUF_IOCTL_SYNC` so the CPU caches are invalidated for what the GPU wrote (stale lines show
//! as old pieces of the previous frame).

use std::os::fd::RawFd;

/// `DMA_BUF_SYNC_READ | DMA_BUF_SYNC_START`
pub const READ_START: u64 = 1;
/// `DMA_BUF_SYNC_READ | DMA_BUF_SYNC_END`
pub const READ_END: u64 = 1 | 4;

/// `DMA_BUF_IOCTL_SYNC` with `flags` ([`READ_START`] before a CPU read, [`READ_END`] after it).
pub fn sync(dmabuf: RawFd, flags: u64) {
    // _IOW('b', 0, u64)
    const DMA_BUF_IOCTL_SYNC: libc::c_ulong = 0x4008_6200;
    let f = flags;
    unsafe { libc::ioctl(dmabuf, DMA_BUF_IOCTL_SYNC as _, &f as *const u64) };
}

/// Waits at most `ms` for the implicit fences on the dmabuf (`poll` for POLLIN is ready when the
/// writers are done); true when it is ready. Counts the buffers that were not ready at once,
/// which shows whether the kernel keeps fences on them at all.
pub fn wait_ready(dmabuf: RawFd, ms: i32) -> bool {
    use std::sync::atomic::{AtomicU64, Ordering};
    static CHECKED: AtomicU64 = AtomicU64::new(0);
    static BUSY: AtomicU64 = AtomicU64::new(0);
    let mut p = libc::pollfd { fd: dmabuf, events: libc::POLLIN, revents: 0 };
    let n = unsafe { libc::poll(&mut p, 1, 0) };
    let c = CHECKED.fetch_add(1, Ordering::Relaxed) + 1;
    if n == 0 {
        let b = BUSY.fetch_add(1, Ordering::Relaxed) + 1;
        if b == 1 || b % 200 == 0 {
            log::info!("dmabuf implicit fence: {b} of {c} buffers were still being written");
        }
        return unsafe { libc::poll(&mut p, 1, ms) } != 0;
    } else if c % 2000 == 0 {
        log::info!("dmabuf implicit fence: {} of {c} buffers were still being written", BUSY.load(Ordering::Relaxed));
    }
    true
}
