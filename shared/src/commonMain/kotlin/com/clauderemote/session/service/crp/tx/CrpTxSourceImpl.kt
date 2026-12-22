package com.clauderemote.session.service.crp.tx

import com.clauderemote.session.service.TranscriptSink
import com.clauderemote.session.service.TxRoute
import com.clauderemote.session.service.TxVia
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpLog
import com.clauderemote.session.service.crp.conn.CrpLogLimiter
import com.clauderemote.session.service.crp.conn.CrpStreamDeps
import com.clauderemote.session.service.crp.conn.CrpStreamDown
import com.clauderemote.session.service.crp.conn.CrpStreamInvalid
import com.clauderemote.session.service.crp.conn.CrpStreamLink
import com.clauderemote.session.service.crp.conn.CrpStreamUp
import com.clauderemote.session.service.crp.conn.CrpSt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.EmptyCoroutineContext

/** Counters a test (and `tx stats`, CS) can read; written only by the worker. */
internal class TxSourceStats {
    @Volatile var pieces = 0L
    @Volatile var deltas = 0L
    @Volatile var dropped = 0L
    @Volatile var unheld = 0L
    @Volatile var resets = 0L
    @Volatile var peakPartialBytes = 0
}

/**
 * The tx stream of one server over the CRP link (B2c T1-T4, T6): the per-session watches, the SUB waves, the pieces, the ACKs.
 *
 * Everything happens on ONE worker per open source ([deps].scope on [deps].io): the connection's event loop only drops a frame
 * into the queue (N5), so a slow sink or a blocked write never delays a PONG (KCH-8). [active] is the only read from another
 * thread and uses volatile fields. The worker never calls the sink or the listener under a lock (dodatek B2bc-2 V2): it checks
 * under [lock] that its open is still the current one and calls outside it, so a callback may call back into this object and
 * [close] never waits for a callback.
 *
 * The wire `wid` is `<sessionId>.<gen>` with a new `gen` (base36, monotonic per source) for every SUB (dodatek B2bc-2 V3): no wid is
 * SUBscribed twice on one connection, so a piece, an ERR or a PONG barrier names exactly one SUB, and a piece of a wid this source
 * does not hold right now is dropped without ACK. A UUID rotation and the daemon's `reset` after an ACK are an UNSUB of the held
 * wid and a SUB of a new one in the same turn. The wave place, the strikes and every callback are per sessionId.
 */
internal class CrpTxSourceImpl(private val deps: CrpStreamDeps) : CrpTxSource, CrpTxCounted {
    init {
        // RACTc-4: on a dispatcher that needs no dispatch (Unconfined, an immediate one) the worker would resume inside the
        // `trySend` of a caller that holds this source's lock — the listener under the lock, the event loop running the worker
        require(deps.io.isDispatchNeeded(EmptyCoroutineContext)) { "the tx source needs an io dispatcher that dispatches" }
    }

    override val serverId: String get() = deps.serverId
    override val st: String = CrpSt.TX
    override val feats: List<String> = listOf(CrpSt.TX, CrpSt.GZIP)
    override fun helloResume(): JsonObject? = null

    override val stats = TxSourceStats()

    private val log: (String) -> Unit = deps.log
    private val limiter = CrpLogLimiter(deps.clock)

    private enum class St { WAITING, CATCHING, SUBBED, FALLBACK }

    private class W(
        val sessionId: String, val seq: Long, @Volatile var uuid: String, @Volatile var cwd: String, @Volatile var offset: () -> Long,
        /** The fallback lines of this session (W8): its keys go with the watch at `unwatch`, never pile up per session id. */
        val fallbackLog: CrpLogLimiter,
    ) {
        @Volatile var st = St.WAITING
        @Volatile var barrierOk = false
        @Volatile var partialSince = 0L
        @Volatile var partial = false
        /** The wire wid this session holds on the current attempt; null = none (not SUBscribed, or UNSUBscribed). */
        var wire: String? = null
        var enc = "none"
        var subAt = 0L
        var lastActAt = 0L
        var gotPiece = false
        var lastMore = false
        var firstAfterSub = false
        var expectedO = -1L
        /** The ACK value of [wire]: the maximum `o` of its pieces, fresh at every SUB (R8 "since the SUB"). */
        var maxO = -1L
        /** The last ACK of [wire] failed: the worker sends [maxO] again in its first turn from [ackRetryAt] on (RKCTb-5). */
        var ackDirty = false
        var ackRetryAt = 0L
        var partialFrom = -1L
        var pendingReset = false
        var pendingWire = 0
        var cause = ""
        var life = false
        val asm = TxLineAssembler()
    }

