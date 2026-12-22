package com.clauderemote.session.service.crp.layer

import com.clauderemote.session.service.EvPath
import com.clauderemote.session.service.EventSink
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.ev.CrpEvents
import com.clauderemote.session.service.crp.ev.EvConsumer
import com.clauderemote.session.service.crp.ev.EvPhase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What [EvRoute] needs of the service that owns a server's live state (`NotificationService`). Every call returns without
 * waiting for anything of EvRoute's and never calls back into it. Lock order (KBK-2, BAc7): roadLock → the sink → the
 * server's monitor → the watcher's, never the other way. EvRoute calls the sink under its `roadLock`, because only that lock
 * keeps the worker's up of a road attempt before the actor's down of the same attempt; so nothing behind these calls (the
 * sink, the service, a listener of either) may ever take `roadLock` or wait for EvRoute.
 */
internal interface EvRouteSide {
    /** The server's one sink, taken at EVERY call, never kept (RABA-4); null = none. */
    fun sink(): EventSink?
    /**
     * The whole owner transition (`setEvOwner`): Stage A starts when it gets the state (or nobody does) and the watcher has
     * sessions. The only door through which CRP gets the state, and every way back to Stage A (W5).
     */
    fun setOwner(to: EvPath?)
    /** Whether the server's watcher has a session now: read from the service at every call, never mirrored here (W5). */
    fun hasSessions(): Boolean
    /** Ends the Stage A reader; its channel closes off the caller. */
    fun stopStageA()
    /** The hooks decision for a new CRP attempt (K4.2): the same flag Stage A reads at each connect. */
    fun hooksOn(): Boolean
    /** `invalidate` + `ensure` of the server's bootstrap: once per loss of the road that owned the live state (KBH-10). */
    fun repairBootstrap()
    /** The last session left while CRP owned the state: its hook-active flag goes (KBH-6). */
    fun hookInactive(sessionId: String)
    /** KBH-7: perm/ask notifications of CRP lines wait while true (a resume replay runs). */
    fun replayHold(on: Boolean)
    /** Lines the sink dropped for an unknown `src` so far (RABA-7), for `ev stats`. */
    fun unknownSrcDropped(): Long
}

/**
 * B2b K4 (dodatek B2bc-1 §3.2, B2bc-2 V2/V6/V10): one server's ev route between Stage A's watcher and crd's `SUB ev`. An actor:
 * every input is a message into one queue, read by one coroutine on [dispatcher], so no two decisions ever interleave and
 * nothing here holds a lock. `NotificationService` only posts ([registered], [unregistered]); the source's worker calls the
 * [EvConsumer] (lines go straight to the sink, the phases are posted here).
 *
 * Rules: CRP `Live` ⇒ the state goes to CRP, Stage A is stopped (its channel closes off the actor); CRP `Down` (RETRY,
 * STREAMS_OFF, CONN_OFF, STOPPED) ⇒ the state goes back to Stage A at once (R1), the bootstrap is repaired only when CRP owned
 * it and the end was not a stop (KBH-10); `RELEASED` ⇒ nothing, ever again (R2). While Stage A owns the state and CRP is on
 * its way (`HANDING_OVER`) both roads feed the sink while an attempt is up; that overlap is capped at [overlapMaxMs], after
 * which the subscription is closed and opened again [reopenAfterMs] later (KBK-21; BP sends the sentinel). Only time with an
 * attempt up counts, from its `Backlog` or `Refused` to its `Down`, whatever end that has: a client without a connection (a
 * phone asleep, a parked connection) has no overlap, so it spends nothing of the cap (N5). What bounces spent adds up until a
 * hand-over, a close, or a break of [reopenAfterMs] without an attempt (as long as a close would have waited).
 * An unregistration that leaves the watcher without sessions closes the subscription and, under CRP, ends CRP's
 * road in the sink (KBH-6). Every end after which the mode is not CRP gives the state back through [EvRouteSide.setOwner]
 * (W5), so the sink and the mode never part. A throw of foreign code (host, source, side) is logged and the next message
 * is read (W3).
 */
