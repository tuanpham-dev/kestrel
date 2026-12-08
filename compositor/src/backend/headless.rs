//! Backend with no display: records every scene and the shm pixels of each layer, and releases
//! buffers as soon as they are replaced. Used by the protocol tests and on development machines.

use std::sync::{Arc, Mutex};

use smithay::{
    reexports::wayland_server::{backend::ObjectId, protocol::wl_buffer::WlBuffer, Resource},
    wayland::shm::with_buffer_contents,
};

use super::Backend;
use crate::scene::{BufferKind, Scene};

#[derive(Default)]
pub struct Record {
    /// The scenes presented, oldest first (the last 128 to 256).
    pub scenes: Vec<Scene>,
    /// First pixel (as stored, little-endian u32) of each surface's current shm buffer.
    pub first_pixel: Vec<(ObjectId, u32)>,
    /// Per-app window events, in order.
    pub window_events: Vec<super::WindowEvent>,
    /// On-screen keyboard events, in order.
    pub ime_events: Vec<crate::ime::ImeEvent>,
    /// Keymap label texts reported, in order.
    pub keymaps: Vec<String>,
    /// Lock states reported (caps, num), in order.
    pub key_locks: Vec<(bool, bool)>,
    /// Pointer capture requests, in order.
    pub captures: Vec<Option<u32>>,
    /// Named cursors given to the host, in order (None: hidden).
    pub host_cursors: Vec<Option<&'static str>>,
    /// Client-drawn cursors given to the host, in order.
    pub cursor_images: Vec<super::CursorImage>,
    /// Tests: report presentation times (as the Android backend does) instead of answering feedback at once.
    pub reports_presentation: bool,
    /// Tests: presentation reports the next dispatch returns.
    pub presented: Vec<(u64, Option<std::time::Duration>)>,
    /// Scenes presented so far (the `present` calls).
    pub presents: u64,
    /// Touch gesture feedback (ring, ticks), in order.
    pub gestures: Vec<super::GestureEvent>,
    /// Windows that got the keyboard focus: (app id, title, kind), in order.
    pub focus_apps: Vec<(String, String, u8)>,
}

pub struct Headless {
    size: (i32, i32),
    refresh: i32,
    pub record: Arc<Mutex<Record>>,
    shown: Vec<(ObjectId, WlBuffer)>,
}

impl Headless {
    pub fn new(width: i32, height: i32) -> (Self, Arc<Mutex<Record>>) {
        let record = Arc::new(Mutex::new(Record::default()));
        (Headless { size: (width, height), refresh: 60_000, record: record.clone(), shown: Vec::new() }, record)
    }

    /// Tests: the display's size changes (the Activity's window rotated or resized). Through
    /// `Kestrel::with_backend`, which makes the output follow.
    pub fn set_size(&mut self, width: i32, height: i32) {
        self.size = (width, height);
    }
}

impl Backend for Headless {
    fn mode(&self) -> ((i32, i32), i32) {
        (self.size, self.refresh)
    }
    fn pointer_capture(&mut self, root: Option<u32>) {
        self.record.lock().unwrap().captures.push(root);
    }
    fn ime_event(&mut self, ev: crate::ime::ImeEvent) {
        self.record.lock().unwrap().ime_events.push(ev);
    }
    fn keymap(&mut self, text: String) {
        self.record.lock().unwrap().keymaps.push(text);
    }
    fn key_locks(&mut self, caps: bool, num: bool) {
        self.record.lock().unwrap().key_locks.push((caps, num));
    }
    fn set_refresh(&mut self, mhz: i32) {
        self.refresh = mhz;
    }
    fn gesture(&mut self, ev: super::GestureEvent) {
        self.record.lock().unwrap().gestures.push(ev);
    }
    fn focus_app(&mut self, app_id: &str, title: &str, kind: u8) {
        self.record.lock().unwrap().focus_apps.push((app_id.to_string(), title.to_string(), kind));
    }

    fn reports_presentation(&self) -> bool {
        self.record.lock().unwrap().reports_presentation
    }
    fn dispatch(&mut self) -> super::Events {
        super::Events { presented: std::mem::take(&mut self.record.lock().unwrap().presented), ..Default::default() }
    }

    fn present(&mut self, scene: &Scene) {
        let mut rec = self.record.lock().unwrap();
        rec.presents += 1;
        for layer in &scene.layers {
            if let BufferKind::Shm { .. } = layer.kind {
                if layer.new_buffer {
                    let px = with_buffer_contents(&layer.buffer, |ptr, len, d| {
                        let off = d.offset as usize;
                        if off + 4 <= len { unsafe { (ptr.add(off) as *const u32).read_unaligned() } } else { 0 }
                    })
                    .unwrap_or(0);
                    rec.first_pixel.retain(|(s, _)| s != &layer.surface);
                    rec.first_pixel.push((layer.surface.clone(), px));
                }
            }
        }
        // Release buffers no longer shown (replaced or surface gone): the copy above is done.
        let next: Vec<(ObjectId, WlBuffer)> = scene.layers.iter().map(|l| (l.surface.clone(), l.buffer.clone())).collect();
        for (surface, buffer) in self.shown.drain(..) {
            if !next.iter().any(|(s, b)| s == &surface && b == &buffer) && buffer.is_alive() {
                buffer.release();
            }
        }
        self.shown = next;
        rec.scenes.push(scene.clone());
        if rec.scenes.len() > 256 {
            rec.scenes.drain(..128);
        }
    }
    fn as_any(&mut self) -> &mut dyn std::any::Any {
        self
    }
    fn holds(&self, buffer: &WlBuffer) -> bool {
        self.shown.iter().any(|(_, b)| b == buffer)
    }
    fn dmabuf_device(&self) -> Option<u64> {
        Some(0)
    }
    fn window_event(&mut self, ev: super::WindowEvent) {
        self.record.lock().unwrap().window_events.push(ev);
    }
    fn set_host_cursor(&mut self, name: Option<&'static str>) {
        self.record.lock().unwrap().host_cursors.push(name);
    }
    fn set_host_cursor_image(&mut self, img: &super::CursorImage) {
        self.record.lock().unwrap().cursor_images.push(img.clone());
    }
}
