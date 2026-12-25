package com.clauderemote.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.clauderemote.connection.SshKeyManager
import com.clauderemote.ui.components.DesktopWindowing
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.RemoteDirEntry
import com.clauderemote.model.RemoteDirTree
import com.clauderemote.model.SshServer
import com.clauderemote.storage.AppSettings
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.ui.components.ChoicePill
import com.clauderemote.ui.components.ColorDots
import com.clauderemote.ui.components.Segmented
import com.clauderemote.ui.theme.CRAccent
import com.jcraft.jsch.JSch
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SettingsAndLogTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(90)

    private fun key(name: String) = SshKeyManager.ManagedKey("id-$name", name, "rsa", "PRIVATE", "ssh-rsa AAAA $name", "aa:bb:cc")

    // ---- SSH keys ----

    @Test fun aGeneratedKeyLoadsAndAFailedGenerationStoresNothing() {
        val manager = SshKeyManager(FakeKeyValueStore())
        val made = manager.generateKey("notebook", "rsa", 2048).getOrThrow()
        JSch().addIdentity("k", made.privateKey.toByteArray(), made.publicKey.toByteArray(), null)
        assertTrue(made.publicKey.startsWith("ssh-rsa "))
        val refused = manager.generateKey("other", "ed25519")
        assertTrue("RSA" in refused.exceptionOrNull()!!.message!!, "says why instead of crashing the app")
        assertEquals(listOf("notebook"), manager.loadKeys().map { it.name })
    }

    @Test fun generatingShowsThatItRunsAndWhyItFailed() {
        val answer = CompletableDeferred<Result<SshKeyManager.ManagedKey>>()
        var closed = 0
        formScene(400, 500, content = { GenerateKeyDialog({ closed++ }) { answer.await() } }) {
            assertFalse(enabled("Generate"), "no name yet")
            type("notebook")
            click("Generate")
            assertTrue(shows("Generating…"))
            assertFalse(enabled("Generating…"))
            answer.complete(Result.failure(IllegalStateException("no entropy")))
            frames(6)
            assertTrue(shows("Could not generate the key: no entropy"))
            assertEquals(0, closed)
        }
    }

    /** FORM-5: 4096 bits take seconds. */
    @Test fun theKeyIsNotGeneratedOnTheUiThread() = assertTrue(
        "withContext(Dispatchers.IO) { manager.generateKey(name) }" in java.io.File("src/commonMain/kotlin/com/clauderemote/ui/SshKeysBlock.kt").readText(),
    )

    @Test fun theBinAsksBeforeItDeletesAKey() {
        val store = FakeKeyValueStore()
        store.putString("managed_ssh_keys", kotlinx.serialization.json.Json.encodeToString(kotlinx.serialization.builtins.ListSerializer(SshKeyManager.ManagedKey.serializer()), listOf(key("notebook"))))
        val manager = SshKeyManager(store)
        formScene(400, 600, content = { Column { SshKeysBlock(manager) } }) {
            assertTrue(shows("Copy public key"))
            click("Delete")
            assertEquals(1, manager.loadKeys().size)
            assertTrue(shows("Delete key notebook?"))
            click("Delete key")
            assertEquals(0, manager.loadKeys().size)
        }
    }

    // ---- settings ----

    @Test fun settingsOfferOnlyWhatWorksHere() = formScene(500, 6000, content = { SettingsScreen(AppSettings(FakeKeyValueStore()), onBack = {}) }) {
        for (dead in listOf("Auto-reconnect", "Connect timeout", "Biometric lock", "Keep alive")) assertFalse(shows(dead), dead)
        assertTrue(shows(AppShortcut.NEW_SESSION.keys) && shows(AppShortcut.PALETTE.keys), "the shortcuts that work")
        assertFalse(shows("Ctrl+N"))
    }

    @Test fun thePaletteHintsAreTheRealShortcuts() {
        val actions = buildPaletteActions(emptyList(), null, emptyList(), {}, {}, {}, {}, null, {}, {}, {}, restoreClosed = listOf("x" to {}))
        fun hint(id: String) = actions.first { it.id == id }.shortcutHint
        assertEquals(AppShortcut.NEW_SESSION.keys, hint("new_session"))
        assertEquals(AppShortcut.REOPEN_CLOSED.keys, hint("restore_closed_0"))
    }

    @Test fun everyOptionStaysInTheFrameOnOneLineOfText() = formScene(393, 600, font = 1.6f, content = {
        Box(Modifier.width(330.dp)) { Segmented(ClaudeMode.entries, ClaudeMode.YOLO, {}, Modifier.fillMaxWidth(), { it.displayName }) }
    }) {
        val all = ClaudeMode.entries.map { bounds(it.displayName) }
        val line = all.first().height
        for ((mode, b) in ClaudeMode.entries.zip(all)) {
            assertTrue(b.left >= 0f && b.right <= 330f && b.width > 30f, "$mode: $b")
            assertEquals(line, b.height, "$mode is one line high")
        }
        for (i in all.indices) for (j in 0 until i) assertFalse(all[i].overlaps(all[j]), "${ClaudeMode.entries[i]} over ${ClaudeMode.entries[j]}")
    }

    @Test fun choicesAreAsBigAsAFingerOnlyOnAPhone() {
        var picked = ""
        formScene(400, 300, content = {
            Column {
                ChoicePill(ClaudeModel.OPUS.displayName, false, { picked = "opus" }, touch = true)
                ChoicePill("Mouse", false, {}, touch = false)
                ColorDots(null, { picked = it.label }, touch = true)
            }
        }) {
            val b = bounds("Opus")
            assertTrue(b.height >= 40f && b.width >= 40f, "$b")
            assertTrue(bounds("Mouse").height < 30f, "the desktop look stays")
            tap(b.center.x, b.top + 2f)
            assertEquals("opus", picked)
            val accent = CRAccent.entries.last()
            assertTrue(bounds(accent.label).height >= 40f)
            click(accent.label)
            assertEquals(accent.label, picked)
        }
    }

    // ---- log ----

    @Test fun theLogIsClearedOnlyAfterAQuestionAndRefreshGoesToItsEnd() {
        var log = (1..200).joinToString("\n") { "line $it" }
        var cleared = 0
        formScene(400, 600, content = { LogViewerScreen({}, readLog = { log }, clearLog = { cleared++; log = "(empty log)" }) }) {
            val first = scrolled()
            assertTrue(first > 0f, "at the end")
            log += "\n" + (201..400).joinToString("\n") { "line $it" }
            click("Refresh")
            assertTrue(scrolled() > first + 1000f, "at the new end: $first -> ${scrolled()}")
            click("Clear")
            assertEquals(0, cleared)
            click("Clear") // the dialog's, composed last
            assertEquals(1, cleared)
            assertTrue(shows("(empty log)"))
        }
    }

    // ---- downloads ----

    @Test fun aRunningDownloadCanBeCancelledAndDoneConfirms() {
        var dismissed = 0
        val asked = mutableListOf<String>()
        DesktopWindowing.inWindowSurfaces = true
        try {
            formScene(420, 500, content = { DownloadPathDialog(true, null, { dismissed++ }, { asked += it }) }) {
                assertTrue(shows("Downloading"))
                click("Cancel")
            }
            assertEquals(1, dismissed)
            formScene(420, 500, content = { DownloadPathDialog(false, null, {}, { asked += it }) }) {
                assertTrue(focused(), "ready to type")
                imeAction()
                assertEquals(emptyList(), asked, "nothing to download yet")
                type(" out/plan.pdf ")
                imeAction()
            }
        } finally {
            DesktopWindowing.inWindowSurfaces = false
        }
        assertEquals(listOf("out/plan.pdf"), asked)
    }

    // ---- folder picker ----

    @Test fun thePickerAdvisesOnlyWhatWorks() {
        fun tree(vararg names: String, truncated: Boolean = false) =
            RemoteDirTree("~", mapOf("~" to names.map { RemoteDirEntry("~/$it", it, isProject = false, mtimeSeconds = 0) }), setOf("~"), truncated)
        fun picker(tree: RemoteDirTree, act: suspend FormStage.() -> Unit) =
            formScene(400, 700, content = { RemotePathPicker("~", tree, false, emptyList(), 1, { false }, {}, {}, {}, {}) }, act = act)
        picker(tree("shop", truncated = true)) {
            type("maps")
            assertTrue(shows("No folder matches") && shows("The list is incomplete"))
        }
        picker(tree(".config")) {
            click("Show hidden")
            assertTrue(shows(".config"))
        }
        picker(tree("shop", ".config")) {
            type("conf")
            assertTrue(shows("Only hidden folders match"))
            click("Show hidden")
            assertTrue(shows(".config"))
        }
    }

    // ---- import ----

    @Test fun theLauncherSurvivesAStoreThatHoldsAServerTwice() {
        val twice = SshServer(id = "s1", name = "box", host = "h", username = "u").let { listOf(it, it) }
        val storage = ServerStorage(FakeKeyValueStore()).apply { saveServers(twice) }
        formScene(400, 800, content = {
            LauncherScreen(
                servers = storage.loadServers(), activeSessions = emptyList(), sessionActivities = emptyMap(), remoteSessions = emptyList(), remoteSessionsLoading = false,
                onRefreshRemote = {}, onConnectAll = {}, onSwitchModelAll = {}, onSwitchEffortAll = {}, onRestartAllSessions = {}, onAttachRemote = {},
                onConnectServer = {}, onQuickConnect = {}, onAddServer = {}, onNewSession = {}, onEditServer = {}, onDuplicateServer = {}, onDeleteServer = {},
                onToggleFavorite = {}, onResumeSession = {}, onSessionLongPress = {}, onServerLongPress = {}, onSettings = {}, onHistory = {}, onVelin = {},
                onJarvis = {}, onUsageDashboard = {}, onCheckUpdate = {},
            )
        }) { assertTrue(shows("box")) }
    }
}
