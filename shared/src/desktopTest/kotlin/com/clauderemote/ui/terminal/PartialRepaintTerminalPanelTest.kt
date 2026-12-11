package com.clauderemote.ui.terminal

import com.jediterm.terminal.TerminalColor
import com.jediterm.terminal.TextStyle
import com.jediterm.terminal.model.JediTerminal
import com.jediterm.terminal.model.StyleState
import com.jediterm.terminal.model.TerminalTextBuffer
import com.jediterm.terminal.ui.JediTermWidget
import com.jediterm.terminal.ui.TerminalPanel
import com.jediterm.terminal.ui.settings.DefaultSettingsProvider
import com.jediterm.terminal.ui.settings.SettingsProvider
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.util.EnumSet
import javax.swing.SwingUtilities
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The partial repaint against jediterm 3.64 itself: a "screen" image gets only what [PartialRepaintTerminalPanel]
 * asks Swing to repaint, and after every change it must equal, pixel for pixel, a full paint of the same terminal.
 */
class PartialRepaintTerminalPanelTest {

    private class Widget(settings: SettingsProvider) : JediTermWidget(COLS, ROWS, settings) {
        override fun createTerminalPanel(
            settingsProvider: SettingsProvider, styleState: StyleState, terminalTextBuffer: TerminalTextBuffer,
        ): TerminalPanel = PartialRepaintTerminalPanel(settingsProvider, terminalTextBuffer, styleState)

        val panel get() = terminalPanel as PartialRepaintTerminalPanel
        val term get() = terminal as JediTerminal
    }

    private class Rig(fontSize: Float = 14f, val scale: Double = 1.0) {
        var now = 1_000_000_000_000L
        val widget = Widget(object : DefaultSettingsProvider() {
            override fun getTerminalFontSize(): Float = fontSize
        })
        val panel = widget.panel
        val term = widget.term
        val w: Int
        val h: Int
        val screen: BufferedImage

        init {
            panel.clock = { now }
            w = panel.pixelWidth
            h = panel.pixelHeight
            panel.setSize(w, h)
            screen = BufferedImage(px(w), px(h), BufferedImage.TYPE_INT_RGB)
        }

        fun px(v: Int) = Math.ceil(v * scale).toInt()

        private fun graphics(img: BufferedImage): Graphics2D =
            (img.createGraphics() as Graphics2D).apply { if (scale != 1.0) scale(scale, scale) }

        /** What a full paint of the terminal looks like now (nothing recorded). */
        fun expected(): BufferedImage {
            val img = BufferedImage(px(w), px(h), BufferedImage.TYPE_INT_RGB)
            val g = graphics(img)
            g.clip = Rectangle(0, 0, w, h)
            try { panel.paintUnrecorded(g) } finally { g.dispose() }
            return img
        }

        /** Paints [clip] (null = all, in the panel's own coordinates) onto the screen the way Swing would. */
        fun paint(clip: Rectangle?) {
            val g = graphics(screen)
            g.clip = clip ?: Rectangle(0, 0, w, h)
            try { panel.paintComponent(g) } finally { g.dispose() }
        }

        /** One frame: what the panel plans, painted. Returns the band (null = full, empty = nothing). */
        fun frame(): Rectangle? {
            now += 100_000_000
            val band = panel.planFrame()
            when {
                band == null -> paint(null)
                !band.isEmpty -> paint(band)
            }
            return band
        }

        fun assertScreenIsCurrent(what: String) {
            val exp = expected()
            for (y in 0 until screen.height) for (x in 0 until screen.width) {
                if (screen.getRGB(x, y) != exp.getRGB(x, y)) {
                    fail("$what (scale $scale): pixel ($x,$y) row ${(y / scale).toInt() * ROWS / h} shows " +
                        "${Integer.toHexString(screen.getRGB(x, y))}, a full paint ${Integer.toHexString(exp.getRGB(x, y))}")
                }
            }
        }

        fun rowH() = h / ROWS

