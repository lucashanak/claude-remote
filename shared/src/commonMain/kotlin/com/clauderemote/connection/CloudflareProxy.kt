package com.clauderemote.connection

import com.clauderemote.util.FileLogger
import com.jcraft.jsch.Proxy
import com.jcraft.jsch.SocketFactory
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.*
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * JSch Proxy that tunnels SSH traffic over a Cloudflare Tunnel WebSocket.
 *
 * Instead of opening a direct TCP connection to the SSH port, this routes
 * the SSH traffic through Cloudflare's edge network:
 *
 *   SSH client -> WebSocket (wss://) -> Cloudflare Edge -> cloudflared daemon -> SSH server
 *
 * Prerequisites on the Cloudflare side:
 * - cloudflared daemon running on the origin server
 * - Tunnel has a public hostname (e.g. ssh.example.com) with service type tcp://IP:22
 *   (NOT ssh:// which is for browser-rendered terminal only)
 *
 * @param hostname The Cloudflare tunnel hostname (e.g. "ssh.example.com")
 * @param cfAccessToken Optional Cloudflare Access JWT for Zero Trust setups
 */
class CloudflareProxy(
    private val hostname: String,
    private val cfAccessToken: String = ""
) : Proxy {

    private var client: OkHttpClient? = null
    private var webSocket: WebSocket? = null
    private var pipedInput: PipedInputStream? = null
    private var pipedOutput: PipedOutputStream? = null
    /** What JSch reads: the pipe, noting when its last byte arrived (C1, K-2: the keepalive's clock). */
    private var keepAliveInput: KeepAliveInput? = null
    /** C1 round 2: the keepalive over this tunnel (and the handshake's limit before it), see [TunnelKeepAlive]. */
    @Volatile private var keepAlive: TunnelKeepAlive? = null
    /** What the tunnel carries ([SshManager]'s write watchdog). */
    internal val pulse = LinkPulse()
    private var wsOutputStream: WebSocketOutputStream? = null

    @Volatile
    private var closed = false

    override fun connect(
        socketFactory: SocketFactory?,
        host: String,
        port: Int,
        timeout: Int
    ) {
        FileLogger.log(TAG, "Connecting to Cloudflare tunnel: wss://$hostname/")
        // DIAGNOSTIC (data-usage hunt): who opens this connection? Log the
        // app-frame call chain so we can pin the periodic fresh-connection churn.
        run {
            val frames = Throwable().stackTrace
                .filter { it.className.startsWith("com.clauderemote") }
                .take(8)
                .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}" }
            FileLogger.log(TAG, "cf-open-by: $frames")
        }

        // MUST be HTTP/1.1 — Cloudflare negotiates HTTP/2 via ALPN,
        // but WebSocket upgrade (101 Switching Protocols) only works over HTTP/1.1.
        // HTTP/2 strips Connection: Upgrade hop-by-hop headers -> PROTOCOL_ERROR
        val okClient = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            // Finite read timeout as a BACKSTOP of the WebSocket itself. The liveness
            // signals are the SSH keepalive (see [KeepAliveInput], armed after the
            // handshake) end to end, and pingInterval below for the WebSocket leg only
            // (OkHttp fails the WS if a pong is missed). On a silently half-open
            // socket — especially when Android Doze / aggressive OEM battery
            // management pauses OkHttp's ping scheduler — the ping may never fire and
            // a 0 (infinite) readTimeout left the JSch read blocked FOREVER. 60s sits
            // well above the 15s ping (a healthy-but-quiet tunnel still gets a pong
            // every 15s, which counts as a read and resets the deadline), so it never
            // kills a live link — it only releases a truly dead one.
            .readTimeout(60, TimeUnit.SECONDS)
            .connectTimeout(timeout.toLong().coerceAtLeast(10000), TimeUnit.MILLISECONDS)
            // 15s ping: on Starlink the public IP changes on satellite handovers
            // and silently kills the underlying TCP (no RST reaches us), so the
            // pong-timeout is our fastest dead-link signal — a tighter interval
            // means the auto-reconnect fires sooner after a handover drop.
            .pingInterval(15, TimeUnit.SECONDS)
            .socketFactory(NoLinger)
            .build()
        client = okClient

        // Piped streams: WebSocket onMessage -> PipedOutputStream -> PipedInputStream -> JSch reads
        // Buffer 64KB — SSH traffic can arrive in large chunks
        pipedOutput = PipedOutputStream()
        pipedInput = PipedInputStream(pipedOutput!!, 65536)
        keepAliveInput = KeepAliveInput(pipedInput!!)

        wsOutputStream = WebSocketOutputStream(pulse)
        pulse.abort = { close() }

        tunnelForTest?.let { open ->
            // the seam (tests): the WebSocket leg replaced by [open]; everything else is this proxy's own code
            val tunnel = open({ bytes -> deliver(bytes) }, { closePipes() })
            wsOutputStream?.send = { tunnel.send(it) }
            testTunnel = tunnel
            startKeepAlive(timeout)
            return
        }

        val requestBuilder = Request.Builder()
            .url("wss://$hostname/")
            .header("Connection", "Upgrade")
            .header("Upgrade", "websocket")

        // Optional CF Access token for Zero Trust
        if (cfAccessToken.isNotBlank()) {
            requestBuilder.header("cf-access-token", cfAccessToken)
        }

        val latch = java.util.concurrent.CountDownLatch(1)
        var connectError: String? = null // guarded by latch happens-before

        val ws = okClient.newWebSocket(requestBuilder.build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                FileLogger.log(TAG, "WebSocket connected to $hostname")
                latch.countDown()
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = deliver(bytes.toByteArray())

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (closed) FileLogger.log(TAG, "WebSocket ended: ${t.message}") else FileLogger.error(TAG, "WebSocket failure: ${t.message}", t)
                connectError = t.message ?: "WebSocket connection failed"
                latch.countDown()
                closePipes()
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                FileLogger.log(TAG, "WebSocket closing: $code $reason")
                closePipes()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                FileLogger.log(TAG, "WebSocket closed: $code $reason")
                closePipes()
            }
        })

        webSocket = ws
        wsOutputStream?.send = { ws.send(it.toByteString()) }

        // Wait for connection
        val connected = latch.await(timeout.toLong().coerceAtLeast(10000), TimeUnit.MILLISECONDS)
        if (!connected || connectError != null) {
            close()
            throw IOException("Cloudflare tunnel connection failed: ${connectError ?: "timeout"}")
        }
        startKeepAlive(timeout)
    }

    /** Bytes from the tunnel into the pipe JSch reads. */
    private fun deliver(bytes: ByteArray) {
        if (closed) return
        try {
            pipedOutput?.write(bytes)
            pipedOutput?.flush()
            keepAliveInput?.dataArrived()
            pulse.inbound()
        } catch (e: IOException) {
            if (!closed) FileLogger.error(TAG, "Pipe write failed", e)
        }
    }

    /**
     * The SSH handshake that JSch now runs over the tunnel has no read timeout of its own (no socket), so it gets
     * [connectTimeout] (at least 10 s, like the WebSocket's own connect); [armKeepAlive] then switches to the keepalive.
     */
    private fun startKeepAlive(connectTimeout: Int) {
        val input = keepAliveInput ?: return
        keepAlive = TunnelKeepAlive(input, connectTimeout.toLong().coerceAtLeast(10_000)) { why ->
            FileLogger.log(TAG, "Cloudflare tunnel to $hostname: $why — closing it")
            close()
        }.also { it.start() }
    }

    override fun getInputStream(): InputStream = keepAliveInput
        ?: throw IOException("Not connected")

    override fun getOutputStream(): OutputStream = wsOutputStream
        ?: throw IOException("Not connected")

    override fun getSocket(): Socket? = null // No raw socket — traffic goes over WebSocket

    /**
     * Call right after `session.connect` (C1, K-2): from now on [TunnelKeepAlive] keeps the session alive the way JSch
     * does on a socket — a keepalive after each interval without incoming data, the transport closed after
     * `interval x (serverAliveCountMax + 1)` without any. JSch itself never sends one over this proxy (it does so only when a
     * socket read times out, and there is no socket). Before this call the handshake's limit applies. The session is also
     * marked as one that rides Cloudflare ([ChannelOpen.markCloudflare]).
     */
    fun armKeepAlive(session: com.jcraft.jsch.Session) {
        keepAlive?.arm(session)
        ChannelOpen.markCloudflare(session)
        // B2a E1d: queuedBytes(session). Weakly both ways (dodatek B2a-2 P1, RK-1): the proxy holds the session through its
        // keepalive, so a strong value would keep its own key — every Cloudflare transport ever made — alive for good
        armed = java.lang.ref.WeakReference(session)
        synchronized(bySession) { bySession[session] = java.lang.ref.WeakReference(this) }
    }

    /** The session [armKeepAlive] registered this proxy under (weakly), so [close] can take the entry out. */
    @Volatile private var armed: java.lang.ref.WeakReference<com.jcraft.jsch.Session>? = null

    /**
     * Bytes OkHttp still holds for the WebSocket of this tunnel (not yet handed to its socket); null once the proxy is
     * closed or before the WebSocket is up. Read-only (B2a E1d): never a wait in [WebSocketOutputStream] (KHC-04 — the
     * one keepalive thread of every tunnel writes through it under the session lock).
     */
    fun queuedBytes(): Long? {
        if (closed) return null
        testTunnel?.let { return it.queued() }
        return webSocket?.queueSize()
    }

    override fun close() {
        if (closed) return
        closed = true
        armed?.get()?.let { s -> synchronized(bySession) { if (bySession[s]?.get() === this) bySession.remove(s) } }
        FileLogger.log(TAG, "Closing Cloudflare proxy")
        keepAlive?.stop()
        try { testTunnel?.close() } catch (_: Exception) {}
        closePipes()
        // never close(): it would still send what is queued, input typed into a connection that is gone
        try { webSocket?.cancel() } catch (_: Exception) {}
        try { client?.dispatcher?.executorService?.shutdown() } catch (_: Exception) {}
        webSocket = null
        client = null
    }

    /** Plain sockets that drop what was not sent when they are closed (see [TransportWriteGuard]). */
    private object NoLinger : javax.net.SocketFactory() {
        override fun createSocket() = Socket().apply { setSoLinger(true, 0) }
        override fun createSocket(host: String, port: Int) = createSocket().apply { connect(java.net.InetSocketAddress(host, port)) }
        override fun createSocket(host: String, port: Int, localHost: java.net.InetAddress, localPort: Int) =
            createSocket().apply { bind(java.net.InetSocketAddress(localHost, localPort)); connect(java.net.InetSocketAddress(host, port)) }
        override fun createSocket(host: java.net.InetAddress, port: Int) = createSocket().apply { connect(java.net.InetSocketAddress(host, port)) }
        override fun createSocket(host: java.net.InetAddress, port: Int, localHost: java.net.InetAddress, localPort: Int) =
            createSocket().apply { bind(java.net.InetSocketAddress(localHost, localPort)); connect(java.net.InetSocketAddress(host, port)) }
    }

    private fun closePipes() {
        try { pipedOutput?.close() } catch (_: Exception) {}
        try { pipedInput?.close() } catch (_: Exception) {}
    }

    /**
     * OutputStream that sends every write() as a binary WebSocket frame.
     */
    private class WebSocketOutputStream(private val pulse: LinkPulse) : OutputStream() {
        /** Sends one binary frame; false = queue full or closed. */
        @Volatile
        var send: ((ByteArray) -> Boolean)? = null

        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            val ws = send ?: throw IOException("WebSocket not connected")
            val data = if (off == 0 && len == b.size) b else b.copyOfRange(off, off + len)
            if (!ws(data)) {
                throw IOException("WebSocket send failed (queue full or closed)")
            }
            pulse.wrote(len)
        }

        override fun flush() {
            // WebSocket sends are immediate, no buffering needed
        }

        override fun close() {
            send = null
        }
    }

    /** The seam's tunnel of this proxy (tests only). */
    @Volatile private var testTunnel: TestTunnel? = null

    /** The WebSocket leg as the seam sees it (tests). */
    internal interface TestTunnel {
        fun send(bytes: ByteArray): Boolean
        fun close()

        /** Bytes still queued on the test tunnel's sending side ([queuedBytes]); 0 = no queue of its own. */
        fun queued(): Long = 0
    }

    companion object {
        private const val TAG = "CloudflareProxy"

        /**
         * A seam for tests (C1 round 2, R1/R2/R4): replaces the OkHttp WebSocket with a tunnel the test opens — it gets
         * the bytes for JSch and a callback for its end, returns how to send and close. Null in production.
         */
        @Volatile internal var tunnelForTest: ((onBytes: (ByteArray) -> Unit, onEnd: () -> Unit) -> TestTunnel)? = null

        /**
         * B2a E1d: the proxy of each Cloudflare transport by its session (filled by [armKeepAlive], emptied by [close]). Weak
         * keys AND weak values (P1): the value reaches its key (proxy → keepalive → session), a strong one never let go.
         */
        private val bySession = java.util.WeakHashMap<com.jcraft.jsch.Session, java.lang.ref.WeakReference<CloudflareProxy>>()

        /** Entries of the session map now (tests: a closed or dropped proxy leaves none). */
        internal fun registeredSessions(): Int = synchronized(bySession) { bySession.size }

        /**
         * B2a E1d: bytes the Cloudflare WebSocket of [session]'s transport still queues; null = not a Cloudflare transport
         * (or not armed, or closed). The CRP liveness counts no silence while this is above 64 KiB.
         */
        fun queuedBytes(session: com.jcraft.jsch.Session): Long? =
            synchronized(bySession) { bySession[session]?.get() }?.queuedBytes()
    }
}

