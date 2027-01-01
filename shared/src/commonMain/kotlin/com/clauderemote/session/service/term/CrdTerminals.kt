package com.clauderemote.session.service.term

import com.clauderemote.session.service.crp.codec.CrpSee
import com.clauderemote.session.service.crp.codec.CrpTermPty
import kotlinx.coroutines.flow.StateFlow

/** The terminals that go through crd (`term.pty`, batch B7). The tab asks [ready] first; false = today's SSH. */
internal interface CrdTerminals {
    /** crd-term is on for [serverId], its connection is up and speaks `term.pty`. */
    fun ready(serverId: String): Boolean

    /** Called with the server each time [ready] becomes true: the connection came up, or crd-term was switched on over it. */
    var onReady: ((serverId: String) -> Unit)?

    /**
     * The terminal of the tmux session [sid] on an emulator that is empty. Returns at once. [marker] = `clientMarkerKey` of
     * this device and session. [quiet]: takes neither the window size nor the marker (the way back from SSH).
     */
    fun attach(serverId: String, sid: String, marker: String, cols: Int, rows: Int, quiet: Boolean, sink: CrdTermSink): CrdTermLink
}

/**
 * One terminal over crd. No call waits. What cannot be sent now is dropped and told ([CrdTermSink.notice]), never kept for later, with
 * one exception: printable text typed before the image is here waits for it a moment (`hold` of [text]).
 */
internal interface CrdTermLink {
    val phase: StateFlow<TermPhase>

    /**
     * What the user typed or pasted, as the emulator gives it. True = every key of it was taken (one the link still waits for the rest of
     * counts); false = one was refused at once and is told, or there was no key in it (the mouse, a report of the focus). [lost]: a key of
     * a call that was taken did not go in after all ([TermNotice.NotSent]); called like the sink, maybe more than once, never for a key
     * that may have arrived.
     *
     * [hold]: the user typed it into the emulator, and no dialog is known to wait. Printable text may then be taken before the image is
     * here; it goes in only when [CrdTermSink.takesText] says so of that image, else it is told as lost.
     *
     * [typed]: it is meant for what the terminal shows, whatever the app knows of a dialog: from the emulator, or a key of the bar or the palette
     * that may approve, a message, a command, the code of a login. False = it goes in any case (an Escape or an arrow from outside the emulator).
     * Only what was typed may be bound to what the display shows ([CrdTermSink.shows]).
     */
    fun text(data: String, hold: Boolean = false, typed: Boolean = hold, lost: () -> Unit = {}): Boolean
    fun bytes(data: ByteArray, hold: Boolean = false, typed: Boolean = hold, lost: () -> Unit = {}): Boolean

    /** One reply of the emulator to a query of the pane. */
    fun reply(data: ByteArray)
    fun resize(cols: Int, rows: Int)

    /**
     * Whether the terminal is on the display: active tab, terminal view, app not hidden. Only then it is ACKed and typed into. The keys
     * taken before it went away still go in; their gen ends when they are answered, soon in any case. False also when it never came on
     * the display: what waits for its image is over.
     */
    fun shown(on: Boolean)

    /** Off the display, but the gen is still there for such keys: shown again now, it goes on. */
    val leaving: Boolean

    /**
     * What the [TermNotice.Uncertain]s told since the last call counted, control characters as `^C`; null = nothing. The link
     * forgets it. For the display only: never logged, never sent again.
     */
    fun unsure(): String?

    /** The button behind a hole ([CrpTermPty.Resume.BUTTON]). */
    fun proceed()
    fun close()
}

/**
 * The tab's side of a [CrdTermLink]: called in order, one call at a time, and without any lock the link's own methods take (the
 * tab calls those under its lock).
 */
internal interface CrdTermSink {
    /**
     * Output for the emulator, in order. [processed] is called exactly once: true when the emulator has worked it in, false
     * when it was thrown away (then it is not ACKed and a new gen follows). An image after the first one of a gen erases what is
     * there by itself; the image of a gen the link began on its own does too.
     *
     * The FIRST output of a quiet link is its whole first image, and nothing of what follows it was ACKed: the moment for the
     * tab to take this path, or to close the link.
     */
    fun output(data: ByteArray, processed: (Boolean) -> Unit)

    /** What is known when the link ends comes before [ended]; the answer about a key it had sent may come later, also after [CrdTermLink.close]. */
    fun notice(n: TermNotice)

