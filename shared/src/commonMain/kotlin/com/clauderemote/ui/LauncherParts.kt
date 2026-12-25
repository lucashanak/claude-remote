package com.clauderemote.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SessionStatus
import com.clauderemote.ui.components.CRStatus
import com.clauderemote.ui.theme.CRTheme

/** A card's status: what Claude does in a connected tab, else what the connection does. */
internal fun launcherStatus(status: SessionStatus, activity: SessionActivity?): CRStatus = when (status) {
    SessionStatus.ACTIVE -> (activity ?: SessionActivity.IDLE).toMenuCRStatus()
    SessionStatus.CONNECTING -> CRStatus.Idle
    SessionStatus.DISCONNECTED, SessionStatus.ERROR -> CRStatus.Disconnected
}

/** The Launcher's summary line; every tab is counted once, so the numbers add up to the tabs. */
internal data class ActivityCounts(val needYou: Int, val working: Int, val ready: Int, val idle: Int, val offline: Int) {
    val total: Int get() = needYou + working + ready + idle + offline
}

internal fun activityCounts(tabs: List<ClaudeSession>, activities: Map<String, SessionActivity>): ActivityCounts {
    val by = tabs.groupingBy { activities[it.id] ?: SessionActivity.IDLE }.eachCount()
    fun n(a: SessionActivity) = by[a] ?: 0
    return ActivityCounts(
        needYou = n(SessionActivity.APPROVAL_NEEDED), working = n(SessionActivity.WORKING), ready = n(SessionActivity.WAITING_FOR_INPUT),
        idle = n(SessionActivity.IDLE), offline = n(SessionActivity.DISCONNECTED),
    )
}

/** "Switch all to…": [ready] = connected tabs that take the command, [asking] = tabs with a dialog open. */
internal data class SwitchAllCounts(val ready: Int, val asking: Int)

internal fun switchAllCounts(tabs: List<ClaudeSession>, activities: Map<String, SessionActivity>): SwitchAllCounts {
    val asking = tabs.count { activities[it.id] == SessionActivity.APPROVAL_NEEDED }
    return SwitchAllCounts(tabs.count { it.status == SessionStatus.ACTIVE && activities[it.id] != SessionActivity.APPROVAL_NEEDED }, asking)
}

/**
 * Asked before a model or effort goes to every session. The command is typed there followed by Enter, and today also
 * into a tab with a dialog open ([SwitchAllCounts.asking]) — so the text says what that Enter does.
 */
@Composable
internal fun SwitchAllDialog(target: String, counts: SwitchAllCounts, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val c = CRTheme.colors
    val possible = counts.ready > 0
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (possible) "Switch ${counts.ready} session(s) to $target?" else "Switch all to $target", color = c.text) },
        text = {
            Text(
                listOfNotNull(
                    if (possible) "The command is typed into each one and sent with Enter, together with any text you have left unsent there."
                    else "No connected session can take it right now.",
                    if (possible && counts.asking > 0)
                        "${counts.asking} waiting for approval would get it too: Enter there answers the dialog, usually with Yes."
                    else null,
                ).joinToString("\n\n"),
                color = c.textDim,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = possible) { Text("Switch", color = if (possible) c.accent else c.textDim) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = c.textDim) } },
        containerColor = c.surface,
    )
}
