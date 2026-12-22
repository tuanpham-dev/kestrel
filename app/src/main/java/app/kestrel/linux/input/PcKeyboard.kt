package app.kestrel.linux.input

import app.kestrel.linux.pad.Pads
import android.app.Activity
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.PointF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import app.kestrel.linux.Compositor
import app.kestrel.linux.ui.Theme

/**
 * One window's PC keyboard: owns the keys' view, the per-finger key state and
 * the open / hidden state ([PcKeyboardPolicy]). It is the frame's [KeyboardFrame.Router], so the
 * fingers on the keys never reach the picture, and every key goes to Linux through [KeyRow.key]. The
 * solid Full layout takes the bottom of the window like Android's keyboard does ([extraBottom]), and
 * the picture resizes, zooms or lifts above it; see-through, phone landscape and the Game layout
 * ([passThrough]) are drawn over the picture, which keeps its size and takes the touches between keys.
 * The strip ([PcStrip]) sits above the keys, the bubble ([PcBubble]) stands in for them while it is
 * the state. Main thread only.
 */
class PcKeyboard(
    private val activity: Activity,
    private val frame: KeyboardFrame,
    private val row: KeyRow,
    val root: Int,
) : KeyboardFrame.Router {
    private val d = activity.resources.displayMetrics.density
    private val prefs: SharedPreferences = activity.getSharedPreferences("desktop", Context.MODE_PRIVATE)
    val view = PcKeyboardView(activity)
    private val phone = !PcLayouts.isTablet(activity)
    private val strip = PcStrip(activity, phone)
    /** The strip over the keys, in one column at the bottom of the frame (the top in the Game layout). */
    private val box = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val bubble = PcBubble(activity)
    /** The resize handle on the keys' top edge (typing layouts, solid or phone landscape; not the Game layout, see-through or the bubble). */
    private val grip = PcResizeGrip(activity)
    /** The key previews over the window, on top of everything the keyboard draws. */
    private val preview = PcKeyPreview(activity)
    private val clipboard = activity.getSystemService(ClipboardManager::class.java)
    /** A card, the quick panel or the quick menu is over the picture: the overlaying keyboard steps aside ([suspend]). */
    private var suspended = false

    var state = PcKeyboardPolicy.S.HIDDEN
        private set

    // --- the Game layout's gamepad
    private val pad = GamePadView(activity)
    private val handle = PadHandle(activity)
    private val padHandler = Handler(Looper.getMainLooper())
    /** This window's Undo steps, per layout: the documents before each of its own changes. */
    private val history = PadHistory()
    /** Where the finger landed and which control it landed on, for each pointer in Edit mode (a drag starts from it). */
    private class Landed(val id: String, val x: Float, val y: Float, val cx: Float, val cy: Float)
    private val landed = HashMap<Int, Landed>()
    /** Edit mode: where each finger is now, the fingers that may still be a tap on a control, the ones on the picture, and the bar button each holds. */
    private val lastAt = HashMap<Int, PointF>()
    private val tapOk = HashSet<Int>()
    private val onPicture = HashSet<Int>()
    private val barDown = HashMap<Int, String>()
    private val padState = GamePadState(8 * d, 12 * d) { padEffect(it) }
    /** The strip is dropped down under the handle (the Game layout's strip is a handle until tapped). */
    private var stripDown = false
    private val fold = Runnable { stripDown = false; apply() }
    /** The stick each finger holds in play (pointer id to control id): two sticks follow their own fingers. */
    private val stickPtr = HashMap<Int, String>()
    private val longPress = HashMap<Int, Runnable>()
    private val repeat = object : Runnable {
        override fun run() {
            if (!padState.hasRepeat()) return
            padState.repeatTick(SystemClock.uptimeMillis())
            padHandler.postDelayed(this, 50)
        }
    }
    private val edit = GamePadEdit(
        activity, frame,
        { if (phone) PcLayouts.PHONE else if (frame.width / d >= 960) PcLayouts.TABLET_NAV else PcLayouts.TABLET },
        { id, a -> padChanged(id, a) },
        { id -> padRemove(id) },
        { id -> PadRepo.current.items.firstOrNull { it.id == id }?.origin != null },
        { id -> padReset(id) },
        { id, sh -> sheetChange { PadDocs.setShape(it, id, sh) } },
        { pad.highlight = null; endVisit(); coverChanged(); onChange() },
    )
    /** The customizer's cards (the Add picker, the layout list and its cards). While one is up the strip does not fold. */
    private val cards: PadCards = PadCards(activity, frame) { coverChanged(); if (stripDown && !editing && !covered()) restartFold(); onChange() }
    /** The layout as it was when the open sheet was opened: everything changed in one visit is one Undo step. */
    private var visitBefore: PadDoc? = null

    /** Called after the state changed: Back is registered or not, the key row and the quick panel follow. */
    var onChange: () -> Unit = {}

    private val keys = PcKeyState(
        { code, down -> KeyRow.key(root, code, down) },
        StickyModsFor(root),
        { SystemClock.uptimeMillis() },
    )
    /** The key under each finger, for drawing it pressed. */
    private val pressed = HashMap<Int, Placed>()
    /** Touch event time to the key's send, of the last key downs (ms), for the debug `state` command. */
    private val delays = ArrayDeque<Long>()

    private val stripActions = object : PcStrip.Actions {
        override fun paste() {
            if (covered()) return
            val text: String? = try { clipboard?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(activity)?.toString() } catch (e: Exception) { null }
            if (!text.isNullOrEmpty()) Compositor.paste(text)
        }
        override fun layout() { if (covered()) return; prefs.edit().putString(PcPrefs.LAYOUT, if (game()) "full" else "game").apply() }
        override fun see() { if (covered()) return; prefs.edit().putBoolean(PcPrefs.SEE, !this@PcKeyboard.see()).apply() }
        override fun edit() { if (!covered()) editMode(!editing) }
        override fun resetAll() { if (covered()) return; edit.confirmReset { change { PadDocs.resetAll(it) } }; coverChanged(); onChange() }
        override fun android() { if (covered()) return; prefs.edit().putString(PcPrefs.KIND, PcPrefs.KIND_ANDROID).apply() }
        override fun bubble() { if (covered()) return; trigger(PcKeyboardPolicy.T.STRIP_BUBBLE) }
        override fun hide() { if (covered()) return; trigger(PcKeyboardPolicy.T.STRIP_HIDE) }
        override fun layouts() { if (game() && open() && !covered()) padLayouts() }
        override fun add() { if (editing && !covered()) padAdd() }
        override fun undo() { if (editing && !covered()) padUndo() }
    }

    init {
        view.fnState = { keys.fnState }
        keys.onChange = { view.invalidate() }
        // TalkBack's click on a key is a whole tap: down, then up
        view.onTapKey = { p ->
            val t = SystemClock.uptimeMillis()
            Haptics.tick(view, Haptics.Kind.KEY)
            keys.down(A11Y_ID, p.key, t)
            keys.up(A11Y_ID, t)
            view.announceChanged()
        }
        pad.state = padState
        pad.visibility = View.GONE
        pad.see = see()
        pad.tablet = !phone
        // the saved layout drives the touches too, not only the drawing (a new window or a restart would send the defaults)
        PadRepo.init(prefs)
        showDoc(PadRepo.current)
        pad.onMoved = { id, fx, fy -> padMoved(id, fx, fy) }
        pad.onResized = { unit, g -> padResized(unit, g) }
        pad.onA11yAction = { c, what -> padA11yAction(c, what) }
        pad.stripBox = { stripBoxDp() }
        pad.onTapControl = { c -> padTapByA11y(c) }
        frame.addView(pad, 1, FrameLayout.LayoutParams(-1, -1))
        handle.visibility = View.GONE
        handle.onTap = { showStrip() }
        frame.addView(handle, FrameLayout.LayoutParams(handle.widthPx(), handle.heightPx(), Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        strip.onTouched = { if (stripDown && !editing) restartFold() }
        box.visibility = View.GONE
        box.addView(strip, LinearLayout.LayoutParams(-1, strip.heightPx()))
        box.addView(view, LinearLayout.LayoutParams(-1, -2))
        frame.addView(box, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        // the handle follows the box's top edge (the box grows and shrinks from the bottom)
        grip.visibility = View.GONE
        grip.onStep = { up -> stepHeight(up) }
        frame.addView(grip, FrameLayout.LayoutParams(grip.widthPx(), grip.heightPx(strip.heightPx()), Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        box.addOnLayoutChangeListener { _, _, top, _, _, _, _, _, _ -> grip.translationY = top.toFloat() }
        bubble.visibility = View.GONE
        frame.addView(bubble, FrameLayout.LayoutParams(bubble.sizePx(), bubble.sizePx(), Gravity.TOP or Gravity.START))
        frame.addView(preview, FrameLayout.LayoutParams(-1, -1))
        strip.actions = stripActions
        bubble.onTap = { trigger(PcKeyboardPolicy.T.BUBBLE_TAP) }
        bubble.onDropped = { fx, fy -> prefs.edit().putString(bubbleKey(), "%.4f,%.4f".format(java.util.Locale.ROOT, fx, fy)).apply() }
        frame.router = this
        frame.childTakes = { x, y -> takes(x, y) }
        frame.sizeListener = { w, h -> sized(w, h) }
        Theme.listen(activity) {
            view.retheme(it); strip.retheme(it); bubble.retheme(it); grip.retheme(it); preview.retheme(it); pad.retheme(it); handle.retheme(it); refreshScrim(it)
            // an open card or sheet is opened again in the new theme, in the same state
            cards.retheme(it); edit.retheme(it)
        }
        frame.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
                prefs.registerOnSharedPreferenceChangeListener(prefsListener)
                clipboard?.addPrimaryClipChangedListener(clipListener)
                all += this@PcKeyboard
                PadRepo.addListener(padListener)
                // a change made while this window was away
                if (pad.doc != PadRepo.current) padListener.padsChanged(null, true, null)
                if (frame.width > 0) sized(frame.width, frame.height)
                // a configuration change Android restarts the window for (the font size) keeps the keyboard as it was
                carried.remove(root)?.takeIf { SystemClock.uptimeMillis() - it.second < CARRY_MS }?.let { (s, _) ->
                    if (state == PcKeyboardPolicy.S.HIDDEN && s != PcKeyboardPolicy.S.HIDDEN) { state = s; apply() }
                }
            }

            override fun onViewDetachedFromWindow(v: View) {
                v.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
                prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
                clipboard?.removePrimaryClipChangedListener(clipListener)
                padHandler.removeCallbacksAndMessages(null)
                if (activity.isChangingConfigurations && state != PcKeyboardPolicy.S.HIDDEN) carried[root] = state to SystemClock.uptimeMillis()
                edit.close(notify = false)
                endVisit()
                cards.close(notify = false)
                coverChanged()
                releaseHeld()
                all -= this@PcKeyboard
                PadRepo.removeListener(padListener)
                PadRepo.hold(this@PcKeyboard, false)
                ImeBridge.pcOpenChanged(root, false)
            }
        })
    }

    private fun open(s: PcKeyboardPolicy.S = state) = s == PcKeyboardPolicy.S.OPEN_AUTO || s == PcKeyboardPolicy.S.OPEN_HAND

    /** Open (by itself or by hand), not the bubble. */
    val isOpen: Boolean get() = open()
    /** Open or the bubble: a swipe down or the Keyboard item closes it. */
    val isCloseable: Boolean get() = state != PcKeyboardPolicy.S.HIDDEN

    private fun see() = prefs.getBoolean(PcPrefs.SEE, false)
    private fun game() = prefs.getString(PcPrefs.LAYOUT, PcPrefs.DEFAULT_LAYOUT) == "game"
    private fun layoutId() = if (game()) PcKeyboardPolicy.GAME_ID else view.layout.id

    /** Drawn over the picture, which takes the touches between keys: see-through, phone landscape and the Game layout. */
    fun passThrough(): Boolean = PcKeyboardPolicy.passThrough(see(), layoutId())

    /** The keys and strip are stepped aside now ([suspend]); the bubble too, wherever it is. */
    private fun suspendedNow() = suspended && (state == PcKeyboardPolicy.S.BUBBLE || passThrough())

    private fun ctx() = PcKeyboardPolicy.Ctx(
        auto = ImeBridge.auto,
        hardwareKeyboard = ImeBridge.hardwareKeyboard(view),
        solidFull = PcKeyboardPolicy.fullKeyboard(see(), layoutId()),
    )

    /** Back is the keyboard's: it is a solid full keyboard and open. */
    fun backTakes(): Boolean = PcKeyboardPolicy.backTakes(state, ctx()) || (game() && open() && (editing || edit.isOpen || cards.isOpen))

    /** The height the solid keyboard takes at the bottom of the window (0: hidden, or the bubble). */
    fun extraBottom(): Int = if (open() && !passThrough() && box.visibility == View.VISIBLE) strip.heightPx() + view.wantedHeight() else 0

    /** Applies [t] to the state (see [PcKeyboardPolicy]). */
    fun trigger(t: PcKeyboardPolicy.T) {
        // Back first closes a card or the assign sheet, then clears the selection, then leaves Edit mode (customizer "Back in Edit mode")
        if (t == PcKeyboardPolicy.T.BACK && game() && (editing || edit.isOpen || cards.isOpen)) {
            when {
                cards.isOpen -> cards.back()
                edit.isOpen -> edit.close()
                pad.selected != null -> pad.selected = null
                else -> editMode(false)
            }
            return
        }
        val next = PcKeyboardPolicy.next(state, t, ctx())
        if (next == state) return
        val was = open()
        if (editing) editMode(false)
        // out of the open states: what this window's keyboard holds is released (before the state changes: it is still open)
        if (was && !open(next)) releaseHeld()
        state = next
        apply()
    }

    private fun apply() {
        ImeBridge.pcOpenChanged(root, open())
        val game = game()
        if (editing && !(game && open())) editMode(false)
        if (stripDown && !(game && open())) { stripDown = false; padHandler.removeCallbacks(fold) }
        val pass = passThrough()
        val shown = open() && !suspendedNow()
        // the gamepad went (the keyboard closed, the Full layout): a card over it goes too (the layout list in play)
        if (cards.isOpen && !(shown && game)) { cards.close(notify = false); coverChanged(); if (stripDown && !editing) restartFold() }
        // in the Game layout the strip is a handle until it is tapped; Edit mode keeps it down
        box.visibility = if (shown && (!game || stripDown || editing)) View.VISIBLE else View.GONE
        view.visibility = if (shown && !game) View.VISIBLE else View.GONE
        pad.visibility = if (shown && game) View.VISIBLE else View.GONE
        handle.visibility = if (shown && game) View.VISIBLE else View.GONE
        grip.visibility = if (shown && !game && !see()) View.VISIBLE else View.GONE
        if (grip.visibility != View.VISIBLE) endResize(cancel = true)
        pad.see = see()
        val lp = box.layoutParams as FrameLayout.LayoutParams
        val g = if (game) Gravity.TOP else Gravity.BOTTOM
        val top = if (game) (24 * d).toInt() else 0
        if (lp.gravity != g || lp.topMargin != top) { lp.gravity = g; lp.topMargin = top; box.layoutParams = lp }
        view.alphaMode = pass
        preview.alphaMode = pass
        if (!shown || game) preview.clear()
        // see-through over the full keyboard has a faint scrim under the strip and keys
        refreshScrim()
        refreshStrip()
        bubble.visibility = if (state == PcKeyboardPolicy.S.BUBBLE && !suspendedNow()) View.VISIBLE else View.GONE
        placeBubble()
        row.update()
        padWanted()
        onChange()
        ImeBridge.pcStateChanged()
    }

    /**
     * The box under the strip and keys: the keyboard colour while solid (the strip sits on it), a faint
     * scrim for see-through over the full keyboard, nothing for phone landscape's halves and the Game layout.
     */
    private fun refreshScrim(t: Theme.Tokens = Theme.tokens(activity)) {
        box.setBackgroundColor(when {
            game() || view.layout.id == PcKeyboardPolicy.PHONE_LAND_ID -> Color.TRANSPARENT
            !see() -> t.kbd
            t.dark -> Color.argb(0x59, 10, 13, 16)
            else -> Color.argb(0x59, 220, 224, 229)
        })
    }

    /** This window has the focus (again): the clipboard may have changed while it did not, so Paste is refreshed. */
    fun windowFocused() { refreshStrip() }

    private fun refreshStrip() {
        val cur = PadRepo.current
        strip.update(see = see(), game = game(), editing = editing, canPaste = clipHasText(), alphaMode = passThrough(), layoutName = cur.name, canUndo = history.canUndo(cur.id))
    }

    private fun clipHasText(): Boolean = try {
        clipboard?.primaryClipDescription?.hasMimeType("text/*") == true
    } catch (e: Exception) { false }

    /** The window lost its focus: the name card holds back no later key up (its key went up elsewhere). */
    private val focusListener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { has -> if (!has) cards.focusLost() }
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { refreshStrip() }

    /** Edit mode of the Game layout: the controls are outlined and named, nothing is sent, a long press opens the assign sheet. */
    private var editing = false

    fun editMode(on: Boolean) {
        val want = on && game() && open()
        if (editing == want) return
        editing = want
        cancelLongPresses()
        pad.cancelDrag(); clearFingers()
        if (want) {
            padState.releaseAll()
            padState.editing = true
            stickPtr.clear(); pad.clearThumbs()
            padHandler.removeCallbacks(fold)
            stripDown = true
        } else {
            edit.close(notify = false)
            endVisit()
            cards.close(notify = false)
            coverChanged()
            padState.editing = false
            pad.highlight = null
            if (stripDown) restartFold()
        }
        pad.editing = want
        refreshStrip()
        PadRepo.hold(this, editing || covered())
        apply()
    }

    private fun showStrip() {
        stripDown = true
        if (!editing) restartFold()
        apply()
    }

    private fun restartFold() {
        padHandler.removeCallbacks(fold)
        padHandler.postDelayed(fold, FOLD_MS)
    }

    /** Forgets what every finger was doing in Edit mode (a drag or resize in progress is dropped by the caller). */
    private fun clearFingers() {
        landed.clear(); lastAt.clear(); tapOk.clear(); onPicture.clear(); barDown.clear()
        pad.barPressed = null
    }

    /** The assign sheet (or the reset confirmation) or a card covers the frame: what lies under it takes no TalkBack action. */
    private fun covered() = edit.isOpen || cards.isOpen

    /**
     * A sheet or card came or went: while one is up the gamepad's nodes and the strip's pills are hidden from the screen reader
     *, so only the card can be reached.
     */
    private fun coverChanged() {
        // a layout must not change under an open card or while it is edited because another app came to the front
        PadRepo.hold(this, editing || cards.isOpen || edit.isOpen)
        val v = if (covered()) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        pad.importantForAccessibility = v
        box.importantForAccessibility = v
        handle.importantForAccessibility = v
        grip.importantForAccessibility = if (covered()) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    private fun cancelLongPresses() {
        for (r in longPress.values) padHandler.removeCallbacks(r)
        longPress.clear()
    }

    // --- the gamepad's effects and assignments

    private fun padSend(kind: Int, a: Int = 0, b: Int = 0, x: Float = 0f, y: Float = 0f) {
        val now = SystemClock.uptimeMillis()
        if (root == 0) Compositor.input(kind, a, b, x, y, now) else Compositor.inputFrom(root, kind, a, b, x, y, now)
    }

    private fun padEffect(e: GamePadState.Effect) {
        when (e) {
            is GamePadState.Effect.KeyDown -> KeyRow.key(root, e.code, true)
            is GamePadState.Effect.KeyUp -> KeyRow.key(root, e.code, false)
            is GamePadState.Effect.ButtonDown -> padSend(Compositor.POINTER_BUTTON, e.button, 1)
            is GamePadState.Effect.ButtonUp -> padSend(Compositor.POINTER_BUTTON, e.button, 0)
            is GamePadState.Effect.PadButton -> Pads.screenButton(e.code, e.down)
            is GamePadState.Effect.PadStick -> Pads.screenStick(e.right, e.x, e.y)
            is GamePadState.Effect.Motion -> padSend(Compositor.POINTER_RELATIVE, x = e.dx, y = e.dy)
            is GamePadState.Effect.Tap -> padTap(e.x, e.y)
            GamePadState.Effect.Repaint -> pad.invalidate()
            GamePadState.Effect.Tick -> Haptics.tick(pad, Haptics.Kind.KEY)
        }
    }

    /** A short touch of the look area is a tap on the picture: a touch down and up at that point, as a finger would give. */
    private fun padTap(x: Float, y: Float) {
        val content = frame.getChildAt(0)
        val pt = floatArrayOf(x - content.left, y - content.top)
        val inv = Matrix()
        if (content.matrix.invert(inv)) inv.mapPoints(pt)
        if (frame.contentTouching) {
            // a finger of the user's is on the picture: a second touch would turn it into a gesture, so the tap is a click
            padSend(Compositor.POINTER_MOTION, x = pt[0], y = pt[1])
            padSend(Compositor.POINTER_BUTTON, PAD_BTN_LEFT, 1)
            padSend(Compositor.POINTER_BUTTON, PAD_BTN_LEFT, 0)
            return
        }
        // down and up in one frame, so nothing is left pending if the keyboard goes away
        padSend(Compositor.TOUCH, 0, PAD_TOUCH_ID, pt[0], pt[1])
        padSend(Compositor.TOUCH, 2, PAD_TOUCH_ID)
        padSend(Compositor.TOUCH_FRAME)
    }

    /** The layout whose controller could not be made was told about ([padWanted]). */
    private var padTold: String? = null

    /** A shown layout with controller buttons has its controller in Linux before the first press, as games look for one at their start. */
    private fun padWanted() {
        if (!open() || !game() || !PadDocs.usesPad(pad.doc)) { padTold = null; return }
        if (Pads.showScreen() || padTold == pad.doc.id) return
        padTold = pad.doc.id
        android.widget.Toast.makeText(activity, "Linux could not get a controller. Use a layout with keys, or restart Linux.", android.widget.Toast.LENGTH_LONG).show()
    }

    /** [doc] is drawn and drives the touches. */
    private fun showDoc(doc: PadDoc) {
        pad.doc = doc
        padState.assigns = PadDocs.assigns(doc)
        padWanted()
    }

    /**
     * The saved layouts changed: every window shows the current one. In play what is held is released first; a
     * change another window made (or a reset) closes an open sheet and drops this window's Undo steps of that layout.
     */
    private val padListener = object : PadRepo.Listener {
        override fun padsChanged(docId: String?, currentChanged: Boolean, by: Any?) {
            val mine = by === this@PcKeyboard || ownDelete
            history.heard(docId, by, this@PcKeyboard, PadRepo.layouts)
            // another window changed the layout under an open sheet: its visit is no Undo step here (the steps were emptied)
            if (!mine && visitBefore != null && (docId == null || docId == visitBefore?.id)) visitBefore = null
            val cur = PadRepo.current
            refreshStrip()
            // another window's change (a new layout, a rename, a delete, a switch) closes an open card here: its rows would be stale
            if (!mine && cards.isOpen) cards.close()
            if (cur == pad.doc) return
            if (!editing) { padState.releaseAll(); stickPtr.clear(); pad.clearThumbs() }
            pad.cancelDrag()
            // another layout: the selection belongs to the old one
            if (cur.id != pad.doc.id) pad.selected = null
            showDoc(cur)
            // a sheet for a control that may have changed is closed, a card too; Edit mode stays. A switch of layout ends the visit.
            if (!mine && edit.isOpen) edit.close()
            if (currentChanged && edit.isOpen) edit.close()
        }
    }

    /** Undo: the last step of this window on the current layout comes back, under the layout's current name (a rename is no step). */
    private fun padUndo() {
        val id = PadRepo.current.id
        val snap = history.undo(id) ?: return
        PadRepo.edit(id, this) { cur -> snap.copy(name = cur.name) }
        refreshStrip()
    }

    /** This window changes the current layout: one Undo step, unless nothing changed. */
    private fun change(f: (PadDoc) -> PadDoc) {
        val old = PadRepo.current
        val new = f(old)
        if (new == old) return
        history.push(old.id, old)
        PadRepo.edit(old.id, this) { new }
    }

    /** A change from the open sheet: while a sheet visit runs it is saved without its own Undo step ([endVisit] makes the one step). */
    private fun sheetChange(f: (PadDoc) -> PadDoc) {
        val b = visitBefore
        if (b == null || b.id != PadRepo.current.id) { change(f); return }
        PadRepo.edit(b.id, this) { f(it) }
    }

    /** The sheet's visit ended (Done, Remove, Back, a tap outside, Edit mode left, the window suspended or gone, a switch): one Undo step when it changed something. */
    private fun endVisit() {
        val b = visitBefore ?: return
        visitBefore = null
        val now = PadRepo.layouts.firstOrNull { it.id == b.id } ?: return
        if (now.copy(name = b.name) != b) history.push(b.id, b)
        refreshStrip()
    }

    // --- the named layouts

    /** This window is deleting a layout ([PadRepo.delete] names no caller): its own list stays up. */
    private var ownDelete = false

    /**
     * The name pill: the layout list. In play everything held, toggled and repeating is released first and the controls take no
     * touches while a card is up; the strip does not fold under it. Edit mode stays as it is (its selection too).
     */
    private fun padLayouts() {
        cancelLongPresses()
        pad.cancelDrag(); clearFingers()
        if (!editing) {
            padState.releaseAll()
            padHandler.removeCallbacks(repeat)
            stickPtr.clear(); pad.clearThumbs()
        }
        padHandler.removeCallbacks(fold)
        openLayoutList()
        coverChanged()
        onChange()
    }

    private fun openLayoutList() {
        val all = PadRepo.layouts
        layoutActions.app() // starts the look-up of its name for the row menus
        cards.openList(all, PadRepo.current.id, all.size < PadStore.MAX_LAYOUTS, editing && strip.resetHidden, layoutActions)
    }

    private val layoutActions = object : PadCards.ListActions {
        override fun use(id: String) { PadRepo.use(id, this@PcKeyboard) }

        override fun create(name: String, start: PadRepo.Start) {
            val names = PadRepo.layouts.map { it.name }
            val made = PadRepo.create(PadStore.uniqueName(name, names), start, this@PcKeyboard)
            cards.close()
            if (made != null) PadRepo.use(made.id, this@PcKeyboard)
        }

        override fun duplicate(id: String) {
            PadRepo.duplicate(id, this@PcKeyboard)
            reopen()
        }

        override fun rename(id: String, name: String) {
            val names = PadRepo.layouts.filter { it.id != id }.map { it.name }
            PadRepo.rename(id, PadStore.uniqueName(name, names), this@PcKeyboard)
            reopen()
        }

        override fun delete(id: String) {
            ownDelete = true
            try { PadRepo.delete(id) } finally { ownDelete = false }
            history.clear(id)
            refreshStrip()
            reopen()
        }

        override fun saveFile(id: String) = PadFileActivity.save(activity, id)

        override fun openFile() = PadFileActivity.open(activity)

        override fun app(): Pair<String, String>? {
            // the desktop itself (its panel, its icons) is no app
            val f = app.kestrel.linux.Compositor.focusApp?.takeIf { it.appId.isNotEmpty() && !it.appId.startsWith("desktop:") } ?: return null
            val sys = app.kestrel.linux.session.SessionService.stateSystem ?: app.kestrel.linux.session.Paths(activity).system
            return f.appId to app.kestrel.linux.desktop.AppNames.short(activity, sys, f)
        }

        override fun ownLayout(id: String, on: Boolean) {
            val (appId, name) = app() ?: return
            PadRepo.assignApp(appId, name, if (on) id else null, this@PcKeyboard)
            reopen()
        }

        override fun resetAll() {
            if (!editing) return
            edit.confirmReset { change { PadDocs.resetAll(it) } }
            coverChanged(); onChange()
        }

        /** Back to the list, with what the repository holds now (the list may have been closed by the change). */
        private fun reopen() {
            if (!(game() && open()) || suspendedNow()) { cards.close(); return }
            padHandler.removeCallbacks(fold)
            openLayoutList()
            coverChanged(); onChange()
        }
    }

    /**
     * A hardware key on its way to Linux ([app.kestrel.linux.desktop.InputForwarder.keyHook]): while the layout name card is up it
     * types there and nothing reaches Linux; null for a key Android keeps (volume, power, media). False otherwise.
     */
    fun nameKey(event: android.view.KeyEvent): Boolean? = cards.hardKey(event)

    // --- Add

    /** Edit mode's Add: the picker, its kinds disabled with their reasons at the limits. */
    private fun padAdd() {
        // a finger held on a control must not open its sheet, drag or select under the card
        cancelLongPresses()
        pad.cancelDrag(); clearFingers()
        val doc = PadRepo.current
        val reasons = AddKind.values().associateWith { PadDocs.canAdd(doc, it, if (it == AddKind.ROW) 2 else 0) }
        pad.selected = null
        cards.openAdd(reasons, { n -> PadDocs.canAdd(PadRepo.current, AddKind.ROW, n) }) { k, n, v -> padAddPicked(k, n, v) }
        coverChanged()
        onChange()
    }

    /**
     * [kind] was picked: it is added at the free place nearest the frame's centre (the look area: the centre below the strip), at its
     * default size, else at the minimum size, saved for this arrangement in one Undo step, and selected; a button's sheet opens
     *. With no room nothing changes and the hint line says so.
     */
    private fun padAddPicked(kind: AddKind, count: Int, vertical: Boolean) {
        if (!editing) return
        val (w, h) = frameDp()
        val arr = pad.arrangement()
        val old = PadRepo.current
        val (doc2, uid) = PadDocs.add(old, kind, count, vertical)
        if (uid.isEmpty()) return
        val laid = PadGeometry.controls(doc2, w, h, !phone).controls
        fun at(doc: PadDoc) = PadGeometry.controls(doc, w, h, !phone).controls.filter { (it.group ?: it.id) == uid }
        val placed = laid.filter { (it.group ?: it.id) == uid }
        if (placed.isEmpty()) { pad.flashHint("No room. Remove or shrink a control first."); return }
        // its place, with the frame's default size; when it only fitted at the minimum size, that size is saved too
        val g0 = PadGeometry.unitGeom(doc2, laid, arr, uid, w, h, forResize = false) ?: return
        var doc3 = PadDocs.setGeom(doc2, arr, uid, g0)
        val m = placed.first()
        val atMin = m.kind != Kind.LOOK && m.size * minOf(w, h) <= (if (m.kind == Kind.STICK) 88f else GamePadLayout.MIN_DP) + 0.5f
        if (atMin || !same(at(doc3), placed)) {
            val g1 = PadGeometry.unitGeom(doc2, laid, arr, uid, w, h, forResize = true) ?: return
            doc3 = PadDocs.setGeom(doc2, arr, uid, g1)
        }
        change { doc3 }
        pad.selected = uid
        if (kind == AddKind.BUTTON) openSheet(uid)
    }

    private fun same(a: List<Control>, b: List<Control>): Boolean =
        a.size == b.size && a.zip(b).all { (x, y) -> x.id == y.id && Math.abs(x.x - y.x) < 1e-3f && Math.abs(x.y - y.y) < 1e-3f && Math.abs(x.size - y.size) < 1e-3f }

    private fun frameDp() = Math.round(frame.width / d) to Math.round(frame.height / d)

    /** The dropped-down strip's rectangle in dp (null while it is not down): a dragged control may not lie on it. */
    private fun stripBoxDp(): PadBox? {
        if (box.visibility != View.VISIBLE) return null
        val top = PadMove.STRIP_TOP
        return PadBox(0f, top, frame.width / d, top + strip.heightPx() / d)
    }

    /**
     * A unit (a control or a whole group) was dropped with its centre at ([fx], [fy]): that centre is saved for this arrangement, for a
     * group with its formation's pitch; a size it had saved stays.
     */
    private fun padMoved(id: String, fx: Float, fy: Float) {
        val (w, h) = frameDp()
        val arr = pad.arrangement()
        val laid = pad.rects().map { it.c }
        change { d -> PadDocs.setGeom(d, arr, id, (PadGeometry.unitGeom(d, laid, arr, id, w, h, forResize = false) ?: Geom(fx, fy)).copy(x = fx, y = fy)) }
    }

    /** A resize ended: unit [unit]'s size (and the place its fixed corner gives) is saved for this arrangement. */
    private fun padResized(unit: String, g: Geom) {
        val arr = pad.arrangement()
        change { PadDocs.setGeom(it, arr, unit, g) }
    }

    /** TalkBack's actions on the selected unit: Make larger / smaller by a tenth within the limits, Assign, Remove. */
    private fun padA11yAction(c: Control, what: String) {
        if (covered()) return
        val unit = c.group ?: c.id
        when (what) {
            "larger", "smaller" -> {
                val (w, h) = frameDp()
                val arr = pad.arrangement()
                val laid = pad.rects().map { it.c }
                val g = PadGeometry.step(PadRepo.current, laid, unit, if (what == "larger") 1.1f else 1f / 1.1f, w, h, stripBoxDp()) ?: return
                change { PadDocs.setGeom(it, arr, unit, g) }
            }
            "assign" -> if (c.group == null) openSheet(c.id)
            "remove" -> { pad.selected = null; change { PadDocs.remove(it, unit) } }
        }
    }

    private fun padChanged(id: String, a: Assign) {
        sheetChange { PadDocs.setAssign(it, id, a) }
    }

    /** The sheet's Remove: the control, or its whole group, goes; the sheet's visit ends with it (one Undo step). */
    private fun padRemove(id: String) {
        sheetChange { PadDocs.remove(it, id) }
        pad.highlight = null
        endVisit()
    }

    /**
     * "Reset to default": action, shape and place back to the Gamepad default, beside it when another control lies there now. A
     * member of a default group keeps its place in the group and gets its default action. Gives the control's assignment after it.
     */
    private fun padReset(id: String): Assign? {
        val (w, h) = frameDp()
        sheetChange { d ->
            val r = PadGeometry.resetPlaced(d, id, w, h, !phone, stripBoxDp())
            val item = d.items.firstOrNull { it.id == id }
            val def = item?.origin?.let { GamePadStore.DEFAULTS[it] }
            if (r == d && item?.group != null && def != null) PadDocs.setAssign(d, id, def) else r
        }
        return PadRepo.current.items.firstOrNull { it.id == id }?.assign
    }

    private fun openSheet(id: String) {
        val c = pad.rectOf(id)?.c ?: return
        // the other fingers' long presses, drags and taps end here: none of them may act under the sheet
        cancelLongPresses()
        pad.cancelDrag(); clearFingers()
        endVisit()
        visitBefore = PadRepo.current
        pad.highlight = id
        edit.open(c, pad.assigns[id] ?: Assign())
        coverChanged()
        onChange()
    }

    private fun padTapByA11y(c: Control) {
        if (covered()) return
        // Edit mode: a double tap selects the control's unit; its actions are on the node
        if (editing) { pad.selected = c.group ?: c.id; return }
        val p = pad.rectOf(c.id) ?: return
        val t = SystemClock.uptimeMillis()
        padState.down(A11Y_ID, c, p.cx, p.cy, t, p.cx, p.cy, minOf(p.w, p.h) / 2)
        padState.up(A11Y_ID, t)
        pad.announceChanged()
    }

    /** The quick panel, the quick menu or a card came ([on]) or went: what is drawn over the picture steps aside (solid mode: nothing, the panel sits above it). */
    fun suspend(on: Boolean) {
        if (suspended == on) return
        if (on) {
            val card = cards.isOpen
            edit.close(notify = false); endVisit(); cards.close(notify = false); coverChanged(); editMode(false)
            // a card in play had stopped the strip's fold (padLayouts)
            if (card && stripDown && !editing) restartFold()
        }
        val before = suspendedNow()
        if (on && (passThrough() || state == PcKeyboardPolicy.S.BUBBLE)) releaseHeld()
        suspended = on
        if (suspendedNow() != before) apply()
    }


    // --- the bubble ------------------------------------------------------------------------

    private fun bubbleKey() = if (frame.width > frame.height) PcPrefs.BUBBLE_L else PcPrefs.BUBBLE_P

    private fun placeBubble() {
        if (frame.width <= 0 || bubble.isDragging) return
        val (fx, fy) = PcPrefs.parseBubble(prefs.getString(bubbleKey(), null))
        bubble.place(fx, fy, frame.width, frame.height)
    }

    /** True when a finger at ([x], [y]) of the frame is on a strip button or the bubble: they take their own touches. */
    private fun takes(x: Float, y: Float): Boolean {
        if (bubble.contains(x, y)) return true
        // the assign sheet's layer and a card's cover the whole frame
        if (edit.isOpen || cards.isOpen) return true
        if (handle.visibility == View.VISIBLE && x >= handle.left && x < handle.right && y >= handle.top && y < handle.bottom) return true
        return box.visibility == View.VISIBLE && strip.hits(x - box.left - strip.left, y - box.top - strip.top)
    }

    /**
     * Everything this keyboard holds is released: its fingers, its Fn latch and the modifiers it
     * sent for its window. Only while it is open or a finger is on it; a closed keyboard owns nothing
     * (the key row's modifiers are the key row's).
     */
    fun releaseHeld(keepEdit: Boolean = false, keepFn: Boolean = false) {
        // the gamepad's keys, buttons and toggles go too; a leaving Edit mode closes its sheet
        padState.releaseAll()
        stickPtr.clear(); pad.clearThumbs()
        cancelLongPresses()
        pad.cancelDrag(); clearFingers()
        if (editing && !keepEdit) editMode(false)
        preview.clear()
        if (!open() && pressed.isEmpty()) return
        keys.releaseAll(keepFn)
        if (pressed.isNotEmpty()) { pressed.clear(); view.setPressed(emptySet()) }
    }

    /** The frame was laid out: the layout is picked again for its size. Fn's latch or lock stays across it (a rotation, Q2). */
    private fun sized(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        releaseHeld(keepFn = true)
        // a card in play goes too (Edit mode's went with it above): none stays at the width it was opened for
        if (cards.isOpen) {
            cards.close(notify = false)
            coverChanged()
            if (stripDown && !editing) restartFold()
            onChange()
        }
        relayout(w, h)
        placeBubble()
        row.update()
    }

    private fun deviceSmallestDp(): Int = PcLayouts.displaySmallestDp(activity)

    private fun relayout(w: Int = frame.width, h: Int = frame.height) {
        if (w <= 0) return
        val l = PcLayouts.pick(deviceSmallestDp(), Math.round(w / d), Math.round(h / d), prefs.getBoolean(PcPrefs.SPLIT, false))
        // this orientation's height: a preset, or a dragged one kept within this window's limits (nothing saved by clamping)
        val global = prefs.getString(PcPrefs.HEIGHT, PcPrefs.DEFAULT_HEIGHT) ?: PcPrefs.DEFAULT_HEIGHT
        val saved = PcResize.effective(prefs.getString(PcResize.key(w > h), null), global)
        if (resizing == null) {
            view.heightSetting = if (PcResize.isPreset(saved)) saved else global
            view.customRowDp = PcResize.custom(saved)?.let { PcResize.clamp(it, PcResize.limits(l, h / d, strip.heightPx() / d, PcKeyboardPolicy.passThrough(see(), if (game()) PcKeyboardPolicy.GAME_ID else l.id))) }
        }
        grip.stateDescription = when (saved) { "s" -> "Small"; "m" -> "Medium"; "l" -> "Large"; else -> "Custom" }
        if (l !== view.layout) {
            view.layout = l; view.resetA11yFocus()
            // a size change picked another layout: it may be drawn over the picture now (phone landscape), and the
            // keys' height changed while the frame was being laid out, so it is laid out and applied again after
            frame.post { view.requestLayout(); apply() }
        }
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            PcPrefs.KIND -> frame.post { kindChanged() }
            PcPrefs.SEE -> frame.post { releaseHeld(keepEdit = true); relayout(); apply() }
            PcPrefs.HEIGHT, PcPrefs.HEIGHT_P, PcPrefs.HEIGHT_L, PcPrefs.SPLIT, PcPrefs.LAYOUT -> frame.post { releaseHeld(); relayout(); apply() }
            PcPrefs.BUBBLE_P, PcPrefs.BUBBLE_L -> {}
        }
    }

    /** Keyboard = PC or Android was chosen: what was open closes, and the other kind opens in its place. */
    private fun kindChanged() {
        val toPc = PcPrefs.isPc(prefs)
        // Android's side first: its keyboard closes and its input connection ends, in both directions
        val androidWasUp = ImeBridge.kindChanged()
        val focusedHere = ImeBridge.focusedRoot == root && frame.hasWindowFocus()
        val pcWasOpen = state != PcKeyboardPolicy.S.HIDDEN
        trigger(PcKeyboardPolicy.T.KIND_CHANGED)
        if (!focusedHere) return
        if (toPc && androidWasUp) trigger(PcKeyboardPolicy.T.SWIPE_UP)
        else if (!toPc && pcWasOpen) ImeBridge.showByHand(root)
    }

    // --- the resize handle ------------------------------------------------------------------

    /** A drag of the handle in progress: where it landed (frame px), the row height then (dp), whether it passed the slop. */
    private class Resize(val y: Float, val row: Float, var moved: Boolean = false, var edge: Int = 0)
    private var resizing: Resize? = null
    /** The time of the last plain tap on the handle (a second one soon after resets the height to Medium). */
    private var gripTapAt = 0L
    private val touchSlop = android.view.ViewConfiguration.get(activity).scaledTouchSlop
    private val doubleTapMs = android.view.ViewConfiguration.getDoubleTapTimeout().toLong()

    private fun heightKey() = PcResize.key(frame.width > frame.height)

    /** The row-height range for this window now. */
    private fun heightLimits() = PcResize.limits(view.layout, frame.height / d, strip.heightPx() / d, overPicture = passThrough())

    private val gripTouch = object : KeyboardFrame.Grip {
        override fun inGrip(x: Float, y: Float): Boolean {
            if (grip.visibility != View.VISIBLE || !open() || suspendedNow() || covered()) return false
            val top = grip.top + grip.translationY
            return x >= grip.left && x < grip.right && y >= top && y < top + grip.height
        }

        override fun down(y: Float, t: Long) { resizing = Resize(y, view.rowDp()) }

        override fun move(y: Float) {
            val r = resizing ?: return
            if (!r.moved) {
                if (Math.abs(y - r.y) <= touchSlop) return
                r.moved = true
                gripTapAt = 0L
                // the keys move under the fingers: nothing stays held on them (Fn's latch stays)
                releaseHeld(keepFn = true)
            }
            val range = heightLimits()
            val want = PcResize.dragged(view.layout, r.row, (y - r.y) / d)
            val edge = if (want <= range.start) -1 else if (want >= range.endInclusive) 1 else 0
            if (edge != 0 && edge != r.edge) Haptics.tick(grip, Haptics.Kind.HANDLE_DRAG)
            r.edge = edge
            view.customRowDp = PcResize.clamp(want, range)
            // the picture above follows as for a height change from Settings
            row.update()
        }

        override fun up(t: Long, cancel: Boolean) {
            val r = resizing ?: return
            if (r.moved) { endResize(cancel); return }
            resizing = null
            if (cancel) return
            if (gripTapAt != 0L && t - gripTapAt <= doubleTapMs) {
                gripTapAt = 0L
                saveHeight(PcPrefs.DEFAULT_HEIGHT)
            } else gripTapAt = t
        }
    }

    // after the handle's touch object exists (this block runs after the first init)
    init { frame.grip = gripTouch }

    /** Ends a drag of the handle: its height is saved for this orientation, or ([cancel]) the saved one comes back. */
    private fun endResize(cancel: Boolean) {
        val r = resizing ?: return
        resizing = null
        if (!r.moved) return
        if (cancel) { relayout(); row.update(); return }
        saveHeight(PcResize.toSaved(view.layout, view.rowDp()))
    }

    /** Saves [v] (a preset or a row height) as this orientation's height and shows it at once. */
    private fun saveHeight(v: String) {
        prefs.edit().putString(heightKey(), v).apply()
        relayout()
        row.update()
    }

    /** TalkBack's Make taller / Make shorter: the next preset size that way within the limits (or the limit). */
    private fun stepHeight(up: Boolean): Boolean {
        if (grip.visibility != View.VISIBLE || covered()) return false
        val next = PcResize.step(view.layout, view.rowDp(), up, heightLimits()) ?: return false
        releaseHeld(keepFn = true)
        saveHeight(PcResize.toSaved(view.layout, next))
        return true
    }

    // --- the fingers (KeyboardFrame.Router) ----------------------------------------------------

    /**
     * Solid: everything inside the strip and keys (a finger between two keys is still the keyboard's). Over the
     * picture: only a finger on a drawn key; between the keys it reaches Linux.
     */
    override fun claims(x: Float, y: Float): Boolean {
        if (!open() || suspendedNow()) return false
        if (game()) {
            // Edit mode: the whole frame is the keyboard's; else only a drawn control
            if (editing || edit.isOpen || cards.isOpen) return true
            return pad.visibility == View.VISIBLE && pad.hit(x, y) != null
        }
        if (box.visibility != View.VISIBLE) return false
        val bx = x - box.left
        val by = y - box.top
        if (bx < 0 || by < 0 || bx >= box.width || by >= box.height) return false
        if (!passThrough()) return true
        if (game() || view.visibility != View.VISIBLE) return false
        return view.keyAt(bx - view.left, by - view.top, exact = true) != null
    }

    private fun locks() = keys.fnState == 2 || LOCKABLE.any { StickyMods.state(it) == 2 }

    override fun down(id: Int, x: Float, y: Float, t: Long) {
        if (game()) { padDown(id, x, y, t); return }
        if (view.visibility != View.VISIBLE) return
        val p = view.keyAt(x - box.left - view.left, y - box.top - view.top, exact = passThrough()) ?: return
        val locked = locks()
        Haptics.tick(view, Haptics.Kind.KEY)
        // the preview reads the key as it is before the press (a latched Fn or Shift is used up by it)
        if (prefs.getBoolean(PcPrefs.PREVIEW, true) && PreviewRule.shows(p.key, view.fnOn(), game = false)) {
            val ox = box.left + view.left + box.translationX
            val oy = box.top + view.top + box.translationY
            preview.show(id, android.graphics.RectF(ox + p.x, oy + p.y, ox + p.x + p.w, oy + p.y + p.h), view.labelFor(p))
        }
        keys.down(id, p.key, t)
        // a second tap that locks a modifier or Fn ticks as a lock does
        if (!locked && locks()) Haptics.tick(view, Haptics.Kind.KEY_LOCK)
        pressed[id] = p
        view.setPressed(pressed.values.toSet())
        delays.addLast(SystemClock.uptimeMillis() - t)
        if (delays.size > 50) delays.removeFirst()
    }

    override fun up(id: Int, t: Long) {
        if (game()) { padUp(id, t, cancel = false); return }
        preview.lift(id)
        val locked = locks()
        keys.up(id, t)
        if (!locked && locks()) Haptics.tick(view, Haptics.Kind.KEY_LOCK)
        if (pressed.remove(id) != null) view.setPressed(pressed.values.toSet())
    }

    override fun move(id: Int, x: Float, y: Float, t: Long) {
        if (!game()) return
        padState.move(id, x, y, t)
        stickPtr[id]?.let { pad.setThumb(it, PointF(x, y)) }
        if (editing) padEditMove(id, x, y)
    }

    // Edit mode: a finger that leaves the long-press slop before the check fires drags its control, or its whole group;
    // a finger on the handle resizes the selection; one gesture at a time.
    private fun padEditMove(id: Int, x: Float, y: Float) {
        lastAt[id] = PointF(x, y)
        if (pad.resizePointerId() == id) { pad.resizeTo(x, y); return }
        if (pad.dragPointerId() == id) { pad.dragTo(x, y); return }
        barDown[id]?.let { b -> pad.barPressed = if (pad.hitBar(x, y) == b) b else null; return }
        if (pad.dragging || pad.resizing || edit.isOpen || cards.isOpen) return
        val l = landed[id] ?: return
        if (!padState.hasLeft(id)) return
        tapOk.remove(id)
        if (!longPress.containsKey(id)) return
        longPress.remove(id)?.let { padHandler.removeCallbacks(it) }
        if (pad.beginDrag(l.id, id, l.x, l.y)) pad.dragTo(x, y)
    }

    /** Edit mode's touches, in this order: the action bar, the handle, a control, the picture. */
    private fun padEditDown(id: Int, x: Float, y: Float, t: Long) {
        lastAt[id] = PointF(x, y)
        pad.hitBar(x, y)?.let { b -> barDown[id] = b; pad.barPressed = b; return }
        if (pad.onBar(x, y)) return
        if (pad.hitHandle(x, y)) { pad.beginResize(id, x, y); return }
        val p = pad.hit(x, y)
        if (p == null) { onPicture += id; return }
        landed[id] = Landed(p.c.id, x, y, p.cx, p.cy)
        tapOk += id
        padState.down(id, p.c, x, y, t, p.cx, p.cy, minOf(p.w, p.h) / 2)
        // a finger held still sends no move events: the check runs on a timer
        val r = Runnable {
            longPress.remove(id)
            tapOk.remove(id)
            if (pad.dragging || pad.resizing || edit.isOpen || cards.isOpen) return@Runnable
            padState.longPressed(id, SystemClock.uptimeMillis())?.let { openSheet(it) }
        }
        longPress[id] = r
        padHandler.postDelayed(r, 450)
        pad.invalidate()
    }

    private fun padDown(id: Int, x: Float, y: Float, t: Long) {
        // while a control is dragged or resized, other fingers are ignored; under a card (the layout list in play too) the controls take none
        if (pad.dragging || pad.resizing || cards.isOpen) return
        if (editing) { padEditDown(id, x, y, t); return }
        val p = pad.hit(x, y) ?: return
        padState.down(id, p.c, x, y, t, p.cx, p.cy, minOf(p.w, p.h) / 2)
        delays.addLast(SystemClock.uptimeMillis() - t)
        if (delays.size > 50) delays.removeFirst()
        if (p.c.kind == Kind.STICK) { stickPtr[id] = p.c.id; pad.setThumb(p.c.id, PointF(x, y)) }
        if (padState.hasRepeat()) {
            padHandler.removeCallbacks(repeat)
            padHandler.postDelayed(repeat, 50)
        }
        pad.invalidate()
    }

    private fun padUp(id: Int, t: Long, cancel: Boolean) {
        longPress.remove(id)?.let { padHandler.removeCallbacks(it) }
        val l = landed.remove(id)
        val at = lastAt.remove(id)
        val tap = tapOk.remove(id)
        val picture = onPicture.remove(id)
        val bar = barDown.remove(id)
        if (bar != null) {
            pad.barPressed = null
            if (!cancel && at != null && pad.hitBar(at.x, at.y) == bar) padBar(bar)
        }
        if (pad.resizePointerId() == id) { if (cancel) pad.cancelDrag() else pad.endResize() }
        if (pad.dragPointerId() == id) { if (cancel) pad.cancelDrag() else pad.endDrag() }
        if (cancel) padState.cancel(id) else padState.up(id, t)
        stickPtr.remove(id)?.let { pad.setThumb(it, null) }
        if (editing && !cancel) {
            // a tap (no drag, no long press) selects the control's unit; a tap on the picture clears the selection
            if (tap && l != null && !edit.isOpen && !cards.isOpen) pad.selected = pad.unitOfId(l.id)
            else if (picture) pad.selected = null
        }
        pad.invalidate()
    }

    /** A button of the selection's action bar was tapped: Assign opens the control's sheet, Remove takes the unit out. */
    private fun padBar(what: String) {
        val u = pad.selected ?: return
        when (what) {
            "assign" -> if (pad.rectOf(u) != null) openSheet(u)
            "remove" -> { pad.selected = null; change { PadDocs.remove(it, u) } }
        }
    }

    override fun cancel(id: Int) {
        if (game()) { padUp(id, SystemClock.uptimeMillis(), cancel = true); return }
        preview.lift(id)
        keys.cancel(id)
        if (pressed.remove(id) != null) view.setPressed(pressed.values.toSet())
    }

    // --- debug -----------------------------------------------------------------------------

    /** Lines for `KeyboardDebugReceiver`'s `state`: policy state, layout, held keys, modifiers, delay and key rectangles in screen pixels. */
    fun describe(): List<String> {
        val out = ArrayList<String>()
        val loc = IntArray(2).also { view.getLocationOnScreen(it) }
        out += "state $state layout ${view.layout.id} height ${view.heightSetting} root $root fn ${keys.fnState}"
        out += "held ${pressed.values.map { it.key.code }}"
        out += "see ${see()} game ${game()} pass ${passThrough()} extra ${extraBottom()} suspended ${suspendedNow()} editing $editing paste ${clipHasText()}"
        val bl = IntArray(2).also { box.getLocationOnScreen(it) }
        out += "box ${box.visibility == View.VISIBLE} ${bl[0]} ${bl[1]} ${box.width} ${box.height}"
        out += "frame ${frame.width} ${frame.height}"
        if (grip.visibility == View.VISIBLE) {
            val g = IntArray(2).also { grip.getLocationOnScreen(it) }
            val r = heightLimits()
            out += "grip ${g[0]} ${g[1]} ${grip.width} ${grip.height} row ${"%.1f".format(java.util.Locale.ROOT, view.rowDp())} min ${"%.1f".format(java.util.Locale.ROOT, r.start)} max ${"%.1f".format(java.util.Locale.ROOT, r.endInclusive)}"
        }
        if (bubble.visibility == View.VISIBLE) {
            val b = IntArray(2).also { bubble.getLocationOnScreen(it) }
            out += "bubble ${b[0]} ${b[1]} ${bubble.width} ${bubble.height}"
        }
        if (game()) out += "arr ${pad.arrangement()}"
        if (game()) out += "layout ${PadRepo.current.id} ${PadRepo.current.name}"
        out += "edit ${if (editing) "on" else "off"} sheet ${edit.openId ?: if (edit.isOpen) "confirm" else if (cards.isOpen) "card" else "none"}"
        out += cards.describe()
        if (game()) out += pad.describe()
        (edit.pickView() ?: cards.pickView())?.let { pv ->
            val pl = IntArray(2).also { pv.getLocationOnScreen(it) }
            for (p in pv.keys()) if ((p.key.role == Role.KEY || p.key.role == Role.MODIFIER) && (pv !== cards.pickView() || cards.pickShown(p))) out += "pick ${p.key.code} ${pl[0] + p.x.toInt()} ${pl[1] + p.y.toInt()} ${p.w.toInt()} ${p.h.toInt()}"
        }
        out += strip.describe()
        out += preview.describe()
        out += "mods " + listOf(29, 42, 56, 125, 54, 97, 100).joinToString(" ") { "$it=${StickyMods.state(it)}${if (StickyMods.down(it)) "d" else ""}" }
        val s = delays.sorted()
        out += "delay median ${s.getOrNull(s.size / 2) ?: -1} max ${s.lastOrNull() ?: -1} n ${s.size}"
        for (p in view.keys()) {
            val k = p.key
            out += "key ${if (k.role == Role.FN) 0 else k.code} ${loc[0] + p.x.toInt()} ${loc[1] + p.y.toInt()} ${p.w.toInt()} ${p.h.toInt()}"
        }
        return out
    }

    companion object {
        /** The pointer id of a TalkBack click (no finger has it). */
        private const val A11Y_ID = 1001
        /** The touch id of the gamepad's look-area tap (no finger has it). */
        private const val PAD_TOUCH_ID = 1002
        private const val PAD_BTN_LEFT = 0x110
        /** The Game layout's strip folds back to its handle after this long without a touch. */
        private const val FOLD_MS = 4000L
        private val LOCKABLE = listOf(29, 42, 56, 125, 54, 97, 100)

        /** The state of a window's keyboard while Android restarts the window for a configuration change, by root. */
        private val carried = HashMap<Int, Pair<PcKeyboardPolicy.S, Long>>()
        private const val CARRY_MS = 5000L

        /** Controllers of the windows that are attached (the system stop restarts them all). */
        val all = ArrayList<PcKeyboard>()

        /** The controller of the window that [v] is in (null: none). */
        fun of(v: View?): PcKeyboard? = v?.rootView?.findViewWithTag<KeyboardFrame>(KeyboardFrame.TAG)?.keyboard
    }
}
