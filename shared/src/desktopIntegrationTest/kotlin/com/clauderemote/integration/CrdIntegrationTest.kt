package com.clauderemote.integration

import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecTransportManager
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.GatedExecChannels
import com.clauderemote.session.service.GitStatusService
import com.clauderemote.session.service.LinkState
import com.clauderemote.session.service.ManifestCommands
import com.clauderemote.session.service.PooledRemoteExec
import com.clauderemote.session.service.RemoteOpsService
import com.clauderemote.session.service.TmuxProbes
import com.clauderemote.session.service.crp.conn.CrpKeyValueStore
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.layer.CrpAttach
import com.clauderemote.session.service.crp.layer.CrpLayer
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crp.layer.CrpRouted
import com.clauderemote.session.service.crp.layer.TaggedExec
import com.clauderemote.session.service.crp.transport.CrdCommand
import com.clauderemote.session.service.crp.transport.JschCrpPipe
import com.clauderemote.session.service.crp.transport.JschExecChannel
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * B2a C8 (zadání 2I, D8, KK-10, E1a, E6): the app's CRP path against the REAL crd (`CRD_BIN`, built by `crd/build.sh`;
 * in CI by the `test` job itself) behind a real sshd with `MaxSessions 10`. The daemon runs in crd's test mode on the
 * fixture's private root (`CRD_TEST_ROOT`, HOME and TMUX_TMPDIR under it, no systemd, no D-Bus), never on the box.
 * `~/.claude-remote/crd/bin/crd` of the fixture's HOME is a small script that runs the copied binary in that test mode
 * (no symlink out of the root). Without `CRD_BIN` the class is skipped locally and FAILS in CI.
 */
class CrdIntegrationTest {
    @get:org.junit.Rule val perTestTimeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(240)

    @get:org.junit.Rule val dumpOnFailure = object : org.junit.rules.TestWatcher() {
        override fun failed(e: Throwable?, description: org.junit.runner.Description?) {
            println("---- CRP lines of ${description?.methodName} ----\n" + logs.takeLast(80).joinToString("\n"))
            daemonOut?.let { println("---- crd serve ----\n" + it.readTextOrEmpty().takeLast(4000)) }
        }
    }

    @get:org.junit.Rule val name = org.junit.rules.TestName()

    private val server = "srv-crd"
    /** The crd flag of [server] as the layer reads it at every call (the OFF/ON cycle of P3/P5 flips it). */
    @Volatile private var crdOnNow = true
    private val store = ConcurrentHashMap<String, String>()
    private var fixture: SshdFixture? = null
    private var daemon: Process? = null
    private var daemonOut: File? = null
    private var session: Session? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val logs = CopyOnWriteArrayList<String>()
    private lateinit var f: SshdFixture
    private lateinit var channels: GatedExecChannels
    private lateinit var exec: PooledRemoteExec
    private lateinit var layer: CrpLayer
    private lateinit var mgr: Manager
    /** CRP leases the layer asked for (R1: none while a stuck shim holds one). */
    private val crpLeases = AtomicInteger()

    private class Manager(private val s: Session) : ExecTransportManager {
        override fun ensure(serverId: String) {}
        override fun session(serverId: String): Session? = s.takeIf { it.isConnected }
        override suspend fun await(serverId: String, ms: Long): Session? = session(serverId)
        override fun state(serverId: String): StateFlow<LinkState> = MutableStateFlow(LinkState.Up("test"))
        override fun close(serverId: String) {}
        override fun onNetworkLost() {}
        override fun onNetworkAvailable() {}
        override fun generation(serverId: String): Long = 1
        override fun setKeepAlive(ms: Int) {}
        /** Dodatek B2a-4 R1: every closeStuck asked of the fixture's transport (it is never replaced here). */
        val stuck = AtomicInteger()
        override fun closeStuck(serverId: String, gen: Long): Boolean { stuck.incrementAndGet(); return false }
    }

    private fun memoryStore(m: MutableMap<String, String> = ConcurrentHashMap()): CrpKeyValueStore =
        CrpKeyValueStore(read = { m[it] }, writeSync = { k, v -> m[k] = v })

    @Before fun setUp() {
        assumeTrue(SshdFixture.unsupportedReason ?: "", SshdFixture.isSupported)
        val bin = System.getenv("CRD_BIN")?.let(::File)?.takeIf { it.canExecute() }
        if (bin == null) {
            if (System.getenv("CI") != null) fail("CRD_BIN is not set or not executable: CI must build crd for this test (tests.yml)")
            assumeTrue("CRD_BIN not set (build it with crd/build.sh)", false)
        }
        CrpProcessState.resetForTest()
        // P3/P5: sshd reaps every command 300 ms after its output ended — a slot given back at our own CLOSE shows up there
        val reap = if (name.methodName == CYCLE_TEST) 300L else 0L
        f = SshdFixture.start("MaxSessions 10\n", reapDelayMs = reap).also { fixture = it }
        f.startTmuxServer()
        // as ExecRoutingIntegrationTest: `ps` shows only this sandbox's processes, so the reconcile probe never reads the
        // config dirs of the box's LIVE claude processes (and its claude section does not change with them between reads).
        // Q6: by the fixture's process tree (sshd, the private tmux server, the daemon's pidfile), never another's environ
        f.writeSandboxPs(File(f.root, "crd.pid"))
        File(f.root, ".crd-test-root").writeText("")
        val real = File(f.root, "crd-real")
        bin!!.copyTo(real, overwrite = true)
        real.setExecutable(true, true)
        installShim(real, slowMs = if (name.methodName == CYCLE_TEST) 300 else 0)
        // RA-7: the daemon in another (private) tmux environment than the shell of sshd's exec
        startDaemon(real, tmuxTmpDir = if (name.methodName == OTHER_TMUX_TEST) File(f.root, "sock-daemon").apply { mkdirs() } else f.tmuxTmpDir)
        session = f.openRawSession()
        val m = Manager(session!!).also { mgr = it }
        channels = GatedExecChannels(m, crdOn = { true })
        exec = PooledRemoteExec(channels)
        layer = CrpLayer(
            parent = scope, manager = m, lease = { crpLeases.incrementAndGet(); channels.leaseCrp(it) }, crdOn = { crdOnNow }, crdFlow = { null },
            log = { logs += it },
        )
        layer.attach(CrpAttach(memoryStore(store), "desktop-d14d0402", { System.nanoTime() / 1_000_000 }, "1.0.600"))
    }

    @After fun tearDown() {
        runCatching { layer.close() }
        scope.cancel()
        runCatching { session?.disconnect() }
        daemon?.let { p -> p.destroy(); if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly() }
        fixture?.close()
        CrpProcessState.resetForTest()
    }

