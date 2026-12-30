package com.clauderemote.model

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The names the app makes up against `golden/tmux-new-names.tsv`, which Jarvis's `test_jarvisops.py` reads too. */
class TmuxNewNamesTest {
    private val rows: List<List<String>> = run {
        val rel = "src/desktopTest/resources/golden/tmux-new-names.tsv"
        (listOf(File(rel), File("shared/$rel")).first { it.isFile }).readLines().filter { !it.startsWith("//") }.map { it.split('\t') }
    }

    @Test fun everyNewNameIsTheTables() {
        assertTrue(rows.size > 100, "${rows.size} rows")
        for (r in rows) {
            val got = if (r[0] == "name") TmuxNameParser.newName(r[1]) else TmuxNameParser.build("server", r[1], r[2] == "yolo", r[3])
            assertEquals(r.last(), got, "$r")
            assertEquals(got, TmuxNameParser.newName(got), "again: $r")
        }
    }
}
