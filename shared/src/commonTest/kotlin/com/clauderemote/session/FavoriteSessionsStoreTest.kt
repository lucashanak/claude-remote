package com.clauderemote.session

import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.FavoriteSessionsStorage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The priority sessions' device half (davka-fav B3): optimistic toggles, the server's answer, reconcile rounds that
 * race a write, coalescing, the local copy. The server is a fake [write]; time is virtual.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FavoriteSessionsStoreTest {

    /** A fake server file per server; [gate] holds every write until completed (a slow link). */
    private class Server {
        val files = HashMap<String, MutableSet<String>>()
        val writes = mutableListOf<Triple<String, String, Boolean>>()
        var gate: CompletableDeferred<Unit>? = null
        var fail = false
        suspend fun write(serverId: String, name: String, add: Boolean): Set<String>? {
            writes += Triple(serverId, name, add)
            gate?.await()
            if (fail) return null
            val f = files.getOrPut(serverId) { linkedSetOf() }
            if (add) f.add(name) else f.remove(name)
            return f.toSet()
        }
        /** The server's conditional move: only a marked [old] moves to [new]; recorded as `old>new`. */
        suspend fun move(serverId: String, old: String, new: String): Set<String>? {
            writes += Triple(serverId, "$old>$new", true)
            gate?.await()
            if (fail) return null
            val f = files.getOrPut(serverId) { linkedSetOf() }
            if (f.remove(old)) f.add(new)
            return f.toSet()
        }
    }

    private fun TestScope.store(
        server: Server, storage: FavoriteSessionsStorage? = null, awaitWrites: suspend (String) -> Unit = {},
    ) = FavoriteSessionsStore(
        scope = backgroundScope,
        write = server::write,
        move = server::move,
        storage = storage,
        clock = { currentTime },
        io = StandardTestDispatcher(testScheduler),
        awaitWrites = awaitWrites,
    )

    @Test fun optimisticToggleShowsAtOnce() = runTest {
        val server = Server().apply { gate = CompletableDeferred() }
        val s = store(server)
        s.toggle("srv", "a")
        assertTrue(s.isPriority("srv", "a"), "shown before the server answered")
        runCurrent()
        assertEquals(1, server.writes.size)
        server.gate!!.complete(Unit)
        runCurrent()
        assertEquals(mapOf("srv" to setOf("a")), s.state.value)
        assertEquals(setOf("a"), server.files["srv"]?.toSet())
    }

    @Test fun failedWriteRevertsAndReportsError() = runTest {
        val server = Server().apply { fail = true }
        val s = store(server)
        val errors = mutableListOf<String>()
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) { s.errors.collect { errors += it } }
        runCurrent()
        s.toggle("srv", "a")
        assertTrue(s.isPriority("srv", "a"))
        runCurrent()
        assertFalse(s.isPriority("srv", "a"), "back where it was")
        assertEquals(1, errors.size, "said once: $errors")
        // a quiet removal (after a close) fails silently
        server.fail = false
        s.toggle("srv", "b"); runCurrent()
        server.fail = true
        s.removeAfterClose("srv", "b"); runCurrent()
        assertTrue(s.isPriority("srv", "b"))
        assertEquals(1, errors.size)
    }

    @Test fun roundStartedBeforeAckDoesNotRevert() = runTest {
        val server = Server().apply { gate = CompletableDeferred() }
        val s = store(server)
        advanceTimeBy(1_000)
        val roundStart = currentTime        // a reconcile round sends its exec now ...
        s.toggle("srv", "a"); runCurrent()  // ... the user marks a session meanwhile ...
        advanceTimeBy(500)
        s.importFromServer("srv", emptySet(), roundStart) // ... the round's (old) answer lands before the write's
        assertTrue(s.isPriority("srv", "a"), "the write in flight still shows")
        server.gate!!.complete(Unit); runCurrent() // the write's answer
        advanceTimeBy(500)
        s.importFromServer("srv", emptySet(), roundStart) // the same old round, landing after the answer
        assertTrue(s.isPriority("srv", "a"), "a round older than the answer does not undo it")
        // a round started after the answer is the server's truth (another device removed it)
        s.importFromServer("srv", emptySet(), currentTime)
        assertFalse(s.isPriority("srv", "a"))
    }

    @Test fun unknownSectionKeepsCache() = runTest {
        val s = store(Server())
        s.importFromServer("srv", setOf("a", "b"), currentTime)
        s.importFromServer("srv", null, currentTime + 1)
        assertEquals(mapOf("srv" to setOf("a", "b")), s.state.value)
        s.importFromServer("srv", emptySet(), currentTime + 2)
        assertEquals(emptyMap(), s.state.value, "a known empty set is the truth")
    }

    @Test fun rapidTogglesCoalesce() = runTest {
        val server = Server().apply { gate = CompletableDeferred() }
        val s = store(server)
        repeat(5) { s.toggle("srv", "a") } // on, off, on, off, on
        runCurrent()
        assertTrue(s.isPriority("srv", "a"), "shows the last tap")
        server.gate!!.complete(Unit); runCurrent()
        assertTrue(server.writes.size <= 2, "at most the write in flight and the last wish: ${server.writes}")
        assertEquals(setOf("a"), server.files["srv"]?.toSet())
        assertTrue(s.isPriority("srv", "a"))
        // an even number of taps ends where it started — and on the server too
        server.writes.clear()
        server.gate = CompletableDeferred()
        repeat(4) { s.toggle("srv", "a") } // off, on, off, on
        repeat(1) { s.toggle("srv", "a") } // off
        runCurrent()
        server.gate!!.complete(Unit); runCurrent()
        assertTrue(server.writes.size <= 2, "${server.writes}")
        assertEquals(emptySet<String>(), server.files["srv"]?.toSet())
        assertFalse(s.isPriority("srv", "a"))
    }

    @Test fun cacheSurvivesRestart() = runTest {
        val kv = FakeKeyValueStore()
        val server = Server()
        val first = store(server, FavoriteSessionsStorage(kv))
        first.toggle("srv", "a"); runCurrent()
        first.importFromServer("other", setOf("x y"), currentTime + 1)
        val second = store(server, FavoriteSessionsStorage(kv))
        assertEquals(mapOf("srv" to setOf("a"), "other" to setOf("x y")), second.state.value)
        second.forgetServer("other")
        assertEquals(mapOf("srv" to setOf("a")), store(server, FavoriteSessionsStorage(kv)).state.value, "a deleted server's key goes")
    }

    @Test fun removeAfterCloseSendsNothingForAnUnmarkedName() = runTest {
        val server = Server()
        val s = store(server)
        s.removeAfterClose("srv", "a"); runCurrent()
        assertEquals(0, server.writes.size)
        s.toggle("srv", "a"); runCurrent()
        s.removeAfterClose("srv", "a"); runCurrent()
        assertEquals(listOf(Triple("srv", "a", true), Triple("srv", "a", false)), server.writes)
        assertFalse(s.isPriority("srv", "a"))
    }

    @Test fun anUnusableNameIsRefusedWithoutAWrite() = runTest {
        val server = Server()
        val s = store(server)
        s.toggle("srv", "a\nb"); s.toggle("srv", " "); runCurrent()
        assertEquals(0, server.writes.size)
        assertEquals(emptyMap(), s.state.value)
    }

    /**
     * davka-fav R7 (T6/N17): a wish the server's answer already fulfils is never sent. Here two taps on b (on, off) while
     * a's write is on the wire: b ends where the server has it, so the only write is a's.
     */
    @Test fun aWishTheServerAlreadyHasSendsNoWrite() = runTest {
        val server = Server().apply { gate = CompletableDeferred() }
        val s = store(server)
        s.toggle("srv", "a"); runCurrent() // on the wire
        s.toggle("srv", "b"); s.toggle("srv", "b") // on, off: back where the server has it
        server.gate!!.complete(Unit); runCurrent()
        assertEquals(listOf(Triple("srv", "a", true)), server.writes)
        assertEquals(mapOf("srv" to setOf("a")), s.state.value)
    }

    /** davka-fav R12 (F5): a server deleted while its write is on the wire does not come back with the answer. */
    @Test fun aServerDeletedDuringAWriteStaysDeleted() = runTest {
        val kv = FakeKeyValueStore()
        val server = Server().apply { gate = CompletableDeferred() }
        val s = store(server, FavoriteSessionsStorage(kv))
        s.toggle("gone", "a"); runCurrent()
        s.forgetServer("gone")
        server.gate!!.complete(Unit); runCurrent()
        assertEquals(emptyMap(), s.state.value)
        assertEquals(emptyMap(), FavoriteSessionsStorage(kv).load(), "the deleted server's copy")
    }

    /** davka-fav R12 (F5): nor with a reconcile round (or a rename's answer) that was already under way. */
    @Test fun aServerDeletedDuringARoundStaysDeleted() = runTest {
        val kv = FakeKeyValueStore()
        val s = store(Server(), FavoriteSessionsStorage(kv))
        s.importFromServer("gone", setOf("a"), currentTime)
        s.forgetServer("gone")
        s.importFromServer("gone", setOf("a"), currentTime + 1)
        s.importAck("gone", setOf("b"))
        assertEquals(emptyMap(), s.state.value)
        assertEquals(emptyMap(), FavoriteSessionsStorage(kv).load())
    }

    /**
     * davka-fav R8 (N3): a tap on the old name that the server has not had yet follows the rename to the new name —
     * sent as the old name after the move, it would leave an orphan and the renamed session without its ★.
     */
    @Test fun aWaitingWishFollowsTheRename() = runTest {
        val server = Server().apply { gate = CompletableDeferred() }
        val s = store(server)
        s.toggle("srv", "x"); runCurrent() // something else on the wire
        s.toggle("srv", "old")              // waits behind it
        // the rename moved nothing (old was not marked yet) and answered the file
        s.afterRename("srv", "old", "new", setOf())
        server.gate!!.complete(Unit); runCurrent()
        assertEquals(listOf(Triple("srv", "x", true), Triple("srv", "new", true)), server.writes)
        assertEquals(setOf("x", "new"), server.files["srv"]?.toSet())
        assertTrue(s.isPriority("srv", "new") && !s.isPriority("srv", "old"))
    }

    /**
     * davka-fav R8 (F10): a tap on the old name already on the wire when the rename answered. Landing after the move it
     * adds the old name back (an orphan): a quiet removal of it follows, and the wish goes to the new name.
     */
    @Test fun aWishOnTheWireDuringTheRenameLeavesNoOrphan() = runTest {
        val server = Server().apply { gate = CompletableDeferred() }
        val s = store(server)
        s.toggle("srv", "old"); runCurrent() // on the wire
        s.afterRename("srv", "old", "new", setOf()) // the move found nothing to move
        server.gate!!.complete(Unit); runCurrent() // ... and the add of old lands after it
        assertEquals(
            listOf(Triple("srv", "old", true), Triple("srv", "new", true), Triple("srv", "old", false)),
            server.writes,
        )
        assertEquals(setOf("new"), server.files["srv"]?.toSet(), "no orphan, the mark on the renamed session")
        assertEquals(mapOf("srv" to setOf("new")), s.state.value)
    }

    /**
     * davka-fav kolo 3 V1 (adv R2): the rename landed but its move of the mark got no answer (lock busy > 1 s, the
     * check path). The server still holds the old name; the store moves the mark itself, quietly — since kolo 5 (W6)
     * as the server's conditional move, never a blind add. With an answer (the move's ack is the truth) nothing is sent.
     */
    @Test fun aRenameWhoseMoveGotNoAnswerMovesTheMarkItself() = runTest {
        val server = Server().apply { files["srv"] = linkedSetOf("old", "other") }
        val s = store(server)
        s.importFromServer("srv", setOf("old", "other"), currentTime)
        s.afterRename("srv", "old", "new", null)
        assertEquals(mapOf("srv" to setOf("new", "other")), s.state.value, "shown moved at once")
        runCurrent()
        assertEquals(listOf(Triple("srv", "old>new", true)), server.writes)
        assertEquals(setOf("new", "other"), server.files["srv"]?.toSet(), "the mark on the renamed session, no orphan")
        assertEquals(mapOf("srv" to setOf("new", "other")), s.state.value)

        // the move answered: its ack is the server's word, nothing more to send
        server.writes.clear()
        s.afterRename("srv", "other", "other2", setOf("new", "other2"))
        runCurrent()
        assertEquals(emptyList(), server.writes)
        // an unmarked old name: nothing to move
        s.afterRename("srv", "plain", "plain2", null)
        runCurrent()
        assertEquals(emptyList(), server.writes)
    }

    /**
     * kolo 5 W6 (adv B7): this device's copy still has the old name marked, but another device took the ★ off
     * meanwhile (the server's file has no old name). The redo of an unanswered move moves nothing — no ★ comes back.
     */
    @Test fun theRedoOfAnUnansweredMoveBringsBackNoMarkTakenOffElsewhere() = runTest {
        val server = Server().apply { files["srv"] = linkedSetOf("other") }
        val s = store(server)
        s.importFromServer("srv", setOf("old", "other"), currentTime) // older than the other device's removal
        s.afterRename("srv", "old", "new", null)
        runCurrent()
        assertEquals(listOf(Triple("srv", "old>new", true)), server.writes)
        assertEquals(setOf("other"), server.files["srv"]?.toSet())
        assertEquals(mapOf("srv" to setOf("other")), s.state.value)
    }

    @Test fun theRenamesAnswerIsTheTruthAndOutranksAnOlderRound() = runTest {
        val s = store(Server())
        s.importFromServer("srv", setOf("old"), currentTime)
        advanceTimeBy(10)
        val roundStart = currentTime
        advanceTimeBy(10)
        s.importAck("srv", setOf("new"))
        s.importFromServer("srv", setOf("old"), roundStart)
        assertEquals(mapOf("srv" to setOf("new")), s.state.value)
    }

    // ---- a write whose answer was lost (batch B7) ----

    /** The add was lost on the way back, still runs, and lands while the next write waits for its time to be over. */
    @Test fun afterALostAddTheOppositeTapWinsEvenWhenTheAddLandsLate() = runTest {
        val server = Server().apply { fail = true }
        val over = CompletableDeferred<Unit>()
        var waits = 0
        val s = store(server) { if (waits++ > 0) over.await() }
        s.set("srv", "a", add = true); runCurrent()
        assertFalse(s.isPriority("srv", "a"), "shown as before")
        s.set("srv", "a", add = false); runCurrent()
        assertEquals(1, server.writes.size, "held back while the add may still run")
        s.importFromServer("srv", emptySet(), currentTime) // a round that read the file before the add landed
        server.files["srv"] = linkedSetOf("a")             // the late add
        server.fail = false
        over.complete(Unit); runCurrent()
        assertEquals(listOf(Triple("srv", "a", true), Triple("srv", "a", false)), server.writes)
        assertEquals(emptySet<String>(), server.files["srv"]?.toSet(), "the last wish")
        // answered: what the server has needs no write again
        s.set("srv", "a", add = false); runCurrent()
        assertEquals(2, server.writes.size)
    }

    @Test fun tapsMadeWhileAnEarlierWriteMayStillRunEndInOneWrite() = runTest {
        val server = Server().apply { fail = true }
        var over = CompletableDeferred(Unit)
        val asked = mutableListOf<String>()
        val s = store(server) { asked += it; over.await() }
        s.toggle("srv", "a"); over = CompletableDeferred(); runCurrent() // nothing went out yet
        over.complete(Unit); runCurrent()
        assertEquals(1, server.writes.size, "its answer is lost")
        server.fail = false
        over = CompletableDeferred()
        s.toggle("srv", "a"); runCurrent()
        s.toggle("srv", "a"); runCurrent()
        s.toggle("srv", "a"); runCurrent()
        assertTrue(s.isPriority("srv", "a"), "shown meanwhile")
        s.toggle("srv", "a"); runCurrent()
        assertEquals(1, server.writes.size)
        over.complete(Unit); runCurrent()
        assertEquals(listOf(Triple("srv", "a", true), Triple("srv", "a", false)), server.writes, "the last wish, once")
        assertEquals(setOf("srv"), asked.toSet())
    }

    @Test fun everyWriteWaitsNotOnlyTheFirst() = runTest {
        val server = Server()
        var waits = 0
        val s = store(server) { waits++ }
        s.toggle("srv", "a"); s.toggle("srv", "b"); runCurrent()
        assertEquals(2, server.writes.size)
        assertTrue(waits >= 2, "$waits")
    }

    @Test fun aLostWriteIsNotRepeatedByItself() = runTest {
        val server = Server().apply { fail = true }
        val s = store(server)
        s.toggle("srv", "a"); runCurrent()
        server.fail = false
        advanceTimeBy(60_000); runCurrent()
        assertEquals(1, server.writes.size)
        // another name's answer is the whole file: nothing is unsure any more
        s.toggle("srv", "b"); runCurrent()
        s.set("srv", "a", add = false); runCurrent()
        assertEquals(2, server.writes.size)
    }

    @Test fun aRenamesAnswerEndsTheDoubtToo() = runTest {
        val server = Server().apply { fail = true }
        val s = store(server)
        s.toggle("srv", "a"); runCurrent()
        s.importAck("srv", setOf("b"))
        s.set("srv", "a", add = false); runCurrent()
        assertEquals(1, server.writes.size, "the rename's answer has no a")
    }
}
