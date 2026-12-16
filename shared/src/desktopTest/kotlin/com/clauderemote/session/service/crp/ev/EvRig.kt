package com.clauderemote.session.service.crp.ev

import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpEvPos
import com.clauderemote.session.service.crp.conn.CrpKeyStrikes
import com.clauderemote.session.service.crp.conn.CrpStreamDeps
import com.clauderemote.session.service.crp.conn.CrpStreamDown
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.conn.CrpStreamLink
import com.clauderemote.session.service.crp.conn.CrpStreamUp
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertNotNull

/** What the app's stream handler may send on one attempt's link, recorded in order (B2b K3 test rig). */
internal class FakeEvLink(
    override val attempt: Long,
    override val feats: List<String> = listOf("ev", "sess", "tx", "term", "in", "rpc.exec", "gzip"),
    override val maxFrame: Int = 1 shl 20,
) : CrpStreamLink {
    /** Every call in order: `sub`, `sub:<ep>/<seq>`, `unsub`, `ack:<ep>/<seq>`, `barrier`, `fail:<cause>`. */
    val calls = CopyOnWriteArrayList<String>()
    val subs = CopyOnWriteArrayList<Pair<String, JsonObject>>()
    val unsubs = CopyOnWriteArrayList<Pair<String, JsonObject>>()
    val acks = CopyOnWriteArrayList<CrpEvPos>()
    val failures = CopyOnWriteArrayList<Pair<CrpCause, String>>()
    @Volatile var subThrows: Throwable? = null
    /** `sub` awaits this (e.g. a cancelled Deferred: K's write in a scope of an attempt that is gone, RABPb-2 q5). */
    @Volatile var subAwaits: Deferred<Boolean>? = null
    @Volatile var unsubThrows: Throwable? = null
    /** Thrown by the next `unsub` only (RKBPc-1: a fault the repeated UNSUB does not meet again). */
    @Volatile var unsubThrowsOnce: Throwable? = null
    /** Thrown by `failAttempt` after it was recorded (a foreign cancellation that reaches the worker loop). */
    @Volatile var failThrows: Throwable? = null
    @Volatile var ackThrows: Throwable? = null
    /** What `ack` answers: false = the attempt already ended (the contract's word), no refusal. */
    @Volatile var ackReturns = true
    @Volatile var ackCalls = 0

    override suspend fun sub(st: String, hdr: JsonObject): Boolean {
        subThrows?.let { throw it }
        subAwaits?.let { if (!it.await()) return false }
        subs += st to hdr
        calls += if (hdr.isEmpty()) "sub" else "sub:${(hdr["ep"] as kotlinx.serialization.json.JsonPrimitive).content}/${(hdr["seq"] as kotlinx.serialization.json.JsonPrimitive).content}"
        return true
    }

    override suspend fun unsub(st: String, hdr: JsonObject): Boolean {
        unsubThrows?.let { throw it }
        unsubThrowsOnce?.let { unsubThrowsOnce = null; throw it }
        unsubs += st to hdr; calls += "unsub"; return true
    }

    override fun ack(ev: CrpEvPos?, tx: Map<String, Long>?): Boolean {
        ackCalls++
        ackThrows?.let { throw it }
        if (!ackReturns) return false
        if (ev != null) { acks += ev; calls += "ack:${ev.ep}/${ev.seq}" }
        return true
    }

    override suspend fun barrier(): Boolean { calls += "barrier"; return true }

    override fun failAttempt(cause: CrpCause, code: String) {
        failures += cause to code; calls += "fail:${cause.wire}"
        failThrows?.let { throw it }
    }
}

