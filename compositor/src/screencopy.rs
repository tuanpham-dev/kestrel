//! Screen capture: `wlr-screencopy-unstable-v1` v3, used by grim and
//! xfce4-screenshooter. Android gives an app no display read-back, so the image is composed on
//! the CPU from the last presented scene: each layer's pixels (wl_shm, or a mapped linear dmabuf)
//! scaled to output pixels with nearest-neighbour sampling and blended back to front. Captures
//! go into the client's wl_shm buffer (XRGB8888 or ARGB8888) or linear dmabuf (screen sharing).

use std::os::fd::{AsFd, AsRawFd};

use smithay::{
    backend::allocator::{Buffer, Fourcc},
    reexports::wayland_server::{
        backend::ClientId,
        protocol::{wl_buffer::WlBuffer, wl_shm},
        Client, DataInit, DisplayHandle, New, Resource,
    },
    wayland::{shm::with_buffer_contents, Dispatch2, GlobalDispatch2},
};
use wayland_protocols_wlr::screencopy::v1::server::{
    zwlr_screencopy_frame_v1::{self as frame, ZwlrScreencopyFrameV1},
    zwlr_screencopy_manager_v1::{self as manager, ZwlrScreencopyManagerV1},
};

use crate::{
    scene::{BufferKind, Layer, Scene},
    state::Kestrel,
};

pub struct ManagerGlobal;
pub struct ManagerData;
const DRM_FORMAT_XRGB8888: u32 = u32::from_le_bytes(*b"XR24");
const DRM_FORMAT_ARGB8888: u32 = u32::from_le_bytes(*b"AR24");

/// Copies the composed image ([row] bytes per line) into the client's dmabuf [buffer]:
/// None when it is no dmabuf; Err(true) when its format or size does not match the offer,
/// Err(false) when it cannot be written (mapped).
fn copy_into_dmabuf(buffer: &smithay::reexports::wayland_server::protocol::wl_buffer::WlBuffer, img: &[u8], w: i32, h: i32, row: usize) -> Option<Result<(), bool>> {
    use smithay::backend::allocator::Buffer;
    let d = smithay::wayland::dmabuf::get_dmabuf(buffer).ok()?;
    let code = d.format().code as u32;
    if (code != DRM_FORMAT_XRGB8888 && code != DRM_FORMAT_ARGB8888) || d.width() != w as u32 || d.height() != h as u32 {
        return Some(Err(true));
    }
    let Some(fd) = d.handles().next() else { return Some(Err(true)) };
    let offset = d.offsets().next().unwrap_or(0) as usize;
    let stride = d.strides().next().unwrap_or(0) as usize;
    if stride < row {
        return Some(Err(true));
    }
    let len = offset + stride * h as usize;
    // the dma-buf's own CPU access bracket (cache maintenance on this SoC)
    #[repr(C)]
    struct Sync { flags: u64 }
    const DMA_BUF_IOCTL_SYNC: u32 = 0x40086200;
    const SYNC_WRITE: u64 = 2;
    const SYNC_START: u64 = 0;
    const SYNC_END: u64 = 4;
    let raw = fd.as_fd().as_raw_fd();
    let m = unsafe { libc::mmap(std::ptr::null_mut(), len, libc::PROT_READ | libc::PROT_WRITE, libc::MAP_SHARED, raw, 0) };
    if m == libc::MAP_FAILED {
        return Some(Err(false));
    }
    unsafe {
        libc::ioctl(raw, DMA_BUF_IOCTL_SYNC as _, &Sync { flags: SYNC_START | SYNC_WRITE });
        for (i, src) in img.chunks_exact(row).enumerate() {
            std::ptr::copy_nonoverlapping(src.as_ptr(), (m as *mut u8).add(offset + i * stride), row);
        }
        libc::ioctl(raw, DMA_BUF_IOCTL_SYNC as _, &Sync { flags: SYNC_END | SYNC_WRITE });
        libc::munmap(m, len);
    }
    Some(Ok(()))
}

