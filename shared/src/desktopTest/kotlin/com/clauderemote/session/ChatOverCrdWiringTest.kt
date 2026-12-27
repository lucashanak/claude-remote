package com.clauderemote.session

import com.clauderemote.connection.SshManager
import com.clauderemote.connection.SshSessionHelper
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.Pace
import com.clauderemote.session.service.PromptFingerprint
import com.clauderemote.session.service.PromptKind
import com.clauderemote.session.service.RefuseReason
import com.clauderemote.session.service.RemoteExec
import com.clauderemote.session.service.SessionSwitchRequest
import com.clauderemote.session.service.crp.input.CrpInput
import com.clauderemote.session.service.crp.input.InOutcome
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Batch B6: what the orchestrator and the UI wire around the chat's way through crd (R8, R9). */
class ChatOverCrdWiringTest {
    private val savedLog = FileLogger.platformLog
    private val tabs = TabManager()
    private val server = SshServer(id = "srv-1", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private var orchestrator: SessionOrchestrator? = null
    @Volatile private var listing = ""

    @BeforeTest fun setUp() { CommFlags.resetForTest(); FileLogger.platformLog = { _, _, _, _ -> } }

    @AfterTest fun tearDown() {
        orchestrator?.shutdownForTest()
        FileLogger.platformLog = savedLog
        SshSessionHelper.execChannelsProvider = null
        SshSessionHelper.liveSessionProvider = null
        SshSessionHelper.fallbackRunner = null
        CommFlags.resetForTest()
    }

    private fun orchestrator(): SessionOrchestrator {
        val storage = ServerStorage(FakeKeyValueStore()).also { it.addServer(server) }
        val o = SessionOrchestrator(storage, tabs, SessionStorage(FakeKeyValueStore())).also { orchestrator = it }
        o.connectionRegistry.remoteExec = object : RemoteExec {
            override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace) =
                ExecResult(if ("__END_" in cmd) listing else "", 0)
        }
        return o
    }

    private fun tab(id: String, status: SessionStatus) = ClaudeSession(
        id = id, server = server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
        tmuxSessionName = "claude-box-$id", connectionType = ConnectionType.SSH, status = status,
        claudeSessionId = "0f6c2a4e-1b2c-4d5e-8f90-123456789abc",
    ).also { tabs.addTab(it); tabs.updateTabStatus(id, status) }

    private fun eventually(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(20) }
        assertTrue(cond(), what)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(o: Any, name: String): T = o.javaClass.getDeclaredField(name).also { it.isAccessible = true }.get(o) as T

    @Test fun aDownTabIsReachableAfterItWasActiveAndNeverOnItsFirstStart() {
        val o = orchestrator()
        val first = tab("t1", SessionStatus.CONNECTING)
        Thread.sleep(200)
        assertFalse(o.reachableWhileDown(first), "a first start: nothing is known of it")
        tabs.updateTabStatus("t1", SessionStatus.ACTIVE)
        eventually("ACTIVE once is remembered") { o.reachableWhileDown(first) }
        tabs.updateTabStatus("t1", SessionStatus.DISCONNECTED)
        assertTrue(o.reachableWhileDown(tabs.getTab("t1")!!))
    }

    @Test fun theLastReconcileRoundConfirmsATabAndAnUnknownListingConfirmsNothing() {
        val o = orchestrator()
        val t = tab("t1", SessionStatus.DISCONNECTED)
        fun round() = runBlocking { o.connectionRegistry.reconciler!!.checkClosed("t1", 0) }
        o.connectionRegistry.reconciler!!.register("t1")
        listing = "claude-box-other\n__END_tmux__ rc=0\n"; round()
        assertFalse(o.reachableWhileDown(t), "not listed")
        listing = "claude-box-other\nclaude-box-t1\n__END_tmux__ rc=0\n"; round()
        assertTrue(o.reachableWhileDown(t), "listed")
        listing = "claude-box-t1\n__END_tmux__ rc=124\n"; round()
        assertFalse(o.reachableWhileDown(t), "the last round knows nothing")
    }

