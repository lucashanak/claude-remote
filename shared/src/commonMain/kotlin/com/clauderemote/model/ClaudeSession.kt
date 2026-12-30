package com.clauderemote.model

/**
 * Git status snapshot of a session's working directory, polled periodically
 * off the UI thread. Null (absent from the map) means "not a git repo" — the
 * UI shows no chip in that case.
 */
data class GitStatus(
    val branch: String,
    val dirty: Boolean,
    val ahead: Int = 0,
    val behind: Int = 0
)

data class ClaudeSession(
    val id: String,
    val server: SshServer,
    val folder: String,
    val mode: ClaudeMode,
    val model: ClaudeModel,
    val tmuxSessionName: String,
    val connectionType: ConnectionType,
    val status: SessionStatus = SessionStatus.CONNECTING,
    val connectedAt: Long = System.currentTimeMillis(),
    val alias: String = "",
    /**
     * UUID passed to `claude --session-id <uuid>` at launch. Used to deterministically
     * resume the same conversation via `claude --resume <uuid>` after a server reboot
     * or app restart. Null only for sessions launched before this field existed.
     */
    val claudeSessionId: String? = null,
    /** Per-session cost history samples (normalised 0–1) for sparkline display. */
    val history: List<Float> = emptyList(),
    /**
     * Which server-side Claude login this session runs under, as a
     * [ClaudeAccount.slug]. **null (the default) means the default `~/.claude`
     * account**, which must launch with `CLAUDE_CONFIG_DIR` UNSET — see
     * [claudeConfigDirFor]. Any other value selects
     * `~/.claude-remote/accounts/<slug>/` as the session's config dir.
     */
    val accountSlug: String? = null
) {
    val tabTitle: String get() {
        if (alias.isNotBlank()) return alias
        val name = folder.trimEnd('/').substringAfterLast('/').ifBlank { folder }
        return "${server.name}:$name"
    }

    val displayLabel: String get() {
        if (alias.isNotBlank()) return alias
        return folder.trimEnd('/').substringAfterLast('/').ifBlank { folder }
    }

    val durationText: String get() = formatElapsedCompact((System.currentTimeMillis() - connectedAt) / 1000)
}

/**
 * Clamped to >= 0: RemoteSession.durationText derives elapsed time from the
 * SERVER's clock (tmux `session_created`), which can read slightly ahead of
 * the phone's — an un-clamped negative would render a nonsense "-3s" chip.
 */
fun formatElapsedCompact(elapsedSeconds: Long): String {
    val s = elapsedSeconds.coerceAtLeast(0)
    return when {
        s < 60 -> "${s}s"
        s < 3600 -> "${s / 60}m"
        s < 86400 -> "${s / 3600}h${(s % 3600) / 60}m"
        s < 7 * 86400 -> "${s / 86400}d${(s % 86400) / 3600}h"
        else -> "${s / (7 * 86400)}w"
    }
}

data class TmuxSession(
    val name: String,
    val windows: Int,
    val attached: Boolean,
    val created: String,
    /**
     * tmux's `#{session_activity}` in epoch SECONDS — when the pane last
     * produced or received anything. 0 when the server didn't report it (an
     * older client build, or a listing that predates the field).
     *
     * This is the only "last used" signal available: the app tracks when it
     * CONNECTED to a session, which after a restore-on-boot is the same instant
     * for all of them and says nothing about which one you were working in.
     */
    val lastActivity: Long = 0L,
)

/**
 * A tmux session discovered on a remote server (not yet connected in-app).
 */
data class RemoteSession(
    val server: SshServer,
    val tmuxSession: TmuxSession
)

val RemoteSession.durationText: String get() {
    val created = tmuxSession.created.toLongOrNull() ?: return ""
    val elapsed = System.currentTimeMillis() / 1000 - created
    return formatElapsedCompact(elapsed)
}

/**
 * Tmux session name convention: claude-{server}-{folder}[-yolo][--{alias}]
 */