    private sealed interface Op {
        class Up(val up: CrpStreamUp) : Op
        class Down(val down: CrpStreamDown) : Op
        class Piece(val attempt: Long, val f: CrpFrame) : Op
        class Refused(val attempt: Long, val f: CrpFrame) : Op
        class Watch(val sessionId: String, val uuid: String, val cwd: String, val offset: () -> Long) : Op
        class Unwatch(val sessionId: String) : Op
        class SubBarrier(val attempt: Long, val wires: Set<String>) : Op
        data object Close : Op
    }

    private enum class Sub { SENT, REFUSED, ENDED }

    // ---- state shared with the event loop / callers (guarded by lock; held only for a few field writes, never across a call out) ----
    private val lock = Any()
    private var open = false
    /** Set by [close], cleared by [open]: [active] is false from the moment [close] returned (RACTb-2). */
    @Volatile private var closedFlag = false
    /** Written under [lock]; read by [active] from any thread (RTCTc-2). */
    @Volatile private var openGen = 0L
    private var currentUp: CrpStreamUp? = null // the attempt that is up right now, open or not
    private var queue = Channel<Op>(Channel.UNLIMITED)
    private var worker: Job? = null
    private var sink: TranscriptSink? = null
    private var listener: CrpTxListener? = null

    // ---- worker state (one worker at a time: a reopen's worker starts after the previous one ended) ----
    private val wids = ConcurrentHashMap<String, W>()
    private val held = HashMap<String, W>() // wire wid -> its session, only while SUBscribed on the current attempt
    private var nextSeq = 0L
    private var nextGen = 0L

    /**
     * When the last piece of the WAVE arrived (the worker only): "silence since the SUB" is silence of the wave's stream (R6, P5).
     * Only the first piece after a SUB and the pieces of a backlog (`more`, the last one included) count, whatever the wid's state
     * (dodatek B2bc-6 §2, RA3TX-3): a live tail (a line without `more` every few hundred ms) is no backlog in front of the wave and
     * must not hold its slots for [TxLimits.WAVE_STALL_MS], neither of a SUBBED session nor of one that works inside the wave.
     */
    private var lastWavePieceAt = Long.MIN_VALUE
    private var link: CrpStreamLink? = null
    private var attempt = -1L
    @Volatile private var txUp = false
    private var gzip = false
    /** The open whose worker runs now; [active] is false until the worker of the current open took over (RTCTc-2, RACTc-1). */
    @Volatile private var workerGen = -1L
    private var workerQueue: Channel<Op>? = null

    // ---- CrpStreamHandler (event loop: non-blocking, only enqueue) ----

    override fun onUp(up: CrpStreamUp) {
        synchronized(lock) { currentUp = up; if (open) queue.trySend(Op.Up(up)) }
    }

    override fun onFrame(attempt: Long, f: CrpFrame) {
        if (f.type != CrpType.TX) return
        synchronized(lock) { if (open) queue.trySend(Op.Piece(attempt, f)) }
    }

    override fun onSubRefused(attempt: Long, f: CrpFrame) {
        synchronized(lock) { if (open) queue.trySend(Op.Refused(attempt, f)) }
    }

    override fun onDown(down: CrpStreamDown) {
        synchronized(lock) {
            if (currentUp?.attempt == down.attempt) currentUp = null
            if (open) queue.trySend(Op.Down(down))
        }
    }

    // ---- CrpTxWatches ----

