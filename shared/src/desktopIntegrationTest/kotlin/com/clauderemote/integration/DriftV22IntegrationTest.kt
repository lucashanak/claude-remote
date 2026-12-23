package com.clauderemote.integration

import com.clauderemote.integration.DriftWorld.Companion.rows
import com.clauderemote.integration.DriftWorld.Companion.str
import com.clauderemote.integration.DriftWorld.Companion.world
import com.clauderemote.model.TmuxNameParser
import com.clauderemote.session.service.SessionPersistenceService
import org.junit.Test
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Drift v22 (F5h) end to end: a session the user moved to the default login loses its account in the manifest, so a
 * reboot starts it on the default login (2026-12-23: seven sessions came back on their old account), and nothing
 * uncertain ever clears one. Worlds and ticks as in `DriftV20IntegrationTest`; what counts as certain, case by case,
 * is in `DriftV22Test`.
 */
class DriftV22IntegrationTest {
    private val pfx = TmuxNameParser.DEFAULT_PREFIX
    private val yolo = listOf("--dangerously-skip-permissions")

    private fun DriftWorld.entry(name: String, acct: String?, extra: String = ""): String =
        """{"id":"id-$name","serverId":"srv","folder":"${File(home, "w/$name").absolutePath}","mode":"YOLO","model":"DEFAULT","tmuxSessionName":"$name","connectionType":"SSH","alias":"","claudeSessionId":null,"createdAt":1,"accountSlug":${acct?.let { "\"$it\"" }}$extra}"""

    private fun DriftWorld.manifest(vararg entries: String) = write("sessions.restore.json", "[" + entries.joinToString(",") + "]")
    private fun DriftWorld.acctEnv(slug: String) = mapOf("CLAUDE_CONFIG_DIR" to File(cr, "accounts/$slug").absolutePath)

    /** name → account of [file]; every row must carry the key (null = the default login) and no `acctKnown`. */
    private fun DriftWorld.accounts(file: String = "sessions.restore.json"): Map<String, String?> = rows(read(file)).associate {
        assertTrue("accountSlug" in it && "acctKnown" !in it, "$file: $it")
        it.str("tmuxSessionName")!! to it.str("accountSlug")
    }

