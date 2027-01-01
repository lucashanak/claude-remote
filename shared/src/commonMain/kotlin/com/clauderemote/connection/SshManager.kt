package com.clauderemote.connection

import com.clauderemote.model.AuthMethod
import com.clauderemote.model.SshServer
import com.clauderemote.storage.ServerStorage
import com.clauderemote.util.FileLogger
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.OutputStream

/** stdin → [remotePath] in [remoteDir]. The only place an upload's path is quoted: callers keep and return it plain. */
internal fun uploadCommand(remoteDir: String, remotePath: String): String {
    fun sq(s: String) = "'" + s.replace("'", "'\\''") + "'"
    return "mkdir -p ${sq(remoteDir)} && cat > ${sq(remotePath)}"
}

class SshManager(
    private val serverStorage: ServerStorage,
    private val connectTimeout: Int = 15000,
    /**
     * When set, [connect] LEASES a shared transport from this pool instead of
     * opening its own TCP/WebSocket + KEX + auth — this manager then owns only
     * its shell channel on the shared jsch Session. [disconnect] releases the
     * lease (never disconnects the shared session; sibling tabs ride it).
     * Null ⇒ legacy standalone transport (cleanup connections, tests).
     */
    private val transportPool: ServerTransportPool? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val writeTimeoutMs: Long = WRITE_TIMEOUT,
    private val maxQueuedBytes: Long = MAX_QUEUED_BYTES,
    private val landMs: Long = LAND_MS,
    private val probeWaitMs: Long = SILENCE_CAP_MS,
    private val pieceCapMs: Long = PIECE_CAP_MS,
    private val nanos: () -> Long = System::nanoTime,
) {
    private var session: Session? = null
    private var channel: ChannelShell? = null
    /** The input queue of the current connection; null while there is none. */
    @Volatile private var input: InputQueue? = null
    private var readJob: Job? = null
    private var ioScope = CoroutineScope(ioDispatcher + SupervisorJob())
    private var onConnectionLost: (() -> Unit)? = null
    /** One per connection, like [ended]: a write stuck in the last one must not hold up this one. */
    @Volatile private var writeMutex = Mutex()
    /** What the pool knows this manager's lease by; a new one after every [disconnect], which may end in the background. */
    @Volatile private var lessee = Any()
    /** True while [session] is a pool lease rather than our own transport. */
    @Volatile private var leased = false
    /** What this shell types into ([connect]); a rename changes it. */
    @Volatile internal var into: ServerTransportPool.Target? = null

    /** Set once per connection: by [disconnect], or by whoever reports the loss first ([reportLost]). */
    @Volatile private var ended = java.util.concurrent.atomic.AtomicBoolean(false)
    private val disconnected: Boolean get() = ended.get()

    /** Reports the loss of this connection, once, whoever notices it (reader, writer, a full queue). */
    private inline fun reportLost(ended: java.util.concurrent.atomic.AtomicBoolean, report: () -> Unit) {
        if (ended.compareAndSet(false, true)) report()
    }

    /** Keepalive (ms) for a transport this manager opens itself; [setKeepAliveInterval] updates it. */
    @Volatile private var keepAliveMs = 10_000

    val isConnected: Boolean get() = !disconnected && session?.isConnected == true && channel?.isConnected == true

    /**
     * Connect to server and open a shell channel.
     * onConnectionLost is called when connection drops (for reconnect by orchestrator).
     */
    suspend fun connect(
        server: SshServer,
        onOutput: (String) -> Unit,
        onConnectionLost: () -> Unit,
        initialCols: Int = 80,
        initialRows: Int = 24,
        /** Made in the caller's frame, so the channel log names who connects (a launch, a reconnect, an ET carrier). */
        use: ChannelUse = ChannelUse("shell"),
        /** The tab and tmux session this shell will type into; null = nothing is typed into it (an ET carrier). */
        into: ServerTransportPool.Target? = null,
    ): Session = withContext(Dispatchers.IO) {
        val ended = newConnection()
        this@SshManager.into = into
        val mine = lessee
        this@SshManager.onConnectionLost = onConnectionLost
        ioScope = CoroutineScope(ioDispatcher + SupervisorJob())
        closeInput()
        pendingPty.set(null)   // C5: a send the previous scope's cancel dropped
        FileLogger.log(TAG, "Connecting to ${server.host}:${server.port} as ${server.username}")

        // Note: xterm reset sequences removed — they caused DA response
        // (0;276;0c) to leak into SSH shell as text input

        // Pool v2 (comm_pool ON for this server): the exec transport carries the L/R port
        // forwards and a refused shell channel (MaxSessions) spills to another transport.
        val poolV2 = transportPool != null && com.clauderemote.session.service.CommFlags.effectiveFor(server.id).pool
        var spillLeft = if (poolV2) 1 else 0
        var sess: Session
        lateinit var ch: ChannelShell
        lateinit var inputStream: java.io.InputStream
        lateinit var shellInput: OutputStream
        while (true) {
            sess = try {
                if (transportPool != null) {
                    // Shared transport: one handshake serves up to `shellCap` tabs.
                    leased = true
                    transportPool.lease(server, connectTimeout, mine)
                } else {
                    openStandaloneTransport(server)
                }
            } catch (e: HostKeyMismatchException) {
                // Said in the terminal: a reconnect only logs its failures.
                if (!e.repeat) onOutput("\r\n\u001B[31m${e.message}\u001B[0m\r\n")
                throw e
            }
            // closed meanwhile: disconnect() came before there was a lease to give back
            if (ended.get()) { giveUp(sess, mine); throw java.io.IOException("closed while connecting") }
            session = sess
            FileLogger.log(TAG, "SSH session ready (leased=$leased)")

            // Port forwarding. On a pool-v2 server the exec transport owns the forwards
            // (registered once there, re-registered after each reconnect), so a shell
            // session must not bind the same ports again.
            if (transportPool?.execForwardsOwned(server.id) != true) {
                for (pf in server.portForwards) {
                    try {
                        when (pf.type) {
                            "L" -> {
                                sess.setPortForwardingL(pf.localPort, pf.remoteHost, pf.remotePort)
                                onOutput("\u001B[33mPort forward: L${pf.localPort} -> ${pf.remoteHost}:${pf.remotePort}\u001B[0m\r\n")
                            }
                            "R" -> {
                                sess.setPortForwardingR(pf.remotePort, pf.remoteHost, pf.localPort)
                                onOutput("\u001B[33mPort forward: R${pf.remotePort} -> ${pf.remoteHost}:${pf.localPort}\u001B[0m\r\n")
                            }
                        }
                    } catch (e: Exception) {
                        // On a shared (leased) transport the first tab already
                        // registered the forward — the rebind failure is expected
                        // noise for every later tab, not an error worth printing.
                        if (leased) FileLogger.log(TAG, "Port forward on shared transport: ${e.message}")
                        else onOutput("\u001B[31mPort forward failed: ${e.message}\u001B[0m\r\n")
                    }
                }
            }

            // Streams MUST be obtained before connect() (jsch wires the pipe into
            // the channel's IO at that point; data arriving pre-getInputStream is
            // lost). The whole open sequence releases the pool lease on failure —
            // otherwise a dead manager holds a shell slot until the next
            // reconnect attempt/teardown gets around to disconnect().
            var opened: ChannelShell? = null
            try {
                val c = com.jcraft.jsch.WatchedShell.open(sess)
                opened = c
                c.setPtyType("xterm-256color")
                // Open the pty at the real terminal size. Without this jsch defaults
                // to 80x24, which leaves tmux panes not filling the window for any
                // session that (re)connected while backgrounded (its onResize never
                // fired, so no post-attach resize corrected it).
                c.setPtySize(initialCols, initialRows, initialCols * 8, initialRows * 16)
                inputStream = c.inputStream
                shellInput = c.outputStream
                ChannelMeter.connect(c, connectTimeout, use)
                // Before any input is taken; until then the tab is not ACTIVE and refuses it. Beside the handshake, not before it.
                if (into != null) transportPool?.awaitOldInput(into)
                if (ended.get()) throw java.io.IOException("closed while connecting")
                ch = c
                break
            } catch (e: Exception) {
                val wasLeased = leased
                // Spill: the server refused the channel because this transport is at its
                // MaxSessions. Mark it full BEFORE giving the lease back (else another tab could be
                // handed the same full transport in between), then lease again once.
                if (opened?.isConnected == true) CoroutineScope(ioDispatcher).launch { runCatching { opened.disconnect() } }   // nobody will use it
                val spill = wasLeased && spillLeft > 0 && isChannelRefused(e, opened)
                if (spill) transportPool?.reportFull(sess)
                if (transportPool != null || ended.get()) giveUp(sess, mine)
                if (spill && !ended.get()) {
                    spillLeft--
                    FileLogger.log(TAG, "Shell open refused (${e.message}, exitStatus=${opened?.exitStatus}) — spilling to another transport")
                    continue
                }
                throw e
            }
        }
        channel = ch
        if (ended.get()) {   // closed just now: whether it saw the channel or not, nothing of it stays
            CoroutineScope(ioDispatcher).launch { runCatching { ch.disconnect() } }
            if (channel === ch) channel = null
            giveUp(sess, mine)
            throw java.io.IOException("closed while connecting")
        }
        val queue = openInput(shellInput)
        // Keep the resize no-op check consistent with the pty size we opened at.
        lastCols = initialCols; lastRows = initialRows
        FileLogger.log(TAG, "Shell channel opened")

        // Read loop — delivers SSH data immediately to onOutput. On [LongReads], never Dispatchers.IO: one blocked
        // thread per tab for the channel's life would exhaust IO's 64 and starve the attach step (see LongReads).
        readJob = ioScope.launch(LongReads) {
            // Why the loop ended (dávka B, F4 — log only): the channel's own end, refined below by the transport's.
            var endedBy = "channel closed"
            try {
                val buf = ByteArray(16384)
                val decoder = Utf8Chunks(buf.size)
                while (isActive && ch.isConnected) {
                    val n = inputStream.read(buf)
                    if (n < 0) { endedBy = "EOF"; break }
                    if (n == 0) { delay(10); if (ch.isClosed) break; continue }
                    val text = decoder.decode(buf, n)
                    // a closed connection is read on (or it would stall its siblings), but shows and answers nothing
                    if (text.isNotEmpty() && !ended.get()) onOutput(text)
                }
            } catch (e: Exception) {
                endedBy = "${e.javaClass.simpleName}: ${e.message}"
            } finally {
                queue.items.cancel()   // nothing typed into this shell goes anywhere else
                reportLost(ended) {
                    FileLogger.log(TAG, "Connection lost " + lostCause(sess, ch, endedBy))
                    onConnectionLost()
                }
            }
        }

        sess
    }

    /**
     * A connect that failed keeps nothing: the lease [mine] (given back also for a cancelled caller, and when [disconnect] was there
     * before it), or the transport of our own. A newer connect of this manager has a lessee of its own and is left alone.
     */
    private suspend fun giveUp(sess: Session, mine: Any) = withContext(NonCancellable) {
        if (transportPool != null) {
            transportPool.release(mine)
            if (lessee === mine) { leased = false; session = null }
        } else {
            LinkPulse.of(sess)?.abort?.invoke()
            runCatching { sess.disconnect() }
            if (session === sess) session = null
        }
    }

    /** Our own TCP/WebSocket transport (no pool): KEX + auth for this manager alone. */
    private suspend fun openStandaloneTransport(server: SshServer): Session {
        val jsch = JSch()
        if (server.authMethod == AuthMethod.KEY && server.privateKey != null) {
            jsch.addIdentity("key", server.privateKey.toByteArray(), null, null)
        }
        val own = jsch.getSession(server.username, server.host, server.port)
        if (server.authMethod == AuthMethod.PASSWORD && server.password != null) {
            own.setPassword(server.password)
        }
        // Compression — same rationale as ServerTransportPool.connectTransport.
        own.setConfig("compression.s2c", "zlib@openssh.com,zlib,none")
        own.setConfig("compression.c2s", "zlib@openssh.com,zlib,none")
        // Keepalive via the EXPLICIT API, not setConfig: JSch's interval is in
        // MILLISECONDS and the setConfig string key isn't reliably applied —
        // the old setConfig("ServerAliveInterval","30") was either ignored or
        // meant a 30ms interval. 10s × 2 misses ⇒ a silently-dead link (NAT
        // timeout, radio handoff on a flaky roaming network) is detected in
        // ~20s instead of never/90s, which is what re-arms auto-reconnect.
        // [keepAliveMs] is 10 s until [setKeepAliveInterval] changes it.
        // C1: the read timeout before the interval (which sets it to itself): see ServerTransportPool.connectTransport
        own.timeout = connectTimeout
        own.setServerAliveInterval(keepAliveMs)
        own.setServerAliveCountMax(2)
        own.userInfo = TofuUserInfo(server.host, serverStorage)

        // Cloudflare Tunnel: route SSH over WebSocket instead of direct TCP
        val cf = if (server.useCloudflareProxy) {
            FileLogger.log(TAG, "Using Cloudflare tunnel proxy for ${server.host}")
            CloudflareProxy(server.host, server.cloudflareToken).also { own.setProxy(it) }
        } else null
        TransportWriteGuard.forServer(server.useCloudflareProxy, connectTimeout)?.let { own.setSocketFactory(it); LinkPulse.register(own, it.pulse) }   // C5
        cf?.let { LinkPulse.register(own, it.pulse) }
        own.connectVerified(server.id, server.name, connectTimeout, serverStorage.hostKeys)
        cf?.armKeepAlive(own)
        return own
    }

    /**
     * `cause=…` of the "Connection lost" line: `local: <why>` when WE closed the shared transport (network teardown, …),
     * `transport: <jsch's reason>` when the transport ended under us, else the channel's own end (`EOF`, an exception
     * `<Class>: <message>`, `channel closed`) with whether the transport is still up and the channel's exit status.
     */
    private fun lostCause(sess: Session, ch: ChannelShell, channelEnd: String): String {
        val transportEnd = TransportEnd.of(sess)?.cause
        return when {
            transportEnd == null -> "cause=$channelEnd transport=${if (sess.isConnected) "up" else "down"} exitStatus=${ch.exitStatus}"
            transportEnd.startsWith("local") -> "cause=$transportEnd"
            else -> "cause=transport: $transportEnd (channel: $channelEnd)"
        }
    }

    /** `channel is not opened.` with an exit status of 1 or 2 is jsch's report of a channel the server refused (MaxSessions). */
    private fun isChannelRefused(e: Exception, ch: com.jcraft.jsch.Channel?): Boolean =
        e is com.jcraft.jsch.JSchException && e.message?.contains("channel is not opened") == true &&
            (ch?.exitStatus ?: -1) in 1..2

    /**
     * The input of one connection, written by one coroutine in the order of the [sendInput] / [sendBytes] calls (a
     * coroutine per send, behind a mutex, let an Enter overtake the end of its message). It dies with the connection:
     * what is still queued is dropped and never goes into another one (CLAUDE.md "Input delivery").
     */
    private class InputQueue(
        val out: OutputStream, val ended: java.util.concurrent.atomic.AtomicBoolean, val writes: Mutex,
        val session: Session?, val pooled: Boolean,
    ) {
        class Item(val data: ByteArray, val hover: Boolean)

        val items = Channel<Item>(Channel.UNLIMITED)
        /** The last probe of a stuck piece, see [watch]. */
        @Volatile var probe: Deferred<Boolean>? = null
        /** Charged for what is queued or in flight, see [charge]. */
        val bytes = java.util.concurrent.atomic.AtomicLong()
        /** The part of [bytes] that is [sendHover]'s. */
        var hovering = 0L

        /** Bytes of input taken so far (no [sendReply] or [sendHover]), and how many of them [inputLanded] knows to be in the shell. Together with [bytes] under this queue's lock. */
        var taken = 0L
        var landed = 0L
        var asking = false
        /** [inputLanded] was asked when the server could not be yet: a write or the question before it was still on its way. */
        var askAgain = false
    }

    private fun openInput(out: OutputStream): InputQueue {
        closeInput()
        val queue = InputQueue(out, ended, writeMutex, session, leased)
        input = queue
        ioScope.launch { drain(queue) }
        return queue
    }

    /** What belongs to one connection starts anew; the last one's writer and reader keep theirs. */
    private fun newConnection(): java.util.concurrent.atomic.AtomicBoolean {
        writeMutex = Mutex()
        return java.util.concurrent.atomic.AtomicBoolean(false).also { ended = it }
    }

    private fun closeInput() {
        input?.items?.cancel()
        input = null
    }

    /** Test seam: a connection whose shell input is [out], without a transport. */
    internal fun openInputForTest(out: OutputStream) {
        newConnection()
        ioScope = CoroutineScope(ioDispatcher + SupervisorJob())   // as [connect]
        openInput(out)
    }

    /** Test seam: what [connect] would report a lost connection to. */
    internal fun onLostForTest(block: () -> Unit) { onConnectionLost = block }

    /** False: not taken (no connection, or this input overflowed the queue). Never blocks and never writes: safe on any thread, Android's main thread included. */
    fun sendInput(data: String): Boolean = enqueue(data.toByteArray(Charsets.UTF_8))

    fun sendBytes(data: ByteArray): Boolean = enqueue(data.copyOf())

    /**
     * An answer of the emulator, in order with the input. It is written like any input before [endInput], but [inputLanded] does not
     * wait for it: only this shell's own tmux client asks (tmux answers the panes itself), and that goes with the shell. A client that
     * asks again and again would never let the shell close.
     */
    fun sendReply(data: ByteArray): Boolean = enqueue(data.copyOf(), counts = false)

    /**
     * The mouse moved with no button down. In order with the input, but [inputLanded] knows nothing of it: a pointer over the terminal would
     * keep the shell for good. Only [endInput] waits until it is written, so that the shell does not close in the middle of one.
     */
    fun sendHover(data: String): Boolean = enqueue(data.toByteArray(Charsets.UTF_8), counts = false, hover = true)

    /**
     * All input it took is in the shell. Written is not enough: a shell closed right after the last write loses what sshd and
     * its pty still hold (100 kB closed within 50 ms lost its end, the Enter too). So once all is written the server is
     * asked on the same transport, where its answer comes behind the input. sshd then still has to pass it to the pty
     * (measured 2 MB in 0.9-1.8 s, 4 s on a loaded box), so it counts as landed [landMs] and a time by its size later.
     * Input taken meanwhile starts that anew. False also starts the asking (at the latest when what is being written is out): one call is enough
     * for a later one to know. No answer = never true. Never blocks.
     */
    fun inputLanded(): Boolean {
        val queue = input ?: return true
        synchronized(queue) {
            if (queue.bytes.get() > queue.hovering) { queue.askAgain = true; return false }
            if (queue.landed == queue.taken) return true
            if (queue.asking) { queue.askAgain = true; return false }
            queue.asking = true
            val upTo = queue.taken
            val pause = landMs + (upTo - queue.landed) / LAND_BYTES_PER_MS
            ioScope.launch {
                try {
                    if (withTimeoutOrNull(LAND_ASK_MS) { probe(LAND_ASK_MS, session)?.await() } == true) {
                        delay(pause)
                        synchronized(queue) { queue.landed = upTo }
                    }
                } finally {
                    synchronized(queue) { queue.asking = false }
                    askAgain(queue)
                }
            }
        }
        return false
    }

    /** What [endInput] waits for: `input`, or only a `reply` of the emulator or a move of the `mouse` that is being written; null = nothing. Asks nobody. */
    fun inputWaits(): String? {
        val queue = input ?: return null
        return synchronized(queue) { when { queue.landed != queue.taken -> "input"; queue.bytes.get() > queue.hovering -> "reply"; queue.hovering > 0 -> "mouse"; else -> null } }
    }

    private fun askAgain(queue: InputQueue) = synchronized(queue) {
        if (queue === input && queue.askAgain) { queue.askAgain = false; inputLanded() }
    }

    /** Takes no input any more, in one step with the check that all it took has landed ([inputLanded]). False = some has not, and nothing changes. */
    fun endInput(): Boolean {
        val queue = input ?: return true
        synchronized(queue) { return inputLanded() && queue.bytes.compareAndSet(0, INPUT_ENDED) }
    }

    /** One send counts for at most half the limit: a huge paste (and the Enter behind it) is no overflow by itself. */
    private fun charge(data: ByteArray): Long = minOf(data.size.toLong(), maxQueuedBytes / 2)

    private fun enqueue(data: ByteArray, counts: Boolean = true, hover: Boolean = false): Boolean {
        val queue = input ?: return false
        if (disconnected) return false
        val queued = synchronized(queue) {
            if (queue.bytes.get() < 0) return false   // [endInput]
            if (counts) queue.taken += data.size
            if (hover) queue.hovering += charge(data)
            queue.bytes.addAndGet(charge(data))
        }
        if (queued > maxQueuedBytes) {
            // Dropping only this one would let a later Enter submit a message with a hole in it: the whole connection
            // goes, with everything queued. Not reported to the pool: a slow link is no dead transport.
            queue.items.cancel()
            reportLost(queue.ended) {
                FileLogger.log(TAG, "SSH input queue over $maxQueuedBytes bytes — dropping the connection")
                endLostShell()
                ioScope.launch { onConnectionLost?.invoke() }
            }
            return false
        }
        return queue.items.trySend(InputQueue.Item(data, hover)).isSuccess
    }

    private suspend fun drain(queue: InputQueue) = coroutineScope {
        for (item in queue.items) {
            if (queue !== input || queue.ended.get()) break
            val data = item.data
            // Beside the write, not around it: a blocked write cannot be cancelled, and no later write comes to notice it.
            var watchdog = watch(queue)
            try {
                // the input stays whole (one hold of the mutex), but every piece has its own time: slow is not stuck
                queue.writes.withLock {
                    var off = 0
                    do {
                        val n = minOf(WRITE_CHUNK, data.size - off)
                        queue.out.write(data, off, n)
                        queue.out.flush()
                        off += n
                        watchdog.cancel()
                        watchdog = watch(queue)
                    } while (off < data.size && !queue.ended.get())
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                // a stall already reported ends its write here through the closed channel: no second probe
                if (queue === input && !disconnected) {
                    val answer = probe(PROBE_MS, queue.session?.takeIf { queue.pooled })
                    writeFailed(queue, e, transportDead = answer != null && withTimeoutOrNull(PROBE_MS) { answer.await() } != true)
                }
            } finally {
                watchdog.cancel()
            }
            synchronized(queue) {
                queue.bytes.addAndGet(-charge(data))
                if (item.hover) queue.hovering -= charge(data)
            }
            askAgain(queue)
        }
    }

    /**
     * Watches one piece. A piece not written within [writeTimeoutMs] may wait behind the input's own bytes on a slow
     * link, behind a program that does not read, or on a dead transport. The server is asked (the probe goes out behind
     * what was written), one probe at a time, again while none is answered:
     *  - answered: what was ahead has arrived. A piece that still does not move [writeTimeoutMs] later waits for the
     *    program, and only this channel goes;
     *  - silence of [silenceBudgetMs], which any incoming byte starts anew: the transport is dead;
     *  - heard but never answered for [pieceCapMs] (a neighbour keeps printing): only this channel goes.
     * Time the process was frozen (a jump between two looks) counts for none of these.
     */
    private fun CoroutineScope.watch(queue: InputQueue): Job = launch {
        val s = queue.session
        val pulse = s?.let(LinkPulse::of)
        val pollMs = minOf(WATCH_POLL_MS, writeTimeoutMs / 10).coerceAtLeast(1)
        val probeAfterMs = writeTimeoutMs - minOf(PROBE_MS, writeTimeoutMs / 2)
        var last = nanos()
        var heardFloor = last
        var awakeNanos = 0L
        var answer: Deferred<Boolean>? = null
        var askedAt = 0L
        var answeredAt = -1L
        while (true) {
            delay(pollMs)
            val now = nanos()
            val step = now - last
            last = now
            if (step > (pollMs + FROZEN_MS) * 1_000_000) {
                heardFloor = now
                continue
            }
            awakeNanos += step
            val awake = awakeNanos / 1_000_000
            if (s != null && answeredAt < 0 && awake >= probeAfterMs) {
                val asked = answer
                if (asked != null && asked.isCompleted && asked.await()) {
                    answeredAt = awake
                } else if (queue.probe?.isCompleted != false && (asked == null || awake - askedAt >= writeTimeoutMs - probeAfterMs)) {
                    // an earlier piece's probe still out: its answer would say nothing of this piece
                    answer = probe(probeWaitMs, s).also { queue.probe = it }
                    askedAt = awake
                }
            }
            if (awake < writeTimeoutMs) continue
            if (s == null) break
            if (answeredAt >= 0) {
                if (awake - answeredAt >= writeTimeoutMs) break else continue
            }
            val heard = pulse?.lastInboundNanos?.takeIf { it - heardFloor > 0 } ?: heardFloor
            val budget = silenceBudgetMs(writeTimeoutMs, pulse?.recentOut() ?: 0)
            if ((now - heard) / 1_000_000 >= budget) {
                writeFailed(queue, java.io.IOException("write stuck, nothing heard for ${budget}ms"), transportDead = queue.pooled)
                return@launch
            }
            if (awake >= maxOf(pieceCapMs, writeTimeoutMs)) break
        }
        writeFailed(queue, java.io.IOException("write not done after ${awakeNanos / 1_000_000}ms"), transportDead = false)
    }

    /** Probes sent so far (test seam: one stall, one probe). */
    internal val probesSent = java.util.concurrent.atomic.AtomicInteger()

    /**
     * Asks the server of [s] for any answer; null without one.
     * A `direct-tcpip` open: sshd's MaxSessions does not count it, and a refusal answers as well as a confirmation.
     * Detached from the caller: on a dead socket the open itself may hang.
     */
    private fun probe(budgetMs: Long, s: Session?): Deferred<Boolean>? {
        if (s == null) return null
        probesSent.incrementAndGet()
        return CoroutineScope(ioDispatcher).async {
            var status = -1
            try {
                val ch = s.openChannel("direct-tcpip") as com.jcraft.jsch.ChannelDirectTCPIP
                ch.setHost("127.0.0.1")
                ch.setPort(1)
                try {
                    ChannelMeter.connect(ch, budgetMs.toInt(), "transport probe")
                    status = 0
                } catch (_: Exception) {
                    status = ch.exitStatus   // an open refused by the server leaves its reason code here
                }
                ch.disconnect()
            } catch (_: Exception) {}
            status >= 0
        }
    }

    private fun writeFailed(queue: InputQueue, e: Exception, transportDead: Boolean) {
        val on = queue.session
        if (queue !== input) {
            // The tab was closed over the stuck write (see [disconnect]). Its siblings on a dead transport still need the
            // verdict; and where the server is heard but the write never ends, nothing else would end the closed shell.
            if (on != null && queue.pooled) {
                FileLogger.error(TAG, "SSH write of a closed tab stuck" + if (transportDead) ", transport does not answer" else "", e)
                transportGone(on)
            }
            return
        }
        reportLost(queue.ended) {
            queue.items.cancel()
            FileLogger.error(TAG, "SSH write failed/timeout" + if (transportDead) ", transport does not answer" else "", e)
            // A dead transport is the ZOMBIE: jsch still reports isConnected (keepalive needs ~20 s). Tell the pool so
            // reconnecting siblings don't get the corpse re-leased. (A read-EOF must NOT report — a channel-only EOF
            // would falsely kill the healthy shared transport.)
            if (transportDead) on?.let(::transportGone)
            endLostShell()
            onConnectionLost?.invoke()
        }
    }

    /**
     * The shell is given up before anybody disconnects it (in the background that waits for the return): from now on its input is old,
     * and sshd is asked to close it at once, for the time that takes counts from here. It also ends a write still blocked in the channel.
     */
    private fun endLostShell() {
        announceEnd()
        val own = channel
        CoroutineScope(ioDispatcher).launch { runCatching { closeChannel(own) } }
    }

    /** Our CLOSE for [ch]; a [com.jcraft.jsch.WatchedShell] is then read until sshd answers it. */
    private fun closeChannel(ch: com.jcraft.jsch.Channel?) {
        if (ch is com.jcraft.jsch.WatchedShell) ch.sendClose() else ch?.disconnect()
    }

    private fun transportGone(s: Session) {
        transportPool?.reportDead(s)
        // a write stuck in the socket ends with it, and with that whatever waits behind it
        LinkPulse.of(s)?.abort?.invoke()
    }

    var lastCols = 80; private set
    var lastRows = 24; private set

    /** C5: the size the next pty send carries; non-null while a send is queued (a burst coalesces into its last size). */
    private val pendingPty = java.util.concurrent.atomic.AtomicReference<Pair<Int, Int>?>(null)

    /**
     * C5 (trace-lan-umrti): the window-change goes out on [ioScope], never on the caller's thread — the callers are the
     * layout and the redraw kick on Android's main thread, where a socket write throws (`NetworkOnMainThreadException`)
     * AFTER JSch has encrypted the packet, and JSch's `setPtySize` swallows it: the transport's cipher is then a packet
     * ahead of sshd's and the link dies on the next packet. Serialized with the input writes ([writeMutex]); a burst
     * coalesces into its last size. A failed write closes the transport ([TransportWriteGuard]).
     */
    fun resize(cols: Int, rows: Int) {
        lastCols = cols; lastRows = rows
        if (disconnected || channel == null) return
        if (pendingPty.getAndSet(cols to rows) != null) return   // a send is queued: it takes this size
        val writes = writeMutex
        ioScope.launch {
            writes.withLock {
                val (c, r) = pendingPty.getAndSet(null) ?: return@withLock
                try { channel?.setPtySize(c, r, c * 8, r * 16) } catch (_: Exception) { /* JSch swallows its own; the guard saw it */ }
            }
        }
    }

    /** This shell is about to close: from now on a new connection to its tab or tmux session waits for its end. What it took still goes in. */
    internal fun announceEnd() {
        val shell = channel as? com.jcraft.jsch.WatchedShell ?: return
        val on = session ?: return
        val target = into ?: return
        val pool = transportPool.takeIf { leased } ?: return
        into = null
        pool.closing(target, on) { shell.closedBySshd }
    }

    suspend fun disconnect() {
        announceEnd()
        // All that belongs to this connection, before the first wait: a connect of the same manager may come meanwhile.
        ended.set(true)   // from here on nothing it still reads is shown
        closeInput()
        onConnectionLost = null
        FileLogger.log(TAG, "Disconnecting...")
        val ch = channel
        val own = session
        val reader = readJob
        val writers = ioScope.coroutineContext[Job]
        val pool = transportPool.takeIf { leased }
        val mine = lessee
        lessee = Any()
        readJob = null
        leased = false
        channel = null
        session = null
        val shell = ch as? com.jcraft.jsch.WatchedShell
        // C5: every JSch write here goes off the caller's thread (the UI closes a tab from Android's main thread, and
        // the channel's close packet rides the transport its sibling tabs share); NonCancellable, as before it ran
        // without a suspension point even for a cancelled caller.
        // Detached and waited for only so long: the close packet waits behind a write that is stuck in the socket of a
        // dead link. The reader goes on until the channel ended (its stream unread would stall the whole transport), and
        // [ioScope] ends last, so the watchdog of that write still gives its verdict ([writeFailed]).
        withContext(Dispatchers.IO + NonCancellable) {
            val sent = kotlinx.coroutines.CompletableDeferred<Unit>()
            val closing = CoroutineScope(LongReads).launch {
                try { closeChannel(ch) } catch (_: Exception) {}
                sent.complete(Unit)
                var polls = 0
                while (shell?.isConnected == true) delay(if (polls++ < 500) CLOSED_POLL_MS else 500)
                reader?.cancelAndJoin()
                writers?.cancelAndJoin()
            }
            val waitMs = if (own != null && pool?.isClogged(own) == true) 0L else CLOSE_WAIT_MS
            // Shared transport: NEVER disconnect the session — sibling tabs ride it. Release the lease; the pool
            // disconnects it when the last lessee is gone.
            if (withTimeoutOrNull(waitMs) { if (pool != null) sent.await() else closing.join() } != null) {
                if (pool != null) pool.release(mine, closing) else runCatching { own?.disconnect() }
            } else {
                FileLogger.log(TAG, "Channel close waits behind a stuck write - closing in the background")
                if (pool != null) pool.abandon(mine, closing)
                else if (own != null) {
                    LinkPulse.of(own)?.abort?.invoke()   // before this returns: the next connection may type at once
                    CoroutineScope(LongReads).launch { runCatching { own.disconnect() } }
                }
            }
        }
        FileLogger.log(TAG, "Disconnected")
    }

    /**
     * Upload file via exec channel + cat (works over Cloudflare WebSocket
     * tunnel where SFTP subsystem may not be available).
     */
    suspend fun uploadFile(bytes: ByteArray, remoteDir: String, fileName: String): String = withContext(Dispatchers.IO) {
        val sess = session ?: throw IllegalStateException("Not connected")
        FileLogger.log(TAG, "uploadFile: session.isConnected=${sess.isConnected}, bytes=${bytes.size}, file=$fileName")
        val remotePath = "$remoteDir/$fileName"
        val ch = sess.openChannel("exec") as com.jcraft.jsch.ChannelExec
        ch.setCommand(uploadCommand(remoteDir, remotePath))
        ch.inputStream = null
        val os = ch.outputStream
        FileLogger.log(TAG, "uploadFile: connecting exec channel...")
        ChannelMeter.connect(ch, 5000, "upload")
        FileLogger.log(TAG, "uploadFile: exec channel connected, writing ${bytes.size} bytes")
        try {
            // Throttle writes — sending large bursts through Cloudflare
            // WebSocket tunnel causes cloudflared to drop the connection
            // (EOFException). 4KB chunks with 20ms pauses ≈ 200KB/s.
            // Uses coroutine delay instead of Thread.sleep to avoid blocking
            // Dispatchers.IO threads (which caused freezes on macOS desktop).
            var off = 0
            while (off < bytes.size) {
                val len = minOf(4096, bytes.size - off)
                os.write(bytes, off, len)
                os.flush()
                off += len
                if (off < bytes.size) kotlinx.coroutines.delay(20)
            }
            os.close()
            FileLogger.log(TAG, "uploadFile: bytes written, waiting for cat to finish")
            // Wait for remote cat to finish
            val deadline = System.currentTimeMillis() + 10_000L
            while (!ch.isClosed && System.currentTimeMillis() < deadline) {
                kotlinx.coroutines.delay(100)
            }
            val exit = ch.exitStatus
            FileLogger.log(TAG, "uploadFile: done, closed=${ch.isClosed}, exit=$exit")
            if (exit != 0) throw java.io.IOException("Upload failed (exit $exit)")
            remotePath
        } finally { ch.disconnect() }
    }

    fun getSession(): Session? = session

    /**
     * Adjust the SSH keepalive interval on the LIVE session (JSch reads it in
     * its keepalive loop, so it takes effect without reconnecting). Used to back
     * the radio off in the background (10s → 60s) and tighten it in the
     * foreground for fast dead-link detection. No-op if not connected.
     */
    fun setKeepAliveInterval(ms: Int) {
        keepAliveMs = ms
        // A leased session is a pool transport: apply the interval pool-wide so the
        // pool's other transports and the ones it connects later use it too.
        if (leased) transportPool?.setKeepAlive(ms)
        else try { session?.setServerAliveInterval(ms) } catch (_: Throwable) {}
    }

    /**
     * Open a minimal SSH session for exec-only use (no shell channel, no
     * read loop). Used by [SessionOrchestrator.forgetSession] to kill tmux
     * and push sessions.json even when the normal shell connection is absent.
     * Caller must call [disconnect] when done.
     */
    suspend fun connectForCleanup(server: SshServer) = withContext(Dispatchers.IO) {
        newConnection()
        val jsch = JSch()
        if (server.authMethod == AuthMethod.KEY && server.privateKey != null) {
            jsch.addIdentity("key", server.privateKey.toByteArray(), null, null)
        }
        val sess = jsch.getSession(server.username, server.host, server.port)
        if (server.authMethod == AuthMethod.PASSWORD && server.password != null) {
            sess.setPassword(server.password)
        }
        sess.userInfo = TofuUserInfo(server.host, serverStorage)
        sess.timeout = 10_000
        // Same keepalive as the main connect (ms!): cleanup execs must not hang
        // forever on a silently-dead link.
        sess.setServerAliveInterval(keepAliveMs)
        sess.setServerAliveCountMax(2)
        val cf = if (server.useCloudflareProxy) CloudflareProxy(server.host, server.cloudflareToken).also { sess.setProxy(it) } else null
        TransportWriteGuard.forServer(server.useCloudflareProxy, 10_000)?.let { sess.setSocketFactory(it); LinkPulse.register(sess, it.pulse) }   // C5
        cf?.let { LinkPulse.register(sess, it.pulse) }
        sess.connectVerified(server.id, server.name, 10_000, serverStorage.hostKeys)
        cf?.armKeepAlive(sess)
        session = sess
    }

    companion object {
        private const val TAG = "SshManager"
        private const val WRITE_TIMEOUT = 5000L
        private const val WRITE_CHUNK = 32 * 1024
        /** How long [disconnect] waits for its channel to close before it leaves that to the background. */
        private const val CLOSE_WAIT_MS = 1_000L
        private const val CLOSED_POLL_MS = 10L
        private const val PROBE_MS = 2_000L
        private const val SILENCE_CAP_MS = 30_000L
        private const val PIECE_CAP_MS = 60_000L
        private const val WATCH_POLL_MS = 100L
        private const val FROZEN_MS = 2_000L
        /** The slowest uplink a stuck write still counts on: what went out lately gets this long to arrive. */
        private const val SLOW_LINK_BYTES_PER_S = 20_000L

        /** How long a stuck write may hear nothing before its transport counts as dead. */
        internal fun silenceBudgetMs(writeTimeoutMs: Long, outstandingBytes: Long): Long =
            minOf(writeTimeoutMs + outstandingBytes * 1_000 / SLOW_LINK_BYTES_PER_S, maxOf(SILENCE_CAP_MS, writeTimeoutMs))
        private const val LAND_ASK_MS = 10_000L
        private const val LAND_MS = 1_000L
        private const val LAND_BYTES_PER_MS = 200L
        private const val MAX_QUEUED_BYTES = 4L * 1024 * 1024
        private const val INPUT_ENDED = Long.MIN_VALUE / 2
    }
}

internal class TofuUserInfo(
    private val host: String,
    private val serverStorage: ServerStorage
) : com.jcraft.jsch.UserInfo {
    override fun getPassphrase(): String? = null
    override fun getPassword(): String? = null
    override fun promptPassword(message: String?): Boolean = false
    override fun promptPassphrase(message: String?): Boolean = false
    override fun promptYesNo(message: String?): Boolean = false
    override fun showMessage(message: String?) {}
}
