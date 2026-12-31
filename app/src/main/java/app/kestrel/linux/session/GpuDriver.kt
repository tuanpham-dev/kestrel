package app.kestrel.linux.session

import java.io.File
import java.util.Locale
import java.util.UUID

/** The session's drawing driver. Recorded once at session start; every consumer reads that record. */
enum class Driver { SOFTWARE, TURNIP, VENUS }

/** How Venus frames reach the screen, decided per session by the probe's test allocation. */
enum class Route { DIRECT, FALLBACK }

/** The GPU families the app knows by name. [vendorId] is the Vulkan vendor id; [label] matches device names. */
enum class Family(val vendorId: Int, val label: String) {
    ADRENO(0x5143, "Adreno"),
    MALI(0x13B5, "Mali"),
    XCLIPSE(0x1002, "Xclipse"),
    POWERVR(0x1010, "PowerVR"),
}

enum class DeviceType { OTHER, INTEGRATED, DISCRETE, VIRTUAL, CPU }

/** One physical device from the render server's probe enumeration; [vendorId] null = the answer carried none. */
data class ProbeDevice(val vendorId: Int?, val name: String, val type: DeviceType = DeviceType.OTHER)

/** The probe's first step: an answer (even when the worker died after giving it) or nothing usable. */
sealed class Enumeration {
    data class Answered(val devices: List<ProbeDevice>) : Enumeration()
    /** No answer: death before answering, timeout, or the server could not launch. */
    object Failed : Enumeration()
}

/** The probe's second step: the route the AHB test allocation selects. Worker death there is a failed probe. */
enum class RouteTest { DIRECT, FALLBACK, FAILED }

/** Everything the one-time choice reads. Plain values, so the choice is a pure function. */
data class GpuSignals(
    val adrenoNode: Boolean,
    val familyNode: Boolean = false,
    val cached: Family? = null,
    /** The probe's phase 1, or null when no probe ran. */
    val enumeration: Enumeration? = null,
    /** The probe's phase 2, or null when it did not run. */
    val routeTest: RouteTest? = null,
    /** The system's "GPU rendering" switch. */
    val gpuSwitch: Boolean = true,
    /** The stored hidden "Use Android's graphics driver" preference. */
    val hiddenSwitch: Boolean = false,
    val playBuild: Boolean = false,
    val breakerSet: Boolean = false,
    /** The Mesa tree about to be mounted holds the Venus ICD manifest. */
    val venusManifest: Boolean = true,
)

/** Why the session got its driver: the cause the session log names when it is software. */
enum class Reason { TURNIP, SWITCH_OFF, BREAKER, NO_PROBE, PROBE_FAILED, NO_GPU, ROUTE_FAILED, NO_VENUS_MESA, VENUS }

data class Choice(val driver: Driver, val route: Route?, val reason: Reason)

object GpuDriver {
    private val SOFTWARE_NAMES = listOf("swiftshader", "lavapipe", "angle")

    private fun software(d: ProbeDevice) =
        d.type == DeviceType.CPU || SOFTWARE_NAMES.any { d.name.lowercase(Locale.ROOT).contains(it) }

    /**
     * The first family a physical device in [devices] matches: its vendor id is the family's or, with no
     * vendor id, its name contains the family's name (case-insensitive). Software devices never match.
     */
    fun matchesFamily(devices: List<ProbeDevice>): Family? {
        for (d in devices) {
            if (software(d)) continue
            // vendor id or name: some drivers report an id the table does not know but name the family
            val f = Family.values().firstOrNull {
                d.vendorId == it.vendorId || d.name.lowercase(Locale.ROOT).contains(it.label.lowercase(Locale.ROOT))
            }
            if (f != null) return f
        }
        return null
    }

    /** The hidden switch counts in the standard build only. */
    fun hiddenOn(hiddenSwitch: Boolean, playBuild: Boolean) = hiddenSwitch && !playBuild

    /**
     * Whether a probe is worth attempting: no Adreno node, a family node present, a family cached, or the
     * hidden switch on. A cached Adreno does not count: with the node present it only records an earlier
     * hidden-switch probe and Turnip needs no probe, so it must not start a render server on every start.
     */
    fun shouldProbe(adrenoNode: Boolean, familyNode: Boolean, cached: Family?, hiddenSwitch: Boolean, playBuild: Boolean): Boolean =
        !adrenoNode || familyNode || (cached != null && cached != Family.ADRENO) || hiddenOn(hiddenSwitch, playBuild)

    fun shouldProbe(s: GpuSignals) = s.gpuSwitch && !(s.breakerSet && venusCandidate(s)) &&
        shouldProbe(s.adrenoNode, s.familyNode, s.cached, s.hiddenSwitch, s.playBuild)

    /** The device can only be on Venus (not Turnip): no Adreno node, or the hidden switch is on. */
    private fun venusCandidate(s: GpuSignals) = !s.adrenoNode || hiddenOn(s.hiddenSwitch, s.playBuild)

    private fun sw(r: Reason) = Choice(Driver.SOFTWARE, null, r)

