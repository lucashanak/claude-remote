package com.clauderemote.session.service

import com.clauderemote.model.SessionActivity
import com.jcraft.jsch.WatcherScriptedExecChannel
import java.lang.management.ManagementFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * B2b K2 (D18): the seam between the roads that bring event lines and the one owner of the live state. Part one drives
 * [WatcherEventSink] alone over a recording [WatcherOps] (class b: new API, killed by the named mutants in the evidence);
 * part two drives the real service through [WatcherK1Harness] (the same fake channel as K1; class a1 where the evidence says
 * so: red by assertion on the round-1 tree).
 */
class EventSinkSeamTest {
    private var rig: WatcherK1Harness? = null

    @AfterTest fun tearDown() { rig?.close(); rig = null }

    // ---------------------------------------------------------------- the sink alone

    private class Ops : WatcherOps {
        val calls = CopyOnWriteArrayList<String>()
        val inFlight = AtomicInteger()
        val maxInFlight = AtomicInteger()
        @Volatile var dispatchDelayMs = 0L
        private fun enter(what: String) {
            val n = inFlight.incrementAndGet()
            maxInFlight.accumulateAndGet(n) { a, b -> maxOf(a, b) }
            if (dispatchDelayMs > 0) Thread.sleep(dispatchDelayMs)
            calls += what
            inFlight.decrementAndGet()
        }
        override fun stopMarker(line: String, skewMs: Long?) = enter("stop skew=$skewMs $line")
        override fun hookEvent(line: String, skewMs: Long, errMs: Long, path: EvPath) = enter("hook skew=$skewMs err=$errMs $line")
        override fun forgetLine(line: String, skewMs: Long) = enter("forget skew=$skewMs $line")
        override fun jarvisLine(line: String, skewMs: Long) = enter("jarvis skew=$skewMs $line")
        /** Each transition as `owner <path|null> live=<b> jarvis=<b>`. */
        override fun applyOwner(owner: EvPath?, live: Boolean, jarvisUp: Boolean) { calls += "owner $owner live=$live jarvis=$jarvisUp" }
        override fun runEffects() {}
        fun dispatched() = calls.filter { !it.startsWith("owner ") }
        fun transitions() = calls.filter { it.startsWith("owner ") }
    }

    private val hook = "claude-remote-ev work ${java.util.Base64.getEncoder().encodeToString("t".toByteArray())} 5 1"
    private val stop = "claude-remote-notify t 100"
    private val forget = "[2026-12-10T10:00:00Z] forget: t"
    private val jarvis = "claude-remote-jarvis hb 5"
    private fun bytes(s: String) = s.toByteArray()

    @Test fun twoRoadsAreOneSerializedConsumer() {
        val ops = Ops().also { it.dispatchDelayMs = 40 }
        val sink = WatcherEventSink(ops)
        sink.onLive("s", EvPath.STAGE_A, 1, true); sink.onLive("s", EvPath.CRP, 1, true)
        val ts = listOf(EvPath.STAGE_A, EvPath.CRP).map { p -> Thread { repeat(5) { sink.onLine("s", p, 1, null, bytes(hook)) } } }
        ts.forEach { it.start() }; ts.forEach { it.join() }
        assertEquals(1, ops.maxInFlight.get(), "never two dispatches at once")
        assertEquals(10, ops.calls.count { it.startsWith("hook") })
    }

    @Test fun theClockAndHooksDecisionBelongToOnePathAndOneAttempt() {
        val ops = Ops(); val sink = WatcherEventSink(ops)
        sink.onLive("s", EvPath.STAGE_A, 1, true); sink.onClock("s", EvPath.STAGE_A, 1, 3_600_000, 3_000)
        sink.onLive("s", EvPath.CRP, 1, true)
        sink.onLine("s", EvPath.STAGE_A, 1, null, bytes(hook))
        sink.onLine("s", EvPath.CRP, 1, "events", bytes(hook))
        assertEquals(listOf("hook skew=3600000 err=3000 $hook", "hook skew=0 err=1000 $hook"), ops.calls.filter { it.startsWith("hook") })
        // a new attempt of the same path starts without the old clock; the old attempt's late calls are nothing
        ops.calls.clear()
        sink.onLive("s", EvPath.STAGE_A, 2, true)
        sink.onClock("s", EvPath.STAGE_A, 1, 9, 9)
        sink.onLine("s", EvPath.STAGE_A, 1, null, bytes(hook))
        sink.onLine("s", EvPath.STAGE_A, 2, null, bytes(hook))
        assertEquals(listOf("hook skew=0 err=1000 $hook"), ops.calls.filter { it.startsWith("hook") })
    }

    /** RTBA-4 (killed by RT-M11 "hooksOn shared across paths"): the hooks decision is the road's and the attempt's own. */
    @Test fun hooksOnIsPerRoadAndPerAttempt() {
        fun kinds(ops: Ops) = ops.dispatched().map { it.substringBefore(" ") }
        val ops = Ops(); val sink = WatcherEventSink(ops)
        sink.onLive("s", EvPath.STAGE_A, 1, true, hooksOn = false)
        sink.onLive("s", EvPath.CRP, 1, true, hooksOn = true)
        sink.onLine("s", EvPath.CRP, 1, "events", bytes(hook))
        sink.onSplitLine("s", EvPath.STAGE_A, 1, hook)
        assertEquals(listOf("hook"), kinds(ops), "CRP with hooks on dispatches the hook line, Stage A with hooks off does not")
        ops.calls.clear()
        // the other way round
        sink.onLive("s", EvPath.STAGE_A, 2, true, hooksOn = true)
        sink.onLive("s", EvPath.CRP, 2, true, hooksOn = false)
        sink.onLine("s", EvPath.CRP, 2, "events", bytes(hook))
        sink.onSplitLine("s", EvPath.STAGE_A, 2, hook)
        assertEquals(listOf("hook"), kinds(ops), "a new attempt of each road took its own decision")
        ops.calls.clear()
        sink.onLine("s", EvPath.CRP, 2, "notify", bytes(stop))
        sink.onSplitLine("s", EvPath.STAGE_A, 2, stop)
        assertEquals(listOf("stop", "stop"), kinds(ops), "the Stop marker passes either way")
    }

