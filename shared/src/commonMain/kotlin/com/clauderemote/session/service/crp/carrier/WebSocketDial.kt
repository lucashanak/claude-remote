package com.clauderemote.session.service.crp.carrier

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.internal.ws.RealWebSocket
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * Through a Cloudflare tunnel whose service is `tcp://`: the edge ends the outer TLS and cloudflared unwraps the WebSocket,
 * so crd sees the same bytes as over [TcpDial]. [url] is `wss://<hostname>/`; [headers] carry the access token, appear in no
 * exception and no log, and never go out in the clear (`ws://` with headers only to 127.0.0.1, for tests).
 *
 * One dial normally sends one request. OkHttp repeats it once by itself after a 503 with `Retry-After: 0` or a 408, to the
 * same host, and offers no switch for it (its network interceptors do not run for a WebSocket).
 *
 * `CloudflareProxy` has its own copy of this for SSH until this carrier replaces it.
 */
internal class WebSocketDial(
    private val url: String,
    private val headers: Map<String, String> = emptyMap(),
    private val dns: Dns = Dns.SYSTEM,
    private val pingMs: Long = PING_MS,
) : SocketDial {
    init {
        require(headers.isEmpty() || url.startsWith("wss://", ignoreCase = true) || isLoopback(url)) { "headers over ws://" }
    }

    override fun dial(own: (Closeable) -> Unit): Socket {
        val request = Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
        val client = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1)) // a WebSocket upgrade does not exist in the HTTP/2 the edge would pick
            // a 302 is Access asking for a login: an answer, not a way — OkHttp would send our headers on to its target
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true) // without it OkHttp never tries the host's next address
            .dns(dns)
            .connectTimeout(ADDRESS_MS, TimeUnit.MILLISECONDS) // per address; the whole dial is limited by the caller
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(0, TimeUnit.MILLISECONDS) // how long a write may be stuck is CRP's decision, not OkHttp's 10 s
            // as CloudflareProxy: the edge closes an idle WebSocket and CRP pings only every 120 s in the background
            .pingInterval(pingMs, TimeUnit.MILLISECONDS)
            .socketFactory(TunedSockets)
            // no permessage-deflate, neither offered nor accepted: OkHttp inflates without a limit (a few hundred KB from
            // whoever ends the outer TLS would exhaust the heap before the pin is checked), and TLS bytes do not compress
            .addInterceptor { chain ->
                val plain = chain.request().newBuilder().removeHeader(EXTENSIONS).build()
                chain.proceed(plain).newBuilder().removeHeader(EXTENSIONS).build()
            }
            .build()
        val socket = WebSocketSocket(client, pingMs)
        own(socket)
        socket.open(request)
        return socket
    }

    private object TunedSockets : SocketFactory() {
        override fun createSocket(): Socket = Socket().tuned()
        override fun createSocket(host: String?, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: String?, port: Int, local: InetAddress?, localPort: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: InetAddress?, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: InetAddress?, port: Int, local: InetAddress?, localPort: Int): Socket = throw UnsupportedOperationException()
    }

    internal companion object {
        const val PING_MS = 15_000L
        private const val EXTENSIONS = "Sec-WebSocket-Extensions"

        private fun isLoopback(url: String): Boolean =
            url.startsWith("ws://") && url.replaceFirst("ws", "http").toHttpUrlOrNull()?.host == "127.0.0.1"

        /** A silent address (IPv6 without a route) must leave time for the next. The caller's 10 s are enough for two, not for three. */
        private const val ADDRESS_MS = 4_000L
    }
}

/**
 * A WebSocket that looks like a connected [Socket], so that TLS can run over it. The messages are only pieces of one byte
 * stream: their borders mean nothing, neither ours nor the other side's.
 *
 * OkHttp ends a WebSocket whose ping got no pong before the next one. That is right on a silent line, but a pong also stays
 * away while our own reader stands (OkHttp's only reader waits in `onMessage`, and reading on would need unlimited memory),
 * and it comes late behind much incoming data. So it counts as received whenever a message came and while the reader stands
 * ([alive]); how long the reader may stand is up to CRP's liveness. While a write is stuck OkHttp sends and checks no ping.
 * Not covered: a line that needs over 15 s for what the kernel holds behind a ping (below ~10 KB/s) may still be ended.
 *
 * OkHttp queues its pongs to the other side's pings without a limit; only who ends the outer TLS can fill that queue.
 */
internal class WebSocketSocket(private val client: OkHttpClient, private val pingMs: Long) : Socket() {
    private val lock = Object()

