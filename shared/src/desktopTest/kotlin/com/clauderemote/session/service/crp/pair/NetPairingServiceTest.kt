package com.clauderemote.session.service.crp.pair

import com.clauderemote.session.service.crp.path.NetPathControl
import com.clauderemote.session.service.crp.path.NetPathState
import com.clauderemote.session.service.crp.path.NetPathWhy
import com.clauderemote.storage.KeyValueStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What the service adds around [Pairing], [NetAdmin] and [PairingStore]: who is told what and when, and what is never sent. */
@OptIn(ExperimentalCoroutinesApi::class)
class NetPairingServiceTest {
    private val server = "srv"
    private var savedSsh: String? = "SHA256:one"
    private val memory = MemoryStore()

    /** Called around every durable write. */
    private var written: () -> Unit = {}
    private val store = object : KeyValueStore by memory {
        override fun putStringOrThrow(key: String, value: String) { memory.putStringOrThrow(key, value); written() }
    }
    private val keys = MemoryKeys()
    private val net = FakeNet()
    private val records = PairingStore(store, "install-1", { savedSsh })
    private val asked = ArrayList<String>()
    private val logged = ArrayList<String>()
    private var compared: ComparedWith? = ComparedWith.CONSOLE
    private var replaces: Boolean? = true
    private var clock = System.nanoTime() // no two pairings of the process alike, as in the app

    /** Called at every question: where the user may close the screen. */
    private var strike: suspend (String) -> Unit = {}

    private val ask = object : PairQuestions {
        override suspend fun compared(fingerprint: String) = compared.also { step("compared $fingerprint") }
        override suspend fun newKey(why: KeyFail) = true.also { step("newKey") }
        override suspend fun name(name: String): String? = null.also { step("name") }
        override suspend fun replacesOld(old: NetDevice) = replaces.also { step("replaces") }
        override suspend fun pairAnyway(now: NetAnswer) = true.also { step("anyway") }
    }

    private suspend fun step(s: String) { asked += s; strike(s) }

    /** What was called, each with the name and the pairing that were saved at that moment. That a call was made is all it tells, not what came of it. */
    private inner class Path : NetPathControl {
        val calls = ArrayList<String>()
        val names = ArrayList<String>()
        val states = MutableStateFlow(NetPathState(null, NetPathWhy.NONE, 0))
        var refusesDecision = false
        override fun state(serverId: String) = states.asStateFlow()
        override suspend fun recheck(serverId: String, denied: Boolean) = called(if (denied) "denied" else "recheck")
        override suspend fun reconnect(serverId: String) = called("reconnect")
        override suspend fun userDecided(serverId: String) { called("decided"); onDecided(); if (refusesDecision) throw IOException("disk full") }
        /** Suspends as the real one does: a cancelled caller gets no further. */
        private suspend fun called(what: String) {
            if (what == "denied") onRecheck()
            currentCoroutineContext().ensureActive()
            calls += what
            names += records.dev(server) + when (records.paired(server, keys.state)?.on) { null -> ""; true -> " on"; false -> " off" }
        }
        fun take() = calls.toList().also { calls.clear(); names.clear() }
    }

    private val path = Path()
    private var onRecheck: () -> Unit = {}
    private var onLog: () -> Unit = {}
    private var onDecided: suspend () -> Unit = {}

    private fun TestScope.service(settle: NetSettle = NOTHING_UNFINISHED) = NetPairingService(
        keys, records, { savedSsh }, net, path, settle, now = { clock++ }, io = UnconfinedTestDispatcher(testScheduler),
        randomDev = { "d-new" }, log = { logged += it; onLog() },
    )

    private fun ownPin() = (keys.state as DeviceKeyState.Ready).pin
    private val oldPhone = NetDevice("0f".repeat(32), "install-1", 5, "Old phone")
    private suspend fun NetPairingService.paired() = assertIs<PairEnd.Paired>(pair(server, "Phone", ask)).record

    // ---- pairing ------------------------------------------------------------------------------------------------------------

    @Test
    fun aNewPairingIsToldOnceAndAfterItIsSaved() = runTest {
        val s = service()
        s.paired()
        assertEquals(listOf("decided", "recheck", "reconnect"), path.calls.toList())
        assertEquals(List(3) { "install-1 on" }, path.names.toList())
        path.take()
        s.paired() // again: another pairing, though the same name
        assertEquals(listOf("decided", "recheck", "reconnect"), path.take())
    }

    @Test
    fun aNewNameIsToldAfterItIsSaved() = runTest {
        net.devices += oldPhone
        replaces = false
        val settled = ArrayList<String>()
        val record = service { _, key, dev -> settled += "$key $dev"; key }.paired()
        assertEquals("d-new", record.dev)
        assertEquals(listOf("SHA256:one install-1"), settled.toList())
        assertEquals(List(3) { "d-new on" }, path.names.toList())
    }

    @Test
    fun whatIsNotSettledKeepsTheNameAndTellsNothing() = runTest {
        net.devices += oldPhone
        replaces = false
        assertEquals(PairEnd.NotSettled, service { _, _, _ -> null }.pair(server, "Phone", ask))
        assertEquals("install-1", records.dev(server))
        assertTrue(path.calls.isEmpty())
    }

