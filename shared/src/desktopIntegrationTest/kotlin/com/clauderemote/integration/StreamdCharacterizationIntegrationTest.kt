package com.clauderemote.integration

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ConnectionRegistry
import com.clauderemote.session.service.PooledExecTransportManager
import com.clauderemote.session.service.PooledRemoteExec
import com.clauderemote.session.service.TranscriptService
import com.clauderemote.session.service.UngatedExecChannels
import com.clauderemote.storage.ServerStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * B2c K1b (KCT-1, KCT-7, R12; class (c)): the REFERENCE of the streamd line path, taken from the real `streamd.py`
 * (`TranscriptService.STREAMD_SCRIPT`) in a private HOME, and the real client reader (`TranscriptService` over a real sshd
 * exec channel) driven through the same lockstep scenarios.
 *
 * On the base there is no sink: what can be recorded is (a) the raw NDJSON of the daemon, decoded to `(u, f, o, bytes)`, and
 * (b) the state of the `TranscriptStream` (entries, `offsetFor`). The T5 parity of the crd lane compares against (a).
 * Lockstep: one write, wait for exactly the expected delta, next write — the hand-written golden tuples below do not depend
 * on a tick boundary of either process (KCT-1). Everything lives under the fixture's sandbox HOME; no live `~/.claude`.
 */
class StreamdCharacterizationIntegrationTest {
    private lateinit var fixture: SshdFixture
    private lateinit var session: com.jcraft.jsch.Session
    private lateinit var registry: ConnectionRegistry
    private val tabs = TabManager()
    private val scope = CoroutineScope(Job() + Dispatchers.IO)
    private val procs = CopyOnWriteArrayList<Process>()

    @Before fun boot() {
        SshdFixture.unsupportedReason?.let { error("integration environment incomplete — $it") }
        CommFlags.resetForTest()
        fixture = SshdFixture.start()
        session = fixture.openRawSession()
        registry = ConnectionRegistry(ServerStorage(InMemoryKeyValueStore()), tabs)
        registry.execSessions = PooledExecTransportManager { session }
        registry.execChannels = UngatedExecChannels { session }
        registry.remoteExec = PooledRemoteExec(UngatedExecChannels { session })
        fixture.writeSandboxPs()
        File(fixture.home, ".claude-remote").mkdirs()
        File(fixture.home, ".claude-remote/streamd.py").writeText(TranscriptService.STREAMD_SCRIPT)
    }

    @After fun shutdown() {
        scope.cancel()
        procs.forEach { it.destroyForcibly() }
        CommFlags.resetForTest()
        if (::session.isInitialized) session.disconnect()
        if (::fixture.isInitialized) fixture.close()
    }

    private fun userLine(id: String, pad: Int = 0) =
        """{"type":"user","uuid":"$id","timestamp":"2026-12-10T10:00:00.000Z","message":{"role":"user","content":"hello $id${"x".repeat(pad)}"}}"""

    private fun transcript(uuid: String): File =
        File(fixture.home, ".claude/projects/-work/$uuid.jsonl").also { it.parentFile.mkdirs() }

    // ---- the raw reference ----

    private class Delta(val id: String, val u: String, val f: Long?, val o: Long, val z: Boolean, val bytes: ByteArray)

