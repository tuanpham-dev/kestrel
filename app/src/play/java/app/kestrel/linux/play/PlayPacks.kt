package app.kestrel.linux.play

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.util.Log
import app.kestrel.linux.Foreground
import app.kestrel.linux.create.ImageIndex
import app.kestrel.linux.packs.PackState
import app.kestrel.linux.packs.Packs
import com.google.android.play.core.assetpacks.AssetPackException
import com.google.android.play.core.assetpacks.AssetPackManager
import com.google.android.play.core.assetpacks.AssetPackManagerFactory
import com.google.android.play.core.assetpacks.AssetPackState
import com.google.android.play.core.assetpacks.AssetPackStateUpdateListener
import com.google.android.play.core.assetpacks.model.AssetPackErrorCode
import com.google.android.play.core.assetpacks.model.AssetPackStatus
import java.io.File

/**
 * The Google Play variant's packs: Play Asset Delivery's on-demand packs. Every state or error code the library reports
 * becomes a [PackState] through [stateOf]; Play's confirmation for a large download on mobile data is shown from the
 * activity of the app that is in front; with none in front a request Play refuses ([AssetPackErrorCode.ACCESS_DENIED], the
 * library's answer to a request from the background) is [PackState.NeedsForeground] and is made again when an activity
 * comes to the front. Whether Google Play is there at all comes only from the library's own error codes, never from the
 * installer's name, so an app installed with bundletool's local testing works like one installed from Play.
 */
class PlayPacks(context: Context) : Packs {
    private val app = context.applicationContext as Application
    private val main = Handler(Looper.getMainLooper())
    private val manager: AssetPackManager by lazy { AssetPackManagerFactory.getInstance(app) }

    /** The listener of each pack being asked for, by name; touched on the main thread only. */
    private val requests = HashMap<String, (PackState) -> Unit>()
    /** The packs whose confirmation dialog was shown already in this request. */
    private val confirmed = HashSet<String>()
    /** The activity in front: the one that was already there when this was made, then the ones that resume. */
    private var front: Activity? = Foreground.resumed

    private val updates = AssetPackStateUpdateListener { s -> main.post { onPack(s) } }
    private var registered = false

