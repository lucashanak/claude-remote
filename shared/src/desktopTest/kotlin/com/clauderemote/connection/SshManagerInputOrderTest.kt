package com.clauderemote.connection

import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.jcraft.jsch.FakeSession
import com.jcraft.jsch.RefusedTcpChannel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The input of an SSH tab reaches the shell in the order it was sent. A coroutine per send behind a mutex did not keep
 * it (measured on the desktop: `<AbCdEf>` arrived as `<AbCdf>E`), so an Enter could overtake the end of a message.
 * No transport: the shell's input is a stream of the test.
 */
class SshManagerInputOrderTest {

    /** Runs what was dispatched LAST first: whatever relies on coroutines starting in launch order comes out reversed. */
    private class LastFirst : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) = synchronized(queue) { queue.addLast(block) }
        fun runUntil(done: () -> Boolean) {
            val end = System.currentTimeMillis() + 3_000
            while (!done() && System.currentTimeMillis() < end) {
                synchronized(queue) { queue.removeLastOrNull() }?.run() ?: Thread.sleep(1)
            }
        }
    }

    /** A shell input whose writes wait for [open]. */
    private class Gated(blocked: Boolean = true) : OutputStream() {
        @Volatile var open = CountDownLatch(if (blocked) 1 else 0)
        val entered = CountDownLatch(1)
        private val written = ByteArrayOutputStream()
        fun text(): String = synchronized(written) { written.toString("UTF-8") }
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            entered.countDown()
            open.await(5, TimeUnit.SECONDS)
            synchronized(written) { written.write(b, off, len) }
        }
    }

    private fun manager(dispatcher: CoroutineDispatcher = Dispatchers.IO, timeoutMs: Long = 30_000, maxQueued: Long = 1_000_000, landMs: Long = 0) =
        SshManager(ServerStorage(FakeKeyValueStore()), ioDispatcher = dispatcher, writeTimeoutMs = timeoutMs, maxQueuedBytes = maxQueued, landMs = landMs)

    /** The server of [this] answers what is asked when [gate] returns; false from it = it did not answer. */
    private fun SshManager.answers(gate: () -> Boolean = { true }) = also {
        SshManager::class.java.getDeclaredField("session").also { it.isAccessible = true }.set(it, FakeSession { RefusedTcpChannel(gate) })
    }

    /** A manager over a fake pooled-less session whose probes run [gate]; [inbound] keeps the server heard. */
    private class Watched(timeoutMs: Long, pieceCapMs: Long = 60_000, inbound: Boolean = false, nanos: () -> Long = System::nanoTime, gate: () -> Boolean) {
        val manager = SshManager(ServerStorage(FakeKeyValueStore()), writeTimeoutMs = timeoutMs, pieceCapMs = pieceCapMs, nanos = nanos)
        val lost = AtomicInteger()
        val out = Gated()
        @Volatile var done = false

        init {
            val session = FakeSession { RefusedTcpChannel(gate) }
            val pulse = LinkPulse()
            LinkPulse.register(session, pulse)
            SshManager::class.java.getDeclaredField("session").also { it.isAccessible = true }.set(manager, session)
            manager.onLostForTest { lost.incrementAndGet() }
            manager.openInputForTest(out)
            if (inbound) Thread { while (!done) { pulse.inbound(); Thread.sleep(20) } }.apply { isDaemon = true; start() }
        }

        fun close() { done = true; out.open.countDown() }
    }

    /** A neighbour keeps the transport heard and the probe is never answered: asked again, and the piece has a cap. */
    @Test fun anUnansweredProbeIsAskedAgainAndAStuckPieceEndsAtItsCap() {
        val w = Watched(timeoutMs = 200, pieceCapMs = 900, inbound = true) { false }
        val start = System.currentTimeMillis()
        w.manager.sendInput("a")
        waitFor { w.lost.get() > 0 }
        val took = System.currentTimeMillis() - start
        w.close()
        assertEquals(1, w.lost.get())
        assertTrue(took >= 850, "given up after ${took}ms, before the cap")
        assertTrue(w.manager.probesSent.get() >= 3, "probes ${w.manager.probesSent.get()}")
    }

    @Test fun noSecondProbeWhileOneIsOut() {
        val release = CountDownLatch(1)
        val w = Watched(timeoutMs = 200, inbound = true) { release.await(); false }
        w.manager.sendInput("a")
        Thread.sleep(800)
        val sent = w.manager.probesSent.get()
        release.countDown()
        w.close()
        assertEquals(1, sent)
    }

    @Test fun anAnsweredPieceThatMovesInItsTimeIsKept() {
        val w = Watched(timeoutMs = 1_000) { true }
        w.manager.sendInput("a")
        Thread.sleep(1_200)   // answered at 0.5 s: the piece has until 1.5 s
        w.out.open.countDown()
        Thread.sleep(800)
        w.close()
        assertEquals(0, w.lost.get())
        assertEquals("a", w.out.text())
    }

    @Test fun timeTheProcessWasFrozenIsNoSilence() {
        val frozen = java.util.concurrent.atomic.AtomicLong()
        val w = Watched(timeoutMs = 1_500, nanos = { System.nanoTime() + frozen.get() }) { false }
        w.manager.sendInput("a")
        Thread.sleep(300)
        frozen.addAndGet(100_000_000_000)
        Thread.sleep(500)
        val afterThaw = w.lost.get()
        waitFor { w.lost.get() > 0 }
        w.close()
        assertEquals(0, afterThaw, "a thawed write was taken for dead")
        assertEquals(1, w.lost.get(), "and it is still watched")
    }

    @Test fun theTunnelCountsWhatComesInAndWhatGoesOut() {
        var deliver: ((ByteArray) -> Unit)? = null
        CloudflareProxy.tunnelForTest = { onBytes, _ ->
            deliver = onBytes
            object : CloudflareProxy.TestTunnel {
                override fun send(data: ByteArray) = true
                override fun close() {}
            }
        }
        val proxy = CloudflareProxy("host.example", "")
        try {
            proxy.connect(null, "host.example", 22, 5_000)
            val before = proxy.pulse.lastInboundNanos
            proxy.getOutputStream().write(ByteArray(100))
            assertEquals(100L, proxy.pulse.recentOut())
            Thread.sleep(2)
            deliver!!(ByteArray(3))
            assertTrue(proxy.pulse.lastInboundNanos - before > 0, "inbound bytes not counted")
        } finally {
            CloudflareProxy.tunnelForTest = null
            proxy.close()
        }
    }

    private fun waitFor(done: () -> Boolean) {
        val end = System.currentTimeMillis() + 3_000
        while (!done() && System.currentTimeMillis() < end) Thread.sleep(5)
    }

    @Test fun keysArriveInTheOrderOfTheCalls() {
        val order = LastFirst()
        val m = manager(order)
        val out = Gated(blocked = false)
        m.openInputForTest(out)
        val typed = "<AbCdEf>\r"
        typed.forEachIndexed { i, c -> if (i % 2 == 0) m.sendInput(c.toString()) else m.sendBytes(byteArrayOf(c.code.toByte())) }
        order.runUntil { out.text().length == typed.length }
        assertEquals(typed, out.text())
    }

    @Test fun enterFromAnotherThreadStaysBehindTheTextSentBeforeIt() {
        val order = LastFirst()
        val m = manager(order)
        val out = Gated(blocked = false)
        m.openInputForTest(out)
        thread { m.sendInput("the message") }.join()
        thread { m.sendBytes("\r".toByteArray()) }.join()
        order.runUntil { out.text().length == 12 }
        assertEquals("the message\r", out.text())
    }

    @Test fun aSlowWriteNeitherBlocksTheCallerNorReorders() {
        val m = manager()
        val out = Gated()
        m.openInputForTest(out)
        val typed = (0 until 200).joinToString("") { (it % 10).toString() }
        val t0 = System.nanoTime()
        typed.forEach { m.sendInput(it.toString()) }
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 1_000, "the caller waited for the write")
        out.open.countDown()
        waitFor { out.text().length == typed.length }
        assertEquals(typed, out.text())
    }

    @Test fun whatIsQueuedAtDisconnectIsDroppedAndNeverReachesTheNextConnection() = runBlocking {
        val m = manager()
        val out = Gated()
        m.openInputForTest(out)
        m.sendInput("a")
        assertTrue(out.entered.await(3, TimeUnit.SECONDS))
        m.sendInput("bcd")
        m.sendInput("\r")
        val closing = async(Dispatchers.IO) { m.disconnect() }
        Thread.sleep(100)
        out.open.countDown()
        closing.await()
        val next = Gated(blocked = false)
        m.openInputForTest(next)
        m.sendInput("x")
        waitFor { next.text().isNotEmpty() }
        Thread.sleep(100)
        assertEquals("a", out.text())
        assertEquals("x", next.text())
    }

    /** No later key comes to notice it: the write itself is watched. */
    @Test fun aHungWriteIsReportedLostOnceAndWhatWaitedBehindItIsDropped() {
        val m = manager(timeoutMs = 200).answers()
        val lost = AtomicInteger()
        m.onLostForTest { lost.incrementAndGet() }
        val out = Gated()
        m.openInputForTest(out)
        m.sendInput("a")
        waitFor { lost.get() > 0 }
        val reported = lost.get()
        m.sendInput("\r")
        out.open.countDown()
        Thread.sleep(200)
        assertEquals(1, reported, "lost while the write still hangs")
        assertEquals(1, lost.get())
        assertEquals("a", out.text())
        assertEquals(1, m.probesSent.get(), "asked before it is given up, also on a connection of its own")
    }

    @Test fun anOverflowDropsTheWholeConnectionSoNoEnterFollowsAHole() {
        val m = manager(maxQueued = 10)
        val lost = AtomicInteger()
        m.onLostForTest { lost.incrementAndGet() }
        val out = Gated()
        m.openInputForTest(out)
        assertTrue(m.sendInput("12345"))
        assertTrue(out.entered.await(3, TimeUnit.SECONDS))
        assertTrue(m.sendBytes("67890".toByteArray()))
        assertFalse(m.sendInput("no fit"))
        assertFalse(m.sendBytes("\r".toByteArray()), "the connection is gone")
        out.open.countDown()
        waitFor { lost.get() > 0 }
        Thread.sleep(200)
        assertEquals("12345", out.text())
        assertEquals(1, lost.get())
    }

    /** What closes a shell for another path asks here: the end of its input and the check that nothing waits are one step. */
    @Test fun inputEndsOnlyWhenAllOfItIsWritten() {
        val asked = AtomicInteger()
        val m = manager().answers { asked.incrementAndGet(); true }
        assertFalse(m.sendInput("x"), "no connection"); assertTrue(m.inputLanded()); assertTrue(m.endInput())
        val out = Gated()
        m.openInputForTest(out)
        assertTrue(m.inputLanded())
        assertTrue(m.sendInput("ab"))
        assertTrue(out.entered.await(3, TimeUnit.SECONDS))
        assertFalse(m.inputLanded(), "being written"); assertFalse(m.endInput()); assertEquals("input", m.inputWaits())
        assertTrue(m.sendInput("\r"), "nothing has changed")
        assertEquals(0, asked.get(), "not before all is written")
        out.open.countDown()
        waitFor { m.inputLanded() }
        assertEquals("ab\r", out.text()); assertEquals(1, asked.get())
        assertTrue(m.endInput())
        assertFalse(m.sendInput("c")); assertTrue(m.inputLanded())
        Thread.sleep(100)
        assertEquals("ab\r", out.text())
        val next = Gated(blocked = false)
        m.openInputForTest(next)
        assertTrue(m.sendInput("d"), "a new connection")
    }

    /** Written is not landed: the server's answer, and [SshManager]'s pause behind it. */
    @Test fun inputLandsOnlyBehindTheAnswerOfTheServer() {
        val asked = AtomicInteger()
        val answer = java.util.concurrent.LinkedBlockingQueue<Boolean>()
        val m = manager(landMs = 300).answers { asked.incrementAndGet(); answer.poll(5, TimeUnit.SECONDS) == true }
        val out = Gated(blocked = false)
        m.openInputForTest(out)
        m.sendInput("ab")
        waitFor { out.text() == "ab" }
        Thread.sleep(100)
        assertEquals(0, asked.get(), "only when somebody wants to know")
        repeat(20) { assertFalse(m.endInput()); Thread.sleep(5) }
        assertEquals(1, asked.get(), "one question at a time")
        answer.put(false)
        waitFor { !m.endInput() && asked.get() == 2 }
        assertEquals(2, asked.get(), "no answer: asked again, and not ended")
        answer.put(true)
        Thread.sleep(150)
        assertFalse(m.endInput(), "the pause behind the answer")
        m.sendInput("c")   // taken before the first ones landed
        Thread.sleep(400)
        assertFalse(m.endInput(), "a new input starts it anew")
        waitFor { asked.get() == 3 }
        answer.put(true)
        waitFor { m.endInput() }
        assertFalse(m.sendInput("d")); assertEquals(3, asked.get()); assertEquals("abc", out.text())
    }

    /** Whoever asks once, while it cannot be found out yet, must not leave it at that: the tab would stay on SSH at its first switch. */
    @Test fun oneQuestionIsEnoughAlsoDuringAWriteOrAnotherQuestion() {
        val asked = AtomicInteger()
        val answer = java.util.concurrent.LinkedBlockingQueue<Boolean>()
        val m = manager().answers { asked.incrementAndGet(); answer.poll(5, TimeUnit.SECONDS) == true }
        val out = Gated()
        m.openInputForTest(out)
        m.sendInput("attach")
        assertTrue(out.entered.await(3, TimeUnit.SECONDS))
        assertFalse(m.inputLanded(), "being written")
        out.open.countDown()
        waitFor { asked.get() == 1 }
        m.sendInput("more"); waitFor { out.text() == "attachmore" }
        Thread.sleep(50)
        assertFalse(m.inputLanded(), "the question before it is out")
        answer.put(true)
        waitFor { asked.get() == 2 }
        answer.put(true)
        Thread.sleep(500) // nobody asks meanwhile
        assertTrue(m.inputLanded()); assertEquals(2, asked.get())
    }

    /** Nobody asked: nothing goes to the server for every key. */
    @Test fun aWriteAloneAsksNothing() {
        val m = manager().answers()
        val out = Gated(blocked = false)
        m.openInputForTest(out)
        repeat(5) { m.sendInput("k") }
        waitFor { out.text() == "kkkkk" }
        Thread.sleep(100)
        assertEquals(0, m.probesSent.get())
    }

    /** sshd passes a big input to the pty for a while after it answered. */
    @Test fun aBigInputLandsLaterThanASmallOne() {
        val m = manager().answers()
        m.openInputForTest(Gated(blocked = false))
        fun landsIn(size: Int): Long {
            m.sendBytes(ByteArray(size))
            val t0 = System.nanoTime()
            waitFor { m.inputLanded() }
            assertTrue(m.inputLanded())
            return (System.nanoTime() - t0) / 1_000_000
        }
        assertTrue(landsIn(200_000) >= 1_000)
        assertTrue(landsIn(1) < 500, "what has landed is not waited for again")
    }

    /** The answers of the emulator go in their order and are written, but nobody waits for them: a client that asks without end lets the shell go. */
    @Test fun aReplyOfTheEmulatorIsWrittenButHoldsNothing() {
        val m = manager(landMs = 300).answers()
        val out = Gated()
        m.openInputForTest(out)
        assertTrue(m.sendReply("r".toByteArray()))
        assertTrue(out.entered.await(3, TimeUnit.SECONDS))
        assertFalse(m.inputLanded(), "being written"); assertFalse(m.endInput()); assertEquals("reply", m.inputWaits())
        out.open.countDown()
        waitFor { m.inputLanded() }
        assertEquals(null, m.inputWaits())
        assertTrue(m.inputLanded()); assertEquals(0, m.probesSent.get(), "nothing to ask about")
        m.sendInput("ab")
        val going = java.util.concurrent.atomic.AtomicBoolean(true)
        val asker = thread { while (going.get()) { m.sendReply("r".toByteArray()); Thread.sleep(20) } }
        waitFor { out.text().trimEnd('r').endsWith("ab") }
        assertFalse(m.endInput(), "the input has not landed")
        val t0 = System.nanoTime()
        waitFor { m.endInput() }
        assertTrue(System.nanoTime() - t0 >= 250_000_000, "no sooner than without the answers")
        assertFalse(m.sendReply("x".toByteArray()))
        going.set(false); asker.join()
        assertEquals("ab", out.text().replace("r", ""))
    }

    /** Whatever was taken is written, however close the end came. */
    /** A pointer over the terminal never rests: the shell may close behind it, but not in the middle of a report. */
    @Test fun aMoveOfTheMouseIsWrittenButHoldsNothingAndAsksNothing() {
        val m = manager().answers()
        val out = Gated()
        m.openInputForTest(out)
        assertTrue(m.sendHover("<1>")); assertTrue(m.sendHover("<2>"))
        assertTrue(out.entered.await(3, TimeUnit.SECONDS))
        assertTrue(m.inputLanded(), "no input is on its way"); assertEquals("mouse", m.inputWaits())
        assertFalse(m.endInput(), "being written"); assertTrue(m.sendHover("<3>"), "nothing has changed")
        out.open.countDown()
        waitFor { m.inputWaits() == null }
        assertEquals(null, m.inputWaits())
        assertEquals("<1><2><3>", out.text()); assertEquals(0, m.probesSent.get())
        assertTrue(m.endInput()); assertFalse(m.sendHover("<4>"))
    }

    @Test fun aKeyBeforeAMoveOfTheMouseIsStillWaitedFor() {
        val m = manager().answers()
        val out = Gated()
        m.openInputForTest(out)
        m.sendInput("k"); m.sendHover("<1>")
        assertTrue(out.entered.await(3, TimeUnit.SECONDS))
        assertFalse(m.inputLanded()); assertEquals("input", m.inputWaits()); assertEquals(0, m.probesSent.get(), "the key is not out yet")
        out.open.countDown()
        waitFor { m.inputLanded() }
        assertEquals(1, m.probesSent.get())
        waitFor { out.text() == "k<1>" }   // the move holds nothing: the key may have landed before it is written
        m.sendReply("r".toByteArray()); waitFor { out.text() == "k<1>r" }
        waitFor { m.endInput() }
    }

    /** A move that is out counts for nothing any more: the server is not asked about a key before that is written. */
    @Test fun aMoveOfTheMouseBeforeAKeyHidesNoWrite() {
        val m = manager().answers()
        val out = Gated()
        m.openInputForTest(out)
        repeat(3) { m.sendHover("<move>") }
        assertTrue(out.entered.await(3, TimeUnit.SECONDS))
        out.open.countDown()
        waitFor { out.text().length == 18 && m.inputWaits() == null }
        val gate = CountDownLatch(1)
        out.open = gate
        m.sendInput("k")
        assertFalse(m.inputLanded()); Thread.sleep(200)
        assertEquals(0, m.probesSent.get(), "not before it is written"); assertFalse(m.endInput())
        gate.countDown()
        waitFor { m.inputLanded() }
        assertEquals(1, m.probesSent.get()); assertTrue(m.endInput())
    }

    /** The question asked during a write is asked once: later keys ask nothing by themselves. */
    @Test fun aQuestionAnsweredIsNotAskedForEveryLaterKey() {
        val m = manager().answers()
        val out = Gated()
        m.openInputForTest(out)
        m.sendInput("k")
        assertTrue(out.entered.await(3, TimeUnit.SECONDS))
        assertFalse(m.inputLanded())
        out.open.countDown()
        waitFor { m.probesSent.get() == 1 }
        waitFor { m.inputWaits() == null }
        repeat(3) { m.sendInput("x"); Thread.sleep(50) }
        assertEquals("kxxx", out.text()); assertEquals(1, m.probesSent.get())
    }

    @Test fun noInputTakenIsLostToTheEnd() {
        repeat(200) {
            val m = manager().answers()
            val out = Gated(blocked = false)
            m.openInputForTest(out)
            val start = CountDownLatch(1)
            val taken = AtomicInteger()
            val typing = (0 until 2).map { thread { start.await(); repeat(20) { if (m.sendInput("x")) taken.incrementAndGet() } } }
            val end = thread { start.await(); while (!m.endInput()) Thread.onSpinWait(); kotlinx.coroutines.runBlocking { m.disconnect() } }
            start.countDown(); typing.forEach { it.join() }; end.join()
            assertEquals(taken.get(), out.text().length)
        }
    }

    @Test fun aPasteLargerThanTheLimitAndTheEnterBehindItStillGo() {
        val m = manager(maxQueued = 10)
        val lost = AtomicInteger()
        m.onLostForTest { lost.incrementAndGet() }
        val out = Gated()
        m.openInputForTest(out)
        val paste = "p".repeat(100)
        m.sendInput(paste)
        assertTrue(out.entered.await(3, TimeUnit.SECONDS))
        m.sendInput("\r")
        out.open.countDown()
        waitFor { out.text().length == 101 }
        assertEquals(paste + "\r", out.text())
        assertEquals(0, lost.get())
    }

    /** What has been written no longer counts against the limit. */
    @Test fun typingFarMoreThanTheLimitOverTimeLosesNothing() {
        val m = manager(maxQueued = 10)
        val lost = AtomicInteger()
        m.onLostForTest { lost.incrementAndGet() }
        val out = Gated(blocked = false)
        m.openInputForTest(out)
        repeat(30) { i ->
            m.sendInput("x")
            waitFor { out.text().length == i + 1 }
            Thread.sleep(2)
        }
        assertEquals(30, out.text().length)
        assertEquals(0, lost.get())
    }

    @Test fun aFailedWriteReportsTheLossAndNothingElseIsWritten() {
        val m = manager()
        val lost = AtomicInteger()
        m.onLostForTest { lost.incrementAndGet() }
        val writes = AtomicInteger()
        m.openInputForTest(object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                writes.incrementAndGet()
                throw java.io.IOException("broken pipe")
            }
        })
        m.sendInput("a")
        waitFor { lost.get() > 0 }
        m.sendInput("\r")
        Thread.sleep(100)
        assertEquals(1, lost.get())
        assertEquals(1, writes.get())
    }

    @Test fun aSlowLinkTakesABigInputInPiecesEachWithItsOwnTimeAndNothingGetsBetween() {
        val m = manager(timeoutMs = 300, maxQueued = 4_000_000)
        val lost = AtomicInteger()
        m.onLostForTest { lost.incrementAndGet() }
        val got = ByteArrayOutputStream()
        val largest = AtomicInteger()
        m.openInputForTest(object : OutputStream() {
            override fun write(b: Int) = error("unused")
            override fun write(b: ByteArray, off: Int, len: Int) {
                largest.accumulateAndGet(len, ::maxOf)
                Thread.sleep(40)   // 20 pieces: far longer than one piece's time all together
                synchronized(got) { got.write(b, off, len) }
            }
        })
        val paste = "p".repeat(20 * 32 * 1024)
        m.sendInput(paste)
        m.sendInput("\r")
        val end = System.currentTimeMillis() + 10_000
        while (synchronized(got) { got.size() } <= paste.length && lost.get() == 0 && System.currentTimeMillis() < end) Thread.sleep(5)
        assertEquals(0, lost.get(), "a slow link is no stuck one")
        assertEquals("$paste\r", synchronized(got) { got.toString("UTF-8") })
        assertTrue(largest.get() <= 32 * 1024, "largest write ${largest.get()}")
    }

    @Test fun aWriteThatSucceededLeavesNoWatchdogBehind() {
        val m = manager(timeoutMs = 200, maxQueued = 4_000_000)
        val lost = AtomicInteger()
        m.onLostForTest { lost.incrementAndGet() }
        val out = Gated(blocked = false)
        m.openInputForTest(out)
        val paste = "p".repeat(3 * 32 * 1024 + 1)   // several pieces, then a single one
        m.sendInput(paste)
        m.sendInput("\r")
        waitFor { out.text().length > paste.length }
        assertEquals(paste.length + 1, out.text().length)
        Thread.sleep(400)   // twice the time of one write
        assertEquals(0, lost.get(), "a written input was reported stuck")
    }

    @Test fun oneLossIsReportedOnceWhenEightThreadsOverflowTogether() {
        var more = 0
        repeat(300) {
            val m = manager(maxQueued = 1_000)
            val lost = AtomicInteger()
            m.onLostForTest { lost.incrementAndGet() }
            val out = Gated()
            m.openInputForTest(out)
            val start = java.util.concurrent.CyclicBarrier(8)
            (0 until 8).map { Thread { start.await(); repeat(50) { m.sendInput("0123456789") } }.apply { this.start() } }
                .forEach { it.join() }
            waitFor { lost.get() > 0 }
            Thread.sleep(2)
            if (lost.get() != 1) more++
            out.open.countDown()
        }
        assertEquals(0, more, "rounds of 300 with more or less than one report")
    }

    @Test fun theSilenceAllowedGrowsWithWhatIsOnItsWayUpToACap() {
        assertEquals(5_000L, SshManager.silenceBudgetMs(5_000, 0))
        assertEquals(10_000L, SshManager.silenceBudgetMs(5_000, 100_000))
        assertEquals(30_000L, SshManager.silenceBudgetMs(5_000, 10_000_000))
    }

    @Test fun whatWentOutCountsForHalfAMinuteToAMinute() {
        var now = 0L
        val pulse = LinkPulse { now }
        fun at(seconds: Long) { now = seconds * 1_000_000_000 }
        pulse.wrote(100)
        at(29); pulse.wrote(10)
        at(31); pulse.wrote(1)
        assertEquals(111L, pulse.recentOut())
        at(61)
        assertEquals(1L, pulse.recentOut())
        at(200)
        assertEquals(0L, pulse.recentOut())
        pulse.inbound()
        assertEquals(now, pulse.lastInboundNanos)
    }
}
