package com.clauderemote.session

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A tapped notification opens its session once, and its alert goes only when the session is really on screen. */
@OptIn(ExperimentalCoroutinesApi::class)
class OpenSessionRequestsTest {
    @Test fun aRequestBeforeTheFirstCompositionWaitsAndIsTakenOnce() = runTest(UnconfinedTestDispatcher()) {
        val requests = MutableStateFlow<String?>("a")
        val opened = mutableListOf<String>()
        val first = launch { requests.takeEach { opened += it } }
        assertEquals(listOf("a"), opened)
        assertNull(requests.value)
        requests.value = "b"
        requests.value = "b"
        assertEquals(listOf("a", "b", "b"), opened, "the same session tapped again opens again")
        first.cancel()
        val recreated = launch { requests.takeEach { opened += it } }
        assertEquals(3, opened.size, "a recreated screen repeats nothing")
        recreated.cancel()
    }

    @Test fun anActiveTabBehindAnotherScreenIsNotSeen() {
        assertEquals("a", sessionOnScreen(onTerminal = true, activeTabId = "a", inBackground = false))
        assertNull(sessionOnScreen(onTerminal = false, activeTabId = "a", inBackground = false), "on the Launcher")
        assertNull(sessionOnScreen(onTerminal = true, activeTabId = "a", inBackground = true))
        assertNull(sessionOnScreen(onTerminal = true, activeTabId = null, inBackground = false))
    }

    @Test fun theSessionIsSeenAgainAfterTheReturnFromTheBackground() = runTest(UnconfinedTestDispatcher()) {
        val terminal = MutableStateFlow(false)
        val tab = MutableStateFlow<String?>("a")
        val background = MutableStateFlow(false)
        val seen = mutableListOf<String>()
        val job = launch { sessionsShown(terminal, tab, background).collect { seen += it } }
        tab.value = "b"
        assertEquals(emptyList(), seen, "the active tab changed behind the Launcher")
        terminal.value = true
        background.value = true
        background.value = false
        assertEquals(listOf("b", "b"), seen)
        job.cancel()
    }
}
