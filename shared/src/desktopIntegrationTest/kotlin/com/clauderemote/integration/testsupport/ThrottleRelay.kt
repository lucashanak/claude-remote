package com.clauderemote.integration.testsupport

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * A TCP relay on loopback that limits how fast bytes travel in each direction (B2c P5, KCT-14): the client connects to
 * [port], the relay connects to [targetPort] (a test's own sshd) and moves the bytes at no more than [downBytesPerSec]
 * (target -> client) and [upBytesPerSec] (client -> target). It owns only sockets it opened itself, never touches a
 * process or a file, and binds loopback only.
 *
 * The limit is a token bucket per direction shared by every connection through the relay (the phone's link is one pipe):
 * [down]/[up] count the bytes that went through; [pause] holds a direction without closing anything (a stalled link).
 * Slices are at most [SLICE] bytes so a slow rate still moves steadily rather than in bursts.
 */
internal class ThrottleRelay(
    private val targetPort: Int,
    val downBytesPerSec: Long = 125_000,   // 1 Mbit/s
    val upBytesPerSec: Long = 125_000,
) : AutoCloseable {
    private val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
    val port: Int get() = server.localPort
    val down = AtomicLong()
    val up = AtomicLong()
    @Volatile var pausedDown = false
    @Volatile var pausedUp = false
    @Volatile private var closed = false
    private val sockets = CopyOnWriteArrayList<Socket>()

    /** Sockets of connections that are still open (a closed pair leaves the list: 51 connections of a long run do not pile up). */
    val liveSockets: Int get() = sockets.size
    private val downBucket = Bucket(downBytesPerSec)
    private val upBucket = Bucket(upBytesPerSec)
    private val acceptor = Thread({ acceptLoop() }, "throttle-relay-accept").apply { isDaemon = true; start() }

    fun pause(down: Boolean, up: Boolean) { pausedDown = down; pausedUp = up }

    private fun acceptLoop() {
        while (!closed) {
            val c = try { server.accept() } catch (_: IOException) { return }
            val t = try { Socket(InetAddress.getLoopbackAddress(), targetPort) } catch (_: IOException) { c.close(); continue }
            sockets += c; sockets += t
            // a pair accepted right before close() may be added after close() closed the list: it closes itself (RKCTb-8)
            if (closed) { runCatching { c.close() }; runCatching { t.close() }; sockets.remove(c); sockets.remove(t); return }
            pump(c.getInputStream(), t.getOutputStream(), upBucket, up, "up", { pausedUp }, c, t)
            pump(t.getInputStream(), c.getOutputStream(), downBucket, down, "down", { pausedDown }, c, t)
        }
    }

    private fun pump(i: InputStream, o: OutputStream, bucket: Bucket, count: AtomicLong, name: String, paused: () -> Boolean, a: Socket, b: Socket) {
        Thread({
            val buf = ByteArray(SLICE)
            try {
                while (!closed) {
                    val n = i.read(buf)
                    if (n < 0) break
                    var at = 0
                    while (at < n) {
                        while (paused() && !closed) Thread.sleep(20)
                        val k = minOf(n - at, SLICE)
                        bucket.take(k)
                        count.addAndGet(k.toLong()) // before the write: whoever got the bytes sees them counted
                        o.write(buf, at, k); o.flush()
                        at += k
                    }
                }
            } catch (_: IOException) {
            } finally {
                runCatching { a.close() }; runCatching { b.close() }
                sockets.remove(a); sockets.remove(b)
            }
        }, "throttle-relay-$name").apply { isDaemon = true; start() }
    }

    override fun close() {
        closed = true
        runCatching { server.close() }
        sockets.forEach { runCatching { it.close() } }
    }

    /** At most [rate] bytes per second over any window: a caller waits until the next slice is due. */
    private class Bucket(private val rate: Long) {
        private var nextAt = System.nanoTime()

        @Synchronized
        fun take(n: Int) {
            val now = System.nanoTime()
            if (nextAt < now) nextAt = now
            val wait = nextAt - now
            nextAt += n * 1_000_000_000L / rate
            if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
        }
    }

    private companion object { const val SLICE = 1_024 }
}
