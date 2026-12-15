package com.clauderemote.canarytest

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Dodatek B2bc-2 V1 (K1): the app's code never reads a channel that carries data inside `withTimeout`/`withTimeoutOrNull`.
 * `Channel.receive` cancels at once, so an element handed to a waiting receiver just before the timer fires is lost (a channel
 * without `onUndeliveredElement`): RKBP-1, RKCT-1 lost ev frames and tx pieces that way. Instead:
 * `select { ch.onReceive { … }; onTimeout(ms) { … } }` (it never loses one) or a timer that sends a tick into the same queue.
 *
 * The one named exception: a wake-up `Channel<Unit>(…CONFLATED)` declared in the same file — a lost wake-up only ends the sleep
 * earlier and the caller reads the state again (C0i: `SessionOrchestrator` `jarvisSwitchWake`, `sessionSwitchWake`,
 * `ExecTransportManager` `e.wake`, `JarvisAlerts` `rearm`). The scan reads every `.kt` under `shared/src/commonMain` as text: comments and the
 * content of strings are blanked, a block is found by balanced braces (across lines), and the receiver is the name right before
 * `.receive()`/`.receiveCatching()`.
 *
 * What the scan does NOT see (its limits, dodatek B2bc-3 Kc6, RKKb-3): a read through an index or a call (`q[i].receive()`,
 * `f().receive()`); `for (x in ch)` or `ch.iterator()` inside the block; a read done by a function the block calls (on C0i
 * `CrpRemoteExec` `withTimeoutOrNull { collect(ch, …) }`, whose `collect` calls `receiveCatching` — B2a code where losing an element
 * coincides with the timeout anyway). A wake-up is paired with the receiver by NAME within the file, not by its declaration: a
 * `Channel<Unit>(CONFLATED)` named like a data channel of another class of the same file would excuse that one.
 */
class ChannelReceiveTimeoutGateTest {
    internal data class Hit(val offset: Int, val line: Int, val receiver: String)

