package com.clauderemote.session.service.crp.pair

import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A whole pairing over a server that keeps a list, with the user's answers and every kind of end. */
class PairingTest {
    private val server = "srv"
    private var savedSsh: String? = "SHA256:one"
    private val store = MemoryStore()
    private val keys = MemoryKeys()
    private val net = FakeNet()
    private val records = PairingStore(store, "install-1", { savedSsh })
    private val steps = ArrayList<String>()

    private var compared: ComparedWith? = ComparedWith.CONSOLE
    private var replaces: Boolean? = true
    private var names = ArrayDeque<String?>()
    private var yes = true
    private var settled: Boolean? = true // null = the settling fails with an exception
    private var settledOver = "SHA256:one" // the key of the connection the settling went over
    private var fresh = "d-new"

    /** Called with every step outside the server: where a crash or a cancel may strike. */
    private var strike: (String) -> Unit = {}

    private val ask = object : PairQuestions {
        override suspend fun compared(fingerprint: String) = compared.also { step("compared $fingerprint") }
        override suspend fun newKey(why: KeyFail) = yes.also { step("newKey $why") }
        override suspend fun name(name: String) = names.removeFirstOrNull().also { step("name") }
        override suspend fun replacesOld(old: NetDevice) = replaces.also { step("replaces ${old.name}") }
        override suspend fun pairAnyway(now: NetAnswer) = yes.also { step("anyway ${now.devices.size}") }
    }

    private fun step(s: String) { steps += s; strike(s) }

    private fun pairing() = Pairing(
        keys, records, { savedSsh }, net, ask,
        settle = { s, key, dev -> step("settle $s $dev"); assertEquals("SHA256:one", key); if (settled ?: error("no route")) settledOver else null },
        now = { 42 }, io = Dispatchers.Unconfined, randomDev = { fresh },
    )

    private suspend fun run(name: String = "Phone") = pairing().run(server, name)
    private val oldPhone = NetDevice("0f".repeat(32), "install-1", 5, "Old phone")
    private fun ownPin() = (keys.state as DeviceKeyState.Ready).pin

    @Test
    fun aNewDeviceIsPairedAndWrittenDown() = runTest {
        val record = assertIs<PairEnd.Paired>(run()).record
        assertEquals(PairingRecord(server, "SHA256:one", net.pin, net.addr, "install-1", ownPin(), true, ComparedWith.CONSOLE, 42), record)
        assertEquals(record, records.paired(server, keys.read()))
        assertEquals(listOf(NetDevice(ownPin(), "install-1", 7, "Phone")), net.devices.toList())
        assertEquals(listOf("pair"), net.sent.toList())
    }

    @Test
    fun withoutTheComparisonNothingIsSentAndNoKeyIsMade() = runTest {
        compared = null
        assertEquals(PairEnd.Cancelled, run())
        savedSsh = null
        assertEquals(PairEnd.NoSshKey, run())
        assertEquals(0, keys.made)
        assertTrue(net.sent.isEmpty() && store.map.isEmpty())
    }

    @Test
    fun anSshKeyThatChangesDuringThePairingEndsIt() = runTest {
        strike = { savedSsh = "SHA256:two" }
        assertEquals(PairEnd.SshChanged, run())
        assertEquals(0, keys.made)
        assertTrue(net.sent.isEmpty())
        strike = {}
        savedSsh = "SHA256:one"
        net.after = { savedSsh = "SHA256:two" }
        assertEquals(PairEnd.SshChanged, run())
        assertTrue(store.map.isEmpty())
    }

    /** The user compared and accepted a new key, but the open connection still goes to whoever held the old one. */
    @Test
    fun aConnectionMadeUnderAnotherKeyPairsNothing() = runTest {
        savedSsh = "SHA256:new"
        assertEquals(NetResult.OTHER_HOST_KEY, assertIs<PairEnd.Stopped>(run()).answer.result)
        assertTrue(net.sent.isEmpty() && net.devices.isEmpty() && store.map.isEmpty())
        net.hostKey = "SHA256:new"
        assertEquals("SHA256:new", assertIs<PairEnd.Paired>(run()).record.ssh)
    }

    @Test
    fun anExecThatSendsOverAnyConnectionPairsNothing() = runTest {
        net.hostKey = "SHA256:old"
        net.careless = true
        val end = assertIs<PairEnd.Stopped>(run())
        assertEquals(NetResult.UNKNOWN to NetResult.UNKNOWN, end.answer.result to end.now?.result)
        assertEquals(1, net.devices.size, "the machine it went to did say paired")
        assertTrue(store.map.isEmpty())
    }

