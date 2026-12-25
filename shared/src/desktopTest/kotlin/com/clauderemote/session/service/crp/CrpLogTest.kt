package com.clauderemote.session.service.crp

import com.clauderemote.session.service.crp.layer.ExecStats
import com.clauderemote.session.service.crp.LogLeakScan.leak
import com.clauderemote.session.service.crp.LogLeakScan.logCalls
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

    /** Batch B7: a line caused by shipping the log would be shipped in turn. */
    @Test fun logshipNeitherOpensNorEndsAWindow() {
        for (t in 0..3_600L step 30) ExecStats.record("srv-1", ExecStats.CRP, "logship", 5, now = t * 1_000)
        repeat(3) { ExecStats.logshipFailed("srv-1") }
        ExecStats.logshipFailed("srv-2")
        assertEquals(emptyList(), lines, "an hour of nothing but logship")
        ExecStats.record("srv-1", ExecStats.CRP, "health", 7, now = 3_600_000)
        assertEquals(emptyList(), lines, "the window opens with this call, not with the first logship")
        ExecStats.record("srv-1", ExecStats.CRP, "logship", 5, now = 3_700_000)
        assertEquals(emptyList(), lines, "the window is over, logship does not write the line")
        ExecStats.record("srv-1", ExecStats.CRP, "health", 9, now = 3_700_001)
        assertEquals(
            listOf("exec stats server=srv-1 route=crp tag=logship n=122 p50=5 p95=5 opens=0 | route=crp tag=health n=2 p50=7 p95=7 opens=0 | logship fail=3"),
            lines,
        )
        ExecStats.record("srv-1", ExecStats.CRP, "health", 1, now = 3_770_000)
        assertEquals("exec stats server=srv-1 route=crp tag=health n=1 p50=1 p95=1 opens=0", lines.last(), "told once")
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
}