    /**
     * Whether text typed now would land in Claude's input box, by the screen the emulator shows and what the app knows of dialogs.
     * [answer] is called once, now or later; no answer, or an exception, sends nothing.
     */
    fun takesText(answer: (Boolean) -> Unit) = answer(false)

    /** What is on the display, whatever the app knows of dialogs; null = it cannot tell. Answered later, once; no key waits for it. */
    fun shows(answer: (CrpSee?) -> Unit) = answer(null)

    /** Keys went in, for certain. */
    fun arrived() {}

    /** The link is [TermPhase.DEAD]: the TSTATE that ended it, or nulls when the client gave up (then SSH). */
    fun ended(state: String?, reason: String?)
}

/** What the user is told above the terminal; counts and codes only, never what was typed. */
internal sealed interface TermNotice {
    /** Keys did not go in, or may not have: always told, also when the terminal is not on the display or has ended. */
    val lostKeys: Boolean get() = this is NotSent || this is Uncertain

    /** The screen is being loaded, keys are not sent. */
    data object Loading : TermNotice

    /** Not sent: the connection is being renewed. */
    data object Healing : TermNotice

    /** [count] keys did not go in, [code] of `CrpTermPty.REFUSED_CODES` (or the client's own, as [CrdTabs.HEALING]) says why; [button]: only [CrdTermLink.proceed] goes on. */
    data class NotSent(val count: Int, val code: String, val button: Boolean) : TermNotice

    /** The last [count] keys may not have arrived. */
    data class Uncertain(val count: Int) : TermNotice

    /** The terminal is open elsewhere on this device (TSTATE detached). */
    data object Elsewhere : TermNotice

    /** No frame for a while: the connection is being checked. */
    data object Checking : TermNotice
}

/** Where a [CrdTermLink] is. [LOCKED], [LIVE] and [HALTED] are the state of its running gen: [CrdTermGen.phase]. */
internal enum class TermPhase {
    /** Not on the display: no gen, nothing typed. */
    IDLE,

    /** The image on the display is not whole or not ACKed yet. */
    LOCKED,
    LIVE,

    /** Behind a refused or unknown key: nothing but Ctrl-C until a renewed image is ACKed. */
    HALTED,

    /** The connection is lost; the last image stays. */
    HEALING,

    /** For good: the tab goes on over SSH or by the reason of the end. */
    DEAD;

    val running: Boolean get() = this == LOCKED || this == LIVE || this == HALTED

    fun on(e: TermEvent): TermPhase = when (e) {
        TermEvent.SHOWN -> if (this == IDLE) LOCKED else this
        TermEvent.HIDDEN -> if (running) IDLE else this
        TermEvent.LOST -> if (running) HEALING else this
        TermEvent.BACK -> if (this == HEALING) LOCKED else this
        TermEvent.ENDED -> DEAD
    }
}

/** What moves a [TermPhase] beside its gen; [SHOWN] and [BACK] go with a SUB, [HIDDEN] with an UNSUB. */
internal enum class TermEvent {
    /** On the display, and crd is ready. */
    SHOWN,
    HIDDEN,

    /** The connection ended. */
    LOST,

    /** The connection is up again, and the terminal is on the display. */
    BACK,

    /** TSTATE refused, gone or detached, or the client gave up. */
    ENDED,
}

/** `TIN.k`. */
internal enum class TermKind(val wire: String) {
    KEYS("k"), PASTE("p"), MOUSE("m"), REPLY("r");

    /** A lost one leaves a hole in what the user typed. */
    val typed: Boolean get() = this == KEYS || this == PASTE
}

/**
 * The client's rules of one gen (contract B7 §2, `gen.py: TermClient`, golden vectors 51–64 `expect.client`): what may be
 * sent and whether a frame of the daemon holds the contract. No time, no I/O, not thread-safe. The caller asks `may…`,
 * sends, then reports: [sent], [acked], [end].
 */
internal class CrdTermGen {
    enum class Verdict {
        TAKE,

        /** Of a gen that has ended: ignored and not ACKed, no violation. */
        DROP,

        /** Against the contract: UNSUB, and the tab goes on without crd. */
        BROKEN,
    }

    private class Owed(val n: Long, val kind: TermKind)

    private val owed = ArrayDeque<Owed>()
    private var locked = true
    private var halted = false
    private var painted: Long? = null // the offset whose ACK opens the lock
    private var renewed = false // the last image began with renew
    private var everAcked = false
    private var cols = 0
    private var rows = 0

