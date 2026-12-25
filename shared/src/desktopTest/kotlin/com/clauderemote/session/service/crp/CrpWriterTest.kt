package com.clauderemote.session.service.crp

import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.codec.CrpCodec
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpLink
import com.clauderemote.session.service.crp.conn.CrpNotSent
import com.clauderemote.session.service.crp.conn.CrpPipe
import com.clauderemote.session.service.crp.conn.CrpWriter
import com.clauderemote.session.service.crp.input.InOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Batch B7: which of the frames waiting in [CrpWriter] goes next. */
@OptIn(ExperimentalCoroutinesApi::class)
class CrpWriterTest {
    private companion object {
        const val PIECE_MS = 100L
    }

    /** Takes [PIECE_MS] per piece; [room] null = room at once. */
    private open class Pipe : CrpPipe {
        val pieces = ArrayList<ByteArray>()
        var room: CompletableDeferred<Unit>? = null
        override suspend fun read(): ByteArray? = null
        override suspend fun write(bytes: ByteArray) { delay(PIECE_MS); pieces += bytes }
        override suspend fun awaitRoom() { room?.await() }
        override fun exitStatus(): Int? = null
        override fun close() {}
    }

    private fun TestScope.writer(pipe: CrpPipe, failures: AtomicInteger = AtomicInteger()) =
        CrpWriter(pipe, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }) { failures.incrementAndGet() }

    private fun frame(type: CrpType, blob: Int = 0) =
        CrpCodec.encode(type, buildJsonObject { put("t", 1) }, if (blob > 0) ByteArray(blob) else null)

    private val bulkBytes = 2 * CrpWriter.CHUNK

    /** Hands [frames] to the writer in this order, the names of the started ones go to [started]. */
    private fun TestScope.queue(w: CrpWriter, started: MutableList<String>, vararg frames: Pair<String, ByteArray>): List<Job> =
        frames.map { (name, b) -> backgroundScope.launch { w.write(b) { started += name } }.also { runCurrent() } }

    @Test fun controlGoesBeforeShortFramesAndThoseBeforeBulk() = runTest {
        val pipe = Pipe()
        val w = writer(pipe)
        val started = ArrayList<String>()
        queue(
            w, started,
            "bulk1" to frame(CrpType.RPC, bulkBytes), "bulk2" to frame(CrpType.RPC, bulkBytes), "rpc" to frame(CrpType.RPC),
            "ack" to frame(CrpType.ACK), "in" to frame(CrpType.IN, 5), "ping" to frame(CrpType.PING), "state" to frame(CrpType.STATE),
            "pong" to frame(CrpType.PONG), "ping2" to frame(CrpType.PING), "hello" to Crp.MAGIC + frame(CrpType.HELLO),
        )
        assertEquals(listOf("bulk1"), started)
        advanceTimeBy(60_000); runCurrent()
        // bulk2 passes ack and in: 5 control frames and rpc, ack, in are the 8 it lets by
        assertEquals(listOf("bulk1", "ping", "state", "pong", "ping2", "hello", "rpc", "ack", "in", "bulk2"), started)
        assertEquals(0, w.stalledMs(testScheduler.currentTime + 60_000), "the writer is idle")
    }

    /** Batch B7: a stdin is bulk however small it is; an RPC without one, or with an empty one, is short up to one piece. */
    @Test fun anRpcWithAStdinIsBulkWhateverItsSize() = runTest {
        val w = writer(Pipe())
        val started = ArrayList<String>()
        fun rpc(cmd: String, stdin: ByteArray?) = CrpCodec.encode(CrpType.RPC, buildJsonObject { put("cmd", cmd) }, stdin)
        val long = "a".repeat(300) // a header of more than 255 bytes: both bytes of its length count
        queue(
            w, started, "first" to frame(CrpType.PING), "stdin1" to rpc("x", ByteArray(1)), "stdin2" to rpc(long, ByteArray(1)),
            "big" to rpc("a".repeat(CrpWriter.CHUNK), null), "plain" to rpc("x", null), "long" to rpc(long, null),
            "empty" to rpc("x", ByteArray(0)),
        )
        advanceTimeBy(60_000); runCurrent()
        assertEquals(listOf("first", "plain", "long", "empty", "stdin1", "stdin2", "big"), started)
    }

    /** A frame that started is never cut: the PING that came during its first piece waits for the last one. */
    @Test fun aFrameThatStartedIsFinishedBeforeAPing() = runTest {
        val pipe = Pipe()
        val w = writer(pipe)
        val bulk = frame(CrpType.RPC, bulkBytes)
        val ping = frame(CrpType.PING)
        queue(w, ArrayList(), "bulk" to bulk, "ping" to ping)
        advanceTimeBy(60_000); runCurrent()
        assertEquals((bulk + ping).toList(), pipe.pieces.flatMap { it.toList() })
        assertTrue(pipe.pieces.all { it.size <= CrpWriter.CHUNK })
    }

    /** Every type but RPC keeps its order whatever the size: SUB/UNSUB/ACK of the streams, INs, and bulk among itself. */
    @Test fun theOrderWithinAStreamStays() = runTest {
        val w = writer(Pipe())
        val started = ArrayList<String>()
        val big = CrpCodec.encode(CrpType.ACK, buildJsonObject { put("x", "a".repeat(bulkBytes)) })
        queue(
            w, started,
            "first" to frame(CrpType.PING), "bulk1" to frame(CrpType.RPC, bulkBytes), "bulk2" to frame(CrpType.RPC, CrpWriter.CHUNK),
            "sub" to frame(CrpType.SUB), "bigAck" to big, "bigIn" to frame(CrpType.IN, bulkBytes),
            "unsub" to frame(CrpType.UNSUB), "in" to frame(CrpType.IN, 1), "sub2" to frame(CrpType.SUB),
        )
        advanceTimeBy(60_000); runCurrent()
        assertEquals(listOf("first", "sub", "bigAck", "bigIn", "unsub", "in", "sub2", "bulk1", "bulk2"), started)
    }

    /** The choice is made when the pipe has room: a PING that came while a bulk frame waited for it goes first. */
    @Test fun aPingPassesABulkFrameThatStillWaitsForRoom() = runTest {
        val pipe = Pipe()
        val room = CompletableDeferred<Unit>()
        pipe.room = room
        val w = writer(pipe)
        val started = ArrayList<String>()
        queue(w, started, "bulk" to frame(CrpType.RPC, bulkBytes), "ack" to frame(CrpType.ACK), "ping" to frame(CrpType.PING))
        assertEquals(emptyList(), started)
        room.complete(Unit)
        advanceTimeBy(60_000); runCurrent()
        assertEquals(listOf("ping", "ack", "bulk"), started)
    }

    /** No class starves: under a flood of the classes above it a waiting frame lets 8 others pass, each bulk frame anew. */
    @Test fun aFloodOfHigherFramesNeverStarvesALowerClass() = runTest {
        for ((flood, waiting) in listOf(
            frame(CrpType.ACK) to frame(CrpType.RPC, bulkBytes), // short over bulk
            frame(CrpType.PING) to frame(CrpType.RPC, bulkBytes), // control over bulk
            frame(CrpType.PING) to frame(CrpType.ACK), // control over short
        )) {
            val w = writer(Pipe())
            val started = ArrayList<String>()
            queue(w, started, *Array(3) { "f" to flood }, "low1" to waiting, "low2" to waiting)
            val feeder = backgroundScope.launch { while (true) { launch { w.write(flood) { started += "f" } }; delay(PIECE_MS / 2) } }
            advanceTimeBy(60 * PIECE_MS); runCurrent()
            val low1 = started.indexOf("low1")
            val low2 = started.indexOf("low2")
            assertEquals(1 + CrpWriter.MAX_OVERTAKEN, low1, "$started") // the frame being written, then 8 that pass
            assertEquals(low1 + 1 + CrpWriter.MAX_OVERTAKEN, low2, "$started")
            feeder.cancelAndJoin()
        }
    }

    /** With all three classes waiting for good, each one moves on. */
    @Test fun threeFloodedClassesAllMove() = runTest {
        val w = writer(Pipe())
        val started = ArrayList<String>()
        val kinds = listOf("control" to frame(CrpType.PING), "short" to frame(CrpType.ACK), "bulk" to frame(CrpType.RPC, bulkBytes))
        repeat(60) { queue(w, started, *kinds.toTypedArray()) }
        val first = started.toList()
        advanceTimeBy(30 * PIECE_MS); runCurrent()
        val then = started.drop(first.size)
        for ((k, _) in kinds) assertTrue(then.count { it == k } >= 2, "$k starves: $started")
        assertTrue(then.count { it == "control" } > then.count { it == "short" } + then.count { it == "bulk" }, "$started")
    }

    /** Two classes overtaken long enough at once: the lowest goes first, then the other one, both before the control frames. */
    @Test fun ofTwoClassesThatAreDueTheLowestGoesFirst() = runTest {
        val w = writer(Pipe())
        val started = ArrayList<String>()
        queue(
            w, started,
            "first" to frame(CrpType.PING), "ack" to frame(CrpType.ACK), "bulk" to frame(CrpType.RPC, bulkBytes),
            *Array(CrpWriter.MAX_OVERTAKEN + 1) { "ping" to frame(CrpType.PING) },
        )
        advanceTimeBy(60_000); runCurrent()
        assertEquals(listOf("first") + List(CrpWriter.MAX_OVERTAKEN) { "ping" } + listOf("bulk", "ack", "ping"), started)
    }

    /** A frame of a lower class that was due counts as one that passed: the ACK is next after 7 PINGs and the bulk frame. */
    @Test fun aLowerClassThatPassedCountsToo() = runTest {
        val w = writer(Pipe())
        val started = ArrayList<String>()
        queue(
            w, started, "first" to frame(CrpType.PING), "bulk" to frame(CrpType.RPC, bulkBytes),
            *Array(CrpWriter.MAX_OVERTAKEN + 4) { "ping" to frame(CrpType.PING) },
        )
        advanceTimeBy(PIECE_MS); runCurrent()
        assertEquals(listOf("first", "ping"), started)
        queue(w, started, "ack" to frame(CrpType.ACK))
        advanceTimeBy(60_000); runCurrent()
        assertEquals(CrpWriter.MAX_OVERTAKEN + 1, started.indexOf("bulk"), "$started")
        assertEquals(CrpWriter.MAX_OVERTAKEN + 2, started.indexOf("ack"), "$started")
    }

    /** An RPC of exactly one piece is short, one byte more is bulk. */
    @Test fun anRpcOfExactlyOnePieceIsShort() = runTest {
        fun rpc(size: Int) = (size - 100).let { n ->
            fun of(cmd: Int) = CrpCodec.encode(CrpType.RPC, buildJsonObject { put("cmd", "a".repeat(cmd)) })
            of(n + size - of(n).size)
        }
        val over = rpc(CrpWriter.CHUNK + 1)
        val exact = rpc(CrpWriter.CHUNK)
        assertEquals(listOf(CrpWriter.CHUNK + 1, CrpWriter.CHUNK), listOf(over.size, exact.size))
        val w = writer(Pipe())
        val started = ArrayList<String>()
        queue(w, started, "first" to frame(CrpType.PING), "over" to over, "exact" to exact)
        advanceTimeBy(60_000); runCurrent()
        assertEquals(listOf("first", "exact", "over"), started)
    }

    /** The wait for room is part of the stall: a pipe that never gets room must not look idle. */
    @Test fun aFrameWaitingForRoomCountsAsStalled() = runTest {
        val pipe = Pipe()
        val room = CompletableDeferred<Unit>()
        pipe.room = room
        val w = writer(pipe)
        queue(w, ArrayList(), "ack" to frame(CrpType.ACK))
        advanceTimeBy(30_000); runCurrent()
        assertEquals(30_000, w.stalledMs(testScheduler.currentTime))
        room.complete(Unit)
        advanceTimeBy(60_000); runCurrent()
        assertEquals(0, w.stalledMs(testScheduler.currentTime))
    }

    /**
     * A BYE behind waiting frames: the frame being written is finished, then the BYE goes out, and every other one, waiting
     * or new, is told it was not sent — an RPC gets [CrpNotSent], an IN `NotHanded`, never an unknown result.
     */
    @Test fun nothingButTheByeStartsOnceItIsQueued() = runTest {
        val pipe = Pipe()
        val failures = AtomicInteger()
        val w = writer(pipe, failures)
        val link = CrpLink(1, 1, emptyList(), Crp.DEFAULT_MAX_FRAME, w, backgroundScope, { 0 })
        val bulk = frame(CrpType.RPC, bulkBytes)
        val bye = frame(CrpType.BYE)
        queue(w, ArrayList(), "bulk" to bulk)
        fun rpc(blob: Int) = backgroundScope.async { runCatching { link.send(CrpType.RPC, buildJsonObject { put("id", 7) }, ByteArray(blob)) } }
        val waiting = listOf(rpc(1), rpc(bulkBytes)).also { runCurrent() }
        val input = backgroundScope.async { link.input("s", ByteArray(3), 60_000) }.also { runCurrent() }
        val ping = backgroundScope.async { runCatching { w.write(frame(CrpType.PING)) } }.also { runCurrent() }
        queue(w, ArrayList(), "bye" to bye)
        val late = rpc(1).also { runCurrent() }
        advanceTimeBy(10_000); runCurrent() // well before the 25 s after which an IN gives up by itself
        assertEquals((bulk + bye).toList(), pipe.pieces.flatMap { it.toList() })
        for (f in waiting + ping + late) assertIs<CrpNotSent>(f.getCompleted().exceptionOrNull())
        assertEquals(InOutcome.NotHanded, input.getCompleted())
        assertEquals(0, failures.get(), "a refused frame is no broken pipe")
        assertEquals(0, w.stalledMs(testScheduler.currentTime + 60_000), "nobody is left in the writer")
    }

    /** The BYE comes while a frame with the turn in hand still waits for room: that frame does not start either. */
    @Test fun aByeRefusesTheFrameThatWaitsForRoom() = runTest {
        val pipe = Pipe()
        val room = CompletableDeferred<Unit>()
        pipe.room = room
        val w = writer(pipe)
        val rpc = backgroundScope.async { runCatching { w.write(frame(CrpType.RPC, 1)) } }.also { runCurrent() }
        val bye = frame(CrpType.BYE)
        queue(w, ArrayList(), "bye" to bye)
        room.complete(Unit)
        advanceTimeBy(60_000); runCurrent()
        assertIs<CrpNotSent>(rpc.getCompleted().exceptionOrNull())
        assertEquals(bye.toList(), pipe.pieces.flatMap { it.toList() })
    }

    /** A frame given up while it waits — for its turn, or for room with the turn in hand — sends nothing and blocks nobody. */
    @Test fun aFrameGivenUpWhileItWaitsHandsTheTurnOn() = runTest {
        val pipe = Pipe()
        val room = CompletableDeferred<Unit>()
        pipe.room = room
        val w = writer(pipe)
        val started = ArrayList<String>()
        val jobs = queue(w, started, "holder" to frame(CrpType.ACK), "waiter" to frame(CrpType.ACK), "last" to frame(CrpType.ACK))
        jobs[1].cancel(); runCurrent()
        jobs[0].cancel(); runCurrent()
        room.complete(Unit)
        advanceTimeBy(60_000); runCurrent()
        assertEquals(listOf("last"), started)
        assertEquals(1, pipe.pieces.size)
        assertEquals(0, w.stalledMs(testScheduler.currentTime + 60_000), "nobody is left in the writer")
    }

    /** A pipe that broke refuses every waiting frame, each is told and none hangs. */
    @Test fun aBrokenPipeFailsEveryWaitingFrame() = runTest {
        val pipe = object : Pipe() {
            override suspend fun awaitRoom() { delay(PIECE_MS); throw IOException("closed") }
        }
        val failures = AtomicInteger()
        val w = writer(pipe, failures)
        val all = listOf(frame(CrpType.RPC, bulkBytes), frame(CrpType.ACK), frame(CrpType.PING)).map { b ->
            backgroundScope.async { runCatching { w.write(b) } }
        }
        advanceTimeBy(60_000); runCurrent()
        assertTrue(all.all { it.isCompleted && it.getCompleted().exceptionOrNull() is IOException })
        assertEquals(3, failures.get())
        assertTrue(pipe.pieces.isEmpty())
    }

    /** A waiter on an unconfined dispatcher writes inside the hand-over of another thread: never under the monitor. */
    @Test fun nothingIsWrittenUnderTheWritersMonitor() = runBlocking {
        lateinit var w: CrpWriter
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val held = ArrayList<Boolean>()
        val pipe = object : Pipe() {
            override suspend fun write(bytes: ByteArray) { held += Thread.holdsLock(w) }
            override suspend fun awaitRoom() { entered.complete(Unit); gate.await() }
        }
        w = CrpWriter(pipe, Dispatchers.Unconfined, { 0 })
        val first = launch(Dispatchers.Default) { w.write(frame(CrpType.ACK)) }
        entered.await()
        // the PING takes the turn from the ACK in hand (start), the RPC gets it when the ACK is done (finish)
        val rest = listOf(CrpType.RPC, CrpType.PING).map { t -> launch(Dispatchers.Unconfined) { w.write(frame(t)) } }
        gate.complete(Unit)
        withTimeout(10_000) { (rest + first).forEach { it.join() } }
        assertEquals(List(3) { false }, held)
    }

    /** Real threads, random classes and cancellations: one frame at a time, every frame whole or absent, nobody is left. */
    @Test fun manyThreadsNeverMixFramesNorLoseTheTurn() = runBlocking {
        val inWrite = AtomicInteger()
        val out = java.io.ByteArrayOutputStream()
        val pipe = object : Pipe() {
            override suspend fun write(bytes: ByteArray) {
                assertEquals(1, inWrite.incrementAndGet())
                out.write(bytes)
                inWrite.decrementAndGet()
            }
        }
        val w = CrpWriter(pipe, Dispatchers.IO, { System.nanoTime() / 1_000_000 })
        val types = listOf(CrpType.PING, CrpType.ACK, CrpType.RPC)
        val startedCount = AtomicInteger()
        val jobs = (0 until 4_000).map { i ->
            async(Dispatchers.Default) {
                val rnd = Random(i)
                val type = types[i % 3]
                val job = launch { w.write(frame(type, if (type == CrpType.RPC) rnd.nextInt(1, 40_000) else 0)) { startedCount.incrementAndGet() } }
                if (rnd.nextInt(4) == 0) job.cancel()
                job.join()
            }
        }
        withTimeout(60_000) { jobs.awaitAll() }
        val bytes = java.nio.ByteBuffer.wrap(out.toByteArray())
        var frames = 0
        while (bytes.hasRemaining()) {
            val len = bytes.int
            assertTrue(CrpType.of(bytes.get(bytes.position()).toInt() and 0xFF) in types, "frame $frames is cut or mixed")
            bytes.position(bytes.position() + len)
            frames++
        }
        assertEquals(startedCount.get(), frames)
        assertFalse(frames < 2_000, "only $frames frames went out")
        assertEquals(0, w.stalledMs(System.nanoTime() / 1_000_000 + 60_000))
    }
}