    /** The pairing is cut off at every question, every command and every write: the name and the word about it never part. */
    @Test
    fun aNameThatChangedIsToldWhereverThePairingIsCutOff() = runTest {
        var saved = 0
        for (cut in 0..12) for (where in listOf("before", "after")) {
            memory.map.clear(); keys.state = DeviceKeyState.Missing; net.devices.clear(); net.devices += oldPhone
            path.take(); replaces = false
            var n = 0
            lateinit var job: Job
            fun hit() { if (n++ == cut) job.cancel() }
            strike = { hit() }
            net.before = { if (where == "before") hit() }
            net.after = { if (where == "after") hit() }
            written = { hit() }
            job = launch { service().pair(server, "Phone", ask) }
            job.join()
            val renamed = records.dev(server) == "d-new"
            if (renamed) saved++
            assertEquals(if (renamed) listOf("decided", "recheck", "reconnect") else emptyList(), path.take(), "$where $cut")
            assertFalse(service().state(server).running, "$where $cut")
        }
        assertTrue(saved in 2..25, "some runs were cut off before the name was saved, some behind it: $saved")
        // and what was cut off can be run again
        strike = {}; net.before = {}; net.after = {}; written = {}
        service().paired()
    }

    /** Every answer in turn gets lost on its way back; the device ends up paired, or nothing here says that it is. */
    @Test
    fun aLostAnswerNeverSeparatesTheNameFromTheWord() = runTest {
        for (lost in 1..6) for (twice in listOf(false, true)) {
            memory.map.clear(); keys.state = DeviceKeyState.Missing; net.devices.clear(); net.devices += oldPhone; net.sent.clear()
            path.take(); replaces = false
            var answer = false
            net.answer = { n, _ -> if (n == lost || (twice && n == lost + 1)) "".also { answer = true } else null }
            val end = service().pair(server, "Phone", ask)
            if (end is PairEnd.Paired) {
                assertEquals(listOf("decided", "recheck", "reconnect"), path.take(), "$lost $twice")
                assertEquals(end.record, records.paired(server, keys.state))
            } else {
                assertTrue(answer, "$end")
                assertEquals("install-1", records.dev(server))
                assertEquals(emptyList(), path.take(), "$lost $twice")
            }
        }
    }

    @Test
    fun anEndThatSavesNothingTellsNothing() = runTest {
        val s = service()
        compared = null
        assertEquals(PairEnd.Cancelled, s.pair(server, "Phone", ask))
        compared = ComparedWith.DEVICE
        memory.failWrites = true
        assertEquals(PairEnd.NotSaved, s.pair(server, "Phone", ask))
        memory.failWrites = false
        net.answer = { _, _ -> net.end("refused not-set-up") }
        assertIs<PairEnd.Stopped>(s.pair(server, "Phone", ask))
        assertTrue(path.calls.isEmpty())
    }

    @Test
    fun theOldPairingThatStaysIsNoNewOne() = runTest {
        val s = service()
        val old = s.paired()
        path.take()
        net.answer = { _, _ -> net.end("refused not-set-up") }
        assertIs<PairEnd.Stopped>(s.pair(server, "Phone", ask))
        assertEquals(old, records.paired(server, keys.state))
        assertTrue(path.calls.isEmpty(), "a refusal of it is lifted only by the user")
    }

    /** What cannot be read as a pairing begins, or as it ends, says nothing about whether it saved one. */
    @Test
    fun whatCannotBeReadForAMomentMakesNoPairingNewOrOld() = runTest {
        val s = service()
        s.paired()
        path.take()
        val key = keys.state
        for (fail in listOf<() -> Unit>({ keys.state = DeviceKeyState.Failed(KeyFail.KEYSTORE) }, { savedSsh = null })) {
            compared = null
            strike = { keys.state = key; savedSsh = "SHA256:one" }
            fail()
            if (savedSsh != null) assertEquals(PairEnd.Cancelled, service().pair(server, "Phone", ask)) else assertEquals(PairEnd.NoSshKey, service().pair(server, "Phone", ask))
            keys.state = key; savedSsh = "SHA256:one"
            assertTrue(path.calls.isEmpty(), "the old one is no new one")
            strike = {}; compared = ComparedWith.CONSOLE
            written = { written = {}; fail() }
            assertIs<PairEnd.Paired>(service().pair(server, "Phone", ask))
            assertEquals(listOf("decided", "recheck", "reconnect"), path.take(), "a new one is told")
            keys.state = key; savedSsh = "SHA256:one"
        }
    }

    @Test
    fun forgottenWhileAQuestionIsOpenNothingGoesToTheServer() = runTest {
        net.devices += oldPhone
        val s = service()
        strike = { if (it == "replaces") s.forget(server) }
        assertEquals(PairEnd.Overtaken(sent = false), s.pair(server, "Phone", ask))
        assertEquals(listOf(oldPhone), net.devices.toList())
        assertEquals(listOf("recheck"), path.take())
    }

    @Test
    fun switchingOffDuringThePairingWins() = runTest {
        val s = service()
        s.paired()
        path.take()
        net.after = { if (net.sent.last() == "pair") { net.after = {}; assertEquals(NetSaved.DONE, s.setOn(server, false)) } }
        assertEquals(PairEnd.Overtaken(sent = true), s.pair(server, "Phone", ask))
        assertFalse(s.state(server).record!!.on)
        assertEquals(listOf("recheck"), path.take())
        net.after = { net.after = {}; assertTrue(s.forget(server)) }
        assertEquals(PairEnd.Overtaken(sent = true), s.pair(server, "Phone", ask))
        assertEquals(NetPaired.NO, s.state(server).paired)
    }

