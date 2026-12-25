package com.clauderemote.ui

import com.clauderemote.connection.SshKeyManager
import com.clauderemote.model.AuthMethod
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.PortForward
import com.clauderemote.model.SshServer
import com.clauderemote.ui.ServerField.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The server editor: nothing typed is lost without a question, and Save says what is missing instead of dropping it. */
class ServerEditFormTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)

    private val valid = ServerForm(name = "box", host = "box.example.org", username = "u", password = "p")
    private val server = SshServer(id = "s1", name = "box", host = "box.example.org", username = "u", password = "p")
    private val saved = mutableListOf<SshServer>()
    private var dismissed = 0
    private var accounts = 0

    private fun scene(server: SshServer? = this.server, keys: List<SshKeyManager.ManagedKey> = emptyList(), act: suspend FormStage.() -> Unit) =
        formScene(420, 1800, content = {
            ServerEditDialog(server, { dismissed++ }, { saved += it }, onManageAccounts = { accounts++ }, managedKeys = keys)
        }, act = act)

    // ---- closing ----

    @Test fun anUntouchedEditorClosesAtOnce() = scene {
        click("Cancel")
        assertEquals(1, dismissed)
        click("Claude accounts")
        assertEquals(1, accounts)
        assertFalse(shows("Discard changes?"))
    }

    @Test fun whatWasTypedIsDiscardedOnlyAfterAQuestion() = scene {
        type("other.example.org", "Host")
        for (way in listOf("Cancel", "Close", "Claude accounts")) {
            click(way)
            assertTrue(shows("Discard changes?"), way)
            click("Keep editing")
        }
        tap(3f, 3f) // beside the dialog
        assertTrue(shows("Discard changes?"), "a tap beside it")
        assertEquals(0 to 0, dismissed to accounts)
        click("Discard")
        assertEquals(1, dismissed)
    }

    // ---- saving ----

    @Test fun whatKeepsTheFormFromBeingSaved() {
        val rows = listOf(
            valid to emptySet(),
            valid.copy(name = " ") to setOf(NAME),
            valid.copy(host = "", username = "") to setOf(HOST, USERNAME),
            valid.copy(port = "") to setOf(PORT),
            valid.copy(port = "0") to setOf(PORT),
            valid.copy(port = "65535") to emptySet(),
            valid.copy(port = "99999") to setOf(PORT),
            valid.copy(password = "") to emptySet(), // a warning only
            valid.copy(newSnippet = "git pull") to emptySet(),
            valid.copy(newForwardLocal = "8080") to setOf(FORWARD_REMOTE),
            valid.copy(newForwardLocal = "80800", newForwardRemote = "80") to setOf(FORWARD_LOCAL),
            valid.copy(newForwardLocal = "8080", newForwardRemote = "80") to emptySet(),
        )
        for ((form, fields) in rows) assertEquals<Set<ServerField>>(fields, form.errors().keys, "$form")
    }

    @Test fun whatTheEditorDoesNotShowStaysAsItWas() {
        val full = server.copy(
            favorite = true, recentFolders = listOf("~/a", "~/b"), defaultClaudeMode = ClaudeMode.YOLO, defaultClaudeModel = ClaudeModel.OPUS,
            snippets = listOf("ls"), portForwards = listOf(PortForward(localPort = 1, remotePort = 2)),
        )
        val form = valid.copy(host = "new.example.org", snippets = full.snippets, portForwards = full.portForwards)
        assertEquals(full.copy(host = "new.example.org"), form.toServer(full))
        assertEquals(full, server.copy(snippets = full.snippets, portForwards = full.portForwards, defaultClaudeMode = ClaudeMode.YOLO, defaultClaudeModel = ClaudeModel.OPUS).withLiveFieldsOf(full), "a star or a folder that came while the editor was open")
        val new = form.toServer(null)
        assertTrue(new.id.isNotBlank() && new.id != form.toServer(null).id)
        assertNull(form.copy(authMethod = AuthMethod.KEY, privateKey = "k").toServer(full).password)
    }

    @Test fun saveKeepsTheStarAndTakesTheSnippetAndForwardStillBeingTyped() = scene(server.copy(favorite = true)) {
        click("Advanced")
        type("git pull", "Command")
        type("8080", "Local port")
        type("80", "Remote port")
        click("Save")
        val s = saved.single()
        assertTrue(s.favorite)
        assertEquals(listOf("git pull"), s.snippets)
        assertEquals(listOf(PortForward(localPort = 8080, remotePort = 80)), s.portForwards)
    }

    @Test fun saveNamesTheMissingFieldAndOpensAdvancedForAnUnfinishedForward() = scene {
        type("", "Username")
        assertFalse(shows(ServerForm.REQUIRED), "not before Save")
        click("Save")
        assertTrue(shows(ServerForm.REQUIRED))
        type("u", "Username")
        click("Advanced")
        type("8080", "Local port")
        click("Advanced")
        assertFalse(shows("Local port"))
        click("Save")
        assertTrue(shows("Local port") && shows(ServerForm.PORT_RANGE))
        assertEquals(emptyList(), saved)
    }

    @Test fun theCloudflareTokenIsHiddenUntilShow() = scene(server.copy(useCloudflareProxy = true, cloudflareToken = "invented-token", authMethod = AuthMethod.KEY)) {
        click("Advanced")
        assertFalse("invented" in drawnText("CF Access Token"), drawnText("CF Access Token"))
        click("Show")
        assertEquals("invented-token", drawnText("CF Access Token"))
    }

    @Test fun aManagedKeyFillsThePrivateKey() = scene(
        server.copy(authMethod = AuthMethod.KEY, password = null), listOf(SshKeyManager.ManagedKey("k", "notebook", "rsa", "PRIVATE", "PUBLIC", "aa:bb")),
    ) {
        click("Use managed key")
        click("notebook")
        click("Save")
        assertEquals("PRIVATE", saved.single().privateKey)
    }

    @Test fun aTapOnTheTextOfACheckboxFlipsIt() = scene {
        click("Advanced")
        val row = bounds("Prefer Mosh connection")
        tap(row.left + 120f, row.center.y)
        click("Save")
        assertTrue(saved.single().preferMosh)
    }
}
