package com.clauderemote.session.service.crp.pair

import com.clauderemote.session.service.crp.path.NetPathControl
import com.clauderemote.session.service.crp.path.NetPathState
import com.clauderemote.session.service.crp.path.NetPathWhy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NetCommandsTest {
    private val net = FakeNet()
    private val store = MemoryStore()
    private var unreadable = false
    private var key = "SHA256:one"
    private val quiet = object : NetPathControl {
        override fun state(serverId: String) = MutableStateFlow(NetPathState(null, NetPathWhy.NONE, 0))
        override suspend fun recheck(serverId: String, denied: Boolean) {}
        override suspend fun reconnect(serverId: String) {}
        override suspend fun userDecided(serverId: String) {}
    }
    private val old = NetDevice("0f".repeat(32), "d-old", 5, "Old phone")
    private lateinit var service: NetPairingService

    private fun TestScope.commands(vararg compared: String): NetCommands {
        val ssh = { _: String -> if (unreadable) error("no store") else key }
        service = NetPairingService(MemoryKeys(), PairingStore(store, "install-1", ssh), ssh, net, quiet, io = UnconfinedTestDispatcher(testScheduler), log = {})
        compared.forEach { service.compared(it, "SHA256:one", ComparedWith.CONSOLE) }
        return NetCommands(service, backgroundScope)
    }

    private fun TestScope.settle() = testScheduler.runCurrent()
    /** With everything that waits before it is sent again. */
    private fun TestScope.later() = testScheduler.advanceTimeBy(600_000)

    @Test fun afterEveryCommandTheListIsReadAgain() = runTest {
        val c = commands("s")
        net.devices += old
        c.refresh("s"); settle()
        assertEquals(listOf(old), c.state("s").list!!.list.devices)
        c.revoke("s", old); settle()
        assertEquals(listOf("list", "revoke d-old ${old.pin}", "list"), net.sent.toList())
        c.state("s").let {
            assertEquals(emptyList(), it.list!!.list.devices)
            assertEquals(NetCommands.Kind.REVOKE to NetResult.REVOKED, it.done!!.kind to it.done!!.outcome!!.answer.result)
            assertNull(it.running); assertEquals(0, it.reading)
        }
        c.off("s"); settle()
        assertEquals("closed crd-net.off", c.state("s").list!!.list.entry)
        c.reset("s"); settle()
        assertEquals("list", net.sent.last())
        assertEquals(NetResult.RESET, c.state("s").done!!.outcome!!.answer.result)
    }

    @Test fun oneCommandAtATimeForAServerAndNoneWaitsForAnother() = runTest {
        val c = commands("s", "t")
        val gate = CompletableDeferred<Unit>()
        net.before = { if (net.sent.last() == "off") { net.before = {}; gate.await() } }
        assertTrue(c.off("s")); settle()
        assertEquals(NetCommands.Kind.OFF, c.state("s").running)
        assertFalse(c.reset("s"))
        assertTrue(c.off("t")); settle()
        assertEquals(NetResult.OFF, c.state("t").done!!.outcome!!.answer.result)
        assertNull(c.state("s").done, "the answer of one server never shows under another")
        gate.complete(Unit); settle()
        assertEquals(listOf("off", "off", "list", "list"), net.sent.toList(), "and the refused one is not kept for later")
        assertTrue(c.reset("s"))
    }

    @Test fun withoutTheComparisonNothingGoesAndTheScreenIsTold() = runTest {
        val c = commands()
        assertFalse(c.state("s").compare, "not asked yet")
        c.refresh("s"); settle()
        assertTrue(c.state("s").compare)
        c.off("s"); settle()
        assertNull(assertNotNull(c.state("s").done).outcome)
        assertEquals(emptyList(), net.sent.toList())
        service.compared("s", "SHA256:one", ComparedWith.DEVICE)
        c.refresh("s"); settle()
        assertFalse(c.state("s").compare)
    }

    /** The first list hangs; it was asked for before the second and comes after it. */
    @Test fun anOlderListNeverReplacesANewerOne() = runTest {
        val c = commands("s")
        net.devices += old
        val gate = CompletableDeferred<Unit>()
        net.after = { net.after = {}; gate.await() }
        c.refresh("s"); settle()
        net.devices.clear()
        c.refresh("s"); settle()
        assertEquals(1, c.state("s").reading)
        assertEquals(emptyList(), c.state("s").list!!.list.devices)
        gate.complete(Unit); settle()
        assertEquals(0, c.state("s").reading)
        assertEquals(emptyList(), c.state("s").list!!.list.devices)
    }

    private fun NetCommands.result(id: String = "s") = state(id).done?.outcome?.answer?.result

    /** Seen: gone with the next list. Not seen yet: it waits, but never beside a list that says the opposite. */
    @Test fun aResultGoesWithTheFirstNewerListOnceItWasSeen() = runTest {
        val c = commands("s")
        net.devices += old
        c.off("s"); settle()
        assertEquals(NetResult.OFF, c.result(), "its own list does not take it away")
        c.refresh("s"); settle()
        assertEquals(NetResult.OFF, c.result(), "nobody has seen it")
        c.seen("s"); c.refresh("s"); settle()
        assertNull(c.result())

        c.off("s"); settle(); c.left("s")
        assertEquals(NetResult.OFF, c.result(), "nobody has seen it")
        net.switch = "-" // another device opens the entry
        c.refresh("s"); settle()
        assertNull(c.result(), "the entry is open")
        c.off("s"); settle(); c.seen("s"); c.left("s")
        assertNull(c.result())
        c.off("s"); settle(); c.outdated("s")
        assertNull(c.result())
    }

    @Test fun noResultStandsBesideAListThatSaysTheOpposite() = runTest {
        val c = commands("s")
        suspend fun gone(what: String, command: () -> Unit, meanwhile: () -> Unit) {
            command(); settle()
            c.refresh("s"); settle()
            assertNotNull(c.result(), "$what stands")
            meanwhile(); c.refresh("s"); settle()
            assertNull(c.result(), what)
        }
        fun on() { c.refresh("s"); settle(); c.on("s", "10.0.0.5:8443", c.state("s").list!!.list) }
        gone("on, nobody paired", ::on) { net.devices += old }
        gone("on, for one device", ::on) { net.devices += old.copy(pin = "1e".repeat(32), dev = "d-two") }
        gone("on", ::on) { net.switch = "0123456789abcdef" }
        // the list that goes with the answer was lost
        gone("on, without its list", {
            c.refresh("s"); settle()
            net.answer = { _, cmd -> if (cmd == "list") "garbage" else null }
            c.on("s", "10.0.0.5:8443", c.state("s").list!!.list); later()
            assertFalse(c.state("s").done!!.outcome!!.now!!.devicesKnown)
            net.answer = { _, _ -> null }
        }) { net.switch = "0123456789abcdef" }
        gone("revoked", { c.revoke("s", old) }) { net.devices += old }
        gone("reset", { c.reset("s") }) { net.devices += old }
    }

    @Test fun anUnknownResultOutlivesAListThatCannotBeRead() = runTest {
        val c = commands("s")
        c.refresh("s"); later()
        val list = c.state("s").list
        assertTrue(c.state("s").fresh)
        net.answer = { _, _ -> "garbage" }
        c.off("s"); later(); c.seen("s"); c.refresh("s"); later()
        assertEquals(NetResult.UNKNOWN, c.result())
        assertEquals(list, c.state("s").list, "the last known one is kept")
        assertEquals(NetResult.UNKNOWN, c.state("s").failed!!.result); assertFalse(c.state("s").fresh)
        net.answer = { _, _ -> null }
        c.refresh("s"); later()
        assertNull(c.result()); assertTrue(c.state("s").fresh)
    }

    @Test fun whatIsThrownIsAnUnknownResult() = runTest {
        val c = commands("s")
        unreadable = true
        assertTrue(c.revoke("s", old)); settle()
        assertEquals(NetResult.UNKNOWN, c.result())
        assertNull(c.state("s").running); assertEquals(0, c.state("s").reading)
        unreadable = false; service.compared("s", "SHA256:one", ComparedWith.CONSOLE)
        assertTrue(c.off("s")); settle()
        assertEquals(NetResult.OFF, c.result())
    }

    /** [openFirst] = the opening reaches the server before the close, but its answer comes after it. */
    @Test fun aCloseOvertakesAnOpeningAndItsResultStays() {
        for (openFirst in listOf(true, false)) runTest {
            net.switch = "aaaaaaaaaaaaaaaa"; net.sent.clear()
            val c = commands("s")
            c.refresh("s"); settle()
            val gate = CompletableDeferred<Unit>()
            val hold: suspend (Int) -> Unit = { if (net.sent.last().startsWith("on ")) { net.before = {}; net.after = {}; gate.await() } }
            if (openFirst) net.after = hold else net.before = hold
            assertTrue(c.on("s", "10.0.0.5:8443", c.state("s").list!!.list)); settle()
            assertTrue(c.off("s")); settle()
            assertFalse(openFirst && net.switch == "-")
            assertEquals(NetResult.OFF, c.result())
            gate.complete(Unit); settle()
            assertEquals(NetResult.OFF, c.result(), "$openFirst")
            assertNull(c.state("s").running)
            assertEquals("closed crd-net.off", c.state("s").list!!.list.entry, "$openFirst")
        }
    }

    @Test fun onlyACloseOvertakesAndOnlyAnOpening() = runTest {
        val c = commands("s")
        net.devices += old
        c.refresh("s"); settle()
        val opening = CompletableDeferred<Unit>(); val closing = CompletableDeferred<Unit>(); val resetting = CompletableDeferred<Unit>()
        net.before = { when (net.sent.last().substringBefore(' ')) { "on" -> opening.await(); "off" -> closing.await(); "reset" -> resetting.await() } }
        c.on("s", "10.0.0.5:8443", c.state("s").list!!.list); settle()
        assertFalse(c.reset("s")); assertFalse(c.revoke("s", old)); assertFalse(c.on("s", "10.0.0.5:8443", c.state("s").list!!.list))
        assertTrue(c.off("s")); settle()
        opening.complete(Unit); settle()
        assertEquals(NetCommands.Kind.OFF, c.state("s").running, "the close is still under way")
        assertNull(c.state("s").done)
        closing.complete(Unit); settle()
        assertNull(c.state("s").running)
        c.reset("s"); settle()
        assertFalse(c.off("s"))
        resetting.complete(Unit); settle()
        assertEquals(NetResult.RESET, c.result())
    }

    /** Another device has reset the server and set it up again: not open, but not switched off either, the next pairing opens it. */
    @Test fun switchedOffIsSaidOnlyBesideASwitchThatIsOff() = runTest {
        val c = commands("s")
        c.off("s"); settle()
        c.refresh("s"); settle()
        assertEquals(NetResult.OFF, c.result())
        net.switch = "-"
        c.refresh("s"); settle()
        assertEquals("closed no-devices", c.state("s").list!!.list.entry)
        assertNull(c.result())
    }

    /** Refused, or nobody knows, or it threw, or it was not sent because the SSH key is another one: the opening may still open the port. */
    @Test fun aCloseThatFailedGivesWayToTheOpeningAgain() {
        for (how in listOf("refused", "unknown", "threw", "not sent")) runTest {
            net.switch = "aaaaaaaaaaaaaaaa"; net.sent.clear(); net.devices.clear(); net.devices += old; net.before = {}; net.answer = { _, _ -> null }; unreadable = false
            val c = commands("s")
            c.refresh("s"); settle()
            val gate = CompletableDeferred<Unit>()
            net.before = { if (net.sent.last().startsWith("on ")) gate.await() }
            val seen = c.state("s").list!!.list
            assertTrue(c.on("s", "10.0.0.5:8443", seen)); settle()
            repeat(2) { round ->
                net.answer = { _, cmd -> if (cmd != "off") null else if (how == "refused") net.end("refused io") else "garbage" }
                unreadable = how == "threw"; if (how == "not sent") key = "SHA256:two"
                assertTrue(c.off("s"), "$how $round"); later()
                unreadable = false; key = "SHA256:one"; c.refresh("s"); later()
                c.state("s").let {
                    assertEquals(NetCommands.Kind.ON, it.running, "$how: it is still on its way")
                    assertEquals(NetCommands.Kind.OFF, it.done!!.kind); assertEquals(how == "not sent", it.done.outcome == null, how); assertFalse(it.done.outcome?.answer?.action == NetAction.DONE)
                }
                assertFalse(c.on("s", "10.0.0.5:8443", seen), "no second one beside it"); assertFalse(c.reset("s"))
            }
            net.answer = { _, _ -> null }
            gate.complete(Unit); later()
            c.state("s").let { assertNull(it.running); assertEquals(NetCommands.Kind.ON to NetResult.ON, it.done!!.kind to it.done.outcome!!.answer.result, how); assertEquals("ready", it.list!!.list.entry) }
        }
    }

    /** What was over before the close failed does not come back. */
    @Test fun aCloseThatFailedAfterTheOpeningHadEndedStandsAlone() = runTest {
        val c = commands("s")
        net.devices += old
        c.refresh("s"); settle()
        val opening = CompletableDeferred<Unit>(); val closing = CompletableDeferred<Unit>()
        net.before = { when (net.sent.last().substringBefore(' ')) { "on" -> opening.await(); "off" -> closing.await() } }
        net.answer = { _, cmd -> if (cmd == "off") net.end("refused io") else null }
        c.on("s", "10.0.0.5:8443", c.state("s").list!!.list); settle()
        c.off("s"); settle()
        opening.complete(Unit); later()
        closing.complete(Unit); later()
        assertNull(c.state("s").running); assertEquals(NetCommands.Kind.OFF, c.state("s").done!!.kind)
    }
}
