package app.kestrel.linux.input

import android.content.Context
import android.graphics.Matrix
import android.text.Editable
import android.text.InputType
import android.text.Selection
import android.text.SpannableStringBuilder
import android.util.Log
import android.view.SurfaceView
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import app.kestrel.linux.BuildConfig
import app.kestrel.linux.Compositor

/**
 * Android's on-screen keyboard for Linux text fields. The compositor is the
 * text-input v3 input method; when a field is enabled it says so here ([onEvent]) with the
 * field's content type, surrounding text and cursor rectangle, and the Kestrel window showing
 * it becomes a text editor for the keyboard.
 *
 * The keyboard edits a local copy of the field ([editable], a full editor as Samsung's Japanese
 * keyboard needs). After each change or batch the committed text (everything but the
 * composition) is compared with what Linux has: the difference around the cursor becomes one
 * text-input update — delete bytes before/after the cursor, insert the commit, show the new
 * composition as preedit.
 */
object ImeBridge {
    private const val TAG = "kestrel-ime"

    /** "Open the keyboard when a text field is tapped": `desktop` prefs `ime_auto`, on by default. */
    val auto: Boolean get() = Compositor.context?.getSharedPreferences("desktop", Context.MODE_PRIVATE)?.getBoolean("ime_auto", true) ?: true

    /**
     * The window whose keyboard was opened by hand (a three-finger swipe up, the quick menu's
     * Keyboard item), or -1. Cleared by [hideKeyboard], by that window losing focus and by its
     * keyboard being closed.
     */
    @Volatile private var byHandRoot = -1
    private fun byHand(r: Int) = r >= 0 && byHandRoot == r