    internal companion object {
        private val TIMEOUT = Regex("""\bwithTimeout(?:OrNull)?\s*\(""")
        private val RECEIVE = Regex("""([A-Za-z_][A-Za-z0-9_]*)\s*\.\s*receive(?:Catching)?\s*\(\s*\)""")

        /** `val|var <name> = Channel<Unit>(…CONFLATED)`, qualified or not. */
        private fun wakeUp(name: String) = Regex(
            """\b(?:val|var)\s+${Regex.escape(name)}\s*(?::[^=\n]*)?=\s*(?:[\w.]*\.)?Channel\s*<\s*Unit\s*>\s*\(\s*(?:capacity\s*=\s*)?(?:[\w.]*\.)?CONFLATED\s*\)""",
        )

        private const val CODE = 0
        private const val STR = 1
        private const val RAW = 2
        private const val TEMPLATE = 3

        /** [src] with comments and the content of string and char literals blanked; newlines kept, so lines and braces stay true. */
        fun blank(src: String): String {
            val out = StringBuilder(src)
            fun blankAt(k: Int) { if (k < out.length && out[k] != '\n') out.setCharAt(k, ' ') }
            val modes = ArrayDeque<Int>().apply { addLast(CODE) }
            val depths = ArrayDeque<Int>() // per open template: its own braces
            var i = 0
            while (i < src.length) {
                val c = src[i]
                when (modes.last()) {
                    CODE, TEMPLATE -> when {
                        src.startsWith("//", i) -> while (i < src.length && src[i] != '\n') blankAt(i++)
                        src.startsWith("/*", i) -> {
                            var nest = 0
                            do {
                                when {
                                    src.startsWith("/*", i) -> { nest++; blankAt(i); blankAt(i + 1); i += 2 }
                                    src.startsWith("*/", i) -> { nest--; blankAt(i); blankAt(i + 1); i += 2 }
                                    else -> blankAt(i++)
                                }
                            } while (nest > 0 && i < src.length)
                        }
                        src.startsWith("\"\"\"", i) -> { modes.addLast(RAW); i += 3 }
                        c == '"' -> { modes.addLast(STR); i++ }
                        c == '\'' -> {
                            var j = i + 1
                            if (j < src.length && src[j] == '\\') j += 2 else j++
                            while (j < src.length && src[j] != '\'' && src[j] != '\n') j++
                            for (k in i + 1 until j) blankAt(k)
                            i = j + 1
                        }
                        c == '{' && modes.last() == TEMPLATE -> { depths.addLast(depths.removeLast() + 1); i++ }
                        c == '}' && modes.last() == TEMPLATE -> {
                            val d = depths.removeLast()
                            if (d == 0) { blankAt(i); modes.removeLast() } else depths.addLast(d - 1)
                            i++
                        }
                        else -> i++
                    }
                    else -> when { // STR, RAW
                        modes.last() == STR && c == '\\' -> { blankAt(i); blankAt(i + 1); i += 2 }
                        src.startsWith("\${", i) -> { blankAt(i); blankAt(i + 1); modes.addLast(TEMPLATE); depths.addLast(0); i += 2 }
                        modes.last() == STR && c == '"' -> { modes.removeLast(); i++ }
                        modes.last() == RAW && src.startsWith("\"\"\"", i) -> {
                            i += 3
                            while (i < src.length && src[i] == '"') i++ // `""""` ends with the last three quotes
                            modes.removeLast()
                        }
                        else -> blankAt(i++)
                    }
                }
            }
            return out.toString()
        }

        /** The index of the bracket that closes the one at [open] in [b]; null = never closed. */
        private fun closing(b: String, open: Int, o: Char, c: Char): Int? {
            var depth = 0
            for (k in open until b.length) {
                if (b[k] == o) depth++ else if (b[k] == c && --depth == 0) return k
            }
            return null
        }

        /** Every `X.receive()`/`X.receiveCatching()` inside the block of a `withTimeout(…) { … }`/`withTimeoutOrNull(…) { … }` of [src]. */
        fun receivesUnderTimeout(src: String): List<Hit> {
            val b = blank(src)
            val hits = LinkedHashMap<Int, Hit>() // a block inside another one is seen twice
            for (m in TIMEOUT.findAll(b)) {
                val args = closing(b, m.range.last, '(', ')') ?: continue
                var j = args + 1
                while (j < b.length && b[j].isWhitespace()) j++
                if (j >= b.length || b[j] != '{') continue
                val end = closing(b, j, '{', '}') ?: (b.length - 1)
                for (r in RECEIVE.findAll(b.substring(j, end + 1))) {
                    val at = j + r.range.first
                    hits.getOrPut(at) { Hit(at, b.substring(0, at).count { it == '\n' } + 1, r.groupValues[1]) }
                }
            }
            return hits.values.toList()
        }

        /** The hits of [src] that are no named exception: the receiver is not a wake-up `Channel<Unit>(…CONFLATED)` of [src]. */
        fun violations(src: String): List<Hit> {
            val b = blank(src)
            return receivesUnderTimeout(src).filter { !wakeUp(it.receiver).containsMatchIn(b) }
        }
    }

    private fun lines(src: String) = violations(src).map { it.line to it.receiver }

    @Test fun aDataChannelReadUnderATimeoutOnOneLineIsCaught() {
        val src = """
            suspend fun f(q: Channel<Long>) {
                val x = withTimeoutOrNull(1) { q.receive() }
            }
        """.trimIndent()
        assertEquals(listOf(2 to "q"), lines(src))
    }

    @Test fun aDataChannelReadUnderATimeoutOverSeveralLinesIsCaught() {
        val src = """
            private val inbox = Channel<Msg>(Channel.UNLIMITED)
            suspend fun f(due: Long) {
                val m = withTimeout(due) {
                    val x = 1
                    inbox
                        .receiveCatching()
                }
            }
        """.trimIndent()
        assertEquals(listOf(5 to "inbox"), lines(src))
    }

    @Test fun aConflatedChannelOfAnotherTypeOrAUnitChannelThatIsNotConflatedIsNoWakeUp() {
        val long = """
            private val wake = Channel<Long>(Channel.CONFLATED)
            suspend fun f() { kotlinx.coroutines.withTimeoutOrNull(5) { wake.receive() } }
        """.trimIndent()
        assertEquals(listOf(2 to "wake"), lines(long))
        val unlimited = """
            private val wake = Channel<Unit>(Channel.UNLIMITED)
            suspend fun f() { withTimeoutOrNull(5) { wake.receive() } }
        """.trimIndent()
        assertEquals(listOf(2 to "wake"), lines(unlimited))
    }

