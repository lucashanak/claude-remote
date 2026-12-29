package com.clauderemote.session.service

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SshServer
import com.clauderemote.session.TabManager
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.testsupport.SteppedTime
import com.clauderemote.util.FileLogger
import com.jcraft.jsch.Channel
import com.jcraft.jsch.StreamdScriptedExecChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue

/**
 * B2c K1 harness (KCT-6, R12): a real [TranscriptService] over a real [ConnectionRegistry] whose exec channels are scripted
 * ([StreamdScriptedExecChannel]), real dispatchers, real time. THIS file may change with the code under test (it is the only
 * place that knows where the daemon's `live`/`stdin` sit); the assertion file stays byte-identical across the refactor (`cmp`).
 * Observation points of the tests: the stdin lines of the channel, `entries`/`offsetFor` of the streams, the open times and
 * kinds of the channels, `bootstrap.invalidate`, the log, and [daemonLive]/[daemonStdinOpen] (harness-private).
 */
internal class StreamdK1Harness(
    private val unblockOnDisconnect: Boolean = true,
    /** The CRP host seam of `TranscriptService` (B2c S2); null = none, streamd owns the path. */
    streams: () -> com.clauderemote.session.service.crp.layer.CrpStreamHost? = { null },
    txGraceMs: Long = TxOwner.GRACE_MS,
    /** The service's `delay`s and time limits run on this hand-moved time; null = the real clock. */
    val time: SteppedTime? = null,
) : AutoCloseable {
    val server = SshServer(id = "srv-1", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
    val tabs = TabManager()
    val storage = ServerStorage(FakeKeyValueStore()).also { it.addServer(server) }
    val registry = ConnectionRegistry(storage, tabs)
    val scope = CoroutineScope(SupervisorJob() + (time ?: Dispatchers.Default))
    val logLines = CopyOnWriteArrayList<String>()
    val invalidated = CopyOnWriteArrayList<String>()
    private val savedLog = FileLogger.platformLog

    class Opened(val kind: ExecKind, val atMs: Long, val channel: StreamdScriptedExecChannel)
    val opened = CopyOnWriteArrayList<Opened>()
    private val prepared = LinkedBlockingQueue<StreamdScriptedExecChannel>()

    /** The next channel the reader opens; without a prepared one a fresh channel is made. */
    fun prepare(ch: StreamdScriptedExecChannel = StreamdScriptedExecChannel(unblockOnDisconnect = unblockOnDisconnect)): StreamdScriptedExecChannel =
        ch.also { prepared.put(it) }

    val svc: TranscriptService

    init {
        CommFlags.resetForTest()
        FileLogger.platformLog = { _, tag, message, _ -> logLines += "$tag: $message" }
        registry.execSessions = object : ExecSessionProvider {
            override fun session(serverId: String) = null
            override suspend fun await(serverId: String, ms: Long) = null
        }
        registry.remoteExec = object : RemoteExec {
            override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace) = ExecResult("", 0)
        }
        registry.execChannels = object : ExecChannels {
            override suspend fun <T> use(serverId: String, kind: ExecKind, acquireTimeoutMs: Long, block: suspend (Channel) -> T): T {
                val ch = prepared.poll() ?: StreamdScriptedExecChannel(unblockOnDisconnect = unblockOnDisconnect)
                opened += Opened(kind, time?.now() ?: System.currentTimeMillis(), ch)
                try { return block(ch) } finally { try { ch.disconnect() } catch (_: Exception) {} }
            }
            override suspend fun <T> withPermit(serverId: String, kind: ExecKind, acquireTimeoutMs: Long, block: suspend (com.jcraft.jsch.Session) -> T): T =
                throw ExecUnavailable(ExecUnavailableReason.NOT_UP)
        }
        registry.bootstrap = object : ServerBootstrap {
            override suspend fun ensure(serverId: String) {}
            override fun invalidate(serverId: String) { invalidated += serverId }
            override suspend fun refreshFlags(serverId: String) {}
        }
        svc = TranscriptService(scope, registry, tabs, { false }, { _, _ -> }, null, { _, _ -> null }, streams, txGraceMs)
    }

    /** A tab with a stream whose (uuid, offset) is seeded like a loaded backlog (offset 0 = "not loaded yet"). */
    fun addSession(id: String, uuid: String, offset: Long, folder: String = "/work"): com.clauderemote.session.transcript.TranscriptStream {
        tabs.addTab(ClaudeSession(
            id = id, server = server, folder = folder, mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
            tmuxSessionName = "claude-server-$id", connectionType = ConnectionType.SSH,
        ))
        svc.ensureTranscriptStream(id)
        return svc.streamOrNull(id)!!.also { it.primeForTest(uuid, offset) }
    }

    fun stream(id: String) = svc.streamOrNull(id)!!

    fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(20) }
        return cond()
    }

    // ---- where the daemon's state sits TODAY (the one place that changes with the refactor) ----
    private fun daemon(): Any? {
        val f = TranscriptService::class.java.getDeclaredField("serverStreamDaemons").also { it.isAccessible = true }
        return (f.get(svc) as Map<*, *>)[server.id]
    }
    private fun field(d: Any, name: String): Any? = d.javaClass.getDeclaredField(name).also { it.isAccessible = true }.get(d)
    fun daemonLive(): Boolean = daemon()?.let { field(it, "live") as Boolean } ?: false
    /** Moves the hand-moved [time] by [ms]; the silence since the daemon's last event, which the reader measures on the wall clock, grows as much. */
    fun passSilence(ms: Long) {
        val d = daemon() ?: error("no daemon")
        val f = d.javaClass.getDeclaredField("lastEventAt").also { it.isAccessible = true }
        f.setLong(d, f.getLong(d) - ms)
        time!!.advance(ms)
    }
    fun daemonStdinOpen(): Boolean = daemon()?.let { field(it, "stdin") != null } ?: false
    fun daemonRegistered(): Boolean = daemon() != null
    fun daemonRun(): Long = daemon()?.let { field(it, "run") as Long } ?: -1L
    /** RTCSc-4: puts [out] where a successor reader's stdin sits (under the daemon's monitor, like the reader does). */
    fun plantDaemonStdin(out: java.io.OutputStream) {
        val d = daemon() ?: error("no daemon")
        synchronized(d) { d.javaClass.getDeclaredField("stdin").also { it.isAccessible = true }.set(d, out) }
    }
    fun daemonJobActive(): Boolean = daemon()?.let { (field(it, "job") as? kotlinx.coroutines.Job)?.isActive } ?: false

    /** The owner of the server's tx path (where `TranscriptService` keeps it). */
    fun owner(): TxOwner {
        val f = TranscriptService::class.java.getDeclaredField("txServers").also { it.isAccessible = true }
        val tx = (f.get(svc) as Map<*, *>)[server.id] ?: error("no tx server yet")
        return field(tx, "owner") as TxOwner
    }

    /** The stream's `pollMutex` (held by a test = a safety poll stuck on a timeout-less read). */
    fun pollMutex(id: String): kotlinx.coroutines.sync.Mutex =
        com.clauderemote.session.transcript.TranscriptStream::class.java.getDeclaredField("pollMutex")
            .also { it.isAccessible = true }.get(stream(id)) as kotlinx.coroutines.sync.Mutex

    override fun close() {
        scope.cancel()
        FileLogger.platformLog = savedLog
        CommFlags.resetForTest()
    }

    companion object {
        /** A realistic JSONL user line with a unique uuid (KCT-5). */
        fun userLine(id: String, text: String = "hello $id", pad: Int = 0) =
            """{"type":"user","uuid":"$id","timestamp":"2026-12-10T10:00:00.000Z","message":{"role":"user","content":"$text${"x".repeat(pad)}"}}"""

        fun b64(bytes: ByteArray): String = java.util.Base64.getEncoder().encodeToString(bytes)
        fun gz(bytes: ByteArray): ByteArray = java.io.ByteArrayOutputStream().also { o -> java.util.zip.GZIPOutputStream(o).use { it.write(bytes) } }.toByteArray()

        /** A streamd `d` event as the daemon writes it. [z] = gzip'd payload; [f] null = a pre-v4 daemon (no `f`). */
        fun dLine(id: String, u: String, f: Long?, o: Long, text: String, z: Boolean = true): String {
            val raw = text.toByteArray()
            val b = if (z) b64(gz(raw)) else b64(raw)
            return buildString {
                append("""{"t":"d","id":"$id","u":"$u",""")
                if (f != null) append(""""f":$f,""")
                append(""""o":$o,""")
                if (z) append(""""z":1,""")
                append(""""b":"$b"}""")
            }
        }
    }
}
