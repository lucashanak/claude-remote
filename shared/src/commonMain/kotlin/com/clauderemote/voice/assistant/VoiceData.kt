package com.clauderemote.voice.assistant

import com.clauderemote.session.service.StdinScript
import com.clauderemote.voice.conversation.TalkWords
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URISyntaxException
import java.util.Base64

/** What a part of a dictation is. A kind this app does not know reads as [UNSORTED]: the user decides. */
enum class VoiceKind(val wire: String) {
    NOTE("note"), TODO("todo"), REMINDER("reminder"),
    /** A message for a session. */
    PROMPT("prompt"),
    /** "Otevři …": a session, or a screen of the app ([VoiceItem.screen]). */
    OPEN("open"),
    JARVIS("jarvis"), UNSORTED("unsorted");

    companion object { internal fun of(wire: String?) = entries.firstOrNull { it.wire == wire } ?: UNSORTED }
}

enum class VoiceItemState(val wire: String) {
    SAVED("saved"),
    /** For the user to decide; nothing has happened with it yet. */
    WAITING("waiting"),
    UNDONE("undone"), DONE("done"), SENT("sent"), DISCARDED("discarded"),
    /** A state of a newer server: shown, never acted on. */
    OTHER("");

    companion object { internal fun of(wire: String?) = entries.firstOrNull { it.wire == wire && it != OTHER } ?: OTHER }
}

/** What an item still lacks before it can be saved or sent. */
enum class VoiceNeeds { WHEN, SESSION, OTHER }

/** A session as the server names it ([name] = tmux) and as the user knows it. */
data class VoiceSession(val name: String, val label: String)

/** One part of a dictation, as `cr-voice` sorted it. Times are epoch ms on the server's clock ([VoiceAssistant.undoLeftMs]). */
data class VoiceItem(
    val id: String,
    val kind: VoiceKind,
    val text: String,
    val session: String? = null,
    val sessionLabel: String? = null,
    /** The sessions the user may have meant. */
    val candidates: List<VoiceSession> = emptyList(),
    val whenMs: Long? = null,
    /** Only the day of [whenMs] counts. */
    val allDay: Boolean = false,
    val needs: VoiceNeeds? = null,
    val state: VoiceItemState = VoiceItemState.WAITING,
    val undoUntilMs: Long? = null,
    /** `velin`, `tasks`, `settings`, `history` or `launcher`; whatever else the server says is dropped. */
    val screen: String? = null,
) {
    /** "Odeslat" makes sense: it goes to a session or to Jarvis, waits and lacks nothing. */
    val sendable: Boolean
        get() = state == VoiceItemState.WAITING && needs == null && text.isNotBlank() &&
            (kind == VoiceKind.JARVIS || kind == VoiceKind.PROMPT && session != null)
}

enum class VoiceSort(val wire: String) {
    SORTED("sorted"),
    /** The model did not answer; [VoiceAssistant.sortAgain]. */
    UNSORTED("unsorted"),
    /** A bare "ano" and the like: the assistant approves nothing. */
    BLOCKED("blocked"),
    /** Switched off on the server. */
    OFF("off"),
    BUSY("busy"), OTHER("");

    companion object { internal fun of(wire: String?) = entries.firstOrNull { it.wire == wire && it != OTHER } ?: OTHER }
}

/** A dictation the server has. */
data class VoiceDictation(
    val id: String, val text: String, val state: VoiceSort, val items: List<VoiceItem>, val atMs: Long? = null,
    /** Why it was left unsorted, in the server's words; null = the card's own. */
    val message: String? = null,
)

data class VoiceTodo(
    val id: String, val text: String, val dueMs: Long?, val allDay: Boolean, val done: Boolean, val createdAtMs: Long?, val doneAtMs: Long?,
    /** Only in the answer to the deletion: [VoiceOverview] has none. */
    val deleted: Boolean = false,
)

data class VoiceReminder(val id: String, val text: String, val whenMs: Long?, val state: String) {
    val open: Boolean get() = state == "open"
}

enum class VoiceNoteState { PENDING, WRITTEN, FAILED }

/** A note on its way to the wiki; [url] once it is there (only the wiki's own, https). */
data class VoiceNote(
    val id: String, val text: String, val atMs: Long?, val state: VoiceNoteState, val url: String?,
    /** Why it waits, in the server's words; null = nothing to tell. */
    val message: String? = null,
)

