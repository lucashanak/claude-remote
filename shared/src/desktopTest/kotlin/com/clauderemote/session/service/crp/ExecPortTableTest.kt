package com.clauderemote.session.service.crp

import com.clauderemote.session.service.crp.layer.TaggedExec
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * B2a C5 (spec §9.3, KK-04, KK-17, KH-20): the port table of every exec call site, GENERATED from the sources — a site is
 * any call of `execRun(`/`execRead(` (whatever its receiver, or none) and any `.run(` (`RemoteExec.run`, or `.runAs(`, the same call named for the channel log: `exec.run(`,
 * `routed.run(`, a `PooledRemoteExec(...)` `.run(` also across a line break), outside comments and the definitions. A
 * `.run(` that is no exec is named in [NOT_EXEC_RUN] by its receiver (dodatek B2a-2 P9, RT-6: the scan goes by the call,
 * never by the receiver's name — a new `e.run(` is a new row). Since B7 batch 3 `CrpFirst.read(` (the reads outside the
 * registry) and `crpWriteOnly(` (the log) are sites too. Each site is either tagged with a tag of [TaggedExec] (it may
 * ride CRP) or Stage A (never CRP). A new site, a moved tag or a tag on a writing builder fails here with the regenerated
 * table to review and paste.
 *
 * KK-04 (a): each of the 7 read-only probes has one tagged site and every tag of [TaggedExec.CMD] has one; (b): of the
 * sites that send a writing builder only the four writes of [TaggedExec.WRITES] carry a tag, each its own; rename,
 * tombstones, close, launch, install and restore never do. KH-20: no other tagged site sends stdin or a `StdinScript`.
 */
class ExecPortTableTest {
    private val roots = listOf(
        "src/commonMain/kotlin", "src/desktopMain/kotlin", "src/androidMain/kotlin",
        "../androidApp/src/main/kotlin", "../desktopApp/src/main/kotlin",
    ).map { File(it) }.filter { it.isDirectory }

    private val site = Regex("""\bexec(?:Run|Read)\(|\bCrpFirst\.read\(|\bcrpWriteOnly\(|\.run(?:As)?\(""")
    /** A definition (`fun execRun(`, `fun CoroutineScope.run(`): the line before the name ends in `fun ` [+ receiver.]. */
    private val definition = Regex("""\bfun\s+(?:[\w.<>]+)?$""")
    private val receiver = Regex("""([A-Za-z_]\w*)\s*\??$""")

    private data class Site(val file: String, val fn: String, val text: String) {
        /** `CrpFirst.read` and `crpWriteOnly` cannot be called without a tag; it may stand second, without its name. */
        val crpOnly: Boolean = text.startsWith("CrpFirst.read(") || text.startsWith("crpWriteOnly(")
        val tag: String? = (Regex("""\btag\s*=\s*(?:com\.clauderemote\.session\.service\.crp\.layer\.)?TaggedExec\.([A-Z_]+)""").find(text)
            ?: Regex("""^[\w.]+\(\s*[\w.]+,\s*TaggedExec\.([A-Z_]+)""").find(text).takeIf { crpOnly })?.groupValues?.get(1)
        /** P9 (RK-8): a tag that is not a literal `TaggedExec.<CONST>` (a variable, a string). */
        val looseTag: Boolean = (crpOnly || Regex("""\btag\s*=(?!=)""").containsMatchIn(text)) && tag == null
    }

    /** The call's text: from the site to the balanced closing parenthesis of its call (the `.run(` of a PooledRemoteExec). */
    private fun callText(s: String, m: MatchResult): String {
        var i = m.range.last   // the '(' that ends the match: the call's own parenthesis
        var depth = 0
        while (i < s.length) {
            when (s[i]) { '(' -> depth++; ')' -> { depth--; if (depth == 0) return s.substring(m.range.first, i + 1) } }
            i++
        }
        return s.substring(m.range.first)
    }

    private fun isComment(s: String, at: Int): Boolean {
        val lineStart = s.lastIndexOf('\n', at) + 1
        val head = s.substring(lineStart, at).trimStart()
        return head.startsWith("//") || head.startsWith("*") || head.startsWith("/*") || s.substring(lineStart, at).contains("//")
    }

    private fun enclosingFun(s: String, at: Int): String =
        Regex("""fun\s+(?:<[^>]*>\s*)?(?:[A-Za-z_][\w.]*\.)?([A-Za-z_]\w*)\s*\(""").findAll(s.substring(0, at)).lastOrNull()?.groupValues?.get(1) ?: "?"

