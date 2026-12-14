package app.kestrel.linux

import app.kestrel.linux.session.Family
import app.kestrel.linux.ui.settings.FlatpakGpuRow
import app.kestrel.linux.ui.settings.GpuDetection
import app.kestrel.linux.ui.settings.GpuWording
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlatpakGpuRowTest {
    private val adreno = GpuDetection(adrenoNode = true)
    private val mali = GpuDetection(adrenoNode = false, cached = Family.MALI)
    private val none = GpuDetection(adrenoNode = false)
    private val plain = "Flatpak apps draw and play video on the GPU. Off: software, for troubleshooting. Applies to Flatpak apps you open from now on"
    private val experimental = "Flatpak apps draw and play video on the GPU through Android's driver (experimental). Off: software, for troubleshooting. Applies to Flatpak apps you open from now on"

    @Test fun enabledWhenGpuOnAndAdreno() {
        val st = FlatpakGpuRow.state(gpuSetting = true, detection = adreno)
        assertTrue(st.enabled)
        assertEquals(plain, st.summary)
    }

    @Test fun disabledWhenGpuRenderingOff() {
        for (d in listOf(adreno, mali)) {
            val st = FlatpakGpuRow.state(gpuSetting = false, detection = d)
            assertFalse(st.enabled)
            assertEquals("Needs GPU rendering", st.summary)
        }
    }

    @Test fun enabledWithExperimentalWordingOnVenusDevice() {
        for (f in listOf(Family.MALI, Family.XCLIPSE, Family.POWERVR)) {
            val st = FlatpakGpuRow.state(true, GpuDetection(adrenoNode = false, cached = f))
            assertTrue(st.enabled)
            assertEquals(experimental, st.summary)
        }
    }

    @Test fun disabledWithGenericSummaryWithoutAnyGpu() {
        val st = FlatpakGpuRow.state(gpuSetting = true, detection = none)
        assertFalse(st.enabled)
        assertEquals("Needs a supported GPU", st.summary)
    }

    @Test fun noGpuWinsOverGpuOff() {
        val st = FlatpakGpuRow.state(gpuSetting = false, detection = none)
        assertFalse(st.enabled)
        assertEquals("Needs a supported GPU", st.summary)
    }

    @Test fun adrenoWithHiddenSwitchIsExperimentalOnlyInStandardBuild() {
        assertEquals(experimental, FlatpakGpuRow.state(true, GpuDetection(true, Family.ADRENO, hiddenSwitch = true)).summary)
        // the Play build ignores the stored switch: Turnip wording, unchanged
        assertEquals(plain, FlatpakGpuRow.state(true, GpuDetection(true, Family.ADRENO, hiddenSwitch = true, playBuild = true)).summary)
    }

    @Test fun cachedAdrenoWithoutNodeIsNotVenus() {
        val d = GpuDetection(adrenoNode = false, cached = Family.ADRENO)
        assertEquals(plain, FlatpakGpuRow.state(true, d).summary)
    }

    @Test fun gpuRenderingSummaryNamesFamilyOrStaysGeneric() {
        val off = "Off: software rendering, for troubleshooting. Applies the next time Linux starts"
        assertEquals(off, GpuWording.renderingSummary(adreno))
        assertEquals(off, GpuWording.renderingSummary(GpuDetection(true, hiddenSwitch = true)))
        assertEquals("Android's Mali driver through Kestrel's renderer service. Experimental. $off", GpuWording.renderingSummary(mali))
        assertEquals("Android's GPU driver through Kestrel's renderer service. Experimental. $off", GpuWording.renderingSummary(none))
    }

    @Test fun gpuRenderingSummaryShowsPausedBreaker() {
        val paused = "GPU paused after a failed start — turn GPU rendering off and on to retry"
        assertEquals(paused, GpuWording.renderingSummary(mali, paused = true))
        assertEquals(paused, GpuWording.renderingSummary(none, paused = true))
        assertEquals(paused, GpuWording.renderingSummary(GpuDetection(true, hiddenSwitch = true), paused = true))
        // Turnip never sets the breaker: a leftover on a plain Adreno device does not change its wording
        assertEquals(GpuWording.renderingSummary(adreno), GpuWording.renderingSummary(adreno, paused = true))
        assertEquals(GpuWording.renderingSummary(mali), GpuWording.renderingSummary(mali, paused = false))
    }

    @Test fun wizardCardNeverNamesAdrenoOffAdreno() {
        assertEquals("Adreno through Turnip and Zink: games, WebGL, video", GpuWording.wizardCard(adreno, true))
        assertEquals("Games, WebGL and video", GpuWording.wizardCard(adreno, false))
        assertEquals("Android's Mali driver (experimental): games, WebGL, video", GpuWording.wizardCard(mali, true))
        assertEquals("Android's GPU driver (experimental): games, WebGL, video", GpuWording.wizardCard(none, true))
        for (d in listOf(mali, none)) for (w in listOf(true, false)) {
            val s = GpuWording.wizardCard(d, w)
            assertFalse(s.contains("Adreno") || s.contains("Turnip"))
            assertTrue(s.contains("experimental"))
        }
    }
}
