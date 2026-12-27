package com.clauderemote.session

import com.clauderemote.model.ClaudeSession
import com.clauderemote.util.FileLogger
import com.clauderemote.util.writeAtomically
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.io.InputStream

/** What the attach menu of the phone offers. */
enum class AttachKind { PHOTO, GALLERY, FILE }

/** A file waiting in the directory of its request as [file]; it is uploaded as [name]. */
@Serializable
data class LocalFile(val file: String, val name: String)

/** An attachment asked from another app (camera, picker) for the tab [tab]. */
@Serializable
data class AttachRequest(
    val id: String,
    val kind: AttachKind,
    val tab: String,
    val server: String,
    val conversation: String? = null,
    val at: Long = 0,
    /** The other app answered; an answer counts once. */
    val taken: Boolean = false,
    val files: List<LocalFile> = emptyList(),
)

/** A picked document: its name and how to read it. */
class Pick(val name: String, val open: () -> InputStream?)

/** What was copied from a pick, and the names (with the reason) of what was not. */
class Picked(val files: List<LocalFile>, val refused: List<String>)

/**
 * The requests under way, each in a directory of its own below [root], for the phone may end the app while the camera is
 * open. One instance per process: [mine] tells what this process works on or waits for from what an ended one left. A full
 * phone fails only [open]. UI thread only, except [fetch].
 */
class AttachRequests(private val root: File, private val now: () -> Long = System::currentTimeMillis) {
    private val json = Json { ignoreUnknownKeys = true }
    /** As they are now: on a full phone the file is behind. */
    private val mine = HashMap<String, AttachRequest>()
    private val ended = HashSet<String>()

    /** A request could not be written; the work goes on from the memory. */
    var onFull: () -> Unit = {}

    fun dir(id: String): File = File(root, id)

    /** @throws IOException when it cannot be written; nothing stays of it then. */
    fun open(kind: AttachKind, tab: ClaudeSession): AttachRequest {
        val photo = LocalFile(PHOTO_FILE, "foto-${java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date(now()))}.jpg")
        val request = AttachRequest(
            java.util.UUID.randomUUID().toString(), kind, tab.id, tab.server.id, tab.claudeSessionId, now(),
            files = if (kind == AttachKind.PHOTO) listOf(photo) else emptyList(),
        )
        try {
            save(request)
        } catch (e: IOException) {
            done(request.id)
            throw e
        }
        mine[request.id] = request
        return request
    }

    /** The answer came: the request, or null when it is gone or was answered before. */
    fun take(id: String): AttachRequest? = current(id)?.takeIf { !it.taken }?.copy(taken = true)?.also(::keep)

    /** No answer came yet. */
    fun waits(id: String): Boolean = current(id)?.taken == false

    /** This process had it or the disk has it; else the phone deleted its cache. */
    fun known(id: String): Boolean = id in ended || current(id) != null

    /** This process works on it, and this is its state from now on. */
    fun keep(request: AttachRequest) {
        mine[request.id] = request
        try {
            save(request)
        } catch (e: IOException) {
            FileLogger.error("AttachRequests", "a request not written", e)
            onFull()
        }
    }

    /** This process works on [request], whose state stays as it is. */
    fun work(request: AttachRequest) { mine.getOrPut(request.id) { request } }

    /** The phone's copy of [file] is not needed any more; the request ends with its last one. */
    fun forget(id: String, file: LocalFile) {
        val request = current(id) ?: return
        val rest = request.copy(files = request.files - file)
        if (rest.files.isEmpty()) { done(id); return }
        keep(rest)
        File(dir(id), file.file).delete()
    }

    private fun save(request: AttachRequest) = writeAtomically(File(dir(request.id), REQUEST), json.encodeToString(request).encodeToByteArray())

    fun done(id: String) {
        mine -= id; ended += id
        val dir = dir(id)
        dir.listFiles()?.forEach { it.delete() }
        dir.delete()
    }

    /** Not answered yet; this process waits for them from now on. */
    fun expect(): List<AttachRequest> = all().filter { !it.taken }.onEach(::work)

    /** Nobody in this process waits for the answer any more. */
    fun release(ids: Collection<String>) { ids.forEach { if (current(it)?.taken != true) mine -= it } }

    /** What an ended process left; the old ones are deleted, and [lost] hears before of those with files that did not go. */
    fun left(lost: (List<LocalFile>) -> Unit = {}): List<AttachRequest> {
        val requests = all().associateBy { it.id }
        val old = root.listFiles().orEmpty().map { it.name }.filter { it !in mine && now() - (requests[it]?.at ?: File(root, it).lastModified()) > KEEP_MS }
        old.mapNotNull(requests::get).filter { it.taken }.flatMap { it.files }.takeIf { it.isNotEmpty() }?.let(lost)
        old.forEach(::done)
        return requests.values.filter { it.id !in mine && dir(it.id).isDirectory }
    }

    private fun all(): List<AttachRequest> = root.list().orEmpty().mapNotNull(::current)

    private fun current(id: String): AttachRequest? = if (id in ended) null else mine[id] ?: read(id)

    private fun read(id: String): AttachRequest? {
        val file = File(dir(id), REQUEST)
        if (!file.isFile) return null
        return try {
            json.decodeFromString<AttachRequest>(file.readText()).takeIf { it.id == id }
        } catch (e: Exception) {
            FileLogger.log("AttachRequests", "request not readable: ${e::class.simpleName}")
            null
        }
    }

    /** Copies [picks] into the directory of [id] while the phone still lets the app read them. A pick too big is refused, not cut. */
    fun fetch(id: String, kind: AttachKind, picks: List<Pick>, free: Long = root.usableSpace): Picked {
        val files = ArrayList<LocalFile>(); val refused = ArrayList<String>()
        val each = if (kind == AttachKind.FILE) FILE_MAX else PICTURE_MAX
        var total = 2 * each
        var space = free - FREE_KEPT
        picks.forEachIndexed { i, pick ->
            val target = File(dir(id), "$i")
            try {
                val limit = minOf(each, total, space)
                val size = if (limit <= 0) null else pick.open()!!.use { copyUpTo(it, target, limit) }
                when {
                    size != null -> { total -= size; space -= size; files += LocalFile(target.name, pick.name) }
                    space <= minOf(each, total) -> refused += "${pick.name} (v telefonu není místo)"
                    else -> refused += "${pick.name} (nad ${each shr 20} MB, spolu nad ${each shr 19} MB)"
                }
            } catch (e: Exception) {
                FileLogger.error("AttachRequests", "a pick was not read", e)
                target.delete()
                refused += pick.name
            }
        }
        return Picked(files, refused)
    }

    /** The size copied; null = longer than [limit], and nothing stays. */
    private fun copyUpTo(from: InputStream, to: File, limit: Long): Long? {
        var size = 0L
        to.outputStream().use { out ->
            val buffer = ByteArray(64 * 1024)
            while (size <= limit) {
                val n = from.read(buffer)
                if (n < 0) return size
                size += n
                if (size <= limit) out.write(buffer, 0, n)
            }
        }
        to.delete()
        return null
    }

    companion object {
        const val PHOTO_FILE = "photo.jpg"
        private const val REQUEST = "request.json"
        internal const val KEEP_MS = 24 * 3_600_000L
        /** A file is uploaded from the memory as it is; a picture is read in a smaller size. */
        internal const val FILE_MAX = 50L shl 20
        internal const val PICTURE_MAX = 100L shl 20
        internal const val FREE_KEPT = 200L shl 20
    }
}
