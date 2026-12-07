package app.kestrel.linux

import app.kestrel.linux.session.AppCatalog.State as CatState
import app.kestrel.linux.ui.DesktopInstall
import app.kestrel.linux.ui.DesktopInstall.Line
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** kestrel-desktopd's status lines: v2 (phase and bytes) and the v1 format of an old guest. */
class DesktopInstallTest {
    private fun p(l: String) = DesktopInstall.parseStatus(l, "plasma")

    @Test fun v2Download() {
        assertEquals(
            Line.Progress("download", 42, 120_000_000, 285_000_000, "Downloading"),
            p("v2 running plasma download 42 120000000 285000000 Downloading"),
        )
    }

    @Test fun v2InstallTextWithSpaces() {
        assertEquals(
            Line.Progress("install", 7, 285_000_000, 285_000_000, "Preparing plasma-desktop (1 of 3)"),
            p("v2 running plasma install 7 285000000 285000000 Preparing plasma-desktop (1 of 3)"),
        )
    }

    @Test fun v2DoneAndFailed() {
        assertEquals(Line.Done, p("v2 done plasma"))
        assertEquals(Line.Failed(5_000, "Cancelled"), p("v2 failed plasma 5000 Cancelled"))
        assertEquals(Line.Failed(0, "apt failed (see the logs)"), p("v2 failed plasma 0"))
    }

    @Test fun v1Lines() {
        assertEquals(Line.Progress("download", 12, 0, 0, "Downloading"), p("running plasma 12 Downloading"))
        assertEquals(Line.Progress("download", 80, 0, 0, "Setting up foo (1:2)"), p("running plasma 80 Setting up foo (1:2)"))
        assertEquals(Line.Done, p("done plasma"))
        assertEquals(Line.Failed(0, "E: Unable to fetch"), p("failed plasma E: Unable to fetch"))
    }

    @Test fun otherInstallsAndNoise() {
        assertNull(p("v2 running gnome download 1 1 2 x"))
        assertNull(p("running gnome 5 x"))
        assertNull(p("v2 idle plasma"))
        assertNull(p("v2 running plasma bogus 1 1 2 x"))
        assertNull(p(""))
    }

    @Test fun percentAndBytesAreClamped() {
        val l = p("v2 running plasma download 250 -5 abc x") as Line.Progress
        assertEquals(100, l.percent)
        assertEquals(0L, l.done)
        assertEquals(0L, l.total)
        assertTrue(DesktopInstall.State.Running("plasma", "download", 0, 0, 0).cancellable)
        assertTrue(!DesktopInstall.State.Running("plasma", "install", 0, 0, 0).cancellable)
    }

    private fun a(l: String) = DesktopInstall.parseAny(l)

    @Test fun appRemoveLineParsesWithItsActivity() {
        val l = DesktopInstall.parseStatus("v2 running app:gimp remove 40 0 0 Removing\tRemoving gimp", "app:gimp") as Line.Progress
        assertEquals("remove", l.phase)
        assertEquals(DesktopInstall.PHASE_REMOVE, l.phase)
        assertEquals(40, l.percent)
        assertEquals("Removing", l.text)
        assertEquals("Removing gimp", l.activity)
        val p = DesktopInstall.parseStatus("v2 running app:gimp#ab12 patch 0 0 0 Applying Kestrel's options", "app:gimp#ab12") as Line.Progress
        assertEquals("patch", p.phase)
        // the token is part of the name: another request's lines are not ours
        assertNull(DesktopInstall.parseStatus("v2 running app:gimp#zz remove 1 0 0 x", "app:gimp#ab12"))
        assertTrue(!DesktopInstall.State.Running("app:gimp", "remove", 0, 0, 0).cancellable)
        assertTrue(DesktopInstall.State.Running("app:gimp", "remove", 0, 0, 0).isApp)
    }

    @Test fun appFailureKeepsItsSentence() {
        val reason = "VLC was not removed: foo would be removed with it."
        assertEquals(Line.Failed(0, reason), DesktopInstall.parseStatus("v2 failed app:vlc 0 $reason", "app:vlc"))
    }

