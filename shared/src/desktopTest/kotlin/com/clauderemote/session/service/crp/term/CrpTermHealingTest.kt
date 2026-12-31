package com.clauderemote.session.service.crp.term

import com.clauderemote.session.service.LinkState
import com.clauderemote.session.service.crp.FakeStreamHandler
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpRetryPolicy
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.conn.CrpStreamHandler
import com.clauderemote.session.service.crp.ev.CrpEvSource
import com.clauderemote.session.service.crp.ev.EvConsumer
import com.clauderemote.session.service.crp.ev.EvPhase
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.term.CrdTabs
import com.clauderemote.session.service.term.TermNotice
import com.clauderemote.session.service.term.TermPhase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Batch B7 §5.2–5.4: a lost connection under a terminal, the quick reconnects, and the counters of its own. */
class CrpTermHealingTest {
    @BeforeTest fun fresh() = CrpProcessState.resetForTest()
    @AfterTest fun clean() = CrpProcessState.resetForTest()

    private fun term(body: suspend TestScope.(CrpTermRig) -> Unit) = runTest { CrpTermRig(this).up().let { r -> body(r); r.run() } }

    private fun CrpTermRig.netDown() { transport.value = LinkState.Down; transportGen++; conn.eof(); run() }
    private fun CrpTermRig.netUp() { transport.value = LinkState.Up("test"); run() }

    @Test fun readyIsTheFlagTheConnectionAndTheFeature() = runTest {
        val r = CrpTermRig(this)
        val ready = { r.layer.terminals.ready(r.server) }
        assertFalse(ready())
        r.up()
        assertTrue(ready()); assertEquals(1, r.readies)
        r.flag.value = r.flags(term = false); r.run()
        assertFalse(ready())
        r.flag.value = r.flags(); r.run()
        assertTrue(ready(), "without a new connection"); assertEquals(2, r.readies)
        r.conn.eof(); r.run()
        assertFalse(ready())
        r.pass(6_000)
        assertTrue(r.welcome(with = r.feats - "term.pty"))
        assertFalse(ready()); assertEquals(2, r.readies)
        val t = r.term()
        t.link.shown(true)
        assertEquals(TermPhase.DEAD, t.phase, "the tab goes to SSH")
        assertEquals("", r.types(), "not one new frame without the feature")
    }

    @Test fun keysUnderALostConnectionAreNeverSentLater() = term { r ->
        val t = r.term().live()
        t.link.text("abc"); r.take()
        r.netDown()
        assertEquals(TermPhase.HEALING, t.phase)
        assertEquals(listOf<TermNotice>(TermNotice.Uncertain(3)), t.notices)
        t.link.text("d\r"); t.link.text("\u0003")
        r.pass(2_100)
        assertEquals(TermNotice.NotSent(3, CrdTabs.HEALING, false), t.notices.last())
        r.pass(2_000)
        assertEquals(TermNotice.Healing, t.notices.last())
        r.netUp(); r.pass(600)
        assertTrue(r.welcome())
        assertEquals(TermPhase.LOCKED, t.phase)
        assertEquals("SUB", r.types())
        t.gen = 2; t.o = 0; t.state("attached"); t.out("$ ", painted = true)
        r.pass(3_000)
        assertEquals("ACK", r.types(), "nothing typed before comes back")
    }

    /** N1 in HEALING: what waited for the writer never went out, so it is lost for sure. */
    @Test fun keysThatWaitWhenTheConnectionIsLostAreCounted() = term { r ->
        val t = r.term().live()
        r.conn.writeDelayMs = 300
        t.link.text("a"); r.ts.testScheduler.runCurrent()
        t.link.text("bc")
        r.netDown(); r.pass(2_100)
        assertEquals(setOf(TermNotice.Uncertain(1), TermNotice.NotSent(2, CrdTabs.HEALING, false)), t.notices.toSet())
    }

    /** Without a transport the clock stands: SSH could not connect either. */
    @Test fun anOutageOfAnyLengthHealsWithinASecondOfTheTransport() = term { r ->
        for (outage in listOf(61_000L, 600_000L)) {
            val t = r.term(sid = "s$outage").live()
            r.netDown()
            r.pass(outage)
            assertEquals(TermPhase.HEALING, t.phase, "$outage")
            r.netUp()
            r.pass(500)
            assertTrue(r.welcome(), "an attempt within 500 ms of Up")
            assertEquals(TermPhase.LOCKED, t.phase)
            assertTrue(t.sink.ended.isEmpty())
            t.link.close()
        }
    }

