package com.clauderemote.session.service.crp.conn

import com.clauderemote.session.service.crp.codec.CrpCodec
import com.clauderemote.session.service.crp.codec.CrpJson
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpProtoError
import com.clauderemote.session.service.crp.codec.CrpInOnce
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.input.InOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * One established connection (after WELCOME) as the RPC layer sees it. RPC ids are unique within the link only
 * (B0-spec §2.5, §6.1): a result is routed only to a caller of the link it arrived on, so nothing of a lost connection
 * ever reaches a caller of the next one; when the link ends every waiting caller sees its channel closed (`IO`).
 */
internal class CrpLink internal constructor(
    val attempt: Long,
    val proto: Int,
    /** Features of WELCOME that this client also offered: nothing else may be used (§2.3). */
    val feats: List<String>,
    val maxFrame: Int,
    private val writer: CrpWriter,
    /** The connection's scope: a frame is written there, so a caller that gives up never stops it half-way. */
    private val scope: CoroutineScope,
    /** The daemon's clock now: `WELCOME.now` + the time since ([com.clauderemote.util.Stopwatch]: a suspend counts); null = the WELCOME had none (no [input] then). */
    private val daemonNow: (() -> Long)? = null,
    /** What this device called itself in the HELLO. */
    val dev: String = "",
    blameless: Boolean = false,
) {
    /** The end of this connection says nothing against crd over SSH: it did not run there ([CrpPipe.direct]), or we end it ourselves. */
    @Volatile var blameless: Boolean = blameless
        internal set

    private val ids = AtomicLong(0)
    private val pending = HashMap<Long, Channel<CrpFrame>>()
    private var ended = false

    /** A frame on its way to the writer; [started] = its first piece was handed to the pipe. */
    private class Send {
        @Volatile var started = false
        var job: Job? = null
    }

    private val sends = HashSet<Send>()

    /** The daemon's clock now, null when the WELCOME had none (`exp` of an input). */
    internal fun daemonTime(): Long? = daemonNow?.invoke()

    fun nextId(): Long = ids.incrementAndGet()

    /** A channel for the frames of RPC [id]; null when the link has already ended. */
    fun register(id: Long): Channel<CrpFrame>? = synchronized(pending) {
        if (ended) null else Channel<CrpFrame>(Channel.UNLIMITED).also { pending[id] = it }
    }

    fun unregister(id: Long) {
        synchronized(pending) { pending.remove(id) }?.close()
    }

    /** RPCs still waiting for their result and INs still waiting for their INACK. */
    fun inFlight(): Int = synchronized(pending) { pending.size + inputs.size }

    val isEnded: Boolean get() = synchronized(pending) { ended }

    /** Hand an RPCPART/RPCRES to its caller; a frame for an id nobody waits for (late, after a timeout) is dropped. */
    internal fun route(id: Long, frame: CrpFrame): Boolean {
        val ch = synchronized(pending) { pending[id] } ?: return false
        return ch.trySend(frame).isSuccess
    }

    /**
     * The connection ended: every waiting caller's channel is closed, and a frame still waiting for its turn is given
     * up at once — its caller gets [CrpNotSent] (`NOT_UP`) instead of waiting behind a write that may never return.
     */
    internal fun end() {
        val unanswered: List<CompletableDeferred<InOutcome>>
        val (all, writing) = synchronized(pending) {
            ended = true
            unanswered = inputs.values.toList()
            inputs.clear()
            (pending.values.toList() to sends.toList()).also { pending.clear() }
        }
        all.forEach { it.close() }
        unanswered.forEach { it.complete(InOutcome.Unknown("conn-end")) } // R10: no INACK can come any more
        writing.forEach { it.job?.cancel() } // one already being written goes on (NonCancellable) until the pipe closes
    }

    // ---- in.once (batch B6): one IN = one whole message or one Escape, at most once ----

    /** `iseq` is allocated and its frame written under this lock: on the wire it only ever grows (else `dup`). */
    private val inputLock = Mutex()
    private var iseq = 0L
    private val inputs = HashMap<Long, CompletableDeferred<InOutcome>>()

    /**
     * Hand [blob] to the daemon for tmux session [sid] and wait for its INACK, at most [IN_ANSWER_MS] in all. The daemon may refuse
     * it only until `exp` = its clock at this call + [ttlMs]; a frame whose turn on the wire comes later than that is not written at
     * all (refused, `E_IN_EXPIRED`). [InOutcome.NotHanded] = not one byte of it left; anything
     * without a clear answer (the connection ended, no INACK in time, a broken write) is [InOutcome.Unknown]. Never repeated here.
     */
    suspend fun input(sid: String, blob: ByteArray, ttlMs: Long): InOutcome {
        val now = daemonNow ?: return InOutcome.NotHanded
        val exp = now() + ttlMs
        val answer = CompletableDeferred<InOutcome>()
        var seq = 0L
        var handed = false
        try {
            return withTimeoutOrNull(IN_ANSWER_MS) {
                inputLock.withLock {
                    if (now() > exp) return@withTimeoutOrNull InOutcome.Refused(CrpInOnce.EXPIRED)
                    val admitted = synchronized(pending) { if (ended) false else { seq = ++iseq; inputs[seq] = answer; true } }
                    if (!admitted) return@withTimeoutOrNull InOutcome.NotHanded
                    val header = buildJsonObject { put("sid", sid); put("iseq", seq); put("exp", exp) }
                    handed = true
                    try {
                        send(CrpType.IN, header, blob)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: CrpNotSent) {
                        return@withTimeoutOrNull InOutcome.NotHanded
                    } catch (_: Exception) {
                        return@withTimeoutOrNull InOutcome.Unknown("write")
                    }
                }
                answer.await()
            } ?: if (handed) InOutcome.Unknown("timeout") else InOutcome.NotHanded
        } finally {
            synchronized(pending) { inputs.remove(seq) }
        }
    }

    /** An INACK: its IN is found by `iseq` (they may come in another order); false = nobody waits for it (late). */
    internal fun onInputAck(f: CrpFrame): Boolean {
        val waiting = f.int("iseq")?.let { n -> synchronized(pending) { inputs[n] } } ?: return false
        val code = f.str("code")
        return waiting.complete(
            when (f.str("st")) {
                CrpInOnce.APPLIED -> InOutcome.Applied
                CrpInOnce.REFUSED -> InOutcome.Refused(code ?: "")
                CrpInOnce.DUP -> InOutcome.Unknown("dup") // our own mistake: this frame wrote nothing, an earlier one may have
                else -> InOutcome.Unknown(code ?: "st")
            },
        )
    }

    companion object {
        /** R10: without an INACK the result is unknown this long after the call at the latest. */
        const val IN_ANSWER_MS = 25_000L
    }

    /** Frames handed to [send] whose write has not finished (tests: nothing is left behind). */
    internal fun sendsInFlight(): Int = synchronized(pending) { sends.size }

    /**
     * Write one frame. Waiting for it is cancellable (a caller's deadline, dodatek 2 P2 c): cancelled while the frame
     * still waits for its turn at the [CrpWriter], nothing is sent; once it is being written it is finished in the background or
     * ends with the pipe (the liveness closes a pipe whose write side stalls). Throws [CrpNotSent] when not one byte of
     * the frame was handed to the pipe (the link ended first, or the connection's scope is gone — VK-04, VK-05), any
     * other exception when the write failed.
     */
    suspend fun send(type: CrpType, header: JsonObject, blob: ByteArray? = null) {
        val bytes = CrpCodec.encode(type, header, blob)
        val done = CompletableDeferred<Unit>()
        val send = Send()
        // LAZY: nothing of the frame may run before it is registered, so a link that ended meanwhile sends nothing
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                writer.write(bytes) { send.started = true }
                done.complete(Unit)
            } catch (e: Throwable) {
                done.completeExceptionally(
                    when {
                        !send.started -> e as? CrpNotSent ?: CrpNotSent("crp frame given up before it was sent")
                        e is CancellationException -> java.io.IOException("crp write cancelled")
                        else -> e
                    },
                )
            }
        }
        send.job = job
        val admitted = synchronized(pending) { if (ended) false else sends.add(send) }
        if (!admitted) {
            job.cancel()
            throw CrpNotSent("crp link ended before the frame was sent")
        }
        // a scope that is already cancelled never runs the body: the frame was not sent, say so at once (VK-04)
        job.invokeOnCompletion {
            synchronized(pending) { sends.remove(send) }
            done.completeExceptionally(CrpNotSent("crp connection scope gone before the frame was sent")) // no-op once done
        }
        job.start()
        try {
            done.await()
        } catch (e: CancellationException) {
            job.cancel()
            throw e
        }
    }
}

