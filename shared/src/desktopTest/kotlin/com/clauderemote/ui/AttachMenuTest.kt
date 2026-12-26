package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.use
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.AttachKind
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRTerminalView
import com.clauderemote.ui.theme.CRTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** "+" on the phone opens a menu; on the desktop the file picker, as before. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class AttachMenuTest {
    private val drafts = PromptDrafts(CoroutineScope(Dispatchers.Unconfined))
    private val asked = mutableListOf<String>()
    private var id by mutableStateOf("a")

    /** The bar at the bottom of 360 x 640; "+" is at (24, 616), the items of the open menu above it. */
    private fun bar(phone: Boolean = true, block: ImageComposeScene.() -> Unit) = ImageComposeScene(360, 640).use { scene ->
        scene.setContent {
            CRTheme(AppearanceState()) {
                val session = id
                Box(Modifier.fillMaxSize().background(CRTheme.colors.bg), contentAlignment = Alignment.BottomStart) {
                    PromptInputBar(
                        emptyList(), onSend = {}, onSendCommand = {}, draft = drafts.of(session),
                        onAttachFile = { asked += "picker"; null }, onAttach = if (phone) { kind -> asked += "$session $kind" } else null,
                    )
                }
            }
        }
        scene.settle(); scene.block()
    }
    private fun ImageComposeScene.menu(up: Float = 0f) { click(24f, 616f - up); repeat(20) { settle() } }
    /** From the top. */
    private fun ImageComposeScene.item(n: Int, up: Float = 0f) { click(70f, 616f - up - 16f - 8f - 48f * (3 - n) + 24f); repeat(20) { settle() } }

    @Test fun theMenuOffersThreeWays() = bar {
        for (n in 0..2) { menu(); item(n) }
        assertEquals(listOf("a PHOTO", "a GALLERY", "a FILE"), asked)
    }

    /** The camera and the gallery encode the picture anew, without its place; a file goes as it is. */
    @Test fun theFileItemSaysThatAPhotoKeepsItsPlace() = DrawnScreen(360, 640) {
        CRTheme(AppearanceState()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomStart) {
                Box(contentAlignment = Alignment.Center) { AttachButton(drafts.of("a"), null, { asked += "$it" }, 36.dp, 20.dp); Text("plus") }
            }
        }
    }.use { screen ->
        assertFalse(screen.has("údaji o poloze")); screen.click("plus")
        assertTrue(screen.has("JPEG v originálu i s údaji o poloze"))
        screen.click("JPEG v originálu i s údaji o poloze"); assertEquals(listOf("FILE"), asked)
    }

    @Test fun withoutItThePickerOpensAtOnce() = bar(phone = false) { menu(); assertEquals(listOf("picker"), asked) }

    @Test fun anotherSessionClosesTheMenu() = bar {
        menu(); id = "b"; repeat(20) { settle() }; item(0)
        assertEquals(emptyList(), asked)
        menu(); item(0); assertEquals(listOf("b PHOTO"), asked)
    }

    @Test fun nothingMoreIsAskedWhileAnUploadRuns() = bar {
        val gate = CompletableDeferred<List<String>?>()
        drafts.of("a").attach { gate.await() }; settle()
        menu(NOTICE); item(0, NOTICE)
        assertEquals(emptyList(), asked)
        gate.complete(null); settle(); menu(); item(0); assertEquals(listOf("a PHOTO"), asked)
    }

    @Test fun aFailureThatCanBeRepairedOffersIt() {
        var again = 0; var dropped = 0
        val d = drafts.of("a"); d.deliver { listOf(FailedFiles(listOf("foto.jpg"), { again++ }, { dropped++ })) }
        assertTrue(d.canRetry)
        d.retryFailed(); assertEquals(1 to 0, again to dropped); assertFalse(d.canRetry)
        d.deliver { listOf(FailedFiles(listOf("foto.jpg"), { again++ }, { dropped++ }), FailedFiles(listOf("x"))) }
        assertEquals(listOf("foto.jpg", "x"), d.failed)
        d.attach { null }; assertEquals(1 to 1, again to dropped); assertEquals(emptyList(), d.failed)
    }

    /** From the whole screen: the session is the one whose field it is, also after a switch. */
    @Test fun theScreenGivesTheSessionOfTheField() = ImageComposeScene(700, 800).use { scene ->
        val tabs = listOf("a", "b").map {
            ClaudeSession(
                id = it, server = SshServer(id = "s", name = "server", host = "h", username = "u"), folder = "/w/$it", mode = ClaudeMode.YOLO,
                model = ClaudeModel.DEFAULT, connectionType = ConnectionType.SSH, tmuxSessionName = "claude-server-$it", status = SessionStatus.ACTIVE,
            )
        }
        scene.setContent {
            CRTheme(AppearanceState(terminalView = CRTerminalView.Transcript)) {
                TerminalScreen(
                    tabs = tabs, activeTabId = id, onTabSwitch = {}, onTabClose = {}, onNewTab = {}, onMenuOpen = {}, onSendCommand = {}, onSwitchModel = {},
                    onSendEscape = {}, terminalContent = {}, drafts = drafts, hardwareKeyboard = true, onAttach = { session, kind -> asked += "$session $kind" },
                )
            }
        }
        scene.settle()
        fun ask() {
            // "+" beside the side panel; the first item of the menu above it
            scene.click(254f, 716f); repeat(20) { scene.settle() }
            scene.click(300f, 716f - 16f - 8f - 3 * 48f + 24f); repeat(20) { scene.settle() }
        }
        ask(); id = "b"; scene.settle(); ask()
        assertEquals(listOf("a PHOTO", "b PHOTO"), asked)
    }

    /** The line about the upload lifts the row with "+". */
    private companion object { const val NOTICE = 30f }
}
