package app.kestrel.linux.ui.settings

import android.content.Context
import app.kestrel.linux.BuildConfig
import app.kestrel.linux.session.Family
import app.kestrel.linux.session.GpuDriver
import java.io.File

/**
 * What the settings and the wizard know about the device's GPU, without loading any driver: whether the
 * Adreno node is there, the family the last probe cached, and the stored hidden Venus switch. Every
 * user-visible GPU wording takes this, never a bare Adreno-node check.
 */
data class GpuDetection(
    val adrenoNode: Boolean,
    val cached: Family? = null,
    val hiddenSwitch: Boolean = false,
    val playBuild: Boolean = false,
) {
    /** The device's GPU family, or null when none is known (no Adreno node and nothing cached). */
    val family: Family? get() = if (adrenoNode) Family.ADRENO else cached

    /** Turnip draws by default: an Adreno node. */
    val turnip: Boolean get() = adrenoNode

    /** A supported GPU is known: the Adreno node, or a family from the last probe. */
    val known: Boolean get() = family != null

    /** Venus is, or will be, the session driver: a cached non-Adreno family, or the hidden switch on Adreno (standard build only). */
    val venus: Boolean get() = if (adrenoNode) GpuDriver.hiddenOn(hiddenSwitch, playBuild) else cached != null && cached != Family.ADRENO

    companion object {
        fun read(ctx: Context): GpuDetection {
            val p = ctx.getSharedPreferences("desktop", Context.MODE_PRIVATE)
            return GpuDetection(
                adrenoNode = File("/dev/kgsl-3d0").exists(),
                cached = GpuDriver.decodeCache(p.getString(GpuDriver.PREF_CACHE, null)),
                hiddenSwitch = p.getBoolean(GpuDriver.PREF_HIDDEN, false),
                playBuild = BuildConfig.PLAY,
            )
        }
    }
}

/** GPU wording shared by Settings and the wizard: the Adreno text is unchanged; elsewhere it is experimental. */
object GpuWording {
    private const val OFF = "Off: software rendering, for troubleshooting. Applies the next time Linux starts"

    /** Shown while the crash-loop breaker is set (a Venus start failed or its render server died). */
    const val PAUSED = "GPU paused after a failed start — turn GPU rendering off and on to retry"

    /** The system's "GPU rendering" switch summary; [paused] = the breaker is set (Venus only: Turnip never sets it). */
    fun renderingSummary(d: GpuDetection, paused: Boolean = false): String = when {
        paused && (!d.turnip || d.venus) -> PAUSED
        d.turnip -> OFF
        d.family != null -> "Android's ${d.family!!.label} driver through Kestrel's renderer service. Experimental. $OFF"
        else -> "Android's GPU driver through Kestrel's renderer service. Experimental. $OFF"
    }

    /** The wizard's GPU card; [wide] picks the longer wording. */
    fun wizardCard(d: GpuDetection, wide: Boolean): String = when {
        d.turnip -> if (wide) "Adreno through Turnip and Zink: games, WebGL, video" else "Games, WebGL and video"
        d.family != null -> if (wide) "Android's ${d.family!!.label} driver (experimental): games, WebGL, video" else "Games, WebGL and video (experimental)"
        else -> if (wide) "Android's GPU driver (experimental): games, WebGL, video" else "Games, WebGL and video (experimental)"
    }
}

/**
 * The "GPU for Flatpak apps" row's state (Settings → Display → Graphics), as a pure function of
 * the stored GPU rendering setting and the detection result. The row follows the stored GPU
 * rendering setting at once; what Flatpak apps actually do follows the running session.
 */
object FlatpakGpuRow {
    data class State(val enabled: Boolean, val summary: String)

    fun state(gpuSetting: Boolean, detection: GpuDetection): State = when {
        !detection.known -> State(enabled = false, summary = "Needs a supported GPU")
        !gpuSetting -> State(enabled = false, summary = "Needs GPU rendering")
        detection.venus -> State(
            enabled = true,
            summary = "Flatpak apps draw and play video on the GPU through Android's driver (experimental). Off: software, for troubleshooting. Applies to Flatpak apps you open from now on",
        )
        else -> State(
            enabled = true,
            summary = "Flatpak apps draw and play video on the GPU. Off: software, for troubleshooting. Applies to Flatpak apps you open from now on",
        )
    }
}
