package com.clauderemote.session.service.crp.input

import com.clauderemote.util.Stopwatch
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InputFenceTest {
    @AfterTest fun clean() = InputFence.resetForTest()

    private fun fence(body: suspend TestScope.() -> Unit) = runTest {
        InputFence.resetForTest()
        InputFence.clock = Stopwatch({ testScheduler.currentTime }, { testScheduler.currentTime })
        body()
    }

    private fun TestScope.pass(ms: Long) { advanceTimeBy(ms); runCurrent() }

    @Test fun inputIsOverdueOnceItsAnswerIsLateOrItsConnectionHasEnded() = fence {
        var ended = false
        val key = InputFence.sent("srv", "a", "d", 11_000, "tab") { ended }
        assertFalse(InputFence.overdue("srv", "a", "tab"), "right behind the key")
        pass(InputFence.ANSWER_MS - 1)
        assertFalse(InputFence.overdue("srv", "a", "tab"))
        ended = true
        assertTrue(InputFence.overdue("srv", "a", "tab"), "nobody will answer any more")
        ended = false
        pass(1)
        assertTrue(InputFence.overdue("srv", "a", "tab"), "late")
        assertFalse(InputFence.overdue("srv", "b", "other"))
        assertFalse(InputFence.overdue("srv-2", "a", "tab"))
        pass(10_000)
        assertFalse(InputFence.overdue("srv", "a", "tab"), "it cannot be written any more")
        key.settled()
        InputFence.sent("srv", "a", "d", 11_000) { true }.settled()
        assertFalse(InputFence.overdue("srv", "a"), "answered")
    }

    @Test fun aRenamedSessionIsKnownByItsTab() = fence {
        val key = InputFence.sent("srv", "old", "d", 11_000, "tab") { true }
        assertEquals(11_000, InputFence.leftMs("srv", "new", "tab"))
        assertTrue(InputFence.overdue("srv", "new", "tab"))
        assertEquals(11_000, InputFence.leftMs("srv", "old", "another"), "the name alone is enough too")
        assertEquals(0, InputFence.leftMs("srv", "new", "another"))
        assertEquals(0, InputFence.leftMs("srv-2", "new", "tab"))
        val renamed = async { InputFence.await("srv", "new", "tab") }
        pass(5_000)
        assertFalse(renamed.isCompleted)
        key.settled(); runCurrent()
        assertTrue(renamed.isCompleted)
        InputFence.sent("srv", "old", "d", 11_000)
        assertEquals(0, InputFence.leftMs("srv", "new"), "two tabs nobody knows are not one")
    }

    @Test fun inputSentDuringTheWaitDoesNotMakeItLonger() = fence {
        InputFence.sent("srv", "a", "d", 11_000)
        val typing = launch { while (true) { InputFence.sent("srv", "a", "d", 11_000).let { launch { delay(500); it.settled() } }; delay(300) } }
        runCurrent()
        val waited = async { InputFence.await("srv", "a"); testScheduler.currentTime }
        pass(12_000)
        typing.cancel()
        assertTrue(waited.isCompleted)
        assertEquals(11_000, waited.await())
    }
}
