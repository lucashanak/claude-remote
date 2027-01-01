package com.clauderemote.session.service.crp.term

import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpTermPty
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpLink
import com.clauderemote.session.service.crp.conn.CrpLog
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.conn.CrpTermPort
import com.clauderemote.session.service.crp.input.InputFence
import com.clauderemote.session.service.crp.path.PathActivity
import com.clauderemote.session.service.term.CrdTermSink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** What the layer gives the terminals of one server. None of it may block. */
internal class CrpTermEnv(
    /** Monotonic ms (the connections' clock). */
    val clock: () -> Long,
    val log: (String) -> Unit,
    /** crd-term is on for the server and the terminals' own switch-off does not hold. */
    val enabled: () -> Boolean,
    /** Of the exec transport: another number = another transport. */
    val generation: () -> Long,
    /** A connection was lost at that time while the exec transport lived; true = the terminals go to Stage A. */
    val loss: (Long) -> Boolean,
    /** A terminal came on the display or left it, or the transport came back under one. */
    val changed: () -> Unit,
    /** [CrpTermServer.ready] became true. */
    val ready: () -> Unit,
)

/** One frame to be sent; [onSend] runs when it is taken, right before it goes to the writer. No `toString`: it holds keys. */
internal class CrpTermOut(val type: CrpType, val header: JsonObject, val blob: ByteArray? = null, val onSend: (Long) -> Unit = {})

/**
 * The terminals of one server over crd (`term.pty`, contract B7 §2, §3, §5); outlives its connections.
 *
 * - One lock guards the server and its links. Nothing foreign runs under it: calls to the sinks, phases and notices are queued
 *   and run after it is free, in order, by one thread at a time ([calls]).
 * - One coroutine per connection sends. A frame is built only when its turn comes ([next]), so the rules decide about a key right
 *   before it goes out, `n` has no gaps, ACKs pass a long paste and only one frame of a paste waits in the writer.
 * - `gen` rises over all terminals and connections of the server.
 */