    /** Forgotten in the moment between the writing and the word: the pairing is gone, but the new name stays. */
    @Test
    fun aNameIsToldAlsoWhenItsPairingIsForgottenAtOnce() = runTest {
        net.devices += oldPhone
        replaces = false
        written = { written = {}; records.forget(server) }
        service().pair(server, "Phone", ask)
        assertEquals("d-new", records.dev(server))
        assertEquals(listOf("recheck", "reconnect"), path.take(), "and nothing is lifted for a pairing that is no more")
    }

    @Test
    fun onePairingAtATimeAlsoOverTwoServices() = runTest {
        val gate = CompletableDeferred<Unit>()
        strike = { gate.await() }
        val first = async { service().pair(server, "Phone", ask) }
        testScheduler.runCurrent()
        val other = service()
        assertTrue(other.state(server).running)
        assertFalse(other.state("another").running)
        assertEquals(PairEnd.AlreadyRunning, other.pair(server, "Phone", ask))
        assertTrue(other.state(server).running, "the refused one ends nothing")
        assertEquals(1, asked.size)
        gate.complete(Unit)
        assertIs<PairEnd.Paired>(first.await())
        assertEquals(listOf("decided", "recheck", "reconnect"), path.take())
        assertFalse(other.state(server).running)
        other.paired()
    }

    // ---- the comparison -----------------------------------------------------------------------------------------------------

    @Test
    fun theComparisonIsAskedForOncePerKey() = runTest {
        val s = service()
        s.paired(); s.paired()
        assertEquals(listOf("compared SHA256:one"), asked.toList())
        savedSsh = "SHA256:two"; net.hostKey = "SHA256:two"
        s.paired()
        assertEquals(listOf("compared SHA256:one", "compared SHA256:two"), asked.toList())
        s.compared(server, "SHA256:two", ComparedWith.DEVICE)
        assertEquals(ComparedWith.DEVICE, s.paired().comparedWith)
        assertEquals(2, asked.size)
    }

    @Test
    fun withoutTheComparisonNoCommandGoes() = runTest {
        val s = service()
        val line = oldPhone
        suspend fun all() = listOf(s.devices(server), s.serverOn(server, "10.0.0.1:1", NetAnswer.UNKNOWN), s.serverOff(server), s.revoke(server, line), s.reset(server))
        assertEquals(List(5) { null }, all())
        s.compared(server, "SHA256:other", ComparedWith.CONSOLE)
        assertEquals(List(5) { null }, all(), "a word about another key")
        val other = service()
        other.compared("another", "SHA256:one", ComparedWith.CONSOLE)
        assertNull(other.devices(server), "a word about another server")
        assertTrue(net.sent.isEmpty())
        s.compared(server, "SHA256:one", ComparedWith.CONSOLE)
        assertEquals(NetResult.LISTED, s.devices(server)!!.list.result)
        savedSsh = null
        assertNull(s.devices(server))
        savedSsh = "SHA256:two"
        assertNull(s.devices(server))
    }

    @Test
    fun aPairedServerNeedsNoOtherComparison() = runTest {
        service().paired()
        val s = service() // the app was started again
        assertEquals(PairingCheck.HOLDS, s.devices(server)!!.check)
        s.forget(server)
        assertNull(s.devices(server))
    }

    @Test
    fun forgettingForgetsTheComparisonToo() = runTest {
        val s = service()
        s.paired()
        s.forget(server)
        assertNull(s.devices(server))
    }

    @Test
    fun theCommandsAreThoseOfTheContract() = runTest {
        val s = service()
        s.compared(server, "SHA256:one", ComparedWith.CONSOLE)
        val seen = s.devices(server)!!.list
        net.sent.clear()
        net.answer = { _, cmd ->
            when (cmd.substringBefore(' ')) {
                "on" -> net.end("on", "CRD_NET_PIN ${net.pin}", "CRD_NET_ADDR ${net.addr}")
                "off" -> net.end("off")
                "reset" -> net.end("reset")
                else -> null
            }
        }
        val on = s.serverOn(server, net.addr, seen)!!
        assertEquals(NetResult.ON to NetResult.LISTED, on.answer.result to on.now?.result)
        assertEquals(NetResult.OFF, s.serverOff(server)!!.answer.result)
        assertEquals(NetResult.GONE, s.revoke(server, oldPhone)!!.answer.result)
        assertEquals(NetResult.RESET, s.reset(server)!!.answer.result)
        assertEquals(listOf("on ${net.addr} '-'", "list", "off", "revoke install-1 ${oldPhone.pin}", "reset"), net.sent.toList())
    }

    // ---- the switch and forgetting ------------------------------------------------------------------------------------------

    @Test
    fun theSwitchIsToldAfterItIsSaved() = runTest {
        val s = service()
        assertEquals(NetSaved.NOT_PAIRED, s.setOn(server, true))
        s.paired()
        path.take()
        assertEquals(NetSaved.DONE, s.setOn(server, false))
        assertEquals(listOf("install-1 off"), path.names.toList())
        assertEquals(listOf("recheck"), path.take())
        assertEquals(NetSaved.DONE, s.setOn(server, true))
        assertEquals(listOf("install-1 off", "install-1 on", "install-1 on"), path.names.toList(), "the word first, then the switch")
        assertEquals(listOf("decided", "recheck", "reconnect"), path.take(), "and it is tried at once")
    }

