package com.clauderemote.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.clauderemote.model.ClaudeSession
import com.clauderemote.session.service.ChatOutbound
import com.clauderemote.storage.DraftStore
import com.clauderemote.storage.DraftsUnreadable
import com.clauderemote.storage.SavedDraft
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Direction marks: Claude drops them from what is typed, and a message holding one stays in its input field. */
private val DIRECTION_MARKS = Regex("[\u061C\u200E\u200F\u202A-\u202E\u2066-\u2069]")

/** A terminal's escape sequences, as text copied from a coloured log holds them: titles and other strings, CSI, the short ones. */
private val ANSI = Regex("\u001B[\\]PX^_][^\u0007\u001B]*(?:\u0007|\u001B\\\\)|(?:\u001B\\[|\u009B)[0-?]*[ -/]*[@-~]|\u001B[ -/]*[0-~]")
private val LINE_END = Regex("\r\n?")
private val CONTROLS = Regex("[\u0000-\u0008\u000B-\u001F\u007F-\u009F]")

/** Without what the terminal would take for a key (Escape, ^C, …; crd refuses them) or Claude would drop. */
private fun typeable(text: String): String =
    text.replace(DIRECTION_MARKS, "").replace(ANSI, "").replace(LINE_END, "\n").replace(CONTROLS, "")

/**
 * [text] in the shape Claude's input field sends on Enter: without direction marks, escape sequences and control characters
 * (a new line and a tab stay), and with a space after a closing backslash (backslash + Enter is a new line there, so the
 * message would stay in the field).
 */
internal fun sendableText(text: String): String {
    val t = typeable(text).trim()
    return if (t.endsWith('\\')) "$t " else t
}

/** The uploaded paths of one attach, with the names of the files that did not make it. */
class AttachedFiles(paths: List<String>, val failed: List<String>) : List<String> by paths

/** Upload [picked] (bytes, name) one by one; a file that fails is named in the result and the others still go. */
internal suspend fun uploadPicked(picked: List<Pair<ByteArray, String>>, upload: suspend (ByteArray, String) -> String): AttachedFiles {
    val failed = ArrayList<String>()
    val paths = picked.mapNotNull { (bytes, original) ->
        // the path becomes a part of the message, which holds only what can be typed
        val name = typeable(original)
        try {
            if (bytes.isNotEmpty() && name.isNotEmpty()) return@mapNotNull upload(bytes, name)
            FileLogger.log("PromptDraft", "not uploaded: ${bytes.size} bytes, name of ${name.length}")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.error("PromptDraft", "File upload failed: $name", e)
        }
        failed += name.ifEmpty { "příloha" }
        null
    }
    return AttachedFiles(paths, failed)
}

/** Files that did not make it into the draft; with [again] the phone still has them, until [drop]. */
internal class FailedFiles(val names: List<String>, val again: (() -> Unit)? = null, val drop: () -> Unit = {})

