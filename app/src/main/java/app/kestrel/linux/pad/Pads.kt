package app.kestrel.linux.pad

import android.content.Context
import android.hardware.input.InputManager
import android.os.CombinedVibration
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import java.io.File

/**
 * Game controllers in Linux: each one connected to Android, and the on-screen gamepad's controller buttons, is a virtual Xbox 360
 * controller there ([PadDevice]). In normal mode Burrow shows the app's sockets as input devices; in root mode the launcher's
 * root stage makes kernel devices of them (runtime/launcher/pads.c), which Android sees as well: [isOwn] tells those.
 */
object Pads : InputManager.InputDeviceListener {
    const val TAG = "kestrel-pads"
    private const val MAX = 8

    private var im: InputManager? = null
    private var dir: File? = null
    private var session: Any? = null
    /** Android's device id to its controller; the on-screen gamepad's has [SCREEN]. */
    private val pads = LinkedHashMap<Int, PadDevice>()
    private const val SCREEN = Int.MIN_VALUE

    @Synchronized
    fun init(ctx: Context) {
        if (im != null) return
        im = ctx.getSystemService(InputManager::class.java)
        im?.registerInputDeviceListener(this, Handler(Looper.getMainLooper()))
    }

    /** The launcher's arguments that put [root]'s folders into Linux. */
    private fun binds(root: File) = listOf(
        "--bind", "${root.path}/input:/dev/input",
        // Android refuses to list /sys/class, and libudev's scan (Firefox finding controllers) starts there
        "--bind-list", "${root.path}/list:/sys/class",
        // their links are Linux paths
        "--bind-ro-guest", "${root.path}/class:/sys/class/input",
        "--bind-ro-guest", "${root.path}/devs:/sys/devices/virtual/input",
        "--bind-ro-guest", "${root.path}/udev:/run/udev/data",
    )

    /** A session of [token] starts, in [rootMode] or not: makes the folders and the connected controllers in [files]. The launcher arguments, none when it failed. */
    @Synchronized
    fun start(files: File, token: Any, rootMode: Boolean): List<String> {
        closeAll()
        // Burrow knows a controller by this folder's name (PAD_MARK in pad.c)
        val root = File(files, "pads")
        try {
            root.deleteRecursivelyNoLinks()
            for (d in listOf("input", "info", "class", "devs", "udev", "list/input")) File(root, d).let { if (!it.mkdirs() && !it.isDirectory) throw java.io.IOException("cannot make $it") }
        } catch (e: Exception) { Log.w(TAG, "no controllers in this session: $e"); return emptyList() }
        dir = root; session = token
        for (id in InputDevice.getDeviceIds()) onInputDeviceAdded(id)
        return if (rootMode) listOf("--pads", root.path) else binds(root)
    }

    /** The session of [token] ended (a newer one is left alone). */
    @Synchronized
    fun end(token: Any) { if (session === token) closeAll() }

    private fun closeAll() {
        for (p in pads.values) p.close(now = true)
        pads.clear(); dir = null; session = null
    }

    private fun File.deleteRecursivelyNoLinks() {
        if (!java.nio.file.Files.isSymbolicLink(toPath())) listFiles()?.forEach { it.deleteRecursivelyNoLinks() }
        delete()
    }

    private fun add(id: Int, what: String, rumble: ((Rumble) -> Unit)? = null): PadDevice? {
        val d = dir ?: return null
        pads[id]?.let { return it }
        val n = (0 until MAX).firstOrNull { i -> pads.values.none { it.n == i } } ?: return null
        return try {
            PadDevice(d, n, rumble).also { pads[id] = it; Log.i(TAG, "controller $n: $what${if (rumble != null) ", vibration" else ""}") }
        } catch (e: Exception) { Log.w(TAG, "controller $n failed: $e"); null }
    }

    /** A game controller, not a keyboard or remote that only claims to be one: it has the first face button. */
    private fun isController(d: InputDevice): Boolean {
        if (d.isVirtual) return false
        if (!d.supportsSource(InputDevice.SOURCE_GAMEPAD) && !d.supportsSource(InputDevice.SOURCE_JOYSTICK)) return false
        return d.hasKeys(KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_1).any { it }
    }

