package com.clauderemote.integration

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ConnectionRegistry
import com.clauderemote.session.service.ExecTransportManager
import com.clauderemote.session.service.GatedExecChannels
import com.clauderemote.session.service.LinkState
import com.clauderemote.session.service.PooledExecTransportManager
import com.clauderemote.session.service.PooledRemoteExec
import com.clauderemote.session.service.TranscriptService
import com.clauderemote.session.service.TranscriptSink
import com.clauderemote.session.service.TxRoute
import com.clauderemote.session.service.TxVia
import com.clauderemote.session.service.UngatedExecChannels
import com.clauderemote.session.service.crp.conn.CrpKeyValueStore
import com.clauderemote.session.service.crp.conn.CrpStreamDeps
import com.clauderemote.session.service.crp.layer.CrpAttach
import com.clauderemote.session.service.crp.layer.CrpLayer
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crp.layer.CrpStreamHost
import com.clauderemote.session.service.crp.tx.CrpTxCounted
import com.clauderemote.session.service.crp.tx.CrpTxListener
import com.clauderemote.session.service.crp.tx.CrpTxSource
import com.clauderemote.session.service.crp.tx.CrpTxWatches
import com.clauderemote.session.service.crp.tx.TxSourceStats
import com.clauderemote.session.service.crp.tx.newCrpTxSource
import com.clauderemote.session.transcript.TranscriptStream
import com.clauderemote.storage.ServerStorage
import com.clauderemote.util.FileLogger
import com.jcraft.jsch.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * B2c kolo 2 (dodatek B2bc-4 §1.3 TX-1..TX-3): the app's transcript path against the REAL crd 0.2.0 (`CRD_BIN`) behind a real
 * sshd — a real [TranscriptService] (CS: owner, sink, streamd reader) over a real [CrpLayer] with the real tx source (CT), the
 * daemon and its shim only through the [CrdFixture] API (C0i-4). The levers are set HERE, explicitly ([lever], `crdOn = true`),
 * never from the global `CommFlags` (dodatek 4 §1 rules): a run with them off would pass the oracles over streamd alone.
 *
 * Observation points: [recs] (every delta CT handed to the sink, with its route), [accepted] (every delta the sink took, per
 * route), the `tx stats` lines ([statsLines], via [flushStats]), [logs] (CRP lines), the daemon's own output.
 */
