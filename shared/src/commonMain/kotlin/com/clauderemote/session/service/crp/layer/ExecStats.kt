package com.clauderemote.session.service.crp.layer

import com.clauderemote.session.service.crp.conn.CrpLog
import com.clauderemote.util.FileLogger
import java.util.concurrent.ConcurrentHashMap

/**
 * The per-server aggregate of tagged calls (B2a C7, zadání 2J, dodatek D4 KK-08): instead of a line per call, ONE line per
 * server and [WINDOW_MS] — `exec stats server=<id> route=<crp|exec|tab> tag=<t> n= p50= p95= opens= | route=… tag=… …` —
 * for both ways, so Stage A has a baseline from the day this build runs and CRP can be compared with it per tag (A/B by
 * switching crd off per server). The line goes out with the first call after the window; a window without calls writes
 * nothing. Only codes and counts: never a command, its stdout or stdin.
 *
 * `logship` is counted, but neither opens a window nor ends one: its line would be shipped in turn, for ever. Its failures are told
 * only as ` | logship fail=<n>` at the end of the next line.
 */
internal object ExecStats {
    const val WINDOW_MS = 60_000L
    const val CRP = "crp"
    const val EXEC = "exec"
    const val TAB = "tab"

    private class Window {
        /** The first call other than `logship`; null = none yet. */
        var since: Long? = null
        var logshipFails = 0
        val ms = LinkedHashMap<Pair<String, String>, MutableList<Long>>()
    }

    private val windows = ConcurrentHashMap<String, Window>()

    @Volatile internal var sink: (String) -> Unit = { FileLogger.log("ExecChannel", it) }

    /** A tagged call on [serverId] took [ms] over [route] ([CRP] opens no channel, the others one each). */
    fun record(serverId: String, route: String, tag: String, ms: Long, now: Long = System.currentTimeMillis()) {
        val w = windows.computeIfAbsent(serverId) { Window() }
        val line = synchronized(w) {
            w.ms.getOrPut(route to CrpLog.word(tag)) { ArrayList() }.add(ms)
            if (tag == TaggedExec.LOGSHIP) return
            val since = w.since ?: now.also { w.since = it }
            if (now - since < WINDOW_MS) null else render(serverId, w).also { w.ms.clear(); w.since = now; w.logshipFails = 0 }
        }
        line?.let { sink(it) }
    }

    /** A `logship` over crd that did not end well. */
    fun logshipFailed(serverId: String) {
        val w = windows.computeIfAbsent(serverId) { Window() }
        synchronized(w) { w.logshipFails++ }
    }

    private fun render(serverId: String, w: Window): String =
        "exec stats server=$serverId " + w.ms.entries.joinToString(" | ") { (k, v) ->
            val s = v.sorted()
            fun p(q: Double) = s[((s.size - 1) * q).toInt()]
            "route=${k.first} tag=${k.second} n=${s.size} p50=${p(0.5)} p95=${p(0.95)} opens=${if (k.first == CRP) 0 else s.size}"
        } + if (w.logshipFails > 0) " | logship fail=${w.logshipFails}" else ""

    /** Tests only. */
    fun resetForTest() = windows.clear()
}