    @Test fun hooksOffDropsEverythingButNotifyAndLegacyBeforeTheDispatchAndUnknownSourcesAlways() {
        val ops = Ops(); val sink = WatcherEventSink(ops)
        sink.setOwner(EvPath.CRP)                                  // CRP owns by the hand-over (W5)
        sink.onLive("s", EvPath.CRP, 1, true, hooksOn = false)
        sink.onLine("s", EvPath.CRP, 1, "events", bytes(hook))
        sink.onLine("s", EvPath.CRP, 1, "forget", bytes(forget))
        sink.onLine("s", EvPath.CRP, 1, "jarvis", bytes(jarvis))
        sink.onLine("s", EvPath.CRP, 1, "bogus", bytes(stop))
        // a Stop marker under a src that is not notify/legacy is dropped before the dispatch, though its prefix would be understood
        for (src in listOf("events", "forget", "jarvis")) sink.onLine("s", EvPath.CRP, 1, src, bytes(stop))
        assertEquals(emptyList(), ops.dispatched())
        sink.onLine("s", EvPath.CRP, 1, "notify", bytes(stop))
        sink.onLine("s", EvPath.CRP, 1, "legacy", bytes(stop))
        assertEquals(2, ops.calls.count { it.startsWith("stop") })
        assertEquals(listOf("owner CRP live=false jarvis=false", "owner CRP live=true jarvis=false"), ops.transitions(), "no Jarvis with hooks off")
        // RTBA-6 (killed by RT-M5): an unknown src is dropped with hooks ON too, whatever its line
        val on = Ops(); val s2 = WatcherEventSink(on)
        s2.onLive("s", EvPath.CRP, 1, true, hooksOn = true)
        for (l in listOf(hook, stop, forget, jarvis)) s2.onLine("s", EvPath.CRP, 1, "bogus", bytes(l))
        assertEquals(emptyList(), on.dispatched())
        assertEquals(4L, s2.unknownSrcDropped)
    }

    /** RABA-7 / RKBA-4 (killed by "no cap on the unknown-src set"): bounded memory and log, cleaned words. */
    @Test fun unknownSourcesAreBoundedAndLoggedAsCleanWords() {
        val logs = CopyOnWriteArrayList<String>()
        val ops = Ops(); val sink = WatcherEventSink(ops, log = { logs += it })
        sink.onLive("s", EvPath.CRP, 1, true)
        repeat(20_000) { i -> sink.onLine("s", EvPath.CRP, 1, "src-$i\n‮evil", bytes(hook)) }
        assertEquals(emptyList(), ops.dispatched())
        assertEquals(20_000L, sink.unknownSrcDropped)
        assertTrue(logs.size <= WatcherEventSink.UNKNOWN_SRC_MAX + 1, "${logs.size} log lines")
        assertTrue(logs.none { '\n' in it || '‮' in it }, "a wire word reaches the log cleaned: ${logs.first()}")
        val set = WatcherEventSink::class.java.getDeclaredField("unknownSrcLogged").also { it.isAccessible = true }.get(sink) as Set<*>
        assertTrue(set.size <= WatcherEventSink.UNKNOWN_SRC_MAX, "remembered ${set.size}")
    }

    /** BAc9 (RKBAb-6; killed by "the raw src is remembered"): the remembered unknown sources are cleaned words, not frames. */
    @Test fun theRememberedUnknownSourcesAreWordsNotWireStrings() {
        val sink = WatcherEventSink(Ops(), log = {})
        sink.onLive("s", EvPath.CRP, 1, true)
        repeat(20_000) { i -> sink.onLine("s", EvPath.CRP, 1, "$i-" + "x".repeat(1_024), bytes(hook)) }
        val set = WatcherEventSink::class.java.getDeclaredField("unknownSrcLogged").also { it.isAccessible = true }.get(sink) as Set<*>
        assertTrue(set.isNotEmpty())
        val longest = set.maxOf { (it as String).length }
        assertTrue(longest <= com.clauderemote.session.service.crp.conn.CrpLog.WORD_MAX, "a remembered src of $longest chars")
    }

    /** BAc13 N02 (W3; killed by "a failing effect escapes drain" and "only Exception"): a failing effect stops nothing. */
    @Test fun aFailingEffectDoesNotStopTheQueue() {
        val q = EffectQueue(); val ran = CopyOnWriteArrayList<Int>()
        q.post { throw IllegalStateException("boom") }; q.post { ran += 1 }
        q.post { throw NotImplementedError("boom") }; q.post { ran += 2 }
        q.post { throw kotlinx.coroutines.CancellationException("foreign") }; q.post { ran += 3 }
        q.drain()
        assertEquals(listOf(1, 2, 3), ran.toList())
    }

    /** BAc13 N01 (killed by "drain without a single runner"): one caller at a time, in order. */
    @Test fun aSecondDrainLeavesItsEffectToTheRunningOne() {
        val q = EffectQueue(); val ran = CopyOnWriteArrayList<Int>()
        val inFirst = CountDownLatch(1); val release = CountDownLatch(1)
        q.post { inFirst.countDown(); release.await(5, TimeUnit.SECONDS); ran += 1 }
        val t = Thread { q.drain() }.also { it.isDaemon = true; it.start() }
        assertTrue(inFirst.await(5, TimeUnit.SECONDS))
        q.post { ran += 2 }
        q.drain()
        val early = ran.toList()
        release.countDown(); t.join(5_000)
        assertEquals(emptyList(), early, "the second caller ran an effect while the first was running one")
        assertEquals(listOf(1, 2), ran.toList())
    }

    @Test fun theLineDecidesByPrefixNotBySrc() {
        val ops = Ops(); val sink = WatcherEventSink(ops)
        sink.onLive("s", EvPath.CRP, 1, true)
        sink.onLine("s", EvPath.CRP, 1, "notify", bytes(hook))   // a wrong src does not re-route a hook line
        assertEquals(listOf("hook skew=0 err=1000 $hook"), ops.dispatched())

        // and the other way round: every src of the wire carries every kind of line, each goes where its PREFIX says
        val ops2 = Ops(); val sink2 = WatcherEventSink(ops2)
        sink2.onLive("s", EvPath.CRP, 1, true)
        for (src in listOf("events", "notify", "legacy", "forget", "jarvis")) {
            for (l in listOf(hook, stop, forget, jarvis)) sink2.onLine("s", EvPath.CRP, 1, src, bytes(l))
        }
        val kinds = ops2.dispatched().map { it.substringBefore(" ") }
        assertEquals(List(5) { listOf("hook", "stop", "forget", "jarvis") }.flatten(), kinds)
    }

    @Test fun carriageReturnsAndBadUtf8SplitAndDecodeLikeReadLineForEveryPrefix() {
        val ops = Ops(); val sink = WatcherEventSink(ops)
        sink.onLive("s", EvPath.CRP, 1, true)
        val blob = (hook + "\r\n" + forget + "\r" + jarvis + "\n").toByteArray() +
            "claude-remote-notify na".toByteArray() + byteArrayOf(0xFF.toByte()) + "me 100".toByteArray()
        sink.onLine("s", EvPath.CRP, 1, null, blob)
        val d = ops.dispatched()
        assertEquals(4, d.size, "$d")
        assertTrue(d[0].startsWith("hook") && d[1].startsWith("forget") && d[2].startsWith("jarvis"))
        assertTrue(d[3].startsWith("stop") && d[3].contains("na�me 100"), d[3])
    }

