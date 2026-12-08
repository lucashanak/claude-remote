package com.clauderemote.session

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import com.clauderemote.session.service.ManifestCommands
import com.clauderemote.session.service.Pace
import com.clauderemote.session.service.RemoteExec
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A relaunch of a tab holding a relative folder cds into the manifest's folder: after the tmux death of 2026-12-08 the
 * desktop created HA revize itself with `cd 'lucas'` (its tab's folder, from the tmux name), which failed and left a
 * bare prompt, while the manifest said /home/lucas.
 */
class RebuildFolderTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)

    @Test fun onlyARelativeFolderWithTheSameLastSegmentTakesTheManifests() {
        assertEquals("/home/lucas", ClaudeConfig.folderFromManifest("lucas", "/home/lucas"))
        assertEquals("/home/lucas/kontexta", ClaudeConfig.folderFromManifest("kontexta", "/home/lucas/kontexta/"))
        assertEquals("/srv/a/b", ClaudeConfig.folderFromManifest("a/b", "/srv/a/b"))
        assertNull(ClaudeConfig.folderFromManifest("lucas", "/home/other"), "another folder: not this session's")
        assertNull(ClaudeConfig.folderFromManifest("a/b", "/x/b"), "the whole relative path must match")
        assertNull(ClaudeConfig.folderFromManifest("lucas", "/home/xlucas"), "a segment, not a suffix of one")
        assertNull(ClaudeConfig.folderFromManifest("lucas", "lucas"), "a relative manifest folder fixes nothing")
        assertNull(ClaudeConfig.folderFromManifest("lucas", null))
        assertNull(ClaudeConfig.folderFromManifest("lucas", "/"))
        for (f in listOf("/home/lucas", "~", "~/lucas", "")) assertNull(ClaudeConfig.folderFromManifest(f, "/home/lucas"), f)
    }

    private val tabs = TabManager()
    private val sessions = SessionStorage(FakeKeyValueStore())
    private val storage = ServerStorage(FakeKeyValueStore())
    private val server = SshServer(id = "srv-1", name = "server", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private val name = "claude-server-lucas-yolo--HA-revize"
    private val tab = ClaudeSession(id = "t1", server = server, folder = "lucas", mode = ClaudeMode.YOLO, model = ClaudeModel.OPUS,
        tmuxSessionName = name, connectionType = ConnectionType.SSH)
    private var answer: String? = null
    private var reads = 0
    private lateinit var o: SessionOrchestrator

    @BeforeTest fun setUp() {
        CommFlags.resetForTest(); storage.addServer(server); tabs.addTab(tab)
        o = SessionOrchestrator(storage, tabs, sessions)
        o.connectionRegistry.remoteExec = object : RemoteExec {
            override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace): ExecResult =
                throw ExecUnavailable(ExecUnavailableReason.NOT_UP)
        }
        o.manifestFallbackRead = { reads++; answer }
    }
    @AfterTest fun tearDown() { o.shutdownForTest(); CommFlags.resetForTest() }

    private fun manifest(folder: String) = "${ManifestCommands.CLOSE_STATE_SEPARATOR}\n" +
        """[{"id":"x","serverId":"srv-1","folder":"$folder","mode":"YOLO","model":"OPUS","tmuxSessionName":"$name"}]""" + "\n"

    @Test fun theManifestsFolderGoesIntoTheTabAndStorage() {
        answer = manifest("/home/lucas")
        assertEquals("/home/lucas", runBlocking { withTimeout(30_000) { o.folderForRebuild(tab) } })
        assertEquals("/home/lucas", tabs.getTab(tab.id)?.folder)
        assertEquals("/home/lucas", sessions.load().single { it.id == tab.id }.folder)
    }

    @Test fun noAnswerNoEntryOrAnotherFolderKeepsTheTabs() {
        for (a in listOf(null, "${ManifestCommands.CLOSE_STATE_SEPARATOR}\n[]\n", manifest("/srv/elsewhere"))) {
            answer = a
            assertEquals("lucas", runBlocking { withTimeout(30_000) { o.folderForRebuild(tab) } }, "answer=$a")
        }
        assertEquals("lucas", tabs.getTab(tab.id)?.folder)
        assertTrue(sessions.load().none { it.id == tab.id }, "nothing written")
    }

    @Test fun anAbsoluteFolderReadsNothing() {
        answer = manifest("/home/lucas")
        val t = tab.copy(id = "t2", folder = "/srv/app").also { tabs.addTab(it) }
        assertEquals("/srv/app", runBlocking { withTimeout(30_000) { o.folderForRebuild(t) } })
        assertEquals(0, reads)
    }
}
