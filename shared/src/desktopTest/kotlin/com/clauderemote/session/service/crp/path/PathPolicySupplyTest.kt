package com.clauderemote.session.service.crp.path

import com.clauderemote.session.service.crp.carrier.CarrierFail
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the user's decision gives the next looks at the direct path, and what takes it away again. */
class PathPolicySupplyTest {
    private val p = PathPolicy().also { it.opened(CrpPath.SSH, 0) }
    private val at = 1_000_000L

    private fun nobody(now: Long) { p.tried(now); p.failed(CarrierFail.UNREACHABLE, "A", now) }

    @Test fun theFirstTwoTimesNobodyIsThereCostSecondsAndTheThirdARest() {
        p.userDecided(at)
        assertEquals(0L, p.wanted("A", at))
        var now = at
        repeat(2) {
            nobody(now)
            assertEquals(3_000L, p.wanted("A", now)); assertEquals(3_000L, p.waitMs("A", now))
            assertFalse(p.mayProbe("A", now + 2_999)); assertFalse(p.mayOpen("A", now + 2_999))
            now += 3_000
            assertEquals(0L, p.wanted("A", now)); assertTrue(p.mayProbe("A", now))
        }
        nobody(now)
        assertNull(p.wanted("A", now)); assertEquals(5 * 60_000L, p.waitMs("A", now))
        assertEquals(NetPathWhy.UNREACHABLE, p.why("A", now))
    }

    @Test fun theDecisionLiftsTheSpacingOnce() {
        p.userDecided(at); p.tried(at)
        assertEquals(60_000L, p.wanted("A", at))
        p.userDecided(at + 1)
        assertEquals(0L, p.wanted("A", at + 1)); assertTrue(p.mayProbe("A", at + 1))
        p.tried(at + 1) // somebody answered, but there was no quiet
        assertEquals(60_000L, p.wanted("A", at + 1)); assertFalse(p.mayProbe("A", at + 60_000))
    }

    @Test fun anythingElseEndsIt() {
        for (fail in CarrierFail.entries - CarrierFail.UNREACHABLE) for (before in 0..1) {
            val q = PathPolicy().also { it.opened(CrpPath.SSH, 0) }; val plain = PathPolicy().also { it.opened(CrpPath.SSH, 0) }
            q.userDecided(at)
            repeat(before) { q.tried(at); q.failed(CarrierFail.UNREACHABLE, "A", at) }
            val now = at + 3_000
            for (x in listOf(q, plain)) { x.tried(now); x.failed(fail, "A", now) }
            assertEquals(plain.waitMs("A", now), q.waitMs("A", now), "$fail"); assertEquals(plain.why("A", now), q.why("A", now), "$fail")
            assertNull(q.wanted("A", now), "$fail")
            q.networkChanged(); plain.networkChanged()
            for (x in listOf(q, plain)) { x.tried(now + 1); x.failed(CarrierFail.UNREACHABLE, "A", now + 1) }
            assertEquals(plain.waitMs("A", now + 1), q.waitMs("A", now + 1), "$fail: nothing is left of it")
        }
        p.userDecided(at); p.opened(CrpPath.DIRECT, at); nobody(at + 1)
        assertEquals(5 * 60_000L, p.waitMs("A", at + 1), "it was reached")
    }

    /** A word of the server against this device is no "not yet", and no attempt came before it. */
    @Test fun aDenialEndsIt() {
        p.userDecided(at); p.denied("A", at)
        assertNull(p.wanted("A", at)); assertEquals(NetPathWhy.TURNED_AWAY, p.why("A", at)); assertEquals(30 * 60_000L, p.waitMs("A", at))
    }

    @Test fun aNewConnectionOverSshLeavesIt() {
        p.userDecided(at); p.opened(CrpPath.SSH, at); nobody(at)
        assertEquals(3_000L, p.wanted("A", at))
    }

    @Test fun itLastsAMinute() {
        p.userDecided(at)
        nobody(at + 56_999)
        assertEquals(3_000L, p.wanted("A", at + 56_999))
        nobody(at + 59_999)
        assertNull(p.wanted("A", at + 59_999))
        val q = PathPolicy().also { it.opened(CrpPath.SSH, 0) }
        q.userDecided(at); q.tried(at + 57_000); q.failed(CarrierFail.UNREACHABLE, "A", at + 57_000)
        assertNull(q.wanted("A", at + 57_000), "a pause that would outlast it is a rest")
    }

    @Test fun neitherTheBackgroundNorAFallNorTheLimitOfAMinuteIsLifted() {
        p.userDecided(at); nobody(at)
        p.foreground(false); assertNull(p.wanted("A", at)); p.foreground(true)
        p.fell(at); p.fell(at)
        assertNull(p.wanted("A", at)); assertEquals(NetPathWhy.FELL, p.why("A", at))
        p.userDecided(at)
        repeat(3) { p.tried(at) }
        assertFalse(p.mayOpen("A", at + 59_999)); assertTrue(p.mayOpen("A", at + 60_000))
    }

    @Test fun withoutADecisionNothingChanges() {
        nobody(at)
        assertNull(p.wanted("A", at)); assertEquals(5 * 60_000L, p.waitMs("A", at))
        p.networkChanged()
        assertEquals(60_000L, p.wanted("A", at))
    }

    /** [PathPolicy.waitMs] and [PathPolicy.mayOpen] agree also with a supply. */
    @Test fun theWaitAgreesWithThePermission() {
        val r = kotlin.random.Random(11)
        var short = 0
        repeat(3_000) { round ->
            val p = PathPolicy(); var now = at
            repeat(r.nextInt(2, 12)) {
                now += listOf(10L, 1_500L, 3_000L, 61_000L)[r.nextInt(4)]
                when (r.nextInt(6)) {
                    0, 1 -> p.userDecided(now)
                    2 -> p.opened(if (r.nextBoolean()) CrpPath.DIRECT else CrpPath.SSH, now)
                    else -> { p.mayOpen("a", now); p.tried(now); p.failed(if (r.nextInt(5) > 0) CarrierFail.UNREACHABLE else CarrierFail.GATE, "a", now) }
                }
            }
            val wait = p.waitMs("a", now)!!
            assertEquals(wait == 0L, p.mayOpen("a", now), "round $round")
            if (wait > 0) { assertFalse(p.mayOpen("a", now + wait - 1), "round $round"); assertTrue(p.mayOpen("a", now + wait), "round $round") }
            if (wait in 1..3_000) short++
        }
        assertTrue(short > 100, "$short")
    }
}
