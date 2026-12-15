package com.clauderemote.integration

import com.clauderemote.session.service.EvPath
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.ev.EvPhase
import org.junit.AfterClass
import org.junit.BeforeClass
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.rules.TestWatcher
import org.junit.rules.Timeout
import org.junit.runner.Description
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * B2b K5 (EV-1) and the B2b acceptance §7 b. 2 (EV-2), dodatek B2bc-4 §1.2: the app's ev path end to end — [EvCrdRig] = the real
 * [com.clauderemote.session.service.NotificationService] (Stage A over a LONG exec channel of a real sshd, sink, reducer,
 * EvRoute) and the real [com.clauderemote.session.service.crp.layer.CrpLayer] (K's connection, BP's source) to the real crd of a
 * [CrdFixture]. The four sources (R11: events, notify, forget, jarvis) are files of the fixture's HOME. Oracle (KBT-13): every hook
 * line has a unique `atMs`; lost = never applied by the reducer (a line it dropped as older included), twice = applied twice.
 * Every test also checks that the data rode CRP: `Live` reached, CRP lines in the sink and `ev stats handovers > 0` — with the
 * levers off (`crdFlow = { null }`) these fail. `/tmp/claude-notify` of the box is the same (inode, size, mtime) before and after
 * the class. Beyond the eight scenarios, (9) pins the hand-over cap end to end. Caps (dodatek 4 §1): the scenarios ≤ 8 min,
 * EV-2 ≤ 5 min; the rules at cap × 1.5. Heavy CI job (`-PcrItHeavy=only`, tests.yml `integration-crd`).
 */
class CrdEvIntegrationTest {
    companion object {
        @get:ClassRule @JvmStatic val classTimeout: Timeout = Timeout.seconds((8 + 5) * 60 * 3 / 2L)

        private var legacyBefore: String? = null
        private fun legacyStat(): String {
            val p = File("/tmp/claude-notify").toPath()
            if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return "absent"
            val a = Files.readAttributes(p, "unix:ino,size,lastModifiedTime", LinkOption.NOFOLLOW_LINKS)
            return "ino=${a["ino"]} size=${a["size"]} mtime=${a["lastModifiedTime"]}"
        }

        @BeforeClass @JvmStatic fun legacyFirst() { legacyBefore = legacyStat() }

        @AfterClass @JvmStatic fun legacyUnchanged() {
            assertEquals(legacyBefore, legacyStat(), "/tmp/claude-notify of the box changed during the class (R11)")
        }
    }

    @get:Rule val timeout: Timeout = Timeout.seconds(5 * 60 * 3 / 2L)
    @get:Rule val name = TestName()

    private val rigs = ArrayList<EvCrdRig>()

    @get:Rule val dump = object : TestWatcher() {
        override fun failed(e: Throwable?, description: Description?) {
            for (r in rigs) {
                println("---- ${r.dev}: CRP/ev lines of ${description?.methodName} ----\n" + r.logs.takeLast(80).joinToString("\n"))
                println("---- crd serve ----\n" + (r.fx.daemonOut?.readTextOrEmpty() ?: "").takeLast(3000))
            }
        }
        override fun finished(description: Description?) { rigs.asReversed().forEach { runCatching { it.close() } }; rigs.clear() }
    }

    private fun rig(
        reapDelayMs: Long = 0, hooksOn: Boolean = true, throttle: Pair<Long, Long>? = null, dev: String = "desktop-d14d0402",
        existing: CrdFixture? = null, overlapMaxMs: Long = 30_000,
    ) = EvCrdRig(reapDelayMs, hooksOn, throttle = throttle, overlapMaxMs = overlapMaxMs, dev = dev, existing = existing).also { rigs += it; it.touchSources() }

