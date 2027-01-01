package com.clauderemote.session.service.crp.term

import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecTransportManager
import com.clauderemote.session.service.LinkState
import com.clauderemote.session.service.crp.FakeAttemptStore
import com.clauderemote.session.service.crp.FakeCrd
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpSee
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpPipe
import com.clauderemote.session.service.crp.conn.CrpStreamDeps
import com.clauderemote.session.service.crp.conn.CrpTransport
import com.clauderemote.session.service.crp.ev.CrpEvSource
import com.clauderemote.session.service.crp.layer.CrpAttach
import com.clauderemote.session.service.crp.layer.CrpLayer
import com.clauderemote.session.service.crp.welcomeWith
import com.clauderemote.session.service.term.CrdTermLink
import com.clauderemote.session.service.term.CrdTermSink
import com.clauderemote.session.service.term.TermNotice
import com.clauderemote.session.service.term.TermPhase
import com.jcraft.jsch.Session
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The terminals of a [CrpLayer] over [FakeCrd] in virtual time. The daemon answers PINGs while [alive]; the rest a test plays. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class CrpTermRig(val ts: TestScope, direct: Boolean = false, evFactory: (CrpStreamDeps) -> CrpEvSource? = { null }) {
    val server = "srv-1"
    val now0 = 1_793_990_000_000L
    val feats = listOf("ev", "tx", "in.once", "term.pty", "rpc.exec", "gzip")
    val logs = ArrayList<String>()
    val fake = FakeCrd()
    private val way = if (!direct) fake else object : CrpTransport by fake {
        override suspend fun open(): CrpPipe {
            val pipe = fake.open()
            return object : CrpPipe by pipe { override val direct = true }
        }
    }
    val transport = MutableStateFlow<LinkState>(LinkState.Up("test"))
    var transportGen = 1L

    private val manager = object : ExecTransportManager {
        override fun ensure(serverId: String) {}
        override fun session(serverId: String): Session? = null
        override suspend fun await(serverId: String, ms: Long): Session? = null
        override fun state(serverId: String): StateFlow<LinkState> = transport
        override fun close(serverId: String) {}
        override fun onNetworkLost() {}
        override fun onNetworkAvailable() {}
        override fun generation(serverId: String): Long = transportGen
        override fun setKeepAlive(ms: Int) {}
        override fun closeStuck(serverId: String, gen: Long): Boolean = true
    }

    fun flags(term: Boolean = true, crd: Boolean = true, ev: Boolean = false) = CommFlags.Effective(
        pool = true, exec = true, hooks = true, lazy = false, fgDeadlink = false, warmTabs = 0, bgParkGraceS = 0,
        crd = crd, crdEv = ev, crdTerm = term,
    )

    val flag = MutableStateFlow(flags())
    val layer = CrpLayer(
        parent = ts.backgroundScope, manager = manager, lease = { error("no lease") }, crdOn = { flag.value.crd }, crdFlow = { flag },
        log = { logs += it }, windowReadable = { true }, transportOf = { _, _ -> way }, queuedBytes = { null },
        io = StandardTestDispatcher(ts.testScheduler), wallClock = { ts.testScheduler.currentTime }, evFactory = evFactory, txFactory = { null },
        tabOf = { _, sid -> "tab-of-$sid" },
    ).also { it.attach(CrpAttach(FakeAttemptStore(), "android-706cbd7b", { ts.testScheduler.currentTime }, "1.0.600")) }

    /** How often the tabs were told that the terminals are ready. */
    var readies = 0
    init { layer.terminals.onReady = { check(it == server && layer.terminals.ready(it)); readies++ } }

    lateinit var conn: FakeCrd.Conn
    var alive = true

    /** What the client sent, but HELLO, STATE and PING; [take] empties it. */
    private val got = ArrayList<CrpFrame>()

    val time get() = ts.testScheduler.currentTime

    /** The next connection gets its WELCOME; false = the client opened none. */
    fun welcome(with: List<String> = feats): Boolean {
        ts.runCurrent()
        conn = fake.opened.tryReceive().getOrNull() ?: return false
        conn.welcomeWith(with, now = now0 + time)
        run()
        return true
    }

    fun up(with: List<String> = feats) = apply {
        layer.ensure(server)
        check(welcome(with))
    }

    fun run() {
        do {
            ts.runCurrent()
            var more = false
            while (true) {
                val f = conn.fromClient.tryReceive().getOrNull() ?: break
                more = true
                when (f.type) {
                    CrpType.PING -> if (alive) conn.frame(CrpType.PONG, buildJsonObject { put("t", f.int("t")!!) })
                    CrpType.HELLO, CrpType.STATE -> Unit
                    else -> got += f
                }
            }
        } while (more)
        fake.all.forEach { c -> assertNull(c.violation, "crd would end the whole connection") }
    }

    fun pass(ms: Long) {
        var left = ms
        while (left > 0) {
            val step = minOf(left, 50)
            ts.advanceTimeBy(step)
            run()
            left -= step
        }
    }

    fun take(): List<CrpFrame> { run(); return got.toList().also { got.clear() } }

    /** The TINs among what was sent since the last look: `k:text`. */
    fun tins(): List<String> = take().filter { it.type == CrpType.TIN }.map { it.str("k") + ":" + it.blob!!.decodeToString() }

    fun types(): String = take().joinToString(" ") { f -> f.type!!.name + if (f.bool("renew") == true) "+renew" else "" }

    inner class Sink : CrdTermSink {
        val text = StringBuilder()
        val outs = ArrayList<ByteArray>()
        val waiting = ArrayDeque<(Boolean) -> Unit>()
        var auto = true
        val ended = ArrayList<Pair<String?, String?>>()
        var onOutput: () -> Unit = {}
        var onEnded: () -> Unit = {}
        override fun output(data: ByteArray, processed: (Boolean) -> Unit) {
            outs += data
            text.append(data.decodeToString())
            onOutput()
            if (auto) processed(true) else waiting += processed
        }
        val notices = ArrayList<TermNotice>()
        override fun notice(n: TermNotice) { notices += n }
        /** The questions about Claude's box, and how each is answered. */
        var asks = 0
        var onAsk: ((Boolean) -> Unit) -> Unit = { it(true) }
        override fun takesText(answer: (Boolean) -> Unit) { asks++; onAsk(answer) }

        /** What the display shows, and how the question is answered. */
        var box = false
        var other: CrpSee? = null
        var looks = 0
        var onLook: ((CrpSee?) -> Unit) -> Unit = { it(if (box) CrpSee.BOX else other) }
        override fun shows(answer: (CrpSee?) -> Unit) { looks++; onLook(answer) }
        var arrivals = 0
        override fun arrived() { arrivals++ }
        override fun ended(state: String?, reason: String?) { ended += state to reason; onEnded() }
    }

    inner class Term(quiet: Boolean = false, val sid: String = "claude-server-a", marker: String = "dev_a") {
        val sink = Sink()
        val link: CrdTermLink = layer.terminals.attach(server, sid, marker, 120, 40, quiet, sink)
        val notices get() = sink.notices
        var gen = 0L
        var o = 0L
        val phase: TermPhase get() { run(); return link.phase.value }

        /** Reads the SUB and answers it. */
        fun attached(): CrpFrame {
            val sub = take().last { it.type == CrpType.SUB && it.str("sid") == sid }
            gen = sub.int("gen")!!
            o = 0
            state("attached")
            return sub
        }

        fun state(word: String, reason: String? = null) =
            send(CrpType.TSTATE) { put("state", word); if (reason != null) put("reason", reason) }

        fun out(b: ByteArray, redraw: Boolean = false, painted: Boolean = false, renew: Boolean = false) {
            o += b.size
            send(CrpType.TOUT, b) {
                put("o", o)
                if (redraw) put("redraw", true)
                if (painted) put("painted", true)
                if (renew) put("renew", true)
            }
        }

        fun out(s: String, redraw: Boolean = false, painted: Boolean = false, renew: Boolean = false) = out(s.toByteArray(), redraw, painted, renew)

        fun ack(from: Long, n: Long, st: String = "applied", code: String? = null, gen: Long = this.gen) = send(CrpType.TINACK, gen = gen) {
            put("from", from); put("n", n); put("st", st); if (code != null) put("code", code)
        }

        private fun send(type: CrpType, blob: ByteArray? = null, gen: Long = this.gen, more: JsonObjectBuilder.() -> Unit) {
            conn.frame(type, buildJsonObject { put("sid", sid); put("gen", gen); more() }, blob)
            run()
        }

        /** On the display with its image ACKed. */
        fun live() = apply {
            link.shown(true)
            attached()
            out("$ ", painted = true)
            assertEquals(TermPhase.LIVE, phase)
            take()
        }
    }

    fun term(quiet: Boolean = false, sid: String = "claude-server-a") = Term(quiet, sid)
}

internal fun CrpFrame.acked(sid: String = "claude-server-a"): Long =
    (header["acks"] as JsonObject)["term.pty"]!!.jsonObject[sid]!!.jsonObject["o"]!!.jsonPrimitive.long
