package com.clauderemote.session.service.crp.conn

import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.codec.CrpCodec
import com.clauderemote.session.service.crp.codec.CrpDecoder
import com.clauderemote.session.service.crp.codec.CrpDir
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpJson
import com.clauderemote.session.service.crp.codec.CrpProtoError
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.random.Random

/**
 * The CRP connection of ONE server (B0-spec §2, §9.1; dávka B2a, dodatek D3): handshake, liveness, STATE, BYE/ERR,
 * fallback causes, strikes, backoff and the caps — without the durable-stream automaton (B2b) and without jsch (the
 * pipe comes from [transport]; celek 2 opens it as `ExecKind.CRP` on the exec transport).
 *
 * - Before every HELLO `att` is incremented and durably stored ([store]); HELLO carries `dev`, `link`, `att`, `ie`,
 *   `feats` = [feats] (B2a: `rpc.exec`), `maxFrame` 1 MiB, `fg`, `pingMs`. Nothing but HELLO goes out before WELCOME;
 *   no WELCOME within 5 s = `timeout`.
 * - Liveness (§2.4, D3): PING only when nothing has been RECEIVED for `pingMs` (15 s foreground, 120 s background,
 *   KH-14); dead after `2 × pingMs + 5 s` of silence = `hung` (a strike) — unless the local liveness timer did not
 *   tick on time since the last frame (the process was frozen, Doze), then `eof` (no strike). A foreground change
 *   sends `STATE{fg, pingMs}`; back in the foreground also a `PING` at once, and the dead limit counts from that switch
 *   (`max(lastRx, fgSince)`, dodatek 2 P1): the silence of the background (up to 120 s is normal) is no evidence. That
 *   grace is given once per silence: the switch moves `fgSince` only when a frame arrived since its last move (VA-3).
 * - Silence (dodatek 3 P12, VK-02/VA-2; a reading of §2.4 decided by the lead): the time a PING still waits in the
 *   writer behind a frame that keeps moving is no silence — the daemon cannot answer what it did not get. So the dead
 *   limit runs from the moment the PING really went out — the control writer stamps when it handed it to the pipe (a
 *   PING is one piece) — never from its queueing. Only the first PING out since the base moved has its wait discounted
 *   (dodatek 4 P15, XA-1): a later PING that waits behind frames queued after an earlier one went out unanswered waits
 *   in silence, since the daemon could have answered the earlier one. Dead is thus at the latest `2 × pingMs + 5 s`
 *   (plus a tick) after the oldest unanswered PING went out; a frame received or a granted switch covers the PINGs
 *   already out (the switch: an accepted limit, dodatek 6 P20/ZA-2 and dodatek 7 P23/QA-3, `rebase` — the chain of frames
 *   that reach the writer before the switch's PING, RPCs sent after the switch included; the stall limit and the transport
 *   window bound it).
 *   "Went out" = its write started, which holds only while [CrpPipe.awaitRoom]/[CrpPipe.write] keep at most 128 KiB of
 *   our own data below it (ZA-1, dodatek B2a-1 E1a); other channels' bytes on the same transport are covered by [busy]
 *   (E1d). A frame in front that stops moving is caught by the stall limit below.
 * - A foreground switch restarts the liveness tick with the new period and therefore runs the tick's check itself
 *   first (dodatek 4 P16, XA-2): switches faster than the tick period (fg < 5 s, bg < 40 s) never keep the silence,
 *   stall and frozen checks from running.
 * - The event loop never waits for a write (dodatek 2 P2): HELLO, PING, PONG, STATE and BYE go through one control
 *   writer in order, RPC frames through [CrpLink.send], both over the attempt's [CrpWriter]. A write side busy without a
 *   piece going out for `2 × pingMs` is `hung` too; any write that fails (control or RPC) ends the attempt as `eof`
 *   with its up time (RK-07, VA-4).
 * - The end of an attempt never waits for the pipe (dodatek 3 P11/P13, VK-01/VA-1): the link ends and `current` is
 *   cleared first (so [link] is null and a new RPC is `NOT_UP` at once), the loop moves on (state Down), and the pipe
 *   is closed detached — `close()` of a JSch channel takes the session lock a stuck write holds. Neither the control
 *   writer nor the reader is a child of the attempt: a stop or a cancelled scope closes the pipe and returns at once.
 * - Every attempt's events carry its number: a frame read from a connection the client has already replaced (a reader
 *   blocked in a read cannot be cancelled) is dropped, so a `SUPERSEDED` there is ignored and an RPC result never
 *   reaches a caller of another connection.
 * - What happens after an attempt ended: [CrpRetryPolicy]. Before every attempt the connection waits until the channel
 *   of the previous one gave its lease back ([CrpTransport.awaitReleased]); a shim that outlived our EOF holds it
 *   (dodatek B2a-4 R1: state `Down(shim-held)`, no attempt, no strike) until it ended or its transport is gone.
 *
 * Log lines: `CRP <server> up …`, `CRP <server> fallback cause=<c>` (once per series, the count when it ends),
 * `CRP <server> off cause=<r>`, `CRP <server> err code=<c> re=<r>`; never the content of a frame.
 */
