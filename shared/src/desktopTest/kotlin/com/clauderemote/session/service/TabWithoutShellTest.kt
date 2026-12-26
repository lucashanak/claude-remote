package com.clauderemote.session.service

import com.clauderemote.connection.MoshManager
import com.clauderemote.connection.SshSessionHelper
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.ServerHealth
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.ClaudeMdSave
import com.clauderemote.session.TabManager
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.jcraft.jsch.Channel
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpProgressMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * B7 batch 2, lane E: what the app does for a tab that has no [com.clauderemote.connection.SshManager] (its terminal goes
 * over crd) while the server's exec transport is up. Nothing here may need `ConnectionRegistry.ssh(id)`: it is null.
 */
class TabWithoutShellTest {
    private val server = SshServer(id = "s1", name = "box", host = "127.0.0.1", port = 1, username = "u")
    private val uuid = "0f6c2a4e-1b2c-4d5e-8f90-123456789abc"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tabs = TabManager()
    private val session: Session = JSch().getSession("u", "127.0.0.1", 1)

    /** The commands that went over the exec transport, and what it answers. */
    private val ran = CopyOnWriteArrayList<String>()
    private var answer: (cmd: String, stdin: ByteArray?) -> ExecResult = { _, _ -> ExecResult("", 0) }
    private val sftp = FakeSftp()
    /** Blocks that asked for the exec transport's session ([SshSessionHelper.withSession]). */
    private val permits = CopyOnWriteArrayList<ExecKind>()

