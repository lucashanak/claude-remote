package com.clauderemote.voice.assistant

import com.clauderemote.storage.SECRET
import com.clauderemote.util.FileLogger
import com.clauderemote.util.sweepTempFiles
import com.clauderemote.util.writeAtomically
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException

/** A dictation the server has not confirmed yet. */
@Serializable
data class PendingDictation(val id: String, val text: String, val atMs: Long)

/** An item on its way to a session: written before the keys go, so that a killed app never sends it twice. */
@Serializable
internal data class VoiceDelivery(
    val item: String,
    /** The id of the `sent` the server is told; always the same one. */
    val op: String,
    val atMs: Long,
    /** False = nobody knows whether it went. */
    val sent: Boolean = false,
    /** It stands in the input of the session, without the Enter. */
    val typed: Boolean = false,
    /** The server knows. */
    val told: Boolean = false,
)

/**
 * What must outlive the app, one file per thing in [dir]: a damaged file costs nothing else and stays where it is. The
 * directory is this device's own (Android: under `noBackupFilesDir`). Nothing of the content is logged. Blocking.
 */
class VoiceQueue(private val dir: File) {
    private val json = Json { ignoreUnknownKeys = true }

    /** @throws IOException when it is not on the disk. */
    @Throws(IOException::class)
    fun put(dictation: PendingDictation) = write(DICTATION, dictation.id, PendingDictation.serializer(), dictation)

    /** The oldest first. */
    fun dictations(): List<PendingDictation> = read(DICTATION, PendingDictation.serializer()).sortedBy { it.atMs }

    fun remove(dictationId: String) { file(DICTATION, dictationId)?.delete() }

    @Throws(IOException::class)
    internal fun put(delivery: VoiceDelivery) = write(DELIVERY, delivery.item, VoiceDelivery.serializer(), delivery)

    internal fun deliveries(): List<VoiceDelivery> = read(DELIVERY, VoiceDelivery.serializer())

    internal fun removeDelivery(item: String) { file(DELIVERY, item)?.delete() }

    /** The text of the panel's field; none when there is a login code or a key in it. @throws IOException when not on the disk. */
    @Throws(IOException::class)
    fun putDraft(text: String) {
        val file = File(dir, DRAFT)
        if (text.isBlank() || text.length > MAX_DRAFT || SECRET.containsMatchIn(text)) {
            if (file.exists() && !file.delete()) throw IOException("draft not removed")
        } else writeAtomically(file, text.encodeToByteArray())
    }

    fun draft(): String {
        val file = File(dir, DRAFT)
        sweepTempFiles(file)
        return try {
            if (file.isFile) file.readText() else ""
        } catch (e: IOException) {
            FileLogger.log("VoiceQueue", "draft not readable (${e::class.simpleName})")
            ""
        }
    }

    private fun file(prefix: String, id: String): File? = if (ID.matches(id)) File(dir, "$prefix$id$SUFFIX") else null

    private fun <T> write(prefix: String, id: String, type: KSerializer<T>, value: T) {
        val file = file(prefix, id) ?: throw IOException("not an id")
        writeAtomically(file, json.encodeToString(type, value).encodeToByteArray())
    }

    private fun <T : Any> read(prefix: String, type: KSerializer<T>): List<T> =
        dir.listFiles { f -> f.name.startsWith(prefix) && f.name.endsWith(SUFFIX) }.orEmpty().mapNotNull { f ->
            sweepTempFiles(f)
            try {
                json.decodeFromString(type, f.readText())
            } catch (e: Exception) {
                // an exception's message quotes the file
                if (e !is IOException && e !is IllegalArgumentException) throw e
                FileLogger.log("VoiceQueue", "a file of ${f.length()} bytes not readable (${e::class.simpleName})")
                null
            }
        }

    private companion object {
        const val DICTATION = "dictation-"
        const val DELIVERY = "delivery-"
        const val SUFFIX = ".json"
        const val DRAFT = "draft.txt"
        const val MAX_DRAFT = 200_000
        val ID = Regex("[A-Za-z0-9-]{1,80}")
    }
}
