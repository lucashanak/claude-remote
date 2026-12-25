package com.clauderemote.session.service.crp

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.RemoteDirScan
import com.clauderemote.connection.TmuxManager
import com.clauderemote.session.ClaudeConfig
import com.clauderemote.session.ClaudeHistoryScanner
import com.clauderemote.session.ClaudeMdFile
import com.clauderemote.session.CommandFetcher
import com.clauderemote.session.RecentlyClosed
import com.clauderemote.session.service.AccountService
import com.clauderemote.session.service.BootstrapScript
import com.clauderemote.session.service.ManifestCommands
import com.clauderemote.session.service.RemoteOpsService
import com.clauderemote.session.service.StdinScript
import com.clauderemote.session.service.TmuxProbes
import com.clauderemote.session.service.crp.layer.TaggedExec
import com.clauderemote.session.service.crp.rpc.CmdTemplates
import com.clauderemote.session.service.crp.rpc.CrpPrescan
import com.clauderemote.session.service.crp.rpc.DenyScan
import com.clauderemote.util.LogShipper
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `DenyScan` = the Kotlin port of `gen.py: deny_scan` with B1b's KK-01 correction (dodatek D5). Vectors 19–23, 38 and
 * 39 row by row, then the command builders of the tagged sites as f58cdb1 renders them, with hostile session and folder
 * names; the expected rules were computed with B1b's corrected `gen.py` (evidence B2-rozhodnuti-P.md, "DenyScan").
 */
class DenyScanTest {
    private fun row(tag: String, cmd: String) = DenyScan.scan(tag, cmd)

    @Test
    fun vectors19To23RecordedRule() {
        for (n in listOf("19", "20", "21", "22", "23")) {
            val v = CrpGolden.byNumber(n)
            val rpc = CrpGolden.frames(v).first { it.typeName == "RPC" }.header
            val tag = rpc["tag"]!!.jsonPrimitive.content
            val cmd = rpc["cmd"]!!.jsonPrimitive.content
            assertEquals(CrpGolden.str(CrpGolden.expect(v)["denyScan"]), row(tag, cmd), "vector $n")
        }
    }

    @Test
    fun vectors17And18AreAllowed() {
        for (n in listOf("17", "18")) {
            val rpc = CrpGolden.frames(CrpGolden.byNumber(n)).first { it.typeName == "RPC" }.header
            assertNull(row(rpc["tag"]!!.jsonPrimitive.content, rpc["cmd"]!!.jsonPrimitive.content), "vector $n")
        }
    }

    private fun cases(n: String) = CrpGolden.expect(CrpGolden.byNumber(n))["cases"]!!.jsonArray.map { it.jsonObject }

    @Test
    fun vector38EveryBypassShapeGetsItsRule() {
        val cs = cases("38")
        assertEquals(36, cs.size)
        for ((i, c) in cs.withIndex()) {
            val tag = c["tag"]!!.jsonPrimitive.content
            val cmd = c["cmd"]!!.jsonPrimitive.content
            assertEquals(CrpGolden.str(c["rule"]), row(tag, cmd), "vector 38 row $i: $cmd")
        }
    }

    /**
     * Vector 39 holds the f58cdb1 builder shapes since B1b regenerated it with KK-01 (b25ba16, here 59b0741; RK-11).
     * Every row must match; [taggedBuildersOfF58cdb1AreAllowed] renders the same builders with hostile names.
     */
    @Test
    fun vector39EveryTodayShapeIsAllowed() {
        val cs = cases("39")
        assertTrue(cs.size >= 10)
        for ((i, c) in cs.withIndex()) {
            val tag = c["tag"]!!.jsonPrimitive.content
            val cmd = c["cmd"]!!.jsonPrimitive.content
            assertEquals(CrpGolden.str(c["rule"]), row(tag, cmd), "vector 39 row $i (${CrpGolden.str(c["site"])})")
        }
    }

    // ---- the builders of the tagged sites (f58cdb1) ----