    @Test fun aCloseARestartAndAnAccountSwitchKeepADownTabOut() {
        val o = orchestrator()
        val t = tab("t1", SessionStatus.ACTIVE)
        eventually("known") { o.reachableWhileDown(t) }
        assertTrue(o.pendingCloses.close(t))
        assertFalse(o.reachableWhileDown(t), "its close waits out the undo window")
        assertNotNull(o.pendingCloses.undo("t1"))
        assertTrue(o.reachableWhileDown(t))

        var during: Boolean? = null
        o.jarvisSwitchExecOverride = { during = o.reachableWhileDown(t); null }
        runBlocking { o.switchJarvisAccountNow("t1", "main") }
        assertEquals(false, during, "claude is being replaced")
        assertTrue(o.reachableWhileDown(t), "and afterwards it is back")

        during = null
        o.sessionSwitchExecOverride = { during = o.reachableWhileDown(t); null }
        val req = SessionSwitchRequest("sw-20261207T071000-3f9a", 1L, 2L, t.tmuxSessionName, t.claudeSessionId, "default", "work", "limit", null)
        runBlocking { o.switchSessionAccountNow(o.sessionSwitchTabs().single(), req) }
        assertEquals(false, during, "Jarvis moves it to another account")
        assertTrue(o.reachableWhileDown(t))

        during = null
        val transport = com.jcraft.jsch.FakeSession(channels = { during = o.reachableWhileDown(t); error("no channel") })
        val ssh = SshManager(ServerStorage(FakeKeyValueStore()))
        SshManager::class.java.getDeclaredField("session").also { it.isAccessible = true }.set(ssh, transport)
        o.connectionRegistry.putSsh("t1", ssh)
        runBlocking { o.restartClaude("t1") }
        assertEquals(false, during, "claude is being restarted")
        assertTrue(o.reachableWhileDown(t))
        o.connectionRegistry.removeSsh("t1")

        val closing = field<MutableSet<String>>(o, "closingIds")
        closing += "t1"
        assertFalse(o.reachableWhileDown(t), "it is being closed right now")
        closing -= "t1"
        assertTrue(o.reachableWhileDown(t))

        val pending = field<java.util.concurrent.ConcurrentHashMap<String, Any>>(o, "pendingAccountSwitches")
        val cls = Class.forName("com.clauderemote.session.SessionOrchestrator\$PendingAccountSwitch")
        val ctor = cls.declaredConstructors.minByOrNull { it.parameterCount }!!.also { it.isAccessible = true }
        pending["t1"] = ctor.newInstance(*ctor.parameterTypes.map { if (it == Long::class.javaPrimitiveType) 0L else null }.toTypedArray())
        assertFalse(o.reachableWhileDown(t), "the process may still run the old account")
    }

    @Test fun theLayerIsTheChatsWayAndLimitResetIsNot() {
        val o = orchestrator()
        assertSame<Any?>(o.connectionRegistry.crp, o.claudeControlForTest.crdInput, "one layer: the switch and the strikes are shared")
        val sent = CopyOnWriteArrayList<String>()
        o.claudeControlForTest.crdInput = object : CrpInput {
            override fun ready(serverId: String) = true
            override suspend fun send(serverId: String, sid: String, blob: ByteArray, ttlMs: Long): InOutcome {
                sent += "$sid ${blob.decodeToString()}"; return InOutcome.Applied
            }
        }
        val typed = StringBuffer()
        o.claudeControlForTest.routeOverride = { com.clauderemote.session.service.ClaudeControlService.InputRoute({ typed.append(it); true }, { true }) }
        val t = tab("t1", SessionStatus.ACTIVE)
        o.sendMessage("t1", "ahoj")
        eventually("the message through crd") { sent.toList() == listOf("claude-box-t1 ahoj\r") }
        val status = field<com.clauderemote.session.service.StatusService>(o, "statusService")
        eventually("the message told applied") { status.currentActivity("t1") == SessionActivity.WORKING } // else it comes after the line below
        status.updateActivity("t1", SessionActivity.WAITING_FOR_INPUT)
        assertEquals(null, o.typeLimitReset(t, null))
        eventually("/limit-reset into the terminal") { typed.toString() == "/limit-reset\r" }
        assertEquals(1, sent.size)
    }

    /** The answer is to the prompt of the press, not to the one shown when the key's turn came. */
    @Test fun theCheckedEnterAnswersThePromptOfThePress() {
        val o = orchestrator()
        tab("t1", SessionStatus.ACTIVE)
        val sent = CopyOnWriteArrayList<String>()
        o.claudeControlForTest.routeOverride = { com.clauderemote.session.service.ClaudeControlService.InputRoute({ true }, { true }) }
        o.claudeControlForTest.replyExecOverride = { _, cmd -> sent += cmd; "CR_REPLY SENT\n\n__CR_END__0" }
        val status = field<com.clauderemote.session.service.StatusService>(o, "statusService")
        val at = System.currentTimeMillis()
        val (pressed, next) = listOf(at - 5_000, at).map {
            PromptFingerprint(com.clauderemote.session.service.NotifyKeys.hook("perm", "claude-box-t1", it), PromptKind.PERMISSION)
        }
        status.updateActivity("t1", SessionActivity.APPROVAL_NEEDED); status.promptTokens.note("t1", next)
        assertEquals(RefuseReason.PROMPT_CHANGED, runBlocking { o.claudeControlForTest.answerDialog("t1", pressed) })
        assertEquals(0, sent.size, "the dialog on the screen is another one")
        assertEquals(null, runBlocking { o.claudeControlForTest.answerDialog("t1", next) }); assertEquals(1, sent.size)
        // K-2: the script was cut off in the middle, its Enter may have gone
        o.claudeControlForTest.replyExecOverride = { _, _ -> "CR_REPLY SENT\n" }
        val last = PromptFingerprint(com.clauderemote.session.service.NotifyKeys.hook("perm", "claude-box-t1", at + 1), PromptKind.PERMISSION)
        status.updateActivity("t1", SessionActivity.APPROVAL_NEEDED); status.promptTokens.note("t1", last)
        assertEquals(RefuseReason.MAYBE_SENT, runBlocking { o.claudeControlForTest.answerDialog("t1", last) })
    }

