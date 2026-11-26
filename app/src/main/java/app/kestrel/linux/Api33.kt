package app.kestrel.linux

import android.app.Activity
import android.app.ActivityManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.annotation.RequiresApi

// Things that exist only from Android 13. Each lives in a class or function of its own and is touched only
// behind `Build.VERSION.SDK_INT >= 33`, so no class Android 12 loads has a field or lambda of a missing type.

/** The back gesture through the system's dispatcher; below Android 13 the key path and `onBackPressed` carry Back. */
@RequiresApi(33)
internal class BackCallback(private val activity: Activity, onBack: () -> Unit) {
    private val callback = OnBackInvokedCallback { onBack() }
    fun register() = activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
    fun unregister() = activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
}

/** A task description with a label and no icon (the builder is new in Android 13). */
@RequiresApi(33)
internal fun labelOnly(label: String): ActivityManager.TaskDescription = ActivityManager.TaskDescription.Builder().setLabel(label).build()