    private val names = listOf(
        "claude-server-a", "claude-server-claude-remote-yolo--crd-b2", "claude-server-My Project", "claude-server-ölo'x",
        "claude-server-g-A", "claude-server-it's", "claude-server-a;b", "claude-server-x\$(id)", "claude-server-`id`",
        "claude-server-x\" y", "claude-server-a\\;b",
    )
    private val folders = listOf(
        "~/claude-remote", "/home/lucas/my proj", "~/it's", "~/a;b", "~/x\$(id)", "~/Ünï", "~/a`id`", "~/q\"x",
    )

    // B2a C5 (RT-03): the builders are callable now — the test scans exactly what the tagged sites send
    private fun gitStatusCmd(folder: String) = com.clauderemote.session.service.GitStatusService.gitStatusCmd(folder)
    private fun transcriptProbeCmd(folder: String, rawUuid: String) = TmuxProbes.transcriptProbeCmd(folder, rawUuid)
    private fun scrollCmd(name: String, up: Boolean) = com.clauderemote.session.service.RemoteOpsService.scrollCmd(name, up)

    private fun src(rel: String) = File("src/commonMain/kotlin/com/clauderemote/$rel").readText()

    /**
     * The copies of celek 1 (RT-03, pinned by hash) are gone: each tagged site calls its builder, and no site builds the
     * command inline again (a second copy would go out unscanned).
     */
    @Test
    fun theTaggedSitesSendTheBuildersThisTestScans() {
        val git = src("session/service/GitStatusService.kt")
        assertTrue("val cmd = gitStatusCmd(folder)" in git, "GitStatusService sends gitStatusCmd")
        assertEquals(1, Regex("git rev-parse --abbrev-ref HEAD").findAll(git).count(), "one git.status builder")
        val probes = src("session/service/TmuxProbes.kt")
        assertTrue("transcriptProbeCmd(folder, uuid)" in probes, "TmuxProbes sends transcriptProbeCmd")
        assertEquals(1, Regex("then echo YES; else echo NO; fi").findAll(probes).count(), "one probe.transcript builder")
        val ops = src("session/service/RemoteOpsService.kt")
        assertTrue("val cmd = scrollCmd(tmuxName, up)" in ops, "RemoteOpsService sends scrollCmd")
        assertEquals(1, Regex("tmux copy-mode -e -t").findAll(ops).count(), "one remote.scroll builder")
        // the shapes celek 1 pinned (f58cdb1), rendered by the real builders now
        assertEquals("tmux copy-mode -e -t '=a'\\''b:'; tmux send-keys -t '=a'\\''b:' -X page-up", scrollCmd("a'b", true))
        assertTrue(gitStatusCmd("~/it's").startsWith("F='~/it'\\''s'\nE=\"\${F/#~/\$HOME}\""), gitStatusCmd("~/it's"))
        assertTrue(transcriptProbeCmd("~", "ab;cd-1").endsWith("\$HOME/.claude/projects/\$ENC/abcd-1.jsonl\" ]; then echo YES; else echo NO; fi"))
    }

    @Test
    fun taggedBuildersOfF58cdb1AreAllowed() {
        val safeNames = names
        assertNull(row("reconcile", ManifestCommands.reconcileAll(safeNames)), "reconcile")
        assertNull(row("reconcile", ManifestCommands.reconcileAll(emptyList())), "reconcile, no names")
        for (n in safeNames) {
            assertNull(row("probe.has-session", TmuxProbes.hasSessionCmd(n)), "has-session $n")
            assertNull(row("redraw", TmuxProbes.refreshCmd(n)), "redraw $n")
            assertNull(row("remote.scroll", scrollCmd(n, true)), "scroll up $n")
            assertNull(row("remote.scroll", scrollCmd(n, false)), "scroll down $n")
        }
        for (f in folders) {
            assertNull(row("git.status", gitStatusCmd(f)), "git.status $f")
            assertNull(row("probe.transcript", transcriptProbeCmd(f, "0b1c2d3e-1111-2222-3333-444455556666")), "transcript $f")
        }
        assertNull(row("health", "echo pong"))
        assertNull(row("logship", LogShipper.remoteAppendCommand("android-0123456789abcdef")))
        assertNull(row("logship", LogShipper.remoteAppendCommand("desktop-d14d0402")))
        assertNull(row("flags", BootstrapScript.FLAGS_ONLY_COMMAND))
    }

