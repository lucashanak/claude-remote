package com.clauderemote.voice.assistant

import androidx.compose.foundation.lazy.LazyListState
import com.clauderemote.ui.WikiLinkTarget
import com.clauderemote.ui.WikiParts
import com.clauderemote.ui.splitWikiDocument
import com.clauderemote.ui.splitWikiSafely
import com.clauderemote.ui.wikiTarget
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger

/** A row of `wiki-find`. All of it is text from the wiki. */
data class WikiHit(val id: String, val title: String, val url: String?, val updatedMs: Long?, val heading: String?, val excerpt: String)

/** [words] = found by words only, not by meaning. [busy] = the search by meaning asked for did not get the model. */
data class WikiFound(val docs: List<WikiHit>, val words: Boolean, val busy: Boolean = false)

/** `wiki-doc`: the document's markdown. [cut] = the end is only in the browser. Not a data class: a log line must not print it. */
class WikiDoc(val id: String, val title: String, val url: String?, val updatedMs: Long?, val text: String, val cut: Boolean)

/** A document opened lately; the device keeps nothing more of it. */
data class WikiRef(val id: String, val title: String)

/** Where this device keeps [WikiRef]s. */
class WikiRecent(val read: () -> String = { "" }, val write: (String) -> Unit = {})

/** What one place of the reader shows. */
sealed interface WikiPage {
    data object Loading : WikiPage
    class Loaded(val doc: WikiDoc, val parts: WikiParts) : WikiPage
    data class Gone(val say: String) : WikiPage
    data class Failed(val say: String) : WikiPage
}

/** `wiki-file`: where the server has written the document. */
class WikiFile(val path: String, val title: String)

/** "Poslat do session" under way for the document [docId] of the server [server]; [file] waits for its session. */
data class WikiSending internal constructor(
    val docId: String,
    val server: String?,
    /** The session the reader stood beside when it was asked; the file goes there, whatever is looked at by then. */
    val beside: String? = null,
    val busy: Boolean = true,
    val problem: String? = null,
    val file: WikiFile? = null,
    /** The session whose message has it. */
    val into: String? = null,
)

/** A document in the way back: its text (in memory only) and where it was read. */
data class WikiEntry internal constructor(
    internal val key: Int,
    internal val id: String?, internal val url: String?,
    /** For "open in the browser" when the text did not come. */
    internal val link: String?,
    /** The heading to jump to once the text is there. */
    val jump: String?,
    val page: WikiPage = WikiPage.Loading,
    val list: LazyListState = LazyListState(),
)

/** All the wiki screen shows: one value for every change. */
data class WikiUi internal constructor(
    val query: String = "",
    /** What the last answered search found, and for what. */
    val found: WikiFound? = null,
    val foundFor: String = "",
    val searching: Boolean = false,
    /** The search by meaning is on its way; the words' results stay meanwhile. */
    val deepening: Boolean = false,
    /** Why the search by meaning did not replace them. */
    val deepSay: String? = null,
    val problem: String? = null,
    val recent: List<WikiRef> = emptyList(),
    internal val stack: List<WikiEntry> = emptyList(),
    val send: WikiSending? = null,
    /** The first document was opened from outside the wiki screen: Back from it leaves. */
    internal val fromOutside: Boolean = false,
) {
    val current: WikiEntry? get() = stack.lastOrNull()
}

/** The two verbs, as the assistant calls them. */
internal interface WikiCalls {
    suspend fun find(query: String, deep: Boolean): VoiceReply<WikiFound>
    suspend fun doc(id: String?, url: String?): VoiceReply<WikiDoc>
    suspend fun file(id: String): VoiceReply<WikiFile>
}

