package com.clauderemote.session.service

import com.clauderemote.testsupport.LiveFileCanary
import com.clauderemote.testsupport.SideBySide
import com.clauderemote.testsupport.safeDeleteTree
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The priority sessions' server half (davka-fav B2, B4): [ManifestCommands.favoriteWrite], the reconcile section `fav`
 * and the move inside [ManifestCommands.renameSession], EXECUTED by bash against a private `$HOME` (the file is
 * `~/.claude-remote/favorites`). `tmux` and `ps` on PATH are fakes; nothing here reaches the live tmux server or the
 * live `~/.claude-remote` ([LiveFileCanary] watches both).
 */
class FavoriteCommandsShellTest {

    private fun toolsAvailable() = try {
        ProcessBuilder("bash", "-c", "command -v flock awk tail >/dev/null").start().waitFor() == 0
    } catch (_: Exception) { false }

    private class World(val root: File) {
        val home = File(root, "home").apply { mkdirs() }
        val bin = File(root, "bin").apply { mkdirs() }
        val dir = File(home, ".claude-remote")
        val file = File(dir, "favorites")
        val token = "tok" + System.nanoTime()
        fun lines(): List<String> = if (file.exists()) file.readText(Charsets.UTF_8).lines().dropLast(1) else emptyList()
    }

    private fun exe(file: File, text: String) = SideBySide.writeExecutable(file, text)

    /** Someone holds [lock] for up to [seconds]: returns once the lock is really taken. */
    private fun World.holdLock(env: LiveFileCanary.GuardEnv, lock: File, seconds: Int): Process {
        val holder = env.start(ProcessBuilder("flock", "-x", lock.path, "sleep", "$seconds"))
        val end = System.nanoTime() + 10_000_000_000
        while (ProcessBuilder("flock", "-n", "-x", lock.path, "true").start().waitFor() == 0) {
            check(System.nanoTime() < end) { "nobody took ${lock.path}" }
            Thread.sleep(10)
        }
        return holder
    }

    /**
     * A world with a fake `tmux` (rename-session answers `$HOME/tmux.rc`, default 0, and logs its argv; anything else
     * fails) and a `ps` that lists nothing. [block] runs under [LiveFileCanary.guard].
     */
    private fun <T> world(block: World.(LiveFileCanary.GuardEnv) -> T): T? {
        if (!toolsAvailable()) { println("bash/flock/awk missing — skipping"); return null }
        val root = Files.createTempDirectory("favorites-test").toFile()
        try {
            val w = World(root)
            exe(File(w.bin, "tmux"), "#!/bin/sh\ncase \"\$1\" in\nrename-session) printf '%s\\n' \"\$*\" >> \"\$HOME/tmux.calls\"; exit \$(cat \"\$HOME/tmux.rc\" 2>/dev/null || echo 0);;\n*) exit 1;;\nesac\n")
            exe(File(w.bin, "ps"), "#!/bin/sh\nexit 0\n")
            return LiveFileCanary().guard(w.token, w.home, root) { env -> w.block(env) }
        } finally {
            safeDeleteTree(root)
        }
    }

    private class Ran(val rc: Int, val out: String, val err: String)

    /** Run [script] with bash (from a file: the JVM would mangle non-ASCII argv under the C locale), cwd = the root. */
    private fun World.run(env: LiveFileCanary.GuardEnv, script: String, name: String = "cmd.sh", shell: String = "bash"): Ran {
        val f = File(root, name).also { it.writeText(script, Charsets.UTF_8) }
        val pb = ProcessBuilder(shell, f.path).directory(root)
        env.applyTo(pb)
        pb.environment()["PATH"] = "${bin.path}:" + System.getenv("PATH")
        val p = pb.start()
        val out = p.inputStream.bufferedReader(Charsets.UTF_8).readText()
        val err = p.errorStream.bufferedReader(Charsets.UTF_8).readText()
        return Ran(p.waitFor(), out, err)
    }

    /**
     * [run] with a limit: a script that hangs (a FIFO opened for reading) is killed with everything it started, and the
     * result says so (rc -1). Output goes through files, so a hung reader holds no pipe of ours.
     */
    private fun World.runWithin(env: LiveFileCanary.GuardEnv, script: String, ms: Long, name: String = "limited.sh"): Ran {
        val f = File(root, name).also { it.writeText(script, Charsets.UTF_8) }
        val out = File(root, "$name.out"); val err = File(root, "$name.err")
        val pb = ProcessBuilder("bash", f.path).directory(root).redirectOutput(out).redirectError(err)
        env.applyTo(pb)
        pb.environment()["PATH"] = "${bin.path}:" + System.getenv("PATH")
        val p = pb.start()
        val finished = p.waitFor(ms, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!finished) {
            p.descendants().forEach { it.destroyForcibly() }
            p.destroyForcibly().waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
        }
        return Ran(if (finished) p.exitValue() else -1, out.readText(Charsets.UTF_8), err.readText(Charsets.UTF_8))
    }

