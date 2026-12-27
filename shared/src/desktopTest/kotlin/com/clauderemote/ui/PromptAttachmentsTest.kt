package com.clauderemote.ui

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.use
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** One press and release at ([x], [y]), then a frame. */
internal fun ImageComposeScene.click(x: Float, y: Float) {
    sendPointerEvent(PointerEventType.Move, Offset(x, y))
    sendPointerEvent(PointerEventType.Press, Offset(x, y))
    sendPointerEvent(PointerEventType.Release, Offset(x, y))
    settle()
}

/** Frames until what the last event started is drawn. */
internal fun ImageComposeScene.settle() = repeat(5) { render(System.nanoTime()).close(); Thread.sleep(5) }

/** F5i J4: an attachment whose name holds a newline stays one attachment. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class PromptAttachmentsTest {
    @Test fun aNewlineInANameDoesNotSplitTheAttachment() {
        val sent = mutableListOf<String>()
        val picks = ArrayDeque(listOf(listOf("/tmp/u/a\nb.txt", "/tmp/u/c.txt"), listOf("/tmp/u/d.txt", "/tmp/u/e\nf.txt")))
        ImageComposeScene(width = 800, height = 300).use { scene ->
            scene.setContent {
                CRTheme(AppearanceState()) {
                    PromptInputBar(emptyList(), onSend = { sent += it }, onSendCommand = { sent += "command" }, onAttachFile = { picks.removeFirst() })
                }
            }
            scene.settle()
            scene.click(24f, 24f)      // "+" of the compact bar
            assertEquals(1, picks.size, "attached")
            scene.click(172f, 66f)     // x on the chip of c.txt
            scene.click(715f, 25f)     // expand
            scene.click(26f, 224f)     // "+" of the expanded editor
            assertEquals(0, picks.size, "attached")
            scene.click(173f, 74f)     // x on the chip of d.txt
            scene.click(750f, 224f)    // Send
        }
        assertEquals(listOf("Read and analyze \"/tmp/u/a\nb.txt\" \"/tmp/u/e\nf.txt\""), sent)
    }
}