    /** RKBA-2 / RABA-3 (killed by "Jarvis by the edge from owner == null"): Jarvis follows the owner's STATE. */
    @Test fun ownershipAndJarvisFollowTheOwnersState() {
        val ops = Ops(); val sink = WatcherEventSink(ops)
        sink.onLive("s", EvPath.STAGE_A, 1, true)
        sink.onLive("s", EvPath.CRP, 1, true, hooksOn = false)    // up, but never takes the state from the other road
        assertEquals(listOf("owner STAGE_A live=true jarvis=true"), ops.transitions())
        sink.setOwner(EvPath.CRP)                                  // the hand-over: the new owner's hooks off ⇒ Jarvis off
        sink.setOwner(EvPath.STAGE_A)                              // and back
        sink.onLive("s", EvPath.STAGE_A, 1, false)                 // the owner's road ends while CRP is up ⇒ nobody (W5)
        sink.onLive("s", EvPath.CRP, 1, false)
        sink.setOwner(EvPath.STAGE_A)                              // handed to a road that is not up: owner, not live
        sink.onLive("s", EvPath.STAGE_A, 2, true)                  // its up makes it live, Jarvis on
        assertEquals(listOf(
            "owner STAGE_A live=true jarvis=true",
            "owner CRP live=true jarvis=false",
            "owner STAGE_A live=true jarvis=true",
            "owner null live=false jarvis=false",
            "owner STAGE_A live=false jarvis=false",
            "owner STAGE_A live=true jarvis=true",
        ), ops.transitions())
    }

    /**
     * V2 / BA2 (killed by "effects under the sink's monitor"): the posted effects (Jarvis) run after the sink let its monitor go,
     * on every transition — an up, the owner's end, a hand-over — so Jarvis' lock is never taken under the sink's.
     */
    @Test fun theEffectsRunAfterTheSinksMonitor() {
        val held = CopyOnWriteArrayList<Boolean>()
        lateinit var sink: WatcherEventSink
        val ops = object : WatcherOps by Ops() {
            override fun runEffects() { held += Thread.holdsLock(sink) }
        }
        sink = WatcherEventSink(ops)
        sink.onLive("s", EvPath.STAGE_A, 1, true)
        sink.onLive("s", EvPath.CRP, 1, true)
        sink.setOwner(EvPath.CRP)
        sink.setOwner(null)
        sink.onLive("s", EvPath.CRP, 1, false)
        assertEquals(5, held.size, "every transition runs the effects: $held")
        assertEquals(listOf(false, false, false, false, false), held.toList(), "effects ran under the sink's monitor")
    }

    /** RT-M10 at the sink: Stage A's up never takes a state CRP owns, a new attempt neither. */
    @Test fun anUpNeverTakesTheStateFromTheOwner() {
        val ops = Ops(); val sink = WatcherEventSink(ops)
        sink.setOwner(EvPath.CRP)
        sink.onLive("s", EvPath.CRP, 1, true)
        sink.onLive("s", EvPath.STAGE_A, 1, true)
        sink.onLive("s", EvPath.STAGE_A, 1, false); sink.onLive("s", EvPath.STAGE_A, 2, true)
        assertEquals(listOf("owner CRP live=false jarvis=false", "owner CRP live=true jarvis=true"), ops.transitions())
    }

    /**
     * BAc2 (W5 b. 1; killed by "owner == null lets CRP take the state" and "the owner's end hands the state to CRP"): CRP's
     * road gets the state only by the hand-over — not because nobody owns it, not as the owner's substitute — while Stage A
     * takes it when nobody owns it and is the substitute when CRP's road ends.
     */
    @Test fun crpTakesTheStateOnlyByAHandOver() {
        val ops = Ops(); val sink = WatcherEventSink(ops)
        sink.onLive("s", EvPath.CRP, 1, true)                      // CRP's backlog, nobody owns
        assertEquals(emptyList(), ops.transitions(), "CRP's up took a state nobody owned")
        sink.onLive("s", EvPath.STAGE_A, 1, true)                  // Stage A's up takes it
        sink.onLive("s", EvPath.STAGE_A, 1, false)                 // Stage A's end while CRP is up: nobody, not CRP
        sink.onLive("s", EvPath.STAGE_A, 2, true)
        sink.setOwner(EvPath.CRP)                                  // the hand-over after Live
        sink.onLive("s", EvPath.CRP, 1, false)                     // CRP's end while Stage A is up: Stage A (RABA-5)
        assertEquals(listOf(
            "owner STAGE_A live=true jarvis=true",
            "owner null live=false jarvis=false",
            "owner STAGE_A live=true jarvis=true",
            "owner CRP live=true jarvis=true",
            "owner STAGE_A live=true jarvis=true",
        ), ops.transitions())
    }

    @Test fun onlyTheCurrentAttemptOfAPathCanTakeItDown() {
        val logs = CopyOnWriteArrayList<String>()
        val ops = Ops(); val sink = WatcherEventSink(ops, log = { logs += it })
        sink.onLive("s", EvPath.STAGE_A, 3, true)
        sink.onLive("s", EvPath.STAGE_A, 2, false)           // an older attempt's late end
        sink.onLive("s", EvPath.STAGE_A, 4, false)           // RTBA-8 (RT-M9): the end of a newer attempt that never came up
        assertEquals(1, ops.transitions().size, "${ops.transitions()}")
        sink.onLive("s", EvPath.STAGE_A, 3, false); sink.onLive("s", EvPath.STAGE_A, 3, false)
        assertEquals(1, ops.calls.count { it == "owner null live=false jarvis=false" }, "ends once")
        // RABA-6: attempts only grow; a road numbered again from below is refused with ONE log line per series
        sink.onLive("s", EvPath.STAGE_A, 2, true); sink.onLive("s", EvPath.STAGE_A, 1, true); sink.onLive("s", EvPath.STAGE_A, 3, true)
        assertEquals(2, ops.transitions().size)
        assertEquals(1, logs.count { "refused" in it }, "$logs")
        sink.onSplitLine("s", EvPath.STAGE_A, 2, stop)
        assertEquals(emptyList(), ops.dispatched(), "the refused road's lines go nowhere")
        sink.onLive("s", EvPath.STAGE_A, 5, true); sink.onLive("s", EvPath.STAGE_A, 5, false); sink.onLive("s", EvPath.STAGE_A, 4, true)
        assertEquals(2, logs.count { "refused" in it }, "a new series is logged again")
    }

