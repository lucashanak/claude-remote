package com.clauderemote.session.service

import com.clauderemote.session.PromptType
import com.clauderemote.session.service.AlertAnswers.Actions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The phone's alert offers only answers that can be delivered, warns of a risky command, and never loses a typed text. */
class AlertAnswersTest {
    private val perm = NotifyKeys.prompt(NotifyKeys.hook("perm", "claude-server-x", 1_000L))!!
    private val ask = NotifyKeys.prompt(NotifyKeys.hook("ask", "claude-server-x", 2_000L))!!
    private val screen = NotifyKeys.prompt(NotifyKeys.detection(PromptType.APPROVAL_NEEDED, 7))!!
    private val ready = NotifyKeys.prompt(NotifyKeys.stop("claude-server-x", 10L))!!

    private fun of(p: PromptFingerprint?, hooks: Boolean = true, text: String? = "Bash: ls") = AlertAnswers.of(p, hooks, text)

    @Test fun anAlertThatNamesNoPromptOffersNothingAndSaysWhereToAnswer() {
        val a = of(null)
        assertEquals(Actions.NONE, a.actions)
        assertEquals("Hotovo.\nOdpověz v aplikaci", a.body("Hotovo."))
    }

    @Test fun aPermissionGetsYesAndNo() {
        assertEquals(Actions.YES_NO, of(perm).actions)
        assertEquals(Actions.YES_NO, of(perm, hooks = false).actions, "its own hook event vouches for it")
        assertEquals("Bash: ls", of(perm).body("Bash: ls"), "a harmless command: no warning")
    }

    @Test fun aPermissionTheServerCannotCheckGetsOnlyNo() {
        assertEquals(Actions.NO_ONLY, of(perm, text = "WebFetch: https://example.com").actions)
        assertEquals(Actions.YES_NO, of(perm, text = null).actions, "nothing known yet: the check itself decides")
    }

    @Test fun aDialogOnlyTheScreenSawKeepsItsButtonsWhileTheSessionHasHooks() {
        assertEquals(Actions.YES_NO, of(screen, hooks = true).actions, "the hook event may still join it")
        val a = of(screen, hooks = false, text = null)
        assertEquals(Actions.NONE, a.actions)
        assertNull(a.warning, "nothing to approve here")
    }

    @Test fun aQuestionAndAFinishedTurnTakeText() {
        assertEquals(AlertAnswers(Actions.REPLY), of(ask, text = "Smazat databázi?"))
        assertEquals(AlertAnswers(Actions.REPLY), of(ready, hooks = false))
    }

    @Test fun aRiskyOrUnknownCommandIsSaidFirst() {
        assertEquals("⚠ RIZIKOVÉ — rm -rf\nClaude chce uklidit", of(perm, text = "Bash: rm -rf build").body("Claude chce uklidit"))
        assertEquals("⚠ RIZIKOVÉ — neznámý příkaz", of(perm, text = null).warning)
    }

    @Test fun aRefusalShowsWhatWasTyped() {
        assertEquals(
            "Aplikace neběží – otevři ji a odpověz\n„použij Postgres“",
            AlertAnswers.refusedBody(RefuseReason.APP_NOT_RUNNING, "použij Postgres"),
        )
        assertEquals("Už odpovězeno", AlertAnswers.refusedBody(RefuseReason.ALREADY_ANSWERED, null))
    }

    @Test fun aTextThatMayHaveArrivedIsShownButNotOfferedForSendingAgain() {
        val no = RefuseReason.entries.filterNot { AlertAnswers.offersCopy(it, "text") }.toSet()
        assertEquals(setOf(RefuseReason.MAYBE_SENT, RefuseReason.TYPED_NOT_SENT), no)
        assertTrue("text" in AlertAnswers.refusedBody(RefuseReason.MAYBE_SENT, "text"))
        assertFalse(AlertAnswers.offersCopy(RefuseReason.PROMPT_CHANGED, null), "Ano/Ne has no text")
    }
}
