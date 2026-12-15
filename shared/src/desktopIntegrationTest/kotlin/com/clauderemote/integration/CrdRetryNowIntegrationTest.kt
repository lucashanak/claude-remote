package com.clauderemote.integration

import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.DefaultServerBootstrap
import com.clauderemote.session.service.ExecTransportManager
import com.clauderemote.session.service.GatedExecChannels
import com.clauderemote.session.service.HookInstallControl
import com.clauderemote.session.service.LinkState
import com.clauderemote.session.service.PooledRemoteExec
import com.clauderemote.session.service.crp.conn.CrpAttemptStore
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpKeyValueStore
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.layer.CrpAttach
import com.clauderemote.session.service.crp.layer.CrpLayer
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crpRetryOnEnsured
import com.jcraft.jsch.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.ClassRule
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals

/**
 * Kolo 2 K2-1 (R14, dodatek B2bc-4 §1.1) against the REAL crd 0.2.0 (`CRD_BIN`) behind a real sshd: a CRP connection parked on
 * `absent`/`off` comes back only through a successful bootstrap, and one bootstrap is at most one new attempt. The rig: [CrdFixture]
 * (the daemon, its shim and `crd.off` only through its API — `removeShim`/`restoreShim`/`crdOff`; no `crd serve` of its own), a
 * [CrpLayer] with its levers given explicitly (crd, crd-ev, crd-tx on — never the process-wide [CommFlags]) and a
 * [DefaultServerBootstrap] over the fixture's exec whose `onEnsured` is [crpRetryOnEnsured] — the same function the orchestrator
 * passes. An attempt is counted where its `att` is stored ([CrpAttemptStore.nextAttempt]), right before its HELLO.
 * Ceiling (dodatek 4 §0.1 b. 2b): 2 min, enforced at × 1.5 by the class rule. D18 (a1) against BASE: there the bootstrap has no
 * `onEnsured`, the connection stays parked (mutant: `crpRetryOnEnsured` with an empty body).
 */
class CrdRetryNowIntegrationTest {
    companion object {
        @get:ClassRule @JvmStatic val classTimeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(180)
    }

    @get:org.junit.Rule val dumpOnFailure = object : org.junit.rules.TestWatcher() {
        override fun failed(e: Throwable?, description: org.junit.runner.Description?) {
            println("---- CRP lines of ${description?.methodName} ----\n" + logs.takeLast(80).joinToString("\n"))
            crdFixture?.daemonOut?.let { println("---- crd serve ----\n" + it.readTextOrEmpty().takeLast(4000)) }
        }
    }

    private val server = "srv-crd"
    private var crdFixture: CrdFixture? = null
    private var session: Session? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val logs = CopyOnWriteArrayList<String>()
    private lateinit var layer: CrpLayer
    private lateinit var bootstrap: DefaultServerBootstrap
    private val attempts = AtomicInteger()
    private val ensured = AtomicInteger()

    private class Manager(private val s: Session) : ExecTransportManager {
        override fun ensure(serverId: String) {}
        override fun session(serverId: String): Session? = s.takeIf { it.isConnected }
        override suspend fun await(serverId: String, ms: Long): Session? = session(serverId)
        override fun state(serverId: String): StateFlow<LinkState> = MutableStateFlow(LinkState.Up("test"))
        override fun close(serverId: String) {}
        override fun onNetworkLost() {}
        override fun onNetworkAvailable() {}
        override fun generation(serverId: String): Long = 1
        override fun setKeepAlive(ms: Int) {}
        override fun closeStuck(serverId: String, gen: Long): Boolean = false
    }

    /** The levers of the rig, explicitly (dodatek 4 §1 rules): crd and both stream levers on. */
    private val levers = MutableStateFlow(
        CommFlags.Effective(
            pool = true, exec = true, hooks = false, lazy = false, fgDeadlink = false, warmTabs = 6, bgParkGraceS = 120,
            crd = true, crdEv = true, crdTx = true,
        ),
    )

