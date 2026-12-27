package com.clauderemote.session.transcript

import com.clauderemote.testsupport.safeDeleteTree
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [HistoryReadCommand] run by real shells over real files. */
class TranscriptHistoryCommandTest {
    private val home: File = Files.createTempDirectory("txhist").toFile()
    private val file = File(home, "t.jsonl")
    private val shells = listOf("sh", "bash", "zsh").filter { s -> System.getenv("PATH").split(':').any { File(it, s).canExecute() } }

    @AfterTest fun end() = safeDeleteTree(home)

    private fun user(id: String, text: String) =
        """{"parentUuid":null,"type":"user","message":{"role":"user","content":"$text"},"uuid":"$id","timestamp":"2026-06-07T10:00:00.000Z"}"""
    private fun call(id: String, tool: String) =
        """{"parentUuid":null,"message":{"model":"m","content":[{"type":"tool_use","id":"$tool","name":"Bash","input":{"command":"ls"}}]},"type":"assistant","uuid":"$id"}"""
    private fun blob(tool: String) = """{"type":"api-request-blob","messages":[{"type":"tool_use","id":"$tool","name":"Bash"}]}"""
    private fun hook(id: String) = """{"parentUuid":"$id","isSidechain":false,"attachment":{"type":"hook_success","content":"x"},"type":"attachment","uuid":"h$id"}"""
    /** As Claude writes it: `data` before `media_type`, and a second copy in the tool's own result. */
    private fun picture(id: String, size: Int, typeFirst: Boolean = false): String {
        val data = "iVBORw0KGgo+/".repeat(size / 13 + 1).take(size)
        val source = if (typeFirst) """"type":"base64","media_type":"image/png","data":"$data"""" else """"type":"base64","data":"$data","media_type":"image/png""""
        return """{"parentUuid":"p","type":"user","message":{"role":"user","content":[{"tool_use_id":"t$id","type":"tool_result",""" +
            """"content":[{"type":"image","source":{$source}},{"type":"text","text":"popis $id"}]}]},"uuid":"$id","toolUseResult":{"type":"image","file":{"base64":"$data"}}}"""
    }

    private fun write(lines: List<String>) = file.writeText(lines.joinToString("") { it + "\n" })
    private fun run(body: String, shell: String = "sh", path: String? = null): String =
        ProcessBuilder(shell, "-c", "FILE='${file.path}'; $body").also { p -> path?.let { p.environment()["PATH"] = it + ":" + System.getenv("PATH") } }
            .start().inputStream.readBytes().toString(Charsets.UTF_8)
    private fun page(before: Long?, key: String? = null, end: Long = file.length(), shell: String = "sh") =
        assertIs<HistoryAnswer.Page>(HistoryReadCommand.parse(run(HistoryReadCommand.body(end, before, key), shell)))
    /** A record larger than the window is a part of its own, or the load would stand still there for good. */
    @Test fun aRecordLargerThanTheWindowIsPassed() {
        write(listOf(user("a", "1"), user("b", "x".repeat(5_000)), user("c", "3")))
        val before = file.length() - user("c", "3").length - 1
        val page = assertIs<HistoryAnswer.Page>(HistoryReadCommand.parse(run(HistoryReadCommand.body(file.length(), before, null, 2_000, 400, 1_000, 100_000)), 400, 1_000, 100_000))
        assertTrue(page.from < before)
    }

    @Test fun everyPictureOfARecordIsLeftOut() {
        val image = """{"type":"image","source":{"type":"base64","data":"${"A".repeat(5_000)}"}}"""
        write(listOf("""{"type":"user","message":{"role":"user","content":[$image,$image]},"uuid":"i"}"""))
        assertTrue(run(TranscriptReadCommand.body(0, 2_000)).length < 500)
    }

    private fun HistoryAnswer.Page.jsons() = records.map { it.json }