    override fun open(sink: TranscriptSink, listener: CrpTxListener) {
        val job = synchronized(lock) {
            if (open) return
            this.sink = sink
            this.listener = listener
            open = true
            closedFlag = false
            val gen = ++openGen
            val q = Channel<Op>(Channel.UNLIMITED)
            queue = q
            currentUp?.let { q.trySend(Op.Up(it)) }
            // a reopen starts after the worker of the closed one is done: they share the state
            val prev = worker
            deps.scope.launch(deps.io, start = CoroutineStart.LAZY) { prev?.join(); work(q, gen) }.also { worker = it }
        }
        job.start() // outside the lock: on an immediate dispatcher the worker (and its listener calls) runs right here (INFO-1)
    }

    /** Returns without waiting (V2): no sink/listener call starts after it returned; one already running may end after it. */
    override fun close() {
        synchronized(lock) {
            if (!open) return
            open = false
            closedFlag = true
            sink = null
            listener = null
            queue.trySend(Op.Close)
        }
    }

    override fun watch(sessionId: String, uuid: String, cwd: String, offset: () -> Long) {
        synchronized(lock) { if (open) queue.trySend(Op.Watch(sessionId, uuid, cwd, offset)) }
    }

    override fun unwatch(sessionId: String) {
        synchronized(lock) { if (open) queue.trySend(Op.Unwatch(sessionId)) }
    }

    override fun active(sessionId: String): Boolean {
        // RTCTc-2: after `close(); open()` the old worker's state (txUp, barrierOk) is not the new open's until its worker started
        if (closedFlag || workerGen != openGen) return false
        val w = wids[sessionId] ?: return false
        if (!txUp || !w.barrierOk) return false
        if (w.st != St.CATCHING && w.st != St.SUBBED) return false
        return !(w.partial && deps.clock() - w.partialSince > TxLimits.STUCK_MS)
    }

    // ---- the worker ----

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun work(q: Channel<Op>, gen: Long) {
        workerGen = gen
        workerQueue = q
        try {
            while (true) {
                val wait = nextDeadlineIn()
                // never `withTimeout { receive() }`: an element handed over right when the timer fires would be lost (V1)
                val op: Op? = if (wait == null) q.receive() else select {
                    q.onReceive { it }
                    onTimeout(wait.coerceAtLeast(1)) { null }
                }
                try {
                    if (op != null) {
                        if (op is Op.Close) { shutdown(); return }
                        handle(op)
                    }
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive() // our own cancellation ends the worker; a foreign one is a failure (W3)
                    workerError(e)
                } catch (e: Throwable) {
                    failed(e)
                }
                // RTCTc-1: also after an op that threw — a session it left WAITING gets its SUB now, not at some later op
                try {
                    retryAcks()
                    releaseDue()
                    pump()
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    workerError(e)
                } catch (e: Throwable) {
                    failed(e)
                }
            }
        } finally {
            // W3: a worker that ends (Close, cancellation, a VirtualMachineError) never leaves `active()` true behind it
            txUp = false
            for (w in wids.values) w.barrierOk = false
        }
    }

    /** W3: a [VirtualMachineError] from foreign code always goes on; any other throwable (a foreign CE included) is its failure. */
    private fun failed(e: Throwable) {
        if (e is VirtualMachineError) throw e
        workerError(e)
    }

    private fun workerError(e: Throwable) {
        val name = e::class.simpleName ?: "Exception"
        val held = limiter.admit("worker-error:$name") ?: return
        log("CRP ${deps.serverId} tx worker error $name" + if (held > 0) " repeated=$held" else "")
    }

    private fun nextDeadlineIn(): Long? {
        if (!txUp) return null
        var due = Long.MAX_VALUE
        for (w in wids.values) {
            if (w.st == St.CATCHING) due = minOf(due, releaseAt(w))
            if (w.ackDirty && w.wire != null) due = minOf(due, w.ackRetryAt)
        }
        return if (due == Long.MAX_VALUE) null else due - deps.clock()
    }

    /** RKCTb-5: an ACK the link threw on goes again in the next turn, so a full daemon window never waits for a piece that cannot come. */
    private fun retryAcks() {
        val now = deps.clock()
        for (w in wids.values) if (w.ackDirty && w.wire != null && now >= w.ackRetryAt) ack(w, w.maxO)
    }

