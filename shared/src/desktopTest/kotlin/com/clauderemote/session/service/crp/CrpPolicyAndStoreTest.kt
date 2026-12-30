package com.clauderemote.session.service.crp

import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpIds
import com.clauderemote.session.service.crp.conn.CrpKeyValueStore
import com.clauderemote.session.service.crp.conn.CrpLog
import com.clauderemote.session.service.crp.conn.CrpLogLimiter
import com.clauderemote.session.service.crp.conn.CrpRetryPolicy
import com.clauderemote.session.service.crp.conn.CrpRetryPolicy.Decision
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The pure rules behind `CrpConnection` (dodatek D3) and the `att`/`ie` store shape (KH-18/KK-20), in isolation. */
class CrpPolicyAndStoreTest {
    private val min = 60_000L

    @Test
    fun strikesCountOnlyHungAndProtoWithinTenMinutes() {
        val p = CrpRetryPolicy(Random(1))
        assertIs<Decision.Retry>(p.decide(CrpCause.HUNG, null, 0, true))
        assertIs<Decision.Retry>(p.decide(CrpCause.PROTO, null, 1 * min, true))
        for (c in listOf(CrpCause.EOF, CrpCause.BUSY, CrpCause.TIMEOUT, CrpCause.DAEMON_DOWN, CrpCause.STALE, CrpCause.NO_CHANNEL)) {
            assertIs<Decision.Retry>(p.decide(c, 1_000, 2 * min, true), "$c is no strike")
        }
        assertEquals(2, p.strikes(2 * min))
        // the first strike leaves the window at 10 min: a third strike at 10:30 is still only the second within it
        assertIs<Decision.Retry>(p.decide(CrpCause.HUNG, null, 10 * min + 30_000, true))
        assertEquals(Decision.Off("strikes"), p.decide(CrpCause.PROTO, null, 10 * min + 40_000, true))
    }

    @Test
    fun supersededTwiceInTenMinutesIsOffOnceIsAMinuteOfQuiet() {
        val p = CrpRetryPolicy(Random(1))
        assertEquals(Decision.Retry(60_000), p.decide(CrpCause.SUPERSEDED, null, 0, true))
        assertEquals(Decision.Retry(60_000), p.decide(CrpCause.SUPERSEDED, null, 10 * min, true))
        assertEquals(Decision.Off("superseded"), p.decide(CrpCause.SUPERSEDED, null, 15 * min, true))
    }

    @Test
    fun parkingCausesWaitForTheNextBootstrap() {
        val p = CrpRetryPolicy(Random(1))
        for (c in listOf(CrpCause.ABSENT, CrpCause.VERSION, CrpCause.OFF)) assertEquals(Decision.Park, p.decide(c, null, 0, true))
    }

    /** dodatek 2 P5 (RA-3): a retryMs above the 300 s cap counts as the cap, before and after the jitter. */
    @Test
    fun retryMsAboveTheCapWaitsAtMostTheCap() {
        for (seed in 1..20) {
            val p = CrpRetryPolicy(Random(seed))
            val s = assertIs<Decision.Retry>(p.decide(CrpCause.SHUTDOWN, 1L shl 53, 0, true))
            assertTrue(s.delayMs in 0..300_000, "shutdown ${s.delayMs}")
            val b = assertIs<Decision.Retry>(p.decide(CrpCause.BUSY, 1L shl 53, 10 * min, true))
            assertTrue(b.delayMs in 0..300_000, "busy ${b.delayMs}")
            val near = assertIs<Decision.Retry>(CrpRetryPolicy(Random(seed)).decide(CrpCause.BUSY, 299_000, 0, true))
            assertTrue(near.delayMs in 299_000..300_000, "near the cap ${near.delayMs}")
            val small = assertIs<Decision.Retry>(CrpRetryPolicy(Random(seed)).decide(CrpCause.BUSY, 2_000, 0, true))
            assertTrue(small.delayMs in 2_000..3_000, "below the cap the jitter stays ${small.delayMs}")
            // the policy holds for any Long, not only the 53 bits the decoder admits: no overflow into a negative wait
            val max = assertIs<Decision.Retry>(CrpRetryPolicy(Random(seed)).decide(CrpCause.BUSY, Long.MAX_VALUE, 0, true))
            assertTrue(max.delayMs in 0..300_000, "Long.MAX_VALUE ${max.delayMs}")
        }
    }

    @Test
    fun aConnectionThatStayedUpResetsTheBackoff() {
        val p = CrpRetryPolicy(Random(1))
        assertEquals(Decision.Retry(5_000), p.decide(CrpCause.EOF, null, 0, true))
        assertEquals(Decision.Retry(10_000), p.decide(CrpCause.EOF, null, 1 * min, true, upMs = 59_000))
        assertEquals(Decision.Retry(5_000), p.decide(CrpCause.EOF, null, 3 * min, true, upMs = 60_000))
    }