    private var prefsWatched = false
    private val prefsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
        if (key == "ime_auto" && p.getBoolean("ime_auto", true)) main.post { autoTurnedOn() }
    }

    /** The field is enabled (the keyboard may show), in host window [root]. */
    @Volatile var active = false
        private set
    var root = 0
        private set
    private var purpose = 0
    private var hint = 0
    /**
     * The active field was enabled right after a press on its app (the compositor's `tapped`). One
     * enabled without (SDL enables text input for every game window at start) is only recorded: no
     * keyboard pops up for it, typing goes into it once the keyboard is opened by hand, and a tap
     * on it (GTK enables again on the tap) brings the keyboard.
     */
    private var tappedField = false

    /** The keyboard's copy of the field, composition included. */
    val editable: Editable = SpannableStringBuilder()
    /** What Linux has: the field's text without composition, and the cursor in it (chars). */
    private var linuxText = ""
    private var linuxCursor = 0
    /** The cursor rectangle in the host window's pixels (null: unknown). */
    private var cursorRect: android.graphics.RectF? = null
    private var connection: Connection? = null
    /**
     * Whether the keyboard is told of the text, cursor and composition it does not own (`updateSelection`). The debug
     * builds' typed-text command switches it off while it plays a composing keyboard: the real keyboard, which did not
     * compose that word, answers such a report by ending the composition, and the word was typed twice over. Read only
     * in debug builds; release builds always report.
     */
    @Volatile internal var reportSelection = true
    /**
     * The editor Android's keyboard writes to now: the active field's connection, or typing mode's
     * (null: none). Read only, by the debug builds' typed-text command.
     */
    internal val currentConnection: InputConnection? get() = if (active) connection else if (typingRoot >= 0) typing else null
    private var viewFor: (Int) -> View? = { null }

    /** Keyboard = PC: Android's keyboard is switched off, the PC keyboard answers the opening and closing. */
    private fun pc(): Boolean = Compositor.context?.getSharedPreferences("desktop", Context.MODE_PRIVATE)?.let { PcPrefs.isPc(it) } ?: false
    fun pcChosen() = pc()
    private fun kb(r: Int): PcKeyboard? = PcKeyboard.of(viewFor(r))

    /** The PC keyboard's state changed (opened, closed): the key row, the shell's flag and the quick menu follow. */
    fun pcStateChanged() { publish(); stateChanged() }

    private var lastKind: String? = null
    private var lastKindAndroidUp = false

    /**
     * `keyboard_kind` changed (called by every window's PC keyboard, once acts per value): no input
     * connection survives the swap in either direction (finish what is being composed, hide Android's
     * keyboard, restart the input). Returns whether Android's keyboard was up in the focused window.
     */
    fun kindChanged(): Boolean {
        val kind = if (pc()) PcPrefs.KIND_PC else PcPrefs.KIND_ANDROID
        if (kind == lastKind) return lastKindAndroidUp
        lastKind = kind
        lastKindAndroidUp = focusedRoot in shownIn || byHand(focusedRoot)
        try { connection?.finishComposingText() } catch (_: Exception) {}
        connection = null
        typingRoot = -1; byHandRoot = -1; handHiddenRoot = -1
        shownIn.clear(); fullIn.clear()
        for (r in listOf(focusedRoot, root, lastAppWindow).distinct()) {
            val v = viewFor(r) ?: continue
            imm(v.context).hideSoftInputFromWindow(v.windowToken, 0)
            v.windowInsetsController?.hide(android.view.WindowInsets.Type.ime())
            imm(v.context).restartInput(v)
        }
        stateChanged()
        publish()
        return lastKindAndroidUp
    }

    /** The picture's slide is worked out again (the keyboard mode's lift changed). */
    fun reslide(r: Int) { (viewFor(r) as? KestrelView)?.reslide() }

    /** How to find the view of host window [root] (0: the desktop). */
    fun init(find: (Int) -> View?) {
        viewFor = find
        if (!prefsWatched) {
            Compositor.context?.getSharedPreferences("desktop", Context.MODE_PRIVATE)?.let { it.registerOnSharedPreferenceChangeListener(prefsListener); prefsWatched = true }
        }
    }

    /** The pop-up switch went on: a field already active, in a focused window with no hardware keyboard, gets the keyboard. */
    private fun autoTurnedOn() {
        if (!active) return
        val v = viewFor(root) ?: return
        if (!ImePolicy.openOnEnable(active && tappedField, v.hasWindowFocus(), hardwareKeyboard(v))) return
        v.requestFocus()
        if (pc()) { kb(root)?.trigger(PcKeyboardPolicy.T.FIELD_TAPPED); return }
        imm(v.context).restartInput(v)
        imm(v.context).showSoftInput(v, 0)
    }

    /** From the compositor thread (see `Compositor.onIme`). */
    fun onEvent(ctx: Context, kind: Int, r: Int, text: String, a: Int, b: Int, c: Int, d: Int) {
        if (kind != 2) Log.i(TAG, "event $kind window $r $a $b $c $d")
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            when (kind) {
                0 -> show(ctx, r, a, b, c != 0)
                1 -> { hide(ctx); (viewFor(root) as? KestrelView)?.keepVisible(null) }
                2 -> surrounding(ctx, text, a, b)
                3 -> {
                    cursorRect = android.graphics.RectF(a.toFloat(), b.toFloat(), (a + c).toFloat(), (b + d).toFloat())
                    // a nested KDE's caret (no text-input of Kestrel's own is active; kestrel-im's panel told it): kept like an X11 spot
                    if (!active) { x11Spot = cursorRect; nestedSpot = cursorRect }
                    connection?.cursorChanged()
                    val v = viewFor(r) as? KestrelView
                    // a caret with no height says nothing of where the field is: the press standing in for it stays
                    if (v != null && (ImePolicy.caretReported(d) || !v.keepsCaret())) v.keepVisible(cursorRect)
                }
            }
        }
    }

    /** Called (main thread) when a Linux text field becomes active or ends, or typing mode starts or ends: the key row follows. */
    val stateListeners = mutableListOf<() -> Unit>()
    private fun stateChanged() = stateListeners.toList().forEach { it() }

    private fun imm(ctx: Context) = ctx.getSystemService(InputMethodManager::class.java)

    private fun show(ctx: Context, r: Int, p: Int, h: Int, tapped: Boolean) {
        val old = viewFor(root).takeIf { active && root != r }
        // a real field takes over from typing mode
        typingRoot = -1; pendingTyping = 0
        handHiddenRoot = -1
        active = true; root = r; purpose = p; hint = h; tappedField = tapped
        stateChanged()
        editable.clear(); linuxText = ""; linuxCursor = 0; cursorRect = null
        lastPreedit = null; echoes.reset(); haveSurrounding = false
        old?.let { imm(ctx).restartInput(it); (it as? KestrelView)?.keepVisible(null) }
        val v = viewFor(r) ?: return
        // a browser's field (Firefox's address bar says where its caret is after the first letter, Chromium's not at all)
        // is lifted for the press that focused it until it tells: lifting by the whole keyboard's height for an unknown
        // caret took a field at the top off the screen
        if (tapped) (v as? KestrelView)?.let { k -> k.pressSpot()?.let { k.keepVisible(it) } }
        v.requestFocus()
        // the PC keyboard is chosen: Android's keyboard stays away; the field is tracked for the cursor, the PC keyboard opens
        if (pc()) {
            if (ImePolicy.openOnFieldPc(auto, hardwareKeyboard(v), tapped)) kb(r)?.trigger(PcKeyboardPolicy.T.FIELD_TAPPED)
            return
        }
        imm(ctx).restartInput(v)
        // with the pop-up off, or a field no press asked for, the field is only recorded: typing goes into it once the
        // keyboard is opened by hand
        if (ImePolicy.openOnField(auto, hardwareKeyboard(v), tapped)) imm(ctx).showSoftInput(v, 0)
    }

    /**
     * Host window [r] gained focus (its view is [v]): a field of it that became active before
     * the window existed, or while another window had focus, gets the keyboard now.
     */
    fun windowFocused(r: Int, v: View) {
        focusedRoot = r
        publish()
        // another Kestrel window took the focus: the keyboards of the others close (the states table)
        for (k in PcKeyboard.all.toList()) if (k.root != r) k.trigger(PcKeyboardPolicy.T.FOCUS_TO_OTHER_WINDOW)
        if (r != 0) lastAppWindow = r
        // typing mode belongs to the window it was opened for
        if (typingRoot >= 0 && typingRoot != r) endTyping(typingRoot)
        val wanted = pendingTyping == r && r != 0 && android.os.SystemClock.uptimeMillis() - pendingSince < 3000
        pendingTyping = 0
        if (wanted) {
            if (pc()) { kb(r)?.trigger(PcKeyboardPolicy.T.SWIPE_UP); return }
            byHandRoot = r; showTyping(v, r); return
        }
        // an X11 text area asked for the keyboard before its window had the focus
        if (!active && x11Wanted && ImePolicy.openOnField(auto, hardwareKeyboard(v))) { main.postDelayed({ if (x11Wanted) openForX11(r) }, 100); return }
        if (!active || r != root) return
        v.requestFocus()
        if (pc()) {
            if (ImePolicy.openOnFieldPc(auto, hardwareKeyboard(v), tappedField)) kb(r)?.trigger(PcKeyboardPolicy.T.FIELD_TAPPED)
            return
        }
        imm(v.context).restartInput(v)
        if (ImePolicy.openOnField(auto, hardwareKeyboard(v), tappedField)) imm(v.context).showSoftInput(v, 0)
    }

    private fun hide(ctx: Context) {
        if (!active) return
        val r = root
        active = false
        // nothing of the abandoned field may be committed later (the framework finishes the
        // composition when the connection closes)
        connection = null
        editable.clear()
        val v = viewFor(r)
        if (pc()) {
            stateChanged()
            kb(r)?.trigger(PcKeyboardPolicy.T.FIELD_ENDED)
            if (v != null) imm(ctx).restartInput(v)
            return
        }
        // a keyboard that is open and was opened by hand, or with the pop-up off, stays: the window
        // goes to typing mode, so keys keep arriving as key presses
        if (v != null && keyboardUp(r) && !ImePolicy.closeOnBlur(auto, byHand(r))) {
            byX11 = false
            typingRoot = r
            stateChanged()
            imm(ctx).restartInput(v)
            return
        }
        stateChanged()
        if (v == null) return
        imm(ctx).hideSoftInputFromWindow(v.windowToken, 0)
        // no editor any more: hardware keys go to Linux as keys again
        imm(ctx).restartInput(v)
    }

    /** Linux's text changed (typed, moved, or the echo of our own update). */
    private fun surrounding(ctx: Context, text: String, cursorBytes: Int, anchorBytes: Int) {
        if (!active) return
        haveSurrounding = true
        // the echo of an update sent before the latest one: the field will echo the latest too
        val cursor = charIndex(text, cursorBytes)
        val accept = echoes.received(text, cursor, linuxText, linuxCursor)
        if (BuildConfig.DEBUG) Log.i("kestrel-keys", "ime-echo \"$text\" cursor=$cursor pending=${echoes.pending} ${if (accept) "applied" else "older, skipped"}")
        if (!accept) return
        val anchor = charIndex(text, anchorBytes)
        linuxText = text; linuxCursor = cursor
        // the keyboard's copy: Linux's text with our composition (not part of it) at the cursor
        val cs = BaseInputConnection.getComposingSpanStart(editable)
        val ce = BaseInputConnection.getComposingSpanEnd(editable)
        val composing = if (cs in 0 until ce) editable.subSequence(cs, ce).toString() else ""
        val now = text.substring(0, cursor) + composing + text.substring(cursor)
        // unchanged, with the keyboard's cursor where it was (anywhere inside the composition)
        if (editable.toString() == now && Selection.getSelectionStart(editable) in cursor..cursor + composing.length) return
        editable.replace(0, editable.length, text.substring(0, cursor))
        if (composing.isNotEmpty()) {
            val comp = SpannableStringBuilder(composing)
            BaseInputConnection.setComposingSpans(comp)
            editable.append(comp)
        }
        editable.append(text.substring(cursor))
        val sel = cursor + composing.length
        Selection.setSelection(editable, if (composing.isNotEmpty()) sel else minOf(anchor, cursor), if (composing.isNotEmpty()) sel else maxOf(anchor, cursor))
        val v = viewFor(root) ?: return
        if (BuildConfig.DEBUG && !reportSelection) return
        imm(ctx).updateSelection(v, Selection.getSelectionStart(editable), Selection.getSelectionEnd(editable),
            BaseInputConnection.getComposingSpanStart(editable), BaseInputConnection.getComposingSpanEnd(editable))
    }

    /**
     * Typing mode: the keyboard opened by hand (quick menu) for an app that has no
     * text-input field — X11 apps, terminals. What is committed is typed as key presses.
     */
    @Volatile var typingRoot = -1
        private set

    fun showTyping(v: View, r: Int, forced: Boolean = true) {
        // the PC keyboard is chosen: no typing mode, no input connection, no Android keyboard
        if (pc()) { if (forced) byX11 = false; kb(r)?.trigger(if (forced) PcKeyboardPolicy.T.SWIPE_UP else PcKeyboardPolicy.T.FIELD_TAPPED); return }
        Log.i(TAG, "typing mode for window $r (focused ${v.hasWindowFocus()})")
        if (forced) byX11 = false
        handHiddenRoot = -1
        typingRoot = r
        stateChanged()
        v.requestFocus()
        imm(v.context).restartInput(v)
        // after the window focus change and the new connection have settled; opened by hand it
        // shows even with a hardware keyboard, opened by an app's focus it follows Android's rule
        // (not if typing mode ended or a real field took over meanwhile)
        v.postDelayed({
            if (typingRoot == r && !active) imm(v.context).showSoftInput(v, if (forced) InputMethodManager.SHOW_FORCED else 0)
            else if (byHandRoot == r) byHandRoot = -1 // skipped: typing mode ended or a field took over
        }, 250)
    }

    /**
     * Opens the keyboard by hand in window [r] (view [v]): the quick menu's Keyboard item and the
     * three-finger swipe up. A field active for [r] gets it (shown even with a hardware
     * keyboard); with none, typing mode types what is typed as key presses.
     */
    fun showByHand(v: View, r: Int) {
        handHiddenRoot = -1
        if (pc()) { kb(r)?.trigger(PcKeyboardPolicy.T.SWIPE_UP); return }
        byHandRoot = r
        if (active && root == r) {
            v.requestFocus()
            imm(v.context).showSoftInput(v, InputMethodManager.SHOW_FORCED)
        } else showTyping(v, r)
    }

    /** [showByHand] for the window [r]'s own view (the PC keyboard's swap to Android's keyboard). */
    fun showByHand(r: Int) { viewFor(r)?.let { showByHand(it, r) } }

    fun wantsEditor(r: Int) = !pc() && ((active && r == root) || (!active && r == typingRoot))

    /**
     * Typing mode for window [r] ends (the keyboard was closed, the window lost focus): its view
     * is no editor any more, so hardware keys go to Linux as keys and the keyboard stays away.
     */
    fun endTyping(r: Int) {
        if (r < 0 || typingRoot != r) return
        Log.i(TAG, "typing mode ends for window $r")
        typingRoot = -1
        stateChanged()
        val v = viewFor(r) ?: return
        if (!active) imm(v.context).restartInput(v)
    }

    /** The keyboard of window [r] was closed. */
    fun keyboardHidden(r: Int) { if (byHandRoot == r) byHandRoot = -1; endTyping(r) }

    /** Host windows (0: the desktop) whose Android keyboard, or Samsung's hardware-keyboard toolbar, is up: set from each [KestrelView]'s insets. */
    private val shownIn = java.util.Collections.synchronizedSet(HashSet<Int>())

    /** The subset of [shownIn] whose IME inset is a full keyboard's (taller than [ImePolicy.FULL_DP]), not the hardware-keyboard toolbar. */
    private val fullIn = java.util.Collections.synchronizedSet(HashSet<Int>())

    /** From [KestrelView]'s insets: the keyboard of window [r] is [shown], and [full] when its inset is a full keyboard's. */
    fun keyboardShown(r: Int, shown: Boolean, full: Boolean = shown) {
        val was = if (shown) !shownIn.add(r) else shownIn.remove(r)
        // a keyboard that was up and is closed (by its own button, the back key) is no hand-opened one any more
        if (!shown && was && byHandRoot == r) byHandRoot = -1
        if (shown && full) fullIn.add(r) else fullIn.remove(r)
        publish()
    }

    /** A Kestrel window lost the window focus: its keyboard is not Android's to show any more (its insets say nothing then). */
    fun windowFocusLost(r: Int) { shownIn.remove(r); fullIn.remove(r); if (byHandRoot == r) byHandRoot = -1; kb(r)?.releaseHeld(); publish() }

    /** The full on-screen keyboard (not just the hardware-keyboard toolbar) shows in the focused window: a three-finger swipe up opens it when this is false. */
    fun fullKeyboardShowing(): Boolean = if (pc()) focusedRoot in pcOpenRoots else focusedRoot in fullIn

    /** The windows whose PC keyboard is open (not the bubble): replaced as a whole from the main thread, read from any thread ([publish] runs on the stop thread). */
    @Volatile private var pcOpenRoots: Set<Int> = emptySet()

    /** From [PcKeyboard]: the keyboard of window [r] opened or closed. */
    fun pcOpenChanged(r: Int, open: Boolean) {
        val now = if (open) pcOpenRoots + r else pcOpenRoots - r
        if (now != pcOpenRoots) pcOpenRoots = now
    }

    /**
     * Tells the Touch shell whether the keyboard is up: `ime` in the run directory
     * (the guest's /run/kestrel/ime) holds 1 or 0; on a phone the shell folds its bottom bar then.
     */
    private var published: Boolean? = null
    @Synchronized private fun publish() {
        val shown = keyboardShowing()
        if (published == shown) return
        val ctx = Compositor.context ?: return
        try {
            // atomic: the shell never reads a half-written file; the cache changes only once the write worked
            val run = app.kestrel.linux.session.Paths(ctx).run
            val tmp = java.io.File(run, ".ime.tmp")
            tmp.writeText(if (shown) "1\n" else "0\n")
            if (!tmp.renameTo(java.io.File(run, "ime"))) { tmp.delete(); return }
            published = shown
        } catch (_: Exception) {}
    }

    /** A session starts or stops: forget what was written (the run directory is new) and write the keyboard's state again. */
    fun resetPublished() { synchronized(this) { published = null }; publish(); main.post { forgetSession() } }

    /**
     * A session boundary (main thread): the field, typing mode, the carets and the X11 focus of the last session say nothing about the
     * next one, so none of them reopens the keyboard or places it at an old caret. The keyboard's input connection is restarted when a field was active.
     */
    private fun forgetSession() {
        for (k in PcKeyboard.all.toList()) k.trigger(PcKeyboardPolicy.T.RESTART)
        val had = active || typingRoot >= 0
        val v = (if (active) viewFor(root) else if (typingRoot >= 0) viewFor(typingRoot) else null)
        active = false; typingRoot = -1; byX11 = false; x11Wanted = false; x11Gen++
        byHandRoot = -1; handHiddenRoot = -1; pendingTyping = 0
        x11Spot = null; nestedSpot = null; cursorRect = null
        editable.clear(); linuxText = ""; linuxCursor = 0; lastPreedit = null; echoes.reset(); haveSurrounding = false
        if (had) { stateChanged(); v?.let { imm(it.context).restartInput(it); (it as? KestrelView)?.keepVisible(null) } }
    }

    /** Android's keyboard or its toolbar is showing in the Kestrel window that has the focus (what another window had is not asked). */
    fun keyboardShowing(): Boolean = if (pc()) focusedRoot in pcOpenRoots else focusedRoot in shownIn

    /** [keyboardShowing], or a keyboard the person opened by hand that Android reports no inset for (the hardware-keyboard toolbar): a three-finger swipe down still closes it. */
    fun keyboardCloseable(): Boolean = focusedRoot.let { r ->
        if (pc()) return@let kb(r)?.isCloseable == true
        // a field the pop-up opened a keyboard for counts too, unless the person hid it (or the pop-up is off and nothing opened it)
        keyboardUp(r) || (wantsEditor(r) && auto && handHiddenRoot != r)
    }

    /** The window whose keyboard was hidden by hand ([hideKeyboard]) and not opened again since, or -1. */
    @Volatile private var handHiddenRoot = -1

    /** The keyboard (or the hardware-keyboard toolbar) of window [r] is up: Android reports its inset, or the person opened it by hand and Android reports none. */
    private fun keyboardUp(r: Int) = r in shownIn || byHand(r)

    /** Hides Android's keyboard or toolbar (and typing mode) of the focused window; the key row follows. */
    fun hideKeyboard() {
        handHiddenRoot = focusedRoot
        if (pc()) kb(focusedRoot)?.trigger(PcKeyboardPolicy.T.SWIPE_DOWN)
        for (r in listOf(focusedRoot, typingRoot).filter { it >= 0 }.distinct()) {
            shownIn.remove(r); fullIn.remove(r)
            if (byHandRoot == r) byHandRoot = -1
            endTyping(r)
            val v = viewFor(r) ?: continue
            imm(v.context).hideSoftInputFromWindow(v.windowToken, 0)
            v.windowInsetsController?.hide(android.view.WindowInsets.Type.ime())
            (v as? KestrelView)?.keepVisible(null)
        }
        publish()
    }

    /** The Kestrel window with Android's focus (0: the desktop). */
    @Volatile var focusedRoot = 0
        private set
    /** Typing mode was opened by an X11 app's text focus (kestrel-xim), not by hand. */
    @Volatile private var byX11 = false
    /** The window the PC keyboard opened in for an X11 text area: its end closes that one. */
    private var x11Root = 0

    /**
     * An X11 app's text area gained or lost focus (kestrel-xim): the keyboard opens in
     * typing mode for the focused Kestrel window (what is typed reaches the app as key presses),
     * or closes again if it was opened that way. A text-input field (Wayland apps) has priority.
     */
    fun x11Focus(focused: Boolean) {
        main.post {
            val gen = ++x11Gen
            if (focused) {
                x11Wanted = true
                // a nested KDE's caret of the field before is kept until KWin places the panel for this one (the same
                // place sends nothing new), unless a press placed it; an X11 spot is not known yet
                x11Spot = nestedSpot
                placeAtPress(typingRoot.takeIf { it >= 0 } ?: focusedRoot, newField = true)
                // a new X11 window gets Android's focus a moment after its text focus (its own
                // Android window in DeX): opened then by windowFocused(), or here if the focused
                // window already is the one
                main.postDelayed({ if (gen == x11Gen && x11Wanted) openForX11(focusedRoot) }, 300)
            } else {
                // a moment's grace: focus moving between two text areas is out then in
                main.postDelayed({
                    if (gen != x11Gen) return@postDelayed
                    x11Wanted = false
                    if (pc()) {
                        if (byX11) { byX11 = false; kb(x11Root)?.trigger(PcKeyboardPolicy.T.FIELD_ENDED) }
                        return@postDelayed
                    }
                    val r = typingRoot
                    if (byX11 && r >= 0 && !active) {
                        byX11 = false
                        endTyping(r)
                        viewFor(r)?.let { v -> imm(v.context).hideSoftInputFromWindow(v.windowToken, 0); (v as? KestrelView)?.keepVisible(null) }
                    }
                }, 150)
            }
        }
    }

    /** An X11 text area's cursor (X root coordinates, logical units): kept above the keyboard. */
    fun x11Cursor(x: Int, y: Int) {
        main.post {
            if (!x11Wanted) return@post
            val r = typingRoot.takeIf { it >= 0 } ?: focusedRoot
            val v = viewFor(r) as? KestrelView ?: return@post
            val k = app.kestrel.linux.Compositor.desktopScale(v.context).let { Math.round(it * 4) / 4f }
            // the spot is the text baseline: a line above it, a little below
            val rect = android.graphics.RectF(x * k, (y - 18) * k, (x + 2) * k, (y + 4) * k)
            x11Spot = rect
            if (typingRoot == r && !active) v.keepVisible(rect)
        }
    }
    @Volatile private var x11Spot: android.graphics.RectF? = null
    /** The last caret of a nested KDE field (kestrel-im's overlay panel, through the compositor), in output pixels. */
    @Volatile private var nestedSpot: android.graphics.RectF? = null
    /** The session ended: its last caret says nothing about the next one. */
    fun forgetNestedSpot() { nestedSpot = null }

    /** An X11 or GNOME text area has the focus and its cursor position is not known yet. */
    fun x11SpotPending() = x11Wanted && !active && x11Spot == null

    /** An X11 text area has the focus (kestrel-xim). */
    @Volatile private var x11Wanted = false

    /** A hardware keyboard is attached: typing goes there, no on-screen keyboard. */
    internal fun hardwareKeyboard(v: View): Boolean {
        val c = v.resources.configuration
        return c.keyboard != android.content.res.Configuration.KEYBOARD_NOKEYS &&
            c.hardKeyboardHidden == android.content.res.Configuration.HARDKEYBOARDHIDDEN_NO
    }

    /** Typing mode for an X11 text area in window [r], if it has Android's focus. */
    private fun openForX11(r: Int) {
        if (!ImePolicy.openForNestedField(app.kestrel.linux.Compositor.focusApp?.appId)) return
        val v = viewFor(r) ?: return
        if (pc()) {
            if (active || !v.hasWindowFocus() || !ImePolicy.openOnFieldPc(auto, hardwareKeyboard(v), true)) return
            byX11 = true
            x11Root = r
            kb(r)?.trigger(PcKeyboardPolicy.T.FIELD_TAPPED)
            return
        }
        if (active || typingRoot == r || !v.hasWindowFocus() || hardwareKeyboard(v) || !ImePolicy.openOnField(auto, false)) return
        byX11 = true
        showTyping(v, r, forced = false)
        x11Spot?.let { (v as? KestrelView)?.keepVisible(it) }
    }

    /** A tap in window [r]: a keyboard closed by hand comes back for the focused X11 text area. */
    fun tapped(r: Int) {
        if (ImePolicy.reopenOnTap(auto) && x11Wanted && !active && typingRoot != r) main.postDelayed({
            if (x11Wanted) { placeAtPress(r, newField = false); openForX11(r) }
        }, 150)
    }

    /**
     * A nested desktop's (KDE, GNOME) field in window [r] got the focus ([newField]) or a tap brings the keyboard back to
     * it: the press that did it stands in for the caret until the desktop says where the caret is. The window still
     * holds the caret it was last given, and the keyboard's opening would lift the picture for that one: a field at the
     * top went out of view until the first letter brought its own caret. Without a press, a new field takes what
     * [x11Spot] holds while the keyboard is down; with it up (Tab to the next field) the old caret stays, as dropping it
     * would let the picture fall and rise again.
     */
    private fun placeAtPress(r: Int, newField: Boolean) {
        val v = viewFor(r) as? KestrelView ?: return
        if (!app.kestrel.linux.Compositor.nestedDesktop(v.context)) return
        val press = v.pressSpot()
        if (press != null) x11Spot = press
        if (press != null || (newField && r !in shownIn)) v.keepVisible(x11Spot)
    }
    @Volatile private var x11Gen = 0
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    /** The per-app window that had focus last (typing mode opens there in per-app mode). */
    @Volatile var lastAppWindow = 0
    /** Typing mode asked for window [pendingTyping] before it had focus (honoured for 3 s). */
    @Volatile var pendingTyping = 0
        set(v) { field = v; pendingSince = android.os.SystemClock.uptimeMillis() }
    @Volatile private var pendingSince = 0L

    /** The editor a Kestrel window's view offers while a field of that window is active. */
    /** Typing mode's current editor (null: none yet). */
    private var typing: TypingConnection? = null

    init {
        // a modifier of the key row goes down: the word being composed is committed first, as
        // text (typed after the modifier it would become Ctrl+H, Ctrl+E…), and the keyboard
        // starts over from Linux's text
        StickyMods.beforeHold = {
            val c = connection
            if (active && c != null && BaseInputConnection.getComposingSpanStart(editable) >= 0) {
                c.finishComposingText()
                viewFor(root)?.let { imm(it.context).restartInput(it) }
            }
            val t = typing
            if (!active && typingRoot >= 0 && t != null && t.finishComposingText() && t.hadComposing) {
                viewFor(typingRoot)?.let { imm(it.context).restartInput(it) }
            }
        }
    }

    /**
     * With the key row's modifiers held, what Android's keyboard types is a shortcut (Ctrl+C):
     * the key goes to Linux as a press with them, not into the field (a selection there stays).
     * A word or suggestion of several characters is text: the latched modifiers end first.
     * Returns whether [text] was taken as a shortcut.
     */
    internal fun shortcut(view: View, text: CharSequence, composing: Boolean): Boolean {
        if (!StickyMods.any() || text.isEmpty()) return false
        val s = text.toString()
        val one = s.codePointCount(0, s.length) == 1
        if (!one && !composing) { StickyMods.afterKey(); return false }
        // a composition holds the key just typed at its end
        Compositor.typeText(String(Character.toChars(s.codePointBefore(s.length))))
        StickyMods.afterKey()
        // the keyboard believes it typed into the field: it starts over from Linux's text
        view.post { imm(view.context).restartInput(view) }
        return true
    }

    /**
     * The bubble's Paste: where a field of window [r] is open to the keyboard, [text] is committed the way
     * typed text is (Wayland text input, or typing mode's key presses for an X11 text area). False: no such field,
     * the caller pastes through the selections.
     */
    fun pasteInto(r: Int, text: String): Boolean {
        if (active && r == root) {
            val c = connection ?: return false
            c.commitText(text, 1)
            return true
        }
        if (!active && r == typingRoot) {
            val t = typing ?: return false
            t.commitText(text, 1)
            return true
        }
        return false
    }

    fun createConnection(view: View, r: Int, out: EditorInfo): InputConnection? {
        if (!active && r == typingRoot) {
            out.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            out.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            return TypingConnection(view, r).also { typing = it }
        }
        if (!active || r != root) return null
        out.inputType = inputType()
        out.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_NONE
        out.initialSelStart = Selection.getSelectionStart(editable)
        out.initialSelEnd = Selection.getSelectionEnd(editable)
        if (out.initialSelStart < 0) { Selection.setSelection(editable, editable.length); out.initialSelStart = editable.length; out.initialSelEnd = editable.length }
        return Connection(view).also { connection = it }
    }

    /** text-input v3 content purpose and hint → Android input type. */
    private fun inputType(): Int {
        val secret = hint and (HINT_SENSITIVE or HINT_HIDDEN) != 0
        val noSuggest = if (secret || purpose == PURPOSE_TERMINAL) InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS else 0
        return when (purpose) {
            PURPOSE_DIGITS, PURPOSE_PIN -> InputType.TYPE_CLASS_NUMBER or (if (purpose == PURPOSE_PIN) InputType.TYPE_NUMBER_VARIATION_PASSWORD else 0)
            PURPOSE_NUMBER -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            PURPOSE_PHONE -> InputType.TYPE_CLASS_PHONE
            PURPOSE_URL -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            PURPOSE_EMAIL -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            PURPOSE_PASSWORD -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            PURPOSE_DATE, PURPOSE_TIME, PURPOSE_DATETIME -> InputType.TYPE_CLASS_DATETIME
            else -> InputType.TYPE_CLASS_TEXT or noSuggest or
                (if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else 0) or
                (if (hint and HINT_MULTILINE != 0) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0) or
                (if (hint and HINT_AUTO_CAPITALIZATION != 0) InputType.TYPE_TEXT_FLAG_CAP_SENTENCES else 0)
        }
    }

    /** The text Linux should report back after each update sent (its echo): see [ImeEcho]. */
    private val echoes = ImeEcho()
    /**
     * The field told us its text. Until then (and always for terminals) the local copy is a
     * guess, so deletions go as BackSpace/Delete keys, which every app understands.
     */
    private var haveSurrounding = false

    private fun key(code: Int) {
        val now = android.os.SystemClock.uptimeMillis()
        for (down in intArrayOf(1, 0)) {
            if (root == 0) Compositor.input(Compositor.KEY, code, down, time = now) else Compositor.inputFrom(root, Compositor.KEY, code, down, time = now)
        }
    }

    /** The keyboard moved the cursor (no composition): Linux moves it by arrow keys. */
    private fun moveCursor() {
        val sel = Selection.getSelectionStart(editable)
        if (sel < 0 || BaseInputConnection.getComposingSpanStart(editable) >= 0) return
        val text = editable.toString()
        val from = linuxCursor.coerceIn(0, text.length)
        val to = sel.coerceIn(0, text.length)
        val n = text.codePointCount(minOf(from, to), maxOf(from, to)).coerceAtMost(200)
        repeat(n) { key(if (to < from) KEY_LEFT else KEY_RIGHT) }
        if (n > 0) StickyMods.afterKey()
        linuxCursor = to
    }

    /** Sends Linux the difference between its text and the keyboard's committed text. */
    private fun flush() {
        val cs = BaseInputConnection.getComposingSpanStart(editable)
        val ce = BaseInputConnection.getComposingSpanEnd(editable)
        val all = editable.toString()
        val hasComp = cs in 0 until ce
        val committed = if (hasComp) all.substring(0, cs) + all.substring(ce) else all
        val preedit = if (hasComp) all.substring(cs, ce) else null
        // the changed region, widened to contain Linux's cursor (deletions are around it)
        val old = linuxText
        var p = 0
        while (p < old.length && p < committed.length && old[p] == committed[p]) p++
        // the common start ends at Linux's cursor at most, before the common end is measured
        // (measured first, an unchanged text with the cursor before its end became "replace it
        // all by itself", which put Linux's cursor at the end: cursor keys seemed to do nothing)
        val c = linuxCursor.coerceIn(0, old.length)
        if (p > c) p = c
        var q = 0
        while (q < old.length - p && q < committed.length - p && old[old.length - 1 - q] == committed[committed.length - 1 - q]) q++
        if (old.length - q < c) q = old.length - c
        // keep surrogate pairs whole, on both ends of the changed region
        while (p > 0 && (Character.isLowSurrogate(old.getOrElse(p) { ' ' }) || Character.isLowSurrogate(committed.getOrElse(p) { ' ' }))) p--
        while (q > 0 && (Character.isLowSurrogate(old.getOrElse(old.length - q) { ' ' }) || Character.isLowSurrogate(committed.getOrElse(committed.length - q) { ' ' }))) q--
        val before = old.substring(p, c).toByteArray(Charsets.UTF_8).size
        val after = old.substring(c, old.length - q).toByteArray(Charsets.UTF_8).size
        val insert = committed.substring(p, committed.length - q)
        // the preedit's cursor: the selection inside the composition, in bytes
        val sel = Selection.getSelectionEnd(editable)
        val pc = if (hasComp) all.substring(cs, sel.coerceIn(cs, ce)).toByteArray(Charsets.UTF_8).size else 0
        if (before == 0 && after == 0 && insert.isEmpty() && preedit == lastPreedit) return
        lastPreedit = preedit
        if (!haveSurrounding || purpose == PURPOSE_TERMINAL) {
            // deletions as keys: the field may not know delete_surrounding_text
            repeat(old.codePointCount(p, c).coerceAtMost(200)) { key(KEY_BACKSPACE) }
            repeat(old.codePointCount(c, old.length - q).coerceAtMost(200)) { key(KEY_DELETE) }
            if (before > 0 || after > 0) StickyMods.afterKey()
            Compositor.imeUpdate(0, 0, insert.ifEmpty { null }, preedit, pc, pc)
        } else {
            Compositor.imeUpdate(before, after, insert.ifEmpty { null }, preedit, pc, pc)
            echoes.sent(committed, p + insert.length)
            if (BuildConfig.DEBUG) Log.i("kestrel-keys", "ime-flush before=$before after=$after insert=\"$insert\" preedit=\"${preedit ?: ""}\" pending=${echoes.pending}")
        }
        linuxText = committed
        linuxCursor = p + insert.length
    }
    private var lastPreedit: String? = null

    private fun charIndex(s: String, bytes: Int): Int {
        var n = 0
        var i = 0
        while (i < s.length && n < bytes) {
            val cp = s.codePointAt(i)
            n += String(Character.toChars(cp)).toByteArray(Charsets.UTF_8).size
            i += Character.charCount(cp)
        }
        return i
    }

    /**
     * Typing mode's editor: everything the keyboard writes becomes key presses at once, the
     * composition included (it is typed as it grows and its changes go as BackSpaces and the new
     * tail), so nothing waits for the word to end (late text) and nothing is left to be typed
     * after a key such as Enter (the old word came out in front of the next line).
     */
    class TypingConnection(private val view: View, private val r: Int) : BaseInputConnection(view, false) {
        private val typed = TypedComposition({ n -> repeat(n) { key(14) } }, { t -> Compositor.typeText(t) }, { StickyMods.afterKey() })
        private var composing: String
            get() = typed.composing
            set(v) { typed.composing = v }
        private fun retype(to: String) = typed.retype(to)
        private inline fun <T> logged(method: String, text: CharSequence?, f: () -> T): T {
            val before = composing
            val r = f()
            ImeCallLog.log(this, method, text, before, composing)
            return r
        }

        override fun commitText(text: CharSequence, pos: Int): Boolean = logged("commitText", text) {
            if (!shortcut(view, text, false)) retype(text.toString())
            composing = ""
            true
        }
        override fun setComposingText(text: CharSequence, pos: Int): Boolean = logged("setComposingText", text) {
            if (shortcut(view, text, true)) { composing = text.toString(); true } else { retype(text.toString()); true }
        }
        /** Whether the last [finishComposingText] ended a composition. */
        var hadComposing = false
            private set
        override fun finishComposingText(): Boolean = logged("finishComposingText", null) {
            hadComposing = composing.isNotEmpty()
            composing = ""; true
        }
        override fun deleteSurroundingText(before: Int, after: Int): Boolean = logged("deleteSurroundingText", "$before,$after") {
            composing = ""
            repeat(before.coerceAtMost(100)) { key(14) } // BackSpace
            repeat(after.coerceAtMost(100)) { key(111) } // Delete
            if (before > 0 || after > 0) StickyMods.afterKey()
            true
        }
        /** Code points, and a BackSpace per grapheme cluster of what was composed. */
        override fun deleteSurroundingTextInCodePoints(before: Int, after: Int): Boolean {
            repeat(typed.deleteBack(before.coerceAtMost(100))) { key(14) }
            repeat(after.coerceAtMost(100)) { key(111) }
            if (before > 0 || after > 0) StickyMods.afterKey()
            return true
        }
        // Enter, Tab, arrows, Delete: what was composed is final now. DEL (BackSpace) removes one code point of it.
        override fun sendKeyEvent(event: android.view.KeyEvent): Boolean = logged("sendKeyEvent", "${event.action}/${event.keyCode}") {
            if (event.action == android.view.KeyEvent.ACTION_DOWN) composing = TypedComposition.afterKey(composing, event.keyCode)
            super.sendKeyEvent(event)
        }
        override fun performEditorAction(actionCode: Int): Boolean = logged("performEditorAction", "$actionCode") {
            composing = ""
            key(28) // Enter
            true
        }
        private fun key(code: Int) {
            val now = android.os.SystemClock.uptimeMillis()
            for (down in intArrayOf(1, 0)) {
                if (r == 0) Compositor.input(Compositor.KEY, code, down, time = now) else Compositor.inputFrom(r, Compositor.KEY, code, down, time = now)
            }
        }
    }

    class Connection(private val view: View) : BaseInputConnection(view, true) {
        private var batch = 0
        private var cursorUpdates = 0

        override fun getEditable(): Editable = ImeBridge.editable
        override fun beginBatchEdit(): Boolean { batch++; return true }
        override fun endBatchEdit(): Boolean { if (--batch <= 0) { batch = 0; changed() }; return true }

        private fun changed() {
            if (batch > 0) return
            // a connection left from a field that is gone sends nothing
            if (!active || connection !== this) return
            flush()
            if (BuildConfig.DEBUG && !reportSelection) return
            view.context.getSystemService(InputMethodManager::class.java).updateSelection(view,
                Selection.getSelectionStart(ImeBridge.editable), Selection.getSelectionEnd(ImeBridge.editable),
                getComposingSpanStart(ImeBridge.editable), getComposingSpanEnd(ImeBridge.editable))
            cursorChanged()
        }
        private fun <T> after(r: T): T { changed(); return r }
        /**
         * Sends Linux the keyboard's text now, inside a batch edit too: the keyboard sends the
         * word's end and Enter in one batch, and Linux got the word after the Enter (it then
         * began the next line, in front of the next word).
         */
        private fun syncNow() { val b = batch; batch = 0; try { changed() } finally { batch = b } }

        /** The composition in the keyboard's copy ("" when none). */
        private fun comp(): String {
            val cs = getComposingSpanStart(ImeBridge.editable)
            val ce = getComposingSpanEnd(ImeBridge.editable)
            return if (cs in 0 until ce) ImeBridge.editable.subSequence(cs, ce).toString() else ""
        }
        private inline fun <T> logged(method: String, text: CharSequence?, f: () -> T): T {
            val before = if (BuildConfig.DEBUG) comp() else ""
            val r = f()
            ImeCallLog.log(this, method, text, before, if (BuildConfig.DEBUG) comp() else "")
            return r
        }

        override fun setComposingText(text: CharSequence, pos: Int) = logged("setComposingText", text) { shortcut(view, text, true) || after(super.setComposingText(text, pos)) }
        override fun setComposingRegion(start: Int, end: Int) = logged("setComposingRegion", "$start,$end") { after(super.setComposingRegion(start, end)) }
        override fun commitText(text: CharSequence, pos: Int) = logged("commitText", text) { shortcut(view, text, false) || after(super.commitText(text, pos)) }
        override fun finishComposingText() = logged("finishComposingText", null) { after(super.finishComposingText()) }
        override fun deleteSurroundingText(b: Int, a: Int) = logged("deleteSurroundingText", "$b,$a") { after(super.deleteSurroundingText(b, a)) }
        override fun deleteSurroundingTextInCodePoints(b: Int, a: Int) = logged("deleteSurroundingTextInCodePoints", "$b,$a") { after(super.deleteSurroundingTextInCodePoints(b, a)) }
        // Enter and other keys: the composition is final first (else it is committed after the key, in front of the next text)
        override fun sendKeyEvent(event: android.view.KeyEvent): Boolean {
            if (event.action == android.view.KeyEvent.ACTION_DOWN) {
                if (getComposingSpanStart(ImeBridge.editable) >= 0) super.finishComposingText()
                syncNow()
            }
            val r = super.sendKeyEvent(event)
            if (event.action == android.view.KeyEvent.ACTION_DOWN && event.keyCode == android.view.KeyEvent.KEYCODE_ENTER) enterPressed()
            return r
        }
        override fun performEditorAction(actionCode: Int): Boolean {
            if (getComposingSpanStart(ImeBridge.editable) >= 0) super.finishComposingText()
            syncNow()
            key(28)
            enterPressed()
            return true
        }
        /**
         * Enter was sent: the line the keyboard was editing is over, whatever Linux reports of
         * its text (a terminal reports nothing, a field its text with the new line much later).
         * The keyboard's copy starts empty, or the next word began with the last one, which the
         * keyboard composed again, and the text it replaced in Linux was the line break.
         * Only where Linux does not report the text (terminals, fields without surrounding text):
         * a find bar or URL bar keeps its text after Enter, and its next report decides.
         */
        private fun enterPressed() {
            if (!active || connection !== this) return
            if (haveSurrounding && purpose != PURPOSE_TERMINAL) return
            echoes.reset()
            ImeBridge.editable.clear()
            linuxText = ""; linuxCursor = 0; lastPreedit = null
            Selection.setSelection(ImeBridge.editable, 0, 0)
            view.context.getSystemService(InputMethodManager::class.java).updateSelection(view, 0, 0, -1, -1)
        }
        override fun setSelection(start: Int, end: Int): Boolean {
            val r = super.setSelection(start, end)
            if (active && connection === this) { moveCursor(); changed() }
            return r
        }

        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int) = ExtractedText().apply {
            text = ImeBridge.editable.toString(); startOffset = 0; partialStartOffset = -1; partialEndOffset = -1
            selectionStart = Selection.getSelectionStart(ImeBridge.editable); selectionEnd = Selection.getSelectionEnd(ImeBridge.editable)
        }

        override fun requestCursorUpdates(mode: Int): Boolean {
            cursorUpdates = mode
            if (mode and InputConnection.CURSOR_UPDATE_IMMEDIATE != 0) cursorChanged()
            return true
        }

        /** Tells the keyboard where the cursor is (candidate windows, floating keyboards). */
        fun cursorChanged() {
            val r = cursorRect ?: return
            if (cursorUpdates == 0) return
            val loc = IntArray(2)
            view.getLocationOnScreen(loc)
            val m = Matrix().apply { setTranslate(loc[0].toFloat(), loc[1].toFloat()) }
            val info = CursorAnchorInfo.Builder()
                .setMatrix(m)
                .setSelectionRange(Selection.getSelectionStart(ImeBridge.editable), Selection.getSelectionEnd(ImeBridge.editable))
                .setInsertionMarkerLocation(r.left, r.top, r.bottom, r.bottom, CursorAnchorInfo.FLAG_HAS_VISIBLE_REGION)
                .build()
            view.context.getSystemService(InputMethodManager::class.java).updateCursorAnchorInfo(view, info)
            if (cursorUpdates and InputConnection.CURSOR_UPDATE_MONITOR == 0) cursorUpdates = 0
        }
    }

    // text-input v3 content purposes and hints
    private const val PURPOSE_DIGITS = 2
    private const val PURPOSE_NUMBER = 3
    private const val PURPOSE_PHONE = 4
    private const val PURPOSE_URL = 5
    private const val PURPOSE_EMAIL = 6
    private const val PURPOSE_PASSWORD = 8
    private const val PURPOSE_PIN = 9
    private const val PURPOSE_DATE = 10
    private const val PURPOSE_TIME = 11
    private const val PURPOSE_DATETIME = 12
    private const val PURPOSE_TERMINAL = 13
    private const val HINT_AUTO_CAPITALIZATION = 0x4
    private const val KEY_BACKSPACE = 14
    private const val KEY_DELETE = 111
    private const val KEY_LEFT = 105
    private const val KEY_RIGHT = 106
    private const val HINT_HIDDEN = 0x40
    private const val HINT_SENSITIVE_DATA = 0x80
    private const val HINT_SENSITIVE = HINT_SENSITIVE_DATA
    private const val HINT_MULTILINE = 0x200
}

