package com.clauderemote.ui

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.clauderemote.session.RestartOutcome
import com.clauderemote.ui.components.FloatingDialog
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRThemeSnapshot
import com.clauderemote.ui.theme.CRType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

/** Something the user asked for did not happen: what, and why. */
internal data class AppError(val title: String, val text: String)

internal const val CONNECTION_ERROR_TITLE = "Connection Error"

/**
 * What to say about [e]: never empty (an exception without a message names its class). A cancellation is passed on; a
 * timeout inside the connection code only looks like one.
 */
internal fun errorText(e: Throwable): String {
    if (e is CancellationException && e !is TimeoutCancellationException) throw e
    return e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
}

/** What the user is told about a "Restart Claude Code" that is not confirmed; null = it ran. */
internal fun restartProblem(outcome: RestartOutcome): String? = when (outcome) {
    RestartOutcome.DONE -> null
    RestartOutcome.NO_CONVERSATION -> "Restart neproběhl: session ještě nemá známou konverzaci, na kterou by navázala."
    RestartOutcome.NOT_CONNECTED -> "Restart neproběhl: session není připojená."
    RestartOutcome.NO_ROOM -> "Restart neproběhl: server teď nemá volný kanál. Zkus to znovu."
    // the pane may have been respawned before the answer got lost: never "nothing changed"
    RestartOutcome.UNCONFIRMED -> "Restart se nepotvrdil. Zkontroluj session."
}

/** A [FloatingDialog], not an AlertDialog: on desktop that one draws under the Raw terminal. */
@Composable
internal fun AppErrorDialog(error: AppError?, onDismiss: () -> Unit) {
    val c = CRTheme.colors
    FloatingDialog(
        visible = error != null,
        onDismiss = onDismiss,
        theme = CRThemeSnapshot.current(),
        title = { Text(error?.title.orEmpty(), style = CRType.cardTitle, color = c.text) },
        text = { Text(error?.text.orEmpty(), style = CRType.bodyDim, color = c.textDim) },
        confirmButton = { TextButton(onClick = onDismiss) { Text("OK", color = c.accent) } },
    )
}
