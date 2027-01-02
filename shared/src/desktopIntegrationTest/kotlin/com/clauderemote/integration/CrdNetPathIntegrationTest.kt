package com.clauderemote.integration

import com.clauderemote.model.SessionStatus
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.RefuseReason
import com.clauderemote.session.service.ServerExpectation
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.input.InputFence
import com.clauderemote.session.service.crp.layer.CrpNet
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crp.pair.ComparedSsh
import com.clauderemote.session.service.crp.pair.ComparedWith
import com.clauderemote.session.service.crp.pair.FileDeviceKeys
import com.clauderemote.session.service.crp.pair.KeyFail
import com.clauderemote.session.service.crp.pair.NetAdmin
import com.clauderemote.session.service.crp.pair.NetAnswer
import com.clauderemote.session.service.crp.pair.NetDevice
import com.clauderemote.session.service.crp.pair.NetResult
import com.clauderemote.session.service.crp.pair.PairEnd
import com.clauderemote.session.service.crp.pair.PairQuestions
import com.clauderemote.session.service.crp.pair.Pairing
import com.clauderemote.session.service.crp.pair.SshNetExec
import com.clauderemote.session.service.crp.path.CrpPath
import com.clauderemote.session.service.crp.path.NetPathWhy
import com.clauderemote.session.service.term.TermPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.rules.Timeout
import org.junit.runner.Description
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.locks.LockSupport
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The direct path in the whole app ([InputCrdRig]) against the REAL crd: the device pairs by the app's own code over SSH, and from the
 * next connect on terminals, chat and commands go through crd's network entry. Both ways, direct and SSH, can fall at any moment.
 */
class CrdNetPathIntegrationTest {
    companion object {
        @get:ClassRule @JvmStatic val classTimeout: Timeout = Timeout.seconds(1_500)
        private val ON = listOf("crd-ev", "crd-tx", "crd-in", "crd-cmd", CommFlags.CRD_TERM, CommFlags.CRD_NET)
        private val FALLS = System.getenv("CRD_NET_FALLS")?.toInt() ?: 1_000
    }

    private var rig: InputCrdRig? = null
    private val ways = ArrayList<PathCrdIntegrationTest.Cuttable>()

    @get:Rule val dumpOnFailure = object : TestWatcher() {
        override fun failed(e: Throwable?, description: Description?) { rig?.let { println(it.dump()) } }
        override fun finished(description: Description?) { ways.forEach { it.close() }; rig?.close() }
    }

