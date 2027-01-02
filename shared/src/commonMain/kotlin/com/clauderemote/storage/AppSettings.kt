package com.clauderemote.storage

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ConnectionType
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRAccent
import com.clauderemote.ui.theme.CRDensity
import com.clauderemote.ui.theme.CRStatusViz
import com.clauderemote.ui.theme.CRTerminalScheme
import com.clauderemote.ui.theme.CRTerminalView
import com.clauderemote.ui.theme.CRVariant

class AppSettings(private val prefs: KeyValueStore) {

    /**
     * Stable per-installation id — names this device's remote log file on the
     * server (`~/.claude-remote/logs/<installId>.log`). Platform-prefixed so
     * you can tell the phone from the desktop at a glance; generated once and
     * persisted.
     */
    val installId: String
        get() {
            prefs.getString("install_id", "").takeIf { it.isNotBlank() }?.let { return it }
            val platform = if (isAndroid) "android" else "desktop"
            val id = "$platform-" + java.util.UUID.randomUUID().toString().take(8)
            prefs.putString("install_id", id)
            return id
        }

    /**
     * B2a E4: the durable state of the CRP handshake (`att`, `ie`) over these preferences, written with [KeyValueStore.putStringSync]
     * (Android `commit`); the desktop uses its own atomic file instead (`CrpAtomicFileStore`), see `Main.kt`.
     */
    internal fun crpAttemptStore(): com.clauderemote.session.service.crp.conn.CrpAttemptStore =
        com.clauderemote.session.service.crp.conn.CrpKeyValueStore(
            read = { k -> prefs.getString(k, "").ifEmpty { null } },
            writeSync = { k, v -> prefs.putStringSync(k, v) },
        )

    // Terminal
    var terminalFontSize: Int
        get() = prefs.getInt("terminal_font_size", 14)
        set(value) = prefs.putInt("terminal_font_size", value.coerceIn(8, 32))

    var terminalColorScheme: String
        get() = prefs.getString("terminal_color_scheme", "default")
        set(value) = prefs.putString("terminal_color_scheme", value)

    var terminalScrollback: Int
        get() = prefs.getInt("terminal_scrollback", 10000)
        set(value) = prefs.putInt("terminal_scrollback", value)

    /**
     * Chat (transcript) text scale in percent, multiplied onto the platform font
     * scale. Independent of [terminalFontSize] — the raw terminal renders in a
     * fixed grid, the chat reflows — but persisted the same way, so the A−/A+
     * choice survives a restart instead of snapping back to 100%.
     * Stored as an Int because [KeyValueStore] has no float accessor.
     */
    var transcriptFontPercent: Int
        get() = prefs.getInt("transcript_font_percent", 100)
        set(value) = prefs.putInt("transcript_font_percent", value.coerceIn(70, 160))

    // Claude defaults
    var defaultClaudeMode: ClaudeMode
        get() = try {
            ClaudeMode.valueOf(prefs.getString("default_claude_mode", "YOLO"))
        } catch (e: Exception) { ClaudeMode.YOLO }
        set(value) = prefs.putString("default_claude_mode", value.name)

    var defaultClaudeModel: ClaudeModel
        get() = try {
            ClaudeModel.valueOf(prefs.getString("default_claude_model", "DEFAULT"))
        } catch (e: Exception) { ClaudeModel.DEFAULT }
        set(value) = prefs.putString("default_claude_model", value.name)

    /**
     * Last seen email of a server's DEFAULT account (the `~/.claude` login).
     *
     * That account is a SLOT, not an identity: `accountSlug == null` means
     * "whatever is logged into ~/.claude right now". If someone logs that dir in
     * as a different person, every folder policy naming the default silently
     * starts allowing them. Remembering the email lets the accounts screen notice
     * and say so, rather than the change passing unseen.
     */
    fun rememberedDefaultAccount(serverId: String): String =
        prefs.getString("default_account_email_$serverId", "")

