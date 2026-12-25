package com.clauderemote.session

import com.clauderemote.connection.SshSessionHelper
import com.clauderemote.model.ClaudeHistorySession
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.crp.layer.CrpFirst
import com.clauderemote.session.service.crp.layer.TaggedExec
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.Session
import kotlinx.coroutines.Dispatchers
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

    /** The whole scan of one server, whichever way it goes. */
    private const val SCAN_MS = 10_000L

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
        /** The server did not answer: an empty list that says nothing about its transcripts. */
        val failed: Boolean = false,
    )

    /**
     * Scan [server] for recent Claude transcripts. Returns sessions newest-first.
     * Unreachable servers / scan failures yield an empty [ScanResult] marked [ScanResult.failed] (never throws,
     * except a cancellation).
     */
    suspend fun scan(server: SshServer): ScanResult = withContext(Dispatchers.IO) {
        try {
            val cmd = buildCommand()
            val raw = withTimeoutOrNull(SCAN_MS) {
                CrpFirst.read(server.id, tag = TaggedExec.HISTORY_LIST, cmd = cmd, totalMs = SCAN_MS) {
                    SshSessionHelper.withSession(server, timeout = 8000) { sess -> exec(sess, cmd) }
                }
            } ?: return@withContext ScanResult(emptyList(), 0, failed = true)
            parse(server, raw)
        } catch (e: Exception) {
            // a cancelled scan is no answer of the server's; a timeout inside the transport is one
            if (e is kotlinx.coroutines.CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
            ScanResult(emptyList(), 0, failed = true)
        }
    }

    private fun exec(session: Session, command: String): String {
        val channel = session.openChannel("exec") as ChannelExec
        channel.setCommand(command)
        channel.inputStream = null
        val input = channel.inputStream
        com.clauderemote.connection.ChannelMeter.connect(channel, 8000, "history")
        val output = input.bufferedReader().readText()
        channel.disconnect()
        return output
    }

    /**
     * Remote discovery command. Bounded to the [MAX_TRANSCRIPTS] most recent
     * transcripts by mtime. Output format:
     *
     *   TOTAL:<n>            ← total transcript count before cap
     *   <uuid>\t<mtime>\t<cwd>\t<preview>   ← one line per file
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
        append("[ -d \"\$D\" ] || exit 0; ")

        // Emit total count before applying the cap so the UI can show
        // "Showing 50 of N" when older transcripts are hidden.
        val find = "find \"\$D\" -mindepth 2 -maxdepth 2 -type f -name '*.jsonl'"
        val uuidOnly = "grep -E '/[0-9a-fA-F-]{36}\\.jsonl\$'"
        append("ALL=\$($find 2>/dev/null | $uuidOnly); ")
        append("TOTAL=\$(printf '%s\\n' \"\$ALL\" | grep -c .); ")
        append("printf 'TOTAL:%s\\n' \"\$TOTAL\"; ")

        // Sort by mtime descending, take cap. GNU find -printf first; stat fallback (its tab by printf: bash's echo
        // prints "\t" as two characters).
        append("FILES=\$($find -printf '%T@\\t%p\\n' 2>/dev/null ")
        append("| $uuidOnly | sort -rn | head -n $MAX_TRANSCRIPTS | cut -f2-); ")
        append("if [ -z \"\$FILES\" ]; then ")
        append("FILES=\$(printf '%s\\n' \"\$ALL\" ")
        append("| while IFS= read -r f; do ")
        append("printf '%s\\t%s\\n' \"\$(stat -c '%Y' \"\$f\" 2>/dev/null || stat -f '%m' \"\$f\" 2>/dev/null || echo 0)\" \"\$f\"; ")
        append("done | sort -rn | head -n $MAX_TRANSCRIPTS | cut -f2-); ")
        append("fi; ")

        // One path per line, read as a line: `IFS=$(printf '\n')` leaves IFS empty (the substitution strips the
        // newline), and zsh never splits an unquoted $FILES — either way the whole list was one missing file.
        append("printf '%s\\n' \"\$FILES\" | while IFS= read -r f; do ")
        append("[ -f \"\$f\" ] || continue; ")
        append("U=\$(basename \"\$f\" .jsonl); ")
        append("MT=\$(stat -c '%Y' \"\$f\" 2>/dev/null || stat -f '%m' \"\$f\" 2>/dev/null || echo 0); ")
        // cwd: the one the project directory is named after (Claude turns every character but a letter or a digit into
        // "-"), else the first one. Claude starts a transcript with entries that carry none (mode, snapshots), and a
        // row without a cwd is dropped by [parse].
        append("P=\${f%/*}; ")
        append("CWD=\$(head -n $CWD_HEAD_LINES \"\$f\" 2>/dev/null | jq -nrR --arg p \"\${P##*/}\" '")
        append("[inputs | fromjson? | .cwd? | strings | select(.!=\"\")] ")
        append("| (map(select(gsub(\"[^a-zA-Z0-9]\";\"-\")==\$p)) + .)[0] // empty' 2>/dev/null | head -n1); ")
        // preview: tail to avoid reading multi-MB files. One combined jq pass
        // extracts the last non-empty user/assistant text. Content can be a
        // plain string or an array of {type,text} blocks.
        append("PV=\$(tail -n 40 \"\$f\" 2>/dev/null | jq -rs '")
        append("[.[] | (.message.content) | select(.!=null) ")
        append("| if type==\"string\" then . ")
        append("else ([.[]? | .text? // \"\"] | join(\" \")) end ")
        append("| select(.!=\"\")] | last // \"\"' 2>/dev/null ")
        append("| tr '\\n\\t\\r' '   ' | cut -c1-80); ")
        append("printf '%s\\t%s\\t%s\\t%s\\n' \"\$U\" \"\$MT\" \"\$CWD\" \"\$PV\"; ")
        append("done")
    }

    internal fun parse(server: SshServer, raw: String): ScanResult {
        var totalCount = 0
        val sessions = mutableListOf<ClaudeHistorySession>()
        // Deduplicate by (server.id, uuid, cwd) keeping highest mtime.
        val seen = HashMap<Triple<String, String, String>, Long>()

        for (line in raw.lineSequence()) {
            if (line.isBlank()) continue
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
        return ScanResult(sessions = sorted, totalCount = totalCount)
    }
}