    @Test fun planAnswers() {
        val n = "app:gimp#t1"
        assertEquals(DesktopInstall.RemovePlan.Ok(3), DesktopInstall.parsePlan("$n ok 3\n", n))
        assertEquals(DesktopInstall.RemovePlan.Refused(listOf("foo", "bar")), DesktopInstall.parsePlan("$n refused foo bar", n))
        assertEquals(DesktopInstall.RemovePlan.Unknown, DesktopInstall.parsePlan("$n failed", n))
        // another request's answer, garbage, nothing yet
        assertNull(DesktopInstall.parsePlan("app:gimp#t2 ok 3", n))
        assertNull(DesktopInstall.parsePlan("$n huh", n))
        assertNull(DesktopInstall.parsePlan("", n))
    }

    @Test fun sizeAnswers() {
        val n = "app:gimp#t1"
        assertEquals(412_000_000L, DesktopInstall.parseSize("$n 412000000 900000000", n))
        assertEquals(-1L, DesktopInstall.parseSize("$n failed", n))
        assertNull(DesktopInstall.parseSize("app:gimp#t2 5 6", n))
    }

    @Test fun parseAnyOfAnyTarget() {
        assertEquals("app:gimp#ab" to Line.Progress("download", 5, 10, 200, "Downloading", "Get:1 x"),
            a("v2 running app:gimp#ab download 5 10 200 Downloading\tGet:1 x"))
        assertEquals("app:gimp" to Line.Done, a("v2 done app:gimp"))
        assertEquals("app:gimp#ab" to Line.Failed(0, "Not enough space."), a("v2 failed app:gimp#ab 0 Not enough space."))
        assertEquals("plasma:full" to Line.Progress("install", 7, 1, 1, "Installing"), a("v2 running plasma:full install 7 1 1 Installing"))
        assertEquals("plasma" to Line.Done, a("v2 done plasma"))
        assertEquals("plasma" to Line.Failed(5, "Cancelled"), a("v2 failed plasma 5 Cancelled"))
        assertEquals("plasma" to Line.Progress("download", 12, 0, 0, "Downloading"), a("running plasma 12 Downloading"))
        assertNull(a("v2 state app:gimp installed"))
        assertNull(a("v2 idle plasma"))
        assertNull(a(""))
        assertNull(a("v2"))
    }

    @Test fun operationsStartInTheirOwnPhaseAndOnlyInstallCancels() {
        // a removal or patch is never a download: not cancellable
        assertTrue(!DesktopInstall.State.Running("app:gimp", DesktopInstall.PHASE_REMOVE, 0, 0, 0, op = "remove").cancellable)
        assertTrue(!DesktopInstall.State.Running("app:gimp", DesktopInstall.PHASE_PATCH, 0, 0, 0, op = "patch").cancellable)
        assertTrue(DesktopInstall.State.Running("app:gimp", DesktopInstall.PHASE_DOWNLOAD, 0, 0, 0, op = "install").cancellable)
    }

    @Test fun endOfAnOperationFromTheFiles() {
        val S = CatState.entries.associateBy { it.name }
        assertTrue(DesktopInstall.opHolds("install", S.getValue("INSTALLED")))
        assertTrue(DesktopInstall.opHolds("install", S.getValue("NEEDS_PATCH")))
        assertTrue(!DesktopInstall.opHolds("install", S.getValue("NOT_INSTALLED")))
        assertTrue(DesktopInstall.opHolds("remove", S.getValue("NOT_INSTALLED")))
        assertTrue(!DesktopInstall.opHolds("remove", S.getValue("INSTALLED")))
        assertTrue(DesktopInstall.opHolds("patch", S.getValue("INSTALLED")))
        assertTrue(!DesktopInstall.opHolds("patch", S.getValue("NEEDS_PATCH")))
    }