    fun setRememberedDefaultAccount(serverId: String, email: String) =
        prefs.putString("default_account_email_$serverId", email)

    // SSH defaults
    var defaultSshPort: Int
        get() = prefs.getInt("default_ssh_port", 22)
        set(value) = prefs.putInt("default_ssh_port", value)

    var defaultConnectionType: ConnectionType
        get() = try {
            ConnectionType.valueOf(prefs.getString("default_connection_type", "SSH"))
        } catch (e: Exception) { ConnectionType.SSH }
        set(value) = prefs.putString("default_connection_type", value.name)

    var sshAutoReconnect: Boolean
        get() = prefs.getBoolean("ssh_auto_reconnect", true)
        set(value) = prefs.putBoolean("ssh_auto_reconnect", value)

    var sshConnectTimeout: Int
        get() = prefs.getInt("ssh_connect_timeout", 15)
        set(value) = prefs.putInt("ssh_connect_timeout", value)

    // Connection (experimental) — communication redesign flags (CommFlags).
    // Raw switches; implications and server-side force-off are applied by
    // CommFlags.resolve, never here.
    var commPool: Boolean
        get() = prefs.getBoolean("comm_pool", true)
        set(value) = prefs.putBoolean("comm_pool", value)

    var commExec: Boolean
        get() = prefs.getBoolean("comm_exec", true)
        set(value) = prefs.putBoolean("comm_exec", value)

    var commHooks: Boolean
        get() = prefs.getBoolean("comm_hooks", true)
        set(value) = prefs.putBoolean("comm_hooks", value)

    var commLazy: Boolean
        get() = prefs.getBoolean("comm_lazy", false)
        set(value) = prefs.putBoolean("comm_lazy", value)

    var commFgDeadlink: Boolean
        get() = prefs.getBoolean("comm_fg_deadlink", false)
        set(value) = prefs.putBoolean("comm_fg_deadlink", value)

    /** Stored as written; CommFlags clamps to 5..8 (and logs) when resolving. */
    var commWarmTabs: Int
        get() = prefs.getInt("comm_warm_tabs", com.clauderemote.session.service.CommFlags.WARM_TABS_DEFAULT)
        set(value) = prefs.putInt("comm_warm_tabs", value)

    var commBgParkGraceS: Int
        get() = prefs.getInt("comm_bg_park_grace_s", com.clauderemote.session.service.CommFlags.BG_PARK_GRACE_DEFAULT_S)
        set(value) = prefs.putInt("comm_bg_park_grace_s", value)

    /**
     * Server ids with every comm group OFF. No Settings UI yet. Stored as a
     * comma-separated list in which `\` and `,` inside an id are backslash-escaped,
     * so an id containing a comma survives the round trip (plain `a,b` lists written
     * by older builds still parse the same way).
     */
    var commLegacyServers: Set<String>
        get() = decodeIdSet(prefs.getString("comm_legacy_servers", ""))
        set(value) = prefs.putString("comm_legacy_servers", encodeIdSet(value))

    /**
     * Server ids on which the user switched "Use crd" on (opt-in per server, default none). Same encoding as
     * [commLegacyServers]. Stored even while nothing acts on it; CommFlags resolves it per server.
     */
    var commCrdServers: Set<String>
        get() = decodeIdSet(prefs.getString("comm_crd_servers", ""))
        set(value) = prefs.putString("comm_crd_servers", encodeIdSet(value))

    /** Opt [serverId] in or out of crd and publish the switches. */
    fun setCommCrd(serverId: String, on: Boolean) {
        val now = commCrdServers
        commCrdServers = if (on) now + serverId else now - serverId
        publishCommFlags()
    }

    fun commFlagsRaw(): com.clauderemote.session.service.CommFlags.Raw =
        com.clauderemote.session.service.CommFlags.Raw(
            pool = commPool, exec = commExec, hooks = commHooks, lazy = commLazy,
            fgDeadlink = commFgDeadlink, warmTabs = commWarmTabs, bgParkGraceS = commBgParkGraceS,
            legacyServers = commLegacyServers, crdServers = commCrdServers,
        )