    /** One app with the tabs [first] (SSH, opened first) and [a] (its terminal through crd), paired but not yet connected directly. */
    private inner class World(on: List<String> = ON, binary: File? = null, pair: Boolean = true) {
        val r = InputCrdRig(on, binary).also { rig = it }
        val s = r.serverId
        val ssh = PathCrdIntegrationTest.Cuttable(r.server.port).also { ways += it }
        lateinit var net: PathCrdIntegrationTest.Cuttable
        lateinit var crpNet: CrpNet
        private lateinit var sshNow: (String) -> String?
        val app: InputCrdRig.App
        val first: InputCrdRig.Tui
        val a: InputCrdRig.Tui
        private val text = ConcurrentHashMap<String, String>()
        /** Everything the bar over the terminal of a tab ever said. */
        val told = CopyOnWriteArrayList<String>()

        init {
            r.server = r.server.copy(port = ssh.port)
            first = r.Tui("claude-server-first"); a = r.Tui("claude-server-a")
            app = r.App(net = { st ->
                sshNow = { st.hostKeys.saved(it)?.fingerprint }
                CrpNet(st.prefs, "desktop-b6000001", FileDeviceKeys(File(r.f.root, "phone/net-device.key").toPath()), sshNow).also { crpNet = it }
            })
            app.orch.onTerminalOutput = { id, data -> text.merge(id, data, String::plus) }
            app.orch.onTerminalPiece = { id, data, processed -> text.merge(id, data, String::plus); processed(true) }
            app.orch.onTabSwitched = { id, tail -> text[id] = tail; app.orch.kickRedraw(id, 100, 30) }
            app.orch.setTerminalShown(true)
            app.open(first); app.awaitUp()
            if (CommFlags.CRD_TERM in on) {
                waitUntil(60_000, "crd carries terminals") { app.orch.connectionRegistry.crdTerminals?.ready(s) == true }
                app.open(a)
                app.tabs.switchTab(first.name); app.orch.switchTab(a.name)
                live()
            }
            if (pair) runBlocking { pair() }
        }

        val layer get() = app.orch.connectionRegistry.crp!!
        val conn get() = layer.connection(s)
        val way: CrpPath? get() = conn?.takeIf { it.state.value is CrpState.Up }?.let { if (it.direct) CrpPath.DIRECT else CrpPath.SSH }

        fun live() = waitUntil(40_000, "the terminal of a through crd (${phase()}, ${layer.status(s)})") {
            app.orch.terminalOverCrd(a.name) && noShell() && phase() == TermPhase.LIVE
        }
        fun phase() = app.orch.crdTabs.linkOf(a.name)?.phase?.value
        fun noShell() = app.orch.getConnection(a.name) == null

        private suspend fun pair() {
            val exec = SshNetExec(app.orch.connectionRegistry)
            val key = assertNotNull(sshNow(s))
            val at = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            val admin = NetAdmin(ComparedSsh(s, key, ComparedWith.CONSOLE, 1), sshNow, exec)
            assertEquals(NetResult.ON, admin.on("127.0.0.1:$at", admin.list()).answer.result)
            val ask = object : PairQuestions {
                override suspend fun compared(fingerprint: String) = ComparedWith.CONSOLE
                override suspend fun newKey(why: KeyFail) = true
                override suspend fun name(name: String): String? = null
                override suspend fun replacesOld(old: NetDevice): Boolean? = null
                override suspend fun pairAnyway(now: NetAnswer) = false
            }
            val record = assertIs<PairEnd.Paired>(Pairing(crpNet.keys, crpNet.records, sshNow, exec, ask, { _, _, _ -> null }).run(s, "Phone")).record
            waitUntil(15_000, "crd's entry open") { runCatching { Socket("127.0.0.1", at).close() }.isSuccess }
            net = PathCrdIntegrationTest.Cuttable(at).also { ways += it }
            assertTrue(crpNet.records.save(record.copy(addr = "127.0.0.1:${net.port}"), crpNet.records.changes(s)))
        }

        /** The user's word, and as if a day had passed: these tests change the path more often than its limits per minute and day allow. */
        fun decided() {
            for (p in CrpProcessState.allPaths()) synchronized(p) {
                for (name in listOf("attempts", "moves")) p.javaClass.getDeclaredField(name).run { isAccessible = true; (get(p) as MutableCollection<*>).clear() }
            }
            runBlocking { layer.paths.userDecided(s) }
        }
        fun recheck() = runBlocking { layer.paths.recheck(s) }

        /** What runs over SSH is never moved: SSH falls once, and crd comes back directly whatever rested. */
        fun direct() {
            decided()
            if (way == CrpPath.SSH) ssh.cut()
            waitUntil(40_000, "directly ($way, ${layer.status(s)})") { layer.retryNow(s); way == CrpPath.DIRECT }
        }

        fun note() { app.orch.terminalBars.value[a.name]?.text?.let { if (told.lastOrNull() != it) told += it } }
        fun flags(vararg on: String) = CommFlags.applyServerOn(s, on.toSet())
        fun of(id: String) = text[id].orEmpty()
    }

    // ---- the way itself ----

    @Test fun afterPairingEverythingGoesDirectlyAndNothingOfItOverSsh() {
        val w = World()
        assertEquals(CrpPath.SSH, w.way, "pairing alone moves nothing")
        w.direct()
        assertEquals(w.crpNet.records.dev(w.s), w.conn!!.link()!!.dev)
        w.live()
        w.app.orch.sendInput(w.a.name, "abc")
        waitUntil(10_000, "the keys") { w.a.raw() == "abc" }
        w.app.orch.sendInput(w.a.name, "\r"); w.a.awaitSent(1)
        w.app.awaitReady()
        w.app.orch.sendMessage(w.first.name, "hello"); w.first.awaitSent(1)
        assertEquals("paste", w.first.sent().single().via)
        assertEquals("pong", runBlocking { w.app.orch.connectionRegistry.execRun(w.s, "echo pong", tag = "health") }!!.stdout.trim())
        waitUntil(5_000, "the state") { w.layer.paths.state(w.s).value.why == NetPathWhy.DIRECT }
        assertTrue(w.r.logs.any { "path=direct" in it })
        val r = w.crpNet.records.paired(w.s, w.crpNet.keys.read())!!
        for (secret in listOf(r.addr, r.pin, r.ownPin)) assertFalse(w.r.logs.any { secret in it }, "in the log")
    }

