package com.clauderemote.session.service.crp.ev

import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpJson
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpEvPos
import com.clauderemote.session.service.crp.conn.CrpLog
import com.clauderemote.session.service.crp.conn.CrpLogLimiter
import com.clauderemote.session.service.crp.conn.CrpSt
import com.clauderemote.session.service.crp.conn.CrpStreamDeps
import com.clauderemote.session.service.crp.conn.CrpStreamDown
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.conn.CrpStreamInvalid
import com.clauderemote.session.service.crp.conn.CrpStreamLink
import com.clauderemote.session.service.crp.conn.CrpStreamLinkImpl
import com.clauderemote.session.service.crp.conn.CrpStreamUp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One server's `ev` subscription over CRP (B2b K3; the contract is KDoc of [CrpEvents], [CrpStreamHandler], [EvConsumer]).
 *
 * Threads: the handler callbacks ([onUp], [onFrame], [onSubRefused], [onDown], [helloResume]) come from the connection's event
 * loop and only put a message into [inbox] (N5, KCH-8); ONE worker coroutine (on `deps.io`, in `deps.scope`) handles the
 * messages in order, runs the automaton ([CrpEvStream]), calls the consumer and the link. Everything the consumer sees comes
 * from that worker, one call at a time. A call STARTS under a short [lock] that checks the generation (open, the same
 * [open] as the worker's) and takes the consumer; the call itself runs without any lock (V2). [open]/[close] take the same
 * short lock, queue their message under it (so the queue holds them in generation order, BP3) and return without waiting:
 * no consumer call starts after [close] returned; one already running may end after it.
 *
 * Positions: the position acknowledged and offered in `HELLO.resume` is the one AFTER the consumer returned from the line.
 * A position is kept only while the subscription is open (KK-12): [close] drops it.
 *
 * Foreign code (consumer, link): a `CancellationException` it throws is its fault, not our cancellation — logged, the worker
 * goes on; only the cancellation of the worker's own coroutine (release) ends it. A `VirtualMachineError` is never swallowed
 * (dodatek B2bc-3 W3).
 *
 * [phase] is written under [lock] (dodatek B2bc-3 BPc9, a limit): collect it on a dispatcher other than `Unconfined`, or the
 * collector runs under that lock.
 *
 * [ackMs] and [afterGate] are test seams (the ACK period; a call right after [open]/[close] left the lock).
 */
internal class CrpEvSourceImpl(
    private val deps: CrpStreamDeps,
    private val ackMs: Long = ACK_MS,
    private val afterGate: () -> Unit = {},
) : CrpEvSource {
    override val serverId: String get() = deps.serverId
    override val st: String get() = CrpSt.EV
    override val feats: List<String> get() = listOf(CrpSt.EV)

    private val _phase = MutableStateFlow<EvPhase>(EvPhase.Closed)
    override val phase: StateFlow<EvPhase> get() = _phase

    // ---- shared with the callers' threads --------------------------------------------------------------------------
    private val lock = ReentrantLock()
    private var opened = false          // guarded by lock
    private var consumer: EvConsumer? = null // guarded by lock
    private var gen = 0L                // guarded by lock: one per open()

    /** [gen] for the event loop, which never takes [lock] (BP6). */
    @Volatile private var genSeen = 0L

    /** The position `HELLO.resume` carries; null while closed or without a position. Read by the event loop, never under [lock]. */
    @Volatile private var resumePos: CrpEvPos? = null

    /** What [helloResume] returned last and the [open] it belonged to (R5: a re-SUB then needs the sentinel; BP6). */
    private class Hello(val pos: CrpEvPos?, val gen: Long)
    @Volatile private var lastHello = Hello(null, 0)

    // ---- messages --------------------------------------------------------------------------------------------------
    private sealed interface Msg {
        class Opened(val gen: Long) : Msg
        class Closed(val gen: Long) : Msg
        class Up(val up: CrpStreamUp, val hello: CrpEvPos?, val helloGen: Long) : Msg
        class Frame(val attempt: Long, val f: CrpFrame) : Msg
        class Refused(val attempt: Long, val f: CrpFrame) : Msg
        class Down(val down: CrpStreamDown) : Msg
    }

    private val inbox = Channel<Msg>(Channel.UNLIMITED)

    // ---- worker state (touched by the worker only) -----------------------------------------------------------------
    /** The attempt that is up. */
    private class Attempt(val up: CrpStreamUp, val hello: CrpEvPos?) {
        val link: CrpStreamLink get() = up.link
        var auto: CrpEvStream? = null
        var subscribed = false     // the daemon sends us ev on this attempt (SUB sent, or HELLO.resume took)
        var everSubscribed = hello != null // this connection already had ev: a SUB needs the sentinel (R5)
        var refused = false
        var failed = false
        var live = false
        var replay = false
        var target: CrpEvPos? = null
        var clockSent = false
        /** A SUB went out on this attempt and its SNAP has not come yet: only then is an `ERR re:SUB` ours (RKBPc-2). */
        var subPending = false
        /** The SUB of [subPending] carried the sentinel: only `SNAP{reason:"epoch"}` answers it (RA3EV-3). */
        var sentinelSub = false
        /** An UNSUB of this attempt threw something the contract does not name: the daemon may still send ev (RKBPc-1). */
        var unsubUncertain = false
        /** The position the consumer of this generation returned from: the only one an ACK names (BP10). */
        var published: CrpEvPos? = null
        var ackedPos: CrpEvPos? = null
        var sinceAck = 0
        var lastAckAt = Long.MIN_VALUE / 2
    }

    private var cur: Attempt? = null
    private var wOpen = false
    private var wGen = 0L

    /** The position after the consumer of this generation returned (BP5: a stale HELLO.resume must not replay it again). */
    private var committed: CrpEvPos? = null

    /** The last Down that ends ev until restart; a consumer opened while no attempt is up gets it again (BP7). */
    private var lastTerminal: EvPhase.Down? = null

    /** The last phase handed to the consumer: an equal one is no transition. */
    private var lastEmitted: EvPhase? = null

    /** One line per word and minute, with the count of the ones held back (KH-19: a series, not a flood). */
    private val limiter = CrpLogLimiter(deps.clock)

    init {
        deps.scope.launch(deps.io) { run() }
    }

    // ---- CrpEvents -------------------------------------------------------------------------------------------------
    override fun open(consumer: EvConsumer) {
        lock.withLock {
            if (opened) return
            opened = true
            this.consumer = consumer
            gen++
            genSeen = gen
            _phase.value = EvPhase.Idle
            inbox.trySend(Msg.Opened(gen))
        }
        afterGate()
    }

    override fun close() {
        lock.withLock {
            if (!opened) return
            opened = false
            consumer = null
            resumePos = null // under the lock: the worker publishes a position only under it and only while opened
            _phase.value = EvPhase.Closed
            inbox.trySend(Msg.Closed(gen))
        }
        afterGate()
    }

    // ---- CrpStreamHandler (event loop: hand over, never block) -----------------------------------------------------
    override fun helloResume(): JsonObject? {
        val g = genSeen // before the position: a close()+open() in between makes the position look foreign, never ours
        val p = resumePos
        lastHello = Hello(p, g)
        return p?.let { buildJsonObject { put("ep", it.ep); put("seq", it.seq) } }
    }

    override fun onUp(up: CrpStreamUp) { lastHello.let { inbox.trySend(Msg.Up(up, it.pos, it.gen)) } }
    override fun onFrame(attempt: Long, f: CrpFrame) { inbox.trySend(Msg.Frame(attempt, f)) }
    override fun onSubRefused(attempt: Long, f: CrpFrame) { inbox.trySend(Msg.Refused(attempt, f)) }
    override fun onDown(down: CrpStreamDown) { inbox.trySend(Msg.Down(down)) }

    // ---- worker ----------------------------------------------------------------------------------------------------
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun run() {
        while (true) {
            val due = ackDueIn()
            // never withTimeout { receive() }: a timeout that strikes after receive took the item loses it (V1, RKBP-1)
            val m = if (due == null) inbox.receive() else select<Msg?> { inbox.onReceive { it }; onTimeout(due) { null } }
            try {
                if (m == null) sendAck() else handle(m)
            } catch (_: CancellationException) {
                currentCoroutineContext().ensureActive() // our own cancellation (release) ends the worker; a foreign one does not
                logOnce("worker-cancel")
            } catch (e: VirtualMachineError) {
                throw e
            } catch (_: Throwable) {
                logOnce("worker-error")
            }
        }
    }

    private val sid: String get() = deps.serverId

    private fun log(s: String) = deps.log(s)

    /** One line per [word] and minute (KH-19); every limiter key is a fixed class, never a string of the daemon (W8). */
    private fun logOnce(word: String) {
        limiter.admit(word)?.let { held -> log("CRP $sid ev $word" + if (held > 0) " repeated=$held" else "") }
    }

    private suspend fun handle(m: Msg) {
        when (m) {
            is Msg.Opened -> onOpened(m.gen)
            is Msg.Closed -> onClosed(m.gen)
            is Msg.Up -> onUpMsg(m.up, m.hello, m.helloGen)
            is Msg.Frame -> onFrameMsg(m.attempt, m.f)
            is Msg.Refused -> onRefusedMsg(m.attempt, m.f)
            is Msg.Down -> onDownMsg(m.down)
        }
    }

    private suspend fun onOpened(g: Long) {
        wOpen = true
        wGen = g
        lastEmitted = null
        committed = null
        emit(EvPhase.Idle)
        val a = cur ?: run { lastTerminal?.let { emit(it) }; return }
        a.clockSent = false
        a.live = false
        a.refused = false
        a.auto = null
        startSubscription(a, resumeActive = false, atUp = false)
    }

    private suspend fun onClosed(g: Long) {
        if (g != wGen) return
        wOpen = false
        lastEmitted = null
        committed = null
        val a = cur ?: return
        sendAck(force = true)
        if (a.subscribed && !a.failed) unsubEv(a)
        a.subscribed = false
        a.auto = null
        a.live = false
    }

    private suspend fun onUpMsg(up: CrpStreamUp, hello: CrpEvPos?, helloGen: Long) {
        val a = Attempt(up, hello)
        cur = a
        lastTerminal = null
        if (!wOpen) {
            // the daemon took HELLO.resume although the subscription was closed meanwhile: drop it
            if (hello != null && CrpSt.EV in up.feats && up.resumed != null) {
                a.subscribed = true
                onClosed(wGen)
            }
            return
        }
        a.clockSent = false
        if (hello != null && helloGen != wGen) {
            // HELLO.resume was the position of an earlier open(): the daemon's resume (if it took it) is not ours (BP6, KK-12)
            if (CrpSt.EV in up.feats && up.resumed != null) unsubEv(a)
            startSubscription(a, resumeActive = false, atUp = true)
            return
        }
        val resumeActive = hello != null && up.resumed != null
        startSubscription(a, resumeActive, atUp = true)
    }

    /**
     * Opened (now or earlier) and an attempt is up: decide between refusing, resuming and a SUB. [atUp] = this answers the Up's
     * WELCOME, so its `streams.ev.last` bounds the SNAP that answers; a later SUB has no such bound (BP4).
     */
    private suspend fun startSubscription(a: Attempt, resumeActive: Boolean, atUp: Boolean) {
        if (CrpSt.EV !in a.up.feats) {
            a.refused = true
            emit(EvPhase.Refused(a.up.attempt, "not-offered"))
            return
        }
        val last = CrpJson.intValue(a.up.stream?.get("last"))
        val welcomeEp = CrpJson.stringValue(a.up.stream?.get("ep"))
        val target = if (last != null && welcomeEp != null) CrpEvPos(welcomeEp, last) else null
        if (target == null) logOnce("no-target")
        a.target = target
        if (resumeActive && a.hello != null) {
            // HELLO.resume is the subscription (replay or snapshot); nothing to send. The worker may have delivered more than
            // the HELLO said (frames still queued when HELLO went out): start from there (BP5). A replay continues HELLO's ep, so
            // only a later position of that ep counts; a snapshot answers with the daemon's own ep, so what the worker delivered
            // of ANOTHER ep after HELLO (a restarted daemon's SNAP epoch backlog) is Seen too (RTBPc-1).
            val c = committed
            val replay = a.up.resumed == "replay"
            val later = c != null && (if (c.ep == a.hello.ep) c.seq > a.hello.seq else !replay)
            val seed = if (later) c!! else a.hello
            val auto = CrpEvStream(seed, target?.seq)
            if (!replay) auto.expectSnap()
            a.auto = auto
            a.subscribed = true
            a.replay = replay
            a.ackedPos = a.hello // what the daemon knows; the seed only decides what is Seen (W6)
            emit(EvPhase.Backlog(a.up.attempt, target, replay))
            if (replay) checkLive(a)
            return
        }
        if (a.unsubUncertain) {
            // RKBPc-1: the daemon may still hold the earlier SUB, and a SUB it already has it drops without an answer (no SNAP
            // would ever come): UNSUB again first (an UNSUB without a subscription is accepted); a second fault ends the attempt
            when (unsubAgain(a)) {
                null -> return
                false -> { failUnsub(a); return }
                true -> a.unsubUncertain = false
            }
        }
        val sentinel = a.everSubscribed
        val auto = CrpEvStream(null, if (atUp) target?.seq else null)
        auto.expectSnap()
        a.auto = auto
        try {
            val hdr = if (sentinel) buildJsonObject { put("ep", CrpEvPos.SENTINEL.ep); put("seq", CrpEvPos.SENTINEL.seq) } else JsonObject(emptyMap())
            if (!a.link.sub(CrpSt.EV, hdr)) return // the attempt ended; onDown follows
        } catch (_: CrpStreamInvalid) {
            a.refused = true
            emit(EvPhase.Refused(a.up.attempt, "invalid"))
            return
        } catch (_: CancellationException) {
            // RABPc-2: a foreign cancellation out of the link is the attempt's end (its Down follows), not a refusal of ev.
            // RK2b-10: the ev frame has no cancellation atomicity in the link, so the SUB may have gone out all the same
            currentCoroutineContext().ensureActive()
            subUncertain(a)
            logOnce("sub-cancel")
            return
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            // a fault of the link (BPc4): the attempt has no ev. RK2b-4 (dodatek B2bc-4 §0.4): whether the SUB went out is
            // unknown, so the daemon may hold it
            subUncertain(a)
            subFailed(a)
            return
        }
        a.everSubscribed = true
        a.subscribed = true
        a.subPending = true
        a.sentinelSub = sentinel
        a.replay = false
        a.published = null
        a.ackedPos = null
        emit(EvPhase.Backlog(a.up.attempt, target, false))
    }

    private suspend fun onFrameMsg(attempt: Long, f: CrpFrame) {
        val a = cur ?: return
        if (a.up.attempt != attempt || !wOpen || a.refused || a.failed || !a.subscribed) return
        val auto = a.auto ?: return
        // close() already returned: this frame belongs to a subscription that is going; neither delivered nor acked (BP10)
        if (!currentGen()) return
        val ep = f.str("ep")
        val seq = f.int("seq")
        // RA2b-2: an ep the link may not acknowledge (empty, over MAX_EP) would never be ACKed: the daemon's window stalls
        if (ep == null || ep.isEmpty() || ep.length > CrpStreamLinkImpl.MAX_EP || seq == null) { gap(a, "frame", CrpCause.PROTO); return }
        when (f.type) {
            CrpType.SNAP -> {
                val from = f.int("from")
                val reason = f.str("reason")
                if (from == null || reason == null) { gap(a, "frame", CrpCause.PROTO); return }
                // RA3EV-3: the daemon answers a sentinel SUB with reason=epoch, always (CrpEvPos.SENTINEL); another SNAP before
                // it is the answer to an earlier SUB of this attempt, still in the air when that one was closed (an earlier
                // sentinel SUB's has the same reason: CrpEvStream ends the attempt if that leaves a hole)
                if (a.subPending && a.sentinelSub && reason != "epoch") return
                when (val v = auto.onSnap(ep, seq, from, reason)) {
                    is SnapVerdict.Gap -> gap(a, v.why)
                    is SnapVerdict.Accepted -> {
                        a.subPending = false
                        limiter.admit("snap/" + snapKey(reason))?.let { held ->
                            log("CRP $sid ev snap reason=${CrpLog.word(reason)} s=$seq from=$from" + if (held > 0) " repeated=$held" else "")
                        }
                        a.live = false
                        a.target = v.target
                        if (v.empty) {
                            a.live = true
                            emit(EvPhase.Live(a.up.attempt))
                            publishPosition(a)
                            noteProcessed(a)
                        } else {
                            emit(EvPhase.Backlog(a.up.attempt, v.target, false))
                        }
                    }
                }
            }
            CrpType.EV -> {
                when (val v = auto.onItem(ep, seq)) {
                    is EvVerdict.Gap -> gap(a, v.why)
                    EvVerdict.Drop -> {} // only while a SNAP is awaited: never the end of a backlog (RTBPc-5)
                    is EvVerdict.Seen -> {
                        // the consumer of this generation already had it: not delivered again, but acknowledged (W6)
                        acknowledgeSeen(a, CrpEvPos(ep, v.seq))
                        checkLive(a) // a Seen item S still ends a backlog (BP8)
                    }
                    EvVerdict.Process -> {
                        deliver(a, f.str("src") ?: "", f.blob ?: ByteArray(0))
                        publishPosition(a)
                        noteProcessed(a)
                        checkLive(a)
                    }
                }
            }
            else -> {}
        }
    }

    private suspend fun onRefusedMsg(attempt: Long, f: CrpFrame) {
        val a = cur ?: return
        if (a.up.attempt != attempt || !wOpen) return
        val code = CrpLog.word(f.str("code"))
        val re = f.str("re")
        if (re == "SUB" && a.subPending) {
            a.refused = true
            a.subscribed = false
            a.subPending = false
            limiter.admit("refused")?.let { held -> log("CRP $sid ev refused code=$code" + if (held > 0) " repeated=$held" else "") }
            emit(EvPhase.Refused(attempt, f.str("code") ?: ""))
            return
        }
        // an ERR re:SUB without a SUB of ours waiting (a resumed attempt, or after its SNAP) refuses nothing (RKBPc-2); the
        // limiter key is a fixed class of `re`, never the daemon's word (W8, RKBPc-3)
        val cls = if (re in ERR_RE) re!! else "other"
        limiter.admit("err/$cls")?.let { held -> log("CRP $sid ev err re=$cls code=$code" + if (held > 0) " repeated=$held" else "") }
    }

    private fun onDownMsg(down: CrpStreamDown) {
        val a = cur
        if (a == null || a.up.attempt != down.attempt) return
        cur = null
        val p = EvPhase.Down(down.attempt, down.cause, down.end)
        lastTerminal = if (down.end in TERMINAL) p else null
        emit(p)
    }

    // ---- helpers ---------------------------------------------------------------------------------------------------
    /**
     * UNSUB of ev on [a]. `CrpStreamInvalid` = nothing sent (logged); `false` = the attempt ended. Anything else (dodatek
     * B2bc-4 §0.4, RKBPc-1/RABPc-1) leaves it uncertain whether the daemon still sends ev: one line, the handler goes on, and
     * the next SUB of this attempt sends UNSUB again first. A `VirtualMachineError` and our own cancellation go on.
     */
    private suspend fun unsubEv(a: Attempt) {
        try {
            a.link.unsub(CrpSt.EV, JsonObject(emptyMap()))
        } catch (_: CrpStreamInvalid) {
            log("CRP $sid ev unsub-invalid")
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            unsubUncertain(a)
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            unsubUncertain(a)
        }
    }

    private fun unsubUncertain(a: Attempt) {
        a.unsubUncertain = true
        logOnce("unsub-error")
    }

    /** The repeated UNSUB before a SUB (RKBPc-1): true = sent (or nothing to send), false = it faulted again, null = the attempt ended. */
    private suspend fun unsubAgain(a: Attempt): Boolean? {
        return try {
            if (a.link.unsub(CrpSt.EV, JsonObject(emptyMap()))) true else null
        } catch (_: CrpStreamInvalid) {
            log("CRP $sid ev unsub-invalid")
            true
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            false
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            false
        }
    }

    /** A second UNSUB fault: the daemon's state stays unknown, so the attempt ends (a fresh attempt starts clean). */
    private fun failUnsub(a: Attempt) {
        if (a.failed) return
        a.failed = true
        log("CRP $sid ev gap why=unsub")
        sendAck(force = true)
        a.link.failAttempt(CrpCause.GAP, "ev-unsub")
    }

    private fun gap(a: Attempt, why: String, cause: CrpCause = CrpCause.GAP) {
        if (a.failed) return
        a.failed = true
        log("CRP $sid ev gap why=${CrpLog.word(why)}")
        sendAck(force = true)
        a.link.failAttempt(cause, if (cause == CrpCause.PROTO) "ev-proto" else "ev-gap")
    }

    /** The worker's generation is the caller's: the subscription was not closed (or closed and opened again) meanwhile. */
    private fun currentGen(): Boolean = lock.withLock { opened && gen == wGen }

    /** The consumer, if a call may start now (V2): checked and taken under [lock], called without it. */
    private fun consumerToCall(): EvConsumer? = lock.withLock { if (opened && gen == wGen) consumer else null }

    /** The consumer gets [bytes]; the clock goes first, once per attempt and subscription (V3 a, R10). */
    private fun deliver(a: Attempt, src: String, bytes: ByteArray) {
        if (!a.clockSent) {
            val c = consumerToCall() ?: return
            a.clockSent = true
            val now = a.up.nowMs ?: run { logOnce("no-now"); a.up.wallAtWelcomeMs }
            guard { c.onClock(a.up.attempt, a.up.wallAtWelcomeMs - now, 1_000 + a.up.handshakeMs) }
        }
        val c = consumerToCall() ?: return
        guard { c.onLine(a.up.attempt, src, bytes) }
    }

    private fun emit(p: EvPhase) {
        if (p == lastEmitted) return
        val c = lock.withLock {
            if (!opened || gen != wGen) return
            val c = consumer ?: return
            lastEmitted = p
            _phase.value = p
            c
        }
        guard { c.onPhase(p) }
    }

    /** A consumer call: anything it throws is its fault (a `CancellationException` too, W3), except a `VirtualMachineError`. */
    private inline fun guard(block: () -> Unit) {
        try { block() } catch (e: VirtualMachineError) { throw e } catch (_: Throwable) { logOnce("consumer-error") }
    }

    /**
     * A SUB whose fate is unknown (a fault or a foreign cancellation out of the link, dodatek B2bc-4 §0.4): the daemon may
     * hold it and drops a second SUB without an answer, so the next SUB of this attempt sends UNSUB first and carries the
     * sentinel (RK2b-4, RK2b-10).
     */
    private fun subUncertain(a: Attempt) {
        a.unsubUncertain = true
        a.everSubscribed = true
    }

    private fun subFailed(a: Attempt) {
        a.refused = true
        logOnce("sub-error")
        emit(EvPhase.Refused(a.up.attempt, "invalid"))
    }

    /** SNAP reasons as a fixed set: the limiter key never carries what the daemon wrote (W8). */
    private fun snapKey(reason: String): String = if (reason in SNAP_REASONS) reason else "other"

    /** The position after the consumer returned; HELLO.resume and the ACK read it. */
    private fun publishPosition(a: Attempt) {
        val p = a.auto?.position ?: return
        lock.withLock { if (opened && gen == wGen) { resumePos = p; committed = p; a.published = p } }
    }

    /**
     * A [EvVerdict.Seen] item: the ACK may name it (W6). Only above what is already published or acknowledged, so a backlog
     * of items below `HELLO.resume` sends no ACK backwards; never above it (it came from the daemon on this attempt).
     */
    private fun acknowledgeSeen(a: Attempt, p: CrpEvPos) {
        val base = a.published ?: a.ackedPos
        if (base != null && base.ep == p.ep && base.seq >= p.seq) return
        val ok = lock.withLock { (opened && gen == wGen).also { if (it) a.published = p } }
        if (ok) noteProcessed(a)
    }

    /**
     * Live: position at the target, after the consumer returned from the last line of the backlog or replay (KBH-7, KH-16).
     * Without `WELCOME.streams.ev.last` a replay is Live at once and a snapshot at its `S` (BP9).
     */
    private fun checkLive(a: Attempt) {
        if (a.live || a.refused || a.failed) return
        val auto = a.auto ?: return
        if (auto.inBacklog) return
        val p = auto.position ?: return
        val t = a.target
        if (t == null) { if (!a.replay) return } else if (p.seq < t.seq) return
        a.live = true
        emit(EvPhase.Live(a.up.attempt))
    }

    // ---- ACK: 1/s or 64 items, always before closing ---------------------------------------------------------------
    private fun noteProcessed(a: Attempt) {
        a.sinceAck++
        if (a.sinceAck >= ACK_ITEMS || deps.clock() - a.lastAckAt >= ackMs) sendAck()
    }

    private fun ackDueIn(): Long? {
        val a = cur ?: return null
        if (!wOpen || a.failed || a.published == a.ackedPos || a.published == null) return null
        return maxOf(0L, a.lastAckAt + ackMs - deps.clock())
    }

    private fun sendAck(force: Boolean = false) {
        val a = cur ?: return
        val p = a.published ?: return
        if (p == a.ackedPos) return
        if (!force && !wOpen) return
        val taken = try {
            a.link.ack(p, null)
            true
        } catch (e: VirtualMachineError) {
            throw e
        } catch (_: Throwable) {
            false
        }
        // do not ask again for this position (no busy loop, BP11)
        a.ackedPos = p
        a.sinceAck = 0
        a.lastAckAt = deps.clock()
        if (taken) return
        // the link did not take this ACK (CrpStreamInvalid, or a fault of the link, BPc4): no later ACK of this attempt
        // would be taken either and the daemon's window stalls, so the attempt ends (RA2b-2); an attempt already ending
        // (the forced ACK of gap/failUnsub) only logs
        if (a.failed) logOnce("ack-invalid") else gap(a, "ack-invalid")
    }

    private companion object {
        const val ACK_MS = 1_000L
        const val ACK_ITEMS = 64
        val TERMINAL = setOf(CrpStreamEnd.STREAMS_OFF, CrpStreamEnd.CONN_OFF, CrpStreamEnd.RELEASED)
        val SNAP_REASONS = setOf("new", "epoch", "ahead", "overflow")
        val ERR_RE = setOf("SUB", "UNSUB", "ACK")
    }
}
