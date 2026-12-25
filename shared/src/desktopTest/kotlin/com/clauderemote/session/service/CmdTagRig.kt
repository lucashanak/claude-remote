package com.clauderemote.session.service

import com.clauderemote.connection.SshManager
import com.clauderemote.connection.SshSessionHelper
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SshServer
import com.clauderemote.session.BudgetFixture
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.crp.FakeAttemptStore
import com.clauderemote.session.service.crp.FakeCrd
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.layer.CrpAttach
import com.clauderemote.session.service.crp.layer.CrpLayer
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crp.layer.WriteFence
import com.clauderemote.session.service.crp.welcomeWith
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.FakeSession
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList

/**
 * One server with both ways of a tagged command, in real time and without a network: a daemon ([FakeCrd]) that answers
 * [daemon], and Stage A — the exec transport and the tab's own session alike — that answers [stageA] (null = it breaks).
 */
internal class CmdTagRig : AutoCloseable {
    sealed interface Reply {
        class Out(val text: String, val rc: Int = 0) : Reply
        /** The connection ends with the command under way. */
        data object Lost : Reply
        class Refused(val code: String) : Reply
    }

    /** [openMs] = the time the channel got to open (Stage A on a session). */
    class Call(val tag: String, val cmd: String, val stdin: ByteArray?, val openMs: Int = 0)

    val server = SshServer(id = "s1", name = "one", host = "unreachable.invalid", username = "u")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val tabs = TabManager()
    val storage = ServerStorage(FakeKeyValueStore()).also { it.addServer(server) }
    val sessions = SessionStorage(FakeKeyValueStore())
    val registry = ConnectionRegistry(storage, tabs)

    @Volatile var daemon: (Call) -> Reply = { Reply.Out("") }
    /** A channel on a session that opens and never answers, for these commands. */
    @Volatile var hangs: (cmd: String) -> Boolean = { false }
    @Volatile var stageA: (cmd: String, stdin: ByteArray?) -> ExecResult? = { _, _ -> ExecResult("", 0) }
    val daemonCalls = CopyOnWriteArrayList<Call>()
    val stageCalls = CopyOnWriteArrayList<Call>()

    private fun onStageA(cmd: String, stdin: ByteArray?, openMs: Int = 0): ExecResult? {
        stageCalls += Call("", cmd, stdin, openMs)
        return stageA(cmd, stdin)
    }

    /** Every session hands out exec channels answered by [stageA]. */
    val session: FakeSession = FakeSession(channels = { Channel() })

    private inner class Channel : ChannelExec() {
        private var cmd = ""
        private val out = java.io.PipedOutputStream()
        private val input = java.io.PipedInputStream(out, 1 shl 20)
        override fun getSession(): Session = session
        override fun setCommand(command: String) { cmd = command }
        override fun setInputStream(`in`: java.io.InputStream?) {}
        override fun getInputStream(): java.io.InputStream = input
        override fun getExitStatus(): Int = 0
        override fun isClosed(): Boolean = true
        override fun connect(connectTimeout: Int) {
            val r = onStageA(cmd, null, connectTimeout) ?: throw JSchException("the channel broke")
            if (hangs(cmd)) return
            out.write(r.stdout.toByteArray())
            out.close()
        }
        override fun disconnect() { out.close() }
    }

    private inner class Manager : ExecTransportManager {
        override fun ensure(serverId: String) {}
        override fun session(serverId: String): Session? = session
        override suspend fun await(serverId: String, ms: Long): Session? = session
        override fun state(serverId: String): StateFlow<LinkState> = MutableStateFlow(LinkState.Up("test"))
        override fun close(serverId: String) {}
        override fun onNetworkLost() {}
        override fun onNetworkAvailable() {}
        override fun generation(serverId: String): Long = 1
        override fun setKeepAlive(ms: Int) {}
    }

    private val manager = Manager()
    private val fake = FakeCrd()
    private fun newLayer() = CrpLayer(
        parent = scope, manager = manager, lease = { error("no lease in this test") }, windowReadable = { true },
        transportOf = { _, _ -> fake }, queuedBytes = { null }, log = {},
    ).also {
        it.attach(CrpAttach(FakeAttemptStore(), "android-706cbd7b", { System.nanoTime() / 1_000_000 }, "1.0.600"))
        registry.crp = it
    }
    var layer: CrpLayer
        private set

    init {
        CommFlags.resetForTest(); CrpProcessState.resetForTest(); WriteFence.resetForTest()
        registry.execSessions = manager
        registry.remoteExec = object : RemoteExec {
            override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace) =
                onStageA(cmd, stdin) ?: throw ExecUnavailable(ExecUnavailableReason.IO, "the channel broke")
        }
        val gate = GatedExecChannels(manager)
        SshSessionHelper.execChannelsProvider = { gate }
        layer = newLayer()
        scope.launch { while (true) { val c = fake.next(600_000); launch { serve(c) } } }
    }

    private suspend fun serve(c: FakeCrd.Conn) {
        c.expect(CrpType.HELLO)
        c.welcomeWith(listOf("rpc.exec", "rpc.cmd"), now = System.currentTimeMillis())
        for (f in c.fromClient) when (f.type) {
            CrpType.PING -> c.frame(CrpType.PONG, buildJsonObject { put("t", f.int("t")!!) })
            CrpType.RPC -> {
                val call = Call(f.str("tag")!!, f.str("cmd")!!, f.blob)
                daemonCalls += call
                val id = f.int("id")!!
                scope.launch { when (val r = daemon(call)) {
                    is Reply.Out -> c.frame(
                        CrpType.RPCRES,
                        buildJsonObject { put("id", id); put("ok", true); put("part", 0); put("last", true); put("rc", r.rc) }, r.text.toByteArray(),
                    )
                    is Reply.Refused -> c.frame(
                        CrpType.RPCRES, buildJsonObject { put("id", id); put("ok", false); put("part", 0); put("last", true); put("code", r.code) },
                    )
                    Reply.Lost -> c.eof()
                } }
            }
            else -> Unit
        }
    }

    private val linked: Boolean get() = layer.connection(server.id)?.link()?.feats?.contains("rpc.cmd") == true

    /** crd is on and its connection up, with `rpc.cmd` negotiated; [cmd] = the flag `crd-cmd`. A lost one is replaced, not waited for. */
    suspend fun up(cmd: Boolean = true): CmdTagRig {
        CommFlags.set(CommFlags.Raw(crdServers = setOf(server.id)))
        CommFlags.applyServerOn(server.id, if (cmd) setOf("crd-cmd") else emptySet())
        if (linked) return this
        if (layer.connection(server.id) != null) { layer.close(); CrpProcessState.resetForTest(); layer = newLayer() }
        check(layer.ensure(server.id))
        withTimeout(10_000) { while (!linked) delay(5) }
        return this
    }

    fun tab(id: String, name: String, folder: String = "/work") = ClaudeSession(
        id = id, server = server, folder = folder, mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
        tmuxSessionName = name, connectionType = ConnectionType.SSH,
    ).also { tabs.addTab(it) }

    /** A connected shell; [tabId] = the tab it belongs to, null = one the registry does not know. */
    fun shell(tabId: String?): SshManager =
        BudgetFixture.connectedManager(storage, session).also { if (tabId != null) registry.putSsh(tabId, it) }

    override fun close() {
        scope.cancel()
        registry.crp = null
        SshSessionHelper.execChannelsProvider = null
        CommFlags.resetForTest(); CrpProcessState.resetForTest(); WriteFence.resetForTest()
    }
}
