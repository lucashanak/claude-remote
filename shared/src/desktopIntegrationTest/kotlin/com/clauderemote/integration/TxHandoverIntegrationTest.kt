package com.clauderemote.integration

import com.clauderemote.session.service.TxOwnerState
import com.clauderemote.session.service.TxVia
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.rules.Timeout
import org.junit.runner.Description
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * TX-3 = the CS hand-over (dodatek 1 §3.5, dodatek B2bc-4 §1.3) against the REAL crd 0.2.0 and the real streamd over sshd
 * ([TxCrdRig]; the daemon, its shim and `crd.off` only through the [CrdFixture] API, the levers explicit in the rig). A writer
 * appends lines to three sessions the whole time while the path is handed over: the shim removed and the daemon killed in the
 * middle of the burst (STOPPED ⇒ streamd at once) and back (shim, restart, `retryNow`), `crd.off` on and off, 20 lever toggles.
 *
 * Oracles: every written line exactly once in `entries`, in order; after every step exactly one route per session at the sink's
 * input; sshd refused no channel and never had more than 10 open; at most 2 LONG opens (`crd --stdio`, `streamd.py`) per
 * hand-over in `remote-commands.log`; the data rode CRP (`tx stats route=crp deltas=` > 0, `TxVia.CRP`). Cap 6 min, rule 1.5 ×.
 */
class TxHandoverIntegrationTest {
    companion object {
        @get:ClassRule @JvmStatic val classTimeout: Timeout = Timeout.seconds(540)
    }

    private var rig: TxCrdRig? = null

    @get:Rule val dumpOnFailure = object : TestWatcher() {
        override fun failed(e: Throwable?, description: Description?) { rig?.let { println(it.dump()) } }
        override fun finished(description: Description?) { rig?.close() }
    }

    private fun uuid(n: Int) = "%08x-0000-4000-8000-%012x".format(0xb0000000L + n, n)
    private fun userLine(id: String) =
        """{"type":"user","uuid":"$id","timestamp":"2026-12-15T10:00:00.000Z","message":{"role":"user","content":"hello $id"}}"""

    private val ids = listOf("h0", "h1", "h2")
    private val written = ConcurrentHashMap<String, CopyOnWriteArrayList<String>>()
    private val files = HashMap<String, File>()
    private val steps = CopyOnWriteArrayList<String>()

    private fun longOpens(r: TxCrdRig, streamdOnly: Boolean = false): Int = File(r.f.root, "remote-commands.log").readTextOrEmpty().lines()
        .count { (!streamdOnly && "crd/bin/crd\" --stdio" in it) || "python3 \"\$HOME/.claude-remote/streamd.py\"" in it }

    /** After a hand-over to [via]: the path settled, then for 2 s every delta the sink takes for each session comes over [via] only. */
    private fun assertOneRoute(r: TxCrdRig, via: TxVia, what: String) {
        val crp = via == TxVia.CRP
        waitUntil(60_000, "$what: ${if (crp) "CRP" else "streamd"} owns and every session is live there (${r.svc.txOwnerState(r.serverId)})") {
            if (crp) ids.all { r.activeOverCrp(it) }
            else r.svc.txOwnerState(r.serverId) == TxOwnerState.STREAMD && ids.all { r.svc.daemonActiveFor(r.serverId, it) }
        }
        Thread.sleep(300)
        val mark = r.accepted.size
        Thread.sleep(2_000)
        val after = r.accepted.drop(mark)
        for (id in ids) {
            val vias = after.filter { it.second == id }.map { it.first }.toSet()
            assertTrue(vias.isNotEmpty(), "$what: $id got deltas in 2 s")
            assertEquals(setOf(via), vias, "$what: exactly one route for $id")
        }
        steps += "$what: one route ($via), ${after.size} deltas in 2 s"
    }

