package app.kestrel.linux.input

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import app.kestrel.linux.input.TouchpadTaps.Pad
import kotlin.math.pow

/**
 * Where the hardware touchpad's four settings come from while a Linux app holds the pointer: each is
 * `android` (follow Android's own, where the app may read it) or a value chosen here.
 * Stored in the `desktop` preferences as `pad_tap`, `pad_drag`, `pad_natural` (`android`, `on`, `off`) and
 * `pad_speed` (`android` or a multiplier). [Book] is the logic with no Android in it.
 */
object TouchpadSettings {
    const val ANDROID = "android"

    /**
     * One setting: its preference key, the Android keys that hold the same thing (the first readable one
     * counts; the hidden `touchpad_*` keys throw on Android 14 for an app, Samsung's `tap_to_click_enabled`
     * and `pointer_speed` do not), and the default.
     */
    enum class Key(val pref: String, val android: List<String>, val default: String) {
        TAP("pad_tap", listOf("touchpad_tap_to_click", "tap_to_click_enabled"), "on"),
        // on when Android's value can't be read (Samsung hides it): a tap then touch-and-move drags, as on most laptops
        DRAG("pad_drag", listOf("touchpad_tap_dragging"), "on"),
        NATURAL("pad_natural", listOf("touchpad_natural_scrolling"), "on"),
        SPEED("pad_speed", listOf("touchpad_pointer_speed", "pointer_speed"), "1"),
    }

    /** Android's speed step to Kestrel's multiplier (+4 is 2.07). */
    fun speedOf(step: Int): Float = 1.2f.pow(step)

    interface Store {
        fun get(key: String): String?
        fun put(key: String, value: String)
    }

    /** What the settings page shows for one row. */
    data class Row(val choice: String, val readable: Boolean, val androidValue: String?) {
        /** Chosen "same as Android" but Android's value cannot be read now: the default stands in. */
        val lost get() = choice == ANDROID && !readable
    }

    /** The choices over a [Store], with Android's values from [read] (null: not readable). */
    class Book(private val store: Store, private val read: (String) -> String?) {
        private fun androidValue(k: Key): String? {
            for (name in k.android) {
                val v = try { read(name) } catch (e: Exception) { null }
                if (v != null) return v
            }
            return null
        }

        fun readable(k: Key) = androidValue(k) != null

        /**
         * The stored choice; with none, `android` where it can be read, else the default. Nothing is written here: only a
         * hand choice ([set]) is stored, so a key that becomes readable later shows "Same as Android".
         */
        fun choice(k: Key): String {
            store.get(k.pref)?.takeIf { it == ANDROID || valid(k, it) }?.let { return it }
            return if (readable(k)) ANDROID else k.default
        }

        fun set(k: Key, choice: String) { if (choice == ANDROID || valid(k, choice)) store.put(k.pref, choice) }

        fun row(k: Key) = Row(choice(k), readable(k), androidValue(k))

        private fun valid(k: Key, v: String) = if (k == Key.SPEED) v.toFloatOrNull() != null else v == "on" || v == "off"

        private fun value(k: Key): String {
            val c = choice(k)
            if (c != ANDROID) return c
            return androidValue(k)?.let { v ->
                if (k == Key.SPEED) (v.trim().toIntOrNull() ?: v.trim().toFloatOrNull()?.toInt())?.let { speedOf(it).toString() }
                else if (v.trim() == "1") "on" else "off"
            } ?: k.default
        }

        fun effective() = Pad(
            tap = value(Key.TAP) == "on", drag = value(Key.DRAG) == "on", natural = value(Key.NATURAL) == "on",
            speed = value(Key.SPEED).toFloatOrNull() ?: 1f,
        )
    }

    // ── on the device ────────────────────────────────────────────────────────

    @Volatile private var cached = Pad(true, false, true, 1f)
    private var book: Book? = null
    private var observer: ContentObserver? = null
    private var users = 0

    /** The setting the pad follows now, cached: it is read on every touch event. */
    fun effective(): Pad = cached

    private fun bookOf(ctx: Context): Book = book ?: run {
        val app = ctx.applicationContext
        val p = app.getSharedPreferences("desktop", Context.MODE_PRIVATE)
        Book(object : Store {
            override fun get(key: String) = p.getString(key, null)
            override fun put(key: String, value: String) { p.edit().putString(key, value).apply() }
        }) { name -> Settings.System.getString(app.contentResolver, name) }.also { book = it }
    }

    /** The page's logic over this device's preferences and Android's settings. */
    fun of(ctx: Context): Book = bookOf(ctx)

    /** Reads everything again (after a choice or an Android setting changed). */
    fun refresh(ctx: Context) { cached = bookOf(ctx).effective() }

    /** A Linux window is in front: follow Android's settings while it is. Pair with [stop]. */
    @Synchronized fun start(ctx: Context) {
        refresh(ctx)
        if (users++ > 0) return
        val app = ctx.applicationContext
        observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = refresh(app)
        }.also { o ->
            // one registration per Android key the pad follows, not every change of Settings.System
            for (k in Key.values()) for (name in k.android)
                app.contentResolver.registerContentObserver(Settings.System.getUriFor(name), false, o)
        }
    }

    @Synchronized fun stop(ctx: Context) {
        if (users == 0 || --users > 0) return
        observer?.let { ctx.applicationContext.contentResolver.unregisterContentObserver(it) }
        observer = null
    }
}