    @Test fun tenSecondsWithATransportButNoConnectionEndIt() = term { r ->
        val t = r.term().live()
        r.conn.eof(); r.run() // crd fell, the transport lives, nobody answers a HELLO
        r.pass(5_000)
        r.transport.value = LinkState.Down; r.pass(60_000); r.netUp()
        assertEquals(TermPhase.HEALING, t.phase)
        r.layer.setForeground(false); r.pass(1_800_000)
        assertEquals(TermPhase.HEALING, t.phase, "nor in the background")
        r.layer.setForeground(true)
        r.pass(4_800)
        assertEquals(TermPhase.HEALING, t.phase)
        r.pass(400)
        assertEquals(TermPhase.DEAD, t.phase)
        assertEquals(listOf<Pair<String?, String?>>(null to null), t.sink.ended)
    }

    /** U4: only what is on the display goes to SSH. */
    @Test fun hiddenTerminalsNoticeNothing() = term { r ->
        val hidden = List(5) { r.term(sid = "h$it").live().also { t -> t.link.shown(false) } }
        val shown = r.term().live()
        r.flag.value = r.flags(term = false); r.run()
        assertEquals(TermPhase.DEAD, shown.phase)
        assertEquals("UNSUB", r.types().substringAfterLast(" "))
        r.conn.eof(); r.pass(30_000)
        for (t in hidden) { assertEquals(TermPhase.IDLE, t.phase); assertTrue(t.sink.ended.isEmpty()) }
        assertEquals(1, shown.sink.ended.size)
    }

    @Test fun aConnectionThatIsOffEndsItAndAReleasedLayerSaysNothing() = term { r ->
        val t = r.term().live()
        r.conn.frame(CrpType.BYE, buildJsonObject { put("code", "E_OFF") }); r.run()
        assertEquals(TermPhase.DEAD, t.phase, "crd.off: no waiting")
        val q = CrpTermRig(this)
        q.up()
        val u = q.term().live()
        q.layer.close(); q.pass(3_000)
        assertTrue(u.sink.ended.isEmpty())
    }

    @Test fun switchingCrdOffEndsItAtOnce() = term { r ->
        val t = r.term().live()
        r.flag.value = r.flags(crd = false); r.run()
        assertEquals(TermPhase.DEAD, t.phase)
    }

    // ---- reconnects ----

    @Test fun theQuickStepsAreOnlyForATerminalOnTheDisplay() {
        val p = CrpRetryPolicy(Random(1))
        fun next(cause: CrpCause, terminal: Boolean = true, upMs: Long = 0, now: Long = 0) =
            assertIs<CrpRetryPolicy.Decision.Retry>(p.decide(cause, 3_000, now, true, upMs, terminal))
        assertTrue(next(CrpCause.EOF).let { it.quick && it.delayMs in 0..500 })
        assertEquals(listOf(1_000L, 2_000L, 4_000L), listOf(CrpCause.TIMEOUT, CrpCause.NO_CHANNEL, CrpCause.TERM_SILENT).map { next(it).delayMs })
        assertEquals(CrpRetryPolicy.Decision.Retry(5_000), next(CrpCause.EOF), "then as ever")
        assertEquals(10_000, next(CrpCause.EOF, upMs = 9_999).delayMs)
        assertTrue(next(CrpCause.EOF, upMs = 10_000).quick)
        p.terminalFresh()
        assertFalse(next(CrpCause.EOF, terminal = false).quick)
        assertTrue(next(CrpCause.SHUTDOWN).let { !it.quick && it.delayMs in 3_000..4_500 }, "the daemon's own wait")
        assertEquals(0, p.strikes(0))
    }

    @Test fun terminalAttemptsHaveACapOfTheirOwn() {
        val p = CrpRetryPolicy(Random(1))
        repeat(19) { p.onAttempt(0, terminal = true) }
        assertTrue((p.decide(CrpCause.EOF, null, 1, true, 0, true) as CrpRetryPolicy.Decision.Retry).quick)
        assertEquals(CrpRetryPolicy.Decision.Retry(5_000), p.decide(CrpCause.EOF, null, 1, true), "they do not fill the other cap")
        p.onAttempt(1, terminal = true)
        assertEquals(CrpRetryPolicy.Decision.Retry(300_000), p.decide(CrpCause.EOF, null, 2, true, 0, true))
        val q = CrpRetryPolicy(Random(1))
        repeat(6) { q.onAttempt(0) }
        assertEquals(CrpRetryPolicy.Decision.Retry(300_000), q.decide(CrpCause.EOF, null, 1, true))
        assertTrue((q.decide(CrpCause.EOF, null, 1, true, 0, true) as CrpRetryPolicy.Decision.Retry).quick)
    }

