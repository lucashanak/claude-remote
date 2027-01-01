package com.clauderemote.voice.assistant

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.clauderemote.model.SttEngine
import com.clauderemote.session.AppBackground
import com.clauderemote.voice.CZECH_LOCALE_TAG
import com.clauderemote.voice.MicPermission
import com.clauderemote.voice.ServerDictation
import com.clauderemote.voice.SonioxDictation
import com.clauderemote.voice.WhisperDictation
import com.clauderemote.voice.WhisperModelManager
import com.clauderemote.voice.createCzechRecognizerSmart
import com.clauderemote.voice.postOnMain
import com.clauderemote.voice.recognizerErrorLabel
import com.clauderemote.voice.selectedSttEngine
import com.clauderemote.voice.sonioxConfig
import com.clauderemote.voice.sttServerConfig

@Composable
actual fun rememberVoiceCapture(): VoiceCapture {
    val context = LocalContext.current
    val capture = remember { AndroidVoiceCapture(context.applicationContext) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        capture.permissionAnswered(granted, context.activity()?.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO))
    }
    val dialog = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        capture.dialogAnswered(result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty())
    }
    // Android mutes the microphone of an app nobody sees, and it would go live again by itself hours later
    LaunchedEffect(capture) { AppBackground.background.whenAway(AWAY_MS) { capture.away() } }
    DisposableEffect(capture) {
        capture.askPermission = { permission.launch(Manifest.permission.RECORD_AUDIO) }
        capture.openDialog = { intent -> runCatching { dialog.launch(intent) }.isSuccess }
        onDispose { capture.leave() }
    }
    return capture
}

/** So long the app may be away (a glance at another one, the screen turned off by mistake) before a dictation ends. */
private const val AWAY_MS = 3_000L

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

/** The dictation engines of the message field's microphone button, behind [VoiceCapture]. Main thread only. */
internal class AndroidVoiceCapture(private val context: Context) : VoiceCapture {
    var askPermission: () -> Unit = {}
    var openDialog: (Intent) -> Boolean = { false }

    private class Running(val listener: VoiceCaptureListener) {
        var finish: () -> Unit = {}
        var cancel: () -> Unit = {}
        /** An engine of ours records; not while Android asks for the permission or has its own voice dialog open. */
        var recording = false
    }
    private var running: Running? = null

    /** The batch engines send the whole recording after the end of speech. */
    override val finishMs: Long
        get() = when (selectedSttEngine(context)) { SttEngine.SERVER, SttEngine.WHISPER -> 60_000L; else -> 6_000L }

    override fun unavailable(): String? = when (selectedSttEngine(context)) {
        SttEngine.SERVER -> "Není nastavená adresa STT serveru (Nastavení → Voice).".takeIf { sttServerConfig(context).url.isBlank() }
        SttEngine.SONIOX -> "Chybí Soniox API klíč (Nastavení → Voice).".takeIf { sonioxConfig(context).apiKey.isBlank() }
        SttEngine.WHISPER -> "Whisper model není stažený (Nastavení → Voice).".takeIf { !WhisperModelManager.isModelReady(context) }
        SttEngine.SYSTEM -> null
    }

    override fun start(listener: VoiceCaptureListener) {
        cancel()
        val mine = Running(listener)
        running = mine
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (granted) listen(mine) else askPermission()
    }

    fun permissionAnswered(granted: Boolean, canAskAgain: Boolean?) {
        val mine = running ?: return
        if (granted) listen(mine)
        else end(mine) { it.onError(MicPermission.refusedText(canAskAgain, byWakeWord = false, saidByWakeWord = false).orEmpty() + ".") }
    }

    fun dialogAnswered(text: String) { running?.let { mine -> end(mine) { it.onFinal(text) } } }

    override fun finish() { running?.finish?.invoke() }

    override fun cancel() {
        val was = running ?: return
        running = null
        was.cancel()
    }

    fun leave() {
        val mine = running ?: return
        mine.listener.onFinishing()
        mine.finish()
    }

