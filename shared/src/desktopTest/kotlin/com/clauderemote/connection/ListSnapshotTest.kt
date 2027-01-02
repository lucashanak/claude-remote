package com.clauderemote.connection

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ListSnapshotTest {
    /** With `toList()` in its place this throws within milliseconds. */
    @Test fun theLastOneMayGoWhileTheListIsRead() {
        val list = CopyOnWriteArrayList<Int>()
        val stop = AtomicBoolean()
        val writer = thread { while (!stop.get()) { list.add(1); list.remove(1) } }
        try {
            val until = System.nanoTime() + 1_000_000_000
            var sizes = 0
            while (System.nanoTime() < until) sizes = maxOf(sizes, list.snapshot().size)
            assertTrue(sizes <= 1)
        } finally {
            stop.set(true); writer.join()
        }
    }

    @Test fun thePoolReadsItsListsOnlyThisWay() {
        val pool = File("src/commonMain/kotlin/com/clauderemote/connection/ServerTransportPool.kt").readText()
        assertEquals(emptyList(), Regex("""\b(transports|closing|oldEnds)\.toList\(\)""").findAll(pool).map { it.value }.toList())
    }
}
