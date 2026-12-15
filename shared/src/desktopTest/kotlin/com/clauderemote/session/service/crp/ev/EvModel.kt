package com.clauderemote.session.service.crp.ev

/**
 * `gen.py: ClientStream`, ported one to one: the model the automaton is compared with (KBT-9) — with ONE deviation, erratum
 * R17 as narrowed by dodatek B2bc-3 W6: inside a backlog of the ep of the position, an item `seq <= pos` was already
 * processed and is not delivered again (`drop:dup`; `gen.py` processes it again); the item `S` ends the backlog and sets
 * `pos = S` as in `gen.py` (after `SNAP reason=ahead` the next live item is `S + 1`, vector 27 C). The wire is unchanged.
 */
internal class ModelClientStream(var ep: String? = null, var pos: Long = 0) {
    var mode = "normal"
    var snapS: Long? = null
    /** The ep [pos] belongs to (R17); `gen.py` moves [ep] at the SNAP already. */
    private var posEp: String? = ep

    fun onSnap(ep: String, s: Long, frm: Long): String {
        this.ep = ep; snapS = s
        if (frm > s) { pos = s; posEp = ep; mode = "normal" } else mode = "backlog"
        return "snapshot"
    }

    fun onItem(ep: String, seq: Long): String {
        if (ep != this.ep) return "close-resume:ep"
        if (mode == "backlog") {
            val seen = ep == posEp && seq <= pos
            if (seq == snapS) { pos = seq; posEp = ep; mode = "normal" }
            return if (seen) "drop:dup" else "process"
        }
        if (seq <= pos) return "drop:dup"
        if (seq != pos + 1) return "close-resume:gap"
        pos = seq
        return "process"
    }
}