    /** SSH is gone and does not come back: what crd carries goes on, and so it does when the direct connection falls. */
    @Test fun theDirectPathLivesWithoutSsh() {
        val w = World()
        w.direct(); w.live()
        w.ssh.refuses = true; w.ssh.cut()
        waitUntil(30_000, "no exec transport") { w.app.orch.execManager.session(w.s) == null }
        w.app.orch.sendInput(w.a.name, "one")
        waitUntil(10_000, "the keys without SSH") { w.a.raw() == "one" }
        val before = w.conn!!.link()
        w.net.cut()
        waitUntil(20_000, "it fell") { w.conn!!.link() !== before } // it may be back before anybody sees it down
        w.decided()
        waitUntil(30_000, "directly again without SSH") { w.way == CrpPath.DIRECT }
        w.live()
        w.app.orch.sendInput(w.a.name, "two")
        waitUntil(10_000, "the keys: ${w.a.raw()}") { w.a.raw() == "onetwo" }
    }

    /** The pairing left the name as it was: the connection that has run over SSH since the start moves, and what is typed meanwhile arrives. */
    @Test fun theFirstPairingMovesTheRunningConnection() {
        val w = World()
        val before = w.conn!!.link()!!
        assertEquals(CrpPath.SSH, w.way)
        assertEquals(before.dev, w.crpNet.records.dev(w.s))
        w.app.orch.sendInput(w.a.name, "one")
        runBlocking { w.layer.paths.userDecided(w.s); w.layer.paths.reconnect(w.s) }
        waitUntil(30_000, "directly (${w.layer.paths.state(w.s).value})") { w.way == CrpPath.DIRECT }
        w.live()
        w.app.orch.sendInput(w.a.name, "two")
        waitUntil(10_000, "the keys: ${w.a.raw()}") { w.a.raw() == "onetwo" }
        val direct = w.conn!!.link()
        runBlocking { w.layer.paths.reconnect(w.s) }
        Thread.sleep(3_000)
        assertSame(direct, w.conn!!.link(), "again it costs nothing")
    }

    /** A slow server: nobody listens at the address when the user's word is given, and for 4 s after it. Nothing more is said. */
    @Test fun aPortThatOpensLateIsFoundWithoutAnotherWord() {
        val w = World()
        val link = w.conn!!.link()!!
        assertEquals(CrpPath.SSH, w.way)
        val at = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val record = assertNotNull(w.crpNet.records.paired(w.s, w.crpNet.keys.read()))
        assertTrue(w.crpNet.records.save(record.copy(addr = "127.0.0.1:$at"), w.crpNet.records.changes(w.s)))
        runBlocking { w.layer.paths.userDecided(w.s); w.layer.paths.reconnect(w.s) }
        val end = System.nanoTime() + 4_000_000_000
        while (System.nanoTime() < end) { assertSame(link, w.conn!!.link(), "SSH runs all the time"); assertEquals(CrpPath.SSH, w.way); Thread.sleep(50) }
        fun nobody() = w.r.logs.count { "direct failed cause=unreachable" in it }
        assertTrue(nobody() in 1..2, "${nobody()} tries")
        PathCrdIntegrationTest.Cuttable(w.net.port, at).also { ways += it }
        waitUntil(10_000, "directly (${w.layer.paths.state(w.s).value})") { w.way == CrpPath.DIRECT }
        assertTrue(nobody() <= 2)
        w.live()
    }

