package com.clauderemote.session.service.crp.path

import com.clauderemote.session.service.crp.carrier.CarrierFail
import com.clauderemote.session.service.crp.path.CrpPath.DIRECT
import com.clauderemote.session.service.crp.path.CrpPath.SSH
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PathPolicyTest {
    private val min = 60_000L
    private val hour = 60 * min
    private val p = PathPolicy()

    private fun opens(now: Long) = p.mayOpen("A", now)
    private fun probes(now: Long) = p.mayProbe("A", now)
    private fun fail(f: CarrierFail, now: Long) { p.tried(now); p.failed(f, "A", now); p.opened(SSH, now) }

    @Test
    fun aNeededConnectionIsTriedDirectlyFirst() = assertTrue(opens(0))

    @Test
    fun nothingIsTriedInTheBackground() {
        p.opened(SSH, 0)
        p.networkChanged()
        p.foreground(false)
        assertFalse(opens(hour))
        assertFalse(probes(hour))
        p.foreground(true)
        assertTrue(opens(hour))
        assertTrue(probes(hour))
    }

    /** Whoever turned this device away answered; only that nobody did is a matter of the address. */
    @Test
    fun anotherAddressEndsOnlyTheRestAfterNobodyAnswered() {
        for (fail in CarrierFail.entries) for (addr in listOf("a", "b")) {
            val p = PathPolicy()
            p.failed(fail, "one", 0, "a")
            p.addressed(addr)
            assertEquals(addr == "b" && fail in listOf(CarrierFail.UNREACHABLE, CarrierFail.TIMEOUT), p.mayOpen("one", 1), "$fail $addr")
        }
    }

    @Test
    fun aProbeNeedsAnEventAndEachEventGivesOne() {
        p.opened(SSH, 0)
        for (t in 0..48) assertFalse(probes(t * hour), "a probe without an event after $t h")
        p.networkChanged()
        assertTrue(probes(49 * hour))
        p.tried(49 * hour)
        for (t in 50..60) assertFalse(probes(t * hour), "a second probe of one event")
        p.foreground(true) // it was there already: no return
        assertFalse(probes(61 * hour))
        p.foreground(false); p.foreground(true)
        assertTrue(probes(61 * hour))
    }

    @Test
    fun aProbeWaitsAMinuteAfterTheLastAttemptAndIsNotLost() {
        p.tried(0); p.opened(SSH, 0)
        p.networkChanged()
        assertFalse(probes(min - 1))
        assertTrue(probes(min))
    }

    @Test
    fun aRunningDirectConnectionIsNotProbed() {
        p.opened(DIRECT, 0)
        p.networkChanged()
        assertFalse(probes(hour))
    }

    @Test
    fun aFailureRestsUntilItsTimeOrAnEvent() {
        val short = 5 * min
        val long = 30 * min
        for ((f, rest) in listOf(
            CarrierFail.UNREACHABLE to short, CarrierFail.TIMEOUT to short, CarrierFail.GATE to long,
            CarrierFail.ALPN to long, CarrierFail.TLS to long, CarrierFail.CLOSED_BEFORE_MAGIC to long,
        )) {
            for (event in listOf<(PathPolicy) -> Unit>({ it.networkChanged() }, { it.foreground(false); it.foreground(true) })) {
                val p = PathPolicy()
                p.tried(0); p.failed(f, "A", 0); p.opened(SSH, 0)
                assertFalse(p.mayOpen("A", rest - 1), "$f")
                assertTrue(p.mayOpen("A", rest), "$f")
                event(p)
                assertTrue(p.mayOpen("A", 1), "$f after an event")
            }
        }
    }

    @Test
    fun aKeyMismatchClosesTheDirectPathUntilTheUserDecides() {
        fail(CarrierFail.PIN_MISMATCH, 0)
        assertEquals("A", p.refused)
        p.networkChanged(); p.foreground(false); p.foreground(true)
        assertFalse(opens(1000 * hour))
        assertFalse(probes(1000 * hour))
        assertTrue(p.mayOpen("B", 1000 * hour), "a new pairing is a decision of the user")
        p.userDecided()
        assertNull(p.refused)
        assertTrue(opens(1000 * hour))
        assertTrue(probes(1000 * hour))
    }

    @Test
    fun aDeviceWithoutTls13IsNeverAskedAgain() {
        fail(CarrierFail.UNSUPPORTED, 0)
        p.networkChanged(); p.foreground(false); p.foreground(true); p.userDecided()
        assertFalse(opens(1000 * hour))
    }

    @Test
    fun twoFallsWithinTenMinutesGiveSshHalfAnHour() {
        p.opened(DIRECT, 0)
        p.fell(0)
        assertTrue(opens(1))
        p.fell(10 * min)
        assertTrue(opens(10 * min), "ten minutes apart: not in a row")
        p.fell(10 * min + 1)
        p.foreground(false); p.foreground(true)
        assertFalse(opens(40 * min), "a return to the foreground does not end this rest")
        assertTrue(opens(40 * min + 1))
        p.fell(40 * min); p.fell(40 * min + 1)
        assertFalse(opens(41 * min))
        p.networkChanged()
        assertTrue(opens(41 * min))
        p.fell(41 * min)
        assertTrue(opens(41 * min), "the falls of the old network do not count in the new one")
    }

    /** A way that swallows everything looks well up to the magic each time: another network is no proof against it. */
    @Test
    fun twoSilentFallsOutliveTheNetwork() {
        p.opened(DIRECT, 0)
        p.fell(0, silent = true)
        p.networkChanged()
        assertTrue(opens(1))
        p.fell(min, silent = true)
        p.networkChanged()
        assertFalse(opens(31 * min - 1))
        assertTrue(opens(31 * min))
        p.fell(40 * min, silent = true); p.fell(41 * min)
        assertFalse(opens(42 * min))
        p.networkChanged()
        assertTrue(opens(42 * min), "one of the two was an ordinary loss")
    }

    @Test
    fun theUsersDecisionAsksForAProbe() {
        p.failed(CarrierFail.PIN_MISMATCH, "A", 0)
        p.opened(SSH, 0)
        assertFalse(probes(hour))
        p.userDecided()
        assertTrue(probes(hour))
        p.failed(CarrierFail.CLOSED_BEFORE_MAGIC, "A", hour)
        assertFalse(opens(hour + 1))
        p.userDecided()
        assertTrue(opens(hour + 1), "and does not wait for the end of a rest")
    }

    /** Also what no other network ends, and one more fall does not bring it back. */
    @Test
    fun theUserEndsTheRestAfterTwoFalls() {
        for ((what, pairing, decide) in listOf<Triple<String, String, (PathPolicy) -> Unit>>(
            Triple("decided", "A") { it.userDecided() },
            Triple("paired again", "B") {},
        )) {
            val p = PathPolicy()
            assertTrue(p.mayOpen("A", 0))
            p.opened(DIRECT, 0)
            repeat(2) { p.failed(CarrierFail.TIMEOUT, "A", 0); p.fell(0, silent = true) }
            p.opened(SSH, 0)
            p.networkChanged()
            assertFalse(p.mayOpen("A", 1), what)
            decide(p)
            assertTrue(p.mayProbe(pairing, 1), what)
            assertTrue(p.mayOpen(pairing, 1), what)
            p.fell(2, silent = true)
            assertTrue(p.mayOpen(pairing, 3), "$what: the falls before it do not count")
            p.fell(3, silent = true)
            assertFalse(p.mayOpen(pairing, 4), "$what: two new ones do")
        }
    }

    @Test
    fun anotherPairingEndsTheRestOfAFailureToo() {
        assertTrue(opens(0))
        fail(CarrierFail.CLOSED_BEFORE_MAGIC, 0)
        assertFalse(opens(1))
        assertTrue(p.mayOpen("B", 1))
    }

    /** The server's list can end the direct path before anybody asked for it. */
    @Test
    fun theFirstQuestionEndsNoRest() {
        p.failed(CarrierFail.CLOSED_BEFORE_MAGIC, "", 0)
        assertFalse(opens(1))
    }

    @Test
    fun twoMovesADayWithoutAChangeOfTheNetwork() {
        p.opened(SSH, 0)
        p.opened(DIRECT, 1 * hour)
        p.opened(SSH, 2 * hour)
        p.foreground(false); p.foreground(true)
        assertFalse(opens(3 * hour))
        assertFalse(probes(3 * hour))
        assertFalse(probes(25 * hour - 1))
        assertTrue(probes(25 * hour), "the first move is a day old")
        p.networkChanged()
        assertTrue(probes(3 * hour))
    }

    @Test
    fun aLossLeadsToSshBeyondTheLimitAndCounts() {
        p.opened(SSH, 0); p.opened(DIRECT, 1); p.opened(SSH, 2); p.opened(SSH, 3)
        assertFalse(opens(4))
        p.opened(DIRECT, 5); p.opened(SSH, 6)
        assertFalse(opens(5 + 24 * hour - 1))
        assertTrue(opens(5 + 24 * hour))
    }

    @Test
    fun reconnectingDirectlyIsNoMove() {
        repeat(10) { p.opened(DIRECT, it.toLong()) }
        p.opened(SSH, 11)
        assertTrue(opens(12))
    }

    @Test
    fun twentyNetworksAMinuteMakeFourAttemptsOfItAndOneProbe() {
        var opened = 0
        var probed = 0
        for (t in 0 until 10 * min step 3_000) {
            p.networkChanged()
            if (opens(t)) { opened++; fail(CarrierFail.UNREACHABLE, t) }
        }
        assertEquals(40, opened)
        val q = PathPolicy()
        q.opened(SSH, 0)
        for (t in 0 until 10 * min step 3_000) {
            q.networkChanged()
            if (q.mayProbe("A", t)) { probed++; q.tried(t); q.failed(CarrierFail.UNREACHABLE, "A", t) }
        }
        assertEquals(10, probed)
    }

    @Test
    fun onlyFullQuietLetsAConnectionMove() {
        val quiet = PathActivity(0, 0, terminalUnacked = false, terminalWaiting = false, dialogOpen = false, lastKeyAt = 1_000)
        assertTrue(PathPolicy.quiet(quiet, 4_000))
        assertTrue(PathPolicy.quiet(quiet.copy(lastKeyAt = null), 0))
        assertFalse(PathPolicy.quiet(quiet, 3_999))
        for (busy in listOf(
            quiet.copy(inFlight = 1), quiet.copy(sendsInFlight = 1), quiet.copy(terminalUnacked = true),
            quiet.copy(terminalWaiting = true), quiet.copy(dialogOpen = true),
        )) assertFalse(PathPolicy.quiet(busy, hour), "$busy")
    }

    /** [PathPolicy.waitMs] says the same as [PathPolicy.mayOpen], and the moment it names is the first one. */
    @Test fun theWaitAgreesWithThePermissionWhateverHappened() {
        val r = kotlin.random.Random(7)
        var yes = 0; var timed = 0; var never = 0
        repeat(3_000) { round ->
            val p = PathPolicy()
            var now = 1_000_000L
            repeat(r.nextInt(1, 14)) {
                now += listOf(10L, 5_000L, 61_000L, 6 * 60_000L)[r.nextInt(4)]
                val pairing = if (r.nextInt(8) == 0) "b" else "a"
                when (r.nextInt(9)) {
                    0 -> p.networkChanged()
                    1 -> p.foreground(r.nextInt(3) > 0)
                    2 -> p.failed(CarrierFail.entries.filter { it != CarrierFail.UNSUPPORTED || round % 20 == 0 }.random(r), pairing, now)
                    3 -> p.fell(now, r.nextBoolean())
                    4 -> p.userDecided()
                    5, 6 -> p.opened(if (r.nextBoolean()) CrpPath.DIRECT else CrpPath.SSH, now)
                    else -> { p.mayOpen(pairing, now); p.tried(now) }
                }
            }
            val wait = p.waitMs("a", now)
            if (wait != null && wait > 0) assertTrue(p.waitMs("a", now + wait - 1) != 0L, "round $round: earlier than said")
            assertEquals(wait == 0L, p.mayOpen("a", now), "round $round: wait=$wait")
            when (wait) {
                0L -> yes++
                null -> { never++; assertFalse(p.mayOpen("a", now + 48 * 3_600_000L), "round $round: time brings it after all") }
                else -> { timed++; assertFalse(p.mayOpen("a", now + wait - 1), "round $round"); assertTrue(p.mayOpen("a", now + wait), "round $round") }
            }
        }
        assertTrue(minOf(yes, timed, never) > 100, "$yes $timed $never")
    }
}