    @Test
    fun aNameSettledAtAnotherMachineIsKept() = runTest {
        for (own in listOf(false, true)) { // a name of its own, and one taken over
            net.devices.clear()
            keys.create()
            net.devices += if (own) NetDevice(ownPin(), "other", 1, "x") else oldPhone
            replaces = false
            settledOver = "SHA256:old"
            assertEquals(PairEnd.NotSettled, run())
            assertEquals("install-1", records.dev(server))
            settledOver = "SHA256:one"
            if (own) net.after = { savedSsh = "SHA256:two" } else strike = { if (it.startsWith("replaces")) savedSsh = "SHA256:two" }
            steps.clear()
            assertEquals(PairEnd.SshChanged, run())
            assertTrue(steps.none { it.startsWith("settle") }, "nothing is closed under a key that is not the compared one: $steps")
            strike = {}; net.after = {}; savedSsh = "SHA256:one"
        }
    }

    @Test
    fun anOldPhoneThatWasNotReplacedAfterAllIsNamed() = runTest {
        keys.create()
        net.devices += oldPhone
        val own = NetDevice(ownPin(), "d-copy", 1, "x")
        // while the user reads the question, another entry of the same server pairs this very key under a name of its own
        strike = { if (it.startsWith("replaces")) net.devices += own }
        val end = assertIs<PairEnd.Paired>(run())
        assertEquals("d-copy" to oldPhone, end.record.dev to end.stays)
        assertEquals(listOf(oldPhone, own), net.devices.toList())
        val text = PairTexts.of(end)
        assertTrue("“Old phone” was not replaced and still has its access" in text, text)
        // nobody agreed to replace anything: nothing to tell
        store.map.clear(); strike = {}
        assertEquals("This device is paired.", PairTexts.of(assertIs<PairEnd.Paired>(run())))
    }

    @Test
    fun theOldPhoneIsReplacedOnlyByThePinTheUserSaw() = runTest {
        net.devices += oldPhone
        assertIs<PairEnd.Paired>(run())
        assertEquals(listOf(ownPin()), net.devices.map { it.pin })
        assertEquals(listOf("compared SHA256:one", "replaces Old phone"), steps)

        // meanwhile yet another phone took the name: the question is asked again, with that one
        steps.clear()
        keys.state = DeviceKeyState.Missing
        net.devices.clear()
        net.devices += oldPhone
        val third = NetDevice("3a".repeat(32), "install-1", 6, "Third phone")
        net.before = { n -> if (n == net.sent.size && "Old phone" in steps.last() && net.devices[0] == oldPhone) net.devices[0] = third }
        assertIs<PairEnd.Paired>(run())
        assertEquals(listOf("compared SHA256:one", "replaces Old phone", "replaces Third phone"), steps)
    }

    @Test
    fun aListThatChangedMeanwhileIsShownBeforeAnythingElseIsSent() = runTest {
        net.devices += oldPhone
        net.before = { if ("replaces" in steps.last()) net.devices.remove(oldPhone) }
        assertIs<PairEnd.Paired>(run())
        assertEquals("anyway 0", steps.last())
        assertEquals(listOf("pair", "pair", "list", "pair"), net.sent.toList())

        // the same without a replacing: maybe somebody has just removed this very device
        for (agree in listOf(false, true)) {
            net.before = {}
            net.sent.clear(); net.devices.clear(); store.map.clear()
            net.answer = { n, _ -> if (n == 1) net.end("refused changed") else null }
            yes = agree
            val end = run()
            if (agree) assertIs<PairEnd.Paired>(end) else assertEquals(PairEnd.Cancelled, end)
            assertEquals(if (agree) listOf("pair", "list", "pair") else listOf("pair", "list"), net.sent.toList())
        }
    }

    @Test
    fun aChangeThatShowsAnotherDeviceIsTheSameQuestion() = runTest {
        net.devices += oldPhone
        net.answer = { n, _ -> if (n == 1) net.end("refused changed", "CRD_NET_DEVICE ${oldPhone.pin} install-1 5 Old phone") else null }
        assertIs<PairEnd.Paired>(run())
        assertEquals(listOf("compared SHA256:one", "replaces Old phone"), steps)
    }