    /** Push the current switches into [com.clauderemote.session.service.CommFlags] (device defaults + per-server views). */
    fun publishCommFlags() = com.clauderemote.session.service.CommFlags.set(commFlagsRaw())

    // UI
    var suppressSystemKeyboard: Boolean
        get() = prefs.getBoolean("suppress_system_keyboard", true)
        set(value) = prefs.putBoolean("suppress_system_keyboard", value)

    var hapticFeedback: Boolean
        get() = prefs.getBoolean("haptic_feedback", false)
        set(value) = prefs.putBoolean("haptic_feedback", value)

    /**
     * Power saving: steady cursors (prompt field and terminal) and no decorative pulsing. Every frame on Linux is a
     * full-window redraw through XWayland, so a blinking caret alone kept an idle window drawing twice a second.
     * On by default everywhere (the phone too: an infinite Compose animation draws at full display refresh and
     * drains the battery). A user who set the switch explicitly keeps that value; only a never-touched switch
     * follows the default. Status dots stay visible, just steady instead of pulsing.
     */
    var powerSaving: Boolean
        get() = prefs.getBoolean("power_saving", true)
        set(value) = prefs.putBoolean("power_saving", value)

    /**
     * The most frames a second the desktop terminal (JediTerm) draws while output streams; output arriving between two
     * frames lands in the next one. jediterm's own default is 50, and on Linux every frame is a copy through XWayland
     * (2026-12-05, N100: 10–25 terminal frames a second during work). Desktop only; the phone's terminal ignores it.
     */
    var terminalMaxFps: Int
        get() = prefs.getInt("terminal_max_fps", DEFAULT_TERMINAL_FPS).coerceIn(MIN_TERMINAL_FPS, MAX_TERMINAL_FPS)
        set(value) = prefs.putInt("terminal_max_fps", value.coerceIn(MIN_TERMINAL_FPS, MAX_TERMINAL_FPS))

    /**
     * Linux desktop: run the window natively on Wayland (JetBrains Runtime's WLToolkit) when the session has
     * `WAYLAND_DISPLAY`, instead of through XWayland. Read once at start (the window system is fixed when AWT starts),
     * so a change applies after a restart. Key shared with desktopApp `NativeWayland`.
     */
    var nativeWayland: Boolean
        get() = prefs.getBoolean("linux_native_wayland", true)
        set(value) = prefs.putBoolean("linux_native_wayland", value)

    /**
     * macOS: Java2D (the Swing terminal) renders through Metal instead of the OpenGL pipeline Apple emulates over
     * Metal. Read once at start, so a change applies after a restart. Key shared with desktopApp `MacMetal`.
     */
    var macMetalRendering: Boolean
        get() = prefs.getBoolean("mac_metal_rendering", true)
        set(value) = prefs.putBoolean("mac_metal_rendering", value)

    val isDesktop: Boolean get() = !isAndroid

    val isMacDesktop: Boolean
        get() = !isAndroid && System.getProperty("os.name")?.contains("mac", ignoreCase = true) == true

    val isLinuxDesktop: Boolean
        get() = !isAndroid && System.getProperty("os.name")?.contains("linux", ignoreCase = true) == true

    private val isAndroid: Boolean
        get() = System.getProperty("java.vm.name")?.contains("dalvik", ignoreCase = true) == true

    // When Claude is awaiting a choice (AskUserQuestion / permission prompt),
    // transiently switch the active session to the raw terminal so the user can
    // answer the real TUI widget. Render-only override — never touches the
    // persisted Raw/Chat view setting.
    var autoOpenTerminalOnPrompt: Boolean
        get() = prefs.getBoolean("auto_open_terminal_on_prompt", true)
        set(value) = prefs.putBoolean("auto_open_terminal_on_prompt", value)

