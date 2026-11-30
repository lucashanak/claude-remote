package com.clauderemote.session.service

import com.clauderemote.testsupport.safeDeleteTree
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Regression guard for [ManifestCommands]: the remote shell one-liners that
 * maintain `sessions.json` and the close tombstones. Same rationale as
 * RestoreScriptSyntaxTest — these strings are exec'd over SSH with their output
 * discarded, so a shell typo ships to production servers and fails SILENTLY:
 * the manifest stops being pushed, or a close stops propagating, with nothing
 * in the app to show for it.
 *
 * Beyond `bash -n`, the tombstone/probe/clear trio is also EXECUTED against a
 * temp `$HOME` here — they are the mechanism that decides whether a session
 * closed on one device stays closed on the others, and the round-trip
 * (write → probe → clear → probe) is exactly what the multi-device bug broke.
 *
 * Lives in `desktopTest` because it shells out to bash; an Android unit test
 * has no usable bash.
 */
class ManifestCommandSyntaxTest {

    private fun bashAvailable(): Boolean = try {
        ProcessBuilder("bash", "-c", "exit 0").start().waitFor() == 0
    } catch (_: Exception) {
        false
    }

    private fun flockAvailable(): Boolean = try {
        ProcessBuilder("bash", "-c", "command -v flock >/dev/null").start().waitFor() == 0
    } catch (_: Exception) {
        false
    }

    private fun assertBashSyntaxValid(command: String, label: String) {
        val tmp = File.createTempFile("manifest-cmd", ".sh")
        tmp.deleteOnExit()
        try {
            tmp.writeText(command)
            val proc = ProcessBuilder("bash", "-n", tmp.absolutePath).start()
            val stderr = proc.errorStream.bufferedReader().readText()
            val exit = proc.waitFor()
            if (exit != 0) fail("`bash -n` failed for $label (exit=$exit):\n$stderr\n--- command ---\n$command")
        } finally {
            tmp.delete()
        }
    }

    /** Run [command] with HOME pointed at [home]; returns stdout. */
    private fun run(command: String, home: File): String {
        val pb = ProcessBuilder("bash", "-c", command)
        pb.environment()["HOME"] = home.absolutePath
        pb.redirectErrorStream(false)
        val proc = pb.start()
        val out = proc.inputStream.bufferedReader().readText()
        proc.waitFor()
        return out
    }

