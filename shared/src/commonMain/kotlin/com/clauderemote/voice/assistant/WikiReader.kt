package com.clauderemote.voice.assistant

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.clauderemote.ui.WikiLinkTarget
import com.clauderemote.ui.WikiParts
import com.clauderemote.ui.splitWikiDocument
import com.clauderemote.ui.wikiTarget
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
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

/** A row of `wiki-find`. All of it is text from the wiki. */
data class WikiHit(val id: String, val title: String, val url: String?, val updatedMs: Long?, val heading: String?, val excerpt: String)

/** [words] = the model was busy or missing: found by words only. */
data class WikiFound(val docs: List<WikiHit>, val words: Boolean)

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

/** A document in the way back: its text (in memory only) and where it was read. */
class WikiEntry internal constructor(
    internal val id: String?, internal val url: String?,
    /** The heading to jump to once the text is there. */
    heading: String?,
) {
    var page by mutableStateOf<WikiPage>(WikiPage.Loading)
        internal set
    var jump by mutableStateOf(heading)
    val list = LazyListState()
}

/** The two verbs, as the assistant calls them. */
internal interface WikiCalls {
    suspend fun find(query: String): VoiceReply<WikiFound>
    suspend fun doc(id: String?, url: String?): VoiceReply<WikiDoc>
}

/** The wiki as it is read: the search, the documents on the way back and what was opened lately. Read only. */
class WikiReader internal constructor(
    private val scope: CoroutineScope,
    private val work: CoroutineDispatcher,
    private val calls: WikiCalls,
    private val store: WikiRecent,
) {
    var query by mutableStateOf("")
        private set
    /** What the last answered search found, and for what. */
    var found by mutableStateOf<WikiFound?>(null)
        private set
    var foundFor by mutableStateOf("")
        private set
    var searching by mutableStateOf(false)
        private set
    var problem by mutableStateOf<String?>(null)
        private set
    var recent by mutableStateOf(readRecent())
        private set
    private var stack by mutableStateOf(emptyList<WikiEntry>())
    /** The first document was opened from outside the wiki screen: Back from it leaves. */
    private var fromOutside = false
    private var asked = 0

    val current: WikiEntry? get() = stack.lastOrNull()

    /** The wiki screen is entered by its own icon. */
    fun start() {
        stack = emptyList()
        fromOutside = false
    }

    /** A document of an answer: [url] of the wiki, [heading] of the passage used. */
    fun openFromOutside(url: String, heading: String?) {
        fromOutside = true
        stack = emptyList()
        push(WikiEntry(null, url.substringBefore('#'), heading))
    }

    fun open(id: String, heading: String? = null) = push(WikiEntry(id, null, heading))

    /** A link of a document to another one. */
    internal fun follow(link: WikiLinkTarget.Doc) = push(WikiEntry(null, link.url, link.anchor))

    /** false = there is nothing to go back to inside the wiki. */
    fun back(): Boolean {
        if (stack.isEmpty()) return false
        stack = stack.dropLast(1)
        return stack.isNotEmpty() || !fromOutside
    }

    fun retry(entry: WikiEntry) {
        entry.page = WikiPage.Loading
        load(entry)
    }

    private fun push(entry: WikiEntry) {
        stack = (stack + entry).takeLast(MAX_BACK)
        load(entry)
    }

    private fun load(entry: WikiEntry) {
        scope.launch {
            entry.page = when (val reply = calls.doc(entry.id, entry.url)) {
                is VoiceReply.Ok -> {
                    val doc = reply.value
                    val parts = withContext(work) { splitWikiDocument(doc.text) }
                    remember(WikiRef(doc.id, doc.title))
                    WikiPage.Loaded(doc, parts)
                }
                is VoiceReply.Refused ->
                    if (reply.error == GONE) {
                        entry.id?.let(::forget)
                        WikiPage.Gone(reply.message)
                    } else WikiPage.Failed(reply.message)
                else -> WikiPage.Failed(why(reply))
            }
        }
    }

    /** Typed into the search field: asked once the typing rests. */
    fun type(text: String) {
        if (text == query) return
        query = text
        search(if (text.isBlank()) 0 else TYPING_MS)
    }

    /** The screen is looked at, or "try again". */
    fun refresh() = search(0)

    private fun search(afterMs: Long) {
        val mine = ++asked
        searching = true
        scope.launch {
            delay(afterMs)
            if (mine != asked) return@launch
            val q = query.trim()
            val reply = calls.find(q)
            // a newer question is on its way: this answer is nobody's any more
            if (mine != asked) return@launch
            searching = false
            if (reply is VoiceReply.Ok) {
                found = reply.value
                foundFor = q
                problem = null
            } else {
                if (foundFor != q) found = null
                problem = if (reply is VoiceReply.Refused) reply.message else why(reply)
            }
        }
    }

    private fun why(reply: VoiceReply<*>) = when (reply) {
        VoiceReply.Missing -> "Server tuhle funkci zatím neumí."
        VoiceReply.NoServer -> "Žádný server s asistentem není nastavený."
        else -> "Bez spojení se serverem."
    }

    private fun remember(ref: WikiRef) = keep(listOf(ref) + recent.filter { it.id != ref.id })

    private fun forget(id: String) = keep(recent.filter { it.id != id })

    private fun keep(list: List<WikiRef>) {
        recent = list.take(MAX_RECENT)
        store.write(buildJsonArray { recent.forEach { add(buildJsonObject { put("id", it.id); put("title", it.title) }) } }.toString())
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
