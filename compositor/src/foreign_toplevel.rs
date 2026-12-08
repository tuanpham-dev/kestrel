//! `wlr-foreign-toplevel-management-unstable-v1` window lists for panels (XFCE's
//! task list through libxfce4windowing) and their controls: activate, (un)minimize,
//! (un)maximize, (un)fullscreen, close.
//!
//! [`Kestrel::refresh_foreign_toplevels`] runs after every dispatch: it announces new windows,
//! resends a window's title, app id or state when they changed, and closes handles of windows
//! that are gone.

use std::collections::HashMap;

use smithay::{
    reexports::{
        wayland_protocols::xdg::shell::server::xdg_toplevel::State as TState,
        wayland_server::{
            backend::{ClientId, ObjectId},
            protocol::wl_surface::WlSurface,
            Client, DataInit, DisplayHandle, New, Resource, Weak,
        },
    },
    wayland::{Dispatch2, GlobalDispatch2},
};
use wayland_protocols_wlr::foreign_toplevel::v1::server::{
    zwlr_foreign_toplevel_handle_v1::{self as handle, ZwlrForeignToplevelHandleV1},
    zwlr_foreign_toplevel_manager_v1::{self as manager, ZwlrForeignToplevelManagerV1},
};

use crate::state::Kestrel;

const VERSION: u32 = 3;

/// What a panel last heard about a window.
#[derive(Clone, PartialEq, Default)]
struct Info {
    title: String,
    app_id: String,
    states: Vec<handle::State>,
}

struct Entry {
    info: Info,
    handles: Vec<ZwlrForeignToplevelHandleV1>,
}

#[derive(Default)]
pub struct ForeignToplevelState {
    managers: Vec<ZwlrForeignToplevelManagerV1>,
    entries: HashMap<ObjectId, Entry>,
}

pub struct ManagerGlobal;
pub struct ManagerData;
/// The window a handle refers to.
pub struct HandleData(Weak<WlSurface>);

impl ForeignToplevelState {
    pub fn new(dh: &DisplayHandle) -> ForeignToplevelState {
        dh.create_global::<Kestrel, ZwlrForeignToplevelManagerV1, _>(VERSION, ManagerGlobal);
        ForeignToplevelState::default()
    }
}

fn info_of(k: &Kestrel, surface: &WlSurface, minimized: bool) -> Info {
    let Some(i) = k.window_index(surface) else { return Info::default() };
    let w = &k.windows[i];
    let (title, app_id) = w.title_and_app_id();
    let mut states = Vec::new();
    if w.has_state(TState::Maximized) {
        states.push(handle::State::Maximized);
    }
    if minimized {
        states.push(handle::State::Minimized);
    }
    if w.has_state(TState::Activated) && !minimized {
        states.push(handle::State::Activated);
    }
    if w.has_state(TState::Fullscreen) {
        states.push(handle::State::Fullscreen);
    }
    Info { title, app_id, states }
}

fn send(h: &ZwlrForeignToplevelHandleV1, info: &Info, old: Option<&Info>) {
    if old.map(|o| o.title != info.title).unwrap_or(true) {
        h.title(info.title.clone());
    }
    if old.map(|o| o.app_id != info.app_id).unwrap_or(true) {
        h.app_id(info.app_id.clone());
    }
    let bytes: Vec<u8> = info.states.iter().flat_map(|s| (*s as u32).to_ne_bytes()).collect();
    h.state(bytes);
    h.done();
}

fn new_handle(dh: &DisplayHandle, m: &ZwlrForeignToplevelManagerV1, surface: &WlSurface, info: &Info) -> Option<ZwlrForeignToplevelHandleV1> {
    let client = m.client()?;
    let h = client.create_resource::<ZwlrForeignToplevelHandleV1, _, Kestrel>(dh, m.version(), HandleData(surface.downgrade())).ok()?;
    m.toplevel(&h);
    send(&h, info, None);
    Some(h)
}

