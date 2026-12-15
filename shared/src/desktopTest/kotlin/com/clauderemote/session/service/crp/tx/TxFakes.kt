package com.clauderemote.session.service.crp.tx

import com.clauderemote.session.service.TranscriptSink
import com.clauderemote.session.service.crp.CrpGolden
import com.clauderemote.session.service.TxRoute
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpEvPos
import com.clauderemote.session.service.crp.conn.CrpKeyStrikes
import com.clauderemote.session.service.crp.conn.CrpStreamDeps
import com.clauderemote.session.service.crp.conn.CrpStreamDown
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.conn.CrpStreamInvalid
import com.clauderemote.session.service.crp.conn.CrpStreamLink
import com.clauderemote.session.service.crp.conn.CrpStreamUp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.assertNotNull

/**
 * The session id a wire wid names: `<sessionId>.<gen>` (dodatek B2bc-2 V3) or, for a source that sends the session id itself,
 * the wid as it is. Test ids never contain a dot, so both forms read the same.
 */
internal fun sidOf(wire: String): String = if ('.' in wire) wire.substringBeforeLast('.') else wire

/** A [CrpStreamLink] that records what the source did, in one ordered log shared with the sink ([log]). */
internal class FakeTxLink(val log: MutableList<String>, override val attempt: Long = 1, override val feats: List<String> = listOf("rpc.exec", "tx", "gzip")) : CrpStreamLink {
    override val maxFrame: Int = 65_536
    class Sub(val st: String, val hdr: JsonObject) {
        /** The wid on the wire. */
        val wid: String get() = (hdr["wid"] as JsonPrimitive).content
        /** The session it names. */
        val sid: String get() = sidOf(wid)
        val off: Long get() = (hdr["off"] as JsonPrimitive).content.toLong()
        val enc: String get() = (hdr["enc"] as JsonPrimitive).content
        val uuid: String get() = (hdr["uuid"] as JsonPrimitive).content
        val cwd: String get() = (hdr["cwd"] as JsonPrimitive).content
    }

    val subs = ArrayList<Sub>()
    /** Wire wids of every UNSUB, in order. */
    val unsubs = ArrayList<String>()
    /** Every `ack(...)` call as given, by wire wid (the real link merges and takes the maximum; here the raw call decides). */
    val acks = ArrayList<Pair<String, Long>>()
    var autoBarrier = true
    val barriers = ArrayList<CompletableDeferred<Boolean>>()
    var barrierCalls = 0
    /** A rule the link refuses to build a SUB for (KCH-6): [CrpStreamInvalid]. */
    var refuse: ((JsonObject) -> String?)? = null
    var subResult = true
    /** The next UNSUB / ACK throws [CrpStreamInvalid] (RKCT-8). */
    var unsubThrows = false
    var ackThrows = false

    override suspend fun sub(st: String, hdr: JsonObject): Boolean {
        refuse?.invoke(hdr)?.let { throw CrpStreamInvalid(it) }
        subs += Sub(st, hdr); log += "sub ${hdr["wid"].plain()}"
        return subResult
    }

    override suspend fun unsub(st: String, hdr: JsonObject): Boolean {
        if (unsubThrows) { unsubThrows = false; throw CrpStreamInvalid("unsub") }
        val w = hdr["wid"].plain(); unsubs += w; log += "unsub $w"; return true
    }

    override fun ack(ev: CrpEvPos?, tx: Map<String, Long>?): Boolean {
        if (ackThrows) { ackThrows = false; throw CrpStreamInvalid("ack") }
        tx?.forEach { (w, o) -> acks += w to o; log += "ack $w $o" }
        return true
    }

    override suspend fun barrier(): Boolean {
        barrierCalls++; log += "barrier"
        if (autoBarrier) return true
        val d = CompletableDeferred<Boolean>(); barriers += d
        return d.await()
    }

    override fun failAttempt(cause: CrpCause, code: String) { log += "fail $code" }

