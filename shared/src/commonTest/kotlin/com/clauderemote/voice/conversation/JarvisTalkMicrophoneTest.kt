package com.clauderemote.voice.conversation

import com.clauderemote.voice.MicUser
import com.clauderemote.voice.Microphone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class JarvisTalkMicrophoneTest {
    @Test fun theConversationDoesNotStartIntoADictationAndHoldsTheMicrophoneWhileItRuns() {
        val was = JarvisTalk.host
        var starts = 0
        JarvisTalk.host = object : JarvisTalkHost {
            override fun start() { starts++; JarvisTalk.publish(TalkState(phase = TalkPhase.LISTENING)) }
            override fun stop() = JarvisTalk.publish(TalkState())
            override fun button() {}
        }
        val dictation = Microphone.shared.take(MicUser.ASSISTANT)!!
        try {
            JarvisTalk.start()
            assertEquals(0, starts)
            assertEquals("Mikrofon teď používá hlasový asistent.", JarvisTalk.problem.value)
            dictation.release()
            JarvisTalk.start()
            assertEquals(1, starts)
            assertNull(JarvisTalk.problem.value)
            JarvisTalk.publish(TalkState(phase = TalkPhase.THINKING))
            assertEquals(MicUser.JARVIS_TALK, Microphone.shared.owner.value)
            JarvisTalk.stop()
            assertNull(Microphone.shared.owner.value)
        } finally {
            dictation.release()
            JarvisTalk.publish(TalkState())
            JarvisTalk.host = was
        }
    }
}