    private fun World.write(env: LiveFileCanary.GuardEnv, name: String, add: Boolean): Set<String> {
        val r = run(env, ManifestCommands.favoriteWrite(name, add))
        return ManifestCommands.parseFavoriteAck(r.out) ?: error("no ack for ${if (add) "add" else "remove"} of '$name': ${r.out}\n${r.err}")
    }

    private fun World.reconcileFav(env: LiveFileCanary.GuardEnv): Set<String>? =
        ReconcileParse.parseFavorites(ReconcileParse.sections(run(env, ManifestCommands.reconcileAll(emptyList()), "reconcile.sh").out))

    @Test fun addRemoveRoundTripsTrickyNames() {
        world { env ->
            val names = listOf(
                "a b $token", "a'b $token", "\$(touch PWNED) $token", "`touch PWNED2` $token", "-x$token",
                "čeština $token", "\$HOME $token", "back\\slash $token", "trailing space $token ",
            )
            var last = emptySet<String>()
            for (n in names) last = write(env, n, add = true)
            assertEquals(names.toSet(), last, "the ack is the whole file")
            assertEquals(names, lines(), "one line per name, exactly as given, in the order added")
            assertEquals(names.toSet(), reconcileFav(env), "the reconcile section reads the same set")
            assertFalse(File(root, "PWNED").exists() || File(root, "PWNED2").exists() || File(home, "PWNED").exists(), "a name ran as a command")
            for (n in names.reversed()) last = write(env, n, add = false)
            assertEquals(emptySet(), last)
            assertEquals(emptyList(), lines())
            assertEquals(emptySet(), reconcileFav(env))
        }
    }

    @Test fun addIsIdempotent() {
        world { env ->
            val n = "claude-x $token"
            write(env, n, add = true)
            assertEquals(setOf(n), write(env, n, add = true))
            assertEquals(listOf(n), lines())
            // removing a name that is not there changes nothing either
            assertEquals(setOf(n), write(env, "other $token", add = false))
            assertEquals(listOf(n), lines())
        }
    }

    @Test fun missingFileReadsEmptyKnown() {
        world { env ->
            assertFalse(file.exists())
            assertEquals(emptySet(), reconcileFav(env), "no file = the known empty set, not unknown")
            assertFalse(file.exists(), "reading creates nothing")
        }
    }

    @Test fun blankAndForeignLinesAreTolerated() {
        world { env ->
            dir.mkdirs()
            // blank lines, a blank-looking one, and no newline at the end (a hand edit)
            file.writeText("\n\nfoo $token\n   \nbar $token", Charsets.UTF_8)
            assertEquals(setOf("foo $token", "bar $token"), reconcileFav(env))
            assertEquals(setOf("foo $token", "bar $token", "baz $token"), write(env, "baz $token", add = true))
            val text = file.readText(Charsets.UTF_8)
            assertTrue(text.endsWith("baz $token\n") && "bar $token\n" in text, "the last old line keeps its own line: $text")
            assertFalse("\n\n" in text || text.startsWith("\n"), "empty lines go on the rewrite: $text")
        }
    }

    @Test fun theFileKeepsTheNewestFiveHundred() {
        world { env ->
            dir.mkdirs()
            assertEquals(500, ManifestCommands.FAVORITES_MAX, "the cap the docs and the evidence name")
            file.writeText((1..ManifestCommands.FAVORITES_MAX).joinToString("") { "old$it\n" })
            val after = write(env, "new $token", add = true)
            assertEquals(ManifestCommands.FAVORITES_MAX, after.size)
            assertFalse("old1" in after, "the oldest goes")
            assertTrue("old2" in after && "new $token" in after)
        }
    }

    @Test fun twoProcessesConcurrentAddRemoveLoseNothing() {
        world { env ->
            dir.mkdirs()
            file.writeText("keep $token\n")
            // A adds 50 names; B adds and removes 50 of its own, all at the same time as A
            val a = (1..50).joinToString("\n") { "( ${ManifestCommands.favoriteWrite("A$it $token", add = true)} ) >/dev/null" }
            val b = (1..50).joinToString("\n") {
                "( ${ManifestCommands.favoriteWrite("B$it $token", add = true)} ) >/dev/null\n" +
                    "( ${ManifestCommands.favoriteWrite("B$it $token", add = false)} ) >/dev/null"
            }
            val fa = File(root, "a.sh").also { it.writeText(a, Charsets.UTF_8) }
            val fb = File(root, "b.sh").also { it.writeText(b, Charsets.UTF_8) }
            fun start(f: File) = env.start(ProcessBuilder("bash", f.path).directory(root).also {
                it.environment()["PATH"] = "${bin.path}:" + System.getenv("PATH")
            })
            val pa = start(fa); val pb = start(fb)
            assertEquals(0, pa.waitFor()); assertEquals(0, pb.waitFor())
            val want = setOf("keep $token") + (1..50).map { "A$it $token" }
            assertEquals(want, lines().toSet(), "a write of one device lost another's")
            assertEquals(want.size, lines().size, "no name twice")
            assertTrue(dir.listFiles()!!.none { it.name.startsWith("favorites.tmp.") }, "no temp file left: ${dir.list()!!.toList()}")
        }
    }

