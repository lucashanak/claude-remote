package com.clauderemote.session.service.term

import com.clauderemote.session.service.crp.CrpGolden
import com.clauderemote.session.service.crp.codec.CrpTermPty
import com.clauderemote.session.service.crp.codec.CrpTermPty.Resume
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The client's rules of `term.pty` (batch B7): vectors 51–64 frame by frame, the code tables, the phases around a gen. */
class CrdTerminalsTest {
    private val vectors = listOf("51", "52", "53", "54", "55", "56", "57", "58", "59", "62", "63", "64", "70", "71")

    private fun JsonObject.num(k: String) = getValue(k).jsonPrimitive.long
    private fun JsonObject.flag(k: String) = this[k]?.jsonPrimitive?.content == "true"
    private fun JsonObject.text(k: String) = CrpGolden.str(this[k])

    @Test
    fun everyFrameOfTheVectorsMovesTheClientAsRecorded() {
        var checked = 0
        for (no in vectors) {
            val v = CrpGolden.byNumber(no)
            val frames = CrpGolden.frames(v).filter { it.typeName != "HELLO" && it.typeName != "WELCOME" }
            val expect = CrpGolden.arr(CrpGolden.expect(v)["client"])
            assertEquals(frames.size, expect.size, no)
            val gens = HashMap<Pair<String, Long>, CrdTermGen>()
            val sids = HashMap<Pair<String, String>, CrdTermGen>()
            for ((i, f) in frames.withIndex()) {
                val at = "$no frame $i ${f.typeName} ${f.header}"
                if (f.typeName == "BYE") {
                    assertEquals(JsonNull, expect[i], at)
                    continue
                }
                val h = f.header
                val ack = h["acks"]?.jsonObject?.get(CrpTermPty.FEAT)?.jsonObject?.values?.single()?.jsonObject
                val key = f.conn to (ack ?: h).num("gen")
                if (f.typeName == "SUB") {
                    val fresh = gens.keys.none { it.first == f.conn && it.second >= key.second }
                    sids[f.conn to h.text("sid")!!]?.end()
                    gens[key] = CrdTermGen().also { sids[f.conn to h.text("sid")!!] = it }
                    assertTrue(fresh, at)
                }
                val g = gens.getValue(key)
                val want = expect[i].jsonObject
                when (f.typeName) {
                    "SUB" -> { assertTrue(want.flag("sends"), at); g.sized(h.num("cols").toInt(), h.num("rows").toInt()) }
                    "UNSUB" -> { assertEquals(want.flag("sends"), !g.ended, at); g.end() }
                    "ACK" -> {
                        val o = ack!!.num("o")
                        assertEquals(want.flag("sends"), g.mayAck(o), at)
                        if (g.mayAck(o)) g.acked(o)
                    }
                    "TSIZE" -> {
                        assertEquals(want.flag("sends"), if (h.flag("renew")) g.mayRenew() else !g.ended, at)
                        g.sized(h.num("cols").toInt(), h.num("rows").toInt())
                    }
                    "TIN" -> {
                        val kind = TermKind.entries.single { it.wire == h.text("k") }
                        assertEquals(want.flag("sends"), g.maySend(kind, f.blob!!) && h.num("n") == g.n + 1, at)
                        g.sent(h.num("n"), kind, h.flag("more"))
                    }
                    "TSTATE" -> assertEquals(want.text("on"), g.onState(h.text("state")!!, h.text("reason")).name.lowercase(), at)
                    "TOUT" -> assertEquals(
                        want.text("on"),
                        g.onOut(h.num("o"), f.blob!!.size, h.flag("redraw"), h.flag("painted"), h.flag("renew")).name.lowercase(), at,
                    )
                    "TINACK" -> {
                        val got = g.onInAck(h.num("from"), h.num("n"), h.text("st")!!, h.text("code"))
                        assertEquals(want.text("on"), if (got == null) "broken" else "take", at)
                        assertEquals((h.num("from")..h.num("n")).toList(), got, at)
                    }
                    else -> error(at)
                }
                assertEquals(want.text("phase"), g.phase?.name, at)
                checked++
            }
        }
        assertTrue(checked > 350, "only $checked frames")
    }