    /** B1b's advice (D5): a data-dependent refusal is a client pre-scan refusal (Stage A), the same rule Go returns. */
    @Test
    fun hostileNamesAreRefusedExactlyAsTheReference() {
        for (n in listOf("claude-server-split-window")) {
            assertEquals("text:split-window", row("probe.has-session", TmuxProbes.hasSessionCmd(n)))
            assertEquals("text:split-window", row("redraw", TmuxProbes.refreshCmd(n)))
            assertEquals("text:split-window", row("remote.scroll", scrollCmd(n, true)))
            assertEquals("text:split-window", row("reconcile", ManifestCommands.reconcileAll(names + n)))
        }
        val inj = "claude-server-a;tmux new -d"
        assertEquals("tmux-verb:new", row("probe.has-session", TmuxProbes.hasSessionCmd(inj)))
        assertEquals("tmux-verb:new", row("redraw", TmuxProbes.refreshCmd(inj)))
        assertEquals("tmux-verb:new", row("remote.scroll", scrollCmd(inj, true)))
        assertEquals("text:split-window", row("git.status", gitStatusCmd("~/split-window")))
        assertEquals("text:kill -", row("git.status", gitStatusCmd("~/kill -9")))
        assertEquals("tmux-verb:new", row("git.status", gitStatusCmd("~/x;tmux new")))
        assertEquals("text:split-window", row("probe.transcript", transcriptProbeCmd("~/split-window", "u")))
        assertEquals("text:kill -", row("probe.transcript", transcriptProbeCmd("~/kill -9", "u")))
        assertEquals("tmux-verb:new", row("probe.transcript", transcriptProbeCmd("~/x;tmux new", "u")))
    }

    // ---- rpc.cmd (batch B7, vectors 65-67) ----

    private fun check(tag: String, cmd: String, stdin: Int = 0) =
        CrpPrescan.check(tag, cmd, "exec", buildJsonObject { }, ByteArray(stdin), 1 shl 20)

    @Test
    fun rulesAndTemplatesAreTheOnesOfTheVectors() {
        val rules = CrpGolden.expect(CrpGolden.byNumber("65"))["rules"]!!.jsonObject
        assertEquals(DenyScan.RPC_TAGS, rules.keys)
        assertEquals(TaggedExec.CMD, CrpPrescan.RULES.filterValues { it.feature }.keys)
        assertEquals(TaggedExec.WRITES.keys, CrpPrescan.RULES.filterValues { it.template }.keys)
        assertEquals(TaggedExec.ALL + "flags", CrpPrescan.RULES.filterValues { !it.feature }.keys)
        for ((tag, r) in rules) {
            fun f(name: String) = r.jsonObject[name]!!.jsonPrimitive.content
            val mine = CrpPrescan.RULES.getValue(tag)
            assertEquals(
                listOf(f("stdin"), f("stdout"), f("template"), f("exp"), f("feature")),
                listOf(mine.stdin, mine.stdout, mine.template, mine.exp, mine.feature).map { it.toString() }, tag,
            )
        }
        val texts = CrpGolden.expect(CrpGolden.byNumber("66"))["templates"]!!.jsonObject
        assertEquals(texts.mapValues { (_, v) -> v.jsonArray.map { it.jsonPrimitive.content } }, CmdTemplates.ALL)
    }

