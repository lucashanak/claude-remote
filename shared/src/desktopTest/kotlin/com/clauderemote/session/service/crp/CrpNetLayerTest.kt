package com.clauderemote.session.service.crp

import com.clauderemote.connection.ChannelOpen
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecLease
import com.clauderemote.session.service.LinkState
import com.clauderemote.session.service.crp.carrier.NetVectors
import com.clauderemote.session.service.crp.carrier.TestIdentity
import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.codec.CrpCodec
import com.clauderemote.session.service.crp.codec.CrpDecoder
import com.clauderemote.session.service.crp.codec.CrpDir
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpCause
import com.clauderemote.session.service.crp.conn.CrpConnection
import com.clauderemote.session.service.crp.conn.CrpIds
import com.clauderemote.session.service.crp.conn.CrpPipe
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.conn.CrpTransport
import com.clauderemote.session.service.crp.input.InputFence
import com.clauderemote.session.service.crp.layer.CrpAttach
import com.clauderemote.session.service.crp.layer.CrpLayer
import com.clauderemote.session.service.crp.layer.CrpNet
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crp.pair.ComparedWith
import com.clauderemote.session.service.crp.pair.DeviceKeyState
import com.clauderemote.session.service.crp.pair.DeviceKeys
import com.clauderemote.session.service.crp.pair.MemoryStore
import com.clauderemote.session.service.crp.pair.PairingRecord
import com.clauderemote.session.service.crp.path.CrpPath
import com.clauderemote.session.service.crp.path.NetPathWhy
import com.clauderemote.session.service.crp.path.pairing
import com.clauderemote.util.Stopwatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import com.clauderemote.session.service.crp.codec.CrpSee
import com.clauderemote.session.service.crp.input.InOutcome
import com.clauderemote.session.service.term.CrdTermLink
import com.clauderemote.session.service.term.CrdTermSink
import com.clauderemote.session.service.term.TermNotice
import com.clauderemote.session.service.term.TermPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The direct path in a [CrpLayer]: when it is taken, what ends it, and that nothing of it ever counts against crd over SSH. */
@OptIn(ExperimentalCoroutinesApi::class)
class CrpNetLayerTest {
    @BeforeTest fun fresh() { CrpProcessState.resetForTest(); ChannelOpen.resetForTest() }
    @AfterTest fun clean() { CrpProcessState.resetForTest(); ChannelOpen.resetForTest() }

    /** One end of a way to the daemon. It says its magic by itself and WELCOME after each HELLO, unless told otherwise. */
    private class Side(private val magicFirst: Boolean, private val reachable: () -> Boolean = { true }) : CrpTransport {
        val pipes = ArrayList<End>()
        var fails = false
        var failure: () -> Exception = { IOException("nobody there") }
        /** When somebody tried to open it. */
        val asks = ArrayList<Long>()
        var clock: () -> Long = { 0 }
        var welcomes = true
        var feats = FEATS
        var held: CompletableDeferred<Unit>? = null
        var asked = 0
        val hellos: List<JsonObject> get() = pipes.mapNotNull { it.hello }
        val last: End get() = pipes.last()

        override suspend fun awaitReleased(onHeld: () -> Unit) { asked++; held?.let { onHeld(); it.await() } }

        override suspend fun open(): CrpPipe {
            asks += clock()
            if (fails || !reachable()) throw failure()
            return End().also { pipes += it }
        }

        inner class End : CrpPipe {
            private val toClient = Channel<ByteArray?>(Channel.UNLIMITED)
            private val decoder = CrpDecoder(CrpDir.C2S)
            val sent = ArrayList<CrpFrame>()
            var hello: JsonObject? = null
            var closed = false

            init { if (magicFirst) toClient.trySend(Crp.MAGIC) }

            override suspend fun read(): ByteArray? = if (closed) null else toClient.receive()

            override suspend fun write(bytes: ByteArray) {
                if (closed) throw IOException("closed")
                for (f in decoder.feed(bytes)) {
                    sent += f
                    if (f.type == CrpType.PING) say(CrpCodec.encode(CrpType.PONG, f.header))
                    if (f.type != CrpType.HELLO) continue
                    hello = f.header
                    if (welcomes) welcomeBytes(feats).let { say(if (magicFirst) it.copyOfRange(Crp.MAGIC.size, it.size) else it) }
                }
            }

            override fun exitStatus(): Int? = if (magicFirst) null else 0
            override fun close() { if (!closed) { closed = true; toClient.trySend(null) } }

            fun say(b: ByteArray?) { toClient.trySend(b) }
            fun bye(code: String, retryMs: Long? = null) =
                say(CrpCodec.encode(CrpType.BYE, buildJsonObject { put("code", code); if (retryMs != null) put("retryMs", retryMs) }))
        }
    }

    private inner class World(private val test: TestScope, net: Boolean = true, paired: Boolean = true, sshUp: Boolean = true, var window: Boolean = true,
                              private val ev: com.clauderemote.session.service.crp.ev.CrpEvSource? = null) {
        val trace = SshTrace(test)
        val ssh = Side(magicFirst = false) { trace.link.value is LinkState.Up }
        val direct = Side(magicFirst = true)
        val store = MemoryStore()
        var sshKey: String? = "SHA256:one"
        val keys = object : DeviceKeys {
            override fun read(): DeviceKeyState = DeviceKeyState.Ready(TestIdentity(), NetVectors.device1.pin)
            override fun create() = read()
            override fun replace() = read()
        }
        /** How often the SSH key was asked for: once per look at the pairing. */
        var looks = 0
        val net = CrpNet(store, INSTALL, keys) { looks++; sshKey }
        val log = ArrayList<String>()
        val s = "srv-1"
        val clock = { test.testScheduler.currentTime }

        fun record(dev: String = "d-phone", on: Boolean = true, at: Long = 1) =
            PairingRecord(s, "SHA256:one", NetVectors.server1.pin, "127.0.0.1:1", dev, NetVectors.device1.pin, on, ComparedWith.CONSOLE, at)
        fun save(r: PairingRecord) = assertTrue(net.records.save(r, net.records.changes(s)))

        fun newLayer() = CrpLayer(
            parent = test.backgroundScope, manager = trace.manager, lease = { _: String -> error("no lease") as ExecLease },
            crdOn = { trace.flags.value.crd }, crdFlow = { trace.flags }, log = { log += it }, windowReadable = { window },
            transportOf = { _, x -> srv = x; ssh }, queuedBytes = { Long.MAX_VALUE }, io = StandardTestDispatcher(test.testScheduler),
            evFactory = { ev }, txFactory = { null }, carrierOf = { _, _ -> direct },
        ).also { it.attach(CrpAttach(trace.store, INSTALL, clock, "1", net)) }

        /** Of the last layer. */
        lateinit var srv: CrpLayer.Srv
        var layer: CrpLayer
        val conn: CrpConnection get() = layer.connection(s)!!
        val policy get() = CrpProcessState.path(s, true)
        val up: CrpPath? get() = if (conn.state.value !is CrpState.Up) null else if (conn.direct) CrpPath.DIRECT else CrpPath.SSH

        init {
            direct.clock = clock
            InputFence.clock = Stopwatch(clock, clock)
            flag(net)
            if (ev != null) trace.flags.value = trace.flags.value.copy(crdEv = true)
            if (paired) save(record())
            trace.link.value = if (sshUp) LinkState.Up("test") else LinkState.Down
            layer = newLayer()
        }

        fun flag(on: Boolean) { trace.flags.value = trace.flags.value.copy(crdNet = on) }
        fun pass(ms: Long = 0) { test.runCurrent(); if (ms > 0) { test.advanceTimeBy(ms); test.runCurrent() } }
        fun start() { layer.ensure(s); pass() }
        fun strikes() = CrpProcessState.policy(s).strikes(clock())
    }

