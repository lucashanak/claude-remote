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
 * never by the receiver's name — a new `e.run(` is a new row). Each site is either
 * tagged with one of the 7 tags of [TaggedExec] (it may ride CRP) or Stage A (never CRP). A new site, a moved tag or a
 * tag on a writing builder fails here with the regenerated table to review and paste.
 *
 * KK-04 (a): the tagged sites are exactly the 7 read-only probes; (b): no site that sends a writing builder (rename,
 * favorites, tombstones, close, launch, install, restore) carries a tag. KH-20: no tagged site sends stdin or a
 * `StdinScript`. `logship` stays Stage A (dodatek B2a-1).
 */
class ExecPortTableTest {
    private val roots = listOf(
        "src/commonMain/kotlin", "src/desktopMain/kotlin", "src/androidMain/kotlin",
        "../androidApp/src/main/kotlin", "../desktopApp/src/main/kotlin",
    ).map { File(it) }.filter { it.isDirectory }

    private val site = Regex("""\bexec(?:Run|Read)\(|\.run(?:As)?\(""")
    /** A definition (`fun execRun(`, `fun CoroutineScope.run(`): the line before the name ends in `fun ` [+ receiver.]. */
    private val definition = Regex("""\bfun\s+(?:[\w.<>]+)?$""")
    private val receiver = Regex("""([A-Za-z_]\w*)\s*\??$""")

    private data class Site(val file: String, val fn: String, val text: String) {
        val tag: String? = Regex("""tag\s*=\s*(?:com\.clauderemote\.session\.service\.crp\.layer\.)?TaggedExec\.([A-Z_]+)""")
            .find(text)?.groupValues?.get(1)
        /** P9 (RK-8): a `tag =` that is not a literal `TaggedExec.<CONST>` (a variable, a string). */
        val looseTag: Boolean = Regex("""\btag\s*=(?!=)""").containsMatchIn(text) && tag == null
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
        assertEquals(TaggedExec.ALL.toSet(), tagged.toSet(), "every tag has its site and no other tag rides CRP")
        assertEquals(7, tagged.size, "one site per tag: $tagged")
        assertTrue("logship" !in tagged, "logship stays Stage A")
    }

    @Test
    fun noWritingBuilderAndNoStdinIsTaggedKk04bKh20() {
        val writers = listOf(
            "renameSession", "renameCheck", "favoriteWrite", "favoriteMove", "clearTombstone", "writeTombstone", "StdinScript",
            "INSTALL_RESTORE_EXEC", "buildFreshCreateCommand", "kill-session", "stdin =", "remoteAppendCommand",
        )
        for (st in sites().filter { it.tag != null }) {
            for (w in writers) assertTrue(w !in st.text, "${st.file}#${st.fn} is tagged ${st.tag} but sends $w")
        }
        // and every writing builder of the table's sites goes Stage A
        val stageA = sites().filter { it.tag == null }.joinToString("\n") { it.text }
        for (w in listOf("renameSession", "renameCheck", "favoriteWrite", "favoriteMove", "clearTombstone", "INSTALL_RESTORE_EXEC")) {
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
        val NOT_EXEC_RUN = setOf("open", "fallbackRunner", "jarvisUndoInFlight", "connectAllRun")

        val TAG_WORDS = mapOf(
            "RECONCILE" to TaggedExec.RECONCILE, "GIT_STATUS" to TaggedExec.GIT_STATUS, "HEALTH" to TaggedExec.HEALTH,
            "REDRAW" to TaggedExec.REDRAW, "HAS_SESSION" to TaggedExec.HAS_SESSION, "TRANSCRIPT" to TaggedExec.TRANSCRIPT,
            "SCROLL" to TaggedExec.SCROLL,
        )

        const val EXPECTED = """
            SessionOrchestrator.kt#shipLogChunk stage-a
            SessionOrchestrator.kt#readServerSnapshot stage-a
            SessionOrchestrator.kt#pruneStaleTabs stage-a
            SessionOrchestrator.kt#abandonOwnSession stage-a
            SessionOrchestrator.kt#runFreshCreate stage-a
            SessionOrchestrator.kt#runFreshCreate#2 stage-a
            SessionOrchestrator.kt#forgetSession stage-a
            SessionOrchestrator.kt#forgetSession#2 stage-a
            SessionOrchestrator.kt#forgetSession#3 stage-a
            SessionOrchestrator.kt#voiceRun stage-a
            SessionOrchestrator.kt#restoreClosed stage-a
            SessionOrchestrator.kt#fetchCommands stage-a
            SessionOrchestrator.kt#restartClaude stage-a
            SessionOrchestrator.kt#confirmOwnerAfterSwitch stage-a
            SessionOrchestrator.kt#folderForRestart stage-a
            SessionOrchestrator.kt#switchJarvisAccountNow stage-a
            SessionOrchestrator.kt#switchSessionAccountNow stage-a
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
            RemoteOpsService.kt#upload stage-a
            RemoteOpsService.kt#readClaudeMd stage-a
            RemoteOpsService.kt#saveClaudeMd stage-a
            ServerBootstrap.kt#installSessionOps stage-a
            ServerBootstrap.kt#execText stage-a
            ServerHealthService.kt#startServerLatencyPolling health
            SessionPersistenceService.kt#newExecReconciler reconcile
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
            VoiceAssistant.kt#prepare stage-a
            VoiceAssistant.kt#call stage-a
        """
    }
}