    @Test
    fun vectors66And67EveryCaseGetsItsRule() {
        assertTrue(cases("66").size > 50 && cases("67").size > 50)
        for (c in cases("66") + cases("67")) {
            val stdin = c["stdin"]?.jsonPrimitive?.content?.toInt() ?: 0
            val tag = c["tag"]!!.jsonPrimitive.content
            val rule = CrpPrescan.RULES.getValue(tag)
            val want = when {
                stdin > CrpPrescan.MAX_STDIN -> "size" // checked before the rules of a tag
                CrpGolden.str(c["rule"]) == "stdin" && rule.stdin > 0 -> "stdin-size"
                else -> CrpGolden.str(c["rule"])
            }
            assertEquals(want, check(tag, c["cmd"]!!.jsonPrimitive.content, stdin), "$c")
        }
    }

    /** Vector 66 has one changed byte per template; this is every byte of every text outside the holes. */
    @Test
    fun everyByteOfATemplateCounts() {
        val fill = mapOf("Q1" to "'ab'", "Q2" to "'cd'", "P" to "~/'x/CLAUDE.md'", "H1" to "a1".repeat(32), "H0" to "0f".repeat(32), "L" to "a.log")
        val hole = Regex("\\{\\{([A-Z][0-9]?)\\}\\}")
        for ((tag, texts) in CmdTemplates.ALL) for (text in texts) {
            fun render(t: String) = hole.replace(t) { fill.getValue(it.groupValues[1]) }
            assertTrue(CmdTemplates.matches(tag, render(text)), tag)
            val holes = hole.findAll(text).flatMap { it.range }.toSet()
            for (i in text.indices.filter { it !in holes }) {
                val other = if (text[i] == 'q') "z" else "q"
                assertTrue(!CmdTemplates.matches(tag, render(text.replaceRange(i, i + 1, other))), "$tag, byte $i")
            }
        }
    }

    /** `SessionStatusPoller.buildCmd` is a local function: its text is put together from the source here. */
    private fun omcStatusCmd(cwd: String, uuid: String): String {
        val body = src("session/status/SessionStatusPoller.kt").substringAfter("fun buildCmd(").substringBefore("\n        }\n")
        return Regex("append\\((?:\"((?:[^\"\\\\]|\\\\.)*)\"|(safeCwd|safeUuid))\\)").findAll(body).joinToString("") { m ->
            when (m.groupValues[2]) {
                "safeCwd" -> cwd.replace("'", "'\\''")
                "safeUuid" -> uuid.replace("'", "'\\''")
                else -> m.groupValues[1].replace(Regex("\\\\(.)"), "$1")
            }
        }
    }

    private fun reads(name: String, folder: String, uuid: String = "0f8e2c1a-1111-4222-8333-944455556666"): Map<String, Pair<String, String>> = mapOf(
        "ManifestCommands.serverSnapshot" to (TaggedExec.MANIFEST_READ to ManifestCommands.serverSnapshot()),
        "ManifestCommands.closeState" to (TaggedExec.CLOSE_STATE to ManifestCommands.closeState(name)),
        "ManifestCommands.readClosed" to (TaggedExec.CLOSED_LIST to ManifestCommands.readClosed(RecentlyClosed.READ_LIMIT)),
        "TmuxManager.listSessionsCommand" to (TaggedExec.SESS_LIST to TmuxManager.listSessionsCommand()),
        "TmuxManager.freshNameListingCommand" to (TaggedExec.SESS_LIST to TmuxManager.freshNameListingCommand()),
        "RemoteOpsService.paneCwdCmd" to (TaggedExec.PANE_PROBE to RemoteOpsService.paneCwdCmd(name)),
        "ClaudeConfig.paneFolderProbe" to (TaggedExec.PANE_PROBE to ClaudeConfig.paneFolderProbe(name, folder.substringAfterLast('/'))),
        "AccountService.sessionAccountCmd" to (TaggedExec.PANE_PROBE to AccountService.sessionAccountCmd(name)),
        "RemoteDirScan.command" to (TaggedExec.DIR_LIST to RemoteDirScan.command(if (folder == "~/claude-remote") "~" else folder)),
        "RemoteDirScan.fallbackCommand" to (TaggedExec.DIR_LIST to RemoteDirScan.fallbackCommand(if (folder == "~/claude-remote") "~" else folder)),
        "CommandFetcher.SCAN_SCRIPT" to (TaggedExec.CMDS_LIST to CommandFetcher.SCAN_SCRIPT),
        "ClaudeHistoryScanner.buildCommand" to (TaggedExec.HISTORY_LIST to ClaudeHistoryScanner.buildCommand()),
        "AccountService.LIST_ACCOUNTS_QUICK_CMD" to (TaggedExec.ACCOUNTS_LIST to AccountService.LIST_ACCOUNTS_QUICK_CMD),
        "SessionStatusPoller.buildCmd" to (TaggedExec.OMC_STATUS to omcStatusCmd(folder, uuid)),
        "RemoteOpsService.readClaudeMdCmd" to (TaggedExec.CLAUDEMD_READ to RemoteOpsService.readClaudeMdCmd("$folder/CLAUDE.md")),
    )

