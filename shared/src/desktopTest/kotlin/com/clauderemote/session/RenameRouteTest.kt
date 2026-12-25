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

    private val builder = "src/commonMain/kotlin/com/clauderemote/session/service/ManifestCommands.kt"

    /**
     * B2 (dodatek 2 P8, RT-01): the one other file allowed to spell the verb. `DenyScan.RPC_FORBIDDEN_TEXT` is the list of
     * texts the CRP deny-scan refuses — it names `rename-session` to keep it OFF the daemon, it builds no command. Only
     * the lines of that list are exempt (see [theDenyScanExceptionIsThatListOnly]); anything else there is still caught.
     */
    private val denyScan = "src/commonMain/kotlin/com/clauderemote/session/service/crp/rpc/DenyScan.kt"

    private fun hits(): List<String> {
        val found = mutableListOf<String>()
        for (r in roots) {
            val dir = File(r)
            if (!dir.isDirectory) continue
            dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
                f.readLines().forEachIndexed { i, line ->
                    val t = line.trim()
                    if ("rename-session" in t && !t.startsWith("//") && !t.startsWith("*") && !t.startsWith("/*")) {
                        found += "${f.path.replace(File.separatorChar, '/')}:${i + 1}: $t"
                    }
                }
            }
        }
        return found
    }

    /** The line numbers of DenyScan.kt's `RPC_FORBIDDEN_TEXT = listOf(` … `)` — the only exempt lines of that file. */
    private fun forbiddenTextLines(): IntRange {
        val lines = File(denyScan).readLines()
        val start = lines.indexOfFirst { it.trim() == "private val RPC_FORBIDDEN_TEXT = listOf(" }
        val end = (start + 1 until lines.size).first { lines[it].trim() == ")" }
        return (start + 1) + 1..end // 1-based, the entries only
    }

    private fun isExempt(hit: String): Boolean {
        if (hit.startsWith("$builder:")) return true
        if (!hit.startsWith("$denyScan:")) return false
        val line = hit.removePrefix("$denyScan:").substringBefore(':').toIntOrNull() ?: return false
        return line in forbiddenTextLines()
    }

    @Test fun noRenameCommandIsBuiltOutsideManifestCommands() {
        val found = hits()
        val outside = found.filterNot { isExempt(it) }
        assertTrue(outside.isEmpty(), "a rename built outside ManifestCommands.renameSession:\n${outside.joinToString("\n")}")
        assertTrue(found.any { it.startsWith("$builder:") }, "the scan found the builder itself")
    }

    /** P8: the DenyScan exception holds for the entries of that one list in that one file — no other file, no other line. */
    @Test fun theDenyScanExceptionIsThatListOnly() {
        val listed = hits().filter { it.startsWith("$denyScan:") }
        assertTrue(listed.isNotEmpty() && listed.all { isExempt(it) }, "the deny-scan list still names the verb: $listed")
        val inList = forbiddenTextLines().first
        assertTrue(isExempt("$denyScan:$inList: \"rename-session\","))
        assertFalse(isExempt("$denyScan:${forbiddenTextLines().last + 3}: val c = \"tmux rename-session -t a b\""), "a builder in DenyScan.kt below the list")
        assertFalse(isExempt("$denyScan:1: val c = \"tmux rename-session -t a b\""), "a builder in DenyScan.kt above the list")
        assertFalse(isExempt("src/commonMain/kotlin/com/clauderemote/session/service/crp/rpc/DenyScan2.kt:27: x"), "another file")
        assertFalse(isExempt("src/commonMain/kotlin/com/clauderemote/other/DenyScan.kt:27: x"), "the same name elsewhere")
        assertFalse(isExempt("../desktopApp/src/main/$denyScan:27: x"), "the path must start at the scanned root")
    }

    @Test fun bothUiRenamesGoThroughTheOrchestrator() {
        val app = File("src/commonMain/kotlin/com/clauderemote/ui/App.kt").readText()
        assertEquals(1, Regex("""sessionOrchestrator\.renameTmuxSession\(""").findAll(app).count(), "one path, renameTab")
        assertTrue("onRenameSession = { id, newAlias -> renameTab(id, newAlias) }," in app, "the side panel's / terminal's rename")
        assertTrue("renameTab(id, trimmed)" in app.substringAfter("RenameSessionDialog(").substringBefore("onDismiss"), "the rename dialog")
        val inline = app.substringAfter("val renameTab: (String, String) -> Unit").substringBefore("\n    }\n")
        assertTrue("sessionOrchestrator.renameTmuxSession(" in inline, inline)
        assertFalse("openChannel" in inline || "connect(" in inline, "no channel of its own: $inline")
    }

    /**
     * kolo 5 W4, kolo 6 X3: a rename that did not happen (refused: the tab's earlier rename is not settled; the server's
     * lock busy; failed) is said to the user — `renameTab`, behind both UI renames, hands the outcome to `renameProblem`.
     */
    @Test fun aRefusedRenameIsSaidToTheUser() {
        val app = File("src/commonMain/kotlin/com/clauderemote/ui/App.kt").readText()
        val path = app.substringAfter("val renameTab: (String, String) -> Unit").substringBefore("\n    }\n")
        assertTrue("val outcome = sessionOrchestrator.renameTmuxSession(" in path, path)
        assertTrue("val problem = renameProblem(outcome) ?: return@launch" in path && "renameRetry = alias to problem" in path && "else connectionError = problem" in path, path)
        assertTrue("if (outcome == com.clauderemote.session.service.RenameOutcome.NOT_KNOWN) quickNotice = RENAME_NOT_CONFIRMED" in path, path)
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
        assertEquals(1, Regex("""sessionOrchestrator\.renameTmuxSession\([^\n]*alias = """).findAll(app).count(), "the one path passes the alias along")
    }

    /** kolo 5 W5: every rename input takes at most ALIAS_MAX characters (the alias then fits the 4 KB exec budget). */
    @Test fun everyRenameInputIsCappedAtAliasMax() {
        val inputs = mapOf(
            "ui/SessionContextMenu.kt" to "onValueChange = { text = cappedField(it, max) }",
            "ui/TerminalSidePanel.kt" to "onValueChange = { renameText = it.take(com.clauderemote.model.TmuxNameParser.ALIAS_MAX) }",
            "ui/TerminalScreen.kt" to "onValueChange = { renameText = it.take(com.clauderemote.model.TmuxNameParser.ALIAS_MAX) }",
        )
        for ((f, want) in inputs) {
            val src = File("src/commonMain/kotlin/com/clauderemote/$f").readText()
            assertTrue(want in src, "$f: the rename input is not capped")
            assertFalse(Regex("""onValueChange = \{ (text|renameText) = it \}""").containsMatchIn(src), "$f: an uncapped rename input")
        }
        assertTrue("val max = com.clauderemote.model.TmuxNameParser.ALIAS_MAX" in File("src/commonMain/kotlin/com/clauderemote/ui/SessionContextMenu.kt").readText())
        assertEquals(64, com.clauderemote.model.TmuxNameParser.ALIAS_MAX)
    }
}