    /** ACK values of every wid of session [sid]. */
    fun acksOf(sid: String): List<Long> = acks.filter { sidOf(it.first) == sid }.map { it.second }
    fun acksOfWire(wire: String): List<Long> = acks.filter { it.first == wire }.map { it.second }
    /** The sessions of the UNSUBs, in order. */
    val unsubSids: List<String> get() = unsubs.map { sidOf(it) }
    /** The wid of the last SUB of [sid] on this link ([sid] itself when there was none). */
    fun wireOf(sid: String): String = subs.lastOrNull { it.sid == sid }?.wid ?: sid

    private fun kotlinx.serialization.json.JsonElement?.plain(): String = (this as? JsonPrimitive)?.content ?: "?"
}

internal class FakeTxSink(val log: MutableList<String>) : TranscriptSink {
    class Delta(val serverId: String, val route: TxRoute, val sessionId: String, val u: String, val f: Long, val o: Long, val bytes: ByteArray, val reset: Boolean, val wire: Int)
    val deltas = ArrayList<Delta>()
    var accept = true
    override fun onDelta(serverId: String, route: TxRoute, sessionId: String, u: String, f: Long, o: Long, bytes: ByteArray, reset: Boolean, wireBytes: Int): Boolean {
        deltas += Delta(serverId, route, sessionId, u, f, o, bytes, reset, wireBytes)
        log += "delta $sessionId $f $o"
        return accept
    }
    fun of(sessionId: String) = deltas.filter { it.sessionId == sessionId }
}

internal class FakeTxListener : CrpTxListener {
    val events = ArrayList<String>()
    class Fallback(val sessionId: String, val cause: String, val forLife: Boolean)
    val fallbacks = ArrayList<Fallback>()
    override fun onTxUp(serverId: String, attempt: Long) { events += "up $attempt" }
    override fun onTxDown(serverId: String, attempt: Long, cause: CrpCause, end: CrpStreamEnd) { events += "down $attempt ${end.name}" }
    override fun onWidFallback(serverId: String, sessionId: String, cause: String, forLife: Boolean) {
        fallbacks += Fallback(sessionId, cause, forLife); events += "fallback $sessionId $cause $forLife"
    }
}

/** The real rule of `CrpProcessState.keyStrike`: the 3rd strike of a key within 10 minutes switches it off. */
internal class FakeKeyStrikes : CrpKeyStrikes {
    val strikes = HashMap<String, MutableList<Long>>()
    val off = HashSet<String>()
    override fun strike(serverId: String, st: String, key: String, nowMs: Long): Boolean {
        val l = strikes.getOrPut("$serverId/$st/$key") { ArrayList() }
        l.removeAll { nowMs - it > 600_000 }
        l += nowMs
        if (l.size >= 3) off += "$serverId/$st/$key"
        return l.size >= 3
    }
    override fun isOff(serverId: String, st: String, key: String) = "$serverId/$st/$key" in off
    fun count(key: String) = strikes["srv/tx/$key"]?.size ?: 0
}

internal const val U1 = "0f8e2c1a-1111-4222-8333-944455556666"
internal const val U2 = "1a2b3c4d-0000-4000-8000-000000000001"

