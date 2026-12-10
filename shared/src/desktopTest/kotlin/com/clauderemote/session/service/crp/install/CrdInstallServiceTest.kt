package com.clauderemote.session.service.crp.install

import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import com.clauderemote.session.service.StdinScript
import com.clauderemote.session.service.crp.install.CrdInstaller.Mode
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * D2 / KH-8: the installer per server never repeats itself. An action runs once; only an unknown or `locked` answer is
 * followed by exactly ONE status, and a status is followed by nothing. One run per server at a time. The exec is the
 * short [StdinScript.EXEC] (under 4 KB, the script on stdin) with the action's or the status's budget.
 */
class CrdInstallServiceTest {
    private val sha = "ef".repeat(32)
    private val url = "https://github.com/lucashanak/claude-remote/releases/download/v1.0.600/crd-linux-amd64"
    private val pin = CrdRelease.of("1.3.0", sha, url)
    private val body = "# the installer body\necho tokens\n"

    private class Call(val serverId: String, val cmd: String, val stdin: String, val totalMs: Long) {
        val mode: String get() = Regex("CRD_MODE='([a-z]+)'").find(stdin)!!.groupValues[1]
    }

    /** Answers by mode; [gate] holds a call open until completed. */
    private class FakeExec(val answer: (Call) -> ExecResult?) : CrdInstallService.CrdExec {
        val calls = mutableListOf<Call>()
        var gate: CompletableDeferred<Unit>? = null
        override suspend fun run(serverId: String, cmd: String, stdin: ByteArray, totalMs: Long): ExecResult? {
            val c = Call(serverId, cmd, String(stdin, Charsets.UTF_8), totalMs)
            calls += c
            gate?.await()
            return answer(c)
        }
    }

    private fun ok(tokens: String, status: Int = 0) = ExecResult(tokens + "\nCRD_END\n\n" + StdinScript.MARK + status + "\n", status)
    private val statusInstalled = "CRD_OK\nCRD_VERSION=1.2.0\nCRD_ACTIVE=1\nCRD_RESTARTS=2\nCRD_UNIT=claude-remote-crd.service"
    private val statusNone = "CRD_OK\nCRD_VERSION=\nCRD_ACTIVE=0\nCRD_RESTARTS=0\nCRD_UNIT="

    private fun TestScope.service(exec: FakeExec, p: CrdRelease = pin, script: String? = body) =
        CrdInstallService(exec, scope = this, pin = { p }, script = { script })

    @Test fun anActionRunsOnceWithTheShortExecAndTheScriptOnStdin() = runTest {
        val exec = FakeExec { c -> if (c.mode == "install") ok("CRD_INSTALLED\nCRD_VERSION=1.3.0\nCRD_ACTIVE=1\nCRD_RESTARTS=0") else ok(statusNone) }
        val s = service(exec)
        assertTrue(s.refreshOnOpen("srv")); advanceUntilIdle()
        assertTrue(s.request("srv", Mode.INSTALL)); advanceUntilIdle()
        assertEquals(listOf("status", "install"), exec.calls.map { it.mode })
        for (c in exec.calls) {
            assertEquals(StdinScript.EXEC, c.cmd)
            assertTrue(c.cmd.toByteArray().size < 4096, "exec argument under 4 KB (ExecArgumentSizeTest rule)")
            assertTrue(c.stdin.endsWith(body + "\n" + StdinScript.END + "\n"))
        }
        assertTrue(exec.calls[1].stdin.startsWith("CRD_MODE='install' CRD_VER='1.3.0' CRD_SHA='$sha' CRD_SRC='$url'\n"))
        assertEquals(CrdInstaller.STATUS_TOTAL_MS, exec.calls[0].totalMs)
        assertEquals(CrdInstaller.ACTION_TOTAL_MS, exec.calls[1].totalMs)
        val st = s.state("srv")
        assertEquals(CrdVersion(1, 3, 0), st.report!!.version)
        assertTrue(st.installed && st.active)
        assertEquals(Mode.INSTALL, st.lastAction)
        assertNull(st.running)
        assertEquals(0L, st.checkedInOpening, "read before any opening of Settings")
    }

