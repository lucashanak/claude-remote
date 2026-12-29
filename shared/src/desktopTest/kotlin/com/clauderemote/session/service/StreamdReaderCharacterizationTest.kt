package com.clauderemote.session.service

import com.clauderemote.session.service.StreamdK1Harness.Companion.dLine
import com.clauderemote.session.service.StreamdK1Harness.Companion.userLine
import com.clauderemote.testsupport.SteppedTime
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * B2c K1a (class (c): characterisation, green on the base before any change, green after S1-S4 with THIS FILE byte-identical —
 * only [StreamdK1Harness] may follow the code). Real dispatchers (KCT-6): the reader's `readLine` runs on `LongReads`. What it observes: the stdin lines of the channel, `entries`/`offsetFor`, the channel opens,
 * `bootstrap.invalidate`, the log. The long waits (watchdog, backoff, push bound) are `delay`s and time limits of the service's
 * scope: those cases move them by hand ([SteppedTime]), so they also see that a wait has NOT ended a moment earlier.
 */
class StreamdReaderCharacterizationTest {
    private var h: StreamdK1Harness? = null
    private fun harness(unblock: Boolean = true, time: SteppedTime? = null) = StreamdK1Harness(unblock, time = time).also { h = it }

    @AfterTest fun tearDown() { h?.close() }

    private fun watchLines(ch: com.jcraft.jsch.StreamdScriptedExecChannel): List<JsonObject> =
        ch.stdinLines.map { Json.parseToJsonElement(it).jsonObject }

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.content
    private fun JsonObject.long(k: String) = this[k]?.jsonPrimitive?.content?.toLong()

    // ---- the script and the way the reader opens its channel ----

    @Test fun theDaemonScriptAndItsInstallCommandAreByteIdenticalToTheBase() {
        fun md5(s: String) = java.security.MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
        assertEquals("7e984fde4734a02097af87c90dfdf284", md5(TranscriptService.STREAMD_SCRIPT), "STREAMD_SCRIPT bytes (a change here is a script change, not a refactor)")
        assertEquals("claude-remote-streamd v4", TranscriptService.STREAMD_MARKER)
        assertTrue(TranscriptService.ENSURE_STREAMD_COMMAND.contains(TranscriptService.STREAMD_SCRIPT))
    }

    @Test fun theReaderRunsTheDaemonOnOneLongChannel() {
        val x = harness()
        val ch = x.prepare()
        x.addSession("s1", "u-1", 0)
        x.svc.registerStreamWatch("s1")
        assertTrue(x.waitFor(5_000) { ch.connectCalls == 1 }, "the channel was opened")
        assertEquals("python3 \"\$HOME/.claude-remote/streamd.py\" 2>/dev/null", ch.command)
        assertEquals(listOf(ExecKind.LONG), x.opened.map { it.kind }, "one LONG permit for the life of the daemon channel")
        ch.endInput()
    }

    // ---- hello / watches ----

    @Test fun helloMakesTheDaemonLiveAndSendsOneWatchPerSessionWithTheRightOffsets() {
        val x = harness()
        val ch = x.prepare()
        x.addSession("s1", "u-1", 0, folder = "/work/a")
        x.addSession("s2", "u-2", 500, folder = "/work/b")
        x.svc.registerStreamWatch("s1"); x.svc.registerStreamWatch("s2")
        assertTrue(x.waitFor(5_000) { ch.connectCalls == 1 })
        assertFalse(x.daemonLive(), "no hello yet")
        ch.feed("""{"t":"hello","v":1}""")
        assertTrue(x.waitFor(5_000) { ch.stdinLines.size == 2 }, "one watch per session: ${ch.stdinLines}")
        assertTrue(x.daemonLive())
        val w = watchLines(ch).associateBy { it.str("id") }
        assertEquals(setOf("s1", "s2"), w.keys)
        assertEquals("watch", w["s1"]!!.str("op")); assertEquals("u-1", w["s1"]!!.str("uuid")); assertEquals("/work/a", w["s1"]!!.str("cwd"))
        assertEquals(-1L, w["s1"]!!.long("off"), "offset 0 = backlog not loaded: from EOF")
        assertEquals(500L, w["s2"]!!.long("off"), "the stream's own offset for the uuid")
        assertEquals(1L, w["s1"]!!.long("z")); assertEquals(1L, w["s2"]!!.long("z"), "opts into gzip deltas")
        ch.endInput()
    }