/**
 * The surface view of a Kestrel window (the desktop or a per-app window): a text editor for
 * Android's keyboard while a Linux field in it is active, otherwise keys go to Linux as keys.
 */
class KestrelView(ctx: Context, private val root: Int) : SurfaceView(ctx) {
    override fun onCheckIsTextEditor() = ImeBridge.wantsEditor(root)
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? = ImeBridge.createConnection(this, root, outAttrs)

    // while a Linux game holds a pointer lock in this window, Android's mouse is captured
    // and its raw movement goes to the compositor
    private val captured = app.kestrel.linux.desktop.InputForwarder(root)
    private val captureListener: () -> Unit = { post { updateCapture() } }

    /** The forwarder of the captured mouse: DesktopActivity sets its drawn-pointer callbacks (Keep pointer in Linux). */
    val capturedInput: app.kestrel.linux.desktop.InputForwarder get() = captured
    /** The drawn pointer took (true) or gave back (false) the mouse. */
    var keptHeld: ((Boolean) -> Unit)? = null

    private fun keepOn() = root == 0 && context.getSharedPreferences("desktop", Context.MODE_PRIVATE).getBoolean(PointerKeep.PREF, false)
    private val keepListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == PointerKeep.PREF) post { updateCapture() }
    }

    /**
     * The picture's transform (zoom, lift, resize) when the touch began, and whether the rest of
     * the touch is being dropped: a touch that began under one transform and goes on under another
     * (the keyboard closing mid-touch removes the zoom or lift) would land on whatever Linux shows
     * under the finger now, such as an icon beneath the keyboard's close button, so Linux
     * gets a cancel and the rest of that touch is ignored.
     */
    private var touchSig = ""
    /** The touch so far is one finger (a second one landing makes it a gesture, not a tap). */
    private var oneFinger = false
    private var touchDropped = false
    private fun transformSig(): String {
        val c = parent as? View ?: this
        return "${c.scaleX},${c.translationY != 0f},${c.height}"
    }

    private var pressX = 0f
    private var pressY = 0f
    private var pressTime = -1L
    private var pressFinger = false

    /**
     * The last press in this window as a caret (a text line around it, this window's pixels) when it is recent enough to
     * be the one that focused a field ([ImePolicy.caretFromPress]), else null.
     */
    fun pressSpot(): android.graphics.RectF? {
        val age = if (pressTime < 0) null else android.os.SystemClock.uptimeMillis() - pressTime
        val trackpad = pressFinger && context.getSharedPreferences("desktop", Context.MODE_PRIVATE)
            .getString(app.kestrel.linux.desktop.QuickActions.PREF_TOUCH, "direct") == "trackpad"
        if (!ImePolicy.caretFromPress(age, trackpad)) return null
        val half = 12 * resources.displayMetrics.density
        return android.graphics.RectF(pressX, pressY - half, pressX + 2, pressY + half)
    }

    private fun dispatchTouch(e: android.view.MotionEvent): Boolean {
        val a = e.actionMasked
        if (a == android.view.MotionEvent.ACTION_DOWN) {
            pressX = e.x; pressY = e.y; pressTime = e.eventTime
            pressFinger = e.getToolType(0) == android.view.MotionEvent.TOOL_TYPE_FINGER
        }
        // a tap (one finger, lifted, not dropped) may bring the keyboard back for an X11 text area; a touch that grew
        // into a two- or three-finger gesture is none (Q1: a three-finger swipe down hid the keyboard, then its
        // first finger's landing opened it again)
        if (a == android.view.MotionEvent.ACTION_POINTER_DOWN) oneFinger = false
        else if (a == android.view.MotionEvent.ACTION_UP && oneFinger && !touchDropped) { oneFinger = false; ImeBridge.tapped(root) }
        if (a == android.view.MotionEvent.ACTION_DOWN) {
            oneFinger = true
            touchSig = transformSig(); touchDropped = false
        } else if (touchDropped) {
            if (a == android.view.MotionEvent.ACTION_UP || a == android.view.MotionEvent.ACTION_CANCEL) touchDropped = false
            return true
        } else if (a != android.view.MotionEvent.ACTION_CANCEL && transformSig() != touchSig) {
            touchDropped = a != android.view.MotionEvent.ACTION_UP
            val c = android.view.MotionEvent.obtain(e)
            c.action = android.view.MotionEvent.ACTION_CANCEL
            super.dispatchTouchEvent(c)
            c.recycle()
            return true
        }
        return super.dispatchTouchEvent(e)
    }

    init {
        setOnCapturedPointerListener { _, e -> captured.capturedPointer(e) }
        captured.viewSize = { width to height }
        // the keyboard opening or closing changes the window's visible frame: slide accordingly
        viewTreeObserver.addOnGlobalLayoutListener { if (caret != null || (parent as? View)?.let { SlideAnim.lift(it).target } != 0f) keepVisible(caret) }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        app.kestrel.linux.Compositor.captureListeners.add(captureListener)
        context.getSharedPreferences("desktop", Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(keepListener)
    }

    /** A mouse press with the setting on and no capture (it was lost, or never granted): ask again. */
    override fun dispatchTouchEvent(e: android.view.MotionEvent): Boolean {
        if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN && e.isFromSource(android.view.InputDevice.SOURCE_MOUSE) &&
            e.getToolType(0) == android.view.MotionEvent.TOOL_TYPE_MOUSE) updateCapture()
        return dispatchTouch(e)
    }

    override fun onDetachedFromWindow() {
        ImeBridge.keyboardShown(root, false)
        app.kestrel.linux.Compositor.captureListeners.remove(captureListener)
        context.getSharedPreferences("desktop", Context.MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(keepListener)
        if (keptNow) { keptNow = false; keptHeld?.invoke(false) }
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) { captured.cancelPad(); ImeBridge.windowFocusLost(root) }
        else rootWindowInsets?.let { ImeBridge.keyboardShown(root, it.isVisible(android.view.WindowInsets.Type.ime()), fullKeyboard(it)) }
        updateCapture()
    }

    // typing mode ends when the user closes the keyboard
    private var imeShown = false
    override fun onApplyWindowInsets(insets: android.view.WindowInsets): android.view.WindowInsets {
        val shown = insets.isVisible(android.view.WindowInsets.Type.ime())
        if (imeShown && !shown) ImeBridge.keyboardHidden(root)
        imeShown = shown
        ImeBridge.keyboardShown(root, shown, fullKeyboard(insets))
        imeBottom = if (shown) insets.getInsets(android.view.WindowInsets.Type.ime()).bottom else 0
        keepVisible(caret)
        return super.onApplyWindowInsets(insets)
    }

    /** The IME inset is a full keyboard's, not the hardware-keyboard toolbar's. */
    private fun fullKeyboard(insets: android.view.WindowInsets) =
        insets.isVisible(android.view.WindowInsets.Type.ime()) &&
            ImePolicy.isFull(insets.getInsets(android.view.WindowInsets.Type.ime()).bottom, resources.displayMetrics.density)

    private var imeBottom = 0
    private var caret: android.graphics.RectF? = null

    fun reslide() = keepVisible(caret)

    /** A caret (or the press standing in for it) is kept in view. */
    fun keepsCaret() = caret != null

    /** Where the picture stops being visible, in screen pixels: the window's bottom less the keyboard and the key row. */
    fun visibleBottomOnScreen(): Float {
        val visible = android.graphics.Rect().also { getWindowVisibleDisplayFrame(it) }
        val rl = IntArray(2).also { rootView.getLocationOnScreen(it) }
        return (minOf(visible.bottom, rl[1] + rootView.height - imeBottom) - KeyRow.shownHeight(this)).toFloat()
    }

    private var liftHoldSince = 0L
    private var liftHoldLast = 0L
    private var liftHoldDue = false
    /**
     * Lift mode: true while a new lift is held back for 300 ms (asks come only when something changes, so one more
     * than 150 ms after the last starts a new wait), then the wait's own re-check decides.
     */
    private fun liftHold(on: Boolean): Boolean {
        if (!on) { liftHoldSince = 0L; liftHoldDue = false; return false }
        val now = android.os.SystemClock.uptimeMillis()
        if (liftHoldDue) { liftHoldDue = false; return false }
        if (liftHoldSince == 0L || now - liftHoldLast > 150) { liftHoldSince = now; postDelayed({ liftHoldDue = true; reslide() }, 300) }
        liftHoldLast = now
        return true
    }

    /**
     * Keeps the text cursor of the active field ([rect], this window's pixels; null: none) above
     * the on-screen keyboard: the window's content slides up just enough while the keyboard
     * covers it (Linux keeps its size, as with Android's adjustPan), and back when it closes.
     * Touch positions stay right: they are relative to the moved content.
     */
    fun keepVisible(rect: android.graphics.RectF?) {
        caret = rect
        val content = parent as? View ?: this
        when (KeyRow.mode(this)) {
            // zoomed out: all of the picture is in view
            "zoom" -> { slide(content, 0f, whole = true); return }
            // lifted only as far as the cursor needs (none when the keyboard doesn't cover it); the whole covered height when the cursor isn't known
            "lift" -> {
                val by = KeyRow.liftBy(this)
                // the cursor keeps 24 dp (and the camera cutout) between it and the top of the screen
                val safeTop = rootWindowInsets?.displayCutout?.safeInsetTop ?: 0
                // an X11 or GNOME text area whose cursor spot has not arrived yet (GNOME Shell 50 reports it after
                // the first edit, not when the field gets the focus): nothing lifts until it does, so a field at
                // the top is never lifted off the screen; the spot then brings the lift in, if it is needed
                // the keyboard's insets flap when it opens (up, and down again 20 ms later): lifting at once showed the whole
                // picture jump for one frame (a flash in KDE's start menu), so a new lift waits a moment and goes only if it stays
                val hold = rect == null && by > 0f && SlideAnim.lift(content).target == 0f && liftHold(true)
                if (rect != null || by <= 0f) liftHold(false)
                val shift = when {
                    hold -> 0f
                    rect == null && ImeBridge.x11SpotPending() -> 0f
                    by <= 0f || rect == null -> by.coerceAtLeast(0f)
                    else -> CursorSlide.liftFor(by, rect.top, rect.bottom, content.height.toFloat(), 24 * resources.displayMetrics.density + safeTop, 16 * resources.displayMetrics.density)
                }
                slide(content, -shift)
                return
            }
        }
        // the cursor is below the shrunk picture (a window placed low): nothing can slide it into view, so the picture lifts (full size) instead
        if (rect != null && (imeBottom > 0 || KeyRow.shownHeight(this) > 0) && KeyRow.shrinks(this) && rect.top > content.height) {
            KeyRow.fallbackToLift(this)
            return
        }
        // where the keyboard starts: the bottom of the window's visible frame, which Android
        // computes without the keyboard (the view's own insets are not reliable in a DeX window:
        // its frame may consume them, and the stored ones lag behind a closing keyboard)
        val visible = android.graphics.Rect().also { getWindowVisibleDisplayFrame(it) }
        val loc = IntArray(2)
        content.getLocationOnScreen(loc)
        val contentTop = loc[1] - content.translationY.toInt() // without the current slide
        val rl = IntArray(2).also { rootView.getLocationOnScreen(it) }
        val windowBottom = minOf(visible.bottom, rl[1] + rootView.height - imeBottom)
        val keyboardTop = windowBottom - contentTop - KeyRow.shownHeight(this)
        // the host shrinks above the keyboard and the row, so its bottom is the visible bottom then
        val visibleBottom = minOf(keyboardTop, content.height).toFloat()
        // slides only while the on-screen keyboard or the key row is up (a floating keyboard covers nothing
        // of the picture's bottom, but the key row under it still does)
        val open = imeBottom > 0 || KeyRow.shownHeight(this) > 0
        val shift = if (open && rect != null) CursorSlide.shift(rect.top, rect.bottom, visibleBottom, 24 * resources.displayMetrics.density, content.height.toFloat()) else 0f
        slide(content, -shift)
    }

    private var shownInset = -1 to -1

    /**
     * Slides the picture to [y] (0 or less) and tells the compositor which part of the desktop's picture is then out
     * of view, above the window and under the keyboard and key row (the window switcher is placed in the rest). [whole]:
     * all of it is in view (zoomed out).
     */
    private fun slide(content: View, y: Float, whole: Boolean = false) {
        SlideAnim.lift(content).to(y)
        if (root != 0) return
        var top = 0
        var bottom = 0
        if (!whole) {
            val lift = -y.coerceAtMost(0f)
            val loc = IntArray(2).also { content.getLocationOnScreen(it) }
            val contentTop = loc[1] - content.translationY // without the current slide
            top = lift.toInt()
            bottom = (contentTop - lift + height - visibleBottomOnScreen()).toInt().coerceAtLeast(0)
        }
        if (shownInset != top to bottom) {
            shownInset = top to bottom
            app.kestrel.linux.Compositor.setSwitcherInset(top, bottom)
        }
    }

    /** Kestrel's own panel, menu or failure screen is over the picture: the mouse is Android's then (set by the activity). */
    var uiOver: () -> Boolean = { false }
    fun refreshCapture() = updateCapture()

    private fun updateCapture() {
        val lock = app.kestrel.linux.Compositor.captureRoot == root
        val want = PointerKeep.wantCapture(keepOn(), root == 0, hasWindowFocus(), lock, uiOver())
        if (want && !hasPointerCapture()) requestPointerCapture()
        // also while a request is still pending (granted later, it would outlive the lock)
        else if (!want) { captured.cancelPad(); releasePointerCapture() }
        noteKept(want && hasPointerCapture() && !lock)
    }

    /** The drawn pointer holds the mouse (capture held for the setting, no Linux lock) or not; tells the activity on a change. */
    private var keptNow = false
    private fun noteKept(on: Boolean) {
        if (on == keptNow) return
        keptNow = on
        keptHeld?.invoke(on)
    }

    override fun onPointerCaptureChange(hasCapture: Boolean) {
        super.onPointerCaptureChange(hasCapture)
        if (!hasCapture) captured.cancelPad()
        val lock = app.kestrel.linux.Compositor.captureRoot == root
        val want = PointerKeep.wantCapture(keepOn(), root == 0, hasWindowFocus(), lock, uiOver())
        // granted after it was no longer wanted
        if (hasCapture && !want) { releasePointerCapture(); noteKept(false); return }
        if (hasCapture) {
            if (!lock && PointerKeep.mode(false) == PointerKeep.Mode.DRAWN) {
                noteKept(true)
                keptMessage(PointerKeep.KEPT_MESSAGE)
            } else noteKept(false)
            return
        }
        // Android ended it while a Linux lock still wants it (the user took the pointer back): the lock ends too,
        // so the pointer is never stuck. For the setting alone only the loss is noted: capture is asked for again
        // on the next focus gain and the next mouse press
        noteKept(false)
        if (lock && hasWindowFocus()) app.kestrel.linux.Compositor.captureLost()
    }

    /** A toast that shows for 3 seconds. */
    private fun keptMessage(text: String) {
        lastToast?.cancel()
        val t = android.widget.Toast.makeText(context.applicationContext, text, android.widget.Toast.LENGTH_LONG)
        lastToast = t
        t.show()
        postDelayed({ if (lastToast === t) { t.cancel(); lastToast = null } }, 3000)
    }
    private var lastToast: android.widget.Toast? = null
}

