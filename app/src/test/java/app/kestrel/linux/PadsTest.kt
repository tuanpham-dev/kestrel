package app.kestrel.linux

import android.view.KeyEvent
import android.view.MotionEvent
import app.kestrel.linux.input.*
import app.kestrel.linux.pad.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The virtual controller: its state and bytes, Android's codes, and the Game controller layout. */
class PadsTest {
    private fun le(b: ByteArray) = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)

    @Test fun `a button is sent once per change`() {
        val s = PadState()
        assertEquals(listOf(PadEvent(1, PadCode.A, 1)), s.button(PadCode.A, true))
        assertEquals(emptyList<PadEvent>(), s.button(PadCode.A, true))
        assertEquals(listOf(PadEvent(1, PadCode.A, 0)), s.button(PadCode.A, false))
    }

    @Test fun `the D-pad is the hat and triggers are axes`() {
        val s = PadState()
        assertEquals(listOf(PadEvent(3, PadCode.HAT_X, -1)), s.button(PadCode.LEFT, true))
        assertEquals("both ways cancel", listOf(PadEvent(3, PadCode.HAT_X, 0)), s.button(PadCode.RIGHT, true))
        assertEquals(listOf(PadEvent(3, PadCode.HAT_X, 1)), s.button(PadCode.LEFT, false))
        assertEquals(listOf(PadEvent(3, PadCode.ABS_Z, 255)), s.button(PadCode.L2, true))
        assertEquals(listOf(PadEvent(3, PadCode.ABS_RZ, 128)), s.trigger(PadCode.ABS_RZ, 0.5f))
    }

    @Test fun `sticks reach both ends and rest is everything released`() {
        val s = PadState()
        s.stick(PadCode.ABS_X, -1f); s.stick(PadCode.ABS_Y, 1f); s.button(PadCode.B, true); s.button(PadCode.UP, true)
        assertEquals(-32768, s.axis(PadCode.ABS_X)); assertEquals(32767, s.axis(PadCode.ABS_Y))
        assertEquals(4, s.neutral().size)
        assertEquals(emptyList<PadEvent>(), s.neutral())
        assertEquals("a released D-pad starts afresh", listOf(PadEvent(3, PadCode.HAT_Y, 1)), s.button(PadCode.DOWN, true))
    }

    @Test fun `the info file has pad_info's layout and follows the state`() {
        val b = le(PadFormat.info(2))
        assertEquals(1984, b.capacity())
        assertEquals(listOf(3, 0x45e, 0x28e, 0x114), (0..3).map { b.getShort(it * 2).toInt() })
        assertEquals(PadFormat.NAME, String(b.array(), 8, PadFormat.NAME.length))
        assertEquals(0b1011, b.get(220).toInt())
        assertEquals(-32768, b.getInt(448 + 4)); assertEquals(255, b.getInt(448 + 2 * 24 + 8))
        PadFormat.update(b, PadEvent(1, 304, 1)); assertEquals(1, b.get(348 + 38).toInt())
        PadFormat.update(b, PadEvent(1, 304, 0)); assertEquals(0, b.get(348 + 38).toInt())
        PadFormat.update(b, PadEvent(3, 17, -1)); assertEquals(-1, b.getInt(448 + 17 * 24))
    }

    @Test fun `a frame ends in a report and tells of missed events`() {
        val e = listOf(PadEvent(3, 0, -5))
        val b = le(PadFormat.frame(e, 7, 9))
        assertEquals(48, b.capacity())
        assertEquals(7L, b.getLong(0)); assertEquals(9L, b.getLong(8)); assertEquals(3, b.getShort(16).toInt()); assertEquals(-5, b.getInt(20))
        assertEquals(0, b.getShort(40).toInt())
        val d = le(PadFormat.frame(e, 7, 9, dropped = true))
        assertEquals(96, d.capacity()); assertEquals(0, d.getShort(16).toInt()); assertEquals(3, d.getShort(18).toInt())
    }

    @Test fun `sysfs bitmaps and udev entries`() {
        assertEquals("7cdb000000000000 0 0 0 0", PadFormat.bits(PadCode.BUTTONS))
        assertEquals("3003f", PadFormat.bits(PadCode.AXES))
        val f = PadFormat.files(1)
        assertTrue(f.getValue("udev/c13:65").contains("E:ID_INPUT_JOYSTICK=1\n"))
        assertTrue(f.getValue("devs/input1/event1/uevent").contains("DEVNAME=input/event1\n"))
    }

    @Test fun `Android's axes`() {
        fun run(vals: Map<Int, Float>) = PadState().also { PadMap.motion(it, { a -> a in vals }) { a -> vals.getValue(a) } }
        val x = run(mapOf(MotionEvent.AXIS_X to 1f, MotionEvent.AXIS_Y to 0f, MotionEvent.AXIS_Z to -1f, MotionEvent.AXIS_RZ to 1f,
            MotionEvent.AXIS_BRAKE to 1f, MotionEvent.AXIS_GAS to 0f, MotionEvent.AXIS_HAT_Y to -1f))
        assertEquals(listOf(32767, 0, 255, -32768, 32767, 0, 0, -1), PadCode.AXES.map { x.axis(it) })
        val rx = run(mapOf(MotionEvent.AXIS_RX to 1f, MotionEvent.AXIS_RY to -1f))
        assertEquals(32767, rx.axis(PadCode.ABS_RX)); assertEquals(-32768, rx.axis(PadCode.ABS_RY))
        assertEquals(PadCode.SELECT, PadMap.button(KeyEvent.KEYCODE_BACK)); assertEquals(0, PadMap.button(KeyEvent.KEYCODE_VOLUME_UP))
    }

    @Test fun `the joystick device numbers buttons and axes as joydev does`() {
        fun read(b: ByteArray) = le(b).let { x -> (0 until b.size / 8).map { listOf(x.getShort(it * 8 + 4).toInt(), x.get(it * 8 + 6).toInt() and 0xff, x.get(it * 8 + 7).toInt()) } }
        val events = listOf(PadEvent(1, PadCode.X, 1), PadEvent(3, PadCode.ABS_RZ, 255), PadEvent(3, PadCode.HAT_Y, -1), PadEvent(3, PadCode.ABS_X, -32768))
        assertEquals(listOf(listOf(1, 1, 2), listOf(32767, 2, 5), listOf(-32767, 2, 7), listOf(-32767, 2, 0)), read(PadFormat.jsFrame(events, 5)))
        assertEquals(5, le(PadFormat.jsFrame(events, 5)).getInt(0))
        val info = le(PadFormat.info(0))
        PadFormat.update(info, PadEvent(1, PadCode.B, 1))
        val init = read(PadFormat.jsInit(info, 0))
        assertEquals(19, init.size)
        assertEquals("pressed now", listOf(1, 0x81, 1), init[1])
        assertEquals("released", listOf(0, 0x81, 0), init[0])
        assertEquals("a trigger at rest", listOf(-32767, 0x82, 2), init[11 + 2])
        assertEquals("MAJOR=13\nMINOR=1\nDEVNAME=input/js1\n", PadFormat.files(1).getValue("devs/input1/js1/uevent"))
    }

    @Test fun `vibration plays, changes and stops`() {
        val r = RumbleReader()
        val v = (0x8000 shl 16) or 0x4000
        assertNull(r.event(500, RumbleReader.EFFECT, 3, v))
        assertEquals(Rumble(0x8000, 0x4000, 500), r.event(0, RumbleReader.PLAY, 3, 1))
        assertEquals("a playing effect changes", Rumble(0xffff, 0, RumbleReader.MAX_MS), r.event(0, RumbleReader.EFFECT, 3, 0xffff shl 16))
        assertNull("gain", r.event(0, RumbleReader.PLAY, 0x60, 0xffff))
        assertNull("another effect's stop", r.event(0, RumbleReader.PLAY, 2, 0))
        assertEquals(Rumble.STOP, r.event(0, RumbleReader.PLAY, 3, 0))
        assertNull("nothing plays", r.end())
        r.event(0, RumbleReader.PLAY, 3, 1); assertEquals("the program ended", Rumble.STOP, r.end())
        r.event(0, RumbleReader.PLAY, 3, 1); assertEquals(Rumble.STOP, r.event(0, RumbleReader.FORGET, 3, 0))
        assertNull("a removed effect", r.event(0, RumbleReader.PLAY, 3, 1))
        assertNull(r.event(500, RumbleReader.EFFECT, RumbleReader.MAX_EFFECTS, v))
        assertNull("an id Burrow does not give is not kept", r.event(0, RumbleReader.PLAY, RumbleReader.MAX_EFFECTS, 1))
    }

    @Test fun `only a controller with motors says it vibrates`() {
        assertEquals(0b1011, le(PadFormat.info(0)).getInt(220)); assertEquals(0x20000b, le(PadFormat.info(0, true)).getInt(220))
        assertEquals(1, PadFormat.info(0, true)[332 + 10].toInt())
        assertTrue(PadFormat.files(0, true).getValue("devs/input0/uevent").contains("FF=10000 0\n"))
    }

    // --- the layout

    @Test fun `the Game controller layout has every control once and is saved and read back`() {
        val d = PadDocs.controller("l3", "Pad")
        assertTrue(PadDocs.usesPad(d)); assertFalse(PadDocs.usesPad(PadDocs.gamepad("l1", "G")))
        val codes = d.items.mapNotNull { (it.assign.action as? Action.Pad)?.code }
        assertEquals(PadCode.NAMES.keys - PadCode.MODE, codes.toSet()); assertEquals(codes.size, codes.toSet().size)
        val l = PadStore.load(PadStore.save(listOf(d), "l3"))
        assertEquals(listOf(d), l.layouts)
    }

    @Test fun `reset gives a controller layout its controller defaults`() {
        val d = PadDocs.controller("l3", "Pad")
        val changed = PadDocs.setAssign(d, "l1", Assign(Action.Key(30)))
        assertEquals(d, PadDocs.resetItem(changed, "l1"))
        assertEquals(d, PadDocs.resetAll(changed))
    }

    @Test fun `its controls fit without lying on each other`() {
        for ((w, h, tablet) in listOf(Triple(1690, 1056, true), Triple(1280, 800, true), Triple(1024, 768, true), Triple(731, 549, true),
            Triple(915, 412, false), Triple(800, 360, false), Triple(390, 844, false), Triple(360, 740, false), Triple(1056, 1690, true))) {
            val laid = PadGeometry.controls(PadDocs.controller("l", "P"), w, h, tablet)
            assertEquals("$w x $h", 0, laid.notFitting)
            assertEquals("$w x $h", 18, laid.controls.size)
            val boxes = laid.controls.map { it.id to PadMove.rect(it, w, h) }
            for ((i, a) in boxes.withIndex()) {
                val b = a.second
                assertTrue("$w x $h ${a.first} $b", b.l >= 0 && b.t >= 0 && b.r <= w && b.b <= h)
                for (o in boxes.drop(i + 1)) assertFalse("$w x $h ${a.first} on ${o.first}", b.overlaps(o.second))
            }
        }
    }

    @Test fun `presses and the stick reach the controller`() {
        val out = ArrayList<GamePadState.Effect>()
        val s = GamePadState { if (it is GamePadState.Effect.PadButton || it is GamePadState.Effect.PadStick) out += it }
        s.assigns = PadDocs.assigns(PadDocs.controller("l", "P"))
        fun c(id: String) = Control(id, GamePadLayout.kindOf(id)!!, id, 0f, 0f, 1f, PadAnchor.LEFT)
        s.down(1, c("a"), 0f, 0f, 0); s.up(1, 10)
        assertEquals(listOf(GamePadState.Effect.PadButton(PadCode.A, true), GamePadState.Effect.PadButton(PadCode.A, false)), out)
        out.clear()
        s.down(2, c("rstick"), 101f, 100f, 0, 100f, 100f, 50f)
        s.move(2, 200f, 100f, 5); s.move(2, 100f, 78.5f, 6); s.releaseAll()
        val st = out.map { it as GamePadState.Effect.PadStick }
        assertTrue(st.all { it.right })
        assertEquals(0f, st[0].x, 0f); assertEquals(1f, st[1].x, 1e-4f); assertEquals(0f, st[1].y, 1e-4f)
        assertTrue(st[2].y < -0.4f && st[2].y > -0.5f)
        assertEquals(GamePadState.Effect.PadStick(true, 0f, 0f), st.last())
    }

    /** Root mode's kernel device comes back to Android as a controller: it must be known by its name, and a real one must not. */
    @Test fun rootModesOwnDeviceIsKnown() {
        assertTrue(PadFormat.isOwn(PadFormat.NAME + " (Kestrel)"))
        assertFalse(PadFormat.isOwn(PadFormat.NAME))
        assertFalse(PadFormat.isOwn(null))
    }
}