    @Before fun setUp() {
        CrpProcessState.resetForTest()
        val fx = CrdFixture.start().also { crdFixture = it }
        fx.removeShim() // no crd at the path the client runs: the first attempt is `absent`
        val s = fx.f.openRawSession().also { session = it }
        val m = Manager(s)
        val channels = GatedExecChannels(m, crdOn = { true })
        val kv = ConcurrentHashMap<String, String>()
        val inner = CrpKeyValueStore(read = { kv[it] }, writeSync = { k, v -> kv[k] = v })
        val store = object : CrpAttemptStore {
            override suspend fun nextAttempt(serverId: String): Long = inner.nextAttempt(serverId).also { attempts.incrementAndGet() }
            override suspend fun inputEpoch(serverId: String): String = inner.inputEpoch(serverId)
        }
        layer = CrpLayer(
            parent = scope, manager = m, lease = { channels.leaseCrp(it) }, crdOn = { true }, crdFlow = { levers },
            log = { logs += it },
        )
        layer.attach(CrpAttach(store, "desktop-d14d0402", { System.nanoTime() / 1_000_000 }, "1.0.600"))
        bootstrap = DefaultServerBootstrap(
            scope = scope,
            exec = PooledRemoteExec(channels),
            applyServerOff = { _, _ -> },
            installRequests = MutableSharedFlow(),
            removeRequests = MutableSharedFlow(),
            control = HookInstallControl(),
            onEnsured = { id -> ensured.incrementAndGet(); crpRetryOnEnsured { layer }(id) },
        )
    }

    @After fun tearDown() {
        runCatching { layer.close() }
        scope.cancel()
        runCatching { session?.disconnect() }
        crdFixture?.close()
        CrpProcessState.resetForTest()
    }

    private fun state(): CrpState? = layer.connection(server)?.state?.value

    private suspend fun awaitState(what: String, ms: Long, ok: (CrpState?) -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!ok(state())) {
            check(System.nanoTime() < end) { "$what not within $ms ms: ${state()} (attempts ${attempts.get()})" }
            delay(50)
        }
    }

    /** A bootstrap that runs (memo forgotten) and succeeds: `onEnsured` once. */
    private suspend fun bootstrapOnce() {
        val before = ensured.get()
        bootstrap.invalidate(server)
        bootstrap.ensure(server)
        assertEquals(before + 1, ensured.get(), "the bootstrap ran and succeeded (onEnsured once)")
    }

    @Test fun aParkedConnectionComesBackOnlyThroughASuccessfulBootstrapAndOnceForEach() = runBlocking {
        withTimeout(150_000) {
            // shim missing: absent, parked (no retry delay)
            assertEquals(true, layer.ensure(server), "the connection starts")
            awaitState("Down(absent) park", 15_000) { it == CrpState.Down(CrpCause.ABSENT, null) }
            val parked = attempts.get()
            assertEquals(1, parked, "one attempt before the park")
            // a park without a bootstrap opens nothing
            delay(10_000)
            assertEquals(parked, attempts.get(), "no attempt during 10 s of park")
            assertEquals(CrpState.Down(CrpCause.ABSENT, null), state())
            // the shim is back; a bootstrap wakes the connection: Up within 10 s
            crdFixture!!.restoreShim()
            bootstrapOnce()
            awaitState("Up after the bootstrap", 10_000) { it is CrpState.Up }
            assertEquals(parked + 1, attempts.get(), "the bootstrap's one attempt came Up")
            // crd.off while Up: BYE E_OFF, parked again (the shim is gone too: every later attempt is absent)
            crdFixture!!.removeShim()
            crdFixture!!.crdOff(true)
            awaitState("Down(off) park", 15_000) { it == CrpState.Down(CrpCause.OFF, null) }
            var n = attempts.get()
            // each further bootstrap: exactly one attempt, then the park again
            repeat(2) { round ->
                bootstrapOnce()
                awaitState("round $round: the woken attempt parks on absent", 10_000) {
                    attempts.get() == n + 1 && it == CrpState.Down(CrpCause.ABSENT, null)
                }
                delay(3_000)
                assertEquals(n + 1, attempts.get(), "round $round: one bootstrap, at most one attempt")
                n = attempts.get()
            }
        }
    }
}
