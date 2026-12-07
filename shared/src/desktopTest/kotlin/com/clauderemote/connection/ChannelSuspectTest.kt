package com.clauderemote.connection

import com.jcraft.jsch.Channel
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.FakeSession
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * H17 + A-EK2/A-EK3 (dávka F): a channel sshd confirmed and that WE close before sshd did (the watchdog over a running
 * command, an exec whose reap outlasts [ChannelOpen.Tuning.closeWaitMs], a closer stuck in a write, a block that closed
 * its channel with a bare `disconnect()`) may still hold its session in sshd: a suspect. A refusal the suspects explain
 * (our channels + suspects >= `MaxSessions`) is not evidence of orphans; one they do not explain still is, and a suspect
 * ends after [ChannelOpen.Tuning.suspectMs]. On e5351d8 this class does not compile (no [ChannelOpen.suspectCount]).
 */
class ChannelSuspectTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)

    @BeforeTest fun setUp() { ChannelOpen.resetForTest() }
    @AfterTest fun tearDown() { ChannelOpen.resetForTest() }

    /**
     * An exec sshd confirms (through [ChannelOpen.connect] or, [bare], its own `connect`), refuses ([refuse] = JSch's
     * reason code in the exit status, CLOSE flag set), whose output ended ([eof]) or not. sshd closes it on
     * [serverClose] (exit status 0, CLOSE). [blockClose]: our `disconnect()` hangs on it (a write to a full socket).
     */
    private class Exec(
        private val sess: Session,
        private val eof: Boolean = false,
        private val refuse: Int? = null,
        private val blockClose: CountDownLatch? = null,
    ) : ChannelExec() {
        @Volatile var confirmed = false
        @Volatile var closed = false
        @Volatile var status = -1
        override fun getSession(): Session = sess
        override fun setCommand(command: String) {}
        override fun connect(connectTimeout: Int) {
            if (refuse != null) { status = refuse; closed = true; throw JSchException("channel is not opened.") }
            confirmed = true
        }
        override fun isConnected(): Boolean = confirmed && !closed
        override fun isClosed(): Boolean = closed
        override fun isEOF(): Boolean = eof
        override fun getExitStatus(): Int = status
        fun serverClose() { status = 0; closed = true }
        override fun disconnect() {
            blockClose?.await(30, TimeUnit.SECONDS)
            if (confirmed) closed = true
        }
    }

    private class Recorder : ChannelOpen.Watch {
        val dead = CopyOnWriteArrayList<String>()
        override fun dead(session: Session, why: String): Boolean { dead += why; return true }
    }

    private class Room : ChannelOpen.Slots {
        override fun hold(): () -> Unit = {}
        override fun headroom(): Boolean = true
    }

    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end && !cond()) Thread.sleep(10)
        return cond()
    }

    private fun opened(s: Session, eof: Boolean = false, blockClose: CountDownLatch? = null): Exec =
        Exec(s, eof = eof, blockClose = blockClose).also { ChannelOpen.connect(it, 1_000) }

    private fun refusal(s: Session) {
        val ch = Exec(s, refuse = 2)
        assertFailsWith<JSchException> { ChannelOpen.connect(ch, 1_000) }
        ChannelOpen.disconnect(ch)
    }

    /** A channel of [s] in JSch's own table (what [ChannelOpen.sessionChannels] counts: our channels sshd still runs). */
    private fun jschChannelOn(s: Session): Channel {
        val ch = object : ChannelExec() {}
        Channel::class.java.getDeclaredField("session").apply { isAccessible = true }.set(ch, s)
        return ch
    }

    private fun forget(ch: Channel) {
        @Suppress("UNCHECKED_CAST")
        val pool = Channel::class.java.getDeclaredField("pool").apply { isAccessible = true }.get(null) as java.util.Vector<Channel>
        pool.remove(ch)
    }

    // ---- which close makes a suspect ----------------------------------------------------------------------------------

    /** A-EK2: the watchdog closes a confirmed exec whose command still runs (no EOF, no exit status). */
    @Test fun theWatchdogClosingARunningCommandMakesASuspect() {
        val s = FakeSession()
        ChannelOpen.disconnect(opened(s))
        assertEquals(1, ChannelOpen.suspectCount(s))
    }

    /** A-EK3: output ended, sshd does not close it within the wait (a slow reap), so we do: a suspect. */
    @Test fun anExecWeCloseAfterTheWaitForSshdsCloseIsASuspect() {
        ChannelOpen.tuning = ChannelOpen.Tuning(closeWaitMs = 200)
        val s = FakeSession()
        ChannelOpen.disconnect(opened(s, eof = true))
        assertEquals(0, ChannelOpen.suspectCount(s), "while its closer still waits for sshd: none yet")
        assertTrue(waitFor(2_000) { ChannelOpen.suspectCount(s) == 1 }, "closed by us after the wait: a suspect")
    }

    /** The settle cap: a closer stuck in its write is counted as settled — the channel, still open, is a suspect then. */
    @Test fun aChannelCountedAsSettledByTheCapIsASuspect() {
        ChannelOpen.tuning = ChannelOpen.Tuning(closeWaitMs = 200)
        val s = FakeSession()
        val stuck = CountDownLatch(1)
        ChannelOpen.disconnect(opened(s, eof = true, blockClose = stuck))
        Thread.sleep(600)                                          // the closer now hangs in its disconnect()
        assertEquals(0, ChannelOpen.lingeringCount(s), "the cap counted it settled")
        assertEquals(1, ChannelOpen.suspectCount(s), "and made it a suspect (the closer has not finished)")
        stuck.countDown()
        Thread.sleep(200)
        assertEquals(1, ChannelOpen.suspectCount(s), "the closer finishing later does not count it twice")
    }

    /** KF13: a block under `use` closed its channel with a bare `disconnect()` (the watcher's tail): still a suspect. */
    @Test fun aChannelABlockClosedWithABareDisconnectIsASuspect() {
        val s = FakeSession()
        val ch = Exec(s).also { it.connect(5_000) }                // a bare connect, as the watcher does
        ch.disconnect()                                            // the block's own bare disconnect: JSch's CLOSE flag is set
        assertFalse(ch.isConnected)
        ChannelOpen.disconnect(ch)                                 // then `use`'s finally
        assertEquals(1, ChannelOpen.suspectCount(s))
    }

    /** sshd closed it (exit status, CLOSE): no suspect, through either path. */
    @Test fun aChannelSshdClosedIsNoSuspect() {
        val s = FakeSession()
        val ended = opened(s, eof = true)
        ChannelOpen.disconnect(ended)
        ended.serverClose()
        val done = opened(s)
        done.serverClose()
        ChannelOpen.disconnect(done)
        Thread.sleep(300)
        assertEquals(0, ChannelOpen.suspectCount(s))
    }

    /** HF-5: a refused open (JSch sets the CLOSE flag and the reason code) is no suspect, nor is one never confirmed. */
    @Test fun aRefusedOrUnansweredOpenIsNoSuspectAndASecondDisconnectChangesNothing() {
        ChannelOpen.tuning = ChannelOpen.Tuning(minOpenLanMs = 50, openDeadLanMs = 5_000)
        val s = FakeSession()
        refusal(s)
        val bare = Exec(s, refuse = 1)
        assertFailsWith<JSchException> { bare.connect(1_000) }
        ChannelOpen.disconnect(bare)
        val unanswered = object : ChannelExec() {
            override fun getSession(): Session = s
            override fun connect(connectTimeout: Int) { Thread.sleep(connectTimeout.toLong()); throw JSchException("channel is not opened.") }
        }
        assertFailsWith<JSchException> { ChannelOpen.connect(unanswered, 100) }
        assertTrue(waitFor(6_000) { !ChannelOpen.isPending(unanswered) })
        ChannelOpen.disconnect(unanswered)
        assertEquals(0, ChannelOpen.suspectCount(s))
        val running = opened(s)
        ChannelOpen.disconnect(running)
        ChannelOpen.disconnect(running)
        assertEquals(1, ChannelOpen.suspectCount(s), "one channel, one suspect")
    }

    /** KF16: an open confirmed late (its caller gave up) whose no-op sshd closes within the wait: no suspect. */
    @Test fun aLateConfirmedOpenThatSshdClosesIsNoSuspect() {
        val s = FakeSession()
        val late = object : ChannelExec() {
            @Volatile var open = false
            @Volatile var closed = false
            override fun getSession(): Session = s
            override fun setCommand(command: String) {}
            override fun connect(connectTimeout: Int) { Thread.sleep(500); open = true }
            override fun isConnected(): Boolean = open && !closed
            override fun isClosed(): Boolean = closed
            override fun getExitStatus(): Int = if (closed) 0 else -1
            override fun disconnect() { closed = true }
        }
        assertFailsWith<JSchException> { ChannelOpen.connect(late, 300) }
        assertTrue(waitFor(2_000) { late.open }, "confirmed late")
        Thread.sleep(100)
        late.closed = true                                         // sshd closes it once it reaped the no-op
        Thread.sleep(300)
        assertEquals(0, ChannelOpen.suspectCount(s))
    }

    /** A suspect never lingers: once it settled, a counted slot of its transport comes back at once (no deferral). */
    @Test fun aSuspectDoesNotDeferTheNextRelease() = runBlocking {
        val s = FakeSession()
        ChannelOpen.disconnect(opened(s))
        assertEquals(1, ChannelOpen.suspectCount(s))
        Thread.sleep(300)                                          // its grace is over
        var deferred = false
        var released = false
        ChannelOpen.afterSettled(s, onDeferred = { deferred = true }) { released = true }
        assertTrue(released && !deferred, "given back at once")
        assertEquals(0, ChannelOpen.lingeringSessions())
    }

    /** The suspicion ends after the window: a real orphan stays hidden no longer than that. */
    @Test fun aSuspectEndsAfterItsWindow() {
        ChannelOpen.tuning = ChannelOpen.Tuning(suspectMs = 300)
        val s = FakeSession()
        ChannelOpen.disconnect(opened(s))
        assertEquals(1, ChannelOpen.suspectCount(s))
        assertTrue(waitFor(2_000) { ChannelOpen.suspectCount(s) == 0 })
    }

    @Test fun theTestResetForgetsTheSuspects() {
        val s = FakeSession()
        ChannelOpen.disconnect(opened(s))
        ChannelOpen.resetForTest()
        assertEquals(0, ChannelOpen.suspectCount(s))
    }

    // ---- the rule: a sum, not "any suspect" ---------------------------------------------------------------------------

    /** Suspects that fill `MaxSessions` themselves: their refusals are not counted, until the window ends. */
    @Test fun refusalsTheSuspectsExplainAreNotCountedUntilTheirWindowEnds() {
        ChannelOpen.tuning = ChannelOpen.Tuning(maxSessions = 3, suspectMs = 1_500)
        val s = FakeSession()
        val w = Recorder().also { ChannelOpen.watch(s, it) }
        ChannelOpen.slots(s, Room())
        repeat(3) { ChannelOpen.disconnect(opened(s)) }
        repeat(4) { refusal(s) }
        assertTrue(w.dead.isEmpty(), "three suspects explain them: ${w.dead}")
        assertTrue(waitFor(3_000) { ChannelOpen.suspectCount(s) == 0 })
        repeat(2) { refusal(s) }
        assertEquals(1, w.dead.size, "after the window: orphans again: ${w.dead}")
    }

    /** RT-6: the refusals the suspects explain log one line a minute, with the count since the last one. */
    @Test fun refusalsTheSuspectsExplainLogOneLineAMinute() {
        ChannelOpen.tuning = ChannelOpen.Tuning(maxSessions = 3)
        val lines = CopyOnWriteArrayList<String>()
        val saved = com.clauderemote.util.FileLogger.platformLog
        com.clauderemote.util.FileLogger.platformLog = { _, _, message, _ -> if ("not counted" in message) lines += message }
        try {
            val s = FakeSession()
            ChannelOpen.watch(s, Recorder())
            ChannelOpen.slots(s, Room())
            repeat(3) { ChannelOpen.disconnect(opened(s)) }
            repeat(4) { refusal(s) }
            assertEquals(1, lines.size, "four refusals within the minute: one line ($lines)")
            assertTrue(lines.single().endsWith("(1 since the last line)"), "the first at once: $lines")
        } finally {
            com.clauderemote.util.FileLogger.platformLog = saved
        }
    }

    /** HF-1/KF14: one suspect beside real orphans explains nothing (1 < MaxSessions): the rule fires as before. */
    @Test fun oneSuspectDoesNotHideOrphansBesideIt() {
        ChannelOpen.tuning = ChannelOpen.Tuning(maxSessions = 3)
        val s = FakeSession()
        val w = Recorder().also { ChannelOpen.watch(s, it) }
        ChannelOpen.slots(s, Room())
        ChannelOpen.disconnect(opened(s))
        assertEquals(1, ChannelOpen.suspectCount(s))
        repeat(2) { refusal(s) }
        assertEquals(1, w.dead.size, "a refusal the suspect cannot explain is evidence of orphans: ${w.dead}")
    }

    /** The sum counts our own channels too: two of ours + one suspect reach a MaxSessions of 3. */
    @Test fun ourChannelsAndTheSuspectsTogetherExplainARefusal() {
        ChannelOpen.tuning = ChannelOpen.Tuning(maxSessions = 3)
        val s = FakeSession()
        val w = Recorder().also { ChannelOpen.watch(s, it) }
        ChannelOpen.slots(s, Room())
        ChannelOpen.disconnect(opened(s))
        val ours = List(2) { jschChannelOn(s) }
        try {
            assertEquals(2, ChannelOpen.sessionChannels(s))
            repeat(3) { refusal(s) }
            assertTrue(w.dead.isEmpty(), "2 of ours + 1 suspect = 3: ${w.dead}")
        } finally {
            ours.forEach(::forget)
        }
    }
}
