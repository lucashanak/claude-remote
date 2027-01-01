package com.clauderemote.ui

import com.clauderemote.session.service.crp.pair.NetResult
import com.clauderemote.session.service.crp.pair.NetAnswer
import com.clauderemote.session.service.crp.pair.NetOutcome
import com.clauderemote.session.service.crp.pair.*
import com.clauderemote.session.service.crp.path.NetPathWhy
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Every value the service can return has words of its own and the right offers. */
class NetDevicesModelTest {
    private val record = PairingRecord("s", "SHA256:one", "c5".repeat(32), "10.0.0.5:8443", "d", "0f".repeat(32), true, ComparedWith.CONSOLE, 1)
    private fun state(paired: NetPaired, on: Boolean = true, check: PairingCheck? = null) =
        NetPairingState(paired, record.copy(on = on).takeIf { paired == NetPaired.YES }, "SHA256:one", false, check)
    private val listed = NetAnswer(NetResult.LISTED, addr = "10.0.0.5:8443", switch = "-", entry = "ready", files = mapOf("dir" to "ok", "on" to "ok", "off" to "absent", "crd-off" to "absent", "key" to "ok", "devices" to "ok"))

    @Test fun whereAnAddressLeads() {
        val want = mapOf(
            "10.0.0.5:8443" to EntryAddr.HOME, "172.16.0.0:1" to EntryAddr.HOME, "172.31.255.255:1" to EntryAddr.HOME, "192.168.255.255:8443" to EntryAddr.HOME,
            "172.15.0.1:1" to EntryAddr.BAD, "172.32.0.1:1" to EntryAddr.BAD, "192.0.2.20:8443" to EntryAddr.BAD, "11.0.0.1:1" to EntryAddr.BAD,
            "100.64.0.1:8443" to EntryAddr.TAILSCALE, "100.127.255.254:1" to EntryAddr.TAILSCALE, "100.63.0.1:1" to EntryAddr.BAD, "100.128.0.1:1" to EntryAddr.BAD,
            "127.0.0.1:8443" to EntryAddr.LOOPBACK, "127.9.9.9:1" to EntryAddr.LOOPBACK, "0.0.0.0:8443" to EntryAddr.BAD,
            "10.0.0.5" to EntryAddr.BAD, "10.0.0.5:0" to EntryAddr.BAD, "box.example:8443" to EntryAddr.BAD, "" to EntryAddr.BAD,
        )
        assertEquals(want, want.mapValues { EntryAddr.of(it.key) })
    }

    @Test fun theServersOwnAddressIsOfferedFirstAndOnlyAHomeHostAfterIt() {
        assertEquals("10.0.0.5:8443", entryAddrOffered(listed, "10.0.0.42"))
        val none = listed.copy(addr = null)
        assertEquals("10.0.0.42:8443", entryAddrOffered(none, "10.0.0.42"))
        for (host in listOf("box.example", "192.0.2.20", "127.0.0.1", "100.64.0.7")) assertEquals("", entryAddrOffered(none, host), host)
    }

    @Test fun whyTheDirectPathIsNotUsedHasWordsForEveryCase() {
        val yes = state(NetPaired.YES)
        val texts = NetPathWhy.entries.associateWith { PairTexts.path(it, true, yes) }
        assertTrue(texts.values.all { it.isNotBlank() })
        assertEquals(listOf(NetPathWhy.DIRECT), texts.filterValues { it.startsWith("Connected directly") }.keys.toList())
        assertTrue("“Use crd” is off" in PairTexts.path(NetPathWhy.FLAG_OFF, false, yes))
        for (part in listOf("“crd-net”", "~/.claude-remote/client-flags.json")) assertTrue(part in PairTexts.path(NetPathWhy.FLAG_OFF, true, yes), part)
        for (part in listOf("home network", "address of the entry", "firewall")) assertTrue(part in PairTexts.path(NetPathWhy.UNREACHABLE, true, yes), part)
        assertTrue("client-flags.json" in PairTexts.path(NetPathWhy.FLAG_OFF, true, yes) && "10 minutes" in PairTexts.path(NetPathWhy.FLAG_OFF, true, yes))
        fun not(now: NetPairingState?) = PairTexts.path(NetPathWhy.NOT_PAIRED, true, now)
        val told = NetPaired.entries.map { not(state(it, on = false)) }
        assertEquals(told.size, told.toSet().size, "each case its own: $told")
        assertEquals("Switched off on this device.", not(state(NetPaired.YES, on = false)))
        for (why in listOf(NetPathWhy.NOT_PAIRED, NetPathWhy.WAITS)) for (void in listOf(PairingCheck.OTHER_KEY, PairingCheck.NOT_LISTED)) {
            assertEquals("The pairing is no longer valid.", PairTexts.path(why, true, state(NetPaired.YES, check = void)))
        }
        assertEquals("Reading the pairing…", not(null))
    }

