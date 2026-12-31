package com.clauderemote.ui

import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.SessionActivity
import com.clauderemote.voice.assistant.VoiceAssistant
import com.clauderemote.voice.assistant.VoiceChange
import com.clauderemote.voice.assistant.VoiceItem
import com.clauderemote.voice.assistant.VoiceKind
import com.clauderemote.voice.assistant.VoiceText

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
