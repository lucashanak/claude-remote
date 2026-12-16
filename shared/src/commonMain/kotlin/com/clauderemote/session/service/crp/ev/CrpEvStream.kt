package com.clauderemote.session.service.crp.ev

import com.clauderemote.session.service.crp.conn.CrpEvPos

/** What the automaton says about one EV item. */
internal sealed interface EvVerdict {
    /** Hand the line to the consumer. */
    data object Process : EvVerdict

    /** An item in the air after a re-SUB (before its SNAP): ignore it and never acknowledge it. */
    data object Drop : EvVerdict

    /**
     * An item of the position's `ep` with `seq <= pos` (dodatek B2bc-3 W6): the consumer of this generation already returned
     * from it, so it is not delivered again but it IS acknowledged (the daemon just sent it, so [seq] is under its ACK ceiling);
     * a resume window full of such items would otherwise never be released.
     */
    data class Seen(val seq: Long) : EvVerdict

    /** The item cannot belong here: close and resume ([why] is a log word). */
    data class Gap(val why: String) : EvVerdict
}

/** What the automaton says about one SNAP. */
internal sealed interface SnapVerdict {
    /** [target] = the position the backlog ends at (`S`); [empty] = no backlog follows (`from > S`), the position is already [target]. */
    data class Accepted(val target: CrpEvPos, val empty: Boolean) : SnapVerdict

    data class Gap(val why: String) : SnapVerdict
}

/**
 * The client side of one durable stream (B0-spec §4.2; model: `protocol/crp/golden/gen.py: ClientStream`), pure: no clock, no
 * link, no consumer.
 *
 *  - normal: `seq <= pos` is [EvVerdict.Seen], `seq == pos + 1` is processed, anything else (or another `ep`) is a gap;
 *  - SNAP: `from > S` = empty backlog (position `S` at once), else a backlog follows whose items lie in `[from, S]`, ascending,
 *    of the SNAP's `ep`; the position moves to `S` only with the item `S` (an acknowledged position inside a backlog would
 *    lose the rest after a resume);
 *  - a SNAP whose `S` cannot be right ends the attempt (KBH-15): the backlog would never reach it. The upper bound
 *    ([welcomeLast] + [SNAP_HEADROOM]) holds only for the SNAP that answers a subscription made at the Up (a fresh WELCOME,
 *    after [expectSnap]); a later SUB of the same attempt or a mid-connection `overflow` is held only to `S >= pos` of the
 *    same `ep` (the client cannot know what the daemon appended meanwhile, dodatek B2bc-2 BP4);
 *  - `reason=epoch` answers a subscription, so one that nothing awaits proves that the SNAP taken before it answered an earlier
 *    SUB of the attempt (RA3EV-3: two sentinel SUBs in a row get the same reason). When it leaves out items after the position
 *    (`from > pos + 1` of the same `ep`), the attempt ends and the resume from the position brings them;
 *  - inside a backlog of the current `ep` an item `seq <= pos` was already processed: [EvVerdict.Seen], not delivered again;
 *    the item `S` ends the backlog and sets the position to `S` even then, as `gen.py ClientStream` does (after
 *    `SNAP reason=ahead` the next live item is `S + 1`, vector 27 C). Erratum R17 (dodatek B2bc-3 W6): `gen.py` processes
 *    such an item again; the wire is unchanged;
 *  - after [expectSnap] every EV is [EvVerdict.Drop] until the SNAP arrives (R5: items of the earlier subscription still in
 *    the air; never acknowledged).
 */
internal class CrpEvStream(resume: CrpEvPos?, private val welcomeLast: Long?) {
    private var ep: String? = resume?.ep
    private var pos: Long = resume?.seq ?: 0
    private var backlog = false
    private var snapEp: String? = null
    private var snapFrom = 0L
    private var snapS = 0L
    private var lastBacklogSeq = 0L
    private var awaitingSnap = false
    private val bound: Long? = welcomeLast?.let { maxOf(it, resume?.seq ?: 0) + SNAP_HEADROOM }

    /** The committed position: the one to acknowledge and to resume from. Inside a backlog it is still the old one. */
    val position: CrpEvPos? get() = ep?.let { CrpEvPos(it, pos) }

    val inBacklog: Boolean get() = backlog

    fun expectSnap() { awaitingSnap = true }

    fun onSnap(snapEp: String, s: Long, from: Long, reason: String): SnapVerdict {
        if (s < 0 || from < 1 || from > s + 1) return SnapVerdict.Gap("snap-range")
        if (reason == "overflow" && snapEp == ep && s < pos) return SnapVerdict.Gap("snap-behind")
        if (awaitingSnap && bound != null && s > bound) return SnapVerdict.Gap("snap-beyond")
        if (!awaitingSnap && reason == "epoch" && snapEp == ep && from > pos + 1) return SnapVerdict.Gap("snap-hole")
        awaitingSnap = false
        val target = CrpEvPos(snapEp, s)
        if (from > s) {
            ep = snapEp
            pos = s
            backlog = false
            return SnapVerdict.Accepted(target, empty = true)
        }
        this.snapEp = snapEp
        snapFrom = from
        snapS = s
        lastBacklogSeq = 0
        backlog = true
        return SnapVerdict.Accepted(target, empty = false)
    }

    fun onItem(itemEp: String, seq: Long): EvVerdict {
        if (awaitingSnap) return EvVerdict.Drop
        if (backlog) {
            if (itemEp != snapEp) return EvVerdict.Gap("backlog-ep")
            if (seq < snapFrom || seq > snapS || seq <= lastBacklogSeq) return EvVerdict.Gap("backlog-range")
            lastBacklogSeq = seq
            val seen = itemEp == ep && seq <= pos
            if (seq == snapS) {
                pos = seq
                ep = itemEp
                backlog = false
            }
            return if (seen) EvVerdict.Seen(seq) else EvVerdict.Process
        }
        if (itemEp != ep) return EvVerdict.Gap("ep")
        if (seq <= pos) return EvVerdict.Seen(seq)
        if (seq != pos + 1) return EvVerdict.Gap("seq")
        pos = seq
        return EvVerdict.Process
    }

    companion object {
        /** The daemon's ev ring holds at most this many items (`ring.go` EvRingItems): the slack a SNAP's `S` may lie above `WELCOME.streams.ev.last`. */
        const val SNAP_HEADROOM = 4096L
    }
}
