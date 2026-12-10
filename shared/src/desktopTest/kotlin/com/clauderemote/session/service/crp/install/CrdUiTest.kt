package com.clauderemote.session.service.crp.install

import com.clauderemote.session.service.crp.install.CrdInstallService.ServerState
import com.clauderemote.session.service.crp.install.CrdInstaller.Mode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** D6 / KH-9 / 2G: what the crd section offers; the switch depends on the daemon, never on the pin. */
class CrdUiTest {
    private val sha = "cd".repeat(32)
    private val url = "https://github.com/lucashanak/claude-remote/releases/download/v1.0.600/crd-linux-amd64"
    private val pin = CrdRelease.of("1.3.0", sha, url)
    private val noPin = CrdRelease.of("", "", "")

    /** A report read in opening number [OPENED] of Settings, i.e. in this one. */
    private fun running(v: String?, active: Boolean?) =
        ServerState(report = CrdReport(CrdVersion.parse(v), active, 0, if (v != null) "claude-remote-crd.service" else null), checkedInOpening = OPENED)

    private fun model(st: ServerState, p: CrdRelease, toggleOn: Boolean) = CrdUi.model(st, p, toggleOn, opening = OPENED)

    @Test fun switchUsableWhenInstalledAndActiveEvenWithoutAPin() {
        val st = running("1.2.0", true)
        assertTrue(model(st, noPin, toggleOn = false).toggleEnabled, "KH-9: no pin, daemon installed and active")
        assertTrue(model(st, pin, toggleOn = false).toggleEnabled)
    }

    @Test fun switchCannotBeTurnedOnWithoutAnActiveDaemonWhateverThePin() {
        for (p in listOf(pin, noPin)) {
            assertFalse(model(ServerState(), p, toggleOn = false).toggleEnabled, "status unknown")
            assertFalse(model(running(null, false), p, toggleOn = false).toggleEnabled, "not installed")
            assertFalse(model(running("1.2.0", false), p, toggleOn = false).toggleEnabled, "installed, not active")
            assertFalse(model(running("1.2.0", null), p, toggleOn = false).toggleEnabled, "active unknown")
        }
    }

    @Test fun aSwitchThatIsOnCanAlwaysBeTurnedOff() {
        assertTrue(model(ServerState(), noPin, toggleOn = true).toggleEnabled)
        assertTrue(model(running("1.2.0", false), noPin, toggleOn = true).toggleEnabled)
    }

    @Test fun pinGatesInstallUpdateAndRollback() {
        val notInstalled = running(null, false)
        assertTrue(model(notInstalled, pin, false).canInstall)
        assertFalse(model(notInstalled, noPin, false).canInstall)
        assertFalse(model(notInstalled, pin, false).canUpdate)
        assertFalse(model(notInstalled, pin, false).canRollback)

        val older = running("1.2.0", true)
        val m = model(older, pin, false)
        assertFalse(m.canInstall)
        assertTrue(m.canUpdate)
        assertTrue(m.canRollback)
        val mNoPin = model(older, noPin, false)
        assertFalse(mNoPin.canInstall || mNoPin.canUpdate || mNoPin.canRollback)
        assertTrue(mNoPin.canCheck)
    }

    @Test fun updateOnlyForANewerPin() {
        assertFalse(model(running("1.3.0", true), pin, false).canUpdate, "same version")
        assertFalse(model(running("1.4.0", true), pin, false).canUpdate, "newer runs")
        assertTrue(model(running("1.2.9", true), pin, false).canUpdate)
    }

    @Test fun installNeedsAKnownStatus() {
        assertFalse(model(ServerState(), pin, false).canInstall, "before the first status nothing but 'Check status'")
        assertTrue(model(ServerState(), pin, false).canCheck)
    }

    @Test fun nothingIsOfferedWhileARunGoesOn() {
        for (mode in Mode.entries) {
            val m = model(running("1.2.0", true).copy(running = mode), pin, false)
            assertFalse(m.canCheck || m.canInstall || m.canUpdate || m.canRollback, "$mode")
            assertTrue(m.status.endsWith("…"), m.status)
        }
    }

    @Test fun lockedSaysAStatusFollowsOnlyAfterAnAction() {
        val lockedResult = CrdResult.Finished(CrdOutcome.Failed(CrdFailure.Locked), null)
        assertTrue(CrdUi.resultText(ServerState(lastAction = Mode.INSTALL, lastResult = lockedResult))!!.contains("checked once by itself"))
        val st = CrdUi.resultText(ServerState(lastAction = Mode.STATUS, lastResult = lockedResult))!!
        assertTrue(st.startsWith("An install is running right now"), st)
        assertFalse(st.contains("by itself"), "after a status nothing follows by itself: $st")
    }

    @Test fun lastRunInWords() {
        assertNull(CrdUi.lastRunText(null))
        assertEquals("Last change on the server: failed (sha)", CrdUi.lastRunText(CrdLastRun(CrdOutcome.Failed(CrdFailure.Other("sha")), 100L)))
        assertEquals("Last change on the server: install, 5 min ago", CrdUi.lastRunText(CrdLastRun(CrdOutcome.Installed, 1000L), nowEpochS = 1300L))
        assertEquals("Last change on the server: install, just now", CrdUi.lastRunText(CrdLastRun(CrdOutcome.Installed, 1000L), nowEpochS = 1030L))
        assertEquals("Last change on the server: install, 3 h ago", CrdUi.lastRunText(CrdLastRun(CrdOutcome.Installed, 0L), nowEpochS = 3 * 3600L + 5))
        // a server clock ahead of this device: no age rather than a negative one
        assertEquals("Last change on the server: install", CrdUi.lastRunText(CrdLastRun(CrdOutcome.Installed, 2000L), nowEpochS = 1000L))
        val m = model(running("1.2.0", true).copy(lastRun = CrdLastRun(CrdOutcome.RolledBack("restarts"), null)), pin, false)
        assertEquals("Last change on the server: the new version did not start (the daemon restarted, restarts), the previous one is back", m.lastRun)
    }