    /**
     * Drives the motors of [d]; null when it has none. (The VIBRATE permission lint asks for is for the device's own motor: a
     * controller's goes through the input service, which asks for none.)
     */
    @android.annotation.SuppressLint("MissingPermission")
    private fun motors(d: InputDevice): ((Rumble) -> Unit)? {
        val m = d.vibratorManager
        val ids = m.vibratorIds
        if (ids.isEmpty()) return null
        return { r ->
            fun effect(v: Int) = VibrationEffect.createOneShot(r.ms, (v / 257).coerceIn(1, 255))
            try {
                when {
                    r.strong == 0 && r.weak == 0 || r.ms <= 0 -> m.cancel()
                    // the first motor is the strong one, as in the kernel's own order
                    ids.size >= 2 -> m.vibrate(CombinedVibration.startParallel().apply {
                        if (r.strong > 0) addVibrator(ids[0], effect(r.strong))
                        if (r.weak > 0) addVibrator(ids[1], effect(r.weak))
                    }.combine())
                    else -> m.vibrate(CombinedVibration.createParallel(effect(maxOf(r.strong, r.weak))))
                }
            } catch (e: Exception) { Log.w(TAG, "vibration: $e") }
        }
    }

    @Synchronized
    override fun onInputDeviceAdded(id: Int) {
        if (dir == null || id in pads) return
        val d = InputDevice.getDevice(id) ?: return
        if (isController(d) && !isOwn(d)) add(id, d.name, motors(d))
    }

    @Synchronized
    override fun onInputDeviceRemoved(id: Int) { pads.remove(id)?.close() }

    // a change (a key layout, a new battery value) keeps the controller
    override fun onInputDeviceChanged(id: Int) = onInputDeviceAdded(id)

    /** Root mode's own device: what it sends came from here. */
    private fun isOwn(d: InputDevice?) = d != null && PadFormat.isOwn(d.name)

    /** True when [e] was a controller's and went to Linux (or came back from it). */
    @Synchronized
    fun key(e: KeyEvent): Boolean {
        val p = pads[e.deviceId] ?: return dir != null && isOwn(e.device)
        val code = PadMap.button(e.keyCode)
        if (code == 0) return false
        if (e.repeatCount > 0 || e.action != KeyEvent.ACTION_DOWN && e.action != KeyEvent.ACTION_UP) return true
        // an analogue trigger's axis tells more than its button
        if (code == PadCode.L2 && hasAxis(e.device, PadMap.LEFT_TRIGGER) || code == PadCode.R2 && hasAxis(e.device, PadMap.RIGHT_TRIGGER)) return true
        p.send(p.state.button(code, e.action == KeyEvent.ACTION_DOWN))
        return true
    }

    private fun hasAxis(d: InputDevice?, axes: List<Int>) = d != null && axes.any { d.getMotionRange(it, InputDevice.SOURCE_JOYSTICK) != null }

    /** True when [e] was a controller's sticks, triggers or D-pad and went to Linux. */
    @Synchronized
    fun motion(e: MotionEvent): Boolean {
        if (!e.isFromSource(InputDevice.SOURCE_JOYSTICK) || e.actionMasked != MotionEvent.ACTION_MOVE) return false
        val p = pads[e.deviceId] ?: return dir != null && isOwn(e.device)
        val d = e.device
        val has = { axis: Int -> d != null && d.getMotionRange(axis, InputDevice.SOURCE_JOYSTICK) != null }
        p.send(PadMap.motion(p.state, has) { e.getAxisValue(it) })
        return true
    }

    /** The window lost the focus: Android sends no releases, so the connected controllers go to rest. */
    @Synchronized
    fun rest() { for ((id, p) in pads) if (id != SCREEN) p.send(p.state.neutral()) }

    // --- the on-screen gamepad's controller; it stays until the session ends, so a game does not lose it when the keyboard closes

    /** Makes the on-screen controller; false where Linux cannot have one (no session, all taken). */
    @Synchronized
    fun showScreen(): Boolean = add(SCREEN, "on-screen") != null

