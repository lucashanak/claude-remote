package com.clauderemote.session.service

import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Who pushes a server's transcript deltas right now (S1). */
internal enum class TxOwnerState {
    /** streamd (Stage A) — also the state of a server with no CRP host: today's behaviour. */
    STREAMD,
    /** CRP `tx`: streamd is stopped, the sessions are watched over CRP. */
    CRP,
    /** CRP went down on a retry: no push path for [TxOwner.graceMs]; polls run at their normal cadence. A new Up ends it. */
    TO_STREAMD,
    /** The CRP route is off until the app restarts (strikes, switch): streamd owns it, an Up is ignored. */
    OFF_CRP,
    /** The layer was released (R2): terminal, nothing starts, not even streamd. */
    RELEASED,
}

/**
 * What the owner makes happen. Never called under the owner's lock (V2): a transition only collects its effects; they run after
 * the lock is released, through the owner's one effect queue, in the order of the transitions. Each must NOT block (launch work).
 */
internal interface TxOwnerEffects {
    /** Detach streamd: cancel the reader and close its channel off the caller's thread (never wait for it, KCK-3, KCH-7). */
    fun stopStreamd()
    /** Let streamd run again for the registered sessions. */
    fun startStreamd()
    /** Watch every registered session over CRP, the active tab first (R6); sessions in [TxOwner.pollOnly] excluded. */
    fun watchAllOverCrp(attempt: Long)
    /** `unwatch` every registered session over CRP (V5: CT holds no wid of this server while the lever is off). */
    fun unwatchAllOverCrp()
}

/**
 * S1: the single owner of a server's transcript push path — pure, injectable scope (virtual time in tests), no I/O. One source
 * of truth for: whether streamd may run, whether CRP holds the watches, and `daemonActive` per session. Transitions are
 * serialised by one short lock; their effects run outside it, in order (V2). A flap counter is NOT here: R1 keeps it per server
 * in `CrpProcessState` and tells us the verdict through [CrpStreamEnd] (RETRY = grace, STREAMS_OFF/CONN_OFF = off until restart,
 * STOPPED = streamd now, RELEASED = terminal).
 *
 * The `crd-tx` lever (V5) is remembered: off until the lever flow says on. While it is off CRP never takes the path — an Up is
 * only remembered — and every lever-off unwatches all sessions, so CT (which keeps its wids across attempts) holds none.
 */
