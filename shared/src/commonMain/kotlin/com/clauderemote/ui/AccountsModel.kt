package com.clauderemote.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.clauderemote.model.ClaudeAccount
import com.clauderemote.model.FolderPolicy
import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.session.service.FolderPolicyFile
import com.clauderemote.storage.FolderPolicyStorage
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What [AccountsScreen] asks a server for. */
internal interface AccountsApi {
    /** Empty = the server didn't answer: the default login is in every answer. */
    suspend fun list(serverId: String): List<ClaudeAccount>
    suspend fun provision(serverId: String, slug: String): Boolean
    suspend fun remove(serverId: String, slug: String): Boolean
    suspend fun startLogin(serverId: String, slug: String): Boolean
    suspend fun loginUrl(serverId: String, slug: String): String?
    suspend fun submitCode(serverId: String, slug: String, code: String): Boolean
    suspend fun cancelLogin(serverId: String, slug: String): Boolean
    suspend fun readPolicies(serverId: String): FolderPolicyFile
    suspend fun writePolicies(serverId: String, json: String): Boolean
}

internal class OrchestratorAccountsApi(private val orch: SessionOrchestrator) : AccountsApi {
    override suspend fun list(serverId: String) = orch.listClaudeAccounts(serverId)
    override suspend fun provision(serverId: String, slug: String) = orch.provisionClaudeAccount(serverId, slug)
    override suspend fun remove(serverId: String, slug: String) = orch.removeClaudeAccount(serverId, slug)
    override suspend fun startLogin(serverId: String, slug: String) = orch.startClaudeAccountLogin(serverId, slug)
    override suspend fun loginUrl(serverId: String, slug: String) = orch.readClaudeAccountLoginUrl(serverId, slug)
    override suspend fun submitCode(serverId: String, slug: String, code: String) = orch.submitClaudeAccountLoginCode(serverId, slug, code)
    override suspend fun cancelLogin(serverId: String, slug: String) = orch.cancelClaudeAccountLogin(serverId, slug)
    override suspend fun readPolicies(serverId: String) = orch.readFolderPolicyFile(serverId)
    override suspend fun writePolicies(serverId: String, json: String) = orch.writeFolderPolicies(serverId, json)
}

/** How a [FolderPolicySync.sync] ended. */
internal enum class PolicySync {
    OK,
    /** The server didn't answer (or refused the write): what was changed here is on this device only. */
    NO_ANSWER,
    /** The server's file can't be read as rules; it is never written over. */
    UNREADABLE,
}

/**
 * Folder rules of the accounts screen: the server's file is the shared truth, [storage] this device's copy. A change
 * shows at once and is sent as "the server's file as it is now, with the folders changed here on top", so a rule another
 * device added in the meantime survives. Two devices writing in the same second can still overwrite one another
 * (the server has no lock for this file).
 */
internal class FolderPolicySync(private val storage: FolderPolicyStorage, private val api: AccountsApi) {
    private class Edit(val folder: String, val home: String?, val policy: FolderPolicy?)

    private val lock = Mutex()
    private val edits = mutableMapOf<String, List<Edit>>()

    /** Changes one folder's rule here (null removes it); [sync] sends it. */
    fun edit(serverId: String, folder: String, home: String?, policy: FolderPolicy?) {
        val e = Edit(folder, home, policy)
        edits[serverId] = edits[serverId].orEmpty().filter { it.folder != folder } + e
        apply(serverId, e)
    }

    /** Takes back a removal that was not sent, putting [was] back; false when it was sent or the folder changed again. */
    fun undoRemoval(serverId: String, folder: String, was: FolderPolicy): Boolean {
        val e = edits[serverId].orEmpty().firstOrNull { it.folder == folder && it.policy == null } ?: return false
        edits[serverId] = edits[serverId].orEmpty() - e
        storage.set(serverId, folder, was, e.home)
        return true
    }

    fun hasUnsent(serverId: String): Boolean = edits[serverId].orEmpty().isNotEmpty()

