package com.clauderemote.session.service

import com.clauderemote.model.ClaudeSession
import com.clauderemote.session.ClaudeMdFile
import com.clauderemote.session.ClaudeMdSave
import com.clauderemote.session.service.CmdTagRig.Reply
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.crp.layer.TaggedExec
import com.clauderemote.session.service.crp.layer.WriteFence
import com.clauderemote.session.status.RemoteSessionStatus
import com.clauderemote.session.status.SessionStatusPoller
import com.clauderemote.storage.SessionStorage
import com.clauderemote.storage.UncertainRename
import com.clauderemote.testsupport.safeDeleteTree
import com.clauderemote.util.Stopwatch
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Batch B7/3, lane C1: the small commands of the services that carry a tag of `rpc.cmd`. Each site with crd, without it (the
 * same command, the same way as before) and with a lost answer; what would read as "it is not there" counts only once Stage A
 * said so too.
 */
class CmdTagSitesTest {
    private val rig = CmdTagRig()
    private val name = "claude-server-it's háček"
    private val uuid = "0f8e2c1a-1111-4222-8333-944455556666"
    private val dirs = ArrayList<File>()

    @AfterTest fun tearDown() {
        rig.close()
        dirs.forEach { safeDeleteTree(it) }
    }

    private val ops = RemoteOpsService(rig.scope, rig.registry, rig.tabs, crdTerm = { false })
    private val accounts = AccountService(rig.registry, rig.storage)
    private val forgotten = CopyOnWriteArrayList<String>()
    private val transcript = TranscriptService(
        scope = rig.scope, registry = rig.registry, tabManager = rig.tabs, isBackground = { false },
        onContextUpdate = { _, _ -> }, sessionStorage = rig.sessions, readRealSessionId = { _, _ -> null },
    )
    private val persistence = SessionPersistenceService(
        scope = rig.scope, registry = rig.registry, tabManager = rig.tabs, serverStorage = rig.storage,
        sessionStorage = rig.sessions, transcript = transcript, terminalIO = TerminalIOService(rig.registry),
        isBackground = { false }, readRealSessionId = { _, _ -> null }, probeTmuxAlive = { _, _ -> false },
        onActivityUpdate = { _, _ -> }, disconnectSession = { forgotten += it }, onForgotten = { _, _ -> },
    )

    private fun manifest(vararg names: String) = kotlinx.serialization.json.Json.encodeToString(
        kotlinx.serialization.builtins.ListSerializer(com.clauderemote.storage.PersistedSession.serializer()),
        names.map { SessionStorage.fromClaudeSession(tabRow(it)) },
    )

    private fun tabRow(n: String) = ClaudeSession(
        id = "row", server = rig.server, folder = "/work", mode = com.clauderemote.model.ClaudeMode.NORMAL,
        model = com.clauderemote.model.ClaudeModel.DEFAULT, tmuxSessionName = n, connectionType = com.clauderemote.model.ConnectionType.SSH,
    )

    /** One read: [yes] an answer that says it is there and what the caller gets for it, [no] the answers that say it is not. */
    private inner class Read(
        val what: String, val tag: String, val cmd: String, val yes: String, val got: Any?,
        /** Each negative answer with what the caller gets once Stage A said it too. */
        val no: Map<String, Any?>,
        /** What the caller gets when nobody answered. */
        val unknown: Any?,
        val call: suspend () -> Any?,
    )