/**
 * The terminals of a server as ONE [CrpConnection] sees them (`term.pty`, batch B7; `CrpTermServer`). No stream handler: the
 * streams' flaps and their switch-off do not touch it. Called from the connection's event loop, except [watching] and [onDown].
 */
internal interface CrpTermPort {
    /** A terminal is on the display (one whose connection is lost too): 5 s ping, quick reconnects, no flaps counted. */
    val watching: Boolean

    /** WELCOME; [link] serves until [onDown], with `term.pty` in its feats or not. */
    fun onUp(link: CrpLink)

    /** TOUT, TSTATE, TINACK. */
    fun onFrame(f: CrpFrame)
    fun onPong(t: Long)

    /** Nothing was received for [CrpConnection.TERM_CHECKING_MS]; once per silence. */
    fun onSilence()

    /** After every attempt, whether it reached Up or not, and when the connection ends for good. Idempotent. */
    fun onDown(end: CrpStreamEnd)
}

/**
 * [CrpStreamLink] of ONE attempt over its [CrpLink] (K0.4). The one place that builds SUB/UNSUB/ACK of the streams, and so the
 * one place that guarantees the daemon never gets a frame it answers with `E_PROTO` — which is a strike for the WHOLE server,
 * RPCs included (KCH-6): every rule is checked before a byte is written, a refused frame throws [CrpStreamInvalid].
 *
 * ACK (R8, KCH-3, KCK-14): per wid the value sent is the maximum of everything given since the wid's last SUB (a tx `sub` and
 * `unsub` both forget it, RAK-1) and never below one already sent within it; everything queued meanwhile goes out as ONE frame
 * per writer turn. Dodatek B2bc-2 V3 bod 5: the forgetting happens under the lock of [ack] and starts a new generation of the
 * wid; an ACK built before it never marks the new generation as sent (RAK-2, RKK-4), and a tx SUB/UNSUB is written only after
 * an ACK already built went out ([flushLock]), so an ACK of the old generation never comes after the SUB of a new one.
 *
 * Dodatek B2bc-3 W1 (RAKb-1): a tx SUB of a wid this link holds (SUBscribed and not UNSUBscribed since) is refused as
 * `tx-resub` before any state changes — crd 0.2.0 carries the held watch's window over a re-SUB, so no fresh ACK maximum could
 * start at the daemon; the app's CT never SUBs one wid twice on a connection (a new `gen` per SUB). A SUB after the wid's UNSUB
 * passes. W2 (RAKb-2): a refused ACK never throws on an asynchronous path — [flushAcks] drops that snapshot with one line,
 * [failAttempt] always ends the attempt, [barrier] answers true/false and never throws.
 *
 * Kolo 2 (dodatek B2bc-4 §0.4, RAKc-1, RKKc-2): what the link holds and what went on the wire are one pair — the check, the
 * forgetting and the frame of a tx SUB/UNSUB happen under [flushLock] in one order, and once the pair started a caller's
 * cancellation no longer splits it (it shows as a `CancellationException` after the frame); a caller cancelled while it still
 * waits for [flushLock] changed nothing and sent nothing. A link whose attempt ended answers false before any rule (RAKc-5).
 */