    private inner class RawDaemon {
        val p: Process = ProcessBuilder("python3", File(fixture.home, ".claude-remote/streamd.py").path)
            .apply { environment()["HOME"] = fixture.home.path; redirectError(ProcessBuilder.Redirect.DISCARD) }
            .start().also { procs += it }
        val deltas = CopyOnWriteArrayList<Delta>()
        val rawLines = CopyOnWriteArrayList<String>()
        @Volatile var hello = false
        init {
            Thread {
                p.inputStream.bufferedReader().forEachLine { line ->
                    rawLines += line
                    val o = Json.parseToJsonElement(line).jsonObject
                    when (o["t"]?.jsonPrimitive?.content) {
                        "hello" -> hello = true
                        "d" -> {
                            val z = o["z"]?.jsonPrimitive?.content == "1"
                            val raw = java.util.Base64.getDecoder().decode(o["b"]!!.jsonPrimitive.content)
                            deltas += Delta(
                                o["id"]!!.jsonPrimitive.content, o["u"]!!.jsonPrimitive.content, o["f"]?.jsonPrimitive?.content?.toLong(),
                                o["o"]!!.jsonPrimitive.content.toLong(), z,
                                if (z) java.util.zip.GZIPInputStream(raw.inputStream()).readBytes() else raw,
                            )
                        }
                    }
                }
            }.apply { isDaemon = true }.start()
        }
        fun send(json: String) { p.outputStream.write((json + "\n").toByteArray()); p.outputStream.flush() }
        fun watch(id: String, uuid: String, off: Long, z: Boolean = true) =
            send(JsonObject(mapOf("op" to kotlinx.serialization.json.JsonPrimitive("watch"), "id" to kotlinx.serialization.json.JsonPrimitive(id),
                "cwd" to kotlinx.serialization.json.JsonPrimitive("/work"), "uuid" to kotlinx.serialization.json.JsonPrimitive(uuid),
                "off" to kotlinx.serialization.json.JsonPrimitive(off), "z" to kotlinx.serialization.json.JsonPrimitive(if (z) 1 else 0))).toString())
        fun awaitDeltas(n: Int) = waitUntil(15_000, "$n raw deltas (have ${deltas.size}: ${rawLines.takeLast(3)})") { deltas.size >= n }
    }

    // ---- the real client reader over the real daemon ----

    private fun client(sessionId: String, uuid: String, offset: Long): Pair<TranscriptService, com.clauderemote.session.transcript.TranscriptStream> {
        tabs.addTab(ClaudeSession(
            id = sessionId, server = fixture.server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
            tmuxSessionName = "claude-server-$sessionId", connectionType = ConnectionType.SSH,
        ))
        val svc = TranscriptService(scope, registry, tabs, { false }, { _, _ -> }, null, { _, _ -> null })
        svc.ensureTranscriptStream(sessionId)
        val s = svc.streamOrNull(sessionId)!!.also { it.primeForTest(uuid, offset) }
        svc.registerStreamWatch(sessionId)
        return svc to s
    }

    private fun ids(s: com.clauderemote.session.transcript.TranscriptStream) = s.entries.value.map { it.id }

    // ---- scenarios ----

    @Test fun appendCompleteLinesAndAPartialLineWaitsForItsNewline() {
        val u = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        val file = transcript(u)
        val l0 = userLine("p0") + "\n"
        file.writeText(l0)
        val s0 = file.length()
        val raw = RawDaemon(); waitUntil(10_000, "raw hello") { raw.hello }
        raw.watch("t1", u, s0)
        val (svc, stream) = client("t1", u, s0)
        // the client's own watch needs the real hello over sshd; wait for its channel to be live via the first delta below
        val a = userLine("p1") + "\n" + userLine("p2") + "\n"
        file.appendText(a)
        raw.awaitDeltas(1)
        val d1 = raw.deltas[0]
        assertEquals(Triple("t1", u, s0), Triple(d1.id, d1.u, d1.f), "chunk START offset f")
        assertEquals(s0 + a.length, d1.o); assertTrue(d1.z); assertEquals(a, String(d1.bytes), "the bytes [f, o)")
        waitUntil(20_000, "client delivered p1,p2 (${stream.entries.value.size})") { ids(stream) == listOf("p1", "p2") }
        assertEquals(s0 + a.length, stream.offsetFor(u))
        // a line without its newline is not delivered; it is, whole, once the newline is there
        val half = userLine("p3")
        file.appendText(half)
        Thread.sleep(2_500)
        assertEquals(1, raw.deltas.size, "no complete line yet")
        assertEquals(listOf("p1", "p2"), ids(stream))
        file.appendText("\n")
        raw.awaitDeltas(2)
        assertEquals(Triple(s0 + a.length, s0 + a.length + half.length + 1, half + "\n"), Triple(raw.deltas[1].f, raw.deltas[1].o, String(raw.deltas[1].bytes)))
        waitUntil(10_000, "client delivered p3") { ids(stream) == listOf("p1", "p2", "p3") }
        assertEquals(s0 + a.length + half.length + 1, stream.offsetFor(u))
        svc.unregisterStreamWatch(fixture.server.id, "t1")
    }

