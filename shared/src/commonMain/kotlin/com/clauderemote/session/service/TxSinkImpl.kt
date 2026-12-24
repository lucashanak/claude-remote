package com.clauderemote.session.service

import com.clauderemote.session.service.crp.conn.CrpLogLimiter
import com.clauderemote.session.service.crp.tx.TxSourceStats
import com.clauderemote.session.transcript.TranscriptStream
import com.clauderemote.util.DataMeter
import com.clauderemote.util.isoToEpochMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * S3 / S5: the one door deltas of a server's transcripts go through, whatever path produced them (R7, R9). `onDelta` never
 * blocks: it checks the route token against the owner ([TxOwner.accepts]: owner + generation, else dropped), puts the delta
 * into a bounded per-server queue ([QUEUE_MAX_BYTES]; every delta costs at least [ITEM_MIN_COST], RACS-5) and returns; one
 * worker per server hands the lines to the stream with today's 5 s bound ([PUSH_BOUND_MS]) so one stuck stream delays only the
 * queue of its own server, as the streamd reader always did. A push that hits the bound drops the deltas of that session that
 * already wait in the queue (the safety poll reads them anyway, RACS-6). A delta the queue cannot take is dropped and counted —
 * the safety poll reads it (parity with the 5 s timeout). The owner is asked again at delivery: a delta queued before a
 * hand-over is not delivered after it (one path per session).
 */
