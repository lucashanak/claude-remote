package com.clauderemote.session.service

import com.clauderemote.storage.AppSettings
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CommFlagsTest {
    private val logged = mutableListOf<String>()
    private var oldPlatformLog: ((String, String, String, Throwable?) -> Unit)? = null

    @BeforeTest fun reset() {
        CommFlags.resetForTest()
        logged.clear()
        oldPlatformLog = FileLogger.platformLog
        FileLogger.platformLog = { _, tag, msg, _ -> if (tag == "CommFlags") logged += msg }
    }

    @AfterTest fun restore() {
        FileLogger.platformLog = oldPlatformLog
        CommFlags.resetForTest()
    }

    private fun raw(
        pool: Boolean = false, exec: Boolean = false, hooks: Boolean = false,
        lazy: Boolean = false, fg: Boolean = false,
    ) = CommFlags.Raw(pool = pool, exec = exec, hooks = hooks, lazy = lazy, fgDeadlink = fg)

    @Test fun shippedDefaultsAreThePlanDefaults() {
        val e = CommFlags.resolve(CommFlags.Raw())
        assertTrue(e.pool && e.exec && e.hooks)
        assertFalse(e.lazy)
        assertFalse(e.fgDeadlink)
        assertEquals(6, e.warmTabs)
        assertEquals(120, e.bgParkGraceS)
        assertTrue(e.notes.isEmpty())
    }

    @Test fun allOffIsValidLegacy() {
        val e = CommFlags.resolve(raw())
        assertFalse(e.pool || e.exec || e.hooks || e.lazy || e.fgDeadlink)
        assertTrue(e.notes.isEmpty())
        assertEquals(3, e.shellCap)
    }

    @Test fun safeCombinationsAreKeptVerbatim() {
        val safe = listOf(
            raw(pool = true),
            raw(pool = true, exec = true),
            raw(pool = true, exec = true, hooks = true),
            raw(pool = true, exec = true, hooks = true, lazy = true),
            raw(pool = true, exec = true, hooks = true, lazy = true, fg = true),
            raw(pool = true, fg = true),
        )
        for (r in safe) {
            val e = CommFlags.resolve(r)
            assertEquals(r.pool, e.pool); assertEquals(r.exec, e.exec); assertEquals(r.hooks, e.hooks)
            assertEquals(r.lazy, e.lazy); assertEquals(r.fgDeadlink, e.fgDeadlink)
            assertTrue(e.notes.isEmpty(), "no downgrade for $r: ${e.notes}")
        }
    }

    @Test fun shellCapIs8OnlyWithPoolAndExecElse3() {
        assertEquals(3, CommFlags.resolve(raw(pool = true)).shellCap)
        assertEquals(8, CommFlags.resolve(raw(pool = true, exec = true)).shellCap)
        assertEquals(3, CommFlags.resolve(raw(exec = true)).shellCap) // exec alone is downgraded
    }

    @Test fun everyInvalidCombinationIsDowngradedWithNote() {
        // Exhaustive over all 32 raw combinations: post-conditions + a note per downgrade.
        for (bits in 0 until 32) {
            val r = raw(bits and 1 != 0, bits and 2 != 0, bits and 4 != 0, bits and 8 != 0, bits and 16 != 0)
            val e = CommFlags.resolve(r)
            // implications hold on the result
            if (e.exec) assertTrue(e.pool, "exec ⇒ pool for $r")
            if (e.hooks) assertTrue(e.pool && e.exec, "hooks ⇒ pool ∧ exec for $r")
            if (e.lazy) assertTrue(e.pool && e.exec && e.hooks, "lazy ⇒ pool ∧ exec ∧ hooks for $r")
            if (e.fgDeadlink) assertTrue(e.pool, "fg ⇒ pool for $r")
            // a flag is only ever turned off, and every turn-off is logged
            for (g in CommFlags.ALL_GROUPS) {
                if (!r.let { raw -> when (g) {
                        CommFlags.POOL -> raw.pool; CommFlags.EXEC -> raw.exec; CommFlags.HOOKS -> raw.hooks
                        CommFlags.LAZY -> raw.lazy; CommFlags.FG_DEADLINK -> raw.fgDeadlink
                        else -> false /* crd: per server only, never without a server id */ } }) {
                    assertFalse(e.isOn(g), "$g must not turn on by itself for $r")
                } else if (!e.isOn(g)) {
                    assertTrue(e.notes.any { it.startsWith("CommFlags: $g forced off because ") }, "note for $g in $r")
                }
            }
        }
    }

    @Test fun specificDowngradeReasons() {
        assertEquals(
            listOf("CommFlags: exec forced off because pool is off", "CommFlags: hooks forced off because pool is off",
                "CommFlags: lazy forced off because pool is off"),
            CommFlags.resolve(raw(exec = true, hooks = true, lazy = true)).notes,
        )
        val e = CommFlags.resolve(raw(pool = true, exec = true, lazy = true))
        assertFalse(e.lazy)
        assertEquals(listOf("CommFlags: lazy forced off because hooks is off"), e.notes)
        assertFalse(CommFlags.resolve(raw(fg = true)).fgDeadlink)
    }

    @Test fun hooksImplicationIsExplicitNotJustViaLazy() {
        val e = CommFlags.resolve(raw(pool = true, hooks = true)) // exec off
        assertFalse(e.hooks)
        assertEquals(listOf("CommFlags: hooks forced off because exec is off"), e.notes)
    }

    @Test fun serverOffTurnsGroupsOffAndCascades() {
        val all = CommFlags.Raw(pool = true, exec = true, hooks = true, lazy = true, fgDeadlink = true)
        val e = CommFlags.resolve(all, "s1", setOf("hooks"))
        assertFalse(e.hooks); assertFalse(e.lazy) // lazy needs hooks
        assertTrue(e.pool && e.exec && e.fgDeadlink)
        val e2 = CommFlags.resolve(all, "s1", setOf("exec"))
        assertFalse(e2.exec); assertFalse(e2.hooks); assertFalse(e2.lazy)
        assertEquals(3, e2.shellCap)
    }

    @Test fun serverOffPoolCascadesToEverythingThatNeedsIt() {
        val all = CommFlags.Raw(pool = true, exec = true, hooks = true, lazy = true, fgDeadlink = true)
        val e = CommFlags.resolve(all, "s1", setOf("pool"))
        assertFalse(e.pool || e.exec || e.hooks || e.lazy || e.fgDeadlink, "pool is the root of every implication")
        assertEquals(3, e.shellCap)
        assertTrue(e.notes.any { it == "CommFlags: pool forced off because server-side force-off" })
        assertTrue(e.notes.any { it == "CommFlags: exec forced off because pool is off" })
    }

    @Test fun serverOffFgDeadlinkTurnsOnlyThatGroupOff() {
        val all = CommFlags.Raw(pool = true, exec = true, hooks = true, lazy = true, fgDeadlink = true)
        val e = CommFlags.resolve(all, "s1", setOf("fg_deadlink"))
        assertFalse(e.fgDeadlink)
        assertTrue(e.pool && e.exec && e.hooks && e.lazy)
        assertEquals(listOf("CommFlags: fg_deadlink forced off because server-side force-off"), e.notes)
    }

    @Test fun bgParkGraceIsClampedWithNote() {
        assertEquals(CommFlags.BG_PARK_GRACE_MIN_S, CommFlags.resolve(CommFlags.Raw(bgParkGraceS = -5)).bgParkGraceS)
        assertEquals(CommFlags.BG_PARK_GRACE_MAX_S, CommFlags.resolve(CommFlags.Raw(bgParkGraceS = 1_000_000)).bgParkGraceS)
        assertTrue(CommFlags.resolve(CommFlags.Raw(bgParkGraceS = -5)).notes.single().contains("comm_bg_park_grace_s -5 clamped"))
        assertEquals(120, CommFlags.resolve(CommFlags.Raw()).bgParkGraceS)
        assertTrue(CommFlags.resolve(CommFlags.Raw(bgParkGraceS = 600)).notes.isEmpty())
    }

    @Test fun serverOffCanOnlyTurnOffNeverOn() {
        val e = CommFlags.resolve(raw(pool = true), "s1", setOf("lazy", "exec", "hooks"))
        assertTrue(e.pool); assertFalse(e.exec || e.hooks || e.lazy)
    }

    @Test fun legacySetWinsOverEverything() {
        val all = CommFlags.Raw(pool = true, exec = true, hooks = true, lazy = true, fgDeadlink = true, legacyServers = setOf("old"))
        val e = CommFlags.resolve(all, "old", emptySet())
        assertFalse(e.pool || e.exec || e.hooks || e.lazy || e.fgDeadlink)
        assertEquals(3, e.shellCap)
        val other = CommFlags.resolve(all, "new")
        assertTrue(other.pool && other.exec && other.hooks && other.lazy && other.fgDeadlink)
        // legacy also beats "server-off says nothing"
        assertFalse(CommFlags.resolve(all, "old", setOf("lazy")).pool)
    }

    @Test fun warmTabsClampedToFiveEightWithNote() {
        assertEquals(5, CommFlags.resolve(CommFlags.Raw(warmTabs = 3)).warmTabs)
        assertEquals(8, CommFlags.resolve(CommFlags.Raw(warmTabs = 99)).warmTabs)
        assertEquals(5, CommFlags.resolve(CommFlags.Raw(warmTabs = 5)).warmTabs)
        assertEquals(8, CommFlags.resolve(CommFlags.Raw(warmTabs = 8)).warmTabs)
        assertEquals(7, CommFlags.resolve(CommFlags.Raw(warmTabs = 7)).warmTabs)
        assertTrue(CommFlags.resolve(CommFlags.Raw(warmTabs = 3)).notes.single().contains("clamped to 5"))
        assertTrue(CommFlags.resolve(CommFlags.Raw(warmTabs = 6)).notes.isEmpty())
    }

    @Test fun holderCurrentAndPerServerView() {
        assertTrue(CommFlags.deviceDefaults.value.pool)
        CommFlags.set(CommFlags.Raw(pool = true, exec = true, hooks = true, lazy = true, legacyServers = setOf("old")))
        assertTrue(CommFlags.deviceDefaults.value.lazy)
        assertFalse(CommFlags.effectiveFor("old").pool)
        CommFlags.applyServerOff("srv", setOf("lazy", "bogus"))
        assertFalse(CommFlags.effectiveFor("srv").lazy)
        assertTrue(CommFlags.effectiveFor("srv").hooks)
        assertTrue(CommFlags.effectiveFor("other").lazy)
        CommFlags.applyServerOff("srv", emptySet())
        assertTrue(CommFlags.effectiveFor("srv").lazy)
    }

    @Test fun applyServerOffIgnoresUnknownNames() {
        CommFlags.applyServerOff("srv", setOf("bogus"))
        assertTrue(CommFlags.effectiveFor("srv").pool)
    }

    @Test fun deviceDefaultsIgnoreLegacyAndServerOffButPerServerViewsHonourThem() {
        CommFlags.set(CommFlags.Raw(pool = true, exec = true, hooks = true, legacyServers = setOf("old")))
        CommFlags.applyServerOff("srv", setOf("hooks"))
        assertTrue(CommFlags.deviceDefaults.value.pool && CommFlags.deviceDefaults.value.hooks)
        assertFalse(CommFlags.effectiveFor("old").pool)
        assertFalse(CommFlags.effectiveFor("srv").hooks)
    }

    @Test fun serverOffAndLegacyAreLoggedPerServerOncePerChange() {
        CommFlags.set(CommFlags.Raw(pool = true, exec = true, hooks = true, lazy = true))
        CommFlags.applyServerOff("srv", setOf("hooks"))
        assertTrue(logged.any { it == "[srv] CommFlags: hooks forced off because server-side force-off" }, logged.toString())
        assertTrue(logged.any { it == "[srv] CommFlags: lazy forced off because hooks is off" }, logged.toString())
        val n = logged.size
        fun notes() = logged.count { "flags:" !in it }
        val m = notes()
        CommFlags.applyServerOff("srv", setOf("hooks")) // same again: nothing new to say
        assertEquals(n, logged.size, logged.toString())
        CommFlags.applyServerOff("srv", emptySet())
        CommFlags.applyServerOff("srv", setOf("hooks")) // forced off anew after being cleared: logged again
        assertEquals(m + 2, notes(), logged.toString())

        CommFlags.set(CommFlags.Raw(pool = true, exec = true, hooks = true, lazy = true, legacyServers = setOf("old")))
        assertTrue(logged.any { it == "[old] CommFlags: all groups forced off because server old is in the legacy set" }, logged.toString())
    }

    @Test fun effectiveFlowFollowsSettingsLegacyAndServerOff() = runTest {
        val flow = CommFlags.effectiveFlow("s1")
        assertTrue(flow.value.pool && flow.value.hooks && !flow.value.lazy)
        val seen = mutableListOf<CommFlags.Effective>()
        val job = launch(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) { flow.collect { seen += it } }
        CommFlags.set(CommFlags.Raw(pool = true, exec = true, hooks = true, lazy = true))
        assertTrue(flow.value.lazy)
        CommFlags.applyServerOff("s1", setOf("lazy"))
        assertFalse(flow.value.lazy)
        assertTrue(flow.value.hooks)
        CommFlags.applyServerOff("other", setOf("pool")) // another server: no effect on s1
        assertTrue(flow.value.pool)
        CommFlags.set(CommFlags.Raw(pool = true, exec = true, hooks = true, lazy = true, legacyServers = setOf("s1")))
        assertFalse(flow.value.pool)
        assertTrue(CommFlags.effectiveFlow("other").let { !it.value.pool }, "server-off for 'other' is visible through its own flow")
        assertEquals(seen.last(), flow.value)
        assertTrue(seen.size >= 4, "every change was emitted: ${seen.size}")
        job.cancel()
    }

    @Test fun hookInstallRequestIsAOneShotPerServerEventAndNothingIsStored() = runTest {
        // nobody listening: the request is simply gone, a later listener does not see it
        CommFlags.requestHooksInstall("early")
        val got = mutableListOf<String>()
        val job = launch(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
            CommFlags.hookInstallRequests.collect { got += it }
        }
        assertEquals(emptyList(), got)
        CommFlags.requestHooksInstall("srv-1")
        CommFlags.requestHooksInstall("srv-2")
        assertEquals(listOf("srv-1", "srv-2"), got)
        job.cancel()
        // not persisted anywhere
        val store = FakeKeyValueStore()
        CommFlags.requestHooksInstall("srv-3")
        AppSettings(store).publishCommFlags()
        assertTrue(store.map.keys.none { it.contains("install") }, store.map.keys.toString())
    }

    @Test fun legacyServerIdsWithCommasAndBackslashesSurviveTheRoundTrip() {
        val store = FakeKeyValueStore()
        val ids = setOf("plain", "a,b", "c\\d", "e\\,f")
        AppSettings(store).commLegacyServers = ids
        assertEquals(ids, AppSettings(store).commLegacyServers)
        // lists written by older builds (plain comma-separated) still parse
        assertEquals(setOf("x", "y"), AppSettings(FakeKeyValueStore(mapOf("comm_legacy_servers" to "x, y,,"))).commLegacyServers)
    }

    @Test fun concurrentSettersDoNotLoseTheLastUpdate() {
        val threads = (1..8).map { i ->
            Thread { repeat(200) { CommFlags.applyServerOff("s$i", setOf("lazy")); CommFlags.applyServerOff("s$i", emptySet()) } }
        }
        threads.forEach { it.start() }; threads.forEach { it.join() }
        CommFlags.set(CommFlags.Raw(pool = true, exec = true, hooks = true, lazy = true))
        for (i in 1..8) assertTrue(CommFlags.effectiveFor("s$i").lazy)
        assertTrue(CommFlags.deviceDefaults.value.lazy)
    }

    @Test fun appSettingsRoundTripAndPublish() {
        val store = FakeKeyValueStore()
        val s = AppSettings(store)
        // defaults
        val d = s.commFlagsRaw()
        assertEquals(CommFlags.Raw(), d)
        s.commLazy = true; s.commWarmTabs = 7; s.commLegacyServers = setOf("a", "b")
        val r = AppSettings(store).commFlagsRaw()
        assertTrue(r.lazy); assertEquals(7, r.warmTabs); assertEquals(setOf("a", "b"), r.legacyServers)
        AppSettings(store).publishCommFlags()
        assertEquals(7, CommFlags.deviceDefaults.value.warmTabs)
        assertFalse(CommFlags.effectiveFor("a").pool) // legacy server
        assertTrue(CommFlags.effectiveFor("c").pool)
    }

    // ---- crd (B2 celek 1I, KH-13) ----

    private val allOn = CommFlags.Raw(pool = true, exec = true, hooks = true, crdServers = setOf("s1"))

    @Test fun crdIsInAllGroupsAndOptInPerServerOnly() {
        assertTrue(CommFlags.CRD in CommFlags.ALL_GROUPS)
        assertEquals("crd", CommFlags.CRD)
        // shipped default: nobody opted in
        assertFalse(CommFlags.resolve(CommFlags.Raw(), "s1").crd)
        // opted in for s1 only
        assertTrue(CommFlags.resolve(allOn, "s1").crd)
        assertTrue(CommFlags.resolve(allOn, "s1").isOn(CommFlags.CRD))
        assertFalse(CommFlags.resolve(allOn, "s2").crd)
        // never device-wide: without a server id crd is off, and that is not a downgrade (no note)
        assertFalse(CommFlags.resolve(allOn).crd)
        assertTrue(CommFlags.resolve(allOn).notes.isEmpty())
        assertTrue(CommFlags.resolve(allOn, "s1").notes.isEmpty(), CommFlags.resolve(allOn, "s1").notes.toString())
    }

    @Test fun crdImpliesPoolAndExec() {
        val noExec = CommFlags.resolve(allOn.copy(exec = false), "s1")
        assertFalse(noExec.crd)
        assertTrue(noExec.notes.contains("CommFlags: crd forced off because exec is off"), noExec.notes.toString())
        val noPool = CommFlags.resolve(allOn.copy(pool = false), "s1")
        assertFalse(noPool.crd)
        assertTrue(noPool.notes.contains("CommFlags: crd forced off because pool is off"), noPool.notes.toString())
        // hooks / lazy / fg are not needed
        assertTrue(CommFlags.resolve(allOn.copy(hooks = false, lazy = false, fgDeadlink = false), "s1").crd)
        // exhaustive over pool × exec: crd ⇒ pool ∧ exec on the result
        for (pool in listOf(false, true)) for (exec in listOf(false, true)) {
            val e = CommFlags.resolve(allOn.copy(pool = pool, exec = exec), "s1")
            assertEquals(e.pool && e.exec, e.crd, "pool=$pool exec=$exec")
        }
    }

    @Test fun crdServerForceOffAndCascades() {
        CommFlags.set(allOn)
        assertTrue(CommFlags.effectiveFor("s1").crd)
        CommFlags.applyServerOff("s1", setOf("crd"))
        val e = CommFlags.effectiveFor("s1")
        assertFalse(e.crd)
        assertTrue(e.pool && e.exec && e.hooks, "crd force-off touches nothing else")
        assertTrue(e.notes.contains("CommFlags: crd forced off because server-side force-off"), e.notes.toString())
        // a force-off of exec takes crd with it (implication), as does pool
        CommFlags.applyServerOff("s1", setOf("exec"))
        assertFalse(CommFlags.effectiveFor("s1").crd)
        CommFlags.applyServerOff("s1", setOf("pool"))
        assertFalse(CommFlags.effectiveFor("s1").crd)
        // cleared: back on
        CommFlags.applyServerOff("s1", emptySet())
        assertTrue(CommFlags.effectiveFor("s1").crd)
        // force-off of another server does not reach s1
        CommFlags.applyServerOff("s2", setOf("crd"))
        assertTrue(CommFlags.effectiveFor("s1").crd)
    }

    // ---- crd stream levers (K0.10, L5): narrow crd, never widen it; gate §3 c: on only by the server's opt-in ----

    /** Both levers opted in by the server (`client-flags.json {"on":["crd-ev","crd-tx"]}`, gate §3 c). */
    private val bothOn = setOf(CommFlags.CRD_EV, CommFlags.CRD_TX)

    @Test fun theStreamLeversAreGroupsOfTheServerForceOffAndNothingElse() {
        assertEquals("crd-ev", CommFlags.CRD_EV)
        assertEquals("crd-tx", CommFlags.CRD_TX)
        assertTrue(CommFlags.CRD_EV in CommFlags.ALL_GROUPS && CommFlags.CRD_TX in CommFlags.ALL_GROUPS)
        // on exactly where crd is on and the server opted in, no Raw switch needed (and none exists)
        val on = CommFlags.resolve(allOn, "s1", serverOn = bothOn)
        assertTrue(on.crd && on.crdEv && on.crdTx)
        assertTrue(on.isOn(CommFlags.CRD_EV) && on.isOn(CommFlags.CRD_TX))
        assertTrue(on.notes.isEmpty(), on.notes.toString())
        // never without crd: another server, no server id, crd forced off by an implication or by the legacy set
        for (e in listOf(
            CommFlags.resolve(allOn, "s2", serverOn = bothOn), CommFlags.resolve(allOn, serverOn = bothOn),
            CommFlags.resolve(allOn.copy(exec = false), "s1", serverOn = bothOn),
            CommFlags.resolve(allOn.copy(legacyServers = setOf("s1")), "s1", serverOn = bothOn),
        )) {
            assertFalse(e.crd || e.crdEv || e.crdTx || e.isOn(CommFlags.CRD_EV) || e.isOn(CommFlags.CRD_TX), e.toString())
        }
    }

    @Test fun aLeverForceOffSwitchesOnlyThatLeverOffAndSaysSo() {
        val ev = CommFlags.resolve(allOn, "s1", setOf(CommFlags.CRD_EV), bothOn)
        assertTrue(ev.crd && ev.crdTx && !ev.crdEv)
        assertEquals(listOf("CommFlags: crd-ev forced off because server-side force-off"), ev.notes)
        val tx = CommFlags.resolve(allOn, "s1", setOf(CommFlags.CRD_TX), bothOn)
        assertTrue(tx.crd && tx.crdEv && !tx.crdTx)
        assertEquals(listOf("CommFlags: crd-tx forced off because server-side force-off"), tx.notes)
        // the force-off of crd itself takes both with it, and says it once for crd (the levers were never on)
        val crd = CommFlags.resolve(allOn, "s1", setOf(CommFlags.CRD, CommFlags.CRD_EV), bothOn)
        assertTrue(!crd.crd && !crd.crdEv && !crd.crdTx)
        assertEquals(listOf("CommFlags: crd forced off because server-side force-off"), crd.notes)
        // a force-off only turns off: a server where crd is off gets no lever and no note
        assertEquals(emptyList(), CommFlags.resolve(allOn, "s2", setOf(CommFlags.CRD_EV), bothOn).notes)
    }

    @Test fun aLeverForceOffReachesTheLiveFlowThroughApplyServerOff() {
        CommFlags.set(allOn)
        CommFlags.applyServerOn("s1", bothOn)
        CommFlags.applyServerOff("s1", setOf(CommFlags.CRD_EV, "not-a-group"))
        assertEquals(CommFlags.effectiveFor("s1").crdEv, CommFlags.effectiveFlow("s1").value.crdEv)
        assertFalse(CommFlags.effectiveFlow("s1").value.crdEv)
        assertTrue(CommFlags.effectiveFlow("s1").value.crdTx)
        CommFlags.applyServerOff("s1", emptySet())
        assertTrue(CommFlags.effectiveFlow("s1").value.crdEv, "cleared: back on")
    }

    // ---- gate §3 c (dodatek B2bc-4 K2-6): D18 a1 against BASE `da8df463` (there the levers = crd) ----

    @Test fun withoutTheServersOptInNoLeverIsOnEvenWithCrd() {
        assertFalse(CommFlags.STREAMS_DEFAULT_ON, "the gate ships closed")
        val e = CommFlags.resolve(allOn, "s1")
        assertTrue(e.crd)
        assertFalse(e.crdEv || e.crdTx || e.isOn(CommFlags.CRD_EV) || e.isOn(CommFlags.CRD_TX), e.toString())
        assertTrue(e.notes.isEmpty(), "a lever that was never on gets no note: ${e.notes}")
        // the live view: crd on, no file read yet (the state right after a start of the app)
        CommFlags.set(allOn)
        assertTrue(CommFlags.effectiveFor("s1").crd)
        assertFalse(CommFlags.effectiveFlow("s1").value.crdEv || CommFlags.effectiveFlow("s1").value.crdTx)
    }

    @Test fun eachLeverIsOnlyWhatTheServerOptedIn() {
        val ev = CommFlags.resolve(allOn, "s1", serverOn = setOf(CommFlags.CRD_EV))
        assertTrue(ev.crd && ev.crdEv && !ev.crdTx, ev.toString())
        val tx = CommFlags.resolve(allOn, "s1", serverOn = setOf(CommFlags.CRD_TX))
        assertTrue(tx.crd && !tx.crdEv && tx.crdTx, tx.toString())
    }

    @Test fun anOptInWithoutCrdSwitchesNothingOn() {
        for (e in listOf(
            CommFlags.resolve(allOn, "s2", serverOn = bothOn), // crd not opted in on this device
            CommFlags.resolve(allOn, "s1", setOf(CommFlags.CRD), bothOn), // crd forced off
            CommFlags.resolve(allOn.copy(exec = false), "s1", serverOn = bothOn), // crd fails its implication
            CommFlags.resolve(allOn.copy(legacyServers = setOf("s1")), "s1", serverOn = bothOn + CommFlags.CRD),
        )) {
            assertFalse(e.crd || e.crdEv || e.crdTx, e.toString())
        }
        // `on` never switches crd (or any other group) on
        val other = CommFlags.resolve(raw(), "s1", serverOn = setOf(CommFlags.CRD, CommFlags.POOL, CommFlags.EXEC) + bothOn)
        assertFalse(other.crd || other.pool || other.exec || other.crdEv || other.crdTx, other.toString())
    }

    @Test fun theForceOffWinsOverTheOptIn() {
        val e = CommFlags.resolve(allOn, "s1", bothOn, bothOn)
        assertTrue(e.crd && !e.crdEv && !e.crdTx, e.toString())
        CommFlags.set(allOn)
        CommFlags.applyServerOn("s1", bothOn)
        CommFlags.applyServerOff("s1", setOf(CommFlags.CRD_TX))
        assertTrue(CommFlags.effectiveFlow("s1").value.crdEv)
        assertFalse(CommFlags.effectiveFor("s1").crdTx)
    }

    @Test fun anUnknownNameInTheOptInIsIgnoredAndAnEmptyOneClearsIt() {
        CommFlags.set(allOn)
        val flow = CommFlags.effectiveFlow("s1")
        CommFlags.applyServerOn("s1", setOf("crd-evx", "CRD-EV", "", "hooks"))
        assertFalse(flow.value.crdEv || flow.value.crdTx, flow.value.toString())
        assertTrue(flow.value.hooks)
        CommFlags.applyServerOn("s1", setOf("crd-evx", CommFlags.CRD_EV))
        assertTrue(flow.value.crdEv && !flow.value.crdTx, "the live flow follows the opt-in")
        CommFlags.applyServerOn("s1", emptySet())
        assertFalse(flow.value.crdEv, "cleared: back off")
        // another server's opt-in does not reach s1
        CommFlags.applyServerOn("s2", bothOn)
        assertFalse(CommFlags.effectiveFor("s1").crdEv)
    }

    @Test fun crdLegacyServerWins() {
        val e = CommFlags.resolve(allOn.copy(legacyServers = setOf("s1")), "s1")
        assertFalse(e.crd)
        // switched off by the legacy rule itself, like every group: one note, no implication note for crd
        assertEquals(listOf("CommFlags: all groups forced off because server s1 is in the legacy set"), e.notes)
    }

    @Test fun crdForceOffReachesTheLiveFlowAndIsLoggedOnce() = runTest {
        CommFlags.set(allOn)
        val flow = CommFlags.effectiveFlow("s1")
        assertTrue(flow.value.crd)
        CommFlags.applyServerOff("s1", setOf("crd"))
        assertFalse(flow.value.crd)
        assertEquals(1, logged.count { it == "[s1] CommFlags: crd forced off because server-side force-off" }, logged.toString())
        CommFlags.applyServerOff("s1", setOf("crd"))
        assertEquals(1, logged.count { it == "[s1] CommFlags: crd forced off because server-side force-off" }, logged.toString())
    }

    @Test fun crdServersPersistInAppSettings() {
        val store = FakeKeyValueStore()
        val s = AppSettings(store)
        assertEquals(emptySet(), s.commCrdServers)
        s.setCommCrd("a,b", true)
        s.setCommCrd("c", true)
        assertEquals(setOf("a,b", "c"), AppSettings(store).commCrdServers)
        assertEquals(setOf("a,b", "c"), AppSettings(store).commFlagsRaw().crdServers)
        // setCommCrd publishes: the per-server view follows at once
        assertTrue(CommFlags.effectiveFor("c").crd)
        assertFalse(CommFlags.effectiveFor("d").crd)
        s.setCommCrd("c", false)
        assertEquals(setOf("a,b"), AppSettings(store).commCrdServers)
        assertFalse(CommFlags.effectiveFor("c").crd)
        assertTrue(CommFlags.effectiveFor("a,b").crd)
    }

    // ---- Kolo 3 (dodatek B2bc-5 §2.1) ----

    /**
     * (c) RT2b-5 (probe PF1): after the server's opt-in, `effectiveFor` (CLAUDE.md: every per-server decision) agrees with the live
     * flow — for each lever alone and both. Green on BASE3; mutant F1 "`effectiveFor` without `serverOn`" red.
     */
    @Test fun effectiveForAgreesWithTheFlowAfterAnOptIn() {
        CommFlags.set(allOn)
        for (on in listOf(setOf(CommFlags.CRD_EV), setOf(CommFlags.CRD_TX), setOf(CommFlags.CRD_EV, CommFlags.CRD_TX))) {
            CommFlags.applyServerOn("s1", on)
            val flow = CommFlags.effectiveFlow("s1").value
            assertEquals(CommFlags.CRD_EV in on, flow.crdEv, "$on")
            assertEquals(CommFlags.CRD_TX in on, flow.crdTx, "$on")
            assertEquals(flow, CommFlags.effectiveFor("s1"), "$on")
        }
    }

    // ---- crd-in (batch B6, R11): chat messages over crd, only by the server's opt-in ----

    @Test fun crdInIsOnOnlyWhereTheServerOptedInAndCrdIsOn() {
        assertEquals("crd-in", CommFlags.CRD_IN)
        assertTrue(CommFlags.CRD_IN in CommFlags.ALL_GROUPS && CommFlags.CRD_IN in CommFlags.OPT_IN_GROUPS)
        val off = CommFlags.resolve(allOn, "s1")
        assertTrue(off.crd && !off.crdIn && !off.isOn(CommFlags.CRD_IN), "off by default")
        assertFalse(CommFlags.resolve(allOn, "s1", serverOn = bothOn).crdIn, "the stream levers do not bring it")
        val on = CommFlags.resolve(allOn, "s1", serverOn = setOf(CommFlags.CRD_IN))
        assertTrue(on.crdIn && on.isOn(CommFlags.CRD_IN) && !on.crdEv && !on.crdTx, on.toString())
        assertFalse(CommFlags.resolve(allOn, "s2", serverOn = setOf(CommFlags.CRD_IN)).crdIn, "never without crd")
        val forced = CommFlags.resolve(allOn, "s1", setOf(CommFlags.CRD_IN), setOf(CommFlags.CRD_IN))
        assertTrue(forced.crd && !forced.crdIn)
        assertEquals(listOf("CommFlags: crd-in forced off because server-side force-off"), forced.notes)
        assertFalse(CommFlags.resolve(allOn, "s1", setOf(CommFlags.CRD), setOf(CommFlags.CRD_IN)).crdIn, "crd forced off takes it along")
    }

    /** crd-cmd (batch B7): the same rules as crd-in; it needs no hooks. */
    @Test fun crdCmdIsOnOnlyWhereTheServerOptedInAndCrdIsOn() {
        assertEquals("crd-cmd", CommFlags.CRD_CMD)
        val it = setOf(CommFlags.CRD_CMD)
        assertTrue(CommFlags.CRD_CMD in CommFlags.ALL_GROUPS && CommFlags.CRD_CMD in CommFlags.OPT_IN_GROUPS)
        val off = CommFlags.resolve(allOn, "s1", serverOn = CommFlags.OPT_IN_GROUPS - CommFlags.CRD_CMD)
        assertTrue(off.crd && off.crdIn && !off.crdCmd && !off.isOn(CommFlags.CRD_CMD), "no other switch brings it")
        val on = CommFlags.resolve(allOn, "s1", setOf(CommFlags.HOOKS), it)
        assertTrue(on.crdCmd && on.isOn(CommFlags.CRD_CMD) && !on.hooks && !on.crdIn && !on.crdEv && !on.crdTx && !on.crdTerm, "$on")
        assertFalse(CommFlags.resolve(allOn, "s2", serverOn = it).crdCmd, "never without crd")
        val forced = CommFlags.resolve(allOn, "s1", it, it)
        assertTrue(forced.crd && !forced.crdCmd)
        assertEquals(listOf("CommFlags: crd-cmd forced off because server-side force-off"), forced.notes)
        assertFalse(CommFlags.resolve(allOn, "s1", setOf(CommFlags.CRD), it).crdCmd, "crd forced off takes it along")
    }

    /** crd-net: the same rules as crd-cmd; nothing else brings it, and it brings nothing else. */
    @Test fun crdNetIsOnOnlyWhereTheServerOptedInAndCrdIsOn() {
        assertEquals("crd-net", CommFlags.CRD_NET)
        val it = setOf(CommFlags.CRD_NET)
        assertTrue(CommFlags.CRD_NET in CommFlags.ALL_GROUPS && CommFlags.CRD_NET in CommFlags.OPT_IN_GROUPS)
        val off = CommFlags.resolve(allOn, "s1", serverOn = CommFlags.OPT_IN_GROUPS - CommFlags.CRD_NET)
        assertTrue(off.crd && off.crdIn && off.crdCmd && !off.crdNet && !off.isOn(CommFlags.CRD_NET), "no other switch brings it")
        val on = CommFlags.resolve(allOn, "s1", serverOn = it)
        assertTrue(on.crdNet && on.isOn(CommFlags.CRD_NET) && !on.crdIn && !on.crdEv && !on.crdTx && !on.crdTerm && !on.crdCmd, "$on")
        assertFalse(CommFlags.resolve(allOn, "s2", serverOn = it).crdNet, "never without crd")
        val forced = CommFlags.resolve(allOn, "s1", it, it)
        assertTrue(forced.crd && !forced.crdNet)
        assertEquals(listOf("CommFlags: crd-net forced off because server-side force-off"), forced.notes)
        assertFalse(CommFlags.resolve(allOn, "s1", setOf(CommFlags.CRD), it).crdNet, "crd forced off takes it along")
    }

    // ---- crd-term, crd-term-desktop (batch B7): the terminal over crd, only by the server's opt-in, never without hooks ----

    private fun term(on: Set<String>, off: Set<String> = emptySet(), desktop: Boolean = true, raw: CommFlags.Raw = allOn, server: String = "s1") =
        CommFlags.resolve(raw, server, off, on, desktop)

    @Test fun crdTermIsOnOnlyWhereTheServerOptedInAndCrdAndHooksAreOn() {
        assertEquals("crd-term", CommFlags.CRD_TERM)
        assertEquals("crd-term-desktop", CommFlags.CRD_TERM_DESKTOP)
        val both = setOf(CommFlags.CRD_TERM, CommFlags.CRD_TERM_DESKTOP)
        assertTrue(CommFlags.ALL_GROUPS.containsAll(both) && CommFlags.OPT_IN_GROUPS.containsAll(both))
        assertFalse(term(emptySet()).crdTerm, "off by default")
        assertFalse(term(bothOn + CommFlags.CRD_IN).crdTerm, "the other levers do not bring it")
        for (desktop in listOf(true, false)) {
            val e = term(setOf(CommFlags.CRD_TERM), desktop = desktop)
            assertTrue(e.crdTerm && e.isOn(CommFlags.CRD_TERM) && !e.crdIn && !e.crdEv && !e.crdTx, "$e")
        }
        assertFalse(term(setOf(CommFlags.CRD_TERM), server = "s2").crdTerm, "never without crd")
        val noHooks = term(setOf(CommFlags.CRD_TERM), off = setOf(CommFlags.HOOKS))
        assertTrue(noHooks.crd && !noHooks.crdTerm)
        assertTrue("CommFlags: crd-term forced off because hooks is off" in noHooks.notes, "${noHooks.notes}")
    }

    @Test fun theDesktopNameOfCrdTermIsForTheDesktopAppAlone() {
        assertTrue(term(setOf(CommFlags.CRD_TERM_DESKTOP)).crdTerm)
        assertFalse(term(setOf(CommFlags.CRD_TERM_DESKTOP), desktop = false).crdTerm)
    }

    @Test fun theForceOffOfCrdTermWins() {
        val both = setOf(CommFlags.CRD_TERM, CommFlags.CRD_TERM_DESKTOP)
        for (desktop in listOf(true, false)) for (on in listOf(setOf(CommFlags.CRD_TERM), setOf(CommFlags.CRD_TERM_DESKTOP), both)) {
            assertFalse(term(on, off = setOf(CommFlags.CRD_TERM), desktop = desktop).crdTerm, "$on $desktop")
        }
        assertFalse(term(both, off = setOf(CommFlags.CRD_TERM_DESKTOP)).crdTerm)
        assertTrue(term(both, off = setOf(CommFlags.CRD_TERM_DESKTOP), desktop = false).crdTerm, "the phone keeps it")
        assertEquals(listOf("CommFlags: crd-term forced off because server-side force-off"), term(both, off = setOf(CommFlags.CRD_TERM)).notes)
    }

    /** A refresh of the flags that worked said nothing, so nobody could tell when a client took crd-term over. */
    @Test
    fun aChangeOfAServersFlagsIsLoggedOnceWithOldAndNew() {
        fun flags() = logged.filter { "[srv-log] flags:" in it }.map { it.substringAfter("flags: ") }
        CommFlags.set(CommFlags.Raw(crdServers = setOf("srv-log")))
        assertEquals(emptyList(), flags(), "nothing changed yet")
        repeat(2) { CommFlags.applyServerOn("srv-log", setOf("crd-in", "crd-term")) }
        assertEquals(listOf("pool,exec,hooks,crd -> pool,exec,hooks,crd,crd-in,crd-term"), flags())
        repeat(2) { CommFlags.applyServerOn("srv-log", emptySet()) }
        assertEquals("pool,exec,hooks,crd,crd-in,crd-term -> pool,exec,hooks,crd", flags().last()); assertEquals(2, flags().size)
    }
}
