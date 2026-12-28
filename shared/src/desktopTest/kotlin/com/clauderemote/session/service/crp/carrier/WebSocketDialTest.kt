package com.clauderemote.session.service.crp.carrier

import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.testsupport.safeDeleteTree
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import java.util.zip.Deflater
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [WebSocketDial] against a WebSocket server written by hand. */
class WebSocketDialTest {
    private fun transport(dial: SocketDial) = TlsCrpTransport(dial, setOf(NetVectors.server1.pin), TestIdentity())

    /** 200 KB there and back through a WebSocket whose messages [carry] cuts its own way. */
    private fun echoes(what: String, carry: (Int) -> (WsServer, java.net.Socket) -> Unit) = runBlocking(Dispatchers.Default) {
        withTimeout(60_000) {
            TlsServer().use { server ->
                WsServer(session = carry(server.port)).use { ws ->
                    val pipe = transport(WebSocketDial(ws.url)).open()
                    val data = ByteArray(200_000) { (it * 7).toByte() }
                    val want = Crp.MAGIC + data
                    val back = async {
                        val all = ByteArrayOutputStream()
                        while (all.size() < want.size) all.write(pipe.read() ?: break)
                        all.toByteArray()
                    }
                    pipe.write(data)
                    assertContentEquals(want, back.await(), what)
                    pipe.close()
                }
            }
        }
    }

    @Test
    fun messagesOfOneByteCarryTheStream() =
        echoes("one byte a message") { port -> WsServer.toTcp(port, split = { b -> b.map { byteArrayOf(it) } }) }

    @Test
    fun messagesThatGlueRecordsCarryTheStream() {
        // glued reads, then cut at sizes that have nothing to do with TLS records (empty messages too)
        val sizes = intArrayOf(5_000, 1, 0, 13, 9_999)
        echoes("glued and cut anywhere") { port ->
            WsServer.toTcp(port, gluedMs = 3, split = { b ->
                val out = ArrayList<ByteArray>(); var at = 0; var i = 0
                while (at < b.size) { val n = minOf(sizes[i++ % sizes.size], b.size - at); out += b.copyOfRange(at, at + n); at += n }
                out
            })
        }
    }

    @Test
    fun aWriteWaitsWhileMoreThan64KiBAreQueued() {
        WsServer(receiveBuffer = 32 * 1024, session = { _, _ -> Thread.sleep(60_000) }).use { ws ->
            val socket = WebSocketDial(ws.url).dial {}
            val passed = AtomicLong()
            val failed = AtomicInteger()
            val total = 8L * 1024 * 1024
            val writer = thread(isDaemon = true) {
                try {
                    while (passed.get() < total) { socket.getOutputStream().write(ByteArray(16 * 1024)); passed.addAndGet(16 * 1024) }
                } catch (_: java.io.IOException) { failed.incrementAndGet() }
            }
            writer.join(1_500)
            // what passed: the 64 KiB of the queue and the kernel's buffers on both sides
            assertTrue(writer.isAlive, "nobody reads, yet ${passed.get()} bytes went out without a wait")
            assertTrue(passed.get() < 2L * 1024 * 1024, "${passed.get()} bytes passed")
            socket.close()
            writer.join(1_000)
            assertFalse(writer.isAlive, "close ends the wait")
            assertEquals(1, failed.get())
        }
    }

    /** A server on 127.0.0.1 behind a name whose first addresses are [dead]; [prepare] makes one of them so, given the port. */
    private fun reachedBehind(vararg dead: String, prepare: (String, Int) -> Closeable): Long {
        TlsServer().use { server ->
            WsServer(session = WsServer.toTcp(server.port)).use { ws ->
                val held = dead.map { prepare(it, ws.port) }
                try {
                    val asked = AtomicInteger()
                    val dns = object : Dns {
                        override fun lookup(hostname: String): List<InetAddress> {
                            asked.incrementAndGet()
                            return (dead.toList() + "127.0.0.1").map(InetAddress::getByName)
                        }
                    }
                    val t = System.nanoTime()
                    runBlocking { transport(WebSocketDial("ws://several.test:${ws.port}/", dns = dns)).open().close() }
                    assertEquals(1, asked.get())
                    return (System.nanoTime() - t) / 1_000_000
                } finally {
                    held.forEach { it.close() }
                }
            }
        }
    }