    /** The receiver of a `.run(` match ([m] at its dot), or null (a call's result, a line break before the dot). */
    private fun receiverOf(s: String, m: MatchResult): String? =
        if (!m.value.startsWith(".")) null
        else receiver.find(s.substring(s.lastIndexOf('\n', m.range.first) + 1, m.range.first))?.groupValues?.get(1)

    private fun matches(): List<Triple<File, String, MatchResult>> = roots.flatMap { root ->
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }.flatMap { f ->
            val s = f.readText()
            site.findAll(s).filter { m ->
                !isComment(s, m.range.first) && !definition.containsMatchIn(s.substring(s.lastIndexOf('\n', m.range.first) + 1, m.range.first))
            }.map { m -> Triple(f.relativeTo(root), s, m) }.toList()
        }
    }

    private fun sites(): List<Site> = matches().filter { (_, s, m) -> receiverOf(s, m) !in NOT_EXEC_RUN }
        .map { (f, s, m) -> Site(f.path, enclosingFun(s, m.range.first), callText(s, m)) }

    private fun table(): String {
        val seen = HashMap<String, Int>()
        return sites().joinToString("\n") { st ->
            val key = "${st.file.substringAfterLast('/')}#${st.fn}"
            val n = seen.merge(key, 1, Int::plus)!!
            "$key${if (n > 1) "#$n" else ""} ${st.tag?.let { TAG_WORDS[it] ?: "?$it" } ?: "stage-a"}"
        }
    }

    @Test
    fun thePortTableIsTheGeneratedOne() {
        val got = table()
        if (got != EXPECTED.trimIndent()) fail("the exec port table changed — review every line, then paste:\n$got")
    }

    /** P9 (RK-8): a site's tag is a literal `TaggedExec.<CONST>`, never a variable or a string the table cannot read. */
    @Test
    fun everyTagIsALiteralOfTaggedExec() {
        assertEquals(emptyList(), sites().filter { it.looseTag }.map { "${it.file}#${it.fn}: ${it.text.take(120)}" })
    }

    /**
     * P9 (RT-6, M26): the scan goes by the call — a `.run(` under any receiver name is a site unless its receiver is one of
     * the few known non-exec `.run(` ([NOT_EXEC_RUN]); each of those still exists (the list cannot rot), and the pattern
     * finds a site under a new name.
     */
    @Test
    fun theScanGoesByTheCallNotByTheReceiversName() {
        val skipped = matches().mapNotNull { (_, s, m) -> receiverOf(s, m)?.takeIf { it in NOT_EXEC_RUN } }.toSet()
        assertEquals(NOT_EXEC_RUN, skipped, "every non-exec receiver named here is still in the sources")
        val probe = "suspend fun x(e: RemoteExec) = e.run(id, \"tmux ls\", tag = TaggedExec.HEALTH)"
        assertEquals(listOf(".run("), site.findAll(probe).map { it.value }.toList(), "e.run( is a site")
        assertTrue("ConnectionRegistry.kt#execRead" in table() && Regex("""ConnectionRegistry\.kt#execRun#\d+ stage-a""").containsMatchIn(table()),
            "the registry's own routed.run( are rows too")
    }

    @Test
    fun theSevenTagsAreTheTaggedSitesKk04a() {
        val tagged = sites().mapNotNull { it.tag }.map { TAG_WORDS.getValue(it) }
        assertEquals(TaggedExec.ALL + TaggedExec.CMD, tagged.toSet(), "every tag has its site and no other tag rides CRP")
        assertEquals(TaggedExec.ALL.toList().sorted(), tagged.filter { it in TaggedExec.ALL }.sorted(), "one site per tag of the seven")
        // the seven keep today's rules, which only the registry has; `CrpFirst.read` is for reads
        for (st in sites().filter { it.crpOnly }) {
            val tag = TAG_WORDS.getValue(st.tag!!)
            assertTrue(tag in TaggedExec.CMD, "${st.file}#${st.fn}: $tag")
            assertEquals(st.text.startsWith("crpWriteOnly("), tag in TaggedExec.WRITES, "${st.file}#${st.fn}: $tag")
        }
    }

    /** C-6 of batch 3: it forgets tabs by what it reads, so it asks Stage A only. */
    @Test
    fun thePruneOfStaleTabsIsStageA() {
        assertEquals(listOf(null), sites().filter { it.fn == "pruneStaleTabs" }.map { it.tag })
    }

    @Test
    fun noWritingBuilderAndNoStdinIsTaggedKk04bKh20() {
        // a builder, a stdin -> the tags that may send it
        val writers = mapOf(
            "favoriteWrite" to setOf("FAV_WRITE"), "favoriteMove" to setOf("FAV_MOVE"), "saveFileCmd" to setOf("CLAUDEMD_SAVE"),
            "remoteAppendCommand" to setOf("LOGSHIP"), "stdin =" to setOf("CLAUDEMD_SAVE", "LOGSHIP"),
        ) + listOf(
            "renameSession", "renameCheck", "clearTombstone", "writeTombstone", "StdinScript", "INSTALL_RESTORE_EXEC",
            "buildFreshCreateCommand", "kill-session",
        ).associateWith { emptySet() }
        for (st in sites().filter { it.tag != null }) {
            for ((w, tags) in writers) assertTrue(w !in st.text || st.tag in tags, "${st.file}#${st.fn} is tagged ${st.tag} but sends $w")
        }
        // the three writes with a builder in the call go with their tag from every site
        for (w in listOf("favoriteWrite", "favoriteMove", "saveFileCmd")) {
            assertEquals(writers.getValue(w).toList(), sites().filter { w in it.text }.map { it.tag }, w)
        }
        // and every writing builder of the table's sites goes Stage A
        val stageA = sites().filter { it.tag == null }.joinToString("\n") { it.text }
        for (w in listOf("renameSession", "renameCheck", "clearTombstone", "INSTALL_RESTORE_EXEC")) {
            assertTrue(w in stageA, "$w is sent by a Stage A site")
        }
    }

    @Test
    fun theScannerFindsMultilineAndBareExecSitesKk17() {
        val t = table()
        assertTrue(Regex("""SessionPersistenceService\.kt#\w+ stage-a""").containsMatchIn(t))
        assertTrue("ServerBootstrap.kt#" in t, "exec.run( of ServerBootstrap")
        assertTrue("CrdInstallService.kt#" in t, "exec.run( of CrdInstallService")
        // the multiline `PooledRemoteExec(UngatedExecChannels { sess })\n.run(` of the restore installer
        val restore = sites().filter { it.file.endsWith("SessionPersistenceService.kt") && "INSTALL_RESTORE_EXEC" in it.text }
        assertEquals(2, restore.size, "both restore install sites (tab session and exec transport)")
        assertTrue(sites().none { it.text.startsWith("fun ") }, "no definition counted")
    }

    private companion object {
        /**
         * Receivers whose `.run(` is no exec: `ChannelOpen`'s opener task (`Open.run`), `SshSessionHelper`'s fallback
         * runner (it hands a block a session), the Jarvis undo guard (`InFlight.run`), the App's
         * Connect all (`ConnectAllRun.run`: it runs a block that goes to the orchestrator).
         */
        val NOT_EXEC_RUN = setOf("open", "fallbackRunner", "jarvisUndoInFlight", "connectAllRun", "onePairing")

        val TAG_WORDS = mapOf(
            "RECONCILE" to TaggedExec.RECONCILE, "GIT_STATUS" to TaggedExec.GIT_STATUS, "HEALTH" to TaggedExec.HEALTH,
            "REDRAW" to TaggedExec.REDRAW, "HAS_SESSION" to TaggedExec.HAS_SESSION, "TRANSCRIPT" to TaggedExec.TRANSCRIPT,
            "SCROLL" to TaggedExec.SCROLL,
            "MANIFEST_READ" to TaggedExec.MANIFEST_READ, "CLOSE_STATE" to TaggedExec.CLOSE_STATE, "CLOSED_LIST" to TaggedExec.CLOSED_LIST,
            "SESS_LIST" to TaggedExec.SESS_LIST, "PANE_PROBE" to TaggedExec.PANE_PROBE, "DIR_LIST" to TaggedExec.DIR_LIST,
            "CMDS_LIST" to TaggedExec.CMDS_LIST, "HISTORY_LIST" to TaggedExec.HISTORY_LIST, "ACCOUNTS_LIST" to TaggedExec.ACCOUNTS_LIST,
            "OMC_STATUS" to TaggedExec.OMC_STATUS, "CLAUDEMD_READ" to TaggedExec.CLAUDEMD_READ,
            "FAV_WRITE" to TaggedExec.FAV_WRITE, "FAV_MOVE" to TaggedExec.FAV_MOVE, "CLAUDEMD_SAVE" to TaggedExec.CLAUDEMD_SAVE,
            "LOGSHIP" to TaggedExec.LOGSHIP,
        )

        const val EXPECTED = """
            TmuxManager.kt#scanSessions sess.list
            TmuxManager.kt#freshNameListing sess.list
            ClaudeHistoryScanner.kt#scan history.list
            CommandFetcher.kt#fetchCommands cmds.list
            SessionOrchestrator.kt#logOverCrd logship
            SessionOrchestrator.kt#shipLogChunk stage-a
            SessionOrchestrator.kt#live manifest.read
            SessionOrchestrator.kt#pruneStaleTabs stage-a
            SessionOrchestrator.kt#abandonOwnSession stage-a
            SessionOrchestrator.kt#runFreshCreate stage-a
            SessionOrchestrator.kt#runFreshCreate#2 stage-a
            SessionOrchestrator.kt#forgetSession fav.write
            SessionOrchestrator.kt#forgetSession#2 fav.move
            SessionOrchestrator.kt#forgetSession#3 stage-a
            SessionOrchestrator.kt#voiceRun stage-a
            SessionOrchestrator.kt#readClosedRecords closed.list
            SessionOrchestrator.kt#restoreClosed stage-a
            SessionOrchestrator.kt#fetchCommands cmds.list
            SessionOrchestrator.kt#restartClaude stage-a
            SessionOrchestrator.kt#confirmOwnerAfterSwitch stage-a
            SessionOrchestrator.kt#folderForRestart pane.probe
            SessionOrchestrator.kt#switchJarvisAccountNow stage-a
            SessionOrchestrator.kt#switchSessionAccountNow stage-a
            AccountService.kt#listAccountsQuick accounts.list
            AccountService.kt#readSessionAccountSlug pane.probe
            ClaudeControlService.kt#sendCheckedReplyTimed stage-a
            ClaudeControlService.kt#sendCheckedReplyTimed#2 stage-a
            ClaudeControlService.kt#typedBefore stage-a
            ClaudeControlService.kt#dialogExec stage-a
            ClaudeControlService.kt#dialogWaits stage-a
            ConnectionRegistry.kt#execRun stage-a
            ConnectionRegistry.kt#execRun#2 stage-a
            ConnectionRegistry.kt#execRun#3 stage-a
            ConnectionRegistry.kt#execRun#4 stage-a
            ConnectionRegistry.kt#execRead stage-a
            ConnectionRegistry.kt#execRead#2 stage-a
            GitStatusService.kt#probeGitStatusOnce git.status
            HeavyTransfers.kt#execHeavy stage-a
            RemoteOpsService.kt#tmuxScroll remote.scroll
            RemoteOpsService.kt#tmuxPaneMatchesCwd pane.probe
            RemoteOpsService.kt#upload stage-a
            RemoteOpsService.kt#readClaudeMd claudemd.read
            RemoteOpsService.kt#saveClaudeMd claudemd.save
            ServerBootstrap.kt#installSessionOps stage-a
            ServerBootstrap.kt#execText stage-a
            ServerHealthService.kt#startServerLatencyPolling health
            SessionPersistenceService.kt#newExecReconciler reconcile
            SessionPersistenceService.kt#fetchSessionsFromServer manifest.read
            SessionPersistenceService.kt#gone close.state
            SessionPersistenceService.kt#ensureRestoreService stage-a
            SessionPersistenceService.kt#ensureRestoreService#2 stage-a
            SessionPersistenceService.kt#pushSessionsToServer stage-a
            SessionPersistenceService.kt#clearTombstone stage-a
            SessionPersistenceService.kt#cleanupViaExec stage-a
            SessionPersistenceService.kt#closeOnSession stage-a
            SessionPersistenceService.kt#renameTmuxSession stage-a
            SessionPersistenceService.kt#renameCheck stage-a
            TmuxProbes.kt#refreshTmuxClient redraw
            TmuxProbes.kt#probeTmuxSession probe.has-session
            TmuxProbes.kt#probeTranscriptExists probe.transcript
            UsageService.kt#fetchTokensOnce stage-a
            UsageService.kt#startServerRateLimitPolling stage-a
            UsageService.kt#fetchRateLimitsOnce stage-a
            CrdInstallService.kt#runOnce stage-a
            CrdInstallService.kt#registryExec stage-a
            NetAdmin.kt#once stage-a
            Pairing.kt#pair stage-a
            SshNetExec.kt#run stage-a
            SshNetExec.kt#settle stage-a
            SessionStatusPoller.kt#buildCmd omc.status
            App.kt#scanRemoteFolders dir.list
            App.kt#scanRemoteFolders#2 dir.list
            VoiceAssistant.kt#prepare stage-a
            VoiceAssistant.kt#call stage-a
        """
    }
}