internal class TxSinkImpl(
    private val scope: CoroutineScope,
    private val ownerOf: (serverId: String) -> TxOwner?,
    private val streamOf: (sessionId: String) -> TranscriptStream?,
    private val log: (String) -> Unit,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    private val queueMaxBytes: Int = QUEUE_MAX_BYTES,
    private val pushBoundMs: Long = PUSH_BOUND_MS,
    /** How often an idle worker writes a stats window that is over (S5: no window waits for the next delta). */
    private val statsTickMs: Long = TxStats.WINDOW_MS,
    /**
     * The server [sessionId]'s tab belongs to (RACSb-6): a delta goes only into a stream of the server it came from, so a daemon
     * of one box never writes into a session of another; no tab = dropped. null = a caller with one server (tests).
     */
    private val serverOf: ((sessionId: String) -> String?)? = null,
    /** CT's counters of a server (TX-5): they ride the `tx stats` line of the CRP route; null = none (tests, no CRP). */
    private val ctStats: (serverId: String) -> TxSourceStats? = { null },
) : TranscriptSink {
    private class Item(
        val route: TxRoute, val sessionId: String, val u: String, val f: Long, val o: Long, val bytes: ByteArray,
        val reset: Boolean, val wire: Int, val cost: Int, val seq: Long,
    )

    private class ServerQueue {
        val channel = Channel<Item>(Channel.UNLIMITED)
        /** The cost of what waits in [channel]: every way out of the queue gives back exactly what the way in added (RTCS-2). */
        val bytes = AtomicInteger()
        val seq = AtomicLong()
        /** session → the highest seq queued when a push of it hit the bound: its items up to that seq are dropped unseen. */
        val skipUpTo = ConcurrentHashMap<String, Long>()
    }

    /** Tests: told of every delta the sink accepted into its queue (route, session). */
    @Volatile internal var onAccepted: ((TxRoute, String) -> Unit)? = null
    /** Tests: told of every delta the worker took out of the queue, before it is delivered or dropped (route, session). */
    @Volatile internal var onDequeued: ((TxRoute, String) -> Unit)? = null

    private val queues = ConcurrentHashMap<String, ServerQueue>()
    private val stats = ConcurrentHashMap<String, TxStats>()
    /** RK2c-3: the sink's own lines go through a limiter with fixed keys (per server, class), like every line of CT and K. */
    private val limiter = CrpLogLimiter(clock)

    private fun statsOf(serverId: String, via: TxVia): TxStats =
        stats.computeIfAbsent("$serverId/${via.name}") {
            TxStats(serverId, if (via == TxVia.CRP) "crp" else "streamd", clock, log, ct = if (via == TxVia.CRP) { { ctStats(serverId) } } else null)
        }

    /** Tests: the cost of what waits in [serverId]'s queue now. */
    internal fun queuedCost(serverId: String): Int = queues[serverId]?.bytes?.get() ?: 0

    override fun onDelta(
        serverId: String, route: TxRoute, sessionId: String, u: String,
        f: Long, o: Long, bytes: ByteArray, reset: Boolean, wireBytes: Int,
    ): Boolean {
        DataMeter.addTranscript(wireBytes)
        val st = statsOf(serverId, route.via)
        val owner = ownerOf(serverId)
        if (owner == null || !owner.accepts(route)) { st.dropped(); return false }
        // an empty range carries nothing to deliver: never queued (RACS-5), not a loss either
        if (f >= 0 && o <= f) return false
        // a known range is the file bytes [f, o) (TranscriptSink, R7): every producer keeps o - f = size (streamd's chunk, CT's
        // whole lines); one that does not would move the stream's offset where no byte came from (RACSb-5): dropped, counted
        if (f >= 0 && o - f != bytes.size.toLong()) { st.dropped(); return false }
        val q = queueOf(serverId)
        val cost = maxOf(bytes.size, ITEM_MIN_COST)
        // bounded: a delta that would overflow a non-empty queue is dropped (a lone big delta always fits an empty one)
        val before = q.bytes.getAndAdd(cost)
        if (before > 0 && before + cost > queueMaxBytes) {
            q.bytes.addAndGet(-cost)
            st.dropped()
            return false
        }
        if (q.channel.trySend(Item(route, sessionId, u, f, o, bytes, reset, wireBytes, cost, q.seq.incrementAndGet())).isFailure) {
            q.bytes.addAndGet(-cost)
            st.dropped()
            return false
        }
        onAccepted?.invoke(route, sessionId)
        return true
    }

    /** One queue and one worker per server; the worker starts only for the queue that won the map (RACS-7). */
    private fun queueOf(serverId: String): ServerQueue {
        queues[serverId]?.let { return it }
        val fresh = ServerQueue()
        val won = queues.putIfAbsent(serverId, fresh) ?: fresh
        if (won === fresh) startWorker(serverId, fresh)
        return won
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun startWorker(serverId: String, q: ServerQueue) {
        scope.launch {
            while (true) {
                // select, not withTimeout around receive: an element handed over as the timer fires is never lost (V1)
                val item = select<Item?> {
                    q.channel.onReceive { it }
                    onTimeout(statsTickMs) { null }
                }
                if (item == null) { tickStats(serverId); continue }
                q.bytes.addAndGet(-item.cost)
                onDequeued?.invoke(item.route, item.sessionId)
                val skip = q.skipUpTo[item.sessionId]
                if (skip != null && item.seq <= skip) { statsOf(serverId, item.route.via).dropped(); continue }
                // RACSc-3: one delta that throws never ends the server's worker (its queue would stay, accepting into nothing)
                try {
                    deliver(serverId, q, item)
                } catch (e: CancellationException) {
                    if (!currentCoroutineContext().isActive) throw e
                    workerError(serverId, item, e)
                } catch (e: Throwable) {
                    if (e is VirtualMachineError) throw e
                    workerError(serverId, item, e)
                }
            }
        }
    }

    /** A delivery that threw: dropped and counted (the safety poll reads it), one line without content, at most one a minute per class. */
    private fun workerError(serverId: String, item: Item, e: Throwable) {
        statsOf(serverId, item.route.via).dropped()
        val name = e::class.simpleName ?: "Throwable"
        val held = limiter.admit("$serverId/sink-error/$name") ?: return
        log("tx sink worker of $serverId: $name on a delivery, the delta is dropped (the safety poll reads it)" + repeated(held))
    }

    private fun repeated(held: Int) = if (held > 0) " repeated=$held" else ""

    private suspend fun deliver(serverId: String, q: ServerQueue, item: Item) {
        val st = statsOf(serverId, item.route.via)
        val owner = ownerOf(serverId)
        if (owner == null || !owner.accepts(item.route)) { st.dropped(); return }
        if (serverOf != null && serverOf.invoke(item.sessionId) != serverId) { st.dropped(); return }
        // a session without a stream (closed meanwhile) is a dropped delta too (RKCSb-5)
        val stream = streamOf(item.sessionId) ?: run { st.dropped(); return }
        // RACSb-5 (rest): a range with an unknown start (`f` < 0, a pre-v4 streamd or a forged frame) may not move the offset to
        // where no byte came from: an end below 0 or beyond the stream's offset + the bytes is dropped. An end at or below the
        // offset (rotation, truncation of a pre-v4 streamd) and an offset of 0 (pushLines drops it itself) keep the lenient rule.
        if (item.f < 0) {
            val have = stream.offsetFor(item.u)
            if (item.o < 0 || (have > 0 && item.o - item.bytes.size > have)) {
                st.dropped()
                val held = limiter.admit("$serverId/sink-unknown-start")
                if (held != null) log("tx delta of ${item.sessionId} dropped: an unknown start with an end beyond the stream's offset" + repeated(held))
                return
            }
        }
        val lines = String(item.bytes, Charsets.UTF_8).lineSequence().filter { it.isNotBlank() }.toList()
        // Bounded: pushLines waits on the stream's pollMutex, which a slow safety poll can hold across a timeout-less SSH
        // read — an unbounded wait would head-of-line-block every session of the server (and, for streamd, starve the
        // heartbeat into a false watchdog kill). A dropped push is backfilled by that same safety poll.
        // `f` < 0 = unknown: null, the stream's lenient pre-v4 rule (a -1 would act the same; null keeps the log line exact).
        val done = withTimeoutOrNull(pushBoundMs) { stream.pushLines(item.u, lines, item.o, item.f.takeIf { it >= 0 }) }
        if (done == null) {
            // what of this session already waits behind it would wait the bound once more each: drop it unseen (RACS-6)
            q.skipUpTo[item.sessionId] = q.seq.get()
            st.dropped()
            // the path goes on past these bytes, so nothing but a poll brings them: soon, not at the safety cadence
            stream.requestPoll()
            log(if (item.route.via == TxVia.STREAMD) "streamd push timed out for ${item.sessionId} (safety poll will backfill)"
                else "crp tx push timed out for ${item.sessionId} (safety poll will backfill)")
            return
        }
        q.skipUpTo.remove(item.sessionId)
        st.delivered(item.bytes.size, item.wire, item.reset, lagMs(lines.lastOrNull()))
    }

    /** Receive minus the line's own write time; no skew correction, includes the time the line took to be generated (KCK-15). */
    private fun lagMs(lastLine: String?): Long? {
        val ts = lastLine?.let { TIMESTAMP.find(it)?.groupValues?.get(1) } ?: return null
        return isoToEpochMillis(ts)?.let { (wallClock() - it).coerceAtLeast(0) }
    }

    /** The worker's idle tick: write [serverId]'s windows that are over. */
    private fun tickStats(serverId: String) {
        stats.forEach { (k, v) -> if (k.startsWith("$serverId/")) v.tickIdle() }
    }

    /** Emit what each route has counted so far (tests; in production the worker's idle tick writes a window that is over). */
    fun flushStats() { stats.values.forEach { it.emit() } }

    companion object {
        /** Per-server queue bound (S3). */
        const val QUEUE_MAX_BYTES = 4 * 1024 * 1024
        /** What a queued delta costs at least, whatever its size: an empty or tiny delta never escapes the bound (RACS-5). */
        const val ITEM_MIN_COST = 256
        /** The bound of a hand-over of one delta to its stream (today's 5 s). */
        const val PUSH_BOUND_MS = 5_000L
        /** `f` of a delta whose start offset is unknown (a pre-v4 streamd sends none): the stream then applies the lenient pre-v4 rule. */
        const val F_UNKNOWN = -1L
        private val TIMESTAMP = Regex("\"timestamp\"\\s*:\\s*\"([^\"]+)\"")
    }
}

/**
 * S5: `tx stats server=<id> route=<crp|streamd> deltas= bytes= wire= dropped= reset= lag_p50= lag_p95=` — one line per server and
 * route per [WINDOW_MS], the same shape for both paths so the streamd baseline exists from the day of the build. Written when the
 * window is over: at the route's next event, or by its server worker's idle tick (CS9); a window that counted nothing writes
 * nothing. Counts and milliseconds only: never a timestamp, cwd, path, uuid or line (KCT-19). The line is built under this
 * object's monitor and written after it (RKCSb-4: the logger may block or take locks of its own).
 */
internal class TxStats(
    private val serverId: String,
    private val route: String,
    private val clock: () -> Long,
    private val log: (String) -> Unit,
    /**
     * TX-5: CT's counters of the server (CRP route only): the line gets ` unheld= pieces= ct_resets=` (what CT counted since the
     * previous line of this route, so nothing is lost between lines) and ` peak_partial=` (CT's largest unfinished line so far).
     */
    private val ct: (() -> TxSourceStats?)? = null,
) {
    private var ctUnheld = 0L; private var ctPieces = 0L; private var ctResets = 0L
    private var windowStart = -1L
    private var deltas = 0; private var bytes = 0L; private var wire = 0L; private var dropped = 0; private var resets = 0
    private val lags = ArrayList<Long>()

    fun delivered(n: Int, wireBytes: Int, reset: Boolean, lagMs: Long?) {
        val c = ctNow()
        write(synchronized(this) {
            deltas++; bytes += n; wire += wireBytes
            if (reset) resets++
            if (lagMs != null) lags += lagMs
            tick(c)
        })
    }

    fun dropped() { val c = ctNow(); write(synchronized(this) { dropped++; tick(c) }) }

    /** RK2c-7: CT's counters are read BEFORE the monitor — the injected lambda never runs under it. */
    private fun ctNow(): TxSourceStats? = ct?.invoke()

    /** Under the monitor: the line of a window that is over, else null. */
    private fun tick(c: TxSourceStats?): String? {
        val now = clock()
        if (windowStart < 0) { windowStart = now; return null }
        return if (now - windowStart >= WINDOW_MS) emitLocked(now, c) else null
    }

    fun emit() { val c = ctNow(); write(synchronized(this) { emitLocked(clock(), c) }) }

    /** Without an event: write the window if it is over (the worker's idle tick). */
    fun tickIdle() {
        val c = ctNow()
        write(synchronized(this) { val now = clock(); if (windowStart >= 0 && now - windowStart >= WINDOW_MS) emitLocked(now, c) else null })
    }

    /** Outside the monitor. */
    private fun write(line: String?) { if (line != null) log(line) }

    /** Under the monitor: closes the window and gives back its line (null = it counted nothing); [snap] = CT's counters, read before the monitor. */
    private fun emitLocked(now: Long, snap: TxSourceStats?): String? {
        if (deltas == 0 && dropped == 0) { windowStart = now; return null }
        val sorted = lags.sorted()
        fun pct(p: Int): String = if (sorted.isEmpty()) "-" else sorted[((sorted.size - 1) * p) / 100].toString()
        var line = "tx stats server=$serverId route=$route deltas=$deltas bytes=$bytes wire=$wire dropped=$dropped reset=$resets lag_p50=${pct(50)} lag_p95=${pct(95)}"
        snap?.let { c ->
            val unheld = c.unheld; val pieces = c.pieces; val resetsCt = c.resets
            line += " unheld=${unheld - ctUnheld} pieces=${pieces - ctPieces} ct_resets=${resetsCt - ctResets} peak_partial=${c.peakPartialBytes}"
            ctUnheld = unheld; ctPieces = pieces; ctResets = resetsCt
        }
        deltas = 0; bytes = 0; wire = 0; dropped = 0; resets = 0; lags.clear()
        windowStart = now
        return line
    }

    companion object { const val WINDOW_MS = 60_000L }
}
