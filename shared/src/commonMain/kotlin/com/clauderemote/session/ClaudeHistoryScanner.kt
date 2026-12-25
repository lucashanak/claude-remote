package com.clauderemote.session

import com.clauderemote.connection.SshSessionHelper
import com.clauderemote.model.ClaudeHistorySession
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.crp.layer.CrpFirst
import com.clauderemote.session.service.crp.layer.ProbeAnswers
import com.clauderemote.session.service.crp.layer.TaggedExec
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Discovers past Claude Code conversations on a server by scanning the
 * on-disk transcripts under `~/.claude/projects/<encoded-cwd>/<uuid>.jsonl`.
 *
 * Unlike tmux discovery (TmuxManager), this finds "orphaned" sessions whose
 * pane no longer exists — they are still resumable via `claude --resume <uuid>`.
 *
 * The `<encoded-cwd>` directory name is a LOSSY slash→dash encoding, so we do
 * NOT decode it; instead we read the real `cwd` out of the JSONL itself.
 */
object ClaudeHistoryScanner {

    /** Cap: only the most-recently-modified N transcripts are scanned. */
    private const val MAX_TRANSCRIPTS = 50

    /** The whole scan of one server, whichever way it goes: 7.5 s measured over 366 transcripts on a loaded box. */
    private const val SCAN_MS = 30_000L

    /**
     * The last line of the output, printed only when no program behind the list was killed or could not run. Without it
     * transcripts or previews may be missing. A transcript jq cannot read is no such case.
     */
    internal const val END = "__CR_HISTORY_END__"

    /** Lines of a transcript searched for its cwd. */
    private const val CWD_HEAD_LINES = 40

    /**
     * Strict UUID regex — `[0-9a-fA-F-]{36}`. Rejects any uuid value that
     * could be used for shell injection. Files whose basename doesn't match are
     * silently skipped.
     */
    private val UUID_REGEX = Regex("^[0-9a-fA-F\\-]{36}$")

    /**
     * Result of a scan: the capped list plus the server's total transcript count
     * (before the cap) so the UI can show "Showing N of M".
     */
    data class ScanResult(
        val sessions: List<ClaudeHistorySession>,
        /** Total number of transcripts found before the [MAX_TRANSCRIPTS] cap. */
        val totalCount: Int,
        /** Nothing of an answer came: an empty list that says nothing about the server's transcripts. */
        val failed: Boolean = false,
        /** The whole list. false = sessions may be missing in it, or the server did not answer at all. */
        val complete: Boolean = !failed,
    )

