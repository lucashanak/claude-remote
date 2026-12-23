package com.clauderemote.integration

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * The real crd (`CRD_BIN`, built by `crd/build.sh`; in CI by the `test` job itself) behind a real sshd, on the private root of an
 * [SshdFixture] — moved out of `CrdIntegrationTest` unchanged (K0.0, KBT-16, KCT-10) so that every integration class that needs the
 * daemon (B2b `CrdEvIntegrationTest`, B2c `TxHandoverIntegrationTest`) starts it through the SAME safety rules, in one place:
 * the daemon runs in crd's test mode on the fixture's root (`CRD_TEST_ROOT`, HOME and TMUX_TMPDIR under it, no systemd, no D-Bus),
 * never on the box; `~/.claude-remote/crd/bin/crd` of the fixture's HOME is a small script that runs the copied binary in that test
 * mode (no symlink out of the root); `.crd-test-root` marks the root; `crd.pid` names the one daemon this fixture started — the
 * root of the sandbox's `ps` and the only PID [signalOwnDaemon] ever signals (no pgrep/pkill, never a lookup by name); the daemon
 * ends through its own [Process]. Without `CRD_BIN` the class is skipped locally and FAILS in CI.
 *
 * C0i-4: the daemon's public life cycle ([killOwnDaemon], [restartDaemon], [removeShim]/[restoreShim], [crdOff]) so that a rig
 * never starts, signals or replaces crd itself: every `crd serve` still starts in [startDaemon] only. [close] ends every
 * `crd serve` this fixture started (a restarted one too) through its own [Process], then every process whose environment
 * carries this fixture's root (`CRD_TEST_ROOT=<root>`: crd's rpc children, also those a SIGKILL left behind, a `crd --stdio`
 * of the shim, a tmux server an rpc child started) — the rule of crd's testenv: a signal only to a process of the own root.
 * The fixture writes and deletes under its HOME never through a symlink; after [close] every call is refused.
 */
internal class CrdFixture private constructor(val f: SshdFixture) {
    private var daemon: Process? = null
    /** Every daemon this fixture started, in order ([close] ends each one, not only the last). */
    private val started = mutableListOf<Process>()
    private lateinit var real: File
    private var slowMs = 0
    private lateinit var daemonTmux: File
    @Volatile private var closed = false

    /** The daemon's stdout/stderr, for a failing test's dump. */
    var daemonOut: File? = null
        private set

    companion object {
        /**
         * The fixture, the daemon up. [slowMs]: a slowed shim (it starts the binary that much later), so an OFF lands while the
         * attempt still opens; [reapDelayMs]: sshd reaps every command that long after its output ended (P3/P5: a slot given back
         * at our own CLOSE shows up there); [daemonTmuxTmpDir]: the daemon in another (private) tmux environment than the shell of
         * sshd's exec (RA-7), given the fixture; [binary]: another crd than `CRD_BIN` (an older version, B6).
         */
        fun start(
            sshdConfig: String = "MaxSessions 10\n",
            reapDelayMs: Long = 0,
            slowMs: Int = 0,
            daemonTmuxTmpDir: (SshdFixture) -> File = { it.tmuxTmpDir },
            binary: File? = null,
        ): CrdFixture {
            assumeTrue(SshdFixture.unsupportedReason ?: "", SshdFixture.isSupported)
            val bin = System.getenv("CRD_BIN")?.let(::File)?.takeIf { it.canExecute() }
            if (bin == null) {
                if (System.getenv("CI") != null) fail("CRD_BIN is not set or not executable: CI must build crd for this test (tests.yml)")
                assumeTrue("CRD_BIN not set (build it with crd/build.sh)", false)
            }
            val fx = CrdFixture(SshdFixture.start(sshdConfig, reapDelayMs = reapDelayMs))
            try {
                val f = fx.f
                f.startTmuxServer()
                // as ExecRoutingIntegrationTest: `ps` shows only this sandbox's processes, so the reconcile probe never reads the
                // config dirs of the box's LIVE claude processes (and its claude section does not change with them between reads).
                // Q6: by the fixture's process tree (sshd, the private tmux server, the daemon's pidfile), never another's environ
                f.writeSandboxPs(File(f.root, "crd.pid"))
                File(f.root, ".crd-test-root").writeText("")
                val real = File(f.root, "crd-real")
                (binary ?: bin!!).copyTo(real, overwrite = true)
                real.setExecutable(true, true)
                fx.real = real
                fx.slowMs = slowMs
                fx.daemonTmux = daemonTmuxTmpDir(f)
                fx.installShim(real, slowMs)
                fx.startDaemon(real, fx.daemonTmux)
            } catch (e: Throwable) {
                runCatching { fx.close() }
                throw e
            }
            return fx
        }
    }