    private fun reads(): List<Read> {
        rig.tab("t1", name)
        val shell = rig.shell("t1")
        val sha = RemoteOpsService.sha256("text\n".toByteArray())
        val missing = ClaudeMdFile("s1", "one", "/work", global = false, text = "", sha = null)
        val listed = manifest(name)
        return listOf(
            Read("the pane's folder", TaggedExec.PANE_PROBE, RemoteOpsService.paneCwdCmd(name), "/work\n", true,
                mapOf("__NO_SESSION__\n" to null, "" to null), null) { ops.tmuxPaneMatchesCwd(rig.server, name, "/work/") },
            Read("the session's account", TaggedExec.PANE_PROBE, AccountService.sessionAccountCmd(name), "__DEFAULT__\n", SessionAccountReading.Running(null),
                mapOf("__NOCLAUDE__\n" to SessionAccountReading.Unknown, "" to SessionAccountReading.Unknown), SessionAccountReading.Unknown) {
                accounts.readSessionAccountSlug("s1", name)
            },
            Read("the quick accounts", TaggedExec.ACCOUNTS_LIST, AccountService.LIST_ACCOUNTS_QUICK_CMD, "===default\n{\"email\":\"a@b.xx\",\"orgName\":\"\"}\n", listOf("a@b.xx"),
                emptyMap(), emptyList<String>()) { accounts.listAccountsQuick("s1").map { it.email } },
            Read("CLAUDE.md", TaggedExec.CLAUDEMD_READ, RemoteOpsService.readClaudeMdCmd("/work/CLAUDE.md"), "__CR_MD__ project $sha\ntext\n", missing.copy(text = "text\n", sha = sha),
                mapOf("__CR_MD__ none\n" to missing), null) { ops.readClaudeMd("t1") },
            Read("the close state", TaggedExec.CLOSE_STATE, ManifestCommands.closeState(name), "TOMBSTONED:0\n---\n$listed", RemoteCloseState(tracked = true, tombstoned = false),
                mapOf(
                    "TOMBSTONED:1\n---\n$listed" to RemoteCloseState(tracked = true, tombstoned = true),
                    "TOMBSTONED:0\n---\n" to RemoteCloseState(tracked = false, tombstoned = false),
                ), null) { persistence.fetchCloseState(shell, name) },
        )
    }

    private suspend fun each(check: suspend (Read) -> Unit) = reads().forEach { r ->
        CrpProcessState.resetForTest()
        rig.up()
        rig.daemonCalls.clear(); rig.stageCalls.clear()
        check(r)
    }

    @Test fun withCrdTheDaemonAnswersAndNoChannelIsOpened() = runBlocking {
        rig.up()
        each { r ->
            rig.daemon = { Reply.Out(r.yes) }
            assertEquals(r.got, r.call(), r.what)
            assertEquals(listOf(r.tag to r.cmd), rig.daemonCalls.map { it.tag to it.cmd }, r.what)
            assertTrue(rig.stageCalls.isEmpty(), r.what)
        }
    }

    @Test fun withoutTheFlagTheSameCommandGoesTheOldWay() = runBlocking {
        rig.up(cmd = false)
        reads().forEach { r ->
            rig.stageCalls.clear()
            rig.stageA = { _, _ -> ExecResult(r.yes, 0) }
            assertEquals(r.got, r.call(), r.what)
            for ((answer, meaning) in r.no) {
                rig.stageA = { _, _ -> ExecResult(answer, 0) }
                assertEquals(meaning, r.call(), "${r.what}: $answer")
            }
            assertEquals(List(1 + r.no.size) { r.cmd }, rig.stageCalls.map { it.cmd }, "${r.what}: once each, nothing is confirmed")
        }
        assertTrue(rig.daemonCalls.isEmpty())
    }

    @Test fun aLostAnswerIsAskedOnceOnStageA() = runBlocking {
        rig.up()
        each { r ->
            for (reply in listOf(Reply.Lost, Reply.Out(r.yes.take(3), rc = -1), Reply.Refused("E_OUTPUT"), Reply.Refused("E_BUSY"))) {
                rig.up()
                rig.daemonCalls.clear(); rig.stageCalls.clear()
                rig.daemon = { reply }
                rig.stageA = { _, _ -> ExecResult(r.yes, 0) }
                assertEquals(r.got, r.call(), "${r.what}: $reply")
                assertEquals(1, rig.daemonCalls.size, "${r.what}: $reply")
                assertEquals(listOf(r.cmd), rig.stageCalls.map { it.cmd }, "${r.what}: $reply")
            }
        }
    }

