package com.clauderemote.wear

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

/**
 * Wire model for the phone -> watch session snapshot (path "/sessions").
 * This module has no Gradle dependency on `androidApp` (kept dependency-free
 * — see build.gradle.kts), so it declares its own copy matching
 * androidApp's `WearSync.kt`. Keep the two in sync when the shape changes —
 * the orchestrator there adds the same `summary` field.
 */
@Serializable
data class WearSessionInfo(
    val id: String,
    val title: String,
    val status: String,
    val activity: String,
    val lastMessage: String?,
    val lastMessageAt: Long = 0,
    // One-line LLM shrnutí `lastMessage` (může být null, když se nepodařilo
    // vygenerovat nebo je vypnuté) — default null drží zpětnou kompatibilitu
    // se staršími phone builds díky `ignoreUnknownKeys` na WEAR_JSON.
    val summary: String? = null,
    // Tělo, které telefon vyřešil pro PRÁVĚ dokončený tah (nebo null). Na
    // rozdíl od `lastMessage` (snapshot `lastAssistantText` v okamžiku pushe)
    // je tohle text, kvůli kterému telefon session označil za "čeká na vás",
    // takže nepodléhá závodu mezi překlopením aktivity a doběhnutím
    // transkriptu. Preference na hodinkách: `summary` → `notifyBody` →
    // useknutá `lastMessage` (viz WearNotifier.bodyFor).
    // Trailing default + ignoreUnknownKeys drží kompatibilitu se staršími
    // phone buildy.
    val notifyBody: String? = null,
    // Identita dotazu, který řádek ukazuje (PromptFingerprint.encode() na
    // telefonu), nebo null, když není na co odpovídat. Hodinky ji neprůhledně
    // vrací s /reply a /approve a telefon nic nenapíše, pokud session mezitím
    // ukazuje jiný dotaz. Trailing default kvůli kompatibilitě.
    val prompt: String? = null,
    // "Ano" pro tenhle dotaz by server nikdy neověřil: nabízí se jen "Ne". Starší telefon pole neposílá.
    val noYes: Boolean = false,
)

@Serializable
data class WearSessionsPayload(
    val sessions: List<WearSessionInfo>,
    val sonioxApiKey: String = "",
    // TTS voice + reading speed (percent, 100 = 1.0x) mirrored from the
    // phone's Voice settings so the watch reads aloud with the same voice
    // and speed the user chose there.
    val sonioxVoice: String = "Adrian",
    val ttsSpeedPct: Int = 100,
    // Silence tolerance (ms) for on-watch dictation, mirrored from the phone.
    // Trailing default keeps compat with older phone builds (ignoreUnknownKeys).
    val dictationSilenceMs: Int = 4000,
    // `completionAlerts` (the phone's "hlásit i dokončení") is no longer read: a finished turn never alerts the wrist
    // (2026-11-08). The phone still sends it, as false, for older watch builds; ignoreUnknownKeys drops it here.
    // Jarvis F3 (mirror of androidApp's WearJarvisInfo): the tile's "Jarvis · N" row and the merged notification.
    val jarvis: WearJarvisInfo? = null,
)

@Serializable
data class WearJarvisInfo(
    val pending: Int,
    val text: String,
    val notify: Boolean,
    val buzzAt: Long = 0,
    val alive: Boolean = false,
    // F4: closes Jarvis announced, offered as "Vrátit" (the phone decides on /jarvis-undo whether it still can).
    val undo: List<WearJarvisUndo> = emptyList(),
    // Jarvis' tab on the phone: "Diktovat Jarvisovi" answers it on /reply (INSTRUCTION identity). Null = none / older phone.
    val sessionId: String? = null,
    // His newest alerts, newest first (≤ 5): the Jarvis page and the tile's sentence. Older phone = none.
    val recent: List<WearJarvisRecent> = emptyList(),
    // F5c: the id of Jarvis' question (jask) the merged notification offers "Ano" for; null = none / older phone.
    val askId: String? = null,
    // The newest shown alert's id: the same wording of a NEW alert is new content (a swipe does not hide it). Older phone = null.
    val latestId: String? = null,
)

/** Mirror of shared's WatchJarvis.Recent: one of Jarvis' alerts (Czech, one sentence, no paths). [atMs] = phone clock. */
@Serializable
data class WearJarvisRecent(val id: String, val kind: String, val text: String, val atMs: Long = 0)

/** Mirror of androidApp's WearJarvisUndo: [tmux] on [serverId], [label] = its alias. */
@Serializable
data class WearJarvisUndo(val serverId: String, val tmux: String, val label: String)

/**
 * Process-wide holder for the Soniox config synced from the phone (rides the
 * /sessions payload). Written by [WearDataListenerService] on each push, read
 * by the on-watch Soniox STT/TTS. In-memory only — re-synced on every push, so
 * it repopulates within ~a second of the app connecting; no need to persist.
 */
object SonioxKeyStore {
    @Volatile var apiKey: String = ""
        private set
    @Volatile var ttsVoice: String = "Adrian"
        private set
    @Volatile var ttsSpeedPct: Int = 100
        private set
    @Volatile var dictationSilenceMs: Int = 4000
        private set

    fun update(key: String, voice: String = "Adrian", speedPct: Int = 100, silenceMs: Int = 4000) {
        if (key.isNotBlank()) apiKey = key
        if (voice.isNotBlank()) ttsVoice = voice
        if (speedPct in 25..400) ttsSpeedPct = speedPct
        if (silenceMs in 1000..10000) dictationSilenceMs = silenceMs
    }
}

/**
 * Process-wide holder for the latest synced snapshot. Written by
 * [WearDataListenerService] (system-invoked per data change, not a
 * long-lived component you can hold a reference to) and by MainActivity's
 * one-shot initial fetch on launch; read by the Čeká page and the tile.
 * The rows are no longer a list on the wrist: only those waiting for an
 * Ano/Ne are shown ([WaitingRules]).
 */
object SessionRepository {
    private val _sessions = MutableStateFlow<List<WearSessionInfo>>(emptyList())
    val sessions: StateFlow<List<WearSessionInfo>> = _sessions

    // Elapsed realtime (not wall-clock — immune to the user/NTP changing the
    // system time) of the last successful update; 0L = never synced yet.
    // Lets the UI show data age and warn when the phone's gone quiet.
    private val _lastSyncElapsed = MutableStateFlow(0L)
    val lastSyncElapsed: StateFlow<Long> = _lastSyncElapsed

    // Distinguishes "just launched, nothing has arrived yet" from "arrived,
    // and it's genuinely empty" — both render as an empty list otherwise.
    private val _hasLoaded = MutableStateFlow(false)
    val hasLoaded: StateFlow<Boolean> = _hasLoaded

    // Jarvis' alerts as the last push carried them (null = the phone has heard nothing of Jarvis).
    private val _jarvis = MutableStateFlow<WearJarvisInfo?>(null)
    val jarvis: StateFlow<WearJarvisInfo?> = _jarvis

    fun updateJarvis(info: WearJarvisInfo?) {
        _jarvis.value = info
    }

    fun update(payload: List<WearSessionInfo>) {
        _sessions.value = payload
        _lastSyncElapsed.value = android.os.SystemClock.elapsedRealtime()
        _hasLoaded.value = true
    }
}
