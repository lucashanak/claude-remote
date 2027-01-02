package com.clauderemote.voice.assistant

import com.clauderemote.session.service.ReplyGuard
import com.clauderemote.session.service.StdinScript
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * `cr-voice` and the sessions in memory, for tests and for drawing the screens without a server. [sort] is the model. An op
 * answered once gives the same answer again and does nothing twice, as the server's.
 */
class FakeVoiceLink(private val now: () -> Long = { 1_800_000_000_000 }) : VoiceLink {
    var sort: (id: String, text: String) -> List<VoiceItem> = { id, text -> listOf(VoiceItem("$id-1", VoiceKind.NOTE, text, state = VoiceItemState.SAVED, undoUntilMs = now() + 10_000)) }
    var sortState = VoiceSort.SORTED
    var enabled = true
    /** False = a server without `cr-voice`. */
    var installed = true
    var server = true
    /** So many next calls do their work and lose the answer. */
    var loseAnswers = 0
    /** The error of every answer, null = none. */
    var refuse: String? = null
    /** What a send ends with; [typed] has it unless it was refused. */
    var sends: () -> VoiceSendResult = { VoiceSendResult.Sent }
    /** Runs while a text is being typed. */
    var whileSending: suspend () -> Unit = {}
    /** Runs while the server works, by verb. */
    var whileRunning: suspend (String) -> Unit = {}
    /** Runs when the work is done and the answer not yet given, by verb. */
    var beforeAnswer: suspend (String) -> Unit = {}

    /** The server can answer from the wiki (`state` says so). */
    var wiki = false
    /** null = an older server: it names no address. */
    var wikiUrl: String? = "https://wiki.example.com"
    /** What a search finds, and what `answer` then says. */
    var docs: List<FakeDoc> = emptyList()
    var answerState = "found"
    var answerText: String? = null
    var cites: List<Int> = emptyList()
    /** Every `ask` and `answer` that reached the server: verb and id. */
    val asked = ArrayList<Pair<String, String>>()
    /** The text of each question the server stored, by id: the same id is never a second run. */
    val questions = LinkedHashMap<String, String>()

    data class FakeDoc(val title: String, val url: String?, val excerpt: String = "", val updatedMs: Long? = null, val heading: String? = null)

    val dictations = LinkedHashMap<String, VoiceDictation>()
    val todos = ArrayList<VoiceTodo>()
    val reminders = ArrayList<VoiceReminder>()
    val notes = ArrayList<VoiceNote>()
    /** Session (or "jarvis") and the text typed into it. */
    val typed = ArrayList<Pair<String, String>>()
    /** Verb, or the action of an `act`, of every call that reached the server. */
    val calls = ArrayList<String>()
    private val answered = HashMap<String, JsonObject>()
    private var added = 0

    /** What the server keeps of the messages somebody has typed. */
    private val claimed = HashSet<String>()
    /** How often the model was warmed. */
    var warmed = 0

    /** The server has `wiki-find` and `wiki-doc` (`state.wiki.read`). */
    var wikiRead = false
    /** What `wiki-find` answers while there is no index; null = there is one. */
    var noIndex: String? = null
    class FakePage(val title: String, val text: String, val url: String, val cut: Boolean = false, val excerpt: String = "", val heading: String? = null)
    /** By id, in the order "changed last". */
    val pages = LinkedHashMap<String, FakePage>()
    var words = false
    /** The search by meaning does not get the model. */
    var busy = false
    val deep = ArrayList<String>()
    /** A search by meaning comes back by words, with no word of a busy model. */
    var meaningBroken = false
    /** What was searched for, and what was asked to be opened (id or url). */
    val searched = ArrayList<String>()
    val fetched = ArrayList<String>()
    /** Holds the answer to a search back. */
    var whileFinding: suspend (String) -> Unit = {}
    /** The calls nobody waited for, by verb. */
    val inBackground = ArrayList<String>()

