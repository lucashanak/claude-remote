package com.clauderemote.session

import com.clauderemote.connection.ChannelOpen
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecTransportManager
import com.clauderemote.session.service.LinkState
import com.clauderemote.session.service.crp.FakeAttemptStore
import com.clauderemote.session.service.crp.FakeCrd
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.layer.CrpAttach
import com.clauderemote.session.service.crp.layer.CrpLayer
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.FakeSession
import com.jcraft.jsch.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Kolo 2 K2-1 (R14, dodatek B2bc-4 §1.1): the orchestrator's bootstrap wakes the parked CRP connection — the one line
 * `onEnsured = crpRetryOnEnsured { reg.crp }` in the construction of `DefaultServerBootstrap` in `wireExecLayer`.
 * (1) a syntactic guard on that line; (2) the behaviour through the orchestrator's own bootstrap: its exec has no exec transport and
 * takes the tab fallback (a fake session answers the bootstrap script), `reg.crp` is a layer over [FakeCrd] whose connection is parked
 * on `absent`, and one `ensure` brings exactly one new HELLO. D18 (a1) against BASE: there neither the line nor the function exists.
 * Mutants (both required): the argument left out; `onEnsured = {}`.
 */
class OrchestratorEnsuredWiringTest {
    private val tabs = TabManager()
    private val storage = ServerStorage(FakeKeyValueStore())
    private val server = SshServer(id = "srv-1", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private var orchestrator: SessionOrchestrator? = null
    private val crpScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @BeforeTest fun setUp() {
        CommFlags.resetForTest()
        ChannelOpen.resetForTest()
        CrpProcessState.resetForTest()
        storage.addServer(server)
    }

    @AfterTest fun tearDown() {
        crpScope.cancel()
        orchestrator?.shutdownForTest()
        CrpProcessState.resetForTest()
        CommFlags.resetForTest()
        ChannelOpen.resetForTest()
    }

    // ---- (1) the line ----

    private val src by lazy { File("src/commonMain/kotlin/com/clauderemote/session/SessionOrchestrator.kt").readText() }

    /** The text from `(` at [open] to its matching `)` (strings and comments of the arguments hold no parentheses here). */
    private fun argsAt(open: Int): String {
        var depth = 0
        for (i in open until src.length) {
            when (src[i]) {
                '(' -> depth++
                ')' -> if (--depth == 0) return src.substring(open + 1, i)
            }
        }
        error("no matching parenthesis")
    }

    @Test fun theBootstrapOfTheOrchestratorPassesExactlyTheR14Line() {
        val sites = Regex("""\bDefaultServerBootstrap\(""").findAll(src).toList()
        assertEquals(1, sites.size, "exactly one construction of DefaultServerBootstrap in SessionOrchestrator.kt")
        val args = argsAt(sites.single().range.last)
        val lines = args.lines().map { it.trim().removeSuffix(",").trim() }
        assertEquals(1, lines.count { it == "onEnsured = crpRetryOnEnsured { reg.crp }" }, "the R14 argument, once:\n$args")
        assertEquals(1, Regex("""\bonEnsured\b""").findAll(args).count(), "no second onEnsured:\n$args")
    }

    // ---- (2) the behaviour ----

    /** The bootstrap script's whole answer, as a fake exec channel on the tab's transport returns it. */
    private class Answers(private val out: String) : ChannelExec() {
        override fun connect(connectTimeout: Int) {}
        override fun setCommand(command: String) {}
        override fun setInputStream(`in`: java.io.InputStream?) {}
        override fun getInputStream(): java.io.InputStream = out.byteInputStream()
        override fun getExitStatus(): Int = 0
        override fun isConnected(): Boolean = false
        override fun disconnect() {}
    }

    private class Manager : ExecTransportManager {
        override fun ensure(serverId: String) {}
        override fun session(serverId: String): Session? = null
        override suspend fun await(serverId: String, ms: Long): Session? = null
        override fun state(serverId: String): StateFlow<LinkState> = MutableStateFlow(LinkState.Up("test"))
        override fun close(serverId: String) {}
        override fun onNetworkLost() {}
        override fun onNetworkAvailable() {}
        override fun generation(serverId: String): Long = 1
        override fun setKeepAlive(ms: Int) {}
        override fun closeStuck(serverId: String, gen: Long): Boolean = false
    }

    private val bootstrapOk =
        "===CRB flags===\n\n===CRB hooks===\nHOOK_EXISTS\n===CRB hooksv2===\nHOOKS_V2_STATE=ABSENT\nHOOKEV_OFF=0\n" +
            "===CRB streamd===\nSTREAMD_OK\n===CRB end===\n"

    @Test fun aSuccessfulBootstrapOfTheOrchestratorWakesTheParkedConnectionOnce() = runBlocking {
        CommFlags.set(CommFlags.Raw(exec = true))
        val o = SessionOrchestrator(storage, tabs, null).also { orchestrator = it }
        val pool = o.connectionRegistry.transportPool(server.id)
        val session = FakeSession { _ -> Answers(bootstrapOk) }
        BudgetFixture.injectTransport(pool, session, 8)
        tabs.addTab(
            ClaudeSession(id = "t1", server = server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
                tmuxSessionName = "claude-server-a", connectionType = ConnectionType.SSH),
        )
        o.connectionRegistry.putSsh("t1", BudgetFixture.connectedManager(storage, session, pool))
        val fake = FakeCrd()
        val layer = CrpLayer(
            parent = crpScope, manager = Manager(), lease = { error("the test transport needs no lease") },
            crdOn = { true }, crdFlow = { null }, log = {}, windowReadable = { true }, transportOf = { _, _ -> fake },
            queuedBytes = { null }, evFactory = { null }, txFactory = { null },
        )
        layer.attach(CrpAttach(FakeAttemptStore(), "android-706cbd7b", { System.nanoTime() / 1_000_000 }, "1.0.600"))
        o.connectionRegistry.crp?.close()
        o.connectionRegistry.crp = layer
        withTimeout(30_000) {
            assertTrue(layer.ensure(server.id), "the connection starts")
            val a = fake.next(10_000)
            a.expect(CrpType.HELLO, 10_000)
            a.eof(127) // no crd on the box: absent, the connection parks
            while ((layer.connection(server.id)?.state?.value as? CrpState.Down)?.cause != CrpCause.ABSENT) delay(20)
            assertEquals(CrpState.Down(CrpCause.ABSENT, null), layer.connection(server.id)!!.state.value, "parked")
            delay(500)
            assertEquals(1, fake.all.size, "the park opens nothing by itself")
            o.connectionRegistry.bootstrap!!.ensure(server.id)
            val b = fake.next(10_000) // fails here when the orchestrator's bootstrap does not wake CRP
            b.expect(CrpType.HELLO, 10_000)
            b.eof(127)
            while (fake.all.size == 2 && (layer.connection(server.id)?.state?.value as? CrpState.Down)?.cause != CrpCause.ABSENT) delay(20)
            delay(500)
            assertEquals(2, fake.all.size, "one ensure, one new attempt")
        }
    }
}
