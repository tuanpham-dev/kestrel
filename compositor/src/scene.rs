//! The flat, back-to-front list of surfaces to show, built from the window stack and each
//! window's surface tree (subsurfaces, then popups). A backend maps each [`Layer`] to one
//! presentation layer.

use smithay::{
    reexports::wayland_server::{
        backend::ObjectId,
        protocol::{wl_buffer::WlBuffer, wl_output::Transform, wl_shm},
        Resource,
    },
    utils::{Logical, Point, Rectangle, Size},
};

#[derive(Debug, Clone)]
pub enum BufferKind {
    /// `wl_shm` buffer: the backend copies or uploads it.
    Shm { width: i32, height: i32, stride: i32, format: wl_shm::Format },
    /// `linux-dmabuf` buffer (single plane, linear).
    Dmabuf(smithay::backend::allocator::dmabuf::Dmabuf),
    /// Anything else.
    Other,
}

#[derive(Debug, Clone)]
pub struct Layer {
    /// The `wl_surface` this layer shows; stable while the surface lives.
    pub surface: ObjectId,
    /// The Android window it is shown in: 0 = the desktop, else a per-app window's id.
    /// `dst` is relative to that window.
    pub root: u32,
    /// The surface itself (backends keep hidden layers until it is destroyed).
    pub wl: smithay::reexports::wayland_server::protocol::wl_surface::WlSurface,
    pub buffer: WlBuffer,
    pub kind: BufferKind,
    /// True when this commit attached a new buffer (as opposed to a moved or unchanged surface).
    pub new_buffer: bool,
    /// Where the surface goes, in logical output coordinates (after viewport scaling).
    pub dst: Rectangle<i32, Logical>,
    /// Viewport source crop, in surface-local logical coordinates.
    pub src: Option<Rectangle<f64, Logical>>,
    pub buffer_scale: i32,
    pub transform: Transform,
    /// The buffer's format has no alpha channel (XRGB and the like): the layer can be marked opaque.
    pub opaque: bool,
}

impl Layer {
    pub fn buffer_id(&self) -> u32 {
        self.buffer.id().protocol_id()
    }
}

/// A bitmap the compositor drew itself (a window's title bar): premultiplied BGRA.
#[derive(Debug, Default)]
pub struct DecoImage {
    /// Changes whenever the pixels do (the backend uploads again then).
    pub id: u64,
    pub w: u32,
    pub h: u32,
    pub pixels: Vec<u8>,
}

/// A compositor-drawn bitmap (a title bar, the window switcher) shown just under layer `before`
/// of [`Scene::layers`].
#[derive(Debug, Clone)]
pub struct SceneDeco {
    /// Stable per window.
    pub key: u32,
    pub root: u32,
    pub before: usize,
    /// Bitmaps with the same `before` stack by this, lowest first (0: title bars and the
    /// pointer arrow; the window switcher's pictures above them).
    pub order: u8,
    /// Logical output coordinates, like [`Layer::dst`].
    pub dst: Rectangle<i32, Logical>,
    /// The width (px) of the image's left part that is shown, stretched over `dst`.
    pub crop_w: u32,
    pub img: std::sync::Arc<DecoImage>,
}

#[derive(Debug, Clone)]
pub struct Scene {
    /// Back to front.
    pub layers: Vec<Layer>,
    /// Compositor-drawn bars (server-side title bars).
    pub decos: Vec<SceneDeco>,
    pub output_size: Size<i32, Logical>,
    /// Output scale: physical pixels per logical unit (backends multiply `dst` by it).
    pub scale: f64,
    /// Bitmaps left out of this scene may come back soon (a window switch shows other
    /// windows for a moment): a backend hides them rather than freeing them.
    pub keep_decos: bool,
}

impl Scene {
    pub fn layer_for(&self, surface: &ObjectId) -> Option<&Layer> {
        self.layers.iter().find(|l| &l.surface == surface)
    }
    pub fn origin_of(&self, surface: &ObjectId) -> Option<Point<i32, Logical>> {
        self.layer_for(surface).map(|l| l.dst.loc)
    }
}

impl Default for Scene {
    fn default() -> Self {
        Scene { layers: Vec::new(), decos: Vec::new(), output_size: Size::default(), scale: 1.0, keep_decos: false }
    }
}