internal class TxOwner(
    private val scope: CoroutineScope,
    private val effects: TxOwnerEffects,
    val graceMs: Long = GRACE_MS,
    private val log: (String) -> Unit = {},
    /** `CrpStreamHost.released` (R2): read before a transition that would start streamd; true = terminal instead. */
    private val released: () -> Boolean = { false },
) {
    private val lock = Any()
    private var s = TxOwnerState.STREAMD
    private var leverOn = false
    /** The attempt of the last Up not yet Down (remembered while the lever is off), -1 = none. */
    private var liveAttempt = -1L
    private var crpAttempt = -1L
    private var streamdRun = 0L
    /**
     * The first run id of the current streamd ownership: a run at or above it belongs to it (R9). It moves only when streamd
     * takes the path back from CRP or the grace, never between STREAMD and OFF_CRP (the live reader keeps delivering, RKCS-4),
     * and never when a reader ends (its queued deltas are delivered, as Stage A did, RKCS-5).
     */
    private var streamdFloor = 1L
    private var grace: Job? = null
    /** The grace timer that may end the grace now (RACSc-4): a timer whose `cancel()` came too late finds another token. */
    private var graceToken: Any? = null
    private val pollOnlyNow = HashSet<String>()
    private val pollOnlyForLife = HashSet<String>()
    /**
     * RACTc-6: refusals "for this connection" told while no attempt is live — CT reports the wids its next Up cannot SUB before
     * that Up's `onTxUp` — belong to the NEXT attempt: that Up's clear keeps them.
     */
    private val pollOnlyNextUp = HashSet<String>()

    /** The effect queue (V2): filled under [lock], run outside it by one drainer at a time, in order. */
    private val pending = ArrayDeque<() -> Unit>()
    private var draining = false

    val state: TxOwnerState get() = synchronized(lock) { s }

    /** Sessions the daemon refused for this connection (+ for good): they are polled, never watched over CRP (V2 a). */
    fun pollOnly(sessionId: String): Boolean = synchronized(lock) { sessionId in pollOnlyNow || sessionId in pollOnlyForLife }

    /** May the streamd reader run (or start) now? Only while it owns the path. */
    fun mayRunStreamd(): Boolean = synchronized(lock) { s == TxOwnerState.STREAMD || s == TxOwnerState.OFF_CRP }

    /** True while CRP holds the watches (new registrations go to CRP, not to streamd). */
    fun crpOwns(): Boolean = synchronized(lock) { s == TxOwnerState.CRP }

    /** A new reader run: its id is the route generation of its deltas; null = it may not run (R9, R2). */
    fun beginStreamdRun(): Long? = synchronized(lock) {
        if (s != TxOwnerState.STREAMD && s != TxOwnerState.OFF_CRP) return null
        streamdRun += 1
        streamdRun
    }

    /**
     * The sink's gate (R9): does [route] belong to the current owner and generation? CRP: the attempt of the last Up while CRP
     * owns; streamd: a run of the current streamd ownership while streamd owns. Everything else (a run from before a hand-over,
     * an old attempt, any route during grace or after release) is dropped.
     */
    fun accepts(route: TxRoute): Boolean = synchronized(lock) {
        when (route.via) {
            TxVia.CRP -> s == TxOwnerState.CRP && route.gen == crpAttempt
            TxVia.STREAMD -> (s == TxOwnerState.STREAMD || s == TxOwnerState.OFF_CRP) && route.gen in streamdFloor..streamdRun
        }
    }

    /**
     * `daemonActive` of [sessionId]: CRP owns ⇒ the source's per-wid answer ([crpActive]) unless the session is poll-only;
     * streamd owns ⇒ [streamdLive]; grace, released ⇒ false (the polls take their normal cadence at once).
     */
    fun daemonActive(sessionId: String, streamdLive: Boolean, crpActive: (String) -> Boolean): Boolean {
        val st = synchronized(lock) { s }
        return when (st) {
            TxOwnerState.CRP -> !pollOnly(sessionId) && crpActive(sessionId)
            TxOwnerState.STREAMD, TxOwnerState.OFF_CRP -> streamdLive
            TxOwnerState.TO_STREAMD, TxOwnerState.RELEASED -> false
        }
    }

    /**
     * `onTxUp`: remembered; with the lever on CRP takes over — streamd is detached FIRST, then the sessions are watched (S2,
     * KH-16). A refusal "for this connection" ends with any Up, a Down before it or not (CS17: the listener does not promise one).
     */
    fun onTxUp(attempt: Long) = transition { fx ->
        if (s == TxOwnerState.RELEASED || s == TxOwnerState.OFF_CRP) return@transition
        liveAttempt = attempt
        pollOnlyNow.clear()
        pollOnlyNow.addAll(pollOnlyNextUp)
        pollOnlyNextUp.clear()
        if (leverOn) toCrp(attempt, fx)
    }

    /** `onTxDown`: a stale attempt (an older one than the Up we hold) changes nothing, except a verdict "off until restart". */
    fun onTxDown(attempt: Long, end: CrpStreamEnd) {
        val rel = released()
        transition { fx ->
            if (s == TxOwnerState.RELEASED) return@transition
            if (attempt == liveAttempt) liveAttempt = -1
            if (end == CrpStreamEnd.RELEASED) { toReleased(fx); return@transition }
            if (end == CrpStreamEnd.STREAMS_OFF || end == CrpStreamEnd.CONN_OFF) {
                // the logger runs as an effect, never under the owner's lock (RKCSb-4)
                val why = end.name.lowercase()
                fx += { log("off until restart: $why") }
                toStreamd(TxOwnerState.OFF_CRP, rel, fx)
                return@transition
            }
            if (s != TxOwnerState.CRP || attempt != crpAttempt) return@transition
            when (end) {
                CrpStreamEnd.RETRY -> {
                    s = TxOwnerState.TO_STREAMD
                    pollOnlyNow.clear()
                    val token = Any()
                    graceToken = token
                    grace = scope.launch {
                        delay(graceMs)
                        toStreamdIfGrace(token)
                    }
                }
                CrpStreamEnd.STOPPED -> toStreamd(TxOwnerState.STREAMD, rel, fx)
                else -> {}
            }
        }
    }

    /**
     * The `crd-tx` lever (or `crd`), V5. Off: every registered session is unwatched over CRP in every state but RELEASED (CT keeps
     * its wids across attempts and would SUB them again on the next Up); CRP and the grace give streamd the path at once; STREAMD
     * and OFF_CRP keep their state and their live reader (OFF_CRP ends only with a restart). On: a live attempt takes over.
     */
    fun onLever(enabled: Boolean) {
        val rel = released()
        transition { fx ->
            if (s == TxOwnerState.RELEASED) return@transition
            if (enabled) {
                leverOn = true
                if (s == TxOwnerState.STREAMD && liveAttempt >= 0) toCrp(liveAttempt, fx)
                return@transition
            }
            leverOn = false
            fx += { effects.unwatchAllOverCrp() }
            if (s == TxOwnerState.CRP || s == TxOwnerState.TO_STREAMD) toStreamd(TxOwnerState.STREAMD, rel, fx)
        }
    }

    /**
     * `onWidFallback`: [sessionId] is polled from now on ([forLife] = until restart). RK2c-4: a `limit` fallback (the 65th wid of
     * a connection, KCH-10) is no refusal: CT brings it back by itself once one of the 64 places is free, and no listener event
     * says so. It is polled while it waits all the same (CT's `active` is false for it), so it never becomes poll-only here —
     * else it stayed on the poll and its re-registrations never reached CT until the next Up.
     */
    fun onWidFallback(sessionId: String, forLife: Boolean, cause: String = "") = synchronized(lock) {
        when {
            forLife -> pollOnlyForLife += sessionId
            cause == LIMIT -> {}
            liveAttempt < 0 -> { pollOnlyNextUp += sessionId; pollOnlyNow += sessionId }
            else -> pollOnlyNow += sessionId
        }
    }

    private fun toStreamdIfGrace(token: Any) {
        val rel = released()
        transition { fx ->
            // RACSc-4: only the timer of the grace that runs now ends it (an older one may have passed its `delay` already)
            if (s != TxOwnerState.TO_STREAMD || graceToken !== token) return@transition
            grace = null
            graceToken = null
            toStreamd(TxOwnerState.STREAMD, rel, fx)
        }
    }

    private fun toCrp(attempt: Long, fx: MutableList<() -> Unit>) {
        grace?.cancel(); grace = null; graceToken = null
        val streamdMayRun = s == TxOwnerState.STREAMD
        s = TxOwnerState.CRP
        crpAttempt = attempt
        if (streamdMayRun) fx += { effects.stopStreamd() }
        fx += { effects.watchAllOverCrp(attempt) }
    }

    /** Streamd owns the path ([next]); from CRP or the grace that is a new ownership (a new floor), else the live reader stays. */
    private fun toStreamd(next: TxOwnerState, released: Boolean, fx: MutableList<() -> Unit>) {
        if (released) { toReleased(fx); return }
        grace?.cancel(); grace = null; graceToken = null
        pollOnlyNow.clear()
        val wasStreamd = s == TxOwnerState.STREAMD || s == TxOwnerState.OFF_CRP
        s = next
        if (wasStreamd) return
        streamdFloor = streamdRun + 1
        fx += { effects.startStreamd() }
    }

    private fun toReleased(fx: MutableList<() -> Unit>) {
        grace?.cancel(); grace = null; graceToken = null
        s = TxOwnerState.RELEASED
        fx += { effects.stopStreamd() }
    }

    /**
     * One transition: [block] runs under the lock and collects effects; they run after it, in order, one drainer at a time. An
     * effect that throws (any exception, a foreign `CancellationException` or an `Error` that is not a [VirtualMachineError]) is
     * logged and the queue goes on (W3); a [VirtualMachineError] goes on to the caller, and the queue keeps no stale drainer.
     */
    private inline fun transition(block: (MutableList<() -> Unit>) -> Unit) {
        val fx = ArrayList<() -> Unit>(2)
        val drain = synchronized(lock) {
            block(fx)
            pending.addAll(fx)
            if (draining || pending.isEmpty()) false else { draining = true; true }
        }
        if (drain) drainEffects()
    }

    private fun drainEffects() {
        var done = false
        try {
            while (true) {
                val next = synchronized(lock) { pending.removeFirstOrNull() ?: run { draining = false; null } } ?: break
                try { next() } catch (e: VirtualMachineError) { throw e } catch (e: Throwable) { log("effect failed: ${e::class.simpleName}") }
            }
            done = true
        } finally {
            // a VirtualMachineError out of an effect must not leave the queue without a drainer forever
            if (!done) synchronized(lock) { draining = false }
        }
    }

    companion object {
        /** R1: tx waits this long on a retry before streamd takes over again; an Up inside it goes back to CRP. */
        const val GRACE_MS = 10_000L
        /** CT's cause of a fallback that only waits for a free place of the 64 (RK2c-4). */
        const val LIMIT = "limit"
    }
}
