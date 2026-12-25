package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import com.clauderemote.model.SessionActivity
import com.clauderemote.session.BlockedClose
import com.clauderemote.session.PendingClose
import com.clauderemote.session.PendingClosesState
import com.clauderemote.storage.AppSettings
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.ui.components.CRCard
import com.clauderemote.ui.components.CRStatus
import com.clauderemote.ui.components.DesktopWindowing
import com.clauderemote.ui.components.Segmented
import com.clauderemote.ui.components.ServerGlyph
import com.clauderemote.ui.components.dismissOnEscape
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRAccent
import com.clauderemote.ui.theme.CRColorTokens
import com.clauderemote.ui.theme.CRDensity
import com.clauderemote.ui.theme.CRStatusViz
import com.clauderemote.ui.theme.CRVariant
import com.clauderemote.util.UpdateInfo
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import com.clauderemote.ui.GalleryData as D

/** The shared components and the session list as they are drawn, from invented data. */
@OptIn(androidx.compose.ui.InternalComposeUiApi::class)
class CommonPartsDrawTest {
    private val c = CRColorTokens.forVariant(CRVariant.Classic, CRAccent.Sky)

    @BeforeTest fun inOneWindow() { DesktopWindowing.inWindowSurfaces = true }
    private val powerSaving = PowerSaving.enabled // of the whole process: the switch test flips it
    @AfterTest fun asBefore() { DesktopWindowing.inWindowSurfaces = false; PowerSaving.enabled = powerSaving }

    /** SEZN-4: a dot is the state's colour whatever the "Status" setting is, and it has a name. */
    @Test fun theListsDotHasTheStatesColour() {
        for (viz in CRStatusViz.entries) {
            ComponentRig.run(look = AppearanceState(statusViz = viz), content = { SessionDrawer(true, D.sessions.take(1), mapOf("s1" to SessionActivity.APPROVAL_NEEDED)) }) {
                val at = box("Approval").center
                assertEquals(c.approval.toArgb(), pixels().getColor(at.x.toInt(), at.y.toInt()), "drawer, $viz")
            }
            ComponentRig.run(look = AppearanceState(statusViz = viz), content = { SessionContextSheet("t", "s", CRStatus.Working, false, {}, {}, {}, {}) }) {
                val title = box("t")
                val y = (title.top + box("s").bottom).toInt() / 2
                val row = pixels().let { p -> (0 until title.left.toInt()).map { p.getColor(it, y) } }
                assertTrue(c.working.toArgb() in row, "menu, $viz")
            }
            ComponentRig.run(look = AppearanceState(statusViz = viz, density = CRDensity.Dense), content = {
                LauncherScreen(emptyList(), D.sessions.take(1), mapOf("s1" to SessionActivity.WORKING), onAddServer = {}, onNewSession = {}, onConnectServer = {}, onEditServer = {}, onDeleteServer = {}, onResumeSession = {}, onSettings = {})
            }) {
                val name = box("eshop")
                val row = pixels().let { p -> (0 until name.left.toInt()).map { p.getColor(it, name.center.y.toInt()) } }
                assertTrue(row.count { it == c.working.toArgb() } in 6..8, "dense launcher, $viz: ${row.count { it == c.working.toArgb() }}")
            }
        }
    }

    /** PRUR-5 */
    @Test fun aCardsChildrenStandUnderEachOther() = ComponentRig.run(content = { CRCard { Text("first"); Text("second") } }) {
        assertTrue(box("first").bottom <= box("second").top, "${box("first")} ${box("second")}")
    }

    /** PRUR-6, PRUR-18 */
    @Test fun everyOptionOfASegmentedIsWholeAndSaysWhetherItIsChosen() {
        val options = listOf("Normal", "Auto-accept", "Plan", "Auto", "YOLO")
        var picked = "YOLO"
        ComponentRig.run(width = 320, font = 1.6f, content = { Box(Modifier.padding(16.dp)) { Segmented(options, picked, { picked = it }) } }) {
            val line = box("Plan").height
            for (o in options) {
                val r = box(o)
                assertTrue(r.left >= 16 && r.right <= 304, "$o is outside: $r")
                assertEquals(line, r.height, "$o is on one line of text")
                assertEquals(o == "YOLO", node(o).config[SemanticsProperties.Selected], o)
            }
            assertTrue(options.map { box(it).top }.distinct().size > 1, "it went on a next line")
            click("Plan")
            assertEquals("Plan", picked)
        }
        ComponentRig.run(width = 600, content = { Segmented(options, "YOLO", {}) }) {
            assertEquals(1, options.map { box(it).top }.distinct().size, "one line where it fits")
        }
    }