    @Test
    fun whatIsReportedAsNotSavedIsNotOn() = runTest {
        val s = service()
        s.paired()
        s.setOn(server, false)
        path.refusesDecision = true
        assertEquals(NetSaved.NOT_SAVED, s.setOn(server, true))
        assertFalse(s.state(server).record!!.on)
        path.refusesDecision = false
        memory.failWrites = true
        assertEquals(NetSaved.NOT_SAVED, s.setOn(server, true))
        assertFalse(s.state(server).record!!.on)
        memory.failWrites = false
        assertEquals(NetSaved.DONE, s.setOn(server, true))
        assertTrue(s.state(server).record!!.on)
        path.take()
        memory.failWrites = true // on already: only the word is new
        assertEquals(NetSaved.DONE, s.setOn(server, true))
        assertEquals(listOf("decided", "recheck", "reconnect"), path.take())
    }

    /** The word is on its way to the disk when the user changes their mind. */
    @Test
    fun switchingOnNeverBeatsALaterWord() = runTest {
        val s = service()
        for (wasOn in listOf(false, true)) for (forgets in listOf(false, true)) {
            s.paired()
            s.setOn(server, wasOn)
            path.take()
            onDecided = { onDecided = {}; if (forgets) s.forget(server) else assertEquals(NetSaved.DONE, s.setOn(server, false)) }
            assertEquals(NetSaved.OVERTAKEN, s.setOn(server, true), "$wasOn $forgets")
            assertEquals(if (forgets) null else false, s.state(server).record?.on, "$wasOn $forgets")
            assertEquals(listOf("decided", "recheck"), path.take(), "only the later one tells")
        }
    }

    /** The pairing stops counting while it is switched on, and no user did that: nobody "switched it off meanwhile". */
    @Test
    fun aPairingThatLapsesWhileItIsSwitchedOnIsNotCalledOvertaken() = runTest {
        val s = service()
        for ((ssh, want) in listOf("SHA256:two" to NetSaved.NOT_PAIRED, null to NetSaved.UNCHECKED)) {
            s.paired()
            s.setOn(server, false)
            path.take()
            onDecided = { onDecided = {}; savedSsh = ssh }
            assertEquals(want, s.setOn(server, true))
            assertEquals(listOf("decided", "recheck"), path.take())
            savedSsh = "SHA256:one"
            assertFalse(s.state(server).record!!.on)
        }
    }

    /** Also when the later word comes before the key was read. */
    @Test
    fun theLaterWordCountsFromTheVeryBeginning() = runTest {
        val s = service()
        s.paired()
        val slow = object : DeviceKeys by keys {
            override fun read(): DeviceKeyState { records.setOn(server, keys.state, false); return keys.state }
        }
        val other = NetPairingService(slow, records, { savedSsh }, net, path, io = UnconfinedTestDispatcher(testScheduler), log = {})
        assertEquals(NetSaved.OVERTAKEN, other.setOn(server, true))
        assertFalse(s.state(server).record!!.on)
    }

    @Test
    fun theLastWordWinsInBothOrders() = runBlocking {
        val s = NetPairingService(keys, records, { savedSsh }, net, path, log = {})
        s.paired()
        repeat(50) { n ->
            for (last in listOf(false, true)) {
                s.setOn(server, last)
                s.setOn(server, !last)
                val halfway = CompletableDeferred<Unit>()
                onDecided = { halfway.complete(Unit); delay(6) }
                written = { halfway.complete(Unit); Thread.sleep(6) }
                val first = launch(Dispatchers.Default) { s.setOn(server, !last) }
                halfway.await() // switching on is saving the decision, switching off is saving the switch
                val end = s.setOn(server, last)
                first.join()
                assertEquals(NetSaved.DONE, end)
                assertEquals(last, s.state(server).record!!.on, "$n")
            }
        }
    }

    @Test
    fun switchingOnWhatDoesNotCountLiftsNoRefusal() = runTest {
        val s = service()
        assertEquals(NetSaved.NOT_PAIRED, s.setOn(server, true))
        assertEquals(NetSaved.NOT_PAIRED, s.setOn(server, false))
        s.paired()
        s.setOn(server, false)
        path.take()
        val key = keys.state
        keys.state = DeviceKeyState.Failed(KeyFail.KEYSTORE)
        assertEquals(NetSaved.UNCHECKED, s.setOn(server, true))
        keys.state = key
        savedSsh = null
        assertEquals(NetSaved.UNCHECKED, s.setOn(server, true))
        savedSsh = "SHA256:two"
        assertEquals(NetSaved.NOT_PAIRED, s.setOn(server, true), "lapsed")
        assertFalse("decided" in path.take())
        savedSsh = "SHA256:one"
        assertFalse(s.state(server).record!!.on)
    }

    /** Only a pairing whose comparison was confirmed makes a key. */
    @Test
    fun nothingElseMakesAKey() = runTest {
        val s = service()
        compared = null
        s.pair(server, "Phone", ask)
        s.setOn(server, true); s.setOn(server, false); s.userDecided(server); s.forget(server)
        assertNull(s.devices(server))
        s.compared(server, "SHA256:one", ComparedWith.CONSOLE)
        s.devices(server); s.revoke(server, oldPhone); s.state(server)
        net.answer = { _, _ -> net.end("reset") }
        s.reset(server)
        assertEquals(0, keys.made)
        assertEquals(DeviceKeyState.Missing, keys.state)
    }

    @Test
    fun switchingOffAsksForNoKeyAndWorksWithoutOne() = runTest {
        val s = service()
        s.paired()
        savedSsh = null
        val dead = object : DeviceKeys { // a keystore that hangs
            override fun read() = error("asked")
            override fun create() = error("asked")
            override fun replace() = error("asked")
        }
        val off = NetPairingService(dead, records, { savedSsh }, net, path, io = Dispatchers.Unconfined, log = {})
        assertEquals(NetSaved.DONE, off.setOn(server, false))
        savedSsh = "SHA256:one"
        assertFalse(s.state(server).record!!.on)
    }