/** The wiki as it is read: the search, the documents on the way back and what was opened lately. Read only. */
class WikiReader internal constructor(
    private val scope: CoroutineScope,
    private val work: CoroutineDispatcher,
    private val calls: WikiCalls,
    private val store: WikiRecent,
) {
    private val _state = MutableStateFlow(WikiUi(recent = readRecent()))
    val state: StateFlow<WikiUi> = _state.asStateFlow()
    private val asked = AtomicInteger()
    private val keys = AtomicInteger()

    val current: WikiEntry? get() = _state.value.current

    /** The wiki screen is entered by its own icon. */
    fun start() = _state.update { it.copy(stack = emptyList(), fromOutside = false) }

    /** A document of an answer: [url] of the wiki, [heading] of the passage used. */
    fun openFromOutside(url: String, heading: String?) {
        _state.update { it.copy(stack = emptyList(), fromOutside = true) }
        push(null, url.substringBefore('#'), url, heading)
    }

    /** [url] = the address a search named, for the browser should the text not come. */
    fun open(id: String, heading: String? = null, url: String? = null) = push(id, null, url, heading)

    /** A link of a document to another one. */
    internal fun follow(link: WikiLinkTarget.Doc) = push(null, link.url, link.url, link.anchor)

    /** false = there is nothing to go back to inside the wiki. */
    fun back(): Boolean {
        val before = _state.getAndUpdate { it.copy(stack = it.stack.dropLast(1)) }
        return before.stack.size > 1 || before.stack.size == 1 && !before.fromOutside
    }

    /** Replaced by tests only. */
    internal var splitter: (String) -> WikiParts = ::splitWikiDocument

    fun send(docId: String, server: String?, beside: String? = null) {
        val mine = WikiSending(docId, server, beside)
        if (_state.value.send?.let { it.busy && it.docId == docId } == true) return
        _state.update { it.copy(send = mine) }
        scope.launch {
            val done = when (val reply = calls.file(docId)) {
                is VoiceReply.Ok -> mine.copy(busy = false, file = reply.value)
                is VoiceReply.Refused -> mine.copy(busy = false, problem = reply.message)
                else -> mine.copy(busy = false, problem = why(reply))
            }
            // given up in the meantime: nobody's any more
            _state.update { if (it.send === mine) it.copy(send = done) else it }
        }
    }

    /** The file of [sending] is in the message of session [into]; false = someone else has seen to it already. */
    fun delivered(sending: WikiSending, into: String?): Boolean {
        while (true) {
            val now = _state.value
            if (now.send !== sending) return false
            val next = if (into == null) sending.copy(beside = null) else sending.copy(into = into)
            if (_state.compareAndSet(now, now.copy(send = next))) return true
        }
    }

    /** Said and seen, or given up. */
    fun sendDone() = _state.update { it.copy(send = null) }

    fun retry(entry: WikiEntry) {
        change(entry.key) { it.copy(page = WikiPage.Loading) }
        load(entry)
    }

    /** The jump to the heading was made, or there is no such heading. */
    internal fun jumped(key: Int) = change(key) { it.copy(jump = null) }

    private fun change(key: Int, to: (WikiEntry) -> WikiEntry) =
        _state.update { ui -> ui.copy(stack = ui.stack.map { if (it.key == key) to(it) else it }) }

    private fun push(id: String?, url: String?, link: String?, heading: String?) {
        // a second tap before the first one's text is there
        val top = current
        if (top != null && top.page == WikiPage.Loading && top.id == id && top.url == url && top.jump == heading) return
        val entry = WikiEntry(keys.incrementAndGet(), id, url, link, heading)
        _state.update { it.copy(stack = (it.stack + entry).takeLast(MAX_BACK)) }
        load(entry)
    }

    private fun load(entry: WikiEntry) {
        scope.launch {
            val page = when (val reply = calls.doc(entry.id, entry.url)) {
                is VoiceReply.Ok -> {
                    val doc = reply.value
                    val parts = withContext(work) { splitWikiSafely(doc.text, splitter) }
                    keep { listOf(WikiRef(doc.id, doc.title)) + it.filter { r -> r.id != doc.id } }
                    WikiPage.Loaded(doc, parts)
                }
                is VoiceReply.Refused ->
                    if (reply.error == GONE) {
                        entry.id?.let { id -> keep { it.filter { r -> r.id != id } } }
                        WikiPage.Gone(reply.message)
                    } else WikiPage.Failed(reply.message)
                else -> WikiPage.Failed(why(reply))
            }
            change(entry.key) { it.copy(page = page) }
        }
    }

    /** Typed into the search field: asked once the typing rests. */
    fun type(text: String) {
        if (text == _state.value.query) return
        search(if (text.isBlank()) 0 else TYPING_MS, text)
    }

    /** The screen is looked at, or "try again". */
    fun refresh() = search(0, _state.value.query)

    private fun search(afterMs: Long, text: String) {
        // before the state changes: an older answer being written then starts over and sees it is old
        val mine = asked.incrementAndGet()
        _state.update { it.copy(query = text, searching = true, deepening = false, deepSay = null) }
        scope.launch {
            delay(afterMs)
            if (mine != asked.get()) return@launch
            val q = text.trim()
            val reply = calls.find(q, deep = false)
            _state.update { ui ->
                // a newer question is on its way: this answer is nobody's any more
                if (mine != asked.get()) ui
                else if (reply is VoiceReply.Ok) ui.copy(searching = false, found = reply.value, foundFor = q, problem = null)
                else ui.copy(
                    searching = false, found = ui.found.takeIf { ui.foundFor == q },
                    problem = if (reply is VoiceReply.Refused) reply.message else why(reply),
                )
            }
        }
    }

    /** "Search by meaning too": only ever from a tap. */
    fun deeper() {
        val now = _state.value
        val q = now.foundFor
        if (q.isEmpty() || now.searching || now.deepening || q != now.query.trim()) return
        val mine = asked.incrementAndGet()
        _state.update { it.copy(deepening = true, deepSay = null) }
        scope.launch {
            val reply = calls.find(q, deep = true)
            _state.update { ui ->
                if (mine != asked.get()) ui
                else if (reply !is VoiceReply.Ok) ui.copy(deepening = false, deepSay = if (reply is VoiceReply.Refused) reply.message else why(reply))
                else if (reply.value.busy) ui.copy(deepening = false, deepSay = "Model je zaneprázdněný, zkus to za chvíli.")
                else if (reply.value.words) ui.copy(deepening = false, deepSay = "Hledání podle významu teď nejde.")
                else ui.copy(deepening = false, found = reply.value, problem = null)
            }
        }
    }

    private fun why(reply: VoiceReply<*>) = when (reply) {
        VoiceReply.Missing -> "Server tuhle funkci zatím neumí."
        VoiceReply.NoServer -> "Žádný server s asistentem není nastavený."
        else -> "Bez spojení se serverem."
    }

    /** Changed and written as one step: two documents arriving at once must not lose each other. */
    @Synchronized
    private fun keep(to: (List<WikiRef>) -> List<WikiRef>) {
        val list = to(_state.value.recent).take(MAX_RECENT)
        _state.update { it.copy(recent = list) }
        store.write(buildJsonArray { list.forEach { add(buildJsonObject { put("id", it.id); put("title", it.title) }) } }.toString())
    }

    private fun readRecent(): List<WikiRef> {
        val rows = try { Json.parseToJsonElement(store.read()) as? JsonArray } catch (_: IllegalArgumentException) { null }
        return rows.orEmpty().mapNotNull { row ->
            fun str(key: String) = ((row as? JsonObject)?.get(key) as? JsonPrimitive)?.contentOrNull
            WikiRef(str("id") ?: return@mapNotNull null, str("title").orEmpty())
        }.take(MAX_RECENT)
    }

    internal companion object {
        const val TYPING_MS = 400L
        const val MAX_RECENT = 10
        private const val MAX_BACK = 30
        private const val GONE = "gone"
    }
}
