package com.clauderemote.session.service

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SshServer
import com.clauderemote.session.TabManager
import com.clauderemote.session.transcript.HISTORY_MAX_ENTRIES
import com.clauderemote.session.transcript.HistoryPhase
import com.clauderemote.session.transcript.TranscriptStream
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.testsupport.safeDeleteTree
import com.jcraft.jsch.FakeSession
import com.jcraft.jsch.Session
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** [HistoryLoader] over real files: the command runs in a local shell, only the transport is a stand-in. */
class HistoryLoaderTest {
    private val home: File = Files.createTempDirectory("txload").toFile()
    private val dir = File(home, ".claude/projects/-w").also { it.mkdirs() }
    private val job = Job()
    private val server = SshServer(id = "load-${System.nanoTime()}", name = "one", host = "unreachable.invalid", username = "u")
    private val streams = LinkedHashMap<String, TranscriptStream>()
    private val runs = CopyOnWriteArrayList<ExecKind>()
    private val kept = CopyOnWriteArrayList<Boolean>()
    /** Null = the command is really run. */
    @Volatile private var answer: (suspend (Int) -> ExecResult?)? = null

    private val exec = object : RemoteExec {
        override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
            runs += kind; kept += kotlinx.coroutines.currentCoroutineContext()[KeepsReserve.Key] != null
            answer?.invoke(runs.size)?.let { return it }
            val out = ProcessBuilder("sh", "-c", cmd).also { it.environment()["HOME"] = home.path }.start().inputStream.readBytes()
            return ExecResult(out.decodeToString(), 0)
        }
    }
    private val tabs = TabManager()
    private val registry = ConnectionRegistry(ServerStorage(FakeKeyValueStore()), tabs).also {
        it.remoteExec = exec
        it.execSessions = object : ExecTransportManager {
            private val link = MutableStateFlow<LinkState>(LinkState.Up("test")); private val s = FakeSession()
            override fun ensure(serverId: String) {}
            override fun session(serverId: String): Session = s
            override suspend fun await(serverId: String, ms: Long): Session = s
            override fun state(serverId: String): StateFlow<LinkState> = link
            override fun close(serverId: String) {}
            override fun onNetworkLost() {}
            override fun onNetworkAvailable() {}
            override fun generation(serverId: String): Long = 1
            override fun setKeepAlive(ms: Int) {}
        }
    }

    @BeforeTest fun reset() = CommFlags.resetForTest()
    @AfterTest fun end() { CommFlags.resetForTest(); job.cancel(); safeDeleteTree(home) }

    private fun bounded(block: suspend CoroutineScope.() -> Unit) { runBlocking { withTimeout(60_000) { block() } } }
    private suspend fun until(what: String, ok: () -> Boolean) { withTimeoutOrNull(10_000) { while (!ok()) delay(5) } ?: error("not in time: $what") }
    private fun user(id: String, text: String) = """{"type":"user","uuid":"$id","timestamp":"2026-06-07T10:00:00.000Z","message":{"content":"$text"}}"""

    /** A session whose file has [lines] and whose chat holds the last [shown] of them. */
    private suspend fun session(
        id: String, lines: List<String>, shown: Int, s: TranscriptStream = TranscriptStream(server, "/w", CoroutineScope(job + Dispatchers.Default)),
    ): TranscriptStream {
        val uuid = "aaaaaaaa-0000-4000-8000-" + (streams.size + 1).toString().padStart(12, '0')
        val file = File(dir, "$uuid.jsonl").also { it.writeText(lines.joinToString("") { l -> l + "\n" }) }
        streams[id] = s
        s.primeForTest(uuid, 1)
        // As a cut backlog leaves it: more than fits, then only the end.
        s.pushLines(uuid, (1..5_000).map { user("x$it", "z") } + lines.takeLast(shown), file.length())
        s.pushLines(uuid, (1..5_000 - shown).map { user("y$it", "z") }, file.length())
        assertEquals(HistoryPhase.IDLE, s.history.value)
        return s
    }
    private fun loader(max: Long = HistoryLoader.MAX_CHARS) = HistoryLoader(registry, { streams.toMap() }, CoroutineScope(job + Dispatchers.Default), max)
    private fun prompts(n: Int, text: String = "m") = (1..n).map { user("u$it", "$text$it") }
    private fun TranscriptStream.first() = entries.value.first().id

    @Test fun aTapLoadsOnePart() = bounded {
        val s = session("t", prompts(1_000), 100); val l = loader()
        assertEquals("u901", s.first())
        l.load(server.id, "t")
        assertEquals("u501", s.first()); assertEquals(HistoryPhase.IDLE, s.history.value); assertEquals(1, runs.size)
        l.load(server.id, "t"); l.load(server.id, "t")
        assertEquals("u1", s.first()); assertNull(s.history.value)
        l.load(server.id, "t"); assertEquals(3, runs.size, "nothing left to ask for")
        assertTrue(kept.all { it } && runs.all { it == ExecKind.SHORT }, "a short channel that keeps off the reserve")
    }

    @Test fun twoTapsAreOneLoad() = bounded {
        val s = session("t", prompts(1_000), 100); val l = loader(); val open = CompletableDeferred<Unit>()
        answer = { open.await(); null }
        val first = async { l.load(server.id, "t") }; until("the read") { runs.size == 1 }
        l.load(server.id, "t")
        open.complete(Unit); first.await()
        assertEquals(1, runs.size); assertEquals("u501", s.first())
    }

    @Test fun behindTwoTransfersItSaysThatItWaits() = bounded {
        val s = session("t", prompts(1_000), 100); val open = CompletableDeferred<Unit>()
        val holders = (1..2).map { async { withHeavyTransfer(server.id) { open.await() } } }; delay(50)
        val load = async { loader().load(server.id, "t") }
        until("the wait") { s.history.value == HistoryPhase.WAITING }
        assertEquals(0, runs.size)
        answer = { assertEquals(HistoryPhase.LOADING, s.history.value); null }
        open.complete(Unit); holders.awaitAll(); load.await()
        assertEquals("u501", s.first()); assertEquals(HistoryPhase.IDLE, s.history.value)
    }

    @Test fun aFailureIsSaidAndOnlyATapTriesAgain() = bounded {
        val s = session("t", prompts(1_000), 100); val l = loader()
        for (bad in listOf<suspend (Int) -> ExecResult?>({ throw ExecUnavailable(ExecUnavailableReason.IO) }, { ExecResult("H4sIAAAA", 0) }, { error("something else") })) {
            val before = runs.size; answer = bad
            l.load(server.id, "t")
            assertEquals(HistoryPhase.FAILED, s.history.value); assertEquals(before + 1, runs.size)
        }
        answer = null; l.load(server.id, "t"); assertEquals("u501", s.first())
        File(dir, "aaaaaaaa-0000-4000-8000-000000000001.jsonl").writeText("")
        l.load(server.id, "t"); assertEquals(HistoryPhase.CHANGED, s.history.value); assertEquals("u501", s.first())
    }

    @Test fun aMissingPermitIsWaitedFor() = bounded {
        val s = session("t", prompts(1_000), 100)
        answer = { n -> if (n < 3) throw ExecUnavailable(ExecUnavailableReason.GATE_TIMEOUT) else null }
        loader().load(server.id, "t")
        assertEquals(3, runs.size); assertEquals("u501", s.first())
    }

    /** /resume wrote the same records again: a part of nothing but copies is not the end of a tap. */
    @Test fun aPartWithNothingNewGoesOn() = bounded {
        val notes = (1..450).map { """{"type":"system","uuid":"n$it","subtype":"turn_duration","durationMs":5}""" }
        val s = session("t", prompts(50) + notes + (51..150).map { user("u$it", "m") }, 100)
        loader().load(server.id, "t")
        assertEquals(2, runs.size); assertEquals("u1", s.first()); assertNull(s.history.value)
    }

    @Test fun theBeginningWithNothingNewIsAskedForOnce() = bounded {
        val notes = (1..50).map { """{"type":"system","uuid":"n$it","subtype":"turn_duration","durationMs":5}""" }
        val s = session("t", notes + prompts(100), 100)
        loader().load(server.id, "t")
        assertNull(s.history.value); assertEquals(1, runs.size)
    }

    @Test fun overTheEntryLimitNothingMoreIsOffered() = bounded {
        val s = session("t", prompts(9_000), 100); val l = loader()
        repeat(40) { l.load(server.id, "t") }
        assertEquals(HistoryPhase.LIMIT, s.history.value)
        assertTrue(s.entries.value.size in HISTORY_MAX_ENTRIES until HISTORY_MAX_ENTRIES + 400, "${s.entries.value.size}")
        assertEquals(18, runs.size)
    }

    /** The limit is of all sessions together: what goes is what nobody has looked at for the longest time. */
    @Test fun theSessionOffTheScreenTheLongestLetsGo() = bounded {
        val names = listOf("a", "b", "c", "d")
        // 400 messages of 100 characters a part
        for (n in names) session(n, prompts(1_000, "x".repeat(96)), 100)
        val l = loader(max = 100_000)
        for (n in listOf("b", "a", "c", "d")) l.shown(n)
        val onScreen = launch { streams.getValue("b").history.collect { } }; until("shown") { streams.getValue("b").shown }
        l.load(server.id, "b"); l.load(server.id, "a")
        l.load(server.id, "c")
        assertEquals(listOf("u901", "u501", "u501", "u901"), names.map { streams.getValue(it).first() }, "a was shown before c, and b is on the screen")
        assertEquals(HistoryPhase.IDLE, streams.getValue("a").history.value)
        l.shown("a"); l.load(server.id, "a")
        assertEquals(listOf("u501", "u501", "u901", "u901"), names.map { streams.getValue(it).first() })
        // Alone over the limit, with nobody left to let go: what is loaded stays, no more is offered.
        l.load(server.id, "b"); assertEquals("u101", streams.getValue("b").first()); assertEquals("u901", streams.getValue("a").first())
        l.load(server.id, "d")
        assertEquals("u501", streams.getValue("d").first()); assertEquals(HistoryPhase.LIMIT, streams.getValue("d").history.value)
        onScreen.cancel()
    }

    /** The other chat on the screen took the room. Once it leaves the screen or closes, the tap is offered again, and works. */
    @Test fun roomGivenBackIsOfferedAgain() = bounded {
        for (closed in listOf(false, true)) {
            for (n in listOf("a", "b")) session(n, prompts(1_000, "x".repeat(96)), 100)
            val (a, b) = streams.getValue("a") to streams.getValue("b"); val l = loader(max = 100_000)
            val onScreen = launch { b.history.collect { } }; until("shown") { b.shown }
            repeat(2) { l.load(server.id, "b") }; l.load(server.id, "a")
            assertEquals(HistoryPhase.LIMIT, a.history.value)
            delay(HistoryLoader.ROOM_CHECK_MS * 3 / 2); assertEquals(HistoryPhase.LIMIT, a.history.value, "still no room")
            if (closed) { streams.remove("b"); l.forget("b") } else onScreen.cancel()
            until("offered again") { a.history.value == HistoryPhase.IDLE }
            l.load(server.id, "a"); assertEquals("u101", a.first())
            assertEquals(if (closed) "u101" else "u901", b.first(), "off the screen it makes room")
            onScreen.cancel(); streams.clear()
        }
    }

    /** [TranscriptService] tells the loader whose chat is opened: what goes is by that, not by which session is older. */
    @Test fun theServiceSaysWhichChatWasShownLast() = bounded {
        val names = listOf("a", "b", "c")
        for (n in names) tabs.addTab(
            ClaudeSession(
                id = n, server = server, folder = "/w", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT, tmuxSessionName = "claude-server-$n", connectionType = ConnectionType.SSH,
            )
        )
        val scope = CoroutineScope(job + Dispatchers.Default)
        val service = TranscriptService(scope, registry, tabs, { false }, { _, _ -> }, null, { _, _ -> null }, historyMaxChars = 100_000)
        for (n in names) { service.ensureTranscriptStream(n); session(n, prompts(1_000, "x".repeat(96)), 100, service.streamOrNull(n)!!) }
        for (n in listOf("b", "a", "c")) service.transcriptHistoryFlow(n)
        for (n in names) { service.loadEarlier(n); until("$n loaded") { streams.getValue(n).let { it.first() == "u501" && it.history.value == HistoryPhase.IDLE } } }
        until("b let go") { streams.getValue("b").first() == "u901" }
        assertEquals(listOf("u501", "u901", "u501"), names.map { streams.getValue(it).first() })
    }

    /** Two could let go: the order they were shown in decides, not the order they were loaded in. */
    @Test fun ofTwoOffTheScreenTheOneShownEarlierLetsGo() = bounded {
        val names = listOf("a", "b", "c")
        for (n in names) session(n, prompts(1_000, "x".repeat(96)), 100)
        val l = loader(max = 100_000)
        for (n in listOf("b", "a", "c")) l.shown(n)
        for (n in names) l.load(server.id, n)
        assertEquals(listOf("u501", "u901", "u501"), names.map { streams.getValue(it).first() })
    }
}
