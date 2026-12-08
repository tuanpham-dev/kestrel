package app.kestrel.linux.input

import android.content.SharedPreferences

/** The PC keyboard's settings, kept in the `desktop` prefs. */
object PcPrefs {
    const val KIND = "keyboard_kind"
    /** The last preset chosen in Settings (`s`, `m`, `l`): the height of an orientation with nothing of its own saved. */
    const val HEIGHT = "pc_kbd_height"
    /** The height of each orientation: a preset or a custom key-row height in dp ([PcResize]). */
    const val HEIGHT_P = "pc_kbd_height_p"
    const val HEIGHT_L = "pc_kbd_height_l"
    const val SPLIT = "pc_kbd_split"
    const val SEE = "pc_kbd_see"
    const val LAYOUT = "pc_kbd_layout"
    const val BUBBLE_P = "pc_kbd_bubble_p"
    const val BUBBLE_L = "pc_kbd_bubble_l"
    /** The key preview over a pressed character key, on by default. */
    const val PREVIEW = "pc_kbd_preview"

    const val KIND_ANDROID = "android"
    const val KIND_PC = "pc"
    const val DEFAULT_HEIGHT = "m"
    const val DEFAULT_LAYOUT = "full"
    const val DEFAULT_BUBBLE = "0.92,0.5"

    /** `pc` chooses the PC keyboard; anything else, including nothing, is Android's. */
    fun isPc(kind: String?): Boolean = kind == KIND_PC

    fun isPc(prefs: SharedPreferences): Boolean = isPc(prefs.getString(KIND, KIND_ANDROID))

    /** `"x,y"` as fractions of the window; a bad or out-of-range text gives the default. */
    fun parseBubble(text: String?): Pair<Float, Float> {
        val p = (text ?: DEFAULT_BUBBLE).split(',')
        val x = p.getOrNull(0)?.trim()?.toFloatOrNull()
        val y = p.getOrNull(1)?.trim()?.toFloatOrNull()
        if (p.size != 2 || x == null || y == null || x !in 0f..1f || y !in 0f..1f) return 0.92f to 0.5f
        return x to y
    }
}

/**
 * The PC keyboard's open / hidden / bubble state: pure, so each cell of the
 * table is a unit test.
 */
object PcKeyboardPolicy {
    enum class S { HIDDEN, OPEN_AUTO, OPEN_HAND, BUBBLE }

    enum class T { FIELD_TAPPED, FIELD_ENDED, SWIPE_UP, SWIPE_DOWN, STRIP_BUBBLE, BUBBLE_TAP, STRIP_HIDE, BACK, KEYBOARD_ITEM, RESTART, KIND_CHANGED, FOCUS_TO_OTHER_WINDOW }

    /** [auto] the "pop up on a text field" setting; [solidFull] the keyboard is a full one (see [fullKeyboard]): Back closes it. */
    data class Ctx(val auto: Boolean, val hardwareKeyboard: Boolean, val solidFull: Boolean)

    private fun open(s: S) = s == S.OPEN_AUTO || s == S.OPEN_HAND

    fun next(s: S, t: T, c: Ctx): S = when (t) {
        T.FIELD_TAPPED -> if (s == S.HIDDEN && c.auto && !c.hardwareKeyboard) S.OPEN_AUTO else s
        T.FIELD_ENDED -> if (s == S.OPEN_AUTO) S.HIDDEN else s
        T.SWIPE_UP -> when (s) {
            S.HIDDEN, S.OPEN_AUTO, S.BUBBLE -> S.OPEN_HAND
            S.OPEN_HAND -> S.OPEN_HAND
        }
        T.SWIPE_DOWN -> S.HIDDEN
        T.STRIP_BUBBLE -> if (open(s)) S.BUBBLE else s
        T.BUBBLE_TAP -> if (s == S.BUBBLE) S.OPEN_HAND else s
        T.STRIP_HIDE -> if (open(s)) S.HIDDEN else s
        T.BACK -> if (c.solidFull && open(s)) S.HIDDEN else s
        // the Keyboard item of the quick menu: opens by hand when hidden, else hides
        T.KEYBOARD_ITEM -> if (s == S.HIDDEN) S.OPEN_HAND else S.HIDDEN
        T.RESTART -> S.HIDDEN
        T.KIND_CHANGED -> S.HIDDEN
        // another Kestrel window took the focus (not a plain focus loss: the notification shade must not close it)
        T.FOCUS_TO_OTHER_WINDOW -> S.HIDDEN
    }

    /** A full keyboard, in portrait or phone landscape: not see-through and not the Game layout. Back closes it. */
    fun fullKeyboard(see: Boolean, layoutId: String): Boolean = !see && layoutId != GAME_ID

    /** Back is the keyboard's (and not Linux's) only when it is a full keyboard and open (not the bubble). */
    fun backTakes(s: S, c: Ctx): Boolean = c.solidFull && open(s)

    /** Layout ids of `PcLayouts` that pass touches through. */
    const val GAME_ID = "game"
    const val PHONE_LAND_ID = "phone_land"

    /** See-through, the Game layout and phone landscape let touches reach Linux between keys. */
    fun passThrough(see: Boolean, layoutId: String): Boolean = see || layoutId == GAME_ID || layoutId == PHONE_LAND_ID
}