    // ---- without the switch or a pairing ----

    /** The trace was written before there was a direct path. */
    @Test fun withoutTheFlagOrAPairingTheWayOverSshIsTheOneOfBefore() {
        for ((flag, paired) in listOf(false to true, true to false, false to false)) {
            CrpProcessState.resetForTest()
            runTest {
                val w = World(this, net = false, paired = false)
                val got = SshTrace(this).run { env ->
                    // the name stays the one of the install, so that the bytes can be compared
                    if (paired) assertTrue(w.net.records.save(w.record(dev = env.install), w.net.records.changes(env.server)))
                    env.flags.value = env.flags.value.copy(crdNet = flag)
                    env.layer().also { it.attach(CrpAttach(env.store, env.install, { testScheduler.currentTime }, "1.0.600", w.net)) }
                }
                assertEquals(CrpSshTraceTest.EXPECTED, got.joinToString("\n"), "flag=$flag paired=$paired")
            }
        }
    }

    @Test fun theFlagAloneOpensNothingDirectlyAndNeitherDoesAPairingAlone() = runTest {
        for ((flag, paired) in listOf(false to true, true to false)) {
            CrpProcessState.resetForTest()
            val w = World(this, net = flag, paired = paired)
            w.start()
            assertEquals(CrpPath.SSH, w.up)
            assertEquals(0, w.direct.pipes.size)
            assertFalse(w.log.any { "path=" in it }, "${w.log}")
            w.layer.close()
        }
    }

    /** Even while it waits for SSH: nothing about the direct path makes it look again. */
    @Test fun withoutTheFlagOrAPairingTheWaitForSshIsNotDisturbed() = runTest {
        for ((flag, paired) in listOf(false to true, true to false)) {
            CrpProcessState.resetForTest()
            val w = World(this, net = flag, paired = paired, sshUp = false)
            w.start()
            repeat(5) { w.layer.networkChanged(); w.layer.setForeground(it % 2 == 1); w.layer.paths.userDecided(w.s); w.pass(1_000) }
            assertEquals(1, w.ssh.asked, "flag=$flag")
            w.flag(true); w.save(w.record()); w.layer.setForeground(true); w.layer.paths.userDecided(w.s); w.pass()
            assertEquals(CrpPath.DIRECT, w.up, "and once there is a choice it is taken")
            w.layer.close()
        }
    }

    // ---- the name ----

    @Test fun bothWaysSayTheNameOfThePairing() = runTest {
        val w = World(this)
        w.start()
        assertEquals("\"d-phone\"", w.direct.hellos.single()["dev"].toString())
        w.flag(false); w.pass(20_000)
        assertEquals(CrpPath.SSH, w.up)
        assertEquals("\"d-phone\"", w.ssh.hellos.single()["dev"].toString())
        w.net.records.forget(w.s)
        w.ssh.last.say(null); w.pass(20_000)
        assertEquals("\"d-phone\"", w.ssh.hellos.last()["dev"].toString(), "the server knows the unfinished work by it")
    }

    @Test fun aNameChangedWhileAnAttemptOpensIsTheOneTheHelloSays() = runTest {
        val w = World(this, net = false)
        val gate = CompletableDeferred<Unit>()
        val slow = object : CrpTransport { override suspend fun open(): CrpPipe { gate.await(); return w.ssh.open() } }
        val layer = CrpLayer(
            parent = backgroundScope, manager = w.trace.manager, lease = { error("no lease") }, crdOn = { true }, crdFlow = { w.trace.flags },
            log = {}, windowReadable = { true }, transportOf = { _, _ -> slow }, queuedBytes = { null },
            io = StandardTestDispatcher(testScheduler), evFactory = { null }, txFactory = { null },
        )
        layer.attach(CrpAttach(w.trace.store, INSTALL, w.clock, "1", w.net))
        layer.ensure(w.s); w.pass(100)
        w.save(w.record(dev = "d-new", at = 2))
        InputFence.sent(w.s, "sess", "d-phone", 8_000) // came to light only while it opened
        gate.complete(Unit); w.pass(7_900)
        assertEquals(1, w.ssh.pipes.size)
        assertTrue(w.ssh.last.closed && w.ssh.hellos.isEmpty(), "no HELLO under the new name yet")
        w.pass(1_100)
        assertEquals("\"d-new\"", w.ssh.hellos.single()["dev"].toString())
    }

    @Test fun reconnectUnderAnotherNameWaitsUntilTheOldInputCannotBeWritten() = runTest {
        for (direct in listOf(true, false)) {
            CrpProcessState.resetForTest()
            val w = World(this, net = direct)
            w.start()
            val side = if (direct) w.direct else w.ssh
            w.layer.paths.reconnect(w.s); w.pass(1_000)
            assertEquals(1, side.pipes.size, "it says this name already")

            InputFence.sent(w.s, "sess", "d-phone", 8_000)
            w.save(w.record(dev = "d-new", at = 2))
            w.layer.paths.reconnect(w.s); w.pass()
            assertTrue(side.pipes[0].closed, "the old one ends first")
            w.pass(7_900)
            assertEquals(1, side.hellos.size, "direct=$direct: not before the old input is over")
            w.pass(1_100)
            assertEquals("\"d-new\"", side.hellos.last()["dev"].toString())
            assertEquals(0, w.strikes())
            w.layer.paths.reconnect(w.s); w.pass(1_000)
            assertEquals(2, side.pipes.size)
            w.layer.close()
        }
    }