    @Test fun aFailedActionIsNeverRepeatedNorFollowedByAnything() = runTest {
        val exec = FakeExec { ok("CRD_FAILED sha", 1) }
        val s = service(exec)
        assertTrue(s.request("srv", Mode.INSTALL)); advanceUntilIdle()
        assertEquals(listOf("install"), exec.calls.map { it.mode })
        assertEquals(CrdOutcome.Failed(CrdFailure.Other("sha")), (s.state("srv").lastResult as CrdResult.Finished).outcome)
        assertNull(s.state("srv").followUp)
    }

    @Test fun anUnknownActionGetsExactlyOneStatusAndNoNewInstall() = runTest {
        val exec = FakeExec { c -> if (c.mode == "install") ExecResult("CRD_INSTALLED\n", 0) /* no markers */ else ok(statusInstalled) }
        val s = service(exec)
        assertTrue(s.request("srv", Mode.INSTALL)); advanceUntilIdle()
        assertEquals(listOf("install", "status"), exec.calls.map { it.mode })
        val st = s.state("srv")
        assertIs<CrdResult.Unknown>(st.lastResult)
        assertEquals(Mode.INSTALL, st.lastAction)
        assertIs<CrdResult.Finished>(st.followUp)
        assertEquals(CrdVersion(1, 2, 0), st.report!!.version)
    }

    @Test fun theStatusAfterAnUnknownActionTellsWhatTheServerKeptInInstallLast() = runTest {
        val exec = FakeExec { c ->
            if (c.mode == "upgrade") throw ExecUnavailable(ExecUnavailableReason.TIMEOUT)
            else ok("$statusInstalled\nCRD_LAST CRD_AT=100\nCRD_LAST CRD_ROLLED_BACK restarts\nCRD_LAST CRD_END")
        }
        val s = service(exec)
        assertTrue(s.request("srv", Mode.STATUS)); advanceUntilIdle()
        assertEquals(CrdLastRun(CrdOutcome.RolledBack("restarts"), 100L), s.state("srv").lastRun)
        assertTrue(s.request("srv", Mode.UPGRADE)); advanceUntilIdle()
        assertEquals(listOf("status", "upgrade", "status"), exec.calls.map { it.mode })
        assertIs<CrdResult.Unknown>(s.state("srv").lastResult)
        assertEquals(CrdLastRun(CrdOutcome.RolledBack("restarts"), 100L), s.state("srv").lastRun)
    }

    @Test fun lastRunFollowsOnlyFinishedStatuses() = runTest {
        var answer = "$statusInstalled\nCRD_LAST CRD_AT=7\nCRD_LAST CRD_INSTALLED\nCRD_LAST CRD_END"
        val exec = FakeExec { c ->
            when (c.mode) {
                "status" -> ok(answer)
                "rollback" -> ok("CRD_UPGRADED\nCRD_VERSION=1.1.0\nCRD_ACTIVE=1\nCRD_RESTARTS=0") // finished, with a report
                else -> ok("CRD_FAILED sha", 1)
            }
        }
        val s = service(exec)
        assertTrue(s.request("srv", Mode.STATUS)); advanceUntilIdle()
        assertEquals(CrdLastRun(CrdOutcome.Installed, 7L), s.state("srv").lastRun)
        // an action's own answer has no install.last: the known last run stays
        assertTrue(s.request("srv", Mode.INSTALL)); advanceUntilIdle()
        assertEquals(CrdLastRun(CrdOutcome.Installed, 7L), s.state("srv").lastRun)
        // ... also when the action finished with a report (it replaces the report, not what install.last said)
        assertTrue(s.request("srv", Mode.ROLLBACK)); advanceUntilIdle()
        assertEquals(CrdVersion(1, 1, 0), s.state("srv").report!!.version)
        assertEquals(CrdLastRun(CrdOutcome.Installed, 7L), s.state("srv").lastRun)
        // a status refused by the lock printed no report: nothing learned, the last run stays
        answer = "CRD_FAILED locked"
        assertTrue(s.request("srv", Mode.STATUS)); advanceUntilIdle()
        assertEquals(CrdLastRun(CrdOutcome.Installed, 7L), s.state("srv").lastRun)
        // a finished status without install.last: there is none
        answer = statusInstalled
        assertTrue(s.request("srv", Mode.STATUS)); advanceUntilIdle()
        assertNull(s.state("srv").lastRun)
    }

