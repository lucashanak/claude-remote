package com.clauderemote.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * Ships the app's [FileLogger] lines to the server, one file per install:
 * `~/.claude-remote/logs/<appId>.log`. Makes the phone's logs readable from
 * the dev box — no adb, no hunting for the device — which is where every
 * "why did notifications misbehave abroad" investigation actually happens.
 *
 * Design: [offer] only appends to a bounded in-memory ring (it is called from
 * inside FileLogger.log — no IO, no logging, or it would recurse). A single
 * loop flushes every [FLUSH_MS] through ONE short exec channel on whatever
 * live pooled SSH session the orchestrator can provide; no connection → the
 * batch is requeued and retried next tick (bounded, oldest lines dropped
 * with a marker). Flush failures are NEVER logged through FileLogger — that
 * would feed the buffer it failed to drain.
 *
 * Over crd ([crdFlush]) a flush goes in pieces of whole lines, each at most [PIECE_BYTES]; every other way it is one call,
 * whole. A piece that did not certainly arrive ends the flush: it and what is behind it go back to the front of the buffer,
 * and the next attempt goes whole through [execFlush].
 */
class LogShipper(
    private val appId: String,
    private val scope: CoroutineScope,
    /** Any live jsch session to the target server, or null when offline. */
    private val liveSession: () -> com.jcraft.jsch.Session?,
    /**
     * Sends one flush through the gated exec transport: runs [remoteAppendCommand] with
     * the payload as stdin, true = delivered, false = no transport / failed (the batch is
     * requeued). When set it replaces [liveSession], so the shipper never opens a channel
     * outside the per-server channel budget.
     */
    private val execFlush: (suspend (cmd: String, stdin: ByteArray) -> Boolean)? = null,
    /**
     * True while the Android app is in the background: then one flush per [BG_FLUSH_MS] at most (an exec every 30 s
     * kept the radio up for diagnostics nobody reads meanwhile), and the buffer ships the moment the app is back.
     */
    private val background: StateFlow<Boolean> = com.clauderemote.session.AppBackground.background,
    /** Asked once per flush, with [execFlush] set: how one piece goes over crd (true = it arrived); null = not over crd now. */
    private val crdFlush: () -> (suspend (cmd: String, stdin: ByteArray) -> Boolean)? = { null },
    /** How long an earlier piece of unknown outcome may still run on the server; while it may, a tick sends nothing. */
    private val holdMs: () -> Long = { 0L },
) {
    private val buffer = ArrayDeque<String>()
    /** A background wait ends early: an error/warning line (what explains a death must not wait 5 min) or a burst. */
    private val flushSoon = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private var dropped = 0
    private val lock = Any()
    /** The flush before this one failed over crd. Only the flush loop touches it. */
    private var skipCrd = false
    private var job: Job? = null

    fun start() {
        if (job?.isActive == true) return
        FileLogger.log(TAG, "Shipping logs to ~/.claude-remote/logs/$appId.log")
        FileLogger.remoteSink = ::offer
        job = scope.launch {
            while (isActive) {
                if (background.value) {
                    // asleep up to BG_FLUSH_MS, cut short by the return to the foreground (which then flushes at once),
                    // an E/W line or a buffer past BG_EARLY_LINES (a burst would overflow MAX_LINES in 5 min)
                    withTimeoutOrNull(BG_FLUSH_MS) {
                        kotlinx.coroutines.flow.merge(background.filter { !it }.map { }, flushSoon.receiveAsFlow()).first()
                    }
                } else {
                    delay(FLUSH_MS)
                }
                try {
                    flush()
                } catch (_: Exception) {
                    // Deliberately silent — see class kdoc.
                }
            }
        }
    }

    /** Buffer-only, called from within FileLogger.log — must not log or block. */
    fun offer(line: String) {
        synchronized(lock) {
            if (buffer.size >= MAX_LINES) {
                buffer.removeFirst()
                dropped++
            }
            buffer.addLast(line)
            if (buffer.size >= BG_EARLY_LINES || isErrorOrWarning(line)) flushSoon.trySend(Unit)
        }
    }

    /** FileLogger's line is `HH:mm:ss.SSS <level>/<tag>: …`. */
    private fun isErrorOrWarning(line: String): Boolean {
        val sp = line.indexOf(' ')
        return sp >= 0 && sp + 2 < line.length && line[sp + 2] == '/' && (line[sp + 1] == 'E' || line[sp + 1] == 'W')
    }

    private suspend fun flush() {
        if (holdMs() > 0) return
        val batch: List<String>
        val droppedNow: Int
        synchronized(lock) {
            if (buffer.isEmpty()) return
            batch = buffer.toList()
            buffer.clear()
            droppedNow = dropped
            dropped = 0
        }
        if (execFlush != null) {
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", java.util.Locale.US).format(java.util.Date())
            val header = "--- flush $stamp ---\n"
            val mark = if (droppedNow > 0) "[shipper dropped $droppedNow lines]\n" else ""
            val crd = if (skipCrd) null else crdFlush()
            skipCrd = false
            val pieces = if (crd == null) null else pieces(header, mark, batch)
            if (crd != null && pieces != null) {
                flushPieces(crd, pieces, droppedNow)
                return
            }
            val payload = buildString {
                append(header).append(mark)
                for (line in batch) append(line)
            }
            val sent = try {
                execFlush.invoke(remoteAppendCommand(appId), payload.toByteArray(Charsets.UTF_8))
            } catch (e: kotlinx.coroutines.CancellationException) {
                requeue(batch, droppedNow)
                throw e
            } catch (_: Exception) {
                false
            }
            if (!sent) requeue(batch, droppedNow)
            return
        }
        val sess = liveSession()
        if (sess == null || !sess.isConnected) {
            requeue(batch, droppedNow)
            return
        }
        try {
            withContext(Dispatchers.IO) {
                val ch = sess.openChannel("exec") as com.jcraft.jsch.ChannelExec
                // Size-cap the remote file on each flush (see REMOTE_CAP_BYTES) so a
                // chatty install can't grow it unbounded.
                ch.setCommand(remoteAppendCommand(appId))
                val os = ch.outputStream
                com.clauderemote.connection.ChannelMeter.connect(ch, 5_000, com.clauderemote.connection.ChannelMeter.LOGSHIP)
                try {
                    // SimpleDateFormat (not java.time) — same minSdk-safe
                    // choice as FileLogger itself.
                    val stamp = java.text.SimpleDateFormat(
                        "yyyy-MM-dd HH:mm:ss Z", java.util.Locale.US
                    ).format(java.util.Date())
                    val header = "--- flush $stamp ---\n"
                    os.write(header.toByteArray(Charsets.UTF_8))
                    if (droppedNow > 0) {
                        os.write("[shipper dropped $droppedNow lines]\n".toByteArray(Charsets.UTF_8))
                    }
                    for (line in batch) os.write(line.toByteArray(Charsets.UTF_8))
                    os.flush()
                    os.close() // EOF → remote `cat` exits
                    // Give cat a moment to drain; bounded so a frozen socket
                    // can't wedge the flush loop.
                    val deadline = System.currentTimeMillis() + 5_000
                    while (!ch.isClosed && System.currentTimeMillis() < deadline) {
                        delay(100)
                    }
                } finally {
                    try { ch.disconnect() } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {
            requeue(batch, droppedNow)
        }
    }

    private class Piece(val lines: List<String>, val bytes: ByteArray)

    /** [batch] cut between its lines, [header] on every piece and [mark] on the first; null = a line fits no piece. */
    private fun pieces(header: String, mark: String, batch: List<String>): List<Piece>? {
        val out = ArrayList<Piece>()
        var lines = ArrayList<String>()
        val bytes = java.io.ByteArrayOutputStream()
        val head = header.toByteArray(Charsets.UTF_8)
        bytes.write(head)
        bytes.write(mark.toByteArray(Charsets.UTF_8))
        for (line in batch) {
            val b = line.toByteArray(Charsets.UTF_8)
            if (head.size + b.size > PIECE_BYTES) return null
            if (bytes.size() + b.size > PIECE_BYTES) {
                out += Piece(lines, bytes.toByteArray())
                lines = ArrayList()
                bytes.reset()
                bytes.write(head)
            }
            bytes.write(b)
            lines += line
        }
        return out + Piece(lines, bytes.toByteArray())
    }

    private suspend fun flushPieces(send: suspend (cmd: String, stdin: ByteArray) -> Boolean, pieces: List<Piece>, droppedNow: Int) {
        var arrived = 0
        try {
            while (arrived < pieces.size && send(remoteAppendCommand(appId), pieces[arrived].bytes)) arrived++
        } finally {
            if (arrived < pieces.size) {
                skipCrd = true
                requeue(pieces.drop(arrived).flatMap { it.lines }, if (arrived == 0) droppedNow else 0)
            }
        }
    }

    /** Put an unflushed batch back at the FRONT, respecting the cap. */
    private fun requeue(batch: List<String>, droppedNow: Int) {
        synchronized(lock) {
            dropped += droppedNow
            val reversed = batch.asReversed()
            for ((i, line) in reversed.withIndex()) {
                if (buffer.size >= MAX_LINES) {
                    // Count EVERY line we're abandoning, not just this one —
                    // the "[dropped N]" marker exists for exactly the offline
                    // investigations where under-counting would mislead.
                    dropped += reversed.size - i
                    break
                }
                buffer.addFirst(line)
            }
        }
    }

    companion object {
        private const val TAG = "LogShipper"
        private const val FLUSH_MS = 30_000L
        private const val BG_FLUSH_MS = 5L * 60 * 1000
        /** Half of [MAX_LINES]: a background burst ships before the ring starts dropping (bursts reach 2495 lines). */
        private const val BG_EARLY_LINES = 500
        private const val MAX_LINES = 1000
        /** The stdin limit of the `logship` tag. */
        internal const val PIECE_BYTES = 16 * 1024
        /**
         * Remote per-device log cap: above [REMOTE_CAP_BYTES] the file is cut back to
         * its last [REMOTE_KEEP_BYTES]. Measured on a real install: 3.75 MB/day
         * (7.96 MB in 2.12 days), so keeping 36 MB guarantees ~9.6 days of history
         * right after a cut (the metrics need at least 7); a cut to half the cap would
         * leave only ~5.3 days. The cap is 40 MB, a 4 MB hysteresis, so the cut (a
         * rewrite of the whole file) happens about every 1.1 days instead of on every
         * flush.
         */
        internal const val REMOTE_CAP_BYTES = 41_943_040L
        internal const val REMOTE_KEEP_BYTES = 37_748_736L

        /**
         * Shell command run on the server for each flush: cap the log, then append
         * stdin. The trim keeps the last [REMOTE_KEEP_BYTES] and drops the first
         * (partial) line so the file starts on a line boundary (`tail -n +2`, which
         * unlike `sed -i` behaves the same on GNU and BSD/macOS).
         */
        internal fun remoteAppendCommand(appId: String): String =
            "D=\"${'$'}HOME/.claude-remote/logs\"; mkdir -p \"${'$'}D\"; F=\"${'$'}D/$appId.log\"; " +
                "if [ -f \"${'$'}F\" ] && [ \"${'$'}(wc -c < \"${'$'}F\")\" -gt $REMOTE_CAP_BYTES ]; then " +
                "tail -c $REMOTE_KEEP_BYTES \"${'$'}F\" | tail -n +2 > \"${'$'}F.tmp\" && " +
                "mv \"${'$'}F.tmp\" \"${'$'}F\"; fi; " +
                "cat >> \"${'$'}F\""
    }
}
