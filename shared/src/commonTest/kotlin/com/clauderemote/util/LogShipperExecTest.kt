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
}