    /**
     * The incident, with its neighbours: `moved` runs on the default login while the manifest still says `old`. v21 kept
     * `old` in both files (the first half); v22 writes null into both. Another account is followed, and a pane without
     * claude, a claude with a config dir of its own (claude-local), a one-shot `claude -p` and a command (`claude auth
     * login`) keep what the manifest had; `zmoved`, read right after those two, is moved like the first.
     * Later ticks change nothing, and after a reboot restore.sh starts `moved` without CLAUDE_CONFIG_DIR, with jq and without.
     */
    @Test fun aSessionMovedToTheDefaultLoginLosesItsAccountAndNothingElseDoes() = world {
        installGoldenV21(pfx)
        live("claude-server-moved", claude = yolo)
        live("claude-server-switched", claude = yolo, env = acctEnv("new"))
        live("claude-server-shell")
        live("claude-server-local", claude = yolo, env = mapOf("CLAUDE_CONFIG_DIR" to File(home, "claude-local/cc-config").absolutePath))
        live("claude-server-oneshot", claude = listOf("-p", "x"))
        live("claude-server-util", claude = listOf("auth", "login"))
        live("claude-server-zmoved", claude = yolo)
        live("claude-server-default", claude = yolo)
        val old = listOf("moved", "switched", "shell", "local", "oneshot", "util", "zmoved").map { "claude-server-$it" }
        manifest(*(old.map { entry(it, "old") } + entry("claude-server-default", null)).toTypedArray())
        repeat(2) { tick() }
        assertEquals("old", accounts()["claude-server-moved"], "v21 has the fault this test is about")

        installCurrent(pfx)
        live("claude-server-adopted", claude = yolo)
        tick()
        val want = mapOf("claude-server-moved" to null, "claude-server-switched" to "new", "claude-server-shell" to "old", "claude-server-local" to "old",
            "claude-server-oneshot" to "old", "claude-server-util" to "old", "claude-server-zmoved" to null, "claude-server-default" to null, "claude-server-adopted" to null)
        assertEquals(want, accounts(), read("drift.log"))
        assertEquals(want, accounts("sessions.json"))
        assertFalse("acctKnown" in read("manifests/highwater.json"))
        val manifest = read("sessions.restore.json")
        val log = read("drift.log")
        // a push of a device that still holds the old account, and the app's own null, both end as the process says
        write("sessions.json", manifest.replaceFirst("\"accountSlug\": null", "\"accountSlug\": \"old\""))
        repeat(2) { tick() }
        assertEquals(manifest, read("sessions.restore.json"), "a tick without a change rewrote the manifest")
        assertEquals(manifest, read("sessions.json"))
        assertEquals(log, read("drift.log"), "a tick without a change logged")
        assertEquals(emptyList(), launches())

        // the reboot: with jq, then without it (the line parser reads the app-facing file)
        fun restored(run: String): Map<String, String> {
            sessions().forEach { fixture.tmux("kill-session", "-t", "=$it") }
            File(home, "launches.log").delete()
            val r = session.execCapture(run, timeoutMs = 60_000)
            assertEquals(0, r.exit, r.out)
            waitUntil(20_000, "nine sessions started: ${launches()}\n${read("restore.log")}") { launches().size == 9 }
            return launches().associate { l -> l.split("|").let { File(it[0]).name to it[1] } }
        }
        val dirs = want.mapValues { (_, slug) -> if (slug == null) "" else File(cr, "accounts/$slug").absolutePath }
        assertEquals(dirs, restored("bash \"\$HOME/.claude-remote/restore.sh\""), "with jq")
        assertEquals(dirs, restored("bash -c 'command() { [ \"\$*\" = \"-v jq\" ] && return 1; builtin command \"\$@\"; }; . \"\$HOME/.claude-remote/restore.sh\"'"), "without jq")
        assertContains(read("restore.log"), "jq not installed")
    }

    /**
     * A switch in the app, seen by ticks at each moment: the pane without claude between the two processes keeps the
     * account, the new process decides, in both directions; claude started by a shell in the pane is found the same.
     */
    @Test fun aSwitchIsFollowedInBothDirectionsAndAGapClearsNothing() = world {
        installCurrent(pfx)
        val n = "claude-server-s"
        live(n, claude = yolo, env = acctEnv("a"))
        manifest(entry(n, "a"), entry("claude-server-other", "b"))
        live("claude-server-other", claude = yolo, env = acctEnv("b"))
        fun respawn(cmd: String, claude: Boolean) {
            val before = fixture.tmux("list-panes", "-t", "=$n:", "-F", "#{pane_pid}").out
            fixture.tmux("respawn-pane", "-k", "-t", "=$n:", cmd)
            waitUntil(10_000, "respawned: $cmd") {
                fixture.tmux("list-panes", "-t", "=$n:", "-F", "#{pane_pid}").out != before && (claudePid(n) != null) == claude
            }
            tick()
            assertEquals("b", accounts()["claude-server-other"], "the neighbour")
        }
        val bin = File(home, "cbin/claude").absolutePath
        tick()
        assertEquals("a", accounts()[n])
        respawn("sleep 86400", claude = false)
        assertEquals("a", accounts()[n], "no claude in the pane")
        respawn("bash -c '$bin --dangerously-skip-permissions; exec sleep 86400'", claude = true)
        assertEquals(null, accounts()[n], "moved to the default login")
        respawn("sleep 86400", claude = false)
        assertEquals(null, accounts()[n])
        respawn("bash -c 'CLAUDE_CONFIG_DIR=${acctEnv("a").values.single()} $bin --dangerously-skip-permissions; exec sleep 86400'", claude = true)
        assertEquals("a", accounts()[n], "and back")
        assertEquals(emptyList(), launches())
    }