    /**
     * Which screen the app opens on: [START_LAUNCHER] (the default, nothing changes without a
     * choice) or [START_VELIN]. Read once, when the app's navigation state is created.
     */
    var startScreen: String
        get() = prefs.getString("start_screen", START_LAUNCHER).takeIf { it == START_VELIN } ?: START_LAUNCHER
        set(value) = prefs.putString("start_screen", if (value == START_VELIN) START_VELIN else START_LAUNCHER)

    /** The Velín has asked once whether to open the app there; it never asks again. */
    var velinStartOffered: Boolean
        get() = prefs.getBoolean("velin_start_offered", false)
        set(value) = prefs.putBoolean("velin_start_offered", value)

    /**
     * Sessions hidden from (or closed on) this device that must not come back as adopted tabs from the server's
     * `opened.d` (§15.4): `serverId<TAB>tmuxName<TAB>epochS` per line, see `HiddenAdoptions`. Per device on purpose.
     */
    var hiddenAdoptions: String
        get() = prefs.getString("hidden_adoptions", "")
        set(value) = prefs.putString("hidden_adoptions", value)

    companion object {
        const val START_LAUNCHER = "launcher"
        const val START_VELIN = "velin"
        const val DEFAULT_TERMINAL_FPS = 30
        const val MIN_TERMINAL_FPS = 15
        const val MAX_TERMINAL_FPS = 60
        /** The choices Settings offers for [terminalMaxFps]. */
        val TERMINAL_FPS_CHOICES = listOf(15, 30, 60)
    }

    // Keep alive (Android)
    var keepAliveEnabled: Boolean
        get() = prefs.getBoolean("keep_alive_enabled", true)
        set(value) = prefs.putBoolean("keep_alive_enabled", value)

    // Theme: "system", "dark", "light"
    var themeMode: String
        get() = prefs.getString("theme_mode", "system")
        set(value) = prefs.putString("theme_mode", value)

    // Notifications
    var notificationsEnabled: Boolean
        get() = prefs.getBoolean("notifications_enabled", true)
        set(value) = prefs.putBoolean("notifications_enabled", value)

    // Keyboard shortcuts (custom bindings, format: "actionId=shortcut;...")
    var customShortcuts: String
        get() = prefs.getString("custom_shortcuts", "")
        set(value) = prefs.putString("custom_shortcuts", value)

    // Notifications - task complete. Whether a finished turn alerts too, not only a
    // permission dialog or a question (NotificationPolicy). Off by default: with
    // ~50 sessions every turn end alerting was a flood. The stored key is kept, and
    // getBoolean's default is exactly the migration: the switch writes only on a
    // toggle, so a stored `true` is a user who turned it on and keeps it, while a
    // never-touched switch has no key and now reads the new default.
    var notifyOnTaskComplete: Boolean
        get() = prefs.getBoolean("notify_on_task_complete", false)
        set(value) = prefs.putBoolean("notify_on_task_complete", value)

    /**
     * Jarvis F3: "Upozornění: Každá session / Přes Jarvise", per device (the desktop may want what the phone does
     * not). Default per session, today's behaviour: navrh §3 bod 11 wants the switch on only after a week of jarvis-d
     * without an outage, so nobody is routed through him by an update.
     */
    var alertRouting: com.clauderemote.session.service.AlertRouting
        get() = com.clauderemote.session.service.AlertRouting.of(prefs.getString("alert_routing", "session"))
        set(value) = prefs.putString("alert_routing", value.wire)

    /**
     * Jarvis F5c: read his own sentences in the headset when no conversation runs (Android; never the loudspeaker).
     * On by default: without a headset connected nothing is read anyway.
     */
    var readJarvisInHeadset: Boolean
        get() = prefs.getBoolean("jarvis_read_in_headset", true)
        set(value) = prefs.putBoolean("jarvis_read_in_headset", value)