    @Test
    fun aChangeThatIsNotSavedIsNotReported() = runTest {
        val s = service()
        s.paired()
        path.take()
        memory.failWrites = true
        assertEquals(NetSaved.NOT_SAVED, s.setOn(server, false))
        assertFalse(s.forget(server))
        assertTrue(s.state(server).record!!.on)
        memory.failWrites = false
        path.refusesDecision = true
        assertEquals(NetSaved.NOT_SAVED, s.setOn(server, true))
        assertFalse(s.userDecided(server))
        path.take()
        assertIs<PairEnd.Paired>(s.pair(server, "Phone", ask))
        assertEquals(listOf("decided", "recheck", "reconnect"), path.take(), "a new pairing is not the refused one")
        path.refusesDecision = false
        assertTrue(s.userDecided(server))
        assertEquals(listOf("decided", "reconnect"), path.take())
    }

    /** The screen is closed in the very moment of the writing, and even before it. */
    @Test
    fun aChangeAndItsWordAreNotCutOff() = runTest {
        val s = service()
        for ((last, change) in listOf<Pair<String, suspend () -> Unit>>(Pair("recheck") { s.setOn(server, false) }, Pair("reconnect") { s.setOn(server, true) }, Pair("recheck") { s.forget(server) })) {
            s.paired()
            path.take()
            launch {
                val self = coroutineContext.job
                written = { self.cancel() }
                change()
            }.join()
            written = {}
            assertEquals(last, path.take().lastOrNull())
        }
        path.take()
        launch { coroutineContext.job.cancel(); try { s.userDecided(server) } catch (_: CancellationException) {} }.join()
        assertEquals(listOf("decided", "reconnect"), path.take(), "and it is tried at once")
        path.refusesDecision = true
        assertFalse(s.userDecided(server))
        assertEquals(listOf("decided"), path.take(), "not saved: nothing is tried")
        path.refusesDecision = false
        s.paired()
        launch { coroutineContext.job.cancel(); try { s.forget(server) } catch (_: CancellationException) {} }.join()
        assertEquals(NetPaired.NO, s.state(server).paired)
    }

    // ---- the list -----------------------------------------------------------------------------------------------------------

    @Test
    fun aListEndsWhatItSaysIsVoid() = runTest {
        val s = service()
        s.paired()
        path.take()
        assertEquals(PairingCheck.HOLDS, s.devices(server)!!.check)
        assertTrue(path.calls.isEmpty())

        assertEquals(PairingCheck.HOLDS, s.state(server).check)

        val own = net.devices.single()
        net.devices += oldPhone
        s.revoke(server, oldPhone)
        assertTrue(path.calls.isEmpty(), "somebody else's")
        s.revoke(server, own)
        assertEquals(listOf("denied"), path.take())
        assertEquals(PairingCheck.NOT_LISTED, s.state(server).check)
        s.devices(server)!!.let { assertEquals(PairingCheck.NOT_LISTED, it.check); assertTrue(it.list.devices.isEmpty()) }
        assertEquals(listOf("denied"), path.take())
        assertNotNull(s.state(server).record, "the record is the user's to end")

        net.answer = { _, _ -> list("ab".repeat(32), net.addr) }
        assertEquals(PairingCheck.OTHER_KEY, s.devices(server)!!.check)
        assertEquals(listOf("denied"), path.take())

        net.answer = { _, _ -> "" }
        assertEquals(PairingCheck.UNKNOWN, s.devices(server)!!.check)
        assertTrue(path.calls.isEmpty())
        assertEquals(PairingCheck.OTHER_KEY, service().state(server).check, "the last thing that was known, also after the screen was made again")
        net.answer = { _, _ -> null }
        s.paired()
        assertNull(s.state(server).check, "that was the old pairing")
    }

    @Test
    fun aResetEndsThisPairingToo() = runTest {
        val s = service()
        s.paired()
        path.take()
        net.answer = { _, cmd -> if (cmd == "reset") net.end("refused busy") else null }
        s.reset(server)
        assertTrue(path.calls.isEmpty(), "not done")
        assertNull(s.state(server).check)
        net.answer = { _, cmd -> if (cmd == "reset") net.end("reset") else null }
        // the screen is closed as the answer is there
        launch { val self = coroutineContext.job; onRecheck = { self.cancel() }; s.reset(server) }.join()
        onRecheck = {}
        assertEquals(listOf("denied"), path.take())
        s.state(server).let { assertEquals(NetPaired.YES to PairingCheck.OTHER_KEY, it.paired to it.check); assertTrue(it.record!!.on) }
    }

    /** The command is given up before its answer is here; the server may have done it all the same. */
    @Test
    fun aCancelledCommandLeavesNoOldWordBehind() = runTest {
        val s = service()
        for (reset in listOf(false, true)) {
            net.isSetUp = true; net.switch = "-"
            s.paired()
            val own = net.devices.single()
            assertEquals(PairingCheck.HOLDS, s.devices(server)!!.check)
            net.after = { givenUp() }
            launch { if (reset) s.reset(server) else s.revoke(server, own) }.join()
            net.after = {}
            assertNull(s.state(server).check, "reset=$reset")
        }
        // of another device's line nothing is known to change here
        net.isSetUp = true; net.switch = "-"
        s.paired(); s.devices(server)
        net.after = { givenUp() }
        launch { s.revoke(server, oldPhone) }.join()
        net.after = {}
        assertEquals(PairingCheck.HOLDS, s.state(server).check)
    }

