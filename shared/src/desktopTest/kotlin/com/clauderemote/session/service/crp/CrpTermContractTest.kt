package com.clauderemote.session.service.crp

import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpType
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [CrpTermContract] refuses what the real daemon refuses, with its words, and nothing else. */
class CrpTermContractTest {
    @Test fun everyFrameOfTheVectorsIsJudgedAsByTheDaemon() {
        var byes = 0
        var frames = 0
        for (no in listOf("51", "52", "53", "54", "55", "56", "57", "58", "59", "62", "63", "64", "70", "71")) {
            for ((conn, all) in CrpGolden.frames(CrpGolden.byNumber(no)).groupBy { it.conn }) {
                val c = CrpTermContract()
                all.forEachIndexed { i, f ->
                    val type = CrpType.valueOf(f.typeName)
                    val frame = CrpFrame(type, type.code, f.header, f.blob)
                    if (f.dir == "s2c") return@forEachIndexed c.daemon(frame)
                    val bye = all.getOrNull(i + 1)?.takeIf { it.typeName == "BYE" }?.let { CrpGolden.str(it.header["msg"]) }
                    assertEquals(bye, c.client(frame), "$no/$conn frame $i ${f.typeName} ${f.header}")
                    if (bye != null) byes++
                    frames++
                }
            }
        }
        assertTrue(byes == 11 && frames > 100, "$byes of $frames")
    }

    private val c = CrpTermContract()
    private fun frame(type: CrpType, blob: String? = null, more: JsonObjectBuilder.() -> Unit) = CrpFrame(type, type.code, buildJsonObject(more), blob?.toByteArray())
    private fun sub(gen: Long, sid: String = "s", cols: Int = 80, marker: String = "m") =
        c.client(frame(CrpType.SUB) { put("st", "term.pty"); put("sid", sid); put("gen", gen); put("cols", cols); put("rows", 24); put("marker", marker) })
    private fun tin(n: Long, k: String = "k", more: Boolean = false, gen: Long = 1, sid: String = "s", blob: String = "a", see: String? = null) =
        c.client(frame(CrpType.TIN, blob) { put("sid", sid); put("gen", gen); put("n", n); put("k", k); put("exp", 1); if (more) put("more", true); see?.let { put("see", it) } })
    private fun tinack(n: Long, st: String) = c.daemon(frame(CrpType.TINACK) { put("sid", "s"); put("gen", 1); put("from", n); put("n", n); put("st", st) })
    private fun ack(o: Long) = c.client(frame(CrpType.ACK) { putJsonObject("acks") { putJsonObject("term.pty") { putJsonObject("s") { put("gen", 1); put("o", o) } } } })
    private fun tout(o: Long, renew: Boolean = false) =
        c.daemon(frame(CrpType.TOUT, "x") { put("sid", "s"); put("gen", 1); put("o", o); put("painted", true); if (renew) { put("redraw", true); put("renew", true) } })
    private fun tsize(renew: Boolean, cols: Int = 80) =
        c.client(frame(CrpType.TSIZE) { put("sid", "s"); put("gen", 1); put("cols", cols); put("rows", 24); if (renew) put("renew", true) })

    @Test fun whatTheVectorsLeaveOut() {
        assertEquals("gen never subscribed", tin(1))
        assertEquals("bad SUB of term.pty", sub(1, cols = 19)); assertEquals("bad SUB of term.pty", sub(1, marker = ".."))
        assertNull(sub(1)); assertEquals("SUB gen not above the last one", sub(1))
        assertEquals("gen of another sid", tin(1, sid = "t"))
        assertEquals("bad TIN", tin(1, blob = "")); assertEquals("bad TIN", tin(1, blob = "a".repeat(16_385))); assertEquals("bad TIN", tin(1, more = true))
        for (k in listOf("m", "r")) assertEquals("bad TIN", tin(1, k, see = "box"), k)
        assertNull(tin(1, see = "none")); assertNull(tin(2, "p", see = "box"))
        assertEquals("ACK above sent", ack(1)); tout(1); assertNull(ack(1)); assertEquals("bad TSIZE", tsize(false, cols = 501))
        assertNull(sub(2)); assertNull(tin(9), "the gen has ended")
    }

    @Test fun aPasteStaysOpenUntilItsEndOrARefusal() {
        sub(1); tout(1); ack(1)
        assertNull(tin(1, "p", more = true)); assertNull(tin(2, "r"))
        for (k in listOf("k", "m")) assertEquals("TIN k or m inside a paste", tin(3, k), k)
        tinack(2, "applied"); assertEquals("TIN k or m inside a paste", tin(3))
        assertNull(tin(3, "p")); assertNull(tin(4, "m"), "the last piece closes it")
        assertNull(tin(5, "p", more = true)); tinack(5, "refused")
        assertNull(tin(6, "p", more = true)); assertNull(tin(7), "behind a refusal none opens"); tinack(7, "refused")
        tsize(renew = true); tout(2, renew = true); assertNull(tin(8, "p", more = true)); assertNull(tin(9)); tinack(9, "refused")
        ack(2); assertNull(tin(10, "p", more = true)); assertEquals("TIN k or m inside a paste", tin(11), "the renewed image lets it run")
    }

    @Test fun answersMayBeOwedOnlySoMany() {
        sub(1)
        for (n in 1L..4_096) assertNull(tin(n))
        assertEquals("too many TIN without an answer", tin(4_097)); tinack(1, "applied"); assertNull(tin(4_097))
    }
}