object TmuxNameParser {
    /**
     * Apply tmux's own rewrite of session names: `.` and `:` are its target
     * syntax separators (`-t sess:win.pane`), so `new-session -s a.b` silently
     * creates `a_b` and `-t '=a.b'` can then never address it again.
     *
     * Minting a name tmux will rename means the launching tab points at a
     * session that does not exist — every probe, attach and kill for it fails —
     * and the remote scan discovers the renamed session as an unknown one and
     * opens a SECOND tab for it. That is the `nekrachni.plus` /
     * `nekrachni_plus` duplicate. Substitute up front so what the client stores
     * is what tmux will actually hold.
     */
    fun sanitize(tmuxName: String): String = tmuxName.replace('.', '_').replace(':', '_')

    /**
     * [tmuxName] as an argument tmux expands as a FORMAT — the name of `new-session -s` and the new name of
     * `rename-session` — so that tmux holds exactly [tmuxName]. Unescaped, tmux interprets a `#` in a folder's name or an
     * alias instead of copying it; shell quoting does not help. A `#` is written `##`, except in a run
     * of them right before `[`: tmux copies such a run as it stands (a style), so doubling would add to the name
     * (measured on tmux 3.5a). Never for a target (`-t`), which tmux does not expand: there the name goes as it is.
     * `ClaudeConfig.NAME_FORMAT_WORD` is the same rule for a name in a shell variable.
     */
    fun formatLiteral(tmuxName: String): String = HASH_RUN.replace(tmuxName) { it.value + it.value }

    private val HASH_RUN = Regex("#+(?![#\\[])")

    /**
     * D6-K: the prefix of every session the app names on the box called [serverName] — the one place it is spelled.
     * Sanitized like the names themselves, so `a.b` gives `claude-a_b-`, which is what tmux holds.
     */
    fun prefixFor(serverName: String): String = newName("claude-$serverName-")

    /**
     * A name the app makes up ([build], [prefixFor], the free name a restore offers): [sanitize], and `_` for a `#` that
     * stands before a character of [FORMAT_AFTER_HASH]. The name goes into the manifest, and restore.sh gives it to tmux
     * without [formatLiteral]: `C#Projects` came back as another session (`#P`), and drift restored the missing one again
     * every tick. Any other `#` stays (`C#`, `a#b`). Not in [sanitize]: that one also normalizes stored names, and a
     * session that is called so has to be found. The length does not change, so it may run after the folder is cut.
     */
    fun newName(name: String): String {
        val s = sanitize(name)
        return s.indices.joinToString("") { i -> if (s[i] == '#' && i + 1 < s.length && s[i + 1] in FORMAT_AFTER_HASH) "_" else s.substring(i, i + 1) }
    }

    /**
     * What tmux takes together with a `#` before it instead of copying both (every ASCII character measured on tmux 3.5a:
     * formats, their one-letter aliases, the escapes `##`, `#,`, `#}`). `golden/tmux-new-names.tsv` holds them one by one.
     */
    const val FORMAT_AFTER_HASH = "(#,{}DFHIPSTWh"

    /** The prefix of the box named `server` (the dev box): drift, `cr-session` and Jarvis know only this one. */
    const val DEFAULT_PREFIX = "claude-server-"

    /**
     * D6-K: the prefixes whose live session proves that the tmux server of the box [serverName] is up (liveness of
     * forget and prune, the manifest push's guard): the box's own and [DEFAULT_PREFIX] (kritika D2 N21). Null name
     * (unknown server) = [DEFAULT_PREFIX] only, as before.
     */
    fun livePrefixes(serverName: String?): Set<String> =
        if (serverName == null) setOf(DEFAULT_PREFIX) else linkedSetOf(prefixFor(serverName), DEFAULT_PREFIX)

    /** Longest tmux name [isPlausibleName] takes from another program (a session-switch request). */
    const val NAME_MAX = 200