/**
 * The stream JSch reads a tunnel from (C1): [pipe] as it is, plus the time its last byte arrived ([lastByteNanos], set by
 * the feed through [dataArrived]) — the clock of [TunnelKeepAlive]. It never throws into JSch's read: a timeout thrown in
 * the middle of an SSH packet made JSch drop the bytes it had read and lose the stream (review C1-1, adv 5).
 */
internal class KeepAliveInput(private val pipe: PipedInputStream) : InputStream() {
    @Volatile var lastByteNanos: Long = System.nanoTime()
        private set

    /** Bytes were written into [pipe]. */
    fun dataArrived() { lastByteNanos = System.nanoTime() }

    /** The keepalive starts counting now (it was armed). */
    fun touch() { lastByteNanos = System.nanoTime() }

    override fun read(): Int = pipe.read()

    override fun read(b: ByteArray, off: Int, len: Int): Int = pipe.read(b, off, len)

    override fun available(): Int = pipe.available()

    override fun close() = pipe.close()
}

/**
 * The keepalive of a Cloudflare tunnel (C1 round 2). JSch sends its keepalive only when a socket read times out, and a
 * proxy has no socket; so a timer does it with JSch's public `sendKeepAliveMsg`, on JSch's own rules:
 *  - armed ([arm], after the handshake): every interval (`serverAliveInterval`, read on every tick, so the background
 *    interval applies at once) without an incoming byte one keepalive; the tunnel is dead ([onDead]) once
 *    `serverAliveCountMax` keepalives SENT since the last byte stayed unanswered for one more interval — JSch's own
 *    rule on a socket, ~30 s (10 s x 3) without any byte at the foreground interval;
 *  - before that (the handshake): no byte for [handshakeMs] = dead.
 * Bytes are bytes: a reply to the keepalive, a WebSocket frame of any channel. Kolo 3 (adv N1): death counts keepalives
 * that were sent, never the idle time against the CURRENT interval — the return from the background shortens the
 * interval 60 s -> 10 s, and an idle healthy tunnel (31-59 s without a byte, its next keepalive not yet due) was closed
 * at once without a single keepalive. The same holds after a process freeze (the clock ran, no tick did): the first
 * tick after it sends a keepalive instead of declaring the tunnel dead.
 *
 * Battery (2026-12-05): the check no longer runs every 250 ms for the tunnel's whole life (4 wake-ups a second per
 * tunnel, also in the background where a keepalive is due once a minute). Before the arm it does (the handshake's
 * limit); after it, each tick schedules the next one for the earliest moment [tick] can act ([nextDelayMs]: the
 * interval after the later of the last byte and the last keepalive), so a tunnel wakes about once per interval. A
 * byte that arrives meanwhile only makes that tick find nothing to do. A changed interval is looked at at once:
 * [rescheduleAll] (called by `ConnectionRegistry.setKeepAliveIntervalAll`, i.e. the foreground/background switch).
 */