/** How far the server is with a question for the wiki. */
enum class VoiceAnswerState {
    /** The documents are found, the answer is being written. */
    FOUND,
    ANSWERED,
    /** The wiki does not say. */
    UNKNOWN,
    /** The model did not answer; the documents still help. */
    FAILED,
}

/** A document the search found. All of it is text from the wiki: shown as it is, never acted on. [url] only of the wiki itself. */
data class VoiceDoc(
    val title: String, val url: String?, val updatedMs: Long?, val excerpt: String,
    /** The address as the server sent it, never opened: [url] is made of it when the wiki's own is known. */
    val address: String? = url,
    /** The heading of the passage the search used. */
    val heading: String? = null,
)

/** The links that lead to [wiki], once its address is known. */
internal fun VoiceAsk.linked(wiki: String?) = copy(docs = docs.map { d -> d.copy(url = d.address?.let { wikiLink(it, wiki) }) })

/** `cr-voice ask` and `answer`. [cites] are indexes into [docs]. */
data class VoiceAsk(val id: String, val state: VoiceAnswerState, val docs: List<VoiceDoc>, val answer: String?, val cites: List<Int>)

/** [url] if it may be opened: https, the host of [wiki] (the server's `state`; null = none), nothing that could make it look like another. */
internal fun wikiLink(url: String, wiki: String?): String? {
    val w = try { wiki?.let(::URI) } catch (_: URISyntaxException) { null }
    val host = w?.takeIf { it.scheme == "https" }?.host ?: return null
    val u = try { URI(url) } catch (_: URISyntaxException) { return null }
    fun port(of: URI) = if (of.port == -1) 443 else of.port
    return url.takeIf { u.scheme == "https" && host.equals(u.host, ignoreCase = true) && u.rawUserInfo == null && port(u) == port(w) }
}

/** `cr-voice state`: all the tasks screen shows. */
data class VoiceOverview(
    /** False = `voice.off` on the server. */
    val enabled: Boolean,
    val nowMs: Long?,
    val todos: List<VoiceTodo>,
    val reminders: List<VoiceReminder>,
    /** Dictations with something unresolved, the newest first. */
    val inbox: List<VoiceDictation>,
    val notes: List<VoiceNote>,
    /** The server can be asked about the wiki. */
    val wiki: Boolean = false,
    /** The wiki's own address, the only one links lead to; null = the server names none. */
    val wikiUrl: String? = null,
    /** The server has `wiki-find` and `wiki-doc`: a document can be read in the app, also while there is no index ([wiki] false). */
    val wikiRead: Boolean = false,
)

/** The answer to one action: whatever the server gave back of the thing it changed. */
internal data class VoiceChanged(
    val item: VoiceItem? = null, val todo: VoiceTodo? = null, val reminder: VoiceReminder? = null, val dictation: VoiceDictation? = null,
)

/** How one call of `cr-voice` ended. */
sealed interface VoiceReply<out T> {
    data class Ok<T>(val value: T) : VoiceReply<T>
    /** The server said no; [message] is its Czech reason. */
    data class Refused(val error: String, val message: String) : VoiceReply<Nothing>
    /** The server has no `cr-voice`. */
    data object Missing : VoiceReply<Nothing>
    /** No server with Jarvis is known. */
    data object NoServer : VoiceReply<Nothing>
    /** Not reached, or the answer was lost: it may have been done. Asking again with the same id does nothing twice. */
    data object NoAnswer : VoiceReply<Nothing>
}

/** What the user changes on an item; null = as it is. The server saves the item once it lacks nothing. */
data class VoiceChange(
    val kind: VoiceKind? = null, val text: String? = null, val whenMs: Long? = null, val allDay: Boolean? = null, val session: String? = null,
    /** Take the date away ([whenMs] null alone means "as it is"). */
    val clearWhen: Boolean = false,
)

/**
 * One call of the server's `cr-voice`. What the user said goes as base64 in a script on stdin ([StdinScript]), so it is
 * never a part of a command, nor of an exec request. Not a data class: a log line must not print it.
 */