    private suspend fun givenUp() { currentCoroutineContext().run { job.cancel(); ensureActive() } }

    /** One server saved twice in the app: the same key of this device, two pairings. What ends one of them the other learns from its next list. */
    @Test
    fun theSameServerSavedTwiceIsOneDeviceThere() = runTest {
        val s = service()
        suspend fun pair(id: String) = assertIs<PairEnd.Paired>(s.pair(id, "Phone", ask)).record
        assertEquals(pair(server).ownPin, pair("twin").ownPin)
        val own = net.devices.single()
        assertEquals(PairingCheck.HOLDS, s.devices("twin")!!.check)
        s.revoke(server, own)
        assertEquals(PairingCheck.NOT_LISTED, s.state(server).check)
        assertEquals(PairingCheck.HOLDS, s.state("twin").check, "not yet")
        assertEquals(PairingCheck.NOT_LISTED, s.devices("twin")!!.check)
        assertNotNull(s.state("twin").record)
        s.forget(server)
        assertEquals(NetPaired.YES, s.state("twin").paired, "forgetting one leaves the other")
    }

    /** Another window pairs again while the command is on its way: which of them the server did last, only a list tells. */
    @Test
    fun aPairingMadeDuringTheCommandIsNotEndedByIt() = runTest {
        val s = service()
        s.paired()
        val own = net.devices.single()
        net.before = { if (net.sent.last().startsWith("revoke")) { net.before = {}; s.paired(); path.take() } }
        s.revoke(server, own)
        assertTrue(path.calls.isEmpty())
        assertNull(s.state(server).check)
        assertEquals(PairingCheck.NOT_LISTED, s.devices(server)!!.check)
    }

    /** The answer is lost twice; the list that comes with the unknown outcome tells what became of the pairing. */
    @Test
    fun aLostAnswerIsJudgedByTheListReadAfterIt() = runTest {
        val s = service()
        val other = list("ab".repeat(32), net.addr)
        val noKey = net.end("listed", "CRD_NET_PIN -", "CRD_NET_ADDR ${net.addr}", "CRD_NET_SWITCH -", "CRD_NET_ENTRY closed server.key", "CRD_NET_FILES dir=ok on=ok off=absent crd-off=absent key=missing devices=ok")
        for ((what, reset, listed, want) in listOf(
            Lost("revoked", false, { list(net.pin, net.addr, oldPhone) }, PairingCheck.NOT_LISTED),
            Lost("reset, another key", true, { other }, PairingCheck.OTHER_KEY),
            Lost("reset, no key", true, { noKey }, PairingCheck.OTHER_KEY),
            Lost("still there", false, { list(net.pin, net.addr, it) }, null),
            Lost("no list", true, { "" }, null),
        )) {
            net.answer = { _, _ -> null }
            s.paired()
            val own = net.devices.single()
            assertEquals(PairingCheck.HOLDS, s.devices(server)!!.check)
            path.take()
            net.answer = { _, cmd -> if (cmd == "list") listed(own) else "" }
            val end = if (reset) s.reset(server) else s.revoke(server, own)
            assertEquals(NetResult.UNKNOWN, end!!.answer.result, what)
            assertEquals(want, s.state(server).check, what)
            assertEquals(if (want == null) emptyList() else listOf("denied"), path.take(), what)
        }
    }

    private data class Lost(val what: String, val reset: Boolean, val listed: (NetDevice) -> String, val want: PairingCheck?)

    /** An old list is on the screen, with this key under the name it had then: the server finds nothing to remove. */
    @Test
    fun aStaleLineOfThisKeyEndsNothing() = runTest {
        val s = service()
        s.paired()
        s.devices(server)
        path.take()
        assertEquals(NetResult.GONE, s.revoke(server, net.devices.single().copy(dev = "d-before"))!!.answer.result)
        assertTrue(path.calls.isEmpty())
        assertEquals(PairingCheck.HOLDS, s.state(server).check)
    }

    @Test
    fun theServersEntryIsSwitchedWithoutTheKey() = runTest {
        val dead = object : DeviceKeys { // a keystore that hangs
            override fun read() = error("asked")
            override fun create() = error("asked")
            override fun replace() = error("asked")
        }
        val s = NetPairingService(dead, records, { savedSsh }, net, path, io = UnconfinedTestDispatcher(testScheduler), log = {})
        s.compared(server, "SHA256:one", ComparedWith.CONSOLE)
        net.answer = { _, cmd -> if (cmd == "off") net.end("off") else if (cmd == "list") null else net.end("on", "CRD_NET_PIN ${net.pin}", "CRD_NET_ADDR ${net.addr}") }
        assertEquals(NetResult.OFF, s.serverOff(server)!!.answer.result)
        val seen = NetAdmin(ComparedSsh(server, "SHA256:one", ComparedWith.CONSOLE, 1), { savedSsh }, net).list()
        assertEquals(NetResult.ON, s.serverOn(server, net.addr, seen)!!.answer.result)
    }

