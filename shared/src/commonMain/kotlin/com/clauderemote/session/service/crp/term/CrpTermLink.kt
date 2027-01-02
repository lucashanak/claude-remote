package com.clauderemote.session.service.crp.term

import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpSee
import com.clauderemote.session.service.crp.codec.CrpTermPty
import com.clauderemote.session.service.crp.codec.CrpTermPty.Resume
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpLog
import com.clauderemote.session.service.crp.input.InputFence
import com.clauderemote.session.service.term.CrdTabs
import com.clauderemote.session.service.term.CrdTermGen
import com.clauderemote.session.service.term.CrdTermLink
import com.clauderemote.session.service.term.CrdTermSink
import com.clauderemote.session.service.term.TermEvent
import com.clauderemote.session.service.term.TermKind
import com.clauderemote.session.service.term.TermNotice
import com.clauderemote.session.service.term.TermPhase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream

/**
 * One terminal over crd. What may be typed and what a frame means is decided by [CrdTermGen] (the contract); here is what is
 * around it: when a gen starts and ends, what waits for its turn, the times, and what the user is told.
 *
 * A key is either sent, or dropped and told; a dropped, refused or unknown one leaves a [hole]: the next key goes in only after
 * [QUIET_MS] without any, so the Enter behind a lost letter does not send the rest of a command. Ctrl-C is exempt.
 *
 * The one thing kept for later is printable text the user types before the image is here ([early]): at most [HOLD_MS] and [HOLD_BYTES],
 * and it goes in only when the image shows Claude's input box ([CrdTermSink.takesText]), where text without an Enter confirms nothing.
 * Any other key, a hole or a no drops all of it.
 *
 * The way back from SSH (`quiet`): the first image is kept here and ACKed as it is stored, up to the frame that completes it.
 * The FIRST [CrdTermSink.output] is then that whole image: the moment for the tab to take this path, clear the emulator and close
 * the SSH shell. Before it a key, another size or leaving the display ends the link, and the tab stays on SSH.
 *
 * [shown] starts it, also a quiet one. Leaving the display ends the gen, but not under a key taken while [TermPhase.LIVE]: an answer
 * to a dialog hides the terminal by itself. The gen stays until the daemon has answered every such key, at most [LEAVE_MS]; nothing
 * new is taken, shown or ACKed meanwhile, and what is left then is told. Shown again within that time, the same gen goes on: its keys
 * too, but a new one waits for a whole new image ([Gen.blank]); that one comes also when one of those keys stops the input.
 */
