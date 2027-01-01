package com.clauderemote.session.service.crp

import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecTransportManager
import com.clauderemote.session.service.LinkState
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpInOnce
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpLink
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.conn.CrpWriter
import com.clauderemote.session.service.crp.input.CrpInputText
import com.clauderemote.session.service.crp.input.InOutcome
import com.clauderemote.session.service.crp.layer.CrpAttach
import com.clauderemote.session.service.crp.layer.CrpLayer
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.jcraft.jsch.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Batch B6: `in.once` of the client's layer against [FakeCrd] — when it may be used, what goes on the wire, what an answer means. */
@OptIn(ExperimentalCoroutinesApi::class)
class CrpInOnceTest {
    private val logs = ArrayList<String>()
    private val server = "srv-1"
    private val now0 = 1_793_990_000_000L
    /** How long the device was suspended: only its wall clock saw it. */
    private var slept = 0L
    private val withIn = listOf("ev", "sess", "tx", CrpInOnce.FEAT, "rpc.exec", "gzip")

    @BeforeTest fun fresh() = CrpProcessState.resetForTest()
    @AfterTest fun clean() = CrpProcessState.resetForTest()

    private class Manager : ExecTransportManager {
        override fun ensure(serverId: String) {}
        override fun session(serverId: String): Session? = null
        override suspend fun await(serverId: String, ms: Long): Session? = null
        override fun state(serverId: String): StateFlow<LinkState> = MutableStateFlow(LinkState.Up("test"))
        override fun close(serverId: String) {}
        override fun onNetworkLost() {}
        override fun onNetworkAvailable() {}
        override fun generation(serverId: String): Long = 1
        override fun setKeepAlive(ms: Int) {}
        override fun closeStuck(serverId: String, gen: Long): Boolean = true
    }

    private fun flags(crd: Boolean = true, crdIn: Boolean = true) = CommFlags.Effective(
        pool = true, exec = true, hooks = false, lazy = false, fgDeadlink = false, warmTabs = 0, bgParkGraceS = 0, crd = crd, crdIn = crdIn,
    )

    private class L(val layer: CrpLayer, val conn: FakeCrd.Conn, val flag: MutableStateFlow<CommFlags.Effective>, val hello: CrpFrame)

    /** A layer whose connection got the WELCOME of a daemon with [feats]. */
    private suspend fun TestScope.up(feats: List<String> = withIn, on: CommFlags.Effective = flags()): L {
        val fake = FakeCrd()
        val flag = MutableStateFlow(on)
        val layer = CrpLayer(
            parent = backgroundScope, manager = Manager(), lease = { error("no lease") }, crdOn = { flag.value.crd }, crdFlow = { flag },
            log = { logs += it }, windowReadable = { true }, transportOf = { _, _ -> fake }, queuedBytes = { null },
            io = StandardTestDispatcher(testScheduler), wallClock = { testScheduler.currentTime + slept }, evFactory = { null }, txFactory = { null },
        )
        layer.attach(CrpAttach(FakeAttemptStore(), "android-706cbd7b", { testScheduler.currentTime }, "1.0.600"))
        assertFalse(layer.ready(server), "not before it is up")
        assertEquals(InOutcome.NotHanded, layer.send(server, "s", CrpInputText.ESCAPE, 4_000), "and a send never waits for a connection")
        assertTrue(layer.ensure(server))
        runCurrent()
        val c = fake.next(2_000)
        val hello = c.expect(CrpType.HELLO)
        assertFalse(layer.ready(server), "not before the WELCOME")
        c.welcomeWith(feats, now = now0); runCurrent()
        assertIs<CrpState.Up>(layer.connection(server)!!.state.value)
        return L(layer, c, flag, hello)
    }

    private fun blob(text: String) = CrpInputText.blobOf(text)!!

    private fun FakeCrd.Conn.inack(iseq: Long, st: String, code: String? = null, sid: String = "claude-server-a") =
        frame(CrpType.INACK, buildJsonObject { put("sid", sid); put("iseq", iseq); put("st", st); if (code != null) put("code", code) })

    // ---- the blob (contract §2) -------------------------------------------------------------------------------------

