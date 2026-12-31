package app.kestrel.linux.pad

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One change of a controller, as evdev has it: [type] 1 is a button, 3 an axis. */
data class PadEvent(val type: Int, val code: Int, val value: Int)

/** What a controller's buttons and axes are now; the setters return the changes, none for a value it already has. Pure. */
class PadState {
    private val keys = HashSet<Int>()
    private val axes = HashMap<Int, Int>()
    // the D-pad's four directions and the triggers pressed as buttons
    private val dirs = HashSet<Int>()

    fun axis(code: Int): Int = axes[code] ?: 0
    fun isDown(code: Int): Boolean = code in keys

    fun button(code: Int, down: Boolean): List<PadEvent> = when (code) {
        PadCode.L2 -> setAxis(PadCode.ABS_Z, if (down) TRIGGER_MAX else 0)
        PadCode.R2 -> setAxis(PadCode.ABS_RZ, if (down) TRIGGER_MAX else 0)
        PadCode.UP, PadCode.DOWN, PadCode.LEFT, PadCode.RIGHT -> {
            if (down) dirs += code else dirs -= code
            fun hat(neg: Int, pos: Int) = (if (pos in dirs) 1 else 0) - (if (neg in dirs) 1 else 0)
            setAxis(PadCode.HAT_X, hat(PadCode.LEFT, PadCode.RIGHT)) + setAxis(PadCode.HAT_Y, hat(PadCode.UP, PadCode.DOWN))
        }
        in PadCode.BUTTONS -> if (if (down) keys.add(code) else keys.remove(code)) listOf(PadEvent(1, code, if (down) 1 else 0)) else emptyList()
        else -> emptyList()
    }

    /** A stick's axis from [v] in -1..1 (right and down positive, as Android and evdev both have it). */
    fun stick(code: Int, v: Float): List<PadEvent> {
        val c = if (v.isNaN()) 0f else v.coerceIn(-1f, 1f)
        return setAxis(code, Math.round(if (c < 0) c * 32768f else c * 32767f))
    }

    /** A trigger's axis from [v] in 0..1. */
    fun trigger(code: Int, v: Float): List<PadEvent> = setAxis(code, Math.round((if (v.isNaN()) 0f else v.coerceIn(0f, 1f)) * TRIGGER_MAX))

    /** A hat axis from [v]: -1, 0 or 1. */
    fun hat(code: Int, v: Float): List<PadEvent> = setAxis(code, if (v > 0.5f) 1 else if (v < -0.5f) -1 else 0)

    private fun setAxis(code: Int, v: Int): List<PadEvent> {
        if (axis(code) == v) return emptyList()
        axes[code] = v
        return listOf(PadEvent(3, code, v))
    }

    /** Every button up, every axis at rest. */
    fun neutral(): List<PadEvent> {
        dirs.clear()
        return keys.sorted().flatMap { button(it, false) } + PadCode.AXES.flatMap { setAxis(it, 0) }
    }

    companion object { const val TRIGGER_MAX = 255 }
}

/** The vibration a program asks for: the [strong] (left) and [weak] motor in 0..65535 for [ms]; all 0 is stop. */
data class Rumble(val strong: Int, val weak: Int, val ms: Long) {
    companion object { val STOP = Rumble(0, 0, 0) }
}

/** What one program's connection asks of the motors: its uploaded effects and the one it plays. Pure. */
class RumbleReader {
    private val effects = HashMap<Int, Rumble>()
    private var playing = -1

    /** One 24-byte event the program (or Burrow for it) wrote; what the motors are to do now, or null for no change. */
    fun event(sec: Long, type: Int, code: Int, value: Int): Rumble? = when (type) {
        // (a program can write anything: only the ids Burrow gives are kept)
        EFFECT -> if (code >= MAX_EFFECTS) null else {
            // length 0 is until stopped; the end of the connection stops it too
            val ms = if (sec <= 0) MAX_MS else minOf(sec, MAX_MS)
            val r = Rumble(value ushr 16, value and 0xffff, ms)
            effects[code] = r
            // an effect that plays takes its new strength at once
            if (code == playing) r else null
        }
        FORGET -> { effects.remove(code); if (code == playing) stop() else null }
        PLAY -> when {
            // gain and autocentre are no effects
            code >= 0x60 -> null
            value > 0 -> effects[code]?.also { playing = code }
            code == playing -> stop()
            else -> null
        }
        else -> null
    }