    @Test fun settingsKeepTheirLabelsAndASwitchIsOneControl() {
        var steady = false
        ComponentRig.run(width = 320, height = 6000, font = 1.6f, content = {
            SettingsScreen(AppSettings(FakeKeyValueStore()), "1", {}, onCheckUpdate = {}, onExportServers = {}, onImportServers = {}, onViewLog = {}, onTestNotification = {}, sshKeyManager = com.clauderemote.connection.SshKeyManager(FakeKeyValueStore()))
        }) {
            for (label in listOf("Density", "Status", "Mode", "Accent")) {
                val r = nodes(false).first { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }.boundsInRoot
                assertTrue(r.width > r.height, "$label is broken by letters: $r")
            }
            val row = node("Power saving")
            val before = row.config[SemanticsProperties.ToggleableState]
            row.config[SemanticsActions.OnClick].action!!.invoke()
            frames()
            steady = before != node("Power saving").config[SemanticsProperties.ToggleableState]
        }
        assertTrue(steady, "a tap on the label flips the switch")
    }

    /** SEZN-32: the letters are drawn, and nothing of them touches the mark's edge. */
    @Test fun aServersMarkHoldsItsLetters() {
        for (side in listOf(14, 18, 26, 36)) for (font in listOf(1f, 1.6f)) {
            ComponentRig.run(width = side, height = side, font = font, content = { ServerGlyph("WM", Modifier.size(side.dp)) }) {
                val p = pixels()
                val mid = side / 2
                // what the mark's plain ground looks like, right inside its edge
                val ground = p.getColor(mid, 0)
                val ink = (0 until side).flatMap { y -> (0 until side).map { x -> Triple(x, y, p.getColor(x, y)) } }.filter { android(it.third) > android(ground) + 40 }
                assertTrue(ink.isNotEmpty(), "$side dp, font $font: no letters")
                assertTrue(ink.all { (x, y) -> x in 1..side - 2 && y in 1..side - 2 }, "$side dp, font $font: cut")
                val centre = (ink.minOf { it.second } + ink.maxOf { it.second }) / 2f
                assertTrue(centre in side * 0.35f..side * 0.65f, "$side dp, font $font: letters at $centre")
            }
        }
    }
    private fun android(argb: Int) = argb ushr 24

    private val collapsed = D.sessions.map { SessionGrouping.groupKey(it.server.id, it.folder.substringAfterLast('/').lowercase()) }.toSet()

    /** SEZN-17 */
    @Test fun aStatusFilterShowsWhatItFoundInFoldedFoldersAndSaysWhenItFoundNothing() {
        var acts by mutableStateOf(mapOf("s1" to SessionActivity.WORKING, "s2" to SessionActivity.WORKING))
        ComponentRig.run(content = { SessionDrawer(true, D.sessions, acts, collapsedGroups = collapsed) }) {
            assertFalse("košík" in texts(), "folded")
            click("Běží 2")
            assertTrue("košík" in texts() && "platby" in texts(), texts().toString())
            acts = emptyMap()
            frames()
            assertTrue("Teď nic neběží" in texts(), texts().toString())
            assertFalse("No sessions" in texts())
            click("Zobrazit vše")
            assertTrue("eshop" in texts(), "everything is back: ${texts()}")
        }
    }