    @Test
    fun vector65HoldsTheReadsAsTheBuildersRenderThem() {
        val golden = CrpGolden.expect(CrpGolden.byNumber("65"))["builders"]!!.jsonArray.map { it.jsonObject }
        val mine = reads("claude-server-cashy", "~/claude-remote")
        assertEquals(mine.keys, golden.map { CrpGolden.str(it["site"])!! }.toSet())
        assertEquals(TaggedExec.CMD - TaggedExec.WRITES.keys, mine.values.map { it.first }.toSet())
        for (g in golden) assertEquals(CrpGolden.str(g["tag"]) to CrpGolden.str(g["cmd"]), mine[CrpGolden.str(g["site"])] as Pair<String?, String?>?)
    }

    /** Every read with every name and folder; its size is the header's (32 KiB). */
    @Test
    fun readsWithHostileNamesAndFoldersAreAllowed() {
        for (n in names) for (f in folders) for ((site, r) in reads(n, f)) assertNull(check(r.first, r.second), "$site $n $f")
        assertNull(check(TaggedExec.CLAUDEMD_READ, RemoteOpsService.readClaudeMdCmd(ClaudeMdFile.GLOBAL_PATH)))
        // data that spell a denied text are refused before sending: Stage A
        assertEquals("text:split-window", check(TaggedExec.CLOSE_STATE, ManifestCommands.closeState("claude-server-split-window")))
        assertEquals("tmux-verb:new", check(TaggedExec.PANE_PROBE, RemoteOpsService.paneCwdCmd("claude-server-a;tmux new -d")))
    }

    @Test
    fun writesWithHostileNamesAndPathsMatchTheirTemplate() {
        val a = "a1".repeat(32)
        val b = "0f".repeat(32)
        for (n in names) {
            assertNull(check(TaggedExec.FAV_WRITE, ManifestCommands.favoriteWrite(n, add = true)), "add $n")
            assertNull(check(TaggedExec.FAV_WRITE, ManifestCommands.favoriteWrite(n, add = false)), "remove $n")
            assertNull(check(TaggedExec.FAV_MOVE, ManifestCommands.favoriteMove(n, "claude-server-b")), "move from $n")
            assertNull(check(TaggedExec.FAV_MOVE, ManifestCommands.favoriteMove("claude-server-b", n)), "move to $n")
        }
        for (p in folders.map { "$it/CLAUDE.md" } + ClaudeMdFile.GLOBAL_PATH + "~/CLAUDE.md") {
            for (old in listOf(a, b, null)) assertNull(check(TaggedExec.CLAUDEMD_SAVE, RemoteOpsService.saveFileCmd(p, old, b), 32 * 1024), "$p $old")
        }
        for (id in listOf("android-0123456789abcdef", "desktop-d14d0402")) {
            assertNull(check(TaggedExec.LOGSHIP, LogShipper.remoteAppendCommand(id), 16 * 1024), id)
        }
        // what stays with Stage A
        assertEquals("template", check(TaggedExec.CLAUDEMD_SAVE, RemoteOpsService.saveFileCmd("~/a\nb/CLAUDE.md", a, b)))
        assertEquals("template", check(TaggedExec.CLAUDEMD_SAVE, RemoteOpsService.saveFileCmd("~/x/notes.md", a, b)))
        assertEquals("tmux-verb:new", check(TaggedExec.CLAUDEMD_SAVE, RemoteOpsService.saveFileCmd("~/x;tmux new -d/CLAUDE.md", a, b)))
        assertEquals("text:kill -", check(TaggedExec.FAV_WRITE, ManifestCommands.favoriteWrite("claude-server-kill -9", add = true)))
        assertEquals("stdin-size", check(TaggedExec.CLAUDEMD_SAVE, RemoteOpsService.saveFileCmd("~/x/CLAUDE.md", a, b), 32 * 1024 + 1))
    }

