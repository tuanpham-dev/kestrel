package app.kestrel.linux.desktop

import android.app.Activity
import android.os.Build
import android.provider.Settings
import app.kestrel.linux.net.LocalNetwork
import app.kestrel.linux.session.Paths
import app.kestrel.linux.session.Systems
import app.kestrel.linux.ui.Kit
import app.kestrel.linux.ui.Theme

/**
 * Startup warnings that say what to do: low storage, and Android's limit on child
 * processes (it kills apps whose background processes exceed 32, which a Linux desktop does).
 * Low storage shows once per app start; the child-process warning once per install.
 * On Android 17 and later one more sheet explains the local-network permission before Android asks for it, once per install.
 */
object Warnings {
    /** The sheets queued or on screen in this process, by key; a sheet dropped without being dismissed leaves it. */
    private var shown = mutableSetOf<String>()
    /** Warnings waiting for the sheet on screen: a second one opens when the first is dismissed. */
    private val queue = ArrayDeque<Sheet>()
    /** [footer]: the line under the sheet's text, if any; [onDismiss] gets the activity the sheet showed in. */
    private class Sheet(val key: String, val title: String, val body: String, val commands: List<String>, val note: String?,
                        val footer: String?, val button: String, val onDismiss: ((Activity) -> Unit)?)
    private var open: android.app.Dialog? = null
    private var openOwner: Activity? = null
    private var openKey: String? = null

    /** An open sheet blocks the next one only while it shows and its activity is alive. */
    internal fun blocks(showing: Boolean, ownerGone: Boolean) = showing && !ownerGone
    const val LOW_STORAGE_BYTES = 1L shl 30

    fun check(a: Activity) {
        val free = Paths(a).files.usableSpace
        if (free < LOW_STORAGE_BYTES && shown.add("storage")) {
            val name = Systems.of(a).get(Paths(a).system)?.name ?: "the system"
            show(a, "storage", "Storage is low", "Only ${free / 1_000_000} MB is free. Linux may fail to save files or install packages. " +
                "Free space in Android, or clear the package cache in Settings → Linux systems → Storage of $name.")
        }
        // "Disable child process restrictions" in Developer options writes this to false
        val monitor = Settings.Global.getString(a.contentResolver, "settings_enable_monitor_phantom_procs")
        val prefs = a.getSharedPreferences("desktop", Activity.MODE_PRIVATE)
        val advice = processLimit(Build.VERSION.SDK_INT, monitor)
        // once per install: the user knows after the first time (Settings → About repeats it, as the footer says);
        // the flag is set when the sheet is dismissed, so a sheet that never showed warns again
        if (!advice.holdBack && !prefs.getBoolean("warned_phantom", false) && shown.add("phantom")) {
            show(a, "phantom", advice.title, advice.body, advice.commands, advice.note, FOOTER) {
                prefs.edit().putBoolean("warned_phantom", true).apply()
            }
        }
        // after the process-limit sheet; the answer is not waited for (the desktop is already starting)
        val sdk = Build.VERSION.SDK_INT
        val granted = Build.VERSION.SDK_INT >= 37 && LocalNetwork.Api37.granted(a)
        if (LocalNetwork.decide(sdk, granted, LocalNetwork.askedBefore(a)) == LocalNetwork.Ask.ASK && shown.add("localnet")) {
            localNetwork(a) { owner ->
                // asked of the activity the sheet showed in; one going away asks nothing (and the sheet can come again)
                if (owner.isFinishing || owner.isDestroyed) { shown.remove("localnet"); return@localNetwork }
                LocalNetwork.markAsked(owner)
                if (Build.VERSION.SDK_INT >= 37) LocalNetwork.Api37.request(owner, REQ_LOCAL_NETWORK)
            }
        }
        // sheets queued for an activity that went away before they showed come up here
        next(a)
    }

    const val LOCAL_NETWORK_TITLE = "Local network"
    const val LOCAL_NETWORK_BODY = "Linux programs need this to reach devices on your network, such as a home server or a printer."
    /** Under the local-network sheet: the answer is Android's to change, not About's. */
    const val LOCAL_NETWORK_FOOTER = "You can change this in Android's settings for Kestrel."
    private const val REQ_LOCAL_NETWORK = 37

    /** The local-network sheet; [onDismiss] asks Android. Debug builds show it alone (no request) for visual checks on older Android. */
    fun localNetwork(a: Activity, onDismiss: ((Activity) -> Unit)? = null) =
        show(a, "localnet", LOCAL_NETWORK_TITLE, LOCAL_NETWORK_BODY, footer = LOCAL_NETWORK_FOOTER, button = "Continue", onDismiss = onDismiss)

    /** What to tell about Android's child-process limit on [sdk]; [monitor] is the stored "settings_enable_monitor_phantom_procs". */
    class Advice(val title: String, val body: String, val commands: List<String>, val holdBack: Boolean, val note: String? = null)