    private fun tombstoned(out: String): Boolean =
        SessionPersistenceService.parseCloseState(out, NAME, json)?.tombstoned
            ?: fail("closeState produced no verdict line:\n$out")

    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; coerceInputValues = true }

    /** A name with a quote and a space — both legal in tmux, both shell hazards. */
    private companion object {
        const val NAME = "claude-server-my proj's tab"
    }

    // ---- syntax ------------------------------------------------------------

    @Test
    fun everyCommand_passesBashSyntaxCheck() {
        if (!bashAvailable()) {
            println("bash not on PATH — skipping everyCommand_passesBashSyntaxCheck")
            return
        }
        val commands = listOf(
            "tombstone(durable)" to ManifestCommands.tombstone(NAME, durable = true),
            "tombstone(transient)" to ManifestCommands.tombstone(NAME, durable = false),
            "closeState" to ManifestCommands.closeState(NAME),
            "clearTombstone" to ManifestCommands.clearTombstone(NAME),
            "pushMerge" to ManifestCommands.pushMerge("server-1", 1234),
            "serverSnapshot" to ManifestCommands.serverSnapshot(),
            "reconcileAll(tricky names)" to ManifestCommands.reconcileAll(listOf(NAME, "claude-server-čeština", "claude-server-a", "claude-server-ab")),
            "reconcileAll(no names)" to ManifestCommands.reconcileAll(emptyList()),
            "uuidProbe" to ManifestCommands.uuidProbe(NAME),
            "renameSession" to ManifestCommands.renameSession(NAME, "new name's"),
            "favoriteWrite(add)" to ManifestCommands.favoriteWrite(NAME, add = true),
            "favoriteWrite(remove)" to ManifestCommands.favoriteWrite(NAME, add = false),
        )
        for ((label, command) in commands) assertBashSyntaxValid(command, label)
    }

    /**
     * The tmux name is user-supplied (ConnectScreen lets the user type one), so
     * every command must carry it single-quoted — an unquoted name with a space
     * silently tombstones the WRONG thing, and one with a quote breaks the
     * command outright.
     */
    @Test
    fun tmuxNameIsAlwaysSingleQuoted() {
        val quoted = ManifestCommands.sq(NAME)
        assertEquals("'claude-server-my proj'\\''s tab'", quoted)
        for (command in listOf(
            ManifestCommands.tombstone(NAME, durable = true),
            ManifestCommands.closeState(NAME),
            ManifestCommands.clearTombstone(NAME),
        )) {
            assertTrue(command.contains("N=$quoted"), "name not passed single-quoted in: $command")
        }
    }

    /** Every name of a reconcile round travels single-quoted, one argument each; prefix collisions are the shell's `grep -x` job. */
    @Test
    fun reconcileAllCarriesEveryNameSingleQuotedAndMatchesWholeNames() {
        val names = listOf(NAME, "claude-server-čeština", "claude-server-a", "claude-server-ab")
        val cmd = ManifestCommands.reconcileAll(names)
        assertTrue(cmd.contains("NAMES=\$(printf '%s\\n' ${names.joinToString(" ") { ManifestCommands.sq(it) }})"), cmd)
        assertTrue(cmd.contains("grep -qxF -- \"\$n\""), "names must match whole lines, fixed strings")
        assertTrue(ManifestCommands.reconcileAll(emptyList()).contains("printf '%s\\n' ''"))
        // every section announces its own completion and status
        for (section in listOf("snap", "tmux", "panes", "ps", "claude", "fav")) {
            assertTrue(cmd.contains("__END_${section}__ rc="), "section $section lacks its END line")
        }
        // ONE process table and ONE pane listing per round
        assertEquals(1, Regex("list-panes -a").findAll(cmd).count())
        assertEquals(1, Regex("ps -eo").findAll(cmd).count(), "ONE ps; the claude section reads its output")
    }

    @Test
    fun renameSessionTargetsTheExactNameAndQuotesTheNewOne() {
        // davka-fav B: the priority move follows in the same exec, after tmux and only when tmux renamed it
        val cmd = ManifestCommands.renameSession("a'b", "c d")
        // kolo 6 X3: inside the hold of sessions.lock, so the names come first and tmux after the lock
        assertTrue(cmd.startsWith("O='a'\\''b'; N='c d'\n"), cmd)
        // kolo 7 Z1: rename-session without a timeout (only has-session has one)
        assertTrue(cmd.contains("\n  tmux rename-session -t '=a'\\''b' 'c d' || exit \$?\n"), cmd)
        assertTrue(cmd.endsWith("\nexit 0"), "the rename's status is tmux's, whatever the move did: $cmd")
    }

    /** A name that would escape `forgotten.d/` never becomes a marker file. */
    @Test
    fun markerIsSkippedForNamesThatCannotBeFilenames() {
        assertTrue(ManifestCommands.isMarkerSafe("claude-server-ok"))
        assertTrue(!ManifestCommands.isMarkerSafe("a/b"))
        assertTrue(!ManifestCommands.isMarkerSafe("a\nb"))
        val cmd = ManifestCommands.tombstone("a/b", durable = true)
        assertTrue(!cmd.contains("forgotten.d"), "a slashed name must not be written as a marker file: $cmd")
        assertTrue(cmd.contains("forgotten"), "the transient tombstone must still be written: $cmd")
    }

    // ---- behaviour ---------------------------------------------------------

    /**
     * The close→probe round-trip other devices depend on: after a durable
     * close, the probe says tombstoned; after the user relaunches that same
     * tmux name, it does not (otherwise a reused name would stay poisoned and
     * the new session would be force-forgotten on every reconnect).
     */
    @Test
    fun tombstoneIsVisibleToTheProbeAndClearedByARelaunch() {
        if (!bashAvailable() || !flockAvailable()) {
            println("bash/flock unavailable — skipping tombstoneIsVisibleToTheProbeAndClearedByARelaunch")
            return
        }
        val home = File.createTempFile("manifest-home", "").apply { delete(); mkdirs() }
        try {
            assertTrue(!tombstoned(run(ManifestCommands.closeState(NAME), home)), "clean server must report no tombstone")

            run(ManifestCommands.tombstone(NAME, durable = true), home)
            assertTrue(tombstoned(run(ManifestCommands.closeState(NAME), home)), "a recorded close must be visible to peers")

            run(ManifestCommands.clearTombstone(NAME), home)
            assertTrue(!tombstoned(run(ManifestCommands.closeState(NAME), home)), "relaunching the name must un-poison it")
        } finally {
            safeDeleteTree(home)
        }
    }

    /**
     * A DURABLE tombstone must survive the drift daemon self-cleaning the
     * transient `forgotten` file (it does so within ~60 s of the close) —
     * that's the whole point: a device that was asleep during the close still
     * learns about it when it wakes up.
     */
    @Test
    fun durableTombstoneOutlivesTheTransientFile() {
        if (!bashAvailable() || !flockAvailable()) {
            println("bash/flock unavailable — skipping durableTombstoneOutlivesTheTransientFile")
            return
        }
        val home = File.createTempFile("manifest-home", "").apply { delete(); mkdirs() }
        try {
            run(ManifestCommands.tombstone(NAME, durable = true), home)
            // Simulate drift's tombstone self-clean.
            File(home, ".claude-remote/forgotten").writeText("")
            assertTrue(
                tombstoned(run(ManifestCommands.closeState(NAME), home)),
                "durable marker must still answer after drift cleaned the transient tombstone",
            )

            // A transient-only close (the remote-scan prune's guess, not a user
            // close) must NOT survive it — a wrong guess may not durably kill a
            // session on every device.
            val other = "claude-server-pruned"
            run(ManifestCommands.tombstone(other, durable = false), home)
            File(home, ".claude-remote/forgotten").writeText("")
            val out = run(ManifestCommands.closeState(other), home)
            assertTrue(
                SessionPersistenceService.parseCloseState(out, other, json)?.tombstoned == false,
                "a transient tombstone must not outlive drift's self-clean:\n$out",
            )
        } finally {
            safeDeleteTree(home)
        }
    }

    /**
     * The per-server snapshot the 15 s reconcile loop reads. It is what lets a
     * peer device notice a close WITHOUT its connection dropping, so it must
     * report both tombstone stores and the manifest from one exec.
     */
    @Test
    fun serverSnapshotReportsBothTombstoneStoresAndTheManifest() {
        if (!bashAvailable() || !flockAvailable()) {
            println("bash/flock unavailable — skipping serverSnapshotReportsBothTombstoneStoresAndTheManifest")
            return
        }
        val home = File.createTempFile("manifest-home", "").apply { delete(); mkdirs() }
        try {
            val d = File(home, ".claude-remote").apply { mkdirs() }
            File(d, "sessions.json").writeText(
                """[{"id":"s1","serverId":"srv","folder":"/w","tmuxSessionName":"$NAME"}]"""
            )
            File(d, "forgotten").writeText("claude-transient\n")
            File(d, "forgotten.d").mkdirs()
            File(d, "forgotten.d/claude-durable").createNewFile()
            File(d, "forgotten.d/claude-expired").apply {
                createNewFile()
                setLastModified(System.currentTimeMillis() - 20L * 24 * 3600 * 1000)
            }

            val state = SessionPersistenceService.parseServerSnapshot(
                run(ManifestCommands.serverSnapshot(), home), json,
            ) ?: fail("no separator in snapshot output")

            assertEquals(setOf("claude-transient", "claude-durable"), state.tombstoned)
            assertEquals(listOf(NAME), state.sessions.map { it.tmuxSessionName })
        } finally {
            safeDeleteTree(home)
        }
    }

    /** The probe also carries the manifest, so one round-trip answers both questions. */
    @Test
    fun closeStateReportsManifestMembership() {
        if (!bashAvailable() || !flockAvailable()) {
            println("bash/flock unavailable — skipping closeStateReportsManifestMembership")
            return
        }
        val home = File.createTempFile("manifest-home", "").apply { delete(); mkdirs() }
        try {
            File(home, ".claude-remote").mkdirs()
            File(home, ".claude-remote/sessions.json").writeText(
                """[{"id":"s1","serverId":"srv","folder":"/w","tmuxSessionName":"$NAME"}]"""
            )
            val state = SessionPersistenceService.parseCloseState(
                run(ManifestCommands.closeState(NAME), home), NAME, json,
            ) ?: fail("no verdict line")
            assertTrue(state.tracked, "a session listed in the manifest must read as tracked")
            assertTrue(!state.tombstoned)

            val gone = SessionPersistenceService.parseCloseState(
                run(ManifestCommands.closeState("claude-server-absent"), home), "claude-server-absent", json,
            ) ?: fail("no verdict line")
            assertTrue(!gone.tracked, "a session absent from the manifest must read as untracked")
        } finally {
            safeDeleteTree(home)
        }
    }

    /**
     * kolo 7 Y2 (ver5-adv V2) and Z1 (ver6-adv): inside the hold of `sessions.lock` every `has-session` is
     * `timeout 3 tmux …` (a run-out is "not known"), spelled out — never a variable as the command (zsh does not
     * word-split it). `rename-session` has NO timeout: it would kill only the tmux client, while a stalled server renames
     * after all once it wakes up — with the exec gone, no tombstone and the lock free (drift relaunched the old name).
     */
    @Test fun underTheRenameLockHasSessionHasATimeoutAndRenameSessionHasNone() {
        for ((what, cmd) in listOf(
            "rename" to ManifestCommands.renameSession("claude-server-a", "claude-server-b"),
            "check" to ManifestCommands.renameCheck("claude-server-a", "claude-server-b"),
        )) {
            val calls = Regex("""(\S+ \S+ )?\btmux (\S+)""").findAll(cmd).toList()
            assertTrue(calls.isNotEmpty(), what)
            for (c in calls) {
                val timed = c.groupValues[1] == "timeout 3 "
                when (c.groupValues[2]) {
                    "has-session" -> assertTrue(timed, "$what: has-session without its timeout\n$cmd")
                    "rename-session" -> assertTrue(!c.groupValues[1].startsWith("timeout"), "$what: rename-session under a timeout\n$cmd")
                    else -> fail("$what: an unexpected tmux call ${c.value}")
                }
            }
            assertTrue(calls.any { it.groupValues[2] == "rename-session" }, what)
        }
    }
}
