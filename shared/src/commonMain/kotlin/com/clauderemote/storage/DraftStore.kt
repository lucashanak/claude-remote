package com.clauderemote.storage

import com.clauderemote.util.FileLogger
import com.clauderemote.util.sweepTempFiles
import com.clauderemote.util.writeAtomically
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.io.IOException

private val SECRET = Regex("(?<![A-Za-z0-9_-])[A-Za-z0-9_-]{20,}+#[A-Za-z0-9_-]{20}|sk-ant-")
private val URL = Regex("https?://[^\\s<>\"']++", RegexOption.IGNORE_CASE)
private val PARAM = Regex("[?&#]([^=&#?]*+)=([^&#]*+)")
private val SECRET_NAMES = listOf("code", "token", "state", "key")

/**
 * Where [text] holds Claude's login code (`code#state`), an API key or an OAuth callback, which are never written to the disk:
 * the piece itself, null = none. A link to a heading (`https://…/slug#h-heading`) is none, unless its query or fragment
 * carries a code, token, state or key. In linear time, also for a pasted log. Never log the result.
 */
internal fun secretIn(text: String): String? {
    // the links that may hold a `#`, by where they begin
    val links = java.util.TreeMap<Int, Int>()
    for (url in URL.findAll(text)) {
        val params = PARAM.findAll(url.value).map { it.groupValues[1].lowercase() to it.groupValues[2] }.toList()
        val code = params.firstOrNull { it.first == "code" }
        if (code != null && params.any { it.first == "state" }) return code.second
        if (params.none { p -> SECRET_NAMES.any { it in p.first } }) links[url.range.first] = url.range.last
    }
    return SECRET.findAll(text).firstOrNull { m ->
        m.value.startsWith("sk-ant-") || links.floorEntry(m.range.first)?.let { m.range.last <= it.value } != true
    }?.value
}

/** The file with the drafts is there and cannot be read. */
internal class DraftsUnreadable(cause: IOException) : IOException("drafts not readable: ${cause::class.simpleName}", cause)

/** What was written for the tab [tab] and not sent. */
@Serializable
data class SavedDraft(
    val tab: String,
    val server: String = "",
    /** The tab's Claude conversation, null while not known: the only other thing that says a new tab is the same session. */
    val conversation: String? = null,
    val text: String = "",
    /** Remote paths of the uploaded attachments. */
    val files: List<String> = emptyList(),
    /** When it was last written, or its tab last seen (a day's precision). */
    val at: Long = 0,
)

/**
 * The drafts on this device, in a file of their own: the settings are rewritten as a whole and Android backs them up.
 * The content is private, so nothing of it is logged. Two desktop processes over one home may lose each other's change when
 * they write in the same moment (the lock is the JVM's). What cannot be understood is copied to [aside] before it is replaced.
 */
class DraftStore(private val file: File, private val now: () -> Long = System::currentTimeMillis) {
    @Serializable
    private data class Content(val drafts: List<SavedDraft> = emptyList())

    private val json = Json { ignoreUnknownKeys = true }

    /** The last file that was damaged, whole or in some of its drafts; only one is kept, and for [ASIDE_MS]: it holds what was written. */
    private val aside = File(file.path + ".bad")

    private class Read(val drafts: List<SavedDraft>, val whole: Boolean)

    /** Without the drafts that cannot be read. */
    fun load(): List<SavedDraft> = synchronized(LOCK) {
        sweepTempFiles(file)
        if (aside.isFile && now() - aside.lastModified() > ASIDE_MS) aside.delete()
        try {
            read().drafts
        } catch (e: IOException) {
            FileLogger.log("DraftStore", "drafts not read (${e::class.simpleName}), starting without them")
            emptyList()
        }
    }

    /**
     * Tab id to its new draft, null = none any more. The drafts of other tabs stay as they are in the file now.
     * @throws DraftsUnreadable when the file cannot be read; it stays as it was.
     * @throws IOException when it cannot be replaced; it stays too.
     */
    fun apply(changes: Map<String, SavedDraft?>) = synchronized(LOCK) {
        val before = try { read() } catch (e: IOException) { throw DraftsUnreadable(e) }
        val after = before.drafts.filter { it.tab !in changes } + changes.values.filterNotNull()
        if (after == before.drafts) return@synchronized
        if (!before.whole) writeAtomically(aside, file.readBytes())
        writeAtomically(file, json.encodeToString(Content(after)).encodeToByteArray())
    }

    private fun read(): Read {
        if (!file.isFile) return Read(emptyList(), true)
        val text = file.readText()
        // an exception's message quotes the file, so only its class is logged
        val all = try {
            json.parseToJsonElement(text).jsonObject["drafts"]?.jsonArray.orEmpty()
        } catch (e: IllegalArgumentException) {
            FileLogger.log("DraftStore", "drafts not readable (${e::class.simpleName}, ${text.length} characters)")
            return Read(emptyList(), false)
        }
        val drafts = all.mapNotNull {
            try {
                json.decodeFromJsonElement<SavedDraft>(it)
            } catch (e: IllegalArgumentException) {
                FileLogger.log("DraftStore", "a draft not readable (${e::class.simpleName})")
                null
            }
        }
        return Read(drafts, drafts.size == all.size)
    }

    internal companion object {
        private val LOCK = Any()
        const val ASIDE_MS = 7 * 24 * 3_600_000L
    }
}
