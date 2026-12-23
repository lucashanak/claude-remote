package com.clauderemote.session

import com.clauderemote.connection.EtManager
import com.clauderemote.connection.MoshManager
import com.clauderemote.connection.SshManager
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.NotificationService
import com.clauderemote.session.service.TerminalIOService
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.jcraft.jsch.FakeSession
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * B7 batch 1: which of a tab's transports (ET, mosh, the SSH shell) is its terminal, for every caller that decides it, in
 * every combination of absent / dead / live transports and with the SSH shell being an ET carrier. Written against the code
 * BEFORE the order moved into `ConnectionRegistry.terminal`; the callers do not agree in every corner (a dead ET client left
 * in the registry, a live carrier) and those differences are pinned here too.
 */
class TerminalRouteOrderTest {
    private enum class T { NONE, DEAD, LIVE }

    private data class Case(val et: T, val mosh: T, val ssh: T, val carrier: Boolean) {
        val sshLive get() = ssh == T.LIVE
    }

    /** A carrier mark exists only together with an SSH shell ([com.clauderemote.session.service.ConnectionRegistry.putSsh]). */
    private val cases = T.entries.flatMap { et -> T.entries.flatMap { mosh -> T.entries.flatMap { ssh ->
        listOf(false, true).filter { !it || ssh != T.NONE }.map { Case(et, mosh, ssh, it) }
    } } }

