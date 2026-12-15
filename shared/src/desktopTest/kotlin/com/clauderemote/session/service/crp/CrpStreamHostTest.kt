package com.clauderemote.session.service.crp

import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.codec.CrpCodec
import com.clauderemote.session.service.crp.codec.CrpJson
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpLink
import com.clauderemote.session.service.crp.conn.CrpStreamLinkImpl
import com.clauderemote.session.service.crp.conn.CrpWriter
import com.clauderemote.session.service.crp.rpc.CrpRemoteExec
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpConnection
import com.clauderemote.session.service.crp.conn.CrpEvPos
import com.clauderemote.session.service.crp.conn.CrpPipe
import com.clauderemote.session.service.crp.conn.CrpRetryPolicy
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.conn.CrpStreamInvalid
import com.clauderemote.session.service.crp.conn.CrpStreamLink
import com.clauderemote.session.service.crp.conn.CrpStreamUp
import com.clauderemote.session.service.crp.layer.CrpProcessState
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K0 "CRP stream host" at the connection (dodatek B2bc-1 §2, §3.1 K0.1-K0.6): HELLO feats and resume, WELCOME → `CrpStreamUp`,
 * the dispatch of EV/SNAP/TX/ERR to the handlers, the link's validation and ACK rules, `failAttempt`, the flap and the end of an
 * attempt — against [FakeCrd] and [FakeStreamHandler] in virtual time. D18 class per test: (b) new API — red at C0i by compilation,
 * each with a named mutant of the new code; kolo 1b (dodatek B2bc-2): (a1) red by an assertion on the tree of round 1, (c) green
 * there with a named mutant (the tables are in `B2bc-rozhodnuti-K.md`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CrpStreamHostTest {
    private val serverId = "srv-1"
    private val logs = ArrayList<String>()
    private var wall = 1_000_000L
    private val uuid = "0f8e2c1a-1111-4222-8333-944455556666"
    private val allFeats = listOf("rpc.exec", "ev", "tx", "gzip")

    @BeforeTest fun fresh() { CrpProcessState.resetForTest() }
    @AfterTest fun clean() { CrpProcessState.resetForTest() }

    private class H(val conn: CrpConnection, val fake: FakeCrd, val ev: FakeStreamHandler, val tx: FakeStreamHandler) {
        lateinit var link: CrpStreamLink
    }

    private fun evHandler(resume: () -> JsonObject? = { null }) = FakeStreamHandler("ev", listOf("ev"), resume)
    private fun txHandler() = FakeStreamHandler("tx", listOf("tx", "gzip"))

    private fun TestScope.newConn(
        fake: FakeCrd = FakeCrd(),
        ev: FakeStreamHandler = evHandler(),
        tx: FakeStreamHandler = txHandler(),
        handlers: List<FakeStreamHandler> = listOf(ev, tx),
        streamsOff: () -> Boolean = { false },
        released: () -> Boolean = { false },
        recordFlap: (Long) -> Boolean = { false },
        policy: CrpRetryPolicy = CrpRetryPolicy(Random(7)),
        scope: CoroutineScope = backgroundScope,
    ): H {
        val c = CrpConnection(
            serverId = serverId, transport = fake, store = FakeAttemptStore(), dev = "android-706cbd7b", app = "1.0.600",
            scope = scope, io = StandardTestDispatcher(testScheduler), clock = { testScheduler.currentTime },
            random = Random(7), log = { synchronized(logs) { logs += it } }, policy = policy,
            streams = handlers, wallClock = { wall }, streamsOff = streamsOff, released = released, recordFlap = recordFlap,
        )
        val h = H(c, fake, ev, tx)
        val grab: (CrpStreamUp) -> Unit = { up -> h.link = up.link }
        ev.onUpHook = grab
        tx.onUpHook = grab
        return h
    }

    private suspend fun TestScope.up(
        h: H, feats: List<String> = allFeats, streams: JsonObject = buildJsonObject {}, resumed: JsonObject? = null,
    ): FakeCrd.Conn {
        h.conn.start()
        val c = h.fake.next()
        c.expect(CrpType.HELLO)
        c.welcomeWith(feats, streams = streams, resumed = resumed)
        runCurrent()
        assertIs<CrpState.Up>(h.conn.state.value)
        return c
    }

    private fun obj(vararg kv: Pair<String, Any>) = buildJsonObject {
        for ((k, v) in kv) when (v) { is Long -> put(k, v); is Int -> put(k, v); is String -> put(k, v); is JsonObject -> put(k, v); else -> error("$k") }
    }

    // ---- K0.1 HELLO ----

    /** (b) R3: feats = `rpc.exec` + the registered handlers' feats in registration order, whatever the levers say. */
    @Test fun helloOffersRpcExecAndTheHandlersFeatsInRegistrationOrder() = runTest {
        val h = newConn()
        h.conn.start()
        val hello = h.fake.next().expect(CrpType.HELLO)
        assertEquals(allFeats, hello["feats"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertFalse("resume" in hello.header, "no handler has a position: no resume key")
    }

    /** (b) the order is the registration order, not a fixed one. */
    @Test fun helloFeatsFollowTheOrderOfRegistration() = runTest {
        val h = newConn(handlers = listOf(txHandler(), evHandler()))
        h.conn.start()
        assertEquals(
            listOf("rpc.exec", "tx", "gzip", "ev"), h.fake.next().expect(CrpType.HELLO)["feats"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }

    /** (b) R3: HELLO feats are static — they do not change with the state of the streams (a lever is no feat). */
    @Test fun helloFeatsDoNotDependOnTheStreamsBeingOff() = runTest {
        val h = newConn(streamsOff = { true })
        h.conn.start()
        assertEquals(allFeats, h.fake.next().expect(CrpType.HELLO)["feats"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    /** (b) only the handlers that are registered offer anything: a connection with the ev handler alone has no `tx`/`gzip`. */
    @Test fun aHandlerThatIsNotRegisteredOffersNothing() = runTest {
        val h = newConn(handlers = listOf(evHandler()))
        h.conn.start()
        assertEquals(listOf("rpc.exec", "ev"), h.fake.next().expect(CrpType.HELLO)["feats"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    /** (b) `resume` only from the non-null `helloResume()`s, as `{st: position}`. */
    @Test fun helloResumeCarriesOnlyTheNonNullPositions() = runTest {
        val pos = obj("ep" to "a1b2c3d4", "seq" to 3L)
        val h = newConn(ev = evHandler { pos })
        h.conn.start()
        val hello = h.fake.next().expect(CrpType.HELLO)
        assertEquals(buildJsonObject { put("ev", pos) }, hello["resume"]!!.jsonObject, "ev's position, tx has none")
    }

    // ---- K0.2 WELCOME and Up ----

    /** (b) every handler gets the Up of the attempt with what WELCOME said: `now`, its own `streams`/`resumed` entries, the clocks. */
    @Test fun upCarriesWhatWelcomeSaidToEveryHandler() = runTest {
        val h = newConn()
        h.conn.start()
        val c = h.fake.next()
        c.expect(CrpType.HELLO)
        advanceTimeBy(300); runCurrent()
        wall = 5_000_000L // the device's wall clock when WELCOME is read
        val evStream = obj("ep" to "a1b2c3d4", "first" to 1L, "last" to 3L)
        c.welcomeWith(allFeats, now = 1_793_990_000_123, streams = obj("ev" to evStream), resumed = obj("ev" to "replay"))
        runCurrent()
        for ((handler, expectStream, expectResumed) in listOf(Triple(h.ev, evStream, "replay"), Triple(h.tx, null, null))) {
            val up = handler.ups.single()
            assertEquals(1L, up.attempt, "the durable att of the HELLO")
            assertEquals(1_793_990_000_123, up.nowMs)
            assertEquals(5_000_000L, up.wallAtWelcomeMs)
            assertEquals(300L, up.handshakeMs)
            assertEquals(expectStream, up.stream)
            assertEquals(expectResumed, up.resumed)
            assertEquals(allFeats, up.feats)
            assertEquals(1L, up.link.attempt)
            assertEquals(1 shl 20, up.link.maxFrame)
        }
        h.ev.assertClean(); h.tx.assertClean()
    }

    /** (b) a WELCOME without `ev` still gives the ev handler its `onUp`, with feats without `ev`; the handler sends nothing. */
    @Test fun aWelcomeWithoutEvStillAnnouncesUpWithTheNegotiatedFeats() = runTest {
        val h = newConn()
        val c = up(h, feats = listOf("rpc.exec", "tx", "gzip"))
        val up = h.ev.ups.single()
        assertEquals(listOf("rpc.exec", "tx", "gzip"), up.feats)
        assertFalse("ev" in up.feats)
        runCurrent()
        c.nothingMoreSent()
        assertEquals(1, h.tx.ups.size)
    }

    /** (b) no `onUp` while the streams are off for the process (R1) — and so no `onDown` — while rpc lives on. */
    @Test fun noUpWhileTheStreamsAreOff() = runTest {
        val h = newConn(streamsOff = { true })
        val c = up(h)
        c.eof(); runCurrent()
        assertEquals(emptyList(), h.ev.calls.toList()); assertEquals(emptyList(), h.tx.calls.toList())
    }

    /** (b) no `onUp` after the release (R2). */
    @Test fun noUpAfterRelease() = runTest {
        val h = newConn(released = { true })
        up(h)
        assertEquals(emptyList(), h.ev.calls.toList()); assertEquals(emptyList(), h.tx.calls.toList())
    }

    /** (b) an attempt that never reached Up announces nothing: no `onUp`, no `onDown`. */
    @Test fun anAttemptThatNeverCameUpHasNoDown() = runTest {
        val h = newConn()
        h.conn.start()
        h.fake.next().expect(CrpType.HELLO)
        advanceTimeBy(5_100); runCurrent() // no WELCOME: timeout
        assertEquals(CrpCause.TIMEOUT, assertIs<CrpState.Down>(h.conn.state.value).cause)
        assertEquals(emptyList(), h.ev.calls.toList())
    }

    /** (b) an attempt that never reached Up after one that did adds no second `onDown` for the old one. */
    @Test fun anAttemptWithoutUpAfterAnEndedOneAddsNoSecondDown() = runTest {
        val h = newConn()
        val c = up(h)
        c.eof(); runCurrent()
        assertEquals(1, h.ev.downs.size)
        advanceTimeBy(5_001); runCurrent()
        h.fake.next().expect(CrpType.HELLO) // the second attempt: no WELCOME
        advanceTimeBy(5_100); runCurrent()
        assertEquals(CrpCause.TIMEOUT, assertIs<CrpState.Down>(h.conn.state.value).cause)
        assertEquals(1, h.ev.downs.size, "one Up, one Down")
        assertEquals(1, h.tx.downs.size)
        h.ev.assertClean()
    }

    // ---- K0.3 dispatch ----

    /** (b) EV/SNAP of `ev` → ev, TX → tx, ERR with `re` ∈ {SUB, UNSUB, ACK} and a `st` → that handler's `onSubRefused`. */
    @Test fun framesGoToTheirHandlersAndAnErrAboutASubscriptionToo() = runTest {
        val h = newConn()
        val c = up(h)
        c.snap("E", 2); c.evLine("E", 1, "a\n"); c.evLine("E", 2, "b\n"); c.txPiece("w1", 0, 5, "hello")
        c.err("SUB", "ev", "E_BUSY"); c.err("UNSUB", "tx"); c.err("ACK", "tx")
        runCurrent()
        assertEquals(listOf(CrpType.SNAP, CrpType.EV, CrpType.EV), h.ev.frames.map { it.second.type })
        assertEquals(listOf(CrpType.TX), h.tx.frames.map { it.second.type })
        assertEquals(listOf("SUB"), h.ev.refusals.map { it.second.str("re") })
        assertEquals(listOf("UNSUB", "ACK"), h.tx.refusals.map { it.second.str("re") })
        assertTrue(h.ev.frames.all { it.first == 1L } && h.tx.refusals.all { it.first == 1L }, "every call carries the attempt")
        assertIs<CrpState.Up>(h.conn.state.value, "an ERR about a SUB ends nothing")
        h.ev.assertClean(); h.tx.assertClean()
    }

    /** (b) an ERR that is not about a subscription stays the connection's own ERR (logged, dropped). */
    @Test fun anErrAboutAnRpcOrWithoutAStreamIsNoHandlersBusiness() = runTest {
        val h = newConn()
        val c = up(h)
        c.err("RPC", "ev", "E_DENIED"); c.err("SUB", null); c.err("SUB", "sess", "E_NOSTREAM")
        runCurrent()
        assertEquals(emptyList(), h.ev.refusals.toList()); assertEquals(emptyList(), h.tx.refusals.toList())
        assertIs<CrpState.Up>(h.conn.state.value)
        // RTK-9 (A11): an ERR about a stream no handler has is the connection's own ERR — its line, not swallowed
        assertEquals(1, logs.count { it == "CRP srv-1 err code=E_NOSTREAM re=SUB" }, "$logs")
    }

    /** (b) a stream frame nobody handles is logged once per window (a word, never its content) and dropped; the connection lives. */
    @Test fun aFrameWithoutAHandlerIsLoggedOnceAndDropped() = runTest {
        val h = newConn(handlers = listOf(txHandler()))
        val c = up(h)
        repeat(3) { c.evLine("E", it + 1L, "secret-content\n") }
        runCurrent()
        val lines = logs.filter { "stream frame dropped" in it }
        assertEquals(1, lines.size, logs.toString())
        assertTrue("type=EV" in lines.single() && "st=ev" in lines.single())
        assertTrue(logs.none { "secret-content" in it })
        assertEquals(emptyList(), h.tx.frames.toList())
        assertIs<CrpState.Up>(h.conn.state.value)
    }

    /** (b) a handler that throws does not stop the event loop: the connection stays Up and the next frame arrives. */
    @Test fun aHandlerThatThrowsDoesNotStopTheLoop() = runTest {
        val h = newConn()
        val c = up(h)
        h.ev.throwOnFrame = true
        c.evLine("E", 1, "a\n"); c.evLine("E", 2, "b\n")
        runCurrent()
        assertEquals(2, h.ev.frames.size, "both frames reached the handler")
        assertIs<CrpState.Up>(h.conn.state.value)
        assertTrue(logs.any { "handler failed op=frame st=ev" in it })
    }

    /**
     * (b) KCH-8: a Down → Up flap faster than 10 ms — each `onUp` has exactly one `onDown`, the attempts strictly increase and
     * nothing of attempt n comes after the `onDown` of n. A `failAttempt(GAP)` ends an attempt and the next starts at once.
     */
    @Test fun aFlapUnderTenMillisecondsKeepsOnUpAndOnDownPaired() = runTest {
        val h = newConn()
        h.ev.onUpHook = { up -> h.link = up.link; if (up.attempt < 4) up.link.failAttempt(CrpCause.GAP, "test") }
        h.conn.start()
        val t0 = testScheduler.currentTime
        repeat(4) {
            val c = h.fake.next()
            c.expect(CrpType.HELLO)
            c.welcomeWith(allFeats)
            runCurrent()
        }
        assertTrue(testScheduler.currentTime - t0 < 10, "the flaps took ${testScheduler.currentTime - t0} ms")
        assertEquals(listOf(1L, 2L, 3L, 4L), h.ev.ups.map { it.attempt })
        assertEquals(listOf(1L, 2L, 3L), h.ev.downs.map { it.attempt })
        assertTrue(h.ev.downs.all { it.cause == CrpCause.GAP && it.end == CrpStreamEnd.RETRY })
        assertEquals(h.ev.ups.size - 1, h.ev.downs.size, "the open attempt has no Down yet")
        assertEquals(h.ev.calls.filter { it.startsWith("up") }.size, h.tx.calls.filter { it.startsWith("up") }.size, "both handlers saw every Up")
        h.ev.assertClean(); h.tx.assertClean()
    }

    // ---- K0.4 the link: validation of every rule of KCH-6 ----

    private suspend fun TestScope.linkUp(feats: List<String> = allFeats): Pair<H, FakeCrd.Conn> {
        val h = newConn()
        val c = up(h, feats)
        return h to c
    }

    private fun txSub(vararg extra: Pair<String, Any>, wid: String? = "w1", uu: String? = uuid, off: Any? = 0L) = buildJsonObject {
        if (wid != null) put("wid", wid)
        if (uu != null) put("uuid", uu)
        when (off) { null -> {}; is Long -> put("off", off); is Double -> put("off", off); is String -> put("off", off) }
        for ((k, v) in extra) when (v) { is String -> put(k, v); is Long -> put(k, v); else -> error(k) }
    }

    private suspend fun TestScope.refused(link: CrpStreamLink, c: FakeCrd.Conn, rule: String, block: suspend () -> Unit) {
        val e = assertFailsWith<CrpStreamInvalid>("rule $rule") { block() }
        assertEquals(rule, e.rule)
        runCurrent()
        c.nothingMoreSent()
    }

    /** (b) a legal tx SUB goes out as the golden vector 10 shapes it. */
    @Test fun aLegalSubGoesOutWithItsStream() = runTest {
        val (h, c) = linkUp()
        assertTrue(h.link.sub("tx", txSub("cwd" to "~/claude-remote", "enc" to "none", off = 880L)))
        val f = c.expect(CrpType.SUB)
        assertEquals(setOf("st", "wid", "uuid", "cwd", "off", "enc"), f.header.keys)
        assertEquals("tx", f.str("st")); assertEquals(880L, f.int("off")); assertEquals("none", f.str("enc"))
        assertTrue(h.link.sub("ev", buildJsonObject {}))
        assertEquals("ev", c.expect(CrpType.SUB).str("st"))
        assertTrue(h.link.sub("ev", buildJsonObject { put("ep", "E"); put("seq", 7L) }))
        assertEquals(7L, c.expect(CrpType.SUB).int("seq"))
        assertTrue(h.link.sub("tx", txSub("enc" to "gzip", wid = "w2", off = -1L))) // another wid: w1 is held (kolo 1c W1)
        assertEquals("gzip", c.expect(CrpType.SUB).str("enc"))
        assertTrue(h.link.unsub("tx", buildJsonObject { put("wid", "w1") }))
        assertEquals("w1", c.expect(CrpType.UNSUB).str("wid"))
        assertTrue(h.link.unsub("ev", buildJsonObject {}))
        c.expect(CrpType.UNSUB)
    }

    /** (b) KCH-6 `st` negotiated: a SUB/UNSUB of a stream the WELCOME did not offer is refused before the wire (mutant: no check). */
    @Test fun aSubOfAStreamThatWasNotNegotiatedIsRefused() = runTest {
        val (h, c) = linkUp(listOf("rpc.exec", "ev")) // no tx, no gzip
        refused(h.link, c, "st-not-negotiated") { h.link.sub("tx", txSub()) }
        refused(h.link, c, "st-not-negotiated") { h.link.unsub("tx", buildJsonObject { put("wid", "w1") }) }
        refused(h.link, c, "st-unknown") { h.link.sub("sess", buildJsonObject {}) }
        assertTrue(h.link.sub("ev", buildJsonObject {}))
        c.expect(CrpType.SUB)
    }

    /** (b) `enc:"gzip"` only with the gzip feature negotiated (mutant: gzip without gzip). */
    @Test fun gzipOnlyWhenNegotiated() = runTest {
        val (h, c) = linkUp(listOf("rpc.exec", "tx")) // tx without gzip
        refused(h.link, c, "tx-enc-gzip-not-negotiated") { h.link.sub("tx", txSub("enc" to "gzip")) }
        assertTrue(h.link.sub("tx", txSub("enc" to "none")))
        c.expect(CrpType.SUB)
    }

    /** (b) every other shape rule of a tx/ev SUB/UNSUB. */
    @Test fun everyShapeRuleOfASubIsChecked() = runTest {
        val (h, c) = linkUp()
        val cases: List<Pair<String, JsonObject>> = listOf(
            "tx-wid" to txSub(wid = null), "tx-wid" to txSub(wid = ""), "tx-wid" to txSub(wid = "a".repeat(129)), "tx-wid" to txSub(wid = "a b"),
            "tx-wid" to txSub(wid = "a/b"),
            "tx-uuid" to txSub(uu = null), "tx-uuid" to txSub(uu = uuid.uppercase()), "tx-uuid" to txSub(uu = "not-a-uuid"),
            "tx-off" to txSub(off = null), "tx-off" to txSub(off = 1.5), "tx-off" to txSub(off = 0.0), "tx-off" to txSub(off = "0"), "tx-off" to txSub(off = -2L),
            "tx-enc" to txSub("enc" to "zstd"), "tx-key" to txSub("x" to "y"),
            // RTK-6 (A12, A23): `cwd` and `enc` must be strings
            "tx-cwd" to txSub("cwd" to 5L), "tx-enc" to txSub("enc" to 1L),
        )
        for ((rule, hdr) in cases) refused(h.link, c, rule) { h.link.sub("tx", hdr) }
        refused(h.link, c, "st-in-header") { h.link.sub("tx", txSub("st" to "tx")) }
        refused(h.link, c, "tx-unsub-key") { h.link.unsub("tx", txSub()) }
        refused(h.link, c, "tx-wid") { h.link.unsub("tx", buildJsonObject {}) }
        refused(h.link, c, "ev-pos") { h.link.sub("ev", buildJsonObject { put("ep", "E") }) }
        refused(h.link, c, "ev-pos") { h.link.sub("ev", buildJsonObject { put("seq", 1L) }) }
        refused(h.link, c, "ev-pos") { h.link.sub("ev", buildJsonObject { put("ep", "E"); put("seq", 1.0) }) }
        refused(h.link, c, "ev-pos") { h.link.sub("ev", buildJsonObject { put("ep", "E"); put("seq", -1L) }) }
        refused(h.link, c, "ev-pos") { h.link.sub("ev", buildJsonObject { put("ep", 5L); put("seq", 1L) }) } // RTK-6 (A13): `ep` a string
        refused(h.link, c, "ev-key") { h.link.sub("ev", buildJsonObject { put("x", 1L) }) }
        refused(h.link, c, "ev-unsub-key") { h.link.unsub("ev", buildJsonObject { put("ep", "E") }) }
    }

    /** (b) ACK: always with the `acks` object, even when only tx is acknowledged (mutant: `acks` left out). */
    @Test fun anAckAlwaysCarriesTheAcksObject() = runTest {
        val (h, c) = linkUp()
        assertTrue(h.link.ack(null, mapOf("w7" to 907L)))
        runCurrent()
        val f = c.expect(CrpType.ACK)
        assertEquals(JsonObject(emptyMap()), f["acks"]!!.jsonObject)
        assertEquals(907L, f["tx"]!!.jsonObject["w7"]!!.jsonPrimitive.content.toLong())
        assertTrue(h.link.ack(CrpEvPos("E", 5), null)); runCurrent()
        val e = c.expect(CrpType.ACK)
        assertEquals(buildJsonObject { put("ev", buildJsonObject { put("ep", "E"); put("seq", 5L) }) }, e["acks"]!!.jsonObject)
        assertFalse("tx" in e.header, "no tx object when nothing of tx is acknowledged")
    }

    /** (b) ACK `tx` only when tx is negotiated, `ev` only when ev is (mutant: `tx` without the tx feature). */
    @Test fun anAckOfAStreamThatWasNotNegotiatedIsRefused() = runTest {
        val (h, c) = linkUp(listOf("rpc.exec", "ev"))
        refused(h.link, c, "ack-tx-not-negotiated") { h.link.ack(null, mapOf("w1" to 1L)) }
        val (h2, c2) = linkUp2(listOf("rpc.exec", "tx", "gzip"))
        refused(h2.link, c2, "ack-ev-not-negotiated") { h2.link.ack(CrpEvPos("E", 1), null) }
    }

    private suspend fun TestScope.linkUp2(feats: List<String>): Pair<H, FakeCrd.Conn> {
        val fake = FakeCrd()
        val h = newConn(fake = fake, ev = evHandler(), tx = txHandler())
        return h to up(h, feats)
    }

    /** (b) every value of an ACK is an integer literal (`1.0` is an `E_PROTO` at the daemon), wids and offsets are checked (mutant: `o` as a double). */
    @Test fun ackValuesAreIntegerLiteralsAndTheirKeysAreChecked() = runTest {
        val (h, c) = linkUp()
        h.link.ack(CrpEvPos("E", 9), mapOf("w1" to 100L)); runCurrent()
        val f = c.expect(CrpType.ACK)
        val o = f["tx"]!!.jsonObject["w1"]!!.jsonPrimitive
        assertFalse(o.isString); assertEquals("100", o.content, "an integer literal, never 100.0")
        assertEquals("9", f["acks"]!!.jsonObject["ev"]!!.jsonObject["seq"]!!.jsonPrimitive.content)
        refused(h.link, c, "ack-tx-wid") { h.link.ack(null, mapOf("a b" to 1L)) }
        refused(h.link, c, "ack-tx-o") { h.link.ack(null, mapOf("w1" to -1L)) }
        refused(h.link, c, "ack-ev") { h.link.ack(CrpEvPos.SENTINEL, null) }
        refused(h.link, c, "ack-ev") { h.link.ack(CrpEvPos("E", -1), null) }
    }

    /** (b) R8: per wid the value sent is the maximum of everything given and never below one already sent (mutant: the smaller one goes). */
    @Test fun anAckValueNeverGoesBelowOneAlreadySent() = runTest {
        val (h, c) = linkUp()
        h.link.ack(null, mapOf("w1" to 100L)); runCurrent()
        assertEquals(100L, c.expect(CrpType.ACK)["tx"]!!.jsonObject["w1"]!!.jsonPrimitive.content.toLong())
        h.link.ack(null, mapOf("w1" to 50L)); runCurrent() // an old piece's `o`: nothing smaller than 100 may go out
        h.link.ack(null, mapOf("w1" to 100L)); runCurrent()
        c.nothingMoreSent()
        h.link.ack(null, mapOf("w1" to 150L)); runCurrent()
        assertEquals(150L, c.expect(CrpType.ACK)["tx"]!!.jsonObject["w1"]!!.jsonPrimitive.content.toLong())
    }

    /** (b) KCK-14: everything queued before the writer's turn is ONE frame, per wid the maximum, the latest ev position. */
    @Test fun acksQueuedMeanwhileAreOneFrameWithTheMaximum() = runTest {
        val (h, c) = linkUp()
        h.link.ack(CrpEvPos("E", 1), mapOf("a" to 10L))
        h.link.ack(CrpEvPos("E", 2), mapOf("a" to 20L, "b" to 5L))
        h.link.ack(null, mapOf("a" to 15L)) // smaller than the 20 already given: the maximum stays
        runCurrent()
        val f = c.expect(CrpType.ACK)
        c.nothingMoreSent()
        assertEquals(2L, f["acks"]!!.jsonObject["ev"]!!.jsonObject["seq"]!!.jsonPrimitive.content.toLong(), "the latest ev position")
        val tx = f["tx"]!!.jsonObject
        assertEquals(mapOf("a" to "20", "b" to "5"), tx.mapValues { it.value.jsonPrimitive.content })
    }

    /** (b) `unsub` forgets the wid's maximum: a new watch of the same wid acknowledges from its own offsets (mutant: not forgotten). */
    @Test fun unsubForgetsTheMaximumOfThatWid() = runTest {
        val (h, c) = linkUp()
        h.link.ack(null, mapOf("w1" to 100L)); runCurrent(); c.expect(CrpType.ACK)
        assertTrue(h.link.unsub("tx", buildJsonObject { put("wid", "w1") })); c.expect(CrpType.UNSUB)
        h.link.ack(null, mapOf("w1" to 5L)); runCurrent()
        assertEquals(5L, c.expect(CrpType.ACK)["tx"]!!.jsonObject["w1"]!!.jsonPrimitive.content.toLong())
    }

    /** (b) an ACK of a link whose attempt ended says false and sends nothing. */
    @Test fun aLinkThatEndedSendsNothingAndSaysFalse() = runTest {
        val (h, c) = linkUp()
        c.eof(); runCurrent()
        assertFalse(h.link.ack(null, mapOf("w1" to 1L)))
        assertFalse(h.link.sub("ev", buildJsonObject {}))
        assertFalse(h.link.unsub("ev", buildJsonObject {}))
        assertFalse(h.link.barrier())
    }

    /** (b) KCH-10: `barrier()` = a PING with its own `t`, true only when the PONG of THAT `t` came (mutant: no wait for the PONG). */
    @Test fun barrierWaitsForThePongOfItsOwnPingAfterEverythingQueued() = runTest {
        val (h, c) = linkUp()
        h.link.ack(null, mapOf("w1" to 7L)) // queued before the barrier: it must go out BEFORE the PING
        val b = async { h.link.barrier() }
        runCurrent()
        assertEquals(7L, c.expect(CrpType.ACK)["tx"]!!.jsonObject["w1"]!!.jsonPrimitive.content.toLong())
        val ping = c.expect(CrpType.PING)
        assertFalse(b.isCompleted, "no verdict before a PONG")
        val t = ping.int("t")!!
        assertTrue(t < 0, "RTK-7 (A09): a barrier's `t` is negative, never a `t` of the connection's own PINGs (the clock): $t")
        c.frame(CrpType.PONG, buildJsonObject { put("t", t + 1) }); runCurrent()
        assertFalse(b.isCompleted, "another PONG's `t` is no answer")
        c.frame(CrpType.PONG, buildJsonObject { put("t", -t) }); runCurrent()
        assertFalse(b.isCompleted, "the PONG of a connection's PING (positive `t`) is no answer")
        c.frame(CrpType.PONG, buildJsonObject { put("t", t) }); runCurrent()
        assertTrue(b.await())
    }

    /** (b) a barrier on an attempt that ends answers false. */
    @Test fun aBarrierOfAnAttemptThatEndsIsFalse() = runTest {
        val (h, c) = linkUp()
        val b = async { h.link.barrier() }
        runCurrent(); c.expect(CrpType.PING)
        c.eof(); runCurrent()
        assertFalse(b.await())
    }

    // ---- K0.5 failAttempt ----

    /** (b) KBK-9: the RPCs in flight get their grace — the attempt ends only when they finished (mutant: ends at once). */
    @Test fun failAttemptWaitsForTheRpcsInFlight() = runTest {
        val (h, c) = linkUp()
        val rpc = h.conn.link()!!
        val id = rpc.nextId()
        rpc.register(id)
        h.link.failAttempt(CrpCause.GAP, "gap-test")
        advanceTimeBy(500); runCurrent()
        assertIs<CrpState.Up>(h.conn.state.value, "the RPC is still running: the attempt lives")
        rpc.unregister(id)
        advanceTimeBy(100); runCurrent()
        h.ev.assertClean()
        assertEquals(CrpCause.GAP, h.ev.downs.single().cause, "a gap retries at once: the Down is seen by the handlers")
        assertTrue(c.closedByClient)
    }

    /** (b) ... but never longer than the stop grace. */
    @Test fun failAttemptWaitsAtMostTheStopGrace() = runTest {
        val (h, _) = linkUp()
        val rpc = h.conn.link()!!
        rpc.register(rpc.nextId()) // never answered
        h.link.failAttempt(CrpCause.GAP, "gap-test")
        advanceTimeBy(CrpConnection.STOP_GRACE_MS - 100); runCurrent()
        assertEquals(emptyList(), h.ev.downs.toList(), "still within the grace")
        advanceTimeBy(300); runCurrent()
        assertEquals(CrpCause.GAP, h.ev.downs.single().cause)
    }

    /** (b) what was acknowledged is flushed before the attempt ends, and a second `failAttempt` changes nothing. */
    @Test fun failAttemptFlushesTheAcksFirstAndIsIdempotent() = runTest {
        val (h, c) = linkUp()
        h.link.ack(null, mapOf("w1" to 42L))
        h.link.failAttempt(CrpCause.GAP, "g1")
        h.link.failAttempt(CrpCause.PROTO, "g2")
        runCurrent(); advanceTimeBy(100); runCurrent()
        assertEquals(42L, c.expect(CrpType.ACK)["tx"]!!.jsonObject["w1"]!!.jsonPrimitive.content.toLong())
        assertEquals(CrpCause.GAP, h.ev.downs.single().cause, "the first cause wins")
    }

    private fun down(h: H): CrpState.Down = assertIs<CrpState.Down>(h.conn.state.value, "state ${h.conn.state.value}")

    /** (b) V1 (a): the 4th `gap` within 10 min takes the normal backoff, no strike; the fallback line as the series rule has it. */
    @Test fun theFourthGapWithinTenMinutesTakesTheBackoff() = runTest {
        val policy = CrpRetryPolicy(Random(7))
        val h = newConn(policy = policy)
        h.ev.onUpHook = { up -> h.link = up.link; up.link.failAttempt(CrpCause.GAP, "gap-test") }
        h.conn.start()
        val t0 = testScheduler.currentTime
        repeat(3) { // a gap retries at once: the next HELLO is there without time passing
            val c = h.fake.next()
            c.expect(CrpType.HELLO); c.welcomeWith(allFeats); runCurrent()
        }
        assertEquals(t0, testScheduler.currentTime, "three gaps cost no waiting")
        val c4 = h.fake.next()
        c4.expect(CrpType.HELLO); c4.welcomeWith(allFeats); runCurrent()
        assertEquals(CrpState.Down(CrpCause.GAP, 5_000L), h.conn.state.value, "the 4th takes the backoff")
        advanceTimeBy(4_900); runCurrent()
        assertTrue(h.fake.opened.tryReceive().isFailure, "no attempt before the backoff is over")
        advanceTimeBy(200); runCurrent()
        h.fake.next().expect(CrpType.HELLO)
        // the existing series rule (a series ends with an Up, `flushSeries` at WELCOME): every gap here followed an Up, so each is
        // the first of its series — one `fallback cause=gap` line each, never a flood within one series (question to the lead)
        assertEquals(4, logs.count { it == "CRP srv-1 fallback cause=gap code=gap-test" }, "$logs")
        assertEquals(0, policy.strikes(testScheduler.currentTime), "gap is no strike")
    }

    // ---- K0.6 flaps and the ends ----

    /** (b) an attempt that reached Up and ended is `RETRY`, with its cause. */
    @Test fun anEndedAttemptIsRetryWithItsCause() = runTest {
        val h = newConn()
        val c = up(h)
        c.eof(); runCurrent()
        for (handler in listOf(h.ev, h.tx)) {
            val d = handler.downs.single()
            assertEquals(1L, d.attempt); assertEquals(CrpCause.EOF, d.cause); assertEquals(CrpStreamEnd.RETRY, d.end)
            handler.assertClean()
        }
    }

    private suspend fun TestScope.flap(h: H) {
        val c = h.fake.next()
        c.expect(CrpType.HELLO); c.welcomeWith(allFeats); runCurrent()
        c.eof(); runCurrent()
    }

    /** (b) R1: the 6th flap within 10 min is `STREAMS_OFF` (a 5th is not: mutant "5 instead of 6"), logged once; rpc goes on, no Up. */
    @Test fun theSixthFlapPutsTheStreamsOffAndRpcGoesOn() = runTest {
        val h = newConn(recordFlap = { CrpProcessState.recordFlap(serverId, testScheduler.currentTime) }, streamsOff = { CrpProcessState.streamsOff(serverId) })
        h.conn.start()
        val backoff = listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L)
        for (i in 0 until 6) {
            flap(h)
            if (i < 5) { advanceTimeBy(backoff[i] + 1); runCurrent() }
        }
        assertEquals(List(5) { CrpStreamEnd.RETRY } + CrpStreamEnd.STREAMS_OFF, h.ev.downs.map { it.end })
        assertTrue(CrpProcessState.streamsOff(serverId))
        assertEquals(1, logs.count { it == "CRP srv-1 streams off cause=flaps" })
        advanceTimeBy(300_001); runCurrent() // the cap's wait after the 6th attempt
        val c = h.fake.next()
        c.expect(CrpType.HELLO); c.welcomeWith(allFeats); runCurrent()
        assertIs<CrpState.Up>(h.conn.state.value, "the connection (rpc) is up again")
        assertEquals(6, h.ev.ups.size, "...but no stream is announced")
        h.ev.assertClean(); h.tx.assertClean()
    }

    /** (b) the window is 10 min: flaps further apart do not add up. */
    @Test fun flapsOlderThanTenMinutesDoNotCount() {
        for (i in 0 until 5) assertFalse(CrpProcessState.recordFlap("s", i * 100_000L))
        assertFalse(CrpProcessState.recordFlap("s", 5 * 100_000L + 100_000L), "the first one fell out of the window (600 s)")
        assertFalse(CrpProcessState.streamsOff("s"))
        assertTrue(CrpProcessState.recordFlap("s", 650_000L), "5 within the window + this = 6")
        assertTrue(CrpProcessState.streamsOff("s"))
        assertFalse(CrpProcessState.streamsOff("other"))
        CrpProcessState.resetForTest()
        assertFalse(CrpProcessState.streamsOff("s"), "resetForTest clears the flaps too")
    }

    /** (b) per-key strikes: the 3rd within 10 min switches the key off until restart; `resetForTest` clears them. */
    @Test fun aKeyIsOffAfterTheThirdStrikeWithinTenMinutes() {
        assertFalse(CrpProcessState.keyStrike("s", "tx", "w1", 0))
        assertFalse(CrpProcessState.keyStrike("s", "tx", "w1", 1_000))
        assertFalse(CrpProcessState.isKeyOff("s", "tx", "w1"))
        assertTrue(CrpProcessState.keyStrike("s", "tx", "w1", 2_000))
        assertTrue(CrpProcessState.isKeyOff("s", "tx", "w1"))
        assertFalse(CrpProcessState.isKeyOff("s", "tx", "w2")); assertFalse(CrpProcessState.isKeyOff("s", "ev", "w1")); assertFalse(CrpProcessState.isKeyOff("t", "tx", "w1"))
        // strikes further apart than the window never add up
        assertFalse(CrpProcessState.keyStrike("s", "tx", "w3", 0)); assertFalse(CrpProcessState.keyStrike("s", "tx", "w3", 400_000))
        assertFalse(CrpProcessState.keyStrike("s", "tx", "w3", 700_000))
        // RTK-9 (A19): a key that is off stays off — a strike after the window still says so
        assertTrue(CrpProcessState.keyStrike("s", "tx", "w1", 2_000 + CrpProcessState.FLAP_WINDOW_MS + 1))
        assertFalse(CrpProcessState.keyStrike("s", "tx", "w4", 0)); assertFalse(CrpProcessState.keyStrike("s", "tx", "w4", 1_000))
        CrpProcessState.resetForTest()
        assertFalse(CrpProcessState.isKeyOff("s", "tx", "w1"))
        // RTK-9 (A27): `resetForTest` forgets the strikes themselves, not only the keys that are off
        assertFalse(CrpProcessState.keyStrike("s", "tx", "w4", 2_000), "two strikes before the reset do not count after it")
    }

    /** (b) R13: the user's switch is `STOPPED` and never counts as a flap (mutant: it is counted). */
    @Test fun aSwitchOffIsStoppedAndNoFlap() = runTest {
        var flaps = 0
        val h = newConn(recordFlap = { flaps++; false })
        up(h)
        h.conn.stop("flag-off")
        advanceTimeBy(1_500); runCurrent()
        assertEquals(CrpStreamEnd.STOPPED, h.ev.downs.single().end)
        assertEquals(CrpStreamEnd.STOPPED, h.tx.downs.single().end)
        assertEquals(0, flaps, "a stop is no flap")
        h.ev.assertClean()
    }

    /** (b) the connection Off for good (a repeated supersede) is `CONN_OFF`; a first supersede is a flap. */
    @Test fun aConnectionThatWentOffForGoodIsConnOff() = runTest {
        var flaps = 0
        val h = newConn(recordFlap = { flaps++; false })
        h.conn.start()
        for (n in 1..2) {
            val c = h.fake.next()
            c.expect(CrpType.HELLO); c.welcomeWith(allFeats); runCurrent()
            c.frame(CrpType.BYE, buildJsonObject { put("code", "SUPERSEDED") }); runCurrent()
            advanceTimeBy(61_000); runCurrent()
        }
        assertEquals(listOf(CrpStreamEnd.RETRY, CrpStreamEnd.CONN_OFF), h.ev.downs.map { it.end })
        assertEquals(1, flaps, "only the retry was a flap")
        assertEquals(CrpCause.SUPERSEDED, h.ev.downs.last().cause)
        assertIs<CrpState.Off>(h.conn.state.value)
    }

    /** (b) R2: a stop of a released layer is `RELEASED`. */
    @Test fun aReleasedLayersStopIsReleased() = runTest {
        var rel = false
        val h = newConn(released = { rel })
        up(h)
        rel = true
        h.conn.stop("released")
        advanceTimeBy(1_500); runCurrent()
        assertEquals(CrpStreamEnd.RELEASED, h.ev.downs.single().end)
        h.ev.assertClean()
    }

    /** (b) the layer's `jsch-window` Off is `CONN_OFF`, not a user's stop. */
    @Test fun theJschWindowOffIsConnOff() = runTest {
        val h = newConn()
        up(h)
        h.conn.stop("jsch-window")
        advanceTimeBy(1_500); runCurrent()
        assertEquals(CrpStreamEnd.CONN_OFF, h.ev.downs.single().end)
    }

    // ---- Kolo 1b (dodatek B2bc-2 §3.1): D18 per test — (a1) red by an assertion on `kolo1-tree`, (c) green there, a named mutant ----

    /** The `o` of `w1` in the next frame [c] got from the client if it is an ACK; null = nothing (more) was sent, or no ACK. */
    private fun nextAckOfW1(c: FakeCrd.Conn): Long? =
        c.fromClient.tryReceive().getOrNull()?.takeIf { it.type == CrpType.ACK }?.let { CrpJson.intValue(it["tx"]?.jsonObject?.get("w1")) }

    /** The frames the client sent on [c] so far, without waiting (the HELLO is in `sent` once the writer wrote it). */
    private fun sentOf(c: FakeCrd.Conn, type: CrpType) = c.sent.filter { it.type == type }

    /** A tagged RPC goes out on [c] and its answer comes back: the connection's loop, and so its RPC, lives. */
    private suspend fun TestScope.rpcPasses(h: H, c: FakeCrd.Conn) {
        val exec = CrpRemoteExec(h.conn, { testScheduler.currentTime }, { }, { }, { _, _, _ -> })
        val d = backgroundScope.async { runCatching { exec.rpc("health", "echo pong") } }
        runCurrent()
        val rpc = generateSequence { c.fromClient.tryReceive().getOrNull() }.firstOrNull { it.type == CrpType.RPC }
        assertTrue(rpc != null, "the RPC went out")
        c.frame(
            CrpType.RPCRES,
            buildJsonObject { put("id", rpc.int("id")!!); put("ok", true); put("part", 0); put("last", true); put("rc", 0) },
            "pong\n".toByteArray(),
        )
        runCurrent()
        assertTrue(d.isCompleted, "the RPC was answered")
        assertEquals("pong\n", d.getCompleted().getOrThrow().stdout)
    }

    /** (a1) K2 / RAK-3 (probe P3): while the streams are off no `HELLO.resume` — crd would subscribe it at once (mutant: without streamsOff). */
    @Test fun noHelloResumeWhileTheStreamsAreOff() = runTest {
        val h = newConn(ev = evHandler { obj("ep" to "E", "seq" to 5L) }, streamsOff = { true })
        h.conn.start(); runCurrent()
        val hello = sentOf(h.fake.next(), CrpType.HELLO).single()
        assertFalse("resume" in hello.header, "HELLO ${hello.header}")
        assertEquals(allFeats, hello["feats"]!!.jsonArray.map { it.jsonPrimitive.content }, "the feats stay (R3)")
    }

    /** (a1) K2 / RAK-3: after the release no `HELLO.resume` either (the layer's wiring: `CrpLayerTest`, mutant A18). */
    @Test fun noHelloResumeAfterTheRelease() = runTest {
        val h = newConn(ev = evHandler { obj("ep" to "E", "seq" to 5L) }, released = { true })
        h.conn.start(); runCurrent()
        assertFalse("resume" in sentOf(h.fake.next(), CrpType.HELLO).single().header)
    }

    /**
     * (a1) K2 / RKK-1, RAK-4 (probe P4): a `helloResume()` that throws costs the position, never the attempt — HELLO goes out
     * without `resume`, the connection comes Up, the handlers get it and an RPC passes; one line (mutant: no guard).
     */
    @Test fun aHelloResumeThatThrowsCostsThePositionNeverTheAttempt() = runTest {
        val h = newConn(ev = evHandler { throw IllegalStateException("broken position") })
        h.conn.start(); runCurrent()
        val c = h.fake.next(); runCurrent()
        val hello = sentOf(c, CrpType.HELLO)
        assertEquals(1, hello.size, "the HELLO went out: ${h.conn.state.value}")
        assertFalse("resume" in hello.single().header)
        c.welcomeWith(allFeats); runCurrent()
        assertIs<CrpState.Up>(h.conn.state.value)
        assertEquals(1, h.ev.ups.size); assertEquals(1, h.tx.ups.size)
        while (c.fromClient.tryReceive().isSuccess) { /* HELLO */ }
        rpcPasses(h, c)
        assertEquals(1, logs.count { it == "CRP srv-1 handler failed op=resume st=ev" }, "$logs")
        assertTrue(logs.none { "broken position" in it })
    }

    /** (a1) K2 / V4: the host takes from ev only `{ep: string, seq: integer ≥ 0}` — anything else is dropped with a line (mutant: no shape check). */
    @Test fun anEvResumeOfAnotherShapeIsDroppedWithALine() = runTest {
        val bad = listOf(
            obj("ep" to "E"), obj("seq" to 3L), obj("ep" to "E", "seq" to -1L), obj("ep" to 5L, "seq" to 3L),
            buildJsonObject { put("ep", "E"); put("seq", 1.5) }, buildJsonObject { put("ep", "E"); put("seq", "3") },
            obj("ep" to "E", "seq" to 3L, "x" to "y"), buildJsonObject {},
        )
        for (pos in bad) {
            val h = newConn(ev = evHandler { pos })
            h.conn.start(); runCurrent()
            assertFalse("resume" in h.fake.next().expect(CrpType.HELLO).header, "dropped: $pos")
        }
        assertEquals(bad.size, logs.count { it == "CRP srv-1 resume dropped st=ev" }, "$logs")
        // the sentinel (`ep:""`) and a plain position still go
        for (pos in listOf(obj("ep" to "", "seq" to 0L), obj("ep" to "a1b2", "seq" to 0L))) {
            val h = newConn(ev = evHandler { pos })
            h.conn.start(); runCurrent()
            assertEquals(buildJsonObject { put("ev", pos) }, h.fake.next().expect(CrpType.HELLO)["resume"]!!.jsonObject)
        }
    }

    /** (a1) K2 / V4: a tx handler's position never goes into HELLO (only ev resumes; mutant: tx resume let through). */
    @Test fun aTxHandlersResumeNeverGoesOut() = runTest {
        val tx = FakeStreamHandler("tx", listOf("tx", "gzip")) { obj("ep" to "E", "seq" to 1L) }
        val h = newConn(tx = tx)
        h.conn.start(); runCurrent()
        assertFalse("resume" in h.fake.next().expect(CrpType.HELLO).header)
        assertEquals(1, logs.count { it == "CRP srv-1 resume dropped st=tx" }, "$logs")
    }

    /**
     * (a1) K3 / RAK-1 (probe P1), rewritten in kolo 1c (Kc1: a re-SUB of a held wid is `tx-resub` now): a tx SUB of the wid starts
     * a fresh ACK maximum even when a late ACK of the unheld wid went out after its UNSUB — `ack()` takes an unheld wid and the
     * flusher marks it sent (mutant M3a: not forgotten at SUB; M11: a smaller value goes out within one SUB).
     */
    @Test fun aSubOfTheWidStartsAFreshAckMaximum() = runTest {
        val (h, c) = linkUp()
        assertTrue(h.link.sub("tx", txSub())); c.expect(CrpType.SUB)
        h.link.ack(null, mapOf("w1" to 5_000_000L)); runCurrent()
        assertEquals(5_000_000L, c.expect(CrpType.ACK)["tx"]!!.jsonObject["w1"]!!.jsonPrimitive.content.toLong())
        assertTrue(h.link.unsub("tx", buildJsonObject { put("wid", "w1") })); c.expect(CrpType.UNSUB)
        h.link.ack(null, mapOf("w1" to 5_000_000L)); runCurrent() // late, of the unheld wid: it goes out and is marked sent
        assertEquals(5_000_000L, nextAckOfW1(c))
        assertTrue(h.link.sub("tx", txSub(uu = "1f8e2c1a-1111-4222-8333-944455556666"))); c.expect(CrpType.SUB)
        h.link.ack(null, mapOf("w1" to 100L)); runCurrent()
        assertEquals(100L, nextAckOfW1(c), "the new watch's own offset")
        h.link.ack(null, mapOf("w1" to 50L)); runCurrent()
        c.nothingMoreSent() // within one SUB still never below what went out (M11)
    }

    /**
     * (a1) K3 / RAK-2, RKK-4 (probe P2): an ACK being written while the wid's UNSUB and new SUB come never marks the new watch as
     * acknowledged — its first small ACK goes out — and the old ACK is on the wire before that SUB (mutant: no generation check).
     */
    @Test fun anAckBeingWrittenDuringUnsubAndSubMarksNothingOfTheNewWatch() = runTest {
        val (h, c) = linkUp()
        assertTrue(h.link.sub("tx", txSub())); c.expect(CrpType.SUB)
        c.writeDelayMs = 100
        h.link.ack(null, mapOf("w1" to 100L)); runCurrent() // the flusher is in the middle of writing ACK 100
        val un = async { h.link.unsub("tx", buildJsonObject { put("wid", "w1") }) }
        val re = async { h.link.sub("tx", txSub(uu = "1f8e2c1a-1111-4222-8333-944455556666")) }
        runCurrent()
        advanceTimeBy(1_000); runCurrent()
        assertTrue(un.await() && re.await())
        assertEquals(listOf(CrpType.ACK, CrpType.UNSUB, CrpType.SUB), List(3) { c.fromClient.tryReceive().getOrNull()?.type })
        h.link.ack(null, mapOf("w1" to 5L)); advanceTimeBy(1_000); runCurrent()
        assertEquals(5L, nextAckOfW1(c), "the new watch's first ACK")
    }

    /**
     * (a1) K3 / V2: `ack` from one real thread, `unsub`/`sub` of the same wid from another while ACKs are written — no deadlock
     * (an assertion with a limit, never a hanging run), no failure in the flusher, and after the last SUB a small ACK goes out.
     */
    @Test fun acksOfOneThreadAndSubsOfAnotherNeitherDeadlockNorKeepAStaleMaximum() = runBlocking<Unit> {
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob() + CoroutineExceptionHandler { _, e -> errors += e })
        try {
            val c = handBuiltConn()
            val writer = CrpWriter(c.pipe, Dispatchers.IO, { System.nanoTime() / 1_000_000 })
            val sl = CrpStreamLinkImpl(1, allFeats, 1 shl 20, CrpLink(1, 1, allFeats, 1 shl 20, writer, scope), scope) { _, _ -> }
            val start = java.util.concurrent.CyclicBarrier(2)
            val done = java.util.concurrent.CountDownLatch(2)
            val acks = Thread {
                start.await()
                for (o in 1..200_000L) sl.ack(null, mapOf("w1" to o, "w2" to o))
                done.countDown()
            }
            val subs = Thread {
                start.await()
                runBlocking {
                    repeat(2_000) {
                        sl.unsub("tx", buildJsonObject { put("wid", "w1") })
                        sl.sub("tx", txSub(uu = "1f8e2c1a-1111-4222-8333-94445555${1000 + it % 9000}"))
                    }
                }
                done.countDown()
            }
            acks.isDaemon = true; subs.isDaemon = true
            acks.start(); subs.start()
            assertTrue(done.await(30, java.util.concurrent.TimeUnit.SECONDS), "deadlock: " + threadDump())
            suspend fun acked(o: Long): Boolean {
                sl.ack(null, mapOf("w1" to o))
                var seen = false
                withTimeoutOrNull(10_000) {
                    while (!seen) {
                        val f = c.fromClient.receive()
                        seen = f.type == CrpType.ACK && f["tx"]?.jsonObject?.get("w1")?.jsonPrimitive?.content == "$o"
                    }
                }
                return seen
            }
            assertTrue(acked(1_000_000L), "the link still acknowledges")
            assertTrue(sl.unsub("tx", buildJsonObject { put("wid", "w1") })) // w1 is held: a SUB without it is `tx-resub` (kolo 1c W1)
            assertTrue(sl.sub("tx", txSub(uu = "2f8e2c1a-1111-4222-8333-944455556666")))
            assertTrue(acked(3L), "after the last SUB the ACK 3 of the new watch went out")
            assertEquals(emptyList(), errors.map { it.toString() }, "nothing failed in the link's workers")
        } finally {
            scope.cancel()
        }
    }

    /** A daemon side for a link built by hand: the C2S decoder wants the magic and a HELLO first, as the connection writes them. */
    private suspend fun handBuiltConn(): FakeCrd.Conn = FakeCrd.Conn(1).also { c ->
        val hello = buildJsonObject {
            put("proto", 1); put("dev", "android-706cbd7b"); put("link", "l"); put("att", 1); put("ie", "5f1c0e9a7b3d2c41"); put("app", "1.0.600")
            put("feats", JsonArray(allFeats.map { JsonPrimitive(it) })); put("maxFrame", 1 shl 20)
        }
        c.pipe.write(Crp.MAGIC + CrpCodec.encode(CrpType.HELLO, hello))
        c.fromClient.receive()
        c.sent.clear()
    }

    private fun threadDump(): String = java.lang.management.ManagementFactory.getThreadMXBean().dumpAllThreads(true, true)
        .joinToString("") { it.toString() }

    /** (a1) K4 / RAK-5 (probe P9): a header over the codec's 65 535 B is `CrpStreamInvalid("header-size")`, nothing sent (mutant: no `try`). */
    @Test fun aHeaderOverTheCodecsLimitIsInvalidNeverAProtoError() = runTest {
        val (h, c) = linkUp()
        refused(h.link, c, "header-size") { h.link.sub("tx", txSub("cwd" to "x".repeat(70_000))) }
        assertIs<CrpState.Up>(h.conn.state.value)
    }

    /** (a1) K5 / RAK-6: a `SNAP` of another stream reaches no handler (the codec checks `st` only for EV); logged, dropped. */
    @Test fun aSnapOfAnotherStreamReachesNoHandler() = runTest {
        val (h, c) = linkUp()
        c.frame(CrpType.SNAP, buildJsonObject { put("st", "tx"); put("ep", "E"); put("seq", 1L); put("from", 1L); put("reason", "new") })
        runCurrent()
        assertEquals(emptyList(), h.tx.frames.toList(), "the tx handler takes TX only")
        assertEquals(emptyList(), h.ev.frames.toList())
        assertEquals(1, logs.count { it == "CRP srv-1 stream frame dropped type=SNAP st=tx" }, "$logs")
        assertIs<CrpState.Up>(h.conn.state.value)
    }

    /**
     * (a1) K7 / RKK-5: the daemon's park after Up (BYE `E_OFF`) is `STOPPED` — the connection waits for `retryNow`, no flap — so
     * six of them within 10 min never put the streams off (mutant: Park ⇒ RETRY).
     */
    @Test fun aParkAfterUpIsStoppedAndNoFlap() = runTest {
        val h = newConn(recordFlap = { CrpProcessState.recordFlap(serverId, testScheduler.currentTime) }, streamsOff = { CrpProcessState.streamsOff(serverId) })
        h.conn.start()
        repeat(6) {
            val c = h.fake.next()
            c.expect(CrpType.HELLO); c.welcomeWith(allFeats); runCurrent()
            c.frame(CrpType.BYE, buildJsonObject { put("code", "E_OFF") }); runCurrent()
            assertEquals(CrpState.Down(CrpCause.OFF, null), h.conn.state.value, "parked")
            h.conn.retryNow(); runCurrent()
        }
        assertEquals(List(6) { CrpStreamEnd.STOPPED }, h.ev.downs.map { it.end })
        assertTrue(h.ev.downs.all { it.cause == CrpCause.OFF })
        assertFalse(CrpProcessState.streamsOff(serverId))
        assertFalse(CrpProcessState.recordFlap(serverId, testScheduler.currentTime), "no flap was counted: this is the first")
        h.ev.assertClean(); h.tx.assertClean()
    }

    /** (a1) K8 / RKK-6: a handler that throws an `Error` (`TODO()`) does not stop the loop either: Up, the next frame arrives, an RPC passes. */
    @Test fun aHandlerThatThrowsAnErrorDoesNotStopTheLoop() = runTest {
        val h = newConn()
        val c = up(h)
        h.ev.throwOnFrame = true
        h.ev.frameError = { NotImplementedError("handler not done") }
        c.evLine("E", 1, "a\n"); c.evLine("E", 2, "b\n")
        runCurrent()
        assertEquals(2, h.ev.frames.size, "both frames reached the handler")
        assertIs<CrpState.Up>(h.conn.state.value)
        while (c.fromClient.tryReceive().isSuccess) { /* HELLO */ }
        rpcPasses(h, c)
    }

    /** (a1) K9 / RKK-8: `failAttempt` with a cause other than gap/proto is a `gap` with a line — no strike (mutant: the cause passes). */
    @Test fun failAttemptWithAnotherCauseIsAGap() = runTest {
        val policy = CrpRetryPolicy(Random(7))
        val h = newConn(policy = policy)
        up(h)
        h.link.failAttempt(CrpCause.HUNG, "test")
        advanceTimeBy(100); runCurrent()
        assertEquals(CrpCause.GAP, h.ev.downs.single().cause)
        assertEquals(0, policy.strikes(testScheduler.currentTime), "no strike")
        assertEquals(1, logs.count { it == "CRP srv-1 stream fail cause=hung taken as gap" }, "$logs")
    }

    /** (c) K14 / RTK-2: an `onUp` that throws (an `Error`) keeps the connection Up; the other handler gets its Up, an RPC passes (A06). */
    @Test fun anOnUpThatThrowsKeepsTheConnectionUp() = runTest {
        val h = newConn()
        h.ev.throwOnUp = true
        val c = up(h)
        assertEquals(1, h.ev.ups.size); assertEquals(1, h.tx.ups.size, "the next handler got its Up")
        assertTrue(logs.any { it == "CRP srv-1 handler failed op=up st=ev" }, "$logs")
        while (c.fromClient.tryReceive().isSuccess) { /* HELLO */ }
        rpcPasses(h, c)
    }

    /** (c) K14 / RTK-2: an `onDown` that throws: the other handler still gets its Down, the connection comes Up again, an RPC passes (A07). */
    @Test fun anOnDownThatThrowsStillDownsTheOtherAndTheConnectionComesBack() = runTest {
        val h = newConn()
        h.ev.throwOnDown = true
        val c = up(h)
        c.eof(); runCurrent()
        assertEquals(1, h.ev.downs.size); assertEquals(1, h.tx.downs.size, "the second handler got its Down")
        advanceTimeBy(5_001); runCurrent()
        val c2 = h.fake.next()
        c2.expect(CrpType.HELLO); c2.welcomeWith(allFeats); runCurrent()
        assertIs<CrpState.Up>(h.conn.state.value)
        assertEquals(2, h.tx.ups.size)
        rpcPasses(h, c2)
    }

    /** (c) K14 / RTK-2: an `onSubRefused` that throws: the connection lives and the other handler still gets its frames (A06r). */
    @Test fun anOnSubRefusedThatThrowsKeepsTheOtherHandlersFrames() = runTest {
        val h = newConn()
        h.ev.throwOnRefused = true
        val c = up(h)
        c.err("SUB", "ev", "E_BUSY"); c.txPiece("w1", 0, 5, "hello"); c.err("SUB", "ev", "E_BUSY"); c.txPiece("w1", 5, 9, "more")
        runCurrent()
        assertEquals(2, h.ev.refusals.size)
        assertEquals(2, h.tx.frames.size, "the tx handler's frames still arrive")
        assertIs<CrpState.Up>(h.conn.state.value)
        while (c.fromClient.tryReceive().isSuccess) { /* HELLO */ }
        rpcPasses(h, c)
    }

    /**
     * (c) K15 / RTK-3: the link gets the NEGOTIATED `maxFrame`; three limits of a tx SUB at 64 KiB: a header of 65 532 B goes out,
     * 65 533 B is `frame-size` (a frame = 4 + header, `encode` adds 8), 65 536 B is `header-size` — nothing of them on the wire (A04, A05).
     */
    @Test fun theNegotiatedMaxFrameBoundsEverySub() = runTest {
        val h = newConn()
        h.conn.start()
        val c = h.fake.next()
        c.expect(CrpType.HELLO)
        c.welcomeWith(allFeats, maxFrame = Crp.MIN_MAX_FRAME); runCurrent()
        assertEquals(Crp.MIN_MAX_FRAME, h.ev.ups.single().link.maxFrame)
        fun subOf(headerBytes: Int): JsonObject {
            val base = CrpJson.canonicalHeader(JsonObject(txSub("cwd" to "") + ("st" to JsonPrimitive("tx")))).size
            return txSub("cwd" to "x".repeat(headerBytes - base))
        }
        assertEquals(65_532, CrpJson.canonicalHeader(JsonObject(subOf(65_532) + ("st" to JsonPrimitive("tx")))).size)
        refused(h.link, c, "frame-size") { h.link.sub("tx", subOf(65_533)) }
        refused(h.link, c, "header-size") { h.link.sub("tx", subOf(65_536)) }
        assertTrue(h.link.sub("tx", subOf(65_532)))
        assertEquals(65_532 + 8, CrpCodec.encode(CrpType.SUB, c.expect(CrpType.SUB).header).size)
    }

    /**
     * (c) K16 / RTK-4: on the link itself — a `failAttempt` while the flusher is still writing an earlier ACK flushes what was
     * acknowledged since and only then ends the attempt, once (A10: no flush; M33: not idempotent).
     */
    @Test fun failAttemptFlushesWhatTheFlusherHasNotSentAndEndsTheAttemptOnce() = runTest {
        val c = handBuiltConn()
        val io = StandardTestDispatcher(testScheduler)
        val writer = CrpWriter(c.pipe, io, { testScheduler.currentTime })
        val ends = ArrayList<Pair<CrpCause, List<Long?>>>()
        fun acked() = c.sent.filter { it.type == CrpType.ACK }.map { CrpJson.intValue(it["tx"]?.jsonObject?.get("w1")) }
        val sl = CrpStreamLinkImpl(1, allFeats, 1 shl 20, CrpLink(1, 1, allFeats, 1 shl 20, writer, backgroundScope), backgroundScope) { cause, _ ->
            ends += cause to acked()
        }
        c.writeDelayMs = 100
        sl.ack(null, mapOf("w1" to 10L)); runCurrent() // the flusher writes ACK 10 (100 ms)
        sl.ack(null, mapOf("w1" to 42L)) // queued while it writes: the flusher would take it only on its next turn
        sl.failAttempt(CrpCause.GAP, "g1")
        sl.failAttempt(CrpCause.PROTO, "g2")
        runCurrent(); advanceTimeBy(1_000); runCurrent()
        assertEquals(1, ends.size, "one end per attempt: $ends")
        assertEquals(CrpCause.GAP to listOf<Long?>(10L, 42L), ends.single(), "ACK 42 was on the wire before the end")
        sl.end()
    }

    /** (c) K17 / RTK-5: a released layer is `RELEASED` whatever the stop's reason (an Off of the policy racing the release; A24). */
    @Test fun aReleasedLayerIsReleasedWhateverTheStopsReason() = runTest {
        var rel = false
        val h = newConn(released = { rel })
        up(h)
        rel = true
        h.conn.stop("flag-off")
        advanceTimeBy(1_500); runCurrent()
        assertEquals(CrpStreamEnd.RELEASED, h.ev.downs.single().end)
        assertEquals(CrpStreamEnd.RELEASED, h.tx.downs.single().end)
    }

    /**
     * (c) K21 / RTK-9: a WELCOME without `now` never comes Up — `now` is a required key of WELCOME in the codec (`gen.py`), so the
     * attempt ends `proto` and no handler hears of it; an Up therefore always carries `nowMs` (question to the lead, BP19/R3).
     */
    @Test fun aWelcomeWithoutNowIsRefusedSoEveryUpHasNow() = runTest {
        val h = newConn()
        h.conn.start()
        val c = h.fake.next()
        c.expect(CrpType.HELLO); c.welcomeWith(allFeats, now = null); runCurrent()
        assertEquals(CrpCause.PROTO, assertIs<CrpState.Down>(h.conn.state.value).cause)
        assertEquals(emptyList(), h.ev.calls.toList()); assertEquals(emptyList(), h.tx.calls.toList())
    }

    // ---- Kolo 1c (dodatek B2bc-3 §3.1): D18 against `kolo1b-tree` — (a1) red by an assertion there, (c) green there, a named mutant ----

    private val uuid2 = "1f8e2c1a-1111-4222-8333-944455556666"

    /** 500 wids of 128 characters: one merged ACK of them is over the codec's 65 535 B header (`header-size`). */
    private fun manyWids(): Map<String, Long> = (0 until 500).associate { "w%03d".format(it) + "x".repeat(124) to 1L }

    /** A scope of the test's scheduler whose uncaught failures land in [errors] (never in `runTest`). */
    private fun TestScope.catching(errors: MutableList<Throwable>): CoroutineScope =
        CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[Job]) + CoroutineExceptionHandler { _, e -> errors += e })

    /**
     * (a1) Kc1 / W1 (RAKb-1): a tx SUB of a wid the link holds is refused as `tx-resub` — nothing on the wire, one line — and changes
     * no ACK state: after the refusal an ACK below the one sent still stays, a higher one goes (mutants W1-M1 no check, W1-M2 the
     * check after the state was forgotten).
     */
    @Test fun aTxSubOfAHeldWidIsRefusedAsResubAndChangesNothing() = runTest {
        val (h, c) = linkUp()
        assertTrue(h.link.sub("tx", txSub())); c.expect(CrpType.SUB)
        h.link.ack(null, mapOf("w1" to 10L)); runCurrent()
        assertEquals(10L, nextAckOfW1(c))
        refused(h.link, c, "tx-resub") { h.link.sub("tx", txSub(uu = uuid2)) }
        assertEquals(1, sentOf(c, CrpType.SUB).size, "one SUB on the wire")
        assertEquals(1, logs.count { it == "CRP srv-1 stream sub refused rule=tx-resub" }, "$logs")
        h.link.ack(null, mapOf("w1" to 5L)); runCurrent()
        c.nothingMoreSent()
        h.link.ack(null, mapOf("w1" to 11L)); runCurrent()
        assertEquals(11L, nextAckOfW1(c))
        assertIs<CrpState.Up>(h.conn.state.value)
    }

    /**
     * (c) Kc1 / W1: what is no re-SUB passes — a SUB of the wid after its UNSUB (and its first small ACK goes out), a SUB of another
     * wid while one is held, an ev SUB twice (mutants W1-M3 = N27 the UNSUB keeps the generation, W1-M4 the rule for ev too).
     */
    @Test fun aSubAfterTheUnsubOfAnotherWidOrOfEvIsNoResub() = runTest {
        val (h, c) = linkUp()
        assertTrue(h.link.sub("tx", txSub())); c.expect(CrpType.SUB)
        h.link.ack(null, mapOf("w1" to 10L)); runCurrent(); assertEquals(10L, nextAckOfW1(c))
        assertTrue(h.link.unsub("tx", buildJsonObject { put("wid", "w1") })); c.expect(CrpType.UNSUB)
        assertTrue(h.link.sub("tx", txSub(uu = uuid2))); c.expect(CrpType.SUB)
        h.link.ack(null, mapOf("w1" to 5L)); runCurrent()
        assertEquals(5L, nextAckOfW1(c), "the new watch's first ACK")
        assertTrue(h.link.sub("tx", txSub(wid = "w2"))); assertEquals("w2", c.expect(CrpType.SUB).str("wid"))
        assertTrue(h.link.sub("ev", buildJsonObject {})); c.expect(CrpType.SUB)
        assertTrue(h.link.sub("ev", buildJsonObject { put("ep", "E"); put("seq", 3L) })); c.expect(CrpType.SUB)
        assertTrue(logs.none { "refused" in it }, "$logs")
    }

    /** (a1) Kc2 / W2 b. 1 (RAKb-2 N1): an ev `ep` over [CrpStreamLinkImpl.MAX_EP] is refused at once and queues nothing; 256 goes, 257 not. */
    @Test fun anAckWithATooLongEpIsRefusedAtOnceAndQueuesNothing() = runTest {
        val (h, c) = linkUp()
        refused(h.link, c, "ack-ev") { h.link.ack(CrpEvPos("x".repeat(70_000), 1), null) }
        refused(h.link, c, "ack-ev") { h.link.ack(CrpEvPos("x".repeat(257), 1), null) }
        h.link.ack(null, mapOf("w1" to 5L)); runCurrent()
        val f = c.expect(CrpType.ACK)
        assertEquals(JsonObject(emptyMap()), f["acks"]!!.jsonObject, "nothing of the refused ev position was queued")
        assertEquals(5L, CrpJson.intValue(f["tx"]!!.jsonObject["w1"]))
        assertTrue(h.link.ack(CrpEvPos("e".repeat(256), 1), null)); runCurrent()
        assertEquals("e".repeat(256), c.expect(CrpType.ACK)["acks"]!!.jsonObject["ev"]!!.jsonObject["ep"]!!.jsonPrimitive.content)
        assertIs<CrpState.Up>(h.conn.state.value)
    }

    /**
     * (a1) Kc2 / W2 b. 2-3 (RAKb-2 N2): a `failAttempt` whose own flush is refused (a merged ACK over the codec's limit) still ends
     * the attempt, once, with one line (mutants: `flushAcks` without the `catch`).
     */
    @Test fun aFailAttemptWhoseFlushIsRefusedStillEndsTheAttemptOnce() = runTest {
        val (h, c) = linkUp()
        c.writeDelayMs = 100
        h.link.ack(null, mapOf("w1" to 1L)); runCurrent() // the flusher is writing ACK 1
        h.link.ack(null, manyWids()) // queued meanwhile: failAttempt's flush takes it
        h.link.failAttempt(CrpCause.GAP, "gap-test")
        advanceTimeBy(1_000); runCurrent()
        assertEquals(listOf(CrpCause.GAP), h.ev.downs.map { it.cause }, "the attempt ended once")
        assertEquals(1, logs.count { it == "CRP srv-1 stream ack refused rule=header-size" }, "$logs")
        h.ev.assertClean()
    }

    /** (a1) Kc2 / W2 b. 4 (RAKb-2 N4): a refused ACK in the queue leaves the barrier alone — true after its PONG, never a throw. */
    @Test fun aBarrierBehindARefusedAckIsTrueAfterItsPong() = runTest {
        val (h, c) = linkUp()
        c.writeDelayMs = 100
        h.link.ack(null, mapOf("w1" to 1L)); runCurrent() // the flusher is writing ACK 1
        h.link.ack(null, manyWids())
        val b = async { runCatching { h.link.barrier() } }
        advanceTimeBy(1_000); runCurrent()
        val ping = generateSequence { c.fromClient.tryReceive().getOrNull() }.firstOrNull { it.type == CrpType.PING }
        if (ping != null) { c.frame(CrpType.PONG, buildJsonObject { put("t", ping.int("t")!!) }); advanceTimeBy(1_000); runCurrent() }
        assertEquals("true", b.await().fold({ "$it" }, { "threw $it" }), "the barrier's verdict")
        assertEquals(1, logs.count { it == "CRP srv-1 stream ack refused rule=header-size" }, "$logs")
        c.eof(); runCurrent()
        assertFalse(h.link.barrier(), "after the attempt ended: false")
    }

    /**
     * (a1) Kc2 / W2 b. 2 (RAKb-2 N10, RKKb-1): on the link itself with a small `maxFrame` — a merged ACK over it is dropped, nothing
     * reaches the scope's handler, the flusher goes on and the next small ACK goes out; no loop (mutants: no `catch`; the refused
     * values queued again).
     */
    @Test fun aMergedAckOverTheFrameLimitIsDroppedAndTheFlusherGoesOn() = runTest {
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val scope = catching(errors)
        val c = handBuiltConn()
        val writer = CrpWriter(c.pipe, StandardTestDispatcher(testScheduler), { testScheduler.currentTime })
        val sl = CrpStreamLinkImpl(1, allFeats, 200, CrpLink(1, 1, allFeats, 200, writer, scope), scope) { _, _ -> }
        sl.ack(null, (1..10).associate { "wid-%02d-".format(it) + "x".repeat(20) to 7L }); runCurrent()
        assertEquals(emptyList(), errors.map { it.toString() }, "nothing thrown on the flusher's way")
        sl.ack(null, mapOf("w1" to 5L)); runCurrent()
        val acks = c.sent.filter { it.type == CrpType.ACK }
        assertEquals(listOf<Long?>(5L), acks.map { CrpJson.intValue(it["tx"]?.jsonObject?.get("w1")) }, "only the small ACK went out")
        assertEquals(1, acks.single()["tx"]!!.jsonObject.size, "the refused values were not queued again")
        sl.end()
    }

    /**
     * (a1) Kc2 / W2 b. 3 (N2b): a `failAttempt` whose flush throws something `write()` never swallows (a [StackOverflowError]
     * from the pipe) still ends the attempt, once; the error itself goes on to the scope (W3) — mutant: `failAttempt` without `finally`.
     */
    @Test fun aFailAttemptWhoseFlushThrowsAnErrorStillEndsTheAttemptOnce() = runTest {
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val scope = catching(errors)
        val c = handBuiltConn()
        var boom = false
        val pipe = object : CrpPipe by c.pipe {
            override suspend fun write(bytes: ByteArray) { if (boom) throw StackOverflowError("pipe"); c.pipe.write(bytes) }
        }
        val writer = CrpWriter(pipe, StandardTestDispatcher(testScheduler), { testScheduler.currentTime })
        val ends = ArrayList<Pair<CrpCause, String>>()
        val sl = CrpStreamLinkImpl(1, allFeats, 1 shl 20, CrpLink(1, 1, allFeats, 1 shl 20, writer, scope), scope) { cause, code -> ends += cause to code }
        c.writeDelayMs = 100
        sl.ack(null, mapOf("w1" to 10L)); runCurrent() // the flusher is inside the pipe's write of ACK 10
        boom = true
        sl.ack(null, mapOf("w1" to 42L)) // failAttempt's flush takes it and the pipe throws
        sl.failAttempt(CrpCause.GAP, "g1")
        runCurrent(); advanceTimeBy(1_000); runCurrent()
        assertEquals(listOf(CrpCause.GAP to "g1"), ends, "the attempt ended once")
        assertTrue(errors.any { it is StackOverflowError }, "the VirtualMachineError went on: $errors")
        sl.end()
    }

    /**
     * (a1) Kc2 / W2 b. 4 (N4b): a PING the rules refuse (a `maxFrame` below it) — `barrier()` answers false without a throw and the
     * attempt ends `gap` `barrier-refused` (mutants: the barrier lets the exception out; false without `failAttempt`).
     */
    @Test fun aBarrierWhosePingIsRefusedEndsTheAttemptAndSaysFalse() = runTest {
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val scope = catching(errors)
        val c = handBuiltConn()
        val writer = CrpWriter(c.pipe, StandardTestDispatcher(testScheduler), { testScheduler.currentTime })
        val ends = ArrayList<Pair<CrpCause, String>>()
        val sl = CrpStreamLinkImpl(1, allFeats, 4, CrpLink(1, 1, allFeats, 4, writer, scope), scope) { cause, code -> ends += cause to code }
        val r = runCatching { sl.barrier() }
        runCurrent(); advanceTimeBy(100); runCurrent()
        assertEquals("false", r.fold({ "$it" }, { "threw $it" }), "the barrier's verdict")
        assertEquals(listOf(CrpCause.GAP to "barrier-refused"), ends)
        assertEquals(emptyList(), c.sent.filter { it.type == CrpType.PING }, "no PING on the wire")
        assertEquals(emptyList(), errors.map { it.toString() })
        sl.end()
    }

    /**
     * (b) Kc1/Kc2: the link counts what it refused and logs it under a fixed key of the limiter (W8): `refused/tx-resub` and
     * `ack-refused` (mutants: a counter not raised; the rule word in the key).
     */
    @Test fun theLinkCountsAndLogsWhatItRefusedUnderFixedKeys() = runTest {
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val scope = catching(errors)
        val c = handBuiltConn()
        val writer = CrpWriter(c.pipe, StandardTestDispatcher(testScheduler), { testScheduler.currentTime })
        val lines = ArrayList<Triple<String, String, String>>()
        val sl = CrpStreamLinkImpl(1, allFeats, 200, CrpLink(1, 1, allFeats, 200, writer, scope), scope, { k, kind, rule -> lines += Triple(k, kind, rule) }) { _, _ -> }
        assertTrue(sl.sub("tx", txSub()))
        assertFailsWith<CrpStreamInvalid> { sl.sub("tx", txSub(uu = uuid2)) }
        assertFailsWith<CrpStreamInvalid> { sl.sub("tx", txSub(uu = uuid2)) }
        sl.ack(null, (1..10).associate { "wid-%02d-".format(it) + "x".repeat(20) to 7L }); runCurrent()
        assertEquals(2, sl.refusedResubs.get())
        assertEquals(1, sl.refusedAcks.get())
        assertEquals(
            listOf(Triple("refused/tx-resub", "sub", "tx-resub"), Triple("refused/tx-resub", "sub", "tx-resub"), Triple("ack-refused", "ack", "frame-size")),
            lines,
        )
        assertEquals(emptyList(), errors.map { it.toString() })
        sl.end()
    }

    /**
     * (a1) Kc3 (RAKb-3 N3b): an ev position whose `ep` is over [CrpStreamLinkImpl.MAX_EP] is dropped with the line of a bad shape —
     * the HELLO goes out without `resume` and the connection comes Up; an `ep` of 256 still goes (mutant: no length check).
     */
    @Test fun anEvResumeWithATooLongEpIsDroppedAndTheHelloGoesOut() = runTest {
        val h = newConn(ev = evHandler { obj("ep" to "e".repeat(65_400), "seq" to 1L) })
        h.conn.start(); runCurrent()
        val c = h.fake.next(); runCurrent()
        val hello = sentOf(c, CrpType.HELLO)
        assertEquals(1, hello.size, "the HELLO went out: ${h.conn.state.value}")
        assertFalse("resume" in hello.single().header)
        c.welcomeWith(allFeats); runCurrent()
        assertIs<CrpState.Up>(h.conn.state.value)
        assertEquals(1, logs.count { it == "CRP srv-1 resume dropped st=ev" }, "$logs")
        val pos = obj("ep" to "e".repeat(256), "seq" to 1L)
        val h2 = newConn(ev = evHandler { pos })
        h2.conn.start(); runCurrent()
        assertEquals(buildJsonObject { put("ev", pos) }, h2.fake.next().expect(CrpType.HELLO)["resume"]!!.jsonObject)
    }

    /**
     * (a1) Kc4 / W3 (RTKb-1): a handler that throws a `CancellationException` — not the loop's own cancellation — is a handler's
     * failure like any other: both frames arrive, the connection stays Up with one line and an RPC passes (mutant: `guarded` lets CE out).
     */
    @Test fun aHandlerThatThrowsACancellationDoesNotStopTheLoop() = runTest {
        val h = newConn()
        val c = up(h)
        h.ev.throwOnFrame = true
        h.ev.frameError = { kotlinx.coroutines.CancellationException("the handler's own") }
        c.evLine("E", 1, "a\n"); c.evLine("E", 2, "b\n")
        runCurrent()
        assertEquals(2, h.ev.frames.size, "both frames reached the handler")
        assertIs<CrpState.Up>(h.conn.state.value)
        assertEquals(1, logs.count { it == "CRP srv-1 handler failed op=frame st=ev" }, "$logs")
        while (c.fromClient.tryReceive().isSuccess) { /* HELLO */ }
        rpcPasses(h, c)
    }

    /** (a1) Kc4 / W3: a `helloResume()` that throws a `CancellationException` costs the position, never the attempt: HELLO, Up. */
    @Test fun aHelloResumeThatThrowsACancellationCostsOnlyThePosition() = runTest {
        val h = newConn(ev = evHandler { throw kotlinx.coroutines.CancellationException("the handler's own") })
        h.conn.start(); runCurrent()
        val c = h.fake.next(); runCurrent()
        val hello = sentOf(c, CrpType.HELLO)
        assertEquals(1, hello.size, "the HELLO went out: ${h.conn.state.value}")
        assertFalse("resume" in hello.single().header)
        c.welcomeWith(allFeats); runCurrent()
        assertIs<CrpState.Up>(h.conn.state.value)
        assertEquals(1, h.ev.ups.size)
        assertEquals(1, logs.count { it == "CRP srv-1 handler failed op=resume st=ev" }, "$logs")
    }

    /**
     * (c) Kc4 / W3 (RTKb-4 N05): a [VirtualMachineError] of a handler is never swallowed — it reaches the scope's handler and the
     * loop does not go on silently with the next frame (mutant N05: `guarded` swallows it).
     */
    @Test fun aVirtualMachineErrorOfAHandlerIsNeverSwallowed() = runTest {
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val h = newConn(scope = catching(errors))
        val c = up(h)
        h.ev.throwOnFrame = true
        h.ev.frameError = { StackOverflowError("handler") }
        c.evLine("E", 1, "a\n"); c.evLine("E", 2, "b\n")
        runCurrent()
        assertTrue(errors.any { it is StackOverflowError }, "the error went on: $errors")
        assertEquals(1, h.ev.frames.size, "the loop did not go on silently")
        assertTrue(logs.none { "handler failed" in it }, "$logs")
    }

    /** (c) Kc5 (RTKb-2 N08): `failAttempt(PROTO)` alone is a Down `proto` with a strike — never taken as a gap (mutant N08: PROTO ⇒ gap). */
    @Test fun failAttemptWithProtoIsAStrikeAndNoGap() = runTest {
        val policy = CrpRetryPolicy(Random(7))
        val h = newConn(policy = policy)
        up(h)
        h.link.failAttempt(CrpCause.PROTO, "test")
        advanceTimeBy(100); runCurrent()
        assertEquals(CrpCause.PROTO, h.ev.downs.single().cause)
        assertEquals(1, policy.strikes(testScheduler.currentTime), "one strike")
        assertTrue(logs.none { "taken as gap" in it }, "$logs")
    }

    /**
     * (a1) Kc7 / W8 (RKKb-2): a daemon that names a thousand streams never grows the limiter — the key is a fixed class, the word
     * goes into the line only (mutant: the daemon's word in the key).
     */
    @Test fun aDaemonsStreamNamesNeverGrowTheLimiter() = runTest {
        val (h, c) = linkUp()
        for (i in 0 until 1_000) c.frame(CrpType.SNAP, buildJsonObject { put("st", "s$i"); put("ep", "E"); put("seq", 1L); put("from", 1L); put("reason", "new") })
        runCurrent()
        val dropped = logs.filter { "stream frame dropped" in it }
        assertTrue(dropped.size <= 3, "one slot per class, not per word: ${dropped.size}")
        assertEquals("CRP srv-1 stream frame dropped type=SNAP st=s0", dropped.first(), "the word is in the line")
        assertIs<CrpState.Up>(h.conn.state.value)
    }

    /**
     * (c) Kc8 (RTKb-4 N16): a SUB refused for its size changes no ACK state and holds no wid — `build()` checks the size before
     * anything (mutant N16: `build` without `checkSize`, so the state is forgotten and the wid held before `write` throws).
     */
    @Test fun aSubRefusedForItsSizeChangesNoAckStateAndHoldsNoWid() = runTest {
        val h = newConn()
        h.conn.start()
        val c = h.fake.next()
        c.expect(CrpType.HELLO)
        c.welcomeWith(allFeats, maxFrame = Crp.MIN_MAX_FRAME); runCurrent()
        fun big(wid: String): JsonObject {
            val base = CrpJson.canonicalHeader(JsonObject(txSub("cwd" to "", wid = wid) + ("st" to JsonPrimitive("tx")))).size
            return txSub("cwd" to "x".repeat(65_533 - base), wid = wid)
        }
        h.link.ack(null, mapOf("w1" to 10L)); runCurrent()
        assertEquals(10L, nextAckOfW1(c))
        refused(h.link, c, "frame-size") { h.link.sub("tx", big("w1")) }
        h.link.ack(null, mapOf("w1" to 5L)); runCurrent()
        c.nothingMoreSent() // the maximum of w1 stayed
        refused(h.link, c, "frame-size") { h.link.sub("tx", big("w2")) }
        assertTrue(h.link.sub("tx", txSub(wid = "w2")), "w2 is not held: its SUB is no re-SUB")
        assertEquals("w2", c.expect(CrpType.SUB).str("wid"))
        h.link.ack(null, mapOf("w2" to 5L)); runCurrent()
        assertEquals(5L, CrpJson.intValue(c.expect(CrpType.ACK)["tx"]!!.jsonObject["w2"]))
    }

    // ---- Kolo 2 (dodatek B2bc-4 §1.1 K2-4, K2-5): D18 against BASE `da8df463` ----

    /**
     * (a1) K2-4 (RAKc-3, probe K7): an ACK value over 2^53 is refused at once — tx `o` as `ack-tx-o`, ev `seq` as `ack-ev` — and nothing
     * of it is queued (crd parses integers within 53 bits: above is `E_PROTO`, a strike for the whole server); 2^53 itself goes
     * (mutants: no upper bound of `o`; no upper bound of `seq`).
     */
    @Test fun anAckValueOverTwoToThe53IsRefusedAtOnceAndQueuesNothing() = runTest {
        val (h, c) = linkUp()
        val max = 1L shl 53
        refused(h.link, c, "ack-tx-o") { h.link.ack(null, mapOf("w1" to 5L, "w2" to max + 1)) }
        refused(h.link, c, "ack-ev") { h.link.ack(CrpEvPos("E", max + 1), null) }
        refused(h.link, c, "ack-tx-o") { h.link.ack(null, mapOf("w3" to Long.MAX_VALUE)) }
        assertTrue(h.link.ack(CrpEvPos("E", max), mapOf("w2" to max))); runCurrent()
        val f = c.expect(CrpType.ACK)
        assertEquals(max, CrpJson.intValue(f["tx"]!!.jsonObject["w2"]))
        assertEquals(max, CrpJson.intValue(f["acks"]!!.jsonObject["ev"]!!.jsonObject["seq"]))
        assertFalse("w1" in f["tx"]!!.jsonObject, "nothing of the refused call was queued")
        c.nothingMoreSent()
        assertIs<CrpState.Up>(h.conn.state.value)
    }

    /**
     * (c) K2-4 "the same in `resumeOf`": an ev position whose `seq` is over 2^53 is dropped with the line of a bad shape and the HELLO
     * goes out without `resume`; 2^53 itself is kept (`CrpJson.intValue` reads integers within 53 bits; mutant: `resumeOf` taking the
     * raw number).
     */
    @Test fun anEvResumeWithASeqOverTwoToThe53IsDroppedAndTheHelloGoesOut() = runTest {
        val max = 1L shl 53
        val h = newConn(ev = evHandler { obj("ep" to "a1b2c3d4", "seq" to max + 1) })
        h.conn.start(); runCurrent()
        val hello = h.fake.next().expect(CrpType.HELLO)
        assertFalse("resume" in hello.header)
        assertEquals(1, logs.count { it == "CRP srv-1 resume dropped st=ev" }, "$logs")
        val pos = obj("ep" to "a1b2c3d4", "seq" to max)
        val h2 = newConn(ev = evHandler { pos })
        h2.conn.start(); runCurrent()
        assertEquals(buildJsonObject { put("ev", pos) }, h2.fake.next().expect(CrpType.HELLO)["resume"]!!.jsonObject)
    }

    /**
     * (c) K2-5 RTKc-1 (probe `probeV12`): a refused merged ACK marks none of its values as sent — the same value of one of its wids,
     * acknowledged alone afterwards, goes out (mutant V12: the refused snapshot marked as sent).
     */
    @Test fun aRefusedMergedAckMarksNothingAsSent() = runTest {
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val scope = catching(errors)
        val c = handBuiltConn()
        val writer = CrpWriter(c.pipe, StandardTestDispatcher(testScheduler), { testScheduler.currentTime })
        val sl = CrpStreamLinkImpl(1, allFeats, 200, CrpLink(1, 1, allFeats, 200, writer, scope), scope) { _, _ -> }
        val many = (1..10).associate { "wid-%02d-".format(it) + "x".repeat(20) to 7L }
        sl.ack(null, many); runCurrent()
        val w = many.keys.first()
        sl.ack(null, mapOf(w to 7L)); runCurrent()
        val acks = c.sent.filter { it.type == CrpType.ACK }
        assertEquals(listOf<Long?>(7L), acks.map { CrpJson.intValue(it["tx"]?.jsonObject?.get(w)) }, "the refused value was never marked as sent")
        assertEquals(emptyList(), errors.map { it.toString() })
        sl.end()
    }

    /**
     * (c) K2-5 RTKc-2 (probe `probeV05`): two `tx-resub` within the limiter's window are one line; the next one after 60 s is a line
     * with `repeated=1` (mutant V05: the refusal line past the limiter).
     */
    @Test fun twoResubsInOneWindowAreOneLineAndTheNextWindowSaysRepeated() = runTest {
        val (h, c) = linkUp()
        assertTrue(h.link.sub("tx", txSub())); c.expect(CrpType.SUB)
        refused(h.link, c, "tx-resub") { h.link.sub("tx", txSub(uu = uuid2)) }
        refused(h.link, c, "tx-resub") { h.link.sub("tx", txSub(uu = uuid2)) }
        assertEquals(listOf("CRP srv-1 stream sub refused rule=tx-resub"), logs.filter { "refused" in it }, "one line per window")
        answerPings(c, 60_000)
        refused(h.link, c, "tx-resub") { h.link.sub("tx", txSub(uu = uuid2)) }
        assertEquals(
            listOf("CRP srv-1 stream sub refused rule=tx-resub", "CRP srv-1 stream sub refused rule=tx-resub repeated=1"),
            logs.filter { "refused" in it },
        )
    }

    /**
     * (c) K2-5 RTKc-3 (probe `probeV06`, closes RKKc-4): a dropped stream frame's limiter key is its class — a SNAP of an unknown `st`
     * (`other`) does not hide the next dropped `ev` frame (no ev handler) (mutant V06: one class for ev/tx/other).
     */
    @Test fun anEvDropAfterAnOtherDropStillLogs() = runTest {
        val h = newConn(handlers = listOf(txHandler()))
        val c = up(h)
        c.frame(CrpType.SNAP, buildJsonObject { put("st", "zz"); put("ep", "E"); put("seq", 1L); put("from", 1L); put("reason", "new") })
        c.frame(CrpType.SNAP, buildJsonObject { put("st", "ev"); put("ep", "E"); put("seq", 1L); put("from", 1L); put("reason", "new") })
        runCurrent()
        assertEquals(
            listOf("CRP srv-1 stream frame dropped type=SNAP st=zz", "CRP srv-1 stream frame dropped type=SNAP st=ev"),
            logs.filter { "stream frame dropped" in it },
        )
    }

    /**
     * (c) K2-5 RTKc-4 (probe `probeV07`): an [OutOfMemoryError] of a handler is never swallowed either — every
     * [VirtualMachineError], not only `StackOverflowError` (mutant V07: `guarded` rethrows only `StackOverflowError`).
     */
    @Test fun anOutOfMemoryErrorOfAHandlerIsNeverSwallowed() = runTest {
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val h = newConn(scope = catching(errors))
        val c = up(h)
        h.ev.throwOnFrame = true
        h.ev.frameError = { OutOfMemoryError("handler") }
        c.evLine("E", 1, "a\n"); c.evLine("E", 2, "b\n")
        runCurrent()
        assertTrue(errors.any { it is OutOfMemoryError }, "the error went on: $errors")
        assertEquals(1, h.ev.frames.size, "the loop did not go on silently")
    }
}
