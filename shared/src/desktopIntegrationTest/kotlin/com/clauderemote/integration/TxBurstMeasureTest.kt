package com.clauderemote.integration

import com.clauderemote.integration.testsupport.ThrottleRelay
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.TmuxProbes
import com.clauderemote.session.service.TxVia
import com.clauderemote.session.service.crp.layer.CrpRouted
import com.clauderemote.session.service.crp.layer.TaggedExec
import kotlinx.coroutines.runBlocking
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.rules.Timeout
import org.junit.runner.Description
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.test.assertTrue

/**
 * TX-2 = P5 (dodatek 1 §3.6, dodatek B2bc-4 §1.3, dodatky B2bc-5 §1.1 and B2bc-6 §1): 51 watches with non-zero offsets catch up
 * over ONE CRP connection through a 1 Mbit/s [ThrottleRelay] — once with gzip on compressible lines, once on incompressible ones.
 * Two kinds of limits, reported apart (RA3TX-4), each on its own `P5 HARD` / `P5 LATENCY` line and in the failure:
 *  - HARD — red is a regression: crd logs no `conn-overflow` (stdout of `crd serve` and its `crd.log`), the connection never
 *    drops, no `hung`, every backlog arrives whole and over CRP, no probe fails or falls to Stage A. Mutant "waves off"
 *    (`TxLimits.WAVE_K` = ∞) ⇒ red here.
 *  - LATENCY — the target, met since crd 0.2.2 (`docs/connection.md`, P5; 0.2.1 had p95 ~13 s on the incompressible run): for
 *    BOTH runs the `probe.has-session` round trips during the burst keep p95 ≤ the p95 without the burst
 *    (measured in the same run) + [P95_OVER_BASELINE_MS] and max ≤ [MAX_MS].
 *
 * Outside the normal integration run: the filter of C0i-5 in `shared/build.gradle.kts` excludes this class unless
 * `-PcrBurst=true` (`--tests '*TxBurstMeasureTest'` ⇒ tests 1, skipped 0). Cap 20 min, rule 1.5 ×.
 */
class TxBurstMeasureTest {
    companion object {
        @get:ClassRule @JvmStatic val classTimeout: Timeout = Timeout.seconds(1_800)
        private const val STAGE_A = -1L
        private const val FAILED = -2L
        private const val MAX_IN_FLIGHT = 4
        /** P5: p95 during the burst at most this much over the baseline p95 (dodatek B2bc-5 §1.1). */
        private const val P95_OVER_BASELINE_MS = 1_500L
        /** P5: no round trip during the burst over this (dodatek B2bc-5 §1.1). */
        private const val MAX_MS = 3_000L
    }

    private var rig: TxCrdRig? = null
    private var relay: ThrottleRelay? = null

    @get:Rule val dumpOnFailure = object : TestWatcher() {
        override fun failed(e: Throwable?, description: Description?) { rig?.let { println(it.dump()) } }
        override fun finished(description: Description?) { try { rig?.close() } finally { relay?.close() } }
    }

    private fun uuid(run: Int, n: Int) = "%08x-0000-4000-8000-%012x".format(0xc0000000L + run * 1000 + n, n)

    private fun line(id: String, compressible: Boolean, rnd: java.util.Random): String {
        val body = if (compressible) "the same words again and again ".repeat(60)
        else java.util.Base64.getEncoder().encodeToString(ByteArray(1_400).also { rnd.nextBytes(it) })
        return """{"type":"assistant","uuid":"$id","timestamp":"2026-12-15T10:00:00.000Z","message":{"role":"assistant","content":"$body"}}""" + "\n"
    }

    private fun p95(xs: List<Long>): Long = xs.sorted().let { it[((it.size - 1) * 95) / 100] }

    /** One has-session over CRP: its round trip in ms; [STAGE_A] = the layer took Stage A, [FAILED] = the rpc failed. */
    private fun probe(r: TxCrdRig): Long = runBlocking {
        val t0 = System.nanoTime()
        try {
            when (r.layer.route(r.serverId, TaggedExec.HAS_SESSION, TmuxProbes.hasSessionCmd(SshdFixture.KEEPALIVE_SESSION), null, 30_000, periodic = false)) {
                is CrpRouted.Done -> (System.nanoTime() - t0) / 1_000_000
                is CrpRouted.StageA -> STAGE_A
            }
        } catch (e: ExecUnavailable) {
            println("P5 probe failed after ${(System.nanoTime() - t0) / 1_000_000} ms: ${e.message}")
            FAILED
        }
    }

    /**
     * A probe started every [everyMs] while [busy] holds, on its own thread (a slow answer never delays the next start), at most
     * [MAX_IN_FLIGHT] at once (an interactive user does not stack more; a start over it is skipped and counted in [skipped]); the
     * results of the probes that started in that time.
     */
    private fun probing(r: TxCrdRig, everyMs: Long, skipped: IntArray = IntArray(1), busy: () -> Boolean): List<Long> {
        val pool = Executors.newFixedThreadPool(MAX_IN_FLIGHT)
        val got = ArrayList<Future<Long>>()
        try {
            while (busy()) {
                if (got.count { !it.isDone } < MAX_IN_FLIGHT) got += pool.submit<Long> { probe(r) } else skipped[0]++
                Thread.sleep(everyMs)
            }
            return got.map { it.get(60, TimeUnit.SECONDS) }
        } finally { pool.shutdownNow() }
    }

