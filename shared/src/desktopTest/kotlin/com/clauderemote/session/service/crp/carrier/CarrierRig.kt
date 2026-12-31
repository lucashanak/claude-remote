package com.clauderemote.session.service.crp.carrier

import com.clauderemote.session.service.crp.CrpGolden
import com.clauderemote.session.service.crp.codec.Crp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

/** A key of `protocol/crp/net/vectors.json`, the place of truth both sides read. */
internal class NetKey(json: JsonObject) {
    val name = json["name"]!!.jsonPrimitive.content
    val pin = json["pin"]!!.jsonPrimitive.content
    val spki = CrpGolden.hex(json["spki_hex"]!!.jsonPrimitive.content)
    val public: PublicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki))
    val key: PrivateKey = KeyFactory.getInstance("EC")
        .generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(json["pkcs8_b64"]!!.jsonPrimitive.content)))
    val cert: X509Certificate by lazy { deviceCertificate(key, public) }
}

internal object NetVectors {
    val json: JsonObject = Json.parseToJsonElement(File(CrpGolden.dir, "../net/vectors.json").readText()).jsonObject
    val keys: List<NetKey> = json["keys"]!!.jsonArray.map { NetKey(it.jsonObject) }
    fun key(name: String): NetKey = keys.single { it.name == name }
    val server1 = key("server-1")
    val server2 = key("server-2")
    val device1 = key("device-1")
}

/** [NetKey] as this device; counts how often its private key was asked for (= certificates offered). */
internal class TestIdentity(private val of: NetKey = NetVectors.device1) : DeviceIdentity {
    val used = AtomicInteger()
    override val key: PrivateKey get() { used.incrementAndGet(); return of.key }
    override val cert: X509Certificate get() = of.cert
}

/** Certificates the production code never makes: from a CA, expired. */
internal object TestCerts {
    private fun der(tag: Int, vararg parts: ByteArray): ByteArray {
        val body = parts.fold(ByteArray(0)) { a, b -> a + b }
        val len = when {
            body.size < 128 -> byteArrayOf(body.size.toByte())
            body.size < 256 -> byteArrayOf(0x81.toByte(), body.size.toByte())
            else -> byteArrayOf(0x82.toByte(), (body.size shr 8).toByte(), body.size.toByte())
        }
        return byteArrayOf(tag.toByte()) + len + body
    }

    fun make(subject: String, public: PublicKey, issuer: String, signer: PrivateKey, until: String = "491231235959Z", ca: Boolean = false): X509Certificate {
        val alg = der(0x30, CrpGolden.hex("06082a8648ce3d040302"))
        fun name(cn: String) = der(0x30, der(0x31, der(0x30, CrpGolden.hex("0603550403"), der(0x0c, cn.toByteArray()))))
        val basicConstraints = der(0x30, CrpGolden.hex("0603551d13"), CrpGolden.hex("0101ff"), der(0x04, der(0x30, CrpGolden.hex("0101ff"))))
        val ext = if (ca) der(0xa3, der(0x30, basicConstraints)) else ByteArray(0)
        val tbs = der(
            0x30, der(0xa0, CrpGolden.hex("020102")), der(0x02, BigInteger.valueOf(System.nanoTime()).toByteArray()), alg, name(issuer),
            der(0x30, der(0x17, "200101000000Z".toByteArray()), der(0x17, until.toByteArray())), name(subject), public.encoded, ext,
        )
        val sig = Signature.getInstance("SHA256withECDSA").run { initSign(signer); update(tbs); sign() }
        val all = der(0x30, tbs, alg, der(0x03, byteArrayOf(0), sig))
        return CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(all)) as X509Certificate
    }
}

/** Holds every thread of `Dispatchers.IO` while [block] runs. */
internal suspend fun <T> withIoFull(block: suspend () -> T): T {
    val threads = maxOf(64, Runtime.getRuntime().availableProcessors())
    val taken = CountDownLatch(threads)
    val release = CountDownLatch(1)
    val scope = CoroutineScope(Dispatchers.IO)
    repeat(threads) { scope.launch { taken.countDown(); release.await() } }
    try {
        check(taken.await(20, TimeUnit.SECONDS)) { "Dispatchers.IO is not free" }
        return block()
    } finally {
        release.countDown()
    }
}

/** A loopback server: [serve] runs on a thread of its own per connection; everything it opened ends with [close]. */
internal open class LoopServer(private val receiveBuffer: Int? = null, private val serve: (Socket) -> Unit) : Closeable {
    private val listener = ServerSocket().apply {
        receiveBuffer?.let { receiveBufferSize = it }
        bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
    }
    val port: Int = listener.localPort
    val accepted = CopyOnWriteArrayList<Socket>()

    init {
        thread(isDaemon = true, name = "loop-accept") {
            while (true) {
                val s = try { listener.accept() } catch (_: Exception) { return@thread }
                accepted += s
                thread(isDaemon = true, name = "loop-serve") { try { serve(s) } catch (_: Exception) {} finally { s.close() } }
            }
        }
    }

    override fun close() {
        listener.close()
        accepted.forEach { it.close() }
    }
}

/**
 * The stand-in of crd's network entry: TLS over the accepted socket with [key]'s certificate. [deviceCerts] = the client
 * certificates that reached it (recorded before the verdict), [handshakes] = the ones it finished.
 */