    @Test fun aSelectWithOnTimeoutIsTheWayAndPasses() {
        val src = """
            private val inbox = Channel<Msg>(Channel.UNLIMITED)
            suspend fun f(due: Long?) {
                val m = if (due == null) inbox.receive() else select<Msg?> { inbox.onReceive { it }; onTimeout(due) { null } }
                withTimeoutOrNull(5) { delay(1) }
                inbox.receive()
            }
        """.trimIndent()
        assertEquals(emptyList(), lines(src))
    }

    @Test fun aWakeUpChannelOfTheSameFilePasses() {
        val src = """
            private val wake = Channel<Unit>(Channel.CONFLATED)
            class E { val wake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED) }
            suspend fun f(e: E) {
                withTimeoutOrNull(5) { wake.receive() }
                kotlinx.coroutines.withTimeoutOrNull(ms) { e.wake.receive() }
            }
        """.trimIndent()
        assertEquals(2, receivesUnderTimeout(src).size, "both are seen")
        assertEquals(emptyList(), lines(src), "and both are wake-ups")
    }

    @Test fun commentsAndStringsNeitherHideNorInventAHit() {
        val src = """
            // withTimeoutOrNull(1) { q.receive() } in a comment
            /* withTimeout(1) { /* nested */ q.receive() } */
            val s = "withTimeoutOrNull(1) { q.receive() }"
            suspend fun f(q: Channel<Long>) {
                withTimeoutOrNull(1) { log("}"); log("${'$'}{q.size} }"); val c = '}'; q.receive() }
            }
        """.trimIndent()
        assertEquals(listOf(5 to "q"), lines(src))
    }

    /** (c) Kc6 (RTKb-5, G01): a wake-up of the file excuses only a receiver of its own name — a data channel beside it is still caught. */
    @Test fun aWakeUpExcusesOnlyItsOwnNameNotAnotherReceiverOfTheFile() {
        val src = """
            private val wake = Channel<Unit>(Channel.CONFLATED)
            private val inbox = Channel<Msg>(Channel.UNLIMITED)
            suspend fun f() {
                withTimeoutOrNull(5) { wake.receive() }
                withTimeoutOrNull(5) { inbox.receive() }
            }
        """.trimIndent()
        assertEquals(listOf(5 to "inbox"), lines(src))
    }

    /** (c) Kc6 (RTKb-6, G02, G03, G07): nested block comments, an escaped quote and a template with quotes inside are lexed right. */
    @Test fun nestedCommentsEscapedQuotesAndTemplatesWithQuotesAreLexedRight() {
        assertEquals(emptyList(), lines("/* /* x */ withTimeoutOrNull(1) { q.receive() } */"), "G03: the comment ends at the outer `*/`")
        assertEquals(listOf(1 to "q"), lines("""val s = "a\"b"; withTimeoutOrNull(1) { q.receive() }"""), "G07: `\\\"` does not end the string")
        assertEquals(
            listOf(1 to "q"), lines("""log("${'$'}{f("}")}"); withTimeoutOrNull(1) { q.receive() }"""),
            "G02: a string inside a template ends inside it",
        )
        assertEquals(
            listOf(1 to "q"), lines("""log("${'$'}{"\""}"); withTimeoutOrNull(1) { q.receive() }"""),
            "G02: without entering the template its quotes would turn the rest of the line into a string",
        )
    }

    /** (c) V1 on the app's code: green on C0i (the four wake-ups pass by name), red for a data channel read under a timeout. */
    @Test fun noDataChannelIsReadUnderATimeoutInCommonMain() {
        val root = File("src/commonMain")
        assertTrue(root.isDirectory, "run from shared/: ${root.absolutePath}")
        val bad = ArrayList<String>()
        var wakeUps = 0
        for (f in root.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }) {
            val src = f.readText()
            val v = violations(src)
            wakeUps += receivesUnderTimeout(src).size - v.size
            v.forEach { bad += "${f.path}:${it.line}: ${it.receiver}.receive under withTimeout" }
        }
        assertEquals(
            emptyList(), bad,
            "dodatek B2bc-2 V1: read a data channel with select { onReceive; onTimeout } or a tick into the same queue, never in withTimeout",
        )
        assertTrue(wakeUps >= 4, "the scan sees the wake-ups of C0i (it reads the sources): $wakeUps")
    }
}
