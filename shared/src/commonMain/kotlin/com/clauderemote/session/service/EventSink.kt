package com.clauderemote.session.service

import com.clauderemote.session.service.crp.conn.CrpLog
import com.clauderemote.util.FileLogger
import java.io.BufferedReader
import java.io.StringReader
import java.util.EnumMap

/** Which road a hook-event line came by (R10): Stage A's own `tail -f` channel, or crd's `SUB ev`. */
internal enum class EvPath { STAGE_A, CRP }

/**
 * Where the lines of a server's event tail go, whichever road brought them (B2b K2, dodatek B2bc-1 R9/R10, B2bc-2 V6). One
 * sink per SERVER (it outlives the watcher object), SERIALIZED: one consumer from the reducer to the session lane, however
 * many roads feed it. Everything is per (path, attempt): a clock measured on one road never judges the lines of another,
 * and a late call of an attempt that ended (or was replaced) is dropped. Attempts of a path grow monotonically per server
 * (K10): a road that numbers them again from 1 is refused, with one log line per series. Never blocks beyond the dispatch.
 */
internal interface EventSink {
    /** The road [path] is up on [attempt]; [hooksOn] is the decision made ONCE for this attempt (the command asked for it). */
    fun onLive(serverId: String, path: EvPath, attempt: Long, up: Boolean, hooksOn: Boolean = true)

    /** `skewMs` = device clock minus server clock, `errMs` = how far off that can be; per (path, attempt), never from a PONG. */
    fun onClock(serverId: String, path: EvPath, attempt: Long, skewMs: Long, errMs: Long)

    /**
     * [bytes] = one blob without its frame; split like `readLine` ([splitLikeReadLine]). [src] as on the CRP wire
     * (events|notify|legacy|forget|jarvis), null on Stage A, which has only the prefix. Dispatch is always by PREFIX (V2);
     * [src] only drops what hooks-off must not see and what no one knows.
     */
    fun onLine(serverId: String, path: EvPath, attempt: Long, src: String?, bytes: ByteArray)
}

/** `String.lines` is not `readLine`: this is, byte for byte (`\n`, `\r\n` and a lone `\r` end a line; bad UTF-8 becomes U+FFFD). */
internal fun splitLikeReadLine(bytes: ByteArray): List<String> =
    BufferedReader(StringReader(String(bytes, Charsets.UTF_8))).readLines()

/**
 * Effects that must not run under the lock of the transition that decided them (dodatek B2bc-2 V2): posted under it, run
 * after it, in the order they were posted, by one caller at a time. A second caller that finds the queue being run leaves
 * its effects to that one; nobody waits.
 */
internal class EffectQueue {
    private val queue = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
    private val running = java.util.concurrent.atomic.AtomicBoolean()

    fun post(effect: () -> Unit) { queue.add(effect) }

    fun drain() {
        while (queue.isNotEmpty()) {
            if (!running.compareAndSet(false, true)) return
            try {
                while (true) {
                    val e = queue.poll() ?: break
                    // the class only, never the message (KH-19, KBK-20: EvLogTest); foreign code (W3): a CancellationException
                    // or another Error is its failure like any exception, a VirtualMachineError always goes on
                    try { e() } catch (t: VirtualMachineError) { throw t } catch (t: Throwable) {
                        FileLogger.log("EventSink", "effect failed: ${t.javaClass.simpleName}")
                    }
                }
            } finally { running.set(false) }
        }
    }
}

/** What [WatcherEventSink] needs of the service that owns the server's state (one instance per server). */
internal interface WatcherOps {
    fun stopMarker(line: String, skewMs: Long?)
    /** [path] = the road the line came by: a CRP line of a resume replay holds its notification (KBH-7). */
    fun hookEvent(line: String, skewMs: Long, errMs: Long, path: EvPath)
    fun forgetLine(line: String, skewMs: Long)
    fun jarvisLine(line: String, skewMs: Long)

    /**
     * The one transition of the live state (dodatek B2bc-2 V6), under the service's monitor: [owner] owns it, [live] = that
     * owner's road is up, [jarvisUp] = Jarvis must hold the tail connected (live and the owner's attempt has hooks on). The
     * service changes what differs and POSTS the Jarvis effect; [runEffects] runs it after every lock is let go.
     */
    fun applyOwner(owner: EvPath?, live: Boolean, jarvisUp: Boolean)

    /** Runs the posted effects; called by the sink outside its own monitor. */
    fun runEffects()
}