    @Test fun theBlobCheckAgreesWithEveryCaseOfVector47() {
        val cases = CrpGolden.expect(CrpGolden.byNumber("47"))["blobs"]!!.jsonArray.map { it.jsonObject }
        assertEquals(22, cases.size)
        for (c in cases) {
            val fill = CrpGolden.hex(CrpGolden.str(c["fillHex"])!!)
            var b = ByteArray(0)
            val n = c["fill"]!!.jsonPrimitive.content.toInt()
            if (n > 0) b = ByteArray(n * fill.size) { fill[it % fill.size] }
            b += CrpGolden.hex(CrpGolden.str(c["tailHex"])!!)
            assertEquals(CrpGolden.str(c["code"]), CrpInputText.refusal(b), "${c["why"]}")
        }
    }

    @Test fun aMessageIsNormalisedAndOneThatFitsNoBlobHasNone() {
        assertEquals("a\nb\nc\td\r", blob("a\r\nb\rc\td").decodeToString())
        assertEquals("x[31my z\r", blob("x\u001b[31my\u0000 \u007f\u0085\u009bz").decodeToString(), "ESC, NUL, DEL and C1 go")
        assertEquals("\u017elu\u0165 \uD83D\uDE00\r", blob("\u017elu\u0165 \uD83D\uDE00").decodeToString())
        assertNull(CrpInputText.blobOf(" \n\t"), "blank")
        assertNull(CrpInputText.blobOf("\u001b"), "an Escape is no message")
        assertEquals(32_768, blob("a".repeat(32_767)).size)
        assertNull(CrpInputText.blobOf("a".repeat(32_768)), "one byte over, the Enter included")
        assertNull(CrpInputText.blobOf("\u017e".repeat(16_384)), "bytes, not characters")
        assertTrue(CrpInputText.isEscape(CrpInputText.ESCAPE) && !CrpInputText.isEscape(blob("a")))
    }

    // ---- when IN may be used ----------------------------------------------------------------------------------------

    @Test fun helloOffersInOnceAlwaysAndTheSwitchNeverReconnects() = runTest {
        val l = up(on = flags(crdIn = false))
        assertEquals(listOf("rpc.exec", "in.once", "term.pty", "term.see", "rpc.cmd"), (l.hello["feats"] as JsonArray).map { (it as JsonPrimitive).content })
        assertFalse(l.layer.ready(server), "crd-in off")
        assertEquals(InOutcome.NotHanded, l.layer.send(server, "claude-server-a", blob("ahoj"), 10_000))
        l.flag.value = flags(); runCurrent()
        assertTrue(l.layer.ready(server))
        l.flag.value = flags(crdIn = false); runCurrent()
        assertFalse(l.layer.ready(server))
        assertIs<CrpState.Up>(l.layer.connection(server)!!.state.value)
        l.conn.nothingMoreSent()
    }

    @Test fun aDaemonWithoutInOnceNeverGetsAnIn() = runTest {
        val l = up(feats = listOf("ev", "in", "rpc.exec")) // the old `in` is not it
        assertFalse(l.layer.ready(server))
        assertEquals(InOutcome.NotHanded, l.layer.send(server, "claude-server-a", blob("ahoj"), 10_000))
        runCurrent()
        l.conn.nothingMoreSent()
    }

    // ---- the wire ---------------------------------------------------------------------------------------------------

    @Test fun theHeaderIsSidIseqExpByTheDaemonsClockAndIseqIsOneCounterOfTheConnection() = runTest {
        val l = up()
        advanceTimeBy(1_500); runCurrent()
        val a = async { l.layer.send(server, "claude-server-a", blob("ahoj"), 10_000) }; runCurrent()
        val b = async { l.layer.send(server, "claude-server-My Project", CrpInputText.ESCAPE, 4_000) }; runCurrent()
        val f1 = l.conn.expect(CrpType.IN)
        assertEquals(setOf("sid", "iseq", "exp"), f1.header.keys)
        assertEquals("claude-server-a", f1.str("sid")); assertEquals(1, f1.int("iseq")); assertEquals(now0 + 1_500 + 10_000, f1.int("exp"))
        assertEquals("ahoj\r", f1.blob!!.decodeToString())
        val f2 = l.conn.expect(CrpType.IN)
        assertEquals("claude-server-My Project", f2.str("sid")); assertEquals(2, f2.int("iseq")); assertEquals(now0 + 1_500 + 4_000, f2.int("exp"))
        assertEquals("1b", CrpGolden.toHex(f2.blob!!))
        // the answers come in another order: each finds its own
        l.conn.inack(2, "refused", "E_NO_SESSION"); runCurrent()
        assertTrue(b.isCompleted && !a.isCompleted)
        l.conn.inack(1, "applied"); runCurrent()
        assertEquals(InOutcome.Applied, a.await()); assertEquals(InOutcome.Refused("E_NO_SESSION"), b.await())
        assertEquals(0, l.layer.connection(server)!!.link()!!.inFlight(), "nothing is left registered")
    }