internal class CrpStreamLinkImpl(
    override val attempt: Long,
    override val feats: List<String>,
    override val maxFrame: Int,
    private val link: CrpLink,
    private val scope: CoroutineScope,
    /**
     * A frame the link refused, for one line of the CRP log through the connection's limiter (`stream <kind> refused rule=<rule>`):
     * [key] a fixed class of the limiter (never a word of the daemon, W8), [kind] `sub`/`ack`, [rule] the rule.
     */
    private val refusedLog: (key: String, kind: String, rule: String) -> Unit = { _, _, _ -> },
    /** Ends the attempt with this cause (the connection's event loop does the rest); [CrpConnection] posts the event. */
    private val endAttempt: (CrpCause, String) -> Unit,
) : CrpStreamLink {
    companion object {
        private val WID = Regex("^[A-Za-z0-9._-]{1,128}$")
        private val UUID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
        private val TX_SUB_KEYS = setOf("wid", "uuid", "off", "cwd", "enc")

        /** The longest ev `ep` the client sends in ACK or `HELLO.resume` (W2, Kc3); crd's own is `randHex(8)` = 16 characters. */
        internal const val MAX_EP = 256

        /** RAKc-3: the largest integer of an ACK — crd parses every integer within 53 bits (`canon.go` `parseInt`), above is `E_PROTO`. */
        internal const val MAX_INT = 1L shl 53
    }

    private val lock = Any()
    private var ackEv: CrpEvPos? = null
    private val ackGiven = HashMap<String, Long>() // wid -> maximum of every value given
    private val ackSent = HashMap<String, Long>() // wid -> the highest value that went out
    private val dirty = LinkedHashSet<String>()
    private val gens = HashMap<String, Long>() // wid -> its generation: a fresh one at every SUB, none after UNSUB (V3 bod 5)
    private var genSeq = 0L
    private val flushLock = Mutex()
    private val kick = Channel<Unit>(Channel.CONFLATED)
    private val waiters = HashMap<Long, CompletableDeferred<Boolean>>()
    private val barrierSeq = AtomicLong(0)
    private val failed = AtomicBoolean(false)
    private val flusher: Job = scope.launch { for (u in kick) flushAcks() }

    /** Tests (W1, W2): SUBs refused as `tx-resub`; ACK frames refused at a flush. */
    internal val refusedResubs = AtomicInteger()
    internal val refusedAcks = AtomicInteger()

    private fun invalid(rule: String): Nothing = throw CrpStreamInvalid(rule)

    private fun isInt(e: JsonElement?, min: Long): Boolean = CrpJson.intValue(e)?.let { it >= min } == true

    /** The header of a SUB/UNSUB of [st] after every rule of KCH-6; [hdr] never carries `st` itself. */
    private fun build(type: CrpType, st: String, hdr: JsonObject): JsonObject {
        if (st != CrpSt.EV && st != CrpSt.TX) invalid("st-unknown")
        if (st !in feats) invalid("st-not-negotiated")
        if ("st" in hdr) invalid("st-in-header")
        val sub = type == CrpType.SUB
        if (st == CrpSt.TX) {
            val wid = CrpJson.stringValue(hdr["wid"])
            if (wid == null || !WID.matches(wid)) invalid("tx-wid")
            if (!sub) {
                if (hdr.size != 1) invalid("tx-unsub-key")
            } else {
                if (hdr.keys.any { it !in TX_SUB_KEYS }) invalid("tx-key")
                val uuid = CrpJson.stringValue(hdr["uuid"])
                if (uuid == null || !UUID.matches(uuid)) invalid("tx-uuid")
                if (!isInt(hdr["off"], -1)) invalid("tx-off")
                hdr["cwd"]?.let { if (CrpJson.stringValue(it) == null) invalid("tx-cwd") }
                hdr["enc"]?.let {
                    when (CrpJson.stringValue(it)) {
                        null -> invalid("tx-enc")
                        "none" -> Unit
                        "gzip" -> if (CrpSt.GZIP !in feats) invalid("tx-enc-gzip-not-negotiated")
                        else -> invalid("tx-enc")
                    }
                }
            }
        } else {
            if (!sub) {
                if (hdr.isNotEmpty()) invalid("ev-unsub-key")
            } else {
                if (hdr.keys.any { it != "ep" && it != "seq" }) invalid("ev-key")
                val hasEp = "ep" in hdr
                if (hasEp != ("seq" in hdr)) invalid("ev-pos")
                if (hasEp && (CrpJson.stringValue(hdr["ep"]) == null || !isInt(hdr["seq"], 0))) invalid("ev-pos")
            }
        }
        return JsonObject(hdr + ("st" to JsonPrimitive(st))).also { checkSize(type, it) }
    }

    /** The frame fits: its header within the codec's 65 535 B (RAK-5: never a `CrpProtoError`), the whole within [maxFrame]. */
    private fun checkSize(type: CrpType, header: JsonObject) {
        val size = try { CrpCodec.encode(type, header).size } catch (_: CrpProtoError) { invalid("header-size") }
        if (size - 4 > maxFrame) invalid("frame-size")
    }

    /** Written through the link's writer like an RPC; false = the attempt ended (nothing, or not all of it, went out). */
    private suspend fun write(type: CrpType, header: JsonObject): Boolean {
        if (link.isEnded) return false
        checkSize(type, header)
        return try {
            link.send(type, header)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Held (RKKc-3) = a SUB accepted by this link on this attempt, not one confirmed by the daemon; after `ERR re:SUB` the wid stays
     * held until its UNSUB.
     */
    override suspend fun sub(st: String, hdr: JsonObject): Boolean = subOrUnsub(CrpType.SUB, st, hdr)

    override suspend fun unsub(st: String, hdr: JsonObject): Boolean = subOrUnsub(CrpType.UNSUB, st, hdr)

    /**
     * R8 "since the SUB" (RAK-1): a tx SUB or UNSUB forgets the wid's ACK state under the lock of [ack] and gives it a new
     * generation (none after UNSUB); an ACK already being built goes out first ([flushLock]). W1: a tx SUB of a held wid is
     * refused (`tx-resub`) before anything of that changes. Kolo 2 (§0.4 b. 1): an ended link answers false first (RAKc-5); the
     * wait for [flushLock] is the only cancellable step — after it the check, the state and the frame run as one pair under
     * [flushLock] (RAKc-1: the order of the hold is the order on the wire, RKKc-2); the counter and the line come after the locks.
     */
    private suspend fun subOrUnsub(type: CrpType, st: String, hdr: JsonObject): Boolean {
        if (link.isEnded) return false
        val h = build(type, st, hdr)
        if (st != CrpSt.TX) return write(type, h)
        val wid = CrpJson.stringValue(hdr["wid"])!!
        var resub = false
        flushLock.lock() // cancelled here: the lock is not taken, nothing changed, nothing sent
        val sent = try {
            withContext(NonCancellable) {
                if (link.isEnded) return@withContext false
                resub = synchronized(lock) {
                    if (type == CrpType.SUB && wid in gens) return@synchronized true
                    ackGiven.remove(wid); ackSent.remove(wid); dirty.remove(wid)
                    if (type == CrpType.SUB) gens[wid] = ++genSeq else gens.remove(wid)
                    false
                }
                !resub && write(type, h)
            }
        } finally {
            flushLock.unlock()
        }
        if (resub) {
            refusedResubs.incrementAndGet()
            refusedLog("refused/tx-resub", "sub", "tx-resub")
            invalid("tx-resub")
        }
        return sent
    }

    /** RK2c-6: an ended link answers false first, before any rule (as [sub]/[unsub], RAKc-5). */
    override fun ack(ev: CrpEvPos?, tx: Map<String, Long>?): Boolean {
        if (link.isEnded) return false
        if (ev != null) {
            if (CrpSt.EV !in feats) invalid("ack-ev-not-negotiated")
            if (ev.ep.isEmpty() || ev.ep.length > MAX_EP || ev.seq < 0 || ev.seq > MAX_INT) invalid("ack-ev")
        }
        if (!tx.isNullOrEmpty()) {
            if (CrpSt.TX !in feats) invalid("ack-tx-not-negotiated")
            for ((wid, o) in tx) {
                if (!WID.matches(wid)) invalid("ack-tx-wid")
                if (o < 0 || o > MAX_INT) invalid("ack-tx-o")
            }
        }
        if (ev == null && tx.isNullOrEmpty()) return true
        synchronized(lock) {
            if (ev != null) ackEv = ev
            tx?.forEach { (wid, o) ->
                val m = maxOf(ackGiven[wid] ?: o, o)
                ackGiven[wid] = m
                if (m > (ackSent[wid] ?: -1L)) dirty += wid
            }
        }
        kick.trySend(Unit)
        return true
    }

    /**
     * Everything queued so far as ONE ACK frame (`acks` always present); a no-op when nothing is queued. Never throws
     * [CrpStreamInvalid] (W2): a frame the rules refuse drops this snapshot's values (not queued again) with one line.
     */
    internal suspend fun flushAcks() {
        var refusedRule: String? = null
        flushLock.withLock {
            val ev: CrpEvPos?
            val tx: Map<String, Pair<Long?, Long>> // wid -> (its generation at the snapshot, the value)
            synchronized(lock) {
                ev = ackEv
                ackEv = null
                tx = dirty.associateWith { gens[it] to ackGiven.getValue(it) }
                dirty.clear()
            }
            if (ev == null && tx.isEmpty()) return@withLock
            val header = buildJsonObject {
                put("acks", buildJsonObject { if (ev != null) put(CrpSt.EV, buildJsonObject { put("ep", ev.ep); put("seq", ev.seq) }) })
                if (tx.isNotEmpty()) put(CrpSt.TX, buildJsonObject { tx.forEach { (w, go) -> put(w, go.second) } })
            }
            val ok = try {
                write(CrpType.ACK, header)
            } catch (e: CrpStreamInvalid) {
                refusedRule = e.rule // RKKc-1: counted and logged after the lock, never a callback under it
                false
            }
            // RAK-2: a SUB/UNSUB of the wid while this ACK was written started a new generation — its state stays forgotten
            if (ok) synchronized(lock) {
                tx.forEach { (w, go) -> if (gens[w] == go.first) ackSent[w] = maxOf(ackSent[w] ?: go.second, go.second) }
            }
        }
        refusedRule?.let {
            refusedAcks.incrementAndGet()
            refusedLog("ack-refused", "ack", it)
        }
    }

    /** W2 b. 4: never throws; a PING the rules refuse (unreachable: `{t}` ≪ 64 KiB) ends the attempt and answers false. */
    override suspend fun barrier(): Boolean {
        if (link.isEnded) return false
        flushAcks()
        val t = -barrierSeq.incrementAndGet() // negative: never a `t` of the connection's own PINGs (they carry the clock)
        val d = CompletableDeferred<Boolean>()
        synchronized(lock) { waiters[t] = d }
        val ok = try {
            write(CrpType.PING, buildJsonObject { put("t", t) })
        } catch (_: CrpStreamInvalid) {
            synchronized(lock) { waiters.remove(t) }
            failAttempt(CrpCause.GAP, "barrier-refused")
            return false
        }
        if (!ok) {
            synchronized(lock) { waiters.remove(t) }
            return false
        }
        if (link.isEnded) end()
        return d.await()
    }

    /** A PONG arrived (event loop): true when it answered one of our barriers. */
    internal fun pong(t: Long): Boolean = synchronized(lock) { waiters.remove(t) }?.also { it.complete(true) } != null

    override fun failAttempt(cause: CrpCause, code: String) {
        if (!failed.compareAndSet(false, true)) return
        scope.launch {
            // KBK-9: the RPCs in flight finish (as at a stop), what was acknowledged goes out, then the attempt ends —
            // W2 b. 3: always, whether the flush timed out, threw or was cancelled
            try {
                withTimeoutOrNull(CrpConnection.STOP_GRACE_MS) { while (link.inFlight() > 0) delay(20) }
                withTimeoutOrNull(CrpConnection.STOP_GRACE_MS) { flushAcks() }
            } finally {
                endAttempt(cause, code)
            }
        }
    }

    /** The attempt ended: nothing is written any more, every barrier answers false. */
    internal fun end() {
        flusher.cancel()
        val all = synchronized(lock) { waiters.values.toList().also { waiters.clear() } }
        all.forEach { it.complete(false) }
    }
}