    @Test fun heartbeatsChangeNothing() {
        val x = harness()
        val ch = x.prepare()
        x.addSession("s1", "u-1", 100)
        x.svc.registerStreamWatch("s1")
        assertTrue(x.waitFor(5_000) { ch.connectCalls == 1 })
        ch.feed("""{"t":"hello","v":1}""")
        assertTrue(x.waitFor(5_000) { ch.stdinLines.size == 1 })
        repeat(3) { ch.feed("""{"t":"hb"}""") }
        Thread.sleep(400)
        assertEquals(1, ch.stdinLines.size)
        assertTrue(x.daemonLive())
        assertEquals(emptyList(), x.stream("s1").entries.value)
        assertEquals(100L, x.stream("s1").offsetFor("u-1"))
        ch.endInput()
    }

    @Test fun aSessionRegisteredWhileLiveGetsItsWatchAtOnceAndARotationRepointsTheSameId() {
        val x = harness()
        val ch = x.prepare()
        x.addSession("s1", "u-1", 100)
        x.svc.registerStreamWatch("s1")
        assertTrue(x.waitFor(5_000) { ch.connectCalls == 1 })
        ch.feed("""{"t":"hello","v":1}""")
        assertTrue(x.waitFor(5_000) { ch.stdinLines.size == 1 })
        x.addSession("s3", "u-3", 700)
        x.svc.registerStreamWatch("s3")
        assertTrue(x.waitFor(5_000) { ch.stdinLines.size == 2 }, "watch at once: ${ch.stdinLines}")
        val w3 = watchLines(ch)[1]
        assertEquals("s3", w3.str("id")); assertEquals(700L, w3.long("off")); assertEquals("u-3", w3.str("uuid"))
        // /clear: the stream moved to a new file, its offset is 0 for it ⇒ a new watch of the SAME id from EOF
        x.stream("s1").primeForTest("u-9", 0)
        x.svc.registerStreamWatch("s1")
        assertTrue(x.waitFor(5_000) { ch.stdinLines.size == 3 }, "${ch.stdinLines}")
        val w1 = watchLines(ch)[2]
        assertEquals("s1", w1.str("id")); assertEquals("u-9", w1.str("uuid")); assertEquals(-1L, w1.long("off"))
        assertEquals(1, x.opened.size, "still one channel")
        ch.endInput()
    }

    // ---- deltas ----

    private fun live(x: StreamdK1Harness, vararg sessions: Triple<String, String, Long>): com.jcraft.jsch.StreamdScriptedExecChannel {
        val ch = x.prepare()
        sessions.forEach { (id, uuid, off) -> x.addSession(id, uuid, off); x.svc.registerStreamWatch(id) }
        assertTrue(x.waitFor(5_000) { ch.connectCalls == 1 })
        ch.feed("""{"t":"hello","v":1}""")
        assertTrue(x.waitFor(5_000) { ch.stdinLines.size == sessions.size })
        return ch
    }

    @Test fun aGzipDeltaWithTheStartOffsetReachesTheStreamAndMovesItsOffset() {
        val x = harness()
        val ch = live(x, Triple("s1", "u-1", 100L))
        val text = userLine("a1") + "\n" + userLine("a2") + "\n"
        ch.feed(dLine("s1", "u-1", 100, 100L + text.length, text))
        assertTrue(x.waitFor(5_000) { x.stream("s1").entries.value.size == 2 })
        assertEquals(listOf("a1", "a2"), x.stream("s1").entries.value.map { it.id })
        assertEquals(100L + text.length, x.stream("s1").offsetFor("u-1"))
        ch.endInput()
    }

    @Test fun aRawDeltaWithoutTheStartOffsetOfAnOlderDaemonStillWorks() {
        val x = harness()
        val ch = live(x, Triple("s1", "u-1", 100L))
        val text = userLine("b1") + "\n"
        ch.feed(dLine("s1", "u-1", null, 100L + text.length, text, z = false))
        assertTrue(x.waitFor(5_000) { x.stream("s1").entries.value.size == 1 })
        assertEquals(100L + text.length, x.stream("s1").offsetFor("u-1"))
        ch.endInput()
    }