    @Test fun waitersEndWhenTheSerialReachesOrPassesTheirs() {
        assertTrue(!DesktopInstall.finishedFor(0, 3))
        assertTrue(!DesktopInstall.finishedFor(2, 3))
        assertTrue(DesktopInstall.finishedFor(3, 3))
        // an adopted operation took the next serial before the waiter looked
        assertTrue(DesktopInstall.finishedFor(4, 3))
    }

    @Test fun lineOfAnotherNameIsRecognisedAfterOwnLines() {
        // the follower's rule: a parsed line whose name differs from its own is "someone else's"
        val (name, l) = DesktopInstall.parseAny("v2 running app:vlc#t2 download 1 1 9 Downloading")!!
        assertTrue(name != "app:gimp#t1")
        assertTrue(l is Line.Progress)
        assertNull(DesktopInstall.parseStatus("v2 running app:vlc#t2 download 1 1 9 Downloading", "app:gimp#t1"))
    }

    // --- several apps

    @Test fun multiNames() {
        val n = "multi:gimp,vlc#t1"
        assertEquals(listOf("gimp", "vlc"), DesktopInstall.multiIds(n))
        assertEquals(emptyList<String>(), DesktopInstall.multiIds("app:gimp#t1"))
        assertEquals("2 apps", DesktopInstall.displayName("multi:gimp,vlc"))
        assertEquals("3 apps", DesktopInstall.displayName(n.replace("vlc", "vlc,krita")))
        assertEquals("app:gimp".let { DesktopInstall.displayName(it) }, app.kestrel.linux.session.AppCatalog.nameOf("gimp"))
        val r = DesktopInstall.State.Running("multi:gimp,vlc", "download", 0, 0, 0)
        assertTrue(r.isMulti && r.isApp)
        assertEquals(listOf("gimp", "vlc"), r.ids)
        assertTrue(!DesktopInstall.State.Running("app:gimp", "download", 0, 0, 0).isMulti)
        assertEquals(emptyList<String>(), DesktopInstall.State.Running("plasma", "download", 0, 0, 0).ids)
        assertTrue(DesktopInstall.State.Failed("multi:a,b", "x").isApp)
        assertEquals("2 apps are being installed", app.kestrel.linux.ui.settings.DesktopNames.being(r))
        assertEquals("2 apps", app.kestrel.linux.ui.settings.DesktopNames.of("multi:gimp,vlc"))
    }

    @Test fun multiStatusLinesParse() {
        val n = "multi:gimp,vlc#t1"
        assertEquals(Line.Progress("download", 10, 1, 10, "Downloading (1 s)", "Get:1 x"),
            DesktopInstall.parseStatus("v2 running $n download 10 1 10 Downloading (1 s)\tGet:1 x", n))
        assertEquals(Line.Done, DesktopInstall.parseStatus("v2 done $n", n))
        assertEquals(Line.Failed(5, "Cancelled"), DesktopInstall.parseStatus("v2 failed $n 5 Cancelled", n))
        assertNull(DesktopInstall.parseStatus("v2 done multi:gimp,vlc#t2", n))
        assertEquals(n to Line.Done, DesktopInstall.parseAny("v2 done $n"))
        assertEquals(n to Line.Progress("install", 1, 2, 2, "Installing"), DesktopInstall.parseAny("v2 running $n install 1 2 2 Installing"))
    }

    @Test fun recordParses() {
        val r = DesktopInstall.parseRecord("""
            v2 multi t1 done single
            app gimp installed
            app vlc failed A package could not be found.
            app krita none
            app audacity waiting
        """.trimIndent())!!
        assertEquals("t1", r.token)
        assertEquals("done", r.state)
        assertEquals("single", r.mode)
        assertEquals(listOf("gimp", "vlc", "krita", "audacity"), r.apps.map { it.id })
        assertEquals(DesktopInstall.RecordApp("vlc", "failed", "A package could not be found."), r.apps[1])
        assertEquals("", r.all)
        val f = DesktopInstall.parseRecord("v2 multi t2 failed combined\napp gimp none\nall Not enough space: these 2 apps need about 900 MB and 1 MB is free.\n")!!
        assertEquals("failed", f.state)
        assertEquals("Not enough space: these 2 apps need about 900 MB and 1 MB is free.", f.all)
        assertEquals("none", f.apps.single().status)
    }

