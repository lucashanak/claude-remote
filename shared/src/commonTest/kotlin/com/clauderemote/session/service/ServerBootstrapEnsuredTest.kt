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

    // ---- Kolo 3 (dodatek B2bc-5 §2.1): the probes of review testy B2b, kept ----

    /**
     * (c) RT2b-3 (probe PB1): `onEnsured` runs outside the bootstrap's lock (KDoc, K2-1) — another thread takes it (`invalidate`) while
     * the callback waits for that thread. Green on BASE3; mutant B1 "`ensured` inside `synchronized(lock)`" red (bounded join: no hang).
     */
    @Test fun onEnsuredRunsOutsideTheLock() = runTest {
        var b: DefaultServerBootstrap? = null
        var free: Boolean? = null
        b = bootstrap(FakeExec { ok() }) {
            val t = Thread { b!!.invalidate("x") }
            t.start(); t.join(2_000)
            free = !t.isAlive
        }
        b.ensure("a")
        assertEquals(true, free, "another thread could take the bootstrap's lock while onEnsured ran")
    }

    /**
     * (c) RT2b-4 (probe PB2): a `VirtualMachineError` of `onEnsured` goes on out of `ensure` (KDoc), it is neither logged nor dropped.
     * Green on BASE3; mutant B2 "VirtualMachineError logged and swallowed" red.
     */
    @Test fun aVirtualMachineErrorOfOnEnsuredGoesOn() = runTest {
        // its own scope: the error must reach `ensure`'s caller, not fail the test's background scope
        val own = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.test.StandardTestDispatcher(testScheduler))
        val b = DefaultServerBootstrap(
            scope = own, exec = FakeExec { ok() }, serverName = { "srv-$it" }, applyServerOff = { _, _ -> },
            installRequests = MutableSharedFlow(), removeRequests = MutableSharedFlow(), control = HookInstallControl(),
            clock = { testScheduler.currentTime }, onEnsured = { throw StackOverflowError("probe") },
        )
        val r = runCatching { b.ensure("a") }
        assertTrue(r.exceptionOrNull() is StackOverflowError, "ensure: $r logs=$logs")
        assertTrue(logs.none { "onEnsured failed" in it }, "$logs")
    }

    /**
     * (c) RT2b-12: `crpRetryOnEnsured` reads `crp()` at every call, never once when it is made (KDoc: the layer may come later or go).
     * Green on BASE3; mutant B4 "`crp()` read once at creation" red.
     */
    @Test fun crpRetryOnEnsuredReadsTheLayerAtEveryCall() {
        var reads = 0
        val f = crpRetryOnEnsured { reads++; null }
        assertEquals(0, reads, "nothing read before the first call")
        f("a"); f("b")
        assertEquals(2, reads)
    }
}
