package com.clauderemote.ui

import com.clauderemote.testsupport.safeDeleteTree
import com.clauderemote.voice.Microphone
import com.clauderemote.voice.assistant.FakeVoiceCapture
import com.clauderemote.voice.assistant.FakeVoiceLink
import com.clauderemote.voice.assistant.VoiceAssistant
import com.clauderemote.voice.assistant.VoicePhase
import com.clauderemote.voice.assistant.VoiceQueue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The tile "Diktovat" and Ctrl+Shift+S. */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceStarterTest {
    private val root = Files.createTempDirectory("voice-start").toFile()
    private val link = FakeVoiceLink()
    private val capture = FakeVoiceCapture()
    private val away = MutableStateFlow(false)
    private val notices = ArrayList<String>()
    private var on = true
    private lateinit var assistant: VoiceAssistant

    @AfterTest fun cleanup() = safeDeleteTree(root)

    private fun TestScope.starter(): VoiceStarter {
        assistant = VoiceAssistant(backgroundScope, link, VoiceQueue(root), { on }, Microphone(), StandardTestDispatcher(testScheduler), { currentTime })
        runCurrent()
        return VoiceStarter(assistant, capture, { on }, away, { notices += it }, { currentTime })
    }

    @Test fun theTileListensOnlyOnceTheAppIsOnTheScreen() = runTest {
        val s = starter()
        away.value = true
        launch { s.tile() }; advanceTimeBy(1_000); runCurrent()
        assertTrue(capture.calls.isEmpty(), "no microphone in the background")
        away.value = false; runCurrent()
        assertEquals(listOf("start"), capture.calls)
        launch { s.tile() }; runCurrent()
        assertEquals(listOf("start"), capture.calls, "a second tap does not end what is being said")
        assertEquals(VoicePhase.Listening(), assistant.phase.value)
    }

    @Test fun aTapThatNeverBroughtTheAppUpOpensNoMicrophoneLater() = runTest {
        val s = starter()
        away.value = true
        launch { s.tile() }; advanceTimeBy(VoiceStarter.FOREGROUND_MS + 1); runCurrent()
        away.value = false; runCurrent()
        assertTrue(capture.calls.isEmpty())
    }

    @Test fun aHeldKeyStartsOnceAndTheSecondPressEnds() = runTest {
        val s = starter()
        s.key()
        advanceTimeBy(1_000); s.key()
        repeat(40) { advanceTimeBy(30); s.key() }
        assertEquals(listOf("start"), capture.calls)
        advanceTimeBy(1_500); s.key()
        assertEquals(listOf("start", "finish"), capture.calls)
    }

    @Test fun switchedOffItSaysWhy() = runTest {
        val s = starter()
        on = false
        s.key(); s.tile()
        assertEquals(List(2) { "Hlasový asistent je vypnutý v nastavení." }, notices)
        on = true
        link.enabled = false
        assistant.refresh(); runCurrent()
        s.tile()
        assertEquals("Hlasový asistent je na serveru vypnutý.", notices.last())
        assertTrue(capture.calls.isEmpty())
        // switched on again on the server: the refusal asked, the next tap listens
        link.enabled = true; runCurrent()
        s.tile()
        assertEquals(listOf("start"), capture.calls)
    }
}
