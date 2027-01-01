package com.clauderemote.ui

import com.clauderemote.session.service.crp.pair.NetReason
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import com.clauderemote.session.service.crp.pair.NetAnswer
import com.clauderemote.session.AppBackground
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.crp.pair.DeviceKeyState
import com.clauderemote.session.service.crp.pair.KeyFail
import com.clauderemote.session.service.crp.pair.NetCommands
import com.clauderemote.session.service.crp.pair.NetPaired
import com.clauderemote.session.service.crp.pair.NetResult
import com.clauderemote.session.service.crp.pair.PairTexts
import com.clauderemote.session.service.crp.path.NetPathWhy
import com.clauderemote.ui.NetScreenRig.Companion.OLD
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The screen over the real service: what the user sees, what he can press, and what goes to the server for it. */
class NetDevicesScreenTest {
    private val rigs = ArrayList<NetScreenRig>()
    private var shown by mutableStateOf<NetScreenRig?>(null)

    @BeforeTest fun setUp() = CommFlags.resetForTest()
    @AfterTest fun tearDown() { rigs.forEach { it.close() }; CommFlags.resetForTest() }

    private fun rig(host: String = "10.0.0.5", name: String = "atlas") = NetScreenRig(host, name).also { rigs += it; it.flags() }

    /** [shown] = the server on the screen, null = the screen was left. */
    private fun on(r: NetScreenRig, act: suspend SceneRig.() -> Unit) {
        shown = r
        SceneRig.run(600, 2600, content = {
            shown?.let { s -> key(s.id) { NetDevicesScreen(s.server, s.service, s.commands, {}, { "ssh-ed25519" }, { "Test phone" }) } }
        }, act)
    }

