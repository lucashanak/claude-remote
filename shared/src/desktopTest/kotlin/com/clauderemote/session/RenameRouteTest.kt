package com.clauderemote.session

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * davka-fav B: every rename of a session goes one way — [SessionOrchestrator.renameTmuxSession] → the exec builder
 * `ManifestCommands.renameSession` (tmux, the priority mark, the tab's name in memory, the manifest). The side panel's
 * inline rename used to open its own exec channel (a bare `ch.connect`, outside the channel budget) and change nothing
 * but tmux; a source scan keeps a second route from coming back.
 */
class RenameRouteTest {
    private val roots = listOf("src/commonMain", "src/androidMain", "src/desktopMain", "../androidApp/src/main", "../desktopApp/src/main")

    @Test fun noRenameCommandIsBuiltOutsideManifestCommands() {
        val found = mutableListOf<String>()
        for (r in roots) {
            val dir = File(r)
            if (!dir.isDirectory) continue
            dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
                f.readLines().forEachIndexed { i, line ->
                    val t = line.trim()
                    if ("rename-session" in t && !t.startsWith("//") && !t.startsWith("*") && !t.startsWith("/*")) {
                        found += "${f.path}:${i + 1}: $t"
                    }
                }
            }
        }
        val outside = found.filterNot { it.replace(File.separatorChar, '/').startsWith("src/commonMain/kotlin/com/clauderemote/session/service/ManifestCommands.kt:") }
        assertTrue(outside.isEmpty(), "a rename built outside ManifestCommands.renameSession:\n${outside.joinToString("\n")}")
        assertTrue(found.isNotEmpty(), "the scan found the builder itself")
    }

    @Test fun bothUiRenamesGoThroughTheOrchestrator() {
        val app = File("src/commonMain/kotlin/com/clauderemote/ui/App.kt").readText()
        assertEquals(2, Regex("""sessionOrchestrator\.renameTmuxSession\(""").findAll(app).count(), "the rename dialog and the side panel's / terminal's rename")
        val inline = app.substringAfter("onRenameSession = { id, newAlias ->").substringBefore("onReconnect = {")
        assertTrue("sessionOrchestrator.renameTmuxSession(" in inline, inline)
        assertFalse("openChannel" in inline || "connect(" in inline, "no channel of its own: $inline")
    }

    /**
     * kolo 5 W4, kolo 6 X3: a rename that did not happen (refused: the tab's earlier rename is not settled; the server's
     * lock busy; failed) is said to the user — both UI renames hand the outcome to `renameProblem`.
     */
    @Test fun aRefusedRenameIsSaidToTheUser() {
        val app = File("src/commonMain/kotlin/com/clauderemote/ui/App.kt").readText()
        assertEquals(2, Regex("""renameProblem\(sessionOrchestrator\.renameTmuxSession\(""").findAll(app).count(), "both UI renames")
        val problem = app.substringAfter("private fun renameProblem(").substringBefore("\n}\n")
        for (o in listOf("REFUSED_UNSETTLED", "LOCK_BUSY", "FAILED")) assertTrue("RenameOutcome.$o" in problem, "$o is said: $problem")
    }

    /**
     * kolo 6 X4 (ver4-adv N8): the alias changes with the rename, not before it — a refused or failed rename leaves the
     * alias the tab had. No UI path sets it on its own (the orchestrator applies it with the new name). D18: both UI
     * renames set the alias first.
     */
    @Test fun theAliasChangesOnlyWithTheRename() {
        val app = File("src/commonMain/kotlin/com/clauderemote/ui/App.kt").readText()
        assertFalse("tabManager.updateAlias(" in app, "an alias set before the rename's outcome")
        assertEquals(2, Regex("""sessionOrchestrator\.renameTmuxSession\([^\n]*alias = """).findAll(app).count(), "both UI renames pass the alias along")
    }

    /** kolo 5 W5: every rename input takes at most ALIAS_MAX characters (the alias then fits the 4 KB exec budget). */
    @Test fun everyRenameInputIsCappedAtAliasMax() {
        val inputs = mapOf(
            "ui/SessionContextMenu.kt" to "onValueChange = { text = it.take(com.clauderemote.model.TmuxNameParser.ALIAS_MAX) }",
            "ui/TerminalSidePanel.kt" to "onValueChange = { renameText = it.take(com.clauderemote.model.TmuxNameParser.ALIAS_MAX) }",
            "ui/TerminalScreen.kt" to "onValueChange = { renameText = it.take(com.clauderemote.model.TmuxNameParser.ALIAS_MAX) }",
        )
        for ((f, want) in inputs) {
            val src = File("src/commonMain/kotlin/com/clauderemote/$f").readText()
            assertTrue(want in src, "$f: the rename input is not capped")
            assertFalse(Regex("""onValueChange = \{ (text|renameText) = it \}""").containsMatchIn(src), "$f: an uncapped rename input")
        }
        assertEquals(64, com.clauderemote.model.TmuxNameParser.ALIAS_MAX)
    }
}
