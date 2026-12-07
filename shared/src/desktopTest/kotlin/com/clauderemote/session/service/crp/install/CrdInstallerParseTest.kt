package com.clauderemote.session.service.crp.install

import com.clauderemote.session.service.StdinScript
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * D2 / 1E: the installer's answer. Fixture outputs in the shape of B1b's script (`crd/install/crd-install.sh`: every token
 * at the end, `CRD_END` last) behind the launcher's `__CR_END__<status>`. Success only with both markers; anything cut,
 * stray or contradictory is Unknown, never a success.
 */
class CrdInstallerParseTest {
    /** What [StdinScript.EXEC] prints for a body that printed [body] and exited [status]. */
    private fun out(body: String, status: Int = 0) = body + "\n" + StdinScript.MARK + status + "\n"

    private fun finished(stdout: String): CrdResult.Finished = assertIs(CrdInstaller.parse(stdout))

    private val report = "CRD_VERSION=1.2.3\nCRD_ACTIVE=1\nCRD_RESTARTS=0\nCRD_UNIT=claude-remote-crd.service\n"

    @Test fun everyResultToken() {
        assertEquals(CrdOutcome.Installed, finished(out("CRD_INSTALLED\n${report}CRD_END")).outcome)
        assertEquals(CrdOutcome.Upgraded, finished(out("CRD_UPGRADED\n${report}CRD_END")).outcome)
        assertEquals(CrdOutcome.Ok, finished(out("CRD_OK\n${report}CRD_END")).outcome)
        assertEquals(CrdOutcome.Newer, finished(out("CRD_NEWER\n${report}CRD_END")).outcome)
        assertEquals(CrdOutcome.RolledBack("timeout"), finished(out("CRD_ROLLED_BACK timeout\n${report}CRD_END", 1)).outcome)
        val unit = finished(out("CRD_UNIT_NEW claude-remote-crd-2.service\nCRD_UPGRADED\n${report}CRD_END"))
        assertEquals(CrdOutcome.Upgraded, unit.outcome)
        assertEquals("claude-remote-crd-2.service", unit.unitNew)
    }

    @Test fun reportIsRead() {
        val r = finished(out("CRD_OK\nCRD_VERSION=1.10.0\nCRD_ACTIVE=1\nCRD_RESTARTS=7\nCRD_UNIT=claude-remote-crd.service\nCRD_END")).report!!
        assertEquals(CrdVersion(1, 10, 0), r.version)
        assertEquals(true, r.active)
        assertEquals(7, r.restarts)
        assertEquals("claude-remote-crd.service", r.unit)
        assertTrue(r.installed)
        val none = finished(out("CRD_OK\nCRD_VERSION=\nCRD_ACTIVE=0\nCRD_RESTARTS=0\nCRD_UNIT=\nCRD_END")).report!!
        assertNull(none.version)
        assertEquals(false, none.active)
        assertNull(none.unit)
        assertTrue(!none.installed)
        // no report tokens at all (locked, refused arguments): no report, not an empty one
        assertNull(finished(out("CRD_FAILED locked\nCRD_END", 1)).report)
    }

    @Test fun everyFailureReason() {
        fun reason(why: String) = (finished(out("CRD_FAILED $why\nCRD_END", 1)).outcome as CrdOutcome.Failed).reason
        assertEquals(CrdFailure.Locked, reason("locked"))
        assertEquals(CrdFailure.NeedsReload, reason("needs-reload"))
        assertEquals(CrdFailure.Args, reason("args"))
        assertEquals(CrdFailure.TestGuard, reason("test-guard"))
        assertEquals(CrdFailure.Other("sha"), reason("sha"))
        assertEquals(CrdFailure.Other("selftest"), reason("selftest"))
        // a failure wins over any other result token of the same run, and a report next to it is kept
        val f = finished(out("CRD_UPGRADED\nCRD_FAILED fs\n${report}CRD_END", 1))
        assertEquals(CrdOutcome.Failed(CrdFailure.Other("fs")), f.outcome)
        assertEquals(CrdVersion(1, 2, 3), f.report!!.version)
        // a failure with exit 0 is still a failure (fail-closed)
        assertIs<CrdOutcome.Failed>(finished(out("CRD_FAILED sha\nCRD_END", 0)).outcome)
    }