    /** V7: a notification and the watch learn it from the event of that very prompt. */
    @Test fun anAlertOffersAYesOnlyForAnEventTheServerCanCheck() {
        val o = orchestrator()
        tab("t1", SessionStatus.ACTIVE)
        val status = field<com.clauderemote.session.service.StatusService>(o, "statusService")
        fun prompt(at: Long) = PromptFingerprint(com.clauderemote.session.service.NotifyKeys.hook("perm", "claude-box-t1", at), PromptKind.PERMISSION)
        val now = System.currentTimeMillis()
        status.promptTokens.note("t1", prompt(now), text = "WebFetch")
        assertFalse(o.offersYes("t1", prompt(now)))
        assertTrue(o.offersYes("t1", prompt(now - 9)), "nothing is known of another one")
        assertTrue(o.offersYes("t1", null))
        status.promptTokens.note("t1", prompt(now + 1), text = "Bash: ls")
        assertTrue(o.offersYes("t1", prompt(now + 1)))
    }

    /** The UI's side of R8: which buttons take the chat's way. */
    @Test fun onlyTheChatsOwnControlsAreWiredToIt() {
        val ui = File("src/commonMain/kotlin/com/clauderemote/ui")
        val screen = File(ui, "TerminalScreen.kt").readText()
        assertTrue("onClick = { countOwnSend(); onSendChatCommand(snip) }" in screen)
        assertTrue("onEsc = if (effectiveTerminalView == CRTerminalView.Transcript) onSendChatEscape else onSendEscape," in screen)
        assertTrue("onClick = { onSendChatCommand(cmd.command); draft.setInput(\"\") }" in File(ui, "TerminalPromptInput.kt").readText())
        // H1: what is picked under the chat goes the way that says so there; an empty field sends no Enter
        assertTrue("val sendKey = if (effectiveTerminalView == CRTerminalView.Transcript) onSendChatKey else onSendCommand" in screen)
        assertEquals(2, Regex("onSendCommand = sendKey,|sendKey\\(String\\(key").findAll(screen).count(), "the bar and the special keys")
        assertTrue("onClick = { moreMenu = false; onTerminalContentVisible() }" in screen && "Reset terminal" !in screen, "Redraw terminal of the menu sends nothing")
        assertFalse(Regex("[^=] onSendCommand\\(").containsMatchIn(screen.substringAfter("val sendKey =")), "nothing past the choice above")
        assertTrue("onSendCommand = onSendChatKey," in screen, "the palette")
        assertTrue("emptySendsEnter = effectiveTerminalView == CRTerminalView.Raw," in screen, "an empty field of the chat sends no Enter")
        assertTrue("val canSubmit = loginCode.isNotBlank() && !loginSending" in screen && "loginError = onSubmitLoginCode(loginCode)" in screen)
        assertFalse("loginCode = \"\"" in screen, "the code stays until the card goes")
        assertTrue("submitLoginCode(it, clean).also { why -> if (why == null) sessionOrchestrator.clearLoginFlow(it) }" in File(ui, "App.kt").readText())
        val bar = File(ui, "TerminalControlBar.kt").readText()
        assertTrue("CtrlButton(\"Esc\") { onEsc() }" in bar)
        assertTrue("CtrlButton(\"n\", emphasized = true) { if (armed) onSendEscape() }" in bar, "n answers a dialog")
        assertTrue("CtrlButton(\"y\", emphasized = true) { if (armed) onSendCommand(\"\\r\") }" in bar)
        val app = File(ui, "App.kt").readText()
        assertEquals(1, Regex("sendChatEscape\\(").findAll(app).count()); assertEquals(1, Regex("sendChatCommand\\(").findAll(app).count())
        assertEquals(1, Regex("\\.sendEscape\\(").findAll(app).count(), "the terminal view's own")
        assertEquals(2, Regex("sendChatKey\\(").findAll(app).count(), "the palette, the bars under the chat and the login cancel")
    }
}