    @Test fun anUnknownFollowUpStatusEndsIt() = runTest {
        val exec = FakeExec { ExecResult("cut", 0) } // every answer unknown
        val s = service(exec)
        assertFalse(s.request("srv", Mode.UPGRADE), "no report yet: no upgrade offered")
        assertTrue(s.request("srv", Mode.ROLLBACK)); advanceUntilIdle()
        assertEquals(listOf("rollback", "status"), exec.calls.map { it.mode }, "one status, then nothing")
        assertTrue(s.request("srv", Mode.STATUS)); advanceUntilIdle()
        assertEquals(listOf("rollback", "status", "status"), exec.calls.map { it.mode }, "a status is never followed")
    }

    @Test fun lockedGetsOneStatus() = runTest {
        val exec = FakeExec { c -> if (c.mode == "install") ok("CRD_FAILED locked", 1) else ok("CRD_FAILED locked", 1) }
        val s = service(exec)
        assertTrue(s.request("srv", Mode.INSTALL)); advanceUntilIdle()
        assertEquals(listOf("install", "status"), exec.calls.map { it.mode })
        assertEquals(CrdOutcome.Failed(CrdFailure.Locked), (s.state("srv").lastResult as CrdResult.Finished).outcome)
    }

    @Test fun timeoutAndBrokenChannelAreUnknownButNoPermitIsNotSent() = runTest {
        var reason = ExecUnavailableReason.TIMEOUT
        var belowFloor = false
        val exec = FakeExec { c -> if (c.mode == "status") ok(statusNone) else throw ExecUnavailable(reason, belowFloor = belowFloor) }
        val s = service(exec)
        for (r in listOf(ExecUnavailableReason.TIMEOUT, ExecUnavailableReason.IO)) {
            reason = r; exec.calls.clear()
            assertTrue(s.request("srv", Mode.REMOVE)); advanceUntilIdle()
            assertIs<CrdResult.Unknown>(s.state("srv").lastResult, "$r")
            assertEquals(listOf("remove", "status"), exec.calls.map { it.mode }, "$r")
        }
        for (r in listOf(ExecUnavailableReason.GATE_TIMEOUT, ExecUnavailableReason.REFUSED, ExecUnavailableReason.NOT_UP)) {
            reason = r; exec.calls.clear()
            assertTrue(s.request("srv", Mode.REMOVE)); advanceUntilIdle()
            assertIs<CrdResult.NotSent>(s.state("srv").lastResult, "$r")
            assertEquals(listOf("remove"), exec.calls.map { it.mode }, "nothing ran: no status after $r")
        }
        reason = ExecUnavailableReason.TIMEOUT; belowFloor = true; exec.calls.clear()
        assertTrue(s.request("srv", Mode.REMOVE)); advanceUntilIdle()
        assertIs<CrdResult.NotSent>(s.state("srv").lastResult, "below the open floor nothing was opened")
    }

    @Test fun noRouteAndNoScriptSendNothing() = runTest {
        val exec = FakeExec { null }
        val s = service(exec)
        assertTrue(s.request("srv", Mode.STATUS)); advanceUntilIdle()
        assertEquals(CrdResult.NotSent("no-route"), s.state("srv").lastResult)
        val exec2 = FakeExec { ok(statusNone) }
        val s2 = service(exec2, script = null)
        assertTrue(s2.request("srv", Mode.STATUS)); advanceUntilIdle()
        assertEquals(CrdResult.NotSent("no-script"), s2.state("srv").lastResult)
        assertTrue(exec2.calls.isEmpty())
    }

