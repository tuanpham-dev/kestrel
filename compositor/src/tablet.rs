//! S Pen: Android stylus events → the tablet-v2 protocol (pressure, tilt, hover, the
//! pen button, the eraser end). Xwayland binds tablet-v2 itself and hands it to X11 apps as
//! XInput tablet devices. A client that has no tablet tool object (it never bound the tablet
//! protocol) gets the pen as a mouse, so it still draws and clicks.

use smithay::{
    backend::input::{ButtonState, InputTime, TabletToolCapabilities, TabletToolDescriptor, TabletToolType},
    input::{
        pointer::{ButtonEvent as PointerButtonEvent, MotionEvent as PointerMotionEvent},
        tablet::{
            tool::{AxisFrame, ButtonEvent, DownEvent, MotionEvent, ProximityInEvent, ProximityOutEvent, TabletToolHandle, UpEvent},
            Tablet, TabletDescriptor, TabletSeatTrait,
        },
    },
    reexports::wayland_server::{protocol::wl_surface::WlSurface, Resource},
    utils::{Logical, Point, SERIAL_COUNTER},
};

use crate::{input::BTN_LEFT, state::Kestrel};

/// The pen's state in one Android event, positions in output pixels of host window `root`.
#[derive(Debug, Clone, Copy, Default, PartialEq)]
pub struct Stylus {
    pub x: f64,
    pub y: f64,
    /// 0..1
    pub pressure: f64,
    /// Degrees, -90..90, as tablet-v2 reports them.
    pub tilt_x: f64,
    pub tilt_y: f64,
    /// Within hover range (or touching).
    pub near: bool,
    pub touching: bool,
    /// The pen's side button.
    pub button: bool,
    /// The eraser end (a different tool).
    pub eraser: bool,
    pub time: u32,
}

/// evdev BTN_STYLUS: the S Pen's side button.
const BTN_STYLUS: u32 = 0x14b;
const BTN_RIGHT: u32 = 0x111;

#[derive(Default)]
pub struct PenState {
    last: Stylus,
    tablet: Option<Tablet>,
    /// The last events went to the pointer (the client under the pen has no tablet tool).
    emulating: bool,
    /// The pointer button an emulated press holds (released with the same).
    emu_button: Option<u32>,
    /// A stroke the window switcher took (the tip went down during a switch, or was down when
    /// it started): nothing of it reaches a window until the tip lifts.
    switcher_stroke: bool,
}

type Tool = TabletToolHandle<Kestrel>;

impl Kestrel {
    fn tool_descriptor(eraser: bool) -> TabletToolDescriptor {
        TabletToolDescriptor {
            tool_type: if eraser { TabletToolType::Eraser } else { TabletToolType::Pen },
            hardware_serial: if eraser { 2 } else { 1 },
            hardware_id_wacom: 0,
            capabilities: TabletToolCapabilities::PRESSURE | TabletToolCapabilities::TILT,
        }
    }

    /// The tablet and the pen's two tools (tip, eraser), made on first use and advertised to
    /// every client that binds the tablet protocol.
    fn pen_tools(&mut self) -> (Tablet, Tool, Tool) {
        let dh = self.dh.clone();
        let ts = self.seat.tablet_seat();
        let tablet = match &self.pen.tablet {
            Some(t) => t.clone(),
            None => {
                let t = ts.add_wp_tablet(&dh, &TabletDescriptor { name: "S Pen".into(), usb_id: None, syspath: None });
                self.pen.tablet = Some(t.clone());
                t
            }
        };
        let tip = match ts.get_tool(&Self::tool_descriptor(false)) {
            Some(t) => t,
            None => ts.add_wp_tool(self, &dh, &Self::tool_descriptor(false)),
        };
        let eraser = match ts.get_tool(&Self::tool_descriptor(true)) {
            Some(t) => t,
            None => ts.add_wp_tool(self, &dh, &Self::tool_descriptor(true)),
        };
        (tablet, tip, eraser)
    }