        fun write(col: Int, row: Int, text: String, style: TextStyle = TextStyle()) {
            term.characterAttributes(style)
            term.cursorPosition(col + 1, row + 1)
            term.writeCharacters(text)
        }
    }

    private fun onEdt(block: () -> Unit) {
        var err: Throwable? = null
        SwingUtilities.invokeAndWait { try { block() } catch (t: Throwable) { err = t } }
        err?.let { throw it }
    }

    private fun fill(rig: Rig) {
        for (r in 0 until ROWS - 1) rig.write(0, r, "line $r " + "abcdefghij".repeat(6).take(60 - r))
    }

    @Test
    fun aChangedRowRepaintsOnlyItsBandAndTheScreenMatchesAFullPaint() = onEdt {
        assertTrue(PartialRepaintTerminalPanel.supported, "jediterm lacks a field the planner reads")
        val rig = Rig()
        fill(rig)
        assertNull(rig.frame(), "the first frame is full")
        rig.assertScreenIsCurrent("first frame")
        val fullOps = rig.panel.lastPaintStats!!.drawn

        // Claude's spinner two rows above its input box, the cursor back in the box (row 22) afterwards.
        rig.write(10, 20, "✻ Thinking… (3s)", TextStyle(TerminalColor.index(3), null))
        rig.term.cursorPosition(1, 23)
        val band = assertNotNull(rig.frame(), "one changed row is a partial frame")
        assertEquals(Rectangle(0, 20 * rig.rowH() - 1, rig.w, 4 * rig.rowH() + 1), band, "rows 20 to 23: the spinner, the cursor and the rows under them, and the pixel row above")
        rig.assertScreenIsCurrent("after one row")
        val partialOps = rig.panel.lastPaintStats!!.drawn
        assertTrue(partialOps * 3 < fullOps, "the partial frame drew $partialOps ops, the full one $fullOps")
    }

    @Test
    fun nothingChangedAsksForNoPaintButTheCursorRowsStill() = onEdt {
        val rig = Rig()
        fill(rig)
        rig.frame()
        val band = rig.panel.planFrame()
        assertNotNull(band)
        // The cursor's row (and the one under it) is always in the band: its blink is not in the rows.
        assertEquals(2 * rig.rowH() + 1, band.height, "band $band: the cursor row, the one under it, the pixel row above")
        rig.assertScreenIsCurrent("idle")
    }

    @Test
    fun aRowAPaintOfAnotherRegionMissedIsRepaintedLater() = onEdt {
        val rig = Rig()
        fill(rig)
        rig.frame()
        rig.write(4, 5, "changed while Swing painted rows 10-11 for another reason")
        rig.term.cursorPosition(1, 23)
        rig.paint(Rectangle(0, 10 * rig.rowH(), rig.w, 2 * rig.rowH()))
        rig.frame()
        rig.assertScreenIsCurrent("after a foreign paint")
    }

