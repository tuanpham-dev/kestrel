//! libandroid `surface_control.h` (API 29+), not bound by ndk-sys.
#![allow(non_camel_case_types, dead_code)]

use std::ffi::{c_char, c_void};

pub use ndk_sys::{AHardwareBuffer, ANativeWindow, ARect};

#[repr(C)]
pub struct ASurfaceControl {
    _p: [u8; 0],
}
#[repr(C)]
pub struct ASurfaceTransaction {
    _p: [u8; 0],
}
#[repr(C)]
pub struct ASurfaceTransactionStats {
    _p: [u8; 0],
}

pub type OnComplete = unsafe extern "C" fn(ctx: *mut c_void, stats: *mut ASurfaceTransactionStats);

pub const VISIBILITY_HIDE: i8 = 0;
pub const VISIBILITY_SHOW: i8 = 1;
pub const TRANSPARENCY_TRANSPARENT: i8 = 0;
pub const TRANSPARENCY_TRANSLUCENT: i8 = 1;
pub const TRANSPARENCY_OPAQUE: i8 = 2;
/// ANativeWindow_FrameRateCompatibility
pub const FRAME_RATE_COMPATIBILITY_DEFAULT: i8 = 0;

#[link(name = "android")]
extern "C" {
    pub fn ASurfaceControl_createFromWindow(parent: *mut ANativeWindow, name: *const c_char) -> *mut ASurfaceControl;
    pub fn ASurfaceControl_create(parent: *mut ASurfaceControl, name: *const c_char) -> *mut ASurfaceControl;
    pub fn ASurfaceControl_release(sc: *mut ASurfaceControl);

    pub fn ASurfaceTransaction_create() -> *mut ASurfaceTransaction;
    pub fn ASurfaceTransaction_delete(t: *mut ASurfaceTransaction);
    pub fn ASurfaceTransaction_apply(t: *mut ASurfaceTransaction);
    /// API 31: called when SurfaceFlinger has latched the transaction (before it is presented).
    pub fn ASurfaceTransaction_setOnCommit(t: *mut ASurfaceTransaction, ctx: *mut c_void, f: OnComplete);
    pub fn ASurfaceTransaction_setOnComplete(t: *mut ASurfaceTransaction, ctx: *mut c_void, f: OnComplete);
    pub fn ASurfaceTransaction_reparent(t: *mut ASurfaceTransaction, sc: *mut ASurfaceControl, new_parent: *mut ASurfaceControl);
    pub fn ASurfaceTransaction_setVisibility(t: *mut ASurfaceTransaction, sc: *mut ASurfaceControl, visibility: i8);
    pub fn ASurfaceTransaction_setZOrder(t: *mut ASurfaceTransaction, sc: *mut ASurfaceControl, z: i32);
    pub fn ASurfaceTransaction_setBuffer(t: *mut ASurfaceTransaction, sc: *mut ASurfaceControl, buffer: *mut AHardwareBuffer, acquire_fence_fd: i32);
    pub fn ASurfaceTransaction_setBufferDataSpace(t: *mut ASurfaceTransaction, sc: *mut ASurfaceControl, data_space: i32);
    /// `source` in buffer pixels, `destination` in parent pixels (C++ references: pointers in the ABI).
    pub fn ASurfaceTransaction_setGeometry(t: *mut ASurfaceTransaction, sc: *mut ASurfaceControl, source: *const ARect, destination: *const ARect, transform: i32);
    /// API 31: the layer's bounds in its own (buffer) space; with setScale and setPosition the
    /// well-defined replacement for setGeometry.
    pub fn ASurfaceTransaction_setCrop(t: *mut ASurfaceTransaction, sc: *mut ASurfaceControl, crop: *const ARect);
    pub fn ASurfaceTransaction_setPosition(t: *mut ASurfaceTransaction, sc: *mut ASurfaceControl, x: i32, y: i32);
    pub fn ASurfaceTransaction_setScale(t: *mut ASurfaceTransaction, sc: *mut ASurfaceControl, x_scale: f32, y_scale: f32);
    pub fn ASurfaceTransaction_setBufferTransparency(t: *mut ASurfaceTransaction, sc: *mut ASurfaceControl, transparency: i8);
    pub fn ASurfaceTransaction_setFrameRate(t: *mut ASurfaceTransaction, sc: *mut ASurfaceControl, frame_rate: f32, compatibility: i8);

    pub fn ASurfaceTransactionStats_getLatchTime(stats: *mut ASurfaceTransactionStats) -> i64;
    /// Signals when the transaction's frame is on the display; -1 if there is none.
    pub fn ASurfaceTransactionStats_getPresentFenceFd(stats: *mut ASurfaceTransactionStats) -> i32;
    /// The fence for the buffer this transaction replaced on `sc`; -1 when there is none. Caller owns it.
    pub fn ASurfaceTransactionStats_getPreviousReleaseFenceFd(stats: *mut ASurfaceTransactionStats, sc: *mut ASurfaceControl) -> i32;
}
