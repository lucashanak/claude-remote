package com.clauderemote.session.service

import com.clauderemote.connection.ChannelOpen
import com.clauderemote.connection.SshManager
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpSt
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.layer.CrpStreamHost
import com.clauderemote.session.service.crp.layer.crpStreams
import com.clauderemote.session.service.crp.tx.CrpTxCounted
import com.clauderemote.session.service.crp.tx.CrpTxListener
import com.clauderemote.session.service.crp.tx.CrpTxWatches
import com.clauderemote.session.transcript.HistoryPhase
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.session.transcript.TranscriptStream
import com.clauderemote.storage.SessionStorage
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

// Preserve the exact log tag the moved bodies used while they lived in
// SessionOrchestrator, so device-log lines are byte-identical.
private const val TAG = "SessionOrchestrator"

/**
 * Per-session transcript streams (JSONL tail readers), the derived context-window
 * percentage, and the SHARED per-server transcript stream daemon (streamd).
 * Extracted verbatim from SessionOrchestrator: the state, timing, ordering,
 * LOCKING and atomic map operations are unchanged — a pure move so the public
 * API and runtime behavior stay identical.
 *
 * [transcriptLock] MUST stay private: callers never touch the raw map, only the
 * lock-holding accessors ([streamOrNull], [dispose], the transcript flows) that
 * reproduce the orchestrator's original synchronized blocks exactly.
 */
