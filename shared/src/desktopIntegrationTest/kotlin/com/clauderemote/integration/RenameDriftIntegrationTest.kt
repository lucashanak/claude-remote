package com.clauderemote.integration

import com.clauderemote.integration.DriftWorld.Companion.world
import com.clauderemote.model.TmuxNameParser
import com.clauderemote.session.service.ManifestCommands
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * davka-fav kolo 5 W1 (adv D1): drift v20 after a rename the app made. Drift's manifest (`sessions.restore.json`) is a
 * union that keeps an entry whose session is not live; the app's push writes only `sessions.json`. Without more, the
 * next tick's self-heal relaunched the OLD name with the same claude session id — a second claude on the conversation,
 * after every rename. The app's rename (and its check, when it completes a rename) leaves a transient tombstone of the
 * old name: drift drops it from the manifest, does not relaunch it, and cleans the tombstone itself.
 *
 * Real sshd and tmux on the fixture's private socket ([DriftWorld]), drift installed by the app's own installer, a
 * stand-in `claude` that records its launches. The app's commands run as the app sends them (one exec each).
 */
class RenameDriftIntegrationTest {
    private val uuid = "11111111-2222-3333-4444-555555555551"
    private val old = TmuxNameParser.DEFAULT_PREFIX + "proj-yolo--old"
    private val new = TmuxNameParser.DEFAULT_PREFIX + "proj-yolo--new"

    private fun row(name: String, folder: File) =
        """{"id":"t1","serverId":"srv","folder":"${folder.absolutePath}","mode":"YOLO","model":"DEFAULT","tmuxSessionName":"$name","connectionType":"SSH","alias":"","claudeSessionId":"$uuid","createdAt":1,"accountSlug":null}"""

    /** A box with drift v20 and one live session [old] of the app, both manifests holding it; [rename] then runs. */
    private fun renamedThenTicked(rename: DriftWorld.() -> String) = world {
        installCurrent(TmuxNameParser.DEFAULT_PREFIX)
        val proj = folder("proj")
        live(old, claude = listOf("--dangerously-skip-permissions", "--resume", uuid), folder = proj)
        write("sessions.restore.json", "[" + row(old, proj) + "]")
        write("sessions.json", "[" + row(old, proj) + "]")
        tick()
        val before = launches().size
        val out = rename()
        assertTrue(ManifestCommands.renameLanded(out), "the app's command renamed it: $out")
        // the app's push after the rename (pushMerge writes sessions.json only)
        write("sessions.json", "[" + row(new, proj) + "]")
        tick()
        Thread.sleep(3_000) // self-heal's relaunch, if any, is started detached
        tick()
        Thread.sleep(1_000)
        val log = read("drift.log")
        assertEquals(listOf(new), sessions(), "drift relaunched the old name next to the renamed session:\n$log")
        assertEquals(before, launches().size, "a second claude was started: ${launches()}\n$log")
        assertFalse("relaunching missing: $old" in log, log)
        assertFalse(old in read("sessions.restore.json"), "the old name left drift's manifest: ${read("sessions.restore.json")}")
        assertEquals("", read("forgotten").trim(), "drift cleaned the transient tombstone itself")
        assertTrue("forget: $old (durable=0" in read("forget.log"), read("forget.log"))
    }

    /** D18: before kolo 5 the rename left no tombstone, and the second tick relaunched the old name. */
    @Test fun aRenameByTheAppIsNotUndoneByDrift() = renamedThenTicked {
        session.execCapture(ManifestCommands.renameSession(old, new), timeoutMs = 20_000).out
    }

    /** The check after a rename without an answer completes it itself (the original never ran): the same tombstone. */
    @Test fun aRenameCompletedByTheCheckIsNotUndoneByDrift() = renamedThenTicked {
        session.execCapture(ManifestCommands.renameCheck(old, new), timeoutMs = 20_000).out
    }

    /** A box with drift v20 and one live session [old] of the app in both manifests, after one tick. */
    private fun DriftWorld.oneLiveSession(): File {
        installCurrent(TmuxNameParser.DEFAULT_PREFIX)
        val proj = folder("proj")
        live(old, claude = listOf("--dangerously-skip-permissions", "--resume", uuid), folder = proj)
        write("sessions.restore.json", "[" + row(old, proj) + "]")
        write("sessions.json", "[" + row(old, proj) + "]")
        tick()
        return proj
    }

    private fun DriftWorld.rename(o: String, n: String) = session.execCapture(ManifestCommands.renameSession(o, n), timeoutMs = 20_000)

