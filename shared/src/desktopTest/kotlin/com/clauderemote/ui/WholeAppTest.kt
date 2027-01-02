package com.clauderemote.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsProperties
import com.clauderemote.connection.PinnedHostKey
import com.clauderemote.connection.SshSessionHelper
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.Pace
import com.clauderemote.session.service.RemoteExec
import com.clauderemote.session.service.crp.FakeAttemptStore
import com.clauderemote.session.service.crp.layer.CrpNet
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crp.pair.ComparedWith
import com.clauderemote.session.service.crp.pair.DeviceKeyState
import com.clauderemote.session.service.crp.pair.MemoryKeys
import com.clauderemote.session.service.crp.pair.PairTexts
import com.clauderemote.session.service.crp.pair.PairingRecord
import com.clauderemote.storage.AccountColorStorage
import com.clauderemote.storage.AppSettings
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.FolderPolicyStorage
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import com.clauderemote.testsupport.cancelAndWait
import com.clauderemote.testsupport.safeDeleteTree
import com.clauderemote.ui.components.DesktopWindowing
import com.clauderemote.ui.theme.CRTerminalView
import com.clauderemote.util.FileLogger
import com.clauderemote.voice.assistant.FakeVoiceLink
import com.clauderemote.voice.assistant.VoiceAssistant
import com.clauderemote.voice.assistant.VoiceQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The whole [App], from screen to screen: each one is drawn, however the user came to it. */
class WholeAppTest {
    private val savedLog = FileLogger.platformLog
    private val root = Files.createTempDirectory("whole-app").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tabs = TabManager()
    private val server = SshServer(id = "srv-1", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private val servers = ServerStorage(FakeKeyValueStore()).also { it.addServer(server) }
    private val opened = MutableStateFlow<String?>(null)
    private val link = FakeVoiceLink()
    private val voice = VoiceAssistant(scope, link, VoiceQueue(root.resolve("q")))
    private val fromOutside = MutableStateFlow<com.clauderemote.session.QuickTarget?>(null)
    private var orchestrator: SessionOrchestrator? = null

    @BeforeTest fun setUp() { CommFlags.resetForTest(); FileLogger.platformLog = { _, _, _, _ -> } }

    @AfterTest fun tearDown() {
        orchestrator?.shutdownForTest(); cancelAndWait(scope)
        FileLogger.platformLog = savedLog
        SshSessionHelper.execChannelsProvider = null
        SshSessionHelper.liveSessionProvider = null
        SshSessionHelper.fallbackRunner = null
        CommFlags.resetForTest()
        safeDeleteTree(root)
    }

    private fun app(w: Int, h: Int, view: CRTerminalView, before: (SessionOrchestrator) -> Unit = {}, act: suspend SceneRig.() -> Unit) {
        val o = SessionOrchestrator(servers, tabs, SessionStorage(FakeKeyValueStore())).also { orchestrator = it }
        before(o)
        o.connectionRegistry.remoteExec = object : RemoteExec {
            override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace) = ExecResult("", 0)
        }
        listOf("a", "b", "jarvis").forEach {
            tabs.addTab(ClaudeSession(id = it, server = server, folder = "/w/$it", mode = ClaudeMode.YOLO, model = ClaudeModel.DEFAULT,
                connectionType = ConnectionType.SSH, tmuxSessionName = "claude-server-$it", status = SessionStatus.ACTIVE))
        }
        val settings = AppSettings(FakeKeyValueStore()).also { it.saveAppearance(it.loadAppearance().copy(terminalView = view)) }
        SceneRig.run(w, h, content = {
            App(
                servers, settings, tabs, o, FolderPolicyStorage(FakeKeyValueStore()), AccountColorStorage(FakeKeyValueStore()),
                appVersion = "999.0.0", terminalContent = { Box(it) }, openSessionRequests = opened, voice = voice, quickAccessRequests = fromOutside,
            )
        }, act)
    }

    /** Every one of [labels] is on the screen with a size, not only in the tree. */
    private fun SceneRig.drawn(where: String, vararg labels: String) = labels.forEach { l ->
        val at = find(l).map { it.boundsInRoot }
        assertTrue(at.any { it.width > 0 && it.height > 0 }, "$where: '$l' has no size: $at")
    }

    /** A press where the control is: whatever lies over it takes it. */
    private suspend fun SceneRig.tap(label: String) {
        val at = (find(label).firstOrNull { n -> n.config.getOrElseNullable(SemanticsProperties.ContentDescription) { null }.orEmpty().any { it == label } } ?: find(label).first()).boundsInRoot.center
        pointer(PointerEventType.Move, at); pointer(PointerEventType.Press, at); frames(1); pointer(PointerEventType.Release, at)
        frames(20)
    }

    /** On the wiki screen only the answer that led there waits behind the document. */
    @Test fun aQuestionAskedOverTheWikiScreenShowsItsPanel() = app(500, 1100, CRTerminalView.Transcript) {
        link.wiki = true; link.wikiRead = true
        link.pages["a"] = FakeVoiceLink.FakePage("Smlouvy", "Tři měsíce.", "https://wiki.example.com/doc/a")
        link.docs = listOf(FakeVoiceLink.FakeDoc("Smlouvy", "https://wiki.example.com/doc/a"))
        voice.write(question = true)
        voice.ask("kolik")
        awaitShown("1. Smlouvy")
        click("1. Smlouvy")
        awaitShown("Tři měsíce.")
        assertFalse(shows("Dokumenty"), "the answer lies over its own document")
        // the widget's "Napsat"; Ctrl+Shift+I arrives as the same request (Main.kt's key dispatcher, from anywhere in the window)
        fromOutside.value = com.clauderemote.session.QuickTarget.WRITE
        awaitShown("Napsat")
        voice.dismiss(); frames(20)
        voice.write(question = true)
        link.docs = listOf(FakeVoiceLink.FakeDoc("Faktury", "https://wiki.example.com/doc/f"))
        voice.ask("druhá")
        awaitShown("1. Faktury")
        link.refuse = "off"
        voice.write(question = true)
        voice.ask("třetí")
        awaitShown("Nejde to.")
        assertTrue(shows("Tři měsíce.") || shows("Smlouvy"), "the wiki screen stayed")
    }