    /** RTBA-5 (killed by RT-M2): what an attempt says after its end goes nowhere — CRP's late frames after `Down`. */
    @Test fun linesAndClocksOfAnEndedAttemptAreDropped() {
        val ops = Ops(); val sink = WatcherEventSink(ops)
        sink.onLive("s", EvPath.CRP, 1, true)
        sink.onLive("s", EvPath.CRP, 1, false)
        sink.onClock("s", EvPath.CRP, 1, 7_000, 7)
        sink.onLine("s", EvPath.CRP, 1, "events", bytes(hook))
        sink.onLine("s", EvPath.CRP, 1, "notify", bytes(stop))
        assertEquals(emptyList(), ops.dispatched())
        sink.onLive("s", EvPath.CRP, 2, true)
        sink.onLine("s", EvPath.CRP, 2, "events", bytes(hook))
        assertEquals(listOf("hook skew=0 err=1000 $hook"), ops.dispatched(), "the ended attempt's clock did not reach the next one")
    }

    // ---------------------------------------------------------------- the real service

    private fun harness(
        newChannel: ((Int) -> WatcherScriptedExecChannel)? = null,
        sessions: List<Pair<String, String>> = listOf("sess-1" to "claude-server-k1"),
        hooksOn: Boolean = true,
        wallClock: () -> Long = { System.currentTimeMillis() },
    ) = WatcherK1Harness(hooksOn = hooksOn, sessions = sessions, newChannel = newChannel, wallClock = wallClock).also { rig = it }

    private fun nowMs() = System.currentTimeMillis()

    /** CRP's road up on [attempt] and handed the state (what K4 does at `Live`). */
    private fun crpOwns(h: WatcherK1Harness, attempt: Long = 1, hooksOn: Boolean = true) {
        h.service.evSink(h.serverId)!!.onLive(h.serverId, EvPath.CRP, attempt, true, hooksOn)
        h.service.setEvOwner(h.serverId, EvPath.CRP)
    }

    @Test fun theSameLineThroughTheSinkGivesTheResultOfTheLoop() {
        fun outcome(viaSink: Boolean): Pair<List<Pair<String, SessionActivity>>, List<String>> {
            val h = harness(); h.start(); val ch = h.channel()
            val t = nowMs()
            val perm = h.hookLine("perm", t - 3_600_000 - 100, extra = "Bash")           // server clock an hour behind
            if (viaSink) {
                val sink = h.service.evSink(h.serverId)!!
                sink.onLive(h.serverId, EvPath.CRP, 1, true)
                sink.onClock(h.serverId, EvPath.CRP, 1, 3_600_000, 1_100)
                sink.onLine(h.serverId, EvPath.CRP, 1, "events", perm.toByteArray())
            } else {
                ch.feed(h.clockLine(t / 1000 - 3_600) + "\n"); ch.feed(perm + "\n")
            }
            h.waitUntil(5_000, "the alert") { "notify claude-server-k1 perm" in h.hookCalls }
            return h.activity.toList() to h.hookCalls.toList()
        }
        val loop = outcome(false); rig?.close()
        val sink = outcome(true)
        assertEquals(loop, sink)
        assertEquals(SessionActivity.APPROVAL_NEEDED, loop.first.single().second)
    }

    @Test fun anEndedStageAChannelDoesNotTouchTheLiveStateOnceCrpOwnsIt() {
        val h = harness(); h.start(); val ch = h.channel()
        h.waitUntil(2_000, "live") { h.active() == setOf("sess-1") }
        assertEquals(EvPath.STAGE_A, h.service.evOwner(h.serverId))
        crpOwns(h)
        assertEquals(EvPath.CRP, h.service.evOwner(h.serverId))
        ch.endStream()
        h.waitUntil(2_000, "the old channel closed") { ch.disconnectThreads.isNotEmpty() }
        h.stays(300, "the end of the old road changing what CRP owns") { h.active() != setOf("sess-1") || !h.jarvisWatcherUp() }
        assertEquals(EvPath.CRP, h.service.evOwner(h.serverId))
    }

    /** RKBA-3 / RABA-1 (a1, P3/P2b; killed by "no owner check in the loop"): no Stage A reconnect while CRP owns the state. */
    @Test fun noStageAReconnectWhileCrpOwns() {
        val h = harness(); h.start(); val ch = h.channel()
        h.waitUntil(2_000, "live") { h.active() == setOf("sess-1") }
        crpOwns(h)
        ch.endStream()                                   // Stage A's tail dies on its own before anyone stopped it
        h.stays(7_000, "a new Stage A channel opened while CRP owns the state (backoff is 5 s)") { h.channels.size > 1 }
        assertEquals(EvPath.CRP, h.service.evOwner(h.serverId))
    }

    /**
     * V6 / BA3 (killed by "no owner check at the top of an attempt"): CRP takes the state DURING Stage A's backoff — the check
     * before the backoff saw nobody owning it — so the next attempt must not even open a channel (the check after `connect`
     * would close it, but the open, its LONG permit and its `tail` would already have happened).
     */
    @Test fun anAttemptAfterTheBackoffOpensNothingOnceCrpTookTheStateMeanwhile() {
        val h = harness(); h.start(); val ch = h.channel()
        h.waitUntil(2_000, "live") { h.active() == setOf("sess-1") }
        ch.endStream()
        h.waitUntil(3_000, "Stage A's road ended, nobody owns") { h.service.evOwner(h.serverId) == null && h.active().isEmpty() }
        crpOwns(h)                                       // within the 5 s backoff
        h.stays(7_000, "a Stage A channel opened after the backoff while CRP owns the state") { h.channels.size > 1 }
        assertEquals(EvPath.CRP, h.service.evOwner(h.serverId))
    }

    /**
     * V6 / BA3 (killed by "no owner check before the backoff"): a Stage A road that ends under CRP ends its loop at once, not
     * after a backoff — so a hand-back right after it starts a fresh reader at once (attempt 0: no bootstrap repair, KBH-10)
     * instead of finding the old job asleep and waiting 5 s for it to wake up as a "reconnect".
     */
    @Test fun aStageAEndUnderCrpEndsItsLoopAtOnceSoAHandBackStartsAFreshReader() {
        val h = harness(); h.start(); val ch = h.channel()
        h.waitUntil(2_000, "live") { h.active() == setOf("sess-1") }
        crpOwns(h)
        ch.endStream()
        h.waitUntil(2_000, "the old channel closed") { ch.disconnectsDone.get() > 0 }
        Thread.sleep(300)                                // the loop's own end after its finally
        h.service.evSink(h.serverId)!!.onLive(h.serverId, EvPath.CRP, 1, false)   // CRP's road ends
        h.service.setEvOwner(h.serverId, EvPath.STAGE_A)                         // K4 hands the state back
        h.channel(1, ms = 3_000)
        h.waitUntil(2_000, "Stage A live again") { h.active() == setOf("sess-1") }
        assertEquals(emptyList(), h.bootstrapCalls.toList(), "a fresh reader, not a reconnect that repairs the bootstrap")
    }

