package app.kestrel.linux

import android.app.Application
import android.util.Log
import app.kestrel.linux.session.Systems

/**
 * The application object: runs once in every process start, so the one-time work happens also
 * when the process starts for the Linux home folder's provider or a service, not only for an
 * Activity.
 */
class KestrelApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // systems get their IDs, names and values; a failed or cut-short run repeats at the next start
        try { Systems.migrate(this) } catch (e: Exception) { Log.e("kestrel", "systems migration failed", e) }
        // hardware key mappings: one listener for every window, so a change applies at once
        app.kestrel.linux.input.KeyMappings.init(this)
        Foreground.init(this)
    }
}
