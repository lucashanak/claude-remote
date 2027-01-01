package com.clauderemote.ui

import com.clauderemote.model.ClaudeHistorySession
import com.clauderemote.model.RemoteSession
import com.clauderemote.model.SshServer
import com.clauderemote.session.ClaudeHistoryScanner

/**
 * The sessions to show after a scan: what each server answered, and for one that did not answer (null) what it had in
 * [last]. A server the scan did not ask any more (deleted) goes with its rows.
 */
internal fun mergeRemoteScan(perServer: Map<String, List<RemoteSession>?>, last: List<RemoteSession>): List<RemoteSession> =
    perServer.flatMap { (id, scanned) -> scanned ?: last.filter { it.server.id == id } }

/** The past conversations of all servers; [failed] = names of the servers whose last scan did not come back,
 * [incomplete] = of those whose answer was cut short. */
internal data class HistoryList(
    val sessions: List<ClaudeHistorySession> = emptyList(),
    val totals: Map<String, Int> = emptyMap(),
    val failed: List<String> = emptyList(),
    val incomplete: List<String> = emptyList(),
) {
    val totalCount: Int get() = totals.values.sum()
}

/** [results] of a scan over [last]: a server that failed keeps its rows and count, a server not asked is gone. */
internal fun mergeHistory(last: HistoryList, results: List<Pair<SshServer, ClaudeHistoryScanner.ScanResult>>): HistoryList = HistoryList(
    sessions = results
        .flatMap { (server, r) -> if (r.failed) last.sessions.filter { it.server.id == server.id } else r.sessions }
        .sortedByDescending { it.lastModifiedEpoch },
    totals = results.associate { (server, r) -> server.id to if (r.failed) last.totals[server.id] ?: 0 else r.totalCount },
    failed = results.filter { it.second.failed }.map { it.first.name },
    incomplete = results.filter { !it.second.failed && !it.second.complete }.map { it.first.name },
)

/**
 * Whether the lists are read again now that the app is back in front: the Launcher has no loop of its own (the terminal
 * and the Velín scan every 30 s, their effect does this for them), so without it a list from the morning stays.
 */
internal fun launcherRefreshDue(wasInBackground: Boolean, screen: Screen): Boolean = wasInBackground && screen == Screen.LAUNCHER
