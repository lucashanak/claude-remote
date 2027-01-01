package com.clauderemote.session.service.crp

import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.ExecUnavailableReason
import com.clauderemote.session.service.crp.layer.CrpFirst
import com.clauderemote.session.service.crp.layer.CrpNext
import com.clauderemote.session.service.crp.layer.CrpNext.CONFIRM
import com.clauderemote.session.service.crp.layer.CrpNext.FAIL
import com.clauderemote.session.service.crp.layer.CrpNext.RESULT
import com.clauderemote.session.service.crp.layer.CrpNext.SKIP
import com.clauderemote.session.service.crp.layer.CrpNext.STAGE_A
import com.clauderemote.session.service.crp.layer.CrpOutcome
import com.clauderemote.session.service.crp.layer.ProbeAnswers
import com.clauderemote.session.service.crp.layer.TaggedExec
import com.clauderemote.session.service.crp.layer.crpNext
import com.clauderemote.session.service.crp.rpc.CrpRefusal
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** [crpNext]: every cell of the table of batch 3 (chapter 4.2), written out here, not computed. */
class CrpFirstStateTest {
    private val empty = ProbeAnswers(negative = { it.isBlank() }, positive = { it.isNotBlank() })
    private val reads = TaggedExec.CMD - TaggedExec.WRITES.keys

    private fun done(out: String, rc: Int = 0) = CrpOutcome.Done(ExecResult(out, rc))

    /** The columns: one-off read, periodic read, claudemd.save, fav.write and fav.move, logship. */
    private val table: List<Pair<CrpOutcome, List<CrpNext>>> = listOf(
        CrpOutcome.NotRun("off") to listOf(STAGE_A, STAGE_A, STAGE_A, STAGE_A, FAIL),
        CrpOutcome.NotRun("prescan") to listOf(STAGE_A, STAGE_A, STAGE_A, STAGE_A, FAIL),
        CrpOutcome.NotRun("denied") to listOf(STAGE_A, STAGE_A, STAGE_A, STAGE_A, FAIL),
        CrpOutcome.NotRun("busy") to listOf(STAGE_A, SKIP, STAGE_A, STAGE_A, FAIL),
        CrpOutcome.Expired to listOf(STAGE_A, SKIP, STAGE_A, STAGE_A, FAIL),
    ) + ExecUnavailableReason.entries.map { CrpOutcome.Unknown(it) to listOf(STAGE_A, SKIP, STAGE_A, FAIL, FAIL) } + listOf(
        done("", rc = -1) to listOf(STAGE_A, SKIP, STAGE_A, FAIL, FAIL),
        done("x", rc = -1) to listOf(STAGE_A, SKIP, STAGE_A, FAIL, FAIL),
        done("") to listOf(CONFIRM, CONFIRM, RESULT, RESULT, RESULT),
        done("", rc = 9) to listOf(CONFIRM, CONFIRM, RESULT, RESULT, RESULT),
        done("x") to listOf(RESULT, RESULT, RESULT, RESULT, RESULT),
        done("x", rc = 9) to listOf(RESULT, RESULT, RESULT, RESULT, RESULT),
    )

    @Test
    fun everyCellOfTheTable() {
        for ((o, cells) in table) for (left in listOf(1L, 0L, -5L)) {
            fun want(i: Int) = cells[i].let { if (left <= 0 && (it == STAGE_A || it == CONFIRM)) FAIL else it }
            for (tag in reads) {
                assertEquals(want(0), crpNext(tag, o, periodic = false, leftMs = left, negative = empty), "$tag $o $left")
                assertEquals(want(1), crpNext(tag, o, periodic = true, leftMs = left, negative = empty), "$tag $o $left periodic")
            }
            // a write is never left out and never asked twice, whatever the caller says
            for (periodic in listOf(false, true)) for (neg in listOf(empty, null)) {
                assertEquals(want(2), crpNext("claudemd.save", o, periodic, left, neg), "claudemd.save $o $left")
                assertEquals(want(3), crpNext("fav.write", o, periodic, left, neg), "fav.write $o $left")
                assertEquals(want(3), crpNext("fav.move", o, periodic, left, neg), "fav.move $o $left")
                assertEquals(want(4), crpNext("logship", o, periodic, left, neg), "logship $o $left")
            }
        }
        // without a rule for a negative answer, an empty one is a result
        for (tag in reads) assertEquals(RESULT, crpNext(tag, done(""), periodic = false, leftMs = 1, negative = null))
    }

    @Test
    fun theTagsAndTheirGroups() {
        assertEquals(15, TaggedExec.CMD.size)
        assertEquals(emptySet(), TaggedExec.CMD intersect TaggedExec.ALL)
        assertEquals(mapOf("fav.write" to "fav", "fav.move" to "fav", "claudemd.save" to "claudemd", "logship" to "logship"), TaggedExec.WRITES)
        assertEquals(CrpRefusal.Kind.BUSY.wire, CrpOutcome.BUSY)
    }

    @Test
    fun aReadWithoutTheLayerIsStageAWithTheWholeTime() = runTest {
        CrpFirst.layer = null // an orchestrator of another class that nobody shut down may have left its own
        val lefts = ArrayList<Long>()
        assertEquals("out", CrpFirst.read("srv", TaggedExec.SESS_LIST, "true", 10_000) { lefts += it; "out" })
        assertNull(CrpFirst.read("srv", TaggedExec.SESS_LIST, "true", 5_000, periodic = true) { lefts += it; null })
        assertEquals(listOf(10_000L, 5_000L), lefts)
    }
}