    private val storage = ServerStorage(FakeKeyValueStore())
    private val tabs = TabManager()
    private val server = SshServer(id = "srv", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private lateinit var o: SessionOrchestrator

    @BeforeTest fun setUp() {
        CommFlags.resetForTest()
        storage.addServer(server)
        o = SessionOrchestrator(storage, tabs)
        tabs.addTab(ClaudeSession(
            id = "t1", server = server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
            tmuxSessionName = "claude-server-t1", connectionType = ConnectionType.SSH, status = SessionStatus.ACTIVE,
        ))
    }

    @AfterTest fun tearDown() {
        o.shutdownForTest()
        CommFlags.resetForTest()
    }

    private class FakeClient(private val alive: Boolean) : Process() {
        val typed = ByteArrayOutputStream()
        override fun getOutputStream(): OutputStream = typed
        override fun getInputStream(): InputStream = InputStream.nullInputStream()
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
        override fun waitFor() = 0
        override fun exitValue() = if (alive) throw IllegalThreadStateException() else 0
        override fun isAlive() = alive
        override fun destroy() {}
    }

    private fun set(target: Any, field: String, value: Any?) =
        target.javaClass.getDeclaredField(field).also { it.isAccessible = true }.set(target, value)

    private fun <V> service(name: String): V {
        @Suppress("UNCHECKED_CAST")
        return SessionOrchestrator::class.java.getDeclaredField(name).also { it.isAccessible = true }.get(o) as V
    }

    private fun hasLiveTransport(): Boolean =
        SessionOrchestrator::class.java.getDeclaredMethod("hasLiveTransport", String::class.java)
            .also { it.isAccessible = true }.invoke(o, "t1") as Boolean

    /** The transports of one [Case] in the registry of the tab, and what reached each of them. */
    private inner class Rig(c: Case) {
        private val etClient = if (c.et == T.NONE) null else FakeClient(c.et == T.LIVE)
        private val moshClient = if (c.mosh == T.NONE) null else FakeClient(c.mosh == T.LIVE)
        private val shellIn = ByteArrayOutputStream()
        val et = etClient?.let { p -> EtManager().also { set(it, "process", p) } }
        val mosh = moshClient?.let { p -> MoshManager().also { set(it, "process", p) } }
        val session = FakeSession(connected = c.sshLive)
        val ssh: SshManager? = if (c.ssh == T.NONE) null
            else BudgetFixture.connectedManager(storage, session).also { set(it, "outputStream", shellIn) }

        init {
            val r = o.connectionRegistry
            r.removeEt("t1"); r.removeMosh("t1"); r.removeSsh("t1")
            et?.let { r.putEt("t1", it) }
            mosh?.let { r.putMosh("t1", it) }
            ssh?.let { r.putSsh("t1", it, etCarrier = c.carrier) }
        }

        fun etGot() = etClient?.typed?.toString().orEmpty()

        /** Who got [text] (null = nobody): the SSH shell writes on its own scope, so a shell that should have it is waited for. */
        fun reached(text: String, expectShell: Boolean): String? {
            val end = System.currentTimeMillis() + 5_000
            while (expectShell && text !in shellIn.toString() && System.currentTimeMillis() < end) Thread.sleep(2)
            return listOfNotNull(
                "et".takeIf { text in etGot() }, "mosh".takeIf { text in moshClient?.typed?.toString().orEmpty() },
                "ssh".takeIf { text in shellIn.toString() },
            ).joinToString("+").ifEmpty { null }
        }
    }

    /** Input: the first LIVE one of ET, mosh, SSH; a carrier shell is never typed into. */
    private fun inputTarget(c: Case): String? = when {
        c.et == T.LIVE -> "et"
        c.mosh == T.LIVE -> "mosh"
        c.carrier -> null
        c.sshLive -> "ssh"
        else -> null
    }

    @Test fun inputGoesToTheFirstLiveOfEtMoshAndSshAndNeverToACarrier() {
        assertEquals(45, cases.size)
        for (c in cases) {
            val rig = Rig(c)
            val want = inputTarget(c)
            assertEquals(want != null, o.claudeControlForTest.canDeliverNow("t1"), "canDeliverNow $c")
            o.claudeControlForTest.sendClaudeCommand("t1", "text-1")
            assertEquals(want, rig.reached("text-1", want == "ssh"), "text $c")
            o.claudeControlForTest.sendBytes("t1", "raw-2".toByteArray())
            assertEquals(want, rig.reached("raw-2", want == "ssh"), "bytes $c")
        }
    }

    @Test fun aTabThatIsNotActiveTakesNoInputWhateverIsLive() {
        val rig = Rig(Case(T.LIVE, T.LIVE, T.LIVE, carrier = false))
        tabs.updateTabStatus("t1", SessionStatus.CONNECTING)
        o.claudeControlForTest.sendBytes("t1", "raw".toByteArray())
        assertEquals(null, rig.reached("raw", expectShell = false))
        assertTrue(o.claudeControlForTest.canDeliverNow("t1"), "a reply over exec only asks whether a transport is up")
    }

    /** A resize goes to a live ET client only; else to the SSH shell whatever it is (mosh, dead, a carrier, still connecting). */
    @Test fun aResizeGoesToALiveEtClientElseToTheShell() {
        val io = service<TerminalIOService>("terminalIO")
        for (c in cases) {
            val rig = Rig(c)
            io.resize("t1", 123, 45)
            val et = c.et == T.LIVE
            assertEquals(et, "CR123;45" in rig.etGot(), "et $c")
            rig.ssh?.let { assertEquals(if (et) 80 to 24 else 123 to 45, it.lastCols to it.lastRows, "ssh $c") }
            assertEquals(123 to 45, io.effectiveSize("t1"), "remembered $c")
        }
    }

    /** ACTIVE over a dead terminal reconnects: a registered ET client decides alone, and a carrier makes no tab live (not even with mosh). */
    @Test fun aTabIsLiveByItsEtClientElseByMoshOrItsOwnShell() {
        for (c in cases) {
            Rig(c)
            val want = when {
                c.et != T.NONE -> c.et == T.LIVE
                c.carrier -> false
                else -> c.mosh == T.LIVE || c.sshLive
            }
            assertEquals(want, hasLiveTransport(), "$c")
        }
    }

    /** The silence watch: any live transport counts as output that can arrive, the carrier too. */
    @Test fun theSilenceWatchTakesAnyLiveTransportAndSeesEveryReplacement() {
        val n = service<NotificationService>("notificationService")
        for (c in cases) {
            val rig = Rig(c)
            assertEquals(c.et == T.LIVE || c.mosh == T.LIVE || c.sshLive, n.outputLive("t1"), "live $c")
            val link = n.outputLink("t1")
            for ((want, got) in listOf(rig.et, rig.mosh, rig.ssh, rig.ssh?.let { rig.session }).zip(link)) assertSame(want, got, "link $c")
            assertEquals(4, link.size)
        }
    }

    /** The corners where the callers disagree, spelled out (the table above computes them). */
    @Test fun theCornersWhereTheCallersDisagree() {
        val n = service<NotificationService>("notificationService")
        Rig(Case(T.DEAD, T.NONE, T.LIVE, carrier = false))
        assertTrue(o.claudeControlForTest.canDeliverNow("t1") && !hasLiveTransport(), "a dead ET client beside the tab's own live shell")
        Rig(Case(T.NONE, T.NONE, T.LIVE, carrier = true))
        assertTrue(!o.claudeControlForTest.canDeliverNow("t1") && !hasLiveTransport() && n.outputLive("t1"), "a live carrier alone")
        Rig(Case(T.NONE, T.LIVE, T.LIVE, carrier = true))
        assertTrue(o.claudeControlForTest.canDeliverNow("t1") && !hasLiveTransport(), "mosh beside a carrier")
    }
}