    @Test fun aNegativeAnswerCountsOnlyWhenStageASaysItToo() = runBlocking {
        rig.up()
        each { r ->
            for ((answer, meaning) in r.no) {
                CrpProcessState.resetForTest()
                rig.daemon = { Reply.Out(answer) }
                rig.stageCalls.clear()
                rig.stageA = { _, _ -> ExecResult(answer, 0) }
                assertEquals(meaning, r.call(), "${r.what}: both say $answer")
                assertEquals(listOf(r.cmd), rig.stageCalls.map { it.cmd }, "${r.what}: $answer")
                assertFalse(CrpProcessState.isParityOff("s1", r.tag), r.what)

                rig.stageA = { _, _ -> null }
                assertEquals(r.unknown, r.call(), "${r.what}: $answer that nobody confirmed is no answer")
                assertFalse(CrpProcessState.isParityOff("s1", r.tag), r.what)

                rig.stageA = { _, _ -> ExecResult(r.yes, 0) }
                assertEquals(r.got, r.call(), "${r.what}: Stage A contradicts $answer")
                assertFalse(CrpProcessState.isParityOff("s1", r.tag), "${r.what}: once may be a change in between")
                assertEquals(r.got, r.call(), "${r.what}: Stage A contradicts $answer again")
                assertTrue(CrpProcessState.isParityOff("s1", r.tag), "${r.what}: the daemon runs in another environment")
            }
        }
    }

    /** What crd took comes off the time of the way that follows it. */
    @Test fun stageAGetsOnlyTheRestOfTheTime() = runBlocking {
        rig.up()
        val all = reads().associateBy { it.what }
        rig.daemon = { Thread.sleep(8_000); Reply.Refused("E_BUSY") }
        rig.stageA = { cmd, _ -> ExecResult(all.values.first { it.cmd == cmd }.yes, 0) }
        rig.hangs = { it == AccountService.LIST_ACCOUNTS_QUICK_CMD || it == AccountService.sessionAccountCmd(name) }
        val started = System.nanoTime()
        val pane = async { all.getValue("the pane's folder").run { assertEquals(got, call()) } }
        val close = async { all.getValue("the close state").run { assertEquals(got, call()) } }
        val quick = async { all.getValue("the quick accounts").call() }
        val account = async { all.getValue("the session's account").call() }
        pane.await(); close.await(); quick.await(); account.await()
        val took = (System.nanoTime() - started) / 1_000_000
        assertTrue(took < 13_000, "8 s over crd and 2 s on Stage A, not 10 s more: $took")
        fun openMs(cmd: String) = rig.stageCalls.single { it.cmd == cmd }.openMs
        assertTrue(openMs(RemoteOpsService.paneCwdCmd(name)) in 1..3_000, "3 s of its 9 are left")
        assertTrue(openMs(ManifestCommands.closeState(name)) in 1..3_000)
    }

    @Test fun theCloseStateOfAShellNoTabHasIsReadOnThatShell() = runBlocking {
        rig.up()
        val shell = rig.shell(null)
        rig.stageA = { _, _ -> ExecResult("TOMBSTONED:1\n---\n", 0) }
        assertEquals(RemoteCloseState(tracked = false, tombstoned = true), persistence.fetchCloseState(shell, name))
        assertTrue(rig.daemonCalls.isEmpty())
    }

    // ---- the shared manifest read of the legacy per-tab loop ----

    private fun snapshot(tombstoned: String, vararg listed: String) = "$tombstoned\n---\n" + manifest(*listed)

    /** One tick of the loop with the daemon's and Stage A's answer; what was forgotten. */
    private suspend fun tick(daemon: Reply, stageA: String?): List<String> {
        rig.daemon = { daemon }
        rig.stageA = { _, _ -> stageA?.let { ExecResult(it, 0) } }
        if (rig.tabs.getTab("t1") == null) rig.tab("t1", name)
        val shell = rig.shell("t1")
        persistence.startSessionIdRefresh("t1", name, shell)
        withTimeout(10_000) { while (rig.daemonCalls.isEmpty() && rig.stageCalls.isEmpty()) delay(10) }
        delay(300)
        persistence.stopIdRefresh("t1")
        return forgotten.toList()
    }