/** What is written for one session and not sent yet: the state behind [PromptInputBar]. Only for the UI thread, [scope] included. */
@Stable
class PromptDraft internal constructor(
    private val scope: CoroutineScope,
    /** What was written here in an earlier run. */
    saved: SavedDraft? = null,
    /** The text (not only the caret) or the files changed. */
    private val onChange: () -> Unit = {},
) {
    // TextFieldValue (not a plain String) so programmatic text changes
    // (dictation, prompt templates, history pick) can place the cursor at the
    // END. With the String overload, Compose preserves the prior selection
    // offset, so setting text while the field was empty left the caret stuck
    // at position 0 — reported after voice dictation.
    private var input by mutableStateOf(saved?.text.orEmpty().let { TextFieldValue(it, TextRange(it.length)) })
    var text: TextFieldValue
        get() = input
        internal set(value) {
            val changed = value.text != input.text
            input = value
            if (changed) onChange()
        }
    private var paths by mutableStateOf(saved?.files.orEmpty())
    var files: List<String>
        get() = paths
        internal set(value) {
            val changed = value != paths
            paths = value
            if (changed) onChange()
        }

    private var failures by mutableStateOf<List<FailedFiles>>(emptyList())
    /** The files that were not uploaded, until the next attach. */
    val failed: List<String> get() = failures.flatMap { it.names }
    /** Some of them can be uploaded again. */
    val canRetry: Boolean get() = failures.any { it.again != null }

    /** The messages sent from here, the newest first. */
    var history by mutableStateOf<List<String>>(emptyList())
        private set

    private class Upload { var job: Job? = null }
    private var uploads by mutableStateOf<List<Upload>>(emptyList())
    val uploading: Boolean get() = uploads.isNotEmpty()

    /** Something would be lost, or go elsewhere, if the field were taken away now. */
    val isEmpty: Boolean get() = text.text.isBlank() && files.isEmpty() && !uploading

    /** Set the field content and move the caret to the end — for every non-typing update. */
    internal fun setInput(s: String) { text = TextFieldValue(s, TextRange(s.length)) }

    /** The message as it would be sent now; null = nothing to send. */
    internal fun message(): String? {
        val own = sendableText(text.text)
        if (files.isEmpty()) return own.ifBlank { null }
        val refs = files.joinToString(" ") { "\"$it\"" }
        return sendableText(if (own.isNotBlank()) "Read $refs — $own" else "Read and analyze $refs")
    }

    /** The message went: it joins the history and the field is empty again. */
    internal fun sent(message: String) {
        val m = message.trimEnd()
        history = (listOf(m) + history.filter { it != m }).take(50)
        setInput("")
        files = emptyList()
        failures = failures.filter { it.again != null }
    }

    /**
     * Run [pick] and add what it uploaded HERE, whichever session is on the screen by then, to the files as they are at that
     * moment (one may have been removed meanwhile). Undispatched: [pick] reads the active session at the tap.
     */
    internal fun attach(pick: suspend () -> List<String>?) {
        if (uploading) return
        closeFailed()
        start { current ->
            val got = pick()
            if (current() && got != null) {
                files = files + got
                (got as? AttachedFiles)?.failed?.takeIf { it.isNotEmpty() }?.let { failures = failures + FailedFiles(it) }
            }
        }
    }

    /** Files that are in the phone already: [work] puts each into [files] itself and gives back what failed. More at once are fine. */
    internal fun deliver(work: suspend () -> List<FailedFiles>) = start { current ->
        val failed = work()
        if (current()) failures = failures + failed
    }

    private fun start(work: suspend (current: () -> Boolean) -> Unit) {
        val mine = Upload()
        uploads = uploads + mine
        val current = { mine in uploads }
        mine.job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                work(current)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.error("PromptDraft", "attach failed", e)
                if (current()) failures = failures + FailedFiles(listOf("příloha"))
            } finally {
                uploads = uploads - mine
            }
        }
    }

    internal fun retryFailed() {
        val (again, rest) = failures.partition { it.again != null }
        failures = rest
        again.forEach { it.again?.invoke() }
    }

    internal fun closeFailed() {
        val all = failures
        failures = emptyList()
        all.forEach { it.drop() }
    }

    internal fun cancelUpload() {
        val all = uploads
        uploads = emptyList()
        all.forEach { it.job?.cancel() }
    }

    /** The session is gone. */
    internal fun discard() { cancelUpload(); closeFailed() }

    internal companion object {
        /** For a bar without a [PromptDrafts] behind it: everything but an upload. */
        fun saver(scope: CoroutineScope): Saver<PromptDraft, Any> = listSaver(
            save = { listOf(it.text.text, it.text.selection.start, it.text.selection.end, ArrayList(it.files), ArrayList(it.history)) },
            restore = { saved ->
                @Suppress("UNCHECKED_CAST")
                PromptDraft(scope).apply {
                    text = TextFieldValue(saved[0] as String, TextRange(saved[1] as Int, saved[2] as Int))
                    files = saved[3] as List<String>
                    history = saved[4] as List<String>
                }
            },
        )
    }
}

/** Claude's login code (`code#state`) or an API key: a draft that holds one stays off the disk. In linear time, also for a pasted log. */
private val SECRET = Regex("(?<![A-Za-z0-9_-])[A-Za-z0-9_-]{20,}+#[A-Za-z0-9_-]{20}|sk-ant-")

/**
 * The draft of every open session: it survives a switch to another session and leaving the terminal screen, and an upload
 * ends in the session it was started for. With a [DraftStore] ([install]) the text and the uploaded files also survive the
 * end of the app; the history, a running upload and the caret do not. [scope] has to outlive the screen. UI thread only.
 */
