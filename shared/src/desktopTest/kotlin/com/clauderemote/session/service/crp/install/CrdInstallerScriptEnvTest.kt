package com.clauderemote.session.service.crp.install

import com.clauderemote.session.service.StdinScript
import com.clauderemote.session.service.crp.install.CrdInstaller.Request
import com.clauderemote.testsupport.safeDeleteTree
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * D8 / KH-7: B1b's installer run the way the app sends it ([StdinScript.EXEC] by bash, first line + script on stdin), in
 * the environment every installer test must have: private `HOME`, private `XDG_RUNTIME_DIR`, `DBUS_SESSION_BUS_ADDRESS`
 * on a socket that does not exist, `CRD_TEST_ROOT`, and `systemctl`/`curl` shims first on PATH that only log. With all
 * of that no call can reach the live user manager (the crd of both devices after go-live).
 *
 * RED until `crd/install/crd-install.sh` arrives with B1b (never a skip).
 */
class CrdInstallerScriptEnvTest {
    private val base = File(System.getProperty("java.io.tmpdir")).resolve("crd-env-${System.nanoTime()}").also { it.mkdirs() }

    @AfterTest fun tearDown() { safeDeleteTree(base) }

    private fun script(): String = B1bFiles.install("crd-install.sh").readText()

    private class Ran(val out: String, val exit: Int, val shimLog: List<String>)

    /** `systemctl` and `curl` doubles that log every call to [log]; [systemctlTail] answers (default: fail). */
    private fun shims(dir: File, log: File, systemctlTail: String = "exit 1\n"): File = dir.also { d ->
        d.mkdirs()
        for (name in listOf("systemctl", "curl")) {
            val tail = if (name == "systemctl") systemctlTail else "exit 1\n"
            File(d, name).apply { writeText("#!/bin/sh\necho \"$name \$*\" >> '${log.absolutePath}'\n$tail"); setExecutable(true) }
        }
    }

