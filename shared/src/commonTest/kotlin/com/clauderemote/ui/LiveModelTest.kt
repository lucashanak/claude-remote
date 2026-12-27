package com.clauderemote.ui

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.ClaudeControlService
import com.clauderemote.session.service.ConnectionRegistry
import com.clauderemote.session.service.NotificationService
import com.clauderemote.session.service.StatusService
import com.clauderemote.session.service.TerminalIOService
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Which model the chips name, and which ones a running session can be switched to. */
class LiveModelTest {
    private fun session(model: ClaudeModel) = ClaudeSession(
        id = "s", server = SshServer(id = "srv", name = "srv", host = "127.0.0.1", username = "u"), folder = "/tmp",
        mode = ClaudeMode.YOLO, model = model, tmuxSessionName = "t", connectionType = ConnectionType.SSH,
        status = SessionStatus.ACTIVE,
    )

    @Test fun theModelOfTheNewestAnswerWinsOverTheOneAtLaunch() {
        val opus = session(ClaudeModel.OPUS)
        listOf(
            null to "Opus", "" to "Opus",
            "claude-sonnet-5-6" to "Sonnet", "claude-haiku-5-5-20260101" to "Haiku", "claude-fable-5-2" to "Fable",
            "us.anthropic.claude-opus-5-6-v1:0" to "Opus",
            "qwen4-35b" to "qwen4-35b", "models/a-local-model-with-a-long-name" to "a-local-model…",
        ).forEach { (live, label) -> assertEquals(label, modelLabel(opus, live), "live id $live") }
        assertEquals(ClaudeModel.SONNET, liveModel(opus, "claude-sonnet-5-6"))
        assertEquals(null, liveModel(opus, "qwen4-35b"))
    }

    @Test fun aRunningSessionIsNotOfferedALocalModel() {
        assertTrue(ClaudeModel.switchable.none { it.isLocal })
        assertEquals(ClaudeModel.selectable.filter { !it.isLocal }, ClaudeModel.switchable)
        val actions = buildPaletteActions(emptyList(), null, emptyList(), {}, {}, {}, {}, {}, {}, {}, {})
        assertEquals(ClaudeModel.switchable.filter { it != ClaudeModel.DEFAULT }.map { "model_${it.name}" }, actions.filter { it.category == "Model" }.map { it.id })
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun switchingToALocalModelTypesNothing() = runTest {
        val tabs = TabManager().apply { addTab(session(ClaudeModel.OPUS)) }
        val registry = ConnectionRegistry(ServerStorage(FakeKeyValueStore()), tabs)
        val status = StatusService(backgroundScope, registry, tabs, { true }, {}, {})
        val notes = NotificationService(
            scope = backgroundScope, registry = registry, tabManager = tabs, isBackground = { true },
            updateActivity = { _: String, _: SessionActivity -> }, lastAssistantEntry = { null }, entriesOf = { emptyList() }, streamOrNull = { null },
            onNeedsInput = { _, _, _, _, _, _ -> }, activityOf = { status.currentActivity(it) }, promptTokens = status.promptTokens,
        )
        val control = ClaudeControlService(this, registry, tabs, status, notes, TerminalIOService(registry)) { _, _ -> }
        val typed = StringBuilder()
        control.routeOverride = { ClaudeControlService.InputRoute({ typed.append(it); true }, { true }) }
        control.switchModel("s", ClaudeModel.LOCAL)
        advanceUntilIdle()
        assertEquals("", typed.toString())
        control.switchModel("s", ClaudeModel.SONNET)
        advanceUntilIdle()
        assertEquals("/model sonnet\r", typed.toString())
    }
}