    /** A writer of hook lines every [everyMs] until stopped; returns the `atMs` written, in order. */
    private class Writer(val rig: EvCrdRig, val everyMs: Long) {
        val written = java.util.concurrent.CopyOnWriteArrayList<Long>()
        private val run = AtomicBoolean(true)
        private val t = thread(isDaemon = true, name = "k5-writer") {
            while (run.get()) { written += rig.hookEvent(); Thread.sleep(everyMs) }
        }
        fun stop() { run.set(false); t.join(5_000) }
    }

    /** The oracle: every `atMs` applied exactly once (waits for the stragglers). */
    private fun EvCrdRig.everyLineOnce(written: List<Long>, what: String, ms: Long = 20_000) {
        runCatching { await("every line of $what applied", ms) { written.all { applied.containsKey(it) } } }
        val lost = written.filter { !applied.containsKey(it) }
        val twice = written.filter { (applied[it]?.get() ?: 0) > 1 }
        assertEquals(emptyList(), lost.take(20), "$what: ${lost.size} of ${written.size} lines lost")
        assertEquals(emptyList(), twice.take(20), "$what: ${twice.size} lines applied twice")
    }

    /** "The data rode CRP" (dodatek 4 §1): Live, CRP lines in the sink, `ev stats handovers > 0`. */
    private fun EvCrdRig.rodeCrp() {
        await("Live over CRP") { live() }
        assertTrue(crpLines.get() > 0, "no line went over CRP")
        await("ev stats handovers > 0", 10_000) { handovers() > 0 }
    }

    private fun EvCrdRig.handedOver(ms: Long = 30_000) {
        await("CRP Live and owning the state", ms) { live() && owner() == EvPath.CRP }
    }

    private fun EvCrdRig.sshdLog(): List<String> = File(f.root, "sshd.log").let { if (it.isFile) it.readLines() else emptyList() }

    /** The most session channels sshd had open at once from line [mark] of its log on (its own Starting/Close order). */
    private fun EvCrdRig.maxOpenSince(mark: Int): Int {
        val lines = sshdLog()
        var open = lines.take(mark).count { "Starting session:" in it } - lines.take(mark).count { "Close session:" in it }
        var max = open
        for (l in lines.drop(mark)) {
            if ("Starting session:" in l) open++
            if ("Close session:" in l) open--
            max = maxOf(max, open)
        }
        return max
    }

    /** sshd's open session channels after they settled (≥ 3.5 s + reap, KBT-3). */
    private fun EvCrdRig.settledSessions(reapMs: Long = 0): Int {
        Thread.sleep(3_500 + reapMs)
        return fx.sshdOpenSessions()
    }

    // ---- (1) hand-over with a writer every 50 ms; the four sources; one LONG channel fewer after Live

    @Test fun handOverWithAWriterEvery50msLosesNothingAndLeavesOneLongChannelFewer() {
        val r = rig()
        r.levers.value = r.levers.value.copy(crdEv = false)   // Stage A alone first: its LONG channel is counted
        val w = Writer(r, 50)
        r.start()
        r.await("Stage A owns and reads") { r.owner() == EvPath.STAGE_A && r.stageAChannel() != null }
        r.stopMarker(System.currentTimeMillis() / 1000 - 5)    // first sighting: the baseline, silent
        val stageAOnly = r.settledSessions()
        val mark = r.sshdLog().size
        r.levers.value = r.levers.value.copy(crdEv = true)
        r.handedOver()
        r.stopMarker(System.currentTimeMillis() / 1000 + 1)
        r.forget()
        r.jarvisAlert("k5-a1")
        Thread.sleep(1_500)
        w.stop()
        r.everyLineOnce(w.written, "the hand-over")
        r.rodeCrp()
        r.await("the Stop marker notified once") { r.stops.size == 1 }
        r.await("forget checked") { r.forgetChecks.isNotEmpty() }
        r.await("the Jarvis alert") { "k5-a1" in r.alerts }
        val afterLive = r.settledSessions()
        assertEquals(1, stageAOnly, "Stage A's LONG channel alone")
        val peak = r.maxOpenSince(mark)
        assertEquals(stageAOnly + 1, peak, "Stage A and CRP side by side while handing over: ${r.sshdLog().drop(mark).filter { "session:" in it }}")
        assertEquals(peak - 1, afterLive, "one LONG channel fewer after Live (Stage A's)")
        Thread.sleep(500)
        assertEquals(1, r.stops.size, "no second notification of the same marker")
    }