    @Test fun aPairingIsFineOnlyByTheServersWord() {
        val fine = "the server lists this device"
        assertTrue(fine in PairTexts.pairing(state(NetPaired.YES, check = PairingCheck.HOLDS), true))
        for (check in listOf(null, PairingCheck.UNKNOWN)) assertEquals("Paired. Not checked since the app started.", PairTexts.pairing(state(NetPaired.YES, check = check), true))
        for (void in listOf(PairingCheck.OTHER_KEY, PairingCheck.NOT_LISTED)) assertTrue("no longer accepts it" in PairTexts.pairing(state(NetPaired.YES, check = void), true))
        for (p in NetPaired.entries - NetPaired.YES) assertTrue(PairTexts.pairing(state(p), true).let { it.isNotBlank() && fine !in it })
    }

    @Test fun whatIsOfferedForEachPairing() {
        assertEquals(PairOffers("Pair this device", null, off = false, forget = false), offersOf(state(NetPaired.NO)))
        for (check in listOf(null, PairingCheck.HOLDS, PairingCheck.UNKNOWN)) for (on in listOf(true, false)) {
            assertEquals(PairOffers(null, on, off = false, forget = true), offersOf(state(NetPaired.YES, on, check)))
        }
        for (void in listOf(PairingCheck.OTHER_KEY, PairingCheck.NOT_LISTED)) for (on in listOf(true, false)) {
            assertEquals(PairOffers("Pair again", null, off = on, forget = true), offersOf(state(NetPaired.YES, on, void)), "never shown as on")
        }
        assertEquals(PairOffers("Pair again", null, off = true, forget = true), offersOf(state(NetPaired.LAPSED)))
        assertEquals(PairOffers(null, null, off = true, forget = true), offersOf(state(NetPaired.UNCHECKED)))
        assertEquals(PairOffers(null, null, off = false, forget = false), offersOf(state(NetPaired.UNSUPPORTED)))
    }

    @Test fun onlyWhatIsCertainReadsAsDone() {
        val answers = NetResult.entries.filter { it != NetResult.REFUSED }.map { NetAnswer(it) } + NetReason.entries.map { NetAnswer(NetResult.REFUSED, it) }
        for (a in answers) {
            val want = when { a.result == NetResult.UNKNOWN -> NetTone.UNSURE; a.action == NetAction.DONE -> NetTone.GOOD; else -> NetTone.BAD }
            assertEquals(want, toneOf(a), "$a")
        }
        assertTrue("not known" in PairTexts.of(NetOutcome(NetAnswer.UNKNOWN, listed)))
        assertNull(PairTexts.of(NetSaved.DONE))
        val told = (NetSaved.entries - NetSaved.DONE).map { PairTexts.of(it)!! }
        assertEquals(told.size, told.toSet().size)
        assertEquals("Switched off or forgotten meanwhile.", PairTexts.of(NetSaved.OVERTAKEN))
    }

    @Test fun everyEndOfAPairingHasASentence() {
        val ends = listOf(
            PairEnd.Paired(record), PairEnd.Paired(record, NetDevice("0f".repeat(32), "d", 1, "Old")), PairEnd.Cancelled, PairEnd.NoSshKey, PairEnd.SshChanged,
            PairEnd.NoKey(DeviceKeyState.Unsupported), PairEnd.NoKey(DeviceKeyState.Failed(KeyFail.KEYSTORE)), PairEnd.NotSettled, PairEnd.AlreadyRunning,
            PairEnd.Overtaken(true), PairEnd.Overtaken(false), PairEnd.NotSaved, PairEnd.Stopped(NetAnswer(NetResult.NOT_SENT), null),
        ).map { PairTexts.of(it) }
        assertEquals(ends.size, ends.toSet().size)
        assertTrue(ends.none { it.isBlank() })
        assertTrue("Open a session on this server first" in ends.last())
    }

