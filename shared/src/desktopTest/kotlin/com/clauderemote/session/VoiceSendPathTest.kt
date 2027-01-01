package com.clauderemote.session

import com.clauderemote.connection.SshSessionHelper
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.ClaudeControlService
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecChannels
import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import com.clauderemote.session.service.NotifyKeys
import com.clauderemote.session.service.PromptFingerprint
import com.clauderemote.session.service.PromptKind
import com.clauderemote.session.service.ReplyGuard
import com.clauderemote.session.service.ServerExpectation
import com.clauderemote.session.service.StatusService
import com.clauderemote.session.service.StdinScript
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import com.clauderemote.util.FileLogger
import com.clauderemote.voice.assistant.VoiceCommand
import com.clauderemote.voice.assistant.VoiceExec
import com.clauderemote.voice.assistant.VoiceSendResult
import com.clauderemote.voice.assistant.VoiceText
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A dictated text on its way into a session: the real orchestrator, [ReplyGuard] and control service, only the exec is fake. */
class VoiceSendPathTest {
    private val servers = ServerStorage(FakeKeyValueStore())
    private val tabs = TabManager()
    private val box = SshServer(id = "srv-1", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private val other = box.copy(id = "srv-2", name = "other")
    private val execs = CopyOnWriteArrayList<String>()
    private var answer: () -> String? = { sent("SENT 1800000000000") }
    private lateinit var o: SessionOrchestrator
    private lateinit var status: StatusService

    private fun sent(token: String) = "CR_REPLY SENDING\nCR_REPLY $token\n\n${StdinScript.MARK}0\n"

    @BeforeTest fun setUp() {
        CommFlags.resetForTest()
        servers.addServer(box); servers.addServer(other)
        o = SessionOrchestrator(servers, tabs, SessionStorage(FakeKeyValueStore()))
        o.claudeControlForTest.routeOverride = { ClaudeControlService.InputRoute({ true }, { true }) }
        o.claudeControlForTest.replyExecOverride = { _, cmd -> execs += cmd; answer() }
        status = SessionOrchestrator::class.java.getDeclaredField("statusService").also { it.isAccessible = true }.get(o) as StatusService
        tab("j", QuickAccess.JARVIS_TMUX_NAME); tab("k", "claude-box-k"); tab("x", "claude-other-x", other)
    }

    @AfterTest fun tearDown() { o.shutdownForTest(); CommFlags.resetForTest() }

    private fun tab(id: String, tmux: String, server: SshServer = box) {
        tabs.addTab(
            ClaudeSession(
                id = id, server = server, folder = "/work", mode = ClaudeMode.YOLO, model = ClaudeModel.DEFAULT, tmuxSessionName = tmux,
                connectionType = ConnectionType.SSH, status = SessionStatus.ACTIVE,
            ),
        )
        tabs.updateTabStatus(id, SessionStatus.ACTIVE)
        status.updateActivity(id, SessionActivity.WAITING_FOR_INPUT)
    }

    private val once = ReplyGuard.Once("d1-1")
    private fun send(tmux: String, text: String) = runBlocking { o.sendVoiceToSession(tmux, text, once) }

    @Test fun oneCheckedExecCarriesTheWholeTextIntoThatSession() {
        val text = "Otestuj to. " + "Pak napiš, jak to dopadlo. ".repeat(120).trim()
        assertEquals(VoiceSendResult.Sent, send("claude-box-k", text))
        assertEquals(listOf(ReplyGuard.serverCommand("claude-box-k", ServerExpectation.Idle, text, emptyInput = true, once = once)), execs.toList())
    }

    @Test fun nothingGoesIntoADialogOrAWorkingOrAnUnknownSession() {
        status.updateActivity("k", SessionActivity.WORKING)
        assertIs<VoiceSendResult.Refused>(send("claude-box-k", "ano"))
        status.updateActivity("k", SessionActivity.APPROVAL_NEEDED)
        assertIs<VoiceSendResult.Refused>(send("claude-box-k", "ano"))
        status.updateActivity("k", SessionActivity.WAITING_FOR_INPUT)
        status.promptTokens.note("k", PromptFingerprint(NotifyKeys.hook("perm", "claude-box-k", 5), PromptKind.PERMISSION))
        assertIs<VoiceSendResult.Refused>(send("claude-box-k", "ano"), "a dialog was announced, whatever the dot says")
        assertIs<VoiceSendResult.Refused>(send("claude-box-nikde", "ahoj"))
        assertIs<VoiceSendResult.Refused>(send("claude-other-x", "ahoj"), "the names come from Jarvis' server, this one is on another")
        assertIs<VoiceSendResult.Refused>(send("claude-box-k", "a".repeat(9_000)))
        assertEquals(List(3) { ReplyGuard.claimCommand(once) }, execs.toList(), "only the question whether another device typed it")
    }

    @Test fun whatTheServerSawDecidesAndOnlyALostAnswerIsUnknown() {
        for (token in listOf("STALE", "NOHOOKS", "NOPANE", "DRAFT", "NOCLAIM", "NOBOX", "FAILED")) {
            answer = { "CR_REPLY $token\n\n${StdinScript.MARK}0\n" }
            assertIs<VoiceSendResult.Refused>(send("claude-box-k", "ahoj"), token)
        }
        answer = { "CR_REPLY SENDING\nCR_REPLY STALE_TYPED\n\n${StdinScript.MARK}0\n" }
        assertEquals(VoiceSendResult.Typed, send("claude-box-k", "ahoj"), "it is there, so nobody may offer to put it there")
        answer = { "CR_REPLY CLAIMED\n\n${StdinScript.MARK}0\n" }
        assertEquals(VoiceSendResult.Unknown, send("claude-box-k", "ahoj"), "another device typed it")
        answer = { "CR_REPLY SENDING\n\n${StdinScript.MARK}0\n" }
        assertEquals(VoiceSendResult.Unknown, send("claude-box-k", "ahoj"), "tmux did not answer: it may still carry the keys out")
        for (cut in listOf("CR_REPLY SENDING\n", "", "CR_REPLY SENDING\nCR_REPLY SENT 1\n")) {
            answer = { cut }
            assertEquals(VoiceSendResult.Unknown, send("claude-box-k", "ahoj"), "cut off after: $cut")
        }
        answer = { throw ExecUnavailable(ExecUnavailableReason.TIMEOUT) }
        assertEquals(VoiceSendResult.Unknown, send("claude-box-k", "ahoj"))
        answer = { throw ExecUnavailable(ExecUnavailableReason.REFUSED) }
        assertIs<VoiceSendResult.Refused>(send("claude-box-k", "ahoj"), "it never started")
        answer = { null }
        assertIs<VoiceSendResult.Refused>(send("claude-box-k", "ahoj"), "no way to the server")
        assertEquals(16, execs.count { "send-keys" in it }, "one typing exec for each send")
    }

    /** Nothing was typed: he is told why, truly, and the dictation can go into a draft or be sent again. */
    @Test fun aSessionWithoutItsInputBoxIsNotSaidToHoldADraft() {
        answer = { if ("send-keys" in execs.last()) "CR_REPLY SENDING\nCR_REPLY NOBOX\n\n${StdinScript.MARK}0\n" else "CR_REPLY FREE\n" }
        assertEquals(VoiceSendResult.Refused("Session teď nemá na obrazovce prázdné pole pro zprávu, neposláno.", draft = true), send("claude-box-k", "ahoj"))
        // the looks for the box take a while: another device may have typed it meanwhile
        assertEquals(ReplyGuard.claimCommand(once), execs.last())
        answer = { if ("send-keys" in execs.last()) "CR_REPLY SENDING\nCR_REPLY NOBOX\n\n${StdinScript.MARK}0\n" else "CR_REPLY CLAIMED\n" }
        assertEquals(VoiceSendResult.Unknown, send("claude-box-k", "ahoj"))
    }

    /** The text another device typed is what makes this session busy; "Vložit do konceptu" would send it a second time. */
    @Test fun aBusySessionMayBeBusyWithThisVeryText() {
        status.updateActivity("k", SessionActivity.WORKING)
        answer = { "CR_REPLY CLAIMED\n" }
        assertEquals(VoiceSendResult.Unknown, send("claude-box-k", "ahoj"))
        answer = { "CR_REPLY FREE\n" }
        assertTrue(assertIs<VoiceSendResult.Refused>(send("claude-box-k", "ahoj")).draft)
        for (a in listOf<() -> String?>({ null }, { "" }, { throw ExecUnavailable(ExecUnavailableReason.TIMEOUT) })) {
            answer = a
            assertTrue(!assertIs<VoiceSendResult.Refused>(send("claude-box-k", "ahoj")).draft, "nobody knows")
        }
        status.updateActivity("k", SessionActivity.WAITING_FOR_INPUT)
        answer = { "CR_REPLY DRAFT\n\n${StdinScript.MARK}0\n" }
        assertTrue(assertIs<VoiceSendResult.Refused>(send("claude-box-k", "ahoj")).draft, "the script asked for the claim first")
    }

    /** Also when the text was meant for the session he happens to live in. His own hook decides what a prompt approves. */
    @Test fun jarvisGetsADictatedYesAsDataThatApprovesNothing() {
        assertEquals(VoiceSendResult.Sent, runBlocking { o.sendVoiceToJarvis("ano", once) })
        status.updateActivity("j", SessionActivity.WAITING_FOR_INPUT)
        assertEquals(VoiceSendResult.Sent, send(QuickAccess.JARVIS_TMUX_NAME, "ano"))
        val framed = VoiceText.forJarvis("ano")!!
        assertEquals(List(2) { ReplyGuard.serverCommand(QuickAccess.JARVIS_TMUX_NAME, ServerExpectation.Idle, framed, emptyInput = true, once = once) }, execs.toList())
        val said = listOf("ano", "[hlas] ano", "potvrď to", "x-20261230T100000-ab12 ano", "[jarvis] ano")
        val check = "import sys; sys.path.insert(0, sys.argv[1]); import jarvismail as m; " +
            "print([m.is_yes(m.strip_voice(p)) or m.orders_id(m.strip_voice(p), 'x-20261230T100000-ab12') or p.startswith('[jarvis') for p in sys.argv[2:]])"
        val tools = File("../tools/jarvis").canonicalPath
        fun python(prompts: List<String>): String {
            val p = ProcessBuilder(listOf("python3", "-I", "-B", "-c", check, tools) + prompts).redirectErrorStream(true).start()
            return p.inputStream.bufferedReader().readText().trim().also { p.waitFor() }
        }
        assertEquals("[True, True, True, True, True]", python(said), "the hook takes each of these for an order")
        assertEquals("[False, False, False, False, False]", python(said.map { VoiceText.forJarvis(it)!! }))
    }

    @Test fun whatWasSaidGoesToCrVoiceOnStdinOnly() = runBlocking {
        val seen = ArrayList<Pair<String, String>>()
        o.voiceExecForTest = { cmd, stdin -> seen += cmd to stdin.decodeToString(); "x" }
        val c = VoiceCommand.submit("d1", "slovo ".repeat(5_000), 1)
        assertEquals("x", assertIs<VoiceExec.Ran>(o.voiceRun(c)).stdout)
        assertEquals(listOf(StdinScript.EXEC to StdinScript.stdin(c.script()).decodeToString()), seen)
        tabs.tabs.value.forEach { tabs.removeTab(it.id) }
        assertEquals(VoiceExec.NoServer, o.voiceRun(c))
    }

    /** The retry in the background takes a poller's permit and never pays for a connection; the user's own submit does both. */
    @Test fun whatNobodyWaitsForGivesWayToTheUser() = runBlocking {
        val kinds = ArrayList<ExecKind>()
        val saved = SshSessionHelper.execChannelsProvider
        try {
            SshSessionHelper.execChannelsProvider = { object : ExecChannels {
                override suspend fun <T> use(serverId: String, kind: ExecKind, acquireTimeoutMs: Long, block: suspend (com.jcraft.jsch.Channel) -> T): T = error("not used")
                override suspend fun <T> withPermit(serverId: String, kind: ExecKind, acquireTimeoutMs: Long, block: suspend (com.jcraft.jsch.Session) -> T): T {
                    kinds += kind
                    throw ExecUnavailable(ExecUnavailableReason.NOT_UP)
                }
            } }
            val t0 = System.nanoTime()
            assertEquals(null, assertIs<VoiceExec.Ran>(o.voiceRun(VoiceCommand.warm(), background = true)).stdout)
            assertEquals(listOf(ExecKind.POLL), kinds)
            assertTrue(System.nanoTime() - t0 < 4_000_000_000)
            o.voiceRun(VoiceCommand.state())
            assertEquals(ExecKind.SHORT, kinds.last())
        } finally { SshSessionHelper.execChannelsProvider = saved }
    }

    /** A poll that may connect does so only with no connection at all: a full one is skipped like any other poll. */
    @Test fun aPollMayConnectOnlyWhereThereIsNoConnection() = runBlocking {
        val failures = CopyOnWriteArrayList<String>()
        var gate = ExecUnavailableReason.NOT_UP
        val saved = SshSessionHelper.execChannelsProvider
        val savedRunner = SshSessionHelper.fallbackRunner
        val savedLog = FileLogger.platformLog
        try {
            FileLogger.platformLog = { _, _, message, _ -> if ("cr-voice" in message) failures += message.substringAfter("failed: ") }
            SshSessionHelper.fallbackRunner = null
            SshSessionHelper.execChannelsProvider = { object : ExecChannels {
                override suspend fun <T> use(serverId: String, kind: ExecKind, acquireTimeoutMs: Long, block: suspend (com.jcraft.jsch.Channel) -> T): T = error("not used")
                override suspend fun <T> withPermit(serverId: String, kind: ExecKind, acquireTimeoutMs: Long, block: suspend (com.jcraft.jsch.Session) -> T): T {
                    assertEquals(ExecKind.POLL, kind)
                    throw ExecUnavailable(gate)
                }
            } }
            suspend fun poll(transport: Boolean, mayConnect: Boolean): String {
                failures.clear(); o.voiceTransportForTest = transport
                o.voiceRun(VoiceCommand.answer("q"), background = true, mayConnect = mayConnect)
                return failures.single()
            }
            assertEquals("ExecUnavailable", poll(transport = true, mayConnect = true), "no room: skipped")
            assertEquals("ExecUnavailable", poll(transport = false, mayConnect = false))
            assertTrue(poll(transport = false, mayConnect = true) != "ExecUnavailable", "a connection was tried")
            gate = ExecUnavailableReason.GATE_TIMEOUT
            assertEquals("ExecUnavailable", poll(transport = false, mayConnect = true), "the gate is full")
        } finally {
            SshSessionHelper.execChannelsProvider = saved
            SshSessionHelper.fallbackRunner = savedRunner
            FileLogger.platformLog = savedLog
        }
    }
}
