package com.clauderemote

import com.clauderemote.storage.AppSettings
import com.clauderemote.voice.assistant.OrchestratorVoiceLink
import com.clauderemote.voice.assistant.VoiceAssistant
import com.clauderemote.voice.assistant.VoiceHomeFeed
import com.clauderemote.voice.assistant.VoiceMode
import com.clauderemote.voice.assistant.VoiceQueue
import com.clauderemote.voice.assistant.voiceHomeGuarded
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** The process' voice assistant: a send under way must not be asked for again by a recreated Activity. */
internal object VoiceHolder {
    private var assistant: VoiceAssistant? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Synchronized
    fun get(dir: File, settings: AppSettings, widget: VoiceHomeFeed): VoiceAssistant = assistant ?: VoiceAssistant(
        scope,
        // whichever orchestrator is current, also after a recreation
        OrchestratorVoiceLink(OrchestratorHolder.current), VoiceQueue(dir), switchedOn = { settings.voiceAssistantEnabled },
        mode = VoiceMode({ settings.voiceTextMode }, { settings.voiceTextMode = it }),
        wikiRecent = com.clauderemote.voice.assistant.WikiRecent({ settings.wikiRecent }, { settings.wikiRecent = it }),
    ).also { made ->
        assistant = made
        // the home screen widget shows what the app has read, and nothing it would have to fetch itself
        scope.launch(Dispatchers.IO) { made.overview.collect { voiceHomeGuarded("keep") { widget.read(it, OrchestratorHolder.current.value?.voiceServerId()) } } }
    }
}