    @Test fun reconcileFavSectionReportsUnknownOnFailure() {
        world { env ->
            dir.mkdirs()
            file.writeText("x $token\n")
            file.setReadable(false)
            if (file.canRead()) { println("running as a user who reads anything — skipping"); return@world }
            assertNull(reconcileFav(env), "an unreadable file is unknown, never the empty set")
            // and a write does not take it for an empty file and overwrite it
            val r = run(env, ManifestCommands.favoriteWrite("y $token", add = true))
            assertNull(ManifestCommands.parseFavoriteAck(r.out), r.out)
            file.setReadable(true)
            assertEquals(listOf("x $token"), lines())
        }
    }

    @Test fun aWriteThatCannotTakeTheLockAnswersNothing() = slow.await("aWriteThatCannotTakeTheLockAnswersNothing")
    private fun aWriteThatCannotTakeTheLockAnswersNothingCase() {
        world { env ->
            dir.mkdirs()
            file.writeText("x $token\n")
            val lock = File(dir, "favorites.lock").also { it.writeText("") }
            // someone holds the lock longer than a write waits for it (3 s)
            val holder = holdLock(env, lock, 6)
            val r = run(env, ManifestCommands.favoriteWrite("y $token", add = true))
            holder.destroy()
            assertNull(ManifestCommands.parseFavoriteAck(r.out), "no ack without the write: ${r.out}")
            assertTrue(r.out.trim().endsWith("${ManifestCommands.FAV_END} rc=75"), r.out)
            assertEquals(listOf("x $token"), lines())
        }
    }

    /** B4 (D18): runs against the code before davka-fav too — only the rename builder and the file are used. */
    @Test fun renameMovesTheFavorite() {
        world { env ->
            val old = "old name $token"
            val new = "new name's $token"
            dir.mkdirs()
            File(dir, "favorites").writeText("other $token\n$old\n")
            val r = run(env, ManifestCommands.renameSession(old, new))
            assertEquals(0, r.rc, r.err)
            val lines = File(dir, "favorites").readText().lines().filter { it.isNotEmpty() }
            assertEquals(setOf("other $token", new), lines.toSet(), "the mark moved to the new name")
            assertEquals(2, lines.size)
        }
    }

    @Test fun renameAnswersTheMovedSetAndLeavesAnUnmarkedOrFailedRenameAlone() {
        world { env ->
            dir.mkdirs()
            file.writeText("other $token\nold $token\n")
            val r = run(env, ManifestCommands.renameSession("old $token", "new $token"))
            assertEquals(setOf("other $token", "new $token"), ManifestCommands.parseFavoriteAck(r.out))
            assertTrue(ManifestCommands.renameLanded(r.out), "R1: the proof that tmux renamed it: ${r.out}")
            assertEquals(listOf("rename-session -t =old $token new $token"), File(home, "tmux.calls").readLines(), "exact target")
            // an unmarked session: nothing to move, the answer is the file as it is
            val u = run(env, ManifestCommands.renameSession("plain $token", "plain2 $token"))
            assertEquals(0, u.rc)
            assertEquals(setOf("other $token", "new $token"), ManifestCommands.parseFavoriteAck(u.out))
            // tmux refused: its status, and the mark stays where it was
            File(home, "tmux.rc").writeText("1")
            val f = run(env, ManifestCommands.renameSession("new $token", "newer $token"))
            assertEquals(1, f.rc)
            assertNull(ManifestCommands.parseFavoriteAck(f.out))
            assertFalse(ManifestCommands.renameLanded(f.out), "R1: no proof without tmux: ${f.out}")
            assertEquals(listOf("other $token", "new $token"), lines())
        }
    }

    /** A rename whose priority move cannot take the lock still renames (exit 0) and says so ([parseFavoriteAck] = null). */
    @Test fun aRenameWhoseMoveFailsStillSucceeds() {
        world { env ->
            dir.mkdirs()
            file.writeText("old $token\n")
            val lock = File(dir, "favorites.lock").also { it.writeText("") }
            val holder = holdLock(env, lock, 6)
            val r = run(env, ManifestCommands.renameSession("old $token", "new $token"))
            holder.destroy()
            assertEquals(0, r.rc, "the rename's status is tmux's")
            assertNull(ManifestCommands.parseFavoriteAck(r.out))
        }
    }

