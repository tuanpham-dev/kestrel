// Kestrel keyboard (without it the keyboard never appeared in GNOME). Apps inside GNOME Shell talk
// text-input to Mutter, not to Kestrel, so Kestrel cannot tell when one wants text. The Shell's
// input method says when an on-screen keyboard is wanted ("input-panel-state"); this tells the
// Kestrel app (kestrel-im tell in|out → /run/kestrel/to-host), which opens or closes Android's
// keyboard. What is typed there reaches GNOME (and the app) as key presses.
// Mutter 51 and newer (GNOME Shell run by --devkit) no longer says ON itself for text-input v3 apps:
// the app has to ask, and GTK does only for touch input, which the development kit's window does
// not pass on as touch. So a text cursor reported while an app has the text focus also counts as
// "wanted" (the Shell's input method sends the cursor location on focus and after each edit).
// Older Shells (Debian's) say ON themselves, and a mouse click into a field must open nothing
// there: the cursor rule is for Shell 51 and newer only. After the person dismisses Android's
// keyboard the extension is not told, so a pointer or touch press arms the rule again: the cursor
// location that follows in the same field opens the keyboard once more.
import Clutter from 'gi://Clutter';
import GLib from 'gi://GLib';
import Gio from 'gi://Gio';
import Meta from 'gi://Meta';
import St from 'gi://St';
import * as Config from 'resource:///org/gnome/shell/misc/config.js';
import * as Main from 'resource:///org/gnome/shell/ui/main.js';
import {isCaret} from './caret.js';

// the bundle's copy (every distribution), else the kestrel-session package's
const BUNDLED = '/opt/kestrel/tools/libexec/kestrel-im';
const TELL = GLib.file_test(BUNDLED, GLib.FileTest.IS_EXECUTABLE) ? BUNDLED : '/usr/libexec/kestrel/kestrel-im';

const MAJOR = parseInt(String(Config.PACKAGE_VERSION).split('.')[0], 10);
const CURSOR_RULE = MAJOR >= 51;

// Touch gestures: the window list, the menu/dialog state and the primary selection
// go to $XDG_RUNTIME_DIR/nested for Kestrel (one writer, rewritten atomically when the body changes):
//   v1 <CLOCK_MONOTONIC ms> <desktop logical width> <height>
//   pid <pid of the writer; the file is stale when it is gone>
//   w <x> <y> <width> <height> <x11|wayland> <app id>   (one per window, top first)
//   popup 0|1                                           (a menu, popup or dialog of the front app is open)
//   sel <stamp ms> <base64 of the selected text, at most 64 KiB>   (when there was a selection)
//   ack <seq>                                           (the last command of the file below that was applied)
// Kestrel's Copy and Paste into the desktop: $XDG_RUNTIME_DIR/nested-cmd holds one line
// "v1 <seq> <c|cp> <base64 text>": the text goes to the clipboard, and for cp the primary selection too.
// The file is deleted when the extension is disabled and when it starts. Off unless the environment
// has KESTREL_NESTED_HELPER=1 (kestrel-gnome's per-distribution table).
const NESTED = GLib.build_filenamev([GLib.getenv('XDG_RUNTIME_DIR') || GLib.get_user_runtime_dir(), 'nested']);
const POPUPISH = ['POPUP_MENU', 'DROPDOWN_MENU', 'COMBO', 'MENU', 'DIALOG', 'MODAL_DIALOG']
    .map(n => Meta.WindowType[n]).filter(t => t !== undefined);
const SKIPPED = ['DESKTOP', 'TOOLTIP', 'NOTIFICATION', 'DND', 'OVERRIDE_OTHER', 'SPLASHSCREEN']
    .map(n => Meta.WindowType[n]).filter(t => t !== undefined);
const THROTTLE_MS = 35; // a window drag sends one change per frame; at most ~28 writes a second
const NESTED_CMD = NESTED + '-cmd';
const SEL_MAX = 65536;
const CMD_MAX = 400000;

function ownPid() {
    try {
        const [, bytes] = GLib.file_get_contents('/proc/self/stat');
        return parseInt(new TextDecoder().decode(bytes), 10) || 0;
    } catch (e) {
        return 0;
    }
}

// the first `max` bytes of the text as UTF-8, cut at a character boundary
function clipUtf8(text, max) {
    const bytes = new TextEncoder().encode(text ?? '');
    if (bytes.length <= max) return bytes;
    let cut = max;
    while (cut > 0 && (bytes[cut] & 0xC0) === 0x80) cut--;
    return bytes.slice(0, cut);
}