    /**
     * The one-time choice. Switch off is software; an Adreno node without the hidden switch is Turnip
     * (the breaker and the probe never touch it); otherwise Venus needs the breaker clear, the Mesa tree's
     * Venus manifest, a probe enumeration that names a supported device, and a route test that did not fail.
     */
    fun choose(s: GpuSignals): Choice {
        if (!s.gpuSwitch) return sw(Reason.SWITCH_OFF)
        if (!venusCandidate(s)) return Choice(Driver.TURNIP, null, Reason.TURNIP)
        if (s.breakerSet) return sw(Reason.BREAKER)
        if (!s.venusManifest) return sw(Reason.NO_VENUS_MESA)
        val e = s.enumeration ?: return sw(Reason.NO_PROBE)
        if (e !is Enumeration.Answered) return sw(Reason.PROBE_FAILED)
        if (matchesFamily(e.devices) == null) return sw(Reason.NO_GPU)
        return when (s.routeTest) {
            RouteTest.DIRECT -> Choice(Driver.VENUS, Route.DIRECT, Reason.VENUS)
            RouteTest.FALLBACK -> Choice(Driver.VENUS, Route.FALLBACK, Reason.VENUS)
            RouteTest.FAILED, null -> sw(Reason.ROUTE_FAILED)
        }
    }

    /**
     * The cache after a probe: written only on a successful enumeration (the matched family, or cleared when
     * the answer names no supported device), overwriting any stale entry; a failed probe leaves it untouched.
     */
    fun cacheAfter(current: Family?, enumeration: Enumeration?): Family? = when (enumeration) {
        is Enumeration.Answered -> matchesFamily(enumeration.devices)
        else -> current
    }

    /**
     * The route test's result as the session uses it. While the direct route is not enabled the test is advisory
     * (logged by the caller): whatever it answered, a Venus session takes the fallback, never software.
     */
    fun effectiveRouteTest(test: RouteTest?, directEnabled: Boolean): RouteTest? =
        if (directEnabled || test == null) test else RouteTest.FALLBACK

    /**
     * Whether a render server's exit trips the breaker: only an unforced exit of a server that had its socket
     * (an exit before that is a probe failure) and still belongs to the current attempt.
     */
    fun exitTripsBreaker(ending: Boolean, ready: Boolean, currentAttempt: Boolean) = !ending && ready && currentAttempt

    /** A kill acts only on the server of the attempt it is for; null = a Stop's kill of whichever runs. */
    fun killApplies(serverAttempt: Int, forAttempt: Int?) = forAttempt == null || serverAttempt == forAttempt

    /** The guest self-test's failure marker in the run folder (written by `kestrel-init`; text = the reason). */
    const val SELFTEST_MARKER = "venus-selftest-failed"

    /** The enumerated devices as one log line, for the session log. */
    fun describeDevices(devices: List<ProbeDevice>): String =
        if (devices.isEmpty()) "none" else devices.joinToString("; ") { "${it.name} (vendor ${it.vendorId?.let { v -> "0x%04x".format(v) } ?: "?"}, ${it.type.name.lowercase()})" }

    /**
     * The guest self-test's verdict: when its marker exists in [run], the breaker trips at once and the reason
     * (the marker's text) is returned for the log; null while there is none. Tripping again is harmless.
     */
    fun selftestFailure(run: File, breaker: GpuBreaker): String? {
        val f = File(run, SELFTEST_MARKER)
        val reason = try { if (f.isFile) f.readText().trim().ifEmpty { "(no reason given)" } else null } catch (_: Exception) { null } ?: return null
        breaker.trip()
        return reason
    }

    /** Preference storage: `vendorId:name`, or null/absent when nothing is cached. */
    fun encodeCache(f: Family?): String? = f?.let { "${it.vendorId}:${it.label}" }
    fun decodeCache(s: String?): Family? = s?.let { v -> Family.values().firstOrNull { encodeCache(it) == v } }

    /** Preference names the settings screens and the supervisor share. */
    const val PREF_CACHE = "gpu_family"
    const val PREF_HIDDEN = "venus_hidden"
}

/** The breaker's file access, behind a seam the tests fake. */
interface BreakerStore {
    fun read(): String?
    fun write(text: String)
    fun delete()
}

class FileBreakerStore(private val file: File) : BreakerStore {
    override fun read(): String? = try { if (file.isFile) file.readText() else null } catch (_: Exception) { null }
    override fun write(text: String) {
        val tmp = File(file.parentFile, "${file.name}.${UUID.randomUUID()}.tmp")
        try {
            file.parentFile?.mkdirs()
            tmp.writeText(text)
            tmp.renameTo(file)
        } catch (_: Exception) {
        } finally {
            tmp.delete()
        }
    }
    override fun delete() { file.delete() }
}

/**
 * The per-system crash-loop breaker, in its own file (never the `session-running` repair marker).
 * Any content = set. "attempt" is written at Venus launch and removed by a clean end; "tripped" is
 * written the moment the render server dies and survives a clean Stop. Only the GPU switch's off to on
 * clears a trip, or an attempt left by an abnormal end.
 */
class GpuBreaker(private val store: BreakerStore) {
    val isSet get() = store.read() != null

    fun markAttempted() {
        if (store.read() == null) store.write(ATTEMPT)
    }

    /** A clean end: launcher exit 0, or a user Stop without its timeout kill. A trip stays. */
    fun clearOnCleanEnd() {
        if (store.read() == ATTEMPT) store.delete()
    }

    fun trip() = store.write(TRIPPED)

    /** The GPU switch changed: off to on clears the breaker. */
    fun onSwitchChanged(was: Boolean, now: Boolean) {
        if (!was && now) store.delete()
    }

    companion object {
        const val FILE = "gpu-breaker"
        private const val ATTEMPT = "attempt\n"
        private const val TRIPPED = "tripped\n"
        fun forState(state: File) = GpuBreaker(FileBreakerStore(File(state, FILE)))
    }
}
