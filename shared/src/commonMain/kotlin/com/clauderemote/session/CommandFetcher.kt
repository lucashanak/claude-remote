package com.clauderemote.session

import com.clauderemote.connection.SshManager
import com.clauderemote.session.service.crp.layer.CrpFirst
import com.clauderemote.session.service.crp.layer.TaggedExec
import com.clauderemote.util.FileLogger
import com.jcraft.jsch.ChannelExec
import kotlin.concurrent.Volatile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

data class SlashCommand(
    val command: String,
    val description: String = "",
    val category: String = "Commands"
)

/**
 * Fetches available Claude Code slash commands from the remote server.
 * Falls back to a comprehensive built-in list if fetch fails.
 */
object CommandFetcher {

    internal const val FETCH_MS = 15_000L

    private var cachedCommands: List<SlashCommand>? = null

    /** Servers that name so few commands that the built-in list is shown; it says nothing about another server. */
    @Volatile private var shortOn: Set<String> = emptySet()

    /** On the tab's own shell; with the [serverId] known, over crd first. */
    suspend fun fetchCommands(sshManager: SshManager, serverId: String?): List<SlashCommand> = fetchCommands(serverId) { script ->
        val onShell: suspend (Long) -> String? = { leftMs ->
            val session = sshManager.getSession()
            if (session == null) null else withContext(Dispatchers.IO) {
                val channel = session.openChannel("exec") as ChannelExec
                channel.setCommand(script)
                channel.inputStream = null
                val input = channel.inputStream
                try {
                    com.clauderemote.connection.ChannelMeter.connect(channel, CrpFirst.openMs(leftMs, 5_000), "commands")
                    CrpFirst.within(leftMs, FETCH_MS) { runInterruptible { input.bufferedReader().readText() } }
                } finally {
                    try { channel.disconnect() } catch (_: Exception) {}
                }
            }
        }
        if (serverId == null) onShell(FETCH_MS)
        else CrpFirst.read(serverId, tag = TaggedExec.CMDS_LIST, cmd = script, totalMs = FETCH_MS, stageA = onShell)
    }

    /**
     * [run] gives the output of the script on the server; null = no way there now. An answer that names
     * a command is kept for the run of the app, one so short that the built-in list is shown in its place only for [serverId].
     */
    internal suspend fun fetchCommands(serverId: String?, run: suspend (script: String) -> String?): List<SlashCommand> {
        cachedCommands?.let { return it }
        if (serverId in shortOn) return FALLBACK_COMMANDS
        val commands = try {
            parseCommands(run(SCAN_SCRIPT) ?: return FALLBACK_COMMANDS)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.error("CommandFetcher", "Failed to fetch commands", e)
            null
        }

        if (commands.isNullOrEmpty() || commands.size <= 10) {
            if (!commands.isNullOrEmpty() && serverId != null) shortOn = shortOn + serverId
            FileLogger.log("CommandFetcher", "Loaded ${FALLBACK_COMMANDS.size} commands (fallback)")
            return FALLBACK_COMMANDS
        }
        cachedCommands = commands
        FileLogger.log("CommandFetcher", "Loaded ${commands.size} commands (remote)")
        return commands
    }

    fun getCachedOrFallback(): List<SlashCommand> = cachedCommands ?: FALLBACK_COMMANDS

    fun clearCache() { cachedCommands = null; shortOn = emptySet() }

    internal val SCAN_SCRIPT = """
        if [ -f ~/.claude/cache/changelog.md ]; then
            grep -oP '`/[a-z][-a-z]*`' ~/.claude/cache/changelog.md 2>/dev/null | sort -u | sed 's/`//g' | while read c; do
                printf '%s\t\tCommands\n' "${'$'}c"
            done
        fi
        for dir in ~/.claude/commands; do
            [ -d "${'$'}dir" ] || continue
            find "${'$'}dir" -maxdepth 2 -name '*.md' 2>/dev/null | while read f; do
                name=${'$'}(basename "${'$'}f" .md)
                printf '/%s\t\tUser\n' "${'$'}name"
            done
        done
        if [ -d ~/.claude/plugins/cache ]; then
            find ~/.claude/plugins/cache -maxdepth 6 -name SKILL.md 2>/dev/null | while read f; do
                name=${'$'}(awk '/^name:/ {sub(/^name:[ ]*/, ""); print; exit}' "${'$'}f" 2>/dev/null)
                desc=${'$'}(awk '/^description:/ {sub(/^description:[ ]*/, ""); print; exit}' "${'$'}f" 2>/dev/null)
                [ -n "${'$'}name" ] && printf '/%s\t%s\tPlugin Skills\n' "${'$'}name" "${'$'}desc"
            done
        fi
    """.trimIndent()

