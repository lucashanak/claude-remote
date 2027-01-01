package com.clauderemote.integration

import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecTransportManager
import com.clauderemote.session.service.GatedExecChannels
import com.clauderemote.session.service.LinkState
import com.clauderemote.session.service.crp.conn.CrpKeyValueStore
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.layer.CrpAttach
import com.clauderemote.session.service.crp.layer.CrpLayer
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.jcraft.jsch.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.assertTrue

/** Against the real crd (`CRD_BIN`): the CRP connection is back as soon as a new exec transport is, whatever its backoff. */
class CrdNewTransportIntegrationTest {
    private val server = "srv-crd"
    private lateinit var crd: CrdFixture
    private lateinit var layer: CrpLayer
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** An exec transport the test replaces by hand. */
    private class Manager : ExecTransportManager {
        @Volatile var transport: Session? = null
        @Volatile var gen = 0L
        val link = MutableStateFlow<LinkState>(LinkState.Down)
        fun up(s: Session) { transport = s; gen++; link.value = LinkState.Up("test") }
        fun lose() { link.value = LinkState.Down; transport?.disconnect() }
        override fun ensure(serverId: String) {}
        override fun session(serverId: String): Session? = transport?.takeIf { it.isConnected }
        override suspend fun await(serverId: String, ms: Long): Session? = session(serverId)
        override fun state(serverId: String): StateFlow<LinkState> = link
        override fun close(serverId: String) {}
        override fun onNetworkLost() {}
        override fun onNetworkAvailable() {}
        override fun generation(serverId: String): Long = gen
        override fun setKeepAlive(ms: Int) {}
        override fun closeStuck(serverId: String, gen: Long): Boolean = false
    }

    private val manager = Manager()

    @Before fun setUp() {
        CrpProcessState.resetForTest()
        crd = CrdFixture.start()
        manager.up(crd.f.openRawSession())
        val channels = GatedExecChannels(manager, crdOn = { true })
        val kv = ConcurrentHashMap<String, String>()
        val levers = MutableStateFlow(
            CommFlags.Effective(
                pool = true, exec = true, hooks = false, lazy = false, fgDeadlink = false, warmTabs = 6, bgParkGraceS = 120,
                crd = true, crdEv = true, crdTx = true,
            ),
        )
        layer = CrpLayer(parent = scope, manager = manager, lease = { channels.leaseCrp(it) }, crdOn = { true }, crdFlow = { levers }, log = {})
        layer.attach(CrpAttach(CrpKeyValueStore(read = { kv[it] }, writeSync = { k, v -> kv[k] = v }), "desktop-rn000001", { System.nanoTime() / 1_000_000 }, "1.0.600"))
    }

    @After fun tearDown() {
        if (::layer.isInitialized) runCatching { layer.close() }
        scope.cancel()
        runCatching { manager.transport?.disconnect() }
        if (::crd.isInitialized) crd.close()
        CrpProcessState.resetForTest()
    }

    private fun up() = layer.connection(server)?.state?.value is CrpState.Up

    @Test(timeout = 150_000) fun theConnectionIsBackAsSoonAsANewTransportIs() {
        layer.ensure(server)
        waitUntil(15_000, "the first connection") { up() }
        val took = List(4) {
            manager.lose()
            waitUntil(15_000, "the loss to be seen") { !up() }
            Thread.sleep(500)
            val next = crd.f.openRawSession()
            val t0 = System.nanoTime()
            manager.up(next)
            waitUntil(45_000, "the connection to be back") { up() }
            (System.nanoTime() - t0) / 1_000_000
        }
        println("crd is back ${took}ms after the new transport took place")   // backoffs: 5, 10, 20, 40 s
        assertTrue(took.all { it < 2_000 }, "$took")
    }
}