    /**
     * R6: 1.5 s of quiet after a piece without `more`, or 1.5 s of silence after the SUB; never later than [TxLimits.WAVE_STALL_MS]
     * after the SUB. Silence after the SUB is silence of the wave's stream (P5, [lastWavePieceAt]): over a slow link the wid's first
     * piece queues behind the pieces of the wids before it, so "nothing came for this wid" freed a slot every 1.5 s, all 51 wids were
     * SUBscribed within seconds and crd's queue overflowed (`conn-overflow type=TX` at 1 Mbit/s with incompressible backlogs).
     */
    private fun releaseAt(w: W): Long {
        val quiet = when {
            w.gotPiece && w.lastMore -> Long.MAX_VALUE
            w.gotPiece -> w.lastActAt + TxLimits.QUIET_MS
            else -> maxOf(w.lastActAt, lastWavePieceAt) + TxLimits.QUIET_MS
        }
        return minOf(quiet, w.subAt + TxLimits.WAVE_STALL_MS)
    }

    private fun releaseDue() {
        val now = deps.clock()
        for (w in wids.values) if (w.st == St.CATCHING && now >= releaseAt(w)) w.st = St.SUBBED
    }

    private suspend fun handle(op: Op) {
        when (op) {
            is Op.Up -> onUpOp(op.up)
            is Op.Down -> onDownOp(op.down)
            is Op.Piece -> onPiece(op.attempt, op.f)
            is Op.Refused -> onRefused(op.attempt, op.f)
            is Op.Watch -> onWatch(op)
            is Op.Unwatch -> onUnwatch(op.sessionId)
            is Op.SubBarrier -> if (op.attempt == attempt) for (wire in op.wires) held[wire]?.barrierOk = true
            Op.Close -> {}
        }
    }

    private fun resetAttemptState() {
        held.clear()
        for (w in wids.values) {
            w.wire = null
            w.asm.drop(); w.partial = false
            w.barrierOk = false; w.firstAfterSub = false; w.expectedO = -1; w.maxO = -1; w.ackDirty = false; w.pendingReset = false; w.pendingWire = 0
            w.gotPiece = false; w.lastMore = false
            if (w.life || (w.st == St.FALLBACK && w.cause == "limit" && !isBad(w))) continue
            // a uuid that went bad while no SUB was held (a rotation before Up) is reported like any other `invalid` (RKCTb-4)
            if (isBad(w)) toFallback(w, "invalid", strike = false) else w.st = St.WAITING
        }
    }

    private suspend fun onUpOp(up: CrpStreamUp) {
        // RACTc-3: a worker that died (a VirtualMachineError) left its SUBs of this attempt on the daemon: UNSUB them before the
        // state goes, so a reopen on the same attempt never holds a second window per session on the daemon
        if (up.attempt == attempt && held.isNotEmpty()) {
            val orphans = held.keys.toList()
            held.clear()
            for (wire in orphans) unsubQuietly(up.link, wire)
        }
        attempt = up.attempt
        link = up.link
        resetAttemptState()
        if (CrpSt.TX !in up.feats) {
            txUp = false
            val held = limiter.admit("not-offered")
            if (held != null) log("CRP ${deps.serverId} tx not-offered")
            return
        }
        gzip = CrpSt.GZIP in up.feats
        txUp = true
        say { it.onTxUp(deps.serverId, up.attempt) }
        // a new connection counts again from the first wid in order: what does not fit goes to the poll
        var used = 0
        for (w in ordered()) {
            if (w.st != St.WAITING) continue
            if (used >= TxLimits.WIDS_PER_CONN) { toFallback(w, "limit", strike = false); continue }
            used++
        }
    }

    private fun onDownOp(d: CrpStreamDown) {
        if (d.attempt == attempt) {
            txUp = false
            link = null
            resetAttemptState()
        }
        say { it.onTxDown(deps.serverId, d.attempt, d.cause, d.end) }
    }

    /** N1: the wire form `<sessionId>.<gen>` must pass the daemon's rule for every gen, and the uuid its own. */
    private fun isBad(w: W) = !WID_RE.matches(w.sessionId + "." + MAX_GEN) || !UUID_RE.matches(w.uuid)