/// The output region a frame captures, in output pixels.
pub struct FrameData {
    pub x: i32,
    pub y: i32,
    pub w: i32,
    pub h: i32,
    /// A frame is copied once (`already_used` after).
    pub used: std::sync::atomic::AtomicBool,
}

pub fn init(dh: &DisplayHandle) {
    dh.create_global::<Kestrel, ZwlrScreencopyManagerV1, _>(3, ManagerGlobal);
}

/// Reads one layer's pixels as B,G,R,A bytes (premultiplied, as Wayland clients draw them) and
/// gives them to `f(pixels, width, height, stride, has_alpha, swap_rb)`. `f` is not called when they
/// cannot be read: a buffer of another kind or format, a dmabuf that does not map or whose GPU work
/// is not done within a few milliseconds.
pub(crate) fn with_layer_pixels(kind: &BufferKind, buffer: &WlBuffer, f: &mut dyn FnMut(&[u8], usize, usize, usize, bool, bool)) {
    match kind {
        BufferKind::Shm { width, height, stride, format } => {
            if !matches!(format, wl_shm::Format::Argb8888 | wl_shm::Format::Xrgb8888 | wl_shm::Format::Abgr8888 | wl_shm::Format::Xbgr8888) {
                return;
            }
            let (w, h, st) = (*width as usize, *height as usize, *stride as usize);
            let alpha = matches!(format, wl_shm::Format::Argb8888 | wl_shm::Format::Abgr8888);
            let swap = matches!(format, wl_shm::Format::Abgr8888 | wl_shm::Format::Xbgr8888);
            let _ = with_buffer_contents(buffer, |ptr, len, d| {
                let off = d.offset as usize;
                if h > 0 && st >= w * 4 && off + st * (h - 1) + w * 4 <= len {
                    let px = unsafe { std::slice::from_raw_parts(ptr.add(off), len - off) };
                    f(px, w, h, st, alpha, swap);
                }
            });
        }
        BufferKind::Dmabuf(d) => {
            let code = d.format().code;
            if !matches!(code, Fourcc::Argb8888 | Fourcc::Xrgb8888 | Fourcc::Abgr8888 | Fourcc::Xbgr8888) {
                return;
            }
            let (w, h) = (d.size().w as usize, d.size().h as usize);
            let st = d.strides().next().unwrap_or(0) as usize;
            let off = d.offsets().next().unwrap_or(0) as usize;
            let Some(fd) = d.handles().next() else { return };
            let raw = fd.as_fd().as_raw_fd();
            let size = unsafe { libc::lseek(raw, 0, libc::SEEK_END) };
            if h == 0 || st < w * 4 || size < 0 || off + st * (h - 1) + w * 4 > size as usize {
                return;
            }
            let len = size as usize;
            let m = unsafe { libc::mmap(std::ptr::null_mut(), len, libc::PROT_READ, libc::MAP_SHARED, raw, 0) };
            if m == libc::MAP_FAILED {
                return;
            }
            // the client's GPU may still be writing it: wait a little, then read inside the
            // kernel's CPU-access bracket
            if crate::dmabuf_cpu::wait_ready(raw, 4) {
                crate::dmabuf_cpu::sync(raw, crate::dmabuf_cpu::READ_START);
                let px = unsafe { std::slice::from_raw_parts((m as *const u8).add(off), len - off) };
                f(px, w, h, st, matches!(code, Fourcc::Argb8888 | Fourcc::Abgr8888), matches!(code, Fourcc::Abgr8888 | Fourcc::Xbgr8888));
                crate::dmabuf_cpu::sync(raw, crate::dmabuf_cpu::READ_END);
            }
            unsafe { libc::munmap(m, len) };
        }
        BufferKind::Other => {}
    }
}

/// Reads one layer's pixels from its client's buffer ([`with_layer_pixels`]).
pub(crate) fn read_client(layer: &Layer, f: &mut dyn FnMut(&[u8], usize, usize, usize, bool, bool)) {
    with_layer_pixels(&layer.kind, &layer.buffer, f)
}

