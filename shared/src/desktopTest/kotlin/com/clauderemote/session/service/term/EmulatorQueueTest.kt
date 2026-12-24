package com.clauderemote.session.service.term

import kotlin.test.Test
import kotlin.test.assertEquals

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
}
