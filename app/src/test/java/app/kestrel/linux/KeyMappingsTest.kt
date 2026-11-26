package app.kestrel.linux

import app.kestrel.linux.input.Claims
import app.kestrel.linux.input.KeyMappings
import app.kestrel.linux.input.KeyMappings.Mapping
import app.kestrel.linux.input.KeyNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The mapping list and the per-key engine, without Android. */
class KeyMappingsTest {
    private val caps = 58
    private val ctrl = 29
    private val ralt = 100
    private val sup = 125

    private fun engine(vararg m: Mapping) = KeyMappings.Engine().apply { maps = m.toList() }

    @Test fun pressAndReleaseUseTheMapping() {
        val e = engine(Mapping(caps, ctrl))
        assertEquals(ctrl, e.down(1, caps, 0, true))
        assertEquals(ctrl, e.down(1, caps, 1, true)) // repeat
        assertEquals(ctrl, e.up(1, caps))
        assertEquals(30, e.down(1, 30, 0, true))
    }

    @Test fun releaseIsTheKeyThePressWasEvenIfTheMappingIsRemovedMeanwhile() {
        val e = engine(Mapping(caps, ctrl))
        assertEquals(ctrl, e.down(1, caps, 0, true))
        e.maps = emptyList() // changed while held
        assertEquals(ctrl, e.up(1, caps))
        assertEquals(caps, e.down(1, caps, 0, true)) // the next press is Caps Lock
        assertEquals(caps, e.up(1, caps))
    }

    @Test fun releaseIsTheKeyThePressWasWhenAMappingIsAddedMeanwhile() {
        val e = engine()
        assertEquals(caps, e.down(1, caps, 0, true))
        e.maps = listOf(Mapping(caps, ctrl))
        assertEquals(caps, e.up(1, caps))
        assertEquals(ctrl, e.down(1, caps, 0, true))
    }

    @Test fun changedMappingAppliesToTheNextPress() {
        val e = engine(Mapping(ralt, sup))
        assertEquals(sup, e.down(1, ralt, 0, true)); e.up(1, ralt)
        e.maps = listOf(Mapping(ralt, 1))
        assertEquals(1, e.down(1, ralt, 0, true)); assertEquals(1, e.up(1, ralt))
    }

    @Test fun nothingDropsTheKey() {
        val e = engine(Mapping(caps, KeyNames.NOTHING))
        assertEquals(0, e.down(1, caps, 0, true))
        assertEquals(0, e.up(1, caps))
    }

    @Test fun virtualEventsAreNeverMapped() {
        val e = engine(Mapping(caps, ctrl))
        assertEquals(caps, e.down(1, caps, 0, false))
        assertEquals(caps, e.up(1, caps))
    }

    @Test fun replacementKeepsOneMappingPerSourceKey() {
        val a = KeyMappings.with(emptyList(), Mapping(ralt, sup))!!
        val b = KeyMappings.with(a, Mapping(ralt, 1))!!
        assertEquals(listOf(Mapping(ralt, 1)), b)
        // changing keeps the row's place
        val c = KeyMappings.with(listOf(Mapping(caps, ctrl), Mapping(ralt, sup)), Mapping(caps, 15), replacing = 0)!!
        assertEquals(listOf(Mapping(caps, 15), Mapping(ralt, sup)), c)
        // changing a row to another row's source key replaces that row too
        val d = KeyMappings.with(listOf(Mapping(caps, ctrl), Mapping(ralt, sup)), Mapping(ralt, 1), replacing = 0)!!
        assertEquals(listOf(Mapping(ralt, 1)), d)
    }

    @Test fun selfMappingIsRefused() {
        assertNotNull(KeyMappings.refusal(1, 1))
        assertNull(KeyMappings.with(emptyList(), Mapping(1, 1)))
        assertNull(KeyMappings.refusal(1, 0))
    }

    @Test fun jsonRoundTrip() {
        val l = listOf(Mapping(caps, ctrl), Mapping(ralt, sup), Mapping(158, 0))
        val s = KeyMappings.toJson(l)
        assertTrue(s, s.startsWith("{\"v\":1,\"maps\":["))
        assertEquals(l, KeyMappings.parse(s))
        assertEquals("""{"v":1,"maps":[]}""", KeyMappings.toJson(emptyList()))
    }

    @Test fun twoKeyboardsHoldTheSameKeyApart() {
        val e = engine(Mapping(caps, ctrl))
        assertEquals(ctrl, e.down(1, caps, 0, true))
        assertEquals(caps, e.down(2, caps, 0, false)) // another keyboard, not eligible
        assertEquals(caps, e.up(2, caps)) // its release does not take the first one's record
        assertEquals(ctrl, e.up(1, caps))
        // both eligible, the mapping removed between the two presses
        assertEquals(ctrl, e.down(1, caps, 0, true))
        e.maps = emptyList()
        assertEquals(caps, e.down(2, caps, 0, true))
        assertEquals(caps, e.up(2, caps))
        assertEquals(ctrl, e.up(1, caps))
    }