    @Test fun withTheSameNameNothingIsWaitedFor() = runTest {
        val w = World(this)
        w.start()
        InputFence.sent(w.s, "sess", "d-phone", 8_000)
        w.direct.last.say(null); w.pass(5_000)
        assertEquals(2, w.direct.hellos.size)
    }

    // ---- the ends of the direct path ----

    @Test fun switchingOffOrForgettingEndsOnlyTheDirectPath() = runTest {
        val ways = mapOf<String, suspend (World) -> Unit>(
            "flag" to { it.flag(false) },
            "on" to { it.net.records.setOn(it.s, it.keys.read(), false); it.layer.paths.recheck(it.s) },
            "forget" to { it.net.records.forget(it.s); it.layer.paths.recheck(it.s) },
            "ssh key" to { it.sshKey = "SHA256:two"; it.layer.paths.recheck(it.s) },
            "denied" to { it.layer.paths.recheck(it.s, denied = true) },
        )
        for ((what, off) in ways) {
            CrpProcessState.resetForTest()
            val w = World(this)
            w.start()
            assertEquals(CrpPath.DIRECT, w.up, what)
            off(w); w.pass()
            assertTrue(w.direct.last.closed, what)
            assertIs<CrpState.Down>(w.conn.state.value, what)
            w.pass(5_000)
            assertEquals(CrpPath.SSH, w.up, what)
            assertEquals(1, w.direct.pipes.size, what)
            w.layer.close()
        }
    }

    @Test fun recheckLeavesAPairingThatStillHoldsAlone() = runTest {
        val w = World(this)
        w.start()
        w.layer.paths.recheck(w.s); w.pass(10_000)
        assertEquals(CrpPath.DIRECT, w.up)
        assertEquals(1, w.direct.pipes.size)
    }

    /** Every end there is, many times over: crd over SSH is as fresh as before. */
    @Test fun noEndOfTheDirectPathEverCountsAgainstCrdOverSsh() = runTest {
        val bye = mapOf(
            CrpCause.VERSION to "E_VERSION", CrpCause.DAEMON_DOWN to "E_DAEMON_DOWN", CrpCause.PROTO to "E_PROTO", CrpCause.BUSY to "E_BUSY",
            CrpCause.SUPERSEDED to "SUPERSEDED", CrpCause.STALE to "STALE", CrpCause.SHUTDOWN to "E_SHUTDOWN", CrpCause.EOF to "E_WHATEVER",
        )
        for (cause in CrpCause.entries - CrpCause.OFF) {
            CrpProcessState.resetForTest()
            val w = World(this)
            w.start()
            repeat(10) { n ->
                assertEquals(CrpPath.DIRECT, w.up, "${cause.wire} $n")
                bye[cause]?.let { w.direct.last.bye(it) } ?: w.direct.last.say(null)
                w.pass()
                // whatever rests now: another pairing ends it, so that the direct path carries every one of them
                w.save(w.record(at = 2L + n)); w.layer.paths.userDecided(w.s)
                w.pass(61_000)
            }
            assertEquals(0, w.ssh.pipes.size, cause.wire)
            assertNull(CrpProcessState.offReason(w.s), cause.wire)
            assertEquals(0, w.strikes(), cause.wire)
            assertFalse(CrpProcessState.streamsOff(w.s), "${cause.wire}: no flap")
            w.direct.last.say(null)
            w.direct.fails = true
            w.pass(400_000)
            assertEquals(CrpPath.SSH, w.up, cause.wire)
            w.layer.close()
        }
    }

    /** The sixth flap within ten minutes would switch the streams off for good. */
    @Test fun neitherADirectEndNorANewNameIsAFlapOfTheStreams() = runTest {
        for (renames in listOf(false, true)) {
            CrpProcessState.resetForTest()
            val handler = FakeStreamHandler("ev", listOf("rpc.exec"))
            val w = World(this, net = !renames, ev = object : com.clauderemote.session.service.crp.ev.CrpEvSource,
                com.clauderemote.session.service.crp.conn.CrpStreamHandler by handler {
                override val serverId = "srv-1"
                override val phase = MutableStateFlow<com.clauderemote.session.service.crp.ev.EvPhase>(com.clauderemote.session.service.crp.ev.EvPhase.Closed)
                override fun open(consumer: com.clauderemote.session.service.crp.ev.EvConsumer) {}
                override fun close() {}
            })
            w.start()
            repeat(10) { n ->
                w.save(w.record(dev = if (renames) "d-$n" else "d-phone", at = 2L + n))
                if (renames) w.layer.paths.reconnect(w.s) else { w.layer.paths.userDecided(w.s); w.direct.last.say(null) }
                w.pass(20_000)
                assertEquals(if (renames) CrpPath.SSH else CrpPath.DIRECT, w.up)
            }
            assertEquals(11, handler.ups.size)
            assertFalse(CrpProcessState.streamsOff(w.s), "renames=$renames")
            w.layer.close()
        }
    }

    /** The bare rule, for the causes a daemon cannot be made to bring about here too. */
    @Test fun whatTheDaemonSaysAboutItselfHoldsForBothWays() {
        fun delay(cause: CrpCause, retryMs: Long?) = assertIs<com.clauderemote.session.service.crp.conn.CrpRetryPolicy.Decision.Retry>(
            com.clauderemote.session.service.crp.conn.CrpRetryPolicy().decideDirect(cause, retryMs, 1_000, true)).delayMs
        assertTrue(delay(CrpCause.SHUTDOWN, 20_000) >= 20_000, "it said when it is back")
        assertEquals(0, delay(CrpCause.GAP, null))
        assertEquals(5_000, delay(CrpCause.PROTO, 20_000), "about this way only")
    }