    override suspend fun toSession(tmuxName: String, text: String, once: ReplyGuard.Once) = type(tmuxName, text, once)
    override suspend fun toJarvis(text: String, once: ReplyGuard.Once) = type("jarvis", text, once)

    private suspend fun type(where: String, text: String, once: ReplyGuard.Once): VoiceSendResult {
        whileSending()
        if (once.id in claimed && !once.again) return VoiceSendResult.Unknown
        val result = sends()
        if (result !is VoiceSendResult.Refused) { typed += where to text; claimed += once.id }
        return result
    }

    /** No connection to the server: a background call gets through only when it may make one. */
    var noTransport = false
    /** The calls that were allowed to open a connection, by verb. */
    val mayConnect = ArrayList<String>()

    override suspend fun run(command: VoiceCommand, background: Boolean, mayConnect: Boolean): VoiceExec {
        if (background) inBackground += command.verb
        if (mayConnect) this.mayConnect += command.verb
        if (noTransport && background && !mayConnect) return VoiceExec.Ran(null)
        if (!server) return VoiceExec.NoServer
        if (!installed) return VoiceExec.Ran(VoiceCommand.MISSING + "\n\n" + StdinScript.MARK + "0\n")
        whileRunning(command.verb)
        if (command.verb == "warm") { warmed++; return VoiceExec.Ran("""{"v":1,"ok":true,"warming":true}""" + "\n\n${StdinScript.MARK}0\n") }
        refuse?.let { calls += it; return VoiceExec.Ran("""{"ok":false,"error":"$it","message":"Nejde to."}""" + "\n\n${StdinScript.MARK}0\n") }
        val q = command.json
        val answer = when (command.verb) {
            "submit" -> { calls += "submit"; submit(q.str("id")!!, q.str("text")!!) }
            "state" -> { calls += "state"; state() }
            "ask" -> {
                val id = q.str("id")!!
                calls += "ask"; asked += "ask" to id; questions.getOrPut(id) { q.str("text")!! }
                ask(id, "found")
            }
            "answer" -> { val id = q.str("id")!!; calls += "answer"; asked += "answer" to id; ask(id, answerState) }
            "wiki-find" -> if (noIndex != null) {
                calls += "wiki-find"
                buildJsonObject { put("v", 1); put("ok", false); put("error", "no-wiki"); put("say", noIndex) }
            } else {
                val text = q.str("q")!!
                calls += "wiki-find"; searched += text
                val meaning = q["deep"] == JsonPrimitive(true)
                if (meaning) deep += text
                whileFinding(if (meaning) "deep:$text" else text)
                buildJsonObject {
                    put("v", 1); put("ok", true); put("words", words && (!meaning || busy || meaningBroken)); if (meaning && busy) put("busy", true)
                    put("docs", JsonArray(pages.entries.filter { text.isEmpty() || text.lowercase() in (it.value.title + " " + it.value.text).lowercase() }.map { (id, p) ->
                        buildJsonObject { put("id", id); put("title", p.title); put("url", p.url); put("updatedMs", now()); put("heading", p.heading); put("excerpt", p.excerpt) }
                    }))
                }
            }
            "wiki-file" -> {
                calls += "wiki-file"
                val id = q.str("id")!!
                buildJsonObject { put("v", 1); put("ok", true); put("path", "/srv/wiki-docs/$id.md"); put("title", pages[id]?.title ?: ""); put("url", pages[id]?.url ?: "") }
            }
            "wiki-doc" -> {
                calls += "wiki-doc"
                val wanted = q.str("id") ?: q.str("url")!!
                fetched += wanted
                val hit = pages.entries.firstOrNull { it.key == wanted || it.value.url == wanted }
                if (hit == null) buildJsonObject { put("v", 1); put("ok", false); put("error", "gone"); put("say", "Dokument už ve wiki není.") }
                else buildJsonObject {
                    put("v", 1); put("ok", true); put("id", hit.key); put("title", hit.value.title); put("url", hit.value.url)
                    put("updatedMs", now()); put("text", hit.value.text); put("cut", hit.value.cut)
                }
            }
            else -> answered.getOrPut(q.str("op")!!) { calls += q.str("do")!!; act(q) }
        }
        beforeAnswer(command.verb)
        if (loseAnswers > 0) { loseAnswers--; return VoiceExec.Ran(null) }
        return VoiceExec.Ran("$answer\n\n${StdinScript.MARK}0\n")
    }

