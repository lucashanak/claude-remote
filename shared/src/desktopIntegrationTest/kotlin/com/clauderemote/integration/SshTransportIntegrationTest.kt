package com.clauderemote.integration

import kotlin.test.assertSame
import kotlin.test.assertNotSame
import kotlin.concurrent.thread
import java.util.concurrent.atomic.AtomicInteger
import java.net.Socket
import java.net.ServerSocket
import java.net.InetAddress
import com.clauderemote.connection.ServerTransportPool
import com.clauderemote.connection.SshManager
import com.clauderemote.connection.TransportWriteGuard
import com.clauderemote.storage.ServerStorage
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.AfterClass
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [SshManager] against a REAL sshd on loopback with real key auth — the
 * production class, not a stub.
 */
class SshTransportIntegrationTest {

    @Test
    fun connectsWithKeyAuthAndExposesALiveSession() = runBlocking {
        val manager = newManager()
        try {
            val session = manager.connect(
                server = fixture.server,
                onOutput = {},
                onConnectionLost = {},
            )
            assertTrue(session.isConnected, "jsch session should be connected")
            assertNotNull(manager.getSession(), "getSession() must expose the live session")
            assertTrue(manager.isConnected, "SshManager.isConnected should be true after connect")
        } finally {
            manager.shutdownForTest()
        }
    }

    /** The order of typed keys through a real shell channel: 500 single-key sends, 20 times on one connection. */
    @Test
    fun fiveHundredKeysArriveInOrderTwentyTimes() = runBlocking {
        val manager = newManager()
        val output = StringBuilder()
        fun await(what: String, done: () -> Boolean) {
            val end = System.currentTimeMillis() + 15_000
            while (!done()) {
                check(System.currentTimeMillis() < end) { "no $what: ${synchronized(output) { output.takeLast(500) }}" }
                Thread.sleep(10)
            }
        }
        val file = java.io.File.createTempFile("keys", ".txt")
        try {
            manager.connect(fixture.server, onOutput = { synchronized(output) { output.append(it) } }, onConnectionLost = {})
            repeat(20) { round ->
                val keys = (0 until 500).joinToString("") { ('a' + (it * 7 + round) % 26).toString() }
                // raw: no line editing in the way; the quotes keep the echoed command line from matching
                manager.sendInput("stty raw -echo; echo RE''ADY$round; head -c 500 > '${file.path}'; stty sane; echo DO''NE$round\n")
                await("READY$round") { synchronized(output) { "READY$round" in output } }
                keys.forEach { manager.sendInput(it.toString()) }
                await("DONE$round") { synchronized(output) { "DONE$round" in output } }
                assertEquals(keys, file.readText(), "round $round")
            }
        } finally {
            manager.shutdownForTest()
            file.delete()
        }
    }

