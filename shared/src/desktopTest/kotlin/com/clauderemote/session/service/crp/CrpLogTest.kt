package com.clauderemote.session.service.crp

import com.clauderemote.session.service.crp.layer.ExecStats
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * B2a C7/E8 (KHC-12, KH-19): the `exec stats` line (one per server and minute, both ways) and a static check that no log
 * line of the CRP code carries a command, its stdin/stdout, a frame or an exception message — only tags, codes, counts
 * and times.
 */
class CrpLogTest {
    private val lines = ArrayList<String>()
    private val saved = ExecStats.sink

    @BeforeTest fun setUp() { ExecStats.resetForTest(); ExecStats.sink = { lines += it } }
    @AfterTest fun tearDown() { ExecStats.resetForTest(); ExecStats.sink = saved }

    @Test fun oneLinePerServerAndMinuteForBothWays() {
        ExecStats.record("srv-1", ExecStats.CRP, "health", 12, now = 0)
        ExecStats.record("srv-1", ExecStats.CRP, "health", 30, now = 1_000)
        ExecStats.record("srv-1", ExecStats.EXEC, "health", 400, now = 2_000)
        ExecStats.record("srv-2", ExecStats.TAB, "git.status", 900, now = 3_000)
        assertEquals(emptyList(), lines, "nothing within the window")
        ExecStats.record("srv-1", ExecStats.EXEC, "health", 500, now = 60_000)
        assertEquals(
            listOf("exec stats server=srv-1 route=crp tag=health n=2 p50=12 p95=12 opens=0 | route=exec tag=health n=2 p50=400 p95=400 opens=2"),
            lines,
        )
        ExecStats.record("srv-1", ExecStats.EXEC, "health", 1, now = 61_000)
        assertEquals(1, lines.size, "the next window starts at the line")
        ExecStats.record("srv-2", ExecStats.TAB, "git.status", 100, now = 63_000)
        assertEquals("exec stats server=srv-2 route=tab tag=git.status n=2 p50=100 p95=100 opens=2", lines.last())
    }

    @Test fun aHostileTagIsAWordInTheLine() {
        ExecStats.record("srv-1", ExecStats.CRP, "a b\$(id)", 1, now = 0)
        ExecStats.record("srv-1", ExecStats.CRP, "a b\$(id)", 1, now = 60_000)
        assertTrue(lines.single().matches(Regex("""exec stats server=srv-1 route=crp tag=[A-Za-z0-9:._-]{1,32} n=2 p50=1 p95=1 opens=0""")), lines.single())
    }

    /**
     * E8 + dodatek B2a-2 P9 (RK-9): no log call under `crp/` (but the installer) or `ConnectionRegistry.kt` carries a
     * command, data or an exception's text. EVERY string literal of a call is checked (not only the first), and outside
     * the literals a call may hold nothing that names such data — nor be a text composed elsewhere (`log(msg)`, `log("CRP " +
     * line)`): its message is literals joined by `+`/`if`/`?:` or one of the reviewed pass-throughs in [PASS_THROUGH].
     */
    @Test fun noLogLineCarriesCommandsDataOrExceptionTexts() {
        val roots = listOf(
            File("src/commonMain/kotlin/com/clauderemote/session/service/crp"),
            File("src/commonMain/kotlin/com/clauderemote/session/service/ConnectionRegistry.kt"),
        )
        val files = roots.flatMap { r -> if (r.isFile) listOf(r) else r.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .filter { "/install/" !in it.path }   // the installer (celek 1) has its own reviewed log lines
        assertTrue(files.size > 10, "found the CRP sources: ${files.size}")
        val calls = files.flatMap { f -> logCalls(f.readText()).map { f.name to it } }
        assertTrue(calls.size >= 15, "the scan sees the log calls: ${calls.size}")
        // the rule bites on what RK-9 named
        for (bad in listOf("\"CRP \$serverId rpc \$cmd\"", "\"x \${e.message}\"", "\"CRP \" + cmd", "msg", "\"a\", \"ok\" + \"\$stdout\"")) {
            assertTrue(leak(bad) != null, "the rule must refuse $bad")
        }
        assertNull(leak("\"CRP \$serverId rpc \${CrpLog.word(tag)} ms=\$ms\" + if (held > 0) \" repeated=\$held\" else \"\""))
        val hits = calls.mapNotNull { (f, args) -> leak(args)?.let { "$f: log($args) — $it" } }
        assertEquals(emptyList(), hits)
    }

    private companion object {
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
}