    @Test
    fun codeTablesAreTheOnesOfTheVectors() {
        val names = mapOf("self" to Resume.SELF, "button" to Resume.BUTTON, "cause" to Resume.CAUSE, "gen" to Resume.GEN, null to Resume.END)
        fun table(st: String) = listOf("53", "70").fold(emptyMap<String, Resume>()) { all, v -> // 70 adds to 53
            all + CrpGolden.expect(CrpGolden.byNumber(v))["codes"]!!.jsonObject[st]?.jsonObject.orEmpty().mapValues { names.getValue(CrpGolden.str(it.value)) }
        }
        assertEquals(table("refused"), CrpTermPty.REFUSED_CODES)
        assertEquals(table("unknown"), CrpTermPty.UNKNOWN_CODES)
    }

    private fun live() = CrdTermGen().apply {
        onState("attached", null)
        onOut(5, 5, redraw = false, painted = true, renew = false)
        acked(5)
        assertEquals(TermPhase.LIVE, phase)
    }

    private val a = byteArrayOf(0x61)

    /** Only an image locks: output that is not one (also what comes right behind it) leaves the keys running. */
    @Test
    fun plainOutputDoesNotLock() {
        val g = live()
        assertEquals(CrdTermGen.Verdict.TAKE, g.onOut(6, 1, redraw = false, painted = false, renew = false))
        assertEquals(TermPhase.LIVE, g.phase)
        g.onOut(7, 1, redraw = true, painted = true, renew = false)
        g.onOut(8, 1, redraw = false, painted = false, renew = false)
        g.acked(7)
        assertEquals(TermPhase.LIVE, g.phase, "the ACK of the image is enough")
    }

    /** What only a broken daemon sends; each with the valid frame beside it. */
    @Test
    fun framesAgainstTheContractAreBroken() {
        val broken = CrdTermGen.Verdict.BROKEN
        assertEquals(broken, CrdTermGen().onOut(1, 1, redraw = false, painted = false, renew = false), "output before attached")
        assertEquals(broken, live().onOut(7, 1, redraw = false, painted = false, renew = false), "a gap in o")
        assertEquals(broken, live().onOut(5, 1, redraw = false, painted = false, renew = false), "o goes back")
        assertEquals(broken, live().onOut(6, 1, redraw = false, painted = false, renew = true), "renew without redraw")
        assertEquals(CrdTermGen.Verdict.TAKE, live().onOut(6, 1, redraw = true, painted = false, renew = true))
        assertEquals(broken, live().onState("attached", null), "attached twice")
        assertEquals(broken, CrdTermGen().onState("attached", "x"), "attached with a reason")
        assertEquals(broken, live().onState("gone", null), "gone without a reason")

        fun three() = live().apply { for (i in 1L..3L) sent(i, TermKind.KEYS, false) }
        assertEquals(listOf(1L, 2L), three().onInAck(1, 2, "applied", null))
        assertNull(three().onInAck(2, 3, "applied", null), "a gap")
        assertNull(three().onInAck(1, 4, "applied", null), "above what was sent")
        assertNull(three().onInAck(1, 1, "refused", null), "refused without a code")
        assertNull(three().onInAck(1, 1, "applied", "E_BUSY"), "applied with a code")
        assertNull(live().onInAck(1, 1, "applied", null), "nothing sent")
        assertNull(three().apply { onInAck(1, 1, "applied", null) }.onInAck(1, 2, "applied", null), "answered twice")
    }

    @Test
    fun aStatusNobodyKnowsCountsAsUnknown() {
        val g = live().apply { sent(1, TermKind.KEYS, false) }
        assertEquals(listOf(1L), g.onInAck(1, 1, "later", "E_NEW"))
        assertEquals(TermPhase.HALTED, g.phase)
        assertEquals(Resume.BUTTON, g.resume)
    }

    /** The first code decides who renews; a halt whose cause was never seen is renewed by the client itself (contract O4). */
    /** Only another size than the one sent before makes the image that is loading an old one. */
    @Test
    fun theSameSizeAgainLeavesTheImageValid() {
        for ((cols, opens) in listOf(120 to true, 121 to false)) {
            val g = CrdTermGen().apply { sized(120, 40); onState("attached", null) }
            g.onOut(1, 1, redraw = false, painted = false, renew = false)
            g.sized(cols, 40)
            g.onOut(2, 1, redraw = false, painted = true, renew = false)
            g.acked(2)
            assertEquals(if (opens) TermPhase.LIVE else TermPhase.LOCKED, g.phase)
        }
    }

