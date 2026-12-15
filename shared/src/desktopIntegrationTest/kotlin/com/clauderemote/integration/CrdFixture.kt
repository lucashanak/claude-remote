package com.clauderemote.integration

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.junit.Assume.assumeTrue
import java.io.File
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
 */
internal class CrdFixture private constructor(val f: SshdFixture) {
    private var daemon: Process? = null

    /** The daemon's stdout/stderr, for a failing test's dump. */
    var daemonOut: File? = null
        private set

    companion object {
        /**
         * The fixture, the daemon up. [slowMs]: a slowed shim (it starts the binary that much later), so an OFF lands while the
         * attempt still opens; [reapDelayMs]: sshd reaps every command that long after its output ended (P3/P5: a slot given back
         * at our own CLOSE shows up there); [daemonTmuxTmpDir]: the daemon in another (private) tmux environment than the shell of
         * sshd's exec (RA-7), given the fixture.
         */
        fun start(
            sshdConfig: String = "MaxSessions 10\n",
            reapDelayMs: Long = 0,
            slowMs: Int = 0,
            daemonTmuxTmpDir: (SshdFixture) -> File = { it.tmuxTmpDir },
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
                bin!!.copyTo(real, overwrite = true)
                real.setExecutable(true, true)
                fx.installShim(real, slowMs)
                fx.startDaemon(real, daemonTmuxTmpDir(f))
            } catch (e: Throwable) {
                runCatching { fx.close() }
                throw e
            }
            return fx
        }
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
        val pid = File(f.root, "crd.pid").readText().trim().toLong()
        check(pid == daemon!!.pid() && daemon!!.isAlive) { "the pidfile names this test's own daemon" }
        assertEquals(0, ProcessBuilder("kill", "-$sig", pid.toString()).start().waitFor(), "kill -$sig $pid")
    }

    /** The daemon ends through its own [Process] (never a search by name), then the sshd fixture. */
    fun close() {
        daemon?.let { p -> p.destroy(); if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly() }
        f.close()
    }
}