    @Test fun aLineOverTwoHundredKilobytesIsOneDeltaAndReachesTheClient() {
        val u = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
        val file = transcript(u)
        file.writeText(userLine("q0") + "\n")
        val s0 = file.length()
        val raw = RawDaemon(); waitUntil(10_000, "raw hello") { raw.hello }
        raw.watch("t2", u, s0)
        val (svc, stream) = client("t2", u, s0)
        val big = userLine("q1", pad = 250_000) + "\n"
        file.appendText(big)
        raw.awaitDeltas(1)
        val d = raw.deltas[0]
        assertEquals(Triple(s0, s0 + big.length, big.length), Triple(d.f, d.o, d.bytes.size), "one delta, whole line, not cut at 200 KB")
        waitUntil(30_000, "client delivered q1") { ids(stream) == listOf("q1") }
        assertEquals(s0 + big.length, stream.offsetFor(u))
        svc.unregisterStreamWatch(fixture.server.id, "t2")
    }

    @Test fun aTruncatedFileIsReadAgainFromItsStartAndTheClientKeepsItsOffset() {
        val u = "cccccccc-cccc-cccc-cccc-cccccccccccc"
        val file = transcript(u)
        val l = (0 until 4).joinToString("") { userLine("r$it") + "\n" }
        file.writeText(l)
        val s0 = file.length()
        val raw = RawDaemon(); waitUntil(10_000, "raw hello") { raw.hello }
        raw.watch("t3", u, s0)
        val (svc, stream) = client("t3", u, s0)
        val short = userLine("r9") + "\n"                       // shorter than what the watch had consumed
        file.writeText(short)
        raw.awaitDeltas(1)
        val d = raw.deltas[0]
        assertEquals(Triple(0L, short.length.toLong(), short), Triple(d.f, d.o, String(d.bytes)), "rotation/truncation: from 0")
        waitUntil(20_000, "client delivered r9") { ids(stream) == listOf("r9") }
        assertEquals(s0, stream.offsetFor(u), "the client never moves its offset backwards: the safety poll owns that case")
        svc.unregisterStreamWatch(fixture.server.id, "t3")
    }

    @Test fun aRotatedUuidWatchStartsFromTheEndAndOnlyNewBytesFlow() {
        val u1 = "dddddddd-dddd-dddd-dddd-dddddddddddd"; val u2 = "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee"
        val f1 = transcript(u1); val f2 = transcript(u2)
        f1.writeText(userLine("s0") + "\n"); f2.writeText(userLine("n0") + "\n" + userLine("n1") + "\n")
        val raw = RawDaemon(); waitUntil(10_000, "raw hello") { raw.hello }
        raw.watch("t4", u1, f1.length())
        raw.watch("t4", u2, -1)                                 // the same id, the new uuid: from EOF
        val (svc, stream) = client("t4", u1, f1.length())
        stream.primeForTest(u2, 0); svc.registerStreamWatch("t4")
        Thread.sleep(2_500)
        assertEquals(0, raw.deltas.size, "from EOF: the old content is the client's own backlog poll")
        val add = userLine("n2") + "\n"
        val s2 = f2.length()
        f2.appendText(add)
        raw.awaitDeltas(1)
        assertEquals(Triple(u2, s2, s2 + add.length), Triple(raw.deltas[0].u, raw.deltas[0].f, raw.deltas[0].o))
        svc.unregisterStreamWatch(fixture.server.id, "t4")
    }
}
