package com.clauderemote.ui

import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession

/**
 * The model [session] answers with now. [liveModelId], the id its newest answer came from, wins: /model changes the model
 * without touching the tab. The launch model only covers a session that has not answered yet. Null = an id this app does
 * not know (see [modelLabel]).
 */
internal fun liveModel(session: ClaudeSession, liveModelId: String?): ClaudeModel? {
    if (liveModelId.isNullOrBlank()) return session.model
    return KNOWN_FAMILIES.firstOrNull { liveModelId.contains(it.cliValue!!, ignoreCase = true) }
}

/** What the model chips show: the model's name, for an unknown id the id itself, shortened. */
internal fun modelLabel(session: ClaudeSession, liveModelId: String?): String =
    liveModel(session, liveModelId)?.displayName
        ?: liveModelId.orEmpty().substringAfterLast('/').removePrefix("claude-").let { if (it.length > MAX_ID) it.take(MAX_ID - 1) + "…" else it }

private const val MAX_ID = 14
private val KNOWN_FAMILIES = listOf(ClaudeModel.OPUS, ClaudeModel.SONNET, ClaudeModel.HAIKU, ClaudeModel.FABLE)