internal class TranscriptService(
    private val scope: CoroutineScope,
    private val registry: ConnectionRegistry,
    private val tabManager: TabManager,
    private val isBackground: () -> Boolean,
    private val onContextUpdate: (String, Int) -> Unit,
    // Needed by transcriptFlow's one-shot UUID kick-probe, moved here verbatim.
    private val sessionStorage: SessionStorage?,
    private val readRealSessionId: suspend (sshManager: SshManager, tmuxName: String) -> String?,
    /** The CRP stream host (B2c S2); null = none: streamd owns every server's transcripts, as before. A seam for tests. */
    private val streams: () -> CrpStreamHost? = { registry.crpStreams() },
    /** R1: how long a retrying tx route waits before streamd takes over again. A seam for tests. */
    private val txGraceMs: Long = TxOwner.GRACE_MS,
    /** A seam for tests. */
    historyMaxChars: Long = HistoryLoader.MAX_CHARS,
) {
    // Per-session transcript streams (JSONL tail readers).
    private val transcriptStreams = mutableMapOf<String, TranscriptStream>()
    private val transcriptLock = Any()

    // Sessions whose claudeSessionId has been confirmed by at least one server-side
    // probe (pid-probe or sessions.json reconcile). Once confirmed, transcriptFlow()
    // skips the one-shot kick-probe — firing it on every call caused repeated
    // stream restarts (cancel → _entries = emptyList() → blank transcript) whenever
    // the user toggled to the Transcript view while the server was slow to respond.
    private val confirmedUuids = java.util.concurrent.ConcurrentHashMap<String, String>()

    // Per-session context window usage (0-100). Derived from the transcript's
    // latest assistant-message token usage (see startContextTokenCollector),
    // not scraped from the TUI.
    private val _contextPercents = kotlinx.coroutines.flow.MutableStateFlow<Map<String, Int>>(emptyMap())
    val contextPercents: kotlinx.coroutines.flow.StateFlow<Map<String, Int>> = _contextPercents

    // Latest context-size (tokens) seen per session, mirrored from the
    // transcript stream so emit()'s statusline scrape can calibrate the window.
    private val latestContextTokens = java.util.concurrent.ConcurrentHashMap<String, Long>()
    // Calibrated context-window size (tokens) per session: learned from one
    // statusline `ctx:NN%` sighting (window ≈ tokens / pct), snapped to the
    // 200k / 1M tier. Until known, a session whose tokens exceed 200k is
    // assumed 1M (unambiguous); otherwise ctx % is withheld.
    private val contextWindowTokens = java.util.concurrent.ConcurrentHashMap<String, Long>()
    // Sessions that have been WORKING at least once since the app attached.
    // Status chips stay empty until then — so we never surface stale scrollback
    // values on a fresh attach (per product decision).
    private val sawWorkSinceAttach = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val contextTokenCollectors = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    // Model id of each session's newest real assistant message
    // (e.g. `claude-fable-5-1`). What Claude is ACTUALLY answering with — the
    // tab's launch model goes stale the moment someone runs /model.
    private val _activeModels = kotlinx.coroutines.flow.MutableStateFlow<Map<String, String>>(emptyMap())
    val activeModels: kotlinx.coroutines.flow.StateFlow<Map<String, String>> = _activeModels

    private val fetchJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    /**
     * Collect the transcript stream's context-token count and turn it into the
     * ctx-window %. Launched once per session (idempotent). The % is only
     * surfaced after the session has actually worked (so a fresh attach shows no
     * stale value) and once the window size is known — either calibrated from a
     * statusline `ctx:NN%` sighting in emit(), or inferred as 1M when tokens
     * already exceed the 200k tier.
     */
    // Caller holds transcriptLock so create-and-bind stays atomic with the
    // transcriptStreams map (and with disconnectSession's remove-and-cancel).
    // computeIfAbsent makes the single-launch race-free.
    private fun startContextTokenCollector(sessionId: String, stream: TranscriptStream) {
        contextTokenCollectors.computeIfAbsent(sessionId) {
            scope.launch {
                // Child of the ctx collector so dispose()'s one cancel stops both.
                launch {
                    stream.entries.collect { entries ->
                        val model = latestAssistantModel(entries) ?: return@collect
                        val before = _activeModels.value[sessionId]
                        if (before != model) {
                            // Another model may have another window: learn it again (needsWindowCalibration).
                            if (before != null) contextWindowTokens.remove(sessionId)
                            _activeModels.update { it + (sessionId to model) }
                        }
                    }
                }
                stream.contextTokens.collect { tokens ->
                    if (tokens == null) {
                        // /clear or /compact reset the conversation — drop the
                        // now-stale % instead of holding the pre-clear value.
                        _contextPercents.update { it - sessionId }
                        latestContextTokens.remove(sessionId)
                        return@collect
                    }
                    if (tokens <= 0L) return@collect
                    latestContextTokens[sessionId] = tokens
                    if (sessionId !in sawWorkSinceAttach) return@collect
                    // More tokens than the known window holds: it was the 200k tier of an earlier model.
                    if (tokens > 200_000L) contextWindowTokens[sessionId] = 1_000_000L
                    val window = contextWindowTokens[sessionId] ?: return@collect
                    val pct = ((tokens.toDouble() / window) * 100).toInt().coerceIn(0, 100)
                    updateContextPercent(sessionId, pct)
                    onContextUpdate(sessionId, pct)
                }
            }
        }
    }

    private fun updateContextPercent(sessionId: String, percent: Int) {
        _contextPercents.update { it + (sessionId to percent) }
    }

    /**
     * The most recent assistant message text for a session, for the
     * "Claude is ready" notification body. Reads whatever transcript stream
     * already exists (one is running once the session has been opened); null
     * if none yet, in which case the caller keeps the generic hint.
     */
    fun lastAssistantText(sessionId: String): String? =
        lastAssistantEntry(sessionId)?.text?.takeIf { it.isNotBlank() }

    /**
     * Last [limit] user/assistant messages (oldest→newest) for the watch's
     * lazy history fetch (see PhoneWearService's /history-request). Reads
     * whatever transcript stream already exists — one runs once a session has
     * been opened; empty if none yet. Role is "user"/"assistant"; tool calls,
     * results, thinking and system notes are dropped — the watch only shows
     * the conversational back-and-forth. Falls back to the single last
     * assistant message when the transcript has none of the above but does
     * have one assistant entry, so an offline/never-opened-in-Chat session
     * still shows something rather than nothing.
     */
    fun recentMessages(sessionId: String, limit: Int = 10): List<Pair<String, String>> {
        val stream = synchronized(transcriptLock) { transcriptStreams[sessionId] } ?: return emptyList()
        val messages = stream.entries.value.mapNotNull { entry ->
            when (entry) {
                is TranscriptEntry.UserPrompt -> "user" to entry.text
                is TranscriptEntry.AssistantText -> "assistant" to entry.text
                else -> null
            }
        }.filter { it.second.isNotBlank() }.takeLast(limit)
        if (messages.isNotEmpty()) return messages
        // Fallback: nothing conversational parsed yet — hand back the single
        // last assistant message as a 1-element list if we have one.
        val last = lastAssistantEntry(sessionId)?.text?.takeIf { it.isNotBlank() }
        return if (last != null) listOf("assistant" to last) else emptyList()
    }

    /**
     * Snapshot of the parsed transcript for [sessionId], oldest→newest, or empty
     * when no stream is running. The Stop-hook notification path needs the whole
     * list (not just the last assistant message) to tell an answer to the turn
     * that just finished from one that was already in the backlog — see
     * StopBodySelector.
     */
    fun entries(sessionId: String): List<TranscriptEntry> {
        val stream = synchronized(transcriptLock) { transcriptStreams[sessionId] } ?: return emptyList()
        return stream.entries.value
    }

    fun lastAssistantEntry(sessionId: String): TranscriptEntry.AssistantText? {
        val stream = synchronized(transcriptLock) { transcriptStreams[sessionId] } ?: return null
        return stream.entries.value.lastOrNull { it is TranscriptEntry.AssistantText }
            as? TranscriptEntry.AssistantText
    }

    /**
     * Ensure a transcript stream is running for a connected session,
     * regardless of UI view. Idempotent (getOrPut + start()'s own guard +
     * idempotent collector). Called from [attachSessionRuntime] so the last
     * assistant message is available for notifications even when the user
     * only ever uses the Raw terminal view (previously the stream was started
     * lazily by the Chat-view transcriptFlow subscription, so Raw-view
     * notifications had no body).
     */
    fun ensureTranscriptStream(sessionId: String) {
        val tab = tabManager.getTab(sessionId) ?: return
        val stream = synchronized(transcriptLock) {
            val s = transcriptStreams.getOrPut(sessionId) {
                TranscriptStream(tab.server, tab.folder, scope, liveSession = { registry.ssh(sessionId)?.getSession() }, isBackground = { isBackground() }, isActiveTab = { tabManager.activeTabId.value == sessionId }, daemonActive = { daemonActiveFor(tab.server.id, sessionId) }, viaExec = { registry.execActive(tab.server.id) }, tabChannels = registry.tabChannels(tab.server.id))
            }
            startContextTokenCollector(sessionId, s)
            s
        }
        tab.claudeSessionId?.let { stream.start(it) }
    }

    fun transcriptFlow(sessionId: String): kotlinx.coroutines.flow.StateFlow<List<TranscriptEntry>> {
        val tab = tabManager.getTab(sessionId)
            ?: return kotlinx.coroutines.flow.MutableStateFlow(emptyList())
        val stream = synchronized(transcriptLock) {
            val s = transcriptStreams.getOrPut(sessionId) {
                TranscriptStream(tab.server, tab.folder, scope, liveSession = { registry.ssh(sessionId)?.getSession() }, isBackground = { isBackground() }, isActiveTab = { tabManager.activeTabId.value == sessionId }, daemonActive = { daemonActiveFor(tab.server.id, sessionId) }, viaExec = { registry.execActive(tab.server.id) }, tabChannels = registry.tabChannels(tab.server.id))
            }
            // Derive the ctx-window % from this stream's token usage. Inside the
            // lock so it binds to the exact stream instance and stays atomic with
            // disconnectSession's teardown.
            startContextTokenCollector(sessionId, s)
            s
        }
        val uuid = tab.claudeSessionId
        if (uuid != null) stream.start(uuid)
        // Freshness nudge: a tab that just became active may be up to
        // INACTIVE_POLL_MS (15 s) behind — pull the delta right away instead
        // of waiting out the current sleep. pollNow is mutex-serialized and
        // incremental, so repeated calls (recompositions) are cheap no-ops.
        scope.launch { stream.pollNow() }
        // One-shot pid-probe to correct the client-generated UUID before the
        // 15 s reconcile loop fires. Only runs until the UUID is confirmed by
        // at least one server-side probe — after that, repeated calls to
        // transcriptFlow() (e.g. every time the user toggles to the Transcript
        // tab) skip this block entirely. Without this guard the probe was fired
        // on every call, each one potentially restarting the stream and blanking
        // the transcript for several seconds while the new SSH tail reconnected.
        val alreadyConfirmed = uuid != null && confirmedUuids[sessionId] == uuid
        val sshMan = registry.ssh(sessionId)
        val reconciler = registry.reconciler
        if (!alreadyConfirmed && reconciler != null && registry.execActive(tab.server.id)) {
            // Exec routing: the reconciler probes over the exec transport, so a parked tab
            // (no shell of its own) gets its uuid corrected too.
            scope.launch {
                try {
                    reconciler.checkUuid(sessionId)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {}
            }
        } else if (!alreadyConfirmed && sshMan != null && sshMan.isConnected) {
            scope.launch {
                try {
                    // The tab's own session: one channel counted where the shells are packed (8 tabs opening their
                    // transcripts at once on a full transport); no room = the per-tab 15 s loop probes later.
                    val sess = sshMan.getSession() ?: return@launch
                    val real = registry.withTabChannel(tab.server.id, sess, "uuid-probe") {
                        readRealSessionId(sshMan, tab.tmuxSessionName)
                    }?.value
                    val current = tabManager.getTab(sessionId)
                    if (real != null && current != null && current.claudeSessionId != real) {
                        val claimedByOther = tabManager.tabs.value.any {
                            it.id != sessionId && it.claudeSessionId == real
                        }
                        if (claimedByOther) {
                            FileLogger.log(TAG, "Skip kick-sync UUID $real for $sessionId — already owned by another tab")
                        } else {
                            FileLogger.log(TAG, "Session $sessionId UUID kick-sync from pid-probe: ${current.claudeSessionId} -> $real")
                            tabManager.updateClaudeSessionId(sessionId, real)
                            tabManager.getTab(sessionId)?.let { sessionStorage?.upsert(SessionStorage.fromClaudeSession(it)) }
                            notifyClaudeSessionIdChanged(sessionId, real)
                            confirmedUuids[sessionId] = real
                        }
                    } else if (real != null && current != null) {
                        // UUID already matches — mark confirmed so future calls skip the probe.
                        confirmedUuids[sessionId] = real
                    }
                } catch (_: Exception) {}
            }
        }
        return stream.entries
    }

    /**
     * Diagnostic status of the transcript tail for [sessionId] — what it's doing
     * / why no data yet (connecting, retry+error, "no transcript data yet").
     * Null once entries flow. Shown in the "Waiting for transcript…" state.
     */
    fun transcriptStatusFlow(sessionId: String): kotlinx.coroutines.flow.StateFlow<String?> {
        val tab = tabManager.getTab(sessionId)
            ?: return kotlinx.coroutines.flow.MutableStateFlow(null)
        val stream = synchronized(transcriptLock) {
            transcriptStreams.getOrPut(sessionId) {
                TranscriptStream(tab.server, tab.folder, scope, liveSession = { registry.ssh(sessionId)?.getSession() }, isBackground = { isBackground() }, isActiveTab = { tabManager.activeTabId.value == sessionId }, daemonActive = { daemonActiveFor(tab.server.id, sessionId) }, viaExec = { registry.execActive(tab.server.id) }, tabChannels = registry.tabChannels(tab.server.id))
            }
        }
        return stream.status
    }

    private val historyLoader = HistoryLoader(registry, streams = { synchronized(transcriptLock) { transcriptStreams.toMap() } }, scope, historyMaxChars)

    /**
     * Not null once [sessionId]'s transcript is known to be missing its beginning —
     * the backlog poll hit the `tail -n 2000` cap, or the in-memory list was
     * trimmed. The Chat view renders a marker from this so a conversation that
     * starts mid-stream doesn't silently look complete. For the UI only: who
     * collects it has the chat on the screen.
     */
    fun transcriptHistoryFlow(sessionId: String): kotlinx.coroutines.flow.StateFlow<HistoryPhase?> {
        val tab = tabManager.getTab(sessionId)
            ?: return kotlinx.coroutines.flow.MutableStateFlow(null)
        historyLoader.shown(sessionId)
        val stream = synchronized(transcriptLock) {
            transcriptStreams.getOrPut(sessionId) {
                TranscriptStream(tab.server, tab.folder, scope, liveSession = { registry.ssh(sessionId)?.getSession() }, isBackground = { isBackground() }, isActiveTab = { tabManager.activeTabId.value == sessionId }, daemonActive = { daemonActiveFor(tab.server.id, sessionId) }, viaExec = { registry.execActive(tab.server.id) }, tabChannels = registry.tabChannels(tab.server.id))
            }
        }
        return stream.history
    }

    /** The user wants the part of the conversation before the oldest message shown. */
    fun loadEarlier(sessionId: String) {
        val serverId = registry.serverIdOf(sessionId) ?: return
        scope.launch { historyLoader.load(serverId, sessionId) }
    }

    /**
     * Called when the Claude Code session UUID rotates (e.g. user invoked
     * `/resume` or `/clear`). Restarts the transcript stream against the new
     * file so the UI keeps showing the active conversation.
     */
    fun notifyClaudeSessionIdChanged(sessionId: String, newUuid: String?) {
        val stream = synchronized(transcriptLock) { transcriptStreams[sessionId] } ?: return
        if (newUuid != null) {
            stream.start(newUuid)
            // Re-point the daemon watch at the new JSONL (start() set
            // currentUuid synchronously; the wiped stream reports offset 0 →
            // watch from EOF while the client reloads its own backlog).
            registerStreamWatch(sessionId)
        }
    }

    // ---- Per-server transcript stream daemon (streamd) ----
    //
    // One long-lived exec channel per server replaces N sessions × 20 polls/min
    // of transcript execs: a tiny python script on the server watches the JSONL
    // files locally (cheap — no network) and pushes only NEW COMPLETE LINES as
    // NDJSON events. Idle traffic drops to a 20 s heartbeat; updates arrive in
    // ~1 s instead of 3–30 s, background included. Every TranscriptStream keeps
    // its own poll loop as a 60 s safety backstop and as the full fallback when
    // python3 is missing or the channel dies.

    // In a companion so the python can be syntax-checked by a test without
    // standing up a whole TranscriptService (a syntax error here is invisible
    // to the Kotlin compiler and breaks every session on the server).
    internal companion object {

        /** Marker doubles as the version gate — bump vN to force reinstall. */
        internal val STREAMD_MARKER = "claude-remote-streamd v4"

        internal val STREAMD_SCRIPT = """
            #!/usr/bin/env python3
            # marker-compat (do NOT remove, keep inside `head -c 200`): claude-remote-streamd v3 claude-remote-streamd v4
            # single-channel transcript delta streamer.
            # Every vN listed above is a client whose own marker grep must match this
            # file, so an app still running an older build takes ENSURE_STREAMD's
            # no-op path instead of overwriting v4 with its own vN — two clients on
            # one server would otherwise rewrite the script past each other forever.
            # Only ever list versions this script is still compatible WITH.
            # stdin : {"op":"watch","id":..,"cwd":..,"uuid":..,"off":N}  (off<0 = from EOF)
            #         {"op":"unwatch","id":..}
            # stdout: {"t":"hello","v":1} | {"t":"hb"}
            #         {"t":"d","id":..,"u":..,"f":N,"o":N,"b":b64,"z":0|1}
            #   z=1 ⇒ b is gzip-then-base64 (client sends "z":1 in its watch to opt in;
            #   omitted/0 keeps the old raw-base64 format for back-compat).
            #   f = the chunk's START offset, o = the offset just past its end. The
            #   client needs f to tell a contiguous delta from one that begins past
            #   what it has read: without it (v3 and older) it fast-forwarded to o
            #   and the bytes in between were lost for good. A v3 CLIENT simply
            #   ignores the extra key, so emitting it is safe both ways.
            import sys, os, json, time, base64, gzip, threading, glob, re

            watches = {}
            lock = threading.Lock()
            TAIL = 200000  # initial backlog bytes when off==0 (~2000 lines)

            def resolve(cwd, uuid):
                # UUID is globally unique — find the existing transcript directly, immune to
                # the lossy cwd->dir encoding (tmux mangles '.'/'_' in session names, so a
                # restored session's cwd can't be reconstructed exactly).
                hits = glob.glob(os.path.join(os.path.expanduser('~/.claude/projects'), '*', uuid + '.jsonl'))
                if hits:
                    return max(hits, key=os.path.getmtime)
                # Not written yet — compute the expected path (Claude replaces every
                # non-alphanumeric char with '-') so we can watch for its creation.
                p = os.path.expanduser(cwd)
                if not os.path.isabs(p):
                    p = os.path.join(os.path.expanduser('~'), p)
                enc = re.sub(r'[^a-zA-Z0-9]', '-', os.path.realpath(p))
                return os.path.join(os.path.expanduser('~/.claude/projects'), enc, uuid + '.jsonl')

            def emit(o):
                sys.stdout.write(json.dumps(o, separators=(',', ':')) + '\n')
                sys.stdout.flush()

            def reader():
                for line in sys.stdin:
                    line = line.strip()
                    if not line:
                        continue
                    try:
                        c = json.loads(line)
                    except Exception:
                        continue
                    op = c.get('op')
                    if op == 'watch' and c.get('id') and c.get('uuid'):
                        with lock:
                            watches[c['id']] = {
                                'path': resolve(c.get('cwd') or '~', c['uuid']),
                                'uuid': c['uuid'],
                                'off': int(c.get('off') or 0),
                                'z': int(c.get('z') or 0),
                            }
                    elif op == 'unwatch':
                        with lock:
                            watches.pop(c.get('id'), None)
                os._exit(0)  # stdin closed -> client gone

            threading.Thread(target=reader, daemon=True).start()
            emit({'t': 'hello', 'v': 1})
            last_hb = time.time()
            while True:
                now = time.time()
                if now - last_hb >= 20:
                    emit({'t': 'hb'})
                    last_hb = now
                with lock:
                    items = list(watches.items())
                for wid, w in items:
                    try:
                        sz = os.path.getsize(w['path'])
                    except OSError:
                        continue
                    off = w['off']
                    if off < 0:          # "from EOF": client loads its own backlog
                        w['off'] = sz
                        continue
                    adjusted = False
                    if sz < off or (off == 0 and sz > TAIL):
                        off = max(0, sz - TAIL)   # rotation / first sight of a big file
                        adjusted = True
                    if sz <= off:
                        continue
                    try:
                        with open(w['path'], 'rb') as f:
                            f.seek(off)
                            data = f.read(sz - off)
                    except OSError:
                        continue
                    nl = data.rfind(b'\n')
                    if nl < 0:
                        continue          # no complete line yet
                    chunk = data[:nl + 1]
                    new_off = off + nl + 1
                    start = off
                    if adjusted and off > 0:
                        first = chunk.find(b'\n')
                        chunk = chunk[first + 1:]   # drop the partial first line
                        start = off + first + 1     # ...so the chunk starts after it
                    w['off'] = new_off
                    if chunk:
                        if w['z']:
                            emit({'t': 'd', 'id': wid, 'u': w['uuid'], 'f': start, 'o': new_off, 'z': 1,
                                  'b': base64.b64encode(gzip.compress(chunk)).decode()})
                        else:
                            emit({'t': 'd', 'id': wid, 'u': w['uuid'], 'f': start, 'o': new_off,
                                  'b': base64.b64encode(chunk).decode()})
                time.sleep(1.0)
        """.trimIndent()

        internal val ENSURE_STREAMD_COMMAND = buildString {
            append("F=\"${'$'}HOME/.claude-remote/streamd.py\"; ")
            append("if head -c 200 \"${'$'}F\" 2>/dev/null | grep -q '").append(STREAMD_MARKER).append("'; ")
            append("then echo STREAMD_OK; else mkdir -p \"${'$'}HOME/.claude-remote\" && ")
            append("cat > \"${'$'}F\" <<'CRSD_EOF'\n")
            append(STREAMD_SCRIPT)
            append("\nCRSD_EOF\n")
            append("echo STREAMD_INSTALLED; fi")
        }
    }

    /** Install/refresh streamd.py on the server. Idempotent, non-fatal. */
    suspend fun ensureStreamd(sshManager: SshManager) {
        try {
            val sshSession = sshManager.getSession() ?: return
            val out = execReadWithWatchdog(sshSession, ENSURE_STREAMD_COMMAND, totalMs = 15_000)
            FileLogger.log(TAG, "streamd setup: ${out.trim().lineSequence().lastOrNull()}")
        } catch (e: Exception) {
            FileLogger.error(TAG, "streamd setup failed: ${e.message}", e)
        }
    }

    inner class ServerStreamDaemon(val serverId: String) {
        /** sessionId → cwd; the uuid/offset come from the live stream at send time. */
        val specs = java.util.concurrent.ConcurrentHashMap<String, String>()
        @Volatile var live = false
        @Volatile var stdin: java.io.OutputStream? = null
        @Volatile var lastEventAt = 0L
        /** Serializes control-line writes: jsch's channel OutputStream is not
         *  thread-safe, and the hello fan-out fires N watches at once —
         *  concurrent write() calls corrupt the SSH packet framing. */
        val writeMutex = Mutex()
        /** Written under this object's monitor, read by a hand-over's detach (RACS-4/RKCS-6: never a stale value on ARM). */
        @Volatile var job: kotlinx.coroutines.Job? = null
        /** The reader's channel (S4/KCK-3): a hand-over closes it from outside, detached, through [ChannelOpen]. */
        @Volatile var channel: com.jcraft.jsch.Channel? = null
        /** The run id of the reader that owns [live]/[stdin]/[channel] now: a reader detached by a hand-over may unwind after its successor started. */
        @Volatile var run = -1L
        /**
         * RACSc-2: the reader job [job] has decided to end (its loop is over) but is still active: it counts as not running, so a
         * start that comes now launches a successor instead of trusting a job that is about to end. Written under this monitor.
         */
        @Volatile var exiting = false
    }

    /** Under [d]'s monitor: a new reader for [d] (RACSc-2: a job that is ending is no reader). */
    private fun launchReaderLocked(d: ServerStreamDaemon) {
        d.exiting = false
        d.job = scope.launch { runServerStreamDaemon(d) }
    }

    /** Under [d]'s monitor: no reader job runs for [d], or the one there decided to end (RACSc-2). */
    private fun noReaderLocked(d: ServerStreamDaemon): Boolean = d.job?.isActive != true || d.exiting
    private val serverStreamDaemons = java.util.concurrent.ConcurrentHashMap<String, ServerStreamDaemon>()

    // ---- B2c: who pushes a server's deltas (S1), the one door they go through (S3), the CRP route (S2) ----

    /** One per server: the owner automaton + the CRP watches of the server (null while there is no host). */
    private inner class TxServer(val serverId: String) {
        @Volatile var watches: CrpTxWatches? = null
        /**
         * RACSc-1: one order for every call into CT for this server — the checks of a CRP watch and its `watch`/`unwatch` happen
         * together, so a stale `unwatch` never lands after a fresh `watch`. Lock order: `ctOrder` first; under it only the owner's
         * lock, `transcriptLock` and CT's own lock are taken, each briefly and none of them held by a thread that takes `ctOrder`
         * (owner effects run outside the owner's lock; CT's `watch`/`unwatch` only queue and call no listener, RACTc-4).
         */
        val ctOrder = Any()
        val bridged = java.util.concurrent.atomic.AtomicBoolean(false)
        val owner: TxOwner = TxOwner(
            scope = scope,
            // run outside the owner's lock, in order (V2): taking `d` here never meets a thread that holds `d` and wants the owner
            effects = object : TxOwnerEffects {
                override fun stopStreamd() { serverStreamDaemons[serverId]?.let { detachStreamd(it) } }
                override fun startStreamd() {
                    val d = serverStreamDaemons[serverId] ?: return
                    synchronized(d) {
                        if (d.specs.isNotEmpty() && noReaderLocked(d)) launchReaderLocked(d)
                    }
                }
                override fun watchAllOverCrp(attempt: Long) {
                    val d = serverStreamDaemons[serverId] ?: return
                    // R6: the wave order is the order of the calls — the active tab first, then the others
                    val active = tabManager.activeTabId.value
                    val ids = d.specs.keys.toList().sortedBy { if (it == active) 0 else 1 }
                    ids.forEach { watchOverCrp(serverId, it) }
                }
                override fun unwatchAllOverCrp() {
                    val txw = watches ?: return
                    synchronized(ctOrder) { serverStreamDaemons[serverId]?.specs?.keys?.toList()?.forEach { txw.unwatch(it) } }
                }
            },
            graceMs = txGraceMs,
            log = { FileLogger.log(TAG, "tx $serverId $it") },
            released = { streams()?.released == true },
        )
    }
    private val txServers = java.util.concurrent.ConcurrentHashMap<String, TxServer>()
    private fun txServer(serverId: String): TxServer = txServers.getOrPut(serverId) { TxServer(serverId) }

    /** S3: every delta of every path enters here (route token = owner + generation). */
    internal val txSink: TxSinkImpl = TxSinkImpl(
        scope = scope,
        ownerOf = { txServer(it).owner },
        streamOf = { streamOrNull(it) },
        log = { FileLogger.log(TAG, it) },
        serverOf = { tabManager.getTab(it)?.server?.id },
        // TX-5: CT's own counters ride the `tx stats` line of the CRP route
        ctStats = { (txServers[it]?.watches as? CrpTxCounted)?.stats },
    )

    /** `daemonActive` of a session's stream: one question to the owner (S1); a server without an owner entry is streamd's. */
    internal fun daemonActiveFor(serverId: String, sessionId: String): Boolean {
        val live = serverStreamDaemons[serverId]?.live == true
        val tx = txServers[serverId] ?: return live
        return tx.owner.daemonActive(sessionId, live) { tx.watches?.active(it) == true }
    }

    /** The owner of [serverId]'s transcript path (tests, diagnostics). */
    internal fun txOwnerState(serverId: String): TxOwnerState = txServer(serverId).owner.state

    /**
     * Detach streamd without ever waiting for it (KCK-3, KCH-7): cancel the reader job, close its channel from IO through
     * [ChannelOpen] (a blocked `readLine` returns once the channel is closed), join the job for at most 5 s and go on.
     */
    private fun detachStreamd(d: ServerStreamDaemon) {
        val (job, ch) = synchronized(d) {
            val j = d.job
            val c = d.channel
            // The detached run's flags go with it (RACS-4): its finally may not run for minutes behind a stuck readLine, and a
            // successor must not report `live` before its own hello. `run = -1` keeps that late finally off a successor's flags.
            d.live = false
            d.stdin = null
            d.channel = null
            d.run = -1
            j to c
        }
        job?.cancel()
        scope.launch(Dispatchers.IO) {
            if (ch != null) try { ChannelOpen.disconnect(ch) } catch (_: Exception) {}
            if (job != null && withTimeoutOrNull(5_000) { job.join() } == null) {
                FileLogger.log(TAG, "streamd reader of server ${d.serverId} still blocked 5 s after its detach (channel closed)")
            }
        }
    }

    private fun watchOverCrp(serverId: String, sessionId: String) {
        val tx = txServer(serverId)
        val txw = tx.watches ?: return
        // RACSc-1: the checks and the calls into CT in one per-server order, with `unwatchAllOverCrp` and the unregister's unwatch
        synchronized(tx.ctOrder) {
            if (!tx.owner.crpOwns() || tx.owner.pollOnly(sessionId)) return
            val cwd = serverStreamDaemons[serverId]?.specs?.get(sessionId) ?: return
            val stream = synchronized(transcriptLock) { transcriptStreams[sessionId] } ?: return
            val uuid = stream.currentUuid() ?: return
            // read right before each SUB; 0 = the stream has not loaded this uuid's backlog: from EOF, like sendWatch
            txw.watch(sessionId, uuid, cwd) { stream.offsetFor(uuid).let { if (it == 0L) -1L else it } }
            // RKCSb-1/RACSb-1/RACSb-2: a lever-off or hand-over or an unregister may have changed its state after the checks above
            // (its own call into CT then waits for this order and comes after): CT must not keep the wid (V5). Idempotent.
            if (serverStreamDaemons[serverId]?.specs?.containsKey(sessionId) != true || !tx.owner.crpOwns()) txw.unwatch(sessionId)
        }
    }

    /** Hook the server's CRP tx watches to this service (once per server): sink, listener, lever, connection start (N8). */
    private fun bridgeCrp(serverId: String) {
        val host = streams() ?: return
        val tx = txServer(serverId)
        if (!tx.bridged.compareAndSet(false, true)) return
        val txw = host.txWatches(serverId)
        if (txw == null) { tx.bridged.set(false); return }
        tx.watches = txw
        txw.open(txSink, object : CrpTxListener {
            override fun onTxUp(serverId: String, attempt: Long) = txServer(serverId).owner.onTxUp(attempt)
            override fun onTxDown(serverId: String, attempt: Long, cause: CrpCause, end: CrpStreamEnd) =
                txServer(serverId).owner.onTxDown(attempt, end)
            override fun onWidFallback(serverId: String, sessionId: String, cause: String, forLife: Boolean) {
                txServer(serverId).owner.onWidFallback(sessionId, forLife, cause)
                FileLogger.log(TAG, "tx $serverId fallback to poll cause=$cause forLife=$forLife")
            }
        })
        // The lever goes to the owner at once, attached or not (V5). N8: the connection starts without a tagged call, through the
        // gates of `route` (false = a gate refused, Stage A), only while the lever is on AND CRP is attached (KBK-7) — one combined
        // flow, never a wait inside the collector, so a lever-off that comes while CRP attaches is not followed by `ensure` (RKCS-8).
        scope.launch {
            combine(host.streamEnabled(serverId, CrpSt.TX), host.attachedFlow) { on, attached -> on to attached }.collect { (on, attached) ->
                tx.owner.onLever(on)
                if (on && attached) host.ensure(serverId)
            }
        }
    }

    /** Register [sessionId]'s transcript with its server's stream daemon
     *  (starting the daemon if needed) — same TOCTOU discipline as the
     *  notify watcher. Re-invoked on attach and on UUID rotation. */
    fun registerStreamWatch(sessionId: String) {
        val tab = tabManager.getTab(sessionId) ?: return
        while (true) {
            val d = serverStreamDaemons.getOrPut(tab.server.id) { ServerStreamDaemon(tab.server.id) }
            val tx = txServer(tab.server.id)
            // The owner is asked BEFORE the daemon's monitor (V2, RKCS-1): its lock is never taken under `d`. A stale answer is
            // harmless: a reader launched against CRP gets no run (`beginStreamdRun` = null), and the CRP watch below reads again.
            val mayRun = tx.owner.mayRunStreamd()
            val crp = tx.owner.crpOwns()
            betweenOwnerAndDaemonForTest?.invoke(sessionId)
            val registered = synchronized(d) {
                if (serverStreamDaemons[tab.server.id] !== d) return@synchronized false
                d.specs[sessionId] = tab.folder
                // streamd starts only while it owns the path (S1): under CRP a registration is a CRP watch
                if (noReaderLocked(d) && mayRun) launchReaderLocked(d)
                if (d.live && !crp) sendWatch(d, sessionId)
                true
            }
            if (registered) {
                bridgeCrp(tab.server.id)
                // RKCSb-2/RACSb-3: the answers above may be stale by now — a hand-over back to streamd between them and `d` found
                // no spec to start a reader for, or skipped this session's streamd watch. Square up with fresh answers (owner first,
                // never under `d`): a reader if none runs, the streamd watch the stale `crp` skipped, a CRP watch (CSc1 re-checks).
                if (tx.owner.mayRunStreamd()) synchronized(d) {
                    if (serverStreamDaemons[tab.server.id] === d && d.specs.containsKey(sessionId)) {
                        if (noReaderLocked(d)) launchReaderLocked(d)
                        if (crp && d.live) sendWatch(d, sessionId)
                    }
                }
                if (tx.owner.crpOwns()) watchOverCrp(tab.server.id, sessionId)
                return
            }
        }
    }

    /** Tests (RTCSc-1): runs in [registerStreamWatch] between the owner's answers and the daemon's monitor. */
    @Volatile internal var betweenOwnerAndDaemonForTest: ((String) -> Unit)? = null

    private fun sendWatch(d: ServerStreamDaemon, sessionId: String) {
        val cwd = d.specs[sessionId] ?: return
        val stream = synchronized(transcriptLock) { transcriptStreams[sessionId] } ?: return
        val uuid = stream.currentUuid() ?: return
        // offsetFor(uuid) is 0 when the stream hasn't loaded this uuid's
        // backlog yet (startup OR mid-rotation, where the raw offset still
        // belongs to the OLD file — sending that made the daemon skip the new
        // file's head). 0 → ask the daemon to stream from EOF (-1); the
        // client's own poll fetches the backlog and pushLines drops anything
        // that would race it.
        val off = stream.offsetFor(uuid).let { if (it == 0L) -1L else it }
        val cmd = kotlinx.serialization.json.JsonObject(mapOf(
            "op" to JsonPrimitive("watch"),
            "id" to JsonPrimitive(sessionId),
            "cwd" to JsonPrimitive(cwd),
            "uuid" to JsonPrimitive(uuid),
            "off" to JsonPrimitive(off),
            "z" to JsonPrimitive(1), // opt into gzip-compressed deltas
        )).toString()
        sendStreamCmd(d, cmd)
    }

    private fun sendStreamCmd(d: ServerStreamDaemon, line: String) {
        val os = d.stdin ?: return
        scope.launch(Dispatchers.IO) {
            d.writeMutex.withLock {
                try {
                    os.write((line + "\n").toByteArray())
                    os.flush()
                } catch (e: Exception) {
                    FileLogger.log(TAG, "streamd write failed for server ${d.serverId}: ${e.message}")
                }
            }
        }
    }

    private suspend fun runServerStreamDaemon(d: ServerStreamDaemon) {
        val me = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        readStreamd(d)
        // RACSc-2: this job decided to end (no run, no specs, streamd not the owner) and is still active: whoever looks now must
        // not take it for a reader. A start that saw it active a moment ago did nothing, so it looks again itself (owner first,
        // never under `d`): if streamd may run and specs wait, a successor starts.
        val mine = synchronized(d) { (d.job === me).also { if (it) d.exiting = true } }
        if (mine && txServer(d.serverId).owner.mayRunStreamd()) synchronized(d) {
            if (serverStreamDaemons[d.serverId] === d && d.specs.isNotEmpty() && noReaderLocked(d)) launchReaderLocked(d)
        }
    }

    private suspend fun readStreamd(d: ServerStreamDaemon) = kotlinx.coroutines.coroutineScope {
        var attempt = 0
        val owner = txServer(d.serverId).owner
        while (isActive && d.specs.isNotEmpty()) {
            // the run id is the route generation of this reader's deltas (R9); null = streamd may not run (CRP owns, released)
            val run = owner.beginStreamdRun() ?: break
            d.run = run
            var watchdog: kotlinx.coroutines.Job? = null
            try {
                // Routing off: no live tab session yet (mid-reconnect) is a quiet wait, as it always was.
                if (!registry.execActive(d.serverId) && registry.liveServerSession(d.serverId) == null) {
                    kotlinx.coroutines.delay(5_000)
                    continue
                }
                // One LONG permit for the life of the daemon channel (exec transport, else a live tab session).
                registry.useChannel(d.serverId, ExecKind.LONG) { raw ->
                val ch = raw as com.jcraft.jsch.ChannelExec
                var sawHello = false
                ch.setCommand("python3 \"${'$'}HOME/.claude-remote/streamd.py\" 2>/dev/null")
                val stdin = ch.outputStream
                val reader = ch.inputStream.bufferedReader()
                d.channel = ch
                // S4: through ChannelOpen (a late-confirmed open is closed, its slot comes back once settled), on IO
                kotlinx.coroutines.withContext(Dispatchers.IO) { ChannelOpen.connect(ch, 5000, com.clauderemote.connection.ChannelUse("streamd")) }
                // RKCSb-3: a hand-over may have detached this run meanwhile (`run` moved on): the flags are no longer its own
                synchronized(d) { if (d.run == run) d.stdin = stdin }
                d.lastEventAt = System.currentTimeMillis()
                // Heartbeats come every 20 s; 60 s of silence = dead channel
                // even while isConnected still lies — force-close so readLine
                // unblocks and the retry loop reconnects.
                val chRef = ch
                watchdog = launch {
                    while (isActive) {
                        kotlinx.coroutines.delay(20_000)
                        if (System.currentTimeMillis() - d.lastEventAt > 60_000) {
                            FileLogger.log(TAG, "streamd watchdog fired for server ${d.serverId}")
                            // Clear `live` HERE, not only in the finally below:
                            // that one can't run until readLine() unblocks, and
                            // the user's own logs measured 262–429 s between
                            // the watchdog firing and that happening. For all
                            // that time every session on this server believed
                            // deltas were still being pushed and sat on the
                            // 60 s backstop poll instead of its normal cadence.
                            d.live = false
                            try { ChannelOpen.disconnect(chRef) } catch (_: Exception) {}
                            break
                        }
                    }
                }
                while (isActive && ch.isConnected) {
                    // LongReads, not IO: this read blocks for the daemon's life (see LongReads).
                    val line = kotlinx.coroutines.withContext(com.clauderemote.connection.LongReads) {
                        reader.readLine()
                    }
                    if (line == null) {
                        // EOF before any `hello`: the daemon never started (python3 missing,
                        // streamd.py gone or broken) — the bootstrap memo is stale.
                        if (!sawHello) registry.bootstrap?.invalidate(d.serverId)
                        break
                    }
                    d.lastEventAt = System.currentTimeMillis()
                    val obj = try {
                        fetchJson.parseToJsonElement(line) as? kotlinx.serialization.json.JsonObject
                    } catch (_: Exception) { null } ?: continue
                    when (obj["t"]?.jsonPrimitive?.contentOrNull) {
                        "hello" -> {
                            sawHello = true
                            attempt = 0
                            // RKCSb-3: only the run that still owns the daemon's flags turns it live (a detached one may hear a late hello)
                            val mine = synchronized(d) { (d.run == run).also { if (it) d.live = true } }
                            if (mine) {
                                FileLogger.log(TAG, "streamd live for server ${d.serverId} (${d.specs.size} watches)")
                                d.specs.keys.forEach { sendWatch(d, it) }
                            }
                        }
                        "hb" -> { com.clauderemote.util.DataMeter.addPoll(11) }
                        "d" -> {
                            val sid = obj["id"]?.jsonPrimitive?.contentOrNull ?: continue
                            val uuid = obj["u"]?.jsonPrimitive?.contentOrNull ?: continue
                            val off = obj["o"]?.jsonPrimitive?.longOrNull ?: continue
                            // Chunk START offset (streamd v4+). Absent from a
                            // v3 daemon still running from a pre-upgrade
                            // install — the script is only re-read when the
                            // process restarts — so null must keep working and
                            // means "can't tell whether this is contiguous".
                            val from = obj["f"]?.jsonPrimitive?.longOrNull
                            val b64 = obj["b"]?.jsonPrimitive?.contentOrNull ?: continue
                            val gz = obj["z"]?.jsonPrimitive?.longOrNull == 1L
                            val bytes = try {
                                val raw = java.util.Base64.getDecoder().decode(b64)
                                if (gz) java.util.zip.GZIPInputStream(raw.inputStream()).readBytes() else raw
                            } catch (_: Exception) {
                                // the on-wire payload counts even when it cannot be decoded (the sink meters the rest)
                                com.clauderemote.util.DataMeter.addTranscript(b64.length)
                                continue
                            }
                            // S3: one door. Non-blocking — the bounded 5 s hand-over to the stream (and the dedup against the
                            // safety poll) happens on the sink's own worker; a dropped push is backfilled by that poll. No `f` =
                            // F_UNKNOWN, kept as a defensive marker: a 0 would act the same today (RTCS-12, R35).
                            txSink.onDelta(d.serverId, TxRoute(TxVia.STREAMD, run), sid, uuid, from ?: TxSinkImpl.F_UNKNOWN, off, bytes, false, b64.length)
                        }
                        else -> {}
                    }
                }
                }
            } catch (e: ExecUnavailable) {
                if (e.reason == ExecUnavailableReason.NOT_UP && registry.execActive(d.serverId)) {
                    // The exec transport is not up and no tab session can stand in: wait and look again.
                    kotlinx.coroutines.delay(5_000)
                    continue
                }
                // Routing off, a channel that could not be opened, or any other failure: log it and back off.
                FileLogger.error(TAG, "streamd failed for server ${d.serverId}: ${e.message}", e)
            } catch (e: Exception) {
                FileLogger.error(TAG, "streamd failed for server ${d.serverId}: ${e.message}", e)
            } finally {
                watchdog?.cancel()
                // only this reader's own state (a successor's is left alone), never the owner's (CRP) state
                synchronized(d) {
                    if (d.run == run) {
                        d.live = false
                        d.stdin = null
                        d.channel = null
                    }
                }
                // No end-of-run mark for the sink (RKCS-5/RTCS-8): deltas this run queued before its end are delivered, as
                // Stage A did; only a hand-over (the owner's floor) drops a run's deltas.
            }
            // `!mayRunStreamd()` is defensive (RTCS-12/R38): a hand-over cancels this job, and the next turn would get no run anyway
            if (!isActive || d.specs.isEmpty() || !owner.mayRunStreamd()) break
            attempt++
            kotlinx.coroutines.delay((5_000L * attempt).coerceAtMost(60_000L))
        }
        FileLogger.log(TAG, "streamd stopped for server ${d.serverId}")
    }

    // ---- Lock-holding accessors + lifecycle helpers exposed to the facade ----

    /**
     * Reproduces `synchronized(transcriptLock) { transcriptStreams[sessionId] }`
     * for the orchestrator sites that still read a stream (the notify watcher).
     * The raw map + lock stay private — callers only ever get the stream out.
     */
    fun streamOrNull(sessionId: String): TranscriptStream? = synchronized(transcriptLock) { transcriptStreams[sessionId] }

    /** True once [sessionId] has been WORKING at least once since attach. */
    fun hasSeenWork(id: String): Boolean = id in sawWorkSinceAttach

    /** Mark that [id] has WORKED at least once since attach (from updateActivity). */
    fun markWorkSeen(id: String) { sawWorkSinceAttach.add(id) }

    /** emit()'s calibration guard: worked at least once AND window not yet known. */
    fun needsWindowCalibration(id: String): Boolean = id in sawWorkSinceAttach && !contextWindowTokens.containsKey(id)

    /** Calibrate the ctx window from one statusline `ctx:NN%` sighting paired
     *  with the live token count (200k vs 1M tier). [ctxPct] is emit()'s parse. */
    fun calibrateWindow(id: String, ctxPct: Int?) {
        val tokens = latestContextTokens[id]
        if (ctxPct != null && ctxPct in 1..100 && tokens != null && tokens > 0L) {
            val est = tokens.toDouble() / (ctxPct / 100.0)
            contextWindowTokens[id] = if (est > 450_000L) 1_000_000L else 200_000L
        }
    }

    /** Mark [id]'s claudeSessionId confirmed by a server-side probe. */
    fun setConfirmedUuid(id: String, uuid: String) { confirmedUuids[id] = uuid }

    /** Invalidate [id]'s confirmed UUID (tab switch, reconnect, disconnect). */
    fun clearConfirmedUuid(id: String) { confirmedUuids.remove(id) }

    /** True if [id]'s confirmed UUID matches [uuid]. */
    fun isConfirmed(id: String, uuid: String): Boolean = confirmedUuids[id] == uuid

    /** Drop [sessionId]'s derived ctx-% (disconnect). */
    fun clearContextPercent(sessionId: String) {
        _contextPercents.update { it - sessionId }
        _activeModels.update { it - sessionId }
    }

    /**
     * Unregister [sessionId] from its server's stream daemon on disconnect —
     * reproduces the orchestrator's disconnectSession streamd-teardown block
     * verbatim (specs.remove → unwatch if live → cancel the daemon job when the
     * last session leaves), all under the daemon's monitor.
     */
    fun unregisterStreamWatch(serverId: String, sessionId: String) {
        val tx = txServers[serverId]
        // read before the daemon's monitor (V2, RKCS-1)
        val crp = tx?.owner?.crpOwns() == true
        serverStreamDaemons[serverId]?.let { d ->
            synchronized(d) {
                d.specs.remove(sessionId)
                if (!crp && d.live) {
                    sendStreamCmd(d, kotlinx.serialization.json.JsonObject(mapOf(
                        "op" to JsonPrimitive("unwatch"),
                        "id" to JsonPrimitive(sessionId),
                    )).toString())
                }
                if (d.specs.isEmpty() && serverStreamDaemons.remove(serverId, d)) {
                    d.job?.cancel()
                }
            }
        }
        // V5, RKCS-3: CT holds a wid across attempts until it is unwatched — so whatever the owner's state (grace, STOPPED,
        // OFF_CRP, STREAMD), once the bridge exists; idempotent in CT. Outside `d`: never a call into CT under our monitor.
        // RACSc-1: in the per-server order of calls into CT; a registration of the same id that came meanwhile under CRP keeps
        // its watch (its own `watch` stands or follows in this order), so this stale unwatch never lands after it.
        if (tx != null && tx.bridged.get()) synchronized(tx.ctOrder) {
            val again = serverStreamDaemons[serverId]?.specs?.containsKey(sessionId) == true && tx.owner.crpOwns()
            if (!again) tx.watches?.unwatch(sessionId)
        }
    }

    /**
     * Transcript teardown on disconnect — reproduces the orchestrator block
     * VERBATIM and in the same order: remove+stop the stream and cancel the
     * ctx collector inside transcriptLock (so a racing transcriptFlow can't
     * relaunch the collector against the now-stopped stream), then drop the
     * three context maps.
     */
    fun dispose(sessionId: String) {
        synchronized(transcriptLock) {
            transcriptStreams.remove(sessionId)?.let { stream ->
                scope.launch { stream.stop() }
            }
            // Cancel the ctx collector inside the same lock so it can't be
            // relaunched against this now-stopped stream by a racing
            // transcriptFlow.
            contextTokenCollectors.remove(sessionId)?.cancel()
        }
        historyLoader.forget(sessionId)
        latestContextTokens.remove(sessionId)
        contextWindowTokens.remove(sessionId)
        sawWorkSinceAttach.remove(sessionId)
    }
}

/**
 * Model id of the newest assistant message that came from a real model, or
 * null when there is none yet. Skips `<synthetic>` — the rate-limit and
 * transport errors Claude Code logs in the assistant's voice — which would
 * otherwise read as "no model" right after a failed turn.
 */
internal fun latestAssistantModel(entries: List<TranscriptEntry>): String? = latestAnswer(entries)?.model

/** The newest entry a real model wrote, see [latestAssistantModel]. */
internal fun latestAnswer(entries: List<TranscriptEntry>): TranscriptEntry.AssistantText? {
    for (i in entries.indices.reversed()) {
        val e = entries[i] as? TranscriptEntry.AssistantText ?: continue
        if (!e.model.isNullOrBlank() && !e.model.startsWith("<")) return e
    }
    return null
}