internal class CrpTermServer(
    private val serverId: String,
    private val scope: CoroutineScope,
    private val env: CrpTermEnv,
    foreground: Boolean = true,
) {
    companion object {
        /** `t` of the terminals' PINGs lies below this: never a clock, never a barrier of the streams. */
        const val PING_BASE = -(1L shl 40)
    }

    private val lock = Any()
    private val links = ArrayList<CrpTermLink>()
    private val calls = ArrayDeque<() -> Unit>()
    private var calling = false
    private val out = ArrayDeque<CrpTermOut>()
    @Volatile private var kick = Channel<Unit>(Channel.CONFLATED) // of the sender that runs
    private var port: CrpTermPort? = null
    private var sender: Job? = null
    private var timer: Job? = null
    private var timerAt = Long.MAX_VALUE
    private var genSeq = 0L
    private var pingSeq = 0L
    private var linkGen = 0L // the exec transport's generation at the last Up
    private var lossAt: Long? = null // a loss that is not judged yet: the transport's death may show later than ours

    @Volatile private var watching = false

    /** The connection that takes the terminals' frames; null = none. */
    @Volatile var link: CrpLink? = null
        private set
    var transportUp = false
        private set
    var foreground = foreground
        private set

    fun now(): Long = env.clock()

    fun log(text: String) = env.log("CRP $serverId term $text")

    /** The daemon knows [CrpTermPty.SEE]. */
    val sees: Boolean get() = link?.feats?.contains(CrpTermPty.SEE) == true

    fun ready(): Boolean = link?.isEnded == false && env.enabled()

    fun attach(sid: String, marker: String, cols: Int, rows: Int, quiet: Boolean, sink: CrdTermSink, tab: String? = null): CrpTermLink =
        CrpTermLink(this, sid, marker, cols, rows, quiet, sink, tab).also { op { links += it } }

    fun transport(up: Boolean) = op {
        val back = up && !transportUp
        transportUp = up
        if (back && watching) calls += env.changed
    }

    fun foreground(fg: Boolean) = op { foreground = fg }

    /** crd-term: off = every terminal goes to Stage A, the connection stays. */
    fun switched(on: Boolean) = op { if (!on) links.toList().forEach { it.stop("flag-off") } else if (ready()) calls += env.ready }

    /** For a new connection object; the one before says nothing any more. */
    fun port(): CrpTermPort {
        val p = object : CrpTermPort {
            override val watching: Boolean get() = this@CrpTermServer.watching
            override fun onUp(link: CrpLink) = mine { up(link) }
            override fun onFrame(f: CrpFrame) = mine { frame(f) }
            override fun onPong(t: Long) = mine { links.forEach { it.pong(t) } }
            override fun onSilence() = mine { links.forEach { it.silence() } }
            override fun onDown(end: CrpStreamEnd) = mine { down(end) }
            private fun mine(block: () -> Unit) = op { if (port === this) block() }
        }
        op {
            if (port != null) down(CrpStreamEnd.STOPPED)
            port = p
        }
        return p
    }

    private fun up(l: CrpLink) {
        judgeLoss() // against the transport of the connection that was lost
        linkGen = env.generation()
        val can = CrpTermPty.FEAT in l.feats && l.daemonTime() != null
        if (can) {
            link = l
            val k = Channel<Unit>(Channel.CONFLATED)
            kick = k
            sender = scope.launch { send(l, k) }
        }
        links.toList().forEach { if (can && env.enabled()) it.back() else it.stop("not-offered") }
        if (ready()) calls += env.ready
    }

    private fun down(end: CrpStreamEnd) {
        val blameless = link?.blameless == true
        link = null
        sender?.cancel()
        sender = null
        out.clear()
        when (end) {
            CrpStreamEnd.RELEASED -> links.clear() // the app is gone: nobody to tell
            CrpStreamEnd.RETRY, CrpStreamEnd.STREAMS_OFF -> {
                if (!blameless && links.any { it.running }) lossAt = now()
                links.toList().forEach { it.lost() }
            }
            CrpStreamEnd.STOPPED, CrpStreamEnd.CONN_OFF -> links.toList().forEach { it.lost(); it.stop("conn-off") }
        }
    }

    /** At the next Up, or when a terminal has waited long enough for one: the same exec transport as at the last Up = crd's own loss. */
    fun judgeLoss() {
        val at = lossAt ?: return
        lossAt = null
        if (env.generation() == linkGen && env.loss(at)) {
            log("off cause=flaps")
            links.toList().forEach { it.stop("flaps") }
        }
    }

    private fun frame(f: CrpFrame) {
        val gen = f.int("gen") ?: return
        links.firstOrNull { it.knows(gen) }?.frame(gen, f)
    }

    /** What the terminals have under way, for a connection that may move to another path; [inFlight] = its calls and messages. */
    fun activity(inFlight: Int): PathActivity = op(kicks = false) {
        PathActivity(
            inFlight, 0, links.any { it.unanswered }, links.any { it.keysWait }, links.any { it.dialog },
            links.mapNotNull { it.typedAt }.maxOrNull(),
        )
    }

    // ---- for the links, under the lock ----

    /** Input into [sid] leaves now and may be written until its `exp`, [InputFence.KEY_WRITE_MS] more for the writing. */
    fun fence(sid: String, tab: String?): InputFence.Token {
        val l = link
        // a new connection of the same name: the daemon has ended this one, and what it still held is dropped
        val replaced = { link.let { it != null && it !== l && it.dev == l?.dev } }
        return InputFence.sent(serverId, sid, l?.dev.orEmpty(), CrpTermLink.FENCE_MS, tab, replaced) { l?.isEnded != false }
    }

    fun nextGen(): Long = ++genSeq

    /** SUB, UNSUB and PING go out in the order they were queued. */
    fun queue(o: CrpTermOut) { if (link != null) out += o }

    /** Takes back a frame that has not gone out. */
    fun unqueue(o: CrpTermOut): Boolean = out.remove(o)

    fun call(block: () -> Unit) { calls += block }

    fun ping(onSend: (t: Long, now: Long) -> Unit) {
        val t = PING_BASE - ++pingSeq
        queue(CrpTermOut(CrpType.PING, buildJsonObject { put("t", t) }) { onSend(t, it) })
    }

    /** Every entry from outside: [block] under the lock, then what is due, then the calls it queued. */
    fun <T> op(kicks: Boolean = true, block: () -> T): T {
        val r = synchronized(lock) { block().also { settle() } }
        if (kicks) kick.trySend(Unit)
        while (true) {
            val c = synchronized(lock) { if (calling) null else calls.removeFirstOrNull()?.also { calling = true } } ?: return r
            try {
                c()
            } catch (e: Exception) {
                log("call failed ${CrpLog.word(e::class.simpleName)}")
            } finally {
                synchronized(lock) { calling = false }
            }
        }
    }

    private fun settle() {
        val now = now()
        links.toList().forEach { it.tick(now) }
        links.removeAll { it.gone }
        val watch = foreground && links.any { it.watched }
        if (watch != watching) {
            watching = watch
            calls += env.changed
        }
        val next = links.minOfOrNull { it.deadline() } ?: Long.MAX_VALUE
        if (next >= timerAt) return
        timer?.cancel()
        timerAt = next
        timer = scope.launch {
            delay(maxOf(1, next - now))
            op { if (timerAt == next) { timer = null; timerAt = Long.MAX_VALUE } }
        }
    }

    private suspend fun send(l: CrpLink, kick: Channel<Unit>) {
        for (k in kick) while (true) {
            val f = op(kicks = false) { if (link === l) next()?.also { it.onSend(now()) } else null } ?: break
            try {
                l.send(f.type, f.header, f.blob)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return // the connection has ended or is about to: what was sent and not answered is told then
            }
        }
    }

    private fun next(): CrpTermOut? = out.removeFirstOrNull() ?: links.firstNotNullOfOrNull { it.next(now()) }
}