    @Test fun aDeltaThatStartsBeyondWhatTheStreamHasIsDroppedAndTheOffsetStaysBehindTheHole() {
        val x = harness()
        val ch = live(x, Triple("s1", "u-1", 100L), Triple("s2", "u-2", 10L))
        val hole = userLine("g1") + "\n"
        ch.feed(dLine("s1", "u-1", 500, 500L + hole.length, hole))
        // the next session's good delta is the barrier: the reader got past the dropped one
        val ok = userLine("g2") + "\n"
        ch.feed(dLine("s2", "u-2", 10, 10L + ok.length, ok))
        assertTrue(x.waitFor(5_000) { x.stream("s2").entries.value.size == 1 })
        assertEquals(emptyList(), x.stream("s1").entries.value)
        assertEquals(100L, x.stream("s1").offsetFor("u-1"), "the safety poll re-reads the hole from there")
        assertTrue(x.logLines.any { it.contains("push dropped: gap for u-1") }, x.logLines.toString())
        ch.endInput()
    }

    @Test fun anAllBlankDeltaMovesTheOffsetAndIsLoggedAsAnEmptyBatch() {
        val x = harness()
        val ch = live(x, Triple("s1", "u-1", 100L))
        val blank = "\n  \n\n"
        ch.feed(dLine("s1", "u-1", 100, 100L + blank.length, blank))
        assertTrue(x.waitFor(5_000) { x.stream("s1").offsetFor("u-1") == 100L + blank.length })
        assertTrue(x.waitFor(2_000) { x.logLines.any { it.contains("push dropped: empty batch for u-1") } }, "blank lines are filtered before pushLines: ${x.logLines}")
        assertEquals(emptyList(), x.stream("s1").entries.value)
        ch.endInput()
    }

    @Test fun blankLinesBetweenRecordsAreFilteredAndTheRestIsDelivered() {
        val x = harness()
        val ch = live(x, Triple("s1", "u-1", 100L))
        val text = userLine("c1") + "\n\n   \n" + userLine("c2") + "\n"
        ch.feed(dLine("s1", "u-1", 100, 100L + text.length, text))
        assertTrue(x.waitFor(5_000) { x.stream("s1").entries.value.size == 2 })
        assertFalse(x.logLines.any { it.contains("push dropped: empty batch") })
        ch.endInput()
    }

    @Test fun brokenEventsAreSkippedAndTheNextOnesStillArrive() {
        val x = harness()
        val ch = live(x, Triple("s1", "u-1", 100L))
        val good = userLine("d1") + "\n"
        ch.feed("this is not json")
        ch.feed("""{"t":"d","id":"s1","u":"u-1","f":100,"o":120,"b":"@@@not base64@@@"}""")
        ch.feed("""{"t":"d","id":"s1","u":"u-1","f":100,"o":120,"z":1,"b":"${StreamdK1Harness.b64("not gzip".toByteArray())}"}""")
        ch.feed(dLine("nobody", "u-1", 100, 100L + good.length, good))
        ch.feed(dLine("s1", "u-foreign", 100, 100L + good.length, good))
        ch.feed("""{"t":"d","id":"s1","u":"u-1","f":100,"o":120}""")
        ch.feed("""{"t":"unknown"}""")
        assertEquals(emptyList(), x.stream("s1").entries.value)
        ch.feed(dLine("s1", "u-1", 100, 100L + good.length, good))
        assertTrue(x.waitFor(5_000) { x.stream("s1").entries.value.size == 1 }, "the reader survived: ${x.logLines}")
        assertEquals(100L + good.length, x.stream("s1").offsetFor("u-1"), "none of the broken ones moved the offset")
        assertEquals(1, x.opened.size, "and it never reopened")
        ch.endInput()
    }