    /** Parts put together are the whole file without what the chat drops, whatever window, page and cut they are read with. */
    @Test fun thePartsPutTogetherAreTheWholeConversation() {
        val random = Random(7)
        val lines = (1..600).map { i ->
            when (random.nextInt(6)) {
                0 -> hook("u$i"); 1 -> blob("toolu_$i"); 2 -> call("a$i", "toolu_$i"); 3 -> picture("i$i", 300, i % 2 == 0)
                else -> user("u$i", "řádek $i 👩‍🚀 " + "žluť ".repeat(random.nextInt(60)))
            }
        }
        write(lines)
        val wanted = lines.filter { "hook_success" !in it && "api-request" !in it }.map { it.replace(Regex("\"(data|base64)\":\"[^\"]{200,}\""), "\"$1\":\"\"") }
        for (shell in shells) for ((scan, count, max) in listOf(Triple(64L shl 20, 40, 3 shl 20), Triple(20_000L, 400, 3 shl 20), Triple(20_000L, 30, 4_000), Triple(9_000L, 400, 5_000))) {
            val got = ArrayList<String?>()
            var before = file.length(); var parts = 0
            while (before > 0) {
                val out = run(HistoryReadCommand.body(file.length(), before, null, scan, count, 1 shl 20, max), shell)
                val p = assertIs<HistoryAnswer.Page>(HistoryReadCommand.parse(out, count, 1 shl 20, max), "$shell $scan $count $max at $before: ${out.takeLast(60)}")
                assertTrue(p.from < before)
                got.addAll(0, p.jsons()); before = p.from
                check(++parts < 500)
            }
            assertEquals<List<String?>>(wanted, got, "$shell $scan $count $max")
            assertTrue(parts > 3 || count == 400, "$parts parts")
        }
    }

    /** The oldest entry held is found where its record stands last: what lies between is read twice, not missed. */
    @Test fun theKeyIsFoundAtItsLastPlace() {
        val lines = listOf(user("a", "1"), user("b", "2"), user("c", "3"), user("b", "2"), user("d", "4"))
        write(lines)
        for (shell in shells) assertEquals(lines.take(3), page(null, HistoryReadCommand.keyOf(TranscriptEntry.UserPrompt("b", null, "2")), shell = shell).jsons(), shell)
    }

    /** Records the chat drops repeat the ids of tool calls just as they are, long after the call. */
    @Test fun aDroppedRecordThatNamesTheCallIsNotItsPlace() {
        val tool = "toolu_01Ab"
        val lines = listOf(user("a", "1"), call("b", tool), user("c", "3"), blob(tool), user("d", "4"))
        write(lines)
        val key = assertNotNull(HistoryReadCommand.keyOf(TranscriptEntry.ToolCall(tool, null, tool, "Bash", "", "")))
        assertEquals(lines.take(1), page(null, key).jsons())
    }

    /** The place is further back than one window. */
    @Test fun aKeyFarBackIsFound() {
        write(listOf(user("a", "1"), user("b", "2")) + (1..200).map { user("u$it", "x".repeat(100)) })
        val out = run(HistoryReadCommand.body(file.length(), null, "\"uuid\":\"b\"", scan = 2_000))
        assertEquals(listOf(user("a", "1")), assertIs<HistoryAnswer.Page>(HistoryReadCommand.parse(out)).jsons())
    }

    @Test fun anIdQuotedInATextIsNoPlace() {
        write(listOf(user("a", "1"), user("b", "2"), user("c", """vidim \"uuid\":\"b\" v logu""")))
        assertEquals(listOf(user("a", "1")), page(null, "\"uuid\":\"b\"").jsons())
    }

    @Test fun onlyAPlainIdGoesIntoTheCommand() {
        fun user(id: String) = HistoryReadCommand.keyOf(TranscriptEntry.UserPrompt(id, null, ""))
        assertEquals("\"uuid\":\"aa-1\"", user("aa-1#3"))
        for (bad in listOf("a'b", "a b", "\$(id)", "", "x".repeat(200))) assertNull(user(bad), bad)
        assertEquals("\"leafUuid\":\"l1\"", HistoryReadCommand.keyOf(TranscriptEntry.SystemNote("summary:l1", null, "summary", "")))
        assertNull(HistoryReadCommand.keyOf(TranscriptEntry.SystemNote("summary#-12", null, "summary", "")))
        assertEquals("\"uuid\":\"a\"", HistoryReadCommand.keyOf(TranscriptEntry.ToolCall("a#0", null, "a#0", "x", "", "")), "a call without an id of its own")
    }

