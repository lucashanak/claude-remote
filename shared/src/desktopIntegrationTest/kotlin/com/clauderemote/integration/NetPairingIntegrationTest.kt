package com.clauderemote.integration

import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import com.clauderemote.session.service.crp.pair.NetCommands
import com.clauderemote.connection.HostKeyLinks
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ConnectionRegistry
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import com.clauderemote.session.service.PooledExecTransportManager
import com.clauderemote.session.service.PooledRemoteExec
import com.clauderemote.session.service.UngatedExecChannels
import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.pair.ComparedWith
import com.clauderemote.session.service.crp.pair.DeviceKeyState
import com.clauderemote.session.service.crp.pair.FileDeviceKeys
import com.clauderemote.session.service.crp.pair.HeldDeviceKeys
import com.clauderemote.session.service.crp.pair.KeyFail
import com.clauderemote.session.service.crp.pair.NetAction
import com.clauderemote.session.service.crp.pair.NetAdmin
import com.clauderemote.session.service.crp.pair.NetAnswer
import com.clauderemote.session.service.crp.pair.NetDevice
import com.clauderemote.session.service.crp.pair.NetExec
import com.clauderemote.session.service.crp.pair.NetPaired
import com.clauderemote.session.service.crp.pair.NetPairingService
import com.clauderemote.session.service.crp.pair.NetReason
import com.clauderemote.session.service.crp.pair.NetResult
import com.clauderemote.session.service.crp.pair.NetSaved
import com.clauderemote.session.service.crp.pair.PairEnd
import com.clauderemote.session.service.crp.pair.PairQuestions
import com.clauderemote.session.service.crp.pair.PairingCheck
import com.clauderemote.session.service.crp.pair.PairingRecord
import com.clauderemote.session.service.crp.pair.PairingStore
import com.clauderemote.session.service.crp.pair.SshNetExec
import com.clauderemote.session.service.crp.path.NetPathControl
import com.clauderemote.session.service.crp.path.NetPathState
import com.clauderemote.session.service.crp.path.NetPathWhy
import com.clauderemote.session.service.crp.path.PathCrpTransport
import com.clauderemote.storage.ServerStorage
import com.jcraft.jsch.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * [NetPairingService] as the screen will use it: over the app's own [SshNetExec] and a real sshd against the real crd (`CRD_BIN`),
 * whose network entry then lets the paired device in, or not.
 */
class NetPairingIntegrationTest {
    private lateinit var crd: CrdFixture
    private lateinit var ssh: Session
    private lateinit var registry: ConnectionRegistry
    private val at = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { "127.0.0.1:${it.localPort}" }

    @Before fun setUp() {
        CommFlags.resetForTest()
        crd = CrdFixture.start()
        ssh = crd.f.openRawSession()
        registry = ConnectionRegistry(ServerStorage(InMemoryKeyValueStore()), TabManager())
        val channels = UngatedExecChannels { ssh }
        registry.execSessions = PooledExecTransportManager { ssh }
        registry.execChannels = channels
        registry.remoteExec = PooledRemoteExec(channels)
    }

    @After fun tearDown() {
        if (::ssh.isInitialized) runCatching { ssh.disconnect() }
        if (::crd.isInitialized) crd.close()
        CommFlags.resetForTest()
    }

    private fun case(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(170_000) { block() } }

