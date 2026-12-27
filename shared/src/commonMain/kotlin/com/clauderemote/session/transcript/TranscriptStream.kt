package com.clauderemote.session.transcript

import com.clauderemote.connection.SshSessionHelper
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import com.clauderemote.session.service.PollSkipLog
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Streams a Claude Code transcript file (`~/.claude/projects/<enc>/<uuid>.jsonl`)
 * by POLLING it over SSH with a one-shot incremental `tail` every few seconds,
 * parsing new lines and exposing the accumulated entries via a [StateFlow].
 *
 * Polling (a short exec that completes, read with readText) rather than a
 * long-lived `tail -F` channel: the latter did not deliver stdout on the
 * desktop JVM (hung at "reading…"), while the one-shot exec+readText pattern is
 * the same one readRealSessionId uses and works on every platform.
 *
 * One instance per active session; [start] restarts it against a new UUID when
 * the Claude Code session id rotates (/clear, /resume).
 */
class TranscriptStream(
    private val server: SshServer,
    private val cwd: String,
    private val parentScope: CoroutineScope,
    /**
     * The session's live MAIN terminal SSH session, if connected. The poll runs
     * a one-shot exec on it (no extra connection) — the SAME proven pattern as
     * readRealSessionId/fetchSessionsFromServer, which work on both Android and
     * the desktop JVM. (A long-lived `tail -F` + readLine loop did NOT deliver
     * stdout on the desktop JVM — it hung at "reading…".) Null ⇒ no live main
     * connection, so we fall back to a short-lived dedicated session per poll.
     */
    private val liveSession: () -> com.jcraft.jsch.Session? = { null },
    /**
     * True when the app is backgrounded. While backgrounded the poll cadence
     * drops from [POLL_MS] (3s) to [BG_POLL_MS] (30s): a backgrounded session
     * the user isn't looking at doesn't need a 3s SSH exec per session, and at
     * ~13 sessions that 3s poll was the single biggest battery/radio drain.
     */
    private val isBackground: () -> Boolean = { false },
    /**
     * True when this session is the ACTIVE tab. Only the visible transcript
     * needs the 3 s cadence; the other N−1 sessions drop to
     * [INACTIVE_POLL_MS] (15 s) even in the foreground — at 21 sessions that
     * cuts ~420 exec opens/min to ~100. Safe for notifications: the Stop-hook
     * path forces an immediate [pollNow] before firing, so the body never
     * depends on the periodic cadence.
     */
    private val isActiveTab: () -> Boolean = { true },
    /**
     * True while the per-server stream daemon is pushing this transcript's
     * deltas over its single channel (see SessionOrchestrator's streamd).
     * The poll loop then stretches to [DAEMON_SAFETY_POLL_MS] — a pure
     * offset-integrity backstop — instead of doing the transport work itself.
     */
    private val daemonActive: () -> Boolean = { false },
    /**
     * True when exec routing is active for this server: polls then go through the
     * server's exec transport (see [SshSessionHelper.withSession]) and NEVER open a
     * connection of their own — a tick that finds no live transport is skipped, the
     * next one retries. False = today's behaviour (tab session, else a fresh
     * short-lived connection).
     */
    private val viaExec: () -> Boolean = { false },
    /**
     * The channel budget of the tab's own transport. A poll on the tab's own session (exec routing on and the exec
     * transport not up, or exec routing off: the kill switch, a legacy server) takes one channel there, counted against
     * the transport and refused when the shells leave no room (`MaxSessions`): null = skip the tick. The token is given
     * back however the poll ends.
     */
    private val tabChannels: com.clauderemote.session.service.TabChannels = com.clauderemote.session.service.TabChannels.UNCOUNTED,
) {
    private val _entries = MutableStateFlow<List<TranscriptEntry>>(emptyList())
    val entries: StateFlow<List<TranscriptEntry>> = _entries.asStateFlow()

    // Context size (tokens) of the latest assistant message. The orchestrator
    // turns this into the ctx-window % — derived from the transcript we already
    // stream rather than scraping the TUI statusline. Null until a message with
    // usage arrives.
    private val _contextTokens = MutableStateFlow<Long?>(null)
    val contextTokens: StateFlow<Long?> = _contextTokens.asStateFlow()

    // Human-readable diagnostic for the "Waiting for transcript…" state: what
    // the tail is doing / why it hasn't produced data yet. Also carries a
    // TRANSIENT failure note once entries exist — a poll/stream that starts
    // failing mid-conversation used to be completely invisible (the flag was
    // only ever written while the entry list was empty), so a session could sit
    // minutes behind with the UI looking perfectly healthy. Cleared by the next
    // successful poll.
    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status.asStateFlow()

    // Not null once we know the conversation shown is NOT the whole conversation:
    // either the first poll came back with a full `tail -n INITIAL_LINES`
    // backlog (so older lines exist in the file we never read), or
    // the head was cut at the entry limit. The UI renders a marker
    // from this — silently starting mid-conversation is the thing to avoid —
    // and a tap on it loads the part before (HistoryLoader).
    private val _history = MutableStateFlow<HistoryPhase?>(null)
    val history: StateFlow<HistoryPhase?> = _history.asStateFlow()
    /** Somebody has this chat on the screen: only the UI collects [history]. */
    val shown: Boolean get() = _history.subscriptionCount.value > 0
    // The rest of the bookkeeping of loaded history, under [pollMutex].
    @Volatile private var cursor = HistoryCursor()
    // How far the current file is known to reach. Unlike [byteOffset] it survives a restart of the tail.
    private var fileEnd = 0L
    // How many entries at the head were loaded on the user's wish: those are what can be let go again.
    @Volatile private var loadedCount = 0
    // Entries held before the head is cut; more than MAX_ENTRIES only after older ones were loaded.
    @Volatile private var limit = MAX_ENTRIES
    // The load that runs, by identity. Its own lock: a tap must not wait for a poll.
    private var loading: Any? = null
    private val loadingLock = Any()

    private val supervisor = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + supervisor)
    private var streamJob: Job? = null
    // @Volatile: read by pushLines (daemon reader coroutine) and
    // currentOffset() outside the start()/stop() monitor.
    @Volatile private var currentUuid: String? = null
    // Persistent dedup set so appending a line is O(1) instead of rebuilding a
    // HashSet of every retained entry on each line. Single-writer: only the
    // active tail coroutine touches it, and start() cancel-and-joins the
    // previous tail before the next one runs, so no locking is needed.
    private val seenIds = HashSet<String>()
    // Pairs a queued prompt with its `user` twin across batches: the two are
    // written a turn apart and streamd pushes every second, so in the live path
    // they rarely share one. Belongs to the file, like [seenIds].
    private var twins = PromptTwins()
    // How many bytes of the .jsonl we've already consumed. Shared between the
    // steady tail loop, pollNow() and pushLines(); all advance it under
    // [pollMutex] so no path double-reads or races the offset. @Volatile only
    // for the approximate read in [currentOffset].
    @Volatile private var byteOffset = 0L
    // Which UUID [byteOffset] belongs to. During a rotation (/clear, /resume)
    // currentUuid is already the NEW uuid while byteOffset still counts the
    // OLD file until runTail's reset runs — handing that stale offset to the
    // stream daemon made it skip the new file's head (permanent gap on
    // /resume into a larger conversation). Seeded under the same lock as the
    // reset and the wipe of the old conversation's entries.
    @Volatile private var offsetUuid: String? = null
    // When the stream daemon last delivered a batch for THIS session (epoch ms,
    // 0 = never). daemonActive() is per-SERVER but gates a per-SESSION poll
    // cadence, so a single watch that never took (lost control line, daemon
    // restarted mid-registration) degraded just that session to the 60 s
    // backstop with nothing to show for it. Paired with [daemonMisses] below.
    @Volatile private var lastPushAt = 0L
    // Consecutive safety polls that found new bytes the daemon should already
    // have pushed. Two in a row ⇒ stop trusting the daemon for this session and
    // go back to the normal cadence until a poll comes up clean again.
    @Volatile private var daemonMisses = 0
    // Serializes pollOnce() + byteOffset updates between the steady loop and
    // pollNow(). Without it a Stop-hook-triggered pollNow() could run a second
    // pollOnce concurrently with the loop, both advancing byteOffset and losing
    // appended bytes.
    private val pollMutex = Mutex()
    // Ends runTail's wait early: a pushed batch was dropped, so the bytes are
    // only in the file and nobody else will read them. Conflated — a burst of
    // dropped batches is one poll.
    private val pollWanted = Channel<Unit>(Channel.CONFLATED)
    // Set once stop() has been called. start() is invoked outside transcriptLock
    // by the orchestrator, so it can race a concurrent disconnectSession() that
    // stops + removes this stream. Without this flag a late start() would
    // resurrect a tail -F on a torn-down session and leak the SSH channel.
    private var closed = false

    @Synchronized
    fun start(claudeSessionUuid: String) {
        if (closed) return
        if (currentUuid == claudeSessionUuid && streamJob?.isActive == true) return
        val uuidChanged = currentUuid != claudeSessionUuid
        currentUuid = claudeSessionUuid
        // Cancel-and-join the previous tail in a new coroutine so the new one
        // never appends concurrently with the old one. Capture the old job
        // locally before reassignment.
        val previous = streamJob
        streamJob = scope.launch {
            previous?.cancelAndJoin()
            // Only wipe accumulated entries when the UUID actually changed
            // (i.e. the user /resume'd or /clear'd into a different JSONL).
            // Restarting the same UUID (e.g. SSH reconnect after a network
            // blip) must NOT reset entries: the dedup guard in the update
            // lambda already prevents duplicates, and blanking the list here
            // would cause a visible "flash to empty" every time the SSH
            // channel drops and reconnects.
            // Under pollMutex: pushLines (daemon reader) appends concurrently
            // with this coroutine — the wipe must not interleave with an
            // in-flight append or seenIds and _entries drift apart.
            // The offset is reset under the same lock: a poll that got in
            // between the two would read the new file from the old one's offset
            // and show its end before its beginning.
            // A fresh tail resumes from the top of the file; the poll command
            // echoes where it ended as `__OFFSET__<n>` so we resume from exactly
            // there next time — only NEW bytes are sent over the wire after the
            // initial backlog (keeps idle traffic tiny).
            pollMutex.withLock {
                if (uuidChanged) {
                    _entries.value = emptyList()
                    seenIds.clear()
                    twins = PromptTwins()
                    _contextTokens.value = null
                    _status.value = null
                    fileEnd = 0L
                    loadedCount = 0
                    limit = MAX_ENTRIES
                    moveCursor(HistoryCursor(), phase = null)
                }
                byteOffset = 0L
                offsetUuid = claudeSessionUuid
                lastPushAt = 0L
                daemonMisses = 0
            }
            runTail(claudeSessionUuid)
        }
    }

    suspend fun stop() {
        synchronized(this) { closed = true }
        streamJob?.cancelAndJoin()
        streamJob = null
        currentUuid = null
        // The scope's own job hangs off the parent's until it is cancelled.
        supervisor.cancel()
    }

    /** Asks for one poll soon (at most one per [WANTED_POLL_MIN_MS]) instead of at the end of the current wait. Never blocks. */
    fun requestPoll() { pollWanted.trySend(Unit) }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun runTail(uuid: String) {
        var attempt = 0
        var skips = 0 // ticks in a row that found no way to read
        // A (re)started tail has not polled yet: it must not keep saying "connected" from the previous link.
        if (_status.value == NO_DATA_YET) _status.value = null
        while (scope.isActive) {
            attempt++
            pollWanted.tryReceive() // this poll answers whatever was asked for so far
            val startedAt = System.currentTimeMillis()
            try {
                // Once a poll succeeded the note stays put: flipping it to "connecting…"/"reading…" and back on every
                // tick recomposed the side panel ~1.4×/s on an idle desktop window (2026-12-03, every frame is a full
                // XWayland redraw). After an error the note says "retry…", and the next tick may say "connecting…".
                if (_entries.value.isEmpty() && _status.value != NO_DATA_YET) _status.value = "connecting…"
                val read = doPoll(uuid, periodic = true)
                attempt = 0
                skips = if (read) 0 else skips + 1
                // C1 (review C1-1 adv 6): a skipped tick (no permit, no room, no link) polled nothing — the status stays
                // (it must not say "connected" for a link it never used)
                // A poll that succeeded clears any transient failure note; with
                // no entries yet, keep explaining why the view is still empty.
                if (read) _status.value = if (_entries.value.isEmpty()) {
                    // Connected & polled fine, but nothing parseable yet (no
                    // transcript written, or wrong folder/uuid).
                    NO_DATA_YET
                } else null
            } catch (t: Throwable) {
                val msg = t.message?.take(80) ?: t::class.simpleName ?: "unknown error"
                FileLogger.log(TAG, "transcript poll error (attempt $attempt): ${t.message}")
                // Surface the failure even mid-conversation: the user was
                // otherwise shown a healthy-looking, silently frozen chat.
                _status.value = if (_entries.value.isEmpty()) "retry $attempt — $msg"
                else "reconnecting — $msg"
            }
            if (!scope.isActive) break
            // Steady poll cadence; back off only after errors. With a live
            // stream daemon the poll is only an offset-integrity backstop —
            // deltas arrive pushed, in background too. But only while THIS
            // session's watch is demonstrably delivering (see daemonMisses).
            val wait = when {
                attempt > 0 -> (1_000L * attempt).coerceAtMost(10_000L)
                // Read nothing: try again soon, whatever asked for this poll is
                // still unanswered. In the background less and less often — a
                // phone without a network has every session here.
                skips > 0 -> if (isBackground()) (SKIPPED_RETRY_MS * skips).coerceAtMost(BG_POLL_MS) else SKIPPED_RETRY_MS
                // Nothing to show yet: look often only for somebody who is
                // looking. Not the daemon's cadence — it pushes only past a
                // loaded backlog.
                _entries.value.isEmpty() && !isBackground() && isActiveTab() -> 1_500L
                _entries.value.isEmpty() -> if (isBackground()) BG_POLL_MS else INACTIVE_POLL_MS
                daemonActive() && StreamOffsetPolicy.daemonTrusted(daemonMisses) -> DAEMON_SAFETY_POLL_MS
                isBackground() -> BG_POLL_MS
                !isActiveTab() -> INACTIVE_POLL_MS
                else -> POLL_MS
            }
            if (attempt > 0) {
                delay(wait)
            } else if (select { pollWanted.onReceive { true }; onTimeout(wait) { false } }) {
                delay(WANTED_POLL_MIN_MS - (System.currentTimeMillis() - startedAt))
            }
        }
    }

    /**
     * Run one incremental poll under [pollMutex] (advancing the shared
     * [byteOffset]), parse the new lines and append them. Shared by the steady
     * [runTail] loop and [pollNow] so the two never issue overlapping reads.
     * False = the tick was skipped (no permit, no room, no link) and read
     * nothing, so it says nothing about the link or the file either.
     */
    private suspend fun doPoll(uuid: String, periodic: Boolean = false): Boolean = pollMutex.withLock {
        // The session rotated while this poll waited: the offset is not this file's (or not yet), the new tail polls itself.
        if (uuid != currentUuid || uuid != offsetUuid) return@withLock false
        val safeFolder = TranscriptReadCommand.quoted(cwd)
        val safeUuid = TranscriptReadCommand.quoted(uuid)
        // Prefer the main connection (no extra SSH connection, no handshake per
        // poll); fall back to a short-lived dedicated session only when the tab
        // has no live main connection.
        val shared = liveSession()?.takeIf { it.isConnected }
        val (lines, count, newOffset, backlog, cut) = if (viaExec()) {
            // Exec routing: exec transport (permit) → pooled transport → the tab's own
            // session → skip the tick. Never a fresh handshake of our own.
            try {
                SshSessionHelper.withSession(server, timeout = 15_000, allowFresh = false, periodic = periodic) { sess ->
                    pollOnce(sess, safeFolder, safeUuid, byteOffset)
                }
            } catch (e: ExecUnavailable) {
                // C1 priority class: a tick without a poll permit is skipped quietly (no error, no backoff); pollNow
                // (the Stop path) is not periodic and waits for its permit like any interactive caller
                if (periodic && e.reason == ExecUnavailableReason.GATE_TIMEOUT) { PollSkipLog.skipped(server.id, PollSkipLog.TRANSCRIPT); return@withLock false }
                if (e.reason != ExecUnavailableReason.NOT_UP) throw e
                if (shared == null) return@withLock false
                val ch = tabChannels.reserve(shared) ?: run { tabChannels.skipped(SKIP_SOURCE); return@withLock false }
                try {
                    pollOnce(shared, safeFolder, safeUuid, byteOffset)
                } finally {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { ch.release() }
                }
            }
        } else if (shared != null) {
            // Exec routing off (kill switch, legacy server): the tab's own session, counted where the shells are packed.
            val ch = tabChannels.reserve(shared) ?: run { tabChannels.skipped(SKIP_SOURCE); return@withLock false }
            try {
                pollOnce(shared, safeFolder, safeUuid, byteOffset)
            } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { ch.release() }
            }
        } else {
            // No live session of the tab. With the pool on, a fresh connection per poll would be a handshake outside the
            // pool's limits (50 tabs x one poll after a network loss): skip the tick instead. Pool off: as before.
            try {
                SshSessionHelper.withSession(server, timeout = 15_000, allowFresh = !CommFlags.effectiveFor(server.id).pool, periodic = periodic) { sess ->
                    pollOnce(sess, safeFolder, safeUuid, byteOffset)
                }
            } catch (e: ExecUnavailable) {
                if (periodic && e.reason == ExecUnavailableReason.GATE_TIMEOUT) { PollSkipLog.skipped(server.id, PollSkipLog.TRANSCRIPT); return@withLock false }
                if (e.reason != ExecUnavailableReason.NOT_UP) throw e
                tabChannels.skipped(SKIP_SOURCE)
                return@withLock false
            }
        }
        // The poll asks for INITIAL_LINES + 1: getting more than we keep is
        // proof that older history exists, where `>= INITIAL_LINES` would also
        // have fired on a complete file of exactly that length and told the
        // user a whole conversation was cut.
        val surplus = backlog && count > INITIAL_LINES
        // Drop the surplus oldest line so the view holds exactly what it claims.
        val kept = if (surplus) lines.takeLast(INITIAL_LINES) else lines
        // Daemon health for THIS session: finding bytes here that the daemon
        // should long since have pushed (and no recent push to explain the lag)
        // means its watch isn't delivering, whatever the per-server flag says.
        daemonMisses = StreamOffsetPolicy.nextDaemonMisses(
            prev = daemonMisses,
            daemonLive = daemonActive(),
            pollFoundNewLines = lines.isNotEmpty() && !backlog,
            msSinceLastPush = System.currentTimeMillis() - lastPushAt,
        )
        if (daemonMisses == StreamOffsetPolicy.DAEMON_MISS_LIMIT) {
            FileLogger.log(TAG, "streamd watch looks dead for $safeUuid — back to the fast poll")
        }
        if (newOffset >= 0) {
            byteOffset = newOffset
            // A shorter file is another file: the offsets before no longer hold.
            if (newOffset < fileEnd) moveCursor(HistoryCursor(), _history.value?.let { HistoryPhase.IDLE })
            fileEnd = newOffset
        }
        // Not after the whole file was loaded: a reconnect reads only its end again.
        if ((surplus || cut) && !cursor.whole) _history.update { it ?: HistoryPhase.IDLE }
        if (kept.isNotEmpty()) {
            val newEntries = TranscriptParser.parseLines(kept.asSequence(), twins)
            if (newEntries.isNotEmpty()) {
                _status.value = null
                // After a long time away the backlog may begin past the end of what is held. The marker at the top could
                // never load what is missing in the middle, so the chat starts from the backlog again.
                val apart = (surplus || cut) && _entries.value.let { held ->
                    held.isNotEmpty() && held.mapTo(HashSet(held.size)) { it.id }.let { ids -> newEntries.none { it.id in ids } }
                }
                if (apart) startOver(newEntries) else appendEntries(newEntries)
            }
            TranscriptParser.latestContextTokens(kept.asSequence())?.let {
                _contextTokens.value = it.takeIf { tokens -> tokens > 0L } // 0 = compacted, unknown until the next answer
            }
        }
        true
    }

    /**
     * Force one immediate incremental poll right now, bypassing the steady
     * cadence, and suspend until it finishes. The Stop-hook notification path
     * calls this so the notification body + dedup key reflect the just-finished
     * turn instead of the last periodic poll — which can be up to [BG_POLL_MS]
     * (30 s) stale in background and would surface the previous turn's text or
     * a mid-turn preamble. No-op if stopped or the Claude UUID isn't known yet.
     */
    suspend fun pollNow() {
        if (closed) return
        val uuid = currentUuid ?: return
        try {
            doPoll(uuid)
        } catch (c: kotlinx.coroutines.CancellationException) {
            // Cancellation is not a poll failure. Swallowing it left callers
            // that wrap this in withTimeoutOrNull looping past their own
            // deadline — the notification body poll being the one that matters.
            throw c
        } catch (t: Throwable) {
            FileLogger.log(TAG, "pollNow error: ${t.message}")
        }
    }

    /**
     * Consumed-bytes offset FOR [uuid] — the daemon registers its watch from
     * here so it only streams bytes the client doesn't have. Returns 0 when
     * the offset belongs to a different (pre-rotation) uuid, which the caller
     * translates to a from-EOF watch. Overlap is harmless (id dedup); a gap
     * is not, so both fields are volatile-fresh.
     */
    fun offsetFor(uuid: String): Long = if (uuid == offsetUuid) byteOffset else 0L

    /** The Claude session UUID this stream currently tails, or null. */
    fun currentUuid(): String? = currentUuid

    /**
     * Visible for tests ONLY. [pushLines]' offset arithmetic is the one place
     * in this class that can lose transcript bytes for good, and it is
     * unreachable without a live SSH tail to seed the (uuid, offset)
     * bookkeeping [runTail] normally establishes. This seeds exactly that.
     */
    internal fun primeForTest(uuid: String, offset: Long) {
        currentUuid = uuid
        offsetUuid = uuid
        byteOffset = offset
        fileEnd = offset
    }

    /**
     * Push a batch of transcript lines delivered by the per-server stream
     * daemon (single shared channel) instead of this stream's own poll.
     * Serialized with the poll path under [pollMutex]; a batch for a stale
     * UUID (the tab /clear'd or /resume'd since the daemon read it) is
     * dropped. [newOffset] moves the poll offset forward so the safety poll
     * doesn't re-fetch what the daemon already delivered. [fromOffset] is the
     * chunk's START offset (streamd's `f`); null means a pre-v4 daemon that
     * doesn't report one — see [StreamOffsetPolicy.dropsGapBatch].
     */
    suspend fun pushLines(uuid: String, lines: List<String>, newOffset: Long, fromOffset: Long? = null) {
        if (closed || uuid != currentUuid) return
        pollMutex.withLock {
            if (closed || uuid != currentUuid) {
                FileLogger.log(TAG, "push dropped: closed=$closed, uuid $uuid vs current $currentUuid")
                return
            }
            // Poll pipeline hasn't re-seeded for this uuid yet (rotation wipe
            // pending) — applying a push would append into the old convo's
            // entries and poison the old offset. The re-seeded tail + backlog
            // poll will cover these bytes.
            if (uuid != offsetUuid) {
                FileLogger.log(TAG, "push dropped: offset still on $offsetUuid, push for $uuid")
                return
            }
            // Backlog not loaded yet (offset 0): applying a push here would
            // jump byteOffset past the initial tail read and leave a GAP the
            // poll can never backfill. Drop the push — the startup poll fetches
            // those bytes itself because our offset stays behind them.
            if (byteOffset == 0L) {
                requestPoll()
                FileLogger.log(TAG, "push dropped: backlog not loaded yet for $uuid")
                return
            }
            // The batch starts beyond what we've consumed, so the bytes between
            // are only in the file. Leave byteOffset where it is and let a poll
            // re-read from there; fast-forwarding past the hole (the old
            // behaviour) lost those lines permanently. Ask for that poll now:
            // the daemon goes on from ITS offset, so every later batch starts
            // past the hole too and the chat would stand still until the safety poll.
            if (StreamOffsetPolicy.dropsGapBatch(byteOffset, fromOffset)) {
                requestPoll()
                FileLogger.log(TAG, "push dropped: gap for $uuid — batch starts at $fromOffset, have $byteOffset")
                return
            }
            lastPushAt = System.currentTimeMillis()
            if (newOffset > byteOffset) byteOffset = newOffset
            if (newOffset > fileEnd) fileEnd = newOffset
            if (lines.isEmpty()) {
                FileLogger.log(TAG, "push dropped: empty batch for $uuid at $newOffset")
                return
            }
            val newEntries = TranscriptParser.parseLines(lines.asSequence(), twins)
            if (newEntries.isNotEmpty()) {
                _status.value = null
                appendEntries(newEntries)
            }
            TranscriptParser.latestContextTokens(lines.asSequence())?.let {
                _contextTokens.value = it.takeIf { tokens -> tokens > 0L } // 0 = compacted, unknown until the next answer
            }
        }
    }

    /** What one poll read. [offset] = where the next one goes on, -1 when the file/folder can't be resolved yet. */
    private data class Read(
        val lines: List<String>,
        /** How many lines were sent, with the blank ones that [lines] lacks: `tail` counted those too. */
        val count: Int,
        val offset: Long,
        /** Read as a backlog (from offset 0, or the file shrank), not as a continuation. */
        val backlog: Boolean,
        /** A backlog that hit a byte cap: the file holds an older part we did not look at. */
        val cut: Boolean,
    )

    /**
     * One-shot incremental read of the transcript file: the JSONL lines since
     * [offset], or its backlog.
     *
     * Uses a short exec that COMPLETES (channel closes → the read hits EOF) —
     * the same pattern as readRealSessionId, which works on the desktop JVM
     * where a long-lived `tail -F` channel did not deliver stdout.
     */
    private suspend fun pollOnce(
        sess: com.jcraft.jsch.Session,
        safeFolder: String,
        safeUuid: String,
        offset: Long,
    ): Read {
        if (_entries.value.isEmpty() && _status.value != NO_DATA_YET) _status.value = "reading…"
        val cmd = buildString {
            append(TranscriptReadCommand.locate(safeFolder, safeUuid))
            append("[ -f \"\$FILE\" ] || { echo __OFFSET__-1; exit 0; }; ")
            append(TranscriptReadCommand.body(offset, INITIAL_LINES + 1))
        }
        val ch = sess.openChannel("exec") as com.jcraft.jsch.ChannelExec
        ch.setCommand(cmd)
        ch.inputStream = null
        val inStream = ch.inputStream
        val raw = withContext(Dispatchers.IO) {
            try {
                // C1: floor, detached open and the transport's health (ChannelOpen)
                com.clauderemote.connection.ChannelOpen.connect(ch, 10_000, com.clauderemote.connection.ChannelUse("transcript"))
            } catch (e: com.jcraft.jsch.JSchException) {
                tabChannels.channelOpenFailed(SKIP_SOURCE, sess, ch.exitStatus, e)
                com.clauderemote.connection.ChannelOpen.disconnect(ch)
                throw e
            }
            inStream.readBytes()
        }
        com.clauderemote.connection.ChannelOpen.disconnect(ch)
        var newOffset = -1L
        var from = 0L
        val lines = ArrayList<String>()
        var blank = -1 // the line break the command puts before __OFFSET__
        for (line in String(raw, Charsets.UTF_8).lineSequence()) {
            if (line.startsWith("__OFFSET__")) {
                val numbers = line.removePrefix("__OFFSET__").trim().split(' ')
                numbers[0].toLongOrNull()?.let { newOffset = it }
                from = numbers.getOrNull(1)?.toLongOrNull() ?: 0L
                break
            } else if (line.isNotBlank()) {
                lines.add(line)
            } else {
                blank++
            }
        }
        val backlog = offset <= 0L || (newOffset >= 0 && from != offset)
        return Read(lines, lines.size + blank, newOffset, backlog, cut = backlog && (from > 0L || raw.size >= TranscriptReadCommand.BACKLOG_MAX_BYTES))
    }

    /**
     * Append a parsed batch, deduped by id. Dedup matters because a poll whose
     * byte offset got reset (first poll, or file rotation/shrink) re-reads the
     * last [INITIAL_LINES] lines — without this that re-read would clone the
     * backlog.
     */
    private fun appendEntries(newEntries: List<TranscriptEntry>) {
        val unique = newEntries.filter { seenIds.add(it.id) }
        if (unique.isEmpty()) return
        val held = _entries.value
        // With older entries loaded, or on their way, the head is cut less often and further: every cut costs the place in
        // the file (and a load that runs), and one per record would let none finish.
        val slack = if (limit > MAX_ENTRIES || synchronized(loadingLock) { loading != null }) TRIM_SLACK else 0
        val over = held.size + unique.size - limit
        if (over > slack) {
            // The view no longer starts where the conversation does, and the UI has to say so.
            val all = held + unique
            val gone = atRecord(all, over)
            _entries.value = all.subList(gone, all.size).toList()
            headCut(gone)
        } else {
            _entries.value = held + unique
        }
        pruneSeen()
    }

    /**
     * Keep seenIds from growing unbounded across a very long session by
     * pruning back to the currently-visible ids. This is safe against the
     * offset-reset re-read: a reset poll re-reads only the NEWEST
     * <= INITIAL_LINES (2000) lines, and INITIAL_LINES < MAX_ENTRIES (5000),
     * so every re-readable entry is always within the retained visible
     * window and stays deduped. Prune lazily (at 2x) to avoid rebuilding
     * the set on every batch.
     */
    private fun pruneSeen() {
        if (seenIds.size > limit * 2) {
            val retained = _entries.value.mapTo(HashSet(_entries.value.size)) { it.id }
            seenIds.retainAll(retained)
        }
    }

    // ---- older history ----

    /**
     * The first place from [at] on where a record of the file begins. The head is cut only there: the older part is read up
     * to the record of the oldest entry held, so the entries cut off that very record would never come back.
     */
    private fun atRecord(entries: List<TranscriptEntry>, at: Int): Int {
        var i = at
        while (i in 1 until entries.size && recordOf(entries[i]) == recordOf(entries[i - 1])) i++
        return i
    }

    private fun recordOf(e: TranscriptEntry): String = (e as? TranscriptEntry.ToolCall)?.recordId ?: e.id.substringBefore('#')

    /** The oldest [count] entries are gone: they are in the file only, at a place not known. */
    private fun headCut(count: Int) {
        loadedCount = (loadedCount - count).coerceAtLeast(0)
        moveCursor(HistoryCursor(), HistoryPhase.IDLE)
    }

    /** Nothing held continues to [entries], which end the file: only they stay. */
    private fun startOver(entries: List<TranscriptEntry>) {
        FileLogger.log(TAG, "backlog begins past what was held: ${_entries.value.size} entries dropped, ${entries.size} read")
        seenIds.clear()
        _entries.value = entries.filter { seenIds.add(it.id) }
        loadedCount = 0
        limit = MAX_ENTRIES
        moveCursor(HistoryCursor(), HistoryPhase.IDLE)
    }

    /** [next] holds from now on; a load that runs asked from the old place, its answer is not wanted any more. */
    private fun moveCursor(next: HistoryCursor, phase: HistoryPhase?) {
        cursor = next
        synchronized(loadingLock) {
            loading = null
            _history.value = phase
        }
    }

    /** Takes the right to load an older part, null = one is being loaded or there is none. [endHistory] gives it back. */
    fun beginHistory(): Any? = synchronized(loadingLock) {
        if (closed || loading != null || _history.value?.canLoad != true) return null
        _history.value = HistoryPhase.LOADING
        Any().also { loading = it }
    }

    /** The load [claim] waits for its turn among the transfers of the server, or no longer does. */
    fun historyWaits(claim: Any, waits: Boolean) = synchronized(loadingLock) {
        if (loading === claim) _history.value = if (waits) HistoryPhase.WAITING else HistoryPhase.LOADING
    }

    fun endHistory(claim: Any, phase: HistoryPhase) = synchronized(loadingLock) {
        if (loading !== claim) return
        loading = null
        if (_history.value != null) _history.value = phase
    }

    /** Null = nothing can be asked for: stopped, or the conversation is just changing. */
    internal suspend fun historyRequest(): HistoryRequest? = pollMutex.withLock {
        val uuid = offsetUuid
        if (closed || uuid == null || uuid != currentUuid) return null
        val before = cursor.before
        val key = if (before == null) _entries.value.firstNotNullOfOrNull(HistoryReadCommand::keyOf) ?: return null else null
        HistoryRequest(uuid, cwd, cursor, fileEnd, before, key)
    }

    /**
     * Puts the older part [page] before what is held; returns how many entries came that the chat shows by themselves. Null =
     * the conversation or the place in it changed since [req], and nothing was used. Touches nothing the live reads go by.
     */
    internal suspend fun applyHistory(req: HistoryRequest, page: HistoryAnswer.Page): Int? {
        val pageTwins = PromptTwins()
        val parsed = page.entries(pageTwins)
        pollMutex.withLock {
            if (closed || req.uuid != currentUuid || req.uuid != offsetUuid || req.cursor !== cursor) return null
            val held = _entries.value
            // Against what is held, not [seenIds]: those still know entries that were cut off the head.
            val ids = held.mapTo(HashSet(held.size + parsed.size)) { it.id }
            val fresh = parsed.filter { !twins.dropped(it.id) && ids.add(it.id) }
            twins.adopt(pageTwins)
            val twinsOfHeld = twins.acrossSeam(fresh, held)
            val older = if (twinsOfHeld.isEmpty()) fresh else fresh.filter { it.id !in twinsOfHeld }
            older.forEach { seenIds.add(it.id) }
            loadedCount += older.size
            limit = maxOf(limit, held.size + older.size)
            cursor = HistoryCursor(before = page.from, whole = page.from == 0L)
            if (older.isNotEmpty()) _entries.value = older + held
            if (page.from == 0L) _history.value = null
            return older.count {
                it is TranscriptEntry.UserPrompt || it is TranscriptEntry.SlashCommand || it is TranscriptEntry.AssistantText || it is TranscriptEntry.ToolCall
            }
        }
    }

    /** Characters of text [releaseHistory] would free. */
    fun releasableChars(): Long {
        val held = _entries.value
        var sum = 0L
        for (i in 0 until goneOnRelease(held)) sum += textLength(held[i])
        return sum
    }

    private fun goneOnRelease(held: List<TranscriptEntry>) = atRecord(held, held.size - (held.size - loadedCount).coerceIn(0, MAX_ENTRIES))

    /** Lets go of the older entries that were loaded; they can be loaded again. */
    suspend fun releaseHistory() = pollMutex.withLock {
        if (synchronized(loadingLock) { loading != null }) return
        val held = _entries.value
        val gone = goneOnRelease(held)
        if (gone <= 0) return
        _entries.value = held.subList(gone, held.size).toList()
        limit = MAX_ENTRIES
        headCut(gone)
        pruneSeen()
    }

    /** There is room again. */
    fun historyRoom() = synchronized(loadingLock) { if (_history.value == HistoryPhase.LIMIT) _history.value = HistoryPhase.IDLE }

    /** There is no room for more: says so instead of offering it. */
    fun historyFull() = synchronized(loadingLock) { if (_history.value == HistoryPhase.IDLE) _history.value = HistoryPhase.LIMIT }

    companion object {
        /** The `src=` of this poller in the channel-budget log lines. */
        private const val SKIP_SOURCE = "transcript"
        private const val TAG = "TranscriptStream"
        /** Status note of a link that polls fine but has nothing parseable yet; it stays until entries or an error. */
        internal const val NO_DATA_YET = "connected, no transcript data yet"
        // Cap initial backlog from tail to bound startup time + RAM.
        private const val INITIAL_LINES = 2000
        // Hard cap on entries held in memory; oldest get dropped when exceeded.
        private const val MAX_ENTRIES = 5000
        // Entries over the limit before the head is cut, once older ones were loaded.
        private const val TRIM_SLACK = 1000
        // Steady-state poll interval once the backlog has loaded. New content
        // only sends the bytes appended since the last poll, so this is cheap.
        private const val POLL_MS = 3_000L
        // Foreground cadence for NON-active tabs — nobody is looking at their
        // transcript, and pollNow() covers the notification path.
        private const val INACTIVE_POLL_MS = 15_000L
        // Backstop cadence while the stream daemon pushes deltas for us.
        private const val DAEMON_SAFETY_POLL_MS = 60_000L
        // Pause after a tick that found no way to read.
        private const val SKIPPED_RETRY_MS = 1_500L
        // Floor between two polls asked for by [requestPoll].
        private const val WANTED_POLL_MIN_MS = 1_000L
        // Background poll cadence — much slower; the user isn't looking.
        private const val BG_POLL_MS = 30_000L
    }
}