    private fun ordered(): List<W> = wids.values.sortedBy { it.seq }

    /** V2: the listener of THIS open, read under the lock, called outside it. */
    private inline fun say(f: (CrpTxListener) -> Unit) {
        val l = synchronized(lock) { if (open && openGen == workerGen) listener else null } ?: return
        try {
            f(l)
        } catch (e: Throwable) {
            failed(e) // W3: a non-suspend callback; a CancellationException from it is its failure, not our cancellation
        }
    }

    // ---- watch / unwatch ----

    private suspend fun onWatch(op: Op.Watch) {
        val old = wids[op.sessionId]
        if (old != null) {
            // R8: the same watch on a live wid sends nothing; RK2c-9: its offset (and cwd) are the newest registration's — a
            // re-registration of the same id hands CT a new stream, and the next SUB must read that one, never the disposed one
            if (old.uuid == op.uuid) { old.cwd = op.cwd; old.offset = op.offset; return }
            old.uuid = op.uuid; old.cwd = op.cwd; old.offset = op.offset
            if (old.st == St.FALLBACK && old.cause == "invalid" && !old.life && !isBad(old)) { old.st = St.WAITING; old.cause = "" }
            if (old.wire == null) {
                // not SUBscribed now: its next SUB carries the new uuid — unless that uuid is one the daemon refuses (N1, RTCTc-3)
                if (isBad(old) && old.st != St.FALLBACK) toFallback(old, "invalid", strike = false)
                return
            }
            // a UUID rotation (KK-16): UNSUB of the held wid, SUB of a new one; the place in the order stays (R6), the line goes (N3)
            old.pendingReset = false
            rotate(old, ownOff = null)
            return
        }
        val w = W(op.sessionId, nextSeq++, op.uuid, op.cwd, op.offset, CrpLogLimiter(deps.clock))
        wids[op.sessionId] = w
        when {
            isBad(w) -> toFallback(w, "invalid", strike = false)
            deps.keyStrikes.isOff(deps.serverId, CrpSt.TX, op.sessionId) -> { w.life = true; toFallback(w, "refused", strike = false) }
            wids.values.count { it.st != St.FALLBACK } > TxLimits.WIDS_PER_CONN -> toFallback(w, "limit", strike = false)
        }
    }

    private suspend fun onUnwatch(sessionId: String) {
        val w = wids.remove(sessionId) ?: return
        unsubHeld(w)
    }

    /**
     * UNSUB of the wid [w] holds, if any (V5: whatever the route owner). The wid is forgotten even when the link refuses to build
     * the frame: the caller asked for it to go, and its later pieces are dropped without ACK like those of any wid not held.
     */
    private suspend fun unsubHeld(w: W) {
        val wire = w.wire ?: return
        held.remove(wire)
        w.wire = null
        w.barrierOk = false
        w.ackDirty = false
        val l = link
        if (!txUp || l == null) return
        try {
            l.unsub(CrpSt.TX, buildJsonObject { put("wid", wire) })
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            workerError(e)
        } catch (e: Throwable) {
            failed(e)
        }
    }

    /** UNSUB of [w]'s wid and SUB of a new one in the same turn (V3 2, 4); [ownOff] = CT's own position, null = `offset()`. */
    private suspend fun rotate(w: W, ownOff: Long?) {
        unsubHeld(w)
        w.asm.drop(); w.partial = false; w.pendingWire = 0
        if (isBad(w)) { toFallback(w, "invalid", strike = false); return } // RACT-6: the old SUB is gone, no new one leaves
        try {
            when (sendSub(w, ownOff)) {
                Sub.SENT -> launchBarrier(setOf(w.wire!!))
                Sub.REFUSED, Sub.ENDED -> {}
            }
        } finally {
            // RTCTc-1: an ended attempt or a `sub` that threw leaves no wid: the session waits for the pump (a new wid), never
            // CATCHING/SUBBED without a SUB and without a fallback
            if (w.wire == null && w.st != St.FALLBACK) w.st = St.WAITING
        }
    }

