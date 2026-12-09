package app.kestrel.linux.session

import android.content.Context
import android.util.Log
import app.kestrel.linux.BuildConfig
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Not available in the Google Play variant (BuildConfig.PLAY): every question here answers "no", and nothing reaches `su`.
 *
 * Root mode, on rooted devices with Magisk: Linux runs as real root in a chroot with
 * private mount and UTS namespaces, nothing trapped (kestrel-run --backend root). Its programs
 * run unconfined as root, in the SELinux domain kestrel_guest that Kestrel's Magisk module adds.
 *
 * Switching converts the system's file ownership (kestrel-run --convert): the trap backend keeps
 * owners in xattrs on files the app owns; root mode needs real owners. The system's own
 * /.kestrel-backend says which it is (and whether a conversion was interrupted: running it again
 * resumes it), so the mode always matches the files. Conversions happen with Linux stopped,
 * through [Maintenance]. Every function works on the system it is given by ID, not only the
 * active one, and finds the desktop user by its uid, not by the name `kestrel`.
 */
object RootMode {
    private const val TAG = "kestrel-root"
    const val MODULE = "/data/adb/modules/kestrel"
    /** The desktop user's uid in the trap backend (kestrel-init's default user). */
    const val DESKTOP_UID = 70000

    private fun marker(paths: Paths, id: String) = try { File(paths.rootfsOf(id), ".kestrel-backend").readText().trim() } catch (_: Exception) { "trap" }

    /** System [id] is in root mode (converted for it). */
    fun enabled(ctx: Context, id: String) = !BuildConfig.PLAY && marker(Paths(ctx), id) == "root"

    /** A conversion of system [id] was interrupted (the app killed, an error): it needs it finished. */
    fun converting(ctx: Context, id: String) = !BuildConfig.PLAY && marker(Paths(ctx), id).startsWith("converting")

    /** The direction of an interrupted conversion of system [id] (true: to root mode). */
    fun pendingToRoot(ctx: Context, id: String) = !BuildConfig.PLAY && marker(Paths(ctx), id) == "converting-to-root"

    /** A `su` binary is there (Magisk); whether the user grants it is asked when switching. */
    fun suPresent() = !BuildConfig.PLAY && listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/debug_ramdisk/su").any { File(it).exists() }

    /** The app's own SELinux context, "u:r:DOMAIN:LEVEL". */
    private fun appContext(): String = try { File("/proc/self/attr/current").readText().trim().trimEnd('\u0000') } catch (_: Exception) { "" }

    /**
     * Runs [script] as root (sh -c); returns its exit code and output. Asks Magisk the first time.
     * [atAppLevel]: in Magisk's domain at the app's MLS level, so files it creates in the app's
     * data keep the app's categories (the app can still use them).
     */
    fun su(script: String, timeoutS: Long = 600, atAppLevel: Boolean = false, onLine: ((String) -> Unit)? = null): Pair<Int, String> {
        val level = appContext().split(":").drop(3).joinToString(":")
        val cmd = if (atAppLevel && level.isNotEmpty()) listOf("su", "-Z", "${RootText.SU_DOMAIN}$level", "-c", script) else listOf("su", "-c", script)
        val p = ProcessBuilder(cmd).redirectErrorStream(true).apply {
            environment()["PATH"] = "/system/bin:/system/xbin:/sbin:/debug_ramdisk"
        }.start()
        p.outputStream.close()
        val out = StringBuilder()
        val reader = Thread {
            p.inputStream.bufferedReader().forEachLine { line ->
                if (out.length < 16000) out.append(line).append('\n')
                onLine?.invoke(line)
            }
        }.apply { start() }
        if (!p.waitFor(timeoutS, TimeUnit.SECONDS)) { p.destroyForcibly(); reader.join(1000); return -1 to "timed out\n$out" }
        reader.join(2000)
        return p.exitValue() to out.toString()
    }

    /** Whether root is granted now (the Magisk prompt appears on the first call). */
    fun granted(): Boolean = !BuildConfig.PLAY && try { su("id -u", 60).let { it.first == 0 && it.second.trim().endsWith("0") } } catch (e: Exception) { false }

    private fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /** Shell test: both of the module's types are in the running policy (the kernel knows their contexts). */
    private const val LOADED = "{ echo -n u:r:kestrel_guest:s0 > /sys/fs/selinux/context && echo -n u:object_r:kestrel_guest_tmpfs:s0 > /sys/fs/selinux/context; } 2>/dev/null"

    /** Shell: loads the module's rules; "already exists" is not a failure, a failed kernel load (ENOMEM) is retried after freeing memory. */
    private const val APPLY = "n=0; while :; do ${RootText.POLICY_TOOL} --live --apply $MODULE/sepolicy.rule && break; n=\$((n+1)); [ \$n -ge 4 ] && exit 1; sync; echo 3 > /proc/sys/vm/drop_caches; echo 1 > /proc/sys/vm/compact_memory; sleep 1; done"

    /** The module's rules for this app's own domain (untrusted_app on current Android). */
    private fun policy(ctx: Context): String {
        val domain = appContext().split(":").getOrNull(2)?.takeIf { it.matches(Regex("[a-z0-9_]+")) } ?: "untrusted_app"
        return ctx.assets.open("${RootText.MODULE_DIR}/sepolicy.rule").bufferedReader().readText().replace("untrusted_app", domain)
    }

