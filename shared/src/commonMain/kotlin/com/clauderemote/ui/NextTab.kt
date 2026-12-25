package com.clauderemote.ui

import com.clauderemote.model.ClaudeSession

/** [recent] with [id] as the latest; only tabs that still exist. */
internal fun withRecent(recent: List<String>, id: String, existing: Set<String>): List<String> =
    listOf(id) + recent.filter { it != id && it in existing }

/**
 * The tab to show once [closedId] leaves the bar: the one used last before it, else its neighbour (the tab that moves
 * into its place), else the last one. [order] = all tabs as they lie, the closed one included; [rest] = the tabs left
 * to show. A tab in [parked] would start a connection by being opened, so it comes only when nothing else is left.
 */
internal fun nextAfterClose(
    closedId: String,
    order: List<String>,
    rest: List<ClaudeSession>,
    recent: List<String>,
    parked: Set<String>,
): String? {
    val ids = rest.map { it.id }.filter { it != closedId }
    val pool = ids.filter { it !in parked }.ifEmpty { ids }
    val at = order.indexOf(closedId)
    return recent.firstOrNull { it in pool }
        ?: order.drop(at + 1).firstOrNull { at >= 0 && it in pool }
        ?: pool.lastOrNull()
}
