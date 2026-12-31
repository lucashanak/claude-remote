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
        fun button(label: String): Rect = nodes(true).first { label in it.labels() && it.config.contains(SemanticsActions.OnClick) }.let { Rect(it.positionInRoot, Size(it.size.width.toFloat(), it.size.height.toFloat())) }
        suspend fun click(label: String) {
            val n = nodes(true).firstOrNull { label in it.labels() && it.config.contains(SemanticsActions.OnClick) } ?: error("nothing to click says '$label': $texts")
            check(SemanticsProperties.Disabled !in n.config) { "'$label' is disabled" }
            n.config[SemanticsActions.OnClick].action!!.invoke()
            frames()
        }
        private fun field() = nodes(true).first { it.config.contains(SemanticsActions.SetText) }
        val fieldFocused: Boolean get() = field().config.getOrNull(SemanticsProperties.Focused) == true
        suspend fun type(text: String) { field().config[SemanticsActions.SetText].action!!.invoke(androidx.compose.ui.text.AnnotatedString(text)); frames() }
        fun assertInside(label: String) {
            val r = at(label)
            assertTrue(r.left >= 0 && r.right <= w, "'$label' lies at $r in a window $w wide")
        }
    }

    /** On the event thread, as [SceneRig]: elsewhere the second of two quick changes now and then was never drawn. */
    private fun draw(w: Int, h: Int = 1600, font: Float = 1f, density: CRDensity = CRDensity.Regular, content: @Composable () -> Unit, check: suspend CoroutineScope.(Drawn) -> Unit) = runBlocking(kotlinx.coroutines.Dispatchers.Main) {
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
        search: LauncherSearch = LauncherSearch(), closed: (@Composable () -> Unit)? = null,
    ) = LauncherScreen(
        servers = servers, activeSessions = tabs, sessionActivities = activities, remoteSessions = remotes, remoteSessionsLoading = loading,
        silentServers = silent, listState = listState, search = search, onRefreshRemote = { did += "refresh" }, onConnectAll = { did += "all" },
        onSwitchModelAll = { did += "model ${it.name}" }, onSwitchEffortAll = { did += "effort ${it.name}" }, onRestartAllSessions = { did += "restart" },
        onConnectServer = { did += "connect ${it.id}" }, onConnectFolder = { s, f -> did += "connect ${s.id} $f" }, onAddServer = { did += "add" }, onNewSession = { did += "new" }, onEditServer = {},
        onDuplicateServer = {}, onDeleteServer = { did += "delete ${it.id}" }, onToggleFavorite = {}, onResumeSession = {}, onSettings = { did += "settings" },
        onHistory = {}, onVelin = {}, onJarvis = {}, onUsageDashboard = { did += "usage" }, onCheckUpdate = { did += "update" }, serverHealth = health, sessionBadges = badges, priorities = priorities, recentlyClosed = closed,
    )

    // ---- the top bar ----

    private val hidden = listOf("Switch model for all sessions…", "Switch effort for all sessions…", "Restart Claude everywhere…", "Usage", "Check for update")

    /** PRUR-13 */
    @Test fun theBarKeepsTheEverydayButtonsAndNamesTheRest() {
        for (w in listOf(320, 393, 1000)) for (font in listOf(1f, 1.6f)) {
            val did = mutableListOf<String>()
            draw(w, font = font, content = { Launcher(tabs = listOf(tab("1")), did = did) }) { d ->
                val bar = listOf("Claude Remote", "Connect all sessions", "Settings", "More")
                bar.forEach(d::assertInside)
                val lefts = bar.map { d.at(it).left }
                assertEquals(lefts.sorted(), lefts, "$w $font: in this order")
                assertTrue(d.at("Claude Remote").width > 60, "$w $font: ${d.at("Claude Remote")}")
                assertTrue(d.at("Claude Remote").right <= d.at("Connect all sessions").left - 48, "$w $font: Jarvis lies between")
                assertTrue(hidden.none { it in d.texts }, "$w $font: ${d.texts}")
                d.click("More")
                hidden.forEach(d::assertInside)
                d.click("Usage"); d.click("More"); d.click("Check for update")
                assertTrue(hidden.none { it in d.texts }, "the menu closes: ${d.texts}")
                d.click("Settings"); d.click("Connect all sessions")
                assertEquals(listOf("usage", "update", "settings", "all"), did)
            }
        }
    }

    @Test fun aRestartOfAllStillAsks() {
        val did = mutableListOf<String>()
        val running = tab("1").copy(claudeSessionId = "00000000-0000-4000-8000-000000000001")
        draw(393, content = { Launcher(tabs = listOf(running), did = did) }) { d ->
            d.click("More"); d.click("Restart Claude everywhere…")
            assertTrue("Restart Claude everywhere?" in d.texts && did.isEmpty(), "$did ${d.texts}")
            d.click("Restart")
            assertEquals(listOf("restart"), did)
        }
    }

    @Test fun aSwitchOfAllAsksFirst() {
        val did = mutableListOf<String>()
        val tabs = listOf(tab("1"), tab("2"), tab("3"))
        draw(420, content = { Launcher(tabs = tabs, activities = mapOf("2" to SessionActivity.APPROVAL_NEEDED), did = did) }) { d ->
            d.click("More"); d.click("Switch model for all sessions…"); d.click("Switch all to ${ClaudeModel.OPUS.displayName}")
            assertEquals(emptyList<String>(), did)
            assertTrue("Switch 2 session(s) to ${ClaudeModel.OPUS.displayName}?" in d.texts, "${d.texts}")
            assertTrue(d.texts.any { "1 waiting for approval" in it }, "${d.texts}")
            d.click("Cancel")
            assertEquals(emptyList<String>(), did)
            d.click("More"); d.click("Switch effort for all sessions…"); d.click("Switch all to ${ClaudeEffort.HIGH.displayName}"); d.click("Switch")
            assertEquals(listOf("effort HIGH"), did)
        }
    }

    // ---- search (SEZN-11) ----

    private val waits = tab("kosik").copy(alias = "košík")
    private val works = tab("blog"); private val done = tab("sklad"); private val idle = tab("faktury")
    private val some = listOf(waits, works, done, idle)
    private val acts = mapOf("kosik" to SessionActivity.APPROVAL_NEEDED, "blog" to SessionActivity.WORKING, "sklad" to SessionActivity.WAITING_FOR_INPUT)

    @Test fun theSearchFindsInEverySectionAndShowsNothingElse() {
        for (density in CRDensity.entries) for (w in listOf(320, 1000)) {
            val search = LauncherSearch()
            val remotes = listOf(remote("claude-alfa-kosikarna"), remote("claude-alfa-jine"))
            draw(w, density = density, content = {
                Launcher(listOf(server, long), some, acts, remotes, silent = listOf("beta"), priorities = mapOf("a" to setOf("t-blog")), search = search, closed = { androidx.compose.material3.Text("CLOSED") })
            }) { d ->
                fun shown(name: String) = d.texts.any { it == name || it.startsWith("$name ·") }
                assertFalse(d.fieldFocused, "the keyboard would open")
                assertTrue(listOf("kosik", "blog", "sklad", "faktury", "kosikarna", "jine", "CLOSED").all(::shown), "$w $density: ${d.texts}")
                d.type("KOŠÍK")
                assertTrue(shown("kosik") && shown("kosikarna"), "$w $density: ${d.texts}")
                assertTrue(listOf("blog", "sklad", "faktury", "jine", "CLOSED", long.name).none(::shown), "$w $density: ${d.texts}")
                assertTrue(d.texts.none { "neodpověděl" in it || it.startsWith("SERVERS") || it.startsWith("PRIORITNÍ") }, "${d.texts}")
                d.type("srv blog")
                assertTrue(shown("blog") && "PRIORITNÍ · 1" in d.texts && d.texts.none { it.startsWith("SESSIONS") }, "$w $density: ${d.texts}")
                d.click("Clear search")
                assertTrue(!search.active && shown("faktury") && shown("CLOSED"), "${d.texts}")
            }
        }
    }

    @Test fun theChipsCountAndFilter() {
        val search = LauncherSearch()
        for (font in listOf(1f, 1.6f)) draw(320, font = font, content = { Launcher(listOf(server), some, acts, listOf(remote("claude-alfa-jine")), search = search) }) { d ->
            for (chip in listOf("Vše 5", "Čeká 1", "Běží 1", "Hotovo 1")) d.assertInside(chip)
            for ((chip, folder) in listOf("Čeká 1" to "kosik", "Běží 1" to "blog", "Hotovo 1" to "sklad")) {
                d.click(chip)
                assertEquals(listOf(folder), listOf("kosik", "blog", "sklad", "faktury", "jine").filter { it in d.texts }, "$chip: ${d.texts}")
                assertTrue(d.texts.none { it.startsWith("SERVERS") }, "a server has no status")
            }
            d.click("Vše 5")
            assertTrue("jine" in d.texts && "faktury" in d.texts)
        }
    }

    @Test fun nothingFoundIsSaidAndCanBeUndone() {
        val search = LauncherSearch()
        draw(393, content = { Launcher(listOf(server), some, acts, silent = listOf("beta"), search = search) }) { d ->
            d.type("neexistuje")
            assertTrue("Nic neodpovídá „neexistuje“" in d.texts && "beta neodpověděl, seznam může být starý" in d.texts, "${d.texts}")
            d.click("Zobrazit vše")
            assertTrue(!search.active && "faktury" in d.texts, "${d.texts}")
            d.type("alfa.test")
            assertTrue("SERVERS · 1" in d.texts && d.texts.none { it.startsWith("Nic neodpovídá") || it.startsWith("SESSIONS") }, "a server alone is a result: ${d.texts}")
        }
        search.clear(); search.filter = SessionFilter.Done
        draw(393, content = { Launcher(tabs = listOf(idle), search = search) }) { d ->
            assertTrue("Nic není hotové" in d.texts, "${d.texts}")
            d.click("Zobrazit vše")
            assertTrue(!search.active && "faktury" in d.texts, "${d.texts}")
        }
    }

    /** Back on the Launcher clears as long as something is left out, and only then hides the app. */
    @Test fun clearingTakesTheWordsAndTheFilter() {
        for (filter in SessionFilter.entries) for (query in listOf("", "web")) {
            val search = LauncherSearch().apply { this.filter = filter; this.query = query }
            search.clear()
            assertFalse(search.active, "$filter '$query'")
        }
    }

    @Test fun theChipsCountWhatTheWordsFound() {
        val search = LauncherSearch()
        val twoWait = acts + ("faktury" to SessionActivity.APPROVAL_NEEDED)
        draw(393, content = { Launcher(listOf(server), some, twoWait, listOf(remote("claude-alfa-kosikarna"), remote("claude-alfa-jine")), search = search) }) { d ->
            for (chip in listOf("Vše 6", "Čeká 2", "Běží 1", "Hotovo 1")) assertTrue(chip in d.texts, "${d.texts}")
            d.type("košík")
            for (chip in listOf("Vše 2", "Čeká 1", "Běží 0", "Hotovo 0")) assertTrue(chip in d.texts, "$chip: ${d.texts}")
            d.click("Čeká 1")
            d.type("blog")
            assertTrue("Nic neodpovídá „blog“ ve filtru Čeká" in d.texts && "Vše 1" in d.texts, "both left it out: ${d.texts}")
            d.type("neexistuje")
            assertTrue("Vše 0" in d.texts, "${d.texts}")
        }
    }

    @Test fun theCrossOfTheSearchCanBeHitByAFinger() {
        for (font in listOf(1f, 1.6f)) draw(393, font = font, content = { Launcher(tabs = some) }) { d ->
            val words = d.at("Search sessions and servers…")
            d.type("web")
            val cross = d.button("Clear search")
            assertTrue(cross.width >= 36 && cross.height >= 36, "$font: $cross")
            assertTrue(kotlin.math.abs(words.center.y - cross.center.y) <= 1.5f, "$font: the words lie in the middle: $words $cross")
        }
    }

    /** The remote listing also names the tabs' own sessions; its tmux name can match where the tab does not. */
    @Test fun aTabTheSearchLeavesOutDoesNotComeBackAsARemoteSession() = draw(393, content = {
        Launcher(tabs = listOf(idle.copy(tmuxSessionName = "claude-alfa-stare")), remotes = listOf(remote("claude-alfa-stare")), search = LauncherSearch().apply { query = "stare" })
    }) { d -> assertTrue("Nic neodpovídá „stare“" in d.texts && "stare" !in d.texts, "${d.texts}") }

    @Test fun theSearchOutlivesTheScreenAndItsResultsStartAtTheTop() {
        val state = LazyListState(); val search = LauncherSearch()
        var shown by mutableStateOf(true)
        val tabs = (1..40).map { tab("s$it") } + (1..30).map { tab("web$it") }
        draw(393, 600, content = { if (shown) Launcher(tabs = tabs, listState = state, search = search) }) { d ->
            state.scrollToItem(50); d.frames()
            d.type("web")
            assertEquals(0, state.firstVisibleItemIndex)
            state.scrollToItem(12); d.frames()
            shown = false; d.frames(); shown = true; d.frames()
            assertEquals("web" to 12, search.query to state.firstVisibleItemIndex)
        }
        val app = java.io.File("src/commonMain/kotlin/com/clauderemote/ui/App.kt").readText()
        assertTrue("val launcherSearch = remember { LauncherSearch() }" in app && "search = launcherSearch," in app)
    }

    // ---- new session, new server (SEZN-8) ----

    @Test fun thePlusStartsASessionAndServersAreAddedAtTheirHeading() {
        for (servers in listOf(emptyList(), listOf(server))) for (font in listOf(1f, 1.6f)) {
            val did = mutableListOf<String>()
            draw(320, font = font, content = { Launcher(servers, did = did) }) { d ->
                d.assertInside("+ Server")
                d.click("+ Server")
                d.click(if (servers.isEmpty()) "Add server" else "New session")
                assertEquals(listOf("add", "new"), did)
            }
        }
    }

    @Test fun theChoiceOfAServerNamesThemAndPicksOne() {
        val picked = mutableListOf<String>(); var left = 0
        draw(320, 640, font = 1.6f, content = { NewSessionServerSheet((1..12).map { server.copy(id = "$it", name = "uzel-$it") }, { picked += it.id }, { left++ }) }) { d ->
            d.assertInside("uzel-1"); d.click("uzel-2"); d.click("Cancel")
            assertTrue(d.at("Cancel").bottom <= 640, "${d.at("Cancel")}")
            assertEquals(listOf("2") to 1, picked to left)
        }
    }

    /** What App does with a press of "New session" is in LauncherRunsTest. */
    @Test fun aPickedServerClosesTheChoiceAndConnects() {
        val choice = NewSessionChoice(); val connected = mutableListOf<String>(); var added = 0
        fun start(target: NewSessionTarget) = choice.start(target, { added++ }, { connected += it.id })
        draw(393, content = { NewSessionChoiceSheet(choice) { connected += it.id } }) { d ->
            start(NewSessionTarget.AddServer); d.frames()
            assertEquals(1 to emptyList<String>(), added to connected)
            start(NewSessionTarget.Connect(server)); d.frames()
            assertEquals(listOf("a"), connected)
            assertTrue("New session on…" !in d.texts)
            start(NewSessionTarget.Choose(listOf(server, long))); d.frames()
            d.click("Cancel")
            assertTrue("New session on…" !in d.texts && connected.size == 1)
            start(NewSessionTarget.Choose(listOf(server, long))); d.frames()
            d.click(long.name)
            assertEquals(listOf("a", long.id), connected)
            assertTrue("New session on…" !in d.texts, "${d.texts}")
        }
        assertEquals(1, added)
    }

    /** PRUR-13 */
    @Test fun aRestartDoesNotLookLikeAnUpdate() {
        val bar = java.io.File("src/commonMain/kotlin/com/clauderemote/ui/LauncherBar.kt").readText()
        val icons = Regex("""add\(Triple\("([^"]+)", Icons\.Default\.(\w+)\)""").findAll(bar).associate { it.groupValues[1] to it.groupValues[2] }
        assertEquals(hidden.toSet(), icons.keys)
        assertEquals(icons.size, icons.values.toSet().size, "$icons")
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
        // days old: the shown age stays the same for the length of the test
        val since = System.currentTimeMillis() - (3 * 24 * 60 + 30) * 60_000L
        val tabs = listOf(tab("a"), tab("delsi-nazev-slozky-ktery-se-nevejde")).map { it.copy(connectedAt = since) }
        for (w in listOf(320, 1000)) draw(w, density = CRDensity.Dense, content = { Launcher(tabs = tabs, badges = mapOf("a" to "x")) }) { d ->
            val last = d.all("3d0h")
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