/**
 * A keyboard composition typed into Linux as it grows (typing mode): [retype] makes what Linux
 * got read `to` by [backspace]-ing the part that differs and [type]-ing the new tail.
 */
class TypedComposition(private val backspace: (Int) -> Unit, private val type: (String) -> Unit, private val typedSomething: () -> Unit = {}) {
    /** The composition, already typed. */
    var composing = ""

    companion object {
        /** What is left of [composing] after a key: BackSpace takes one code point, Enter, Tab, arrows and Delete end it, any other key leaves it. */
        fun afterKey(composing: String, keyCode: Int): String = when (keyCode) {
            android.view.KeyEvent.KEYCODE_DEL -> if (composing.isEmpty()) "" else composing.substring(0, composing.offsetByCodePoints(composing.length, -1))
            android.view.KeyEvent.KEYCODE_ENTER, android.view.KeyEvent.KEYCODE_NUMPAD_ENTER, android.view.KeyEvent.KEYCODE_TAB,
            android.view.KeyEvent.KEYCODE_FORWARD_DEL,
            android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
            android.view.KeyEvent.KEYCODE_DPAD_UP, android.view.KeyEvent.KEYCODE_DPAD_DOWN,
            android.view.KeyEvent.KEYCODE_MOVE_HOME, android.view.KeyEvent.KEYCODE_MOVE_END,
            android.view.KeyEvent.KEYCODE_PAGE_UP, android.view.KeyEvent.KEYCODE_PAGE_DOWN -> ""
            else -> composing
        }
    }

