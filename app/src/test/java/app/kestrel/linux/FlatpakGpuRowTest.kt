package app.kestrel.linux

import app.kestrel.linux.ui.settings.FlatpakGpuRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlatpakGpuRowTest {
    @Test fun enabledWhenGpuOnAndAdreno() {
        val st = FlatpakGpuRow.state(gpuSetting = true, hasAdreno = true)
        assertTrue(st.enabled)
        assertEquals(
            "Flatpak apps draw and play video on the GPU. Off: software, for troubleshooting. Applies to Flatpak apps you open from now on",
            st.summary,
        )
    }

    @Test fun disabledWhenGpuRenderingOff() {
        val st = FlatpakGpuRow.state(gpuSetting = false, hasAdreno = true)
        assertFalse(st.enabled)
        assertEquals("Needs GPU rendering", st.summary)
    }

    @Test fun disabledWithoutAdreno() {
        val st = FlatpakGpuRow.state(gpuSetting = true, hasAdreno = false)
        assertFalse(st.enabled)
        assertEquals("Needs an Adreno GPU", st.summary)
    }

    @Test fun noAdrenoWinsOverGpuOff() {
        val st = FlatpakGpuRow.state(gpuSetting = false, hasAdreno = false)
        assertFalse(st.enabled)
        assertEquals("Needs an Adreno GPU", st.summary)
    }
}
