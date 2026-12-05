package com.clauderemote.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An in-place restart (account switch, restart all) runs claude in the folder claude already runs in when the tab
 * holds a relative folder that does not exist under the home: a tab attached from the server list had `lucas` (the
 * tmux name's last path segment) for a session in /home/lucas, `cd 'lucas'` failed and the switch left a bare prompt
 * (HA revize, 2026-12-05).
 */
class RestartFolderTest {
    @Test fun aMissingRelativeFolderIsReplacedByClaudesCwd() {
        assertEquals("/home/lucas", ClaudeConfig.folderFromPane("claude|/home/lucas|missing\n", "lucas"))
        assertEquals("/home/lucas/kontexta", ClaudeConfig.folderFromPane("claude|/home/lucas/kontexta/|missing", "kontexta"))
    }

    @Test fun aFolderThatExistsIsKept() {
        // a symlinked project resolves to another cwd; the tab's own folder still works, so it stays
        assertNull(ClaudeConfig.folderFromPane("claude|/data/proj|ok", "proj"))
    }

    @Test fun anythingButAWholeClaudeLineCountsAsNoAnswer() {
        assertNull(ClaudeConfig.folderFromPane("", "lucas"))
        assertNull(ClaudeConfig.folderFromPane(null, "lucas"))
        assertNull(ClaudeConfig.folderFromPane("claude|/home/lucas", "lucas"))
        assertNull(ClaudeConfig.folderFromPane("claude||missing", "lucas"))
        assertNull(ClaudeConfig.folderFromPane("claude|relative/path|missing", "lucas"))
        assertNull(ClaudeConfig.folderFromPane("claude|/a|missing|x", "lucas"))
        assertNull(ClaudeConfig.folderFromPane("bash|/home/lucas|missing", "lucas"))
    }

    @Test fun homeRelativeAndAbsoluteFoldersAreLeftAlone() {
        assertNull(ClaudeConfig.folderFromPane("claude|/home/lucas|missing", "~"))
        assertNull(ClaudeConfig.folderFromPane("claude|/home/lucas/x|missing", "~/x"))
        assertNull(ClaudeConfig.folderFromPane("claude|/home/lucas/y|missing", "/home/lucas/x"))
        assertNull(ClaudeConfig.folderFromPane("claude|/home/lucas|missing", ""))
    }

    @Test fun theProbeTargetsTheExactPaneAndQuotesNameAndFolder() {
        val probe = ClaudeConfig.paneFolderProbe("claude-server-it's--x", "it's dir")
        assertTrue("-t '=claude-server-it'\\''s--x:'" in probe, probe)
        assertTrue("\"\$HOME\"/'it'\\''s dir'" in probe, probe)
        assertTrue("'#{pane_pid}'" in probe, probe)
        assertTrue(probe.length < 1024, "exec argument stays small: ${probe.length}")
    }
}
