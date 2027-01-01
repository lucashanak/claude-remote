package com.clauderemote.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Offline Czech STT via sherpa-onnx Whisper (small int8) with Silero VAD
 * for endpointing.
 *
 * Whisper is a batch model — there are no live partial results. The flow is:
 * record → VAD detects end-of-utterance → transcribe the whole segment →
 * emit [onFinal]. For [continuous] mode (voice mode) the loop keeps going;
 * for one-shot dictation the caller stops after the first final.
 *
 * Heavy init (loading ~375 MB of ONNX) happens on the worker thread inside
 * [start]; expect a second or two before the first transcript.
 */
internal class WhisperDictation(
    private val context: Context,
    private val continuous: Boolean,
    private val onFinal: (String) -> Unit,
    private val onError: (String) -> Unit,
    // Fired (on main) when the capture is over and every transcript has been
    // delivered — also when there was none.
    private val onEnd: (() -> Unit)? = null,
    // Null = the capture ends with the first utterance (or never, [continuous]). Set: the whole dictation is one
    // [onFinal]; a breath does not end it, only this much silence or nobody speaking at all.
    private val wholeSilenceMs: Int? = null,
    // Only with [wholeSilenceMs]: what is transcribed so far, as the user speaks on.
    private val onPartial: ((String) -> Unit)? = null,
    // Only with [wholeSilenceMs], on main: the microphone is closed, the last transcriptions are still to come.
    private val onRecorded: (() -> Unit)? = null,
    // Fired (on main) once the microphone records.
    private val onListening: (() -> Unit)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    @Volatile private var stopped = false
    @Volatile private var finishing = false

    fun start() {
        if (!WhisperModelManager.isModelReady(context)) {
            postOnMain { onError("Whisper model není stažený. Otevřete Nastavení → Voice a stáhněte ho.") }
            return
        }
        if (ContextCompat.checkSelfPermission(
                context, Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            postOnMain { onError("Chybí oprávnění mikrofonu.") }
            return
        }
        if (job != null) return
        stopped = false
        job = scope.launch { try { runLoop() } finally { onEnd?.let { postOnMain(it) } } }
    }

    /** Stop listening and transcribe what was said since the last pause; [stop] drops it. */
    fun finish() {
        finishing = true
        stopped = true
    }

    fun stop() {
        stopped = true
        job?.cancel()
        job = null
    }

    @SuppressLint("MissingPermission")
    private fun runLoop() {
        // sherpa-onnx's Kotlin classes do NOT auto-load their native library
        // (no System.loadLibrary in any class), so we must load it ourselves
        // before touching OfflineRecognizer/Vad — otherwise the first native
        // call throws UnsatisfiedLinkError and dictation silently does nothing.
        runCatching { SherpaNative.ensureLoaded() }.getOrElse {
            postOnMain { onError("Nepodařilo se načíst Whisper knihovnu: ${it.message ?: "neznámá chyba"}") }
            return
        }
        val recognizer = runCatching { buildRecognizer() }.getOrElse {
            postOnMain { onError("Whisper init selhal: ${it.message ?: "neznámá chyba"}") }
            return
        }
        val vad = runCatching { buildVad() }.getOrElse {
            runCatching { recognizer.release() }
            postOnMain { onError("VAD init selhal: ${it.message ?: "neznámá chyba"}") }
            return
        }

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            runCatching { vad.release() }
            runCatching { recognizer.release() }
            postOnMain { onError("AudioRecord není dostupný.") }
            return
        }
        // Through a connected Bluetooth headset's mic when there is one —
        // see MicRoute (waits for the headset's call link, so off main).
        val mic = runCatching {
            Mic.open(context, SAMPLE_RATE, maxOf(minBuf, WINDOW_SIZE * 2 * 8))
        }.getOrElse {
            runCatching { vad.release() }
            runCatching { recognizer.release() }
            postOnMain { onError("Mikrofon nelze otevřít: ${it.message ?: "neznámá chyba"}") }
            return
        }
        val recorder = mic.recorder
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            mic.release()
            runCatching { vad.release() }
            runCatching { recognizer.release() }
            postOnMain { onError("AudioRecord se neinicializoval.") }
            return
        }

        val shortBuf = ShortArray(WINDOW_SIZE)
        try {
            recorder.startRecording()
            postOnMain { if (!stopped) onListening?.invoke() }
            if (wholeSilenceMs != null) {
                recordWhole(recorder, vad, recognizer, SpeechEnd(wholeSilenceMs))
                return
            }
            while (!stopped && scope.isActive) {
                val n = recorder.read(shortBuf, 0, shortBuf.size)
                if (n <= 0) continue
                val floats = FloatArray(n) { shortBuf[it] / 32768.0f }
                vad.acceptWaveform(floats)
                while (!vad.empty()) {
                    val segment = vad.front()
                    val text = transcribe(recognizer, segment.samples)
                    vad.pop()
                    if (text.isNotBlank()) {
                        postOnMain { onFinal(text) }
                        if (!continuous) {
                            stopped = true
                            break
                        }
                    }
                }
            }
            if (finishing) {
                vad.flush()
                val tail = StringBuilder()
                while (!vad.empty()) {
                    tail.append(' ').append(transcribe(recognizer, vad.front().samples))
                    vad.pop()
                }
                if (tail.isNotBlank()) postOnMain { onFinal(tail.toString().trim()) }
            }
        } catch (_: Throwable) {
            // Fall through to cleanup.
        } finally {
            runCatching { recorder.stop() }
            mic.release()
            runCatching { vad.release() }
            runCatching { recognizer.release() }
        }
    }

    /** The recording never waits for a transcription (it takes seconds): that runs on a thread of its own, phrase by phrase. */
    private fun recordWhole(recorder: AudioRecord, vad: Vad, recognizer: OfflineRecognizer, end: SpeechEnd) {
        val phrases = java.util.concurrent.LinkedBlockingQueue<FloatArray>()
        val said = StringBuilder()
        val writer = kotlin.concurrent.thread(name = "whisper-dictation") {
            while (true) {
                val phrase = phrases.take()
                if (phrase.isEmpty()) break
                // thrown away meanwhile
                if (stopped && !finishing) continue
                val text = transcribe(recognizer, phrase)
                if (text.isBlank()) continue
                if (said.isNotEmpty()) said.append(' ')
                val soFar = said.append(text).toString()
                postOnMain { onPartial?.invoke(soFar) }
            }
        }
        fun drain() {
            while (!vad.empty()) { vad.front().samples.takeIf { it.isNotEmpty() }?.let(phrases::add); vad.pop() }
        }
        try {
            val buf = ShortArray(WINDOW_SIZE)
            while (!stopped && scope.isActive) {
                val n = recorder.read(buf, 0, buf.size)
                if (n <= 0) continue
                vad.acceptWaveform(FloatArray(n) { buf[it] / 32768.0f })
                val voiced = vad.isSpeechDetected()
                drain()
                if (end.heard(voiced, n * 1000 / SAMPLE_RATE)) finish()
            }
            runCatching { recorder.stop() }
            if (finishing) {
                onRecorded?.let { postOnMain(it) }
                vad.flush()
                drain()
            }
        } finally {
            // also after an error: the recognizer is released only once nobody uses it
            phrases.add(FloatArray(0))
            writer.join()
        }
        if (finishing && said.isNotEmpty()) said.toString().let { all -> postOnMain { onFinal(all) } }
    }

    private fun transcribe(recognizer: OfflineRecognizer, samples: FloatArray): String {
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            recognizer.decode(stream)
            recognizer.getResult(stream).text.trim()
        } catch (_: Throwable) {
            ""
        } finally {
            runCatching { stream.release() }
        }
    }

    private fun buildRecognizer(): OfflineRecognizer {
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(
                    encoder = WhisperModelManager.path(context, WhisperModelManager.ENCODER),
                    decoder = WhisperModelManager.path(context, WhisperModelManager.DECODER),
                    language = "cs",
                    task = "transcribe",
                    tailPaddings = 1000,
                ),
                tokens = WhisperModelManager.path(context, WhisperModelManager.TOKENS),
                modelType = "whisper",
                numThreads = 2,
            ),
        )
        return OfflineRecognizer(assetManager = null, config = config)
    }

    private fun buildVad(): Vad {
        val config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = WhisperModelManager.path(context, WhisperModelManager.VAD),
                threshold = 0.5f,
                minSilenceDuration = 0.4f,
                minSpeechDuration = 0.25f,
                windowSize = WINDOW_SIZE,
                maxSpeechDuration = 15.0f,
            ),
            sampleRate = SAMPLE_RATE,
            numThreads = 1,
        )
        return Vad(assetManager = null, config = config)
    }

    companion object {
        private const val SAMPLE_RATE = 16000
        // Silero VAD operates on 512-sample windows at 16 kHz (32 ms).
        private const val WINDOW_SIZE = 512
    }
}

/**
 * Loads the sherpa-onnx native libraries exactly once. The AAR bundles the
 * .so files but no Kotlin class calls System.loadLibrary, so the host app
 * is responsible for loading before any sherpa-onnx API use.
 */
internal object SherpaNative {
    @Volatile private var loaded = false

    fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            // onnxruntime is a DT_NEEDED dep of the jni lib; load it first to
            // be safe across loaders, ignoring failure if it's auto-resolved.
            runCatching { System.loadLibrary("onnxruntime") }
            System.loadLibrary("sherpa-onnx-jni")
            loaded = true
        }
    }
}
