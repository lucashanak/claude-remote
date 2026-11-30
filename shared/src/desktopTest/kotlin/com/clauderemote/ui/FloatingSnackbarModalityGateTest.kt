package com.clauderemote.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The undo snackbar's window must not be modal. Compose 1.7.3's DialogWindow always creates a DOCUMENT_MODAL dialog:
 * the main window took no input while the snackbar showed, and on macOS the hover pause never got its pointer Exit,
 * so the close never happened. CI has no display to show a window on, so this reads the source: the snackbar sets
 * MODELESS before the first anchor (until then the dialog stays hidden, and AWT reads the modality when it shows it),
 * excludes itself from modal blocking at the same point (a FloatingDialog opened during the countdown must not take
 * "Vrátit" away), and stays non-focusable. The runtime check (`Window.isModalBlocked` under a FloatingDialog) needs
 * an X display and `--add-opens java.desktop/java.awt`, which the test task does not have.
 */
class FloatingSnackbarModalityGateTest {
    private val path = "src/desktopMain/kotlin/com/clauderemote/ui/components/FloatingSnackbar.desktop.kt"

    /** The file's code lines, comments left out. */
    private fun codeLines(): List<String> = File(path).readLines().map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("//") && !it.startsWith("*") && !it.startsWith("/*") }

    @Test fun theSnackbarIsModelessBeforeItIsFirstShown() {
        val code = codeLines()
        val modeless = code.indexOfFirst { it == "window.modalityType = java.awt.Dialog.ModalityType.MODELESS" }
        assertTrue(modeless >= 0, "FloatingSnackbar no longer makes its dialog modeless")
        assertEquals(1, code.count { "DialogWindow(" in it }, "one DialogWindow, the one made modeless")
        val dialog = code.indexOfFirst { "DialogWindow(" in it }
        val firstAnchor = code.indexOfFirst { it.startsWith("anchor = ") }
        assertTrue(dialog in 0 until modeless, "the modality is set inside the DialogWindow's content")
        assertTrue(firstAnchor > modeless, "the modality is set before the first anchor makes the dialog visible")
        assertTrue(code.none { "modalityType" in it && "MODELESS" !in it }, "no other modality is set")
    }

    @Test fun aModalDialogOpenedDuringTheCountdownDoesNotBlockTheSnackbar() {
        val code = codeLines()
        val excluded = code.indexOfFirst {
            it == "window.modalExclusionType = java.awt.Dialog.ModalExclusionType.APPLICATION_EXCLUDE"
        }
        assertTrue(excluded >= 0, "FloatingSnackbar is no longer excluded from modal blocking")
        val dialog = code.indexOfFirst { "DialogWindow(" in it }
        val firstAnchor = code.indexOfFirst { it.startsWith("anchor = ") }
        assertTrue(dialog in 0 until excluded, "the exclusion is set inside the DialogWindow's content")
        assertTrue(firstAnchor > excluded, "the exclusion is set before the first anchor makes the dialog visible")
        assertTrue(code.none { "modalExclusionType" in it && "APPLICATION_EXCLUDE" !in it }, "no other exclusion is set")
    }

    @Test fun theSnackbarStaysNonFocusable() {
        assertTrue("focusable = false," in codeLines(), "the snackbar must not take the keyboard from the main window")
    }
}
