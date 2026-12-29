package com.clauderemote.integration

import com.clauderemote.session.service.crp.carrier.CarrierException
import com.clauderemote.session.service.crp.carrier.CarrierFail
import com.clauderemote.session.service.crp.carrier.DeviceIdentity
import com.clauderemote.session.service.crp.carrier.deviceCertificate
import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.conn.CrpPipe
import com.clauderemote.testsupport.safeDeleteTree
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.assertContentEquals
import kotlin.test.fail

/** A key of `protocol/crp/net/vectors.json`, as a server's or as this device's ([used]: how often the private key was asked for). */
internal class NetVectorKey(json: JsonObject) : DeviceIdentity {
    val pin = json["pin"]!!.jsonPrimitive.content
    val pkcs8: String = json["pkcs8_b64"]!!.jsonPrimitive.content
    val used = AtomicInteger()
    private val private: PrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(pkcs8)))
    private val public = json["spki_hex"]!!.jsonPrimitive.content.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        .let { KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(it)) }
    override val key: PrivateKey get() { used.incrementAndGet(); return private }
    override val cert: X509Certificate by lazy { deviceCertificate(private, public) }

    companion object {
        private val all by lazy {
            // Gradle runs the tests of :shared in shared/
            Json.parseToJsonElement(File("../protocol/crp/net/vectors.json").readText()).jsonObject["keys"]!!.jsonArray.map { it.jsonObject }
        }

        fun of(name: String) = NetVectorKey(all.single { it["name"]!!.jsonPrimitive.content == name })
    }
}

/** One event of `netpeer`, [at] = when it was read (nanoTime). */
internal class PeerEvent(val at: Long, val json: JsonObject) {
    val ev: String get() = str("ev")
    fun str(k: String): String = json[k]?.jsonPrimitive?.content.orEmpty()
    fun int(k: String): Int = str(k).toInt()
    override fun toString() = json.toString()
}

/**
 * The real `crd/internal/netin` over a directory of its own, with a talker instead of the daemon, and a stand-in of a Cloudflare
 * tunnel in front of it: the program `crd/internal/netin/netpeer` ([BIN]). It never sees the box's `~/.claude-remote`.
 * Everything ends with [close]; should the test's JVM die, the end of its stdin ends the program.
 */
internal class NetPeer private constructor(private val root: File, val port: Int, private val process: Process) : Closeable {
    private val events = ArrayList<PeerEvent>()
    private val stdin = process.outputStream.bufferedWriter()

    init {
        thread(isDaemon = true, name = "netpeer-out") {
            process.inputStream.bufferedReader().forEachLine { l ->
                val e = PeerEvent(System.nanoTime(), Json.parseToJsonElement(l).jsonObject)
                synchronized(events) { events += e }
            }
        }
    }

    fun all(): List<PeerEvent> = synchronized(events) { events.toList() }

    /** The lines netin logged since [from], as the daemon's log would show them. */
    fun log(from: Int = 0): List<PeerEvent> = all().drop(from).filter { it.ev == "log" }

    /** Where the events stand now: a [from] for what comes later. */
    fun mark(): Int = synchronized(events) { events.size }

    suspend fun await(what: String, from: Int = 0, ms: Long = 10_000, ok: (PeerEvent) -> Boolean): PeerEvent {
        val end = System.nanoTime() + ms * 1_000_000
        while (true) {
            all().drop(from).firstOrNull(ok)?.let { return it }
            if (System.nanoTime() > end || !process.isAlive) fail("no '$what' within $ms ms; netpeer said:\n" + all().joinToString("\n"))
            delay(5)
        }
    }

    suspend fun awaitLog(line: String, from: Int = 0, ms: Long = 10_000, ok: (PeerEvent) -> Boolean = { true }): PeerEvent =
        await(line, from, ms) { it.ev == "log" && it.str("line") == line && ok(it) }

    fun command(c: String) = synchronized(stdin) { stdin.write(c + "\n"); stdin.flush() }

    suspend fun status(): PeerEvent { val m = mark(); command("status"); return await("status", m) { it.ev == "status" } }

    suspend fun awaitKnown(n: Int, ms: Long = 5_000) {
        val end = System.nanoTime() + ms * 1_000_000
        while (true) {
            val s = status()
            if (s.int("known") == n) return
            if (System.nanoTime() > end) fail("known connections: want $n, $s")
            delay(20)
        }
    }

    /** A file of the contract, as its writer must do it: private and by a rename. */
    fun write(name: String, text: String) = write(root, name, text)

    fun remove(name: String) = Files.delete(File(root, name).toPath())

    fun devices(vararg rows: Pair<NetVectorKey, String>) = write("crd/net/devices", list(rows))