    /** Reads the server's rules into this device's copy and writes them back when something was changed here. */
    suspend fun sync(serverId: String): PolicySync = lock.withLock {
        val file = api.readPolicies(serverId)
        if (file == FolderPolicyFile.Unknown) return PolicySync.NO_ANSWER
        if (file is FolderPolicyFile.Content && !storage.importFromServer(serverId, file.json)) return PolicySync.UNREADABLE
        // Read only now: an edit made while the server was answering goes along, and the import didn't lose it.
        val sent = edits[serverId].orEmpty()
        sent.forEach { apply(serverId, it) }
        if (sent.isEmpty()) return PolicySync.OK
        if (!api.writePolicies(serverId, storage.exportForServer(serverId))) return PolicySync.NO_ANSWER
        edits[serverId] = edits[serverId].orEmpty() - sent.toSet()
        PolicySync.OK
    }

    private fun apply(serverId: String, e: Edit) {
        if (e.policy == null) storage.clear(serverId, e.folder, e.home) else storage.set(serverId, e.folder, e.policy, e.home)
    }
}

/**
 * One OAuth sign-in of [slug] on [serverId]: started, its page read from the login pane, the code typed, and the result
 * confirmed by the account itself. [before] is the account as listed when the sign-in began (null for a new one).
 */
internal class AccountSignIn(
    private val api: AccountsApi,
    val serverId: String,
    val slug: String,
    private val before: ClaudeAccount?,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    val isNew: Boolean get() = before == null
    var attempt by mutableStateOf(0)
        private set
    var url by mutableStateOf<String?>(null)
        private set
    var failed by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    /** The code was sent, but the server doesn't know the login's deadline: nothing can tell whether it was renewed. */
    var unverified = false
        private set

    fun retry() {
        failed = false
        attempt++
    }

    /** Starts the login and waits for its page. A refused start is a failure at once, not after the whole wait. */
    suspend fun start() {
        url = null
        failed = false
        if (api.startLogin(serverId, slug)) {
            // Read from the login PANE: it has no tab, so InputPromptDetector never sees it. The page takes a moment.
            repeat(LOGIN_URL_POLL_TRIES) {
                url = api.loginUrl(serverId, slug)
                if (url != null) return
                delay(LOGIN_URL_POLL_MS)
            }
        }
        failed = true
    }

    /**
     * Types [code]. Returns the server's accounts once one of them shows the sign-in went through, else null with
     * [error] saying why the dialog stays. An account with no known deadline can't show it: then the accounts as they are,
     * with [unverified]. Neither the code nor the pane's text ever goes into [error].
     */
    suspend fun submit(code: String): List<ClaudeAccount>? {
        if (busy) return null
        busy = true
        error = null
        try {
            if (!api.submitCode(serverId, slug, code)) {
                error = "The code wasn't sent: the server didn't answer or the sign-in has ended. Try again."
                return null
            }
            val until = clock() + CONFIRM_MS
            var now: List<ClaudeAccount>
            do {
                delay(CONFIRM_POLL_MS)
                now = api.list(serverId)
                if (signedIn(before, now.firstOrNull { it.slug == slug })) return now
            } while (clock() < until)
            if (now.firstOrNull { it.slug == slug }?.let { it.email.isNotBlank() && it.loginExpiresAtMs <= 0 } == true) {
                unverified = true
                return now
            }
            error = "Sign-in not confirmed yet. Check the code and enter it again."
            return null
        } finally {
            busy = false
        }
    }

    companion object {
        const val LOGIN_URL_POLL_TRIES = 20
        const val LOGIN_URL_POLL_MS = 1000L
        const val CONFIRM_MS = 10_000L
        const val CONFIRM_POLL_MS = 2_000L

        /** A login that was there already counts as renewed only when its deadline moved. */
        fun signedIn(before: ClaudeAccount?, after: ClaudeAccount?): Boolean =
            after != null && after.email.isNotBlank() &&
                (before == null || before.email.isBlank() || after.loginExpiresAtMs > before.loginExpiresAtMs)
    }
}
