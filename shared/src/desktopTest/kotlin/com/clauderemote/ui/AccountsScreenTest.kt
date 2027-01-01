package com.clauderemote.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.clauderemote.model.ClaudeAccount
import com.clauderemote.model.FolderPolicy
import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.AccountService
import com.clauderemote.session.service.FolderPolicyFile
import com.clauderemote.storage.AccountColorStorage
import com.clauderemote.storage.AppSettings
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.FolderPolicyStorage
import com.clauderemote.storage.ServerStorage
import com.clauderemote.testsupport.safeDeleteTree
import kotlinx.coroutines.CompletableDeferred
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccountsScreenTest {
    private val atlas = GalleryData.atlas
    private val borealis = GalleryData.borealis
    private val settings = AppSettings(FakeKeyValueStore())
    private val storage = FolderPolicyStorage(FakeKeyValueStore())

    private fun screen(api: AccountsApi, clock: () -> Long = System::currentTimeMillis, act: suspend SceneRig.() -> Unit) {
        val orch = SessionOrchestrator(ServerStorage(FakeKeyValueStore()), TabManager())
        SceneRig.run(content = {
            AccountsScreen(AccountColorStorage(FakeKeyValueStore()), settings, listOf(atlas, borealis), null, orch, storage, {}, {}, api, clock)
        }, act = act)
    }

    @Test fun aSlowAnswerOfTheLeftServerNeverShowsUnderTheOther() {
        val answers = mapOf(atlas.id to CompletableDeferred<List<ClaudeAccount>>(), borealis.id to CompletableDeferred())
        val api = object : FakeAccountsApi() {
            override suspend fun list(serverId: String) = answers.getValue(serverId).await()
        }
        screen(api) {
            click(borealis.name)
            answers.getValue(atlas.id).complete(listOf(ClaudeAccount("default", "a@atlas.example", isDefault = true)))
            frames()
            assertFalse(shows("a@atlas.example"))
            assertEquals("", settings.rememberedDefaultAccount(borealis.id))
            answers.getValue(borealis.id).complete(listOf(ClaudeAccount("default", "b@borealis.example", isDefault = true), ClaudeAccount("druhy", "druhy@borealis.example")))
            frames()
            assertTrue(shows("b@borealis.example"))
            assertTrue(shows("Accounts · ${borealis.name}"))
            assertEquals("b@borealis.example", settings.rememberedDefaultAccount(borealis.id))
            click("Remove")
            assertTrue(shows("config on ${borealis.name} will be deleted"))
            click("Remove", -1)
            assertEquals(listOf(borealis.id to "druhy"), api.removed)
        }
    }

    @Test fun theOldServersRowsAreGoneWithTheSwitch() {
        val api = object : FakeAccountsApi() {
            override suspend fun list(serverId: String): List<ClaudeAccount> =
                if (serverId == atlas.id) GalleryData.accounts else CompletableDeferred<List<ClaudeAccount>>().await()
        }
        screen(api) {
            assertTrue(shows("petr@example.org"))
            click(borealis.name)
            assertFalse(shows("petr@example.org"))
            assertTrue(shows("Loading accounts…"))
        }
    }

    @Test fun noAnswerKeepsTheRowsAndAFailedRemovalDoesNotHideThem() {
        val api = object : FakeAccountsApi() {
            override suspend fun remove(serverId: String, slug: String) = false
        }
        api.accounts = GalleryData.accounts
        screen(api) {
            click("Remove"); click("Remove", -1)
            assertTrue(shows("Couldn't remove petr@example.org."))
            assertTrue(shows("jana@priklad.xx"))
            api.accounts = emptyList()
            click("Refresh")
            assertTrue(shows("Server didn't answer."))
            assertTrue(shows("jana@priklad.xx"))
            api.accounts = GalleryData.accounts
            click("Retry")
            assertFalse(shows("Server didn't answer."))
        }
    }

    @Test fun withoutAnyAccountAddWaits() = screen(FakeAccountsApi()) {
        assertTrue(shows("Server didn't answer."))
        assertFalse(enabled("+ Add account"))
    }

    @Test fun aRemovedRuleTheServerRefusedComesBackWithAReason() {
        val api = FakeAccountsApi()
        api.accounts = GalleryData.accounts
        api.file = FolderPolicyFile.Content(FolderPolicyStorage(FakeKeyValueStore()).run { set("x", "~/eshop", FolderPolicy("default")); exportForServer("x") })
        screen(api) {
            assertTrue(shows("~/eshop"), "the server's rule, read on entering")
            api.writes = false
            click("Remove", -1)
            Thread.sleep(150); frames()
            assertTrue(shows("Couldn't remove the rule for ~/eshop on the server."))
            assertEquals(FolderPolicy("default"), storage.forServer(atlas.id)["~/eshop"])
            api.writes = true
            click("Remove", -1)
            Thread.sleep(150); frames()
            assertFalse(shows("~/eshop"))
            assertEquals(listOf("{}"), api.written)
        }
    }

    @Test fun aRenewalThatDidNotStartDoesNotAdviseToRemoveTheAccount() {
        val api = FakeAccountsApi()
        api.accounts = GalleryData.accounts
        api.starts = false
        screen(api) {
            click("Obnovit")
            assertTrue(shows("The account was not changed."))
            assertFalse(shows("remove it"))
            api.starts = true
            api.url = "https://claude.example.com/oauth"
            click("Retry", -1)
            assertTrue(shows("Open sign-in page"))
        }
    }

    /** K3-4 */
    @Test fun aSignInTheServerCannotConfirmSaysSo() {
        val api = FakeAccountsApi()
        api.accounts = GalleryData.accounts
        api.url = "https://claude.example.com/oauth"
        var now = 0L
        screen(api, clock = { now.also { now += 60_000 } }) { // one look at the accounts and the wait is over
            click("Obnovit")
            api.accounts = GalleryData.accounts.map { it.copy(loginExpiresAtMs = 0) } // no deadline: nothing to tell a renewal by
            type("kod-123", index = nodes().count { it.config.contains(SemanticsActions.SetText) } - 1)
            click("Submit")
            kotlinx.coroutines.delay(2_300)
            frames()
            assertEquals(listOf("kod-123"), api.codes)
            assertFalse(shows("Open sign-in page"), "the dialog is done")
            assertTrue(shows("was sent, but this server doesn't tell whether the sign-in was renewed"))
        }
    }

    // ── dialogs ───────────────────────────────────────────────────────────────────────────────────────────────

    @Test fun aRefusedCodeStaysInTheFieldWithTheReason() {
        val api = FakeAccountsApi()
        api.accounts = GalleryData.accounts
        api.url = "https://claude.example.com/oauth"
        api.takesCode = false
        screen(api) {
            click("Obnovit")
            type("kod-123", index = nodes().count { it.config.contains(androidx.compose.ui.semantics.SemanticsActions.SetText) } - 1)
            click("Submit")
            assertTrue(shows("The code wasn't sent"))
            assertTrue(shows("kod-123"))
        }
    }

    @Test fun aTapBesideTheDialogAsksAndKeepsTheCode() {
        var cancelled = 0
        SceneRig.run(content = { AccountLoginDialog("https://claude.example.com/oauth", {}, {}, { cancelled++ }) }) {
            type("kod-123")
            // the in-window Dialog closes on a press outside its card
            pointer(androidx.compose.ui.input.pointer.PointerEventType.Press, androidx.compose.ui.geometry.Offset(2f, 2f))
            pointer(androidx.compose.ui.input.pointer.PointerEventType.Release, androidx.compose.ui.geometry.Offset(2f, 2f))
            frames()
            assertEquals(0, cancelled)
            assertTrue(shows("Cancel sign-in?"))
            click("Keep waiting")
            assertTrue(shows("kod-123"))
            click("Cancel")
            assertEquals(1, cancelled, "the button cancels directly")
        }
    }

    // ── the commands behind it ────────────────────────────────────────────────────────────────────────────────

    private fun sh(home: File, tmuxRc: Int, cmd: String): String {
        val bin = File(home, "bin").apply { mkdirs() }
        File(bin, "tmux").apply { writeText("#!/bin/sh\nexit $tmuxRc\n"); setExecutable(true) }
        val p = ProcessBuilder("sh", "-c", cmd).apply {
            environment()["PATH"] = "${bin.absolutePath}:/usr/bin:/bin"
            environment()["HOME"] = home.absolutePath
        }.start()
        return p.inputStream.bufferedReader().readText().also { p.waitFor() }.trim()
    }

    @Test fun aCodeForAMissingPaneIsNotReportedAsSentAndNoFileIsToldFromAFile() {
        val home = File(System.getProperty("java.io.tmpdir")).resolve("acct-cmd-${System.nanoTime()}").also { it.mkdirs() }
        try {
            assertEquals("SENT", sh(home, 0, AccountService.submitCodeCmd("petr", "a'b")))
            assertEquals("", sh(home, 1, AccountService.submitCodeCmd("petr", "a'b")))
            assertEquals(FolderPolicyFile.Missing, AccountService.parsePolicyFile(sh(home, 0, AccountService.POLICY_FILE_CMD)))
            File(home, ".claude-remote").mkdirs()
            File(home, ".claude-remote/folder-policies.json").writeText("{\"~/a\":{}}")
            assertEquals(FolderPolicyFile.Content("{\"~/a\":{}}"), AccountService.parsePolicyFile(sh(home, 0, AccountService.POLICY_FILE_CMD)))
        } finally {
            safeDeleteTree(home)
        }
    }

    // ── usage ─────────────────────────────────────────────────────────────────────────────────────────────────

    @Test fun renewingInUsageOpensTheServerOfThatCard() {
        val rig = GalleryRig(GalleryData.servers)
        val opened = mutableListOf<String>()
        try {
            SceneRig.run(h = 5000, content = { AccountUsageScreen(GalleryData.servers, rig.orch, AccountColorStorage(FakeKeyValueStore()), {}, { opened += it }) }) {
                frames(60)
                // the buttons of the cards; the refresh icon carries the same word as its description
                val renew = nodes().filter { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Obnovit" } }
                assertEquals(4, renew.size, "two lapsing logins on each server")
                renew.maxBy { it.positionInRoot.y }.config[SemanticsActions.OnClick].action!!.invoke()
                frames(2)
                assertEquals(listOf(borealis.id), opened)
            }
        } finally {
            rig.close()
        }
    }
}