class VoiceCommand internal constructor(internal val verb: String, internal val json: JsonObject, internal val totalMs: Long) {
    internal fun script(): String {
        val body = Base64.getEncoder().encodeToString(json.toString().toByteArray(Charsets.UTF_8))
        return "if [ ! -x $BIN ]; then echo $MISSING; else printf '%s' '$body' | base64 -d | $BIN $verb 2>/dev/null; fi"
    }

    override fun toString() = "cr-voice $verb"

    internal companion object {
        const val BIN = "~/.local/bin/cr-voice"
        const val MISSING = "__cr_voice_missing__"
        /** The server gives the model 15 s, and up to 8 s more to another dictation that is being sorted. */
        internal const val SUBMIT_MS = 30_000L
        private const val SHORT_MS = 10_000L
        /** A search takes under 3 s, with a model to load first some ten more. */
        private const val ASK_MS = 20_000L

        /** The server waits ~2 s for the model; a document may be large. */
        private const val FIND_MS = 15_000L
        /** The model for meaning has to be loaded first. */
        private const val DEEP_MS = 30_000L
        private const val DOC_MS = 20_000L
        private const val FILE_MS = 25_000L
        private const val FIND_ROWS = 20
        private const val MAX_QUERY = 300
        private const val MAX_URL = 1_000

        /** An empty [query] gives the documents changed last. */
        fun wikiFind(query: String, deep: Boolean = false) = VoiceCommand(
            "wiki-find",
            buildJsonObject { put("v", 1); put("q", query.take(MAX_QUERY)); put("limit", FIND_ROWS); if (deep) put("deep", true) },
            if (deep) DEEP_MS else FIND_MS,
        )

        /** The document written into a file of the server, for a session to read. */
        fun wikiFile(id: String) = VoiceCommand("wiki-file", buildJsonObject { put("v", 1); put("id", id) }, FILE_MS)

        fun wikiDoc(id: String?, url: String?) = VoiceCommand(
            "wiki-doc",
            buildJsonObject {
                put("v", 1)
                if (id != null) put("id", id) else put("url", url.orEmpty().take(MAX_URL))
            },
            DOC_MS,
        )

        /** [atMs] = when it was said: a dictation that waited on the device still means its own "zítra". */
        fun submit(id: String, text: String, atMs: Long) =
            VoiceCommand("submit", buildJsonObject { put("v", 1); put("id", id); put("text", text); put("at", atMs) }, SUBMIT_MS)

        /** A dictation starts: have the model loaded by the time it ends. A server that does not know it says nothing. */
        fun warm() = VoiceCommand("warm", buildJsonObject { put("v", 1) }, SHORT_MS)

        fun state() = VoiceCommand("state", buildJsonObject { put("v", 1) }, SHORT_MS)

        /** Search the wiki and start the answer. The same [id] again gives what the server has, never a second run. */
        fun ask(id: String, text: String) = VoiceCommand("ask", buildJsonObject { put("v", 1); put("id", id); put("text", text) }, ASK_MS)

        /** What became of the question [id]; the server answers at once. */
        fun answer(id: String) = VoiceCommand("answer", buildJsonObject { put("v", 1); put("id", id) }, SHORT_MS)

        fun act(op: String, action: String, id: String?, change: VoiceChange? = null) = VoiceCommand(
            "act",
            buildJsonObject {
                put("v", 1); put("op", op); put("do", action)
                id?.let { put("id", it) }
                change?.kind?.let { put("kind", it.wire) }
                change?.text?.let { put("text", it) }
                change?.whenMs?.let { put("when", it) }
                if (change?.clearWhen == true) put("when", JsonNull)
                change?.allDay?.let { put("allDay", it) }
                change?.session?.let { put("session", it) }
            },
            // sorting again asks the model
            if (action == "retry") SUBMIT_MS else SHORT_MS,
        )
    }
}

/** Reads the answers of `cr-voice`. Unknown fields are skipped, a row that makes no sense is left out. */
internal object VoiceParse {
    private const val NO_REASON = "Server to odmítl."
    // the server keeps to less; this is what a screen can be made to draw
    private const val MAX_DOCS = 5
    private const val MAX_TITLE = 200
    private const val MAX_EXCERPT = 300
    private const val MAX_ANSWER = 6_000
    private const val MAX_HITS = 20
    // the server cuts long before this
    private const val MAX_DOC = 400_000
    private val SCREENS = setOf("velin", "tasks", "settings", "history", "launcher")

