package com.clauderemote.session.service

import com.clauderemote.ui.PermRisk

/**
 * What the phone's alert for one prompt offers and says beside Claude's text. Decided once when the event arrives and
 * handed to every post of that alert (the raw one, the summary, a completion Jarvis held back).
 */
data class AlertAnswers(val actions: Actions, val warning: String? = null) {
    enum class Actions {
        /** A permission: Ano/Ne. */
        YES_NO,
        /** A permission the server could never check before typing "Ano" ([ReplyGuard.offersYes]): only Ne. */
        NO_ONLY,
        /** Typed text. */
        REPLY,
        /** Nothing: [ReplyGuard] would refuse every answer, the text says where to answer instead. */
        NONE,
    }

    /** The alert's text: the warning first, so a collapsed notification shows it too. */
    fun body(text: String): String =
        listOfNotNull(warning, text, ANSWER_IN_APP.takeIf { actions == Actions.NONE }).joinToString("\n")

    companion object {
        const val ANSWER_IN_APP = "Odpověz v aplikaci"

        /**
         * [hooksLive]: the session has hook events. Without them a dialog only the screen saw can never be verified;
         * with them its hook event may still join it as an alias, so its Ano/Ne stays. [promptText]: what the dialog
         * asks ([PromptTokens.Current.text]), never a summary of it.
         */
        fun of(prompt: PromptFingerprint?, hooksLive: Boolean, promptText: String?): AlertAnswers = when {
            prompt == null -> AlertAnswers(Actions.NONE)
            prompt.kind != PromptKind.PERMISSION -> AlertAnswers(Actions.REPLY)
            !hooksLive && !NotifyKeys.isHook(prompt.key) -> AlertAnswers(Actions.NONE)
            else -> AlertAnswers(if (ReplyGuard.offersYes(prompt, promptText)) Actions.YES_NO else Actions.NO_ONLY, riskWarning(promptText))
        }

        /** The Velín's warning for a permission asking [text], null for a harmless one; an unknown command is risky. */
        private fun riskWarning(text: String?): String? =
            PermRisk.classify(text).takeIf { it.risky }?.let { "⚠ RIZIKOVÉ — ${it.reason ?: "neznámý příkaz"}" }

        /** The alert of a refused reply: why, and what was typed, so it is not lost. */
        fun refusedBody(why: RefuseReason, typed: String?): String =
            if (typed.isNullOrBlank()) why.message else "${why.message}\n„$typed“"

        /** "Kopírovat" only for a text that surely did not reach the session: a copy invites sending it again. */
        fun offersCopy(why: RefuseReason, typed: String?): Boolean =
            !typed.isNullOrBlank() && why != RefuseReason.MAYBE_SENT && why != RefuseReason.TYPED_NOT_SENT
    }
}
