package com.clauderemote.session

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.service.CommFlags
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.clauderemote.storage.SessionStorage
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * "Použít reset" types `/limit-reset` and Enter, so it goes only into a tab of the right login that is connected and
 * waiting at Claude's input box: an Enter on a permission, question or rate-limit dialog picks its focused option.
 */
class LimitResetTargetTest {
    private val tabs = TabManager()
    private val server = SshServer(id = "srv-1", name = "server", host = "127.0.0.1", port = 1, username = "u", password = "p")
    private val o = SessionOrchestrator(ServerStorage(FakeKeyValueStore()), tabs, SessionStorage(FakeKeyValueStore()))

    @BeforeTest fun setUp() { CommFlags.resetForTest() }
    @AfterTest fun tearDown() { o.shutdownForTest(); CommFlags.resetForTest() }

    private fun tab(id: String, slug: String?, status: SessionStatus = SessionStatus.ACTIVE, activity: SessionActivity? = SessionActivity.WAITING_FOR_INPUT) =
        ClaudeSession(id = id, server = server, folder = "/w", mode = ClaudeMode.YOLO, model = ClaudeModel.DEFAULT,
            tmuxSessionName = "claude-server-w--$id", connectionType = ConnectionType.SSH, status = status, accountSlug = slug)
            .also { tabs.addTab(it); if (activity != null) o.statusService.updateActivity(id, activity) }

    @Test fun onlyAnIdleConnectedTabOfThatLogin() {
        tab("working", "acc", activity = SessionActivity.WORKING)
        tab("approval", "acc", activity = SessionActivity.APPROVAL_NEEDED)
        tab("offline", "acc", status = SessionStatus.DISCONNECTED)
        tab("unknown", "acc", activity = null)
        tab("otherLogin", "other")
        tab("default", null)
        assertNull(o.limitResetTarget("srv-1", "acc"))
        tab("ready", "acc")
        assertEquals("ready", o.limitResetTarget("srv-1", "acc")?.id)
        assertEquals("default", o.limitResetTarget("srv-1", null)?.id, "the default login: null slug")
        assertNull(o.limitResetTarget("srv-2", "acc"))
    }

    @Test fun theDefaultLoginMatchesBlankAndDefaultSlugs() {
        tab("d1", "default")
        assertEquals("d1", o.limitResetTarget("srv-1", null)?.id)
        assertEquals("d1", o.limitResetTarget("srv-1", "default")?.id)
        assertNull(o.limitResetTarget("srv-1", "acc"))
    }

    @Test fun theTabOnScreenWinsWhenItQualifies() {
        tab("a", "acc"); tab("b", "acc")
        assertEquals("b", o.limitResetTarget("srv-1", "acc", preferId = "b")?.id)
        assertEquals("a", o.limitResetTarget("srv-1", "acc", preferId = "nope")?.id)
    }

    @Test fun aTabThatStartedWorkingSinceTheDialogOpenedGetsNothing() {
        val t = tab("a", "acc")
        o.statusService.updateActivity("a", SessionActivity.APPROVAL_NEEDED)
        assertNotNull(o.typeLimitReset(t, "acc"), "refused, nothing typed")
    }
}
