package app.kestrel.linux.desktop

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.kestrel.linux.Compositor
import app.kestrel.linux.input.TouchpadSettings
import app.kestrel.linux.input.TouchpadTaps

/**
 * Android input → the compositor, for one host window: the desktop (root 0) or a per-app window
 * (its id). Positions are that window's view pixels.
 */
class InputForwarder(private val root: Int) {
    private fun send(kind: Int, a: Int = 0, b: Int = 0, x: Float = 0f, y: Float = 0f, time: Long = 0) {
        // the wheel counts as another input for the Ctrl+Alt chord, as a pointer button does (noteSide)
        if (kind == Compositor.SCROLL) app.kestrel.linux.input.PointerKeep.ctrlAlt.pointerUsed()
        sendRaw(kind, a, b, x, y, time)
    }

    private fun sendRaw(kind: Int, a: Int, b: Int, x: Float, y: Float, time: Long) =
        if (root == 0) Compositor.input(kind, a, b, x, y, time) else Compositor.inputFrom(root, kind, a, b, x, y, time)

    /**
     * Set by the window: a key that would go on to Linux is offered here first (the layout name card types it). True
     * takes it, null leaves it to Android, false lets it go on. The window's key dispatch and the key capture service's shortcuts (Meta,
     * Alt+Tab) both come through [key], so neither gets past it.
     */
    var keyHook: ((KeyEvent) -> Boolean?)? = null

