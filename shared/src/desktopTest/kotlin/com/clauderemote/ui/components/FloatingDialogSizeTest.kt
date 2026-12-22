package com.clauderemote.ui.components

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.use
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRThemeSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The desktop dialog's size: as tall as its content, at most the screen, then a scrollbar. It was 400×560 whatever it
 * held, and the "..." menu's last entries (Restart Claude Code among them) sat below the edge unseen.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class FloatingDialogSizeTest {
    private val rowHeight = 40

    /** Size the packed window asks for, and the scroll state in a window of exactly that size. */
    private fun measure(rows: Int, maxHeight: Int): Pair<IntSize, ScrollState> {
        val scroll = ScrollState(0)
        ImageComposeScene(width = 2000, height = 5000).use { scene ->
            scene.setContent {
                CRTheme(AppearanceState()) {
                    val theme = CRThemeSnapshot.current()
                    Box(Modifier.packedDialogSize(400.dp, maxHeight.dp)) {
                        FloatingDialogCard(
                            theme, Modifier, null,
                            { Column { repeat(rows) { Box(Modifier.fillMaxWidth().height(rowHeight.dp)) } } },
                            null, {}, scroll,
                        )
                    }
                }
            }
            val size = scene.calculateContentSize()
            scene.constraints = androidx.compose.ui.unit.Constraints(maxWidth = size.width, maxHeight = size.height)
            scene.render()
            return size to scroll
        }
    }

    @Test fun `a menu taller than the old window is shown whole`() {
        val (size, scroll) = measure(rows = 20, maxHeight = 1000)
        assertEquals(IntSize(400, 20 * rowHeight + 24 + 24 + 16), size)
        assertEquals(0, scroll.maxValue, "everything fits, nothing to scroll")
    }

    @Test fun `a short dialog is only as tall as its content`() {
        val (size, _) = measure(rows = 2, maxHeight = 1000)
        assertEquals(IntSize(400, 2 * rowHeight + 24 + 24 + 16), size)
    }

    @Test fun `on a low screen the dialog stops at the limit and scrolls`() {
        val (size, scroll) = measure(rows = 20, maxHeight = 500)
        assertEquals(IntSize(400, 500), size)
        assertTrue(scroll.maxValue > 0, "the rest is reachable by scrolling")
    }
}