    private fun walk(w: Int, h: Int) = app(w, h, CRTerminalView.Transcript) {
        drawn("start", "Claude Remote", "Settings", "New session", "Úkoly a poznámky", "Diktovat. Podržením")
        tap("Settings")
        assertFalse(shows("New session"), "the settings opened under the button")
        drawn("settings", "Settings", "Back")
        opened.value = "a"; frames(20)
        drawn("chat", "Menu", "Diktovat. Podržením")
        voice.submitText("koupit mléko"); awaitShown("Další")
        drawn("chat under the card", "Menu", "Další")
        voice.dismiss(); frames(20)
        tap("Menu")
        drawn("back in the launcher", "Claude Remote", "Settings", "New session", "Diktovat. Podržením")
        voice.submitText("koupit chleba"); awaitShown("Další")
        drawn("launcher under the card", "Claude Remote", "Další")
        voice.dismiss(); frames(20)
        tap("Úkoly a poznámky")
        assertFalse(shows("New session"), "the tasks opened")
    }

    @Test fun theButtonStandsOverATerminalThatLetsItAndTheBarHasTheMicrophoneOverOneThatDoesNot() = app(1400, 900, CRTerminalView.Raw) {
        opened.value = "a"; frames(20)
        drawn("terminal", "Menu", "Diktovat. Podržením")
        assertEquals(1, find("Diktovat").size, "the button alone")
        DesktopWindowing.inWindowSurfaces = false
        opened.value = "b"; frames(20)
        assertFalse(shows("Diktovat. Podržením"), "it would be under the terminal")
        drawn("bar", "Menu", "Diktovat")
        DesktopWindowing.inWindowSurfaces = true
    }

    /** From both ways in to the screen, and what a save and a delete of the server do to its pairing. */
    @Test fun directConnectionsAreReachedAndADeletedServerIsForgotten() {
        val keys = MemoryKeys().also { it.create() }
        CrpProcessState.resetForTest()
        servers.hostKeys.accept(server.id, server.name, "127.0.0.1:1", PinnedHostKey("ssh-ed25519", "AAAAC3NzaC1lZDI1NTE5AAAAIAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"))
        val ssh = servers.hostKeys.saved(server.id)!!.fingerprint
        val net = CrpNet(servers.prefs, "install-1", keys) { servers.hostKeys.saved(it)?.fingerprint }
        fun paired() = net.records.paired(server.id, keys.state) != null
        net.records.save(PairingRecord(server.id, ssh, "c5".repeat(32), "10.0.0.5:8443", net.records.dev(server.id), (keys.state as DeviceKeyState.Ready).pin, true, ComparedWith.CONSOLE, 1), net.records.changes(server.id))
        assertTrue(paired())
        fun changes() = CrpProcessState.path(server.id, true).changes.value
        app(700, 3000, CRTerminalView.Transcript, before = { it.attachCrp(FakeAttemptStore(), "install-1", { 0L }, "1", net) }) {
            suspend fun until(what: String, cond: () -> Boolean) { repeat(1000) { if (cond()) return; frames(1) }; error("never: $what") }
            click("Edit"); click("Direct connection")
            awaitShown("ssh-ed25519 $ssh"); drawn("direct connection", "Direct connection · box", "1. CHECK THE SERVER", "4. PAIRED DEVICES")
            click("Back")
            drawn("back", "New session")
            click("Settings"); click("Direct connection")
            awaitShown("ssh-ed25519 $ssh")
            tap("Back"); until("the settings again") { !shows("1. CHECK THE SERVER") && shows("Settings") }
            tap("Back"); awaitShown("Edit")
            click("Edit")
            val before = changes()
            click("Save")
            until("the connection is told of the saved server") { changes() > before }
            assertTrue(paired())
            click("Delete"); awaitShown(PairTexts.DELETE_NOTE)
            click("Delete", -1)
            until("the pairing is forgotten") { !paired() }
        }
    }

    @Test fun everyScreenIsDrawnUnderTheVoiceButtonInANarrowWindow() = walk(500, 1100)

    @Test fun everyScreenIsDrawnUnderTheVoiceButtonInAWideWindow() = walk(1400, 900)

    /** Nothing of direct connections is seen until they are enabled for a server. */
    @Test fun withoutTheFlagAndAPairingNothingLeadsToDirectConnections() {
        CrpProcessState.resetForTest()
        val net = CrpNet(servers.prefs, "install-1", MemoryKeys()) { servers.hostKeys.saved(it)?.fingerprint }
        app(700, 3000, CRTerminalView.Transcript, before = { it.attachCrp(FakeAttemptStore(), "install-1", { 0L }, "1", net) }) {
            click("Settings"); awaitShown("Check status"); assertFalse(shows("Direct connection"))
            tap("Back"); awaitShown("Edit"); click("Edit"); awaitShown("Save"); assertFalse(shows("Direct connection"))
            CommFlags.set(CommFlags.raw().copy(crdServers = setOf(server.id))); CommFlags.applyServerOn(server.id, setOf(CommFlags.CRD_NET))
            awaitShown("Direct connection")
        }
    }
}