    @Test fun aTombstoneOnlyCrdSawForgetsNothing() = runBlocking {
        rig.up()
        assertEquals(emptyList(), tick(Reply.Out(snapshot(name, name)), snapshot("", name)))
        assertEquals(listOf(TaggedExec.MANIFEST_READ), rig.daemonCalls.map { it.tag })
        assertEquals(listOf(ManifestCommands.serverSnapshot()), rig.stageCalls.map { it.cmd })
        assertFalse(CrpProcessState.isParityOff("s1", TaggedExec.MANIFEST_READ), "one read is not enough")
    }

    @Test fun aTombstoneNobodyConfirmedForgetsNothing() = runBlocking {
        rig.up()
        assertEquals(emptyList(), tick(Reply.Out(snapshot(name, name)), null))
        assertEquals(1, rig.stageCalls.size)
    }

    @Test fun aTombstoneBothSawForgetsTheTab() = runBlocking {
        rig.up()
        assertEquals(listOf("t1"), tick(Reply.Out(snapshot(name, name)), snapshot(name, name)))
        assertFalse(CrpProcessState.isParityOff("s1", TaggedExec.MANIFEST_READ))
    }

    @Test fun aManifestWithEveryTabIsNotAskedAgain() = runBlocking {
        rig.up()
        rig.tab("t2", "claude-server-other")
        assertEquals(emptyList(), tick(Reply.Out(snapshot("claude-server-gone", name, "claude-server-other")), ""))
        assertTrue(rig.stageCalls.isEmpty())
    }

    /** The snapshot is cached for every tab of the server, not only for the one that asked. */
    @Test fun anotherTabMissingInTheManifestIsConfirmedToo() = runBlocking {
        rig.up()
        rig.tab("t1", name)
        rig.tab("t2", "claude-server-other")
        tick(Reply.Out(snapshot("", name)), snapshot("", name))
        assertEquals(1, rig.stageCalls.size)
    }

    @Test fun aLostManifestReadLeavesTheTickOut() = runBlocking {
        rig.up()
        assertEquals(emptyList(), tick(Reply.Lost, snapshot(name, name)))
        assertEquals(1, rig.daemonCalls.size)
        assertTrue(rig.stageCalls.isEmpty(), "a periodic read is not repeated")
    }

    @Test fun withoutCrdTheManifestIsReadOnTheTab() = runBlocking {
        rig.up(cmd = false)
        assertEquals(listOf("t1"), tick(Reply.Out(""), snapshot(name, name)))
        assertEquals(listOf(ManifestCommands.serverSnapshot()), rig.stageCalls.map { it.cmd })
        assertTrue(rig.daemonCalls.isEmpty())
    }

    // ---- the status poll ----

    private val skill = "===FILE /work/.omc/state/sessions/$uuid/skill-active-state.json\n12\n{\"skill\":\"ralph\"}\n" +
        "===MISSING /work/.omc/state/subagent-tracking.json\n===END\n"

    /** The first poll with the daemon's answer; the status after it. */
    private suspend fun poll(daemon: Reply): RemoteSessionStatus {
        rig.daemon = { daemon }
        rig.stageA = { _, _ -> ExecResult(skill, 0) }
        val p = SessionStatusPoller(rig.server, "/it's", { uuid }, rig.scope, liveSession = { rig.session }, viaExec = { true })
        p.start()
        withTimeout(4_000) { while (rig.daemonCalls.isEmpty() && rig.stageCalls.isEmpty()) delay(5) }
        delay(300)
        return p.status.value.also { p.stop() }
    }

    @Test fun theStatusPollTakesTheDaemonsAnswer() = runBlocking {
        rig.up()
        assertEquals("ralph", poll(Reply.Out(skill)).activeSkill)
        assertEquals(listOf(TaggedExec.OMC_STATUS), rig.daemonCalls.map { it.tag })
        assertTrue(rig.stageCalls.isEmpty())
        val sent = rig.daemonCalls.single().cmd
        rig.daemonCalls.clear()
        CommFlags.applyServerOn("s1", emptySet())
        assertEquals("ralph", poll(Reply.Out("")).activeSkill, "without the flag: the old way")
        assertEquals(listOf(sent), rig.stageCalls.map { it.cmd }, "the same command")
        assertTrue(rig.daemonCalls.isEmpty())
    }