    private fun ask(id: String, state: String) = ok("ask", buildJsonObject {
        put("id", id); put("text", questions[id]); put("state", state); put("indexed", now())
        put("docs", JsonArray(docs.map { d -> buildJsonObject { put("title", d.title); put("url", d.url); put("excerpt", d.excerpt); put("updated", d.updatedMs); d.heading?.let { put("heading", it) } } }))
        put("answer", answerText.takeIf { state == "answered" })
        put("cites", JsonArray(if (state == "answered") cites.map { JsonPrimitive(it) } else emptyList()))
    })

    private fun submit(id: String, text: String): JsonObject {
        if (!enabled) return dictation(VoiceDictation(id, text, VoiceSort.OFF, emptyList()))
        val d = dictations.getOrPut(id) {
            VoiceDictation(id, text, sortState, if (sortState == VoiceSort.SORTED) sort(id, text) else listOf(VoiceItem("$id-1", VoiceKind.UNSORTED, text)), now())
        }
        return dictation(d)
    }

    private fun act(q: JsonObject): JsonObject {
        val id = q.str("id")
        val item = dictations.values.firstNotNullOfOrNull { d -> d.items.firstOrNull { it.id == id } }
        val todo = todos.firstOrNull { it.id == id }
        fun put(i: VoiceItem): JsonObject {
            dictations.replaceAll { _, d -> d.copy(items = d.items.map { if (it.id == i.id) i else it }) }
            return ok("item", item(i))
        }
        fun put(t: VoiceTodo): JsonObject { todos.replaceAll { if (it.id == t.id) t else it }; return ok("todo", todo(t)) }
        return when (q.str("do")) {
            "add" -> {
                val new = "a${++added}"
                when (q.str("kind")) {
                    "todo" -> VoiceTodo(new, q.str("text")!!, q.long("when"), q["allDay"] == JsonPrimitive(true), false, now(), null).let { todos += it; ok("todo", todo(it)) }
                    "reminder" -> VoiceReminder(new, q.str("text")!!, q.long("when"), "open").let { reminders += it; ok("reminder", reminder(it)) }
                    else -> VoiceNote(new, q.str("text")!!, now(), VoiceNoteState.PENDING, null).let { notes += it; ok("item", item(VoiceItem(new, VoiceKind.NOTE, it.text, state = VoiceItemState.SAVED))) }
                }
            }
            "undo" -> item?.let { put(it.copy(state = VoiceItemState.UNDONE)) }
            "discard" -> item?.let { put(it.copy(state = VoiceItemState.DISCARDED)) }
            "sent" -> item?.let { put(it.copy(state = VoiceItemState.SENT)) }
            "change" -> item?.let {
                val kind = q.str("kind")?.let(VoiceKind::of) ?: it.kind
                val changed = it.copy(
                    kind = kind, text = q.str("text") ?: it.text, session = q.str("session") ?: it.session,
                    whenMs = if ("when" in q) q.long("when") else it.whenMs, allDay = q["allDay"]?.let { a -> a == JsonPrimitive(true) } ?: it.allDay,
                )
                val needs = if (kind == VoiceKind.PROMPT && changed.session == null) VoiceNeeds.SESSION else if (kind == VoiceKind.REMINDER && changed.whenMs == null) VoiceNeeds.WHEN else null
                val saves = needs == null && kind in setOf(VoiceKind.NOTE, VoiceKind.TODO, VoiceKind.REMINDER)
                put(changed.copy(needs = needs, state = if (saves) VoiceItemState.SAVED else VoiceItemState.WAITING))
            }
            "retry" -> dictations[id]?.let { d ->
                d.copy(state = VoiceSort.SORTED, items = sort(d.id, d.text)).let { dictations[d.id] = it; dictation(it) }
            }
            "done" -> todo?.let { put(it.copy(done = true, doneAtMs = now())) }
            "reopen" -> todo?.let { put(it.copy(done = false, doneAtMs = null)) }
            "edit" -> todo?.let { put(it.copy(text = q.str("text")!!, dueMs = q.long("when"), allDay = q["allDay"] == JsonPrimitive(true))) }
            "delete" -> { todos.removeAll { it.id == id }; reminders.removeAll { it.id == id }; buildJsonObject { put("ok", true) } }
            else -> null
        } ?: buildJsonObject { put("ok", false); put("error", "gone"); put("message", "Tahle položka už není.") }
    }

