package com.clauderemote.connection

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SshServer
import com.clauderemote.session.BudgetFixture
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ConnectionRegistry
import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecSessionProvider
import com.clauderemote.session.service.PooledRemoteExec
import com.clauderemote.session.service.UngatedExecChannels
import com.clauderemote.session.service.execReadWithWatchdog
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.util.FileLogger
import com.jcraft.jsch.FakeSession
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.ScriptedOpenExecChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** B7: one line per SSH channel the server confirmed, with its reason and place and never the command ([ChannelMeter]). */
class ChannelMeterTest {
    private val savedLog = FileLogger.platformLog
    private val log = CopyOnWriteArrayList<String>()
    private val lines get() = log.filter { it.startsWith("SshChannel: ") }.map { it.removePrefix("SshChannel: ") }
    private val secret = "echo hunter2-SECRET"

    @BeforeTest fun setUp() {
        CommFlags.resetForTest(); ChannelOpen.resetForTest()
        FileLogger.platformLog = { _, tag, message, _ -> log += "$tag: $message" }
    }

    @AfterTest fun tearDown() {
        FileLogger.platformLog = savedLog
        ChannelOpen.resetForTest(); CommFlags.resetForTest()
    }

    /**
     * The line goes out after the caller's countdown, on the opener's thread: the lines of two channels opened one after the
     * other may come in either order, so compare their [reasons] and not their places.
     */
    private fun awaitLines(n: Int): List<String> {
        val end = System.currentTimeMillis() + 5_000
        while (lines.size < n && System.currentTimeMillis() < end) Thread.sleep(5)
        Thread.sleep(50)
        assertEquals(n, lines.size, "$lines")
        return lines
    }

    private fun reasons(got: List<String>) = got.map { it.substringAfter("why=").substringBefore(' ') }.sorted()

    private fun session(failure: String? = null, openMs: Long = 0): FakeSession {
        lateinit var s: FakeSession
        s = FakeSession { _ -> ScriptedOpenExecChannel(s, openMs, failure) }
        return s
    }

    private fun open(s: FakeSession) = s.openChannel("exec").also { (it as com.jcraft.jsch.ChannelExec).setCommand(secret) }

    private fun registry(s: FakeSession, routed: Boolean): ConnectionRegistry {
        val storage = ServerStorage(FakeKeyValueStore())
        val server = SshServer(id = "srv", name = "box", host = "127.0.0.1", port = 1, username = "u")
        val tabs = TabManager()
        tabs.addTab(ClaudeSession(id = "t1", server = server, folder = "/w", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
            tmuxSessionName = "claude-server-t1", connectionType = ConnectionType.SSH))
        return ConnectionRegistry(storage, tabs).also { r ->
            r.putSsh("t1", BudgetFixture.connectedManager(storage, s))
            if (routed) {
                r.execSessions = object : ExecSessionProvider {
                    override fun session(serverId: String) = s
                    override suspend fun await(serverId: String, ms: Long) = s
                }
                r.remoteExec = PooledRemoteExec(UngatedExecChannels { s })
                CommFlags.set(CommFlags.Raw(exec = true))
            } else CommFlags.set(CommFlags.Raw(exec = false))
        }
    }

    @Test fun aBareConnectAndAnOpenThroughChannelOpenEachWriteOneLine() {
        val s = session()
        ChannelMeter.connect(open(s), 1_000, "status")
        ChannelOpen.connect(open(s), 1_000, ChannelUse("streamd"))
        val (a, b) = awaitLines(2)
        val at = "ChannelMeterTest.aBareConnectAndAnOpenThroughChannelOpenEachWriteOneLine"
        assertTrue(Regex("opened exec why=status at=$at:\\d+ host=fake-host( \\(and \\d+ by logship\\))?").matches(a), a)
        assertTrue(Regex("opened exec why=streamd at=$at:\\d+ host=fake-host").matches(b), b)
    }

    @Test fun aRefusedOpenWritesNoLineAndStillThrows() {
        val s = session("channel is not opened.")
        assertFailsWith<JSchException> { ChannelMeter.connect(open(s), 1_000, "status") }
        assertFailsWith<JSchException> { ChannelOpen.connect(open(s), 1_000, ChannelUse("status")) }
        awaitLines(0)
    }

    /** The server confirmed the channel; only the exec request in it was not answered: sshd counts it, so do we. */
    @Test fun aConfirmedChannelWhoseRequestTimedOutIsCounted() {
        val s = session("channel request: timeout")
        assertFailsWith<JSchException> { ChannelMeter.connect(open(s), 1_000, "bare") }
        assertFailsWith<JSchException> { ChannelOpen.connect(open(s), 1_000, ChannelUse("detached")) }
        assertEquals(listOf("bare", "detached"), awaitLines(2).map { it.substringAfter("why=").substringBefore(' ') })
    }

    @Test fun anOpenConfirmedAfterItsCallerGaveUpIsCountedAsLate() {
        ChannelOpen.tuning = ChannelOpen.Tuning(minOpenLanMs = 10)
        assertFailsWith<JSchException> { ChannelOpen.connect(open(session(openMs = 400)), 100, ChannelUse("status")) }
        assertTrue(" late" in awaitLines(1).single(), "$lines")
    }