    @Test fun recordMalformedIsNull() {
        for (bad in listOf(
            "", "v2 multi t1", "v2 multi t1 done", "v2 multi t1 sleeping combined", "v2 multi t1 done sideways",
            "v2 multi t1 running combined\napp gimp exploded", "v2 multi t1 running combined\napp ../x installed",
            "v2 multi t1 running combined\nstray line", "v2 multi t1 running combined\napp gimp installed\napp gimp failed x",
            "v3 multi t1 done combined", "app gimp installed",
        )) assertNull(bad, DesktopInstall.parseRecord(bad))
    }

    @Test fun recordOfAnotherTokenIsRecognisable() {
        val r = DesktopInstall.parseRecord("v2 multi other done combined\napp gimp installed")!!
        assertTrue(r.token != "t1")
    }

    @Test fun recordMapsToFailuresAndMessage() {
        val done = DesktopInstall.parseRecord("v2 multi t1 done single\napp gimp installed\napp vlc failed A package could not be found.\napp krita failed The install did not finish.")!!
        val m = DesktopInstall.mapRecord(done, "sys-a")
        assertEquals(setOf("sys-a/vlc", "sys-a/krita"), m.failures.keys)
        assertEquals("A package could not be found.", m.failures.getValue("sys-a/vlc").reason)
        assertEquals("app:vlc", m.failures.getValue("sys-a/vlc").desktop)
        assertNull(m.message)
        val failed = DesktopInstall.parseRecord("v2 multi t2 failed combined\napp gimp installed\napp vlc none\napp krita none\nall No internet connection: the download stopped at 3 MB.")!!
        val f = DesktopInstall.mapRecord(failed, "sys-a")
        assertTrue(f.failures.isEmpty())
        assertEquals(DesktopInstall.MultiMessage("t2", "No internet connection: the download stopped at 3 MB.", listOf("vlc", "krita")), f.message)
        // a cancel leaves no message
        val c = DesktopInstall.parseRecord("v2 multi t3 cancelled combined\napp gimp none\napp vlc none")!!
        assertNull(DesktopInstall.mapRecord(c, "sys-a").message)
        // a cancelled record still names the apps that failed on their own
        val cf = DesktopInstall.parseRecord("v2 multi t4 cancelled single\napp gimp installed\napp vlc failed A package could not be found.\napp krita none")!!
        assertEquals(setOf("sys-a/vlc"), DesktopInstall.mapRecord(cf, "sys-a").failures.keys)
        assertNull(DesktopInstall.mapRecord(cf, "sys-a").message)
        // nothing is ever kept under a multi key
        assertTrue(f.failures.keys.none { it.contains("multi:") })
    }

    @Test fun androidSideFailureBecomesTheMessage() {
        val installed = setOf("gimp")
        val m = DesktopInstall.failureMessage("t4", "Linux's installer did not answer.", listOf("gimp", "vlc", "krita")) { it in installed }!!
        assertEquals(DesktopInstall.MultiMessage("t4", "Linux's installer did not answer.", listOf("vlc", "krita")), m)
        // the installer's refusal is just as much a message
        assertEquals("The apps could not be installed together: the request was not understood.",
            DesktopInstall.failureMessage("t5", "The apps could not be installed together: the request was not understood.", listOf("a", "b")) { false }!!.sentence)
        // a cancel the installer reports is none
        assertTrue(DesktopInstall.isCancelEnd(false, DesktopInstall.State.Failed("app:kdenlive", "Cancelled", 0, "s", "app:kdenlive")))
        assertTrue(DesktopInstall.isCancelEnd(true, DesktopInstall.State.Failed("app:kdenlive", "x", 0, "s", "app:kdenlive")))
        assertFalse(DesktopInstall.isCancelEnd(false, DesktopInstall.State.Failed("app:kdenlive", "apt failed", 0, "s", "app:kdenlive")))
        assertNull(DesktopInstall.failureMessage("t6", "Cancelled", listOf("a", "b")) { false })
    }

