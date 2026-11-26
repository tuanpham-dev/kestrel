// Kestrel helper. Runs inside KWin and sends the window list and the
// menu/dialog state to kestrel-nested-recv over D-Bus (KWin scripts cannot write files); the
// receiver writes $XDG_RUNTIME_DIR/nested. One message per change, in one string:
//   "<popup 0|1> <desktop width> <height> [<caret x> <caret y>]|<window>|<window>|..." top window first (the size is the
//   desktop's logical one, which the app needs when KWin's scale is not Kestrel's; the caret is where
//   KWin put the overlay input panel of kestrel-im: the left and bottom of the focused field's text
//   cursor, in the same pixels), each window
//   "<x> <y> <width> <height> <pid> <app id with spaces as _>" (the receiver turns the pid into x11|wayland)
// Written for KWin 6.3 (Debian) and 6.8 (Fedora); properties that a version lacks read as
// undefined and count as false.
var SERVICE = "app.kestrel.Nested", PATH = "/", IFACE = "app.kestrel.Nested";
var last = "";
var watched = {};

function isPopupish(w) {
    return !!(w.popupWindow || w.menu || w.dropdownMenu || w.popupMenu || w.comboBox);
}
function isDialogish(w) {
    return !!(w.dialog || w.modal);
}
function skip(w) {
    // not real windows for touch: the desktop background, tooltips, notifications, OSDs, DnD icons
    return !w || w.deleted || w.minimized || w.desktopWindow || w.tooltip || w.notification ||
        w.criticalNotification || w.onScreenDisplay || w.dndIcon || w.splash;
}
function pidOf(w) {
    // KWin 6.3 and 6.8 give scripts no X11-or-Wayland property (no waylandSurface, xwayland or
    // windowId), so the receiver tells them apart by the process id (Xwayland's client list)
    return w.pid > 0 ? w.pid : 0;
}
function appId(w) {
    var id = w.desktopFileName || w.resourceClass || w.resourceName || "?";
    return String(id).replace(/[\s|]/g, "_");
}
function sameApp(a, b) {
    var t = a;
    for (var i = 0; t && i < 8; i++, t = t.transientFor) if (t === b) return true;
    return a.pid === b.pid && a.pid > 0;
}

function report() {
    try { report1(); } catch (e) { callDBus(SERVICE, PATH, IFACE, "Log", String(e) + " @" + e.lineNumber); }
}

function report1() {
    var order = workspace.stackingOrder;       // bottom to top
    var wins = [];
    var spot = "";
    for (var i = order.length - 1; i >= 0; i--) {
        var w = order[i];
        if (w && w.inputMethod && !w.deleted) {
            // kestrel-im's overlay panel: KWin keeps it below the text cursor (not a window for touch)
            watch(w);
            if (!w.hidden) {
                var pg = w.frameGeometry;
                spot = " " + Math.round(pg.x) + " " + Math.round(pg.y);
            }
            continue;
        }
        if (skip(w)) continue;
        watch(w);
        wins.push(w);
    }
    // the front app: the active window, else the topmost ordinary one
    var front = workspace.activeWindow;
    if (!front || skip(front)) {
        front = null;
        for (var j = 0; j < wins.length; j++) if (wins[j].normalWindow) { front = wins[j]; break; }
    }
    var popup = 0;
    if (front) {
        for (var k = 0; k < wins.length; k++) {
            var p = wins[k];
            if (p === front) continue;
            if ((isPopupish(p) || isDialogish(p)) && sameApp(p, front)) { popup = 1; break; }
        }
        if (isDialogish(front) || isPopupish(front)) popup = 1;
    }
    var size = "";
    try {
        var vs = workspace.virtualScreenSize;
        if (vs && vs.width > 0 && vs.height > 0) size = " " + Math.round(vs.width) + " " + Math.round(vs.height);
    } catch (e) { /* no size: the app takes the desktop's pixels as Kestrel's */ }
    var parts = [String(popup) + size + (size ? spot : "")];
    for (var n = 0; n < wins.length; n++) {
        var g = wins[n].frameGeometry;
        parts.push(Math.round(g.x) + " " + Math.round(g.y) + " " + Math.round(g.width) + " " + Math.round(g.height) +
            " " + pidOf(wins[n]) + " " + appId(wins[n]));
    }
    var msg = parts.join("|");
    if (msg === last) return;
    last = msg;
    callDBus(SERVICE, PATH, IFACE, "Update", msg, String(Date.now())); // the clock lets the receiver measure the delay
}

function watch(w) {
    var key = w.internalId ? String(w.internalId) : null;
    if (!key || watched[key]) return;
    watched[key] = true;
    w.frameGeometryChanged.connect(report);
    if (w.minimizedChanged) w.minimizedChanged.connect(report);
    if (w.transientChanged) w.transientChanged.connect(report);
    if (w.closed) w.closed.connect(function () { delete watched[key]; report(); });
}

workspace.windowAdded.connect(function (w) { watch(w); report(); });
workspace.windowRemoved.connect(report);
workspace.windowActivated.connect(report);
if (workspace.stackingOrderChanged) workspace.stackingOrderChanged.connect(report);
report();