    @Test
    fun twoPhonesGetTwoNamesOnceTheOldOneIsSettled() = runTest {
        net.devices += oldPhone
        replaces = false
        for (no in listOf(false, null)) {
            settled = no
            assertEquals(PairEnd.NotSettled, run())
            assertEquals(listOf(oldPhone), net.devices.toList())
        }
        settled = true
        assertEquals("d-new", assertIs<PairEnd.Paired>(run()).record.dev)
        assertEquals(listOf("install-1", "d-new"), net.devices.map { it.dev })
        assertEquals("d-new", records.dev(server))
        assertEquals("install-1", records.dev("another server"))
        assertTrue("settle srv install-1" in steps)
    }

    @Test
    fun theNameChangesOnlyTogetherWithThePairing() = runTest {
        net.devices += oldPhone
        replaces = false
        net.answer = { n, _ -> if (n > 1) net.end("refused full") else null }
        assertEquals(NetReason.FULL, assertIs<PairEnd.Stopped>(run()).answer.reason)
        assertEquals("install-1", records.dev(server))
        net.answer = { _, _ -> null }
        store.failWrites = true
        assertEquals(PairEnd.NotSaved, run())
        store.failWrites = false
        assertEquals("install-1", records.dev(server))
        // the server has this key as d-new now; the next pairing keeps to that
        fresh = "d-newer"
        assertEquals("d-new", assertIs<PairEnd.Paired>(run()).record.dev)
        assertEquals("d-new", records.dev(server))
        assertEquals(listOf("install-1", "d-new"), net.devices.map { it.dev })
    }

    @Test
    fun theUserMayStopAtEveryQuestion() = runTest {
        net.devices += oldPhone
        replaces = null
        assertEquals(PairEnd.Cancelled, run())
        assertEquals(PairEnd.Cancelled, run(name = " "))
        yes = false
        keys.state = DeviceKeyState.Failed(KeyFail.RIGHTS)
        assertEquals(PairEnd.Cancelled, run())
        assertEquals(DeviceKeyState.Failed(KeyFail.RIGHTS), keys.state, "a key that cannot be read is not replaced unasked")
        assertTrue(store.map.isEmpty())
    }

    @Test
    fun theNameTheServerKnowsTheKeyUnderIsTakenOver() = runTest {
        keys.create()
        val own = NetDevice(ownPin(), "other", 1, "x")
        for (reason in listOf(null, "changed")) {
            net.devices.clear(); net.sent.clear(); store.map.clear(); steps.clear()
            net.devices += own
            net.answer = { n, _ -> if (n == 1 && reason != null) net.end("refused $reason", "CRD_NET_DEVICE ${own.pin} other 1 x") else null }
            settled = false
            assertEquals(PairEnd.NotSettled, run())
            assertEquals("install-1", records.dev(server))
            net.sent.clear()
            settled = true
            assertEquals("other", assertIs<PairEnd.Paired>(run()).record.dev)
            assertEquals("other", records.dev(server))
            assertEquals(listOf("pair", "list", "pair"), net.sent.toList(), "nothing is removed")
            assertEquals(listOf(own), net.devices.toList())
            assertEquals(List(2) { listOf("compared SHA256:one", "settle srv install-1") }.flatten(), steps, "and nothing is asked")
        }
        // another server entry of the same box keeps its pairing
        val first = records.paired(server, keys.read())!!
        net.answer = { _, _ -> null }
        assertEquals("other", assertIs<PairEnd.Paired>(pairing().run("copy", "Phone")).record.dev)
        assertEquals(first, records.paired(server, keys.read()))
        assertEquals(listOf(own.dev), net.devices.map { it.dev })
    }

    @Test
    fun aDeviceRemovedDuringTheSettlingIsNotBroughtBackUnasked() = runTest {
        keys.create()
        val own = NetDevice(ownPin(), "other", 1, "x")
        for (agree in listOf(false, true)) for (readable in listOf(true, false)) {
            net.devices.clear(); net.sent.clear(); store.map.clear(); steps.clear()
            net.devices += own
            net.answer = { _, cmd -> if (cmd == "list" && !readable) net.end("refused io") else null }
            strike = { if (it.startsWith("settle")) net.devices.clear() }
            yes = agree
            val end = run()
            assertEquals("anyway 0", steps.last())
            assertEquals(if (agree) listOf("pair", "list", "pair") else listOf("pair", "list"), net.sent.toList())
            if (agree) assertEquals("other", assertIs<PairEnd.Paired>(end).record.dev) else assertEquals(PairEnd.Cancelled, end)
            assertEquals(if (agree) listOf("other") else emptyList(), net.devices.map { it.dev })
        }
    }

