package com.clauderemote.ui

import com.clauderemote.ui.theme.CRAccent
import com.clauderemote.ui.theme.CRColorTokens
import com.clauderemote.ui.theme.CRVariant
import com.clauderemote.voice.TtsPhase
import com.clauderemote.voice.TtsPlayerState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The plain decisions behind the chat cards: what a prompt, a code block and the read-aloud bar say. */
class TranscriptCardTextTest {
    @Test fun pastedTextLosesItsTagsAndStaysMarkedAsPasted() {
        val text = "Mrkni:\n<pasted_content id=\"a1\">\nŘádek 1\n  řádek 2\n</pasted_content>\nCo s tím?"
        assertEquals(
            listOf(PromptPart("Mrkni:", false), PromptPart("Řádek 1\n  řádek 2", true), PromptPart("Co s tím?", false)),
            promptParts(text),
        )
    }

    @Test fun onlyACompletePairOfTagsCounts() {
        for (text in listOf("obyčejný text\n", "co je <pasted_content id=\"a\"> v přepisu?", "</pasted_content>", ""))
            assertEquals(listOf(PromptPart(text, false)), promptParts(text))
    }

    @Test fun aFenceInAListItemLosesTheItemsIndent() {
        assertEquals("fun a() {\n    b()\n}", fenceInnerText("```kotlin\n   fun a() {\n       b()\n   }\n   ```", indent = 3))
        assertEquals("a\n\tb", fenceInnerText("```\n\ta\n\t\tb\n\t```", indent = 4))
        // A line written further left than the item gives up only what it has.
        assertEquals("a\n b", fenceInnerText("```\n a\n    b\n```", indent = 3))
        assertEquals("  a", fenceInnerText("```\n  a\n```"))
    }

    @Test fun theReadAloudBarLeadsWithTheReasonItIsSilent() {
        val s = TtsPlayerState(TtsPhase.INTERRUPTED, 2, 12, "text", "došel kredit")
        assertEquals("došel kredit · Odstavec 3/12", ttsStatusLine(s))
        assertTrue(ttsStatusLine(s.copy(phase = TtsPhase.WAITING_NETWORK)).startsWith("čekám na signál"))
    }

    @Test fun theReadAloudBarIsReadableInEveryState() {
        for (v in CRVariant.entries) {
            val c = CRColorTokens.forVariant(v, CRAccent.Sky)
            for (p in TtsPhase.entries) assertEquals(1f, ttsStatusColor(p, c).alpha, "$v $p")
            assertEquals(c.approval, ttsStatusColor(TtsPhase.INTERRUPTED, c))
            assertEquals(c.approval, ttsStatusColor(TtsPhase.WAITING_NETWORK, c))
        }
    }
}