    // ---- (2) SIGKILL of the daemon: Stage A at once, nothing lost, CRP again after the restart

    @Test fun aKilledDaemonGivesTheStateToStageAAtOnceAndCrpTakesItBackAfterTheRestart() {
        val r = rig()
        val w = Writer(r, 50)
        r.start(); r.handedOver()
        val t0 = EvCrdRig.nowMs()
        r.fx.killOwnDaemon()
        r.await("Stage A owns again") { r.owner() == EvPath.STAGE_A }
        val tookMs = EvCrdRig.nowMs() - t0
        r.await("Stage A reads") { r.stageAChannel() != null }
        Thread.sleep(1_000)
        r.fx.restartDaemon()
        r.handedOver(60_000)
        Thread.sleep(1_000); w.stop()
        r.everyLineOnce(w.written, "kill and restart")
        r.rodeCrp()
        assertTrue(tookMs < 5_000, "Stage A took over only after $tookMs ms")
        assertTrue(r.crpUps.size >= 2, "a second CRP road after the restart: ${r.crpUps.size}")
    }

    // ---- (3) crd.off: BYE E_OFF ⇒ watcher, the subscription parked

    @Test fun crdOffParksCrpAndTheWatcherTakesOver() {
        val r = rig()
        val w = Writer(r, 50)
        r.start(); r.handedOver()
        r.rodeCrp()
        r.fx.crdOff(true)
        r.await("Stage A owns after BYE E_OFF") { r.owner() == EvPath.STAGE_A && r.stageAChannel() != null }
        r.await("the attempt ended as a stop (park, no flap)") { (r.phase() as? EvPhase.Down)?.end == CrpStreamEnd.STOPPED || r.phase() == EvPhase.Idle }
        val upsAtOff = r.crpUps.size
        Thread.sleep(3_000)
        w.stop()
        r.everyLineOnce(w.written, "crd.off")
        assertEquals(upsAtOff, r.crpUps.size, "no CRP road while crd.off")
        assertEquals(EvPath.STAGE_A, r.owner())
        r.fx.crdOff(false)
    }

    // ---- (4) a restart of the daemon: SNAP epoch, no second Stop notification

    @Test fun aRestartedDaemonsEpochSnapshotNotifiesNoStopTwice() {
        val r = rig()
        r.stopMarker(System.currentTimeMillis() / 1000 - 10)   // baseline
        r.start(); r.handedOver()
        r.stopMarker(System.currentTimeMillis() / 1000)
        r.await("the Stop notified") { r.stops.size == 1 }
        val w = Writer(r, 50)
        r.fx.restartDaemon()
        r.await("a new CRP road after the restart", 60_000) { r.crpUps.size >= 2 }
        r.handedOver(60_000)
        Thread.sleep(2_000); w.stop()
        r.everyLineOnce(w.written, "restart")
        r.await("ev stats snaps > 0") { r.logs.any { Regex("ev stats .* snaps=[1-9]").containsMatchIn(it) } }
        Thread.sleep(1_000)
        assertEquals(1, r.stops.size, "the epoch backlog brought the Stop marker again and it notified twice: ${r.stops}")
    }

    // ---- (5) the channel killed (the daemon lives): HELLO.resume ⇒ resumed=replay. While the replay's consumer hangs, nothing
    //      of CRP is live (KH-16 end to end: Stage A keeps the state and reads); then a re-SUB on the RESUMED connection carries
    //      the sentinel and gets a SNAP (KBK-1: a SUB without it would get a replay the source never takes for a snapshot)