    // Security
    var biometricLockEnabled: Boolean
        get() = prefs.getBoolean("biometric_lock_enabled", false)
        set(value) = prefs.putBoolean("biometric_lock_enabled", value)

    // Sunlight-readable mode: invert all pixel colors on the Activity root
    // (Compose + AndroidView children) via a hardware color-matrix layer.
    var invertColors: Boolean
        get() = prefs.getBoolean("invert_colors", false)
        set(value) = prefs.putBoolean("invert_colors", value)

    // Appearance (CRTheme)
    var crVariant: CRVariant
        get() = runCatching { CRVariant.valueOf(prefs.getString("cr_variant", "Classic")) }.getOrDefault(CRVariant.Classic)
        set(value) = prefs.putString("cr_variant", value.name)

    var crDensity: CRDensity
        get() = runCatching { CRDensity.valueOf(prefs.getString("cr_density", "Regular")) }.getOrDefault(CRDensity.Regular)
        set(value) = prefs.putString("cr_density", value.name)

    var crAccent: CRAccent
        get() = runCatching { CRAccent.valueOf(prefs.getString("cr_accent", "Sky")) }.getOrDefault(CRAccent.Sky)
        set(value) = prefs.putString("cr_accent", value.name)

    var crStatusViz: CRStatusViz
        get() = runCatching { CRStatusViz.valueOf(prefs.getString("cr_status_viz", "Pill")) }.getOrDefault(CRStatusViz.Pill)
        set(value) = prefs.putString("cr_status_viz", value.name)

    var crTerminalView: CRTerminalView
        get() = runCatching { CRTerminalView.valueOf(prefs.getString("cr_terminal_view", "Raw")) }.getOrDefault(CRTerminalView.Raw)
        set(value) = prefs.putString("cr_terminal_view", value.name)

    var crTerminalScheme: CRTerminalScheme
        get() = runCatching { CRTerminalScheme.valueOf(prefs.getString("cr_terminal_scheme", "Default")) }.getOrDefault(CRTerminalScheme.Default)
        set(value) = prefs.putString("cr_terminal_scheme", value.name)

    // Side panel width (desktop only, dp)
    var sidePanelWidthDp: Int
        get() = prefs.getInt("side_panel_width_dp", 220).coerceIn(160, 480)
        set(value) = prefs.putInt("side_panel_width_dp", value.coerceIn(160, 480))

    /**
     * Folder groups the user collapsed in the session lists, as
     * "serverId|folder" keys (see SessionGrouping.groupKey).
     *
     * Persisted rather than held in composition on purpose: the drawer is
     * rebuilt every time it opens, and on Android the process is killed while
     * backgrounded — so remembering this in Compose state would mean
     * re-collapsing a dozen folders after every long pause, which is exactly
     * the complaint the grouping was added to fix.
     *
     * Stored as one newline-joined string. Newline, not comma: a folder name is
     * user-supplied and can contain a comma, but not a newline (tmux session
     * names cannot).
     */
    var collapsedSessionGroups: Set<String>
        get() = prefs.getString("collapsed_session_groups", "")
            .split('\n')
            .filter { it.isNotBlank() }
            .toSet()
        set(value) = prefs.putString("collapsed_session_groups", value.filter { it.isNotBlank() }.joinToString("\n"))

    /**
     * List key of the row that was at the top of the session drawer when it was
     * last closed, so reopening lands where the user left off.
     *
     * Stored as the row's KEY (session id / header key), not its index: the list
     * is rebuilt from live sessions, so an index means a different row after any
     * session appears, dies or gets renamed — which is exactly the case the
     * restore is supposed to help with. An anchor that no longer exists simply
     * restores nothing.
     */
    var sessionDrawerAnchor: String
        get() = prefs.getString("session_drawer_anchor", "")
        set(value) = prefs.putString("session_drawer_anchor", value)

