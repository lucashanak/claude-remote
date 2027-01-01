package com.clauderemote

import com.clauderemote.storage.AppSettings
import com.clauderemote.voice.assistant.OrchestratorVoiceLink
import com.clauderemote.voice.assistant.VoiceAssistant
import com.clauderemote.voice.assistant.VoiceMode
import com.clauderemote.voice.assistant.VoiceQueue
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** The process' voice assistant: a send under way must not be asked for again by a recreated Activity. */
internal object VoiceHolder {
    private var assistant: VoiceAssistant? = null

    @Synchronized
    fun get(dir: File, settings: AppSettings): VoiceAssistant = assistant ?: VoiceAssistant(
        CoroutineScope(SupervisorJob() + Dispatchers.Default),
        // whichever orchestrator is current, also after a recreation
        OrchestratorVoiceLink(OrchestratorHolder.current), VoiceQueue(dir), switchedOn = { settings.voiceAssistantEnabled },
        mode = VoiceMode({ settings.voiceTextMode }, { settings.voiceTextMode = it }),
    ).also { assistant = it }
}