    @Test fun aStatusPollWithoutAnAnswerIsLeftOut() = runBlocking {
        for (reply in listOf(Reply.Lost, Reply.Out(skill, rc = -1), Reply.Refused("E_BUSY"))) {
            rig.up()
            rig.daemonCalls.clear()
            assertEquals(RemoteSessionStatus(), poll(reply), "$reply")
            assertEquals(1, rig.daemonCalls.size)
            assertTrue(rig.stageCalls.isEmpty(), "$reply: the next tick asks again")
        }
    }

    // ---- saving CLAUDE.md ----

    private fun folder(text: String): Pair<File, ClaudeMdFile> {
        val dir = java.nio.file.Files.createTempDirectory("cr-md").toFile().also { dirs += it }
        val f = File(dir, "CLAUDE.md").apply { writeText(text) }
        return f to ClaudeMdFile("s1", "one", dir.path, global = false, text = text, sha = RemoteOpsService.sha256(text.toByteArray()))
    }

    private fun sh(cmd: String, stdin: ByteArray?): ExecResult {
        val p = ProcessBuilder("bash", "-c", cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try { p.outputStream.use { o -> stdin?.let { o.write(it) } } } catch (_: java.io.IOException) { /* it ended before reading */ }
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
        return ExecResult(out, p.waitFor())
    }

    private fun ranByDaemon(c: CmdTagRig.Call): Reply = sh(c.cmd, c.stdin).let { Reply.Out(it.stdout, it.exitStatus) }

    @Test fun aSaveOverCrdWritesTheFileAndTellsAChange() = runBlocking {
        rig.up()
        rig.daemon = ::ranByDaemon
        val (f, read) = folder("old")
        val saved = assertIs<ClaudeMdSave.Saved>(ops.saveClaudeMd(read, "nový text\n"))
        assertEquals("nový text\n", f.readText())
        assertEquals(listOf(TaggedExec.CLAUDEMD_SAVE), rig.daemonCalls.map { it.tag })
        assertContentEquals("nový text\n".toByteArray(), rig.daemonCalls.single().stdin)
        f.writeText("Claude was here")
        assertEquals(ClaudeMdSave.Changed, ops.saveClaudeMd(saved.file, "mine"))
        assertEquals("Claude was here", f.readText())
        assertTrue(rig.stageCalls.isEmpty())
    }

    @Test fun withoutCrdTheSaveIsTheSameCommandAndText() = runBlocking {
        rig.up(cmd = false)
        rig.stageA = ::sh
        val (f, read) = folder("old")
        assertIs<ClaudeMdSave.Saved>(ops.saveClaudeMd(read, "new"))
        assertEquals("new", f.readText())
        assertTrue(rig.daemonCalls.isEmpty())
        val c = rig.stageCalls.single()
        assertEquals(RemoteOpsService.saveFileCmd(read.path, read.sha, RemoteOpsService.sha256("new".toByteArray())), c.cmd)
        assertContentEquals("new".toByteArray(), c.stdin)
    }

    @Test fun aSaveWithoutAnAnswerIsRepeatedOnceAndNeverClaimed() = runBlocking {
        rig.up()
        val (f, read) = folder("old")
        rig.daemon = { c -> sh(c.cmd, c.stdin); Reply.Lost } // it ran, the answer was lost
        rig.stageA = ::sh
        assertIs<ClaudeMdSave.Saved>(ops.saveClaudeMd(read, "new"))
        assertEquals("new", f.readText())
        assertEquals(rig.daemonCalls.map { it.cmd }, rig.stageCalls.map { it.cmd }, "the same save, once")

        WriteFence.resetForTest()
        rig.up()
        val (g, other) = folder("old")
        rig.daemon = { Reply.Lost }
        rig.stageA = { _, _ -> null }
        assertEquals(ClaudeMdSave.Failed, ops.saveClaudeMd(other, "new"), "nobody confirmed it")
        assertEquals("old", g.readText())
    }

    /** C-4: a save lost on its way that runs late must not undo the user's way back to the first text. */
    @Test fun anotherSaveWaitsUntilALostOneCanNoLongerRun() = runBlocking {
        rig.up()
        val now = AtomicReference(0L)
        WriteFence.clock = Stopwatch({ now.get() }, { 0L })
        val (f, a) = folder("A")
        val late = AtomicReference<CmdTagRig.Call>()
        rig.daemon = { c -> late.set(c); Reply.Lost }
        rig.stageA = ::sh
        val b = assertIs<ClaudeMdSave.Saved>(ops.saveClaudeMd(a, "B")).file
        val back = async { ops.saveClaudeMd(b, "A") }
        delay(1_500)
        assertFalse(back.isCompleted, "the lost save may still run")
        assertEquals(1, rig.stageCalls.size)
        late.get().let { sh(it.cmd, it.stdin) }
        rig.daemon = ::ranByDaemon
        now.set(60_000)
        assertIs<ClaudeMdSave.Saved>(withTimeout(10_000) { back.await() })
        assertEquals("A", f.readText())
    }

    @Test fun aTextOverTheLimitOfCrdIsSavedOnStageA() = runBlocking {
        rig.up()
        rig.stageA = ::sh
        val (f, read) = folder("old")
        val big = "x".repeat(32 * 1024 + 1)
        assertIs<ClaudeMdSave.Saved>(ops.saveClaudeMd(read, big))
        assertEquals(big, f.readText())
        assertTrue(rig.daemonCalls.isEmpty())
    }

    // ---- a rename moves the priority mark: it waits for a priority write that may still run ----

    private suspend fun waitsForTheFence(what: String, token: WriteFence.Token, run: suspend () -> Unit) = kotlinx.coroutines.coroutineScope {
        val before = rig.stageCalls.size
        val job = async { run() }
        delay(400)
        assertFalse(job.isCompleted, what)
        assertEquals(before, rig.stageCalls.size, "$what: nothing sent yet")
        token.settled()
        withTimeout(10_000) { job.await() }
        assertTrue(rig.stageCalls.size > before, what)
    }

    @Test fun aRenameWaitsForAnUnknownPriorityWrite() = runBlocking {
        rig.tab("t1", "claude-server-old")
        rig.stageA = { _, _ -> ExecResult("${ManifestCommands.RENAMED}\n", 0) }
        WriteFence.sent("s2", "fav", 60_000) // another server's write holds nothing back
        waitsForTheFence("over the exec transport", WriteFence.sent("s1", "fav", 60_000)) {
            assertEquals(RenameOutcome.DONE, persistence.renameTmuxSession("t1", "claude-server-old", "claude-server-new"))
        }
        rig.registry.remoteExec = null // exec routing off: the tab's own session
        rig.shell("t1")
        waitsForTheFence("on the tab's session", WriteFence.sent("s1", "fav", 60_000)) {
            assertEquals(RenameOutcome.DONE, persistence.renameTmuxSession("t1", "claude-server-new", "claude-server-newer"))
        }
    }

    @Test fun theCheckOfARenameWaitsForAnUnknownPriorityWrite() = runBlocking {
        rig.tab("t1", "claude-server-old")
        rig.stageA = { _, _ -> ExecResult("${ManifestCommands.RENAMED}\n", 0) }
        rig.sessions.saveUncertainRenames(listOf(UncertainRename("t1", "claude-server-old", "claude-server-new")))
        waitsForTheFence("the check", WriteFence.sent("s1", "fav", 60_000)) {
            assertTrue(persistence.settleUncertainRename("t1") { _, _, _, _ -> })
        }
        assertNotNull(rig.tabs.getTab("t1")).let { assertEquals("claude-server-new", it.tmuxSessionName) }
        assertNull(rig.tabs.getTab("none"))
    }
}
