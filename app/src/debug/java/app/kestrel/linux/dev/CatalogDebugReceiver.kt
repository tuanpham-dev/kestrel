package app.kestrel.linux.dev

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.io.File
import app.kestrel.linux.session.CatalogCheck
import app.kestrel.linux.session.CatalogStore
import app.kestrel.linux.session.Paths

/**
 * Debug builds only (the debug source set; a release build has neither this class nor its manifest entry): the test channel of the
 * app catalog. The receiver is exported and takes nothing from the broadcast, so another app cannot point
 * the check at its own server: `tools/catalog.sh check-now --url ADDRESS` writes the address override to `files/debug-catalog-url`
 * through `run-as` (which only the shell and the developer can do), then sends `am broadcast -a app.kestrel.linux.dev.CATALOG`.
 * The broadcast reads that file into the check's address override (no file clears it), forgets the schedule and checks now.
 */
class CatalogDebugReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val app = ctx.applicationContext
        val paths = Paths(app)
        CatalogStore.of(app, paths) // (also installs the file log)
        val state = CatalogCheck.state(app)
        val url = try { File(paths.files, "debug-catalog-url").takeIf { it.isFile }?.readText()?.trim().orEmpty() } catch (_: Exception) { "" }
        if (url != state.url) {
            state.url = url
            CatalogStore.log("debug: address override ${url.ifEmpty { "cleared" }}")
        }
        state.lastOk = 0; state.lastFail = 0
        CatalogStore.log("debug: check-now")
        CatalogCheck.maybeCheck(app, force = true)
    }

    companion object { const val ACTION = "app.kestrel.linux.dev.CATALOG" }
}
