package com.clauderemote.session.service

import com.clauderemote.util.FileLogger
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Kolo 2 K2-1 (R14, dodatek B2bc-4 §1.1): [DefaultServerBootstrap]'s `onEnsured` — called once for a run that succeeded, after `okAt`
 * was written; never for a failed run, an incomplete output or a memoized `ensure`; what it throws never stops the bootstrap.
 * D18 (b) against BASE: the parameter is new; mutants "onEnsured never called", "called on failure", "called on a memoized ensure".
 */
class ServerBootstrapEnsuredTest {
    private class FakeExec(var out: () -> String) : RemoteExec {
        var calls = 0
        override suspend fun run(
            serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace,
        ): ExecResult {
            calls++
            return ExecResult(out(), 0)
        }
    }

    private val logs = mutableListOf<String>()
    private var savedLog: ((String, String, String, Throwable?) -> Unit)? = null

    @BeforeTest fun captureLog() {
        savedLog = FileLogger.platformLog
        FileLogger.platformLog = { _, _, msg, _ -> logs += msg }
    }

    @AfterTest fun restoreLog() { FileLogger.platformLog = savedLog }

    private fun ok(streamd: String? = "STREAMD_OK", end: Boolean = true) =
        "===CRB flags===\n\n===CRB hooks===\nHOOK_EXISTS\n===CRB hooksv2===\nHOOKS_V2_STATE=ABSENT\nHOOKEV_OFF=0\n" +
            "===CRB streamd===\n${streamd ?: ""}\n" + if (end) "===CRB end===\n" else ""

    private fun TestScope.bootstrap(exec: FakeExec, onEnsured: (String) -> Unit): DefaultServerBootstrap = DefaultServerBootstrap(
        scope = backgroundScope,
        exec = exec,
        serverName = { "srv-$it" },
        applyServerOff = { _, _ -> },
        installRequests = MutableSharedFlow(),
        removeRequests = MutableSharedFlow(),
        control = HookInstallControl(),
        clock = { testScheduler.currentTime },
        onEnsured = onEnsured,
    )

    @Test fun aSuccessfulRunCallsOnEnsuredOnceWithItsServer() = runTest {
        val seen = mutableListOf<String>()
        val b = bootstrap(FakeExec { ok() }) { seen += it }
        b.ensure("a")
        assertEquals(listOf("a"), seen)
    }

    @Test fun aMemoizedEnsureDoesNotCallItAgainButARunAfterInvalidateDoes() = runTest {
        val seen = mutableListOf<String>()
        val exec = FakeExec { ok() }
        val b = bootstrap(exec) { seen += it }
        b.ensure("a")
        advanceTimeBy(60_000)
        b.ensure("a")
        assertEquals(1, exec.calls, "memoized: no run")
        assertEquals(listOf("a"), seen, "no onEnsured for a memoized ensure")
        b.invalidate("a")
        b.ensure("a")
        assertEquals(listOf("a", "a"), seen, "the next successful run calls it again")
    }

    @Test fun aFailedRunNeverCallsIt() = runTest {
        val seen = mutableListOf<String>()
        val b = bootstrap(FakeExec { throw ExecUnavailable(ExecUnavailableReason.NOT_UP) }) { seen += it }
        b.ensure("a")
        assertEquals(emptyList(), seen)
    }

    @Test fun anIncompleteOutputNeverCallsIt() = runTest {
        val seen = mutableListOf<String>()
        val exec = FakeExec { ok(end = false) }
        val b = bootstrap(exec) { seen += it }
        b.ensure("a")
        assertEquals(emptyList(), seen, "no end marker")
        exec.out = { ok(streamd = null) }
        advanceTimeBy(BACKOFF_PAST)
        b.ensure("a")
        assertEquals(2, exec.calls)
        assertEquals(emptyList(), seen, "no streamd line")
    }

    @Test fun whatOnEnsuredThrowsNeverStopsTheBootstrap() = runTest {
        val exec = FakeExec { ok() }
        var calls = 0
        val b = bootstrap(exec) { calls++; throw IllegalStateException("the hook failed") }
        b.ensure("a")
        runCurrent()
        assertEquals(1, calls)
        b.ensure("a")
        assertEquals(1, exec.calls, "the run that succeeded was remembered (okAt written before the hook)")
        assertTrue(logs.any { it == "Server bootstrap srv-a: onEnsured failed (IllegalStateException)" }, "$logs")
    }

    private companion object {
        const val BACKOFF_PAST = 11_000L
    }
}
