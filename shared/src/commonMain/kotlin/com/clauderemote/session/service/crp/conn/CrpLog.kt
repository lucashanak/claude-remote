package com.clauderemote.session.service.crp.conn

/**
 * Log hygiene of the CRP client (spec §7.6, dodatek D9 KH-19): `CRP <server> …` lines carry codes and counts, never the
 * content of a command, its stdout or stdin. A word that comes from the other side or from a command (a deny rule, a
 * BYE/ERR code) is cut to [WORD_MAX] characters of `[A-Za-z0-9:._-]`; `WELCOME.srv` only to [SRV_MAX] characters without
 * control characters, line/paragraph separators and format characters (bidi overrides U+202A–202E, U+2066–2069 would
 * reorder the mirrored log line, RK-12) — erratum E3: it is logged, never parsed.
 */
internal object CrpLog {
    const val WORD_MAX = 32
    const val SRV_MAX = 64

    fun word(s: String?): String =
        (s ?: "").take(WORD_MAX).map { c ->
            if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == ':' || c == '.' || c == '_' || c == '-') c else '_'
        }.joinToString("")

    fun srv(s: String?): String =
        (s ?: "").filter { !it.isISOControl() && it != '\u2028' && it != '\u2029' && it.category != CharCategory.FORMAT }.take(SRV_MAX)

    /** The end of a line that names the way of a connection; nothing when there is only one ([CrpTransport.way]). */
    fun path(way: String?): String = if (way == null) "" else " path=${word(way)}"
}

/**
 * At most one line per key and [windowMs]: the first occurrence is written at once, later ones within the window are
 * counted and the count goes out with the next line written after the window (a refused tag every 15 s must not flood
 * the log that is mirrored to the server).
 */
internal class CrpLogLimiter(private val clock: () -> Long, private val windowMs: Long = 60_000) {
    private class Slot(var at: Long, var suppressed: Int)

    private val slots = HashMap<String, Slot>()

    /** null = do not write this line; otherwise how many lines of [key] were held back since the last one written. */
    @Synchronized
    fun admit(key: String): Int? {
        val now = clock()
        val s = slots[key] ?: return 0.also { slots[key] = Slot(now, 0) }
        if (now - s.at >= windowMs) {
            val n = s.suppressed
            s.at = now
            s.suppressed = 0
            return n
        }
        s.suppressed++
        return null
    }
}