    /**
     * davka-fav R3 (F4): the move inside a rename waits at most 1 s for `favorites.lock` (a write elsewhere holds it), so
     * it cannot push the rename past its exec's limit; the rename itself is done either way. Old API only (D18: the
     * move used to wait 3 s).
     */
    @Test fun aRenamesMoveWaitsAtMostOneSecondForTheLock() {
        world { env ->
            dir.mkdirs()
            file.writeText("old $token\n")
            val lock = File(dir, "favorites.lock").also { it.writeText("") }
            val holder = holdLock(env, lock, 8)
            val t0 = System.nanoTime()
            val r = run(env, ManifestCommands.renameSession("old $token", "new $token"))
            val ms = (System.nanoTime() - t0) / 1_000_000
            holder.destroy()
            assertEquals(0, r.rc, r.err)
            assertTrue(ms < 2_500, "the move waited $ms ms for the lock")
            assertTrue(r.out.trim().endsWith("${ManifestCommands.FAV_END} rc=75"), r.out)
        }
    }

    /**
     * davka-fav R9 (F6 = N4): sessions named like the answer's markers cannot cut the answer short — every name comes
     * as a `FAV ` line. Old API only (D18: a name `__CR_FAV_BEGIN__` used to drop every name before it).
     */
    @Test fun sessionsNamedLikeTheMarkersDoNotCutTheAnswer() {
        world { env ->
            val names = listOf("a $token", ManifestCommands.FAV_BEGIN, "${ManifestCommands.FAV_END} rc=0", "${ManifestCommands.FAV_END} rc=1", "b $token")
            var last = emptySet<String>()
            for (n in names) last = write(env, n, add = true)
            assertEquals(names.toSet(), last)
            assertEquals(names.toSet(), reconcileFav(env))
            assertEquals(names.toSet() - ManifestCommands.FAV_BEGIN, write(env, ManifestCommands.FAV_BEGIN, add = false))
        }
    }

    /**
     * davka-fav R13 (F7): a `favorites` edited with CRLF line ends. The `\r` is no part of a name: the round reads the
     * names without it, a remove removes the name, and an add of a name that is there adds nothing. Old API only (D18:
     * the remove left `a\r` in place, so the ★ came back on every round).
     */
    @Test fun aCrlfFileIsReadAndWrittenWithoutTheCr() {
        world { env ->
            dir.mkdirs()
            file.writeText("a $token\r\nb $token\r\n", Charsets.UTF_8)
            assertEquals(setOf("a $token", "b $token"), reconcileFav(env))
            assertEquals(setOf("b $token"), write(env, "a $token", add = false))
            assertEquals(setOf("b $token"), reconcileFav(env), "removed for the next round too")
            assertEquals(setOf("b $token"), write(env, "b $token", add = true))
            assertEquals(listOf("b $token"), lines(), "no second b, no \\r")
        }
    }

    /**
     * davka-fav kolo 3 V2 (adv R4): one line with a NUL byte (a damaged or hand-edited file). GNU grep took the input
     * for binary, printed "binary file matches" instead of the lines, and a remove or a move emptied the file — every
     * other ★ gone. `grep -a`: the other names stay, in the file and in the ack.
     */
    @Test fun aNulByteInTheFileDoesNotWipeTheOtherMarks() {
        world { env ->
            dir.mkdirs()
            val nul = "bad\u0000line $token"
            file.writeText("a $token\nb $token\n$nul\n", Charsets.UTF_8)
            val ack = write(env, "a $token", add = false)
            assertTrue("b $token" in ack && "a $token" !in ack, "remove: $ack")
            assertTrue("b $token" in lines() && "a $token" !in lines(), "remove: ${lines()}")

            file.writeText("o $token\nb $token\n$nul\n", Charsets.UTF_8)
            val r = run(env, ManifestCommands.renameSession("o $token", "n $token"))
            assertEquals(0, r.rc, r.err)
            val moved = ManifestCommands.parseFavoriteAck(r.out) ?: error("no ack: ${r.out}\n${r.err}")
            assertTrue("b $token" in moved && "n $token" in moved && "o $token" !in moved, "move: $moved")
            assertTrue("b $token" in lines() && "n $token" in lines() && "o $token" !in lines(), "move: ${lines()}")
        }
    }