    /** Neither way is left: the tab heals, a key and a message are refused aloud and never come later. */
    @Test fun withoutAnyWayTheInputIsRefusedAloud() {
        val w = World()
        w.direct(); w.live()
        w.ssh.refuses = true; w.net.refuses = true; w.ssh.cut(); w.net.cut()
        waitUntil(20_000, "healing (${w.phase()})") { w.phase() == TermPhase.HEALING }
        w.app.orch.sendInput(w.a.name, "lost\r")
        waitUntil(10_000, "the bar") { w.note(); w.told.any { "Neodesl" in it } }
        w.app.orch.sendMessage(w.a.name, "a message")
        waitUntil(30_000, "the message is told as not sent (${w.app.strip(w.a.name)})") { w.app.strip(w.a.name).isNotEmpty() }
        Thread.sleep(3_000)
        assertEquals("", w.a.raw())
        w.ssh.refuses = false; w.net.refuses = false
        waitUntil(120_000, "back (${w.way}, ${w.app.tabs.getTab(w.a.name)?.status})") { w.app.tabs.getTab(w.a.name)?.status == SessionStatus.ACTIVE && (w.phase() == TermPhase.LIVE || !w.noShell()) }
        Thread.sleep(8_000)
        assertEquals("", w.a.raw(), "nothing of it is sent later")
    }

    @Test fun switchingOffEndsOnlyTheDirectPath() {
        val w = World()
        val on = ON.toTypedArray()
        val ends = listOf<Pair<String, () -> Unit>>(
            "flag" to { w.flags(*(ON - CommFlags.CRD_NET).toTypedArray()) },
            "on" to { w.crpNet.records.setOn(w.s, w.crpNet.keys.read(), false); w.recheck() },
            "forget" to { w.crpNet.records.forget(w.s); w.recheck() },
        )
        for ((what, off) in ends) {
            w.flags(*on)
            if (w.crpNet.records.setOn(w.s, w.crpNet.keys.read(), true)) w.recheck()
            w.direct(); w.live()
            var shell = false
            off()
            waitUntil(30_000, "$what: over SSH (${w.way})") { shell = shell || !w.noShell(); w.way == CrpPath.SSH }
            waitUntil(30_000, "$what: the terminal") { shell = shell || !w.noShell(); w.phase() == TermPhase.LIVE }
            assertFalse(shell, "$what: the tab never got a shell")
            assertNull(CrpProcessState.offReason(w.s), what)
            Thread.sleep(500)
            assertEquals(CrpPath.SSH, w.way, what)
        }
    }

    @Test fun inTheBackgroundSshCarriesAndTheForegroundTakesTheDirectPathAtTheNextConnect() {
        val w = World()
        w.direct()
        w.layer.setForeground(false)
        Thread.sleep(2_000)
        assertEquals(CrpPath.DIRECT, w.way, "a running connection is not moved")
        w.net.cut()
        waitUntil(30_000, "over SSH (${w.way})") { w.way == CrpPath.SSH }
        w.layer.setForeground(true)
        Thread.sleep(3_000)
        assertEquals(CrpPath.SSH, w.way, "nor this one")
        w.direct()
    }

    /** Our writes hang on the direct way: it is left for SSH, and nothing of SSH is closed for it. */
    @Test fun aStuckDirectPathCostsSshNothing() {
        val w = World()
        w.direct(); w.live()
        repeat(3) { n ->
            waitUntil(30_000, "SSH beside it") { w.app.orch.execManager.session(w.s)?.isConnected == true }
            val gen = w.app.orch.execManager.generation(w.s)
            val session = assertNotNull(w.app.orch.execManager.session(w.s))
            w.net.stuck = true
            waitUntil(90_000, "over SSH $n (${w.way})") { w.way == CrpPath.SSH }
            assertEquals(gen, w.app.orch.execManager.generation(w.s))
            assertTrue(session === w.app.orch.execManager.session(w.s) && session.isConnected, "the same SSH connection")
            assertNull(CrpProcessState.offReason(w.s))
            w.net.cut(); w.net.stuck = false
            if (n < 2) w.direct()
        }
        w.live()
    }

    // ---- nothing twice, nothing lost untold ----

