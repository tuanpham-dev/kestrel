//! Frame timing: vsync from `AChoreographer` on a thread of its own, only while the
//! compositor wants it; "latched" from the transaction's commit callback.

use std::{
    ffi::c_void,
    os::fd::{AsRawFd, FromRawFd, OwnedFd},
    ptr,
    sync::{
        atomic::{AtomicBool, AtomicI64, AtomicU32, Ordering},
        Arc,
    },
    thread,
};

use ndk_sys as ndk;

/// Shared between the compositor thread, the Choreographer thread and binder callbacks.
pub struct Clock {
    want: AtomicBool,
    quit: AtomicBool,
    posted: AtomicBool,
    /// Last vsync frame time (CLOCK_MONOTONIC ns) not yet consumed, or 0.
    pub vsync_ns: AtomicI64,
    /// Transactions applied but not yet latched.
    pub in_flight: AtomicU32,
    kick: OwnedFd,
    wake: OwnedFd,
    pub vsyncs: AtomicU32,
    pub latches: AtomicU32,
}

struct Ctx {
    clock: Arc<Clock>,
    choreographer: *mut ndk::AChoreographer,
}

unsafe extern "C" fn on_vsync(frame_time_nanos: i64, ctx: *mut c_void) {
    let ctx = &*(ctx as *const Ctx);
    let c = &ctx.clock;
    c.posted.store(false, Ordering::SeqCst);
    let t = frame_time_nanos;
    c.vsync_ns.store(t, Ordering::SeqCst);
    c.vsyncs.fetch_add(1, Ordering::Relaxed);
    libc::eventfd_write(c.wake.as_raw_fd(), 1);
    if c.want.load(Ordering::SeqCst) && !c.posted.swap(true, Ordering::SeqCst) {
        ndk::AChoreographer_postFrameCallback64(ctx.choreographer, Some(on_vsync), ctx as *const Ctx as *mut c_void);
    }
}

impl Clock {
    /// Starts the Choreographer thread. `wake` is the compositor's eventfd (a clone).
    pub fn start(wake: OwnedFd) -> std::io::Result<Arc<Clock>> {
        let mut p = [0; 2];
        if unsafe { libc::pipe2(p.as_mut_ptr(), libc::O_CLOEXEC | libc::O_NONBLOCK) } != 0 {
            return Err(std::io::Error::last_os_error());
        }
        let (kick_r, kick_w) = unsafe { (OwnedFd::from_raw_fd(p[0]), OwnedFd::from_raw_fd(p[1])) };
        let clock = Arc::new(Clock {
            want: AtomicBool::new(false),
            quit: AtomicBool::new(false),
            posted: AtomicBool::new(false),
            vsync_ns: AtomicI64::new(0),
            in_flight: AtomicU32::new(0),
            vsyncs: AtomicU32::new(0),
            latches: AtomicU32::new(0),
            kick: kick_w,
            wake,
        });
        let c2 = clock.clone();
        thread::Builder::new()
            .name("kestrel-vsync".into())
            .spawn(move || unsafe {
                // fds without callbacks (our kick pipe) need ALLOW_NON_CALLBACKS
                ndk::ALooper_prepare(ndk::ALOOPER_PREPARE_ALLOW_NON_CALLBACKS as i32);
                let choreographer = ndk::AChoreographer_getInstance();
                let ctx = Box::leak(Box::new(Ctx { clock: c2, choreographer }));
                let r = ndk::ALooper_addFd(ndk::ALooper_forThread(), kick_r.as_raw_fd(), 1, ndk::ALOOPER_EVENT_INPUT as i32, None, ptr::null_mut());
                if r != 1 {
                    log::error!("vsync thread: ALooper_addFd failed ({r}): no vsync");
                }
                loop {
                    let ident = ndk::ALooper_pollOnce(-1, ptr::null_mut(), ptr::null_mut(), ptr::null_mut());
                    if ident == 1 {
                        let mut b = [0u8; 64];
                        while libc::read(kick_r.as_raw_fd(), b.as_mut_ptr() as *mut _, b.len()) > 0 {}
                        let c = &ctx.clock;
                        if c.quit.load(Ordering::SeqCst) {
                            // a vsync callback may still be posted: the context stays leaked (small)
                            ndk::ALooper_removeFd(ndk::ALooper_forThread(), kick_r.as_raw_fd());
                            return;
                        }
                        if c.want.load(Ordering::SeqCst) && !c.posted.swap(true, Ordering::SeqCst) {
                            ndk::AChoreographer_postFrameCallback64(choreographer, Some(on_vsync), ctx as *const Ctx as *mut c_void);
                        }
                    }
                }
            })
            .unwrap();
        Ok(clock)
    }

    pub fn want(&self, want: bool) {
        let was = self.want.swap(want, Ordering::SeqCst);
        let _ = was;
        if want && !self.posted.load(Ordering::SeqCst) {
            unsafe { libc::write(self.kick.as_raw_fd(), [1u8].as_ptr() as *const _, 1) };
        }
    }

    /// Ends the Choreographer thread (the compositor is stopping).
    pub fn stop(&self) {
        self.want.store(false, Ordering::SeqCst);
        self.quit.store(true, Ordering::SeqCst);
        unsafe { libc::write(self.kick.as_raw_fd(), [1u8].as_ptr() as *const _, 1) };
    }

    /// Called from the transaction's commit callback (binder thread).
    pub fn latched(&self) {
        self.latches.fetch_add(1, Ordering::Relaxed);
        let _ = self.in_flight.try_update(Ordering::SeqCst, Ordering::SeqCst, |n| Some(n.saturating_sub(1)));
        unsafe { libc::eventfd_write(self.wake.as_raw_fd(), 1) };
    }
}