    /**
     * A fake `tmux` with state: `$HOME/tmux.live` holds the live session names. `has-session -t =X` answers from it;
     * `rename-session -t =O N` renames only when O is there and N is not (tmux refuses a taken name), else exit 1.
     */
    private fun World.statefulTmux(vararg live: String) {
        File(home, "tmux.live").writeText(live.joinToString("") { "$it\n" })
        exe(File(bin, "tmux"), """
            #!/bin/sh
            L="${'$'}HOME/tmux.live"
            # kolo 7: `${'$'}HOME/tmux.hang` names a subcommand that hangs (a stuck tmux server)
            [ -f "${'$'}HOME/tmux.hang" ] && [ "${'$'}(cat "${'$'}HOME/tmux.hang")" = "${'$'}1" ] && sleep 8
            case "${'$'}1" in
            has-session) n="${'$'}{3#=}"; grep -qxF -- "${'$'}n" "${'$'}L";;
            rename-session) o="${'$'}{3#=}"; n="${'$'}4"
              if [ -f "${'$'}HOME/tmux.race" ]; then
                # the ORIGINAL rename lands first: this one then finds no O (tmux: "can't find session")
                rm -f "${'$'}HOME/tmux.race"; grep -vxF -- "${'$'}o" "${'$'}L" > "${'$'}L.t"; printf '%s\n' "${'$'}n" >> "${'$'}L.t"; mv "${'$'}L.t" "${'$'}L"
                echo "can't find session: ${'$'}o" >&2; exit 1
              fi
              grep -qxF -- "${'$'}o" "${'$'}L" || exit 1; grep -qxF -- "${'$'}n" "${'$'}L" && exit 1
              grep -vxF -- "${'$'}o" "${'$'}L" > "${'$'}L.t"; printf '%s\n' "${'$'}n" >> "${'$'}L.t"; mv "${'$'}L.t" "${'$'}L";;
            *) exit 1;;
            esac
        """.trimIndent() + "\n")
    }

    private fun World.live(): Set<String> = File(home, "tmux.live").readLines().filter { it.isNotEmpty() }.toSet()

    /**
     * davka-fav kolo 4 V5 (adv R1): the check after a rename without an answer completes it. O there, N not: the
     * original rename never ran (or not yet) — the check renames itself and moves the ★. N there, O not: it was
     * renamed; the move is done again (a no-op when it was). Both or neither: not renamed, nothing changes. D18: the
     * check used to only look, so a slow original rename could land after it said "not renamed".
     */
    @Test fun theCheckCompletesTheRename() {
        world { env ->
            dir.mkdirs()
            val o = "o $token"; val n = "n $token"; val other = "other $token"
            statefulTmux(o)
            file.writeText("$o\n$other\n")
            val r = run(env, ManifestCommands.renameCheck(o, n))
            assertTrue(ManifestCommands.renameLanded(r.out), "renamed by the check: ${r.out}\n${r.err}")
            assertEquals(setOf(n), live())
            assertEquals(setOf(n, other), ManifestCommands.parseFavoriteAck(r.out), r.out)
            assertEquals(setOf(n, other), lines().toSet())

            // asked again (its own answer was lost): renamed, nothing moves twice
            val again = run(env, ManifestCommands.renameCheck(o, n))
            assertTrue(ManifestCommands.renameLanded(again.out), again.out)
            assertEquals(setOf(n, other), ManifestCommands.parseFavoriteAck(again.out))
            assertEquals(listOf(other, n).toSet(), lines().toSet()); assertEquals(2, lines().size)

            // N renamed by tmux, its move lost: the check moves the ★
            file.writeText("$o\n$other\n")
            val moved = run(env, ManifestCommands.renameCheck(o, n))
            assertTrue(ManifestCommands.renameLanded(moved.out))
            assertEquals(setOf(n, other), lines().toSet())

            // both live (the name was taken): not renamed, nothing touched
            statefulTmux(o, n); file.writeText("$o\n")
            val both = run(env, ManifestCommands.renameCheck(o, n))
            assertTrue(!ManifestCommands.renameLanded(both.out) && ManifestCommands.NOT_RENAMED in both.out, both.out)
            assertEquals(setOf(o, n), live()); assertEquals(listOf(o), lines())
            // neither live (the session ended): not renamed
            statefulTmux()
            val none = run(env, ManifestCommands.renameCheck(o, n))
            assertTrue(!ManifestCommands.renameLanded(none.out) && ManifestCommands.NOT_RENAMED in none.out, none.out)
        }
    }

    /**
     * davka-fav kolo 4 V5 (adv R1): the original rename arrives AFTER the check answered (a slow link). Whatever the
     * check said, the late rename changes nothing: the check renamed it already (O is gone), so tmux refuses.
     */
    @Test fun aLateOriginalRenameAfterTheCheckChangesNothing() {
        world { env ->
            dir.mkdirs()
            val o = "o $token"; val n = "n $token"
            statefulTmux(o)
            file.writeText("$o\n")
            val check = run(env, ManifestCommands.renameCheck(o, n))
            assertTrue(ManifestCommands.renameLanded(check.out), check.out)
            val late = run(env, ManifestCommands.renameSession(o, n))
            assertTrue(late.rc != 0 && !ManifestCommands.renameLanded(late.out), "the late rename: rc=${late.rc} ${late.out}")
            assertEquals(setOf(n), live())
            assertEquals(listOf(n), lines())
        }
    }

