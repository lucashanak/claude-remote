package com.clauderemote.voice.assistant

import com.clauderemote.session.service.ReplyGuard
import com.clauderemote.storage.secretIn
import com.clauderemote.util.FileLogger
import com.clauderemote.voice.MicUser
import com.clauderemote.voice.Microphone
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.contract

/** How a confirmed text went into a session. */
sealed interface VoiceSendResult {
    data object Sent : VoiceSendResult
    /** Nobody knows whether it went in. */
    data object Unknown : VoiceSendResult
    /** It stands in the input of the session, but the Enter did not go: something had changed there meanwhile. */
    data object Typed : VoiceSendResult
    /** It did not go; [message] is the Czech reason. [draft] = surely from no other device either, so the text may go into a draft. */
    data class Refused(val message: String, val draft: Boolean = true) : VoiceSendResult
}

/** The assistant's way to the server. The app's own is [OrchestratorVoiceLink]. */
interface VoiceLink {
    /**
     * Runs `cr-voice` where Jarvis lives; the stdout of the exec. [background] = it is skipped when there is no room for it,
     * and pays for no connection, unless [mayConnect] and there is none to the server at all.
     */
    suspend fun run(command: VoiceCommand, background: Boolean = false, mayConnect: Boolean = false): VoiceExec

    /**
     * Types [text] into the session and presses Enter, once: only while Claude sits idle at an empty input. What another device
     * has typed under the id of [once] is not typed again, that is [VoiceSendResult.Unknown].
     */
    suspend fun toSession(tmuxName: String, text: String, once: ReplyGuard.Once): VoiceSendResult

    /** The same into Jarvis' own session, marked as dictated. */
    suspend fun toJarvis(text: String, once: ReplyGuard.Once): VoiceSendResult
}

sealed interface VoiceExec {
    data object NoServer : VoiceExec
    /** [stdout] null = no answer. Not a data class: it holds what was dictated. */
    class Ran(val stdout: String?) : VoiceExec
}

/** Where the last way into the panel is kept. */
class VoiceMode(val text: () -> Boolean = { false }, val setText: (Boolean) -> Unit = {})

/** [a] and [b] as one text; a blank one adds nothing. */
internal fun joinWritten(a: String, b: String): String = when {
    a.isBlank() -> b
    b.isBlank() -> a
    else -> a.trimEnd() + " " + b
}

/** What the panel or the card over the app shows. */
sealed interface VoicePhase {
    data object Idle : VoicePhase
    /** [finishing] = the microphone is closed, the last words are on their way. */
    data class Listening(
        val heard: String = "", val finishing: Boolean = false,
        /** What is being said is a question for the wiki, it is not sorted. */
        val question: Boolean = false,
        /** The microphone records. */
        val open: Boolean = false,
        /** The written text this dictation goes on from (it was started from the field). */
        val before: String = "",
    ) : VoicePhase
    /**
     * The field is open, its text is [VoiceAssistant.draft]. [question] = it was opened for a question for the wiki, so a
     * dictation from it is one; [note] = why it is not dictated, or why the text does not go.
     */
    data class Writing(val question: Boolean = false, val note: String? = null) : VoicePhase
    /**
     * The question [text] on its way: [ask] null = the wiki is being searched. [problem] (Czech) = it stopped there,
     * [VoiceAssistant.askAgain]; [lost] = the answer to the question itself got lost, so the server may have it.
     */
    data class Wiki(val id: String, val text: String, val ask: VoiceAsk? = null, val problem: String? = null, val lost: Boolean = false) : VoicePhase
    data class Sorting(val id: String, val text: String) : VoicePhase
    /** [VoiceDictation.state] says how it was sorted; a card with no item of a [VoiceSort.BLOCKED] one is normal. */
    data class Card(val dictation: VoiceDictation) : VoicePhase
    /**
     * [message] is Czech. [text] = what was said, if anything: [queued] it waits on this device and goes by itself later;
     * not [queued] it is nowhere else (the disk is full), offer [VoiceAssistant.submitText] with it. [id] = the queued
     * dictation, for [VoiceAssistant.tryAgain].
     */
    data class Problem(val message: String, val text: String? = null, val queued: Boolean = false, val id: String? = null) : VoicePhase
}

/** "Odeslat" of one item; an item not in [VoiceAssistant.sends] was not sent from here. */
sealed interface VoiceSendState {
    data object Sending : VoiceSendState
    data object Sent : VoiceSendState
    /** Nobody knows whether it went: look at the session, then [VoiceAssistant.markSent] or [VoiceAssistant.send] with `again`. */
    data object Unknown : VoiceSendState
    /** It stands in the input of the session, unsent: the user finishes it there. Never sent again without his word, as [Unknown]. */
    data object Typed : VoiceSendState
    /** Nothing was sent; [message] says why. The user may try again, or with [draft] put the text into the draft of the session. */
    data class Refused(val message: String, val draft: Boolean = false) : VoiceSendState
}

/** The text is, or may be, in the session already. */
@OptIn(ExperimentalContracts::class)
internal fun VoiceSendState?.mayBeThere(): Boolean {
    contract { returns(true) implies (this@mayBeThere != null) }
    return this == VoiceSendState.Unknown || this == VoiceSendState.Typed
}

/**
 * The voice assistant without its screens: takes a dictation, keeps it on the disk until the server has it, and carries out
 * what the user decides about its items. One per process ([scope] outlives every screen).
 *
 * - A text goes into a session only from [send], for the very item the user sees, once for one tap. Nothing here
 *   repeats a send: a lost answer is [VoiceSendState.Unknown], also after the app was killed in the middle.
 * - Everything else (submitting, saving, undoing) carries an id, so it is safe to repeat, and is repeated.
 *
 * Every function may be called from any thread, except [dictate], [finish] and [cancel]: those from the UI thread. Actions
 * give a [Deferred] that is true when the server did it; otherwise [notice] says why.
 */