    /** One run: [firstLine] + the installer on the stdin of [StdinScript.EXEC]; [shimDir] first on PATH. */
    private fun run(root: File, shimDir: File, log: File, firstLine: String): Ran {
        val home = File(root, "home").also { it.mkdirs() }
        val xdg = File(root, "run").also { it.mkdirs(); it.setReadable(false, false); it.setReadable(true, true) }
        val p = ProcessBuilder("bash", "-c", StdinScript.EXEC).directory(home).also { pb ->
            val env = pb.environment()
            env.clear()
            env["PATH"] = shimDir.absolutePath + File.pathSeparator + "/usr/local/bin:/usr/bin:/bin"
            env["HOME"] = home.absolutePath
            env["XDG_RUNTIME_DIR"] = xdg.absolutePath
            env["DBUS_SESSION_BUS_ADDRESS"] = "unix:path=" + File(root, "no-such-bus").absolutePath
            env["CRD_TEST_ROOT"] = root.absolutePath
            env["TMUX_TMPDIR"] = File(root, "tmux").also { it.mkdirs() }.absolutePath // missing = tmux takes /tmp, the live socket
            env["LC_ALL"] = "C.UTF-8"
            pb.redirectError(ProcessBuilder.Redirect.DISCARD)
        }.start()
        val stdin = StdinScript.stdin(firstLine + "\n" + script())
        val writer = Thread { try { p.outputStream.use { it.write(stdin) } } catch (_: java.io.IOException) {} }.also { it.start() }
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(120, TimeUnit.SECONDS)) { p.destroyForcibly(); fail("installer did not finish") }
        writer.join(5_000)
        return Ran(out, p.exitValue(), if (log.isFile) log.readLines() else emptyList())
    }

    private fun tree(dir: File): List<String> = dir.walkTopDown().map { it.relativeTo(dir).path }.sorted().toList()

    /**
     * Every entry under [dir], symlinks not followed: path, kind, size, mtime (ns), content hash or link target. Equal
     * snapshots = nothing was created, removed, written or touched.
     */
    private fun snapshot(dir: File): List<String> {
        val root = dir.toPath()
        return java.nio.file.Files.walk(root).use { s ->
            s.map { p ->
                val a = java.nio.file.Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                val what = when {
                    a.isSymbolicLink -> "link->" + java.nio.file.Files.readSymbolicLink(p)
                    a.isRegularFile -> "file " + a.size() + " " + java.security.MessageDigest.getInstance("SHA-256").digest(java.nio.file.Files.readAllBytes(p)).joinToString("") { "%02x".format(it) }
                    a.isDirectory -> "dir"
                    else -> "other"
                }
                "${root.relativize(p)} $what mtime=${a.lastModifiedTime().to(TimeUnit.NANOSECONDS)}"
            }.sorted().toList()
        }
    }

    /** An installed crd as B1b's installer leaves it, plus the transaction of a cut-off run ([txn]; null = none). */
    private fun installedHome(home: File, txn: String?) {
        val crd = File(home, ".claude-remote/crd").also { it.mkdirs() }
        val bin = File(crd, "bin").also { it.mkdirs() }
        File(crd, "install.lock").writeText("")
        File(crd, "install.last").writeText(
            "CRD_AT=1700000000\nCRD_UPGRADED\nCRD_VERSION=0.2.0\nCRD_ACTIVE=1\nCRD_RESTARTS=0\nCRD_UNIT=claude-remote-crd.service\nCRD_END\n"
        )
        if (txn != null) File(crd, "install.txn").writeText(txn + "\n")
        File(bin, "crd-0.1.0").writeText("old binary")
        File(bin, "crd-0.2.0").writeText("new binary")
        // links stay inside this test's own root (never a link out of it)
        java.nio.file.Files.createSymbolicLink(File(bin, "crd").toPath(), File(bin, "crd-0.2.0").toPath())
        java.nio.file.Files.createSymbolicLink(File(bin, "crd.prev").toPath(), File(bin, "crd-0.1.0").toPath())
        val ud = File(home, ".config/systemd/user").also { it.mkdirs() }
        val unit = File(ud, "claude-remote-crd.service").also { it.writeText("[Unit]\nDescription=claude-remote relay daemon (crd)\n") }
        val wants = File(ud, "default.target.wants").also { it.mkdirs() }
        java.nio.file.Files.createSymbolicLink(File(wants, unit.name).toPath(), unit.toPath())
    }

    /**
     * I1 (dodatek 2) / RK-05: Settings runs `status` by itself when it opens, so `status` must change nothing on the
     * server — no file, no mtime, no unit, no lock — and call `systemctl` only to ask (`--user show`), also with the
     * transaction of a cut-off run waiting (it names it with `CRD_PENDING`, the next change finishes it).
     */
    @Test fun statusChangesNothingAndOnlyAsksSystemctl() {
        val answer = "case \"\$*\" in *show*) printf 'ActiveState=active\\nSubState=running\\nMainPID=0\\nNRestarts=3\\nNeedDaemonReload=no\\n'; exit 0 ;; esac\nexit 1\n"
        val cases = listOf(
            Triple("bin", "bin claude-remote-crd.service 0.1.0 0.2.0 -", "bin"),
            Triple("gen", "gen claude-remote-crd.service claude-remote-crd-2.service 0.2.0", "gen"),
            Triple("garbage", "zzz what", "unknown"),
            Triple("none", null, null),
        )
        for ((name, txn, pending) in cases) {
            val root = File(base, "root-status-$name").also { it.mkdirs() }
            val log = File(root, "shims.log")
            val shimDir = shims(File(root, "shims"), log, answer)
            val home = File(root, "home").also { it.mkdirs() }
            installedHome(home, txn)
            val before = snapshot(home)
            val r = run(root, shimDir, log, CrdInstaller.firstLine(Request.status()))
            val res = assertIs<CrdResult.Finished>(CrdInstaller.parse(r.out), "$name: ${r.out}")
            assertEquals(CrdOutcome.Ok, res.outcome, "$name: ${r.out}")
            assertEquals(pending, res.pending, "$name: CRD_PENDING names the open transaction: ${r.out}")
            assertEquals(true, res.report?.active, "$name: ${r.out}")
            assertEquals(3, res.report?.restarts, "$name: ${r.out}")
            assertEquals("claude-remote-crd.service", res.report?.unit, "$name: ${r.out}")
            assertEquals(CrdLastRun(CrdOutcome.Upgraded, 1_700_000_000L), CrdInstaller.lastRun(res.last), "$name: install.last repeated")
            assertTrue(r.shimLog.isNotEmpty(), "$name: status asked the manager")
            assertEquals(emptyList(), r.shimLog.filterNot { it.startsWith("systemctl --user show ") }, "$name: only systemctl --user show")
            assertEquals(before, snapshot(home), "$name: status changed nothing under HOME")
        }
        // nothing installed: status creates nothing, not even ~/.claude-remote/crd or the lock
        val root = File(base, "root-status-empty").also { it.mkdirs() }
        val log = File(root, "shims.log")
        val shimDir = shims(File(root, "shims"), log, answer)
        val home = File(root, "home").also { it.mkdirs() }
        val before = snapshot(home)
        val r = run(root, shimDir, log, CrdInstaller.firstLine(Request.status()))
        val res = assertIs<CrdResult.Finished>(CrdInstaller.parse(r.out), r.out)
        assertEquals(CrdOutcome.Ok, res.outcome, r.out)
        assertEquals(null, res.report?.version, r.out)
        assertEquals(null, res.pending, r.out)
        assertEquals(emptyList(), r.shimLog.filterNot { it.startsWith("systemctl --user show ") })
        assertEquals(before, snapshot(home), "status on an empty HOME created nothing")
    }

    @Test fun shimOutsideTheTestRootIsRefusedByTheTestGuardBeforeAnyCall() {
        val root = File(base, "root").also { it.mkdirs() }
        val log = File(base, "outside-shims.log")
        val outside = shims(File(base, "outside-shims"), log) // NOT under CRD_TEST_ROOT
        val r = run(root, outside, log, CrdInstaller.firstLine(Request.status()))
        val res = assertIs<CrdResult.Finished>(CrdInstaller.parse(r.out), r.out)
        assertEquals(CrdOutcome.Failed(CrdFailure.TestGuard), res.outcome, r.out)
        assertEquals(emptyList(), r.shimLog, "test-guard comes before any systemctl or curl call")
    }

    @Test fun refusedArgumentsRunNothing() {
        val root = File(base, "root-args").also { it.mkdirs() }
        val log = File(root, "shims.log")
        val shimDir = shims(File(root, "shims"), log)
        val before = tree(File(root, "home").also { it.mkdirs() })
        // built by hand, past the client's own validation: the script must refuse it as well
        for (v in listOf("\$(touch pwned)", "'", "../..", "", "x".repeat(10_000))) {
            val line = "CRD_MODE='install' CRD_VER=${CrdInstaller.sq(v)} CRD_SHA=${CrdInstaller.sq(v)} CRD_SRC=${CrdInstaller.sq(v)}"
            val r = run(root, shimDir, log, line)
            val res = assertIs<CrdResult.Finished>(CrdInstaller.parse(r.out), r.out)
            assertEquals(CrdOutcome.Failed(CrdFailure.Args), res.outcome, "value <${v.take(20)}>: ${r.out}")
            assertEquals(emptyList(), r.shimLog)
            assertEquals(before, tree(File(root, "home")), "nothing written for <${v.take(20)}>")
        }
    }

    @Test fun inThePrivateEnvironmentEveryCallGoesToTheShim() {
        val root = File(base, "root-ok").also { it.mkdirs() }
        val log = File(root, "shims.log")
        val shimDir = shims(File(root, "shims"), log)
        val r = run(root, shimDir, log, CrdInstaller.firstLine(Request.status()))
        val res = assertIs<CrdResult.Finished>(CrdInstaller.parse(r.out), r.out)
        assertNotEquals<CrdOutcome>(CrdOutcome.Failed(CrdFailure.TestGuard), res.outcome, "shim under the root passes the guard: ${r.out}")
        assertTrue(r.shimLog.filter { it.startsWith("systemctl") }.all { it.startsWith("systemctl --user ") }, r.shimLog.toString())
        assertTrue(r.shimLog.none { it.contains("daemon-reload") }, r.shimLog.toString())
    }
}
