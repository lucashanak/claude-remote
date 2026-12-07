package com.clauderemote.session.service.crp.install

import com.clauderemote.session.service.StdinScript
import com.clauderemote.session.service.crp.install.CrdInstaller.Mode
import com.clauderemote.session.service.crp.install.CrdInstaller.Request
import com.clauderemote.testsupport.safeDeleteTree
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * D2 / KK-02: the body's first line `CRD_MODE=… CRD_VER=… CRD_SHA=… CRD_SRC=…`. Values are validated with the script's
 * rules (an invalid one is never sent) and single-quoted on top; the quoting is checked in a real bash with hostile
 * values, in a private directory, and nothing they name may run.
 */
class CrdInstallerFirstLineTest {
    private val sha = "0123456789abcdef".repeat(4)
    private val url = "https://github.com/lucashanak/claude-remote/releases/download/v1.0.600/crd-linux-amd64"
    private val root = File(System.getProperty("java.io.tmpdir")).resolve("crd-firstline-${System.nanoTime()}").also { it.mkdirs() }

    @AfterTest fun tearDown() { safeDeleteTree(root) }

    @Test fun validLinesForEveryMode() {
        assertEquals(
            "CRD_MODE='install' CRD_VER='1.2.3' CRD_SHA='$sha' CRD_SRC='$url'",
            CrdInstaller.firstLine(Request(Mode.INSTALL, "1.2.3", sha, url)),
        )
        assertEquals("CRD_MODE='upgrade' CRD_VER='0.10.0' CRD_SHA='$sha' CRD_SRC='upload'", CrdInstaller.firstLine(Request(Mode.UPGRADE, "0.10.0", sha, "upload")))
        assertEquals("CRD_MODE='rollback' CRD_VER='' CRD_SHA='' CRD_SRC=''", CrdInstaller.firstLine(Request.rollback()))
        assertEquals("CRD_MODE='status' CRD_VER='' CRD_SHA='' CRD_SRC=''", CrdInstaller.firstLine(Request.status()))
        assertEquals("CRD_MODE='remove' CRD_VER='' CRD_SHA='' CRD_SRC=''", CrdInstaller.firstLine(Request.remove()))
        // rollback may name the version it expects
        assertEquals("CRD_MODE='rollback' CRD_VER='1.2.2' CRD_SHA='' CRD_SRC=''", CrdInstaller.firstLine(Request(Mode.ROLLBACK, "1.2.2")))
    }

    @Test fun installAndUpgradeNeedAllThree() {
        for (m in listOf(Mode.INSTALL, Mode.UPGRADE)) {
            assertEquals("ver", CrdInstaller.invalidField(Request(m, "", sha, url)))
            assertEquals("sha", CrdInstaller.invalidField(Request(m, "1.2.3", "", url)))
            assertEquals("src", CrdInstaller.invalidField(Request(m, "1.2.3", sha, "")))
            assertNull(CrdInstaller.invalidField(Request(m, "1.2.3", sha, url)))
        }
    }

    /** Hostile and malformed values (the script's own test list: `$(touch x)`, `'`, `../..`, empty, 10 KB). */
    private val badVers = listOf("1.2", "1.2.3.4", "01.2.3", "1.2.3 ", " 1.2.3", "1.2.3\n", "1.2.3\nrm -rf ~", "v1.2.3", "1.2.3-rc1",
        "1234567890.0.0", "\$(touch x)", "1.2.3'", "1.2.3;id", "１.2.3", "x".repeat(10_000))
    private val badShas = listOf(sha.uppercase(), sha.dropLast(1), sha + "0", "$sha\n", "\$(touch x)", "'$sha'", "g".repeat(64))
    private val badSrcs = listOf("http://github.com/x", "https://", "https://a b", "https://x/\$(touch x)", "https://x/'y", "https://x/`id`",
        "https://x/;id", "https://x/\nid", "file:///etc/passwd", "../..", "uploads", "https://" + "a".repeat(2050), "ftp://x")

