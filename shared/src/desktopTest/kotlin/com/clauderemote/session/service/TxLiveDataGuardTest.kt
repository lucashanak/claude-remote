package com.clauderemote.session.service

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * B2c KCT-20: no tx / streamd test reads the live transcripts of the machine it runs on. The sources of these tests (and of the
 * K1 integration test, which writes only under the fixture's sandbox HOME) name neither the live-harness root nor the real home.
 * The files are found by name in both test source sets (RTCS-11: a new `Tx*Test.kt`, `Streamd*.kt` or the fakes are covered
 * without being listed), and their number never falls below what exists today (a rename that hides a file is seen).
 */
class TxLiveDataGuardTest {
    private val roots = listOf("src/desktopTest/kotlin", "src/desktopIntegrationTest/kotlin")
    private val self = "TxLiveDataGuardTest.kt"
    private val live = Regex("""TRANSCRIPT_HARNESS_ROOT|clauderemote\.live\.home|user\.home|getenv\("HOME"\)|"/home/|\.claude-remote/accounts|\.credentials""")

    /** The guarded files: `Tx*Test.kt`, `Streamd*.kt`, `TxFakes.kt` under both roots, except this file (it names the patterns). */
    private fun guarded(): List<File> = roots.flatMap { r ->
        File(r).walkTopDown().filter { f ->
            f.isFile && f.name != self && (Regex("""Tx\w*Test\.kt""").matches(f.name) || Regex("""Streamd\w*\.kt""").matches(f.name) || f.name == "TxFakes.kt")
        }.toList()
    }.sortedBy { it.path }

    @Test fun noTxTestTouchesLiveTranscriptsOrTheRealHome() {
        assertTrue(File("src/desktopTest/kotlin/com/clauderemote/session/service/$self").isFile, "run from the module dir")
        assertTrue(live.containsMatchIn("x TRANSCRIPT_HARNESS_ROOT") && live.containsMatchIn("System.getProperty(\"user.home\")"), "the rule bites")
        val files = guarded()
        assertTrue(files.size >= MIN_FILES, "the glob sees ${files.size} files, at least $MIN_FILES exist: ${files.map { it.name }}")
        val hits = files.flatMap { t -> t.readLines().mapIndexedNotNull { i, l -> if (live.containsMatchIn(l)) "${t.path}:${i + 1}: $l" else null } }
        assertEquals(emptyList(), hits)
    }

    private companion object {
        /** StreamdK1Harness, StreamdReaderCharacterizationTest, StreamdChannelOpenSitesTest, StreamdScriptSyntaxTest, TxFakes, TxOwnerTest,
         *  TxSinkTest, TxHandoverTest, TxLogTest, jsch/StreamdScriptedExecChannel, integration/StreamdCharacterizationIntegrationTest. */
        const val MIN_FILES = 11
    }
}