    /**
     * P4: a second window whose claude runs on another account. Whichever window is active, the manifest keeps the account
     * it had, null included; with the other claude gone the session's own one decides again.
     */
    @Test fun aSecondWindowOnAnotherAccountChangesNothing() = world {
        installCurrent(pfx)
        val bin = File(home, "cbin/claude").absolutePath
        live("claude-server-a", claude = yolo, env = acctEnv("a"))
        live("claude-server-d", claude = yolo)
        live("claude-server-same", claude = yolo)
        manifest(entry("claude-server-a", "a"), entry("claude-server-d", null), entry("claude-server-same", "old"))
        fun window(n: String, vararg cmd: String) = assertEquals(0, fixture.tmux("new-window", "-t", "=$n:", *cmd).exit)
        window("claude-server-a", bin, *yolo.toTypedArray())
        window("claude-server-d", "env", "CLAUDE_CONFIG_DIR=${acctEnv("b").values.single()}", bin, *yolo.toTypedArray())
        window("claude-server-same", bin, *yolo.toTypedArray())
        for (n in listOf("a", "d", "same")) waitUntil(10_000, "claude in the second window of $n") { claudePid("claude-server-$n") != null }
        val want = mapOf("claude-server-a" to "a", "claude-server-d" to null, "claude-server-same" to null)
        tick()
        assertEquals(want, accounts(), "the second window active")
        for (n in listOf("a", "d")) assertEquals(0, fixture.tmux("last-window", "-t", "=claude-server-$n:").exit)
        write("sessions.restore.json", read("sessions.restore.json").replaceFirst("\"accountSlug\": \"a\"", "\"accountSlug\": \"old\""))
        tick()
        assertEquals(want + ("claude-server-a" to "old"), accounts(), "the first window active")
        assertEquals(0, fixture.tmux("kill-window", "-t", "=claude-server-a:{last}").exit)
        tick()
        assertEquals(want, accounts(), "one claude left: it decides")
        assertEquals(emptyList(), launches())
    }

    /** The primary manifest cut in half: the tick goes on from `.bak`, whose old account the running claude clears; the rest is kept. */
    @Test fun aCutManifestFallsBackToTheBackupAndStillFollowsTheProcess() = world {
        installCurrent(pfx)
        live("claude-server-moved", claude = yolo)
        live("claude-server-shell")
        val whole = "[" + entry("claude-server-moved", "old") + "," + entry("claude-server-shell", "old", ",\"acctKnown\":true") + "]"
        write("sessions.restore.json.bak", whole)
        write("sessions.restore.json", whole.take(whole.length / 2))
        repeat(2) { tick() }
        assertEquals(mapOf("claude-server-moved" to null, "claude-server-shell" to "old"), accounts(), read("drift.log"))
        assertEquals(accounts(), accounts("sessions.json"))
    }

    /**
     * A box with another name: a session proven by the app's flag is followed like any; one known only by the app's entry
     * is taken as the app wrote it, as before v22 — its account, and never its null, even if the file says `acctKnown`.
     */
    @Test fun onABoxWithPrefixesTheAppsEntryNeverClearsAnAccount() = world {
        installCurrent(TmuxNameParser.prefixFor("box"))
        live("claude-box-moved", claude = yolo)
        live("claude-box-entry")
        live("claude-box-slug")
        live("claude-box-new")
        manifest(entry("claude-box-moved", "old"), entry("claude-box-entry", "old"), entry("claude-box-slug", "old"))
        write("sessions.json", "[" + listOf(entry("claude-box-moved", "old"), entry("claude-box-entry", null, ",\"acctKnown\":true"),
            entry("claude-box-slug", "new"), entry("claude-box-new", null, ",\"acctKnown\":true")).joinToString(",") + "]")
        tick()
        assertEquals(mapOf("claude-box-moved" to null, "claude-box-entry" to "old", "claude-box-slug" to "new", "claude-box-new" to null), accounts(), read("drift.log"))
        assertEquals(accounts(), accounts("sessions.json"))
    }

