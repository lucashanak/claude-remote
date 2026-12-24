package com.clauderemote.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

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

/** What is written for one session and not sent yet: the state behind [PromptInputBar]. Only for the UI thread, [scope] included. */
@Stable
class PromptDraft internal constructor(private val scope: CoroutineScope) {
    // TextFieldValue (not a plain String) so programmatic text changes
    // (dictation, prompt templates, history pick) can place the cursor at the
    // END. With the String overload, Compose preserves the prior selection
    // offset, so setting text while the field was empty left the caret stuck
    // at position 0 — reported after voice dictation.
    var text by mutableStateOf(TextFieldValue(""))
        internal set
    var files by mutableStateOf<List<String>>(emptyList())
        internal set

    /** The files of the last attach that were not uploaded. */
    var failed by mutableStateOf<List<String>>(emptyList())
        internal set

    /** The messages sent from here, the newest first. */
    var history by mutableStateOf<List<String>>(emptyList())
        private set

    private class Upload { var job: Job? = null }
    private var upload by mutableStateOf<Upload?>(null)
    val uploading: Boolean get() = upload != null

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
        failed = emptyList()
    }

    /**
     * Run [pick] and add what it uploaded HERE, whichever session is on the screen by then, to the files as they are at that
     * moment (one may have been removed meanwhile). Undispatched: [pick] reads the active session at the tap.
     */
    internal fun attach(pick: suspend () -> List<String>?) {
        if (uploading) return
        failed = emptyList()
        val mine = Upload()
        upload = mine
        mine.job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val got = pick()
                if (upload === mine && got != null) {
                    files = files + got
                    failed = (got as? AttachedFiles)?.failed.orEmpty()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.error("PromptDraft", "attach failed", e)
                if (upload === mine) failed = listOf("příloha")
            } finally {
                if (upload === mine) upload = null
            }
        }
    }

    internal fun cancelUpload() {
        val job = upload?.job
        upload = null
        job?.cancel()
    }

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

/**
 * The draft of every open session, in memory only: a draft survives a switch to another session and leaving the terminal
 * screen, and an upload ends in the session it was started for. [scope] has to outlive the screen. UI thread only.
 */
class PromptDrafts(private val scope: CoroutineScope) {
    private val drafts = HashMap<String, PromptDraft>()

    fun of(sessionId: String): PromptDraft = drafts.getOrPut(sessionId) { PromptDraft(scope) }

    /** Forget the drafts of the sessions that are not [open] any more. */
    fun retain(open: Set<String>) {
        val gone = drafts.keys - open
        gone.forEach { drafts.remove(it)?.cancelUpload() }
    }

    companion object {
        /** The app's own: outlives an Activity that Android creates again. */
        val shared: PromptDrafts by lazy { PromptDrafts(CoroutineScope(SupervisorJob() + Dispatchers.Main)) }
    }
}