    @Test fun aKilledChannelResumesAsAReplay() {
        val r = rig()
        val w = Writer(r, 50)
        r.start(); r.handedOver()
        r.holdCrpAboveRoad = r.crpRoads.last()                // the next road's lines hang in the consumer
        val killed = killOwnStdioClients(r)
        assertTrue(killed > 0, "a crd --stdio of this root to end")
        val gap = (1..10).map { r.hookEvent() }                // in the daemon's ring before the resume: the replay is not empty
        r.await("a new CRP road", 60_000) { r.crpUps.size >= 2 }
        val during = ArrayList<Long>()
        repeat(15) {
            during += r.hookEvent()
            Thread.sleep(200)
            assertEquals(EvPath.STAGE_A, r.owner(), "CRP took the state while its replay hung in the consumer (phase ${r.phase()})")
            assertFalse(r.live(), "Live while the replay's consumer has not returned")
        }
        r.await("Stage A applied what came while the replay hung", 10_000) { during.all { r.applied.containsKey(it) } }
        r.holdCrpAboveRoad = null
        r.handedOver(60_000)
        r.await("ev stats replay > 0") { r.logs.any { Regex("ev stats .* replay=[1-9]").containsMatchIn(it) } }
        val ups = r.crpUps.size
        r.levers.value = r.levers.value.copy(crdEv = false)
        r.await("Stage A owns (lever off)") { r.owner() == EvPath.STAGE_A }
        Thread.sleep(300)
        r.levers.value = r.levers.value.copy(crdEv = true)
        r.handedOver(20_000)
        assertEquals(ups + 1, r.crpUps.size, "the re-SUB went over the same connection")
        Thread.sleep(1_000); w.stop()
        r.everyLineOnce(w.written + gap + during, "channel kill")
        assertTrue(r.logs.none { Regex("ev stats .* gaps=[1-9]").containsMatchIn(it) }, "a gap: ${r.logs.filter { "ev stats" in it }.takeLast(2)}")
        r.rodeCrp()
    }

    // ---- (9) a hand-over whose backlog hangs in the consumer is capped: the subscription closed, the state with Stage A, and
    //      the backlog that finishes later hands nothing over (the overlap cap with close(), KBK-21; cap 3 s by the seam)

    @Test fun aHandOverWhoseBacklogHangsIsCappedAndItsSubscriptionClosed() {
        val r = rig(overlapMaxMs = 3_000)
        val w = Writer(r, 50)
        r.start(); r.handedOver(); r.rodeCrp()
        r.levers.value = r.levers.value.copy(crdEv = false)
        r.await("Stage A owns (lever off)") { r.owner() == EvPath.STAGE_A && r.stageAChannel() != null }
        r.holdCrpAboveRoad = r.crpRoads.last()
        r.levers.value = r.levers.value.copy(crdEv = true)    // a sentinel SUB: SNAP with the seeded backlog, which hangs
        r.await("the cap ended the hand-over", 15_000) { r.logs.any { it.startsWith("ev handover-timeout") } }
        assertEquals(EvPath.STAGE_A, r.owner())
        r.holdCrpAboveRoad = null                             // the hung backlog line returns; its subscription is closed
        val after = (1..10).map { Thread.sleep(300); assertNotEquals(EvPath.CRP, r.owner(), "a hand-over after the cap"); r.hookEvent() }
        assertFalse(r.live(), "the capped subscription went Live")
        w.stop()
        r.everyLineOnce(w.written + after, "the cap")
    }