    /** Through every layer of the registry the line names the caller of the registry, also after it was resumed. */
    @Test fun anExecNamesItsCallerAndItsTagOrKind() = runBlocking {
        for (routed in listOf(true, false)) {
            log.clear()
            val r = registry(session(), routed)
            withContext(Dispatchers.Default) { delay(5) }
            r.execRun("srv", secret)
            r.execRun("srv", secret, tag = "health", kind = ExecKind.POLL)
            r.execRead("srv", secret, kind = ExecKind.POLL)
            r.execRead("srv", secret, tag = "git.status")
            r.execOnTab("srv", secret, 5_000)
            val got = awaitLines(5)
            assertEquals(listOf("exec-poll", "exec-short", "exec-tab", "git.status", "health"), reasons(got), "routed=$routed")
            for (l in got) assertTrue("at=ChannelMeterTest.anExecNamesItsCallerAndItsTagOrKind:" in l, "routed=$routed $l")
        }
    }

    @Test fun aDirectRemoteExecAndAWatchdogReadNameTheirCaller() = runBlocking {
        val s = session()
        PooledRemoteExec(UngatedExecChannels { s }).run("srv", secret)
        execReadWithWatchdog(s, secret)
        val got = awaitLines(2)
        for (l in got) assertTrue("at=ChannelMeterTest.aDirectRemoteExecAndAWatchdogReadNameTheirCaller:" in l, l)
        assertEquals(listOf("exec-short", "read"), reasons(got))
    }

    /** The shell of a tab: who connected it (a launch, a reconnect, an ET carrier) is the frame that called the manager. */
    @Test fun aShellNamesWhoConnectedItsManager() = runBlocking {
        lateinit var s: FakeSession
        s = FakeSession { type -> assertEquals("shell", type); com.jcraft.jsch.ScriptedOpenShellChannel(s) }
        val storage = ServerStorage(FakeKeyValueStore())
        val server = SshServer(id = "srv", name = "box", host = "127.0.0.1", port = 1, username = "u")
        val pool = ServerTransportPool(storage).also { BudgetFixture.injectTransport(it, s, shells = 0) }
        val m = SshManager(storage, transportPool = pool)
        try {
            m.connect(server, onOutput = {}, onConnectionLost = {})
            val l = awaitLines(1).single()
            assertTrue(Regex("opened shell why=shell at=ChannelMeterTest\\.aShellNamesWhoConnectedItsManager:\\d+ host=fake-host( \\(and \\d+ by logship\\))?").matches(l), l)
        } finally {
            m.disconnect()
        }
    }

    @Test fun noCommandEverReachesTheLine() = runBlocking {
        val s = session()
        ChannelMeter.connect(open(s), 1_000, secret)          // a command passed as the reason by mistake
        ChannelOpen.connect(open(s), 1_000, ChannelUse("a\nb"))
        registry(s, routed = true).execRun("srv", secret, stdin = secret.toByteArray())
        val got = awaitLines(3)
        assertTrue(got.none { "SECRET" in it || "echo" in it || '\n' in it }, "$got")
        assertEquals(listOf("?", "?", "exec-short"), reasons(got))
    }

    /** The shipper's channel writes no line (the line would be the next thing to ship, for ever); it is counted into the next one. */
    @Test fun theLogShippersOwnChannelsAreCountedIntoTheNextLine() {
        val s = session()
        ChannelMeter.connect(open(s), 1_000, "drain")   // takes what an earlier test of this JVM left
        repeat(2) { ChannelMeter.connect(open(s), 1_000, ChannelMeter.LOGSHIP) }
        awaitLines(1)
        ChannelMeter.connect(open(s), 1_000, "status")
        ChannelMeter.connect(open(s), 1_000, "status")
        val (_, a, b) = awaitLines(3)
        assertTrue(a.endsWith(" (and 2 by logship)"), a)
        assertTrue("logship" !in b, b)
    }

    /** ... through the real shipper of the orchestrator too. */
    @Test fun aFlushOfTheLogShipperWritesNoLine() = runBlocking {
        val s = session()
        val storage = ServerStorage(FakeKeyValueStore())
        val server = SshServer(id = "srv", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
        storage.addServer(server)
        val tabs = TabManager()
        val o = com.clauderemote.session.SessionOrchestrator(storage, tabs)
        try {
            tabs.addTab(ClaudeSession(id = "t1", server = server, folder = "/w", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
                tmuxSessionName = "claude-server-t1", connectionType = ConnectionType.SSH))
            CommFlags.set(CommFlags.Raw(exec = false))
            o.connectionRegistry.putSsh("t1", BudgetFixture.connectedManager(storage, s))
            assertTrue(o.shipLogChunk("cat >/dev/null", "line\n".toByteArray()))
            assertEquals(emptyList(), lines.filter { "shipLogChunk" in it || "exec-short" in it })
        } finally {
            o.shutdownForTest()
        }
    }
}