    @Test
    fun aServerThatNamesEverOtherNamesIsNotFollowed() = runTest {
        keys.create()
        net.answer = { n, _ -> net.end("refused key-taken", "CRD_NET_DEVICE ${ownPin()} d$n 1 x") }
        assertEquals(NetReason.KEY_TAKEN, assertIs<PairEnd.Stopped>(run()).answer.reason)
        assertEquals(2, net.sent.count { it == "pair" })
        net.sent.clear()
        net.answer = { n, _ -> if (n > 5) "" else net.end("refused key-taken", "CRD_NET_DEVICE ${oldPhone.pin} d 1 x") }
        assertEquals(NetReason.KEY_TAKEN, assertIs<PairEnd.Stopped>(run()).answer.reason, "somebody else's key is no name for ours")
        assertEquals(1, net.sent.size)
    }

    @Test
    fun aDeviceWithoutAKeyStaysUnpaired() = runTest {
        keys.state = DeviceKeyState.Unsupported
        assertEquals(PairEnd.NoKey(DeviceKeyState.Unsupported), run())
        assertTrue(net.sent.isEmpty())
        for (passing in listOf(KeyFail.IO, KeyFail.KEYSTORE)) {
            keys.state = DeviceKeyState.Failed(passing)
            assertEquals(PairEnd.NoKey(keys.state), run())
        }
        assertEquals(0, keys.made, "a failure that may pass costs no key")
        keys.state = DeviceKeyState.Failed(KeyFail.RIGHTS)
        assertIs<PairEnd.Paired>(run())
        assertEquals(1, keys.made)
        assertTrue("newKey RIGHTS" in steps)
    }

    @Test
    fun aRefusedNameIsAskedForAgain() = runTest {
        names += listOf("\u202Ebad", "Good", "Better")
        net.answer = { n, _ -> if (n == 1) net.end("refused bad-name") else null }
        assertIs<PairEnd.Paired>(run(name = ""))
        assertEquals("Better", net.devices.single().name)
    }

    @Test
    fun everyOtherRefusalEndsWithTheAnswer() = runTest {
        for (r in NetReason.entries - setOf(NetReason.BAD_NAME, NetReason.DEV_TAKEN, NetReason.KEY_TAKEN, NetReason.CHANGED)) {
            net.answer = { _, _ -> net.end("refused ${r.word}") }
            assertEquals(r, assertIs<PairEnd.Stopped>(run(), r.word).answer.reason)
        }
        assertTrue(store.map.isEmpty())
    }

    @Test
    fun aLostAnswerIsNoSuccessUntilTheListShowsThisDevice() = runTest {
        val lost = ExecUnavailable(ExecUnavailableReason.TIMEOUT)
        net.after = { n -> if (n <= 2) throw lost } // both took effect, the list says so
        assertIs<PairEnd.Paired>(run())
        assertEquals(listOf("pair", "pair", "list"), net.sent.toList())

        store.map.clear(); net.sent.clear(); net.devices.clear()
        net.after = {}
        net.before = { n -> if (n <= 2) throw lost } // neither did
        val end = assertIs<PairEnd.Stopped>(run())
        assertEquals(NetAction.UNKNOWN, end.answer.action)
        assertEquals(NetResult.LISTED, end.now?.result)

        // the key is on the list, but under a name this device does not go by
        net.devices += NetDevice(ownPin(), "other", 1, "x")
        net.sent.clear()
        assertEquals(NetAction.UNKNOWN, assertIs<PairEnd.Stopped>(run()).answer.action)
        net.devices.clear()

        net.sent.clear()
        net.before = { throw lost }
        assertEquals(NetAction.UNKNOWN, assertIs<PairEnd.Stopped>(run()).now?.action)
        assertTrue(store.map.isEmpty())
    }

    @Test
    fun aPairingThatCannotBeSavedIsNotReported() = runTest {
        store.failWrites = true
        assertEquals(PairEnd.NotSaved, run())
        store.failWrites = false
        assertIs<PairEnd.Paired>(run())
        assertEquals(1, net.devices.size)
        assertEquals(1, keys.made)
    }

