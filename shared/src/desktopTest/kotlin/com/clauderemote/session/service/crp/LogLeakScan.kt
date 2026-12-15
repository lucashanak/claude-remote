package com.clauderemote.session.service.crp

/**
 * The scan of the CRP log hygiene (E8, dodatek B2a-2 P9, KH-19), lifted out of `CrpLogTest` (K0.11) so that every lane that adds
 * log lines (the ev and tx sources, `EventSink`) writes its OWN leak test over the same rules without touching a shared file:
 * [logCalls] = the argument text of every log call of a source, [leak] = why such a call may carry a command, data or an
 * exception's text (null = clean).
 */
internal object LogLeakScan {
    /** A log call's argument text, balanced (string literals, also with `${...}`, skipped as a whole). */
    val CALL = Regex("""(?<![\w.])(?:FileLogger\.(?:log|error)|log|note|sink)\(""")
    // a tag goes into a line only through CrpLog.word: a tag that is none of the seven is the caller's text (P9)
    val FORBIDDEN_IN_LITERAL = Regex("""\$\{?(?:cmd|stdin|stdout|out|blob|bytes|frame|hdr|header|body|text|line|msg|tag)\b|\.message\b|\$\{?e\}|\$\{e\.""")
    val FORBIDDEN_IDENT = Regex("""\b(?:cmd|stdin|stdout|out|blob|bytes|frame|hdr|header|body|text|msg|message)\b""")
    /** What may stand outside the literals of a message: joins, conditions, the tag argument and known counters. */
    val ALLOWED_IDENT = setOf("TAG", "if", "else", "let", "held", "end", "byeCode", "code", "null")

    /**
     * Reviewed pass-throughs (whole argument text): the CRP sink lambdas hand on a line built by a checked call
     * (`log = { FileLogger.log("CRP", it) }`), and two pre-B2a lines of `ConnectionRegistry` — the poll-skip line
     * (`src=`, `server=`, `n=` only) and the channel-open failure line (JSch's message of a refused open, no command).
     */
    val PASS_THROUGH = setOf(
        "it", "\"CRP\", it", "\"ExecChannel\", it", "CHANNEL_TAG, line",
        "CHANNEL_TAG, channelOpenFailedLine(source, exitStatus, describeTransport(serverId, session), e)",
    )

    fun logCalls(s: String): List<String> = CALL.findAll(s).mapNotNull { m ->
        val lineStart = s.lastIndexOf('\n', m.range.first) + 1
        val before = s.substring(lineStart, m.range.first)
        if (Regex("""\bfun\s+$""").containsMatchIn(before) || before.trimStart().startsWith("*") || before.trimStart().startsWith("//")) return@mapNotNull null
        var i = m.range.last + 1
        var depth = 1
        val sb = StringBuilder()
        while (i < s.length && depth > 0) {
            val c = s[i]
            if (c == '"') { val e = literalEnd(s, i); sb.append(s, i, e); i = e; continue }
            if (c == '(') depth++ else if (c == ')') { depth--; if (depth == 0) break }
            sb.append(c); i++
        }
        sb.toString().replace(Regex("""\s+"""), " ").trim()
    }.toList()

    /** The index after the string literal starting at [start] (handles `\"` and `${ ... "..." ... }`). */
    fun literalEnd(s: String, start: Int): Int {
        var i = start + 1
        while (i < s.length) {
            when {
                s[i] == '\\' -> i += 2
                s[i] == '$' && i + 1 < s.length && s[i + 1] == '{' -> {
                    var d = 1; i += 2
                    while (i < s.length && d > 0) {
                        if (s[i] == '"') { i = literalEnd(s, i); continue }
                        if (s[i] == '{') d++ else if (s[i] == '}') d--
                        i++
                    }
                }
                s[i] == '"' -> return i + 1
                else -> i++
            }
        }
        return i
    }

    /** Why [args] (a call's argument text) may leak, or null. */
    fun leak(args: String): String? {
        if (args in PASS_THROUGH) return null
        val literals = ArrayList<String>()
        val outside = StringBuilder()
        var i = 0
        while (i < args.length) {
            if (args[i] == '"') { val e = literalEnd(args, i); literals += args.substring(i, e); outside.append("\"S\""); i = e } else { outside.append(args[i]); i++ }
        }
        literals.firstOrNull { FORBIDDEN_IN_LITERAL.containsMatchIn(it) }?.let { return "data in $it" }
        val rest = outside.toString()
        FORBIDDEN_IDENT.find(rest)?.let { return "names ${it.value}" }
        if (literals.isEmpty()) return "not a literal message"
        val idents = Regex("""[A-Za-z_]\w*""").findAll(rest.replace("\"S\"", " ")).map { it.value }.filter { it !in ALLOWED_IDENT }.toList()
        return if (idents.isEmpty()) null else "composed of ${idents.joinToString()}"
    }

}