@Stable
class PromptDrafts(
    private val scope: CoroutineScope,
    /** Where the file is written: one at a time and in the order given. */
    private val io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val drafts = HashMap<String, PromptDraft>()

    private var store: DraftStore? = null
    /** What the store holds once the write under way is done. */
    private val saved = HashMap<String, SavedDraft>()
    /** The files of the drafts in the store as they are there now. */
    private val stored = HashMap<String, List<String>>()
    /** The tabs whose draft differs from [saved]. */
    private val unsaved = LinkedHashSet<String>()
    private var tabs: Map<String, ClaudeSession> = emptyMap()
    /** The tab with Claude's login open: the code may be pasted into its field. */
    private var loginTab: String? = null
    private var quiet: Job? = null
    private var latest: Job? = null
    private var writing: Job? = null
    private var retry: Job? = null
    /** Tries in a row, each after a longer wait, that found the file unreadable. */
    private var unreadable = 0

    /** To be told to the user; who shows it sets it to null. */
    var notice by mutableStateOf<String?>(null)

    /** The sessions with something written. It changes only when a draft begins or ends, not with every letter. */
    var written by mutableStateOf<Set<String>>(emptySet())
        private set

    fun of(sessionId: String): PromptDraft =
        drafts.getOrPut(sessionId) { PromptDraft(scope, saved[sessionId]) { changed(sessionId) } }

    /** Go on with the drafts in [from], once per process: a new Activity finds them in memory. */
    fun install(from: DraftStore) {
        if (store != null) return
        store = from
        from.load().associateByTo(saved) { it.tab }
        saved.values.associateTo(stored) { it.tab to it.files }
        written = saved.keys.toSet()
    }

    /**
     * The open [tabs] changed. [seen] belongs to the caller, one for each tab list: the drafts of the tabs it held and that are
     * gone from [tabs] go too. A tab that was not there yet says nothing: the list of a new Activity starts empty.
     */
    fun sync(tabs: List<ClaudeSession>, seen: MutableSet<String>, loginTab: String? = null) {
        val open = tabs.associateBy { it.id }
        val gone = seen - open.keys
        seen.clear(); seen += open.keys
        gone.forEach { id ->
            drafts.remove(id)?.discard()
            if (id in saved || id in unsaved) unsaved += id
            saved -= id
            written = written - id
        }
        this.tabs = open
        this.loginTab = loginTab
        if (store == null) return
        for (tab in tabs) if (tab.id !in saved) adopt(tab)
        for (draft in saved.values.toList()) {
            val age = now() - draft.at
            val tab = open[draft.tab]
            if (tab == null) {
                if (age > ORPHAN_MS && draft.tab !in drafts) { saved -= draft.tab; unsaved += draft.tab; written = written - draft.tab }
            } else if (age > DAY_MS || tab.server.id != draft.server || tab.claudeSessionId != draft.conversation) {
                unsaved += draft.tab
            }
        }
        if (gone.isNotEmpty()) write() else if (unsaved.isNotEmpty()) later()
    }

    /** The draft of a tab that is not open any more, for [tab] when it is the same conversation; the same name alone is not. */
    private fun adopt(tab: ClaudeSession) {
        val conversation = tab.claudeSessionId ?: return
        val old = saved.values.firstOrNull { it.tab !in tabs && it.server == tab.server.id && it.conversation == conversation } ?: return
        saved -= old.tab; drafts.remove(old.tab)?.discard()
        unsaved += old.tab
        written = written - old.tab
        val draft = of(tab.id)
        draft.files = old.files + draft.files
        if (old.text.isNotBlank()) draft.setInput(if (draft.text.text.isBlank()) old.text else ChatOutbound.restoredInto(old.text, draft.text.text))
    }

    /** Write what is not written yet; the job ends when the file has it. */
    fun flush(): Job? { write(force = true); return writing }

    /** Writes now. True when the store has the file [path] of [id], or when the draft holds it no more: sent, removed or closed. */
    internal suspend fun stored(id: String, path: String): Boolean {
        write()
        writing?.join()
        return path !in drafts[id]?.files.orEmpty() || path in stored[id].orEmpty()
    }

    private fun changed(id: String) {
        val draft = drafts[id] ?: return
        val any = draft.text.text.isNotBlank() || draft.files.isNotEmpty()
        if (any != id in written) written = if (any) written + id else written - id
        if (store == null) return
        unsaved += id
        // sent or cleared: it must not come back after the end of the app
        if (any) later() else write()
    }

    private fun later() {
        quiet?.cancel()
        quiet = scope.launch { delay(QUIET_MS); write() }
        if (latest?.isActive != true) latest = scope.launch { delay(LATEST_MS); write() }
    }

    /** While the file stays unreadable, only [retry] and [force] try. */
    private fun write(force: Boolean = false) {
        val store = store ?: return
        quiet?.cancel(); latest?.cancel()
        if (!force && unreadable >= UNREADABLE_SAID && retry?.isActive == true) return
        val changes = LinkedHashMap<String, SavedDraft?>()
        for (id in unsaved.toList()) {
            var draft = record(id)
            // during a login the file keeps the text it has, and the rest waits; an empty field may still take it away
            if (draft != null && id == loginTab) {
                draft = draft.copy(text = saved[id]?.text.orEmpty()).takeIf { it.text.isNotEmpty() || it.files.isNotEmpty() }
                if (draft?.files.orEmpty() == stored[id].orEmpty()) continue
            } else unsaved -= id
            changes[id] = draft
            if (draft != null) saved[id] = draft else saved -= id
        }
        if (changes.isEmpty()) return
        // undispatched as far as the hand-over to [io]: the writes stand in the queue in the order of the changes
        writing = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                withContext(io) { store.apply(changes) }
                for ((id, draft) in changes) if (draft != null) stored[id] = draft.files else stored -= id
                if (unreadable > 0) {
                    unreadable = 0
                    retry?.cancel() // it may be minutes away
                    if (unsaved.isNotEmpty()) later()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.error("PromptDrafts", "${changes.size} drafts not written, once more in a while", e)
                unsaved += changes.keys
                if (retry?.isActive != true) retryLater(e is DraftsUnreadable)
            }
        }
    }

    /** A full disk may have room any moment; a file that cannot be read mostly stays so, and the user should know. */
    private fun retryLater(cannotRead: Boolean) {
        unreadable = if (cannotRead) unreadable + 1 else 0
        if (unreadable == UNREADABLE_SAID) notice = UNREADABLE
        val wait = if (cannotRead) (RETRY_MS shl (unreadable - 1).coerceAtMost(5)).coerceAtMost(RETRY_MAX_MS) else RETRY_MS
        retry = scope.launch { delay(wait); write(force = true) }
    }

    /** What of the draft of [id] belongs on the disk; null = nothing. */
    private fun record(id: String): SavedDraft? {
        val live = drafts[id]
        val old = saved[id]
        val whole = (live?.text?.text ?: old?.text).orEmpty()
        val text = when {
            whole.length > MAX_TEXT -> old?.text.orEmpty() // the last that fitted
            whole.isBlank() || SECRET.containsMatchIn(whole) -> ""
            else -> whole
        }
        val files = live?.files ?: old?.files.orEmpty()
        if (text.isEmpty() && files.isEmpty()) return null
        val tab = tabs[id]
        return SavedDraft(id, tab?.server?.id ?: old?.server.orEmpty(), tab?.claudeSessionId ?: old?.conversation, text, files, now())
    }

    companion object {
        /** The app's own: outlives an Activity that Android creates again. */
        val shared: PromptDrafts by lazy { PromptDrafts(CoroutineScope(SupervisorJob() + Dispatchers.Main)) }

        internal const val QUIET_MS = 800L
        internal const val LATEST_MS = 3_000L
        internal const val RETRY_MS = 15_000L
        internal const val RETRY_MAX_MS = 5 * 60_000L
        private const val UNREADABLE_SAID = 3
        internal const val UNREADABLE = "Rozepsané zprávy se neukládají, jejich soubor nejde přečíst"
        internal const val MAX_TEXT = 200_000
        private const val DAY_MS = 24 * 3_600_000L
        /** How long a draft waits for a tab that is not there. */
        internal const val ORPHAN_MS = 7 * DAY_MS
    }
}
