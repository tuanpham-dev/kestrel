package app.kestrel.linux.dev

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import app.kestrel.linux.Compositor
import app.kestrel.linux.R
import app.kestrel.linux.input.GamePadStore
import app.kestrel.linux.input.GamePadView
import app.kestrel.linux.input.ImeBridge
import app.kestrel.linux.input.PadRepo
import app.kestrel.linux.input.PadStore
import app.kestrel.linux.input.PcKeyboard
import app.kestrel.linux.input.PcPrefs

/**
 * Debug builds only, run as
 * `adb shell am broadcast -n app.kestrel.linux/.dev.KeyboardDebugReceiver --es <name> <value>`:
 * - `--es layout de`: the Linux keyboard layout (an xkb layout name; `us` restores it).
 * - `--es type TEXT`: types TEXT through the compositor's text path (`Compositor.typeText`), as Android's keyboard does for characters the layout lacks.
 * - `--es kind pc|android`: the Keyboard setting.
 * - `--es open hand|hide`: opens the PC keyboard of the focused window by hand, or hides the keyboard.
 * - `--es height s|m|l`, `--ez split true|false`: the PC keyboard's height and split settings.
 * - `--ez see true|false`, `--es kbdlayout full|game`: See-through and the Layout (Full or Game) of the strip.
 * - `--ez padreset true`: removes the Game layouts (`pc_kbd_pads`, its backup and the old `pc_kbd_pad`), as on a fresh install: one
 *   layout "Gamepad" with the defaults.
 * - `--es padv1 TEXT`: writes TEXT (`\n` for line breaks) as the old v1 text `pc_kbd_pad`, removes the named layouts and starts
 *   again, so the upgrade's migration runs on it.
 * - `--es padsraw TEXT`: writes TEXT (`\n` for line breaks) as the named layouts `pc_kbd_pads` and reads them again.
 * - `--es bubble X,Y`: where the bubble is dropped, as fractions (portrait and landscape keys both).
 * - `--es clip TEXT`: puts TEXT on Android's clipboard (for Paste).
 * - `--ez state true [--es nonce X]`: logs the keyboard's state (policy state, layout, held keys, modifiers, the
 *   touch-to-key delay, and every key's rectangle as `key <code> x y w h` in screen pixels; in the Game layout also `edit on|off sheet ID|confirm|none`,
 *   `layout <id> <name>`, `notfit <n>`, one `pad <id> x y w h <hold> on|off <shape> <group|-> <label>` per control, in Edit mode
 *   `name <id> x y w h` and `label <id> x y w h` lines, and `pick <code> x y w h` for the open sheet's keyboard).
 * - `--ez a11y true [--es nonce X]`: one `node <i> sel|- clickable|- "<description>" actions <id name>:<label>,...` line per
 *   virtual node of the gamepad; `--es a11yact "<i> <id name>|click"` performs that action on node i.
 * Output goes to logcat under the tag kestrel-keys.
 */
class KeyboardDebugReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val prefs = ctx.getSharedPreferences("desktop", Context.MODE_PRIVATE)
        intent.getStringExtra("layout")?.let {
            Log.i("kestrel-keys", "layout command: $it")
            Compositor.setLayout(it)
        }
        // text typed the way Android's keyboard commits it for characters the layout lacks (the compositor's temporary keymap)
        intent.getStringExtra("type")?.let {
            Log.i("kestrel-keys", "type command: $it")
            Compositor.typeText(it)
        }
        intent.getStringExtra("kind")?.let {
            Log.i("kestrel-keys", "kind command: $it")
            prefs.edit().putString(PcPrefs.KIND, if (it == "pc") PcPrefs.KIND_PC else PcPrefs.KIND_ANDROID).apply()
        }
        intent.getStringExtra("height")?.let { prefs.edit().putString(PcPrefs.HEIGHT, it).apply() }
        if (intent.hasExtra("split")) prefs.edit().putBoolean(PcPrefs.SPLIT, intent.getBooleanExtra("split", false)).apply()
        if (intent.hasExtra("see")) prefs.edit().putBoolean(PcPrefs.SEE, intent.getBooleanExtra("see", false)).apply()
        intent.getStringExtra("kbdlayout")?.let { prefs.edit().putString(PcPrefs.LAYOUT, if (it == "game") "game" else "full").apply() }
        if (intent.getBooleanExtra("padreset", false)) {
            Log.i("kestrel-keys", "padreset command")
            prefs.edit().remove(GamePadStore.PREF).apply()
            PadRepo.resetForTest(prefs)
        }
        intent.getStringExtra("padv1")?.let {
            Log.i("kestrel-keys", "padv1 command")
            prefs.edit().putString(GamePadStore.PREF, it.replace("\\n", "\n")).apply()
            PadRepo.resetForTest(prefs)
        }
        intent.getStringExtra("padsraw")?.let {
            Log.i("kestrel-keys", "padsraw command")
            prefs.edit().putString(PadStore.PREF, it.replace("\\n", "\n")).apply()
            PadRepo.reloadForTest(prefs)
        }
        intent.getStringExtra("bubble")?.let { prefs.edit().putString(PcPrefs.BUBBLE_P, it).putString(PcPrefs.BUBBLE_L, it).apply() }
        intent.getStringExtra("clip")?.let {
            Log.i("kestrel-keys", "clip command")
            ctx.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("kestrel", it))
        }
        intent.getStringExtra("open")?.let {
            Log.i("kestrel-keys", "open command: $it")
            val kb = focused()
            when (it) {
                "hand" -> if (kb != null) ImeBridge.showByHand(kb.root) else Log.i("kestrel-keys", "no keyboard controller in the focused window")
                "hide" -> ImeBridge.hideKeyboard()
            }
        }
        if (intent.getBooleanExtra("state", false)) {
            // every line carries the request's nonce (`--es nonce X`), so a script parses only its own dump
            val n = intent.getStringExtra("nonce") ?: "0"
            val kb = focused()
            Log.i("kestrel-keys", "state[$n] begin")
            if (kb == null) Log.i("kestrel-keys", "state[$n] none (focused window ${ImeBridge.focusedRoot}, kind ${prefs.getString(PcPrefs.KIND, "android")})")
            else for (l in kb.describe()) Log.i("kestrel-keys", "state[$n] $l")
            Log.i("kestrel-keys", "state[$n] end")
        }
        // `--ez a11y true [--es nonce X]`: the gamepad's accessibility nodes as the provider gives them
        if (intent.getBooleanExtra("a11y", false)) {
            val n = intent.getStringExtra("nonce") ?: "0"
            val pad = focused()?.let { padView(it) }
            Log.i("kestrel-keys", "a11y[$n] begin")
            if (pad != null) for (l in a11yLines(ctx, pad)) Log.i("kestrel-keys", "a11y[$n] $l")
            Log.i("kestrel-keys", "a11y[$n] end")
        }
        // `--es a11yact "<node> <action id entry name>"`: performs that action on the node, as TalkBack would (e.g. `3 pad_action_larger`)
        intent.getStringExtra("a11yact")?.let { arg ->
            val pad = focused()?.let { padView(it) } ?: return@let
            val parts = arg.trim().split(" ")
            val node = parts.getOrNull(0)?.toIntOrNull() ?: return@let
            val name = parts.getOrNull(1) ?: return@let
            val id = when (name) {
                "click" -> AccessibilityNodeInfo.ACTION_CLICK
                "pad_action_larger" -> R.id.pad_action_larger
                "pad_action_smaller" -> R.id.pad_action_smaller
                "pad_action_assign" -> R.id.pad_action_assign
                "pad_action_remove" -> R.id.pad_action_remove
                else -> return@let
            }
            val ok = pad.accessibilityNodeProvider.performAction(node, id, null)
            Log.i("kestrel-keys", "a11yact $node $name -> $ok")
        }
    }

    /** The focused window's gamepad view (the Game layout), found under its keyboard's frame. */
    private fun padView(kb: PcKeyboard): GamePadView? {
        fun find(v: View): GamePadView? {
            if (v is GamePadView) return v
            if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
            return null
        }
        return find(kb.view.rootView)
    }

    /** One `node <i> sel|- clickable|- "<description>" actions <id>=<entry or hex>:<label>,...` line per virtual node of the gamepad. */
    private fun a11yLines(ctx: Context, pad: GamePadView): List<String> {
        val prov = pad.accessibilityNodeProvider
        val out = arrayListOf("pad-a11y important ${pad.importantForAccessibility} shown ${pad.isShown}")
        val host = prov.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID) ?: return out
        for (i in 0 until host.childCount) {
            val n = prov.createAccessibilityNodeInfo(i) ?: continue
            val acts = n.actionList.joinToString(",") { a ->
                val name = try { ctx.resources.getResourceEntryName(a.id) } catch (e: Exception) { "0x" + Integer.toHexString(a.id) }
                "$name:${a.label ?: ""}"
            }
            out += "node $i ${if (n.isSelected) "sel" else "-"} ${if (n.isClickable) "clickable" else "-"} \"${n.contentDescription}\" actions $acts"
        }
        return out
    }

    private fun focused(): PcKeyboard? = PcKeyboard.all.firstOrNull { it.root == ImeBridge.focusedRoot }
}
