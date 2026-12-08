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

        fun remove(system: String, appId: String): Boolean {
            val m = load(system)
            if (m.remove(appId) == null) return false
            store.write(system, Systems.Json.write(m.mapValues { (_, p) -> mapOf("max" to p.max, "x" to p.x, "y" to p.y, "w" to p.w, "h" to p.h) }))
            return true
        }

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
     * What a window that just opened is to its program: [main] (its place is remembered and restored), or a child of
     * window [over] (centred over it; 0: none, a dialog alone) whose place is neither used nor remembered.
     */
    data class Role(val main: Boolean, val over: Int, val fixed: Boolean = false)

    /**
     * The role of a window opening with [parent] (a window id, negative when modal; 0: none) that is a [dialog] by its
     * client's hints (modal, a dialog type) or only [fixed] in size, when the program has a main window [owner] open
     * (null: none). A window with a parent is its child. One without a parent that is a dialog is the child of the
     * program's main window, as GTK 3's Preferences windows that set no parent need, and when the program has no main
     * window yet it is no main window either. A fixed size alone makes a window a dialog only when its program has a
     * main window open: else it is a main window (a game's or a tool's own fixed window), its place kept apart from the
     * program's resizable window's ([placeKey]), so Mousepad's "restore the session?" before its editor does not give
     * the editor its size.
     */
    fun roleOf(parent: Int, dialog: Boolean, fixed: Boolean, owner: Int?): Role = when {
        parent != 0 -> Role(false, kotlin.math.abs(parent))
        dialog -> Role(false, owner ?: 0)
        fixed && owner != null -> Role(false, owner)
        fixed -> Role(true, 0, fixed = true)
        else -> Role(true, 0)
    }

    /** The key a main window's place is kept under: a [fixed]-size window's apart from its program's resizable one. */
    fun placeKey(appId: String, fixed: Boolean): String = if (fixed && appId.isNotEmpty()) "$appId#fixed" else appId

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

    /**
     * Where a window with no remembered place opens: [w] x [h] screen pixels (the client's own size) centred on
     * ([cx], [cy]) (over its parent's window), else with its top-left 100 px in, then moved inside [screen]. A size
     * that cannot fit [screen] (a program already fullscreen asks for the whole display) opens maximized instead, so
     * no part of it is off the screen. Null for no size.
     */
    fun startPlace(w: Int, h: Int, cx: Int?, cy: Int?, screen: Area): Place? {
        if (w <= 0 || h <= 0) return null
        if (w >= screen.width || h >= screen.height) return Place(true, screen.left, screen.top, screen.width, screen.height)
        val x = if (cx != null) cx - w / 2 else 100
        val y = if (cy != null) cy - h / 2 else 100
        return fit(Place(false, x, y, w, h), screen)
    }

    /**
     * The part of [screen] a floating window can have: One UI puts a pop-up window no higher than [lowestTop] (below the
     * status bar and the window's own caption; asked for higher, it is moved down whole and its bottom goes past the
     * screen's). 0: not known yet.
     */
    fun usable(screen: Area, lowestTop: Int): Area =
        if (lowestTop <= screen.top || lowestTop >= screen.bottom) screen else screen.copy(top = lowestTop)

    /**
     * The lowest top to remember after a window asked for [askedTop] opened at [actualTop]: One UI's when it moved the
     * window down, else what was known ([known]).
     */
    fun learnTop(known: Int, askedTop: Int, actualTop: Int): Int = if (actualTop > askedTop) maxOf(known, actualTop) else known

    fun get(ctx: Context, system: String, appId: String) = Book(Prefs(ctx)).get(system, appId)
    fun put(ctx: Context, system: String, appId: String, place: Place) = Book(Prefs(ctx)).put(system, appId, place)
    fun remove(ctx: Context, system: String, appId: String) = Book(Prefs(ctx)).remove(system, appId)
}