    @Synchronized
    fun screenButton(code: Int, down: Boolean) { add(SCREEN, "on-screen")?.let { it.send(it.state.button(code, down)) } }

    /** The on-screen stick: [right] or left, [x] and [y] in -1..1. */
    @Synchronized
    fun screenStick(right: Boolean, x: Float, y: Float) {
        val p = add(SCREEN, "on-screen") ?: return
        p.send(p.state.stick(if (right) PadCode.ABS_RX else PadCode.ABS_X, x) + p.state.stick(if (right) PadCode.ABS_RY else PadCode.ABS_Y, y))
    }
}

/** Android's controller codes and axes as the virtual controller's. */
object PadMap {
    /** The code of an Android key, 0 for one that is no controller's. */
    fun button(key: Int): Int = when (key) {
        KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_1, KeyEvent.KEYCODE_DPAD_CENTER -> PadCode.A
        KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_2 -> PadCode.B
        KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_3 -> PadCode.X
        KeyEvent.KEYCODE_BUTTON_Y, KeyEvent.KEYCODE_BUTTON_4 -> PadCode.Y
        KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_5 -> PadCode.L1
        KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_BUTTON_6 -> PadCode.R1
        KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_7 -> PadCode.L2
        KeyEvent.KEYCODE_BUTTON_R2, KeyEvent.KEYCODE_BUTTON_8 -> PadCode.R2
        // some controllers' Select and Start are Android's Back and Menu
        KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BUTTON_9, KeyEvent.KEYCODE_BACK -> PadCode.SELECT
        KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_BUTTON_10, KeyEvent.KEYCODE_MENU -> PadCode.START
        KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_11 -> PadCode.L3
        KeyEvent.KEYCODE_BUTTON_THUMBR, KeyEvent.KEYCODE_BUTTON_12 -> PadCode.R3
        KeyEvent.KEYCODE_BUTTON_MODE -> PadCode.MODE
        KeyEvent.KEYCODE_DPAD_UP -> PadCode.UP; KeyEvent.KEYCODE_DPAD_DOWN -> PadCode.DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> PadCode.LEFT; KeyEvent.KEYCODE_DPAD_RIGHT -> PadCode.RIGHT
        else -> 0
    }

    val LEFT_TRIGGER = listOf(MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_BRAKE)
    val RIGHT_TRIGGER = listOf(MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_GAS)

    /** The changes a joystick event makes: [has] tells whether the device has an axis, [value] reads one. */
    fun motion(s: PadState, has: (Int) -> Boolean, value: (Int) -> Float): List<PadEvent> {
        val out = ArrayList<PadEvent>()
        fun stick(code: Int, axis: Int) { if (has(axis)) out += s.stick(code, value(axis)) }
        stick(PadCode.ABS_X, MotionEvent.AXIS_X); stick(PadCode.ABS_Y, MotionEvent.AXIS_Y)
        // the right stick is Z and RZ on Android's own key layouts, RX and RY on a few others
        val z = has(MotionEvent.AXIS_Z) && has(MotionEvent.AXIS_RZ)
        stick(PadCode.ABS_RX, if (z) MotionEvent.AXIS_Z else MotionEvent.AXIS_RX)
        stick(PadCode.ABS_RY, if (z) MotionEvent.AXIS_RZ else MotionEvent.AXIS_RY)
        fun trigger(code: Int, axes: List<Int>) {
            val have = axes.filter(has)
            if (have.isNotEmpty()) out += s.trigger(code, have.maxOf(value))
        }
        trigger(PadCode.ABS_Z, LEFT_TRIGGER); trigger(PadCode.ABS_RZ, RIGHT_TRIGGER)
        if (has(MotionEvent.AXIS_HAT_X)) out += s.hat(PadCode.HAT_X, value(MotionEvent.AXIS_HAT_X))
        if (has(MotionEvent.AXIS_HAT_Y)) out += s.hat(PadCode.HAT_Y, value(MotionEvent.AXIS_HAT_Y))
        return out
    }
}
