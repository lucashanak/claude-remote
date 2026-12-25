package com.clauderemote.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.RemoteSession
import com.clauderemote.ui.components.DesktopWindowing
import com.clauderemote.ui.theme.CRTerminalView
import com.clauderemote.ui.theme.LocalCRTerminalView
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.clauderemote.ui.GalleryData as D

/** The terminal screen's menu, palette, rename and side panel, with the floating windows as layers of the scene. */
class TerminalScreenUiTest {
    @BeforeTest fun setUp() { DesktopWindowing.inWindowSurfaces = true }
    @AfterTest fun tearDown() { DesktopWindowing.inWindowSurfaces = false }

    private val sent = mutableListOf<String>()
    private val renamed = mutableListOf<Pair<String, String>>()
    private var redrawn = 0
    private val keys = MutableSharedFlow<AppShortcut>(extraBufferCapacity = 4)

    private fun screen(tabs: List<ClaudeSession>, view: CRTerminalView = CRTerminalView.Raw, act: suspend UiScene.() -> Unit) = UiScene.run(1200, 1000, 1f, {
        CompositionLocalProvider(LocalCRTerminalView provides view) {
            TerminalScreen(
                tabs = tabs, activeTabId = tabs[0].id, onTabSwitch = {}, onTabClose = {}, onNewTab = {}, onMenuOpen = {}, onSendCommand = { sent += it },
                onSwitchModel = {}, onSendEscape = {}, onRenameSession = { id, alias -> renamed += id to alias }, externalShortcuts = keys,
                onTerminalContentVisible = { redrawn++ }, terminalContent = { Box(it) },
            )
        }
    }, act)

    @Test fun thePaletteOpensOverTheRawTerminal() = screen(D.sessions.take(1)) {
        keys.emit(AppShortcut.MODEL)
        frames()
        bounds("Switch to Sonnet")
        key(Key.Escape)
        assertNull(find("Switch to Sonnet"))
        click("⋮")
        click("Command Palette")
        bounds("COMMANDS")
    }

    /** TERM-5: these tests draw in one window, where nothing covers the palette; over the real terminal it is a window. */
    @Test fun thePaletteIsAWindowWhereTheTerminalWouldCoverIt() {
        val source = java.io.File("src/commonMain/kotlin/com/clauderemote/ui/TerminalScreen.kt").readText()
        assertTrue("val terminalCovers = effectiveTerminalView == CRTerminalView.Raw && overlaysHideBehindTerminal" in source)
        val calls = source.split("CommandPaletteDialog(\n").drop(1).map { it.substringBefore("\n                    )") }
        assertEquals(1, calls.size)
        assertTrue("asWindow = terminalCovers," in calls[0], calls[0])
    }

    @Test fun redrawTypesNothing() {
        screen(D.sessions.take(1)) {
            val before = redrawn
            click("⋮")
            click("Redraw terminal")
            assertEquals(before + 1, redrawn)
            assertEquals(emptyList(), sent)
        }
        screen(D.sessions.take(1), CRTerminalView.Transcript) { click("⋮"); assertNull(find("Redraw terminal")) }
    }

    @Test fun theMenuRenamesWithEnter() = screen(D.sessions.take(1)) {
        click("⋮")
        click("Rename session")
        assertEquals("košík", fieldText())
        type("objednávky")
        key(Key.Enter)
        assertEquals(listOf("s1" to "objednávky"), renamed)
        assertNull(find("Rename"), "the dialog stayed open")
    }

    @Test fun aHiddenSidePanelComesBackByTheMouse() = screen(D.sessions) {
        assertNotNull(find("New session"))
        assertNull(find("Ukázat seznam sessions"))
        keys.emit(AppShortcut.TOGGLE_SIDEBAR)
        frames()
        assertNull(find("New session"))
        click("Ukázat seznam sessions")
        assertNotNull(find("New session"))
    }

