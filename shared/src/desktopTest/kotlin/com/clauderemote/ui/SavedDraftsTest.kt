package com.clauderemote.ui

import androidx.compose.ui.text.TextRange
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SshServer
import com.clauderemote.storage.DraftStore
import com.clauderemote.testsupport.safeDeleteTree
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What is written and not sent, over the end of the app: each [app] is a process of its own over the same file. */
@OptIn(ExperimentalCoroutinesApi::class)
class SavedDraftsTest {
    private val dir = Files.createTempDirectory("saved-drafts").toFile()
    private val file = File(dir, "drafts.json")
    private var clock = 1_000_000L

    @AfterTest fun clean() = safeDeleteTree(dir)

    private fun tab(id: String, server: String = "s", conversation: String? = "c-$id", tmux: String = "claude-server-x") = ClaudeSession(
        id = id, server = SshServer(id = server, name = server, host = "127.0.0.1", username = "u"), folder = "/w", mode = ClaudeMode.YOLO,
        model = ClaudeModel.DEFAULT, tmuxSessionName = tmux, connectionType = ConnectionType.SSH, claudeSessionId = conversation,
    )

    private fun TestScope.app(vararg open: ClaudeSession, seen: MutableSet<String> = HashSet()): PromptDrafts {
        val io = StandardTestDispatcher(testScheduler)
        return PromptDrafts(backgroundScope, io) { clock }.apply { install(DraftStore(file)); sync(open.toList(), seen) }
    }
    private fun TestScope.settle() { advanceTimeBy(5_000); runCurrent() }
    private fun onDisk() = DraftStore(file).load().associateBy { it.tab }

    @Test fun aDraftIsThereAfterTheEndOfTheApp() = runTest {
        app(tab("a"), tab("b")).of("a").apply { setInput("rozepsane\nna dva radky"); files = listOf("/u/a.png") }
        settle()
        val next = app(tab("a"), tab("b"))
        assertEquals(setOf("a"), next.written)
        assertEquals("rozepsane\nna dva radky", next.of("a").text.text)
        assertEquals(TextRange("rozepsane\nna dva radky".length), next.of("a").text.selection, "the caret at the end")
        assertEquals(listOf("/u/a.png"), next.of("a").files); assertTrue(next.of("b").isEmpty)
    }

    /** A new Activity in the same process installs again: what is in memory is newer than the file. */
    @Test fun aSecondInstallKeepsWhatIsInMemory() = runTest {
        val d = app(tab("a")); val a = d.of("a"); a.setInput("stare"); settle(); a.setInput("nove"); d.of("b").setInput("B")
        d.install(DraftStore(file)); assertEquals(setOf("a", "b"), d.written, "also what is not on the disk yet"); d.sync(emptyList(), HashSet()); d.sync(listOf(tab("a")), HashSet())
        assertTrue(a === d.of("a")); assertEquals("nove", a.text.text)
        settle(); assertEquals("nove", onDisk()["a"]?.text)
    }

    @Test fun aListThatIsNotThereYetTakesNothingAway() = runTest {
        app(tab("a"), tab("b")).apply { of("a").setInput("A"); of("b").setInput("B") }; settle()
        val seen = HashSet<String>()
        val d = app(seen = seen); settle()
        d.sync(listOf(tab("a")), seen); settle()
        assertEquals(setOf("a", "b"), onDisk().keys)
        d.sync(listOf(tab("a"), tab("b")), seen)
        assertEquals("B", d.of("b").text.text)
    }

    @Test fun aClosedTabTakesItsDraftFromTheDiskAtOnce() = runTest {
        val seen = HashSet<String>()
        val d = app(tab("a"), tab("b"), seen = seen); d.of("a").setInput("A"); d.of("b").setInput("B"); settle()
        d.sync(listOf(tab("b")), seen); runCurrent()
        assertEquals(setOf("b"), onDisk().keys); assertEquals(setOf("b"), d.written)
        assertEquals("", d.of("a").text.text)
    }

    /** Closed without having been shown in this run: its draft is only in the file. */
    @Test fun aClosedTabThatWasNeverShownTakesItsDraftToo() = runTest {
        app(tab("a")).of("a").setInput("A"); settle()
        val seen = HashSet<String>()
        val d = app(tab("a"), seen = seen)
        d.sync(emptyList(), seen); runCurrent()
        assertEquals(emptySet(), onDisk().keys); assertEquals(emptySet(), d.written)
    }