    private suspend fun SceneRig.until(what: String, cond: suspend () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!cond()) { check(System.nanoTime() < end) { "never: $what" }; frames(1) }
        frames(3)
    }

    private fun SceneRig.buttons(label: String) = nodes().filter { n -> SemanticsActions.OnClick in n.config && n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
    private fun SceneRig.offers(label: String) = buttons(label).isNotEmpty()
    private fun SceneRig.usable(label: String) = buttons(label).last().config.getOrNull(SemanticsProperties.Disabled) == null

    /** Presses the last control that says exactly [label]: that of a dialog lies over that of the screen. */
    private suspend fun SceneRig.press(label: String) {
        until("'$label' can be pressed") { offers(label) && usable(label) }
        buttons(label).last().config[SemanticsActions.OnClick].action!!.invoke()
        frames()
    }

    private fun SceneRig.switch(): Boolean? =
        nodes().firstNotNullOfOrNull { n -> n.config.getOrNull(SemanticsProperties.ToggleableState).takeIf { n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == SWITCH } } }?.let { it == ToggleableState.On }

    private fun NetScreenRig.commandsSent() = net.sent.toList().filter { it != "list" }

    @Test fun theFirstDeviceFromTheComparisonToThePairing() {
        val r = rig()
        r.net.isSetUp = false
        on(r) {
            awaitShown("ssh-ed25519 ${NetScreenRig.SSH}")
            for (answer in listOf(PairTexts.COMPARED_CONSOLE, PairTexts.COMPARED_DEVICE, PairTexts.COMPARED_NO)) assertTrue(usable(answer))
            assertFalse(usable("Pair this device"))
            press(PairTexts.COMPARED_NO)
            awaitShown(PairTexts.COMPARE_NOT)
            assertTrue(r.net.sent.isEmpty(), "“No” sends nothing")
            assertFalse(offers("Open the entry"))
            press(PairTexts.COMPARED_CONSOLE)
            until("the closed entry") { shows("Closed.") }
            assertEquals(listOf("list"), r.net.sent.toList())
            assertTrue(shows("10.0.0.5:8443"), "the address of the saved server is offered")
            assertTrue(shows("No devices."))

            press("Open the entry")
            awaitShown("Open port 8443 on 10.0.0.5?")
            press("Cancel")
            assertEquals(emptyList(), r.commandsSent(), "a port opens only after the question")
            press("Open the entry"); press("Open")
            awaitShown("Set up, waiting for the first device.")
            awaitShown("Whether it can be reached shows once")
            assertFalse(offers("Open the entry"), "it is switched on at this address")
            assertEquals(listOf("on 10.0.0.5:8443 '-'"), r.commandsSent())
            assertFalse(shows("Connected directly"))

            assertTrue(shows("Test phone"))
            press("Pair this device")
            awaitShown("the server lists this device")
            assertEquals(true, switch())
            awaitShown("This device · added")
            assertEquals("Test phone", r.net.devices.single().name)
            for (secret in listOf("10.0.0.5", "SHA256", r.net.pin, r.net.devices.single().pin, "Test phone", "atlas")) assertTrue(r.logged.none { secret in it }, "$secret in ${r.logged}")
        }
    }

    @Test fun withoutTheFlagNothingIsOpenedButEverythingCanBeEnded() {
        val r = rig(); r.flags(net = false)
        r.net.devices += OLD
        runBlocking { r.paired() }
        on(r) {
            awaitShown("client-flags.json")
            awaitShown("Open at 10.0.0.5:8443.")
            assertTrue(shows(PairTexts.OPEN_UNUSED))
            for (ends in listOf("Close the entry", "Remove", "Reset direct connections", "Forget on this device", SWITCH)) assertTrue(usable(ends), ends)
            type("10.0.0.9:8443")
            assertFalse(usable("Open the entry"))
            r.flags(net = false, crd = false); frames()
            assertTrue(shows("“Use crd” is off"))
            r.flags(); frames()
            press("Open the entry"); awaitShown("Open port 8443 on 10.0.0.9?")
            assertTrue(shows(PairTexts.OPEN_MOVES))
            r.flags(net = false); frames()
            assertFalse(usable("Open"), "the flag went off under the question")
            press("Cancel")
            press("Close the entry") // no question
            awaitShown("Closed: direct connections are switched off on the server.")
            assertEquals(listOf("off"), r.commandsSent())
        }
    }

    @Test fun anAddressThatLeadsNowhereOrTooFarIsNotOpenedLikeThat() {
        val r = rig(host = "127.0.0.1"); r.net.isSetUp = false; r.compared()
        on(r) {
            awaitShown("Closed.")
            assertFalse(shows("127.0.0.1:8443"), "not offered")
            type("127.0.0.1:8443")
            assertTrue(shows(PairTexts.ADDR_LOOPBACK)); assertFalse(usable("Open the entry"))
            type("192.0.2.20:8443")
            assertTrue(shows("Enter an address of your home network")); assertFalse(usable("Open the entry"))
            type("100.64.0.7:8443")
            press("Open the entry"); awaitShown("usually belong to Tailscale")
            assertFalse(usable("Open"))
            press("Cancel"); press("Open the entry")
            press(PairTexts.OPEN_TAILSCALE_YES); press("Open")
            awaitShown("Set up, waiting for the first device.")
            assertEquals(listOf("on 100.64.0.7:8443 '-'"), r.commandsSent())
        }
    }

    /** Somebody switches the entry off while the question is open, and the newer list is already behind it. */
    @Test fun whatIsOpenedIsWhatTheUserSawWhenAsked() {
        val r = rig(); r.net.isSetUp = false; r.compared()
        on(r) {
            awaitShown("Closed.")
            press("Open the entry"); awaitShown("Open port 8443")
            r.net.switch = "00000000000000aa"
            r.commands.refresh(r.id)
            until("the newer list") { r.commands.state(r.id).list?.list?.switch == "00000000000000aa" }
            press("Open")
            awaitShown("The state on the server has changed meanwhile")
            assertEquals(listOf("on 10.0.0.5:8443 '-'"), r.commandsSent())
            assertEquals("00000000000000aa", r.net.switch)
        }
    }

    @Test fun aLostAnswerIsNotSaidToBeDoneAndNothingIsRepeated() {
        val r = rig(); r.net.devices += OLD; r.compared()
        r.net.answer = { _, cmd -> if (cmd == "list") null else { "" } }
        on(r) {
            awaitShown("Open at")
            press("Close the entry")
            awaitShown("It is not known whether this took effect")
            until("the command ended") { r.commands.state(r.id).running == null }
            val sent = r.commandsSent().size
            frames(20)
            assertEquals(sent, r.commandsSent().size)
            assertFalse(shows("Direct connections are switched off."))
            assertTrue(shows("Open at"), "what the list says, no more")
        }
    }

    @Test fun aListThatCannotBeReadIsNotAnEmptyOne() {
        val r = rig(); r.compared()
        r.listed { it.replace("CRD_NET_ENTRY ready", "CRD_NET_ENTRY closed devices").replace("devices=ok", "devices=bad") }
        on(r) {
            awaitShown(PairTexts.LIST_UNREAD)
            assertFalse(shows("No devices"))
            assertTrue(shows("Closed: the server's list of devices cannot be used."))
            assertFalse(offers("Open the entry"), "opening again would not help")
            r.net.answer = { _, _ -> "garbage" }
            press2Refresh()
            awaitShown("Last known: Closed: the server's list of devices cannot be used.")
            assertTrue(shows("The server gave no usable answer.")); assertFalse(shows("took effect"))
            assertTrue(shows(PairTexts.LIST_UNREAD)); assertFalse(shows("No devices"))
            assertTrue(usable("Close the entry")); assertFalse(offers("Open the entry"))
        }
    }

    private suspend fun SceneRig.press2Refresh() { until("idle") { find("Refresh").isNotEmpty() }; click("Refresh") }

    /** What another phone did to this one shows with the list; until it is here, the screen does not say that all is well. */
    @Test fun aPairingTheServerNoLongerAcceptsIsNotShownAsOn() {
        for (change in listOf("not listed", "another key")) {
            val r = rig()
            runBlocking { r.paired() }
            val gate = CompletableDeferred<Unit>()
            if (change == "not listed") r.net.devices.clear() else r.net.pin = "d6".repeat(32)
            r.net.before = { gate.await() }
            on(r) {
                awaitShown("Not checked since the app started")
                assertFalse(shows("the server lists this device"))
                gate.complete(Unit)
                awaitShown("the server no longer accepts it")
                assertNull(switch(), change)
                assertTrue(offers("Pair again") && offers("Switch off") && offers("Forget on this device"))
                press("Switch off")
                awaitShown("Switched off on this device.")
                assertEquals(false, r.service.state(r.id).record!!.on)
                press("Pair again")
                awaitShown("the server lists this device")
                assertEquals(true, switch())
            }
        }
    }

    @Test fun theSwitchStandsWhereThePairingDoes() {
        val r = rig()
        runBlocking { r.paired() }
        on(r) {
            awaitShown("the server lists this device")
            r.store.failWrites = true
            press(SWITCH)
            awaitShown("Not saved. The switch stays as it was.")
            assertEquals(true, switch())
            r.store.failWrites = false
            press(SWITCH)
            until("it is off") { switch() == false }
            assertFalse(shows("Not saved"))
            r.why(NetPathWhy.NOT_PAIRED)
            awaitShown("Switched off on this device.")
            press(SWITCH)
            until("it is on") { switch() == true }
            press("Forget on this device")
            awaitShown("This device is not paired.")
            assertNull(switch())
            assertEquals(1, r.net.devices.size, "the server goes on listing it")
            press(PairTexts.COMPARED_CONSOLE) // the comparison was forgotten with the pairing
            awaitShown("This device · added")
        }
    }

    @Test fun aDeviceIsRemovedOnlyAfterAQuestionAndTheListIsReadAgain() {
        val r = rig(); r.net.devices += OLD
        runBlocking { r.paired() }
        on(r) {
            awaitShown("Old phone"); awaitShown("This device · added")
            buttons("Remove").first().config[SemanticsActions.OnClick].action!!.invoke(); frames()
            awaitShown("“Old phone” loses its direct connection")
            assertFalse(shows("This is the device you are using"))
            press("Cancel")
            assertEquals(emptyList(), r.commandsSent())
            buttons("Remove").first().config[SemanticsActions.OnClick].action!!.invoke(); frames()
            press("Remove")
            awaitShown(PairTexts.REVOKED)
            until("the new list") { !shows("Old phone") }
            assertEquals(true, switch())
            press("Remove"); awaitShown("This is the device you are using"); press("Remove")
            awaitShown("the server no longer accepts it")
            awaitShown("No devices.")
            assertNull(switch())
        }
    }

    @Test fun aResetIsAskedAboutAndItsOutcomeIsRead() {
        val r = rig(); r.net.devices += OLD
        runBlocking { r.paired() }
        on(r) {
            press("Reset direct connections"); press("Cancel")
            assertEquals(emptyList(), r.commandsSent())
            press("Reset direct connections"); press("Reset")
            awaitShown("Direct connections are off, all pairings are void.")
            awaitShown("No devices.")
            awaitShown("the server no longer accepts it")
            assertEquals(listOf("reset"), r.commandsSent())
        }
    }

    /** The user leaves at every question, and while the server is asked: nothing goes out after it, and nothing counts as paired. */
    @Test fun leavingTheScreenEndsThePairing() {
        val steps = listOf<Pair<String, (NetScreenRig) -> Unit>>(
            PairTexts.NEW_KEY to { it.keys.state = DeviceKeyState.Failed(KeyFail.RIGHTS) },
            PairTexts.REPLACES_OLD to { it.net.devices += OLD.copy(dev = it.dev) },
        )
        for ((question, prepare) in steps) {
            val r = rig(); r.compared(); prepare(r)
            on(r) {
                press("Pair this device"); awaitShown(question)
                shown = null; frames()
                until("the pairing ended") { !r.service.state(r.id).running }
                assertFalse(shows(question))
                frames(10)
                assertTrue(r.service.state(r.id).paired != NetPaired.YES && r.net.devices.none { it.pin != OLD.pin }, question)
            }
        }
        val r = rig(); r.compared()
        val gate = CompletableDeferred<Unit>()
        on(r) {
            awaitShown("Set up, waiting")
            r.net.before = { gate.await() }
            press("Pair this device"); awaitShown("Pairing…")
            until("sent") { r.commandsSent().isNotEmpty() }
            shown = null; frames()
            until("the pairing ended") { !r.service.state(r.id).running }
            gate.complete(Unit); frames(10)
            assertEquals(NetPaired.NO, r.service.state(r.id).paired)
            val sent = r.net.sent.size
            frames(10)
            assertEquals(sent, r.net.sent.size, "nothing more goes out")
        }
    }

    @Test fun cancelEndsThePairingAndSaysWhatMayHaveHappened() {
        val r = rig(); r.compared()
        r.net.devices += OLD.copy(dev = r.dev)
        on(r) {
            press("Pair this device"); awaitShown(PairTexts.REPLACES_OLD)
            assertTrue(shows(PairTexts.REPLACES_OLD_PAUSE))
            press("Cancel")
            awaitShown("Cancelled. The server may already list this device")
            press("Pair this device"); press(PairTexts.REPLACES_OLD_NO)
            awaitShown("the server lists this device")
            assertEquals(2, r.net.devices.size)
        }
    }

    /** The command goes on without the screen, and its outcome waits for it. */
    @Test fun aCommandOutlivesTheScreen() {
        val r = rig(); r.net.devices += OLD; r.compared()
        val gate = CompletableDeferred<Unit>()
        on(r) {
            awaitShown("Open at")
            r.net.before = { gate.await() }
            press("Close the entry"); awaitShown("Closing the entry…")
            assertFalse(usable("Reset direct connections"), "one command at a time")
            shown = null; frames()
            assertEquals(NetCommands.Kind.OFF, r.commands.state(r.id).running)
            gate.complete(Unit)
            until("done") { r.commands.state(r.id).running == null }
            assertEquals(NetResult.OFF, r.commands.state(r.id).done!!.outcome!!.answer.result)
            shown = r
            awaitShown("Direct connections are switched off.")
        }
    }

    @Test fun aLateAnswerOfOneServerNeverShowsUnderAnother() {
        val a = rig(name = "first"); val b = rig(name = "second")
        CommFlags.set(CommFlags.raw().copy(crdServers = setOf(a.id, b.id)))
        a.compared(); b.compared(); a.net.devices += OLD
        val gate = CompletableDeferred<Unit>()
        a.net.before = { gate.await() }
        on(a) {
            awaitShown("Reading the list…")
            shown = b
            awaitShown("No devices.")
            gate.complete(Unit)
            until("the first one's list") { a.commands.state(a.id).list != null }
            assertFalse(shows("Old phone")); assertTrue(shows("second"))
            shown = a
            awaitShown("Old phone")
        }
    }

    @Test fun aForeignMachineAtTheAddressIsToldFromANewKeyOfTheServer() {
        val r = rig()
        runBlocking { r.paired() }
        r.why(NetPathWhy.OTHER_KEY)
        on(r) {
            awaitShown("Another machine answered at this address.")
            press("Try again")
            until("told, and tried at once") { r.told.takeLast(2) == listOf("decided", "reconnect") }
            assertFalse(offers("Pair again"))
            r.net.pin = "d6".repeat(32)
            press2Refresh()
            awaitShown("the server no longer accepts it")
            assertTrue(offers("Pair again")); assertFalse(offers("Try again"))
        }
    }

    @Test fun withoutASavedSshKeyThereIsOnlyTheWayToOne() {
        val r = rig(); r.savedSsh = null
        on(r) {
            awaitShown(PairTexts.NO_SSH_KEY)
            assertFalse(offers(PairTexts.COMPARED_CONSOLE)); assertFalse(usable("Pair this device"))
            assertTrue(r.net.sent.isEmpty())
        }
    }

    private companion object { const val SWITCH = "Use the direct connection" }

    private fun SceneRig.tone(part: String) = nodes().first { n -> NetToneKey in n.config && n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { part in it.text } }.config[NetToneKey]
    private val closed: (String) -> String = {
        it.replace("CRD_NET_ENTRY ready", "CRD_NET_ENTRY closed crd-net.off").replace("off=absent crd", "off=present crd").replace("CRD_NET_SWITCH -", "CRD_NET_SWITCH 0123456789abcdef")
    }

    @Test fun anOldResultNeverStandsBesideANewerListOrPairing() {
        val r = rig(); r.net.isSetUp = false
        on(r) {
            press(PairTexts.COMPARED_CONSOLE); press("Open the entry"); press("Open")
            awaitShown("pair this one next")
            assertEquals(NetTone.GOOD, tone("pair this one next"))
            press("Pair this device"); awaitShown(PairTexts.PAIRED_MOVES)
            assertFalse(shows("pair this one next"), "before any new list")
            awaitShown("This device · added")
            press("Close the entry"); awaitShown("Direct connections are switched off.")
            shown = null; frames()
            r.net.switch = "-" // another device opens it again
            val gate = CompletableDeferred<Unit>()
            r.net.before = { gate.await() }
            shown = r; frames()
            assertFalse(shows("Direct connections are switched off."), "it was seen")
            gate.complete(Unit)
            awaitShown("Open at 10.0.0.5:8443.")
            // another key was saved: nothing goes, and after the comparison that is over
            r.savedSsh = "SHA256:another"; r.net.hostKey = "SHA256:another"
            press("Close the entry"); awaitShown(PairTexts.COMPARE_AGAIN)
            r.net.answer = { _, _ -> "garbage" }
            press(PairTexts.COMPARED_CONSOLE)
            until("compared") { !shows(PairTexts.COMPARE_AGAIN) }
        }
    }

    @Test fun anOldListIsSaidToBeOneAndTheEntryCanStillBeClosed() {
        val r = rig()
        on(r) {
            r.paired(); r.listed(closed); r.commands.refresh(r.id)
            awaitShown("Closed: direct connections are switched off"); awaitShown("Paired; the server lists this device.")
            assertFalse(offers("Close the entry")); assertTrue(usable("Open the entry"))
            shown = null; frames()
            r.listed { it } // opened elsewhere, and the line is slow
            val gate = CompletableDeferred<Unit>()
            r.net.before = { gate.await() }
            shown = r
            awaitShown("Last known: Closed: direct connections are switched off")
            awaitShown("Paired. Last known: the server lists this device.")
            assertFalse(shows("Paired; the server lists")); assertEquals(3, nodes().count { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { "Last known:" in it.text } }, "the devices too")
            assertTrue(usable("Close the entry")); assertFalse(usable("Open the entry"))
            gate.complete(Unit)
            awaitShown("Open at 10.0.0.5:8443.")
            assertFalse(shows("Last known"))
            r.net.answer = { _, _ -> "garbage" }
            press2Refresh()
            awaitShown("The server gave no usable answer.")
            assertTrue(shows("Last known: Open at 10.0.0.5:8443.")); assertTrue(shows("Paired. Last known:")); assertTrue(usable("Close the entry"))
        }
    }

    @Test fun theListIsReadAgainWhenTheAppComesBack() {
        val r = rig(); r.compared()
        try {
            on(r) {
                awaitShown("No devices.")
                fun lists() = r.net.sent.count { it == "list" }
                val before = lists()
                AppBackground.set(true); frames(20)
                r.commands.off(r.id); until("closed unseen") { r.commands.state(r.id).running == null }
                assertFalse(r.commands.state(r.id).done!!.seen, "nobody looks")
                assertEquals(before + 1, lists(), "its own")
                AppBackground.set(false)
                until("read again") { lists() == before + 2 }
                awaitShown("Direct connections are switched off.")
                shown = null; frames()
                AppBackground.set(true); frames(); AppBackground.set(false); frames(20)
                assertEquals(before + 2, lists(), "not on the screen")
            }
        } finally { AppBackground.resetForTest() }
    }

    @Test fun whatIsSavedCannotBeCancelled() {
        val r = rig(); r.net.devices += OLD; r.compared()
        on(r) {
            awaitShown("Open at")
            press("Pair this device")
            until("saved") { "recheck" in r.told }
            awaitShown(PairTexts.PAIRED_MOVES)
            assertFalse(offers("Cancel")); assertFalse(shows("Pairing…"))
            until("the pairing is shown") { !shows("This device is not paired.") }
            assertTrue(shows(PairTexts.PAIRED_MOVES), "while it still moves")
            awaitShown("the server lists this device")
            until("the end") { !shows(PairTexts.PAIRED_MOVES) }
            assertFalse(shows("Cancelled")); assertTrue("reconnect" in r.told)
        }
    }

    @Test fun anEntryThatStaysClosedIsNotGreenAndNeitherIsAnUnknownResult() {
        val r = rig(); r.net.devices += OLD; r.compared()
        r.net.switch = "0123456789abcdef"
        on(r) {
            awaitShown("Closed:")
            r.net.answer = { _, cmd -> if (cmd.startsWith("on ")) { r.listed { it.replace("CRD_NET_ENTRY ready", "CRD_NET_ENTRY closed crd.off") }; null } else null }
            press("Open the entry"); press("Open")
            awaitShown("the entry stays closed")
            assertEquals(NetTone.UNSURE, tone("the entry stays closed"))
            r.net.answer = { _, _ -> "garbage" }
            press("Close the entry")
            until("unknown") { r.commands.state(r.id).let { it.running == null && it.done?.kind == NetCommands.Kind.OFF } }
            assertEquals(NetTone.UNSURE, tone(PairTexts.of(NetAnswer.UNKNOWN)))
        }
    }

    @Test fun theEntryIsClosedWhileItIsStillBeingOpened() {
        val r = rig(); r.net.isSetUp = false; r.compared()
        val gate = CompletableDeferred<Unit>()
        on(r) {
            awaitShown("Closed.")
            r.net.before = { if (r.net.sent.last().startsWith("on ")) { r.net.before = {}; gate.await() } }
            press("Open the entry"); press("Open"); awaitShown("Opening the entry…")
            assertFalse(usable("Reset direct connections"))
            press("Close the entry")
            awaitShown("Direct connections are switched off.")
            gate.complete(Unit); frames(20)
            assertTrue(shows("Direct connections are switched off."))
        }
    }

    @Test fun aPairingThatOpensThePortSaysSoAndNeedsTheFlag() {
        val r = rig(); r.compared()
        on(r) {
            awaitShown("Set up, waiting for the first device.")
            assertTrue(shows("Pairing opens port 8443 on 10.0.0.5"))
            r.flags(net = false); frames()
            assertFalse(usable("Pair this device")); assertTrue(shows(PairTexts.PAIR_UNUSED))
            r.net.devices += OLD
            press2Refresh(); awaitShown("Open at")
            assertTrue(usable("Pair this device")); assertFalse(shows("Pairing opens"))
        }
    }

    /** A tap beside the question, or Escape. */
    @Test fun aQuestionThatIsLeftSendsNothing() {
        val r = rig(); r.net.devices += OLD; r.compared()
        on(r) {
            awaitShown("Open at")
            type("10.0.0.9:8443")
            for ((button, asks) in listOf("Open the entry" to "Open port 8443", "Remove" to "loses its direct connection", "Reset direct connections" to "Reset direct connections?")) {
                press(button); awaitShown(asks)
                for (t in listOf(KeyEventType.KeyDown, KeyEventType.KeyUp)) key(Key.Escape, t)
                until("$button closed") { !offers("Cancel") }
            }
            frames(20)
            assertEquals(emptyList(), r.commandsSent())
        }
    }

    @Test fun theWordAboutAWholeNetworkIsGivenEachTime() {
        val r = rig(); r.net.isSetUp = false; r.compared()
        on(r) {
            awaitShown("Closed.")
            type("100.64.0.7:8443")
            press("Open the entry"); assertFalse(usable("Open"))
            nodes().last { n -> SemanticsProperties.ToggleableState in n.config && SemanticsActions.OnClick in n.config }.config[SemanticsActions.OnClick].action!!.invoke(); frames()
            assertTrue(usable("Open"))
            press("Cancel"); press("Open the entry")
            assertFalse(usable("Open"))
        }
    }

    @Test fun whatTheServerSaysOfItsEntryIsShownOnlyWhenItIsAWord() {
        val r = rig(); r.compared()
        r.listed { it.replace("CRD_NET_ENTRY ready", "CRD_NET_ENTRY closed \u202Eabc") }
        on(r) {
            awaitShown("State unknown."); assertFalse(shows("\u202E"))
            r.listed { it.replace("CRD_NET_ENTRY ready", "CRD_NET_ENTRY closed " + "x".repeat(33)) }
            press2Refresh(); until("read") { r.commands.state(r.id).reading == 0 }
            assertTrue(shows("State unknown."))
            r.listed { it.replace("CRD_NET_ENTRY ready", "CRD_NET_ENTRY closed too-late") }
            press2Refresh(); awaitShown("the server says “too-late”")
        }
    }

    /** The tap comes while the record is being written. */
    @Test fun aCancelThatComesTooLateDoesNotSaySo() {
        val r = rig(); r.net.devices += OLD; r.compared()
        val writing = CompletableDeferred<Unit>(); val go = CountDownLatch(1)
        r.net.after = { if (r.net.sent.last().startsWith("pair")) r.store.onWrite = { r.store.onWrite = {}; writing.complete(Unit); go.await(10, TimeUnit.SECONDS) } }
        on(r) {
            awaitShown("Open at")
            press("Pair this device")
            until("it is being saved") { writing.isCompleted }
            press("Cancel"); go.countDown()
            awaitShown("the server lists this device")
            until("the end") { "reconnect" in r.told && !shows(PairTexts.PAIRED_MOVES) }
            assertFalse(shows("Cancelled"))
        }
    }

    @Test fun anOldListDoesNotSayThatTheServerStillHasTheKey() {
        val r = rig(); runBlocking { r.paired() }; r.why(NetPathWhy.OTHER_KEY)
        on(r) {
            awaitShown("The server itself still has the key")
            r.net.answer = { _, _ -> "garbage" }
            press2Refresh(); awaitShown("The server gave no usable answer.")
            assertFalse(offers("Try again"))
        }
    }

    @Test fun aCloseThatFailedHidesNeitherTheOpeningNorTheWayToCloseIt() {
        val r = rig(); r.net.devices += OLD; r.net.switch = "aaaaaaaaaaaaaaaa"; r.compared()
        val gate = CompletableDeferred<Unit>()
        on(r) {
            awaitShown("Closed: direct connections are switched off")
            r.net.before = { if (r.net.sent.last().startsWith("on ")) gate.await() }
            r.net.answer = { _, cmd -> if (cmd == "off") r.net.end("refused io") else null }
            press("Open the entry"); press("Open"); awaitShown("Opening the entry…")
            press("Close the entry")
            val failed = PairTexts.of(NetAnswer(NetResult.REFUSED, NetReason.IO))
            awaitShown(failed); until("its list") { r.commands.state(r.id).fresh }
            assertTrue(shows("Opening the entry…")); assertTrue(usable("Close the entry")); assertFalse(usable("Open the entry"))
            gate.complete(Unit)
            awaitShown("Open at 10.0.0.5:8443."); awaitShown("The entry is set up, for 1 paired device.")
            assertFalse(shows(failed)); assertFalse(shows("Opening the entry…"))
        }
    }

    @Test fun withoutTheFlagAnOldListNeverLetsAPairingOpenThePort() {
        for (waits in listOf(true, false)) {
            val r = rig(); r.flags(net = false); r.compared()
            if (!waits) r.net.devices += OLD
            on(r) {
                awaitShown(if (waits) "Set up, waiting" else "Open at")
                assertEquals(!waits, usable("Pair this device"))
                r.net.answer = { _, _ -> "garbage" }
                press2Refresh(); awaitShown("Last known: " + if (waits) "Set up, waiting" else "Open at")
                assertFalse(usable("Pair this device"), "the last device may be gone by now")
                r.flags(); frames()
                assertTrue(usable("Pair this device"))
            }
        }
    }

    @Test fun beforeForgettingWithoutTheFlagTheEntryHasToBeClosed() {
        val r = rig(); runBlocking { r.paired() }
        on(r) {
            awaitShown("Open at"); assertFalse(shows(PairTexts.FORGET_LAST))
            r.flags(net = false); frames()
            assertTrue(shows(PairTexts.FORGET_LAST))
            press("Close the entry"); awaitShown("Closed: direct connections are switched off")
            until("nothing is left to close") { !shows(PairTexts.FORGET_LAST) }
        }
    }
}