    /** RTBA-2 (a1; killed by "no owner check after connect" and RT-M10): an open that lands under CRP publishes nothing. */
    @Test fun anOpenThatLandsWhileCrpOwnsIsClosedAndChangesNothing() {
        val gate = CountDownLatch(1)
        val h = harness(newChannel = { n -> if (n == 0) WatcherScriptedExecChannel(connectGate = gate) else WatcherScriptedExecChannel() })
        h.start()
        h.waitUntil(3_000, "the open in flight") { h.channels.isNotEmpty() && h.channels[0].connectThreads.isNotEmpty() }
        crpOwns(h)                                                                // CRP's road up and handed the state
        assertEquals(EvPath.CRP, h.service.evOwner(h.serverId))
        h.waitUntil(2_000, "CRP live") { h.active() == setOf("sess-1") }
        gate.countDown()
        h.waitUntil(3_000, "the late Stage A channel closed") { h.channels[0].disconnectThreads.isNotEmpty() }
        assertEquals(EvPath.CRP, h.service.evOwner(h.serverId))
        assertEquals(setOf("sess-1"), h.active())
        assertTrue(h.jarvisWatcherUp(), "Jarvis still holds CRP's tail")
        h.stays(1_000, "another Stage A channel") { h.channels.size > 1 }
    }

    @Test fun theLastWordOfTheOwnerPutsTheStateBackToScreenDetection() {
        val h = harness(); h.start(); h.channel()
        h.waitUntil(2_000, "live") { h.active() == setOf("sess-1") }
        val sink = h.service.evSink(h.serverId)!!
        crpOwns(h)
        h.service.stopStageA(h.serverId)
        h.waitUntil(3_000, "Stage A's end has run") { h.channels[0].disconnectsDone.get() >= 3 }
        sink.onLive(h.serverId, EvPath.CRP, 1, false)
        assertEquals(emptySet(), h.active())
        assertNull(h.service.evOwner(h.serverId))
        assertFalse(h.jarvisWatcherUp())
    }

    /** RKBA-2 P2 (a1; killed by "Jarvis by the edge from owner == null"): handing back to Stage A tells Jarvis the tail is up. */
    @Test fun handBackToStageAAfterCrpDownTellsJarvis() {
        val h = harness(); h.start(); h.channel()
        h.waitUntil(2_000, "live") { h.active() == setOf("sess-1") }
        crpOwns(h)
        h.service.stopStageA(h.serverId)
        h.waitUntil(3_000, "Stage A's end has run") { h.channels[0].disconnectsDone.get() >= 3 }
        h.service.evSink(h.serverId)!!.onLive(h.serverId, EvPath.CRP, 1, false)
        h.service.setEvOwner(h.serverId, EvPath.STAGE_A)
        h.channel(1)
        h.waitUntil(2_000, "Stage A live again") { h.active() == setOf("sess-1") }
        assertTrue(h.jarvisWatcherUp(), "Jarvis' hub must know the Stage A tail is up again")
    }

    /** RKBA-2 P2b / RABA-3 P3 (a1; killed by "setEvOwner without the fan-out"): an owner without a live road is not live. */
    @Test fun anOwnerWithoutALiveRoadIsNotLive() {
        val h = harness(); h.start(); h.channel()
        h.waitUntil(2_000, "live") { h.active() == setOf("sess-1") }
        h.service.setEvOwner(h.serverId, null)                      // Stage A still runs, but nobody owns the state
        assertEquals(emptySet(), h.active())
        assertFalse(h.jarvisWatcherUp(), "`jarvis.disconnected`")
        h.service.setEvOwner(h.serverId, EvPath.CRP)                // CRP's road was never up (RABA-2 P2)
        assertEquals(emptySet(), h.active(), "an owner whose road is not up keeps nothing hook-active")
        h.service.startNotifyWatcher("sess-2", "claude-server-k2", h.serverId)
        assertEquals(emptySet(), h.active(), "a registration does not inherit a stale `live`")
        h.service.evSink(h.serverId)!!.onLive(h.serverId, EvPath.CRP, 1, true)
        assertEquals(setOf("sess-1", "sess-2"), h.active(), "its up makes it live")
        assertTrue(h.jarvisWatcherUp())
    }

    /** RABA-3 P6 (a1; killed by "Jarvis by the edge"): a hand-over across a different hooks decision moves Jarvis with it. */
    @Test fun aHandOverAcrossTheHooksDecisionMovesJarvis() {
        val off = harness(hooksOn = false); off.start(); off.channel()
        off.waitUntil(2_000, "live") { off.active() == setOf("sess-1") }
        assertFalse(off.jarvisWatcherUp())
        crpOwns(off, hooksOn = true)
        assertTrue(off.jarvisWatcherUp(), "CRP with hooks took over from Stage A without")
        rig?.close()
        val on = harness(); on.start(); on.channel()
        on.waitUntil(2_000, "live") { on.active() == setOf("sess-1") }
        crpOwns(on, hooksOn = false)
        assertFalse(on.jarvisWatcherUp(), "CRP without hooks took over: its Jarvis lines are dropped, so the tail is not Jarvis'")
    }

    /** RTBA-7 (killed by RT-M6 "an edge on every up"): the hand-over is no second `connected` — the cold window stays. */
    @Test fun theHandOverDoesNotEndJarvisColdWindow() {
        val h = harness(); h.start(); h.channel()
        h.waitUntil(2_000, "Jarvis told the tail is up") { h.jarvisTold() }
        crpOwns(h)
        // an alert 3 min old: inside the first connection's cold window (5 s) only a 2 min one is raised
        val line = "claude-remote-jarvis alert-cold info ${h.hubNow - 180_000} ${h.b64("Ahoj")} -"
        assertTrue(h.hub.onLine(h.serverId, line, 0L))
        assertEquals(0, h.hub.state.value.pending.size, "a second `connected` ended the cold window")
    }

    /** RABA-5 P4 (a1; killed by "no hand-over on the owner's down"): the owner's end hands the state to the road still up. */
    @Test fun theOwnersEndHandsTheStateToTheRoadStillUp() {
        val h = harness(); h.start(); h.channel()
        h.waitUntil(2_000, "live") { h.active() == setOf("sess-1") }
        crpOwns(h)
        h.service.evSink(h.serverId)!!.onLive(h.serverId, EvPath.CRP, 1, false)   // CRP down, Stage A still runs
        assertEquals(EvPath.STAGE_A, h.service.evOwner(h.serverId))
        assertEquals(setOf("sess-1"), h.active())
        assertTrue(h.jarvisWatcherUp())
    }