    /**
     * The keyboard deletes [codePoints] code points before the cursor: takes them off the end of the
     * composition, whole grapheme clusters at a time, and returns the BackSpaces to send (one per
     * cluster, as a text field takes it; what lies beyond the composition counts one per code point).
     */
    fun deleteBack(codePoints: Int): Int {
        val take = codePoints.coerceAtMost(composing.codePointCount(0, composing.length))
        val cut = composing.offsetByCodePoints(composing.length, -take)
        val bi = java.text.BreakIterator.getCharacterInstance()
        bi.setText(composing)
        var n = 0
        var end = composing.length
        while (end > 0 && end > cut) { end = bi.preceding(end); n++ }
        composing = composing.substring(0, end)
        return n + (codePoints - take)
    }

    fun retype(to: String) {
        var p = 0
        while (p < composing.length && p < to.length && composing[p] == to[p]) p++
        while (p > 0 && p < composing.length && Character.isLowSurrogate(composing[p])) p--
        val del = composing.codePointCount(p, composing.length)
        if (del > 0) backspace(del.coerceAtMost(100))
        val add = to.substring(p)
        if (add.isNotEmpty()) type(add)
        if (del > 0 || add.isNotEmpty()) typedSomething()
        composing = to
    }
}


/**
 * What the pop-up setting ("Open the keyboard when a text field is tapped") decides,
 * without Android.
 */
