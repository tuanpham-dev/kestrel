package app.kestrel.linux.packs

import android.content.Context
import app.kestrel.linux.create.ImageIndex
import java.io.File

/**
 * What the app and the creating screen see of the content that comes with the Google Play variant: the images and the
 * Windows bundle arrive in on-demand asset packs. The implementation uses Google's library and lives in the Play variant's
 * source folder; [get] finds it by class name (the pattern of [app.kestrel.linux.ext.PcShare]), so the standard build has
 * none and answers null. [PackState] is all a caller needs to know about a request.
 */
interface Packs {
    /** The images the packs hold, in the shape [ImageIndex.parse] reads; each one's address is `pack:NAME`. No network. */
    fun images(): List<ImageIndex.Image>

    /**
     * Asks for the pack [name] and reports every change of its state to [onState] (on the main thread) until a state that
     * ends the request ([PackState.Ready], [PackState.Cancelled], or a failure). [PackState.NeedsForeground] is not the end:
     * the request is made again when an activity of the app comes to the front. A second request for the same name replaces
     * the first one's listener.
     */
    fun fetch(name: String, onState: (PackState) -> Unit)

    /** Stops the request for [name] (the listener gets [PackState.Cancelled]) and removes what is partly there. */
    fun cancel(name: String)

    /** The folder holding the pack's files (the image's `manifest.json`, `manifest.sig` and chunks, or the bundle file); null when the pack is not on the device. */
    fun folder(name: String): File?

    /** Removes the pack from the device (best effort: Google Play schedules the removal). */
    fun remove(name: String)

    companion object {
        private const val ENTRY = "app.kestrel.linux.play.PlayPacks"

        @Volatile private var instance: Packs? = null

        /** The Play implementation, or null in a build that has none. */
        fun get(ctx: Context): Packs? {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                val p = load(ENTRY, ctx.applicationContext) ?: return null
                instance = p
                return p
            }
        }

        /** The class [className] built with a [Context], or null when no such class is built in. */
        internal fun load(className: String, ctx: Context): Packs? =
            try { Class.forName(className).getConstructor(Context::class.java).newInstance(ctx) as Packs }
            catch (e: ClassNotFoundException) { null }

        /** The pack name in the address [ref] (`pack:NAME`), or null when it is not a pack address. */
        fun packName(ref: String): String? = ImageIndex.packName(ref)
    }
}

/** Where a pack request stands, and the words shown for it. */
sealed class PackState {
    /** Downloading or being made ready. [total] 0: not known yet. */
    data class Progress(val done: Long, val total: Long) : PackState()

    /** The download waits for Wi-Fi (the large download on mobile data was not confirmed). */
    object WaitingForWifi : PackState()

    /** Play wants the app in front to continue. */
    object NeedsForeground : PackState()

    /** No connection, or the download failed; [reason] is in plain words. */
    data class NoConnection(val reason: String) : PackState()

    /** [needed] bytes are wanted, [free] are there. */
    data class NotEnoughSpace(val needed: Long, val free: Long) : PackState()

    /** Google Play is missing, disabled, or does not know this app (not installed from Play). */
    object PlayUnavailable : PackState()

    /** Google Play has no such pack for this app version. */
    object PackUnavailable : PackState()

    /** The pack is on the device, in [folder]. */
    data class Ready(val folder: File) : PackState()

    object Cancelled : PackState()

    /** The wording of this state on the creating screen. */
    fun text(): String = when (this) {
        is Progress -> if (total > 0) "Getting it from Google Play: ${mb(done)} of ${mb(total)} MB" else "Getting it from Google Play"
        WaitingForWifi -> "Waiting for Wi-Fi"
        NeedsForeground -> "Open Kestrel to continue"
        is NoConnection -> reason
        is NotEnoughSpace -> "Not enough free space: ${mb(needed)} MB are needed, ${mb(free)} MB are free."
        PlayUnavailable -> "This build gets its Linux systems from Google Play, which is not available on this device"
        PackUnavailable -> "Update Kestrel in Google Play, then try again."
        is Ready -> "Downloaded"
        Cancelled -> "Cancelled"
    }

    /** Whether the person may press Retry (the request is over without a result and trying again can work). */
    val retry: Boolean get() = this is NoConnection || this is NotEnoughSpace || this is PackUnavailable || this === PlayUnavailable

    /** Whether the person may press Cancel (the request is still going). */
    val cancel: Boolean get() = this is Progress || this === WaitingForWifi || this === NeedsForeground

    /** Whether no more states follow for this request. */
    val ended: Boolean get() = this is Ready || this === Cancelled || this === PlayUnavailable || retry

    companion object {
        /** Whole MB, rounded up, as the install's own space message counts. */
        fun mb(bytes: Long): Long = (bytes + 999_999) / 1_000_000
    }
}
