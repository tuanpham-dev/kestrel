//! `AHardwareBuffer`-backed buffers (Android). The dma-buf fd comes from
//! `AHardwareBuffer_getNativeHandle` (looked up with `dlsym`: it is not in the public NDK); if
//! that symbol is missing, from `AHardwareBuffer_sendHandleToUnixSocket` over a socket pair,
//! reading the fds it attaches.

use std::{
    ffi::c_void,
    os::fd::{AsRawFd, FromRawFd, OwnedFd},
    ptr,
};

use ndk_sys as sys;

use super::{Allocated, Backing, DRM_ABGR8888, DRM_ARGB8888, DRM_XBGR8888, DRM_XRGB8888};

/// One reference to an `AHardwareBuffer`, released on drop.
pub struct Ahb(pub *mut sys::AHardwareBuffer);
unsafe impl Send for Ahb {}
unsafe impl Sync for Ahb {}
impl Drop for Ahb {
    fn drop(&mut self) {
        unsafe { sys::AHardwareBuffer_release(self.0) };
    }
}
impl Ahb {
    /// A new reference to the same buffer (for a transaction that outlives this one).
    pub fn acquire(&self) -> Ahb {
        unsafe { sys::AHardwareBuffer_acquire(self.0) };
        Ahb(self.0)
    }
}

type GetNativeHandle = unsafe extern "C" fn(*const sys::AHardwareBuffer) -> *const i32;

pub struct AhbBacking {
    get_native_handle: Option<GetNativeHandle>,
}

impl AhbBacking {
    pub fn new() -> AhbBacking {
        let f = unsafe {
            let lib = libc::dlopen(c"libnativewindow.so".as_ptr(), libc::RTLD_NOW);
            let p = if lib.is_null() { ptr::null_mut() } else { libc::dlsym(lib, c"AHardwareBuffer_getNativeHandle".as_ptr()) };
            if p.is_null() { None } else { Some(std::mem::transmute::<*mut c_void, GetNativeHandle>(p)) }
        };
        if f.is_none() {
            log::warn!("AHardwareBuffer_getNativeHandle missing: using sendHandleToUnixSocket");
        }
        AhbBacking { get_native_handle: f }
    }

    fn dmabuf_fd(&self, ahb: *mut sys::AHardwareBuffer) -> Option<OwnedFd> {
        if let Some(gnh) = self.get_native_handle {
            // native_handle_t: int version, int numFds, int numInts, int data[]; data[0] is the dma-buf
            let nh = unsafe { gnh(ahb) };
            if nh.is_null() || unsafe { *nh.add(1) } < 1 {
                return None;
            }
            let fd = unsafe { libc::fcntl(*nh.add(3), libc::F_DUPFD_CLOEXEC, 0) };
            return (fd >= 0).then(|| unsafe { OwnedFd::from_raw_fd(fd) });
        }
        let mut sv = [0; 2];
        if unsafe { libc::socketpair(libc::AF_UNIX, libc::SOCK_STREAM | libc::SOCK_CLOEXEC, 0, sv.as_mut_ptr()) } != 0 {
            return None;
        }
        let (a, b) = unsafe { (OwnedFd::from_raw_fd(sv[0]), OwnedFd::from_raw_fd(sv[1])) };
        if unsafe { sys::AHardwareBuffer_sendHandleToUnixSocket(ahb, a.as_raw_fd()) } != 0 {
            return None;
        }
        let mut data = [0u8; 4096];
        let mut iov = libc::iovec { iov_base: data.as_mut_ptr() as *mut _, iov_len: data.len() };
        let mut control = [0u8; 256];
        let mut msg: libc::msghdr = unsafe { std::mem::zeroed() };
        msg.msg_iov = &mut iov;
        msg.msg_iovlen = 1;
        msg.msg_control = control.as_mut_ptr() as *mut _;
        msg.msg_controllen = control.len() as _;
        if unsafe { libc::recvmsg(b.as_raw_fd(), &mut msg, libc::MSG_CMSG_CLOEXEC) } <= 0 {
            return None;
        }
        let mut first: Option<OwnedFd> = None;
        unsafe {
            let mut c = libc::CMSG_FIRSTHDR(&msg);
            while !c.is_null() {
                if (*c).cmsg_level == libc::SOL_SOCKET && (*c).cmsg_type == libc::SCM_RIGHTS {
                    let n = ((*c).cmsg_len as usize - libc::CMSG_LEN(0) as usize) / 4;
                    for i in 0..n {
                        let fd = OwnedFd::from_raw_fd((libc::CMSG_DATA(c) as *const i32).add(i).read_unaligned());
                        if first.is_none() {
                            first = Some(fd);
                        }
                    }
                }
                c = libc::CMSG_NXTHDR(&msg, c);
            }
        }
        first
    }
}

impl Default for AhbBacking {
    fn default() -> Self {
        Self::new()
    }
}

/// AHardwareBuffer formats: 1 R8G8B8A8, 2 R8G8B8X8, 5 B8G8R8A8 (not named in the NDK headers).
/// DRM ARGB8888 is B,G,R,A in memory; ABGR8888 is R,G,B,A.
fn ahb_format(drm: u32) -> Option<u32> {
    match drm {
        DRM_ARGB8888 | DRM_XRGB8888 => Some(5),
        DRM_ABGR8888 => Some(1),
        DRM_XBGR8888 => Some(2),
        _ => None,
    }
}

impl Backing for AhbBacking {
    type Buf = Ahb;
    fn alloc(&self, width: u32, rows: u32, drm_format: u32) -> Result<Allocated<Ahb>, i32> {
        let format = ahb_format(drm_format).ok_or(libc::EINVAL)?;
        let usage = sys::AHardwareBuffer_UsageFlags::AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT.0
            | sys::AHardwareBuffer_UsageFlags::AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE.0
            | sys::AHardwareBuffer_UsageFlags::AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY.0
            | sys::AHardwareBuffer_UsageFlags::AHARDWAREBUFFER_USAGE_CPU_READ_RARELY.0;
        let desc = sys::AHardwareBuffer_Desc { width, height: rows, layers: 1, format, usage: usage as u64, stride: 0, rfu0: 0, rfu1: 0 };
        let mut raw = ptr::null_mut();
        if unsafe { sys::AHardwareBuffer_allocate(&desc, &mut raw) } != 0 || raw.is_null() {
            return Err(libc::ENOMEM);
        }
        let buf = Ahb(raw);
        let mut d = unsafe { std::mem::zeroed::<sys::AHardwareBuffer_Desc>() };
        unsafe { sys::AHardwareBuffer_describe(raw, &mut d) };
        let fd = self.dmabuf_fd(raw).ok_or(libc::EIO)?;
        let size = unsafe { libc::lseek(fd.as_raw_fd(), 0, libc::SEEK_END) } as u64;
        Ok(Allocated { buf, fd, stride: d.stride * 4, size })
    }
}