    @Test fun theRuleForADirectEndCountsNothing() {
        for (cause in CrpCause.entries) for (terminal in listOf(false, true)) {
            val p = com.clauderemote.session.service.crp.conn.CrpRetryPolicy()
            repeat(30) {
                when (val d = p.decideDirect(cause, null, 1_000L + it, true, 0, terminal)) {
                    is com.clauderemote.session.service.crp.conn.CrpRetryPolicy.Decision.Off -> error("${cause.wire} switched crd off")
                    com.clauderemote.session.service.crp.conn.CrpRetryPolicy.Decision.Park -> assertEquals(CrpCause.OFF, cause)
                    is com.clauderemote.session.service.crp.conn.CrpRetryPolicy.Decision.Retry -> assertTrue(d.delayMs <= 60_000, cause.wire)
                }
            }
            if (cause == CrpCause.SUPERSEDED) assertEquals(
                60_000, assertIs<com.clauderemote.session.service.crp.conn.CrpRetryPolicy.Decision.Retry>(p.decideDirect(cause, null, 2_000, true, 0, terminal)).delayMs,
                "another device of this name is there: not against each other",
            )
            assertEquals(0, p.strikes(2_000), cause.wire)
            assertFalse(p.termPingSlow(2_000), cause.wire)
            if (cause == CrpCause.SHUTDOWN || cause == CrpCause.GAP) continue // the daemon's own matter: its backoff is that of SSH
            assertEquals(5_000, assertIs<com.clauderemote.session.service.crp.conn.CrpRetryPolicy.Decision.Retry>(p.decide(CrpCause.EOF, null, 2_000, true)).delayMs, cause.wire)
            assertIs<com.clauderemote.session.service.crp.conn.CrpRetryPolicy.Decision.Retry>(p.decide(CrpCause.SUPERSEDED, null, 2_000, true), cause.wire)
        }
    }

    @Test fun aRefusalOnTheDirectPathIsFollowedBySshWithinTheFirstBackoff() = runTest {
        for (code in listOf("E_VERSION", "E_PROTO", "E_BUSY", "E_DAEMON_DOWN")) {
            CrpProcessState.resetForTest()
            val w = World(this)
            w.start()
            w.direct.last.bye(code, retryMs = 200_000); w.pass(5_000)
            assertEquals(CrpPath.SSH, w.up, code)
            assertEquals(1, w.direct.pipes.size, code)
            w.layer.close()
        }
    }

    @Test fun offHoldsForBothWays() = runTest {
        val w = World(this)
        w.start()
        w.direct.last.bye("E_OFF"); w.pass(400_000)
        assertEquals(1, w.direct.pipes.size)
        assertEquals(0, w.ssh.pipes.size)
        w.layer.retryNow(w.s); w.pass()
        assertEquals(CrpPath.DIRECT, w.up)
    }

    @Test fun aNetworkThatGoesAwayIsNoFall() = runTest {
        val w = World(this)
        w.start()
        repeat(5) {
            w.layer.networkLost(); w.pass()
            assertTrue(w.direct.last.closed)
            w.pass(30_000)
            assertEquals(CrpPath.DIRECT, w.up)
        }
        assertEquals(0, w.ssh.pipes.size)
    }

    // ---- without SSH, and what wakes a layer that waits ----

    @Test fun theDirectPathNeedsNothingOfSsh() = runTest {
        val w = World(this, sshUp = false)
        w.start()
        assertEquals(CrpPath.DIRECT, w.up)
        assertEquals(0, w.ssh.pipes.size)
        w.ssh.held = CompletableDeferred() // and a channel sshd never gives back
        w.direct.last.say(null); w.pass(5_000)
        assertEquals(CrpPath.DIRECT, w.up)
    }

    @Test fun aHeldChannelIsNotOpenedOverAndTheDirectPathComesBackUnderIt() = runTest {
        val w = World(this)
        w.ssh.held = CompletableDeferred()
        w.direct.fails = true
        w.start(); w.pass(20_000)
        assertNull(w.up)
        assertEquals(0, w.ssh.pipes.size)
        w.direct.fails = false
        w.layer.networkChanged(); w.pass()
        assertEquals(CrpPath.DIRECT, w.up)
    }

    /** Waits with no way at all; [wake] brings one. */
    private fun wakes(what: String, path: CrpPath, flag: Boolean = true, before: suspend (World) -> Unit = {}, wake: suspend (World) -> Unit) = runTest {
        CrpProcessState.resetForTest()
        val w = World(this, net = flag, sshUp = false)
        w.direct.fails = true
        before(w)
        w.start(); w.pass(60_000)
        assertNull(w.up, what)
        val asked = w.log.size
        w.pass(120_000)
        assertEquals(asked, w.log.size, "$what: it waits, it does not try")
        w.direct.fails = false
        wake(w); w.pass()
        assertEquals(path, w.up, what)
    }

    @Test fun sshComingUpWakes() = wakes("ssh", CrpPath.SSH) { it.trace.link.value = LinkState.Up("test") }
    @Test fun theFlagWakes() = wakes("flag", CrpPath.DIRECT, flag = false) { it.flag(true) }
    @Test fun theUserWakes() = wakes("user", CrpPath.DIRECT) { it.layer.paths.userDecided(it.s) }
    @Test fun anotherNetworkWakes() = wakes("network", CrpPath.DIRECT) { it.layer.networkChanged() }
    @Test fun theForegroundWakes() = wakes("foreground", CrpPath.DIRECT, before = { it.start(); it.pass(1_000); it.layer.setForeground(false) }) { it.layer.setForeground(true) }
    @Test fun theEndOfARestWakes() = wakes("rest", CrpPath.DIRECT) { it.pass(125_000) }

    @Test fun switchedOnWhilePairedLaterItIsTakenAtTheNextConnectOnly() = runTest {
        val w = World(this, net = false)
        w.start()
        w.flag(true); w.pass(120_000)
        assertEquals(CrpPath.SSH, w.up, "a running connection is never moved")
        w.ssh.last.say(null); w.pass(5_000)
        assertEquals(CrpPath.DIRECT, w.up)
    }

    @Test fun inTheBackgroundNothingIsTriedDirectly() = runTest {
        val w = World(this)
        w.layer.setForeground(false)
        w.start()
        assertEquals(CrpPath.SSH, w.up)
        assertEquals(0, w.direct.pipes.size)
    }

    @Test fun twentyNetworkChangesAMinuteMakeFewAttempts() = runTest {
        val w = World(this)
        w.start()
        repeat(20) { w.layer.networkLost(); w.pass(); w.layer.networkChanged(); w.pass(3_000) }
        assertTrue(w.direct.pipes.size <= 5, "${w.direct.pipes.size}")
        w.pass(20_000)
        assertTrue(w.up != null)
        assertNull(CrpProcessState.offReason(w.s))
        assertEquals(0, w.strikes())
    }

