package com.clauderemote.session

import com.clauderemote.session.service.crp.path.pairing
import com.clauderemote.connection.PinnedHostKey
import com.clauderemote.connection.SshSessionHelper
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.crp.FakeAttemptStore
import com.clauderemote.session.service.crp.layer.CrpNet
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crp.pair.ComparedWith
import com.clauderemote.session.service.crp.pair.DeviceKeyState
import com.clauderemote.session.service.crp.pair.MemoryKeys
import com.clauderemote.session.service.crp.pair.NetPaired
import com.clauderemote.session.service.crp.pair.PairingRecord
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.ui.stillPaired
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The pairing service in the orchestrator: one over the pairings the running connections use, and told of what happens outside its screen. */
class NetPairingWiringTest {
    private val server = SshServer(id = "wired", name = "box", host = "10.0.0.5", username = "u")
    private val servers = ServerStorage(FakeKeyValueStore()).also { it.addServer(server) }
    private val keys = MemoryKeys().also { it.create() }
    private val made = ArrayList<SessionOrchestrator>()

    @BeforeTest fun setUp() { CommFlags.resetForTest(); CrpProcessState.resetForTest() }
    @AfterTest fun tearDown() {
        made.forEach { it.shutdownForTest() }
        SshSessionHelper.execChannelsProvider = null; SshSessionHelper.liveSessionProvider = null; SshSessionHelper.fallbackRunner = null
        CommFlags.resetForTest(); CrpProcessState.resetForTest()
    }

    private fun orchestrator() = SessionOrchestrator(servers, TabManager()).also { made += it }
    private fun SessionOrchestrator.attach() =
        attachCrp(FakeAttemptStore(), "install-1", { 0L }, "1", CrpNet(servers.prefs, "install-1", keys) { servers.hostKeys.saved(it)?.fingerprint })

    private fun trusted(): String {
        servers.hostKeys.accept(server.id, server.name, "10.0.0.5:22", PinnedHostKey("ssh-ed25519", "AAAAC3NzaC1lZDI1NTE5AAAAIAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"))
        return servers.hostKeys.saved(server.id)!!.fingerprint
    }

    private fun changes() = CrpProcessState.path(server.id, true).changes.value
    private fun until(what: String, cond: suspend () -> Boolean) = runBlocking {
        try { withTimeout(10_000) { while (!cond()) delay(5) } } catch (_: kotlinx.coroutines.TimeoutCancellationException) { error("never: $what") }
    }

    @Test fun oneServiceForEachOrchestratorOverItsOwnLayer() {
        val a = orchestrator()
        assertNull(a.netPairing, "nothing before the platform has given its part")
        a.attach()
        val service = assertNotNull(a.netPairing); val commands = assertNotNull(a.netCommands)
        a.attach()
        assertSame(service, a.netPairing); assertSame(commands, a.netCommands)
        assertSame(a.connectionRegistry.crp!!.paths.state(server.id), service.path(server.id))
        val b = orchestrator().also { it.attach() }
        assertNotSame(service, b.netPairing)
    }

    @Test fun aDeletedServerLosesItsPairingAndTheConnectionIsTold() {
        val o = orchestrator().also { it.attach() }
        val ssh = trusted()
        val own = (keys.state as DeviceKeyState.Ready).pin
        val records = o.connectionRegistry.crp!!.net!!.records
        assertTrue(records.save(PairingRecord(server.id, ssh, "c5".repeat(32), "10.0.0.5:8443", records.dev(server.id), own, true, ComparedWith.CONSOLE, 1), records.changes(server.id)))
        runBlocking {
            assertEquals(NetPaired.YES, o.netPairing!!.state(server.id).paired)
            assertTrue(stillPaired(o.netPairing, server.id)); assertFalse(stillPaired(o.netPairing, "another")); assertFalse(stillPaired(null, server.id))
        }
        val before = changes()
        servers.deleteServer(server.id)
        o.forgetPairing(server.id)
        until("forgotten") { records.paired(server.id, keys.state) == null }
        until("told") { changes() > before }
    }

    /** Neither is the server's word against the pairing: a rest here would end the direct connection with every save of the server. */
    @Test fun aSavedServerDoesNotMakeTheDirectPathRest() {
        val o = orchestrator().also { it.attach() }
        val records = o.connectionRegistry.crp!!.net!!.records
        val record = PairingRecord(server.id, trusted(), "c5".repeat(32), "10.0.0.5:8443", records.dev(server.id), (keys.state as DeviceKeyState.Ready).pin, true, ComparedWith.CONSOLE, 1)
        assertTrue(records.save(record, records.changes(server.id)))
        for (call in listOf({ o.recheckPairing(server.id) }, { o.reconnectAfterHostKey(server.id) })) {
            val before = changes()
            call()
            until("told") { changes() > before }
            assertEquals(0L, CrpProcessState.path(server.id, true).waitMs(record.pairing(), 0L))
        }
    }

    @Test fun aTrustedKeyAndASavedServerMakeTheConnectionLookAtThePairingAgain() {
        val o = orchestrator().also { it.attach() }
        for ((what, call) in listOf<Pair<String, () -> Unit>>("trust" to { o.reconnectAfterHostKey(server.id) }, "save" to { o.recheckPairing(server.id) })) {
            val before = changes()
            call()
            until(what) { changes() > before }
        }
    }


}