    /** One phone or computer: its files outlive [start], which is the app started again. One app pairs with a server once at a time, so each has ids of its own. */
    private inner class Device(val name: String, val server: String = "s-$name", private val install: String = "install-1") {
        val prefs = InMemoryKeyValueStore()
        val keyFile = File(crd.f.root, "devices/$name/net-device.key")
        val told = CopyOnWriteArrayList<String>()
        val asked = CopyOnWriteArrayList<String>()
        val sent = CopyOnWriteArrayList<String>()
        var replaces = false

        /** Runs once the server has done the n-th command and before its answer arrives. */
        var arrived: suspend (n: Int, cmd: String) -> Unit = { _, _ -> }
        /** Runs before the n-th command is sent. */
        var leaves: suspend (n: Int, cmd: String) -> Unit = { _, _ -> }
        private val sshNow = { _: String -> HostKeyLinks.fingerprintOf(ssh) }
        private val exec = SshNetExec(registry).let { real ->
            NetExec { serverId, hostKey, cmd, stdin, totalMs ->
                val n = synchronized(sent) { sent += cmd.removePrefix(NetAdmin.CRD + " net ").substringBefore(' '); sent.size }
                leaves(n, sent[n - 1])
                real.run(serverId, hostKey, cmd, stdin, totalMs).also { arrived(n, sent[n - 1]) }
            }
        }
        private val path = object : NetPathControl {
            override fun state(serverId: String) = MutableStateFlow(NetPathState(null, NetPathWhy.NONE, 0))
            override suspend fun recheck(serverId: String, denied: Boolean) { told += if (denied) "denied" else "recheck" }
            override suspend fun reconnect(serverId: String) { told += "reconnect ${PairingStore(prefs, install, sshNow).dev(serverId)}" }
            override suspend fun userDecided(serverId: String) { told += "decided" }
        }
        val ask = object : PairQuestions {
            override suspend fun compared(fingerprint: String): ComparedWith { asked += "compared"; return ComparedWith.CONSOLE }
            override suspend fun newKey(why: KeyFail) = false
            override suspend fun name(name: String): String? = null
            override suspend fun replacesOld(old: NetDevice): Boolean { asked += "replaces ${old.name}"; return replaces }
            override suspend fun pairAnyway(now: NetAnswer): Boolean { asked += "anyway"; return true }
        }
        lateinit var app: NetPairingService

        init { start() }

        fun start() {
            app = NetPairingService(HeldDeviceKeys(FileDeviceKeys(keyFile.toPath())), PairingStore(prefs, install, sshNow), sshNow, exec, path, log = {})
        }

        suspend fun pair() = app.pair(server, name, ask)
        suspend fun paired(): PairingRecord = assertIs<PairEnd.Paired>(pair()).record
        suspend fun record() = app.state(server).record
        suspend fun list() = app.devices(server)!!
        fun pin() = (FileDeviceKeys(keyFile.toPath()).read() as DeviceKeyState.Ready).pin
        fun compare() = app.compared(server, sshNow(server)!!, ComparedWith.CONSOLE)

        /** Whether crd's entry lets this device in with what it has saved. */
        suspend fun getsIn(): Boolean {
            val r = record() ?: return false
            val pipe = try {
                PathCrpTransport.direct(r, (FileDeviceKeys(keyFile.toPath()).read() as DeviceKeyState.Ready).identity).open()
            } catch (_: java.io.IOException) {
                return false
            }
            return try { pipe.read()?.take(4) == Crp.MAGIC.take(4) } catch (_: java.io.IOException) { false } finally { pipe.close() }
        }

        suspend fun awaitIn(want: Boolean) {
            val end = System.nanoTime() + 15_000_000_000
            while (getsIn() != want) { if (System.nanoTime() > end) fail("$name: in=${!want} for 15 s"); delay(100) }
        }
    }

    private suspend fun open(d: Device) {
        d.compare()
        assertEquals(NetResult.ON, d.app.serverOn(d.server, at, d.list().list)!!.answer.result)
    }