    @Test fun aNewTabOfTheSameConversationGetsTheDraft() = runTest {
        app(tab("a")).of("a").apply { setInput("A"); files = listOf("/u/1") }; settle()
        val seen = HashSet<String>()
        val d = app(tab("n", conversation = null), seen = seen)
        d.of("n").setInput("uz pise")
        assertEquals("uz pise", d.of("n").text.text, "not known yet")
        d.sync(listOf(tab("n", conversation = "c-a", tmux = "claude-server-y")), seen); settle()
        assertEquals("A\nuz pise", d.of("n").text.text); assertEquals(listOf("/u/1"), d.of("n").files)
        assertEquals(setOf("n"), onDisk().keys); assertEquals(setOf("n"), d.written)
    }

    @Test fun theSameNameIsNotTheSameSession() = runTest {
        app(tab("a"), tab("z", conversation = null)).apply { of("a").setInput("A"); of("z").setInput("Z") }; settle()
        val d = app(tab("n", conversation = "c-n"), tab("m", conversation = null), tab("o", server = "s2", conversation = "c-a")); settle()
        for (id in listOf("n", "m", "o")) assertTrue(d.of(id).isEmpty, id)
        assertEquals(setOf("a", "z"), onDisk().keys)
    }

    @Test fun aDraftOfAnOpenTabIsNotGivenToAnother() = runTest {
        app(tab("a")).of("a").setInput("A"); settle()
        val d = app(tab("a"), tab("n", conversation = "c-a")); settle()
        assertTrue(d.of("n").isEmpty); assertEquals("A", d.of("a").text.text)
    }

    /** Claude started another conversation in the tab: the draft goes with the tab. */
    @Test fun theRecordFollowsTheConversationOfItsTab() = runTest {
        val seen = HashSet<String>()
        val d = app(tab("a", conversation = null), seen = seen); d.of("a").setInput("A"); settle()
        assertNull(onDisk().getValue("a").conversation)
        d.sync(listOf(tab("a", conversation = "novy")), seen); settle()
        assertEquals("novy", onDisk().getValue("a").conversation)
    }

    @Test fun aDraftWithoutATabWaitsSevenDays() = runTest {
        app(tab("a"), tab("b")).apply { of("a").setInput("A"); of("b").setInput("B") }; settle()
        val day = 24 * 3_600_000L
        clock += 6 * day
        app(tab("b")); settle()
        assertEquals(setOf("a", "b"), onDisk().keys)
        clock += 2 * day
        val d = app(tab("b")); settle()
        assertEquals(setOf("b"), onDisk().keys, "b has a tab, so its age does not count"); assertEquals(setOf("b"), d.written)
        clock += day
        app(); settle()
        assertEquals(setOf("b"), onDisk().keys, "the seven days count from when it last had a tab")
    }

    private fun key() = file.takeIf { it.exists() }?.let { f ->
        Files.readAttributes(f.toPath(), BasicFileAttributes::class.java).let { "${it.fileKey()} ${it.lastModifiedTime()}" }
    }
    private fun TestScope.writes(block: () -> Unit): Int {
        var n = 0; var last = key()
        block()
        repeat(100) { advanceTimeBy(100); runCurrent(); if (key() != last) { n++; last = key() } }
        return n
    }

    @Test fun aBurstOfLettersIsOneWrite() = runTest {
        val a = app(tab("a")).of("a")
        val n = writes { for (i in 1..20) { a.setInput("x".repeat(i)); advanceTimeBy(50); runCurrent(); if (i < 20) assertFalse(file.exists(), "letter $i") } }
        assertEquals(1, n); assertEquals(20, onDisk().getValue("a").text.length)
    }

    @Test fun steadyWritingIsSavedWithinThreeSeconds() = runTest {
        val a = app(tab("a")).of("a")
        for (i in 1..28) { a.setInput("x".repeat(i)); advanceTimeBy(100); runCurrent() }
        assertFalse(file.exists(), "nothing before three seconds of writing")
        for (i in 29..32) { a.setInput("x".repeat(i)); advanceTimeBy(100); runCurrent() }
        assertTrue(onDisk().getValue("a").text.length >= 29)
    }

    @Test fun movingTheCaretWritesNothing() = runTest {
        val a = app(tab("a")).of("a"); a.setInput("abc"); settle()
        clock += 1_000 // a write would leave another time in the file
        assertEquals(0, writes { a.text = a.text.copy(selection = TextRange(1)) })
    }

    /** Sent and written in the same moment: the text must not be there after a restart, or it would be sent twice. */
    @Test fun aSentMessageIsGoneAtOnceAndNoLateWriteBringsItBack() = runTest {
        val d = app(tab("a")); val a = d.of("a")
        a.setInput("zprava"); a.files = listOf("/u/1"); settle()
        a.setInput("zprava 2"); d.flush() // stands in the queue
        a.sent("zprava 2"); runCurrent()
        assertEquals(emptySet(), onDisk().keys); assertEquals(emptySet(), d.written)
        settle(); assertEquals(emptySet(), onDisk().keys)
    }

