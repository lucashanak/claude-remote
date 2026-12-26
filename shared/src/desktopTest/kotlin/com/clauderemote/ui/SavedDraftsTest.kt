package com.clauderemote.ui

import androidx.compose.ui.text.TextRange
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SshServer
import com.clauderemote.storage.DraftStore
import com.clauderemote.testsupport.safeDeleteTree
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.coroutines.CoroutineContext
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

    /** Sent on a full disk, and nothing more is written: the text must not be back after the end of the app. */
    @Test fun aFailedWriteIsTriedAgainByItself() = runTest {
        val d = app(tab("a")); d.of("a").setInput("odeslane"); settle()
        assertTrue(dir.setWritable(false))
        try { d.of("a").sent("odeslane"); advanceTimeBy(60_000); runCurrent() } finally { dir.setWritable(true) }
        assertEquals(setOf("a"), onDisk().keys, "the disk was full")
        advanceTimeBy(PromptDrafts.RETRY_MS + 1_000); runCurrent()
        assertEquals(emptySet(), onDisk().keys)
        val n = writes {}; assertEquals(0, n, "and no more")
    }

    /** The times of the tries to read, by the lines of the log; the file is there and cannot be read. */
    private fun TestScope.triesWhileUnreadable(block: (tries: List<Long>) -> Unit) {
        val tries = ArrayList<Long>(); val before = com.clauderemote.util.FileLogger.platformLog
        com.clauderemote.util.FileLogger.platformLog = { _, _, m, _ -> if ("drafts not written" in m) synchronized(tries) { tries += testScheduler.currentTime / 1000 } }
        assertTrue(file.setReadable(false))
        try { block(tries) } finally { file.setReadable(true); com.clauderemote.util.FileLogger.platformLog = before }
    }

    @Test fun aFileUnreadableForGoodIsSaidOnceAndTriedLessAndLess() = runTest {
        file.writeText("""{"drafts":[{"tab":"z","text":"Z"}]}""")
        val d = app(tab("a")); val said = ArrayList<String>()
        fun step(ms: Long) { advanceTimeBy(ms); runCurrent(); d.notice?.let { said += it; d.notice = null } }
        triesWhileUnreadable { tries ->
            d.of("a").setInput("A"); step(40_000); assertEquals(emptyList(), said, "it may be a moment only")
            step(10_000); assertEquals(listOf(PromptDrafts.UNREADABLE), said)
            repeat(360) { step(10_000) }
            val gaps = tries.zipWithNext { a, b -> b - a }
            assertEquals(listOf(15L, 30L, 60L, 120L, 240L, 300L, 300L), gaps.take(7)); assertTrue(gaps.drop(7).all { it == 300L }, "$gaps")
            // writing, and a photo waiting for its draft on the disk, do not try more often
            val n = tries.size
            repeat(20) { d.of("a").setInput("A$it"); step(1_000) }
            backgroundScope.launch { repeat(5) { d.stored("a", "/u/1"); delay(1_000) } }; step(6_000)
            assertTrue(tries.size <= n + 1, "$tries")
            assertEquals(1, said.size)
            // the end of the app does
            val m = tries.size; d.flush(); runCurrent(); assertEquals(m + 1, tries.size)
        }
        assertEquals("""{"drafts":[{"tab":"z","text":"Z"}]}""", file.readText(), "neither replaced nor deleted")
        assertEquals(listOf("drafts.json"), dir.list()!!.toList())
        step(301_000); assertEquals(setOf("a", "z"), onDisk().keys); assertEquals("A19", onDisk()["a"]?.text)
    }

    /** Readable again and then not once more: a new trouble begins with the short wait, and is said again. */
    @Test fun afterTheFileIsReadableAgainAllIsAsBefore() = runTest {
        val d = app(tab("a")); d.of("a").setInput("A"); settle()
        repeat(2) { round ->
            triesWhileUnreadable { tries ->
                d.of("a").setInput("B$round"); advanceTimeBy(50_000); runCurrent()
                assertEquals(PromptDrafts.UNREADABLE, d.notice); d.notice = null; assertEquals(3, tries.size)
            }
            d.flush(); runCurrent(); assertEquals("B$round", onDisk()["a"]?.text)
        }
    }

    /** The file is readable again between two writes in the queue: what the first one held is not forgotten with its retry. */
    @Test fun whatAFailedWriteHeldGoesAfterTheNextGoodOne() = runTest {
        val test = StandardTestDispatcher(testScheduler); var runs = 0
        val io = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) = test.dispatch(context) { if (++runs == 2) file.setReadable(true); block.run() }
        }
        file.writeText("{}")
        val d = PromptDrafts(backgroundScope, io) { clock }.apply { install(DraftStore(file)); sync(listOf(tab("a"), tab("b")), HashSet()) }
        triesWhileUnreadable { tries ->
            d.of("a").setInput("A"); d.flush(); d.of("b").setInput("B"); d.flush(); runCurrent()
            assertEquals(1, tries.size); assertEquals(setOf("b"), onDisk().keys)
            settle(); assertEquals(setOf("a", "b"), onDisk().keys)
        }
    }

    /** A single failure is not said, and writing goes on trying at once. */
    @Test fun aFileUnreadableForAMomentIsMadeUpForWithTheNextChange() = runTest {
        val d = app(tab("a")); d.of("a").setInput("A"); settle()
        triesWhileUnreadable { d.of("a").setInput("B"); settle() }
        d.of("a").setInput("C"); settle()
        assertEquals("C", onDisk()["a"]?.text); assertNull(d.notice)
    }

    /** A look at the source: the notice goes to the card at the bottom that phone and desktop share. */
    @Test fun theNoticeIsShown() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
        val app = File(root, "shared/src/commonMain/kotlin/com/clauderemote/ui/App.kt").readText()
        assertTrue("val draftsNotice = PromptDrafts.shared.notice" in app && "quickNotice = draftsNotice; PromptDrafts.shared.notice = null" in app)
    }

    @Test fun aNewTabKeepsTheFilesItAlreadyHas() = runTest {
        app(tab("a")).of("a").apply { files = listOf("/u/1") }; settle()
        val seen = HashSet<String>(); val d = app(tab("n", conversation = null), seen = seen); d.of("n").files = listOf("/u/2")
        d.sync(listOf(tab("n", conversation = "c-a")), seen); settle()
        assertEquals(listOf("/u/1", "/u/2"), d.of("n").files)
    }

    /** After a restart the conversation of a tab may not be known at once; the record keeps the one it had. */
    @Test fun aConversationNotKnownForAWhileStaysInTheRecord() = runTest {
        app(tab("a")).of("a").setInput("A"); settle()
        app(tab("a", conversation = null)).of("a").setInput("AB"); settle()
        val d = app(tab("n", conversation = "c-a")); settle()
        assertEquals("AB", d.of("n").text.text)
    }

    @Test fun anAddressWithAShortAnchorIsNoSecret() = runTest {
        val text = "viz https://a.cz/aaaaaaaaaaaaaaaaaaaaaaaaa#x1"
        app(tab("a")).of("a").setInput(text); settle()
        assertEquals(text, onDisk().getValue("a").text)
    }

    /** An attachment has no secret in it, and its copy in the phone waits for this. */
    @Test fun duringALoginTheFilesAreWrittenWithTheOldText() = runTest {
        val seen = HashSet<String>(); val tabs = listOf(tab("a"), tab("b"))
        val d = app(*tabs.toTypedArray(), seen = seen); d.of("a").setInput("pred"); settle()
        d.sync(tabs, seen, loginTab = "a"); val a = d.of("a")
        a.setInput("kratkykod"); a.files = listOf("/u/1"); assertTrue(d.stored("a", "/u/1"))
        assertEquals("pred" to listOf("/u/1"), onDisk().getValue("a").let { it.text to it.files })
        clock += 1_000 // a write would leave another time in the file
        assertEquals(0, writes { a.setInput("kratkykod2") }, "a letter writes nothing")
        a.files = emptyList(); settle(); assertEquals("pred" to emptyList(), onDisk().getValue("a").let { it.text to it.files })
        d.of("b").files = listOf("/u/2"); settle(); d.sync(tabs, seen, loginTab = "b"); d.of("b").setInput("kod"); d.of("b").files = emptyList(); settle()
        assertNull(onDisk()["b"])
        d.sync(tabs, seen); settle(); assertEquals(setOf("kratkykod2", "kod"), onDisk().values.map { it.text }.toSet())
    }

    /** The disk was full during the login too. */
    @Test fun duringALoginAFailedWriteOfTheFilesIsTriedAgain() = runTest {
        val seen = HashSet<String>(); val d = app(tab("a"), seen = seen); d.sync(listOf(tab("a")), seen, loginTab = "a")
        assertTrue(dir.setWritable(false))
        try { d.of("a").files = listOf("/u/1"); settle(); assertFalse(d.stored("a", "/u/1")) } finally { dir.setWritable(true) }
        advanceTimeBy(60_000); runCurrent()
        assertEquals(listOf("/u/1"), onDisk().getValue("a").files); assertTrue(d.stored("a", "/u/1"))
    }

    @Test fun whatIsStoredIsKnownAlsoFromAnEarlierRun() = runTest {
        app(tab("a")).of("a").files = listOf("/u/1"); settle()
        val d = app(tab("a")); assertEquals(listOf("/u/1"), d.of("a").files); assertTrue(d.stored("a", "/u/1"))
        assertTrue(dir.setWritable(false))
        try { d.of("a").files = listOf("/u/1", "/u/2"); assertFalse(d.stored("a", "/u/2")); assertTrue(d.stored("a", "/u/3"), "not in the draft: sent or removed") } finally { dir.setWritable(true) }
    }

    @Test fun aTextTooLongIsNotWritten() = runTest {
        val a = app(tab("a")).of("a")
        a.setInput("x".repeat(PromptDrafts.MAX_TEXT)); settle(); assertEquals(PromptDrafts.MAX_TEXT, onDisk().getValue("a").text.length)
        a.setInput("y".repeat(PromptDrafts.MAX_TEXT + 1)); settle()
        assertEquals("x".repeat(PromptDrafts.MAX_TEXT), onDisk().getValue("a").text, "the last that fitted stays")
        a.sent("y"); settle(); assertNull(onDisk()["a"])
        a.setInput("y".repeat(PromptDrafts.MAX_TEXT + 1)); settle(); assertNull(onDisk()["a"], "there was none")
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
