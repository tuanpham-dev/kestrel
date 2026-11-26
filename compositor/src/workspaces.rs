//! Workspaces: four by default, one active; windows belong to one each.
//! Panels (XFCE's workspace switcher through libxfce4windowing) list and switch them with
//! `ext-workspace-v1`; Ctrl+Alt+Left/Right switch from the keyboard.
//!
//! Requests from panels are collected and applied on `commit`, as the protocol requires; every
//! change is announced to every bound manager followed by `done`.

use smithay::reexports::{
    wayland_protocols::ext::workspace::v1::server::{
        ext_workspace_group_handle_v1::{self as group, ExtWorkspaceGroupHandleV1},
        ext_workspace_handle_v1::{self as ws, ExtWorkspaceHandleV1},
        ext_workspace_manager_v1::{self as manager, ExtWorkspaceManagerV1},
    },
    wayland_server::{backend::ClientId, Client, DataInit, DisplayHandle, New, Resource},
};
use smithay::wayland::{Dispatch2, GlobalDispatch2};

use crate::state::Kestrel;

pub const DEFAULT_COUNT: usize = 4;

struct Bound {
    manager: ExtWorkspaceManagerV1,
    group: ExtWorkspaceGroupHandleV1,
    /// One handle per workspace, same order as `Workspaces::names`.
    handles: Vec<ExtWorkspaceHandleV1>,
}

pub struct Workspaces {
    pub names: Vec<String>,
    pub active: usize,
    bound: Vec<Bound>,
    /// Requested by a panel, applied on its commit.
    pending_activate: Option<usize>,
}

pub struct ManagerGlobal;
pub struct ManagerData;
pub struct GroupData;
/// The workspace index a handle stands for.
pub struct HandleData(pub usize);

impl Workspaces {
    pub fn new(dh: &DisplayHandle) -> Workspaces {
        dh.create_global::<Kestrel, ExtWorkspaceManagerV1, _>(1, ManagerGlobal);
        Workspaces { names: (1..=DEFAULT_COUNT).map(|i| i.to_string()).collect(), active: 0, bound: Vec::new(), pending_activate: None }
    }

    fn state_bits(&self, i: usize) -> ws::State {
        if i == self.active { ws::State::Active } else { ws::State::empty() }
    }

    /// Tells every panel which workspace is active.
    fn announce(&mut self) {
        self.bound.retain(|b| b.manager.is_alive());
        for b in &self.bound {
            for (i, h) in b.handles.iter().enumerate() {
                h.state(if i == self.active { ws::State::Active } else { ws::State::empty() });
            }
            b.manager.done();
        }
    }
}

impl Kestrel {
    /// Shows workspace `i`: its windows appear, the others' hide, focus goes to its top window.
    pub fn activate_workspace(&mut self, i: usize) {
        // per-app windows are Android windows: Linux workspaces do not hide them
        if self.per_app || i >= self.workspaces.names.len() || i == self.workspaces.active {
            return;
        }
        self.workspaces.active = i;
        self.dismiss_popups();
        let top = self.windows.iter().rev().find(|w| w.mapped && !w.minimized && w.workspace == i).and_then(|w| w.wl_surface());
        self.focus(top.as_ref());
        self.workspaces.announce();
        self.mark_dirty();
    }

    pub fn workspace_relative(&mut self, delta: i32) {
        let n = self.workspaces.names.len() as i32;
        let next = (self.workspaces.active as i32 + delta).rem_euclid(n) as usize;
        self.activate_workspace(next);
    }
}

impl GlobalDispatch2<ExtWorkspaceManagerV1, Kestrel> for ManagerGlobal {
    fn bind(&self, state: &mut Kestrel, dh: &DisplayHandle, client: &Client, resource: New<ExtWorkspaceManagerV1>, data_init: &mut DataInit<'_, Kestrel>) {
        let m = data_init.init(resource, ManagerData);
        let Ok(g) = client.create_resource::<ExtWorkspaceGroupHandleV1, _, Kestrel>(dh, m.version(), GroupData) else { return };
        m.workspace_group(&g);
        g.capabilities(group::GroupCapabilities::empty());
        for o in state.output.client_outputs(client) {
            g.output_enter(&o);
        }
        let mut handles = Vec::new();
        for (i, name) in state.workspaces.names.iter().enumerate() {
            let Ok(h) = client.create_resource::<ExtWorkspaceHandleV1, _, Kestrel>(dh, m.version(), HandleData(i)) else { continue };
            m.workspace(&h);
            h.id(format!("kestrel-{}", i + 1));
            h.name(name.clone());
            h.coordinates((i as u32).to_ne_bytes().to_vec());
            h.state(state.workspaces.state_bits(i));
            h.capabilities(ws::WorkspaceCapabilities::Activate);
            g.workspace_enter(&h);
            handles.push(h);
        }
        m.done();
        state.workspaces.bound.push(Bound { manager: m, group: g, handles });
    }
}

impl Dispatch2<ExtWorkspaceManagerV1, Kestrel> for ManagerData {
    fn request(&self, state: &mut Kestrel, _c: &Client, m: &ExtWorkspaceManagerV1, request: manager::Request, _dh: &DisplayHandle, _d: &mut DataInit<'_, Kestrel>) {
        match request {
            manager::Request::Commit => {
                if let Some(i) = state.workspaces.pending_activate.take() {
                    state.activate_workspace(i);
                }
            }
            manager::Request::Stop => {
                if let Some(b) = state.workspaces.bound.iter().find(|b| &b.manager == m) {
                    for h in &b.handles {
                        h.removed();
                    }
                    b.group.removed();
                }
                state.workspaces.bound.retain(|b| &b.manager != m);
                m.finished();
            }
            _ => {}
        }
    }
    fn destroyed(&self, state: &mut Kestrel, _c: ClientId, m: &ExtWorkspaceManagerV1) {
        state.workspaces.bound.retain(|b| &b.manager != m);
    }
}

impl Dispatch2<ExtWorkspaceGroupHandleV1, Kestrel> for GroupData {
    // creating workspaces from panels is not offered (no create capability)
    fn request(&self, _s: &mut Kestrel, _c: &Client, _g: &ExtWorkspaceGroupHandleV1, _r: group::Request, _dh: &DisplayHandle, _d: &mut DataInit<'_, Kestrel>) {}
}

impl Dispatch2<ExtWorkspaceHandleV1, Kestrel> for HandleData {
    fn request(&self, state: &mut Kestrel, _c: &Client, _h: &ExtWorkspaceHandleV1, request: ws::Request, _dh: &DisplayHandle, _d: &mut DataInit<'_, Kestrel>) {
        if let ws::Request::Activate = request {
            state.workspaces.pending_activate = Some(self.0);
        }
    }
}