    @Test fun aPushThatCannotGetThePollMutexIsGivenUpAfterFiveSecondsAndTheNextSessionStillGetsItsDelta() {
        val time = SteppedTime()
        val x = harness(time = time)
        val ch = live(x, Triple("s1", "u-1", 100L), Triple("s2", "u-2", 10L))
        // a slow safety poll of s1 holds its pollMutex across a read with no timeout (KCT-21: held 30 s, bound 8 s)
        val mutex = x.stream("s1").let { s ->
            com.clauderemote.session.transcript.TranscriptStream::class.java.getDeclaredField("pollMutex").also { it.isAccessible = true }.get(s) as Mutex
        }
        runBlocking { mutex.lock() }
        try {
            val blocked = userLine("e1") + "\n"
            ch.feed(dLine("s1", "u-1", 100, 100L + blocked.length, blocked))
            val ok = userLine("e2") + "\n"
            ch.feed(dLine("s2", "u-2", 10, 10L + ok.length, ok))
            time.awaitWait(5_000)
            time.advance(4_999)
            assertEquals(1, time.waiting(5_000), "bounded by 5 s, not instant: the push still waits for the mutex")
            assertEquals(emptyList(), x.stream("s2").entries.value, "and the next session behind it")
            time.advance(1)
            assertTrue(x.waitFor(8_000) { x.stream("s2").entries.value.size == 1 }, "the head of the line is released after the bound")
            assertTrue(x.logLines.any { it.contains("streamd push timed out for s1 (safety poll will backfill)") }, x.logLines.toString())
            assertEquals(emptyList(), x.stream("s1").entries.value)
            assertEquals(100L, x.stream("s1").offsetFor("u-1"))
        } finally { mutex.unlock() }
        ch.endInput()
    }

    // ---- end of the channel ----

    @Test fun aDaemonThatEndsWithoutHelloInvalidatesTheBootstrapMemo() {
        val x = harness()
        val ch = x.prepare()
        x.addSession("s1", "u-1", 0)
        x.svc.registerStreamWatch("s1")
        assertTrue(x.waitFor(5_000) { ch.connectCalls == 1 })
        ch.endInput()
        assertTrue(x.waitFor(5_000) { x.invalidated.isNotEmpty() })
        assertEquals(listOf("srv-1"), x.invalidated.toList())
        assertFalse(x.daemonLive())
    }

    @Test fun aDaemonThatEndsAfterHelloDoesNotInvalidateAndLeavesNeitherLiveNorStdin() {
        val x = harness()
        val ch = live(x, Triple("s1", "u-1", 100L))
        assertTrue(x.daemonLive()); assertTrue(x.daemonStdinOpen())
        ch.endInput()
        assertTrue(x.waitFor(5_000) { !x.daemonLive() }, "finally clears live")
        assertTrue(x.waitFor(2_000) { !x.daemonStdinOpen() }, "and the stdin handle")
        assertEquals(emptyList(), x.invalidated.toList())
    }

    @Test fun theReopenWaitsFiveSecondsThenTenAndAHelloResetsTheBackoff() {
        val time = SteppedTime()
        val x = harness(time = time)
        val c0 = x.prepare(); val c1 = x.prepare(); val c2 = x.prepare(); val c3 = x.prepare()
        /** The reader waits exactly [ms] before it opens [next]: a moment earlier the wait still runs and nothing was opened. */
        fun reopensAfter(ms: Long, next: com.jcraft.jsch.StreamdScriptedExecChannel, what: String) {
            time.awaitWait(ms)
            val before = x.opened.size
            time.advance(ms - 1)
            assertEquals(1, time.waiting(ms), "$what: still waiting after ${ms - 1} ms")
            assertEquals(before, x.opened.size, "$what: nothing opened before the wait is over")
            time.advance(1)
            assertTrue(x.waitFor(9_000) { next.connectCalls == 1 }, "$what: reopened after $ms ms")
        }
        x.addSession("s1", "u-1", 100)
        x.svc.registerStreamWatch("s1")
        assertTrue(x.waitFor(5_000) { c0.connectCalls == 1 })
        c0.endInput()                                              // no hello: attempt 1 -> 5 s
        reopensAfter(5_000, c1, "first gap")
        c1.feed("""{"t":"hello","v":1}"""); assertTrue(x.waitFor(5_000) { x.daemonLive() })
        c1.endInput()                                              // hello reset the count: again 5 s, not 10 s
        reopensAfter(5_000, c2, "after a hello the wait starts over")
        c2.endInput()                                              // no hello: attempt 2 -> 10 s
        reopensAfter(10_000, c3, "then the wait doubles")
        assertEquals(listOf(5_000L, 5_000L, 10_000L), x.opened.zipWithNext { a, b -> b.atMs - a.atMs }, "the gaps between the opens")
        c3.endInput()
    }

