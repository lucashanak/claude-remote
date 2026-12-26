package com.clauderemote.ui

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.use
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.GridLayout
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.ui.components.DesktopWindowing
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRTerminalView
import com.clauderemote.ui.theme.CRTheme
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Two panes: a path belongs to the session whose answer names it, not to the pane that has the focus. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class PaneFileLinksTest {
    // the dialog as a layer of the scene instead of a window of its own
    @BeforeTest fun dialogsInTheWindow() { DesktopWindowing.inWindowSurfaces = true }
    @AfterTest fun dialogsOnTheirOwn() { DesktopWindowing.inWindowSurfaces = false }

    @Test fun aPathInAPaneIsAskedForAndDownloadedFromItsSession() {
        val asked = java.util.concurrent.CopyOnWriteArrayList<Pair<String, List<String>>>()
        val downloaded = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        val tabs = listOf("a", "b").map {
            ClaudeSession(id = it, server = SshServer(id = "s", name = "server", host = "h", port = 22, username = "u"), folder = "/w/$it", mode = ClaudeMode.YOLO,
                model = ClaudeModel.DEFAULT, connectionType = ConnectionType.SSH, tmuxSessionName = "claude-server-$it", status = SessionStatus.ACTIVE)
        }
        fun answer(id: String) = listOf(TranscriptEntry.AssistantText(id = id, timestamp = null, text = "out/$id.txt", model = null))
        ImageComposeScene(1200, 800).use { scene ->
            scene.setContent {
                CRTheme(AppearanceState(terminalView = CRTerminalView.Transcript)) {
                    TerminalScreen(
                        tabs = tabs, activeTabId = "a", onTabSwitch = {}, onTabClose = {}, onNewTab = {}, onMenuOpen = {}, onSendCommand = {},
                        onSwitchModel = {}, onSendEscape = {}, terminalContent = {},
                        gridLayout = GridLayout.TWO, paneSessions = listOf("a", "b", null, null), paneTranscripts = listOf(answer("a"), answer("b"), emptyList(), emptyList()),
                        onVerifyPaths = { id, paths -> asked += id to paths; paths.toSet() },
                        onDownloadFile = { id, path -> downloaded += id to path; null },
                    )
                }
            }
            repeat(20) { scene.settle() }
            assertEquals(setOf("a" to listOf("out/a.txt"), "b" to listOf("out/b.txt")), asked.toSet())
            scene.click(LINK_X, LINK_Y); scene.settle()
            scene.click(OK_X, OK_Y); repeat(5) { scene.settle() }
            assertEquals(listOf("b" to "out/b.txt"), downloaded.toList())
        }
    }

    /** One theme: a Material theme of the app's own put its light colours over the dark surfaces of [CRTheme]. */
    @Test fun theAppPutsNoSecondThemeInsideAndTellsThePicturesAboutTheInversion() {
        val app = java.io.File("src/commonMain/kotlin/com/clauderemote/ui/App.kt").readText()
        assertTrue("MaterialTheme(" !in app && "ClaudeRemoteTheme" !in app)
        assertTrue("LocalColorsInverted provides (invertColors && !isMobile)" in app)
        assertTrue("themeMode" !in java.io.File("src/commonMain/kotlin/com/clauderemote/ui/SettingsScreen.kt").readText(), "no switch that does nothing")
    }

    private companion object {
        const val LINK_X = 745f; const val LINK_Y = 166f
        const val OK_X = 728f; const val OK_Y = 436f
    }
}