    init {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: Activity) {
                front = a
                val (again, confirm) = onResume(states)
                for (name in again) ask(name)
                for (name in confirm) askForMobileData(name)
            }
            override fun onActivityPaused(a: Activity) { if (front === a) front = null }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }

    /** The last state reported for each pack being asked for. */
    private val states = HashMap<String, PackState>()

    override fun images(): List<ImageIndex.Image> =
        try { ImageIndex.parse(app.assets.open("play-images.json").use { it.readBytes() }) }
        catch (e: Exception) { Log.w(TAG, "no image list in the app: $e"); emptyList() }

    override fun fetch(name: String, onState: (PackState) -> Unit) {
        main.post {
            requests[name] = onState
            confirmed.remove(name)
            states.remove(name)
            if (!registered) { manager.registerListener(updates); registered = true }
            ask(name)
        }
    }

    /** Sends the request for [name] to Play (main thread). */
    private fun ask(name: String) {
        states.remove(name)
        try {
            manager.fetch(listOf(name))
                .addOnSuccessListener { r -> r.packStates()[name]?.let { onPack(it) } }
                .addOnFailureListener { e -> onFailure(name, e) }
        } catch (e: Exception) { onFailure(name, e) }
    }

    private fun onFailure(name: String, e: Exception) {
        val code = (e as? AssetPackException)?.errorCode ?: AssetPackErrorCode.INTERNAL_ERROR
        Log.w(TAG, "pack $name: request failed, code $code: $e")
        stateOf(AssetPackStatus.FAILED, code, 0, 0, null, free())?.let { emit(name, it) }
    }

    private fun onPack(s: AssetPackState) {
        val name = s.name()
        if (name !in requests) return
        val folder = if (s.status() == AssetPackStatus.COMPLETED) folder(name) else null
        val state = stateOf(s.status(), s.errorCode(), s.bytesDownloaded(), s.totalBytesToDownload(), folder, free())
        if (s.status() == AssetPackStatus.WAITING_FOR_WIFI) askForMobileData(name)
        if (state != null) emit(name, state)
    }

    /** Play's own confirmation for a large download on mobile data, once per request and only with an activity in front. */
    private fun askForMobileData(name: String) {
        val a = front ?: return
        if (!confirmed.add(name)) return
        try {
            manager.showConfirmationDialog(a).addOnSuccessListener { result ->
                // declined: the download waits for Wi-Fi, as the state already says
                if (result != Activity.RESULT_OK) Log.i(TAG, "pack $name: mobile data was not confirmed")
            }
        } catch (e: Exception) { Log.w(TAG, "confirmation dialog: $e") }
    }

    private fun emit(name: String, state: PackState) {
        val listener = requests[name] ?: return
        if (states[name] == state) return
        states[name] = state
        if (state.ended) { requests.remove(name); confirmed.remove(name); states.remove(name) }
        listener(state)
    }

    override fun cancel(name: String) {
        main.post {
            try { manager.cancel(listOf(name)) } catch (e: Exception) { Log.w(TAG, "cancel $name: $e") }
            val l = requests.remove(name)
            states.remove(name); confirmed.remove(name)
            remove(name)
            l?.invoke(PackState.Cancelled)
        }
    }

    /** The pack's files sit in a folder named like the pack inside its assets (tools/play-packs.sh): bundles refuse two packs with different files at one path. */
    override fun folder(name: String): File? =
        try { manager.getPackLocation(name)?.assetsPath()?.let { File(it, name) }?.takeIf { it.isDirectory } }
        catch (e: Exception) { Log.w(TAG, "location of $name: $e"); null }

    override fun remove(name: String) {
        try { manager.removePack(name) } catch (e: Exception) { Log.w(TAG, "remove $name: $e") }
    }

    private fun free(): Long = try { StatFs(app.filesDir.path).availableBytes } catch (e: Exception) { 0 }

    companion object {
        const val TAG = "kestrel-packs"

        /**
         * What an activity coming to the front does for the requests in [states] (the last state of each pack being asked
         * for): the names to ask Play for again (it refused them from the background) and the names whose confirmation
         * for a large download on mobile data was waiting for an activity.
         */
        fun onResume(states: Map<String, PackState>): Pair<List<String>, List<String>> =
            states.filter { it.value === PackState.NeedsForeground }.keys.toList() to
                states.filter { it.value === PackState.WaitingForWifi }.keys.toList()

        /** Error codes the documentation lists that the library's constants do not name. */
        const val PLAY_STORE_NOT_FOUND = -11
        const val NETWORK_UNRESTRICTED = -12

        /**
         * The state the library's [status] and [errorCode] mean, or null for a report to ignore. [done] and [total] are the
         * bytes of the request, [folder] where a completed pack is, [free] the free bytes (named when the device ran out).
         */
        fun stateOf(status: Int, errorCode: Int, done: Long, total: Long, folder: File?, free: Long): PackState? {
            if (status == AssetPackStatus.COMPLETED) {
                // the files are the device's own already: a missing folder is a failed delivery
                return if (folder != null) PackState.Ready(folder) else PackState.NoConnection("Google Play did not deliver the files. Try again.")
            }
            if (errorCode != AssetPackErrorCode.NO_ERROR) return byError(errorCode, total, free)
            return when (status) {
                AssetPackStatus.CANCELED -> PackState.Cancelled
                AssetPackStatus.WAITING_FOR_WIFI -> PackState.WaitingForWifi
                // Play wants to update this app from its store: the app was not installed by Play (never confirmed: that
                // would replace the app)
                AssetPackStatus.REQUIRES_USER_CONFIRMATION -> PackState.PlayUnavailable
                AssetPackStatus.FAILED -> PackState.NoConnection("The download failed. Try again.")
                AssetPackStatus.PENDING, AssetPackStatus.DOWNLOADING, AssetPackStatus.TRANSFERRING, AssetPackStatus.NOT_INSTALLED ->
                    PackState.Progress(done, total)
                else -> null
            }
        }

        private fun byError(code: Int, total: Long, free: Long): PackState? = when (code) {
            AssetPackErrorCode.APP_UNAVAILABLE, AssetPackErrorCode.API_NOT_AVAILABLE, PLAY_STORE_NOT_FOUND,
            AssetPackErrorCode.APP_NOT_OWNED, AssetPackErrorCode.UNRECOGNIZED_INSTALLATION,
            // what Google Play's store app answers (measured on a tablet) to an app it does not know, such as a hand-installed
            // universal APK; a transient internal error reads the same way and Retry is offered
            AssetPackErrorCode.INTERNAL_ERROR -> PackState.PlayUnavailable
            AssetPackErrorCode.PACK_UNAVAILABLE -> PackState.PackUnavailable
            AssetPackErrorCode.NETWORK_ERROR -> PackState.NoConnection("No connection to Google Play. Check the network and try again.")
            AssetPackErrorCode.ACCESS_DENIED -> PackState.NeedsForeground
            AssetPackErrorCode.INSUFFICIENT_STORAGE -> PackState.NotEnoughSpace(total, free)
            NETWORK_UNRESTRICTED, AssetPackErrorCode.CONFIRMATION_NOT_REQUIRED -> null
            else -> PackState.NoConnection("Google Play reported an error (code $code). Try again.")
        }
    }
}