object ImePolicy {
    /** An IME inset taller than this is a full keyboard; the hardware-keyboard toolbar is lower. */
    const val FULL_DP = 120

    /**
     * A text field got focus or its window did: ask Android to show the keyboard. With a hardware
     * keyboard the ask is still made (Android keeps the keyboard away and may show its toolbar);
     * the setting decides, and [tapped]: a Wayland field must have been enabled right after a press
     * on its app (a game's text input, enabled at start, raises no keyboard). X11 text areas and
     * typing mode pass true (kestrel-xim and the person ask for those).
     */
    @Suppress("UNUSED_PARAMETER")
    fun openOnField(auto: Boolean, hardwareKeyboard: Boolean, tapped: Boolean = true): Boolean = auto && tapped

    /**
     * A nested desktop's input method (KDE's kestrel-im) says a text field has the focus, but not whose: when the app in
     * front is a Windows program ([frontApp] is Wine's app id, the program's .exe name), the keyboard does not open by
     * itself, nor on the next tap. Wine enables a field for every window that takes the keyboard (a game, the next page of
     * an installer); the keyboard is then opened by hand.
     */
    fun openForNestedField(frontApp: String?): Boolean = frontApp?.lowercase()?.endsWith(".exe") != true

    /** A press this recent (ms) is what gave a field its focus. */
    const val TAP_FOCUS_MS = 1500L

