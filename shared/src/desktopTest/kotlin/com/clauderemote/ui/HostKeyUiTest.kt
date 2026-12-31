package com.clauderemote.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.background
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.clauderemote.connection.HostKeyMismatchException
import com.clauderemote.connection.HostKeyPins
import com.clauderemote.connection.PinnedHostKey
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HostKeyUiTest {

    private val saved = PinnedHostKey("ssh-ed25519", "AAAAC3NzaC1lZDI1NTE5")
    private val offered = PinnedHostKey("ssh-ed25519", "AAAAC3NzaC1lZDI1NTE2")
    private val changed = HostKeyMismatchException("a", "devbox", "192.168.1.20:22", saved, offered)
    private val damaged = HostKeyMismatchException("a", "devbox", "192.168.1.20:22", null, offered)

    /** Where the content starts and where its own status-bar padding puts its first line, for a 40 px "status bar". */
    private fun layout(refusals: List<HostKeyMismatchException>): Pair<Float, Float> {
        val bar = WindowInsets(0, 40, 0, 0)
        var box = -1f
        var line = -1f
        render(600, 800, null) {
            HostKeyBannerLayout(refusals, {}, bar) {
                Box(Modifier.fillMaxSize().onGloballyPositioned { box = it.positionInRoot().y }) {
                    Box(Modifier.windowInsetsPadding(bar).onGloballyPositioned { line = it.positionInRoot().y })
                }
            }
        }
        return box to line
    }

    /** Android's snackbar is such a second child; the desktop's is a window and would not show it. */
    @Test
    fun whatIsDrawnOverTheScreensLeavesThemTheirHeight() {
        val heights = mutableMapOf<String, Int>()
        for (refusals in listOf(emptyList(), listOf(changed))) {
            render(600, 800, null) {
                HostKeyBannerLayout(refusals, {}, WindowInsets(0, 40, 0, 0)) {
                    Box(Modifier.fillMaxSize().onGloballyPositioned { heights["screen"] = it.size.height })
                    Box(Modifier.fillMaxSize().onGloballyPositioned { heights["over"] = it.size.height })
                }
            }
            assertTrue(heights["screen"]!! > 600, "$heights")
            assertEquals(heights["over"], heights["screen"])
        }
    }

    @Test
    fun withoutABannerTheLayoutIsAsBefore() {
        assertEquals(0f to 40f, layout(emptyList()))
    }

    @Test
    fun theBannerStartsBelowTheStatusBarAndTheContentDoesNotPadTwice() {
        val (box, line) = layout(listOf(changed))
        assertTrue(box > 40f, "below the bar and the banner text: $box")
        assertEquals(box, line, "the content must not pad for the status bar again")
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun render(width: Int, height: Int, name: String?, content: @Composable () -> Unit) {
        val scene = ImageComposeScene(width, height, Density(1f)) { CRTheme(AppearanceState()) { content() } }
        try {
            val image = scene.render()
            val dir = File("build/host-key-shots").apply { mkdirs() }
            if (name != null) File(dir, name).writeBytes(image.encodeToData()!!.bytes)
        } finally {
            scene.close()
        }
    }

    @Test
    fun theBannerSaysWhatHappenedInTwoLinesAndOpensTheEditor() {
        assertEquals("devbox: host key CHANGED, not connecting", hostKeyBannerText(changed))
        assertEquals("devbox: saved host key is damaged, not connecting", hostKeyBannerText(damaged))
        val long = HostKeyMismatchException("a", "a-very-long-name-of-a-server-in-the-basement", "h:22", saved, offered)
        assertTrue("CHANGED" in hostKeyBannerText(long) && hostKeyBannerText(long).length < 60, hostKeyBannerText(long))
        val opened = mutableListOf<String>()
        formScene(320, 640, font = 1.6f, content = { HostKeyBannerLayout(listOf(long), { opened += it }, WindowInsets(0, 0, 0, 0)) {} }) {
            assertTrue(bounds("CHANGED").height < 70f, "two lines at most: ${bounds("CHANGED")}")
            click("CHANGED")
        }
        assertEquals(listOf("a"), opened)
    }

    /** A key a store reads back: unlike [offered], its blob really names its type. */
    private val other = PinnedHostKey("ssh-ed25519", "AAAAC3NzaC1lZDI1NTE5AAAA")

    /** The section with the pins of a real store, refused as a connect would. */
    private fun refused(act: suspend FormStage.(decided: List<String>, pins: HostKeyPins) -> Unit) {
        com.clauderemote.storage.ServerStorage(com.clauderemote.storage.FakeKeyValueStore())
        val pins = HostKeyPins.current!!
        HostKeyPins.clearBlocks()
        try {
            pins.accept("a", "devbox", "192.168.1.20:22", saved)
            pins.accept("a", "devbox", "192.168.1.20:22", other)
            val decided = mutableListOf<String>()
            formScene(420, 700, content = { HostKeySection("a") { decided += it } }) { act(decided, pins) }
        } finally {
            HostKeyPins.clearBlocks()
        }
    }

    @Test
    fun aDoubleTapAnywhereOnTrustNeverAcceptsTheKey() {
        for (at in listOf(0.05f, 0.5f, 0.95f)) refused { decided, pins ->
            val b = bounds("Trust new key")
            val x = b.left + b.width * at
            repeat(2) { tap(x, b.center.y) }
            assertEquals(emptyList(), decided)
            assertEquals(saved, pins.saved("a"), "tapped twice at $at")
        }
    }

    @Test
    fun cancelTakesTheQuestionBackAndSaveThisKeyAcceptsOnce() = refused { decided, pins ->
        click("Trust new key")
        click("Cancel")
        assertTrue(shows("Trust new key") && !shows("Save this key"))
        click("Trust new key")
        click("Save this key")
        assertEquals(listOf("a"), decided)
        assertEquals(other, pins.saved("a"))
        assertTrue(shows("Key saved, reconnecting"))
    }

    /** Pictures for the user (build/host-key-shots). */
    @Test
    fun pictures() {
        render(420, 420, "banner.png") {
            Column(Modifier.fillMaxSize().background(CRTheme.colors.bg)) {
                HostKeyBannerLayout(listOf(changed), {}, WindowInsets(0, 0, 0, 0)) {
                    Text("devbox / terminal or chat", style = CRType.bodyDim, color = CRTheme.colors.textDim, modifier = Modifier.padding(12.dp))
                }
            }
        }
        render(420, 560, "dialog-changed.png") {
            Box(Modifier.fillMaxSize().background(CRTheme.colors.surface).padding(16.dp)) { HostKeyRefusalSection(changed, false, {}, {}, {}) }
        }
        render(420, 620, "dialog-confirm.png") {
            Box(Modifier.fillMaxSize().background(CRTheme.colors.surface).padding(16.dp)) { HostKeyRefusalSection(changed, true, {}, {}, {}) }
        }
        render(420, 460, "dialog-damaged.png") {
            Box(Modifier.fillMaxSize().background(CRTheme.colors.surface).padding(16.dp)) { HostKeyRefusalSection(damaged, false, {}, {}, {}) }
        }
    }
}
