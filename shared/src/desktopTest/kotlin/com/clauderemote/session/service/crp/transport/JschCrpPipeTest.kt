package com.clauderemote.session.service.crp.transport

import com.jcraft.jsch.FakeSession
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * B2a C2 (E1a, VK-03, E3): the CRP pipe over one exec channel, against a fake channel whose "sshd" keeps a window as
 * OpenSSH 9.2p1 does — it acknowledges (WINDOW_ADJUST) only once more than 3 × 32 KiB were consumed.
 */
class JschCrpPipeTest {
    /** A channel whose peer consumes what we write and gives the window back only past [adjustAfter] consumed bytes. */
    private class FakeChannel(
        private val consume: Boolean = true,
        private val adjustAfter: Long = 96L * 1024,
        @Volatile var window: Long? = 2L * 1024 * 1024,
        override val input: InputStream = ByteArrayInputStream(ByteArray(0)),
        /** The shim ends on our EOF at once (a daemon that reads); false = it ends only when the test says so. */
        private val endsOnEof: Boolean = true,
    ) : CrpExecChannel {
        @Volatile var exit = -1
        @Volatile var closed = false
        /** sshd's EOF of the command's output (the shim ended). */
        @Volatile var eof = false
        @Volatile var disconnects = 0
        @Volatile var maxInFlight = 0L
        private var consumed = 0L
        private val start = window
        override val output = object : OutputStream() {
            override fun close() { if (endsOnEof) eof = true }
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) = synchronized(this@FakeChannel) {
                val w = window ?: return@synchronized
                window = w - len
                maxInFlight = maxOf(maxInFlight, start!! - window!!)
                if (consume) {
                    consumed += len
                    if (consumed > adjustAfter) { window = window!! + consumed; consumed = 0 }
                }
            }
        }
        override fun exitStatus() = exit
        override fun isClosed() = closed
        override fun remoteWindow() = window
        override fun outputEnded() = eof
        override fun disconnect() { disconnects++; closed = true }
    }

    private fun bounded(ms: Long = 20_000, block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) =
        runBlocking { withTimeout(ms) { block() } }

    private val piece = ByteArray(16 * 1024)

    @Test fun aMegabyteInSixteenKiBPiecesFlowsAgainstSshdsLateWindowAdjust() = bounded {
        val ch = FakeChannel()
        val pipe = JschCrpPipe(ch, pollMs = 1)
        val done = withTimeoutOrNull(5_000) { repeat(64) { pipe.write(piece) }; true }
        assertEquals(true, done, "128 KiB in flight lets sshd's adjust (after 96 KiB) come: no deadlock")
        assertTrue(ch.maxInFlight <= JschCrpPipe.IN_FLIGHT_MAX + piece.size, "in flight ${ch.maxInFlight}")
    }

    @Test fun aStalledPeerHoldsTheWriterAtTheLimitAndCloseEndsTheWait() = bounded {
        val ch = FakeChannel(consume = false)
        val pipe = JschCrpPipe(ch, pollMs = 1)
        repeat(8) { pipe.write(piece) }   // 128 KiB: still at the limit
        assertEquals(128L * 1024, pipe.inFlight())
        val ninth = async { runCatching { pipe.write(piece) } }
        delay(300)
        assertTrue(!ninth.isCompleted, "the 9th piece waits: 144 KiB of ours unacknowledged")
        val room = async { runCatching { pipe.awaitRoom() } }
        delay(50)
        assertTrue(!room.isCompleted, "a PING's first byte waits behind our own data too (KHC-06)")
        ch.eof = true   // the shim ends on our EOF at once
        pipe.close()
        assertTrue(ninth.await().exceptionOrNull() is IOException, "close ends the wait")
        assertTrue(room.await().exceptionOrNull() is IOException)
        while (ch.disconnects == 0) delay(5)
        pipe.close()
        delay(100)
        assertEquals(1, ch.disconnects, "close is idempotent")
    }

    @Test fun theLimitCountsFromThePeakWindowSoAnAdjustReleasesTheWriter() = bounded {
        val ch = FakeChannel(consume = false)
        val pipe = JschCrpPipe(ch, pollMs = 1)
        repeat(8) { pipe.write(piece) }
        val ninth = async { pipe.write(piece) }
        delay(100)
        assertTrue(!ninth.isCompleted)
        synchronized(ch) { ch.window = ch.window!! + 64 * 1024 }   // sshd's WINDOW_ADJUST
        withTimeout(2_000) { ninth.await() }
        assertEquals(80L * 1024, pipe.inFlight())
    }

    /** Dodatek B2a-2 P4 (RK-6): a window read that fails at run time ends the pipe and switches CRP off — never a write without the limit. */
    @Test fun aWindowThatCannotBeReadEndsThePipeAndSaysSo() = bounded {
        val ch = FakeChannel(consume = false)
        var told = 0
        val pipe = JschCrpPipe(ch, pollMs = 1, onWindowUnreadable = { told++ })
        pipe.write(piece)
        ch.window = null   // the reflective read fails from now on
        assertFailsWith<IOException> { pipe.write(piece) }
        assertFailsWith<IOException> { pipe.awaitRoom() }
        assertTrue(told >= 1, "the layer is told (CRP off, cause jsch-window)")
        assertTrue(ch.maxInFlight <= 2L * piece.size, "nothing went out without the limit: ${ch.maxInFlight}")
    }

    /**
     * Dodatek B2a-2 P5 (RK-11): close sends EOF and gives the lease back only once the shim's output ended — the channel
     * then goes to sshd's CLOSE (ChannelOpen), its permit back after it settled; never at once.
     */
    @Test fun closeGivesTheLeaseBackOnlyAfterTheShimsOutputEnded() = bounded {
        val ch = FakeChannel(endsOnEof = false)
        val back = kotlinx.coroutines.CompletableDeferred<Long>()
        val pipe = JschCrpPipe(ch, closeWaitMs = 3_000, onClosed = { back.complete(System.nanoTime()) })
        val t0 = System.nanoTime()
        pipe.close()
        delay(300)
        assertTrue(!back.isCompleted, "the lease is still held: the shim has not ended yet")
        assertEquals(0, ch.disconnects, "no CLOSE of ours before sshd's EOF")
        ch.eof = true
        val at = withTimeout(2_000) { back.await() }
        assertEquals(1, ch.disconnects)
        assertTrue((at - t0) / 1_000_000 >= 300)
    }

    /**
     * Dodatek B2a-3 Q1 (VA-1) + B2a-4 R1: a shim that has not ended `closeWaitMs` after our EOF (it hangs in its write to a
     * daemon that stopped reading) is still a session of sshd: the pipe says so once (`onShimStuck`: shim-held, never a
     * closeStuck — the layer's part, `CrpLayerTest`) and the lease stays held — no CLOSE of ours either — until the shim
     * ended after all; then it goes back.
     */
    @Test fun aShimThatOutlivesTheWaitKeepsItsLeaseAndIsReportedHeldOnce() = bounded {
        val ch = FakeChannel(endsOnEof = false)
        val stuck = java.util.concurrent.atomic.AtomicInteger()
        val back = kotlinx.coroutines.CompletableDeferred<Unit>()
        val pipe = JschCrpPipe(ch, closeWaitMs = 200, onClosed = { back.complete(Unit) },
            onShimStuck = { stuck.incrementAndGet(); false })
        pipe.close()
        delay(1_200)
        assertEquals(1, stuck.get(), "reported held once, after the wait")
        assertTrue(!back.isCompleted, "the lease is held while sshd still runs the shim")
        assertEquals(0, ch.disconnects)
        ch.exit = 0   // the daemon read again: the shim ended (exit status)
        withTimeout(2_000) { back.await() }
        assertEquals(1, ch.disconnects, "then the channel goes through ChannelOpen and the lease back")
        assertEquals(1, stuck.get(), "never asked again")
    }

    /**
     * Q1: an EOF that cannot even be sent (the write of it hangs on the transport's lock, as behind a stuck write) does not
     * keep the close from waiting and reporting the shim held; the hung EOF is released only when the transport goes (here
     * the test's stand-in for the write-stall's closeStuck, E3).
     */
    @Test fun anEofStuckInTheTransportStillLetsTheShimBeReportedHeld() = bounded {
        val eofSent = java.util.concurrent.CountDownLatch(1)
        val ch = object : CrpExecChannel {
            override val input: InputStream = ByteArrayInputStream(ByteArray(0))
            override val output = object : OutputStream() {
                override fun write(b: Int) {}
                override fun close() { eofSent.await(10, java.util.concurrent.TimeUnit.SECONDS) }   // stuck until the transport is closed
            }
            override fun exitStatus() = -1
            override fun isClosed() = eofSent.count == 0L
            override fun remoteWindow(): Long? = 2L * 1024 * 1024
            override fun outputEnded() = false
            override fun disconnect() {}
        }
        val back = kotlinx.coroutines.CompletableDeferred<Unit>()
        val stuck = java.util.concurrent.atomic.AtomicInteger()
        JschCrpPipe(ch, closeWaitMs = 200, onClosed = { back.complete(Unit) },
            onShimStuck = { stuck.incrementAndGet(); eofSent.countDown(); true }).close()
        withTimeout(3_000) { back.await() }
        assertEquals(1, stuck.get(), "reported held although the EOF never left")
    }

    /** Q1: a lease held for a stuck shim goes with its transport (a new generation, or the transport gone). */
    @Test fun aStuckShimsLeaseGoesWhenItsTransportIsGone() = bounded {
        val ch = FakeChannel(endsOnEof = false)
        val gone = java.util.concurrent.atomic.AtomicBoolean(false)
        val back = kotlinx.coroutines.CompletableDeferred<Unit>()
        val pipe = JschCrpPipe(ch, closeWaitMs = 100, onClosed = { back.complete(Unit) },
            onShimStuck = { true }, transportGone = { gone.get() })
        pipe.close()
        delay(800)
        assertTrue(!back.isCompleted, "until the transport is really gone the lease is held")
        gone.set(true)
        withTimeout(2_000) { back.await() }
    }

    /**
     * R1: a shim whose transport is already gone when the wait ran out is no session of sshd any more: the lease goes back
     * at once, and the shim is never reported held (no `held`/`released` pair for nothing).
     */
    @Test fun aShimWhoseTransportIsAlreadyGoneIsNeverReportedHeld() = bounded {
        val ch = FakeChannel(endsOnEof = false)
        val stuck = java.util.concurrent.atomic.AtomicInteger()
        val back = kotlinx.coroutines.CompletableDeferred<Unit>()
        JschCrpPipe(ch, closeWaitMs = 100, onClosed = { back.complete(Unit) },
            onShimStuck = { stuck.incrementAndGet(); true }, transportGone = { true }).close()
        withTimeout(2_000) { back.await() }
        assertEquals(0, stuck.get(), "the transport is gone: nothing holds")
    }

    /**
     * Dodatek B2a-5 S3 (V2A-3): the transport of a held shim went (a new generation) while the old socket still holds
     * JSch's lock, so `disconnect` blocks: the lease goes back within a poll of the hold all the same — sshd's session
     * belongs to the dead connection — and the disconnect finishes on its own later.
     */
    @Test fun aHeldShimsLeaseGoesBackWithItsTransportEvenWhileTheDisconnectBlocks() = bounded {
        val inDisconnect = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val ch = object : CrpExecChannel {
            override val input: InputStream = ByteArrayInputStream(ByteArray(0))
            override val output = object : OutputStream() { override fun write(b: Int) {} }
            override fun exitStatus() = -1
            override fun isClosed() = false
            override fun remoteWindow(): Long? = 2L * 1024 * 1024
            override fun outputEnded() = false   // the shim never ends: it hangs in its write to a daemon that stopped
            override fun disconnect() { inDisconnect.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) }
        }
        val gone = java.util.concurrent.atomic.AtomicBoolean(false)
        val stuck = java.util.concurrent.atomic.AtomicInteger()
        val back = kotlinx.coroutines.CompletableDeferred<Long>()
        JschCrpPipe(ch, closeWaitMs = 100, onClosed = { back.complete(System.nanoTime()) },
            onShimStuck = { stuck.incrementAndGet() }, transportGone = { gone.get() }).close()
        try {
            delay(600)
            assertEquals(1, stuck.get(), "held")
            assertTrue(!back.isCompleted, "held while the transport lives")
            val t0 = System.nanoTime()
            gone.set(true)
            val at = withTimeout(2_000) { back.await() }
            assertTrue((at - t0) / 1_000_000 <= JschCrpPipe.STUCK_POLL_MS + 250, "within a poll of the hold: ${(at - t0) / 1_000_000} ms")
            assertTrue(inDisconnect.await(2, java.util.concurrent.TimeUnit.SECONDS), "the disconnect runs, detached")
            assertEquals(1L, release.count, "and still blocks: the lease did not wait for it")
        } finally {
            release.countDown()
        }
    }

    /** Q1: a shim that ended — its exit status without its EOF, or sshd's CLOSE — needs neither the wait nor a hold. */
    @Test fun aShimThatEndedGivesTheLeaseBackWithoutCloseStuck() = bounded {
        for (end in listOf<(FakeChannel) -> Unit>({ it.exit = 0 }, { it.closed = true })) {
            val ch = FakeChannel(endsOnEof = false).also(end)
            val stuck = java.util.concurrent.atomic.AtomicInteger()
            val back = kotlinx.coroutines.CompletableDeferred<Long>()
            val t0 = System.nanoTime()
            JschCrpPipe(ch, closeWaitMs = 3_000, onClosed = { back.complete(System.nanoTime()) },
                onShimStuck = { stuck.incrementAndGet(); true }).close()
            val at = withTimeout(2_000) { back.await() }
            assertTrue((at - t0) / 1_000_000 < 1_000, "at once, not after the wait")
            assertEquals(0, stuck.get())
        }
    }

    /**
     * Dodatek B2a-3 Q8 (VT-1, V08): the lease goes back only AFTER `ChannelOpen.disconnect` returned — the channel then
     * already lingers, so the permit waits for it to settle; a disconnect that blocks (on the transport's lock) holds it.
     */
    @Test fun theLeaseGoesBackOnlyAfterTheDisconnectReturned() = bounded {
        val inDisconnect = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val ch = object : CrpExecChannel {
            override val input: InputStream = ByteArrayInputStream(ByteArray(0))
            override val output = object : OutputStream() { override fun write(b: Int) {} }
            override fun exitStatus() = -1
            override fun isClosed() = false
            override fun remoteWindow(): Long? = 2L * 1024 * 1024
            override fun outputEnded() = true
            override fun disconnect() { inDisconnect.countDown(); release.await() }
        }
        val back = kotlinx.coroutines.CompletableDeferred<Unit>()
        JschCrpPipe(ch, closeWaitMs = 3_000, onClosed = { back.complete(Unit) }).close()
        try {
            assertTrue(inDisconnect.await(2, java.util.concurrent.TimeUnit.SECONDS), "the disconnect runs")
            delay(300)
            assertTrue(!back.isCompleted, "the lease is held while the disconnect blocks")
        } finally {
            release.countDown()
        }
        withTimeout(2_000) { back.await() }
    }

    /**
     * A channel that writes the way JSch 0.2.21 does (`Session.write`, javap of the pinned jar): under the channel's monitor
     * a piece waits for the remote window (`rwsize`) in `c.wait(100)` (TIMED_WAITING) while it is below the piece; with
     * `0 < rwsize < length` it sends a PARTIAL packet, setting `rwsize` to 0 BEFORE that `_write`; the whole rest goes once
     * the window covers it. `_write` takes the session's lock ([sessionLock]: BLOCKED behind another write stuck in the
     * socket) and writes to the socket, which may not take the bytes ([transportBlocked]: the thread stays RUNNABLE, as in
     * a native socket write). Every wait is bounded, so a failed assertion never leaves a test thread behind.
     */
    private class JschLike(@Volatile var window: Long) : CrpExecChannel {
        @Volatile var transportBlocked = false
        @Volatile var closedFlag = false
        /** JSch's `Session.lock`, which `_write` takes. */
        val sessionLock = Any()
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        private val monitor = java.lang.Object()
        override val input: InputStream = ByteArrayInputStream(ByteArray(0))
        override val output = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                val end = System.nanoTime() + 10_000_000_000
                var left = len.toLong()
                while (left > 0 && !closedFlag && System.nanoTime() < end) {
                    var send = 0L
                    synchronized(monitor) {
                        if (window < left) monitor.wait(100)
                        if (window >= left) { window -= left; send = left }
                        else if (window > 0) { send = window; window = 0 }   // the partial packet: rwsize 0 before _write
                    }
                    if (send > 0) { socketWrite(end); left -= send }
                }
            }
        }
        private fun socketWrite(end: Long) = synchronized(sessionLock) {
            while (transportBlocked && !closedFlag && System.nanoTime() < end) Thread.onSpinWait()
        }
        fun adjust(n: Long) = synchronized(monitor) { window += n; monitor.notifyAll() }
        override fun exitStatus() = -1
        override fun isClosed() = closedFlag
        override fun remoteWindow(): Long? = window
        override fun outputEnded() = true
        override fun disconnect() { closedFlag = true; synchronized(monitor) { monitor.notifyAll() } }
    }

    /** Dodatek B2a-3 Q2 (VA-2 b): a small window (dropbear's 24 KiB), a peer that does not read: JSch waits for the window — no time in the transport. */
    @Test fun aWindowWaitInsideJschIsNoTimeInTheTransport() = bounded {
        val ch = JschLike(window = 24L * 1024)
        val pipe = JschCrpPipe(ch, pollMs = 2)
        pipe.write(piece)   // 16 KiB of the 24 go
        val second = async(kotlinx.coroutines.Dispatchers.IO) { runCatching { pipe.write(piece) } }
        try {
            delay(700)
            assertTrue(!second.isCompleted, "the second piece waits inside JSch's write")
            assertTrue(pipe.stuckInTransportMs() < 100, "a window wait, not the transport's: ${pipe.stuckInTransportMs()} ms")
        } finally {
            ch.disconnect()
        }
        second.await()
    }

    /** Q2 (VA-2 a): a long wait for the window and then a short write in the transport counts only the write. */
    @Test fun aLongWindowWaitThenAShortTransportWriteCountsOnlyTheWrite() = bounded {
        val ch = JschLike(window = 8L * 1024)
        val pipe = JschCrpPipe(ch, pollMs = 2)
        val w = async(kotlinx.coroutines.Dispatchers.IO) { runCatching { pipe.write(piece) } }
        try {
            delay(700)   // the window holds the piece
            assertTrue(pipe.stuckInTransportMs() < 100, "${pipe.stuckInTransportMs()} ms")
            ch.transportBlocked = true
            ch.adjust(64L * 1024)   // the window opens; the piece goes to a transport that does not take it
            delay(250)
            val inTransport = pipe.stuckInTransportMs()
            assertTrue(inTransport in 100..550, "only the time in the transport counts, not the 700 ms of window: $inTransport ms")
        } finally {
            ch.transportBlocked = false
        }
        w.await()
        assertEquals(0, pipe.stuckInTransportMs(), "nothing in the transport any more")
    }

    /** Q2: with the window open a write that does not leave the transport counts from its start (E3 write-stall). */
    @Test fun aWriteStuckInTheTransportWithTheWindowOpenCounts() = bounded {
        val ch = JschLike(window = 2L * 1024 * 1024).apply { transportBlocked = true }
        val pipe = JschCrpPipe(ch, pollMs = 2)
        assertEquals(0, pipe.stuckInTransportMs())
        val w = async(kotlinx.coroutines.Dispatchers.IO) { runCatching { pipe.write(piece) } }
        try {
            delay(400)
            assertTrue(pipe.stuckInTransportMs() >= 300, "${pipe.stuckInTransportMs()} ms in the transport")
        } finally {
            ch.transportBlocked = false
        }
        w.await()
    }

    /**
     * Dodatek B2a-5 S2 (V2A-2): a small window (dropbear's 24 KiB) and a 32 KiB piece — JSch sends a partial 24 KiB packet,
     * `rwsize` drops to 0 before its `_write`, and the socket does not take it: the writer is in the transport (RUNNABLE),
     * not waiting for the window, so the time counts (write-stall) although the window reads 0.
     */
    @Test fun aPartialPacketStuckInTheSocketOnASmallWindowCountsAsTheTransports() = bounded {
        val ch = JschLike(window = 24L * 1024).apply { transportBlocked = true }
        val pipe = JschCrpPipe(ch, pollMs = 2)
        val w = async(kotlinx.coroutines.Dispatchers.IO) { runCatching { pipe.write(ByteArray(32 * 1024)) } }
        try {
            delay(700)
            assertEquals(0L, ch.remoteWindow(), "the partial packet took the whole window")
            val inTransport = pipe.stuckInTransportMs()
            assertTrue(inTransport >= 400, "stuck in the socket after the partial packet: $inTransport ms (not a window wait)")
        } finally {
            ch.disconnect()
        }
        w.await()
    }

    /** S2: the same partial packet waiting for JSch's session lock behind another write stuck in the socket (BLOCKED). */
    @Test fun aPartialPacketWaitingForTheSessionLockCountsAsTheTransports() = bounded {
        val ch = JschLike(window = 24L * 1024)
        val held = java.util.concurrent.CountDownLatch(1)
        val letGo = java.util.concurrent.CountDownLatch(1)
        val other = Thread { synchronized(ch.sessionLock) { held.countDown(); letGo.await(10, java.util.concurrent.TimeUnit.SECONDS) } }
            .apply { isDaemon = true; start() }
        assertTrue(held.await(2, java.util.concurrent.TimeUnit.SECONDS))
        val pipe = JschCrpPipe(ch, pollMs = 2)
        val w = async(kotlinx.coroutines.Dispatchers.IO) { runCatching { pipe.write(ByteArray(32 * 1024)) } }
        try {
            delay(700)
            val inTransport = pipe.stuckInTransportMs()
            assertTrue(inTransport >= 400, "behind the session's lock: $inTransport ms in the transport")
        } finally {
            letGo.countDown(); ch.disconnect()
        }
        w.await()
        other.join(2_000)
    }

    /** P6/Q2: our own wait for the window (`awaitRoom`, the peer does not read) is never time in the transport. */
    @Test fun ourOwnWindowWaitIsNoTimeInTheTransport() = bounded {
        val ch = FakeChannel(consume = false)
        val pipe = JschCrpPipe(ch, pollMs = 1)
        repeat(8) { pipe.write(piece) }
        val ninth = async { runCatching { pipe.write(piece) } }
        delay(300)
        assertTrue(!ninth.isCompleted)
        assertEquals(0, pipe.stuckInTransportMs(), "the peer does not read: the wait is the channel's")
        pipe.close()
        ninth.await()
    }

    @Test fun eofBeforeTheExitStatusWaitsForIt() = bounded {
        val ch = FakeChannel()
        val pipe = JschCrpPipe(ch, exitWaitMs = 5_000)
        Thread { Thread.sleep(150); ch.exit = 127 }.start()
        val t0 = System.nanoTime()
        assertNull(pipe.read(), "EOF")
        assertEquals(127, pipe.exitStatus(), "VK-03: the 127 that came after the EOF is known: absent, not eof")
        assertTrue((System.nanoTime() - t0) / 1_000_000 >= 100)
    }

    @Test fun eofWithoutAnExitStatusEndsWithinTheBound() = bounded {
        val ch = FakeChannel()
        val pipe = JschCrpPipe(ch, exitWaitMs = 200)
        val t0 = System.nanoTime()
        assertNull(pipe.read())
        val took = (System.nanoTime() - t0) / 1_000_000
        assertTrue(took in 150..2_000, "bounded wait: $took ms")
        assertNull(pipe.exitStatus())
    }

    @Test fun eofAfterTheChannelClosedDoesNotWait() = bounded {
        val ch = FakeChannel().apply { closed = true }
        val pipe = JschCrpPipe(ch, exitWaitMs = 5_000)
        val t0 = System.nanoTime()
        assertNull(pipe.read())
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 1_000)
    }

    @Test fun bytesAreReturnedAsTheyCome() = bounded {
        val ch = FakeChannel(input = ByteArrayInputStream("CRP/1".toByteArray()))
        val pipe = JschCrpPipe(ch)
        assertEquals("CRP/1", String(pipe.read()!!))
    }

    @Test fun aWriteAfterCloseFails() = bounded {
        val pipe = JschCrpPipe(FakeChannel())
        pipe.close()
        assertFailsWith<IOException> { pipe.write(piece) }
    }

    // ---- the gate of E1a/E3 (JSch internals read by reflection) ----

    @Test fun jschIsTheVersionWhoseFieldsTheCodeReads() {
        assertEquals("0.2.21", com.jcraft.jsch.JSch.VERSION,
            "a JSch upgrade: re-check Channel.rwsize and Session.socket/proxy, then this pin")
        val rw = com.jcraft.jsch.Channel::class.java.getDeclaredField("rwsize")
        assertEquals(java.lang.Long.TYPE, rw.type)
        assertTrue(java.lang.reflect.Modifier.isVolatile(rw.modifiers), "rwsize is volatile: read without JSch's lock")
        assertTrue(JschWindow.readable)
        assertTrue(JschForceClose.readable, "Session.socket and Session.proxy")
    }

    @Test fun theRemoteWindowIsJschsRwsize() {
        val ch = object : com.jcraft.jsch.ChannelExec() {}
        val f = com.jcraft.jsch.Channel::class.java.getDeclaredField("rwsize").apply { isAccessible = true }
        f.setLong(ch, 12_345L)
        assertEquals(12_345L, JschWindow.remoteWindow(ch))
    }

    /** E3: a write stuck in a full socket holds JSch's lock; closing the socket (not `disconnect`) makes it throw. */
    @Test fun closingTheTransportsSocketEndsAWriteStuckInIt() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val client = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            val peer = server.accept()   // never reads: the socket buffers fill up
            try {
                val session = FakeSession()
                Session_socket.set(session, client)
                val failed = java.util.concurrent.CountDownLatch(1)
                val writer = Thread {
                    try {
                        val out = client.getOutputStream()
                        val b = ByteArray(64 * 1024)
                        while (true) out.write(b)
                    } catch (_: IOException) {
                        failed.countDown()
                    }
                }.apply { isDaemon = true; start() }
                Thread.sleep(500)
                assertTrue(writer.isAlive && failed.count == 1L, "the write is stuck")
                assertTrue(JschForceClose.closeIo(session))
                assertTrue(failed.await(5, java.util.concurrent.TimeUnit.SECONDS), "the stuck write threw once the socket closed")
            } finally {
                peer.close(); client.close()
            }
        }
    }

    @Test fun nothingToCloseIsFalse() {
        assertEquals(false, JschForceClose.closeIo(FakeSession()))
    }

    private companion object {
        val Session_socket: java.lang.reflect.Field =
            com.jcraft.jsch.Session::class.java.getDeclaredField("socket").apply { isAccessible = true }
    }
}
