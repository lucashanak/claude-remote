package com.clauderemote.voice.assistant

import com.clauderemote.session.service.ReplyGuard
import com.clauderemote.session.service.StdinScript
import com.clauderemote.testsupport.cancelAndWait
import com.clauderemote.testsupport.safeDeleteTree
import com.clauderemote.voice.Microphone
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Both halves of the voice assistant together: the app's own command, run as the exec runs it (a real bash, [StdinScript]),
 * against the server's `cr-voice` as `install.sh` installs it, and its answer read by the app. Only the model and the wiki are
 * made up (loopback), and the list of sessions is a file. A HOME of its own; no tmux, nothing left running.
 */
class VoiceServerEndToEndTest {
    private val root = Files.createTempDirectory("voice-e2e").toFile()
    private val home = File(root, "home").apply { mkdirs() }
    private val voiceDir = File(home, ".claude-remote/voice")
    private val pool = Executors.newCachedThreadPool()

    /** The text of a dictation -> the model's items; a missing one is an error 500 of the model. */
    private val model = HashMap<String, String>()
    private val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
    @Volatile private var modelGate: CountDownLatch? = null
    private val wikiDocs = java.util.concurrent.ConcurrentHashMap<String, JsonObject>()
    private val wikiKeys = java.util.concurrent.CopyOnWriteArrayList<String?>()