    private fun parseCommands(output: String): List<SlashCommand> {
        val seen = mutableSetOf<String>()
        return output.lines()
            .mapNotNull { line ->
                val parts = line.split('\t')
                val cmd = parts.getOrNull(0)?.trim() ?: return@mapNotNull null
                if (!cmd.startsWith("/") || cmd.length <= 1) return@mapNotNull null
                if (!seen.add(cmd)) return@mapNotNull null
                val desc = parts.getOrNull(1)?.trim().orEmpty().ifBlank { DESCRIPTIONS[cmd].orEmpty() }
                val category = parts.getOrNull(2)?.trim().orEmpty().ifBlank { "Commands" }
                SlashCommand(cmd, desc, category)
            }
            .sortedWith(compareBy({ categoryOrder(it.category) }, { it.command }))
    }

    private fun categoryOrder(category: String): Int = when (category) {
        "Commands" -> 0
        "User" -> 1
        "Plugin Skills" -> 2
        else -> 3
    }

    private val DESCRIPTIONS = mapOf(
        "/add-dir" to "Add directory to workspace",
        "/batch" to "Batch mode operations",
        "/branch" to "Create/switch git branch",
        "/btw" to "Background note to Claude",
        "/buddy" to "Pair programming mode",
        "/chrome" to "Chrome browser control",
        "/claude-api" to "Claude API tools",
        "/clear" to "Clear conversation context",
        "/color" to "Change color scheme",
        "/commit-push-pr" to "Commit, push, and create PR",
        "/compact" to "Compact context manually",
        "/config" to "Open settings",
        "/context" to "View context info",
        "/copy" to "Copy last response",
        "/cost" to "Show session cost",
        "/debug" to "Debug information",
        "/doctor" to "Health check",
        "/effort" to "Set effort level",
        "/env" to "Environment variables",
        "/exit" to "Exit Claude Code",
        "/export" to "Export conversation",
        "/extra-usage" to "Extra usage info",
        "/feedback" to "Send feedback",
        "/fork" to "Fork current session",
        "/heapdump" to "Generate heap dump",
        "/help" to "Show help",
        "/hooks" to "Manage hooks",
        "/ide" to "Connect to IDE",
        "/keybindings" to "Customize keyboard shortcuts",
        "/login" to "Authentication",
        "/loop" to "Run command on interval",
        "/mcp" to "Manage MCP servers",
        "/memory" to "Edit memory files",
        "/mobile" to "Mobile mode",
        "/model" to "Switch model (interactive)",
        "/output-style" to "Change output style",
        "/permissions" to "Manage permissions",
        "/plan" to "Enter plan mode",
        "/plugin" to "Manage plugins",
        "/plugins" to "List plugins",
        "/poll" to "Poll for status",
        "/powerup" to "Interactive lessons",
        "/pr-comments" to "View PR comments",
        "/reload-plugins" to "Reload plugins",
        "/remote-control" to "Remote control mode",
        "/remote-env" to "Remote environment",
        "/rename" to "Rename session",
        "/resume" to "Resume conversation",
        "/rewind" to "Undo code changes",
        "/sandbox" to "Sandbox mode",
        "/security-review" to "Security review",
        "/settings" to "Open settings",
        "/simplify" to "Simplify code",
        "/skills" to "List available skills",
        "/stats" to "Usage statistics",
        "/status" to "View status",
        "/tag" to "Tag session",
        "/tasks" to "Manage tasks",
        "/teleport" to "Teleport mode",
        "/terminal-setup" to "Configure terminal",
        "/theme" to "Change theme",
        "/thinking" to "Toggle thinking mode",
        "/todos" to "View todo list",
        "/upgrade" to "Upgrade Claude Code",
        "/usage" to "Check plan limits",
        "/voice" to "Voice mode",
    )

    val FALLBACK_COMMANDS = DESCRIPTIONS.map { (cmd, desc) -> SlashCommand(cmd, desc) }
        .sortedBy { it.command }
}