    /**
     * The `crd --stdio` of THIS fixture's root only: /proc/<pid>/environ carries `CRD_TEST_ROOT=<root>` and the command line
     * is `… --stdio` (the testenv rule: a signal only to a process of the own root; never a lookup by name). The daemon is not one.
     */
    private fun killOwnStdioClients(r: EvCrdRig): Int {
        val mark = "CRD_TEST_ROOT=${r.f.root.absolutePath}"
        var n = 0
        for (dir in File("/proc").listFiles().orEmpty()) {
            val pid = dir.name.toLongOrNull() ?: continue
            val env = runCatching { File(dir, "environ").readBytes() }.getOrNull()?.let { String(it).split('\u0000') } ?: continue
            if (mark !in env) continue
            val cmd = runCatching { File(dir, "cmdline").readBytes() }.getOrNull()?.let { String(it).split('\u0000') } ?: continue
            if ("--stdio" !in cmd) continue
            if (ProcessBuilder("kill", "-KILL", pid.toString()).start().waitFor() == 0) n++
        }
        return n
    }

    // ---- (6) hooks off: CRP's attempt decides hooks off, only the Stop marker is understood

    @Test fun withHooksOffOnlyTheStopMarkerIsUnderstood() {
        val r = rig(hooksOn = false)
        r.stopMarker(System.currentTimeMillis() / 1000 - 10)
        r.start(); r.handedOver()
        val at = (1..5).map { r.hookEvent() }
        r.stopMarker(System.currentTimeMillis() / 1000)
        r.await("the Stop notified over CRP") { r.stops.size == 1 }
        Thread.sleep(1_500)
        assertTrue(at.none { r.applied.containsKey(it) }, "a hook event applied with hooks off")
        assertTrue(r.crpLines.get() > 0)
        r.await("ev stats handovers > 0", 10_000) { r.handovers() > 0 }
    }

    // ---- (7) a lever storm ×20 with random delays: one owner after each step, nothing lost

    @Test fun aLeverStormOfTwentyStepsKeepsOneOwnerAndLosesNothing() {
        val r = rig()
        val w = Writer(r, 50)
        r.start(); r.handedOver()
        val rnd = java.util.Random(5)
        repeat(20) { i ->
            val on = i % 2 == 1
            r.levers.value = r.levers.value.copy(crdEv = on)
            Thread.sleep(50L + rnd.nextInt(450))
            if (!on) r.await("step $i: Stage A owns") { r.owner() == EvPath.STAGE_A }
        }
        r.levers.value = r.levers.value.copy(crdEv = true)
        r.handedOver(60_000)
        Thread.sleep(1_000); w.stop()
        r.everyLineOnce(w.written, "the storm")
        r.rodeCrp()
    }

    // ---- (8) crd's own rotation under rotate.lock while a second device comes

    @Test fun aRotationUnderTheLockWithASecondDeviceLosesNothingOutsideTheTailWindow() {
        val r = rig()
        r.start(); r.handedOver()
        repeat(1_100) { r.hookEvent() }
        r.await("the seed went through") { r.applied.size >= 1_100 }
        val rotated = File(r.eventsFile.parentFile, "events.rotated")
        if (!rotated.exists()) rotated.writeText("")
        rotated.setLastModified(System.currentTimeMillis() - 25 * 3_600_000L)
        val w = Writer(r, 50)
        val second = rig(dev = "android-706cbd7b", existing = r.fx)
        val windowStart = System.currentTimeMillis()
        second.start()                                   // its Stage A command may rotate too (> 1000 lines, old stamp)
        second.await("the second device reads") { second.stageAChannel() != null || second.live() }
        val windowEnd = System.currentTimeMillis() + 1_000
        r.fx.restartDaemon()                              // crd rotates at its start, under rotate.lock
        r.handedOver(60_000)
        second.handedOver(60_000)
        Thread.sleep(2_000); w.stop()
        val lostOutsideWindow = w.written.filter { !r.applied.containsKey(it) && (it < windowStart || it > windowEnd) }
        runCatching { r.await("stragglers", 15_000) { w.written.all { r.applied.containsKey(it) || it in windowStart..windowEnd } } }
        assertEquals(emptyList(), lostOutsideWindow.filter { !r.applied.containsKey(it) }.take(20), "lost outside the tail→mv window")
        assertTrue(r.eventsFile.readLines().size < 1_100, "a rotation happened: ${r.eventsFile.readLines().size} lines")
        r.rodeCrp()
        assertTrue(second.crpLines.get() > 0, "the second device rode CRP too")
    }