    @Test
    fun aWholeLifeFromTheScreen() = case {
        val a = Device("Pixel Ž 📱")
        assertNull(a.app.devices(a.server), "nothing goes without the comparison")
        assertTrue(a.sent.isEmpty())
        assertEquals(NetPaired.NO, a.app.state(a.server).paired)
        a.compare()
        assertEquals("closed crd-net.on", a.list().list.entry)
        assertEquals(NetReason.NOT_SET_UP, assertIs<PairEnd.Stopped>(a.pair()).answer.reason)
        assertTrue(a.told.isEmpty())
        open(a)
        val ra = a.paired()
        assertEquals(at to "install-1", ra.addr to ra.dev)
        assertEquals(listOf("decided", "recheck", "reconnect install-1"), a.told.toList())
        assertTrue(a.asked.isEmpty(), "compared once, before the first command: ${a.asked}")
        a.awaitIn(true)
        assertEquals(PairingCheck.HOLDS, a.list().check)

        // the second one was set up from the first: the same install id
        val b = Device("Second")
        val rb = b.paired()
        assertEquals(listOf("compared", "replaces Pixel Ž 📱"), b.asked.toList())
        assertTrue(rb.dev.startsWith("d-"))
        assertEquals(listOf("decided", "recheck", "reconnect ${rb.dev}"), b.told.toList())
        b.awaitIn(true); a.awaitIn(true)

        // switched off here: only this device stays away, the server knows nothing of it
        assertEquals(NetSaved.DONE, b.app.setOn(b.server, false))
        assertFalse(b.record()!!.on)
        assertEquals(NetSaved.DONE, b.app.setOn(b.server, true))
        b.told.clear()

        val listed = a.list().list.devices
        assertEquals(setOf("Pixel Ž 📱", "Second"), listed.map { it.name }.toSet())
        assertEquals(NetResult.REVOKED, a.app.revoke(a.server, listed.single { it.name == "Second" })!!.answer.result)
        b.awaitIn(false); a.awaitIn(true)
        assertEquals(PairingCheck.NOT_LISTED, b.list().check)
        assertEquals(listOf("denied"), b.told.toList())
        assertEquals(rb.dev, b.paired().dev, "it keeps its name")
        b.awaitIn(true)

        assertEquals(NetResult.OFF, a.app.serverOff(a.server)!!.answer.result)
        a.awaitIn(false)
        assertEquals("closed crd-net.off", a.list().list.entry)
        a.told.clear()
        assertEquals(NetResult.RESET, a.app.reset(a.server)!!.answer.result)
        assertEquals(listOf("denied"), a.told.toList())
        assertEquals(PairingCheck.OTHER_KEY, a.app.state(a.server).check)
        a.told.clear()
        assertEquals(PairingCheck.OTHER_KEY, a.list().check)
        assertEquals(listOf("denied"), a.told.toList())
        assertTrue(a.app.forget(a.server))
        assertEquals(NetPaired.NO, a.app.state(a.server).paired)
        assertNull(a.app.devices(a.server))
    }

    /** The answer of every command of a pairing that changes its name is lost once, and then twice in a row. */
    @Test
    fun lostAnswers() = case {
        val first = Device("First")
        open(first)
        first.paired()
        for (twice in listOf(false, true)) for (lost in 1..3) {
            val d = Device("lost-$lost-$twice")
            d.arrived = { n, _ -> if (n == lost || (twice && n == lost + 1)) throw ExecUnavailable(ExecUnavailableReason.IO) }
            val end = d.pair()
            d.arrived = { _, _ -> }
            if (end !is PairEnd.Paired) {
                assertEquals(NetAction.UNKNOWN, assertIs<PairEnd.Stopped>(end).answer.action, "$lost $twice")
                assertNull(d.record())
                assertTrue(d.told.isEmpty(), "$lost $twice: ${d.told}")
                assertIs<PairEnd.Paired>(d.pair(), "and it can be run again")
            }
            val r = d.record()!!
            assertEquals(listOf("decided", "recheck", "reconnect ${r.dev}"), d.told.toList(), "$lost $twice")
            assertEquals(r.dev, d.list().list.devices.single { it.pin == d.pin() }.dev, "the name here is the one there")
            assertEquals(PairingCheck.HOLDS, d.list().check)
            d.awaitIn(true)
        }
        first.awaitIn(true)
    }

    /** The app dies when the server has done the n-th command: nothing of the answer is left, and the next start pairs. */
    @Test
    fun theAppDiesInTheMiddle() = case {
        val first = Device("First")
        open(first)
        first.paired()
        for (dies in 1..2) {
            val d = Device("dies-$dies")
            launch(Dispatchers.IO) {
                val self = coroutineContext.job
                d.arrived = { n, _ -> if (n == dies) { self.cancel(); awaitCancellation() } }
                d.pair()
            }.join()
            assertEquals(dies, d.sent.size)
            assertEquals(NetPaired.NO, d.app.state(d.server).paired)
            assertTrue(d.told.isEmpty())
            d.arrived = { _, _ -> }
            d.start()
            assertFalse(d.app.state(d.server).running)
            val r = d.paired()
            assertEquals(r.dev, d.list().list.devices.single { it.pin == d.pin() }.dev)
            assertEquals("reconnect ${r.dev}", d.told.last())
            d.awaitIn(true)
        }
        assertEquals(setOf("First", "dies-1", "dies-2"), first.list().list.devices.map { it.name }.toSet())
    }

