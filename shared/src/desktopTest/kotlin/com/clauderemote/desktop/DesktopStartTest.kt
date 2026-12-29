package com.clauderemote.desktop

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import java.io.File
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * One start of the desktop app ended in "Reading a state that was created after the snapshot was taken" (28. 12. 2026): the first output of a
 * terminal made `TerminalScroll`, and with it its Compose states, while the first composition was running.
 */
class DesktopStartTest {
    private val root = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }.first { File(it, "desktopApp/src").isDirectory }

    /** What `TerminalScroll` is: a holder made by whoever touches it first. */
    private class Holder { val scrolledUp = mutableStateOf(false) }

    /** The composition stands in its snapshot while a terminal's thread touches the holder. */
    private fun composes(createdFirst: Boolean): Boolean {
        val holder = lazy { Holder() }
        if (createdFirst) holder.value
        val composition = Snapshot.takeMutableSnapshot()
        try {
            thread { holder.value.scrolledUp.value }.join()
            return composition.enter { holder.value.scrolledUp.value }
        } finally {
            composition.dispose()
        }
    }

    @Test fun aStateMadeBehindTheFirstCompositionEndsIt() {
        assertFailsWith<IllegalStateException> { composes(createdFirst = false) }
        assertEquals(false, composes(createdFirst = true))
    }

    @Test fun mainMakesTheStatesOfTheTerminalBeforeTheFirstComposition() {
        val main = File(root, "desktopApp/src/main/kotlin/com/clauderemote/Main.kt").readText().substringAfter("\nfun main() {").substringBefore("\n}\n")
        assertTrue(main.indexOf("TerminalScroll.create()") in 0 until main.indexOf("runApp()"), main)
    }

    /** Another object with a state of its own needs the same thought: who touches it first? `PowerSaving` is touched by compositions only. */
    @Test fun noOtherObjectHoldsAState() {
        val state = Regex("""^    (private |internal )?va[lr] \w+.*\bmutable\w*State(List|Map)?Of\b""")
        val holders = listOf("desktopApp/src/main", "shared/src/commonMain", "shared/src/desktopMain").flatMap { dir ->
            File(root, dir).walkTopDown().filter { it.extension == "kt" }.flatMap { file ->
                var inside: String? = null
                file.readLines().mapNotNull { line ->
                    if (line.isNotEmpty() && line[0].isLetter()) inside = Regex("""^(?:private |internal |data )*object (\w+)""").find(line)?.groupValues?.get(1)
                    inside?.takeIf { state.containsMatchIn(line) }
                }
            }
        }.toSet()
        assertEquals(setOf("TerminalScroll", "PowerSaving"), holders)
    }
}
