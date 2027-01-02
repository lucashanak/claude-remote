package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.clauderemote.connection.HostKeyMismatchException
import com.clauderemote.connection.HostKeyPins
import com.clauderemote.connection.PinnedHostKey
import com.clauderemote.connection.SshKeyManager
import com.clauderemote.model.*
import com.clauderemote.session.BlockedClose
import com.clauderemote.session.ClaudeMdFile
import com.clauderemote.session.ClaudeMdSave
import com.clauderemote.session.CostCalculator
import com.clauderemote.session.PendingClose
import com.clauderemote.session.PendingClosesState
import com.clauderemote.session.ReconnectInfo
import com.clauderemote.session.RestoreAction
import com.clauderemote.session.SlashCommand
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.JarvisAlert
import com.clauderemote.session.service.JarvisAlertKind
import com.clauderemote.session.service.JarvisFeed
import com.clauderemote.session.service.crp.install.CrdInstallService
import com.clauderemote.session.service.crp.pair.DeviceKeyState
import com.clauderemote.session.service.crp.pair.KeyFail
import com.clauderemote.session.service.crp.pair.PairTexts
import com.clauderemote.session.service.crp.path.CrpPath
import com.clauderemote.session.service.crp.path.NetPathState
import com.clauderemote.session.service.crp.path.NetPathWhy
import com.clauderemote.storage.AccountColorStorage
import com.clauderemote.storage.AppSettings
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.FolderPolicyStorage
import com.clauderemote.ui.components.CRStatus
import com.clauderemote.ui.components.DesktopWindowing
import com.clauderemote.ui.theme.*
import com.clauderemote.util.FileLogger
import com.clauderemote.util.UpdateInfo
import com.clauderemote.voice.assistant.*
import com.clauderemote.voice.conversation.JarvisTalk
import com.clauderemote.voice.conversation.JarvisTalkHost
import com.clauderemote.voice.conversation.TalkPhase
import com.clauderemote.voice.conversation.TalkState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.IRect
import org.jetbrains.skia.Image
import org.jetbrains.skia.Surface
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue
import com.clauderemote.ui.GalleryData as D