    /** 51 sessions SUBscribed at non-zero offsets with [backlog] bytes behind each; probes while they catch up. */
    private fun run(r: TxCrdRig, run: Int, compressible: Boolean, backlog: Int, baseline: Long, hard: MutableList<String>, latency: MutableList<String>): String {
        val rnd = java.util.Random(run.toLong())
        val ids = (0 until 51).map { "b${run}x$it" }
        val files = ids.mapIndexed { i, id ->
            val f = r.transcript(uuid(run, i))
            val sb = StringBuilder()
            sb.append(line("$id-head", compressible, rnd))
            val off = sb.length
            while (sb.length - off < backlog) sb.append(line("$id-${sb.length}", compressible, rnd))
            f.writeText(sb.toString())
            f to off.toLong()
        }
        val wire0 = relay!!.down.get()
        val t0 = System.nanoTime()
        ids.forEachIndexed { i, id -> r.addSession(id, uuid(run, i), files[i].second) }
        val deadline = System.nanoTime() + 900_000_000_000L
        val done = { ids.withIndex().all { (i, id) -> r.crpRecs(id).lastOrNull()?.o == files[i].first.length() } }
        val skipped = IntArray(1)
        val all = probing(r, 500, skipped) { !done() && System.nanoTime() < deadline }
        // no throw here (RA3bTX-5): the verdict lines at the end say why (an overflow, a dropped connection)
        if (!done()) hard += "run $run: the 51 backlogs did not arrive in 15 min: ${ids.count { r.crpRecs(it).isNotEmpty() }} started"
        val ms = (System.nanoTime() - t0) / 1_000_000
        val wire = relay!!.down.get() - wire0
        for ((i, id) in ids.withIndex()) {
            val f = files[i].first
            val got = java.io.ByteArrayOutputStream().also { o -> r.crpRecs(id).forEach { o.write(it.bytes) } }.toByteArray()
            if (!got.contentEquals(f.readBytes().copyOfRange(files[i].second.toInt(), f.length().toInt()))) hard += "run $run: $id: the backlog is not whole"
        }
        val during = all.filter { it >= 0 }.sorted()
        val stageA = all.count { it == STAGE_A }
        val failed = all.count { it == FAILED }
        val p = if (during.isEmpty()) -1 else p95(during)
        val summary = "run=$run gzip_data=$compressible backlog=${51L * backlog} B in $ms ms, wire=$wire B, probes=${during.size} " +
            "(stageA=$stageA failed=$failed skipped_at_${MAX_IN_FLIGHT}_in_flight=${skipped[0]}), p50=${during.getOrNull(during.size / 2)} ms, p95=$p ms, max=${during.lastOrNull()} ms (baseline p95 $baseline ms)"
        println("P5 $summary")
        if (during.size < 5) hard += "fewer than 5 probes during the burst: $summary"
        if (stageA != 0 || failed != 0) hard += "a probe fell to Stage A or failed: $summary"
        if (p > baseline + P95_OVER_BASELINE_MS) latency += "p95 of probe.has-session during the burst > baseline + $P95_OVER_BASELINE_MS ms: $summary"
        if ((during.lastOrNull() ?: 0L) > MAX_MS) latency += "a probe.has-session during the burst took over $MAX_MS ms: $summary"
        ids.forEach { r.svc.unregisterStreamWatch(r.serverId, it) }
        return summary
    }

