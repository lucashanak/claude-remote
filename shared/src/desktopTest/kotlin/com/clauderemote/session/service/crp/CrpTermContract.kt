package com.clauderemote.session.service.crp

import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpSee
import com.clauderemote.session.service.crp.codec.CrpTermPty
import com.clauderemote.session.service.crp.codec.CrpType
import kotlinx.serialization.json.JsonObject

/**
 * What a client may send of `term.pty`, by the rules of the real daemon (`crd/internal/daemon/term.go`: `TermTable`, `TermGen.recv`, `ack` and
 * `seeOK`). One frame against them ends the whole connection there: the chat, the commands and every other terminal. [FakeCrd] asks this for
 * every frame, so no test passes with one. `CrpTermContractTest` holds it against the vectors.
 */
internal class CrpTermContract {
    private enum class Stop { RUNS, HALTED, ASKED }

    private class Gen(val sid: String?) {
        var ended = false
        var sent = 0L // offset of the last output
        var last = 0L // n
        var paste = false
        var stop = Stop.RUNS
        val owed = ArrayDeque<Pair<Long, String?>>() // n and k of the TINs without a result
        var renewAfter: Long? = null // a TSIZE renew waits for the results up to this n
        var image: Long? = null // the renewed image: 0 = has begun, else the offset whose ACK lets the input run

        fun renew() {
            renewAfter = null
            if (stop != Stop.ASKED) { stop = Stop.ASKED; paste = false }
        }
    }

    private val gens = HashMap<Long, Gen>()
    private var max = 0L

    /** The text of the BYE that [f] of the client brings, null = [f] is allowed. */
    fun client(f: CrpFrame): String? = when (f.type) {
        CrpType.SUB -> if (f.str("st") == CrpTermPty.FEAT) sub(f) else null
        CrpType.UNSUB -> if (f.str("st") == CrpTermPty.FEAT) find(f.str("sid"), f.int("gen")) { it?.ended = true; null } else null
        CrpType.TSIZE -> find(f.str("sid"), f.int("gen")) { g -> if (!sized(f)) "bad TSIZE" else { if (g != null && f.bool("renew") == true) size(g); null } }
        CrpType.TIN -> tin(f)
        CrpType.ACK -> ((f["acks"] as? JsonObject)?.get(CrpTermPty.FEAT) as? JsonObject)?.firstNotNullOfOrNull { (sid, v) -> ack(sid, v as? JsonObject) }
        else -> null
    }

    /** What the daemon sent. */
    fun daemon(f: CrpFrame) {
        val g = gens[f.int("gen") ?: return] ?: return
        when (f.type) {
            CrpType.TSTATE -> if (f.str("state") != "attached") g.ended = true
            CrpType.TOUT -> {
                g.sent = f.int("o") ?: return
                if (f.bool("redraw") == true) g.image = 0L.takeIf { g.stop == Stop.ASKED && f.bool("renew") == true }
                if (f.bool("painted") == true && g.image == 0L) g.image = g.sent
            }
            CrpType.TINACK -> {
                val n = f.int("n") ?: return
                var typed = false
                while (g.owed.isNotEmpty() && g.owed.first().first <= n) if (g.owed.removeFirst().second in TYPED) typed = true
                if (typed && f.str("st") != CrpTermPty.APPLIED && g.stop == Stop.RUNS) { g.stop = Stop.HALTED; g.paste = false }
                g.renewAfter?.let { if (it <= n) g.renew() }
            }
            else -> Unit
        }
    }

    /** The live gen of a frame, null for one that has ended: its frames are dropped. */
    private fun find(sid: String?, gen: Long?, then: (Gen?) -> String?): String? {
        if (gen == null || gen !in 1..max) return "gen never subscribed"
        val g = gens[gen]?.takeIf { !it.ended }
        return if (g != null && g.sid != sid) "gen of another sid" else then(g)
    }

    private fun sized(f: CrpFrame) = f.int("cols") in 20L..500L && f.int("rows") in 5L..300L

    private fun sub(f: CrpFrame): String? {
        val marker = f.str("marker").orEmpty()
        if (!sized(f) || "sid" !in f.header || !MARKER.matches(marker) || marker == "." || marker == "..") return "bad SUB of term.pty"
        val gen = f.int("gen") ?: 0
        if (gen <= max) return "SUB gen not above the last one"
        max = gen
        gens.values.forEach { if (it.sid == f.str("sid")) it.ended = true }
        gens[gen] = Gen(f.str("sid"))
        return null
    }

    private fun size(g: Gen) {
        if (g.owed.isEmpty()) g.renew() else if (g.renewAfter == null) g.renewAfter = g.last
    }

    private fun ack(sid: String, a: JsonObject?): String? {
        val f = CrpFrame(CrpType.ACK, CrpType.ACK.code, a ?: return "bad ACK of term.pty", null)
        val o = f.int("o")
        if (f.int("gen") == null || o == null || o < 0) return "bad ACK of term.pty"
        return find(sid, f.int("gen")) { g ->
            if (g == null) return@find null
            if (o > g.sent) return@find "ACK above sent"
            if (g.stop == Stop.ASKED && g.image.let { it != null && it > 0 && o >= it }) { g.stop = Stop.RUNS; g.image = null }
            null
        }
    }

    private fun tin(f: CrpFrame): String? {
        val k = f.str("k")
        val n = f.int("n") ?: 0
        val more = f.bool("more") == true
        if (!seeOk(f, k) || n < 1 || k !in KINDS || (more && k != "p") || (f.blob?.size ?: 0) !in 1..CrpTermPty.MAX_BLOB) return "bad TIN"
        return find(f.str("sid"), f.int("gen")) { g ->
            if (g == null) return@find null
            if (g.owed.size >= CrpTermPty.MAX_OWED) return@find "too many TIN without an answer"
            if (n != g.last + 1) return@find "TIN n out of order"
            if (g.paste && (k == "k" || k == "m")) return@find "TIN k or m inside a paste"
            g.last = n
            if (k == "p") g.paste = more && g.stop == Stop.RUNS
            g.owed += n to k
            null
        }
    }

    private fun seeOk(f: CrpFrame, k: String?): Boolean {
        val saw = f.str("saw").orEmpty()
        val bare = "saw" !in f.header && "sum" !in f.header
        return when {
            "see" !in f.header -> bare
            k !in TYPED -> false
            f.str("see") == "dialog" || f.str("see") == "part" -> saw.length <= CrpTermPty.MAX_SAW && saw.count { it == '\n' } < CrpTermPty.MAX_SAW_ROWS &&
                SAW.matches(saw) && ("sum" !in f.header || SUM.matches(f.str("sum").orEmpty()))
            else -> bare && (f.str("see") == CrpSee.BOX.see || f.str("see") == CrpSee.NONE.see)
        }
    }

    private companion object {
        val TYPED = setOf("k", "p")
        val KINDS = TYPED + setOf("m", "r")
        val MARKER = Regex("[A-Za-z0-9._-]{1,163}")
        val SAW = Regex("[A-Za-z0-9]+([ \n][A-Za-z0-9]+)*")
        val SUM = Regex("[0-9a-f]{64}")
    }
}
