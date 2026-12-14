package app.kestrel.linux

import app.kestrel.linux.session.DeviceType
import app.kestrel.linux.session.Enumeration
import app.kestrel.linux.session.GpuDriver
import app.kestrel.linux.session.Family
import app.kestrel.linux.session.RouteTest
import app.kestrel.linux.session.Supervisor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The probe workers' output grammar (runtime/venus/probe.c) and how the supervisor reads it. */
class VenusProbeTest {
    @Test fun enumerationAnswered() {
        val e = Supervisor.parseEnumeration(listOf("GPU 13b5 1 Mali-G715", "GPU 10005 4 llvmpipe (LLVM 15)", "ANSWER"))
        e as Enumeration.Answered
        assertEquals(2, e.devices.size)
        assertEquals(0x13b5, e.devices[0].vendorId)
        assertEquals("Mali-G715", e.devices[0].name)
        assertEquals(DeviceType.CPU, e.devices[1].type)
        assertEquals(Family.MALI, GpuDriver.matchesFamily(e.devices))
    }

    @Test fun enumerationWithoutAnswerLineFails() {
        assertTrue(Supervisor.parseEnumeration(emptyList()) is Enumeration.Failed)
        assertTrue(Supervisor.parseEnumeration(listOf("GPU 13b5 1 Mali-G715")) is Enumeration.Failed)
        assertTrue(Supervisor.parseEnumeration(listOf("ERROR instance")) is Enumeration.Failed)
    }

    @Test fun answerWithNoDevicesIsAnAnswer() {
        assertEquals(Enumeration.Answered(emptyList()), Supervisor.parseEnumeration(listOf("ANSWER")))
    }

    @Test fun routeLines() {
        assertEquals(RouteTest.DIRECT, Supervisor.parseRoute(listOf("ROUTE direct")))
        assertEquals(RouteTest.FALLBACK, Supervisor.parseRoute(listOf("ROUTE fallback no-ahb-extension")))
        assertEquals(RouteTest.FAILED, Supervisor.parseRoute(listOf("ROUTE failed device")))
        assertEquals(RouteTest.FAILED, Supervisor.parseRoute(emptyList()))
    }
}
