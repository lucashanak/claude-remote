package com.clauderemote.session.transcript

import com.clauderemote.model.SshServer
import com.clauderemote.testsupport.safeDeleteTree
import com.jcraft.jsch.FakeSession
import com.jcraft.jsch.LocalExecChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Older parts put into a running [TranscriptStream]: real file, real shell, the stream's own polls around it. */
class TranscriptStreamHistoryTest {
    private val home: File = Files.createTempDirectory("txhist").toFile()
    private val dir = File(home, ".claude/projects/-w").also { it.mkdirs() }
    @Volatile private var connected = true
    private val session = FakeSession { _ -> if (!connected) error("no channel"); LocalExecChannel(mapOf("HOME" to home.path)) }
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.Default)
    private val a = "aaaaaaaa-0000-4000-8000-000000000001"
    private val b = "bbbbbbbb-0000-4000-8000-000000000002"

    @AfterTest fun end() {
        runBlocking { job.cancelAndJoin() }
        safeDeleteTree(home)
    }

    private fun file(uuid: String) = File(dir, "$uuid.jsonl")
    private fun user(id: String, text: String, ts: String = "2026-06-07T10:00:00.000Z") =
        """{"type":"user","uuid":"$id","timestamp":"$ts","message":{"content":"$text"}}""" + "\n"
    private fun queued(id: String, text: String, ts: String = "2026-06-07T10:00:00.000Z") =
        """{"parentUuid":null,"isSidechain":false,"attachment":{"type":"queued_command","prompt":"$text","origin":{"kind":"human"}},""" +
            """"type":"attachment","uuid":"$id","timestamp":"$ts"}""" + "\n"
    private fun stop(id: String) = """{"type":"system","uuid":"$id","subtype":"stop_hook_summary"}""" + "\n"
    private fun users(range: IntRange) = range.joinToString("") { user("u$it", "m$it") }
    private fun ids(range: IntRange) = range.map { "u$it" }
    private fun TranscriptStream.ids() = entries.value.map { it.id }

    private fun stream() = TranscriptStream(
        SshServer(id = "s", name = "s", host = "127.0.0.1", port = 1, username = "u"), "/w", scope, liveSession = { session },
        // The polls are the test's own.
        daemonActive = { true },
    )
    private fun until(ms: Long = 20_000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(20) }
        return cond()
    }
    /** [text] in the file and its end shown. */
    private fun opened(text: String, uuid: String = a): TranscriptStream {
        file(uuid).writeText(text)
        return stream().also { s -> s.start(uuid); assertTrue(until { s.entries.value.isNotEmpty() && s.offsetFor(uuid) == file(uuid).length() }, "not opened: ${s.status.value}") }
    }

    private fun read(req: HistoryRequest): HistoryAnswer = HistoryReadCommand.parse(
        ProcessBuilder("sh", "-c", HistoryReadCommand.command(req)).also { it.environment()["HOME"] = home.path }.start().inputStream.readBytes().decodeToString(),
    )
    private fun page(req: HistoryRequest) = assertIs<HistoryAnswer.Page>(read(req))
    /** One tap; what the loader does, without its transfers. [during] runs between the read and its use. */
    private fun TranscriptStream.earlier(during: (suspend () -> Unit)? = null): Int? = runBlocking {
        val claim = assertNotNull(beginHistory(), "phase ${history.value}")
        val req = assertNotNull(historyRequest())
        val page = page(req)
        during?.invoke()
        applyHistory(req, page).also { endHistory(claim, HistoryPhase.IDLE) }
    }
    private fun TranscriptStream.push(text: String) = runBlocking {
        val from = file(a).length(); file(a).appendText(text)
        withTimeout(2_000) { pushLines(a, text.trim().lines(), file(a).length(), from) }
    }

    /** What a restart of the tail does. */
    private fun restarted(s: TranscriptStream) = TranscriptStream::class.java.getDeclaredField("byteOffset").also { it.isAccessible = true }.setLong(s, 0L)

    @Test fun partAfterPartUpToTheBeginning() {
        val s = opened(users(1..2_900))
        assertEquals(ids(901..2_900), s.ids())
        assertEquals(HistoryPhase.IDLE, s.history.value)
        assertEquals(400, s.earlier()); assertEquals(ids(501..2_900), s.ids())
        assertEquals(HistoryPhase.IDLE, s.history.value)
        s.earlier(); s.earlier()
        assertEquals(ids(1..2_900), s.ids())
        assertNull(s.history.value, "the whole conversation is there")
        assertNull(s.beginHistory())
        // The tail starts again after a reconnect and reads only the end: still whole.
        file(a).appendText(user("n", "new"))
        runBlocking { s.start(b); s.start(a) } // another file and back: everything from the start
        assertTrue(until { s.ids().lastOrNull() == "n" && s.entries.value.size == 2_000 })
        assertEquals(HistoryPhase.IDLE, s.history.value)
    }

    @Test fun aReconnectAfterTheWholeWasLoadedDoesNotOfferMore() {
        val s = opened(users(1..2_100))
        s.earlier()
        assertNull(s.history.value)
        connected = false
        s.push(user("n1", "x"))
        connected = true
        restarted(s)
        runBlocking { s.pollNow() }
        assertEquals(file(a).length(), s.offsetFor(a), "control: the backlog was read again")
        assertEquals(ids(1..2_100) + "n1", s.ids())
        assertNull(s.history.value)
    }

    @Test fun whatIsPushedWhileAPartIsReadIsNotHeldUpAndNotLost() {
        val s = opened(users(1..2_300))
        val offset = s.offsetFor(a)
        s.earlier { withTimeout(2_000) { s.push(user("n1", "one") + user("n2", "two")) } }
        assertEquals(ids(1..2_300) + listOf("n1", "n2"), s.ids())
        assertEquals(file(a).length(), s.offsetFor(a)); assertTrue(s.offsetFor(a) > offset)
    }

    @Test fun nothingLiveMovesWithAPart() {
        val usage = """{"type":"assistant","uuid":"x","message":{"model":"m","usage":{"input_tokens":190000},"content":[{"type":"text","text":"hi"}]}}""" + "\n"
        val s = opened(usage + users(1..2_000) + usage.replace("190000", "7").replace("\"x\"", "\"y\""))
        assertTrue(until { s.contextTokens.value == 7L })
        val offset = s.offsetFor(a)
        s.earlier()
        assertEquals("x#0", s.ids().first())
        assertEquals(7L, s.contextTokens.value); assertEquals(offset, s.offsetFor(a))
    }

    @Test fun aConversationLeftWhileAPartIsReadGetsNothingOfIt() {
        file(b).writeText(users(5_001..5_010))
        val s = opened(users(1..2_300))
        val n = s.earlier { s.start(b); assertTrue(until { s.ids() == ids(5_001..5_010) }) }
        assertNull(n)
        assertEquals(ids(5_001..5_010), s.ids()); assertNull(s.history.value, "the end of the old load says nothing about the new conversation")
        // And back in the old one, the page of before is still not used.
        s.start(a); assertTrue(until { s.entries.value.size == 2_000 })
        assertEquals(300, s.earlier())
    }

    /** Blank lines are counted by the read of the backlog as well: 2001 lines with some of them blank are still not the whole file. */
    @Test fun blankLinesDoNotHideThatOlderOnesExist() {
        val s = opened(users(1..1_000) + "\n" + users(1_001..2_200) + "\n" + "  \n" + users(2_201..2_300))
        assertEquals(ids(303..2_300), s.ids())
        assertEquals(HistoryPhase.IDLE, s.history.value)
        s.earlier(); assertEquals(ids(1..2_300), s.ids()); assertNull(s.history.value)
        // A whole file stays whole.
        file(b).writeText(users(1..1_000) + "\n" + users(1_001..1_998) + "\n")
        s.start(b); assertTrue(until { s.entries.value.size == 1_998 && s.offsetFor(b) == file(b).length() }); assertNull(s.history.value)
    }

    private val callRecord = """{"type":"assistant","uuid":"r","message":{"model":"m","content":[{"type":"text","text":"answer"},""" +
        """{"type":"tool_use","id":"toolu_1","name":"Bash","input":{"command":"ls"}},{"type":"tool_use","id":"toolu_2","name":"Bash","input":{}}]}}""" + "\n"
    private val resultRecord = """{"type":"user","uuid":"r","message":{"content":[{"type":"tool_result","tool_use_id":"t1","content":"1"},""" +
        """{"type":"tool_result","tool_use_id":"t2","content":"2"},{"type":"tool_result","tool_use_id":"t3","content":"3"}]}}""" + "\n"

    /** The older part is read up to the record of the oldest entry held: what was cut of that record would never come back. */
    @Test fun theHeadIsNotCutInsideARecord() {
        for ((record, its) in listOf(callRecord to listOf("r#0", "toolu_1", "toolu_2"), resultRecord to listOf("r#0", "r#1", "r#2"))) for (after in 4_998..4_999) {
            val s = opened(users(1..100) + record + users(101..1_000))
            for (from in 1_001..100 + after step 1_000) s.push(users(from..minOf(from + 999, 100 + after)))
            assertEquals(ids(101..100 + after), s.ids(), "$after after it"); assertEquals(HistoryPhase.IDLE, s.history.value)
            s.earlier()
            assertEquals(ids(1..100) + its + ids(101..100 + after), s.ids()); assertNull(s.history.value)
            runBlocking { s.stop() }
        }
    }

    @Test fun whatIsLetGoEndsWithARecordToo() {
        // Loaded, then so much came that the last 5000 begin inside the record.
        val s = opened(users(1..1_300) + callRecord + users(1_301..1_400)); s.push(users(1_401..5_400))
        s.earlier(); s.push(users(5_401..6_299))
        assertTrue(s.ids().indexOf("toolu_1") == s.ids().size - 5_001, "control: ${s.ids().size - s.ids().indexOf("toolu_1")}")
        val chars = s.releasableChars(); val held = s.entries.value.sumOf { textLength(it).toLong() }
        runBlocking { s.releaseHistory() }
        assertEquals(ids(1_301..6_299), s.ids())
        assertEquals(chars, held - s.entries.value.sumOf { textLength(it).toLong() }, "it frees what it said")
        s.earlier(); assertEquals(listOf("r#0", "toolu_1", "toolu_2", "u1301"), s.ids().let { l -> l.subList(l.indexOf("u1300") + 1, l.indexOf("u1301") + 1) })
    }

    @Test fun aTapRightAfterTheTailRestarted() {
        val s = opened(users(1..2_300)); restarted(s); s.earlier()
        assertEquals(ids(1..2_300), s.ids())
    }

    /** /resume writes a record again that was loaded from the older part: two rows with one key crash the list on Android. */
    @Test fun aLoadedRecordWrittenAgainIsShownOnce() {
        val s = opened(users(1..2_300)); s.earlier(); s.push(user("u5", "m5") + user("n", "x"))
        assertEquals(ids(1..2_300) + "n", s.ids())
    }

    @Test fun afterANewStartNothingIsLoaded() {
        val s = opened(users(1..2_300)); s.earlier(); connected = false; restarted(s)
        file(a).appendText(users(2_301..5_000)); connected = true
        runBlocking { s.pollNow() }
        assertEquals(ids(3_001..5_000), s.ids()); assertEquals(0L, s.releasableChars())
    }

    /** The head is cut under a load, and right after it: what was cut comes back, no hole, nothing twice. */
    @Test fun aCutHeadIsLoadedAgain() {
        val s = opened(users(1..2_000))
        s.push(users(2_001..5_500))
        assertEquals(ids(501..5_500), s.ids()); assertEquals(HistoryPhase.IDLE, s.history.value)
        assertEquals(400, s.earlier())
        assertEquals(ids(101..5_500), s.ids())
        // Loaded: the head stays while a few come, and goes at once when many do.
        s.push(users(5_501..6_400)); assertEquals(ids(101..6_400), s.ids())
        s.push(users(6_401..6_600)); assertEquals(ids(1_201..6_600), s.ids())
        assertEquals(400, s.earlier())
        assertEquals(ids(801..6_600), s.ids())
        repeat(2) { s.earlier() }
        assertEquals(ids(1..6_600), s.ids()); assertNull(s.history.value)
    }

    /** So much came while the part was read that the head went with it: that part no longer touches what is held. */
    @Test fun aPartReadBeforeTheHeadWasCutIsNotUsed() {
        val s = opened(users(1..2_400))
        assertNull(s.earlier { s.push(users(2_401..6_900)) })
        assertEquals(ids(1_901..6_900), s.ids()); assertEquals(HistoryPhase.IDLE, s.history.value)
        assertEquals(400, s.earlier())
        assertEquals(ids(1_501..6_900), s.ids())
    }

    /** At the entry limit every new record cuts the head: a load that runs must still get through. */
    @Test fun aLoadGetsThroughWhileRecordsCome() {
        val s = opened(users(1..2_000)); s.push(users(2_001..5_100))
        assertEquals(100, s.earlier { s.push(user("n1", "x")); s.push(user("n2", "x")) })
        assertEquals(ids(1..5_100) + listOf("n1", "n2"), s.ids())
    }

    @Test fun aRecordWrittenTwiceIsShownOnce() {
        val s = opened(users(1..200) + users(50..60) + users(201..2_189)) // the oldest one held is u50's copy... and later
        s.earlier()
        assertEquals(s.ids().size, s.ids().toSet().size)
        assertEquals(ids(1..2_189).toSet(), s.ids().toSet())
    }

    @Test fun aFileReplacedByAShorterOneIsReadByItsOwnOffsets() {
        val s = opened(users(1..2_300)); s.earlier { }
        assertNull(s.history.value)
        file(a).writeText((1..2_100).joinToString("") { user("v$it", "w") })
        runBlocking { s.pollNow() }
        assertEquals((101..2_100).map { "v$it" }, s.ids(), "nothing of the old file continues to it")
        assertEquals(HistoryPhase.IDLE, s.history.value)
        s.earlier(); assertEquals((1..2_100).map { "v$it" }, s.ids())
    }

    @Test fun aLoadFromAFileThatIsGoneSaysSo() = runBlocking {
        val s = opened(users(1..2_300))
        assertNotNull(s.beginHistory()); val req = assertNotNull(s.historyRequest())
        file(a).writeText(user("x", "y"))
        assertEquals(HistoryAnswer.Changed, read(req))
    }

    /** Away for long: more came than one backlog holds. The chat goes on from the backlog, and the tap fills all of it. */
    @Test fun aHoleInTheMiddleIsNotKept() {
        val s = opened(users(1..50))
        connected = false
        restarted(s)
        file(a).appendText(users(51..2_300)); connected = true
        runBlocking { s.pollNow() }
        assertEquals(ids(301..2_300), s.ids())
        assertEquals(HistoryPhase.IDLE, s.history.value)
        s.earlier(); assertEquals(ids(1..2_300), s.ids())
    }

    // ---- a queued prompt and its twin on the two sides of the seam ----

    private val later = "2026-06-07T10:00:20.000Z"

    @Test fun aTwinAcrossTheSeamIsShownOnce() {
        val s = opened(user("z", "x") + queued("q", "ano") + user("u", "ano", later) + users(1..1_999))
        assertEquals("u", s.ids().first())
        s.earlier()
        assertEquals(listOf("z", "u", "u1"), s.ids().take(3))
    }

    @Test fun theSamePromptOfAnotherTurnIsKept() {
        val s = opened(queued("q", "ano") + stop("s") + user("u", "ano", later) + users(1..1_999))
        s.earlier()
        assertEquals(listOf("q", "s", "u"), s.ids().take(3))
        // The one held already has its twin: the older one is a prompt of its own.
        file(b).writeText(user("w", "ano") + queued("q", "ano") + user("u", "ano", later) + users(1..1_998))
        s.start(b); assertTrue(until { s.entries.value.size == 1_999 && s.ids().first() == "q" }, "${s.ids().take(3)}")
        s.earlier()
        assertEquals(listOf("w", "q", "u1"), s.ids().take(3))
    }

    @Test fun aPairInsideThePartStaysAPair() {
        val s = opened(user("z", "x") + queued("q", "ano") + user("u", "ano", "2026-06-07T10:00:10.000Z") + user("u0", "ano", later) + users(1..1_999))
        s.earlier()
        assertEquals(listOf("z", "q", "u0", "u1"), s.ids().take(4))
    }

    @Test fun twoAlikeOnBothSidesOfTheSeamAreTwo() {
        val s = opened(user("z", "x") + queued("q1", "ano") + queued("q2", "ano") + user("ua", "ano", later) + user("ub", "ano", later) + users(1..1_998))
        s.earlier()
        assertEquals(listOf("z", "ua", "ub", "u1"), s.ids().take(4))
    }

    @Test fun theSameWordsADayLaterAreAnotherPrompt() {
        val s = opened(user("z", "x") + queued("q", "ano") + user("u", "ano", "2026-06-08T10:00:00.000Z") + users(1..1_999))
        s.earlier()
        assertEquals(listOf("z", "q", "u"), s.ids().take(3))
    }

    // ---- letting go ----

    @Test fun theEntryLimitIsBackAfterLettingGo() {
        val s = opened(users(1..2_000)); s.push(users(2_001..5_500)); s.earlier(); runBlocking { s.releaseHistory() }
        s.push(user("n", "x")); assertEquals(5_000, s.entries.value.size)
    }

    @Test fun whatWasLoadedCanBeLetGoAndLoadedAgain() = runBlocking {
        val s = opened(users(1..2_900))
        assertEquals(0L, s.releasableChars())
        s.earlier(); s.earlier()
        assertEquals((101..900).sumOf { "m$it".length }.toLong(), s.releasableChars())
        s.releaseHistory()
        assertEquals(ids(901..2_900), s.ids()); assertEquals(0L, s.releasableChars()); assertEquals(HistoryPhase.IDLE, s.history.value)
        s.earlier(); assertEquals(ids(501..2_900), s.ids())
        // Not under a load.
        val claim = assertNotNull(s.beginHistory()); s.releaseHistory(); assertEquals(ids(501..2_900), s.ids())
        s.endHistory(claim, HistoryPhase.IDLE)
        // Whole, then let go: offered again.
        s.earlier(); s.earlier(); assertNull(s.history.value)
        s.releaseHistory(); assertEquals(HistoryPhase.IDLE, s.history.value)
    }

    @Test fun oneLoadAtATimeAndItsPhases() {
        val s = opened(users(1..2_300))
        assertFalse(s.shown)
        val claim = assertNotNull(s.beginHistory()); assertEquals(HistoryPhase.LOADING, s.history.value)
        assertNull(s.beginHistory(), "a second tap")
        s.historyWaits(claim, true); assertEquals(HistoryPhase.WAITING, s.history.value)
        s.historyWaits(claim, false); assertEquals(HistoryPhase.LOADING, s.history.value)
        s.endHistory(claim, HistoryPhase.FAILED); assertEquals(HistoryPhase.FAILED, s.history.value)
        val again = assertNotNull(s.beginHistory(), "a retry")
        s.endHistory(claim, HistoryPhase.CHANGED); assertEquals(HistoryPhase.LOADING, s.history.value, "the end of another load")
        s.endHistory(again, HistoryPhase.IDLE)
        s.historyFull(); assertEquals(HistoryPhase.LIMIT, s.history.value)
        assertNull(s.beginHistory())
        assertSame(HistoryPhase.LIMIT, s.history.value)
    }
}