    /** The way falls at a random moment around the sending, and SSH takes over or the direct path comes back. Runs are counted on the server. */
    @Test fun aCommandOfTheAppNeverRunsTwice() = runBlocking {
        val w = World() // under a terminal a lost connection comes back at once
        w.direct(); w.live()
        File(w.r.f.home, "once.sh").writeText("echo \"\$1\" >> \"\$HOME/ran\"\nsleep 0.01\necho ok\n")
        val random = java.util.Random(13)
        val ended = arrayOfNulls<String>(FALLS)
        val outcomes = java.util.TreeMap<String, Int>()
        var direct = 0
        for (n in 0 until FALLS) {
            val t0 = System.nanoTime()
            w.decided()
            if (w.way != CrpPath.DIRECT) w.direct()
            direct++
            val before = n % 4 == 0
            if (before) { w.net.cut(); LockSupport.parkNanos(random.nextInt(5_000) * 1_000L) }
            val call = async(Dispatchers.IO) {
                try {
                    val res = w.app.orch.connectionRegistry.execRun(w.s, "sh \"\$HOME/once.sh\" $n", totalMs = 10_000, tag = "health")
                    if (res == null) "none" else "done"
                } catch (e: ExecUnavailable) { e.reason.name }
            }
            if (!before) { LockSupport.parkNanos(random.nextInt(30_000) * 1_000L); w.net.cut() }
            val how = withTimeout(30_000) { call.await() }
            ended[n] = how; outcomes.merge(how, 1, Int::plus)
            if (n % 100 == 99) println("falls ${n + 1}: $outcomes")
            // crd lets whoever comes from loopback in ten times a second
            delay((115 - (System.nanoTime() - t0) / 1_000_000).coerceAtLeast(0))
        }
        delay(1_500)
        val ran = File(w.r.f.home, "ran").readTextOrEmpty().lines().filter { it.isNotEmpty() }.groupingBy { it.toInt() }.eachCount()
        println("falls through execRun: $FALLS, $direct direct, $outcomes, ran ${ran.size}, load ${File("/proc/loadavg").readText().trim()}")
        assertEquals(emptyMap(), ran.filterValues { it != 1 }, "commands that ran more than once")
        for (n in 0 until FALLS) if (ended[n] == "done") assertEquals(1, ran[n], "$n")
        assertNull(CrpProcessState.offReason(w.s))
        assertEquals(0, CrpProcessState.policy(w.s).strikes(System.nanoTime() / 1_000_000))
    }

    /** Typing, messages and commands while the paths change under them: each at most once, in order, and what is missing was told. */
    @Test fun inputWhileThePathsChangeArrivesAtMostOnce() {
        val w = World()
        w.direct(); w.live(); w.app.awaitReady()
        val random = java.util.Random(17)
        val messages = ArrayList<String>()
        val typed = ArrayList<String>()
        for (round in 0 until 40) {
            w.decided()
            for (k in 0 until 6) {
                val key = "<$round.$k>"
                typed += key
                w.app.orch.sendInput(w.a.name, key)
                w.note()
                if (k == 2) { val m = "m$round"; messages += m; w.app.orch.sendMessage(w.first.name, m) }
                if (k == random.nextInt(6)) { if (round % 3 == 0) w.ssh.cut(); w.net.cut() }
                Thread.sleep(random.nextInt(25).toLong())
            }
            val until = System.nanoTime() + 1_500_000_000L
            while (System.nanoTime() < until) { w.note(); Thread.sleep(20) }
        }
        waitUntil(90_000, "quiet again (${w.way}, ${w.phase()})") { w.way != null && (w.phase() == TermPhase.LIVE || !w.noShell()) }
        Thread.sleep(12_000)
        val got = Regex("<\\d+\\.\\d+>").findAll(w.a.raw()).map { it.value }.toList()
        val sent = w.first.texts()
        println("typed ${typed.size}, in the pane ${got.size}, bars ${w.told.size}; messages ${messages.size}, in the pane ${sent.size}, strip ${w.app.strip(w.first.name).size}")
        assertEquals(got.distinct(), got, "a key twice")
        assertEquals(typed.filter { it in got.toSet() }, got, "the order")
        assertTrue(got.size > typed.size / 4, "hardly any key went through")
        if (got.size < typed.size) assertTrue(w.told.isNotEmpty(), "keys are missing and nobody was told")
        assertEquals(sent.distinct(), sent, "a message twice")
        assertEquals(messages.filter { it in sent.toSet() }, sent)
        val strip = w.app.strip(w.first.name).map { it.text }.toSet()
        for (m in messages) assertTrue(m in sent || m in strip, "$m is missing and nobody was told: $strip")
    }

