package com.clauderemote.integration

import com.clauderemote.connection.TmuxManager
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.RemoteDirScan
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.ClaudeConfig
import com.clauderemote.session.ClaudeHistoryScanner
import com.clauderemote.session.ClaudeMdFile
import com.clauderemote.session.ClaudeMdSave
import com.clauderemote.session.ClosedRead
import com.clauderemote.session.CommandFetcher
import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.AccountService
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ManifestCommands
import com.clauderemote.session.service.RemoteCloseState
import com.clauderemote.session.service.RemoteOpsService
import com.clauderemote.session.service.crp.conn.CrpKeyValueStore
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crp.layer.CrpRouted
import com.clauderemote.session.service.crp.layer.ProbeAnswers
import com.clauderemote.session.service.crp.layer.TaggedExec
import com.clauderemote.storage.PersistedSession
import com.clauderemote.storage.ServerStorage
import com.clauderemote.util.FileLogger
import com.clauderemote.util.LogShipper
import com.clauderemote.integration.testsupport.ThrottleRelay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.rules.Timeout
import org.junit.runner.Description
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Batch B7, the small commands over crd (`rpc.cmd`, flag `crd-cmd`) end to end: the real app side ([InputCrdRig.App]) and the REAL
 * crd behind a real sshd. The oracle for the way a command took is the daemon's own log (one `ev=rpc … tag=` line per rpc) and the
 * sandbox's log of every command sshd ran, never what the client says of itself.
 */
class CmdCrdIntegrationTest {
    companion object {
        @get:ClassRule @JvmStatic val classTimeout: Timeout = Timeout.seconds(1_500)
        private const val CRD_CMD = "crd-cmd"
        private val ON = arrayOf("crd-ev", "crd-tx", "crd-in", CRD_CMD)
        private const val HOSTILE = "claude-server-It's žluť"
        private const val DASHED = "-claude-server-x"
        private const val FOLDER = "It's žluťoučká složka"
        private const val TAIL = "žžžžžžžžžžžžžžžžžžžžžžžžžžžžžžžžžžžžžžžž"
        private const val UUID = "0f8e2c1a-1111-4222-8333-944455556666"

        /** Between the client and the daemon: `hide` = the daemon never hears of `rpc.cmd`, `hold` = its answers stand still, `cut` = the connection dies. */
        private val FILTER = """
            #!/usr/bin/python3 -I
            import os, subprocess, sys, threading, time
            p = subprocess.Popen(["@REAL@"] + sys.argv[1:], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
            def there(n): return os.path.exists("@DIR@/" + n)
            def put(fd, b):
                while b: b = b[os.write(fd, b):]
            def up():
                while True:
                    b = os.read(0, 65536)
                    if not b: break
                    put(p.stdin.fileno(), b.replace(b'"rpc.cmd"', b'"rpc.cmX"') if there("hide") else b)
                p.stdin.close()
            def down():
                while True:
                    b = os.read(p.stdout.fileno(), 65536)
                    if not b: break
                    while there("hold"): time.sleep(0.02)
                    put(1, b)
                os._exit(p.wait())
            for f in (up, down): threading.Thread(target=f, daemon=True).start()
            while True:
                if there("cut"):
                    os.unlink("@DIR@/cut"); p.kill(); os._exit(1)
                time.sleep(0.02)
        """.trimIndent() + "\n"
    }

    private var rig: InputCrdRig? = null
    private var closing: () -> Unit = {}

    @get:Rule val dumpOnFailure = object : TestWatcher() {
        override fun failed(e: Throwable?, description: Description?) { rig?.let { println(it.dump()) } }
        override fun finished(description: Description?) {
            runCatching { closing() }
            rig?.close()
        }
    }

    private fun rig(vararg on: String = ON, binary: File? = null) = InputCrdRig(on.toList(), binary).also { rig = it }

    // ---- the box ----

    private fun InputCrdRig.home(path: String) = File(f.home, path).apply { parentFile.mkdirs() }

    /** One `ev=rpc` line of the daemon per command that ran or was refused there. */
    private fun InputCrdRig.rpcs(tag: String? = null): List<String> =
        home(".claude-remote/crd/crd.log").readTextOrEmpty().lines().filter { " ev=rpc " in it && (tag == null || " tag=$tag " in it) }

    /** The tags of batch 3 the daemon saw. */
    private fun InputCrdRig.cmdTagsSeen(): Set<String> = TaggedExec.CMD.filter { rpcs(it).isNotEmpty() }.toSet()

    /** How often sshd ran a command holding [text] (every exec channel of the app; a command over crd is not there). */
    private fun InputCrdRig.stageA(text: String): Int = File(f.root, "remote-commands.log").readTextOrEmpty().windowed(text.length).count { it == text }

    private fun InputCrdRig.flag(name: String, on: Boolean) = File(f.root, "ctl/$name").apply { parentFile.mkdirs() }.let { if (on) it.writeText("") else it.delete() }
    private fun InputCrdRig.flagged(name: String) = File(f.root, "ctl/$name").exists()

    /** Puts [FILTER] before the daemon and `ctl/bin` ([inCrd]) first on the PATH of what runs over crd; before the app starts. */
    private fun InputCrdRig.filter() {
        File(f.root, "ctl/bin").mkdirs()
        val filter = File(f.root, "cmd-filter").apply {
            writeText(FILTER.replace("@DIR@", "${f.root}/ctl").replace("@REAL@", "${f.root}/crd-real")); setExecutable(true, true)
        }
        home(".claude-remote/crd/bin/crd").writeText("#!/bin/sh\nCRD_TEST_ROOT='${f.root}'\nPATH='${f.root}/ctl/bin':\"\$PATH\"\nexport CRD_TEST_ROOT PATH\nexec '$filter' \"\$@\"\n")
    }

    /** The connection of the app dies now, with whatever answer was under way; the next one is untouched. */
    private fun InputCrdRig.cut() {
        flag("cut", true); waitUntil(10_000, "the connection cut") { !flagged("cut") }
        flag("hold", false)
    }