    // ---- EV-2: the acceptance B2b §7 b. 2 as an integration test

    /**
     * 20 hand-overs (lever off/on, the connection stays) with a writer of 1 000 lines through a slow uplink (ThrottleRelay):
     * 0 lost, no Stop notification twice, the overlap Stage A + CRP p95 ≤ 2 s (from CRP's road up to the hand-over), one LONG
     * channel fewer after `Live`, no false `hung`. The measured p95 goes to the evidence (printed).
     */
    @Test fun acceptanceTwentyHandOversWithAThousandLinesThroughASlowUplink() {
        val t0 = System.nanoTime()
        val r = rig(throttle = 250_000L to 16_000L)
        r.stopMarker(System.currentTimeMillis() / 1000 - 100)   // baseline
        r.start(); r.handedOver(60_000)
        val written = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val overlaps = ArrayList<Long>()
        var markers = 0
        for (i in 1..20) {
            r.levers.value = r.levers.value.copy(crdEv = false)
            r.await("cycle $i: Stage A owns and reads") { r.owner() == EvPath.STAGE_A && r.stageAChannel() != null }
            repeat(25) { written += r.hookEvent(); Thread.sleep(10) }
            val ups = r.crpUps.size; val owned = r.owners.size
            r.levers.value = r.levers.value.copy(crdEv = true)
            repeat(25) { written += r.hookEvent(); Thread.sleep(10) }
            r.handedOver(60_000)
            r.stopMarker(System.currentTimeMillis() / 1000 + i); markers++
            val up = r.crpUps.drop(ups).firstOrNull()
            val own = r.owners.drop(owned).firstOrNull { it.second == EvPath.CRP }?.first
            if (up != null && own != null) overlaps += own - up
        }
        r.everyLineOnce(written, "20 hand-overs", 30_000)
        r.rodeCrp()
        // Stop markers are debounced for 5 s per session (NotificationService): never more alerts than markers, and the last
        // marker after a quiet 5.5 s alerts exactly once though both roads carried it
        assertTrue(r.stops.size in 1..markers, "${r.stops.size} alerts for $markers markers")
        Thread.sleep(5_500)
        val before = r.stops.size
        r.stopMarker(System.currentTimeMillis() / 1000 + 30); markers++
        r.await("the last Stop notified") { r.stops.size == before + 1 }
        Thread.sleep(2_000)
        assertEquals(before + 1, r.stops.size, "the last Stop notified twice")
        assertEquals(20, overlaps.size, "an overlap per hand-over")
        val p95 = overlaps.sorted()[(overlaps.size * 95 + 99) / 100 - 1]
        println("EV-2 overlap ms sorted=${overlaps.sorted()} p95=$p95 lines=${written.size} took_s=${(System.nanoTime() - t0) / 1_000_000_000}")
        assertTrue(p95 <= 2_000, "overlap p95 $p95 ms > 2 s")
        assertEquals(1, r.settledSessions(), "one channel (CRP's) after Live: Stage A's LONG gone")
        assertTrue(r.logs.none { "hung" in it }, "a false hung through the slow uplink: ${r.logs.filter { "hung" in it }.take(3)}")
        assertEquals(1_000, written.size)
        assertNotNull(r.relay).also { assertTrue(it.up.get() > 0 && it.down.get() > 0) }
        assertTrue((System.nanoTime() - t0) / 1_000_000 <= TimeUnit.MINUTES.toMillis(5) * 3 / 2)
    }
}
