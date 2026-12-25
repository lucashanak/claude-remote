package com.clauderemote.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.GitStatus
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SessionStatus
import com.clauderemote.session.BlockedClose
import com.clauderemote.session.PendingClose
import com.clauderemote.session.PendingClosesState
import com.clauderemote.ui.theme.CRTerminalView
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.clauderemote.ui.GalleryData as D

/** The bars around the terminal on narrow screens, and what their buttons send. */
class TerminalBarsTest {
    private val long = D.manySessions[1]

    private fun topBar(w: Int, font: Float = 1f, slim: Boolean = false, wide: Boolean = false, onShowSidebar: (() -> Unit)? = null, act: suspend UiScene.() -> Unit) = UiScene.run(w, 200, font, {
        CRTopBar(
            long, emptyMap(), true, wide, D.manySessions, emptyMap(), long.id, false, CRTerminalView.Raw, 1480, accountLabel = "JP", onAccountClick = {},
            contextPercent = 97, gitStatus = GitStatus("feature/ztrata-kosiku", true, 2, 1), sessionUsagePercent = 42, weekUsagePercent = 91,
            compactMode = false, showControlBar = true, onMenuOpen = {}, onTabSwitch = {}, onTabClose = {}, onNewTab = {}, onAttachRemote = {}, onToggleInvertColors = {},
            onTerminalViewChange = {}, onToggleCompact = {}, onToggleControlBar = {}, onMoreMenu = {}, onOpenDrawer = {}, slim = slim, onJarvis = {}, onVelin = {},
            priority = true, onShowSidebar = onShowSidebar,
        )
    }, act)

    @Test fun theTitleKeepsItsMinimumAndTheMenuStaysOnTheScreen() {
        for ((w, font) in listOf(320 to 1f, 393 to 1f, 700 to 1f, 320 to 1.6f, 393 to 1.6f)) for (slim in listOf(false, true)) {
            topBar(w, font, slim) {
                val title = bounds(long.tabTitle)
                val least = if (w < 360) 72f else 96f
                assertTrue(title.width >= least - 1, "$w dp, font $font, slim $slim: the title has ${title.width} dp")
                assertTrue(buttonBounds("⋮").right <= w, "$w dp, font $font, slim $slim: the menu ends at ${buttonBounds("⋮").right}")
                assertTrue(title.right <= bounds("Raw").left, "$w dp, font $font, slim $slim: the title runs into the button")
            }
        }
    }

    @Test fun aLargeFontPutsTheMetricsNextToEachOther() {
        topBar(393, 1.6f) { assertEquals(bounds("Ctx 97%").top, bounds("Wk 91%").top); assertTrue(bounds("Ctx 97%").bottom <= 56f) }
        topBar(393) { assertTrue(bounds("Ctx 97%").top < bounds("Wk 91%").top) }
    }

    @Test fun aHiddenSidePanelHasAButtonBack() {
        var shown = 0
        topBar(1000, wide = true, onShowSidebar = { shown++ }) { click("Ukázat seznam sessions"); assertEquals(1, shown) }
        topBar(1000, wide = true) { assertNull(find("Ukázat seznam sessions")) }
    }

    @Test fun theCrumbsNeverRunIntoTheBadge() {
        fun crumbs(w: Int, touch: Boolean, act: suspend UiScene.() -> Unit) =
            UiScene.run(w, 100, 1f, { CrumbBar(long, 28, 30, {}, {}, {}, SessionActivity.WORKING, touch) }, act)
        val folder = long.folder.substringAfterLast('/')
        for ((w, touch) in listOf(320 to true, 393 to true, 393 to false, 700 to false)) crumbs(w, touch) {
            val names = texts().single { folder in it }
            val badge = texts().single { it.equals("working", ignoreCase = true) }
            assertTrue(bounds(names).right <= bounds(badge).left, "$w dp: ${bounds(names)} over ${bounds(badge)}")
            assertTrue(bounds(names).width >= 96f || w < 360, "$w dp: the names have ${bounds(names).width} dp")
            assertTrue(bounds("29/30").right < w)
            assertEquals(w >= 480, long.server.name in names, "$w dp: $names")
            assertNotNull(find("Sessions"))
        }
    }