internal class CrpTermLink(
    private val server: CrpTermServer,
    private val sid: String,
    private val marker: String,
    cols: Int,
    rows: Int,
    private var quiet: Boolean,
    private val sink: CrdTermSink,
    private val tab: String? = null,
) : CrdTermLink {
    companion object {
        const val QUIET_MS = 1_000L
        const val ANSWER_MS = 10_000L
        const val PROBE_MS = 2_000L
        const val GIVE_UP_MS = 5_000L
        const val HEALING_MS = 10_000L
        const val RETRY_MS = 1_000L
        const val LEAVE_MS = 1_000L

        /** How long after it was sent input may still be written ([InputFence]). */
        const val FENCE_MS = CrpTermPty.EXP_MS + InputFence.KEY_WRITE_MS

        /** Of the first key typed before the image; and how much may wait with it. */
        const val HOLD_MS = 2_000L
        const val HOLD_BYTES = 1_024

        /** So long after a dialog has come on the display, or the box has gone, a key still counts as typed into what was there before. */
        const val SEE_MS = 300L

        /** The display is read at most that often. */
        const val LOOK_MS = 100L

        /**
         * Refusals because the screen shows something else, one after the other, while the display goes on showing the same box or no dialog: the
         * emulator and tmux do not agree. Then keys that answer nothing go in without, until one is let in or the display changes; by then it has
         * shown the same for two [QUIET_MS]. A digit or an Enter never does, and neither does a key for a dialog.
         */
        const val MAX_SEEN = 2

        /** Between two moves of the mouse; one at a time is on its way. */
        const val HOVER_MS = 100L

        /** Keys typed and not answered yet, in bytes; the daemon keeps as many. */
        const val MAX_KEYS = 65_536

        /** Of [CrpTermPty.MAX_OWED]: the rest is left for Ctrl-C. */
        const val MAX_OWED = 4_000

        /** Smaller than a frame may be: on a slow uplink the daemon waits only 2 s for the next piece. */
        const val PASTE_PIECE = 8 * 1024
        private const val MAX_DISCARDS = 3
        private val MARKER = Regex("[A-Za-z0-9._-]{1,163}")

        fun shadowCap(cols: Int, rows: Int): Int = 128 * 1024 + 60 * cols * rows
    }

    /** A TIN without an answer. [told] = the user knows already that it may be lost. [lost]: of its keys, as in [CrpTermRun]. */
    private class Sent(val n: Long, val kind: TermKind, val keys: Int, val blob: ByteArray, val at: Long, val lost: List<() -> Unit>, val see: CrpSee?, val fence: InputFence.Token, var told: Boolean = false)

    /** Output with the emulator. */
    private class Piece(val o: Long, var done: Boolean = false, var answered: Boolean = false)

    private inner class Gen(val id: Long, var shadow: ByteArrayOutputStream?) {
        val rules = CrdTermGen()
        lateinit var sub: CrpTermOut
        var cols = 0
        var rows = 0
        val sent = ArrayDeque<Sent>()
        var pieceAt = 0L // the last piece of a paste went out
        val pieces = ArrayDeque<Piece>()
        var cut = ByteArray(0) // the bytes of a character whose rest comes in the next frame
        var done = 0L
        var acked = 0L

        /** An image is awaited: silence means something. */
        var waiting = true
        var imageRenews = false

        /** The display was away and lacks what came meanwhile: an image that erases what is there is needed, and it was [asked] for. */
        var blank = false
        var asked = false

        /** What the display shows, as last read, since [shownAt]; null = not read yet, or nothing can be said of it. [before] = what it showed until then. */
        var shown: CrpSee? = null
        var shownAt = Long.MIN_VALUE / 2
        var before: CrpSee? = null
        var boxLeft = Long.MIN_VALUE / 2
        var look = false // the emulator has worked in something since the last look
        var looking = false
        var lookedAt = Long.MIN_VALUE / 2
        var seen = 0 // refusals in a row that nothing explains, see [MAX_SEEN]
        var doubt: CrpSee? = null // what the last of them was said to have seen
        var doubtN = 0L // the last TIN that was out when a refusal came
        var answered: CrpSee? = null // the dialog shown in part that has got an answer, until the display changes by itself or [QUIET_MS] pass
        var answeredAt = 0L
        var entered: CrpSee? = null // the dialog the last key was an Enter for
        var words = false // [CrpSee.words] of [shown], until a key that may have left them

        /** SUB or the last frame; null = the SUB has not gone out. */
        var heard: Long? = null
        var pingT: Long? = null
        var ponged = false

        fun hear(now: Long) { heard = now; pingT = null; ponged = false }
        fun untold() = sent.filter { it.kind.typed && !it.told }

        /** An answer may still settle something, of the mouse and the emulator's replies too: until then whoever types next waits for it. */
        fun owes(now: Long) = sent.any { now < it.at + FENCE_MS }
        fun due(s: Sent) = (if (s.kind == TermKind.PASTE) pieceAt else s.at) + ANSWER_MS
    }

    private val _phase = MutableStateFlow(TermPhase.IDLE)
    override val phase: StateFlow<TermPhase> = _phase.asStateFlow()

    // everything below only under the server's lock
    private var state = TermPhase.IDLE
    private var published = TermPhase.IDLE
    private var onDisplay = false
    @Volatile private var leaveAt: Long? = null // off the display with keys on their way: the gen ends by then
    private var closed = false
    private var cols = cols.coerceIn(20, 500)
    private var rows = rows.coerceIn(5, 300)
    private var gen: Gen? = null
    private val old = ArrayList<Gen>() // ended, but some of their input has no answer yet
    private val keys = CrpTermKeys()
    private val callers = ArrayList<() -> Unit>() // the `lost` of the calls whose bytes are still in [keys]
    private val pending = ArrayDeque<CrpTermRun>()
    private val early = ArrayDeque<CrpTermRun>() // typed before the image, goes behind [pending]; never while there is a [hole]
    private var seeing: CrpSee? = null // what the user saw at the last call; null also when it did not come from the emulator
    private var hover: ByteArray? = null // the last move of the mouse, not sent yet
    private var hoverAt = Long.MIN_VALUE / 2
    private var asking = false // [CrdTermSink.takesText] has not answered yet
    private var pasteAt = 0 // how much of the paste at the head of [pending] is out
    private val replies = ArrayDeque<ByteArray>()
    private var hole = false
    private var lastKeyAt = Long.MIN_VALUE / 2
    private var sizedAt = Long.MIN_VALUE / 2 // the display got another size
    private var stuck = false // an answer is missing: only the button and a new gen go on
    private var wantRenew = false
    private var renewAsked = false
    private var retried = false
    private var retryAt: Long? = null
    private var healed = 0L
    private var healSince: Long? = null
    private var discards = 0
    private val told = CrpTermNotices()
    private val unsureKeys = StringBuilder()

    val running: Boolean get() = state.running
    val watched: Boolean get() = onDisplay && state != TermPhase.DEAD
    override val leaving: Boolean get() = leaveAt != null
    val gone: Boolean get() = state == TermPhase.DEAD && old.isEmpty()

    /** For [CrpTermServer.activity]. */
    val unanswered: Boolean get() = (old + listOfNotNull(gen)).any { it.sent.isNotEmpty() }
    val keysWait: Boolean get() = pending.isNotEmpty() || early.isNotEmpty() || keys.deadline() != null
    val dialog: Boolean get() = onDisplay && gen?.shown?.saw != null
    val typedAt: Long? get() = lastKeyAt.takeIf { it > Long.MIN_VALUE / 2 }

    /** The phase the tab sees. */
    private val stands: TermPhase
        get() {
            if (!running) return state
            if (leaving) return TermPhase.IDLE
            val phase = gen?.rules?.phase ?: TermPhase.LOCKED
            return if (stuck) TermPhase.HALTED else if (gen?.blank == true && phase == TermPhase.LIVE) TermPhase.LOCKED else phase
        }

    /** Halted, and only [proceed] goes on: not when an image that starts the input is on its way, or asked for because the display lacks one. */
    private val button: Boolean get() = stuck || gen?.let { !it.blank && !renewAsked && it.rules.resume == Resume.BUTTON } == true

    fun knows(id: Long) = gen?.id == id || old.any { it.id == id }

    // ---- the tab ----

    override fun text(data: String, hold: Boolean, typed: Boolean, lost: () -> Unit) = bytes(data.toByteArray(), hold, typed, lost)

    override fun bytes(data: ByteArray, hold: Boolean, typed: Boolean, lost: () -> Unit): Boolean = server.op {
        callers += lost
        seeing = if (typed) saw() else null
        val live = stands == TermPhase.LIVE
        // before the image nothing waits for its rest: an Escape pressed now must not go in when the image is there
        val runs = owned(keys.feed(data, server.now())) + if (live) emptyList() else finish()
        if (runs.isNotEmpty() && keys.deadline() != null) callers += lost
        keys.hover?.let { if (live && server.sees) hover = it }
        keys.hover = null
        val fits = keysWaiting() + runs.sumOf { if (it.kind == TermKind.KEYS) it.blob.size else 0 } <= MAX_KEYS
        val refused = runs.count { !take(it, fits, hold) && it.kind.typed }
        refused == 0 && (runs.any { it.kind.typed } || (live && keys.deadline() != null))
    }

    override fun reply(data: ByteArray) = server.op { if (running && gen?.shadow == null) replies += data }

    override fun resize(cols: Int, rows: Int) = server.op {
        val c = cols.coerceIn(20, 500)
        val r = rows.coerceIn(5, 300)
        if (c == this.cols && r == this.rows) return@op
        this.cols = c
        this.rows = r
        sizedAt = server.now()
        if (gen?.shadow != null) end("shadow-resize")
    }

    override fun shown(on: Boolean) = server.op {
        if (!on) dropEarly("hidden", CrdTabs.HIDDEN)
        if (on == onDisplay || state == TermPhase.DEAD) return@op
        if (!on && running && gen?.shadow == null) finish().forEach { take(it) }
        onDisplay = on
        when {
            on && leaving -> stay()
            on && state == TermPhase.HEALING -> if (server.ready()) back()
            on && !server.ready() -> end("not-ready")
            on -> { state = state.on(TermEvent.SHOWN); subscribe() }
            gen?.shadow != null -> end("shadow-hidden")
            running -> {
                leaveAt = server.now() + LEAVE_MS // tick() ends it at once when no key is on its way
                gen!!.pieces.forEach { it.answered = true } // whether the emulator worked them in no longer matters
                gen!!.pieces.clear()
            }
        }
    }

    /** Back on the display before the gen ended. */
    private fun stay() {
        val g = gen!!
        if (stuck || g.rules.phase == TermPhase.HALTED) { leave("E_TERM_GEN"); return subscribe() }
        leaveAt = null
        g.blank = true
        g.asked = false
        g.cut = ByteArray(0)
        g.done = g.rules.o // the new image covers what was not shown
    }

    /** Off the display, and every key is answered or its time is over: what is left is told. */
    private fun depart() {
        uncertain(gen!!.untold())
        gen!!.sent.forEach { it.told = true }
        leave("E_IN_EXPIRED")
        state = state.on(TermEvent.HIDDEN)
    }

    private fun keysUnderWay() = pending.any { it.kind.typed } || gen!!.untold().isNotEmpty()

    override fun unsure(): String? = server.op(kicks = false) {
        unsureKeys.toString().ifEmpty { null }.also { unsureKeys.setLength(0) }
    }

    override fun proceed() = server.op {
        if (stands != TermPhase.HALTED) return@op
        if (stuck || gen!!.rules.unanswered > 0) renewGen() else wantRenew = true
    }

    override fun close() = server.op {
        closed = true
        if (running) leave("E_TERM_GEN", last = true) else dropEarly("gen", "E_TERM_GEN")
        state = TermPhase.DEAD
    }

    // ---- the server ----

    /** The connection is up again. */
    fun back() {
        if (state != TermPhase.HEALING || !onDisplay) return
        retryAt = null
        state = state.on(TermEvent.BACK)
        subscribe()
    }

    /** The connection is lost: nothing sent and not answered will be answered any more. */
    fun lost() {
        uncertain((old + listOfNotNull(gen)).flatMap { it.untold() })
        old.clear()
        if (!running) return dropEarly("lost", CrdTabs.HEALING)
        gen!!.rules.end()
        val shadow = gen!!.shadow != null
        gen = null
        val n = purge(keep = false).first
        if (n > 0 && !leaving) tell(TermNotice.Healing)
        notSent(n, CrdTabs.HEALING, false)
        state = state.on(if (leaving) TermEvent.HIDDEN else TermEvent.LOST)
        leaveAt = null
        if (shadow) end("shadow-lost")
    }

    /** The tab goes on without crd; one that is not on the display keeps its state and decides when it is shown. */
    fun stop(cause: String) { if (leaving) depart() else if (running || state == TermPhase.HEALING) end(cause) }

    fun pong(t: Long) { gen?.let { if (it.pingT == t) it.ponged = true } }

    fun silence() { if (running && onDisplay) tell(TermNotice.Checking) }

    fun frame(id: Long, f: CrpFrame) {
        val now = server.now()
        val g = gen?.takeIf { it.id == id }
        g?.hear(now)
        when (f.type) {
            CrpType.TINACK -> answer(g ?: old.first { it.id == id }, f)
            CrpType.TSTATE -> if (g != null) stateFrame(g, f)
            CrpType.TOUT -> if (g != null) output(g, f)
            else -> Unit
        }
    }

    private fun stateFrame(g: Gen, f: CrpFrame) {
        val word = f.str("state") ?: return
        val reason = f.str("reason")
        when (g.rules.onState(word, reason)) {
            CrdTermGen.Verdict.DROP -> return
            CrdTermGen.Verdict.BROKEN -> return end("broken-state")
            CrdTermGen.Verdict.TAKE -> if (!g.rules.ended) return
        }
        if (word == "refused" && (reason == "E_BUSY" || reason == "E_SHUTDOWN") && !retried && g.shadow == null) {
            retried = true
            leave("E_TERM_GEN")
            state = state.on(TermEvent.LOST)
            retryAt = server.now() + RETRY_MS
            return
        }
        if (word == "detached") tell(TermNotice.Elsewhere)
        end(CrpLog.word("$word-$reason"), word, reason)
    }

    private fun output(g: Gen, f: CrpFrame) {
        val o = f.int("o")
        val blob = f.blob
        val redraw = f.bool("redraw") == true
        val painted = f.bool("painted") == true
        if (o == null || blob == null) return end("broken-out")
        when (g.rules.onOut(o, blob.size, redraw, painted, f.bool("renew") == true)) {
            CrdTermGen.Verdict.DROP -> return
            CrdTermGen.Verdict.BROKEN -> return end("broken-out")
            CrdTermGen.Verdict.TAKE -> Unit
        }
        if (redraw) {
            g.waiting = true
            g.imageRenews = f.bool("renew") == true
            g.blank = false
        }
        if (painted && !g.rules.stale && (!renewAsked || g.imageRenews) && !(g.blank && g.asked)) g.waiting = false
        val shadow = g.shadow
        if (shadow != null) {
            shadow.write(blob)
            if (shadow.size() > shadowCap(cols, rows)) return end("shadow-size")
            if (!painted) { g.done = o; return } // stored = ACKed; the frame that completes it waits for the emulator
            g.shadow = null
            return hand(g, o, shadow.toByteArray())
        }
        if (redraw) { // the keys not sent yet were typed over the image before
            val (n, cut) = purge(keep = true)
            if (n > 0) { tell(TermNotice.Loading); notSent(n, "E_TERM_LOCKED", false) }
            if (cut) { hole = true; return if (leaving) depart() else renewGen() } // half a paste: only a new gen closes it
        }
        if (leaving) return
        if (g.blank) { g.done = o; return }
        hand(g, o, blob)
    }

    /** [data] to the emulator, whole characters only. */
    private fun hand(g: Gen, o: Long, data: ByteArray) {
        val all = g.cut + data
        val end = wholeEnd(all)
        g.cut = all.copyOfRange(end, all.size)
        val p = Piece(o)
        g.pieces += p
        if (end == 0) return processed(g, p, true)
        val out = all.copyOf(end)
        server.call {
            if (server.op(kicks = false) { gen === g && !p.answered }) {
                try {
                    sink.output(out) { ok -> server.op { processed(g, p, ok) } }
                } catch (e: Exception) {
                    server.op { processed(g, p, false) }
                }
            }
        }
    }

    private fun processed(g: Gen, p: Piece, ok: Boolean) {
        if (p.answered) return
        p.answered = true
        if (gen !== g) return
        if (!ok) { // the display lacks something of the image
            if (++discards >= MAX_DISCARDS) end("discarded") else renewGen()
            return
        }
        p.done = true
        g.look = true
        while (g.pieces.firstOrNull()?.done == true) g.done = g.pieces.removeFirst().o
    }

    private fun answer(g: Gen, f: CrpFrame) {
        val st = f.str("st") ?: return
        val code = f.str("code")
        val halted = g.rules.phase == TermPhase.HALTED
        val got = f.int("from")?.let { from -> f.int("n")?.let { n -> g.rules.onInAck(from, n, st, code) } }
        if (got == null) return if (g === gen) end("broken-answer") else lose(g)
        val answered = ArrayList<Sent>()
        while (g.sent.isNotEmpty() && g.sent.first().n <= got.last()) {
            val s = g.sent.removeFirst()
            if (st == CrpTermPty.APPLIED || st == CrpTermPty.REFUSED) s.fence.settled()
            if (s.kind.typed && !s.told) answered += s
        }
        if (g !== gen && !g.owes(server.now())) old.remove(g)
        if (code == CrpTermPty.SEEN) {
            val s = answered.lastOrNull()
            // not when the display has changed under the key, nor for one that was on its way when the refusal before it came
            if (s?.see != null && s.see.saw == null && s.n > g.doubtN && s.see == (g.shown ?: CrpSee.NONE)) {
                g.doubt = s.see
                if (++g.seen == MAX_SEEN) server.log("see off cause=mismatch")
            }
            g.doubtN = g.rules.n
        } else if (st == CrpTermPty.APPLIED && answered.isNotEmpty()) g.seen = 0
        if (st == CrpTermPty.APPLIED) { if (answered.isNotEmpty()) server.call(sink::arrived); return }
        val current = g === gen && g.rules.phase == TermPhase.HALTED
        if (st == CrpTermPty.REFUSED) {
            answered.forEach { s -> s.lost.forEach(server::call) }
            notSent(answered.sumOf { it.keys }, (if (current) g.rules.cause else null) ?: code ?: "", current && button)
        } else {
            if (current && g.blank && answered.isNotEmpty()) stuck = true // the image comes, but only the button lets keys in
            uncertain(answered)
        }
        if (!current || halted) return
        hole = true
        notSent(purge(keep = true).first, g.rules.cause ?: "", button)
        server.log("halt code=${CrpLog.word(g.rules.cause)}")
        if (g.rules.resume == Resume.END) g.waiting = true // its TSTATE follows; if not, the silence ends it
    }

    /** An ended gen whose answers make no sense: what it owes may be lost. */
    private fun lose(g: Gen) {
        old.remove(g)
        uncertain(g.untold())
    }

    /** [lost] may have arrived. The user can look at them: the last [MAX_KEYS] characters. */
    private fun uncertain(lost: List<Sent>, atLeast: Int = 0) {
        val n = maxOf(atLeast, lost.sumOf { it.keys })
        if (n == 0) return
        val typed = ByteArrayOutputStream().also { all -> lost.forEach { all.write(it.blob) } }
        for (c in typed.toString(Charsets.UTF_8).takeLast(MAX_KEYS)) {
            if (c < ' ' || c == '\u007f') unsureKeys.append('^').append((c.code xor 0x40).toChar()) else unsureKeys.append(c)
        }
        if (unsureKeys.length > MAX_KEYS) unsureKeys.delete(0, unsureKeys.length - MAX_KEYS)
        tell(TermNotice.Uncertain(n))
        hole = true
    }

    // ---- keys ----

    private fun keysWaiting(): Int =
        (gen?.sent?.sumOf { if (it.kind == TermKind.KEYS) it.blob.size else 0 } ?: 0) + pending.sumOf { if (it.kind == TermKind.KEYS) it.blob.size else 0 }

    /**
     * What [keys] gave, with the calls it came from, and what the user saw at the last of them. A dialog matters only to what answers one, and
     * nothing of it is said of the mouse: the daemon takes `see` on keys and pastes alone, on anything else it ends the whole connection.
     */
    private fun owned(runs: List<CrpTermRun>): List<CrpTermRun> {
        val by = callers.toList()
        runs.forEach { r ->
            r.lost = by
            r.see = seeing?.takeIf { r.kind.typed && (it.saw == null || r.answers) }
            gen?.let { g -> if (g.seen >= MAX_SEEN && !r.answers) r.see = null }
        }
        if (runs.isNotEmpty() || keys.deadline() == null) callers.clear()
        return runs
    }

    private fun finish(paste: Boolean = false) = owned(keys.finish(server.now(), paste))

    /** False = refused, and told. */
    private fun take(r: CrpTermRun, fits: Boolean = true, hold: Boolean = false): Boolean {
        val queue = accept(r, fits, hold)
        if (queue != null) queue += r else lost(r)
        return queue != null
    }

    /** The queue [r] goes to; null = none. */
    private fun accept(r: CrpTermRun, fits: Boolean, hold: Boolean): ArrayDeque<CrpTermRun>? {
        if (early.isEmpty()) return if (mayWait(r, hold)) early.also { hole = false; lastKeyAt = r.at } else pending.takeIf { accept(r, fits) }
        if (r.kind == TermKind.MOUSE) return null // it must not overtake what waits
        lastKeyAt = r.at
        if (hold && holdable(r) && early.sumOf { it.blob.size } + r.blob.size <= HOLD_BYTES) return early
        dropEarly("key", "E_TERM_LOCKED")
        if (r.ctrlC) return pending.takeIf { accept(r, fits) }
        notSent(r.keys, r.code ?: "E_TERM_LOCKED", false)
        return null
    }

    /** [r] is the first key to wait for the image: of the SUB that is out, or of the one that comes with the platform's kick. */
    private fun mayWait(r: CrpTermRun, hold: Boolean): Boolean =
        hold && holdable(r) && r.blob.size <= HOLD_BYTES && !leaving && gen?.shadow == null && !(hole && r.at - lastKeyAt < QUIET_MS) &&
            stands.let { it == TermPhase.LOCKED || it == TermPhase.IDLE }

    /** In a dialog a digit answers without an Enter, and only a daemon that looks for the box itself keeps it out of one. */
    private fun holdable(r: CrpTermRun) = r.printable && (server.sees || r.blob.decodeToString().codePoints().noneMatch(Character::isDigit))

    /**
     * What the user has taken in of the display: not a dialog of the last [SEE_MS], nor that the box has gone within them. A display that has
     * not been read shows no dialog the user could answer: behind a new image the first key comes sooner than the first look.
     */
    private fun saw(): CrpSee? {
        val g = gen?.takeIf { server.sees } ?: return null
        val now = server.now()
        return when {
            g.shown != CrpSee.BOX && now - g.boxLeft <= SEE_MS -> CrpSee.BOX
            g.shown?.saw != null && now - g.shownAt <= SEE_MS -> g.before ?: CrpSee.NONE
            else -> g.shown ?: CrpSee.NONE
        }
    }

    /** Reads the display behind what the emulator has worked in. No key waits for the answer. */
    private fun look(now: Long) {
        val g = gen ?: return
        if (!g.look || g.looking || !server.sees || !onDisplay || leaving || g.shadow != null || now < g.lookedAt + LOOK_MS) return
        g.look = false
        g.looking = true
        g.lookedAt = now
        val answer = { s: CrpSee? ->
            server.op {
                if (!g.looking) return@op
                g.looking = false
                if ((s ?: CrpSee.NONE) != g.doubt) g.seen = 0
                val was = g.shown
                g.shown = s
                g.words = s?.words == true
                if (s == was) return@op
                if (!resized(g)) g.answered = null
                if (was?.words == true && g.words) return@op // a new row of his own words has pushed the others up: he sees what he types
                if (was == CrpSee.BOX) g.boxLeft = server.now()
                g.before = was
                g.shownAt = server.now()
            }
        }
        server.call { try { sink.shows(answer) } catch (e: Exception) { answer(null) } }
    }

    /** Another size shows another part of the same dialog: around the answer it does not tell of a new one. */
    private fun resized(g: Gen) = sizedAt >= g.answeredAt - QUIET_MS

    /**
     * [r] is a second press right behind one that may have ended the dialog, and the next one may look the same as far as it can be seen. An
     * Enter also when all of it can: the pointer, which is back on the first option there, is not in what is compared. Null = it is not.
     */
    private fun again(g: Gen, r: CrpTermRun): String? = when {
        r.answersPart && g.answered != null && (r.see == g.answered || resized(g)) -> CrdTabs.CUT
        r.enter && r.see?.saw != null && r.see == g.entered -> CrdTabs.TWICE
        else -> null
    }

    /** Nothing of [early] goes in: a [hole] like any lost key. */
    private fun dropEarly(why: String, code: String, button: Boolean = false) = notSent(emptyEarly(why), code, button)

    private fun emptyEarly(why: String): Int {
        val n = early.sumOf { it.keys }
        if (n > 0) server.log("hold dropped why=$why n=$n")
        early.forEach(::lost)
        early.clear()
        return n
    }

    /** The image is here and worked in: does it show the box? One question at a time, and an answer counts only for the screen it was asked of. */
    private fun askScreen() {
        val g = gen ?: return
        val o = g.rules.o
        if (early.isEmpty() || asking || stands != TermPhase.LIVE || g.done != o) return
        asking = true
        var open = true
        val answer = { yes: Boolean ->
            server.op {
                if (!open) return@op
                open = false
                asking = false
                if (gen !== g || stands != TermPhase.LIVE || g.rules.o != o || early.isEmpty() || overdue(server.now())) return@op // tick() asks again, or drops
                if (!yes) return@op dropEarly("screen", "E_TERM_LOCKED")
                server.log("hold sent n=${early.sumOf { it.keys }}")
                early.forEach { it.see = if (server.sees) CrpSee.BOX else null }
                pending += early
                early.clear()
            }
        }
        server.call { try { sink.takesText(answer) } catch (e: Exception) { answer(false) } }
    }

    private fun overdue(now: Long) = early.firstOrNull()?.let { now - it.at >= HOLD_MS } == true

    private fun accept(r: CrpTermRun, fits: Boolean): Boolean {
        val phase = stands
        if (leaving) { if (r.kind.typed) { lastKeyAt = r.at; notSent(r.keys, r.code ?: CrdTabs.HIDDEN, false) }; return false }
        if (r.kind == TermKind.MOUSE) return phase == TermPhase.LIVE && r.code == null
        if (gen?.shadow != null) { dropped(r, TermPhase.LOCKED); hole = true; end("shadow-key"); return false }
        if (r.ctrlC) return (phase == TermPhase.LIVE || (running && gen!!.rules.maySend(r.kind, r.blob))).also { if (!it) dropped(r, phase) }
        val quietFor = r.at - lastKeyAt
        lastKeyAt = r.at
        val g = gen
        if (g != null && quietFor >= QUIET_MS) { g.answered = null; g.entered = null }
        if (g != null && !r.words) g.words = false
        val again = g?.let { again(it, r) }
        when {
            r.code != null -> notSent(r.keys, r.code, false)
            phase != TermPhase.LIVE -> { dropped(r, phase); hole = true }
            !fits -> notSent(r.keys, "E_BUSY", false)
            hole && quietFor < QUIET_MS -> notSent(r.keys, CrdTabs.PAUSE, false)
            !room(r) -> notSent(r.keys, "E_BUSY", false)
            again != null -> notSent(r.keys, again, false)
            else -> {
                hole = false
                if (r.answersPart && !g!!.words) { g.answered = r.see; g.answeredAt = r.at }
                g!!.entered = r.see.takeIf { r.enter }
                return true
            }
        }
        return false
    }

    private fun room(r: CrpTermRun): Boolean {
        val g = gen!!
        if (g.rules.unanswered >= MAX_OWED) return false
        return r.kind != TermKind.PASTE || (g.sent.none { it.kind == r.kind } && pending.none { it.kind == r.kind }) // one paste at a time
    }

    /** The state goes from the bar as soon as it is over, the lost keys stay there long enough to be read. */
    private fun dropped(r: CrpTermRun, phase: TermPhase) = when (phase) {
        TermPhase.LOCKED, TermPhase.IDLE -> { tell(TermNotice.Loading); tell(TermNotice.NotSent(r.keys, "E_TERM_LOCKED", false)) }
        TermPhase.HALTED -> tell(TermNotice.NotSent(r.keys, gen?.rules?.cause ?: "E_TERM_HALT", button))
        else -> { tell(TermNotice.Healing); tell(TermNotice.NotSent(r.keys, CrdTabs.HEALING, false)) }
    }

    /** [n] keys did not go in. */
    private fun notSent(n: Int, code: String, button: Boolean) {
        if (n == 0) return
        tell(TermNotice.NotSent(n, code, button))
        hole = true
    }

    private fun lost(r: CrpTermRun) = r.lost.forEach(server::call)

    /** The server ticks no link that is [gone]: a key typed before the tab has worked in the end is told at once. */
    private fun tell(n: TermNotice) { told.add(n); if (gone) flushNotices() }

    /**
     * Drops what was not sent, except (with [keep]: the gen goes on) a Ctrl-C that may still go. The keys among it, and whether a
     * paste was cut: its first piece is out and so its answer tells about it. With [keep] also [early] waits on. [last]: no input comes any more, not even the rest of
     * an open paste.
     */
    private fun purge(keep: Boolean, last: Boolean = false): Pair<Int, Boolean> {
        val cut = pasteAt > 0
        val held = if (keep) emptyList() else finish(last)
        val drop = pending.filter { !(keep && it.ctrlC && gen?.rules?.maySend(it.kind, it.blob) == true) }
        pending.removeAll(drop)
        (drop.drop(if (cut) 1 else 0) + held).forEach { lost(it) }
        val n = (drop + held).sumOf { if (it.kind.typed) it.keys else 0 } - (if (cut) 1 else 0) + if (keep) 0 else emptyEarly("gen")
        pasteAt = 0
        replies.clear()
        hover = null
        return n to cut
    }

    // ---- frames out ----

    private fun header(g: Gen, more: JsonObjectBuilder.() -> Unit) = buildJsonObject { put("sid", sid); put("gen", g.id); more() }

    private fun subscribe() {
        if (!MARKER.matches(marker) || marker == "." || marker == ".." || sid.isEmpty()) return end("marker")
        val g = Gen(server.nextGen(), if (quiet) ByteArrayOutputStream() else null)
        g.cols = cols
        g.rows = rows
        g.rules.sized(cols, rows)
        g.sub = CrpTermOut(CrpType.SUB, header(g) {
            put("st", CrpTermPty.FEAT); put("cols", cols); put("rows", rows); put("marker", marker)
            if (quiet) put("quiet", true)
        }, onSend = g::hear)
        quiet = false
        stuck = false
        gen = g
        server.queue(g.sub)
    }

    private fun unsubscribe() {
        val g = gen ?: return
        gen = null
        val live = !g.rules.ended
        g.rules.end()
        if (live && !server.unqueue(g.sub)) server.queue(CrpTermOut(CrpType.UNSUB, header(g) { put("st", CrpTermPty.FEAT) }))
        if (g.owes(server.now())) old += g
    }

    private fun renewGen() {
        notSent(purge(keep = false).first, "E_TERM_GEN", false)
        unsubscribe()
        subscribe()
    }

    /** Ends the gen; the keys not sent are told as [code]. */
    private fun leave(code: String, last: Boolean = false) {
        val n = purge(keep = false, last).first
        unsubscribe()
        leaveAt = null
        stuck = false
        notSent(n, code, false)
    }

    private fun end(cause: String, word: String? = null, reason: String? = null) {
        if (state == TermPhase.DEAD) return
        leave("E_TERM_GEN", last = true)
        state = state.on(TermEvent.ENDED)
        server.log("end cause=${CrpLog.word(cause)}")
        flushNotices()
        server.call { if (!closed) sink.ended(word, reason) }
    }

    private fun flushNotices() = told.rest().forEach { n -> server.call { sink.notice(n) } }

    /** The next frame of this terminal: the ACK first (it unlocks the keys behind it), then the size, the replies, the keys. */
    fun next(now: Long): CrpTermOut? {
        val g = gen ?: return null
        val r = g.rules
        if (g.done > g.acked && r.mayAck(g.done)) {
            g.acked = g.done
            r.acked(g.done)
            if (r.phase == TermPhase.LIVE) { retried = false; healed = 0; discards = 0 }
            return CrpTermOut(CrpType.ACK, buildJsonObject {
                put("acks", buildJsonObject { put(CrpTermPty.FEAT, buildJsonObject { put(sid, buildJsonObject { put("gen", g.id); put("o", g.done) }) }) })
            })
        }
        if (!r.attached || leaveAt?.let { now >= it } == true) return null
        val blank = g.blank && !g.asked // the keys taken before go first: a new image would stop them
        val renew = (wantRenew || (blank && pending.isEmpty())) && r.mayRenew()
        if (renew || (!leaving && !blank && (cols != g.cols || rows != g.rows))) {
            g.cols = cols
            g.rows = rows
            r.sized(cols, rows)
            if (r.stale && !g.waiting) { g.waiting = true; g.hear(now) }
            if (renew) { wantRenew = false; renewAsked = true; g.asked = true; g.waiting = true; g.hear(now) }
            return CrpTermOut(CrpType.TSIZE, header(g) { put("cols", cols); put("rows", rows); if (renew) put("renew", true) })
        }
        while (true) {
            val b = replies.removeFirstOrNull() ?: break
            if (r.unanswered < MAX_OWED && r.maySend(TermKind.REPLY, b)) return input(g, TermKind.REPLY, b, 0, now, now)
        }
        if (r.unanswered >= MAX_OWED && pending.firstOrNull()?.ctrlC == false) { // what waits makes way for a Ctrl-C behind it
            if (pasteAt > 0) return null
            notSent(purge(keep = true).first, "E_BUSY", false)
        }
        val head = pending.firstOrNull() ?: return hover?.takeIf { r.unanswered == 0 && now >= hoverAt + HOVER_MS && r.maySend(TermKind.MOUSE, it) }?.let {
            hover = null
            hoverAt = now
            input(g, TermKind.MOUSE, it, 0, now, now)
        }
        if (head.kind == TermKind.PASTE) {
            val to = minOf(head.blob.size, pasteAt + PASTE_PIECE)
            val b = head.blob.copyOfRange(pasteAt, to)
            if (!r.maySend(head.kind, b)) return null
            val first = pasteAt == 0
            val more = to < head.blob.size
            if (more) pasteAt = to else { pending.removeFirst(); pasteAt = 0 }
            g.pieceAt = now
            return input(g, head.kind, b, if (first) 1 else 0, now, now, more, if (first) head.lost else emptyList(), head.see)
        }
        val all = ByteArrayOutputStream()
        var n = 0
        val lost = ArrayList<() -> Unit>()
        while (true) {
            val x = pending.firstOrNull() ?: break
            if (n > 0 && (x.kind != head.kind || x.see != head.see || head.see?.saw != null || // an answer goes alone: the daemon looks before each
                x.ctrlC || all.size() + x.blob.size > CrpTermPty.MAX_BLOB)) break
            if (n == 0 && !r.maySend(x.kind, x.blob)) return null
            pending.removeFirst()
            all.write(x.blob)
            n += x.keys
            lost += x.lost
            if (x.ctrlC || x.escape) break
        }
        return input(g, head.kind, all.toByteArray(), n, head.at, now, lost = lost, see = head.see.takeIf { !head.ctrlC })
    }

    private fun input(g: Gen, kind: TermKind, blob: ByteArray, keys: Int, at: Long, now: Long, more: Boolean = false, lost: List<() -> Unit> = emptyList(), see: CrpSee? = null): CrpTermOut {
        val n = g.rules.n + 1
        val exp = (server.link?.daemonTime() ?: 0) - (now - at) + CrpTermPty.EXP_MS
        g.rules.sent(n, kind, more)
        g.sent += Sent(n, kind, keys, blob, now, lost, see, server.fence(sid, tab))
        return CrpTermOut(CrpType.TIN, header(g) { put("n", n); put("k", kind.wire); put("exp", exp); if (more) put("more", true); see?.let { put("see", it.see); it.saw?.let { rows -> put("saw", rows) }; it.sum?.let { sum -> put("sum", sum) } } }, blob)
    }

    // ---- time ----

    /** What is due at [now], after every call and at [deadline]. */
    fun tick(now: Long) {
        owned(keys.expire(now)).forEach { take(it) }
        for (g in old + listOfNotNull(gen)) {
            if (g.untold().none { now >= g.due(it) }) continue
            uncertain(g.untold(), atLeast = 1)
            g.sent.forEach { it.told = true }
            if (g !== gen) continue
            notSent(purge(keep = true).first, "E_TERM_HALT", true)
            stuck = true
            server.log("halt code=no-answer")
        }
        old.removeAll { !it.owes(now) }
        val late = pending.indexOfFirst { it.kind == TermKind.KEYS && now - it.at >= CrpTermPty.EXP_MS }
        if (late >= 0) {
            val gone = pending.drop(late).filterNot { it.ctrlC && now - it.at < CrpTermPty.EXP_MS }
            pending.removeAll(gone)
            gone.forEach { lost(it) }
            notSent(gone.sumOf { it.keys }, "E_IN_EXPIRED", false)
        }
        if (early.isNotEmpty() && (hole || overdue(now))) {
            val halted = stands == TermPhase.HALTED
            dropEarly(if (hole) "hole" else "late", (if (halted) gen?.rules?.cause else null) ?: "E_TERM_LOCKED", halted && button)
        }
        if (leaving && (!keysUnderWay() || now >= leaveAt!!)) depart()
        gen?.let { watch(it, now) }
        heal(now)
        if (retryAt?.let { now >= it } == true && server.ready()) back()
        renew()
        askScreen()
        look(now)
        told.take(now, ::holds)?.let { n -> server.call { sink.notice(n) } }
        if (state == TermPhase.DEAD) flushNotices()
        val p = stands
        if (p != published) {
            published = p
            server.call { _phase.value = p }
        }
    }

    fun deadline(): Long = listOfNotNull(
        keys.deadline(),
        (old + listOfNotNull(gen)).flatMap { g -> g.untold().map(g::due) }.minOrNull(),
        old.flatMap { it.sent }.maxOfOrNull { it.at + FENCE_MS },
        pending.firstOrNull { it.kind == TermKind.KEYS }?.let { it.at + CrpTermPty.EXP_MS },
        early.firstOrNull()?.let { it.at + HOLD_MS },
        gen?.let { g ->
            g.heard?.takeIf { g.waiting }?.let { if (g.pingT == null) it + PROBE_MS else if (g.ponged) it + GIVE_UP_MS else null }
        },
        gen?.takeIf { it.look && !it.looking && server.sees && onDisplay && !leaving && it.shadow == null }?.let { it.lookedAt + LOOK_MS },
        hover?.let { hoverAt + HOVER_MS }?.takeIf { stands == TermPhase.LIVE && gen!!.rules.unanswered == 0 },
        leaveAt,
        healSince?.let { it + HEALING_MS - healed },
        retryAt?.takeIf { server.ready() && onDisplay },
        told.deadline(),
    ).minOrNull() ?: Long.MAX_VALUE

    /**
     * No image though the connection lives: 5 s without a frame of the gen, and a PING sent behind the SUB (or the last frame)
     * was answered. Without the PONG it is the connection that is silent, not the terminal.
     */
    private fun watch(g: Gen, now: Long) {
        val since = g.heard ?: return
        if (!g.waiting) return
        if (g.pingT == null && now - since >= PROBE_MS) server.ping { t, _ -> if (gen === g && g.heard == since) g.pingT = t }.also { g.pingT = 0 }
        if (g.ponged && now - since >= GIVE_UP_MS) end("no-image")
    }

    /** The clock of HEALING runs only while a connection could be made and somebody waits for it. */
    private fun heal(now: Long) {
        healSince?.let { healed += now - it }
        healSince = null
        if (state != TermPhase.HEALING) return
        if (healed >= HEALING_MS) { server.judgeLoss(); return end("healing") }
        if (server.link == null && server.transportUp && server.foreground && onDisplay) healSince = now
    }

    /** Behind a hole: a new image at once where the first code says so, else only [proceed]. */
    private fun renew() {
        if (stands != TermPhase.HALTED) { wantRenew = false; renewAsked = false; return }
        if (stuck || wantRenew || renewAsked) return
        when (gen!!.rules.resume) {
            Resume.SELF -> wantRenew = true
            Resume.GEN -> renewGen()
            else -> Unit
        }
    }

    private fun holds(n: TermNotice): Boolean = when (n) {
        TermNotice.Loading -> stands == TermPhase.LOCKED
        TermNotice.Healing -> !running
        else -> running
    }

    /** Up to where [b] has whole characters; bytes that are no UTF-8 are not held back. */
    private fun wholeEnd(b: ByteArray): Int {
        for (back in 1..minOf(3, b.size)) {
            val x = b[b.size - back].toInt() and 0xff
            if (x and 0xc0 == 0x80) continue
            val need = if (x >= 0xf0) 4 else if (x >= 0xe0) 3 else if (x >= 0xc0) 2 else 1
            return if (need > back) b.size - back else b.size
        }
        return b.size
    }
}
