package com.clauderemote.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.scene.ComposeSceneContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import com.clauderemote.model.*
import com.clauderemote.session.service.CommFlags
import com.clauderemote.storage.AppSettings
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.FolderPolicyStorage
import com.clauderemote.ui.components.DesktopWindowing
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRDensity
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.util.UpdateInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Surface
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Launcher, the history and the update banner as they are laid out: where things lie and what a tap does. */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class LauncherScreenTest {
    private val server = SshServer(id = "a", name = "alfa", host = "alfa.test", username = "u", recentFolders = listOf("/srv/web/obchod", "~/poznamky"))
    private val long = server.copy(id = "b", name = "velmi-dlouhy-nazev-serveru-v-datovem-centru", host = "velmi-dlouha-adresa.server.example.com")
    private fun tab(id: String, status: SessionStatus = SessionStatus.ACTIVE, folder: String = "/srv/$id") = ClaudeSession(
        id = id, server = server, folder = folder, mode = ClaudeMode.YOLO, model = ClaudeModel.DEFAULT,
        tmuxSessionName = "t-$id", connectionType = ConnectionType.SSH, status = status,
    )
    private fun remote(name: String, attached: Boolean = false) = RemoteSession(server, TmuxSession(name, 1, attached, "0"))

    @BeforeTest fun setUp() { DesktopWindowing.inWindowSurfaces = true }
    @AfterTest fun tearDown() { DesktopWindowing.inWindowSurfaces = false; CommFlags.resetForTest() }

    /** A drawn screen at density 1 (1 px = 1 dp) with the semantics of all its layers. */
    private class Drawn(val w: Int, val h: Int, private val scene: androidx.compose.ui.scene.ComposeScene, private val owners: List<SemanticsOwner>, private val surface: Surface) {
        private var time = 0L
        suspend fun frames(n: Int = 12) = repeat(n) { time += 100_000_000L; scene.render(surface.canvas.asComposeCanvas(), time); delay(2) }
        private fun nodes(merged: Boolean) = owners.toList().flatMap { it.getAllSemanticsNodes(mergingEnabled = merged) }
        private fun SemanticsNode.labels() = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        val texts: List<String> get() = nodes(false).flatMap { it.labels() }
        /** Unclipped, so that a control outside the window is seen outside it. */
        fun at(label: String): Rect = nodes(false).firstOrNull { label in it.labels() }?.let { Rect(it.positionInRoot, Size(it.size.width.toFloat(), it.size.height.toFloat())) }
            ?: error("no '$label' in $texts")
        fun all(label: String): List<Rect> = nodes(false).filter { label in it.labels() }.map { Rect(it.positionInRoot, Size(it.size.width.toFloat(), it.size.height.toFloat())) }
        suspend fun click(label: String) {
            val n = nodes(true).firstOrNull { label in it.labels() && it.config.contains(SemanticsActions.OnClick) } ?: error("nothing to click says '$label': $texts")
            n.config[SemanticsActions.OnClick].action!!.invoke()
            frames()
        }
        fun assertInside(label: String) {
            val r = at(label)
            assertTrue(r.left >= 0 && r.right <= w, "'$label' lies at $r in a window $w wide")
        }
    }

    private fun draw(w: Int, h: Int = 1600, font: Float = 1f, density: CRDensity = CRDensity.Regular, content: @Composable () -> Unit, check: suspend CoroutineScope.(Drawn) -> Unit) = runBlocking {
        val owners = mutableListOf<SemanticsOwner>()
        val platform = object : PlatformContext by PlatformContext.Empty {
            override val windowInfo = object : WindowInfo {
                override val isWindowFocused = true
                override val containerSize = IntSize(w, h)
            }
            override val semanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
                override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) { owners += semanticsOwner }
                override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) { owners -= semanticsOwner }
                override fun onSemanticsChange(semanticsOwner: SemanticsOwner) {}
                override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) {}
            }
        }
        val surface = Surface.makeRasterN32Premul(w, h)
        val scene = CanvasLayersComposeScene(Density(1f, font), size = IntSize(w, h), coroutineContext = coroutineContext[ContinuationInterceptor]!!,
            composeSceneContext = object : ComposeSceneContext { override val platformContext = platform })
        try {
            scene.setContent { CRTheme(AppearanceState(density = density)) { Box(Modifier.fillMaxSize()) { content() } } }
            Drawn(w, h, scene, owners, surface).also { it.frames(); check(it) }
        } finally {
            scene.close(); surface.close()
        }
        Unit
    }

    @Composable
    private fun Launcher(
        servers: List<SshServer> = emptyList(), tabs: List<ClaudeSession> = emptyList(), activities: Map<String, SessionActivity> = emptyMap(),
        remotes: List<RemoteSession> = emptyList(), loading: Boolean = false, silent: List<String> = emptyList(), health: Map<String, ServerHealth> = emptyMap(),
        badges: Map<String, String> = emptyMap(), priorities: Map<String, Set<String>> = emptyMap(), listState: LazyListState = LazyListState(), did: MutableList<String> = mutableListOf(),
    ) = LauncherScreen(
        servers = servers, activeSessions = tabs, sessionActivities = activities, remoteSessions = remotes, remoteSessionsLoading = loading,
        silentServers = silent, listState = listState, onRefreshRemote = { did += "refresh" }, onConnectAll = {},
        onSwitchModelAll = { did += "model ${it.name}" }, onSwitchEffortAll = { did += "effort ${it.name}" }, onRestartAllSessions = { did += "restart" },
        onConnectServer = { did += "connect ${it.id}" }, onConnectFolder = { s, f -> did += "connect ${s.id} $f" }, onAddServer = {}, onEditServer = {},
        onDuplicateServer = {}, onDeleteServer = { did += "delete ${it.id}" }, onToggleFavorite = {}, onResumeSession = {}, onSettings = { did += "settings" },
        onHistory = {}, onVelin = {}, onJarvis = {}, onUsageDashboard = {}, onCheckUpdate = { did += "update" }, serverHealth = health, sessionBadges = badges, priorities = priorities,
    )

    // ---- the top bar ----

    @Test fun settingsStayInTheBarAndTheRareOnesMoveToAMenu() {
        for (w in listOf(320, 360)) {
            val did = mutableListOf<String>()
            draw(w, content = { Launcher(did = did) }) { d ->
                d.assertInside("Settings")
                assertFalse("Check for update" in d.texts, "$w")
                assertFalse("Claude Remote" in d.texts, "$w: no room for the title, it broke into letters")
                d.click("More"); d.click("Check for update")
                d.click("Settings")
                assertEquals(listOf("update", "settings"), did)
            }
        }
        draw(420, content = { Launcher() }) { d -> d.assertInside("Settings"); d.assertInside("Check for update"); assertFalse("More" in d.texts) }
    }

    @Test fun aSwitchOfAllAsksFirst() {
        val did = mutableListOf<String>()
        val tabs = listOf(tab("1"), tab("2"), tab("3"))
        draw(420, content = { Launcher(tabs = tabs, activities = mapOf("2" to SessionActivity.APPROVAL_NEEDED), did = did) }) { d ->
            d.click("Switch model for all sessions"); d.click("Switch all to ${ClaudeModel.OPUS.displayName}")
            assertEquals(emptyList<String>(), did)
            assertTrue("Switch 2 session(s) to ${ClaudeModel.OPUS.displayName}?" in d.texts, "${d.texts}")
            assertTrue(d.texts.any { "1 waiting for approval" in it }, "${d.texts}")
            d.click("Cancel")
            assertEquals(emptyList<String>(), did)
            d.click("Switch effort for all sessions"); d.click("Switch all to ${ClaudeEffort.HIGH.displayName}"); d.click("Switch")
            assertEquals(listOf("effort HIGH"), did)
        }
    }

    // ---- cards ----

    @Test fun aSessionsFolderLineLiesBelowItsName() = draw(393, content = { Launcher(tabs = listOf(tab("obchod"))) }) { d ->
        assertTrue(d.at("› /srv/obchod").top >= d.at("obchod").bottom, "${d.at("obchod")} ${d.at("› /srv/obchod")}")
    }

    @Test fun aServersNameHasItsLineAndItsControlsFit() {
        for (w in listOf(320, 393)) for (density in CRDensity.entries) {
            draw(w, density = density, content = { Launcher(servers = listOf(server, long)) }) { d ->
                val short = d.at("alfa"); val name = d.at(long.name)
                assertEquals(short.height, name.height, "$w $density: one line")
                assertTrue(name.width >= 60, "$w $density: ${name.width} is left of the name")
                d.assertInside(long.name); d.assertInside("Edit"); d.assertInside(if (density == CRDensity.Dense) "▶" else "Connect")
                if (density != CRDensity.Dense) {
                    d.assertInside("Delete")
                    assertTrue(d.at("obchod").top >= d.at("Connect").bottom && d.at("Connect").top >= short.bottom, "$w $density: under each other")
                }
            }
        }
        draw(1000, content = { Launcher(servers = listOf(server)) }) { d -> assertTrue(d.at("Connect").top < d.at("alfa").bottom, "beside each other when there is room") }
    }

    @Test fun aCardShowsItsActivityAndABadgeOnOneLine() {
        val tabs = listOf(tab("ptam"), tab("delam"))
        val acts = mapOf("ptam" to SessionActivity.APPROVAL_NEEDED, "delam" to SessionActivity.WAITING_FOR_INPUT)
        draw(320, content = { Launcher(tabs = tabs, activities = acts, badges = mapOf("delam" to "od Jarvise"), remotes = listOf(remote("t-cizi", attached = true))) }) { d ->
            assertTrue("Approval" in d.texts && "Ready" in d.texts, "${d.texts}")
            assertEquals(1, d.texts.count { it == "Ready" }, "an attached session is not a ready one")
            assertTrue("attached" in d.texts)
            assertEquals(d.at("YOLO").height, d.at("od Jarvise").height, "one line")
            assertTrue(d.at("delam").width > 20, "the name is left")
        }
    }

    /** SEZN-5 */
    @Test fun aPriorityCardShowsItsActivityToo() =
        draw(393, content = { Launcher(tabs = listOf(tab("delam")), activities = mapOf("delam" to SessionActivity.WORKING), priorities = mapOf("a" to setOf("t-delam"))) }) { d ->
            assertTrue("PRIORITNÍ · 1" in d.texts, "${d.texts}")
            assertTrue("Working" in d.texts && "Idle" !in d.texts, "${d.texts}")
        }

    @Test fun theSummaryWrapsAndNamesTheOffline() {
        val tabs = SessionActivity.entries.map { tab(it.name.lowercase()) }
        draw(320, font = 1.6f, content = { Launcher(tabs = tabs, activities = tabs.zip(SessionActivity.entries).associate { (t, a) -> t.id to a }) }) { d ->
            for (label in listOf("⚠ 1 need you", "▶ 1 working", "✓ 1 ready", "• 1 idle", "○ 1 offline", "History ›", "Usage ›")) d.assertInside(label)
            assertEquals(d.at("▶ 1 working").height, d.at("○ 1 offline").height)
        }
    }

    @Test fun aServersReachabilityIsAlsoSaid() {
        for ((health, said) in mapOf(ServerHealth.OFFLINE to " · offline", ServerHealth.CHECKING to " · checking…", ServerHealth.ONLINE to null, ServerHealth.UNKNOWN to null)) {
            draw(393, content = { Launcher(servers = listOf(server), health = mapOf("a" to health)) }) { d ->
                assertTrue(health.name.lowercase() in d.texts, "$health: ${d.texts}")
                assertEquals(said, d.texts.firstOrNull { it.startsWith(" · ") }, "$health")
            }
        }
        draw(393, density = CRDensity.Dense, content = { Launcher(servers = listOf(server), health = mapOf("a" to ServerHealth.OFFLINE)) }) { d ->
            assertEquals(2, d.texts.count { it == "offline" }, "the dot's description and the text")
        }
    }

    @Test fun aChipConnectsWithItsFolderAndTheBinOnlyAsks() {
        val did = mutableListOf<String>()
        draw(393, content = { Launcher(servers = listOf(server), did = did) }) { d ->
            d.click("obchod"); d.click("poznamky"); d.click("Delete")
            assertEquals(listOf("connect a /srv/web/obchod", "connect a ~/poznamky", "delete a"), did)
            assertTrue(d.texts.none { it.startsWith("Delete ") }, "the question is the caller's: ${d.texts}")
        }
    }

    @Test fun theConnectScreenStartsInTheChipsFolder() = draw(393, content = {
        ConnectScreen(server, emptyList(), false, emptySet(), AppSettings(FakeKeyValueStore()), {}, onKillTmux = {}, onScanFolders = { null }, onLoadAccounts = { emptyList() },
            folderPolicyStorage = FolderPolicyStorage(FakeKeyValueStore()), initialFolder = "/srv/web/obchod", onLaunch = { _, _, _, _, _, _, _ -> })
    }) { d ->
        assertTrue(d.texts.any { "/srv/web/obchod" in it }, "${d.texts}")
        assertTrue(d.texts.any { it.contains(TmuxNameParser.build(server.name, "/srv/web/obchod", isYolo = false)) }, "${d.texts}")
    }

    @Test fun denseCardsFillTheRowWhateverTheirTexts() {
        val tabs = listOf(tab("a"), tab("delsi-nazev-slozky-ktery-se-nevejde"))
        for (w in listOf(320, 1000)) draw(w, density = CRDensity.Dense, content = { Launcher(tabs = tabs, badges = mapOf("a" to "x")) }) { d ->
            val last = d.all(tabs[0].durationText)
            assertEquals(2, last.size, "${d.texts}")
            assertEquals(1, last.map { it.right }.toSet().size, "$w: $last")
        }
    }

    @Test fun aDenseCardCutsANameOnlyWhenTheLineIsFull() {
        fun widths(w: Int, folder: String, srv: SshServer): Pair<Rect, Rect> {
            var r: Pair<Rect, Rect>? = null
            draw(w, density = CRDensity.Dense, content = { Launcher(tabs = listOf(tab(folder).copy(server = srv))) }) { d -> r = d.at(folder) to d.at(srv.name) }
            return r!!
        }
        val name = "preklad-clanku-na-blog"
        val whole = widths(1000, name, server)
        assertEquals(whole.first.width, widths(393, name, server).first.width, "a short server leaves the name its room")
        val swapped = widths(393, "web", server.copy(name = name))
        assertEquals(widths(1000, "web", server.copy(name = name)).second.width, swapped.second.width, "and a short name the server")
        val (left, right) = widths(320, "dlouha-slozka-" + long.name, long)
        assertTrue(left.right < right.left && left.width > right.width && right.width > 30, "$left $right")
    }

    @Test fun denseServerCardsReachTheEdge() {
        for (w in listOf(393, 1280)) draw(w, density = CRDensity.Dense, content = { Launcher(servers = listOf(server, long)) }) { d ->
            val buttons = d.all("▶")
            assertEquals(2, buttons.size)
            assertEquals(1, buttons.map { it.right }.toSet().size, "$w: $buttons")
            assertTrue(buttons[0].right > w - 60, "$w: $buttons")
        }
    }

    @Test fun theHeaderKeepsItsCount() {
        val tabs = (1..9).map { tab("s$it") }
        var plain = 0f
        draw(1000, content = { Launcher(tabs = tabs) }) { d -> plain = d.at("SESSIONS · 9").width; assertTrue(d.at("Usage ›").top < d.at("SESSIONS · 9").bottom, "on one line where it fits") }
        draw(320, content = { Launcher(tabs = tabs) }) { d -> assertEquals(plain, d.at("SESSIONS · 9").width); d.assertInside("Usage ›") }
        var big = 0f
        draw(1000, font = 1.6f, content = { Launcher(tabs = tabs) }) { d -> big = d.at("SESSIONS · 9").width }
        for (w in listOf(320, 393)) draw(w, font = 1.6f, content = { Launcher(tabs = tabs) }) { d ->
            assertEquals(big, d.at("SESSIONS · 9").width, "$w")
            for (l in listOf("Velín ›", "History ›", "Usage ›")) d.assertInside(l)
        }
    }

    @Test fun aCardWithoutSamplesHasNoBlankStrip() {
        var plain = 0f; var sampled = 0f
        fun distance(t: ClaudeSession, set: (Float) -> Unit) = draw(393, content = { Launcher(tabs = listOf(t), servers = listOf(server)) }) { d -> set(d.at("SERVERS · 1").top - d.at("› /srv/web").bottom) }
        distance(tab("web")) { plain = it }
        distance(tab("web").copy(history = listOf(0.5f, 1f))) { sampled = it }
        assertEquals(22f, sampled - plain, "the strip and its gap")
    }

    // ---- lists ----

    @Test fun theEmptyCardIsForNoSessionsOnly() {
        val none = "No sessions. Connect to a server to start."; val loading = "Loading sessions…"
        draw(393, content = { Launcher() }) { d -> assertTrue(none in d.texts && loading !in d.texts) }
        draw(393, content = { Launcher(loading = true) }) { d -> assertTrue(loading in d.texts && none !in d.texts) }
        draw(393, content = { Launcher(tabs = listOf(tab("1")), activities = mapOf("1" to SessionActivity.APPROVAL_NEEDED)) }) { d ->
            assertTrue(loading !in d.texts && none !in d.texts, "the one session is in Needs attention: ${d.texts}")
        }
    }

    @Test fun aSilentServerIsNamedAndCanBeAskedAgain() {
        val did = mutableListOf<String>()
        draw(393, content = { Launcher(remotes = listOf(remote("t-1")), silent = listOf("alfa"), did = did) }) { d ->
            assertTrue("alfa neodpověděl, seznam může být starý" in d.texts, "${d.texts}")
            d.click("Zkusit znovu")
            assertEquals(listOf("refresh"), did)
        }
    }

    @Test fun thePlaceInTheListOutlivesTheScreen() {
        val state = LazyListState()
        var shown by mutableStateOf(true)
        val tabs = (1..40).map { tab("s$it") }
        draw(393, 600, content = { if (shown) Launcher(tabs = tabs, listState = state) }) { d ->
            state.scrollToItem(20); d.frames()
            shown = false; d.frames(); shown = true; d.frames()
            assertEquals(20, state.firstVisibleItemIndex)
        }
        val app = java.io.File("src/commonMain/kotlin/com/clauderemote/ui/App.kt").readText()
        assertTrue("listState = launcherListState," in app && "listState = historyListState," in app)
    }

    // ---- history, update banner ----

    @Test fun historyNamesWhatItCouldNotLoad() {
        var asked = 0
        @Composable fun history(list: List<ClaudeHistorySession>, loading: Boolean, failed: List<String>) =
            HistoryScreen(list, loading, emptySet(), list.size, {}, { asked++ }, {}, {}, failedServers = failed)
        draw(393, content = { history(emptyList(), false, listOf("alfa")) }) { d ->
            assertTrue("alfa could not be loaded" in d.texts && "No past conversations found." !in d.texts, "${d.texts}")
            d.click("Retry"); assertEquals(1, asked)
        }
        draw(393, content = { history(emptyList(), false, emptyList()) }) { d -> assertTrue("No past conversations found." in d.texts) }
    }

    @Test fun theBannerCanBeClosedAfterTheInstallerOpened() {
        var closed = 0; var again = 0
        val info = UpdateInfo("9.0.0", "https://example.com/a.apk", 5, emptyList(), null)
        val state = UpdateState(info, downloading = true, progress = 100).handedToInstaller(onAndroid = true)
        draw(393, content = { UpdateBanner(state, { again++ }, { closed++ }) }) { d ->
            assertTrue(state.statusText in d.texts, "${d.texts}")
            d.click("Retry"); d.click("Close")
            assertEquals(1 to 1, again to closed)
        }
    }

    // ---- dialogs ----

    @Test fun anExportLeavesTheSecretsOutUnlessAsked() {
        val chosen = mutableListOf<Boolean>()
        draw(393, 800, content = { ExportServersDialog(true, {}, { chosen += it }) }) { d ->
            d.click("Export")
            d.click("With passwords and keys")
            assertNotNull(d.texts.firstOrNull { "Whoever gets it can open your servers" in it })
            d.click("Export")
        }
        assertEquals(listOf(false, true), chosen)
    }

    @Test fun anErrorSaysItsTitleAndText() {
        var error by mutableStateOf<AppError?>(AppError("Přejmenování neproběhlo", "Jméno je obsazené."))
        draw(393, 800, content = { AppErrorDialog(error) { error = null } }) { d ->
            assertTrue("Přejmenování neproběhlo" in d.texts && "Jméno je obsazené." in d.texts, "${d.texts}")
            d.click("OK")
            assertNull(error)
        }
    }
}