    /** The words of the server never reach the user raw, and a list that was not read is no closed entry. */
    @Test fun theEntryIsToldInSentences() {
        fun at(entry: String, vararg files: Pair<String, String>) = PairTexts.entry(listed.copy(entry = entry, files = listed.files + files))
        assertEquals("Open at 10.0.0.5:8443.", at("ready"))
        assertEquals("Closed.", at("closed crd-net.on", "on" to "missing"))
        assertEquals("Set up, waiting for the first device.", at("closed no-devices"))
        assertEquals("Set up, waiting for the first device.", at("closed devices", "devices" to "missing"))
        assertEquals("Closed: crd is switched off on the server.", at("closed crd.off"))
        val words = listOf("crd-net.off", "crd.off", "server.key", "devices", "bad-dir", "switch-error", "crd-net.on")
        val told = words.map { at("closed $it", "devices" to "bad", "key" to "bad", "on" to "bad") }
        assertEquals(told.size, told.toSet().size)
        for (t in told) assertTrue(t.startsWith("Closed: ") && words.none { it != "devices" && it in t }, t)
        for (a in listOf(NetAnswer.UNKNOWN, NetAnswer(NetResult.NOT_SENT), NetAnswer(NetResult.UNSUPPORTED))) assertEquals("State unknown.", PairTexts.entry(a))
    }

    @Test fun closingIsOfferedUnlessItIsCertainlyClosed() {
        assertTrue(mayClose(listed))
        assertTrue(mayClose(null)); assertTrue(mayClose(NetAnswer.UNKNOWN))
        assertTrue(mayClose(listed.copy(entry = "closed crd.off")), "it would open with crd")
        assertTrue(mayClose(listed.copy(entry = "closed no-devices")), "the first device would open it")
        assertFalse(mayClose(listed.copy(entry = "closed crd-net.off", files = listed.files + ("off" to "present"))))
        assertFalse(mayClose(listed.copy(entry = "closed crd-net.on", files = listed.files + ("on" to "missing"))))
    }

    @Test fun theRefusalIsLiftedOnlyWhenTheServerStillHasThePairedKey() {
        for (why in NetPathWhy.entries) for (check in PairingCheck.entries) {
            assertEquals(why == NetPathWhy.OTHER_KEY && check == PairingCheck.HOLDS, mayTryAgain(why, NetList(listed, check)))
        }
        assertFalse(mayTryAgain(NetPathWhy.OTHER_KEY, null))
    }

    @Test fun theDayADeviceWasAdded() {
        assertEquals("added 2026-12-31", addedOn(1_798_675_200 + 3_600, ZoneId.of("UTC")))
        assertEquals("added at an unknown time", addedOn(999_999_999_999_999_999))
    }

    @Test fun theScreenIsOfferedWithTheFlagOrForASavedPairingAndNoKeyIsReadWithoutOne() = kotlinx.coroutines.runBlocking {
        val r = NetScreenRig()
        try {
            assertTrue(directOffered(r.service, r.id, true)); assertFalse(directOffered(r.service, r.id, false)); assertFalse(directOffered(null, r.id, false))
            var read = 0
            val store = com.clauderemote.session.service.crp.pair.PairingStore(r.store, "install-${r.id}") { NetScreenRig.SSH }
            val keys = object : com.clauderemote.session.service.crp.pair.DeviceKeys by r.keys { override fun read() = r.keys.read().also { read++ } }
            val service = com.clauderemote.session.service.crp.pair.NetPairingService(keys, store, { NetScreenRig.SSH }, r.net, object : com.clauderemote.session.service.crp.path.NetPathControl {
                override fun state(serverId: String) = r.path
                override suspend fun recheck(serverId: String, denied: Boolean) {}
                override suspend fun reconnect(serverId: String) {}
                override suspend fun userDecided(serverId: String) {}
            }, log = {})
            assertFalse(stillPaired(service, r.id)); assertEquals(0, read)
            r.paired()
            assertTrue(directOffered(service, r.id, false)); assertTrue(stillPaired(service, r.id)); assertTrue(read > 0)
            assertTrue(r.service.forget(r.id))
            assertFalse(directOffered(service, r.id, false), "its name is kept, but that is no pairing")
        } finally { r.close() }
    }

    @Test fun anEntryThatIsOnIsNotCalledShutWhenItsListWasLost() {
        val on = NetAnswer(NetResult.ON, pin = "c5".repeat(32), addr = "10.0.0.5:8443")
        assertEquals(NetTone.GOOD, toneOf(NetOutcome(on, NetAnswer.UNKNOWN)))
        assertEquals(NetTone.GOOD, toneOf(NetOutcome(on)))
        assertEquals(NetTone.UNSURE, toneOf(NetOutcome(NetAnswer.UNKNOWN)))
    }
}
