package com.clauderemote.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Tests for [TmuxNameParser] — the tmux session naming convention.
 *
 * The name is the join key between a tab, the live tmux session, the restore
 * manifest and every `-t '=name'` probe, so a name the client believes in but
 * tmux never created is not a cosmetic problem: it splits one session into two
 * tabs and makes every command for it miss.
 */
class TmuxNameParserTest {

    @Test
    fun build_substitutesCharactersTmuxWouldRename() {
        // tmux turns `new-session -s claude-server-nekrachni.plus-yolo` into
        // claude-server-nekrachni_plus-yolo, so the client must ask for the name
        // it is going to get.
        assertEquals(
            "claude-server-nekrachni_plus-yolo",
            TmuxNameParser.build("server", "/home/lucas/nekrachni.plus", isYolo = true)
        )
    }

    @Test
    fun build_substitutesInEverySegment() {
        assertEquals(
            "claude-dev_box-app_v2-yolo--rel_1_2",
            TmuxNameParser.build("dev.box", "/srv/app.v2", isYolo = true, alias = "rel:1.2")
        )
    }

    @Test
    fun build_leavesOrdinaryNamesUntouched() {
        assertEquals(
            "claude-server-claude-remote-yolo--wear",
            TmuxNameParser.build("server", "/home/lucas/claude-remote", isYolo = true, alias = "wear")
        )
    }

    @Test
    fun build_isIdempotent() {
        val once = TmuxNameParser.build("server", "/home/lucas/nekrachni.plus", isYolo = true)
        assertEquals(once, TmuxNameParser.sanitize(once))
    }

    @Test
    fun parse_roundTripsASanitizedName() {
        val name = TmuxNameParser.build("server", "/home/lucas/nekrachni.plus", isYolo = true, alias = "plus")
        val parsed = TmuxNameParser.parse(name, "server")
        // The dot is gone for good — the folder survives on the tab, not in the
        // name — but yolo/alias must still round-trip.
        assertEquals("nekrachni_plus", parsed.folder)
        assertEquals(true, parsed.isYolo)
        assertEquals("plus", parsed.alias)
    }

    /**
     * kolo 5 W5: an alias is cut to ALIAS_MAX, and a name built from a cut alias builds again to itself (parse → build);
     * a suffix that leaves the folder no room cuts the folder to FOLDER_MIN instead of leaving it whole. Shorter
     * aliases build the names they always did.
     */
    @Test fun aLongAliasIsCutAndTheNameStaysStable() {
        val name = TmuxNameParser.build("server", "/home/u/" + "f".repeat(255), isYolo = true, alias = "x".repeat(300))
        assertEquals("claude-server-" + "f".repeat(TmuxNameParser.FOLDER_MIN) + "-yolo--" + "x".repeat(TmuxNameParser.ALIAS_MAX), name)
        val p = TmuxNameParser.parse(name, "server")
        assertEquals("x".repeat(TmuxNameParser.ALIAS_MAX), p.alias)
        assertEquals(name, TmuxNameParser.build("server", "/home/u/" + "f".repeat(255), isYolo = p.isYolo, alias = p.alias))
        assertEquals("claude-server-claude-remote-yolo--wear", TmuxNameParser.build("server", "/home/lucas/claude-remote", isYolo = true, alias = "wear"))
    }

    /** What tmux 3.5a expands back to the name (TmuxNameFormatIntegrationTest runs it); a name without `#` never changes. */
    @Test fun formatLiteralDoublesAHashExceptRightBeforeABracket() {
        for ((name, want) in listOf(
            "claude-server-my proj's-yolo--a" to "claude-server-my proj's-yolo--a",
            "a#(id)" to "a##(id)", "a#{pid}" to "a##{pid}", "C#" to "C##", "a##b" to "a####b",
            "a#[b" to "a#[b", "a##[b" to "a##[b", "#[#(x)##[#" to "#[##(x)##[##",
        )) assertEquals(want, TmuxNameParser.formatLiteral(name))
    }

    /** A name the app makes up holds no `#` that tmux would expand or swallow, wherever it comes from; every other `#` stays, and so do stored names. */
    @Test fun aBuiltNameHoldsNoFormat() {
        fun build(folder: String, alias: String = "", yolo: Boolean = true, server: String = "server") =
            TmuxNameParser.build(server, folder, yolo, alias)
        assertEquals("claude-server-p_(id)-yolo--a_(id)", build("/w/p#(id)", "a#(id)"))
        assertEquals("claude-server-p__(id)-yolo", build("/w/p##(id)"))
        assertEquals("claude-server-p___(id)-yolo", build("/w/p###(id)"))
        for (kept in listOf("C#", "a#b", "a#[b", "a(b)", "a{b}")) {
            assertEquals("claude-server-$kept-yolo--$kept", build("/w/$kept", kept))
        }
        assertEquals("claude-server-p_{pid}-yolo--a__{pid}", build("/w/p#{pid}", "a##{pid}"))
        // the folder is cut at every place around the `#(`, with every tail; the seams, and the server's own name
        val ends = listOf("#(id)", "##(id)", "###(id)", "#(#(id)", "#", "(id)", "#(", "##{pid}", "#{#(id)}", "{pid}")
        for (e in ends) for (yolo in listOf(true, false)) for (alias in listOf("", "(id)", "{pid}", "#", "#(id)", "#{pid}", "#".repeat(63) + "#(id)")) {
            for (pad in 0..64) for (server in listOf("server", "s#(id)", "s#")) {
                val name = build("/w/" + "f".repeat(pad) + e, alias, yolo, server)
                assertFalse(Regex("#[(#,\\{\\}DFHIPSTWh]").containsMatchIn(name), name)
                assertEquals(0, name.indexOf(TmuxNameParser.prefixFor(server)), "$name starts with its box's prefix")
            }
        }
        assertEquals("claude-server-p#(id)", TmuxNameParser.sanitize("claude-server-p#(id)"), "a stored name stays as it is")
    }
}
