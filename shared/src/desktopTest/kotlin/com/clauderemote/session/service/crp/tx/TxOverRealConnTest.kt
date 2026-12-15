package com.clauderemote.session.service.crp.tx

import com.clauderemote.session.service.crp.CrpGolden
import com.clauderemote.session.service.crp.FakeAttemptStore
import com.clauderemote.session.service.crp.FakeCrd
import com.clauderemote.session.service.crp.answerPings
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpConnection
import com.clauderemote.session.service.crp.conn.CrpRetryPolicy
import com.clauderemote.session.service.crp.conn.CrpStreamDeps
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crp.welcomeWith
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * TX-4 (dodatek B2bc-4 §1.3; dodatek 1 §3.7; zadání B2c T5 "Golden: vektory 10, 11, 25, 26 přes FakeCrd"): the real tx source
 * behind a real [CrpConnection] and its real link over [FakeCrd], in virtual time. The golden TX frames are replayed with their
 * wid rewritten to the wire wid the client SUBscribed (the vectors predate wid generations, dodatek B2bc-2 V3); every piece's ACK
 * is read off the wire. W1 against the real link (`CrpStreamLinkImpl` refuses a SUB of a held wid as `tx-resub`): the CTc1
 * scenario leaves no `tx-resub`. D18 (c): green on BASE, mutant "a rotation reuses the wire wid" (the link then refuses it).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TxOverRealConnTest {
    private val serverId = "srv-1"
    private val lines = ArrayList<String>()
    private val txOnly = listOf("rpc.exec", "tx")

    @BeforeTest fun fresh() { CrpProcessState.resetForTest() }
    @AfterTest fun clean() { CrpProcessState.resetForTest() }

    private class Rig(val src: CrpTxSource, val conn: CrpConnection, val fake: FakeCrd, val sink: FakeTxSink, val listener: FakeTxListener) {
        /** Every frame the client sent except PINGs, over every connection, in order. */
        val wire = ArrayList<CrpFrame>()
    }

    private fun TestScope.rig(): Rig {
        val deps = CrpStreamDeps(
            serverId = serverId, scope = backgroundScope, io = StandardTestDispatcher(testScheduler),
            clock = { testScheduler.currentTime }, wallClock = { 1_700_000_000_000 + testScheduler.currentTime },
            log = { synchronized(lines) { lines += it } }, keyStrikes = FakeKeyStrikes(),
        )
        val src = newCrpTxSource(deps)!!
        val fake = FakeCrd()
        val conn = CrpConnection(
            serverId = serverId, transport = fake, store = FakeAttemptStore(), dev = "android-706cbd7b", app = "1.0.600",
            scope = backgroundScope, io = StandardTestDispatcher(testScheduler), clock = { testScheduler.currentTime },
            random = Random(7), log = { synchronized(lines) { lines += it } }, policy = CrpRetryPolicy(Random(7)),
            streams = listOf(src), wallClock = { 1_700_000_000_000 + testScheduler.currentTime },
        )
        val sink = FakeTxSink(ArrayList()); val listener = FakeTxListener()
        src.open(sink, listener)
        return Rig(src, conn, fake, sink, listener)
    }

    /** The next connection's handshake, then [ms] of a daemon that answers PINGs (the barriers included). */
    private suspend fun TestScope.connect(r: Rig, ms: Long = 3_000): FakeCrd.Conn {
        val c = r.fake.next()
        r.wire += c.expect(CrpType.HELLO)
        c.welcomeWith(txOnly)
        runCurrent()
        pump(r, c, ms)
        return c
    }

    private fun TestScope.pump(r: Rig, c: FakeCrd.Conn, ms: Long = 2_000) { r.wire += answerPings(c, ms) }

    private fun Rig.subs(): List<CrpFrame> = wire.filter { it.type == CrpType.SUB }
    private fun Rig.lastSubOf(sid: String): String = subs().last { sidOf(it.str("wid")!!) == sid }.str("wid")!!
    private fun Rig.acksOf(wid: String): List<Long> =
        wire.filter { it.type == CrpType.ACK }.mapNotNull { (it["tx"] as? JsonObject)?.get(wid)?.jsonPrimitive?.long }

    private fun FakeCrd.Conn.tx(fr: CrpGolden.Frame, wire: String) =
        frame(CrpType.TX, JsonObject(fr.header + ("wid" to JsonPrimitive(wire))), fr.blob)

    /** One golden vector: SUB as the vector's, its TX frames on the client's wire wid, one ACK frame per piece on the wire. */
    private fun vector(n: String, wireOff: Long? = null, check: (Rig, String, List<CrpGolden.Frame>) -> Unit) = runTest {
        val v = CrpGolden.byNumber(n)
        val sub = CrpGolden.frames(v).first { it.typeName == "SUB" }.header
        val r = rig()
        r.src.watch(sub.str("wid"), sub.str("uuid"), sub.str("cwd")) { sub.lng("off") }
        r.conn.start()
        val c = connect(r)
        val wire = r.lastSubOf(sub.str("wid"))
        val s = r.subs().single()
        assertEquals(1, r.wire.count { it.type == CrpType.HELLO })
        assertEquals(sub.str("uuid"), s.str("uuid")); assertEquals(wireOff ?: sub.lng("off"), s.int("off"))
        assertTrue(r.src.active(sub.str("wid")), "the barrier came back over the real link")
        val txs = CrpGolden.frames(v).filter { it.typeName == "TX" }
        for (t in txs) {
            c.tx(t, wire); runCurrent()
            pump(r, c, 1_000)
            assertEquals(t.header.lng("o"), r.acksOf(wire).lastOrNull(), "the ACK of this piece is on the wire: ${r.wire}")
        }
        assertEquals(txs.size, r.acksOf(wire).size, "one ACK frame per piece: ${r.acksOf(wire)}")
        check(r, wire, txs)
        assertTrue(lines.none { "tx-resub" in it }, lines.toString())
    }

    @Test fun vector10OverTheRealConnection() = vector("10") { r, wire, txs ->
        val ex = CrpGolden.expect(CrpGolden.byNumber("10"))["model"] as JsonObject
        val d = r.sink.deltas.single()
        assertEquals(ex.lng("f"), d.f); assertEquals(ex.lng("o"), d.o); assertEquals(ex.bool("reset"), d.reset)
        assertContentEquals(txs.single().blob, d.bytes)
        assertEquals(listOf(907L), r.acksOf(wire))
    }

    @Test fun vector11OverTheRealConnection() = vector("11") { r, wire, txs ->
        val d = r.sink.deltas.single()
        assertEquals(0, d.f); assertEquals(256, d.o); assertTrue(d.reset); assertContentEquals(txs.single().blob, d.bytes)
        assertEquals(listOf(256L), r.acksOf(wire))
    }

    @Test fun vector25OverTheRealConnection() = vector("25") { r, wire, txs ->
        assertTrue(txs.size >= 2)
        val d = r.sink.deltas.single()
        assertEquals(8, d.f); assertEquals(70_094, d.o); assertEquals(70_086, d.bytes.size)
        assertEquals(listOf(49_160L, 70_094L), r.acksOf(wire), "an ACK for every piece, each on the wire")
    }

    @Test fun vector26OverTheRealConnection() = vector("26", wireOff = -1) { r, wire, txs ->
        val d = r.sink.deltas.single()
        assertEquals(205_009, d.f); assertEquals(205_017, d.o); assertTrue(d.reset)
        assertEquals(listOf(txs.single().header.lng("o")), r.acksOf(wire))
    }

    /**
     * W1 with the real link (CTc1 scenario): two rotations, a reset, unwatch + watch, a daemon refusal, a Down and an Up. Every
     * SUB carries a wire wid never seen before, the old generation is UNSUBscribed before the next SUB of its session, the link
     * refuses nothing (`tx-resub`), the only fallback is the refusal the daemon sent, and the session is live again after the Up.
     */
    @Test fun theCtc1ScenarioOverTheRealLinkLeavesNoResub() = runTest {
        val l1 = "{\"type\":\"user\",\"n\":1}\n"
        val r = rig()
        r.src.watch("a", U1, "~/p") { 0 }
        r.conn.start()
        val c1 = connect(r)
        r.src.watch("a", U2, "~/p") { 0 }; pump(r, c1)                 // rotation 1
        r.src.watch("a", U1, "~/p") { 0 }; pump(r, c1)                 // rotation 2
        val w = r.lastSubOf("a")
        c1.frame(CrpType.TX, buildJsonObject { put("wid", w); put("u", U1); put("f", 0); put("o", l1.length); put("enc", "none") }, l1.toByteArray())
        c1.frame(CrpType.TX, buildJsonObject { put("wid", w); put("u", U1); put("f", 0); put("o", l1.length); put("enc", "none"); put("reset", true) }, l1.toByteArray())
        pump(r, c1)                                                    // a reset after an ACK
        // (the reset after an ACK is a rebase: a new wid)
        r.src.unwatch("a"); r.src.watch("a", U1, "~/p") { 0 }; pump(r, c1)  // unwatch and watch of the same uuid
        val busy = r.lastSubOf("a")
        c1.frame(CrpType.ERR, buildJsonObject { put("code", "E_BUSY"); put("re", "SUB"); put("st", "tx"); put("wid", busy) })
        pump(r, c1)                                                    // the daemon refuses that SUB
        c1.eof()                                                       // Down
        runCurrent()
        val c2 = connect(r, 5_000)                                     // Up of the next attempt
        val subs = r.subs().map { it.str("wid")!! }
        assertEquals(6, subs.size, "SUBs on the wire (2 rotations, the rebase, the rewatch, the Up): $subs")
        assertEquals(subs.size, subs.toSet().size, "no wire wid twice, not on the next connection: $subs")
        // per connection, a SUB of a session never leaves while another wid of it is SUBscribed
        val held = HashSet<String>(); var doubleHeld = 0
        for (f in r.wire) when (f.type) {
            CrpType.HELLO -> held.clear()
            CrpType.SUB -> { if (held.any { sidOf(it) == sidOf(f.str("wid")!!) }) doubleHeld++; held += f.str("wid")!! }
            CrpType.UNSUB -> held -= f.str("wid")!!
            else -> {}
        }
        assertEquals(0, doubleHeld, "the old generation is UNSUBscribed first: ${r.wire.filter { it.type == CrpType.SUB || it.type == CrpType.UNSUB }.map { "${it.type} ${it.str("wid")}" }}")
        assertTrue(lines.none { "tx-resub" in it }, "the link refused no SUB: $lines")
        assertEquals(listOf("busy"), r.listener.fallbacks.map { it.cause }, "only the refusal the daemon sent")
        assertTrue(r.src.active("a"), "the session is live again on the new connection")
        assertEquals(2, r.sink.deltas.size, "the piece and its reset: ${r.sink.deltas.map { "${it.f}-${it.o} ${it.reset}" }}")
        c2.nothingMoreSent()
    }
}
