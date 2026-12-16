package com.clauderemote.integration

import com.clauderemote.model.SessionActivity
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
 * the class. Beyond the eight scenarios, (9) pins the hand-over cap and (10) crd's own rotation under CRP end to end. Caps (dodatek 4 §1): the scenarios ≤ 8 min,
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
        override fun finished(description: Description?) {
            // RK2b-6: every rig is closed; the first fault of a close (the fixture's leak alarm) then fails the test
            val faults = rigs.asReversed().mapNotNull { runCatching { it.close() }.exceptionOrNull() }
            rigs.clear()
            faults.firstOrNull()?.let { throw it }
        }
    }

    private fun rig(
        reapDelayMs: Long = 0, hooksOn: Boolean = true, throttle: Pair<Long, Long>? = null, dev: String = "desktop-ev000001",
        existing: CrdFixture? = null, overlapMaxMs: Long = 30_000, notifyDebounceMs: Long? = null, pipeSeam: Boolean = false,
        rotateEveryMs: Long? = null,
    ) = EvCrdRig(
        reapDelayMs, hooksOn, throttle = throttle, overlapMaxMs = overlapMaxMs, dev = dev, existing = existing,
        notifyDebounceMs = notifyDebounceMs, pipeSeam = pipeSeam, rotateEveryMs = rotateEveryMs,
    ).also { rigs += it; it.touchSources() }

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

    /** What sshd writes when it refuses a session channel (MaxSessions, a failed open). */
    private val REFUSALS = listOf("refused", "administratively prohibited", "no more sessions")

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

    /**
     * The longest time sshd had more than [limit] session channels open in one go, sampled every 20 ms until [stop]. A count
     * alone proves nothing: sshd keeps a channel we closed until it reaped the command, so a step that starts Stage A again at
     * once sees the old one for a moment (round 3b: with sshd reaping 300 ms late the peak is 3 in every run).
     */
    private class OverLimit(r: EvCrdRig, limit: Int) {
        private val run = AtomicBoolean(true)
        @Volatile private var longestMs = 0L
        private val t = thread(isDaemon = true, name = "k5-over-limit") {
            var since: Long? = null
            while (run.get()) {
                val now = EvCrdRig.nowMs()
                if (r.fx.sshdOpenSessions() > limit) longestMs = maxOf(longestMs, now - (since ?: now.also { since = it })) else since = null
                Thread.sleep(20)
            }
        }
        fun stop(): Long { run.set(false); t.join(5_000); return longestMs }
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

    // ---- (4) a restart of the daemon: SNAP epoch, no second Stop notification, and a working session stays working (KBK-14)

    @Test fun aRestartedDaemonsEpochSnapshotNotifiesNoStopTwice() {
        val r = rig()
        r.stopMarker(System.currentTimeMillis() / 1000 - 10)   // baseline
        r.start(); r.handedOver()
        r.stopMarker(System.currentTimeMillis() / 1000)
        r.await("the Stop notified") { r.stops.size == 1 }
        val w = Writer(r, 50)                                   // the session works again after its Stop
        r.await("the session works") { r.activities.lastOrNull() == SessionActivity.WORKING }
        Thread.sleep(500); w.stop()
        r.everyLineOnce(w.written, "before the restart")
        // RK2b-8 (KBK-14): no event after its last `work` — the session works; whatever the restart replays (Stage A's
        // `tail -n 25` of the Stop marker while CRP is down, the epoch backlog) must leave it so
        assertEquals(SessionActivity.WORKING, r.activities.last())
        r.fx.restartDaemon()
        r.await("a new CRP road after the restart", 60_000) { r.crpUps.size >= 2 }
        r.handedOver(60_000)
        Thread.sleep(2_000)
        r.rodeCrp()
        r.await("ev stats snaps > 0") { r.logs.any { Regex("ev stats .* snaps=[1-9]").containsMatchIn(it) } }
        // RK2b-5: the snapshot of the restarted daemon is an epoch one (the source's line, a fixed word)
        r.await("an epoch snapshot") { r.logs.any { it.startsWith("CRP ${r.serverId} ev snap reason=epoch ") } }
        Thread.sleep(1_000)
        assertEquals(1, r.stops.size, "the epoch backlog brought the Stop marker again and it notified twice: ${r.stops}")
        // RK2b-8 (KBK-14): the epoch backlog holds the Stop marker again, yet the session's state is what it was — it works
        assertEquals(SessionActivity.WORKING, r.activities.last(), "the state after the epoch backlog: ${r.activities.takeLast(5)}")
    }

    // ---- (5) the channel ended from the client side (the daemon lives; RK2b-3: the rig closes the CRP channel through the
    //      layer's transport seam, no signal to any process): HELLO.resume ⇒ resumed=replay. While the replay's consumer hangs, nothing
    //      of CRP is live (KH-16 end to end: Stage A keeps the state and reads); then a re-SUB on the RESUMED connection carries
    //      the sentinel and gets a SNAP (KBK-1: a SUB without it would get a replay the source never takes for a snapshot)

    @Test fun aKilledChannelResumesAsAReplay() {
        val r = rig(pipeSeam = true)
        val w = Writer(r, 50)
        r.start(); r.handedOver()
        r.holdCrpAboveRoad = r.crpRoads.last()                // the next road's lines hang in the consumer
        assertTrue(r.closeCrpChannel(), "the CRP channel of the attempt to end")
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

    // ---- (6) hooks off: CRP's attempt decides hooks off, only the Stop marker is understood

    @Test fun withHooksOffOnlyTheStopMarkerIsUnderstood() {
        val r = rig(hooksOn = false)
        r.stopMarker(System.currentTimeMillis() / 1000 - 10)
        r.start(); r.handedOver()
        val at = (1..5).map { r.hookEvent() }
        r.forget()
        r.jarvisAlert("k5-h1")
        r.stopMarker(System.currentTimeMillis() / 1000)
        r.await("the Stop notified over CRP") { r.stops.size == 1 }
        Thread.sleep(1_500)
        assertTrue(at.none { r.applied.containsKey(it) }, "a hook event applied with hooks off")
        // RK2b-5 + RT2b-13: the forget and Jarvis lines of ev are ignored with hooks off too
        assertEquals(emptyList(), r.forgetChecks.toList(), "a forget line handled with hooks off")
        assertFalse("k5-h1" in r.alerts, "a Jarvis line handled with hooks off: ${r.alerts}")
        assertTrue(r.crpLines.get() > 0)
        r.await("ev stats handovers > 0", 10_000) { r.handovers() > 0 }
    }

    // ---- (7) a lever storm ×20 with random delays: one owner after each step, nothing lost

    @Test fun aLeverStormOfTwentyStepsKeepsOneOwnerAndLosesNothing() {
        val r = rig()
        val w = Writer(r, 50)
        r.start(); r.handedOver()
        val mark = r.sshdLog().size
        val over = OverLimit(r, 2)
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
        // RK2b-2 (KBT-3, zadání K5 (7)): sshd refused nothing, never more than Stage A + CRP for longer than sshd needs to reap a
        // closed one, one channel after the calm
        val overMs = over.stop()
        val storm = r.sshdLog().drop(mark)
        assertEquals(emptyList(), storm.filter { l -> REFUSALS.any { l.contains(it, ignoreCase = true) } }.take(5), "sshd refused a channel")
        assertTrue(overMs <= 2_000, "more than two channels for $overMs ms: ${r.maxOpenSince(mark)} ${storm.filter { "session:" in it }.takeLast(12)}")
        assertEquals(1, r.settledSessions(), "one channel (CRP's) after the calm")
    }

    // ---- (8) two rotations, each with its rotator proven (RK2b-1, KBT-5): (a) the Stage A command of a second device rotates
    //      (the writer stands, so there is no tail→mv window); (b) crd rotates at its start while the writer runs and both Stage A
    //      read: the app (Stage A and CRP together) loses nothing and crd's kept tail is what the file starts with. What crd's
    //      rotation alone brings over CRP is (10)'s question: here Stage A would cover a line crd lost (RA3EV-1)

    @Test fun aRotationOfStageAAndThenOneAtCrdsStartLoseNothingToTheApp() {
        val r = rig()
        r.start(); r.handedOver()
        val crdLog = File(r.f.home, ".claude-remote/crd/crd.log")
        fun crdRotations() = r.crdRotations()
        val rotated = r.rotatedFile
        val stale = System.currentTimeMillis() - 25 * 3_600_000L
        fun fresh() = rotated.lastModified() > stale + 3_600_000L

        // (a) Stage A of the second device: its command rotates at its start (> 1000 lines, a stamp older than 24 h)
        // a fresh stamp while the seed is written: without one crd's own periodic check rotated the 1 100 lines first on a slow
        // machine (the file had 200 lines left, so Stage A of the second device had nothing to rotate)
        rotated.writeText("")
        val seed = (1..1_100).map { r.hookEvent() }
        r.await("the seed went through") { seed.all { r.applied.containsKey(it) } }
        rotated.setLastModified(stale)
        val crdBefore = crdRotations()
        // its ev lever goes on only after that: on a slow machine CRP was Live before the watcher opened, and nothing rotated
        val second = rig(dev = "android-ev000002", existing = r.fx)
        second.levers.value = second.levers.value.copy(crdEv = false)
        second.start()
        try { second.await("the second device's Stage A rotated") { fresh() } } catch (e: IllegalStateException) {
            // CI only so far: say what the second device did instead
            throw AssertionError("${e.message}; watcher=${second.stageAChannel() != null} sshd=${r.fx.sshdOpenSessions()} lines=${r.eventsFile.readLines().size} " +
                "stamp_age_s=${(System.currentTimeMillis() - rotated.lastModified()) / 1000} first=${r.logs.takeLast(12)} second=${second.logs.takeLast(20)}")
        }
        second.levers.value = second.levers.value.copy(crdEv = true)
        assertTrue(r.eventsFile.readLines().size <= 200, "Stage A kept its tail: ${r.eventsFile.readLines().size} lines")
        assertEquals(crdBefore, crdRotations(), "crd rotated in (a): ${crdLog.readTextOrEmpty().takeLast(600)}")
        second.handedOver(60_000)
        val w = Writer(r, 50)                                 // crd follows the new inode: what comes now rides CRP
        val more = (1..1_000).map { r.hookEvent() }           // over 1000 lines again for (b)
        r.await("the second seed went through") { more.all { r.applied.containsKey(it) } }

        // (b) crd at its start. The stamp of (a) is fresh, so neither Stage A rotates when the daemon dies; it goes stale only
        // once both Stage A commands read (they check it at their start), so the rotation at the daemon's start is crd's
        r.fx.killOwnDaemon()
        r.await("Stage A owns") { r.owner() == EvPath.STAGE_A }
        second.await("Stage A owns on the second device") { second.owner() == EvPath.STAGE_A }
        val probe = r.hookEvent()
        r.await("its Stage A reads") { r.applied.containsKey(probe) }
        second.await("the second device's Stage A reads") { second.applied.containsKey(probe) }
        assertTrue(r.eventsFile.readLines().size > 1_000, "over 1000 lines before crd's start")
        rotated.setLastModified(stale)
        val tR = System.currentTimeMillis()
        val atR = r.hookEvent()                               // the last line before crd's start (atMs run ahead of the clock)
        r.fx.restartDaemon()                                  // crd rotates at its start
        r.handedOver(60_000)
        second.handedOver(60_000)
        Thread.sleep(2_000); w.stop()
        assertEquals(crdBefore + 1, crdRotations(), "crd's own rotation at its start: ${crdLog.readTextOrEmpty().takeLast(600)}")
        assertTrue(rotated.lastModified() >= tR - 1_000, "crd touched events.rotated")
        val file = r.eventsFile.readLines()
        fun atOf(l: String) = EvCrdRig.atOf(l)
        val keptOld = file.count { l -> atOf(l)?.let { it <= atR } == true }
        assertTrue(atOf(file.first())?.let { it <= atR } == true, "the file starts with crd's kept tail: ${file.first()} (last before the start $atR)")
        assertTrue(keptOld in 100..200, "crd kept the tail of 200 lines: $keptOld lines from before its start")
        r.everyLineOnce(seed + more + probe + atR + w.written, "two rotations")
        r.rodeCrp()
        assertTrue(second.crpLines.get() > 0, "the second device rode CRP too")
    }

    /** The rotations of `events` crd logged. */
    private fun EvCrdRig.crdRotations(): Int = crdLogLines().count { " ev=rotate " in it && "src=events" in it }
    private fun EvCrdRig.crdLogLines(): List<String> = File(f.home, ".claude-remote/crd/crd.log").readTextOrEmpty().lines()

    /** `flock` (the one crd takes; a Java file lock is another kind) on [file] by a process of the fixture's root, until [close]. */
    private class FlockHolder(r: EvCrdRig, file: File) : AutoCloseable {
        private val p = ProcessBuilder("flock", "-w", "5", file.absolutePath, "sh", "-c", "echo held; exec cat >/dev/null")
            .also { it.environment()["CRD_TEST_ROOT"] = r.f.root.absolutePath }.start()   // the fixture's close() sweeps it if we fail
        init { assertEquals("held", p.inputStream.bufferedReader().readLine(), "flock on $file") }
        override fun close() { p.outputStream.close(); assertTrue(p.waitFor(5, TimeUnit.SECONDS), "the flock holder ended") }
    }

    // ---- (10) crd's own rotation while CRP owns the state and no Stage A runs (RA3EV-1, RV3EV-2): it waits for rotate.lock,
    //      and every line written around it comes over CRP exactly once — counted before the reducer, on CRP's lines alone
    //      (the window between crd's copy and its rename is microseconds here: lines of a crd that loses them only in it are
    //      the business of crd's own Go tests, e.g. TestRotationUnderAppendersLosesNoLine, which hold it open)

    @Test fun crdsRotationUnderCrpWaitsForTheLockAndBringsEveryLineOverCrpOnce() {
        val r = rig(rotateEveryMs = 300)
        r.rotatedFile.writeText("")                           // a fresh stamp: nobody rotates yet
        r.start(); r.handedOver()
        r.await("Stage A ended") { r.stageAChannel() == null }
        // sshd reaps the watcher's session once its tail writes into the closed channel: a line makes it write
        try { r.await("CRP's channel alone", 45_000) { r.hookEvent(); r.settledSessions() == 1 } } catch (e: IllegalStateException) {
            throw AssertionError("${e.message}; sshd=${r.fx.sshdOpenSessions()} watcher=${r.stageAChannel() != null} logs=${r.logs.takeLast(25)}")
        }
        val owners = r.owners.size
        val seed = (1..1_100).map { r.hookEvent() }           // over 1000 lines
        r.await("the seed came over CRP") { seed.all { r.crpAts.containsKey(it) } }
        val w = Writer(r, 5)
        val lock = FlockHolder(r, r.rotateLock)
        lock.use {
            r.rotatedFile.setLastModified(System.currentTimeMillis() - 25 * 3_600_000L)
            r.await("crd skips its rotation, the lock is held") { r.crdLogLines().any { " ev=rotate-skip " in it && "src=events" in it && "why=lock" in it } }
            assertEquals(0, r.crdRotations(), "crd rotated although rotate.lock was held")
        }
        r.await("crd rotated once the lock was free") { r.crdRotations() == 1 }
        val after = r.hookEvent()
        Thread.sleep(1_500); w.stop()
        val all = seed + w.written + after
        runCatching { r.await("every line over CRP", 10_000) { all.all { r.crpAts.containsKey(it) } } }
        val lost = all.filter { !r.crpAts.containsKey(it) }
        assertEquals(emptyList(), lost.take(20), "${lost.size} of ${all.size} lines lost by crd's own rotation")
        val twice = all.filter { r.crpAts.getValue(it).get() > 1 }
        assertEquals(emptyList(), twice.take(20), "${twice.size} lines came over CRP twice")
        r.everyLineOnce(all, "crd's rotation")
        assertEquals(1, r.crdRotations(), "one rotation, then a fresh stamp")
        assertTrue(r.eventsFile.readLines().size < 1_000, "the file was rotated: ${r.eventsFile.readLines().size} lines")
        assertEquals(owners, r.owners.size, "CRP owned the state throughout: ${r.owners.drop(owners)}")
        assertEquals(1, r.settledSessions(), "no Stage A meanwhile")
        r.rodeCrp()
    }

    // ---- EV-2: the acceptance B2b §7 b. 2 as an integration test

    /**
     * 20 hand-overs (lever off/on, the connection stays) with a writer of 1 000 lines through a slow uplink (ThrottleRelay):
     * 0 lost, no Stop notification twice, the overlap Stage A + CRP p95 ≤ 2 s (from CRP's road up to the hand-over), one LONG
     * channel fewer after `Live`, no false `hung`. The measured p95 goes to the evidence (printed).
     */
    @Test fun acceptanceTwentyHandOversWithAThousandLinesThroughASlowUplink() {
        val t0 = System.nanoTime()
        val r = rig(throttle = 250_000L to 16_000L, notifyDebounceMs = 0)   // RK2b-7: every marker's alert counts
        r.stopMarker(System.currentTimeMillis() / 1000 - 300)   // baseline: older than the first-sighting grace (120 s), silent
        r.start(); r.handedOver(60_000)
        val written = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val overlaps = ArrayList<Long>()
        var markers = 0
        val markerEpochs = ArrayList<Long>()
        for (i in 1..20) {
            r.levers.value = r.levers.value.copy(crdEv = false)
            r.await("cycle $i: Stage A owns and reads") { r.owner() == EvPath.STAGE_A && r.stageAChannel() != null }
            repeat(25) { written += r.hookEvent(); Thread.sleep(10) }
            val ups = r.crpUps.size; val owned = r.owners.size
            r.levers.value = r.levers.value.copy(crdEv = true)
            repeat(25) { written += r.hookEvent(); Thread.sleep(10) }
            r.handedOver(60_000)
            val epoch = System.currentTimeMillis() / 1000 + i
            r.stopMarker(epoch); markers++; markerEpochs += epoch
            val up = r.crpUps.drop(ups).firstOrNull()
            val own = r.owners.drop(owned).firstOrNull { it.second == EvPath.CRP }?.first
            if (up != null && own != null) overlaps += own - up
        }
        r.everyLineOnce(written, "20 hand-overs", 30_000)
        r.rodeCrp()
        // RK2b-7: without the 5 s debounce (seam) every marker alerts exactly once — each cycle's Stage A replays the markers
        // of the cycles before (`tail -n 25`) and the sentinel SUB's backlog brings them over CRP again; none alerts twice
        r.await("every Stop marker alerted", 10_000) { r.stops.size >= markers }
        Thread.sleep(2_000)
        assertEquals(markerEpochs, r.stopEpochs.filterNotNull().sorted(), "the markers that went past the epoch gate, each once")
        assertEquals(markers, r.stops.size, "alerts for $markers markers (one per marker): epochs ${r.stopEpochs}")
        val last = System.currentTimeMillis() / 1000 + 30
        r.stopMarker(last); markers++; markerEpochs += last
        r.await("the last Stop notified") { r.stops.size == markers }
        Thread.sleep(2_000)
        assertEquals(markers, r.stops.size, "the last Stop notified twice")
        assertEquals(markerEpochs, r.stopEpochs.filterNotNull().sorted())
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