    @Test fun aDismissedTokenNeverShowsItsMessageAgain() {
        val m = DesktopInstall.MultiMessage("t2", "x", listOf("vlc"))
        assertTrue(DesktopInstall.showable(m, null))
        assertTrue(DesktopInstall.showable(m, "t1"))
        assertTrue(!DesktopInstall.showable(m, "t2"))
    }

    @Test fun busyLineAgrees() {
        assertEquals("GIMP is being installed", DesktopInstall.beingInstalled("GIMP"))
        assertEquals("2 apps are being installed", DesktopInstall.beingInstalled("2 apps"))
    }

    @Test fun sizeAnswersHaveAnApproxField() {
        val n = "multi:gimp,google-chrome#s1"
        assertEquals(DesktopInstall.SizeLine(412_000_000, 900_000_000, 105_000_000), DesktopInstall.parseSizeLine("$n 412000000 900000000 105000000", n))
        assertEquals(DesktopInstall.SizeLine(5, 6, 0), DesktopInstall.parseSizeLine("$n 5 6", n))
        assertEquals(DesktopInstall.SizeLine(-1, -1, 0), DesktopInstall.parseSizeLine("$n failed", n))
        assertNull(DesktopInstall.parseSizeLine("multi:gimp#s2 5 6 0", n))
        // the first field alone, as before
        assertEquals(412_000_000L, DesktopInstall.parseSize("$n 412000000 900000000 105000000", n))
        assertEquals(-1L, DesktopInstall.parseSize("$n failed", n))
    }

    @Test fun aptGetLineLosesUrlAndSuite() {
        assertEquals("Get:41 libreoffice-core arm64 4:25.2-1 [30.1 MB]",
            DesktopInstall.cleanActivity("Get:41 http://deb.debian.org/debian trixie/main arm64 libreoffice-core arm64 4:25.2-1 [30.1 MB]"))
        assertEquals("Unpacking libfoo (1.0) ...", DesktopInstall.cleanActivity("Unpacking libfoo (1.0) ..."))
    }

    @Test fun freshRunningLineIsWhatObserveAndTheCatalogShare() {
        val line = "v2 running app:vlc#t1 download 3 1 2 Downloading\n"
        assertEquals("app:vlc#t1", DesktopInstall.runningLineOf(line, 1_000, 1_000 + 14_000)?.first)
        assertNull("older than 15 s", DesktopInstall.runningLineOf(line, 1_000, 1_000 + 16_000))
        assertNull("done is not running", DesktopInstall.runningLineOf("v2 done app:vlc#t1\n", 1_000, 1_001))
        assertNull("empty", DesktopInstall.runningLineOf("", 1_000, 1_001))
    }

    // ---- bundle entries: the open Windows programs, the buttons, the question

    @Test fun windowsOpenLine() {
        assertEquals(0, DesktopInstall.parseWindowsOpen("v2 state windows#ab12 0", "ab12"))
        assertEquals(3, DesktopInstall.parseWindowsOpen("v2 state windows#ab12 3\n", "ab12"))
        // only the answer to this request: another token's, or the untokened line of an older installer, is not it
        assertNull(DesktopInstall.parseWindowsOpen("v2 state windows#zz99 3", "ab12"))
        assertNull(DesktopInstall.parseWindowsOpen("v2 state windows 3", "ab12"))
        assertNull(DesktopInstall.parseWindowsOpen("v2 state windows#ab12", "ab12"))
        assertNull(DesktopInstall.parseWindowsOpen("v2 state windows#ab12 -1", "ab12"))
        assertNull(DesktopInstall.parseWindowsOpen("v2 state windows#ab12 x", "ab12"))
        assertNull(DesktopInstall.parseWindowsOpen("v2 state windows#ab12 1 2", "ab12"))
        assertNull(DesktopInstall.parseWindowsOpen("v2 state app:gimp#ab12 installed", "ab12"))
        assertNull(DesktopInstall.parseWindowsOpen("v2 running app:windows-apps download 1 1 2 x", "ab12"))
        assertNull(DesktopInstall.parseWindowsOpen("", "ab12"))
        // the line is no status of any request
        assertNull(DesktopInstall.parseAny("v2 state windows#ab12 2"))
    }

