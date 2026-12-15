package com.clauderemote.integration

import com.clauderemote.testsupport.safeDeleteTree
import org.junit.After
import org.junit.Test
import java.io.File
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * C0i-4: self-test of [CrdFixture]'s public daemon life cycle (kill, restart, shim, `crd.off`, close over every daemon it
 * started). Whether a PID still runs is read from `/proc/<pid>/cmdline` only (the copied binary under the fixture's own root),
 * never through pgrep; the test signals itself only the decoys it started and, in its cleanup, what carries the fixture's
 * own root in its environment (`CRD_TEST_ROOT=<root>`, crd testenv's rule).
 */
class CrdFixtureSelfTest {
    private var fx: CrdFixture? = null

    @After fun tearDown() { fx?.close() }

    private fun start(slowMs: Int = 0): CrdFixture = CrdFixture.start(slowMs = slowMs).also { fx = it }

    private val CrdFixture.pidFile get() = File(f.root, "crd.pid")
    private val CrdFixture.pid get() = pidFile.readText().trim().toLong()
    private val CrdFixture.sock get() = File(f.home, ".claude-remote/crd/run/crd.sock")
    private val CrdFixture.shim get() = File(f.home, ".claude-remote/crd/bin/crd")
    private val CrdFixture.realPath get() = File(f.root, "crd-real").absolutePath

    private fun ino(file: File) = Files.getAttribute(file.toPath(), "unix:ino") as Long

    private fun state(pid: Long): Char? =
        runCatching { File("/proc/$pid/stat").readText().substringAfterLast(')').trim().firstOrNull() }.getOrNull()

    /** The handle's process runs (not a zombie, the handle's start time: a reused pid is not it). */
    private fun ProcessHandle.runs() = isAlive && state(pid()) != 'Z'

    /** Live processes whose environment carries `CRD_TEST_ROOT=<root>` (this JVM never). */
    private fun rootProcs(root: String): List<ProcessHandle> = File("/proc").listFiles().orEmpty().mapNotNull { d ->
        val pid = d.name.toLongOrNull()?.takeIf { it > 1 && it != ProcessHandle.current().pid() } ?: return@mapNotNull null
        val h = ProcessHandle.of(pid).orElse(null) ?: return@mapNotNull null
        val env = runCatching { File(d, "environ").readBytes() }.getOrNull() ?: return@mapNotNull null
        h.takeIf { "CRD_TEST_ROOT=$root" in String(env).split('\u0000') && it.runs() }
    }

    /** Cleanup of a failing run: only what carries this fixture's root ends (and this test's own processes). */
    private fun endLeftovers(root: String, own: List<ProcessHandle>) {
        (rootProcs(root) + own).forEach { if (it.isAlive) it.destroyForcibly() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun tracked(c: CrdFixture): List<Long> =
        (SshdFixture::class.java.getDeclaredField("trackedPids").apply { isAccessible = true }.get(c.f) as MutableList<Long>)
            .let { synchronized(it) { it.toList() } }

    /** A process of the test with [env] on top of its own (TMUX/TMUX_PANE dropped, the sandbox PATH). */
    private fun spawn(c: CrdFixture, env: Map<String, String>, vararg argv: String): Process =
        ProcessBuilder(*argv).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).apply {
            environment().apply { remove("TMUX"); remove("TMUX_PANE"); put("PATH", c.f.sandboxPath); putAll(env) }
        }.start()

    /** adv P3: `crd probe` sends rpc `sleep 90` once a second; returns the probe and the daemon's descendants once a sleep runs. */
    private fun rpcSleep(c: CrdFixture): Pair<Process, List<ProcessHandle>> {
        val probe = spawn(c, mapOf("HOME" to c.f.home.absolutePath, "CRD_TEST_ROOT" to c.f.root.absolutePath),
            c.realPath, "probe", "-socket", c.sock.absolutePath, "-sub", "ev", "-rpc-every", "1s",
            "-rpc", "health=sleep 90", "-rpc-ms", "60000", "-for", "40s")
        val daemon = ProcessHandle.of(c.pid).orElseThrow()
        val end = System.nanoTime() + 15_000_000_000
        while (System.nanoTime() < end) {
            val kids = daemon.descendants().toList()
            if (kids.any { it.info().command().orElse("").endsWith("/sleep") }) return probe to kids
            Thread.sleep(100)
        }
        probe.destroyForcibly()
        error("no rpc sleep below crd serve ${c.pid} within 15 s")
    }

    /** The pid is a running `crd serve` of the binary under [realPath] (a zombie or a reused pid is not). */
    private fun runs(pid: Long, realPath: String): Boolean {
        val argv = runCatching { File("/proc/$pid/cmdline").readBytes() }.getOrNull() ?: return false
        return String(argv).split('\u0000').let { it.size >= 2 && it[0] == realPath && it[1] == "serve" }
    }

    @Test fun sigkillEndsTheOwnDaemonAndARestartBringsANewOneWithItsSocket() {
        val c = start()
        val real = c.realPath
        val first = c.pid
        assertTrue(runs(first, real), "the first daemon runs")
        val firstIno = ino(c.sock)
        c.killOwnDaemon()
        assertFalse(runs(first, real), "SIGKILL ended the daemon $first")
        val t0 = System.nanoTime()
        c.restartDaemon()
        val second = c.pid
        assertNotEquals(first, second, "the pidfile names the new daemon")
        assertTrue(runs(second, real), "the new daemon $second runs")
        assertTrue(c.sock.exists(), "the new daemon's socket")
        assertTrue(System.nanoTime() - t0 < 15_000_000_000, "socket within 15 s")
        // a killed daemon leaves its socket file: restartDaemon returns on the NEW daemon's socket, which accepts at once
        assertNotEquals(firstIno, ino(c.sock), "restartDaemon returned on the killed daemon's stale socket")
        SocketChannel.open(StandardProtocolFamily.UNIX).use { it.connect(UnixDomainSocketAddress.of(c.sock.toPath())) }
        // the pidfile's daemon is the fixture's own: STOP/CONT reach it (signalOwnDaemon checks pid == its Process)
        c.signalOwnDaemon("STOP")
        c.signalOwnDaemon("CONT")
    }

    @Test fun aRestartEndsTheOldDaemonBeforeTheNewOneStarts() {
        val c = start()
        val real = c.realPath
        val first = c.pid
        c.restartDaemon()
        val second = c.pid
        assertNotEquals(first, second, "the pidfile names the new daemon")
        assertFalse(runs(first, real), "the old daemon $first ended")
        assertTrue(runs(second, real), "the new daemon $second runs")
        assertTrue(c.sock.exists(), "the new daemon's socket")
    }

    @Test fun killRefusesAPidfileThatDoesNotNameTheOwnDaemon() {
        val c = start()
        val real = c.realPath
        val own = c.pid
        val decoy = ProcessBuilder("sleep", "60").start()   // this test's own process: the only one a broken kill could hit
        try {
            c.pidFile.writeText("${decoy.pid()}\n")
            assertFailsWith<IllegalStateException> { c.killOwnDaemon() }
            assertTrue(decoy.isAlive, "the process the pidfile named was not signalled")
            assertTrue(runs(own, real), "the own daemon still runs")
        } finally {
            decoy.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            c.pidFile.writeText("$own\n")
        }
        c.killOwnDaemon()
        assertFalse(runs(own, real), "with its own pidfile the daemon ends")
    }

    @Test fun closeEndsEveryDaemonTheFixtureStarted() {
        val c = start()
        val real = c.realPath
        val pids = mutableListOf(c.pid)
        c.killOwnDaemon()
        c.restartDaemon(); pids += c.pid
        c.restartDaemon(); pids += c.pid
        c.signalOwnDaemon("STOP")   // a stopped daemon ignores SIGTERM until it is continued: close must still end it
        assertEquals(3, pids.distinct().size, "three daemons: $pids")
        // white box: startDaemon never lets two of its daemons run at once, so an earlier one still running (what a broken
        // restart would leave) is unreachable through the API. This test's own `sleep` stands in for it at the head of the
        // fixture's list of started processes: close() must end every entry, not only the last.
        val earlier = ProcessBuilder("sleep", "60").start()
        try {
            @Suppress("UNCHECKED_CAST")
            val started = CrdFixture::class.java.getDeclaredField("started").apply { isAccessible = true }.get(c) as MutableList<Process>
            started.add(0, earlier)
            c.close()
            fx = null
            val left = pids.filter { runs(it, real) }
            assertTrue(left.isEmpty(), "after close() no daemon the fixture started runs: $left of $pids")
            assertFalse(earlier.isAlive, "close() ended the earlier process too")
        } finally {
            earlier.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        }
    }

    @Test fun removeShimDeletesItAndRestoreShimPutsTheSameShimBack() {
        val c = start(slowMs = 300)
        val before = c.shim.readText()
        assertTrue(c.shim.canExecute(), "the shim of start()")
        c.removeShim()
        assertFalse(c.shim.exists(), "removeShim: no bin/crd")
        c.restoreShim()
        assertTrue(c.shim.isFile && c.shim.canExecute(), "restoreShim: bin/crd is executable")
        assertEquals(before, c.shim.readText(), "the same binary and slowMs as start()")
        assertTrue(c.realPath in before && "sleep 0.300" in before, before)
    }

    @Test fun crdOffWritesAndDeletesTheBrakeUnderTheFixturesHome() {
        val c = start()
        val off = File(c.f.home, ".claude-remote/crd.off")
        assertFalse(off.exists())
        c.crdOff(true)
        assertTrue(off.isFile, "crdOff(true) wrote crd.off")
        c.crdOff(true)
        assertTrue(off.isFile, "twice is still on")
        c.crdOff(false)
        assertFalse(off.exists(), "crdOff(false) deleted crd.off")
        c.crdOff(false)
        assertFalse(off.exists(), "twice is still off")
    }

    /** Kolo 2 x3 (RA-7): a restart keeps the daemon's own private tmux dir of [CrdFixture.start]. */
    @Test fun aRestartKeepsTheDaemonsOwnTmuxDir() {
        val c = CrdFixture.start(daemonTmuxTmpDir = { File(it.root, "sock-daemon").apply { mkdirs() } }).also { fx = it }
        val want = File(c.f.root, "sock-daemon").absolutePath
        fun tmuxDir(pid: Long) = String(File("/proc/$pid/environ").readBytes()).split('\u0000')
            .first { it.startsWith("TMUX_TMPDIR=") }.removePrefix("TMUX_TMPDIR=")
        assertEquals(want, tmuxDir(c.pid), "the first daemon")
        c.killOwnDaemon()
        c.restartDaemon()
        assertEquals(want, tmuxDir(c.pid), "the restarted daemon runs in the start's tmux dir")
        c.restartDaemon()
        assertEquals(want, tmuxDir(c.pid), "a restart over a live daemon too")
    }

    /** Kolo 2 x2/x4 + adv 4: killOwnDaemon returns once the daemon is reaped and no pidfile or tracking names it any more. */
    @Test fun killOwnDaemonReturnsOnceTheDaemonIsReapedAndForgetsItsPid() {
        val c = start()
        val first = c.pid
        assertTrue(first in tracked(c), "the first daemon is tracked")
        c.killOwnDaemon()
        assertFalse(File("/proc/$first").exists(), "/proc/$first is gone right after killOwnDaemon")
        assertEquals("", c.pidFile.readText().trim(), "the pidfile no longer names the dead daemon")
        assertFalse(first in tracked(c), "the dead daemon's pid is no longer tracked: ${tracked(c)}")
        assertFailsWith<IllegalStateException> { c.signalOwnDaemon("CONT") }
        c.restartDaemon()
        val second = c.pid
        assertTrue(second in tracked(c), "the restarted daemon is tracked: ${tracked(c)}")
        c.restartDaemon()
        assertFalse(second in tracked(c), "a daemon a restart ended is no longer tracked: ${tracked(c)}")
        val third = c.pid
        // sig reaches the daemon as asked: SIGTERM is no SIGKILL (exit 137)
        val daemon = CrdFixture::class.java.getDeclaredField("daemon").apply { isAccessible = true }.get(c) as Process
        assertEquals(third, daemon.pid())
        c.killOwnDaemon("TERM")
        assertNotEquals(128 + 9, daemon.exitValue(), "killOwnDaemon(\"TERM\") sent SIGTERM, not SIGKILL")
    }

    /** Kolo 2 K2: a signal crd does not end on fails killOwnDaemon after its 15 s wait; the daemon stays the fixture's own. */
    @Test fun aSignalThatDoesNotEndCrdFailsKillOwnDaemonAndTheDaemonStaysOwned() {
        val c = start()
        val real = c.realPath
        val pid = c.pid
        assertFailsWith<IllegalStateException> { c.killOwnDaemon("CONT") }
        assertTrue(runs(pid, real), "the daemon $pid still runs")
        assertEquals(pid, c.pid, "the pidfile still names it")
        assertTrue(pid in tracked(c), "it is still tracked")
        c.killOwnDaemon()
        assertFalse(runs(pid, real), "a SIGKILL then ends it")
    }

    /** adv P3 (MEDIUM): an rpc child that runs while the daemon is SIGKILLed ends with killOwnDaemon; nothing of the root outlives close(). */
    @Test fun anRpcChildOfAKilledDaemonEndsAndNothingOfTheRootOutlivesClose() {
        val c = start()
        val root = c.f.root.absolutePath
        val (probe, kids) = rpcSleep(c)
        try {
            c.killOwnDaemon()
            val afterKill = kids.filter { it.runs() }.map { it.pid() }
            probe.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            c.close()
            fx = null
            val afterClose = rootProcs(root).map { it.pid() }
            assertTrue(afterKill.isEmpty() && afterClose.isEmpty(),
                "rpc children still running after killOwnDaemon: $afterKill; processes of the root after close() without a restart: $afterClose")
        } finally {
            endLeftovers(root, kids + probe.toHandle())
        }
    }

    /**
     * killOwnDaemon ends what crd's own next start would reap (a crd child, a stopped one too: SIGKILL after SIGTERM) and
     * spares a client of the root and a tmux server with its panes; close() ends all of the root, SIGTERM first.
     */
    @Test fun killOwnDaemonSparesClientsAndTmuxAndCloseEndsAllOfTheRootTermFirst() {
        val c = start()
        val root = c.f.root.absolutePath
        val marks = Files.createTempDirectory("crdfx-term").toFile()
        val own = mutableListOf<ProcessHandle>()
        try {
            val rootEnv = mapOf("CRD_TEST_ROOT" to root, "HOME" to c.f.home.absolutePath)
            val childEnv = rootEnv + ("CRD_CHILD" to "0123456789abcdef")
            // a client of the root (stands for a `crd --stdio` of the shim): no crd child marker; on SIGTERM it takes 0.5 s, then
            // notes it — only a SIGKILL that waits for SIGTERM to work lets the note through
            val client = spawn(c, rootEnv, "sh", "-c", "trap 'sleep 0.5; echo term > ${marks.absolutePath}/client; exit 0' TERM; while :; do sleep 0.1; done")
            // a fugitive crd child, and a stopped one (SIGTERM stays pending: only the SIGKILL that follows ends it)
            val fugitive = spawn(c, childEnv, "sleep", "90")
            val stopped = spawn(c, childEnv, "sleep", "90")
            own += listOf(client.toHandle(), fugitive.toHandle(), stopped.toHandle())
            assertEquals(0, ProcessBuilder("kill", "-STOP", stopped.pid().toString()).start().waitFor())
            // a tmux server an rpc child started (it carries the marker, and so does its pane): crd's start never reaps it
            val tsock = File(c.f.root, "spare.sock").absolutePath
            assertEquals(0, spawn(c, childEnv + ("TMUX_TMPDIR" to c.f.tmuxTmpDir.absolutePath), "tmux", "-S", tsock, "new-session", "-d", "sleep 90")
                .waitFor(), "tmux new-session on $tsock")
            val tmuxPid = ProcessBuilder("tmux", "-S", tsock, "display-message", "-p", "#{pid}").apply {
                environment().apply { remove("TMUX"); remove("TMUX_PANE"); put("PATH", c.f.sandboxPath) }
            }.start().let { p -> p.inputStream.bufferedReader().readText().trim().toLong().also { p.waitFor() } }
            val tmux = ProcessHandle.of(tmuxPid).orElseThrow()
            val pane = tmux.descendants().toList()
            own += tmux
            own += pane
            assertTrue(pane.any { it.runs() }, "the tmux server's pane runs")
            Thread.sleep(300)   // the client's trap is set

            c.killOwnDaemon()
            assertFalse(fugitive.toHandle().runs(), "killOwnDaemon ended the fugitive crd child")
            assertFalse(stopped.toHandle().runs(), "killOwnDaemon ended the stopped crd child (SIGKILL after SIGTERM)")
            assertTrue(client.toHandle().runs(), "killOwnDaemon spared the client of the root")
            assertTrue(tmux.runs() && pane.all { it.runs() }, "killOwnDaemon spared the tmux server and its pane")

            c.close()
            fx = null
            val left = rootProcs(root)
            assertTrue(left.isEmpty(), "after close() a process of the root still runs: ${left.map { it.pid() }}")
            assertFalse(client.toHandle().runs() || tmux.runs() || pane.any { it.runs() }, "close() ended client, tmux server and pane")
            assertEquals("term", File(marks, "client").readTextOrEmpty().trim(), "close() sent SIGTERM first (the client's trap ran)")
        } finally {
            endLeftovers(root, own)
            safeDeleteTree(marks)
        }
    }

    /** adv 2: the fixture never writes or deletes through a symlink under its HOME (the targets lie in the root, outside HOME). */
    @Test fun theFixtureNeverWritesOrDeletesThroughASymlinkUnderItsHome() {
        val c = start()
        val canary = File(c.f.root, "canary").apply { writeText("CANARY") }
        // crd.off as a link
        val off = File(c.f.home, ".claude-remote/crd.off")
        Files.createSymbolicLink(off.toPath(), canary.toPath())
        assertFails { c.crdOff(true) }
        assertEquals("CANARY", canary.readText(), "crdOff(true) did not write through the link")
        Files.delete(off.toPath())
        // bin/crd as a link
        c.removeShim()
        Files.createSymbolicLink(c.shim.toPath(), canary.toPath())
        assertFails { c.restoreShim() }
        assertEquals("CANARY", canary.readText(), "restoreShim did not write through the link")
        Files.delete(c.shim.toPath())
        // bin/ as a link to a directory outside HOME
        val bin = c.shim.parentFile
        val elsewhereBin = File(c.f.root, "elsewhere-bin").apply { mkdirs() }
        val binCanary = File(elsewhereBin, "crd").apply { writeText("CANARY") }
        Files.move(bin.toPath(), File(c.f.root, "bin.old").toPath())
        Files.createSymbolicLink(bin.toPath(), elsewhereBin.toPath())
        assertFails { c.removeShim() }
        assertTrue(binCanary.exists(), "removeShim did not delete through the bin/ link")
        assertFails { c.restoreShim() }
        assertEquals("CANARY", binCanary.readText(), "restoreShim did not write through the bin/ link")
        // run/ as a link after a kill: the stale socket is never deleted through it
        c.killOwnDaemon()
        val run = c.sock.parentFile
        val elsewhere = File(c.f.root, "elsewhere-run").apply { mkdirs() }
        val sockCanary = File(elsewhere, "crd.sock").apply { writeText("CANARY") }
        Files.move(run.toPath(), File(c.f.root, "run.old").toPath())
        Files.createSymbolicLink(run.toPath(), elsewhere.toPath())
        assertFails { c.restartDaemon() }
        assertTrue(sockCanary.exists(), "startDaemon did not delete crd.sock through the run/ link")
    }

    /** adv 5: after close() every call is refused and the deleted root stays deleted; a second close() does nothing. */
    @Test fun nothingRunsAfterCloseAndASecondCloseIsQuiet() {
        val c = start()
        val root = c.f.root
        c.close()
        c.close()
        fx = null
        assertFailsWith<IllegalStateException> { c.restartDaemon() }
        assertFailsWith<IllegalStateException> { c.killOwnDaemon() }
        assertFailsWith<IllegalStateException> { c.restoreShim() }
        assertFailsWith<IllegalStateException> { c.removeShim() }
        assertFailsWith<IllegalStateException> { c.crdOff(true) }
        assertFalse(root.exists(), "use after close() recreated ${root.list()?.toList()} in the deleted root")
    }
}