internal class WatcherEventSink(
    private val ops: WatcherOps,
    private val log: (String) -> Unit = { FileLogger.log(TAG, it) },
) : EventSink {
    private class PathState(val path: EvPath) {
        var attempt = Long.MIN_VALUE
        var up = false
        var skewMs: Long? = null
        var errMs = INITIAL_ERR_MS
        var hooksOn = true
        /** A refused, not-growing attempt was logged; the next accepted one ends the series (RABA-6). */
        var staleLogged = false
    }

    private val paths = EnumMap<EvPath, PathState>(EvPath::class.java)
    private var owner: EvPath? = null
    private val unknownSrcLogged = HashSet<String>()

    /** Lines dropped because their `src` is unknown (RABA-7; counted into `ev stats`, K4). */
    @Volatile var unknownSrcDropped = 0L
        private set

    override fun onLive(serverId: String, path: EvPath, attempt: Long, up: Boolean, hooksOn: Boolean) {
        synchronized(this) {
            val st = paths.getOrPut(path) { PathState(path) }
            if (up) {
                if (attempt <= st.attempt) {
                    if (!st.staleLogged) {
                        st.staleLogged = true
                        log("ev road ${path.name} refused: attempt $attempt is not above ${st.attempt} (an older run or a repeated up)")
                    }
                    return@synchronized
                }
                st.attempt = attempt; st.up = true; st.skewMs = null; st.errMs = INITIAL_ERR_MS; st.hooksOn = hooksOn
                st.staleLogged = false
                // Nobody owns the state: only Stage A's road takes it (W5); CRP gets it only by the hand-over after its
                // `Live` ([setOwner]), never with its backlog. Its own owner's new attempt re-decides Jarvis by ITS hooksOn.
                // A road never takes the state from the other one.
                if (owner == path || (owner == null && path == EvPath.STAGE_A)) publish(path)
            } else {
                if (!st.up || attempt != st.attempt) return@synchronized
                st.up = false
                // The owner's last word: the state goes to Stage A when its road is up (RABA-5), else to nobody — never to
                // CRP before its `Live` (W5).
                if (owner == path) publish(EvPath.STAGE_A.takeIf { it != path && paths[it]?.up == true })
            }
        }
        ops.runEffects()
    }

    /**
     * Hands the live state to [to] (null = nobody), the whole transition at once (V6): live = [to]'s road is up in this
     * sink, Jarvis by its attempt's hooksOn. A road that is not up yet takes the state not-live; its up makes it live.
     * The only way CRP gets the state (W5: `EvRoute` after `Live`).
     */
    fun setOwner(to: EvPath?) {
        synchronized(this) { publish(to) }
        ops.runEffects()
    }

    private fun publish(to: EvPath?) {
        owner = to
        val st = to?.let { paths[it] }
        val live = st?.up == true
        ops.applyOwner(to, live, live && st!!.hooksOn)
    }

    override fun onClock(serverId: String, path: EvPath, attempt: Long, skewMs: Long, errMs: Long) = synchronized(this) {
        val st = current(path, attempt) ?: return@synchronized
        st.skewMs = skewMs; st.errMs = errMs
    }

    override fun onLine(serverId: String, path: EvPath, attempt: Long, src: String?, bytes: ByteArray) = synchronized(this) {
        val st = accepted(path, attempt, src) ?: return@synchronized
        for (line in splitLikeReadLine(bytes)) dispatch(st, line)
    }

    /** Stage A's line: `readLine` already split it, so it is dispatched as it is (RKBA-6: no second split). */
    fun onSplitLine(serverId: String, path: EvPath, attempt: Long, line: String) = synchronized(this) {
        val st = accepted(path, attempt, null) ?: return@synchronized
        if (line.isNotEmpty()) dispatch(st, line)
    }

    private fun accepted(path: EvPath, attempt: Long, src: String?): PathState? {
        val st = current(path, attempt) ?: return null
        if (src != null) {
            if (src !in KNOWN_SRC) {
                unknownSrcDropped++
                if (unknownSrcLogged.size < UNKNOWN_SRC_MAX) {
                    // the cleaned word, never the wire string: 16 of those could be 16 frames (RKBAb-6)
                    if (unknownSrcLogged.add(CrpLog.word(src))) {
                        log("ev line of an unknown source dropped (src=${CrpLog.word(src)})")
                        if (unknownSrcLogged.size == UNKNOWN_SRC_MAX) log("ev: $UNKNOWN_SRC_MAX unknown sources seen, no more are logged")
                    }
                }
                return null
            }
            if (!st.hooksOn && src != SRC_NOTIFY && src != SRC_LEGACY) return null
        }
        return st
    }

    private fun current(path: EvPath, attempt: Long): PathState? = paths[path]?.takeIf { it.up && it.attempt == attempt }

    /** The old loop's branching, unchanged: with hooks off only the Stop marker is understood. */
    private fun dispatch(st: PathState, line: String) {
        if (st.hooksOn) {
            if (line.startsWith(HookEventLine.PREFIX)) { ops.hookEvent(line, st.skewMs ?: 0L, st.errMs, st.path); return }
            if (line.startsWith("[") && line.contains("] forget:")) { ops.forgetLine(line, st.skewMs ?: 0L); return }
            if (line.startsWith(JarvisAlertLine.PREFIX + " ")) { ops.jarvisLine(line, st.skewMs ?: 0L); return }
        }
        if (!line.startsWith("claude-remote-notify")) return
        ops.stopMarker(line, st.skewMs)
    }

    internal companion object {
        const val TAG = "EventSink"
        const val INITIAL_ERR_MS = 1_000L
        const val SRC_NOTIFY = "notify"
        const val SRC_LEGACY = "legacy"
        /** How many distinct unknown `src` words are remembered (and logged) at most (RABA-7). */
        const val UNKNOWN_SRC_MAX = 16
        val KNOWN_SRC = setOf("events", SRC_NOTIFY, SRC_LEGACY, "forget", "jarvis")
    }
}
