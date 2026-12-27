package com.clauderemote.session.service.term

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EmulatorQueueTest {
    private val told = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val q = EmulatorQueue()
    private val buf = CharArray(4)
    private fun read() = q.read(buf, 0, buf.size).let { if (it < 0) null else String(buf, 0, it) }
    private fun piece(text: String) = q.offer(text) { told += "$text:$it" }

    @Test fun aPieceIsWorkedInWhenTheReaderAsksForMore() {
        piece("abcdef"); q.offer("gh")
        assertEquals("abcd", read()); assertEquals("ef", read())
        assertEquals(emptyList(), told.toList(), "handed over, not worked in yet")
        assertEquals("gh", read())
        assertEquals(listOf("abcdef:true"), told.toList())
    }

    @Test fun aPieceWithoutTextWaitsForWhatIsBeforeIt() {
        q.offer("ab"); piece("")
        assertEquals("ab", read())
        assertEquals(emptyList(), told.toList())
        q.offer("c")
        assertEquals("c", read())
        assertEquals(listOf(":true"), told.toList())
    }

    @Test fun aClosedQueueTellsEveryPieceOnce() {
        piece("ab"); piece("cd")
        assertEquals("ab", read())
        q.close()
        piece("ef")
        assertEquals(null, read())
        assertEquals(listOf("ab:true", "cd:false", "ef:false"), told.sorted())
    }

    /** By the piece the reader works in, not by the time. */
    @Test fun replayingIsTrueExactlyWhileTheReaderIsAtStoredText() {
        val buf = CharArray(4)
        q.offer("live"); q.offer("stored", stored = true); q.offer("on")
        val seen = List(4) { val n = q.read(buf, 0, 4); String(buf, 0, n) to q.replaying }
        assertEquals(listOf("live" to false, "stor" to true, "ed" to true, "on" to false), seen)
        q.offer("s", stored = true); q.read(buf, 0, 4)
        assertTrue(q.replaying)
        val waiting = kotlin.concurrent.thread { q.read(buf, 0, 4) }
        val end = System.currentTimeMillis() + 3_000
        while (q.replaying && System.currentTimeMillis() < end) Thread.sleep(5)
        assertFalse(q.replaying, "worked in: it waits for more")
        q.close(); waiting.join()
    }
}