    @Test fun aDialogOnTheScreenGetsNoKeyFromAChangeOfThePath() {
        val w = World()
        w.direct(); w.live(); w.app.awaitReady()
        repeat(6) { n ->
            w.app.orch.sendMessage(w.a.name, "before $n")
            w.net.cut()
            w.a.openDialog()
            w.app.orch.sendMessage(w.a.name, "under the dialog $n")
            w.decided()
            waitUntil(60_000, "up again $n") { w.way != null }
            Thread.sleep(4_000)
            assertFalse(w.a.approved(), "round $n: ${w.a.raw()}")
            w.a.file("dialog").delete()
            waitUntil(10_000, "the box again") { "Do you want to proceed?" !in w.a.screen() }
        }
        assertEquals(w.a.texts().distinct(), w.a.texts())
    }

    /** A key hangs on the direct way; the tab then goes to a terminal over SSH, which types only once that key can come no more. */
    @Test fun whatHangsOnTheDirectPathIsNeverWrittenBehindTheNewTerminalsInput() {
        val w = World()
        w.direct(); w.live()
        w.net.stuck = true
        val t0 = System.nanoTime()
        w.app.orch.sendInput(w.a.name, "old")
        Thread.sleep(200)
        w.flags(*(ON - CommFlags.CRD_TERM).toTypedArray())
        Thread.sleep(500)
        assertTrue(InputFence.leftMs(w.s, w.a.name) > 0)
        waitUntil(60_000, "a shell over SSH (${w.app.tabs.getTab(w.a.name)?.status})") { !w.noShell() && w.app.tabs.getTab(w.a.name)?.status == SessionStatus.ACTIVE }
        val waited = (System.nanoTime() - t0) / 1_000_000
        println("the terminal over SSH came $waited ms behind the key")
        assertTrue(waited >= 5_000 + InputFence.KEY_WRITE_MS - 500, "$waited ms")
        w.net.stuck = false // what the way held arrives now
        w.app.orch.sendInput(w.a.name, "new")
        waitUntil(20_000, "the new keys") { "new" in w.a.raw() }
        Thread.sleep(3_000)
        assertEquals("new", w.a.raw())
    }

    /** An answer from a notification goes over SSH: while a key hangs on the direct way it is refused, never written before that key. */
    @Test fun anAnswerFromElsewhereNeverOvertakesAKeyThatHangsOnTheDirectPath() {
        val w = World()
        w.direct(); w.live(); w.app.awaitReady()
        val reply = replies(w)
        waitUntil(30_000, "SSH, which was cut for the move") { w.app.orch.execManager.session(w.s) != null }
        assertNull(reply("first"), "the way itself works")
        w.a.awaitSent(1)
        val typed = w.a.raw()
        w.app.orch.sendInput(w.a.name, "k"); waitUntil(10_000, "a key") { w.a.raw() == typed + "k" }
        val tab = w.app.tabs.getTab(w.a.name)!!
        waitUntil(5_000, "its answer") { InputFence.leftMs(w.s, w.a.name) == 0L }
        w.net.stuck = true
        w.app.orch.sendInput(w.a.name, "old")
        Thread.sleep(InputFence.ANSWER_MS + 300)
        assertTrue(InputFence.leftMs(w.s, "another-name", tab.id) > 0, "known by its tab")
        assertEquals(RefuseReason.OLD_INPUT, reply("new"))
        w.net.stuck = false
        waitUntil(20_000, "the old key") { w.a.raw() == typed + "kold" || InputFence.leftMs(w.s, w.a.name) == 0L }
        Thread.sleep(1_000)
        assertFalse("new" in w.a.raw(), w.a.raw())
    }

    /** A click goes down with the connection. Once the next one is up, over whatever way, an answer from a notification goes in at once. */
    @Test fun aClickLostWithTheDirectPathStopsNoAnswerAfterTheReturn() = aClickIsLost(paired = true)