    private fun state() = buildJsonObject {
        put("ok", true); put("enabled", enabled); put("now", now())
        if (wikiRead) { put("wikiRead", true); wikiUrl?.let { put("wikiUrl", it) } }
        put("wiki", if (wiki) buildJsonObject { put("docs", 752); put("indexed", now()); wikiUrl?.let { put("url", it) } } else JsonNull)
        put("todos", JsonArray(todos.map(::todo)))
        put("reminders", JsonArray(reminders.map(::reminder)))
        put("inbox", JsonArray(dictations.values.reversed().filter { d -> d.items.any { it.state == VoiceItemState.WAITING } }.map(::dictation)))
        put("notes", JsonArray(notes.map { n ->
            buildJsonObject { put("id", n.id); put("at", n.atMs); put("text", n.text); put("state", n.state.name.lowercase()); put("url", n.url) }
        }))
    }

    private fun ok(name: String, value: JsonElement) = buildJsonObject { put("ok", true); put(name, value) }

    private fun dictation(d: VoiceDictation) = buildJsonObject {
        put("v", 1); put("ok", true); put("id", d.id); put("at", d.atMs); put("state", d.state.wire); put("text", d.text)
        put("items", JsonArray(d.items.map(::item)))
    }

    private fun item(i: VoiceItem) = buildJsonObject {
        put("id", i.id); put("kind", i.kind.wire); put("text", i.text); put("session", i.session); put("sessionLabel", i.sessionLabel)
        put("candidates", JsonArray(i.candidates.map { buildJsonObject { put("name", it.name); put("label", it.label) } }))
        put("when", i.whenMs); put("allDay", i.allDay); put("needs", i.needs?.name?.lowercase()); put("state", i.state.wire)
        put("undoUntil", i.undoUntilMs); put("screen", i.screen)
    }

    private fun todo(t: VoiceTodo) = buildJsonObject {
        put("id", t.id); put("text", t.text); put("due", t.dueMs); put("allDay", t.allDay); put("state", if (t.done) "done" else "open")
        put("createdAt", t.createdAtMs); put("doneAt", t.doneAtMs)
    }

    private fun reminder(r: VoiceReminder) = buildJsonObject { put("id", r.id); put("text", r.text); put("when", r.whenMs); put("state", r.state) }

    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
    private fun JsonObject.long(k: String) = (this[k] as? JsonPrimitive)?.longOrNull
}

/** A microphone the test speaks for. */
class FakeVoiceCapture(override val finishMs: Long = 6_000, var reason: String? = null) : VoiceCapture {
    /** The microphone is open at once; else the test calls `onOpen` itself. */
    var opens = false
    var listener: VoiceCaptureListener? = null
    val calls = ArrayList<String>()
    override fun unavailable() = reason
    override fun start(listener: VoiceCaptureListener) { calls += "start"; this.listener = listener; if (opens) listener.onOpen() }
    override fun finish() { calls += "finish" }
    override fun cancel() { calls += "cancel" }
}