/**
 * Pictures of the app's screens for a design review, drawn from invented data. Writes nothing and is skipped unless
 * the environment has CR_SHOTS=<absolute folder>; CR_SHOTS_ONLY=<regex> keeps only the pictures whose name matches:
 *
 *     CR_SHOTS=/tmp/shots gradle :shared:desktopTest --tests '*ScreenGalleryTest'
 *
 * The code runs as the desktop app (`isMobile` is false, floating dialogs in their in-window form), also in the
 * phone-sized pictures. Not a check of how anything looks: it fails only when a picture could not be drawn or is blank.
 */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class ScreenGalleryTest {
    private val dir: File? = System.getenv("CR_SHOTS")?.takeIf { it.isNotBlank() }?.let(::File)
    private val only: Regex? = System.getenv("CR_SHOTS_ONLY")?.takeIf { it.isNotBlank() }?.let(::Regex)
    private val problems = mutableListOf<String>()
    private val rigs = mutableListOf<GalleryRig>()
    private val drawn = AtomicInteger()

    @BeforeTest fun setUp() {
        org.junit.Assume.assumeTrue("screen gallery SKIPPED: set CR_SHOTS=<folder>", dir != null)
        require(dir!!.isAbsolute) { "CR_SHOTS must be an absolute folder" }
        dir.mkdirs()
        DesktopWindowing.inWindowSurfaces = true
    }

    @AfterTest fun tearDown() {
        if (dir == null) return
        DesktopWindowing.inWindowSurfaces = false
        rigs.forEach { it.close() }
        clearRefusals()
        JarvisTalk.host = null
        JarvisTalk.publish(TalkState())
        println("gallery: ${drawn.get()} pictures in $dir")
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    // ---- drawing ----------------------------------------------------------------------------------------------

    /** [trim] cuts the empty rows below the content: for a whole scrolled screen or a single component. */
    private data class Size(val tag: String, val w: Int, val h: Int, val density: Float, val font: Float = 1f, val look: AppearanceState = AppearanceState(), val trim: Boolean = false, val inverted: Boolean = false)

    private val phone = Size("telefon", 393, 852, 2f)
    private val phoneBig = phone.copy(tag = "telefon-pismo16", font = 1.6f)
    private val narrow = Size("uzky", 320, 640, 2f)
    private val desktop = Size("desktop", 1280, 800, 1f)
    private fun Size.glass() = copy(tag = "$tag-glass", look = look.copy(variant = CRVariant.Glass))
    /** "Invert colours", the app's light form (desktop). */
    private fun Size.light() = copy(tag = "$tag-svetly", inverted = true)
    private fun Size.dense() = copy(tag = "$tag-dense", look = look.copy(density = CRDensity.Dense))
    private fun Size.compact() = copy(tag = "$tag-compact", look = look.copy(density = CRDensity.Compact))
    private fun Size.whole(height: Int = 5000) = copy(tag = "$tag-cele", h = height, trim = true)
    /** For a screen with something pinned to its bottom edge, where [whole] finds nothing to cut. */
    private fun Size.tall(height: Int) = copy(tag = "$tag-cele", h = height)
    private fun Size.strip() = copy(h = 2600, trim = true)

    private val basic = listOf(phone, desktop)
    private val sizes = listOf(phone, phoneBig, narrow, desktop)
    private val everything = sizes + listOf(phone.glass(), desktop.glass(), phone.dense(), desktop.dense(), phone.compact(), desktop.compact())
    private val dialogs = listOf(phone, phoneBig, desktop)
    private val strips = listOf(phone.strip(), phoneBig.strip(), narrow.strip(), phone.strip().glass())

    /** ImageComposeScene, plus the semantics of every layer (it hides them since 1.7), so that a menu can be opened by its text. */
    private class Scene(private val w: Int, private val h: Int, density: Density, loop: CoroutineContext, content: @Composable () -> Unit) {
        val owners = mutableListOf<SemanticsOwner>()
        private val platform = object : PlatformContext by PlatformContext.Empty {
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
        private val surface = Surface.makeRasterN32Premul(w, h)
        private val scene = CanvasLayersComposeScene(density, size = IntSize(w, h), coroutineContext = loop, composeSceneContext = object : ComposeSceneContext {
            override val platformContext = platform
        }).also { it.setContent(content) }

        fun render(nanoTime: Long): Image {
            surface.canvas.clear(0)
            scene.render(surface.canvas.asComposeCanvas(), nanoTime)
            return surface.makeImageSnapshot()
        }

        fun close() { scene.close(); surface.close() }
    }

    private class Stage(private val scene: Scene, val frames: suspend (Int) -> Unit) {
        private fun nodes(): List<SemanticsNode> = scene.owners.toList().flatMap { it.getAllSemanticsNodes(mergingEnabled = true) }
        private fun SemanticsNode.says(label: String) =
            config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.contains(label) } ||
                config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.contains(label) }

        /** Presses the first ([last]: the last, so that of a dialog) control whose text or description contains [label]. */
        suspend fun click(label: String, last: Boolean = false) {
            val all = nodes().filter { it.says(label) && it.config.contains(SemanticsActions.OnClick) }
            val n = (if (last) all.lastOrNull() else all.firstOrNull()) ?: error("nothing to click says '$label'")
            n.config[SemanticsActions.OnClick].action!!.invoke()
            frames(12)
        }

        /** Puts [text] into the [index]-th text field. */
        suspend fun type(text: String, index: Int = 0) {
            val n = nodes().filter { it.config.contains(SemanticsActions.SetText) }.getOrNull(index) ?: error("no text field $index")
            n.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(text))
            frames(12)
        }
    }

    private fun shot(
        screen: String, state: String, at: List<Size>, settle: Int = 14,
        act: suspend Stage.() -> Unit = {}, content: @Composable () -> Unit,
    ) = at.forEach { s ->
        val name = "$screen-$state-${s.tag}"
        if (only?.containsMatchIn(name) == false) return@forEach
        try {
            draw(name, s, settle, act, content)
            drawn.incrementAndGet()
        } catch (e: Throwable) {
            problems += "$name: ${e.javaClass.simpleName}: ${e.message?.take(300)} @ ${e.stackTrace.firstOrNull { "clauderemote" in it.className }}"
        }
    }

    private fun draw(name: String, s: Size, settle: Int, act: suspend Stage.() -> Unit, content: @Composable () -> Unit) = runBlocking {
        // One thread for the composition, its effects and the frames, as in the app's event loop.
        val loop = coroutineContext[ContinuationInterceptor]!!
        val scene = Scene((s.w * s.density).toInt(), (s.h * s.density).toInt(), Density(s.density, s.font), loop) {
            CRTheme(s.look) { Box(Modifier.fillMaxSize().then(if (s.inverted) Modifier.invertedColors() else Modifier).background(CRTheme.colors.bg)) { content() } } // as in App.kt
        }
        try {
            var time = 0L
            // 100 ms of animation per frame; the short real pause lets the reads on other threads come back.
            val frames: suspend (Int) -> Unit = { n -> repeat(n) { time += 100_000_000L; scene.render(time).close(); delay(8) } }
            frames(settle)
            Stage(scene, frames).act()
            val image = scene.render(time + 100_000_000L)
            save(name, image, s.trim, (16 * s.density).toInt())
            image.close()
        } finally {
            scene.close()
        }
    }

    private fun save(name: String, image: Image, trim: Boolean, margin: Int) {
        val all = Bitmap.makeFromImage(image)
        val pixels = all.readPixels()!!
        val row = all.rowBytes
        fun same(y: Int, of: Int) = (0 until row).all { pixels[y * row + it] == pixels[of * row + it] }
        val last = all.height - 1
        val contentEnd = (last downTo 0).firstOrNull { !same(it, last) }
        val firstPixel = pixels.copyOf(4)
        check((0 until pixels.size step 4).any { i -> (0..3).any { pixels[i + it] != firstPixel[it] } }) { "blank picture" }
        val out = if (trim && contentEnd != null && contentEnd + margin < last) Bitmap().also { check(all.extractSubset(it, IRect.makeLTRB(0, 0, all.width, contentEnd + margin))) } else all
        if (trim && out === all) problems += "$name: taller than the canvas, cut"
        val png = Image.makeFromBitmap(out)
        File(dir, "$name.png").writeBytes(png.encodeToData()!!.bytes)
        png.close(); if (out !== all) out.close(); all.close()
    }

    private fun rig(
        servers: List<SshServer> = D.servers, answers: Answers = Answers.OK, accounts: List<ClaudeAccount> = D.accounts,
    ) = GalleryRig(servers, answers, accounts).also { rigs += it }

    private fun settings() = AppSettings(FakeKeyValueStore())
    private val colors = AccountColorStorage(FakeKeyValueStore())
    private fun tags(tabs: List<ClaudeSession>) = buildAccountTags(D.accounts, tabs) { s -> colors.assign(s).mapValues { it.value.color } }

    /** Several states of one component under each other, each with a caption. */
    @Composable
    private fun States(vararg states: Pair<String, @Composable () -> Unit>) {
        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            states.forEach { (caption, body) ->
                Column(Modifier.fillMaxWidth()) {
                    Text("‹ $caption ›", style = CRType.monoTiny, color = Color(0xFFFF00FF), modifier = Modifier.padding(horizontal = 4.dp))
                    body()
                }
            }
        }
    }

    @Test fun lock() {
        @Composable fun lock(problem: String?, open: Boolean) = LockScreen(AppearanceState(), problem, open, {}, {})
        shot("zamek", "chyba", listOf(phone, phoneBig)) { lock("Příliš mnoho pokusů. Zkus to později.", false) }
        shot("zamek", "bez-zamku", listOf(phone, phoneBig)) { lock(null, true) }
        shot("zamek", "vypnout", listOf(phone), act = { click("Vypnout zámek") }) { lock(null, true) }
    }

    // ---- launcher, drawer, history ------------------------------------------------------------------------------

    @Composable
    private fun Launcher(
        servers: List<SshServer>, tabs: List<ClaudeSession>, activities: Map<String, SessionActivity>, remotes: List<RemoteSession>,
        loading: Boolean = false, health: Map<String, ServerHealth> = emptyMap(), closed: RecentlyClosedUi? = null, priorities: Map<String, Set<String>> = emptyMap(),
        silent: List<String> = emptyList(), filter: SessionFilter = SessionFilter.All, voiceTasks: (@Composable () -> Unit)? = null,
    ) = LauncherScreen(
        voiceTasks = voiceTasks, voiceButton = voiceTasks != null,
        search = androidx.compose.runtime.remember { LauncherSearch().also { it.filter = filter } }, onNewSession = {},
        servers = servers, activeSessions = tabs, sessionActivities = activities, remoteSessions = remotes, remoteSessionsLoading = loading,
        onRefreshRemote = {}, onConnectAll = {}, onSwitchModelAll = {}, onSwitchEffortAll = {}, onRestartAllSessions = {}, onAttachRemote = {},
        onConnectServer = {}, onQuickConnect = {}, onAddServer = {}, onEditServer = {}, onDuplicateServer = {}, onDeleteServer = {},
        onToggleFavorite = {}, onResumeSession = {}, onSessionLongPress = {}, onServerLongPress = {}, onSettings = {}, onHistory = {}, onVelin = {},
        onJarvis = {}, onUsageDashboard = {}, onCheckUpdate = {}, serverHealth = health, silentServers = silent,
        sessionBadges = tabs.getOrNull(2)?.let { mapOf(it.id to "od Jarvise") } ?: emptyMap(),
        recentlyClosed = closed?.let { ui -> { Closed(ui, expanded = false) } }, priorities = priorities, onTogglePriority = { _, _ -> },
    )

    private val healthy = mapOf(D.atlas.id to ServerHealth.ONLINE, D.borealis.id to ServerHealth.CHECKING, D.longServer.id to ServerHealth.OFFLINE)

    @Test fun launcher() {
        shot("launcher", "prazdny", basic + phoneBig) { Launcher(emptyList(), emptyList(), emptyMap(), emptyList()) }
        shot("launcher", "bezservju", listOf(phone)) { Launcher(D.servers, emptyList(), emptyMap(), emptyList(), health = healthy) }
        val normal: @Composable () -> Unit = { Launcher(D.servers, D.sessions, D.activities, D.remotes, health = healthy, closed = RecentlyClosedUi(D.closedEntries, loaded = true), priorities = D.priorities) }
        shot("launcher", "bezny", everything + phone.tall(1480), content = normal)
        shot("launcher", "plny", listOf(phone, phoneBig, narrow, desktop, phone.dense(), desktop.dense(), phone.tall(5660), phone.dense().tall(3090))) {
            Launcher(D.manyServers, D.manySessions, D.manyActivities, D.manyRemotes, health = healthy, closed = RecentlyClosedUi(D.closedEntries, loaded = true), priorities = D.manyPriorities)
        }
        shot("launcher", "nacitani", basic) { Launcher(D.servers, emptyList(), emptyMap(), emptyList(), loading = true, health = D.servers.associate { it.id to ServerHealth.CHECKING }) }
        shot("launcher", "odpojeno", basic) {
            Launcher(D.servers, D.sessions.map { it.copy(status = SessionStatus.DISCONNECTED) }, D.sessions.associate { it.id to SessionActivity.DISCONNECTED }, emptyList(), health = D.servers.associate { it.id to ServerHealth.OFFLINE })
        }
        shot("launcher", "menu-modelu", listOf(phone), act = { click("More"); click("Switch model") }, content = normal)
        shot("launcher", "menu-effortu", listOf(phone), act = { click("More"); click("Switch effort") }, content = normal)
        shot("launcher", "menu-dalsi", sizes, act = { click("More") }, content = normal)
        shot("launcher", "prepnout-vse", dialogs, act = { click("More"); click("Switch model"); click("Switch all to") }, content = normal)
        val full: @Composable () -> Unit = {
            Launcher(D.manyServers, D.manySessions, D.manyActivities, D.manyRemotes, health = healthy, closed = RecentlyClosedUi(D.closedEntries, loaded = true), priorities = D.manyPriorities)
        }
        shot("launcher", "hledani", sizes + phone.dense() + desktop.dense(), act = { type("web") }, content = full)
        shot("launcher", "hledani-server", listOf(phone), act = { type("uzel") }, content = full)
        shot("launcher", "hledani-nenalezeno", basic, act = { type("neexistuje") }) { Launcher(D.servers, D.sessions, D.activities, D.remotes, silent = listOf(D.borealis.name)) }
        shot("launcher", "filtr-hotovo", listOf(phone, narrow, desktop)) {
            Launcher(D.manyServers, D.manySessions, D.manyActivities, D.manyRemotes, health = healthy, priorities = D.manyPriorities, filter = SessionFilter.Done)
        }
        shot("nova-session", "vyber-serveru", sizes) { full(); NewSessionServerSheet((newSessionTarget(D.manyServers, null) as NewSessionTarget.Choose).servers, {}, {}) }
        shot("launcher", "server-neodpovedel", listOf(phone)) { Launcher(D.servers, D.sessions, D.activities, D.remotes, health = healthy, silent = listOf(D.borealis.name)) }
    }

    // "Smazat server" is App's dialog now (it is not drawn here); these are the other dialogs App shows over its screens.
    @Test fun appDialogs() {
        shot("app", "export-serveru", dialogs, act = { click("With passwords and keys") }) { ExportServersDialog(true, {}, {}) }
        shot("app", "chyba", listOf(phone, desktop)) { AppErrorDialog(AppError("Přejmenování neproběhlo", "Jméno je obsazené, nebo server neodpověděl."), {}) }
    }

    @Composable
    private fun Drawer(
        tabs: List<ClaudeSession>, activities: Map<String, SessionActivity>, remotes: List<RemoteSession>, active: String = "",
        collapsed: Set<String> = emptySet(), priorities: Map<String, Set<String>> = emptyMap(), behind: @Composable () -> Unit = {},
    ) {
        behind()
        SessionDrawer(
            open = true, sessions = tabs, activities = activities, activeId = active, remoteSessions = remotes + D.listed(tabs), onAttachRemote = {},
            onLongPressSession = {}, onLogin = {}, collapsedGroups = collapsed, onToggleGroup = {}, onSetCollapsedGroups = {},
            accountTags = tags(tabs), fableSessionIds = tabs.filter { it.model == ClaudeModel.FABLE }.map { it.id }.toSet(),
            priorities = priorities, onTogglePriority = { _, _ -> }, onRefresh = {},
        )
    }

    @Test fun drawer() {
        shot("drawer", "bezny", everything) { Drawer(D.sessions, D.activities, D.remotes, "s1", priorities = D.priorities) }
        shot("drawer", "plny", listOf(phone, phoneBig, narrow, desktop, phone.dense(), phone.tall(3240))) { Drawer(D.manySessions, D.manyActivities, D.manyRemotes, "m0", priorities = D.manyPriorities) }
        shot("drawer", "sbaleny", listOf(phone)) {
            val keys = D.manySessions.map { SessionGrouping.groupKey(it.server.id, it.folder.substringAfterLast('/').lowercase()) }.toSet()
            Drawer(D.manySessions, D.manyActivities, D.manyRemotes, "m0", keys)
        }
        shot("drawer", "prazdny", basic) { Drawer(emptyList(), emptyMap(), emptyList()) }
        shot("drawer", "nikdo-neceka", listOf(phone), act = { click("Čeká"); frames(60) }) { // the filter stays, the last one waiting has gone
            val waits = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(D.activities) }
            androidx.compose.runtime.LaunchedEffect(Unit) { delay(300); waits.value = emptyMap() }
            Drawer(D.sessions, waits.value, D.remotes, "s1")
        }
        shot("drawer", "nenalezeno", listOf(phone), act = { type("neexistuje") }) { Drawer(D.sessions, D.activities, D.remotes, "s1") }
    }

    @Composable
    private fun Closed(ui: RecentlyClosedUi, expanded: Boolean, compact: Boolean = false, showEmpty: Boolean = false, restoring: Set<String> = emptySet()) =
        RecentlyClosedSection(ui, D.OWN, D.now / 1000, expanded, onToggle = {}, restoring = restoring, onRestore = {}, onRetry = {}, onHistory = {}, showEmpty = showEmpty, compact = compact)

    @Test fun recentlyClosed() {
        val full = RecentlyClosedUi(D.closedEntries, loaded = true)
        fun states(compact: Boolean): @Composable () -> Unit = {
            States(
                "sbaleno" to { Closed(full, false, compact) },
                "rozbaleno, první se obnovuje" to { Closed(full, true, compact, restoring = setOf(D.closedEntries[0].key)) },
                "načítá se" to { Closed(RecentlyClosedUi(loading = true), true, compact, showEmpty = true) },
                "server neodpověděl" to { Closed(RecentlyClosedUi(D.closedEntries.take(1), failedServers = listOf("borealis"), loaded = true, partial = true), true, compact) },
                "prázdné" to { Closed(RecentlyClosedUi(loaded = true), true, compact, showEmpty = true) },
            )
        }
        shot("nedavno-zavrene", "stavy", strips, content = states(false))
        shot("nedavno-zavrene", "stavy-panel", listOf(Size("panel220", 220, 2600, 2f, trim = true)), content = states(true))
        val e = D.closedEntries[0]
        listOf(
            "jmeno-obsazene" to RestoreAction.OfferName("claude-atlas-eshop-yolo--doprava-2"), "uz-bezi" to RestoreAction.GoTo("claude-server-eshop-yolo--doprava"),
            "bez-transkriptu" to RestoreAction.OfferCandidate("22222222-2222-4222-8222-222222222222"), "zprava" to RestoreAction.Message("Obnova selhala", "Obnova „doprava“ selhala (timeout)."),
            "prihlaseni" to RestoreAction.OpenTab(true),
        ).forEach { (state, action) ->
            shot("obnova-dialog", state, if (state == "bez-transkriptu") dialogs + narrow else basic) { RestoreOutcomeDialog(RestoreOutcome(e, action), {}, { _, _ -> }, { _, _ -> }, {}, { _, _ -> }) }
        }
    }

    @Test fun history() {
        @Composable fun screen(list: List<ClaudeHistorySession>, loading: Boolean = false, closed: RecentlyClosedUi? = null, failed: List<String> = emptyList()) =
            HistoryScreen(list, loading, setOf("h1", "hm2"), totalCount = if (list.size > 20) 412 else list.size, {}, {}, {}, {}, recentlyClosed = closed?.let { u -> { Closed(u, true, showEmpty = true) } }, failedServers = failed)
        shot("historie", "bezny", everything) { screen(D.history, closed = RecentlyClosedUi(D.closedEntries.take(2), loaded = true)) }
        shot("historie", "plny", sizes) { screen(D.manyHistory) }
        shot("historie", "prazdny", basic) { screen(emptyList(), closed = RecentlyClosedUi(loaded = true)) }
        shot("historie", "nacitani", basic) { screen(emptyList(), loading = true) }
        shot("historie", "obnovuje", listOf(phone)) { screen(D.history, loading = true) }
        shot("historie", "nenactene", listOf(phone)) { screen(D.history, failed = listOf(D.borealis.name)) }
    }

    // ---- connect, server editing ----------------------------------------------------------------------------------

    @Composable
    private fun Connect(
        server: SshServer, tmux: List<TmuxSession>, listing: Boolean = false, failed: String? = null,
        accounts: List<ClaudeAccount> = D.accounts, scan: suspend (String) -> RemoteDirTree? = { D.dirTree },
    ) = ConnectScreen(
        server, tmux, listing, emptySet(), settings(), {}, onKillTmux = {}, onScanFolders = scan, onLoadAccounts = { accounts },
        folderPolicyStorage = FolderPolicyStorage(FakeKeyValueStore()), listingFailed = failed, onRetryListing = {}, onLaunch = { _, _, _, _, _, _, _ -> },
    )

    @Test fun connect() {
        val some = D.remotes.map { it.tmuxSession } + TmuxSession(D.sessions[0].tmuxSessionName, 1, true, "0")
        shot("pripojit", "bezny", everything + phone.tall(1500)) { Connect(D.atlas, some) }
        shot("pripojit", "plny", sizes + phone.tall(3000)) { Connect(D.longServer, D.manyRemotes.map { it.tmuxSession } + D.manySessions.map { TmuxSession(it.tmuxSessionName, 1, it.id == "m1", "0") }) }
        shot("pripojit", "prazdny", basic) { Connect(D.borealis, emptyList(), accounts = emptyList()) }
        shot("pripojit", "nacitani", basic) { Connect(D.atlas, emptyList(), listing = true, accounts = emptyList()) }
        shot("pripojit", "bezici-session", basic + phoneBig, act = { click(tmuxRowLabel(some[0].name, D.atlas.name)) }) { Connect(D.atlas, some) }
        shot("pripojit", "ukoncit", basic, act = { click("Kill") }) { Connect(D.atlas, some) }
        shot("pripojit", "chyba", basic + phoneBig) { Connect(D.atlas, emptyList(), failed = "server neodpověděl do 10 s", accounts = emptyList(), scan = { null }) }
    }

    @Test fun pathPicker() {
        @Composable fun picker(tree: RemoteDirTree, loading: Boolean = false, failed: Boolean = false) = RemotePathPicker(
            "~/projekty", tree, loading, D.atlas.recentFolders, 1, { failed }, {}, {}, {}, {},
        )
        shot("vyber-slozky", "bezny", sizes + phone.glass()) { picker(D.dirTree) }
        shot("vyber-slozky", "plny", sizes) { picker(D.longTree) }
        shot("vyber-slozky", "nacitani", listOf(phone)) { picker(RemoteDirTree.empty("~"), loading = true) }
        shot("vyber-slozky", "chyba", basic) { picker(RemoteDirTree.empty("~"), failed = true) }
        shot("vyber-slozky", "nenalezeno", listOf(phone), act = { type("neexistuje") }) { picker(D.dirTree) }
    }

    private fun clearRefusals() { GalleryRig.flow<List<HostKeyMismatchException>>(HostKeyPins.refusals).value = emptyList() }
    private val refusal = HostKeyMismatchException(
        D.atlas.id, "atlas", "atlas.example.net:22", PinnedHostKey("ssh-ed25519", "AAAAC3NzaC1lZDI1NTE5"), PinnedHostKey("ssh-ed25519", "AAAAC3NzaC1lZDI1NTE2"),
    )

    @Test fun serverEdit() {
        val advanced: suspend Stage.() -> Unit = { click("Advanced") }
        shot("server-dialog", "novy", sizes) { ServerEditDialog(null, {}, {}, onPickKeyFile = {}) }
        shot("server-dialog", "upravit", sizes + phone.glass() + phone.tall(1500)) { ServerEditDialog(D.atlas, {}, {}, onPickKeyFile = {}, onDelete = {}, onManageAccounts = {}, onDirectConnection = {}) }
        shot("server-dialog", "pokrocile", listOf(phone.tall(1500), desktop), act = advanced) { ServerEditDialog(D.atlas, {}, {}, onPickKeyFile = {}, onDelete = {}, onManageAccounts = {}) }
        shot("server-dialog", "dlouhe", sizes) { ServerEditDialog(D.longServer, {}, {}, onPickKeyFile = {}, onDelete = {}, onManageAccounts = {}) }
        GalleryRig.flow<List<HostKeyMismatchException>>(HostKeyPins.refusals).value = listOf(refusal)
        shot("server-dialog", "zmeneny-klic", dialogs) { ServerEditDialog(D.atlas, {}, {}, onPickKeyFile = {}, onDelete = {}) }
        shot("server-dialog", "ulozit-klic", listOf(phone), act = { click("Trust new key") }) { ServerEditDialog(D.atlas, {}, {}, onPickKeyFile = {}, onDelete = {}) }
        shot("host-key-banner", "nad-launcherem", dialogs) {
            HostKeyBannerColumn({}) { Box(Modifier.fillMaxSize()) { Launcher(D.servers, D.sessions, D.activities, D.remotes, health = healthy) } }
        }
        clearRefusals()
    }

    // ---- settings, accounts, usage, log -----------------------------------------------------------------------------

    @Test fun settingsScreen() {
        val keys = SshKeyManager(FakeKeyValueStore()).apply { generateKey("notebook", "rsa", 2048); generateKey("velmi-dlouhy-nazev-klice-pro-produkcni-server", "rsa", 2048) }
        val rig = rig()
        val jarvisTab = D.session("sj", D.atlas, "~/jarvis", "jarvis").copy(tmuxSessionName = com.clauderemote.session.QuickAccess.JARVIS_TMUX_NAME)
        val crd = CrdInstallService({ _, _, _, _ -> null })
        @Composable fun screen(servers: List<SshServer>, keyManager: SshKeyManager, look: AppearanceState = CRTheme.let { AppearanceState(it.variant, it.density) }) {
            val s = settings()
            val named = servers.map { it.id to it.name }
            SettingsScreen(
                s, "1.0.700", {}, onCheckUpdate = {}, onExportServers = {}, onImportServers = {}, onViewLog = {}, onTestNotification = {}, sshKeyManager = keyManager,
                appearance = look, onAppearanceChange = {}, notificationsBlocked = { true }, hookServers = named,
                jarvisAccounts = { JarvisAccountsCard(rig.orch, listOf(jarvisTab)) }, crdServers = { CrdServersBlock(named, crd, s) {} },
            )
        }
        shot("nastaveni", "bezny", everything) { screen(D.servers, keys) }
        shot("nastaveni", "bezny", listOf(phone.whole(9000), phoneBig.whole(14000).copy(density = 1.5f), narrow.whole(9000), desktop.whole(7000), phone.glass().whole(9000).whole(9000)), settle = 40) { screen(D.servers, keys) }
        shot("nastaveni", "prazdny", listOf(phone.whole(9000)), settle = 40) { screen(emptyList(), SshKeyManager(FakeKeyValueStore())) }
        shot("nastaveni", "novy-klic", listOf(phone), act = { click("Generate key") }) { screen(D.servers, keys) }
        shot("nastaveni", "hooky-potvrzeni", listOf(phone), act = { click("Install hooks on server") }) { screen(D.servers, keys) }
    }

    /** Direct connections: the rig has the real service over a server in memory. */
    @Test fun directConnectionScreen() {
        val at = listOf(phone.whole(4000), desktop.whole(3000)); val asked = basic; val phoneOnly = listOf(phone.whole(4000))
        val made = ArrayList<NetScreenRig>()
        fun state(name: String, sizes: List<Size> = at, act: suspend Stage.(NetScreenRig) -> Unit = {}, prepare: suspend NetScreenRig.() -> Unit) = sizes.forEach { size ->
            CommFlags.resetForTest()
            val r = NetScreenRig().also { made += it; it.flags() }
            runBlocking { r.prepare() }
            shot("prime", name, listOf(size), settle = 30, act = { act(r) }) { NetDevicesScreen(r.server, r.service, r.commands, {}, { "ssh-ed25519" }, { "Pixel" }) }
        }
        val old = NetScreenRig.OLD
        try {
            state("bez-klice") { savedSsh = null }
            state("porovnani") { }
            state("porovnani-ne", act = { click(PairTexts.COMPARED_NO) }) { }
            state("zavreno") { net.isSetUp = false; compared() }
            state("zavreno-bez-priznaku") { flags(net = false); net.isSetUp = false; compared() }
            state("zavreno-bez-crd", phoneOnly) { flags(net = false, crd = false); net.isSetUp = false; compared() }
            state("otevrit", asked, { click("Open the entry") }) { net.isSetUp = false; compared() }
            state("otevrit-tailscale", asked, { type("100.64.0.7:8443"); click("Open the entry") }) { net.isSetUp = false; compared() }
            state("loopback", phoneOnly, { type("127.0.0.1:8443") }) { net.isSetUp = false; compared() }
            state("otevreno-ceka", act = { click("Open the entry"); click("Open", last = true) }) { net.isSetUp = false; compared() }
            state("nahradit", asked, { click("Pair this device") }) { net.devices += old.copy(dev = dev); compared() }
            state("novy-klic", asked, { click("Pair this device") }) { keys.state = DeviceKeyState.Failed(KeyFail.RIGHTS); compared() }
            state("paruje", act = { click("Pair this device") }) { compared(); net.before = { if (net.sent.last().startsWith("pair")) awaitCancellation() } }
            state("sparovano-primo") { net.devices += old; paired(); path.value = NetPathState(CrpPath.DIRECT, NetPathWhy.DIRECT, 0) }
            state("sparovano-ceka", phoneOnly) { paired(); why(NetPathWhy.WAITS) }
            state("sparovano-bez-priznaku", phoneOnly) { paired(); flags(net = false) }
            state("vypnuto-zde", phoneOnly, { click("Use the direct connection") }) { paired(); why(NetPathWhy.NOT_PAIRED) }
            state("neprijima") { paired(); net.devices.clear(); why(NetPathWhy.TURNED_AWAY) }
            state("cizi-stroj") { paired(); why(NetPathWhy.OTHER_KEY) }
            state("jiny-klic", phoneOnly) { paired(); net.pin = "d6".repeat(32); why(NetPathWhy.OTHER_KEY) }
            for (w in listOf(NetPathWhy.UNREACHABLE, NetPathWhy.FELL)) state("duvod-${w.wire}", phoneOnly) { paired(); why(w) }
            state("nelze-precist") { paired(); listed { it.replace("ENTRY ready", "ENTRY closed devices").replace("devices=ok", "devices=bad") } }
            state("neznamo", act = { click("Close the entry"); frames(700) }) { net.devices += old; paired(); net.answer = { _, cmd -> if (cmd == "list") null else "" } }
            suspend fun NetScreenRig.listedOnce() { net.devices += old; paired(); commands.refresh(id); while (!commands.state(id).fresh) kotlinx.coroutines.delay(5) }
            state("cte-znovu") { listedOnce(); net.before = { awaitCancellation() } }
            state("obnova-selhala") { listedOnce(); net.answer = { _, _ -> "" } }
            state("sparovano-prechazi", act = { click("Pair this device"); frames(3) }) { net.devices += old; compared() }
            state("ceka-bez-priznaku", phoneOnly) { flags(net = false); compared() }
            state("zustava-zavreno", act = { click("Open the entry"); click("Open", last = true) }) {
                net.devices += old; net.switch = "0123456789abcdef"; compared()
                net.answer = { _, cmd -> if (cmd.startsWith("on ")) { listed { it.replace("ENTRY ready", "ENTRY closed crd.off") } }; null }
            }
            state("otevira-se", act = { click("Open the entry"); click("Open", last = true) }) {
                net.isSetUp = false; compared(); net.before = { if (net.sent.last().startsWith("on ")) awaitCancellation() }
            }
            state("odebrat", asked, { click("Remove") }) { net.devices += old; paired() }
            state("odebrano", act = { click("Remove"); click("Remove", last = true) }) { net.devices += old; paired() }
            state("ztracene", phoneOnly, { click("Lost a device?") }) { paired() }
            state("reset", asked, { click("Reset direct connections") }) { paired() }
            state("po-resetu", act = { click("Reset direct connections"); click("Reset", last = true) }) { paired() }
            state("bez-ssh", phoneOnly) { paired(); net.answer = { _, _ -> "" }; listed { "" } }
            state("nepodporuje", phoneOnly) { compared(); keys.state = DeviceKeyState.Unsupported; why(NetPathWhy.UNSUPPORTED) }
            state("velke-pismo", listOf(phoneBig.whole(6000), narrow.whole(5000))) { net.devices += old.copy(name = "A tablet with quite a long name of its own in the kitchen"); paired() }
        } finally {
            made.forEach { it.close() }; CommFlags.resetForTest()
        }
    }

    @Test fun accountsScreen() {
        fun policies() = FolderPolicyStorage(FakeKeyValueStore()).apply {
            set(D.atlas.id, "~/projekty/eshop", FolderPolicy("petr-example.org", setOf("petr-example.org", "default")))
            set(D.atlas.id, D.longServer.defaultFolder, FolderPolicy(null, setOf(D.third.slug)))
        }
        fun screen(rig: GalleryRig, servers: List<SshServer>, storage: FolderPolicyStorage): @Composable () -> Unit = {
            AccountsScreen(colors, settings(), servers, null, rig.orch, storage, {}, {})
        }
        val ok = rig()
        shot("ucty", "bezny", everything + phone.whole(3500), settle = 40, content = screen(ok, D.servers, policies()))
        shot("ucty", "pridat", dialogs, settle = 40, act = { click("+ Add account") }, content = screen(ok, D.servers, policies()))
        shot("ucty", "odebrat", basic, settle = 40, act = { click("Remove") }, content = screen(ok, D.servers, policies()))
        shot("ucty", "bez-serveru", listOf(phone), content = screen(ok, emptyList(), policies()))
        shot("ucty", "chyba", basic, settle = 40, content = screen(rig(answers = Answers.FAIL), D.servers, policies()))
        shot("ucty", "nacitani", listOf(phone), content = screen(rig(answers = Answers.PENDING), D.servers, policies()))
    }

    @Test fun accountDialogs() {
        val url = "https://claude.example.com/oauth/authorize?client_id=00000000&scope=user&state=" + "abc123".repeat(12)
        shot("ucet-dialog", "prihlaseni", dialogs) { AccountLoginDialog(url, {}, {}, {}) }
        shot("ucet-dialog", "ceka-na-odkaz", basic) { AccountLoginPendingDialog(false, {}) }
        shot("ucet-dialog", "vyprselo", basic) { AccountLoginPendingDialog(true, {}) }
        shot("ucet-dialog", "obnova-nezacala", dialogs) { AccountLoginPendingDialog(true, {}, isNew = false, onRetry = {}) }
        shot("ucet-dialog", "kod-neprosel", dialogs, act = { type("abc-123") }) { AccountLoginDialog(url, {}, {}, {}, error = "Sign-in not confirmed yet. Check the code and enter it again.") }
        shot("ucet-dialog", "odebrat-dlouhy", dialogs) { RemoveAccountConfirmDialog(D.third, {}, {}) }
        shot("ucet-dialog", "prepnout", dialogs + narrow) { SwitchAccountDialog(D.accounts, D.second.slug, FolderPolicy("default", setOf("default", D.second.slug)), {}, {}) }
        val limits = AccountUsageSource("s1", { slug ->
            when (slug) {
                null -> listOf(UsageBucket("five_hour", 42, 135), UsageBucket("seven_day", 71, 3_000), UsageBucket("seven_day_fable", 100, 3_000))
                D.second.slug -> listOf(UsageBucket("five_hour", 8, 20), UsageBucket("seven_day", 93, 700))
                else -> emptyList()
            }
        }, { it != D.third.slug })
        shot("ucet-dialog", "prepnout-vyuziti", dialogs + narrow) { SwitchAccountDialog(D.accounts, D.second.slug, FolderPolicy("default", setOf("default", D.second.slug)), {}, {}, limits) }
        shot("ucet-dialog", "pridat-kolize", listOf(phone), act = { type("petr@example.org") }) { AddAccountDialog(setOf("petr-example.org", "petr@example.org"), {}, {}) }
    }

    @Test fun accountUsage() {
        fun screen(rig: GalleryRig, target: ClaudeSession?): @Composable () -> Unit = {
            AccountUsageScreen(D.servers, rig.orch, colors, {}, {}, {}, resetTarget = { _, _ -> target }, onUseReset = { _, _ -> null })
        }
        val ok = rig()
        shot("usage-ucty", "bezny", everything + phone.whole(4000), settle = 60, content = screen(ok, D.sessions[1]))
        shot("usage-ucty", "reset-dialog", dialogs, settle = 60, act = { click("Použít reset") }, content = screen(ok, D.sessions[1]))
        shot("usage-ucty", "reset-bez-session", listOf(phone), settle = 60, act = { click("Použít reset") }, content = screen(ok, null))
        shot("usage-ucty", "prazdny", basic, settle = 40, content = screen(rig(answers = Answers.EMPTY), null))
        shot("usage-ucty", "nacitani", listOf(phone), content = screen(rig(answers = Answers.PENDING), null))
    }

    @Test fun usageDashboard() {
        val reading = CostCalculator.TokenReading(CostCalculator.UsageTokens(1_234_567, 345_678, 9_876_543, 123_456_789, "opus"), D.now - 90_000)
        @Composable fun screen(tabs: List<ClaudeSession>, act: Map<String, SessionActivity>, r: CostCalculator.TokenReading?, loading: Boolean = false) = UsageDashboardScreen(
            tabs, act, tabs.withIndex().associate { (i, s) -> s.id to (i * 23) % 101 }, 42.takeIf { r != null }, 91.takeIf { r != null }, r, loading, {},
            onBack = {}, accountLabel = D.second.label,
        )
        shot("usage-session", "bezny", everything + phone.whole(3000)) { screen(D.sessions, D.activities, reading) }
        shot("usage-session", "plny", listOf(phone.whole(6000), desktop)) { screen(D.manySessions, D.manyActivities, reading) }
        shot("usage-session", "prazdny", basic) { screen(emptyList(), emptyMap(), null) }
        shot("usage-session", "nacitani", listOf(phone)) { screen(D.sessions, D.activities, null, loading = true) }
    }

    @Test fun logViewer() {
        val tmp = File(System.getProperty("user.home"), "gallery-log").apply { mkdirs() } // the test sandbox's own home
        shot("log", "prazdny", listOf(phone)) { LogViewerScreen({}, {}) }
        FileLogger.init(tmp, "1.0.700")
        repeat(60) { FileLogger.log("SshManager", "atlas: channel ${it + 1} opened in ${20 + it * 3} ms, 4 of 10 in use, exec transport up, keepalive 60 s") }
        FileLogger.error("SessionOrchestrator", "borealis: connection refused (attempt 3)")
        shot("log", "bezny", sizes) { LogViewerScreen({}, {}) }
    }

    // ---- Velín and Jarvis ---------------------------------------------------------------------------------------

    private fun alert(i: Int, kind: JarvisAlertKind, text: String, tmux: String?) = JarvisAlert("a$i", kind, D.now, D.now - i * 400_000L, text, tmux, D.atlas.id)
    private val feed = JarvisFeed(
        alive = true, heartbeatAtMs = D.now, serverId = D.atlas.id,
        pending = listOf(
            alert(1, JarvisAlertKind.BLOCK, "košík čeká na povolení: smazat složku dist.", D.sessions[0].tmuxSessionName),
            alert(2, JarvisAlertKind.JSAY, "Faktury jsou hotové, export má 214 řádků a součty sedí. Zítra ráno pustím kontrolu znovu, protože účetní ještě posílá dvě opravy z minulého měsíce.", D.sessions[2].tmuxSessionName),
            alert(3, JarvisAlertKind.DONE, "Zavřel jsem mapy.", "claude-atlas-mapy-yolo"),
            alert(4, JarvisAlertKind.INCIDENT, "Během minuty skončilo 5 sessions.", null),
        ),
    )

    private fun velin(answers: Answers, tabs: List<ClaudeSession>, act: Map<String, SessionActivity>, remotes: List<RemoteSession>, tab: VelinTab, f: JarvisFeed, offer: Boolean = false, loading: Boolean = false, voiceTasks: (@Composable () -> Unit)? = null): @Composable () -> Unit {
        val r = rig(answers = answers)
        r.show(tabs, act)
        GalleryRig.flow<JarvisFeed>(r.orch.jarvisAlerts.state).value = f
        GalleryRig.flow<Map<String, List<UsageBucket>>>(r.orch.usageBuckets).value = mapOf(
            D.atlas.id to listOf(UsageBucket("five_hour", 42, 95), UsageBucket("seven_day", 71, 4000)),
            "${D.atlas.id}#${D.second.slug}" to listOf(UsageBucket("five_hour", 97, 12), UsageBucket("seven_day", 18, 4000)),
        )
        val replies = VelinReplies(CoroutineScope(Dispatchers.Unconfined))
        return {
            VelinScreen(tabs, remotes, loading, r.orch, tags(tabs), {}, {}, {}, {}, {}, onStartOffer = if (offer) ({ _ -> }) else null, onJarvis = {}, initialTab = tab, replies = replies, voiceTasks = voiceTasks)
        }
    }

    @Test fun velinOverview() {
        shot("velin-prehled", "bezny", everything + phone.whole(4000), content = velin(Answers.OK, D.sessions, D.activities, D.remotes, VelinTab.PREHLED, feed, offer = true))
        shot("velin-prehled", "plny", sizes + phone.whole(9000), content = velin(Answers.OK, D.manySessions, D.manyActivities, D.manyRemotes, VelinTab.PREHLED, feed))
        shot("velin-prehled", "prazdny", basic, content = velin(Answers.EMPTY, emptyList(), emptyMap(), emptyList(), VelinTab.PREHLED, JarvisFeed()))
        shot("velin-prehled", "nacitani", listOf(phone), content = velin(Answers.EMPTY, emptyList(), emptyMap(), emptyList(), VelinTab.PREHLED, JarvisFeed(), loading = true))
    }

    @Test fun velinInbox() {
        shot("velin-ceka", "bezny", everything, content = velin(Answers.OK, D.sessions, D.activities, D.remotes, VelinTab.CEKA, feed))
        shot("velin-ceka", "plny", sizes, content = velin(Answers.OK, D.manySessions, D.manyActivities, emptyList(), VelinTab.CEKA, feed))
        shot("velin-ceka", "prazdny", basic, content = velin(Answers.OK, emptyList(), emptyMap(), emptyList(), VelinTab.CEKA, feed))
    }

    @Test fun velinTasks() {
        val ok = velin(Answers.OK, D.sessions, D.activities, D.remotes, VelinTab.UKOLY, feed)
        shot("velin-ukoly", "bezny", everything, settle = 50, content = ok)
        shot("velin-ukoly", "rozbaleny", basic, settle = 50, act = { click("Opravit ztrátu košíku"); frames(40) }, content = ok)
        shot("velin-ukoly", "prazdny", listOf(phone), settle = 50, content = velin(Answers.EMPTY, D.sessions, D.activities, D.remotes, VelinTab.UKOLY, feed))
        shot("velin-ukoly", "chyba", basic, settle = 50, content = velin(Answers.FAIL, D.sessions, D.activities, D.remotes, VelinTab.UKOLY, JarvisFeed(serverId = D.atlas.id)))
        shot("velin-ukoly", "nacitani", listOf(phone), content = velin(Answers.PENDING, D.sessions, D.activities, D.remotes, VelinTab.UKOLY, feed))
    }

    @Test fun velinJarvis() {
        shot("velin-jarvis", "bezny", everything + phone.whole(4000), settle = 50, content = velin(Answers.OK, D.sessions, D.activities, D.remotes, VelinTab.JARVIS, feed))
        val withHim = D.sessions + D.jarvis
        val lying = phone.copy(tag = "telefon-nalezato", w = 852, h = 393)
        shot("velin-jarvis", "navrhy-s-prepisem", sizes + lying + lying.copy(tag = "telefon-nalezato-pismo16", font = 1.6f), settle = 50, content = velin(Answers.OK, withHim, D.activities, D.remotes, VelinTab.JARVIS, feed))
        shot("velin-jarvis", "navrh-odmitnut", listOf(phone), settle = 50, act = { click("Zahodit"); frames(30) }, content = velin(Answers.OK, withHim, D.activities, D.remotes, VelinTab.JARVIS, feed))
        shot("velin-jarvis", "bez-navrhu", listOf(phone, lying, desktop), settle = 50, content = velin(Answers.EMPTY, withHim, D.activities, D.remotes, VelinTab.JARVIS, feed))
        shot("velin-jarvis", "neodpovida", basic, settle = 50, content = velin(Answers.FAIL, D.sessions, D.activities, D.remotes, VelinTab.JARVIS, JarvisFeed(serverId = D.atlas.id)))
        shot("velin-jarvis", "nerusit-menu", listOf(phone), settle = 50, act = { click("Nerušit") }, content = velin(Answers.OK, D.sessions, D.activities, D.remotes, VelinTab.JARVIS, feed))
    }

    @Test fun jarvisTalk() {
        JarvisTalk.host = object : JarvisTalkHost {
            override fun start() {}
            override fun stop() {}
            override fun button() {}
        }
        listOf(
            "vypnuto" to TalkState(), "posloucham" to TalkState(phase = TalkPhase.LISTENING), "premysli" to TalkState(phase = TalkPhase.THINKING, heard = "Jarvisi, ať někdo opraví košík a pak mi dej vědět, jak dopadly testy plateb"),
            "mluvi" to TalkState(phase = TalkPhase.SPEAKING, heard = "Co je nového?"),
        ).forEach { (name, state) ->
            JarvisTalk.publish(state)
            shot("jarvis-hovor", name, listOf(phone.strip(), phoneBig.strip(), narrow.strip())) { Column { JarvisTalkBar(true) } }
        }
    }

    // ---- terminal chrome ----------------------------------------------------------------------------------------------

    private val git = GitStatus("feature/ztrata-kosiku-po-prihlaseni", true, 2, 1)

    @Composable
    private fun TopBar(
        tabs: List<ClaudeSession>, act: Map<String, SessionActivity>, active: Int = 0, wide: Boolean = false, chips: Boolean = true, slim: Boolean = false, latency: Long? = 84, priority: Boolean = false,
        ctx: Int = 34, view: CRTerminalView = CRTerminalView.Raw,
    ) {
        val s = tabs.getOrNull(active)
        CRTopBar(
            s, act, tabs.size > 1, wide, tabs, D.items(tabs, D.remotes), s?.id, false, view, latency, accountLabel = "JP".takeIf { chips },
            accountColor = CRAccent.Mint.color, onAccountClick = {}, contextPercent = ctx.takeIf { chips }, gitStatus = git.takeIf { chips }, sessionUsagePercent = 42.takeIf { chips }, weekUsagePercent = 91.takeIf { chips },
            compactMode = false, showControlBar = true, onMenuOpen = {}, onTabSwitch = {}, onTabClose = {}, onNewTab = {}, onAttachRemote = {}, onToggleInvertColors = {}, onTerminalViewChange = {},
            onToggleCompact = {}, onToggleControlBar = {}, onMoreMenu = {}, onOpenDrawer = {}, slim = slim, onJarvis = {}, onVelin = {}, priority = priority,
        )
    }

    @Test fun terminalBars() {
        val both = strips + desktop.strip()
        shot("terminal-horni-lista", "stavy", both) {
            States(
                "jedna session" to { TopBar(D.sessions.take(1), D.activities) },
                "běžný stav, prioritní" to { TopBar(D.sessions, D.activities, 1, priority = true) },
                "dlouhý název, plný kontext, pomalá odezva" to { TopBar(D.manySessions, D.manyActivities, 1, latency = 1480, ctx = 97) },
                "název s diakritikou, chat" to { TopBar(D.manySessions, D.manyActivities, 2, view = CRTerminalView.Transcript) },
                "bez údajů" to { TopBar(D.sessions, D.activities, 2, chips = false, latency = null) },
                "odpojeno" to { TopBar(D.sessions, D.activities, 5, chips = false, latency = null) },
                "režim klávesnice" to { TopBar(D.sessions, D.activities, 0, slim = true) },
                "široké okno" to { TopBar(D.sessions, D.activities, 0, wide = true) },
                "bez session" to { TopBar(emptyList(), emptyMap()) },
            )
        }
        shot("terminal-drobecky", "stavy", both) {
            States(
                "běžná" to { CrumbBar(D.sessions[0], 0, 6, {}, {}, {}, SessionActivity.APPROVAL_NEEDED) },
                "dlouhá" to { CrumbBar(D.manySessions[1], 28, 30, {}, {}, {}, SessionActivity.WORKING) },
                "odpojená" to { CrumbBar(D.sessions[5], 5, 6, {}, {}, {}, SessionActivity.DISCONNECTED) },
                "dotyk, běžná" to { CrumbBar(D.sessions[0], 0, 6, {}, {}, {}, SessionActivity.APPROVAL_NEEDED, touch = true) },
                "dotyk, dlouhá" to { CrumbBar(D.manySessions[1], 28, 30, {}, {}, {}, SessionActivity.WORKING, touch = true) },
                "dotyk, jediná" to { CrumbBar(D.sessions[2], 0, 1, {}, {}, {}, null, touch = true) },
            )
        }
        shot("terminal-ovladaci-lista", "stavy", both) {
            States(
                "běžná" to { ControlBar(D.sessions[0], SessionActivity.WAITING_FOR_INPUT) },
                "pracuje" to { ControlBar(D.sessions[2], SessionActivity.WORKING) },
                "povolení" to { ControlBar(D.sessions[4], SessionActivity.APPROVAL_NEEDED) },
            )
        }
        shot("terminal-klavesy", "bezny", both) { Column { SpecialKeysRow({}, {}) } }
        shot("terminal-cipy", "stavy", both) {
            States(
                "ukazatele" to { Column { MiniBar("Ctx", 12); MiniBar("5h", 72); MiniBar("Wk", 98) } },
                "git" to { Column(verticalArrangement = Arrangement.spacedBy(4.dp)) { GitChip(git); GitChip(GitStatus("main", false)) } },
                "modely" to { Column(verticalArrangement = Arrangement.spacedBy(4.dp)) { ClaudeModel.selectable.forEach { ModelChip(it) } } },
                "tlačítka" to { androidx.compose.foundation.layout.Row { CtrlButton("Esc") {}; CtrlButton("Stop", true) {} } },
                "účet, Fable, hvězda" to { androidx.compose.foundation.layout.Row { AccountTagChip(AccountTag("JP", CRAccent.Amber.color)); AccountTagChip(AccountTag("PE", null)); FableBadge(); PriorityStar(true) {}; PriorityStar(false) {} } },
                "nejnovější" to { JumpToLatestPill(true, {}) },
                "obnovování spojení" to { Column {
                    Text(rememberReconnectLabel(ReconnectInfo(2, 3, null)).toString(), style = CRType.bodyDim, color = CRTheme.colors.text)
                    Text(rememberReconnectLabel(ReconnectInfo(7, 0, D.now + 3_600_000)).toString(), style = CRType.bodyDim, color = CRTheme.colors.text)
                } },
            )
        }
    }

    @Composable
    private fun ControlBar(s: ClaudeSession, a: SessionActivity) = CRControlBar(s, a, {}, {}, onSwitchModel = {}, onSwitchEffort = {}, onOpenCommands = {})

    @Composable
    private fun SidePanel(tabs: List<ClaudeSession>, act: Map<String, SessionActivity>, remotes: List<RemoteSession>, active: String?, priorities: Map<String, Set<String>>) = SessionSidePanel(
        D.items(tabs, remotes), active, act, {}, {}, {}, {}, {}, onRenameSession = { _, _ -> }, onSessionLongPress = {}, onToggleGroup = {}, accountTags = tags(tabs),
        fableSessionIds = tabs.filter { it.model == ClaudeModel.FABLE }.map { it.id }.toSet(), priorities = priorities, onTogglePriority = { _, _ -> },
        footer = { Closed(RecentlyClosedUi(D.closedEntries, loaded = true), false, compact = true) },
    )

    @Test fun sidePanel() {
        val panel = Size("panel220", 220, 800, 2f)
        val panels = listOf(panel, panel.copy(tag = "panel360", w = 360), panel.glass(), panel.dense(), panel.compact())
        shot("bocni-panel", "bezny", panels) { SidePanel(D.sessions, D.activities, D.remotes, "s1", D.priorities) }
        shot("bocni-panel", "plny", panels) { SidePanel(D.manySessions, D.manyActivities, D.manyRemotes, "m0", D.manyPriorities) }
        shot("bocni-panel", "prazdny", panels.take(1)) { SidePanel(emptyList(), emptyMap(), emptyList(), null, emptyMap()) }
    }

    /** The whole terminal screen with a drawn stand-in for the terminal itself. */
    private fun terminal(tabs: List<ClaudeSession>, act: Map<String, SessionActivity>, active: Int, keys: MutableSharedFlow<AppShortcut>? = null, reconnect: Map<String, ReconnectInfo> = emptyMap(), login: LoginFlowState? = null, grid: GridLayout = GridLayout.ONE, chatOverlay: (@Composable () -> Unit)? = null, entries: List<com.clauderemote.session.transcript.TranscriptEntry> = emptyList()): @Composable () -> Unit = {
        TerminalScreen(
            chatOverlay = chatOverlay, chatEndRoom = if (chatOverlay != null) voiceButtonRoom(null) else 0.dp, transcriptEntries = entries,
            tabs = tabs, activeTabId = tabs.getOrNull(active)?.id, appSettings = settings(), onTabSwitch = {}, onTabClose = {}, onSessionLongPress = {}, onUsage = {}, onNewTab = {}, onMenuOpen = {},
            onSendCommand = {}, onSwitchModel = {}, onSwitchEffort = {}, onSendEscape = {}, onReconnect = {}, onRestartClaude = {}, onRenameSession = { _, _ -> }, onAttachFile = { null }, onDownloadFile = { _, _ -> null },
            onSaveFile = { _, _ -> }, onFetchClaudeMd = { null }, onFetchCommands = { commands }, onAttachRemote = {}, remoteSessions = if (tabs.size > 1) D.remotes else emptyList(), contextPercent = 34, gitStatus = git, sessionUsagePercent = 42, weekUsagePercent = 91,
            sessionActivities = act, reconnectStatus = reconnect, loginFlow = login, onLogin = {}, latencyMs = 84, onNavigate = {}, onReopenClosed = {}, onToggleInvertColors = {}, onTerminalViewChange = {},
            terminalContent = { m -> Box(m.background(Color(0xFF0B0E14)).padding(8.dp), Alignment.TopStart) { Text(if (tabs.isEmpty()) "" else D.terminalText, style = CRType.mono, color = Color(0xFFD5D8DD)) } },
            onSetLayout = {}, onFocusPane = { _, _ -> }, onAssignPane = { _, _ -> }, gridLayout = grid, paneSessions = List(4) { tabs.getOrNull(it)?.id }, accounts = D.accounts, activeAccountColor = CRAccent.Mint.color,
            accountTags = tags(tabs), priorities = D.priorities, onSwitchAccount = { _, _ -> }, externalShortcuts = keys, onOpenJarvis = {}, onOpenVelin = {},
            sidePanelFooter = { Closed(RecentlyClosedUi(D.closedEntries, loaded = true), false, compact = true) },
        )
    }

    private val commands = listOf(
        SlashCommand("/compact", "Zkrátit konverzaci"), SlashCommand("/model", "Vybrat model"), SlashCommand("/clear", "Začít znovu"),
        SlashCommand("/muj-velmi-dlouhy-prikaz-z-projektu", "Popis příkazu, který je delší než řádek telefonu, a tak se musí někde zkrátit nebo zalomit", "Project"),
    )

    @Test fun terminalScreen() {
        val single = D.sessions.take(1)
        shot("terminal", "jedna-session", listOf(phone, phoneBig, narrow, phone.glass(), phone.dense()), content = terminal(single, D.activities, 0))
        shot("terminal", "bezny", listOf(desktop, desktop.glass(), desktop.dense()), content = terminal(D.sessions, D.activities, 1))
        shot("terminal", "plny", listOf(desktop), content = terminal(D.manySessions, D.manyActivities, 1))
        shot("terminal", "ctyri-panely", listOf(desktop), content = terminal(D.sessions, D.activities, 1, grid = GridLayout.QUAD))
        shot("terminal", "prazdny", basic, content = terminal(emptyList(), emptyMap(), 0))
        val lost = listOf(D.sessions[5])
        shot("terminal", "odpojeno", basic, content = terminal(lost, D.activities, 0))
        shot("terminal", "obnovuje-spojeni", basic, content = terminal(lost, D.activities, 0, reconnect = mapOf("s6" to ReconnectInfo(2, 3, D.now + 3_600_000))))
        shot("terminal", "prihlaseni", basic, content = terminal(single, D.activities, 0, login = LoginFlowState("s1", "https://claude.example.com/oauth/authorize?state=abc")))
        shot("terminal", "menu", dialogs, act = { click("⋮") }, content = terminal(single, D.activities, 0))
        shot("terminal", "menu-prejmenovat", basic, act = { click("⋮"); click("Rename session") }, content = terminal(single, D.activities, 0))
        shot("terminal", "menu-restart", basic, act = { click("⋮"); click("Restart Claude Code") }, content = terminal(single, D.activities, 0))
        val keys = MutableSharedFlow<AppShortcut>(extraBufferCapacity = 4)
        shot("terminal", "skryty-panel", listOf(desktop), act = { keys.emit(AppShortcut.TOGGLE_SIDEBAR); frames(12) }, content = terminal(D.sessions, D.activities, 1, keys))
        shot("terminal", "napoveda", basic, act = { keys.emit(AppShortcut.HELP); frames(20) }, content = terminal(single, D.activities, 0, keys))
    }

    // ---- dialogs, menus, banners -------------------------------------------------------------------------------------

    @Test fun commandPalette() {
        fun actions(tabs: List<ClaudeSession>) = buildPaletteActions(tabs, tabs.first().id, commands, {}, {}, {}, {}, {}, {}, {}, {}, onSwitchEffort = {}, restoreClosed = listOf("doprava" to {}))
        shot("paleta", "bezny", sizes + phone.glass() + phone.dense()) { CommandPaletteDialog(actions(D.sessions), {}) }
        shot("paleta", "plny", basic, act = { type("switch to:") }) { CommandPaletteDialog(actions(D.manySessions), {}) }
        shot("paleta", "nenalezeno", listOf(phone), act = { type("neexistuje") }) { CommandPaletteDialog(actions(D.sessions), {}) }
    }

    @Test fun menusAndDialogs() {
        shot("menu-session", "bezny", sizes + phone.glass()) { SessionContextSheet("košík", "atlas · ~/projekty/eshop", CRStatus.Approval, true, {}, {}, {}, {}, onHide = {}, priority = true, onTogglePriority = {}) }
        shot("menu-session", "dlouhy", dialogs) { D.manySessions[1].let { SessionContextSheet(it.alias, "${it.server.name} · ${it.folder}", CRStatus.Disconnected, false, {}, {}, {}, {}, onHide = {}, onTogglePriority = {}) } }
        shot("menu-server", "bezny", basic) { ServerContextSheet("atlas", D.atlas.displayAddress, {}, {}, {}, {}) }
        shot("menu-server", "dlouhy", basic) { ServerContextSheet(D.longServer.name, D.longServer.displayAddress, {}, {}, {}, {}) }
        shot("prejmenovat", "bezny", dialogs) { RenameSessionDialog("košík", {}, {}) }
        shot("prejmenovat", "z-menu-session", dialogs) { RenameSessionDialog("košík", {}, {}, action = RENAME_CS) }
        shot("prejmenovat", "dlouhy", basic) { RenameSessionDialog(D.manySessions[1].alias, {}, {}) }
        shot("prejmenovat", "odmitnuto", basic) { RenameSessionDialog("košík", {}, {}, "platby", "Jméno je obsazené, nebo server neodpověděl. Session zůstala pod původním jménem.") }
        shot("zkratky", "bezny", sizes) { ShortcutHelpDialog(true, CRThemeSnapshot.current(), {}) }
        shot("stahnout", "bezny", dialogs) { DownloadPathDialog(false, null, {}, {}) }
        shot("stahnout", "probiha", listOf(phone)) { DownloadPathDialog(true, null, {}, {}) }
        shot("stahnout", "chyba", basic) { DownloadPathDialog(false, "Download failed. Check the path and try again.", {}, {}) }
        shot("stahnout-odkaz", "dlouhy", dialogs) { RemoteFileLinkDialog("${D.longServer.defaultFolder}/vystupy/zprava-za-prosinec-2026-konecna-verze.pdf", false, null, {}, {}) }
        val scope = CoroutineScope(Dispatchers.Unconfined)
        fun editor(text: String?) = ClaudeMdEditor(text?.let { ClaudeMdFile(D.atlas.id, "atlas", "~/projekty/eshop", false, it, "sha") }) { _, _ -> ClaudeMdSave.Changed }
        val md = "# Eshop\n\n- testy: `npm test`\n- nikdy nesahej na produkci\n\n" + (1..30).joinToString("\n") { "$it. pravidlo projektu, které je potřeba dodržet i při malých změnách" }
        shot("claude-md", "bezny", dialogs) { ClaudeMdDialog(editor(md), scope, CRThemeSnapshot.current(), {}) }
        shot("claude-md", "uprava-neulozena", basic, act = {}) {
            ClaudeMdDialog(androidx.compose.runtime.remember { editor(md).also { it.edit(); runBlocking { it.save() } } }, scope, CRThemeSnapshot.current(), {})
        }
        shot("claude-md", "zahodit", listOf(phone)) {
            ClaudeMdDialog(androidx.compose.runtime.remember { editor(md).also { it.edit(); it.draft += "x"; it.dismiss {} } }, scope, CRThemeSnapshot.current(), {})
        }
        shot("claude-md", "chyba", listOf(phone)) { ClaudeMdDialog(editor(null), scope, CRThemeSnapshot.current(), {}) }
    }

    @Test fun snackbarAndBanner() {
        @Composable fun snack(state: PendingClosesState) = PendingCloseSnackbar(state, { 6_400 }, 10_000, {}, {}, {}, {}, {}, onHide = {})
        shot("snackbar-zavreni", "stavy", strips + desktop.strip()) {
            States(
                "jedna" to { snack(PendingClosesState(listOf(PendingClose("s1", "košík", true)))) },
                "víc, s varováním" to { snack(PendingClosesState(listOf(PendingClose("s1", "košík", true, "neuložené změny v gitu (3 soubory)"), PendingClose("s2", "platby", false)))) },
                "odmítnuté" to { snack(PendingClosesState(blocked = listOf(BlockedClose("s3", D.manySessions[1].alias, "právě pracuje")))) },
                "pozastavené, dlouhý název" to { snack(PendingClosesState(listOf(PendingClose("m1", D.manySessions[3].alias, false)), paused = true)) },
            )
        }
        val info = UpdateInfo("1.0.701", "https://example.com/a.apk", 48_000_000, emptyList(), null, pkgUrl = "https://example.com/a.pkg", pkgSize = 91_000_000, tarGzUrl = "https://example.com/a.tgz", tarGzSize = 90_000_000)
        shot("aktualizace-pruh", "stavy", strips + desktop.strip()) {
            States(
                "k dispozici" to { UpdateBanner(UpdateState(info), {}, {}) },
                "stahuje" to { UpdateBanner(UpdateState(info, true, 42, "Downloading… 42 %"), {}, {}) },
                "chyba" to { UpdateBanner(UpdateState(info, error = "Download failed: connection reset by peer while reading the release asset"), {}, {}) },
                "instalátor otevřen" to { UpdateBanner(UpdateState(info).handedToInstaller(onAndroid = true), {}, {}) },
            )
        }
    }

    // ---- the voice assistant ----------------------------------------------------------------------------------

    private val voiceSizes = listOf(phone, phoneBig, narrow, desktop, phone.glass(), desktop.light())
    private val voiceBasic = listOf(phone, phoneBig, desktop)

    @Composable private fun VoiceOver(under: @Composable () -> Unit, phase: VoicePhase, sends: Map<String, VoiceSendState> = emptyMap(), undo: Long = 7_000) {
        under()
        VoicePanelFrame(dismissable = true, onDismiss = {}) {
            VoicePanelBody(phase, sends, emptySet(), D.voiceTargets, { D.now }, { if (it.state == VoiceItemState.SAVED) undo else 0 }, NoVoiceActs, {}, {}, {}, {}, {}, {}, {})
        }
    }

    private object NoVoiceActs : VoiceCardActs {
        override fun undo(item: VoiceItem) {}
        override fun change(item: VoiceItem, change: VoiceChange) {}
        override fun discard(item: VoiceItem) {}
        override fun send(item: VoiceItem, again: Boolean) {}
        override fun markSent(item: VoiceItem) {}
        override fun hasDraft(item: VoiceItem) = true
        override fun draft(item: VoiceItem) {}
        override fun look(session: String?) {}
        override fun open(item: VoiceItem) {}
        override fun sortAgain(dictationId: String) {}
    }

    @Test fun voicePanel() {
        val launcher: @Composable () -> Unit = {
            Launcher(D.servers, D.sessions, D.activities, D.remotes, health = healthy, voiceTasks = { VoiceTasksRow(D.voiceOverview, 1, D.now, {}) })
        }
        shot("hlas-tlacitko", "launcher", voiceSizes) {
            launcher()
            VoiceButton(null, {}, {}, {}, Modifier.padding(top = 64.dp), home = VOICE_BUTTON_LAUNCHER)
        }
        shot("hlas-tlacitko", "chat", voiceSizes.map { it.copy(look = it.look.copy(terminalView = CRTerminalView.Transcript)) }, content = terminal(D.sessions.take(1), emptyMap(), 0, entries = D.voiceChat, chatOverlay = { VoiceButton(null, {}, {}, {}, home = VOICE_BUTTON_CHAT) }))
        fun panel(state: String, at: List<Size>, phase: VoicePhase, sends: Map<String, VoiceSendState> = emptyMap(), act: suspend Stage.() -> Unit = {}) =
            shot("hlas-panel", state, at, act = act) { VoiceOver(launcher, phase, sends) }
        panel("ceka-na-rec", voiceBasic, VoicePhase.Listening())
        panel("posloucham", voiceSizes, VoicePhase.Listening(D.VOICE_SAID))
        panel("posloucham-dlouhe", listOf(phone, narrow), VoicePhase.Listening(List(12) { D.VOICE_SAID }.joinToString(" ")))
        panel("tridim", voiceBasic, VoicePhase.Sorting("d1", D.VOICE_SAID))
        panel("tridim-dlouho", voiceBasic + narrow, VoicePhase.Sorting("d1", List(12) { D.VOICE_SAID }.joinToString(" "))) { frames(250) }
        panel("karta", voiceSizes + phone.tall(1700), VoicePhase.Card(D.voiceCard))
        panel("karta-cas", voiceBasic + narrow, VoicePhase.Card(D.voiceNoTime))
        panel("karta-vyber-dne", voiceBasic + narrow, VoicePhase.Card(D.voiceNoTime)) { click("Vybrat…") }
        panel("karta-session", voiceBasic + narrow, VoicePhase.Card(D.voiceNoSession))
        panel("karta-jina-session", voiceBasic, VoicePhase.Card(D.voiceNoSession)) { click("Jiná…") }
        panel("karta-druh", voiceBasic, VoicePhase.Card(D.voiceNoTime)) { click("Připomínka") }
        panel("karta-upravit", voiceBasic, VoicePhase.Card(D.voiceMessage)) { click("Upravit") }
        panel("karta-neodeslano", voiceSizes, VoicePhase.Card(D.voiceMessage), mapOf("m" to VoiceSendState.Refused("Session má ve vstupu rozepsaný text, neposláno.")))
        panel("karta-nejiste", voiceSizes, VoicePhase.Card(D.voiceMessage), mapOf("m" to VoiceSendState.Unknown))
        panel("karta-ve-vstupu", voiceBasic, VoicePhase.Card(D.voiceMessage), mapOf("m" to VoiceSendState.Typed))
        panel("karta-odeslano", listOf(phone), VoicePhase.Card(D.voiceMessage), mapOf("m" to VoiceSendState.Sent))
        panel("karta-nezarazeno", voiceBasic, VoicePhase.Card(D.voiceUnsorted))
        panel("karta-dialog", voiceBasic, VoicePhase.Card(D.voiceBlocked))
        panel("karta-otevrit", listOf(phone), VoicePhase.Card(D.voiceOpen))
        panel("bez-spojeni", voiceBasic, VoicePhase.Problem("Server neodpověděl. Diktát zůstal uložený v zařízení.", D.VOICE_SAID, queued = true, id = "d1"))
        panel("chybi-cr-voice", listOf(phone, desktop), VoicePhase.Problem("Na serveru chybí cr-voice. Diktát zůstal uložený v zařízení.", D.VOICE_SAID, queued = true, id = "d1"))
        panel("neulozeno", listOf(phone), VoicePhase.Problem("Do zařízení nejde zapisovat.", D.VOICE_SAID))
        panel("bez-mikrofonu", listOf(phone), VoicePhase.Problem("Aplikace nemá povolený mikrofon."))
    }

    @Test fun voiceTasks() {
        val dir = java.nio.file.Files.createTempDirectory("cr-shots-voice").toFile()
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            fun assistant(name: String, fill: Boolean = true, server: Boolean = true, on: Boolean = true) = FakeVoiceLink { D.now }.let { link ->
                if (fill) {
                    link.todos += D.voiceOverview.todos; link.reminders += D.voiceOverview.reminders; link.notes += D.voiceOverview.notes
                    D.voiceOverview.inbox.forEach { link.dictations[it.id] = it }
                }
                link.server = server; link.enabled = on
                val queue = VoiceQueue(java.io.File(dir, name))
                // one the server has not got: it refuses every submit
                if (fill) { queue.put(PendingDictation("p1", "poznámka z tramvaje: zjistit, jestli jde pronajmout sál i na neděli", D.now - 25 * 60_000)); link.whileRunning = { if (it == "submit") awaitCancellation() } }
                VoiceAssistant(scope, link, queue, clock = { D.now })
            }
            fun screen(a: VoiceAssistant, tab: VoiceTab): @Composable () -> Unit = { VoiceTasksScreen(a, D.voiceTargets, {}, {}, {}, start = tab, clock = { D.now }) }
            val full = assistant("full")
            shot("hlas-ukoly", "dnes", voiceSizes, settle = 40, content = screen(full, VoiceTab.TODAY))
            shot("hlas-ukoly", "ukoly", voiceSizes, settle = 40, content = screen(full, VoiceTab.TODOS))
            shot("hlas-ukoly", "schranka", voiceSizes, settle = 40, content = screen(full, VoiceTab.INBOX))
            shot("hlas-ukoly", "poznamky", voiceSizes, settle = 40, content = screen(full, VoiceTab.NOTES))
            shot("hlas-ukoly", "nabidka", listOf(phone, desktop), settle = 40, act = { click("Další možnosti") }, content = screen(full, VoiceTab.TODAY))
            shot("hlas-ukoly", "predat", voiceBasic + narrow, settle = 40, act = { click("Další možnosti"); click("Předat session…"); click("korvetta") }, content = screen(full, VoiceTab.TODAY))
            shot("hlas-ukoly", "zahodit", listOf(phone), settle = 40, act = { click("Zahodit") }, content = screen(full, VoiceTab.INBOX))
            shot("hlas-ukoly", "termin", listOf(phone, desktop), settle = 40, act = { click("Termín") }, content = screen(full, VoiceTab.TODOS))
            shot("hlas-ukoly", "prazdne", listOf(phone, desktop), settle = 40, content = screen(assistant("empty", fill = false), VoiceTab.TODAY))
            shot("hlas-ukoly", "bez-spojeni", listOf(phone, phoneBig), settle = 40, content = screen(assistant("off-line", fill = false, server = false), VoiceTab.TODAY))
            shot("hlas-ukoly", "vypnuto", listOf(phone), settle = 40, content = screen(assistant("off", fill = false, on = false), VoiceTab.TODAY))
            shot("hlas-velin", "prehled", listOf(phone, desktop), content = velin(Answers.OK, D.sessions, D.activities, D.remotes, VelinTab.PREHLED, feed, voiceTasks = { VoiceTasksRow(D.voiceOverview, 1, D.now, {}) }))
        } finally {
            com.clauderemote.testsupport.cancelAndWait(scope)
            com.clauderemote.testsupport.safeDeleteTree(dir)
        }
    }
}