    @Test
    fun whatTheUserDidMeanwhileCounts() = runTest {
        assertIs<PairEnd.Paired>(run())
        net.after = { records.setOn(server, keys.read(), false) }
        assertEquals(PairEnd.Overtaken(sent = true), run())
        assertEquals(false, records.paired(server, keys.read())!!.on)
        net.after = { records.forget(server) }
        assertEquals(PairEnd.Overtaken(sent = true), run())
        assertNull(records.paired(server, keys.read()))
    }

    @Test
    fun whatTheUserDidDuringTheComparisonCounts() = runTest {
        assertIs<PairEnd.Paired>(run())
        // the user walks to the server to read the fingerprint; that takes a while
        strike = { if (it.startsWith("compared")) records.setOn(server, keys.read(), false) }
        net.sent.clear()
        assertEquals(PairEnd.Overtaken(sent = false), run())
        assertTrue(net.sent.isEmpty())
        assertFalse(records.paired(server, keys.read())!!.on)
        // switching on is what a pairing does anyway: the fresh record counts
        strike = { if (it.startsWith("compared")) records.setOn(server, keys.read(), true) }
        assertTrue(assertIs<PairEnd.Paired>(run()).record.on)
    }

    @Test
    fun whatTheUserDidDuringTheFirstPairingCounts() = runTest {
        for (act in listOf({ records.forget(server) }, { records.setOn(server, keys.read(), false); Unit })) {
            net.after = { act() }
            assertEquals(PairEnd.Overtaken(sent = true), run())
            assertTrue(store.map.isEmpty())
        }
    }

    /** Ended here while the question about the old phone is on the screen: agreeing to it afterwards must not cut the old phone off. */
    @Test
    fun whatTheUserHasEndedIsNotSentAnyMore() = runTest {
        for (act in listOf({ records.forget(server) }, { records.setOn(server, keys.read(), false); Unit })) for (yes in listOf(true, false)) {
            net.devices.clear(); net.devices += oldPhone; net.sent.clear()
            replaces = yes
            strike = { if (it.startsWith("replaces")) act() }
            assertEquals(PairEnd.Overtaken(sent = false), run())
            assertEquals(listOf("pair"), net.sent.toList())
            assertEquals(listOf(oldPhone), net.devices.toList())
        }
    }

    /** The answer is lost and the same command would go again by itself. */
    @Test
    fun norIsItSentAgain() = runTest {
        net.answer = { _, _ -> "" }
        net.after = { records.forget(server) }
        assertEquals(PairEnd.Overtaken(sent = true), run())
        assertEquals(listOf("pair"), net.sent.toList())
    }

    @Test
    fun aNameOfItsOwnIsUsedAgainWithoutAQuestion() = runTest {
        net.devices += oldPhone
        replaces = false
        assertIs<PairEnd.Paired>(run())
        net.devices.removeAll { it.dev == "d-new" }
        steps.clear()
        fresh = "d-newer"
        assertEquals("d-new", assertIs<PairEnd.Paired>(run()).record.dev)
        assertEquals(listOf("compared SHA256:one"), steps)
    }

    @Test
    fun aNoAfterAYesReplacesNothing() = runTest {
        net.devices += oldPhone
        val third = oldPhone.copy(pin = "3a".repeat(32), name = "Third")
        net.before = { n -> if (n == 2) net.devices[0] = third }
        strike = { if (it.startsWith("replaces")) replaces = false } // the next one
        val end = assertIs<PairEnd.Paired>(run())
        assertEquals("d-new" to null, end.record.dev to end.stays)
        assertEquals(listOf("replaces Old phone", "replaces Third"), steps.filter { it.startsWith("replaces") })
        assertEquals(listOf("install-1", "d-new"), net.devices.map { it.dev })
    }

    @Test
    fun aListWithoutAnAddressOrThatCannotBeReadIsNoSuccess() = runTest {
        keys.create()
        for ((addr, devices) in listOf("-" to "ok", net.addr to "bad")) {
            net.answer = { _, cmd ->
                if (cmd != "list") throw ExecUnavailable(ExecUnavailableReason.IO)
                net.end("listed", "CRD_NET_PIN ${net.pin}", "CRD_NET_ADDR $addr", "CRD_NET_DEVICE ${ownPin()} install-1 1 Phone", "CRD_NET_SWITCH -",
                    "CRD_NET_ENTRY closed crd-net.on", "CRD_NET_FILES dir=ok on=ok off=absent crd-off=absent key=ok devices=$devices")
            }
            assertEquals(NetResult.UNKNOWN, assertIs<PairEnd.Stopped>(run()).answer.result)
            assertTrue(store.map.isEmpty())
        }
    }

