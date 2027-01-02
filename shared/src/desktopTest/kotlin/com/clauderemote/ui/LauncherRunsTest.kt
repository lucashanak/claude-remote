package com.clauderemote.ui

import com.clauderemote.connection.TmuxManager
import com.clauderemote.model.*
import com.clauderemote.session.RestartOutcome
import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.session.TabManager
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the Launcher starts: opening one session, connecting all, a quick connect, a restart. */
class LauncherRunsTest {
    private val app = File("src/commonMain/kotlin/com/clauderemote/ui/App.kt").readText()
    private val server = SshServer(id = "a", name = "alfa", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private fun tab(id: String, uuid: String? = null) = ClaudeSession(
        id = id, server = server, folder = "/w", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT, tmuxSessionName = "t-$id",
        connectionType = ConnectionType.SSH, status = SessionStatus.DISCONNECTED, claudeSessionId = uuid,
    )

    // ---- opening ----

    @Test fun aSecondTapWhileOpeningIsIgnored() = runBlocking {
        val o = OpeningState()
        val gate = CompletableDeferred<Unit>()
        var runs = 0; var shown = 0
        val tap: suspend () -> Unit = { o.run("web", { 0 }, { shown++ }, { error(it) }) { runs++; gate.await(); true } }
        val first = launch { tap() }
        yield()
        assertEquals("Otevírám web…", o.notice)
        tap()
        gate.complete(Unit)
        first.join()
        assertEquals(1 to 1, runs to shown)
        assertNull(o.notice)
    }

    @Test fun aUserWhoWentElsewhereIsNotPulledBack() = runBlocking {
        val nav = ScreenNav(Screen.LAUNCHER)
        val o = OpeningState()
        o.run("web", { nav.moves }, { nav.open(Screen.TERMINAL) }, { error(it) }) { nav.open(Screen.SETTINGS); true }
        assertEquals(Screen.SETTINGS, nav.current)
        o.run("web", { nav.moves }, { nav.open(Screen.TERMINAL) }, { error(it) }) { false }
        assertEquals(Screen.SETTINGS, nav.current, "nothing was opened")
        o.run("web", { nav.moves }, { nav.open(Screen.TERMINAL) }, { error(it) }) { true }
        assertEquals(Screen.TERMINAL, nav.current)
    }

    /** What an opening from [start] does to the real tabs, with [during] = what the user does before the server answers. */
    private fun opened(tabs: TabManager, nav: ScreenNav, during: () -> Unit = {}, after: () -> Unit = {}): List<String> = runBlocking {
        val told = mutableListOf<String>()
        OpeningState().open("web", "a/web", nav, { tabs.activeTabId.value }, show = { tabs.switchTab(it.id) }, left = { told += it }, onError = { error(it) }) { activate ->
            during()
            tab("new").also { tabs.addTab(it, activate()); after() }
        }
        told
    }

    /** Back from Connect leads to the terminal used before: what is typed there must not end in the new session. */
    @Test fun aNewSessionNeverTakesTheTerminalTheUserWentBackTo() {
        for (late in listOf(false, true)) {
            val nav = ScreenNav(Screen.TERMINAL).apply { open(Screen.CONNECT) }
            val tabs = TabManager().apply { addTab(tab("old")) }
            val back = { nav.back(terminalShown = true) }
            val told = if (late) opened(tabs, nav, after = back) else opened(tabs, nav, during = back)
            assertEquals(Screen.TERMINAL to "old", nav.current to tabs.activeTabId.value, "left after the tab was there: $late")
            assertEquals(listOf("old", "new"), tabs.tabs.value.map { it.id })
            assertEquals(listOf("web běží, najdeš ji v seznamu sessions"), told)
        }
    }

    @Test fun aNewSessionIsShownToTheUserWhoWaited() {
        val nav = ScreenNav(Screen.TERMINAL).apply { open(Screen.CONNECT) }
        val tabs = TabManager().apply { addTab(tab("old")) }
        assertEquals(emptyList(), opened(tabs, nav))
        assertEquals(Screen.TERMINAL to "new", nav.current to tabs.activeTabId.value)
    }

    @Test fun aSessionPickedInTheTerminalIsShownAtOnceAndNotAgain() {
        val nav = ScreenNav(Screen.TERMINAL)
        val tabs = TabManager().apply { addTab(tab("old")) }
        var atOnce: String? = null
        assertEquals(emptyList(), opened(tabs, nav, after = { atOnce = tabs.activeTabId.value; tabs.switchTab("old") }))
        assertEquals("new", atOnce)
        assertEquals("old", tabs.activeTabId.value, "the user's own switch stays")
    }

    /** What is typed in the tab the user stepped to must not end in the one that opens a second later. */
    @Test fun aTabTheUserSteppedToMeanwhileStaysTheActiveOne() {
        val nav = ScreenNav(Screen.TERMINAL)
        val tabs = TabManager().apply { addTab(tab("old")); addTab(tab("other")); switchTab("old") }
        val told = opened(tabs, nav, during = { tabs.switchTab("other") })
        assertEquals(Screen.TERMINAL to "other", nav.current to tabs.activeTabId.value)
        assertEquals(listOf("web běží, najdeš ji v seznamu sessions"), told)
    }

    /** The only tab vanished (forgotten from another device): the new session is on the screen, "find it in the list" would be wrong. */
    @Test fun aSessionThatOpensInAnEmptiedTerminalIsShownWithoutANotice() {
        val nav = ScreenNav(Screen.TERMINAL)
        val tabs = TabManager().apply { addTab(tab("old")) }
        assertEquals(emptyList(), opened(tabs, nav, during = { tabs.removeTab("old") }))
        assertEquals("new", tabs.activeTabId.value)
    }

    /** History lists conversations: two of one folder are two sessions. */
    @Test fun historyTellsConversationsOfOneFolderApart() =
        assertTrue("openWhenReady(hist.displayFolder, \"\${hist.server.id}:\${hist.uuid}\")" in app)

    /** Two servers with a session of one name: the second is refused aloud, the impatient second tap is not. */
    @Test fun anotherSessionOfTheSameLabelIsNotTheSecondTap() = runBlocking {
        val o = OpeningState()
        val gate = CompletableDeferred<Unit>()
        val nav = ScreenNav(Screen.LAUNCHER)
        val first = launch { o.open("web", openingKey("a", "web"), nav, { null }, {}, {}, { error(it) }) { gate.await(); tab("x") } }
        yield()
        assertEquals(false to true, o.isBusyWithAnother(openingKey("a", "web")) to o.isBusyWithAnother(openingKey("b", "web")))
        o.open("web", openingKey("b", "web"), nav, { null }, {}, {}, { error(it) }) { error("ran") }
        assertEquals(true, o.isBusyWithAnother(openingKey("b", "web")), "the refused one does not take the first one's place")
        gate.complete(Unit); first.join()
        assertEquals(false, o.isBusyWithAnother(openingKey("b", "web")))
    }

    @Test fun nothingOpenedShowsAndTellsNothing() = runBlocking {
        val nav = ScreenNav(Screen.HISTORY)
        OpeningState().open("web", "a/web", nav, { null }, { error("shown") }, { error(it) }, { error(it) }) { null }
        assertEquals(Screen.HISTORY, nav.current)
    }

    @Test fun everyOpeningInAppAsksBeforeItTakesTheTerminal() {
        val launches = app.split("sessionOrchestrator.launchSession(\n").drop(1).map { it.substringBefore("\n    }\n").lines().takeWhile { l -> l.trim() != ")" } }
        assertEquals(4, launches.size, "quick connect, a closed one's conversation, Connect, History")
        for (l in launches) assertTrue(l.any { it.trim() == "activate = activate," }, l.joinToString("\n"))
        val opener = app.substringAfter("fun openWhenReady(").substringBefore("\n    }\n")
        assertTrue(opener.indexOf("scope.launch {") in 0 until opener.indexOf("isBusyWithAnother"), "asked in the queue of the launches: $opener")
        assertTrue("opening.open(" in opener && "opening.isBusyWithAnother(what)" in opener && "activeTab = { tabManager.activeTabId.value }, show = { switchActiveSession(it.id) }, left = { quickNotice = it }," in opener, opener)
    }

    @Test fun aFailureIsSaidAndFreesTheSlot() = runBlocking {
        val o = OpeningState()
        val said = mutableListOf<String>()
        o.run("web", { 0 }, { error("shown") }, { said += it }) { throw java.io.IOException() }
        assertEquals(listOf("IOException"), said)
        assertNull(o.notice)
        val left = launch { o.run("web", { 0 }, { error("shown") }, { said += it }) { awaitCancellation() } }
        yield()
        left.cancel(); left.join()
        assertEquals(1, said.size, "leaving is no error")
        assertNull(o.notice)
    }

    @Test fun noOpeningInAppFailsInSilence() {
        assertEquals(3, Regex("""attachRemoteSession\(""").findAll(app).count(), "openWhenReady's two and Connect all's")
        assertEquals(2, Regex("""openWhenReady\(remoteLabel\(remote\), openingKey\([^\n]*\)\) \{ activate ->\s+sessionOrchestrator\.attachRemoteSession\(remote, [^\n]*activate\)""").findAll(app).count(), "the lists and the Connect screen")
        assertTrue("onAttachRemote = { remote -> attachRemote(remote) }," in app, "the terminal's lists too")
    }

    @Test fun aClickedNotificationHasOneTaker() {
        assertEquals(1, Regex("""LaunchedEffect\(openSessionRequests\)""").findAll(app).count(), "two would race for one request")
        val taker = app.substringAfter("openSessionRequests?.takeEach { id ->").substringBefore("onSessionShown")
        assertTrue("switchActiveSession(id)" in taker && "currentScreen = Screen.TERMINAL" in taker, taker)
    }

    // ---- connect all ----

    private val remotes = listOf(RemoteSession(server, TmuxSession("r1", 1, false, "0")), RemoteSession(server, TmuxSession("r2", 1, false, "0")))

    @Test fun connectAllCountsAndAFailureDoesNotEndIt() = runBlocking {
        val run = ConnectAllRun()
        val seen = mutableListOf<String?>()
        val end = run.run(ConnectAllTargets(listOf(tab("1"), tab("2")), remotes),
            reconnect = { seen += run.notice; it.id == "1" },
            attach = { seen += run.notice; if (it.tmuxSession.name == "r1") throw java.io.IOException("x") else true })
        assertEquals(listOf<String?>("Připojuji 1/4", "Připojuji 2/4", "Připojuji 3/4", "Připojuji 4/4"), seen)
        assertEquals("Připojeno 2, nepovedlo se 2", end)
        assertFalse(run.running)
    }

    @Test fun connectAllStopsAfterTheSessionInWork() = runBlocking {
        val run = ConnectAllRun()
        var attached = 0
        val end = run.run(ConnectAllTargets(listOf(tab("1")), remotes), reconnect = { run.stop(); true }, attach = { attached++; true })
        assertEquals(0, attached)
        assertEquals("Připojeno 1, zastaveno, zbývá 2", end)
        assertEquals("Není co připojit", run.run(ConnectAllTargets(emptyList(), emptyList()), { true }, { true }))
    }

    @Test fun connectAllPassesACancellationOn() = runBlocking {
        val run = ConnectAllRun()
        var end: String? = null
        val job = launch { end = run.run(ConnectAllTargets(listOf(tab("1"), tab("2")), emptyList()), { awaitCancellation() }, { true }) }
        yield()
        job.cancel(); job.join()
        assertNull(end)
        assertFalse(run.running)
    }

    // ---- quick connect ----

    private fun quick(policy: FolderPolicy?, s: SshServer = server, accounts: suspend () -> List<ClaudeAccount>) =
        runBlocking { quickLaunch(s, ClaudeMode.YOLO, ClaudeModel.OPUS, policy, accountsTimeoutMs = 200, accounts) }

    @Test fun aQuickConnectStartsWhatTheConnectScreenWouldOffer() {
        val known = listOf(ClaudeAccount("default", isDefault = true), ClaudeAccount("firma"), ClaudeAccount("doma"))
        val plain = quick(null) { error("not asked without a rule") }
        assertEquals(QuickLaunch(ClaudeMode.YOLO, ClaudeModel.OPUS, null, ConnectionType.SSH), plain)
        assertEquals("firma", quick(FolderPolicy(defaultAccountSlug = "firma")) { known }.accountSlug)
        assertEquals("doma", quick(FolderPolicy(allowedAccountSlugs = setOf("doma"))) { known }.accountSlug)
        assertNull(quick(FolderPolicy(defaultAccountSlug = ClaudeAccount.DEFAULT_SLUG)) { known }.accountSlug, "the default login has no slug")
        assertEquals(ConnectionType.MOSH, quick(null, server.copy(preferMosh = true)) { known }.connectionType)
    }

    @Test fun aRuleHoldsAlsoWhenTheServerDoesNotNameItsAccounts() {
        val rule = FolderPolicy(defaultAccountSlug = "firma")
        assertEquals("firma", quick(rule) { emptyList() }.accountSlug)
        assertEquals("firma", quick(rule) { throw java.io.IOException("no route") }.accountSlug)
        assertEquals("firma", quick(rule) { awaitCancellation() }.accountSlug)
        assertEquals("doma", quick(FolderPolicy(allowedAccountSlugs = setOf("doma"))) { emptyList() }.accountSlug)
    }

    @Test fun theNameCarriesTheModeThatStarts() {
        fun name(mode: ClaudeMode) = runBlocking { pickQuickConnectName(server.copy(defaultFolder = "/w/web"), mode, { emptySet() }, emptyList()) { TmuxManager.FreshNameListing(emptyList(), emptySet()) } }
        assertTrue(name(ClaudeMode.YOLO).endsWith("web-yolo"), name(ClaudeMode.YOLO))
        assertTrue(name(ClaudeMode.PLAN).endsWith("web"), name(ClaudeMode.PLAN))
    }

    // ---- restart ----

    @Test fun aRestartSaysWhyItDidNotRun() {
        val tabs = TabManager()
        val o = SessionOrchestrator(ServerStorage(FakeKeyValueStore()), tabs, SessionStorage(FakeKeyValueStore()))
        try {
            tabs.addTab(tab("new")); tabs.addTab(tab("off", uuid = "00000000-0000-4000-8000-000000000001"))
            assertEquals(RestartOutcome.NO_CONVERSATION, runBlocking { o.restartClaude("new") })
            assertEquals(RestartOutcome.NOT_CONNECTED, runBlocking { o.restartClaude("off") })
            assertEquals(RestartOutcome.NOT_CONNECTED, runBlocking { o.restartClaude("gone") })
        } finally {
            o.shutdownForTest()
        }
        assertTrue("restartProblem(sessionOrchestrator.restartClaude(id))?.let { appError =" in app, "the user is told")
    }

    @Test fun aKillThatFailedIsSaid() =
        assertTrue("killOutcomeError(sessionName, killed, stillListed)?.let { appError =" in app)

    // ---- one way to say an error, one way back, one question before a delete ----

    @Test fun appSaysErrorsInOnePlace() {
        assertEquals(1, Regex("""AppErrorDialog\(appError""").findAll(app).count())
        assertFalse("e.message\n" in app.substringAfter("fun attachRemote("), "an exception without a message would say nothing: errorText")
        assertEquals(1, Regex("""appError = AppError\(RENAME_ERROR_TITLE, problem\)""").findAll(app).count(), "a rename is no connection error")
    }

    @Test fun noScreensArrowLeadsToAFixedScreen() {
        assertFalse(Regex("""onBack = \{ currentScreen = """).containsMatchIn(app))
        val system = app.substringAfter("PlatformBackHandler(enabled = true) {").substringBefore("\n    }\n")
        assertTrue("goBack()" in system, system)
        for ((f, call) in listOf("SessionDrawer.kt" to "PlatformBackHandler(enabled = open) { onClose() }", "CommandPalette.kt" to "PlatformBackHandler(enabled = true) { onDismiss() }")) {
            assertTrue(call in File("src/commonMain/kotlin/com/clauderemote/ui/$f").readText(), f)
        }
    }

    /** VELI-22 */
    @Test fun backOnTheLauncherClearsTheSearchThenHidesTheApp() {
        val steps = app.substringAfter("PlatformBackHandler(enabled = true) {").substringBefore("\n    }\n").lines().map { it.trim() }.filter { "->" in it }
        assertEquals(listOf("wikiPanelShown -> panelBack()", "currentScreen != Screen.LAUNCHER -> goBack()", "launcherSearch.active -> launcherSearch.clear()", "else -> hideApp?.invoke()"), steps)
        assertFalse("Exit app" in app)
        val android = File("../androidApp/src/main")
        val main = File(android, "kotlin/com/clauderemote/MainActivity.kt").readText()
        assertTrue("hideApp = ::hideApp," in main)
        // with the app lock on the next return asks, as a new start does
        val hide = main.substringAfter("private fun hideApp() {").substringBefore("\n    }\n").lines().map { it.trim() }.filter { it.isNotEmpty() }
        assertEquals(listOf("if (appSettings.biometricLockEnabled) {", "appUnlocked = false", "locked.value = true", "askOnReturn = true", "}", "moveTaskToBack(true)"), hide)
        assertTrue("if (askOnReturn) { askOnReturn = false; askUnlock() }" in main.substringAfter("override fun onResume()").substringBefore("\n    }\n"))
        val create = main.substringAfter("override fun onCreate(").substringBefore("\n    }\n")
        assertTrue("\n        lockPrompt = androidx.biometric.BiometricPrompt(" in create, "also in an activity that started unlocked")
        // without it the icon starts a second activity over a task a notification started
        val activity = File(android, "AndroidManifest.xml").readText().substringAfter("android:name=\"com.clauderemote.MainActivity\"").substringBefore(">")
        assertTrue("android:launchMode=\"singleTop\"" in activity, activity)
    }

    /** SEZN-8 */
    @Test fun newSessionGoesOneWayFromEverywhere() {
        assertTrue("onNewTab = { newSession(visibleTabs.firstOrNull { it.id == activeTabId }?.server?.id) }," in app)
        assertTrue("onNewSession = { newSession(currentServerId = null) }," in app)
        val press = app.substringAfter("fun newSession(").substringBefore("\n    }\n")
        assertTrue("newSessionTarget(serverList, currentServerId)," in press, press)
        assertTrue("addServer = { editingServer = null; showServerDialog = true }, connect = { openConnect(it) }," in press, press)
        assertTrue("NewSessionChoiceSheet(newSessionChoice, connect = { openConnect(it) })" in app)
        assertEquals(1, Regex("""currentScreen = Screen\.CONNECT""").findAll(app).count(), "openConnect alone, so the listing is always read")
        val open = app.substringAfter("fun openConnect(").substringBefore("\n    }\n")
        assertTrue("connectInitialFolder = folder" in open && "loadConnectListing(server, allowFresh = true)" in open, open)
    }

    @Test fun exportNeverGoesToTheShareSheet() {
        assertFalse("shareText" in app.substringAfter("onExportServers =").substringBefore("\n\n"))
        val export = app.substringAfter("        ExportServersDialog(").substringBefore("\n        )")
        assertTrue("onExport = { withSecrets ->" in export && "onSaveFile?.invoke(serversJson(serverStorage.loadServers(), withSecrets)" in export, export)
    }
}