    /** KOD-2: a computer that slept with its connection alive: the monotonic clock stood still, `exp` must not lie in the past. */
    @Test fun theDaemonsClockIsStillKnownAfterASuspend() = runTest {
        val l = up()
        advanceTimeBy(1_000); runCurrent()
        slept = 40_000
        val a = async { l.layer.send(server, "claude-server-a", blob("ahoj"), 10_000) }; runCurrent()
        assertEquals(now0 + 41_000 + 10_000, l.conn.expect(CrpType.IN).int("exp"))
        slept = -3_600_000 // the wall clock set back: the monotonic one counts
        val b = async { l.layer.send(server, "claude-server-a", blob("ahoj"), 7_000) }; runCurrent()
        assertEquals(now0 + 1_000 + 7_000, l.conn.expect(CrpType.IN).int("exp"))
        l.conn.inack(1, "applied"); l.conn.inack(2, "applied"); runCurrent(); a.await(); b.await()
    }

    /** `exp` counts from the call: a frame that waited behind another one for too long is not written at all. */
    @Test fun aFrameWhoseTurnComesTooLateIsNotWritten() = runTest {
        var now = now0
        val conn = FakeCrd.Conn(1)
        conn.pipe.write(CrpGolden.hex(CrpGolden.streams(CrpGolden.byNumber("46")).first { it.dir == "c2s" }.hex).copyOf(helloBytes()))
        conn.expect(CrpType.HELLO)
        val writer = CrpWriter(conn.pipe, StandardTestDispatcher(testScheduler), { testScheduler.currentTime })
        val link = CrpLink(1, 1, listOf(CrpInOnce.FEAT), 1 shl 20, writer, backgroundScope, { now })
        val lock = CrpLink::class.java.getDeclaredField("inputLock").also { it.isAccessible = true }.get(link) as kotlinx.coroutines.sync.Mutex
        lock.lock() // another tab's frame is being written
        val early = async { link.input("s", blob("a"), 10_000) }; runCurrent()
        now += 3_000; lock.unlock(); runCurrent()
        assertEquals(now0 + 10_000, conn.expect(CrpType.IN).int("exp"), "the wait is not added")
        now = now0; lock.lock()
        val r = async { link.input("s", blob("ano"), 10_000) }; runCurrent()
        now += 10_001; lock.unlock(); runCurrent()
        assertEquals(InOutcome.Refused(CrpInOnce.EXPIRED), r.await())
        conn.nothingMoreSent()
        link.end(); early.await()
    }

    @Test fun manySendsAtOnceStillGrowOnTheWire() = runTest {
        val l = up()
        val all = (1..20).map { n -> async { l.layer.send(server, "s$n", blob("m$n"), 10_000) } }
        runCurrent()
        assertEquals((1L..20L).toList(), (1..20).map { l.conn.expect(CrpType.IN).int("iseq") })
        (1L..20L).forEach { l.conn.inack(it, "applied") }; runCurrent()
        assertTrue(all.all { it.await() == InOutcome.Applied })
    }

