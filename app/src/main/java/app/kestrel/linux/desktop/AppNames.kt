package app.kestrel.linux.desktop

import android.content.Context
import app.kestrel.linux.Compositor
import app.kestrel.linux.session.Paths

/** What menus call the Linux app in front. */
object AppNames {
    private val names = java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<String>>()
    private val lookups = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** A short name: the launcher's, else the window title, else the app id (GIMP's title is a whole sentence). */
    fun short(ctx: Context, system: String, focus: Compositor.FocusApp): String =
        listOfNotNull(launcher(ctx.applicationContext, system, focus.appId), focus.title).firstOrNull { it.isNotEmpty() && it.length <= 20 } ?: focus.appId

    /**
     * The launcher's name of app [appId]; never scans the `.desktop` files on the calling (UI) thread: a first ask starts
     * one background lookup and answers null until it is done (a menu that asks again then sees the name).
     */
    fun launcher(ctx: Context, system: String, appId: String): String? {
        val key = "$system/$appId"
        names[key]?.let { return it.orElse(null) }
        if (lookups.add(key)) {
            Thread {
                val name = try { app.kestrel.linux.window.GuestApps(Paths(ctx)).forAppId(appId)?.name } catch (_: Throwable) { null }
                names[key] = java.util.Optional.ofNullable(name)
                lookups.remove(key)
            }.apply { isDaemon = true }.start()
        }
        return null
    }
}