    private val scripts = listOf("restore.sh" to "RESTORE_EOF", "drift.sh" to "DRIFT_EOF", "tmux-sockheal.sh" to "SOCKHEAL_EOF")

    /**
     * The step on the live box, v21 → v22, and the way back: the three scripts rewritten, the units stay, the v21
     * restore.sh and drift.sh kept as `.v21` byte for byte, a v21 client after it rewrites nothing, and ticks over the
     * state v21 left change nothing. The two copies moved back run over what v22 wrote (a cleared account included)
     * without rewriting it, and the next install is v22 again with the same copies.
     */
    @Test fun theStepFromV21KeepsTheV21ScriptsAndTheWayBackWorks() = world {
        installGoldenV21(pfx)
        live("claude-server-a", claude = yolo, env = acctEnv("a"))
        live("claude-server-b", claude = yolo)
        live("claude-server-c")
        manifest(entry("claude-server-a", "a"), entry("claude-server-b", null), entry("claude-server-c", "c"))
        repeat(2) { tick() }
        val sf = read("sessions.restore.json")
        val panes = panes()
        val logBefore = read("install.log").length
        val out = installCurrent(pfx)
        for (tag in listOf("RESTORE_SCRIPT_INSTALLED", "DRIFT_SCRIPT_INSTALLED", "SOCKHEAL_SCRIPT_INSTALLED", "RESTORE_UNIT_PRESENT")) assertTrue(tag in out.lines(), "$tag:\n$out")
        assertFalse("DRIFT_TIMER_INSTALLED" in out || "RESTORE_UNIT_INSTALLED" in out, "the units stay: no daemon-reload\n$out")
        val log = read("install.log").substring(logBefore)
        val compat21 = "# marker-compat (do NOT remove): " + (6..21).joinToString(" ") { "claude-remote-restore-v$it" }
        for ((name, _) in scripts) assertContains(log, "$name missing claude-remote-restore-v22 — rewriting; prior marker line: $compat21\n")
        for ((name, eof) in scripts.take(2)) {
            assertEquals(Goldens.heredoc(Goldens.v21, eof), read("$name.v21"), "$name.v21 is the v21 script")
            assertContains(log, "install: the v21 $name kept as $name.v21 (rollback)")
        }
        assertEquals(setOf("restore.sh.v21", "drift.sh.v21"), cr.list()!!.filter { ".sh.v" in it }.toSet(), "no older copy, none of tmux-sockheal.sh")
        val now = scripts.map { read(it.first) }
        assertEquals(scripts.map { Goldens.heredoc(SessionPersistenceService.INSTALL_RESTORE_COMMAND, it.second) }, now)
        val o = installGoldenV21(pfx)
        assertTrue("RESTORE_SCRIPT_PRESENT" in o.lines() && o.lines().none { it.endsWith("_SCRIPT_INSTALLED") }, "a v21 client rewrote v22:\n$o")
        assertEquals(now, scripts.map { read(it.first) })
        repeat(2) { tick() }
        assertEquals(sf, read("sessions.restore.json"), "v22 rewrote the manifest v21 left")

        write("sessions.restore.json", sf.replaceFirst("\"accountSlug\": null", "\"accountSlug\": \"old\""))
        tick()
        assertEquals(sf, read("sessions.restore.json"), "v22 cleared the account of claude-server-b")
        for ((name, _) in scripts.take(2)) assertTrue(File(cr, "$name.v21").renameTo(File(cr, name)))
        repeat(2) { tick() }
        assertEquals(sf, read("sessions.restore.json"), "v21 rewrote the manifest v22 left")
        installCurrent(pfx)
        assertEquals(now, scripts.map { read(it.first) }, "v22 again")
        for ((name, eof) in scripts.take(2)) assertEquals(Goldens.heredoc(Goldens.v21, eof), read("$name.v21"), "the copy again")
        tick()
        assertEquals(sf, read("sessions.restore.json"))
        assertEquals(panes, panes(), "a session was restarted")
        assertEquals(emptyList(), launches())
        assertTrue(cr.list()!!.none { ".tmp." in it }, "temp files left")
    }
}
