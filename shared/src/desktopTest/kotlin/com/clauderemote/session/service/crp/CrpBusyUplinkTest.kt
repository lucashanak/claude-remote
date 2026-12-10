package com.clauderemote.session.service.crp

import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.codec.CrpCodec
import com.clauderemote.session.service.crp.codec.CrpDecoder
import com.clauderemote.session.service.crp.codec.CrpDir
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpConnection
import com.clauderemote.session.service.crp.conn.CrpPipe
import com.clauderemote.session.service.crp.conn.CrpRetryPolicy
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.conn.CrpTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * B2a E1d — the z8 probe of the B2-4 adversarial lane (davka-B2/sondy/ZaProbeTest.kt, z8) made a test: one transport over
 * Cloudflare with a slow uplink (7 KB/s), where OkHttp's WebSocket queue takes every write at once and drains it slowly.
 * Another channel of the same transport uploads 256 KiB or 1 MiB (a paste, an SFTP put); our PING waits in that queue
 * behind it, so the live daemon's PONG comes only after the upload drained — 37 s and 150 s. Before E1d the silence was
 * `hung` at 35 s, a strike for a healthy daemon; with the busy seam (`CloudflareProxy.queuedBytes` > 64 KiB, as `CrpLayer`
 * wires it) the connection stays Up with no strike. The control runs the same upload without the seam.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CrpBusyUplinkTest {
    private val logs = ArrayList<String>()

    /** The shared WebSocket queue of the transport: bytes in it drain at [bytesPerSec]; [queued] is what OkHttp holds. */
    private class Wire(scope: CoroutineScope, private val bytesPerSec: Long) {
        private val q = Channel<Pair<ByteArray, (ByteArray) -> Unit>>(Channel.UNLIMITED)
        @Volatile var queued = 0L
        init {
            scope.launch {
                for ((b, arrive) in q) {
                    delay(b.size * 1_000L / bytesPerSec)
                    synchronized(this@Wire) { queued -= b.size }
                    arrive(b)
                }
            }
        }
        fun send(b: ByteArray, arrive: (ByteArray) -> Unit) { synchronized(this) { queued += b.size }; q.trySend(b to arrive) }
    }

    /** The CRP channel over [wire]: a live daemon answers HELLO and PING as soon as they arrived. */
    private class CrpOverWire(private val wire: Wire) : CrpPipe {
        val toClient = Channel<ByteArray?>(Channel.UNLIMITED)
        private val dec = CrpDecoder(CrpDir.C2S)
        @Volatile var closed = false
        override suspend fun read(): ByteArray? = if (closed) null else toClient.receive()
        override suspend fun write(bytes: ByteArray) {
            if (closed) throw java.io.IOException("closed")
            wire.send(bytes) { b ->
                for (f in dec.feed(b)) when (f.type) {
                    CrpType.HELLO -> toClient.trySend(Crp.MAGIC + CrpGolden.hex(
                        CrpGolden.frames(CrpGolden.byNumber("02")).first { it.conn == "A" && it.dir == "s2c" && it.typeName == "WELCOME" }.hex))
                    CrpType.PING -> toClient.trySend(CrpCodec.encode(CrpType.PONG, buildJsonObject { put("t", f.int("t")!!) }))
                    else -> Unit
                }
            }
        }
        override fun exitStatus(): Int? = null
        override fun close() { closed = true; toClient.trySend(null) }
    }

    private class Run(val conn: CrpConnection, val policy: CrpRetryPolicy, val wire: Wire)

    private fun TestScope.start(fg: Boolean, seam: Boolean): Run {
        val wire = Wire(backgroundScope, 7_000)
        val policy = CrpRetryPolicy(Random(7))
        val conn = CrpConnection(
            serverId = "srv-1", transport = CrpTransport { CrpOverWire(wire) }, store = FakeAttemptStore(),
            dev = "android-706cbd7b", app = "1.0.600", scope = backgroundScope, io = StandardTestDispatcher(testScheduler),
            clock = { testScheduler.currentTime }, random = Random(7), log = { synchronized(logs) { logs += it } },
            foreground = fg, policy = policy,
            // CrpLayer's seam: TransportBusy (stdin pumps, SFTP) or the Cloudflare queue above 64 KiB
            busy = if (seam) ({ wire.queued > 64 * 1024 }) else ({ false }),
        )
        conn.start()
        repeat(20) { advanceTimeBy(100); runCurrent() }
        assertIs<CrpState.Up>(conn.state.value)
        return Run(conn, policy, wire)
    }

    /** Upload [size] bytes on another channel of the transport, then run until the queue drained plus 60 s. */
    private fun TestScope.uploadAndRun(r: Run, size: Int): CrpState {
        r.wire.send(ByteArray(size)) { }
        val until = testScheduler.currentTime + size * 1_000L / 7_000 + 60_000
        while (testScheduler.currentTime < until) {
            advanceTimeBy(500); runCurrent()
            if (r.conn.state.value !is CrpState.Up) break
        }
        return r.conn.state.value
    }

    @Test
    fun aLiveDaemonBehindAnUploadOnTheSameTransportStaysUpWithoutAStrike() = runTest {
        for (fg in listOf(true, false)) for (size in listOf(256 * 1024, 1024 * 1024)) {
            val r = start(fg, seam = true)
            val st = uploadAndRun(r, size)
            assertIs<CrpState.Up>(st, "fg=$fg upload=${size / 1024} KiB: $st ${logs.filter { "fallback" in it }}")
            assertEquals(0, r.policy.strikes(testScheduler.currentTime), "fg=$fg upload=${size / 1024} KiB")
            assertEquals(0L, r.wire.queued)
            r.conn.stop("t"); runCurrent(); logs.clear()
        }
    }

    /** The control: the same upload without the seam is `hung` and a strike (the z8 finding the seam fixes). */
    @Test
    fun withoutTheBusySeamTheSameUploadIsAHungStrike() = runTest {
        for (size in listOf(256 * 1024, 1024 * 1024)) {
            val r = start(fg = true, seam = false)
            val st = uploadAndRun(r, size)
            assertEquals(CrpCause.HUNG, assertIs<CrpState.Down>(st, "upload=${size / 1024} KiB").cause)
            assertEquals(1, r.policy.strikes(testScheduler.currentTime))
            r.conn.stop("t"); runCurrent(); logs.clear()
        }
    }

    /** The seam ends with the upload: a daemon that died meanwhile is found 35 s (+ one tick) after the queue drained. */
    @Test
    fun aDaemonThatDiedBehindTheUploadIsFoundAfterTheQueueDrained() = runTest {
        val wire = Wire(backgroundScope, 7_000)
        val pipe = object : CrpPipe {
            val toClient = Channel<ByteArray?>(Channel.UNLIMITED)
            private val dec = CrpDecoder(CrpDir.C2S)
            @Volatile var dead = false
            override suspend fun read(): ByteArray? = toClient.receive()
            override suspend fun write(bytes: ByteArray) = wire.send(bytes) { b ->
                for (f in dec.feed(b)) if (f.type == CrpType.HELLO) toClient.trySend(Crp.MAGIC + CrpGolden.hex(
                    CrpGolden.frames(CrpGolden.byNumber("02")).first { it.conn == "A" && it.dir == "s2c" && it.typeName == "WELCOME" }.hex))
            }
            override fun exitStatus(): Int? = null
            override fun close() { toClient.trySend(null) }
        }
        val conn = CrpConnection(
            serverId = "srv-1", transport = CrpTransport { pipe }, store = FakeAttemptStore(), dev = "android-706cbd7b",
            app = "1.0.600", scope = backgroundScope, io = StandardTestDispatcher(testScheduler),
            clock = { testScheduler.currentTime }, random = Random(7), log = { }, foreground = true,
            policy = CrpRetryPolicy(Random(7)), busy = { wire.queued > 64 * 1024 },
        )
        conn.start()
        repeat(20) { advanceTimeBy(100); runCurrent() }
        assertIs<CrpState.Up>(conn.state.value)
        wire.send(ByteArray(1024 * 1024)) { }
        var drainedAt = -1L
        var downAt = -1L
        while (testScheduler.currentTime < 400_000 && downAt < 0) {
            advanceTimeBy(500); runCurrent()
            if (drainedAt < 0 && wire.queued <= 64 * 1024) drainedAt = testScheduler.currentTime
            if (conn.state.value !is CrpState.Up) downAt = testScheduler.currentTime
        }
        assertTrue(drainedAt > 0 && downAt > drainedAt, "drained $drainedAt, down $downAt")
        assertEquals(CrpCause.HUNG, assertIs<CrpState.Down>(conn.state.value).cause)
        assertTrue(downAt - drainedAt in 30_000..41_000, "found ${downAt - drainedAt} ms after the busy end")
        conn.stop("t"); runCurrent()
    }
}
