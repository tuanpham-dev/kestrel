package app.kestrel.linux.create

import app.kestrel.linux.BuildConfig
import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import app.kestrel.linux.Compositor
import app.kestrel.linux.home.HomeActivity
import app.kestrel.linux.home.Ui
import app.kestrel.linux.session.Paths
import app.kestrel.linux.session.SystemInfo
import app.kestrel.linux.session.Systems
import app.kestrel.linux.ui.DesktopInstall
import app.kestrel.linux.ui.Kit
import app.kestrel.linux.ui.Theme
import java.io.File

/**
 * The Creating screen: the system's name and choices, then
 * Download, Check Kestrel's signature, Unpack and Set up, the active one with MB done, MB total and
 * the time left. A failure shows its reason in words with Try again and Cancel; an unfinished
 * creation whose process was ended shows Interrupted with the same two buttons. Reads the system's
 * metadata and [CreateService.live]; the work itself runs in [CreateService].
 */
class CreatingActivity : Activity() {
    private lateinit var paths: Paths
    private lateinit var k: Kit
    private lateinit var t: Theme.Tokens
    private val ui = Handler(Looper.getMainLooper())
    private var dialog: Dialog? = null
    private var id = ""
    private var cancelling = false

    private var body: LinearLayout? = null
    private var stepsBox: LinearLayout? = null
    private var shownSignature = ""
    private var shownSteps = ""

