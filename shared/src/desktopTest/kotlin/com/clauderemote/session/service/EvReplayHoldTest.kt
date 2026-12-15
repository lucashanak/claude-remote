package com.clauderemote.session.service

import com.clauderemote.session.service.crp.conn.CrpEvPos
import com.clauderemote.session.service.crp.ev.EvPhase
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * KBH-7 (dodatek B2bc-1 §3.2 K4; D18 class b — the hold is new API): a perm/ask that CRP replays from a resumed backlog waits for
 * the end of the replay, so a successor further in the replay supersedes it, through the whole service with a fake streams side.
 */
class EvReplayHoldTest {
    private var rig: WatcherK1Harness? = null
    private val host = EvFakeHost()

    @AfterTest fun tearDown() { rig?.close(); rig = null }

    private fun started(): WatcherK1Harness {
        val h = WatcherK1Harness(streams = host).also { rig = it }
        h.start()
        h.waitUntil(5_000, "the subscription") { host.events.opens.get() == 1 }
        return h
    }

    @Test fun aReplayedPermWhoseSuccessorComesLaterInTheReplayIsNeverShown() {
        val h = started(); val t = System.currentTimeMillis()
        host.events.phase(EvPhase.Backlog(1, CrpEvPos("e", 9), replay = true))
        host.events.clock(1, skewMs = 0, errMs = 1_000)
        host.events.line(1, "events", h.hookLine("perm", t - 2_000, extra = "Bash"))
        Thread.sleep(800)                                     // well past the 250 ms settle: only the hold keeps it back
        host.events.line(1, "events", h.hookLine("stop", t - 1_000))
        host.events.phase(EvPhase.Live(1))
        h.stays(1_000, "a perm notification") { "notify claude-server-k1 perm" in h.hookCalls }
    }

    @Test fun aReplayedPermWithoutSuccessorIsShownAtTheEndOfTheReplay() {
        val h = started(); val t = System.currentTimeMillis()
        host.events.phase(EvPhase.Backlog(1, CrpEvPos("e", 9), replay = true))
        host.events.clock(1, skewMs = 0, errMs = 1_000)
        host.events.line(1, "events", h.hookLine("perm", t - 2_000, extra = "Bash"))
        h.stays(800, "a perm notification during the replay") { "notify claude-server-k1 perm" in h.hookCalls }
        host.events.phase(EvPhase.Live(1))
        h.waitUntil(3_000, "shown at Live") { "notify claude-server-k1 perm" in h.hookCalls }
    }
}
