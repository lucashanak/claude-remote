package com.clauderemote.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.RemoteSession
import com.clauderemote.model.TmuxNameParser

/** A session being opened over the network: says so while it runs, one at a time. */
@Stable
internal class OpeningState {
    /** "Otevírám X…" while an opening runs. */
    var notice by mutableStateOf<String?>(null)
        private set

    /** What is being opened ([open]'s `what`): a label is no identity, two servers can have a session of one name. */
    private var opening: String? = null

    /** Another session than [what] is being opened: this one is not going to be, and its user has to be told. */
    fun isBusyWithAnother(what: String): Boolean = notice != null && opening != what

    /**
     * Runs [block] (true = the session is ready to be shown). A call during another one's run is ignored: that is the
     * impatient second tap. [onReady] only when the user is still where they started: [place] gives the same number
     * ([ScreenNav.moves]; the active tab says nothing, a launch switches it itself). Cancellation is passed on.
     */
    suspend fun run(label: String, place: () -> Int, onReady: () -> Unit, onError: (String) -> Unit, block: suspend () -> Boolean) {
        if (notice != null) return
        notice = openingNotice(label)
        val from = place()
        try {
            if (block() && place() == from) onReady()
        } catch (e: Exception) {
            onError(errorText(e))
        } finally {
            notice = null
        }
    }

    /**
     * Opens a session: [block] makes its tab (null = it said itself why not) and asks whether the tab may become the
     * active one. In the terminal it may, at once, unless the user changed the tab ([activeTab]) meanwhile: they
     * type there. Elsewhere only at the end, by [show]: Back leads to the terminal of the session used before, and what is typed there must not end in the new one. A user who went away meanwhile
     * keeps their session and is only told, by [left]. [what] tells sessions of one [label] apart ([isBusyWithAnother]).
     */
    suspend fun open(
        label: String, what: String, nav: ScreenNav, activeTab: () -> String?, show: (ClaudeSession) -> Unit, left: (String) -> Unit, onError: (String) -> Unit,
        block: suspend (activate: () -> Boolean) -> ClaudeSession?,
    ) {
        if (notice != null) return
        opening = what
        val from = nav.moves
        val tab = activeTab()
        val inTerminal = nav.current == Screen.TERMINAL
        var opened: ClaudeSession? = null
        var shown = false
        var switchedAway = false
        run(
            label, place = { nav.moves },
            onReady = {
                shown = !switchedAway
                if (!inTerminal) opened?.let(show)
                nav.open(Screen.TERMINAL)
            },
            onError = onError,
        ) {
            opened = block {
                // no tab at all (the only one is gone) is no other tab: the new one is shown then
                switchedAway = inTerminal && activeTab().let { it != null && it != tab }
                inTerminal && nav.moves == from && !switchedAway
            }
            opened != null
        }
        if (opened != null && !shown) left("$label běží, najdeš ji v seznamu sessions")
    }
}

internal fun openingNotice(label: String): String = "Otevírám $label…"

/** [OpeningState.open]'s `what` of a tmux session. */
internal fun openingKey(serverId: String, tmuxName: String): String = "$serverId/$tmuxName"

/** How a session without a tab is called in a notice: its alias, else its folder. */
internal fun remoteLabel(remote: RemoteSession): String =
    TmuxNameParser.parse(remote.tmuxSession.name, remote.server.name).let { p -> p.alias.ifBlank { p.folder } }