    /** [program] does [body] first when a command over crd runs it; the same command over sshd is untouched. Needs [filter]. */
    private fun InputCrdRig.inCrd(program: String, body: String) = File(f.root, "ctl/bin/$program").apply {
        writeText("#!/bin/bash\nC='${f.root}/ctl'; PATH=\${PATH#\"\$C/bin:\"}\n$body\nexec $program \"\$@\"\n"); setExecutable(true, true)
    }

    /** The next `mv` of a crd child stops before it renames and does not listen to TERM, until `go`. */
    private fun InputCrdRig.stallMv() {
        inCrd("mv", "if [ -e \"\$C/stall\" ] && rmdir \"\${C:?}/once\" 2>/dev/null; then trap '' TERM HUP; : > \"\$C/stalled\"; while [ ! -e \"\$C/go\" ]; do sleep 0.02; done; fi")
        File(f.root, "ctl/once").mkdirs(); flag("stall", true)
    }

    private fun InputCrdRig.manifest(vararg names: String, folder: String = FOLDER) = home(".claude-remote/sessions.json").writeText(
        Json.encodeToString(names.map { PersistedSession("id-${it.hashCode()}", serverId, folder, tmuxSessionName = it) }))

    private fun InputCrdRig.cwdOf(name: String) = f.tmux("display-message", "-p", "-t", "=$name:", "#{pane_current_path}").out.trim()

    private fun modes(f: File) = PosixFilePermissions.toString(Files.getPosixFilePermissions(f.toPath()))

    // ---- the app ----

    private fun <T> bounded(ms: Long = 120_000, block: suspend CoroutineScope.() -> T): T = runBlocking { withTimeout(ms) { block() } }

    /** [cmd] over crd, or no result: never Stage A. The first calls may come before the switch of the server was read. */
    private suspend fun InputCrdRig.App.crd(tag: String, cmd: String, stdin: ByteArray? = null): ExecResult {
        val end = System.nanoTime() + 20_000_000_000
        while (true) {
            when (val r = orch.connectionRegistry.crp!!.route(rig!!.serverId, tag, cmd, stdin, 10_000, periodic = false)) {
                is CrpRouted.Done -> return r.result
                is CrpRouted.StageA -> check(System.nanoTime() < end) { "$tag never went over crd: ${r.why}" }
            }
            delay(100)
        }
    }

    private suspend fun InputCrdRig.App.exec(cmd: String, stdin: ByteArray? = null): ExecResult =
        assertNotNull(orch.connectionRegistry.execRun(rig!!.serverId, cmd, stdin = stdin, totalMs = 15_000), "no Stage A")

    /** crd is up and takes the small commands. */
    private fun InputCrdRig.App.awaitCmd() { awaitUp(); bounded { crd(TaggedExec.PANE_PROBE, "echo up") } }

    private fun InputCrdRig.App.fav(name: String, add: Boolean) = orch.favorites.set(rig!!.serverId, name, add)
    private fun InputCrdRig.App.awaitFav(ms: Long = 40_000) = waitUntil(ms, "the priority writes", stepMs = 20) { !orch.favorites.writing(rig!!.serverId) }
    private fun InputCrdRig.favorites(): List<String> = home(".claude-remote/favorites").readTextOrEmpty().lines().filter { it.isNotEmpty() }

    // ---- C-1 and C-11 ----

    private fun reads(name: String, folder: String): List<Pair<String, String>> = listOf(
        TaggedExec.MANIFEST_READ to ManifestCommands.serverSnapshot(),
        TaggedExec.CLOSE_STATE to ManifestCommands.closeState(name),
        TaggedExec.CLOSED_LIST to ManifestCommands.readClosed(50),
        TaggedExec.SESS_LIST to TmuxManager.listSessionsCommand(),
        TaggedExec.SESS_LIST to TmuxManager.freshNameListingCommand(),
        TaggedExec.PANE_PROBE to RemoteOpsService.paneCwdCmd(name),
        TaggedExec.PANE_PROBE to ClaudeConfig.paneFolderProbe(name, folder),
        TaggedExec.PANE_PROBE to AccountService.sessionAccountCmd(name),
        TaggedExec.DIR_LIST to RemoteDirScan.command("~/$folder"),
        TaggedExec.DIR_LIST to RemoteDirScan.fallbackCommand("~/$folder"),
        TaggedExec.CMDS_LIST to CommandFetcher.SCAN_SCRIPT,
        TaggedExec.HISTORY_LIST to ClaudeHistoryScanner.buildCommand(),
        TaggedExec.ACCOUNTS_LIST to AccountService.LIST_ACCOUNTS_QUICK_CMD,
        TaggedExec.CLAUDEMD_READ to RemoteOpsService.readClaudeMdCmd("~/$folder/CLAUDE.md"),
    )