    @Test fun fiftyOneWatchesCatchUpOverOneMbitWithoutOverflowDropsOrSlowProbes() {
        val r = TxCrdRig(crpPort = { fx -> ThrottleRelay(fx.port).also { relay = it }.port }).also { rig = it }
        // the connection up (a has-session starts it) and a baseline without the burst, through the same relay, probed the same way
        waitUntil(60_000, "CRP answers") { probe(r) >= 0 }
        val n = intArrayOf(0)
        val base = probing(r, 250) { n[0]++ < 40 }.filter { it >= 0 }
        assertTrue(base.size >= 30, "baseline probes: ${base.size}")
        val baseline = maxOf(p95(base), 1L)
        println("P5 baseline p95=$baseline ms over ${base.size} probes")
        val hard = ArrayList<String>(); val latency = ArrayList<String>()
        val a = run(r, 1, compressible = true, backlog = 1 shl 20, baseline = baseline, hard = hard, latency = latency)
        val b = run(r, 2, compressible = false, backlog = 1 shl 20, baseline = baseline, hard = hard, latency = latency)
        val crd = (r.fx.daemonOut?.readTextOrEmpty() ?: "") + r.crdLog()
        println("P5 crd.log conn lines:\n" + r.crdLog().lines().filter { "conn-" in it }.joinToString("\n"))
        if ("conn-overflow" in crd) hard += "crd logged conn-overflow: ${crd.lines().filter { "overflow" in it }.take(5)}"
        if (r.downs().isNotEmpty()) hard += "the connection dropped: ${r.downs()}"
        if (r.logs.any { "hung" in it }) hard += "hung: ${r.logs.filter { "hung" in it }}"
        if (r.ups() != 1) hard += "ups=${r.ups()}, want 1"
        if (r.recs.isEmpty() || r.recs.any { it.route.via != TxVia.CRP }) hard += "CT's deltas are not TxVia.CRP"
        val d = r.flushStats("crp")
        if (d <= 0) hard += "tx stats route=crp deltas=$d"
        println("P5 RESULT\n$a\n$b\ncrp_deltas=$d conn_overflow=${"conn-overflow" in crd} downs=${r.downs().size} hung=${r.logs.count { "hung" in it }}")
        val verdict = "P5 HARD (red = a regression): ${hard.ifEmpty { listOf("ok") }.joinToString("\n  ")}\n" +
            "P5 LATENCY (red = the target of docs/connection.md is missed): ${latency.ifEmpty { listOf("ok") }.joinToString("\n  ")}"
        println(verdict)
        assertTrue(hard.isEmpty(), verdict)
        assertTrue(latency.isEmpty(), verdict)
    }

    /**
     * B3 N2: 51 watches with [backlog] incompressible bytes each over a link of [rate] B/s; from [pauseAt] ms the link carries nothing for
     * [pauseMs]. Watched for [secs] s: the connection never drops, crd never times a write out, and bytes keep arriving afterwards.
     */
    private fun slowLink(name: String, rate: Long, backlog: Int, secs: Int, pauseAt: Long = -1, pauseMs: Long = 0) {
        val r = TxCrdRig(crpPort = { fx -> ThrottleRelay(fx.port, downBytesPerSec = rate, upBytesPerSec = rate).also { relay = it }.port }).also { rig = it }
        r.addSession("warm", uuid(9, 999).also { r.transcript(it).writeText("") }, 0)
        waitUntil(60_000, "CRP owns") { r.crpOwns() }
        val rnd = java.util.Random(7)
        val fs = (0 until 51).map { i ->
            val f = r.transcript(uuid(9, i)); val sb = StringBuilder(line("o$i-h", false, rnd)); val off = sb.length
            while (sb.length - off < backlog) sb.append(line("o$i-${sb.length}", false, rnd)); f.writeText(sb.toString()); off.toLong()
        }
        val t0 = System.nanoTime(); val ms = { (System.nanoTime() - t0) / 1_000_000 }
        fs.forEachIndexed { i, off -> r.addSession("o$i", uuid(9, i), off) }
        var p0 = -1L; var p1 = -1L; var atResume = -1L
        while (ms() < secs * 1000L && r.downs().isEmpty()) {
            if (pauseAt >= 0 && p0 < 0 && ms() >= pauseAt) { relay!!.pause(true, true); p0 = ms() }
            if (p0 >= 0 && p1 < 0 && ms() - p0 >= pauseMs) { relay!!.pause(false, false); p1 = ms(); atResume = relay!!.down.get() }
            Thread.sleep(20)
        }
        val crd = (r.fx.daemonOut?.readTextOrEmpty() ?: "") + r.crdLog()
        val closes = crd.lines().filter { "write-timeout" in it || "conn-overflow" in it }
        val after = relay!!.down.get() - maxOf(atResume, 0)
        println("P5 $name rate=$rate pause=$p0..$p1 downs=${r.downs()} bytes=${relay!!.down.get()} after_resume=$after crd=$closes")
        assertTrue(r.downs().isEmpty(), "$name: the connection dropped: ${r.downs()} crd=$closes")
        assertTrue(closes.isEmpty(), "$name: crd closed a connection: $closes")
        assertTrue(r.logs.none { "hung" in it }, "$name: hung: ${r.logs.filter { "hung" in it }}")
        assertTrue(r.ups() == 1, "$name: ups=${r.ups()}, want 1")
        if (pauseAt >= 0) assertTrue(p1 >= 0 && after > 4 * rate, "$name: after the outage only $after bytes arrived")
        else assertTrue(relay!!.down.get() > rate * (secs - 15), "$name: only ${relay!!.down.get()} bytes in $secs s")
    }

    /** crd 0.2.1 closed the connection (write-timeout) after an outage of 6 s or more during a catch-up (RA3bTX-1). */
    @Test fun anOutageOfFourteenSecondsDuringACatchUpKeepsTheConnection() =
        slowLink("outage14", rate = 125_000, backlog = 1 shl 20, secs = 50, pauseAt = 16_000, pauseMs = 14_000)

    /** Below ~50 kB/s crd 0.2.1 closed the connection even without an outage (RA3bTX-4). */
    @Test fun aLinkOfFortyKilobytesPerSecondKeepsCatchingUp() =
        slowLink("slow40k", rate = 40_000, backlog = 1 shl 20, secs = 75)
}