/** Records what the consumer saw, in order. */
internal class RecConsumer : EvConsumer {
    /** `clock`, `line:<text>`, `phase:<Class>` in call order. */
    val events = CopyOnWriteArrayList<String>()
    class Line(val attempt: Long, val src: String, val bytes: ByteArray) { val text: String get() = String(bytes, Charsets.UTF_8) }
    val lines = CopyOnWriteArrayList<Line>()
    class Clock(val attempt: Long, val skewMs: Long, val errMs: Long)
    val clocks = CopyOnWriteArrayList<Clock>()
    val phases = CopyOnWriteArrayList<EvPhase>()
    @Volatile var onLineHook: (Line) -> Unit = {}
    @Volatile var throwOnLine = false

    override fun onClock(attempt: Long, skewMs: Long, errMs: Long) { events += "clock"; clocks += Clock(attempt, skewMs, errMs) }

    override fun onLine(attempt: Long, src: String, bytes: ByteArray) {
        val l = Line(attempt, src, bytes)
        events += "line:${l.text}"
        onLineHook(l)
        lines += l
        if (throwOnLine) error("consumer bug")
    }

    override fun onPhase(phase: EvPhase) { events += "phase:${phase::class.simpleName}"; phases += phase }

    fun texts(): List<String> = lines.map { it.text }
}

internal class EvRig(
    scope: CoroutineScope, io: CoroutineDispatcher, clock: () -> Long,
    wall: () -> Long = { 99_000L },
    factory: (CrpStreamDeps) -> CrpEvSource? = { newCrpEvSource(it) },
) {
    val logs = CopyOnWriteArrayList<String>()
    val deps = CrpStreamDeps(
        serverId = "srv-1", scope = scope, io = io, clock = clock, wallClock = wall, log = { logs += it },
        keyStrikes = object : CrpKeyStrikes {
            override fun strike(serverId: String, st: String, key: String, nowMs: Long) = false
            override fun isOff(serverId: String, st: String, key: String) = false
        },
    )
    val src: CrpEvSource = assertNotNull(factory(deps), "BP implements the ev source (newCrpEvSource)")

    /** One attempt: `helloResume()` (the event loop asks before HELLO), then Up. */
    fun up(
        link: FakeEvLink, stream: JsonObject? = streamInfo(EP, 0), resumed: String? = null, nowMs: Long? = 1_000L,
        wallAtWelcome: Long = 1_500L, handshakeMs: Long = 40L,
    ): JsonObject? {
        val hello = src.helloResume()
        src.onUp(CrpStreamUp(link, link.attempt, nowMs, wallAtWelcome, handshakeMs, stream, resumed, link.feats))
        return hello
    }

    fun frames(attempt: Long, vararg f: CrpFrame) { for (x in f) src.onFrame(attempt, x) }

    fun down(attempt: Long, cause: CrpCause = CrpCause.EOF, end: CrpStreamEnd = CrpStreamEnd.RETRY) = src.onDown(CrpStreamDown(attempt, cause, end))

    companion object {
        const val EP = "a1b2c3d4"

        fun streamInfo(ep: String, last: Long, first: Long = 1): JsonObject = buildJsonObject { put("ep", ep); put("first", first); put("last", last) }

        fun evFrame(seq: Long, text: String = "line-$seq", ep: String = EP, srcName: String = "events"): CrpFrame = CrpFrame(
            CrpType.EV, CrpType.EV.code,
            buildJsonObject { put("st", "ev"); put("ep", ep); put("seq", seq); put("src", srcName); put("at", 1_793_990_000_000L) },
            text.toByteArray(Charsets.UTF_8),
        )

        fun snapFrame(s: Long, from: Long, reason: String, ep: String = EP): CrpFrame = CrpFrame(
            CrpType.SNAP, CrpType.SNAP.code,
            buildJsonObject { put("st", "ev"); put("ep", ep); put("seq", s); put("from", from); put("reason", reason) }, null,
        )

        fun errFrame(code: String, re: String): CrpFrame = CrpFrame(
            CrpType.ERR, CrpType.ERR.code, buildJsonObject { put("code", code); put("re", re); put("st", "ev") }, null,
        )
    }
}
