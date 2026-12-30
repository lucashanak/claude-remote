package com.clauderemote.integration

import com.clauderemote.connection.TmuxManager
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.TmuxNameParser
import com.clauderemote.session.ClaudeConfig
import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.ClosedRecord
import com.clauderemote.session.service.ManifestCommands
import com.clauderemote.session.service.SessionOpsScript
import com.clauderemote.session.service.SessionRestore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * tmux expands the name of `new-session -s` and the new name of `rename-session` as a format. Every command
 * of the app that creates or renames a session is run here against a real tmux (the fixture's private socket): the
 * session must hold exactly the name asked for, be found by it, and nothing may run.
 */
class TmuxNameFormatIntegrationTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(240)

    private lateinit var f: SshdFixture
    private val sid = "11111111-2222-3333-4444-555555555555"

    /** What a name's `#(…)` creates when tmux runs it: next to the fixture's home (a name holds no `.`, the path does). */
    private val ran: File get() = File(f.home.absolutePath + "-ran")

    /** Ends of a name: no blank and no `.` / `:`, which `cr-session` refuses in a new name (as it does the formats of [TmuxNameParser.newName]). */
    private val tails = listOf(
        "x#(touch\${IFS}\$HOME-ran)", "x#{pid}", "x#S-#H", "C#", "C#-yolo", "a#b", "a##b", "a###b", "a#,b#}c",
        "a#[b", "a##[b", "a###[b", "#[#(touch\${IFS}\$HOME-ran)##[#", "##{pid}", "it's#(id)", "plain",
    )

    private fun names(prefix: String) = tails.map { "claude-server-$prefix-$it" }

    @Before fun boot() {
        SshdFixture.unsupportedReason?.let { error("integration environment incomplete — $it") }
        f = SshdFixture.start()
        f.startTmuxServer()
    }

    @After fun shutdown() { if (::f.isInitialized) f.close() }

    private fun sh(cmd: String) = f.run("bash", "-c", cmd, path = f.sandboxPath)

    /** Runs [cmd] and expects one new session, [name] to the letter, and an exact target that finds it. */
    private fun creates(name: String, cmd: String) {
        val before = f.tmuxSessions().toSet()
        val r = sh(cmd)
        assertEquals(setOf(name), f.tmuxSessions().toSet() - before, "exit ${r.exit}: ${r.out}")
        assertEquals(0, f.tmux("has-session", "-t", "=$name").exit, name)
        nothingRan(name)
    }

    private fun nothingRan(name: String) {
        Thread.sleep(50)
        assertFalse(ran.exists(), "tmux ran the command in the name $name")
    }

    @Test fun aFreshSessionHoldsItsNameToTheLetter() {
        for (n in names("new")) {
            creates(n, ClaudeConfig.buildFreshCreateCommand(n, "~", ClaudeMode.NORMAL, ClaudeModel.DEFAULT, sid, nonce = "abc"))
        }
    }

    @Test fun theLoginPaneHoldsItsNameToTheLetter() {
        for (n in names("login")) creates(n, ClaudeConfig.buildTmuxLoginCommand(n, "acct"))
    }

    private fun renames(prefix: String, command: (String, String) -> String) {
        for ((i, n) in names(prefix).withIndex()) {
            // the old name is a target, which tmux does not expand: it goes as it is, also with a format in it
            val old = "claude-server-$prefix-old$i#{pid}"
            f.tmux("new-session", "-d", "-s", TmuxNameParser.formatLiteral(old), "sleep", "86400")
            assertTrue(old in f.tmuxSessions(), "fixture: $old in ${f.tmuxSessions()}")
            val r = sh(command(old, n))
            assertTrue(ManifestCommands.renameLanded(r.out), "$n: ${r.out}")
            val now = f.tmuxSessions()
            assertTrue(n in now && old !in now, "$old is to be $n: $now")
            nothingRan(n)
        }
    }

    @Test fun aRenamedSessionHoldsItsNameToTheLetter() = renames("ren", ManifestCommands::renameSession)

    @Test fun aRenameTheCheckCompletesHoldsItsNameToTheLetter() = renames("chk", ManifestCommands::renameCheck)

    /**
     * restore.sh gives tmux the name as it is, without [TmuxNameParser.formatLiteral]: every name the app makes up (the
     * table of `TmuxNewNamesTest`: each ASCII character after a `#`, runs, a `#` at a cut) must come through unchanged.
     * Rows with a backslash are left out: tmux writes that one double itself, with or without a `#`.
     */
    @Test fun aNewNameGivenToTmuxAsItIsStaysTheSame() {
        val rel = "src/desktopTest/resources/golden/tmux-new-names.tsv"
        val names = listOf(File(rel), File("shared/$rel")).first { it.isFile }.readLines()
            .filter { !it.startsWith("//") }.map { it.substringAfterLast('\t') }.filter { '\\' !in it }.distinct()
        assertTrue(names.size > 80, "${names.size} names")
        val wrong = names.filter { n ->
            f.tmux("new-session", "-d", "-s", n, "sleep", "86400")
            val there = n in f.tmuxSessions()
            f.tmux("kill-session", "-t", "=$n")
            !there
        }
        assertEquals(emptyList(), wrong)
    }

    /** What a rename leaves in the files is the new name to the letter: its ★, its own tombstones gone, the old one's set. */
    @Test fun aRenameMovesTheStarAndTheTombstonesOfANameWithAHash() {
        val cr = File(f.home, ".claude-remote").apply { mkdirs() }
        for ((i, command) in listOf(ManifestCommands::renameSession, ManifestCommands::renameCheck).withIndex()) {
            val old = "claude-server-star$i"
            val new = "claude-server-star$i--C#"
            f.tmux("new-session", "-d", "-s", old, "sleep", "86400")
            File(cr, "favorites").writeText("$old\n")
            File(cr, "forgotten").writeText("$new\n")
            val marker = File(cr, "forgotten.d/$new").apply { parentFile.mkdirs(); writeText("") }
            val r = sh(command(old, new))
            assertTrue(ManifestCommands.renameLanded(r.out), r.out)
            assertTrue(new in f.tmuxSessions(), "${f.tmuxSessions()}")
            assertEquals(listOf(new), File(cr, "favorites").readLines(), "the star")
            assertEquals(listOf(old), File(cr, "forgotten").readLines(), "tombstones")
            assertFalse(marker.exists(), "the new name's durable tombstone")
        }
    }

    @Test fun aRestoredSessionHoldsItsNameToTheLetter() {
        // the restore checks only that a login is there; the content is never read
        File(f.home, ".claude").mkdirs(); File(f.home, ".claude/.credentials.json").writeText("{}")
        for (n in names("rst")) {
            val rec = ClosedRecord(
                1, "2026-11-06T17:20:03Z", n, sid, null, null, f.home.absolutePath, f.home.absolutePath, null,
                "DEFAULT", "NORMAL", emptyList(), null, null, null, null, "app:t", true, null,
            )
            creates(n, SessionRestore.restoreCommand(rec, freshSessionId = java.util.UUID.randomUUID().toString(), waitS = 0))
        }
    }

    @Test fun crSessionOpensASessionOfTheNameToTheLetterOrRefusesACommand() {
        sh(SessionOpsScript.INSTALL_COMMAND)
        for (n in names("ops")) {
            val open = "\"\$HOME/.claude-remote/bin/cr-session\" open --name ${ManifestCommands.sq(n)} --folder ${ManifestCommands.sq(f.home.absolutePath)} --wait 0"
            if (TmuxNameParser.newName(n) != n) {
                val before = f.tmuxSessions()
                assertEquals("INVALID name", sh(open).out.trim(), n)
                assertEquals(before, f.tmuxSessions(), "nothing opened for $n")
                nothingRan(n)
            } else creates(n, open)
        }
    }

    /** A folder with a format in its name, then such an alias, through the app's own name builder. */
    @Test fun aFolderOrAnAliasThatIsAFormatRunsNothing() {
        for (format in listOf("p#(touch\${IFS}\$HOME-ran)", "p#{pid}")) {
            val dir = File(f.home, format).apply { mkdirs() }
            val name = TmuxNameParser.build("server", dir.absolutePath, isYolo = true)
            assertEquals(TmuxNameParser.newName(name), name, "the app makes up no name with a format")
            creates(name, ClaudeConfig.buildFreshCreateCommand(name, dir.absolutePath, ClaudeMode.YOLO, ClaudeModel.DEFAULT, sid, nonce = "abc"))
            for (rename in listOf(ManifestCommands::renameSession, ManifestCommands::renameCheck)) {
                val old = f.tmuxSessions().single { it.startsWith("claude-server-") }
                val new = TmuxNameParser.build("server", dir.absolutePath, isYolo = true, alias = format + rename.name)
                val r = sh(rename(old, new))
                assertTrue(ManifestCommands.renameLanded(r.out), "$new: ${r.out}")
                assertEquals(listOf(new), f.tmuxSessions().filter { it.startsWith("claude-server-") })
                nothingRan(new)
            }
            f.tmux("kill-session", "-t", "=" + f.tmuxSessions().single { it.startsWith("claude-server-") })
        }
    }

    /** Runs [cmd] on a terminal of its own until a client is attached to [name], then lets the terminal go. */
    private fun attaches(name: String, cmd: String) {
        val before = f.tmuxSessions().toSet()
        val term = Thread { f.run("script", "-qec", "TERM=xterm timeout 20 bash -c ${ManifestCommands.sq(cmd)}", "/dev/null", path = f.sandboxPath) }
        term.start()
        waitUntil(15_000, "a client on $name") { f.tmux("list-clients", "-F", "#{session_name}").out.trim() == name }
        assertEquals(before, f.tmuxSessions().toSet(), "attached, no second session")
        f.tmux("detach-client", "-s", "=$name")
        term.join(25_000)
        assertFalse(term.isAlive, "the terminal ended")
        nothingRan(name)
    }

    /**
     * Sessions that live today: made by a `new-session -s` without the escape, under a name tmux kept as it was. The app's
     * attach, `new-session -A` (TmuxManager), its check and its close still find them.
     */
    @Test fun aLiveSessionWithAHashIsStillFoundAttachedAndClosed() {
        val o = SessionOrchestrator(ServerStorage(InMemoryKeyValueStore()), TabManager(), SessionStorage(InMemoryKeyValueStore()))
        try {
            for (n in listOf("claude-server-C#-yolo", "claude-server-a#b", "claude-server-a#[b", "claude-server-x#(touch\${IFS}\$HOME-ran)", "claude-server-x#{pid}")) {
                // the last two only somebody outside the app can have made: with the escape
                f.tmux("new-session", "-d", "-s", if ("#(" in n || "#{" in n) TmuxNameParser.formatLiteral(n) else n, "sleep", "86400")
                assertTrue(n in f.tmuxSessions(), "fixture: tmux kept $n: ${f.tmuxSessions()}")
                assertEquals(0, sh("tmux has-session -t ${ManifestCommands.sq("=$n")}").exit)
                attaches(n, o.buildAttachCommand(n))
                attaches(n, TmuxManager.buildAttachCommand(n))
                val r = sh(ManifestCommands.closeCommand(n, durable = false, by = "app:t"))
                assertEquals(0, ManifestCommands.closeKillStatus(r.out), r.out)
                assertFalse(n in f.tmuxSessions(), "$n is closed")
            }
        } finally { o.shutdownForTest() }
    }

    /** `-A -s` with a format in the name: attaches the session of that name, and creates it to the letter when there is none. */
    @Test fun newSessionAttachOrCreateTakesTheNameToTheLetter() {
        for (n in names("att")) {
            f.tmux("new-session", "-d", "-s", TmuxNameParser.formatLiteral(n), "sleep", "86400")
            attaches(n, TmuxManager.buildAttachCommand(n))
            f.tmux("kill-session", "-t", "=$n")
            f.run("script", "-qec", "TERM=xterm timeout 1 bash -c ${ManifestCommands.sq(TmuxManager.buildAttachCommand(n))}", "/dev/null", path = f.sandboxPath)
            assertTrue(n in f.tmuxSessions(), "created: $n in ${f.tmuxSessions()}")
            nothingRan(n)
        }
    }
}