    private fun World.forgotten(): List<String> = File(dir, "forgotten").let { if (it.exists()) it.readLines().filter { l -> l.isNotEmpty() } else emptyList() }

    /**
     * kolo 5 W1 (adv D1): drift keeps a session's entry in its manifest after a rename (a union) and self-heal then
     * relaunched the OLD name next to the renamed session — a second claude on the same conversation, after every
     * rename. The rename leaves a transient tombstone of the old name (`forgotten`, under `sessions.lock`, as a close
     * does; drift drops the name from the manifest and cleans the line itself) — in the rename, and in both renamed
     * branches of the check. Once, however often it is asked; a refused rename leaves none. D18: no tombstone.
     */
    @Test fun aRenameLeavesATransientTombstoneOfTheOldName() {
        world { env ->
            dir.mkdirs()
            val o = "o $token"; val n = "n $token"
            statefulTmux(o)
            val r = run(env, ManifestCommands.renameSession(o, n))
            assertEquals(0, r.rc, r.err)
            assertEquals(listOf(o), forgotten(), "the old name, once")
            assertTrue(File(dir, "forget.log").readText().contains("forget: $o (durable=0"), "logged like a close")
            assertFalse(File(dir, "forgotten.d").exists(), "transient only: no durable marker")
            // the check finding it renamed (N there, O not) writes it again — still one line
            val c = run(env, ManifestCommands.renameCheck(o, n))
            assertTrue(ManifestCommands.renameLanded(c.out), c.out)
            assertEquals(listOf(o), forgotten())

            // the check completing a rename that had not run
            val o2 = "o2 $token"; val n2 = "n2 $token"
            statefulTmux(o2)
            val c2 = run(env, ManifestCommands.renameCheck(o2, n2))
            assertTrue(ManifestCommands.renameLanded(c2.out), c2.out)
            assertEquals(listOf(o, o2), forgotten())

            // tmux refused (the new name taken): no tombstone
            val o3 = "o3 $token"; val n3 = "n3 $token"
            statefulTmux(o3, n3)
            val f = run(env, ManifestCommands.renameSession(o3, n3))
            assertTrue(f.rc != 0)
            assertEquals(listOf(o, o2), forgotten())
        }
    }

    /**
     * kolo 5 W2 (adv B1): the check saw O and not N, then the original rename landed before the check's own
     * `rename-session`, which fails ("can't find session"). The check looks again: N there and O not — renamed (with
     * the tombstone and the ★). D18: it ended with the failed rename's status and no marker at all.
     */
    @Test fun theCheckLooksAgainWhenItsOwnRenameFails() {
        world { env ->
            dir.mkdirs()
            val o = "o $token"; val n = "n $token"
            statefulTmux(o)
            file.writeText("$o\n")
            File(home, "tmux.race").writeText("")
            val c = run(env, ManifestCommands.renameCheck(o, n))
            assertTrue(ManifestCommands.renameLanded(c.out), "rc=${c.rc} out=${c.out} err=${c.err}")
            assertEquals(setOf(n), live())
            assertEquals(setOf(n), ManifestCommands.parseFavoriteAck(c.out))
            assertEquals(listOf(o), forgotten())
        }
    }

    /**
     * kolo 6 X2 (ver4-adv N2): a rename onto a name that still has a tombstone — the rename back O→N→O within a tick
     * (the first rename's line for O), or a name closed in the last 7 days (its `forgotten.d` marker) — clears the NEW
     * name's tombstones in the same locked step, as a launch does (`clearTombstoneBody`). Otherwise drift drops the live
     * session from its manifest and its self-clean never removes the line while the session lives. In the rename and in
     * the check's renamed branch. D18: only the old name's line was written.
     */
    @Test fun aRenameClearsTheNewNamesTombstones() {
        world { env ->
            dir.mkdirs()
            val o = "o-$token"; val n = "n-$token"; val other = "other-$token"
            statefulTmux(o)
            File(dir, "forgotten").writeText("$n\n$other\n")
            File(dir, "forgotten.d").mkdirs(); File(dir, "forgotten.d/$n").writeText("")
            val r = run(env, ManifestCommands.renameSession(o, n))
            assertTrue(ManifestCommands.renameLanded(r.out), "${r.out}\n${r.err}")
            assertEquals(listOf(other, o), forgotten(), "the new name's line gone, the old name's written")
            assertFalse(File(dir, "forgotten.d/$n").exists(), "the new name's durable marker gone")
            assertTrue(File(dir, "forgotten.d").isDirectory, "the marker directory itself stays")

            // the rename back within the same tick: the first rename's line for o goes again
            val back = run(env, ManifestCommands.renameSession(n, o))
            assertTrue(ManifestCommands.renameLanded(back.out), back.out)
            assertEquals(listOf(other, n), forgotten())

            // the check completing a rename does the same
            val o2 = "o2-$token"; val n2 = "n2-$token"
            statefulTmux(o2)
            File(dir, "forgotten").writeText("$n2\n")
            val c = run(env, ManifestCommands.renameCheck(o2, n2))
            assertTrue(ManifestCommands.renameLanded(c.out), c.out)
            assertEquals(listOf(o2), forgotten())
        }
    }

