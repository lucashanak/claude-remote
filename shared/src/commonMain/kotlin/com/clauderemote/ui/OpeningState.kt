package com.clauderemote.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.clauderemote.model.RemoteSession
import com.clauderemote.model.TmuxNameParser

/** A session being opened over the network: says so while it runs, one at a time. */
@Stable
internal class OpeningState {
    /** "Otevírám X…" while an opening runs. */
    var notice by mutableStateOf<String?>(null)
        private set

    /**
     * Runs [block] (true = the session is ready to be shown). A call during another one's run is ignored: that is the
     * impatient second tap. [onReady] only when the user is still where they started: [place] gives the same number
     * ([ScreenNav.moves]; the active tab says nothing, a launch switches it itself). Cancellation is passed on.
     */
    suspend fun run(label: String, place: () -> Int, onReady: () -> Unit, onError: (String) -> Unit, block: suspend () -> Boolean) {
        if (notice != null) return
        notice = "Otevírám $label…"
        val from = place()
        try {
            if (block() && place() == from) onReady()
        } catch (e: Exception) {
            onError(errorText(e))
        } finally {
            notice = null
        }
    }
}

/** How a session without a tab is called in a notice: its alias, else its folder. */
internal fun remoteLabel(remote: RemoteSession): String =
    TmuxNameParser.parse(remote.tmuxSession.name, remote.server.name).let { p -> p.alias.ifBlank { p.folder } }