    // Speech-to-text backend for dictation + voice mode.
    var sttEngine: com.clauderemote.model.SttEngine
        get() = runCatching {
            com.clauderemote.model.SttEngine.valueOf(
                prefs.getString("stt_engine", com.clauderemote.model.SttEngine.SERVER.name)
            )
        }.getOrDefault(com.clauderemote.model.SttEngine.SERVER)
        set(value) = prefs.putString("stt_engine", value.name)

    // Self-hosted OpenAI-compatible STT server (faster-whisper / Speaches).
    var sttServerUrl: String
        get() = prefs.getString("stt_server_url", "")
        set(value) = prefs.putString("stt_server_url", value.trim())

    var sttServerModel: String
        get() = prefs.getString("stt_server_model", "Systran/faster-whisper-large-v3")
        set(value) = prefs.putString("stt_server_model", value.trim())

    var sttServerApiKey: String
        get() = prefs.getString("stt_server_api_key", "")
        set(value) = prefs.putString("stt_server_api_key", value.trim())

    // Text-to-speech backend + server voice config (reuses the STT server
    // URL + API key — same Speaches instance serves both).
    var ttsEngine: com.clauderemote.model.TtsEngine
        get() = runCatching {
            com.clauderemote.model.TtsEngine.valueOf(
                prefs.getString("tts_engine", com.clauderemote.model.TtsEngine.SERVER.name)
            )
        }.getOrDefault(com.clauderemote.model.TtsEngine.SERVER)
        set(value) = prefs.putString("tts_engine", value.name)

    var ttsServerModel: String
        get() = prefs.getString("tts_server_model", "speaches-ai/piper-cs_CZ-jirka-medium")
        set(value) = prefs.putString("tts_server_model", value.trim())

    var ttsServerVoice: String
        get() = prefs.getString("tts_server_voice", "jirka")
        set(value) = prefs.putString("tts_server_voice", value.trim())

    // Reading speed / pitch as integer percent (100 = 1.0x) — prefs has no
    // Float. Rate applies to every engine; pitch + voice are on-device only.
    var ttsSpeechRatePct: Int
        get() = prefs.getInt("tts_speech_rate_pct", 100)
        set(value) = prefs.putInt("tts_speech_rate_pct", value)

    var ttsPitchPct: Int
        get() = prefs.getInt("tts_pitch_pct", 100)
        set(value) = prefs.putInt("tts_pitch_pct", value)

    var ttsSystemVoice: String
        get() = prefs.getString("tts_system_voice", "")
        set(value) = prefs.putString("tts_system_voice", value.trim())

    // Google Cloud Text-to-Speech (used when ttsEngine == GOOGLE_CLOUD).
    var googleCloudApiKey: String
        get() = prefs.getString("gcloud_tts_api_key", "")
        set(value) = prefs.putString("gcloud_tts_api_key", value.trim())

    var googleCloudVoice: String
        get() = prefs.getString("gcloud_tts_voice", "cs-CZ-Wavenet-A")
        set(value) = prefs.putString("gcloud_tts_voice", value.trim())

    // Soniox — one cloud key shared by both STT (streaming WebSocket) and
    // TTS (REST). Never committed; entered by the user in Voice settings.
    var sonioxApiKey: String
        get() = prefs.getString("soniox_api_key", "")
        set(value) = prefs.putString("soniox_api_key", value.trim())

    // Soniox voices are language-agnostic (one voice speaks any of 60+
    // languages), so this is a speaker name, not a locale — default "Adrian".
    var sonioxTtsVoice: String
        get() = prefs.getString("soniox_tts_voice", "Adrian")
        set(value) = prefs.putString("soniox_tts_voice", value.trim())

    // How long a pause ends single-shot dictation (the silence timer, ms).
    // Clamped to 1–10 s: below 1 s cuts you off mid-sentence, above 10 s just
    // hangs. Synced to the watch alongside the Soniox voice/speed.
    var dictationSilenceMs: Int
        get() = prefs.getInt("dictation_silence_ms", 4000).coerceIn(1000, 10000)
        set(value) = prefs.putInt("dictation_silence_ms", value.coerceIn(1000, 10000))