    @Test
    fun twoAtOnce() = case {
        val first = Device("First")
        open(first)
        // one device, two screens
        val ends = listOf(1, 2).map { async(Dispatchers.IO) { first.pair() } }.awaitAll()
        assertEquals(1, ends.count { it is PairEnd.Paired }, "$ends")
        assertEquals(1, ends.count { it == PairEnd.AlreadyRunning }, "$ends")
        assertEquals(3, first.told.size)
        // two devices of the same install id
        repeat(4) { i ->
            val two = listOf("A$i", "B$i").map { Device(it, install = "inst-$i") }
            val both = two.map { d -> async(Dispatchers.IO) { d.pair() } }.awaitAll()
            assertTrue(both.all { it is PairEnd.Paired }, "$both")
            assertEquals(2, two.map { it.record()!!.dev }.toSet().size)
            for (d in two) { assertEquals(PairingCheck.HOLDS, d.list().check); d.awaitIn(true) }
        }
    }

    @Test
    fun switchedOffOrForgottenDuringThePairing() = case {
        val a = Device("A")
        open(a)
        a.paired()
        a.arrived = { _, cmd -> if (cmd == "pair") assertEquals(NetSaved.DONE, a.app.setOn(a.server, false)) }
        a.told.clear()
        assertEquals(PairEnd.Overtaken(sent = true), a.pair())
        assertFalse(a.record()!!.on)
        assertEquals(listOf("recheck"), a.told.toList())
        a.arrived = { _, cmd -> if (cmd == "pair") assertTrue(a.app.forget(a.server)) }
        assertEquals(PairEnd.Overtaken(sent = true), a.pair())
        assertNull(a.record())
        a.arrived = { _, _ -> }
        a.paired()
        a.awaitIn(true)

        // the server is closed during a pairing: that opens nothing
        val b = Device("B")
        b.arrived = { n, _ -> if (n == 1) { b.arrived = { _, _ -> }; assertEquals(NetResult.OFF, a.app.serverOff(a.server)!!.answer.result) } }
        b.paired()
        assertEquals("closed crd-net.off", b.list().list.entry)
        b.awaitIn(false)
    }

    /** Forgotten here while the question about the old phone is open, and then agreed to: the old phone keeps its access. */
    @Test
    fun forgottenWhileTheOldPhoneIsAskedAbout() = case {
        val old = Device("Old phone")
        open(old)
        old.paired(); old.awaitIn(true)
        val b = Device("New phone")
        b.replaces = true
        b.arrived = { n, _ -> if (n == 1) assertTrue(b.app.forget(b.server)) }
        assertEquals(PairEnd.Overtaken(sent = false), b.pair())
        assertEquals(listOf("replaces Old phone"), b.asked.drop(1))
        assertEquals(listOf("pair"), b.sent.toList())
        assertEquals(listOf("Old phone"), old.list().list.devices.map { it.name })
        old.awaitIn(true)
        // the key's file is deleted because it may have leaked: pairing again brings another key
        val pin = old.pin()
        assertTrue(old.keyFile.delete())
        old.replaces = true
        old.paired()
        assertTrue(old.pin() != pin)
        assertEquals(listOf(old.pin()), old.list().list.devices.map { it.pin })
        old.awaitIn(true)
    }

    /** The server does it and both answers are lost: the list read afterwards tells what this pairing is worth. */
    @Test
    fun aLostAnswerToRevokeOrResetStillTells() = case {
        val a = Device("A")
        open(a)
        for (reset in listOf(false, true)) {
            a.paired()
            assertEquals(PairingCheck.HOLDS, a.list().check)
            val own = a.list().list.devices.single()
            a.told.clear()
            a.arrived = { _, cmd -> if (cmd == "revoke" || cmd == "reset") throw ExecUnavailable(ExecUnavailableReason.IO) }
            val end = if (reset) a.app.reset(a.server) else a.app.revoke(a.server, own)
            a.arrived = { _, _ -> }
            assertEquals(NetResult.UNKNOWN, end!!.answer.result)
            assertEquals(if (reset) PairingCheck.OTHER_KEY else PairingCheck.NOT_LISTED, a.app.state(a.server).check)
            assertEquals(listOf("denied"), a.told.toList())
        }
    }

