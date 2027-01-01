package com.clauderemote.session.service.crp.conn

import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.codec.CrpCodec
import com.clauderemote.session.service.crp.codec.CrpDecoder
import com.clauderemote.session.service.crp.codec.CrpDir
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpJson
import com.clauderemote.session.service.crp.codec.CrpProtoError
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.util.Stopwatch
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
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
 *   (dodatek 4 P15, XA-1): a later PING that waits behind a frame started after an earlier one went out unanswered waits
 *   in silence, since the daemon could have answered the earlier one. Dead is thus at the latest `2 × pingMs + 5 s`
 *   (plus a tick) after the oldest unanswered PING went out; a frame received or a granted switch covers the PINGs
 *   already out (the switch: an accepted limit, dodatek 6 P20/ZA-2 and dodatek 7 P23/QA-3, `rebase` — the frames
 *   the writer still lets go before the switch's PING; the stall limit and the transport window bound it).
 *   "Went out" = its write started, which holds only while [CrpPipe.awaitRoom]/[CrpPipe.write] keep at most 128 KiB of
 *   our own data below it (ZA-1, dodatek B2a-1 E1a); other channels' bytes on the same transport are covered by [busy]
 *   (E1d). A frame in front that stops moving is caught by the stall limit below.
 * - A foreground switch restarts the liveness tick with the new period and therefore runs the tick's check itself
 *   first (dodatek 4 P16, XA-2): switches faster than the tick period (fg < 5 s, bg < 40 s) never keep the silence,
 *   stall and frozen checks from running.
 * - The event loop never waits for a write (dodatek 2 P2): HELLO, PING, PONG, STATE and BYE go through one control
 *   writer in order, the other frames through [CrpLink.send], both over the attempt's [CrpWriter], which puts the control
 *   frames before the waiting others and starts nothing else once a BYE is queued. A write side busy without a
 *   piece going out for `2 × pingMs` is `hung` too; any write that fails (control or RPC) ends the attempt as `eof`
 *   with its up time (RK-07, VA-4).
 * - The end of an attempt never waits for the pipe (dodatek 3 P11/P13, VK-01/VA-1): the link ends and `current` is
 *   cleared first (so [link] is null and a new RPC is `NOT_UP` at once), the loop moves on (state Down), and the pipe
 *   is closed detached — `close()` of a JSch channel takes the session lock a stuck write holds. Neither the control
 *   writer nor the reader is a child of the attempt: a stop or a cancelled scope closes the pipe and returns at once.
 * - Every attempt's events carry its number: a frame read from a connection the client has already replaced (a reader
 *   blocked in a read cannot be cancelled) is dropped, so a `SUPERSEDED` there is ignored and an RPC result never
 *   reaches a caller of another connection.
 * - An attempt may run another way than over SSH ([CrpPipe.direct]). Its end counts nowhere ([CrpRetryPolicy.decideDirect], no
 *   flap, no loss of a terminal), and which transport is used is asked again before every attempt ([pick]).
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
    /** Offered after the streams' feats (the order of golden vector 46): `in.once` from the layer. Empty = the HELLO unchanged. */
    private val extraFeats: List<String> = emptyList(),
    foreground: Boolean = true,
    private val policy: CrpRetryPolicy = CrpRetryPolicy(random),
    /**
     * The durable streams of this server (K0, rez §1.2), in registration order: their feats follow [feats] in HELLO, their
     * `helloResume()` goes into `HELLO.resume` (V4: only ev's, checked, never while [streamsOff] or after [released]), they get
     * every Up, their frames and exactly one Down per Up. Empty = the HELLO of B2a, byte for byte.
     */
    private val streams: List<CrpStreamHandler> = emptyList(),
    /** The device's wall clock (WELCOME's `wallAtWelcomeMs`); tests inject it. */
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    /** R1: the server's streams are on Stage A until the app restarts — no Up is announced to a handler. */
    private val streamsOff: () -> Boolean = { false },
    /** R2: the layer was released — terminal, no Up is announced and the end of an attempt is [CrpStreamEnd.RELEASED]. */
    private val released: () -> Boolean = { false },
    /**
     * R1: an attempt that reached Up ended with [CrpStreamEnd.RETRY] at [nowMs]; true = it was the 6th counted flap within 10 min.
     * The layer counts a flap only while crd and at least one stream lever are on at that moment (RA2b-1).
     */
    private val recordFlap: (nowMs: Long) -> Boolean = { false },
    /** The terminals of this server (B7); null or nothing on the display = everything as without them. */
    private val term: CrpTermPort? = null,
    /** The transport of the next attempt. */
    private val pick: suspend () -> CrpTransport = { transport },
    /** Another value = [pick] or its [CrpTransport.awaitReady] may answer otherwise now: a wait for a transport starts again. */
    private val choices: StateFlow<Int>? = null,
    /** The name this device goes by at the server now, asked anew at every attempt; [dev] = the one it starts with. */
    private val devNow: suspend () -> String = { dev },
    /** For how many ms input sent under another name than this one may still be written: no HELLO says this name before that. */
    private val oldInputMs: (dev: String) -> Long = { 0 },
) {
    companion object {
        val PROTO: List<Int> = listOf(1)
        const val WELCOME_TIMEOUT_MS = 5_000L
        const val PING_FG_MS = 15_000L
        const val PING_BG_MS = 120_000L
        const val DEAD_EXTRA_MS = 5_000L
        const val STOP_GRACE_MS = 1_000L

        /** With a terminal on the display: 5 s, so dead after 15 s. The daemon is told [PING_FG_MS] all the same. */
        const val PING_TERM_MS = 5_000L

        /** A silence this long is told to the terminals ([CrpTermPort.onSilence]). */
        const val TERM_CHECKING_MS = 7_000L

        /** A connection a quick retry made that ends sooner is no flap. */
        const val TERM_FLAP_MS = 10_000L

        /** E1d: the longest stretch a busy transport suspends the liveness verdict. */
        const val BUSY_MAX_MS = 300_000L

        /** How long a best-effort `BYE` before closing may take (§3.2: tell the daemon why, then close). */
        const val BYE_GRACE_MS = 1_000L
        private const val ANY = -1L

        /** The longest sleep without a look at what is left: a coroutine's own timer stands still while the device sleeps. */
        private const val LOOK_MS = 1_000L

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
    private val hurry = Channel<Unit>(Channel.CONFLATED)

    /** The attempt under way was made by a quick retry (event loop). */
    private var quickAttempt = false

    /** The attempt under way, or the last one, ran on a [CrpPipe.direct] pipe. */
    @Volatile var direct = false
        private set
    private val events = Channel<Ev>(Channel.UNLIMITED)
    private var attemptSeq = 0L
    private val errLimiter = CrpLogLimiter(clock)
    private var seriesCause: CrpCause? = null
    private var seriesCount = 0
    private val helloFeats: List<String> = (feats + streams.flatMap { it.feats } + extraFeats).distinct()
    private val streamLimiter = CrpLogLimiter(clock)

    /** Set at Up and cleared by [closeStreams], both on the event loop's coroutine: the attempt whose handlers got an `onUp`. */
    @Volatile private var streamUp: StreamUp? = null

    private sealed interface Ev { val attempt: Long }
    private class Frames(override val attempt: Long, val frames: List<CrpFrame>) : Ev
    private class ReadEnd(override val attempt: Long, val exit: Int?, val sawMagic: Boolean) : Ev
    private class ReadError(override val attempt: Long, val error: CrpProtoError) : Ev
    private class Tick(override val attempt: Long, val periodMs: Long) : Ev
    private class HelloTimeout(override val attempt: Long) : Ev
    private class FgChanged(override val attempt: Long = ANY) : Ev
    private class Stop(override val attempt: Long = ANY) : Ev
    private class WriteFailed(override val attempt: Long) : Ev
    private class Renamed(val dev: String, override val attempt: Long = ANY) : Ev
    private class Moved(val still: () -> Boolean, override val attempt: Long = ANY) : Ev
    private class StreamFail(override val attempt: Long, val cause: CrpCause, val code: String) : Ev

    /** The streams' side of the attempt that reached Up (K0.2): [att] is what handlers know as the attempt. */
    private class StreamUp(val id: Long, val att: Long, val link: CrpStreamLinkImpl)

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
        /** We ended it to come back at once, under another name or over another path. */
        val renamed: Boolean = false,
    ) {
        /** It ran on a [CrpPipe.direct] pipe. */
        var direct = false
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
        job = scope.launch(io) { try { loop() } finally { termDown(endKind(null, null)) } }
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

    /** This device goes by [dev] at the server from now on: a connection that said another name ends and comes back under this one. */
    fun renamed(dev: String) {
        events.trySend(Renamed(dev))
    }

    /** A better way is ready: the connection ends, if it is Up and [still] says so at that moment, and comes back at once. */
    fun moved(still: () -> Boolean) {
        events.trySend(Moved(still))
    }

    /** A terminal came on the display or left it, or the transport came back while one is there. */
    fun terminalChanged() {
        events.trySend(FgChanged())
        if (watched()) {
            policy.terminalFresh()
            hurry.trySend(Unit)
        }
    }

    private fun watched(): Boolean = term?.watching == true

    /** The 5 s ping holds now. */
    private fun termPing(): Boolean = watched() && !policy.termPingSlow(clock())

    /** The wait before the next attempt; a terminal that comes on the display, or the transport coming back under one, cuts it short. */
    private suspend fun pause(ms: Long, cause: CrpCause) {
        if (term == null || cause !in CrpRetryPolicy.TERM_QUICK) return delay(ms)
        while (hurry.tryReceive().isSuccess) { /* what came before the end is in the decision already */ }
        val until = clock() + ms
        while (true) {
            val left = until - clock()
            if (left <= 0) return
            withTimeoutOrNull(left) { hurry.receive() } ?: return
            val quick = (if (watched()) policy.quick(clock()) else null) ?: continue
            if (quick >= until - clock()) continue
            quickAttempt = true
            setState(CrpState.Down(cause, quick))
            return delay(quick)
        }
    }

    /** [pause], ended at once by a new transport: a backoff says nothing about one nobody has tried. */
    private suspend fun pauseForTransport(transport: CrpTransport, ms: Long, cause: CrpCause) = coroutineScope {
        val wait = launch { pause(ms, cause) }
        val replaced = launch { transport.awaitReplaced(awaitTransport); wait.cancel() }
        wait.join()
        replaced.cancel()
    }

    private fun setState(s: CrpState) {
        synchronized(this) { if (stopped != null) return }
        _state.value = s
    }

    /** Suspends until [transport] has something to open. False = asked for another choice meanwhile. */
    private suspend fun awaitReady(transport: CrpTransport, seen: Int?): Boolean {
        val ready: suspend () -> Unit = {
            transport.awaitReady {
                // R1 (dodatek B2a-4): an earlier attempt's channel still holds the lease — no attempt, no strike until it went
                var held = false
                transport.awaitReleased { held = true; setState(CrpState.Down(CrpCause.SHIM_HELD, null)) }
                // dodatek B2a-5 S5: nothing is held any more — the wait for the transport below never shows shim-held
                if (held) setState(CrpState.Down(CrpCause.IDLE, null))
                awaitTransport()
            }
        }
        if (choices == null) { ready(); return true }
        return coroutineScope {
            val wait = async { ready(); true }
            // the only transport there is does not care what changed, as long as it stays the only one
            val other = launch { choices.first { it != seen && (transport.way != null || pick() !== transport) }; wait.cancel() }
            wait.join()
            other.cancel()
            !wait.isCancelled
        }
    }

    /** Waits until nothing typed under another name can be written any more. */
    private suspend fun awaitOldInput() {
        while (true) {
            val left = try { oldInputMs(devNow()) } catch (e: CancellationException) { throw e } catch (_: Exception) { return } // the attempt asks again
            if (left <= 0) return
            delay(minOf(left, LOOK_MS))
        }
    }

    private suspend fun loop() {
        while (true) {
            if (stopped != null) return
            val seen = choices?.value
            val transport = pick()
            if (!awaitReady(transport, seen)) continue
            if (stopped != null) return
            awaitOldInput()
            val end = try {
                attempt(transport)
            } catch (e: CancellationException) {
                closeStreams(null, null)
                throw e
            }
            if (stopped != null) { closeStreams(end, null); return }
            if (end.upFor != null) log("CRP $serverId down cause=${end.cause.wire} after_ms=${end.upFor}${CrpLog.path(transport.way)}")
            if (!end.renamed) logFallback(end, transport)
            if (end.cause == CrpCause.STALE) {
                // §1.4: `att` incremented and persisted, then backoff (the next HELLO increments once more)
                try { store.nextAttempt(serverId) } catch (e: CancellationException) { throw e } catch (_: Exception) {}
            }
            val decision = when {
                end.renamed -> CrpRetryPolicy.Decision.Retry(0)
                end.direct -> policy.decideDirect(end.cause, end.retryMs, clock(), fg, end.upMs, watched())
                else -> policy.decide(end.cause, end.retryMs, clock(), fg, end.upMs, watched())
            }
            closeStreams(end, decision)
            termDown(endKind(end, decision))
            quickAttempt = (decision as? CrpRetryPolicy.Decision.Retry)?.quick == true
            when (val d = decision) {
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
                    if (!end.direct && policy.cutByTransport(end.cause, clock(), watched())) pauseForTransport(transport, d.delayMs, end.cause)
                    else pause(d.delayMs, end.cause)
                }
            }
        }
    }

    /**
     * A handler call must never stop the event loop: whatever it throws — an `Error` such as `TODO()` too (RKK-6), and a
     * `CancellationException` too (dodatek B2bc-3 W3: a handler is not suspending, so its cancellation is the handler's fault, never
     * the loop's; the loop's own cancellation shows at its next suspension point) — is logged (a word, never content) and dropped;
     * only a [java.lang.VirtualMachineError] goes on.
     */
    private inline fun guarded(op: String, st: String, block: () -> Unit) {
        try { block() } catch (e: Throwable) {
            if (e is java.lang.VirtualMachineError) throw e
            streamLimiter.admit("handler/$op/$st")?.let { log("CRP $serverId handler failed op=$op st=${CrpLog.word(st)}") }
        }
    }

    /**
     * Exactly one `onDown` per announced `onUp` (K0.3, K0.6). What the app does next, [CrpStreamEnd]: released → RELEASED (R2);
     * the connection Off for good (strikes, superseded, jsch-window) → CONN_OFF; the user's switch, and the daemon's park after
     * Up (BYE `E_OFF`, `absent`, `version`: the connection waits for `retryNow`, RKK-5) → STOPPED (never a flap, R13); anything
     * else RETRY — a flap (R1), the 6th within 10 min → STREAMS_OFF. [end] null = the loop was cancelled.
     */
    private fun closeStreams(end: End?, decision: CrpRetryPolicy.Decision?) {
        val su = streamUp ?: return
        streamUp = null
        su.link.end()
        var kind = endKind(end, decision)
        // B7: while a terminal is on the display its own switch-off counts the losses; the streams' flaps are not its matter
        val flap = end?.direct != true && end?.renamed != true && !watched() && !(quickAttempt && (end?.upMs ?: 0) < TERM_FLAP_MS)
        if (kind == CrpStreamEnd.RETRY && flap && recordFlap(clock())) {
            log("CRP $serverId streams off cause=flaps")
            kind = CrpStreamEnd.STREAMS_OFF
        }
        val down = CrpStreamDown(su.att, end?.cause ?: CrpCause.IDLE, kind)
        for (h in streams) guarded("down", h.st) { h.onDown(down) }
    }

    private fun endKind(end: End?, decision: CrpRetryPolicy.Decision?): CrpStreamEnd {
        val reason = stopped
        return when {
            released() || reason == "released" -> CrpStreamEnd.RELEASED
            decision is CrpRetryPolicy.Decision.Off || reason == "jsch-window" -> CrpStreamEnd.CONN_OFF
            reason != null || end == null || decision is CrpRetryPolicy.Decision.Park -> CrpStreamEnd.STOPPED
            else -> CrpStreamEnd.RETRY
        }
    }

    private fun termDown(kind: CrpStreamEnd) { term?.let { t -> guarded("down", "term") { t.onDown(kind) } } }

    private fun logFallback(end: End, transport: CrpTransport) {
        if (end.cause == seriesCause) { seriesCount++; return }
        flushSeries()
        seriesCause = end.cause
        seriesCount = 1
        log(
            "CRP $serverId fallback cause=${end.cause.wire}" + (end.byeCode?.let { " bye=${CrpLog.word(it)}" } ?: "") +
                (end.code?.let { " code=${CrpLog.word(it)}" } ?: "") + "${CrpLog.path(transport.way)}",
        )
    }

    private fun flushSeries() {
        val c = seriesCause
        if (c != null && seriesCount > 1) log("CRP $serverId fallback cause=${c.wire} repeated=$seriesCount")
        seriesCause = null
        seriesCount = 0
    }

    private suspend fun attempt(transport: CrpTransport): End {
        setState(CrpState.Connecting)
        val att: Long
        val ie: String
        val pipe: CrpPipe
        val name: String
        var opened: CrpPipe? = null
        try {
            att = store.nextAttempt(serverId) // durably stored BEFORE the HELLO that carries it
            ie = store.inputEpoch(serverId)
            pipe = transport.open()
            opened = pipe
            name = pipe.dev ?: devNow() // only now: a pairing may have changed it while this attempt waited
        } catch (e: CancellationException) {
            opened?.let(::closeDetached)
            throw e
        } catch (_: Exception) {
            opened?.let(::closeDetached)
            return End(CrpCause.NO_CHANNEL)
        }
        direct = pipe.direct
        if (oldInputMs(name) > 0) { // the name has changed since the look before this attempt
            try { transport.ended(CrpCause.IDLE) } catch (_: Exception) {}
            closeDetached(pipe)
            return End(CrpCause.IDLE, renamed = true)
        }
        val id = ++attemptSeq
        if (!pipe.direct) policy.onAttempt(clock(), watched())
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
        var endedAs = CrpCause.IDLE
        try {
            return coroutineScope {
                launch { delay(WELCOME_TIMEOUT_MS); events.send(HelloTimeout(id)) }
                val end = try {
                    val helloFg = fg
                    ctl.trySend(Ctl(Crp.MAGIC + CrpCodec.encode(CrpType.HELLO, hello(name, att, ie, helloFg))))
                    run(id, writer, ctl, helloFg, att, name, transport)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    End(CrpCause.EOF)
                }
                coroutineContext.cancelChildren()
                endedAs = end.cause
                end.direct = pipe.direct
                end
            }
        } finally {
            try { transport.ended(endedAs) } catch (_: Exception) {}
            // P13: the link first (link() is null, waiting frames give up as not sent), then the pipe — detached
            current?.let { if (it.attempt == id) { it.end(); current = null } }
            streamUp?.let { if (it.id == id) it.link.end() } // a barrier waits for nothing on a link that ended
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

    private fun hello(dev: String, att: Long, ie: String, helloFg: Boolean): JsonObject = buildJsonObject {
        put("proto", JsonArray(PROTO.map { JsonPrimitive(it) }))
        put("dev", dev)
        put("link", CrpIds.link(serverId))
        put("att", att)
        put("ie", ie)
        put("app", app)
        put("feats", JsonArray(helloFeats.map { JsonPrimitive(it) }))
        // V4 (dodatek B2bc-2): no position while the streams are off or the layer was released — crd subscribes HELLO.resume at once
        val resume = if (released() || streamsOff()) emptyList() else streams.mapNotNull { h -> resumeOf(h)?.let { h.st to it } }
        if (resume.isNotEmpty()) put("resume", buildJsonObject { resume.forEach { (st, pos) -> put(st, pos) } }) // never `{}` (B2a bytes)
        put("maxFrame", Crp.DEFAULT_MAX_FRAME)
        put("fg", helloFg)
        put("pingMs", if (helloFg) PING_FG_MS else PING_BG_MS)
    }

    /**
     * V4 (RKK-1, RAK-4): a handler's `HELLO.resume[st]`, called guarded (a throw costs the position, never the attempt) and checked
     * here — only from the ev handler and only `{ep: string of at most [CrpStreamLinkImpl.MAX_EP] characters, seq: integer ≥ 0}`
     * (Kc3: a longer `ep` would make the HELLO too big to encode); anything else is dropped with one line.
     */
    private fun resumeOf(h: CrpStreamHandler): JsonObject? {
        var pos: JsonObject? = null
        guarded("resume", h.st) { pos = h.helloResume() }
        val p = pos ?: return null
        val seq = CrpJson.intValue(p["seq"])
        val ep = CrpJson.stringValue(p["ep"])
        if (h.st == CrpSt.EV && p.keys == setOf("ep", "seq") && ep != null && ep.length <= CrpStreamLinkImpl.MAX_EP && seq != null && seq >= 0) return p
        streamLimiter.admit("resume/${h.st}")?.let { log("CRP $serverId resume dropped st=${CrpLog.word(h.st)}") }
        return null
    }

    /** The event loop of attempt [id] until it ends. */
    private suspend fun CoroutineScope.run(
        id: Long, writer: CrpWriter, ctl: Channel<Ctl>, helloFg: Boolean, att: Long, dev: String, transport: CrpTransport,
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
        var fast = termPing() // B7: the ping the ticker and the dead limit go by now; changed only by FgChanged below
        var silenceTold = false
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
         * behind the frame being written, the control frames before it in `ctl` (the switch's STATE) and those waiting
         * frames that [CrpWriter] lets go first because they were overtaken [CrpWriter.MAX_OVERTAKEN] times; every other
         * waiting RPC, whenever it was sent, goes behind it (batch B7). Death thus moves by those frames; the stall limit
         * (`2 × pingMs` without a piece completing) and the transport window bound it in the end. Probe z1: a dead daemon, a
         * 256 KiB frame at 25 s per piece, a 1 s look at another app — `hung` at 527 s instead of 35 s. The grace is given
         * once per silence (VA-3), so it cannot repeat (probe z1c: switching every 60 s, still 527 s).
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
                val p = tickMs(fg, fast)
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
            if (termPing() != fast) events.trySend(FgChanged()) // the slow stretch began or ended
            val pingMs = if (fast) PING_TERM_MS else pingMs()
            val stallMs = 2 * pingMs() // a stalled write may close the whole transport: never sooner for a terminal
            if (fast && !silenceTold && now - deadBase() >= TERM_CHECKING_MS) {
                silenceTold = true
                term?.let { t -> guarded("silence", "term") { t.onSilence() } }
            }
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
            if (silent >= 2 * pingMs + DEAD_EXTRA_MS || stalled >= stallMs) {
                if (frozen) return End(CrpCause.EOF, upFor = upMs())
                val stalledOut = stalled >= stallMs
                if (fast && !stalledOut) return End(CrpCause.TERM_SILENT, upFor = upMs())
                // P6/Q2: a write waiting for the channel's window (the peer does not read) is this channel's trouble —
                // closing the pipe ends it; only time spent in the transport's write with the window open, for the whole
                // stall limit, needs the transport closed (E3). A long window wait and then a short write is window-stall
                val inTransport = minOf(stalled, writer.stuckInTransportMs() ?: stalled)
                val writeStall = stalledOut && inTransport >= stallMs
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
                is Renamed -> if (ev.dev != dev) {
                    link?.blameless = true
                    return End(CrpCause.IDLE, upFor = upMs(), renamed = true)
                }
                is Moved -> if (link != null && !direct && ev.still()) {
                    link?.blameless = true
                    return End(CrpCause.IDLE, upFor = upMs(), renamed = true)
                }
                is Stop -> return End(CrpCause.IDLE, upFor = upMs())
                is WriteFailed -> return End(CrpCause.EOF, upFor = upMs()) // RK-07: with the up time, like any eof
                is StreamFail -> return End(ev.cause, upFor = upMs(), code = ev.code) // K0.5: the stream's own verdict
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
                is FgChanged -> if (link != null && (sentFg != fg || fast != termPing())) {
                    val period = tickMs(sentFg, fast) // the period the running ticker was due with
                    val fgMoved = sentFg != fg
                    sentFg = fg
                    if (fgMoved) send(CrpType.STATE, buildJsonObject { put("fg", sentFg); put("pingMs", pingMs()) })
                    val now = clock()
                    val faster = termPing() && !fast
                    fast = termPing()
                    if ((fgMoved && sentFg) || faster) { // back in the foreground (RK-01): ask at once, count the dead limit from now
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
                    silenceTold = false
                    rebase() // the base moved: what PINGs waited before it no longer matters, a PING out is covered
                    val type = f.type ?: continue // an extension frame (0x80-0xFF): skipped
                    if (type == CrpType.BYE) {
                        val code = f.str("code")
                        val cause = causeOfBye(code)
                        return End(cause, retryMs = f.int("retryMs"), upFor = upMs(), byeCode = if (cause == CrpCause.EOF) code else null)
                    }
                    if (link == null) {
                        // the decoder admits only WELCOME or BYE as the first frame
                        val wallAtWelcome = wallClock()
                        val l = welcome(id, f, writer, clock() - helloAt, att, dev, transport)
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
                        fast = termPing()
                        ticker = startTicker()
                        startStreams(id, att, l, f, wallAtWelcome, clock() - helloAt) { c, code -> events.trySend(StreamFail(id, streamCause(c), code)) }
                        term?.let { t -> guarded("up", "term") { t.onUp(l) } }
                        continue
                    }
                    when (type) {
                        CrpType.PING -> f.int("t")?.let { t -> send(CrpType.PONG, buildJsonObject { put("t", t) }) }
                        CrpType.PONG -> f.int("t")?.let { t ->
                            term?.let { guarded("pong", "term") { it.onPong(t) } }
                            streamUp?.takeIf { it.id == id }?.link?.pong(t)
                        } // else only the liveness
                        CrpType.RPCPART, CrpType.RPCRES -> f.int("id")?.let { link.route(it, f) }
                        CrpType.INACK -> if (!link.onInputAck(f)) inAckDropped(f)
                        CrpType.ERR -> if (!onStreamRefusal(id, f)) onErr(link, f)
                        CrpType.TOUT, CrpType.TSTATE, CrpType.TINACK -> term?.let { t -> guarded("frame", "term") { t.onFrame(f) } }
                        CrpType.EV, CrpType.SNAP, CrpType.TX -> onStreamFrame(id, type, f)
                        else -> Unit
                    }
                }
            }
        }
        return End(CrpCause.EOF, upFor = upMs())
    }

    /** Liveness tick: a third of the ping interval, between 1 s and 40 s. */
    private fun tickMs(foreground: Boolean, termPing: Boolean): Long =
        ((if (termPing) PING_TERM_MS else if (foreground) PING_FG_MS else PING_BG_MS) / 3).coerceIn(1_000, 40_000)

    private fun welcome(id: Long, f: CrpFrame, writer: CrpWriter, handshakeMs: Long, att: Long, dev: String, transport: CrpTransport): CrpLink? {
        val proto = f.int("proto")?.toInt()
        if (proto == null || proto !in PROTO) return null
        val offered = (f["feats"] as? JsonArray)?.mapNotNull { CrpJson.stringValue(it) } ?: return null
        val usable = offered.filter { it in helloFeats } // HELLO ∩ WELCOME: what this client offered (rpc.exec + the handlers')
        val maxFrame = (f.int("maxFrame") ?: return null).coerceAtMost(Crp.DEFAULT_MAX_FRAME.toLong()).toInt()
        if (maxFrame < Crp.MIN_MAX_FRAME) return null
        val host = (f["host"] as? JsonObject)?.let {
            CrpHost(CrpJson.stringValue(it["id"]), CrpJson.stringValue(it["boot"]), CrpJson.intValue(it["tmuxPid"]))
        } ?: CrpHost(null, null, null)
        val conn = f.str("conn") ?: ""
        val welcomeNow = f.int("now")
        val sinceWelcome = Stopwatch(clock, wallClock).start()
        val l = CrpLink(id, proto, usable, maxFrame, writer, scope, welcomeNow?.let { n -> { n + sinceWelcome() } }, dev, blameless = direct)
        flushSeries()
        log("CRP $serverId up ms=$handshakeMs att=$att proto=$proto feats=${usable.joinToString(",").ifEmpty { "-" }} conn=${CrpLog.word(conn)} srv=${CrpLog.srv(f.str("srv"))}${CrpLog.path(transport.way)}")
        setState(CrpState.Up(proto, usable, maxFrame, host, conn))
        return l
    }

    /**
     * K0.2: every registered handler gets this attempt's Up with the negotiated feats; none when the streams are off for the
     * process (R1) or the layer was released (R2). The attempt handlers know is the durable `att` of the HELLO: it grows
     * across connection objects and restarts too, as a handler outlives them.
     */
    private fun startStreams(
        id: Long, att: Long, l: CrpLink, welcome: CrpFrame, wallAtWelcomeMs: Long, handshakeMs: Long,
        end: (CrpCause, String) -> Unit,
    ) {
        if (streams.isEmpty() || released() || streamsOff()) return
        val sl = CrpStreamLinkImpl(att, l.feats, l.maxFrame, l, scope, ::streamRefused, end)
        streamUp = StreamUp(id, att, sl)
        val offered = welcome["streams"] as? JsonObject
        val resumed = welcome["resumed"] as? JsonObject
        for (h in streams) {
            val up = CrpStreamUp(
                link = sl, attempt = att, nowMs = welcome.int("now"), wallAtWelcomeMs = wallAtWelcomeMs, handshakeMs = handshakeMs,
                stream = offered?.get(h.st) as? JsonObject, resumed = CrpJson.stringValue(resumed?.get(h.st)), feats = l.feats,
            )
            guarded("up", h.st) { h.onUp(up) }
        }
    }

    /** A frame the stream link refused (W1, W2): one line through [streamLimiter] under the fixed [key] (W8), words only. */
    private fun streamRefused(key: String, kind: String, rule: String) {
        streamLimiter.admit(key)?.let { held ->
            log("CRP $serverId stream ${CrpLog.word(kind)} refused rule=${CrpLog.word(rule)}" + if (held > 0) " repeated=$held" else "")
        }
    }

    /** RKK-8: a stream ends its attempt only with `gap` or `proto` (`CrpStreamLink.failAttempt`); any other cause is logged and taken as `gap`. */
    private fun streamCause(c: CrpCause): CrpCause {
        if (c == CrpCause.GAP || c == CrpCause.PROTO) return c
        log("CRP $serverId stream fail cause=${c.wire} taken as gap")
        return CrpCause.GAP
    }

    /** `ERR` with `re` ∈ {SUB, UNSUB, ACK} and a `st` of a handler of this attempt goes to it; anything else is the normal ERR. */
    private fun onStreamRefusal(id: Long, f: CrpFrame): Boolean {
        val su = streamUp?.takeIf { it.id == id } ?: return false
        if (f.str("re") !in setOf("SUB", "UNSUB", "ACK")) return false
        val st = f.str("st") ?: return false
        val h = streams.firstOrNull { it.st == st } ?: return false
        guarded("refused", st) { h.onSubRefused(su.att, f) }
        return true
    }

    /**
     * `EV`/`SNAP` of `ev` → the ev handler, `TX` → the tx handler; no handler, another `st` (a `SNAP{st:"tx"}` too: RAK-6, the codec
     * checks `st` only for EV) or another attempt: logged, dropped. The limiter's key is a fixed class (`ev`/`tx`/`other`, W8):
     * a daemon's word goes into the line only, so it never grows the limiter.
     */
    private fun onStreamFrame(id: Long, type: CrpType, f: CrpFrame) {
        val named = if (type == CrpType.TX) CrpSt.TX else f.str("st")
        val st = if (type == CrpType.TX) CrpSt.TX else named.takeIf { it == CrpSt.EV }
        val su = streamUp?.takeIf { it.id == id }
        val h = if (su == null || st == null) null else streams.firstOrNull { it.st == st }
        if (su == null || h == null) {
            val cls = if (named == CrpSt.EV || named == CrpSt.TX) named else "other"
            streamLimiter.admit("frame/${type.name}/$cls")?.let { held ->
                log("CRP $serverId stream frame dropped type=${type.name} st=${CrpLog.word(named)}" + if (held > 0) " repeated=$held" else "")
            }
            return
        }
        guarded("frame", h.st) { h.onFrame(su.att, f) }
    }

    /** An INACK nobody waits for (after the 25 s, or a number we never sent): its sender was already told "unknown". */
    private fun inAckDropped(f: CrpFrame) {
        streamLimiter.admit("inack")?.let { log("CRP $serverId in late iseq=${f.int("iseq")} st=${CrpLog.word(f.str("st"))}") }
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
