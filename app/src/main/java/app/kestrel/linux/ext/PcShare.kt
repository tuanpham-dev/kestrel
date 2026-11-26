package app.kestrel.linux.ext

import android.app.Activity
import java.io.File

/**
 * What the app may ask of the optional extension that shows the desktop on another computer. The extension is not
 * part of this tree: when its class is built in, [instance] is that class; otherwise it is [NoShare], which reports
 * "not available" and does nothing. Callers show the extension's menu rows, labels and notification line only when the
 * label or text in question is not null.
 */
interface PcShare {
    /** The extension is built in. */
    val available: Boolean

    /** The desktop is shown by the extension instead of on this device's screen. */
    val sharing: Boolean

    /** The extension's own page (null: none); opened instead of the desktop while [sharing]. */
    val page: Class<out Activity>?

    /** The menu row that starts the extension, and the line below it (null: no row). [startLabel] is not null exactly when
     *  [available]: callers show the row on [startLabel] alone. */
    val startLabel: String?
    val startDetail: String?

    /** The running system's state label while [sharing] (null: the usual "Running"). */
    val runningLabel: String?

    /** The label of the notification action that ends the extension (null: no action). */
    val stopLabel: String?

    /** Opens the extension's page and starts it. */
    fun start(a: Activity)

    /** Opens the extension's page without starting anything. */
    fun open(a: Activity)

    /** Ends the extension from any thread. [byUser]: the desktop returns to the device's screen. */
    fun stop(byUser: Boolean)

    /** Ends the extension because the app's main task was swiped away from the recent apps. */
    fun stopForRemovedTask()

    /** The notification's text while the extension runs (null: the session's own text). */
    fun notificationText(): String?

    /** Listeners get the extension's events (kind, text) on the main thread. */
    fun addListener(l: (String, String) -> Unit)
    fun removeListener(l: (String, String) -> Unit)

    /** A new session starts: the extension's files of the last one in the run folder go. */
    fun clearRun(runDir: File)

    companion object {
        private const val ENTRY = "app.kestrel.linux.share.ShareEntry"

        /** The built-in extension, or [NoShare]. Looked up by name once. */
        val instance: PcShare by lazy { load(ENTRY) }

        /** The Kotlin object [className] as a [PcShare], or [NoShare] when no such class is built in. */
        internal fun load(className: String): PcShare =
            try { Class.forName(className).getField("INSTANCE").get(null) as PcShare } catch (e: ClassNotFoundException) { NoShare }
    }
}

/** No extension: not available, never sharing, every action does nothing. */
object NoShare : PcShare {
    override val available = false
    override val sharing = false
    override val page: Class<out Activity>? = null
    override val startLabel: String? = null
    override val startDetail: String? = null
    override val runningLabel: String? = null
    override val stopLabel: String? = null
    override fun start(a: Activity) {}
    override fun open(a: Activity) {}
    override fun stop(byUser: Boolean) {}
    override fun stopForRemovedTask() {}
    override fun notificationText(): String? = null
    override fun addListener(l: (String, String) -> Unit) {}
    override fun removeListener(l: (String, String) -> Unit) {}
    override fun clearRun(runDir: File) {}
}
