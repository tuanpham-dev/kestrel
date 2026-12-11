package app.kestrel.linux.ui.settings

/**
 * The "GPU for Flatpak apps" row's state (Settings → Display → Graphics), as a pure function of
 * the stored GPU rendering setting and whether the device has an Adreno GPU. The row follows the
 * stored GPU rendering setting at once; what Flatpak apps actually do follows the running session.
 */
object FlatpakGpuRow {
    data class State(val enabled: Boolean, val summary: String)

    fun state(gpuSetting: Boolean, hasAdreno: Boolean): State = when {
        !hasAdreno -> State(enabled = false, summary = "Needs an Adreno GPU")
        !gpuSetting -> State(enabled = false, summary = "Needs GPU rendering")
        else -> State(
            enabled = true,
            summary = "Flatpak apps draw and play video on the GPU. Off: software, for troubleshooting. Applies to Flatpak apps you open from now on",
        )
    }
}
