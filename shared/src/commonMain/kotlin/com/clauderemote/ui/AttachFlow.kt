package com.clauderemote.ui

import com.clauderemote.model.ClaudeSession
import com.clauderemote.session.AttachKind
import com.clauderemote.session.AttachRequest
import com.clauderemote.session.AttachRequests
import com.clauderemote.session.LocalFile
import com.clauderemote.session.Picked
import com.clauderemote.session.service.WaitingUploads
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.io.File
import java.io.IOException

/**
 * From the menu of the attach button to a file in the draft of the session it was asked for, over the end of the app: the
 * request and the files wait in [requests] until the draft on the disk has the uploaded path. Nothing is sent by itself.
 * Without room in the phone it goes on from the memory and says so. One per process, UI thread only.
 */
class AttachFlow(
    private val requests: AttachRequests,
    private val drafts: PromptDrafts,
    private val scope: CoroutineScope,
    private val tabs: () -> List<ClaudeSession>,
    /** The bytes to upload and their name; it fails for a picture that cannot be read. Off the UI thread. */
    private val prepare: suspend (kind: AttachKind, file: File, name: String) -> Pair<ByteArray, String>,
    private val upload: suspend (sessionId: String, bytes: ByteArray, name: String) -> String,
    private val say: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var fullSaidAt: Long? = null
    /** By server: a file is in the memory only while it has its turn, and it may have 50 MB. */
    private val turns = HashMap<String, Mutex>()

    init {
        requests.onFull = {
            // one tap or one start may meet it several times
            if (fullSaidAt?.let { now() - it < FULL_AGAIN_MS } != true) { fullSaidAt = now(); say(NO_ROOM) }
        }
    }

    /** The app may end while the other one is open. Null = no room in the phone, and nothing began. */
    fun begin(kind: AttachKind, tab: ClaudeSession): AttachRequest? {
        drafts.flush()
        return try {
            requests.open(kind, tab)
        } catch (e: IOException) {
            FileLogger.error("AttachFlow", "$kind not begun", e)
            say("$NO_ROOM, příloha se nepřidala")
            null
        }
    }

    fun photoFile(request: AttachRequest): File = File(requests.dir(request.id), AttachRequests.PHOTO_FILE)

    /** There is no app for [request]. */
    fun noApp(request: AttachRequest) {
        requests.done(request.id)
        say(if (request.kind == AttachKind.PHOTO) "V telefonu není aplikace fotoaparátu" else "V telefonu není aplikace pro výběr souborů")
    }

    /** The user came back without a photo or a pick. */
    fun cancelled(id: String) { if (requests.waits(id)) requests.done(id) }

    /** The other app answered; [fetch] copies what was picked, a photo is in its file. A second answer does nothing. */
    fun answered(id: String, fetch: (suspend (AttachRequest) -> Picked)? = null) {
        if (!requests.known(id)) { say(GONE); return }
        val request = requests.take(id) ?: return
        if (request.kind == AttachKind.PHOTO && !photoFile(request).isFile) { requests.done(id); say(GONE); return }
        deliver(request, fetch)
    }

    /** Requests whose answer an Activity created again will get. */
    fun expect(): List<AttachRequest> = requests.expect()
    fun release(ids: Collection<String>) = requests.release(ids)

    /** What an ended process left: go on with the uploads, and take a photo whose answer nobody will get. */
    fun recover(): Job = scope.launch {
        recoverNow()
        // a photo may have been just written
        delay(SETTLED_MS + 1_000); recoverNow()
    }

    private fun recoverNow() {
        for (request in requests.left { files -> say("$TOO_LATE${files.joinToString(", ") { it.name }}") }) try {
            when {
                request.taken && request.files.isEmpty() -> { requests.done(request.id); say("Výběr příloh se přerušil, vyber je znovu") }
                request.taken -> deliver(request, null)
                // cancelled = no file; a file still being written is left for later
                request.kind == AttachKind.PHOTO && photoFile(request).let { it.length() > 0 && now() - it.lastModified() > SETTLED_MS } -> answered(request.id)
            }
        } catch (e: Exception) {
            // what stays on the disk would end the app at every start
            FileLogger.error("AttachFlow", "a request not recovered", e)
        }
    }

    private fun deliver(request: AttachRequest, fetch: (suspend (AttachRequest) -> Picked)?) {
        // for a request an ended process left; the same tmux name alone is not the same session
        val open = tabs()
        val tab = open.firstOrNull { it.id == request.tab }
            ?: open.firstOrNull { request.conversation != null && it.server.id == request.server && it.claudeSessionId == request.conversation }
        if (tab == null) {
            requests.done(request.id)
            say("Session už není otevřená, příloha se nepřidala")
            return
        }
        requests.work(request)
        val draft = drafts.of(tab.id)
        draft.deliver {
            // not tried yet; null = not copied from the pick yet
            var waiting: List<LocalFile>? = request.files.takeIf { fetch == null }
            val again = ArrayList<LocalFile>()
            fun giveUp() = waiting.let { if (it == null) requests.done(request.id) else forget(request, it + again) }
            try {
                val hopeless = ArrayList<String>()
                if (fetch != null) {
                    val picked = fetch(request)
                    hopeless += picked.refused
                    if (picked.files.isEmpty()) requests.done(request.id) else requests.keep(request.copy(files = picked.files))
                    waiting = picked.files
                }
                for (file in waiting.orEmpty()) {
                    val sent = inTurn(tab) { send(tab.id, request.kind, File(requests.dir(request.id), file.file), file.name) }
                    waiting = waiting.orEmpty() - file
                    when (sent) {
                        is Sent.Path -> { draft.files = draft.files + sent.path; forgetOnceStored(request, file, tab.id, sent.path) }
                        Sent.Again -> again += file
                        Sent.Never -> { hopeless += file.name; requests.forget(request.id, file) }
                    }
                }
                listOfNotNull(
                    FailedFiles(hopeless).takeIf { hopeless.isNotEmpty() },
                    FailedFiles(again.map { it.name }, again = { deliver(request.copy(files = again), null) }, drop = { forget(request, again) }).takeIf { again.isNotEmpty() },
                )
            } catch (e: CancellationException) {
                giveUp() // by the user, or the session was closed
                throw e
            } catch (e: Exception) {
                giveUp()
                throw e
            }
        }
    }

    private fun forget(request: AttachRequest, files: List<LocalFile>) = files.forEach { requests.forget(request.id, it) }

    /** The draft on the disk first: ended in between, the file comes twice rather than not at all. */
    private fun forgetOnceStored(request: AttachRequest, file: LocalFile, tab: String, path: String) = scope.launch {
        while (!drafts.stored(tab, path)) delay(STORED_AGAIN_MS)
        requests.forget(request.id, file)
    }

    private suspend fun <T> inTurn(tab: ClaudeSession, block: suspend () -> T): T {
        val turn = turns.getOrPut(tab.server.id) { Mutex() }
        if (!turn.tryLock()) {
            WaitingUploads.set(tab.id, true)
            try { turn.lock() } finally { WaitingUploads.set(tab.id, false) }
        }
        try { return block() } finally { turn.unlock() }
    }

    private sealed interface Sent {
        class Path(val path: String) : Sent
        /** The connection failed. */
        object Again : Sent
        /** This file will never go: empty, damaged, not a picture or too big for the memory. */
        object Never : Sent
    }

    private suspend fun send(sessionId: String, kind: AttachKind, file: File, name: String): Sent = try {
        val ready = ready(kind, file, name)
        if (ready == null) Sent.Never else uploaded(sessionId, ready.first, ready.second)?.let { Sent.Path(it) } ?: Sent.Again
    } catch (e: OutOfMemoryError) {
        FileLogger.log("AttachFlow", "no memory for $kind of ${file.length()} bytes")
        Sent.Never
    }

    private suspend fun ready(kind: AttachKind, file: File, name: String): Pair<ByteArray, String>? = try {
        prepare(kind, file, name).takeIf { it.first.isNotEmpty() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        FileLogger.error("AttachFlow", "$kind not readable (${file.length()} bytes)", e)
        null
    }

    private suspend fun uploaded(sessionId: String, bytes: ByteArray, name: String): String? {
        // after a cold start the connection may take longer than one upload waits
        repeat(TRIES) { uploadPicked(listOf(bytes to name)) { b, n -> upload(sessionId, b, n) }.firstOrNull()?.let { return it } }
        return null
    }

    internal companion object {
        const val SETTLED_MS = 30_000L
        const val TRIES = 3
        const val STORED_AGAIN_MS = 15_000L
        private const val FULL_AGAIN_MS = 60_000L
        const val NO_ROOM = "V telefonu není místo"
        const val TOO_LATE = "Do 24 hodin se nenahrálo, přidej znovu: "
        const val GONE = "Příloha se nepřidala, soubor už v telefonu není. Přidej ji znovu"
    }
}
