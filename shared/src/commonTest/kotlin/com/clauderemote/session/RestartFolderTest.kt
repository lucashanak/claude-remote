package com.clauderemote.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An in-place restart (account switch, restart all) runs claude in the folder claude already runs in when the tab
 * holds a relative folder that does not exist under the home: a tab attached from the server list had `user` (the
 * tmux name's last path segment) for a session in /home/user, `cd 'user'` failed and the switch left a bare prompt
 * (HA revize, 2026-12-05).
 */
class RestartFolderTest {
    @Test fun aMissingRelativeFolderIsReplacedByClaudesCwd() {
        assertEquals("/home/user", ClaudeConfig.folderFromPane("claude|/home/user|missing\n", "user"))
        assertEquals("/home/user/korvetta", ClaudeConfig.folderFromPane("claude|/home/user/korvetta/|missing", "korvetta"))
    }

    @Test fun aFolderThatExistsIsKept() {
        // a symlinked project resolves to another cwd; the tab's own folder still works, so it stays
        assertNull(ClaudeConfig.folderFromPane("claude|/data/proj|ok", "proj"))
    }

    @Test fun anythingButAWholeClaudeLineCountsAsNoAnswer() {
        assertNull(ClaudeConfig.folderFromPane("", "user"))
        assertNull(ClaudeConfig.folderFromPane(null, "user"))
        assertNull(ClaudeConfig.folderFromPane("claude|/home/user", "user"))
        assertNull(ClaudeConfig.folderFromPane("claude||missing", "user"))
        assertNull(ClaudeConfig.folderFromPane("claude|relative/path|missing", "user"))
        assertNull(ClaudeConfig.folderFromPane("claude|/a|missing|x", "user"))
        assertNull(ClaudeConfig.folderFromPane("bash|/home/user|missing", "user"))
    }

    @Test fun homeRelativeAndAbsoluteFoldersAreLeftAlone() {
        assertNull(ClaudeConfig.folderFromPane("claude|/home/user|missing", "~"))
        assertNull(ClaudeConfig.folderFromPane("claude|/home/user/x|missing", "~/x"))
        assertNull(ClaudeConfig.folderFromPane("claude|/home/user/y|missing", "/home/user/x"))
        assertNull(ClaudeConfig.folderFromPane("claude|/home/user|missing", ""))
    }

    @Test fun theProbeTargetsTheExactPaneAndQuotesNameAndFolder() {
        val probe = ClaudeConfig.paneFolderProbe("claude-server-it's--x", "it's dir")
        assertTrue("-t '=claude-server-it'\\''s--x:'" in probe, probe)
        assertTrue("\"\$HOME\"/'it'\\''s dir'" in probe, probe)
        assertTrue("'#{pane_pid}'" in probe, probe)
        assertTrue(probe.length < 1024, "exec argument stays small: ${probe.length}")
    }
}