    /**
     * Scan [server] for recent Claude transcripts. Returns sessions newest-first.
     * An answer of crd without [END] is asked for once more on Stage A. When that has none either, or the time is up, the
     * result is what came from both, not [ScanResult.complete]; with nothing at all it is [ScanResult.failed]. Never throws
     * but for its own cancellation.
     */
    suspend fun scan(server: SshServer): ScanResult = withContext(Dispatchers.IO) {
        val cmd = buildCommand()
        var cut = ""
        val overSsh = StringBuffer()
        val out = try {
            withTimeoutOrNull(SCAN_MS) {
                CrpFirst.read(
                    server.id, tag = TaggedExec.HISTORY_LIST, cmd = cmd, totalMs = SCAN_MS,
                    // a list cut short on either way says nothing about the other: never a parity mismatch
                    negative = ProbeAnswers(negative = { o -> (!isWhole(o)).also { if (it) cut = o } }, positive = { false }),
                ) { leftMs ->
                    SshSessionHelper.withSession(server, timeout = minOf(8_000, leftMs).toInt()) { sess -> exec(sess, cmd, leftMs, overSsh) }
                    overSsh.toString()
                }
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
        // the last line of a broken read may be cut in the middle of a path
        parse(server, out?.takeIf(::isWhole) ?: (overSsh.toString().substringBeforeLast('\n', "") + "\n" + cut))
            .let { if (!it.complete && it.totalCount == 0 && it.sessions.isEmpty()) it.copy(failed = true) else it }
    }

    private fun isWhole(out: String): Boolean = out.lineSequence().any { it == END }

    private suspend fun exec(session: Session, command: String, leftMs: Long, into: StringBuffer) {
        val channel = session.openChannel("exec") as ChannelExec
        channel.setCommand(command)
        channel.inputStream = null
        val input = channel.inputStream
        try {
            com.clauderemote.connection.ChannelMeter.connect(channel, CrpFirst.openMs(leftMs, 8_000), "history")
            runInterruptible {
                val reader = input.bufferedReader()
                val buf = CharArray(8192)
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    into.append(buf, 0, n)
                }
            }
        } finally {
            try { channel.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * Remote discovery command. Bounded to the [MAX_TRANSCRIPTS] most recent
     * transcripts by mtime. Output format:
     *
     *   TOTAL:<n>            ← total transcript count before cap
     *   <uuid>\t<mtime>\t<cwd>\t<preview>   ← one line per file
     *   __CR_HISTORY_END__   ← [END]
     *
     * Performance: cwd is read from the first [CWD_HEAD_LINES] lines only. Preview uses `tail -n 40`
     * to avoid slurping large transcripts, then a single combined `jq` pass
     * for both fields. Only `<project>/<uuid>.jsonl` is a conversation: the subagents' transcripts lie deeper and
     * outnumber them twenty to one, so they are left out before TOTAL and the cap.
     *
     * Shell escaping: all user-influenceable paths that reach a shell are
     * wrapped with single-quote escaping (the `'path'` → `'\''` idiom used
     * throughout the codebase).
     */
    internal fun buildCommand(): String = buildString {
        append("D=\"\$HOME/.claude/projects\"; ")
        append("[ -d \"\$D\" ] || { echo $END; exit 0; }; ")
        // What a pipe hides from its shell goes to fd 3: from 126 on a program was killed, ran out of memory or did not start.
        // 141 is SIGPIPE, the reader had enough. The list itself goes to fd 4, the real output. A lone "." = all of it was
        // written and nobody was lost.
        append("k() { [ \$1 -lt 126 ] || [ \$1 = 141 ] || echo x >&3; }; ")
        append("{ K=\$( { ")

        // Emit total count before applying the cap so the UI can show
        // "Showing 50 of N" when older transcripts are hidden.
        val find = "find \"\$D\" -mindepth 2 -maxdepth 2 -type f -name '*.jsonl'"
        val uuidOnly = "grep -E '/[0-9a-fA-F-]{36}\\.jsonl\$'"
        append("ALL=\$({ $find 2>/dev/null; k \$?; } | $uuidOnly) || k \$?; ")
        // no conversation at all: only when find could look into every directory
        append("[ -n \"\$ALL\" ] || find \"\$D\" -mindepth 2 -maxdepth 2 >/dev/null 2>&1 || k 126; ")
        append("TOTAL=\$(printf '%s\\n' \"\$ALL\" | grep -c .) || k \$?; ")
        append("printf 'TOTAL:%s\\n' \"\$TOTAL\"; ")

        // Sort by mtime descending, take cap. GNU find -printf first; stat fallback (its tab by printf: bash's echo
        // prints "\t" as two characters).
        val newest = "{ sort -rn; k \$?; } | { head -n $MAX_TRANSCRIPTS; k \$?; } | cut -f2-) || k \$?; "
        append("FILES=\$({ $find -printf '%T@\\t%p\\n' 2>/dev/null; k \$?; } | { $uuidOnly; k \$?; } | $newest")
        append("if [ -z \"\$FILES\" ]; then ")
        append("FILES=\$(printf '%s\\n' \"\$ALL\" ")
        append("| while IFS= read -r f; do ")
        append("printf '%s\\t%s\\n' \"\$(stat -c '%Y' \"\$f\" 2>/dev/null || stat -f '%m' \"\$f\" 2>/dev/null || echo 0)\" \"\$f\"; ")
        append("done | $newest")
        append("fi; ")

        // One path per line, read as a line: `IFS=$(printf '\n')` leaves IFS empty (the substitution strips the
        // newline), and zsh never splits an unquoted $FILES — either way the whole list was one missing file.
        append("printf '%s\\n' \"\$FILES\" | { while IFS= read -r f; do ")
        append("[ -f \"\$f\" ] || continue; ")
        append("U=\${f##*/}; U=\${U%.jsonl}; ")
        append("MT=\$(stat -c '%Y' \"\$f\" 2>/dev/null || stat -f '%m' \"\$f\" 2>/dev/null || echo 0); ")
        // cwd: the one the project directory is named after (Claude turns every character but a letter or a digit into
        // "-"), else the first one. Claude starts a transcript with entries that carry none (mode, snapshots), and a
        // row without a cwd is dropped by [parse].
        append("P=\${f%/*}; ")
        append("CWD=\$({ head -n $CWD_HEAD_LINES \"\$f\" 2>/dev/null; k \$?; } | jq -nrR --arg p \"\${P##*/}\" '")
        append("[inputs | fromjson? | .cwd? | strings | select(.!=\"\")] ")
        append("| (map(select(gsub(\"[^a-zA-Z0-9]\";\"-\")==\$p)) + .)[0] // empty | split(\"\\n\")[0]' 2>/dev/null) || k \$?; ")
        // preview: tail to avoid reading multi-MB files. One combined jq pass
        // extracts the last non-empty user/assistant text. Content can be a
        // plain string or an array of {type,text} blocks.
        append("PV=\$({ tail -n 40 \"\$f\" 2>/dev/null; k \$?; } | jq -rs '")
        append("[.[] | (.message.content) | select(.!=null) ")
        append("| if type==\"string\" then . ")
        append("else ([.[]? | .text? // \"\"] | join(\" \")) end ")
        append("| select(.!=\"\")] | last // \"\" | .[0:80] | gsub(\"[\\n\\t\\r]\";\" \")' 2>/dev/null) || k \$?; ")
        append("printf '%s\\t%s\\t%s\\t%s\\n' \"\$U\" \"\$MT\" \"\$CWD\" \"\$PV\"; ")
        append("done; echo . >&3; }; } 3>&1 >&4 ); } 4>&1; [ \"\$K\" != . ] || echo $END")
    }

    internal fun parse(server: SshServer, raw: String): ScanResult {
        var totalCount = 0
        var complete = false
        val sessions = mutableListOf<ClaudeHistorySession>()
        // Deduplicate by (server.id, uuid, cwd) keeping highest mtime.
        val seen = HashMap<Triple<String, String, String>, Long>()

        for (line in raw.lineSequence()) {
            if (line.isBlank()) continue
            if (line == END) { complete = true; continue }
            if (line.startsWith("TOTAL:")) {
                totalCount = line.removePrefix("TOTAL:").trim().toIntOrNull() ?: 0
                continue
            }
            val parts = line.split('\t')
            if (parts.size < 3) continue
            val uuid = parts[0].trim()
            val mtime = parts.getOrNull(1)?.trim()?.toLongOrNull() ?: 0L
            val cwd = parts.getOrNull(2)?.trim().orEmpty()
            val preview = parts.getOrNull(3)?.trim().orEmpty()

            // FIX 1: validate UUID strictly — drop anything that doesn't match.
            if (!UUID_REGEX.matches(uuid)) continue
            if (cwd.isBlank()) continue

            val key = Triple(server.id, uuid, cwd)
            val existing = seen[key]
            if (existing != null && existing >= mtime) continue
            seen[key] = mtime

            sessions.removeAll { it.uuid == uuid && it.cwd == cwd }
            sessions.add(
                ClaudeHistorySession(
                    server = server,
                    uuid = uuid,
                    cwd = cwd,
                    lastModifiedEpoch = mtime,
                    preview = preview,
                )
            )
        }

        val sorted = sessions.sortedByDescending { it.lastModifiedEpoch }
        return ScanResult(sessions = sorted, totalCount = totalCount, complete = complete)
    }
}