    @Test fun aClickLostWithSshStopsNoAnswerAfterTheReturn() = aClickIsLost(paired = false)

    private fun aClickIsLost(paired: Boolean) {
        val w = World(pair = paired)
        if (paired) w.direct()
        w.live(); w.app.awaitReady()
        val reply = replies(w)
        waitUntil(30_000, "the exec transport") { w.app.orch.execManager.session(w.s) != null }
        val way = if (paired) w.net else w.ssh
        val before = w.conn!!.link()
        way.stuck = true
        w.app.orch.sendInput(w.a.name, "\u001b[<0;5;5M")
        waitUntil(2_000, "the click sent") { InputFence.leftMs(w.s, w.a.name) > 0 }
        way.cut(); way.stuck = false
        waitUntil(9_000, "the next connection") { w.conn?.link().let { it != null && it !== before } && w.app.orch.execManager.session(w.s) != null }
        assertTrue(InputFence.leftMs(w.s, w.a.name) > 0, "a terminal over SSH would still wait")
        assertNull(reply("answer"), "paired=$paired")
        w.a.awaitSent(1)
        assertEquals(listOf("answer"), w.a.texts())
    }

    /** What a notification's answer does: [com.clauderemote.session.service.ReplyGuard] asks the server over SSH and types there. Claude waits for a text. */
    private fun replies(w: World): (String) -> RefuseReason? {
        val name = java.util.Base64.getEncoder().encodeToString(w.a.name.toByteArray())
        File(w.r.f.home, ".cache/claude-remote/events").also { it.parentFile.mkdirs() }.appendText("claude-remote-ev stop $name ${System.currentTimeMillis()} 4242\n")
        return { text -> runBlocking { w.app.orch.claudeControlForTest.sendCheckedReply(w.a.name, ServerExpectation.Idle, text) } }
    }

    // ---- the same daemon, the same answers ----

    /** The commands of the app read the same over both ways; what differs in the environment is listed. */
    @Test fun aCommandAnswersTheSameOverBothWays() {
        val w = World()
        val reg = w.app.orch.connectionRegistry
        fun run(cmd: String) = runBlocking { reg.execRun(w.s, cmd, tag = "health") }!!
        val cmds = listOf(
            "echo \"\u017elu\u0165 k\u016f\u0148\"; exit 3", "pwd; umask; ulimit -n; id -u; echo \"\$HOME|\$SHELL|\$LANG|\$TERM|\$PATH\"",
            "printf 'a\\0b\\377' | od -c", "ls -la \"\$HOME/.claude-remote/bin\" | awk '{print \$1, \$NF}'", "tty; cat | wc -c",
        )
        val env = "env | grep -vE '^(_|SHLVL|PWD|OLDPWD)=' | cut -d= -f1 | sort"
        val ssh = cmds.map(::run); val sshEnv = run(env).stdout.lines().toSet()
        assertEquals(CrpPath.SSH, w.way)
        w.direct()
        val direct = cmds.map(::run); val directEnv = run(env).stdout.lines().toSet()
        assertEquals(CrpPath.DIRECT, w.way)
        for ((i, c) in cmds.withIndex()) assertEquals(ssh[i], direct[i], c)
        println("environment only over SSH: ${sshEnv - directEnv}, only directly: ${directEnv - sshEnv}")
        assertEquals(setOf("SSH_CLIENT", "SSH_CONNECTION"), sshEnv - directEnv)
        assertEquals(emptySet(), directEnv - sshEnv)
    }

    /** With `CRD_OLD_BIN` = a crd without a network entry (0.4.0): the lever is on, everything goes over SSH as before. */
    @Test fun anOlderCrdIsServedOverSsh() {
        val old = System.getenv("CRD_OLD_BIN")?.let(::File)
        assumeTrue("CRD_OLD_BIN is not set: no real old crd in this run", old != null)
        val w = World(binary = old, pair = false)
        assertEquals(CrpPath.SSH, w.way)
        w.app.orch.sendInput(w.a.name, "abc")
        waitUntil(10_000, "the keys") { w.a.raw() == "abc" }
        assertFalse(w.r.logs.any { "path=" in it })
        assertNull(CrpProcessState.offReason(w.s))
    }
}