    @Test fun everyBadValueIsRefusedBeforeAnythingIsSent() {
        for (v in badVers) {
            assertEquals("ver", CrdInstaller.invalidField(Request(Mode.INSTALL, v, sha, url)), "ver ${v.take(40)}")
            assertEquals("ver", CrdInstaller.invalidField(Request(Mode.ROLLBACK, v)), "rollback ver ${v.take(40)}")
            assertFailsWith<IllegalArgumentException> { CrdInstaller.firstLine(Request(Mode.INSTALL, v, sha, url)) }
            assertFailsWith<IllegalArgumentException> { CrdInstaller.stdin(Request(Mode.INSTALL, v, sha, url), "true") }
        }
        for (v in badShas) {
            assertEquals("sha", CrdInstaller.invalidField(Request(Mode.UPGRADE, "1.2.3", v, url)), "sha ${v.take(40)}")
            assertEquals("sha", CrdInstaller.invalidField(Request(Mode.STATUS, "", v)), "status sha ${v.take(40)}")
        }
        for (v in badSrcs) {
            assertEquals("src", CrdInstaller.invalidField(Request(Mode.INSTALL, "1.2.3", sha, v)), "src ${v.take(40)}")
            assertEquals("src", CrdInstaller.invalidField(Request(Mode.REMOVE, "", "", v)), "remove src ${v.take(40)}")
        }
        // the longest URL the script takes passes, one more does not
        val max = "https://" + "a".repeat(2048 - 8)
        assertNull(CrdInstaller.invalidField(Request(Mode.INSTALL, "1.2.3", sha, max)))
        assertEquals("src", CrdInstaller.invalidField(Request(Mode.INSTALL, "1.2.3", sha, max + "a")))
    }

    @Test fun firstLineHasNoNewlineAndTheBodyFollowsIt() {
        val body = "echo body\n"
        val stdin = String(CrdInstaller.stdin(Request.status(), body), Charsets.UTF_8)
        val firstLine = CrdInstaller.firstLine(Request.status())
        assertEquals(firstLine + "\n" + body + "\n" + StdinScript.END + "\n", stdin)
        assertTrue('\n' !in CrdInstaller.firstLine(Request(Mode.INSTALL, "1.2.3", sha, url)))
    }

    /** Runs [line] then prints the four variables, in bash, in a private directory. */
    private fun evalInBash(line: String): Pair<List<String>, Set<String>> {
        val dir = File(root, "d${System.nanoTime()}").also { it.mkdirs() }
        val script = line + "\nprintf '%s\\0' \"\$CRD_MODE\" \"\$CRD_VER\" \"\$CRD_SHA\" \"\$CRD_SRC\"\n"
        val p = ProcessBuilder("bash", "-c", script).directory(dir).also {
            it.environment()["HOME"] = dir.absolutePath
            it.redirectError(ProcessBuilder.Redirect.DISCARD)
        }.start()
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
        check(p.waitFor(20, TimeUnit.SECONDS)) { "bash hung" }
        return out.split('\u0000').dropLast(1) to (dir.list()?.toSet() ?: emptySet())
    }

    @Test fun quotingKeepsHostileValuesLiteralInARealShell() {
        val hostile = listOf("\$(touch pwned)", "`touch pwned`", "'; touch pwned; '", "a'b", "''", "\\", "x\ny", "\$HOME", "!x", "a b", "*", "")
        for (v in hostile) {
            val line = "CRD_MODE=${CrdInstaller.sq("status")} CRD_VER=${CrdInstaller.sq(v)} CRD_SHA=${CrdInstaller.sq(v)} CRD_SRC=${CrdInstaller.sq(v)}"
            val (vars, files) = evalInBash(line)
            assertEquals(listOf("status", v, v, v), vars, "value <$v>")
            assertTrue(files.isEmpty(), "nothing ran for <$v>: $files")
        }
        // and a produced line reads back exactly
        val (vars, _) = evalInBash(CrdInstaller.firstLine(Request(Mode.INSTALL, "1.2.3", sha, url)))
        assertEquals(listOf("install", "1.2.3", sha, url), vars)
    }
}
