package com.clauderemote.ui

import com.clauderemote.model.ClaudeAccount
import com.clauderemote.model.FolderPolicy
import com.clauderemote.model.PathCompletion
import com.clauderemote.model.PathSuggestion
import com.clauderemote.model.RemoteDirEntry
import com.clauderemote.model.RemoteDirKind
import com.clauderemote.model.RemoteDirTree
import com.clauderemote.model.SshServer
import com.clauderemote.model.TmuxSession
import com.clauderemote.storage.AppSettings
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.FolderPolicyStorage
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the Connect screen does with a tap: kill, attach, launch before the accounts answered, Go in the path field. */
class ConnectScreenActionsTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)

    private val server = SshServer(id = "s1", name = "box", host = "h", username = "u", defaultFolder = "~/shop")
    private val session = TmuxSession("claude-box-shop--basket", 1, false, "0")
    private val launched = mutableListOf<String>()
    private val killed = mutableListOf<String>()

    private fun scene(
        sessions: List<TmuxSession> = listOf(TmuxSession("claude-box-maps", 2, true, "0"), session),
        killing: Set<String> = emptySet(),
        policy: FolderPolicy? = null,
        accounts: (suspend () -> List<ClaudeAccount>)? = null,
        height: Int = 850,
        act: suspend FormStage.() -> Unit,
    ) = formScene(393, height, content = {
        ConnectScreen(
            server, sessions, tmuxListing = false, takenNames = emptySet(), appSettings = AppSettings(FakeKeyValueStore()), onBack = {},
            onKillTmux = { killed += it }, killing = killing, onLoadAccounts = accounts,
            folderPolicyStorage = FolderPolicyStorage(FakeKeyValueStore()).apply { policy?.let { set(server.id, server.defaultFolder, it) } },
            onLaunch = { _, _, _, _, tmux, isNew, account -> launched += "$tmux new=$isNew account=$account" },
        )
    }, act = act)

    // ---- kill ----

    @Test fun killAsksFirstAndOnlyThenKills() = scene {
        click("Kill")
        assertEquals(emptyList(), killed)
        assertTrue(shows("Kill session shop · basket?"))
        click("Cancel")
        assertEquals(emptyList(), killed)
        click("Kill")
        click("Kill session")
        assertEquals(listOf(session.name), killed)
    }

    @Test fun aSessionBeingKilledCanBeNeitherPickedNorKilledAgain() = scene(listOf(session), killing = setOf(session.name)) {
        assertTrue(shows("Killing…"))
        assertFalse(enabled("shop · basket"))
    }

    @Test fun aKillIsJudgedByTheListMadeAfterIt() {
        assertNull(killOutcomeError("a", killed = true, stillListed = false))
        assertNull(killOutcomeError("a", killed = false, stillListed = false), "gone is gone")
        assertNull(killOutcomeError("a", killed = true, stillListed = null), "sent, and the list says itself that it is unavailable")
        assertTrue("still running" in killOutcomeError("a", killed = true, stillListed = true)!!, "the command went out, tmux did not do it")
        assertTrue("did not answer" in killOutcomeError("a", killed = false, stillListed = null)!!)
    }

    // ---- attach ----

    @Test fun aTapOnTheNameOfASessionPicksItAndItsSettingsAreNotTheFormsToChange() = scene(height = 1200) {
        assertTrue(enabled("Plan"))
        assertTrue(shows("Launch Claude"))
        val name = bounds("shop · basket")
        tap(name.left + 150f, name.center.y)
        assertTrue(shows("Attach") && !shows("Launch Claude"))
        assertEquals(name, bounds("shop · basket"), "the list does not move under the finger")
        for (control in listOf("Plan", "Opus", "Remote path")) assertFalse(enabled(control), control)
        assertTrue(enabled("Mosh"), "the way to connect is the form's")
        assertTrue(shows("come from the running session"))
        click("Attach")
        assertEquals(listOf("${session.name} new=false account=null"), launched)
    }

    @Test fun aTapOnKillDoesNotPickTheSession() = scene {
        val kill = bounds("Kill")
        tap(kill.center.x, kill.center.y)
        assertTrue(shows("Kill session"))
        assertTrue(shows("Launch Claude"), "still a new session")
    }

    @Test fun launchIsOnTheScreenWithoutScrollingUnderFortyTwoSessions() = scene((1..42).map { TmuxSession("claude-box-project-$it", 1, false, "0") }) {
        val b = bounds("Launch Claude")
        assertTrue(b.height > 30f && b.bottom <= 850f, "$b")
    }

    // ---- accounts ----

    private val default = ClaudeAccount(slug = ClaudeAccount.DEFAULT_SLUG, isDefault = true)
    private val work = ClaudeAccount(slug = "work", isDefault = false)

    @Test fun theFoldersRuleDecidesTheAccountBeforeTheAccountsAnswer() {
        assertNull(initialAccountSlug(null, emptyList()))
        assertEquals("work", initialAccountSlug(FolderPolicy("work", emptySet()), emptyList()))
        assertEquals("work", initialAccountSlug(FolderPolicy(null, setOf("work")), emptyList()), "the only one allowed")
        assertNull(initialAccountSlug(FolderPolicy(null, setOf("work", "x")), emptyList()))
        assertNull(initialAccountSlug(FolderPolicy("default", emptySet()), emptyList()), "the default login has no slug")
        assertEquals("work", initialAccountSlug(FolderPolicy("work", emptySet()), listOf(default, work)))
        assertNull(initialAccountSlug(FolderPolicy("gone", emptySet()), listOf(default, work)), "a removed account is not launched")
    }

    @Test fun launchBeforeTheAccountsAnswerGoesToTheAccountOfTheFoldersRule() {
        val answer = CompletableDeferred<List<ClaudeAccount>>()
        scene(emptyList(), policy = FolderPolicy("work", setOf("work")), accounts = { answer.await() }) {
            assertTrue(shows("Account: work · loading…"))
            click("Launch Claude")
        }
        assertTrue(launched.single().endsWith("new=true account=work"), "$launched")
    }

    @Test fun accountsThatCouldNotBeReadAreSaidAndCanBeReadAgain() {
        var reads = 0
        scene(emptyList(), accounts = { if (reads++ == 0) emptyList() else listOf(default, work) }) {
            assertTrue(shows("Accounts unavailable"))
            click("Retry")
            assertFalse(shows("Accounts unavailable"))
            assertEquals(2, reads)
        }
    }

    // ---- Go in the path field ----

    @Test fun goLaunchesAFolderThatExistsAndTakesTheSuggestionForAnUnfinishedOne() {
        val tree = RemoteDirTree("~", mapOf("~" to listOf("ai", "ai-experiments").map { RemoteDirEntry("~/$it", it, isProject = false, mtimeSeconds = 0) }), setOf("~"))
        fun go(text: String): String? = goAction(text, tree, PathCompletion.suggest(text, tree, emptyList()).filterNot { it.path == text })
        assertTrue(PathCompletion.suggest("~/ai", tree, emptyList()).any { it.path == "~/ai-experiments" }, "it is suggested, and still not taken")
        assertNull(go("~/ai"))
        assertNull(go("~/ai/"))
        assertNull(go("~"))
        assertEquals("~/ai-experiments", go("~/ai-ex"))
        assertNull(goAction("~/new", tree, emptyList()))
        assertEquals("~/x", goAction("", tree, listOf(PathSuggestion("~/x", RemoteDirKind.RECENT))))
    }

    @Test fun aMissingFolderIsNotPromisedToAppear() {
        assertTrue("will not start" in missingFolderText("box") && "on box" in missingFolderText("box"))
    }
}