    /** What is over the size comes as a gap that says so, and the next part goes on before it. */
    @Test fun aRecordTooLargeIsSkippedAndSaidSo() {
        val lines = listOf(user("a", "1"), user("b", "x".repeat(6 * 1024 * 1024)), user("c", "3"))
        write(lines)
        val p = page(file.length())
        assertEquals(listOf(lines[0], null, lines[2]), p.jsons())
        assertEquals(0, p.from)
        val note = assertIs<TranscriptEntry.SystemNote>(p.entries(PromptTwins())[1])
        assertEquals(SKIPPED_RECORD_SUBTYPE, note.subtype)
        assertEquals("skipped:${lines[0].length + 1}", note.id)
    }

    /** 40 MB of pictures: the records stay, with their text, and all of them come in one part. */
    @Test fun picturesAreLeftOut() {
        val lines = (1..20).map { picture("i$it", 1_000_000, typeFirst = it % 2 == 0) }
        write(lines)
        val out = run(HistoryReadCommand.body(file.length(), file.length(), null))
        assertTrue(out.length < 20_000, "${out.length}")
        val results = assertIs<HistoryAnswer.Page>(HistoryReadCommand.parse(out)).entries(PromptTwins()).map { assertIs<TranscriptEntry.ToolResult>(it) }
        assertEquals((1..20).map { "[image]\npopis i$it" }, results.map { it.text })
        assertTrue(results.all { it.images == listOf(ToolImage("image/png", 0)) })
    }

    @Test fun whatWasAppendedMeanwhileIsNotRead() {
        val lines = listOf(user("a", "1"), user("b", "2"))
        write(lines); val end = file.length()
        file.appendText(user("a", "1") + "\n" + user("c", "3") + "\n")
        assertEquals(emptyList(), page(null, "\"uuid\":\"a\"", end = end).jsons())
        assertEquals(lines, page(end, end = end).jsons())
    }

    @Test fun aFileThatIsNotTheOneAnymoreIsSaidSo() {
        write(listOf(user("a", "1")))
        for (shell in shells) {
            assertEquals(HistoryAnswer.Changed, HistoryReadCommand.parse(run(HistoryReadCommand.body(file.length() + 1, file.length(), null), shell)))
            assertEquals(HistoryAnswer.Changed, HistoryReadCommand.parse(run(HistoryReadCommand.body(file.length(), null, "\"uuid\":\"neni\""), shell)))
        }
        val gone = HistoryReadCommand.command(HistoryRequest("aaaaaaaa-0000-4000-8000-000000000009", "/it's not", HistoryCursor(), 1, 1, null))
        val out = ProcessBuilder("sh", "-c", gone).also { it.environment()["HOME"] = home.path }.start().inputStream.readBytes().decodeToString()
        assertEquals(HistoryAnswer.Changed, HistoryReadCommand.parse(out))
    }

    /** busybox: `grep` knows no `-b`. */
    @Test fun aServerWithoutTheToolsIsAFailure() {
        write(listOf(user("a", "1")))
        val bin = File(home, "bin").also { it.mkdirs() }
        File(bin, "grep").run { writeText("#!/bin/sh\necho 'grep: unrecognized option: b' >&2; exit 2\n"); setExecutable(true) }
        assertEquals(HistoryAnswer.Broken, HistoryReadCommand.parse(run(HistoryReadCommand.body(file.length(), file.length(), null), path = bin.path)))
    }

    /** A connection that fell at any moment: the answer is used whole or not at all. */
    @Test fun aCutAnswerIsNeverUsed() {
        write((1..50).map { user("u$it", "m$it") })
        val out = run(HistoryReadCommand.body(file.length(), file.length(), null)).trimEnd()
        assertIs<HistoryAnswer.Page>(HistoryReadCommand.parse(out))
        for (n in 0 until out.length) assertEquals(HistoryAnswer.Broken, HistoryReadCommand.parse(out.take(n)), "$n of ${out.length}")
        val hole = out.replaceRange(20, 200, "")
        assertEquals(HistoryAnswer.Broken, HistoryReadCommand.parse(hole))
    }

    @Test fun aNulByteHidesNothing() {
        file.writeBytes((user("a", "1") + "\n").toByteArray() + byteArrayOf(0, 10) + (user("b", "2") + "\n").toByteArray())
        assertEquals(listOf("a", "b"), page(file.length()).entries(PromptTwins()).map { it.id })
    }
}
