package com.clauderemote.ui

import com.clauderemote.model.ClaudeAccount
import com.clauderemote.model.SshServer
import com.clauderemote.storage.AccountColorStorage
import com.clauderemote.ui.theme.CRAccent

/** One server on the usage page: how its read stands and the accounts last heard from it. */
internal data class ServerUsage(
    val serverId: String,
    val serverName: String,
    val read: Read,
    val accounts: List<ClaudeAccount> = emptyList(),
    /** An account's numbers could not be fetched: they may be older than the page says. */
    val partial: Boolean = false,
) {
    /** [NO_ANSWER]: the accounts read gives no reason, so "not connected" and "failed" look the same here. */
    enum class Read { LOADING, DONE, NO_ANSWER }
}

/** The usage page's servers. Each answer changes its own server only; a failed or running read keeps the old accounts. */
internal data class UsagePage(val servers: List<ServerUsage> = emptyList()) {
    val partial: Boolean get() = servers.any { it.partial }
    val hasAccounts: Boolean get() = servers.any { it.accounts.isNotEmpty() }

    /** A read of [list] begins: known servers keep what they show, the others are gone. */
    fun started(list: List<SshServer>): UsagePage = UsagePage(
        list.map { s ->
            ServerUsage(s.id, s.name, ServerUsage.Read.LOADING, servers.firstOrNull { it.serverId == s.id }?.accounts.orEmpty())
        },
    )

    fun loading(serverId: String): UsagePage = change(serverId) { it.copy(read = ServerUsage.Read.LOADING, partial = false) }

    /** Empty = no answer: the default login is in every one. */
    fun answered(serverId: String, accounts: List<ClaudeAccount>): UsagePage = change(serverId) {
        if (accounts.isEmpty()) it.copy(read = ServerUsage.Read.NO_ANSWER) else it.copy(read = ServerUsage.Read.DONE, accounts = accounts)
    }

    fun fetchFailed(serverId: String): UsagePage = change(serverId) { it.copy(partial = true) }

    private fun change(serverId: String, f: (ServerUsage) -> ServerUsage) =
        UsagePage(servers.map { if (it.serverId == serverId) f(it) else it })
}

/** The colours the session chips and the accounts screen use: over the server's whole list, in its order. */
internal fun usageColors(server: ServerUsage, colors: AccountColorStorage): Map<String, CRAccent> =
    colors.assign(server.accounts.map { it.slug })