    // ---- an SSH channel whose window cannot be read ----

    @Test fun anUnreadableWindowLeavesTheDirectPathOnly() = runTest {
        val w = World(this, window = false)
        w.start()
        assertEquals(CrpPath.DIRECT, w.up)
        w.direct.fails = true
        w.direct.last.say(null); w.pass(60_000)
        assertNull(w.up)
        assertEquals(0, w.ssh.pipes.size, "never over SSH")
        assertNull(CrpProcessState.offReason(w.s))
        w.flag(false); w.pass(5_000)
        assertEquals("jsch-window", CrpProcessState.offReason(w.s), "without the direct path as before")
    }

    /** The read fails at run time, on a connection over SSH. */
    @Test fun aWindowThatTurnsUnreadableLeavesTheDirectPathOnly() = runTest {
        val w = World(this)
        w.direct.fails = true
        w.start()
        assertEquals(CrpPath.SSH, w.up)
        w.srv.windowUnreadable()
        w.ssh.last.say(null); w.direct.fails = false; w.pass(310_000)
        assertNull(CrpProcessState.offReason(w.s))
        assertEquals(CrpPath.DIRECT, w.up)
        assertEquals(1, w.ssh.pipes.size)
    }

    /** A full queue of SSH is in front of crd's frames only when they go there. */
    @Test fun whatWaitsOnSshIsNotInFrontOfTheDirectPath() = runTest {
        for (net in listOf(true, false)) {
            CrpProcessState.resetForTest()
            val w = World(this, net = net)
            w.start()
            w.srv.lease = ExecLease(w.s, com.jcraft.jsch.FakeSession(), 1) {}
            assertEquals(!net, w.srv.busy())
            w.layer.close()
        }
    }

    @Test fun anUnreadableWindowWithoutTheDirectPathIsOff() = runTest {
        val w = World(this, paired = false, window = false)
        assertFalse(w.layer.ensure(w.s))
        assertEquals("jsch-window", CrpProcessState.offReason(w.s))
    }

    // ---- what is told ----

    @Test fun theStateSaysThePathAndWhy() = runTest {
        val w = World(this, net = false)
        val state = w.layer.paths.state(w.s)
        w.pass()
        assertEquals(null to NetPathWhy.FLAG_OFF, state.value.path to state.value.why)
        w.start(); w.pass()
        assertEquals(CrpPath.SSH to NetPathWhy.FLAG_OFF, state.value.path to state.value.why)
        w.flag(true); w.pass()
        assertEquals(CrpPath.SSH to NetPathWhy.WAITS, state.value.path to state.value.why)
        w.ssh.last.say(null); w.pass(5_000)
        assertEquals(CrpPath.DIRECT to NetPathWhy.DIRECT, state.value.path to state.value.why)
        w.net.records.setOn(w.s, w.keys.read(), false); w.layer.paths.recheck(w.s); w.pass()
        assertEquals(null to NetPathWhy.NOT_PAIRED, state.value.path to state.value.why)
        w.direct.fails = true
        w.net.records.setOn(w.s, w.keys.read(), true); w.layer.paths.userDecided(w.s); w.pass(5_000)
        assertEquals(CrpPath.SSH to NetPathWhy.UNREACHABLE, state.value.path to state.value.why)
        w.pass(300_000)
        assertEquals(CrpPath.SSH to NetPathWhy.WAITS, state.value.path to state.value.why, "the rest is over")
        w.net.refused.set(w.s, w.record().pairing()); w.layer.paths.recheck(w.s); w.pass()
        assertEquals(NetPathWhy.OTHER_KEY, state.value.why)
        w.layer.paths.userDecided(w.s); w.pass()
        assertEquals(NetPathWhy.WAITS, state.value.why)
        assertTrue(w.layer.paths.state(w.s) === state || w.layer.paths.state(w.s).value == state.value)
    }

    @Test fun aRefusalThatCannotBeLiftedThrowsAndChangesNothing() = runTest {
        val w = World(this)
        w.net.refused.set(w.s, w.record().pairing())
        w.store.failWrites = true
        assertTrue(runCatching { w.layer.paths.userDecided(w.s) }.exceptionOrNull() is IOException)
        w.start()
        assertEquals(CrpPath.SSH, w.up)
    }

    @Test fun theStateIsOneFlow() = runTest {
        val w = World(this)
        val flow = w.layer.paths.state(w.s)
        w.start()
        assertSame(flow, w.layer.paths.state(w.s))
        w.pass()
        assertEquals(CrpPath.DIRECT, flow.value.path)
    }

    @Test fun aServerThatDeniesThisDeviceIsLeftAloneAlsoBeforeAConnection() = runTest {
        for (askedBefore in listOf(false, true)) {
            CrpProcessState.resetForTest()
            val w = World(this)
            // the rest must be of the pairing saved now, not of one asked about before
            if (askedBefore) { assertTrue(w.policy.mayOpen("another", w.clock())) }
            w.layer.paths.recheck(w.s, denied = true)
            assertEquals(NetPathWhy.TURNED_AWAY, w.layer.paths.state(w.s).also { w.pass() }.value.why)
            w.start()
            assertEquals(CrpPath.SSH, w.up, "$askedBefore")
            assertEquals(0, w.direct.pipes.size)
            w.layer.paths.userDecided(w.s)
            w.ssh.last.say(null); w.pass(20_000)
            assertEquals(CrpPath.DIRECT, w.up)
            w.layer.close(); w.pass(2_000)
        }
    }

    @Test fun anotherAddressEndsTheRestAfterNobodyAnswered() = runTest {
        for (why in listOf("moved", "same", "denied")) {
            CrpProcessState.resetForTest()
            val w = World(this)
            w.direct.fails = true
            w.start()
            assertEquals(CrpPath.SSH, w.up)
            assertEquals(NetPathWhy.UNREACHABLE, w.layer.paths.state(w.s).also { w.pass() }.value.why)
            w.direct.fails = false
            if (why != "same") w.save(w.record().copy(addr = "127.0.0.1:2"))
            w.layer.paths.recheck(w.s, denied = why == "denied")
            w.layer.paths.recheck(w.s); w.pass()
            assertEquals(CrpPath.SSH, w.up, "what runs over SSH stays")
            w.ssh.last.say(null); w.pass(20_000)
            assertEquals(if (why == "moved") CrpPath.DIRECT else CrpPath.SSH, w.up, why)
            w.layer.close(); w.pass(2_000)
        }
    }