internal class TxCrdRig(
    sshdConfig: String = "MaxSessions 20\n",
    /** false = the tx source offers `tx` without `gzip` (the gzip-off parity run). */
    gzip: Boolean = true,
    graceMs: Long = 2_000,
    /** The CRP session's own port (a [com.clauderemote.integration.testsupport.ThrottleRelay] in front of sshd); null = sshd. */
    crpPort: ((SshdFixture) -> Int)? = null,
) : AutoCloseable {
    val fx: CrdFixture = CrdFixture.start(sshdConfig)
    val f: SshdFixture = fx.f
    val serverId: String = f.server.id
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val logs = CopyOnWriteArrayList<String>()
    val statsLines = CopyOnWriteArrayList<String>()
    private val savedLog = FileLogger.platformLog
    private val sessions = CopyOnWriteArrayList<Session>()

    /** The levers of [serverId] as the layer reads them: crd, ev and tx on. A test flips [lever] for a lever-off. */
    val lever = MutableStateFlow(effective(true))

    val crpSession: Session = (crpPort?.let { openSession(it(f)) } ?: f.openRawSession()).also { sessions += it }
    private val mgr = Manager(crpSession)
    val channels = GatedExecChannels(mgr, crdOn = { true })

    class Rec(val route: TxRoute, val session: String, val u: String, val f: Long, val o: Long, val bytes: ByteArray, val reset: Boolean, val accepted: Boolean)

    /** Every delta CT handed to the sink, in order. */
    val recs = CopyOnWriteArrayList<Rec>()
    /** Every delta the sink accepted into its queue: (route via, session). */
    val accepted = CopyOnWriteArrayList<Pair<TxVia, String>>()

    val layer: CrpLayer = CrpLayer(
        parent = scope, manager = mgr, lease = { channels.leaseCrp(it) }, crdOn = { true },
        crdFlow = { lever },
        log = { logs += it },
        txFactory = { deps -> txSource(deps, gzip) },
    )

    private val wrapped = ConcurrentHashMap<String, RecordingWatches>()

    /** The layer as CS sees it, its tx watches wrapped so every delta CT hands to the sink is recorded. */
    val host: CrpStreamHost = object : CrpStreamHost by layer {
        override fun txWatches(serverId: String): CrpTxWatches? =
            layer.txWatches(serverId)?.let { w -> wrapped.getOrPut(serverId) { RecordingWatches(w) } }
    }

    private inner class RecordingWatches(val w: CrpTxWatches) : CrpTxWatches by w, CrpTxCounted {
        override val stats: TxSourceStats get() = (w as CrpTxCounted).stats
        override fun open(sink: TranscriptSink, listener: CrpTxListener) = w.open(object : TranscriptSink {
            override fun onDelta(serverId: String, route: TxRoute, sessionId: String, u: String, f: Long, o: Long, bytes: ByteArray, reset: Boolean, wireBytes: Int): Boolean =
                sink.onDelta(serverId, route, sessionId, u, f, o, bytes, reset, wireBytes).also { recs += Rec(route, sessionId, u, f, o, bytes, reset, it) }
        }, listener)
    }

    val tabs = TabManager()
    val registry = ConnectionRegistry(ServerStorage(InMemoryKeyValueStore()), tabs)
    val streamdSession: Session = f.openRawSession().also { sessions += it }
    val svc: TranscriptService

    init {
        CrpProcessState.resetForTest()
        CommFlags.resetForTest()
        FileLogger.platformLog = { _, tag, message, _ ->
            if (message.startsWith("tx stats ")) statsLines += message
            if (tag == "TranscriptService" || message.startsWith("tx ") || message.startsWith("streamd ")) logs += "$tag: $message"
        }
        registry.execSessions = PooledExecTransportManager { streamdSession }
        registry.execChannels = UngatedExecChannels { streamdSession }
        registry.remoteExec = PooledRemoteExec(UngatedExecChannels { streamdSession })
        File(f.home, ".claude-remote").mkdirs()
        File(f.home, ".claude-remote/streamd.py").writeText(TranscriptService.STREAMD_SCRIPT)
        layer.attach(CrpAttach(memoryStore(), "desktop-7e1f0c22", { System.nanoTime() / 1_000_000 }, "1.0.600"))
        svc = TranscriptService(scope, registry, tabs, { false }, { _, _ -> }, null, { _, _ -> null }, streams = { host }, txGraceMs = graceMs)
        svc.txSink.onAccepted = { route, sid -> accepted += route.via to sid }
    }

    fun openSession(port: Int): Session {
        val jsch = com.jcraft.jsch.JSch()
        jsch.addIdentity("integration", f.privateKey.toByteArray(), null, null)
        val s = jsch.getSession(f.username, "127.0.0.1", port)
        s.setConfig("StrictHostKeyChecking", "no")
        s.timeout = 15_000
        s.connect(15_000)
        return s
    }

    /** A gzip-off source: the real one, offering only `tx` (HELLO feats are the handlers' feats). */
    private fun txSource(deps: CrpStreamDeps, gzip: Boolean): CrpTxSource? {
        val s = newCrpTxSource(deps) ?: return null
        if (gzip) return s
        return object : CrpTxSource by s, CrpTxCounted {
            override val feats: List<String> = listOf("tx")
            override val stats: TxSourceStats get() = (s as CrpTxCounted).stats
        }
    }

    fun effective(on: Boolean) = CommFlags.Effective(
        pool = true, exec = true, hooks = false, lazy = false, fgDeadlink = false, warmTabs = 0, bgParkGraceS = 0,
        crd = on, crdEv = on, crdTx = on,
    )

    private fun memoryStore(m: MutableMap<String, String> = ConcurrentHashMap()): CrpKeyValueStore =
        CrpKeyValueStore(read = { m[it] }, writeSync = { k, v -> m[k] = v })

    fun transcript(uuid: String, project: String = "-work"): File =
        File(f.home, ".claude/projects/$project/$uuid.jsonl").also { it.parentFile.mkdirs() }

    /** A tab of [id] whose stream stands at ([uuid], [offset]); registered: CS watches it (streamd or CRP, as the owner says). */
    fun addSession(id: String, uuid: String, offset: Long, folder: String = "/work"): TranscriptStream {
        tabs.addTab(ClaudeSession(
            id = id, server = f.server, folder = folder, mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
            tmuxSessionName = "claude-server-$id", connectionType = ConnectionType.SSH,
        ))
        svc.ensureTranscriptStream(id)
        val s = svc.streamOrNull(id)!!.also { it.primeForTest(uuid, offset) }
        svc.registerStreamWatch(id)
        return s
    }

    /** The session's stream moved to [uuid] (a rotation): CS sends the new watch. */
    fun rotate(id: String, uuid: String, offset: Long = 0) {
        svc.streamOrNull(id)!!.primeForTest(uuid, offset)
        svc.registerStreamWatch(id)
    }

    fun crpOwns(): Boolean = svc.txOwnerState(serverId) == com.clauderemote.session.service.TxOwnerState.CRP
    fun activeOverCrp(id: String): Boolean = crpOwns() && svc.daemonActiveFor(serverId, id)

    fun crpRecs(id: String, u: String? = null): List<Rec> =
        recs.filter { it.session == id && it.route.via == TxVia.CRP && it.accepted && (u == null || it.u == u) }

    /** Writes the sink's `tx stats` lines now and sums `deltas=` of [route]'s lines so far. */
    fun flushStats(route: String = "crp"): Long {
        svc.txSink.flushStats()
        return statsLines.filter { " route=$route " in it }.sumOf { Regex("""deltas=(\d+)""").find(it)!!.groupValues[1].toLong() }
    }

    /** The CRP Up lines so far (a new attempt each). */
    fun ups(): Int = logs.count { Regex("""^CRP \S+ up """).containsMatchIn(it) }
    fun downs(): List<String> = logs.filter { Regex("""^CRP \S+ down """).containsMatchIn(it) }

    fun dump(): String = "---- logs ----\n" + logs.takeLast(120).joinToString("\n") +
        "\n---- stats ----\n" + statsLines.takeLast(20).joinToString("\n") +
        "\n---- crd serve ----\n" + (fx.daemonOut?.readTextOrEmpty()?.takeLast(4000) ?: "") +
        "\n---- crd.log (conn) ----\n" + crdLog().lines().filter { "conn-" in it }.takeLast(40).joinToString("\n")

    /** crd's own log (`~/.claude-remote/crd/crd.log` of the fixture's HOME): where `conn-overflow` and `conn-close cause=` go. */
    fun crdLog(): String = File(f.home, ".claude-remote/crd/crd.log").readTextOrEmpty()

    override fun close() {
        runCatching { layer.close() }
        scope.cancel()
        sessions.forEach { runCatching { it.disconnect() } }
        FileLogger.platformLog = savedLog
        // RA3EV-4 (as EvCrdRig): CrdFixture.close() throws when a process of the root outlived its SIGKILL — the one leak
        // alarm: the rest of the cleanup runs, then it goes on
        val leak = runCatching { fx.close() }.exceptionOrNull()
        CrpProcessState.resetForTest()
        CommFlags.resetForTest()
        if (leak != null) throw leak
    }

    internal class Manager(private val s: Session) : ExecTransportManager {
        override fun ensure(serverId: String) {}
        override fun session(serverId: String): Session? = s.takeIf { it.isConnected }
        override suspend fun await(serverId: String, ms: Long): Session? = session(serverId)
        override fun state(serverId: String): StateFlow<LinkState> = MutableStateFlow(LinkState.Up("test"))
        override fun close(serverId: String) {}
        override fun onNetworkLost() {}
        override fun onNetworkAvailable() {}
        override fun generation(serverId: String): Long = 1
        override fun setKeepAlive(ms: Int) {}
        override fun closeStuck(serverId: String, gen: Long): Boolean = false
    }

    // ---- the raw reference: streamd.py of the base, its NDJSON decoded (as K1b StreamdCharacterizationIntegrationTest) ----

    class Delta(val id: String, val u: String, val f: Long?, val o: Long, val z: Boolean, val bytes: ByteArray)

    inner class RawDaemon : AutoCloseable {
        // RK2c-8: the fixture's environment, not the JVM's — no live TMUX/CLAUDE_CONFIG_DIR, the sandbox PATH, and the mark of
        // this root, so CrdFixture.close() finds the process like every other child of the fixture
        val p: Process = ProcessBuilder("python3", File(f.home, ".claude-remote/streamd.py").path)
            .apply {
                environment().apply {
                    listOf("TMUX", "TMUX_PANE", "CLAUDE_CONFIG_DIR").forEach { remove(it) }
                    put("HOME", f.home.path)
                    put("CRD_TEST_ROOT", f.root.absolutePath)
                    put("PATH", f.sandboxPath)
                }
                redirectError(ProcessBuilder.Redirect.DISCARD)
            }
            .start()
        val deltas = CopyOnWriteArrayList<Delta>()
        val rawLines = CopyOnWriteArrayList<String>()
        @Volatile var hello = false
        init {
            Thread {
                runCatching {
                    p.inputStream.bufferedReader().forEachLine { line ->
                        rawLines += line.take(200)
                        val o = Json.parseToJsonElement(line).jsonObject
                        when (o["t"]?.jsonPrimitive?.content) {
                            "hello" -> hello = true
                            "d" -> {
                                val z = o["z"]?.jsonPrimitive?.content == "1"
                                val raw = java.util.Base64.getDecoder().decode(o["b"]!!.jsonPrimitive.content)
                                deltas += Delta(
                                    o["id"]!!.jsonPrimitive.content, o["u"]!!.jsonPrimitive.content, o["f"]?.jsonPrimitive?.content?.toLong(),
                                    o["o"]!!.jsonPrimitive.content.toLong(), z,
                                    if (z) java.util.zip.GZIPInputStream(raw.inputStream()).readBytes() else raw,
                                )
                            }
                        }
                    }
                }
            }.apply { isDaemon = true }.start()
            waitUntil(10_000, "raw streamd hello") { hello }
        }
        fun send(json: String) { p.outputStream.write((json + "\n").toByteArray()); p.outputStream.flush() }
        fun watch(id: String, uuid: String, off: Long, z: Boolean = true) = send(JsonObject(mapOf(
            "op" to JsonPrimitive("watch"), "id" to JsonPrimitive(id), "cwd" to JsonPrimitive("/work"), "uuid" to JsonPrimitive(uuid),
            "off" to JsonPrimitive(off), "z" to JsonPrimitive(if (z) 1 else 0),
        )).toString())
        fun of(id: String, u: String? = null) = deltas.filter { it.id == id && (u == null || it.u == u) }
        override fun close() { p.destroyForcibly() }
    }
}
