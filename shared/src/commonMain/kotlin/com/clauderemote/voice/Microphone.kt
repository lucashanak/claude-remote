package com.clauderemote.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Who records on the user's word. [label] completes "Mikrofon teď používá …". */
enum class MicUser(val label: String) {
    /** The microphone button of a message field. */
    CHAT("diktování do zprávy"),
    /** Jarvis' conversation mode. */
    JARVIS_TALK("konverzace s Jarvisem"),
    /** The voice assistant's button. */
    ASSISTANT("hlasový asistent"),
}

/**
 * One owner of the microphone at a time. Whoever the user started keeps it until it ends; another one is refused and says
 * [busyText]. The wake word takes nothing: it listens only while there is no [owner].
 */
class Microphone {
    private val lock = Any()
    private val _owner = MutableStateFlow<MicUser?>(null)
    val owner: StateFlow<MicUser?> = _owner.asStateFlow()

    /** Held until [release], which may be called more than once. */
    inner class Lease internal constructor() {
        private var held = true
        fun release() = synchronized(lock) {
            if (held) { held = false; _owner.value = null }
        }
    }

    /** null = somebody has it, [user] itself included. */
    fun take(user: MicUser): Lease? = synchronized(lock) {
        if (_owner.value != null) null else { _owner.value = user; Lease() }
    }

    /** Why [take] was refused. */
    fun busyText(): String = "Mikrofon teď používá ${owner.value?.label ?: "někdo jiný"}."

    companion object {
        /** The app's own. */
        val shared = Microphone()
    }
}
