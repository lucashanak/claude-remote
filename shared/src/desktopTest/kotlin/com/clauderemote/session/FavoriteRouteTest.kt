package com.clauderemote.session

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * davka-fav R4, R5, R7: where the app drops a priority mark (★) and where it forgets a server's marks is Compose
 * wiring in `App.kt`, which no test drives. A source scan keeps the calls where they belong:
 *  - a close drops the ★ only through the orchestrator's pending close, AFTER the undo window and the close itself
 *    ([SessionOrchestrator.pendingCloses]); a call in the UI's close path would drop it for a close that is undone;
 *  - the Connect screen's kill drops it once the kill ran (a new session of the name would inherit it otherwise);
 *  - every deletion of a server forgets that server's marks on this device.
 */
class FavoriteRouteTest {
    private val app = File("src/commonMain/kotlin/com/clauderemote/ui/App.kt").readText()
    private val orchestrator = File("src/commonMain/kotlin/com/clauderemote/session/SessionOrchestrator.kt").readText()
    private val roots = listOf("src/commonMain", "src/androidMain", "src/desktopMain", "../androidApp/src/main", "../desktopApp/src/main")

    private fun callers(call: String): List<String> {
        val found = mutableListOf<String>()
        for (r in roots) {
            val dir = File(r)
            if (!dir.isDirectory) continue
            dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
                f.readLines().forEachIndexed { i, line ->
                    val t = line.trim()
                    if (call in t && !t.startsWith("//") && !t.startsWith("*")) found += "${f.path.replace(File.separatorChar, '/')}:${i + 1}"
                }
            }
        }
        return found
    }

    @Test fun aCloseDropsTheMarkOnlyAfterItReallyHappened() {
        val sites = callers("favorites.removeAfterClose(")
        assertEquals(2, sites.size, "the pending close's forget and the Connect screen's kill, nothing else: $sites")
        val forget = orchestrator.substringAfter("val pendingCloses = PendingCloses(").substringBefore("closeCheck =")
        val join = forget.indexOf("persistence.forgetSession(id, userInitiated = true)?.join()")
        val drop = forget.indexOf("favorites.removeAfterClose(")
        assertTrue(join >= 0 && drop > join, "the drop follows the close's own exec inside the forget:\n$forget")
        assertTrue(app.substringAfter("fun beginTabClose(").substringBefore("fun afterUndo(").contains("removeAfterClose").not(), "never at the request")
    }

    /**
     * davka-fav kolo 3 V3 (testy M1, mutation N2x): the UI may reach the store only through the calls it owns — show
     * the marks, show an error, toggle a ★, forget a deleted server, and the Connect screen's kill. Any other use
     * (`favorites.set(…, add = false)` in the close path, an alias of the store, a `with(favorites)`) would drop a ★ by
     * another name than [aCloseDropsTheMarkOnlyAfterItReallyHappened] watches; the close request names no store at all.
     */
    @Test fun theUiTouchesTheStoreOnlyThroughItsKnownCalls() {
        val allowed = mapOf("state" to 1, "errors" to 1, "toggle" to 3, "forgetServer" to 2, "removeAfterClose" to 1)
        val uses = HashMap<String, Int>()
        app.lines().forEachIndexed { i, line ->
            val t = line.trim()
            if (t.startsWith("//") || t.startsWith("*")) return@forEachIndexed
            for (m in Regex("""\bfavorites\b(\.(\w+))?""").findAll(line)) {
                val member = m.groupValues[2]
                assertTrue(member in allowed && line.substring(0, m.range.first).endsWith("sessionOrchestrator."), "App.kt:${i + 1} uses the store another way: $t")
                uses[member] = (uses[member] ?: 0) + 1
            }
        }
        assertEquals(allowed, uses, "a new use of the store in App.kt")
        val request = app.substringAfter("fun beginTabClose(").substringBefore("fun afterUndo(")
        assertTrue("favorites" !in request && "Favorite" !in request, "the close request touches no mark:\n$request")
    }

    @Test fun theConnectScreensKillDropsTheMarkOnceItRan() {
        val kill = app.substringAfter("onKillTmux = { sessionName ->").substringBefore("reloadAfterKill(")
        val killed = kill.indexOf("TmuxManager.killSession(")
        val drop = kill.indexOf("if (killed) sessionOrchestrator.favorites.removeAfterClose(server.id, sessionName)")
        assertTrue(killed >= 0 && drop > killed, kill)
    }

    @Test fun everyServerDeletionForgetsItsMarks() {
        val deletions = Regex("""serverStorage\.deleteServer\((\w+)\.id\)""").findAll(app).toList()
        assertEquals(2, deletions.size, "the server list's delete and the dialog's")
        for (d in deletions) {
            val v = d.groupValues[1]
            val after = app.substring(d.range.last).take(400)
            assertTrue("sessionOrchestrator.favorites.forgetServer($v.id)" in after, "deleting a server keeps its marks here:\n$after")
        }
    }
}