impl Kestrel {
    pub fn refresh_foreign_toplevels(&mut self) {
        let current: Vec<(WlSurface, bool)> = self.windows.iter().filter(|w| w.mapped && !crate::xwayland::is_desktop_bg(w)).filter_map(|w| Some((w.wl_surface()?, w.minimized))).collect();
        let dh = self.dh.clone();
        // gone
        let alive: Vec<ObjectId> = current.iter().map(|(s, _)| s.id()).collect();
        let gone: Vec<ObjectId> = self.foreign.entries.keys().filter(|id| !alive.contains(id)).cloned().collect();
        for id in gone {
            if let Some(e) = self.foreign.entries.remove(&id) {
                for h in e.handles.iter().filter(|h| h.is_alive()) {
                    h.closed();
                }
            }
        }
        if self.foreign.managers.is_empty() && self.foreign.entries.is_empty() {
            return;
        }
        for (surface, minimized) in current {
            let info = info_of(self, &surface, minimized);
            match self.foreign.entries.get_mut(&surface.id()) {
                Some(e) if e.info == info => {}
                Some(e) => {
                    e.handles.retain(|h| h.is_alive());
                    for h in &e.handles {
                        send(h, &info, Some(&e.info));
                    }
                    e.info = info;
                }
                None => {
                    let handles = self.foreign.managers.iter().filter_map(|m| new_handle(&dh, m, &surface, &info)).collect();
                    self.foreign.entries.insert(surface.id(), Entry { info, handles });
                }
            }
        }
    }
}

impl GlobalDispatch2<ZwlrForeignToplevelManagerV1, Kestrel> for ManagerGlobal {
    fn bind(&self, state: &mut Kestrel, dh: &DisplayHandle, _client: &Client, resource: New<ZwlrForeignToplevelManagerV1>, data_init: &mut DataInit<'_, Kestrel>) {
        let m = data_init.init(resource, ManagerData);
        // tell the new manager about every window already listed
        let surfaces: Vec<(WlSurface, Info)> = state
            .foreign
            .entries
            .iter()
            .filter_map(|(id, e)| state.windows.iter().filter_map(|w| w.wl_surface()).find(|s| &s.id() == id).map(|s| (s, e.info.clone())))
            .collect();
        for (s, info) in surfaces {
            if let Some(h) = new_handle(dh, &m, &s, &info) {
                state.foreign.entries.get_mut(&s.id()).unwrap().handles.push(h);
            }
        }
        state.foreign.managers.push(m);
        // windows not listed yet are announced by the next refresh
        state.refresh_foreign_toplevels();
    }
}

impl Dispatch2<ZwlrForeignToplevelManagerV1, Kestrel> for ManagerData {
    fn request(&self, state: &mut Kestrel, _client: &Client, m: &ZwlrForeignToplevelManagerV1, request: manager::Request, _dh: &DisplayHandle, _data_init: &mut DataInit<'_, Kestrel>) {
        if let manager::Request::Stop = request {
            state.foreign.managers.retain(|x| x != m);
            m.finished();
        }
    }
    fn destroyed(&self, state: &mut Kestrel, _client: ClientId, m: &ZwlrForeignToplevelManagerV1) {
        state.foreign.managers.retain(|x| x != m);
    }
}

impl Dispatch2<ZwlrForeignToplevelHandleV1, Kestrel> for HandleData {
    fn request(&self, state: &mut Kestrel, _client: &Client, _h: &ZwlrForeignToplevelHandleV1, request: handle::Request, _dh: &DisplayHandle, _data_init: &mut DataInit<'_, Kestrel>) {
        let Ok(surface) = self.0.upgrade() else { return };
        match request {
            handle::Request::SetMaximized => state.set_maximized(&surface, true),
            handle::Request::UnsetMaximized => state.set_maximized(&surface, false),
            handle::Request::SetMinimized => state.set_minimized(&surface, true),
            handle::Request::UnsetMinimized => state.set_minimized(&surface, false),
            handle::Request::SetFullscreen { .. } => state.set_fullscreen(&surface, true),
            handle::Request::UnsetFullscreen => state.set_fullscreen(&surface, false),
            handle::Request::Activate { .. } => {
                if let Some(i) = state.window_index(&surface) {
                    state.windows[i].minimized = false;
                    let w = state.windows[i].workspace;
                    state.activate_workspace(w);
                    // in app windows (DeX) its Android window comes to the front: the task list of
                    // the desktop window (XFCE's panel, the Touch shell's Apps) picked it
                    state.app_window_to_front(i, "a task list picked it");
                }
                state.raise(&surface);
                state.focus(Some(&surface));
                state.mark_dirty();
            }
            handle::Request::Close => {
                if let Some(i) = state.window_index(&surface) {
                    state.windows[i].close();
                }
            }
            handle::Request::SetRectangle { .. } | handle::Request::Destroy => {}
            _ => {}
        }
    }
    fn destroyed(&self, state: &mut Kestrel, _client: ClientId, h: &ZwlrForeignToplevelHandleV1) {
        for e in state.foreign.entries.values_mut() {
            e.handles.retain(|x| x != h);
        }
    }
}