    /** [host]:[port] that answers no SYN: a listener whose queue is full. */
    private fun silentAddress(host: String, port: Int): Closeable {
        val listener = ServerSocket(port, 1, InetAddress.getByName(host))
        val fill = ArrayList<Socket>()
        repeat(20) {
            val s = Socket().also { fill += it }
            try { s.connect(listener.localSocketAddress, 300) } catch (_: SocketTimeoutException) {
                return Closeable { fill.forEach { it.close() }; listener.close() }
            }
        }
        error("the queue of $host does not fill")
    }

    @Test
    fun aFirstAddressThatRefusesIsSkipped() {
        val ms = reachedBehind("127.0.0.2") { _, _ -> Closeable {} }
        assertTrue(ms < 10_000, "$ms ms")
    }

    @Test
    fun twoSilentAddressesAreSkippedWithinTheLimit() {
        val ms = reachedBehind("127.0.0.2", "127.0.0.3", prepare = ::silentAddress)
        assertTrue(ms in 6_000..10_500, "$ms ms") // under 6 s the addresses were not silent
    }

    @Test
    fun onlyASilentAddressIsATimeout() {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.2")).use { it.localPort }
        silentAddress("127.0.0.2", port).use {
            val e = assertFailsWith<CarrierException> { WebSocketDial("ws://127.0.0.2:$port/").dial {} }
            assertEquals(CarrierFail.TIMEOUT, e.fail)
        }
    }

    @Test
    fun okHttpRepeatsARefusedUpgradeOnceAtMost() {
        // the known limit of the dial, not a wish: OkHttp has no switch for these two
        for ((status, extra) in listOf(503 to "Retry-After: 0\r\n", 408 to "")) {
            WsServer(status, extra, session = { _, _ -> }).use { ws ->
                assertEquals(CarrierFail.GATE, assertFailsWith<CarrierException> { WebSocketDial(ws.url).dial {} }.fail)
                assertEquals(2, ws.requests.size, "requests for HTTP $status")
            }
        }
    }

    @Test
    fun aWriteStuckFor13SecondsIsDeliveredAfterAll() {
        val total = 4 * 1024 * 1024
        val got = AtomicInteger()
        val whole = CountDownLatch(1)
        WsServer(receiveBuffer = 32 * 1024, session = { _, s ->
            Thread.sleep(13_000) // OkHttp gives a write 10 s unless told otherwise
            val input = DataInputStream(s.inputStream.buffered())
            while (true) if (got.addAndGet((WsServer.readMessage(input) { WsServer.pong(s) } ?: break).size) == total) whole.countDown()
        }).use { ws ->
            val socket = WebSocketDial(ws.url).dial {}
            try {
                repeat(total / 16_384) { socket.getOutputStream().write(ByteArray(16_384)) }
                assertTrue(whole.await(20, TimeUnit.SECONDS), "$got of $total bytes arrived")
            } catch (e: SocketException) {
                throw AssertionError("a live connection ended during a stuck write", e)
            } finally {
                socket.close()
            }
        }
    }

    @Test
    fun aReaderThatStandsLosesNeitherTheConnectionNorData() {
        val total = 2 * 1024 * 1024
        WsServer(session = { _, s ->
            thread(isDaemon = true) {
                val input = DataInputStream(s.inputStream)
                try { while (true) WsServer.readMessage(input) { WsServer.pong(s) } ?: break } catch (_: java.io.IOException) {}
            }
            val m = WsServer.message(ByteArray(16_384) { 7 })
            repeat(total / 16_384) { synchronized(s) { s.outputStream.write(m) } }
            Thread.sleep(60_000)
        }).use { ws ->
            WebSocketDial(ws.url, pingMs = 200).dial {}.use { socket ->
                val input = socket.getInputStream()
                var most = 0
                repeat(60) { Thread.sleep(50); most = maxOf(most, input.available()) } // 15 pings
                assertTrue(most in 1..64 * 1024 + 16_384, "$most bytes held for a reader that stands")
                val b = ByteArray(8192)
                var got = 0
                while (got < total) { val n = input.read(b); assertTrue(n > 0, "the end after $got of $total bytes"); got += n }
            }
        }
    }