    // Voice activation (wake word) — opt-in, foreground-only. Reuses the STT
    // server: while idle + foregrounded it VAD-listens and opens the dialog
    // when the transcript contains [wakeWord]. Off by default (always-on mic).
    var wakeWordEnabled: Boolean
        get() = prefs.getBoolean("wake_word_enabled", false)
        set(value) = prefs.putBoolean("wake_word_enabled", value)

    var wakeWord: String
        get() = prefs.getString("wake_word_phrase", "claude")
        set(value) = prefs.putString("wake_word_phrase", value.trim())

    // Which wake-word engine: "SERVER" (Whisper VAD via the STT server),
    // "PORCUPINE" (on-device, needs AccessKey), or "SHERPA" (on-device KWS,
    // no account). Kept as a choice so each user can pick their tradeoff.
    var wakeEngine: String
        get() = prefs.getString("wake_engine", "SERVER")
        set(value) = prefs.putString("wake_engine", value.trim())

    // Porcupine on-device wake word (offline; access key is a license check).
    var porcupineAccessKey: String
        get() = prefs.getString("porcupine_access_key", "")
        set(value) = prefs.putString("porcupine_access_key", value.trim())

    // Built-in Porcupine keyword name (e.g. JARVIS, COMPUTER) — see
    // ai.picovoice.porcupine.Porcupine.BuiltInKeyword.
    var porcupineKeyword: String
        get() = prefs.getString("porcupine_keyword", "JARVIS")
        set(value) = prefs.putString("porcupine_keyword", value.trim())

    // Chosen wake word for the on-device sherpa-onnx KWS engine — see
    // SherpaKws.KEYWORDS (English, BPE-encoded at build time).
    var sherpaKeyword: String
        get() = prefs.getString("sherpa_keyword", "HEY CLAUDE")
        set(value) = prefs.putString("sherpa_keyword", value.trim())

    // LLM summary for watch notifications (opt-in). When a session goes to
    // WAITING_FOR_INPUT / APPROVAL_NEEDED, the phone asks a self-hosted
    // OpenAI-compatible chat model to condense lastMessage into one short
    // sentence and pushes it to the watch as the notification body.
    var llmSummaryEnabled: Boolean
        get() = prefs.getBoolean("llm_summary_enabled", false)
        set(value) = prefs.putBoolean("llm_summary_enabled", value)

    var llmSummaryUrl: String
        get() = prefs.getString("llm_summary_url", "")
        set(value) = prefs.putString("llm_summary_url", value.trim())

    var llmSummaryApiKey: String
        get() = prefs.getString("llm_summary_api_key", "")
        set(value) = prefs.putString("llm_summary_api_key", value.trim())

    var llmSummaryModel: String
        get() = prefs.getString("llm_summary_model", "chadrock-35b-ace-saber-rocmfpx-q")
        set(value) = prefs.putString("llm_summary_model", value.trim())

    // Also summarize the PHONE's own "Claude needs input" notification (not
    // just the watch push). Off by default so existing phone notifications
    // keep showing the raw message unless the user opts in.
    var llmSummaryPhone: Boolean
        get() = prefs.getBoolean("llm_summary_phone", false)
        set(value) = prefs.putBoolean("llm_summary_phone", value)

    // How long the summary should be — one of "SENTENCE" (1 short sentence),
    // "SHORT" (2–3 sentences), "PARAGRAPH" (short paragraph). Drives both the
    // system prompt and max_tokens in MessageSummarizer.
    var llmSummaryLength: String
        get() = prefs.getString("llm_summary_length", "SENTENCE")
        set(value) = prefs.putString("llm_summary_length", value.trim())

    /** The voice assistant's button (and its tile and shortcut) on this device. */
    var voiceAssistantEnabled: Boolean
        get() = prefs.getBoolean("voice_assistant_enabled", true)
        set(value) = prefs.putBoolean("voice_assistant_enabled", value)