    @Test fun withoutEitherEndMarkerItIsUnknown() {
        // no launcher marker (cut off, channel lost)
        assertIs<CrdResult.Unknown>(CrdInstaller.parse("CRD_INSTALLED\n${report}CRD_END\n"))
        // launcher marker but the script never reached CRD_END
        assertIs<CrdResult.Unknown>(CrdInstaller.parse(out("CRD_INSTALLED\n$report")))
        // the launcher's truncation answer
        assertIs<CrdResult.Unknown>(CrdInstaller.parse(StdinScript.TRUNCATED + "\n"))
        assertIs<CrdResult.Unknown>(CrdInstaller.parse(""))
        // CRD_END that is not the last line
        assertIs<CrdResult.Unknown>(CrdInstaller.parse(out("CRD_END\nCRD_INSTALLED")))
    }

    @Test fun everyCutOfAGoodAnswerIsUnknownOrTheSameAnswer() {
        val whole = out("CRD_INSTALLED\n${report}CRD_END")
        val full = finished(whole)
        for (n in 0 until whole.length) {
            val r = CrdInstaller.parse(whole.substring(0, n))
            if (r is CrdResult.Finished) assertEquals(full.copy(), r, "cut at $n") // only cuts inside the final newline
            else assertIs<CrdResult.Unknown>(r, "cut at $n")
        }
    }

    @Test fun lastResultLinesAreNeverThisRunsResult() {
        // status of a server whose previous install failed: install.last is reported, the run itself is CRD_OK
        val st = finished(
            out("CRD_OK\n${report}CRD_LAST CRD_AT=1764960000\nCRD_LAST CRD_FAILED sha\nCRD_LAST CRD_END\nCRD_END"),
        )
        assertEquals(CrdOutcome.Ok, st.outcome)
        assertEquals(listOf("CRD_AT=1764960000", "CRD_FAILED sha", "CRD_END"), st.last)
    }

    @Test fun lastRunIsReadFromTheInstallLastLines() {
        assertEquals(CrdLastRun(CrdOutcome.Failed(CrdFailure.Other("sha")), 1764960000L),
            CrdInstaller.lastRun(listOf("CRD_AT=1764960000", "CRD_FAILED sha", "CRD_END")))
        assertEquals(CrdLastRun(CrdOutcome.Installed, 5L),
            CrdInstaller.lastRun(listOf("CRD_AT=5", "CRD_INSTALLED", "CRD_VERSION=1.2.3", "CRD_ACTIVE=1", "CRD_RESTARTS=0", "CRD_END")))
        // a failure wins over a result token, a rollback over a result token (the precedence of parse)
        assertEquals(CrdOutcome.Failed(CrdFailure.Locked), CrdInstaller.lastRun(listOf("CRD_UPGRADED", "CRD_FAILED locked", "CRD_END"))!!.outcome)
        assertEquals(CrdOutcome.RolledBack("timeout"), CrdInstaller.lastRun(listOf("CRD_UPGRADED", "CRD_ROLLED_BACK timeout", "CRD_END"))!!.outcome)
        // no time: still the outcome
        assertEquals(CrdLastRun(CrdOutcome.Upgraded, null), CrdInstaller.lastRun(listOf("CRD_UPGRADED", "CRD_END")))
        // not a whole run, or nothing to say: null, never a guess
        assertNull(CrdInstaller.lastRun(emptyList()))
        assertNull(CrdInstaller.lastRun(listOf("CRD_AT=5", "CRD_INSTALLED")))
        assertNull(CrdInstaller.lastRun(listOf("CRD_AT=5", "CRD_END")))
        assertNull(CrdInstaller.lastRun(listOf("CRD_INSTALLED", "CRD_OK", "CRD_END")))
        assertNull(CrdInstaller.lastRun(listOf("CRD_FAILED \$(id)", "CRD_END")))
    }

    @Test fun strayOrContradictoryOutputIsUnknown() {
        assertIs<CrdResult.Unknown>(CrdInstaller.parse(out("CRD_INSTALLED\nrm: cannot remove\nCRD_END")))
        assertIs<CrdResult.Unknown>(CrdInstaller.parse(out("CRD_INSTALLED\nCRD_OK\nCRD_END")))
        assertIs<CrdResult.Unknown>(CrdInstaller.parse(out("${report}CRD_END"))) // no result token
        assertIs<CrdResult.Unknown>(CrdInstaller.parse(out("CRD_OK\nCRD_END\nCRD_END")))
        assertIs<CrdResult.Unknown>(CrdInstaller.parse(out("CRD_OK\nCRD_ACTIVE=yes\nCRD_END")))
        assertIs<CrdResult.Unknown>(CrdInstaller.parse(out("CRD_OK\nCRD_ACTIVE=1\nCRD_ACTIVE=0\nCRD_END")))
        assertIs<CrdResult.Unknown>(CrdInstaller.parse(out("CRD_OK\nCRD_VERSION=1.2\nCRD_END")))
        assertIs<CrdResult.Unknown>(CrdInstaller.parse(out("CRD_OK\nCRD_RESTARTS=-1\nCRD_END")))
        assertIs<CrdResult.Unknown>(CrdInstaller.parse(out("CRD_FAILED \$(id)\nCRD_END", 1)))
        assertIs<CrdResult.Unknown>(CrdInstaller.parse(out("CRD_UNIT_NEW ../../evil.service\nCRD_UPGRADED\nCRD_END")))
        // a success token with a failing exit status
        assertIs<CrdResult.Unknown>(CrdInstaller.parse(out("CRD_INSTALLED\n${report}CRD_END", 1)))
    }

