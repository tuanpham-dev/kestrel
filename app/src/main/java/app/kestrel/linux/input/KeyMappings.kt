package app.kestrel.linux.input

import android.content.Context
import android.content.SharedPreferences
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import app.kestrel.linux.desktop.KeyMap
import app.kestrel.linux.session.Systems

/**
 * Key mappings for hardware keyboards (Settings → Touch and keyboard → Key mappings): a key a person
 * presses reaches Linux as another key. A source key is identified by its
 * evdev code ([KeyMap.evdev], the scan code of a hardware key), so two keys Android reports alike
 * stay apart. The list is one preference, `keys`/`mappings`, as `{"v":1,"maps":[{"from":58,"to":29,"kbd":""}]}`;
 * `to` 0 is "Nothing". [init] registers a listener, so a change (also from another process start of
 * Settings) applies to the next key press with no restart.
 *
 * A key is released as the key it was pressed as: the mapping is decided on the press and kept
 * until the release, so a change meanwhile cannot leave a key held in Linux.
 * Main thread only (key events and the accessibility service's both arrive there).
 */
object KeyMappings {
    /** [kbd] is the keyboard the mapping is for; always empty (any keyboard) in this version. */
    data class Mapping(val from: Int, val to: Int, val kbd: String = "")

    const val PREFS = "keys"
    const val KEY = "mappings"

    // ---- the list (pure, so the tests run on a JVM)

    fun toJson(maps: List<Mapping>): String = Systems.Json.write(mapOf(
        "v" to 1,
        "maps" to maps.map { mapOf("from" to it.from, "to" to it.to, "kbd" to it.kbd) },
    ))

    /** Every entry of a version 1 [json], with a keyboard set or not; empty for anything else. A source key per keyboard appears once (the last wins). */
    private fun parseAll(json: String?): List<Mapping> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val root = Systems.Json.parse(json) as? Map<*, *> ?: return emptyList()
            if ((root["v"] as? Number)?.toInt() != 1) return emptyList()
            val out = ArrayList<Mapping>()
            for (m in root["maps"] as? List<*> ?: return emptyList()) {
                m as? Map<*, *> ?: continue
                val from = (m["from"] as? Number)?.toInt() ?: continue
                val to = (m["to"] as? Number)?.toInt() ?: continue
                if (from <= 0 || to < 0 || from == to) continue
                val kbd = m["kbd"] as? String ?: ""
                out.removeAll { it.from == from && it.kbd == kbd }
                out.add(Mapping(from, to, kbd))
            }
            out
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * The mappings in force for [json]: those for any keyboard. Empty for a missing, damaged or
     * unknown-version value. An entry for one keyboard (kbd set, written by a newer version) is
     * not matched, but [merged] keeps it.
     */
    fun parse(json: String?): List<Mapping> = parseAll(json).filter { it.kbd.isEmpty() }

    /** True when [json] is a value of a version this app does not know: it must not be overwritten. */
    fun unknownVersion(json: String?): Boolean {
        if (json.isNullOrBlank()) return false
        return try {
            val root = Systems.Json.parse(json) as? Map<*, *> ?: return false
            (root["v"] as? Number)?.toInt() != 1
        } catch (e: Exception) {
            false
        }
    }

    /** The value to store for [maps] over the stored [raw]: keeps its keyboard-specific entries; null when [raw] is of an unknown version. */
    fun merged(raw: String?, maps: List<Mapping>): String? {
        if (unknownVersion(raw)) return null
        return toJson(maps + parseAll(raw).filter { it.kbd.isNotEmpty() })
    }

    /** Why [from] to [to] cannot be saved, or null. */
    fun refusal(from: Int, to: Int): String? =
        if (from == to) "${KeyNames.source(from)} is already ${KeyNames.target(to)}; there is nothing to map." else null

    /** The list with [m] added; the source key's earlier mapping is replaced, keeping its place. Null when refused. */
    fun with(maps: List<Mapping>, m: Mapping, replacing: Int = -1): List<Mapping>? {
        if (refusal(m.from, m.to) != null) return null
        val rest = maps.filterIndexed { i, x -> x.from != m.from && i != replacing }
        val at = if (replacing >= 0) replacing.coerceAtMost(rest.size) else rest.size
        return rest.toMutableList().also { it.add(at, m) }
    }

    /** The mapping a press of [from] is subject to now: the list's entry, null when there is none. */
    fun find(maps: List<Mapping>, from: Int): Mapping? = maps.firstOrNull { it.from == from }

    /** What was pressed and what was sent, per (keyboard, source code), and the list in force (no Android types). */
    class Engine {
        @Volatile var maps: List<Mapping> = emptyList()
        private val held = HashMap<Long, Int>()

        private fun id(device: Int, code: Int) = (device.toLong() shl 32) or code.toLong()

        /**
         * The evdev code to send for a press (repeat 0) or repeat of [code] on keyboard [device];
         * [eligible] false: never mapped and not recorded (nothing to release differently).
         */
        fun down(device: Int, code: Int, repeat: Int, eligible: Boolean): Int {
            if (!eligible) return code
            if (repeat != 0) return held[id(device, code)] ?: code
            return (find(maps, code)?.to ?: code).also { held[id(device, code)] = it }
        }

        /** The code a release of [code] on [device] is sent as: what its press was (itself when no press was recorded). */
        fun up(device: Int, code: Int): Int = held.remove(id(device, code)) ?: code

        /** Forget all held keys (focus left: Linux releases its keys itself). */
        fun clear() = held.clear()
    }

    private val engine = Engine()
    private var prefs: SharedPreferences? = null
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { p, k ->
        if (k == KEY) engine.maps = parse(p.getString(KEY, null))
    }

    /** Registers the listener once per process and loads the list (called from the application's onCreate). */
    fun init(ctx: Context) {
        if (prefs != null) return
        val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        engine.maps = parse(p.getString(KEY, null))
        p.registerOnSharedPreferenceChangeListener(listener) // held by this object: preference listeners are weak
    }

    fun list(ctx: Context): List<Mapping> = parse(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null))

    /** True when the stored value is of a newer version: the list is not editable here and is never overwritten. */
    fun locked(ctx: Context): Boolean = unknownVersion(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null))

    /** Stores [maps] (any keyboard); false, and nothing written, over a value of an unknown version. */
    fun save(ctx: Context, maps: List<Mapping>): Boolean {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val v = merged(p.getString(KEY, null), maps) ?: return false
        p.edit().putString(KEY, v).apply()
        return true
    }

    /** Focus left the window: held keys are forgotten. */
    fun clearHeld() = engine.clear()

    /** True when any mapping is for the key with evdev code [code] (the service then claims keys Android keeps). */
    fun has(code: Int): Boolean = find(engine.maps, code) != null

    // ---- per event

    /** The evdev code to send for [e], whose own evdev code is [code] (0: none, also "Nothing"). */
    fun map(e: KeyEvent, code: Int): Int = when (e.action) {
        KeyEvent.ACTION_DOWN -> engine.down(e.deviceId, code, e.repeatCount, eligible(e))
        KeyEvent.ACTION_UP -> engine.up(e.deviceId, code)
        else -> code
    }

    /**
     * Only a physical keyboard's key is mapped: not the on-screen keyboard, the key row (it
     * sends events without a device) or the navigation bar's Back.
     */
    private fun eligible(e: KeyEvent): Boolean {
        if (e.flags and KeyEvent.FLAG_VIRTUAL_HARD_KEY != 0) return false
        if (e.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD) return false
        val d = e.device ?: return false
        return !d.isVirtual && d.sources and InputDevice.SOURCE_KEYBOARD != 0
    }
}
