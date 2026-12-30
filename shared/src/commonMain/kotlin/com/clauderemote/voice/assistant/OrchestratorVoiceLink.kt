package com.clauderemote.voice.assistant

import com.clauderemote.session.SessionOrchestrator
import kotlinx.coroutines.flow.StateFlow

/**
 * [VoiceLink] over whichever orchestrator is current (Android replaces it with a new MainActivity), as
 * `OrchestratorTalkLink` does for the conversation mode. Without one for the moment nothing is sent and nothing waits here.
 */
class OrchestratorVoiceLink(private val current: StateFlow<SessionOrchestrator?>) : VoiceLink {
    override suspend fun run(command: VoiceCommand): VoiceExec = current.value?.voiceRun(command) ?: VoiceExec.NoServer

    override suspend fun toSession(tmuxName: String, text: String): VoiceSendResult =
        current.value?.sendVoiceToSession(tmuxName, text) ?: NOT_READY

    override suspend fun toJarvis(text: String): VoiceSendResult = current.value?.sendVoiceToJarvis(text) ?: NOT_READY

    private companion object {
        val NOT_READY = VoiceSendResult.Refused("Aplikace se zrovna znovu spouští, neposláno.")
    }
}
