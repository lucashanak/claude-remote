package com.clauderemote.ui

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.use
import com.clauderemote.session.ClaudeMdFile
import com.clauderemote.session.ClaudeMdSave
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** F5i I3/J1: what the CLAUDE.md dialog lets the user edit, where a save goes and when the edit ends. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class ClaudeMdDialogTest {
    private val project = ClaudeMdFile("s1", "dev", "~/my proj", global = false, text = "P", sha = "1")
    private val global = project.copy(global = true, text = "G", sha = "2")
    private val none = project.newInProject()
    private val calls = mutableListOf<Pair<ClaudeMdFile, String>>()
    private fun editor(file: ClaudeMdFile?, answer: (ClaudeMdFile, String) -> ClaudeMdSave = { f, t -> ClaudeMdSave.Saved(f.copy(text = t, sha = "9")) }) =
        ClaudeMdEditor(file) { f, t -> calls += f to t; answer(f, t) }

    @Test fun afterAFailedReadNothingCanBeEditedCreatedOrSaved() = runBlocking {
        val e = editor(null)
        assertFalse(e.canEdit || e.canCreate)
        e.edit(); e.create(); e.save()
        assertNull(e.editing)
        assertEquals(emptyList(), calls)
    }

    @Test fun aSaveGoesToTheFileThatWasReadAndTheNextOneToWhatItHoldsNow() = runBlocking {
        for (file in listOf(project, global)) {
            calls.clear()
            val e = editor(file)
            assertTrue(e.canEdit)
            e.edit()
            assertEquals(file.text, e.draft)
            e.draft = "x"; e.save()
            assertNull(e.editing, "a confirmed save ends the edit")
            assertEquals("x", e.file!!.text)
            e.edit(); e.draft = "y"; e.save()
            assertEquals(listOf(file to "x", file.copy(text = "x", sha = "9") to "y"), calls)
        }
    }

    @Test fun aProjectFileIsCreatedOnlyByCreate() = runBlocking {
        assertFalse(editor(project).canCreate, "it has one")
        assertFalse(editor(none).canEdit, "nothing to edit yet")
        val e = editor(global)
        e.create()
        assertEquals("", e.draft, "not a copy of the global one")
        e.cancel()
        assertEquals(global, e.file, "cancelled: the global one is shown again")
        e.create(); e.draft = "mine"; e.save()
        assertEquals(listOf(none to "mine"), calls)
        assertFalse(e.file!!.global)
    }

    @Test fun anUnconfirmedSaveKeepsTheEditAndSaysWhy() = runBlocking {
        for ((answer, word) in listOf(ClaudeMdSave.Failed to "did not confirm", ClaudeMdSave.Changed to "has changed")) {
            val e = editor(project) { _, _ -> answer }
            e.edit(); e.draft = "x"; e.save()
            assertEquals("x", e.draft)
            assertEquals(project, e.editing)
            assertEquals("P", e.file!!.text)
            assertTrue(e.notSaved!!.startsWith("Not saved: ") && word in e.notSaved!!, e.notSaved)
            assertFalse(e.saving)
        }
    }

    @Test fun theLabelSaysWhichFile() {
        assertEquals("Project file · dev: ~/my proj/CLAUDE.md", claudeMdLabel(project))
        assertEquals("Global file (this project has none) · dev: ~/.claude/CLAUDE.md", claudeMdLabel(global))
        assertEquals("New project file · dev: ~/my proj/CLAUDE.md", claudeMdLabel(none))
    }

    /** TERM-12: Escape closes the dialog now, so it must not take a written text with it. */
    @Test fun aDismissNeverDropsWrittenText() = runBlocking {
        var closed = 0
        val e = editor(project)
        e.dismiss { closed++ }
        assertEquals(1, closed, "only viewing")
        e.edit()
        e.dismiss { closed++ }
        assertEquals(2, closed, "nothing written")
        e.draft = "written"
        e.dismiss { closed++ }
        assertTrue(e.askDiscard)
        e.dismiss { closed++ }
        assertFalse(e.askDiscard, "a second Escape goes back to the text")
        assertEquals("written", e.draft)
        assertEquals(2, closed)
        e.dismiss { closed++ }
        e.keepEditing()
        e.cancel()
        assertFalse(e.askDiscard || e.editing != null)

        val gate = CompletableDeferred<ClaudeMdSave>()
        val saving = ClaudeMdEditor(project) { _, _ -> gate.await() }
        saving.edit()
        CoroutineScope(Dispatchers.Unconfined).launch { saving.save() }
        saving.dismiss { closed++ }
        assertEquals(2, closed, "not under a running save")
        gate.complete(ClaudeMdSave.Failed)
        Unit
    }

    /** The real buttons and body: the first button is Edit, then Save. */
    @Test fun theButtonsDriveTheEditAndASaveInFlightCannotBeRepeatedOrLeft() {
        val gate = CompletableDeferred<ClaudeMdSave>()
        var saves = 0
        var closed = 0
        val e = ClaudeMdEditor(project) { _, _ -> saves++; gate.await() }
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        ImageComposeScene(width = 600, height = 100).use { scene ->
            scene.setContent { CRTheme(AppearanceState()) { ClaudeMdActions(e, scope) { closed++ } } }
            scene.settle()
            scene.click(25f, 24f)
            assertNotNull(e.editing, "Edit")
            scene.click(25f, 24f)
            assertTrue(e.saving, "Save")
            for (x in 5..595 step 10) scene.click(x.toFloat(), 24f)
            assertEquals(1, saves)
            assertNotNull(e.editing, "no Cancel under a running save")
            gate.complete(ClaudeMdSave.Failed)
            scene.settle()
            assertNotNull(e.notSaved)
            assertEquals(0, closed)
        }
        ImageComposeScene(width = 600, height = 100).use { scene ->
            scene.setContent { CRTheme(AppearanceState()) { ClaudeMdActions(ClaudeMdEditor(null) { _, _ -> ClaudeMdSave.Failed }, scope) { closed++ } } }
            scene.settle()
            scene.click(25f, 24f)
            assertEquals(1, closed, "after a failed read the only button is Close")
        }
    }

    /** What no test composes: TerminalScreen, App and the window around the dialog. Only their wiring is read. */
    @Test fun theDialogIsWiredToTheReadFileAndNotToTheActiveTab() {
        fun code(name: String) = File("src/commonMain/kotlin/com/clauderemote/ui/$name").readText()
        assertTrue("onSaveClaudeMd = { file, text -> sessionOrchestrator.saveClaudeMd(file, text) }," in code("App.kt"))
        assertTrue("onFetchClaudeMd = { activeTabId?.let { sessionOrchestrator.readClaudeMd(it) } }," in code("App.kt"))
        assertTrue("claudeMd = ClaudeMdEditor(onFetchClaudeMd.invoke(), onSaveClaudeMd)" in code("TerminalScreen.kt"))
        assertTrue("onDismiss = { editor.dismiss(onClose) }" in code("ClaudeMdDialog.kt"), "Escape and a tap beside go through the question")
    }
}
