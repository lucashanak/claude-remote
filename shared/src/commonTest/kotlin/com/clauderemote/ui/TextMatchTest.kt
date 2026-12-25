package com.clauderemote.ui

import com.clauderemote.model.ClaudeEffort
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.RemoteSession
import com.clauderemote.model.SshServer
import com.clauderemote.model.TmuxNameParser
import com.clauderemote.model.TmuxSession
import com.clauderemote.session.SlashCommand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** SEZN-26: what the filters of the palette and of the session list find. */
class TextMatchTest {
    private val atlas = SshServer(id = "a", name = "atlas", host = "h", username = "u")
    private val borealis = SshServer(id = "b", name = "borealis", host = "h2", username = "u")

    @Test fun diacriticsAndWordOrderDoNotMatter() {
        assertTrue(TextMatch.matches("kosik", "košík"))
        assertTrue(TextMatch.matches("KOŠÍK", "kosik"))
        assertTrue(TextMatch.matches("eshop kosik", "košík", "~/projekty/eshop", "atlas"))
        assertTrue(TextMatch.matches(" atlas  eshop ", "~/projekty/eshop", "atlas"))
        assertFalse(TextMatch.matches("eshop platby", "košík", "~/projekty/eshop"), "every word has to be there")
        assertTrue(TextMatch.matches("  ", "x"))
    }

    @Test fun aSlashIsPartOfTheWord() {
        assertTrue(TextMatch.matches("/cl", "/clear"))
        assertFalse(TextMatch.matches("/cl", "close"))
    }

    private fun tab(id: String, server: SshServer, folder: String, alias: String) = ClaudeSession(
        id = id, server = server, folder = folder, mode = ClaudeMode.YOLO, model = ClaudeModel.OPUS,
        tmuxSessionName = TmuxNameParser.build(server.name, folder, true, alias), connectionType = ConnectionType.SSH, alias = alias,
    )
    private fun remote(server: SshServer, folder: String, alias: String) =
        RemoteSession(server, TmuxSession(TmuxNameParser.build(server.name, folder, true, alias), 1, false, "0"))

    private val cart = tab("1", atlas, "~/eshop", "košík")
    private val attached = mutableListOf<String>()
    private fun palette(remotes: List<RemoteSession> = emptyList()) = buildPaletteActions(
        listOf(cart, tab("2", atlas, "~/web", "blog")), "2", listOf(SlashCommand("/clear", "Clear", "Claude")), {}, {}, {}, {}, null, {}, {}, {},
        onSwitchEffort = {}, remoteSessions = remotes, onAttachRemote = { attached += it.tmuxSession.name },
    )

    @Test fun aTabIsFoundByItsFolderAndServerToo() {
        for (q in listOf("kosik", "eshop kosik", "atlas eshop")) assertEquals("switch_1", filterPalette(palette(), q).first().id, q)
    }

    /** Ctrl+Shift+M and Ctrl+Shift+E open the palette with these words typed; Enter takes the first row. */
    @Test fun theShortcutsNarrowThePaletteAsBefore() {
        val all = palette(listOf(remote(borealis, "~/model", "effort")))
        for (word in listOf("model", "effort", "/cl")) {
            val before = all.filter { !it.id.startsWith("attach_") && (word in it.label.lowercase() || word in it.category.lowercase()) }
            assertEquals(before, filterPalette(all, word).filter { !it.id.startsWith("attach_") }, word)
            assertEquals(before.first(), filterPalette(all, word).first(), word)
        }
        assertEquals(ClaudeEffort.entries.size, filterPalette(palette(), "effort").size)
    }

    @Test fun sessionsWithoutATabAreOfferedOnce() {
        val mine = remote(atlas, "~/eshop", "košík")
        val other = remote(borealis, "~/eshop", "platby")
        val rows = palette(listOf(mine, other)).filter { it.id.startsWith("attach_") }
        assertEquals(1, rows.size, "the one with a tab here is not offered again")
        assertEquals("attach_b_${other.tmuxSession.name}", palette(listOf(mine, other)).last().id, "after everything else")
        rows.single().onExecute()
        assertEquals(listOf(other.tmuxSession.name), attached)
    }
}
