package com.clauderemote.voice.assistant

import androidx.compose.runtime.Composable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest

/** What a [VoiceCapture] hears. Any thread; after [onFinal] or [onError] nothing more comes. */
interface VoiceCaptureListener {
    /** The microphone records from now on. An engine that cannot tell (Android's own voice dialog) never says it. */
    fun onOpen() {}
    /** Everything heard so far (not only the new words). */
    fun onPartial(text: String)
    /** The capture ended by itself (a silence, its screen went away): what was said still comes, as after [VoiceCapture.finish]. */
    fun onFinishing()
    /** Blank = nothing was said. */
    fun onFinal(text: String)
    /** [message] is Czech and is shown to the user. */
    fun onError(message: String)
}

/** One dictation at a time through the speech engine chosen in Settings → Voice. Call it from the UI thread. */
interface VoiceCapture {
    /** Czech reason why dictation cannot start (no key, no model), null = it can. The microphone permission is asked for by [start]. */
    fun unavailable(): String?
    fun start(listener: VoiceCaptureListener)
    /** End of speech: [VoiceCaptureListener.onFinal] comes within [finishMs], or never. */
    fun finish()
    /** Close the microphone; nothing of this dictation matters any more. */
    fun cancel()
    /** How long the engine may take for the last words after [finish]. */
    val finishMs: Long
}

/**
 * This platform's dictation for the voice assistant. Keep it at the root of the app: when it leaves the composition, a
 * running dictation is finished, not thrown away.
 */
@Composable
expect fun rememberVoiceCapture(): VoiceCapture

/** Runs [act] each time this (the app is in the background) has been true for [ms] without a break. */
internal suspend fun Flow<Boolean>.whenAway(ms: Long, act: () -> Unit) = collectLatest { away -> if (away) { delay(ms); act() } }