    /**
     * kolo 6 X3 (ver4-adv N3): the rename and its tombstone happen under ONE hold of `sessions.lock`. When the lock
     * cannot be had within the wait, nothing is renamed (tmux is not asked), the exec ends non-zero with
     * `__CR_RENAME_LOCKED__` and no `__CR_RENAMED__` — never a rename without its tombstone, which drift turned into a
     * second claude. The check under the held lock answers neither renamed nor not-renamed (not known: asked again).
     * D18: the rename went through and only the tombstone was skipped.
     */
    @Test fun aRenameThatCannotTakeTheSessionsLockRenamesNothing() = slow.await("aRenameThatCannotTakeTheSessionsLockRenamesNothing")
    private fun aRenameThatCannotTakeTheSessionsLockRenamesNothingCase() {
        world { env ->
            dir.mkdirs()
            val o = "o-$token"; val n = "n-$token"
            statefulTmux(o)
            val lock = File(dir, "sessions.lock").also { it.writeText("") }
            val holder = holdLock(env, lock, 15)
            try {
                val r = run(env, ManifestCommands.renameSession(o, n))
                assertFalse(ManifestCommands.renameLanded(r.out), "renamed without the lock: ${r.out}")
                assertTrue(r.rc != 0 && r.out.lines().any { it.trim() == "__CR_RENAME_LOCKED__" }, "rc=${r.rc} out=${r.out}")
                assertEquals(setOf(o), live(), "tmux was not asked")
                assertFalse(File(home, "tmux.calls").exists() && File(home, "tmux.calls").readText().contains("rename-session"))

                val c = run(env, ManifestCommands.renameCheck(o, n))
                assertFalse(ManifestCommands.renameLanded(c.out), c.out)
                assertFalse(c.out.lines().any { it.trim() == ManifestCommands.NOT_RENAMED }, "not known, not 'not renamed': ${c.out}")
                assertEquals(setOf(o), live())
            } finally {
                holder.destroy()
            }
        }
    }

    /**
     * kolo 7 Y1 (ver5-adv V1): the tombstones and the `forget.log` line are best effort. When tmux renamed it and a
     * write after it fails (here `forget.log` is a directory: as unwritable as a full disk or a foreign owner), the
     * rename still says `__CR_RENAMED__` and ends 0 — its status is tmux's. In bash and in dash (the login shell may be
     * either). D18: the failed log line was the locked step's status: no marker, exit non-zero, a done rename reported
     * as failed.
     */
    @Test fun aRenameIsDoneEvenWhenItsLogLineCannotBeWritten() {
        val shells = listOf("bash") + (if (File("/bin/dash").canExecute() || File("/usr/bin/dash").canExecute()) listOf("dash") else emptyList())
        for (sh in shells) world { env ->
            dir.mkdirs()
            File(dir, "forget.log").mkdirs()
            val o = "o-$token"; val n = "n-$token"
            statefulTmux(o)
            val r = run(env, ManifestCommands.renameSession(o, n), shell = sh)
            assertTrue(ManifestCommands.renameLanded(r.out) && r.rc == 0, "$sh: rc=${r.rc} out=${r.out} err=${r.err}")
            assertEquals(setOf(n), live())
            assertEquals(listOf(o), forgotten(), "$sh: the tombstone itself was written")
            // the check, completing a rename that had not run, likewise
            val o2 = "o2-$token"; val n2 = "n2-$token"
            statefulTmux(o2)
            val c = run(env, ManifestCommands.renameCheck(o2, n2), shell = sh)
            assertTrue(ManifestCommands.renameLanded(c.out) && c.rc == 0, "$sh: rc=${c.rc} out=${c.out} err=${c.err}")
            assertEquals(setOf(n2), live())
        }
    }