    // ---- the first pairing under the name the device had ----

    /** SSH has carried the connection since before the pairing, which left the name as it was. */
    private suspend fun World.pairLater(): World {
        start()
        assertEquals(CrpPath.SSH, up)
        save(record(dev = CrpIds.dev(INSTALL)))
        layer.paths.reconnect(s); pass(1_000)
        return this
    }

    @Test fun theFirstPairingUnderTheSameNameMovesTheConnection() = runTest {
        val w = World(this, paired = false).pairLater()
        w.pass(1_000)
        assertEquals(CrpPath.DIRECT, w.up)
        assertEquals(1, w.direct.pipes.size)
        repeat(5) { w.layer.paths.reconnect(w.s); w.pass(70_000) }
        assertEquals(1, w.direct.hellos.size, "again it costs nothing")
        assertEquals(1, w.ssh.hellos.size)
        assertEquals(0, w.strikes())
    }

    @Test fun nothingUnderWayIsCutByTheMove() = runTest {
        val w = World(this, paired = false)
        w.start()
        val message = async { w.layer.send(w.s, "sess", "hi\r".toByteArray(), 10_000) }
        w.trace.flags.value = w.trace.flags.value.copy(crdIn = true)
        w.pass()
        w.save(w.record(dev = CrpIds.dev(INSTALL)))
        assertEquals(1, w.conn.link()!!.inFlight())
        w.layer.paths.reconnect(w.s); w.pass(4_000)
        assertEquals(CrpPath.SSH, w.up)
        assertEquals(0, w.direct.pipes.size, "nobody was asked in vain")
        w.pass(30_000)
        assertTrue(message.isCompleted)
        assertEquals(CrpPath.DIRECT, w.up, "as soon as nothing hangs")
    }

    /** A terminal on the display over SSH, its image there, on a server that has just been paired; [reconnect] was not asked for yet. */
    private inner class Tty(val w: World) : CrdTermSink {
        val link: CrdTermLink
        var dialog: CrpSee? = null
        private val gen: JsonElement
        init {
            listOf(w.ssh, w.direct).forEach { it.feats = FEATS + "term.pty" + "term.see" }
            w.trace.flags.value = w.trace.flags.value.copy(crdTerm = true)
            w.start()
            link = w.layer.terminals.attach(w.s, "sess", "dev_a", 100, 30, false, this)
            link.shown(true); w.pass()
            gen = w.ssh.last.sent.last { it.type == CrpType.SUB }.header["gen"]!!
            say(CrpType.TSTATE) { put("state", "attached") }
            paint(2)
            assertEquals(TermPhase.LIVE, link.phase.value)
            w.save(w.record(dev = CrpIds.dev(INSTALL)))
        }
        fun say(type: CrpType, blob: ByteArray? = null, more: JsonObjectBuilder.() -> Unit) {
            w.ssh.last.say(CrpCodec.encode(type, buildJsonObject { put("sid", "sess"); put("gen", gen); more() }, blob)); w.pass()
        }
        fun paint(o: Int) = say(CrpType.TOUT, "$ ".toByteArray()) { put("o", o); put("painted", true) }
        fun answer(n: Int) = say(CrpType.TINACK) { put("from", n); put("n", n); put("st", "applied") }
        override fun output(data: ByteArray, processed: (Boolean) -> Unit) = processed(true)
        override fun notice(n: TermNotice) = Unit
        override fun takesText(answer: (Boolean) -> Unit) = answer(true)
        override fun shows(answer: (CrpSee?) -> Unit) = answer(dialog ?: CrpSee.BOX)
        override fun arrived() = Unit
        override fun ended(state: String?, reason: String?) = Unit
    }

    @Test fun anOpenDialogHoldsTheMoveAndIsAskedAboutEverLessOften() = runTest {
        val w = World(this, paired = false)
        val t = Tty(w)
        t.dialog = CrpSee("dialog", "1. Yes"); t.paint(4); w.pass(1_000)
        w.layer.paths.reconnect(w.s); w.pass(30_000)
        assertEquals(0, w.direct.pipes.size)
        val before = w.looks
        w.pass(600_000)
        assertEquals(CrpPath.SSH, w.up)
        assertEquals(0, w.direct.pipes.size)
        assertTrue(w.looks - before in 60..250, "${w.looks - before} looks in ten minutes")
        t.dialog = null; t.paint(6); w.pass(6_000)
        assertEquals(CrpPath.DIRECT, w.up, "at most five seconds after the dialog")
    }

    @Test fun aPasteThatHasNotEndedHoldsTheMove() = runTest {
        val w = World(this, paired = false)
        val t = Tty(w)
        t.link.text("\u001b[200~half")
        w.layer.paths.reconnect(w.s); w.pass(1_500)
        assertEquals(0, w.direct.pipes.size)
        t.link.text(" the rest\u001b[201~"); w.pass()
        t.answer(1); w.pass(12_000)
        assertEquals(CrpPath.DIRECT, w.up)
    }

    @Test fun inputOfAnEndedTerminalWithoutAnAnswerHoldsTheMove() = runTest {
        for (answered in listOf(false, true)) {
            CrpProcessState.resetForTest()
            val w = World(this, paired = false)
            val t = Tty(w)
            t.link.text("a"); w.pass(100)
            t.link.close(); w.pass()
            if (answered) t.answer(1)
            w.layer.paths.reconnect(w.s); w.pass(9_000)
            assertEquals(if (answered) CrpPath.DIRECT else CrpPath.SSH, w.up)
            w.pass(10_000)
            assertEquals(CrpPath.DIRECT, w.up)
            w.layer.close(); w.pass(2_000)
        }
    }

