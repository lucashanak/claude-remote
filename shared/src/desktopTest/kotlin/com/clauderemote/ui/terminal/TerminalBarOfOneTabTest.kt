package com.clauderemote.ui.terminal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.use
import com.clauderemote.session.service.term.TerminalBar
import com.clauderemote.ui.TerminalNotice
import com.clauderemote.ui.click
import com.clauderemote.ui.settle
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRTheme
import java.awt.Container
import javax.swing.JButton
import javax.swing.JLabel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** Two tabs with an equal bar: the buttons act on the shown tab, and the keys typed into the other one are not shown over it. */
class TerminalBarOfOneTabTest {
    private val bar = TerminalBar("Posledn\u00ed 1 kl\u00e1vesa mo\u017en\u00e1 nedo\u0161la", listOf(TerminalBar.Action.SHOW, TerminalBar.Action.TAKE_OVER))

    private fun Container.all(): List<java.awt.Component> = components.flatMap { listOf(it) + ((it as? Container)?.all() ?: emptyList()) }

    @Test fun inSwing() {
        val taken = ArrayList<String>()
        val pane = TerminalPane({ "tajne z $it" }, {}, { taken += it })
        fun press(label: String) = pane.all().filterIsInstance<JButton>().single { it.text == label }.doClick(0)
        fun text() = pane.all().filterIsInstance<JLabel>().first().text
        pane.show("a", bar); press("Zobrazit")
        assertEquals("tajne z a", text())
        pane.show("a", bar)
        assertEquals("tajne z a", text(), "a redraw of the same tab hides nothing")
        pane.show("b", bar.copy())
        assertEquals(bar.text, text())
        press("P\u0159evz\u00edt"); press("Zobrazit")
        assertEquals(listOf("b"), taken); assertEquals("tajne z b", text())
    }

    @Test fun inCompose() {
        var tab by mutableStateOf("a")
        var asked = false
        val show = TerminalBar(bar.text, listOf(TerminalBar.Action.SHOW))
        ImageComposeScene(width = 600, height = 60) {
            CRTheme(AppearanceState()) { TerminalNotice(tab, show, { asked = true; "XXXXXXXXXXXXXX" }, {}, {}) }
        }.use { scene ->
            // the text only: the button keeps the look of a hovered one
            fun text(): List<Int> {
                scene.settle()
                val map = scene.render(System.nanoTime()).toComposeImageBitmap().toPixelMap()
                return (0 until 60).flatMap { y -> (0 until 150).map { x -> map[x, y].toArgb() } }
            }
            text()
            val plain = text()
            (590 downTo 200 step 10).first { at -> scene.click(at.toFloat(), 24f); asked }
            assertNotEquals(plain, text(), "the keys are shown")
            tab = "b"
            Thread.sleep(100)
            assertEquals(plain, text())
        }
    }
}