    /** RABA-4 P5 (a1; killed by "owner and sink in the watcher's lifetime"): the owner and the sink outlive the watcher. */
    @Test fun theOwnerAndTheSinkOutliveTheLastUnregistration() {
        val h = harness(); h.start(); h.channel()
        h.waitUntil(2_000, "live") { h.active() == setOf("sess-1") }
        crpOwns(h)
        h.service.stopStageA(h.serverId)
        h.waitUntil(3_000, "Stage A's end has run") { h.channels[0].disconnectsDone.get() >= 3 }
        h.service.unregisterNotifyWatcher(h.serverId, "sess-1")
        h.service.startNotifyWatcher("sess-2", "claude-server-k2", h.serverId)      // a new tab of the server
        h.stays(1_000, "a Stage A channel while CRP owns") { h.channels.size > 1 }
        assertEquals(EvPath.CRP, h.service.evOwner(h.serverId))
        assertTrue("sess-2" in h.active(), "the new tab is hook-active under CRP's live state")
        val sec = nowMs() / 1000
        h.service.evSink(h.serverId)!!.onLine(h.serverId, EvPath.CRP, 1, "notify", h.stopLine(sec, "claude-server-k2").toByteArray())
        h.waitUntil(5_000, "CRP's line reached the new tab") { h.answers.any { it.sessionId == "sess-2" } }
    }

    @Test fun stageAStartsOnlyWhereCrpDoesNotOwnTheState() {
        val h = harness(); h.start(); h.channel()
        h.waitUntil(2_000, "live") { h.active() == setOf("sess-1") }
        crpOwns(h)
        h.service.stopStageA(h.serverId)
        h.waitUntil(2_000, "the old channel closed") { h.channels[0].disconnectThreads.isNotEmpty() }
        val stopped = h.service.watcherJobForTest(h.serverId)
        h.service.startNotifyWatcher("sess-2", "claude-server-k2", h.serverId)   // a registration: never a second reader
        h.stays(500, "a Stage A channel while CRP owns") { h.channels.size > 1 }
        // not even a job that would end at its loop's owner check (mutant BA-launchStageA-no-owner-guard)
        assertSame(stopped, h.service.watcherJobForTest(h.serverId), "a registration under CRP launched a Stage A job")
        h.service.setEvOwner(h.serverId, EvPath.STAGE_A)                         // CRP handed the state back
        h.channel(1)
    }

    @Test fun theFanOutHappensUnderTheMonitorSoALateRegistrationCannotSlipThrough() {
        val h = harness()
        val late = Thread { h.service.startNotifyWatcher("sess-2", "claude-server-k2", h.serverId) }
        var blockedDuring = false
        h.service.beforeFanOut = {
            h.service.beforeFanOut = null
            late.start(); Thread.sleep(300)
            blockedDuring = late.isAlive                // the registration waits for the monitor the fan-out holds
        }
        h.start(); h.channel()
        h.waitUntil(3_000, "both active") { h.active() == setOf("sess-1", "sess-2") }
        late.join(2_000)
        assertTrue(blockedDuring, "the registration got through while the fan-out held the monitor")
    }

    /**
     * RTBA-9 (killed by RT-M14 "channel published after live"): when the road can be seen live, its channel is already
     * published — a last-session unregister that runs right then closes it, never leaves the loop parked in its read.
     */
    @Test fun theChannelIsPublishedBeforeTheRoadIsSeenLive() {
        val h = harness()
        var publishedWhenLive: Boolean? = null
        h.service.beforeFanOut = {
            h.service.beforeFanOut = null
            publishedWhenLive = h.service.watcherChannelForTest(h.serverId) != null
            Thread { h.service.unregisterNotifyWatcher(h.serverId, "sess-1") }.also { it.start() }.join(2_000)
        }
        h.start()
        h.waitUntil(3_000, "the unregister closed the published channel") {
            h.channels.isNotEmpty() && h.channels[0].disconnectThreads.isNotEmpty()
        }
        assertEquals(true, publishedWhenLive)
    }

    @Test fun anOwnerSwitchHappensUnderTheMonitor() {
        val h = harness(); h.start(); h.channel()
        h.waitUntil(2_000, "live") { h.active() == setOf("sess-1") }
        val late = Thread { h.service.startNotifyWatcher("sess-2", "claude-server-k2", h.serverId) }
        var blockedDuring = false
        h.service.beforeOwnerSwitch = {
            h.service.beforeOwnerSwitch = null
            late.start(); Thread.sleep(300)
            blockedDuring = late.isAlive
        }
        h.service.setEvOwner(h.serverId, EvPath.CRP)
        late.join(2_000)
        assertTrue(blockedDuring, "a registration got through while the owner was switching")
    }

    /**
     * V2 (a1 for the end state; no hang ever — the deadlock is an assertion with a limit): owner switches, CRP's ups and
     * downs and registrations from three threads at once end in the state of the last owner, and every thread returns.
     */
    @Test fun concurrentOwnerSwitchesAndRoadsEndInTheOwnersStateWithoutDeadlock() {
        val h = harness(); h.start(); h.channel()
        h.waitUntil(2_000, "live") { h.active() == setOf("sess-1") }
        val sink = h.service.evSink(h.serverId)!!
        val start = CountDownLatch(1); val done = CountDownLatch(3)
        val threads = listOf(
            Thread { start.await(); repeat(300) { h.service.setEvOwner(h.serverId, EvPath.CRP); h.service.setEvOwner(h.serverId, EvPath.STAGE_A) }; done.countDown() },
            Thread { start.await(); for (a in 1L..300L) { sink.onLive(h.serverId, EvPath.CRP, a, true); sink.onLive(h.serverId, EvPath.CRP, a, false) }; done.countDown() },
            Thread {
                start.await()
                repeat(300) {
                    h.service.startNotifyWatcher("sess-2", "claude-server-k2", h.serverId)
                    h.service.unregisterNotifyWatcher(h.serverId, "sess-2")
                    h.service.setHookActive("sess-2", false)       // the orchestrator's own teardown of a closed tab
                }
                done.countDown()
            },
        ).onEach { it.isDaemon = true; it.start() }
        start.countDown()
        val finished = done.await(20, TimeUnit.SECONDS)
        assertTrue(finished, "deadlock: " + ManagementFactory.getThreadMXBean().findDeadlockedThreads()?.size + " threads\n" +
            threads.joinToString("\n") { t -> t.name + " " + t.state + " " + t.stackTrace.take(6).joinToString(" < ") })
        assertNull(ManagementFactory.getThreadMXBean().findDeadlockedThreads())
        assertEquals(EvPath.STAGE_A, h.service.evOwner(h.serverId))
        h.waitUntil(2_000, "the owner's state") { h.active() == setOf("sess-1") }
        assertTrue(h.jarvisWatcherUp())
    }