    /** An UNSUB whose own failure changes nothing (RACTc-3, RACTc-5): the wid is not held any more either way. */
    private suspend fun unsubQuietly(l: CrpStreamLink, wire: String) {
        try {
            l.unsub(CrpSt.TX, buildJsonObject { put("wid", wire) })
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
        } catch (e: Throwable) {
            if (e is VirtualMachineError) throw e
        }
    }

    private fun enqueueTo(q: Channel<Op>, gen: Long, op: Op) { synchronized(lock) { if (open && openGen == gen) q.trySend(op) } }

    // ---- SUB waves ----

    /** The wave pump: frees due slots happened before; now starts the next wids in the order of their first `watch()`. */
    private suspend fun pump() {
        if (link == null || !txUp) return
        promoteLimited()
        var free = TxLimits.WAVE_K - wids.values.count { it.st == St.CATCHING }
        if (free <= 0) return
        val started = LinkedHashSet<String>()
        try {
            for (w in ordered()) {
                if (free <= 0) break
                if (w.st != St.WAITING) continue
                when (sendSub(w, ownOff = null)) {
                    Sub.SENT -> { w.st = St.CATCHING; started += w.wire!!; free-- }
                    Sub.REFUSED -> continue // that wid is on the poll; the ones behind it go on (RKCT-4)
                    Sub.ENDED -> break
                }
            }
        } finally {
            // the SUBs that left get their line and their barrier even when a later `sub` threw (RKCTb-6)
            if (started.isNotEmpty()) {
                log("CRP ${deps.serverId} tx sub n=${started.size}")
                launchBarrier(started)
            }
        }
    }

    /** A `limit` fallback comes back when one of the connection's slots is free again (KCH-10). */
    private fun promoteLimited() {
        var used = wids.values.count { it.st != St.FALLBACK }
        if (used >= TxLimits.WIDS_PER_CONN) return
        for (w in ordered()) {
            if (used >= TxLimits.WIDS_PER_CONN) break
            if (w.st == St.FALLBACK && w.cause == "limit" && !w.life) { w.st = St.WAITING; w.cause = ""; used++ }
        }
    }

    /** The barrier goes back only to the queue of the open that asked for it, and names the wids it covers (RACT-3). */
    private fun launchBarrier(wires: Set<String>) {
        val l = link ?: return
        val q = workerQueue ?: return
        val at = attempt
        val gen = workerGen
        deps.scope.launch(deps.io) {
            val ok = try {
                l.barrier()
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive(); false
            } catch (e: Throwable) {
                if (e is VirtualMachineError) throw e
                false
            }
            if (ok) enqueueTo(q, gen, Op.SubBarrier(at, wires))
        }
    }

    /**
     * Sends a SUB of [w] under a new wid. Its state changes only once the link took the frame: [Sub.REFUSED] = the link refused to
     * build it or `offset()` failed ([w] is on the poll, no strike); [Sub.ENDED] = the attempt ended (nothing was sent).
     */
    private suspend fun sendSub(w: W, ownOff: Long?): Sub {
        val l = link ?: return Sub.ENDED
        val off = ownOff ?: try {
            w.offset().let { if (it <= 0L) -1L else it }
        } catch (e: Throwable) {
            failed(e)
            toFallback(w, "invalid", strike = false)
            return Sub.REFUSED
        }
        val enc = if (gzip) "gzip" else "none"
        val wire = w.sessionId + "." + (++nextGen).toString(36) // never the same wid twice, not even after a refusal
        val hdr = buildJsonObject {
            put("wid", wire); put("uuid", w.uuid); put("cwd", w.cwd); put("off", off); put("enc", enc)
        }
        val sent = try {
            l.sub(CrpSt.TX, hdr)
        } catch (_: CrpStreamInvalid) {
            toFallback(w, "invalid", strike = false)
            return Sub.REFUSED
        } catch (e: Throwable) {
            // RACTc-5 (defence in depth, dodatek 4 §0.4): any other throwable leaves it open whether the SUB left — UNSUB that
            // wid at once (an UNSUB of a wid the daemon never saw is nothing to it). RK2c-2 (dodatek B2bc-5 §1.3): the contract lets
            // a CancellationException come also AFTER the started pair, so our own cancellation UNSUBs too — under NonCancellable
            // (else the UNSUB would end at its first suspension) and bounded, so a link that never answers cannot hold a release
            if (e !is VirtualMachineError) withContext(NonCancellable) { withTimeoutOrNull(TxLimits.UNSUB_ON_CANCEL_MS) { unsubQuietly(l, wire) } }
            throw e
        }
        if (!sent) return Sub.ENDED
        w.wire = wire
        held[wire] = w
        w.enc = enc
        w.barrierOk = false
        w.firstAfterSub = true
        w.gotPiece = false
        w.lastMore = false
        w.expectedO = -1
        w.maxO = -1
        w.ackDirty = false
        w.subAt = deps.clock()
        w.lastActAt = w.subAt
        return Sub.SENT
    }