    @Test
    fun theLineIsPingedAndASilentOneEnds() {
        assertEquals(15_000, WebSocketDial.PING_MS)
        val pings = AtomicInteger()
        fun server(answer: Boolean) = WsServer(session = { _, s ->
            val input = DataInputStream(s.inputStream)
            while (true) WsServer.readMessage(input) { pings.incrementAndGet(); if (answer) WsServer.pong(s) } ?: break
        })
        fun endsWithin(ws: WsServer, ms: Long): Boolean = WebSocketDial(ws.url, pingMs = 300).dial {}.use { socket ->
            val ended = CountDownLatch(1)
            thread(isDaemon = true) { try { if (socket.getInputStream().read() < 0) ended.countDown() } catch (_: SocketException) {} }
            ended.await(ms, TimeUnit.MILLISECONDS)
        }
        server(answer = true).use { assertFalse(endsWithin(it, 2_000), "an answered line ended") }
        assertTrue(pings.get() >= 3, "${pings.get()} pings")
        server(answer = false).use { assertTrue(endsWithin(it, 5_000), "an unanswered line goes on") }
    }

    @Test
    fun incomingDataCountsForAMissingPong() {
        val pings = AtomicInteger()
        WsServer(session = { _, s ->
            thread(isDaemon = true) {
                val input = DataInputStream(s.inputStream)
                try { while (true) WsServer.readMessage(input) { pings.incrementAndGet() } ?: break } catch (_: java.io.IOException) {}
            }
            while (true) { s.outputStream.write(WsServer.message(byteArrayOf(1))); Thread.sleep(20) }
        }).use { ws ->
            WebSocketDial(ws.url, pingMs = 1_000).dial {}.use { socket ->
                val end = System.nanoTime() + 3_500_000_000
                while (System.nanoTime() < end) assertEquals(1, socket.getInputStream().read(), "the end although data came, after $pings pings")
            }
        }
        assertTrue(pings.get() >= 2, "$pings pings: the test shows nothing")
    }

    @Test
    fun noMoreThan64KiBStayQueuedBehindAWrite() {
        WsServer(receiveBuffer = 32 * 1024, session = { _, _ -> Thread.sleep(60_000) }).use { ws ->
            val socket = WebSocketDial(ws.url).dial {} as WebSocketSocket
            val most = AtomicLong()
            val writer = thread(isDaemon = true) {
                try {
                    while (true) { socket.outputStream.write(ByteArray(16_384)); most.accumulateAndGet(socket.queuedBytes(), ::maxOf) }
                } catch (_: SocketException) {}
            }
            writer.join(1_500)
            assertTrue(writer.isAlive && socket.queuedBytes() > 64 * 1024, "the queue is not full: ${socket.queuedBytes()}")
            assertTrue(most.get() <= 64 * 1024, "a write returned with ${most.get()} bytes queued")
            socket.close()
            writer.join(1_000)
        }
    }

    /** What the reader gets when the server sends [frames] after the 101 and then keeps the line open. */
    private fun readsToTheEnd(extraHeader: String = "", request: (String) -> Unit = {}, vararg frames: ByteArray): ByteArray {
        WsServer(extraHeader = extraHeader, session = { _, s -> frames.forEach { s.outputStream.write(it) }; Thread.sleep(60_000) }).use { ws ->
            WebSocketDial(ws.url).dial {}.use { socket ->
                request(ws.requests.single())
                val all = ByteArrayOutputStream()
                val reader = thread(isDaemon = true) {
                    val b = ByteArray(8192)
                    try { while (true) { val n = socket.getInputStream().read(b); if (n < 0) break; all.write(b, 0, n) } } catch (_: SocketException) {}
                }
                reader.join(5_000)
                assertFalse(reader.isAlive, "no end after ${all.size()} bytes")
                return all.toByteArray()
            }
        }
    }

    @Test
    fun aCloseFrameEndsTheStreamBehindItsData() {
        val close = byteArrayOf(0x88.toByte(), 2, 3, 0xe8.toByte())
        assertContentEquals(byteArrayOf(1, 2, 3), readsToTheEnd(frames = arrayOf(WsServer.message(byteArrayOf(1, 2, 3)), close)))
    }

    @Test
    fun aTextMessageEndsTheStream() {
        assertContentEquals(byteArrayOf(9), readsToTheEnd(frames = arrayOf(WsServer.message(byteArrayOf(9)), byteArrayOf(0x81.toByte(), 2, 'h'.code.toByte(), 'i'.code.toByte()))))
    }

