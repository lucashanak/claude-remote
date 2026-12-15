package com.clauderemote.session.service.crp.ev

import com.clauderemote.session.service.EvPath
import com.clauderemote.session.service.EventSink
import com.clauderemote.session.service.crp.FakeAttemptStore
import com.clauderemote.session.service.crp.FakeCrd
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpConnection
import com.clauderemote.session.service.crp.conn.CrpKeyStrikes
import com.clauderemote.session.service.crp.conn.CrpRetryPolicy
import com.clauderemote.session.service.crp.conn.CrpStreamDeps
import com.clauderemote.session.service.crp.ev.EvRig.Companion.EP
import com.clauderemote.session.service.crp.evLine
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crp.layer.CrpStreamHost
import com.clauderemote.session.service.crp.layer.EvRoute
import com.clauderemote.session.service.crp.layer.EvRouteSide
import com.clauderemote.session.service.crp.snap
import com.clauderemote.session.service.crp.tx.CrpTxWatches
import com.clauderemote.session.service.crp.welcomeWith
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * EV-3 (dodatek B2bc-4 §1.2, KBT-4 of dodatek 1 §3.2): K4's key tests KH-16 and KH-2 replayed over the REAL BP — [EvRoute] with
 * BP's [newCrpEvSource] registered in a real [CrpConnection] over [FakeCrd]; the daemon's frames come over the wire, the route's
 * consumer is the source's. KH-16: nothing of CRP is live before `Live`, and `Live` comes only after the consumer returned from
 * the last backlog line. KH-2: one owner of the live state per server at every moment — CRP from `Live`, Stage A at once after the
 * attempt ended. D18 class (c); mutants "Live before the consumer returned" (BP) and "CRP owns the state at Backlog" (BA).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EvRouteOverRealSourceTest {
    private val serverId = "srv-ev3"

    @BeforeTest fun fresh() { CrpProcessState.resetForTest() }
    @AfterTest fun clean() { CrpProcessState.resetForTest() }

    /** One ordered record of what the sink and the service saw, so the order between a line and the owner switch is checked. */
    private class Order { val all = CopyOnWriteArrayList<String>() }

    private class RecSink(val order: Order) : EventSink {
        @Volatile var inLine: ((String) -> Unit)? = null
        override fun onLive(serverId: String, path: EvPath, attempt: Long, up: Boolean, hooksOn: Boolean) { order.all += "live $path $attempt $up" }
        override fun onClock(serverId: String, path: EvPath, attempt: Long, skewMs: Long, errMs: Long) { order.all += "clock $path $attempt" }
        override fun onLine(serverId: String, path: EvPath, attempt: Long, src: String?, bytes: ByteArray) {
            val t = String(bytes)
            inLine?.invoke(t)
            order.all += "line $path $attempt $t"
        }
    }

    /** The service as EvRoute sees it; KH-2's invariant (Stage A is stopped only after the state became CRP's) is checked at each call. */
    private class Side(val sink: RecSink, val order: Order) : EvRouteSide {
        val sessions: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        @Volatile var stageA = false
        @Volatile var lastOwner: EvPath? = null
        val violations = CopyOnWriteArrayList<String>()
        override fun sink(): EventSink = sink
        override fun hasSessions() = sessions.isNotEmpty()
        override fun setOwner(to: EvPath?) {
            lastOwner = to; order.all += "owner $to"
            if (to != EvPath.CRP && hasSessions()) stageA = true
        }
        override fun stopStageA() {
            // KH-2: Stage A's reader ends only once the state is CRP's, so its end changes nothing of the live state
            if (lastOwner != EvPath.CRP) violations += "Stage A stopped while it owned the state (owner $lastOwner)"
            stageA = false; order.all += "stopStageA"
        }
        override fun hooksOn() = true
        override fun repairBootstrap() { order.all += "repair" }
        override fun hookInactive(sessionId: String) {}
        override fun replayHold(on: Boolean) { order.all += "hold $on" }
        override fun unknownSrcDropped() = 0L
    }

    private class Host(val src: CrpEvSource, val conn: CrpConnection) : CrpStreamHost {
        override val attachedFlow = MutableStateFlow(true)
        override val released = false
        val lever = MutableStateFlow(true)
        private var started = false
        override fun ensure(serverId: String): Boolean { if (!started) { started = true; conn.start() }; return true }
        override fun streamEnabled(serverId: String, st: String): StateFlow<Boolean> = lever
        override fun streamsOff(serverId: String) = false
        override fun events(serverId: String): CrpEvents = src
        override fun txWatches(serverId: String): CrpTxWatches? = null
    }

    private class Rig(val fake: FakeCrd, val src: CrpEvSource, val route: EvRoute, val side: Side, val sink: RecSink, val order: Order, val logs: List<String>)

    private fun TestScope.rig(): Rig {
        val io = StandardTestDispatcher(testScheduler)
        val logs = CopyOnWriteArrayList<String>()
        val deps = CrpStreamDeps(
            serverId, backgroundScope, io, { testScheduler.currentTime }, { 1_793_990_000_500 }, { logs += it },
            object : CrpKeyStrikes {
                override fun strike(serverId: String, st: String, key: String, nowMs: Long) = false
                override fun isOff(serverId: String, st: String, key: String) = false
            },
        )
        val src = newCrpEvSource(deps)!!
        val fake = FakeCrd()
        val conn = CrpConnection(
            serverId = serverId, transport = fake, store = FakeAttemptStore(), dev = "android-706cbd7b", app = "1.0.600",
            scope = backgroundScope, io = io, clock = { testScheduler.currentTime }, random = Random(7), log = { logs += it },
            policy = CrpRetryPolicy(Random(7)), streams = listOf(src), wallClock = { 1_793_990_000_500 },
        )
        val order = Order(); val sink = RecSink(order); val side = Side(sink, order)
        val host = Host(src, conn)
        val route = EvRoute(serverId, side, { host }, backgroundScope, io, { testScheduler.currentTime }, { logs += it })
        return Rig(fake, src, route, side, sink, order, logs)
    }

    private fun Rig.register(id: String = "sess-1") {
        side.sessions += id
        if (side.lastOwner != EvPath.CRP) side.stageA = true
        route.registered(id)
    }

    /** Up to the SNAP: the route opened the source, the connection is up and our SUB is on the wire. */
    private suspend fun TestScope.upToSub(r: Rig): FakeCrd.Conn {
        r.register(); runCurrent()
        val c = r.fake.next()
        c.expect(CrpType.HELLO)
        c.welcomeWith(listOf("rpc.exec", "ev"), streams = buildJsonObject { put("ev", EvRig.streamInfo(EP, 5)) })
        runCurrent()
        c.expect(CrpType.SUB)
        return c
    }

    @Test fun kh16NothingOfCrpIsLiveBeforeLiveAndLiveFollowsTheLastBacklogLine() = runTest {
        val r = rig()
        val c = upToSub(r)
        val atLast = ArrayList<String>()
        r.sink.inLine = { t -> if (t == "line-5") atLast += "phase=${r.src.phase.value::class.simpleName} owner=${r.side.lastOwner} stageA=${r.side.stageA}" }
        c.snap(EP, 5, from = 1, reason = "new")
        for (q in 1L..4L) c.evLine(EP, q, "line-$q")
        runCurrent()
        assertEquals(EvRoute.Mode.HANDING_OVER, r.route.mode, "a backlog is no hand-over yet")
        assertNotEquals(EvPath.CRP, r.side.lastOwner, "CRP owns the state at Backlog")
        assertTrue(r.side.stageA, "Stage A stopped before Live")
        assertFalse("stopStageA" in r.order.all)
        assertTrue("line CRP 1 line-4" in r.order.all, "the backlog reached the sink over CRP: ${r.order.all}")
        c.evLine(EP, 5, "line-5")
        runCurrent()
        assertEquals(1, atLast.size, "$atLast")
        assertTrue(atLast[0].startsWith("phase=Backlog ") && "owner=CRP" !in atLast[0] && atLast[0].endsWith("stageA=true"), "Live before the consumer returned from the last backlog line: $atLast")
        val all = r.order.all.toList()
        assertTrue(all.indexOf("line CRP 1 line-5") < all.indexOf("owner CRP"), all.toString())
        val owners = all.filter { it.startsWith("owner") || it == "stopStageA" }
        assertEquals(listOf("owner CRP", "stopStageA"), owners.takeLast(2), "$owners")
        assertEquals(1, owners.count { it == "owner CRP" })
        assertEquals(EvRoute.Mode.CRP, r.route.mode)
        assertEquals(EvPhase.Live(1), r.src.phase.value)
        assertTrue(r.side.violations.isEmpty(), "${r.side.violations}")
    }

    @Test fun kh2OneOwnerAtEveryMomentAndStageAAtOnceAfterTheAttemptEnded() = runTest {
        val r = rig()
        val c = upToSub(r)
        c.snap(EP, 5, from = 1, reason = "new")
        for (q in 1L..5L) c.evLine(EP, q, "line-$q")
        runCurrent()
        assertEquals(EvPath.CRP, r.side.lastOwner)
        assertFalse(r.side.stageA)
        c.evLine(EP, 6, "line-6"); runCurrent()
        assertTrue("line CRP 1 line-6" in r.order.all, "a live line went over CRP")
        r.order.all.clear()
        c.eof(); runCurrent()
        assertEquals(EvPath.STAGE_A, r.side.lastOwner, "the state back to Stage A at once (R1)")
        assertTrue(r.side.stageA)
        assertTrue("live CRP 1 false" in r.order.all, "CRP's road ended in the sink: ${r.order.all}")
        assertTrue("repair" in r.order.all, "the loss of the owning road repairs the bootstrap once")
        assertNotEquals(EvRoute.Mode.CRP, r.route.mode)
        // the next attempt of the same connection: a replay, CRP owns again only at its Live
        val c2 = r.fake.next(); c2.expect(CrpType.HELLO)
        c2.welcomeWith(
            listOf("rpc.exec", "ev"), streams = buildJsonObject { put("ev", EvRig.streamInfo(EP, 7)) },
            resumed = buildJsonObject { put("ev", "replay") },
        )
        runCurrent()
        assertTrue(r.side.stageA, "Stage A still runs during the replay")
        c2.evLine(EP, 7, "line-7"); runCurrent()
        assertEquals(EvPath.CRP, r.side.lastOwner)
        assertFalse(r.side.stageA)
        assertTrue(r.side.violations.isEmpty(), "${r.side.violations}")
    }
}
