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
    @Test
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

    private inner class Tab(val manager: SshManager) {
        private val output = StringBuffer()
        val lost = AtomicInteger()
        suspend fun open(port: Int = fixture.port) {
            manager.connect(fixture.server.copy(port = port), onOutput = { output.append(it) }, onConnectionLost = { lost.incrementAndGet() })
        }
        fun await(what: String) = waitUntil(15_000, "$what: ${output.takeLast(300)}") { what in output }
    }

    /** Loopback relay to the fixture's sshd: client to server at [bytesPerSecond] and [latencyMs] late; [freeze] stops it carrying anything. */
    private class Relay(private val target: Int, private val bytesPerSecond: Int = 0, private val latencyMs: Long = 0) : AutoCloseable {
        private val listener = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        private val sockets = java.util.concurrent.CopyOnWriteArrayList<Socket>()
        private val generation = AtomicInteger()
        @Volatile private var frozenBelow = 0
        val port: Int get() = listener.localPort

        init {
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val client = listener.accept().apply { receiveBufferSize = 16_384 }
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
            if (rate > 0 && late != null) deliverLate(late, to, rate)
            runCatching {
                val buffer = ByteArray(4096)
                while (true) {
                    val n = from.getInputStream().read(buffer)
                    if (n < 0) break
                    while (mine <= frozenBelow || (up && upStalled)) Thread.sleep(50)
                    if (rate > 0 && late != null) { late.put(System.nanoTime() to buffer.copyOf(n)); continue }
                    to.getOutputStream().write(buffer, 0, n)
                    if (rate > 0) Thread.sleep(n * 1000L / rate)
                }
            }
            runCatching { if (rate > 0 && late != null) late.put(0L to ByteArray(0)) else to.close() }
        }

        /** Takes all the client writes at once, as a deep buffer on the way does: what is written has not arrived for long. */
        private fun deliverLate(late: java.util.concurrent.BlockingQueue<Pair<Long, ByteArray>>, to: Socket, rate: Int) = thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val (at, data) = late.take()
                    if (data.isEmpty()) break
                    val wait = latencyMs - (System.nanoTime() - at) / 1_000_000
                    if (wait > 0) Thread.sleep(wait)
                    to.getOutputStream().write(data)
                    Thread.sleep(data.size * 1000L / rate)
                }
            }
            runCatching { to.close() }
        }

        /** Client to server stands still; the way back goes on. */
        @Volatile var upStalled = false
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
        private lateinit var fixture: SshdFixture

        @BeforeClass
        @JvmStatic
        fun boot() {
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
            if (::fixture.isInitialized) fixture.close()
        }
    }
}