internal class CrpConnection(
    val serverId: String,
    private val transport: CrpTransport,
    private val store: CrpAttemptStore,
    private val dev: String,
    private val app: String,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    random: Random = Random.Default,
    private val log: (String) -> Unit = { FileLogger.log("CRP", it) },
    /** Suspends until the exec transport is Up (celek 2: `ExecTransportManager`); CRP never handshakes its own. */
    private val awaitTransport: suspend () -> Unit = {},
    /**
     * The liveness declared the connection dead (`hung`); [writeStall] = a write of ours stalled in the transport (B2a E3:
     * only then is the exec transport closed, `ExecTransportManager.closeStuck`; a `hung` from silence closes this pipe only).
     */
    private val onChannelTrouble: (writeStall: Boolean) -> Unit = {},
    /**
     * B2a E1d (KC-5, KHC-06): another channel of the same exec transport is pumping stdin (upload, installer, Stage-A
     * logship, SFTP) or the transport's Cloudflare queue holds more than 64 KiB. Their bytes lie in front of our PING, so
     * while this is true no silence and no write stall is counted — for at most [BUSY_MAX_MS] in one piece, then the normal
     * check; when it ends the dead limit counts from that moment (a dead daemon: `hung` 35 s + a tick after the busy end).
     */
    private val busy: () -> Boolean = { false },
    private val feats: List<String> = listOf("rpc.exec"),
    foreground: Boolean = true,
    private val policy: CrpRetryPolicy = CrpRetryPolicy(random),
) {
    companion object {
        val PROTO: List<Int> = listOf(1)
        const val WELCOME_TIMEOUT_MS = 5_000L
        const val PING_FG_MS = 15_000L
        const val PING_BG_MS = 120_000L
        const val DEAD_EXTRA_MS = 5_000L
        const val STOP_GRACE_MS = 1_000L

        /** E1d: the longest stretch a busy transport suspends the liveness verdict. */
        const val BUSY_MAX_MS = 300_000L

        /** How long a best-effort `BYE` before closing may take (§3.2: tell the daemon why, then close). */
        const val BYE_GRACE_MS = 1_000L
        private const val ANY = -1L

        /** BYE code ⇒ cause (§1.4, E1). An unknown code ends the connection like an EOF (no strike), its code logged. */
        fun causeOfBye(code: String?): CrpCause = when (code) {
            "E_VERSION" -> CrpCause.VERSION
            "E_OFF" -> CrpCause.OFF
            "E_DAEMON_DOWN" -> CrpCause.DAEMON_DOWN
            "E_SHUTDOWN" -> CrpCause.SHUTDOWN
            "E_BUSY" -> CrpCause.BUSY
            "SUPERSEDED" -> CrpCause.SUPERSEDED
            "STALE" -> CrpCause.STALE
            "E_PROTO", "E_FRAME" -> CrpCause.PROTO
            else -> CrpCause.EOF
        }
    }

    private val _state = MutableStateFlow<CrpState>(CrpState.Down(CrpCause.IDLE, null))
    val state: StateFlow<CrpState> = _state.asStateFlow()

    @Volatile private var fg = foreground
    @Volatile private var current: CrpLink? = null
    @Volatile private var stopped: String? = null
    private var job: Job? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val events = Channel<Ev>(Channel.UNLIMITED)
    private var attemptSeq = 0L
    private val errLimiter = CrpLogLimiter(clock)
    private var seriesCause: CrpCause? = null
    private var seriesCount = 0

    private sealed interface Ev { val attempt: Long }
    private class Frames(override val attempt: Long, val frames: List<CrpFrame>) : Ev
    private class ReadEnd(override val attempt: Long, val exit: Int?, val sawMagic: Boolean) : Ev
    private class ReadError(override val attempt: Long, val error: CrpProtoError) : Ev
    private class Tick(override val attempt: Long, val periodMs: Long) : Ev
    private class HelloTimeout(override val attempt: Long) : Ev
    private class FgChanged(override val attempt: Long = ANY) : Ev
    private class Stop(override val attempt: Long = ANY) : Ev
    private class WriteFailed(override val attempt: Long) : Ev

    /** One frame for the control writer; [done] completes when it was written (or fails with the write). */
    private class Ctl(val bytes: ByteArray, val queuedAt: Long = 0) {
        val done = CompletableDeferred<Unit>()

        /** When the writer handed it to the pipe (P12: a PING stops waiting here); -1 = still waiting for its turn. */
        @Volatile var startedAt = -1L
    }

    private class End(
        val cause: CrpCause,
        val retryMs: Long? = null,
        /** How long the connection was Up; null = it never reached WELCOME. */
        val upFor: Long? = null,
        /** The code of a BYE the daemon sent (logged `bye=`). */
        val byeCode: String? = null,
        /** A code the client detected itself (logged `code=`, RK-08). */
        val code: String? = null,
    ) {
        val upMs: Long get() = upFor ?: 0
    }

    /** The established link for RPC, or null when CRP is not Up (or is being stopped). */
    fun link(): CrpLink? = current?.takeIf { !it.isEnded && stopped == null }

    /** Current ping interval: 15 s in the foreground, 120 s in the background (KH-14). */
    fun pingMs(): Long = if (fg) PING_FG_MS else PING_BG_MS

    /** Start the connection loop (idempotent). */
    @Synchronized
    fun start() {
        if (job != null || stopped != null) return
        job = scope.launch(io) { loop() }
    }

    /**
     * Off until the app restarts (the owner switched CRP off, or the flag went off). New RPCs are refused at once
     * (`NOT_UP`); the ones in flight get up to [STOP_GRACE_MS] to finish, then the connection closes (`IO` for them).
     */
    fun stop(reason: String = "stopped") {
        synchronized(this) {
            if (stopped != null) return
            stopped = reason
        }
        _state.value = CrpState.Off(reason)
        log("CRP $serverId off cause=${CrpLog.word(reason)}")
        val l = current
        scope.launch(io) {
            withTimeoutOrNull(STOP_GRACE_MS) { while (l != null && l.inFlight() > 0) delay(20) }
            events.trySend(Stop())
            job?.cancel()
        }
    }

    /** The next bootstrap ran: a connection parked on `absent`/`version`/`off` tries again. */
    fun retryNow() {
        wake.trySend(Unit)
    }

    /** Foreground/background changed: the ping interval follows, and an Up connection sends `STATE{fg, pingMs}`. */
    fun setForeground(foreground: Boolean) {
        if (fg == foreground) return
        fg = foreground
        events.trySend(FgChanged())
    }

    private fun setState(s: CrpState) {
        synchronized(this) { if (stopped != null) return }
        _state.value = s
    }

    private suspend fun loop() {
        while (true) {
            if (stopped != null) return
            // R1 (dodatek B2a-4): an earlier attempt's channel still holds the lease — no attempt, no strike until it went
            var held = false
            transport.awaitReleased { held = true; setState(CrpState.Down(CrpCause.SHIM_HELD, null)) }
            if (stopped != null) return
            // dodatek B2a-5 S5: nothing is held any more — the wait for the transport below never shows shim-held
            if (held) setState(CrpState.Down(CrpCause.IDLE, null))
            awaitTransport()
            val end = attempt()
            if (stopped != null) return
            if (end.upFor != null) log("CRP $serverId down cause=${end.cause.wire} after_ms=${end.upFor}")
            logFallback(end)
            if (end.cause == CrpCause.STALE) {
                // §1.4: `att` incremented and persisted, then backoff (the next HELLO increments once more)
                try { store.nextAttempt(serverId) } catch (e: CancellationException) { throw e } catch (_: Exception) {}
            }
            when (val d = policy.decide(end.cause, end.retryMs, clock(), fg, end.upMs)) {
                is CrpRetryPolicy.Decision.Off -> {
                    synchronized(this) { if (stopped == null) stopped = d.reason }
                    _state.value = CrpState.Off(d.reason)
                    flushSeries()
                    log("CRP $serverId off cause=${d.reason}")
                    return
                }
                CrpRetryPolicy.Decision.Park -> {
                    setState(CrpState.Down(end.cause, null))
                    while (wake.tryReceive().isSuccess) { /* only a bootstrap AFTER this fallback counts */ }
                    wake.receive()
                }
                is CrpRetryPolicy.Decision.Retry -> {
                    setState(CrpState.Down(end.cause, d.delayMs))
                    delay(d.delayMs)
                }
            }
        }
    }

    private fun logFallback(end: End) {
        if (end.cause == seriesCause) { seriesCount++; return }
        flushSeries()
        seriesCause = end.cause
        seriesCount = 1
        log(
            "CRP $serverId fallback cause=${end.cause.wire}" + (end.byeCode?.let { " bye=${CrpLog.word(it)}" } ?: "") +
                (end.code?.let { " code=${CrpLog.word(it)}" } ?: ""),
        )
    }

    private fun flushSeries() {
        val c = seriesCause
        if (c != null && seriesCount > 1) log("CRP $serverId fallback cause=${c.wire} repeated=$seriesCount")
        seriesCause = null
        seriesCount = 0
    }

    private suspend fun attempt(): End {
        setState(CrpState.Connecting)
        val att: Long
        val ie: String
        val pipe: CrpPipe
        try {
            att = store.nextAttempt(serverId) // durably stored BEFORE the HELLO that carries it
            ie = store.inputEpoch(serverId)
            pipe = transport.open()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return End(CrpCause.NO_CHANNEL)
        }
        val id = ++attemptSeq
        policy.onAttempt(clock())
        val decoder = CrpDecoder(CrpDir.S2C, skipJunk = true)
        val writer = CrpWriter(pipe, io, clock) { events.trySend(WriteFailed(id)) } // any failed write ends it (VA-4)
        // neither the reader nor the control writer is a child of the attempt: a read or a write blocked in the transport
        // does not end by cancellation, and the end of the attempt must not wait for it (VK-01, VA-1); their events carry `id`
        scope.launch(io) { readLoop(id, pipe, decoder) }
        val ctl = Channel<Ctl>(Channel.UNLIMITED)
        val ctlWriter = scope.launch(io) { // the event loop only queues, so a blocked write never stops the liveness
            for (c in ctl) {
                try {
                    writer.write(c.bytes) { c.startedAt = clock() }
                    c.done.complete(Unit)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    c.done.completeExceptionally(e)
                    break
                }
            }
        }
        try {
            return coroutineScope {
                launch { delay(WELCOME_TIMEOUT_MS); events.send(HelloTimeout(id)) }
                val end = try {
                    val helloFg = fg
                    ctl.trySend(Ctl(Crp.MAGIC + CrpCodec.encode(CrpType.HELLO, hello(att, ie, helloFg))))
                    run(id, writer, ctl, helloFg, att)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    End(CrpCause.EOF)
                }
                coroutineContext.cancelChildren()
                end
            }
        } finally {
            // P13: the link first (link() is null, waiting frames give up as not sent), then the pipe — detached
            current?.let { if (it.attempt == id) { it.end(); current = null } }
            ctlWriter.cancel() // idle, or waiting for its turn: ends now; in a write: ends when the pipe closes
            closeDetached(pipe)
        }
    }

    /**
     * Close [pipe] without anyone waiting for it (P11, P13): a JSch `Channel.close()` waits for the session lock that a
     * write stuck in the socket holds. Started atomically, so it runs even when the connection's scope is already
     * cancelled (VK-01: a stop or the owner's end while a write hangs must still release that write).
     */
    @OptIn(DelicateCoroutinesApi::class)
    private fun closeDetached(pipe: CrpPipe) {
        scope.launch(io, start = CoroutineStart.ATOMIC) { try { pipe.close() } catch (_: Exception) {} }
    }

    private suspend fun readLoop(id: Long, pipe: CrpPipe, decoder: CrpDecoder) {
        try {
            while (true) {
                val b = pipe.read() ?: break
                if (b.isEmpty()) continue
                val frames = decoder.feed(b)
                if (frames.isNotEmpty()) events.send(Frames(id, frames))
            }
            events.send(ReadEnd(id, pipe.exitStatus(), decoder.sawMagic))
        } catch (e: CrpProtoError) {
            events.send(ReadError(id, e))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            events.send(ReadEnd(id, pipe.exitStatus(), decoder.sawMagic))
        }
    }

    private fun hello(att: Long, ie: String, helloFg: Boolean): JsonObject = buildJsonObject {
        put("proto", JsonArray(PROTO.map { JsonPrimitive(it) }))
        put("dev", dev)
        put("link", CrpIds.link(serverId))
        put("att", att)
        put("ie", ie)
        put("app", app)
        put("feats", JsonArray(feats.map { JsonPrimitive(it) }))
        put("maxFrame", Crp.DEFAULT_MAX_FRAME)
        put("fg", helloFg)
        put("pingMs", if (helloFg) PING_FG_MS else PING_BG_MS)
    }

    /** The event loop of attempt [id] until it ends. */
    private suspend fun CoroutineScope.run(
        id: Long, writer: CrpWriter, ctl: Channel<Ctl>, helloFg: Boolean, att: Long,
    ): End {
        val helloAt = clock()
        var link: CrpLink? = null
        var upAt = 0L
        var lastRx = clock()
        var fgSince = Long.MIN_VALUE // the last switch to the foreground while up: the dead limit never counts from before it
        var fgGrace = true // VA-3: a switch moves fgSince only once per silence (a frame since the last move gives it back)
        var lastPing = lastRx
        var ping: Ctl? = null // P12: the PING still waiting for its turn at the writer (or not yet accounted)
        var held = 0L // P12: time PINGs waited in the writer since the dead base last moved — no silence
        var pingOut = false // P15 (XA-1): a PING went to the pipe since the dead base last moved and nothing answered it
        var lastTick = lastRx
        var busySince = -1L // E1d: since when the transport has been busy with other channels' bytes (-1 = not busy)
        var busyEndAt = Long.MIN_VALUE // E1d: when the last busy stretch ended: the dead limit and the stall count from it
        var frozen = false
        var sentFg = helloFg
        var ticker: Job? = null
        fun upMs(): Long? = if (link != null) clock() - upAt else null

        fun send(type: CrpType, header: JsonObject): Ctl = Ctl(CrpCodec.encode(type, header), clock()).also { ctl.trySend(it) }

        /**
         * The dead limit counts from here: the last frame received, the last granted switch to the foreground, or the end of
         * the last stretch the transport was busy with other channels' bytes (E1d).
         */
        fun deadBase(): Long = maxOf(lastRx, fgSince, busyEndAt)

        /** How long [p] waited for its turn at the writer after the dead base (until it went to the pipe, or until [now]). */
        fun waited(p: Ctl, now: Long): Long =
            ((if (p.startedAt >= 0) p.startedAt else now) - maxOf(p.queuedAt, deadBase())).coerceAtLeast(0)

        /**
         * A PING that went to the pipe: then the next may be queued. Only the first one out since the base moved has its
         * wait held for good (until the base moves); one that waited behind a PING already out and unanswered waited in
         * silence — the daemon could have answered the earlier one (P15, XA-1).
         */
        fun settlePing() {
            val p = ping ?: return
            if (p.startedAt < 0) return // still waiting (a write fails only after its start: the attempt then ends)
            if (!pingOut) held += waited(p, p.startedAt)
            pingOut = true
            ping = null
        }

        /**
         * The dead base moved (a frame, a granted switch): a PING already out is covered, what PINGs waited is forgotten.
         *
         * Accepted limit (dodatek 6 P20, ZA-2; dodatek 7 P23, QA-3): a granted switch back to the foreground (RK-01) clears
         * [pingOut] too, though no frame answered that PING. The switch's own PING then waits, its wait discounted again,
         * behind every frame that reaches the writer's lock before it: the frames queued before the switch and any RPC sent
         * until the control writer gets to the PING. The PING lies in `ctl`, outside the lock, while the control writer still
         * waits in the lock with the switch's STATE frames, so an RPC from [CrpLink.send] enters the lock ahead of the PING,
         * even one sent long after the switch — at most `CrpRemoteExec.MAX_IN_FLIGHT` RPCs per control frame in front of
         * the PING. Death thus moves by that chain of frames; the stall limit (`2 × pingMs` without a piece completing) and
         * the transport window bound it in the end. Probe z1: a dead daemon, a 256 KiB frame at 25 s per piece, a 1 s look
         * at another app — `hung` at 527 s instead of 35 s; probe z1d: the same with a second 256 KiB RPC sent 0.5 s or 300 s
         * after the switch — `hung` at 952 s. The grace is given once per silence (VA-3), so it cannot repeat (probe z1c:
         * switching every 60 s, still 527 s).
         */
        fun rebase() {
            held = 0
            pingOut = false
            if (ping?.startedAt?.let { it >= 0 } == true) ping = null
        }

        /** Ask the daemon; never a second PING while one still waits in the writer (it would only queue behind it). */
        fun sendPing(now: Long) {
            settlePing()
            if (ping == null) ping = send(CrpType.PING, buildJsonObject { put("t", now) })
            lastPing = now
        }

        /** §3.2: tell the daemon why, then close — best effort, the pipe may be gone or stuck. */
        suspend fun byeBestEffort(code: String) {
            val c = send(CrpType.BYE, buildJsonObject { put("code", code) })
            withTimeoutOrNull(BYE_GRACE_MS) {
                try { c.done.await() } catch (e: CancellationException) { throw e } catch (_: Exception) {}
            }
        }

        fun startTicker(): Job = launch {
            while (true) {
                val p = tickMs()
                delay(p)
                events.send(Tick(id, p))
            }
        }

        /**
         * The liveness check of a tick whose timer was due every [periodMs]: a frozen timer, the silence, the stall, the
         * next PING. Null = still alive. Also run at every foreground switch, which restarts the ticker (P16, XA-2):
         * switches faster than its period must not keep the check — and the frozen detection — from ever running.
         */
        fun liveness(now: Long, periodMs: Long): End? {
            if (now - lastTick > 2 * periodMs) frozen = true // the timer did not tick on time: frozen process
            lastTick = now
            val pingMs = pingMs()
            // P12: the first PING still waiting in the writer is no silence; the dead limit runs from when it went out
            // (P15: the wait of a PING behind one already out and unanswered is silence)
            // E1d: a transport busy with other channels' bytes gives no verdict (≤ BUSY_MAX_MS in one piece)
            if (busy()) {
                if (busySince < 0) busySince = now
                if (now - busySince < BUSY_MAX_MS) {
                    if (now - lastRx >= pingMs && now - lastPing >= pingMs) sendPing(now)
                    return null
                }
            } else if (busySince >= 0) {
                busySince = -1
                busyEndAt = now
            }
            val silent = now - deadBase() - held - (ping?.takeIf { !pingOut }?.let { waited(it, now) } ?: 0)
            val stalled = minOf(writer.stalledMs(now), if (busyEndAt == Long.MIN_VALUE) Long.MAX_VALUE else now - busyEndAt)
            if (silent >= 2 * pingMs + DEAD_EXTRA_MS || stalled >= 2 * pingMs) {
                if (frozen) return End(CrpCause.EOF, upFor = upMs())
                val stalledOut = stalled >= 2 * pingMs
                // P6/Q2: a write waiting for the channel's window (the peer does not read) is this channel's trouble —
                // closing the pipe ends it; only time spent in the transport's write with the window open, for the whole
                // stall limit, needs the transport closed (E3). A long window wait and then a short write is window-stall
                val inTransport = minOf(stalled, writer.stuckInTransportMs() ?: stalled)
                val writeStall = stalledOut && inTransport >= 2 * pingMs
                onChannelTrouble(writeStall)
                return End(CrpCause.HUNG, upFor = upMs(), code = if (writeStall) "write-stall" else if (stalledOut) "window-stall" else null)
            }
            if (now - lastRx >= pingMs && now - lastPing >= pingMs) sendPing(now)
            return null
        }

        for (ev in events) {
            if (ev.attempt != id && ev.attempt != ANY) continue
            when (ev) {
                is HelloTimeout -> if (link == null) return End(CrpCause.TIMEOUT)
                is Stop -> return End(CrpCause.IDLE, upFor = upMs())
                is WriteFailed -> return End(CrpCause.EOF, upFor = upMs()) // RK-07: with the up time, like any eof
                is ReadEnd -> {
                    // §1.4: absent = exit 127 before the daemon said anything (64 KiB without magic is E_NO_DAEMON
                    // below); any other end of the stream is eof — a channel lost before its first byte included (P6)
                    val cause = if (!ev.sawMagic && ev.exit == 127) CrpCause.ABSENT else CrpCause.EOF
                    return End(cause, upFor = upMs())
                }
                is ReadError -> {
                    if (ev.error.code == "E_NO_DAEMON") return End(CrpCause.ABSENT)
                    byeBestEffort(ev.error.code)
                    return End(CrpCause.PROTO, upFor = upMs(), code = ev.error.code)
                }
                is FgChanged -> if (link != null && sentFg != fg) {
                    val period = tickMs(sentFg) // the period the running ticker was due with
                    sentFg = fg
                    send(CrpType.STATE, buildJsonObject { put("fg", sentFg); put("pingMs", pingMs()) })
                    val now = clock()
                    if (sentFg) { // back in the foreground (RK-01): ask at once, count the dead limit from now
                        if (fgGrace) { // ... once per silence (VA-3): a dead daemon is not kept up by switching
                            fgSince = now
                            rebase()
                            fgGrace = false
                        }
                        sendPing(now)
                    }
                    liveness(now, period)?.let { return it } // P16: the switch cancels the tick that was due — check here
                    ticker?.cancel()
                    ticker = startTicker() // the tick period follows the new ping interval from this moment
                }
                is Tick -> liveness(clock(), ev.periodMs)?.let { return it }
                is Frames -> for (f in ev.frames) {
                    lastRx = clock()
                    frozen = false
                    fgGrace = true
                    rebase() // the base moved: what PINGs waited before it no longer matters, a PING out is covered
                    val type = f.type ?: continue // an extension frame (0x80-0xFF): skipped
                    if (type == CrpType.BYE) {
                        val code = f.str("code")
                        val cause = causeOfBye(code)
                        return End(cause, retryMs = f.int("retryMs"), upFor = upMs(), byeCode = if (cause == CrpCause.EOF) code else null)
                    }
                    if (link == null) {
                        // the decoder admits only WELCOME or BYE as the first frame
                        val l = welcome(id, f, writer, clock() - helloAt, att)
                        if (l == null) { // refused (proto, feats, maxFrame): tell the daemon too (RK-09, RA-7)
                            byeBestEffort("E_PROTO")
                            return End(CrpCause.PROTO, code = "E_PROTO")
                        }
                        link = l
                        current = l
                        upAt = clock()
                        lastRx = upAt; lastPing = upAt; lastTick = upAt
                        if (sentFg != fg) { // the foreground changed between HELLO and WELCOME
                            sentFg = fg
                            send(CrpType.STATE, buildJsonObject { put("fg", sentFg); put("pingMs", pingMs()) })
                        }
                        ticker = startTicker()
                        continue
                    }
                    when (type) {
                        CrpType.PING -> f.int("t")?.let { t -> send(CrpType.PONG, buildJsonObject { put("t", t) }) }
                        CrpType.RPCPART, CrpType.RPCRES -> f.int("id")?.let { link.route(it, f) }
                        CrpType.ERR -> onErr(link, f)
                        else -> Unit // PONG only feeds the liveness; streams are not subscribed in B2a
                    }
                }
            }
        }
        return End(CrpCause.EOF, upFor = upMs())
    }

    /** Liveness tick: a third of the ping interval, between 1 s and 40 s. */
    private fun tickMs(foreground: Boolean = fg): Long =
        ((if (foreground) PING_FG_MS else PING_BG_MS) / 3).coerceIn(1_000, 40_000)

    private fun welcome(id: Long, f: CrpFrame, writer: CrpWriter, handshakeMs: Long, att: Long): CrpLink? {
        val proto = f.int("proto")?.toInt()
        if (proto == null || proto !in PROTO) return null
        val offered = (f["feats"] as? JsonArray)?.mapNotNull { CrpJson.stringValue(it) } ?: return null
        val usable = offered.filter { it in feats }
        val maxFrame = (f.int("maxFrame") ?: return null).coerceAtMost(Crp.DEFAULT_MAX_FRAME.toLong()).toInt()
        if (maxFrame < Crp.MIN_MAX_FRAME) return null
        val host = (f["host"] as? JsonObject)?.let {
            CrpHost(CrpJson.stringValue(it["id"]), CrpJson.stringValue(it["boot"]), CrpJson.intValue(it["tmuxPid"]))
        } ?: CrpHost(null, null, null)
        val conn = f.str("conn") ?: ""
        val l = CrpLink(id, proto, usable, maxFrame, writer, scope)
        flushSeries()
        log("CRP $serverId up ms=$handshakeMs att=$att proto=$proto feats=${usable.joinToString(",").ifEmpty { "-" }} conn=${CrpLog.word(conn)} srv=${CrpLog.srv(f.str("srv"))}")
        setState(CrpState.Up(proto, usable, maxFrame, host, conn))
        return l
    }

    /** ERR (0x06) is non-fatal (D3): `re:"RPC"` with an id fails that call; anything else is logged and dropped. */
    private fun onErr(link: CrpLink, f: CrpFrame) {
        val code = CrpLog.word(f.str("code"))
        val re = CrpLog.word(f.str("re"))
        val rid = f.int("id")
        if (f.str("re") == "RPC" && rid != null && link.route(rid, f)) return
        errLimiter.admit("$code/$re")?.let { held ->
            log("CRP $serverId err code=$code re=$re" + if (held > 0) " repeated=$held" else "")
        }
    }
}