    @Test fun flushWritesWithoutWaiting() = runTest {
        val d = app(tab("a")); d.of("a").setInput("A")
        val job = d.flush(); runCurrent()
        assertTrue(job!!.isCompleted); assertEquals("A", onDisk()["a"]?.text)
    }

    @Test fun aLoginCodeAndAKeyStayOffTheDisk() = runTest {
        val code = "Ab3_".repeat(8) + "#" + "xY-9".repeat(8)
        for (secret in listOf(code, "vloz $code\n", "klic sk-ant-api03-zzz")) {
            val a = app(tab("a")).of("a")
            a.setInput("obycejny text"); a.files = listOf("/u/1"); settle()
            a.setInput(secret); settle()
            assertEquals("", onDisk().getValue("a").text, secret); assertEquals(listOf("/u/1"), onDisk().getValue("a").files)
            a.setInput("viz radek #12 a sk-antenna"); settle()
            assertEquals("viz radek #12 a sk-antenna", onDisk().getValue("a").text)
            a.sent("x"); settle()
        }
    }

    /** During a login anything in the field may be the code; what was saved before it stays. */
    @Test fun duringALoginNothingNewIsWritten() = runTest {
        val seen = HashSet<String>(); val tabs = listOf(tab("a"), tab("b"))
        val d = app(*tabs.toTypedArray(), seen = seen); val a = d.of("a"); a.setInput("pred"); settle()
        d.sync(tabs, seen, loginTab = "a")
        a.setInput("pred kratkykod"); d.of("b").setInput("B"); settle()
        assertEquals("pred", onDisk().getValue("a").text); assertEquals("B", onDisk().getValue("b").text)
        d.sync(tabs, seen, loginTab = null); settle()
        assertEquals("pred kratkykod", onDisk().getValue("a").text, "without another letter")
        d.sync(tabs, seen, loginTab = "a"); a.sent("x"); runCurrent()
        assertNull(onDisk()["a"], "a sent message goes also then")
    }

    @Test fun aFailedWriteIsMadeUpForWithTheNextChange() = runTest {
        val d = app(tab("a"), tab("b"))
        File(file, "x").apply { parentFile.mkdirs(); writeText("") }
        d.of("a").setInput("A"); settle()
        safeDeleteTree(file)
        d.of("b").setInput("B"); settle()
        assertEquals(setOf("a", "b"), onDisk().keys)
    }

    @Test fun aTextTooLongIsNotWritten() = runTest {
        val a = app(tab("a")).of("a")
        a.setInput("x".repeat(PromptDrafts.MAX_TEXT)); settle(); assertEquals(PromptDrafts.MAX_TEXT, onDisk().getValue("a").text.length)
        a.setInput("x".repeat(PromptDrafts.MAX_TEXT + 1)); settle(); assertNull(onDisk()["a"])
    }

    /** The rows of the session list read it: a new set with every letter would draw them all again. */
    @Test fun theMarkChangesOnlyWhenADraftBeginsOrEnds() = runTest {
        val d = app(tab("a")); val a = d.of("a")
        a.setInput("  "); assertEquals(emptySet(), d.written)
        a.setInput("x"); val first = d.written
        a.setInput("xy"); a.files = listOf("/u/1"); a.setInput("")
        assertTrue(first === d.written); assertEquals(setOf("a"), first)
        a.files = emptyList(); assertEquals(emptySet(), d.written)
    }

    @Test fun withoutAStoreNothingIsWritten() = runTest {
        val d = PromptDrafts(backgroundScope, StandardTestDispatcher(testScheduler)) { clock }
        val seen = HashSet<String>(); d.sync(listOf(tab("a")), seen); d.of("a").setInput("A"); settle()
        assertNull(d.flush()); assertEquals(emptyList(), dir.list()!!.toList()); assertEquals(setOf("a"), d.written)
        d.sync(emptyList(), seen); assertEquals(emptySet(), d.written)
    }

    /** A look at the source, not at a phone: Android neither backs up nor moves noBackupFilesDir, and the tabs come after the drafts. */
    @Test fun thePhoneKeepsTheDraftsOutOfTheBackup() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
        val main = File(root, "androidApp/src/main/kotlin/com/clauderemote/MainActivity.kt").readText()
        val install = main.indexOf("PromptDrafts.shared.install(com.clauderemote.storage.DraftStore(File(noBackupFilesDir, \"drafts.json\")))")
        assertTrue(install > 0 && install < main.indexOf("sessionOrchestrator.restoreAndReconnect()"))
    }
}