    /** KK-04 (a): the session-mutating builders and the StdinScript launcher are refused (they stay Stage A anyway). */
    @Test
    fun mutatingBuildersAndTheStdinLauncherAreRefused() {
        assertEquals("cmd:eval", row("reconcile", StdinScript.EXEC))
        assertNotNull(row("reconcile", ManifestCommands.renameSession("claude-server-a", "claude-server-b")))
        assertNotNull(row("probe.has-session", ManifestCommands.renameCheck("claude-server-a", "claude-server-b")))
        val create = ClaudeConfig.buildFreshCreateCommand(
            "claude-server-a", "~/claude-remote", ClaudeMode.NORMAL, ClaudeModel.DEFAULT, null, nonce = "abc123",
        )
        assertEquals("text:new-session", row("redraw", create))
    }

    // ---- the rules one by one (mutation targets: each rule has a case that only it decides) ----

    @Test
    fun ruleByRule() {
        assertEquals("tag:x", row("x", "echo"))
        assertEquals("text:respawn", row("redraw", "echo respawn"))
        assertEquals("cmdvar", row("redraw", "\$X foo"))
        assertEquals("cmdvar", row("redraw", "A=1 \$X"))
        assertNull(row("redraw", "A=1 `x`"), "` is an operator: x is a new command")
        assertEquals("cmdvar", row("redraw", "'`x`' foo"), "RT-08: a quoted backtick in the command word")
        assertEquals("cmdvar", row("redraw", "\\`x foo"), "RT-08: an escaped backtick in the command word")
        assertNull(row("redraw", "echo \$X"))
        assertEquals("cmd:eval", row("redraw", "true; eval x"))
        assertEquals("cmd:source", row("redraw", "if source f; then :; fi"))
        assertEquals("cmd:kill", row("redraw", "/bin/kill 1"))
        assertEquals("cmd:.", row("redraw", "x && . f"))
        assertNull(row("redraw", "case x in eval) ;; esac"), "a word after case is no command")
        assertNull(row("redraw", "for eval in a; do :; done"), "a word after for is no command")
        assertEquals("tmux-verb:new", row("redraw", "/usr/bin/tmux new"))
        assertEquals("tmux-verb:new", row("redraw", "tm\\ux new"))
        assertEquals("tmux-verb:new", row("redraw", "xargs tmux new"))
        assertEquals("tmux-verb:", row("redraw", "tmux"))
        assertEquals("tmux-verb:", row("redraw", "tmux -u"))
        assertEquals("tmux-flag:-S", row("redraw", "tmux -S /x ls"))
        assertNull(row("redraw", "tmux -u -N list-sessions"))
        assertEquals("tmux-verb:kill-ser", row("redraw", "tmux kill-ser"))
        assertEquals("tmux-verb:new", row("redraw", "tmux list-sessions \\; new"))
        assertEquals("tmux-verb:new", row("redraw", "tmux list-sessions ';' new"))
        assertEquals("tmux-verb:new", row("redraw", "tmux list-sessions foo\\; new"))
        assertNull(row("redraw", "tmux list-sessions\\; list-panes"), "a verb ending in ; separates the next tmux command")
        assertEquals("tmux-verb:new", row("redraw", "tmux list-sessions\\; new"))
        assertNull(row("redraw", "tmux list-sessions';' list-panes"))
        assertNull(row("redraw", "tmux list-sessions 2>/dev/null"))
        assertNull(row("redraw", "tmux list-sessions 2> /dev/null"))
        assertEquals("tmux-flag:-A", row("redraw", "tmux list-sessions -xA"))
        assertEquals("tmux-flag:-g", row("redraw", "tmux show-environment -g"))
        assertEquals("tmux-flag:-A", row("redraw", "tmux show-environment -gA"))
        assertEquals("tmux-args:refresh-client", row("redraw", "tmux refresh-client -C 10,10"))
        assertNull(row("redraw", "tmux refresh-client -t x -S"))
        assertEquals("tmux-args:send-keys", row("redraw", "tmux send-keys -t x -X page-up"))
        assertNull(row("remote.scroll", "tmux send-keys -t x -X page-up"))
        assertEquals("tmux-args:send-keys", row("remote.scroll", "tmux send-keys -t x -X other"))
        assertEquals("tmux-args:send-keys", row("remote.scroll", "tmux send-keys -t x Enter"))
        assertEquals("tmux-args:send-keys", row("remote.scroll", "tmux send-keys -t x Enter page-up"), "RT-02: four words, the third not -X")
        assertEquals("tmux-args:send-keys", row("remote.scroll", "tmux send-keys -X x -X page-up"), "the first word must be -t")
        assertEquals("tmux-verb:new", row("redraw", "sh -c 'tmux new'"))
        assertEquals("cmd:eval", row("redraw", "bash -xc 'eval x'"))
        assertEquals("cmd:eval", row("redraw", "sh -c \"sh -c 'sh -c \\\"eval x\\\"'\""))
        assertEquals("tmux-verb:new", row("redraw", "echo 'tmux new'"), "a tmux inside any string is checked")
        assertNull(row("redraw", "echo 'eval \$x'"), "a string never trips rule 3")
        assertNull(row("redraw", deep(4)))
        assertEquals("depth", row("redraw", deep(5)))
        assertEquals("tmux-verb:new", row("redraw", "x \$(tmux new)"))
        assertEquals("tmux-verb:new", row("redraw", "x `tmux new`"))
        assertEquals("cmd:eval", row("redraw", "(eval x)"))
        assertNull(row("redraw", "(x) \$Y"), "after ) there is no command position")
    }