    const val CMD_DEVICE_CONFIG = "adb shell device_config put activity_manager max_phantom_processes 2147483647"
    const val CMD_SETTINGS = "adb shell settings put global settings_enable_monitor_phantom_procs false"

    // Android 12 (API 31), as measured on the Note10+: the device_config
    // value alone lifts the limit; the settings value alone does not, so it is not shown and does not hold the warning back.
    // A restart of the phone is followed by a reset: the value set before a reboot was read back after 23 minutes and was
    // gone after 42, so the text says Android may forget it some time after a restart.
    val COMMANDS_31 = listOf(CMD_DEVICE_CONFIG)
    const val HOLD_31 = false
    /** Under the commands on Android 12: the reset after a restart. */
    const val NOTE_31 = "Android may forget this some time after a restart. If Linux programs close on their own, run it again."

    /** Android 14+ with the limit already off: what the setting does, not a request to turn it on. */
    const val EXPLAIN_14 = "Android limits how many background processes an app may have, and a Linux desktop needs more. " +
        "The setting \"Disable child process restrictions\" in Developer options lifts that limit, so programs are not killed."

    fun processLimit(sdk: Int, monitor: String?): Advice {
        val title = "Android may stop Linux programs"
        val held = monitor == "false"
        if (sdk >= 34) return Advice(title,
            "Android limits how many background processes an app may have, and a Linux desktop needs more. " +
                "Turn on Settings → Developer options → \"Disable child process restrictions\" so programs are not killed.",
            emptyList(), held)
        val head = "Android limits how many background processes an app may have, and a Linux desktop needs more. " +
            "This Android version has no switch for it. Connect the phone to a computer with adb and run:"
        return if (sdk >= 32) Advice(title, head, listOf(CMD_DEVICE_CONFIG, CMD_SETTINGS), held)
        else Advice(title, head, COMMANDS_31, HOLD_31 && held, NOTE_31)
    }

    /** The sheet for this device's Android version, for Settings → About (it does not touch the once-per-install record). */
    fun processLimitSheet(a: Activity): android.app.Dialog {
        val monitor = Settings.Global.getString(a.contentResolver, "settings_enable_monitor_phantom_procs")
        val adv = processLimit(Build.VERSION.SDK_INT, monitor)
        // opened from About: no "find this again" footer; says so when the limit is already off here
        val body = if (adv.holdBack) "This is already turned off on this device.\n\n" + (if (Build.VERSION.SDK_INT >= 34) EXPLAIN_14 else adv.body) else adv.body
        return Kit(a, Theme.tokens(a)).notice(adv.title, body, adv.commands, adv.note, CLIP_LABEL)
    }

    /** The About row's subtitle: it names commands only when the sheet has some. */
    fun aboutSubtitle(a: Activity): String {
        val monitor = Settings.Global.getString(a.contentResolver, "settings_enable_monitor_phantom_procs")
        return if (processLimit(Build.VERSION.SDK_INT, monitor).commands.isEmpty()) "Why Android may stop Linux programs and the setting that prevents it"
        else "What to run from a computer so Android keeps Linux programs running"
    }

    const val CLIP_LABEL = "adb commands"
    /** Under the process-limit sheet only: About has the same sheet (the low-storage one has no copy there). */
    const val FOOTER = "You can find this again in Settings → About."

    /** The line under a sheet: its own note, then its footer. */
    internal fun noteLine(note: String?, footer: String?): String? = listOfNotNull(note, footer).joinToString(" ").ifEmpty { null }

    private fun show(a: Activity, key: String, title: String, text: String, commands: List<String> = emptyList(), note: String? = null,
                     footer: String? = null, button: String = "OK", onDismiss: ((Activity) -> Unit)? = null) {
        // a debug sheet shown again while one with its key waits stays one sheet
        if (queue.any { it.key == key }) return
        shown.add(key)
        queue.addLast(Sheet(key, title, text, commands, note, footer, button, onDismiss))
        next(a)
    }

    private fun next(a: Activity) {
        // a sheet whose activity went away without dismissing it does not block the next one
        // a sheet whose activity was destroyed while it showed never fires its dismiss listener: it is dropped here, not kept for the process
        // (its key leaves shown, so the next check of a desktop queues it again)
        val o = open
        if (o != null) {
            if (blocks(o.isShowing, openOwner?.let { it.isFinishing || it.isDestroyed } ?: false)) return
            openKey?.let { shown.remove(it) }
            open = null; openOwner = null; openKey = null
        }
        if (a.isFinishing || a.isDestroyed) return
        val sh = queue.removeFirstOrNull() ?: return
        val dlg = Kit(a, Theme.tokens(a)).notice(sh.title, sh.body, sh.commands, noteLine(sh.note, sh.footer), CLIP_LABEL, sh.button)
        open = dlg; openOwner = a; openKey = sh.key
        dlg.setOnDismissListener {
            if (open === dlg) { open = null; openOwner = null; openKey = null }
            sh.onDismiss?.invoke(a)
            next(a)
        }
        dlg.show()
    }
}
