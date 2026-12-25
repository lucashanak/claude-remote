package com.clauderemote.session.service.crp

import com.clauderemote.session.service.crp.layer.WriteFence
import com.clauderemote.util.Stopwatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WriteFenceTest {
    /** How long the device slept: only the wall clock counts it, the coroutines' timer does not. */
    private var slept = 0L

    @AfterTest
    fun clear() = WriteFence.resetForTest()

    private fun fenced(body: suspend TestScope.() -> Unit) = runTest {
        WriteFence.clock = Stopwatch({ currentTime }, { currentTime + slept })
        body()
    }

    private fun TestScope.waiter(server: String = "a", group: String = "fav"): Job =
        backgroundScope.launch { WriteFence.await(server, group) }.also { runCurrent() }

    private fun TestScope.after(ms: Long) { advanceTimeBy(ms); runCurrent() }

    @Test
    fun withoutAWriteNothingWaits() = fenced {
        WriteFence.await("a", "fav")
        assertEquals(0, currentTime)
        assertEquals(0, WriteFence.leftMs("a", "fav"))
    }

    @Test
    fun anUnknownWriteHoldsItsGroupUntilTwoSecondsBehindItsTime() = fenced {
        WriteFence.sent("a", "fav", 5_000)
        assertEquals(7_000, WriteFence.leftMs("a", "fav"))
        val w = waiter()
        after(6_999)
        assertFalse(w.isCompleted)
        assertEquals(1, WriteFence.leftMs("a", "fav"))
        after(1)
        assertTrue(w.isCompleted)
        assertEquals(0, WriteFence.leftMs("a", "fav"))
    }

    @Test
    fun aSettledWriteLetsGoAtOnce() = fenced {
        val t = WriteFence.sent("a", "fav", 5_000)
        val w = waiter()
        after(10)
        t.settled()
        runCurrent()
        assertTrue(w.isCompleted)
        assertEquals(10, currentTime)
        t.settled() // twice is harmless
        assertEquals(0, WriteFence.leftMs("a", "fav"))
    }

    @Test
    fun otherServersAndGroupsDoNotWait() = fenced {
        WriteFence.sent("a", "fav", 5_000)
        WriteFence.await("b", "fav")
        WriteFence.await("a", "claudemd")
        assertEquals(0, currentTime)
        WriteFence.sent("b", "logship", 5_000)
        assertEquals(0, WriteFence.leftMs("a", "logship"))
        assertEquals(7_000, WriteFence.leftMs("b", "logship"))
    }

    @Test
    fun everyOpenWriteOfTheGroupCounts() = fenced {
        val long = WriteFence.sent("a", "fav", 15_000)
        val short = WriteFence.sent("a", "fav", 1_000)
        val w = waiter()
        short.settled()
        runCurrent()
        assertFalse(w.isCompleted)
        assertEquals(17_000, WriteFence.leftMs("a", "fav"))
        after(3_500) // a third write clears nothing that is still open
        WriteFence.sent("a", "fav", 1_000).settled()
        runCurrent()
        assertFalse(w.isCompleted)
        long.settled()
        runCurrent()
        assertTrue(w.isCompleted)
    }

    @Test
    fun aWriteSentWhileOneWaitsIsWaitedForToo() = fenced {
        WriteFence.sent("a", "fav", 1_000)
        val w = waiter()
        after(2_500)
        WriteFence.sent("a", "fav", 1_000)
        after(600)
        assertFalse(w.isCompleted)
        after(2_400)
        assertTrue(w.isCompleted)
    }

    /**
     * The wall clock is not asked: one set forward would let a write go while the older one may still run. In the source, as
     * nobody can set the clock of the machine the test runs on.
     */
    @Test
    fun theFenceKnowsNoWallClock() {
        val code = java.io.File("src/commonMain/kotlin/com/clauderemote/session/service/crp/layer/WriteFence.kt").readLines()
            .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }.joinToString("\n")
        assertTrue("System.nanoTime()" in code)
        assertFalse("currentTimeMillis" in code || "Stopwatch.SYSTEM" in code || "Instant" in code, code)
        assertEquals(2, Regex("""Stopwatch\(MONOTONIC, MONOTONIC\)""").findAll(code).count())
    }

    /** The timer of a coroutine stands still while the device sleeps; a clock that counts the sleep is believed. */
    @Test
    fun aSleepOfTheDeviceCounts() = fenced {
        WriteFence.sent("a", "fav", 15_000)
        val w = waiter()
        after(500)
        slept = 60_000
        assertEquals(0, WriteFence.leftMs("a", "fav"))
        after(1_000)
        assertTrue(w.isCompleted)
    }

    @Test
    fun aCancelledWaiterChangesNothing() = fenced {
        WriteFence.sent("a", "fav", 5_000)
        val started = CompletableDeferred<Unit>()
        val w = backgroundScope.launch { started.complete(Unit); WriteFence.await("a", "fav") }
        runCurrent()
        started.await()
        w.cancelAndJoin()
        assertEquals(7_000, WriteFence.leftMs("a", "fav"))
    }
}