    /** Null: Android should handle the key (volume, power, the system Back gesture). */
    fun key(event: KeyEvent): Boolean? {
        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_POWER -> return null
            // Android's Back (decided in the window, BackRouter) or a mouse's side button (already a button): not a key
            KeyEvent.KEYCODE_BACK -> if (app.kestrel.linux.input.BackRouter.fromKey(event) != app.kestrel.linux.input.BackRouter.KeyBack.KEY) return null
        }
        keyHook?.let { hook -> when (hook(event)) { true -> return true; null -> return null; false -> {} } }
        // Settings → Key mappings (Right Alt → Super and the like), decided on the press
        val own = KeyMap.evdev(event)
        if (root == 0 && own != 0 && event.repeatCount == 0 && (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP)) {
            // Ctrl and Alt pressed and released alone let the pointer go (the keys still reach Linux)
            if (app.kestrel.linux.input.PointerKeep.ctrlAlt.key(own, event.action == KeyEvent.ACTION_DOWN)) onCtrlAlt?.invoke()
        }
        val code = app.kestrel.linux.input.KeyMappings.map(event, own)
        // a key mapped to Nothing is taken and dropped; an unknown key is left to Android
        if (code == 0) return own != 0
        if (event.repeatCount > 0) return true // clients repeat keys themselves
        when (event.action) {
            KeyEvent.ACTION_DOWN -> send(Compositor.KEY, code, 1, time = event.eventTime)
            KeyEvent.ACTION_UP -> {
                send(Compositor.KEY, code, 0, time = event.eventTime)
                // the key row's latched modifiers were for this key
                if (!app.kestrel.linux.input.StickyMods.isModifier(code)) app.kestrel.linux.input.StickyMods.afterKey()
            }
        }
        return true
    }

    /** Android's Back for Linux (BackRouter's TO_LINUX): the key itself; the key row's latched modifiers are neither applied nor released. */
    fun back(time: Long = android.os.SystemClock.uptimeMillis()) = send(Compositor.BACK, time = time)

    /** A mouse side button was sent as 0x113: Android may raise a Back for it, which BackRouter drops for a moment. */
    private fun noteSide(btn: Int) {
        app.kestrel.linux.input.PointerKeep.ctrlAlt.pointerUsed()
        if (btn == 0x113) lastSideButtonMs = android.os.SystemClock.uptimeMillis()
    }

    fun focusLost() {
        chordCancel()
        padTaps?.let { padHandler.removeCallbacks(padTick); padSend(it.event(TouchpadTaps.CANCEL, emptyList(), SystemClock.uptimeMillis())) }
        app.kestrel.linux.input.KeyMappings.clearHeld()
        send(Compositor.FOCUS_LOST, time = android.os.SystemClock.uptimeMillis())
    }

    fun pointer(e: MotionEvent): Boolean {
        // during a carried drag the Android drag delivers positions; the original gesture's own
        // events (including its cancel) must not end the Linux drag
        if (drag != null) return true
        val t = e.eventTime
        if (e.isFromSource(InputDevice.SOURCE_MOUSE) || e.isFromSource(InputDevice.SOURCE_TOUCHPAD) && e.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) {
            // a hardware touchpad seen through Android's own gestures (finger tool type): its tap
            // arrives as DOWN/UP with no button event; a real mouse keeps the path below
            if (e.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER && e.actionMasked != MotionEvent.ACTION_SCROLL) {
                when (e.actionMasked) {
                    MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_HOVER_ENTER,
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL,
                    MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                        send(Compositor.POINTER_MOTION, x = e.x, y = e.y, time = t)
                        val (acts, now) = mouseActions(e.actionMasked, e.buttonState, e.actionButton, padSent)
                        padSent = now
                        for ((btn, down) in acts) { noteSide(btn); send(Compositor.POINTER_BUTTON, btn, if (down) 1 else 0, time = t) }
                    }
                }
                return true
            }
            when (e.actionMasked) {
                MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_HOVER_ENTER,
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP ->
                    send(Compositor.POINTER_MOTION, x = e.x, y = e.y, time = t)
                MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                    send(Compositor.POINTER_MOTION, x = e.x, y = e.y, time = t)
                    val btn = evdevButton(e.actionButton)
                    noteSide(btn)
                    if (btn != 0) mouseButton(e, btn, e.x, e.y, t)
                }
                MotionEvent.ACTION_SCROLL -> send(
                    Compositor.SCROLL, if (e.isFromSource(InputDevice.SOURCE_TOUCHPAD)) 1 else 0,
                    x = e.getAxisValue(MotionEvent.AXIS_HSCROLL), y = e.getAxisValue(MotionEvent.AXIS_VSCROLL), time = t,
                )
            }
            return true
        }
        // the pen, whichever pointer it is
        val penIndex = (0 until e.pointerCount).firstOrNull { e.getToolType(it).let { t -> t == MotionEvent.TOOL_TYPE_STYLUS || t == MotionEvent.TOOL_TYPE_ERASER } }
        if (penIndex != null && e.pointerCount == 1) {
            stylus(e, e.getToolType(penIndex) == MotionEvent.TOOL_TYPE_ERASER)
            return true
        }
        if (e.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) || e.isFromSource(InputDevice.SOURCE_STYLUS)) {
            // raw: the compositor recognises taps, holds and two-finger gestures (gesture.rs)
            val idx = e.actionIndex
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    sent[e.getPointerId(idx)] = floatArrayOf(e.getX(idx), e.getY(idx), e.getX(idx), e.getY(idx))
                    send(Compositor.TOUCH, 0, e.getPointerId(idx), e.getX(idx), e.getY(idx), t)
                }
                MotionEvent.ACTION_MOVE -> {
                    // the samples since the last event first, each with its own time and one
                    // frame (a fast flick can be a single event: the recogniser needs its speed)
                    for (h in 0 until e.historySize) {
                        val ht = e.getHistoricalEventTime(h)
                        for (i in 0 until e.pointerCount) send(Compositor.TOUCH, 1, e.getPointerId(i), e.getHistoricalX(i, h), e.getHistoricalY(i, h), ht)
                        send(Compositor.TOUCH_FRAME)
                    }
                    for (i in 0 until e.pointerCount) {
                        sent[e.getPointerId(i)]?.let { it[2] = e.getX(i); it[3] = e.getY(i) }
                        send(Compositor.TOUCH, 1, e.getPointerId(i), e.getX(i), e.getY(i), t)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    sent.remove(e.getPointerId(idx))
                    send(Compositor.TOUCH, 2, e.getPointerId(idx), time = t)
                }
                MotionEvent.ACTION_CANCEL -> { sent.clear(); send(Compositor.TOUCH, 3, time = t) }
                else -> return true
            }
            send(Compositor.TOUCH_FRAME)
            return true
        }
        return false
    }

    /**
     * A captured mouse: Android reports movement as deltas (`SOURCE_MOUSE_RELATIVE`), every
     * sample of it; buttons and the wheel as usual.
     */
    fun capturedPointer(e: MotionEvent): Boolean {
        val t = e.eventTime
        val drawn = drawn()
        // a captured touchpad reports absolute finger positions per pointer: TouchpadTaps makes pointer
        // motion, taps, tap dragging and scrolling of them; a physical press is a button event
        if (!e.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE) && e.isFromSource(InputDevice.SOURCE_TOUCHPAD)) {
            when (e.actionMasked) {
                MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                    val btn = evdevButton(e.actionButton)
                    noteSide(btn)
                    if (btn != 0) send(Compositor.POINTER_BUTTON, btn, if (e.actionMasked == MotionEvent.ACTION_BUTTON_PRESS) 1 else 0, time = t)
                }
                MotionEvent.ACTION_SCROLL -> send(Compositor.SCROLL, 1, x = e.getAxisValue(MotionEvent.AXIS_HSCROLL), y = e.getAxisValue(MotionEvent.AXIS_VSCROLL), time = t)
                MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_EXIT -> {}
                else -> padEvent(e)
            }
            return true
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_HOVER_MOVE -> {
                for (h in 0 until e.historySize) mouseBy(drawn, e.getHistoricalX(0, h), e.getHistoricalY(0, h), e.getHistoricalEventTime(h))
                mouseBy(drawn, e.x, e.y, t)
            }
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                val btn = evdevButton(e.actionButton)
                noteSide(btn)
                if (btn != 0) mouseButton(e, btn, if (drawn) keptPos.x else e.x, if (drawn) keptPos.y else e.y, t)
            }
            MotionEvent.ACTION_SCROLL -> send(Compositor.SCROLL, 0, x = e.getAxisValue(MotionEvent.AXIS_HSCROLL), y = e.getAxisValue(MotionEvent.AXIS_VSCROLL), time = t)
        }
        return true
    }

    // --- Hold left and right for Quick actions ----------------------------------------------------

    private val chord = app.kestrel.linux.input.MouseChord()
    private val chordHandler = Handler(Looper.getMainLooper())
    private val chordTick = Runnable { val now = SystemClock.uptimeMillis(); chordApply(chord.poll(now), 0f, 0f, now) }

    /** The chord was held long enough: open the quick panel at the pointer (the picture's own pixels). */
    var onChordPanel: ((Float, Float) -> Unit)? = null

    private fun chordOn() = Compositor.context?.getSharedPreferences("desktop", android.content.Context.MODE_PRIVATE)
        ?.getBoolean(app.kestrel.linux.input.MouseChord.PREF, true) == true

    /** A button of a physical mouse: left and right go through the chord recogniser, any other straight to Linux. */
    private fun mouseButton(e: MotionEvent, btn: Int, x: Float, y: Float, t: Long) {
        val down = e.actionMasked == MotionEvent.ACTION_BUTTON_PRESS
        // mice only: a touchpad's own click and the other buttons go straight on
        if (e.isFromSource(InputDevice.SOURCE_TOUCHPAD) || btn != app.kestrel.linux.input.MouseChord.LEFT && btn != app.kestrel.linux.input.MouseChord.RIGHT) {
            send(Compositor.POINTER_BUTTON, btn, if (down) 1 else 0, time = t)
            return
        }
        val r = if (down) {
            val other = if (btn == app.kestrel.linux.input.MouseChord.LEFT) MotionEvent.BUTTON_SECONDARY else MotionEvent.BUTTON_PRIMARY
            chord.press(btn, t, x, y, chordOn(), Compositor.captureRoot == root, e.buttonState and other != 0)
        } else chord.release(btn, t)
        chordApply(r, x, y, t)
    }

    private fun chordApply(r: app.kestrel.linux.input.MouseChord.Result, x: Float, y: Float, t: Long) {
        for ((b, d) in r.sends) send(Compositor.POINTER_BUTTON, b, if (d) 1 else 0, time = t)
        chordHandler.removeCallbacks(chordTick)
        chord.deadline()?.let { chordHandler.postDelayed(chordTick, (it - SystemClock.uptimeMillis()).coerceAtLeast(0)) }
        r.open?.let { onChordPanel?.invoke(it.first, it.second) }
    }

    /** Focus lost: a chord in progress ends, and a first button still held in Linux is released. */
    private fun chordCancel() {
        chordHandler.removeCallbacks(chordTick)
        val b = chord.cancel()
        if (b != 0) send(Compositor.POINTER_BUTTON, b, 0, time = SystemClock.uptimeMillis())
    }

    // --- Keep pointer in Linux ---------------------------------------------------------

    /** The pointer is drawn by Kestrel: capture is held for the setting, not for a Linux app's lock. */
    private fun drawn() = root == 0 && keepOn() && app.kestrel.linux.input.PointerKeep.mode(Compositor.captureRoot == root) == app.kestrel.linux.input.PointerKeep.Mode.DRAWN

    private fun keepOn() = Compositor.context?.getSharedPreferences("desktop", android.content.Context.MODE_PRIVATE)
        ?.getBoolean(app.kestrel.linux.input.PointerKeep.PREF, false) == true

    private val keptPos = app.kestrel.linux.input.PointerKeep.Pos(1, 1)

    /** The desktop picture's size (for the edges), the drawn pointer's start (the last known pointer, or null) and a report of each new position. */
    var viewSize: () -> Pair<Int, Int> = { 1 to 1 }
    var keptStart: () -> Pair<Float, Float>? = { null }
    var onKeptAt: ((Float, Float) -> Unit)? = null
    /** Ctrl and Alt were pressed and released alone. */
    var onCtrlAlt: (() -> Unit)? = null

    private val mouseGain = app.kestrel.linux.input.PointerKeep.MouseGain()
    private var mouseStep = 0
    private var mouseAccelerates = true

    /** One sample of the captured mouse: the drawn pointer moves as fast as Android's own, a Linux lock gets the bare counts. */
    private fun mouseBy(drawn: Boolean, dx: Float, dy: Float, time: Long) {
        if (!drawn || (dx == 0f && dy == 0f)) { moveBy(drawn, dx, dy, 1f, time); return }
        // Android's settings are read once per movement
        if (mouseGain.starts(time)) {
            mouseStep = androidSetting("pointer_speed", 0)
            mouseAccelerates = androidSetting("mouse_pointer_acceleration_enabled", 1) != 0
        }
        moveBy(true, dx, dy, mouseGain.gain(dx, dy, time, mouseStep, android.os.Build.VERSION.SDK_INT, mouseAccelerates), time)
    }

    /** One of Android's system settings, or [default] when it is not set or not readable by apps. */
    private fun androidSetting(key: String, default: Int): Int {
        val ctx = Compositor.context ?: return default
        return try { android.provider.Settings.System.getInt(ctx.contentResolver, key, default) } catch (_: Exception) { default }
    }

    /** One movement of the captured mouse or pad: relative for a Linux lock, else the drawn pointer moves and its position goes on. */
    private fun moveBy(drawn: Boolean, dx: Float, dy: Float, speed: Float, time: Long) {
        if (!drawn) { send(Compositor.POINTER_RELATIVE, x = dx, y = dy, time = time); return }
        val (w, h) = viewSize()
        keptPos.w = w; keptPos.h = h
        // from the shared pointer position every time: the pen and trackpad mode move it too
        keptStart()?.let { keptPos.seed(it.first, it.second) }
        val (x, y) = keptPos.move(dx, dy, speed)
        send(Compositor.POINTER_MOTION, x = x, y = y, time = time)
        onKeptAt?.invoke(x, y)
    }

    private var padTaps: TouchpadTaps? = null
    private var padDevice = -1
    private val padHandler = Handler(Looper.getMainLooper())
    private val padTick = object : Runnable {
        override fun run() {
            val taps = padTaps ?: return
            padSend(taps.tick(SystemClock.uptimeMillis()))
            // a held tap waits up to TAP_DRAG_MS: keep ticking until nothing is pending
            if (taps.hasPending) padHandler.postDelayed(this, TouchpadTaps.DROPOUT_MS + 5)
        }
    }

    private fun padSend(outs: List<TouchpadTaps.Out>, time: Long = SystemClock.uptimeMillis()) {
        for (o in outs) when (o) {
            is TouchpadTaps.Out.Move -> moveBy(drawn(), o.dx, o.dy, 1f, time)
            is TouchpadTaps.Out.Button -> { noteSide(o.code); send(Compositor.POINTER_BUTTON, o.code, if (o.pressed) 1 else 0, time = time) }
            is TouchpadTaps.Out.Scroll -> send(Compositor.SCROLL, 1, x = o.h, y = o.v, time = time)
        }
    }

    /** The recogniser for the pad that sent [e] (a new one when the device changes). */
    private fun padFor(e: MotionEvent): TouchpadTaps {
        padTaps?.let { if (padDevice == e.deviceId) return it }
        val d = e.device
        val rx = d?.getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_TOUCHPAD) ?: d?.getMotionRange(MotionEvent.AXIS_X)
        val ry = d?.getMotionRange(MotionEvent.AXIS_Y, InputDevice.SOURCE_TOUCHPAD) ?: d?.getMotionRange(MotionEvent.AXIS_Y)
        val ctx = Compositor.context
        if (ctx != null) TouchpadSettings.refresh(ctx)
        val width = (ctx?.resources?.displayMetrics?.widthPixels ?: 1920).toFloat()
        return TouchpadTaps.forPad(
            rx?.range ?: 15999f, rx?.resolution ?: 0f, ry?.range ?: 25599f, ry?.resolution ?: 0f,
            d?.vendorId ?: 0, d?.productId ?: 0, d?.name ?: "", width,
        ) { TouchpadSettings.effective() }.also { padTaps = it; padDevice = e.deviceId }
    }

    /**
     * The captured pad is gone (capture lost or no longer wanted, window focus lost): the recogniser is cancelled so no
     * finger or held drag button is left, and the next finger is a fresh one.
     */
    fun cancelPad() {
        val taps = padTaps ?: return
        padHandler.removeCallbacks(padTick)
        padSend(taps.event(TouchpadTaps.CANCEL, emptyList(), SystemClock.uptimeMillis()))
    }

    /** One finger event of the captured pad, with the samples since the last one first. */
    private fun padEvent(e: MotionEvent) {
        val taps = padFor(e)
        val action = e.actionMasked
        val skip = if (action == MotionEvent.ACTION_POINTER_UP) e.actionIndex else -1
        fun pointers(h: Int) = (0 until e.pointerCount).filter { it != skip }.map {
            if (h < 0) Triple(e.getPointerId(it), e.getX(it), e.getY(it)) else Triple(e.getPointerId(it), e.getHistoricalX(it, h), e.getHistoricalY(it, h))
        }
        if (action == MotionEvent.ACTION_MOVE) for (h in 0 until e.historySize) padSend(taps.event(action, pointers(h), e.getHistoricalEventTime(h)), e.getHistoricalEventTime(h))
        val lift = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
        padSend(taps.event(action, if (lift) emptyList() else pointers(-1), e.eventTime), e.eventTime)
        // a lift is held back for a dropout: settle it when the window has passed
        padHandler.removeCallbacks(padTick)
        if (taps.hasPending) padHandler.postDelayed(padTick, TouchpadTaps.DROPOUT_MS + 5)
    }
    /** Android button bits Kestrel has pressed for the touchpad seen as a mouse ([mouseActions]). */
    private var padSent = 0

    /**
     * Android drag events while a Linux drag is carried across windows: positions become
     * this window's pointer motion (or the drag's touch point), the drop a button release (or
     * touch up) here.
     */
    fun dragEvent(e: android.view.DragEvent): Boolean {
        val d = drag ?: return false
        // Kestrel's own drags only (local state exists only in the starting window; the label
        // is on every window's events)
        if (e.clipDescription?.label != DRAG_LABEL && e.action != android.view.DragEvent.ACTION_DRAG_ENDED) return false
        val t = android.os.SystemClock.uptimeMillis()
        fun move() = if (d.touch < 0) send(Compositor.POINTER_MOTION, x = e.x, y = e.y, time = t)
            else { send(Compositor.TOUCH, 1, d.touch, e.x, e.y, t); send(Compositor.TOUCH_FRAME) }
        when (e.action) {
            android.view.DragEvent.ACTION_DRAG_STARTED -> return true
            android.view.DragEvent.ACTION_DRAG_ENTERED, android.view.DragEvent.ACTION_DRAG_LOCATION -> move()
            android.view.DragEvent.ACTION_DROP -> { move(); release(d); d.dropped = true }
            android.view.DragEvent.ACTION_DRAG_ENDED -> synchronized(Companion) {
                // every window gets ENDED; the first one finishes the drag
                if (drag === d) {
                    drag = null
                    // dropped outside every Linux window: end it where it was
                    if (!d.dropped) InputForwarder(d.root).release(d)
                }
            }
        }
        return true
    }

    /** Ends the drag's press here: the mouse button or the touch point that carried it. */
    private fun release(d: Drag) {
        val t = android.os.SystemClock.uptimeMillis()
        if (d.touch < 0) send(Compositor.POINTER_BUTTON, 0x110, 0, time = t)
        else { send(Compositor.TOUCH, 2, d.touch, time = t); send(Compositor.TOUCH_FRAME) }
    }

    /** The S Pen: its state on every event, with pressure, tilt and the side button. */
    private fun stylus(e: MotionEvent, eraser: Boolean) {
        val (near, touching) = app.kestrel.linux.input.StylusPolicy.state(e.actionMasked) ?: return
        val hoverOn = hoverOn()
        val d = app.kestrel.linux.input.StylusPolicy.send(near, touching, hoverOn, penSent)
        penSent = d.sent
        if (d.steps.isEmpty()) return
        val button = e.buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_STYLUS_SECONDARY) != 0
        fun flags(s: app.kestrel.linux.input.StylusPolicy.Step) =
            (if (s.near) 1 else 0) or (if (s.touching) 2 else 0) or (if (button) 4 else 0) or (if (eraser) 8 else 0)
        // a move carries the samples since the last event: the full pen rate, oldest first
        if (d.steps.size == 1 && (e.actionMasked == MotionEvent.ACTION_MOVE || e.actionMasked == MotionEvent.ACTION_HOVER_MOVE)) {
            val f = flags(d.steps[0])
            for (h in 0 until e.historySize) {
                sendPen(e.getHistoricalX(0, h), e.getHistoricalY(0, h), if (d.steps[0].touching) e.getHistoricalPressure(0, h) else 0f,
                    e.getHistoricalAxisValue(MotionEvent.AXIS_TILT, 0, h), e.getHistoricalAxisValue(MotionEvent.AXIS_ORIENTATION, 0, h), f, e.getHistoricalEventTime(h))
            }
        }
        for (s in d.steps) {
            sendPen(e.getX(0), e.getY(0), if (s.touching) e.getPressure(0) else 0f,
                e.getAxisValue(MotionEvent.AXIS_TILT, 0), e.getAxisValue(MotionEvent.AXIS_ORIENTATION, 0), flags(s), e.eventTime)
        }
    }

    /** Linux has the pen in proximity (for [app.kestrel.linux.input.StylusPolicy]). */
    private var penSent = false

    /** "Hover with the S Pen": `desktop` prefs `pen_hover`, on by default. */
    private fun hoverOn() = Compositor.context?.getSharedPreferences("desktop", android.content.Context.MODE_PRIVATE)?.getBoolean("pen_hover", true) ?: true

    /** A touch cancel for what was forwarded of the finger gesture so far (the compositor cancels only what it delivered). */
    fun cancelTouch(time: Long) {
        sent.clear()
        send(Compositor.TOUCH, 3, time = time)
        send(Compositor.TOUCH_FRAME)
    }

    /** The fingers forwarded to Linux in this window and still down: where each began and where it is (x0, y0, x, y). */
    private val sent = HashMap<Int, FloatArray>()

    /**
     * A forwarded touch is taken over (three fingers): the fingers that already moved (so Linux has the
     * touch, not a held tap) end with an up where they are, as an app with its own touch handling needs
     * (Thunar's rubber band stays stuck after a cancel); a finger that has not moved gets the cancel.
     */
    fun endTouchForTakeover(time: Long, slopPx: Float) {
        val moved = sent.filterValues { Math.hypot((it[2] - it[0]).toDouble(), (it[3] - it[1]).toDouble()) >= slopPx }
        if (moved.size < sent.size || moved.isEmpty()) { cancelTouch(time); return }
        for ((id, p) in moved) send(Compositor.TOUCH, 1, id, p[2], p[3], time)
        send(Compositor.TOUCH_FRAME)
        for (id in moved.keys) send(Compositor.TOUCH, 2, id, time = time)
        send(Compositor.TOUCH_FRAME)
        sent.clear()
    }

    /**
     * Android gives the tilt from upright and the direction the tip points (derived as
     * atan2(-sin tiltX, sin tiltY)); tablet-v2 wants the tilt along x and y, so that is inverted.
     */
    private fun sendPen(x: Float, y: Float, pressure: Float, tilt: Float, dir: Float, flags: Int, time: Long) {
        val t = Math.tan(tilt.toDouble().coerceIn(0.0, 1.5))
        val tx = Math.toDegrees(Math.atan(-Math.sin(dir.toDouble()) * t)).toFloat()
        val ty = Math.toDegrees(Math.atan(Math.cos(dir.toDouble()) * t)).toFloat()
        Compositor.stylus(root, x, y, pressure, tx, ty, flags, time)
    }

    private fun evdevButton(b: Int) = when (b) {
        MotionEvent.BUTTON_PRIMARY -> 0x110
        MotionEvent.BUTTON_SECONDARY -> 0x111
        MotionEvent.BUTTON_TERTIARY -> 0x112
        MotionEvent.BUTTON_BACK -> 0x113
        MotionEvent.BUTTON_FORWARD -> 0x114
        else -> 0
    }

    /** A Linux drag carried by an Android drag: from host window [root], mouse or touch point [touch] (-1: mouse). */
    class Drag(val root: Int, val touch: Int) { @Volatile var dropped = false }

    companion object {
        private val BUTTON_BITS = intArrayOf(
            MotionEvent.BUTTON_PRIMARY, MotionEvent.BUTTON_SECONDARY, MotionEvent.BUTTON_TERTIARY,
            MotionEvent.BUTTON_BACK, MotionEvent.BUTTON_FORWARD,
        )
        private fun evdev(bit: Int) = when (bit) {
            MotionEvent.BUTTON_PRIMARY -> 0x110
            MotionEvent.BUTTON_SECONDARY -> 0x111
            MotionEvent.BUTTON_TERTIARY -> 0x112
            MotionEvent.BUTTON_BACK -> 0x113
            MotionEvent.BUTTON_FORWARD -> 0x114
            else -> 0
        }

        /**
         * Buttons to press or release (evdev code, pressed) for one event of a touchpad that Android
         * turned into a mouse, and the new set of Android button bits Kestrel has pressed ([sent]).
         * Android reports a tap as DOWN/UP with no button, a click both as a button state and as
         * BUTTON_PRESS: each press is sent once.
         */
        fun mouseActions(action: Int, buttonState: Int, actionButton: Int, sent: Int): Pair<List<Pair<Int, Boolean>>, Int> {
            val out = ArrayList<Pair<Int, Boolean>>()
            var now = sent
            fun press(bit: Int) { if (bit != 0 && now and bit == 0 && evdev(bit) != 0) { out += evdev(bit) to true; now = now or bit } }
            fun release(bit: Int) { if (bit != 0 && now and bit != 0) { out += evdev(bit) to false; now = now and bit.inv() } }
            when (action) {
                MotionEvent.ACTION_BUTTON_PRESS -> press(actionButton)
                MotionEvent.ACTION_BUTTON_RELEASE -> release(actionButton)
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    // a DOWN with no buttons is the tap: primary
                    val want = if (action == MotionEvent.ACTION_DOWN && buttonState == 0) MotionEvent.BUTTON_PRIMARY else buttonState
                    for (b in BUTTON_BITS) if (want and b != 0) press(b)
                    for (b in BUTTON_BITS) if (want and b == 0) release(b)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> for (b in BUTTON_BITS) release(b)
            }
            return out to now
        }

        /** Marks Kestrel's own Android drags (local state), so other drags are ignored. */
        val DRAG_TOKEN = Any()
        /** The clip label of Kestrel's drags (seen by every window, unlike the local state). */
        const val DRAG_LABEL = "app.kestrel.linux/drag"
        @Volatile var drag: Drag? = null
        /** When a mouse side button was last sent (uptime ms; 0: never). */
        @Volatile var lastSideButtonMs = 0L

        /** The compositor ended the drag (drop, release, client gone): input flows normally again. */
        fun dragEnded() { drag = null }

        /** Window [root] went away: a drag it carried can never get its ENDED there. */
        fun windowGone(root: Int) { if (drag?.root == root) drag = null }

        /** Starts the Android drag that carries a Linux drag beyond [view]'s window; false if Android refused. */
        fun startDrag(view: android.view.View, root: Int, touch: Int): Boolean {
            drag = Drag(root, touch)
            val shadow = object : android.view.View.DragShadowBuilder() {
                override fun onProvideShadowMetrics(size: android.graphics.Point, touchPoint: android.graphics.Point) {
                    size.set(1, 1); touchPoint.set(0, 0)
                }
                override fun onDrawShadow(canvas: android.graphics.Canvas) {}
            }
            // global: the other Kestrel windows (other tasks) must see it; the clip is empty
            val ok = view.startDragAndDrop(android.content.ClipData.newPlainText(DRAG_LABEL, ""), shadow, DRAG_TOKEN, android.view.View.DRAG_FLAG_GLOBAL)
            if (!ok) drag = null
            return ok
        }

        /** Android pointer icons for cursor-shape names; null hides Android's pointer. */
        fun pointerIconType(name: String?): Int = when (name) {
            null -> android.view.PointerIcon.TYPE_NULL
            "default" -> android.view.PointerIcon.TYPE_ARROW
            "text", "vertical-text" -> android.view.PointerIcon.TYPE_TEXT
            "pointer" -> android.view.PointerIcon.TYPE_HAND
            "grab" -> android.view.PointerIcon.TYPE_GRAB
            "grabbing", "move", "all-scroll" -> android.view.PointerIcon.TYPE_GRABBING
            "wait", "progress" -> android.view.PointerIcon.TYPE_WAIT
            "help" -> android.view.PointerIcon.TYPE_HELP
            "crosshair" -> android.view.PointerIcon.TYPE_CROSSHAIR
            "cell" -> android.view.PointerIcon.TYPE_CELL
            "context-menu" -> android.view.PointerIcon.TYPE_CONTEXT_MENU
            "alias" -> android.view.PointerIcon.TYPE_ALIAS
            "copy" -> android.view.PointerIcon.TYPE_COPY
            "no-drop", "not-allowed" -> android.view.PointerIcon.TYPE_NO_DROP
            "zoom-in" -> android.view.PointerIcon.TYPE_ZOOM_IN
            "zoom-out" -> android.view.PointerIcon.TYPE_ZOOM_OUT
            "col-resize", "ew-resize", "e-resize", "w-resize" -> android.view.PointerIcon.TYPE_HORIZONTAL_DOUBLE_ARROW
            "row-resize", "ns-resize", "n-resize", "s-resize" -> android.view.PointerIcon.TYPE_VERTICAL_DOUBLE_ARROW
            "nesw-resize", "ne-resize", "sw-resize" -> android.view.PointerIcon.TYPE_TOP_RIGHT_DIAGONAL_DOUBLE_ARROW
            "nwse-resize", "nw-resize", "se-resize" -> android.view.PointerIcon.TYPE_TOP_LEFT_DIAGONAL_DOUBLE_ARROW
            else -> android.view.PointerIcon.TYPE_ARROW
        }
    }
}
