package app.kestrel.linux

import android.app.Activity
import android.app.Application
import android.os.Bundle

/**
 * The activity of the app that is in front now, known from the process start on: what needs an activity (Google Play's
 * confirmation for a large download on mobile data) can be asked for by code that was made after the activity resumed.
 */
object Foreground {
    @Volatile var resumed: Activity? = null
        private set

    fun resumed(a: Activity) { resumed = a }
    fun paused(a: Activity) { if (resumed === a) resumed = null }

    /** Starts following the activities of [app]. */
    fun init(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: Activity) = resumed(a)
            override fun onActivityPaused(a: Activity) = paused(a)
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }
}