    /** The quick steps are used up and the next attempt is seconds away: a transport that comes back does not wait for it. */
    @Test fun theTransportComingBackCutsTheWait() = term { r ->
        val t = r.term().live()
        r.fake.failOpens = 5 // after 0–500 ms, 1, 2 and 4 s, then 5 s
        r.conn.eof(); r.pass(8_000)
        assertEquals(1, r.fake.failOpens)
        r.fake.failOpens = 0
        r.transport.value = LinkState.Down; r.pass(500)
        assertFalse(r.welcome())
        r.netUp(); r.pass(600)
        assertTrue(r.welcome())
        assertEquals(TermPhase.LOCKED, t.phase)
    }

    /** Back in the foreground the terminal does not wait out the background's five minutes. */
    @Test fun theForegroundCutsTheWait() = term { r ->
        val t = r.term().live()
        r.fake.failOpens = 1_000
        r.layer.setForeground(false)
        r.conn.eof(); r.pass(1_800_000)
        r.fake.failOpens = 0
        r.pass(1_000)
        assertFalse(r.welcome(), "the next attempt is far away")
        r.layer.setForeground(true); r.pass(600)
        assertTrue(r.welcome())
        assertEquals(TermPhase.LOCKED, t.phase)
    }

    // ---- the liveness ----

    @Test fun withATerminalTheConnectionIsAskedEveryFiveSecondsAndDeadAfterFifteen() = term { r ->
        val c = r.conn
        fun pings() = c.sent.count { it.type == CrpType.PING && it.int("t")!! >= 0 }
        r.pass(14_000)
        assertEquals(0, pings(), "without one as ever")
        val t = r.term().live()
        val before = pings()
        r.pass(30_000)
        assertTrue(pings() - before in 4..7, "${pings() - before}")
        assertTrue(c.sent.none { it.type == CrpType.STATE }, "the daemon is told nothing else")
        r.layer.setForeground(false); r.run()
        val hidden = pings()
        r.pass(30_000)
        assertTrue(pings() - hidden <= 1, "none of it in the background")
        r.layer.setForeground(true); r.run()
        r.alive = false
        t.out("last")
        r.pass(6_900)
        assertFalse(TermNotice.Checking in t.notices)
        r.pass(2_000)
        assertTrue(TermNotice.Checking in t.notices)
        assertEquals(TermPhase.LIVE, t.phase)
        r.pass(8_200)
        assertEquals(TermPhase.HEALING, t.phase)
        assertTrue(r.logs.any { "fallback cause=term-silent" in it }, "${r.logs}")
        assertEquals(0, CrpProcessState.policy(r.server).strikes(r.time), "no strike")
    }

    /** The terminal comes up after 14 quiet seconds: the shorter limit does not reach back. */
    @Test fun theShorterLimitCountsFromTheMomentTheTerminalIsShown() = term { r ->
        r.pass(14_500)
        r.alive = false
        val t = r.term()
        t.link.shown(true)
        r.pass(13_000)
        assertIs<CrpState.Up>(r.layer.connection(r.server)!!.state.value)
        r.pass(5_000)
        assertFalse(r.layer.connection(r.server)!!.state.value is CrpState.Up)
    }

    @Test fun threeSilencesInTenMinutesBringTheNormalPingBack() {
        val p = CrpRetryPolicy(Random(1))
        for (at in listOf(0L, 100_000L)) p.decide(CrpCause.TERM_SILENT, null, at, true, 0, true)
        assertFalse(p.termPingSlow(100_000))
        p.decide(CrpCause.TERM_SILENT, null, 200_000, true, 0, true)
        assertTrue(p.termPingSlow(200_000) && p.termPingSlow(799_999))
        assertFalse(p.termPingSlow(800_000))
    }