    @Test fun loginBannerBeforeTheTokensAndUnknownTokensAreTolerated() {
        val r = finished(out("Welcome to box\nLast login: today\nCRD_RECOVERED committed\nCRD_SOMETHING_NEW x\nCRD_OK\n${report}CRD_END"))
        assertEquals(CrdOutcome.Ok, r.outcome)
        assertEquals(listOf("committed"), r.recovered)
        // CRLF line ends (a pty in between) read the same
        assertEquals(CrdOutcome.Ok, finished(out("CRD_OK\r\nCRD_ACTIVE=1\r\nCRD_END\r")).outcome)
    }

    /** I2: the tokens of docs/crd.md "Installer" (B1b) beyond §7.3. */
    @Test fun pendingAndRecoveredAreReadAndCheckedLikeTheOtherTokens() {
        // status names an open transaction
        for (kind in listOf("bin", "gen", "unknown")) {
            assertEquals(kind, finished(out("CRD_OK\n${report}CRD_PENDING $kind\nCRD_LAST CRD_AT=5\nCRD_LAST CRD_UPGRADED\nCRD_LAST CRD_END\nCRD_END")).pending)
        }
        assertNull(finished(out("CRD_OK\n${report}CRD_END")).pending)
        // an action that finished an earlier run first
        for (how in listOf("committed", "rolled-back", "stopped")) {
            val r = finished(out("CRD_RECOVERED $how\nCRD_UPGRADED\n${report}CRD_END"))
            assertEquals(listOf(how), r.recovered)
            assertEquals(CrdOutcome.Upgraded, r.outcome)
        }
        // malformed or contradictory values are not believed
        assertIs<CrdResult.Unknown>(CrdInstaller.parse(out("CRD_OK\n${report}CRD_PENDING \$(id)\nCRD_END")))
        assertIs<CrdResult.Unknown>(CrdInstaller.parse(out("CRD_OK\n${report}CRD_PENDING bin\nCRD_PENDING gen\nCRD_END")))
        assertIs<CrdResult.Unknown>(CrdInstaller.parse(out("CRD_RECOVERED ../x\nCRD_OK\n${report}CRD_END")))
        // a CRD_PENDING inside install.last is the earlier run's line, never this run's
        assertNull(finished(out("CRD_OK\n${report}CRD_LAST CRD_PENDING bin\nCRD_LAST CRD_END\nCRD_END")).pending)
    }

    @Test fun everyFailureReasonOfTheDocsIsAFailureNeverUnknown() {
        for (why in CrdFailure.KNOWN) {
            val r = finished(out("CRD_FAILED $why\nCRD_END", 1))
            assertEquals(why, (r.outcome as CrdOutcome.Failed).reason.why, why)
        }
        for (why in CrdInstaller.ROLLED_BACK_KNOWN) {
            assertEquals(CrdOutcome.RolledBack(why), finished(out("CRD_ROLLED_BACK $why\n${report}CRD_END", 1)).outcome)
        }
        // the four with their own handling keep their types
        assertEquals(CrdFailure.Locked, CrdFailure.of("locked"))
        assertEquals(CrdFailure.Other("no-prev"), CrdFailure.of("no-prev"))
    }

    @Test fun versionsWithLeadingZerosOrMoreThanNineDigitsAreNoReport() {
        for (v in listOf("01.2.3", "1.02.3", "1.2.03", "1234567890.0.0", "1.2.3.4")) {
            assertIs<CrdResult.Unknown>(CrdInstaller.parse(out("CRD_OK\nCRD_VERSION=$v\nCRD_END")), v)
        }
        assertEquals(CrdVersion(999999999, 0, 10), finished(out("CRD_OK\nCRD_VERSION=999999999.0.10\nCRD_END")).report!!.version)
    }
}