    /** The next list would find no change any more. */
    @Test
    fun whatAListChangesIsToldAlsoWhenTheScreenIsClosed() = runTest {
        val s = service()
        s.paired()
        path.take()
        val own = net.devices.single()
        net.answer = { _, _ -> list(net.pin, "10.0.0.9:8443", own) }
        launch { val self = coroutineContext.job; written = { self.cancel() }; s.devices(server) }.join()
        written = {}
        assertEquals("10.0.0.9:8443", s.state(server).record!!.addr)
        assertEquals(listOf("recheck"), path.take())
        net.answer = { _, _ -> list(net.pin, net.addr) }
        launch { val self = coroutineContext.job; onLog = { self.cancel() }; s.devices(server) }.join()
        onLog = {}
        assertEquals(listOf("denied"), path.take())
    }

    private fun list(pin: String, addr: String, vararg devices: NetDevice) = net.end(
        "listed", "CRD_NET_PIN $pin", "CRD_NET_ADDR $addr", *devices.map { "CRD_NET_DEVICE ${it.pin} ${it.dev} ${it.added} ${it.name}" }.toTypedArray(),
        "CRD_NET_SWITCH -", "CRD_NET_ENTRY ready", "CRD_NET_FILES dir=ok on=ok off=absent crd-off=absent key=ok devices=ok",
    )

    @Test
    fun anotherAddressIsTakenOverAndTold() = runTest {
        val s = service()
        s.paired()
        path.take()
        net.answer = { _, _ -> list(net.pin, "10.0.0.9:8443", net.devices.single()) }
        memory.failWrites = true
        s.devices(server)!!.let { assertEquals(PairingCheck.UNKNOWN to NetResult.LISTED, it.check to it.list.result) }
        assertTrue(path.calls.isEmpty())
        memory.failWrites = false
        assertEquals(PairingCheck.HOLDS, s.devices(server)!!.check)
        assertEquals("10.0.0.9:8443", s.state(server).record!!.addr)
        assertEquals(listOf("recheck"), path.take())
        s.devices(server)
        assertTrue(path.calls.isEmpty(), "told once")
    }

    /** A list that was asked for before a command, or while one was running, must not end the pairing that came of it. */
    @Test
    fun aListThatCrossedACommandSaysNothing() = runTest {
        val s = service()
        s.paired()
        s.devices(server)
        path.take()
        val none = list(net.pin, net.addr)
        // the command begins and ends while the list is on its way
        net.answer = { _, cmd -> if (cmd == "list") none else null }
        net.before = { if (net.sent.last() == "list") { net.before = {}; s.revoke(server, oldPhone) } }
        assertEquals(PairingCheck.UNKNOWN, s.devices(server)!!.check)
        // it begins before and ends behind the list
        val gate = CompletableDeferred<Unit>()
        net.before = { if (net.sent.last().startsWith("revoke")) gate.await() }
        val slow = async { s.revoke(server, oldPhone) }
        testScheduler.runCurrent()
        assertEquals(PairingCheck.UNKNOWN, service().devices(server)!!.check, "also in another service")
        gate.complete(Unit)
        slow.await()
        assertTrue(path.calls.isEmpty())
        assertEquals(PairingCheck.HOLDS, s.state(server).check, "nor does it change what was said before")
        // cancelled commands do not count as running for ever
        val hangs = CompletableDeferred<Unit>()
        net.before = { if (net.sent.last().startsWith("revoke")) hangs.await() }
        launch { s.revoke(server, oldPhone) }.also { testScheduler.runCurrent(); it.cancel(); it.join() }
        assertEquals(PairingCheck.NOT_LISTED, s.devices(server)!!.check)
    }

    @Test
    fun aListReadDuringAPairingSaysNothing() = runTest {
        val s = service()
        s.paired()
        path.take()
        net.devices.clear()
        net.devices += oldPhone // the pairing below asks about it, and meanwhile another window reads the list
        var check: PairingCheck? = null
        strike = { if (it == "replaces") check = s.devices(server)!!.check }
        s.paired()
        assertEquals(PairingCheck.UNKNOWN, check)
        assertEquals(listOf("decided", "recheck", "reconnect"), path.take())
    }

    // ---- state, threads, texts ----------------------------------------------------------------------------------------------

    @Test
    fun theStateTellsTheCasesApart() = runTest {
        val s = service()
        suspend fun now() = s.state(server).let { it.paired to (it.record != null) }
        assertEquals(NetPairingState(NetPaired.NO, null, "SHA256:one", false, null), s.state(server))
        assertEquals(0, keys.made, "looking makes no key")
        val record = s.paired()
        assertEquals(NetPairingState(NetPaired.YES, record, "SHA256:one", false, null, ownPin()), s.state(server))
        val key = keys.state
        savedSsh = null
        assertEquals(NetPairingState(NetPaired.UNCHECKED, null, null, false, null, ownPin()), s.state(server))
        savedSsh = "SHA256:two"
        assertEquals(NetPaired.LAPSED to false, now())
        savedSsh = "SHA256:one"
        keys.state = DeviceKeyState.Failed(KeyFail.KEYSTORE)
        assertEquals(NetPaired.UNCHECKED to false, now())
        keys.state = DeviceKeyState.Missing
        assertEquals(NetPaired.LAPSED to false, now())
        keys.state = DeviceKeyState.Unsupported
        assertEquals(NetPaired.UNSUPPORTED to false, now())
        keys.state = key
        assertEquals(NetPaired.YES to true, now())
        path.states.value = NetPathState(null, NetPathWhy.WAITS, 7)
        assertEquals(path.states.value, s.path(server).value)
    }

