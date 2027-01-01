package com.clauderemote.session.service

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SshServer
import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.session.TabManager
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.util.DataMeter
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.FakeSession
import com.jcraft.jsch.Session
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Uploads, transcript pictures and history together never take the channels a key or an answer to a dialog needs. */
class HeavyTransfersTest {
    private class Up(val s: Session) : ExecTransportManager {
        private val link = MutableStateFlow<LinkState>(LinkState.Up("test"))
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

    @BeforeTest fun reset() = CommFlags.resetForTest()
    @AfterTest fun cleanup() = CommFlags.resetForTest()

    private fun gate(crd: Boolean) = GatedExecChannels(
        Up(FakeSession(channels = { type -> if (type == "sftp") object : ChannelSftp() { override fun disconnect() {} } else object : ChannelExec() { override fun disconnect() {} } })),
        crdOn = { crd },
    )

    private fun bounded(block: suspend CoroutineScope.() -> Unit) { runBlocking { withTimeout(20_000) { block() } } }
    private suspend fun until(what: String, ok: () -> Boolean) {
        withTimeoutOrNull(10_000) { while (!ok()) delay(5) } ?: error("not in time: $what")
    }
    /** The turns are per server for the whole process. */
    private fun server() = "heavy-${System.nanoTime()}"

    @Test fun atMostTwoRunAndTheThirdSaysThatItWaits() = bounded {
        val s = server(); val open = CompletableDeferred<Unit>()
        val running = AtomicInteger(); val heard = Collections.synchronizedList(ArrayList<String>())
        val jobs = (1..3).map { i ->
            async { withHeavyTransfer(s, { heard += "$i $it" }) { running.incrementAndGet(); open.await() } }.also { delay(50) }
        }
        assertEquals(2, running.get())
        assertEquals(listOf("3 true"), heard.toList())
        // another server is another line
        assertEquals("x", withHeavyTransfer(server()) { "x" })
        open.complete(Unit); jobs.awaitAll()
        assertEquals(3, running.get())
        assertEquals(listOf("3 true", "3 false"), heard.toList())
    }

    @Test fun aTurnComesBackAfterAFailureAndACancelledWait() = bounded {
        val s = server(); val open = CompletableDeferred<Unit>()
        repeat(3) { assertFailsWith<IllegalStateException> { withHeavyTransfer(s) { error("spadlo") } } }
        val holders = (1..2).map { async { withHeavyTransfer(s) { open.await() } } }
        delay(50)
        var waits = false
        val waiter = launch { withHeavyTransfer(s, { waits = it }) { error("never runs") } }
        delay(50); assertTrue(waits)
        waiter.cancelAndJoin(); assertFalse(waits, "a wait given up is no wait")
        open.complete(Unit); holders.awaitAll()
        withTimeout(1_000) { (1..2).map { async { withHeavyTransfer(s) { delay(20) } } }.awaitAll() }
    }

    /** With crd on there are 5 SHORT permits: heavy transfers and polls, in whichever order, leave two of them. */
    @Test fun transfersAndPollsLeaveTwoPermitsForTheUser() {
        for (crd in listOf(true, false)) for (pollsFirst in listOf(true, false)) bounded {
            val s = server(); val g = gate(crd); val open = CompletableDeferred<Unit>()
            suspend fun poll() = try { g.use(s, ExecKind.POLL) { open.await() } } catch (_: ExecUnavailable) { }
            suspend fun heavy() = withHeavyTransfer(s) {
                try { withContext(Dispatchers.IO) { g.use(s, ExecKind.SHORT, acquireTimeoutMs = 300) { open.await() } } } catch (_: ExecUnavailable) { }
            }
            val jobs = ArrayList<kotlinx.coroutines.Deferred<Unit>>()
            fun polls() { repeat(6) { jobs += async { poll() } } }
            val cap = if (crd) 5 else 6
            if (pollsFirst) { polls(); until("polls") { g.held(s).first == cap - 2 } }
            repeat(4) { jobs += async { heavy() } }
            if (!pollsFirst) { until("transfers") { g.held(s).first == 2 }; polls() }
            delay(200)
            assertEquals(cap - 2, g.held(s).first, "crd=$crd pollsFirst=$pollsFirst")
            // both at once, as a key and an answer would come
            val keys = (1..2).map { async { g.use(s, ExecKind.SHORT, acquireTimeoutMs = 3_000) { delay(150); "key" } } }
            assertEquals(listOf("key", "key"), keys.awaitAll())
            open.complete(Unit); jobs.awaitAll()
        }
    }