    // all guarded by [lock]
    private val received = ArrayDeque<ByteArray>()
    private var receivedBytes = 0
    private var headOffset = 0
    private var up = false
    private var ended = false
    private var closed = false
    private var fail: CarrierFail? = null
    private var ws: WebSocket? = null

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = synchronized(lock) { up = true; lock.notifyAll() }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = synchronized(lock) {
            // a reader that lags holds OkHttp's reader here, and so the sender through TCP
            alive(webSocket)
            while (receivedBytes > RECEIVE_MAX && !closed) {
                lock.wait(pingMs / 3)
                alive(webSocket)
            }
            if (closed || bytes.size == 0) return@synchronized
            received.addLast(bytes.toByteArray())
            receivedBytes += bytes.size
            lock.notifyAll()
        }

        override fun onMessage(webSocket: WebSocket, text: String) = end(CarrierFail.UNREACHABLE) // cloudflared sends binary only

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = end(CarrierFail.UNREACHABLE)

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = end(
            when {
                response != null && response.code != 101 -> CarrierFail.GATE
                t is SocketTimeoutException -> CarrierFail.TIMEOUT
                else -> CarrierFail.UNREACHABLE
            }
        )
    }

    private fun end(why: CarrierFail) = synchronized(lock) {
        if (!ended) { ended = true; fail = why }
        lock.notifyAll()
    }

    /** Takes the pong as received. OkHttp has no public way; its `WebSocket` is always this class (4.12, pinned by tests). */
    private fun alive(webSocket: WebSocket) {
        (webSocket as? RealWebSocket)?.onReadPong(ByteString.EMPTY)
    }

    /** Bytes OkHttp has not handed to its socket yet. */
    fun queuedBytes(): Long = synchronized(lock) { ws }?.queueSize() ?: 0

    /** Connect and wait for the 101. */
    fun open(request: Request) {
        val started = client.newWebSocket(request, listener)
        val late = synchronized(lock) { ws = started; closed }
        if (late) started.cancel()
        synchronized(lock) {
            while (!up && !ended && !closed) lock.wait()
            if (!up || closed) throw CarrierException(fail ?: CarrierFail.UNREACHABLE)
        }
    }

    private val input = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int = synchronized(lock) {
            if (len == 0) return 0
            while (received.isEmpty() && !ended && !closed) lock.wait()
            if (closed) throw SocketException("closed")
            val head = received.firstOrNull() ?: return -1
            val n = minOf(len, head.size - headOffset)
            head.copyInto(b, off, headOffset, headOffset + n)
            headOffset += n
            receivedBytes -= n
            if (headOffset == head.size) { received.removeFirst(); headOffset = 0 }
            lock.notifyAll()
            n
        }

        override fun available(): Int = synchronized(lock) { receivedBytes }
        override fun close() = this@WebSocketSocket.close()
    }

    private val output = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        /** Returns once at most [QUEUE_MAX] bytes wait in OkHttp, whose `send` itself never blocks (it queues up to 16 MiB). */
        override fun write(b: ByteArray, off: Int, len: Int) {
            val socket = synchronized(lock) { ws } ?: throw SocketException("not connected")
            if (over() || !socket.send(b.toByteString(off, len))) throw SocketException("closed")
            while (socket.queueSize() > QUEUE_MAX) {
                if (over()) throw SocketException("closed")
                synchronized(lock) { if (!closed && !ended) lock.wait(QUEUE_POLL_MS) } // OkHttp tells nobody when its queue shrinks
            }
        }

        override fun close() = this@WebSocketSocket.close()
    }

    private fun over(): Boolean = synchronized(lock) { closed || ended }

    override fun getInputStream(): InputStream = input
    override fun getOutputStream(): OutputStream = output

    /** At once: a WebSocket close frame would wait in the queue behind what a stuck link does not take. */
    override fun close() {
        val socket = synchronized(lock) {
            if (closed) return
            closed = true
            lock.notifyAll()
            ws
        }
        socket?.cancel()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    // what a TLS socket asks of the socket below it
    override fun isConnected(): Boolean = synchronized(lock) { up }
    override fun isClosed(): Boolean = synchronized(lock) { closed }
    override fun isBound(): Boolean = true
    override fun isInputShutdown(): Boolean = false
    override fun isOutputShutdown(): Boolean = false
    override fun shutdownInput() {}
    override fun shutdownOutput() {}
    // the inherited ones would create a real, never connected socket to ask
    override fun getInetAddress(): InetAddress? = null
    override fun getPort(): Int = 0
    override fun getLocalPort(): Int = -1
    override fun getSoTimeout(): Int = 0
    override fun setSoTimeout(timeout: Int) {} // no read below TLS has a limit of its own: the opener closes this socket
    override fun getSoLinger(): Int = -1
    override fun setSoLinger(on: Boolean, linger: Int) {}
    override fun getTcpNoDelay(): Boolean = true
    override fun setTcpNoDelay(on: Boolean) {}
    override fun toString(): String = "WebSocketSocket"

    internal companion object {
        /** A write waits while more than this is queued. */
        const val QUEUE_MAX = 64L * 1024
        private const val QUEUE_POLL_MS = 5L
        private const val RECEIVE_MAX = 64 * 1024
    }
}
