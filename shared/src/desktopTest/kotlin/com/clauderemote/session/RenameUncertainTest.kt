package com.clauderemote.session

import com.clauderemote.connection.SshSessionHelper
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.ExecSessionProvider
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import com.clauderemote.session.service.ManifestCommands
import com.clauderemote.session.service.Pace
import com.clauderemote.session.service.RemoteExec
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import com.clauderemote.util.FileLogger
import com.jcraft.jsch.FakeSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * davka-fav kolo 4 V5 (adv R1): a rename whose outcome is not known — the rename exec lost its answer (the link
 * dropped after the server had it) and the check got no answer either. tmux may have renamed the session, while the
 * tab still holds the old name and the manifest too. Every path that may decide an attach, a Rebuild or a new launch
 * for the tab settles that rename first: the server answers → the tab takes the new name (or keeps the old one); no
 * answer → that attempt fails (backoff), and nothing is decided under the old name — under it the probe finds nothing,
 * and the decision would be `Rebuild(resume = true)`: a second claude next to the renamed one.
 *
 * The server is a fake [RemoteExec] over a set of live tmux names; the shell and the attach are seams.
 */
class RenameUncertainTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(90)

    private val savedLog = FileLogger.platformLog
    private val logLines = CopyOnWriteArrayList<String>()
    private val tabs = TabManager()
    private val storage = ServerStorage(FakeKeyValueStore())
    private val sessionsKv = FakeKeyValueStore()
    private val sessions = SessionStorage(sessionsKv)
    private val server = SshServer(id = "srv-1", name = "box", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private val orchestrators = mutableListOf<SessionOrchestrator>()

    @BeforeTest fun setUp() {
        CommFlags.resetForTest()
        FileLogger.platformLog = { _, tag, message, _ -> logLines += "$tag: $message" }
    }

    @AfterTest fun tearDown() {
        orchestrators.forEach { it.shutdownForTest() }
        FileLogger.platformLog = savedLog
        SshSessionHelper.execChannelsProvider = null
        SshSessionHelper.liveSessionProvider = null
        SshSessionHelper.fallbackRunner = null
        CommFlags.resetForTest()
    }

    /** Exec routing "on": the registry only asks whether a provider is wired. */
    private object NoTransport : ExecSessionProvider {
        override fun session(serverId: String): com.jcraft.jsch.Session? = null
        override suspend fun await(serverId: String, ms: Long): com.jcraft.jsch.Session? = null
    }

    enum class RenameMode { LAND_THEN_IO, NO_LAND_IO, LAND_SLOW_OK, LAND_NO_MOVE_ACK, LOCKED, TMUX_TIMEOUT, LAND_NO_STATUS, NOT_UP }
    enum class CheckMode { IO, ANSWER, NO_MARKER_RC1 }

    /**
     * The box: tmux holds [live], the priority file [favs]. The rename exec behaves as [rename] says (default: it renames
     * and loses its answer, IO). The check answers as the server's check does — N there and O not: renamed; O there and
     * N not: it renames itself; else not renamed — in [CheckMode.ANSWER]; no answer in [CheckMode.IO]; in
     * [CheckMode.NO_MARKER_RC1] the original lands between the check's look and its own rename, which then fails
     * without a marker (as the generated check before kolo 5 did). A renamed answer moves the ★ and carries the set.
     * Priority writes of the store ([ManifestCommands.favoriteWrite], the conditional move) act on [favs] and are
     * recorded in [favOps]; [events] records the renames, checks, other execs and attaches in order.
     */
    private inner class Box(val live: MutableSet<String>, val events: MutableList<String>) : RemoteExec {
        val favs: MutableSet<String> = java.util.Collections.synchronizedSet(linkedSetOf(OLD))
        val favOps = CopyOnWriteArrayList<String>()
        val renames = CopyOnWriteArrayList<String>()
        /** The names each check was sent for, as `old>new`, read from the command (W8: never assumed). */
        val checks = CopyOnWriteArrayList<String>()
        @Volatile var rename = RenameMode.LAND_THEN_IO
        @Volatile var check = CheckMode.IO
        @Volatile var slowMs = 3_000L
        @Volatile var reconcileAnswer: String? = null
        var checkAnswers: Boolean
            get() = check == CheckMode.ANSWER
            set(v) { check = if (v) CheckMode.ANSWER else CheckMode.IO }
        private val names = Regex("O='([^']*)'; N='([^']*)'")
        private fun ack() = "${ManifestCommands.FAV_BEGIN}\n" + synchronized(favs) { favs.joinToString("") { "FAV $it\n" } } + "\n${ManifestCommands.FAV_END} rc=0\n"
        private fun moveFav(o: String, n: String) = synchronized(favs) { if (favs.remove(o)) favs.add(n) }
        private fun renameLive(o: String, n: String) = synchronized(live) { if (o in live && n !in live) { live.remove(o); live.add(n); true } else false }

        override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult {
            val m = names.find(cmd)
            when {
                "rename-session" in cmd && "has-session" !in cmd -> {
                    val (o, n) = m!!.destructured
                    events += "rename"; renames += "$o>$n"
                    // kolo 6 X3: sessions.lock not had in time — the server renames nothing and says so
                    if (rename == RenameMode.LOCKED) return ExecResult("__CR_RENAME_LOCKED__\n", 75)
                    // kolo 7 Y2: `timeout 3 tmux` ran out — tmux may or may not have renamed it (here it did not yet)
                    if (rename == RenameMode.TMUX_TIMEOUT) return ExecResult("", 124)
                    // Y3 (V8): the exec transport is not up and no tab transport stands in — the exec never starts
                    if (rename == RenameMode.NOT_UP) throw ExecUnavailable(ExecUnavailableReason.NOT_UP)
                    val landed = rename != RenameMode.NO_LAND_IO && renameLive(o, n)
                    return when (rename) {
                        RenameMode.LAND_SLOW_OK -> {
                            delay(slowMs)
                            if (landed) { moveFav(o, n); ExecResult("${ManifestCommands.RENAMED}\n" + ack(), 0) } else ExecResult("", 1)
                        }
                        RenameMode.LAND_NO_MOVE_ACK -> ExecResult("${ManifestCommands.RENAMED}\n\n${ManifestCommands.FAV_END} rc=75\n", 0)
                        // Y3 (V9): tmux renamed it, then the channel closed without an exit status and its output was lost
                        RenameMode.LAND_NO_STATUS -> ExecResult("", -1)
                        else -> throw ExecUnavailable(ExecUnavailableReason.IO)
                    }
                }
                "has-session" in cmd -> {
                    val (o, n) = m!!.destructured
                    events += "check"; checks += "$o>$n"
                    when (check) {
                        CheckMode.IO -> throw ExecUnavailable(ExecUnavailableReason.IO)
                        CheckMode.NO_MARKER_RC1 -> { renameLive(o, n); return ExecResult("", 1) }
                        CheckMode.ANSWER -> {
                            val renamed = synchronized(live) {
                                when {
                                    n in live && o !in live -> true
                                    o in live && n !in live -> { live.remove(o); live.add(n); true }
                                    else -> false
                                }
                            }
                            if (renamed) moveFav(o, n)
                            return ExecResult(if (renamed) "${ManifestCommands.RENAMED}\n" + ack() else "${ManifestCommands.NOT_RENAMED}\n", 0)
                        }
                    }
                }
                m != null && "-e \"\$O\"" in cmd -> {
                    val (o, n) = m.destructured
                    favOps += "move $o>$n"; moveFav(o, n)
                    return ExecResult(ack(), 0)
                }
                // Y3 (V5): a reconcile round — set by the test ([reconcileAnswer]), else nothing
                "__END_snap__" in cmd && reconcileAnswer != null -> { events += "round"; return ExecResult(reconcileAnswer!!, 0) }
                else -> {
                    for (x in listOf(OLD, NEW, THIRD)) for (add in listOf(true, false)) {
                        if (cmd == ManifestCommands.favoriteWrite(x, add)) {
                            favOps += (if (add) "+" else "-") + x
                            synchronized(favs) { if (add) favs.add(x) else favs.remove(x) }
                            return ExecResult(ack(), 0)
                        }
                    }
                    events += "exec"; return ExecResult("", 0)
                }
            }
        }
    }

    private fun orchestrator(): SessionOrchestrator = SessionOrchestrator(storage, tabs, sessions).also { orchestrators += it }

    /** A tab on [OLD] (★ on the server), then a rename whose outcome stays unknown. */
    private fun unknownRename(type: ConnectionType = ConnectionType.SSH): Triple<SessionOrchestrator, Box, ClaudeSession> {
        storage.addServer(server)
        val o = orchestrator()
        val live = mutableSetOf(OLD)
        val events = CopyOnWriteArrayList<String>()
        val box = Box(live, events)
        o.connectionRegistry.remoteExec = box
        o.connectionRegistry.execSessions = NoTransport
        val before = ClaudeSession(
            id = "t1", server = server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
            tmuxSessionName = OLD, connectionType = type, status = SessionStatus.ACTIVE,
            claudeSessionId = "0f6c2a4e-1b2c-4d5e-8f90-123456789abc",
        ).also { tabs.addTab(it); sessions.upsert(SessionStorage.fromClaudeSession(it)) }
        o.favorites.importFromServer(server.id, setOf(OLD), 0)
        runBlocking { withTimeout(20_000) { o.renameTmuxSession("t1", OLD, NEW) } }
        assertEquals(setOf(NEW), live, "tmux renamed it")
        assertEquals(OLD, tabs.getTab("t1")!!.tmuxSessionName, "nothing proved it: the tab keeps the old name for now")
        assertEquals(listOf("rename", "check"), events.toList())
        assertEquals(listOf("$OLD>$NEW"), box.checks.toList(), "the check asks about old → new")
        events.clear(); box.checks.clear()
        return Triple(o, box, before)
    }

    /**
     * The shell is lost after the unknown rename: the reconnect asks the server first and attaches the NEW name. D18:
     * before kolo 4 the attempt went to the old name, whose probe finds nothing — Rebuild with `claude --resume`.
     */
    @Test fun aLostShellSettlesTheRenameBeforeItDecides() {
        val (o, box, before) = unknownRename()
        box.checkAnswers = true
        o.reconnectShellSeam = { BudgetFixture.connectedManager(storage, FakeSession()) }
        o.tmuxCommandSeam = { s, _, _ -> box.events += "attach ${s.tmuxSessionName}"; true }
        runBlocking { withTimeout(60_000) { o.autoReconnect(before, {}) } }
        val ev = box.events.toList()
        assertTrue("attach $NEW" in ev && "attach $OLD" !in ev, "attached the new name only: $ev")
        assertTrue(ev.indexOf("check") in 0 until ev.indexOf("attach $NEW"), "settled before the decision: $ev")
        assertEquals(NEW, tabs.getTab("t1")!!.tmuxSessionName)
        assertEquals(NEW, sessions.load().single().tmuxSessionName, "stored")
        assertTrue(ev.indexOf("exec") > ev.indexOf("check"), "the manifest pushed after it: $ev")
        assertTrue(o.favorites.isPriority(server.id, NEW) && !o.favorites.isPriority(server.id, OLD), "the ★ with it")
        // kolo 5 W8 (testy N2, O10): the settle's check asks about old → new; swapped, the server would rename the
        // session back to the old name while the tab takes the new one
        assertEquals(listOf("$OLD>$NEW"), box.checks.toList())
        assertEquals(setOf(NEW), synchronized(box.live) { box.live.toSet() }, "tmux still holds the new name")
    }

    /**
     * A rename to an alias that is a format. The name the app builds (as App.renameTab does) holds none (a plain `#`
     * stays), and it is the one name everywhere: in the rename, in the check, in the tab and in the store; the alias
     * stays as typed and builds the same name again. A tab whose session is called `#(…)` (made outside the app) is addressed by that name.
     */
    @Test fun aRenameToAFormatKeepsOneNameEverywhere() {
        storage.addServer(server)
        val o = orchestrator()
        val old = "claude-box-x#(id)"
        val alias = "a#(touch x)#{pid} C#"
        fun built() = com.clauderemote.model.TmuxNameParser.build(server.name, "/w/p#(id)", false, alias)
        val new = built()
        assertEquals("claude-box-p_(id)--a_(touch-x)_{pid}-C#", new)
        val box = Box(mutableSetOf(old), CopyOnWriteArrayList())
        o.connectionRegistry.remoteExec = box
        o.connectionRegistry.execSessions = NoTransport
        val tab = ClaudeSession(
            id = "t1", server = server, folder = "/w/p#(id)", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
            tmuxSessionName = old, connectionType = ConnectionType.SSH, status = SessionStatus.ACTIVE,
            claudeSessionId = "0f6c2a4e-1b2c-4d5e-8f90-123456789abc",
        ).also { tabs.addTab(it); sessions.upsert(SessionStorage.fromClaudeSession(it)) }
        assertEquals(old, sessions.load().single().tmuxSessionName, "a stored name stays what the session is called")
        runBlocking { withTimeout(20_000) { o.renameTmuxSession("t1", old, new, alias = alias) } }
        assertEquals(old, tabs.getTab("t1")!!.tmuxSessionName, "no answer yet")
        box.checkAnswers = true
        o.reconnectShellSeam = { BudgetFixture.connectedManager(storage, FakeSession()) }
        o.tmuxCommandSeam = { s, _, _ -> box.events += "attach ${s.tmuxSessionName}"; true }
        runBlocking { withTimeout(60_000) { o.autoReconnect(tab, {}) } }
        assertEquals(listOf("$old>$new"), box.renames.toList())
        assertEquals(setOf("$old>$new"), box.checks.toSet())
        assertTrue("attach $new" in box.events, "${box.events}")
        assertEquals(new, tabs.getTab("t1")!!.tmuxSessionName)
        assertEquals(new, sessions.load().single().tmuxSessionName, "stored")
        assertEquals(alias, tabs.getTab("t1")!!.alias, "the alias as typed")
        assertEquals(new, built(), "which builds the same name again")
    }

    /**
     * The check gets no answer at the reconnect either: no attach, no Rebuild, no launch — the attempt fails and the
     * tab keeps the old name. Once the server answers, the reconnect button attaches the new name. D18: before kolo 4
     * the attempt sent the old name to the decision.
     */
    @Test fun noAnswerMeansNoDecisionAndTheAttemptFails() {
        val (o, box, before) = unknownRename()
        o.reconnectShellSeam = { BudgetFixture.connectedManager(storage, FakeSession()) }
        o.tmuxCommandSeam = { s, _, _ -> box.events += "attach ${s.tmuxSessionName}"; true }
        runBlocking { withTimeout(60_000) { o.autoReconnect(before, {}, maxAttempts = 1) } }
        assertTrue(box.events.none { it.startsWith("attach") }, "no decision without the answer: ${box.events}")
        assertTrue("check" in box.events, "it asked: ${box.events}")
        assertEquals(OLD, tabs.getTab("t1")!!.tmuxSessionName)

        box.checkAnswers = true
        box.events.clear()
        val connected = CopyOnWriteArrayList<String>()
        val active = CopyOnWriteArrayList<String>()
        o.connectSeam = { _, s, _, _ -> connected += s.tmuxSessionName; true }
        o.onSessionActive = { s -> active += s.tmuxSessionName }
        runBlocking { withTimeout(30_000) { o.reconnectSession("t1") } }
        assertEquals(listOf(NEW), connected.toList())
        assertEquals(listOf(NEW), active.toList(), "the session's loops follow the settled name")
        assertEquals(listOf("check", "exec"), box.events.toList(), "the check, then the manifest push")
    }

    /** A MOSH tab builds its own `attach || relaunch` line: settled there too (connectMosh). */
    @Test fun aMoshTabSettlesTheRenameToo() {
        val (o, box, _) = unknownRename(ConnectionType.MOSH)
        box.checkAnswers = true
        val connected = CopyOnWriteArrayList<String>()
        o.connectSeam = { path, s, _, _ -> connected += "$path ${s.tmuxSessionName}"; true }
        runBlocking { withTimeout(30_000) { o.reconnectSession("t1") } }
        assertEquals(listOf("mosh $NEW"), connected.toList())
    }

    /**
     * kolo 6 X3 (ver4-adv N3): the server could not take `sessions.lock` for the rename and renamed nothing. A sure
     * answer: the tab keeps its name, no record of a rename not known, no check — and the caller learns it (the user is
     * told). D18: taken as a failed rename, said to nobody.
     */
    @Test fun aRenameWithoutTheServersLockIsReportedAndChangesNothing() {
        val (o, box, _) = plainTab()
        box.rename = RenameMode.LOCKED
        val outcome: Any = runBlocking { withTimeout(20_000) { o.renameTmuxSession("t1", OLD, NEW) } }
        assertEquals("LOCK_BUSY", outcome.toString())
        assertEquals(OLD, tabs.getTab("t1")!!.tmuxSessionName)
        assertEquals(setOf(OLD), synchronized(box.live) { box.live.toSet() })
        assertEquals(listOf("rename"), box.events.toList(), "no check: the answer was sure")
        assertEquals(emptyList(), sessions.loadUncertainRenames())
    }

    /**
     * kolo 7 Y2: a rename exec that ended 124 (a `timeout` ran out; since Z1 the rename's own tmux has none, so this is
     * the defensive reading). That is no answer — tmux may have done it — so the check decides (and completes it
     * here), never "tmux refused". Without the Y2 handling a 124 read as refused: the
     * record dropped, the tab on the old name while tmux might hold the new one.
     */
    @Test fun aTmuxThatTimedOutInTheRenameIsAskedAgainNotTakenAsRefused() {
        val (o, box, _) = plainTab()
        box.rename = RenameMode.TMUX_TIMEOUT
        box.check = CheckMode.ANSWER
        val outcome: Any = runBlocking { withTimeout(20_000) { o.renameTmuxSession("t1", OLD, NEW) } }
        assertEquals(listOf("rename", "check"), box.events.filter { it != "exec" }, "the check after a 124")
        assertEquals("DONE", outcome.toString())
        assertEquals(NEW, tabs.getTab("t1")!!.tmuxSessionName)
    }

    /**
     * kolo 7 Y3 (ver4-testy V9): the rename exec came back without an exit status (-1: the channel closed, the output
     * lost) after tmux had renamed it. That is no answer — the check decides — never "tmux refused", which would drop
     * the record and leave the tab on the old name while tmux holds the new one (the next connect: a Rebuild, a second
     * claude). Mutation V9 (`exitStatus != 0` taken as refused) survived every test before.
     */
    @Test fun aRenameExecWithoutAnExitStatusIsAskedAgain() {
        val (o, box, _) = plainTab()
        box.rename = RenameMode.LAND_NO_STATUS
        box.check = CheckMode.ANSWER
        val outcome: Any = runBlocking { withTimeout(20_000) { o.renameTmuxSession("t1", OLD, NEW) } }
        assertEquals(listOf("rename", "check"), box.events.filter { it != "exec" }, "the check after a -1")
        assertEquals("DONE", outcome.toString())
        assertEquals(NEW, tabs.getTab("t1")!!.tmuxSessionName)
    }

    /**
     * kolo 7 Y3 (ver4-testy V8): the rename exec never started (no exec transport, no tab transport to stand in:
     * `execRun` = null). Nothing can have happened on the server — a sure answer: the record goes, the tab connects as
     * usual (no settle, no blocked "no launch decision"). Mutation V8 (the record kept) survived before.
     */
    @Test fun aRenameThatNeverStartedLeavesNoRecord() {
        val (o, box, _) = plainTab()
        box.rename = RenameMode.NOT_UP
        val outcome: Any = runBlocking { withTimeout(20_000) { o.renameTmuxSession("t1", OLD, NEW) } }
        assertEquals("FAILED", outcome.toString())
        assertTrue(!o.persistence.hasUncertainRename("t1"), "a rename that never started is no rename not known")
        assertEquals(emptyList(), sessions.loadUncertainRenames())
        assertEquals(OLD, tabs.getTab("t1")!!.tmuxSessionName)
        box.events.clear()
        val connected = CopyOnWriteArrayList<String>()
        o.connectSeam = { _, s, _, _ -> connected += s.tmuxSessionName; true }
        runBlocking { withTimeout(30_000) { o.reconnectSession("t1") } }
        assertEquals(listOf(OLD), connected.toList())
        assertTrue("check" !in box.events, "no settle: ${box.events}")
    }

    /**
     * kolo 7 Y3 (ver4-testy V12): a second rename while the first is not known; the settle finds the first DONE (the
     * tab takes NEW) — the second rename then goes from the name the tab holds (NEW → THIRD), not from the caller's
     * stale old name (tmux would refuse that one, and the user's rename would be lost). Mutation V12 survived before.
     */
    @Test fun aSecondRenameAfterTheSettleGoesFromTheNameTheTabHolds() {
        val (o, box, _) = unknownRename()
        box.checkAnswers = true
        box.rename = RenameMode.LAND_SLOW_OK; box.slowMs = 0
        box.renames.clear()
        val outcome: Any = runBlocking { withTimeout(20_000) { o.renameTmuxSession("t1", OLD, THIRD) } }
        assertEquals(listOf("$NEW>$THIRD"), box.renames.toList())
        assertEquals("DONE", outcome.toString())
        assertEquals(THIRD, tabs.getTab("t1")!!.tmuxSessionName)
        assertEquals(setOf(THIRD), synchronized(box.live) { box.live.toSet() })
    }

    /**
     * kolo 7 Y3 (ver4-testy V5): the real reconciler ([com.clauderemote.session.service.SessionPersistenceService.newExecReconciler])
     * sees the tab's old name tombstoned (the rename's own tombstone), gone, with a live peer — "closed elsewhere".
     * While the tab's rename is not settled it is not forgotten, and the reconciler keeps it registered: the next
     * check still runs a round for it. Mutation V5 (the reconciler ignoring the refusal) unregistered it — the tab then
     * had no close detection at all; it survived every test before (they called forgetClosedElsewhere directly).
     */
    @Test fun theReconcilerKeepsATabWhoseRenameIsNotSettled() {
        val (o, box, _) = unknownRename()
        box.reconcileAnswer = "$OLD\n---\n[]\n__END_snap__ rc=0\n$NEW\nclaude-box-peer\n__END_tmux__ rc=0\n" +
            "\n__END_panes__ rc=0\n\n__END_ps__ rc=0\n\n__END_claude__ rc=0\n"
        val rec = o.persistence.newExecReconciler()
        rec.register("t1")
        runBlocking { withTimeout(20_000) { rec.checkClosed("t1", 0) } }
        assertNotNullTab()
        assertTrue(logLines.any { "rename is not settled — not forgotten" in it }, "the verdict reached the tab: ${logLines.takeLast(8)}")
        val rounds = box.events.count { it == "round" }
        runBlocking { withTimeout(20_000) { rec.checkClosed("t1", 0) } }
        assertTrue(box.events.count { it == "round" } > rounds, "the tab is no longer registered: ${box.events}")
        assertTrue(logLines.none { "checkClosed(t1) skipped: not registered" in it }, logLines.takeLast(8).toString())
        rec.unregister("t1")
    }

    private fun assertNotNullTab() = assertTrue(tabs.getTab("t1") != null && sessions.load().isNotEmpty(), "the tab and its row")

    /**
     * kolo 6 X4 (ver4-adv N8): the alias the user typed goes with the new name only. Renamed: the tab and its stored
     * row take it. Not done (the server's lock busy, or refused while an earlier rename is not settled): the alias
     * stays as it was. Not known: it waits in the record and comes with the settle. An alias that keeps the tmux name
     * is taken at once, with no exec.
     */
    @Test fun theAliasGoesWithTheNewNameOnly() {
        val (o, box, _) = plainTab()
        fun alias() = tabs.getTab("t1")!!.alias
        box.rename = RenameMode.LOCKED
        assertEquals("LOCK_BUSY", runBlocking { o.renameTmuxSession("t1", OLD, NEW, alias = "locked") }.toString())
        assertEquals("", alias(), "a rename that did not happen keeps the alias")

        box.rename = RenameMode.LAND_THEN_IO // and the check gets no answer: not known
        assertEquals("NOT_KNOWN", runBlocking { withTimeout(20_000) { o.renameTmuxSession("t1", OLD, NEW, alias = "nový") } }.toString())
        assertEquals("", alias(), "not known yet")
        assertEquals("REFUSED_UNSETTLED", runBlocking { withTimeout(20_000) { o.renameTmuxSession("t1", OLD, THIRD, alias = "třetí") } }.toString())
        assertEquals("", alias(), "refused")
        box.checkAnswers = true
        o.connectSeam = { _, _, _, _ -> true }
        runBlocking { withTimeout(30_000) { o.reconnectSession("t1") } }
        assertEquals(NEW, tabs.getTab("t1")!!.tmuxSessionName)
        assertEquals("nový", alias(), "the settle brings the alias of the rename it settled")
        assertEquals("nový", sessions.load().single().alias, "and stores it")

        box.events.clear(); box.renames.clear()
        assertEquals("DONE", runBlocking { o.renameTmuxSession("t1", NEW, NEW, alias = "jen alias") }.toString())
        assertEquals("jen alias", alias())
        assertEquals("jen alias", sessions.load().single().alias)
        assertTrue(box.renames.isEmpty() && box.events.isEmpty(), "no exec for an alias that keeps the name: ${box.events}")

        box.rename = RenameMode.LAND_SLOW_OK; box.slowMs = 0
        assertEquals("DONE", runBlocking { withTimeout(20_000) { o.renameTmuxSession("t1", NEW, THIRD, alias = "třetí") } }.toString())
        assertEquals("třetí", alias())
        assertEquals("třetí", sessions.load().single().alias)
    }

    /**
     * kolo 5 W7 (testy N1, O3): an ET tab (the server prefers Eternal Terminal) builds its own `attach || relaunch`
     * line in connectEt — reached from connectSsh only after the settle, with the settled name.
     */
    @Test fun anEtTabSettlesTheRenameToo() {
        val (o, box, _) = unknownRename()
        storage.updateServer(server.copy(preferEternal = true)) // reconnectSession reads the server from storage
        box.checkAnswers = true
        val connected = CopyOnWriteArrayList<String>()
        o.connectSeam = { path, s, _, _ -> connected += "$path ${s.tmuxSessionName}"; true }
        runBlocking { withTimeout(30_000) { o.reconnectSession("t1") } }
        assertEquals(listOf("et $NEW"), connected.toList())
    }

    /**
     * kolo 5 W9 (testy N3, O27): a settled rename stays settled across an app restart — its record is gone from this
     * device's storage, so the next start asks nothing. Settled as "not renamed" here (the new name was taken): the tab
     * keeps the old name, and a record that came back would send the check again (which could rename it later, once
     * the other session of that name ended).
     */
    @Test fun aSettledRenameStaysSettledAfterARestart() {
        val (first, box, _) = unknownRename()
        synchronized(box.live) { box.live.clear(); box.live.addAll(listOf(OLD, NEW)) }
        box.checkAnswers = true
        first.connectSeam = { _, _, _, _ -> true }
        runBlocking { withTimeout(30_000) { first.reconnectSession("t1") } }
        assertEquals(OLD, tabs.getTab("t1")!!.tmuxSessionName)
        assertEquals(emptyList(), sessions.loadUncertainRenames(), "the record left the storage")
        first.shutdownForTest()
        tabs.removeTab("t1")

        val o = orchestrator()
        o.connectionRegistry.remoteExec = box
        o.connectionRegistry.execSessions = NoTransport
        o.restorePersistedTabs()
        box.events.clear()
        val connected = CopyOnWriteArrayList<String>()
        o.connectSeam = { _, s, _, _ -> connected += s.tmuxSessionName; true }
        runBlocking { withTimeout(30_000) { o.reconnectSession("t1") } }
        assertEquals(listOf(OLD), connected.toList())
        assertTrue("check" !in box.events, "no check after the restart: ${box.events}")
    }

    /** kolo 5 W10 (testy N4, O6): closing the tab drops its record — in memory and in this device's storage. */
    @Test fun closingTheTabDropsItsRecord() {
        val (o, _, _) = unknownRename()
        assertEquals(1, sessions.loadUncertainRenames().size)
        runBlocking { withTimeout(30_000) { o.forgetSession("t1", userInitiated = true)?.join() } }
        assertTrue(!o.persistence.hasUncertainRename("t1"))
        assertEquals(emptyList(), sessions.loadUncertainRenames())
    }

    /**
     * The app is closed before the rename is settled: the next start (restored tabs, first connect) still settles it
     * first — the unknown rename is kept with the tab's local rows, not in memory only.
     */
    @Test fun anUnknownRenameSurvivesAnAppRestart() {
        val (first, box, _) = unknownRename()
        first.shutdownForTest()
        tabs.removeTab("t1")

        val o = orchestrator()
        o.connectionRegistry.remoteExec = box
        o.connectionRegistry.execSessions = NoTransport
        val restored = o.restorePersistedTabs()
        assertEquals(listOf(OLD), restored.map { it.tmuxSessionName })
        box.checkAnswers = true
        val connected = CopyOnWriteArrayList<String>()
        o.connectSeam = { _, s, _, _ -> connected += s.tmuxSessionName; true }
        runBlocking { withTimeout(30_000) { o.reconnectSession("t1") } }
        assertEquals(listOf(NEW), connected.toList())
        assertEquals(NEW, sessions.load().single().tmuxSessionName)
    }

    /** The server says it was NOT renamed (the old session is there, the new name taken): the tab stays, and attaches the old name. */
    @Test fun notRenamedKeepsTheOldName() {
        val (o, box, _) = unknownRename()
        synchronized(box.live) { box.live.clear(); box.live.addAll(listOf(OLD, NEW)) }
        box.checkAnswers = true
        val connected = CopyOnWriteArrayList<String>()
        o.connectSeam = { _, s, _, _ -> connected += s.tmuxSessionName; true }
        runBlocking { withTimeout(30_000) { o.reconnectSession("t1") } }
        assertEquals(listOf(OLD), connected.toList())
        assertEquals(OLD, tabs.getTab("t1")!!.tmuxSessionName)
        // settled: the next connect asks nothing
        box.events.clear()
        runBlocking { withTimeout(30_000) { o.reconnectSession("t1") } }
        assertTrue("check" !in box.events, "${box.events}")
    }

    /** A tab on [OLD] with the box wired, no rename yet. */
    private fun plainTab(): Triple<SessionOrchestrator, Box, ClaudeSession> {
        storage.addServer(server)
        val o = orchestrator()
        val box = Box(mutableSetOf(OLD), CopyOnWriteArrayList())
        o.connectionRegistry.remoteExec = box
        o.connectionRegistry.execSessions = NoTransport
        val before = ClaudeSession(
            id = "t1", server = server, folder = "/work", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
            tmuxSessionName = OLD, connectionType = ConnectionType.SSH, status = SessionStatus.ACTIVE,
            claudeSessionId = "0f6c2a4e-1b2c-4d5e-8f90-123456789abc",
        ).also { tabs.addTab(it); sessions.upsert(SessionStorage.fromClaudeSession(it)) }
        o.favorites.importFromServer(server.id, setOf(OLD), 0)
        return Triple(o, box, before)
    }

    /**
     * kolo 5 W2 (adv B1): the check's own rename loses the race with the original, which lands between the check's
     * look and its rename: the check ends without a marker. That is no answer — never "not renamed": the rename stays
     * unknown, and the next connect settles it (the new name). D18: it was taken as not renamed, the record dropped,
     * and the next connect decided under the old name while tmux held only the new one.
     */
    @Test fun aCheckWithoutItsMarkerLeavesTheRenameUnknown() {
        val (o, box, _) = plainTab()
        box.rename = RenameMode.NO_LAND_IO
        box.check = CheckMode.NO_MARKER_RC1
        runBlocking { withTimeout(20_000) { o.renameTmuxSession("t1", OLD, NEW) } }
        assertEquals(setOf(NEW), box.live, "the original landed after all")
        box.check = CheckMode.ANSWER
        val connected = CopyOnWriteArrayList<String>()
        o.connectSeam = { _, s, _, _ -> connected += s.tmuxSessionName; true }
        runBlocking { withTimeout(30_000) { o.reconnectSession("t1") } }
        assertEquals(listOf(NEW), connected.toList(), "events=${box.events}")
    }

    /**
     * kolo 5 W3 (adv B3): the shell is lost while the rename is on its way (tmux renamed it, the answer is slow). The
     * reconnect's first attempt fires at once — the rename is already recorded as not known, so the attempt settles it
     * first (the check is idempotent) and attaches the new name. D18: no record yet, the attempt decided under the old
     * name: Rebuild, a second claude.
     */
    @Test fun aReconnectDuringARenameInFlightSettlesItFirst() {
        val (o, box, before) = plainTab()
        box.rename = RenameMode.LAND_SLOW_OK; box.slowMs = 3_000
        box.check = CheckMode.ANSWER
        val attached = CopyOnWriteArrayList<String>()
        o.reconnectShellSeam = { BudgetFixture.connectedManager(storage, FakeSession()) }
        o.tmuxCommandSeam = { s, _, _ -> attached += s.tmuxSessionName; true }
        runBlocking {
            withTimeout(60_000) {
                val r = async(Dispatchers.IO) { o.renameTmuxSession("t1", OLD, NEW) }
                delay(300)
                o.autoReconnect(before, {}, maxAttempts = 1)
                r.await()
            }
        }
        assertEquals(listOf(NEW), attached.toList(), "events=${box.events}")
        assertEquals(NEW, tabs.getTab("t1")!!.tmuxSessionName)
        assertEquals(setOf(NEW), box.live)
    }

    /**
     * kolo 5 W4 (adv B2): a second rename of the tab while the first is not known yet settles the first; with no
     * answer it is refused (said to the user) and the first record stays. D18: the second rename went out (O no longer
     * there) and overwrote the record — the check then found neither name, "not renamed", Rebuild of the old name.
     */
    @Test fun aSecondRenameWhileTheFirstIsUnknownSettlesItFirstOrIsRefused() {
        val (o, box, _) = unknownRename()
        box.renames.clear()
        val ok: Any = runBlocking { withTimeout(20_000) { o.renameTmuxSession("t1", OLD, THIRD) } }
        assertTrue(box.renames.none { it.endsWith(">$THIRD") }, "no second rename without the first settled: ${box.renames}")
        assertEquals("REFUSED_UNSETTLED", ok.toString(), "refused")
        assertEquals(OLD, tabs.getTab("t1")!!.tmuxSessionName)

        box.checkAnswers = true
        val connected = CopyOnWriteArrayList<String>()
        o.connectSeam = { _, s, _, _ -> connected += s.tmuxSessionName; true }
        runBlocking { withTimeout(30_000) { o.reconnectSession("t1") } }
        assertEquals(listOf(NEW), connected.toList(), "the first rename's record was kept: ${box.events}")

        // once settled, a rename goes out as usual (the settle runs first, and finds nothing to settle)
        box.rename = RenameMode.LAND_SLOW_OK; box.slowMs = 0
        val ok2: Any = runBlocking { withTimeout(20_000) { o.renameTmuxSession("t1", NEW, THIRD) } }
        assertEquals("DONE", ok2.toString())
        assertEquals(THIRD, tabs.getTab("t1")!!.tmuxSessionName)
    }

    /**
     * kolo 5 W6 (adv B7): the rename landed, its move of the ★ got no answer, and another device had meanwhile taken
     * the ★ off the old name (this device's copy is older). The redo is the server's conditional move (only a marked
     * old name moves), so the ★ the user took off elsewhere does not come back. D18: the redo was a blind add.
     */
    @Test fun anUnansweredMoveIsRedoneAsAConditionalMove() {
        val (o, box, _) = plainTab()
        box.favs.clear() // another device took the ★ off; this device still holds {OLD}
        box.rename = RenameMode.LAND_NO_MOVE_ACK
        runBlocking { withTimeout(20_000) { o.renameTmuxSession("t1", OLD, NEW) } }
        assertEquals(NEW, tabs.getTab("t1")!!.tmuxSessionName, "the rename itself is proven")
        val deadline = System.currentTimeMillis() + 10_000
        while ((box.favOps.isEmpty() || o.favorites.writing(server.id)) && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(listOf("move $OLD>$NEW"), box.favOps.toList())
        assertEquals(emptySet(), synchronized(box.favs) { box.favs.toSet() }, "no ★ back that was taken off elsewhere")
        assertTrue(!o.favorites.isPriority(server.id, NEW) && !o.favorites.isPriority(server.id, OLD))
    }

    private companion object {
        const val OLD = "claude-box-old"
        const val NEW = "claude-box-new"
        const val THIRD = "claude-box-third"
    }
}
