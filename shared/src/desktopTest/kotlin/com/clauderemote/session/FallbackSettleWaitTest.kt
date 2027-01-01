package com.clauderemote.session

import com.clauderemote.connection.ChannelOpen
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.FakeSession
import com.jcraft.jsch.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * N-EK1 (dávka E, round 2): a counted slot of a tab transport comes back only once sshd freed its channel (H1). A
 * one-off a user waits for (`execRun`, `execRead`, `useChannel` falling back to a tab transport) that finds no room ONLY
 * because such a slot still settles waits for it; a poll (`ExecKind.POLL`) skips its turn; and with nothing settling
 * "no room" comes at once, as on 1bdcbd5. The situation: the kill switch with 8 shells packed on one transport (one
 * short slot, the one of the reserve).
 */
class FallbackSettleWaitTest {
    private val tabs = TabManager()
    private val storage = ServerStorage(FakeKeyValueStore())
    private val server = SshServer(id = "srv-1", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private var orchestrator: SessionOrchestrator? = null
    private lateinit var fake: FakeSession

    @BeforeTest fun setUp() {
        CommFlags.resetForTest()
        ChannelOpen.resetForTest()
        com.clauderemote.session.service.crp.layer.CrpProcessState.resetForTest()
        storage.addServer(server)
    }

    @AfterTest fun tearDown() {
        crpScope.cancel()
        com.clauderemote.session.service.crp.layer.CrpProcessState.resetForTest()
        orchestrator?.shutdownForTest()
        CommFlags.resetForTest()
        ChannelOpen.resetForTest()
    }

    /** An exec whose output ended; sshd closes it on [serverClose]. */
    private class Ended(private val sess: Session) : ChannelExec() {
        @Volatile private var open = true
        override fun getSession(): Session = sess
        override fun isConnected(): Boolean = open
        override fun isClosed(): Boolean = !open
        override fun isEOF(): Boolean = true
        fun serverClose() { open = false }
        override fun disconnect() { open = false }
    }

    /**
     * A one-off's own exec: it answers "ok" at once and sshd closes it with the answer (exit 0, never connected as far as
     * the linger rule sees: it lingers not at all).
     */
    private class Answers : ChannelExec() {
        override fun connect(connectTimeout: Int) {}
        override fun setCommand(command: String) {}
        override fun setInputStream(`in`: java.io.InputStream?) {}
        override fun getInputStream(): java.io.InputStream = "ok\n".byteInputStream()
        override fun getExitStatus(): Int = 0
        override fun isConnected(): Boolean = false
        override fun disconnect() {}
    }

    /** [exec] = false: the kill switch; true: exec routing on but no exec transport (NOT_UP), the gate path's fallback. */
    private fun setup(exec: Boolean = false, answer: () -> ChannelExec = { Answers() }): SessionOrchestrator {
        CommFlags.set(CommFlags.Raw(exec = exec))
        val o = SessionOrchestrator(storage, tabs, null).also { orchestrator = it }
        if (exec) assertTrue(o.connectionRegistry.execActive(server.id), "fixture: exec routing is on (the gate path)")
        val pool = o.connectionRegistry.transportPool(server.id)
        fake = FakeSession { _ -> answer() }
        BudgetFixture.injectTransport(pool, fake, 8)
        tabs.addTab(ClaudeSession(id = "t1", server = server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
            tmuxSessionName = "claude-server-a", connectionType = ConnectionType.SSH))
        o.connectionRegistry.putSsh("t1", BudgetFixture.connectedManager(storage, fake, pool))
        repeat(7) { o.connectionRegistry.putSsh("peer-$it", BudgetFixture.connectedManager(storage, fake, pool)) }
        return o
    }

    /** The one short slot was taken by a poll that just read its output to EOF and gave the slot back: it settles. */
    private fun settlingSlot(o: SessionOrchestrator): Ended = runBlocking {
        val pool = o.connectionRegistry.transportPool(server.id)
        assertTrue(pool.reserveFallbackChannel(fake, short = true), "fixture: the poll takes the one slot")
        val ch = Ended(fake)
        ChannelOpen.disconnect(ch)
        pool.releaseChannel(fake)
        assertTrue(!pool.fallbackHeadroom(fake, short = true), "fixture: the slot still settles")
        ch
    }

    private fun ms(t0: Long) = (System.nanoTime() - t0) / 1_000_000

    @Test fun withNothingSettlingNoRoomComesAtOnce() = runBlocking {
        val o = setup()
        val pool = o.connectionRegistry.transportPool(server.id)
        assertTrue(pool.reserveFallbackChannel(fake, short = true), "another one-off holds the slot (it does not settle)")
        var t0 = System.nanoTime()
        val e = assertFailsWith<ExecUnavailable> { o.connectionRegistry.useChannel(server.id, ExecKind.SHORT) { "ran" } }
        assertEquals(ExecUnavailableReason.NOT_UP, e.reason)
        assertTrue(ms(t0) < 100, "no room at once: ${ms(t0)}ms")
        t0 = System.nanoTime()
        assertNull(o.connectionRegistry.execRead(server.id, "true"))
        assertTrue(ms(t0) < 100, "no room at once: ${ms(t0)}ms")
    }

    @Test fun aOneOffWaitsForASlotThatStillSettlesAndRunsInIt() = runBlocking {
        val o = setup()
        val ch = settlingSlot(o)
        val run = async(Dispatchers.IO) { o.connectionRegistry.useChannel(server.id, ExecKind.SHORT) { "ran" } }
        delay(400)
        assertTrue(!run.isCompleted, "it waits while sshd still holds the session")
        ch.serverClose()
        assertEquals("ran", withTimeout(3_000) { run.await() }, "and runs once the slot came back")
    }

    @Test fun aPollSkipsItsTurnInsteadOfWaitingForASettlingSlot() = runBlocking {
        val o = setup()
        val ch = settlingSlot(o)
        val t0 = System.nanoTime()
        assertNull(o.connectionRegistry.execRead(server.id, "true", kind = ExecKind.POLL), "no room: the poll skips")
        assertTrue(ms(t0) < 100, "at once: ${ms(t0)}ms")
        ch.serverClose()
    }
    // ---- kolo 3 (ověření E-K-2) ----------------------------------------------------------------------------------------

    /** N2-2: a periodic caller (health ping, usage, git status) skips its turn instead of waiting for a settling slot. */
    @Test fun aPeriodicReadSkipsItsTurnInsteadOfWaiting() = runBlocking {
        val o = setup()
        val ch = settlingSlot(o)
        val t0 = System.nanoTime()
        assertNull(o.connectionRegistry.execRead(server.id, "true", totalMs = 10_000, periodic = true))
        assertTrue(ms(t0) < 100, "at once: ${ms(t0)}ms")
        assertNull(o.connectionRegistry.execRun(server.id, "true", totalMs = 10_000, periodic = true))
        assertTrue(ms(t0) < 200, "at once: ${ms(t0)}ms")
        ch.serverClose()
    }

    /**
     * R3 + N2-3: a slot that never settles (sshd never closes, the wait for its CLOSE is longer than the call) ends the
     * wait within the caller's own budget: the acquire timeout of a channel, what is left of a read's `totalMs` after the
     * floor of the session's route (LAN here).
     */
    @Test fun aSlotThatNeverSettlesEndsTheWaitWithinTheCallersBudget() = runBlocking {
        ChannelOpen.tuning = ChannelOpen.Tuning(closeWaitMs = 60_000)
        val o = setup()
        settlingSlot(o)
        withTimeout(10_000) {
            var t0 = System.nanoTime()
            val e = assertFailsWith<ExecUnavailable> { o.connectionRegistry.useChannel(server.id, ExecKind.SHORT, acquireTimeoutMs = 400) { "ran" } }
            assertEquals(ExecUnavailableReason.NOT_UP, e.reason)
            assertTrue(ms(t0) in 350..1_500, "the acquire timeout of 400 ms, not the 61 s bound: ${ms(t0)}ms")
            t0 = System.nanoTime()
            assertNull(o.connectionRegistry.execRead(server.id, "true", totalMs = 2_000))
            // N3-1 (round 4): this transport is LAN, so the read keeps LAN's 0.3 s floor for itself (round 3 took off CF's 1.5 s)
            assertTrue(ms(t0) in 1_600..2_500, "2 s minus the LAN floor of 0.3 s: ${ms(t0)}ms")
        }
    }

    /** R7: once the slot settled nothing is counted as settling any more, and a fallback without room fails at once. */
    @Test fun afterTheSlotSettledNothingSettlesAndNoRoomIsImmediateAgain() = runBlocking {
        val o = setup()
        val pool = o.connectionRegistry.transportPool(server.id)
        val ch = settlingSlot(o)
        assertEquals(1, pool.settlingOf(fake))
        ch.serverClose()
        withTimeout(3_000) { while (!pool.fallbackHeadroom(fake, short = true)) delay(10) }
        assertEquals(0, pool.settlingOf(fake), "the settling count came back to 0")
        assertTrue(pool.reserveFallbackChannel(fake, short = true), "a one-off holds the slot now (not settling)")
        val t0 = System.nanoTime()
        assertFailsWith<ExecUnavailable> { o.connectionRegistry.useChannel(server.id, ExecKind.SHORT) { "ran" } }
        assertTrue(ms(t0) < 100, "no room at once: ${ms(t0)}ms")
    }

    /**
     * N2-1: one-offs that wait for a settling slot take it under the lock that saw it free, and wait again after a wake-up
     * that brought nothing — a poll hammering the same slot cannot starve them: every one runs within its budget.
     */
    @Test fun waitingOneOffsTakeTheSlotAheadOfAPollAndAllRunWithinTheirBudget() = runBlocking {
        val o = setup()
        val pool = o.connectionRegistry.transportPool(server.id)
        val ch = settlingSlot(o)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val polls = java.util.concurrent.atomic.AtomicInteger()
        val poller = async(Dispatchers.IO) {
            // a poll that grabs the slot whenever it sees it free and gives it back at once (an uncounted-reap poll)
            while (!stop.get()) {
                if (pool.reserveFallbackChannel(fake, short = true)) { polls.incrementAndGet(); delay(5); pool.releaseChannel(fake) }
                delay(1)
            }
        }
        val runs = (1..4).map { i ->
            async(Dispatchers.IO) {
                runCatching { o.connectionRegistry.useChannel(server.id, ExecKind.SHORT, acquireTimeoutMs = 5_000) { delay(30); "ran$i" } }
            }
        }
        delay(200)
        ch.serverClose()
        val results = withTimeout(10_000) { runs.map { it.await() } }
        stop.set(true); poller.await()
        assertEquals((1..4).map { "ran$it" }, results.map { it.getOrNull() }, "every one-off ran: ${results.map { it.exceptionOrNull()?.message }} (polls ${polls.get()})")
    }
    /**
     * N2-2: the callers that run in an interval (their turn may be skipped) say so, so their fallback never waits for a
     * settling slot; the one-offs keep the default. A wiring gate over the sources (the pollers run only with a live app).
     */
    @Test fun thePeriodicCallersSayThatTheyArePeriodic() {
        fun src(name: String) = java.io.File("src/commonMain/kotlin/com/clauderemote/session/service/$name").readText()
        // B2a C5: health and git status carry their CRP tag now; still periodic
        assertTrue(Regex("""execRead\(\s*serverId, com\.clauderemote\.session\.service\.crp\.layer\.TaggedExec\.HEALTH_CMD, totalMs = 10_000, periodic = true,""")
            .containsMatchIn(src("ServerHealthService.kt")), "the health ping")
        assertTrue("execRead(serverId, cmd, totalMs = 20_000, periodic = true, tag = " in src("GitStatusService.kt"), "the git status probe")
        val usage = src("UsageService.kt")
        assertTrue("execRead(serverId, ccusageCmd(), totalMs = 45_000)\n" in usage, "the dashboard's one-shot ccusage read (a user waits for it)")
        assertTrue("execRead(serverId, cmd, totalMs = 10_000, periodic = true)" in usage, "the rate-limit poll")
        assertTrue("execRead(serverId, rateLimitCmd(serverConfigDir(accountSlug)), totalMs = 10_000)\n" in usage,
            "the usage page's one-shot refresh (a user waits for it) keeps the default")
        // dávka F, N3-2: the reconciler's runs pass on whether they are the loop's (periodic) or a one-off
        assertTrue("registry.execRead(serverId, cmd, totalMs, periodic = periodic, tag = com.clauderemote.session.service.crp.layer.TaggedExec.RECONCILE)" in
            src("SessionPersistenceService.kt"), "the reconcile rounds")
    }
    // ---- kolo 4 ---------------------------------------------------------------------------------------------------------

    /** N3-1 (D18): on a LAN transport a one-off with 1.5 s waits for the settling slot (the LAN floor is 0.3 s) and runs. */
    @Test fun aLanOneOffWithATightBudgetWaitsForTheSettlingSlotAndRuns() = runBlocking {
        val o = setup()
        val ch = settlingSlot(o)
        val read = async(Dispatchers.IO) { o.connectionRegistry.execRead(server.id, "echo ok", totalMs = 1_500) }
        delay(300)
        assertTrue(!read.isCompleted, "it waits (on 1bdcbd5+E-K-3 the CF floor left 0 ms of the 1.5 s to wait)")
        ch.serverClose()
        assertEquals("ok", withTimeout(3_000) { read.await() }?.trim(), "and runs in the slot once it came back")
    }

    /** N3-1: on a Cloudflare transport the same one-off keeps the 1.5 s floor for the command, so it does not wait. */
    @Test fun aCloudflareOneOffWithTheSameBudgetDoesNotWait() = runBlocking {
        val o = setup()
        ChannelOpen.markCloudflare(fake)
        val ch = settlingSlot(o)
        val t0 = System.nanoTime()
        assertNull(o.connectionRegistry.execRead(server.id, "echo ok", totalMs = 1_500), "no room: nothing left to wait after the CF floor")
        assertTrue(ms(t0) < 100, "at once: ${ms(t0)}ms")
        ch.serverClose()
    }

    /**
     * N-EK11: exec routing on, the exec transport not up (NOT_UP), the fallback to a tab transport whose slot settles: a
     * periodic `execRun`/`execRead` skips its turn, a one-off waits and runs.
     */
    @Test fun onTheExecNotUpPathAPeriodicCallerSkipsAndAOneOffWaits() = runBlocking {
        val o = setup(exec = true)
        val ch = settlingSlot(o)
        val oneOff = async(Dispatchers.IO) { o.connectionRegistry.execRead(server.id, "echo ok", totalMs = 10_000) }
        var t0 = System.nanoTime()
        assertNull(o.connectionRegistry.execRead(server.id, "echo ok", totalMs = 10_000, periodic = true), "a periodic read skips")
        val readMs = ms(t0)
        t0 = System.nanoTime()
        assertNull(o.connectionRegistry.execRun(server.id, "echo ok", totalMs = 10_000, periodic = true), "a periodic run skips")
        val runMs = ms(t0)
        assertTrue(readMs < 1_000 && runMs < 1_000, "neither waited for the slot: read ${readMs}ms, run ${runMs}ms")
        assertTrue(!oneOff.isCompleted, "while the one-off still waits for it")
        ch.serverClose()
        assertEquals("ok", withTimeout(3_000) { oneOff.await() }?.trim())
    }

    /** N-EK12: on the same path `useChannel` waits for the settling slot at most its acquire timeout. */
    @Test fun onTheExecNotUpPathUseChannelWaitsAtMostItsAcquireTimeout() = runBlocking {
        ChannelOpen.tuning = ChannelOpen.Tuning(closeWaitMs = 60_000)
        val o = setup(exec = true)
        settlingSlot(o)
        withTimeout(10_000) {
            val t0 = System.nanoTime()
            val e = assertFailsWith<ExecUnavailable> { o.connectionRegistry.useChannel(server.id, ExecKind.SHORT, acquireTimeoutMs = 400) { "ran" } }
            assertEquals(ExecUnavailableReason.NOT_UP, e.reason)
            assertTrue(ms(t0) in 350..1_500, "its 400 ms, not the 61 s bound: ${ms(t0)}ms")
        }
    }

    // ---- dávka F ----------------------------------------------------------------------------------------------------

    /** A command's exec on a transport that answers [label] (which transport ran the command). */
    private class AnswersWith(private val label: String) : ChannelExec() {
        override fun connect(connectTimeout: Int) {}
        override fun setCommand(command: String) {}
        override fun setInputStream(`in`: java.io.InputStream?) {}
        override fun getInputStream(): java.io.InputStream = "$label\n".byteInputStream()
        override fun getExitStatus(): Int = 0
        override fun isConnected(): Boolean = false
        override fun disconnect() {}
    }

    /** One slot of [session]'s transport was taken by a poll that read its output to EOF and gave it back: it settles. */
    private fun settlingSlotOn(o: SessionOrchestrator, session: Session): Ended = runBlocking {
        val pool = o.connectionRegistry.transportPool(server.id)
        assertTrue(pool.reserveFallbackChannel(session, short = true), "fixture: the poll takes the one slot")
        val ch = Ended(session)
        ChannelOpen.disconnect(ch)
        pool.releaseChannel(session)
        assertTrue(!pool.fallbackHeadroom(session, short = true), "fixture: the slot still settles")
        ch
    }

    /**
     * N-EK16 / N4-1: TWO transports of the server, A and B, 8 shells each, one tab on each (`ta` on A, `tb` on B), each
     * with a slot that still settles. [cfOnA]: A rides Cloudflare and B is LAN, else the other way round — both
     * assignments run, so the test does not hang on the order in which the registry's map hands out its tabs.
     */
    private fun twoTransports(cfOnA: Boolean): Triple<SessionOrchestrator, Pair<Session, Ended>, Pair<Session, Ended>> {
        CommFlags.set(CommFlags.Raw(exec = false))
        val o = SessionOrchestrator(storage, tabs, null).also { orchestrator = it }
        val pool = o.connectionRegistry.transportPool(server.id)
        val a = FakeSession { _ -> AnswersWith("A") }
        val b = FakeSession { _ -> AnswersWith("B") }
        BudgetFixture.injectTransport(pool, a, 8)
        BudgetFixture.injectTransport(pool, b, 8)
        ChannelOpen.markCloudflare(if (cfOnA) a else b)
        for ((id, sess) in listOf("ta" to a, "tb" to b)) {
            tabs.addTab(ClaudeSession(id = id, server = server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
                tmuxSessionName = "claude-server-$id", connectionType = ConnectionType.SSH))
            o.connectionRegistry.putSsh(id, BudgetFixture.connectedManager(storage, sess, pool))
        }
        return Triple(o, a to settlingSlotOn(o, a), b to settlingSlotOn(o, b))
    }

    /**
     * N4-1 (D18): the budget of 1.5 s leaves nothing to wait for on the Cloudflare transport (its floor is 1.5 s) but
     * 1.2 s on the LAN one: the one-off waits for the LAN transport's slot and runs there. On e5351d8 the first tab's
     * transport was taken: Cloudflare first = null at once.
     */
    private fun aMixedPoolWaitsOnTheLanTransport(cfOnA: Boolean) = runBlocking {
        val (o, a, b) = twoTransports(cfOnA)
        val (lan, cf) = if (cfOnA) b to a else a to b
        val label = if (cfOnA) "B" else "A"
        val read = async(Dispatchers.IO) { o.connectionRegistry.execRead(server.id, "echo ok", totalMs = 1_500) }
        delay(300)
        assertTrue(!read.isCompleted, "cfOnA=$cfOnA: it waits for the LAN transport's settling slot (got ${if (read.isCompleted) read.await() else ""})")
        lan.second.serverClose()
        assertEquals(label, withTimeout(3_000) { read.await() }?.trim(), "cfOnA=$cfOnA: it ran on the LAN transport")
        cf.second.serverClose()
    }

    @Test fun aMixedPoolWaitsOnTheLanTransport_cfOnA() = aMixedPoolWaitsOnTheLanTransport(cfOnA = true)

    @Test fun aMixedPoolWaitsOnTheLanTransport_cfOnB() = aMixedPoolWaitsOnTheLanTransport(cfOnA = false)

    /**
     * N-EK15: `execOnTab` (the bootstrap's fallback) waits for a settling slot within its own budget — what is left of
     * `totalMs` after the LAN floor — never the settle bound (61 s here). Green on e5351d8 too: a guard against an
     * `execOnTab` that forgets its budget.
     */
    @Test fun execOnTabWaitsForASettlingSlotOnlyWithinItsBudget() = runBlocking {
        ChannelOpen.tuning = ChannelOpen.Tuning(closeWaitMs = 60_000)
        val o = setup()
        settlingSlot(o)
        withTimeout(10_000) {
            val t0 = System.nanoTime()
            assertNull(o.connectionRegistry.execOnTab(server.id, "true", totalMs = 2_000))
            assertTrue(ms(t0) in 1_600..2_500, "2 s minus the LAN floor of 0.3 s, not the 61 s bound: ${ms(t0)}ms")
        }
    }

    /**
     * N3-2 (D18), at the level of the real persistence service and registry: the reconciler's loop round skips its turn
     * when the only room is a slot that still settles (one line in the log), while a `checkClosed` — a one-off — waits
     * for it. On e5351d8 the loop round waited too (up to the 20 s budget).
     */
    @Test fun theReconcileLoopSkipsASettlingSlotWhileCheckClosedWaitsForIt() = runBlocking {
        ChannelOpen.tuning = ChannelOpen.Tuning(closeWaitMs = 60_000)
        val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
        val saved = com.clauderemote.util.FileLogger.platformLog
        com.clauderemote.util.FileLogger.platformLog = { _, tag, message, _ -> lines += "$tag: $message" }
        try {
            val o = setup(exec = true)
            val ch = settlingSlot(o)
            val rec = o.persistence.newExecReconciler()
            rec.register("t1")
            // the loop's first round starts 1 s after the register
            withTimeout(3_000) { while (lines.none { "reconcile round skipped" in it }) delay(20) }
            val closed = async(Dispatchers.IO) { rec.checkClosed("t1", delayMs = 0) }
            delay(400)
            assertTrue(!closed.isCompleted, "checkClosed (a one-off) waits for the settling slot")
            ch.serverClose()
            withTimeout(5_000) { closed.await() }
            rec.unregister("t1")
        } finally {
            com.clauderemote.util.FileLogger.platformLog = saved
        }
    }

    // ---- dávka F, kolo 2 --------------------------------------------------------------------------------------------

    /**
     * Two transports of the server, A ([shellsA] shells) and B ([shellsB] shells), one tab on each (`ta` on A, `tb` on
     * B), the commands answer "A"/"B". The registry's pool paces probes every 300 ms.
     */
    private fun twoPlainTransports(shellsA: Int, shellsB: Int): Triple<SessionOrchestrator, Session, Session> {
        CommFlags.set(CommFlags.Raw(exec = false))
        val o = SessionOrchestrator(storage, tabs, null).also { orchestrator = it }
        val pool = o.connectionRegistry.transportPool(server.id)
        pool.fullProbeEveryMs = 300
        val a = FakeSession { _ -> AnswersWith("A") }
        val b = FakeSession { _ -> AnswersWith("B") }
        BudgetFixture.injectTransport(pool, a, shellsA)
        BudgetFixture.injectTransport(pool, b, shellsB)
        for ((id, sess) in listOf("ta" to a, "tb" to b)) {
            tabs.addTab(ClaudeSession(id = id, server = server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
                tmuxSessionName = "claude-server-$id", connectionType = ConnectionType.SSH))
            o.connectionRegistry.putSsh(id, BudgetFixture.connectedManager(storage, sess, pool))
        }
        return Triple(o, a, b)
    }

    /**
     * RA-3: a full transport (8 shells, its probe free) and one that is not full with room: a one-off runs on the one with
     * room and the full one's probe stays free. Both assignments run (the registry hands out its tabs in hash order); on
     * the tree of round 1 the assignment whose full transport came first ran there as its probe.
     */
    private fun aOneOffRunsOnTheTransportThatIsNotFull(fullOnA: Boolean) = runBlocking {
        val (o, a, b) = if (fullOnA) twoPlainTransports(8, 2) else twoPlainTransports(2, 8)
        val pool = o.connectionRegistry.transportPool(server.id)
        val full = if (fullOnA) a else b
        pool.reportFull(full)
        delay(350)                                                  // the probe of the full transport is free now
        assertEquals(if (fullOnA) "B" else "A", o.connectionRegistry.execRead(server.id, "echo ok", totalMs = 3_000)?.trim(),
            "fullOnA=$fullOnA: it ran on the transport that is not full")
        assertTrue(pool.reserveFallbackChannel(full, short = true, probe = true), "fullOnA=$fullOnA: the probe was not spent")
        pool.releaseChannel(full, probe = true)
    }

    @Test fun aOneOffRunsOnTheTransportThatIsNotFull_fullOnA() = aOneOffRunsOnTheTransportThatIsNotFull(fullOnA = true)

    @Test fun aOneOffRunsOnTheTransportThatIsNotFull_fullOnB() = aOneOffRunsOnTheTransportThatIsNotFull(fullOnA = false)

    /** RA-3, the other side: no transport that is not full has room (B's one slot is held): the one-off is A's probe. */
    @Test fun withNoRoomElsewhereAOneOffIsTheProbeOfTheFullTransport() = runBlocking {
        val (o, a, b) = twoPlainTransports(8, 8)
        val pool = o.connectionRegistry.transportPool(server.id)
        assertTrue(pool.reserveFallbackChannel(b, short = true), "fixture: B's one slot is held (nothing settles)")
        pool.reportFull(a)
        delay(350)
        assertEquals("A", o.connectionRegistry.execRead(server.id, "echo ok", totalMs = 3_000)?.trim(), "it ran as A's probe")
        // it was given back as the probe: the next one can follow (RA-4: its answer was not seen by ChannelOpen, so at once)
        withTimeout(3_000) { while (!pool.reserveFallbackChannel(a, short = true, probe = true)) delay(20) }
        pool.releaseChannel(a, probe = true)
        pool.releaseChannel(b)
    }

    /**
     * H16 through the registry: on a full transport a tab's own channel (`reserveTabChannel`, its polls) is the probe —
     * one at a time — and its token gives it back as the probe, so the next one can follow.
     */
    @Test fun aTabsOwnChannelIsTheProbeOfItsFullTransport() = runBlocking {
        val (o, a, _) = twoPlainTransports(8, 2)
        val reg = o.connectionRegistry
        reg.transportPool(server.id).reportFull(a)
        delay(350)
        val first = reg.reserveTabChannel(server.id, a)
        assertTrue(first != null && first.counted, "the probe")
        assertNull(reg.reserveTabChannel(server.id, a), "one probe at a time")
        first.release()
        var next: com.clauderemote.session.service.TabChannel? = null
        withTimeout(3_000) { while (next == null) { next = reg.reserveTabChannel(server.id, a); if (next == null) delay(20) } }
        next!!.release()
    }

    /**
     * RT-4 (F1): only the Cloudflare transport has a settling slot; the LAN one has none and no room (its slot is held). A
     * one-off with 3 s waits for the Cloudflare slot and runs there: a candidate whose slots would not make room is not
     * one, even with the longer wait.
     */
    @Test fun onlyATransportWithASettlingSlotIsACandidate() = runBlocking {
        val (o, a, b) = twoPlainTransports(8, 8)
        val pool = o.connectionRegistry.transportPool(server.id)
        ChannelOpen.markCloudflare(a)
        assertTrue(pool.reserveFallbackChannel(b, short = true), "fixture: the LAN transport's one slot is held, nothing settles there")
        val ch = settlingSlotOn(o, a)
        val read = async(Dispatchers.IO) { o.connectionRegistry.execRead(server.id, "echo ok", totalMs = 3_000) }
        delay(300)
        assertTrue(!read.isCompleted, "it waits for the Cloudflare transport's settling slot (got ${if (read.isCompleted) read.await() else ""})")
        ch.serverClose()
        assertEquals("A", withTimeout(3_000) { read.await() }?.trim(), "and runs there")
        pool.releaseChannel(b)
    }

    // ---- dodatek B2a-3 (Q3, Q5/VT-2): a tagged call's tab fallback after CRP -------------------------------------------

    private val crpScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    /** A CRP layer over a fake daemon on [o]'s registry, brought up (real time); the daemon's connection is returned. */
    private suspend fun crpUp(o: SessionOrchestrator): com.clauderemote.session.service.crp.FakeCrd.Conn {
        val fakeCrd = com.clauderemote.session.service.crp.FakeCrd()
        val up = object : com.clauderemote.session.service.ExecTransportManager {
            override fun ensure(serverId: String) {}
            override fun session(serverId: String): Session? = null
            override suspend fun await(serverId: String, ms: Long): Session? = null
            override fun state(serverId: String) = kotlinx.coroutines.flow.MutableStateFlow<com.clauderemote.session.service.LinkState>(
                com.clauderemote.session.service.LinkState.Up("test"))
            override fun close(serverId: String) {}
            override fun onNetworkLost() {}
            override fun onNetworkAvailable() {}
            override fun generation(serverId: String): Long = 1
            override fun setKeepAlive(ms: Int) {}
        }
        val layer = com.clauderemote.session.service.crp.layer.CrpLayer(
            parent = crpScope, manager = up, lease = { error("no lease in this test") }, crdOn = { true }, crdFlow = { null },
            log = {}, windowReadable = { true }, transportOf = { _, _ -> fakeCrd }, queuedBytes = { null },
        )
        layer.attach(com.clauderemote.session.service.crp.layer.CrpAttach(
            com.clauderemote.session.service.crp.FakeAttemptStore(), "desktop-d14d0402", { System.nanoTime() / 1_000_000 }, "1.0.600"))
        o.connectionRegistry.crp = layer
        layer.route(server.id, com.clauderemote.session.service.crp.layer.TaggedExec.HEALTH, "x", null, 1_000, false) // starts it
        val c = fakeCrd.next(5_000)
        c.expect(com.clauderemote.session.service.crp.codec.CrpType.HELLO, 5_000)
        val w = com.clauderemote.session.service.crp.CrpGolden.frames(com.clauderemote.session.service.crp.CrpGolden.byNumber("02"))
            .first { it.typeName == "WELCOME" }.header.toMutableMap()
        w["maxFrame"] = kotlinx.serialization.json.JsonPrimitive(1 shl 20)
        w["feats"] = kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("rpc.exec")))
        c.raw(com.clauderemote.session.service.crp.codec.Crp.MAGIC + com.clauderemote.session.service.crp.codec.CrpCodec.encode(
            com.clauderemote.session.service.crp.codec.CrpType.WELCOME, kotlinx.serialization.json.JsonObject(w)))
        withTimeout(5_000) { while (layer.connection(server.id)?.state?.value !is com.clauderemote.session.service.crp.conn.CrpState.Up) delay(10) }
        return c
    }

    /** The daemon answers the next RPC after [afterMs] of real time: [out] (rc 0), or the error [code]. */
    private fun answerLater(c: com.clauderemote.session.service.crp.FakeCrd.Conn, afterMs: Long, out: String? = null, code: String? = null) =
        crpScope.launch {
            val rpc = c.expect(com.clauderemote.session.service.crp.codec.CrpType.RPC, 10_000)
            delay(afterMs)
            c.frame(com.clauderemote.session.service.crp.codec.CrpType.RPCRES, kotlinx.serialization.json.buildJsonObject {
                put("id", kotlinx.serialization.json.JsonPrimitive(rpc.int("id")!!))
                put("ok", kotlinx.serialization.json.JsonPrimitive(code == null))
                put("part", kotlinx.serialization.json.JsonPrimitive(0)); put("last", kotlinx.serialization.json.JsonPrimitive(true))
                if (code == null) put("rc", kotlinx.serialization.json.JsonPrimitive(0)) else put("code", kotlinx.serialization.json.JsonPrimitive(code))
            }, out?.toByteArray())
        }

    /**
     * Dodatek B2a-3 Q3 (VA-3): a tagged one-off spends 1 s on CRP (the daemon says "NO", or `E_BUSY`), Stage A is not up,
     * the tab fallback finds only a slot that never settles: it waits what is left of the CALLER's budget minus the LAN
     * floor — 2.5 s in all, not a fresh 2.5 s behind CRP's second (3.2 s).
     */
    @Test fun aTaggedCallsTabFallbackAfterCrpGetsWhatIsLeftOfItsBudget() = runBlocking {
        ChannelOpen.tuning = ChannelOpen.Tuning(closeWaitMs = 60_000)
        val o = setup(exec = true)
        settlingSlot(o)
        val c = crpUp(o)
        withTimeout(20_000) {
            answerLater(c, 1_000, out = "NO\n")
            var t0 = System.nanoTime()
            assertNull(o.connectionRegistry.execRead(server.id, "has", totalMs = 2_500,
                tag = com.clauderemote.session.service.crp.layer.TaggedExec.HAS_SESSION,
                crpNegative = com.clauderemote.session.service.crp.layer.TaggedExec.NEGATIVE_NO), "no room on the tab")
            val read = ms(t0)
            answerLater(c, 1_000, code = "E_BUSY")
            t0 = System.nanoTime()
            assertNull(o.connectionRegistry.execRun(server.id, "tmux copy-mode", totalMs = 2_500,
                tag = com.clauderemote.session.service.crp.layer.TaggedExec.SCROLL), "no room on the tab")
            val run = ms(t0)
            assertTrue(read in 1_900..2_750, "execRead: the caller's 2.5 s in all, not 1 s + a new 2.5 s: $read ms")
            assertTrue(run in 1_900..2_750, "execRun: the caller's 2.5 s in all, not 1 s + a new 2.5 s: $run ms")
        }
    }

    /**
     * Q5 (VT-2, V02): the tab fallback is Stage A by another route — CRP says "NO", the exec transport is not up, the tab
     * answers a clear "YES": the caller gets YES, and after the second time in a row the tag rides Stage A on this server from now on (parity).
     */
    @Test fun aClearYesOfTheTabFallbackContradictsTheDaemon() = runBlocking {
        val o = setup(exec = true) { AnswersWith("YES") }
        val c = crpUp(o)
        withTimeout(20_000) {
            answerLater(c, 0, out = "NO\n")
            val out = o.connectionRegistry.execRead(server.id, "has", totalMs = 3_000,
                tag = com.clauderemote.session.service.crp.layer.TaggedExec.HAS_SESSION,
                crpNegative = com.clauderemote.session.service.crp.layer.TaggedExec.NEGATIVE_NO)
            assertEquals("YES", out?.trim(), "the tab's answer")
            assertTrue(!com.clauderemote.session.service.crp.layer.CrpProcessState.isParityOff(server.id,
                com.clauderemote.session.service.crp.layer.TaggedExec.HAS_SESSION), "once may be a change in between")
            answerLater(c, 0, out = "NO\n")
            val ran = o.connectionRegistry.execRun(server.id, "has", totalMs = 3_000,
                tag = com.clauderemote.session.service.crp.layer.TaggedExec.HAS_SESSION,
                crpNegative = com.clauderemote.session.service.crp.layer.TaggedExec.NEGATIVE_NO)
            assertEquals("YES", ran?.stdout?.trim(), "execRun counts its tab's answer as well")
            assertTrue(com.clauderemote.session.service.crp.layer.CrpProcessState.isParityOff(server.id,
                com.clauderemote.session.service.crp.layer.TaggedExec.HAS_SESSION), "the tag is off on this server")
        }
    }

    // ---- dodatek B2a-5 S1 (V2A-1): a tagged call loses only CRP's time, never Stage A's wait for its transport --------

    /**
     * A tab's exec that answers [label] after [afterMs] of real time — unless it was disconnected first (the caller's
     * watchdog: its budget ran out), then its output ends empty, as JSch's stream does once the channel closed.
     */
    private class AnswersAfter(private val label: String, private val afterMs: Long) : ChannelExec() {
        private val gone = java.util.concurrent.CountDownLatch(1)
        @Volatile private var cut = false
        override fun connect(connectTimeout: Int) {}
        override fun setCommand(command: String) {}
        override fun setInputStream(`in`: java.io.InputStream?) {}
        override fun getInputStream(): java.io.InputStream = object : java.io.InputStream() {
            private var data: java.io.InputStream? = null
            private fun data(): java.io.InputStream = data ?: run {
                cut = gone.await(afterMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                (if (cut) java.io.ByteArrayInputStream(ByteArray(0)) else "$label\n".byteInputStream()).also { data = it }
            }
            override fun read(): Int = data().read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = data().read(b, off, len)
        }
        override fun getExitStatus(): Int = if (cut) -1 else 0
        override fun isConnected(): Boolean = false
        override fun disconnect() { gone.countDown() }
    }

    /** The budgets Stage A was given, in call order. */
    private val stageAGot = java.util.Collections.synchronizedList(ArrayList<Long>())

    /** Stage A while the exec transport connects: `upWaitMs` (2 s) of waiting, then NOT_UP (`RemoteExec.kt`). */
    private fun stageAConnecting(o: SessionOrchestrator, waitMs: Long = 2_000) {
        o.connectionRegistry.remoteExec = object : com.clauderemote.session.service.RemoteExec {
            override suspend fun run(
                serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: com.clauderemote.session.service.Pace,
            ): com.clauderemote.session.service.ExecResult {
                stageAGot += totalMs
                delay(minOf(waitMs, totalMs))
                throw ExecUnavailable(ExecUnavailableReason.NOT_UP, "exec transport connecting")
            }
        }
    }

    /** A CRP layer that is there and attached, with crd off for the server (today's state of every server). */
    private fun crdOffLayer(o: SessionOrchestrator) {
        val up = object : com.clauderemote.session.service.ExecTransportManager {
            override fun ensure(serverId: String) {}
            override fun session(serverId: String): Session? = null
            override suspend fun await(serverId: String, ms: Long): Session? = null
            override fun state(serverId: String) = kotlinx.coroutines.flow.MutableStateFlow<com.clauderemote.session.service.LinkState>(
                com.clauderemote.session.service.LinkState.Up("test"))
            override fun close(serverId: String) {}
            override fun onNetworkLost() {}
            override fun onNetworkAvailable() {}
            override fun generation(serverId: String): Long = 1
            override fun setKeepAlive(ms: Int) {}
        }
        val layer = com.clauderemote.session.service.crp.layer.CrpLayer(
            parent = crpScope, manager = up, lease = { error("no lease with crd off") }, crdOn = { false }, crdFlow = { null },
            log = {}, windowReadable = { true }, transportOf = { _, _ -> error("no connection with crd off") }, queuedBytes = { null },
        )
        layer.attach(com.clauderemote.session.service.crp.layer.CrpAttach(
            com.clauderemote.session.service.crp.FakeAttemptStore(), "desktop-d14d0402", { System.nanoTime() / 1_000_000 }, "1.0.600"))
        o.connectionRegistry.crp = layer
    }

    /**
     * S1 (V2A-1): crd off — no layer at all, or a layer with crd off for the server —, Stage A waits its 2 s for a
     * connecting exec transport and says NOT_UP, the tab answers in 1.2 s: a tagged call of 3 s gets the tab's answer,
     * exactly as an untagged one does (CRP took nothing, so nothing comes off; Stage A's wait never does, N2-3).
     */
    @Test fun withoutACrpLayerATaggedCallsTabFallbackKeepsTheWholeBudgetAsAnUntaggedOne() = crdOffTabFallback(withLayer = false)

    @Test fun withCrdOffForTheServerATaggedCallsTabFallbackKeepsTheWholeBudgetAsAnUntaggedOne() = crdOffTabFallback(withLayer = true)

    private fun crdOffTabFallback(withLayer: Boolean) = runBlocking {
        val o = setup(exec = true) { AnswersAfter("YES", 1_200) }
        stageAConnecting(o)
        if (withLayer) crdOffLayer(o)
        withTimeout(20_000) {
            var t0 = System.nanoTime()
            assertEquals("YES", o.connectionRegistry.execRead(server.id, "has", totalMs = 3_000)?.trim(), "untagged (layer=$withLayer)")
            val untagged = ms(t0)
            t0 = System.nanoTime()
            assertEquals("YES", o.connectionRegistry.execRead(server.id, "has", totalMs = 3_000,
                tag = com.clauderemote.session.service.crp.layer.TaggedExec.HAS_SESSION,
                crpNegative = com.clauderemote.session.service.crp.layer.TaggedExec.NEGATIVE_NO)?.trim(),
                "execRead: the tab's answer, not cut at the 1 s Stage A left (layer=$withLayer)")
            val read = ms(t0)
            t0 = System.nanoTime()
            assertEquals("YES", o.connectionRegistry.execRun(server.id, "tmux copy-mode", totalMs = 3_000,
                tag = com.clauderemote.session.service.crp.layer.TaggedExec.SCROLL)?.stdout?.trim(),
                "execRun: the tab's answer, not cut at the 1 s Stage A left (layer=$withLayer)")
            val run = ms(t0)
            // dodatek B2bc-1 K6.2 (KBT-10): no fixed window (a loaded box stretches every call alike): 2 s of Stage A + 1.2 s of
            // the tab is the floor of each call, and the tagged calls cost what the untagged one did in this very run
            assertTrue(untagged >= 3_000 && read >= 3_000 && run >= 3_000,
                "2 s of Stage A + 1.2 s of the tab each at least: untagged $untagged, read $read, run $run ms (layer=$withLayer)")
            assertTrue(kotlin.math.abs(read - untagged) < 500 && kotlin.math.abs(run - untagged) < 500,
                "a tagged call costs what an untagged one does (CRP took nothing): untagged $untagged, read $read, run $run ms (layer=$withLayer)")
            assertTrue(stageAGot.size == 3 && stageAGot.all { it >= 3_000 - 50 }, "Stage A got the whole budget each time: $stageAGot")
        }
    }

    /**
     * S1: crd on, CRP takes 1 s (the daemon says "NO" / `E_BUSY`), Stage A waits 2 s and says NOT_UP: the tab fallback
     * gets the budget minus CRP's second (3.5 − 1 = 2.5 s, enough for its 1.2 s), not what Stage A's wait left (0.5 s).
     */
    @Test fun withCrdOnTheTabFallbackLosesOnlyCrpsTimeNotStageAsWait() = runBlocking {
        val o = setup(exec = true) { AnswersAfter("YES", 1_200) }
        stageAConnecting(o)
        val c = crpUp(o)
        withTimeout(20_000) {
            answerLater(c, 1_000, out = "NO\n")
            var t0 = System.nanoTime()
            assertEquals("YES", o.connectionRegistry.execRead(server.id, "has", totalMs = 3_500,
                tag = com.clauderemote.session.service.crp.layer.TaggedExec.HAS_SESSION,
                crpNegative = com.clauderemote.session.service.crp.layer.TaggedExec.NEGATIVE_NO)?.trim(), "execRead: the tab's answer")
            val read = ms(t0)
            answerLater(c, 1_000, code = "E_BUSY")
            t0 = System.nanoTime()
            assertEquals("YES", o.connectionRegistry.execRun(server.id, "tmux copy-mode", totalMs = 3_500,
                tag = com.clauderemote.session.service.crp.layer.TaggedExec.SCROLL)?.stdout?.trim(), "execRun: the tab's answer")
            val run = ms(t0)
            // dodatek B2bc-1 K6.2 (KBT-10), B2bc-2 G12 (RKG-5, RAG-6): relative to what was measured, not fixed windows. A call
            // is CRP's time, then Stage A's wait — its 2 s, or its whole budget when that is shorter (the fake waits
            // min(2 s, budget)) —, then the tab's 1.2 s; so CRP took at most took - stageAWait - 1_200, and Stage A's budget is
            // the caller's 3_500 minus CRP's time (no more than 3_500 minus CRP's second). CRP answers after its second: with
            // half a second for a loaded box it took no more than 1.5 s, or the fallback lost more than CRP's own time.
            assertTrue(read >= 4_000 && run >= 4_000, "1 s CRP + 2 s Stage A + 1.2 s tab at least: read $read, run $run ms")
            assertTrue(stageAGot.size == 2, "Stage A was asked once per call: $stageAGot")
            for ((budget, took) in stageAGot.zip(listOf(read, run))) {
                val stageAWait = minOf(2_000L, budget)
                val crpMax = took - stageAWait - 1_200
                assertTrue(crpMax <= 1_000 + 500,
                    "CRP took at most its second (+ 0.5 s): the call took $took ms, Stage A waited $stageAWait ms, so CRP up to $crpMax ms")
                assertTrue(budget <= 3_500 - 1_000 + 50 && budget >= 3_500 - crpMax - 50,
                    "Stage A got the budget minus CRP's time, not the whole and not Stage A's wait: budget $budget, the call took $took ms")
            }
        }
    }
}