    /**
     * C-1: the same stdout, the same `rc` and the same files over crd and over an exec channel, for every tag and for names and
     * folders with a space, an apostrophe, diacritics and a leading dash. C-11: nothing of it is in the log of either side.
     */
    @Test fun everyTagAnswersOverCrdExactlyAsOverExec() {
        val r = rig()
        val secret = "tajne${java.lang.Long.toHexString(System.nanoTime())}"
        // the locale of sshd's side must reach a child of crd too (LC_ALL: the daemon of the fixture has the one of this JVM)
        File(r.f.root, "wrap.sh").apply { writeText(readText().replace("export LANG=C.UTF-8", "export LANG=C.UTF-8 LC_ALL=C.UTF-8 LC_TIME=C.UTF-8 LC_NUMERIC=C")) }
        val folders = listOf(FOLDER, "-pomlcka", "prazdna-$secret")
        for (folder in folders) r.home("$folder/$secret dir/x").writeText("")
        r.home("$FOLDER/CLAUDE.md").writeText("# $secret\n\nžluťoučký kůň\n\tbez konce řádku")
        r.home("-pomlcka/CLAUDE.md").writeText("")
        r.home("$FOLDER/.omc/state/sessions/$UUID/skill-active-state.json").writeText("""{"active":true,"skill":"$secret"}""")
        r.home(".claude/commands/$secret.md").writeText("---\ndescription: \"$secret\"\n---\n")
        r.home(".claude.json").writeText("""{"oauthAccount":{"emailAddress":"$secret@example.org","organizationName":"Žlutá $secret"}}""")
        r.home(".claude-remote/accounts/druhy/.claude.json").writeText("""{"oauthAccount":{"emailAddress":"2$secret@example.org"}}""")
        r.home(".claude-remote/closed.jsonl").writeText((1..3).joinToString("") { """{"tmuxName":"$HOSTILE $it","title":"$secret"}""" + "\n" })
        r.home(".claude-remote/forgotten").writeText("claude-server-$secret\n")
        r.manifest(HOSTILE, DASHED)
        val transcripts = listOf("11111111-2222-4333-8444-555555555555", UUID)
        for ((i, id) in transcripts.withIndex()) r.home(".claude/projects/-tmp-p$i/$id.jsonl").writeText(
            """{"type":"user","cwd":"/tmp/p$i","message":{"content":"dotaz $i"}}""" + "\n" +
                """{"type":"assistant","cwd":"/tmp/p$i","message":{"content":[{"type":"text","text":"odpověď it's $i $secret"}]}}""" + "\n")
        val t = r.Tui(HOSTILE); r.Tui(DASHED)
        val app = r.App(); app.open(t); app.awaitCmd()
        bounded(400_000) {
            suspend fun same(tag: String, cmd: String): ExecResult {
                var a = app.exec(cmd); var c = app.crd(tag, cmd)
                // the one thing that may differ is what the box changed between the two reads (tmux's activity times)
                for (i in 1..3) if (a != c) { a = app.exec(cmd); c = app.crd(tag, cmd) }
                assertEquals(a, c, "$tag ${cmd.take(90)}")
                return c
            }
            for (name in listOf(HOSTILE, DASHED, "claude-server-neni")) for (folder in folders) {
                for ((tag, cmd) in reads(name, folder)) same(tag, cmd)
            }
            // not vacuous: each hostile thing was really found
            assertEquals(r.cwdOf(DASHED), same(TaggedExec.PANE_PROBE, RemoteOpsService.paneCwdCmd(DASHED)).stdout.trim())
            assertTrue(same(TaggedExec.PANE_PROBE, ClaudeConfig.paneFolderProbe(HOSTILE, FOLDER)).stdout.startsWith("claude|"))
            assertTrue("$secret dir" in same(TaggedExec.DIR_LIST, RemoteDirScan.command("~/$FOLDER")).stdout)
            assertTrue("$secret@example.org" in same(TaggedExec.ACCOUNTS_LIST, AccountService.LIST_ACCOUNTS_QUICK_CMD).stdout)
            val history = ClaudeHistoryScanner.parse(r.f.server, same(TaggedExec.HISTORY_LIST, ClaudeHistoryScanner.buildCommand()).stdout)
            assertEquals(2, history.totalCount, "both transcripts")
            for ((i, id) in transcripts.withIndex()) assertTrue(history.toString().let { id in it && "odpověď it's $i" in it }, "$history")
            for (folder in folders) same(TaggedExec.OMC_STATUS, omcStatus("~/$folder"))
            assertTrue(secret in same(TaggedExec.OMC_STATUS, omcStatus("~/$FOLDER")).stdout)
            // the process a command starts in
            same(TaggedExec.DIR_LIST, "umask; pwd; printf '%s' \"\$IFS\" | od -An -c; for v in LANG LC_TIME LC_NUMERIC LC_ALL HOME PATH; do echo \"\$v=\$(printenv \$v)\"; done").stdout.let {
                assertTrue("LC_NUMERIC=C\n" in it, it)
            }
            same(TaggedExec.DIR_LIST, "exit 7").let { assertEquals(7, it.exitStatus) }
            // the largest answer, in several pieces, its last characters too
            val big = same(TaggedExec.HISTORY_LIST, "yes 'žluť ěš' | head -c 131064; printf konec")
            assertTrue(big.stdout.endsWith("konec") && big.stdout.toByteArray().size == 131_069, "${big.stdout.length}")
        }
        writes(r, app, secret)
        // C-11
        val crd = r.home(".claude-remote/crd/crd.log").readText()
        val mine = r.logs.filter { "CRP " in it || "exec stats" in it }
        assertTrue(mine.isNotEmpty())
        for (word in listOf(secret, "žluť", "It's", "example.org", "pomlcka", "odpověď", "CLAUDE.md")) {
            assertTrue(word !in crd, "'$word' in crd.log")
            assertEquals(emptyList(), mine.filter { word in it }, "in the client's CRP log")
        }
        assertEquals(TaggedExec.CMD, r.cmdTagsSeen(), "every tag went over the real daemon")
    }