    /**
     * kolo 7 Y2/Z1: a `has-session` that hangs under the rename's hold of `sessions.lock` is cut off after 3 s
     * (`timeout 3`); the run-out (124) is no answer: the check says neither renamed nor not-renamed. A hanging
     * `rename-session` is NOT cut off (a stalled server renames late — the rename waits for it, with its tombstone).
     */
    @Test fun aHungTmuxUnderTheLockIsCutOffAndIsNoAnswer() = slow.await("aHungTmuxUnderTheLockIsCutOffAndIsNoAnswer")
    private fun aHungTmuxUnderTheLockIsCutOffAndIsNoAnswerCase() {
        world { env ->
            dir.mkdirs()
            val o = "o-$token"; val n = "n-$token"
            statefulTmux(o)
            File(home, "tmux.hang").writeText("has-session")
            val t0 = System.nanoTime()
            val c = run(env, ManifestCommands.renameCheck(o, n))
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue(c.rc == 124 && !ManifestCommands.renameLanded(c.out), "rc=${c.rc} out=${c.out}")
            assertFalse(c.out.lines().any { it.trim() == ManifestCommands.NOT_RENAMED }, "a run-out is not 'not renamed': ${c.out}")
            assertTrue(ms < 6_500, "the check waited $ms ms")

            // kolo 7 Z1: rename-session is never cut off — a stalled tmux (here 8 s) renames late, and the rename waits for
            // it under the lock: the tombstone and the marker come with it, never a rename that lands after the exec gave up
            File(home, "tmux.hang").writeText("rename-session")
            val t1 = System.nanoTime()
            val r = run(env, ManifestCommands.renameSession(o, n))
            val waited = (System.nanoTime() - t1) / 1_000_000
            assertTrue(r.rc == 0 && ManifestCommands.renameLanded(r.out), "rc=${r.rc} out=${r.out}")
            assertTrue(waited >= 7_500, "the rename gave up on tmux after $waited ms")
            assertEquals(setOf(n), live())
            assertEquals(listOf(o), forgotten(), "the tombstone with it")
        }
    }

    /**
     * davka-fav R14 (F8, F11): `favorites` that is not a regular file. A FIFO would hang the round (and every write) on
     * `open`; a symlink would be read and written through. Both: the round reports the section unknown, a write is
     * refused (rc 1) — and nothing hangs (each run here has a limit). The link points inside this test's own temp root.
     * A write's temp file is its own (`mktemp`) and never left behind. Old API only (D18: the FIFO hung both).
     */
    @Test fun aFifoOrASymlinkIsNeitherReadNorWritten() {
        world { env ->
            dir.mkdirs()
            assertEquals(0, ProcessBuilder("mkfifo", file.path).start().waitFor(), "mkfifo")
            val round = runWithin(env, ManifestCommands.reconcileAll(emptyList()), 8_000, "r1.sh")
            assertTrue(round.rc != -1, "the round hung on a FIFO")
            assertNull(ReconcileParse.parseFavorites(ReconcileParse.sections(round.out)), "a FIFO is unknown")
            val w = runWithin(env, ManifestCommands.favoriteWrite("x $token", add = true), 8_000, "w1.sh")
            assertTrue(w.rc != -1, "the write hung on a FIFO")
            assertTrue(w.out.trim().endsWith("${ManifestCommands.FAV_END} rc=1"), w.out)
            Files.delete(file.toPath())

            val target = File(root, "elsewhere").also { it.writeText("foreign $token\n") }
            Files.createSymbolicLink(file.toPath(), target.toPath())
            val round2 = runWithin(env, ManifestCommands.reconcileAll(emptyList()), 8_000, "r2.sh")
            assertNull(ReconcileParse.parseFavorites(ReconcileParse.sections(round2.out)), "a symlink is unknown: ${round2.out}")
            val w2 = runWithin(env, ManifestCommands.favoriteWrite("x $token", add = true), 8_000, "w2.sh")
            assertTrue(w2.out.trim().endsWith("${ManifestCommands.FAV_END} rc=1"), w2.out)
            assertEquals("foreign $token\n", target.readText(), "nothing written through the link")
            assertTrue(Files.isSymbolicLink(file.toPath()), "the link itself is left alone")
            Files.delete(file.toPath())

            // a regular file again: the write works and leaves no temp file
            assertEquals(setOf("x $token"), write(env, "x $token", add = true))
            assertTrue(dir.listFiles()!!.none { it.name.startsWith("favorites.tmp.") }, "${dir.list()!!.toList()}")
            assertTrue(ManifestCommands.favoriteWrite("x", add = true).contains("mktemp \"\$D/favorites.tmp.XXXXXX\""), "an unpredictable temp name")
        }
    }

    companion object {
        /** The cases that wait out a script's own limit of several seconds; each has its own server and HOME. */
        private val slow = SideBySide(
            "aHungTmuxUnderTheLockIsCutOffAndIsNoAnswer" to { FavoriteCommandsShellTest().aHungTmuxUnderTheLockIsCutOffAndIsNoAnswerCase() },
            "aRenameThatCannotTakeTheSessionsLockRenamesNothing" to { FavoriteCommandsShellTest().aRenameThatCannotTakeTheSessionsLockRenamesNothingCase() },
            "aWriteThatCannotTakeTheLockAnswersNothing" to { FavoriteCommandsShellTest().aWriteThatCannotTakeTheLockAnswersNothingCase() },
        )

        @JvmStatic @org.junit.AfterClass fun finishSlow() = slow.finish()
    }
}