    /** `bin/crd` of the fixture's HOME: the copied binary in crd's test mode on the fixture root. */
    private fun installShim(real: File, slowMs: Int = 0) {
        val bin = File(f.home, ".claude-remote/crd/bin").apply { mkdirs() }
        // slowMs: a slowed path (the shim starts the binary that much later), so an OFF lands while the attempt still opens
        val pause = if (slowMs > 0) "sleep ${"%.3f".format(java.util.Locale.ROOT, slowMs / 1000.0)}\n" else ""
        File(bin, "crd").apply {
            writeText("#!/bin/sh\n${pause}CRD_TEST_ROOT='${f.root.absolutePath}'\nexport CRD_TEST_ROOT\nexec '${real.absolutePath}' \"\$@\"\n")
            setExecutable(true, true)
        }
    }

    private fun startDaemon(real: File, tmuxTmpDir: File = f.tmuxTmpDir) {
        val xdg = File(f.root, "xdg").apply { mkdirs(); setReadable(true, true); setWritable(true, true); setExecutable(true, true) }
        val out = File(f.root, "crd-serve.out").also { daemonOut = it }
        val pb = ProcessBuilder(real.absolutePath, "serve").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.to(out))
        pb.environment().apply {
            listOf("TMUX", "TMUX_PANE", "NOTIFY_SOCKET", "INVOCATION_ID", "SYSTEMD_EXEC_PID", "CLAUDE_CONFIG_DIR").forEach { remove(it) }
            put("CRD_TEST_ROOT", f.root.absolutePath)
            put("HOME", f.home.absolutePath)
            put("TMUX_TMPDIR", tmuxTmpDir.absolutePath)
            put("XDG_RUNTIME_DIR", xdg.absolutePath)
            put("DBUS_SESSION_BUS_ADDRESS", "unix:path=${f.root.absolutePath}/no-dbus")
            put("PATH", f.sandboxPath)
            put("LANG", "C.UTF-8")
        }
        val p = pb.start().also { daemon = it }
        f.trackPid(p.pid())
        File(f.root, "crd.pid").writeText("${p.pid()}\n")   // a root of the sandbox's `ps` (Q6) and the one PID Q1 may stop
        val sock = File(f.home, ".claude-remote/crd/run/crd.sock")
        val end = System.nanoTime() + 15_000_000_000
        while (!sock.exists()) {
            check(p.isAlive) { "crd serve ended: ${out.readTextOrEmpty()}" }
            check(System.nanoTime() < end) { "no crd socket after 15 s: ${out.readTextOrEmpty()}" }
            Thread.sleep(50)
        }
    }

    private companion object {
        const val CYCLE_TEST = "crdOffAndOnWhileTheChannelOpensNeverMakesSshdRefuse"
        const val OTHER_TMUX_TEST = "aDaemonInAnotherTmuxEnvironmentIsCaughtByParity"
    }

    private fun bounded(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(120_000) { block() } }

    /** Route [cmd] under [tag] until CRP answers it (the first calls start the connection and go to Stage A). */
    private suspend fun viaCrp(tag: String, cmd: String): com.clauderemote.session.service.ExecResult {
        val end = System.nanoTime() + 20_000_000_000
        while (true) {
            when (val r = layer.route(server, tag, cmd, null, 10_000, periodic = false)) {
                is CrpRouted.Done -> return r.result
                is CrpRouted.StageA -> check(System.nanoTime() < end) { "CRP never answered $tag: ${r.why} ${layer.status(server)}" }
            }
            delay(100)
        }
    }

    /** The `ps` section of a reconcile answer (between `__END_panes__` and `__END_ps__`). */
    private fun processTable(out: String): String {
        val a = out.indexOf("__END_panes__").let { if (it < 0) return "" else out.indexOf('\n', it) + 1 }
        val b = out.indexOf("__END_ps__", a)
        return if (b < 0) "" else out.substring(a, b)
    }

    private fun withoutProcessTable(out: String): String {
        val t = processTable(out)
        return if (t.isEmpty()) out else out.replace(t, "<ps>\n")
    }

    @Test fun theSevenTagsAnswerOverCrpExactlyAsOverExec() = bounded {
        val folder = File(f.home, "repo").apply { mkdirs() }
        assertEquals(0, f.run("git", "init", "-q", folder.absolutePath).exit)
        val uuid = "0b1c2d3e-1111-2222-3333-444455556666"
        val live = SshdFixture.KEEPALIVE_SESSION
        val cases = listOf(
            TaggedExec.HEALTH to TaggedExec.HEALTH_CMD,
            TaggedExec.HAS_SESSION to TmuxProbes.hasSessionCmd(live),
            TaggedExec.HAS_SESSION to TmuxProbes.hasSessionCmd("claude-server-not-there"),
            TaggedExec.TRANSCRIPT to TmuxProbes.transcriptProbeCmd("~/repo", uuid),
            TaggedExec.GIT_STATUS to GitStatusService.gitStatusCmd("~/repo"),
            TaggedExec.GIT_STATUS to GitStatusService.gitStatusCmd("~/not-a-folder"),
            TaggedExec.REDRAW to TmuxProbes.refreshCmd(live),
            TaggedExec.SCROLL to RemoteOpsService.scrollCmd(live, true),
            TaggedExec.RECONCILE to ManifestCommands.reconcileAll(listOf(live, "claude-server-gone")),
        )
        val said = mutableListOf<String>()
        for ((tag, cmd) in cases) {
            val a = exec.run(server, cmd, totalMs = 10_000, kind = ExecKind.SHORT)
            val c = viaCrp(tag, cmd)
            said += cmd; said += a.stdout; said += c.stdout
            assertEquals(a.exitStatus, c.exitStatus, "rc of $tag ${cmd.take(60)}")
            assertEquals(withoutProcessTable(a.stdout), withoutProcessTable(c.stdout), "stdout of $tag ${cmd.take(60)}")
            if (tag == TaggedExec.RECONCILE) {
                // the process table is the whole box's (and the probe's own chain: sshd/bash vs crd/bash): both have it,
                // whole, with the private tmux server's pane in it
                val pane = f.tmux("list-panes", "-t", "=$live", "-F", "#{pane_pid}").out.trim()
                for (out in listOf(a.stdout, c.stdout)) {
                    assertTrue("__END_ps__ rc=0" in out, "ps section whole")
                    assertTrue(Regex("(?m)^\\s*$pane\\s").containsMatchIn(processTable(out)), "pane $pane in the table")
                }
            }
        }
        assertEquals("YES", viaCrp(TaggedExec.HAS_SESSION, TmuxProbes.hasSessionCmd(live)).stdout.trim().takeLast(3))
        // a transcript that appears is seen both ways
        File(f.home, ".claude/projects/x").apply { mkdirs() }.resolve("$uuid.jsonl").writeText("{}\n")
        val cmd = TmuxProbes.transcriptProbeCmd("~/repo", uuid)
        assertEquals(exec.run(server, cmd, totalMs = 10_000).stdout, viaCrp(TaggedExec.TRANSCRIPT, cmd).stdout)
        assertIs<CrpState.Up>(layer.connection(server)!!.state.value)
        assertEquals(0, f.refusedChannelOpens(), "sshd refused nothing")
        // RT-13: the client's log after the run carries tags and numbers, never a command's text or its output
        assertTrue(logs.isNotEmpty(), "the run logged")
        val words = said.flatMap { Regex("[A-Za-z0-9_./~:=-]{4,}").findAll(it).map { m -> m.value }.toList() }.toSet()
            .filterNot { it.matches(Regex("[0-9.:-]+|[a-z_]+=[0-9]+")) } - (TaggedExec.ALL + server + "exec").toSet() // feats=rpc.exec
        val leaked = words.filter { w -> logs.any { w in it } }
        assertEquals(emptyList(), leaked, "command text or output in the CRP log: $leaked\n${logs.joinToString("\n")}")
    }

    /** `crd/install/crd-install.sh` of this checkout, as the app ships it. */
    private fun installerScript(): String {
        var d: File? = File(System.getProperty("user.dir")).absoluteFile
        while (d != null && !File(d, "crd/install/crd-install.sh").isFile) d = d.parentFile
        return File(d ?: error("crd/install/crd-install.sh not found"), "crd/install/crd-install.sh").readText()
    }

    /**
     * `systemctl` and `curl` doubles in [dir] that only log their call to [log]: `systemctl … show` says the unit is not
     * there (so an install goes on to its download), everything else fails.
     */
    private fun installerShims(dir: File, log: File): File = dir.also { d ->
        d.mkdirs()
        for (name in listOf("systemctl", "curl")) File(d, name).apply {
            val answer = if (name == "systemctl") "case \" \$* \" in *\" show \"*) echo LoadState=not-found; exit 0;; esac\n" else ""
            writeText("#!/bin/sh\necho \"$name \$*\" >> '${log.absolutePath}'\n${answer}exit 1\n")
            setExecutable(true, true)
        }
    }

    /**
     * The installer run the way the app sends it — [com.clauderemote.session.service.StdinScript.EXEC] over the exec
     * transport through the real sshd, first line + script on stdin — in crd's test mode on the fixture root, with
     * [pathFirst] first on PATH (never the user manager: no D-Bus, a private XDG_RUNTIME_DIR, the test-guard).
     */
    private suspend fun runInstaller(r: com.clauderemote.session.service.crp.install.CrdInstaller.Request, pathFirst: File): String {
        val xdg = File(f.root, "xdg-install").apply {
            mkdirs(); setReadable(false, false); setReadable(true, true); setWritable(true, true); setExecutable(true, true)
        }
        val env = "export CRD_TEST_ROOT='${f.root.absolutePath}' XDG_RUNTIME_DIR='${xdg.absolutePath}' " +
            "DBUS_SESSION_BUS_ADDRESS='unix:path=${f.root.absolutePath}/no-bus' PATH='${pathFirst.absolutePath}':\"${'$'}PATH\"; "
        val stdin = com.clauderemote.session.service.crp.install.CrdInstaller.stdin(r, installerScript())
        return exec.run(server, env + com.clauderemote.session.service.StdinScript.EXEC, stdin, 60_000, ExecKind.LONG,
            com.clauderemote.session.service.Pace()).stdout
    }

    private fun crdTree(): List<String> = File(f.home, ".claude-remote/crd").walkTopDown()
        .map { it.relativeTo(f.home).path + (if (it.isFile) " ${it.length()} ${it.lastModified()}" else "/") }.sorted().toList()

    /**
     * C8 (D8/KH-7) over the real sshd: the installer with `systemctl`/`curl` shims first on PATH — status only asks
     * (`systemctl --user show`), changes nothing; an install whose download fails (curl's shim) calls only the shims, in
     * the user scope, never `daemon-reload`, and leaves the installed daemon as it was.
     */
    @Test fun theInstallerOverSshdCallsOnlyTheShimsFirstOnPath() = bounded {
        val log = File(f.root, "installer-shims.log")
        val shims = installerShims(File(f.root, "installer-shims"), log)
        val before = crdTree()
        val status = runInstaller(com.clauderemote.session.service.crp.install.CrdInstaller.Request.status(), shims)
        val res = assertIs<com.clauderemote.session.service.crp.install.CrdResult.Finished>(
            com.clauderemote.session.service.crp.install.CrdInstaller.parse(status), status,
        )
        assertTrue(res.outcome != com.clauderemote.session.service.crp.install.CrdOutcome.Failed(
            com.clauderemote.session.service.crp.install.CrdFailure.TestGuard), "the shims under the root pass the guard: $status")
        val calls = log.readTextOrEmpty().lines().filter { it.isNotBlank() }
        assertEquals(emptyList(), calls.filterNot { it.startsWith("systemctl --user show ") }, "status only asks")
        assertEquals(before, crdTree(), "status changed nothing")
        log.delete()
        val install = runInstaller(
            com.clauderemote.session.service.crp.install.CrdInstaller.Request(
                com.clauderemote.session.service.crp.install.CrdInstaller.Mode.INSTALL, "0.2.0", "a".repeat(64),
                "https://github.com/lucashanak/claude-remote/releases/download/v1.0.600/crd-linux-amd64",
            ),
            shims,
        )
        val ended = assertIs<com.clauderemote.session.service.crp.install.CrdResult.Finished>(
            com.clauderemote.session.service.crp.install.CrdInstaller.parse(install), install,
        )
        assertIs<com.clauderemote.session.service.crp.install.CrdOutcome.Failed>(ended.outcome, install)
        val all = log.readTextOrEmpty().lines().filter { it.isNotBlank() }
        assertTrue(all.all { it.startsWith("systemctl --user ") || it.startsWith("curl ") }, "only the shims, user scope: $all")
        assertTrue(all.none { "daemon-reload" in it }, "no daemon-reload: $all")
        assertTrue(all.any { it.startsWith("curl ") }, "the install reached its download: $install $all")
        println("C8 install: ${install.lines().filter { it.startsWith("CRD_") }} calls=$all")
        assertEquals("pong\n", viaCrp(TaggedExec.HEALTH, TaggedExec.HEALTH_CMD).stdout, "the installed daemon still answers")
        assertEquals(0, f.refusedChannelOpens())
    }

    /** C8: a `systemctl` first on PATH that lies outside the test root ends the run with test-guard before any call. */
    @Test fun theInstallerOverSshdRefusesAShimOutsideTheTestRoot() = bounded {
        val outsideBase = File(System.getProperty("java.io.tmpdir")).resolve("crd-guard-${System.nanoTime()}").also { it.mkdirs() }
        try {
            val log = File(outsideBase, "shims.log")
            val outside = installerShims(File(outsideBase, "shims"), log) // NOT under CRD_TEST_ROOT
            val before = crdTree()
            val out = runInstaller(com.clauderemote.session.service.crp.install.CrdInstaller.Request.status(), outside)
            val res = assertIs<com.clauderemote.session.service.crp.install.CrdResult.Finished>(
                com.clauderemote.session.service.crp.install.CrdInstaller.parse(out), out,
            )
            assertEquals(
                com.clauderemote.session.service.crp.install.CrdOutcome.Failed(com.clauderemote.session.service.crp.install.CrdFailure.TestGuard),
                res.outcome, out,
            )
            assertEquals("", log.readTextOrEmpty(), "test-guard comes before any systemctl or curl call")
            assertEquals(before, crdTree(), "nothing written")
        } finally {
            com.clauderemote.testsupport.safeDeleteTree(outsideBase)
        }
    }

    /** The sessions sshd has open right now on the fixture: `Starting session:` minus `Close session:` of its log. */
    private fun sshdOpenSessions(): Int {
        val lines = File(f.root, "sshd.log").let { if (it.isFile) it.readLines() else emptyList() }
        return lines.count { "Starting session:" in it } - lines.count { "Close session:" in it }
    }

    private fun CoroutineScope.peakOfSshdSessions(peak: AtomicInteger) = launch(Dispatchers.IO) {
        while (isActive) { peak.accumulateAndGet(sshdOpenSessions(), ::maxOf); delay(20) }
    }

    /** A bare `connect` outside the gate (as watcher/streamd/SFTP do): a channel sshd counts and no permit does. */
    private fun orphan(): ChannelExec =
        (session!!.openChannel("exec") as ChannelExec).apply { setCommand("cat >/dev/null"); connect(5_000) }

    /**
     * RT-1/KK-10 (E2): two orphans outside the gate + SHORT 5 + LONG 2 + CRP 1 + a sixth SHORT at the gate + six RPCs:
     * sshd's own count of open sessions stays at most `MaxSessions 10` and it refuses none — the two slots of reserve below
     * 10 are what the sum 8 keeps for such orphans.
     */
    @Test fun twoOrphansOutsideTheGateAndTheFullBudgetStayWithinMaxSessions() = bounded {
        viaCrp(TaggedExec.HEALTH, TaggedExec.HEALTH_CMD)
        val peak = AtomicInteger(0)
        val sampler = peakOfSshdSessions(peak)
        val orphans = listOf(orphan(), orphan())
        val held = (1..5).map { async { exec.run(server, "sleep 3; echo s", totalMs = 15_000, kind = ExecKind.SHORT) } } +
            (1..2).map { async { exec.run(server, "sleep 3; echo l", totalMs = 15_000, kind = ExecKind.LONG) } }
        while (channels.held(server).first < 5 || channels.held(server).second < 2) delay(20)
        val pending = async { runCatching { exec.run(server, "echo pending", totalMs = 8_000, kind = ExecKind.SHORT) } }
        val rpcs = (1..6).map { async { viaCrp(TaggedExec.HEALTH, TaggedExec.HEALTH_CMD) } }
        rpcs.awaitAll().forEach { assertEquals("pong\n", it.stdout) }
        held.awaitAll().forEach { assertTrue(it.stdout == "s\n" || it.stdout == "l\n") }
        pending.await()
        delay(300)
        sampler.cancel()
        assertTrue(orphans.all { it.isConnected && !it.isClosed }, "the orphans stayed open the whole time")
        assertEquals(0, f.refusedChannelOpens(), "sshd refused a channel")
        assertTrue(peak.get() <= 10, "sshd had ${peak.get()} sessions open")
        assertTrue(peak.get() >= 10, "the load reached the limit (2 orphans + 8): ${peak.get()}")
        orphans.forEach { it.disconnect() }
        assertIs<CrpState.Up>(layer.connection(server)!!.state.value)
    }

    /**
     * P3 + P5: crd switched OFF and ON again and again while the attempt still opens (a slowed shim, sshd reaping 300 ms
     * after the output ended), next to two orphans and SHORT/LONG work that keeps the gate full: the CRP permit comes back
     * only after its channel settled on sshd, a cancelled open closes its channel — sshd never has more than 10 sessions
     * and refuses none, and CRP comes up at the end.
     */
    @Test fun crdOffAndOnWhileTheChannelOpensNeverMakesSshdRefuse() = bounded {
        val peak = AtomicInteger(0)
        val sampler = peakOfSshdSessions(peak)
        val orphans = listOf(orphan(), orphan())
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val load = List(5) { ExecKind.SHORT } + List(2) { ExecKind.LONG }
        val workers = load.map { kind ->
            async {
                var done = 0
                while (!stop.get()) {
                    if (runCatching { exec.run(server, "sleep 0.2", totalMs = 5_000, kind = kind) }.isSuccess) done++ else delay(20)
                }
                done
            }
        }
        var opened = 0
        repeat(25) { i ->
            crdOnNow = true
            runCatching { layer.route(server, TaggedExec.HEALTH, TaggedExec.HEALTH_CMD, null, 2_000, false) }
            if (layer.connection(server) != null) opened++
            delay((i * 53 % 400).toLong())
            crdOnNow = false
            // the next call sees the flag off and stops the server: the open or the handshake in flight is cancelled
            runCatching { layer.route(server, TaggedExec.HEALTH, TaggedExec.HEALTH_CMD, null, 2_000, false) }
            delay(30)
        }
        crdOnNow = true
        assertEquals("pong\n", viaCrp(TaggedExec.HEALTH, TaggedExec.HEALTH_CMD).stdout, "CRP comes up after the cycle")
        stop.set(true)
        val work = workers.awaitAll().sum()
        delay(500)
        sampler.cancel()
        orphans.forEach { it.disconnect() }
        println("P3/P5 cycle: attempts=$opened work=$work peak=${peak.get()} opens=${f.sessionChannelOpens()}")
        assertTrue(work > 0, "the gate was in use")
        assertEquals(0, f.refusedChannelOpens(), "sshd refused a channel (peak ${peak.get()})")
        assertTrue(peak.get() <= 10, "sshd had ${peak.get()} sessions open")
    }

    /**
     * RA-7 (E5): the daemon runs in another tmux environment than sshd's exec shell (its own private TMUX_TMPDIR; crd's
     * children never take TMUX_TMPDIR from the exec side, `crd/internal/client/client.go` PreludeEnv). has-session over
     * CRP says NO, Stage A says YES: the parity check takes Stage A's answer, the tag rides Stage A from then on.
     */
    @Test fun aDaemonInAnotherTmuxEnvironmentIsCaughtByParity() = bounded {
        com.clauderemote.session.service.CommFlags.resetForTest()
        val live = SshdFixture.KEEPALIVE_SESSION
        val cmd = TmuxProbes.hasSessionCmd(live)
        assertEquals("NO", viaCrp(TaggedExec.HAS_SESSION, cmd).stdout.trim().takeLast(2), "the daemon's tmux has no such server")
        assertEquals("YES", exec.run(server, cmd, totalMs = 10_000).stdout.trim().takeLast(3), "sshd's shell sees the session")
        val reg = com.clauderemote.session.service.ConnectionRegistry(
            com.clauderemote.storage.ServerStorage(InMemoryKeyValueStore()), com.clauderemote.session.TabManager(),
        )
        reg.execSessions = Manager(session!!)
        reg.execChannels = channels
        reg.remoteExec = exec
        reg.crp = layer
        val out = reg.execRead(server, cmd, totalMs = 10_000, tag = TaggedExec.HAS_SESSION, crpNegative = TaggedExec.NEGATIVE_NO)
        assertEquals("YES", out?.trim()?.takeLast(3), "the caller gets Stage A's answer")
        assertTrue(CrpProcessState.isParityOff(server, TaggedExec.HAS_SESSION), "the tag is off on this server")
        assertTrue(logs.any { it.startsWith("CRP $server parity tag=${TaggedExec.HAS_SESSION}") }, "one parity line: $logs")
        assertIs<CrpRouted.StageA>(layer.route(server, TaggedExec.HAS_SESSION, cmd, null, 5_000, false))
        // the other tags still ride CRP
        assertEquals("pong\n", viaCrp(TaggedExec.HEALTH, TaggedExec.HEALTH_CMD).stdout)
        assertEquals(0, f.refusedChannelOpens())
    }

    /**
     * C8 (§1.4): a copy of the store whose `att` went back (restored from an older copy) next to the live connection of
     * the same device, against the real daemon: it answers STALE ("older attempt than the live connection"), the client
     * counts past it (`att` incremented and stored) and the next HELLO carries a number above the live one.
     */
    @Test fun anAttThatWentBackIsStaleAndTheClientCountsPastIt() = bounded {
        val key = com.clauderemote.session.service.crp.conn.CrpKeyValueStore.attKey(server)
        store[key] = "1"
        viaCrp(TaggedExec.HEALTH, TaggedExec.HEALTH_CMD)
        val live = store.getValue(key).toLong()
        assertEquals(2, live, "the live connection's HELLO carried att=2")
        val back = ConcurrentHashMap(store).apply { put(key, "0") }
        // the copy is another process of the same device: its own transport and gate
        val other = Manager(f.openRawSession())
        val otherGate = GatedExecChannels(other, crdOn = { true })
        val again = CrpLayer(
            parent = scope, manager = other, lease = { otherGate.leaseCrp(it) }, crdOn = { true }, crdFlow = { null },
            log = { logs += "again: $it" },
        )
        try {
            again.attach(CrpAttach(memoryStore(back), "desktop-d14d0402", { System.nanoTime() / 1_000_000 }, "1.0.600"))
            val end = System.nanoTime() + 30_000_000_000
            while (logs.none { it.startsWith("again: CRP $server fallback cause=stale") }) {
                check(System.nanoTime() < end) { "the daemon never said STALE: ${again.status(server)} $logs" }
                runCatching { again.route(server, TaggedExec.HEALTH, TaggedExec.HEALTH_CMD, null, 5_000, false) }
                delay(100)
            }
            assertIs<CrpState.Up>(layer.connection(server)!!.state.value, "the live connection stays")
            layer.close()
            val up = System.nanoTime() + 60_000_000_000
            while (again.route(server, TaggedExec.HEALTH, TaggedExec.HEALTH_CMD, null, 5_000, false) !is CrpRouted.Done) {
                check(System.nanoTime() < up) { "the copy never came up: ${again.status(server)} $logs" }
                delay(200)
            }
            val att = logs.last { it.startsWith("again: CRP $server up ") }.substringAfter(" att=").substringBefore(' ').toLong()
            assertTrue(att > live, "the HELLO after STALE counted past the live att=$live: $att")
            assertTrue(back.getValue(key).toLong() >= att, "stored before the HELLO that carried it: ${back[key]}")
        } finally {
            again.close()
        }
    }

    /** KK-10: SHORT 5 + LONG 2 + CRP 1 (+ pending) against MaxSessions 10 — every channel opens, sshd refuses none. */
    @Test fun theFullBudgetWithCrdNeverMakesSshdRefuse() = bounded {
        viaCrp(TaggedExec.HEALTH, TaggedExec.HEALTH_CMD)
        assertEquals(1, channels.crpHeld(server))
        val held = (1..5).map { async { exec.run(server, "sleep 3; echo s", totalMs = 15_000, kind = ExecKind.SHORT) } } +
            (1..2).map { async { exec.run(server, "sleep 3; echo l", totalMs = 15_000, kind = ExecKind.LONG) } }
        while (channels.held(server).first < 5 || channels.held(server).second < 2) delay(20)
        // the eighth channel of the budget is CRP's; a sixth SHORT waits at the gate, never at sshd
        val over = runCatching { exec.run(server, "echo over", totalMs = 1_000, kind = ExecKind.SHORT) }
        assertTrue(over.exceptionOrNull() is ExecUnavailable, "the gate held the 9th: ${over.exceptionOrNull()}")
        val rpcs = (1..6).map { async { viaCrp(TaggedExec.HEALTH, TaggedExec.HEALTH_CMD) } }
        rpcs.awaitAll().forEach { assertEquals("pong\n", it.stdout) }
        held.awaitAll()
        // and right after, while sshd still reaps them, the next round
        val again = (1..5).map { async { exec.run(server, "echo again", totalMs = 15_000, kind = ExecKind.SHORT) } }
        again.awaitAll()
        assertEquals(0, f.refusedChannelOpens(), "sshd refused a channel")
        assertIs<CrpState.Up>(layer.connection(server)!!.state.value)
    }

    @Test fun aMissingBinaryIsAbsentAndTheProbesGoToStageA() = bounded {
        File(f.home, ".claude-remote/crd/bin/crd").delete()
        var why = ""
        repeat(50) {
            val r = layer.route(server, TaggedExec.HEALTH, TaggedExec.HEALTH_CMD, null, 5_000, false)
            why = assertIs<CrpRouted.StageA>(r).why
            if (layer.status(server).cause == "absent") return@repeat
            delay(100)
        }
        assertEquals("absent", layer.status(server).cause, "exit 127 before the magic: ${layer.status(server)} $logs")
        assertEquals("pong\n", exec.run(server, TaggedExec.HEALTH_CMD, totalMs = 5_000).stdout)
        assertTrue(why.isNotEmpty())
    }

    @Test fun crdOffInTheMiddleSendsTheProbesBackToStageA() = bounded {
        assertEquals("pong\n", viaCrp(TaggedExec.HEALTH, TaggedExec.HEALTH_CMD).stdout)
        File(f.home, ".claude-remote/crd.off").writeText("")
        val end = System.nanoTime() + 30_000_000_000
        var lost = 0
        while (true) {
            // a call in flight when the daemon said BYE E_OFF may have run: it fails (IO), it is never repeated
            val r = try {
                layer.route(server, TaggedExec.HEALTH, TaggedExec.HEALTH_CMD, null, 5_000, false)
            } catch (e: ExecUnavailable) { lost++; null }
            if (r is CrpRouted.StageA) break
            check(System.nanoTime() < end) { "crd.off did not end CRP: ${layer.status(server)}" }
            delay(200)
        }
        assertEquals("pong\n", exec.run(server, TaggedExec.HEALTH_CMD, totalMs = 5_000).stdout, "Stage A still answers")
        assertTrue(lost <= 1, "at most the one call in flight was lost: $lost")
        assertEquals("off", layer.status(server).cause, "parked on E_OFF: ${layer.status(server)}")
        assertEquals(0, f.refusedChannelOpens())
    }

    /** E6/W-04: a second device with the same install id supersedes the first; the first falls back and logs it. */
    @Test fun aSecondConnectionOfTheSameDeviceSupersedesTheFirst() = bounded {
        viaCrp(TaggedExec.HEALTH, TaggedExec.HEALTH_CMD)
        val other = CrpLayer(
            parent = scope, manager = Manager(f.openRawSession()), lease = {
                GatedExecChannels(Manager(session!!), crdOn = { true }).leaseCrp(it)
            }, crdOn = { true }, crdFlow = { null }, log = { logs += "other: $it" },
        )
        other.attach(CrpAttach(memoryStore(), "desktop-d14d0402", { System.nanoTime() / 1_000_000 }, "1.0.600"))
        val end = System.nanoTime() + 20_000_000_000
        while (other.route(server, TaggedExec.HEALTH, TaggedExec.HEALTH_CMD, null, 5_000, false) !is CrpRouted.Done) {
            check(System.nanoTime() < end) { "the second connection never came up: ${other.status(server)} $logs" }
            delay(100)
        }
        val seen = System.nanoTime() + 10_000_000_000
        while (logs.none { it.startsWith("CRP $server fallback cause=superseded") }) {
            check(System.nanoTime() < seen) { "the first never saw SUPERSEDED: $logs" }
            delay(100)
        }
        other.close()
    }

    /**
     * E1a against a real sshd: 512 KiB written to a channel whose command does not read yet stop at the window limit
     * (128 KiB of our own unacknowledged data, plus at most one piece), and all of it flows once the command reads.
     */
    @Test fun ourOwnDataInFlightStaysAtTheWindowLimitAgainstARealSshd() = bounded {
        val ch = session!!.openChannel("exec") as ChannelExec
        ch.setCommand("sleep 3; cat > /dev/null; echo done")
        val out = ch.outputStream
        val input = ch.inputStream
        com.clauderemote.connection.ChannelOpen.connect(ch, 5_000)
        val pipe = JschCrpPipe(JschExecChannel(ch, input, out), pollMs = 5)
        var maxInFlight = 0L
        val sampler = async(Dispatchers.Default) {
            while (true) { pipe.inFlight()?.let { if (it > maxInFlight) maxInFlight = it }; delay(5) }
        }
        val piece = ByteArray(16 * 1024)
        val t0 = System.nanoTime()
        repeat(32) { pipe.write(piece) }
        val took = (System.nanoTime() - t0) / 1_000_000
        out.close()
        sampler.cancel()
        assertTrue(maxInFlight <= JschCrpPipe.IN_FLIGHT_MAX + piece.size, "in flight at most 128 KiB + a piece: $maxInFlight")
        assertTrue(took >= 2_000, "the writer waited for the reader (sleep 3): $took ms")
        assertEquals("done", String(input.readBytes()).trim())
        pipe.close()
    }

    /**
     * E3 on the REAL manager: `closeStuck` acts only for the transport's own generation, closes its socket first (the seam
     * here records the call and then does the real close), marks it dead so a new transport comes up, and is not done again
     * within its spacing.
     */
    @Test fun closeStuckClosesTheSocketOfItsOwnGenerationOnceWithinTheSpacing() {
        val storage = com.clauderemote.storage.ServerStorage(InMemoryKeyValueStore())
        storage.addServer(f.server)
        val pool = com.clauderemote.connection.ServerTransportPool(storage, execWired = { true })
        val closed = CopyOnWriteArrayList<Session>()
        val m = com.clauderemote.session.service.PoolExecTransportManager(
            scope, { pool }, { f.server.takeIf { s -> s.id == it } }, resolve = { it },
            execEnabled = { true }, pollMs = 200,
            forceCloseIo = { s -> closed += s; com.clauderemote.session.service.crp.transport.JschForceClose.closeIo(s) },
        )
        try {
            m.ensure(f.server.id)
            waitUntil(30_000, "the exec transport up") { m.state(f.server.id).value is LinkState.Up }
            val first = m.session(f.server.id)!!
            val gen = m.generation(f.server.id)
            assertTrue(!m.closeStuck(f.server.id, gen + 1), "another generation is never closed")
            assertEquals(0, closed.size)
            assertTrue(m.closeStuck(f.server.id, gen), "its own generation is closed")
            assertEquals(listOf(first), closed.toList(), "the socket of that very transport is closed first")
            waitUntil(30_000, "a new exec transport up") { m.session(f.server.id)?.let { it !== first } == true }
            assertTrue(!first.isConnected, "the stuck transport is gone")
            assertTrue(!m.closeStuck(f.server.id, m.generation(f.server.id)), "not again within the spacing")
            assertEquals(1, closed.size)
        } finally {
            m.close(f.server.id)
            pool.teardownAll()
        }
    }

    /** E3: when nothing could be closed (no socket field readable), the pool's dead mark still replaces the transport. */
    @Test fun closeStuckReplacesTheTransportEvenWhenItsSocketCouldNotBeClosed() {
        val storage = com.clauderemote.storage.ServerStorage(InMemoryKeyValueStore())
        storage.addServer(f.server)
        val pool = com.clauderemote.connection.ServerTransportPool(storage, execWired = { true })
        val m = com.clauderemote.session.service.PoolExecTransportManager(
            scope, { pool }, { f.server.takeIf { s -> s.id == it } }, resolve = { it },
            execEnabled = { true }, pollMs = 200, forceCloseIo = { false },
        )
        try {
            m.ensure(f.server.id)
            waitUntil(30_000, "the exec transport up") { m.state(f.server.id).value is LinkState.Up }
            val first = m.session(f.server.id)!!
            assertTrue(m.closeStuck(f.server.id, m.generation(f.server.id)))
            waitUntil(30_000, "a new exec transport up") { m.session(f.server.id)?.let { it !== first } == true }
        } finally {
            m.close(f.server.id)
            pool.teardownAll()
        }
    }

    // ---- dodatek B2a-3 ------------------------------------------------------------------------------------------------

    /** SIGSTOP/SIGCONT of THIS test's own daemon only: the pid it started and wrote to its pidfile, never a lookup. */
    private fun signalOwnDaemon(sig: String) {
        val pid = File(f.root, "crd.pid").readText().trim().toLong()
        check(pid == daemon!!.pid() && daemon!!.isAlive) { "the pidfile names this test's own daemon" }
        assertEquals(0, ProcessBuilder("kill", "-$sig", pid.toString()).start().waitFor(), "kill -$sig $pid")
    }

    /**
     * Dodatek B2a-3 Q1 (VA-1, probe `probeVA1_stuckShim`): the daemon stops (SIGSTOP of this test's own `crd serve`) while
     * RPCs with 30 KiB of stdin keep coming — the shim hangs in its write to the socket, sshd stops taking the channel's
     * data, the client ends the attempt (`hung`, window-stall). The shim never ends while the daemon stays stopped, so sshd
     * keeps its session: the CRP permit stays held the whole time (never `crpHeld = 0` while sshd has a session open), and
     * the full budget next to it — SHORT 5 + LONG 2 + two orphans outside the gate — makes sshd refuse nothing. After
     * SIGCONT the shim ends, the permit comes back, CRP comes up again.
     *
     * Dodatek B2a-4 R1: meanwhile the transport is never replaced for it (0 × closeStuck, the same session up all along),
     * the server shows `down (shim-held)`, no further CRP lease is asked for and no strike counts beyond the `hung` itself.
     */
    @Test fun aShimStuckBehindAStoppedDaemonKeepsItsPermitWhileSshdHoldsItsSession() = runBlocking {
        withTimeout(210_000) {
            assertEquals("pong\n", viaCrp(TaggedExec.HEALTH, TaggedExec.HEALTH_CMD).stdout)
            assertEquals(1, sshdOpenSessions(), "only the CRP channel is open")
            val streak = AtomicInteger(0)
            val worst = AtomicInteger(0)
            val sampler = launch(Dispatchers.IO) {
                while (isActive) {
                    // sshd's count first: a permit that comes back legitimately does so 200 ms after sshd let the session go
                    val open = sshdOpenSessions()
                    val held = channels.crpHeld(server)
                    if (held == 0 && open > 0) worst.accumulateAndGet(streak.incrementAndGet(), ::maxOf) else streak.set(0)
                    delay(20)
                }
            }
            signalOwnDaemon("STOP")
            var stopped = true
            try {
                val stdin = ByteArray(30 * 1024) { 'x'.code.toByte() }
                val slots = kotlinx.coroutines.sync.Semaphore(6)
                val t0 = System.nanoTime()
                var sent = 0
                while (layer.connection(server)?.state?.value is CrpState.Up) {
                    check(System.nanoTime() - t0 < 150_000_000_000) { "the attempt never ended: ${layer.status(server)} $logs" }
                    slots.acquire()
                    sent++
                    launch(Dispatchers.IO) {
                        try {
                            // a short budget: the calls give up and new ones follow, so data keeps coming until the
                            // shim's pipe, its socket and then the channel's window are full (window-stall, as in the probe)
                            runCatching { layer.route(server, TaggedExec.HEALTH, "cat >/dev/null; echo pong", stdin, 5_000, false) }
                        } finally {
                            slots.release()
                        }
                    }
                    delay(50)
                }
                val downMs = (System.nanoTime() - t0) / 1_000_000
                val leasesAtEnd = crpLeases.get()
                val strikesAtEnd = CrpProcessState.policy(server).strikes(System.nanoTime() / 1_000_000)
                println("Q1 stuck shim: down after $downMs ms, sent=$sent, ${logs.filter { "fallback" in it }}")
                assertTrue(logs.any { it == "CRP $server fallback cause=hung code=window-stall" }, "the attempt ended as window-stall: $logs")
                // the daemon stays stopped: the shim keeps sshd's session, and the permit with it
                val holdEnd = System.nanoTime() + 6_000_000_000
                while (System.nanoTime() < holdEnd) {
                    assertTrue(sshdOpenSessions() >= 1, "the stuck shim's session is still open in sshd")
                    delay(200)
                }
                assertEquals(1, channels.crpHeld(server), "the permit is held for it")
                // R1: held, not replaced — no closeStuck, no new attempt, no strike, the state says why
                assertEquals(0, mgr.stuck.get(), "a stuck shim never closes the transport (R1)")
                assertTrue(logs.any { it == "CRP $server held cause=shim-held" }, "$logs")
                assertEquals("down" to "shim-held", layer.status(server).let { it.kind to it.cause })
                assertEquals(leasesAtEnd, crpLeases.get(), "no further CRP lease while the shim holds one")
                assertEquals(1, strikesAtEnd, "the window-stall's hung is the one strike")
                // the full budget next to it: sshd sees 1 (stuck shim) + 2 orphans + SHORT 5 + LONG 2 = 10, refuses none
                val refusedBefore = f.refusedChannelOpens()
                val orphans = listOf(orphan(), orphan())
                val load = (1..5).map { async(Dispatchers.IO) { exec.run(server, "sleep 1; echo s", totalMs = 15_000, kind = ExecKind.SHORT) } } +
                    (1..2).map { async(Dispatchers.IO) { exec.run(server, "sleep 1; echo l", totalMs = 15_000, kind = ExecKind.LONG) } }
                load.awaitAll().forEach { assertTrue(it.stdout == "s\n" || it.stdout == "l\n") }
                orphans.forEach { it.disconnect() }
                assertEquals(refusedBefore, f.refusedChannelOpens(), "sshd refused a channel next to the stuck shim")
                assertEquals(0, worst.get(), "a moment with the permit back while sshd still held the shim's session")
                assertEquals(leasesAtEnd, crpLeases.get(), "still no further CRP lease")
                assertEquals(1, CrpProcessState.policy(server).strikes(System.nanoTime() / 1_000_000), "holding counts no strike")
                signalOwnDaemon("CONT")
                stopped = false
                // the shim ends, sshd lets its session go, the permit comes back — and only then can CRP open again (cap 1)
                val up = System.nanoTime() + 120_000_000_000
                while (layer.route(server, TaggedExec.HEALTH, TaggedExec.HEALTH_CMD, null, 5_000, false) !is CrpRouted.Done) {
                    check(System.nanoTime() < up) { "CRP never came back: ${layer.status(server)} $logs" }
                    delay(300)
                }
            } finally {
                if (stopped) signalOwnDaemon("CONT")
                sampler.cancel()
            }
            assertEquals(0, worst.get(), "a moment with the permit back while sshd still held the shim's session")
            assertEquals(0, f.refusedChannelOpens())
            // R1: the same transport all along — never replaced for the stuck shim
            assertEquals(0, mgr.stuck.get(), "no closeStuck")
            assertTrue(session!!.isConnected && mgr.session(server) === session, "the fixture's transport is the same and up")
            assertEquals(1L, mgr.generation(server))
            assertTrue(logs.any { it == "CRP $server released cause=shim-held" }, "$logs")
            assertEquals("up", layer.status(server).kind)
        }
    }

    /**
     * Dodatek B2a-3 Q7 (VK-5, KK-10): an open its caller gave up on (the link slowed down, `ChannelOpen` keeps the open
     * running detached and the gate counts it as `pending`) next to the full budget — CRP 1 + SHORT 4 + LONG 2 + that
     * pending open + two orphans outside the gate, a ninth SHORT waiting and six RPCs: sshd has at most 10 sessions open
     * and refuses none.
     */
    @Test fun anAbandonedOpenHoldingASlotAndTheFullBudgetStayWithinMaxSessions() = runBlocking {
        withTimeout(120_000) {
            val relay = ChannelHealthIntegrationTest.TcpRelay(f.port)
            val jsch = com.jcraft.jsch.JSch().apply { addIdentity("k", f.privateKey.toByteArray(), null, null) }
            val s = jsch.getSession(f.username, "127.0.0.1", relay.port)
            s.setConfig("StrictHostKeyChecking", "no")
            s.connect(15_000)
            val m = Manager(s)
            val gate = GatedExecChannels(m, crdOn = { true })
            val run = PooledRemoteExec(gate)
            val l2 = CrpLayer(
                parent = scope, manager = m, lease = { gate.leaseCrp(it) }, crdOn = { true }, crdFlow = { null },
                log = { logs += "relay: $it" },
            )
            try {
                l2.attach(CrpAttach(memoryStore(), "desktop-d14d0402", { System.nanoTime() / 1_000_000 }, "1.0.600"))
                val end = System.nanoTime() + 20_000_000_000
                while (l2.route(server, TaggedExec.HEALTH, TaggedExec.HEALTH_CMD, null, 10_000, false) !is CrpRouted.Done) {
                    check(System.nanoTime() < end) { "CRP never came up over the relay: ${l2.status(server)}" }
                    delay(100)
                }
                // the primary layer of setUp ran on another transport of the same sshd: none of its sessions is open now
                val peak = AtomicInteger(0)
                val sampler = peakOfSshdSessions(peak)
                val orphans = (1..2).map {
                    (s.openChannel("exec") as ChannelExec).apply { setCommand("cat >/dev/null"); connect(5_000) }
                }
                val held = (1..4).map { async(Dispatchers.IO) { run.run(server, "sleep 4; echo s", totalMs = 20_000, kind = ExecKind.SHORT) } } +
                    (1..2).map { async(Dispatchers.IO) { run.run(server, "sleep 4; echo l", totalMs = 20_000, kind = ExecKind.LONG) } }
                while (gate.held(server).first < 4 || gate.held(server).second < 2) delay(20)
                // the link slows down: an open needs 2 × 400 ms, its caller gives up after its 500 ms (LAN floor 300 ms)
                relay.delayMs = 400
                val abandoned = async(Dispatchers.IO) { runCatching { run.run(server, "echo late", totalMs = 500, kind = ExecKind.SHORT) } }
                var sawPending = false
                val seen = System.nanoTime() + 5_000_000_000
                while (System.nanoTime() < seen && !sawPending) { if (gate.pendingOpens(server) == 1) sawPending = true else delay(5) }
                assertTrue(sawPending, "the given-up open holds a slot (gate.pending)")
                // while it is pending the gate is full (CRP 1 + SHORT 4 + LONG 2 + pending 1 = 8): the ninth waits at the gate
                val ninth = async(Dispatchers.IO) { runCatching { run.run(server, "echo ninth", totalMs = 15_000, kind = ExecKind.SHORT) } }
                val rpcs = (1..6).map {
                    async(Dispatchers.IO) { l2.route(server, TaggedExec.HEALTH, TaggedExec.HEALTH_CMD, null, 15_000, false) }
                }
                assertTrue(abandoned.await().isFailure, "the abandoned open's caller got no channel")
                rpcs.awaitAll().forEach { assertEquals("pong\n", assertIs<CrpRouted.Done>(it).result.stdout) }
                held.awaitAll().forEach { assertTrue(it.stdout == "s\n" || it.stdout == "l\n") }
                // the ninth ran once a slot was free, or its wait at the gate ended — never a refusal by sshd
                ninth.await().let { r ->
                    assertTrue(r.getOrNull()?.stdout == "ninth\n" ||
                        (r.exceptionOrNull() as? ExecUnavailable)?.reason == com.clauderemote.session.service.ExecUnavailableReason.GATE_TIMEOUT, "ninth: $r")
                }
                waitUntil(15_000, "the abandoned open resolved") { gate.pendingOpens(server) == 0 }
                delay(500)
                sampler.cancel()
                orphans.forEach { it.disconnect() }
                println("Q7 pending: peak=${peak.get()} opens=${f.sessionChannelOpens()} refused=${f.refusedChannelOpens()}")
                assertEquals(0, f.refusedChannelOpens(), "sshd refused a channel (peak ${peak.get()})")
                assertTrue(peak.get() <= 10, "sshd had ${peak.get()} sessions open")
            } finally {
                runCatching { l2.close() }
                runCatching { s.disconnect() }
                relay.close()
            }
        }
    }

    @Test fun theCrdCommandIsTheShimOfTheInstalledDaemon() {
        assertEquals("exec \"\$HOME/.claude-remote/crd/bin/crd\" --stdio", CrdCommand.STDIO)
    }
}