    @Test
    fun shutdownAndBusyHonourRetryMsWithSpreadNeverShorter() {
        repeat(20) { seed ->
            val p = CrpRetryPolicy(Random(seed))
            val s = (p.decide(CrpCause.SHUTDOWN, 4_000, 0, true) as Decision.Retry).delayMs
            assertTrue(s in 4_000..6_000, "$s")
            val b = (p.decide(CrpCause.BUSY, 1_000, 10 * min, true) as Decision.Retry).delayMs
            assertTrue(b in 1_000..1_500, "$b")
        }
        val p = CrpRetryPolicy(Random(1))
        p.decide(CrpCause.SHUTDOWN, 4_000, 0, true)
        assertEquals(Decision.Retry(5_000), p.decide(CrpCause.SHUTDOWN, 4_000, 59_000, true))
        assertTrue((p.decide(CrpCause.SHUTDOWN, 4_000, 59_000 + 61_000, true) as Decision.Retry).delayMs in 4_000..6_000)
    }

    @Test
    fun reconnectCapSixPerTenMinutes() {
        val p = CrpRetryPolicy(Random(1))
        repeat(5) { p.onAttempt(it * 1_000L) }
        assertEquals(Decision.Retry(5_000), p.decide(CrpCause.EOF, null, 5_000, true))
        p.onAttempt(6_000)
        assertEquals(Decision.Retry(300_000), p.decide(CrpCause.EOF, null, 7_000, true))
        assertEquals(Decision.Retry(20_000), p.decide(CrpCause.EOF, null, 11 * min, true)) // the window moved on
    }

    /** What a dead transport brought about; never a wait the daemon asked for, a strike of the protocol or the cap. */
    @Test
    fun aNewTransportCutsOnlyTheWaitsOfADeadOneAndNotTheCap() {
        val p = CrpRetryPolicy(Random(1))
        val cut = setOf(CrpCause.EOF, CrpCause.TIMEOUT, CrpCause.NO_CHANNEL, CrpCause.TERM_SILENT, CrpCause.HUNG)
        for (c in CrpCause.entries) assertEquals(c in cut, p.cutByTransport(c, 0, false), "$c")
        repeat(6) { p.onAttempt(it * 1_000L) }
        assertEquals(false, p.cutByTransport(CrpCause.EOF, 7_000, false), "the cap holds")
        assertEquals(true, p.cutByTransport(CrpCause.EOF, 7_000, true), "a terminal's cap is its own")
        assertEquals(true, p.cutByTransport(CrpCause.EOF, 11 * min, false), "the window moved on")
    }

    // ---- store ----

    @Test
    fun attIsWrittenSynchronouslyPerServerUnderAMutexAndIeIsStable() = runBlocking {
        val map = java.util.concurrent.ConcurrentHashMap<String, String>()
        val writes = java.util.Collections.synchronizedList(ArrayList<String>())
        val store = CrpKeyValueStore(read = { map[it] }, writeSync = { k, v -> writes += "$k=$v"; map[k] = v }, io = Dispatchers.Default)
        val got = (1..50).map { async(Dispatchers.Default) { store.nextAttempt("srv-a") } }.awaitAll()
        assertEquals((1L..50L).toList(), got.sorted(), "no lost increment")
        assertEquals("50", map[CrpKeyValueStore.attKey("srv-a")])
        assertEquals(1L, store.nextAttempt("srv-b"), "per server")
        val ie = store.inputEpoch("srv-a")
        assertTrue(Regex("[0-9a-f]{16}").matches(ie))
        assertEquals(ie, store.inputEpoch("srv-a"))
        assertTrue(ie != store.inputEpoch("srv-b"))
        // a fresh instance over the same storage (app restart): att continues above the last one sent
        val again = CrpKeyValueStore(read = { map[it] }, writeSync = { k, v -> map[k] = v }, io = Dispatchers.Default)
        assertEquals(51L, again.nextAttempt("srv-a"))
        assertEquals(ie, again.inputEpoch("srv-a"))
        assertTrue(writes.all { it.startsWith("crp.att.") || it.startsWith("crp.ie.") })
    }

    @Test
    fun idsAndLogWords() {
        assertEquals(16, CrpIds.link("x").length)
        assertTrue(CrpIds.link("lan") != CrpIds.link("cf"))
        assertEquals("android-706cbd7b", CrpIds.dev("android-706cbd7b"))
        assertEquals("ab.c_d-e", CrpIds.dev("a b/ř.c_d-e"))
        assertEquals(64, CrpIds.dev("x".repeat(100)).length)
        assertEquals("text:kill_-", CrpLog.word("text:kill -"))
        assertEquals(32, CrpLog.word("a".repeat(40)).length)
        assertEquals("", CrpLog.word(null))
    }

    @Test
    fun logLimiterWritesOneLinePerWindowWithTheHeldBackCount() {
        var now = 0L
        val l = CrpLogLimiter({ now }, 60_000)
        assertEquals(0, l.admit("k"))
        now = 10_000; assertEquals(null, l.admit("k"))
        now = 20_000; assertEquals(null, l.admit("k"))
        assertEquals(0, l.admit("other"))
        now = 60_000; assertEquals(2, l.admit("k"))
    }
}