    /** The moment between the direct pipe that is ready and the end of SSH. */
    private fun TestScope.atTheMove(w: World, then: () -> Unit) {
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) {
            while (w.srv.net?.waits != true) yield()
            then()
        }
    }

    @Test fun whatBeginsInTheLastMomentKeepsSsh() = runTest {
        val w = World(this, paired = false)
        w.trace.flags.value = w.trace.flags.value.copy(crdIn = true)
        w.start(); w.pass(100)
        w.save(w.record(dev = CrpIds.dev(INSTALL)))
        lateinit var message: Deferred<InOutcome>
        w.layer.paths.reconnect(w.s)
        atTheMove(w) { message = async(start = CoroutineStart.UNDISPATCHED) { w.layer.send(w.s, "sess", "hi\r".toByteArray(), 10_000) } }
        w.pass(5_000)
        assertEquals(1, w.direct.pipes.size, "it was ready")
        assertEquals(CrpPath.SSH, w.up)
        assertFalse(message.isCompleted)
        assertEquals(1, w.ssh.hellos.size)
        w.pass(100_000)
        assertEquals(CrpPath.DIRECT, w.up, "the next quiet moment after a minute")
        assertEquals(1, w.ssh.hellos.size)
    }

    @Test fun aDirectPipeThatDiesBeforeTheMoveLeavesSshAlone() = runTest {
        val w = World(this, paired = false)
        w.start()
        w.save(w.record(dev = CrpIds.dev(INSTALL)))
        w.layer.paths.reconnect(w.s)
        // the word to move comes late: until then the pipe has died
        atTheMove(w) { w.direct.last.close() }
        w.pass(5_000)
        assertEquals(CrpPath.SSH, w.up)
        assertEquals(1, w.direct.pipes.size)
        assertEquals(1, w.ssh.hellos.size, "SSH did not end for it")
        w.pass(70_000)
        assertEquals(CrpPath.DIRECT, w.up)
    }

    @Test fun theBackgroundOnlyPutsTheMoveOff() = runTest {
        for (leaves in listOf("before", "while it waits")) {
            CrpProcessState.resetForTest()
            val w = World(this, paired = false)
            w.start()
            w.save(w.record(dev = CrpIds.dev(INSTALL)))
            w.trace.flags.value = w.trace.flags.value.copy(crdIn = true)
            if (leaves == "before") w.layer.setForeground(false)
            else async { w.layer.send(w.s, "sess", "hi\r".toByteArray(), 10_000) }
            w.pass(10)
            w.layer.paths.reconnect(w.s); w.pass(1_000)
            w.layer.setForeground(false); w.pass(300_000)
            assertEquals(CrpPath.SSH, w.up)
            assertEquals(0, w.direct.pipes.size, leaves)
            val before = w.looks
            w.pass(600_000)
            assertEquals(before, w.looks, "nothing is asked in the background")
            w.layer.setForeground(true); w.pass(6_000)
            assertEquals(CrpPath.DIRECT, w.up, leaves)
            w.layer.close(); w.pass(2_000)
        }
    }

    @Test fun aConnectionBeingMadeIsWaitedFor() = runTest {
        val w = World(this, paired = false)
        w.ssh.welcomes = false
        w.start(); w.pass(100)
        assertIs<CrpState.Connecting>(w.conn.state.value)
        w.save(w.record(dev = CrpIds.dev(INSTALL)))
        w.layer.paths.reconnect(w.s); w.pass(1_000)
        w.ssh.last.say(welcomeBytes(FEATS)); w.pass(6_000)
        assertEquals(CrpPath.DIRECT, w.up)
        assertEquals(1, w.ssh.hellos.size)
    }

    @Test fun leavingTheDisplayWhileTheConnectionIsBeingMadePutsTheMoveOffToo() = runTest {
        val w = World(this, paired = false)
        w.ssh.welcomes = false
        w.start(); w.pass(100)
        w.save(w.record(dev = CrpIds.dev(INSTALL)))
        w.layer.paths.reconnect(w.s); w.pass(500)
        w.layer.setForeground(false); w.pass(500)
        w.ssh.last.say(welcomeBytes(FEATS)); w.pass(30_000)
        assertEquals(CrpPath.SSH, w.up)
        assertEquals(0, w.direct.pipes.size)
        w.layer.setForeground(true); w.pass(6_000)
        assertEquals(CrpPath.DIRECT, w.up)
    }

    @Test fun aMoveThatFindsNobodyCostsNothing() = runTest {
        val w = World(this, paired = false)
        w.direct.fails = true
        w.pairLater(); w.pass(20_000)
        w.direct.fails = false
        w.layer.paths.reconnect(w.s); w.pass(100_000)
        assertEquals(CrpPath.SSH, w.up)
        assertEquals(1, w.ssh.hellos.size, "SSH went on")
        assertEquals(NetPathWhy.UNREACHABLE, w.layer.paths.state(w.s).also { w.pass() }.value.why)
    }

    @Test fun theUsersDecisionBeforeTheAppIsAttachedIsNotLostSilently() = runTest {
        val w = World(this)
        val early = CrpLayer(
            parent = backgroundScope, manager = w.trace.manager, lease = { error("no lease") }, crdOn = { true }, crdFlow = { w.trace.flags },
            io = StandardTestDispatcher(testScheduler), evFactory = { null }, txFactory = { null },
        )
        assertNull(early.net)
        assertIs<IllegalStateException>(runCatching { early.paths.userDecided(w.s) }.exceptionOrNull())
        early.paths.reconnect(w.s); early.paths.recheck(w.s, denied = true); w.pass()
        early.attach(CrpAttach(w.trace.store, INSTALL, w.clock, "1", w.net))
        assertSame(w.net, early.net)
    }

    // ---- the name ----

    /** The direct path takes the name of the record, SSH the one of the entry around it: an entry where they differ is no pairing at all. */
    @Test fun theTwoWaysCannotGoByDifferentNames() = runTest {
        val w = World(this)
        val at = w.store.map.keys.single { it.startsWith("crp.pair.") }
        w.store.map[at] = w.store.map.getValue(at).replaceFirst("\"dev\":\"d-phone\"", "\"dev\":\"d-other\"")
        assertTrue("d-other" in w.store.map.getValue(at) && "d-phone" in w.store.map.getValue(at))
        w.start()
        assertEquals(CrpPath.SSH, w.up)
        assertEquals(0, w.direct.pipes.size)
        for (name in listOf("d-one", "d-two")) {
            w.save(w.record(dev = name, at = 5))
            w.layer.paths.userDecided(w.s); w.layer.paths.reconnect(w.s); w.pass(70_000)
            val direct = w.up == CrpPath.DIRECT
            assertEquals("\"$name\"", (if (direct) w.direct else w.ssh).hellos.last()["dev"].toString())
            assertEquals(w.net.records.dev(w.s), w.net.records.paired(w.s, w.keys.read())!!.dev)
        }
        assertTrue(w.direct.hellos.isNotEmpty())
    }

    /** The pipe is open when the name cannot be read, or when the app ends right then: it must not stay open. */
    @Test fun aPipeOpenedForNothingIsClosed() = runTest {
        for (ends in listOf(false, true)) {
            val side = Side(magicFirst = false)
            val job = Job(backgroundScope.coroutineContext[Job])
            val conn = CrpConnection(
                serverId = "srv-1", transport = side, store = FakeAttemptStore(), dev = "d", app = "1", scope = CoroutineScope(backgroundScope.coroutineContext + job),
                io = StandardTestDispatcher(testScheduler), clock = { testScheduler.currentTime }, log = {}, awaitTransport = {},
                devNow = { if (side.pipes.size != 1) "d" else if (ends) awaitCancellation() else throw IOException("not readable") },
            )
            conn.start(); advanceTimeBy(500); runCurrent()
            assertEquals(!ends, side.pipes.first().closed, "$ends")
            job.cancel(); advanceTimeBy(3_000); runCurrent()
            assertTrue(side.pipes.first().closed, "$ends")
            assertNull(side.pipes.first().hello, "$ends")
        }
    }

    @Test fun theLogNamesThePathAndNothingOfThePairing() = runTest {
        val w = World(this)
        w.start()
        w.direct.last.say(null); w.pass(5_000)
        w.direct.last.say(null); w.pass(10_000)
        assertEquals(CrpPath.SSH, w.up)
        assertTrue(w.log.any { " up " in it && it.endsWith(" path=direct") }, "${w.log}")
        assertTrue(w.log.any { " down " in it && it.endsWith(" path=direct") }, "${w.log}")
        assertTrue(w.log.any { " up " in it && it.endsWith(" path=ssh") }, "${w.log}")
        val r = w.record()
        for (secret in listOf(r.addr, "127.0.0.1", r.pin, r.ownPin, r.ssh)) assertFalse(w.log.any { secret in it }, secret)
    }

    @Test fun aNewLayerOfTheProcessKnowsTheRestsOfTheOneBefore() = runTest {
        val w = World(this)
        w.direct.fails = true
        w.start()
        assertEquals(CrpPath.SSH, w.up)
        w.layer.close(); w.pass(2_000)
        w.direct.fails = false
        w.layer = w.newLayer()
        w.start()
        assertEquals(CrpPath.SSH, w.up)
        assertEquals(0, w.direct.pipes.size)
    }

    private companion object {
        const val INSTALL = "android-706cbd7b"
        val FEATS = listOf("rpc.exec", "in.once")
    }

    // ---- the tries after a decision of the user ----

    /** Paired and told like the service does it; nobody answers at the address yet. */
    private suspend fun World.pairBeforeThePortOpens(failure: () -> Exception = { IOException("nobody there") }): World {
        start()
        direct.fails = true; direct.failure = failure
        save(record(dev = CrpIds.dev(INSTALL)))
        layer.paths.userDecided(s); layer.paths.reconnect(s); pass(100)
        assertEquals(1, direct.asks.size)
        return this
    }

    @Test fun aPortThatOpensFourSecondsLateIsFoundWithoutAnotherWord() = runTest {
        val w = World(this, paired = false).pairBeforeThePortOpens()
        val ssh = w.conn.link()
        repeat(38) { w.pass(100); assertEquals(CrpPath.SSH, w.up); assertSame(ssh, w.conn.link(), "SSH runs all the time") }
        w.direct.fails = false
        w.pass(5_000)
        assertEquals(CrpPath.DIRECT, w.up)
        assertEquals(1, w.ssh.hellos.size); assertEquals(0, w.strikes())
        for ((a, b) in w.direct.asks.zipWithNext()) assertTrue(b - a in 3_000..3_500, "${w.direct.asks}")
        w.pass(120_000)
        assertEquals(1, w.direct.pipes.size, "and that is the end of it")
    }

    @Test fun nobodyThereThreeTimesIsARest() = runTest {
        val w = World(this, paired = false).pairBeforeThePortOpens()
        w.pass(120_000)
        assertEquals(3, w.direct.asks.size, "${w.direct.asks}")
        assertEquals(CrpPath.SSH, w.up); assertEquals(1, w.ssh.hellos.size)
        assertEquals(NetPathWhy.UNREACHABLE, w.layer.paths.state(w.s).also { w.pass() }.value.why)
        w.layer.paths.reconnect(w.s); w.pass(120_000)
        assertEquals(3, w.direct.asks.size, "without the user's word it goes on resting")
        // switched off and on again: that is one
        w.direct.fails = false
        w.layer.paths.userDecided(w.s); w.layer.paths.reconnect(w.s); w.pass(1_000)
        assertEquals(CrpPath.DIRECT, w.up)
    }

    @Test fun anotherKeyIsRefusedAtOnceAlsoBetweenTheTries() = runTest {
        for (first in listOf(true, false)) {
            CrpProcessState.resetForTest()
            val foreign = { com.clauderemote.session.service.crp.carrier.CarrierException(com.clauderemote.session.service.crp.carrier.CarrierFail.PIN_MISMATCH) }
            val w = World(this, paired = false).pairBeforeThePortOpens(if (first) foreign else ({ IOException("nobody there") }))
            w.direct.failure = foreign
            w.pass(300_000)
            assertEquals(if (first) 1 else 2, w.direct.asks.size, "it is not tried any more")
            assertEquals(NetPathWhy.OTHER_KEY, w.layer.paths.state(w.s).also { w.pass() }.value.why)
            assertEquals(CrpPath.SSH, w.up); assertEquals(1, w.ssh.hellos.size)
        }
    }

    /** The same quiet as for every look: a try that is due waits while something is under way. */
    @Test fun theNextTryWaitsForQuietToo() = runTest {
        val w = World(this, paired = false).pairBeforeThePortOpens()
        w.direct.fails = false
        val message = async { w.layer.send(w.s, "sess", "hi\r".toByteArray(), 10_000) }
        w.trace.flags.value = w.trace.flags.value.copy(crdIn = true)
        w.pass(5_000)
        assertEquals(1, w.conn.link()!!.inFlight())
        assertEquals(CrpPath.SSH, w.up); assertEquals(1, w.direct.asks.size, "nobody was asked in vain")
        w.pass(30_000)
        assertTrue(message.isCompleted)
        assertEquals(CrpPath.DIRECT, w.up); assertEquals(2, w.direct.asks.size)
    }
}