    /** TERM-19 */
    @Test fun theArrowsAreLargeEnoughForAFinger() {
        for (w in listOf(320, 393)) for (font in listOf(1f, 1.6f)) UiScene.run(w, 100, font, { CrumbBar(long, 28, 30, {}, {}, {}, SessionActivity.APPROVAL_NEEDED, true) }) {
            for (arrow in listOf("Previous session", "Next session")) buttonBounds(arrow).let {
                assertTrue(it.width >= 36f && it.height >= 36f && it.right <= w, "$w dp, font $font: $arrow $it")
            }
            val names = bounds(texts().single { long.folder.substringAfterLast('/') in it })
            assertTrue(names.width >= 60f, "$w dp, font $font: the names have ${names.width} dp")
            assertTrue(names.right <= bounds("Approval").left, "$w dp, font $font")
        }
    }

    private class Bar(activity: SessionActivity, val session: ClaudeSession = D.sessions[0]) {
        var activity by mutableStateOf(activity)
        var live by mutableStateOf<String?>(null)
        var answer by mutableStateOf<String?>(null)
        val sent = mutableListOf<String>()
        val picked = mutableListOf<ClaudeModel>()
    }

    private fun controlBar(b: Bar, w: Int = 393, act: suspend UiScene.() -> Unit) = UiScene.run(w, 500, 1f, {
        CRControlBar(b.session, b.activity, { b.sent += it }, { b.sent += "ESC" }, onSwitchModel = { b.picked += it }, onSwitchEffort = {}, onOpenCommands = {}, liveModelId = b.live, newestAnswerId = b.answer)
    }, act)

    private suspend fun pastTheGuard() = delay(ANSWER_GUARD_MS + 200)

    @Test fun theAnswerButtonsStandBeforeTheKeysOnTheScreen() {
        for (w in listOf(320, 393, 1000)) controlBar(Bar(SessionActivity.APPROVAL_NEEDED), w) {
            val (y, n, cmd) = listOf(bounds("y"), bounds("n"), bounds("/cmd"))
            assertTrue(y.left > 0 && y.right < n.left && n.right < cmd.left && n.right < w, "$w dp: y $y, n $n, /cmd $cmd")
            assertNull(find("effort"))
            assertNull(find("Enter"))
        }
    }

    @Test fun aTapRightAfterADialogAppearsAnswersNothing() {
        val b = Bar(SessionActivity.WORKING)
        controlBar(b) {
            pastTheGuard()
            b.activity = SessionActivity.APPROVAL_NEEDED
            frames(3)
            click("y"); click("n")
            assertEquals(emptyList(), b.sent)
            pastTheGuard(); frames()
            click("n"); click("y")
            assertEquals(listOf("ESC", "\r"), b.sent)
            b.activity = SessionActivity.WORKING
            frames(3)
            click("Enter")
            assertEquals(2, b.sent.size, "Enter came back under the finger")
        }
    }

    @Test fun withoutADialogThereIsOnlyEnter() {
        val b = Bar(SessionActivity.WORKING)
        controlBar(b) {
            assertNull(find("y")); assertNull(find("n"))
            pastTheGuard(); frames()
            click("Enter")
            assertEquals(listOf("\r"), b.sent)
        }
    }

    @Test fun thePickedModelIsAPromiseUntilAnAnswerTellsTheLiveOne() {
        val b = Bar(SessionActivity.IDLE)
        controlBar(b) {
            click("OPUS")
            assertNull(find("Claude-local"))
            click("Sonnet")
            assertEquals(listOf(ClaudeModel.SONNET), b.picked)
            assertNotNull(find("Sonnet…"))
            b.live = "claude-sonnet-5-6"
            frames()
            assertNull(find("Sonnet…"))
            assertNotNull(find("SONNET"))
        }
    }