/// What [`compose_with`] could read.
pub struct Composed {
    /// Per layer of the scene: its pixels were read.
    pub read: Vec<bool>,
    /// Pixels of the region some read layer covers (counted only when asked for).
    pub covered: usize,
}

/// Composes `scene` into `out` (B,G,R,X bytes, `stride` per row), the output region at
/// (`rx`, `ry`) of size `w`×`h` in output pixels.
pub fn compose(scene: &Scene, out: &mut [u8], rx: i32, ry: i32, w: i32, h: i32, stride: usize) {
    compose_with(scene, out, (rx, ry, w, h), stride, false, &mut |l, f| read_client(l, f));
}

/// Samples per axis at most where a layer is shrunk more than 2:1 (reading costs grow with the
/// square of it).
const SPREAD_MAX: f64 = 2.0;

/// As [`compose`], each layer's pixels given by `read(layer, f)` (which calls `f` as
/// [`with_layer_pixels`] does, or not at all). Layers whose buffer is rotated or flipped are not
/// read. Where a layer is shrunk more than 2:1 each pixel is the average of samples spread over
/// its part of the layer (less shimmering text); else the nearest pixel. `covered`: count the
/// region's pixels some read layer covers.
pub fn compose_with(scene: &Scene, out: &mut [u8], (rx, ry, w, h): (i32, i32, i32, i32), stride: usize, covered: bool, read: &mut dyn FnMut(&Layer, &mut dyn FnMut(&[u8], usize, usize, usize, bool, bool))) -> Composed {
    use smithay::reexports::wayland_server::protocol::wl_output::Transform;
    for row in out.chunks_mut(stride).take(h as usize) {
        for p in row[..w as usize * 4].chunks_exact_mut(4) {
            p.copy_from_slice(&[0, 0, 0, 255]);
        }
    }
    let mut done = Composed { read: vec![false; scene.layers.len()], covered: 0 };
    let mut cov = if covered { vec![false; (w.max(0) * h.max(0)) as usize] } else { Vec::new() };
    let k = scene.scale;
    // the desktop only: per-app windows' layers are in their own Android windows' coordinates
    for (li, layer) in scene.layers.iter().enumerate().filter(|(_, l)| l.root == 0) {
        if layer.transform != Transform::Normal {
            continue;
        }
        // destination rectangle in output pixels, then relative to the region
        let x0 = (layer.dst.loc.x as f64 * k).round() as i32 - rx;
        let y0 = (layer.dst.loc.y as f64 * k).round() as i32 - ry;
        let x1 = ((layer.dst.loc.x + layer.dst.size.w) as f64 * k).round() as i32 - rx;
        let y1 = ((layer.dst.loc.y + layer.dst.size.h) as f64 * k).round() as i32 - ry;
        if x1 <= 0 || y1 <= 0 || x0 >= w || y0 >= h || x1 <= x0 || y1 <= y0 {
            continue;
        }
        read(layer, &mut |px, bw, bh, bst, alpha, swap| {
            done.read[li] = true;
            // viewport source crop (surface-local logical → buffer pixels)
            let (sx, sy, sw, sh) = match layer.src {
                Some(r) => {
                    let s = layer.buffer_scale as f64;
                    (r.loc.x * s, r.loc.y * s, r.size.w * s, r.size.h * s)
                }
                None => (0.0, 0.0, bw as f64, bh as f64),
            };
            let (dw, dh) = ((x1 - x0) as f64, (y1 - y0) as f64);
            // the buffer pixels each output column and row samples: the nearest one, or a few
            // spread over its part of the buffer when shrinking more than 2:1
            let spread = |ratio: f64| if ratio > 2.0 { ratio.ceil().min(SPREAD_MAX) as usize } else { 1 };
            let (nx, ny) = (spread(sw / dw), spread(sh / dh));
            let samples = |o: i32, o0: i32, n: usize, s0: f64, sl: f64, dl: f64, lim: usize| -> Vec<usize> {
                if n == 1 {
                    let b = (s0 + (o - o0) as f64 * sl / dl) as usize;
                    return if b < lim { vec![b] } else { Vec::new() };
                }
                (0..n).map(|j| (s0 + ((o - o0) as f64 + (j as f64 + 0.5) / n as f64) * sl / dl) as usize).filter(|b| *b < lim).collect()
            };
            let cols: Vec<Vec<usize>> = (x0.max(0)..x1.min(w)).map(|ox| samples(ox, x0, nx, sx, sw, dw, bw)).collect();
            for oy in y0.max(0)..y1.min(h) {
                let rows = samples(oy, y0, ny, sy, sh, dh, bh);
                if rows.is_empty() {
                    continue;
                }
                let orow = &mut out[oy as usize * stride..];
                for (ci, ox) in (x0.max(0)..x1.min(w)).enumerate() {
                    let cs = &cols[ci];
                    if cs.is_empty() {
                        continue;
                    }
                    let (mut sb, mut sg, mut sr, mut sa) = (0u32, 0u32, 0u32, 0u32);
                    for by in &rows {
                        let r = &px[by * bst..];
                        for bx in cs {
                            let s = &r[bx * 4..bx * 4 + 4];
                            sb += s[0] as u32;
                            sg += s[1] as u32;
                            sr += s[2] as u32;
                            sa += if alpha { s[3] as u32 } else { 255 };
                        }
                    }
                    let n = (rows.len() * cs.len()) as u32;
                    let (b, g, r, a) = ((sb / n) as u8, (sg / n) as u8, (sr / n) as u8, (sa / n) as u8);
                    let (b, r) = if swap { (r, b) } else { (b, r) };
                    let d = &mut orow[ox as usize * 4..ox as usize * 4 + 4];
                    if !alpha || layer.opaque || a == 255 {
                        d[0] = b;
                        d[1] = g;
                        d[2] = r;
                    } else {
                        let ia = 255 - a as u32;
                        d[0] = (b as u32 + d[0] as u32 * ia / 255).min(255) as u8;
                        d[1] = (g as u32 + d[1] as u32 * ia / 255).min(255) as u8;
                        d[2] = (r as u32 + d[2] as u32 * ia / 255).min(255) as u8;
                    }
                    d[3] = 255;
                    if covered {
                        let c = &mut cov[(oy * w + ox) as usize];
                        if !*c {
                            *c = true;
                            done.covered += 1;
                        }
                    }
                }
            }
        });
    }
    done
}

