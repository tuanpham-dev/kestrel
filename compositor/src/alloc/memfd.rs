//! memfd-backed buffers: the allocator on machines without `AHardwareBuffer` (protocol tests,
//! development PCs). Rows are padded to 64 bytes like many GPU allocators, so tests see a stride
//! that differs from `width * 4`.

use std::os::fd::{FromRawFd, OwnedFd};

use super::{Allocated, Backing};

pub struct Memfd;

/// Nothing to release beyond the fd the entry already owns.
pub struct MemfdBuf;

impl Backing for Memfd {
    type Buf = MemfdBuf;
    fn alloc(&self, width: u32, rows: u32, _drm_format: u32) -> Result<Allocated<MemfdBuf>, i32> {
        let stride = (width * 4 + 63) & !63;
        let size = ((stride as u64 * rows as u64) + 4095) & !4095;
        let fd = unsafe { libc::memfd_create(c"kestrel-alloc".as_ptr(), libc::MFD_CLOEXEC) };
        if fd < 0 {
            return Err(libc::ENOMEM);
        }
        let fd = unsafe { OwnedFd::from_raw_fd(fd) };
        if unsafe { libc::ftruncate(std::os::fd::AsRawFd::as_raw_fd(&fd), size as i64) } != 0 {
            return Err(libc::ENOMEM);
        }
        Ok(Allocated { buf: MemfdBuf, fd, stride, size })
    }
}
