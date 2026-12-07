package com.clauderemote.connection

import com.clauderemote.model.SshServer
import com.clauderemote.session.BudgetFixture
import com.clauderemote.session.service.CommFlags
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.FakeSession
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * H16 (dávka F): a transport sshd refused a channel on (`full`) used to stay full for its whole life, and with a room
 * check every counted channel on it — the polls of every tab riding it — was skipped until the transport ended. Now a
 * full transport lets one short counted channel through at a time, at most every [ServerTransportPool.fullProbeEveryMs]
 * (the probe), and `full` ends once a channel sshd confirmed after the refusal has settled. A refused counted channel
 * makes the transport full again; a lease after the end keeps the occupancy below the one sshd refused, until sshd
 * confirmed an open at that occupancy (kolo 2, RA-2), which raises the limit one step (kolo 3, V2A-1). A probe is claimed as such (`probe = true`, kolo 2, RA-3) and
 * given back as such; a LONG channel or an older poll does not stop it (RA-1), and one sshd did not refuse gives the pace
 * back once (RA-4). On e5351d8 this class does not compile (no probe pace, no [ServerTransportPool.isFull]).
 */
class FullTransportTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)

    @BeforeTest fun setUp() { ChannelOpen.resetForTest(); CommFlags.resetForTest() }
    @AfterTest fun tearDown() { ChannelOpen.resetForTest(); CommFlags.resetForTest() }

    /**
     * A poll's exec: sshd confirms its open (or refuses it with [refuse], JSch's reason code in the exit status), its
     * output ends at once and sshd closes it on [serverClose] (exit status 0, then CLOSE).
     */
    private class Poll(private val sess: Session, private val refuse: Int? = null) : ChannelExec() {
        @Volatile private var confirmed = false
        @Volatile private var closed = false
        @Volatile private var status = -1
        override fun getSession(): Session = sess
        override fun setCommand(command: String) {}
        override fun connect(connectTimeout: Int) {
            if (refuse != null) { status = refuse; closed = true; throw JSchException("channel is not opened.") }
            confirmed = true
        }
        override fun isConnected(): Boolean = confirmed && !closed
        override fun isClosed(): Boolean = closed
        override fun isEOF(): Boolean = true
        override fun getExitStatus(): Int = status
        fun serverClose() { status = 0; closed = true }
        override fun disconnect() { closed = true }
    }

    private fun pool(
        vararg shells: Int,
        flags: CommFlags.Effective = LEGACY,
        execWired: Boolean = false,
    ): Pair<ServerTransportPool, List<FakeSession>> {
        val pool = ServerTransportPool(ServerStorage(FakeKeyValueStore()), flagsOf = { flags }, execWired = { execWired })
        pool.fullProbeEveryMs = 300
        val sessions = shells.map { n -> FakeSession().also { BudgetFixture.injectTransport(pool, it, n) } }
        return pool to sessions
    }

    /** A counted short channel on [s] that sshd confirms; it ends (EOF) and lingers until [Poll.serverClose]. */
    private suspend fun confirmedPoll(pool: ServerTransportPool, s: Session, probe: Boolean = false): Poll {
        val ch = Poll(s)
        ChannelOpen.connect(ch, 1_000)
        ChannelOpen.disconnect(ch)
        pool.releaseChannel(s, probe)
        return ch
    }

    /** A counted short channel on [s] that sshd refuses (with [code]); given back at once. */
    private suspend fun refusedPoll(pool: ServerTransportPool, s: Session, probe: Boolean = false, code: Int = 2) {
        val ch = Poll(s, refuse = code)
        assertFailsWith<JSchException> { ChannelOpen.connect(ch, 1_000) }
        ChannelOpen.disconnect(ch)
        pool.releaseChannel(s, probe)
    }

    /** The probe of a full transport (what `reserveTabChannel` takes when the transport has no ordinary room). */
    private suspend fun probe(pool: ServerTransportPool, s: Session, short: Boolean = true): Boolean =
        pool.reserveFallbackChannel(s, short = short, probe = true)

    /** A refusal sshd gave to a channel the pool does not count (a has-session probe, FolderBrowser, …). */
    private fun uncountedRefusal(s: Session) {
        val ch = Poll(s, refuse = 2)
        assertFailsWith<JSchException> { ChannelOpen.connect(ch, 1_000) }
        ChannelOpen.disconnect(ch)
    }

    /** The refusal itself counts as the first probe: the next one comes a pace later. */
    private fun afterThePace() = Thread.sleep(350)

    /** Tries [claim] (which takes a slot when it succeeds) until it does, at most [ms]; evaluated once per try. */
    private fun claimWithin(ms: Long, claim: suspend () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (runBlocking { claim() }) return true
            Thread.sleep(10)
        }
        return false
    }

    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end && !cond()) Thread.sleep(10)
        return cond()
    }

    /**
     * (i) + the zadání's test: probe, still settling = still full, settled = not full; a second refusal = full again.
     * Six shells (RT-2): a long channel would have room there, only the probe rule keeps it off.
     */
    @Test fun aFullTransportWithOnlyShellsLetsAProbeThroughAndItsSettlingEndsFull() = runBlocking {
        val (pool, ss) = pool(6)
        val s = ss.single()
        pool.reportFull(s)
        assertFalse(pool.fallbackHeadroom(s, short = true), "full: no room for anything the look sees")
        assertFalse(probe(pool, s), "the refusal was just now: no probe yet")
        afterThePace()
        assertFalse(probe(pool, s, short = false), "a long channel or a transfer never probes (6 shells: it would have room)")
        assertFalse(pool.reserveFallbackChannel(s, short = true), "an ordinary claim gets nothing on a full transport")
        assertTrue(probe(pool, s), "one short counted channel goes through: the probe")
        val probe = confirmedPoll(pool, s, probe = true)
        assertTrue(pool.isFull(s), "its slot came back, but sshd still holds the channel: still full")
        Thread.sleep(300)
        assertTrue(pool.isFull(s), "still settling")
        probe.serverClose()
        assertTrue(waitFor(3_000) { !pool.isFull(s) }, "settled: full ends")
        assertTrue(pool.fallbackHeadroom(s, short = true), "the polls have room again")
        pool.reportFull(s)
        assertTrue(pool.isFull(s), "another refused shell: full again")
    }

    /** (ii) A refused probe proves nothing: full stays, even with an open confirmed before the refusal. */
    @Test fun aRefusedProbeLeavesTheTransportFull() = runBlocking {
        val (pool, ss) = pool(8)
        val s = ss.single()
        assertTrue(pool.reserveFallbackChannel(s, short = true))
        confirmedPoll(pool, s).serverClose()                      // confirmed BEFORE the refusal
        assertTrue(waitFor(3_000) { pool.fallbackHeadroom(s, short = true) })
        Thread.sleep(5)
        pool.reportFull(s)
        afterThePace()
        assertTrue(probe(pool, s), "the probe")
        refusedPoll(pool, s, probe = true)
        Thread.sleep(500)
        assertTrue(pool.isFull(s), "the probe was refused: nothing says sshd has room")
    }

    /** (iii) Never two probes at once. */
    @Test fun aFullTransportLetsOneProbeAtATime() = runBlocking {
        val (pool, ss) = pool(6)
        val s = ss.single()
        pool.reportFull(s)
        afterThePace()
        assertTrue(probe(pool, s), "the probe")
        Thread.sleep(400)
        assertFalse(probe(pool, s), "a second one while the first still runs: no (6 shells would have room)")
    }

    /** (iv) The next probe only after the pace, also when the last one is over. */
    @Test fun theNextProbeComesOnlyAfterThePace() = runBlocking {
        val (pool, ss) = pool(8)
        val s = ss.single()
        pool.reportFull(s)
        afterThePace()
        assertTrue(probe(pool, s))
        refusedPoll(pool, s, probe = true)
        Thread.sleep(250)                                          // the refused probe's slot is back (grace), the pace is not over
        assertFalse(probe(pool, s), "the probe was just now and sshd refused it: skip")
        assertTrue(claimWithin(2_000) { probe(pool, s) }, "after the pace: the next probe")
    }

    /** (v) D-F4-2: a counted channel sshd refuses makes the transport full, as a refused shell does. */
    @Test fun aRefusedCountedChannelMakesTheTransportFull() = runBlocking {
        val (pool, ss) = pool(8)
        val s = ss.single()
        assertTrue(pool.reserveFallbackChannel(s, short = true))
        refusedPoll(pool, s)
        assertTrue(pool.isFull(s), "refused: full")
        Thread.sleep(250)                                          // its slot is back (grace)
        assertFalse(probe(pool, s), "the refusal counts as a probe: the next poll waits for the pace")
        assertTrue(claimWithin(2_000) { probe(pool, s) }, "then one probe")
    }

    /** (vi) D-F4-3: after the end of full a new shell only below the occupancy sshd refused — the legacy lease … */
    @Test fun aLeaseAfterTheEndOfFullNeedsTheOccupancyToDrop() = leaseAfterTheEndOfFull(LEGACY)

    /** … and the pooled (v2) one. */
    @Test fun aPooledLeaseAfterTheEndOfFullNeedsTheOccupancyToDrop() = leaseAfterTheEndOfFull(POOLED)

    private fun leaseAfterTheEndOfFull(flags: CommFlags.Effective) = runBlocking {
        val (pool, ss) = pool(1, flags = flags)
        val s = ss.single()
        val l1 = Any(); val l2 = Any(); val l3 = Any()
        assertSame(s, pool.lease(SERVER, 1_000, l1))
        assertSame(s, pool.lease(SERVER, 1_000, l2))
        pool.reportFull(s)                                        // the 3rd shell refused: occupancy 3
        pool.release(l2)
        afterThePace()
        assertTrue(probe(pool, s), "the probe")
        confirmedPoll(pool, s, probe = true).serverClose()
        assertTrue(waitFor(3_000) { !pool.isFull(s) })
        // occupancy 2: a lease would make it 3 again, the refused one — it goes to a new transport (none reachable here)
        val again = runCatching { pool.lease(SERVER, 1_000, l3) }.getOrNull()
        assertTrue(again !== s, "no lease back into the occupancy sshd refused")
        pool.release(l1)
        assertSame(s, pool.lease(SERVER, 1_000, l3), "below it: leased")
    }

    /**
     * (vii) The end of full belongs to the transport whose channel settled: B's probe, which sshd confirmed but still
     * holds, keeps B full while A's settled probe ends A's.
     */
    @Test fun theEndOfFullIsTheTransportsWhoseChannelSettled() = runBlocking {
        val (pool, ss) = pool(8, 8)
        val (a, b) = ss
        pool.reportFull(a)
        pool.reportFull(b)
        afterThePace()
        assertTrue(probe(pool, b))
        val probeB = confirmedPoll(pool, b, probe = true)          // confirmed after B's refusal, not settled yet
        assertTrue(probe(pool, a))
        confirmedPoll(pool, a, probe = true).serverClose()
        assertTrue(waitFor(3_000) { !pool.isFull(a) }, "a settled probe on A ends A's full")
        Thread.sleep(300)
        assertTrue(pool.isFull(b), "B stays full: its own probe still lingers")
        probeB.serverClose()
        assertTrue(waitFor(3_000) { !pool.isFull(b) }, "B's probe settled: B's full ends")
    }

    // ---- kolo 2 ---------------------------------------------------------------------------------------------------------

    /**
     * RA-1: a LONG channel (a watcher's tail on the tab transport while the exec transport is down) and a poll that still
     * runs do not stop the probe: one refused poll used to keep the transport full, and every poll of its tabs skipped,
     * for as long as the LONG channel lived. On the tree of round 1: no probe in 2 s.
     */
    @Test fun aLongChannelOrAnOlderPollDoesNotStopTheProbe() = runBlocking {
        val (pool, ss) = pool(6)
        val s = ss.single()
        assertTrue(pool.reserveFallbackChannel(s, short = false), "the LONG stream takes its slot (6 shells + 1 + 2 <= 10)")
        assertTrue(pool.reserveFallbackChannel(s, short = true), "a poll")
        assertTrue(pool.reserveFallbackChannel(s, short = true), "another poll, still running when full begins")
        refusedPoll(pool, s)                                      // the first poll refused: full
        assertTrue(pool.isFull(s))
        assertTrue(claimWithin(2_000) { probe(pool, s) }, "a pace later the probe goes through beside the LONG channel")
        confirmedPoll(pool, s, probe = true).serverClose()
        assertTrue(waitFor(3_000) { !pool.isFull(s) }, "and its settling ends full")
    }

    /**
     * RA-2: one refusal (of an uncounted channel here) capped the transport at the occupancy it had then for good. sshd
     * confirming polls while the counted occupancy (the poll included) is at that limit proves the capacity: the limit
     * goes up a step (kolo 3), and a second shell is leased there again. On the tree of round 1: never.
     */
    @Test fun aConfirmedOpenAtTheLimitLiftsIt() = runBlocking {
        val (pool, ss) = pool(1)
        val s = ss.single()
        uncountedRefusal(s)
        Thread.sleep(5)
        assertTrue(pool.reserveFallbackChannel(s, short = true), "not full yet: the poll is counted (occupancy 2)")
        confirmedPoll(pool, s).serverClose()                      // folds the refusal in (full at 2), its settling ends it
        assertTrue(waitFor(3_000) { !pool.isFull(s) }, "full came and went")
        assertTrue(runCatching { pool.lease(SERVER, 300, Any()) }.getOrNull() !== s, "limited: no second shell at 2")
        repeat(2) {
            assertTrue(claimWithin(2_000) { pool.reserveFallbackChannel(s, short = true) })
            confirmedPoll(pool, s).serverClose()                  // confirmed at occupancy 2 = the limit
            Thread.sleep(250)
        }
        assertSame(s, pool.lease(SERVER, 1_000, Any()), "sshd took 2 again and again: the limit went up")
    }

    /** RA-2, the other side: a poll sshd confirmed BELOW the limit proves nothing, the limit stays. */
    @Test fun aConfirmedOpenBelowTheLimitKeepsIt() = runBlocking {
        val (pool, ss) = pool(1)
        val s = ss.single()
        val l1 = Any()
        assertSame(s, pool.lease(SERVER, 1_000, l1))
        assertTrue(pool.reserveFallbackChannel(s, short = true))  // occupancy 3
        uncountedRefusal(s)
        refusedPoll(pool, s)                                      // folds a refusal at 3: full, the limit will be 3
        afterThePace()
        assertTrue(probe(pool, s))
        confirmedPoll(pool, s, probe = true).serverClose()
        assertTrue(waitFor(3_000) { !pool.isFull(s) })
        pool.release(l1)                                          // occupancy 1
        assertTrue(pool.reserveFallbackChannel(s, short = true))  // 2 < 3
        confirmedPoll(pool, s).serverClose()
        Thread.sleep(400)
        assertSame(s, pool.lease(SERVER, 1_000, Any()), "occupancy 2 after the lease: below 3")
        assertTrue(runCatching { pool.lease(SERVER, 300, Any()) }.getOrNull() !== s, "a confirmation at 2 did not lift the limit of 3")
    }

    /** RA-2: the occupancy fell below the limit before the open was confirmed: that confirmation proves nothing. */
    @Test fun aDropBelowTheLimitStartsTheProofOver() = runBlocking {
        val (pool, ss) = pool(1)
        val s = ss.single()
        val l1 = Any()
        assertSame(s, pool.lease(SERVER, 1_000, l1))
        assertTrue(pool.reserveFallbackChannel(s, short = true))  // occupancy 3
        refusedPoll(pool, s)                                      // full at 3: the limit will be 3
        afterThePace()
        assertTrue(probe(pool, s))
        confirmedPoll(pool, s, probe = true).serverClose()
        assertTrue(waitFor(3_000) { !pool.isFull(s) })            // occupancy 2 (the injected shell + l1)
        assertTrue(pool.reserveFallbackChannel(s, short = true))  // 3 = the limit: the proof would start here …
        pool.release(l1)                                          // … but the occupancy drops to 2 before the open
        confirmedPoll(pool, s).serverClose()                      // confirmed at 2
        Thread.sleep(400)
        assertSame(s, pool.lease(SERVER, 1_000, Any()), "occupancy 2 after the lease: below 3")
        assertTrue(runCatching { pool.lease(SERVER, 300, Any()) }.getOrNull() !== s, "the limit of 3 stays")
    }

    /**
     * RA-4: a probe whose channel opened with a bare `connect` (the session-id tick, the stop-hook: ChannelOpen sees
     * nothing) proves nothing and gives the pace back: the next probe may start at once. The one after it keeps the pace.
     */
    @Test fun aProbeSshdDidNotRefuseGivesThePaceBackOnce() = runBlocking {
        val (pool, ss) = pool(8)
        pool.fullProbeEveryMs = 2_000
        val s = ss.single()
        pool.reportFull(s)
        /** The probe's channel opens with a bare connect, sshd confirms and closes it; the probe comes back (after the grace). */
        suspend fun bareProbe() {
            val ch = Poll(s)
            ch.connect(3_000)
            ch.serverClose()
            ChannelOpen.disconnect(ch)
            pool.releaseChannel(s, probe = true)
            assertTrue(waitFor(2_000) { runBlocking { pool.settlingOf(s) } == 0 }, "fixture: the probe came back")
        }
        assertTrue(claimWithin(3_000) { probe(pool, s) }, "the first probe, a pace after the refusal")
        bareProbe()
        assertTrue(pool.isFull(s), "nothing ChannelOpen saw: still full")
        assertTrue(probe(pool, s), "at once, not a pace (2 s) later: the pace came back")
        bareProbe()
        assertFalse(probe(pool, s), "the retry gave nothing back: the pace holds")
        assertTrue(claimWithin(3_000) { probe(pool, s) }, "a pace later")
        confirmedPoll(pool, s, probe = true).serverClose()
        assertTrue(waitFor(3_000) { !pool.isFull(s) }, "a probe through ChannelOpen ends full")
    }

    /**
     * RA-5: sshd refuses a channel AFTER the probe was confirmed, and no release has folded that refusal into `full` yet:
     * the probe's settling must not end `full`. On the tree of round 1 it did.
     */
    @Test fun aRefusalAfterTheProofThatNoReleaseFoldedInKeepsItFull() = runBlocking {
        val (pool, ss) = pool(8)
        val s = ss.single()
        pool.reportFull(s)
        afterThePace()
        assertTrue(probe(pool, s))
        val probe = confirmedPoll(pool, s, probe = true)          // confirmed after the refusal, lingers
        Thread.sleep(5)
        uncountedRefusal(s)                                       // sshd refuses AFTER the confirmation
        probe.serverClose()
        Thread.sleep(800)
        assertTrue(pool.isFull(s), "the proof came before the latest refusal: still full")
    }

    /** RT-1 (D-F4-2): after the end of full an ordinary release does not fold the old refusal in again. */
    @Test fun anOrdinaryReleaseAfterTheEndOfFullLeavesItNotFull() = runBlocking {
        val (pool, ss) = pool(8)
        val s = ss.single()
        assertTrue(pool.reserveFallbackChannel(s, short = true))
        refusedPoll(pool, s)
        assertTrue(pool.isFull(s))
        assertTrue(claimWithin(2_000) { probe(pool, s) })
        confirmedPoll(pool, s, probe = true).serverClose()
        assertTrue(waitFor(3_000) { !pool.isFull(s) }, "full ended")
        assertTrue(pool.reserveFallbackChannel(s, short = true), "an ordinary poll")
        val next = confirmedPoll(pool, s)                         // lingers until serverClose
        assertFalse(pool.isFull(s), "an ordinary release after the end of full: not full again")
        next.serverClose()
    }

    /** RT-3: a refusal AFTER the probe's confirmation (a shell spill) moves the start: the probe's settling keeps it full. */
    @Test fun aLaterRefusedShellMovesTheStartOfFull() = runBlocking {
        val (pool, ss) = pool(8)
        val s = ss.single()
        pool.reportFull(s)
        afterThePace()
        assertTrue(probe(pool, s), "probe")
        val probe = confirmedPoll(pool, s, probe = true)          // confirmed, lingering
        Thread.sleep(5)
        pool.reportFull(s)                                        // a later refusal (a shell spill)
        probe.serverClose()
        Thread.sleep(800)
        assertTrue(pool.isFull(s), "the proof came before the last refusal: still full")
    }

    // ---- kolo 3 ---------------------------------------------------------------------------------------------------------

    /**
     * V2T-1: sshd refuses a channel (r1) after the probe's release had looked, then confirms another open: the probe's
     * settling ends `full` against r1 (RA-5). That end took r1 in, so the next ordinary release must not fold it in again
     * (`full` once more, and a limit from the occupancy of that moment). On the tree of round 2 it did.
     */
    @Test fun aRefusalTheEndOfFullAlreadyOutlivedIsNotFoldedInAgain() = runBlocking {
        val (pool, ss) = pool(8)
        val s = ss.single()
        pool.reportFull(s)
        afterThePace()
        assertTrue(probe(pool, s), "the probe")
        val p = confirmedPoll(pool, s, probe = true)              // its release looked for refusals, it lingers
        Thread.sleep(5)
        uncountedRefusal(s)                                       // r1, after that look
        Thread.sleep(5)
        val c = Poll(s); ChannelOpen.connect(c, 1_000); c.serverClose(); ChannelOpen.disconnect(c)  // confirmed after r1
        p.serverClose()
        assertTrue(waitFor(3_000) { !pool.isFull(s) }, "fixture: an open confirmed after the refusal, the probe settled: full ends")
        assertTrue(pool.reserveFallbackChannel(s, short = true), "an ordinary poll")
        val next = confirmedPoll(pool, s)                         // lingers until serverClose
        val fullAgain = pool.isFull(s)
        next.serverClose()
        assertFalse(fullAgain, "an ordinary release after the end of full folded the refusal the end had outlived in again")
    }

    /**
     * V2A-1: a token whose holder opens no channel (a session-id tick that hit its cache) counts in the occupancy, so a
     * poll sshd confirmed beside it "proves" an occupancy sshd never held. Such a proof costs one step of the limit at
     * most: 3 → 4, the lease to 4 stays off. Shell cap 8 here, so only the limit stops a lease. On the tree of round 2
     * the limit went altogether.
     */
    @Test fun aClaimWithoutAChannelLiftsTheLimitOneStepAtMost() = runBlocking {
        val (pool, ss) = pool(1, flags = POOLED_EXEC, execWired = true)
        val s = ss.single()
        setUpLimitOf3(pool, s)
        val a = Poll(s)
        assertTrue(pool.reserveFallbackChannel(s, short = true))  // A: occupancy 2
        assertTrue(pool.reserveFallbackChannel(s, short = true))  // X, opens nothing: 3 = the limit, the proof starts
        Thread.sleep(2)
        ChannelOpen.connect(a, 1_000)                             // A confirmed after that; sshd holds 2 channels
        ChannelOpen.disconnect(a); a.serverClose()
        pool.releaseChannel(s)                                    // A back: the (false) proof
        Thread.sleep(400)
        pool.releaseChannel(s)                                    // X back: occupancy 1
        Thread.sleep(400)
        assertSame(s, pool.lease(SERVER, 1_000, Any()), "occupancy 2")
        assertSame(s, pool.lease(SERVER, 1_000, Any()), "occupancy 3: the one step the false proof costs")
        assertTrue(runCatching { pool.lease(SERVER, 300, Any()) }.getOrNull() !== s, "occupancy 4: not a step further")
    }

    /** V2A-1, the control: the same without the empty token — A confirmed at 2 proves nothing, the limit of 3 stays. */
    @Test fun withoutTheEmptyTokenTheLimitStays() = runBlocking {
        val (pool, ss) = pool(1, flags = POOLED_EXEC, execWired = true)
        val s = ss.single()
        setUpLimitOf3(pool, s)
        assertTrue(pool.reserveFallbackChannel(s, short = true))
        confirmedPoll(pool, s).serverClose()
        Thread.sleep(400)
        assertSame(s, pool.lease(SERVER, 1_000, Any()), "occupancy 2")
        assertTrue(runCatching { pool.lease(SERVER, 300, Any()) }.getOrNull() !== s, "the limit of 3 stays")
    }

    /** V2T-2 (RT-8): code 1 (ADMINISTRATIVELY_PROHIBITED) is a refusal as 2 is: a counted channel refused with it makes the transport full. */
    @Test fun aCountedChannelRefusedWithCode1MakesTheTransportFull() = runBlocking {
        val (pool, ss) = pool(8)
        val s = ss.single()
        assertTrue(pool.reserveFallbackChannel(s, short = true))
        refusedPoll(pool, s, code = 1)
        assertTrue(pool.isFull(s), "refused with code 1: full")
    }

    /** Limit 3 on [s] (1 injected shell): a refusal folded in at occupancy 3, ended by a confirmed probe; occupancy 1 after. */
    private suspend fun setUpLimitOf3(pool: ServerTransportPool, s: Session) {
        val l1 = Any()
        assertSame(s, pool.lease(SERVER, 1_000, l1))
        assertTrue(pool.reserveFallbackChannel(s, short = true))  // 3
        refusedPoll(pool, s)                                      // full at 3
        assertTrue(claimWithin(2_000) { probe(pool, s) })
        confirmedPoll(pool, s, probe = true).serverClose()
        assertTrue(waitFor(3_000) { !pool.isFull(s) })
        pool.release(l1)                                          // occupancy 1
        Thread.sleep(50)
    }

    private companion object {
        val LEGACY = CommFlags.Effective(pool = false, exec = false, hooks = false, lazy = false, fgDeadlink = false, warmTabs = 0, bgParkGraceS = 0)
        val POOLED = LEGACY.copy(pool = true)
        /** With the exec transport up the shell cap is 8 (`execWired`): only the limit stops a lease below it. */
        val POOLED_EXEC = LEGACY.copy(pool = true, exec = true)
        val SERVER = SshServer(id = "srv-f", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
    }
}