    /** The command of the status poller of [cwd], read from its source as `DenyScanTest` does: the poller builds it inside its loop. */
    private fun omcStatus(cwd: String): String {
        val rel = "shared/src/commonMain/kotlin/com/clauderemote/session/status/SessionStatusPoller.kt"
        val src = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }.map { File(it, rel) }.first { it.isFile }.readText()
        return src.substringAfter("fun buildCmd(").substringBefore("\n        }\n").let { body ->
            Regex("append\\((?:\"((?:[^\"\\\\]|\\\\.)*)\"|(safeCwd|safeUuid))\\)").findAll(body).joinToString("") { m ->
                when (m.groupValues[2]) {
                    "safeCwd" -> cwd.replace("'", "'\\''")
                    "safeUuid" -> UUID
                    else -> m.groupValues[1].replace(Regex("\\\\(.)"), "$1")
                }
            }
        }
    }

    /** The four writes from the same state over each way: the answer, the bytes and the modes they leave. */
    private fun writes(r: InputCrdRig, app: InputCrdRig.App, secret: String) = bounded(200_000) {
        val fav = r.home(".claude-remote/favorites"); val lock = r.home(".claude-remote/favorites.lock")
        suspend fun both(tag: String, cmd: String, stdin: ByteArray?, reset: () -> Unit, left: () -> Any) {
            reset(); val a = app.exec(cmd, stdin); val afterA = left()
            reset(); val c = app.crd(tag, cmd, stdin); val afterC = left()
            assertEquals(a, c, "$tag ${cmd.take(80)}"); assertEquals(afterA, afterC, "what $tag left")
        }
        for (name in listOf(HOSTILE, DASHED, "claude-server-$secret")) {
            val left = { listOf(fav.readTextOrEmpty(), modes(fav), modes(lock)) }
            both(TaggedExec.FAV_WRITE, ManifestCommands.favoriteWrite(name, true), null, { fav.delete(); lock.delete() }, left)
            assertEquals(listOf(name), r.favorites())
            both(TaggedExec.FAV_MOVE, ManifestCommands.favoriteMove(name, "claude-server-b"), null, { fav.writeText("a\n$name\n") }, left)
            assertEquals(listOf("a", "claude-server-b"), r.favorites())
            both(TaggedExec.FAV_WRITE, ManifestCommands.favoriteWrite(name, false), null, { fav.writeText("$name\na\n") }, left)
            assertEquals(listOf("a"), r.favorites())
        }
        val md = r.home("$FOLDER/CLAUDE.md"); val dir = md.parentFile
        val text = ("$secret ž\n".repeat(4_000)).toByteArray().copyOf(32 * 1024)
        val old = "old".toByteArray()
        fun sha(b: ByteArray) = RemoteOpsService.sha256(b)
        val left = { listOf(md.readTextOrEmpty(), if (md.exists()) modes(md) else "-", dir.list()!!.sorted()) }
        both(TaggedExec.CLAUDEMD_SAVE, RemoteOpsService.saveFileCmd("~/$FOLDER/CLAUDE.md", null, sha(text)), text, { md.delete() }, left)
        assertEquals(sha(text), sha(md.readBytes()), "32 KiB exactly")
        both(TaggedExec.CLAUDEMD_SAVE, RemoteOpsService.saveFileCmd("~/$FOLDER/CLAUDE.md", sha(old), sha(text)), text, { md.writeBytes(old) }, left)
        both(TaggedExec.CLAUDEMD_SAVE, RemoteOpsService.saveFileCmd("~/$FOLDER/CLAUDE.md", sha(old), sha(text)), text, { md.writeText("Claude") }, left)
        assertEquals("Claude", md.readText(), "what was written meanwhile stays")
        val log = r.home(".claude-remote/logs/desktop-abc.log")
        both(TaggedExec.LOGSHIP, LogShipper.remoteAppendCommand("desktop-abc"), "řádek $secret\n".toByteArray(), { log.delete() }, { listOf(log.readText(), modes(log)) })
    }

    // ---- C-4, C-5: a lost answer, then the opposite ----

    /**
     * The user saves B and its answer never comes, though the command still stands before its rename and does not listen to TERM;
     * then the user saves A again. What stays is A, also once the first command would go on.
     */
    @Test fun aSaveWithoutAnAnswerNeverOverwritesTheNextOne() {
        val r = rig(); r.filter(); r.stallMv()
        val t = r.Tui("claude-server-md"); val app = r.App(); val id = app.open(t); app.awaitCmd()
        val md = r.home("CLAUDE.md").apply { writeText("A") }
        bounded(150_000) {
            val read = assertNotNull(app.orch.readClaudeMd(id))
            assertEquals("A", read.text)
            r.flag("hold", true)
            val saving = async(Dispatchers.IO) { app.orch.saveClaudeMd(read, "B") }
            waitUntil(20_000, "the save before its rename", stepMs = 20) { r.flagged("stalled") }
            val sent = System.nanoTime()
            assertEquals("A", md.readText())
            r.flag("stall", false)
            val b = assertIs<ClaudeMdSave.Saved>(saving.await(), "the same save again, over Stage A")
            r.cut()
            assertEquals("B", md.readText())
            assertIs<ClaudeMdSave.Saved>(app.orch.saveClaudeMd(b.file, "A"))
            val waited = (System.nanoTime() - sent) / 1_000_000
            r.flag("go", true)
            delay(1_500)
            assertEquals("A", md.readText(), "the lost save came through behind the next one")
            assertTrue(waited in 16_500..20_500, "the next save went $waited ms after a save that could run for 15 s and end 2 s later")
            assertTrue(md.parentFile.list()!!.count { it.startsWith("CLAUDE.md.") } <= 1, "at most one temporary file")
        }
    }

    /** A priority mark whose answer never comes, and the opposite tap right after it, twice more on the way: removed, by ONE more write. */
    @Test fun aLostPriorityWriteAndTheOppositeEndWithTheLastWish() {
        val r = rig(); r.filter(); r.stallMv()
        val name = "claude-server-It's ž"
        val t = r.Tui("claude-server-fav"); val app = r.App(); app.open(t); app.awaitCmd()
        r.home(".claude-remote/favorites").writeText("claude-server-other\n")
        r.flag("hold", true)
        app.fav(name, true)
        waitUntil(20_000, "the write before its rename", stepMs = 20) { r.flagged("stalled") }
        val sent = System.nanoTime()
        r.flag("stall", false)
        waitUntil(20_000, "no answer", stepMs = 20) { !app.orch.favorites.isPriority(r.serverId, name) }
        r.cut()
        val before = r.stageA("favorites.lock")
        app.fav(name, false); Thread.sleep(200); app.fav(name, true); Thread.sleep(200); app.fav(name, false)
        app.awaitFav()
        val waited = (System.nanoTime() - sent) / 1_000_000
        r.flag("go", true); Thread.sleep(1_000)
        assertEquals(listOf("claude-server-other"), r.favorites())
        assertTrue(!app.orch.favorites.isPriority(r.serverId, name))
        assertTrue(waited >= 6_500, "the opposite went $waited ms after a write that could run for 5 s and end 2 s later")
        // the lost one has its line too: the daemon ended it
        assertEquals(2, r.rpcs(TaggedExec.FAV_WRITE).size + r.stageA("favorites.lock") - before, "one write for three taps")
    }

    // ---- C-6: an answer that something is not there ----

    /**
     * The commands of crd see another tmux server (with nothing of the user's on it): every probe is asked again on Stage A, so
     * the tabs stay, nothing is closed and nothing is created.
     */
    @Test fun aDaemonInAnotherTmuxForgetsAndCreatesNothing() {
        val r = rig(); r.filter()
        val other = File(r.f.root, "sock2").apply { mkdirs() }
        r.inCrd("tmux", "export TMUX_TMPDIR='$other'; unset TMUX")
        val a = r.Tui("claude-server-a"); val b = r.Tui(HOSTILE)
        r.manifest(a.name, b.name)
        val app = r.App(); val ia = app.open(a); val ib = app.open(b); app.awaitCmd()
        val sessions = r.f.tmux("list-sessions", "-F", "#{session_name} #{session_created}").out
        bounded(200_000) {
            assertTrue(a.name !in app.crd(TaggedExec.SESS_LIST, TmuxManager.listSessionsCommand()).stdout, "crd sees another tmux")
            for (t in listOf(a, b)) assertEquals(true, app.orch.tmuxPaneMatchesCwd(r.f.server, t.name, r.cwdOf(t.name)), t.name)
            assertTrue(r.rpcs(TaggedExec.PANE_PROBE).isNotEmpty())
            val list = app.orch.connectionRegistry.execRead(r.serverId, TmuxManager.listSessionsCommand(), totalMs = 10_000, tag = TaggedExec.SESS_LIST,
                crpNegative = ProbeAnswers(negative = { a.name !in it }, positive = { a.name in it }))
            assertTrue(list != null && a.name in list && b.name in list, "$list")
            for (id in listOf(ia, ib)) {
                app.tabs.updateTabStatus(id, SessionStatus.DISCONNECTED)
                app.orch.reconnectSession(id)
                waitUntil(60_000, "$id back") { app.tabs.getTab(id)?.status == SessionStatus.ACTIVE }
            }
        }
        Thread.sleep(17_000) // one round of the reconcile loop
        assertEquals(setOf(ia, ib), app.tabs.tabs.value.map { it.id }.toSet())
        assertEquals(sessions, r.f.tmux("list-sessions", "-F", "#{session_name} #{session_created}").out)
        assertEquals("", r.home(".claude-remote/forgotten").readTextOrEmpty())
        assertTrue(File(r.f.home, ".claude-remote/forgotten.d").list().isNullOrEmpty())
        assertEquals("", r.home(".claude-remote/closed.jsonl").readTextOrEmpty())
        assertTrue(r.logs.any { "parity" in it }, "what crd said was contradicted")
    }

    /** Only crd says that a session was closed: the tab is not forgotten, neither by the reconnect nor by the launcher's prune. */
    @Test fun aTombstoneOnlyCrdSeesForgetsNothing() {
        val r = rig(); r.filter()
        val a = r.Tui("claude-server-a"); r.manifest(a.name)
        r.inCrd("grep", "case \"\${!#}\" in */forgotten) exit 0;; esac")
        r.inCrd("cat", "case \"\${!#}\" in */forgotten) echo '${a.name}'; exit 0;; esac")
        val app = r.App(); val id = app.open(a); app.awaitCmd()
        bounded(200_000) {
            assertTrue("TOMBSTONED:1" in app.crd(TaggedExec.CLOSE_STATE, ManifestCommands.closeState(a.name)).stdout, "crd lies")
            val asked = r.rpcs(TaggedExec.CLOSE_STATE).size
            assertEquals(RemoteCloseState(tracked = true, tombstoned = false), app.orch.persistence.fetchCloseState(app.orch.getConnection(id)!!, a.name))
            assertTrue(r.rpcs(TaggedExec.CLOSE_STATE).size > asked, "crd was asked first")
            // the manifest without the session: "not tracked" is confirmed as well, here Stage A says the same
            assertEquals(RemoteCloseState(tracked = false, tombstoned = false), app.orch.persistence.fetchCloseState(app.orch.getConnection(id)!!, "claude-server-x"))
            assertNotNull(app.orch.manifestEntryFor(r.f.server, a.name))
            // the launcher's prune of a tab its scans missed
            val tab = app.tabs.getTab(id)!!
            app.tabs.updateTabStatus(id, SessionStatus.DISCONNECTED)
            val forgot = CopyOnWriteArrayList<String>()
            app.orch.forgetForPrune = { forgot += it }
            val overA = r.stageA("forgotten.d")
            assertEquals(0, app.orch.pruneStaleTabs(r.f.server, listOf(tab)))
            assertEquals(emptyList(), forgot)
            assertTrue(r.stageA("forgotten.d") > overA, "the prune asked Stage A")
            app.orch.reconnectSession(id)
        }
        waitUntil(60_000, "the tab is back") { app.tabs.getTab(id)?.status == SessionStatus.ACTIVE }
        Thread.sleep(17_000) // one round of the reconcile loop
        assertNotNull(app.tabs.getTab(id))
        assertEquals("", r.home(".claude-remote/forgotten").readTextOrEmpty())
    }

    /** What the prune forgets by is read on Stage A only, also while crd answers the same read of other callers. */
    @Test fun thePruneNeverAsksCrd() {
        val r = rig()
        val a = r.Tui("claude-server-a"); r.manifest(a.name)
        val app = r.App(); val id = app.open(a); app.awaitCmd()
        bounded { app.crd(TaggedExec.MANIFEST_READ, ManifestCommands.serverSnapshot()) }
        val tab = app.tabs.getTab(id)!!
        val overCrd = r.rpcs(TaggedExec.MANIFEST_READ).size; val overA = r.stageA("forgotten.d")
        // a poll leaves its turn out while the channel before it settles, so a call may ask nobody
        for (i in 1..40) {
            assertEquals(0, bounded { app.orch.pruneStaleTabs(r.f.server, listOf(tab)) })
            if (r.stageA("forgotten.d") - overA >= 5) break
            Thread.sleep(300)
        }
        assertTrue(r.stageA("forgotten.d") - overA >= 5, "the prune reads over Stage A")
        assertTrue(r.rpcs(TaggedExec.MANIFEST_READ).size - overCrd <= 2, "at most the reconcile loop's own reads over crd")
        assertNotNull(app.tabs.getTab(id))
    }

    // ---- C-8: the log ----

    private fun shipped(r: InputCrdRig) = r.home(".claude-remote/logs/desktop-cmdlog.log").readTextOrEmpty()

    /** Starts the shipper of [app]; every line of the test goes straight into its buffer. */
    private fun ship(app: InputCrdRig.App): (String) -> Unit {
        val before = FileLogger.remoteSink
        closing = { FileLogger.remoteSink = before }
        app.orch.startLogShipping("desktop-cmdlog")
        val sink = FileLogger.remoteSink!!
        return { sink("$it\n") }
    }

    /** 900 lines, the connection cut behind a piece that arrived: none lost, in order, at most one piece twice. */
    @Test fun theLogGoesInPiecesAndACutLosesNoLine() {
        val r = rig(); r.filter()
        val app = r.App(); app.open(r.Tui("claude-server-log")); app.awaitCmd()
        val line = ship(app)
        // the daemon runs the second piece (the cap's `wc` needs the file of the first), its answer never leaves
        r.inCrd("wc", "[ -e \"\$C/arm\" ] && { sleep 0.3; : > \"\$C/hold\"; : > \"\$C/held\"; }")
        r.flag("arm", true)
        val lines = (1..900).map { "radek $it $TAIL" }
        lines.forEach(line)
        waitUntil(60_000, "a piece without an answer", stepMs = 50) { r.flagged("held") }
        r.flag("arm", false)
        Thread.sleep(1_000) // the second piece is in the file too
        r.cut()
        waitUntil(120_000, "every line") { "radek 900 $TAIL\n" in shipped(r) }
        val got = shipped(r).lines().filter { it.startsWith("radek ") }
        assertEquals(lines, got.distinct(), "every line, whole and in order")
        val twice = got.size - lines.size
        assertTrue(twice * (lines[0].toByteArray().size + 1) in 1..16 * 1024, "$twice lines came twice: more than one piece")
        assertTrue(r.rpcs(TaggedExec.LOGSHIP).isNotEmpty())
        // and the next flush goes over crd again, in several pieces
        val before = r.rpcs(TaggedExec.LOGSHIP).size; val overA = r.stageA("logs/desktop-cmdlog.log") + r.stageA("desktop-cmdlog")
        val more = (901..1500).map { "radek $it $TAIL" }
        app.awaitUp(); more.forEach(line)
        waitUntil(60_000, "the rest") { "radek 1500 $TAIL\n" in shipped(r) }
        assertTrue(r.rpcs(TaggedExec.LOGSHIP).size - before >= 3, "pieces")
        assertEquals(overA, r.stageA("logs/desktop-cmdlog.log") + r.stageA("desktop-cmdlog"), "none over Stage A")
        assertEquals(more, shipped(r).lines().filter { it.startsWith("radek ") }.takeLast(more.size))
    }

    /** Without crd for the small commands a flush is one call with everything in it, as before batch 3. */
    @Test fun withoutCrdCmdAFlushIsOneCall() {
        val r = rig("crd-ev", "crd-tx", "crd-in")
        val app = r.App(); app.open(r.Tui("claude-server-log")); app.awaitUp()
        val line = ship(app)
        val lines = (1..900).map { "radek $it $TAIL" }
        lines.forEach(line)
        waitUntil(60_000, "every line") { "radek 900 $TAIL\n" in shipped(r) }
        assertEquals(1, shipped(r).lines().count { it.startsWith("--- flush ") })
        assertEquals(1, r.stageA("F=\"\$D/desktop-cmdlog.log\""), "one call")
        assertEquals(lines, shipped(r).lines().filter { it.startsWith("radek ") })
        assertEquals(emptyList(), r.rpcs(TaggedExec.LOGSHIP))
    }

    // ---- C-10: who may send what ----

    /** What the user does with the small commands; every answer is right whichever way it came. */
    private fun useEverything(r: InputCrdRig, app: InputCrdRig.App, t: InputCrdRig.Tui, id: String) = bounded(200_000) {
        val md = r.home("CLAUDE.md").apply { writeText("A") }
        val read = assertNotNull(app.orch.readClaudeMd(id)); assertEquals("A", read.text)
        assertIs<ClaudeMdSave.Saved>(app.orch.saveClaudeMd(read, "B ž")); assertEquals("B ž", md.readText())
        assertEquals(ClaudeMdSave.Changed, app.orch.saveClaudeMd(read, "C"), "the file is not the one that was read")
        app.fav(t.name, true); app.awaitFav(); assertEquals(listOf(t.name), r.favorites())
        app.fav(t.name, false); app.awaitFav(); assertEquals(emptyList(), r.favorites())
        assertEquals(t.name, app.orch.manifestEntryFor(r.f.server, t.name)?.tmuxSessionName)
        assertEquals(true, app.orch.tmuxPaneMatchesCwd(r.f.server, t.name, r.cwdOf(t.name)))
        assertEquals(RemoteCloseState(tracked = true, tombstoned = false), app.orch.persistence.fetchCloseState(app.orch.getConnection(id)!!, t.name))
        assertEquals(1, assertIs<ClosedRead.Ok>(app.orch.readClosedRecords(r.f.server)).records.size)
        CommandFetcher.clearCache()
        assertTrue(app.orch.fetchCommands(id).any { "mujprikaz" in it.toString() })
        CommandFetcher.clearCache()
        assertEquals(2 to true, ClaudeHistoryScanner.scan(r.f.server).let { it.sessions.size to it.complete })
    }

    private fun world(r: InputCrdRig): InputCrdRig.Tui {
        val t = r.Tui(HOSTILE); r.manifest(t.name, folder = r.f.home.absolutePath)
        for (i in 1..12) r.home(".claude/commands/mujprikaz$i.md").writeText("x\n") // fewer than eleven count as no answer
        r.home(".claude-remote/closed.jsonl").writeText(
            """{"v":1,"at":"2026-12-24T10:00:00Z","tmuxName":"claude-server-old","folder":"~/x","sessionId":"$UUID"}""" + "\n")
        for (i in 1..2) r.home(".claude/projects/-tmp-p/$i${UUID.drop(1)}.jsonl").writeText("""{"type":"user","cwd":"/tmp/p","message":{"content":"dotaz"}}""" + "\n")
        return t
    }

    @Test fun withTheFlagEverySmallCommandGoesOverCrd() {
        val r = rig(); val t = world(r)
        val app = r.App(); val id = app.open(t); app.awaitCmd()
        val md = r.stageA("__CR_MD__"); val fav = r.stageA("favorites.lock")
        useEverything(r, app, t, id)
        val expected = setOf(TaggedExec.CLAUDEMD_READ, TaggedExec.CLAUDEMD_SAVE, TaggedExec.FAV_WRITE, TaggedExec.MANIFEST_READ,
            TaggedExec.PANE_PROBE, TaggedExec.CLOSE_STATE, TaggedExec.CLOSED_LIST, TaggedExec.CMDS_LIST, TaggedExec.HISTORY_LIST)
        assertEquals(emptySet(), expected - r.cmdTagsSeen())
        assertEquals(md, r.stageA("__CR_MD__"), "no read of CLAUDE.md over an exec channel"); assertEquals(fav, r.stageA("favorites.lock"))
        assertTrue(r.rpcs().none { "E_DENIED" in it || "rule=template" in it || "rule=tag:" in it }, "${r.rpcs()}")
        assertEquals(emptyList(), TaggedExec.CMD.filter { CrpProcessState.isParityOff(r.serverId, it) }, "no answer of crd was contradicted")
    }

    /** Nothing of batch 3 on the wire and nothing refused, while the older tags still ride crd. */
    private fun todaysWay(r: InputCrdRig, before: () -> Unit = {}) {
        before()
        val t = world(r); val app = r.App(); val id = app.open(t); app.awaitUp()
        val line = ship(app)
        useEverything(r, app, t, id)
        line("radek 1 konec")
        waitUntil(60_000, "the log") { "radek 1 konec" in shipped(r) }
        assertEquals(emptySet(), r.cmdTagsSeen())
        waitUntil(30_000, "crd carries the older tags") { r.rpcs(TaggedExec.RECONCILE).isNotEmpty() }
        assertTrue(r.rpcs().all { it.trimEnd().endsWith("rule=-") }, "something was refused: ${r.rpcs()}")
        println("feats: ${app.feats()}")
    }

    @Test fun withoutTheFlagNothingNewIsSent() = todaysWay(rig("crd-ev", "crd-tx", "crd-in"))

    @Test fun aDaemonThatOffersNoCommandsIsSentNone() { val r = rig(); todaysWay(r) { r.filter(); r.flag("hide", true) } }

    /** With `CRD_OLD_BIN` = a crd without `rpc.cmd` that runs `logship` without a template (0.4.0). */
    @Test fun aRealOlderDaemonIsSentNoneEither() {
        val old = System.getenv("CRD_OLD_BIN")?.let(::File) ?: return println("CRD_OLD_BIN not set: no real old crd in this run")
        val r = rig(binary = old); todaysWay(r)
        println("real old crd: ${r.f.run(old.absolutePath, "version").out.trim()}")
    }

    // ---- C-9: the keys ----

    /** What [ThrottleRelay] does not have: every byte comes [oneWayMs] later, at the speed it came. */
    private class DelayRelay(private val target: Int, private val oneWayMs: Long) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val port: Int get() = server.localPort
        private val open = CopyOnWriteArrayList<Socket>()

        init {
            thread {
                while (true) {
                    val a = server.accept(); val b = Socket(InetAddress.getLoopbackAddress(), target)
                    a.tcpNoDelay = true; b.tcpNoDelay = true
                    open += a; open += b
                    pump(a, b); pump(b, a)
                }
            }
        }

        private fun thread(block: () -> Unit) = Thread({ try { block() } catch (_: IOException) {} }, "delay-relay").apply { isDaemon = true; start() }

        private fun pump(from: Socket, to: Socket) {
            val way = LinkedBlockingQueue<Pair<Long, ByteArray>>()
            thread {
                val buf = ByteArray(16 * 1024)
                try {
                    while (true) { val n = from.getInputStream().read(buf); if (n < 0) break; way += System.nanoTime() + oneWayMs * 1_000_000 to buf.copyOf(n) }
                } finally { way += 0L to ByteArray(0) }
            }
            thread {
                try {
                    while (true) {
                        val (at, bytes) = way.take()
                        if (bytes.isEmpty()) break
                        val ms = (at - System.nanoTime()) / 1_000_000
                        if (ms > 0) Thread.sleep(ms)
                        to.getOutputStream().write(bytes)
                    }
                } finally { runCatching { from.close() }; runCatching { to.close() } }
            }
        }

        override fun close() { server.close(); open.forEach { runCatching { it.close() } } }
    }

    /**
     * A phone's line (1 Mbit/s, 60 ms there and back): the terminal of a tab, the log and a save of 32 KiB on one crd connection.
     * The echo of a key stays within 450 ms (p95); behind an answer of 128 KiB the worst delay is only written down.
     */
    @Test fun aKeyIsNotHeldUpByTheLogOrASave() {
        val r = rig(*ON, CommFlags.CRD_TERM)
        val throttle = ThrottleRelay(r.f.port); val relay = DelayRelay(throttle.port, 30)
        val far: SshServer = r.f.server.copy(port = relay.port)
        val tabs = TabManager(); val store = ConcurrentHashMap<String, String>()
        val orch = SessionOrchestrator(ServerStorage(InMemoryKeyValueStore()).also { it.addServer(far) }, tabs)
        closing = {
            orch.shutdownForTest(); orch.connectionRegistry.teardownAllTransports()
            runCatching { orch.execManager.close(far.id) }
            relay.close(); throttle.close()
        }
        orch.attachCrp(CrpKeyValueStore(read = { store[it] }, writeSync = { k, v -> store[k] = v }), "android-c9000001", { System.nanoTime() / 1_000_000 }, "1.0.600")
        val shown = ConcurrentHashMap<String, String>()
        orch.onTerminalOutput = { id, data -> shown.merge(id, data, String::plus) }
        orch.onTerminalPiece = { id, data, processed -> shown.merge(id, data, String::plus); processed(true) }
        orch.onTabSwitched = { id, tail -> shown[id] = tail; orch.kickRedraw(id, 100, 30) }
        orch.setTerminalShown(true)
        for (name in listOf("claude-server-first", "claude-server-keys")) {
            r.f.tmux("new-session", "-d", "-x", "100", "-y", "30", "-s", name, "exec cat")
            tabs.addTab(ClaudeSession(id = name, server = far, folder = "~", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
                tmuxSessionName = name, connectionType = ConnectionType.SSH))
            runBlocking { withTimeout(90_000) { orch.reconnectSession(name) } }
            waitUntil(60_000, "crd carries terminals") { orch.connectionRegistry.crdTerminals?.ready(far.id) == true }
        }
        val id = "claude-server-keys"
        tabs.switchTab("claude-server-first"); orch.switchTab(id)
        waitUntil(60_000, "the terminal over crd") { orch.terminalOverCrd(id) && orch.getConnection(id) == null && !orch.terminalIsStale(id) }

        val keys = "%&+~|" // in no escape sequence and not on the status line of tmux
        fun echo(i: Int): Long {
            val c = keys[i % keys.length].toString()
            if (i % 60 == 59) { orch.sendInput(id, "\r"); Thread.sleep(300) }
            shown[id] = ""
            val t0 = System.nanoTime()
            orch.sendInput(id, c)
            while (c !in shown[id].orEmpty()) {
                if (System.nanoTime() - t0 > 20_000_000_000) fail("no echo of key $i, shown: ${shown[id]?.takeLast(300)}, in the pane: ${r.f.tmux("capture-pane", "-p", "-t", "=$id:").out.trim()}")
                Thread.sleep(2)
            }
            return (System.nanoTime() - t0) / 1_000_000
        }
        fun p95(ms: List<Long>) = ms.sorted()[(ms.size * 95 + 99) / 100 - 1]
        val layer = orch.connectionRegistry.crp!!
        suspend fun ok(tag: String, cmd: String, stdin: ByteArray? = null): Boolean = try {
            (layer.route(far.id, tag, cmd, stdin, 15_000, periodic = false) as? CrpRouted.Done)?.result?.exitStatus == 0
        } catch (_: ExecUnavailable) { false }
        bounded(60_000) { while (!ok(TaggedExec.PANE_PROBE, "echo up")) delay(200) }

        waitUntil(30_000, "the image of the terminal") { "[claude-se" in shown[id].orEmpty() }
        Thread.sleep(2_000)
        val quiet = (0 until 60).map { Thread.sleep(80); echo(it) }
        // new for every call: ssh packs, and a text the line has just carried would weigh nothing
        val rnd = java.util.Random(3)
        fun noise(n: Int) = ByteArray(n) { (33 + rnd.nextInt(90)).toByte() }
        suspend fun save(): Boolean {
            r.home("CLAUDE.md").delete()
            val text = noise(32 * 1024)
            return ok(TaggedExec.CLAUDEMD_SAVE, RemoteOpsService.saveFileCmd("~/CLAUDE.md", null, RemoteOpsService.sha256(text)), text)
        }
        var saves = 0; var pieces = 0
        val busy = runBlocking {
            coroutineScope {
                val load = launch(Dispatchers.IO) {
                    launch { while (isActive) if (ok(TaggedExec.LOGSHIP, LogShipper.remoteAppendCommand("android-c9000001"), noise(16 * 1024))) pieces++ }
                    launch { while (isActive) if (save()) saves++ }
                }
                val ms = async(Dispatchers.IO) { (0 until 150).map { Thread.sleep(80); echo(it) } }.await()
                load.cancel(); ms
            }
        }
        val answer = runBlocking {
            coroutineScope {
                val read = async(Dispatchers.IO) { ok(TaggedExec.HISTORY_LIST, "head -c 98000 /dev/urandom | base64 -w0") }
                val ms = async(Dispatchers.IO) { (0 until 25).map { Thread.sleep(40); echo(it) } }.await()
                assertTrue(read.await(), "the answer of 128 KiB"); ms
            }
        }
        println("C-9 echo ms: quiet p95 ${p95(quiet)}, log and saves p95 ${p95(busy)} max ${busy.max()} ($pieces pieces, $saves saves), behind an answer of 128 KiB max ${answer.max()}")
        assertTrue(saves >= 2 && pieces >= 8, "the line was busy: $pieces pieces, $saves saves")
        assertTrue(p95(busy) <= 450, "p95 ${p95(busy)} ms: ${busy.sorted().takeLast(12)}")
    }
}
