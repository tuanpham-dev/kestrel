package app.kestrel.linux.ui

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration

/**
 * Kestrel's colour tokens and the effective theme. The values are a dark and a light set, pinned on
 * 15 Nov 2026. Every Kestrel-drawn Android
 * surface takes its colours from here, so a theme change is one place: [listen] re-applies a screen
 * when Android's dark mode flips (System mode) or the person picks another mode in Settings.
 *
 * The preference `theme` in `desktop` holds `system` (default), `light` or `dark`. Activities must
 * declare `uiMode` in `configChanges`, so a flip arrives as `onConfigurationChanged` instead of a
 * restart that would lose the screen's state.
 */
object Theme {
    /** One palette. The names follow the canvas's CSS variables. */
    data class Tokens(
        val dark: Boolean,
        val bg: Int, val bg2: Int, val surface: Int, val surface2: Int,
        val chip: Int, val sel: Int, val pill: Int,
        val warnbg: Int, val warnline: Int,
        val line: Int, val line2: Int, val line3: Int, val divider: Int,
        val knoboff: Int, val dashoff: Int,
        val text: Int, val text2: Int, val label: Int, val text3: Int,
        val muted: Int, val muted2: Int, val disabled: Int,
        val accent: Int, val onaccent: Int, val link: Int, val linkhover: Int,
        val ok: Int, val okbg: Int, val okline: Int,
        val danger: Int, val dangerline: Int,
        val tintD: Int, val inkD: Int, val tintU: Int, val inkU: Int,
        val tintF: Int, val inkF: Int, val tintA: Int, val inkA: Int,
        val rowbg: Int, val rowkey: Int,
        /** The "New" mark of Install apps (the accent tint): its fill and its text. */
        val newbg: Int, val newink: Int,
        /** The desktop's quick-menu handle (canvas `--handleA`). */
        val handle: Int,
        /** The on-screen keyboard panel: its background, keys and key text. */
        val kbd: Int, val kbdkey: Int, val kbdtext: Int,
        /**
         * The PC keyboard's accent: locked modifiers and Fn, the active strip button, the Game layout's
         * toggles and the bubble, with its ink. Brighter than [accent] in dark, darker in light (4.5:1 or more both ways).
         */
        val kbdaccent: Int, val onkbdaccent: Int,
        /** The PC keyboard's special keys (modifiers, Esc, F-keys, Enter, arrows...): fill and label. */
        val kbdmod: Int, val kbdmodtext: Int,
    )

    private fun c(hex: Long): Int = (0xFF000000L or hex).toInt()

    val DARK = Tokens(
        dark = true,
        bg = c(0x000000), bg2 = c(0x000000), surface = c(0x171719), surface2 = c(0x252427),
        chip = c(0x252427), sel = c(0x333236), pill = c(0x29282B),
        warnbg = c(0x2A211B), warnline = c(0x4A3626),
        line = c(0x2E2D31), line2 = c(0x6A696F), line3 = c(0x242327), divider = c(0x2A292D),
        knoboff = c(0x3C3B40), dashoff = c(0x4C4B50),
        text = c(0xE7EDF2), text2 = c(0xC9D3DB), label = c(0xB9C5CF), text3 = c(0xA9B6C1),
        muted = c(0x9AA8B4), muted2 = c(0x8796A3), disabled = c(0x7C8994),
        accent = c(0xC65D24), onaccent = c(0xFFFFFF), link = c(0xC65D24), linkhover = c(0xE0824C),
        ok = c(0x7FD4A4), okbg = c(0x183126), okline = c(0x2B4A3A),
        danger = c(0xF19A8E), dangerline = c(0x5A2F2B),
        tintD = c(0x2A1A22), inkD = c(0xE06A93), tintU = c(0x2E1D16), inkU = c(0xF08A5D),
        tintF = c(0x172437), inkF = c(0x6FA3E8), tintA = c(0x162A30), inkA = c(0x5CC3D6),
        rowbg = c(0x1C1B1E), rowkey = c(0x2E2D31),
        newbg = c(0x2E1D16), newink = c(0xF7BB8A),
        handle = 0xD9000000.toInt(), // rgba(0,0,0,0.85)
        kbd = c(0x0A0D10), kbdkey = c(0x2E2D31), kbdtext = c(0xE8EAED),
        kbdaccent = c(0xF08A3C), onkbdaccent = c(0x1A1006),
        kbdmod = c(0x222125), kbdmodtext = c(0xA9B6C1),
    )

