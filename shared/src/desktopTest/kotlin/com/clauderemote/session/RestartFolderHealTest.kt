package com.clauderemote.session

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.CommFlags
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [SessionOrchestrator.folderForRestart]: a missing relative folder is healed in the tab and in storage, nothing else. */
class RestartFolderHealTest {
    private val tabs = TabManager()
    private val sessions = SessionStorage(FakeKeyValueStore())
    private val server = SshServer(id = "srv-1", name = "server", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private val o = SessionOrchestrator(ServerStorage(FakeKeyValueStore()), tabs, sessions)
    private val tab = ClaudeSession(id = "t1", server = server, folder = "lucas", mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
        tmuxSessionName = "claude-server-lucas--HA-revize", connectionType = ConnectionType.SSH)

    @BeforeTest fun setUp() { CommFlags.resetForTest(); tabs.addTab(tab) }
    @AfterTest fun tearDown() { o.shutdownForTest(); CommFlags.resetForTest() }

    @Test fun aMissingFolderIsCorrectedInTabAndStorage() {
        val probes = mutableListOf<String>()
        o.folderProbeOverride = { probes += it; "claude|/home/lucas|missing\n" }
        assertEquals("/home/lucas", runBlocking { o.folderForRestart(tab.id, tab) })
        assertEquals("/home/lucas", tabs.getTab(tab.id)?.folder)
        assertEquals("/home/lucas", sessions.load().single { it.id == tab.id }.folder)
        assertTrue(probes.single().contains("'=claude-server-lucas--HA-revize:'"), probes.single())
    }

    @Test fun anExistingFolderOrNoAnswerKeepsTheTab() {
        o.folderProbeOverride = { "claude|/data/lucas|ok" }
        assertEquals("lucas", runBlocking { o.folderForRestart(tab.id, tab) })
        o.folderProbeOverride = { null }
        assertEquals("lucas", runBlocking { o.folderForRestart(tab.id, tab) })
        o.folderProbeOverride = { throw java.io.IOException("no route") }
        assertEquals("lucas", runBlocking { o.folderForRestart(tab.id, tab) })
        assertEquals("lucas", tabs.getTab(tab.id)?.folder)
        assertTrue(sessions.load().none { it.id == tab.id }, "nothing written")
    }

    @Test fun anAbsoluteOrHomeFolderSendsNoProbe() {
        var probes = 0
        o.folderProbeOverride = { probes++; "claude|/home/lucas|missing" }
        for (f in listOf("/srv/app", "~", "~/x", "")) {
            val t = tab.copy(id = "t-$f", folder = f).also { tabs.addTab(it) }
            assertEquals(f, runBlocking { o.folderForRestart(t.id, t) })
        }
        assertEquals(0, probes)
    }

    @Test fun aFolderChangedMeanwhileWins() {
        o.folderProbeOverride = {
            tabs.updateTab(tab.id) { it.copy(folder = "/srv/other") }
            "claude|/home/lucas|missing"
        }
        assertEquals("/srv/other", runBlocking { o.folderForRestart(tab.id, tab) })
        assertEquals("/srv/other", tabs.getTab(tab.id)?.folder)
    }
}
