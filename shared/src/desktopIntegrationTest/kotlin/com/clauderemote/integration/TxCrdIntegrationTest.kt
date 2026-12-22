package com.clauderemote.integration

import com.clauderemote.session.service.TxRoute
import com.clauderemote.session.service.GatedExecChannels
import com.clauderemote.session.service.TranscriptSink
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpKeyValueStore
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.layer.CrpAttach
import com.clauderemote.session.service.crp.layer.CrpLayer
import com.clauderemote.session.service.crp.tx.CrpTxListener
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.rules.TestWatcher
import org.junit.rules.Timeout
import org.junit.runner.Description
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * TX-1 = T5 (zadání B2c §4 T5, dodatek 1 §3.6 "Kolo 2", dodatek B2bc-4 §1.3): the transcript path over the REAL crd 0.2.0
 * ([TxCrdRig]: real `TranscriptService` + `CrpLayer` + CT over [CrdFixture], private HOME/`CRD_TEST_ROOT`, foreground).
 *
 * - Lockstep parity with the K1b reference (the raw NDJSON of the base's `streamd.py` on the same files): append, a 1.5 MB line,
 *   a delta over 3 MiB, a truncation, a pending reset (truncation only, KCT-17), a rotation in the middle of a burst, resume after
 *   `SIGSTOP` of the own daemon, gzip on and off — per step the bytes of `[f, o)` and the range compared byte for byte.
 * - N3 (KCT-2 b): an old file ≥ 6 MiB SUBscribed at 4 MiB, a rotation while its backlog flows: ≥ 3 MiB of the new file within 10 s.
 * - 129 watches: one `limit` fallback, 128 flow; the host limit of 512 (4 helper connections × 128): the next SUB `busy`.
 * - A bad uuid / wid / cwd never leaves (0 BYE, 0 Down for every shape, KCH-6).
 *
 * Every test asserts that the data rode CRP (`tx stats route=crp deltas=` > 0 with CT's counters); the mutant "levers
 * off" (`crdFlow = { null }` in the rig) turns each red. Cap 10 min (dodatek 4 §1.3), enforced at 1.5 × by the class rule.
 */
class TxCrdIntegrationTest {
    companion object {
        @get:ClassRule @JvmStatic val classTimeout: Timeout = Timeout.seconds(900)
    }

    @get:Rule val name = TestName()
    private var rig: TxCrdRig? = null
    private val helpers = CopyOnWriteArrayList<AutoCloseable>()

    @get:Rule val dumpOnFailure = object : TestWatcher() {
        override fun failed(e: Throwable?, description: Description?) { rig?.let { println(it.dump()) } }
        override fun finished(description: Description?) {
            helpers.forEach { runCatching { it.close() } }
            rig?.close()
        }
    }

    private fun uuid(n: Int) = "%08x-0000-4000-8000-%012x".format(0xa0000000L + n, n)
    private fun userLine(id: String, pad: Int = 0) =
        """{"type":"user","uuid":"$id","timestamp":"2026-12-15T10:00:00.000Z","message":{"role":"user","content":"hello $id${"x".repeat(pad)}"}}"""
    private fun lines(prefix: String, n: Int, pad: Int = 0) = (0 until n).joinToString("") { userLine("$prefix$it", pad) + "\n" }

    /**
     * The data rode CRP: CT handed deltas to the sink and the sink's CRP route delivered some. (Every delta CT hands over is
     * `TxVia.CRP` by construction, RT2c-12: no assertion of its own.) RT2c-6: the CRP lines carry CT's counters through the
     * production wiring (`TranscriptService`'s `ctStats`), and CT counted the pieces it received.
     */
    private fun assertCrpCarried(r: TxCrdRig) {
        assertTrue(r.recs.isNotEmpty(), "CT handed deltas to the sink")
        // the sink queues a delta and counts it only once its stream took it: a record is there before the counter is
        waitUntil(10_000, "the sink counted a CRP delta") { r.flushStats("crp") > 0 }
        val d = r.flushStats("crp")
        assertTrue(d > 0, "tx stats route=crp deltas=$d: ${r.statsLines}")
        val crpLines = r.statsLines.filter { " route=crp " in it }
        assertTrue(crpLines.all { " unheld=" in it }, "every CRP stats line carries CT's counters: $crpLines")
        val pieces = crpLines.sumOf { Regex(""" pieces=(\d+)""").find(it)?.groupValues?.get(1)?.toLong() ?: 0L }
        assertTrue(pieces > 0, "CT's pieces in the CRP stats lines: $crpLines")
    }

    private fun concat(bs: List<ByteArray>): ByteArray = java.io.ByteArrayOutputStream().also { o -> bs.forEach { o.write(it) } }.toByteArray()

    /** One lockstep step: [write], then both paths reach [endO]; their ranges are contiguous and their bytes the same. */
    private fun step(r: TxCrdRig, raw: TxCrdRig.RawDaemon, id: String, u: String, endO: Long, what: String, write: () -> Unit) {
        val rawMark = raw.of(id, u).size
        val ctMark = r.crpRecs(id, u).size
        write()
        waitUntil(90_000, "$what: streamd reaches $endO (${raw.of(id, u).drop(rawMark).map { "${it.f}-${it.o}" }})") { raw.of(id, u).drop(rawMark).lastOrNull()?.o == endO }
        waitUntil(90_000, "$what: CT reaches $endO (${r.crpRecs(id, u).drop(ctMark).map { "${it.f}-${it.o}" }})") { r.crpRecs(id, u).drop(ctMark).lastOrNull()?.o == endO }
        val a = raw.of(id, u).drop(rawMark)
        val c = r.crpRecs(id, u).drop(ctMark)
        for (i in 1 until a.size) assertEquals(a[i - 1].o, a[i].f, "$what: streamd's ranges are contiguous")
        for (i in 1 until c.size) assertEquals(c[i - 1].o, c[i].f, "$what: CT's ranges are contiguous")
        assertEquals(a.first().f, c.first().f, "$what: the same start")
        assertContentEquals(concat(a.map { it.bytes }), concat(c.map { it.bytes }), "$what: the same bytes")
        parity += "$what: [${c.first().f}, $endO) streamd ${a.size} delta(s), CT ${c.size} delta(s)"
    }
    private val parity = CopyOnWriteArrayList<String>()

    private fun start(r: TxCrdRig, raw: TxCrdRig.RawDaemon, id: String, u: String, seed: String, z: Boolean = true): File {
        val file = r.transcript(u)
        file.writeText(seed)
        raw.watch(id, u, file.length(), z)
        r.addSession(id, u, file.length())
        waitUntil(90_000, "$id watched over CRP and active (${r.svc.txOwnerState(r.serverId)})") { r.activeOverCrp(id) }
        return file
    }

    @Test fun eightParityScenariosOverRealCrdMatchStreamdByteForByte() {
        val r = TxCrdRig().also { rig = it }
        r.RawDaemon().use { raw ->
            // RK2c-8: the reference streamd runs in the fixture's environment and carries this root's mark (CrdFixture.close())
            val env = File("/proc/${raw.p.pid()}/environ").readText().split('\u0000')
            assertTrue("CRD_TEST_ROOT=${r.f.root.absolutePath}" in env, "the mark of this root")
            assertTrue(env.none { it.startsWith("TMUX=") || it.startsWith("TMUX_PANE=") || it.startsWith("CLAUDE_CONFIG_DIR=") }, "no live tmux or claude dir")
            // append (and a line waiting for its newline)
            val u1 = uuid(1); val f1 = start(r, raw, "p1", u1, lines("a", 2))
            val add = lines("b", 3)
            step(r, raw, "p1", u1, f1.length() + add.length, "append") { f1.appendText(add) }
            val half = userLine("c0")
            f1.appendText(half); Thread.sleep(2_500)
            assertEquals(f1.length() - half.length, r.crpRecs("p1", u1).last().o, "no complete line: nothing")
            step(r, raw, "p1", u1, f1.length() + 1, "newline") { f1.appendText("\n") }

            // a 1.5 MB line
            val u2 = uuid(2); val f2 = start(r, raw, "p2", u2, lines("d", 1))
            val big = userLine("big", pad = 1_500_000) + "\n"
            step(r, raw, "p2", u2, f2.length() + big.length, "1.5 MB line") { f2.appendText(big) }

            // a delta over 3 MiB (the daemon's window: ACK only after the whole delta would stall it; RT2c-11: over the 1 MiB of
            // an ACK cap plus the daemon's 2 MiB window, so a cap of the ACK value at 1 MiB stalls here too)
            val u3 = uuid(3); val f3 = start(r, raw, "p3", u3, lines("e", 1))
            val huge = lines("h", 40, pad = 100_000)
            assertTrue(huge.length > 3 * 1024 * 1024 + 512 * 1024)
            step(r, raw, "p3", u3, f3.length() + huge.length, "delta over 3 MiB") { f3.appendText(huge) }

            // truncation: read again from 0
            val u4 = uuid(4); val f4 = start(r, raw, "p4", u4, lines("t", 4))
            val short = userLine("t9") + "\n"
            step(r, raw, "p4", u4, short.length.toLong(), "truncation") { f4.writeText(short) }
            assertTrue(r.crpRecs("p4", u4).last().reset, "CT marks the delta from 0 as a reset")

            // pending reset: truncated to an unfinished line, which is finished later (KCT-17)
            val u5 = uuid(5); val f5 = start(r, raw, "p5", u5, lines("q", 4))
            val part = userLine("q9")
            f5.writeText(part); Thread.sleep(2_500)
            step(r, raw, "p5", u5, part.length + 1L, "pending reset") { f5.appendText("\n") }
            assertTrue(r.crpRecs("p5", u5).last().reset, "the pending reset rides the delta that finished the line")

            // a rotation in the middle of a burst: the new uuid from its end, then its bytes
            val u6 = uuid(6); val u6b = uuid(66); val f6 = start(r, raw, "p6", u6, lines("r", 1))
            val f6b = r.transcript(u6b).apply { writeText(lines("s", 2)) }
            val writer = Thread { repeat(40) { i -> f6.appendText(userLine("burst$i") + "\n"); Thread.sleep(50) } }.apply { start() }
            Thread.sleep(1_000)
            raw.watch("p6", u6b, -1)
            r.rotate("p6", u6b, 0)
            writer.join()
            waitUntil(30_000, "p6 active on the new uuid") { r.activeOverCrp("p6") }
            Thread.sleep(1_500)
            val add6 = lines("n", 3)
            step(r, raw, "p6", u6b, f6b.length() + add6.length, "rotation mid-burst") { f6b.appendText(add6) }
            for (c in r.crpRecs("p6", u6)) {
                val want = f6.readBytes().copyOfRange(c.f.toInt(), c.o.toInt())
                assertContentEquals(want, c.bytes, "an old-uuid delta of the burst is the file's bytes [${c.f}, ${c.o})")
            }

            // resume after SIGSTOP of the own daemon
            val u7 = uuid(7); val f7 = start(r, raw, "p7", u7, lines("x", 1))
            val before = r.crpRecs("p7", u7).size
            r.fx.signalOwnDaemon("STOP")
            val add7 = lines("y", 3)
            try {
                f7.appendText(add7)
                Thread.sleep(3_000)
                assertEquals(before, r.crpRecs("p7", u7).size, "a stopped daemon sends nothing")
            } finally { r.fx.signalOwnDaemon("CONT") }
            waitUntil(30_000, "CT resumes after SIGCONT") { r.crpRecs("p7", u7).lastOrNull()?.o == f7.length() }
            step(r, raw, "p7", u7, f7.length() + 2 * add7.length, "after SIGCONT") { f7.appendText(add7 + add7) }

            assertEquals(1, r.ups(), "one connection the whole time: ${r.downs()}")
            assertCrpCarried(r)
        }
        println("PARITY gzip=on\n" + parity.joinToString("\n"))
    }

    @Test fun parityWithGzipOffMatchesStreamdWithoutCompression() {
        val r = TxCrdRig(gzip = false).also { rig = it }
        r.RawDaemon().use { raw ->
            val u = uuid(11); val f = start(r, raw, "z1", u, lines("a", 2), z = false)
            val add = lines("b", 3)
            step(r, raw, "z1", u, f.length() + add.length, "append, gzip off") { f.appendText(add) }
            val big = userLine("big", pad = 1_500_000) + "\n"
            step(r, raw, "z1", u, f.length() + big.length, "1.5 MB line, gzip off") { f.appendText(big) }
            assertTrue(raw.of("z1").none { it.z }, "the reference ran without compression")
            val up = r.logs.single { Regex("""^CRP \S+ up """).containsMatchIn(it) }
            assertTrue(Regex("""feats=\S*\btx\b""").containsMatchIn(up) && "gzip" !in up, "the connection negotiated tx without gzip: $up")
            assertCrpCarried(r)
        }
        println("PARITY gzip=off\n" + parity.joinToString("\n"))
    }

    /** N3 (KCT-2 b): an old file ≥ 6 MiB SUBscribed at 4 MiB, rotated while its backlog flows: ≥ 3 MiB of the new file within 10 s. */
    @Test fun aRotationWhileTheOldBacklogFlowsDeliversTheNewFileWithinTenSeconds() {
        val r = TxCrdRig().also { rig = it }
        val u1 = uuid(21); val u2 = uuid(22)
        val f1 = r.transcript(u1).apply { writeText(lines("o", 64, pad = 100_000)) }
        assertTrue(f1.length() >= 6L * 1024 * 1024)
        val f2 = r.transcript(u2).apply { writeText(lines("m", 1)) }
        val from = 4L * 1024 * 1024
        r.addSession("n3", u1, from)
        waitUntil(90_000, "the old backlog flows over CRP") { r.crpRecs("n3", u1).isNotEmpty() }
        val firstOld = r.crpRecs("n3", u1).first()
        assertTrue(firstOld.f >= from - 200_000, "from the SUB's offset: ${firstOld.f}")
        r.rotate("n3", u2, 0)
        waitUntil(30_000, "n3 active on the new uuid") { r.activeOverCrp("n3") && r.crpRecs("n3", u1).isNotEmpty() }
        val s2 = f2.length()
        val add = lines("w", 32, pad = 100_000)
        assertTrue(add.length >= 3L * 1024 * 1024)
        val t0 = System.nanoTime()
        f2.appendText(add)
        waitUntil(10_000, "≥ 3 MiB of the new file within 10 s (${r.crpRecs("n3", u2).sumOf { it.bytes.size }})") {
            r.crpRecs("n3", u2).sumOf { it.bytes.size.toLong() } >= 3L * 1024 * 1024
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        waitUntil(30_000, "the whole append") { r.crpRecs("n3", u2).lastOrNull()?.o == s2 + add.length }
        val got = concat(r.crpRecs("n3", u2).map { it.bytes })
        assertContentEquals(f2.readBytes().copyOfRange(s2.toInt(), f2.length().toInt()), got, "the new file's bytes, whole")
        for (c in r.crpRecs("n3", u1)) assertContentEquals(f1.readBytes().copyOfRange(c.f.toInt(), c.o.toInt()), c.bytes, "an old delta is the old file's bytes")
        println("N3 3 MiB of the new file in $ms ms; old deltas ${r.crpRecs("n3", u1).size}")
        assertCrpCarried(r)
    }

    /** 129 watches on one connection: CT keeps the 129th on streamd (`limit`), never SUBs it; the other 128 flow. */
    @Test fun oneWatchOverTheLimitFallsBackAndTheOthersFlow() {
        val r = TxCrdRig().also { rig = it }
        val ids = (0 until 129).map { "w$it" }
        val files = ids.mapIndexed { i, id -> r.transcript(uuid(100 + i)).apply { writeText(lines(id, 1)) } }
        ids.forEachIndexed { i, id -> r.addSession(id, uuid(100 + i), files[i].length()) }
        waitUntil(120_000, "128 active over CRP (${ids.count { r.activeOverCrp(it) }})") { ids.count { r.activeOverCrp(it) } == 128 }
        Thread.sleep(3_000)
        val off = ids.filterNot { r.activeOverCrp(it) }
        assertEquals(1, off.size, "exactly one session stays off CRP: $off")
        assertTrue(r.logs.any { "tx fallback wid=${off.single()} cause=limit" in it }, r.logs.filter { "fallback" in it }.toString())
        files.forEachIndexed { i, f -> f.appendText(userLine("${ids[i]}-more") + "\n") }
        waitUntil(60_000, "128 sessions got their line over CRP") { ids.count { id -> r.crpRecs(id).isNotEmpty() } == 128 }
        assertEquals(emptyList(), r.crpRecs(off.single()).map { it.o }, "the 129th never rode CRP")
        // RK2c-5: a tx ERR re:SUB shows as CT's fallback `refused`/`busy` (CrpConnection hands it to onSubRefused), never as `err code=`
        assertTrue(r.logs.none { Regex("""tx fallback wid=\S+ cause=(refused|busy)""").containsMatchIn(it) },
            "the daemon refused no SUB, the 129th never left: ${r.logs.filter { "fallback" in it }}")
        assertTrue(r.downs().isEmpty(), "the connection lived: ${r.downs()}")
        assertCrpCarried(r)
    }

    /** The host limit of 512 (4 helper connections × 128 on the fixture's socket): the next SUB is refused `busy`, the connection lives. */
    @Test fun theHostLimitRefusesTheNextSubAsBusy() {
        val r = TxCrdRig().also { rig = it }
        val files = (0 until 128).map { i -> r.transcript(uuid(400 + i)).apply { writeText(lines("k$i", 1)) } }
        val ups = AtomicInteger(); val fallbacks = CopyOnWriteArrayList<String>()
        val lis = object : CrpTxListener {
            override fun onTxUp(serverId: String, attempt: Long) { ups.incrementAndGet() }
            override fun onTxDown(serverId: String, attempt: Long, cause: CrpCause, end: CrpStreamEnd) {}
            override fun onWidFallback(serverId: String, sessionId: String, cause: String, forLife: Boolean) { fallbacks += "$sessionId $cause" }
        }
        val sink = object : TranscriptSink {
            override fun onDelta(serverId: String, route: TxRoute, sessionId: String, u: String, f: Long, o: Long, bytes: ByteArray, reset: Boolean, wireBytes: Int) = true
        }
        val actives = ArrayList<() -> Int>()
        for (h in 0 until 4) {
            val s = r.f.openRawSession()
            val ch = GatedExecChannels(TxCrdRig.Manager(s), crdOn = { true })
            val layer = CrpLayer(parent = r.scope, manager = TxCrdRig.Manager(s), lease = { ch.leaseCrp(it) }, crdOn = { true }, crdFlow = { r.lever }, log = { r.logs += "helper$h $it" })
            helpers += AutoCloseable { runCatching { layer.close() }; runCatching { s.disconnect() } }
            val m = ConcurrentHashMap<String, String>()
            layer.attach(CrpAttach(CrpKeyValueStore(read = { m[it] }, writeSync = { k, v -> m[k] = v }), "desktop-0000000$h", { System.nanoTime() / 1_000_000 }, "1.0.600"))
            val w = layer.txWatches(r.serverId)!!
            w.open(sink, lis)
            files.forEachIndexed { i, f -> w.watch("h${h}x$i", uuid(400 + i), "/work") { f.length() } }
            assertTrue(layer.ensure(r.serverId))
            actives += { (0 until 128).count { i -> w.active("h${h}x$i") } }
        }
        waitUntil(180_000, "4 × 128 helper watches active (${actives.map { it() }})") { actives.sumOf { it() } == 512 }
        assertEquals(emptyList(), fallbacks.toList(), "the helpers' 512 fit the host")
        val u = uuid(899); val f = r.transcript(u).apply { writeText(lines("main", 1)) }
        r.addSession("main", u, f.length())
        waitUntil(90_000, "the 513th SUB is refused busy") { r.logs.any { "tx fallback wid=main cause=busy" in it } }
        assertTrue(!r.activeOverCrp("main"))
        assertTrue(r.downs().isEmpty() && r.ups() == 1, "the connection lives: ups=${r.ups()} downs=${r.downs()}")
        // CRP carried: one helper watch goes, the main session's next connection-wide chance is the next Up; the data check is
        // the main connection's own delivery once a slot is free
        helpers.removeAt(helpers.size - 1).close()
        waitUntil(60_000, "a free slot") { actives.take(3).sumOf { it() } == 384 }
        r.lever.value = r.effective(false); Thread.sleep(500); r.lever.value = r.effective(true)
        waitUntil(90_000, "main watched over CRP once the host has room") { r.activeOverCrp("main") }
        f.appendText(userLine("main-more") + "\n")
        waitUntil(30_000, "main's line over CRP") { r.crpRecs("main").isNotEmpty() }
        assertCrpCarried(r)
    }

    /** KCH-6: a bad uuid, a wid the daemon would refuse, an oversized cwd: none leaves; 0 BYE, 0 Down; a valid session still flows. */
    @Test fun aBadUuidWidOrCwdNeverLeavesAndCostsNoBye() {
        val r = TxCrdRig().also { rig = it }
        val good = uuid(31); val gf = r.transcript(good).apply { writeText(lines("g", 1)) }
        r.addSession("good", good, gf.length())
        waitUntil(90_000, "the valid session over CRP") { r.activeOverCrp("good") }
        val bad = listOf(
            Triple("bad1", "not-a-uuid", "/work"),
            Triple("bad2", good.uppercase(), "/work"),
            Triple("bad id", uuid(32), "/work"),
            Triple("b".repeat(130), uuid(33), "/work"),
            Triple("bad5", uuid(34), "/" + "c".repeat(70_000)),
        )
        for ((id, u, cwd) in bad) {
            r.transcript(u.lowercase()).writeText(lines("z", 1))
            r.addSession(id, u, 1, folder = cwd)
        }
        Thread.sleep(5_000)
        for ((id, _, _) in bad) assertTrue(!r.activeOverCrp(id), "$id is not watched over CRP")
        // RK2c-5: each shape is refused by the client itself (`invalid`), none by the daemon (`refused`/`busy` = an ERR re:SUB)
        for ((id, _, _) in bad) assertTrue(r.logs.any { "tx fallback wid=$id cause=invalid" in it }, "$id fell back as invalid: ${r.logs.filter { "fallback" in it }}")
        assertTrue(r.logs.none { Regex("""tx fallback wid=.* cause=(refused|busy)""").containsMatchIn(it) }, "the daemon refused nothing: ${r.logs.filter { "fallback" in it }}")
        assertEquals(1, r.ups(), "no new attempt"); assertTrue(r.downs().isEmpty(), "no Down: ${r.downs()}")
        // crd logs a connection's end as `ev=conn-close … cause=` (a BYE included): the app's one connection never closed
        val conn = r.crdLog().lines().filter { "dev=desktop-7e1f0c22" in it }
        assertEquals(1, conn.count { "ev=conn-open" in it }, "one connection of the app: $conn")
        assertEquals(emptyList(), conn.filter { "ev=conn-close" in it }, "the daemon closed no connection of the app (no BYE)")
        gf.appendText(userLine("g-more") + "\n")
        waitUntil(30_000, "the valid session still flows") { r.crpRecs("good").isNotEmpty() }
        assertCrpCarried(r)
    }
}