    @Test fun handOversUnderABurstKeepEveryLineOnceAndOneRoutePerSession() {
        val r = TxCrdRig(sshdConfig = "MaxSessions 10\n", graceMs = 5_000).also { rig = it }
        val peak = AtomicInteger()
        r.fx.peakOfSshdSessions(r.scope, peak)
        for ((i, id) in ids.withIndex()) {
            val f = r.transcript(uuid(i)).apply { writeText(userLine("$id-seed") + "\n") }
            files[id] = f
            written[id] = CopyOnWriteArrayList()
            r.addSession(id, uuid(i), f.length())
        }
        val stop = AtomicBoolean(false)
        val n = AtomicInteger()
        val writer = Thread {
            while (!stop.get()) {
                val k = n.getAndIncrement()
                val id = ids[k % ids.size]
                val line = "$id-l$k"
                synchronized(files) { files[id]!!.appendText(userLine(line) + "\n") }
                written[id]!! += line
                Thread.sleep(20)
            }
        }.apply { isDaemon = true; start() }
        try {
            assertOneRoute(r, TxVia.CRP, "start")

            // the daemon restarted (shim in place): a RETRY Down, CRP back within the grace ⇒ streamd never opened, never took a delta
            val downs0 = r.downs().size
            val streamd0 = r.accepted.count { it.first == TxVia.STREAMD }
            var o0 = longOpens(r, streamdOnly = true)
            r.fx.restartDaemon()
            waitUntil(15_000, "the connection saw the daemon go") { r.downs().size > downs0 }
            r.layer.retryNow(r.serverId)
            assertOneRoute(r, TxVia.CRP, "daemon restart within the grace")
            assertEquals(0, longOpens(r, streamdOnly = true) - o0, "no streamd LONG open for a Down CRP came back from within the grace")
            assertEquals(streamd0, r.accepted.count { it.first == TxVia.STREAMD }, "streamd took no delta during the grace")

            // the shim removed and the daemon killed in the middle of the burst: STOPPED, streamd at once
            o0 = longOpens(r)
            r.fx.removeShim()
            r.fx.killOwnDaemon()
            assertOneRoute(r, TxVia.STREAMD, "shim gone + daemon killed")
            assertTrue(longOpens(r) - o0 <= 2, "≤ 2 LONG opens for that hand-over: ${longOpens(r) - o0}")
            o0 = longOpens(r)
            r.fx.restoreShim()
            r.fx.restartDaemon()
            r.layer.retryNow(r.serverId)
            assertOneRoute(r, TxVia.CRP, "shim + daemon back, retryNow")
            assertTrue(longOpens(r) - o0 <= 2, "≤ 2 LONG opens for that hand-over: ${longOpens(r) - o0}")

            // crd.off on and off
            o0 = longOpens(r)
            r.fx.crdOff(true)
            assertOneRoute(r, TxVia.STREAMD, "crd.off")
            assertTrue(longOpens(r) - o0 <= 2, "≤ 2 LONG opens for that hand-over: ${longOpens(r) - o0}")
            o0 = longOpens(r)
            r.fx.crdOff(false)
            r.layer.retryNow(r.serverId)
            assertOneRoute(r, TxVia.CRP, "crd.off gone, retryNow")
            assertTrue(longOpens(r) - o0 <= 2, "≤ 2 LONG opens for that hand-over: ${longOpens(r) - o0}")

            // 20 lever toggles (tx off ⇒ streamd at once; on ⇒ the remembered attempt takes over again)
            repeat(10) { k ->
                o0 = longOpens(r)
                r.lever.value = r.effective(true).copy(crdTx = false)
                assertOneRoute(r, TxVia.STREAMD, "toggle ${2 * k + 1} (off)")
                assertTrue(longOpens(r) - o0 <= 2, "≤ 2 LONG opens: ${longOpens(r) - o0}")
                o0 = longOpens(r)
                r.lever.value = r.effective(true)
                assertOneRoute(r, TxVia.CRP, "toggle ${2 * k + 2} (on)")
                assertTrue(longOpens(r) - o0 <= 2, "≤ 2 LONG opens: ${longOpens(r) - o0}")
            }
        } finally {
            stop.set(true); writer.join(5_000)
        }
        for (id in ids) {
            val want = written[id]!!.toList()
            waitUntil(60_000, "$id: every written line in entries (${r.svc.streamOrNull(id)!!.entries.value.size}/${want.size})") {
                r.svc.streamOrNull(id)!!.entries.value.size >= want.size
            }
            Thread.sleep(500)
            assertEquals(want, r.svc.streamOrNull(id)!!.entries.value.map { it.id }, "$id: every line exactly once, in order")
        }
        assertEquals(0, r.f.refusedChannelOpens(), "sshd refused no channel")
        assertTrue(peak.get() <= 10, "sshd never had more than 10 channels open: ${peak.get()}")
        assertTrue(r.recs.isNotEmpty() && r.recs.all { it.route.via == TxVia.CRP }, "CT's deltas are TxVia.CRP")
        val d = r.flushStats("crp")
        assertTrue(d > 0, "tx stats route=crp deltas=$d")
        println("HANDOVER lines=${n.get()} peak_sshd=${peak.get()} long_opens=${longOpens(r)} crp_deltas=$d\n" + steps.joinToString("\n"))
    }
}