    @Test fun textsSayWhatHappened() {
        assertEquals("crd 1.2.0: running, restarts: 0", CrdUi.statusText(running("1.2.0", true)))
        assertEquals("crd 1.2.0: not running, restarts: 0", CrdUi.statusText(running("1.2.0", false)))
        val locked = ServerState(lastAction = Mode.INSTALL, lastResult = CrdResult.Finished(CrdOutcome.Failed(CrdFailure.Locked), null))
        assertTrue(CrdUi.resultText(locked)!!.startsWith("An install is already running (another device)"))
        val unknown = ServerState(lastAction = Mode.UPGRADE, lastResult = CrdResult.Unknown("timeout"))
        assertTrue(CrdUi.resultText(unknown)!!.contains("not run again"))
        assertNotNull(CrdUi.resultText(ServerState(lastAction = Mode.INSTALL, lastResult = CrdResult.NotSent("no-route"))))
        // a plain successful status says nothing beyond the status line
        assertNull(CrdUi.resultText(ServerState(lastAction = Mode.STATUS, lastResult = CrdResult.Finished(CrdOutcome.Ok, null))))
        // remove answers CRD_OK: it stopped crd, it did not find it "already running"
        assertEquals("crd stopped.", CrdUi.resultText(ServerState(lastAction = Mode.REMOVE, lastResult = CrdResult.Finished(CrdOutcome.Ok, null))))
        assertEquals("No change: crd already runs this version.", CrdUi.resultText(ServerState(lastAction = Mode.INSTALL, lastResult = CrdResult.Finished(CrdOutcome.Ok, null))))
    }

    /** RA-8 / I5: only a report of THIS opening of Settings lets the switch be turned on; off is always possible. */
    @Test fun aReportOlderThanThisOpeningCannotTurnTheSwitchOn() {
        val st = running("1.2.0", true) // checked in opening OPENED
        assertTrue(CrdUi.model(st, pin, false, opening = OPENED).toggleEnabled, "checked at the opening")
        assertTrue(CrdUi.model(st.copy(checkedInOpening = OPENED + 1), pin, false, opening = OPENED).toggleEnabled, "checked after it")
        assertFalse(CrdUi.model(st, pin, false, opening = OPENED + 1).toggleEnabled, "checked before this opening")
        assertFalse(CrdUi.model(st, pin, false, opening = null).toggleEnabled, "opening not known yet")
        assertFalse(CrdUi.model(st.copy(checkedInOpening = null), pin, false, opening = OPENED).toggleEnabled, "never checked")
        assertTrue(CrdUi.model(st, pin, true, opening = OPENED + 1).toggleEnabled, "a switch that is on can be turned off")
        // the status line says the report is old
        assertTrue(CrdUi.statusText(st, opening = OPENED + 1).endsWith("(checked earlier, not at this opening)"))
        assertEquals("crd 1.2.0: running, restarts: 0", CrdUi.statusText(st, opening = OPENED))
        assertEquals("Status unknown", CrdUi.statusText(ServerState(), opening = OPENED))
    }

    @Test fun everyKnownTokenValueHasItsOwnText() {
        for (why in CrdFailure.KNOWN) {
            val t = CrdUi.failureText(CrdFailure.of(why), Mode.INSTALL)
            assertTrue(t != "Failed: $why.", "$why has a text of its own: $t")
        }
        assertEquals("Failed: something-new.", CrdUi.failureText(CrdFailure.of("something-new"), Mode.INSTALL))
        val noPrev = CrdUi.resultText(ServerState(lastAction = Mode.ROLLBACK, lastResult = CrdResult.Finished(CrdOutcome.Failed(CrdFailure.of("no-prev")), null)))!!
        assertTrue(noPrev.contains("no previous version"), noPrev)
        for (why in CrdInstaller.ROLLED_BACK_KNOWN) assertTrue(CrdUi.rolledBackWhy(why) != why && CrdUi.rolledBackWhy(why).endsWith(why), why)
        for (how in CrdInstaller.RECOVERED_KNOWN) assertTrue(CrdUi.recoveredText(listOf(how)).contains("($how)"), how)
        assertEquals("", CrdUi.recoveredText(emptyList()))
        for (kind in CrdInstaller.PENDING_KNOWN) assertTrue(CrdUi.pendingText(kind)!!.contains(kind), kind)
        assertNull(CrdUi.pendingText(null))
    }

    @Test fun pendingAndRecoveredAreShown() {
        val st = running("1.2.0", true).copy(pending = "gen")
        assertEquals(
            "An unfinished change is left on the server (new unit generation, gen); the next install, update or rollback completes it.",
            model(st, pin, false).pending,
        )
        assertNull(model(running("1.2.0", true), pin, false).pending)
        val upgraded = ServerState(lastAction = Mode.UPGRADE, lastResult = CrdResult.Finished(CrdOutcome.Upgraded, null, recovered = listOf("rolled-back")))
        assertEquals("An earlier cut-off change was first rolled back (rolled-back). crd updated.", CrdUi.resultText(upgraded))
    }

    private companion object {
        const val OPENED = 7L
    }
}