    @Test fun aModelThatDidNotTakeLeavesTheChipWithTheNextAnswer() {
        val b = Bar(SessionActivity.IDLE).apply { live = "claude-opus-5-5"; answer = "a1" }
        controlBar(b) {
            click("OPUS"); click("Sonnet")
            assertNotNull(find("Sonnet…"))
            b.answer = "a2"
            frames()
            assertNull(find("Sonnet…"))
            assertNotNull(find("OPUS"))
        }
    }

    @Test fun aSteppedModeIsNoLongerNamed() = controlBar(Bar(SessionActivity.IDLE)) {
        assertNotNull(find("YOLO"))
        click("mode")
        click(NEXT_MODE_LABEL)
        assertNull(find("YOLO"))
        assertNotNull(find("mode"))
    }

    @Test fun theBannerSaysThatALostSessionConnectsAgain() {
        var tab by mutableStateOf(D.sessions[0].copy(status = SessionStatus.CONNECTING))
        UiScene.run(393, 300, 1f, { Column { ConnectionBanner(listOf(tab), tab, null) {}; androidx.compose.material3.Text("under") } }) {
            assertEquals(0f, bounds("under").top, "a first connect moves the terminal")
            tab = tab.copy(status = SessionStatus.DISCONNECTED); frames()
            val height = bounds("under").top
            assertTrue(height > 0)
            assertNotNull(find("Disconnected")); assertNotNull(find("Reconnect"))
            tab = tab.copy(status = SessionStatus.CONNECTING); frames()
            assertNotNull(find("Connecting…")); assertNull(find("Reconnect"))
            assertEquals(height, bounds("under").top, "the terminal changed its size")
            tab = tab.copy(status = SessionStatus.ACTIVE); frames()
            assertEquals(0f, bounds("under").top)
            tab = tab.copy(status = SessionStatus.CONNECTING); frames()
            assertEquals(0f, bounds("under").top, "connected in between, so it was not lost")
        }
    }

    @Test fun theFontButtonsStopAtTheLimits() {
        var size by mutableStateOf(9)
        var scale by mutableStateOf(0.8f)
        var chat by mutableStateOf(false)
        UiScene.run(393, 200, 1f, { FontStepRow(chat, scale, size, { scale = it }, { size = it }) }) {
            click("A-")
            assertEquals(8, size); assertFalse(enabled("A-")); assertTrue(enabled("A+"))
            size = 32; frames()
            assertFalse(enabled("A+")); assertTrue(enabled("A-"))
            chat = true; frames()
            click("A-")
            assertTrue(abs(scale - 0.7f) < 0.001f)
            assertFalse(enabled("A-")); assertTrue(enabled("A+"))
            assertEquals(32, size)
            scale = 1.6f; frames()
            assertFalse(enabled("A+"))
        }
    }

    @Test fun theSnackbarButtonsAreLargeEnoughForAFinger() {
        val state = PendingClosesState(listOf(PendingClose("s1", "košík", true)), listOf(BlockedClose("s2", "platby", "právě pracuje")))
        fun snack(touch: Boolean, act: suspend UiScene.() -> Unit) = UiScene.run(393, 400, 1f, {
            Column { PendingCloseSnackbar(state, { 6_000 }, 10_000, {}, {}, {}, {}, {}, touch = touch); androidx.compose.material3.Text("under") }
        }, act)
        var mouse = 0f
        snack(false) { mouse = bounds("under").top }
        // the two rows grow to 48 dp each; the buttons' own size inside stays
        snack(true) { assertTrue(bounds("under").top >= 96f && bounds("under").top > mouse + 20, "$mouse → ${bounds("under").top}") }
    }
}