    /** The connection ended: stop when it was playing. */
    fun end(): Rumble? = if (playing >= 0) stop() else null

    private fun stop(): Rumble { playing = -1; return Rumble.STOP }

    companion object {
        /** pad.c's PAD_EFFECT and PAD_FORGET, and evdev's EV_FF. */
        const val EFFECT = 0xff01; const val FORGET = 0xff02; const val PLAY = 0x15
        /** pad.c's PAD_EFFECTS. */
        const val MAX_EFFECTS = 16
        const val MAX_MS = 60_000L
    }
}

/** The bytes and texts Burrow, SDL, udev and Wine read of a controller (runtime/upstream/src/pad.c has the other end). Pure. */
object PadFormat {
    /** `struct pad_info` of pad.c. */
    const val INFO_SIZE = 1984
    private const val EV_FF = 21; private const val FF_RUMBLE = 80
    private const val KEY = 224; private const val KEYS_NOW = 348; private const val AXES = 448
    const val NAME = "Microsoft X-Box 360 pad"
    /** What root mode's devices have after the name (PADS_OWN in runtime/launcher/pads.c). */
    const val OWN = " (Kestrel)"
    fun isOwn(name: String?) = name == NAME + OWN

    private fun buffer(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
    private fun ByteBuffer.bit(at: Int, n: Int, on: Boolean = true) {
        val i = at + n / 8; val m = 1 shl n % 8
        put(i, (if (on) get(i).toInt() or m else get(i).toInt() and m.inv()).toByte())
    }

    /** A controller at rest: what the EVIOCG* ioctls answer. */
    fun info(n: Int, rumble: Boolean = false): ByteArray {
        val b = buffer(INFO_SIZE)
        for ((i, v) in listOf(3, 0x045e, 0x028e, 0x0114).withIndex()) b.putShort(i * 2, v.toShort())
        fun text(at: Int, s: String) { for ((i, c) in s.toByteArray().withIndex()) b.put(at + i, c) }
        text(8, NAME); text(88, "kestrel/input$n")
        for (t in listOf(0, 1, 3)) b.bit(220, t)
        for (k in PadCode.BUTTONS) b.bit(KEY, k)
        if (rumble) { b.bit(220, EV_FF); b.bit(332, FF_RUMBLE) }
        for (a in PadCode.AXES) {
            b.bit(322, a)
            val v = when (a) {
                PadCode.ABS_Z, PadCode.ABS_RZ -> listOf(0, 0, PadState.TRIGGER_MAX, 0, 0, 0)
                PadCode.HAT_X, PadCode.HAT_Y -> listOf(0, -1, 1, 0, 0, 0)
                else -> listOf(0, -32768, 32767, 16, 128, 0)
            }
            for ((i, x) in v.withIndex()) b.putInt(AXES + a * 24 + i * 4, x)
        }
        return b.array()
    }

    /** Puts [e] into the info file's memory: the state a program asks for when it opens the device. */
    fun update(info: ByteBuffer, e: PadEvent) {
        if (e.type == 1) info.bit(KEYS_NOW, e.code, e.value != 0) else info.putInt(AXES + e.code * 24, e.value)
    }

    /** `struct input_event`s of [events] and the SYN_REPORT that ends them; [dropped]: SYN_DROPPED first (the reader missed some). */
    fun frame(events: List<PadEvent>, sec: Long, usec: Long, dropped: Boolean = false): ByteArray {
        val b = buffer((events.size + (if (dropped) 3 else 1)) * 24)
        fun put(type: Int, code: Int, v: Int) { b.putLong(sec).putLong(usec).putShort(type.toShort()).putShort(code.toShort()).putInt(v) }
        if (dropped) { put(0, 3, 0); put(0, 0, 0) }
        for (e in events) put(e.type, e.code, e.value)
        put(0, 0, 0)
        return b.array()
    }

    private fun jsEvent(b: ByteBuffer, time: Long, value: Int, type: Int, number: Int) {
        b.putInt(time.toInt()).putShort(value.toShort()).put(type.toByte()).put(number.toByte())
    }

    /** An axis as the joystick device gives it, -32767..32767: a trigger's rest is the low end. */
    private fun jsValue(code: Int, v: Int) = when (code) {
        PadCode.ABS_Z, PadCode.ABS_RZ -> v * 65534 / PadState.TRIGGER_MAX - 32767
        PadCode.HAT_X, PadCode.HAT_Y -> v * 32767
        else -> v.coerceIn(-32767, 32767)
    }

    /** `struct js_event`s of [events], for /dev/input/js<n>: buttons and axes are numbered in the order of their codes, as the kernel's joydev does. */
    fun jsFrame(events: List<PadEvent>, ms: Long): ByteArray {
        val b = buffer(events.size * 8)
        for (e in events) {
            if (e.type == 1) jsEvent(b, ms, e.value, 1, PadCode.BUTTONS.indexOf(e.code))
            else jsEvent(b, ms, jsValue(e.code, e.value), 2, PadCode.AXES.indexOf(e.code))
        }
        return b.array()
    }

    /** What a joystick device sends first: every button and axis as it is now ([info]), marked JS_EVENT_INIT. */
    fun jsInit(info: ByteBuffer, ms: Long): ByteArray {
        val b = buffer((PadCode.BUTTONS.size + PadCode.AXES.size) * 8)
        for ((i, k) in PadCode.BUTTONS.withIndex()) jsEvent(b, ms, info.get(KEYS_NOW + k / 8).toInt() ushr k % 8 and 1, 0x81, i)
        for ((i, a) in PadCode.AXES.withIndex()) jsEvent(b, ms, jsValue(a, info.getInt(AXES + a * 24)), 0x82, i)
        return b.array()
    }

    /** A capability bitmap as sysfs prints it: 64-bit words in hex, the highest first. */
    fun bits(codes: List<Int>): String {
        val words = LongArray(codes.max() / 64 + 1)
        for (c in codes) words[c / 64] = words[c / 64] or (1L shl c % 64)
        return words.reversed().joinToString(" ") { java.lang.Long.toHexString(it) }
    }

    /**
     * The files that stand for controller [n] in the folder bound at /sys/devices/virtual/input ("devs/"), in the one at
     * /sys/class/input ("class/") and in udev's database ("udev/": ID_INPUT_JOYSTICK there is what makes Wine take the device).
     */
    fun files(n: Int, rumble: Boolean = false): Map<String, String> {
        val d = "devs/input$n"; val e = "$d/event$n"
        val key = bits(PadCode.BUTTONS); val abs = bits(PadCode.AXES)
        val ev = if (rumble) "20000b" else "b"; val ff = if (rumble) bits(listOf(FF_RUMBLE)) else "0"
        val udev = "I:1000000\nE:ID_INPUT=1\nE:ID_INPUT_JOYSTICK=1\nE:ID_BUS=usb\nV:1\n"
        return linkedMapOf(
            "$d/uevent" to "PRODUCT=3/45e/28e/114\nNAME=\"$NAME\"\nPHYS=\"kestrel/input$n\"\nPROP=0\nEV=$ev\nKEY=$key\nABS=$abs\n${if (rumble) "FF=$ff\n" else ""}",
            "$d/name" to "$NAME\n", "$d/phys" to "kestrel/input$n\n", "$d/uniq" to "\n", "$d/properties" to "0\n",
            "$d/id/bustype" to "0003\n", "$d/id/vendor" to "045e\n", "$d/id/product" to "028e\n", "$d/id/version" to "0114\n",
            "$d/capabilities/ev" to "$ev\n", "$d/capabilities/key" to "$key\n", "$d/capabilities/abs" to "$abs\n",
            "$d/capabilities/rel" to "0\n", "$d/capabilities/ff" to "$ff\n",
            "$e/uevent" to "MAJOR=13\nMINOR=${64 + n}\nDEVNAME=input/event$n\n", "$e/dev" to "13:${64 + n}\n",
            // the joystick device of the same controller (Chromium reads only that one)
            "$d/js$n/uevent" to "MAJOR=13\nMINOR=$n\nDEVNAME=input/js$n\n", "$d/js$n/dev" to "13:$n\n",
            "udev/+input:input$n" to udev, "udev/c13:${64 + n}" to udev, "udev/c13:$n" to udev,
        )
    }

    /** The links among them; their targets are paths in Linux. */
    fun links(n: Int): Map<String, String> {
        val d = "/sys/devices/virtual/input/input$n"
        return linkedMapOf(
            "devs/input$n/subsystem" to "/sys/class/input", "devs/input$n/event$n/subsystem" to "/sys/class/input",
            "devs/input$n/event$n/device" to d, "class/input$n" to d, "class/event$n" to "$d/event$n",
            "devs/input$n/js$n/subsystem" to "/sys/class/input", "devs/input$n/js$n/device" to d, "class/js$n" to "$d/js$n",
        )
    }
}