    @Test
    fun theFirstCauseDecidesHowTheInputRunsAgain() {
        fun after(vararg codes: String) = live().apply {
            for ((i, c) in codes.withIndex()) sent(i + 1L, TermKind.KEYS, false).also { assertTrue(unanswered > 0) }
            for ((i, c) in codes.withIndex()) onInAck(i + 1L, i + 1L, if (c in CrpTermPty.UNKNOWN_CODES) "unknown" else "refused", c)
        }
        assertEquals(Resume.SELF, after("E_TERM_SCROLL", "E_TERM_HALT").resume)
        assertEquals(Resume.BUTTON, after("E_TIMEOUT", "E_TERM_HALT").resume)
        assertEquals(Resume.SELF, after("E_TERM_HALT", "E_PANE_MODE").resume)
        val g = after("E_BUSY")
        assertEquals("E_BUSY", g.cause)
        g.onOut(6, 1, redraw = true, painted = true, renew = true)
        g.acked(6)
        assertNull(g.cause)
        assertEquals(TermPhase.LIVE, g.phase)
    }

    @Test
    fun aHoleKeepsEverythingButCtrlCAndRepliesBack() {
        val g = live().apply { sent(1, TermKind.PASTE, true) }
        assertFalse(g.maySend(TermKind.KEYS, a), "keys inside a paste")
        assertFalse(g.maySend(TermKind.KEYS, byteArrayOf(3)), "Ctrl-C inside a paste is a violation too")
        assertFalse(g.maySend(TermKind.MOUSE, a), "and so is a click")
        assertTrue(g.maySend(TermKind.PASTE, a))
        assertFalse(g.mayRenew(), "a TIN is not answered")
        g.onInAck(1, 1, "refused", "E_IN_EXPIRED")
        assertFalse(g.maySend(TermKind.PASTE, a))
        assertFalse(g.maySend(TermKind.KEYS, a))
        assertFalse(g.maySend(TermKind.MOUSE, a))
        assertFalse(g.maySend(TermKind.KEYS, byteArrayOf(3, 13)))
        assertTrue(g.maySend(TermKind.KEYS, byteArrayOf(3)))
        assertTrue(g.maySend(TermKind.REPLY, a))
        assertTrue(g.mayRenew())
        assertFalse(g.mayAck(6), "above what came")
        g.end()
        assertFalse(g.maySend(TermKind.REPLY, a))
        assertFalse(g.mayRenew())
    }

    /** The daemon answers each of these with BYE E_PROTO, a strike for the whole server. */
    @Test
    fun whatTheDaemonTakesForAViolationIsNotSent() {
        for (kind in TermKind.entries) {
            val g = live()
            assertFalse(g.maySend(kind, ByteArray(0)), "$kind empty")
            assertTrue(g.maySend(kind, ByteArray(16_384)), "$kind 16 KiB")
            assertFalse(g.maySend(kind, ByteArray(16_385)), "$kind over 16 KiB")
        }
        val g = live()
        for (i in 1L..4_096L) {
            assertTrue(g.maySend(TermKind.KEYS, a), "$i")
            g.sent(i, TermKind.KEYS, false)
        }
        for (kind in TermKind.entries) assertFalse(g.maySend(kind, a), "$kind over 4096 unanswered")
        assertFalse(g.maySend(TermKind.KEYS, byteArrayOf(3)), "Ctrl-C over 4096 unanswered")
        g.onInAck(1, 1, "applied", null)
        assertTrue(g.maySend(TermKind.KEYS, a))
    }

    @Test
    fun phasesAroundAGen() {
        val moves = mapOf(
            TermPhase.IDLE to mapOf(TermEvent.SHOWN to TermPhase.LOCKED),
            TermPhase.LOCKED to mapOf(TermEvent.HIDDEN to TermPhase.IDLE, TermEvent.LOST to TermPhase.HEALING),
            TermPhase.LIVE to mapOf(TermEvent.HIDDEN to TermPhase.IDLE, TermEvent.LOST to TermPhase.HEALING),
            TermPhase.HALTED to mapOf(TermEvent.HIDDEN to TermPhase.IDLE, TermEvent.LOST to TermPhase.HEALING),
            TermPhase.HEALING to mapOf(TermEvent.BACK to TermPhase.LOCKED),
            TermPhase.DEAD to emptyMap(),
        )
        for (p in TermPhase.entries) for (e in TermEvent.entries) {
            val want = if (e == TermEvent.ENDED) TermPhase.DEAD else moves.getValue(p)[e] ?: p
            assertEquals(want, p.on(e), "$p on $e")
        }
    }
}