internal class TunnelKeepAlive(
    private val input: KeepAliveInput,
    private val handshakeMs: Long,
    private val onDead: (String) -> Unit,
) {
    @Volatile private var session: com.jcraft.jsch.Session? = null
    @Volatile private var lastSentNanos = 0L
    /** Keepalives sent since the byte at [countedFrom] (the input's last byte when counting started): kolo 3, adv N1. */
    @Volatile internal var sentSinceByte = 0
        private set
    @Volatile private var countedFrom = 0L
    @Volatile private var task: java.util.concurrent.ScheduledFuture<*>? = null
    @Volatile private var over = false

    /** Ticks run so far (test seam: the cadence). */
    internal val ticks = java.util.concurrent.atomic.AtomicInteger()

    fun start() {
        input.touch()
        LIVE.add(this)
        schedule(TICK_MS)
    }

    /** The next tick in [ms], replacing a scheduled one; nothing once stopped. */
    private fun schedule(ms: Long) = synchronized(this) {
        if (over) return@synchronized
        task?.cancel(false)
        task = TICKER.schedule({ runTick() }, ms, TimeUnit.MILLISECONDS)
    }

    private fun runTick() {
        ticks.incrementAndGet()
        tick()
        if (!over) schedule(nextDelayMs())
    }

    /**
     * How long until [tick] can act: during the handshake [TICK_MS]; once armed, until the interval has passed since
     * the later of the last byte and the last keepalive (both must be an interval old for a keepalive or a death),
     * at least [TICK_MS] and at most one interval.
     */
    internal fun nextDelayMs(now: Long = System.nanoTime()): Long {
        val s = session ?: return TICK_MS
        val interval = try { s.serverAliveInterval } catch (_: Exception) { 0 }.toLong()
        if (interval <= 0) return IDLE_CHECK_MS
        val from = maxOf(input.lastByteNanos, lastSentNanos)
        return (from + interval * 1_000_000 - now + 999_999).div(1_000_000).coerceIn(TICK_MS, maxOf(interval, TICK_MS))
    }

    fun arm(s: com.jcraft.jsch.Session) {
        input.touch()
        session = s
    }

    fun stop() {
        synchronized(this) {
            over = true
            task?.cancel(false)
        }
        LIVE.remove(this)
    }

    internal fun tick(now: Long = System.nanoTime()) {
        if (over) return
        val idleMs = (now - input.lastByteNanos) / 1_000_000
        val s = session
        if (s == null) {
            if (idleMs >= handshakeMs) dead("no data within the handshake's ${handshakeMs}ms")
            return
        }
        val interval = try { s.serverAliveInterval } catch (_: Exception) { 0 }
        if (interval <= 0) return
        val count = try { s.serverAliveCountMax } catch (_: Exception) { 1 }.coerceAtLeast(0)
        val last = input.lastByteNanos
        if (last != countedFrom) { countedFrom = last; sentSinceByte = 0 }   // a byte (or the arm) since: count anew
        if (idleMs >= interval && (now - lastSentNanos) / 1_000_000 >= interval) {
            // kolo 3 (adv N1): dead only after `count` keepalives sent without an answer and one more interval
            if (sentSinceByte >= count.coerceAtLeast(1)) {
                dead("no data for ${idleMs}ms, $sentSinceByte keepalive(s) unanswered (keepalive ${interval}ms x ${count + 1})")
                return
            }
            lastSentNanos = now
            sentSinceByte++
            try { s.sendKeepAliveMsg() } catch (_: Exception) { /* the transport is going down: its read loop says why */ }
        }
    }

    private fun dead(why: String) {
        stop()
        onDead(why)
    }

    companion object {
        private const val TICK_MS = 250L
        /** Armed without a keepalive interval (0 = off): look again this often in case one is set. */
        private const val IDLE_CHECK_MS = 10_000L
        private val LIVE: MutableSet<TunnelKeepAlive> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /** The keepalive interval changed (foreground/background): every tunnel looks at it now, not at its next tick. */
        fun rescheduleAll() { LIVE.forEach { it.schedule(0) } }

        private val TICKER = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "cf-keepalive").apply { isDaemon = true }
        }
    }
}
