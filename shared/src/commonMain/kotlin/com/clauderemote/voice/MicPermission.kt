package com.clauderemote.voice

/** What dictation says when the microphone is refused. */
object MicPermission {
    private const val REFUSED = "Bez oprávnění mikrofonu nejde diktovat"

    /**
     * [canAskAgain]: Android's shouldShowRequestPermissionRationale after the refusal, null without an activity. False
     * mostly means a refusal for good, when the system shows no dialog any more. [byWakeWord]: nobody tapped, so the
     * same text is said once ([saidByWakeWord]) and not at every wake; null = say nothing.
     */
    fun refusedText(canAskAgain: Boolean?, byWakeWord: Boolean, saidByWakeWord: Boolean): String? = when {
        byWakeWord && saidByWakeWord -> null
        canAskAgain == false -> "$REFUSED – povol ho v nastavení aplikace"
        else -> REFUSED
    }
}
