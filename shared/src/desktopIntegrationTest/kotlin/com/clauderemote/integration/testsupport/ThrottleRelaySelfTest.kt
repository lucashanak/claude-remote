package com.clauderemote.integration.testsupport

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Self-test of [ThrottleRelay]: it moves every byte, at about the set rate, and never leaves its own loopback sockets. */
class ThrottleRelaySelfTest {
    private fun echoServer(): Pair<ServerSocket, Thread> {
        val s = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val t = thread(isDaemon = true) {
            try {
                s.accept().use { c ->
                    val buf = ByteArray(4096)
                    while (true) { val n = c.getInputStream().read(buf); if (n < 0) break; c.getOutputStream().write(buf, 0, n); c.getOutputStream().flush() }
                }
            } catch (_: Exception) {}
        }
        return s to t
    }

    @Test fun bytesArriveWholeAndAtAboutTheSetRateInBothDirections() {
        val (srv, _) = echoServer()
        srv.use { bytesArriveWholeAndAtAboutTheSetRate(it) }
    }

    private fun bytesArriveWholeAndAtAboutTheSetRate(srv: ServerSocket) {
        ThrottleRelay(srv.localPort, downBytesPerSec = 100_000, upBytesPerSec = 400_000).use { relay ->
            Socket(InetAddress.getLoopbackAddress(), relay.port).use { c ->
                val payload = ByteArray(60_000) { (it % 251).toByte() }
                val t0 = System.nanoTime()
                val writer = thread(isDaemon = true) { c.getOutputStream().write(payload); c.getOutputStream().flush() }
                val got = ByteArray(payload.size)
                var at = 0
                while (at < got.size) { val n = c.getInputStream().read(got, at, got.size - at); if (n < 0) break; at += n }
                writer.join()
                val ms = (System.nanoTime() - t0) / 1_000_000
                assertEquals(payload.size, at)
                assertTrue(got.contentEquals(payload), "the bytes survive the relay")
                assertTrue(ms in 450..2_500, "60 kB back at 100 kB/s takes about 0.6 s, took $ms ms")
                assertEquals(60_000L, relay.up.get()); assertEquals(60_000L, relay.down.get())
                assertEquals(2, relay.liveSockets, "one pair while the connection is open")
            }
            val end = System.nanoTime() + 3_000_000_000L
            while (relay.liveSockets > 0 && System.nanoTime() < end) Thread.sleep(10)
            assertEquals(0, relay.liveSockets, "a closed connection leaves no socket behind")
        }
    }

    @Test fun aPausedDirectionHoldsTheBytesWithoutClosingAnything() {
        val (srv, _) = echoServer()
        srv.use { aPausedDirectionHoldsTheBytes(it) }
    }

    private fun aPausedDirectionHoldsTheBytes(srv: ServerSocket) {
        ThrottleRelay(srv.localPort).use { relay ->
            Socket(InetAddress.getLoopbackAddress(), relay.port).use { c ->
                c.soTimeout = 400
                relay.pause(down = true, up = false)
                c.getOutputStream().write(ByteArray(100)); c.getOutputStream().flush()
                val r = try { c.getInputStream().read(); "data" } catch (_: java.net.SocketTimeoutException) { "held" }
                assertEquals("held", r)
                relay.pause(down = false, up = false)
                c.soTimeout = 3_000
                assertTrue(c.getInputStream().read() >= 0, "the held bytes come after the pause")
            }
        }
    }
}