    // ---- pieces ----

    private suspend fun onPiece(at: Long, f: CrpFrame) {
        if (at != attempt || !txUp) return
        val w = f.str("wid")?.let { held[it] }
        if (w == null) { dropUnheld(); return } // V3 3: a wid this source does not hold: no ACK
        // RA2c-2: the held wid carries the uuid of its SUB; another `u` breaks the receive rules (KCH-11). Dropping it without ACK
        // would freeze the wid's window on the daemon while `active()` stays true: UNSUB + poll instead, no ACK, nothing delivered
        if (f.str("u") != w.uuid) { fallback(w, "invalid"); return }
        val fo = f.int("f"); val oo = f.int("o")
        if (fo == null || oo == null) { fallback(w, "invalid"); return }
        val data = when (val r = TxPieceCheck.check(fo, oo, f.str("enc"), w.enc, f.blob)) {
            is TxPieceCheck.Result.Ok -> r.data
            is TxPieceCheck.Result.Bad -> { fallback(w, "invalid"); return }
        }
        stats.pieces++
        w.lastActAt = deps.clock()
        val more = f.bool("more") == true
        if (!w.gotPiece || w.lastMore || more) lastWavePieceAt = w.lastActAt
        w.gotPiece = true
        w.lastMore = more
        val wire = f.blob?.size ?: 0
        val reset = f.bool("reset") == true
        val rebase = reset && w.maxO > 0 // V3 4: the daemon went back to a new base after this SUB already acknowledged something
        if (reset || w.firstAfterSub) { // the unfinished line belongs to a read that is gone: no fallback (R8)
            w.asm.drop(); w.partial = false; w.expectedO = -1
            if (reset) { w.pendingReset = true; stats.resets++ }
        } else if (fo != w.expectedO) {
            fallback(w, "broken"); return
        }
        w.firstAfterSub = false
        w.expectedO = oo
        w.pendingWire += wire
        ack(w, oo) // before the delivery and never held back (R7, R8)
        when (val r = w.asm.feed(fo, data)) {
            is TxLineAssembler.Out.Nothing -> {}
            is TxLineAssembler.Out.Oversize -> { fallback(w, "oversize"); return }
            is TxLineAssembler.Out.Lines -> deliver(w, r)
        }
        if (rebase) {
            // the whole lines of this piece left (with `reset`); the window of this wid is a mess (T1): a new wid from CT's own
            // position, the end of the last whole line; a `reset` that did not leave yet rides the first delta of the new wid
            val pos = if (w.asm.hasPartial) w.asm.partialFrom else oo
            rotate(w, ownOff = pos)
            return
        }
        if (w.asm.hasPartial) {
            // KCH-9 is the age of the unfinished LINE: a piece that ended one line and began the next starts the clock again
            // `partialSince` before `partial`: `active()` on another thread never pairs the new flag with the old line's age (RKCTb-3)
            if (!w.partial || w.partialFrom != w.asm.partialFrom) { w.partialSince = deps.clock(); w.partialFrom = w.asm.partialFrom; w.partial = true }
            if (w.asm.partialBytes > stats.peakPartialBytes) stats.peakPartialBytes = w.asm.partialBytes
        } else {
            w.partial = false
        }
    }

