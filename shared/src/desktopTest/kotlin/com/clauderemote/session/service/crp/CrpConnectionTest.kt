package com.clauderemote.session.service.crp

import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpConnection
import com.clauderemote.session.service.crp.conn.CrpIds
import com.clauderemote.session.service.crp.conn.CrpLink
import com.clauderemote.session.service.crp.conn.CrpLog
import com.clauderemote.session.service.crp.conn.CrpNotSent
import com.clauderemote.session.service.crp.conn.CrpRetryPolicy
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.conn.CrpWriter
import com.clauderemote.session.service.crp.conn.CrpPipe
import com.clauderemote.session.service.crp.conn.CrpTransport
import com.clauderemote.session.service.crp.rpc.CrpRemoteExec
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `CrpConnection` (zadání 1B, dodatek D3) against [FakeCrd], in virtual time: the handshake and the s2c direction of the
 * golden vectors 01, 02, 03, 04, 24, 31, 32, 43, 44, 45 replayed, each fallback cause, strikes, backoff, caps, liveness.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CrpConnectionTest {
    private val serverId = "srv-1"
    private val logs = ArrayList<String>()

    private class H(val conn: CrpConnection, val fake: FakeCrd, val store: FakeAttemptStore, val trouble: IntArray)

    private var skew = 0L

    private fun TestScope.newConn(
        fake: FakeCrd = FakeCrd(),
        store: FakeAttemptStore = FakeAttemptStore(),
        id: String = serverId,
        fg: Boolean = true,
        policy: CrpRetryPolicy = CrpRetryPolicy(Random(7)),
        scope: CoroutineScope = backgroundScope,
        busy: () -> Boolean = { false },
        transport: CrpTransport = fake,
        awaitTransport: suspend () -> Unit = {},
    ): H {
        // [0] every channel trouble, [1] those that were a write-stall (B2a E3: closeStuck only for those)
        val trouble = IntArray(2)
        val c = CrpConnection(
            serverId = id, transport = transport, store = store, dev = "android-706cbd7b", app = "1.0.600",
            scope = scope, io = StandardTestDispatcher(testScheduler), clock = { testScheduler.currentTime + skew },
            random = Random(7), log = { synchronized(logs) { logs += it } }, onChannelTrouble = { stall -> trouble[0]++; if (stall) trouble[1]++ },
            foreground = fg, policy = policy, busy = busy, awaitTransport = awaitTransport,
        )
        return H(c, fake, store, trouble)
    }

    private fun v(n: String) = CrpGolden.byNumber(n)

    private fun welcomeHex(n: String = "02", conn: String = "A") =
        CrpGolden.frames(v(n)).first { it.conn == conn && it.dir == "s2c" && it.typeName == "WELCOME" }.hex

    private fun FakeCrd.Conn.welcome() = raw(Crp.MAGIC + CrpGolden.hex(welcomeHex()))

    private suspend fun TestScope.up(h: H): FakeCrd.Conn {
        h.conn.start()
        val c = h.fake.next()
        c.expect(CrpType.HELLO)
        c.welcome()
        runCurrent()
        assertIs<CrpState.Up>(h.conn.state.value)
        return c
    }

    private fun down(h: H): CrpState.Down = assertIs<CrpState.Down>(h.conn.state.value, "state ${h.conn.state.value}")

    private fun bye(code: String, retryMs: Long? = null) = buildJsonObject {
        put("code", code)
        if (retryMs != null) put("retryMs", retryMs)
    }

    // ---- K0.9 (V3-1, D18 class c: green at C0i, mutant M19 turns it red) ----

    /**
     * An attempt failed and the exec transport is not up when the connection comes round again: `state` stays the `Down(cause)`
     * of the failure while it waits for the transport — the reset to `idle` belongs to a connection that waited for a held lease
     * (dodatek B2a-5 S5), not to every pass of the loop. M19 = the reset without its `if (held)` guard.
     */
    @Test
    fun afterAFailedAttemptAnUnavailableTransportLeavesTheDownCauseNotIdle() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var waits = 0
        val h = newConn(awaitTransport = { if (waits++ > 0) gate.await() }) // the first pass: up; the second: the transport is gone
        val c = up(h)
        c.eof()
        runCurrent()
        assertEquals(CrpCause.EOF, down(h).cause)
        assertEquals(5_000L, down(h).retryInMs)
        advanceTimeBy(5_100); runCurrent() // the backoff is over: the loop is round again and waits for the transport
        assertEquals(2, waits, "the second pass reached the wait for the transport")
        assertEquals(CrpState.Down(CrpCause.EOF, 5_000L), h.conn.state.value, "still the failure's Down, never idle")
        gate.complete(Unit)
    }

    // ---- K0.5 V1 (a): the cap of `gap` in the retry policy (D18 class a: red at C0i by assertion) ----

    /**
     * 3 gaps within 10 min retry at once; the next one takes the normal backoff (5 s in the foreground, then it advances), without a
     * strike; gaps further apart than the window do not add up.
     */
    @Test
    fun theGapCapIsThreeWithinTenMinutesThenTheNormalBackoffWithoutAStrike() {
        val p = CrpRetryPolicy(Random(7))
        fun gap(at: Long) = p.decide(CrpCause.GAP, null, at, foreground = true)
        for (i in 0 until 3) assertEquals(CrpRetryPolicy.Decision.Retry(0), gap(i * 1_000L), "gap ${i + 1} retries at once")
        assertEquals(CrpRetryPolicy.Decision.Retry(5_000), gap(3_000), "the 4th takes the backoff")
        assertEquals(CrpRetryPolicy.Decision.Retry(10_000), gap(4_000), "and the backoff advances")
        assertEquals(0, p.strikes(5_000), "a gap is no strike")
        // after the window the old gaps are forgotten
        assertEquals(CrpRetryPolicy.Decision.Retry(0), CrpRetryPolicy(Random(7)).let { q ->
            q.decide(CrpCause.GAP, null, 0, true); q.decide(CrpCause.GAP, null, 1_000, true); q.decide(CrpCause.GAP, null, 2_000, true)
            q.decide(CrpCause.GAP, null, 700_000, true)
        })
    }

    // ---- handshake ----

    @Test
    fun handshakeVector02HelloFieldsNothingBeforeWelcomeThenUp() = runTest {
        val h = newConn()
        h.conn.start()
        val c = h.fake.next()
        val hello = c.expect(CrpType.HELLO)
        val sha = MessageDigest.getInstance("SHA-256").digest(serverId.toByteArray()).joinToString("") { "%02x".format(it) }
        assertEquals("[1]", hello["proto"].toString())
        assertEquals("android-706cbd7b", hello.str("dev"))
        assertEquals(sha.take(16), hello.str("link"))
        assertEquals(CrpIds.link(serverId), hello.str("link"))
        assertEquals(1L, hello.int("att"))
        assertEquals("5f1c0e9a7b3d2c41", hello.str("ie"))
        assertEquals("1.0.600", hello.str("app"))
        assertEquals(listOf("rpc.exec"), hello["feats"]!!.jsonArray.map { it.jsonPrimitive.content }, "B2a offers only rpc.exec (D3)")
        assertEquals(1L shl 20, hello.int("maxFrame"))
        assertEquals(true, hello.bool("fg"))
        assertEquals(15_000L, hello.int("pingMs"))
        assertIs<CrpState.Connecting>(h.conn.state.value)
        advanceTimeBy(4_900); runCurrent()
        c.nothingMoreSent() // no pipelining before WELCOME
        c.replayS2c(v("02")) // WELCOME, SNAP, 3 EV: the client subscribed nothing in B2a and ignores them
        runCurrent()
        val up = assertIs<CrpState.Up>(h.conn.state.value)
        assertEquals(1, up.proto)
        assertEquals(listOf("rpc.exec"), up.feats)
        assertEquals(1 shl 20, up.maxFrame)
        assertEquals(3167208L, up.host.tmuxPid)
        assertEquals("c-0001", up.conn)
        advanceTimeBy(10_000); runCurrent()
        c.nothingMoreSent() // no SUB in B2a, no PING while data arrived 10 s ago
        assertNotNull(h.conn.link())
        assertTrue(logs.any { it == "CRP $serverId up ms=4900 att=1 proto=1 feats=rpc.exec conn=c-0001 srv=crd 0.1.0" }, "$logs")
    }

    @Test
    fun attIsDurablyStoredBeforeEveryHelloAndGrowsAcrossRestarts() = runTest {
        val fake = FakeCrd()
        val store = object : com.clauderemote.session.service.crp.conn.CrpAttemptStore {
            var att = 0L
            val trace = ArrayList<String>()
            override suspend fun nextAttempt(serverId: String): Long {
                att++
                trace += "store $att hellos=${fake.all.sumOf { c -> c.sent.count { it.type == CrpType.HELLO } }}"
                return att
            }
            override suspend fun inputEpoch(serverId: String) = "5f1c0e9a7b3d2c41"
        }
        val h1 = CrpConnection(serverId, fake, store, "d", "a", backgroundScope, StandardTestDispatcher(testScheduler),
            { testScheduler.currentTime }, Random(1), { }, policy = CrpRetryPolicy(Random(1)))
        h1.start()
        val c1 = fake.next()
        assertEquals(1L, c1.expect(CrpType.HELLO).int("att"))
        c1.raw(Crp.MAGIC); c1.frame(CrpType.BYE, bye("E_DAEMON_DOWN")); runCurrent()
        advanceTimeBy(6_000); runCurrent()
        val c2 = fake.next()
        assertEquals(2L, c2.expect(CrpType.HELLO).int("att"))
        assertEquals(listOf("store 1 hellos=0", "store 2 hellos=1"), store.trace)
        h1.stop()
        // a new instance (app restart) with the same store: its att is above every att ever sent
        val h2 = CrpConnection(serverId, fake, store, "d", "a", backgroundScope, StandardTestDispatcher(testScheduler),
            { testScheduler.currentTime }, Random(1), { }, policy = CrpRetryPolicy(Random(1)))
        h2.start()
        val c3 = fake.next()
        assertTrue(c3.expect(CrpType.HELLO).int("att")!! > 2)
    }

    @Test
    fun noWelcomeWithin5sIsTimeoutThenBackoff() = runTest {
        val h = newConn()
        h.conn.start()
        h.fake.next().expect(CrpType.HELLO)
        advanceTimeBy(4_999); runCurrent()
        assertIs<CrpState.Connecting>(h.conn.state.value)
        advanceTimeBy(2); runCurrent()
        assertEquals(CrpState.Down(CrpCause.TIMEOUT, 5_000), h.conn.state.value)
        advanceTimeBy(5_001); runCurrent()
        h.fake.next(1).expect(CrpType.HELLO)
    }

    @Test
    fun vector03VersionParksUntilTheNextBootstrap() = runTest {
        val h = newConn()
        h.conn.start()
        val c = h.fake.next()
        c.expect(CrpType.HELLO)
        c.replayS2c(v("03"))
        runCurrent()
        assertEquals(CrpState.Down(CrpCause.VERSION, null), h.conn.state.value) // expect.client = fallback-stage-a
        advanceTimeBy(3_600_000); runCurrent()
        assertEquals(1, h.fake.all.size)
        h.conn.retryNow(); runCurrent()
        h.fake.next(1).expect(CrpType.HELLO)
    }

    @Test
    fun vector04OnlyNegotiatedFeaturesAreUsable() = runTest {
        val h = newConn()
        h.conn.start()
        val c = h.fake.next()
        c.expect(CrpType.HELLO)
        c.replayS2c(v("04"))
        runCurrent()
        assertEquals(listOf("rpc.exec"), assertIs<CrpState.Up>(h.conn.state.value).feats)
        // a WELCOME without rpc.exec: Up, but the feature is absent (CrpRemoteExec then answers NOT_UP)
        val h2 = newConn(id = "srv-2")
        h2.conn.start()
        val c2 = h2.fake.next()
        c2.expect(CrpType.HELLO)
        val w = CrpGolden.frames(v("04")).first { it.typeName == "WELCOME" }.header.toMutableMap()
        w["feats"] = JsonArray(listOf(JsonPrimitive("ev"), JsonPrimitive("tx")))
        c2.raw(Crp.MAGIC); c2.frame(CrpType.WELCOME, kotlinx.serialization.json.JsonObject(w)); runCurrent()
        assertEquals(emptyList(), assertIs<CrpState.Up>(h2.conn.state.value).feats)
    }

    @Test
    fun vector01UpBehindLoginNoise() = runTest {
        val h = newConn()
        h.conn.start()
        val c = h.fake.next()
        c.expect(CrpType.HELLO)
        c.replayS2c(v("01"))
        runCurrent()
        assertIs<CrpState.Up>(h.conn.state.value)
    }

    @Test
    fun welcomeWithNullTmuxPidIsAccepted() = runTest {
        val h = newConn()
        h.conn.start()
        val c = h.fake.next()
        c.expect(CrpType.HELLO)
        val w = CrpGolden.frames(v("02")).first { it.typeName == "WELCOME" }.header.toMutableMap()
        w["host"] = buildJsonObject { put("id", "x"); put("boot", "b"); put("tmuxPid", kotlinx.serialization.json.JsonNull) }
        w["srv"] = JsonPrimitive("crd\u0007 " + "v".repeat(100) + " ")
        c.raw(Crp.MAGIC); c.frame(CrpType.WELCOME, kotlinx.serialization.json.JsonObject(w)); runCurrent()
        assertNull(assertIs<CrpState.Up>(h.conn.state.value).host.tmuxPid) // erratum E2
        val line = logs.single { " up " in it }
        val srv = line.substringAfter("srv=")
        assertEquals(64, srv.length, line) // erratum E3: logged cut to 64, no control characters
        assertFalse(srv.any { it.isISOControl() || it == ' ' })
    }

    @Test
    fun aSmallerNegotiatedMaxFrameAppliesFromTheNextByte() = runTest {
        val h = newConn()
        h.conn.start()
        val c = h.fake.next()
        c.expect(CrpType.HELLO)
        val w = CrpGolden.frames(v("25")).first { it.typeName == "WELCOME" }
        assertEquals(65_536L, w.header["maxFrame"].toString().toLong())
        val big = com.clauderemote.session.service.crp.codec.CrpCodec.encode(
            CrpType.RPCPART, buildJsonObject { put("id", 1); put("part", 0) }, ByteArray(65_600),
        )
        c.raw(Crp.MAGIC + CrpGolden.hex(w.hex) + big) // WELCOME and an oversize frame in ONE read
        runCurrent()
        assertEquals(CrpCause.PROTO, down(h).cause)
        assertEquals("E_FRAME", c.expect(CrpType.BYE, 1).str("code"))
        // RK-08: detected by the client itself, so `code=`; `bye=` is only for a BYE the daemon sent
        assertTrue(logs.any { it == "CRP $serverId fallback cause=proto code=E_FRAME" }, "$logs")
        assertTrue(logs.none { "bye=E_FRAME" in it }, "$logs")
    }

    /** RT-06, RK-09, RA-7: a WELCOME the client refuses (maxFrame below the minimum, unknown proto) gets `BYE{E_PROTO}`. */
    @Test
    fun aRefusedWelcomeIsProtoWithByeEproto() = runTest {
        val policy = CrpRetryPolicy(Random(7))
        val h = newConn(policy = policy)
        h.conn.start()
        val c = h.fake.next()
        c.expect(CrpType.HELLO)
        val w = CrpGolden.frames(v("02")).first { it.typeName == "WELCOME" }.header.toMutableMap()
        w["maxFrame"] = JsonPrimitive(Crp.MIN_MAX_FRAME - 1)
        c.raw(Crp.MAGIC); c.frame(CrpType.WELCOME, kotlinx.serialization.json.JsonObject(w)); runCurrent()
        assertEquals("E_PROTO", c.expect(CrpType.BYE, 1).str("code"))
        assertEquals(CrpCause.PROTO, down(h).cause)
        assertNull(h.conn.link())
        assertEquals(1, policy.strikes(testScheduler.currentTime))
        assertTrue(logs.any { it == "CRP $serverId fallback cause=proto code=E_PROTO" }, "$logs")
        assertTrue(logs.none { " up " in it }, "$logs")
        // the minimum itself is fine
        advanceTimeBy(down(h).retryInMs!! + 1); runCurrent()
        val c2 = h.fake.next(1)
        c2.expect(CrpType.HELLO)
        w["maxFrame"] = JsonPrimitive(Crp.MIN_MAX_FRAME)
        c2.raw(Crp.MAGIC); c2.frame(CrpType.WELCOME, kotlinx.serialization.json.JsonObject(w)); runCurrent()
        assertEquals(Crp.MIN_MAX_FRAME, assertIs<CrpState.Up>(h.conn.state.value).maxFrame)
        // a proto the client did not offer
        c2.eof(0); runCurrent()
        advanceTimeBy(down(h).retryInMs!! + 1); runCurrent()
        val c3 = h.fake.next(1)
        c3.expect(CrpType.HELLO)
        w["maxFrame"] = JsonPrimitive(Crp.DEFAULT_MAX_FRAME); w["proto"] = JsonPrimitive(2)
        c3.raw(Crp.MAGIC); c3.frame(CrpType.WELCOME, kotlinx.serialization.json.JsonObject(w)); runCurrent()
        assertEquals("E_PROTO", c3.expect(CrpType.BYE, 1).str("code"))
        assertEquals(CrpCause.PROTO, down(h).cause)
    }

    // ---- absent / daemon-down / eof ----

    @Test
    fun exit127OrNoMagicIsAbsentAndParks() = runTest {
        val h = newConn()
        h.conn.start()
        val c = h.fake.next()
        c.expect(CrpType.HELLO)
        c.raw("bash: crd: command not found\n".toByteArray())
        c.eof(127); runCurrent()
        assertEquals(CrpState.Down(CrpCause.ABSENT, null), h.conn.state.value)
        h.conn.retryNow(); runCurrent()
        val c2 = h.fake.next(1)
        c2.expect(CrpType.HELLO)
        c2.raw(ByteArray(Crp.JUNK_LIMIT + Crp.MAGIC.size) { 'x'.code.toByte() }); runCurrent()
        assertEquals(CrpState.Down(CrpCause.ABSENT, null), h.conn.state.value)
    }

    /** dodatek 2 P6 (RK-06, RA-6): a stream that ends before the magic with an exit other than 127 is eof, not absent. */
    @Test
    fun eofBeforeTheMagicWithAnotherExitIsEofBackoffNoStrike() = runTest {
        val policy = CrpRetryPolicy(Random(7))
        val h = newConn(policy = policy)
        h.conn.start()
        val c1 = h.fake.next()
        c1.expect(CrpType.HELLO)
        c1.eof(null); runCurrent() // the channel died before its first byte, jsch has no exit status yet
        assertEquals(CrpState.Down(CrpCause.EOF, 5_000), h.conn.state.value)
        advanceTimeBy(5_001); runCurrent()
        val c2 = h.fake.next(1)
        c2.expect(CrpType.HELLO)
        c2.raw("Last login: today\n".toByteArray())
        c2.eof(0); runCurrent() // login noise, then the shell ended with 0: no proof that crd is missing
        assertEquals(CrpState.Down(CrpCause.EOF, 10_000), h.conn.state.value)
        assertEquals(0, policy.strikes(testScheduler.currentTime))
        assertEquals(0, h.trouble[0])
    }

    /** RT-05: exit 127 counts only before the daemon spoke — after the magic it is an ordinary eof. */
    @Test
    fun exit127AfterTheMagicIsEof() = runTest {
        val h = newConn()
        val c = up(h)
        c.eof(127); runCurrent()
        assertEquals(CrpState.Down(CrpCause.EOF, 5_000), h.conn.state.value)
    }

    @Test
    fun daemonDownBackoffNoStrike() = runTest {
        val h = newConn()
        h.conn.start()
        val c = h.fake.next()
        c.expect(CrpType.HELLO)
        c.raw(Crp.MAGIC); c.frame(CrpType.BYE, bye("E_DAEMON_DOWN")); runCurrent()
        assertEquals(CrpState.Down(CrpCause.DAEMON_DOWN, 5_000), h.conn.state.value)
    }

    @Test
    fun eofAfterUpIsEofBackoffNoStrikeAndNoTrouble() = runTest {
        val h = newConn()
        val c = up(h)
        c.eof(0); runCurrent()
        assertEquals(CrpState.Down(CrpCause.EOF, 5_000), h.conn.state.value)
        assertTrue(logs.any { it == "CRP $serverId down cause=eof after_ms=0" }, "$logs")
        assertEquals(0, h.trouble[0])
        assertNull(h.conn.link())
        // more EOFs within 10 min never switch CRP off (KH-1: no strike)
        repeat(3) {
            advanceTimeBy(down(h).retryInMs!! + 1); runCurrent()
            val n = h.fake.next(1); n.expect(CrpType.HELLO); n.welcome(); runCurrent(); n.eof(0); runCurrent()
            assertEquals(CrpCause.EOF, down(h).cause)
        }
        assertEquals(4, h.fake.all.size)
    }

    @Test
    fun noChannelIsBackoff() = runTest {
        val h = newConn()
        h.fake.failOpens = 1
        h.conn.start(); runCurrent()
        assertEquals(CrpState.Down(CrpCause.NO_CHANNEL, 5_000), h.conn.state.value)
        advanceTimeBy(5_001); runCurrent()
        h.fake.next(1).expect(CrpType.HELLO)
    }

    @Test
    fun unknownByeCodeEndsLikeEof() = runTest {
        val h = newConn()
        val c = up(h)
        c.frame(CrpType.BYE, bye("E_SOMETHING_NEW")); runCurrent()
        assertEquals(CrpCause.EOF, down(h).cause)
        assertTrue(logs.any { "fallback cause=eof bye=E_SOMETHING_NEW" in it }, "$logs")
    }

    // ---- liveness ----

    @Test
    fun pingOnlyAfterPingMsOfSilenceThenHungAfterTwicePlus5s() = runTest {
        val h = newConn()
        val c = up(h)
        advanceTimeBy(14_000); runCurrent()
        c.nothingMoreSent()
        advanceTimeBy(1_500); runCurrent()
        val ping = c.expect(CrpType.PING, 1)
        assertNotNull(ping.int("t"))
        advanceTimeBy(13_000); runCurrent()
        c.nothingMoreSent() // one PING per pingMs
        advanceTimeBy(5_000); runCurrent() // 33.5 s
        c.expect(CrpType.PING, 1)
        assertIs<CrpState.Up>(h.conn.state.value)
        advanceTimeBy(5_000); runCurrent() // 38.5 s > 35 s: dead
        assertEquals(CrpCause.HUNG, down(h).cause)
        assertEquals(1, h.trouble[0]) // noteChannelTrouble
        assertEquals(0, h.trouble[1], "silence is no write-stall: the transport is not closed for it (E3)")
        assertTrue(c.closedByClient)
    }

    // ---- B2a E1d: other channels of the transport are busy ----

    /** E1d: while the transport is busy (an upload on its other channels) silence is no verdict, PINGs still go out. */
    @Test
    fun aBusyTransportIsNoHungAndTheDeadLimitRunsFromTheBusyEnd() = runTest {
        var busy = true
        val h = newConn(busy = { busy })
        val c = up(h)
        advanceTimeBy(200_000); runCurrent()
        assertIs<CrpState.Up>(h.conn.state.value, "200 s of silence while busy: no hung")
        assertTrue(synchronized(c.sent) { c.sent.count { it.type == CrpType.PING } } >= 1, "PINGs went on while busy")
        busy = false
        advanceTimeBy(30_000); runCurrent()   // 230 s: 30 s after the busy end
        assertIs<CrpState.Up>(h.conn.state.value, "the dead limit counts from the busy end, not from the last frame")
        advanceTimeBy(11_000); runCurrent()   // 241 s: past 35 s + one tick
        assertEquals(CrpCause.HUNG, down(h).cause, "a daemon dead behind the upload is found 35 s after it ended")
        assertEquals(0, h.trouble[1])
    }

    /**
     * RT-4 (E1d, M13): a write stuck while the transport was busy counts as a stall only from the busy end — the stall that
     * piled up behind the upload is no verdict (`min(writer stall, now − busy end)`); 2 × ping after the end it is.
     */
    @Test
    fun aStallThatBeganWhileBusyCountsOnlyFromTheBusyEnd() = runTest {
        var busy = true
        val h = newConn(busy = { busy })
        val c = up(h)
        c.hangWrites = true
        c.frame(CrpType.PING, buildJsonObject { put("t", 1) }); runCurrent() // our PONG hangs behind the upload
        repeat(8) { advanceTimeBy(9_000); c.frame(CrpType.PONG, buildJsonObject { put("t", 2) }); runCurrent() }
        assertIs<CrpState.Up>(h.conn.state.value, "72 s stalled while busy: no verdict")
        busy = false
        val end = testScheduler.currentTime
        repeat(2) { advanceTimeBy(9_000); c.frame(CrpType.PONG, buildJsonObject { put("t", 3) }); runCurrent() }
        assertIs<CrpState.Up>(h.conn.state.value, "18 s after the busy end: the 72 s before it do not count")
        var downAt = -1L
        repeat(4) {
            if (downAt < 0) {
                advanceTimeBy(9_000); c.frame(CrpType.PONG, buildJsonObject { put("t", 4) }); runCurrent()
                if (h.conn.state.value is CrpState.Down) downAt = testScheduler.currentTime
            }
        }
        assertEquals(CrpCause.HUNG, down(h).cause, "then a write-stall")
        assertTrue(downAt - end in 27_000..45_000, "2 × ping after the busy end (+ a tick): ${downAt - end} ms")
        assertEquals(1, h.trouble[1])
    }

    /**
     * Dodatek B2a-2 P6 (RK-10): a write that stalls waiting for the channel's window (the shim does not read) is the CRP
     * channel's trouble — `hung` with `window-stall` and a strike, but the transport stays (no closeStuck).
     */
    @Test
    fun aStallInTheWindowClosesOnlyTheChannel() = runTest {
        val fake = FakeCrd()
        val windowWait = CrpTransport {
            val p = fake.open()
            object : CrpPipe by p { override fun stuckInTransportMs(): Long = 0 }
        }
        val policy = CrpRetryPolicy(Random(7))
        val h = newConn(fake = fake, transport = windowWait, policy = policy)
        val c = up(h)
        c.hangWrites = true
        c.frame(CrpType.PING, buildJsonObject { put("t", 1) }); runCurrent()
        repeat(3) { advanceTimeBy(9_000); c.frame(CrpType.PONG, buildJsonObject { put("t", 2) }); runCurrent() }
        advanceTimeBy(6_000); runCurrent()
        assertEquals(CrpCause.HUNG, down(h).cause)
        assertEquals(1, h.trouble[0])
        assertEquals(0, h.trouble[1], "a window stall never closes the transport")
        assertTrue(logs.any { it == "CRP $serverId fallback cause=hung code=window-stall" }, "$logs")
        assertEquals(1, policy.strikes(testScheduler.currentTime), "a strike all the same")
        assertTrue(c.closedByClient, "the CRP channel is closed")
    }

    /**
     * Dodatek B2a-3 Q2 (VA-2 a): 29 s waiting for the window and then 1 s inside the transport's write — the stall limit is
     * reached, but only 1 s of it was the transport's: `window-stall`, the transport stays.
     */
    @Test
    fun aLongWindowWaitThenAShortTransportWriteIsAWindowStall() = runTest {
        val fake = FakeCrd()
        val mixed = CrpTransport {
            val p = fake.open()
            object : CrpPipe by p { override fun stuckInTransportMs(): Long = 1_000 }
        }
        val h = newConn(fake = fake, transport = mixed)
        val c = up(h)
        c.hangWrites = true
        c.frame(CrpType.PING, buildJsonObject { put("t", 1) }); runCurrent()
        repeat(3) { advanceTimeBy(9_000); c.frame(CrpType.PONG, buildJsonObject { put("t", 2) }); runCurrent() }
        advanceTimeBy(6_000); runCurrent()
        assertEquals(CrpCause.HUNG, down(h).cause)
        assertEquals(0, h.trouble[1], "1 s in the transport is no write-stall")
        assertTrue(logs.any { it == "CRP $serverId fallback cause=hung code=window-stall" }, "$logs")
    }

    /** Q2: the whole stall limit inside the transport's write with the window open is a write-stall (E3 closeStuck). */
    @Test
    fun theWholeStallInTheTransportIsAWriteStall() = runTest {
        val fake = FakeCrd()
        val inTransport = CrpTransport {
            val p = fake.open()
            object : CrpPipe by p { override fun stuckInTransportMs(): Long = 31_000 }
        }
        val h = newConn(fake = fake, transport = inTransport)
        val c = up(h)
        c.hangWrites = true
        c.frame(CrpType.PING, buildJsonObject { put("t", 1) }); runCurrent()
        repeat(3) { advanceTimeBy(9_000); c.frame(CrpType.PONG, buildJsonObject { put("t", 2) }); runCurrent() }
        advanceTimeBy(6_000); runCurrent()
        assertEquals(CrpCause.HUNG, down(h).cause)
        assertEquals(1, h.trouble[1], "the transport is closed")
        assertTrue(logs.any { it == "CRP $serverId fallback cause=hung code=write-stall" }, "$logs")
    }

    /** E1d: busy is believed at most 300 s; then the ordinary check applies again. */
    @Test
    fun aTransportBusyForeverIsCheckedNormallyAfter300s() = runTest {
        val h = newConn(busy = { true })
        up(h)
        advanceTimeBy(295_000); runCurrent()
        assertIs<CrpState.Up>(h.conn.state.value)
        advanceTimeBy(11_000); runCurrent()   // 306 s
        assertEquals(CrpCause.HUNG, down(h).cause, "300 s of busy without a frame: hung")
    }

    @Test
    fun noPingWhileFramesArrive() = runTest {
        val h = newConn()
        val c = up(h)
        repeat(12) {
            advanceTimeBy(10_000)
            c.frame(CrpType.PONG, buildJsonObject { put("t", 1) })
            runCurrent()
        }
        c.nothingMoreSent()
        assertIs<CrpState.Up>(h.conn.state.value)
    }

    @Test
    fun aPingFromTheDaemonIsAnswered() = runTest {
        val h = newConn()
        val c = up(h)
        c.frame(CrpType.PING, buildJsonObject { put("t", -42) }); runCurrent()
        assertEquals(-42L, c.expect(CrpType.PONG, 1).int("t"))
    }

    @Test
    fun frozenProcessIsEofNotHung() = runTest {
        val h = newConn()
        up(h)
        advanceTimeBy(5_000); runCurrent()
        skew = 300_000 // the process slept (Doze): the local timer did not tick for 5 minutes
        advanceTimeBy(5_000); runCurrent()
        assertEquals(CrpCause.EOF, down(h).cause)
        assertEquals(0, h.trouble[0])
    }

    /**
     * dodatek 6 P21 (Y-02): the frozen factor — a process is frozen when its liveness tick came more than twice its period
     * after the one before (`now − lastTick > 2 × period`). A dead daemon (PINGs unanswered), in both states; the second
     * tick comes `gap` after the first on the connection's clock. 1.5× and exactly 2× the period is a late timer, no
     * freeze: the check goes on and the silence ends the attempt `hung` (a strike) at the first tick at or past
     * `2 × pingMs + 5 s`. 3× and 2× + 1 ms is a freeze: the same tick ends it `eof`, no strike (the flag stays until a frame).
     */
    @Test
    fun aTickMoreThanTwiceItsPeriodLateIsAFreezeALessLateOneIsNot() = runTest {
        for (fg in listOf(true, false)) {
            val pingMs = if (fg) CrpConnection.PING_FG_MS else CrpConnection.PING_BG_MS
            val period = (pingMs / 3).coerceIn(1_000, 40_000) // the liveness tick (CrpConnection.tickMs)
            val dead = 2 * pingMs + CrpConnection.DEAD_EXTRA_MS
            for ((gap, frozen) in listOf(period * 3 / 2 to false, 2 * period to false, 3 * period to true, 2 * period + 1 to true)) {
                val what = "fg=$fg gap=$gap (period $period)"
                skew = 0
                val h = newConn(fg = fg)
                up(h)
                val upAt = testScheduler.currentTime // the ticker runs from here
                var downAt = -1L
                var downed: CrpState? = null // the attempt may already be retrying when the test looks
                backgroundScope.launch { downed = h.conn.state.first { it is CrpState.Down }; downAt = testScheduler.currentTime }
                advanceTimeBy(period + period / 2); runCurrent() // the first tick came on time
                skew = gap - period // the clock jumps: the second tick is `gap` after the first
                val k = (2..100).first { it * period + skew >= dead } // the first tick whose silence reaches the dead limit
                advanceTimeBy(upAt + k * period - 1 - testScheduler.currentTime); runCurrent()
                assertIs<CrpState.Up>(h.conn.state.value, "$what: down before tick $k")
                advanceTimeBy(1); runCurrent()
                val cause = assertIs<CrpState.Down>(downed, "$what: never down").cause
                assertEquals(if (frozen) CrpCause.EOF else CrpCause.HUNG, cause, what)
                assertEquals(upAt + k * period, downAt, "$what: down at tick $k")
                assertEquals(if (frozen) 0 else 1, h.trouble[0], "$what: strikes")
                h.conn.stop()
            }
        }
    }

    /**
     * dodatek 5 P18 (a), B1b 13:53Z: vector 43's `clientDeadAfterMs` follows the `pingMs` of the vector's STATE
     * (2 × pingMs + 5 s); it is no client constant. The client cannot be set to the vector's interval (it declares 15 s in
     * the foreground and its own background choice, KH-14), so the rule read from the vector is applied to the interval
     * the client declared in its HELLO: `hung` at `clientDeadAfterMs + 2 × (declared − vector pingMs)` after the last
     * received frame (the vector's PONG), never earlier, at the latest one liveness tick later (exactly: at the first tick
     * at or after the limit) — in both states.
     */
    @Test
    fun vector43DeadLimitFollowsTheDeclaredPingMsFromTheLastReceivedFrame() = runTest {
        val v43 = v("43")
        val state = CrpGolden.frames(v43).single { it.dir == "c2s" && it.typeName == "STATE" }
        val vecPing = state.header["pingMs"]!!.jsonPrimitive.long
        val vecDead = CrpGolden.expect(v43)["clientDeadAfterMs"]!!.jsonPrimitive.long
        assertEquals(vecDead, 2 * vecPing + CrpConnection.DEAD_EXTRA_MS, "vector 43: clientDeadAfterMs = 2 × pingMs + 5 s")
        for (fg in listOf(true, false)) {
            val h = newConn(fg = fg)
            h.conn.start()
            val c = h.fake.next()
            val declared = c.expect(CrpType.HELLO).int("pingMs")!!
            c.welcome(); runCurrent()
            assertIs<CrpState.Up>(h.conn.state.value)
            val upAt = testScheduler.currentTime // the liveness ticks run from here
            var downAt = -1L
            var downed: CrpState? = null // the attempt may already be retrying when the test looks
            backgroundScope.launch { downed = h.conn.state.first { it is CrpState.Down }; downAt = testScheduler.currentTime }
            val limit = vecDead + 2 * (declared - vecPing)
            val tick = (declared / 3).coerceIn(1_000, 40_000) // the liveness tick (CrpConnection.tickMs)
            advanceTimeBy(tick) // the limit counts from the PONG, not from WELCOME
            c.replayFrames(v43, types = setOf("PONG")); runCurrent()
            val lastRx = testScheduler.currentTime
            advanceTimeBy(limit - 1); runCurrent()
            assertIs<CrpState.Up>(h.conn.state.value, "fg=$fg: dead before $limit ms after the last received frame")
            c.expect(CrpType.PING, 1) // the vector's PING: the client asked after pingMs of silence
            advanceTimeBy(tick + 1); runCurrent()
            assertEquals(CrpCause.HUNG, assertIs<CrpState.Down>(downed, "fg=$fg: never down").cause, "fg=$fg")
            val after = downAt - lastRx
            assertTrue(after in limit..limit + tick, "fg=$fg: hung $after ms after the last received frame, limit $limit")
            val dueTick = upAt + (lastRx + limit - upAt + tick - 1) / tick * tick
            assertEquals(dueTick, downAt, "fg=$fg: hung at the first tick at or after the limit")
            h.conn.stop()
        }
    }

    /**
     * dodatek 5 P18 (b), KH-14: the background interval is the client's choice (B0 revision 2; the daemon takes any
     * pingMs ≤ 300 s, B1b 13:53Z). Vector 43 shows 60 s and is not the source of these numbers: the client declares 120 s
     * and is `hung` exactly 245 s (2 × 120 + 5 s) after the last received frame (the PONG lands so that the limit falls on
     * a 40 s tick).
     */
    @Test
    fun kh14BackgroundSendsStateAndPings120sDeadAfter245s() = runTest {
        val h = newConn()
        val c = up(h)
        h.conn.setForeground(false); runCurrent()
        val st = c.expect(CrpType.STATE, 1)
        assertEquals(false, st.bool("fg"))
        assertEquals(120_000L, st.int("pingMs")) // KH-14, the client's own choice
        advanceTimeBy(119_999); runCurrent()
        c.nothingMoreSent()
        advanceTimeBy(1); runCurrent() // 120 s of silence: the tick at 120 s asks
        val ping = c.expect(CrpType.PING, 1)
        advanceTimeBy(35_000)
        c.frame(CrpType.PONG, buildJsonObject { put("t", ping.int("t")!!) }); runCurrent() // 155 s: 155 + 245 = 400 s, a tick
        val lastRx = testScheduler.currentTime
        advanceTimeBy(244_999); runCurrent()
        assertIs<CrpState.Up>(h.conn.state.value)
        advanceTimeBy(1); runCurrent()
        assertEquals(CrpCause.HUNG, down(h).cause)
        assertEquals(245_000L, testScheduler.currentTime - lastRx)
        // a foreground change while down sends nothing; the next HELLO carries fg
        h.conn.setForeground(true)
        advanceTimeBy(10_000); runCurrent()
        val hello = h.fake.next(1).expect(CrpType.HELLO)
        assertEquals(true, hello.bool("fg"))
        assertEquals(15_000L, hello.int("pingMs"))
    }

    /**
     * dodatek 2 P1 (RK-01 BLOKER): back in the foreground after a legitimate background silence (no PING before 120 s)
     * the client asks at once; a PONG within 5 s keeps the connection up — no strike, no channel trouble.
     */
    @Test
    fun backInTheForegroundAfterBackgroundSilencePingsAtOnceAndAPongKeepsItUp() = runTest {
        val policy = CrpRetryPolicy(Random(7))
        val h = newConn(fg = false, policy = policy)
        val c = up(h)
        advanceTimeBy(100_000); runCurrent()
        c.nothingMoreSent() // 100 s of silence is normal in the background
        h.conn.setForeground(true); runCurrent()
        val st = c.expect(CrpType.STATE, 1)
        assertEquals(true, st.bool("fg"))
        assertEquals(15_000L, st.int("pingMs"))
        val ping = c.expect(CrpType.PING, 1) // at once, not at the next tick
        advanceTimeBy(3_000)
        c.frame(CrpType.PONG, buildJsonObject { put("t", ping.int("t")!!) }); runCurrent()
        advanceTimeBy(30_000); runCurrent() // 33 s after the switch, 30 s after the PONG
        assertIs<CrpState.Up>(h.conn.state.value)
        assertEquals(0, h.trouble[0])
        assertEquals(0, policy.strikes(testScheduler.currentTime))
        assertTrue(logs.none { "fallback" in it }, "$logs")
    }

    /** P1: without an answer the dead limit runs from the switch — `hung` exactly 2 × 15 + 5 s later, not earlier. */
    @Test
    fun backInTheForegroundWithoutAnAnswerIsHungExactly35sAfterTheSwitch() = runTest {
        val h = newConn(fg = false)
        val c = up(h)
        advanceTimeBy(100_000); runCurrent()
        h.conn.setForeground(true); runCurrent()
        c.expect(CrpType.STATE, 1)
        c.expect(CrpType.PING, 1)
        advanceTimeBy(14_999); runCurrent()
        c.nothingMoreSent() // the PING at the switch counts: the next one only pingMs later
        advanceTimeBy(1); runCurrent()
        c.expect(CrpType.PING, 1)
        advanceTimeBy(19_999); runCurrent()
        assertIs<CrpState.Up>(h.conn.state.value, "dead before 2 × 15 + 5 s after the switch")
        assertEquals(0, h.trouble[0])
        advanceTimeBy(1); runCurrent()
        assertEquals(CrpCause.HUNG, down(h).cause)
        assertEquals(1, h.trouble[0])
    }

    /**
     * P1: the liveness tick restarts at the switch with the foreground period. Switched 92 s into the background, the
     * running 40 s background tick would come at 120 s and its 5 s successors at 125, 130 s — `hung` 3 s late. With the
     * restart it is exactly 35 s after the switch here too.
     */
    @Test
    fun backInTheForegroundTheTickFollowsTheSwitchNotTheBackgroundPhase() = runTest {
        val h = newConn(fg = false)
        val c = up(h)
        advanceTimeBy(92_000); runCurrent()
        h.conn.setForeground(true); runCurrent()
        c.expect(CrpType.STATE, 1)
        c.expect(CrpType.PING, 1)
        advanceTimeBy(34_999); runCurrent()
        assertIs<CrpState.Up>(h.conn.state.value)
        advanceTimeBy(1); runCurrent()
        assertEquals(CrpCause.HUNG, down(h).cause, "hung exactly 35 s after the switch, whatever the background tick's phase")
    }

    /**
     * dodatek 2 P2 (RK-02, RA-2 probe P3): a write stuck in the transport (here the PONG to the daemon's PING) does not
     * stop the liveness; while the daemon keeps talking the write side's stall alone is `hung` within 35 s, the pipe is
     * closed (which releases the write) and the next attempt starts.
     */
    @Test
    fun aWriteStuckInTheTransportIsHungWithin35sEvenWhileTheDaemonTalks() = runTest {
        val policy = CrpRetryPolicy(Random(7))
        val h = newConn(policy = policy)
        val c = up(h)
        c.hangWrites = true
        c.frame(CrpType.PING, buildJsonObject { put("t", 1) }); runCurrent() // the PONG blocks
        repeat(3) { advanceTimeBy(9_000); c.frame(CrpType.PONG, buildJsonObject { put("t", 2) }); runCurrent() }
        advanceTimeBy(2_000); runCurrent() // 29 s
        assertIs<CrpState.Up>(h.conn.state.value)
        advanceTimeBy(4_000); runCurrent() // 33 s: the stall reached 2 × 15 s at the 30 s tick
        assertEquals(CrpCause.HUNG, down(h).cause)
        assertEquals(1, h.trouble[0])
        assertEquals(1, h.trouble[1], "a write-stall: the transport's generation is closed (E3 closeStuck)")
        assertTrue(c.closedByClient)
        assertTrue(logs.any { it == "CRP $serverId fallback cause=hung code=write-stall" }, "$logs")
        advanceTimeBy(down(h).retryInMs!! + 1); runCurrent()
        h.fake.next(1).expect(CrpType.HELLO) // the loop was not stuck behind the write
    }

    /** RK-07: a write that fails in the loop ends as eof WITH its up time (the down line, the backoff reset after ≥ 60 s). */
    @Test
    fun aFailedWriteAfterALongUpIsEofWithItsUpTime() = runTest {
        val h = newConn()
        h.conn.start()
        repeat(2) { i ->
            if (i > 0) { advanceTimeBy(down(h).retryInMs!! + 1); runCurrent() }
            val c = h.fake.next(1)
            c.expect(CrpType.HELLO)
            c.raw(Crp.MAGIC); c.frame(CrpType.BYE, bye("E_DAEMON_DOWN")); runCurrent()
        }
        assertEquals(10_000L, down(h).retryInMs) // the backoff stands at its second step
        advanceTimeBy(10_001); runCurrent()
        val c = h.fake.next(1)
        c.expect(CrpType.HELLO); c.welcome(); runCurrent()
        repeat(7) { advanceTimeBy(10_000); c.frame(CrpType.PONG, buildJsonObject { put("t", 1) }); runCurrent() }
        c.failWrites = true
        c.frame(CrpType.PING, buildJsonObject { put("t", 3) }); runCurrent() // the PONG write fails
        assertEquals(CrpState.Down(CrpCause.EOF, 5_000), h.conn.state.value) // reset after 70 s up
        assertTrue(logs.any { it == "CRP $serverId down cause=eof after_ms=70000" }, "$logs")
    }

    /** RK-12: format characters (bidi overrides and isolates) never reach the mirrored log through WELCOME.srv. */
    @Test
    fun srvDropsFormatCharacters() {
        assertEquals("crd 0.2.0x", CrpLog.srv("c\u202Ard\u202B \u202C0\u202D.\u202E2\u2066.\u2067\u20680\u2069x"))
        assertEquals("ab", CrpLog.srv("a\u2028\u2029\u0007b"))
    }

    @Test
    fun foregroundAgainSendsState() = runTest {
        val h = newConn(fg = false)
        h.conn.start()
        val c = h.fake.next()
        val hello = c.expect(CrpType.HELLO)
        assertEquals(120_000L, hello.int("pingMs"))
        h.conn.setForeground(true) // between HELLO and WELCOME: sent right after WELCOME
        c.welcome(); runCurrent()
        val st = c.expect(CrpType.STATE, 1)
        assertEquals(true, st.bool("fg"))
        assertEquals(15_000L, st.int("pingMs"))
    }

    // ---- strikes and causes ----

    @Test
    fun threeProtoStrikesIn10MinSwitchCrpOffUntilRestart() = runTest {
        val h = newConn()
        repeat(3) { i ->
            val c = if (i == 0) up(h) else {
                advanceTimeBy(down(h).retryInMs!! + 1); runCurrent()
                h.fake.next(1).also { it.expect(CrpType.HELLO); it.welcome(); runCurrent() }
            }
            c.raw(byteArrayOf(0, 0, 0, 4, 0x7E, 0, 0, 0)); runCurrent() // unknown core type
            assertEquals("E_PROTO", c.expect(CrpType.BYE, 1).str("code")) // §3.2: tell the daemon, then close
            if (i < 2) assertEquals(CrpCause.PROTO, down(h).cause)
        }
        assertEquals(CrpState.Off("strikes"), h.conn.state.value)
        advanceTimeBy(3_600_000); runCurrent()
        assertEquals(3, h.fake.all.size)
        h.conn.retryNow(); runCurrent()
        assertEquals(3, h.fake.all.size)
        assertTrue(logs.any { it == "CRP $serverId off cause=strikes" }, "$logs")
    }

    @Test
    fun vector45ByeEprotoIsAStrike() = runTest {
        val h = newConn()
        h.conn.start()
        val c = h.fake.next()
        c.expect(CrpType.HELLO)
        c.replayS2c(v("45")); runCurrent()
        assertEquals(CrpCause.PROTO, down(h).cause)
    }

    @Test
    fun busyWaitsRetryMsWithoutStrike() = runTest {
        val h = newConn()
        h.conn.start()
        repeat(4) { i ->
            if (i > 0) { advanceTimeBy(down(h).retryInMs!! + 1); runCurrent() }
            val c = h.fake.next(1)
            c.expect(CrpType.HELLO)
            c.raw(Crp.MAGIC); c.frame(CrpType.BYE, bye("E_BUSY", 2_000)); runCurrent()
            val d = down(h)
            assertEquals(CrpCause.BUSY, d.cause)
            assertTrue(d.retryInMs!! in 2_000..3_000, "retry ${d.retryInMs}")
        }
    }

    /** A new transport ends a backoff, but not the wait the daemon asked for. */
    @Test
    fun aNewTransportEndsABackoffButNotAWaitTheDaemonAskedFor() = runTest {
        val fake = FakeCrd()
        val h = newConn(fake, transport = object : CrpTransport by fake {
            override suspend fun awaitReplaced(awaitUp: suspend () -> Unit) {}   // another transport is always there
        })
        h.conn.start()
        val a = fake.next(1)
        a.expect(CrpType.HELLO)
        a.raw(Crp.MAGIC); a.frame(CrpType.BYE, bye("E_BUSY", 2_000)); runCurrent()
        val wait = down(h).retryInMs!!
        advanceTimeBy(wait - 1); runCurrent()
        assertEquals(1, fake.all.size, "an attempt before the time the daemon asked for")
        advanceTimeBy(2); runCurrent()
        val b = fake.next(1)
        b.expect(CrpType.HELLO); b.eof(); runCurrent()
        assertEquals(3, fake.all.size, "the new transport is tried without the backoff")
    }

    @Test
    fun vector44OffParksAndShutdownWaitsRetryMsOnceThenBackoff() = runTest {
        val h = newConn()
        val a = up(h)
        a.replayFrames(v("44"), "A", setOf("BYE")); runCurrent()
        assertEquals(CrpState.Down(CrpCause.OFF, null), h.conn.state.value)
        h.conn.retryNow(); runCurrent()
        val b = h.fake.next(1)
        b.expect(CrpType.HELLO); b.welcome(); runCurrent()
        b.replayFrames(v("44"), "B", setOf("INACK", "BYE")); runCurrent() // the INACK of B3 is tolerated
        val d1 = down(h)
        assertEquals(CrpCause.SHUTDOWN, d1.cause)
        assertTrue(d1.retryInMs!! in 3_000..4_500, "${d1.retryInMs}")
        advanceTimeBy(d1.retryInMs!! + 1); runCurrent()
        val b2 = h.fake.next(1)
        b2.expect(CrpType.HELLO); b2.welcome(); runCurrent()
        b2.frame(CrpType.BYE, bye("E_SHUTDOWN", 3_000)); runCurrent()
        assertEquals(CrpState.Down(CrpCause.SHUTDOWN, 5_000), h.conn.state.value) // second within 60 s: backoff (KH-4)
        // B1a's connection limit wording is a shutdown too (erratum E1)
        advanceTimeBy(5_001); runCurrent()
        val b3 = h.fake.next(1)
        b3.expect(CrpType.HELLO); b3.raw(Crp.MAGIC)
        b3.frame(CrpType.BYE, buildJsonObject { put("code", "E_SHUTDOWN"); put("retryMs", 1000); put("msg", "connection limit reached") }); runCurrent()
        assertEquals(CrpCause.SHUTDOWN, down(h).cause)
    }

    /** dodatek 2 P5 (RA-3, probe P1): a BYE's retryMs of 2^53 waits at most the 300 s cap. */
    @Test
    fun aHugeRetryMsWaitsAtMostTheCap() = runTest {
        val h = newConn()
        val c = up(h)
        c.frame(CrpType.BYE, bye("E_SHUTDOWN", 1L shl 53)); runCurrent()
        val d = down(h)
        assertEquals(CrpCause.SHUTDOWN, d.cause)
        assertTrue(d.retryInMs!! in 0..300_000, "${d.retryInMs}")
        advanceTimeBy(300_001); runCurrent()
        h.fake.next(1).expect(CrpType.HELLO)
    }

    @Test
    fun vector24SupersededOnTheCurrentConnectionQuiet60sTwiceOff() = runTest {
        val h = newConn()
        val a = up(h)
        a.replayFrames(v("24"), "A", setOf("PONG", "BYE")); runCurrent()
        assertEquals(CrpState.Down(CrpCause.SUPERSEDED, 60_000), h.conn.state.value)
        advanceTimeBy(59_000); runCurrent()
        assertEquals(1, h.fake.all.size)
        advanceTimeBy(1_001); runCurrent()
        val b = h.fake.next(1)
        b.expect(CrpType.HELLO); b.welcome(); runCurrent()
        b.frame(CrpType.BYE, bye("SUPERSEDED")); runCurrent()
        assertEquals(CrpState.Off("superseded"), h.conn.state.value) // KH-17
    }

    @Test
    fun vector24SupersededOnAReplacedConnectionIsIgnored() = runTest {
        val h = newConn()
        val a = up(h)
        a.leakAfterClose = true
        advanceTimeBy(37_000); runCurrent() // A half-open: hung (35 s), replaced
        assertEquals(CrpCause.HUNG, down(h).cause)
        advanceTimeBy(5_001); runCurrent()
        val b = h.fake.next(1)
        b.expect(CrpType.HELLO)
        b.replayS2c(v("24"), "B"); runCurrent()
        assertIs<CrpState.Up>(h.conn.state.value)
        a.replayFrames(v("24"), "A", setOf("BYE")); runCurrent() // arrives late on A
        assertIs<CrpState.Up>(h.conn.state.value)
        assertTrue(logs.none { "superseded" in it }, "$logs")
    }

    @Test
    fun vector32StaleIncrementsAttThenBackoff() = runTest {
        val h = newConn()
        h.conn.start()
        val c = h.fake.next()
        assertEquals(1L, c.expect(CrpType.HELLO).int("att"))
        c.raw(Crp.MAGIC); c.replayFrames(v("32"), "B", setOf("BYE")); runCurrent()
        assertEquals(CrpState.Down(CrpCause.STALE, 5_000), h.conn.state.value)
        assertEquals(2L, h.store.att[serverId]) // incremented and persisted at once (§1.4)
        advanceTimeBy(5_001); runCurrent()
        assertEquals(3L, h.fake.next(1).expect(CrpType.HELLO).int("att"))
    }

    @Test
    fun vector31TwoServerIdsOfOneHostHoldTwoConnections() = runTest {
        val fake = FakeCrd()
        val store = FakeAttemptStore { if (it == "lan") "5f1c0e9a7b3d2c41" else "9d0c7e3b2a1f4856" }
        val a = newConn(fake, store, "lan")
        val b = newConn(fake, store, "cf")
        a.conn.start()
        val ca = fake.next()
        val ha = ca.expect(CrpType.HELLO)
        ca.replayS2c(v("31"), "A")
        b.conn.start()
        val cb = fake.next()
        val hb = cb.expect(CrpType.HELLO)
        cb.replayS2c(v("31"), "B")
        runCurrent()
        assertIs<CrpState.Up>(a.conn.state.value)
        assertIs<CrpState.Up>(b.conn.state.value)
        assertTrue(ha.str("link") != hb.str("link"))
        assertTrue(ha.str("ie") != hb.str("ie"))
        assertEquals(1L, ha.int("att"))
        assertEquals(1L, hb.int("att"))
    }

    @Test
    fun errIsNonFatalAndLoggedWithoutContent() = runTest {
        val h = newConn()
        val c = up(h)
        c.frame(CrpType.ERR, buildJsonObject { put("code", "E_BUSY"); put("re", "SUB"); put("msg", "secret text") }); runCurrent()
        c.frame(CrpType.ERR, buildJsonObject { put("code", "E_BUSY"); put("re", "SUB") }); runCurrent()
        assertIs<CrpState.Up>(h.conn.state.value)
        assertEquals(1, logs.count { it == "CRP $serverId err code=E_BUSY re=SUB" }, "$logs")
        assertTrue(logs.none { "secret" in it })
    }

    @Test
    fun foregroundBackoffStepsAndTheReconnectCap() = runTest {
        val h = newConn()
        h.conn.start()
        val seen = ArrayList<Long>()
        repeat(6) {
            val c = h.fake.next(1)
            c.expect(CrpType.HELLO)
            c.raw(Crp.MAGIC); c.frame(CrpType.BYE, bye("E_DAEMON_DOWN")); runCurrent()
            val d = down(h)
            seen += d.retryInMs!!
            advanceTimeBy(d.retryInMs!! + 1); runCurrent()
        }
        // 5, 10, 20, 40, 60 s; the 6th attempt within 10 min takes the cap (KH-4: max 6 per 10 min, then 300 s)
        assertEquals(listOf(5_000L, 10_000, 20_000, 40_000, 60_000, 300_000), seen)
    }

    @Test
    fun backgroundBackoffDoublesUpTo300s() = runTest {
        val h = newConn(fg = false)
        h.conn.start()
        val seen = ArrayList<Long>()
        repeat(3) {
            val c = h.fake.next(1)
            c.expect(CrpType.HELLO)
            c.raw(Crp.MAGIC); c.frame(CrpType.BYE, bye("E_DAEMON_DOWN")); runCurrent()
            seen += down(h).retryInMs!!
            advanceTimeBy(down(h).retryInMs!! + 1); runCurrent()
        }
        assertEquals(listOf(10_000L, 20_000, 40_000), seen)
    }

    @Test
    fun stopIsOffAndNothingReconnects() = runTest {
        val h = newConn()
        val c = up(h)
        h.conn.stop("flag-off"); advanceTimeBy(2_000); runCurrent()
        assertEquals(CrpState.Off("flag-off"), h.conn.state.value)
        assertNull(h.conn.link())
        assertTrue(c.closedByClient)
        // P11: nothing of the attempt is left — the idle control writer and the reader end with it
        val left = backgroundScope.coroutineContext.job.children.filter { it.isActive }.toList()
        assertTrue(left.isEmpty(), "coroutines left after the stop: $left")
        advanceTimeBy(3_600_000); runCurrent()
        assertEquals(1, h.fake.all.size)
    }

    @Test
    fun everyLogLineIsTaggedAndAFallbackSeriesIsOneLine() = runTest {
        val h = newConn()
        h.conn.start()
        repeat(3) {
            val c = h.fake.next(1)
            c.expect(CrpType.HELLO)
            c.raw(Crp.MAGIC); c.frame(CrpType.BYE, bye("E_DAEMON_DOWN")); runCurrent()
            advanceTimeBy(down(h).retryInMs!! + 1); runCurrent()
        }
        val c = h.fake.next(1); c.expect(CrpType.HELLO); c.welcome(); runCurrent()
        assertEquals(1, logs.count { it == "CRP $serverId fallback cause=daemon-down" }, "$logs")
        assertTrue(logs.any { it == "CRP $serverId fallback cause=daemon-down repeated=3" }, "$logs")
        assertTrue(logs.all { it.startsWith("CRP $serverId ") }, "$logs")
    }

    // ---- dodatek 3 ----

    /**
     * P11 (VK-01, probe `vkProbeStopWhileAControlWriteHangs`): a stop while a control write hangs in the transport closes
     * the pipe (which releases the write) and leaves no coroutine of the connection behind — on 9f259ca7 the attempt
     * waited for that write before it closed anything.
     */
    @Test
    fun aStopWhileAControlWriteHangsClosesThePipeAndEveryCoroutineEnds() = runTest {
        val h = newConn()
        val c = up(h)
        c.hangWrites = true
        c.frame(CrpType.PING, buildJsonObject { put("t", 1) }); runCurrent() // the PONG blocks in the transport
        h.conn.stop("flag-off"); advanceTimeBy(2_000); runCurrent()
        assertEquals(CrpState.Off("flag-off"), h.conn.state.value)
        assertTrue(c.closedByClient, "the pipe stays open behind a write that hangs")
        assertNull(h.conn.link())
        val left = backgroundScope.coroutineContext.job.children.filter { it.isActive }.toList()
        assertTrue(left.isEmpty(), "coroutines left after the stop: $left")
        advanceTimeBy(600_000); runCurrent()
        assertEquals(1, h.fake.all.size)
    }

    /** P11: the same when the owner's scope is cancelled — the close still runs (started atomically), the write ends. */
    @Test
    fun aCancelledScopeWhileAControlWriteHangsStillClosesThePipe() = runTest {
        val connScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        val h = newConn(scope = connScope)
        val c = up(h)
        c.hangWrites = true
        c.frame(CrpType.PING, buildJsonObject { put("t", 1) }); runCurrent()
        connScope.cancel(); runCurrent()
        assertTrue(c.closedByClient, "a cancelled scope left the pipe open behind a hanging write")
        assertTrue(connScope.coroutineContext.job.children.none { it.isActive })
    }

    private fun bigRpc(id: Long, stdin: Int) = buildJsonObject {
        put("id", id); put("m", "exec"); put("tag", "logship"); put("cmd", "cat >> f"); put("ms", 120_000); put("kind", "long")
    } to ByteArray(stdin)

    /**
     * P12 (VK-02, VA-2 probe N8): ~7 KB/s uplink (2.3 s per 16 KiB piece), a 256 KiB stdin frame takes ~39 s; the PING
     * waits behind it, the daemon answers it the moment it arrives. No silence was the daemon's: Up, no strike, no
     * channel trouble — on 9f259ca7 `hung` after 35 s.
     */
    @Test
    fun aSlowUplinkWithA256KiBFrameIsNoSilenceWhileThePingWaitsBehindIt() = runTest {
        val policy = CrpRetryPolicy(Random(7))
        val h = newConn(policy = policy)
        val c = up(h)
        c.writeDelayMs = 2_300
        val l = h.conn.link()!!
        val (hdr, blob) = bigRpc(1, 256 * 1024)
        val sent = backgroundScope.async { runCatching { l.send(CrpType.RPC, hdr, blob) } }
        runCurrent()
        val other = answerPings(c, 90_000)
        assertTrue(sent.isCompleted && sent.getCompleted().isSuccess, "the frame went out: ${if (sent.isCompleted) sent.getCompleted() else "pending"}")
        assertEquals(1, other.count { it.type == CrpType.RPC })
        assertIs<CrpState.Up>(h.conn.state.value, "$logs")
        assertEquals(0, h.trouble[0])
        assertEquals(0, policy.strikes(testScheduler.currentTime))
        assertTrue(logs.none { "fallback" in it || "down" in it }, "$logs")
    }

    /** P12 (N8): two 120 000 B frames one after the other at the same rate (~35 s in all) — Up, no strike. */
    @Test
    fun aSlowUplinkWithTwo120KbFramesIsNoSilenceEither() = runTest {
        val policy = CrpRetryPolicy(Random(7))
        val h = newConn(policy = policy)
        val c = up(h)
        c.writeDelayMs = 2_300
        val l = h.conn.link()!!
        val sends = (1L..2L).map { n ->
            val (hdr, blob) = bigRpc(n, 120_000)
            backgroundScope.async { runCatching { l.send(CrpType.RPC, hdr, blob) } }
        }
        runCurrent()
        val other = answerPings(c, 90_000)
        assertTrue(sends.all { it.isCompleted && it.getCompleted().isSuccess })
        assertEquals(2, other.count { it.type == CrpType.RPC })
        assertIs<CrpState.Up>(h.conn.state.value, "$logs")
        assertEquals(0, h.trouble[0])
        assertEquals(0, policy.strikes(testScheduler.currentTime))
    }

    /** Up, a 256 KiB RPC frame at 2.3 s per piece (17 pieces, on the wire 0…39.1 s); returns the times seen in 100 ms steps. */
    private class SlowRun(val rpcDone: Long, val pingOut: Long, val hungAt: Long)

    private fun TestScope.slowFrameWithADeadDaemon(h: H, c: FakeCrd.Conn, frameAt: Long = -1, bgFgAt: Long = -1): SlowRun {
        c.writeDelayMs = 2_300
        val l = h.conn.link()!!
        val (hdr, blob) = bigRpc(1, 256 * 1024)
        backgroundScope.launch { runCatching { l.send(CrpType.RPC, hdr, blob) } }
        runCurrent()
        var rpcDone = -1L
        var pingOut = -1L
        var hungAt = -1L
        while (testScheduler.currentTime < 200_000 && hungAt < 0) {
            advanceTimeBy(100); runCurrent()
            if (testScheduler.currentTime == frameAt) { c.frame(CrpType.PONG, buildJsonObject { put("t", 0) }); runCurrent() }
            if (testScheduler.currentTime == bgFgAt) {
                h.conn.setForeground(false); runCurrent()
                h.conn.setForeground(true); runCurrent()
            }
            while (true) {
                val f = c.fromClient.tryReceive().getOrNull() ?: break
                if (f.type == CrpType.RPC) rpcDone = testScheduler.currentTime
                if (f.type == CrpType.PING && pingOut < 0) pingOut = testScheduler.currentTime
            }
            if (h.conn.state.value !is CrpState.Up) hungAt = testScheduler.currentTime
        }
        return SlowRun(rpcDone, pingOut, hungAt)
    }

    /**
     * P12: the same slow frame with a dead daemon — `hung` (silence, not a stall), never while the frame in front still
     * moves, and at the latest `2 × 15 + 5 s` after the PING went out. Exactly: the PING queued at 15 s gets its turn at
     * 39.1 s (24.1 s of waiting are no silence), so the silence reaches 35 s at 59.1 s — `hung` at the 60 s tick (with
     * the queue time counted it would be 35 s, while the frame still moved).
     */
    @Test
    fun aSlowUplinkWithADeadDaemonIsHungAtTheLatest35sAfterThePingWentOut() = runTest {
        val h = newConn()
        val c = up(h)
        val r = slowFrameWithADeadDaemon(h, c)
        assertEquals(39_100L, r.rpcDone, "the frame takes longer than the dead limit")
        assertEquals(41_400L, r.pingOut, "the PING went out right after the frame (its own piece 2.3 s)")
        assertEquals(CrpCause.HUNG, down(h).cause)
        assertEquals(60_000L, r.hungAt)
        assertTrue(r.hungAt - r.pingOut in 15_000..35_000, "hung ${r.hungAt - r.pingOut} ms after the PING went out")
        assertTrue(logs.any { it == "CRP $serverId fallback cause=hung" }, "silence, not write-stall: $logs")
        assertEquals(1, h.trouble[0])
    }

    /**
     * P12: a frame from the daemon while the PING waits moves the base; the wait counts from that frame, not from the
     * queueing (20 s → 39.1 s = 19.1 s held): the silence since 20 s reaches 35 s at 74.1 s — `hung` at the 75 s tick.
     */
    @Test
    fun aFrameWhileThePingWaitsMovesTheBaseAndTheWaitCountsFromThere() = runTest {
        val h = newConn()
        val c = up(h)
        val r = slowFrameWithADeadDaemon(h, c, frameAt = 20_000)
        assertEquals(CrpCause.HUNG, down(h).cause)
        assertEquals(75_000L, r.hungAt)
        assertTrue(r.hungAt - r.pingOut <= 35_000, "hung ${r.hungAt - r.pingOut} ms after the PING went out")
    }

    /**
     * P12: what PINGs waited before a frame is forgotten when the frame moves the base. The PING queued at 15 s waited
     * 24.1 s (accounted when the next one is queued at 45 s, which goes out at once); a PONG at 50 s, then a dead daemon:
     * the silence counts from the PONG alone — `hung` at the 85 s tick, not 24.1 s later (110 s).
     */
    @Test
    fun aFrameAfterAWaitingPingWasAccountedStartsTheSilenceAfresh() = runTest {
        val h = newConn()
        val c = up(h)
        val r = slowFrameWithADeadDaemon(h, c, frameAt = 50_000)
        assertEquals(41_400L, r.pingOut)
        assertEquals(CrpCause.HUNG, down(h).cause)
        assertEquals(85_000L, r.hungAt)
    }

    /**
     * P12 + P1: the foreground grace moves the base too, and with it the PINGs' earlier wait is forgotten. Same slow frame
     * (the PING's 24.1 s accounted at 45 s); bg and back to fg at 50 s: the PING of the switch waits 4.6 s behind the
     * two STATE frames (2.3 s per piece), so the silence since the switch reaches 35 s at 89.6 s — `hung` at the 90 s
     * tick, not with the old 24.1 s still subtracted (115 s).
     */
    @Test
    fun aGrantedForegroundSwitchStartsTheSilenceAfreshToo() = runTest {
        val h = newConn()
        val c = up(h)
        val r = slowFrameWithADeadDaemon(h, c, bgFgAt = 50_000)
        assertEquals(CrpCause.HUNG, down(h).cause)
        assertEquals(90_000L, r.hungAt)
    }

    /**
     * P12: a PONG that comes after its PING went out moves the base to the PONG; the PING's wait (none) never turns
     * negative and shortens the next silence. Back in the foreground at 100 s, PONG at 103 s, then a dead daemon: `hung`
     * at the first tick 35 s after the PONG (140 s), not earlier.
     */
    @Test
    fun aPongAfterThePingWentOutCountsTheSilenceFromThePong() = runTest {
        val h = newConn(fg = false)
        val c = up(h)
        advanceTimeBy(100_000); runCurrent()
        h.conn.setForeground(true); runCurrent()
        c.expect(CrpType.STATE, 1)
        val ping = c.expect(CrpType.PING, 1)
        advanceTimeBy(3_000); c.frame(CrpType.PONG, buildJsonObject { put("t", ping.int("t")!!) }); runCurrent()
        advanceTimeBy(36_999); runCurrent()
        assertIs<CrpState.Up>(h.conn.state.value, "dead before 35 s after the PONG")
        advanceTimeBy(1); runCurrent()
        assertEquals(CrpCause.HUNG, down(h).cause)
    }

    /**
     * P13 (VA-1): a JSch close that hangs behind the session lock of a stuck write. The attempt ends `hung`, the state is
     * Down at once, `link()` is null and the loop goes on to the next attempt — the old pipe is closed detached.
     */
    @Test
    fun aHungAttemptWhoseCloseHangsIsDownAtOnceAndTheNextAttemptStarts() = runTest {
        val h = newConn()
        val c = up(h)
        val exec = CrpRemoteExec(h.conn, { testScheduler.currentTime }, { }, { }, { _, _, _ -> })
        c.hangWrites = true
        c.closeIgnored = true
        c.frame(CrpType.PING, buildJsonObject { put("t", 1) }); runCurrent() // the PONG blocks
        repeat(3) { advanceTimeBy(9_000); c.frame(CrpType.PONG, buildJsonObject { put("t", 2) }); runCurrent() }
        advanceTimeBy(6_000); runCurrent() // the stall reached 2 × 15 s at the 30 s tick
        val d = down(h)
        assertEquals(CrpCause.HUNG, d.cause)
        assertNull(h.conn.link())
        assertTrue(c.closeCalls >= 1, "the close was asked for")
        assertFalse(c.closedByClient) // ... and still hangs
        val n = backgroundScope.async { runCatching { exec.rpc("health", "echo pong") } }
        runCurrent()
        val e = assertIs<ExecUnavailable>(n.getCompleted().exceptionOrNull())
        assertEquals(ExecUnavailableReason.NOT_UP, e.reason)
        advanceTimeBy(d.retryInMs!! + 1); runCurrent()
        h.fake.next(1).expect(CrpType.HELLO) // the loop did not wait for the old pipe
        c.releaseClose(); runCurrent()
    }

    /**
     * P13: a close that blocks its caller's THREAD (real time, real dispatchers). The daemon's BYE ends the attempt while a
     * write hangs; the state is Down and `link()` null long before the close returns.
     */
    @Test
    fun aCloseThatBlocksItsThreadNeverHoldsTheStateTransition() = runBlocking<Unit> {
        val fake = FakeCrd()
        val latch = java.util.concurrent.CountDownLatch(1)
        val connScope = CoroutineScope(Dispatchers.Default + Job())
        val conn = CrpConnection(
            serverId, fake, FakeAttemptStore(), "d", "a", connScope, Dispatchers.IO, { System.nanoTime() / 1_000_000 },
            Random(7), { }, policy = CrpRetryPolicy(Random(7)),
        )
        try {
            conn.start()
            val c = fake.next(5_000)
            c.closeBlocks = latch
            c.expect(CrpType.HELLO, 5_000)
            c.welcome()
            withTimeout(5_000) { conn.state.first { it is CrpState.Up } }
            c.hangWrites = true
            c.frame(CrpType.PING, buildJsonObject { put("t", 1) }) // the PONG blocks
            c.frame(CrpType.BYE, bye("E_DAEMON_DOWN"))
            val d = withTimeout(2_000) { conn.state.first { it is CrpState.Down } }
            assertEquals(CrpCause.DAEMON_DOWN, (d as CrpState.Down).cause)
            assertNull(conn.link())
            assertFalse(c.closedByClient, "the close is still blocked")
        } finally {
            latch.countDown()
            connScope.cancel()
        }
    }

    /**
     * P14 (VA-3, probe N1): switching to the foreground every 20 s does not keep a dead daemon up — the grace of a
     * switch is given once per silence. `hung` at the first foreground tick 35 s after the first switch (65 s), not
     * 900 s Up.
     */
    @Test
    fun switchingToTheForegroundAgainAndAgainDoesNotKeepADeadDaemonUp() = runTest {
        val h = newConn()
        up(h)
        var s = 0
        while (h.conn.state.value is CrpState.Up && testScheduler.currentTime < 900_000) {
            advanceTimeBy(1_000); runCurrent()
            if (h.conn.state.value is CrpState.Up && ++s % 10 == 0) { h.conn.setForeground(s % 20 == 0); runCurrent() }
        }
        assertEquals(CrpCause.HUNG, down(h).cause, "${h.conn.state.value}")
        assertTrue(testScheduler.currentTime <= 70_000, "hung only at ${testScheduler.currentTime}")
        assertEquals(1, h.trouble[0])
    }

    /**
     * VA-3: a frame since the last switch gives the grace back — three rounds of a normal 100 s background silence, each
     * answered 12 s after the switch back to the foreground (two ticks inside the grace), stay Up: the grace is not spent
     * for good by the first switch (without it the second round is `hung` at its first tick).
     */
    @Test
    fun aFrameSinceTheLastSwitchGivesTheForegroundGraceBack() = runTest {
        val h = newConn(fg = false)
        val c = up(h)
        repeat(3) {
            advanceTimeBy(100_000); runCurrent()
            h.conn.setForeground(true); runCurrent()
            c.expect(CrpType.STATE, 1)
            val ping = c.expect(CrpType.PING, 1)
            advanceTimeBy(12_000); c.frame(CrpType.PONG, buildJsonObject { put("t", ping.int("t")!!) }); runCurrent()
            advanceTimeBy(10_000); runCurrent()
            h.conn.setForeground(false); runCurrent()
            c.expect(CrpType.STATE, 1)
        }
        assertIs<CrpState.Up>(h.conn.state.value, "$logs")
        assertEquals(0, h.trouble[0])
    }

    /**
     * P14 (VT-01, mutant N09): a write that starts after 45 s without any write and hangs 10 s over a tick is no stall —
     * the stall counts from the start of that write, not from the last piece of the previous one.
     */
    @Test
    fun aWriteThatStartsAfterALongIdleAndHangsOverATickIsNoStall() = runTest {
        val h = newConn()
        val c = up(h)
        repeat(5) { advanceTimeBy(9_000); c.frame(CrpType.PONG, buildJsonObject { put("t", 1) }); runCurrent() }
        c.nothingMoreSent() // 45 s: frames arrive, so nothing was written since the HELLO
        c.writeDelayMs = 10_000
        c.frame(CrpType.PING, buildJsonObject { put("t", 7) }); runCurrent() // the PONG write takes 10 s
        advanceTimeBy(9_000); runCurrent() // ticks at 50 and 55 s inside the write... 54 s now
        assertIs<CrpState.Up>(h.conn.state.value, "$logs")
        advanceTimeBy(2_000); runCurrent()
        assertEquals(7L, c.expect(CrpType.PONG, 1).int("t"))
        assertIs<CrpState.Up>(h.conn.state.value)
    }

    /**
     * P14 (VK-05): a frame for a link that already ended is [CrpNotSent] and not one byte reaches the pipe — even on a
     * dispatcher that would run the write at once (Unconfined): nothing of a frame runs before it is registered, and the
     * frame leaves no coroutine behind.
     */
    @Test
    fun aFrameForAnEndedLinkIsNotSentAndRunsNothing() = runTest {
        val written = ArrayList<Int>()
        val pipe = object : com.clauderemote.session.service.crp.conn.CrpPipe {
            override suspend fun read(): ByteArray? = null
            override suspend fun write(bytes: ByteArray) { written += bytes.size }
            override fun exitStatus(): Int? = null
            override fun close() {}
        }
        val linkJob = Job()
        val w = CrpWriter(pipe, Dispatchers.Unconfined, { testScheduler.currentTime })
        val l = CrpLink(1, 1, listOf("rpc.exec"), 1 shl 20, w, CoroutineScope(Dispatchers.Unconfined + linkJob))
        l.send(CrpType.PING, buildJsonObject { put("t", 1) })
        assertEquals(1, written.size) // a live link writes at once on this dispatcher
        l.end()
        assertFailsWith<CrpNotSent> { l.send(CrpType.PING, buildJsonObject { put("t", 2) }) }
        assertEquals(1, written.size, "a frame of an ended link reached the pipe")
        assertEquals(0, l.sendsInFlight())
        assertTrue(linkJob.children.none(), "the refused frame left a coroutine: ${linkJob.children.toList()}")
    }

    /**
     * P14 (counterpart of VK-05): a frame whose first piece already went out when its link ends is an I/O error for its
     * caller — not [CrpNotSent] (the daemon may have it), and never the connection's own cancellation leaking out as a
     * `CancellationException` to a caller nobody cancelled. The close does not cut the write here, so the frame finishes
     * on the wire after the link ended.
     */
    @Test
    fun aFrameAlreadyOnTheWireWhenItsLinkEndsIsAnIoErrorNotACancellation() = runTest {
        val h = newConn()
        val c = up(h)
        c.writeDelayMs = 2_300
        c.closeIgnored = true
        val l = h.conn.link()!!
        val (hdr, blob) = bigRpc(1, 64 * 1024) // 5 pieces, 11.5 s on the wire
        val sent = backgroundScope.async { runCatching { l.send(CrpType.RPC, hdr, blob) } }
        advanceTimeBy(3_000); runCurrent() // the second piece is being written
        assertFalse(sent.isCompleted)
        c.eof(0); runCurrent() // the attempt ends: the link ends under the frame
        assertTrue(l.isEnded)
        advanceTimeBy(10_000); runCurrent()
        val e = sent.getCompleted().exceptionOrNull()
        assertIs<java.io.IOException>(e, "got $e")
        assertFalse(e is CrpNotSent, "a frame on the wire is not 'not sent'")
        assertEquals(1, c.sent.count { it.type == CrpType.RPC }, "the frame was finished, never cut")
    }

    // ---- dodatek 4 P15 (XA-1) and P16 (XA-2) ----

    /** Steps [step] ms (then [each]) until the connection leaves Up or [limit]; the time it left Up, -1 = still Up. */
    private fun TestScope.leftUpAt(h: H, limit: Long, step: Long = 100, each: (Long) -> Unit = {}): Long {
        while (testScheduler.currentTime < limit) {
            advanceTimeBy(step); runCurrent()
            each(testScheduler.currentTime); runCurrent()
            if (h.conn.state.value !is CrpState.Up) return testScheduler.currentTime
        }
        return -1
    }

    private fun TestScope.sendBig(l: CrpLink, n: Int = 1, stdin: Int = 256 * 1024) = (1..n).map { i ->
        val (hdr, blob) = bigRpc(i.toLong(), stdin)
        backgroundScope.async { runCatching { l.send(CrpType.RPC, hdr, blob) } }
    }.also { runCurrent() }

    /**
     * P15 (XA-1, probe x1): PING1 goes out at 15 s and the daemon is dead; then a 256 KiB frame at 25 s per piece (it
     * moves: no stall) and PING2 waits behind it. Its wait is silence — the daemon could have answered PING1. `hung` at
     * the 35 s tick, within `2 × 15 + 5 s` (+ a tick) of PING1 going out; on 6ff9b0bf at 445 s.
     */
    @Test
    fun aPingOutUnansweredThenASlowFrameIsHungAtTheLatest35sAfterIt() = runTest {
        val h = newConn()
        val c = up(h)
        advanceTimeBy(15_000); runCurrent()
        c.expect(CrpType.PING, 1) // out at 15 s, never answered
        c.writeDelayMs = 25_000
        sendBig(h.conn.link()!!)
        val at = leftUpAt(h, 1_000_000)
        assertEquals(CrpCause.HUNG, down(h).cause)
        assertEquals(35_000L, at)
        assertTrue(at - 15_000 <= 2 * 15_000 + 5_000 + 5_000, "hung ${at - 15_000} ms after PING1 went out")
        assertTrue(logs.any { it == "CRP $serverId fallback cause=hung" }, "silence, not write-stall: $logs")
        assertEquals(1, h.trouble[0])
    }

    /** P15 (probe x1b): the same in the background — PING1 at 120 s, 200 s per piece: `hung` at 280 s (6ff9b0bf: 3 560 s). */
    @Test
    fun aPingOutUnansweredThenASlowFrameInTheBackgroundIsHungAtTheLatest245sAfterIt() = runTest {
        val h = newConn(fg = false)
        val c = up(h)
        advanceTimeBy(120_000); runCurrent()
        c.expect(CrpType.PING, 1)
        c.writeDelayMs = 200_000
        sendBig(h.conn.link()!!)
        val at = leftUpAt(h, 10_000_000, step = 1_000)
        assertEquals(CrpCause.HUNG, down(h).cause)
        assertEquals(280_000L, at)
        assertTrue(at - 120_000 <= 2 * 120_000 + 5_000 + 40_000, "hung ${at - 120_000} ms after PING1 went out")
        assertEquals(1, h.trouble[0])
    }

    /** P15 (probe x1r): ~7 KB/s, PING1 out at 15 s unanswered, six 256 KiB frames queued behind it — `hung` at 35 s (6ff9b0bf: 255 s). */
    @Test
    fun aPingOutUnansweredThenSixFramesAtARealisticRateIsHungAt35s() = runTest {
        val h = newConn()
        val c = up(h)
        advanceTimeBy(15_000); runCurrent()
        c.expect(CrpType.PING, 1)
        c.writeDelayMs = 2_300
        sendBig(h.conn.link()!!, n = 6)
        assertEquals(35_000L, leftUpAt(h, 1_000_000))
        assertEquals(CrpCause.HUNG, down(h).cause)
        assertEquals(1, h.trouble[0])
    }

    /** P15 (probe x12): no big frame, every write takes 29 s; PING1 goes out at 15 s, PING2 waits behind it — `hung` at 35 s (6ff9b0bf: 105 s). */
    @Test
    fun everyWriteTaking29sWithADeadDaemonIsHungAt35s() = runTest {
        val h = newConn()
        val c = up(h)
        c.writeDelayMs = 29_000
        assertEquals(35_000L, leftUpAt(h, 1_000_000))
        assertEquals(CrpCause.HUNG, down(h).cause)
        assertTrue(logs.any { it == "CRP $serverId fallback cause=hung" }, "silence, not write-stall: $logs")
    }

    /**
     * P15 across foreground switches: the switch's PING1 goes out at 1 s (the grace), a frame at 10 s per piece, then
     * bg/fg at 2/3 s and 32/33 s (no grace: nothing came back). PING2 waits behind the frame and two STATE frames (3 → 31
     * s) and is settled by the switch at 33 s; its 28 s of waiting are silence. `hung` at the 38 s tick, 37 s after PING1
     * went out — on 6ff9b0bf (and with every settled wait held) much later.
     */
    @Test
    fun aPingSettledAtASwitchBehindAnUnansweredOneHoldsNoWait() = runTest {
        val h = newConn(fg = false)
        val c = up(h)
        advanceTimeBy(1_000); runCurrent()
        h.conn.setForeground(true); runCurrent()
        c.expect(CrpType.STATE, 1)
        c.expect(CrpType.PING, 1) // PING1 out at 1 s, never answered
        c.writeDelayMs = 10_000
        sendBig(h.conn.link()!!, stdin = 1_000) // one piece, 1 → 11 s
        val at = leftUpAt(h, 1_000_000, step = 1_000) { now ->
            when (now) {
                2_000L, 32_000L -> h.conn.setForeground(false)
                3_000L, 33_000L -> h.conn.setForeground(true)
            }
        }
        assertEquals(CrpCause.HUNG, down(h).cause)
        assertEquals(38_000L, at)
        assertTrue(at - 1_000 <= 2 * 15_000 + 5_000 + 5_000, "hung ${at - 1_000} ms after PING1 went out")
    }

    /**
     * P15 guard (VA-2/N8 with a PING lost before): PING1 at 15 s is never answered, PING2 at 30 s is answered in the same
     * millisecond. The PONG covers both, so PING3, queued at 45 s behind six 256 KiB frames at ~7 KB/s (on the wire until
     * 264.6 s), waits without silence: Up, no strike, every frame out.
     */
    @Test
    fun aFrameReceivedCoversThePingsOutSoTheNextWaitIsNoSilenceAgain() = runTest {
        val policy = CrpRetryPolicy(Random(7))
        val h = newConn(policy = policy)
        val c = up(h)
        advanceTimeBy(15_000); runCurrent()
        c.expect(CrpType.PING, 1) // lost
        advanceTimeBy(15_000); runCurrent()
        val p2 = c.expect(CrpType.PING, 1)
        c.frame(CrpType.PONG, buildJsonObject { put("t", p2.int("t")!!) }); runCurrent()
        c.writeDelayMs = 2_300
        val sends = sendBig(h.conn.link()!!, n = 6)
        val other = answerPings(c, 300_000)
        assertIs<CrpState.Up>(h.conn.state.value, "$logs")
        assertTrue(sends.all { it.isCompleted && it.getCompleted().isSuccess })
        assertEquals(6, other.count { it.type == CrpType.RPC })
        assertEquals(0, h.trouble[0])
        assertEquals(0, policy.strikes(testScheduler.currentTime))
    }

    /**
     * P15 guard: a granted switch covers a PING already out too. PING1 at 15 s is lost, a 256 KiB frame at ~7 KB/s goes
     * on the wire (15 → 54.1 s), bg and back to fg at 20 s: the switch's PING waits behind the frame and two STATE frames
     * (out at 58.7 s) and the daemon answers it — Up, no strike.
     */
    @Test
    fun aGrantedSwitchCoversAPingOutSoTheSwitchPingMayWait() = runTest {
        val policy = CrpRetryPolicy(Random(7))
        val h = newConn(policy = policy)
        val c = up(h)
        advanceTimeBy(15_000); runCurrent()
        c.expect(CrpType.PING, 1) // lost
        c.writeDelayMs = 2_300
        val sends = sendBig(h.conn.link()!!)
        advanceTimeBy(5_000); runCurrent()
        h.conn.setForeground(false); runCurrent()
        h.conn.setForeground(true); runCurrent()
        answerPings(c, 120_000)
        assertIs<CrpState.Up>(h.conn.state.value, "$logs")
        assertTrue(sends.single().let { it.isCompleted && it.getCompleted().isSuccess })
        assertEquals(0, h.trouble[0])
        assertEquals(0, policy.strikes(testScheduler.currentTime))
    }

    /**
     * P16 (XA-2, probe x2): a dead daemon and switches faster than the tick (fg < 5 s, bg < 40 s) — each switch cancels
     * the tick that was due, so the switch runs the check itself. 3 s/30 s: grace at 33 s, `hung` at the switch at 99 s;
     * 2 s/2 s: grace at 4 s, `hung` at 40 s; 4.5 s/4.5 s: grace at 9 s, `hung` at 45 s. On 6ff9b0bf 1 200 s Up.
     */
    @Test
    fun switchingFasterThanTheTickStillChecksTheLiveness() = runTest {
        for ((fgMs, bgMs, hungAfter) in listOf(
            Triple(3_000L, 30_000L, 99_000L), Triple(2_000L, 2_000L, 40_000L), Triple(4_500L, 4_500L, 45_000L),
        )) {
            val h = newConn()
            up(h)
            val t0 = testScheduler.currentTime
            var next = t0 + fgMs
            var inFg = true
            val at = leftUpAt(h, t0 + 1_200_000, step = 500) { now ->
                if (now >= next) {
                    inFg = !inFg
                    h.conn.setForeground(inFg)
                    next = now + if (inFg) fgMs else bgMs
                }
            }
            assertEquals(CrpCause.HUNG, down(h).cause, "fg $fgMs / bg $bgMs: ${h.conn.state.value}")
            assertEquals(hungAfter, at - t0, "fg $fgMs / bg $bgMs")
            assertEquals(1, h.trouble[0])
            h.conn.stop("test"); runCurrent()
        }
    }

    /**
     * P16: the frozen detection runs at a switch too. 3 s after Up the process sleeps 5 min (Doze) and the first thing it
     * sees is a switch to the background: the 5 s tick was due long ago — `eof`, no strike, at once (6ff9b0bf: the switch
     * restarted the tick and moved `lastTick`, so the next tick 40 s later saw no freeze and said `hung`).
     */
    @Test
    fun aFrozenProcessIsSeenAtASwitchToo() = runTest {
        val h = newConn()
        up(h)
        advanceTimeBy(3_000); runCurrent()
        skew = 300_000
        h.conn.setForeground(false); runCurrent()
        assertEquals(CrpCause.EOF, down(h).cause)
        assertEquals(0, h.trouble[0])
    }

    // ---- Kolo 2 K2-1 (R14, dodatek B2bc-4 §1.1): `retryNow` starts at most one attempt per park ----

    /**
     * (c) two `retryNow` during one park (two bootstraps in a row) start exactly one HELLO; when that attempt parks again the second
     * wake is gone (mutant: the park without emptying `wake`). `wake` UNLIMITED alone is equivalent: the park empties any number.
     */
    @Test
    fun twoRetryNowsDuringOneParkStartExactlyOneHello() = runTest {
        val h = newConn()
        h.conn.start()
        val a = h.fake.next()
        a.expect(CrpType.HELLO)
        a.eof(127); runCurrent()
        assertEquals(CrpState.Down(CrpCause.ABSENT, null), h.conn.state.value)
        h.conn.retryNow(); h.conn.retryNow(); runCurrent()
        val b = h.fake.next(1)
        b.expect(CrpType.HELLO)
        b.eof(127); runCurrent()
        assertEquals(CrpState.Down(CrpCause.ABSENT, null), h.conn.state.value)
        advanceTimeBy(3_600_000); runCurrent()
        assertEquals(2, h.fake.all.size, "one park, one wake")
    }

    /**
     * (c) a `retryNow` before the park (a bootstrap while the connection was Up) wakes nothing once the park starts: only a bootstrap
     * AFTER the fallback counts (mutant: the park without emptying `wake` — a HELLO at once).
     */
    @Test
    fun aRetryNowBeforeTheParkStartsNothingAfterIt() = runTest {
        val h = newConn()
        val a = up(h)
        h.conn.retryNow(); runCurrent()
        a.frame(CrpType.BYE, bye("E_OFF")); runCurrent()
        assertEquals(CrpState.Down(CrpCause.OFF, null), h.conn.state.value)
        advanceTimeBy(3_600_000); runCurrent()
        assertEquals(1, h.fake.all.size, "the wake from before the park started nothing")
        h.conn.retryNow(); runCurrent()
        h.fake.next(1).expect(CrpType.HELLO)
    }
}
