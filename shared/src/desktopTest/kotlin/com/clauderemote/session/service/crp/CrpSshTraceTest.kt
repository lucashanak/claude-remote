package com.clauderemote.session.service.crp

import com.clauderemote.connection.ChannelOpen
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecLease
import com.clauderemote.session.service.ExecTransportManager
import com.clauderemote.session.service.LinkState
import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.codec.CrpCodec
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpAttemptStore
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpPipe
import com.clauderemote.session.service.crp.conn.CrpTransport
import com.clauderemote.session.service.crp.layer.CrpAttach
import com.clauderemote.session.service.crp.layer.CrpLayer
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.jcraft.jsch.Session
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What a server's crd connection over SSH does and says, in its order and at its times: the calls of the transport and of the
 * store, every byte of the HELLO, the waits between the attempts and the log. Whatever is added beside this way must leave the
 * trace as it is for a server that does not use it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CrpSshTraceTest {
    @BeforeTest fun fresh() { CrpProcessState.resetForTest(); ChannelOpen.resetForTest() }
    @AfterTest fun clean() { CrpProcessState.resetForTest(); ChannelOpen.resetForTest() }

    @Test fun theWayOverSshIsWhatItWas() = runTest {
        val got = SshTrace(this).run { env -> env.layer() }.joinToString("\n")
        assertEquals(EXPECTED, got)
    }

    companion object {
        private fun hello(att: Int) =
            """<89>CRP<0d><0a><1a><0a><00><00><00><df><01><00><00><db>{"app":"1.0.600","att":$att,"dev":"android-706cbd7b","feats":["rpc.exec",""" +
                """"in.once","term.pty","term.see","rpc.cmd"],"fg":true,"ie":"5f1c0e9a7b3d2c41","link":"ce956e9f24f8d4b3","maxFrame":1048576,"pingMs":15000,"proto":[1]}"""

        internal val EXPECTED = """
            0 log CRP attach dev=android-706cbd7b
            0 awaitReleased
            3000 att 1
            3000 open 1
            3000 log CRP srv-1 fallback cause=no-channel
            3000 awaitReplaced
            8000 awaitReleased
            8000 att 2
            8000 open 2
            8000 hello ${hello(2)}
            8000 log CRP srv-1 up ms=0 att=2 proto=1 feats=rpc.exec conn=c-0001 srv=crd 0.2.0
            10000 write 36
            11000 write 34
            11000 write 19
            12000 ended eof
            12000 log CRP srv-1 down cause=eof after_ms=4000
            12000 log CRP srv-1 fallback cause=eof
            12000 close
            12000 awaitReplaced
            22000 awaitReleased
            24000 status CrpStatus(kind=down, cause=shim-held, tagsOff=[])
            24000 released
            24000 att 3
            24000 open 3
            24000 hello ${hello(3)}
            29000 ended timeout
            29000 log CRP srv-1 fallback cause=timeout
            29000 close
            29000 awaitReplaced
            49000 awaitReleased
            49000 att 4
            49000 open 4
            49000 hello ${hello(4)}
            49000 log CRP srv-1 up ms=0 att=4 proto=1 feats=rpc.exec conn=c-0001 srv=crd 0.2.0
            50000 ended version
            50000 log CRP srv-1 down cause=version after_ms=1000
            50000 log CRP srv-1 fallback cause=version
            50000 close
            150000 awaitReleased
            150000 att 5
            150000 open 5
            150000 hello ${hello(5)}
            150000 log CRP srv-1 up ms=0 att=5 proto=1 feats=rpc.exec conn=c-0001 srv=crd 0.2.0
            151000 ended proto
            151000 log CRP srv-1 down cause=proto after_ms=1000
            151000 log CRP srv-1 fallback cause=proto
            151000 close
            191000 awaitReleased
            552000 att 6
            552000 open 6
            552000 hello ${hello(6)}
            552000 log CRP srv-1 up ms=0 att=6 proto=1 feats=rpc.exec conn=c-0001 srv=crd 0.2.0
            567000 write 20
            582000 write 20
            587000 ended hung
            587000 log CRP srv-1 down cause=hung after_ms=35000
            587000 log CRP srv-1 fallback cause=hung
            587000 close
            587000 awaitReplaced
            593000 log CRP srv-1 off cause=flag-off
        """.trimIndent()
    }
}