    private val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        executor = pool
        createContext("/v1/chat/completions") { x -> x.model() }
        createContext("/api/") { x -> x.wiki() }
        start()
    }
    private val base = "http://127.0.0.1:${http.address.port}"

    private fun HttpExchange.body() = Json.parseToJsonElement(requestBody.readBytes().decodeToString()).jsonObject
    private fun HttpExchange.answer(status: Int, body: String) {
        val b = body.toByteArray()
        sendResponseHeaders(status, b.size.toLong())
        responseBody.use { it.write(b) }
    }

    private fun HttpExchange.model() {
        val said = body()["messages"]!!.jsonArray.last().jsonObject["content"]!!.jsonPrimitive.content
        asked += said
        modelGate?.await(30, TimeUnit.SECONDS)
        val items = model[said] ?: return answer(500, "{}")
        val message = buildJsonObject { put("message", buildJsonObject { put("content", """{"items":$items}""") }) }
        answer(200, buildJsonObject { put("choices", JsonArray(listOf(message))) }.toString())
    }

    private fun HttpExchange.wiki() {
        wikiKeys += requestHeaders.getFirst("Authorization")
        val b = body()
        val id = b["id"]!!.jsonPrimitive.content
        fun text() = wikiDocs[id]?.get("text")?.jsonPrimitive?.content.orEmpty()
        fun keep(text: String) = buildJsonObject { put("id", id); put("url", "/doc/$id"); put("text", text) }.also { wikiDocs[id] = it }
        val doc = when (requestURI.path.substringAfterLast('/')) {
            "documents.info" -> wikiDocs[id]
            "documents.create" -> keep(b["text"]!!.jsonPrimitive.content)
            else -> { assertEquals(JsonPrimitive("append"), b["editMode"]); keep(text() + b["text"]!!.jsonPrimitive.content) }
        } ?: return answer(404, "{}")
        answer(200, buildJsonObject { put("data", doc) }.toString())
    }

    private fun env(b: ProcessBuilder) = b.apply {
        environment().keys.removeAll { it.startsWith("JARVIS_") || it.startsWith("CLAUDE") || it.startsWith("TMUX") }
        environment()["HOME"] = home.path
        environment()["JARVIS_VOICE_SPAWN"] = "0"
        directory(home)
    }

    @BeforeTest fun install() {
        val p = env(ProcessBuilder("bash", File("../tools/jarvis/install.sh").canonicalPath, "--prefix", File(home, ".local").path, "--no-test"))
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertEquals(0, p.waitFor(), out)
        voiceDir.mkdirs()
        config(4_000)
        File(home, ".config").mkdirs()
        File(home, ".config/outline.env").writeText("OUTLINE_TOKEN=tok-e2e\n")
        // jarvis-d's own picture of the sessions, fresh for the whole test: tmux is not asked
        val sessions = listOf(ESHOP to "eshop", WEB to "web", WEB2 to "web-admin").associate { (n, l) -> n to buildJsonObject { put("short", l); put("state", "idle") } }
        File(home, ".claude-remote/jarvis").mkdirs()
        File(home, ".claude-remote/jarvis/status.json").writeText(
            buildJsonObject { put("d_heartbeat", System.currentTimeMillis() + 3_600_000); put("sessions", JsonObject(sessions)) }.toString(),
        )
    }

    private fun config(timeoutMs: Int) =
        File(voiceDir, "config.json").writeText("""{"modelUrl":"$base/v1","wikiUrls":["$base/api","https://wiki.example.com/api"],"collectionId":"c0000000-0000-4000-8000-000000000001","timeoutMs":$timeoutMs}""")

    @AfterTest fun cleanup() {
        modelGate?.countDown()
        http.stop(0)
        pool.shutdownNow()
        safeDeleteTree(root)
    }

    private fun exec(stdin: ByteArray): String {
        val p = env(ProcessBuilder("bash", "-c", StdinScript.EXEC)).start()
        p.outputStream.use { it.write(stdin) }
        return p.inputStream.bufferedReader().readText().also { p.waitFor() }
    }

    private fun exec(c: VoiceCommand) = exec(StdinScript.stdin(c.script()))

    private fun <T : Any> ok(c: VoiceCommand, read: (JsonObject) -> T?): T {
        val reply = VoiceParse.reply(exec(c), read)
        return assertIs<VoiceReply.Ok<T>>(reply, "$c: $reply").value
    }

    private fun op() = UUID.randomUUID().toString()
    private fun submit(text: String, id: String = op(), at: Long = System.currentTimeMillis()) = ok(VoiceCommand.submit(id, text, at), VoiceParse::dictation).also { assertEquals(id, it.id) }
    private fun act(action: String, id: String? = null, change: VoiceChange? = null, op: String = op()) = ok(VoiceCommand.act(op, action, id, change), VoiceParse::changed)
    private fun refused(action: String, id: String? = null, change: VoiceChange? = null) =
        assertIs<VoiceReply.Refused>(VoiceParse.reply(exec(VoiceCommand.act(op(), action, id, change)), VoiceParse::changed)).also {
            assertTrue(it.message.isNotBlank() && it.message != "Server to odmítl.", "the reason is said in words")
        }.error
    private fun state() = ok(VoiceCommand.state(), VoiceParse::overview)

    private val today = LocalDate.now(PRAGUE)
    private fun prague(day: LocalDate, hour: Int = 0) = day.atTime(hour, 0).atZone(PRAGUE).toInstant().toEpochMilli()

    /** One item of the dictation "x"; the model says [item]. */
    private fun one(item: String, text: String = "věta ${op()}") = model.put(text, "[$item]").let { submit(text).items.single() }

    // ── submit ─────────────────────────────────────────────────────────────────────────────────────────────────

    @Test fun everyKindOfItemComesOverAsItWasSorted() {
        val day = today.plusDays(2)
        val text = "Zítra… řekni eshopu ať počká, otevři úkoly; 'uvozovky' \$HOME `id`"
        model[text] = """[
            {"kind":"todo","text":"koupit „mléko“ \\ a 'chleba' ${'$'}(id)","when":"$day"},
            {"kind":"reminder","text":"zubař","when":"${day}T10:00"},
            {"kind":"note","text":"nápad"},
            {"kind":"prompt","text":"počkej","session":"eshop"},
            {"kind":"prompt","text":"pokračuj","session":null},
            {"kind":"reminder","text":"včera","when":"${today.minusDays(1)}T10:00"},
            {"kind":"app","text":"otevřít úkoly","screen":"tasks"},
            {"kind":"question","text":"co čeká?"},
            {"kind":"unsorted","text":"hm"}]"""
        val before = System.currentTimeMillis()
        val id = op()
        val d = submit(text, id)
        assertEquals(VoiceSort.SORTED, d.state)
        assertEquals(text, d.text)
        assertEquals(text, asked.single(), "the model gets the words as they were said")
        assertEquals((1..9).map { "$id-$it" }, d.items.map { it.id })
        assertEquals(
            listOf(VoiceKind.TODO, VoiceKind.REMINDER, VoiceKind.NOTE, VoiceKind.PROMPT, VoiceKind.PROMPT, VoiceKind.REMINDER, VoiceKind.OPEN, VoiceKind.JARVIS, VoiceKind.UNSORTED),
            d.items.map { it.kind },
        )
        val (todo, reminder, note, prompt) = d.items
        assertEquals("koupit „mléko“ \\ a 'chleba' \$(id)", todo.text)
        assertEquals(prague(day) to true, todo.whenMs to todo.allDay)
        assertEquals(prague(day, 10) to false, reminder.whenMs to reminder.allDay)
        for (i in listOf(todo, reminder, note)) {
            assertEquals(VoiceItemState.SAVED to null, i.state to i.needs)
            assertTrue(i.undoUntilMs!! - before in 9_000..40_000, "there is time to take it back")
        }
        assertEquals(VoiceSession(ESHOP, "eshop"), VoiceSession(prompt.session!!, prompt.sessionLabel!!))
        assertTrue(prompt.sendable && d.items[7].sendable)
        assertEquals(VoiceNeeds.SESSION, d.items[4].needs)
        assertEquals(VoiceNeeds.WHEN, d.items[5].needs)
        assertEquals("tasks", d.items[6].screen)
        assertEquals(List(6) { VoiceItemState.WAITING }, d.items.drop(3).map { it.state })

        // R4: the same id again, as after a lost answer
        assertEquals(d, submit(text, id))
        assertEquals(1, asked.size)
        val s = state()
        assertTrue(s.enabled)
        assertTrue(s.nowMs!! >= before)
        assertEquals(listOf(todo.text), s.todos.map { it.text })
        assertEquals(prague(day) to true, s.todos.single().dueMs to s.todos.single().allDay)
        assertEquals("zubař" to prague(day, 10), s.reminders.single().let { it.text to it.whenMs })
        assertEquals("nápad" to VoiceNoteState.PENDING, s.notes.single().let { it.text to it.state })
        assertEquals(listOf(d), s.inbox)
    }

    @Test fun warmingAnswersAtOnceAndADateOfTodayIsTaken() {
        val reply = VoiceParse.reply(exec(VoiceCommand.warm())) { it["warming"]?.jsonPrimitive?.content }
        assertEquals("true", assertIs<VoiceReply.Ok<String>>(reply).value)
        act("add", change = VoiceChange(VoiceKind.TODO, "dnes", prague(today), true))
        assertEquals(prague(today) to true, state().todos.single().let { it.dueMs to it.allDay })
    }

    @Test fun aSessionThatFitsTwoAsksWhich() {
        val text = "Řekni webu, ať běží"
        // the model names one that was not said
        model[text] = """[{"kind":"prompt","text":"běž","session":"web-admin"}]"""
        val i = submit(text).items.single()
        assertEquals(null to VoiceNeeds.SESSION, i.session to i.needs)
        assertTrue(VoiceSession(WEB2, "web-admin") in i.candidates && VoiceSession(WEB, "web") in i.candidates, "${i.candidates}")
        val picked = act("change", i.id, VoiceChange(session = WEB)).item!!
        assertEquals(WEB to "web", picked.session to picked.sessionLabel)
        assertTrue(picked.sendable)
        assertEquals("no-session", refused("change", i.id, VoiceChange(session = "claude-server-neni")))
    }

    @Test fun aDictationTheModelDidNotSortIsKeptAndSortedLater() {
        val text = "koupit mléko"
        val d = submit(text)
        assertEquals(VoiceSort.UNSORTED, d.state)
        assertEquals(listOf(VoiceKind.UNSORTED to VoiceItemState.WAITING), d.items.map { it.kind to it.state })
        assertEquals(listOf(d.id), state().inbox.map { it.id })
        model[text] = """[{"kind":"todo","text":"koupit mléko"}]"""
        val op = op()
        repeat(2) {
            val again = act("retry", d.id, op = op).dictation!!
            assertEquals(d.id to VoiceSort.SORTED, again.id to again.state)
            assertEquals(VoiceKind.TODO to VoiceItemState.SAVED, again.items.single().let { it.kind to it.state })
        }
        assertEquals(1, state().todos.size)
        assertEquals("gone", refused("retry", d.id))
        assertTrue(state().inbox.isEmpty())
    }

    @Test fun anAnswerForADialogIsBlockedAndOffIsOff() {
        val blocked = submit("jo, povol to")
        assertEquals(VoiceSort.BLOCKED to emptyList(), blocked.state to blocked.items)
        assertEquals("blocked", refused("retry", blocked.id))
        val jarvis = one("""{"kind":"question","text":"co dál?"}""")
        assertEquals("blocked", refused("change", jarvis.id, VoiceChange(text = "ano")))
        assertTrue(asked.none { "povol" in it }, "the model never saw it")
        val off = File(home, ".claude-remote/voice.off").apply { writeText("") }
        assertEquals(VoiceSort.OFF, submit("koupit mléko").state)
        assertEquals("off", refused("retry", jarvis.id))
        assertEquals(false, state().enabled)
        assertTrue(off.delete())
        assertTrue(state().enabled)
        assertEquals(listOf(jarvis), state().inbox.flatMap { it.items }, "what came while it was off is not on the server")
    }

    @Test fun whileOneSortsItTheSameDictationIsBusyAndNotSortedTwice() {
        config(15_000)
        val text = "koupit mléko"
        model[text] = """[{"kind":"todo","text":"koupit mléko"}]"""
        val gate = CountDownLatch(1).also { modelGate = it }
        val id = op()
        val first = arrayOfNulls<VoiceDictation>(1)
        val t = thread { first[0] = submit(text, id) }
        val end = System.nanoTime() + 20_000_000_000
        while (asked.isEmpty()) { check(System.nanoTime() < end) { "the model was not asked" }; Thread.sleep(20) }
        state().inbox.single().let { assertEquals(Triple(id, VoiceSort.BUSY, emptyList<VoiceItem>()), Triple(it.id, it.state, it.items)) }
        assertEquals(VoiceSort.BUSY to emptyList(), submit(text, id).let { it.state to it.items })
        gate.countDown()
        t.join(20_000)
        assertEquals(VoiceSort.SORTED, first[0]!!.state)
        assertEquals(first[0], submit(text, id))
        assertEquals(1, asked.size)
        assertEquals(1, state().todos.size)
    }

    @Test fun whatTheServerRefusesOrBreaksOnIsNotTakenForAnAnswer() {
        fun reply(c: VoiceCommand) = assertIs<VoiceReply.Refused>(VoiceParse.reply(exec(c), VoiceParse::dictation)).error
        assertEquals("bad-request", reply(VoiceCommand.submit("neni-uuid", "x", 1)))
        assertEquals("too-long", reply(VoiceCommand.submit(op(), "a ".repeat(10_001), 1)))
        // cut on the way: nothing of it ran
        val cut = StdinScript.stdin(VoiceCommand.submit(op(), "koupit mléko", 1).script()).let { it.copyOf(it.size - 30) }
        assertEquals(VoiceReply.NoAnswer, VoiceParse.reply(exec(cut), VoiceParse::dictation))
        assertTrue(state().inbox.isEmpty())
        // a disk that fails: exit 1, still an answer, and never one that names the dictation
        File(voiceDir, "inbox.jsonl").mkdirs()
        assertEquals("internal", reply(VoiceCommand.submit(op(), "koupit mléko", 1)))
    }

    // ── act ────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test fun anItemIsTakenBackChangedDiscardedAndSent() {
        val todo = one("""{"kind":"todo","text":"koupit"}""")
        val op = op()
        repeat(2) { assertEquals(VoiceItemState.UNDONE, act("undo", todo.id, op = op).item!!.state) }
        assertTrue(state().todos.isEmpty())

        // taken back, then wanted after all, as something else and with a time
        val at = prague(today.plusDays(1), 9)
        val reminder = act("change", todo.id, VoiceChange(VoiceKind.REMINDER, "koupit chleba", at, false)).item!!
        assertEquals(VoiceItemState.SAVED to at, reminder.state to reminder.whenMs)
        assertEquals("koupit chleba", state().reminders.single().text)
        val plain = act("change", todo.id, VoiceChange(VoiceKind.TODO, clearWhen = true, allDay = false)).item!!
        assertEquals(Triple(VoiceKind.TODO, null, VoiceItemState.SAVED), Triple(plain.kind, plain.whenMs, plain.state))
        state().let { s -> assertEquals(0 to listOf<Long?>(null), s.reminders.size to s.todos.map { it.dueMs }) }

        val late = one("""{"kind":"reminder","text":"volat","when":"${today.minusDays(1)}T10:00"}""")
        assertEquals("past", refused("change", late.id, VoiceChange(whenMs = System.currentTimeMillis() - 60_000, allDay = false)))
        assertEquals(VoiceItemState.SAVED to null, act("change", late.id, VoiceChange(whenMs = at, allDay = false)).item!!.let { it.state to it.needs })

        // a note becomes a message: it waits for its session, and for the tap
        val note = one("""{"kind":"note","text":"počkej s tím"}""")
        val message = act("change", note.id, VoiceChange(VoiceKind.PROMPT)).item!!
        assertEquals(VoiceItemState.WAITING to VoiceNeeds.SESSION, message.state to message.needs)
        assertTrue(state().notes.isEmpty())
        assertTrue(act("change", note.id, VoiceChange(session = ESHOP)).item!!.sendable)
        assertEquals(VoiceItemState.SENT, act("sent", note.id).item!!.state)
        assertEquals("gone", refused("change", note.id, VoiceChange(text = "jinak")))

        val jarvis = one("""{"kind":"question","text":"co čeká?"}""")
        assertEquals(VoiceItemState.DISCARDED, act("discard", jarvis.id).item!!.state)
        assertTrue(state().inbox.isEmpty())
        val open = one("""{"kind":"app","text":"velín","screen":"velin"}""")
        assertEquals(VoiceItemState.DONE, act("sent", open.id).item!!.state)
        assertEquals("not-found", refused("undo", "${op()}-1"))
    }

    @Test fun theTasksScreenAddsEditsTicksAndDeletes() {
        val day = prague(today.plusDays(3))
        val op = op()
        repeat(2) { assertEquals("koupit" to day, act("add", change = VoiceChange(VoiceKind.TODO, "koupit", day + 5_000, true), op = op).todo!!.let { it.text to it.dueMs }) }
        val todo = state().todos.single()
        assertTrue(todo.allDay && !todo.done)
        assertTrue(act("done", todo.id).todo!!.let { it.done && it.doneAtMs != null })
        assertTrue(state().todos.single().done)
        assertEquals(false, act("reopen", todo.id).todo!!.done)
        // VoiceAssistant.edit: a date taken away
        assertEquals("koupit dva" to null, act("edit", todo.id, VoiceChange(text = "koupit dva", allDay = false, clearWhen = true)).todo!!.let { it.text to it.dueMs })
        assertTrue(act("delete", todo.id).todo!!.deleted)
        assertTrue(state().todos.isEmpty())

        val at = prague(today.plusDays(1), 9)
        val reminder = act("add", change = VoiceChange(VoiceKind.REMINDER, "zubař", at, false)).reminder!!
        assertTrue(reminder.open)
        val edited = act("edit", reminder.id, VoiceChange(text = "zubař v 10", whenMs = at + 3_600_000, allDay = false)).reminder!!
        assertEquals(listOf(edited), state().reminders)
        assertEquals("zubař v 10" to at + 3_600_000, edited.text to edited.whenMs)
        assertEquals("needs-when", refused("add", change = VoiceChange(VoiceKind.REMINDER, "zubař")))
        assertEquals(false, act("delete", edited.id).reminder!!.open)
        assertTrue(state().reminders.isEmpty())

        act("add", change = VoiceChange(VoiceKind.NOTE, "nápad"))
        act("delete", state().notes.single().id)
        assertTrue(state().notes.isEmpty())
        assertEquals("not-found", refused("done", "t-neni"))
    }

    // ── The wiki ───────────────────────────────────────────────────────────────────────────────────────────────

    /** As if the time to take the notes back were over. */
    private fun flush() {
        val out = File(voiceDir, "outbox.jsonl")
        out.writeText(out.readText().replace(Regex("\"due\":\\d+"), "\"due\":1"))
        val p = env(ProcessBuilder(File(home, ".local/bin/cr-voice").path, "flush")).start()
        p.inputStream.bufferedReader().readText()
        assertEquals(0, p.waitFor())
    }

    @Test fun aNoteGoesToTheWikiAndIsShownWithItsAddress() {
        val note = one("""{"kind":"note","text":"nápad na *eshop*"}""")
        flush()
        val shown = state().notes.single()
        assertEquals(VoiceNoteState.WRITTEN, shown.state)
        val doc = wikiDocs.values.single()
        assertEquals("https://wiki.example.com/doc/${doc["id"]!!.jsonPrimitive.content}", shown.url)
        assertTrue("nápad na \\*eshop\\*" in doc["text"]!!.jsonPrimitive.content)
        assertEquals(setOf<String?>("Bearer tok-e2e"), wikiKeys.toSet())
        assertEquals("in-wiki", refused("undo", note.id))
        assertEquals("in-wiki", refused("delete", shown.id))

        http.removeContext("/api/")
        act("add", change = VoiceChange(VoiceKind.NOTE, "druhá"))
        flush()
        assertEquals(listOf(VoiceNoteState.FAILED to null, VoiceNoteState.WRITTEN to shown.url), state().notes.map { it.state to it.url })
    }

    // ── The app's controller over the real server ──────────────────────────────────────────────────────────────

    private val typed = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
    private val link = object : VoiceLink {
        /** So many next answers are lost, after the server did its work. */
        @Volatile var lose = 0
        @Volatile var loseState = false
        override suspend fun run(command: VoiceCommand, background: Boolean, mayConnect: Boolean): VoiceExec {
            val out = kotlinx.coroutines.withContext(Dispatchers.IO) { exec(command) }
            if (loseState && command.verb == "state") return VoiceExec.Ran(null)
            if (lose > 0) { lose--; return VoiceExec.Ran(null) }
            return VoiceExec.Ran(out)
        }
        override suspend fun toSession(tmuxName: String, text: String, once: ReplyGuard.Once): VoiceSendResult { typed += tmuxName to text; return VoiceSendResult.Sent }
        override suspend fun toJarvis(text: String, once: ReplyGuard.Once): VoiceSendResult { typed += "jarvis" to text; return VoiceSendResult.Sent }
    }

    private fun CoroutineScope.app(device: String) = VoiceAssistant(this, link, VoiceQueue(File(root, device)), microphone = Microphone())

    private suspend fun VoiceAssistant.card(text: String): VoiceDictation {
        submitText(text)
        return withTimeout(30_000) { (phase.first { it is VoicePhase.Card } as VoicePhase.Card).dictation }
    }

    @Test fun oneTapSendsOnceAndNoOtherDeviceSendsItAgain() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val phone = scope.app("phone")
            val desktop = scope.app("desktop")
            val text = "řekni eshopu ať počká a připiš si nápad"
            model[text] = """[{"kind":"prompt","text":"počkej","session":"eshop"},{"kind":"note","text":"nápad"}]"""
            val (message, note) = phone.card(text).items
            assertTrue(File(root, "phone").list().orEmpty().isEmpty(), "the server has it, the device may forget it")
            assertTrue(phone.refresh().await())
            assertTrue(phone.undoLeftMs(note) in 1..10_000)
            assertTrue(desktop.refresh().await())
            val there = desktop.overview.value!!.inbox.single().items.first { it.id == message.id }
            assertTrue(typed.isEmpty(), "nothing goes by itself")

            assertEquals(VoiceSendState.Sent, phone.send(message).await())
            assertEquals(VoiceSendState.Sent, phone.send(message).await())
            withTimeout(30_000) { while (state().inbox.isNotEmpty()) delay(50) }
            assertIs<VoiceSendState.Refused>(desktop.send(there).await())
            assertEquals(listOf(ESHOP to "počkej"), typed.toList())

            assertTrue(phone.undo(note).await())
            assertTrue(state().notes.isEmpty())
        } finally {
            cancelAndWait(scope)
        }
    }

    @Test fun aLostAnswerCostsNothingAndDoublesNothing() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val a = scope.app("phone")
            model["koupit mléko"] = """[{"kind":"todo","text":"koupit mléko"}]"""
            link.lose = 1
            a.submitText("koupit mléko")
            val waits = withTimeout(30_000) { a.phase.first { it is VoicePhase.Problem } } as VoicePhase.Problem
            assertTrue(waits.queued)
            assertEquals(1, File(root, "phone").list()!!.size)
            a.tryAgain(waits.id!!)
            withTimeout(30_000) { a.phase.first { it is VoicePhase.Card } }
            assertEquals(1, asked.size)

            link.lose = 1
            assertTrue(a.add(VoiceKind.TODO, "chleba").await(), "asked again with the same op")
            assertEquals(listOf("chleba", "koupit mléko"), state().todos.map { it.text }.sorted())
            val todo = a.overview.value!!.todos.first { it.text == "chleba" }
            assertTrue(a.edit(todo.id, "chleba a máslo", prague(today.plusDays(1)), true).await())
            assertTrue(a.done(todo).await() && a.reopen(todo).await())
            assertEquals("chleba a máslo" to false, a.overview.value!!.todos.first { it.id == todo.id }.let { it.text to it.done })
            // the list is right also when it cannot be read again
            link.loseState = true
            assertTrue(a.delete(todo.id).await())
            assertNull(a.overview.value!!.todos.firstOrNull { it.id == todo.id })
            link.loseState = false

            a.submitText("něco nejasného")
            val unsorted = withTimeout(30_000) { a.phase.first { it is VoicePhase.Card && it.dictation.state == VoiceSort.UNSORTED } } as VoicePhase.Card
            model["něco nejasného"] = """[{"kind":"question","text":"co je nového?"}]"""
            assertTrue(a.sortAgain(unsorted.dictation.id).await())
            assertEquals(VoiceKind.JARVIS, assertIs<VoicePhase.Card>(a.phase.value).dictation.items.single().kind)
            assertNotNull(a.overview.value).let { o -> assertEquals(1, o.inbox.size) }
        } finally {
            cancelAndWait(scope)
        }
    }

    private companion object {
        const val ESHOP = "claude-server-eshop"
        const val WEB = "claude-server-web"
        const val WEB2 = "claude-server-x--web-admin"
        val PRAGUE: ZoneId = ZoneId.of("Europe/Prague")
    }
}