    /** A pane whose program stopped reading loses its own connection only: the shared transport stays. */
    @Test
    fun aStuckPaneDoesNotTakeItsSiblingOnTheSharedTransport() = runBlocking {
        val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()))
        val stuck = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
        val sibling = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
        val later = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
        try {
            stuck.open(); sibling.open()
            assertSame(stuck.manager.getSession(), sibling.manager.getSession(), "one shared transport")
            stuck.manager.sendInput("stty raw -echo; echo RE''ADY; sleep 60\n")
            stuck.await("READY")
            stuck.manager.sendInput("x".repeat(3_000_000))
            waitUntil(20_000, "the stuck tab to be reported lost") { stuck.lost.get() > 0 }
            later.open()   // the next lease prunes what was reported dead
            sibling.manager.sendInput("echo STILL''HERE\n")
            sibling.await("STILLHERE")
            assertEquals(0, sibling.lost.get(), "the sibling lost its connection")
            assertSame(sibling.manager.getSession(), later.manager.getSession(), "the transport was given up")
            assertEquals(1, stuck.lost.get())
            Thread.sleep(500)   // the stuck write ends with its channel closed: that is no second stall
            assertEquals(1, stuck.manager.probesSent.get(), "probes for one stall")
        } finally {
            listOf(stuck, sibling, later).forEach { it.manager.shutdownForTest() }
        }
    }

    /** 3.5 MB over 300 KB/s takes longer than one write's time, and all of it arrives. */
    @Test
    fun aBigPasteOverASlowLinkArrivesWhole() = runBlocking {
        Relay(fixture.port, bytesPerSecond = 300_000).use { link ->
            val tab = Tab(newManager())
            val file = File.createTempFile("paste", ".txt")
            try {
                tab.open(link.port)
                tab.manager.sendInput("stty raw -echo; echo RE''ADY; head -c 3500000 > '${file.path}'; stty sane; echo DO''NE\n")
                tab.await("READY")
                // random letters: a repeated one would be compressed to nothing and the link would not be slow
                val paste = java.util.Random(1).let { r -> CharArray(3_500_000) { 'a' + r.nextInt(26) }.concatToString() }
                tab.manager.sendInput(paste)
                waitUntil(60_000, "the paste to arrive (lost=${tab.lost.get()}, ${file.length()} bytes)") {
                    tab.lost.get() > 0 || file.length() == 3_500_000L
                }
                assertEquals(0, tab.lost.get(), "a slow link was taken for a dead one")
                assertEquals(paste, file.readText())
            } finally {
                tab.manager.shutdownForTest()
                file.delete()
            }
        }
    }

    /** A link that carries nothing any more: the transport is reported, and the next tab gets a new one. */
    @Test
    fun aDeadLinkIsReportedAndTheNextTabGetsANewTransport() = runBlocking {
        Relay(fixture.port).use { link ->
            val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()))
            val first = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
            val second = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
            try {
                first.open(link.port)
                val old = first.manager.getSession()
                link.freeze()
                val frozenAt = System.currentTimeMillis()
                // random letters: what goes out is what counts, and a repeated one would be compressed to nothing
                first.manager.sendInput(java.util.Random(3).let { r -> CharArray(3_000_000) { 'a' + r.nextInt(26) }.concatToString() })
                waitUntil(45_000, "the dead link to be noticed") { first.lost.get() > 0 }
                val took = System.currentTimeMillis() - frozenAt
                println("dead link noticed after ${took}ms")
                link.thawNew()
                second.open(link.port)
                assertNotSame(old, second.manager.getSession(), "the dead transport was leased again")
                // 3 MB on their way: the silence allowed is the capped one, not the 5 s of a key
                assertTrue(took in 15_000..35_000, "noticed after ${took}ms")
                assertEquals(1, first.lost.get())
            } finally {
                first.manager.shutdownForTest()
                second.manager.shutdownForTest()
            }
        }
    }

    /** A key into a dead link (the socket takes nothing any more) is noticed as fast as a piece's time. */
    @Test(timeout = 90_000)   // without the abort of the dead socket the next lease waits behind the blocked write for good
    fun aDeadLinkUnderTypingIsNoticedInTheTimeOfOneWrite() = runBlocking {
        val dead = java.util.concurrent.CountDownLatch(1)
        val block = java.util.concurrent.atomic.AtomicBoolean(false)
        TransportWriteGuard.outputForTest = { raw ->
            object : java.io.FilterOutputStream(raw) {
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (block.get()) dead.await()
                    out.write(b, off, len)
                }

                // a socket closed under a blocked write ends it
                override fun close() { dead.countDown(); super.close() }
            }
        }
        Relay(fixture.port).use { link ->
            val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()))
            val tab = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
            val sibling = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
            val next = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
            try {
                sibling.open(link.port)
                tab.open(link.port)
                val old = tab.manager.getSession()
                assertSame(old, sibling.manager.getSession(), "one shared transport")
                tab.manager.sendInput("echo RE''ADY\n")
                tab.await("READY")
                Thread.sleep(1_000)
                link.freeze()
                block.set(true)
                val at = System.currentTimeMillis()
                tab.manager.sendInput("x")
                waitUntil(20_000, "the dead link to be noticed") { tab.lost.get() > 0 }
                val took = System.currentTimeMillis() - at
                println("dead link under typing noticed after ${took}ms")
                assertTrue(took < 8_000, "noticed after ${took}ms")
                assertFalse(pool.isUsable(old!!), "the pool was not told of the dead transport")
                TransportWriteGuard.outputForTest = null
                link.thawNew()
                next.open(link.port)
                assertNotSame(old, next.manager.getSession(), "the pool was not told of the dead transport")
            } finally {
                TransportWriteGuard.outputForTest = null
                dead.countDown()
                next.manager.shutdownForTest()
                sibling.manager.shutdownForTest()
                tab.manager.shutdownForTest()
            }
        }
    }

    /** [n] tabs (two at least: one stops at its channel's window before the socket is full) on one transport, each with a paste stuck in the socket of a link that carries nothing any more. */
    private suspend fun deadUnderPastes(link: Relay, pool: ServerTransportPool, n: Int): List<Tab> {
        val tabs = (1..n).map { Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool)).also { it.open(link.port) } }
        assertEquals(1, tabs.map { it.manager.getSession() }.distinct().size, "one shared transport")
        tabs.forEach { it.manager.sendInput("stty raw -echo; echo RE''ADY; cat > /dev/null\n"); it.await("READY") }
        link.freeze()
        pasteUntilStuck(tabs)
        return tabs
    }

    /** Random letters: a repeated one would be compressed to nothing and never fill the socket. */
    private fun pasteUntilStuck(tabs: List<Tab>) {
        val paste = java.util.Random(5).let { r -> CharArray(3_000_000) { 'a' + r.nextInt(26) }.concatToString() }
        tabs.forEach { it.manager.sendInput(paste) }
        // the same thread in the socket for a second: one that only passes through is not stuck
        var since = 0L
        var who: Thread? = null
        waitUntil(15_000, "a write to stay in the socket") {
            val now = Thread.getAllStackTraces().entries
                .firstOrNull { (_, st) -> st.any { it.className.contains("TransportWriteGuard") && it.methodName == "write" } }?.key
            if (now == null || now !== who) { who = now; since = System.nanoTime() }
            now != null && System.nanoTime() - since > 1_000_000_000L
        }
    }

    /** How long [block] took; it runs apart, so that one that never ends fails here instead of hanging. */
    private fun timed(limitMs: Long, what: String, block: suspend () -> Unit): Long {
        val t0 = System.nanoTime()
        val done = java.util.concurrent.CompletableFuture<Unit>()
        thread(isDaemon = true) { try { runBlocking { block() }; done.complete(Unit) } catch (e: Throwable) { done.completeExceptionally(e) } }
        try { done.get(limitMs, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: java.util.concurrent.TimeoutException) {
            throw AssertionError("$what: not done in ${limitMs}ms")
        }
        return ((System.nanoTime() - t0) / 1_000_000).also { println("$what took ${it}ms") }
    }

    /** Nobody is left to notice that the link is dead, and the closing itself waits behind the stuck write. */
    @Test(timeout = 120_000)
    fun allTabsClosedOnADeadLinkDoNotHoldUpTheNextLease() = runBlocking {
        Relay(fixture.port).use { link ->
            val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()))
            val tabs = deadUnderPastes(link, pool, 3)
            val old = tabs[0].manager.getSession()!!
            link.thawNew()
            val next = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
            // one after another, as disconnectAll does
            timed(2_000, "closing the tabs") { tabs.forEach { it.manager.disconnect() } }
            timed(2_000, "the next lease") { next.open(link.port) }
            assertNotSame(old, next.manager.getSession())
            waitUntil(10_000, "the dead transport to end") { !old.isConnected }
            next.manager.sendInput("echo AL''IVE\n"); next.await("ALIVE")
            next.manager.shutdownForTest()
        }
    }

    /** The closed tab reconnects on the same manager while its old write is still stuck. */
    @Test(timeout = 120_000)
    fun aTabClosedOverAStuckWriteConnectsAgainAndLosesNothingOfTheNewConnection() = runBlocking {
        Relay(fixture.port).use { link ->
            val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()))
            val tabs = deadUnderPastes(link, pool, 2)
            val tab = tabs[0]
            link.thawNew()
            timed(4_000, "closing and opening the tab") { tabs.reversed().forEach { it.manager.disconnect() }; tab.open(link.port) }
            timed(3_000, "the first input") { tab.manager.sendInput("echo AG''AIN\n"); tab.await("AGAIN") }   // before the old write ends
            Thread.sleep(6_000)   // the old transport is cut meanwhile
            assertEquals(0, tab.lost.get(), "the end of the old connection was taken for the new one's")
            tab.manager.sendInput("echo ST''ILL\n"); tab.await("STILL")
            tab.manager.shutdownForTest()
        }
    }

    /** A transport that is only slow keeps its other tab; nobody new goes onto it until the close is out. */
    @Test(timeout = 120_000)
    fun closingATabOverAStalledUplinkLeavesItsLiveSiblingAlone() = runBlocking {
        Relay(fixture.port, receiveBuffer = 262_144).use { link ->
            val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()), execWired = { true })   // room for 8 tabs
            fun tab() = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
            // five windows of 2 MB, compressed to ~60 %, are more than the kernel's send buffer (4 MB) takes
            val closing = List(5) { tab() }; val sibling = tab(); val meanwhile = tab(); val later = tab()
            closing.forEach { it.open(link.port) }; sibling.open(link.port)
            val shared = sibling.manager.getSession()!!
            closing.forEach { it.manager.sendInput("stty raw -echo; echo RE''ADY; cat > /dev/null\n"); it.await("READY") }
            sibling.manager.sendInput("(for i in \$(seq 60); do sleep 0.5; echo tick; done) & echo TICK''ING\n"); sibling.await("TICKING")
            link.upStalled = true
            pasteUntilStuck(closing)
            timed(2_000, "closing the tabs") { closing.forEach { it.manager.disconnect() } }
            Thread.sleep(8_000)
            assertEquals(0, sibling.lost.get(), "a transport the server was heard on was closed under its other tab")
            assertTrue(shared.isConnected && pool.isUsable(shared))
            meanwhile.open(link.port)
            assertNotSame(shared, meanwhile.manager.getSession(), "nobody new goes behind the stuck write")
            link.upStalled = false
            sibling.manager.sendInput("echo STILL''HERE\n"); sibling.await("STILLHERE")
            waitUntil(15_000, "the close to go out") { runBlocking { !pool.isClogged(shared) } }
            later.open(link.port)
            assertSame(shared, later.manager.getSession(), "the transport takes tabs again")
            assertEquals(0, sibling.lost.get())
            listOf(sibling, meanwhile, later).forEach { it.manager.shutdownForTest() }
        }
    }

    /** The tab whose write is stuck is closed; its quiet sibling still learns that the link is dead. */
    @Test(timeout = 120_000)
    fun aSiblingLearnsOfTheDeadLinkThoughTheTabThatWroteIsClosed() = runBlocking {
        Relay(fixture.port).use { link ->
            val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()))
            val quiet = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
            quiet.open(link.port)
            val writing = deadUnderPastes(link, pool, 2)
            assertSame(quiet.manager.getSession(), writing[0].manager.getSession())
            timed(2_000, "closing the tabs") { writing.forEach { it.manager.disconnect() } }
            waitUntil(40_000, "the sibling to be told") { quiet.lost.get() > 0 }
            quiet.manager.shutdownForTest()
        }
    }

    /** Runs in Android's network callback, which must go on to forget the old network's decisions. */
    @Test(timeout = 120_000)
    fun aNetworkLossOverStuckWritesTearsDownAtOnce() = runBlocking {
        Relay(fixture.port).use { link ->
            val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()))
            val tabs = deadUnderPastes(link, pool, 2)
            timed(1_000, "teardownAll") { pool.teardownAll() }
            waitUntil(3_000, "the tabs to be told") { tabs.all { it.lost.get() > 0 } }
            tabs.forEach { it.manager.shutdownForTest() }
        }
    }

    /** The lease that finds a transport reported dead does not wait, under the pool's lock, behind a write stuck in it. */
    @Test(timeout = 120_000)
    fun pruningADeadTransportDoesNotWaitForItsStuckWrite() = runBlocking {
        Relay(fixture.port).use { link ->
            val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()))
            val tabs = deadUnderPastes(link, pool, 2)
            link.thawNew()
            pool.reportDead(tabs[0].manager.getSession()!!)
            val next = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
            timed(2_000, "the next lease") { next.open(link.port) }
            (tabs + next).forEach { it.manager.shutdownForTest() }
        }
    }

    /**
     * The uplink stands still for longer than a piece's time while the server is still heard: the probe cannot be
     * answered, and the connection holds.
     */
    @Test
    fun aStalledUplinkThatStillHearsTheServerIsKept() = runBlocking {
        Relay(fixture.port).use { link ->
            val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()))
            val tab = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
            val file = File.createTempFile("paste", ".txt")
            try {
                tab.open(link.port)
                tab.manager.sendInput("(for i in \$(seq 40); do sleep 1; echo tick; done) & stty raw -echo; echo RE''ADY; head -c 3500000 > '${file.path}'; stty sane; echo DO''NE\n")
                tab.await("READY")
                link.upStalled = true
                // a repeated letter compresses to almost nothing: what is on its way allows no long silence, only what is heard does
                val paste = "y".repeat(3_500_000)
                tab.manager.sendInput(paste)
                Thread.sleep(12_000)
                assertEquals(0, tab.lost.get(), "a connection the server was heard on was dropped")
                assertTrue(file.length() < paste.length, "the uplink did not stall")
                link.upStalled = false
                waitUntil(30_000, "the paste to arrive (${file.length()} bytes)") { tab.lost.get() > 0 || file.length() == paste.length.toLong() }
                assertEquals(0, tab.lost.get())
                assertEquals(paste, file.readText())
            } finally {
                tab.manager.shutdownForTest()
                file.delete()
            }
        }
    }

    /**
     * The uplink stands, a neighbour keeps printing: no probe is answered and the server is always heard. The stuck tab
     * is given up all the same, and only it: the transport stays.
     */
    @Test
    fun aPieceNeverAnsweredIsGivenUpThoughTheServerIsHeard() = runBlocking {
        Relay(fixture.port).use { link ->
            val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()))
            val stuck = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
            val talking = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
            val later = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
            try {
                stuck.open(link.port); talking.open(link.port)
                stuck.manager.sendInput("stty raw -echo; echo RE''ADY; sleep 120\n")
                stuck.await("READY")
                talking.manager.sendInput("echo TALK''ING; for i in \$(seq 600); do sleep 0.2; echo tick; done\n")
                talking.await("TALKING")
                link.upStalled = true
                stuck.manager.sendInput("y".repeat(3_500_000))
                waitUntil(80_000, "the stuck tab to be given up") { stuck.lost.get() > 0 }
                assertTrue(stuck.manager.probesSent.get() >= 2, "asked ${stuck.manager.probesSent.get()} times")
                link.upStalled = false
                later.open(link.port)
                assertSame(talking.manager.getSession(), later.manager.getSession(), "a heard transport was reported dead")
                assertEquals(0, talking.lost.get())
                assertEquals(1, stuck.lost.get())
            } finally {
                listOf(stuck, talking, later).forEach { it.manager.shutdownForTest() }
            }
        }
    }

    /**
     * The way back to crd closes the SSH shell once [SshManager.endInput] says yes. What was typed must be in the pane by
     * then: written to the transport is not enough (100 kB closed 50 ms after the last write lost its end, the Enter too).
     */
    @Test
    fun aBigPasteAndItsEnterAreInThePaneBeforeTheShellEnds() = runBlocking {
        fixture.startTmuxServer()
        repeat(20) { pasteAndLeave(fixture.port, "leave$it", seed = it) }
        pasteAndLeave(fixture.port, "leaveBig", seed = 21, size = 2_000_000)   // sshd passes it on for a second and more
        Relay(fixture.port, bytesPerSecond = 200_000, latencyMs = 300).use { pasteAndLeave(it.port, "leaveSlow", seed = 20) }
    }

    private suspend fun pasteAndLeave(port: Int, name: String, seed: Int, size: Int = 300_000) {
        val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()))
        val sibling = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
        val tab = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
        val got = File(fixture.home, "$name.got")
        val sink = File(fixture.home, "$name.sh").apply { writeText("stty raw -echo; echo READY; exec cat > '${got.path}'\n") }
        try {
            fixture.tmux("new-session", "-d", "-s", name, "sh '${sink.path}'")
            sibling.open(port); tab.open(port)
            tab.manager.sendInput("unset TMUX TMUX_PANE; exec tmux -S '${fixture.tmuxSocket.path}' attach -t $name\n")
            tab.await("READY")
            // random letters: compression would shrink a repeated one to nothing
            val paste = java.util.Random(seed.toLong()).let { r -> CharArray(size) { 'a' + r.nextInt(26) }.concatToString() }
            tab.manager.sendInput(paste); tab.manager.sendInput("\r")
            waitUntil(60_000, "$name: the input to end") { tab.manager.endInput() }
            tab.manager.disconnect()
            Thread.sleep(500)   // what is still on its way inside the server
            assertEquals(size + 1L, got.length(), "$name: bytes in the pane")
            assertEquals(paste + "\r", got.readText(), name)
            assertEquals(0, tab.lost.get()); assertEquals(0, sibling.lost.get())
        } finally {
            tab.manager.shutdownForTest(); sibling.manager.shutdownForTest()
            fixture.tmux("kill-session", "-t", "=$name")
        }
    }

    // ---- old input never lands after the new connection's ----

    private fun target(tab: String, tmux: String = "claude-server-old") = ServerTransportPool.Target(tab, tmux)

    /**
     * Five tabs of one tmux session with a paste stuck in the socket are closed over an uplink that stands still for
     * [stallMs]; [thenType] opens a new connection to the session and writes [NEW] through it. When the uplink moves again
     * nothing of the old input may land behind [NEW] in [file]. [sibling]: another tab keeps the transport.
     */
    private suspend fun oldInputAfterNew(
        sibling: Boolean, stallMs: Long, file: File, nextPool: (ServerTransportPool) -> ServerTransportPool = { it },
        sink: suspend (Tab) -> Unit, thenType: suspend (Tab) -> Unit,
    ) {
        Relay(fixture.port, receiveBuffer = 262_144, packets = true).use { link ->
            val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()), execWired = { true })
            fun tab() = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
            val tabs = List(5) { tab() }
            tabs.forEachIndexed { i, t -> t.open(link.port, target("old$i")) }
            val live = if (sibling) tab().also {
                it.open(link.port, target("live", "claude-server-other"))
                it.manager.sendInput("(for i in \$(seq 120); do sleep 0.5; echo tick; done) & echo TICK''ING\n"); it.await("TICKING")
            } else null
            val next = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = nextPool(pool)))
            try {
                tabs.forEach { sink(it) }
                link.upStalled = true
                pasteUntilStuck(tabs)
                val closed = System.nanoTime()
                fun since() = (System.nanoTime() - closed) / 1_000_000
                thread(isDaemon = true) { Thread.sleep(stallMs); link.upStalled = false }
                tabs.forEach { it.manager.disconnect() }
                next.open(link.port, target("new"))
                println("the new connection takes input ${since()}ms after the close (sibling=$sibling, uplink stands ${stallMs}ms)")
                thenType(next)
                waitUntil(20_000, "the new connection's input") { NEW in file.readText() }
                Thread.sleep(maxOf(0L, stallMs - since()) + 6_000)
                val text = file.readText()
                assertEquals(0, text.length - text.indexOf(NEW) - NEW.length, "characters of old input after the new connection's")
            } finally {
                link.close()   // a shutdown never waits for a stuck write
                (tabs + listOfNotNull(live) + next).forEach { it.manager.shutdownForTest() }
            }
        }
    }

    private fun oldInputInAShell(sibling: Boolean, stallMs: Long) = runBlocking {
        val file = File(fixture.home, "old-input-$sibling.got")
        oldInputAfterNew(sibling, stallMs, file,
            sink = { it.manager.sendInput("stty raw -echo; echo RE''ADY; cat >> '${file.path}'\n"); it.await("READY") },
            thenType = { it.manager.sendInput("printf %s '$NEW' >> '${file.path}'\n") })
    }

    @Test(timeout = 120_000)
    fun oldInputNeverLandsBehindTheNewConnectionsWithALiveSibling() = oldInputInAShell(sibling = true, stallMs = 12_000)

    @Test(timeout = 120_000)
    fun oldInputNeverLandsBehindTheNewConnections() = oldInputInAShell(sibling = false, stallMs = 3_500)

    /** The same into one pane of a real tmux session, which every connection is attached to. */
    @Test(timeout = 120_000)
    fun oldInputNeverLandsInThePaneBehindTheNewConnections() = runBlocking {
        fixture.startTmuxServer()
        val file = File(fixture.home, "old-pane.got")
        val script = File(fixture.home, "old-pane.sh").apply { writeText("stty raw -echo; echo READY; exec cat > '${file.path}'\n") }
        val attach = "unset TMUX TMUX_PANE; exec tmux -S '${fixture.tmuxSocket.path}' attach -t old-pane\n"
        fixture.tmux("new-session", "-d", "-s", "old-pane", "sh '${script.path}'")
        try {
            oldInputAfterNew(true, 12_000, file,
                sink = { it.manager.sendInput(attach); it.await("READY") },
                thenType = { it.manager.sendInput(attach); it.await("READY"); it.manager.sendInput(NEW) })
        } finally {
            fixture.tmux("kill-session", "-t", "=old-pane")
        }
    }

    /** The machine is saved twice, and the new connection goes over the other entry: only the host key says that it is the same one. */
    @Test(timeout = 120_000)
    fun oldInputNeverLandsBehindTheNewConnectionsOfAnotherEntry() = runBlocking {
        val file = File(fixture.home, "old-input-entry.got")
        oldInputAfterNew(true, 12_000, file,
            nextPool = { ServerTransportPool(ServerStorage(InMemoryKeyValueStore()), execWired = { true }, serverId = "another entry") },
            sink = { it.manager.sendInput("stty raw -echo; echo RE''ADY; cat >> '${file.path}'\n"); it.await("READY") },
            thenType = { it.manager.sendInput("printf %s '$NEW' >> '${file.path}'\n") })
    }

    /** What a closed connection still reads is neither shown nor answered; its siblings go on reading. */
    @Test(timeout = 120_000)
    fun aClosedConnectionShowsNothingMore() = runBlocking {
        Relay(fixture.port, receiveBuffer = 262_144).use { link ->
            val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()), execWired = { true })
            fun tab() = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
            val live = tab(); val tabs = List(5) { tab() }
            val go = File(fixture.home, "stale.go")
            try {
                live.open(link.port); tabs.forEach { it.open(link.port) }
                tabs.forEach {
                    it.manager.sendInput("stty raw -echo; (while [ ! -e '${go.path}' ]; do sleep 0.1; done; head -c 6000000 /dev/zero | tr '\\0' o; echo OLD''OUT) & echo RE''ADY; cat > /dev/null\n")
                    it.await("READY")
                }
                link.upStalled = true
                pasteUntilStuck(tabs)
                tabs.forEach { it.manager.disconnect() }
                val had = tabs.map { it.shown() }
                live.manager.sendInput("")
                go.createNewFile()
                Thread.sleep(4_000)
                assertEquals(had, tabs.map { it.shown() }, "characters shown after the close")
                link.upStalled = false
                live.manager.sendInput("echo STILL''READ\n"); live.await("STILLREAD")
            } finally {
                link.close()   // a shutdown never waits for a stuck write
                (tabs + live).forEach { it.manager.shutdownForTest() }
            }
        }
    }

    /** The last holder of a transport that only looks alive lets go: the pool's lock is not held while its end waits for a stuck upload. */
    @Test(timeout = 120_000)
    fun lettingGoOfAnExecTransportWithAStuckUploadDoesNotHoldUpTheNextLease() = runBlocking {
        Relay(fixture.port).use { link ->
            val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()), execWired = { true })
            val holder = Any()
            val exec = pool.leaseExec(fixture.server.copy(port = link.port), 15_000, holder)
            val random = java.util.Random(3)
            repeat(3) {
                thread(isDaemon = true) {
                    runCatching {
                        val ch = exec.openChannel("exec") as com.jcraft.jsch.ChannelExec
                        ch.setCommand("cat > /dev/null")
                        val out = ch.outputStream
                        ch.connect(5_000)
                        val piece = ByteArray(32_768)
                        while (true) { random.nextBytes(piece); out.write(piece); out.flush() }
                    }
                }
            }
            Thread.sleep(1_500)
            link.freeze(); Thread.sleep(3_000); link.thawNew()
            assertTrue(pool.isUsable(exec), "nobody has noticed yet")
            timed(1_000, "letting go") { pool.release(holder) }
            val next = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
            timed(2_000, "the next lease") { next.open(link.port) }
            waitUntil(3_000, "the old transport to end") { !exec.isConnected }
            next.manager.shutdownForTest()
        }
    }

    /** The last tab is closed right after a paste: it still arrives, though closing the transport drops what was not sent. */
    @Test(timeout = 120_000)
    fun theLastInputOfTheLastTabStillArrives() = runBlocking {
        Relay(fixture.port, bytesPerSecond = 15_000, latencyMs = 300, packets = true).use { link ->
            val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()))
            val tab = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
            val file = File(fixture.home, "last.got")
            tab.open(link.port, target("last"))
            tab.manager.sendInput("stty raw -echo; echo RE''ADY; cat > '${file.path}'\n"); tab.await("READY")
            val paste = java.util.Random(8).let { r -> CharArray(200_000) { 'a' + r.nextInt(26) }.concatToString() }
            tab.manager.sendInput(paste)
            Thread.sleep(500)   // written; the link takes some 8 s to carry it
            assertTrue(file.length() < paste.length, "the link is too fast for this test")
            val session = tab.manager.getSession()!!
            timed(1_500, "closing the tab") { tab.manager.disconnect() }
            waitUntil(35_000, "the transport to end") { !session.isConnected }
            println("of ${paste.length} characters ${file.length()} landed")
            // the kernel drops what the program has not read yet when the terminal closes (4 KB at most)
            assertTrue(paste.length - file.length() <= 8_192, "${file.length()} of ${paste.length} characters landed")
            assertEquals(0, pool.liveCount())
        }
    }

    /** The tab is closed while its new connection still waits for the old shell: nothing of it stays, and it never takes input. */
    @Test(timeout = 60_000)
    fun aTabClosedWhileItWaitsForTheOldShellLeavesNothing() = runBlocking {
        val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()), execWired = { true })
        val live = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool)).also { it.open() }
        val other = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()))   // holds the transport of the "old" shell
        val old = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = other)).also { it.open() }
        pool.closing(target("tab"), old.manager.getSession()!!) { false }
        val next = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
        val opened = java.util.concurrent.CompletableFuture<Result<Unit>>()
        thread(isDaemon = true) { opened.complete(runCatching { runBlocking { next.open(into = target("tab")) } }) }
        Thread.sleep(1_500)
        assertFalse(next.manager.isConnected || opened.isDone, "it takes input before the old shell ended")
        timed(1_500, "closing the waiting tab") { next.manager.disconnect() }
        assertTrue(opened.get(10, java.util.concurrent.TimeUnit.SECONDS).isFailure, "a closed tab connected after all")
        assertFalse(next.manager.isConnected)
        waitUntil(5_000, "the channel nobody uses to close") { channelsOf(live.manager.getSession()!!) == 1 }
        live.manager.disconnect()
        waitUntil(5_000, "the last transport to end") { pool.liveCount() == 0 }
        old.manager.shutdownForTest()
    }

    private fun channelsOf(session: com.jcraft.jsch.Session): Int {
        val field = com.jcraft.jsch.Channel::class.java.getDeclaredField("pool").also { it.isAccessible = true }
        return synchronized(field.get(null)) { (field.get(null) as Iterable<*>).count { (it as com.jcraft.jsch.Channel).session === session } }
    }

    /** The caller itself is cancelled in that wait, while somebody else holds the pool: the lease and the channel still go back. */
    @Test(timeout = 60_000)
    fun aConnectCancelledWhileItWaitsForTheOldShellLeavesNothing() = runBlocking {
        val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()), execWired = { true })
        val live = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool)).also { it.open() }
        val other = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()))
        val old = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = other)).also { it.open() }
        pool.closing(target("tab"), old.manager.getSession()!!) { false }
        val next = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
        val connect = launch(kotlinx.coroutines.Dispatchers.IO) { next.open(into = target("tab")) }
        val shared = live.manager.getSession()!!
        waitUntil(5_000, "its channel") { channelsOf(shared) == 2 }
        val lock = ServerTransportPool::class.java.declaredFields.single { it.type == kotlinx.coroutines.sync.Mutex::class.java }
            .also { it.isAccessible = true }.get(pool) as kotlinx.coroutines.sync.Mutex
        lock.lock()
        connect.cancel()
        kotlinx.coroutines.delay(500)
        lock.unlock()
        kotlinx.coroutines.withTimeout(5_000) { connect.join() }
        assertFalse(next.manager.isConnected)
        waitUntil(5_000, "the channel nobody uses to close") { channelsOf(shared) == 1 }
        live.manager.disconnect()
        waitUntil(5_000, "the last transport to end") { pool.liveCount() == 0 }
        old.manager.shutdownForTest()
    }

    /** Tabs closed while their transport still shakes hands: there was no lease to give back yet, and none may stay. */
    @Test(timeout = 60_000)
    fun tabsClosedDuringTheHandshakeLeaveNoTransport() = runBlocking {
        Relay(fixture.port, bytesPerSecond = 10_000_000, latencyMs = 300).use { link ->
            val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()), execWired = { true })
            val tabs = List(3) { Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool)) }
            val opened = tabs.map { t ->
                java.util.concurrent.CompletableFuture<Result<Unit>>().also { f ->
                    thread(isDaemon = true) { f.complete(runCatching { runBlocking { t.open(link.port, target("tab")) } }) }
                }
            }
            Thread.sleep(700)
            assertTrue(opened.none { it.isDone } && pool.liveCount() == 0, "the handshake is too fast for this test")
            tabs.forEach { it.manager.disconnect() }
            opened.forEach { assertTrue(it.get(20, java.util.concurrent.TimeUnit.SECONDS).isFailure, "a closed tab connected after all") }
            waitUntil(5_000, "the transports to end: ${pool.liveCount()}") { pool.liveCount() == 0 }
            tabs.forEach { assertFalse(it.manager.isConnected); assertEquals(null, it.manager.getSession()) }
            // the same tab opens again as ever
            tabs[0].open(link.port, target("tab"))
            tabs[0].manager.sendInput("echo AG''AIN\n"); tabs[0].await("AGAIN")
            assertEquals(1, pool.liveCount())
            tabs[0].manager.shutdownForTest()
        }
    }

    /** The orchestrator was replaced: its shell still lets the last paste land, and the new one's shell of that session waits for it. */
    @Test(timeout = 60_000)
    fun aShellThatIsAboutToCloseHoldsUpTheNextOneOfItsSession() = runBlocking {
        fun pool() = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()), serverId = "announced")
        val replaced = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool())).also { it.open(into = target("tab")) }
        val next = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool()))
        val opened = java.util.concurrent.CompletableFuture<Unit>()
        replaced.manager.announceEnd()
        thread(isDaemon = true) { runCatching { runBlocking { next.open(into = target("tab")) } }.fold({ opened.complete(Unit) }, opened::completeExceptionally) }
        Thread.sleep(1_500)
        assertFalse(opened.isDone, "it takes input beside the shell of the replaced orchestrator")
        replaced.manager.sendInput("echo LA''ST\n"); replaced.await("LAST")   // what it took still goes in
        replaced.manager.disconnect()
        opened.get(2, java.util.concurrent.TimeUnit.SECONDS)
        next.manager.sendInput("echo NE''XT\n"); next.await("NEXT")
        next.manager.shutdownForTest()
    }

    /** Only sshd's own CLOSE says that the old input is over; a session that ends says nothing about what waits in its socket. */
    @Test(timeout = 60_000)
    fun aShellIsClosedBySshdOnlyWhenSshdSaysSo() {
        fun shell(s: com.jcraft.jsch.Session) = (com.jcraft.jsch.WatchedShell.open(s) as com.jcraft.jsch.WatchedShell).also { it.connect(10_000) }
        val session = fixture.openRawSession()
        val asked = shell(session)
        asked.sendClose()
        waitUntil(5_000, "sshd to answer") { asked.closedBySshd }
        assertFalse(asked.isConnected)
        val left = shell(session)
        assertFalse(left.closedBySshd)
        session.disconnect()
        assertFalse(left.isConnected)
        assertFalse(left.closedBySshd, "the end of the session was taken for sshd's answer")
    }

    /** JSch closes a channel whose output nobody takes from the same place as on sshd's CLOSE; sshd may still have input to pass on. */
    @Test(timeout = 60_000)
    fun aShellWhoseOutputNobodyTakesIsNotClosedBySshd() {
        val session = fixture.openRawSession()
        val shell = com.jcraft.jsch.WatchedShell.open(session) as com.jcraft.jsch.WatchedShell
        shell.setOutputStream(object : java.io.OutputStream() {
            override fun write(b: Int) = throw java.io.IOException("nobody reads")
            override fun write(b: ByteArray, off: Int, len: Int) = throw java.io.IOException("nobody reads")
        })
        shell.connect(10_000)
        waitUntil(5_000, "JSch to give the channel up") { !shell.isConnected }
        assertTrue(session.isConnected)
        assertFalse(shell.closedBySshd)
        session.disconnect()
    }

    /** The ordinary way back: how long the new connection takes, with the old shell's end confirmed by sshd meanwhile. */
    @Test(timeout = 120_000)
    fun anOrdinaryReconnectIsNotHeldUp() = runBlocking {
        for ((name, latency) in listOf("loopback" to 0L, "150 ms away" to 150L)) {
            Relay(fixture.port, bytesPerSecond = if (latency > 0) 10_000_000 else 0, latencyMs = latency).use { link ->
                val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()), execWired = { true })
                fun tab() = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool))
                val live = tab().also { it.open(link.port) }
                val took = List(11) { i ->
                    val old = tab().also { it.open(link.port, target("tab")); it.manager.sendInput("echo RE''ADY$i\n"); it.await("READY$i") }
                    val next = tab()
                    val t0 = System.nanoTime()
                    old.manager.disconnect(); next.open(link.port, target("tab"))
                    ((System.nanoTime() - t0) / 1_000_000).also { assertSame(live.manager.getSession(), next.manager.getSession()); next.manager.disconnect() }
                }.sorted()
                println("a reconnect took ${took[5]}ms (median of 11, longest ${took.last()}ms), $name")
                assertTrue(took[5] < 1_500, "$name: $took")
                live.manager.shutdownForTest()
            }
        }
    }

    /** The server is heard, so its silence never condemns the link, but the closed tab's write never ends. */
    @Test(timeout = 120_000)
    fun aClosedTabsWriteThatNeverEndsGivesTheTransportUp() = runBlocking {
        Relay(fixture.port, receiveBuffer = 262_144).use { link ->
            val pool = ServerTransportPool(ServerStorage(InMemoryKeyValueStore()), execWired = { true })
            fun tab() = Tab(SshManager(ServerStorage(InMemoryKeyValueStore()), transportPool = pool, pieceCapMs = 12_000))
            val live = tab(); val tabs = List(5) { tab() }
            try {
                live.open(link.port); tabs.forEach { it.open(link.port) }
                live.manager.sendInput("(for i in \$(seq 200); do sleep 0.5; echo tick; done) & echo TICK''ING\n"); live.await("TICKING")
                tabs.forEach { it.manager.sendInput("stty raw -echo; echo RE''ADY; cat > /dev/null\n"); it.await("READY") }
                link.upStalled = true
                pasteUntilStuck(tabs)
                tabs.forEach { it.manager.disconnect() }
                waitUntil(40_000, "the live tab to be told") { live.lost.get() > 0 }
            } finally {
                link.close()   // a shutdown never waits for a stuck write
                (tabs + live).forEach { it.manager.shutdownForTest() }
            }
        }
    }

    /** Without a pool the transport is the tab's own: its socket is closed when the close waits behind a stuck write. */
    @Test(timeout = 60_000)
    fun aTransportOfItsOwnEndsThoughItsWriteIsStuck() = runBlocking {
        val released = java.util.concurrent.CountDownLatch(1)
        val block = java.util.concurrent.atomic.AtomicBoolean(false)
        TransportWriteGuard.outputForTest = { raw ->
            object : java.io.FilterOutputStream(raw) {
                override fun write(b: ByteArray, off: Int, len: Int) { if (block.get()) released.await(); out.write(b, off, len) }
                override fun close() { released.countDown(); super.close() }
            }
        }
        try {
            val tab = Tab(newManager())
            tab.open()
            tab.manager.sendInput("echo RE''ADY\n"); tab.await("READY")
            val session = tab.manager.getSession()!!
            block.set(true)
            tab.manager.sendInput("x")
            Thread.sleep(300)
            timed(2_000, "closing the tab") { tab.manager.disconnect() }
            waitUntil(3_000, "the transport to end") { !session.isConnected }
        } finally {
            TransportWriteGuard.outputForTest = null
            released.countDown()
        }
    }

    private inner class Tab(val manager: SshManager) {
        private val output = StringBuffer()
        val lost = AtomicInteger()
        fun shown() = output.length
        suspend fun open(port: Int = fixture.port, into: ServerTransportPool.Target? = null) {
            manager.connect(
                fixture.server.copy(port = port), onOutput = { output.append(it) }, onConnectionLost = { lost.incrementAndGet() },
                into = into,
            )
        }
        fun await(what: String) = waitUntil(15_000, "$what: ${output.takeLast(300)}") { what in output }
    }

    /** Loopback relay to the fixture's sshd: client to server at [bytesPerSecond] and [latencyMs] late; [freeze] stops it carrying anything. */
    private class Relay(
        private val target: Int, private val bytesPerSecond: Int = 0, private val latencyMs: Long = 0,
        /** Below loopback's segment (64 KB) a link that stood still goes on only in TCP's window probes, at ~100 KB/s. */
        private val receiveBuffer: Int = 16_384,
        /** As routers do and a relay does not: what waits here was not taken off the client's hands, so it is gone when the client resets the connection. */
        private val packets: Boolean = false,
    ) : AutoCloseable {
        private val listener = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        private val sockets = java.util.concurrent.CopyOnWriteArrayList<Socket>()
        private val generation = AtomicInteger()
        @Volatile private var frozenBelow = 0
        val port: Int get() = listener.localPort

        init {
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val client = listener.accept().apply { receiveBufferSize = receiveBuffer }
                        val server = Socket("127.0.0.1", target)
                        sockets += client; sockets += server
                        val mine = generation.incrementAndGet()
                        pipe(client, server, mine, bytesPerSecond, up = true)
                        pipe(server, client, mine, 0)
                    }
                }
            }
        }

        private fun pipe(from: Socket, to: Socket, mine: Int, rate: Int, up: Boolean = false) = thread(isDaemon = true) {
            val late = if (latencyMs > 0) java.util.concurrent.LinkedBlockingQueue<Pair<Long, ByteArray>>() else null
            if (rate > 0 && late != null) deliverLate(late, from, to, rate)
            runCatching {
                val buffer = ByteArray(4096)
                while (true) {
                    val n = from.getInputStream().read(buffer)
                    if (n < 0) break
                    while (mine <= frozenBelow || (up && upStalled && mine <= stalledTo)) Thread.sleep(50)
                    if (up && packets && wasReset(from)) break
                    if (rate > 0 && late != null) { late.put(System.nanoTime() to buffer.copyOf(n)); continue }
                    to.getOutputStream().write(buffer, 0, n)
                    if (rate > 0) Thread.sleep(n * 1000L / rate)
                }
            }
            runCatching { if (rate > 0 && late != null) late.put(0L to ByteArray(0)) else to.close() }
        }

        /** The kernel forgets a connection the peer reset, and keeps one the peer closed (CLOSE_WAIT) until we close it. */
        private fun wasReset(client: Socket): Boolean {
            val ends = "%04X".format(client.localPort) to "%04X".format(client.port)
            return listOf("/proc/net/tcp", "/proc/net/tcp6").none { file ->
                File(file).takeIf { it.exists() }?.readLines().orEmpty().any { line ->
                    val f = line.trim().split(Regex("\\s+"))
                    f.size > 3 && f[1].endsWith(":" + ends.first) && f[2].endsWith(":" + ends.second) && f[3] != "07"
                }
            }
        }

        /** Takes all the client writes at once, as a deep buffer on the way does: what is written has not arrived for long. */
        private fun deliverLate(late: java.util.concurrent.BlockingQueue<Pair<Long, ByteArray>>, from: Socket, to: Socket, rate: Int) = thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val (at, data) = late.take()
                    if (data.isEmpty()) break
                    val wait = latencyMs - (System.nanoTime() - at) / 1_000_000
                    if (wait > 0) Thread.sleep(wait)
                    if (packets && wasReset(from)) break
                    to.getOutputStream().write(data)
                    Thread.sleep(data.size * 1000L / rate)
                }
            }
            runCatching { to.close() }
        }

        @Volatile private var stalledTo = 0
        /** Client to server stands still on the connections made so far; the way back goes on. */
        @Volatile var upStalled = false
            set(value) { stalledTo = generation.get(); field = value }
        /** Connections made so far carry nothing any more, without being closed: a dead TCP path. */
        fun freeze() { frozenBelow = Int.MAX_VALUE }
        /** Connections made from now on work again. */
        fun thawNew() { frozenBelow = generation.get() }

        override fun close() {
            runCatching { listener.close() }
            sockets.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun execChannelRoundTripsCommandOutput() = runBlocking {
        val manager = newManager()
        try {
            manager.connect(fixture.server, onOutput = {}, onConnectionLost = {})
            val session = assertNotNull(manager.getSession())
            val result = session.execCapture("echo ROUNDTRIP-\$((6*7))")
            assertEquals(0, result.exit, "exec should exit 0, got: ${result.out}")
            assertContains(result.out, "ROUNDTRIP-42", message = "remote shell must evaluate and return output")
        } finally {
            manager.shutdownForTest()
        }
    }

    /**
     * `uploadFile` is the path every sessions.json push and script install rides.
     * Note it uses an exec channel + `cat` rather than SFTP (deliberate — SFTP is
     * unreliable through the Cloudflare WebSocket tunnel), so this asserts the
     * bytes really land, whatever the mechanism.
     */
    @Test
    fun uploadFileLandsExactBytesOnDisk() = runBlocking {
        val manager = newManager()
        try {
            manager.connect(fixture.server, onOutput = {}, onConnectionLost = {})
            val dir = File(fixture.home, "uploads")
            // Non-ASCII + newlines + shell metacharacters: a naive quoting bug in
            // the upload path would corrupt exactly this.
            val payload = "line-1\nčeština ěščř\n{\"json\":true}\n\$NOT_EXPANDED `no-subshell`\n"
            val remotePath = manager.uploadFile(
                payload.toByteArray(Charsets.UTF_8),
                dir.absolutePath,
                "payload.txt",
            )
            assertEquals(File(dir, "payload.txt").absolutePath, remotePath)
            val landed = File(dir, "payload.txt")
            waitUntil(10_000, "uploaded file to appear at ${landed.absolutePath}") { landed.isFile }
            assertEquals(payload, landed.readText(Charsets.UTF_8), "uploaded bytes must match exactly")
        } finally {
            manager.shutdownForTest()
        }
    }

    /** F5i I2: the returned path is the file's own, whatever the name; the quoting stays in the command. */
    @Test
    fun uploadFileReturnsThePathTheFileReallyHas() = runBlocking {
        val manager = newManager()
        try {
            manager.connect(fixture.server, onOutput = {}, onConnectionLost = {})
            val dir = File(fixture.home, "up'loads x")
            for (name in listOf("it's.png", "two words.png", "příloha ž.png", "\$HOME `x`.png", "two\nlines.png")) {
                val remotePath = manager.uploadFile(name.toByteArray(Charsets.UTF_8), dir.absolutePath, name)
                assertEquals(File(dir, name).absolutePath, remotePath)
                assertEquals(name, File(remotePath).readText(Charsets.UTF_8), "the file is where the path says")
            }
            assertEquals(5, dir.listFiles()!!.size, "and nothing else was created: ${dir.list()?.toList()}")
        } finally {
            manager.shutdownForTest()
        }
    }

    /** F5i I1: a character whose bytes arrive in two reads of the shell channel comes out whole. */
    @Test
    fun aCharacterSplitBetweenTwoReadsSurvives() = runBlocking {
        val manager = newManager()
        val output = StringBuilder()
        try {
            manager.connect(
                fixture.server,
                onOutput = { chunk -> synchronized(output) { output.append(chunk) } },
                onConnectionLost = {},
            )
            // ž = c5 be, ─ = e2 94 80, 😀 = f0 9f 98 80; the echoed command line holds the octal escapes, never the text
            manager.sendInput(
                "printf 'X\\305'; sleep 0.4; printf '\\276\\342\\224'; sleep 0.4; printf '\\200\\360\\237'; sleep 0.4; printf '\\230\\200Y'; echo; echo EN''D\n"
            )
            waitUntil(20_000, "the shell to finish printing") { synchronized(output) { output.contains("END") } }
            val text = synchronized(output) { output.toString() }
            assertContains(text, "Xž─😀Y")
        } finally {
            manager.shutdownForTest()
        }
    }

    /**
     * `disconnect()` on a session that is ACTIVELY streaming — which is what a real
     * session is (an attached claude pane emits its spinner continuously).
     *
     * That condition is load-bearing, not incidental. `disconnect()` joins its read
     * loop before closing the channel, and the loop sits in a blocking,
     * non-cancellable `inputStream.read()`; it can only notice cancellation when
     * bytes arrive. On a silent shell `disconnect()` therefore does not return at
     * all — see `shutdownForTest` and the report. This test asserts the real path,
     * and deliberately does NOT paper over the idle one.
     */
    @Test
    fun disconnectClosesAStreamingSessionCleanly() = runBlocking {
        val manager = newManager()
        val output = StringBuilder()
        manager.connect(
            fixture.server,
            onOutput = { chunk -> synchronized(output) { output.append(chunk) } },
            onConnectionLost = {},
        )
        val session = assertNotNull(manager.getSession())
        manager.sendInput("while :; do printf 'tick '; sleep 0.05; done\n")
        waitUntil(20_000, "the remote shell to start streaming") {
            synchronized(output) { output.contains("tick") }
        }

        val elapsed = kotlin.system.measureTimeMillis { manager.disconnect() }
        assertTrue(elapsed < 20_000, "disconnect() took ${elapsed}ms on a streaming session")
        assertFalse(manager.isConnected, "isConnected must be false after disconnect")
        assertEquals(null, manager.getSession(), "getSession() must be cleared after disconnect")
        waitUntil(5_000, "underlying jsch session to close") { !session.isConnected }
    }

    /**
     * A key that is not in authorized_keys must FAIL — and fail fast. The
     * `withTimeoutOrNull` is the real assertion: a hang here would look like a
     * passing test in a suite that only checked "did it throw".
     */
    @Test
    fun wrongKeyFailsAuthenticationWithoutHanging() = runBlocking {
        val manager = newManager()
        val outcome = withTimeoutOrNull(30_000) {
            runCatching {
                manager.connect(fixture.serverWithWrongKey, onOutput = {}, onConnectionLost = {})
            }
        }
        assertNotNull(outcome, "connect() with a wrong key HUNG past 30s instead of failing")
        assertTrue(outcome.isFailure, "connect() must fail with a key absent from authorized_keys")
        val message = outcome.exceptionOrNull()?.message.orEmpty()
        assertTrue(
            message.contains("Auth", ignoreCase = true) ||
                message.contains("fail", ignoreCase = true),
            "expected an auth failure, got: $message",
        )
        manager.shutdownForTest()
    }

    private fun newManager() = SshManager(ServerStorage(InMemoryKeyValueStore()))

    companion object {
        private const val NEW = "<NEW>"
        private lateinit var fixture: SshdFixture

        @BeforeClass
        @JvmStatic
        fun boot() {
        // the default grows to megabytes on some machines and takes in a whole paste: then no write ever blocks
        TransportWriteGuard.sendBufferForTest = 262_144
        // NO SILENT SKIP. The Gradle task already refuses to run without
        // sshd/tmux/jq (see :shared:integrationTest's doFirst), so an unsupported
        // box HERE is a wiring problem — and a JUnit "skipped" on these tests is
        // indistinguishable from a pass in CI. Fail loudly, naming what is missing.
        SshdFixture.unsupportedReason?.let {
            error("integration environment incomplete — $it")
        }
            fixture = SshdFixture.start()
        }

        @AfterClass
        @JvmStatic
        fun shutdown() {
            TransportWriteGuard.sendBufferForTest = null
            if (::fixture.isInitialized) fixture.close()
        }
    }
}