/** The part of a poll's shell command that reads the file; on its own so a test can run it. */
internal object TranscriptReadCommand {
    /** How far back a backlog is searched (compare: the largest transcript measured has 441 MB, the median long one 11 MB). */
    const val BACKLOG_SCAN_BYTES = 64L * 1024 * 1024
    /** What a backlog may send at most; the newest lines win. */
    const val BACKLOG_MAX_BYTES = 6L * 1024 * 1024

    /**
     * Records [TranscriptParser] drops, left out before the lines are counted: they are most of a transcript (2000 raw
     * lines held a median of 450 records the parser reads, at worst none). A list of what to drop, not of what to keep — an
     * unknown record costs a line, a wrong guess would cost the conversation. Anchored at the record's own keys: a quoted
     * `"attachment"` inside a text is escaped, and `[^{]*` stops at the first nested object. The attachments the parser
     * reads are `queued_command` and a `task_reminder` that lists something; basic grep has no "all but these", hence the
     * patterns letter by letter.
     */
    internal val DROPPED = listOf(
        "^{[^{]*\"attachment\":{\"type\":\"[^qt]",
        "^{[^{]*\"attachment\":{\"type\":\"t[^a]",
        "^{[^{]*\"attachment\":{\"type\":\"task_[^r]",
        "^{[^{]*\"attachment\":{\"type\":\"task_reminder\",\"content\":\\[\\]",
        "^{\"type\":\"api-request",
        "^{\"type\":\"file-history-",
    ) + listOf(
        "queue-operation", "last-prompt", "mode", "permission-mode", "atis-latch", "ai-title", "custom-title", "agent-name",
        "session-owner", "pr-link", "call-started", "tools-used", "frame-link",
    ).map { "^{\"type\":\"$it\"" }

