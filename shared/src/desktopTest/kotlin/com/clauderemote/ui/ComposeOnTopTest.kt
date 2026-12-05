package com.clauderemote.ui

import com.clauderemote.ui.components.ComposeLayerProbe
import com.clauderemote.ui.components.ComposeOnTopRepaintManager
import java.awt.Rectangle
import javax.swing.JPanel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Native Wayland: a terminal repaint is painted from the ComposePanel while a menu, dialog or drawer covers the
 * terminal, so Compose stays on top (menus flashed for one frame in v1.0.588–591); otherwise it stays on the
 * terminal, which keeps a scrolling terminal from re-rendering the whole Compose scene. The paint itself needs a
 * display; this checks the routing and that the reflective path into Compose still exists in the Compose version we
 * build with.
 */
class ComposeOnTopTest {
    private val root = JPanel(null).apply { setBounds(0, 0, 1000, 700) }
    private val holder = JPanel(null).apply { setBounds(20, 120, 900, 500) }
    private val terminal = JPanel(null).apply { setBounds(5, 7, 800, 400) }

    init {
        root.add(holder); holder.add(terminal)
    }

    @Test fun aCoveredTerminalRepaintGoesToTheRootInItsCoordinates() {
        val r = ComposeOnTopRepaintManager.redirect(root, terminal, 10, 20, 30, 40) { true }
        assertEquals(Rectangle(35, 147, 30, 40), r)
    }

    @Test fun aCompletelyDirtyTerminalIsClampedToItsBounds() {
        // markCompletelyDirty passes Int.MAX_VALUE: unclamped, the offset overflowed and Swing dropped it.
        val r = ComposeOnTopRepaintManager.redirect(root, terminal, 0, 0, Int.MAX_VALUE, Int.MAX_VALUE) { true }
        assertEquals(Rectangle(25, 127, 800, 400), r)
    }

    @Test fun anUncoveredTerminalRepaintStaysOnTheTerminal() {
        assertNull(ComposeOnTopRepaintManager.redirect(root, terminal, 10, 20, 30, 40) { false })
    }

    @Test fun theRootAndComponentsOutsideItAreLeftAlone() {
        var asked = 0
        val covered = { asked++; true }
        assertNull(ComposeOnTopRepaintManager.redirect(root, root, 0, 0, 10, 10, covered))
        assertNull(ComposeOnTopRepaintManager.redirect(root, JPanel(), 0, 0, 10, 10, covered))
        assertNull(ComposeOnTopRepaintManager.redirect(root, terminal, 0, 0, 0, 10, covered))
        assertEquals(0, asked, "nothing to redirect: the overlay check is not even run")
    }

    @Test fun theComposeLayerPathExistsInThisComposeVersion() {
        // Null would mean a Compose upgrade moved the internals: menus would stay right, but every terminal repaint
        // would re-render Compose (the CPU the terminal frame cap saves). Update ComposeLayerProbe.resolve then.
        assertNotNull(ComposeLayerProbe.resolve(), "ComposePanel._composeContainer.mediator.scene\$delegate")
        // The scene's list is looked up per runtime class: pin the class the same-canvas scene uses.
        Class.forName("androidx.compose.ui.scene.CanvasLayersComposeSceneImpl").getDeclaredField("layers")
    }

    @Test fun aPanelThatWasNeverShownHasNoOpenLayer() {
        var open: Boolean? = null
        javax.swing.SwingUtilities.invokeAndWait {
            open = ComposeLayerProbe(androidx.compose.ui.awt.ComposePanel()).anyOpen()
        }
        assertEquals(false, open, "no container yet = nothing covers the terminal (not the always-covered fallback)")
    }
}