    @Test
    fun theKeptPhoneIsNamedAlsoWhenOnlyTheListTells() = runTest {
        keys.create()
        net.devices += oldPhone
        net.before = { n -> if (n == 2) net.devices += NetDevice(ownPin(), "d-copy", 1, "x") }
        net.after = { n -> if (n == 4 || n == 5) throw ExecUnavailable(ExecUnavailableReason.IO) } // both sendings under the new name
        val end = assertIs<PairEnd.Paired>(run())
        assertEquals("d-copy" to oldPhone, end.record.dev to end.stays)
        assertEquals(listOf("pair", "pair", "list", "pair", "pair", "list"), net.sent.toList())
    }

    @Test
    fun aTimeoutInsideTheSettlingIsNotSettled() = runTest {
        net.devices += oldPhone
        replaces = false
        strike = { if (it.startsWith("settle")) throw CancellationException("a timeout of somebody else") }
        assertEquals(PairEnd.NotSettled, run())
    }

    @Test
    fun anSshKeyThatChangesDuringTheQuestionForANewKeyEndsIt() = runTest {
        keys.state = DeviceKeyState.Failed(KeyFail.RIGHTS)
        strike = { if (it.startsWith("newKey")) savedSsh = "SHA256:two" }
        assertEquals(PairEnd.SshChanged, run())
        assertTrue(net.sent.isEmpty())
    }

    @Test
    fun onePairingPerServerAtATime() = runTest {
        var second: PairEnd? = null
        var elsewhere: PairEnd? = null
        net.after = {
            net.after = {}
            second = pairing().run(server, "Second")
            elsewhere = pairing().run("another server", "Phone")
        }
        assertIs<PairEnd.Paired>(run())
        assertEquals(PairEnd.AlreadyRunning, second)
        assertIs<PairEnd.Paired>(elsewhere)
        assertEquals("Phone", net.devices.single().name)
        assertIs<PairEnd.Paired>(run(), "and it is free again")
    }

    @Test
    fun whatIsWrittenIsReportedEvenWhenCancelledAtThatMoment() = runTest {
        var end: PairEnd? = null
        val job = launch {
            val self = coroutineContext.job
            val cancelling = object : com.clauderemote.storage.KeyValueStore by store {
                override fun putStringOrThrow(key: String, value: String) { self.cancel(); store.putStringOrThrow(key, value) }
            }
            end = Pairing(keys, PairingStore(cancelling, "install-1", { savedSsh }), { savedSsh }, net, ask, { _, key, _ -> key }).run(server, "Phone")
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(records.paired(server, keys.read()), assertIs<PairEnd.Paired>(end).record)
    }

    /** Cut off before and after every step, by a crash or a cancel: the next pairing gets there, with one line and one key. */
    @Test
    fun aPairingCutOffAnywhereCanBeRunAgain() = runTest {
        class Crash : Error()
        for (answerNo in listOf(false, true)) for (cut in 0..20) for (cancel in listOf(false, true)) {
            var left = cut
            var job: Job? = null
            val hit = {
                if (left-- == 0) {
                    if (!cancel) throw Crash()
                    job!!.cancel()
                    throw CancellationException("cancel")
                }
            }
            store.map.clear(); net.devices.clear(); net.sent.clear(); steps.clear()
            keys.state = DeviceKeyState.Missing
            keys.made = 0
            net.devices += oldPhone
            replaces = !answerNo
            fresh = "d-new"
            net.before = { hit() }
            net.after = { hit() }
            strike = { hit() }
            var crashed = false
            var end: PairEnd? = null
            job = launch { try { end = run() } catch (_: Crash) { crashed = true } }
            job.join()
            assertEquals(left < 0, crashed || job.isCancelled, "cut $cut")
            assertEquals(left < 0, end == null)
            fresh = "d-newer"
            if (left < 0) assertNull(records.paired(server, keys.read()), "nothing is written down before the end")
            net.before = {}; net.after = {}; strike = {}

            val record = assertIs<PairEnd.Paired>(run()).record
            assertEquals(1, keys.made)
            assertEquals(if (answerNo) 2 else 1, net.devices.size, "cut $cut")
            assertEquals(1, net.devices.count { it.pin == record.ownPin && it.dev == record.dev })
        }
        assertNotEquals("", store.map[PairingStore.key(server)])
    }
}