    @Test fun oneRunPerServerAtATimeAndARefusedRequestIsNotQueued() = runTest {
        val exec = FakeExec { ok(statusInstalled) }
        exec.gate = CompletableDeferred()
        val s = service(exec)
        assertTrue(s.request("srv", Mode.STATUS))
        advanceUntilIdle()
        assertEquals(Mode.STATUS, s.state("srv").running)
        assertFalse(s.request("srv", Mode.STATUS), "busy")
        assertFalse(s.refreshOnOpen("srv"), "busy")
        assertTrue(s.request("other", Mode.STATUS), "another server is independent")
        exec.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("srv", "other"), exec.calls.map { it.serverId }, "the refused requests never ran later")
        assertNull(s.state("srv").running)
        assertTrue(s.request("srv", Mode.STATUS))
        advanceUntilIdle()
        assertEquals(3, exec.calls.size)
    }

    @Test fun installAndUpgradeNeedThePin() = runTest {
        val exec = FakeExec { ok(statusInstalled) }
        val s = service(exec, p = CrdRelease.of("", "", ""))
        assertFalse(s.request("srv", Mode.INSTALL))
        assertTrue(s.request("srv", Mode.STATUS)); advanceUntilIdle()
        assertFalse(s.request("srv", Mode.UPGRADE))
        assertEquals(listOf("status"), exec.calls.map { it.mode })
        // with a pin: upgrade only over an older running version (1.2.0 < 1.3.0)
        val s2 = service(exec, p = pin)
        assertFalse(s2.request("srv", Mode.UPGRADE), "no status known yet in this instance")
        assertTrue(s2.request("srv", Mode.STATUS)); advanceUntilIdle()
        assertTrue(s2.request("srv", Mode.UPGRADE)); advanceUntilIdle()
        assertEquals("upgrade", exec.calls.last().mode)
        val s3 = service(FakeExec { ok("CRD_OK\nCRD_VERSION=1.3.0\nCRD_ACTIVE=1\nCRD_RESTARTS=0") }, p = pin)
        assertTrue(s3.request("srv", Mode.STATUS)); advanceUntilIdle()
        assertFalse(s3.request("srv", Mode.UPGRADE), "same version: no upgrade")
    }

    @Test fun aRunWithoutAReportKeepsTheLastKnownReport() = runTest {
        var locked = false
        val exec = FakeExec { if (locked) ok("CRD_FAILED locked", 1) else ok(statusInstalled) }
        val s = service(exec)
        assertTrue(s.request("srv", Mode.STATUS)); advanceUntilIdle()
        locked = true
        assertTrue(s.request("srv", Mode.STATUS)); advanceUntilIdle()
        assertEquals(CrdVersion(1, 2, 0), s.state("srv").report!!.version)
        assertTrue(s.state("srv").active)
    }

    /** I1 (a) / RK-05: the status of opening Settings is a report; the user's last action and its result stay. */
    @Test fun theStatusOfOpeningSettingsNeverReplacesTheUsersLastResult() = runTest {
        val exec = FakeExec { c -> if (c.mode == "install") ok("CRD_FAILED download", 1) else ok(statusInstalled) }
        val s = service(exec)
        assertTrue(s.request("srv", Mode.STATUS)); advanceUntilIdle()
        assertTrue(s.request("srv", Mode.INSTALL)); advanceUntilIdle()
        val failed = s.state("srv").lastResult
        assertEquals(CrdOutcome.Failed(CrdFailure.Other("download")), (failed as CrdResult.Finished).outcome)
        assertEquals(0L, s.state("srv").checkedInOpening)
        assertEquals(1L, s.settingsOpened(listOf("srv"))); advanceUntilIdle()
        val st = s.state("srv")
        assertEquals(listOf("status", "install", "status"), exec.calls.map { it.mode })
        assertEquals(Mode.INSTALL, st.lastAction, "the user's last action stays")
        assertEquals(failed, st.lastResult, "its result stays on screen")
        assertNull(st.followUp)
        assertEquals(1L, st.checkedInOpening, "the report is from this opening")
        assertEquals(CrdVersion(1, 2, 0), st.report!!.version)
    }

    /** I1 (b): a server the status of opening Settings cannot reach shows nothing; the button still says why. */
    @Test fun theStatusOfOpeningSettingsSaysNothingForAServerItCannotReach() = runTest {
        val exec = FakeExec { null } // no route: nothing sent
        val s = service(exec)
        s.settingsOpened(listOf("a", "b")); advanceUntilIdle()
        assertEquals(listOf("a", "b"), exec.calls.map { it.serverId }, "one status per server")
        for (id in listOf("a", "b")) assertEquals(CrdInstallService.ServerState(), s.state(id), "nothing recorded for $id")
        // also unknown or locked answers of that status are not shown as a result
        val exec2 = FakeExec { c -> if (c.serverId == "u") ExecResult("cut", 0) else ok("CRD_FAILED locked", 1) }
        val s2 = service(exec2)
        s2.settingsOpened(listOf("u", "l")); advanceUntilIdle()
        assertEquals(listOf("status", "status"), exec2.calls.map { it.mode }, "no follow-up after the status of opening Settings")
        for (id in listOf("u", "l")) assertEquals(CrdInstallService.ServerState(), s2.state(id), id)
        // the button: the same answer is the user's result
        assertTrue(s.request("a", Mode.STATUS)); advanceUntilIdle()
        assertEquals(CrdResult.NotSent("no-route"), s.state("a").lastResult)
    }

    @Test fun openingSettingsSkipsAServerThatIsBusy() = runTest {
        val exec = FakeExec { ok(statusInstalled) }
        exec.gate = CompletableDeferred()
        val s = service(exec)
        assertTrue(s.request("srv", Mode.STATUS)); advanceUntilIdle()
        s.settingsOpened(listOf("srv", "other")); advanceUntilIdle()
        exec.gate!!.complete(Unit); advanceUntilIdle()
        assertEquals(listOf("srv", "other"), exec.calls.map { it.serverId }, "the busy server got no second run, not even later")
    }

    /** I2: CRD_PENDING of a status is kept; an action that finished with a report closed the transaction. */
    @Test fun anOpenTransactionIsKeptFromTheStatusAndClearedByAnAction() = runTest {
        var statusAnswer = "$statusInstalled\nCRD_PENDING bin"
        val exec = FakeExec { c -> if (c.mode == "status") ok(statusAnswer) else ok("CRD_RECOVERED committed\nCRD_UPGRADED\nCRD_VERSION=1.3.0\nCRD_ACTIVE=1\nCRD_RESTARTS=0") }
        val s = service(exec)
        s.settingsOpened(listOf("srv")); advanceUntilIdle()
        assertEquals("bin", s.state("srv").pending)
        // a run without a report (locked) tells nothing: the pending transaction stays
        statusAnswer = "CRD_FAILED locked"
        assertTrue(s.request("srv", Mode.STATUS)); advanceUntilIdle()
        assertEquals("bin", s.state("srv").pending)
        assertTrue(s.request("srv", Mode.UPGRADE)); advanceUntilIdle()
        assertNull(s.state("srv").pending, "the upgrade finished it first (CRD_RECOVERED)")
        assertEquals(listOf("committed"), (s.state("srv").lastResult as CrdResult.Finished).recovered)
        statusAnswer = statusInstalled
        s.settingsOpened(listOf("srv")); advanceUntilIdle()
        assertNull(s.state("srv").pending)
    }

    /**
     * I8 / VA-6: whether a report is of this opening of Settings is told by the openings' NUMBERS, never by the wall
     * clock. Round 2 stamped both with `System.currentTimeMillis()`: a report read at 300 and an opening at 200 (the
     * device's clock set back meanwhile, NTP or by hand) made the old report look fresh and the switch could be turned
     * on although this opening never reached the server. Here the second opening reaches nothing: the report stays old,
     * whatever the clock did; and nothing in the service or the UI rules reads a clock ([freshnessReadsNoClock]).
     */
    @Test fun aReportOfAnEarlierOpeningStaysOldWhenTheClockIsSetBack() = runTest {
        var reachable = true
        val exec = FakeExec { if (reachable) ok(statusInstalled) else null }
        val s = service(exec)
        val first = s.settingsOpened(listOf("srv")); advanceUntilIdle()
        assertTrue(CrdUi.model(s.state("srv"), pin, toggleOn = false, opening = first).toggleEnabled, "the report of this opening")
        reachable = false // the clock goes back; the next opening cannot reach the server
        val second = s.settingsOpened(listOf("srv")); advanceUntilIdle()
        assertEquals(listOf("status", "status"), exec.calls.map { it.mode })
        assertTrue(second > first, "openings are numbered upward: $first, $second")
        val m = CrdUi.model(s.state("srv"), pin, toggleOn = false, opening = second)
        assertFalse(m.toggleEnabled, "the report of an earlier opening cannot turn the switch on")
        assertTrue(m.status.endsWith("(checked earlier, not at this opening)"), m.status)
        assertTrue(CrdUi.model(s.state("srv"), pin, toggleOn = true, opening = second).toggleEnabled, "off is always possible")
        reachable = true // the user's status in this opening makes it fresh again
        assertTrue(s.request("srv", Mode.STATUS)); advanceUntilIdle()
        assertTrue(CrdUi.model(s.state("srv"), pin, toggleOn = false, opening = second).toggleEnabled)
    }

    /** I8: the number of an opening moves on before its statuses start, so one that answers at once counts for it. */
    @Test fun aStatusThatAnswersAtOnceCountsForTheOpeningThatStartedIt() = runTest {
        val exec = FakeExec { ok(statusInstalled) }
        val s = CrdInstallService(exec, scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)), pin = { pin }, script = { body })
        val opening = s.settingsOpened(listOf("srv"))
        assertEquals(listOf("status"), exec.calls.map { it.mode }, "ran inside settingsOpened")
        assertEquals(opening, s.state("srv").checkedInOpening)
        assertTrue(CrdUi.isFresh(s.state("srv"), opening))
    }

    /**
     * I8 / VA-6: a report counts for the opening in which its run STARTED. A status started before this opening and
     * answering after it read the server before the opening: it cannot turn the switch on (round 2 stamped the moment
     * the run finished, so it did). The status of this opening was skipped (busy), so the report stays old.
     */
    @Test fun aStatusStartedBeforeThisOpeningDoesNotCountForIt() = runTest {
        val exec = FakeExec { ok(statusInstalled) }
        exec.gate = CompletableDeferred()
        val s = service(exec)
        val first = s.settingsOpened(listOf("srv")); advanceUntilIdle()
        assertEquals(Mode.STATUS, s.state("srv").running, "the status of the first opening still runs")
        val second = s.settingsOpened(listOf("srv")); advanceUntilIdle()
        exec.gate!!.complete(Unit); advanceUntilIdle()
        assertEquals(listOf("status"), exec.calls.map { it.mode }, "the second opening skipped the busy server")
        assertEquals(first, s.state("srv").checkedInOpening, "stamped with the opening it started in")
        assertTrue(s.state("srv").installed && s.state("srv").active)
        val m = CrdUi.model(s.state("srv"), pin, toggleOn = false, opening = second)
        assertFalse(m.toggleEnabled, "read before this opening")
        assertTrue(m.status.endsWith("(checked earlier, not at this opening)"), m.status)
    }

    /**
     * I8: the number is taken when the run is requested, not when its coroutine gets a thread: an opening that comes
     * in between (the run is already busy, so it starts nothing) does not make the older run count for it.
     */
    @Test fun aRunCountsForTheOpeningInForceWhenItWasRequested() = runTest {
        val exec = FakeExec { ok(statusInstalled) }
        val s = service(exec)
        assertTrue(s.request("srv", Mode.STATUS)) // not dispatched yet
        val opening = s.settingsOpened(listOf("srv"))
        advanceUntilIdle()
        assertEquals(listOf("status"), exec.calls.map { it.mode })
        assertEquals(0L, s.state("srv").checkedInOpening, "requested before the opening")
        assertFalse(CrdUi.isFresh(s.state("srv"), opening))
    }

    /**
     * I8: the status that follows an unknown action is a run of its own: it counts for the opening in which IT
     * started, even when the action started in an earlier one.
     */
    @Test fun theFollowUpStatusCountsForTheOpeningItStartedIn() = runTest {
        val exec = FakeExec { c ->
            if (c.mode == "install") ExecResult("CRD_INSTALLED\n", 0) /* no markers: unknown */ else ok(statusInstalled)
        }
        val gate = CompletableDeferred<Unit>()
        exec.gate = gate
        val s = service(exec)
        assertTrue(s.request("srv", Mode.INSTALL)); advanceUntilIdle()
        val opening = s.settingsOpened(listOf("srv")); advanceUntilIdle() // busy: no status of its own
        exec.gate = null // only the install waits
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(listOf("install", "status"), exec.calls.map { it.mode })
        assertIs<CrdResult.Unknown>(s.state("srv").lastResult)
        assertEquals(opening, s.state("srv").checkedInOpening, "the follow-up started after this opening")
        assertTrue(CrdUi.model(s.state("srv"), pin, toggleOn = false, opening = opening).toggleEnabled)
    }

    /** I8 / VA-6: no clock decides freshness: neither the service nor the UI rules read one (comments aside). */
    @Test fun freshnessReadsNoClock() {
        val dir = "src/commonMain/kotlin/com/clauderemote/session/service/crp/install"
        for (f in listOf("CrdInstallService.kt", "CrdUi.kt")) {
            val code = File(dir, f).readLines().map { it.substringBefore("//") }
                .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }.joinToString("\n")
            for (clock in listOf("currentTimeMillis", "nanoTime", "Clock.System", "Instant.now", "elapsedRealtime", "uptimeMillis")) {
                assertFalse(code.contains(clock), "$f reads $clock")
            }
        }
    }
}