    /**
     * Installs the Magisk module with the SELinux rules (kept across reboots) and applies them to
     * the running policy now.
     */
    fun installPolicy(ctx: Context) {
        val dir = File(ctx.filesDir, RootText.MODULE_DIR).apply { mkdirs() }
        ctx.assets.open("${RootText.MODULE_DIR}/module.prop").use { i -> File(dir, "module.prop").outputStream().use { o -> i.copyTo(o) } }
        File(dir, "sepolicy.rule").writeText(policy(ctx))
        // the rules already in the running policy (Magisk loaded the module's at boot, or an earlier switch did) are
        // not loaded again: the second load of a type fails with "already exists", and the kernel's allocation for
        // the new policy ("write failed with 12", ENOMEM) fails on a device short of contiguous memory
        val (code, out) = su(
            "set -e; mkdir -p $MODULE; same=0; cmp -s ${q(dir.path)}/sepolicy.rule $MODULE/sepolicy.rule && same=1; " +
                "cp ${q(dir.path)}/module.prop ${q(dir.path)}/sepolicy.rule $MODULE/; " +
                "chmod 644 $MODULE/module.prop $MODULE/sepolicy.rule; rm -f $MODULE/disable $MODULE/remove; " +
                "if [ \$same = 1 ] && $LOADED; then echo 'rules already loaded'; else $APPLY; fi"
        )
        if (code != 0) throw java.io.IOException("could not install the SELinux rules: ${out.trim().takeLast(300)}")
    }

    /**
     * At a session start: the module's rules into the running policy (Magisk loads them at boot;
     * this covers a module installed since), the module put back if it was removed, and any guest
     * left from an earlier session (its root stage killed) killed.
     */
    fun prepareStart(ctx: Context, paths: Paths, id: String) {
        val (code, _) = su("[ -f $MODULE/sepolicy.rule ] && [ ! -f $MODULE/disable ] && [ ! -f $MODULE/remove ] && { $LOADED || { $APPLY; }; }", 90)
        if (code != 0) try { installPolicy(ctx) } catch (e: Exception) { Log.w(TAG, "SELinux rules: $e") }
        killGuest(paths, paths.rootfsOf(id))
    }

    /** Kills every root mode guest process of the system at [rootfs] (a stop that timed out, before a conversion). */
    fun killGuest(paths: Paths, rootfs: java.io.File) {
        su("${q(paths.launcher.path)} --kill-guest ${q(rootfs.path)}", 30).let { Log.i(TAG, "kill-guest: ${it.second.trim()}") }
    }

    /** Converts the stopped system [id] to [toRoot] mode's ownership (resuming an interrupted one). */
    fun convert(ctx: Context, paths: Paths, id: String, toRoot: Boolean, progress: (String) -> Unit) {
        val uid = android.os.Process.myUid()
        killGuest(paths, paths.rootfsOf(id))
        progress(if (toRoot) "Converting file owners for root mode…" else "Converting file owners back…")
        val (code, out) = su(
            "${q(paths.launcher.path)} --convert ${if (toRoot) "to-root" else "to-app"} ${q(paths.rootfsOf(id).path)} $uid $uid $DESKTOP_UID",
            3600, atAppLevel = true,
        ) { Log.i(TAG, it) }
        Log.i(TAG, "convert: $code ${out.trim().takeLast(500)}")
        if (code != 0) throw java.io.IOException(
            if (code == 4) "files belong to user ids Android uses itself (1000–19999); see the logs" else "conversion failed (${out.trim().takeLast(300)}); switching again resumes it"
        )
    }

    /** Switches the stopped system [id] to root mode or back (from [Maintenance.run]). */
    fun switch(ctx: Context, paths: Paths, id: String, toRoot: Boolean, progress: (String) -> Unit) {
        if (toRoot) { progress("Installing the SELinux rules…"); installPolicy(ctx) }
        convert(ctx, paths, id, toRoot, progress)
        // back in the trap backend: the module goes only when no other system still uses the domain
        if (!toRoot && paths.installed().none { it != id && marker(paths, it).let { m -> m == "root" || m.startsWith("converting") } })
            su("rm -rf $MODULE", 30)
    }

    /**
     * After a restore into system [id]: a backup made in root mode names the desktop user by that
     * device's app uid; its records and account become [DESKTOP_UID] again (the app owns the
     * restored files). The user is the one with uid 70000 or the app's own, else the one
     * `etc/kestrel/desktop-user` names (a restored backup from another device has a uid of that
     * device's app), whatever its name is.
     */
    fun renumberRestored(paths: Paths, id: String) {
        val root = paths.rootfsOf(id)
        val user = Paths.account(root, android.os.Process.myUid()).first
        val line = try { File(root, "etc/passwd").readLines().firstOrNull { it.startsWith("$user:") } } catch (_: Exception) { null } ?: return
        val uid = line.split(":").getOrNull(2)?.toIntOrNull() ?: return
        if (uid == DESKTOP_UID) return
        val p = ProcessBuilder(paths.launcher.path, "--convert", "renumber", root.path, uid.toString(), DESKTOP_UID.toString())
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        Log.i(TAG, "renumber $uid: ${p.waitFor()} ${out.trim().takeLast(300)}")
    }
}