    /**
     * A filter for the lines of a transcript: empties the base64 of pictures, which the chat fetches on demand
     * ([com.clauderemote.session.service.ToolImageFetch]). A picture `Read` returned is in its record twice (the block and
     * `toolUseResult.file.base64`), a median of 333 kB a line, and pictures pushed 5x more records out of the backlog than
     * fit without them. The record stays, with the picture's type. 200 and not more: BSD sed knows no repetition over 255.
     */
    internal const val CUT_IMAGES =
        "LC_ALL=C sed -e 's/\"data\":\"[A-Za-z0-9+\\/=]\\{200,\\}\"/\"data\":\"\"/g' " +
            "-e 's/\"base64\":\"[A-Za-z0-9+\\/=]\\{200,\\}\"/\"base64\":\"\"/g'"

    /** [s] for between single quotes in a shell command. */
    fun quoted(s: String): String = s.replace("'", "'\\''")

    /**
     * Sets `$FILE` to the transcript of a session; both arguments [quoted].
     *
     * UUID is globally unique — locate the existing transcript by glob first (immune to the lossy cwd->dir encoding). Fall
     * back to the corrected cwd encoding (every non-alphanumeric -> '-') only if the glob finds nothing (file not written
     * yet). The `*` must stay unquoted so the shell expands it.
     */
    fun locate(safeFolder: String, safeUuid: String): String =
        "FILE=\$(ls \"\$HOME/.claude/projects/\"*/\"$safeUuid.jsonl\" 2>/dev/null | head -1); " +
            "if [ -z \"\$FILE\" ]; then F='$safeFolder'; " +
            "case \"\$F\" in \"~\"*) F=\"\$HOME\${F#\"~\"}\";; esac; " +
            "ENC=\$(cd \"\$F\" 2>/dev/null && pwd | sed 's|[^a-zA-Z0-9]|-|g'); " +
            "[ -n \"\$ENC\" ] && FILE=\"\$HOME/.claude/projects/\$ENC/$safeUuid.jsonl\"; fi; "

