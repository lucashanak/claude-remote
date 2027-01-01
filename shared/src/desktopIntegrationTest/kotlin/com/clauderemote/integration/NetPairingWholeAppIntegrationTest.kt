package com.clauderemote.integration

import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.layer.CrpNet
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crp.pair.ComparedWith
import com.clauderemote.session.service.crp.pair.FileDeviceKeys
import com.clauderemote.session.service.crp.pair.KeyFail
import com.clauderemote.session.service.crp.pair.NetAnswer
import com.clauderemote.session.service.crp.pair.NetCommands
import com.clauderemote.session.service.crp.pair.NetDevice
import com.clauderemote.session.service.crp.pair.NetPaired
import com.clauderemote.session.service.crp.pair.NetResult
import com.clauderemote.session.service.crp.pair.NetSaved
import com.clauderemote.session.service.crp.pair.PairEnd
import com.clauderemote.session.service.crp.pair.PairQuestions
import com.clauderemote.session.service.crp.pair.PairingCheck
import com.clauderemote.session.service.crp.path.CrpPath
import com.clauderemote.session.service.crp.path.NetPathWhy
import kotlinx.coroutines.runBlocking
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.rules.Timeout
import org.junit.runner.Description
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * What the screen of direct connections calls, in the whole app against the real crd: the service and the commands the orchestrator made,
 * over the paths of its own running CRP layer. The screen itself refuses the loopback address this runs at.
 */
class NetPairingWholeAppIntegrationTest {
    companion object { @get:ClassRule @JvmStatic val classTimeout: Timeout = Timeout.seconds(300) }

    private var rig: InputCrdRig? = null

    @get:Rule val dumpOnFailure = object : TestWatcher() {
        override fun failed(e: Throwable?, description: Description?) { rig?.let { println(it.dump()) } }
        override fun finished(description: Description?) { rig?.close() }
    }

    private val ask = object : PairQuestions {
        override suspend fun compared(fingerprint: String): ComparedWith? = error("compared before")
        override suspend fun newKey(why: KeyFail) = error("asked")
        override suspend fun name(name: String): String? = error("asked")
        override suspend fun replacesOld(old: NetDevice): Boolean? = error("asked")
        override suspend fun pairAnyway(now: NetAnswer) = error("asked")
    }

    @Test fun aWholeLifeOfAPairingMovesTheRunningConnection() {
        val r = InputCrdRig(listOf("crd-ev", "crd-tx", "crd-in", CommFlags.CRD_NET)).also { rig = it }
        val s = r.serverId
        val tui = r.Tui("claude-server-first")
        val app = r.App(net = { st -> CrpNet(st.prefs, "desktop-b6000001", FileDeviceKeys(File(r.f.root, "phone/net-device.key").toPath())) { st.hostKeys.saved(it)?.fingerprint } })
        app.open(tui); app.awaitUp()
        val service = assertNotNull(app.orch.netPairing)
        val commands = assertNotNull(app.orch.netCommands)
        val at = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { "127.0.0.1:${it.localPort}" }
        fun way() = app.orch.connectionRegistry.crp!!.connection(s)?.takeIf { it.state.value is CrpState.Up }?.let { if (it.direct) CrpPath.DIRECT else CrpPath.SSH }
        fun awaitWay(want: CrpPath, why: NetPathWhy?) = waitUntil(40_000, "$want $why (${way()}, ${service.path(s).value})") { way() == want && (why == null || service.path(s).value.why == why) }
        fun state() = runBlocking { service.state(s) }
        fun done(kind: NetCommands.Kind): NetResult {
            waitUntil(30_000, "$kind (${commands.state(s).running})") { commands.state(s).let { it.running == null && it.done?.kind == kind } }
            return assertNotNull(commands.state(s).done!!.outcome).answer.result
        }
        fun pair() = assertIs<PairEnd.Paired>(runBlocking { service.pair(s, "Phone", ask) }).record
        /** As if a day had passed: this test changes the path more often than its limits per minute and day allow. */
        fun dayLater() = CrpProcessState.path(s, true).let { p ->
            synchronized(p) { for (name in listOf("attempts", "moves")) p.javaClass.getDeclaredField(name).run { isAccessible = true; (get(p) as MutableCollection<*>).clear() } }
        }

        // compare, open, pair
        assertEquals(NetPaired.NO, state().paired)
        commands.refresh(s)
        waitUntil(10_000, "the question of the comparison") { commands.state(s).compare }
        service.compared(s, state().ssh!!, ComparedWith.CONSOLE)
        commands.refresh(s)
        waitUntil(20_000, "the list") { commands.state(s).list != null }
        fun on() {
            assertTrue(commands.on(s, at, commands.state(s).list!!.list))
            assertEquals(NetResult.ON, done(NetCommands.Kind.ON))
        }
        on()
        assertEquals(CrpPath.SSH, way())
        val first = pair()
        awaitWay(CrpPath.DIRECT, NetPathWhy.DIRECT)

        // another look at the list: still the same connection; then this device is removed
        commands.refresh(s)
        waitUntil(20_000, "its line") { commands.state(s).list?.check == PairingCheck.HOLDS }
        assertEquals(CrpPath.DIRECT, way())
        val line = commands.state(s).list!!.list.devices.single()
        assertEquals(state().ownPin, line.pin)
        assertTrue(commands.revoke(s, line))
        assertEquals(NetResult.REVOKED, done(NetCommands.Kind.REVOKE))
        assertEquals(PairingCheck.NOT_LISTED, state().check)
        awaitWay(CrpPath.SSH, null)

        // again, then the switch of this device, there and back
        dayLater(); pair()
        awaitWay(CrpPath.DIRECT, NetPathWhy.DIRECT)
        assertEquals(NetSaved.DONE, runBlocking { service.setOn(s, false) })
        awaitWay(CrpPath.SSH, NetPathWhy.NOT_PAIRED)
        assertEquals(false, state().record!!.on)
        assertEquals(NetSaved.DONE, runBlocking { service.setOn(s, true) })

        // the server's switch, and a reset: another key of the server, this pairing is void
        assertTrue(commands.off(s))
        assertEquals(NetResult.OFF, done(NetCommands.Kind.OFF))
        assertEquals("closed crd-net.off", commands.state(s).list!!.list.entry)
        awaitWay(CrpPath.SSH, null)
        assertTrue(commands.reset(s))
        assertEquals(NetResult.RESET, done(NetCommands.Kind.RESET))
        assertEquals(PairingCheck.OTHER_KEY, state().check)
        on()
        dayLater()
        val last = pair()
        assertFalse(last.pin == first.pin)
        awaitWay(CrpPath.DIRECT, NetPathWhy.DIRECT)
        assertTrue(runBlocking { service.forget(s) })
        awaitWay(CrpPath.SSH, NetPathWhy.NOT_PAIRED)

        // SSH was there all the time, and the log names nothing
        app.awaitReady()
        app.orch.sendMessage(tui.name, "hello"); tui.awaitSent(1)
        for (secret in listOf(at, first.pin, last.pin, first.ownPin)) assertFalse(r.logs.any { secret in it }, "in the log")
    }
}
