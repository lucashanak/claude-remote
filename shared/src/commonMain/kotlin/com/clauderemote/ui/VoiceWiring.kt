package com.clauderemote.ui

import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.SessionActivity
import com.clauderemote.session.QuickTarget
import com.clauderemote.voice.assistant.VoiceAssistant
import com.clauderemote.voice.assistant.VoiceCapture
import com.clauderemote.voice.assistant.VoiceChange
import com.clauderemote.voice.assistant.VoiceItem
import com.clauderemote.voice.assistant.VoiceKind
import com.clauderemote.voice.assistant.VoicePhase
import com.clauderemote.voice.assistant.VoiceText
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** The sessions a dictated message can go to: open here on Jarvis' server [serverId]; Jarvis himself ([jarvisTab]) has his own kind. */
internal fun voiceTargets(tabs: List<ClaudeSession>, activities: Map<String, SessionActivity>, serverId: String?, jarvisTab: String?): List<VoiceTarget> =
    tabs.filter { it.server.id == serverId && it.id != jarvisTab }.distinctBy { it.tmuxSessionName }
        .map { VoiceTarget(it.tmuxSessionName, it.tabTitle, launcherStatus(it.status, activities[it.id])) }

/** What a tap on the card does: the decisions go to the [assistant], what is to be seen to the app. */
internal class VoiceDesk(
    private val assistant: VoiceAssistant,
    private val drafts: PromptDrafts,
    /** The open tab of a session on Jarvis' server, null = Jarvis' own. */
    private val tabOf: (session: String?) -> ClaudeSession?,
    private val showTab: (ClaudeSession) -> Unit,
    /** Attach a session that runs without a tab here; false = there is none. */
    private val attach: (session: String) -> Boolean,
    private val showScreen: (String) -> Unit,
    private val notice: (String) -> Unit,
) : VoiceCardActs {
    override fun undo(item: VoiceItem) { assistant.undo(item) }
    override fun change(item: VoiceItem, change: VoiceChange) { assistant.change(item, change) }
    override fun discard(item: VoiceItem) { assistant.discard(item) }
    override fun send(item: VoiceItem, again: Boolean) { assistant.send(item, again) }
    override fun markSent(item: VoiceItem) = assistant.markSent(item)
    override fun sortAgain(dictationId: String) { assistant.sortAgain(dictationId) }

    private fun target(item: VoiceItem) = tabOf(item.session.takeIf { item.kind == VoiceKind.PROMPT })

    override fun hasDraft(item: VoiceItem): Boolean = target(item) != null

    override fun draft(item: VoiceItem) {
        val tab = target(item) ?: return notice("Session není v aplikaci otevřená.")
        // to Jarvis it stays marked as dictated, so also from there it approves nothing
        val text = if (item.kind == VoiceKind.JARVIS) VoiceText.forJarvis(item.text) else item.text
        if (text == null) return notice("Text je na odeslání moc dlouhý.")
        val draft = drafts.of(tab.id)
        val before = draft.text.text
        draft.setInput(if (before.isBlank()) text else before.trimEnd() + "\n" + text)
        assistant.dismiss()
        showTab(tab)
        assistant.discard(item)
    }

    override fun look(session: String?) {
        if (show(session)) assistant.dismiss()
    }

    override fun open(item: VoiceItem) {
        val screen = item.screen
        if (screen != null) showScreen(screen) else if (item.session == null || !show(item.session)) return
        assistant.dismiss()
        assistant.opened(item)
    }

    private fun show(session: String?): Boolean {
        val tab = tabOf(session)
        if (tab != null) showTab(tab)
        else if (session == null || !attach(session)) { notice(if (session == null) "Jarvis není v aplikaci otevřený." else "Session teď na serveru nevidím."); return false }
        return true
    }
}

/** A dictation asked for without the button on the screen: the quick-settings tile and Ctrl+Shift+S. UI thread. */
internal class VoiceStarter(
    private val assistant: VoiceAssistant,
    private val capture: VoiceCapture,
    /** The switch in the settings, read at each start. */
    private val on: () -> Boolean,
    private val background: StateFlow<Boolean>,
    private val notice: (String) -> Unit,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private var lastKeyMs: Long? = null
    private var lastWriteMs: Long? = null

    /**
     * The tile: listen, and never end a dictation that runs (a tile is easily tapped twice). Android gives the microphone only
     * to an app on the screen, and the request may come before the activity is there. One that does not get there in time is
     * dropped: the microphone must not open later, when nobody asks for it any more.
     */
    suspend fun tile() = onScreen { start() }

    /** The widget's "Zeptat se wiki": by voice or in the field, as the user asked last. */
    suspend fun ask() = onScreen { start { assistant.askByVoice(capture) } }

    private suspend fun onScreen(go: () -> Unit) {
        withTimeoutOrNull(FOREGROUND_MS) { background.first { !it } } ?: return
        if (assistant.phase.value !is VoicePhase.Listening) go()
    }

    /** A target of the assistant asked from outside. [mobile]: "dictate" is the tile there, a key on the desktop. */
    suspend fun open(target: QuickTarget, mobile: Boolean) {
        when (target) {
            QuickTarget.DICTATE -> if (mobile) tile() else key()
            QuickTarget.WRITE -> write()
            QuickTarget.ASK -> ask()
            else -> Unit
        }
    }

    /** The shortcut: starts, and pressed again ends. A held key repeats the press, only the first one counts. */
    fun key() {
        val now = nowMs()
        val held = lastKeyMs?.let { now - it < HELD_MS } == true
        lastKeyMs = now
        if (!held) start()
    }

    /** Ctrl+Shift+I: straight to the field. */
    fun write() {
        val now = nowMs()
        val held = lastWriteMs?.let { now - it < HELD_MS } == true
        lastWriteMs = now
        if (!held) start { assistant.write() }
    }

    private fun start(go: () -> Unit = { assistant.dictate(capture) }) {
        val off = when {
            !on() -> "Hlasový asistent je vypnutý v nastavení."
            assistant.serverOff.value -> "Hlasový asistent je na serveru vypnutý."
            else -> return go()
        }
        notice(off)
        // it may have been switched on again meanwhile
        if (on()) assistant.refresh()
    }

    internal companion object {
        const val FOREGROUND_MS = 5_000L
        /** Longer than the wait before a held key repeats (up to 1 s in Windows). */
        const val HELD_MS = 1_100L
    }
}
