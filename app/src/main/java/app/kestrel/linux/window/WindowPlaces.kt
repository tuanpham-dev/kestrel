package app.kestrel.linux.window

import android.content.Context
import app.kestrel.linux.session.Systems

/**
 * Where each Linux app's main window was last left, per system and app
 * id: maximized or not, and the task's bounds on the screen in pixels. The bounds are kept while maximized, so a
 * window restored from maximized goes back to its last floating size. Stored in the SharedPreferences file
 * `window_places`, one JSON object per system id (`{"mousepad":{"max":false,"x":100,"y":72,"w":1644,"h":970}}`).
 */
object WindowPlaces {
    const val PREFS = "window_places"

    /** A window's place: [max] maximized, and its floating bounds ([x], [y], [w] x [h] screen pixels). */
    data class Place(val max: Boolean, val x: Int, val y: Int, val w: Int, val h: Int)

    /** A screen rectangle (left, top, right, bottom), without Android's Rect so the logic is testable. */
    data class Area(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left
        val height get() = bottom - top
    }

    /** Where the JSON per system lives; tests use a map. */
    interface Store {
        fun read(system: String): String?
        fun write(system: String, json: String?)
    }

    private class Prefs(ctx: Context) : Store {
        private val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        override fun read(system: String) = p.getString(system, null)
        override fun write(system: String, json: String?) { p.edit().apply { if (json == null) remove(system) else putString(system, json) }.apply() }
    }

    /** The places over a [Store]: all the logic, with no Android in it. */
    class Book(private val store: Store) {
        private fun load(system: String): LinkedHashMap<String, Place> {
            val out = LinkedHashMap<String, Place>()
            val json = store.read(system) ?: return out
            try {
                val m = Systems.Json.parse(json) as? Map<*, *> ?: return out
                for ((k, v) in m) {
                    if (k !is String || k.isEmpty() || v !is Map<*, *>) continue
                    fun num(n: String) = (v[n] as? Number)?.toInt()
                    val x = num("x") ?: continue
                    val y = num("y") ?: continue
                    val w = num("w") ?: continue
                    val h = num("h") ?: continue
                    if (w <= 0 || h <= 0) continue
                    out[k] = Place(v["max"] == true, x, y, w, h)
                }
            } catch (e: Exception) { out.clear() }
            return out
        }

        fun get(system: String, appId: String): Place? = if (appId.isEmpty()) null else load(system)[appId]

        /** Remembers [place] for [appId]; nothing for an empty app id. True when something changed. */
        fun put(system: String, appId: String, place: Place): Boolean {
            if (appId.isEmpty() || place.w <= 0 || place.h <= 0) return false
            val m = load(system)
            if (m[appId] == place) return false
            m[appId] = place
            store.write(system, Systems.Json.write(m.mapValues { (_, p) -> mapOf("max" to p.max, "x" to p.x, "y" to p.y, "w" to p.w, "h" to p.h) }))
            return true
        }
    }

    /**
     * [place] fitted to [screen]: shrunk to the screen's size if larger, then moved so it lies fully inside it.
     */
    fun fit(place: Place, screen: Area): Place {
        val w = place.w.coerceIn(1, maxOf(1, screen.width))
        val h = place.h.coerceIn(1, maxOf(1, screen.height))
        val x = place.x.coerceIn(screen.left, screen.right - w)
        val y = place.y.coerceIn(screen.top, screen.bottom - h)
        return place.copy(x = x, y = y, w = w, h = h)
    }

    /** [place] moved [stepPx] right and down per window of the app already open ([openCount]). */
    fun cascade(place: Place, openCount: Int, stepPx: Int): Place {
        val n = openCount.coerceAtLeast(0)
        return place.copy(x = place.x + n * stepPx, y = place.y + n * stepPx)
    }

    /**
     * The place to open at: [place] stepped for the windows already open, then fitted to [screen] (so a cascade near the
     * edge stays on the screen).
     */
    fun launchPlace(place: Place, openCount: Int, stepPx: Int, screen: Area): Place =
        fit(cascade(fit(place, screen), openCount, stepPx), screen)

    fun get(ctx: Context, system: String, appId: String) = Book(Prefs(ctx)).get(system, appId)
    fun put(ctx: Context, system: String, appId: String, place: Place) = Book(Prefs(ctx)).put(system, appId, place)
}