    /**
     * Whether a newly focused field is placed at the press that focused it ([pressAgeMs] ago, null: none) until its app
     * or desktop says where its caret is: a nested desktop's (KDE moves kestrel-im's panel there, GNOME Shell 50 tells it
     * after the first edit), and a browser's on Kestrel's own display (Firefox's empty address bar tells after the first
     * letter, Chromium's never). Without it the lift went by the caret of the field before, or by the whole keyboard's
     * height, and took a field at the top out of view. A finger in trackpad mode ([trackpadFinger]) clicks where the
     * pointer is, not where it landed: no press stands in then.
     */
    fun caretFromPress(pressAgeMs: Long?, trackpadFinger: Boolean = false): Boolean =
        !trackpadFinger && pressAgeMs != null && pressAgeMs in 0..TAP_FOCUS_MS

    /** A field's reported caret of height [heightPx] says where the field is (an empty one does not). */
    fun caretReported(heightPx: Int): Boolean = heightPx > 0

    /** The PC keyboard opens by itself for a field the pop-up asked for, never while a hardware keyboard is in use. */
    fun openOnFieldPc(auto: Boolean, hardwareKeyboard: Boolean, tapped: Boolean = true): Boolean = auto && tapped && !hardwareKeyboard

    /**
     * The field ended: the keyboard closes with it only with the pop-up on and when it was not
     * opened by hand. Otherwise it stays, and typing goes on as key presses.
     */
    fun closeOnBlur(auto: Boolean, byHand: Boolean): Boolean = auto && !byHand