    @Test fun anActionOfThePaletteWindowRunsOnlyAfterItIsGone() {
        var open by mutableStateOf(true)
        val log = mutableListOf<String>()
        UiScene.run(1000, 800, 1f, {
            if (open) CommandPaletteDialog(listOf(PaletteAction("a", "Open Settings", "Navigation") { log += "run, open=$open" }), { log += "closed"; open = false }, asWindow = true)
        }) {
            click("Open Settings")
            assertEquals(listOf("closed", "run, open=false"), log)
            assertNull(find("Open Settings"))
        }
    }

    @Test fun anOverlayTheTerminalWouldCoverIsNeverChosen() {
        for (wide in listOf(true, false)) for (hiddenPanel in listOf(true, false)) {
            assertEquals(SessionsSurface.DRAWER, sessionsSurface(false, wide, hiddenPanel))
        }
        assertEquals(SessionsSurface.SIDE_PANEL, sessionsSurface(true, wideMode = true, sidebarHidden = true))
        assertEquals(SessionsSurface.SHEET, sessionsSurface(true, wideMode = true, sidebarHidden = false))
        assertEquals(SessionsSurface.SHEET, sessionsSurface(true, wideMode = false, sidebarHidden = false))
    }

    @Test fun thePaneListAsAWindowAssignsTheSession() {
        val picked = mutableListOf<String>()
        UiScene.run(1000, 800, 1f, { PaneSessionPicker(expanded = true, asSheet = true, tabs = D.sessions, onPick = { picked += it }, onDismiss = {}) }) {
            assertNotNull(find("Sessions")) // the sheet's title: the menu has none
            click("platby")
            assertEquals(listOf("s2"), picked)
        }
    }

    @Test fun renameSelectsTheNameAndConfirmsOnce() {
        val confirmed = mutableListOf<String>()
        UiScene.run(600, 500, 1f, { RenameSessionDialog("košík", { confirmed += it }, {}) }) {
            assertTrue(field().config[SemanticsProperties.Focused])
            assertEquals(TextRange(0, 5), field().config[SemanticsProperties.TextSelectionRange])
            type(" platby ")
            assertEquals(" platby ", fieldText())
            key(Key.NumPadEnter); key(Key.Enter)
            assertEquals(listOf("platby"), confirmed)
        }
        var dismissed = 0
        UiScene.run(600, 500, 1f, { RenameSessionDialog("košík", { confirmed += it }, { dismissed++ }) }) { key(Key.Enter) }
        assertEquals(1, dismissed)
        assertEquals(1, confirmed.size)
    }

    private val opened = mutableListOf<String>()
    private fun sidePanel(tabs: List<ClaudeSession>, active: String, act: suspend UiScene.() -> Unit) = UiScene.run(700, 900, 1f, {
        SessionSidePanel(
            D.items(tabs, D.remotes), active, emptyMap(), { opened += it }, {}, {}, {}, onAttachRemote = { r: RemoteSession -> opened += r.tmuxSession.name },
            onRenameSession = { _, _ -> }, modifier = Modifier.width(300.dp).fillMaxHeight(),
        )
    }, act)

    @Test fun thePencilOffersTheNameWithoutTheYoloMark() {
        val plain = D.sessions[0].copy(alias = "")
        sidePanel(listOf(plain), plain.id) {
            click("✎")
            assertEquals("Rename session", texts().single { it == "Rename session" })
            assertTrue("eshop" in fieldTexts() && fieldTexts().none { "⚡" in it }, "${fieldTexts()}")
        }
    }

    @Test fun theFilterOpensTheFirstMatchOnEnterAndClearsOnEscape() = sidePanel(D.sessions, "s1") {
        focusField()
        assertFalse(key(Key.Escape), "an empty filter leaves Escape alone")
        type("platby")
        key(Key.Enter)
        assertEquals(listOf("s2"), opened)
        assertEquals("", fieldText())
        type("nenajdu")
        key(Key.Enter)
        assertEquals(1, opened.size)
        assertEquals("nenajdu", fieldText())
        key(Key.Escape)
        assertEquals("", fieldText())
        type("dlaždice")
        key(Key.NumPadEnter)
        assertEquals(D.remotes[0].tmuxSession.name, opened.last())
    }
}