    /** The close overtakes an opening that hangs: before it reached crd, or with only its answer still on the way. Closed is closed. */
    @Test fun aCloseBesideAnOpeningEndsClosed() = case {
        val phone = Device("phone").also { it.compare() }
        val c = NetCommands(phone.app, this)
        suspend fun until(what: String, cond: (NetCommands.State) -> Boolean) {
            try { withTimeout(30_000) { while (!cond(c.state(phone.server))) delay(20) } } catch (_: kotlinx.coroutines.TimeoutCancellationException) { fail("never: $what ${c.state(phone.server)}") }
        }
        for (openFirst in listOf(true, false, true)) {
            c.refresh(phone.server); until("a list") { it.fresh }
            val held = CompletableDeferred<Unit>(); val gate = CompletableDeferred<Unit>()
            val hold: suspend (Int, String) -> Unit = { _, cmd -> if (cmd == "on") { held.complete(Unit); gate.await() } }
            phone.arrived = if (openFirst) hold else { _, _ -> }
            phone.leaves = if (openFirst) { _, _ -> } else hold
            assertTrue(c.on(phone.server, at, c.state(phone.server).list!!.list))
            held.await()
            assertTrue(c.off(phone.server))
            until("closed") { it.running == null && it.done != null }
            assertEquals(NetResult.OFF, c.state(phone.server).done!!.outcome!!.answer.result)
            val lists = phone.sent.count { it == "list" }
            gate.complete(Unit)
            until("the opening has ended") { phone.sent.count { s -> s == "list" } > lists && it.reading == 0 }
            assertEquals(NetResult.OFF, c.state(phone.server).done!!.outcome!!.answer.result, "$openFirst")
            assertEquals("closed crd-net.off", c.state(phone.server).list!!.list.entry, "$openFirst")
            assertEquals("closed crd-net.off", phone.list().list.entry, "$openFirst")
        }
    }

    /** The server cannot write the switch while the opening is on its way: the close fails, and the port opens after all. */
    @Test fun aCloseThatFailsLeavesTheOpeningOnTheScreen() = case {
        val phone = Device("phone").also { it.compare() }
        val c = NetCommands(phone.app, this)
        suspend fun until(what: String, cond: (NetCommands.State) -> Boolean) {
            try { withTimeout(60_000) { while (!cond(c.state(phone.server))) delay(20) } } catch (_: kotlinx.coroutines.TimeoutCancellationException) { fail("never: $what ${c.state(phone.server)}") }
        }
        c.refresh(phone.server); until("a list") { it.fresh }
        val held = CompletableDeferred<Unit>(); val gate = CompletableDeferred<Unit>()
        phone.leaves = { _, cmd -> if (cmd == "on") { held.complete(Unit); gate.await() } }
        assertTrue(c.on(phone.server, at, c.state(phone.server).list!!.list))
        held.await()
        val dir = File(crd.f.home, ".claude-remote").toPath()
        val was = Files.getPosixFilePermissions(dir)
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            assertTrue(c.off(phone.server))
            until("the close has failed") { it.done?.kind == NetCommands.Kind.OFF && it.fresh }
        } finally { Files.setPosixFilePermissions(dir, was) }
        c.state(phone.server).let {
            assertFalse(it.done!!.outcome!!.answer.action == NetAction.DONE, "${it.done}")
            assertEquals(NetCommands.Kind.ON, it.running, "the opening is still on its way")
            assertFalse(File(crd.f.home, ".claude-remote/crd-net.off").exists())
        }
        gate.complete(Unit)
        until("the opening has ended") { it.running == null && it.done?.kind == NetCommands.Kind.ON && it.fresh }
        assertEquals(NetResult.ON, c.state(phone.server).done!!.outcome!!.answer.result)
        assertEquals("absent", c.state(phone.server).list!!.list.files["off"], "switched on, it waits for the first device")
        assertTrue(c.off(phone.server)); until("closed") { it.running == null && it.fresh && it.done?.kind == NetCommands.Kind.OFF }
        assertEquals(NetResult.OFF, c.state(phone.server).done!!.outcome!!.answer.result)
        assertEquals("closed crd-net.off", c.state(phone.server).list!!.list.entry)
    }
}