class VoiceAssistant(
    private val scope: CoroutineScope,
    private val link: VoiceLink,
    private val queue: VoiceQueue,
    /** The switch in the app's settings. */
    private val switchedOn: () -> Boolean = { true },
    private val microphone: Microphone = Microphone.shared,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    /** The way in the user used last, kept by this device: true = the text field, and then the button opens no microphone. */
    private val mode: VoiceMode = VoiceMode(),
    wikiRecent: WikiRecent = WikiRecent(),
) {
    /** The wiki read in the app. */
    val reader = WikiReader(
        scope, io,
        object : WikiCalls {
            override suspend fun find(query: String, deep: Boolean) = call(VoiceCommand.wikiFind(query, deep), read = VoiceParse::wikiFound)
            override suspend fun doc(id: String?, url: String?) = call(VoiceCommand.wikiDoc(id, url), read = VoiceParse::wikiDoc)
            override suspend fun file(id: String) = call(VoiceCommand.wikiFile(id), read = VoiceParse::wikiFile)
        },
        wikiRecent,
    )

    private val _phase = MutableStateFlow<VoicePhase>(VoicePhase.Idle)
    val phase: StateFlow<VoicePhase> = _phase.asStateFlow()

    private val _overview = MutableStateFlow<VoiceOverview?>(null)
    /** What the server has, as of the last [refresh] and the actions since; null = not read yet. */
    val overview: StateFlow<VoiceOverview?> = _overview.asStateFlow()

    private val _pending = MutableStateFlow<List<PendingDictation>>(emptyList())
    /** Dictations that wait on this device for the server. */
    val pending: StateFlow<List<PendingDictation>> = _pending.asStateFlow()

    private val _sends = MutableStateFlow<Map<String, VoiceSendState>>(emptyMap())
    /** By item id. */
    val sends: StateFlow<Map<String, VoiceSendState>> = _sends.asStateFlow()

    private val _busy = MutableStateFlow<Set<String>>(emptySet())
    /** Ids of the items, tasks, reminders and dictations with an action under way. */
    val busy: StateFlow<Set<String>> = _busy.asStateFlow()

    private val _serverOff = MutableStateFlow(false)
    /** `voice.off` on the server: hide the button. */
    val serverOff: StateFlow<Boolean> = _serverOff.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)
    /** Czech: why the last action failed. */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    fun noticeShown() { _notice.value = null }

    private var written by mutableStateOf("")
    /**
     * What is written in the field and not yet stored here (Uložit) or with the server (a question). Closing the panel and
     * the end of the app keep it; a text that holds a login code or a key stays in memory only. Never logged.
     */
    var draft: String
        get() = written
        set(value) {
            if (value == written) return
            written = value
            draftDirty.set(true)
            // a removal is done at once; what is being typed, once the typing rests
            if (value.isBlank()) flushDraft() else flushLater()
        }
    private val draftDirty = AtomicBoolean()
    private val draftWrites = Mutex()
    private var draftQuiet: Job? = null
    private var draftLatest: Job? = null
    private var draftWriting: Job? = null
    private var draftRetry: Job? = null
    /** The draft as it was when Uložit took it, until it is in the queue: a second tap meanwhile finds it here. */
    @Volatile private var saving: String? = null

    @Synchronized private fun flushLater() {
        draftQuiet?.cancel()
        draftQuiet = scope.launch { delay(DRAFT_QUIET_MS); flushDraft() }
        if (draftLatest?.isActive != true) draftLatest = scope.launch { delay(DRAFT_LATEST_MS); flushDraft() }
    }

    /**
     * Write the draft now, if the file has not got it: the panel closes, the app leaves the screen or ends, the microphone opens.
     * The job ends when the file has it (or the write failed); null = there is nothing to wait for.
     */
    @Synchronized fun flushDraft(): Job? {
        draftQuiet?.cancel(); draftLatest?.cancel()
        // a write under way is waited for as well
        if (!draftDirty.get()) return draftWriting
        return scope.launch(io) {
            // never over the stored draft before it is read
            loaded.join()
            draftWrites.withLock {
                if (!draftDirty.getAndSet(false)) return@withLock
                try {
                    queue.putDraft(written)
                } catch (e: IOException) {
                    FileLogger.error(TAG, "draft not written, once more in a while", e)
                    draftDirty.set(true)
                    retryDraftLater()
                }
            }
        }.also { draftWriting = it }
    }

    @Synchronized private fun retryDraftLater() {
        if (draftRetry?.isActive == true) return
        draftRetry = scope.launch { delay(RETRY_MS); draftRetry = null; flushDraft() }
    }

    private val lock = Any()
    private class Dictating(val capture: VoiceCapture, val lease: Microphone.Lease) {
        var heard = ""
        var question = false
        var before = ""
        var fromField = false
    }
    private var dictating: Dictating? = null

    /** Server clock minus this device's. */
    @Volatile private var clockAhead = 0L
    /** One submit at a time, in the order of the dictations. */
    private val submitting = Mutex()
    /** One reading of the state at a time, so an older one never replaces a newer. */
    private val reading = Mutex()
    /** Grows with every answer that changed what is shown; under [lock]. A reading that began before it is out of date. */
    private var changes = 0
    /** When the state was last asked for. */
    @Volatile private var stateAskedMs: Long? = null
    /** When a poll was last allowed to open a connection. */
    @Volatile private var pollConnectMs: Long? = null
    /** [clockAhead] was read from the server. */
    @Volatile private var clockKnown = false
    private var retry: Job? = null
    private var retries = 0
    private data class Action(val name: String, val id: String?, val change: VoiceChange?)
    private class Op(val id: String, val atMs: Long)
    /** Actions whose answer was lost: the same one again keeps its op, so the server does not do it twice. */
    private val lost = HashMap<Action, Op>()

    private val loaded: Job = scope.launch {
        val (dictations, deliveries) = withContext(io) { queue.dictations() to queue.deliveries() }
        val left = withContext(io) { queue.draft() }
        // killed between the two writes of Uložit: the dictation is stored, so the draft of it is done with
        if (left.isNotEmpty()) {
            if (dictations.any { it.text == left.trim() }) withContext(io) { queue.putDraft("") }
            // what was typed meanwhile stands after it
            else if (written.isEmpty()) written = left
            else draft = joinWritten(left, written)
        }
        _pending.update { now -> dictations + now.filter { n -> dictations.none { it.id == n.id } } }
        _sends.update { now -> deliveries.associate { it.item to it.state() } + now }
        // what was said before the app was killed goes by itself, whatever screen the user came back to
        if (dictations.isNotEmpty() && switchedOn()) retryLater()
    }

    // ── Dictating ──────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * The button, the tile and the shortcut: the way in used last. While a dictation runs, the same as [finish]; over the
     * open field nothing, unless the user speaks and there is nothing written to lose.
     */
    fun dictate(capture: VoiceCapture) {
        if (synchronized(lock) { dictating != null }) return finish()
        val now = _phase.value
        if (mode.text()) {
            if (now !is VoicePhase.Writing) write()
            return
        }
        if (now is VoicePhase.Writing) {
            if (draft.isBlank()) listen(capture, now.question)
            return
        }
        listen(capture, question = false)
    }

    /** "Diktovat", asked for by name: by voice, whatever was used last. */
    fun speak(capture: VoiceCapture) {
        if (synchronized(lock) { dictating != null }) return finish()
        listen(capture, question = false)
    }

    /** [before] = the written text the dictation goes on from; then a failure leaves the user in the field. */
    private fun listen(capture: VoiceCapture, question: Boolean, before: String = "", fromField: Boolean = false) {
        if (!switchedOn()) return
        // a question can also be typed
        fun failed(why: String) {
            _phase.value = if (question || fromField) VoicePhase.Writing(question, why) else VoicePhase.Problem(why)
        }
        capture.unavailable()?.let { failed(it); return }
        val lease = microphone.take(MicUser.ASSISTANT)
        if (lease == null) { failed(microphone.busyText()); return }
        val mine = Dictating(capture, lease).also { it.question = question; it.before = before; it.fromField = fromField }
        flushDraft()
        synchronized(lock) { dictating = mine; _phase.value = VoicePhase.Listening(question = question, before = before) }
        try {
            capture.start(object : VoiceCaptureListener {
                override fun onPartial(text: String) = synchronized(lock) {
                    if (dictating !== mine) return
                    mine.heard = text
                    // the microphone has really opened: speaking is the way in used last
                    if (text.isNotBlank()) mode.setText(false)
                    _phase.update { if (it is VoicePhase.Listening) it.copy(heard = text) else it }
                }
                override fun onOpen() = synchronized(lock) {
                    if (dictating !== mine) return
                    mode.setText(false)
                    _phase.update { if (it is VoicePhase.Listening) it.copy(open = true) else it }
                }
                override fun onFinishing() = finishing(mine)
                override fun onFinal(text: String) = ended(mine, text)
                override fun onError(message: String) = ended(mine, null, message)
            })
        } catch (e: Exception) {
            FileLogger.error(TAG, "dictation not started", e)
            ended(mine, null, "Diktování se nepodařilo spustit.")
            return
        }
        scope.launch { prepare() }
    }

    /**
     * What makes the end of a dictation faster, while the user speaks: the model gets loaded, and the server's clock is known before
     * something with an undo is saved. Nothing waits for it and a failure is not shown.
     */
    private suspend fun prepare() {
        if (_serverOff.value) return
        try {
            link.run(VoiceCommand.warm(), background = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.log(TAG, "model not warmed: ${e::class.simpleName}")
        }
        // the question entry is offered only once the server has said it can answer
        if (!clockKnown || wantsWiki()) readState()
    }

    /** The server has not named the wiki yet (no index, an older server): its state is read again, not too often. */
    private fun wantsWiki(): Boolean {
        val asked = stateAskedMs
        return _overview.value.let { it?.wiki != true || it.wikiUrl == null } && (asked == null || clock() - asked >= WIKI_AGAIN_MS)
    }

    /** End of speech: what was said is sorted. */
    fun finish() {
        val mine = synchronized(lock) { dictating } ?: return
        finishing(mine)
        mine.capture.finish()
    }

    /** Throw away the dictation under way. */
    fun cancel() {
        if (stopListening()) _phase.value = VoicePhase.Idle
    }

    /** The microphone is closed and what it heard is not used. False = it was not open. */
    private fun stopListening(): Boolean {
        val mine = synchronized(lock) { dictating.also { dictating = null } } ?: return false
        mine.lease.release()
        mine.capture.cancel()
        return true
    }

    private fun finishing(mine: Dictating) {
        synchronized(lock) {
            if (dictating !== mine) return
            _phase.update { if (it is VoicePhase.Listening) it.copy(finishing = true) else it }
        }
        // an engine may never answer: then the words shown so far are the dictation
        scope.launch {
            // one that still brings words is given time for the rest
            do { val before = mine.heard; delay(mine.capture.finishMs) } while (mine.heard != before)
            ended(mine, null)
        }
    }

    /** [text] null = the engine gave none: the last partial stands for it, so that nothing said is lost. */
    private fun ended(mine: Dictating, text: String?, error: String? = null) {
        synchronized(lock) {
            if (dictating !== mine) return
            dictating = null
            mine.lease.release()
        }
        if (text == null) mine.capture.cancel()
        val said = text?.takeIf { it.isNotBlank() && !cutShort(it, mine.heard) } ?: mine.heard
        if (said.isBlank()) {
            _phase.value = if (mine.question || mine.fromField) VoicePhase.Writing(mine.question, error ?: NOTHING_HEARD)
            else VoicePhase.Problem(error ?: NOTHING_HEARD)
            return
        }
        if (error != null) _notice.value = "$error Zpracuju, co jsem slyšel."
        mode.setText(false)
        val all = joinWritten(mine.before, said)
        when {
            mine.question -> ask(all, carried = mine.before.isNotBlank())
            mine.before.isNotBlank() -> save(all, written = mine.before)
            else -> submitText(said)
        }
    }

    /** The engine gave up on the last words the user has already seen: [final] is only the beginning of [heard]. */
    private fun cutShort(final: String, heard: String): Boolean {
        val start = final.trim().trimEnd('.', ',', '!', '?', '…', ' ')
        val all = heard.trim()
        return all.startsWith(start, ignoreCase = true) && all.drop(start.length).any { it.isLetterOrDigit() }
    }

    /** Close the card or the problem. What is on the card stays in the inbox. */
    fun dismiss() {
        flushDraft()
        _phase.update { if (it is VoicePhase.Listening) it else VoicePhase.Idle }
    }

    /** Show a dictation of the inbox on the card. */
    fun open(dictation: VoiceDictation) = _phase.update { if (it is VoicePhase.Listening) it else VoicePhase.Card(dictation) }

    // ── Questions for the wiki ─────────────────────────────────────────────────────────────────────────────────

    /** The dictation under way is a question; what was said so far is its beginning. */
    fun asQuestion() = synchronized(lock) {
        val mine = dictating ?: return
        mine.question = true
        _phase.update { if (it is VoicePhase.Listening) it.copy(question = true) else it }
    }

    /** "Nadiktovat" in the field: by voice again, going on from what is written. UI thread. */
    fun speakMore(capture: VoiceCapture) {
        if (synchronized(lock) { dictating != null }) return
        val question = (_phase.value as? VoicePhase.Writing)?.question == true
        listen(capture, question, before = draft, fromField = true)
    }

    /** "Další otázka": a new question, the way used last. UI thread. */
    fun askByVoice(capture: VoiceCapture) {
        // the words of an open note are the question
        val now = _phase.value
        if (mode.text() || now is VoicePhase.Writing && !now.question && draft.isNotBlank()) write(question = true)
        else listen(capture, question = true)
    }

    /**
     * The field instead of the voice: an open microphone is closed and what it heard is added to what is written. [typed]
     * = the field as a key has just left it. [asked] fills an empty field. The user chose to write, so the button opens the
     * field next time. Over the open field nothing. UI thread.
     */
    fun write(question: Boolean = false, typed: String? = null, asked: String? = null) {
        if (!switchedOn()) return
        val mine = synchronized(lock) { dictating }
        val open = _phase.value
        if (mine == null && open is VoicePhase.Writing) {
            // "Zeptat se wiki" asked for over the note: the same words, now as a question
            if (question && !open.question) { mode.setText(true); _phase.value = VoicePhase.Writing(true); scope.launch { prepare() } }
            return
        }
        if (mine != null) {
            val text = typed ?: joinWritten(mine.before, mine.heard)
            draft = if (mine.before == draft) text else joinWritten(draft, text)
        } else if (asked != null && draft.isBlank()) draft = asked
        val wasQuestion = mine?.question ?: question
        stopListening()
        mode.setText(true)
        _phase.value = VoicePhase.Writing(wasQuestion)
        // the wiki is offered once the server has said it can answer
        scope.launch { prepare() }
    }

    /** "Uložit" of the field: the ordinary way of a dictation, once. UI thread. */
    fun save() {
        if (_phase.value !is VoicePhase.Writing) return
        save(draft, written = draft)
    }

    private fun save(text: String, written: String) {
        if (text.isBlank() || written == saving) return
        val secret = secretIn(text)
        if (secret != null) {
            keepInField(text)
            return refuse(secretKept(secret))
        }
        saving = written
        submitText(text, written)
    }

    /** What does not go stays in the field, beside whatever else waited there. */
    private fun keepInField(text: String) {
        draft = if (text.startsWith(draft.trimEnd())) text else joinWritten(draft, text)
    }

    /** Back to the field with [why]; a question stays a question. */
    private fun refuse(why: String) {
        val now = _phase.value
        val question = (now as? VoicePhase.Writing)?.question ?: (now as? VoicePhase.Listening)?.question ?: false
        _phase.value = VoicePhase.Writing(question, why)
    }

    private fun secretKept(secret: String) =
        "Vypadá to jako klíč nebo přihlašovací kód (začíná „${secret.take(4)}…“). Neuložím ho a nikam ho nepošlu."

    /** One request: only a question being written or dictated is sent, so a second tap finds nothing to send. UI thread. */
    fun ask(text: String) = ask(text, carried = false)

    private fun ask(text: String, carried: Boolean) {
        val said = text.trim()
        if (said.isEmpty()) return
        val now = _phase.value
        if (now !is VoicePhase.Writing && !(now is VoicePhase.Listening && now.question)) return
        val secret = secretIn(said)
        val why = if (secret != null) secretKept(secret) else TOO_LONG.takeIf { said.length > MAX_QUESTION }
        if (why != null) {
            // a typed text is in the field already and stays as it is
            if (now !is VoicePhase.Writing) { stopListening(); keepInField(said) }
            return refuse(why)
        }
        stopListening()
        // until the server says it has it, it is not sent; another text that waits in the field is not thrown out for it
        if (now is VoicePhase.Writing || carried || draft.isBlank()) draft = said
        val asked = VoicePhase.Wiki(newId(), said)
        _phase.value = asked
        follow(asked)
    }

    /**
     * The same words once more, on the user's tap. With the same id only when the answer to `ask` got lost: the server does
     * not run that twice. After anything else (a failed answer, no answer in time) it has to be a new question.
     */
    fun askAgain() {
        val now = _phase.value as? VoicePhase.Wiki ?: return
        if (now.problem == null && now.ask?.state != VoiceAnswerState.FAILED) return
        val again = if (now.lost) now.copy(problem = null, lost = false) else VoicePhase.Wiki(newId(), now.text)
        if (!_phase.compareAndSet(now, again)) return
        if (draft.isBlank()) draft = again.text
        follow(again)
    }

    /** The documents, then the answer: asked for every [POLL_EVERY_MS], for [POLL_MS] at most and only while it is looked at. */
    private fun follow(q: VoicePhase.Wiki) {
        scope.launch {
            val reply = call(VoiceCommand.ask(q.id, q.text)) { o -> VoiceParse.ask(o, _overview.value?.wikiUrl)?.takeIf { it.id == q.id } }
            FileLogger.log(TAG, "ask ${q.id} (${q.text.length} chars): ${name(reply)}")
            val found = (reply as? VoiceReply.Ok)?.value
                ?: run { onQuestion(q.id) { it.copy(problem = why(reply), lost = unsure(reply)) }; return@launch }
            // not under the hands of someone who has gone back to change it
            if (draft == q.text && _phase.value !is VoicePhase.Writing) draft = ""
            if (!onQuestion(q.id) { it.copy(ask = found.linked(_overview.value?.wikiUrl)) } || found.state != VoiceAnswerState.FOUND) return@launch
            val ended = withTimeoutOrNull(POLL_MS) {
                var missed = false
                while (true) {
                    delay(POLL_EVERY_MS)
                    if ((_phase.value as? VoicePhase.Wiki)?.id != q.id) break
                    // a poll gives way to what else the app does; a missed one may have had no road at all, now and then it makes one
                    val connect = missed && pollConnectMs.let { it == null || clock() - it >= POLL_CONNECT_MS }
                    if (connect) pollConnectMs = clock()
                    val next = call(VoiceCommand.answer(q.id), background = true, mayConnect = connect) { o -> VoiceParse.ask(o, _overview.value?.wikiUrl)?.takeIf { it.id == q.id } }
                    missed = unsure(next)
                    if (missed) continue
                    val got = (next as? VoiceReply.Ok)?.value
                    onQuestion(q.id) { if (got != null) it.copy(ask = got.linked(_overview.value?.wikiUrl)) else it.copy(problem = why(next)) }
                    if (got == null || got.state != VoiceAnswerState.FOUND) break
                }
            }
            // the last answer may have come together with the limit
            if (ended == null) onQuestion(q.id) { if (it.ask?.state == VoiceAnswerState.FOUND) it.copy(problem = "Odpověď zatím nepřišla.") else it }
            FileLogger.log(TAG, "ask ${q.id}: ${(_phase.value as? VoicePhase.Wiki)?.takeIf { it.id == q.id }?.ask?.state ?: "closed"}")
        }
        // after the question, which does not wait for it: the links of the answer appear once the address is known
        if (wantsWiki()) scope.launch { readState() }
    }

    /** Only while the user still looks at that very question. */
    private fun onQuestion(id: String, change: (VoicePhase.Wiki) -> VoicePhase.Wiki): Boolean {
        while (true) {
            val now = _phase.value as? VoicePhase.Wiki ?: return false
            if (now.id != id) return false
            if (_phase.compareAndSet(now, change(now))) return true
        }
    }

    // ── Submitting ─────────────────────────────────────────────────────────────────────────────────────────────

    /** A dictation as text: onto the disk, then to the server. */
    fun submitText(text: String) = submitText(text, written = null)

    /** [written] = the draft this text is of: gone once the text is stored, unless it was changed meanwhile. */
    private fun submitText(text: String, written: String?) {
        val said = text.trim()
        if (said.isEmpty()) return
        val dictation = PendingDictation(newId(), said, clock())
        _phase.value = VoicePhase.Sorting(dictation.id, said)
        scope.launch {
            try {
                withContext(io) { queue.put(dictation) }
            } catch (e: IOException) {
                FileLogger.error(TAG, "dictation ${dictation.id} (${said.length} chars) not written", e)
                saving = null
                show(dictation.id, VoicePhase.Problem("Diktát nejde uložit do zařízení, neodeslal se.", said))
                return@launch
            }
            if (draft == written || draft.trim() == said) draft = ""
            saving = null
            _pending.update { it + dictation }
            submit(dictation)
        }
    }

    /** Send what waits on this device now, without the wait after a failure. */
    fun flush() { scope.launch { flushAll() } }

    /** The user wants a waiting dictation sorted now and looks on: how it ends is shown. */
    fun tryAgain(pendingId: String) {
        val d = _pending.value.firstOrNull { it.id == pendingId } ?: return dismiss()
        val sorting = VoicePhase.Sorting(d.id, d.text)
        _phase.update { if (it is VoicePhase.Listening) it else sorting }
        scope.launch {
            submit(d)
            // sent meanwhile by the retry in the background: its items are in the inbox
            _phase.compareAndSet(sorting, VoicePhase.Idle)
        }
    }

    /** Forget a dictation the server does not have (the user's own decision; it is nowhere else). */
    fun drop(pendingId: String) {
        _pending.update { list -> list.filter { it.id != pendingId } }
        scope.launch(io) { queue.remove(pendingId) }
    }

    /** [background] = the retry by itself, see [VoiceLink.run]. */
    private suspend fun flushAll(background: Boolean = false) {
        loaded.join()
        if (background && !switchedOn()) return
        for (d in _pending.value) if (!submit(d, background)) break
    }

    /** True = the server has it, or it will never take it: the next one may go. */
    private suspend fun submit(d: PendingDictation, background: Boolean = false): Boolean = submitting.withLock {
        if (_pending.value.none { it.id == d.id }) return true
        val reply = call(VoiceCommand.submit(d.id, d.text, d.atMs), background) { o -> VoiceParse.dictation(o)?.takeIf { it.id == d.id } }
        FileLogger.log(TAG, "dictation ${d.id} (${d.text.length} chars): ${name(reply)}")
        val got = (reply as? VoiceReply.Ok)?.value
        val problem = when {
            got == null -> why(reply)
            got.state == VoiceSort.OFF -> { _serverOff.value = true; SERVER_OFF }
            got.state == VoiceSort.BUSY -> "Server má teď plno, zkusím to za chvíli."
            else -> null
        }
        if (got == null || problem != null) {
            show(d.id, VoicePhase.Problem("$problem $KEPT", d.text, queued = true, id = d.id))
            val never = reply is VoiceReply.Refused && reply.error in NEVER
            if (!never && reply !is VoiceReply.Missing && got?.state != VoiceSort.OFF) retryLater()
            return never
        }
        _serverOff.value = false
        retries = 0
        // the answer names the id: the server has it on its disk
        withContext(io) { queue.remove(d.id) }
        _pending.update { list -> list.filter { it.id != d.id } }
        val shown = got.copy(text = got.text.ifEmpty { d.text })
        val saved = shown.holdsSaved()
        if (!show(d.id, VoicePhase.Card(shown))) refresh()
        else if (shown.items.isNotEmpty()) synchronized(lock) {
            changes++
            _overview.update { o -> o?.copy(inbox = listOf(shown) + o.inbox.filter { it.id != shown.id }) }
        }
        // the card does not put what was saved into the lists, and the home screen shows the lists
        if (saved && _phase.value is VoicePhase.Card) readSaved()
        true
    }

    private fun VoiceDictation.holdsSaved() = items.any { it.state == VoiceItemState.SAVED }

    private var savedRead: Job? = null

    /** One read of the state soon; what is saved until it starts is covered by it. */
    @Synchronized private fun readSaved() {
        if (savedRead != null) return
        savedRead = scope.launch {
            delay(SAVED_READ_MS)
            synchronized(this@VoiceAssistant) { savedRead = null }
            readState()
        }
    }

    /** Only while the user still looks at that very dictation. */
    private fun show(id: String, next: VoicePhase): Boolean {
        while (true) {
            val now = _phase.value
            if ((now as? VoicePhase.Sorting)?.id != id && (now as? VoicePhase.Problem)?.id != id) return false
            if (_phase.compareAndSet(now, next)) return true
        }
    }

    @Synchronized private fun retryLater() {
        if (retry?.isActive == true) return
        val wait = (RETRY_MS shl retries.coerceAtMost(5)).coerceAtMost(RETRY_MAX_MS)
        retries++
        retry = scope.launch { delay(wait); retry = null; flushAll(background = true) }
    }

    // ── What the server has ────────────────────────────────────────────────────────────────────────────────────

    /** Read the tasks, the inbox and the notes again, and submit what waits. True = read; not [quiet], a failure goes to [notice]. */
    fun refresh(quiet: Boolean = true): Deferred<Boolean> = scope.async {
        loaded.join()
        val read = readState(quiet)
        tellSent()
        if (read != null && read.enabled) flushAll()
        read != null
    }

    private suspend fun readState(quiet: Boolean = true): VoiceOverview? = reading.withLock {
        stateAskedMs = clock()
        repeat(READS) { n ->
            val before = synchronized(lock) { changes }
            val asked = clock()
            val reply = call(VoiceCommand.state(), read = VoiceParse::overview)
            val o = (reply as? VoiceReply.Ok)?.value ?: run { if (!quiet) _notice.value = why(reply); return null }
            o.nowMs?.let { clockAhead = it - (asked + clock()) / 2; clockKnown = true }
            synchronized(lock) {
                // an action answered meanwhile: this picture may be from before it, and would bring back what the user has just settled
                if (changes == before || n == READS - 1) {
                    _overview.value = o
                    _serverOff.value = !o.enabled
                    _phase.update { p ->
                        when (p) {
                            is VoicePhase.Card -> o.inbox.firstOrNull { it.id == p.dictation.id }?.let { VoicePhase.Card(it) } ?: p
                            is VoicePhase.Wiki -> p.copy(ask = p.ask?.linked(o.wikiUrl))
                            else -> p
                        }
                    }
                    return o
                }
            }
        }
        null
    }

    /** How long "Vrátit" of [item] still works, 0 = not any more. */
    fun undoLeftMs(item: VoiceItem): Long =
        if (item.state != VoiceItemState.SAVED) 0
        else ((item.undoUntilMs ?: 0) - clock() - clockAhead).coerceIn(0, UNDO_MS)

    // ── Decisions about an item ────────────────────────────────────────────────────────────────────────────────

    fun undo(item: VoiceItem): Deferred<Boolean> = act("undo", item.id)

    /** Another kind, text, time or session; the server saves the item once it lacks nothing. */
    fun change(item: VoiceItem, change: VoiceChange): Deferred<Boolean> = unlessSending(item) { act("change", item.id, change) }

    fun discard(item: VoiceItem): Deferred<Boolean> = unlessSending(item) { act("discard", item.id) }

    private fun unlessSending(item: VoiceItem, action: () -> Deferred<Boolean>): Deferred<Boolean> =
        if (_sends.value[item.id] != VoiceSendState.Sending) action() else scope.async { _notice.value = "Zrovna se odesílá."; false }

    /** An `open` item was opened. */
    fun opened(item: VoiceItem): Deferred<Boolean> = act("sent", item.id)

    /** Ask the model again about a dictation it did not sort. */
    fun sortAgain(dictationId: String): Deferred<Boolean> = act("retry", dictationId)

    /**
     * "Odeslat" of [item] exactly as the user sees it: another text or target than the one known here is refused. The server
     * is asked first whether the item still waits, another device may have sent it. One tap = one send; [again] is the user's
     * own word after [VoiceSendState.Unknown].
     */
    fun send(item: VoiceItem, again: Boolean = false): Deferred<VoiceSendState> = scope.async {
        loaded.join()
        val before = synchronized(lock) {
            val now = _sends.value[item.id]
            if (now == VoiceSendState.Sending || now == VoiceSendState.Sent || now.mayBeThere() && !again) return@async now
            _sends.update { it + (item.id to VoiceSendState.Sending) }
            now
        }
        // a refusal now says nothing about an earlier try that may have gone in
        fun refused(message: String) = if (before.mayBeThere()) { _notice.value = message; before } else VoiceSendState.Refused(message)
        val after = try {
            sendOnce(item, again, ::refused)
        } catch (e: Throwable) {
            _sends.update { it + (item.id to VoiceSendState.Unknown) }
            throw e
        }
        _sends.update { it + (item.id to after) }
        if (after == VoiceSendState.Sent) tellSent()
        after
    }

    private suspend fun sendOnce(item: VoiceItem, again: Boolean, refused: (String) -> VoiceSendState): VoiceSendState {
        if (!switchedOn()) return refused("Hlasový asistent je vypnutý, neposláno.")
        val known = readState() ?: return refused("Server neodpověděl, neposláno.")
        if (!known.enabled) return refused("$SERVER_OFF Neposláno.")
        val there = known.inbox.firstNotNullOfOrNull { d -> d.items.firstOrNull { it.id == item.id } }
            ?: return refused("Tahle položka už na serveru nečeká, neposláno.")
        if (there.kind != item.kind || there.text != item.text || there.session != item.session) {
            return refused("Položka se mezitím změnila, neposláno. Podívej se na ni znovu.")
        }
        if (!there.sendable) return refused(if (there.needs != null) "Vyber nejdřív session, neposláno." else "Tahle položka už je vyřízená, neposláno.")
        return deliver(VoiceDelivery(item.id, newId(), clock()), item.text.length, refused) {
            val once = ReplyGuard.Once(item.id, again)
            if (item.kind == VoiceKind.JARVIS) link.toJarvis(item.text, once) else link.toSession(item.session!!, item.text, once)
        }
    }

    /** One [type] of the text, with a [record] on the disk before it: a killed app must not think that nothing went. */
    private suspend fun deliver(
        record: VoiceDelivery, chars: Int, refused: (String) -> VoiceSendState, type: suspend () -> VoiceSendResult,
    ): VoiceSendState = withContext(NonCancellable) {
        try {
            withContext(io) { queue.put(record) }
        } catch (e: IOException) {
            FileLogger.error(TAG, "delivery of ${record.item} not written", e)
            return@withContext refused("Do zařízení nejde zapisovat, neposláno.")
        }
        val result = try {
            type()
        } catch (e: Exception) {
            FileLogger.error(TAG, "delivery of ${record.item} broke off", e)
            VoiceSendResult.Unknown
        }
        FileLogger.log(TAG, "item ${record.item} ($chars chars): ${result::class.simpleName}")
        when (result) {
            VoiceSendResult.Sent -> { keep(record.copy(sent = true)); VoiceSendState.Sent }
            VoiceSendResult.Typed -> { keep(record.copy(typed = true)); VoiceSendState.Typed }
            VoiceSendResult.Unknown -> VoiceSendState.Unknown
            is VoiceSendResult.Refused -> refused(result.message).let { if (it is VoiceSendState.Refused) it.copy(draft = result.draft) else it }.also {
                // an earlier try that may have gone in stays on record
                if (it is VoiceSendState.Refused) withContext(io) { queue.removeDelivery(record.item) }
            }
        }
    }

    /**
     * "Předat session": [text] of [todo] into [session], once for one tap; the todo itself stays as it is. How it went is
     * also in [sends] under [handOffKey]: one that may be there already goes again only with [again], also after a restart.
     */
    fun handOff(todo: VoiceTodo, session: String, text: String, again: Boolean = false): Deferred<VoiceSendState> = scope.async {
        loaded.join()
        val key = handOffKey(todo.id)
        val before = synchronized(lock) {
            val now = _sends.value[key]
            if (now == VoiceSendState.Sending || now.mayBeThere() && !again) return@async now
            _sends.update { it + (key to VoiceSendState.Sending) }
            now
        }
        fun refused(message: String) = if (before.mayBeThere()) { _notice.value = message; before } else VoiceSendState.Refused(message)
        val after = try {
            val known = if (switchedOn()) readState() else null
            when {
                !switchedOn() -> refused("Hlasový asistent je vypnutý, neposláno.")
                known == null -> refused("Server neodpověděl, neposláno.")
                !known.enabled -> refused("$SERVER_OFF Neposláno.")
                known.todos.none { it.id == todo.id && !it.done } -> refused("Tenhle úkol už není otevřený, neposláno.")
                // nothing to tell the server: it knows no hand-over, the record is for this device
                else -> VoiceDelivery(key, newId(), clock(), told = true).let { d ->
                    // the same todo may be handed over again on purpose: the claim is this tap's own
                    deliver(d, text.length, ::refused) { link.toSession(session, text, ReplyGuard.Once("handoff-${d.op}")) }
                }
            }
        } catch (e: Throwable) {
            _sends.update { it + (key to VoiceSendState.Unknown) }
            throw e
        }
        _sends.update { it + (key to after) }
        after
    }

    /** The user looked: the text of an [VoiceSendState.Unknown] item is in the session, or he has sent a [VoiceSendState.Typed] one there. */
    fun markSent(item: VoiceItem) {
        if (!_sends.value[item.id].mayBeThere()) return
        _sends.update { it + (item.id to VoiceSendState.Sent) }
        scope.launch {
            val old = withContext(io) { queue.deliveries() }.firstOrNull { it.item == item.id }
            keep((old ?: VoiceDelivery(item.id, newId(), clock())).copy(sent = true, typed = false))
            tellSent()
        }
    }

    private fun VoiceDelivery.state(): VoiceSendState = if (sent) VoiceSendState.Sent else if (typed) VoiceSendState.Typed else VoiceSendState.Unknown

    /** A write that fails leaves "nobody knows" on the disk: after a restart the user is asked, nothing goes by itself. */
    private suspend fun keep(delivery: VoiceDelivery) = withContext(io) {
        try { queue.put(delivery) } catch (e: IOException) { FileLogger.error(TAG, "delivery of ${delivery.item} not updated", e) }
    }

    /** Tells the server which items this device sent, until it has heard; forgets those it no longer keeps waiting. */
    private suspend fun tellSent() {
        for (d in withContext(io) { queue.deliveries() }) {
            if (_sends.value[d.item] == VoiceSendState.Sending) continue
            val waits = _overview.value?.inbox.orEmpty().any { x -> x.items.any { it.id == d.item && it.state == VoiceItemState.WAITING } }
            if (d.sent && !d.told) {
                val reply = call(VoiceCommand.act(d.op, "sent", d.item), read = VoiceParse::changed)
                if (reply is VoiceReply.Ok) { merge(reply.value); keep(d.copy(told = true)) }
            } else if (!waits && _overview.value != null && clock() - d.atMs > KEEP_MS) {
                withContext(io) { queue.removeDelivery(d.item) }
            }
        }
    }

    // ── Tasks, reminders and notes ─────────────────────────────────────────────────────────────────────────────

    /** By hand; [kind] is a todo, a reminder or a note. */
    fun add(kind: VoiceKind, text: String, whenMs: Long? = null, allDay: Boolean = false): Deferred<Boolean> {
        require(kind == VoiceKind.TODO || kind == VoiceKind.REMINDER || kind == VoiceKind.NOTE) { "not added by hand: $kind" }
        return act("add", null, VoiceChange(kind, text, whenMs, allDay), reread = true)
    }

    fun done(todo: VoiceTodo): Deferred<Boolean> = act("done", todo.id)
    fun reopen(todo: VoiceTodo): Deferred<Boolean> = act("reopen", todo.id)

    /** [id] of a todo or a reminder; [whenMs] null = without a date. */
    fun edit(id: String, text: String, whenMs: Long?, allDay: Boolean): Deferred<Boolean> =
        act("edit", id, VoiceChange(text = text, whenMs = whenMs, allDay = allDay, clearWhen = whenMs == null), reread = true)

    /** [id] of a todo, a reminder or a note that is not in the wiki yet. */
    fun delete(id: String): Deferred<Boolean> = act("delete", id, reread = true)

    // ── The way to the server ──────────────────────────────────────────────────────────────────────────────────

    private fun act(action: String, id: String?, change: VoiceChange? = null, reread: Boolean = false): Deferred<Boolean> = scope.async {
        val what = Action(action, id, change)
        val op = synchronized(lost) {
            lost.values.removeAll { clock() - it.atMs > LOST_MS }
            lost[what]?.id
        } ?: newId()
        if (id != null) _busy.update { it + id }
        try {
            val command = VoiceCommand.act(op, action, id, change)
            var reply = call(command, read = VoiceParse::changed)
            if (reply is VoiceReply.NoAnswer) reply = call(command, read = VoiceParse::changed)
            FileLogger.log(TAG, "$action ${id ?: "new"}: ${name(reply)}")
            synchronized(lost) {
                if (unsure(reply)) lost.getOrPut(what) { Op(op, clock()) }
                // what comes after an answered action is a new one, also when it is called the same (done, reopen, done)
                else lost.keys.removeAll { if (id == null) it == what else it.id == id }
            }
            if (reply !is VoiceReply.Ok) { _notice.value = why(reply); return@async false }
            merge(reply.value)
            if (action == "discard" && id != null) {
                withContext(io) { queue.removeDelivery(id) }
                _sends.update { it - id }
            }
            if (reread || reply.value == VoiceChanged()) readState()
            else if (action == "undo" || reply.value.item?.state == VoiceItemState.SAVED || reply.value.dictation?.holdsSaved() == true) readSaved()
            true
        } finally {
            if (id != null) _busy.update { it - id }
        }
    }

    /** What an action changed goes into the card and the lists at once. */
    private fun merge(c: VoiceChanged) = synchronized(lock) {
        changes++
        fun VoiceDictation.with(): VoiceDictation = when {
            c.dictation?.id == id -> c.dictation.copy(text = c.dictation.text.ifEmpty { text }, atMs = c.dictation.atMs ?: atMs)
            c.item != null -> copy(items = items.map { if (it.id == c.item.id) c.item else it })
            else -> this
        }
        _phase.update { if (it is VoicePhase.Card) VoicePhase.Card(it.dictation.with()) else it }
        _overview.update { o ->
            o?.copy(
                inbox = o.inbox.map { it.with() },
                todos = o.todos.mapNotNull { if (it.id == c.todo?.id) c.todo.takeIf { t -> !t.deleted } else it },
                reminders = o.reminders.mapNotNull { if (it.id == c.reminder?.id) c.reminder.takeIf { r -> r.open } else it },
            )
        }
    }

    private suspend fun <T : Any> call(
        command: VoiceCommand, background: Boolean = false, mayConnect: Boolean = false, read: (kotlinx.serialization.json.JsonObject) -> T?,
    ): VoiceReply<T> = try {
        when (val ran = link.run(command, background, mayConnect)) {
            VoiceExec.NoServer -> VoiceReply.NoServer
            is VoiceExec.Ran -> VoiceParse.reply(ran.stdout, read)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        FileLogger.error(TAG, "$command failed", e)
        VoiceReply.NoAnswer
    }

    /** It may have been done all the same. */
    private fun unsure(reply: VoiceReply<*>) = reply is VoiceReply.NoAnswer || reply is VoiceReply.Refused && reply.error == "internal"

    private fun why(reply: VoiceReply<*>): String = when (reply) {
        is VoiceReply.Refused -> reply.message
        VoiceReply.Missing -> "Na serveru chybí cr-voice."
        VoiceReply.NoServer -> "Není připojený server s Jarvisem."
        else -> "Server neodpověděl."
    }

    private fun name(reply: VoiceReply<*>): String = when (reply) {
        is VoiceReply.Ok -> ((reply.value as? VoiceDictation)?.let { "${it.state}, ${it.items.size} items" } ?: "ok")
        is VoiceReply.Refused -> "refused"
        else -> reply.toString()
    }

    companion object {
        /** [handOff] of this todo in [sends]. */
        fun handOffKey(todoId: String) = "handoff-$todoId"

        private const val TAG = "VoiceAssistant"
        internal const val SAVED_READ_MS = 500L
        private const val NOTHING_HEARD = "Nic jsem neslyšel."
        private const val TOO_LONG = "Na otázku pro wiki je to moc dlouhé, vejde se 2000 znaků. Uložit to jde celé."
        private const val SERVER_OFF = "Hlasový asistent je na serveru vypnutý."
        private const val KEPT = "Diktát zůstal uložený v zařízení."
        /** Refusals of a dictation that asking again cannot change. */
        private val NEVER = setOf("bad-request", "too-long")
        private const val UNDO_MS = 10_000L
        /** So many times the state is read when actions keep coming in between. */
        private const val READS = 3
        internal const val POLL_EVERY_MS = 2_000L
        internal const val POLL_MS = 60_000L
        private const val POLL_CONNECT_MS = 15_000L
        private const val DRAFT_QUIET_MS = 800L
        private const val DRAFT_LATEST_MS = 3_000L
        /** A server that cannot answer from the wiki is asked about it again after this long. */
        private const val WIKI_AGAIN_MS = 5 * 60_000L
        /** Far more than anybody asks; the exec and the server have their limits. */
        private const val MAX_QUESTION = 2_000
        internal const val RETRY_MS = 15_000L
        internal const val RETRY_MAX_MS = 5 * 60_000L
        private const val LOST_MS = 10 * 60_000L
        /** A delivery is remembered at least this long, so another device's old list cannot bring its item back. */
        private const val KEEP_MS = 24 * 3_600_000L
    }
}