    private fun deep(n: Int): String {
        var s = "x"
        repeat(n) { s = "'" + s.replace("'", "'\\''") + "'" ; s = "sh -c $s" }
        return s
    }

    /** KK-01 (B1b's correction): a redirection at a command position is not the command word, quoted or not. */
    @Test
    fun redirectionAtCommandPositionKk01() {
        assertNull(row("redraw", "while read -r c; do echo \"\$c\"; done <\"\$CR_F\""))
        assertNull(row("redraw", "while read -r c; do echo \"\$c\"; done < \"\$CR_F\""))
        assertNull(row("redraw", "if true; then :; fi 2>\"\$E\""))
        assertNull(row("redraw", "{ echo; } >\"\$F\""))
        assertNull(row("redraw", ">\"\$F\" echo x"))
        assertNull(row("redraw", "cat << \$EOF"), "a lone heredoc operator names its target")
        assertEquals("cmdvar", row("redraw", "{ :; } >| \$F"), "| is an operator: the next word is a command")
        assertNull(row("redraw", "<< \$EOF"), "a lone << names its target (REDIR_OP, not REDIR)")
        assertNull(row("redraw", "<<< \$W"))
        assertEquals("cmdvar", row("redraw", "< f \$X"))
        assertEquals("cmdvar", row("redraw", "\">\$X\""), "a quoted > is no redirection")
        assertEquals("cmdvar", row("redraw", ">'' \$X"), "`>''` names its own (empty) target: the next word is the command")
        assertEquals("cmd:eval", row("redraw", "> f eval x"), "the word after the target is the command")
        assertNull(row("redraw", "\\>x \$Y"), "an escaped > is a plain word that takes the command position")
    }
}
