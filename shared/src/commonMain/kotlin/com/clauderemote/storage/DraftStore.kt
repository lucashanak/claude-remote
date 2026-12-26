package com.clauderemote.storage

import com.clauderemote.util.FileLogger
import com.clauderemote.util.sweepTempFiles
import com.clauderemote.util.writeAtomically
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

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
 * they write in the same moment (the lock is the JVM's).
 */
class DraftStore(private val file: File) {
    @Serializable
    private data class Content(val drafts: List<SavedDraft> = emptyList())

    private val json = Json { ignoreUnknownKeys = true }

    /** A damaged file reads as no drafts. */
    fun load(): List<SavedDraft> = synchronized(LOCK) { sweepTempFiles(file); read() }

    /** Tab id to its new draft, null = none any more. The drafts of other tabs stay as they are in the file now. */
    fun apply(changes: Map<String, SavedDraft?>) = synchronized(LOCK) {
        val before = read()
        val after = before.filter { it.tab !in changes } + changes.values.filterNotNull()
        if (after != before) writeAtomically(file, json.encodeToString(Content(after)).encodeToByteArray())
    }

    private fun read(): List<SavedDraft> {
        if (!file.isFile) return emptyList()
        return try {
            json.decodeFromString<Content>(file.readText()).drafts
        } catch (e: Exception) {
            // the exception's message quotes the file
            FileLogger.log("DraftStore", "drafts not readable (${e::class.simpleName}, ${file.length()} bytes), starting without them")
            emptyList()
        }
    }

    private companion object { val LOCK = Any() }
}
