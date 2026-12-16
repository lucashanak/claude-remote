package com.clauderemote.session.service

import com.clauderemote.model.SshServer
import com.clauderemote.session.service.StreamdK1Harness.Companion.userLine
import com.clauderemote.session.transcript.TranscriptStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * B2c S5 / KCT-19: the `tx stats` line and every log line of the tx code carry counts and milliseconds only — never a timestamp,
 * cwd, path, a uuid or any text of a line. A static scan of the sources of the sink, the owner and the tx lines of the service,
 * and a dynamic one over a delta full of such data.
 */
class TxLogTest {
    private val base = "src/commonMain/kotlin/com/clauderemote/session/service/"

    /** Interpolated names a tx log line may never contain. */
    private val forbidden = Regex("""\$\{?(?:cwd|path|folder|uuid|chunk|lines?|text|timestamp|ts|item\.u|u)\b|\.message\b|\$\{e\}""")

    private fun logArgs(src: String): List<String> {
        val out = ArrayList<String>()
        val call = Regex("""(?<![\w.])(?:FileLogger\.log\(TAG,|log\()""")
        for (m in call.findAll(src)) {
            var i = m.range.last + 1; var depth = 1; var inStr = false
            val sb = StringBuilder()
            while (i < src.length && depth > 0) {
                val c = src[i]
                if (inStr) { if (c == '\\') { sb.append(c); i++; sb.append(src[i]) } else if (c == '"') inStr = false else sb.append(c) }
                else when (c) { '"' -> inStr = true; '(' -> depth++; ')' -> depth-- }
                if (depth > 0 && !(inStr && c == '"')) { if (!inStr) sb.append(c) }
                i++
            }
            out += sb.toString()
        }
        return out
    }

    @Test fun noTxLogCallInterpolatesAContentLikeName() {
        val sink = File(base + "TxSinkImpl.kt").readText()
        val owner = File(base + "TxOwner.kt").readText()
        val service = File(base + "TranscriptService.kt").readLines().filter { it.contains("FileLogger.log(TAG, \"tx ") || it.contains("log = { FileLogger.log(TAG, \"tx ") }.joinToString("\n")
        val calls = logArgs(sink) + logArgs(owner) + Regex("""\"tx [^\"]*\"""").findAll(service).map { it.value }.toList()
        assertTrue(calls.size >= 5, "the scan sees the log calls: ${calls.size}")
        for (bad in listOf("\"x \$cwd\"", "\"x \${path}\"", "\"x \$uuid\"", "\"x \${e.message}\"", "\"x \${item.u}\"", "\"x \$timestamp\"")) {
            assertTrue(forbidden.containsMatchIn(bad), "the rule must refuse $bad")
        }
        val hits = (listOf(sink, owner).flatMap { logRaw(it) } + Regex("""\"tx [^\"]*\"""").findAll(service).map { it.value }).filter { forbidden.containsMatchIn(it) }
        assertEquals(emptyList(), hits)
    }

    /** The raw text of each log call's remaining line (string templates kept), for the regex above. */
    private fun logRaw(src: String): List<String> =
        src.lines().filter { it.contains("log(") || it.contains("FileLogger.log(") || it.contains("\"tx stats ") }

