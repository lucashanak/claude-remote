package com.clauderemote.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.clauderemote.model.ClaudeAccount
import com.clauderemote.ui.components.DesktopWindowing
import com.clauderemote.model.UsageBucket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccountSwitchUsageTest {
    private val main = ClaudeAccount("default", "main@example.com", "", "max", true)
    private val other = ClaudeAccount("other", "other@example.com", "", "max", false)
    private var known by mutableStateOf(mapOf<String?, List<UsageBucket>>())
    private val asked = mutableListOf<String?>()
    private val answers = mapOf<String?, CompletableDeferred<Boolean>>(null to CompletableDeferred(), "other" to CompletableDeferred())
    private var picked: String? = "nothing"

    @BeforeTest fun dialogsInTheWindow() { DesktopWindowing.inWindowSurfaces = true }
    @AfterTest fun windowsAgain() { DesktopWindowing.inWindowSurfaces = false }

    private var server by mutableStateOf("s1")
    private var open by mutableStateOf(true)
    private val cancelled = mutableListOf<String?>()

    private fun dialog(source: Boolean = true, test: suspend ComponentRig.() -> Unit) = ComponentRig.run(content = {
        if (open) SwitchAccountDialog(listOf(main, other), null, null, {}, { picked = it },
            if (source) AccountUsageSource(server, { known[it].orEmpty() }, {
                asked += it
                try { answers.getValue(it).await() } catch (e: CancellationException) { cancelled += it; throw e }
            }) else null)
    }, test = test)

    @Test fun eachLoginIsReadOnceOneAfterAnotherAndShowsItsOwnLimits() = dialog {
        frames()
        assertEquals(listOf<String?>(null), asked, "the second waits for the first")
        assertEquals(4, all("loading…", merged = false).size)
        val place = box("other@example.com")
        known = known + (null to listOf(UsageBucket("seven_day", 71, 3_000), UsageBucket("five_hour", 42, 135)))
        answers.getValue(null).complete(true); frames()
        assertTrue("5h 42 %" in texts() && "Week 71 %" in texts() && "reset 2 h 15 min" in texts(), "${texts()}")
        assertEquals(listOf(null, "other"), asked)
        assertEquals(place, box("other@example.com"), "an answer moves no login")
        known = known + ("other" to listOf(UsageBucket("five_hour", 8, 20)))
        answers.getValue("other").complete(true); frames()
        assertTrue("5h 8 %" in texts() && "reset 20 min" in texts() && "5h 42 %" in texts(), "${texts()}")
        frames(30)
        assertEquals(listOf(null, "other"), asked, "no polling")
    }

    @Test fun aFailedReadKeepsTheOldNumbersAndSaysSoWithoutAResetTime() = dialog {
        known = mapOf(null to listOf(UsageBucket("five_hour", 42, 135)))
        frames()
        assertTrue("5h 42 %" in texts() && "refreshing…" in texts(), "${texts()}")
        answers.getValue(null).complete(false); answers.getValue("other").complete(false); frames()
        assertTrue("5h 42 %" in texts() && "older number" in texts() && "not available" in texts(), "${texts()}")
        assertFalse(texts().any { it.startsWith("reset") })
    }

    @Test fun theSwitchDoesNotWaitForTheNumbers() = dialog {
        frames(); click("other@example.com"); click("Switch")
        assertEquals("other", picked)
    }

    @Test fun anotherServerStartsOver() = dialog {
        known = mapOf(null to listOf(UsageBucket("five_hour", 42, 135)))
        answers.values.forEach { it.complete(true) }; frames()
        assertTrue("reset 2 h 15 min" in texts())
        server = "s2"; frames()
        assertEquals(listOf(null, "other", null, "other"), asked, "what was read on one server says nothing about another")
    }

    @Test fun closingEndsTheReading() = dialog {
        frames(); open = false; frames()
        assertEquals(listOf<String?>(null), cancelled)
        answers.values.forEach { it.complete(true) }; frames()
        assertEquals(listOf<String?>(null), asked)
    }

    @Test fun withoutASourceNothingIsSaid() = dialog(source = false) {
        frames(); assertFalse(texts().any { "5h" in it || "loading" in it })
    }

    @Test fun theChipsNumbersStandInUntilTheEndpointAnswers() {
        assertEquals(listOf(UsageBucket("five_hour", 5), UsageBucket("seven_day", 9)), knownUsage(null, 5, 9))
        assertEquals(emptyList(), knownUsage(emptyList(), null, null))
        assertEquals(listOf(UsageBucket("five_hour", 7)), knownUsage(listOf(UsageBucket("five_hour", 7)), 5, 9))
    }
}