    fun serverKey(k: NetVectorKey) = write("crd/net/server.key", pem(k))

    private val closed = AtomicBoolean()

    override fun close() {
        if (closed.getAndSet(true)) return
        try {
            runCatching { synchronized(stdin) { stdin.close() } }
            if (!process.waitFor(10, TimeUnit.SECONDS)) { process.destroyForcibly().waitFor(); fail("netpeer did not end by itself") }
        } finally {
            safeDeleteTree(root)
        }
    }

    companion object {
        const val BIN = "NETPEER_BIN"

        private fun pem(k: NetVectorKey) =
            "-----BEGIN PRIVATE KEY-----\n" + k.pkcs8.chunked(64).joinToString("\n") + "\n-----END PRIVATE KEY-----\n"

        private fun list(rows: Array<out Pair<NetVectorKey, String>>) =
            rows.joinToString("") { (k, dev) -> "${k.pin} $dev 1798329600 Test device\n" }

        private fun write(root: File, name: String, text: String) {
            val to = File(root, name).toPath()
            val tmp = Files.createTempFile(to.parent, ".tmp", "", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            Files.write(tmp, text.toByteArray())
            Files.move(tmp, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }

        /** The entry open with [server]'s key for [devices]. Without the binary: skipped locally, FAILS in CI. */
        suspend fun start(server: NetVectorKey, vararg devices: Pair<NetVectorKey, String>): NetPeer {
            val bin = System.getenv(BIN)?.let(::File)?.takeIf { it.canExecute() }
            if (bin == null) {
                if (System.getenv("CI") != null) fail("$BIN is not set or not executable: CI must build netpeer for this test (tests.yml)")
                assumeTrue("$BIN not set (go build ./internal/netin/netpeer in crd/)", false)
            }
            repeat(5) { // the port is free when asked, but another process may take it before netin does
                val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
                val root = Files.createTempDirectory("netpeer").toFile()
                // 0700 whatever the umask: netin refuses directories that others may write to
                Files.createDirectories(File(root, "crd/net").toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
                File(root, "netpeer-test").writeText("")
                write(root, "crd-net.on", "crd-net 1 127.0.0.1:$port\n")
                write(root, "crd/net/server.key", pem(server))
                write(root, "crd/net/devices", list(devices))
                val log = File(root, "stderr")
                val p = ProcessBuilder(bin!!.path, root.path, "127.0.0.1:$port").redirectError(log).start()
                val peer = NetPeer(root, port, p)
                try {
                    val first = peer.await("open or listen", ms = 20_000) { it.ev == "log" && (it.str("line") == "net-open" || it.str("why") == "listen") }
                    if (first.str("line") == "net-open") return peer
                } catch (e: Throwable) {
                    System.err.println("netpeer stderr: " + log.readText())
                    runCatching { peer.close() }
                    throw e
                }
                peer.close()
            }
            fail("no free port for netin in five attempts")
        }
    }
}

/** The app's side of one connection: the bytes in order, and how it ended. */
internal class NetClient(val pipe: CrpPipe) {
    private var left = ByteArray(0)

    suspend fun take(n: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        while (out.size() < n) {
            if (left.isEmpty()) left = pipe.read() ?: fail("the connection ended after ${out.size()} of $n bytes")
            val k = minOf(n - out.size(), left.size)
            out.write(left, 0, k)
            left = left.copyOfRange(k, left.size)
        }
        return out.toByteArray()
    }

    /** The magic, then the talker's [mode]. */
    suspend fun talk(mode: String): NetClient {
        assertContentEquals(Crp.MAGIC, take(Crp.MAGIC.size))
        pipe.write("$mode\n".toByteArray())
        return this
    }

    suspend fun echoes(text: String) { pipe.write(text.toByteArray()); assertContentEquals(text.toByteArray(), take(text.length)) }

    /** One read: "bytes", "end" or the class of the failure. */
    suspend fun first(): String { var got = false; val e = ending { got = pipe.read() != null }; return if (got) "bytes" else e }

    /** Reads to the end: "end" = null (an ordinary end), otherwise the class of the failure. */
    suspend fun end(): String = ending { while (pipe.read() != null) Unit }

    companion object {
        suspend fun ending(block: suspend () -> Unit): String =
            try { block(); "end" } catch (e: CarrierException) { e.fail.wire } catch (e: java.io.IOException) { "io: ${e.message}" }

        /** The same bytes as `pattern` of netpeer. */
        fun pattern(n: Int, salt: Char) = ByteArray(n) { i -> ((i * 31) xor ((i shr 8) * 7) xor ((i shr 16) * 13) xor salt.code).toByte() }

        val REFUSED = setOf(CarrierFail.CLOSED_BEFORE_MAGIC.wire, CarrierFail.TLS.wire)
    }
}
