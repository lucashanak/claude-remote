package com.clauderemote.ui

import com.clauderemote.model.ClaudeAccount
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.FolderPolicy
import com.clauderemote.model.SshServer
import com.clauderemote.model.defaultAccountFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** What a quick connect starts in the server's default folder: the same the Connect screen would have preselected. */
internal data class QuickLaunch(
    val mode: ClaudeMode,
    val model: ClaudeModel,
    /** Null = the default login. */
    val accountSlug: String?,
    val connectionType: ConnectionType,
)

/**
 * [mode] and [model] are the Claude Defaults of Settings (a server's own were never editable). The account follows the
 * folder's rule: [accounts] is asked only when there is one, and when it does not answer the rule's own account is used
 * — never the default login a rule speaks against.
 */
internal suspend fun quickLaunch(
    server: SshServer,
    mode: ClaudeMode,
    model: ClaudeModel,
    policy: FolderPolicy?,
    accountsTimeoutMs: Long = 5_000,
    accounts: suspend () -> List<ClaudeAccount>,
): QuickLaunch {
    val slug = if (policy == null || policy.isEmpty) null else {
        val known = try {
            withTimeoutOrNull(accountsTimeoutMs) { accounts() }.orEmpty()
        } catch (e: Exception) {
            if (e is CancellationException && e !is TimeoutCancellationException) throw e
            emptyList()
        }
        defaultAccountFor(policy, known)?.slug ?: policy.defaultAccountSlug ?: policy.allowedAccountSlugs.firstOrNull()
    }
    return QuickLaunch(
        mode = mode,
        model = model,
        accountSlug = slug?.takeUnless { it == ClaudeAccount.DEFAULT_SLUG },
        // The server's Mosh preference counts when a direct UDP path exists (plain SSH or Tailscale); the orchestrator
        // still falls back to SSH if mosh can't run.
        connectionType = if (server.preferMosh && (!server.useCloudflareProxy || server.hasTailscale)) ConnectionType.MOSH else ConnectionType.SSH,
    )
}
