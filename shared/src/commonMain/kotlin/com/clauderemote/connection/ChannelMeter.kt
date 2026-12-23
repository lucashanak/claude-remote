package com.clauderemote.connection

import com.clauderemote.util.FileLogger
import com.jcraft.jsch.Channel
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSchException

/**
 * What the channel log says about one SSH channel: [why] it is opened (a fixed word: the tag or kind of an exec, "shell",
 * "sftp-get", ...) and [at], the code that asked for it. Never the command: [why] is dropped unless it looks like a word, and
 * [at] is read off the stack, so nothing a caller passes can end up in the log.
 *
 * Create it where the channel is asked for, before the first suspension: a resumed coroutine no longer has its callers on
 * the stack. Creating one is cheap; the stack is only read once a channel really opened (a call that crd took reads none).
 */
class ChannelUse(why: String) {
    val why: String = if (WORD.matches(why)) why else "?"
    private val stack = Throwable()

    /** `Class.function:line` of the first caller outside the channel layer, or `?`. */
    val at: String
        get() = stack.stackTrace.firstOrNull { f -> outer(f.className) !in LAYER && !f.methodName.endsWith("\$default") }?.let(::place) ?: "?"

    private companion object {
        val WORD = Regex("[A-Za-z][A-Za-z0-9._-]{0,31}")
        /** The classes every channel passes through: they are never the answer to "who". */
        val LAYER = setOf("ChannelUse", "ChannelMeter", "ChannelOpen", "ConnectionRegistry", "RemoteExecKt", "RemoteExec", "PooledRemoteExec")

        fun outer(className: String) = className.substringAfterLast('.').substringBefore('$')

        /** A coroutine body is a class `Outer$function$1` whose method is `invokeSuspend`: the function is in the class name. */
        fun place(f: StackTraceElement): String {
            val nested = f.className.substringAfterLast('.').split('$').drop(1).firstOrNull { it.isNotEmpty() && !it[0].isDigit() }
            val fn = if (f.methodName.startsWith("invoke") && nested != null) nested else f.methodName.substringBefore('$')
            return "${outer(f.className)}.$fn:${f.lineNumber}"
        }
    }
}

/**
 * The meter of what does not go through crd (B7): one log line for every SSH session channel (shell, exec, sftp) the server
 * confirmed, with its reason and place. A refused or unanswered open is no channel and writes nothing here ([ChannelOpen]
 * and the callers log those). [ChannelOpen.connect] reports the channels it opens; the sites that still open with a bare
 * `connect` go through [connect]. `ChannelMeterSitesTest` fails on a site that does neither.
 *
 * Not seen: channels JSch opens inside a port forward, and the ssh of the desktop's own `mosh` client.
 */
internal object ChannelMeter {
    const val TAG = "SshChannel"

    /**
     * The reason of the log shipper's own channel. It gets no line of its own: that line would be the next thing to ship, so
     * an idle app would open a channel every 30 s for ever. Counted instead, the count goes out with the next line.
     */
    const val LOGSHIP = "logship"
    private val logships = java.util.concurrent.atomic.AtomicInteger()

    /** [ch]`.connect(timeoutMs)`, exactly as it was, plus the line. */
    fun connect(ch: Channel, timeoutMs: Int, why: String) = connect(ch, timeoutMs, ChannelUse(why))

    fun connect(ch: Channel, timeoutMs: Int, use: ChannelUse) {
        try {
            ch.connect(timeoutMs)
        } catch (e: Exception) {
            if (confirmed(e)) opened(ch, use)
            throw e
        }
        opened(ch, use)
    }

    /** JSch's `channel request: timeout`: the server confirmed the channel and only the request in it went unanswered. */
    fun confirmed(e: Throwable?): Boolean = e == null || (e is JSchException && e.message?.contains("channel request") == true)

    /** The line of a channel the server confirmed; [late] = after its caller had given up on it. Never throws. */
    fun opened(ch: Channel, use: ChannelUse, late: Boolean = false) {
        try {
            if (use.why == LOGSHIP) { logships.incrementAndGet(); return }
            val shipped = logships.getAndSet(0)
            val type = when (ch) {
                is ChannelShell -> "shell"
                is ChannelSftp -> "sftp"
                is ChannelExec -> "exec"
                else -> "other"
            }
            val host = try { ch.session.host } catch (_: Exception) { "?" }
            FileLogger.log(TAG, "opened $type why=${use.why} at=${use.at} host=$host" + (if (late) " late" else "") +
                if (shipped > 0) " (and $shipped by $LOGSHIP)" else "")
        } catch (_: Exception) {
            // a log line must never cost a channel
        }
    }
}