    @Test
    fun aCompressedMessageIsNeitherAskedForNorInflated() {
        val deflater = Deflater(9, true).apply { setInput(ByteArray(1024 * 1024)) }
        val packed = ByteArray(8192).let { it.copyOf(deflater.deflate(it, 0, it.size, Deflater.SYNC_FLUSH) - 4) }
        assertTrue(packed.size in 200..4_000, "${packed.size} bytes on the wire")
        val frame = WsServer.message(packed).also { it[0] = 0xc2.toByte() } // rsv1 = compressed
        val got = readsToTheEnd(
            extraHeader = "Sec-WebSocket-Extensions: permessage-deflate\r\n",
            request = { assertFalse("sec-websocket-extensions" in it.lowercase(), "compression was offered") },
            frame,
        )
        assertEquals(0, got.size, "bytes inflated from ${packed.size}")
    }

    @Test
    fun headersNeverGoOutInTheClear() {
        val token = mapOf("X-Token" to "s3cr3t")
        for (url in listOf("ws://crd.example/", "WS://crd.example/", "http://crd.example/", "ws://127.0.0.1.example/", "ws://127.0.0.1@crd.example/", "ws://192.168.1.2/")) {
            val e = assertFailsWith<IllegalArgumentException>(url) { WebSocketDial(url, token) }
            assertFalse("s3cr3t" in e.stackTraceToString())
            WebSocketDial(url)
        }
        for (url in listOf("wss://crd.example/", "WSS://crd.example/", "ws://127.0.0.1:1/")) WebSocketDial(url, token)
    }

    @Test
    fun anotherAnswerThan101IsTheGateAndTheTokenStaysInside() = runBlocking(Dispatchers.Default) {
        val secret = "s3cr3t-token-value"
        val headers = mapOf("CF-Access-Client-Id" to "$secret-id", "CF-Access-Client-Secret" to secret)
        val dir = java.nio.file.Files.createTempDirectory("carrier-log").toFile()
        val printed = ByteArrayOutputStream()
        val (out, err) = System.out to System.err
        val root = Logger.getLogger("")
        val okhttp = Logger.getLogger("okhttp3")
        val level = okhttp.level
        val records = StringBuffer()
        val handler = object : Handler() {
            override fun publish(r: LogRecord) { records.append(r.message).append(r.thrown?.stackTraceToString()).append('\n') }
            override fun flush() {}
            override fun close() {}
        }
        val previousLog = FileLogger::class.java.getDeclaredField("logFile").apply { isAccessible = true }
        val before = previousLog.get(FileLogger)
        val thrown = StringBuilder()
        try {
            System.setOut(PrintStream(printed, true)); System.setErr(PrintStream(printed, true))
            FileLogger.init(dir)
            root.addHandler(handler); handler.level = Level.ALL; okhttp.level = Level.ALL
            withTimeout(20_000) {
                val elsewhere = AtomicInteger()
                LoopServer { elsewhere.incrementAndGet() }.use { login ->
                    for ((status, extra) in listOf(302 to "Location: http://127.0.0.1:${login.port}/login\r\n", 403 to "", 200 to "", 502 to "")) {
                        WsServer(status, extra, session = { _, _ -> }).use { ws ->
                            val e = assertFailsWith<CarrierException> { transport(WebSocketDial(ws.url, headers)).open() }
                            assertEquals(CarrierFail.GATE, e.fail, "HTTP $status")
                            assertTrue(secret in ws.requests.single(), "the gate itself gets the token")
                            thrown.append(e.stackTraceToString())
                        }
                    }
                    assertEquals(0, elsewhere.get(), "the redirect was followed, with our headers")
                }
                // OkHttp quotes a header value it does not like in the exception's text
                val bad = assertFailsWith<CarrierException> { transport(WebSocketDial("ws://127.0.0.1:1/", mapOf("X-Token" to "$secret\n"))).open() }
                thrown.append(bad.stackTraceToString())
            }
        } finally {
            System.setOut(out); System.setErr(err)
            root.removeHandler(handler); okhttp.level = level
            previousLog.set(FileLogger, before)
        }
        val log = dir.walkTopDown().filter { it.isFile }.joinToString("\n") { it.readText() }
        safeDeleteTree(dir)
        assertTrue("App started" in log, "the control: the app's log was captured")
        for ((where, text) in mapOf("exception" to thrown.toString(), "log" to log, "stdout/stderr" to printed.toString(), "java.util.logging" to records.toString())) {
            assertFalse(secret in text, "the token is in the $where")
        }
    }
}
