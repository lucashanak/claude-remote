package com.clauderemote.integration

import com.clauderemote.connection.HostKeyLinks
import com.clauderemote.connection.HostKeyPins
import com.clauderemote.connection.PinnedHostKey
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ConnectionRegistry
import com.clauderemote.session.service.PooledExecTransportManager
import com.clauderemote.session.service.PooledRemoteExec
import com.clauderemote.session.service.UngatedExecChannels
import com.clauderemote.session.service.crp.pair.NetSent
import com.clauderemote.session.service.crp.pair.SshNetExec
import com.clauderemote.storage.ServerStorage
import com.jcraft.jsch.Session
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The app's own [SshNetExec] over a real sshd: a command goes only over a connection made under the key it is meant for. */
class SshNetExecIntegrationTest {
    private lateinit var f: SshdFixture
    private lateinit var registry: ConnectionRegistry
    private val sessions = ArrayList<Session>()

    /** What the registry finds as the server's exec transport. */
    private var now: () -> Session? = { null }
    private val net by lazy { SshNetExec(registry) }
    private val id get() = f.server.id
    private val ran get() = File(f.home, "ran").readTextOrEmpty()

    @Before fun boot() {
        CommFlags.resetForTest()
        f = SshdFixture.start()
        registry = ConnectionRegistry(ServerStorage(InMemoryKeyValueStore()), TabManager())
        val channels = UngatedExecChannels { now() }
        registry.execSessions = PooledExecTransportManager { now() }
        registry.execChannels = channels
        registry.remoteExec = PooledRemoteExec(channels)
    }

    @After fun shutdown() {
        CommFlags.resetForTest()
        sessions.forEach { runCatching { it.disconnect() } }
        if (::f.isInitialized) f.close()
        HostKeyPins.clearBlocks()
    }

    private fun connect(): Session = f.openRawSession().also { sessions += it }
    private fun serverKey() = f.publicHostKey().let { PinnedHostKey(it.first, it.second).fingerprint }
    private fun run(key: String, cmd: String, stdin: String? = null) = runBlocking { net.run(id, key, cmd, stdin?.toByteArray(), 10_000) }

    @Test
    fun aCommandGoesOverTheConnectionOfTheComparedKey() {
        val s = connect()
        now = { s }
        assertEquals(serverKey(), HostKeyLinks.fingerprintOf(s), "the key the Session names is the one sshd has")
        val sent = assertIs<NetSent.Answered>(run(serverKey(), "cat; exit 3", "hello"))
        assertEquals("hello" to 3, sent.result.stdout to sent.result.exitStatus)
        assertEquals(serverKey(), sent.hostKey)
    }

    /** The server's key was replaced and accepted, but the connection made before lives on. */
    @Test
    fun anOldConnectionUnderAnotherKeyGetsNothing() {
        val old = connect()
        now = { old }
        val before = serverKey()
        f.replaceHostKey()
        val accepted = serverKey()
        assertTrue(old.isConnected)
        val opened = f.sessionChannelOpens()
        assertSame(NetSent.OtherHostKey, run(accepted, "echo x >> ran"))
        Thread.sleep(300)
        assertEquals("", ran)
        assertEquals(opened, f.sessionChannelOpens(), "not even a channel was opened")
        assertEquals(before, assertIs<NetSent.Answered>(run(before, "true")).hostKey, "the key comes from the Session, not from the saved one")
        val new = connect()
        now = { new }
        assertEquals(accepted, assertIs<NetSent.Answered>(run(accepted, "echo x >> ran")).hostKey)
        assertEquals("x\n", ran)
    }

    @Test
    fun withoutAConnectionThereIsNoRoute() {
        assertSame(NetSent.NoRoute, run("SHA256:any", "true"))
    }

    /** Only "nothing was sent" is no route. After any other failure the command may have run. */
    @Test
    fun aCommandThatMayHaveRunIsNotReportedAsNoRoute() {
        val s = connect()
        now = { s }
        val e = kotlin.test.assertFailsWith<com.clauderemote.session.service.ExecUnavailable> {
            runBlocking { net.run(id, serverKey(), "echo x >> ran; sleep 20", null, 1_500) }
        }
        assertEquals(com.clauderemote.session.service.ExecUnavailableReason.TIMEOUT, e.reason)
        assertEquals("x\n", ran)
    }

    // ---- settle -------------------------------------------------------------------------------------------------------------

    private fun settle(key: String, dev: String = "phone", closeAll: suspend (String, com.clauderemote.session.service.crp.pair.SettleExec) -> Boolean) =
        runBlocking { net.settle(id, key, dev, closeAll) }

    @Test
    fun settlingSaysWhichServerClosedEverything() {
        val s = connect()
        now = { s }
        assertEquals(serverKey(), settle(serverKey()) { dev, exec ->
            exec.run("echo $dev >> ran", null, 5_000).exitStatus == 0 && exec.run("echo again >> ran", null, 5_000).exitStatus == 0
        })
        assertEquals("phone\nagain\n", ran)
        assertNull(settle(serverKey()) { _, exec -> exec.run("exit 1", null, 5_000).exitStatus == 0 }, "not everything was closed")
        assertNull(settle(serverKey()) { _, _ -> true }, "nobody was asked")
    }

    @Test
    fun settlingNeverAsksAnotherMachineOrTwoConnections() {
        val old = connect()
        now = { old }
        f.replaceHostKey()
        assertNull(settle(serverKey()) { _, exec -> exec.run("echo x >> ran", null, 5_000); true })
        val a = connect()
        val b = connect()
        now = { a }
        assertNull(settle(serverKey()) { _, exec ->
            exec.run("echo a >> ran", null, 5_000)
            now = { b }
            exec.run("echo b >> ran", null, 5_000)
            true
        })
        assertEquals("a\n", ran, "neither the old connection nor the second one was used")
        now = { null }
        assertNull(settle(serverKey()) { _, exec -> exec.run("true", null, 5_000); true })
    }
}