internal class TlsServer(
    key: NetKey = NetVectors.server1,
    cert: X509Certificate = key.cert,
    private val alpn: Array<String> = arrayOf("crp/1"),
    private val protocol: String = "TLSv1.3",
    private val admit: Boolean = true,
    receiveBuffer: Int? = null,
    private val talk: (SSLSocket) -> Unit = { it.outputStream.write(Crp.MAGIC); echo(it) },
) : Closeable {
    val deviceCerts = CopyOnWriteArrayList<X509Certificate>()
    val handshakes = AtomicInteger()
    val names = CopyOnWriteArrayList<String>()

    private val context: SSLContext = SSLContext.getInstance("TLS").apply {
        val store = KeyStore.getInstance("PKCS12").apply { load(null, null); setKeyEntry("k", key.key, CharArray(0), arrayOf(cert)) }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, CharArray(0)) }
        val clients = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                deviceCerts += chain
                if (!admit) throw CertificateException("unknown device")
            }
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        init(keys.keyManagers, arrayOf(clients), null)
    }
    private val server = LoopServer(receiveBuffer) { raw ->
        val tls = context.socketFactory.createSocket(raw, null, raw.port, true) as SSLSocket
        tls.useClientMode = false
        tls.sslParameters = tls.sslParameters.apply {
            protocols = arrayOf(protocol)
            applicationProtocols = alpn
            needClientAuth = true
        }
        tls.startHandshake()
        handshakes.incrementAndGet()
        (tls.session as javax.net.ssl.ExtendedSSLSession).requestedServerNames.forEach { names += String(it.encoded) }
        talk(tls)
    }
    val port: Int get() = server.port
    val accepted get() = server.accepted

    override fun close() = server.close()

    companion object {
        fun echo(s: Socket) {
            val b = ByteArray(8192)
            while (true) { val n = s.inputStream.read(b); if (n < 0) return; s.outputStream.write(b, 0, n) }
        }
    }
}

/**
 * The stand-in of the edge with cloudflared behind it: a WebSocket server written by hand. It answers [status] and, on 101,
 * runs [session]; [toTcp] carries the bytes to a TCP port like a `tcp://` service does. [requests] = the raw upgrade requests.
 */
internal class WsServer(
    status: Int = 101,
    extraHeader: String = "",
    receiveBuffer: Int? = null,
    session: (WsServer, Socket) -> Unit,
) : Closeable {
    val requests = CopyOnWriteArrayList<String>()
    private val server = LoopServer(receiveBuffer) { s ->
        val request = readHead(s.inputStream)
        requests += request
        if (status != 101) {
            s.outputStream.write("HTTP/1.1 $status No\r\n${extraHeader}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        } else {
            val nonce = Regex("(?i)sec-websocket-key: (\\S+)").find(request)!!.groupValues[1]
            val accept = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1").digest((nonce + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
            )
            s.outputStream.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n$extraHeader\r\n".toByteArray())
            session(this, s)
        }
    }
    val port: Int get() = server.port
    val url: String get() = "ws://127.0.0.1:$port/"
    val accepted get() = server.accepted

    override fun close() = server.close()

    companion object {
        private fun readHead(input: InputStream): String {
            val b = ByteArrayOutputStream()
            while (!b.toString("ISO-8859-1").endsWith("\r\n\r\n")) { val c = input.read(); if (c < 0) error("eof"); b.write(c) }
            return b.toString("ISO-8859-1")
        }

        /** The next binary message, null at a close frame; a ping goes to [onPing] and reads as an empty message. */
        fun readMessage(input: DataInputStream, onPing: () -> Unit = {}): ByteArray? {
            val first = input.readUnsignedByte()
            check(first and 0x40 == 0) { "a compressed message" }
            val op = first and 0x0f
            val second = input.readUnsignedByte()
            val size = when (val l = second and 0x7f) { 126 -> input.readUnsignedShort(); 127 -> input.readLong().toInt(); else -> l }
            val mask = ByteArray(4).also { input.readFully(it) }
            val data = ByteArray(size).also { input.readFully(it) }
            for (i in data.indices) data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
            if (op == 9) onPing()
            return if (op == 8) null else data
        }

        fun pong(ws: Socket) = synchronized(ws) { ws.outputStream.write(byteArrayOf(0x8a.toByte(), 0)) }

        fun message(data: ByteArray): ByteArray = when {
            data.size < 126 -> byteArrayOf(0x82.toByte(), data.size.toByte())
            data.size < 65536 -> byteArrayOf(0x82.toByte(), 126, (data.size shr 8).toByte(), data.size.toByte())
            else -> error("too long for a test message")
        } + data

        /**
         * Carry the WebSocket to 127.0.0.1:[port]. [split] cuts what one read of the TCP side gave into messages; before it
         * the reads of [gluedMs] are glued together, so a message carries several TLS records and ends inside one.
         */
        fun toTcp(port: Int, gluedMs: Long = 0, split: (ByteArray) -> List<ByteArray> = { listOf(it) }): (WsServer, Socket) -> Unit = { _, ws ->
            Socket("127.0.0.1", port).use { tcp ->
                thread(isDaemon = true) {
                    try {
                        val b = ByteArray(16 * 1024)
                        val out = ws.outputStream.buffered(64 * 1024)
                        while (true) {
                            var n = tcp.inputStream.read(b)
                            if (n < 0) break
                            if (gluedMs > 0) {
                                Thread.sleep(gluedMs)
                                while (n < b.size && tcp.inputStream.available() > 0) n += tcp.inputStream.read(b, n, b.size - n)
                            }
                            synchronized(ws) { for (m in split(b.copyOf(n))) out.write(message(m)); out.flush() }
                        }
                    } catch (_: Exception) {
                    } finally {
                        ws.close()
                    }
                }
                val input = DataInputStream(ws.inputStream.buffered())
                while (true) tcp.outputStream.write(readMessage(input) { pong(ws) } ?: break)
            }
        }
    }
}