    private fun dropUnheld() {
        stats.unheld++
        val held = limiter.admit("unheld") ?: return
        log("CRP ${deps.serverId} tx dropped piece of a wid not held" + if (held > 0) " repeated=$held" else "")
    }

    /** R8: the value of the held wid is the maximum `o` of every piece of it received, dropped ones included. */
    private fun ack(w: W, o: Long) {
        val wire = w.wire ?: return
        if (o > w.maxO) w.maxO = o
        try {
            link?.ack(null, mapOf(wire to w.maxO))
            w.ackDirty = false
        } catch (e: Throwable) {
            // the piece is still taken: its bytes go on; the next piece's ACK, or a turn after the retry time, sends the maximum (RKCTb-5)
            w.ackDirty = true
            w.ackRetryAt = deps.clock() + TxLimits.ACK_RETRY_MS
            failed(e)
        }
    }

    private fun deliver(w: W, r: TxLineAssembler.Out.Lines) {
        val reset = w.pendingReset
        val wire = w.pendingWire
        w.pendingReset = false
        w.pendingWire = 0
        val s = synchronized(lock) { if (open && openGen == workerGen) sink else null } ?: return
        val ok = try {
            s.onDelta(deps.serverId, TxRoute(TxVia.CRP, attempt), w.sessionId, w.uuid, r.f, r.o, r.bytes, reset, wire)
        } catch (e: Throwable) {
            failed(e) // W3: as in `say`
            false
        }
        stats.deltas++
        if (!ok) stats.dropped++
    }

    // ---- ERR ----

    private fun onRefused(at: Long, f: CrpFrame) {
        if (at != attempt || !txUp) return
        val re = f.str("re")
        if (re != "SUB") {
            // crd 0.2.0 never sends these for tx; after a daemon upgrade the line says what came (RKCT-11)
            // W8: the key is a fixed class, never the daemon's word (that goes into the line only)
            val held = limiter.admit("err:" + if (re == "UNSUB" || re == "ACK") re else "other")
            if (held != null) log("CRP ${deps.serverId} tx err re=${CrpLog.word(re)} code=${CrpLog.word(f.str("code"))}" + if (held > 0) " repeated=$held" else "")
            return
        }
        // the ERR names exactly one SUB (V3 1): one of a wid this source no longer holds is no verdict of anything
        val w = f.str("wid")?.let { held[it] } ?: return
        if (f.str("code") == "E_BUSY") toFallback(w, "busy", strike = false) else toFallback(w, "refused", strike = true)
    }

    // ---- fallback ----

    /** A wid goes to the poll and the daemon stops watching it (KCH-10); a strike counts toward `forLife`. */
    private suspend fun fallback(w: W, cause: String) {
        unsubHeld(w)
        toFallback(w, cause, strike = true)
    }

    private fun toFallback(w: W, cause: String, strike: Boolean) {
        w.wire?.let { held.remove(it) }
        w.wire = null
        if (w.st == St.FALLBACK && w.cause == cause) return
        w.st = St.FALLBACK
        w.cause = cause
        w.asm.drop(); w.partial = false; w.barrierOk = false; w.maxO = -1; w.ackDirty = false
        val forLife = w.life || (strike && deps.keyStrikes.strike(deps.serverId, CrpSt.TX, w.sessionId, deps.clock()))
        w.life = forLife
        val held = w.fallbackLog.admit("fallback:$cause")
        if (held != null) log("CRP ${deps.serverId} tx fallback wid=${w.sessionId} cause=$cause" + if (held > 0) " repeated=$held" else "")
        say { it.onWidFallback(deps.serverId, w.sessionId, cause, forLife) }
    }

    // ---- close ----

    private suspend fun shutdown() {
        for (w in ordered()) unsubHeld(w)
        wids.clear()
        held.clear()
        txUp = false
        link = null
    }

    private companion object {
        val WID_RE = Regex("^[A-Za-z0-9._-]{1,128}$")
        val UUID_RE = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
        /** The longest gen a wire wid can carry. */
        val MAX_GEN: String = Long.MAX_VALUE.toString(36)
    }
}