    /**
     * RTBA-1 (killed by RT-M1 "finally ends the latest run"): channel 0 closes slowly (a CLOSE onto a stalled socket): its loop
     * is still in its `finally` when the SAME watcher starts a new reader that publishes channel 1. Once the old loop's end
     * has really run, neither the channel nor the live state of the newer run is gone (ABA, KBH-2).
     */
    @Test fun aSlowCloseOfTheOldChannelNeverTakesAwayTheNewOne() {
        val h = harness(newChannel = { n -> if (n == 0) WatcherScriptedExecChannel(disconnectDelayMs = 1_200) else WatcherScriptedExecChannel() })
        h.start(); h.channel(0)
        h.waitUntil(2_000, "live") { h.active() == setOf("sess-1") }
        h.service.stopStageA(h.serverId)
        h.service.setEvOwner(h.serverId, EvPath.STAGE_A)          // a new Stage A run on the same watcher
        val second = h.channel(1)
        h.waitUntil(2_000, "the new run live") { h.active() == setOf("sess-1") }
        // the old loop's end: its own close (stopStageA's, then the loop's finally) and the channel helper's after it — the
        // `finally` told the sink its end between the two, so it has run once the last of them returned
        h.waitUntil(8_000, "the old loop's end has run") { h.channels[0].disconnectsDone.get() >= 3 }
        assertEquals(setOf("sess-1"), h.active(), "the old run's end took the live state of the new one")
        assertEquals(EvPath.STAGE_A, h.service.evOwner(h.serverId))
        assertTrue(h.jarvisWatcherUp())
        h.service.stopStageA(h.serverId)
        h.waitUntil(3_000, "the new channel is still the watcher's to close") { second.disconnectThreads.isNotEmpty() }
    }

    /** RKBA-1 P1 (a1; killed by "unconditional publication" and RT-M14): a late open of a stopped run hides nothing. */
    @Test fun lateOpenOfACancelledRunDoesNotHideTheNewChannel() {
        val gate = CountDownLatch(1)
        val h = harness(newChannel = { n -> if (n == 0) WatcherScriptedExecChannel(connectGate = gate) else WatcherScriptedExecChannel() })
        h.start()
        h.waitUntil(3_000, "the open in flight") { h.channels.isNotEmpty() && h.channels[0].connectThreads.isNotEmpty() }
        h.service.stopStageA(h.serverId)
        h.service.setEvOwner(h.serverId, EvPath.STAGE_A)
        val live = h.channel(1)
        h.waitUntil(2_000, "run 2 live") { h.active() == setOf("sess-1") }
        gate.countDown()
        h.waitUntil(3_000, "run 1's late channel closed") { h.channels[0].disconnectThreads.isNotEmpty() }
        h.service.stopStageA(h.serverId)
        h.waitUntil(3_000, "stopStageA closes the live channel #1") { live.disconnectThreads.isNotEmpty() }
    }