    /** The wiki documents opened last: ids and titles, no texts. */
    var wikiRecent: String
        get() = prefs.getString("wiki_recent", "")
        set(value) = prefs.putString("wiki_recent", value)

    /** The server's last known answer whether the wiki can be read: a panel left open has its place from the start. */
    var wikiRead: Boolean
        get() = prefs.getBoolean("wiki_read", false)
        set(value) = prefs.putBoolean("wiki_read", value)

    /** The wiki beside a session: open, and how wide in dp. */
    var wikiPanelOpen: Boolean
        get() = prefs.getBoolean("wiki_panel_open", false)
        set(value) = prefs.putBoolean("wiki_panel_open", value)

    var wikiPanelWidth: Int
        get() = prefs.getInt("wiki_panel_width", 400)
        set(value) = prefs.putInt("wiki_panel_width", value)

    /** The way into the voice panel used last: true = writing, the button then opens no microphone. */
    var voiceTextMode: Boolean
        get() = prefs.getBoolean("voice_text_mode", false)
        set(value) = prefs.putBoolean("voice_text_mode", value)

    /** Where the user dragged the voice button on [screen]; null = its own place. */
    fun voiceButtonPlace(screen: VoiceButtonScreen): VoiceButtonPlace? {
        val x = prefs.getInt("voice_button_${screen.key}_x", -1)
        val y = prefs.getInt("voice_button_${screen.key}_y", -1)
        return if (x < 0 || y < 0) null else VoiceButtonPlace(x.coerceAtMost(1000) / 1000f, y.coerceAtMost(1000) / 1000f)
    }

    fun setVoiceButtonPlace(screen: VoiceButtonScreen, place: VoiceButtonPlace?) {
        fun perMille(v: Float?) = if (v == null || v.isNaN()) -1 else (v.coerceIn(0f, 1f) * 1000).toInt()
        prefs.putInt("voice_button_${screen.key}_x", perMille(place?.x))
        prefs.putInt("voice_button_${screen.key}_y", perMille(place?.y))
    }

    /** "Vrátit tlačítko na místo", on every screen. */
    fun resetVoiceButtonPlaces() = VoiceButtonScreen.entries.forEach { setVoiceButtonPlace(it, null) }

    fun loadAppearance(): AppearanceState = AppearanceState(
        variant = crVariant,
        density = crDensity,
        accent = crAccent,
        statusViz = crStatusViz,
        terminalView = crTerminalView,
        terminalScheme = crTerminalScheme,
    )

    fun saveAppearance(state: AppearanceState) {
        crVariant = state.variant
        crDensity = state.density
        crAccent = state.accent
        crStatusViz = state.statusViz
        crTerminalView = state.terminalView
        crTerminalScheme = state.terminalScheme
    }
}

enum class VoiceButtonScreen(internal val key: String) { LAUNCHER("launcher"), CHAT("chat"), TERMINAL("terminal") }

/** A part of the free width and height (0..1), so the place survives a rotation and a resized window. */
data class VoiceButtonPlace(val x: Float, val y: Float)

internal fun encodeIdSet(ids: Set<String>): String =
    ids.filter { it.isNotEmpty() }.joinToString(",") { it.replace("\\", "\\\\").replace(",", "\\,") }

internal fun decodeIdSet(text: String): Set<String> {
    val out = linkedSetOf<String>()
    val cur = StringBuilder()
    var i = 0
    while (i < text.length) {
        val ch = text[i]
        when {
            ch == '\\' && i + 1 < text.length -> { cur.append(text[i + 1]); i++ }
            ch == ',' -> { cur.toString().trim().takeIf { it.isNotEmpty() }?.let(out::add); cur.clear() }
            else -> cur.append(ch)
        }
        i++
    }
    cur.toString().trim().takeIf { it.isNotEmpty() }?.let(out::add)
    return out
}
