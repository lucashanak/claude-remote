package com.clauderemote.session.service.crp.carrier

import com.clauderemote.connection.LongReads
import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.conn.CrpPipe
import com.clauderemote.session.service.crp.conn.CrpTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException
import java.net.Socket
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket

/**
 * CRP/1 straight over TLS 1.3 to crd's network entry, without SSH (contract Q1/22 §3; not wired anywhere before N1b). The
 * server is known by its pinned key alone ([pins]: today's and, during a rotation, the next one), this device by [identity].
 *
 * An opened pipe is NOT a connection yet: the server judges our certificate only after our side of the handshake is done, so
 * a refused device sees [CarrierFail.CLOSED_BEFORE_MAGIC] on the pipe. Connected = `WELCOME`.
 */
internal class TlsCrpTransport(
    private val dial: SocketDial,
    private val pins: Set<String>,
    private val identity: DeviceIdentity,
    private val connectMs: Long = CONNECT_MS,
    private val handshakeMs: Long = HANDSHAKE_MS,
    private val supported: () -> Boolean = { TLS13_WITH_ALPN },
) : CrpTransport {
    init {
        require(pins.size in 1..2 && pins.all(KeyPin::isPin)) { "want one or two pins" }
    }

    override suspend fun open(): CrpPipe {
        if (!supported()) throw CarrierException(CarrierFail.UNSUPPORTED)
        val trust = PinnedServerTrust(pins)
        val opened = Opened()
        try {
            val raw = step(connectMs, CarrierFail.UNREACHABLE) { dial.dial(opened::own) }
            val tls = step(handshakeMs, CarrierFail.TLS) { handshake(raw, trust) }
            return TlsCrpPipe(raw, tls)
        } catch (e: Throwable) { // also a cancelled open: nothing it dialed stays, and closing ends the blocked step
            opened.close()
            throw if (trust.refused && e is CarrierException) CarrierException(CarrierFail.PIN_MISMATCH) else e
        }
    }

    /** Run a [block] that blocks, for at most [ms]. On its own scope: neither the limit nor a cancelled caller waits for it. */
    private suspend fun <T : Any> step(ms: Long, otherwise: CarrierFail, block: () -> T): T {
        val run = BLOCKING.async {
            try {
                block()
            } catch (e: CarrierException) {
                throw e
            } catch (_: Exception) {
                throw CarrierException(otherwise)
            }
        }
        return withTimeoutOrNull(ms) { run.await() } ?: throw CarrierException(CarrierFail.TIMEOUT)
    }

    private fun handshake(raw: Socket, trust: PinnedServerTrust): SSLSocket {
        // a context per attempt, so there is no session to resume: every connection proves both keys again
        val context = SSLContext.getInstance(TLS13)
        context.init(arrayOf(DeviceKeyManager(identity)), arrayOf(trust), null)
        val tls = context.socketFactory.createSocket(raw, SNI, 443, true) as SSLSocket
        tls.useClientMode = true
        tls.sslParameters = tls.sslParameters.apply {
            protocols = arrayOf(TLS13)
            applicationProtocols = arrayOf(ALPN)
            serverNames = listOf(SNIHostName(SNI))
        }
        tls.startHandshake()
        // a server that knows no ALPN finishes the handshake all the same (Q1/22 S1)
        if (tls.applicationProtocol != ALPN) throw CarrierException(CarrierFail.ALPN)
        return tls
    }

    /** What an attempt opened; anything that comes after [close] is closed at once. */
    private class Opened : Closeable {
        private val held = ArrayList<Closeable>()
        private var closed = false

        fun own(c: Closeable) {
            synchronized(held) { if (!closed) { held += c; return } }
            c.close()
        }

        override fun close() {
            val all = synchronized(held) { closed = true; held.toList() }
            for (c in all) try { c.close() } catch (_: Exception) {}
        }
    }

    internal companion object {
        const val ALPN = "crp/1"
        const val SNI = "crd.invalid"
        const val CONNECT_MS = 10_000L
        const val HANDSHAKE_MS = 5_000L
        private const val TLS13 = "TLSv1.3"
        private val BLOCKING = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** Android has both only from API 29; asked by reflection, since common code cannot see the API level. */
        val TLS13_WITH_ALPN: Boolean by lazy {
            try {
                SSLContext.getInstance(TLS13)
                SSLSocket::class.java.getMethod("getApplicationProtocol")
                SSLParameters::class.java.getMethod("setApplicationProtocols", Array<String>::class.java)
                true
            } catch (_: Exception) {
                false
            }
        }
    }
}

/**
 * One TLS connection as a [CrpPipe].
 *
 * It does NOT keep the in-flight promise of [CrpPipe.write] (128 KiB unacknowledged end to end): the JVM sees only its own
 * writes. What it bounds is local — `SO_SNDBUF` 64 KiB on TCP, plus at most 64 KiB queued in OkHttp on a WebSocket; behind
 * that lie the kernel's and the receiver's buffers (~230-280 KB were measured on loopback) and the edge's. On a slow uplink a
 * PING can therefore "go out" long before it arrives, and the liveness may end a live link as `hung`. Acknowledgement
 * between the ends is decided before N4 (Q1/22 V4).
 */
internal class TlsCrpPipe(private val raw: Socket, private val tls: SSLSocket) : CrpPipe {
    @Volatile private var closed = false
    @Volatile private var received = 0L

    /** When the write in progress started (nanoTime), null = none. */
    @Volatile private var writingSince: Long? = null
    private val buf = ByteArray(PIECE)

    override suspend fun read(): ByteArray? = withContext(LongReads) {
        val n = try { tls.inputStream.read(buf) } catch (_: IOException) { -1 }
        if (n >= 0) {
            received += n
            return@withContext buf.copyOf(n)
        }
        // an end without close_notify is no news: CRP frames carry their length, a cut one is never taken for whole
        // the connection ended by itself: before the magic it says so, whatever the exception was (Q1/22 V3)
        if (!closed && received < Crp.MAGIC.size) throw CarrierException(CarrierFail.CLOSED_BEFORE_MAGIC)
        null
    }

    /** A failed write says only that: the magic may lie unread, so what kind of end it was is [read]'s to say. */
    override suspend fun write(bytes: ByteArray) {
        writingSince = System.nanoTime() // the wait for a thread counts: nothing moves meanwhile
        try {
            withContext(Dispatchers.IO) {
                for (at in bytes.indices step PIECE) tls.outputStream.write(bytes, at, minOf(PIECE, bytes.size - at))
            }
        } catch (_: IOException) {
            throw IOException("crp carrier: write failed")
        } finally {
            writingSince = null
        }
    }

    override fun stuckInTransportMs(): Long = writingSince?.let { (System.nanoTime() - it) / 1_000_000 } ?: 0

    override fun exitStatus(): Int? = null

    /**
     * The socket below first: `SSLSocket.close()` waits for the lock of a write that is stuck, and that write ends only with
     * its socket (Q1/22 V2: 12 s and more against 6 ms). Our close_notify is given up for it.
     */
    override fun close() {
        closed = true
        try { raw.close() } catch (_: Exception) {}
        try { tls.close() } catch (_: Exception) {}
    }

    private companion object {
        const val PIECE = 16 * 1024
    }
}
