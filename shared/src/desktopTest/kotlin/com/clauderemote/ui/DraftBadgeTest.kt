package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.use
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRDensity
import com.clauderemote.ui.theme.CRTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.jetbrains.skia.Bitmap
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** "rozepsáno" on the rows of the sessions: the other ones with a draft, not the open one. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class DraftBadgeTest {
    private val server = SshServer(id = "s", name = "server", host = "127.0.0.1", username = "u")
    private val sessions = listOf("prvni", "druha", "treti").map {
        ClaudeSession(
            id = it, server = server, folder = "/w/$it", mode = ClaudeMode.YOLO, model = ClaudeModel.DEFAULT, tmuxSessionName = "claude-server-$it",
            connectionType = ConnectionType.SSH, status = SessionStatus.ACTIVE, connectedAt = 1,
        )
    }

    private fun picture(draftOf: String?, density: CRDensity = CRDensity.Regular, list: @Composable () -> Unit): ByteArray {
        val drafts = PromptDrafts(CoroutineScope(Dispatchers.Unconfined))
        draftOf?.let { drafts.of(it).setInput("neco") }
        return ImageComposeScene(400, 500, Density(1f)).use { scene ->
            scene.setContent {
                CRTheme(AppearanceState(density = density)) {
                    CompositionLocalProvider(LocalPromptDrafts provides drafts) { Box(Modifier.fillMaxSize().background(CRTheme.colors.bg)) { list() } }
                }
            }
            repeat(40) { scene.render(it * 50_000_000L) }
            val bitmap = Bitmap().apply { allocN32Pixels(400, 500) }
            scene.render(3_000_000_000L).readPixels(bitmap, 0, 0)
            bitmap.readPixels()!!
        }
    }

    private fun marksOthersOnly(density: CRDensity = CRDensity.Regular, list: @Composable () -> Unit) {
        val none = picture(null, density, list)
        assertTrue(none.contentEquals(picture(null, density, list)), "the picture is the same each time")
        assertFalse(none.contentEquals(picture("druha", density, list)), "a session with a draft")
        assertTrue(none.contentEquals(picture("prvni", density, list)), "the open one shows its field")
        assertTrue(none.contentEquals(picture("zavrena", density, list)))
    }

    @Test fun theDrawer() = marksOthersOnly { SessionDrawer(open = true, sessions = sessions, activeId = "prvni") }

    @Test fun theSidePanel() = marksOthersOnly { Panel() }
    @Test fun theDenseSidePanel() = marksOthersOnly(CRDensity.Dense) { Panel() }

    @Composable private fun Panel() = SessionSidePanel(
        allSessions = mapOf("s" to sessions.map { SessionItem(it.id, it.displayLabel, it.folder, true, it.status, it, null) }), activeTabId = "prvni",
        onTabSwitch = {}, onTabClose = {}, onNewTab = {}, onMenuOpen = {}, onAttachRemote = null,
    )

    @Test fun theLauncherMarksEveryDraft() {
        val list: @Composable () -> Unit = {
            LauncherScreen(emptyList(), sessions, onConnectServer = {}, onAddServer = {}, onEditServer = {}, onDeleteServer = {}, onResumeSession = {}, onNewSession = {}, onSettings = {})
        }
        val none = picture(null, list = list)
        assertFalse(none.contentEquals(picture("prvni", list = list)))
        assertTrue(none.contentEquals(picture("zavrena", list = list)))
    }
}
