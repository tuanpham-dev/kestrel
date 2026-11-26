package app.kestrel.linux.input

import android.content.Context
import app.kestrel.linux.session.Systems

/**
 * What a person chose for how one Linux app takes touch, per system and app id:
 * Kestrel's gestures, the app's plain touch, or automatic (nothing stored). Stored in the
 * SharedPreferences file `touch_choices`, one JSON object per system id (`{"org.gimp.GIMP":"plain"}`).
 * The compositor gets [wire] at the session start and after each change (`nativeSetTouchChoices`).
 */
object TouchChoices {
    enum class Choice { AUTO, KESTREL, PLAIN }

    const val PREFS = "touch_choices"

    /** AUTO, then Kestrel's gestures, then plain touch, then AUTO again. */
    fun next(c: Choice): Choice = when (c) {
        Choice.AUTO -> Choice.KESTREL
        Choice.KESTREL -> Choice.PLAIN
        Choice.PLAIN -> Choice.AUTO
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

    /** The choices over a [Store]: all the logic, with no Android in it. */
    class Book(private val store: Store) {
        private fun load(system: String): Map<String, Choice> {
            val json = store.read(system) ?: return emptyMap()
            return try {
                val m = Systems.Json.parse(json) as? Map<*, *> ?: return emptyMap()
                val out = LinkedHashMap<String, Choice>()
                for ((k, v) in m) {
                    val c = when (v) { "kestrel" -> Choice.KESTREL; "plain" -> Choice.PLAIN; else -> continue }
                    if (k is String && k.isNotEmpty()) out[k] = c
                }
                out
            } catch (e: Exception) { emptyMap() }
        }

        fun get(system: String, appId: String): Choice = load(system)[appId] ?: Choice.AUTO

        fun set(system: String, appId: String, choice: Choice) {
            if (appId.isEmpty()) return
            val m = LinkedHashMap(load(system))
            if (choice == Choice.AUTO) m.remove(appId) else m[appId] = choice
            store.write(system, if (m.isEmpty()) null else Systems.Json.write(m.mapValues { if (it.value == Choice.KESTREL) "kestrel" else "plain" }))
        }

        fun count(system: String): Int = load(system).size

        fun reset(system: String) = store.write(system, null)

        /** The compositor's text: `<app id>\t<kestrel|plain>` lines; automatic apps are left out. */
        fun wire(system: String): String = load(system).entries.sortedBy { it.key }
            .joinToString("") { "${it.key}\t${if (it.value == Choice.KESTREL) "kestrel" else "plain"}\n" }
    }

    fun get(ctx: Context, system: String, appId: String) = Book(Prefs(ctx)).get(system, appId)
    fun set(ctx: Context, system: String, appId: String, choice: Choice) = Book(Prefs(ctx)).set(system, appId, choice)
    fun count(ctx: Context, system: String) = Book(Prefs(ctx)).count(system)
    fun reset(ctx: Context, system: String) = Book(Prefs(ctx)).reset(system)
    fun wire(ctx: Context, system: String) = Book(Prefs(ctx)).wire(system)
}