    /**
     * kolo 6 X2 (ver4-adv N2, i1): O→N and back N→O before drift's next tick. The first rename's tombstone of O must go
     * with the second rename: the live O stays in drift's manifest, and a crash of it is healed. D18: O stayed
     * tombstoned and out of the manifest for good — after a tmux crash nothing brought it back.
     */
    @Test fun aRenameBackWithinATickLeavesTheSessionInTheManifest() = world {
        val proj = oneLiveSession()
        assertTrue(ManifestCommands.renameLanded(rename(old, new).out))
        write("sessions.json", "[" + row(new, proj) + "]")
        assertTrue(ManifestCommands.renameLanded(rename(new, old).out))
        write("sessions.json", "[" + row(old, proj) + "]")
        tick(); Thread.sleep(2_000); tick(); Thread.sleep(1_000)
        assertFalse(read("forgotten").lines().any { it == old }, "the live session stays tombstoned: <${read("forgotten")}>")
        assertTrue(old in read("sessions.restore.json"), "the live session left drift's manifest: ${read("sessions.restore.json")}")
        // the tmux server loses it (OOM, crash): drift's self-heal brings it back
        val before = launches().size
        fixture.tmux("kill-session", "-t", "=$old")
        tick()
        val deadline = System.currentTimeMillis() + 12_000
        while (System.currentTimeMillis() < deadline && launches().size == before) Thread.sleep(250)
        assertTrue(launches().size > before, "self-heal did not bring $old back:\n${read("drift.log")}")
    }

    /**
     * kolo 6 X2 (ver4-adv N2, i2): a rename onto a name closed in the last days (its durable `forgotten.d` marker). The
     * marker goes with the rename: the renamed live session is in drift's manifest. D18: it was left out.
     */
    @Test fun aRenameOntoARecentlyClosedNameKeepsTheSessionInTheManifest() = world {
        val proj = oneLiveSession()
        val closed = TmuxNameParser.DEFAULT_PREFIX + "proj-yolo--x"
        write("forgotten.d/$closed", "")
        tick()
        assertTrue(ManifestCommands.renameLanded(rename(old, closed).out))
        write("sessions.json", "[" + row(closed, proj) + "]")
        tick(); Thread.sleep(2_000); tick()
        assertFalse(File(cr, "forgotten.d/$closed").exists(), "the marker of the new name stays")
        assertTrue(closed in read("sessions.restore.json"), "the renamed live session is not in drift's manifest: ${read("sessions.restore.json")}")
    }

    /**
     * kolo 6 X3 (ver4-adv N3, i4): `sessions.lock` is held longer than the rename waits for it (drift, another device's
     * push, restore). Nothing is renamed — the exec says so (`__CR_RENAME_LOCKED__`, no `__CR_RENAMED__`, non-zero) —
     * so there is no rename without its tombstone and no relaunch. D18: the rename went through without the tombstone,
     * and the next tick relaunched the old name.
     */
    @Test fun aRenameWithoutTheSessionsLockRenamesNothing() = world {
        oneLiveSession()
        val before = launches().size
        File(cr, "sessions.lock").createNewFile()
        val holder = ProcessBuilder("flock", "-x", File(cr, "sessions.lock").absolutePath, "sleep", "8").start()
        try {
            Thread.sleep(300)
            val r = rename(old, new)
            assertFalse(ManifestCommands.renameLanded(r.out), "renamed without the lock: ${r.out}")
            assertTrue(r.exit != 0 && r.out.lines().any { it.trim() == "__CR_RENAME_LOCKED__" }, "exit=${r.exit} out=${r.out}")
        } finally {
            holder.waitFor()
        }
        tick()
        Thread.sleep(3_000)
        assertEquals(listOf(old), sessions(), "tmux renamed it after all")
        assertEquals(before, launches().size, "a second claude was started: ${launches()}")
    }

    /**
     * kolo 7 Z1 (ver6-adv, its i7): the tmux SERVER stalls (stopped) while the rename waits on it. A `timeout` on the
     * tmux client would kill only the client: the exec ended 124 with no tombstone and the lock free, the server woke
     * up and renamed it after all, and drift's next tick relaunched the old name — a second claude. `rename-session`
     * has no timeout: it waits under the lock, and when the server comes back the rename and its tombstone happen
     * together. D18: Y2's `timeout 3 tmux rename-session` (the old name relaunched).
     */
    @Test fun aTmuxServerThatStallsDuringTheRenameLeavesNoSecondClaude() = world {
        oneLiveSession()
        val before = launches().size
        val pid = fixture.tmux("display-message", "-p", "#{pid}").out.trim()
        ProcessBuilder("kill", "-STOP", pid).start().waitFor()
        var out = ""
        val renamer = Thread { out = session.execCapture(ManifestCommands.renameSession(old, new), timeoutMs = 30_000).out }
        try {
            renamer.start()
            Thread.sleep(5_000) // longer than a tmux client timeout of 3 s would have waited
        } finally {
            ProcessBuilder("kill", "-CONT", pid).start().waitFor()
        }
        renamer.join(30_000)
        write("sessions.json", "[" + row(new, folder("proj")) + "]")
        tick()
        Thread.sleep(3_000)
        tick()
        Thread.sleep(1_000)
        assertEquals(listOf(new), sessions(), "drift relaunched the old name:\n${read("drift.log")}")
        assertEquals(before, launches().size, "a second claude was started: ${launches()}\nout=$out\n${read("drift.log")}")
    }
}