    /// One stylus event from host window `root`.
    pub fn handle_stylus(&mut self, root: u32, mut s: Stylus) {
        let k = self.scale();
        s.x /= k;
        s.y /= k;
        self.input_root = root;
        // during a window switch the pen is the switcher's: the tip landing on a tile picks
        // it, anywhere else ends the switch as Esc does; no window hears of it
        if self.switcher_active() || self.pen.switcher_stroke {
            let loc: Point<f64, Logical> = (s.x, s.y).into();
            if s.touching && !self.pen.switcher_stroke {
                self.pen.switcher_stroke = true;
                match self.switcher_tile_at(loc) {
                    Some(id) => self.switcher_pick(id),
                    None => self.switcher_cancel(),
                }
            } else if !s.touching {
                self.pen.switcher_stroke = false;
            }
            // to the windows the pen is out of range: its next event after the switch comes in afresh
            self.pen.last = Stylus::default();
            self.pen.emulating = false;
            return;
        }
        let (tablet, tip, eraser) = self.pen_tools();
        let mut last = self.pen.last;
        let time = InputTime::from_millis(s.time);
        // the other end of the pen is another tool: the one in use leaves first
        if last.near && last.eraser != s.eraser && !self.pen.emulating {
            let old = if last.eraser { eraser.clone() } else { tip.clone() };
            if last.touching {
                old.up(self, &UpEvent { serial: SERIAL_COUNTER.next_serial(), time });
            }
            if last.button {
                old.button(self, &ButtonEvent { serial: SERIAL_COUNTER.next_serial(), button: BTN_STYLUS, state: ButtonState::Released, time });
            }
            old.proximity_out(self, &ProximityOutEvent { serial: SERIAL_COUNTER.next_serial(), time });
            old.frame(self, time);
            last = Stylus::default();
        }
        let tool = if s.eraser { eraser } else { tip };
        let loc: Point<f64, Logical> = (s.x, s.y).into();
        self.pointer_loc = loc;
        let focus = self.surface_under(loc);
        // the tip landing or lifting, as a click (a text field it opens gets the keyboard)
        if s.touching != last.touching {
            self.note_press(loc);
        }
        let tablet_client = focus
            .as_ref()
            .and_then(|(f, _)| self.dh.get_client(f.id()).ok())
            .map(|c| tool.client_tools(&c).next().is_some())
            .unwrap_or(false);
        // a stroke stays with what it started as; otherwise the client decides
        let as_pointer = if last.touching { self.pen.emulating } else { !tablet_client };
        if as_pointer {
            if !self.pen.emulating && last.near {
                // leaving a tablet client for one without: the tool leaves (button up first)
                if last.button {
                    tool.button(self, &ButtonEvent { serial: SERIAL_COUNTER.next_serial(), button: BTN_STYLUS, state: ButtonState::Released, time });
                }
                tool.proximity_out(self, &ProximityOutEvent { serial: SERIAL_COUNTER.next_serial(), time });
                tool.frame(self, time);
            }
            self.stylus_as_pointer(s, focus);
            self.pen.last = s;
            return;
        }
        let axis = AxisFrame::new().pressure(s.pressure).tilt(s.tilt_x, s.tilt_y);
        if s.near && (!last.near || self.pen.emulating) {
            tool.proximity_in(self, focus.clone(), tablet, &ProximityInEvent { location: loc, axis: Some(axis), serial: SERIAL_COUNTER.next_serial(), time });
        } else if s.near {
            tool.motion(self, focus.clone(), &MotionEvent { location: loc, serial: SERIAL_COUNTER.next_serial(), time });
            tool.axis(self, axis);
        }
        self.pen.emulating = false;
        if s.touching && !last.touching {
            // the pen touching a window focuses it, as a click does
            self.focus_under(focus.as_ref().map(|f| &f.0));
            tool.down(self, &DownEvent { serial: SERIAL_COUNTER.next_serial(), time });
        } else if !s.touching && last.touching {
            tool.up(self, &UpEvent { serial: SERIAL_COUNTER.next_serial(), time });
        }
        if s.button != last.button {
            let state = if s.button { ButtonState::Pressed } else { ButtonState::Released };
            tool.button(self, &ButtonEvent { serial: SERIAL_COUNTER.next_serial(), button: BTN_STYLUS, state, time });
        }
        if !s.near && last.near {
            tool.proximity_out(self, &ProximityOutEvent { serial: SERIAL_COUNTER.next_serial(), time });
        }
        tool.frame(self, time);
        self.pen.last = s;
    }

    /// A window switch starts: the pen leaves the window it was over (lifted, its button let
    /// go, out of range), and a stroke under way is the switcher's until the tip lifts.
    pub(crate) fn pen_leave_for_switch(&mut self, time: u32) {
        let last = self.pen.last;
        let time = InputTime::from_millis(time);
        if self.pen.emulating {
            if let Some(button) = self.pen.emu_button.take() {
                let ptr = self.seat.get_pointer().unwrap();
                ptr.button(self, &PointerButtonEvent { button, state: ButtonState::Released, serial: SERIAL_COUNTER.next_serial(), time });
                ptr.frame(self);
            }
        } else if last.near {
            let (_, tip, eraser) = self.pen_tools();
            let tool = if last.eraser { eraser } else { tip };
            if last.touching {
                tool.up(self, &UpEvent { serial: SERIAL_COUNTER.next_serial(), time });
            }
            if last.button {
                tool.button(self, &ButtonEvent { serial: SERIAL_COUNTER.next_serial(), button: BTN_STYLUS, state: ButtonState::Released, time });
            }
            tool.proximity_out(self, &ProximityOutEvent { serial: SERIAL_COUNTER.next_serial(), time });
            tool.frame(self, time);
        }
        self.pen.switcher_stroke = last.touching;
        self.pen.last = Stylus::default();
        self.pen.emulating = false;
    }

    /// Raises and focuses the window of `surface` (a pen press, as a click).
    fn focus_under(&mut self, surface: Option<&WlSurface>) {
        let Some(surface) = surface else { return };
        let mut root = surface.clone();
        while let Some(p) = smithay::wayland::compositor::get_parent(&root) {
            root = p;
        }
        if let Some(top) = self.windows.iter().find(|w| w.is(&root)).and_then(|w| w.wl_surface()) {
            self.raise(&top);
            self.focus(Some(&top));
        }
    }

    fn stylus_as_pointer(&mut self, s: Stylus, focus: Option<(WlSurface, Point<f64, Logical>)>) {
        self.pen.emulating = s.near || s.touching;
        let ptr = self.seat.get_pointer().unwrap();
        let time = InputTime::from_millis(s.time);
        if s.near {
            ptr.motion(self, focus.clone(), &PointerMotionEvent { location: (s.x, s.y).into(), serial: SERIAL_COUNTER.next_serial(), time });
        }
        if s.touching && self.pen.emu_button.is_none() {
            self.focus_under(focus.as_ref().map(|f| &f.0));
            // with the side button held: a right click
            let button = if s.button { BTN_RIGHT } else { BTN_LEFT };
            self.pen.emu_button = Some(button);
            ptr.button(self, &PointerButtonEvent { button, state: ButtonState::Pressed, serial: SERIAL_COUNTER.next_serial(), time });
        } else if !s.touching {
            if let Some(button) = self.pen.emu_button.take() {
                ptr.button(self, &PointerButtonEvent { button, state: ButtonState::Released, serial: SERIAL_COUNTER.next_serial(), time });
            }
        }
        ptr.frame(self);
    }
}
