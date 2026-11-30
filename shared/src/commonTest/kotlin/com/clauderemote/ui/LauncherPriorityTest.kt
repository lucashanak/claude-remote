package com.clauderemote.ui

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.RemoteSession
import com.clauderemote.model.SshServer
import com.clauderemote.model.TmuxSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The Launcher's global "Prioritní" section ([LauncherPriority], davka-fav B1). */
class LauncherPriorityTest {
    private val one = SshServer(id = "s1", name = "one", host = "h", username = "u")
    private val two = SshServer(id = "s2", name = "two", host = "h", username = "u")

    private fun tab(id: String, server: SshServer, name: String, folder: String = "/p/$id") = ClaudeSession(
        id = id, server = server, folder = folder, mode = ClaudeMode.YOLO, model = ClaudeModel.DEFAULT,
        tmuxSessionName = name, connectionType = ConnectionType.SSH,
    )

    private fun remote(server: SshServer, name: String) = RemoteSession(server, TmuxSession(name, 1, false, "0"))

    @Test fun launcherPrioritySectionExcludesRowsFromMerged() {
        val tabs = listOf(
            tab("a", one, "n-a"), tab("b", one, "n-b"), tab("c", two, "n-a"), tab("w", one, "n-w"),
        )
        val remotes = listOf(remote(one, "n-r"), remote(two, "n-r"), remote(one, "n-x"))
        // the same name on another server is a different session: only (server, name) pairs are marked
        val priorities = mapOf("s1" to setOf("n-a", "n-w", "n-r"), "s2" to setOf("n-zzz"))
        val sec = LauncherPriority.select(tabs, remotes, attentionIds = setOf("w"), priorities = priorities)
        assertEquals(listOf("a"), sec.tabs.map { it.id }, "a waiting session stays in attention, another server's n-a is not marked")
        assertEquals(listOf("s1:n-r"), sec.remotes.map { "${it.server.id}:${it.tmuxSession.name}" })
        assertEquals(2, sec.size)
        // what the Launcher's main list keeps: everything else, once
        val mainTabs = tabs.filter { it.id != "w" && it !in sec.tabs }.map { it.id }
        val mainRemotes = remotes.filter { it !in sec.remotes }.map { "${it.server.id}:${it.tmuxSession.name}" }
        assertEquals(listOf("b", "c"), mainTabs)
        assertEquals(listOf("s2:n-r", "s1:n-x"), mainRemotes)
        assertTrue(LauncherPriority.select(tabs, remotes, emptySet(), emptyMap()).isEmpty(), "nothing marked, no section")
    }

    @Test fun theSectionIsOrderedByServerFolderAlias() {
        val tabs = listOf(
            tab("z", two, "t-z", folder = "/a/alpha"), tab("y", one, "t-y", folder = "/a/zeta"), tab("x", one, "t-x", folder = "/a/alpha"),
        )
        val sec = LauncherPriority.select(tabs, emptyList(), emptySet(), mapOf("s1" to setOf("t-y", "t-x"), "s2" to setOf("t-z")))
        assertEquals(listOf("x", "y", "z"), sec.tabs.map { it.id })
    }
}
