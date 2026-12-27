package com.clauderemote.session.service

import com.clauderemote.session.transcript.HISTORY_MAX_ENTRIES
import com.clauderemote.session.transcript.HistoryAnswer
import com.clauderemote.session.transcript.HistoryPhase
import com.clauderemote.session.transcript.HistoryReadCommand
import com.clauderemote.session.transcript.TranscriptStream
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Loads the older part of a conversation when the user asks for it, and keeps what was loaded in all sessions together
 * within [maxChars]: what is over is let go from the session that has been off the screen the longest.
 */
internal class HistoryLoader(
    private val registry: ConnectionRegistry,
    /** Every session's stream by session id. */
    private val streams: () -> Map<String, TranscriptStream>,
    private val scope: CoroutineScope,
    private val maxChars: Long = MAX_CHARS,
    private val partMs: Long = PART_MS,
) {
    private val shownAt = ConcurrentHashMap<String, Long>()
    private val clock = AtomicLong()
    private val fitting = Mutex()
    /** Per session that was told there is no room: what looks whether there is some again. */
    private val roomChecks = ConcurrentHashMap<String, Job>()

    /** The chat of [sessionId] is about to be shown. */
    fun shown(sessionId: String) { shownAt[sessionId] = clock.incrementAndGet() }

    fun forget(sessionId: String) {
        shownAt.remove(sessionId)
        roomChecks.remove(sessionId)?.cancel()
    }

    /** One tap: the part before what is shown. Never repeated by itself after a failure. Returns when it is there or not. */
    suspend fun load(serverId: String, sessionId: String) {
        val stream = streams()[sessionId] ?: return
        val claim = stream.beginHistory() ?: return
        var end = HistoryPhase.FAILED
        try {
            end = withContext(Dispatchers.IO) { loadParts(serverId, stream, claim) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.log(TAG, "older history not loaded: $e")
        } finally {
            stream.endHistory(claim, end)
        }
        withContext(Dispatchers.Default) { fit(sessionId, stream) }
    }

    private suspend fun loadParts(serverId: String, stream: TranscriptStream, claim: Any): HistoryPhase {
        // A part may hold nothing to show (copies of what is there): the tap must still bring something.
        repeat(MAX_PARTS) {
            val req = stream.historyRequest() ?: return HistoryPhase.IDLE
            val res = withHeavyTransfer(serverId, { stream.historyWaits(claim, it) }) {
                execHeavy(registry, serverId, HistoryReadCommand.command(req), partMs, "history")
            } ?: return HistoryPhase.FAILED
            when (val answer = HistoryReadCommand.parse(res.stdout)) {
                is HistoryAnswer.Page -> {
                    val skipped = answer.records.count { it.json == null }
                    if (skipped > 0) FileLogger.log(TAG, "$skipped records over ${HistoryReadCommand.LINE_MAX} bytes left out")
                    val rows = stream.applyHistory(req, answer) ?: return HistoryPhase.IDLE
                    if (stream.entries.value.size >= HISTORY_MAX_ENTRIES) return HistoryPhase.LIMIT
                    if (rows > 0 || answer.from == 0L) return HistoryPhase.IDLE
                }
                HistoryAnswer.Changed -> return HistoryPhase.CHANGED
                HistoryAnswer.Broken -> {
                    FileLogger.log(TAG, "unusable answer: ${res.stdout.length} characters, exit ${res.exitStatus}, ends ${res.stdout.takeLast(24).trim()}")
                    return HistoryPhase.FAILED
                }
            }
        }
        return HistoryPhase.IDLE
    }

    private suspend fun fit(sessionId: String, own: TranscriptStream) = fitting.withLock {
        val all = streams()
        val held = all.mapValues { it.value.releasableChars() }
        var total = held.values.sum()
        for ((id, stream) in all.entries.sortedBy { shownAt[it.key] ?: 0L }) {
            if (total <= maxChars) return@withLock
            if (id == sessionId || stream.shown || held.getValue(id) == 0L) continue
            stream.releaseHistory()
            total -= held.getValue(id) - stream.releasableChars()
            FileLogger.log(TAG, "older history of $id let go: ${held[id]} characters")
        }
        if (total > maxChars) {
            own.historyFull()
            roomChecks.put(sessionId, scope.launch(Dispatchers.Default) { offerWhenThereIsRoom(sessionId, own) })?.cancel()
        }
    }

    /**
     * Room comes back in many ways: another chat leaves the screen, its tab closes, its head is cut, it begins a new
     * conversation. So it is looked for, and only while a session is at the limit.
     */
    private suspend fun offerWhenThereIsRoom(sessionId: String, own: TranscriptStream) {
        while (own.history.value == HistoryPhase.LIMIT && streams()[sessionId] === own) {
            delay(ROOM_CHECK_MS)
            // As [fit] would leave it: the others off the screen let go.
            val held = streams().entries.sumOf { (id, stream) -> if (id == sessionId || stream.shown) stream.releasableChars() else 0L }
            if (held <= maxChars) own.historyRoom()
        }
    }

    companion object {
        private const val TAG = "HistoryLoader"
        /** Loaded text of all sessions together; at most 2 bytes each. */
        const val MAX_CHARS = 24L * 1024 * 1024
        private const val PART_MS = 45_000L
        private const val MAX_PARTS = 4
        const val ROOM_CHECK_MS = 2_000L
    }
}