impl GlobalDispatch2<ZwlrScreencopyManagerV1, Kestrel> for ManagerGlobal {
    fn bind(&self, _s: &mut Kestrel, _dh: &DisplayHandle, _c: &Client, resource: New<ZwlrScreencopyManagerV1>, data_init: &mut DataInit<'_, Kestrel>) {
        data_init.init(resource, ManagerData);
    }
}

impl Dispatch2<ZwlrScreencopyManagerV1, Kestrel> for ManagerData {
    fn request(&self, state: &mut Kestrel, _c: &Client, _m: &ZwlrScreencopyManagerV1, request: manager::Request, _dh: &DisplayHandle, data_init: &mut DataInit<'_, Kestrel>) {
        let ((ow, oh), _) = state.backend_mode();
        let k = state.scale();
        let (f, region) = match request {
            manager::Request::CaptureOutput { frame, .. } => (frame, (0, 0, ow, oh)),
            manager::Request::CaptureOutputRegion { frame, x, y, width, height, .. } => {
                // logical → output pixels, clipped to the output (in f64: client values can be
                // anything)
                let px = |v: f64| (v * k).round().clamp(0.0, i32::MAX as f64);
                let (x0, y0) = (px(x as f64).min(ow as f64) as i32, px(y as f64).min(oh as f64) as i32);
                let (x1, y1) = (px(x as f64 + width as f64).min(ow as f64) as i32, px(y as f64 + height as f64).min(oh as f64) as i32);
                (frame, (x0, y0, (x1 - x0).max(0), (y1 - y0).max(0)))
            }
            _ => return,
        };
        let (x, y, w, h) = region;
        let fr = data_init.init(f, FrameData { x, y, w, h, used: Default::default() });
        if w == 0 || h == 0 {
            fr.failed();
            return;
        }
        fr.buffer(wl_shm::Format::Xrgb8888, w as u32, h as u32, w as u32 * 4);
        if fr.version() >= 3 {
            // a linear XRGB8888 dmabuf too: xdg-desktop-portal-wlr (screen sharing) gives up
            // without a dmabuf offer
            fr.linux_dmabuf(DRM_FORMAT_XRGB8888, w as u32, h as u32);
            fr.buffer_done();
        }
    }
}