    @Test
    fun nothingBlocksTheCallersThread() {
        val main = Executors.newSingleThreadExecutor { Thread(it, "the-main-thread") }.asCoroutineDispatcher()
        fun off() = check(!Thread.currentThread().name.startsWith("the-main-thread")) { "on the main thread" }
        val seen = HashSet<String>()
        fun mark(what: String) { off(); synchronized(seen) { seen += what } }
        val store = object : KeyValueStore by memory {
            override fun getString(key: String, default: String): String { mark("read"); return memory.getString(key, default) }
            override fun putStringOrThrow(key: String, value: String) { mark("write"); memory.putStringOrThrow(key, value) }
        }
        val slow = object : DeviceKeys {
            override fun read(): DeviceKeyState { mark("key"); return keys.read() }
            override fun create(): DeviceKeyState { mark("create"); return keys.create() }
            override fun replace(): DeviceKeyState { mark("key"); return keys.replace() }
        }
        val ssh = { _: String -> mark("ssh"); savedSsh }
        val told = object : NetPathControl by path {
            override suspend fun recheck(serverId: String, denied: Boolean) = mark("recheck")
            override suspend fun reconnect(serverId: String) = mark("reconnect")
            override suspend fun userDecided(serverId: String) = mark("decided")
        }
        val s = NetPairingService(slow, PairingStore(store, "install-1", ssh), ssh, net, told, log = {})
        try {
            runBlocking(main) {
                s.state(server); s.pair(server, "Phone", ask); s.devices(server); s.setOn(server, false); s.setOn(server, true)
                s.userDecided(server); s.revoke(server, oldPhone); s.forget(server); s.serverOff(server)
            }
        } finally {
            main.close()
        }
        assertEquals(setOf("read", "write", "key", "create", "ssh", "recheck", "reconnect", "decided"), seen)
    }

    @Test
    fun theLogNamesNoKeyAddressOrDevice() = runTest {
        val s = service()
        net.devices += oldPhone
        s.paired()
        s.setOn(server, false); s.setOn(server, true)
        s.revoke(server, NetDevice(ownPin(), "install-1", 1, "x"))
        s.devices(server)
        net.answer = { _, _ -> net.end("refused dev-taken", "CRD_NET_DEVICE ${oldPhone.pin} other 5 Old phone") }
        s.pair(server, "Phone", ask)
        memory.failWrites = true
        s.setOn(server, false)
        memory.failWrites = false
        s.forget(server)
        assertEquals(
            listOf(
                "CRP srv net pairing ended: Paired", "CRP srv net switched off: DONE", "CRP srv net switched on: DONE", "CRP srv net list says NOT_LISTED",
                "CRP srv net pairing ended: Stopped REFUSED DEV_TAKEN", "CRP srv net change not saved", "CRP srv net forgotten",
            ),
            logged.toList(),
        )
        keys.state = DeviceKeyState.Unsupported
        s.pair(server, "Phone", ask)
        assertEquals("CRP srv net pairing ended: NoKey", logged.last())
    }
}

class HeldDeviceKeysTest {
    private val keys = MemoryKeys()
    private var reads = 0
    private val held = HeldDeviceKeys(object : DeviceKeys by keys {
        override fun read(): DeviceKeyState { reads++; return keys.read() }
    })

    @Test
    fun onlyAUsableKeyIsKept() {
        assertEquals(DeviceKeyState.Missing, held.read())
        keys.state = DeviceKeyState.Failed(KeyFail.KEYSTORE)
        assertEquals(keys.state, held.read())
        val key = newKey()
        keys.state = key
        assertSame(key, held.read())
        keys.state = DeviceKeyState.Failed(KeyFail.KEYSTORE)
        assertSame(key, held.read())
        assertEquals(3, reads)
    }

    /** The user deleted the key, or found its file open to others, and pairs again: the one in memory must not live on. */
    @Test
    fun aPairingLooksAtTheRealKey() {
        val first = held.create()
        assertSame(first, held.create(), "one that is there is never replaced")
        assertEquals(1, keys.made)
        keys.state = DeviceKeyState.Failed(KeyFail.RIGHTS)
        assertSame(first, held.read(), "a connection keeps what it has")
        assertEquals(keys.state, held.create())
        assertEquals(keys.state, held.read())
        keys.state = DeviceKeyState.Missing
        val second = held.create()
        assertTrue(second !== first)
        assertSame(second, held.read())
    }

    /** Another place would end every pairing of the device. */
    @Test
    fun theKeyOfTheDesktopStaysWhereItIs() {
        val home = Path.of(System.getProperty("user.home"))
        assertNotEquals(assertNotNull(System.getProperty("clauderemote.live.home"), "the sandbox of the build"), home.toString())
        val file = home.resolve(".claude-remote").resolve("net-device.key")
        assertEquals(DeviceKeyState.Missing, netDeviceKeys().read())
        Files.createDirectories(file.parent)
        Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))) // no key: nothing is kept
        try {
            assertEquals(DeviceKeyState.Failed(KeyFail.CONTENT), netDeviceKeys().read())
        } finally {
            Files.delete(file)
        }
    }

    @Test
    fun aReplacedKeyIsNotKept() {
        val old = held.create()
        assertSame(old, held.read())
        val new = held.replace()
        assertTrue(new !== old)
        assertSame(new, held.read())
        assertEquals(0, reads)
        val fails = object : DeviceKeys by keys { override fun replace() = DeviceKeyState.Failed(KeyFail.IO) }
        val h = HeldDeviceKeys(fails)
        h.create()
        h.replace()
        keys.state = DeviceKeyState.Missing
        assertEquals(DeviceKeyState.Missing, h.read(), "whether the old one is still there has to be looked up")
    }
}