class NestedReport {
    constructor() {
        this._wins = new Map(); // Meta.Window -> signal ids
        this._timer = 0;
        this._dead = false;
        this._sel = null;
        this._stamp = 0;
        this._ids = [];
        this._selection = null;
        this._selId = 0;
        this._last = null;
        this._lm = null;
        this._lmId = 0;
        this._pid = ownPid();
        this._ack = null;
        this._cmdMon = null;
        this._cmdId = 0;
        try {
            try { Gio.File.new_for_path(NESTED).delete(null); } catch (e) { /* not there */ }
            const d = global.display;
            // GNOME opens the Overview once at login. Nobody asked for it, and while it is open the
            // modal grab makes `popup` read 1 under a window that has no menu (Text Editor on
            // Ubuntu). Close that first one when startup is done; later ones are the person's.
            const lm = Main.layoutManager;
            if (lm._startingUp) {
                const id = lm.connect('startup-complete', () => {
                    lm.disconnect(id);
                    this._lmId = 0;
                    if (!this._dead && Main.overview.visible) Main.overview.hide();
                    this._soon();
                });
                this._lmId = id;
                this._lm = lm;
            }
            // pushed one by one: a throw in the middle leaves the earlier ones for destroy()
            this._ids.push(d.connect('window-created', (_d, w) => { this._watch(w); this._soon(); }));
            this._ids.push(d.connect('restacked', () => this._soon()));
            this._ids.push(d.connect('notify::focus-window', () => this._soon()));
            for (const a of global.get_window_actors()) this._watch(a.meta_window);
            try {
                this._selection = d.get_selection();
                this._selId = this._selection.connect('owner-changed', (_s, type) => {
                    if (type === Meta.SelectionType.SELECTION_PRIMARY) this._readSelection();
                });
            } catch (e) {
                console.warn(`kestrel-keyboard: no selection watch: ${e.message}`);
            }
            try { Gio.File.new_for_path(NESTED_CMD).delete(null); } catch (e) { /* not there */ }
            try {
                this._cmdMon = Gio.File.new_for_path(NESTED_CMD).monitor_file(Gio.FileMonitorFlags.NONE, null);
                this._cmdId = this._cmdMon.connect('changed', (_m, _f, _o, ev) => {
                    if (ev !== Gio.FileMonitorEvent.DELETED) this._command();
                });
            } catch (e) {
                console.warn(`kestrel-keyboard: no command watch: ${e.message}`);
            }
            this._soon();
        } catch (e) {
            this.destroy(); // nothing stays connected when the constructor throws
            throw e;
        }
    }

    destroy() {
        this._dead = true;
        try {
            for (const id of this._ids) global.display.disconnect(id);
        } catch (e) { /* display gone */ }
        this._ids = [];
        try { if (this._lmId) this._lm.disconnect(this._lmId); } catch (e) { /* done or gone */ }
        this._lmId = 0;
        for (const [w, ids] of this._wins) for (const id of ids) { try { w.disconnect(id); } catch (e) { /* window gone */ } }
        this._wins.clear();
        try { if (this._cmdId) this._cmdMon.disconnect(this._cmdId); this._cmdMon?.cancel(); } catch (e) { /* gone */ }
        this._cmdId = 0;
        this._cmdMon = null;
        try { if (this._selId) this._selection.disconnect(this._selId); } catch (e) { /* gone */ }
        this._selId = 0;
        if (this._timer) { try { GLib.source_remove(this._timer); } catch (e) { /* fired */ } }
        this._timer = 0;
        try { Gio.File.new_for_path(NESTED).delete(null); } catch (e) { /* not there */ }
    }

    _watch(w) {
        if (this._dead || !w || this._wins.has(w)) return;
        const ids = [
            w.connect('position-changed', () => this._soon()),
            w.connect('size-changed', () => this._soon()),
            w.connect('notify::minimized', () => this._soon()),
            w.connect('unmanaged', () => { this._wins.delete(w); this._soon(); }),
        ];
        this._wins.set(w, ids);
    }

    // one write per burst of changes (a window drag sends one per frame): trailing, every 35 ms at most
    _soon() {
        if (this._dead || this._timer) return;
        this._timer = GLib.timeout_add(GLib.PRIORITY_HIGH, THROTTLE_MS, () => {
            this._timer = 0;
            if (!this._dead) this._write();
            return GLib.SOURCE_REMOVE;
        });
    }