    /** The app went to the background: what was said so far is the dictation. */
    fun away() { if (running?.recording == true) leave() }

    /** The first end counts: an engine may give a final and an error both, or an end after either. */
    private fun end(mine: Running, tell: (VoiceCaptureListener) -> Unit) {
        if (running !== mine) return
        running = null
        mine.cancel()
        tell(mine.listener)
    }

    private fun listen(mine: Running) {
        val partial: (String) -> Unit = { if (running === mine) mine.listener.onPartial(it) }
        val final: (String) -> Unit = { text -> end(mine) { it.onFinal(text) } }
        val error: (String) -> Unit = { message -> end(mine) { it.onError(message) } }
        val over = { end(mine) { it.onFinal("") } }
        val recorded = { if (running === mine) mine.listener.onFinishing() }
        val opened = { if (running === mine) mine.listener.onOpen() }
        val silenceMs = context.getSharedPreferences("claude_remote", Context.MODE_PRIVATE).getInt("dictation_silence_ms", 4000).coerceIn(1000, 10000)
        mine.recording = true
        when (selectedSttEngine(context)) {
            SttEngine.SERVER -> {
                val cfg = sttServerConfig(context)
                val d = ServerDictation(
                    context, cfg.url, cfg.model, cfg.apiKey, continuous = false, onFinal = final, onError = error, onPartial = partial, onEnd = over,
                    wholeSilenceMs = silenceMs, onRecorded = recorded, onListening = opened,
                )
                mine.finish = d::stop; mine.cancel = d::stop
                d.start()
            }
            SttEngine.WHISPER -> {
                val d = WhisperDictation(
                    context, continuous = false, onFinal = final, onError = error, onEnd = over,
                    wholeSilenceMs = silenceMs, onPartial = partial, onRecorded = recorded, onListening = opened,
                )
                mine.finish = d::finish; mine.cancel = d::stop
                d.start()
            }
            SttEngine.SONIOX -> {
                val d = SonioxDictation(
                    context, sonioxConfig(context).apiKey, continuous = false, onFinal = final, onError = error, onPartial = partial,
                    silenceMs = silenceMs, onListening = opened,
                )
                mine.finish = d::stop; mine.cancel = d::stop
                d.start()
            }
            SttEngine.SYSTEM -> recognize(mine)
        }
    }

    private fun intent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, CZECH_LOCALE_TAG)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, CZECH_LOCALE_TAG)
    }

    /** The system's voice dialog: Czech works there also where the bound recognizer does not know it. */
    private fun dialog(mine: Running) {
        mine.cancel()
        mine.cancel = {}
        mine.recording = false
        // the dialog closes by itself; a user who goes away leaves it without an answer
        mine.finish = { end(mine) { it.onFinal("") } }
        if (!openDialog(intent().putExtra(RecognizerIntent.EXTRA_PROMPT, "Mluvte česky…"))) {
            end(mine) { it.onError("Rozpoznávání řeči není dostupné, vyber jiný engine v Nastavení → Voice.") }
        }
    }

    private fun recognize(mine: Running) {
        val rec = createCzechRecognizerSmart(context) ?: return dialog(mine)
        mine.cancel = { postOnMain { runCatching { rec.cancel() }; runCatching { rec.destroy() } } }
        mine.finish = { runCatching { rec.stopListening() } }
        fun Bundle?.phrase() = this?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { if (running === mine) mine.listener.onOpen() }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { if (running === mine) mine.listener.onFinishing() }
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partial: Bundle?) {
                val phrase = partial.phrase()
                if (running === mine && phrase.isNotBlank()) mine.listener.onPartial(phrase)
            }
            override fun onResults(results: Bundle?) = end(mine) { it.onFinal(results.phrase()) }
            override fun onError(error: Int) {
                if (running !== mine) return
                when (error) {
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> dialog(mine)
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> end(mine) { it.onFinal("") }
                    else -> end(mine) { it.onError(recognizerErrorLabel(error) + ".") }
                }
            }
        })
        rec.startListening(intent().putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true).putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName))
    }
}
