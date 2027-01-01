package com.clauderemote.session

import com.clauderemote.connection.Fallback
import com.clauderemote.connection.FallbackRunner
import com.clauderemote.connection.SshSessionHelper
import com.clauderemote.connection.TmuxManager
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.RemoteDirScan
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ConnectionRegistry
import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.ExecTransportManager
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import com.clauderemote.session.service.LinkState
import com.clauderemote.session.service.ManifestCommands
import com.clauderemote.session.service.Pace
import com.clauderemote.session.service.RemoteExec
import com.clauderemote.session.service.crp.FakeAttemptStore
import com.clauderemote.session.service.crp.FakeCrd
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.layer.CrpAttach
import com.clauderemote.session.service.crp.layer.CrpLayer
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crp.layer.TaggedExec
import com.clauderemote.session.service.crp.layer.WriteFence
import com.clauderemote.session.service.crp.welcomeWith
import com.clauderemote.session.service.term.FakeCrdTerminals
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import com.clauderemote.ui.scanRemoteFolders
import com.clauderemote.util.FileLogger
import com.clauderemote.util.LogShipper
import com.clauderemote.util.Stopwatch
import com.jcraft.jsch.FakeSession
import com.jcraft.jsch.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Batch B7, small commands over crd: the sites of the orchestrator, the launcher and the pickers. Each is run without crd,
 * with a daemon that answers, with one whose answer is lost, and the probes with one that says "nothing there". The daemon is
 * a [FakeCrd]; Stage A is the registry's exec ([exec]) and the transport of `withSession` ([ssh]).
 */
class CmdOverCrdSitesTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(120)

    private val server = SshServer(id = "srv-1", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p", defaultFolder = "/work")
    private val savedLog = FileLogger.platformLog
    private val rigs = ArrayList<Rig>()

    @BeforeTest fun setUp() { FileLogger.platformLog = { _, _, _, _ -> }; reset() }
    @AfterTest fun tearDown() { rigs.forEach { it.close() }; reset(); FileLogger.platformLog = savedLog }

    private fun reset() {
        CommFlags.resetForTest(); CrpProcessState.resetForTest(); WriteFence.resetForTest(); CommandFetcher.clearCache()
        SshSessionHelper.execChannelsProvider = null; SshSessionHelper.liveSessionProvider = null; SshSessionHelper.fallbackRunner = null
    }

    private data class Rpc(val tag: String, val cmd: String, val stdin: String, val exp: Boolean)

    /** One orchestrator with both ways. [stageA] and [daemon] answer a command; null = no way there / the answer is lost. */
    private inner class Rig(crd: Boolean, var stageA: (String) -> String?, var daemon: (String) -> String? = { null }) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        /** Every command Stage A got, in order: `exec` through the registry, `ssh` through `withSession`. */
        val a = CopyOnWriteArrayList<Pair<String, String>>()
        val rpcs = CopyOnWriteArrayList<Rpc>()
        /** The `ms` of each of [rpcs]. */
        val times = CopyOnWriteArrayList<Long>()
        @Volatile var rc = 0
        /** The daemon takes a command and never answers. */
        @Volatile var silent = false
        /** Milliseconds the clock of the layer ran ahead: the time crd took, without waiting for it. */
        @Volatile var crdTook = 0L
        /** The output of a Stage A command stays open until its channel is closed. */
        @Volatile var stageAHangs = false
        val tabs = TabManager()
        val storage = ServerStorage(FakeKeyValueStore()).also { it.addServer(server) }
        val o: SessionOrchestrator
        val fake = FakeCrd()

        val exec = object : RemoteExec {
            override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
                a += "exec" to cmd
                return ExecResult(stageA(cmd) ?: throw ExecUnavailable(ExecUnavailableReason.IO), 0)
            }
        }

        val session = FakeSession { _ ->
            object : com.jcraft.jsch.ChannelExec() {
                private lateinit var cmd: String
                override fun setCommand(command: String) { cmd = command }
                override fun setInputStream(`in`: java.io.InputStream?) {}
                private val gone = java.util.concurrent.CountDownLatch(1)
                override fun getInputStream(): java.io.InputStream = if (!stageAHangs) (stageA(cmd) ?: "").byteInputStream() else object : java.io.InputStream() {
                    override fun read(): Int { gone.await(30, java.util.concurrent.TimeUnit.SECONDS); return -1 }
                }
                override fun connect(connectTimeout: Int) { a += "ssh" to cmd; if (stageA(cmd) == null) throw com.jcraft.jsch.JSchException("channel is not opened.") }
                override fun getExitStatus(): Int = 0
                override fun isConnected(): Boolean = false
                override fun disconnect() { gone.countDown() }
            }
        }

        init {
            rigs += this
            reset()
            CommFlags.set(CommFlags.Raw(crdServers = setOf(server.id)))
            CommFlags.applyServerOn(server.id, setOf("crd-cmd"))
            o = SessionOrchestrator(storage, tabs, SessionStorage(FakeKeyValueStore()))
            o.connectionRegistry.remoteExec = exec
            SshSessionHelper.execChannelsProvider = null
            SshSessionHelper.fallbackRunner = object : FallbackRunner {
                override suspend fun <T> run(server: SshServer, block: suspend (Session) -> T): Fallback<T>? = Fallback(block(session))
            }
            o.connectionRegistry.crp?.close()
            o.connectionRegistry.crp = null
            if (crd) up()
        }

        private fun up() {
            val layer = CrpLayer(
                parent = scope, manager = Up, lease = { error("the test transport needs no lease") }, log = {}, windowReadable = { true },
                transportOf = { _, _ -> fake }, queuedBytes = { null }, evFactory = { null }, txFactory = { null },
            )
            layer.attach(CrpAttach(FakeAttemptStore(), "android-706cbd7b", { System.nanoTime() / 1_000_000 + crdTook }, "1.0.600"))
            o.connectionRegistry.crp = layer
            scope.launch { while (true) serve(fake.next(Long.MAX_VALUE / 2)) }
            assertTrue(layer.ensure(server.id))
            eventually("crd up") { layer.connection(server.id)?.let { it.state.value is CrpState.Up && it.link() != null } == true }
        }

        private fun serve(c: FakeCrd.Conn) = scope.launch {
            for (f in c.fromClient) when (f.type) {
                CrpType.HELLO -> c.welcomeWith(listOf("rpc.exec", "rpc.cmd"))
                CrpType.PING -> c.frame(CrpType.PONG, buildJsonObject { put("t", f.int("t")!!) })
                CrpType.RPC -> {
                    val cmd = f.str("cmd")!!
                    rpcs += Rpc(f.str("tag")!!, cmd, f.blob?.decodeToString().orEmpty(), f.int("exp") != null)
                    times += f.int("ms")!!
                    if (silent) continue
                    val out = daemon(cmd)
                    if (out == null) c.eof() else c.frame(CrpType.RPCRES, buildJsonObject {
                        put("id", f.int("id")!!); put("ok", true); put("part", 0); put("last", true); put("rc", rc)
                    }, out.toByteArray())
                }
                else -> Unit
            }
        }

        fun tab(id: String, name: String, folder: String = "/w", status: SessionStatus = SessionStatus.DISCONNECTED) =
            ClaudeSession(id = id, server = server, folder = folder, mode = ClaudeMode.YOLO, model = ClaudeModel.DEFAULT,
                tmuxSessionName = name, connectionType = ConnectionType.SSH, status = status).also { tabs.addTab(it) }

        fun close() { scope.cancel(); o.shutdownForTest() }
    }

    private object Up : ExecTransportManager {
        override fun ensure(serverId: String) {}
        override fun session(serverId: String): Session? = null
        override suspend fun await(serverId: String, ms: Long): Session? = null
        override fun state(serverId: String): StateFlow<LinkState> = MutableStateFlow(LinkState.Up("test"))
        override fun close(serverId: String) {}
        override fun onNetworkLost() {}
        override fun onNetworkAvailable() {}
        override fun generation(serverId: String): Long = 1
        override fun setKeepAlive(ms: Int) {}
    }

    private fun eventually(what: String, ms: Long = 10_000, ok: () -> Boolean) = runBlocking {
        try { withTimeout(ms) { while (!ok()) delay(10) } } catch (_: kotlinx.coroutines.TimeoutCancellationException) { kotlin.test.fail("never: $what") }
    }

    /** The registry and [com.clauderemote.session.service.crp.layer.CrpFirst] route the new tags (lane B of the batch). */
    private fun needsRouting() = org.junit.Assume.assumeTrue(
        "SKIPPED: this tree does not route the tags of rpc.cmd yet",
        ConnectionRegistry::class.java.methods.any { it.name.startsWith("cmdReady") },
    )

    // ---- the reads ----

    private val name = "claude-box-work"
    private fun entry(n: String) = """{"id":"$n","serverId":"srv-1","folder":"/home/u/$n","mode":"YOLO","model":"DEFAULT","tmuxSessionName":"$n"}"""
    private fun manifest(vararg n: String, tomb: String = "") = "$tomb\n${ManifestCommands.CLOSE_STATE_SEPARATOR}\n[${n.joinToString(",") { entry(it) }}]\n"
    private fun listing(vararg n: String) = n.joinToString("") { "$it|1|0|5|6\n" }
    private fun fresh(vararg n: String) = listing(*n) + "${TmuxManager.LISTING_END} 0\n[${entry("in-manifest")}]\n${TmuxManager.LISTING_RC} 0\n"
    private val commands = (1..12).joinToString("\n") { "/only-here-$it\tx\tUser" }
    private val uuid = "0f8e2c1a-1111-4222-8333-944455556666"
    private val dirs = "${RemoteDirScan.ROOT_MARKER}\n/home/u\n${RemoteDirScan.DIRS_MARKER}\n1700000000.5 /home/u/proj\n${RemoteDirScan.PROJ_MARKER}\n"
    private val dirsLs = "${RemoteDirScan.ROOT_MARKER}\n/home/u\n${RemoteDirScan.DIRS_MARKER}\n/home/u/bsd/\n"

    /** A read: its tag, the [way] of its Stage A, the one command, an answer and what the caller makes of it. */
    private inner class Site(val tag: String, val way: String, val cmd: String, val answer: String, val want: Any?, val call: suspend Rig.() -> Any?)

    private val sites = listOf(
        Site(TaggedExec.MANIFEST_READ, "exec", ManifestCommands.serverSnapshot(), manifest(name), "/home/u/$name") { o.manifestEntryFor(server, name)?.folder },
        Site(TaggedExec.CLOSED_LIST, "ssh", ManifestCommands.readClosed(RecentlyClosed.READ_LIMIT),
            "{\"tmuxName\":\"x\"}\n\n${ManifestCommands.CLOSED_END}\n", true) { o.readClosedRecords(server, allowFresh = false) is ClosedRead.Ok },
        Site(TaggedExec.SESS_LIST, "ssh", TmuxManager.listSessionsCommand(), listing(name, "b"), listOf(name, "b")) {
            TmuxManager.scanSessions(server, setOf(name))?.map { it.name }
        },
        Site(TaggedExec.SESS_LIST, "ssh", TmuxManager.freshNameListingCommand(), fresh(name), setOf(name, "in-manifest")) {
            TmuxManager.freshNameListing(server, setOf(name), 3_000, allowFresh = false).names
        },
        Site(TaggedExec.DIR_LIST, "ssh", RemoteDirScan.command("~"), dirs, listOf("~/proj")) { scanRemoteFolders(server, "~").allEntries().map { it.path } },
        Site(TaggedExec.HISTORY_LIST, "ssh", ClaudeHistoryScanner.buildCommand(), "TOTAL:7\n$uuid\t5\t/w\thi\n${ClaudeHistoryScanner.END}\n", 7 to listOf(uuid)) {
            ClaudeHistoryScanner.scan(server).let { r -> r.totalCount to r.sessions.map { it.uuid } }
        },
        Site(TaggedExec.CMDS_LIST, "ssh", CommandFetcher.SCAN_SCRIPT, commands, true) {
            tab("t1", name)
            o.connectionRegistry.putSsh("t1", BudgetFixture.connectedManager(storage, session))
            o.fetchCommands("t1").any { it.command == "/only-here-3" }
        },
        Site(TaggedExec.CMDS_LIST, "exec", CommandFetcher.SCAN_SCRIPT, commands, true) {
            // a tab whose terminal goes through crd has no shell of its own
            o.execEnsureHook = {}
            o.connectionRegistry.crdTerminals = FakeCrdTerminals()
            tab("t1", name)
            o.setTerminalShown(true)
            tabs.switchTab("t1")
            o.reconnectSession("t1")
            assertNull(o.getConnection("t1"))
            o.fetchCommands("t1").any { it.command == "/only-here-3" }
        },
        Site(TaggedExec.PANE_PROBE, "exec", ClaudeConfig.paneFolderProbe(name, "work"), "claude|/home/u|missing\n", "/home/u") {
            o.folderForRestart("t1", tab("t1", name, folder = "work"))
        },
    )

    /** What Stage A got of [s]; a tab that was connected on the way there has commands of its own. */
    private fun Rig.asked(s: Site) = if (s.cmd == CommandFetcher.SCAN_SCRIPT) a.filter { it.second == s.cmd } else a.toList()
    private fun Rig.told(s: Site) = if (s.cmd == CommandFetcher.SCAN_SCRIPT) rpcs.filter { it.cmd == s.cmd } else rpcs.toList()

    private fun <T> Rig.go(body: suspend Rig.() -> T): T = runBlocking { withTimeout(60_000) { body() } }

    @Test fun withoutCrdEverySiteSendsItsOneCommandTheWayItAlwaysDid() {
        for (s in sites) {
            val r = Rig(crd = false, stageA = { if (it == s.cmd) s.answer else "" })
            assertEquals(s.want, r.go(s.call), "${s.tag} ${s.way}")
            assertEquals(listOf(s.way to s.cmd), r.asked(s), s.tag)
        }
    }

    @Test fun overCrdEverySiteSendsTheSameCommandAndOpensNoChannel() {
        needsRouting()
        for (s in sites) {
            val r = Rig(crd = true, stageA = { "" }, daemon = { if (it == s.cmd) s.answer else "" })
            assertEquals(s.want, r.go(s.call), "${s.tag} ${s.way}")
            assertEquals(listOf(Rpc(s.tag, s.cmd, "", false)), r.told(s))
            assertEquals(emptyList(), r.asked(s), s.tag)
        }
    }

    @Test fun aLostAnswerIsAskedForOnceOnStageA() {
        needsRouting()
        for (s in sites) {
            val r = Rig(crd = true, stageA = { if (it == s.cmd) s.answer else "" }, daemon = { null })
            assertEquals(s.want, r.go(s.call), "${s.tag} ${s.way}")
            assertEquals(1, r.rpcs.count { it.cmd == s.cmd }, s.tag)
            assertEquals(listOf(s.way to s.cmd), r.asked(s), s.tag)
        }
    }

    // ---- answers that say "nothing there" ----

    /** What a daemon says that sees less than the box has, per site; the truth on Stage A is the site's own answer. */
    private fun less(s: Site): List<String> = when (s.cmd) {
        ManifestCommands.serverSnapshot() -> listOf(manifest("other"), manifest(name, tomb = name), manifest(), "garbage")
        TmuxManager.listSessionsCommand() -> listOf("", listing("b"))
        TmuxManager.freshNameListingCommand() -> listOf(fresh(), fresh("b"), "", listing(name) + "${TmuxManager.LISTING_END} 0\n\n${TmuxManager.LISTING_RC} 124\n")
        ClaudeConfig.paneFolderProbe(name, "work") -> listOf("", "\n")
        else -> emptyList()
    }

    @Test fun aNegativeAnswerOfTheDaemonIsConfirmedOnStageA() {
        needsRouting()
        assertEquals(4, sites.count { less(it).isNotEmpty() })
        for (s in sites) for (no in less(s)) {
            val r = Rig(crd = true, stageA = { if (it == s.cmd) s.answer else "" }, daemon = { no })
            assertEquals(s.want, r.go(s.call), "${s.tag}: $no")
            assertEquals(1, r.rpcs.size, "${s.tag}: crd was asked")
            assertEquals(listOf(s.way to s.cmd), r.asked(s), s.tag)
            assertFalse(CrpProcessState.isParityOff(server.id, s.tag), "${s.tag}: once may be a change in between")
        }
    }

    @Test fun aNegativeAnswerNobodyCouldConfirmIsNoAnswer() {
        needsRouting()
        for (s in sites) for (no in less(s)) {
            val r = Rig(crd = true, stageA = { null }, daemon = { no })
            r.o.manifestFallbackRead = { null }
            val got = r.go { try { call(s) } catch (_: Exception) { "threw" } }
            // no entry; no listing, never "no sessions"; the tab's own folder
            val want: Any? = when (s.tag) { TaggedExec.PANE_PROBE -> "work"; TaggedExec.SESS_LIST -> "threw"; else -> null }
            assertEquals(want, got, "${s.tag}: $no")
        }
    }

    private suspend fun Rig.call(s: Site): Any? = s.call(this)

    /** The read is shared with the next lookups: it counts only when it has every open tab of the server. */
    @Test fun aManifestThatLacksAnotherOpenTabIsConfirmedToo() {
        needsRouting()
        for (no in listOf(manifest(name), manifest(name, "claude-box-two", tomb = "claude-box-two"))) {
            val r = Rig(crd = true, stageA = { manifest(name, "claude-box-two") }, daemon = { no })
            r.tab("t2", "claude-box-two")
            assertEquals("/home/u/$name", r.go { o.manifestEntryFor(server, name) }?.folder)
            assertEquals(1, r.a.size)
            assertEquals("/home/u/claude-box-two", r.go { o.manifestEntryFor(server, "claude-box-two") }?.folder, "from the confirmed read")
            assertEquals(1, r.a.size)
        }
    }

    @Test fun withoutCrdACommandThatFailsStillReadsAsNoSessionsAndAListingForANameThrows() {
        val r = Rig(crd = false, stageA = { null })
        assertEquals(emptyList(), r.go { TmuxManager.scanSessions(server, setOf(name)) })
        kotlin.test.assertFailsWith<Exception> { r.go { TmuxManager.freshNameListing(server, emptySet(), 3_000, allowFresh = false) } }
    }

    @Test fun aListingForANameWithoutATransportPaysNoHandshakeUnlessAllowed() {
        val r = Rig(crd = false, stageA = { fresh(name) })
        SshSessionHelper.fallbackRunner = null
        val e = kotlin.test.assertFailsWith<ExecUnavailable> { r.go { TmuxManager.freshNameListing(server, emptySet(), 3_000, allowFresh = false) } }
        assertEquals(ExecUnavailableReason.NOT_UP, e.reason)
        // port 1 refuses: the fresh connection was tried
        kotlin.test.assertFailsWith<com.jcraft.jsch.JSchException> { r.go { TmuxManager.freshNameListing(server, emptySet(), 3_000, allowFresh = true) } }
        assertEquals(ClosedRead.Skipped, r.go { o.readClosedRecords(server, allowFresh = false) })
    }

    @Test fun theLauncherPassesItsTabsToBothListings() {
        val app = File("src/commonMain/kotlin/com/clauderemote/ui/App.kt").readText()
        assertTrue("TmuxManager.scanSessions(server, openNames(server))?.map { RemoteSession(server, it) }" in app)
        assertTrue("fun openNames(server: SshServer): Set<String> =\n        tabManager.tabs.value.filter { it.server.id == server.id }.map { it.tmuxSessionName }.toSet()" in app)
        assertFalse("listSessionsCommand" in app)
    }

    /** `pruneStaleTabs` forgets by what it reads: never over crd, whatever crd would say. */
    @Test fun thePruneNeverAsksCrd() {
        needsRouting()
        val r = Rig(crd = true, stageA = { null }, daemon = { manifest("other") })
        val forgot = ArrayList<String>()
        r.o.forgetForPrune = { forgot += it }
        val t = r.tab("t1", name)
        assertEquals(0, r.go { o.pruneStaleTabs(server, listOf(t)) }, "Stage A gave no answer: nothing is forgotten")
        r.stageA = { manifest("other") }
        assertEquals(1, r.go { o.pruneStaleTabs(server, listOf(t)) })
        assertEquals(0, r.rpcs.size)
        assertEquals(listOf("t1"), forgot)
    }

    // ---- a daemon that is silent ----

    /** The time crd took comes off Stage A's, also where the place has no time limit of its own. */
    @Test fun stageAGetsOnlyTheRestOfTheTime() {
        needsRouting()
        val calls = listOf<Triple<String, Long, suspend Rig.() -> Any?>>(
            Triple("closed.list", 10_000) { o.readClosedRecords(server, allowFresh = false).also { assertEquals(ClosedRead.Unknown, it) } },
            Triple("sess.list", 10_000) { assertNull(TmuxManager.scanSessions(server, setOf(name)), "never \"no sessions\"") },
            Triple("sess.list for a name", 20_000) { TmuxManager.freshNameListing(server, setOf(name), 20_000, allowFresh = false) },
            Triple("dir.list", 15_000) { scanRemoteFolders(server, "~") },
            Triple("cmds.list", 15_000) {
                assertEquals(CommandFetcher.FALLBACK_COMMANDS, CommandFetcher.fetchCommands(BudgetFixture.connectedManager(storage, session), server.id))
            },
        )
        for ((what, total, call) in calls) {
            val r = Rig(crd = true, stageA = { "" })
            r.stageAHangs = true
            r.daemon = { r.crdTook += total - 2_000; null }
            val t0 = System.nanoTime()
            r.go { try { call() } catch (_: java.io.IOException) { null } }
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertEquals(1, r.a.size, what)
            assertTrue(ms in 1_500..7_000, "$what: Stage A had 2 s, the call took $ms ms")
        }
    }

    /** With the answer missing the session would be made again (`Rebuild`), although another device closed it. */
    @Test fun aSilentCrdNeverBringsBackASessionClosedElsewhere() {
        needsRouting()
        val state = "${ManifestCommands.TOMBSTONED_PREFIX}1\n${ManifestCommands.CLOSE_STATE_SEPARATOR}\n[]\n"
        val r = Rig(crd = true, stageA = { if (it == ManifestCommands.closeState(name)) state else null })
        r.silent = true
        r.tab("t1", name)
        val shell = BudgetFixture.connectedManager(r.storage, r.session)
        r.o.connectionRegistry.putSsh("t1", shell)
        val decision = r.go {
            var read: com.clauderemote.session.service.RemoteCloseState? = null
            var asked = false
            suspend fun state() = if (asked) read else o.persistence.fetchCloseState(shell, name).also { read = it; asked = true }
            TmuxLaunchDecider.decide(
                isNew = false, checkClosedElsewhere = true, hasClaudeSessionId = true, tmuxExists = { false },
                tombstoned = { state()?.tombstoned == true }, stillTracked = { state()?.tracked ?: true }, hasLivePeers = { true }, hasTranscript = { true },
            )
        }
        assertEquals(listOf(TaggedExec.CLOSE_STATE), r.rpcs.map { it.tag })
        assertEquals(TmuxLaunchDecision.ForgetClosedElsewhere, decision)
    }

    // ---- a history that is not whole (C-12) ----

    private val row1 = "$uuid\t5\t/w\thi\n"
    private val row2 = "1f8e2c1a-1111-4222-8333-944455556666\t4\t/w2\tho\n"

    private fun Rig.history() = go { ClaudeHistoryScanner.scan(server) }.let { r -> Triple(r.totalCount, r.sessions.map { it.cwd }, r.complete) }

    @Test fun aHistoryWithoutItsEndIsAskedForOnceOnStageA() {
        needsRouting()
        val r = Rig(crd = true, stageA = { "TOTAL:2\n$row1$row2${ClaudeHistoryScanner.END}\n" }, daemon = { "TOTAL:2\n$row1" })
        repeat(3) { assertEquals(Triple(2, listOf("/w", "/w2"), true), r.history()) }
        assertEquals(3, r.a.size); assertEquals(3, r.rpcs.size, "no parity mismatch: crd is asked each time")
        r.stageA = { "TOTAL:2\n$row2$uuid\t5\t/cut" }
        assertEquals(Triple(2, listOf("/w", "/w2"), false), r.history(), "what came from both, without the row cut in its path")
        assertEquals(4, r.a.size)
        r.stageA = { null }
        assertEquals(Triple(2, listOf("/w"), false), r.history())
    }

    /** The scan of a large server takes well over 7 s: what a cut after 10 s left was "incomplete" on every opening. */
    @Test fun aHistoryHasTimeForALargeServer() {
        needsRouting()
        val r = Rig(crd = true, stageA = { null }, daemon = { "TOTAL:1\n$row1${ClaudeHistoryScanner.END}\n" })
        assertEquals(Triple(1, listOf("/w"), true), r.history())
        assertTrue(r.times.single() >= 25_000, "crd has ${r.times.single()} ms")
    }

    @Test fun withoutCrdAHistoryWithoutItsEndIsIncompleteToo() {
        val r = Rig(crd = false, stageA = { "TOTAL:2\n$row1" })
        assertEquals(Triple(2, listOf("/w"), false), r.history())
        assertEquals(1, r.a.size, "the same way is not asked twice")
        r.stageA = { null }
        assertEquals(Triple(0, emptyList(), false), r.history(), "no answer is not an empty history")
        assertTrue(r.go { ClaudeHistoryScanner.scan(server) }.failed, "nor a list cut short")
    }

    @Test fun theHistoryScreenTellsAnIncompleteListApartFromAnEmptyOne() {
        assertEquals("Seznam je neúplný: box, nas", com.clauderemote.ui.historyIncompleteText(listOf("box", "nas")))
        val screen = File("src/commonMain/kotlin/com/clauderemote/ui/HistoryScreen.kt").readText()
        assertTrue("if (incomplete.isNotEmpty() && !loading) {" in screen)
        assertTrue("if (failedServers.isEmpty() && incomplete.isEmpty()) item(key = \"empty\")" in screen, "never \"none found\"")
        val app = File("src/commonMain/kotlin/com/clauderemote/ui/App.kt").readText()
        assertTrue("history = mergeHistory(history, results)" in app && "incomplete = history.incomplete," in app)
    }

    // ---- a server without GNU find ----

    @Test fun aServerWithoutGnuFindIsListedOnTheSameTransport() {
        val main = RemoteDirScan.command("~"); val ls = RemoteDirScan.fallbackCommand("~")
        var sessions = 0
        val r = Rig(crd = false, stageA = { if (it == ls) dirsLs else "" })
        val runner = SshSessionHelper.fallbackRunner!!
        SshSessionHelper.fallbackRunner = object : FallbackRunner {
            override suspend fun <T> run(server: SshServer, block: suspend (Session) -> T): Fallback<T>? { sessions++; return runner.run(server, block) }
        }
        assertEquals(listOf("~/bsd"), r.go { scanRemoteFolders(server, "~") }.allEntries().map { it.path })
        assertEquals(listOf("ssh" to main, "ssh" to ls), r.a.toList())
        assertEquals(1, sessions, "one transport for both")
    }

    @Test fun overCrdTheSecondListingGoesOverCrdToo() {
        needsRouting()
        val ls = RemoteDirScan.fallbackCommand("~")
        val r = Rig(crd = true, stageA = { error("Stage A got $it") }, daemon = { if (it == ls) dirsLs else "" })
        assertEquals(listOf("~/bsd"), r.go { scanRemoteFolders(server, "~") }.allEntries().map { it.path })
        assertEquals(listOf(TaggedExec.DIR_LIST, TaggedExec.DIR_LIST), r.rpcs.map { it.tag })
    }

    // ---- the slash commands ----

    /** C-13. */
    @Test fun theBuiltInCommandsAreNeverKeptInPlaceOfTheServersOwn() {
        for (bad in listOf<String?>(null, "", "sh: not a command\n")) {
            CommandFetcher.clearCache()
            var answer = bad
            val run: suspend (String) -> String? = { answer }
            assertEquals(CommandFetcher.FALLBACK_COMMANDS, runBlocking { CommandFetcher.fetchCommands("a", run) }, "$bad")
            assertEquals(CommandFetcher.FALLBACK_COMMANDS, runBlocking { CommandFetcher.fetchCommands("a") { throw java.io.IOException("cut") } })
            answer = commands
            assertTrue(runBlocking { CommandFetcher.fetchCommands("a", run) }.any { it.command == "/only-here-3" }, "the next opening asks again")
            answer = null
            assertTrue(runBlocking { CommandFetcher.fetchCommands("a", run) }.any { it.command == "/only-here-3" }, "a real answer is kept")
        }
    }

    @Test fun aShortAnswerOfTheServerIsKeptAndNotAskedForAgain() {
        for (n in listOf(1, 7, 10)) {
            CommandFetcher.clearCache()
            var asked = 0
            repeat(2) {
                assertEquals(CommandFetcher.FALLBACK_COMMANDS, runBlocking {
                    CommandFetcher.fetchCommands("a") { asked++; (1..n).joinToString("\n") { "/few-$it\tx\tUser" } }
                })
            }
            assertEquals(1, asked, "$n commands")
        }
    }

    @Test fun aShortAnswerOfOneServerSaysNothingAboutAnother() {
        CommandFetcher.clearCache()
        fun fetch(serverId: String?, answer: String) = runBlocking { CommandFetcher.fetchCommands(serverId) { answer } }
        assertEquals(CommandFetcher.FALLBACK_COMMANDS, fetch("a", "/few\tx\tUser"))
        assertEquals(CommandFetcher.FALLBACK_COMMANDS, fetch(null, "/few\tx\tUser"))
        assertTrue(fetch("b", commands).any { it.command == "/only-here-3" }, "the other server is asked")
    }

    @Test fun aShellWhoseServerIsNotKnownNeverUsesCrd() {
        needsRouting()
        val r = Rig(crd = true, stageA = { commands }, daemon = { error("crd got it") })
        val shell = BudgetFixture.connectedManager(r.storage, r.session)
        assertTrue(r.go { CommandFetcher.fetchCommands(shell, null) }.any { it.command == "/only-here-3" })
        assertEquals(listOf("ssh" to CommandFetcher.SCAN_SCRIPT), r.a.toList())
        assertEquals(0, r.rpcs.size)
    }

    // ---- ★ ----

    private fun ack(vararg n: String) = "${ManifestCommands.FAV_BEGIN}\n${n.joinToString("") { "FAV $it\n" }}\n${ManifestCommands.FAV_END} rc=0\n"

    /** Time for [WriteFence] only; its waiters look at it once a second. */
    private fun fenceClock(): (Long) -> Unit {
        val now = java.util.concurrent.atomic.AtomicLong()
        WriteFence.clock = Stopwatch({ now.get() }, { now.get() })
        return { now.addAndGet(it) }
    }

    @Test fun aMarkIsWrittenTheWayItAlwaysWasWithoutCrd() {
        val r = Rig(crd = false, stageA = { ack(name) })
        r.o.favorites.set(server.id, name, add = true)
        eventually("answered") { !r.o.favorites.writing(server.id) }
        r.o.favorites.afterRename(server.id, name, "new", null)
        eventually("moved") { !r.o.favorites.writing(server.id) }
        assertEquals(listOf("exec" to ManifestCommands.favoriteWrite(name, true), "exec" to ManifestCommands.favoriteMove(name, "new")), r.a.toList())
    }

    @Test fun aMarkWaitsForAnEarlierWriteThatMayStillRunWhicheverWayItGoes() {
        val r = Rig(crd = false, stageA = { ack(name) })
        val later = fenceClock()
        WriteFence.sent(server.id, "fav", 5_000)
        r.o.favorites.set(server.id, "claude-box-other", add = true)
        Thread.sleep(300)
        r.o.favorites.set(server.id, "claude-box-other", add = false)
        r.o.favorites.set(server.id, name, add = true)
        later(6_900)
        Thread.sleep(1_300)
        assertEquals(0, r.a.size)
        later(200)
        eventually("written") { r.o.favorites.isPriority(server.id, name) && !r.o.favorites.writing(server.id) }
        assertEquals(listOf("exec" to ManifestCommands.favoriteWrite(name, true)), r.a.toList(), "a mark taken back meanwhile is not sent")
    }

    @Test fun overCrdAMarkIsWrittenThereWithItsTimeLimit() {
        needsRouting()
        val r = Rig(crd = true, stageA = { error("Stage A got $it") }, daemon = { if ("O=" in it) ack("new") else ack(name) })
        r.o.favorites.set(server.id, name, add = true)
        eventually("answered") { !r.o.favorites.writing(server.id) }
        r.o.favorites.afterRename(server.id, name, "new", null)
        eventually("moved") { !r.o.favorites.writing(server.id) }
        assertEquals(listOf(Rpc(TaggedExec.FAV_WRITE, ManifestCommands.favoriteWrite(name, true), "", true),
            Rpc(TaggedExec.FAV_MOVE, ManifestCommands.favoriteMove(name, "new"), "", true)), r.rpcs.toList())
        assertEquals(mapOf(server.id to setOf("new")), r.o.favorites.state.value)
    }

    /** C-5: the lost add is not repeated on any way, and the opposite tap goes out only once the add cannot run any more. */
    @Test fun aLostMarkIsNotRepeatedAndTheOppositeTapWinsBehindIt() {
        needsRouting()
        val file = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
        fun apply(cmd: String): String {
            if (cmd == ManifestCommands.favoriteWrite(name, true)) file += name else file -= name
            return ack(*file.toTypedArray())
        }
        val r = Rig(crd = true, stageA = ::apply, daemon = { null })
        val later = fenceClock()
        r.o.favorites.set(server.id, name, add = true)
        eventually("lost, shown as before") { r.rpcs.size == 1 && !r.o.favorites.isPriority(server.id, name) }
        assertEquals(0, r.a.size)
        r.o.favorites.set(server.id, name, add = false)
        Thread.sleep(1_300)
        assertEquals(1, r.rpcs.size + r.a.size, "held back")
        r.daemon = ::apply
        apply(ManifestCommands.favoriteWrite(name, true)) // the add lands late
        later(7_100)
        eventually("removed") { !r.o.favorites.writing(server.id) && r.rpcs.size + r.a.size == 2 }
        assertEquals(emptySet<String>(), file.toSet())
    }

    // ---- the log ----

    private val append = LogShipper.remoteAppendCommand("app")

    @Test fun withoutCrdTheLogHasNoWayOverItAndGoesInOneUntaggedCall() {
        val r = Rig(crd = false, stageA = { "" })
        assertNull(r.o.logOverCrd(), "no tab, no server")
        r.tab("t1", name)
        assertNull(r.o.logOverCrd())
        assertTrue(r.go { o.shipLogChunk(append, ByteArray(40_000)) })
        assertEquals(listOf("exec" to append), r.a.toList())
        val src = File("src/commonMain/kotlin/com/clauderemote/session/SessionOrchestrator.kt").readText()
        assertTrue("            execFlush = ::shipLogChunk,\n            crdFlush = ::logOverCrd,\n            holdMs = ::logHoldMs,\n" in src)
    }

    @Test fun theLogWaitsForAPieceThatMayStillRunOnItsServerOnly() {
        val r = Rig(crd = false, stageA = { "" })
        val later = fenceClock()
        assertEquals(0, r.o.logHoldMs())
        r.tab("t1", name)
        WriteFence.sent("other", "logship", 5_000); WriteFence.sent(server.id, "fav", 5_000)
        assertEquals(0, r.o.logHoldMs())
        WriteFence.sent(server.id, "logship", 5_000)
        assertEquals(7_000, r.o.logHoldMs())
        later(7_000)
        assertEquals(0, r.o.logHoldMs())
    }

    @Test fun aPieceOfTheLogArrivedOnlyWithACleanAnswerAndNeverGoesTheOtherWay() {
        needsRouting()
        val r = Rig(crd = true, stageA = { error("Stage A got $it") }, daemon = { "" })
        r.tab("t1", name)
        eventually("crd takes the log") { r.o.logOverCrd() != null }
        val send = r.o.logOverCrd()!!
        assertTrue(r.go { send(append, "a\n".toByteArray()) })
        assertEquals(listOf(Rpc(TaggedExec.LOGSHIP, append, "a\n", true)), r.rpcs.toList())
        r.rc = 1
        assertFalse(r.go { send(append, "b\n".toByteArray()) }, "a failed append")
        assertEquals(0, r.o.logHoldMs(), "it certainly ended")
        r.daemon = { null }
        assertFalse(r.go { send(append, "c\n".toByteArray()) }, "a lost answer")
        assertTrue(r.o.logHoldMs() > 2_000, "${r.o.logHoldMs()}")
        assertEquals(3, r.rpcs.size)
    }
}