/** One server's tx source on a virtual clock, with the fakes wired (D18: the source comes ONLY through the factory). */
internal class TxEnv(
    val t: TestScope, feats: List<String> = listOf("rpc.exec", "tx", "gzip"), attempt: Long = 1, scope: CoroutineScope = t.backgroundScope,
    io: CoroutineDispatcher = StandardTestDispatcher(t.testScheduler),
) {
    val log = ArrayList<String>()
    var link = FakeTxLink(log, attempt, feats)
    val sink = FakeTxSink(log)
    val listener = FakeTxListener()
    val strikes = FakeKeyStrikes()
    val lines = ArrayList<String>()
    val deps = CrpStreamDeps(
        serverId = "srv", scope = scope, io = io,
        clock = { t.testScheduler.currentTime }, wallClock = { 1_700_000_000_000 + t.testScheduler.currentTime },
        log = { lines += it }, keyStrikes = strikes,
    )
    val src: CrpTxSource = assertNotNull(newCrpTxSource(deps), "the factory builds a tx source")

    fun open() { src.open(sink, listener); t.runCurrent() }
    fun up(l: FakeTxLink = link) {
        link = l
        src.onUp(CrpStreamUp(l, l.attempt, nowMs = 1_700_000_000_000, wallAtWelcomeMs = 1_700_000_000_000, handshakeMs = 20, stream = null, resumed = null, feats = l.feats))
        t.runCurrent()
    }
    fun down(end: CrpStreamEnd = CrpStreamEnd.RETRY, cause: CrpCause = CrpCause.EOF, l: FakeTxLink = link) {
        src.onDown(CrpStreamDown(l.attempt, cause, end)); t.runCurrent()
    }
    fun watch(sid: String, uuid: String = U1, cwd: String = "~/p", off: Long = 0) { src.watch(sid, uuid, cwd) { off }; t.runCurrent() }
    /** The wire wid of the last SUB of [sid] on the current link. */
    fun wire(sid: String): String = link.wireOf(sid)
    /**
     * A piece as the daemon sends it for session [sid]: on the wid of its last SUB unless [wire] names another, its `enc` the one
     * of that SUB (the blob is compressed here when that is gzip).
     */
    fun piece(sid: String, f: Long, o: Long, blob: ByteArray, u: String = U1, more: Boolean = false, reset: Boolean = false, attempt: Long = link.attempt, wire: String = wire(sid)) {
        val enc = link.subs.lastOrNull { it.wid == wire }?.enc ?: "none"
        src.onFrame(attempt, txFrame(wire, u, f, o, if (enc == "gzip") gz(blob) else blob, more, reset, enc)); t.runCurrent()
    }
    /** A golden frame, on the wid of the last SUB of the session the vector's wid names (the vectors predate wid generations). */
    fun replay(fr: CrpGolden.Frame) {
        val h = JsonObject(fr.header + ("wid" to JsonPrimitive(wire(fr.header.str("wid")))))
        src.onFrame(link.attempt, CrpFrame(CrpType.TX, 0x22, h, fr.blob)); t.runCurrent()
    }
    /** A piece with the bytes of [text] at [f]. */
    fun text(sid: String, f: Long, text: String, u: String = U1, more: Boolean = false, reset: Boolean = false, wire: String = wire(sid)): Long {
        val b = text.toByteArray(); piece(sid, f, f + b.size, b, u, more, reset, wire = wire); return f + b.size
    }
    fun refuse(sid: String, code: String, re: String = "SUB", wire: String = wire(sid)) {
        src.onSubRefused(link.attempt, CrpFrame(CrpType.ERR, 0x06, buildJsonObject { put("code", code); put("re", re); put("st", "tx"); put("wid", wire) }, null)); t.runCurrent()
    }
    fun advance(ms: Long) { t.advanceTimeBy(ms); t.runCurrent() }
}

internal fun txFrame(wid: String, u: String, f: Long, o: Long, blob: ByteArray, more: Boolean = false, reset: Boolean = false, enc: String = "none"): CrpFrame {
    val h = buildJsonObject {
        put("wid", wid); put("u", u); put("f", f); put("o", o); put("enc", enc)
        if (more) put("more", true)
        if (reset) put("reset", true)
    }
    return CrpFrame(CrpType.TX, 0x22, h, blob)
}

internal fun gz(b: ByteArray): ByteArray {
    val o = ByteArrayOutputStream(); GZIPOutputStream(o).use { it.write(b) }; return o.toByteArray()
}

internal fun JsonObject.str(k: String): String = (this[k] as JsonPrimitive).content
internal fun JsonObject.lng(k: String): Long = (this[k] as JsonPrimitive).content.toLong()
internal fun JsonObject.bool(k: String): Boolean = (this[k] as JsonPrimitive).content.toBoolean()