    private val exec = object : RemoteExec {
        override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
            ran += cmd
            return answer(cmd, stdin)
        }
    }
    private val channels = object : ExecChannels {
        override suspend fun <T> use(serverId: String, kind: ExecKind, acquireTimeoutMs: Long, block: suspend (Channel) -> T): T {
            assertEquals(ExecKind.SFTP, kind)
            return block(sftp)
        }
        override suspend fun <T> withPermit(serverId: String, kind: ExecKind, acquireTimeoutMs: Long, block: suspend (Session) -> T): T {
            permits += kind
            throw ExecUnavailable(ExecUnavailableReason.GATE_TIMEOUT)
        }
    }
    private val registry = ConnectionRegistry(ServerStorage(FakeKeyValueStore()), tabs).also { r ->
        r.execSessions = object : ExecSessionProvider {
            override fun session(serverId: String) = session
            override suspend fun await(serverId: String, ms: Long) = session
        }
        r.remoteExec = exec
        r.execChannels = channels
    }

    private class FakeSftp : ChannelSftp() {
        val bulk = CopyOnWriteArrayList<Int>()
        var connectedAfter = -1
        val file = ByteArray(1000) { it.toByte() }
        override fun setBulkRequests(n: Int) { bulk += n }
        override fun connect(timeout: Int) { connectedAfter = bulk.size }
        override fun disconnect() {}
        override fun getHome() = "/home/u"
        override fun stat(path: String): SftpATTRS {
            if (path != "/work/a.bin") throw com.jcraft.jsch.SftpException(2, "no such file")
            return SftpATTRS::class.java.getDeclaredConstructor().also { it.isAccessible = true }.newInstance().also { a ->
                SftpATTRS::class.java.getDeclaredMethod("setPERMISSIONS", Int::class.java).also { it.isAccessible = true }.invoke(a, 0)
                // the setter above keeps only the mode bits, the type of the file is in the field
                SftpATTRS::class.java.getDeclaredField("permissions").also { it.isAccessible = true }.set(a, "100644".toInt(8))
                SftpATTRS::class.java.getDeclaredMethod("setSIZE", Long::class.java).also { it.isAccessible = true }.invoke(a, file.size.toLong())
            }
        }
        override fun get(src: String, dst: OutputStream, monitor: SftpProgressMonitor?) { monitor?.count(file.size.toLong()); dst.write(file) }
    }

    /** A live terminal that has no SSH shell beside it (today mosh; the crd link comes through the same `terminal`). */
    private fun liveTerminalWithoutShell(id: String) = registry.putMosh(id, MoshManager().also { m ->
        MoshManager::class.java.getDeclaredField("process").also { it.isAccessible = true }.set(m, object : Process() {
            override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
            override fun getInputStream(): InputStream = InputStream.nullInputStream()
            override fun getErrorStream(): InputStream = InputStream.nullInputStream()
            override fun waitFor() = 0
            override fun exitValue(): Int = throw IllegalThreadStateException()
            override fun isAlive() = true
            override fun destroy() {}
        })
    })

    private fun tab(id: String = "t1") = ClaudeSession(
        id = id, server = server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
        tmuxSessionName = "claude-box-$id", connectionType = ConnectionType.SSH, status = SessionStatus.ACTIVE, claudeSessionId = uuid,
    ).also { tabs.addTab(it) }

    private fun await(what: String, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!ok()) { assertTrue(System.currentTimeMillis() < end, "in time: $what"); Thread.sleep(10) }
    }

    @BeforeTest fun up() {
        CommFlags.resetForTest()
        SshSessionHelper.execChannelsProvider = { registry.activeExecChannels(it) }
        tab()
        assertTrue(registry.execActive("s1"))
        assertNull(registry.ssh("t1"))
    }

    @AfterTest fun down() {
        SshSessionHelper.execChannelsProvider = null
        scope.cancel()
        CommFlags.resetForTest()
    }

    @Test fun theLatencyOfTheServerReachesATabWithATerminalButNoShell() = runTest {
        tab("gone") // no terminal and no shell: closing, or parked
        liveTerminalWithoutShell("t1")
        val health = ServerHealthService(backgroundScope, registry, tabs) { false }
        health.startServerLatencyPolling("s1")
        advanceTimeBy(3_100)
        assertEquals(setOf("t1"), health.latencies.value.keys)
        assertEquals(1, ran.size, "measured over the exec transport")
    }

    @Test fun aServerWithoutAnyShellIsOnlineByItsExecTransport() {
        val health = ServerHealthService(scope, registry, tabs) { false }
        health.probeServers(listOf(server))
        // port 1 answers nobody: the raw probe would say OFFLINE
        await("health") { health.serverHealth.value["s1"].let { it != null && it != ServerHealth.CHECKING } }
        assertEquals(ServerHealth.ONLINE, health.serverHealth.value["s1"])
    }

    @Test fun attachedCountsTheTerminalsOverCrdToo() {
        assertTrue(CommLogFormat.data60sLine("p", registry, crd = 2).startsWith("p | attached=2 warm=0 "))
        assertTrue(CommLogFormat.data60sLine("p", registry).startsWith("p | attached=0 warm=0 "))
    }

    @Test fun gitStatus() = runBlocking {
        answer = { _, _ -> ExecResult("main\n M a\n1\t2\n", 0) }
        val git = GitStatusService(scope, registry, tabs) { false }
        git.probeGitStatusOnce("t1")
        assertEquals("main", git.gitStatuses.value["t1"]?.branch)
    }

    @Test fun theStatusLineIsPolledOverTheExecTransport() {
        val s = StatusService(scope, registry, tabs, { false }, {}, {})
        s.remoteStatusFlow("t1")
        await("a poll") { permits.isNotEmpty() }
        s.stopPoller("t1")
        assertEquals(ExecKind.POLL, permits.first())
    }

    @Test fun theTranscriptAndItsUuidProbeUseTheExecTransport() {
        val asked = CopyOnWriteArrayList<String>()
        registry.reconciler = object : ServerReconciler {
            override fun register(sessionId: String) {}
            override fun unregister(sessionId: String) {}
            override suspend fun checkClosed(sessionId: String, delayMs: Long) {}
            override suspend fun checkUuid(sessionId: String) { asked += sessionId }
            override suspend fun capability(serverId: String, tmux: String): Boolean? = null
        }
        val t = TranscriptService(scope, registry, tabs, { false }, { _, _ -> }, null, { _, _ -> error("needs a shell") }, { null })
        t.transcriptFlow("t1")
        await("the uuid probe") { asked.isNotEmpty() }
        await("a transcript poll") { permits.isNotEmpty() }
        assertEquals("t1", asked.first())
    }

    @Test fun scroll() {
        RemoteOpsService(scope, registry, tabs).tmuxScroll("t1", up = true)
        await("the scroll") { ran.isNotEmpty() }
        assertEquals(RemoteOpsService.scrollCmd("claude-box-t1", up = true), ran.single())
    }

    @Test fun upload() = runBlocking {
        var got: ByteArray? = null
        answer = { _, stdin -> got = stdin; ExecResult("", 0) }
        val path = RemoteOpsService(scope, registry, tabs).uploadFile("t1", byteArrayOf(1, 2), "a.txt")
        assertTrue(Regex("/tmp/claude-uploads/[0-9]+-[0-9a-f]{4}/a\\.txt").matches(path), path)
        assertEquals(listOf<Byte>(1, 2), got?.toList())
    }

    @Test fun claudeMdIsReadAndSaved() = runBlocking {
        val ops = RemoteOpsService(scope, registry, tabs)
        val sha = RemoteOpsService.sha256("hi".toByteArray())
        answer = { _, stdin -> if (stdin == null) ExecResult("__CR_MD__ project $sha\nhi", 0) else ExecResult("", 0) }
        val file = assertNotNull(ops.readClaudeMd("t1"))
        assertEquals("hi", file.text)
        assertTrue(ops.saveClaudeMd(file, "ho") is ClaudeMdSave.Saved)
    }

    @Test fun filesAreCheckedAndDownloadedOverTheExecTransport() = runBlocking {
        val ops = RemoteOpsService(scope, registry, tabs)
        assertEquals(setOf("/work/a.bin"), ops.statFiles("t1", listOf("/work/a.bin", "/work/none")))
        assertEquals(sftp.file.toList(), ops.downloadFile("t1", "/work/a.bin")?.toList())
        assertEquals(emptyList(), sftp.bulk.toList(), "without crd-term JSch's own 16")
    }

    @Test fun aDownloadBesideCrdTerminalsKeepsFourReadsUnderWay() = runBlocking {
        val ops = RemoteOpsService(scope, registry, tabs, crdTerm = { it == "s1" })
        assertNotNull(ops.downloadFile("t1", "/work/a.bin"))
        assertEquals(listOf(4), sftp.bulk.toList())
        assertEquals(1, sftp.connectedAfter, "set before the channel opens")
    }
}