    private val tick = object : Runnable {
        override fun run() { refresh(); ui.postDelayed(this, 500) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        id = intent.getStringExtra("id").orEmpty()
        paths = Paths(this)
        Theme.listen(this) { shownSignature = ""; refresh() }
        refresh()
        // the "ready" notice needs this permission: asked once, here, and creating goes on either way
        if (android.os.Build.VERSION.SDK_INT >= 33 && savedInstanceState == null && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // granted or not, nothing here depends on it: the creation runs, and the screen shows its progress
        shownSignature = ""; refresh()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        id = intent?.getStringExtra("id").orEmpty()
        shownSignature = ""; cancelling = false
        refresh()
    }

    override fun onStart() { super.onStart(); ui.removeCallbacks(tick); ui.post(tick) }

    override fun onStop() {
        ui.removeCallbacks(tick)
        dialog?.dismiss(); dialog = null
        super.onStop()
    }

    // ---- model

    private enum class Mode { Running, Failed, Interrupted, Ready, Finish }

    private class View_(val info: SystemInfo, val mode: Mode, val stage: String, val done: Long, val total: Long, val perSec: Double, val note: String, val error: String?)

    private fun model(): View_? {
        val info = if (Paths.validName(id)) Systems.of(this).load(id) else null
        if (info == null) return null
        val cr = info.create
        if (cr == null) {
            // Set up is done: step 5, Install the desktop, runs, ended with a failure, or waits for Finish install
            val running = CreateService.isRunning(id)
            if (!running && !Systems.of(this).unfinished(info)) return View_(info, Mode.Ready, "done", 0, 0, 0.0, "", null)
            val (text, pm) = CreateService.installProgress(id)
            val fail = info.installFailure?.reason
            val mode = when { running -> Mode.Running; fail != null -> Mode.Failed; else -> Mode.Finish }
            return View_(info, mode, "install", pm.coerceAtLeast(0).toLong(), if (pm >= 0) 1000 else 0, 0.0, text, if (running) null else fail)
        }
        val live = CreateService.live?.takeIf { it.id == id }
        val running = CreateService.isRunning(id)
        // a try that has started (the service clears the old failure first) is running, whatever is still on record
        val mode = when {
            running -> Mode.Running
            cr.error != null -> Mode.Failed
            else -> Mode.Interrupted
        }
        val stage = (live?.stage ?: cr.stage).let { if (it == "verify") "download" else it }
        return View_(info, mode, stage, live?.done ?: cr.done, live?.total ?: cr.total, live?.perSec ?: 0.0, live?.note.orEmpty(), if (running) null else cr.error)
    }

    private fun mb(b: Long) = if (b >= 1_000_000_000L) "%.1f GB".format(b / 1e9) else "${b / 1_000_000} MB"

    private fun left(total: Long, done: Long, perSec: Double): String {
        if (perSec < 1000 || total <= done) return ""
        val s = ((total - done) / perSec).toLong()
        return " · " + when {
            s >= 3600 -> "about ${s / 3600} h ${(s % 3600) / 60} min left"
            s >= 90 -> "about ${(s + 30) / 60} min left"
            else -> "about ${s.coerceAtLeast(5)} s left"
        }
    }

    /** The five creation steps for [v]: the signed manifest is checked before the first byte of the image comes, so its step turns done while Download runs. */
    private fun steps(v: View_): List<Kit.Step> {
        val pending = Kit.StepState.Pending; val active = Kit.StepState.Active; val doneS = Kit.StepState.Done; val failed = Kit.StepState.Failed
        // 0 Download, 1 Check Kestrel's signature, 2 Unpack, 3 Set up, 4 Install the desktop
        val state = IntArray(5)
        val detail = arrayOfNulls<String>(5)
        val e = v.error
        val install = v.stage == "install"
        // (a failure of the pack request belongs to the Download step too)
        val net = !install && e != null && (CreateService.reason(e).startsWith("The download stopped") || CreateService.isPackError(e))
        val ready = v.mode == Mode.Ready
        val at = when (v.stage) { "manifest" -> 1; "download" -> 0; "unpack" -> 2; "setup" -> 3; "install" -> 4; else -> if (ready) 5 else 0 }
        for (i in 0..4) state[i] = when {
            ready -> 2
            i == at -> 1
            else -> when (i) {
                0 -> if (at in 2..4) 2 else 0
                1 -> if (at in 0..4 && v.stage != "manifest") 2 else 0
                2 -> if (at in 3..4) 2 else 0
                3 -> if (at == 4) 2 else 0
                else -> 0
            }
        }
        if (v.mode == Mode.Failed && !ready) {
            val f = if (install) 4 else if (v.stage == "manifest" && net) 0 else if (v.stage == "manifest") 1 else if (v.stage == "download" && e?.contains("damaged") == true) 1 else at
            for (j in 0..4) if (state[j] == 1) state[j] = 0
            state[f] = 3
            // the reason (for step 5 the package manager's own message) is shown once, in the card below the steps: the step only says where it stopped
            detail[f] = "Stopped here"
        }
        // a pack request's own words (waiting for Wi-Fi, Open Kestrel to continue) take the place of the byte count
        if (state[0] == 1 && v.mode != Mode.Failed) detail[0] = if (v.note.isNotEmpty() && v.stage == "download") v.note else if (v.total > 0) "${mb(v.done)} of ${mb(v.total)}${left(v.total, v.done, v.perSec)}" else "Starting"
        if (state[0] == 2) detail[0] = if (ready) null else "Downloaded"
        if (state[1] == 1 && v.mode != Mode.Failed) detail[1] = "Checking the image's signed manifest"
        if (state[1] == 2 && !ready) detail[1] = "The signature matches Kestrel's key"
        if (state[2] == 1 && v.mode != Mode.Failed) detail[2] = if (v.total > 0) "${mb(v.done)} of ${mb(v.total)}${left(v.total, v.done, v.perSec)}" else "Starting"
        if (state[3] == 1 && v.mode != Mode.Failed) detail[3] = v.note.ifEmpty { "Account and mode" }
        if (state[3] == 0) detail[3] = "Your account, the password and the mode"
        if (state[4] == 1 && v.mode == Mode.Running) detail[4] = v.note
        if (state[4] == 0 && !install || v.mode == Mode.Finish) detail[4] = "${desktopName(v.info.create?.desktop ?: Compositor.desktop(this, v.info.id))} and its ${if ((v.info.create?.apps ?: v.info.apps) == "full") "Full" else "Minimal"} apps, installed in Linux"
        if (v.mode == Mode.Interrupted && state.indexOf(1) >= 0) detail[state.indexOf(1)] = "Interrupted: Kestrel was ended while this ran"
        val order = listOf("Download", "Check Kestrel's signature", "Unpack", "Set up", "Install the desktop")
        return order.mapIndexed { i, title ->
            Kit.Step(title, detail[i], when (state[i]) { 1 -> if (v.mode == Mode.Interrupted || v.mode == Mode.Finish) pending else active; 2 -> doneS; 3 -> failed; else -> pending })
        }
    }

    // ---- screen

    private fun refresh() {
        if (isFinishing || isDestroyed) return
        val v = model()
        if (v == null) { // cancelled and removed, or never there
            startActivity(Intent(this, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            finish(); return
        }
        t = Theme.tokens(this)
        // step 5's Cancel button follows the install's own state (phase, cancellable, cancelling), so it rebuilds with it
        val ds = DesktopInstall.state as? DesktopInstall.State.Running
        val dsig = if (v.stage == "install" && v.mode == Mode.Running) "${ds?.system == v.info.id}|${ds?.phase}|${ds?.cancellable}|${DesktopInstall.cancelling}" else ""
        val sig = listOf(v.mode, v.stage == "install", dsig, v.error, cancelling, v.info.name, v.info.rootRefused, resources.configuration.screenWidthDp, t.dark).joinToString("|")
        if (sig != shownSignature || body == null) { shownSignature = sig; shownSteps = ""; build(v) }
        val st = steps(v)
        // the package manager's latest line under step 5's bar (only while this system's install runs)
        activity = if (v.stage == "install" && v.mode == Mode.Running) ds?.takeIf { it.system == v.info.id }?.activity.orEmpty() else ""
        val ssig = st.joinToString("|") { "${it.title}:${it.detail}:${it.state}" } + "|" + (if (v.total > 0) v.done * 1000 / v.total else -1) + "|" + activity
        if (ssig != shownSteps) { shownSteps = ssig; stepsBox?.let { fill(it, st, v) } }
    }

    /** The install's latest package-manager line, empty when none or not installing. */
    private var activity = ""

    private fun text(s: CharSequence, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color)
        typeface = android.graphics.Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", android.graphics.Typeface.NORMAL)
        includeFontPadding = false
    }

    private fun lp(w: Int, h: Int) = LinearLayout.LayoutParams(w, h)

    private fun fill(box: LinearLayout, list: List<Kit.Step>, v: View_) {
        box.removeAllViews()
        box.addView(k.steps(list))
        val active = list.indexOfFirst { it.state == Kit.StepState.Active }
        if (active in listOf(0, 2, 4) && v.total > 0 && v.mode == Mode.Running) box.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; progress = (v.done * 1000 / v.total).toInt().coerceIn(0, 1000)
            progressTintList = ColorStateList.valueOf(t.text)
            progressBackgroundTintList = ColorStateList.valueOf(t.divider)
            progressBackgroundTintMode = android.graphics.PorterDuff.Mode.SRC_IN
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, lp(-1, k.dp(6)).apply { topMargin = k.dp(10) })
        if (active == 4 && v.mode == Mode.Running && activity.isNotEmpty())
            box.addView(DesktopInstall.activityView(this, t, activity), lp(-1, -2).apply { topMargin = k.dp(8) })
    }

    private fun build(v: View_) {
        k = Kit(this, t)
        val wide = resources.configuration.screenWidthDp >= 600
        val i = v.info
        window.setBackgroundDrawable(ColorDrawable(t.bg))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            if (wide) setPadding(k.dp(40), k.dp(20), k.dp(40), k.dp(20)) else setPadding(k.dp(8), k.dp(12), k.dp(8), k.dp(12))
            background = object : Drawable() {
                val p = Paint().apply { color = t.divider }
                override fun draw(c: Canvas) { c.drawRect(bounds.left.toFloat(), (bounds.bottom - k.dp(1)).toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat(), p) }
                override fun setAlpha(a: Int) {}
                override fun setColorFilter(cf: ColorFilter?) {}
                @Deprecated("") override fun getOpacity() = PixelFormat.TRANSLUCENT
            }
            addView(Ui.iconButton(k, Ui.Icon.Kind.BACK, "Back to Linux systems", 48, 22, if (wide) t.chip else 0, t.text2) { home() }, lp(k.dp(48), k.dp(48)).apply { rightMargin = k.dp(if (wide) 12 else 8) })
            addView(text(if (v.mode == Mode.Ready) "“${i.name}” is ready" else if (v.stage == "install") "Finishing “${i.name}”" else "Creating “${i.name}”", if (wide) 26f else 20f, t.text, true).apply {
                isAccessibilityHeading = true; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            })
        })
        val inner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(k.dp(if (wide) 0 else 16), k.dp(20), k.dp(if (wide) 0 else 16), k.dp(28)) }
        // the system and its choices
        inner.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(k.dp(18), k.dp(16), k.dp(18), k.dp(16))
            background = k.shape(t.surface, 20, t.line3)
            val logo = Ui.distroLogo(i.distro)
            addView(if (logo != 0) Ui.logoTile(k, logo, 48, 9, 14) else text(Ui.distroLabel(i).firstOrNull()?.uppercaseChar()?.toString() ?: "?", 20f, tint(i).second, true).apply {
                gravity = Gravity.CENTER; background = k.shape(tint(i).first, 14)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, lp(k.dp(48), k.dp(48)).apply { rightMargin = k.dp(14) })
            addView(LinearLayout(this@CreatingActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(i.name, 18f, t.text, true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
                addView(text(subtitle(i), 14f, t.text2), lp(-2, -2).apply { topMargin = k.dp(3) })
                addView(text(choices(i), 13f, t.muted), lp(-2, -2).apply { topMargin = k.dp(2) })
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }, lp(-1, -2))
        if (i.rootRefused) inner.addView(text("Root was refused, so this system is created in normal mode. You can switch it to root mode later in Settings.", 13f, t.text2)
            .apply { setLineSpacing(0f, 1.15f); setPadding(k.dp(14), k.dp(10), k.dp(14), k.dp(10)); background = k.shape(t.warnbg, 14, t.warnline) }, lp(-1, -2).apply { topMargin = k.dp(12) })
        stepsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(k.dp(18), k.dp(10), k.dp(18), k.dp(12))
            background = k.shape(t.surface, 20, t.line3)
        }
        inner.addView(stepsBox, lp(-1, -2).apply { topMargin = k.dp(14) })
        if (v.stage == "install" && v.mode != Mode.Ready) installBlock(inner, v)
        else when (v.mode) {
            Mode.Finish -> {}
            Mode.Failed, Mode.Interrupted -> {
                val failed = v.mode == Mode.Failed
                inner.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(k.dp(18), k.dp(16), k.dp(18), k.dp(16))
                    background = k.shape(if (failed) t.surface else t.warnbg, 20, if (failed) t.dangerline else t.warnline)
                    addView(text(if (failed) CreateService.reason(v.error ?: "") else "Interrupted: Kestrel was ended while creating this system.", 15f, if (failed) t.danger else t.text, true).apply { setLineSpacing(0f, 1.15f) })
                    addView(text(
                        (if (failed && CreateService.nameTaken(v.error)) "The download is kept: with another user name, Set up runs again without downloading anything. " else if (failed && CreateService.isPackError(v.error)) "Trying again asks Google Play for the pack again. " else if (failed) (if (v.done > 0) "What was downloaded is kept, so trying again continues where it stopped. " else "Trying again starts the check again. ") else "Try again continues the download from the bytes kept and repeats any later step from its start. ") +
                            "Nothing else on this device was changed: your other systems were not touched.",
                        14f, t.text2,
                    ).apply { setLineSpacing(0f, 1.2f) }, lp(-1, -2).apply { topMargin = k.dp(8) })
                    if (needsPassword(i)) addView(text("The password was not kept: Kestrel never stores it. Try again asks for it once more.", 14f, t.text2)
                        .apply { setLineSpacing(0f, 1.2f) }, lp(-1, -2).apply { topMargin = k.dp(8) })
                    addView(LinearLayout(this@CreatingActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        isBaselineAligned = false
                        if (failed && CreateService.nameTaken(v.error))
                            addView(Ui.pill(k, "Change user name", Ui.Kind.Primary, 48, 24) { changeUser(i) }, LinearLayout.LayoutParams(0, -1, 1f))
                        else addView(Ui.pill(k, "Try again", Ui.Kind.Primary, 48, 24) { tryAgain(i) }, LinearLayout.LayoutParams(0, -1, 1f))
                        addView(Ui.pill(k, "Cancel", Ui.Kind.Outline, 48, 24) { askCancel(i) }, LinearLayout.LayoutParams(0, -1, 1f).apply { leftMargin = k.dp(10) })
                    }, lp(-1, -2).apply { topMargin = k.dp(16) })
                }, lp(-1, -2).apply { topMargin = k.dp(14) })
            }
            Mode.Running -> {
                inner.addView(text(
                    if (cancelling) "Cancelling: the current step finishes, then everything of this system is removed." else
                        "You can leave Kestrel: creating goes on, a notification shows the progress, and Kestrel tells you when it is ready. Stopping or starting Linux does not affect it.",
                    14f, t.muted,
                ).apply { setLineSpacing(0f, 1.2f) }, lp(-1, -2).apply { topMargin = k.dp(14) })
                inner.addView(Ui.pill(k, if (cancelling) "Cancelling…" else "Cancel", Ui.Kind.Outline, 48, 24) { askCancel(i) }.apply { if (cancelling) { isEnabled = false; alpha = 0.45f } },
                    lp(-2, -2).apply { topMargin = k.dp(14) })
            }
            Mode.Ready -> {
                inner.addView(text("It is ready: the desktop is installed. Start opens it now, or go to Home and start it later.", 14f, t.text2), lp(-1, -2).apply { topMargin = k.dp(14) })
                inner.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    isBaselineAligned = false
                    addView(Ui.pill(k, "Start", Ui.Kind.Primary, 48, 24) { start(i) }, LinearLayout.LayoutParams(0, -1, 1f))
                    addView(Ui.pill(k, "Go to Home", Ui.Kind.Outline, 48, 24) { home() }, LinearLayout.LayoutParams(0, -1, 1f).apply { leftMargin = k.dp(10) })
                }, lp(-1, -2).apply { topMargin = k.dp(14) })
            }
        }
        if (cancelling && v.mode != Mode.Running) inner.addView(text("Removing the files of this system…", 14f, t.muted), lp(-1, -2).apply { topMargin = k.dp(14) })
        val holder = FrameLayout(this).apply { addView(inner, FrameLayout.LayoutParams(if (wide) k.dp(640) else -1, -2, Gravity.CENTER_HORIZONTAL)) }
        col.addView(ScrollView(this).apply { isFillViewport = true; overScrollMode = View.OVER_SCROLL_NEVER; addView(holder, ViewGroup.LayoutParams(-1, -2)) }, LinearLayout.LayoutParams(-1, 0, 1f))
        val root = FrameLayout(this)
        root.addView(col, FrameLayout.LayoutParams(-1, -1))
        root.setOnApplyWindowInsetsListener { vw, ins ->
            val b = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            vw.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsets.CONSUMED
        }
        body = inner
        setContentView(root)
        window.insetsController?.setSystemBarsAppearance(
            if (t.dark) 0 else WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
        )
    }

    /** Step 5's buttons and words: Cancel and a failure keep the system, so none of them removes anything. */
    private fun installBlock(inner: LinearLayout, v: View_) {
        val i = v.info
        when (v.mode) {
            Mode.Running -> {
                inner.addView(text(
                    "You can leave Kestrel: the desktop installs in Linux without a window, a notification shows the progress, and Kestrel tells you when it is ready. Cancel keeps the system; Finish install continues from the packages already downloaded.",
                    14f, t.muted,
                ).apply { setLineSpacing(0f, 1.2f) }, lp(-1, -2).apply { topMargin = k.dp(14) })
                val s = DesktopInstall.state as? DesktopInstall.State.Running
                val cancellable = s != null && s.system == i.id && s.cancellable && !DesktopInstall.cancelling
                inner.addView(Ui.pill(k, if (DesktopInstall.cancelling) "Cancelling…" else "Cancel install", Ui.Kind.Outline, 48, 24) { DesktopInstall.cancel(paths); shownSignature = ""; refresh() }
                    .apply { if (!cancellable) { isEnabled = false; alpha = 0.45f } }, lp(-2, -2).apply { topMargin = k.dp(14) })
                if (s != null && s.system == i.id && !s.cancellable && !DesktopInstall.cancelling)
                    inner.addView(text("The packages are being installed; that cannot be cancelled.", 13f, t.muted), lp(-1, -2).apply { topMargin = k.dp(8) })
            }
            Mode.Failed -> inner.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(k.dp(18), k.dp(16), k.dp(18), k.dp(16))
                background = k.shape(t.surface, 20, t.dangerline)
                addView(text(v.error ?: "", 15f, t.danger, true).apply { setLineSpacing(0f, 1.15f) })
                addView(text("${i.name} is kept with everything downloaded so far: Try again continues from there. Nothing else on this device was changed.", 14f, t.text2)
                    .apply { setLineSpacing(0f, 1.2f) }, lp(-1, -2).apply { topMargin = k.dp(8) })
                addView(LinearLayout(this@CreatingActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    // a label that wraps to two lines must not push its neighbour down: no baseline alignment, equal heights
                    isBaselineAligned = false
                    addView(Ui.pill(k, "Try again", Ui.Kind.Primary, 48, 24) { finish(i) }, LinearLayout.LayoutParams(0, -1, 1f))
                    addView(Ui.pill(k, "Back to Linux systems", Ui.Kind.Outline, 48, 24) { home() }, LinearLayout.LayoutParams(0, -1, 1f).apply { leftMargin = k.dp(10) })
                }, lp(-1, -2).apply { topMargin = k.dp(16) })
            }, lp(-1, -2).apply { topMargin = k.dp(14) })
            else -> {
                val other = (if (app.kestrel.linux.session.SessionService.sessionActive) app.kestrel.linux.session.SessionService.stateSystem else null)?.takeIf { it != i.id }
                    ?.let { Systems.of(this).get(it)?.name }
                inner.addView(text(
                    "${i.name} is unpacked and set up, but its desktop is not installed yet. Finish install downloads and installs it in Linux." +
                        (if (other != null) " $other is running: Finish install asks to stop it first." else ""),
                    14f, t.text2,
                ).apply { setLineSpacing(0f, 1.2f) }, lp(-1, -2).apply { topMargin = k.dp(14) })
                inner.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    isBaselineAligned = false
                    addView(Ui.pill(k, "Finish install", Ui.Kind.Primary, 48, 24) { finish(i) }, LinearLayout.LayoutParams(0, -1, 1f))
                    addView(Ui.pill(k, "Back to Linux systems", Ui.Kind.Outline, 48, 24) { home() }, LinearLayout.LayoutParams(0, -1, 1f).apply { leftMargin = k.dp(10) })
                }, lp(-1, -2).apply { topMargin = k.dp(14) })
            }
        }
    }

    /** Start on a ready system: the same as Start on its Home card, which selects it and opens its desktop. */
    private fun start(i: SystemInfo) {
        if (app.kestrel.linux.session.Maintenance.active) { notice("Backup or restore running", "A backup or restore is running. Start Linux when it has finished."); return }
        // another system's session runs: selecting this one under it would make the selection differ from what runs (Home asks to switch)
        val running = if (app.kestrel.linux.session.SessionService.sessionActive) (app.kestrel.linux.session.SessionService.stateSystem ?: Paths.running) else null
        if (running != null && running != i.id) {
            val from = Systems.of(this).get(running)?.name ?: "Linux"
            val d = k.confirm("Switch to ${i.name}?", "$from stops first: its Linux apps close, so save your work in them. Then ${i.name} starts.", "Stop $from and switch", false) {
                kotlin.concurrent.thread(name = "kestrel-creating-switch") {
                    val stopped = app.kestrel.linux.session.SessionService.stopAndWait(this)
                    ui.post {
                        if (isFinishing || isDestroyed) return@post
                        if (!stopped) notice("Linux did not stop", "Linux did not stop within 45 seconds. Try again.") else open(i)
                    }
                }
            }
            dialog?.dismiss(); dialog = d
            d.show()
            return
        }
        open(i)
    }

    private fun open(i: SystemInfo) {
        if (!paths.select(i.id)) { notice("Cannot start ${i.name}", "This system cannot be started: its files are missing."); return }
        startActivity(Intent(this, app.kestrel.linux.desktop.DesktopActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    private fun finish(i: SystemInfo) {
        CreateService.askFinish(this, i) { shownSignature = ""; refresh() }
    }

    private fun tint(i: SystemInfo): Pair<Int, Int> {
        val d = i.distro.lowercase()
        return when {
            d.startsWith("debian") -> t.tintD to t.inkD
            d.startsWith("ubuntu") -> t.tintU to t.inkU
            d.startsWith("fedora") -> t.tintF to t.inkF
            d.startsWith("arch") -> t.tintA to t.inkA
            else -> t.surface2 to t.text2
        }
    }

    private fun desktopName(d: String) = when (d) { "plasma" -> "KDE Plasma"; "gnome" -> "GNOME"; else -> "XFCE" }

    private fun subtitle(i: SystemInfo): String {
        val cr = i.create
        return Ui.distroLabel(i) + " · " + desktopName(cr?.desktop ?: Compositor.desktop(this, i.id)) + " · " + (if ((cr?.apps ?: i.apps) == "full") "Full apps" else "Minimal apps") + if ((cr?.shell ?: i.shell)) " · Touch shell" else ""
    }

    private fun choices(i: SystemInfo): String {
        val mode = if (BuildConfig.PLAY) "" else (if (i.create?.root == true) "Root mode" else "Normal mode") + " · "
        val display = i.scale?.let { "display ${Math.round(it * 100)} %" } ?: "display follows Android"
        return "$mode$display · " + if (i.gpu) "GPU" else "software graphics"
    }

    // ---- actions

    private fun home() {
        startActivity(Intent(this, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }

    /** Set up has not run its account step and the person typed a password: it is asked for again. */
    private fun needsPassword(i: SystemInfo): Boolean {
        val cr = i.create ?: return false
        if (cr.setupDone || !cr.passwordSet || PasswordHolder.get(i.id) != null) return false
        val done = File(paths.rootfsOf(i.id), "etc/kestrel/account-done")
        return !(try { done.isFile && done.readText().trim() == cr.user } catch (_: Exception) { false })
    }

    private fun tryAgain(i: SystemInfo) {
        CreateService.runningSystem(this)?.let { other ->
            if (other.id != i.id) { notice("A system is being created", "“${other.name}” is being created. Try again when it has finished."); return }
        }
        if (!needsPassword(i)) { go(i, null); return }
        lateinit var dlg: Dialog
        val a = k.field("Password for ${i.create?.user}", "Typed again: Kestrel does not keep it")
        val b = k.field("Repeat the password", null)
        for (f in listOf(a, b)) k.fieldInput(f).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; isSaveEnabled = false }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text("Enter the password again", 20f, t.text, true).apply { isAccessibilityHeading = true })
            addView(text("Kestrel never stores the password, so it was lost when Kestrel was ended. Leave both fields empty for no password.", 14f, t.text2).apply { setLineSpacing(0f, 1.15f) }, lp(-1, -2).apply { topMargin = k.dp(8) })
            addView(a, lp(-1, -2).apply { topMargin = k.dp(14) })
            addView(b, lp(-1, -2).apply { topMargin = k.dp(10) })
            addView(LinearLayout(this@CreatingActivity).apply {
                gravity = Gravity.END
                addView(k.textButton("Cancel") { dlg.dismiss() })
                addView(k.primaryButton("Continue") {
                    fun chars(f: View) = k.fieldInput(f).text.let { e -> CharArray(e.length).also { android.text.TextUtils.getChars(e, 0, e.length, it, 0) } }
                    val chars = chars(a); val again = chars(b)
                    val same = chars.contentEquals(again); val newline = chars.contains('\n') || chars.contains('\r')
                    again.fill('\u0000')
                    if (newline) { chars.fill('\u0000'); k.setError(a, "A password cannot contain a line break."); return@primaryButton }
                    if (!same) { chars.fill('\u0000'); k.setError(b, "The two passwords are different."); return@primaryButton }
                    k.setError(a, null)
                    k.fieldInput(a).setText(""); k.fieldInput(b).setText("")
                    dlg.dismiss()
                    go(i, chars)
                }, lp(-2, k.dp(48)).apply { leftMargin = k.dp(8) })
            }, lp(-1, -2).apply { topMargin = k.dp(20) })
        }
        dlg = k.sheet(col)
        dialog?.dismiss(); dialog = dlg
        dlg.show()
    }

    private fun go(i: SystemInfo, password: CharArray?) {
        when (val r = CreateService.retry(this, i.id, password)) {
            CreateService.Companion.Start.Ok -> {}
            is CreateService.Companion.Start.Failed -> notice("Could not start", r.why)
            CreateService.Companion.Start.Busy -> notice("A system is being created", "Another system is being created. Try again when it has finished.")
        }
        shownSignature = ""; refresh()
    }

    /** Set up found the user name taken (the wizard's reserved names are only a guess at the image's own): another name, then Set up again, no download. */
    private fun changeUser(i: SystemInfo) {
        lateinit var dlg: Dialog
        val f = k.field("User name", "Lowercase letters, digits, - and _")
        k.fieldInput(f).apply {
            setText(""); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS; importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(s: android.text.Editable?) { k.setError(f, null) }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text("Choose another user name", 20f, t.text, true).apply { isAccessibilityHeading = true })
            addView(text("“${i.create?.user}” is already used by this system. The download is kept: Set up runs again with the new name.", 14f, t.text2).apply { setLineSpacing(0f, 1.15f) }, lp(-1, -2).apply { topMargin = k.dp(8) })
            addView(f, lp(-1, -2).apply { topMargin = k.dp(14) })
            addView(LinearLayout(this@CreatingActivity).apply {
                gravity = Gravity.END
                addView(k.textButton("Cancel") { dlg.dismiss() })
                addView(k.primaryButton("Continue") {
                    val u = k.fieldInput(f).text.toString().trim()
                    when {
                        !WizardActivity.USER.matches(u) -> k.setError(f, "Use lowercase letters, digits, - and _, starting with a letter or _ (up to 32 characters).")
                        WizardActivity.reserved(u) -> k.setError(f, "“$u” is a reserved system name. Pick another.")
                        else -> {
                            dlg.dismiss()
                            val now = Systems.of(this@CreatingActivity).update(i.id) { it.copy(create = it.create?.copy(user = u)) } ?: return@primaryButton
                            // the password (if one was set) is still held, or asked for again
                            tryAgain(now)
                        }
                    }
                }, lp(-2, k.dp(48)).apply { leftMargin = k.dp(8) })
            }, lp(-1, -2).apply { topMargin = k.dp(20) })
        }
        dlg = k.sheet(col)
        dialog?.dismiss(); dialog = dlg
        dlg.show()
    }

    private fun askCancel(i: SystemInfo) {
        val d = k.confirm(
            "Cancel creating “${i.name}”?",
            "Everything of this system is removed, including what was downloaded. Your other systems are not touched.",
            "Remove and cancel", true,
        ) {
            cancelling = true
            CreateService.cancel(this, i.id)
            shownSignature = ""; refresh()
        }
        dialog?.dismiss(); dialog = d
        d.show()
    }

    private fun notice(title: String, bodyText: String) {
        lateinit var dlg: Dialog
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(title, 20f, t.text, true).apply { isAccessibilityHeading = true })
            addView(text(bodyText, 15f, t.text2).apply { setLineSpacing(0f, 1.15f) }, lp(-1, -2).apply { topMargin = k.dp(10) })
            addView(LinearLayout(this@CreatingActivity).apply { gravity = Gravity.END; addView(k.textButton("OK") { dlg.dismiss() }) }, lp(-1, -2).apply { topMargin = k.dp(20) })
        }
        dlg = k.sheet(c)
        dialog?.dismiss(); dialog = dlg
        dlg.show()
    }
}
