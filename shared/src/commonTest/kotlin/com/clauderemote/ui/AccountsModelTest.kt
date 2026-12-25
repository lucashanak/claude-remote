package com.clauderemote.ui

import com.clauderemote.model.ClaudeAccount
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.FolderPolicy
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.AccountService
import com.clauderemote.session.service.FolderPolicyFile
import com.clauderemote.session.service.UsageService
import com.clauderemote.storage.AccountColorStorage
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.FolderPolicyStorage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A server of the accounts screen, in memory. */
internal open class FakeAccountsApi : AccountsApi {
    var file: FolderPolicyFile = FolderPolicyFile.Missing
    var writes = true
    val written = mutableListOf<String>()
    var accounts: List<ClaudeAccount> = emptyList()
    var starts = true
    var takesCode = true
    var url: String? = null
    val codes = mutableListOf<String>()
    val removed = mutableListOf<Pair<String, String>>()
    val cancelled = mutableListOf<String>()

    override suspend fun list(serverId: String) = accounts
    override suspend fun provision(serverId: String, slug: String) = true
    override suspend fun remove(serverId: String, slug: String): Boolean { removed += serverId to slug; return true }
    override suspend fun startLogin(serverId: String, slug: String) = starts
    override suspend fun loginUrl(serverId: String, slug: String) = url
    override suspend fun submitCode(serverId: String, slug: String, code: String): Boolean { codes += code; return takesCode }
    override suspend fun cancelLogin(serverId: String, slug: String): Boolean { cancelled += slug; return true }
    override suspend fun readPolicies(serverId: String) = file
    override suspend fun writePolicies(serverId: String, json: String): Boolean {
        kotlinx.coroutines.delay(100)
        if (!writes) return false
        written += json
        file = FolderPolicyFile.Content(json)
        return true
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class AccountsModelTest {
    private val api = FakeAccountsApi()
    private val storage = FolderPolicyStorage(FakeKeyValueStore())
    private val sync = FolderPolicySync(storage, api)
    private fun rule(slug: String) = FolderPolicy(slug)
    private fun json(vararg rules: Pair<String, FolderPolicy>) = FolderPolicyStorage(FakeKeyValueStore()).run {
        rules.forEach { (f, p) -> set("x", f, p) }
        exportForServer("x")
    }
    private fun onServer() = FolderPolicyStorage(FakeKeyValueStore()).run { importFromServer("x", api.written.last()); forServer("x") }

    // ── folder rules ──────────────────────────────────────────────────────────────────────────────────────────

    @Test fun aRemovedRuleLeavesTheServerToo() = runTest {
        api.file = FolderPolicyFile.Content(json("~/a" to rule("x"), "~/b" to rule("y")))
        sync.sync("s")
        sync.edit("s", "~/a", null, null)
        assertEquals(PolicySync.OK, sync.sync("s"))
        assertEquals(setOf("~/b"), onServer().keys)
        assertEquals(setOf("~/b"), storage.forServer("s").keys)
    }

    @Test fun aRemovalTheServerDidNotTakeCanBeTakenBack() = runTest {
        api.file = FolderPolicyFile.Content(json("~/a" to rule("x")))
        sync.sync("s")
        api.writes = false
        sync.edit("s", "~/a", null, null)
        assertEquals(PolicySync.NO_ANSWER, sync.sync("s"))
        assertTrue(sync.undoRemoval("s", "~/a", rule("x")))
        assertEquals(rule("x"), storage.forServer("s")["~/a"])
        assertFalse(sync.hasUnsent("s"))
    }

    @Test fun aRuleFromAnotherDeviceSurvivesAChangeOfAnotherFolder() = runTest {
        storage.set("s", "~/a", rule("old"))
        api.file = FolderPolicyFile.Content(json("~/a" to rule("old"), "~/desktop" to rule("d")))
        sync.edit("s", "~/a", null, rule("new"))
        assertEquals(PolicySync.OK, sync.sync("s"))
        assertEquals(mapOf("~/a" to rule("new"), "~/desktop" to rule("d")), onServer())
    }

    @Test fun withNoAnswerNothingIsWrittenAndTheRetrySendsIt() = runTest {
        api.file = FolderPolicyFile.Unknown
        sync.edit("s", "~/a", null, rule("new"))
        assertEquals(PolicySync.NO_ANSWER, sync.sync("s"))
        assertTrue(api.written.isEmpty())
        assertTrue(sync.hasUnsent("s"))
        assertEquals(rule("new"), storage.forServer("s")["~/a"], "kept on this device")
        api.file = FolderPolicyFile.Content(json("~/b" to rule("b")))
        assertEquals(PolicySync.OK, sync.sync("s"))
        assertEquals(setOf("~/a", "~/b"), onServer().keys)
    }

    @Test fun aMissingFileIsWrittenAnUnreadableOneIsNot() = runTest {
        sync.edit("s", "~/a", null, rule("x"))
        assertEquals(PolicySync.OK, sync.sync("s"))
        assertEquals(1, api.written.size)
        api.file = FolderPolicyFile.Content("{ not json")
        sync.edit("s", "~/a", null, rule("y"))
        assertEquals(PolicySync.UNREADABLE, sync.sync("s"))
        assertEquals(1, api.written.size)
    }

    @Test fun twoQuickChangesEndAsTheSecond() = runTest {
        api.file = FolderPolicyFile.Content(json("~/a" to rule("0")))
        sync.edit("s", "~/a", null, rule("1"))
        launch { sync.sync("s") }
        kotlinx.coroutines.delay(50) // the first write is on its way
        sync.edit("s", "~/a", null, rule("2"))
        launch { sync.sync("s") }
        advanceUntilIdle()
        assertEquals(rule("2"), onServer()["~/a"])
        assertEquals(rule("2"), storage.forServer("s")["~/a"])
    }

    @Test fun aCutOffRulesFileIsNotAnAnswer() {
        assertEquals(FolderPolicyFile.Unknown, AccountService.parsePolicyFile(null))
        assertEquals(FolderPolicyFile.Unknown, AccountService.parsePolicyFile("""{"~/a":{"""))
        assertEquals(FolderPolicyFile.Content("{}"), AccountService.parsePolicyFile("{}\n__CR_POLICIES_END__\n"))
        assertEquals(FolderPolicyFile.Missing, AccountService.parsePolicyFile("__CR_POLICIES_NONE__\n"))
    }

    // ── sign-in ───────────────────────────────────────────────────────────────────────────────────────────────

    private val old = ClaudeAccount("petr", "petr@example.org", loginExpiresAtMs = 1_000)
    private fun kotlinx.coroutines.test.TestScope.signIn(before: ClaudeAccount?) = AccountSignIn(api, "s", "petr", before) { currentTime }

    @Test fun aRefusedStartFailsAtOnce() = runTest {
        api.starts = false
        val s = signIn(old)
        s.start()
        assertTrue(s.failed)
        assertFalse(s.isNew)
        assertEquals(0, currentTime, "no wait for a page that can't come")
        api.starts = true
        api.url = "https://claude.example.com/oauth"
        s.retry()
        assertFalse(s.failed)
        assertEquals(1, s.attempt)
        s.start()
        assertEquals(api.url, s.url)
    }

    @Test fun aCodeThatWasNotSentKeepsTheDialogWithAReason() = runTest {
        api.takesCode = false
        val s = signIn(old)
        assertNull(s.submit("tajny-kod"))
        assertNotNull(s.error)
        assertFalse("tajny-kod" in s.error!!)
        assertFalse(s.busy)
    }

    @Test fun onlyTheAccountItselfConfirmsTheSignIn() = runTest {
        api.accounts = listOf(old)
        val s = signIn(old)
        assertNull(s.submit("spatny"), "the login is as it was")
        assertEquals("Sign-in not confirmed yet. Check the code and enter it again.", s.error)
        assertTrue(currentTime in 10_000..12_000)
        api.accounts = listOf(old.copy(loginExpiresAtMs = 9_000))
        assertEquals(api.accounts, s.submit("dobry"))
        assertNull(s.error)
    }

    @Test fun aRenewalNobodyCanConfirmIsNoFailure() = runTest {
        for (before in listOf(old.copy(loginExpiresAtMs = 0), old)) {
            api.accounts = listOf(old.copy(loginExpiresAtMs = 0))
            val s = signIn(before)
            assertEquals(api.accounts, s.submit("dobry"))
            assertTrue(s.unverified)
            assertNull(s.error)
        }
        api.accounts = emptyList()
        val s = signIn(old)
        assertNull(s.submit("dobry"), "the server did not answer")
        assertFalse(s.unverified)
        assertNotNull(s.error)
    }

    @Test fun aSecondSubmitWhileOneRunsIsDropped() = runTest {
        api.accounts = listOf(old)
        val s = signIn(null)
        launch { s.submit("a") }
        launch { s.submit("a") }
        advanceUntilIdle()
        assertEquals(listOf("a"), api.codes)
    }

    @Test fun aNewAccountCountsOnlyWithItsEmail() {
        assertFalse(AccountSignIn.signedIn(null, null))
        assertFalse(AccountSignIn.signedIn(null, ClaudeAccount("petr")))
        assertTrue(AccountSignIn.signedIn(null, old))
        assertTrue(AccountSignIn.signedIn(ClaudeAccount("petr"), old))
    }

    // ── usage ─────────────────────────────────────────────────────────────────────────────────────────────────

    private val a = SshServer(id = "a", name = "atlas", host = "a", username = "u")
    private val b = SshServer(id = "b", name = "borealis", host = "b", username = "u")

    @Test fun aServerThatDoesNotAnswerKeepsItsOldRowsAndSaysSo() {
        var p = UsagePage().started(listOf(a, b))
        assertTrue(p.servers.all { it.read == ServerUsage.Read.LOADING })
        p = p.answered("a", listOf(old)).answered("b", listOf(old))
        p = p.started(listOf(a, b)).answered("b", emptyList())
        assertEquals(listOf(ServerUsage.Read.LOADING, ServerUsage.Read.NO_ANSWER), p.servers.map { it.read })
        assertTrue(p.servers.all { it.accounts == listOf(old) }, "nobody's rows went away")
        assertFalse(p.partial)
        assertTrue(p.fetchFailed("a").partial)
        assertFalse(p.fetchFailed("a").loading("a").partial)
        assertEquals(listOf("b"), p.started(listOf(b)).servers.map { it.serverId })
    }

    @Test fun usageColoursAreTheOnesOfTheAccountsScreen() {
        val colors = AccountColorStorage(FakeKeyValueStore())
        val slugs = (0..40).map { "ucet$it" }
        val first = slugs[0]
        val same = slugs.drop(1).first { AccountColorStorage.derivedColorFor(it) == AccountColorStorage.derivedColorFor(first) }
        val shown = usageColors(ServerUsage("a", "atlas", ServerUsage.Read.DONE, listOf(ClaudeAccount(first), ClaudeAccount(same))), colors)
        assertNotEquals(shown[first], shown[same])
        assertEquals(colors.assign(listOf(first, same)), shown)
    }

    @Test fun theDashboardShowsTheLimitsOfTheActiveSessionsLogin() {
        fun tab(id: String, slug: String?) = ClaudeSession(
            id = id, server = a, folder = "~/x", mode = ClaudeMode.YOLO, model = ClaudeModel.DEFAULT,
            tmuxSessionName = id, connectionType = ConnectionType.SSH, accountSlug = slug,
        )
        val tabs = listOf(tab("1", null), tab("2", "petr"), tab("3", "neznamy"))
        fun login(id: String?, server: String? = "a") = activeLogin(tabs, id, server, listOf(old), UsageService::usageKey)
        assertEquals("a" to "default", login("1"))
        assertEquals("a#petr" to "petr@example.org", login("2"))
        assertEquals("a#neznamy" to "neznamy", login("3"), "its own key, never the default login's numbers")
        assertNull(login(null, null))
    }
}
