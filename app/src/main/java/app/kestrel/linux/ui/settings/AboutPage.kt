package app.kestrel.linux.ui.settings

import android.content.Intent
import android.net.Uri
import android.widget.LinearLayout
import android.widget.Toast
import app.kestrel.linux.BuildConfig
import app.kestrel.linux.Sources
import app.kestrel.linux.create.ImageIndex
import app.kestrel.linux.desktop.Warnings
import app.kestrel.linux.ui.LogExport
import app.kestrel.linux.session.GpuDriver
import java.io.File
import kotlin.concurrent.thread

/**
 * Settings → About: the version, the log export, the privacy policy link, the open-source licences, and the developer image source, which stays
 * hidden until the version row is tapped seven times. No other screen shows the address.
 */
class AboutPage(c: SettingsCtx) : Page(c) {
    override val title = "About"

    private var taps = 0
    private var shown = false

    override fun build() {
        val about = c.ui.section("About")
        val version = try { c.host.packageManager.getPackageInfo(c.host.packageName, 0).versionName } catch (e: Exception) { "?" }
        val os = try {
            File(c.paths.rootfsOf(c.systemId), "etc/os-release").readLines().firstOrNull { it.startsWith("PRETTY_NAME=") }?.substringAfter('=')?.trim('"')
        } catch (e: Exception) { null }
        val dev = LinearLayout(c.host).apply { orientation = LinearLayout.VERTICAL; visibility = android.view.View.GONE }
        val row = c.kit.titled("Kestrel $version", os ?: c.name).apply {
            setPadding(c.dp(16), c.dp(10), c.dp(16), c.dp(10))
            minimumHeight = c.dp(56)
            isClickable = true; isFocusable = true
            setOnClickListener {
                if (shown || BuildConfig.PLAY) return@setOnClickListener
                if (++taps >= 7) {
                    shown = true
                    dev.visibility = android.view.View.VISIBLE
                    Toast.makeText(c.host, "Developer options are shown", Toast.LENGTH_SHORT).show()
                }
            }
        }
        about.addView(row, LinearLayout.LayoutParams(-1, -2))

        c.ui.button(about, "Export logs", "Session, compositor and install logs in one archive, to share") {
            it.isEnabled = false
            thread {
                val uri = try { LogExport.publish(c.host, LogExport.export(c.host, c.paths)) } catch (e: Exception) { null }
                c.onUi {
                    it.isEnabled = true
                    if (uri == null) Toast.makeText(c.host, "Could not write the archive", Toast.LENGTH_LONG).show()
                    else {
                        Toast.makeText(c.host, "Saved in Downloads/Kestrel", Toast.LENGTH_LONG).show()
                        c.host.startActivity(Intent.createChooser(LogExport.shareIntent(uri), "Share Kestrel logs"))
                    }
                }
            }
        }
        c.ui.button(about, "Android process limit", Warnings.aboutSubtitle(c.host)) {
            Warnings.processLimitSheet(c.host).show()
        }
        c.ui.button(about, "Privacy policy", "Opens the policy in the browser") {
            try { c.host.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY_URL))) } catch (e: Exception) {}
        }
        c.ui.button(about, "Open-source licences", "Kestrel is free software (GPL-3.0-or-later)") { c.open("licenses") }

        // the developer image source: the address the wizard lists images from (the Google Play variant has no image source)
        if (!BuildConfig.PLAY) {
            val field = c.kit.field("Image source", Sources.IMAGES)
            val input = c.kit.fieldInput(field).apply {
                setText(ImageIndex.source(c.host).takeIf { it != Sources.IMAGES } ?: "")
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            }
            val prefs = c.host.getSharedPreferences("install", android.content.Context.MODE_PRIVATE)
            dev.addView(c.kit.sectionTitle("Developer"))
            dev.addView(field, LinearLayout.LayoutParams(-1, -2).apply { setMargins(c.dp(4), 0, c.dp(4), 0) })
            dev.addView(LinearLayout(c.host).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(c.kit.primaryButton("Save") {
                    val v = input.text.toString().trim()
                    if (v.isEmpty()) prefs.edit().remove("url").apply() else prefs.edit().putString("url", v).apply()
                    Toast.makeText(c.host, "Saved", Toast.LENGTH_SHORT).show()
                })
                addView(c.kit.textButton("Use the default") { input.setText(""); prefs.edit().remove("url").apply() },
                    LinearLayout.LayoutParams(-2, -2).apply { leftMargin = c.dp(8) })
            }, LinearLayout.LayoutParams(-2, -2).apply { setMargins(c.dp(4), c.dp(10), 0, 0) })
            // hidden Venus switch: Adreno devices only (elsewhere Venus is already the driver); applies from the next session start
            if (java.io.File("/dev/kgsl-3d0").exists()) {
                val gpuPrefs = c.host.getSharedPreferences("desktop", android.content.Context.MODE_PRIVATE)
                c.ui.switch(dev, "Use Android's graphics driver", "Experimental. Draws with the phone's own Vulkan driver instead of Turnip, for comparison and troubleshooting. Applies the next time Linux starts",
                    gpuPrefs.getBoolean(GpuDriver.PREF_HIDDEN, false)) { on ->
                    gpuPrefs.edit().putBoolean(GpuDriver.PREF_HIDDEN, on).apply()
                }
            }
        }
        c.ui.page.addView(dev)
    }

    private companion object {
        const val PRIVACY_URL = "https://tuanpham-dev.github.io/kestrel/privacy.html"
    }
}