    // a text command from Kestrel: clipboard (and primary selection), then the acknowledgement
    _command() {
        if (this._dead) return;
        try {
            const f = Gio.File.new_for_path(NESTED_CMD);
            const info = f.query_info('standard::type,standard::size', Gio.FileQueryInfoFlags.NOFOLLOW_SYMLINKS, null);
            if (info.get_file_type() !== Gio.FileType.REGULAR || info.get_size() > CMD_MAX) return;
            const [, bytes] = f.load_contents(null);
            const parts = new TextDecoder().decode(bytes).trim().split(' ');
            if (parts.length !== 4 || parts[0] !== 'v1' || !/^[0-9]+$/.test(parts[1]) || !['c', 'cp'].includes(parts[2])) return;
            if (parts[1] === this._ack) return;
            const text = new TextDecoder().decode(GLib.base64_decode(parts[3]));
            const cb = St.Clipboard.get_default();
            cb.set_text(St.ClipboardType.CLIPBOARD, text);
            if (parts[2] === 'cp') cb.set_text(St.ClipboardType.PRIMARY, text);
            this._ack = parts[1];
            this._write();
        } catch (e) {
            console.warn(`kestrel-keyboard: command: ${e.message}`);
        }
    }

    _readSelection() {
        try {
            St.Clipboard.get_default().get_text(St.ClipboardType.PRIMARY, (_c, text) => {
                if (this._dead) return;
                this._sel = GLib.base64_encode(clipUtf8(text, SEL_MAX));
                this._stamp = Math.floor(GLib.get_monotonic_time() / 1000);
                this._write();
            });
        } catch (e) {
            console.warn(`kestrel-keyboard: selection: ${e.message}`);
        }
    }

    _write() {
        if (this._dead) return;
        try {
            const wins = [];
            const actors = global.get_window_actors(); // bottom to top
            for (let i = actors.length - 1; i >= 0; i--) {
                const w = actors[i].meta_window;
                if (!w || w.minimized || SKIPPED.includes(w.get_window_type())) continue;
                wins.push(w);
            }
            let front = global.display.focus_window;
            if (!front || !wins.includes(front)) front = wins.find(w => w.get_window_type() === Meta.WindowType.NORMAL) ?? null;
            let popup = 0;
            if (front) {
                const same = w => {
                    for (let t = w, n = 0; t && n < 8; t = t.get_transient_for(), n++) if (t === front) return true;
                    return w.get_pid() === front.get_pid() && w.get_pid() > 0;
                };
                if (POPUPISH.includes(front.get_window_type())) popup = 1;
                for (const w of wins) if (w !== front && POPUPISH.includes(w.get_window_type()) && same(w)) popup = 1;
            }
            // the Shell's own menus (panel menus, the app grid) hold a modal grab
            if (Main.modalCount > 0) popup = 1;
            const body = [`pid ${this._pid}`];
            for (const w of wins) {
                const r = w.get_frame_rect();
                const kind = w.get_client_type() === Meta.WindowClientType.X11 ? 'x11' : 'wayland';
                const id = (w.get_gtk_application_id() || w.get_wm_class() || '?').replace(/\s/g, '_');
                body.push(`w ${r.x} ${r.y} ${r.width} ${r.height} ${kind} ${id}`);
            }
            body.push(`popup ${popup}`);
            if (this._sel !== null) body.push(`sel ${this._stamp} ${this._sel}`);
            if (this._ack !== null) body.push(`ack ${this._ack}`);
            const text = body.join('\n') + '\n';
            if (text === this._last) return; // nothing but the stamp would differ
            this._last = text;
            const size = global.stage.width > 0 && global.stage.height > 0 ? ` ${Math.round(global.stage.width)} ${Math.round(global.stage.height)}` : '';
            const out = new TextEncoder().encode(`v1 ${Math.floor(GLib.get_monotonic_time() / 1000)}${size}\n${text}`);
            // tmp + rename, no fsync (the file is on a tmpfs and is rewritten all the time)
            const tmp = Gio.File.new_for_path(NESTED + '.tmp');
            const s = tmp.create(Gio.FileCreateFlags.REPLACE_DESTINATION, null);
            try { s.write_all(out, null); } finally { s.close(null); }
            tmp.move(Gio.File.new_for_path(NESTED), Gio.FileCopyFlags.OVERWRITE, null, null);
        } catch (e) {
            this._last = null;
            console.warn(`kestrel-keyboard: nested report: ${e.message}`);
        }
    }
}

