package com.clauderemote.session

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.StatusService
import com.clauderemote.session.service.TerminalIOService
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** B7 batch 1: the output path of a tab's terminal, taken out of `connectSsh` so that another source can feed it. */
class TerminalEmitterTest {
    private val storage = ServerStorage(FakeKeyValueStore())
    private val tabs = TabManager()
    private val server = SshServer(id = "srv", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private lateinit var o: SessionOrchestrator
    private val shown = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()

    @BeforeTest fun setUp() {
        CommFlags.resetForTest()
        storage.addServer(server)
        o = SessionOrchestrator(storage, tabs)
        o.onTerminalOutput = { sid, text -> shown += sid to text }
    }

    @AfterTest fun tearDown() {
        o.shutdownForTest()
        CommFlags.resetForTest()
    }

    private fun tab(id: String) = ClaudeSession(
        id = id, server = server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
        tmuxSessionName = "claude-server-$id", connectionType = ConnectionType.SSH, status = SessionStatus.ACTIVE,
    ).also { tabs.addTab(it); service<TerminalIOService>("terminalIO").initBuffer(id) }

    private fun <V> service(name: String): V {
        @Suppress("UNCHECKED_CAST")
        return SessionOrchestrator::class.java.getDeclaredField(name).also { it.isAccessible = true }.get(o) as V
    }

    @Test fun everyTabIsBufferedAndOnlyTheActiveOneIsShown() {
        val a = tab("a"); val b = tab("b")
        val emitA = o.terminalEmitter(a); val emitB = o.terminalEmitter(b)
        tabs.switchTab("a")
        emitA("one"); emitB("two")
        tabs.switchTab("b")
        emitA("three"); emitB("four")
        assertEquals(listOf("a" to "one", "b" to "four"), shown.toList())
        val io = service<TerminalIOService>("terminalIO")
        assertEquals("onethree", io.getBuffer("a"))
        assertEquals("twofour", io.getBuffer("b"))
    }

    /** The statusline is read from the first chunk of a connect, not from the chunks of a burst, and again once it calmed down. */
    @Test fun theStatuslineIsReadOutsideOfABurstAndEachConnectHasItsOwnBurst() {
        val status = service<StatusService>("statusService")
        val s = tab("a")
        // a pause of the machine between the two chunks ends the burst for real: then the round proves nothing, take another
        repeat(20) {
            val emit = o.terminalEmitter(s)
            emit(IDLE)
            assertEquals(SessionActivity.WAITING_FOR_INPUT, status.currentActivity("a"), "the first chunk of a connect is read")
            val t0 = System.nanoTime()
            emit(WORKING)
            val during = status.currentActivity("a")
            if ((System.nanoTime() - t0) / 1_000_000 < 40 && during == SessionActivity.WAITING_FOR_INPUT) {
                Thread.sleep(250)
                emit(" ")
                assertEquals(SessionActivity.WORKING, status.currentActivity("a"), "after the burst")
                emit("\n$IDLE")
                o.terminalEmitter(s)(" ")
                assertEquals(SessionActivity.WAITING_FOR_INPUT, status.currentActivity("a"), "a new connect starts without the old one's burst")
                return
            }
            Thread.sleep(250)
        }
        kotlin.test.fail("a chunk right behind another was always read")
    }

    /** The wiring: what the shell of a (re)connected tab says goes through its emitter to the buffer and the shown emulator. */
    @Test fun theShellOfAConnectedTabFeedsItsEmitter() = kotlinx.coroutines.runBlocking {
        val s = tab("a")
        tabs.switchTab("a")
        tabs.updateTabStatus("a", SessionStatus.DISCONNECTED)
        o.execEnsureHook = { }
        o.tmuxCommandSeam = { _, _, _ -> true }
        val said = java.io.PipedOutputStream()
        val out = java.io.PipedInputStream(said)
        lateinit var fake: com.jcraft.jsch.FakeSession
        fake = com.jcraft.jsch.FakeSession { type ->
            if (type == "shell") com.jcraft.jsch.ScriptedOpenShellChannel(fake, out) else throw com.jcraft.jsch.JSchException("no $type in this test")
        }
        BudgetFixture.injectTransport(o.connectionRegistry.transportPool(server.id), fake, shells = 0)
        said.write("hello from the shell u@box:~\$ ".toByteArray()); said.flush()
        kotlinx.coroutines.withTimeout(60_000) { o.reconnectSession(s.id) }
        assertEquals(true, "hello from the shell" in service<TerminalIOService>("terminalIO").getBuffer("a"), "in the buffer")
        assertEquals(true, shown.any { it.first == "a" && "hello from the shell" in it.second }, "and on the screen: $shown")
    }

    private companion object {
        const val IDLE = "wk:10%(1d) |  session:1m "
        const val WORKING = "wk:10%(1d) | thinking | session:1m "
    }
}