    val LIGHT = Tokens(
        dark = false,
        bg = c(0xF5F7F9), bg2 = c(0xE9EDF1), surface = c(0xFFFFFF), surface2 = c(0xEEF2F5),
        chip = c(0xE7ECF0), sel = c(0xDCE3EA), pill = c(0xE6EAEE),
        warnbg = c(0xFFF3E8), warnline = c(0xEFC39E),
        line = c(0xD5DDE4), line2 = c(0x84909B), line3 = c(0xDCE3E9), divider = c(0xE1E7EC),
        knoboff = c(0xC3CDD6), dashoff = c(0xA9B5BF),
        text = c(0x16202A), text2 = c(0x33414E), label = c(0x3E4C59), text3 = c(0x4A5866),
        muted = c(0x56636F), muted2 = c(0x5E6B77), disabled = c(0x6B7782),
        accent = c(0xC65D24), onaccent = c(0xFFFFFF), link = c(0xC65D24), linkhover = c(0x9E4A1B),
        ok = c(0x1E7A4A), okbg = c(0xDDF3E6), okline = c(0x9FD6B6),
        danger = c(0xB23A2A), dangerline = c(0xE8B4AC),
        tintD = c(0xFBE3EC), inkD = c(0xB8336A), tintU = c(0xFCE6DA), inkU = c(0xB54E1E),
        tintF = c(0xDDE8F8), inkF = c(0x2F64B0), tintA = c(0xD9F0F5), inkA = c(0x1D7F93),
        rowbg = c(0xEEF1F4), rowkey = c(0xFFFFFF),
        newbg = c(0xFCE6DA), newink = c(0x8F430B),
        handle = 0xE6FFFFFF.toInt(), // rgba(255,255,255,0.9)
        kbd = c(0xDCE0E5), kbdkey = c(0xFFFFFF), kbdtext = c(0x1F2328),
        kbdaccent = c(0xB5560F), onkbdaccent = c(0xFFFFFF),
        kbdmod = c(0xEEF1F4), kbdmodtext = c(0x4A5866),
    )

    private const val PREFS = "desktop"
    private const val KEY = "theme"

    private fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The person's choice: `system` (default), `light` or `dark`. */
    fun mode(ctx: Context): String = prefs(ctx).getString(KEY, "system").let { if (it == "light" || it == "dark") it else "system" }

    fun setMode(ctx: Context, mode: String) { prefs(ctx).edit().putString(KEY, mode).apply() }

    /** Whether the effective theme is dark: the choice, or Android's dark mode in System mode. */
    fun dark(ctx: Context): Boolean = when (mode(ctx)) {
        "dark" -> true
        "light" -> false
        else -> ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    }

    fun tokens(ctx: Context): Tokens = if (dark(ctx)) DARK else LIGHT

    /**
     * Calls [cb] with the new tokens when the effective theme may have changed: on a configuration
     * change (the activity declares `uiMode` in `configChanges`, so Android delivers it here instead
     * of restarting) and on a change of the `theme` preference. It is not called at once; the caller
     * applies [tokens] itself first. The listeners are removed when the activity is destroyed.
     */
    fun listen(activity: Activity, cb: (Tokens) -> Unit) {
        val l = SharedPreferences.OnSharedPreferenceChangeListener { _, k -> if (k == KEY) activity.runOnUiThread { cb(tokens(activity)) } }
        val p = prefs(activity)
        p.registerOnSharedPreferenceChangeListener(l)
        val cc = object : android.content.ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                // the activity's own resources may not have the new uiMode yet: read it from the callback
                activity.runOnUiThread { cb(tokensFor(activity, newConfig)) }
            }
            @Deprecated("unused") override fun onLowMemory() {}
        }
        activity.registerComponentCallbacks(cc)
        activity.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityDestroyed(a: Activity) {
                if (a !== activity) return
                p.unregisterOnSharedPreferenceChangeListener(l)
                activity.unregisterComponentCallbacks(cc)
                activity.application.unregisterActivityLifecycleCallbacks(this)
            }
            override fun onActivityCreated(a: Activity, s: android.os.Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, s: android.os.Bundle) {}
        })
    }

    private fun tokensFor(ctx: Context, cfg: Configuration): Tokens = when (mode(ctx)) {
        "dark" -> DARK
        "light" -> LIGHT
        else -> if (cfg.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES) DARK else LIGHT
    }

    /** WCAG 2.x contrast ratio of two opaque colours. */
    fun contrast(a: Int, b: Int): Double {
        val la = luminance(a); val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    private fun luminance(color: Int): Double {
        fun ch(v: Int): Double { val s = v / 255.0; return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4) }
        return 0.2126 * ch(color shr 16 and 0xFF) + 0.7152 * ch(color shr 8 and 0xFF) + 0.0722 * ch(color and 0xFF)
    }
}