    /** On real threads: `iseq` only ever grows on the wire (a lower one would be `dup`: a lost message). */
    @Test fun iseqGrowsOnTheWireAlsoWhenManyThreadsSend() = kotlinx.coroutines.runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val conn = FakeCrd.Conn(1)
            conn.pipe.write(CrpGolden.hex(CrpGolden.streams(CrpGolden.byNumber("46")).first { it.dir == "c2s" }.hex).copyOf(helloBytes()))
            conn.expect(CrpType.HELLO)
            val writer = CrpWriter(conn.pipe, Dispatchers.IO, { System.nanoTime() / 1_000_000 })
            val link = CrpLink(1, 1, listOf(CrpInOnce.FEAT), 1 shl 20, writer, scope, { now0 })
            val sends = (1..500).map { scope.async { link.input("s$it", blob("m"), 10_000) } }
            val seen = (1..500).map { conn.expect(CrpType.IN, 20_000).int("iseq")!! }
            assertEquals((1L..500L).toList(), seen)
            link.end()
            kotlinx.coroutines.withTimeout(20_000) { assertTrue(sends.all { it.await() is InOutcome.Unknown }) }
        } finally {
            scope.cancel()
        }
    }

    /** The length of the magic and the HELLO at the start of vector 46's c2s stream. */
    private fun helloBytes(): Int =
        com.clauderemote.session.service.crp.codec.Crp.MAGIC.size + CrpGolden.frames(CrpGolden.byNumber("46")).first { it.typeName == "HELLO" }.hex.length / 2

    // ---- what an answer means ---------------------------------------------------------------------------------------

    @Test fun everyStatusHasItsMeaning() = runTest {
        val l = up()
        suspend fun answered(st: String, code: String?): InOutcome {
            val r = async { l.layer.send(server, "claude-server-a", blob("x"), 10_000) }; runCurrent()
            l.conn.inack(l.conn.expect(CrpType.IN).int("iseq")!!, st, code); runCurrent()
            return r.await()
        }
        assertEquals(InOutcome.Applied, answered("applied", null))
        assertEquals(InOutcome.Refused("E_DIALOG"), answered("refused", "E_DIALOG"))
        assertEquals(InOutcome.Refused(""), answered("refused", null))
        assertEquals(InOutcome.Unknown("E_IN_STAYED"), answered("unknown", "E_IN_STAYED"))
        assertEquals(InOutcome.Unknown("dup"), answered("dup", null))
        assertIs<InOutcome.Unknown>(answered("something-new", null))
    }

    @Test fun theEndOfTheConnectionIsUnknownAtOnce() = runTest {
        val l = up()
        val r = async { l.layer.send(server, "claude-server-a", blob("x"), 10_000) }; runCurrent()
        l.conn.expect(CrpType.IN)
        val t = testScheduler.currentTime
        l.conn.eof(); runCurrent()
        assertIs<InOutcome.Unknown>(r.await())
        assertEquals(t, testScheduler.currentTime, "at once")
        assertFalse(l.layer.ready(server))
    }

    @Test fun withoutAnAnswerItIsUnknownAfter25SecondsAndALateOneIsDropped() = runTest {
        val l = up()
        var r: InOutcome? = null
        val t = testScheduler.currentTime
        val job = async { r = l.layer.send(server, "claude-server-a", blob("tajemstvi"), 10_000); testScheduler.currentTime }
        runCurrent()
        l.conn.expect(CrpType.IN)

        repeat(24) { answerPings(l.conn, 1_000) }; assertNull(r, "still waiting after 24 s")
        answerPings(l.conn, 2_000)
        assertIs<InOutcome.Unknown>(r)
        assertEquals(t + 25_000, job.await())
        l.conn.inack(1, "applied"); runCurrent()
        assertIs<CrpState.Up>(l.layer.connection(server)!!.state.value, "a late INACK breaks nothing")
        assertTrue(logs.any { it == "CRP srv-1 in late iseq=1 st=applied" }, logs.toString())
        assertTrue(l.conn.sent.count { it.type == CrpType.IN } == 1, "never sent again")
        assertTrue(logs.none { "tajemstvi" in it }, "no content in the log")
        assertTrue(logs.any { it.startsWith("CRP srv-1 in sid=claude-server-a len=10 result=unknown:timeout ms=25000") }, logs.toString())
    }

    @Test fun aWriteThatBrokeIsUnknownAndOneThatNeverStartedIsNotHanded() = runTest {
        val l = up()
        l.conn.failWrites = true
        assertIs<InOutcome.Unknown>(l.layer.send(server, "claude-server-a", blob("x"), 10_000))

        CrpProcessState.resetForTest()
        val l2 = up()
        l2.conn.hangWrites = true // the first frame sits in the transport, the second waits behind it
        val first = async { l2.layer.send(server, "claude-server-a", blob("one"), 10_000) }; runCurrent()
        val link = l2.layer.connection(server)!!.link()!!
        val second = async { link.input("claude-server-b", blob("two"), 10_000) }; runCurrent()

        l2.conn.eof(); runCurrent();
        assertIs<InOutcome.Unknown>(first.await(), "its bytes were on their way")
        assertEquals(InOutcome.NotHanded, second.await(), "not one byte of it left")
    }
}