    /** SEZN-19 */
    @Test fun theListShowsTheTimeSinceTheLastActivityOfEachServersSession() {
        val now = System.currentTimeMillis() / 1000
        fun on(s: com.clauderemote.model.SshServer, id: String) = D.session(id, s, "~/web", "stejná", ageMin = 2900).copy(tmuxSessionName = "stejny-nazev")
        fun listed(s: com.clauderemote.model.SshServer, name: String, agoS: Long?) = com.clauderemote.model.RemoteSession(
            s, com.clauderemote.model.TmuxSession(name, 1, false, "${now - 900_000}", if (agoS == null) 0 else now - agoS),
        )
        val open = listOf(on(D.atlas, "a"), on(D.borealis, "b"), D.session("c", D.atlas, "~/bez-udaje", "nová"))
        val remotes = listOf(
            listed(D.atlas, "stejny-nazev", 330), listed(D.borealis, "stejny-nazev", 11_430),
            listed(D.atlas, "claude-atlas-mapy--daleka", 26 * 3600 + 30), listed(D.atlas, "claude-atlas-mapy--neznama", null),
        )
        ComponentRig.run(content = { SessionDrawer(true, open, remoteSessions = remotes) }) {
            fun times() = nodes(false).flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }.filter { "aktivita" in it }
            assertEquals(setOf("Poslední aktivita před 5m", "Poslední aktivita před 3h10m", "Poslední aktivita před 1d2h"), times().toSet())
            assertEquals(3, times().size, "nothing where the server did not say")
            assertTrue("nová" in texts() && "neznama" in texts(), texts().toString())
        }
    }

    /** PRUR-28 */
    @Test fun theSessionMenuIsCzechAndItsDialogNamesTheActionTheSame() {
        val done = mutableListOf<String>()
        ComponentRig.run(content = {
            SessionContextSheet("t", "s", CRStatus.Idle, true, { done += "rename" }, { done += "reconnect" }, { done += "close" }, { done += "dismiss" }, onHide = { done += "hide" }, onTogglePriority = {})
        }) {
            assertEquals(listOf("Označit jako prioritní", "Přejmenovat", "Znovu připojit", "Skrýt z tohoto zařízení (běží dál)", "Ukončit session všude", "Zrušit"), texts().drop(2))
            for (label in listOf("Přejmenovat", "Znovu připojit", "Skrýt z", "Ukončit session všude", "Zrušit")) click(label)
        }
        assertEquals(listOf("rename", "reconnect", "hide", "close", "dismiss"), done)
        ComponentRig.run(content = { RenameSessionDialog("košík", {}, {}, action = RENAME_CS) }) {
            assertTrue("Přejmenovat session" in texts() && "Přejmenovat" in texts() && texts().none { "Rename" in it }, texts().toString())
        }
        assertTrue("action = renameRetry?.action ?: RENAME_CS," in File("src/commonMain/kotlin/com/clauderemote/ui/App.kt").readText().substringAfter("RenameSessionDialog(").substringBefore("AppErrorDialog("))
    }

    /** SEZN-18 */
    @Test fun theRefreshButtonIsThereOnlyWhenItRefreshes() {
        ComponentRig.run(content = { SessionDrawer(true, D.sessions) }) { assertEquals(0, all("Obnovit seznam").size + all("Reattach all").size) }
        var asked = 0
        ComponentRig.run(content = { SessionDrawer(true, D.sessions, onRefresh = { asked++ }) }) { click("Obnovit seznam") }
        assertEquals(1, asked)
        ComponentRig.run(content = { SessionDrawer(true, D.sessions, onRefresh = { asked++ }, refreshing = true) }) { assertEquals(0, all("Obnovit seznam").size, "a spinner meanwhile") }
    }

    /** SEZN-26 */
    @Test fun theListIsSearchedWithoutDiacriticsAndByMoreWords() = ComponentRig.run(content = { SessionDrawer(true, D.sessions) }) {
        type("kosik atlas")
        assertTrue("košík" in texts() && "platby" !in texts(), texts().toString())
    }

    /** SEZN-20 */
    @Test fun enterConfirmsARenameAndAnUnchangedNameOnlyCloses() {
        val confirmed = mutableListOf<String>()
        var dismissed = 0
        fun dialog(attempted: String? = null, problem: String? = null, test: suspend ComponentRig.() -> Unit) =
            ComponentRig.run(content = { RenameSessionDialog("košík", { confirmed += it }, { dismissed++ }, attempted, problem) }, test = test)
        dialog {
            assertEquals(true, field().config[SemanticsProperties.Focused])
            assertEquals(TextRange(0, 5), field().config[SemanticsProperties.TextSelectionRange], "typing replaces the old name")
            press(Key.Enter)
            assertEquals(1, dismissed)
        }
        dialog {
            type("platby ")
            press(Key.Enter); press(Key.Enter)
            assertEquals(listOf("platby"), confirmed, "once")
        }
        dialog { type(""); press(Key.NumPadEnter) }
        assertEquals(listOf("platby", ""), confirmed, "an alias can be taken away")
        dialog("platby", "jméno je obsazené") {
            assertTrue("jméno je obsazené" in texts())
            press(Key.Enter)
            assertEquals("platby", confirmed.last(), "the same name again after a refusal")
        }
        assertEquals(1, dismissed)
    }

    /** SEZN-6, SEZN-25 */
    @Test fun aRefusedCloseSaysWhyAndHidingClosesNothing() {
        val long = "velmi dlouhý název session, který se na telefon v žádném případě nevejde"
        val done = mutableListOf<String>()
        val state = PendingClosesState(listOf(PendingClose("a", "košík", true)), listOf(BlockedClose("b", long, "právě pracuje")))
        ComponentRig.run(content = {
            PendingCloseSnackbar(state, { 5_000 }, 10_000, { done += "undo" }, { done += "undoAll" }, { done += "force" }, { done += "dismiss $it" }, {}, onHide = { done += "hide" })
        }) {
            assertTrue("právě pracuje" in texts(), "on its own line: ${texts()}")
            val hides = all("Skrýt").filter { it.config.contains(SemanticsActions.OnClick) }
            assertEquals(2, hides.size)
            hides.maxBy { it.boundsInRoot.top }.config[SemanticsActions.OnClick].action!!.invoke()
        }
        assertEquals(listOf("hide"), done)
    }

    /** SEZN-6: tint* is a 10-18 % ground; text in it cannot be read. */
    @Test fun aTintIsNeverATextColour() {
        val use = Regex("""\b(color|actionColor|foreground|tint)\s*=\s*[^,\n]*\btint(Accent|Green|Red|Yellow|Purple|Orange)\b""")
        val bad = File("src/commonMain/kotlin/com/clauderemote/ui").walkTopDown().filter { it.extension == "kt" && it.parentFile.name != "theme" }.flatMap { f ->
            val src = f.readText()
            use.findAll(src).filter { enclosingCall(src, it.range.first) !in setOf("Surface", "background") }.map { "${f.name}: ${it.value}" }
        }.toList()
        assertEquals(emptyList(), bad)
    }

    private fun enclosingCall(src: String, at: Int): String {
        var depth = 0
        var i = at
        while (--i > 0) when (src[i]) {
            ')' -> depth++
            '(' -> if (depth-- == 0) return src.substring(0, i).takeLastWhile { it.isLetterOrDigit() }
        }
        return ""
    }

    /** TERM-12 */
    @Test fun onlyAPressedEscapeDismisses() {
        var closed = 0
        assertTrue(dismissOnEscape(KeyEvent(Key.Escape, KeyEventType.KeyDown)) { closed++ })
        assertFalse(dismissOnEscape(KeyEvent(Key.Escape, KeyEventType.KeyUp)) { closed++ })
        assertFalse(dismissOnEscape(KeyEvent(Key.Enter, KeyEventType.KeyDown)) { closed++ })
        assertEquals(1, closed)
        // no window can be opened here: that both kinds of window use it is read from the source
        for (f in listOf("FloatingDialog", "FloatingSheet"))
            assertTrue("onPreviewKeyEvent = { dismissOnEscape(it, onDismiss) }," in File("src/desktopMain/kotlin/com/clauderemote/ui/components/$f.desktop.kt").readText(), f)
    }

    /** PRUR-17 */
    @Test fun theUpdateBannerIsClosedByAButtonWithAName() {
        var closed = 0
        ComponentRig.run(content = { UpdateBanner(UpdateState(UpdateInfo("1.0.1", "", 1, emptyList(), null)), {}, { closed++ }) }) { click("Close") }
        assertEquals(1, closed)
    }

    /** SEZN-30 */
    @Test fun aLongNameInTheMenuTakesTwoLines() = ComponentRig.run(width = 393, content = {
        Box(Modifier.fillMaxWidth().height(1.dp).background(Color.Black))
        SessionContextSheet("velmi-dlouhy-nazev-session-ktery-se-na-jeden-radek-nevejde", "atlas · /srv/www/zakaznici/backend", CRStatus.Idle, true, {}, {}, {}, {})
    }) {
        assertTrue(box("velmi-dlouhy").height > 1.5 * box("Znovu připojit").height, "${box("velmi-dlouhy")}")
        assertTrue("atlas · …/zakaznici/backend" in texts(), texts().toString())
    }
}