    @Test fun sixtySecondsOfSilenceFiresTheWatchdogWhichClearsLiveAtOnceEvenWhileTheReadStillBlocks() {
        val time = SteppedTime()
        val x = harness(unblock = false, time = time)
        val ch = live(x, Triple("s1", "u-1", 100L))
        assertTrue(x.daemonLive())
        // no event for 60 s: the watchdog (20 s ticks on the wall clock) disconnects and clears `live` — the read never returns
        repeat(2) { time.awaitWait(20_000); x.passSilence(20_000) }
        time.awaitWait(20_000)                                     // the tick at 40 s has looked and waits for the next one
        assertEquals(0, ch.disconnectCalls, "40 s of silence is no dead channel")
        assertTrue(x.daemonLive())
        // the tick at 60 s may find the silence just over or just at the limit; the one at 80 s is past it
        x.passSilence(20_000)
        if (!x.waitFor(500) { ch.disconnectCalls >= 1 }) { time.awaitWait(20_000); x.passSilence(20_000) }
        assertTrue(x.waitFor(15_000) { ch.disconnectCalls >= 1 }, "watchdog disconnected the channel")
        assertTrue(x.logLines.any { it.contains("streamd watchdog fired for server srv-1") })
        assertFalse(x.daemonLive(), "live cleared by the watchdog, not left to the (never returning) finally")
        assertTrue(x.daemonStdinOpen(), "the reader is still stuck in its read: the finally has not run")
        ch.endInput()
    }

    // ---- unregister ----

    @Test fun unregisterSendsUnwatchOnlyWhileLiveAndTheLastSessionStopsTheDaemonForGood() {
        val time = SteppedTime()
        val x = harness(time = time)
        val ch = x.prepare()
        x.addSession("s1", "u-1", 100); x.addSession("s2", "u-2", 200)
        x.svc.registerStreamWatch("s1"); x.svc.registerStreamWatch("s2")
        assertTrue(x.waitFor(5_000) { ch.connectCalls == 1 })
        x.svc.unregisterStreamWatch("srv-1", "s2")             // not live yet: nothing to unwatch
        Thread.sleep(300)
        assertEquals(emptyList(), ch.stdinLines.toList())
        ch.feed("""{"t":"hello","v":1}""")
        assertTrue(x.waitFor(5_000) { ch.stdinLines.size == 1 }, "only s1 is left to watch")
        assertEquals("s1", watchLines(ch)[0].str("id"))
        x.addSession("s3", "u-3", 300); x.svc.registerStreamWatch("s3")
        assertTrue(x.waitFor(5_000) { ch.stdinLines.size == 2 })
        x.svc.unregisterStreamWatch("srv-1", "s3")             // live: unwatch
        assertTrue(x.waitFor(5_000) { ch.stdinLines.size == 3 })
        val u = watchLines(ch)[2]
        assertEquals("unwatch", u.str("op")); assertEquals("s3", u.str("id"))
        x.svc.unregisterStreamWatch("srv-1", "s1")             // the last one
        assertTrue(x.waitFor(5_000) { ch.stdinLines.size == 4 })
        assertTrue(x.waitFor(5_000) { !x.daemonRegistered() }, "the daemon left the map")
        ch.endInput()
        assertTrue(x.waitFor(5_000) { x.logLines.any { it.contains("streamd stopped for server srv-1") } })
        // the longest backoff there is, twice over: were a reopen waiting anywhere, it would come now
        repeat(2) { time.advance(60_000); Thread.sleep(150) }
        assertEquals(1, x.opened.size, "a stopped daemon is not reopened")
    }

    @Test fun withoutAnyRouteTheReaderWaitsAndOpensNothing() {
        val time = SteppedTime()
        val x = harness(time = time)
        x.registry.execSessions = null
        x.addSession("s1", "u-1", 100)
        x.svc.registerStreamWatch("s1")
        // it looks for a route again every 5 s, and still opens nothing
        repeat(3) { time.awaitWait(5_000); time.advance(5_000) }
        time.awaitWait(5_000)
        assertEquals(0, x.opened.size)
        assertNotNull(x.svc.streamOrNull("s1"))
        x.svc.unregisterStreamWatch("srv-1", "s1")
    }
}