    @Test fun downloadPartDoesNotBreak() {
        val p = DesktopInstall.downloadPart("90 MB")
        assertEquals(" \u00b7\u00a090\u00a0MB\u00a0download", p)
        // the only place a line may break is before the dot
        assertEquals(1, p.count { it == ' ' })
        assertEquals(" \u00b7\u00a01.2\u00a0GB\u00a0download", DesktopInstall.downloadPart("1.2\u00a0GB"))
    }

    @Test fun selectReasonPerState() {
        assertEquals("Installed", DesktopInstall.selectReason(CatState.INSTALLED, "Debian"))
        assertEquals("Update separately", DesktopInstall.selectReason(CatState.UPDATE, "Debian"))
        assertEquals("Patch separately", DesktopInstall.selectReason(CatState.NEEDS_PATCH, "Debian"))
        assertEquals("Not on Arch Linux", DesktopInstall.selectReason(CatState.NOT_AVAILABLE, "Arch Linux"))
        assertEquals("", DesktopInstall.selectReason(CatState.NOT_INSTALLED, "Debian"))
        // a bundle is installed on its own
        assertEquals("Install separately", DesktopInstall.selectReason(CatState.NOT_INSTALLED, "Debian", bundle = true))
        assertEquals("Installed", DesktopInstall.selectReason(CatState.INSTALLED, "Debian", bundle = true))
    }

    @Test fun bundleButtonsPerState() {
        val s = CatState.values().associateWith { DesktopInstall.bundleButtons(it, true) }
        assertEquals(listOf("Update", "Open", "Remove"), s[CatState.UPDATE])
        assertEquals(listOf("Open", "Remove"), s[CatState.INSTALLED])
        assertEquals(emptyList<String>(), s[CatState.NOT_INSTALLED])
        assertEquals(emptyList<String>(), s[CatState.NOT_AVAILABLE])
        assertEquals(emptyList<String>(), s[CatState.NEEDS_PATCH])
        // no Open while the system is stopped (or its installer predates bundles)
        assertEquals(listOf("Update", "Remove"), DesktopInstall.bundleButtons(CatState.UPDATE, false))
        assertEquals(listOf("Remove"), DesktopInstall.bundleButtons(CatState.INSTALLED, false))
    }

    @Test fun updateCountsAsInstalled() {
        val st = CatState.values().filter { DesktopInstall.isInstalled(it) }.toSet()
        assertEquals(setOf(CatState.INSTALLED, CatState.NEEDS_PATCH, CatState.UPDATE), st)
        assertFalse(DesktopInstall.isInstalled(null))
        // an install that leaves a newer bundle listed did not hold; a removal of an updatable one did not either
        assertFalse(DesktopInstall.opHolds("install", CatState.UPDATE))
        assertFalse(DesktopInstall.opHolds("remove", CatState.UPDATE))
    }

    @Test fun windowsQuestionTexts() {
        assertEquals("1 Windows program is open. Stop it and continue?", DesktopInstall.windowsQuestion(1))
        assertEquals("2 Windows programs are open. Stop them and continue?", DesktopInstall.windowsQuestion(2))
        assertEquals("12 Windows programs are open. Stop them and continue?", DesktopInstall.windowsQuestion(12))
        // no answer from the installer: the count is not known, so the question still comes
        assertEquals("Windows programs may be open. Stop them and continue?", DesktopInstall.windowsQuestion(null))
    }
}
