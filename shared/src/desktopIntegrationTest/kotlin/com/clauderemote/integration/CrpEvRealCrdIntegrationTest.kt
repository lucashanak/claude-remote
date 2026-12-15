package com.clauderemote.integration

import com.clauderemote.session.service.crp.codec.CrpCodec
import com.clauderemote.session.service.crp.codec.CrpDecoder
import com.clauderemote.session.service.crp.codec.CrpDir
import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpEvPos
import com.clauderemote.session.service.crp.conn.CrpIds
import com.clauderemote.session.service.crp.conn.CrpKeyStrikes
import com.clauderemote.session.service.crp.conn.CrpStreamDeps
import com.clauderemote.session.service.crp.conn.CrpStreamDown
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.conn.CrpStreamLink
import com.clauderemote.session.service.crp.conn.CrpStreamUp
import com.clauderemote.session.service.crp.ev.CrpEvSource
import com.clauderemote.session.service.crp.ev.EvConsumer
import com.clauderemote.session.service.crp.ev.EvPhase
import com.clauderemote.session.service.crp.ev.newCrpEvSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * B2b K3 against the REAL crd (`CRD_BIN`, as [CrdIntegrationTest]): the ev source driven by a small wire driver — HELLO, WELCOME,
 * `SUB`/`UNSUB`/`ACK` over `crd --stdio` of a daemon in crd's test mode on the fixture's private root — with the events files
 * of that root as the source of the lines. It is NOT the CRP connection (that is K's, round 2): what it proves is the
 * automaton, the resume and the R5 sentinel (KBK-1) against what the daemon really does. Without `CRD_BIN` skipped locally,
 * FAILS in CI. Nothing here touches `/tmp/claude-notify` of the box (the daemon's legacy path is under the fixture root, R11).
 */
class CrpEvRealCrdIntegrationTest {
    @get:org.junit.Rule val perTestTimeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(120)

    private var fixture: SshdFixture? = null
    private var daemon: Process? = null
    private var daemonOut: File? = null
    private lateinit var f: SshdFixture
    private lateinit var real: File
    private lateinit var env: Map<String, String>
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wires = CopyOnWriteArrayList<Wire>()
    private val logs = CopyOnWriteArrayList<String>()

    @get:org.junit.Rule val dumpOnFailure = object : org.junit.rules.TestWatcher() {
        override fun failed(e: Throwable?, description: org.junit.runner.Description?) {
            println("---- CRP ev lines ----\n" + logs.takeLast(60).joinToString("\n"))
            daemonOut?.let { println("---- crd serve ----\n" + (runCatching { it.readText() }.getOrDefault("")).takeLast(3000)) }
        }
    }

    @Before fun setUp() {
        assumeTrue(SshdFixture.unsupportedReason ?: "", SshdFixture.isSupported)
        val bin = System.getenv("CRD_BIN")?.let(::File)?.takeIf { it.canExecute() }
        if (bin == null) {
            if (System.getenv("CI") != null) fail("CRD_BIN is not set or not executable: CI must build crd for this test (tests.yml)")
            assumeTrue("CRD_BIN not set (build it with crd/build.sh)", false)
        }
        f = SshdFixture.start("MaxSessions 10\n").also { fixture = it }
        f.startTmuxServer()
        f.writeSandboxPs(File(f.root, "crd.pid"))
        File(f.root, ".crd-test-root").writeText("")
        real = File(f.root, "crd-real")
        bin!!.copyTo(real, overwrite = true)
        real.setExecutable(true, true)
        val xdg = File(f.root, "xdg").apply { mkdirs(); setReadable(true, true); setWritable(true, true); setExecutable(true, true) }
        env = mapOf(
            "CRD_TEST_ROOT" to f.root.absolutePath, "HOME" to f.home.absolutePath, "TMUX_TMPDIR" to f.tmuxTmpDir.absolutePath,
            "XDG_RUNTIME_DIR" to xdg.absolutePath, "DBUS_SESSION_BUS_ADDRESS" to "unix:path=${f.root.absolutePath}/no-dbus",
            "PATH" to f.sandboxPath, "LANG" to "C.UTF-8",
        )
    }

    @After fun tearDown() {
        runCatching { wires.forEach { it.kill() } }
        runCatching { scope.cancel() }
        runCatching { daemon?.destroy(); daemon?.waitFor(5, TimeUnit.SECONDS) }
        runCatching { fixture?.close() }
    }

    private val cache: File get() = File(f.home, ".cache/claude-remote").apply { mkdirs() }

    private fun startDaemon() {
        val out = File(f.root, "crd-serve.out").also { daemonOut = it }
        val pb = ProcessBuilder(real.absolutePath, "serve").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.to(out))
        pb.environment().apply {
            listOf("TMUX", "TMUX_PANE", "NOTIFY_SOCKET", "INVOCATION_ID", "SYSTEMD_EXEC_PID", "CLAUDE_CONFIG_DIR").forEach { remove(it) }
            putAll(env)
        }
        val p = pb.start().also { daemon = it }
        f.trackPid(p.pid())
        File(f.root, "crd.pid").writeText("${p.pid()}\n")
        val sock = File(f.home, ".claude-remote/crd/run/crd.sock")
        val end = System.nanoTime() + 15_000_000_000
        while (!sock.exists()) {
            check(p.isAlive) { "crd serve ended: ${out.readText()}" }
            check(System.nanoTime() < end) { "no crd socket after 15 s" }
            Thread.sleep(50)
        }
    }

    private fun seedFiles(events: Int, notify: Int) {
        File(cache, "events").writeText((1..events).joinToString("") { "claude-remote-ev work x $it\n" })
        File(cache, "notify").writeText((1..notify).joinToString("") { "stop-$it\n" })
    }

    private fun append(name: String, vararg lines: String) = File(cache, name).appendText(lines.joinToString("") { "$it\n" })

    private fun await(what: String, ms: Long = 20_000, cond: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!cond()) { check(System.nanoTime() < end) { "timed out: $what" }; Thread.sleep(20) }
    }

    private class Consumer : EvConsumer {
        class L(val src: String, val text: String)
        val lines = CopyOnWriteArrayList<L>()
        val phases = CopyOnWriteArrayList<EvPhase>()
        val clocks = CopyOnWriteArrayList<Triple<Long, Long, Long>>()
        override fun onClock(attempt: Long, skewMs: Long, errMs: Long) { clocks += Triple(attempt, skewMs, errMs) }
        override fun onLine(attempt: Long, src: String, bytes: ByteArray) { lines += L(src, String(bytes, Charsets.UTF_8)) }
        override fun onPhase(phase: EvPhase) { phases += phase }
        val live: Boolean get() = phases.lastOrNull() is EvPhase.Live
    }

    private fun source(): CrpEvSource {
        val deps = CrpStreamDeps(
            "srv-ev", scope, Dispatchers.IO, { System.nanoTime() / 1_000_000 }, { System.currentTimeMillis() }, { logs += it },
            object : CrpKeyStrikes {
                override fun strike(serverId: String, st: String, key: String, nowMs: Long) = false
                override fun isOff(serverId: String, st: String, key: String) = false
            },
        )
        return assertNotNull(newCrpEvSource(deps), "BP implements the ev source")
    }

    private var att = 100L

    /** One connection: the shim `crd --stdio` as a child of the test, HELLO with `resume` of the source, the frames to the source. */
    private inner class Wire(val src: CrpEvSource) : CrpStreamLink {
        override val attempt: Long = ++att
        override val feats: List<String> = listOf("ev")
        override val maxFrame: Int = Crp.DEFAULT_MAX_FRAME
        private val proc: Process
        private val out: OutputStream
        val welcomed = CountDownLatch(1)
        @Volatile var resumedEv: String? = null
        @Volatile var bye: String? = null
        val errs = CopyOnWriteArrayList<String>()
        val acks = CopyOnWriteArrayList<CrpEvPos>()
        val calls = CopyOnWriteArrayList<String>()
        @Volatile var ended = false

        init {
            val pb = ProcessBuilder(real.absolutePath, "--stdio").redirectError(ProcessBuilder.Redirect.DISCARD)
            pb.environment().apply { listOf("TMUX", "TMUX_PANE").forEach { remove(it) }; putAll(env) }
            proc = pb.start()
            f.trackPid(proc.pid())
            out = proc.outputStream
            wires += this
            val resume = src.helloResume()
            val hello = buildJsonObject {
                put("proto", JsonArray(listOf(JsonPrimitive(1))))
                put("dev", "desktop-bp000001"); put("link", CrpIds.link("srv-ev")); put("att", attempt); put("ie", "5f1c0e9a7b3d2c41")
                put("app", "1.0.test"); put("feats", JsonArray(feats.map { JsonPrimitive(it) })); put("maxFrame", Crp.DEFAULT_MAX_FRAME)
                put("fg", true); put("pingMs", 15_000)
                if (resume != null) put("resume", buildJsonObject { put("ev", resume) })
            }
            val t0 = System.nanoTime()
            write(Crp.MAGIC + CrpCodec.encode(CrpType.HELLO, hello))
            Thread {
                val dec = CrpDecoder(CrpDir.S2C, skipJunk = true)
                val buf = ByteArray(8192)
                try {
                    while (true) {
                        val n = proc.inputStream.read(buf)
                        if (n < 0) break
                        for (fr in dec.feed(buf, 0, n)) when (fr.type) {
                            CrpType.WELCOME -> {
                                resumedEv = fr.header["resumed"]?.jsonObject?.get("ev")?.jsonPrimitive?.content
                                val st = fr.header["streams"]?.jsonObject?.get("ev")?.jsonObject
                                val hs = (System.nanoTime() - t0) / 1_000_000
                                welcomed.countDown()
                                src.onUp(CrpStreamUp(this, attempt, fr.int("now"), System.currentTimeMillis(), hs, st, resumedEv, feats))
                            }
                            CrpType.EV, CrpType.SNAP -> src.onFrame(attempt, fr)
                            CrpType.ERR -> { errs += "${fr.str("code")}/${fr.str("re")}"; if (fr.str("re") in setOf("SUB", "UNSUB", "ACK")) src.onSubRefused(attempt, fr) }
                            CrpType.BYE -> bye = fr.str("code")
                            CrpType.PING -> write(CrpCodec.encode(CrpType.PONG, buildJsonObject { put("t", fr.int("t") ?: 0L) }))
                            else -> {}
                        }
                    }
                } catch (_: Throwable) {
                }
                ended = true
                src.onDown(CrpStreamDown(attempt, CrpCause.EOF, CrpStreamEnd.RETRY))
            }.also { it.isDaemon = true }.start()
        }

        @Synchronized private fun write(b: ByteArray) { out.write(b); out.flush() }

        fun kill() { proc.destroy() }

        override suspend fun sub(st: String, hdr: JsonObject): Boolean {
            calls += if (hdr.isEmpty()) "sub" else "sub:${hdr["ep"]!!.jsonPrimitive.content}/${hdr["seq"]!!.jsonPrimitive.content}"
            write(CrpCodec.encode(CrpType.SUB, JsonObject(hdr + ("st" to JsonPrimitive(st)))))
            return true
        }

        override suspend fun unsub(st: String, hdr: JsonObject): Boolean {
            calls += "unsub"
            write(CrpCodec.encode(CrpType.UNSUB, JsonObject(hdr + ("st" to JsonPrimitive(st)))))
            return true
        }

        override fun ack(ev: CrpEvPos?, tx: Map<String, Long>?): Boolean {
            if (ev == null) return true
            acks += ev
            write(CrpCodec.encode(CrpType.ACK, buildJsonObject { put("acks", buildJsonObject { put("ev", buildJsonObject { put("ep", ev.ep); put("seq", ev.seq) }) }) }))
            return true
        }

        override suspend fun barrier(): Boolean = true
        override fun failAttempt(cause: CrpCause, code: String) { calls += "fail:${cause.wire}"; kill() }
    }

    @Test fun aFreshSubscriptionGetsTheSeededBacklogThenTheNewLinesLiveAndTheDaemonKeepsOurAcks() {
        seedFiles(events = 30, notify = 3)
        startDaemon()
        val src = source(); val c = Consumer()
        src.open(c)
        val w = Wire(src)
        assertTrue(w.welcomed.await(15, TimeUnit.SECONDS), "WELCOME")
        await("Live after the backlog") { c.live }
        assertEquals(28, c.lines.size, "the last 25 of events and the 3 of notify (vector 28)")
        assertEquals(listOf("events", "notify"), c.lines.map { it.src }.distinct())
        assertEquals("claude-remote-ev work x 6", c.lines.first().text, "the blob is the file's line without its newline")
        assertEquals(listOf("sub"), w.calls.take(1), "a SUB without a position")
        assertEquals(1, c.clocks.size); assertEquals(w.attempt, c.clocks.single().first)
        append("events", "claude-remote-ev work x 31", "claude-remote-ev work x 32")
        await("the two live lines") { c.lines.size == 30 }
        assertEquals("claude-remote-ev work x 32", c.lines.last().text)
        await("ack of 30") { w.acks.lastOrNull()?.seq == 30L }
        Thread.sleep(1_500)
        assertNull(w.bye, "the daemon accepted every ack (no E_PROTO)"); assertTrue(w.errs.isEmpty(), w.errs.toString())
        assertEquals(EvPhase.Live(w.attempt), src.phase.value)
    }

    @Test fun aReconnectResumesFromTheAckedPositionAndGetsOnlyWhatCameBetween() {
        seedFiles(events = 3, notify = 0)
        startDaemon()
        val src = source(); val c = Consumer()
        src.open(c)
        val w1 = Wire(src)
        await("Live") { c.live }
        append("events", "claude-remote-ev work x 4")
        await("line 4") { c.lines.size == 4 }
        w1.kill(); await("down") { w1.ended }
        await("Down phase") { src.phase.value is EvPhase.Down }
        append("events", "claude-remote-ev work x 5", "claude-remote-ev work x 6")
        Thread.sleep(1_500) // the daemon follows the file with nobody subscribed
        val w2 = Wire(src)
        assertTrue(w2.welcomed.await(15, TimeUnit.SECONDS))
        assertEquals("replay", w2.resumedEv, "vector 06 against the real daemon")
        assertTrue(w2.calls.none { it.startsWith("sub") }, "no SUB: HELLO.resume is the subscription")
        await("the replay") { c.lines.size == 6 }
        await("Live again") { src.phase.value == EvPhase.Live(w2.attempt) }
        assertEquals(listOf("claude-remote-ev work x 5", "claude-remote-ev work x 6"), c.lines.takeLast(2).map { it.text })
        assertEquals(2, c.clocks.size, "one clock per attempt")
    }

    @Test fun aSubscriptionClosedAndOpenedAgainOnAResumedConnectionGetsASnapNotAReplay() {
        // KBK-1: after HELLO.resume the daemon would replay from that position for a SUB without one; the sentinel makes it a SNAP(epoch)
        seedFiles(events = 3, notify = 0)
        startDaemon()
        val src = source(); val c = Consumer()
        src.open(c)
        val w1 = Wire(src)
        await("Live") { c.live }
        w1.kill(); await("down") { w1.ended }
        val w2 = Wire(src)
        assertTrue(w2.welcomed.await(15, TimeUnit.SECONDS)); await("Live on the resumed connection") { src.phase.value == EvPhase.Live(w2.attempt) }
        src.close()
        await("unsub") { w2.calls.contains("unsub") }
        append("events", "claude-remote-ev work x 4")
        Thread.sleep(1_500)
        val c2 = Consumer()
        src.open(c2)
        await("the sentinel SUB") { w2.calls.any { it == "sub:/0" } }
        await("Live of the second consumer") { c2.live }
        assertEquals(listOf("claude-remote-ev work x 1", "claude-remote-ev work x 2", "claude-remote-ev work x 3", "claude-remote-ev work x 4"), c2.lines.map { it.text }, "the whole backlog, not a replay from the old position")
        assertNull(w2.bye); assertTrue(w2.errs.isEmpty(), w2.errs.toString())
        assertEquals(1, c2.clocks.size, "a new consumer gets its own clock")
    }
}
