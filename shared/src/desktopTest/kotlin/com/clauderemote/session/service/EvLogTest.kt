package com.clauderemote.session.service

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * B2b K4 (dodatek B2bc-1 §3.2, KBK-20, KH-19; D18 class b — `EventSink.kt` and `EvRoute.kt` are new files, killed by the named
 * mutant "a raw `src` in the unknown-source line"): no log line of the ev code carries a line, a word from the wire that did not
 * go through `CrpLog.word`, or an exception's text — only fixed words, codes, counts and the road's name. `CrpLogTest` already
 * walks `crp/` (so `EvRoute.kt` too) with its own rule; `EventSink.kt` lies outside it. The shared dispatch of
 * `NotificationService` logs as before B2b (parity, KH-19 "only new CRP code").
 */
class EvLogTest {
    private val files = listOf(
        "src/commonMain/kotlin/com/clauderemote/session/service/EventSink.kt",
        "src/commonMain/kotlin/com/clauderemote/session/service/crp/layer/EvRoute.kt",
    ).map { File(it) }

    @Test fun noLogLineOfTheEvCodeCarriesDataOrAnExceptionText() {
        val calls = files.flatMap { f -> assertTrue(f.isFile, "${f.path} exists"); logCalls(f.readText()).map { f.name to it } }
        assertTrue(calls.size >= 6, "the scan sees the log calls: $calls")
        // the rule bites
        for (bad in listOf("\"ev x src=\$src\"", "\"ev x \${line}\"", "\"x \${t.message}\"", "TAG, line", "\"a \" + bytes", "msg")) {
            assertNotNull(leak(bad), "the rule must refuse $bad")
        }
        assertNull(leak("\"ev x src=\${CrpLog.word(src)} n=\$attempt\""))
        assertEquals(emptyList(), calls.mapNotNull { (f, a) -> leak(a)?.let { "$f: log($a) — $it" } })
    }

    private companion object {
        val CALL = Regex("""(?<![\w.])(?:FileLogger\.(?:log|error)|log)\(""")
        /** What may be interpolated into a literal: cleaned words, the road's name, counts and times. */
        val ALLOWED_INTERPOLATION = Regex(
            """\$\{(?:CrpLog\.word|word)\([A-Za-z_.]+\)\}|\$\{path\.name\}|\$\{st\.attempt\}|\$\{t\.javaClass\.simpleName\}|""" +
                """\$(?:attempt|overlapMaxMs|reopenAfterMs|route|handovers|gaps|snaps|bounces|replays|unknownNew|UNKNOWN_SRC_MAX)\b""",
        )
        /** The sink's default logger hands on a line built by a checked call. */
        val PASS_THROUGH = setOf("TAG, it")

        fun logCalls(s: String): List<String> = CALL.findAll(s).mapNotNull { m ->
            val lineStart = s.lastIndexOf('\n', m.range.first) + 1
            val before = s.substring(lineStart, m.range.first).trimStart()
            if (before.startsWith("*") || before.startsWith("//") || Regex("""\bfun\s+$""").containsMatchIn(before)) return@mapNotNull null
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

        /** Why [args] may leak, or null: every literal's interpolations are allowed ones, and outside them only `TAG,`/the tag. */
        fun leak(args: String): String? {
            if (args in PASS_THROUGH) return null
            val outside = StringBuilder()
            var i = 0
            var literals = 0
            while (i < args.length) {
                if (args[i] == '"') {
                    val e = literalEnd(args, i)
                    val lit = args.substring(i, e)
                    literals++
                    val rest = ALLOWED_INTERPOLATION.replace(lit, "")
                    if ('$' in rest) return "data in $lit"
                    i = e
                } else { outside.append(args[i]); i++ }
            }
            if (literals == 0) return "not a literal message"
            val idents = Regex("""[A-Za-z_]\w*""").findAll(outside).map { it.value }.filter { it != "TAG" && it != "if" }.toList()
            return if (idents.isEmpty()) null else "composed of ${idents.joinToString()}"
        }
    }
}