    private fun open() = check(!closed) { "this CrdFixture is closed" }

    /** [file] under the fixture's HOME through the real path of its parent: a symlinked directory that leads out is refused. */
    private fun underHome(file: File): Path {
        val parent = file.parentFile.toPath().toRealPath()
        check(parent.startsWith(f.home.toPath().toRealPath())) { "$file leads out of the fixture's HOME (to $parent)" }
        return parent.resolve(file.name)
    }

    /** Writes [text] to [file] under HOME, never through a symlink (O_NOFOLLOW: a link there fails the write). */
    private fun writeUnderHome(file: File, text: String) {
        Files.write(underHome(file), text.toByteArray(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
    }

    /** Deletes [file] under HOME when it is there (a link as a link, never through a symlinked directory). */
    private fun deleteUnderHome(file: File) {
        if (Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) Files.delete(underHome(file))
    }

    /** `bin/crd` of the fixture's HOME: the copied binary in crd's test mode on the fixture root. */
    private fun installShim(real: File, slowMs: Int = 0) {
        val bin = File(f.home, ".claude-remote/crd/bin").apply { mkdirs() }
        // slowMs: a slowed path (the shim starts the binary that much later), so an OFF lands while the attempt still opens
        val pause = if (slowMs > 0) "sleep ${"%.3f".format(java.util.Locale.ROOT, slowMs / 1000.0)}\n" else ""
        val shim = File(bin, "crd")
        writeUnderHome(shim, "#!/bin/sh\n${pause}CRD_TEST_ROOT='${f.root.absolutePath}'\nexport CRD_TEST_ROOT\nexec '${real.absolutePath}' \"\$@\"\n")
        shim.setExecutable(true, true)
    }

    private fun startDaemon(real: File, tmuxTmpDir: File = f.tmuxTmpDir) {
        open()
        check(started.none { it.isAlive }) { "a daemon of this fixture still runs: one crd serve at a time" }
        val sock = File(f.home, ".claude-remote/crd/run/crd.sock")
        // a daemon that was killed leaves its socket behind; the wait below must see the NEW daemon's socket (crd unlinks a stale
        // one itself, the lock being free), so the stale file goes first — only once no daemon of this fixture runs (above)
        deleteUnderHome(sock)
        val xdg = File(f.root, "xdg").apply { mkdirs(); setReadable(true, true); setWritable(true, true); setExecutable(true, true) }
        val out = File(f.root, "crd-serve.out").also { daemonOut = it }
        val pb = ProcessBuilder(real.absolutePath, "serve").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(out))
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
        val p = pb.start().also { daemon = it; started += it }
        f.trackPid(p.pid())
        File(f.root, "crd.pid").writeText("${p.pid()}\n")   // a root of the sandbox's `ps` (Q6) and the one PID Q1 may stop
        val end = System.nanoTime() + 15_000_000_000
        while (!sock.exists()) {
            check(p.isAlive) { "crd serve ended: ${out.readTextOrEmpty()}" }
            check(System.nanoTime() < end) { "no crd socket after 15 s: ${out.readTextOrEmpty()}" }
            Thread.sleep(50)
        }
    }

    /** The sessions sshd has open right now on the fixture: `Starting session:` minus `Close session:` of its log. */
    fun sshdOpenSessions(): Int {
        val lines = File(f.root, "sshd.log").let { if (it.isFile) it.readLines() else emptyList() }
        return lines.count { "Starting session:" in it } - lines.count { "Close session:" in it }
    }

    fun peakOfSshdSessions(scope: CoroutineScope, peak: AtomicInteger) = scope.launch(Dispatchers.IO) {
        while (isActive) { peak.accumulateAndGet(sshdOpenSessions(), ::maxOf); delay(20) }
    }

    /** SIGSTOP/SIGCONT of THIS fixture's own daemon only: the pid it started and wrote to its pidfile, never a lookup. */
    fun signalOwnDaemon(sig: String) {
        open()
        val pid = File(f.root, "crd.pid").readText().trim().toLongOrNull()
        check(pid != null && pid == daemon!!.pid() && daemon!!.isAlive) { "the pidfile names this test's own daemon" }
        assertEquals(0, ProcessBuilder("kill", "-$sig", pid.toString()).start().waitFor(), "kill -$sig $pid")
    }

    /**
     * [sig] (default SIGKILL) to THIS fixture's own daemon, by the pid of its pidfile checked against its own [Process] (as
     * [signalOwnDaemon]), then waits until that process has ended (the pidfile is emptied, its pid untracked). Then ends what
     * crd's own next start would reap: every process of the root with crd's child marker (`CRD_CHILD`) that is no tmux server
     * nor below one — an rpc child a SIGKILL orphaned. A `crd --stdio` client and the sessions of a tmux server stay (as on a
     * real crash); [close] ends them.
     */
    fun killOwnDaemon(sig: String = "KILL") {
        open()
        signalOwnDaemon(sig)
        val p = daemon!!
        check(p.waitFor(15, TimeUnit.SECONDS)) { "crd serve ${p.pid()} still runs 15 s after SIG$sig" }
        forget(p)
        endRootProcesses(crdChildrenOnly = true)
    }

    /**
     * A new `crd serve` through the same [startDaemon] as [start] (its environment, tmux dir, pidfile and tracking); the old
     * daemon is ended first when it still runs (through its own [Process]) and must be gone before the new one starts.
     */
    fun restartDaemon() {
        open()
        daemon?.let { old -> end(old); check(!old.isAlive) { "the old crd serve ${old.pid()} did not end" } }
        startDaemon(real, daemonTmux)
    }

    /** Deletes `bin/crd` of the fixture's HOME (the shim): the client finds no crd there. */
    fun removeShim() {
        open()
        deleteUnderHome(File(f.home, ".claude-remote/crd/bin/crd"))
    }

    /** Puts `bin/crd` back as [start] wrote it (the same binary and `slowMs`). */
    fun restoreShim() {
        open()
        installShim(real, slowMs)
    }

    /** Writes ([on]) or deletes `~/.claude-remote/crd.off` of the fixture's HOME. */
    fun crdOff(on: Boolean) {
        open()
        val off = File(f.home, ".claude-remote/crd.off")
        if (on) {
            off.parentFile.mkdirs()
            writeUnderHome(off, "")
        } else {
            deleteUnderHome(off)
        }
    }

    private fun end(p: Process) {
        if (p.isAlive) {
            p.destroy()
            if (!p.waitFor(5, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                p.waitFor(5, TimeUnit.SECONDS)
            }
        }
        if (!p.isAlive) forget(p)
    }

    /** A reaped daemon: its pid leaves the sshd fixture's tracking and the pidfile, so no later signal can reach a reused pid. */
    private fun forget(p: Process) {
        f.untrackPid(p.pid())
        val pidFile = File(f.root, "crd.pid")
        if (pidFile.readTextOrEmpty().trim() == p.pid().toString()) pidFile.writeText("")
    }

    /**
     * Live processes of this uid whose environment carries `CRD_TEST_ROOT=<this root>`, never this JVM or an ancestor of it;
     * [crdChildrenOnly]: only those with crd's child marker that are no tmux server nor below one (crd's own reap rule,
     * `rpc/children.go`; the walk ends at this JVM, as crd's ends at crd: the panes this test runs in are not the fixture's).
     * The handle is taken before `environ` is read, so it holds that process's start time: a reused pid is never signalled.
     */
    private fun rootProcesses(crdChildrenOnly: Boolean): List<ProcessHandle> {
        val mark = "CRD_TEST_ROOT=${f.root.absolutePath}"
        val jvm = generateSequence(ProcessHandle.current()) { it.parent().orElse(null) }.map { it.pid() }.toSet()
        return File("/proc").listFiles().orEmpty().mapNotNull { dir ->
            val pid = dir.name.toLongOrNull()?.takeIf { it > 1 && it !in jvm } ?: return@mapNotNull null
            val h = ProcessHandle.of(pid).orElse(null) ?: return@mapNotNull null
            val env = runCatching { File(dir, "environ").readBytes() }.getOrNull()?.let { String(it).split('\u0000') }
                ?: return@mapNotNull null
            val wanted = mark in env && procState(pid) != 'Z' &&
                (!crdChildrenOnly || (env.any { it.startsWith("CRD_CHILD=") && it.length > "CRD_CHILD=".length } && !underTmuxServer(pid, jvm)))
            h.takeIf { wanted }
        }
    }

    private fun procStat(pid: Long): String? = runCatching { File("/proc/$pid/stat").readText() }.getOrNull()

    private fun procState(pid: Long): Char? = procStat(pid)?.let { s -> s.substringAfterLast(')').trim().firstOrNull() }

    /** [pid] is a tmux server (named so AND its executable is tmux) or below one, the ppid chain ending at [stop]. */
    private fun underTmuxServer(start: Long, stop: Set<Long>): Boolean {
        var pid = start
        repeat(64) {
            if (pid <= 1 || pid in stop) return false
            val stat = procStat(pid) ?: return false
            val comm = stat.substringAfter('(').substringBeforeLast(')')
            val exe = runCatching { Files.readSymbolicLink(Path.of("/proc/$pid/exe")).fileName.toString().removeSuffix(" (deleted)") }.getOrNull()
            if (comm.startsWith("tmux: server") && exe == "tmux") return true
            pid = stat.substringAfterLast(')').trim().split(' ').getOrNull(1)?.toLongOrNull() ?: return false
        }
        return false
    }

    /** SIGTERM to every process of [rootProcesses], ≤ 3 s, then SIGKILL to what still runs (and what forked meanwhile), ≤ 5 s. */
    private fun endRootProcesses(crdChildrenOnly: Boolean) {
        fun await(hs: List<ProcessHandle>, ms: Long) {
            val end = System.nanoTime() + ms * 1_000_000
            while (hs.any { it.isAlive && procState(it.pid()) != 'Z' } && System.nanoTime() < end) Thread.sleep(20)
        }
        val term = rootProcesses(crdChildrenOnly)
        term.forEach { it.destroy() }
        await(term, 3_000)
        val kill = rootProcesses(crdChildrenOnly)
        kill.forEach { it.destroyForcibly() }
        await(kill, 5_000)
        val left = rootProcesses(crdChildrenOnly)
        check(left.isEmpty()) { "processes of the fixture root still run after SIGKILL: ${left.map { it.pid() }}" }
    }

    /**
     * Every `crd serve` this fixture started ends through its own [Process] (never a search by name), then every process of the
     * fixture's root ([rootProcesses]: SIGTERM, then SIGKILL), then the sshd fixture. A second call does nothing.
     */
    fun close() {
        if (closed) return
        closed = true
        started.toList().forEach { p -> runCatching { end(p) } }
        val swept = runCatching { endRootProcesses(crdChildrenOnly = false) }
        f.close()
        swept.getOrThrow()
    }
}