internal class EvRoute(
    val serverId: String,
    private val side: EvRouteSide,
    private val host: () -> CrpStreamHost?,
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val clock: () -> Long,
    private val log: (String) -> Unit,
    private val overlapMaxMs: Long = OVERLAP_MAX_MS,
    private val reopenAfterMs: Long = REOPEN_AFTER_MS,
    private val statsEveryMs: Long = STATS_EVERY_MS,
) {
    enum class Mode { STAGE_A, HANDING_OVER, CRP }

    private sealed interface Msg {
        data class Registered(val sessionId: String) : Msg
        data class Unregistered(val sessionId: String) : Msg
        data class Lever(val on: Boolean) : Msg
        data class Attached(val on: Boolean) : Msg
        data class Phase(val gen: Int, val phase: EvPhase) : Msg
        data class OverlapOver(val token: Int) : Msg
        data object Reopen : Msg
        data object Stats : Msg
    }

    private val inbox = Channel<Msg>(Channel.UNLIMITED)
    private val started = java.util.concurrent.atomic.AtomicBoolean()

    // ---- actor-confined state
    private var bound: CrpStreamHost? = null
    private var lever = false
    private var attached = false
    private var events: CrpEvents? = null
    private var released = false
    private var reopenAt = Long.MIN_VALUE
    private var overlapToken = 0
    private var overlapRunning = false
    /** What the attempts since the last hand-over or close spent of the cap, and when the running one began (N5). */
    private var overlapSpentMs = 0L
    private var overlapSince = 0L
    private var overlapPausedAt = 0L
    @Volatile var mode = Mode.STAGE_A
        private set

    // ---- the open generation and CRP's road, shared with the source's worker
    /** Generation of the current `open()`; a call of an older one starts nothing (V2: it may still end after `close()`). */
    @Volatile private var openGen = 0
    /** The sink's attempt counter for CRP's road: grows per server, whatever the source numbers its attempts (K10). */
    private val roadSeq = java.util.concurrent.atomic.AtomicLong()
    /** Guards [srcAttempt], [road], [roadUp] between the actor and the source's worker; held only around a sink call. */
    private val roadLock = Any()
    private var srcAttempt = Long.MIN_VALUE
    private var road = 0L
    private var roadUp = false
    /** KBH-7: the source attempt whose resume replay holds perm/ask now, [NO_HOLD] = none (BAc4). */
    private var holdAttempt = NO_HOLD
    private val collectors = ArrayList<kotlinx.coroutines.Job>()

    // ---- ev stats (KBH-11, KBT-17): counted since the last line
    private var handovers = 0; private var gaps = 0; private var snaps = 0; private var bounces = 0; private var replays = 0
    private var unknownAtLastLine = 0L
    private var statsPending = false
    private var lastStatsAt = Long.MIN_VALUE

    /** A session of this server registered (non-blocking). */
    fun registered(sessionId: String) = post(Msg.Registered(sessionId))

    /** A session left (non-blocking); whether any is left is asked of the service when this is read. */
    fun unregistered(sessionId: String) = post(Msg.Unregistered(sessionId))

    private fun post(m: Msg) {
        if (started.compareAndSet(false, true)) scope.launch(dispatcher) {
            for (msg in inbox) {
                // W3 (RKBAb-3): a throw of foreign code ends nothing but its own message; the route reads the next one. A
                // CancellationException out of a call is that call's failure (the actor's own cancel ends the `for`); a
                // VirtualMachineError always goes on.
                try { handle(msg) } catch (t: VirtualMachineError) { throw t } catch (t: Throwable) {
                    log("ev route error server=${word(serverId)} ${t.javaClass.simpleName}")
                }
            }
        }
        inbox.trySend(m)
    }

    private fun later(ms: Long, m: Msg) { scope.launch(dispatcher) { delay(ms); inbox.send(m) } }

    private fun bind(): CrpStreamHost? {
        bound?.let { return it }
        val h = host() ?: return null
        bound = h
        lever = h.streamEnabled(serverId, ST_EV).value
        attached = h.attachedFlow.value
        collectors += scope.launch(dispatcher) { h.streamEnabled(serverId, ST_EV).collect { inbox.send(Msg.Lever(it)) } }
        collectors += scope.launch(dispatcher) { h.attachedFlow.collect { inbox.send(Msg.Attached(it)) } }
        return h
    }

    private fun handle(m: Msg) {
        if (released) return
        when (m) {
            is Msg.Registered -> {
                // W5: whichever order the registration and an unregistration were read in, a session outside CRP has a
                // reader (idempotent while Stage A runs). A route without a host has no road of its own to give back.
                if (mode != Mode.CRP && bind() != null) side.setOwner(EvPath.STAGE_A)
                maybeOpen()
            }
            is Msg.Unregistered -> if (!side.hasSessions() && events != null) {
                val owned = mode == Mode.CRP
                closeEvents()
                if (owned) side.hookInactive(m.sessionId)
                backToStageA(repair = false)
            }
            is Msg.Lever -> {
                lever = m.on
                if (!m.on) { if (events != null) { closeEvents(); backToStageA(repair = false) } } else maybeOpen()
            }
            is Msg.Attached -> { attached = m.on; maybeOpen() }
            is Msg.Phase -> if (m.gen == openGen && events != null) onPhase(m.phase)
            is Msg.OverlapOver -> if (m.token == overlapToken && overlapRunning) {
                overlapRunning = false
                if (mode != Mode.CRP && events != null) {
                    log("ev handover-timeout server=${word(serverId)} after_ms=$overlapMaxMs reopen_ms=$reopenAfterMs")
                    bounces++; dirty()
                    closeEvents()
                    backToStageA(repair = false)                // W5: the state with Stage A, whatever the sink did meanwhile
                    reopenAt = clock() + reopenAfterMs
                    later(reopenAfterMs, Msg.Reopen)
                }
            }
            Msg.Reopen -> maybeOpen()
            Msg.Stats -> statsLine()
        }
    }

    private fun onPhase(p: EvPhase) {
        when (p) {
            is EvPhase.Backlog -> {
                if (p.replay) replays++ else snaps++
                dirty()
                if (mode != Mode.CRP) { mode = Mode.HANDING_OVER; startOverlap() }
            }
            is EvPhase.Live -> {
                replayHoldOff(p.attempt)
                // BAc5: only a Live of the attempt whose road is up now: a late Live of an ended attempt hands nothing over
                if (mode != Mode.CRP && side.hasSessions() && roadIsUpFor(p.attempt)) {
                    // KH-16: Live comes after the consumer RETURNED from the backlog's last line, so nothing of it is lost
                    side.setOwner(EvPath.CRP)
                    side.stopStageA()
                    mode = Mode.CRP
                    handovers++; dirty()
                    // RKBAc-1: only a hand-over ends the overlap; a Live that handed nothing over (read while the watcher was
                    // between its last session and the next one, or of an ended attempt) leaves the cap running (KBK-21)
                    stopOverlap()
                }
            }
            is EvPhase.Down -> {
                if (p.cause == CrpCause.GAP) { gaps++; dirty() }
                if (p.end == CrpStreamEnd.RELEASED) { release(); return }
                val owned = mode == Mode.CRP
                if (!owned) { bounces++; dirty() }
                pauseOverlap()
                backToStageA(repair = owned && p.end != CrpStreamEnd.STOPPED, attempt = p.attempt)
                if (p.end == CrpStreamEnd.RETRY && events != null) { mode = Mode.HANDING_OVER }
            }
            is EvPhase.Refused -> {
                bounces++; dirty()
                if (mode != Mode.CRP) { mode = Mode.HANDING_OVER; startOverlap() }
            }
            EvPhase.Idle, EvPhase.Closed -> {}
        }
    }

    /**
     * The state back to Stage A at once (R1: no backoff) through the side (W5), which starts Stage A when the watcher has
     * sessions; the replay hold of source [attempt] (null = any) ends with it.
     */
    private fun backToStageA(repair: Boolean, attempt: Long? = null) {
        replayHoldOff(attempt)
        mode = Mode.STAGE_A
        side.setOwner(EvPath.STAGE_A)
        if (repair) side.repairBootstrap()
    }

    private fun maybeOpen() {
        if (released || events != null || !side.hasSessions()) return
        val h = bind() ?: return
        if (h.released) { release(); return }
        if (!lever || h.streamsOff(serverId) || clock() < reopenAt) return
        if (!attached) return                                   // KBK-7: a registration before attach opens after it
        try {
            if (!h.ensure(serverId)) return                     // a gate refused: Stage A only
            val ev = h.events(serverId) ?: return
            val gen = ++openGen
            // a new SUB is a new road even within the same connection attempt (the source numbers attempts, not SUBs)
            synchronized(roadLock) { srcAttempt = Long.MIN_VALUE }
            events = ev
            ev.open(Consumer(gen))
        } catch (e: VirtualMachineError) {
            throw e
        } catch (e: Throwable) {
            // W3 (RKBAb-3, RKBAc-4): a throw of the host or the source leaves no half-open subscription — the subscription is
            // closed as every other end closes it (its road in the sink ends too, RTBAc-5), the cap stops, the state stays
            // with Stage A; the actor logs the throw
            closeEvents()
            stopOverlap()
            backToStageA(repair = false)
            throw e
        }
    }

    /**
     * close() of the subscription — never under a lock of the sink or the watcher (V2: it does not wait) — and CRP's road ends.
     * A throw of close() (foreign code, W3; RKBAc-2) is logged by its class and the rest still runs: the hold ends, the road
     * ends, so the caller's way back to Stage A is never skipped.
     */
    private fun closeEvents() {
        val ev = events ?: return
        events = null
        openGen++
        stopOverlap()
        try {
            ev.close()
        } catch (t: VirtualMachineError) {
            throw t
        } catch (t: Throwable) {
            log("ev route error server=${word(serverId)} ${t.javaClass.simpleName}")
        }
        replayHoldOff(null)
        endRoad()
    }

    /** R2: terminal — nothing starts, nothing changes owner, the inputs are no longer listened to; a replay hold ends (RABAc R2). */
    private fun release() {
        released = true
        stopOverlap()
        replayHoldOff(null)
        collectors.forEach { it.cancel() }
    }

    private fun endRoad() = synchronized(roadLock) {
        if (!roadUp) return@synchronized
        roadUp = false
        side.sink()?.onLive(serverId, EvPath.CRP, road, false)
    }

    /**
     * RKBAc-3: the source's Down of [attempt] ends CRP's road only if it is still this open's road of that attempt — the check
     * and the end in ONE hold of [roadLock], so a close()+open() between them (a new road of the same attempt number) is never
     * ended by the old one. [afterDownCheck] is the test seam between the generation check at entry and this hold.
     */
    private fun endRoadOf(gen: Int, attempt: Long) {
        afterDownCheck?.invoke()
        synchronized(roadLock) {
            if (gen != openGen || attempt != srcAttempt || !roadUp) return
            roadUp = false
            side.sink()?.onLive(serverId, EvPath.CRP, road, false)
        }
    }

    /** Test seam (RKBAc-3): runs on the source's worker after a Down passed the entry check, before [roadLock] is taken. */
    @Volatile internal var afterDownCheck: (() -> Unit)? = null

    private fun roadIsUpFor(attempt: Long) = synchronized(roadLock) { roadUp && srcAttempt == attempt }

    /** KBH-7 (BAc4): the hold ends only for the attempt that set it ([attempt] null = whichever: the subscription ended). */
    private fun replayHoldOff(attempt: Long?) = synchronized(roadLock) {
        if (holdAttempt == NO_HOLD || (attempt != null && attempt != holdAttempt)) return@synchronized
        holdAttempt = NO_HOLD
        side.replayHold(false)
    }

    private fun startOverlap() {
        if (overlapRunning) return
        overlapRunning = true
        overlapSince = clock()
        if (overlapSpentMs > 0 && overlapSince - overlapPausedAt >= reopenAfterMs) overlapSpentMs = 0
        val token = ++overlapToken
        later((overlapMaxMs - overlapSpentMs).coerceAtLeast(0), Msg.OverlapOver(token))
    }

    /** The attempt is down, for a retry or a park: the cap waits for the next one, what was spent stays spent (N5). */
    private fun pauseOverlap() {
        if (!overlapRunning) return
        overlapPausedAt = clock()
        overlapSpentMs += (overlapPausedAt - overlapSince).coerceAtLeast(0)
        overlapRunning = false
        overlapToken++
    }

    private fun stopOverlap() { overlapRunning = false; overlapToken++; overlapSpentMs = 0 }

    private fun dirty() {
        if (statsPending) return
        statsPending = true
        val wait = if (lastStatsAt == Long.MIN_VALUE) statsEveryMs else (lastStatsAt + statsEveryMs - clock()).coerceAtLeast(0)
        later(wait, Msg.Stats)
    }

    /** One line per server and [statsEveryMs], only when something happened; codes and counts, never content (KH-19). */
    private fun statsLine() {
        statsPending = false
        val unknown = side.unknownSrcDropped()
        val unknownNew = unknown - unknownAtLastLine
        if (handovers + gaps + snaps + bounces + replays == 0 && unknownNew == 0L) return
        lastStatsAt = clock()
        val route = if (mode == Mode.CRP) "crp" else "watcher"
        log("ev stats server=${word(serverId)} route=$route handovers=$handovers gaps=$gaps snaps=$snaps bounces=$bounces replay=$replays unknown_src=$unknownNew")
        handovers = 0; gaps = 0; snaps = 0; bounces = 0; replays = 0; unknownAtLastLine = unknown
    }

    /**
     * The consumer of one `open()` (generation [gen]). Lines and the clock go straight to the sink on the source's worker (the
     * source ACKs a line only after it returned); a new source attempt is a new attempt of CRP's road in the sink, its first
     * call brings the road up with that attempt's hooks decision; the phases are posted to the actor.
     */
    private inner class Consumer(private val gen: Int) : EvConsumer {
        private fun mine() = gen == openGen

        /**
         * CRP's road for source [attempt]. Only a phase ([bringUp]: `Backlog`, `Live`) starts a new one — a new attempt (attempts
         * only grow) is a new road attempt in the sink; the source sends the clock and the lines after the attempt's
         * `Backlog`, so a clock or a line of an attempt without a road goes nowhere.
         */
        private fun roadOf(attempt: Long, bringUp: Boolean): Long? = synchronized(roadLock) {
            if (!mine()) return@synchronized null
            if (bringUp && attempt > srcAttempt) {
                if (roadUp) side.sink()?.onLive(serverId, EvPath.CRP, road, false)
                srcAttempt = attempt
                road = roadSeq.incrementAndGet()
                roadUp = true
                side.sink()?.onLive(serverId, EvPath.CRP, road, true, side.hooksOn())
            }
            if (attempt == srcAttempt && roadUp) road else null
        }

        override fun onClock(attempt: Long, skewMs: Long, errMs: Long) {
            if (!mine()) return
            val r = roadOf(attempt, bringUp = false) ?: return
            side.sink()?.onClock(serverId, EvPath.CRP, r, skewMs, errMs)
        }

        override fun onLine(attempt: Long, src: String, bytes: ByteArray) {
            if (!mine()) return
            val r = roadOf(attempt, bringUp = false) ?: return
            side.sink()?.onLine(serverId, EvPath.CRP, r, src, bytes)
        }

        override fun onPhase(phase: EvPhase) {
            if (!mine()) return
            when (phase) {
                is EvPhase.Backlog -> {
                    roadOf(phase.attempt, bringUp = true)
                    if (phase.replay) synchronized(roadLock) {
                        if (mine()) { holdAttempt = phase.attempt; side.replayHold(true) }
                    }
                }
                is EvPhase.Live -> roadOf(phase.attempt, bringUp = true)
                // the road ends here, on the worker, right after the attempt's last line; RELEASED changes nothing (R2)
                is EvPhase.Down -> if (phase.end != CrpStreamEnd.RELEASED) endRoadOf(gen, phase.attempt)
                else -> {}
            }
            inbox.trySend(Msg.Phase(gen, phase))
        }
    }

    internal companion object {
        const val ST_EV = "ev"
        const val OVERLAP_MAX_MS = 30_000L
        const val REOPEN_AFTER_MS = 300_000L
        const val STATS_EVERY_MS = 60_000L
        private const val NO_HOLD = Long.MIN_VALUE
        fun word(s: String) = com.clauderemote.session.service.crp.conn.CrpLog.word(s)
    }
}
