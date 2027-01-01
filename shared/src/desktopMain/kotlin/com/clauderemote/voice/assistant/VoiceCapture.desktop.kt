package com.clauderemote.voice.assistant

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import com.clauderemote.voice.DesktopDictation
import com.clauderemote.voice.desktopDictationSilenceMs
import com.clauderemote.voice.desktopSonioxApiKey

@Composable
actual fun rememberVoiceCapture(): VoiceCapture {
    val capture = remember { DesktopVoiceCapture() }
    DisposableEffect(capture) { onDispose { capture.leave() } }
    return capture
}

/** Soniox, the desktop's only engine ([DesktopDictation]). */
internal class DesktopVoiceCapture : VoiceCapture {
    private class Running(val listener: VoiceCaptureListener) { lateinit var engine: DesktopDictation }
    @Volatile private var running: Running? = null

    override val finishMs = 6_000L

    override fun unavailable(): String? = if (desktopSonioxApiKey().isBlank()) "Chybí Soniox API klíč (Nastavení → Voice)." else null

    override fun start(listener: VoiceCaptureListener) {
        cancel()
        val mine = Running(listener)
        // the engine may report an error and a final both; the first one ends it
        fun end(tell: () -> Unit) {
            synchronized(this) { if (running !== mine) return; running = null }
            tell()
        }
        mine.engine = DesktopDictation(
            apiKey = desktopSonioxApiKey(),
            silenceMs = desktopDictationSilenceMs(),
            onListening = { if (running === mine) listener.onOpen() },
            onPartial = { if (running === mine) listener.onPartial(it) },
            onFinal = { end { listener.onFinal(it) } },
            onError = { end { mine.engine.stop(); listener.onError(it) } },
        )
        running = mine
        mine.engine.start()
    }

    override fun finish() { running?.engine?.stop() }

    override fun cancel() {
        val was = synchronized(this) { running.also { running = null } }
        was?.engine?.stop()
    }

    internal fun leave() {
        val was = running ?: return
        was.listener.onFinishing()
        finish()
    }
}