export default class KestrelKeyboard {
    enable() {
        this._shown = false;
        // only where kestrel-gnome switched it on for this distribution and kind
        if (GLib.getenv('KESTREL_NESTED_HELPER') === '1') {
            try { this._nested = new NestedReport(); } catch (e) { console.warn(`kestrel-keyboard: nested report off: ${e.message}`); }
        }
        this._id = Main.inputMethod.connect('input-panel-state', (_im, state) => {
            if (state === Clutter.InputPanelState.ON) this._tell(true);
            else if (state === Clutter.InputPanelState.OFF) this._tell(false);
            // TOGGLE (a tap on a Shell entry): shown, since whether Android's keyboard is still
            // up is not known here (the user may have closed it)
            else this._tell(true);
        });
        this._cursorId = Main.inputMethod.connect('cursor-location-changed', (_im, rect) => {
            // (an empty rectangle is no caret: Wine reports one for every window that takes the keyboard)
            if (CURSOR_RULE && !this._shown && Main.inputMethod.currentFocus && isCaret(rect)) this._tell(true);
            if (this._shown) this._spot(rect);
        });
        // The Overview puts a transparent cover over everything while it animates and swallows every press: a tap on
        // a dock or Overview item as it opens was dropped, and the second one worked. The cover is the shell's own
        // guard against a click on a half-moved item; a tap on a touchscreen is not that aimed, so it stays out of the way.
        const cover = Main.overview?._coverPane;
        if (cover) { this._cover = cover; this._coverReactive = cover.reactive; cover.reactive = false; }
        if (!CURSOR_RULE) return;
        this._pressId = global.stage.connect('captured-event', (_stage, event) => {
            const t = event.type();
            if (t === Clutter.EventType.BUTTON_PRESS || t === Clutter.EventType.TOUCH_BEGIN) this._shown = false;
            return Clutter.EVENT_PROPAGATE;
        });
    }

    disable() {
        if (this._cover) this._cover.reactive = this._coverReactive;
        this._cover = null;
        Main.inputMethod.disconnect(this._id);
        if (this._cursorId) Main.inputMethod.disconnect(this._cursorId);
        if (this._pressId) global.stage.disconnect(this._pressId);
        this._cursorId = this._pressId = 0;
        if (this._spotTimer) GLib.source_remove(this._spotTimer);
        this._spotTimer = 0;
        if (this._shown) this._tell(false);
        // last, and guarded: a failure in it must not leave the rest of disable() undone
        try { this._nested?.destroy(); } catch (e) { console.warn(`kestrel-keyboard: nested report: ${e.message}`); }
        this._nested = null;
    }

    // Where the text cursor is (stage coordinates: the nested desktop's logical pixels): Kestrel
    // slides its picture up when the cursor would be under Android's keyboard. Sent once things
    // settle (a spawn per cursor move would be one per key); the bottom edge is what matters.
    _spot(rect) {
        if (!rect || !Main.inputMethod.currentFocus) return;
        // a Graphene.Rect (origin and size), or a plain rectangle on older Shells
        const o = rect.origin ?? rect, z = rect.size ?? rect;
        const x = Math.round(o.x), y = Math.round(o.y + (z.height ?? 0) - 4);
        if (!Number.isFinite(x) || !Number.isFinite(y)) return;
        if (this._spotTimer) GLib.source_remove(this._spotTimer);
        this._spotTimer = GLib.timeout_add(GLib.PRIORITY_DEFAULT, 40, () => {
            this._spotTimer = 0;
            try {
                GLib.spawn_async(null, [TELL, 'tell', 'spot', String(x), String(y)], null, GLib.SpawnFlags.DEFAULT, null);
            } catch (e) {
                console.warn(`kestrel-keyboard: ${e.message}`);
            }
            return GLib.SOURCE_REMOVE;
        });
    }

    _tell(on) {
        this._shown = on;
        try {
            GLib.spawn_async(null, [TELL, 'tell', on ? 'in' : 'out'], null, GLib.SpawnFlags.DEFAULT, null);
        } catch (e) {
            console.warn(`kestrel-keyboard: ${e.message}`);
        }
    }
}