    @Test fun theStatsLineHasTheSameShapeForBothRoutesAndCarriesNoContent() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val logs = CopyOnWriteArrayList<String>()
            val noop = object : TxOwnerEffects {
                override fun stopStreamd() {}; override fun startStreamd() {}; override fun watchAllOverCrp(attempt: Long) {}
                override fun unwatchAllOverCrp() {}
            }
            val owner = TxOwner(scope, noop)
            val server = SshServer(id = "srv-1", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
            val stream = TranscriptStream(server, "/work", scope).also { it.primeForTest("u-1", 100) }
            val sink = TxSinkImpl(scope, { owner }, { stream }, { logs += it })
            val run = owner.beginStreamdRun()!!
            val secret = """{"type":"user","uuid":"11111111-2222-3333-4444-555555555555","timestamp":"2026-12-10T10:00:00.000Z","cwd":"/srv/secret/project","message":{"role":"user","content":"top secret text"}}""" + "\n"
            assertTrue(sink.onDelta("srv-1", TxRoute(TxVia.STREAMD, run), "s1", "u-1", 100, 100L + secret.length, secret.toByteArray(), false, 42))
            val end = System.currentTimeMillis() + 3_000
            // the worker counts the delta only after the stream took it: flush until its line is there (kolo 3b, a race of this test)
            while (logs.none { it.startsWith("tx stats") } && System.currentTimeMillis() < end) { sink.flushStats(); Thread.sleep(20) }
            val line = logs.single { it.startsWith("tx stats") }
            assertTrue(line.matches(Regex("""tx stats server=srv-1 route=streamd deltas=1 bytes=\d+ wire=42 dropped=0 reset=0 lag_p50=\d+ lag_p95=\d+""")), line)
            for (leak in listOf("secret", "11111111", "2026-12", "/srv", "project", "cwd", "timestamp")) assertFalse(line.contains(leak), "$leak in $line")
            assertTrue(logs.none { it.contains("secret") || it.contains("11111111") }, logs.toString())
        } finally { scope.cancel() }
    }

    @Test fun theStatsWindowIsSixtySecondsAnIdleRouteWritesNothingAndPercentilesComeFromTheLags() {
        var now = 0L
        val logs = ArrayList<String>()
        val st = TxStats("srv-9", "crp", { now }, { logs += it })
        st.delivered(10, 4, false, 100); now = 10_000
        st.delivered(20, 8, true, 300); st.delivered(5, 2, false, null); st.dropped()
        assertEquals(emptyList(), logs, "inside the window nothing is written")
        now = 60_000
        st.delivered(1, 1, false, 200)
        assertEquals(listOf("tx stats server=srv-9 route=crp deltas=4 bytes=36 wire=15 dropped=1 reset=1 lag_p50=200 lag_p95=200"), logs)
        now = 200_000
        st.emit()
        assertEquals(1, logs.size, "nothing counted since: no line")
        st.delivered(1, 1, false, null); now = 300_000; st.dropped()
        assertTrue(logs.last().endsWith("lag_p50=- lag_p95=-"), logs.last())
    }

    // ---- kolo 1b (dodatek B2bc-2 §3.5) ----

    /** CS9 (c), RKCS-9: the service prefixes the owner's lines with `tx <server> `; the owner never writes its own `tx `. */
    @Test fun theOwnersLogLinesCarryNoSecondTxPrefix() {
        val owner = File(base + "TxOwner.kt").readText()
        val literals = Regex("""(?<![\w.])log\("([^"]*)""").findAll(owner).map { it.groupValues[1] }.toList()
        assertTrue(literals.isNotEmpty(), "the scan sees the owner's log calls")
        assertEquals(emptyList(), literals.filter { it.startsWith("tx ") }, "a second `tx ` after the service's `tx <server> `")
        val service = File(base + "TranscriptService.kt").readText()
        assertTrue(service.contains("log = { FileLogger.log(TAG, \"tx \$serverId \$it\") }"), "the service gives the prefix")
    }

    /** CS9 (b; mutant "no idle tick"), RKCS-9: a window that is over is written by the worker's idle tick, not only at the next delta. */
    @Test fun anIdleRoutesWindowIsWrittenByTheWorkersTickWithoutANewDelta() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var now = 0L
            val logs = CopyOnWriteArrayList<String>()
            val noop = object : TxOwnerEffects {
                override fun stopStreamd() {}; override fun startStreamd() {}; override fun watchAllOverCrp(attempt: Long) {}
                override fun unwatchAllOverCrp() {}
            }
            val owner = TxOwner(scope, noop)
            val server = SshServer(id = "srv-1", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
            val stream = TranscriptStream(server, "/work", scope).also { it.primeForTest("u-1", 100) }
            val sink = TxSinkImpl(scope, { owner }, { stream }, { logs += it }, clock = { now }, statsTickMs = 50)
            val run = owner.beginStreamdRun()!!
            val t = userLine("i1") + "\n"
            assertTrue(sink.onDelta("srv-1", TxRoute(TxVia.STREAMD, run), "s1", "u-1", 100, 100L + t.length, t.toByteArray(), false, 3))
            val end = System.currentTimeMillis() + 3_000
            while (stream.entries.value.isEmpty() && System.currentTimeMillis() < end) Thread.sleep(10)
            Thread.sleep(200)
            assertEquals(emptyList(), logs.filter { it.startsWith("tx stats") }, "inside the window")
            now = TxStats.WINDOW_MS
            val end2 = System.currentTimeMillis() + 3_000
            while (logs.none { it.startsWith("tx stats") } && System.currentTimeMillis() < end2) Thread.sleep(10)
            assertTrue(logs.any { it.startsWith("tx stats server=srv-1 route=streamd deltas=1 ") }, logs.toString())
        } finally { scope.cancel() }
    }

    /** CS19 (c), RTCS-7: p50 and p95 are separate order statistics of the window's lags (21 lags: index 10 and 19). */
    @Test fun p50AndP95AreDifferentOrderStatisticsOfTheLags() {
        var now = 0L
        val logs = ArrayList<String>()
        val st = TxStats("srv-9", "crp", { now }, { logs += it })
        for (i in 20 downTo 0) st.delivered(1, 1, false, i * 10L)
        st.emit()
        assertEquals(listOf("tx stats server=srv-9 route=crp deltas=21 bytes=21 wire=21 dropped=0 reset=0 lag_p50=100 lag_p95=190"), logs)
    }

    // ---- kolo 1c (dodatek B2bc-3 §3.5) ----

    /** CSc6 (a1), RKCSb-4: the stats line is built under the stats' monitor and written after it (the logger may take locks). */
    @Test fun theStatsLineIsWrittenOutsideTheStatsMonitor() {
        var now = 0L
        val underMonitor = java.util.concurrent.CopyOnWriteArrayList<String>()
        val logs = java.util.concurrent.CopyOnWriteArrayList<String>()
        lateinit var st: TxStats
        st = TxStats("srv-9", "crp", { now }, { line ->
            val t = Thread { st.tickIdle() }.also { it.isDaemon = true; it.start() }
            t.join(1_000)
            if (t.isAlive) underMonitor += line
            logs += line
        })
        st.delivered(1, 1, false, 10); now = TxStats.WINDOW_MS
        st.dropped()                                    // the event that closes the window
        st.delivered(1, 1, false, null); now = 3 * TxStats.WINDOW_MS
        st.tickIdle()                                   // the worker's idle tick
        st.delivered(1, 1, false, null); st.emit()      // a flush
        st.delivered(1, 1, false, null); now += TxStats.WINDOW_MS
        st.delivered(1, 1, false, null)                 // RTCSc-5 (CS6d): a delivery that closes the window
        assertEquals(4, logs.size, logs.toString())
        assertEquals(emptyList(), underMonitor.toList(), "stats lines written while the stats' monitor was held")
    }

    // ---- TX-5 (b): CT's counters in the line of the CRP route ----

    @Test fun theCrpLineCarriesCtsCountersSinceThePreviousLineAndTheStreamdLineDoesNot() {
        var now = 0L
        val logs = ArrayList<String>()
        val ct = com.clauderemote.session.service.crp.tx.TxSourceStats()
        val st = TxStats("srv-9", "crp", { now }, { logs += it }, ct = { ct })
        ct.pieces = 5; ct.unheld = 2; ct.resets = 1; ct.peakPartialBytes = 700
        st.delivered(10, 10, false, null); st.emit()
        ct.pieces = 8; ct.unheld = 2; ct.peakPartialBytes = 900
        st.delivered(10, 10, false, null); st.emit()
        assertEquals(listOf(
            "tx stats server=srv-9 route=crp deltas=1 bytes=10 wire=10 dropped=0 reset=0 lag_p50=- lag_p95=- unheld=2 pieces=5 ct_resets=1 peak_partial=700",
            "tx stats server=srv-9 route=crp deltas=1 bytes=10 wire=10 dropped=0 reset=0 lag_p50=- lag_p95=- unheld=0 pieces=3 ct_resets=0 peak_partial=900",
        ), logs)
        val plain = ArrayList<String>()
        val sd = TxStats("srv-9", "streamd", { now }, { plain += it }, ct = null)
        sd.delivered(10, 10, false, null); sd.emit()
        assertTrue(plain.single().endsWith("lag_p95=-"), plain.toString())
    }

    /** TX-5: the sink hands CT's counters of the server to the CRP line only (the provider TranscriptService wires). */
    @Test fun theSinkWritesCtsCountersOnlyIntoTheCrpLine() {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        try {
            val logs = java.util.concurrent.CopyOnWriteArrayList<String>()
            val ct = com.clauderemote.session.service.crp.tx.TxSourceStats().also { it.pieces = 4 }
            val noop = object : TxOwnerEffects {
                override fun stopStreamd() {}; override fun startStreamd() {}; override fun watchAllOverCrp(attempt: Long) {}
                override fun unwatchAllOverCrp() {}
            }
            val owner = TxOwner(scope, noop, graceMs = 60_000).also { it.onLever(true); it.onTxUp(1) }
            val sink = TxSinkImpl(scope, { owner }, { null }, { logs += it }, ctStats = { if (it == "srv-1") ct else null })
            assertTrue(sink.onDelta("srv-1", TxRoute(TxVia.CRP, 1), "gone", "u", 0, 2, "x\n".toByteArray(), false, 2))
            val end = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < end && logs.none { it.contains("dropped=1") }) { sink.flushStats(); Thread.sleep(20) }
            val line = logs.single { it.contains("route=crp") }
            assertTrue(line.endsWith(" unheld=0 pieces=4 ct_resets=0 peak_partial=0"), line)
        } finally { scope.cancel() }
    }

    // ---- kolo 3 (dodatek B2bc-5 §2.3). D18 against BASE3 06ea0405 in B2bc-rozhodnuti-TX.md (Kolo 3) ----

    /** RT2c-7 (c, probe of the tests review, mutant M35): the streamd line of the same server never carries CT's counters. */
    @Test fun theStreamdLineOfACrpServerCarriesNoCtCounters() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val logs = CopyOnWriteArrayList<String>()
            val ct = com.clauderemote.session.service.crp.tx.TxSourceStats().also { it.pieces = 4 }
            val noop = object : TxOwnerEffects {
                override fun stopStreamd() {}; override fun startStreamd() {}; override fun watchAllOverCrp(attempt: Long) {}
                override fun unwatchAllOverCrp() {}
            }
            val owner = TxOwner(scope, noop, graceMs = 60_000)
            val run = owner.beginStreamdRun()!!
            val sink = TxSinkImpl(scope, { owner }, { null }, { logs += it }, ctStats = { if (it == "srv-1") ct else null })
            sink.onDelta("srv-1", TxRoute(TxVia.STREAMD, run), "gone", "u", 0, 2, "x\n".toByteArray(), false, 2)
            val end = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < end && logs.none { it.contains("route=streamd") }) { sink.flushStats(); Thread.sleep(20) }
            val line = logs.single { it.contains("route=streamd") }
            assertFalse(line.contains("unheld="), line)
        } finally { scope.cancel() }
    }

    /** RK2c-7 (a1): CT's counters are read before the stats' monitor — the injected lambda never runs under it. */
    @Test fun ctsCountersAreReadOutsideTheStatsMonitor() {
        var now = 0L
        val underMonitor = CopyOnWriteArrayList<Boolean>()
        val ct = com.clauderemote.session.service.crp.tx.TxSourceStats().also { it.pieces = 1 }
        lateinit var st: TxStats
        st = TxStats("srv-9", "crp", { now }, { }, ct = { underMonitor += Thread.holdsLock(st); ct })
        st.delivered(1, 1, false, null); now = TxStats.WINDOW_MS
        st.dropped()                                    // closes the window: the line reads CT's counters
        st.delivered(1, 1, false, null); st.emit()
        st.delivered(1, 1, false, null); now = 3 * TxStats.WINDOW_MS; st.tickIdle()
        assertTrue(underMonitor.isNotEmpty(), "the lambda was asked")
        assertEquals(emptyList(), underMonitor.filter { it }, "CT's counters read while the stats' monitor was held")
    }

    /**
     * RV3TX-3 (c, probe of the verification; mutants N12b/N12a): a window that ends with a delivery (the usual way of the line) and
     * one that ends in the worker's idle tick both carry CT's counters, like `dropped` and `emit`.
     */
    @Test fun everyWayAWindowEndsCarriesCtsCounters() {
        var now = 0L; val lines = ArrayList<String>()
        val ct = com.clauderemote.session.service.crp.tx.TxSourceStats().also { it.pieces = 4 }
        val st = TxStats("srv-9", "crp", { now }, { lines += it }, ct = { ct })
        st.delivered(1, 1, false, null); now += TxStats.WINDOW_MS; st.delivered(1, 1, false, null)
        assertTrue(lines.single().contains(" pieces=4 "), lines.toString())
        ct.pieces = 6
        st.delivered(1, 1, false, null); now += TxStats.WINDOW_MS; st.tickIdle()
        assertEquals(2, lines.size, lines.toString())
        assertTrue(lines.last().contains(" pieces=2 "), lines.toString())
    }
}