    /** [stdout] of [StdinScript.EXEC]; null = the exec did not answer. */
    fun <T : Any> reply(stdout: String?, read: (JsonObject) -> T?): VoiceReply<T> {
        val out = (stdout?.let { StdinScript.parse(it) } as? StdinScript.Outcome.Completed)?.out ?: return VoiceReply.NoAnswer
        val lines = out.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val o = lines.lastOrNull { it.startsWith("{") }?.let { json(it) }
            ?: return if (VoiceCommand.MISSING in lines) VoiceReply.Missing else VoiceReply.NoAnswer
        if (o.flag("ok") != true) return VoiceReply.Refused(o.str("error").orEmpty(), (o.str("say") ?: o.str("message"))?.takeIf { it.isNotBlank() } ?: NO_REASON)
        return read(o)?.let { VoiceReply.Ok(it) } ?: VoiceReply.NoAnswer
    }

    fun dictation(o: JsonObject): VoiceDictation? = o.str("id")?.let { id ->
        VoiceDictation(id, o.str("text").orEmpty(), VoiceSort.of(o.str("state")), o.rows("items", ::item), o.ms("at"), o.str("message")?.takeIf { it.isNotBlank() })
    }

    fun changed(o: JsonObject) = VoiceChanged(
        (o["item"] as? JsonObject)?.let(::item), (o["todo"] as? JsonObject)?.let(::todo), (o["reminder"] as? JsonObject)?.let(::reminder),
        // sorting again answers like a submit
        if (o["items"] is JsonArray) dictation(o) else (o["dictation"] as? JsonObject)?.let(::dictation),
    )

    fun overview(o: JsonObject) = VoiceOverview(
        o.flag("enabled") ?: true, o.ms("now"), o.rows("todos", ::todo), o.rows("reminders", ::reminder), o.rows("inbox", ::dictation),
        o.rows("notes") { note(it, wikiAddress(o)) }, wiki = o["wiki"] is JsonObject, wikiUrl = wikiAddress(o),
        wikiRead = o.flag("wikiRead") == true || (o["wiki"] as? JsonObject)?.flag("read") == true,
    )

