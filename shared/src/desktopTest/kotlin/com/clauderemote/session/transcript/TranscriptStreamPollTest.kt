package com.clauderemote.session.transcript

import com.clauderemote.model.SshServer
import com.clauderemote.session.SteppedTime
import com.clauderemote.session.service.TabChannel
import com.clauderemote.session.service.TabChannels
import com.clauderemote.testsupport.safeDeleteTree
import com.jcraft.jsch.FakeSession
import com.jcraft.jsch.LocalExecChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [TranscriptStream]'s own polling over a real file: its shell command runs in a local `sh` with a private HOME
 * ([LocalExecChannel]), so what is tested is the command, the offsets and the loop together. Real dispatchers; real time too, except in a
 * test that steps the loop's own ([stepped]).
 */
class TranscriptStreamPollTest {
    private val home: File = Files.createTempDirectory("txpoll").toFile()
    private val dir = File(home, ".claude/projects/-w").also { it.mkdirs() }
    private val polls = CopyOnWriteArrayList<Long>()
    /** Shell put in front of the next polls' command. */
    @Volatile private var pre = ""
    @Volatile private var broken = false
    private val session = FakeSession { _ ->
        polls += System.currentTimeMillis()
        if (broken) error("no channel")
        val p = pre
        LocalExecChannel(mapOf("HOME" to home.path)) { p + it }
    }
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.Default)
    private val a = "aaaaaaaa-0000-4000-8000-000000000001"
    private val b = "bbbbbbbb-0000-4000-8000-000000000002"

    /** Set by [stepped]: the time the pauses between the polls run on. */
    private var time: SteppedTime? = null

    /** From here on the loops of this test wait on a time that [until] and [pass] step. Not for a test of the least gap between two polls: the stream measures that on the machine's clock. */
    private fun stepped() { time = SteppedTime() }
    private fun pass(ms: Long) = time!!.pass(ms)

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
    private fun hook(id: String) =
        """{"parentUuid":"$id","isSidechain":false,"attachment":{"type":"hook_success","content":"x"},"type":"attachment","uuid":"h$id"}""" + "\n"

    /** While false the tab's transport has no room for a poll: the tick is skipped. */
    @Volatile private var room = true
    private val asked = CopyOnWriteArrayList<Long>()
    private val channels = object : TabChannels {
        override suspend fun reserve(session: com.jcraft.jsch.Session): TabChannel? {
            asked += System.currentTimeMillis()
            return if (room) TabChannels.UNCOUNTED.reserve(session) else null
        }
    }

    private fun stream(background: Boolean = false, active: Boolean = !background, daemon: Boolean = false) = TranscriptStream(
        SshServer(id = "s", name = "s", host = "127.0.0.1", port = 1, username = "u"), "/w", time?.let { CoroutineScope(job + it) } ?: scope,
        liveSession = { session }, isBackground = { background }, isActiveTab = { active }, daemonActive = { daemon }, tabChannels = channels,
    )

    private fun until(ms: Long = 10_000, cond: () -> Boolean): Boolean {
        time?.let { return it.until(ms, cond) }
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(20) }
        return cond()
    }

    private fun TranscriptStream.texts() = entries.value.filterIsInstance<TranscriptEntry.UserPrompt>().map { it.text }

    // ---- which lines a backlog holds ----

    @Test fun hookAndMetadataRecordsDoNotPushTheConversationOut() {
        file(a).writeText(
            (1..300).joinToString("") { user("u$it", "m$it") } + queued("q", "z fronty") +
                (1..1_500).joinToString("") { hook("$it") + """{"type":"api-request","id":"$it"}""" + "\n" + """{"type":"mode","mode":"x"}""" + "\n" }
        )
        val s = stream(); s.start(a)
        assertTrue(until { s.texts().isNotEmpty() }, "nothing shown, status ${s.status.value}")
        assertEquals((1..300).map { "m$it" } + "z fronty", s.texts())
        assertFalse(s.history.value != null, "the whole conversation is there")
        assertEquals(file(a).length(), s.offsetFor(a), "the offset counts the file's bytes, not the filtered ones")
    }

    @Test fun aPromptThatQuotesAHookRecordIsNotFilteredOut() {
        val quote = """vidim {\"attachment\":{\"type\":\"hook_success\"}} a {\"type\":\"mode\"}"""
        file(a).writeText(user("1", quote) + """{"type":"assistant","uuid":"2","message":{"content":[{"type":"text","text":"$quote"}]}}""" + "\n")
        val s = stream(); s.start(a)
        assertTrue(until { s.entries.value.isNotEmpty() })
        assertEquals(listOf("1", "2#0"), s.entries.value.map { it.id })
    }

    @Test fun moreThanTheKeptLinesIsTruncatedAndExactlyThatManyIsNot() {
        file(a).writeText((1..2_001).joinToString("") { user("u$it", "m$it") + hook("$it") })
        file(b).writeText((1..2_000).joinToString("") { user("u$it", "m$it") + hook("$it") })
        val s = stream(); s.start(a)
        assertTrue(until { s.texts().size == 2_000 }, "${s.texts().size}")
        assertEquals("m2", s.texts().first())
        assertTrue(s.history.value != null)
        s.start(b)
        assertTrue(until { s.texts() == (1..2_000).map { "m$it" } })
        assertFalse(s.history.value != null)
    }

    /** 20 MB in 200 records of two-byte letters: the newest 6 MB come and the chat says that the rest is missing. */
    @Test fun aBacklogIsCappedInBytes() {
        val text = "\u017e".repeat(50_000)
        file(a).writeText((1..200).joinToString("") { user("u$it", "$it $text") })
        val s = stream(); s.start(a)
        assertTrue(until(30_000) { s.texts().isNotEmpty() })
        val numbers = s.texts().map { it.substringBefore(' ').toInt() }
        assertEquals((201 - numbers.size..200).toList(), numbers, "the newest records, whole and in order")
        // GNU tail stops at 62; the one of Ubuntu 26.04 (uutils 0.10) sends a few per cent more than it was asked for.
        assertTrue(numbers.size in 55..64, "${numbers.size}")
        assertTrue(s.history.value != null)
    }

    /** The seam between the server's filter and the parser: nothing the parser makes an entry of may be left out by the filter. */
    @Test fun everyKindOfRecordTheParserReadsPassesTheFilter() {
        fun system(id: String, rest: String) = """{"type":"system","uuid":"$id",$rest}""" + "\n"
        val kinds = listOf(
            user("u1", "prompt"), user("u2", "<command-name>/clear</command-name>"), user("u3", "<bash-input>ls</bash-input>"),
            user("u4", "[Request interrupted by user]"),
            """{"parentUuid":null,"type":"user","uuid":"u5","message":{"content":[{"type":"tool_result","tool_use_id":"t1","content":"r"}]}}""" + "\n",
            """{"parentUuid":null,"type":"user","uuid":"u6","isCompactSummary":true,"message":{"content":"souhrn"}}""" + "\n",
            """{"type":"assistant","uuid":"a1","message":{"model":"m","usage":{"input_tokens":7},"content":[{"type":"text","text":"x"},""" +
                """{"type":"thinking","thinking":"y"},{"type":"tool_use","id":"t1","name":"Bash","input":{"command":"ls"}}]}}""" + "\n",
            """{"type":"assistant","uuid":"a2","isApiErrorMessage":true,"message":{"content":[{"type":"text","text":"limit"}]}}""" + "\n",
            system("s1", """"subtype":"stop_hook_summary""""), system("s2", """"subtype":"turn_duration","durationMs":5"""),
            system("s3", """"subtype":"compact_boundary","content":"c""""), system("s4", """"subtype":"api_error","content":"e""""),
            """{"type":"summary","summary":"s","leafUuid":"l1"}""" + "\n",
            queued("q1", "z fronty"),
        )
        for (k in kinds) assertTrue(TranscriptParser.parseLines(sequenceOf(k)).isNotEmpty(), "not a record the parser reads: $k")
        file(a).writeText(kinds.joinToString("") { it + hook("h") })
        val s = stream(); s.start(a)
        assertTrue(until { s.entries.value.isNotEmpty() })
        assertEquals(TranscriptParser.parseLines(kinds.asSequence()), s.entries.value)
        assertTrue(until { s.contextTokens.value == null }, "the compaction after the usage")
    }

    private fun attachment(id: String, body: String) =
        """{"parentUuid":"p","isSidechain":false,"attachment":{$body},"type":"attachment","uuid":"$id","timestamp":"2026-06-07T10:00:00.000Z"}""" + "\n"
    private val task = """{"id":"3","subject":"Napsat testy","description":"dlouhy popis","status":"pending","blocks":[],"blockedBy":[]}"""

    /** Of all attachments whose type starts like the two we read, only those two come over the wire. */
    @Test fun onlyATaskReminderWithTasksPassesTheFilter() {
        val dropped = listOf(
            """"type":"task_reminder","content":[],"itemCount":0""", """"type":"total_tokens_reminder","used":1""",
            """"type":"task_status","taskId":"b1"""", """"type":"thinking_drop","n":1""", """"type":"todo_reminder","content":[$task]""",
            """"type":"hook_success","content":"x"""",
        )
        file(a).writeText(
            user("1", "one") + dropped.mapIndexed { i, d -> attachment("d$i", d) }.joinToString("") +
                attachment("t", """"type":"task_reminder","content":[$task],"itemCount":1""") + queued("q", "z fronty")
        )
        // The command itself: the parser would drop most of them too.
        val out = shell(TranscriptReadCommand.body(0, 100)).lines().filter { it.startsWith("{") }
        assertEquals(listOf("1", "t", "q"), out.map { Regex(""""uuid":"(\w+)"""").find(it)!!.groupValues[1] })
        val s = stream(); s.start(a)
        assertTrue(until { s.entries.value.size == 3 }, "${s.entries.value}")
        val note = s.entries.value[1] as TranscriptEntry.SystemNote
        assertEquals("task_reminder", note.subtype)
    }

    private fun shell(body: String): String =
        ProcessBuilder("sh", "-c", "FILE='${file(a).path}'; $body").start().inputStream.readBytes().toString(Charsets.UTF_8)

    /** A result of `Read` on a picture: the base64 is there twice, and mostly before its `media_type`. */
    private fun picture(id: String, size: Int, typeFirst: Boolean = false): String {
        val data = "iVBORw0KGgo+/".repeat(size / 13 + 1).take(size - 2) + "=="
        val source = if (typeFirst) """"type":"base64","media_type":"image/png","data":"$data"""" else """"type":"base64","data":"$data","media_type":"image/png""""
        return """{"parentUuid":"p","isSidechain":false,"type":"user","message":{"role":"user","content":[{"tool_use_id":"t$id","type":"tool_result",""" +
            """"content":[{"type":"image","source":{$source}}]}]},"uuid":"$id","timestamp":"2026-06-07T10:00:00.000Z",""" +
            """"toolUseResult":{"type":"image","file":{"base64":"$data","type":"image/png","originalSize":$size}}}""" + "\n"
    }

    /** 12 MB of pictures behind a prompt: without their base64 the prompt is still within the 6 MB, and the records stay. */
    @Test fun picturesDoNotPushTheConversationOut() {
        stepped()
        file(a).writeText(user("1", "zacatek") + (1..20).joinToString("") { picture("i$it", 300_000, typeFirst = it % 2 == 0) } + user("2", "konec"))
        val out = shell(TranscriptReadCommand.body(0, 2_001))
        assertTrue(out.length < 20_000, "${out.length} characters came")
        val s = stream(); s.start(a)
        assertTrue(until { s.texts().isNotEmpty() })
        assertEquals(listOf("zacatek", "konec"), s.texts())
        assertFalse(s.history.value != null)
        val results = s.entries.value.filterIsInstance<TranscriptEntry.ToolResult>()
        assertEquals(20, results.size)
        assertTrue(results.all { it.text == "[image]" && it.images == listOf(ToolImage("image/png", 0)) }, "$results")
        assertEquals(file(a).length(), s.offsetFor(a), "the offset counts the file, not what came")
        // An increment too, and the one after it goes on from the right byte.
        file(a).appendText(picture("j", 300_000) + user("3", "dalsi"))
        assertTrue(until { "dalsi" in s.texts() })
        assertEquals(file(a).length(), s.offsetFor(a))
        file(a).appendText(user("4", "posledni"))
        assertTrue(until { "posledni" in s.texts() })
        assertEquals(25, s.entries.value.size)
    }

    @Test fun anIncrementComesWithoutThePictures() {
        val head = user("1", "one")
        file(a).writeText(head + picture("i", 300_000))
        val out = shell(TranscriptReadCommand.body(head.length.toLong(), 2_001))
        assertTrue(out.length < 1_000, "${out.length}")
        assertTrue(out.trimEnd().endsWith("__OFFSET__${file(a).length()} ${head.length}"))
    }

    /** What only looks like a picture stays: a quoted record, a short value, a text of base64 letters. */
    @Test fun onlyPicturesAreCut() {
        val long = "A".repeat(400)
        val lines = listOf(
            user("1", """vidim \"data\":\"$long\" a dal"""), user("2", long),
            """{"type":"assistant","uuid":"3","message":{"content":[{"type":"tool_use","id":"x","name":"Up","input":{"data":"QUJD","base64":"QUJD"}}]}}""" + "\n",
        )
        file(a).writeText(lines.joinToString(""))
        assertEquals(lines.joinToString(""), shell(TranscriptReadCommand.body(0, 100)).substringBefore("\n__OFFSET__"))
    }

    /** One NUL in a record and grep without `-a` calls the whole file binary: an empty chat. */
    @Test fun aNulByteDoesNotHideTheBacklog() {
        file(a).writeBytes(user("1", "one").toByteArray() + byteArrayOf(0, 10) + user("2", "two").toByteArray())
        val s = stream(); s.start(a)
        until { s.texts().size == 2 }
        assertEquals(listOf("one", "two"), s.texts())
    }

    @Test fun aBacklogIsSearchedOnlySoFarBack() {
        file(a).outputStream().buffered().use { out ->
            out.write(user("1", "zacatek").toByteArray())
            val blob = ("""{"type":"api-request-blob","d":"""" + "x".repeat(1024 * 1024) + "\"}\n").toByteArray()
            repeat(65) { out.write(blob) }
            out.write(user("2", "konec").toByteArray())
        }
        val s = stream(); s.start(a)
        assertTrue(until(30_000) { s.texts().isNotEmpty() })
        assertEquals(listOf("konec"), s.texts())
        assertTrue(s.history.value != null)
        assertEquals(file(a).length(), s.offsetFor(a))
    }

    // ---- offsets ----

    @Test fun aRecordCaughtHalfWrittenIsReadWholeLater() {
        stepped()
        val two = user("2", "dva \u017elu\u0165"); val cutAt = two.length - 20
        val four = user("4", "four")
        file(a).writeText(user("1", "one") + two.take(cutAt))
        val s = stream(); s.start(a)
        assertTrue(until { s.texts() == listOf("one") })
        assertEquals(user("1", "one").length.toLong(), s.offsetFor(a), "the offset stands at the end of the last whole line")
        file(a).appendText(two.drop(cutAt) + user("3", "three") + four.take(30))
        assertTrue(until { "three" in s.texts() })
        runBlocking { s.pollNow() }
        file(a).appendText(four.drop(30))
        assertTrue(until { "four" in s.texts() })
        assertEquals(listOf("one", "dva \u017elu\u0165", "three", "four"), s.texts())
        assertEquals(file(a).length(), s.offsetFor(a))
    }

    @Test fun aFileThatShrankIsReadFromItsStart() {
        stepped()
        file(a).writeText((1..50).joinToString("") { user("u$it", "m$it") })
        val s = stream(); s.start(a)
        assertTrue(until { s.texts().size == 50 })
        file(a).writeText(user("n1", "new"))
        assertTrue(until { "new" in s.texts() })
        assertEquals(file(a).length(), s.offsetFor(a))
        assertFalse(s.history.value != null)
    }

    /** The queued record comes with the poll, its twin with a push. */
    @Test fun aTwinSplitBetweenAPollAndAPushIsShownOnce() {
        file(a).writeText(queued("q", "ano"))
        val s = stream(daemon = true); s.start(a); assertTrue(until { s.texts().size == 1 })
        val from = file(a).length(); val twin = user("u", "ano", "2026-06-07T10:00:20.000Z")
        file(a).appendText(twin)
        runBlocking { s.pushLines(a, listOf(twin.trim()), file(a).length(), from) }
        assertEquals(listOf("q"), s.entries.value.map { it.id })
        assertEquals(file(a).length(), s.offsetFor(a), "the push was taken")
    }

    // ---- rotation ----

    @Test fun aReturnToAConversationShowsItsQueuedPromptsAgain() {
        file(a).writeText(user("1", "one") + queued("2", "two")); file(b).writeText(user("3", "bee"))
        val s = stream()
        s.start(a); assertTrue(until { s.texts().size == 2 })
        s.start(b); assertTrue(until { s.texts() == listOf("bee") })
        s.start(a); until(5_000) { s.texts().size == 2 }
        assertEquals(listOf("one", "two"), s.texts())
    }

    @Test fun theSameShortPromptAfterClearIsShown() {
        file(a).writeText(queued("2", "ano"))
        file(b).writeText(user("3", "ano", "2026-06-07T10:03:00.000Z") + user("4", "dal", "2026-06-07T10:04:00.000Z"))
        val s = stream()
        s.start(a); assertTrue(until { s.texts().size == 1 })
        s.start(b); assertTrue(until { "dal" in s.texts() })
        assertEquals(listOf("ano", "dal"), s.texts())
    }

    @Test fun aNewConversationDoesNotKeepTheContextFigureOfTheOldOne() {
        file(a).writeText("""{"type":"assistant","uuid":"x","message":{"model":"m","usage":{"input_tokens":190000},"content":[{"type":"text","text":"hi"}]}}""" + "\n")
        file(b).writeText(user("3", "bee"))
        val s = stream()
        s.start(a); assertTrue(until { s.contextTokens.value == 190_000L })
        s.start(b); assertTrue(until { s.texts() == listOf("bee") })
        assertEquals(null, s.contextTokens.value)
    }

    /** /resume while a slow poll of the old file runs and the redraw asks for one more: the new file is read from its start. */
    @Test fun aPollDuringARotationKeepsTheOrder() {
        file(a).writeText(user("a1", "old"))
        file(b).writeText((1..50).joinToString("") { user("b$it", "m$it") })
        val gate = File(home, "gate")
        val s = stream(); s.start(a); assertTrue(until { s.texts() == listOf("old") })
        gate.writeText(""); pre = "while [ -f '${gate.path}' ]; do sleep 0.05; done; "
        val n = polls.size
        scope.launch { s.pollNow() }
        assertTrue(until { polls.size > n }); Thread.sleep(100)
        s.start(b); Thread.sleep(300)
        scope.launch { s.pollNow() }; Thread.sleep(200)
        pre = ""; gate.delete()
        assertTrue(until { "m1" in s.texts() }); Thread.sleep(500)
        assertEquals((1..50).map { "m$it" }, s.texts())
    }

    // ---- cadence ----

    /** The daemon goes on past a dropped batch, so only a poll brings the hole: soon, and one for a burst of drops. */
    @Test fun aBatchDroppedForAGapIsReadSoon() {
        file(a).writeText(user("1", "one"))
        val s = stream(daemon = true); s.start(a); assertTrue(until { s.texts() == listOf("one") })
        Thread.sleep(300)
        val hole = user("2", "two")
        file(a).appendText(hole)
        val start = file(a).length()
        val three = user("3", "three"); file(a).appendText(three)
        val n = polls.size
        repeat(20) { runBlocking { s.pushLines(a, listOf(three.trim()), file(a).length(), start) } }
        assertTrue(until(5_000) { "three" in s.texts() }, "5 s after the gap: ${s.texts()}, polls ${polls.size - n}")
        assertEquals(listOf("one", "two", "three"), s.texts())
        Thread.sleep(2_500)
        assertTrue(polls.size - n <= 2, "a burst of dropped batches made ${polls.size - n} polls")
    }

    /** Gaps that never end (every batch starts past what the file gives us) cost one poll a second, not one per batch. */
    @Test fun droppedBatchesDoNotMakeAPollEach() {
        file(a).writeText(user("1", "one"))
        val s = stream(daemon = true); s.start(a); assertTrue(until { s.texts() == listOf("one") })
        Thread.sleep(300)
        val n = polls.size
        repeat(30) {
            runBlocking { s.pushLines(a, listOf(user("x$it", "x").trim()), file(a).length() + 2_000, file(a).length() + 1_000) }
            Thread.sleep(100)
        }
        assertTrue(polls.size - n in 2..5, "30 dropped batches in 3 s made ${polls.size - n} polls")
    }

    @Test fun aSessionWithNothingToShowPollsFastOnlyWhereItIsWatched() {
        stepped()
        val hidden = stream(background = true).also { it.start(a) }
        pass(6_000)
        assertTrue(polls.size in 1..2, "in the background: ${polls.size} polls in 6 s")
        runBlocking { hidden.stop() }
        polls.clear()
        val other = stream(active = false).also { it.start(a) }
        pass(6_000)
        assertTrue(polls.size in 1..2, "in another tab: ${polls.size} polls in 6 s")
        runBlocking { other.stop() }
        polls.clear()
        stream().start(a)
        assertTrue(until(6_000) { polls.size >= 3 }, "watched: ${polls.size} polls")
    }

    /** A tick that found no room read nothing: it comes again soon in every tab, and only a tick that did read slows down. */
    @Test fun aTickWithoutRoomIsRepeatedSoonAndTheFirstReadEndsThat() {
        stepped()
        room = false
        val s = stream(active = false); s.start(a)
        assertTrue(until(6_000) { asked.size >= 3 }, "without room: ${asked.size} tries in 6 s")
        assertEquals(0, polls.size)
        assertTrue(s.status.value != TranscriptStream.NO_DATA_YET, "it never used the link: ${s.status.value}")
        room = true
        assertTrue(until(3_000) { polls.size == 1 })
        pass(5_000)
        assertEquals(1, polls.size, "nothing to show, but it was read: the slow cadence")
    }

    /** Nobody looks and the link is away (a phone without a network): the tries thin out. */
    @Test fun inTheBackgroundTheTriesWithoutRoomThinOut() {
        stepped()
        room = false
        stream(background = true).start(a)
        pass(12_000) // at 0, 1.5, 4.5, 9 s
        assertTrue(asked.size in 3..4, "${asked.size} tries in 12 s")
    }

    /** The poll a dropped batch asked for finds no room, then an error: the wish outlives both. */
    @Test fun aWishForAPollOutlivesASkippedTickAndAnError() {
        file(a).writeText(user("1", "one"))
        val s = stream(daemon = true); s.start(a); assertTrue(until { s.texts() == listOf("one") })
        Thread.sleep(300)
        fun drop() {
            val start = file(a).length() + user("x", "hole").length
            file(a).appendText(user("x", "hole") + user("y${polls.size}", "late"))
            runBlocking { s.pushLines(a, listOf("{}"), file(a).length(), start) }
        }
        room = false
        val before = asked.size
        drop()
        assertTrue(until(6_000) { asked.size >= before + 2 }, "asked ${asked.size - before} times")
        assertEquals(listOf("one"), s.texts())
        room = true
        assertTrue(until(4_000) { "late" in s.texts() }, "after the skipped ticks: ${s.texts()}")

        val shown = s.entries.value.size
        val tries = asked.size
        broken = true
        drop()
        assertTrue(until(4_000) { asked.size > tries && s.status.value.orEmpty().startsWith("reconnecting") }, "${s.status.value}")
        broken = false
        assertTrue(until(4_000) { s.entries.value.size > shown }, "after the error: ${s.texts()}")
    }

    /** A push before the backlog is loaded is dropped and must bring the poll that loads it. */
    @Test fun aPushBeforeTheBacklogBringsAPoll() {
        val s = stream(daemon = true, active = false); s.start(a)
        assertTrue(until { s.status.value == TranscriptStream.NO_DATA_YET }) // no file yet: the next tick is 15 s away
        file(a).writeText(user("1", "one"))
        runBlocking { s.pushLines(a, listOf(user("1", "one").trim()), file(a).length(), 0) }
        assertTrue(until(5_000) { s.texts() == listOf("one") })
    }

    // ---- the rest ----

    @Test fun aCompactionDropsTheContextFigure() {
        stepped()
        file(a).writeText(
            """{"type":"assistant","uuid":"x","message":{"model":"m","usage":{"input_tokens":190000},"content":[{"type":"text","text":"hi"}]}}""" + "\n"
        )
        val s = stream(); s.start(a)
        assertTrue(until { s.contextTokens.value == 190_000L })
        file(a).appendText("""{"type":"system","subtype":"compact_boundary","uuid":"y","content":"Conversation compacted"}""" + "\n")
        assertTrue(until { s.entries.value.size == 2 })
        until(200) { s.contextTokens.value == null }
        assertEquals(null, s.contextTokens.value)
    }

    @Test fun aClosedStreamLeavesNoJobBehind() = runBlocking {
        repeat(5) { val s = stream(); s.start(a); s.stop() }
        assertEquals(0, job.children.count { it.isActive })
    }
}