    @Test
    fun aSelectionOrFindHighlightThatGoesAwayWithoutInputLeavesNothing() = onEdt {
        val rig = Rig()
        fill(rig)
        rig.frame()
        rig.panel.selectAll()
        assertNull(rig.frame(), "a selection on screen")
        rig.assertScreenIsCurrent("with a selection")
        // Output takes the selection away (jediterm's scrollArea → updateSelection(null)), no input.
        TerminalPanel::class.java.getDeclaredMethod("updateSelection", com.jediterm.terminal.model.TerminalSelection::class.java)
            .apply { isAccessible = true }.invoke(rig.panel, null)
        rig.write(2, 3, "x")
        rig.frame()
        rig.assertScreenIsCurrent("after the selection went away")

        // jediterm's own search (package-private), as its find bar runs it.
        val find = Class.forName("com.jediterm.terminal.ui.TerminalSearchUtil")
            .getDeclaredMethod("searchInTerminalTextBuffer", TerminalTextBuffer::class.java, String::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(null, rig.panel.terminalTextBuffer, "abc", true) as com.jediterm.terminal.SubstringFinder.FindResult?
        assertNotNull(find, "the screen holds \"abc\"")
        rig.panel.setFindResult(find)
        assertNull(rig.frame(), "a find result on screen")
        rig.assertScreenIsCurrent("with a find result")
        rig.panel.setFindResult(null)
        assertNull(rig.frame(), "the frame that takes the highlight away")
        rig.assertScreenIsCurrent("after the find result went away")
    }

    @Test
    fun aRowWrittenBetweenPlanAndPaintIsNotTakenForCurrentWhenItHangsIntoTheNextRow() = onEdt {
        // A small font: the underline (baseline + 3) falls into the first pixel row of the row under it.
        val rig = Rig(fontSize = 8f)
        fill(rig)
        rig.write(0, 10, "x")
        rig.frame()
        rig.frame()
        rig.write(0, 10, "y")
        val band = assertNotNull(rig.panel.planFrame())
        // Output between the plan and the paint: underlined text in the band's last row, the cursor back on row 10.
        rig.write(0, 11, "____ under ____", TextStyle(null, null, EnumSet.of(TextStyle.Option.UNDERLINED)))
        rig.term.cursorPosition(1, 11)
        rig.paint(band)
        rig.frame()
        rig.assertScreenIsCurrent("after output between a plan and its paint")
    }

    @Test
    fun anOverhangIntoARowWithoutALineIsRepaintedOnTheNextFrame() = onEdt {
        // Row 23 has no line (fill writes rows 0..22): only jediterm's first fillRect paints it, before any glyph,
        // so an underline of row 22 that hangs into it stays visible in a full paint too.
        val rig = Rig(fontSize = 8f)
        fill(rig)
        rig.write(0, 10, "x")
        rig.frame()
        rig.frame()
        rig.write(0, 21, "y")
        rig.term.cursorPosition(1, 11)
        val band = assertNotNull(rig.panel.planFrame())
        assertTrue(band.y + band.height == 23 * rig.rowH(), "the band ends with row 22: $band")
        rig.write(0, 22, "____ under ____", TextStyle(null, null, EnumSet.of(TextStyle.Option.UNDERLINED)))
        rig.term.cursorPosition(1, 11)
        rig.paint(band)
        rig.frame()
        rig.assertScreenIsCurrent("after an overhang into a row without a line")
    }

    @Test
    fun repaintsReachSwingAsTheBandAndAnIdleFullFrameFollows() {
        val asked = java.util.Collections.synchronizedList(mutableListOf<Rectangle>())
        lateinit var rig: Rig
        val previous = javax.swing.RepaintManager.currentManager(null as javax.swing.JComponent?)
        onEdt {
            rig = Rig()
            javax.swing.RepaintManager.setCurrentManager(object : javax.swing.RepaintManager() {
                override fun addDirtyRegion(c: javax.swing.JComponent?, x: Int, y: Int, w: Int, h: Int) {
                    if (c === rig.panel) asked += Rectangle(x, y, w, h)
                }
            })
            rig.panel.idleFullMs = 50
            fill(rig)
            rig.frame()
            rig.write(10, 20, "spinner")
            rig.term.cursorPosition(1, 23)
            rig.now += 100_000_000
            val band = assertNotNull(rig.panel.planFrame())
            rig.panel.repaint(0, 0, 0, rig.w, rig.h)
            assertEquals(listOf(band), asked.toList(), "Swing is asked for the band only")
            rig.paint(band)
            asked.clear()
        }
        try {
            Thread.sleep(400)
            // jediterm's own timer may ask for the cursor's rows meanwhile; the idle full frame comes last.
            onEdt { assertEquals(Rectangle(0, 0, rig.w, rig.h), asked.lastOrNull(), "the idle full frame: $asked") }
        } finally {
            onEdt { javax.swing.RepaintManager.setCurrentManager(previous) }
        }
    }

    @Test
    fun selectionInputScrollSizeAndBlinkRepaintEverything() = onEdt {
        val rig = Rig()
        fill(rig)
        rig.frame()

        rig.panel.selectAll()
        assertNull(rig.panel.planFrame(), "a selection")
        TerminalPanel::class.java.getDeclaredMethod("updateSelection", com.jediterm.terminal.model.TerminalSelection::class.java)
            .apply { isAccessible = true }.invoke(rig.panel, null)
        rig.frame()

        rig.panel.dispatchEvent(java.awt.event.MouseEvent(rig.panel, java.awt.event.MouseEvent.MOUSE_MOVED, 0, 0, 5, 5, 0, false))
        assertNull(rig.panel.planFrame(), "input in the last second")
        rig.now += PartialRepaintTerminalPanel.INPUT_QUIET_MS * 1_000_000 + 1
        rig.frame()

        rig.write(0, ROWS - 1, "x")
        rig.term.newLine(); rig.term.newLine()
        assertNull(rig.frame(), "a scroll moves every row")
        rig.assertScreenIsCurrent("after a scroll")

        rig.write(3, 5, "blink", TextStyle(null, null, EnumSet.of(TextStyle.Option.SLOW_BLINK)))
        assertNull(rig.panel.planFrame(), "blinking text on screen")
        rig.write(3, 5, "     ")
        rig.frame()

        rig.now += PartialRepaintTerminalPanel.FULL_EVERY_MS * 1_000_000 + 1
        assertNull(rig.panel.planFrame(), "no full frame for too long")
        rig.frame()

        rig.panel.setSize(rig.w - 10, rig.h)
        assertNull(rig.panel.planFrame(), "a resize")
    }

    @Test
    fun randomChangesNeverLeaveAStaleScreen() = randomChanges(1.0, 400)

    @Test
    fun randomChangesOnARetinaScreen() = randomChanges(2.0, 150)

    @Test
    fun randomChangesAtAFractionalScale() = randomChanges(1.25, 150)

    private fun randomChanges(scale: Double, steps: Int) = onEdt {
        val styles = listOf(
            TextStyle(),
            TextStyle(TerminalColor.index(1), null),
            TextStyle(TerminalColor.index(2), TerminalColor.index(4)),
            TextStyle(null, null, EnumSet.of(TextStyle.Option.UNDERLINED)),
            TextStyle(TerminalColor.rgb(200, 120, 40), null, EnumSet.of(TextStyle.Option.BOLD)),
            TextStyle(null, null, EnumSet.of(TextStyle.Option.INVERSE)),
            TextStyle(null, null, EnumSet.of(TextStyle.Option.ITALIC, TextStyle.Option.UNDERLINED)),
        )
        val texts = listOf("x", "hello", "    ", "✻ Thinking…", "日本語テキスト", "🙂 emoji", "│ box ─┼─", "gjpqy|ÅÉ", "")
        val rnd = Random(20261211)
        val rig = Rig(scale = scale)
        fill(rig)
        rig.frame()
        var partial = 0
        repeat(steps) { step ->
            when (rnd.nextInt(10)) {
                in 0..5 -> rig.write(rnd.nextInt(COLS - 4), rnd.nextInt(ROWS), texts.random(rnd), styles.random(rnd))
                6 -> rig.term.cursorPosition(rnd.nextInt(COLS) + 1, rnd.nextInt(ROWS) + 1)
                7 -> { rig.term.cursorPosition(1, rnd.nextInt(ROWS) + 1); rig.term.eraseInLine(2) }
                8 -> { rig.term.cursorPosition(1, ROWS); rig.term.newLine() }
                else -> {}
            }
            val band = rig.frame()
            if (band != null) partial++
            rig.assertScreenIsCurrent("step $step")
        }
        assertTrue(partial > steps / 2, "only $partial of $steps frames were partial")
    }

    private companion object {
        const val COLS = 80
        const val ROWS = 24
    }
}