impl Dispatch2<ZwlrScreencopyFrameV1, Kestrel> for FrameData {
    fn request(&self, state: &mut Kestrel, _c: &Client, fr: &ZwlrScreencopyFrameV1, request: frame::Request, _dh: &DisplayHandle, _d: &mut DataInit<'_, Kestrel>) {
        let (buffer, with_damage) = match request {
            frame::Request::Copy { buffer } => (buffer, false),
            frame::Request::CopyWithDamage { buffer } => (buffer, true),
            _ => return,
        };
        if self.used.swap(true, std::sync::atomic::Ordering::Relaxed) {
            fr.post_error(frame::Error::AlreadyUsed, "frame already copied");
            return;
        }
        let scene = state.last_scene();
        let (x, y, w, h) = (self.x, self.y, self.w, self.h);
        // compose first: reading the source buffers inside the destination's access is not allowed
        let row = w as usize * 4;
        let mut img = vec![0u8; row * h as usize];
        compose(&scene, &mut img, x, y, w, h, row);
        let ok = with_buffer_contents(&buffer, |ptr, len, d| {
            let fmt_ok = matches!(d.format, wl_shm::Format::Xrgb8888 | wl_shm::Format::Argb8888);
            let st = d.stride as usize;
            if !fmt_ok || d.width != w || d.height != h || st < row || d.offset as usize + st * h as usize > len {
                return None;
            }
            for (i, src) in img.chunks_exact(row).enumerate() {
                unsafe { std::ptr::copy_nonoverlapping(src.as_ptr(), (ptr as *mut u8).add(d.offset as usize + i * st), row) };
            }
            Some(())
        });
        // not a wl_shm buffer: a dmabuf (offered for screen sharing) the image goes into
        let ok = match ok {
            Err(_) => match copy_into_dmabuf(&buffer, &img, w, h, row) {
                Some(Ok(())) => Ok(Some(())),
                Some(Err(true)) => Ok(None), // format or size not as offered: the protocol error
                Some(Err(false)) | None => ok, // could not be mapped: failed()
            },
            ok => ok,
        };
        match ok {
            Ok(Some(())) => {}
            // a wl_shm buffer of the wrong size or format: the protocol's error
            Ok(None) => {
                fr.post_error(frame::Error::InvalidBuffer, "buffer does not match the advertised format and size");
                return;
            }
            // not a wl_shm buffer (only shm is advertised)
            Err(_) => {
                fr.failed();
                return;
            }
        }
        let mut ts: libc::timespec = unsafe { std::mem::zeroed() };
        unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut ts) };
        fr.flags(frame::Flags::empty());
        if with_damage {
            // every capture is composed whole: all of it is damage
            fr.damage(0, 0, w as u32, h as u32);
        }
        let sec = ts.tv_sec as u64;
        fr.ready((sec >> 32) as u32, sec as u32, ts.tv_nsec as u32);
    }

    fn destroyed(&self, _s: &mut Kestrel, _c: ClientId, _r: &ZwlrScreencopyFrameV1) {}
}