    @Test fun releaseWithoutPressIsItselfAndIneligiblePressesAreNotRecorded() {
        val e = engine(Mapping(caps, ctrl))
        assertEquals(caps, e.up(1, caps)) // UP without DOWN
        assertEquals(caps, e.down(1, caps, 0, false)) // the key row's Caps Lock is not mapped
        e.maps = emptyList(); e.maps = listOf(Mapping(caps, ctrl))
        assertEquals(caps, e.up(1, caps)) // and nothing was recorded for its release
        assertEquals(caps, e.down(1, caps, 1, true)) // a repeat with no press recorded
        e.down(1, caps, 0, true)
        e.clear() // focus lost
        assertEquals(caps, e.up(1, caps))
    }

    @Test fun claimsPairEveryTakenDownWithItsUp() {
        val c = Claims()
        val a = Claims.id(3, 125, 117); val b = Claims.id(4, 125, 117); val noScan = Claims.id(3, 0, 4)
        assertNull(c.release(a)) // an UP never taken is not ours
        c.claim(a, true); c.claim(noScan, false)
        assertEquals(true, c.forwarded(a)); assertNull(c.forwarded(b))
        assertNull(c.release(b)) // the other keyboard's key is separate
        assertEquals(true, c.release(a)); assertNull(c.release(a)) // once
        assertEquals(false, c.release(noScan))
    }

    @Test fun unknownVersionIsKeptAndNeverOverwritten() {
        val v2 = """{"v":2,"maps":[{"from":58,"to":29,"kbd":""}]}"""
        assertEquals(emptyList<Mapping>(), KeyMappings.parse(v2))
        assertTrue(KeyMappings.unknownVersion(v2))
        assertNull(KeyMappings.merged(v2, listOf(Mapping(ralt, sup))))
        assertTrue(!KeyMappings.unknownVersion(null) && !KeyMappings.unknownVersion("{not json") && !KeyMappings.unknownVersion("""{"v":1,"maps":[]}"""))
        assertNotNull(KeyMappings.merged("{not json", listOf(Mapping(ralt, sup))))
    }

    @Test fun entriesWithAKeyboardAreSkippedButSurviveASave() {
        val raw = """{"v":1,"maps":[{"from":58,"to":29,"kbd":""},{"from":58,"to":1,"kbd":"046d:b369"}]}"""
        assertEquals(listOf(Mapping(58, 29)), KeyMappings.parse(raw)) // only the any-keyboard entry is matched
        assertEquals(null, KeyMappings.find(KeyMappings.parse("""{"v":1,"maps":[{"from":58,"to":1,"kbd":"x"}]}"""), 58))
        val saved = KeyMappings.merged(raw, listOf(Mapping(ralt, sup)))!!
        assertEquals(listOf(Mapping(ralt, sup)), KeyMappings.parse(saved))
        assertTrue(saved, saved.contains("046d:b369"))
        val again = KeyMappings.merged(saved, emptyList())!! // all removed: the keyboard's entry stays
        assertEquals(emptyList<Mapping>(), KeyMappings.parse(again))
        assertTrue(again, again.contains("046d:b369"))
    }

    @Test fun damagedOrUnknownJsonIsEmpty() {
        assertEquals(emptyList<Mapping>(), KeyMappings.parse(null))
        assertEquals(emptyList<Mapping>(), KeyMappings.parse("{not json"))
        assertEquals(emptyList<Mapping>(), KeyMappings.parse("""{"v":2,"maps":[{"from":58,"to":29,"kbd":""}]}"""))
        assertEquals(listOf(Mapping(58, 29)), KeyMappings.parse("""{"v":1,"maps":[{"from":58,"to":29},{"from":"x"},{"from":5,"to":5}]}"""))
    }

    @Test fun namesAndSuggestions() {
        assertEquals("Caps Lock → Ctrl", KeyNames.suggestions[0].label)
        assertEquals(listOf("Caps Lock → Ctrl", "Right Alt → Super", "Language switch → Super", "Search → Super", "Back → Esc"),
            KeyNames.suggestions.map { it.label })
        val all = KeyNames.groups.flatMap { g -> g.keys.map { it.first } }
        assertEquals(all.size, all.toSet().size)
        assertEquals("F12", KeyNames.target(88)); assertEquals("F1", KeyNames.target(59))
        assertEquals("F13", KeyNames.source(183))
    }
}