    /** A tap in a window brings back a keyboard that was hidden by hand (X11 text areas). */
    fun reopenOnTap(auto: Boolean): Boolean = auto

    /** The switch went on: open for a field already active, in a focused window, when no hardware keyboard is attached. */
    fun openOnEnable(fieldActive: Boolean, windowFocused: Boolean, hardwareKeyboard: Boolean): Boolean =
        fieldActive && windowFocused && !hardwareKeyboard

    /** [insetPx] is a full keyboard's height. */
    fun isFull(insetPx: Int, density: Float): Boolean = insetPx > FULL_DP * density
}

/**
 * Which of the field's reports of its text (echoes) answer our updates. Every update sent leaves the text Linux should
 * report once it has applied it. A report equal to the text expected after an update is the echo of the earliest such
 * update: it and the older ones are consumed, and it is applied only when it was the latest. Anything else is Linux
 * changing the text itself and is applied, which also drops the updates still waiting. A client that reports once per
 * update, twice, late or not at all (Chromium's address bar) therefore never leaves a stale count behind. An update
 * whose echo has not come within [MAX_AGE_MS] is forgotten: a report that late is Linux's own change (a field cleared
 * after a typed a, backspace, a whose echoes came as one report must not be taken for an echo of the older updates).
 */
class ImeEcho(private val clock: () -> Long = { android.os.SystemClock.uptimeMillis() }) {
    private val expected = ArrayDeque<Triple<String, Int, Long>>()
    /** Updates sent whose echo has not been seen. */
    val pending: Int get() = expected.size

    /** An update was sent; Linux's text will be [text] with the cursor at [cursor] (chars). */
    fun sent(text: String, cursor: Int) {
        expected.addLast(Triple(text, cursor, clock()))
        while (expected.size > MAX_PENDING) expected.removeFirst()
    }

    /**
     * A report of [text] with the cursor at [cursor] came: whether it is to be applied. It answers the earliest update
     * with that text (identical updates, such as repeated preedits, are echoed one by one); [currentText] and
     * [currentCursor] are what Linux's text is taken to be now, and a report equal to them is never Linux's own change.
     */
    fun received(text: String, cursor: Int, currentText: String, currentCursor: Int): Boolean {
        val old = clock() - MAX_AGE_MS
        while (expected.isNotEmpty() && expected.first().third < old) expected.removeFirst()
        val i = expected.indexOfFirst { it.first == text && it.second == cursor }
        if (i < 0) {
            if (text == currentText && cursor == currentCursor) return true // a late duplicate: nothing changed
            expected.clear(); return true
        }
        repeat(i + 1) { expected.removeFirst() }
        return expected.isEmpty()
    }

    fun reset() = expected.clear()

    private companion object {
        const val MAX_PENDING = 16
        /** An echo comes within a few frames; this is well above the slowest client and under the 3 s a typing request waits. */
        const val MAX_AGE_MS = 1000L
    }
}

/** Debug builds: one `kestrel-keys` line per call the keyboard (or the debug hook) makes on an editor connection. */
internal object ImeCallLog {
    fun log(conn: Any, method: String, text: CharSequence?, before: String, after: String) {
        if (!BuildConfig.DEBUG) return
        val kind = if (conn is ImeBridge.TypingConnection) "typing" else "field"
        android.util.Log.i("kestrel-keys", "ime-call $kind@${System.identityHashCode(conn).toString(16)} ${Thread.currentThread().name} " +
            "$method \"${text ?: ""}\" composing \"$before\" -> \"$after\"")
    }
}