    /**
     * Reads `$FILE`: from [offset] on, or — [offset] <= 0, or the file is shorter (rotation) — its last [maxLines] lines that
     * matter. Ends with `__OFFSET__<next offset> <where the read began>`.
     *
     * The size is taken first and the read ends there, whatever is appended meanwhile. The next offset is the end of the last
     * COMPLETE line: a record caught half-written is read again whole, a poll from its middle would lose it. Both offsets
     * count the file's bytes, not what is left of them after [CUT_IMAGES].
     */
    fun body(offset: Long, maxLines: Int): String = buildString {
        append("SZ=\$(wc -c < \"\$FILE\" 2>/dev/null || echo 0); SZ=\$((SZ)); FROM=").append(offset.coerceAtLeast(0)).append("; ALL=; ")
        append("if [ \"\$FROM\" -eq 0 ] || [ \"\$SZ\" -lt \"\$FROM\" ]; then ALL=1; FROM=\$((SZ-").append(BACKLOG_SCAN_BYTES)
        append(")); [ \"\$FROM\" -gt 0 ] || FROM=0; fi; END=\$SZ; ")
        append("part() { tail -c +\$((FROM+1)) \"\$FILE\" 2>/dev/null | head -c \$((\$1-FROM)); }; ")
        append("if [ \"\$SZ\" -gt \"\$FROM\" ] && [ \"\$(tail -c +\$SZ \"\$FILE\" 2>/dev/null | head -c 1 | wc -l)\" -eq 0 ]; then ")
        append("END=\$((SZ-\$(part \$SZ | tail -n 1 | wc -c))); fi; ")
        append("if [ -n \"\$ALL\" ]; then part \$SZ | LC_ALL=C grep -av")
        DROPPED.forEach { append(" -e '").append(it).append("'") }
        append(" | tail -n ").append(maxLines).append(" | ").append(CUT_IMAGES).append(" | tail -c ").append(BACKLOG_MAX_BYTES).append("; ")
        append("elif [ \"\$END\" -gt \"\$FROM\" ]; then part \$END | ").append(CUT_IMAGES).append("; fi; ")
        append("printf '\\n__OFFSET__%s %s\\n' \"\$END\" \"\$FROM\"")
    }
}