    /** The size changed since the image began: its ACK does not open the lock, the daemon sends another one. */
    var stale = false
        private set
    private var pasteOpen = false

    var attached = false
        private set
    var ended = false
        private set

    /** Offset of the last output taken. */
    var o = 0L
        private set

    /** The last n sent; the next TIN has n + 1. */
    var n = 0L
        private set

    /** The code that stopped the input; null while it runs. */
    var cause: String? = null
        private set

    /** TINs without an answer: on the end of the connection they may have arrived. */
    val unanswered: Int get() = owed.size

    /** Null when the gen has ended. */
    val phase: TermPhase?
        get() = when {
            ended -> null
            halted -> TermPhase.HALTED
            locked -> TermPhase.LOCKED
            else -> TermPhase.LIVE
        }

    /** How the input runs again after [cause]. */
    val resume: CrpTermPty.Resume
        get() = when (val r = CrpTermPty.REFUSED_CODES[cause] ?: CrpTermPty.UNKNOWN_CODES[cause] ?: CrpTermPty.Resume.BUTTON) {
            CrpTermPty.Resume.CAUSE -> CrpTermPty.Resume.SELF // the first refusal seen is already "stands behind a hole"
            else -> r
        }

    fun onState(state: String, reason: String?): Verdict {
        if (ended) return Verdict.DROP
        val attach = state == "attached"
        if (attach == (reason != null) || (attach && attached)) return Verdict.BROKEN
        if (attach) attached = true else end()
        return Verdict.TAKE
    }

    fun onOut(o: Long, size: Int, redraw: Boolean, painted: Boolean, renew: Boolean): Verdict {
        if (ended) return Verdict.DROP
        if (!attached || o != this.o + size || (renew && !redraw)) return Verdict.BROKEN
        this.o = o
        if (redraw) {
            locked = true
            this.painted = null
            renewed = renew
            stale = false
        }
        if (painted) this.painted = o
        return Verdict.TAKE
    }

    /** A TINACK, also of an ended gen: the n it answers, or null when it is against the contract. */
    fun onInAck(from: Long, n: Long, st: String, code: String?): List<Long>? {
        val at = owed.indexOfFirst { it.n == n }
        if (at < 0 || owed.first().n != from || (code != null) == (st == CrpTermPty.APPLIED)) return null
        val got = List(at + 1) { owed.removeFirst() }
        if (st != CrpTermPty.APPLIED && got.any { it.kind.typed } && !ended) {
            if (!halted) cause = code
            halted = true
            pasteOpen = false
        }
        return got.map { it.n }
    }

    fun maySend(kind: TermKind, blob: ByteArray): Boolean = when {
        blob.isEmpty() || blob.size > CrpTermPty.MAX_BLOB || owed.size >= CrpTermPty.MAX_OWED -> false
        ended || !attached || (pasteOpen && (kind == TermKind.KEYS || kind == TermKind.MOUSE)) -> false
        kind == TermKind.REPLY -> true
        kind == TermKind.KEYS && blob.size == 1 && blob[0] == CTRL_C -> everAcked
        else -> !locked && !halted
    }

    fun sent(n: Long, kind: TermKind, more: Boolean) {
        this.n = n
        owed.addLast(Owed(n, kind))
        if (kind == TermKind.PASTE) pasteOpen = more && !halted
    }

    /** TSIZE renew only once every TIN is answered; until then only a new gen helps. */
    fun mayRenew(): Boolean = attached && !ended && owed.isEmpty()

    /** SUB or TSIZE went out. */
    fun sized(cols: Int, rows: Int) {
        if ((cols != this.cols || rows != this.rows) && locked && o > 0) stale = true
        this.cols = cols
        this.rows = rows
    }

    fun mayAck(o: Long): Boolean = !ended && o <= this.o

    /** The ACK of [o] went out: the emulator has worked in everything up to it and the terminal is on the display. */
    fun acked(o: Long) {
        val p = painted ?: return
        if (o < p) return
        painted = null
        if (stale) return
        locked = false
        everAcked = true
        if (renewed) {
            halted = false
            cause = null
        }
    }

    /** UNSUB, a SUB that replaces it, or its TSTATE. */
    fun end() {
        ended = true
        pasteOpen = false
    }

    private companion object {
        const val CTRL_C: Byte = 3
    }
}
