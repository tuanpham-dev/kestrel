# The step runner of the Install apps window's tests (tools/test-install-apps-window.sh). Loaded by
# guest/apps/kestrel-install-apps only with --script in test mode; the production file has no test steps.
#
# A scenario's lines that start with @ are steps; each is retried for a few seconds until it holds. Steps that wait for the
# outside world (real pointer and key input from xdotool, tests/fixtures/install-apps/helpers/):
#   write-point ID [button]   write the centre of the row ID (or of its button), in window coordinates, to $KESTREL_INSTALL_APPS_SYNC/point
#   mark NAME        create $KESTREL_INSTALL_APPS_SYNC/NAME for a helper to see
#   wait-sync NAME   wait for $KESTREL_INSTALL_APPS_SYNC/NAME, made by a helper
import os
import sys


def read_script(path):
    """The steps of a scenario file: the lines that start with @ (the others are the stub's)."""
    steps = []
    with open(path, encoding="utf-8") as fh:
        for n, line in enumerate(fh, 1):
            line = line.rstrip("\n")
            if line.startswith("@"):
                steps.append((n, line[1:].strip()))
    return steps


def build(Gtk, GLib, Graphene, walk, to_int):
    class Runner:
        """--script: steps on the main loop (test mode). A failing step prints it and ends the run with status 1."""
        POLL_MS = 50
        EXPECT_S = 5

        def __init__(self, app, steps):
            self.app = app
            self.steps = steps
            self.i = 0
            self.started = None
            self.slept = None

        def start(self):
            GLib.timeout_add(self.POLL_MS, self.tick)

        def stop(self, n, text, msg):
            print("FAIL step line %d (%s): %s" % (n, text, msg), file=sys.stderr)
            self.app.finish(1)
            return False

        def tick(self):
            app = self.app
            if self.i >= len(self.steps):
                app.finish(0)
                return False
            n, text = self.steps[self.i]
            cmd, _, rest = text.partition(" ")
            rest = rest.strip()
            now = GLib.get_monotonic_time()
            if self.started is None:
                self.started = now
            waited = (now - self.started) / 1e6
            ok, why = self.try_step(cmd, rest, now)
            if ok:
                self.i += 1
                self.started = None
                self.slept = None
                return True
            if why.startswith("!") or waited > (20 if cmd in ("wait-idle", "wait-sync") else to_int(rest) / 1000.0 + 5 if cmd == "sleep" else self.EXPECT_S):
                return self.stop(n, text, why.lstrip("!"))
            return True

        def top_window(self):
            d = self.app.dialogs
            return d[-1] if d else self.app.win

        def buttons(self, root):
            return [w for w in walk(root) if isinstance(w, (Gtk.Button, Gtk.CheckButton)) and w.get_mapped()]

        def try_step(self, cmd, rest, now):
            """(done, why not). A reason starting with ! is final; any other is retried until the step's time is up."""
            app, model, win = self.app, self.app.model, self.app.win
            q = rest.strip('"')
            if cmd == "wait-idle":
                quiet = to_int(rest, 400) * 1000
                if app.watch_seen and model.loaded and now - app.last_activity >= quiet:
                    return True, ""
                return False, "not idle (watch %s, list %s)" % (app.watch_seen, model.loaded)
            if cmd == "sleep":
                if self.slept is None:
                    self.slept = now
                return (now - self.slept >= to_int(rest, 100) * 1000), "sleeping"
            if cmd == "expect-row":
                rid, _, want = rest.partition(" ")
                rows = [r for r in model.rows(True) if r.id == rid]
                if rows and rows[0].state == want.strip():
                    return True, ""
                return False, "row %s is %s, want %s" % (rid, rows[0].state if rows else "missing", want.strip())
            if cmd == "expect-button":  # ID LABEL ("" for none; "!LABEL" for a label that is insensitive)
                rid, _, want = rest.partition(" ")
                w = win.rw.get(rid)
                want = want.strip().strip('"')
                dis = want.startswith("!")
                want = want.lstrip("!")
                shown = w.button.get_label() if (w and w.button.get_visible()) else ""
                if shown == want and (not dis or not w.button.get_sensitive()) and (dis or shown == "" or w.button.get_sensitive()):
                    return True, ""
                return False, "button of %s is %r%s, want %r%s" % (rid, shown, "" if not w or w.button.get_sensitive() else " (insensitive)", want, " (insensitive)" if dis else "")
            if cmd == "expect-extra":  # ID TEXT
                rid, _, want = rest.partition(" ")
                w = win.rw.get(rid)
                shown = ""
                if w:
                    shown = w.extra.get_text() if w.extra.get_visible() else (w.failtext.get_text() if w.fail.get_visible() else (w.status.get_text() if w.status.get_visible() else ""))
                return (True, "") if shown == want.strip().strip('"') else (False, "extra line of %s is %r, want %r" % (rid, shown, want))
            if cmd == "expect-rows":  # ID,ID: the rows shown, in order
                return (True, "") if win.order == [x for x in rest.split(",") if x] else (False, "rows shown: %s" % ",".join(win.order))
            if cmd == "expect-top":
                shown = win.top.get_text() if win.top.get_visible() else ""
                return (True, "") if shown == q else (False, "top line is %r, want %r" % (shown, q))
            if cmd == "expect-message":
                shown = win.msg.get_text() if win.msgbox.get_visible() else ""
                return (True, "") if shown == q else (False, "message is %r, want %r" % (shown, q))
            if cmd == "expect-note":  # the line under the chips
                shown = win.select_note.get_text() if win.select_note.get_visible() else ""
                return (True, "") if shown == q else (False, "select note is %r, want %r" % (shown, q))
            if cmd == "expect-bar":
                shown = win.bar_label()
                return (True, "") if shown == q else (False, "bar is %r, want %r" % (shown, q))
            if cmd == "expect-bar-button":  # "!" at the start: insensitive
                dis = q.startswith("!")
                shown = win.bar_button.get_label() if win.bar_button.get_visible() else ""
                ok = shown == q.lstrip("!") and win.bar_button.get_sensitive() != dis
                return (True, "") if ok else (False, "bar button is %r (sensitive %s), want %r" % (shown, win.bar_button.get_sensitive(), q))
            if cmd == "expect-bar-note":
                shown = win.bar_note.get_text() if win.bar_prog.get_visible() and win.bar_note.get_visible() else ""
                return (True, "") if shown == q else (False, "bar note is %r, want %r" % (shown, q))
            if cmd == "expect-selected":  # ID,ID in the list's order
                return (True, "") if ",".join(model.selection()) == rest else (False, "ticked: %s" % ",".join(model.selection()))
            if cmd == "expect-select":  # enabled | disabled: the Select button
                return (True, "") if win.select_btn.get_sensitive() == (rest == "enabled") else (False, "Select is %s" % ("enabled" if win.select_btn.get_sensitive() else "disabled"))
            if cmd == "expect-scrollable":  # the list scrolls (its chips, top line and bar are outside the scroller)
                adj = win.scroll.get_vadjustment()
                return (True, "") if adj.get_upper() > adj.get_page_size() + 1 else (False, "the list does not scroll (%s of %s)" % (adj.get_page_size(), adj.get_upper()))
            if cmd == "scroll-to-end":
                adj = win.scroll.get_vadjustment()
                adj.set_value(adj.get_upper())
                return True, ""
            if cmd == "expect-select-mode":
                return (True, "") if str(model.selecting).lower() == rest else (False, "select mode is %s" % model.selecting)
            if cmd == "expect-dialog":
                d = app.dialogs
                if d and q in d[-1].text():
                    return True, ""
                return False, "dialog is %r, want it to contain %r" % (d[-1].text() if d else None, q)
            if cmd == "expect-dialog-button":  # LABEL or !LABEL (insensitive)
                d = app.dialogs
                lab = q.lstrip("!")
                b = d[-1].buttons.get(lab) if d else None
                if b is not None and b.get_sensitive() != q.startswith("!"):
                    return True, ""
                return False, "dialog button %r is %s" % (lab, "missing" if b is None else ("sensitive" if b.get_sensitive() else "insensitive"))
            if cmd == "expect-no-dialog":
                return (True, "") if not app.dialogs else (False, "a dialog is open: %r" % app.dialogs[-1].text())
            if cmd == "expect-focus":
                f = self.top_window().get_focus()
                return (True, "") if f is not None and f.get_name() == q else (False, "focus is on %r, want %r" % (f.get_name() if f else None, q))
            if cmd == "expect-a11y":  # ID LABEL: the row's button has this accessible label
                rid, _, want = rest.partition(" ")
                w = win.rw.get(rid)
                want = want.strip().strip('"')
                have = getattr(w.button, "_a11y_label", None) if w else None
                if have == want and Gtk.test_accessible_has_property(w.button, Gtk.AccessibleProperty.LABEL):
                    return True, ""
                return False, "accessible label of %s is %r, want %r" % (rid, have, want)
            if cmd == "expect-a11y-widget":  # NAME LABEL: any named widget of the window or the open dialog
                name, _, want = rest.partition(" ")
                want = want.strip().strip('"')
                for w in walk(self.top_window()):
                    if w.get_name() == name:
                        have = getattr(w, "_a11y_label", None)
                        if have == want and Gtk.test_accessible_has_property(w, Gtk.AccessibleProperty.LABEL):
                            return True, ""
                        return False, "accessible label of %s is %r, want %r" % (name, have, want)
                return False, "no widget named %s" % name
            if cmd == "expect-min-height":
                least = to_int(rest, 36)

                def floor(w):
                    """The least height of W: the title bar's window buttons 30 px, the category chips 28 px (both smaller on
                    purpose), every other control the given height."""
                    p = w.get_parent()
                    if p is not None and type(p).__name__ == "WindowControls":
                        return min(least, 30)
                    return min(least, 28) if w.get_name().startswith("chip-") else least
                small = [(w.get_name() or type(w).__name__, h) for r in [win] + app.dialogs for w in self.buttons(r)
                         for h in [round(w.compute_bounds(w)[1].get_height())]
                         if h < floor(w)]  # the whole widget: get_height() leaves out the theme's margin
                return (True, "") if not small else (False, "controls under %d px: %s" % (least, small[:5]))
            if cmd == "expect-design-sizes":  # the windows' sizes: title bar 34, its window buttons 40 x 30, chips 28, buttons 36
                def size(w):
                    b = w.compute_bounds(w)[1]
                    return round(b.get_width()), round(b.get_height())
                wrong = []
                for r in [win] + app.dialogs:
                    for w in walk(r):
                        kind = type(w).__name__
                        if not w.get_mapped():
                            continue
                        if kind == "HeaderBar" and size(w)[1] != 34:
                            wrong.append(("title bar", size(w)))
                        elif isinstance(w, Gtk.Button) and type(w.get_parent()).__name__ == "WindowControls":
                            if size(w) != (40, 30):
                                wrong.append(("window button", size(w)))
                        elif isinstance(w, Gtk.Button) and w.get_name().startswith("chip-"):
                            if size(w)[1] != 28:
                                wrong.append((w.get_name(), size(w)))
                        elif isinstance(w, Gtk.Button) and size(w)[1] != 36:
                            wrong.append((w.get_name() or kind, size(w)))
                return (True, "") if not wrong else (False, "sizes: %s" % wrong[:6])
            if cmd == "expect-narrow":
                return (True, "") if str(win.narrow).lower() == rest else (False, "narrow is %s (width %d)" % (win.narrow, win.get_width()))
            if cmd == "expect-width-le":
                return (True, "") if 0 < win.get_width() <= to_int(rest) else (False, "window width is %d" % win.get_width())
            if cmd == "expect-button-below":  # ID: the button sits under the text
                w = win.rw.get(rest)
                if w is None or not w.button.get_visible():
                    return False, "no button for %s" % rest
                ok, pt = w.button.compute_point(w.row, Graphene.Point().init(0, 0))
                ok2, tp = w.name.compute_point(w.row, Graphene.Point().init(0, 0))
                return (True, "") if ok and ok2 and pt.y > tp.y + 20 else (False, "button y %s, name y %s" % (pt.y, tp.y))
            if cmd == "expect-button-beside":
                w = win.rw.get(rest)
                if w is None or not w.button.get_visible():
                    return False, "no button for %s" % rest
                ok, pt = w.button.compute_point(w.row, Graphene.Point().init(0, 0))
                ok2, tp = w.name.compute_point(w.row, Graphene.Point().init(0, 0))
                return (True, "") if ok and ok2 and pt.x > tp.x and abs(pt.y - tp.y) < 60 else (False, "button at %s,%s, name at %s,%s" % (pt.x, pt.y, tp.x, tp.y))
            if cmd == "expect-edges":  # the right edges of Select, the row buttons, the message card and the bar agree within 1 px
                edges = {}
                if win.select_btn.get_mapped():
                    edges["select"] = win.select_btn
                for rid, w in win.rw.items():
                    if w.button.get_mapped() and not win.narrow:
                        edges["btn-" + rid] = w.button
                        break
                if win.msgbox.get_mapped():
                    edges["message"] = win.msgbox
                if win.bar_button.get_mapped():
                    edges["bar"] = win.bar_button
                got = {}
                for k, w in edges.items():
                    ok, b = w.compute_bounds(win)
                    got[k] = round(b.get_x() + b.get_width(), 1) if ok else None
                vals = [v for v in got.values() if v is not None]
                return (True, "") if len(vals) >= 2 and max(vals) - min(vals) <= 1 else (False, "right edges: %s" % got)
            if cmd == "resize":
                w, _, h = rest.partition(" ")
                win.set_default_size(to_int(w, 720), to_int(h, 640))
                return True, ""
            if cmd == "click":  # ID LABEL: the row's button
                rid, _, lab = rest.partition(" ")
                w = win.rw.get(rid)
                lab = lab.strip().strip('"')
                if w is None or not w.button.get_visible() or w.button.get_label() != lab:
                    return False, "row %s has button %r, want %r" % (rid, w.button.get_label() if w and w.button.get_visible() else None, lab)
                if not w.button.get_sensitive():
                    return False, "the %s button of %s is insensitive" % (lab, rid)
                w.button.emit("clicked")
                return True, ""
            if cmd == "click-dialog":
                d = app.dialogs
                b = d[-1].buttons.get(q) if d else None
                if b is None:
                    return False, "no dialog button %r (dialog %r)" % (q, d[-1].text() if d else None)
                if not b.get_sensitive():
                    return False, "dialog button %r is insensitive" % q
                b.emit("clicked")
                return True, ""
            if cmd == "click-bar":  # the bar's button or its Cancel
                b = win.bar_button if win.bar_button.get_visible() else (win.bar_cancel if win.bar_cancel.get_visible() else None)
                if b is None or not b.get_sensitive():
                    return False, "the bar has no sensitive button"
                b.emit("clicked")
                return True, ""
            if cmd == "click-message":  # Try again | Dismiss
                b = win.msg_retry if q == "Try again" else win.msg_dismiss
                if not win.msgbox.get_visible() or not b.get_sensitive():
                    return False, "message button %r is not usable" % q
                b.emit("clicked")
                return True, ""
            if cmd == "expect-chip":  # the chip that is on
                on = [n for n, b in win.chips.items() if b.get_active()]
                return (True, "") if on == [q] and model.chip == q else (False, "chip on: %s (model %s), want %s" % (on, model.chip, q))
            if cmd == "expect-in-view":  # ID: the whole row is inside the list's visible part
                w = win.rw.get(q)
                if w is None or not w.row.get_mapped():
                    return False, "row %s is not shown" % q
                ok, b = w.row.compute_bounds(win.scroll)
                if ok and b.get_y() >= -1 and b.get_y() + b.get_height() <= win.scroll.get_height() + 1:
                    return True, ""
                return False, "row %s is at y %s..%s, the list shows 0..%s" % (q, b.get_y(), b.get_y() + b.get_height(), win.scroll.get_height())
            if cmd == "show":  # ID: the request a second start sends to the open window (its application action "show")
                app.activate_action("show", GLib.Variant("s", q))
                return True, ""
            if cmd == "click-chip":
                b = win.chips.get(q)
                if b is None:
                    return False, "!no chip %r" % q
                b.set_active(True)
                return True, ""
            if cmd == "click-select":
                if not win.select_btn.get_sensitive():
                    return False, "Select is insensitive"
                win.select_btn.set_active(not win.select_btn.get_active())
                return True, ""
            if cmd == "tick":
                w = win.rw.get(rest)
                if w is None or not w.check.get_visible() or not w.check.get_sensitive():
                    return False, "row %s has no usable checkbox" % rest
                w.check.set_active(not w.check.get_active())
                return True, ""
            if cmd == "tick-refused":  # the click on a row that must be refused (the 16th)
                w = win.rw.get(rest)
                if w is None or not w.check.get_visible():
                    return False, "row %s has no checkbox" % rest
                w.check.set_active(True)
                return True, ""
            if cmd == "long-press":
                app.on_long_press(rest)
                return True, ""
            if cmd == "list-reread":
                app.read_list()
                return True, ""
            if cmd in ("write-point", "mark", "wait-sync"):
                sync = os.environ.get("KESTREL_INSTALL_APPS_SYNC")
                if not sync:
                    return False, "!KESTREL_INSTALL_APPS_SYNC is not set"
                if cmd == "wait-sync":
                    return os.path.exists(os.path.join(sync, q)), "waiting for %s" % q
                if cmd == "mark":
                    open(os.path.join(sync, q), "w").close()
                    return True, ""
                rid, _, what = q.partition(" ")
                w = win.rw.get(rid)
                if w is None:
                    return False, "no row %s" % rid
                tgt = w.button if what.strip() == "button" else w.row
                ok, pt = tgt.compute_point(win, Graphene.Point().init(tgt.get_width() / 2.0, tgt.get_height() / 2.0))
                if not ok:
                    return False, "the row has no place yet"
                tmp = os.path.join(sync, "point.tmp")
                with open(tmp, "w") as fh:
                    fh.write("%d %d\n" % (pt.x, pt.y))
                os.rename(tmp, os.path.join(sync, "point"))
                return True, ""
            if cmd == "key":
                return self.key(q)
            if cmd == "focus":  # NAME: put the focus on a named widget of the window or the open dialog
                for w in walk(self.top_window()):
                    if w.get_name() == q and w.get_mapped():
                        w.grab_focus()
                        return True, ""
                return False, "no mapped widget named %s" % q
            if cmd == "snapshot":
                if not rest or "/" in rest:
                    return False, "!snapshot needs a plain name"
                if not self.snapshot(rest + os.environ.get("KESTREL_INSTALL_APPS_SHOT_SUFFIX", "")):
                    return False, "!the snapshot could not be rendered"
                return True, ""
            return False, "!the step %s is not implemented" % cmd

        def key(self, name):
            """Keys as the focus chain sees them: Tab moves the focus the way the toolkit does; Enter and Space activate the
            focused widget (a button clicks, a row in Select mode ticks); Escape is the window's or the dialog's shortcut."""
            w = self.top_window()
            if name in ("Tab", "ISO_Left_Tab"):
                moved = w.child_focus(Gtk.DirectionType.TAB_FORWARD if name == "Tab" else Gtk.DirectionType.TAB_BACKWARD)
                return True, ""
            if name == "Escape":
                w.escape()
                return True, ""
            if name in ("Return", "Enter", "space"):
                f = w.get_focus()
                if f is None or not f.get_sensitive():
                    return False, "!nothing to activate with %s (focus %r)" % (name, f.get_name() if f else None)
                if name != "space" and isinstance(f, Gtk.CheckButton):
                    f.set_active(not f.get_active())  # Enter on a tick box is the window's own shortcut
                else:
                    f.activate()
                return True, ""
            return False, "!unknown key %s" % name

        def shots_dir(self):
            d = os.environ.get("KESTREL_INSTALL_APPS_SHOTS")
            if not d:
                d = os.path.join(os.path.dirname(os.path.realpath(__file__)), "..", "..", "..", "build", "install-apps-shots")
            os.makedirs(d, exist_ok=True)
            return d

        def snapshot(self, name):
            """The main window as NAME.png and, when a dialog is open, the dialog as NAME-dialog.png."""
            wins = [(name + ".png", self.app.win)] + [(name + "-dialog.png", d) for d in self.app.dialogs[:1]]
            for fname, w in wins:
                width, height = w.get_width(), w.get_height()
                if width <= 0 or height <= 0:
                    return False
                paintable = Gtk.WidgetPaintable.new(w)
                snap = Gtk.Snapshot()
                paintable.snapshot(snap, width, height)
                node = snap.to_node()
                renderer = w.get_native().get_renderer()
                if node is None or renderer is None:
                    return False
                tex = renderer.render_texture(node, Graphene.Rect().init(0, 0, width, height))
                if not tex.save_to_png(os.path.join(self.shots_dir(), fname)):
                    return False
            return True
    return Runner