/**
 * The two [TranscriptStream] decisions that can silently lose transcript data,
 * factored out as pure functions so they can be tested without an SSH session
 * behind them.
 */
internal object StreamOffsetPolicy {
    /** Consecutive daemon misses after which this session stops trusting its watch. */
    const val DAEMON_MISS_LIMIT = 2

    /**
     * A push older than this (ms) can't explain a safety poll finding new
     * bytes: streamd ticks once a second, so anything beyond a few ticks means
     * the watch, not the lag, is the reason nothing arrived.
     */
    const val PUSH_STALE_MS = 5_000L

    /**
     * Should a daemon-pushed batch be dropped because it begins beyond the
     * bytes the client has consumed? [from] is the chunk's START offset as
     * reported by streamd (`f`); null means a pre-v4 daemon that doesn't report
     * one, where the lenient pre-v4 behaviour is all that's available.
     *
     * Dropping rather than fast-forwarding the client's byte offset to the
     * batch's end is what lets the safety poll heal the hole: the client's
     * offset stays BEHIND the missing bytes, so the next `tail -c +offset`
     * re-reads them. Fast-forwarding stepped over them for good.
     */
    fun dropsGapBatch(byteOffset: Long, from: Long?): Boolean = from != null && from > byteOffset

    /** True while the per-server daemon flag may still be believed for this session. */
    fun daemonTrusted(misses: Int): Boolean = misses < DAEMON_MISS_LIMIT

    /**
     * Fold one safety-poll result into the consecutive-miss count. A miss is
     * "the daemon claims to be live, the poll found bytes it should already
     * have pushed, and no recent push explains the lag". Anything else resets
     * the count, so a session heals as soon as its watch starts delivering —
     * and an IDLE session (no new bytes at all) is never counted against.
     */
    fun nextDaemonMisses(
        prev: Int,
        daemonLive: Boolean,
        pollFoundNewLines: Boolean,
        msSinceLastPush: Long,
    ): Int = if (daemonLive && pollFoundNewLines && msSinceLastPush > PUSH_STALE_MS) prev + 1 else 0
}
