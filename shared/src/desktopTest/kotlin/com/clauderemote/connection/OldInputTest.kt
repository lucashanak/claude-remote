package com.clauderemote.connection

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SshServer
import com.clauderemote.session.BudgetFixture
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.ConnectionRegistry
import com.clauderemote.session.service.crp.input.InputFence
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.jcraft.jsch.FakeSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A new connection types into a tmux session only once no closed one can any more ([ServerTransportPool.awaitOldInput]). */
class OldInputTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)

    private val pool = ServerTransportPool(ServerStorage(FakeKeyValueStore()))
    private val aborts = AtomicInteger()

    private fun session(pulse: Boolean = true) = FakeSession().also { s ->
        BudgetFixture.injectTransport(pool, s, 1)
        if (pulse) LinkPulse.register(s, LinkPulse().apply { abort = { aborts.incrementAndGet() } })
    }

    private fun target(tab: String, tmux: String) = ServerTransportPool.Target(tab, tmux)

    private suspend fun waits(target: ServerTransportPool.Target): Long {
        val t0 = System.nanoTime()
        pool.awaitOldInput(target)
        return (System.nanoTime() - t0) / 1_000_000
    }

    /** What was sent over crd and not answered may still be written, too. */
    @Test fun aShellWaitsForTheInputOfTheConnectionToCrd() = runBlocking {
        val asked = ArrayList<String>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val pool = ServerTransportPool(ServerStorage(FakeKeyValueStore()), oldCrdInput = { asked += it.tmux; release.await() })
        val into = async { pool.awaitOldInput(target("a", "one")) }
        delay(300)
        assertFalse(into.isCompleted)
        release.complete(Unit)
        withTimeout(1_000) { into.await() }
        assertEquals(listOf("one"), asked)
    }

    @Test fun onlyTheSameTabOrTheSameSessionWaits() = runBlocking {
        val s = session()
        var closed = false
        pool.closing(target("a", "one"), s) { closed }
        assertTrue(waits(target("b", "two")) < 500, "another session")
        val sameTab = async { waits(target("a", "renamed")) }
        val sameSession = async { waits(target("b", "one")) }
        delay(700)
        assertFalse(sameTab.isCompleted || sameSession.isCompleted, "input was let in before sshd closed the old shell")
        closed = true
        withTimeout(1_000) { sameTab.await(); sameSession.await() }
        assertEquals(0, aborts.get(), "a confirmed close costs nobody a transport")
        assertTrue(pool.isUsable(s))
    }

    @Test fun anUnconfirmedCloseCostsTheTransportAfterFiveSeconds() = runBlocking {
        val s = session()
        pool.closing(target("a", "one"), s) { false }
        delay(2_000)   // the time counts from the close, not from the new connection
        val took = waits(target("a", "one"))
        assertTrue(took in 2_000..4_500, "${took}ms")
        assertEquals(1, aborts.get())
        assertFalse(pool.isUsable(s), "nobody new gets the closed transport")
        assertTrue(waits(target("a", "one")) < 500, "the old shell is gone for good")
    }

    @Test fun whatCannotBeClosedRefusesTheNewConnection() = runBlocking {
        pool.closing(target("a", "one"), session(pulse = false)) { false }
        assertFailsWith<java.io.IOException> { pool.awaitOldInput(target("a", "one")) }
        Unit
    }

    /** JSch says "not connected" a moment before it closes the socket, where old input may still wait. */
    @Test fun aSessionThatSaysItEndedHasItsSocketClosedFirst() = runBlocking {
        val s = session()
        pool.closing(target("a", "one"), s) { false }
        s.disconnect()
        assertFalse(s.isConnected)
        assertTrue(waits(target("a", "one")) < 500)
        assertTrue(aborts.get() > 0)
    }

    /** A recreated activity builds a new orchestrator with pools of its own; the shells of the replaced one still close. */
    @Test fun thePoolsOfOneServerKnowEachOthersClosedShells() = runBlocking {
        fun pool(id: String) = ServerTransportPool(ServerStorage(FakeKeyValueStore()), serverId = id)
        val s = session()
        val replaced = pool("old-input-one")
        var closed = false
        replaced.closing(target("a", "one"), s) { closed }
        val new = async { val t0 = System.nanoTime(); pool("old-input-one").awaitOldInput(target("a", "one")); (System.nanoTime() - t0) / 1_000_000 }
        withTimeout(1_000) { pool("old-input-two").awaitOldInput(target("a", "one")) }   // another server's session of that name
        delay(500)
        assertFalse(new.isCompleted, "input was let in beside the shell of the replaced orchestrator")
        closed = true
        assertTrue(withTimeout(1_000) { new.await() } >= 500)
    }

    /** A server entry with its own pool and one live connection, to [host] that shows [key]. */
    private inner class Entry(id: String, private val key: PinnedHostKey?, private val host: String, connected: Boolean = true) {
        val storage = ServerStorage(FakeKeyValueStore())
        val pool = ServerTransportPool(storage, serverId = id)
        val session = FakeSession().also { s ->
            s.setHost(host)
            if (key != null) com.jcraft.jsch.Session::class.java.getDeclaredField("hostkey").also { it.isAccessible = true }
                .set(s, com.jcraft.jsch.HostKey(host, java.util.Base64.getDecoder().decode(key.key)))
            LinkPulse.register(s, LinkPulse().apply { abort = { aborts.incrementAndGet() } })
            if (connected) BudgetFixture.injectTransport(pool, s, 1)
        }
    }

    private fun hostKey(type: String, seed: Int): PinnedHostKey {
        val name = type.toByteArray()
        return PinnedHostKey.of(byteArrayOf(0, 0, 0, name.size.toByte()) + name + ByteArray(32) { (seed + it).toByte() })
    }

    /** One machine saved twice (its LAN address and its tunnel): the old shell of one entry holds up the other one. */
    @Test fun twoEntriesOfOneMachineKnowEachOthersClosedShells() = runBlocking {
        val ed = hostKey("ssh-ed25519", 1); val rsa = hostKey("ssh-rsa", 1)
        var closed = false
        val lan = Entry("two-lan", ed, "lan")
        lan.pool.closing(target("a", "one"), lan.session) { closed }
        val pinned = Entry("two-pin", null, "tunnel", connected = false)
        assertTrue(pinned.storage.hostKeys.accept("two-pin", "pinned", "tunnel:22", ed))
        for ((what, same) in listOf(
            "over another route" to Entry("two-cf", ed, "tunnel"),
            "not connected yet, by the saved key" to pinned,
            "with a key of another type at the same address" to Entry("two-rsa", rsa, "lan"),
        )) {
            assertTrue(same.pool.oldInputPending(target("b", "one")), what)
            assertFalse(same.pool.oldInputPending(target("b", "two")), "$what: another session")
        }
        // machines of their own may have a session of that name
        for ((what, other) in listOf(
            "another key" to Entry("two-other", hostKey("ssh-ed25519", 9), "tunnel"),
            "another key of that type at the same address" to Entry("two-moved", hostKey("ssh-ed25519", 9), "lan"),
            "a key of another type elsewhere" to Entry("two-else", rsa, "tunnel"),
            "nothing known" to Entry("two-none", null, "lan"),
        )) {
            assertFalse(other.pool.oldInputPending(target("b", "one")), what)
            assertTrue(withTimeout(1_000) { other.pool.awaitOldInput(target("b", "one")); true }, what)
        }
        val new = async { Entry("two-cf2", ed, "tunnel").pool.awaitOldInput(target("b", "one")) }
        delay(300)
        assertFalse(new.isCompleted)
        closed = true
        withTimeout(1_000) { new.await() }
        assertEquals(0, aborts.get())
    }

    /** The question of what goes in another way than through a terminal: an answer at once, and the same end after five seconds. */
    @Test fun askingDoesNotWaitAndStillEndsAnUnconfirmedClose() = runBlocking {
        val s = session()
        assertFalse(pool.oldInputPending(target("a", "one")))
        pool.closing(target("a", "one"), s) { false }
        val t0 = System.nanoTime()
        assertTrue(pool.oldInputPending(target("a", "one")))
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 1_000)
        assertEquals(0, aborts.get())
        delay(5_100)
        assertFalse(pool.oldInputPending(target("a", "one")), "it is refused for good")
        assertEquals(1, aborts.get())
        pool.closing(target("a", "two"), session(pulse = false)) { false }
        delay(5_100)
        assertTrue(pool.oldInputPending(target("a", "two")), "nobody can say that it ended")
    }

    private fun lost(what: String, writeTimeoutMs: Long, maxQueued: Long, type: (SshManager) -> Unit) = runBlocking {
        val m = SshManager(ServerStorage(FakeKeyValueStore()), transportPool = pool, writeTimeoutMs = writeTimeoutMs, maxQueuedBytes = maxQueued, pieceCapMs = 600)
        val s = FakeSession { com.jcraft.jsch.RefusedTcpChannel() }   // the server is heard
        LinkPulse.register(s, LinkPulse().apply { abort = { aborts.incrementAndGet() } })
        val shell = BudgetFixture.watchedShell(m, s, pool, target("a", "one"))
        val gate = java.util.concurrent.CountDownLatch(1)
        val pendingAtTheLoss = CompletableDeferred<Boolean>()
        m.onLostForTest { pendingAtTheLoss.complete(runBlocking { pool.oldInputPending(target("b", "one")) }) }
        m.openInputForTest(object : java.io.OutputStream() {
            override fun write(b: Int) { gate.await() }
            override fun write(b: ByteArray, off: Int, len: Int) { gate.await() }
        })
        try {
            assertFalse(pool.oldInputPending(target("b", "one")), "$what: the shell lives")
            type(m)
            assertTrue(withTimeout(10_000) { pendingAtTheLoss.await() }, "$what: whoever hears of the loss may answer beside the old input")
            // its five seconds run from here, so sshd must have been asked here too
            withTimeout(2_000) { while (!BudgetFixture.closeAsked(shell)) delay(10) }
            delay(5_200)
            assertEquals(0, aborts.get(), "$what: nobody asked for that session, and its neighbours lost their transport")
            assertTrue(pool.isUsable(s), what)
            BudgetFixture.sshdCloses(shell)
            assertFalse(pool.oldInputPending(target("b", "one")), what)
            assertEquals(0, aborts.get(), what)
        } finally { gate.countDown(); BudgetFixture.sshdCloses(shell); m.disconnect() }
    }

    /** A lost shell is an old one at once: its tab may be disconnected much later, in the background only after the return. */
    @Test fun aShellWhoseWriteIsGivenUpIsOldAtOnce() = lost("a stuck write", writeTimeoutMs = 200, maxQueued = 1_000_000) { it.sendInput("1") }

    @Test fun aShellWhoseQueueOverflowedIsOldAtOnce() =
        lost("a full queue", writeTimeoutMs = 60_000, maxQueued = 10) { m -> repeat(4) { m.sendInput("12345") } }

    /** Every terminal of a tab waits: an SSH shell that is told what it types into, or the caller of one that takes another way. */
    @Test fun everyTerminalOfATabWaitsForTheOldShell() {
        val s = java.io.File("src/commonMain/kotlin/com/clauderemote/session/SessionOrchestrator.kt").readText()
        val shells = s.split("onOutput = { data -> crdTabs.fromSsh(").drop(1)
        assertEquals(2, shells.size, "SSH terminals")
        shells.forEach { assertTrue("into = inputTarget(session)" in it.substringBefore("\n                )")) }
        for (other in listOf("moshManager.connect(", "etManager.connect(")) {
            assertEquals("awaitOldInput(session)", s.substringBefore(other).lines().dropLast(1).last().trim(), other)
        }
        val crd = s.substringAfter("private suspend fun attachOverCrd(").substringBefore("\n    }")
        assertTrue(crd.indexOf("if (ready) awaitOldInput(session)") in 0 until crd.indexOf("crdTabs.attach("))
        assertTrue("if (!ready) awaitOldInput(session)" in crd.substringAfter("crdTabs.attach("))
        assertTrue("ssh.into = inputTarget(it)" in s.substringAfter("suspend fun renameTmuxSession(").substringBefore("\n    }"), "a renamed tab's shell")
        val replaced = s.substringAfter("\n    fun shutdown() {").substringBefore("\n    }")
        assertTrue(replaced.indexOf("shells.forEach { it.announceEnd() }") in 0 until replaced.indexOf(".launch"), "the new orchestrator connects right after")
        val registry = java.io.File("src/commonMain/kotlin/com/clauderemote/session/service/ConnectionRegistry.kt").readText()
        assertTrue("serverId = serverId)" in registry.substringAfter("transportPools.getOrPut(serverId)").substringBefore("\n"))
    }

    /** What was typed over crd is old input for the pool of a registry too, by the session's name and by the tab. */
    @Test fun thePoolOfARegistryWaitsForTheInputSentOverCrd() = runBlocking {
        val registry = ConnectionRegistry(ServerStorage(FakeKeyValueStore()), TabManager())
        for ((to, by) in listOf(target("other", "one") to "name", target("a", "renamed") to "tab")) {
            val key = InputFence.sent("srv-wire", "one", "d", 30_000, "a")
            val pool = registry.transportPool("srv-wire")
            val into = async(Dispatchers.Default) { pool.awaitOldInput(to) }
            withTimeout(5_000) { pool.awaitOldInput(target("b", "two")) }
            delay(300)
            assertFalse(into.isCompleted, by)
            key.settled()
            withTimeout(5_000) { into.await() }
        }
    }

    /** An answer that takes another way than the terminal is refused while a key hangs in crd, not right behind each key. */
    @Test fun inputThatHangsInCrdIsPendingForWhatGoesAnotherWay() = runBlocking {
        val registry = ConnectionRegistry(ServerStorage(FakeKeyValueStore()), TabManager())
        fun tab(id: String, tmux: String) = ClaudeSession(id = id, server = SshServer(id = "srv-hang", name = "s", host = "h", username = "u"), folder = "/", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT, tmuxSessionName = tmux, connectionType = ConnectionType.SSH)
        var ended = false
        val key = InputFence.sent("srv-hang", "one", "d", 30_000, "a") { ended }
        assertFalse(registry.oldInputPending(tab("a", "one")))
        ended = true
        assertTrue(registry.oldInputPending(tab("a", "one")))
        assertTrue(registry.oldInputPending(tab("a", "renamed")))
        assertFalse(registry.oldInputPending(tab("b", "two")))
        key.settled()
        assertFalse(registry.oldInputPending(tab("a", "one")))
    }

    private fun waiting(vararg tabs: String) = OldInputWaits.running.value.map { it.tab }.filter { it in tabs }

    private suspend fun awaitWaiting(vararg tabs: String) = withTimeout(5_000) { while (waiting(*tabs).toSet() != tabs.toSet()) delay(5) }

    /** What the strip over the terminal goes by: the wait is there while it runs, and gone with it, however it ends. */
    @Test fun aWaitIsKnownUntilItEndsInAnyWay() = runBlocking {
        var closed = false
        pool.closing(target("known-a", "known"), session()) { closed }
        val answered = async { pool.awaitOldInput(target("known-a", "known")) }
        awaitWaiting("known-a")
        closed = true
        answered.await()
        assertEquals(emptyList(), waiting("known-a"), "sshd answered")

        pool.closing(target("known-a", "known"), session()) { false }
        val late = async { pool.awaitOldInput(target("known-a", "known")) }
        awaitWaiting("known-a")
        withTimeout(10_000) { late.await() }
        assertEquals(emptyList(), waiting("known-a"), "its five seconds are over")

        pool.closing(target("known-a", "known"), session()) { false }
        val cancelled = async { pool.awaitOldInput(target("known-a", "known")) }
        awaitWaiting("known-a")
        cancelled.cancelAndJoin()
        assertEquals(emptyList(), waiting("known-a"), "its caller is gone")

        pool.closing(target("known-b", "known-too"), session(pulse = false)) { false }
        val failed = async { runCatching { pool.awaitOldInput(target("known-b", "known-too")) } }
        awaitWaiting("known-b")
        assertTrue(failed.await().exceptionOrNull() is java.io.IOException)
        assertEquals(emptyList(), waiting("known-b"), "it failed")
    }

    /** Input sent over crd is waited for first, and is the longer wait of the two. */
    @Test fun theWaitForInputSentOverCrdIsKnownToo() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val pool = ServerTransportPool(ServerStorage(FakeKeyValueStore()), oldCrdInput = { release.await() })
        val into = async { pool.awaitOldInput(target("known-crd", "one")) }
        awaitWaiting("known-crd")
        release.complete(Unit)
        into.await()
        assertEquals(emptyList(), waiting("known-crd"))
    }

    /** Two tabs of one session, and a tab of another server's session of that name: each is known by itself. */
    @Test fun theWaitsOfTwoTabsAreTwo() = runBlocking {
        val releases = listOf("two-a", "two-b", "two-c").associateWith { CompletableDeferred<Unit>() }
        fun pool(id: String) = ServerTransportPool(ServerStorage(FakeKeyValueStore()), serverId = id, oldCrdInput = { releases.getValue(it.tab).await() })
        val one = pool("waits-one"); val other = pool("waits-two")
        val waits = listOf(one to "two-a", one to "two-b", other to "two-c").map { (p, tab) -> async { p.awaitOldInput(target(tab, "one")) } }
        awaitWaiting("two-a", "two-b", "two-c")
        releases.getValue("two-a").complete(Unit)
        waits[0].await()
        assertEquals(setOf("two-b", "two-c"), waiting("two-a", "two-b", "two-c").toSet())
        releases.getValue("two-c").complete(Unit)
        waits[2].await()
        assertEquals(listOf("two-b"), waiting("two-a", "two-b", "two-c"))
        releases.getValue("two-b").complete(Unit)
        waits[1].await()
        assertEquals(emptyList(), waiting("two-a", "two-b", "two-c"))
    }

    /** A tab may wait twice at once (the pool of a replaced orchestrator): the end of one wait is not the end of the other. */
    @Test fun twoWaitsOfOneTabEndEachForItself() = runBlocking {
        val first = OldInputWaits.begin("twice"); val second = OldInputWaits.begin("twice")
        OldInputWaits.end(second)
        assertEquals(listOf(first), OldInputWaits.running.value.filter { it.tab == "twice" })
        OldInputWaits.end(first)
        assertEquals(emptyList(), waiting("twice"))
    }

    /** All tabs that ride the transport are closed over a stuck write, but a lease that waited for its handshake is about to take it. */
    @Test fun aTransportSomebodyIsAboutToTakeIsNotDropped() = runBlocking {
        val holder = Any()
        val s = FakeSession()
        BudgetFixture.injectTransport(pool, s, 0)
        val t = ServerTransportPool::class.java.getDeclaredField("transports").also { it.isAccessible = true }.get(pool).let { (it as List<*>).last()!! }
        @Suppress("UNCHECKED_CAST")
        (t.javaClass.getMethod("getLessees").also { it.isAccessible = true }.invoke(t) as MutableSet<Any>).add(holder)
        val reserved = t.javaClass.getDeclaredField("reserved").also { it.isAccessible = true }
        reserved.setInt(t, 1)
        val closed = CompletableDeferred<Unit>()
        pool.abandon(holder, closed)
        assertTrue(pool.isUsable(s) && s.isConnected, "dropped under a lease that waits for it")
        reserved.setInt(t, 0)
        pool.abandon(holder, closed)
        assertFalse(pool.isUsable(s), "nobody holds it any more")
    }
}