    @Test fun inTheSlowStretchTheConnectionIsDeadAsWithoutATerminal() = term { r ->
        val p = CrpProcessState.policy(r.server)
        repeat(3) { p.decide(CrpCause.TERM_SILENT, null, r.time, true, 0, true) }
        r.term().live()
        r.alive = false
        r.pass(25_000)
        assertIs<CrpState.Up>(r.layer.connection(r.server)!!.state.value)
        r.pass(16_000)
        assertTrue(r.logs.any { "fallback cause=hung" in it }, "${r.logs}")
    }

    /** A write that stalls closes the whole exec transport: a terminal does not shorten that limit. */
    @Test fun aStalledWriteKeepsItsLongLimit() = term { r ->
        val t = r.term().live()
        r.conn.hangWrites = true
        t.link.text("a"); r.run()
        repeat(14) { r.pass(2_000); r.conn.frame(CrpType.PONG, buildJsonObject { put("t", 1) }) }
        assertIs<CrpState.Up>(r.layer.connection(r.server)!!.state.value)
        r.pass(5_000)
        assertTrue(r.logs.any { "code=write-stall" in it }, "${r.logs}")
    }

    // ---- the counters ----

    private class Ev(val h: FakeStreamHandler, override val serverId: String = "srv-1") : CrpEvSource, CrpStreamHandler by h {
        override val phase = MutableStateFlow<EvPhase>(EvPhase.Closed)
        override fun open(consumer: EvConsumer) {}
        override fun close() {}
    }

    @Test fun sevenNetworkFallsCostNeitherTheTerminalNorTheStreams() = runTest {
        val ev = FakeStreamHandler("ev", listOf("ev"))
        val r = CrpTermRig(this, evFactory = { Ev(ev) })
        r.flag.value = r.flags(ev = true)
        r.up()
        val t = r.term().live()
        repeat(7) {
            r.netDown(); r.pass(5_000); r.netUp(); r.pass(500)
            assertTrue(r.welcome(), "fall $it: no wait of five minutes"); assertEquals(TermPhase.LOCKED, t.phase, "$it ${r.logs}")
            t.attached(); t.out("$ ", painted = true)
            assertEquals(TermPhase.LIVE, t.phase, "fall $it")
            r.pass(20_000)
        }
        assertFalse(CrpProcessState.streamsOff(r.server))
        assertFalse(CrpProcessState.termOff(r.server, r.time))
        assertEquals(8, ev.ups.size)
        assertEquals(0, CrpProcessState.policy(r.server).strikes(r.time))
    }

    @Test fun fiveLossesUnderALiveTransportPutTheTerminalsOnStageAForHalfAnHour() = term { r ->
        val t = r.term().live()
        repeat(5) {
            assertTrue(r.layer.terminals.ready(r.server), "loss $it")
            r.conn.eof(); r.pass(600)
            assertTrue(r.welcome(), "loss $it")
            if (it < 4) { t.attached(); t.out("$ ", painted = true); r.pass(11_000) }
        }
        assertEquals(TermPhase.DEAD, t.phase)
        assertFalse(r.layer.terminals.ready(r.server))
        assertIs<CrpState.Up>(r.layer.connection(r.server)!!.state.value, "chat stays on crd")
        assertTrue(r.logs.any { it.endsWith("term off cause=flaps") }, "${r.logs}")
        assertFalse(CrpProcessState.streamsOff(r.server))
        assertTrue(CrpProcessState.termOff(r.server, r.time + 1_780_000))
        assertFalse(CrpProcessState.termOff(r.server, r.time + 1_800_000))
    }

    /** What a quick retry made and what fell again at once is no flap of the streams, even when the terminal has left meanwhile. */
    @Test fun aQuickAttemptThatFallsAtOnceIsNoFlap() = runTest {
        val ev = FakeStreamHandler("ev", listOf("ev"))
        val r = CrpTermRig(this, evFactory = { Ev(ev) })
        r.flag.value = r.flags(ev = true)
        r.up()
        repeat(6) { // as many as switch the streams off
            val t = r.term(sid = "s$it").live()
            r.transportGen++
            r.conn.eof(); r.pass(600)
            assertTrue(r.welcome(), "$it")
            t.link.close(); r.run()
            r.conn.eof(); r.run()
            if (it == 5) return@repeat
            var n = 0
            while (!r.welcome()) { r.pass(500); check(++n < 60) { "$it" } }
            r.pass(61_000)
        }
        assertFalse(CrpProcessState.streamsOff(r.server))
    }
}