/** The world of [CrpSshTraceTest]: a layer over an SSH transport that writes down everything it is asked for. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SshTrace(private val test: TestScope) {
    val server = "srv-1"
    val install = "android-706cbd7b"
    private val lines = ArrayList<String>()
    private fun now() = test.testScheduler.currentTime
    private fun say(what: String) { synchronized(lines) { lines += "${now()} $what" } }

    val link = MutableStateFlow<LinkState>(LinkState.Down)
    val manager = object : ExecTransportManager {
        override fun ensure(serverId: String) {}
        override fun session(serverId: String): Session? = null
        override suspend fun await(serverId: String, ms: Long): Session? = null
        override fun state(serverId: String): StateFlow<LinkState> = link
        override fun close(serverId: String) {}
        override fun onNetworkLost() {}
        override fun onNetworkAvailable() {}
        override fun generation(serverId: String): Long = 1
        override fun setKeepAlive(ms: Int) {}
        override fun closeStuck(serverId: String, gen: Long): Boolean { say("closeStuck $gen"); return true }
    }

    val flags = MutableStateFlow(
        CommFlags.Effective(
            pool = true, exec = true, hooks = false, lazy = false, fgDeadlink = false, warmTabs = 0, bgParkGraceS = 0, crd = true, crdEv = true,
        ),
    )

    val store = object : CrpAttemptStore {
        private var att = 0L
        override suspend fun nextAttempt(serverId: String): Long { say("att ${att + 1}"); return ++att }
        override suspend fun inputEpoch(serverId: String): String = "5f1c0e9a7b3d2c41"
    }

    private inner class Pipe(private val hello: (Pipe) -> Unit) : CrpPipe {
        val toClient = Channel<ByteArray?>(Channel.UNLIMITED)
        private var closed = false
        private var first = true
        override suspend fun read(): ByteArray? = if (closed) null else toClient.receive()
        override suspend fun write(bytes: ByteArray) {
            if (closed) throw IOException("closed")
            if (first) {
                first = false
                say("hello " + String(bytes, Charsets.ISO_8859_1).map { if (it in ' '..'~') it.toString() else "<%02x>".format(it.code) }.joinToString(""))
                hello(this)
            } else say("write ${bytes.size}")
        }
        override fun exitStatus(): Int? = 0
        override fun close() { say("close"); closed = true; toClient.trySend(null) }
    }

    private var opens = 0

    /** Until this completes the channel of the attempt before is held. */
    private var held: CompletableDeferred<Unit>? = null

    val ssh = object : CrpTransport {
        override suspend fun awaitReleased(onHeld: () -> Unit) {
            say("awaitReleased")
            held?.let { onHeld(); it.await(); say("released") }
        }
        override suspend fun awaitReplaced(awaitUp: suspend () -> Unit) { say("awaitReplaced"); awaitCancellation() }
        override fun ended(cause: CrpCause) = say("ended ${cause.wire}")
        override suspend fun open(): CrpPipe {
            val n = ++opens
            say("open $n")
            if (n == 1) throw IllegalStateException("no channel")
            return Pipe { p -> if (n != 3) p.toClient.trySend(welcomeBytes(listOf("rpc.exec"))) }.also { last = it }
        }
    }
    private lateinit var last: Pipe

    fun layer(more: (CrpLayer) -> Unit = {}): CrpLayer = CrpLayer(
        parent = test.backgroundScope, manager = manager, lease = { _: String -> error("no lease") as ExecLease },
        crdOn = { flags.value.crd }, crdFlow = { flags }, log = { say("log $it") }, windowReadable = { true },
        transportOf = { _, _ -> ssh }, queuedBytes = { null }, io = StandardTestDispatcher(test.testScheduler),
        evFactory = { null }, txFactory = { null },
    ).also(more)

    /** The whole story; [make] builds the layer. */
    fun run(make: (SshTrace) -> CrpLayer): List<String> {
        val layer = make(this)
        layer.attach(CrpAttach(store, install, { now() }, "1.0.600"))
        layer.ensure(server)
        pass(3_000)                                   // SSH is down: nothing is asked for
        link.value = LinkState.Up("test")
        pass(7_000)                                   // no channel, then up after the backoff
        layer.setForeground(false); pass(1_000); layer.setForeground(true); pass(1_000)
        last.toClient.trySend(null)                   // lost: a flap and the next step of the backoff
        held = CompletableDeferred()
        pass(12_000)
        say("status ${layer.status(server)}")
        held!!.complete(Unit); held = null
        pass(6_000)                                   // no WELCOME within 5 s
        pass(20_000)
        last.toClient.trySend(CrpCodec.encode(CrpType.BYE, buildJsonObject { put("code", "E_VERSION") }))
        pass(100_000)                                 // parked
        layer.retryNow(server); pass(1_000)
        last.toClient.trySend(CrpCodec.encode(CrpType.BYE, buildJsonObject { put("code", "E_PROTO") }))
        pass(1_000)
        link.value = LinkState.Down           // SSH goes during the backoff
        pass(400_000)
        link.value = LinkState.Up("test"); pass(40_000)  // then silence: hung
        pass(1_000)
        flags.value = flags.value.copy(crd = false); pass(3_000)
        return synchronized(lines) { lines.toList() }
    }

    private fun pass(ms: Long) { test.runCurrent(); test.advanceTimeBy(ms); test.runCurrent() }
}
