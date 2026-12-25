package com.clauderemote.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.RemoteSession
import com.clauderemote.model.SessionStatus

internal data class ConnectAllTargets(val tabs: List<ClaudeSession>, val remotes: List<RemoteSession>) {
    val size: Int get() = tabs.size + remotes.size
}

/**
 * What "Connect all" touches: the shown tabs that are not connected, and the sessions of the servers that have no tab
 * here ([allTabs]: also one whose close waits out its undo window) and were not hidden from this device. A session is a
 * server AND a name: the same name on another server is another session.
 */
internal fun connectAllTargets(
    visibleTabs: List<ClaudeSession>,
    allTabs: List<ClaudeSession>,
    remotes: List<RemoteSession>,
    isHidden: (serverId: String, tmuxName: String) -> Boolean,
): ConnectAllTargets {
    val open = allTabs.mapTo(HashSet()) { it.server.id to it.tmuxSessionName }
    return ConnectAllTargets(
        tabs = visibleTabs.filter { it.status != SessionStatus.ACTIVE },
        remotes = remotes
            .distinctBy { it.server.id to it.tmuxSession.name }
            .filter { (it.server.id to it.tmuxSession.name) !in open && !isHidden(it.server.id, it.tmuxSession.name) },
    )
}

/** One run of "Connect all": session after session, with its progress and a stop. */
@Stable
internal class ConnectAllRun {
    /** "Připojuji 7/42" while it runs. */
    var notice by mutableStateOf<String?>(null)
        private set
    private var stopping = false
    val running: Boolean get() = notice != null

    /**
     * Ends the run after the session it is just connecting. That one is not cut: a cancelled reconnect counts as a
     * failed one and goes on retrying by itself.
     */
    fun stop() {
        if (!running || stopping) return
        stopping = true
        notice = "Zastavuji…"
    }

    /** Returns what to say at the end. [reconnect] and [attach] answer whether the session is connected. */
    suspend fun run(
        targets: ConnectAllTargets,
        reconnect: suspend (ClaudeSession) -> Boolean,
        attach: suspend (RemoteSession) -> Boolean,
    ): String {
        if (targets.size == 0) return "Není co připojit"
        stopping = false
        var done = 0
        var failed = 0
        suspend fun one(connect: suspend () -> Boolean) {
            if (stopping) return
            notice = "Připojuji ${done + failed + 1}/${targets.size}"
            val ok = try {
                connect()
            } catch (e: Exception) {
                com.clauderemote.util.FileLogger.log("App", "connect all: ${errorText(e)}") // passes a cancellation on
                false
            }
            if (ok) done++ else failed++
        }
        try {
            targets.tabs.forEach { t -> one { reconnect(t) } }
            targets.remotes.forEach { r -> one { attach(r) } }
        } finally {
            notice = null
        }
        val left = targets.size - done - failed
        return listOfNotNull(
            "Připojeno $done",
            if (failed > 0) "nepovedlo se $failed" else null,
            if (left > 0) "zastaveno, zbývá $left" else null,
        ).joinToString(", ")
    }
}