    /** RTBA-3 / BA8 (killed by RT-M3 "close on the caller"): stopStageA returns at once and closes off the caller's thread. */
    @Test fun stopStageAClosesOffTheCaller() {
        val h = harness(newChannel = { WatcherScriptedExecChannel(disconnectDelayMs = 1_500) })
        h.start(); val ch = h.channel()
        h.waitUntil(2_000, "live") { h.active() == setOf("sess-1") }
        crpOwns(h)
        val caller = Thread.currentThread().name
        val t0 = System.nanoTime()
        h.service.stopStageA(h.serverId)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms < 700, "stopStageA waited ${ms} ms for the close")
        h.waitUntil(3_000, "closed") { ch.disconnectThreads.isNotEmpty() }
        assertFalse(caller in ch.disconnectThreads, "closed on the caller's thread: ${ch.disconnectThreads}")
    }

    /** BA16 (a1; killed by "System.currentTimeMillis back"): the Stop marker's and forget line's ages read the clock the skew was measured with. */
    @Test fun agesAreReadOnTheClockTheSkewWasMeasuredWith() {
        val offset = -2 * 3_600_000L                                   // the device's wall clock two hours behind the JVM's
        val h = harness(wallClock = { System.currentTimeMillis() + offset }); h.start(); val ch = h.channel()
        val t = nowMs()
        ch.feed(h.clockLine(t / 1000) + "\n")                          // the server is on the real time
        ch.feed(h.stopLine(t / 1000) + "\n")                           // a marker of just now: a first sighting that notifies
        ch.feed("[" + java.time.Instant.ofEpochMilli(t).truncatedTo(java.time.temporal.ChronoUnit.SECONDS) + "] forget: claude-server-k1\n")
        h.waitUntil(5_000, "the Stop marker judged fresh") { h.answers.size == 1 }
        h.waitUntil(3_000, "the forget line judged fresh") { "closed claude-server-k1" in h.hookCalls }
    }

    @Test fun theWatcherOpensItsChannelThroughChannelOpenSoALateConfirmationIsClosedNotOrphaned() {
        val gate = CountDownLatch(1)
        val h = harness(newChannel = { WatcherScriptedExecChannel(connectGate = gate) })
        h.start()
        h.waitUntil(3_000, "the open in flight") { h.channels.isNotEmpty() && h.channels[0].connectThreads.isNotEmpty() }
        assertTrue(com.clauderemote.connection.ChannelOpen.isPending(h.channels[0]), "a bare `connect` is not tracked")
        gate.countDown()
        h.waitUntil(3_000, "live") { h.active() == setOf("sess-1") }
        assertFalse(com.clauderemote.connection.ChannelOpen.isPending(h.channels[0]))
    }

    // ---------------------------------------------------------------- kolo 1c (dodatek B2bc-3 §3.2)

    /**
     * BAc6 (RABAb-5; class b — the seam is new; killed by "the end under CRP decided outside the monitor"): a hand-back that
     * lands between a Stage A loop's decision to end under CRP and the end of its job starts a fresh reader at once.
     */
    @Test fun aHandBackBetweenTheLoopsEndAndItsJobsEndStartsAFreshReader() {
        val h = harness(); h.start(); val ch = h.channel()
        h.waitUntil(2_000, "live") { h.active() == setOf("sess-1") }
        crpOwns(h)
        val handedBack = CountDownLatch(1)
        h.service.afterStageAEndDecided = {
            h.service.afterStageAEndDecided = null
            h.service.evSink(h.serverId)!!.onLive(h.serverId, EvPath.CRP, 1, false)   // CRP's road ends
            h.service.setEvOwner(h.serverId, EvPath.STAGE_A)                         // K4 hands the state back
            handedBack.countDown()
        }
        ch.endStream()                                   // Stage A's tail ends under CRP: its loop decides to end
        assertTrue(handedBack.await(5, TimeUnit.SECONDS), "the loop never decided to end under CRP")
        h.channel(1, ms = 3_000)
        h.waitUntil(2_000, "Stage A live again") { h.active() == setOf("sess-1") }
        assertEquals(EvPath.STAGE_A, h.service.evOwner(h.serverId))
    }

    /**
     * BAc8 (RKBAb-5): a run cancelled while still in the transport's open enters its channel only after a newer run took its
     * number and is confirming its own open. It takes no number, so the newer run is not "replaced" and goes live.
     */
    @Test fun aCancelledRunThatEntersItsChannelLateTakesNoNumberFromTheValidOne() {
        val opening0 = CountDownLatch(1); val release0 = CountDownLatch(1); val gate1 = CountDownLatch(1)
        val calls = AtomicInteger()
        val made = arrayOfNulls<WatcherScriptedExecChannel>(3)
        val h = harness(newChannel = { _ ->
            val k = calls.getAndIncrement()
            if (k == 0) { opening0.countDown(); release0.await(5, TimeUnit.SECONDS) }
            (if (k == 1) WatcherScriptedExecChannel(connectGate = gate1) else WatcherScriptedExecChannel()).also { if (k < 3) made[k] = it }
        })
        h.start()
        assertTrue(opening0.await(3, TimeUnit.SECONDS), "run 1 is in the transport's open")
        h.service.stopStageA(h.serverId)                              // run 1 cancelled, no channel yet
        h.service.setEvOwner(h.serverId, EvPath.STAGE_A)              // run 2
        h.waitUntil(3_000, "run 2's open in flight") { made[1]?.connectThreads?.isNotEmpty() == true }
        release0.countDown()                                          // run 1 enters its channel now
        h.waitUntil(3_000, "run 1's late channel closed") { made[0]?.disconnectThreads?.isNotEmpty() == true }
        gate1.countDown()
        h.waitUntil(3_000, "run 2 live") { h.active() == setOf("sess-1") }
        assertSame(made[1], h.service.watcherChannelForTest(h.serverId))
    }

    /** BAc10 (RABA-8 nit; killed by "System.currentTimeMillis back"): CAP=1's stamp is on the clock the skew was measured with. */
    @Test fun theHookEventStampIsReadOnTheClockTheSkewWasMeasuredWith() {
        val offset = 2 * 3_600_000L                                   // the device's wall clock two hours ahead of the JVM's
        val wall = { System.currentTimeMillis() + offset }
        val h = harness(wallClock = wall); h.service.clock = wall
        h.start(); val ch = h.channel()
        val t = nowMs()
        ch.feed(h.clockLine(t / 1000) + "\n")                          // the server is on the real time
        ch.feed(h.hookLine("work", t - 2_000) + "\n")                  // an event 2 s old
        h.waitUntil(5_000, "CAP=1") { h.service.promptDetector.hookEventAtMs("sess-1") != null }
        val at = h.service.promptDetector.hookEventAtMs("sess-1")!!
        val off = at - (wall() - 2_000)
        assertTrue(kotlin.math.abs(off) < 5_000, "the stamp is $off ms off the device's clock")
    }

    /** BAc13 N08 (RTBAb-4; killed by "publication without !isActive"): a run cancelled while opening never goes live. */
    @Test fun aCancelledRunWhoseOpenLandsLaterNeverGoesLive() {
        val gate = CountDownLatch(1)
        val h = harness(newChannel = { n -> if (n == 0) WatcherScriptedExecChannel(connectGate = gate) else WatcherScriptedExecChannel() })
        h.start()
        h.waitUntil(3_000, "the open in flight") { h.channels.isNotEmpty() && h.channels[0].connectThreads.isNotEmpty() }
        val fanOuts = AtomicInteger()
        h.service.beforeFanOut = { fanOuts.incrementAndGet() }
        h.service.stopStageA(h.serverId)
        gate.countDown()
        h.waitUntil(3_000, "the late channel closed") { h.channels[0].disconnectThreads.isNotEmpty() }
        Thread.sleep(500)
        assertEquals(0, fanOuts.get(), "a cancelled run went live")
        assertEquals(1, h.channels.size)
    }

    // ---------------------------------------------------------------- round 2 (dodatek B2bc-4 §2.2)

    /** RTBAc-4 V04 (sonda `p04…`): a VirtualMachineError of an effect goes on (W3); the queue is free again after it. */
    @Test fun aVirtualMachineErrorOfAnEffectGoesOn() {
        val q = EffectQueue(); val ran = CopyOnWriteArrayList<Int>()
        q.post { throw StackOverflowError("probe") }; q.post { ran += 2 }
        assertFailsWith<StackOverflowError> { q.drain() }
        q.drain()
        assertEquals(listOf(2), ran.toList())
    }

    /** RABAc nit O1 (a1, text): a refused up of an older run says so, not that attempts grow per server. */
    @Test fun aRefusedOlderUpSaysWhatItIs() {
        val logs = CopyOnWriteArrayList<String>()
        val sink = WatcherEventSink(Ops(), log = { logs += it })
        sink.onLive("s", EvPath.STAGE_A, 5, true)
        sink.onLive("s", EvPath.STAGE_A, 4, true)
        assertEquals(listOf("ev road STAGE_A refused: attempt 4 is not above 5 (an older run or a repeated up)"), logs.toList())
    }

    /**
     * RTBAc-2 V23 (sonda `p23…`, povinné před branou): a run whose open landed while CRP owned the state (overtaken) and which gets
     * the state back before its next decision reads again at once — the hand-back found it still running, so nobody else starts a
     * reader. Mutant "overtaken always breaks" leaves the server without a Stage A reader.
     */
    @Test fun anOvertakenRunHandedBackBeforeItsDecisionReadsAgain() {
        val gate = CountDownLatch(1)
        val h = harness(newChannel = { n ->
            if (n == 0) WatcherScriptedExecChannel(disconnectDelayMs = 1_000, connectGate = gate) else WatcherScriptedExecChannel()
        })
        h.start()
        h.waitUntil(3_000, "the open in flight") { h.channels.isNotEmpty() && h.channels[0].connectThreads.isNotEmpty() }
        h.service.evSink(h.serverId)!!.onLive(h.serverId, EvPath.CRP, 1, true, true)
        h.service.setEvOwner(h.serverId, EvPath.CRP)
        gate.countDown()
        h.waitUntil(3_000, "the overtaken run closes its channel") { h.channels[0].disconnectThreads.isNotEmpty() }
        assertEquals(0, h.channels[0].disconnectsDone.get(), "the close did not stall: the test has no window")
        h.service.evSink(h.serverId)!!.onLive(h.serverId, EvPath.CRP, 1, false)
        h.service.setEvOwner(h.serverId, EvPath.STAGE_A)
        h.channel(1, ms = 4_000)
        h.waitUntil(2_000, "Stage A live again") { h.active() == setOf("sess-1") }
    }
}
