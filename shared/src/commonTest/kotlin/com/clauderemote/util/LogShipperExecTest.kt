package com.clauderemote.util

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.coroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The log shipper's exec path (`execFlush`): the orchestrator hands it a function that runs the append command
 * through the exec layer, so a flush never opens a channel of its own. Virtual time: the loop flushes every 30 s.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LogShipperExecTest {
    private val savedSink = FileLogger.remoteSink

    @AfterTest fun restoreSink() { FileLogger.remoteSink = savedSink }

    private class Sent(val cmd: String, val payload: String)

    @Test fun aFlushRunsTheAppendCommandThroughExecFlushWithTheBufferedLinesAndNeverTouchesALiveSession() = runTest {
        val sent = mutableListOf<Sent>()
        val shipper = LogShipper(
            "app-1", this,
            liveSession = { error("the exec path must not look for a live session") },
            execFlush = { cmd, bytes -> sent += Sent(cmd, bytes.decodeToString()); true },
        )
        shipper.start()
        shipper.offer("first line\n")
        shipper.offer("zweite Zeile\n")
        advanceTimeBy(30_001); runCurrent()
        assertEquals(1, sent.size)
        assertEquals(LogShipper.remoteAppendCommand("app-1"), sent[0].cmd)
        assertTrue(sent[0].payload.startsWith("--- flush "), sent[0].payload)
        assertTrue(sent[0].payload.endsWith("first line\nzweite Zeile\n"), sent[0].payload)
        // delivered: the next tick has nothing to send
        advanceTimeBy(30_000); runCurrent()
        assertEquals(1, sent.size)
        coroutineContext.cancelChildren()
    }

    @Test fun aFlushThatReportsFailureIsRequeuedAndSentAgainWithTheNextOne() = runTest {
        val sent = mutableListOf<Sent>()
        var ok = false
        val shipper = LogShipper("app-2", this, liveSession = { null }, execFlush = { cmd, bytes ->
            sent += Sent(cmd, bytes.decodeToString()); ok
        })
        shipper.start()
        shipper.offer("kept\n")
        advanceTimeBy(30_001); runCurrent()
        assertEquals(1, sent.size)
        ok = true
        advanceTimeBy(30_000); runCurrent()
        assertEquals(2, sent.size, "the failed batch goes again")
        assertTrue(sent[1].payload.contains("kept\n"), sent[1].payload)
        advanceTimeBy(30_000); runCurrent()
        assertEquals(2, sent.size, "and then it is gone")
        coroutineContext.cancelChildren()
    }

    @Test fun aThrowingExecFlushRequeuesTheBatchToo() = runTest {
        val sent = mutableListOf<String>()
        var boom = true
        val shipper = LogShipper("app-3", this, liveSession = { null }, execFlush = { _, bytes ->
            sent += bytes.decodeToString()
            if (boom) throw java.io.IOException("exec unavailable")
            true
        })
        shipper.start()
        shipper.offer("survives a failed flush\n")
        advanceTimeBy(30_001); runCurrent()
        boom = false
        advanceTimeBy(30_000); runCurrent()
        assertEquals(2, sent.size)
        assertTrue(sent[1].contains("survives a failed flush\n"))
        coroutineContext.cancelChildren()
    }

    // Battery: in the background one flush per 5 min at most (it was an exec every 30 s), and the buffer ships the
    // moment the app is back; nothing is lost on the way.
    @Test fun inTheBackgroundItShipsAtMostEveryFiveMinutesAndAtOnceWhenTheAppIsBack() = runTest {
        val sent = mutableListOf<String>()
        val background = kotlinx.coroutines.flow.MutableStateFlow(true)
        val shipper = LogShipper("app-5", this, liveSession = { null }, execFlush = { _, bytes -> sent += bytes.decodeToString(); true },
            background = background)
        shipper.start()
        shipper.offer("in the background\n")
        advanceTimeBy(4 * 60_000L); runCurrent()
        assertEquals(0, sent.size, "no exec every 30 s in the background")
        advanceTimeBy(60_001); runCurrent()
        assertEquals(1, sent.size, "one flush after 5 min")
        assertTrue(sent[0].endsWith("in the background\n"), sent[0])
        shipper.offer("before the return\n")
        advanceTimeBy(60_000); runCurrent()
        background.value = false
        runCurrent()
        assertEquals(2, sent.size, "back in front: shipped at once")
        assertTrue(sent[1].endsWith("before the return\n"), sent[1])
        shipper.offer("in front\n")
        advanceTimeBy(30_001); runCurrent()
        assertEquals(3, sent.size, "then every 30 s as before")
        coroutineContext.cancelChildren()
    }

    // Review of 4029d7a (MEDIUM): the lines that explain a process death, and a burst that would overflow the ring,
    // do not wait for the 5 min.
    @Test fun inTheBackgroundAnErrorOrWarningLineShipsAtOnce() = runTest {
        val sent = mutableListOf<String>()
        val background = kotlinx.coroutines.flow.MutableStateFlow(true)
        val shipper = LogShipper("app-7", this, liveSession = { null }, execFlush = { _, bytes -> sent += bytes.decodeToString(); true },
            background = background)
        shipper.start()
        runCurrent()
        shipper.offer("12:00:00.000 D/Tag: routine\n")
        advanceTimeBy(60_000); runCurrent()
        assertEquals(0, sent.size, "a debug line waits")
        shipper.offer("12:01:00.000 E/Tag: about to die\n")
        runCurrent()
        assertEquals(1, sent.size, "an error ships at once")
        assertTrue(sent[0].endsWith("routine\n12:01:00.000 E/Tag: about to die\n"), sent[0])
        shipper.offer("12:01:01.000 W/Tag: warned\n")
        runCurrent()
        assertEquals(2, sent.size, "so does a warning")
        shipper.offer("12:01:02.000 D/E/Weird: not a level\n")
        advanceTimeBy(60_000); runCurrent()
        assertEquals(2, sent.size, "only the level field counts")
        coroutineContext.cancelChildren()
    }

    @Test fun inTheBackgroundABurstShipsBeforeTheRingDrops() = runTest {
        val sent = mutableListOf<String>()
        val background = kotlinx.coroutines.flow.MutableStateFlow(true)
        val shipper = LogShipper("app-8", this, liveSession = { null }, execFlush = { _, bytes -> sent += bytes.decodeToString(); true },
            background = background)
        shipper.start()
        runCurrent()
        repeat(499) { shipper.offer("12:00:00.000 D/Tag: line $it\n") }
        runCurrent()
        assertEquals(0, sent.size, "below half the ring: it waits")
        shipper.offer("12:00:00.000 D/Tag: line 499\n")
        runCurrent()
        assertEquals(1, sent.size, "500 lines: shipped")
        assertEquals(500, sent[0].lines().count { "D/Tag: line" in it }, "all of them, none dropped")
        coroutineContext.cancelChildren()
    }

    @Test fun goingToTheBackgroundStillShipsWhatTheForegroundTickHolds() = runTest {
        val sent = mutableListOf<String>()
        val background = kotlinx.coroutines.flow.MutableStateFlow(false)
        val shipper = LogShipper("app-6", this, liveSession = { null }, execFlush = { _, bytes -> sent += bytes.decodeToString(); true },
            background = background)
        shipper.start()
        shipper.offer("just before leaving\n")
        advanceTimeBy(10_000)
        background.value = true
        advanceTimeBy(20_001); runCurrent()
        assertEquals(1, sent.size, "the running 30 s tick still flushes")
        coroutineContext.cancelChildren()
    }

    @Test fun anEmptyBufferCostsNoExec() = runTest {
        var calls = 0
        val shipper = LogShipper("app-4", this, liveSession = { null }, execFlush = { _, _ -> calls++; true })
        shipper.start()
        // start() logs one line through FileLogger, but the sink is attached after it: nothing buffered
        advanceTimeBy(95_000); runCurrent()
        assertEquals(0, calls)
        assertFalse(FileLogger.remoteSink == null, "the shipper is attached to the logger")
        coroutineContext.cancelChildren()
    }

    // ---- over crd, in pieces (batch B7) ----

    /** A server's log file and both ways to it. [crd]/[stageA]: what the next call does; null = it arrives. */
    private class Log {
        val pieces = mutableListOf<String>()
        val whole = mutableListOf<String>()
        val file = StringBuilder()
        var crdOn = true
        /** Per piece: false = its answer is lost; the piece itself landed when [lostLands]. */
        var crd: (n: Int) -> Boolean = { true }
        var lostLands = true
        var stageA = true
        var holdMs = 0L

        fun piece(): (suspend (String, ByteArray) -> Boolean)? = if (!crdOn) null else { cmd, bytes ->
            assertEquals(LogShipper.remoteAppendCommand("app"), cmd)
            pieces += bytes.decodeToString()
            crd(pieces.size).also { if (it || lostLands) file.append(bytes.decodeToString()) }
        }

        fun flush(bytes: ByteArray): Boolean {
            whole += bytes.decodeToString()
            if (stageA) file.append(bytes.decodeToString())
            return stageA
        }

        val lines get() = file.lines().filter { it.startsWith("line ") }
    }

    private fun kotlinx.coroutines.test.TestScope.ship(log: Log): LogShipper = LogShipper(
        "app", this, liveSession = { null },
        execFlush = { cmd, bytes -> assertEquals(LogShipper.remoteAppendCommand("app"), cmd); log.flush(bytes) },
        background = kotlinx.coroutines.flow.MutableStateFlow(false),
        crdFlush = log::piece, holdMs = { log.holdMs },
    ).also { it.start() }

    /** 100 bytes with its newline. */
    private fun line(n: Int) = "line $n ".padEnd(99, 'x') + "\n"

    private fun kotlinx.coroutines.test.TestScope.tick() { advanceTimeBy(30_001); runCurrent() }

    @Test fun overCrdAFlushGoesInPiecesOfWholeLinesEachWithItsHeader() = runTest {
        assertEquals(com.clauderemote.session.service.crp.rpc.CrpPrescan.RULES.getValue("logship").stdin, LogShipper.PIECE_BYTES)
        val log = Log()
        val s = ship(log)
        repeat(1000) { s.offer(if (it % 3 == 0) line(it) else "line $it řeřicha\n") }
        tick()
        assertTrue(log.pieces.size > 2, "${log.pieces.size} pieces")
        assertEquals(emptyList(), log.whole)
        for (p in log.pieces) {
            assertTrue(p.encodeToByteArray().size <= 16 * 1024, "${p.encodeToByteArray().size}")
            assertTrue(p.startsWith("--- flush ") && p.endsWith("\n"), p.take(40))
            assertEquals(1, p.lines().count { it.startsWith("--- flush ") })
        }
        // each piece is as full as it gets: the next line would not have fit
        for ((a, b) in log.pieces.zipWithNext()) {
            assertTrue(a.encodeToByteArray().size + b.lines()[1].encodeToByteArray().size + 1 > 16 * 1024)
        }
        assertEquals((0 until 1000).toList(), log.lines.map { it.split(' ')[1].toInt() })
        tick()
        assertEquals(1000, log.lines.size, "delivered: nothing goes again")
        coroutineContext.cancelChildren()
    }

    @Test fun aLineThatJustFitsGoesOverCrdAndALongerOneTakesTheWholeBatchTheOtherWay() = runTest {
        val log = Log()
        val s = ship(log)
        val header = "--- flush 2026-12-24 12:00:00 +0000 ---\n".length
        s.offer("line 0\n"); s.offer("ř".repeat((16 * 1024 - header - 1) / 2).let { it + " ".repeat(16 * 1024 - header - 1 - 2 * it.length) + "\n" })
        tick()
        assertEquals(listOf(true, true), log.pieces.map { it.encodeToByteArray().size <= 16 * 1024 })
        assertEquals(16 * 1024, log.pieces[1].encodeToByteArray().size)
        s.offer("line 1\n"); s.offer("x".repeat(16 * 1024 - header) + "\n"); s.offer("line 2\n")
        tick()
        assertEquals(2, log.pieces.size, "none of this batch over crd")
        assertEquals(1, log.whole.size)
        assertEquals(listOf("line 0", "line 1", "line 2"), log.lines)
        coroutineContext.cancelChildren()
    }

    @Test fun withoutCrdItIsOneCallWithTheSameBytesAsEver() = runTest {
        val log = Log().apply { crdOn = false }
        val s = ship(log)
        repeat(1003) { s.offer(line(it)) }
        tick()
        assertEquals(emptyList(), log.pieces)
        val sent = log.whole.single()
        val header = sent.substringBefore('\n') + "\n"
        assertTrue(Regex("--- flush \\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d [+-]\\d{4} ---\n").matches(header), header)
        assertEquals(header + "[shipper dropped 3 lines]\n" + (3 until 1003).joinToString("") { line(it) }, sent)
        coroutineContext.cancelChildren()
    }

    @Test fun anOutageAfterEveryPieceLosesNoLineAndRepeatsOnePieceAtMost() = runTest {
        for (lands in listOf(true, false)) {
            val log = Log().apply { crd = { false }; lostLands = lands }
            val s = ship(log)
            repeat(1000) { s.offer(line(it)) }
            var outages = 0
            log.stageA = false // the other way is out too, for a while
            repeat(3) { tick(); tick(); outages++ }
            assertEquals(outages, log.pieces.size, "one piece per attempt over crd, nothing behind a lost one")
            assertEquals(outages, log.whole.size, "the attempt after a lost piece goes whole the other way")
            log.stageA = true
            tick(); tick()
            val n = log.lines.map { it.split(' ')[1].toInt() }
            assertEquals((0 until 1000).toList(), n.distinct().sorted(), "none lost")
            assertEquals((0 until 1000).toList(), n.takeLast(1000), "in order")
            val first = log.pieces[0].lines().count { it.startsWith("line ") }
            assertEquals(1000 + (if (lands) first * log.pieces.size else 0), n.size, "repeated: the lost pieces only")
            coroutineContext.cancelChildren(); runCurrent()
        }
    }

    @Test fun aPieceLostInTheMiddleKeepsWhatIsBehindItInOrderAheadOfNewLines() = runTest {
        val log = Log()
        val s = ship(log)
        log.crd = { n -> if (n == 3) s.offer(line(1000)); n != 3 } // logged while the piece is on its way
        repeat(1000) { s.offer(line(it)) }
        tick()
        assertEquals(3, log.pieces.size)
        tick()
        assertEquals(3, log.pieces.size, "the next attempt does not go over crd")
        val again = log.whole.single().lines().filter { it.startsWith("line ") }.map { it.split(' ')[1].toInt() }
        val delivered = log.pieces.take(2).sumOf { p -> p.lines().count { it.startsWith("line ") } }
        // the ring holds 1000: the lost piece, all behind it, then the new line
        assertEquals((delivered..1000).toList(), again)
        s.offer(line(1001))
        tick()
        assertEquals(4, log.pieces.size, "after it, crd is asked again")
        coroutineContext.cancelChildren()
    }

    @Test fun droppedLinesAreCountedOnce() = runTest {
        val log = Log().apply { crd = { it != 1 && it != 3 } }
        val s = ship(log)
        repeat(1007) { s.offer(line(it)) }
        tick() // the first piece is lost: its count stays
        assertEquals(listOf("[shipper dropped 7 lines]"), log.pieces[0].lines().filter { "dropped" in it })
        log.stageA = false
        tick()
        log.stageA = true
        assertEquals(1, log.whole[0].lines().count { it == "[shipper dropped 7 lines]" }, "still 7, not 14")
        tick() // over crd again: piece 2 arrives with the count, piece 3 is lost
        assertEquals(listOf("[shipper dropped 7 lines]"), log.pieces[1].lines().filter { "dropped" in it })
        assertFalse("dropped" in log.pieces[2])
        tick()
        assertFalse("dropped" in log.whole[1], "delivered with the piece that arrived")
        coroutineContext.cancelChildren()
    }

    @Test fun whileALostPieceMayStillRunNothingIsTakenOutNorSentEitherWay() = runTest {
        for (crd in listOf(true, false)) {
            val log = Log().apply { crdOn = crd; holdMs = 1 }
            val s = ship(log)
            repeat(1002) { s.offer(line(it)) }
            repeat(3) { tick() }
            assertEquals(0, log.pieces.size + log.whole.size)
            log.holdMs = 0
            tick()
            assertEquals((2 until 1002).toList(), log.lines.map { it.split(' ')[1].toInt() })
            assertEquals(1, Regex("shipper dropped 2 lines").findAll(log.file).count())
            coroutineContext.cancelChildren(); runCurrent()
        }
    }

    @Test fun anIdleHourWithARefusedCrdSendsNothingMore() = runTest {
        for (bg in listOf(false, true)) {
            val log = Log().apply { crd = { false }; lostLands = false }
            val s = LogShipper("app", this, liveSession = { null }, execFlush = { _, b -> log.flush(b) },
                background = kotlinx.coroutines.flow.MutableStateFlow(bg), crdFlush = log::piece, holdMs = { 0 })
            s.start()
            s.offer(line(0))
            advanceTimeBy(3_600_000); runCurrent()
            assertEquals(listOf(1, 1), listOf(log.pieces.size, log.whole.size), "the refused piece, the whole one, and silence")
            coroutineContext.cancelChildren(); runCurrent()
        }
    }

    @Test fun aFlushCancelledOrThrowingInAPieceKeepsItsLines() = runTest {
        var hang = true
        val got = mutableListOf<String>()
        val s = LogShipper("app", this, liveSession = { null }, execFlush = { _, b -> got += b.decodeToString(); true },
            background = kotlinx.coroutines.flow.MutableStateFlow(false),
            crdFlush = { { _, _ -> if (hang) kotlinx.coroutines.awaitCancellation() else throw java.io.IOException("gone") } })
        s.start(); s.offer("line 0\n")
        tick()
        coroutineContext.cancelChildren(); runCurrent()
        s.start(); tick()
        assertEquals(listOf("line 0"), got.single().lines().filter { it.startsWith("line ") })
        hang = false
        s.offer("line 1\n")
        tick(); tick()
        assertEquals(listOf("line 1"), got[1].lines().filter { it.startsWith("line ") })
        coroutineContext.cancelChildren()
    }
}