    /**
     * F5f (dodatek B2): a tmux name another program hands the app (a Jarvis session-switch request) is taken in the
     * charset live names have — `~` (`claude-server-~-yolo--test`), UTF-8 letters (`…-yolo--směrovani`), blanks — but
     * never a control character, a `.`/`:` (tmux rewrites them, [sanitize]: such a name addresses no session), a
     * leading `=` or `-` (a target or an option), nor more than [NAME_MAX] chars. The name is then compared with the
     * device's tabs as a fixed string and always quoted in shell.
     */
    fun isPlausibleName(name: String): Boolean =
        name.length in 1..NAME_MAX && name == sanitize(name) && !name.startsWith("=") && !name.startsWith("-") &&
            name.isNotBlank() && name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }

    /** True when [tmuxName] starts with one of [prefixes] (fixed strings, never a pattern). */
    fun hasPrefix(tmuxName: String, prefixes: Set<String>): Boolean = prefixes.any { tmuxName.startsWith(it) }

    /**
     * Longest alias a name carries (kolo 5 W5): the rename's check carries each name about four times, and an exec
     * request stays under 4 KB (`ExecArgumentSizeTest`, measured with the longest name [build] makes). The rename
     * inputs take no more either. A cut alias re-parses as itself, so [build] stays stable on its own output.
     */
    const val ALIAS_MAX = 64

    /** With an alias that leaves the folder no room in the name's budget, the folder keeps this much (kolo 5 W5). */
    const val FOLDER_MIN = 16

    fun build(serverName: String, folder: String, isYolo: Boolean, alias: String = ""): String {
        val folderPart = folder.trimEnd('/').substringAfterLast('/').ifBlank { folder }
        val yolo = if (isYolo) "-yolo" else ""
        val aliasPart = if (alias.isNotBlank()) "--${alias.replace(" ", "-").take(ALIAS_MAX)}" else ""
        val prefix = prefixFor(serverName)
        val suffix = "${yolo}${aliasPart}"
        // Never truncate inside the -yolo/--alias suffix. A cut alias fragment
        // (e.g. "--mission-critical" clipped to "--mis") is re-parsed as the
        // canonical alias on the next build(), mutating the name so it no longer
        // matches the live tmux session — the client then CREATES a duplicate
        // instead of reattaching. If length-bounding is needed, shorten ONLY the
        // folder segment and keep the suffix intact. tmux tolerates long session
        // names, so a suffix that alone overflows the budget is left uncut rather
        // than corrupted (the old hard 64-cap was arbitrary).
        // kolo 5 W5: a suffix that leaves the folder no room no longer leaves it uncut (the name had no bound then);
        // every other case is cut as before, so the names of shorter aliases do not change
        val budget = (64 - prefix.length - suffix.length).let { if (it >= 1) it else FOLDER_MIN }
        val boundedFolder = if (budget < folderPart.length) folderPart.take(budget) else folderPart
        return newName("${prefix}${boundedFolder}${suffix}")
    }

    data class Parsed(val folder: String, val isYolo: Boolean, val alias: String)

    fun parse(tmuxName: String, serverName: String): Parsed {
        // D6-K: sanitized like build()'s — a name built for `a.b` starts `claude-a_b-` (it never matched before)
        val prefix = prefixFor(serverName)
        var remainder = if (tmuxName.startsWith(prefix)) tmuxName.removePrefix(prefix) else tmuxName
        // Extract alias (after --)
        val alias = if (remainder.contains("--")) {
            val parts = remainder.split("--", limit = 2)
            remainder = parts[0]
            parts[1].replace("-", " ")
        } else ""
        // Extract yolo — anchored at the END only. The old `contains("-yolo")`
        // fired on any folder with "-yolo" mid-string yet the strip regex is
        // end-anchored, leaving isYolo=true with an unstripped folder (a
        // round-trip break). Match what build() actually appends: a trailing
        // "-yolo" (with optional legacy dedup digits).
        val isYolo = Regex("-yolo\\d*$").containsMatchIn(remainder)
        remainder = remainder.replace(Regex("-yolo\\d*$"), "")
        val folder = remainder.ifBlank { "~" }
        return Parsed(folder, isYolo, alias)
    }
}