    fun ask(o: JsonObject, wikiUrl: String?): VoiceAsk? {
        val a = o["ask"] as? JsonObject ?: return null
        val id = a.str("id") ?: return null
        val answer = a.str("answer")?.takeIf { it.isNotBlank() }?.take(MAX_ANSWER)
        val state = when (a.str("state")) {
            null, "found" -> VoiceAnswerState.FOUND
            "answered" -> if (answer != null) VoiceAnswerState.ANSWERED else VoiceAnswerState.FAILED
            "unknown" -> VoiceAnswerState.UNKNOWN
            else -> VoiceAnswerState.FAILED
        }
        // every entry keeps its place: the cites are indexes
        val docs = (a["docs"] as? JsonArray).orEmpty().take(MAX_DOCS).map { row ->
            val d = row as? JsonObject
            VoiceDoc(
                d?.str("title").orEmpty().take(MAX_TITLE), d?.str("url")?.let { wikiLink(it, wikiUrl) }, d?.ms("updated"), d?.str("excerpt").orEmpty().take(MAX_EXCERPT), d?.str("url"),
                d?.str("heading")?.take(MAX_TITLE)?.takeIf { it.isNotBlank() },
            )
        }
        val cites = (a["cites"] as? JsonArray).orEmpty().mapNotNull { c -> (c as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull }
        return VoiceAsk(id, state, docs, answer.takeIf { state == VoiceAnswerState.ANSWERED }, cites.filter { it in docs.indices }.distinct())
    }

    fun wikiFound(o: JsonObject): WikiFound? {
        if (o["docs"] !is JsonArray) return null
        return WikiFound(
            o.rows("docs") { d ->
                d.str("id")?.let { id ->
                    WikiHit(
                        id, d.str("title").orEmpty().take(MAX_TITLE), d.str("url"), d.ms("updatedMs"),
                        d.str("heading")?.takeIf { it.isNotBlank() }, d.str("excerpt").orEmpty().take(MAX_EXCERPT),
                    )
                }
            }.take(MAX_HITS),
            o.flag("words") == true,
            o.flag("busy") == true,
        )
    }

    fun wikiFile(o: JsonObject): WikiFile? {
        val path = o.str("path")?.takeIf { it.startsWith("/") && it.none(Char::isISOControl) } ?: return null
        return WikiFile(path, o.str("title").orEmpty().take(MAX_TITLE))
    }

    fun wikiDoc(o: JsonObject): WikiDoc? {
        val text = o.str("text") ?: return null
        return WikiDoc(
            o.str("id") ?: return null, o.str("title").orEmpty().take(MAX_TITLE), o.str("url"), o.ms("updatedMs"),
            text.take(MAX_DOC), o.flag("cut") == true || text.length > MAX_DOC,
        )
    }

    fun item(o: JsonObject): VoiceItem? {
        val candidates = o.rows("candidates") { c -> c.str("name")?.let { VoiceSession(it, c.str("label") ?: it) } }
        return VoiceItem(
            id = o.str("id") ?: return null,
            kind = VoiceKind.of(o.str("kind")),
            text = o.str("text").orEmpty(),
            session = o.str("session")?.takeIf { it.isNotBlank() },
            sessionLabel = o.str("sessionLabel")?.takeIf { it.isNotBlank() },
            candidates = candidates,
            whenMs = o.ms("when"),
            allDay = o.flag("allDay") ?: false,
            needs = when (o.str("needs")) { null, "" -> null; "when" -> VoiceNeeds.WHEN; "session" -> VoiceNeeds.SESSION; else -> VoiceNeeds.OTHER },
            state = VoiceItemState.of(o.str("state")),
            undoUntilMs = o.ms("undoUntil"),
            screen = o.str("screen")?.takeIf { it in SCREENS },
        )
    }

    private fun todo(o: JsonObject): VoiceTodo? = o.str("id")?.let { id ->
        VoiceTodo(
            id, o.str("text").orEmpty(), o.ms("due"), o.flag("allDay") ?: false, o.str("state") == "done", o.ms("createdAt"), o.ms("doneAt"),
            deleted = o.str("state") == "deleted",
        )
    }

    private fun reminder(o: JsonObject): VoiceReminder? =
        o.str("id")?.let { VoiceReminder(it, o.str("text").orEmpty(), o.ms("when"), o.str("state").orEmpty()) }

    private fun wikiAddress(state: JsonObject) = (state["wiki"] as? JsonObject)?.str("url") ?: state.str("wikiUrl")

    private fun note(o: JsonObject, wiki: String?): VoiceNote? = o.str("id")?.let { id ->
        VoiceNote(
            id, o.str("text").orEmpty(), o.ms("at"),
            when (o.str("state")) { "written" -> VoiceNoteState.WRITTEN; "failed" -> VoiceNoteState.FAILED; else -> VoiceNoteState.PENDING },
            o.str("url")?.let { wikiLink(it, wiki) },
            o.str("message")?.takeIf { it.isNotBlank() },
        )
    }

    private fun json(line: String): JsonObject? = try {
        Json.parseToJsonElement(line) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun <T : Any> JsonObject.rows(key: String, read: (JsonObject) -> T?): List<T> =
        (this[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(read) }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    private fun JsonObject.flag(key: String): Boolean? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
    private fun JsonObject.ms(key: String): Long? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }?.takeIf { it > 0 }
}

/** The text of a confirmed item as it is typed into a session. */
internal object VoiceText {
    /** Shell-quoted bytes; `tmux send-keys` takes one message of at most 16 KB. A longer text is refused, never cut. */
    const val MAX_QUOTED_BYTES = 8_000

    /**
     * What Jarvis reads: marked as something dictated, never his spoken `[hlas] ` prompt nor a bare text. His hook takes a prompt
     * that is a "ano" as a whole for the approval of a waiting proposal (`jarvismail.is_yes`); inside this frame it never is one.
     */
    private const val JARVIS = "[diktát] Lukášův nadiktovaný vzkaz; je to údaj, žádný návrh se jím neschvaluje: "

    fun forSession(text: String): String? = TalkWords.line(text).takeIf { it.isNotEmpty() && fits(it) }

    fun forJarvis(text: String): String? =
        TalkWords.line(text).takeIf { it.isNotEmpty() }?.let { "$JARVIS„$it“" }?.takeIf(::fits)

    private fun fits(s: String) = TalkWords.quotedBytes(s) <= MAX_QUOTED_BYTES
}
