package com.clauderemote.connection

import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The real WebSocket of [CloudflareProxy], over TLS to a loopback server that has stopped reading: once the transport is given up
 * ([LinkPulse.abort]), what was written and not sent is gone. A new connection takes input right after that, so none of it may
 * still arrive, neither from OkHttp's queue nor from the kernel's.
 */
class CloudflareProxyAbortTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(90)

    @Test fun anAbortedTunnelSendsNothingMore() {
        val store = File(Files.createTempDirectory("cf-abort").toFile(), "store.p12")
        try {
            keyStore(store)
            trusting(store) { abortOverAStuckUplink(store) }
        } finally {
            store.delete(); store.parentFile.delete()
        }
    }

    private fun abortOverAStuckUplink(store: File) {
        val keys = KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, PASSWORD.toCharArray()) } }
        val manager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, PASSWORD.toCharArray()) }
        val tls = SSLContext.getInstance("TLS").apply { init(manager.keyManagers, null, null) }
        tls.serverSocketFactory.createServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { server ->
            val readOn = CountDownLatch(1)
            val result = CompletableFuture<Pair<Long, String>>()   // bytes read, how it ended
            thread(isDaemon = true) {
                try {
                    server.accept().use { s ->
                        val input = s.getInputStream()
                        val head = StringBuilder()
                        while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                        val key = Regex("(?i)Sec-WebSocket-Key: (.*)\r\n").find(head)!!.groupValues[1].trim()
                        val accept = Base64.getEncoder().encodeToString(
                            MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
                        )
                        s.getOutputStream().apply {
                            write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                                "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray())
                            flush()
                        }
                        readOn.await()
                        var n = 0L
                        val buf = ByteArray(65_536)
                        val end = try { while (true) { val r = input.read(buf); if (r < 0) break; n += r }; "EOF" } catch (e: IOException) { "${e.message}" }
                        result.complete(n to end)
                    }
                } catch (e: Exception) { result.completeExceptionally(e) }
            }
            val proxy = CloudflareProxy("localhost:${server.localPort}")
            try {
                proxy.connect(null, "ssh", 22, 10_000)
                val piece = ByteArray(32_768).also { java.util.Random(1).nextBytes(it) }
                val out = proxy.outputStream
                repeat(PIECES) { out.write(piece); out.flush() }
                Thread.sleep(500)
                assertTrue((proxy.queuedBytes() ?: 0) > 1_000_000, "the uplink is not stuck: ${proxy.queuedBytes()}")
                val t0 = System.nanoTime()
                proxy.pulse.abort()
                assertTrue((System.nanoTime() - t0) / 1_000_000 < 2_000, "the abort waited")
                Thread.sleep(500)
                readOn.countDown()
                val (bytes, end) = result.get(20, TimeUnit.SECONDS)
                // what the kernel of the receiving side had already taken is out of our hands
                assertTrue(bytes < 200_000, "$bytes of ${PIECES * piece.size} bytes arrived after the abort ($end)")
            } finally {
                readOn.countDown()
                proxy.close()
            }
        }
    }

    /** A certificate of its own for localhost, made by the JDK the test runs on. */
    private fun keyStore(store: File) {
        val tool = File(System.getProperty("java.home"), "bin/keytool").path
        val p = ProcessBuilder(
            tool, "-genkeypair", "-alias", "test", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost",
            "-validity", "2", "-storetype", "PKCS12", "-keystore", store.path, "-storepass", PASSWORD,
        ).redirectErrorStream(true).start()
        val said = p.inputStream.bufferedReader().readText()
        assertEquals(0, p.waitFor(), said)
    }

    /** OkHttp asks for the platform's trusted certificates when its client is built. */
    private fun trusting(store: File, block: () -> Unit) {
        val mine = mapOf("javax.net.ssl.trustStore" to store.path, "javax.net.ssl.trustStorePassword" to PASSWORD, "javax.net.ssl.trustStoreType" to "PKCS12")
        val before = mine.keys.associateWith { System.getProperty(it) }
        mine.forEach { (k, v) -> System.setProperty(k, v) }
        try { block() } finally { before.forEach { (k, v) -> if (v == null) System.clearProperty(k) else System.setProperty(k, v) } }
    }

    private companion object {
        const val PASSWORD = "changeit"
        const val PIECES = 300   // 9.6 MB, more than the socket's buffers take
    }
}
