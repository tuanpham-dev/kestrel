package app.kestrel.linux

import app.kestrel.linux.session.BreakerStore
import app.kestrel.linux.session.Choice
import app.kestrel.linux.session.DeviceType
import app.kestrel.linux.session.Driver
import app.kestrel.linux.session.Enumeration
import app.kestrel.linux.session.Family
import app.kestrel.linux.session.GpuBreaker
import app.kestrel.linux.session.GpuDriver
import app.kestrel.linux.session.GpuSignals
import app.kestrel.linux.session.ProbeDevice
import app.kestrel.linux.session.Reason
import app.kestrel.linux.session.Route
import app.kestrel.linux.session.RouteTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuDriverTest {
    private fun dev(vendor: Int?, name: String, type: DeviceType = DeviceType.INTEGRATED) = ProbeDevice(vendor, name, type)
    private fun answer(vararg d: ProbeDevice) = Enumeration.Answered(d.toList())
    private val mali = answer(dev(0x13B5, "Mali-G715"))
    private val xclipse = answer(dev(0x1002, "Samsung Xclipse 940"))
    private val powervr = answer(dev(0x1010, "PowerVR D-Series"))
    private val adrenoEnum = answer(dev(0x5143, "Adreno (TM) 650"))

    private fun venus(e: Enumeration?, route: RouteTest? = RouteTest.DIRECT, vararg mod: (GpuSignals) -> GpuSignals): Choice {
        var s = GpuSignals(adrenoNode = false, enumeration = e, routeTest = route)
        for (m in mod) s = m(s)
        return GpuDriver.choose(s)
    }

    // matching
    @Test fun vendorIdMatchesEachFamily() {
        assertEquals(Family.ADRENO, GpuDriver.matchesFamily(adrenoEnum.devices))
        assertEquals(Family.MALI, GpuDriver.matchesFamily(mali.devices))
        assertEquals(Family.XCLIPSE, GpuDriver.matchesFamily(xclipse.devices))
        assertEquals(Family.POWERVR, GpuDriver.matchesFamily(powervr.devices))
    }

    @Test fun nameOrVendorIdMatches() {
        assertEquals(Family.MALI, GpuDriver.matchesFamily(listOf(dev(null, "ARM mali-g57"))))
        assertEquals(Family.POWERVR, GpuDriver.matchesFamily(listOf(dev(null, "POWERVR BXM"))))
        assertEquals(Family.XCLIPSE, GpuDriver.matchesFamily(listOf(dev(null, "xclipse 920"))))
        assertEquals(Family.ADRENO, GpuDriver.matchesFamily(listOf(dev(null, "Adreno 740"))))
        // vendor id or name: an unknown vendor id with the family's name still matches (and the known id alone does)
        assertEquals(Family.MALI, GpuDriver.matchesFamily(listOf(dev(0x10DE, "Mali-G715"))))
        assertEquals(Family.MALI, GpuDriver.matchesFamily(listOf(dev(0x13B5, "Some Device"))))
        assertNull(GpuDriver.matchesFamily(listOf(dev(0x10DE, "GeForce"))))
    }

    @Test fun softwareDevicesNeverMatch() {
        assertNull(GpuDriver.matchesFamily(listOf(dev(0x13B5, "Mali", DeviceType.CPU))))
        assertNull(GpuDriver.matchesFamily(listOf(dev(null, "SwiftShader Mali"))))
        assertNull(GpuDriver.matchesFamily(listOf(dev(0x13B5, "llvmpipe lavapipe"))))
        assertNull(GpuDriver.matchesFamily(listOf(dev(null, "ANGLE (Mali-G78)"))))
        assertEquals(Family.MALI, GpuDriver.matchesFamily(listOf(dev(null, "lavapipe", DeviceType.CPU), dev(0x13B5, "Mali-G78"))))
    }

    @Test fun emptyEnumerationMatchesNothing() = assertNull(GpuDriver.matchesFamily(emptyList()))

    // choice: each family, switch on and off
    @Test fun adrenoIsTurnipWithSwitchOnAndSoftwareWithItOff() {
        val on = GpuDriver.choose(GpuSignals(adrenoNode = true))
        assertEquals(Choice(Driver.TURNIP, null, Reason.TURNIP), on)
        assertEquals(Choice(Driver.SOFTWARE, null, Reason.SWITCH_OFF), GpuDriver.choose(GpuSignals(adrenoNode = true, gpuSwitch = false)))
    }

    @Test fun nonSnapdragonFamiliesChooseVenusWhenSwitchOn() {
        for (e in listOf(mali, xclipse, powervr)) {
            assertEquals(Choice(Driver.VENUS, Route.DIRECT, Reason.VENUS), venus(e))
        }
    }

    @Test fun nonSnapdragonFamiliesChooseSoftwareWhenSwitchOff() {
        for (e in listOf(mali, xclipse, powervr)) {
            assertEquals(Choice(Driver.SOFTWARE, null, Reason.SWITCH_OFF), venus(e, mod = arrayOf({ s: GpuSignals -> s.copy(gpuSwitch = false) })))
        }
    }

    @Test fun noFamilyIsSoftware() {
        assertEquals(Reason.NO_GPU, venus(answer()).reason)
        assertEquals(Reason.NO_GPU, venus(answer(dev(0x10DE, "Other"))).reason)
        assertEquals(Reason.NO_GPU, venus(answer(dev(null, "lavapipe", DeviceType.CPU))).reason)
        assertEquals(Driver.SOFTWARE, venus(answer()).driver)
    }

    @Test fun enumerationFailureMeansNoFamily() {
        assertEquals(Choice(Driver.SOFTWARE, null, Reason.PROBE_FAILED), venus(Enumeration.Failed))
        assertEquals(Choice(Driver.SOFTWARE, null, Reason.NO_PROBE), venus(null))
    }

    @Test fun inaccessibleAdrenoNodeCountsAsAbsent() {
        // the caller passes adrenoNode=false for a node it could not stat/open: enumeration decides
        assertEquals(Driver.VENUS, GpuDriver.choose(GpuSignals(adrenoNode = false, enumeration = adrenoEnum, routeTest = RouteTest.DIRECT)).driver)
        assertEquals(Driver.SOFTWARE, GpuDriver.choose(GpuSignals(adrenoNode = false, enumeration = Enumeration.Failed)).driver)
    }

    // hidden switch and playBuild
    @Test fun hiddenSwitchOnAdrenoStandardBuildChoosesVenus() {
        val s = GpuSignals(adrenoNode = true, hiddenSwitch = true, enumeration = adrenoEnum, routeTest = RouteTest.FALLBACK)
        assertEquals(Choice(Driver.VENUS, Route.FALLBACK, Reason.VENUS), GpuDriver.choose(s))
    }

    @Test fun hiddenSwitchOnAdrenoPlayBuildStaysTurnip() {
        val s = GpuSignals(adrenoNode = true, hiddenSwitch = true, playBuild = true, enumeration = adrenoEnum, routeTest = RouteTest.DIRECT)
        assertEquals(Driver.TURNIP, GpuDriver.choose(s).driver)
        assertFalse(GpuDriver.shouldProbe(s))
    }

    @Test fun hiddenSwitchOffAdrenoStaysTurnipWithoutProbe() {
        val s = GpuSignals(adrenoNode = true, hiddenSwitch = false, cached = Family.ADRENO)
        assertEquals(Driver.TURNIP, GpuDriver.choose(s).driver)
        assertFalse(GpuDriver.shouldProbe(s))
    }

    @Test fun hiddenSwitchOnAdrenoWithSwitchOffIsSoftware() {
        val s = GpuSignals(adrenoNode = true, hiddenSwitch = true, gpuSwitch = false, enumeration = adrenoEnum, routeTest = RouteTest.DIRECT)
        assertEquals(Reason.SWITCH_OFF, GpuDriver.choose(s).reason)
        assertFalse(GpuDriver.shouldProbe(s))
    }

    @Test fun playBuildNonSnapdragonStillChoosesVenus() {
        assertEquals(Driver.VENUS, venus(mali, mod = arrayOf({ s: GpuSignals -> s.copy(playBuild = true, hiddenSwitch = true) })).driver)
    }

    // breaker in the choice
    @Test fun breakerSetChoosesSoftwareForVenusCandidates() {
        val b = { s: GpuSignals -> s.copy(breakerSet = true) }
        assertEquals(Choice(Driver.SOFTWARE, null, Reason.BREAKER), venus(mali, mod = arrayOf(b)))
        val hidden = GpuSignals(adrenoNode = true, hiddenSwitch = true, breakerSet = true, enumeration = adrenoEnum, routeTest = RouteTest.DIRECT)
        assertEquals(Reason.BREAKER, GpuDriver.choose(hidden).reason)
        assertFalse(GpuDriver.shouldProbe(hidden))
    }

    @Test fun breakerNeverTouchesTurnip() {
        assertEquals(Driver.TURNIP, GpuDriver.choose(GpuSignals(adrenoNode = true, breakerSet = true)).driver)
    }

    @Test fun missingVenusManifestIsSoftware() {
        assertEquals(Reason.NO_VENUS_MESA, venus(mali, mod = arrayOf({ s: GpuSignals -> s.copy(venusManifest = false) })).reason)
    }

    // route test
    @Test fun routeTestSelectsRouteAndFailureIsSoftware() {
        assertEquals(Route.DIRECT, venus(mali, RouteTest.DIRECT).route)
        assertEquals(Route.FALLBACK, venus(mali, RouteTest.FALLBACK).route)
        assertEquals(Choice(Driver.SOFTWARE, null, Reason.ROUTE_FAILED), venus(mali, RouteTest.FAILED))
        assertEquals(Reason.ROUTE_FAILED, venus(mali, null).reason)
    }

    // shouldProbe cells
    @Test fun shouldProbeCells() {
        assertTrue(GpuDriver.shouldProbe(adrenoNode = false, familyNode = false, cached = null, hiddenSwitch = false, playBuild = false))
        assertTrue(GpuDriver.shouldProbe(adrenoNode = true, familyNode = true, cached = null, hiddenSwitch = false, playBuild = false))
        assertTrue(GpuDriver.shouldProbe(adrenoNode = true, familyNode = false, cached = Family.MALI, hiddenSwitch = false, playBuild = false))
        assertTrue(GpuDriver.shouldProbe(adrenoNode = true, familyNode = false, cached = null, hiddenSwitch = true, playBuild = false))
        assertFalse(GpuDriver.shouldProbe(adrenoNode = true, familyNode = false, cached = null, hiddenSwitch = true, playBuild = true))
        assertFalse(GpuDriver.shouldProbe(adrenoNode = true, familyNode = false, cached = null, hiddenSwitch = false, playBuild = false))
        assertFalse(GpuDriver.shouldProbe(adrenoNode = true, familyNode = false, cached = Family.ADRENO, hiddenSwitch = false, playBuild = false))
    }

    // cache
    @Test fun cacheMissAttemptsProbeAndHitSuppliesFamily() {
        assertTrue(GpuDriver.shouldProbe(GpuSignals(adrenoNode = false, cached = null)))
        val hit = GpuSignals(adrenoNode = true, cached = Family.XCLIPSE)
        assertTrue(GpuDriver.shouldProbe(hit))
        assertEquals(Family.XCLIPSE, hit.cached)
    }

    @Test fun cacheWrittenOnSuccessfulEnumeration() {
        assertEquals(Family.MALI, GpuDriver.cacheAfter(null, mali))
    }

    @Test fun staleCacheOverwrittenBySuccess() {
        assertEquals(Family.POWERVR, GpuDriver.cacheAfter(Family.MALI, powervr))
        assertNull(GpuDriver.cacheAfter(Family.MALI, answer()))
    }

    @Test fun failedProbeWritesNoCacheEntry() {
        assertNull(GpuDriver.cacheAfter(null, Enumeration.Failed))
        assertNull(GpuDriver.cacheAfter(null, null))
        assertEquals(Family.MALI, GpuDriver.cacheAfter(Family.MALI, Enumeration.Failed))
    }

    @Test fun cacheEncodingRoundTrips() {
        for (f in Family.values()) assertEquals(f, GpuDriver.decodeCache(GpuDriver.encodeCache(f)))
        assertNull(GpuDriver.decodeCache(null))
        assertNull(GpuDriver.decodeCache("garbage"))
        assertEquals("${0x13B5}:Mali", GpuDriver.encodeCache(Family.MALI))
    }

    // breaker file logic
    private class Fake(var text: String? = null) : BreakerStore {
        override fun read() = text
        override fun write(text: String) { this.text = text }
        override fun delete() { text = null }
    }

    @Test fun breakerAttemptThenCleanEndClears() {
        val f = Fake(); val b = GpuBreaker(f)
        assertFalse(b.isSet)
        b.markAttempted()
        assertTrue(b.isSet)
        b.clearOnCleanEnd()
        assertFalse(b.isSet)
    }

    @Test fun breakerAttemptLeftByAbnormalEndStaysSet() {
        val f = Fake(); GpuBreaker(f).markAttempted()
        assertTrue(GpuBreaker(f).isSet) // next start's view: no clean end happened
    }

    @Test fun deathTripSurvivesCleanStop() {
        val f = Fake(); val b = GpuBreaker(f)
        b.markAttempted()
        b.trip()
        b.clearOnCleanEnd()
        assertTrue(b.isSet)
    }

    @Test fun markAttemptedDoesNotDowngradeATrip() {
        val f = Fake(); val b = GpuBreaker(f)
        b.trip()
        b.markAttempted()
        b.clearOnCleanEnd()
        assertTrue(b.isSet)
    }

    @Test fun offToOnClearsOnlyThatTransition() {
        val f = Fake(); val b = GpuBreaker(f)
        b.trip()
        b.onSwitchChanged(was = true, now = true)
        assertTrue(b.isSet)
        b.onSwitchChanged(was = true, now = false)
        assertTrue(b.isSet)
        b.onSwitchChanged(was = false, now = true)
        assertFalse(b.isSet)
        b.markAttempted()
        b.onSwitchChanged(was = false, now = true)
        assertFalse(b.isSet)
    }

    @Test fun breakerFileIsNotTheRepairMarker() {
        assertEquals("gpu-breaker", GpuBreaker.FILE)
        assertFalse(GpuBreaker.FILE == "session-running")
    }

    // review 5, 8, 10 and the guest self-test
    @Test fun routeTestIsAdvisoryWhileDirectIsDisabled() {
        for (t in listOf(RouteTest.DIRECT, RouteTest.FALLBACK, RouteTest.FAILED))
            assertEquals(RouteTest.FALLBACK, GpuDriver.effectiveRouteTest(t, false))
        assertNull(GpuDriver.effectiveRouteTest(null, false))
        assertEquals(RouteTest.FAILED, GpuDriver.effectiveRouteTest(RouteTest.FAILED, true))
        assertEquals(RouteTest.DIRECT, GpuDriver.effectiveRouteTest(RouteTest.DIRECT, true))
        // a failed advisory test ends in a Venus session on the fallback route, never software
        val e = GpuDriver.effectiveRouteTest(RouteTest.FAILED, false)
        assertEquals(Choice(Driver.VENUS, Route.FALLBACK, Reason.VENUS), venus(mali, e))
    }

    @Test fun serverKillsActOnlyOnTheirOwnAttempt() {
        assertTrue(GpuDriver.killApplies(3, 3))
        assertFalse(GpuDriver.killApplies(4, 3))
        assertTrue(GpuDriver.killApplies(4, null))
    }

    @Test fun serverExitTripsOnlyWhenUnforcedReadyAndCurrent() {
        assertTrue(GpuDriver.exitTripsBreaker(ending = false, ready = true, currentAttempt = true))
        assertFalse(GpuDriver.exitTripsBreaker(ending = true, ready = true, currentAttempt = true))
        assertFalse(GpuDriver.exitTripsBreaker(ending = false, ready = false, currentAttempt = true))
        assertFalse(GpuDriver.exitTripsBreaker(ending = false, ready = true, currentAttempt = false))
    }

    @Test fun selftestMarkerTripsTheBreakerWithItsReason() {
        val dir = java.nio.file.Files.createTempDirectory("kestrel-run").toFile()
        try {
            val store = Fake()
            val b = GpuBreaker(store)
            assertNull(GpuDriver.selftestFailure(dir, b))
            assertFalse(b.isSet)
            java.io.File(dir, GpuDriver.SELFTEST_MARKER).writeText("glReadPixels returned zeros\n")
            assertEquals("glReadPixels returned zeros", GpuDriver.selftestFailure(dir, b))
            assertTrue(b.isSet)
            assertEquals("tripped\n", store.text)
            // the trip survives a clean end
            b.clearOnCleanEnd()
            assertTrue(b.isSet)
        } finally { dir.deleteRecursively() }
    }

    @Test fun deviceListLine() {
        assertEquals("none", GpuDriver.describeDevices(emptyList()))
        assertEquals("Mali-G715 (vendor 0x13b5, integrated)", GpuDriver.describeDevices(mali.devices))
    }
}