    // ---- the callers ----

    private val tab = ClaudeSession(
        id = "t1", server = SshServer(id = "s1", name = "one", host = "unreachable.invalid", username = "u"), folder = "/work",
        mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT, tmuxSessionName = "claude-server-old", connectionType = ConnectionType.SSH,
        claudeSessionId = "11111111-1111-1111-1111-111111111111",
    )

    private class Exec(val answer: suspend (String) -> ExecResult) : RemoteExec {
        val running = AtomicInteger(); val peak = AtomicInteger(); val kept = Collections.synchronizedList(ArrayList<Boolean>())
        override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
            kept += kotlinx.coroutines.currentCoroutineContext()[KeepsReserve.Key] != null
            peak.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            try { return answer(cmd) } finally { running.decrementAndGet() }
        }
    }

    private fun wire(exec: RemoteExec): Pair<ConnectionRegistry, TabManager> {
        val tabs = TabManager().also { it.addTab(tab) }
        val registry = ConnectionRegistry(ServerStorage(FakeKeyValueStore()), tabs)
        registry.remoteExec = exec
        registry.execSessions = Up(FakeSession())
        return registry to tabs
    }

    private val uuid = "aaaaaaaa-0000-4000-8000-000000000001"

    /** Two uploads run: the third and a picture wait, both say so, and pictures come one at a time. */
    @Test fun uploadsAndPicturesShareTheTurns() = bounded {
        val open = CompletableDeferred<Unit>()
        val exec = Exec { cmd -> if ("__IMG_END__" in cmd) { delay(50); ExecResult("QUJD\n\n__IMG_END__\n", 0) } else { open.await(); ExecResult("", 0) } }
        val (registry, tabs) = wire(exec)
        val ops = RemoteOpsService(this, registry, tabs)
        val uploads = (1..3).map { i -> async(Dispatchers.IO) { ops.uploadFile("t1", byteArrayOf(1), "f$i.png") }.also { until("upload $i") { if (i < 3) exec.running.get() == i else WaitingUploads.sessions.value.isNotEmpty() } } }
        assertEquals(2, exec.running.get())
        assertEquals(listOf("t1"), WaitingUploads.sessions.value)
        val waits = Collections.synchronizedList(ArrayList<Boolean>())
        val pictures = (0..1).map { n -> async { ToolImageFetch.fetch(registry, "s1", uuid, "toolu_1", n, 5_000) { waits += it } }.also { until("picture $n") { waits.size == n + 1 } } }
        assertEquals(2, exec.running.get(), "no picture beside two uploads")
        assertEquals(listOf(true, true), waits.toList())
        open.complete(Unit)
        assertEquals(3, uploads.awaitAll().toSet().size)
        for (p in pictures.awaitAll()) assertContentEquals("ABC".toByteArray(), p)
        assertEquals(2, exec.peak.get())
        assertEquals(emptyList(), WaitingUploads.sessions.value)
        assertTrue(exec.kept.all { it }, "every one of them keeps off the reserve")
        assertFalse(waits.last())
    }

    /** Several pictures attached at once: the first that gets its turn does not hide that the others still wait. */
    @Test fun eachWaitingUploadCounts() {
        repeat(2) { WaitingUploads.set("t9", true) }
        WaitingUploads.set("t9", false)
        assertEquals(listOf("t9"), WaitingUploads.sessions.value)
        WaitingUploads.set("t9", false)
        assertEquals(emptyList(), WaitingUploads.sessions.value)
    }

    @Test fun onePictureAtATime() = bounded {
        val exec = Exec { delay(40); ExecResult("QUJD\n\n__IMG_END__\n", 0) }
        val (registry, _) = wire(exec)
        (0..3).map { async(Dispatchers.IO) { ToolImageFetch.fetch(registry, "s1", uuid, "toolu_1", it, 5_000) } }.awaitAll()
        assertEquals(1, exec.peak.get())
    }

