package app.kestrel.linux.dev

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.FrameLayout
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import app.kestrel.linux.Compositor
import app.kestrel.linux.R
import app.kestrel.linux.input.GamePadStore
import app.kestrel.linux.input.GamePadView
import app.kestrel.linux.input.ImeBridge
import app.kestrel.linux.input.KeyboardFrame
import app.kestrel.linux.input.PadRepo
import app.kestrel.linux.input.PadStore
import app.kestrel.linux.input.PcKeyboard
import app.kestrel.linux.input.PcPrefs
import app.kestrel.linux.window.AppWindows

/**
 * Debug builds only, run as
 * `adb shell am broadcast -n app.kestrel.linux/.dev.KeyboardDebugReceiver --es <name> <value>`:
 * - `--es layout de`: the Linux keyboard layout (an xkb layout name; `us` restores it).
 * - `--es type TEXT`: types TEXT through the compositor's text path (`Compositor.typeText`), as Android's keyboard does for characters the layout lacks.
 * - `--es ime TEXT [--es imemode commit|compose] [--ei gap MS]`: sends TEXT through the editor the focused Kestrel window hands
 *   to Android's keyboard (the path its ordinary letters take), one step every `gap` ms (default 200), on the main thread;
 *   `\n` in TEXT is a line break.
 *   `commit` (the default): `commitText` of each character. `compose` (as real keyboards type): the word so far as
 *   `setComposingText` after each letter, at a space one batch edit holding `finishComposingText`, `commitText(" ")` and
 *   `finishComposingText`, and at `\n` one batch edit holding `finishComposingText` and Enter (the calls Samsung's keyboard
 *   makes with predictive text on); what is still composed at the end is finished. While it runs the keyboard is not told
 *   of the field's text and composition (`ImeBridge.reportSelection`), which it did not compose itself and would end. Enter, in both modes, is sent as
 *   keyboards send it: an editor action to typing mode's editor, an Enter key press to a field's. Each step logs
 *   `ime <mode> <index> <char> <uptimeMillis>` (a space as `\s`, a line break as `\n`) and flips a 24 dp marker at the
 *   window's top-left corner between black and white in the same main-thread turn, so a screen recording shows when each
 *   letter was sent; the marker is removed at the end. With no editor open to the keyboard it logs `ime none` and sends
 *   nothing; a new `ime` command ends a running one. `--ez imemarker false` removes the marker (and sends without one).
 * - `--es kind pc|android`: the Keyboard setting.
 * - `--es open hand|hide`: opens the PC keyboard of the focused window by hand, or hides the keyboard.
 * - `--es height s|m|l`, `--ez split true|false`: the PC keyboard's height and split settings.
 * - `--ez see true|false`, `--es kbdlayout full|game`: See-through and the Layout (Full or Game) of the strip.
 * - `--ez padreset true`: removes the Game layouts (`pc_kbd_pads`, its backup and the old `pc_kbd_pad`), as on a fresh install: one
 *   layout "Gamepad" with the defaults.
 * - `--es padv1 TEXT`: writes TEXT (`\n` for line breaks) as the old v1 text `pc_kbd_pad`, removes the named layouts and starts
 *   again, so the upgrade's migration runs on it.
 * - `--es padsraw TEXT`: writes TEXT (`\n` for line breaks) as the named layouts `pc_kbd_pads` and reads them again.
 * - `--es bubble X,Y`: where the bubble is dropped, as fractions (portrait and landscape keys both).
 * - `--es clip TEXT`: puts TEXT on Android's clipboard (for Paste).
 * - `--ez state true [--es nonce X]`: logs the keyboard's state (policy state, layout, held keys, modifiers, the
 *   touch-to-key delay, and every key's rectangle as `key <code> x y w h` in screen pixels; in the Game layout also `edit on|off sheet ID|confirm|none`,
 *   `layout <id> <name>`, `notfit <n>`, one `pad <id> x y w h <hold> on|off <shape> <group|-> <label>` per control, in Edit mode
 *   `name <id> x y w h` and `label <id> x y w h` lines, and `pick <code> x y w h` for the open sheet's keyboard).
 * - `--ez a11y true [--es nonce X]`: one `node <i> sel|- clickable|- "<description>" actions <id name>:<label>,...` line per
 *   virtual node of the gamepad; `--es a11yact "<i> <id name>|click"` performs that action on node i.
 * - `--ez windiag true`: the desktop window writes its size diagnostics now (reason "requested") to `files/diag/`, as it does
 *   when its sizes disagree after a configuration change; logged under the tag kestrel-window with the file's path.
 * Output goes to logcat under the tag kestrel-keys.
 */
class KeyboardDebugReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val prefs = ctx.getSharedPreferences("desktop", Context.MODE_PRIVATE)
        if (intent.getBooleanExtra("windiag", false)) {
            Log.i(app.kestrel.linux.desktop.WindowDiag.TAG, "windiag ${app.kestrel.linux.desktop.WindowDiag.dump()?.path ?: "none (no desktop window)"}")
        }
        intent.getStringExtra("layout")?.let {
            Log.i("kestrel-keys", "layout command: $it")
            Compositor.setLayout(it)
        }
        // text typed the way Android's keyboard commits it for characters the layout lacks (the compositor's temporary keymap)
        intent.getStringExtra("type")?.let {
            Log.i("kestrel-keys", "type command: $it")
            Compositor.typeText(it)
        }
        if (intent.hasExtra("imemarker") && !intent.getBooleanExtra("imemarker", true)) removeMarker()
        intent.getStringExtra("ime")?.let {
            val mode = if (intent.getStringExtra("imemode") == "compose") "compose" else "commit"
            imeType(it.replace("\\n", "\n"), mode, intent.getIntExtra("gap", 200).coerceAtLeast(0), intent.getBooleanExtra("imemarker", true))
        }
        intent.getStringExtra("kind")?.let {
            Log.i("kestrel-keys", "kind command: $it")
            prefs.edit().putString(PcPrefs.KIND, if (it == "pc") PcPrefs.KIND_PC else PcPrefs.KIND_ANDROID).apply()
        }
        intent.getStringExtra("height")?.let { prefs.edit().putString(PcPrefs.HEIGHT, it).apply() }
        if (intent.hasExtra("split")) prefs.edit().putBoolean(PcPrefs.SPLIT, intent.getBooleanExtra("split", false)).apply()
        if (intent.hasExtra("see")) prefs.edit().putBoolean(PcPrefs.SEE, intent.getBooleanExtra("see", false)).apply()
        intent.getStringExtra("kbdlayout")?.let { prefs.edit().putString(PcPrefs.LAYOUT, if (it == "game") "game" else "full").apply() }
        if (intent.getBooleanExtra("padreset", false)) {
            Log.i("kestrel-keys", "padreset command")
            prefs.edit().remove(GamePadStore.PREF).apply()
            PadRepo.resetForTest(prefs)
        }
        intent.getStringExtra("padv1")?.let {
            Log.i("kestrel-keys", "padv1 command")
            prefs.edit().putString(GamePadStore.PREF, it.replace("\\n", "\n")).apply()
            PadRepo.resetForTest(prefs)
        }
        intent.getStringExtra("padsraw")?.let {
            Log.i("kestrel-keys", "padsraw command")
            prefs.edit().putString(PadStore.PREF, it.replace("\\n", "\n")).apply()
            PadRepo.reloadForTest(prefs)
        }
        intent.getStringExtra("bubble")?.let { prefs.edit().putString(PcPrefs.BUBBLE_P, it).putString(PcPrefs.BUBBLE_L, it).apply() }
        intent.getStringExtra("clip")?.let {
            Log.i("kestrel-keys", "clip command")
            ctx.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("kestrel", it))
        }
        intent.getStringExtra("open")?.let {
            Log.i("kestrel-keys", "open command: $it")
            val kb = focused()
            when (it) {
                "hand" -> if (kb != null) ImeBridge.showByHand(kb.root) else Log.i("kestrel-keys", "no keyboard controller in the focused window")
                "hide" -> ImeBridge.hideKeyboard()
            }
        }
        if (intent.getBooleanExtra("state", false)) {
            // every line carries the request's nonce (`--es nonce X`), so a script parses only its own dump
            val n = intent.getStringExtra("nonce") ?: "0"
            val kb = focused()
            Log.i("kestrel-keys", "state[$n] begin")
            if (kb == null) Log.i("kestrel-keys", "state[$n] none (focused window ${ImeBridge.focusedRoot}, kind ${prefs.getString(PcPrefs.KIND, "android")})")
            else for (l in kb.describe()) Log.i("kestrel-keys", "state[$n] $l")
            Log.i("kestrel-keys", "state[$n] end")
        }
        // `--ez a11y true [--es nonce X]`: the gamepad's accessibility nodes as the provider gives them
        if (intent.getBooleanExtra("a11y", false)) {
            val n = intent.getStringExtra("nonce") ?: "0"
            val pad = focused()?.let { padView(it) }
            Log.i("kestrel-keys", "a11y[$n] begin")
            if (pad != null) for (l in a11yLines(ctx, pad)) Log.i("kestrel-keys", "a11y[$n] $l")
            Log.i("kestrel-keys", "a11y[$n] end")
        }
        // `--es a11yact "<node> <action id entry name>"`: performs that action on the node, as TalkBack would (e.g. `3 pad_action_larger`)
        intent.getStringExtra("a11yact")?.let { arg ->
            val pad = focused()?.let { padView(it) } ?: return@let
            val parts = arg.trim().split(" ")
            val node = parts.getOrNull(0)?.toIntOrNull() ?: return@let
            val name = parts.getOrNull(1) ?: return@let
            val id = when (name) {
                "click" -> AccessibilityNodeInfo.ACTION_CLICK
                "pad_action_larger" -> R.id.pad_action_larger
                "pad_action_smaller" -> R.id.pad_action_smaller
                "pad_action_assign" -> R.id.pad_action_assign
                "pad_action_remove" -> R.id.pad_action_remove
                else -> return@let
            }
            val ok = pad.accessibilityNodeProvider.performAction(node, id, null)
            Log.i("kestrel-keys", "a11yact $node $name -> $ok")
        }
    }

    /** The focused window's gamepad view (the Game layout), found under its keyboard's frame. */
    private fun padView(kb: PcKeyboard): GamePadView? {
        fun find(v: View): GamePadView? {
            if (v is GamePadView) return v
            if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
            return null
        }
        return find(kb.view.rootView)
    }

    /** One `node <i> sel|- clickable|- "<description>" actions <id>=<entry or hex>:<label>,...` line per virtual node of the gamepad. */
    private fun a11yLines(ctx: Context, pad: GamePadView): List<String> {
        val prov = pad.accessibilityNodeProvider
        val out = arrayListOf("pad-a11y important ${pad.importantForAccessibility} shown ${pad.isShown}")
        val host = prov.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID) ?: return out
        for (i in 0 until host.childCount) {
            val n = prov.createAccessibilityNodeInfo(i) ?: continue
            val acts = n.actionList.joinToString(",") { a ->
                val name = try { ctx.resources.getResourceEntryName(a.id) } catch (e: Exception) { "0x" + Integer.toHexString(a.id) }
                "$name:${a.label ?: ""}"
            }
            out += "node $i ${if (n.isSelected) "sel" else "-"} ${if (n.isClickable) "clickable" else "-"} \"${n.contentDescription}\" actions $acts"
        }
        return out
    }

    private fun focused(): PcKeyboard? = PcKeyboard.all.firstOrNull { it.root == ImeBridge.focusedRoot }

    /**
     * The editor Android's keyboard writes to in the focused Kestrel window and that window's view, or null (no field open to
     * the keyboard there). Asked again before every step: the keyboard's restart makes a new editor.
     */
    private fun target(): Pair<InputConnection, View>? {
        val ic = ImeBridge.currentConnection ?: return null
        val r = if (ImeBridge.active) ImeBridge.root else ImeBridge.typingRoot
        if (r != ImeBridge.focusedRoot) return null
        val v = (if (r == 0) AppWindows.desktopView?.get() else AppWindows.get(r)?.surfaceView) ?: return null
        return ic to v
    }

    /** The `ime` command: [text] as a list of steps, run one per [gap] ms on the main thread. */
    private fun imeType(text: String, mode: String, gap: Int, marker: Boolean) {
        val gen = ++imeGen
        // a command that ends an earlier one takes over its switch: back on unless this one sets it again
        ImeBridge.reportSelection = true
        if (target() == null) { Log.i("kestrel-keys", "ime none"); return }
        val cps = text.codePoints().toArray().map { String(Character.toChars(it)) }
        // the composition is the hook's, not the keyboard's: the keyboard is not told of it, or it ends it by itself
        ImeBridge.reportSelection = mode != "compose"
        var word = ""
        var i = 0
        fun label(c: String) = when (c) { " " -> "\\s"; "\n" -> "\\n"; else -> c }
        /** One step; whether another follows. */
        fun stepOnce(): Boolean {
            val t = target()
            if (t == null) { ImeBridge.reportSelection = true; Log.i("kestrel-keys", "ime none"); removeMarker(); return false }
            val (ic, v) = t
            if (i >= cps.size) {
                // what is still composed is final, as when the keyboard leaves the field
                if (mode == "compose" && word.isNotEmpty()) ic.finishComposingText()
                ImeBridge.reportSelection = true
                Log.i("kestrel-keys", "ime $mode end ${SystemClock.uptimeMillis()}")
                removeMarker()
                return false
            }
            val c = cps[i]
            when {
                // Enter as Android's keyboard sends it to this editor; in compose mode the word's end is in the same batch
                c == "\n" -> {
                    ic.beginBatchEdit()
                    if (mode == "compose") ic.finishComposingText()
                    enter(ic)
                    ic.endBatchEdit()
                    word = ""
                }
                mode == "commit" -> ic.commitText(c, 1)
                // a composing keyboard ends the word and commits the space in one batch (what Samsung's keyboard sends)
                c == " " -> {
                    ic.beginBatchEdit()
                    ic.finishComposingText(); ic.commitText(" ", 1); ic.finishComposingText()
                    ic.endBatchEdit()
                    word = ""
                }
                else -> { word += c; ic.setComposingText(word, 1) }
            }
            if (marker) flipMarker(v)
            Log.i("kestrel-keys", "ime $mode $i ${label(c)} ${SystemClock.uptimeMillis()}")
            i++
            return true
        }
        fun step() {
            if (gen != imeGen) return
            val more = try { stepOnce() } catch (e: Throwable) {
                // whatever ends the run, the keyboard is told of the field again
                ImeBridge.reportSelection = true; removeMarker(); throw e
            }
            if (more) main.postDelayed({ step() }, gap.toLong())
        }
        main.post { step() }
    }

    /**
     * Enter the way Android's keyboard sends it: typing mode's editor offers no action key, so keyboards send it as an
     * editor action there; the field's editor (IME_ACTION_NONE) gets the Enter key press.
     */
    private fun enter(ic: InputConnection) {
        if (ic is ImeBridge.TypingConnection) { ic.performEditorAction(EditorInfo.IME_ACTION_UNSPECIFIED); return }
        val now = SystemClock.uptimeMillis()
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0))
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0))
    }

    /** Flips the marker square at the top-left corner of the window that [v] is in, adding it there first if needed. */
    private fun flipMarker(v: View) {
        val frame = v.rootView.findViewWithTag<ViewGroup>(KeyboardFrame.TAG) ?: v.rootView as? ViewGroup ?: return
        var m = frame.findViewWithTag<View>(MARKER_TAG)
        if (m == null) {
            removeMarker()
            val size = (24 * v.resources.displayMetrics.density).toInt()
            m = View(v.context).apply { tag = MARKER_TAG; setBackgroundColor(Color.BLACK); elevation = 1000f }
            frame.addView(m, FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.START))
            markerOn = false
            marker = java.lang.ref.WeakReference(m)
        }
        markerOn = !markerOn
        m.setBackgroundColor(if (markerOn) Color.WHITE else Color.BLACK)
        m.bringToFront()
    }

    private fun removeMarker() {
        val m = marker?.get() ?: return
        (m.parent as? ViewGroup)?.removeView(m)
        marker = null
    }

    companion object {
        private const val MARKER_TAG = "kestrel-ime-marker"
        private val main = Handler(Looper.getMainLooper())
        /** The running `ime` command's number: a newer one ends it. */
        private var imeGen = 0
        private var marker: java.lang.ref.WeakReference<View>? = null
        private var markerOn = false
    }
}