    /** The turn of a busy server is waited for without the app's one place for a picture: other servers go on. */
    @Test fun aBusyServerDoesNotHoldThePicturesOfOthers() = bounded {
        val (registry, _) = wire(Exec { ExecResult("QUJD\n\n__IMG_END__\n", 0) })
        val (busy, free) = server() to server(); val open = CompletableDeferred<Unit>()
        val uploads = (1..2).map { async { withHeavyTransfer(busy) { open.await() } } }; delay(50)
        var waits = false
        val behind = async { ToolImageFetch.fetch(registry, busy, uuid, "toolu_1", 0, 10_000) { waits = it } }; until("the wait") { waits }
        val said = ArrayList<Boolean>()
        assertContentEquals("ABC".toByteArray(), withTimeoutOrNull(5_000) { ToolImageFetch.fetch(registry, free, uuid, "toolu_1", 0, 10_000) { said += it } })
        assertEquals(emptyList(), said.toList()); assertTrue(waits)
        open.complete(Unit); uploads.awaitAll(); assertContentEquals("ABC".toByteArray(), behind.await())
    }

    /** A server that stops answering in the middle of a picture: those of the others go on. */
    @Test fun aServerHungInAReadDoesNotHoldThePicturesOfOthers() = bounded {
        val (hung, free) = server() to server(); val open = CompletableDeferred<Unit>(); val asked = Collections.synchronizedList(ArrayList<String>())
        val exec = object : RemoteExec {
            override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
                asked += serverId
                if (serverId == hung) open.await()
                return ExecResult("QUJD\n\n__IMG_END__\n", 0)
            }
        }
        val registry = wire(exec).first
        // two of the hung one: the second must not take the other place
        val stuck = (0..1).map { async { ToolImageFetch.fetch(registry, hung, uuid, "toolu_1", it, 10_000) } }; until("the hung read") { asked.size == 1 }; delay(100)
        assertContentEquals("ABC".toByteArray(), withTimeoutOrNull(5_000) { ToolImageFetch.fetch(registry, free, uuid, "toolu_1", 0, 10_000) })
        assertEquals(listOf(hung, free), asked.toList())
        open.complete(Unit); for (p in stuck.awaitAll()) assertContentEquals("ABC".toByteArray(), p)
    }

    @Test fun threeServersHaveTwoReadsAndOneDecoding() = bounded {
        val exec = Exec { delay(60); ExecResult("QUJD\n\n__IMG_END__\n", 0) }; val registry = wire(exec).first
        val decoding = AtomicInteger(); val peak = AtomicInteger()
        (0..5).map { val s = server(); async(Dispatchers.IO) { ToolImageFetch.fetch(registry, s, uuid, "toolu_1", 0, 10_000, decode = {
            peak.accumulateAndGet(decoding.incrementAndGet(), ::maxOf); Thread.sleep(60); decoding.decrementAndGet(); ToolImageFetch.parse(it)
        }) } }.awaitAll().forEach { assertContentEquals("ABC".toByteArray(), it) }
        assertEquals(2, exec.peak.get()); assertEquals(1, peak.get(), "one is decoded at a time")
    }

    /** One of a server is read at a time, and those that wait for it do not take the server's turns meanwhile. */
    @Test fun picturesOfOneServerTakeOneTurn() = bounded {
        val open = CompletableDeferred<Unit>(); val exec = Exec { open.await(); ExecResult("QUJD\n\n__IMG_END__\n", 0) }
        val (registry, _) = wire(exec); val (s, other) = server() to server()
        val pictures = (0..2).map { async { ToolImageFetch.fetch(registry, s, uuid, "toolu_1", it, 10_000) } } +
            async { ToolImageFetch.fetch(registry, other, uuid, "toolu_1", 0, 10_000) }
        until("a read") { exec.running.get() > 0 }; delay(100)
        assertEquals("upload", withTimeoutOrNull(5_000) { withHeavyTransfer(s) { "upload" } })
        open.complete(Unit); pictures.awaitAll()
        assertEquals(2, exec.peak.get(), "one of each server")
    }

    @Test fun anotherTryHasOnlyTheTimeThatIsLeft() = bounded {
        val asked = Collections.synchronizedList(ArrayList<Long>())
        val exec = object : RemoteExec {
            override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
                asked += totalMs
                if (asked.size < 3) throw ExecUnavailable(ExecUnavailableReason.GATE_TIMEOUT)
                return ExecResult("QUJD\n\n__IMG_END__\n", 0)
            }
        }
        ToolImageFetch.fetch(wire(exec).first, "s1", uuid, "toolu_1", 0, 10_000)
        assertTrue(asked[2] <= 9_100, "$asked")
    }

    /** "Waiting" is over once the read runs, whichever of the turns was waited for. */
    @Test fun theWaitEndsBeforeTheRead() = bounded {
        val waits = Collections.synchronizedList(ArrayList<Boolean>()); val atRead = Collections.synchronizedList(ArrayList<List<Boolean>>())
        val open = CompletableDeferred<Unit>()
        val exec = Exec { atRead += waits.toList(); if (atRead.size == 1) open.await(); ExecResult("QUJD\n\n__IMG_END__\n", 0) }
        val registry = wire(exec).first
        val first = async { ToolImageFetch.fetch(registry, "s1", uuid, "toolu_1", 0, 5_000) }; until("the first read") { atRead.size == 1 }
        val second = async { ToolImageFetch.fetch(registry, "s1", uuid, "toolu_1", 1, 5_000) { waits += it } }; until("the wait") { waits.size == 1 }
        open.complete(Unit); first.await(); second.await()
        assertEquals(listOf(true, false), atRead[1])
    }

    @Test fun whatIsReadIsMetered() = bounded {
        val answer = "QUJD\n\n__IMG_END__\n"; val before = DataMeter.transcriptBytes()
        ToolImageFetch.fetch(wire(Exec { ExecResult(answer, 0) }).first, "s1", uuid, "toolu_1", 0, 5_000)
        assertEquals(answer.length.toLong(), DataMeter.transcriptBytes() - before)
    }

    @Test fun aPictureWithoutAFreePermitIsTriedAgainAndOtherFailuresAreNot() = bounded {
        var calls = 0
        val busy = Exec { if (++calls < 3) throw ExecUnavailable(ExecUnavailableReason.GATE_TIMEOUT) else ExecResult("QUJD\n\n__IMG_END__\n", 0) }
        assertContentEquals("ABC".toByteArray(), ToolImageFetch.fetch(wire(busy).first, "s1", uuid, "toolu_1", 0, 10_000))
        calls = 0
        val broken = Exec { calls++; throw ExecUnavailable(ExecUnavailableReason.IO) }
        assertNull(ToolImageFetch.fetch(wire(broken).first, "s1", uuid, "toolu_1", 0, 10_000))
        assertEquals(1, calls)
        val cut = Exec { ExecResult("QUJD", 0) }
        assertNull(ToolImageFetch.fetch(wire(cut).first, "s1", uuid, "toolu_1", 0, 10_000))
        assertSame(ToolImageFetch.NOT_IN_TRANSCRIPT, ToolImageFetch.fetch(wire(cut).first, "s1", uuid, "to olu", 0, 10_000))
        val large = Exec { ExecResult("__IMG_LARGE__\n\n__IMG_END__\n", 0) }
        assertSame(SessionOrchestrator.DOWNLOAD_TOO_LARGE, ToolImageFetch.fetch(wire(large).first, "s1", uuid, "toolu_1", 0, 10_000))
    }

    /** Downloads are not counted among the two, but they keep off the reserve, and one without a permit looks again. */
    @Test fun aDownloadKeepsOffTheReserve() = bounded {
        val kept = ArrayList<Boolean>()
        val (registry, tabs) = wire(Exec { ExecResult("", 0) })
        registry.execChannels = object : ExecChannels {
            override suspend fun <T> use(serverId: String, kind: ExecKind, acquireTimeoutMs: Long, block: suspend (com.jcraft.jsch.Channel) -> T): T {
                kept += kotlinx.coroutines.currentCoroutineContext()[KeepsReserve.Key] != null
                throw ExecUnavailable(if (kept.size < 2) ExecUnavailableReason.GATE_TIMEOUT else ExecUnavailableReason.IO)
            }
            override suspend fun <T> withPermit(serverId: String, kind: ExecKind, acquireTimeoutMs: Long, block: suspend (Session) -> T): T = error("not used")
        }
        assertNull(RemoteOpsService(this, registry, tabs).downloadFile("t1", "/work/a.png", timeoutMs = 10_000))
        assertEquals(listOf(true, true), kept)
    }

    private fun hanging(open: CompletableDeferred<Unit>, hung: Set<String>, asked: MutableList<String>) = object : RemoteExec {
        override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
            asked += serverId; if (serverId in hung) open.await(); return ExecResult("QUJD\n\n__IMG_END__\n", 0)
        }
    }

    @Test fun aCancelledReadGivesItsPlaceBack() = bounded {
        val (a, b, c) = listOf(server(), server(), server()); val asked = Collections.synchronizedList(ArrayList<String>())
        val registry = wire(hanging(CompletableDeferred(), setOf(a, b), asked)).first
        val stuck = listOf(a, b).map { async(Dispatchers.Default) { ToolImageFetch.fetch(registry, it, uuid, "toolu_1", 0, 60_000) } }
        until("both hung") { asked.size == 2 }
        val waits = Collections.synchronizedList(ArrayList<Boolean>())
        val given = async(Dispatchers.Default) { ToolImageFetch.fetch(registry, c, uuid, "toolu_1", 0, 5_000) { waits += it } }
        until("it waits") { waits.toList() == listOf(true) }
        given.cancelAndJoin(); assertEquals(listOf(true, false), waits.toList())
        stuck.forEach { it.cancelAndJoin() }
        // both places are free again, for every one of the three servers
        for (s in listOf(c, server(), server())) assertContentEquals("ABC".toByteArray(), withTimeoutOrNull(3_000) { ToolImageFetch.fetch(registry, s, uuid, "toolu_1", 0, 2_000) })
    }

    /** A key sent on any other way comes back without the end marker: it would read as "may have been sent". */
    @Test fun aDialogAnswerGoesOnStdin() = bounded {
        val got = Collections.synchronizedList(ArrayList<Pair<String, String?>>())
        val exec = object : RemoteExec {
            override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
                got += cmd to stdin?.decodeToString(); return ExecResult("CR_REPLY SENDING\nCR_REPLY STALE\n\n__CR_END__0\n", 0)
            }
        }
        val (registry, tabs) = wire(exec); val scope = CoroutineScope(Dispatchers.Default)
        val status = StatusService(scope, registry, tabs, { true }, {}, {})
        val notes = NotificationService(scope = scope, registry = registry, tabManager = tabs, isBackground = { true }, updateActivity = { _, _ -> },
            lastAssistantEntry = { null }, entriesOf = { emptyList() }, streamOrNull = { null }, onNeedsInput = { _, _, _, _, _, _ -> }, activityOf = { null }, promptTokens = status.promptTokens)
        val control = ClaudeControlService(scope, registry, tabs, status, notes, TerminalIOService(registry)) { _, _ -> }
        for (key in listOf("y", "n")) {
            got.clear()
            assertEquals(RefuseReason.PROMPT_CHANGED, control.sendCheckedReply("t1", ServerExpectation.Dialog("perm", 1), key, approve = true))
            val want = StdinScript.stdin(ReplyGuard.serverCommand("claude-server-old", ServerExpectation.Dialog("perm", 1), key, approve = true)).decodeToString()
            assertEquals(listOf(StdinScript.EXEC to want), got.toList())
        }
        scope.launch { }.join()
    }

    /** A server that never answers holds an answer (a notification, the watch) 8 s and not longer. */
    @Test fun aReplyGivesUpOnASilentServer() = bounded {
        val waited = Collections.synchronizedList(ArrayList<Long>())
        val exec = object : RemoteExec {
            override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
                waited += totalMs; throw ExecUnavailable(ExecUnavailableReason.TIMEOUT)
            }
        }
        val (registry, tabs) = wire(exec); val scope = CoroutineScope(Dispatchers.Default)
        val status = StatusService(scope, registry, tabs, { true }, {}, {})
        val notes = NotificationService(scope = scope, registry = registry, tabManager = tabs, isBackground = { true }, updateActivity = { _, _ -> },
            lastAssistantEntry = { null }, entriesOf = { emptyList() }, streamOrNull = { null }, onNeedsInput = { _, _, _, _, _, _ -> }, activityOf = { null }, promptTokens = status.promptTokens)
        val control = ClaudeControlService(scope, registry, tabs, status, notes, TerminalIOService(registry)) { _, _ -> }
        assertEquals(RefuseReason.MAYBE_SENT, control.sendCheckedReply("t1", ServerExpectation.Idle, "ahoj"))
        assertEquals(RefuseReason.MAYBE_SENT, control.sendCheckedReply("t1", ServerExpectation.Dialog("perm", 1), "y", approve = true))
        assertEquals(listOf(8_000L, 8_000L), waited.toList())
        scope.launch { }.join()
    }
}
