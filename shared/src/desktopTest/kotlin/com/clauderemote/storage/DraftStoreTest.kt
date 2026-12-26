package com.clauderemote.storage

import com.clauderemote.testsupport.safeDeleteTree
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DraftStoreTest {
    private val dir = Files.createTempDirectory("drafts").toFile()
    private val file = File(dir, "drafts.json")
    private fun draft(tab: String, text: String = tab) = SavedDraft(tab, "s", "c-$tab", text, listOf("/u/$tab.png"), at = 5)

    @AfterTest fun clean() = safeDeleteTree(dir)

    @Test fun twoStoresOverOneFileKeepEachOthersDrafts() {
        val one = DraftStore(file); val two = DraftStore(file)
        one.apply(mapOf("a" to draft("a")))
        two.apply(mapOf("b" to draft("b")))
        one.apply(mapOf("a" to draft("a", "jinak")))
        assertEquals(setOf(draft("a", "jinak"), draft("b")), DraftStore(file).load().toSet())
        two.apply(mapOf("a" to null, "x" to null))
        assertEquals(listOf(draft("b")), DraftStore(file).load())
    }

    @Test fun onlyTheOwnerMayReadIt() {
        DraftStore(file).apply(mapOf("a" to draft("a")))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())))
        assertEquals(listOf("drafts.json"), dir.list()!!.toList(), "no temp file is left")
    }

    @Test fun aDamagedFileReadsAsNoDraftsAndIsReplaced() {
        file.writeText("{\"drafts\":[{\"tab\":\"a\",\"te")
        assertEquals(emptyList(), DraftStore(file).load())
        DraftStore(file).apply(mapOf("b" to draft("b")))
        assertEquals(listOf(draft("b")), DraftStore(file).load())
        file.writeText("""{"later":1,"drafts":[{"tab":"n","text":"x","colour":"red"}]}""")
        assertEquals(listOf(SavedDraft("n", text = "x")), DraftStore(file).load(), "from a newer version")
    }

    /** The rename is refused (a directory stands there): what was there stays, no temp file either. */
    @Test fun aFailedWriteLeavesNothingBehind() {
        File(file, "x").apply { parentFile.mkdirs(); writeText("old") }
        assertTrue(runCatching { DraftStore(file).apply(mapOf("a" to draft("a"))) }.isFailure)
        assertEquals(listOf("drafts.json"), dir.list()!!.toList()); assertEquals("old", File(file, "x").readText())
    }

    /** A reader never sees half a file, whichever moment the app ends in. */
    @Test fun theFileIsReplacedAsAWhole() {
        fun key() = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).fileKey()
        val store = DraftStore(file); store.apply(mapOf("a" to draft("a")))
        val before = key()
        store.apply(mapOf("a" to draft("a", "x".repeat(100_000))))
        assertTrue(before != key(), "written in place")
    }

    @Test fun tempFilesOfAKilledRunAreSweptAndAFreshOneIsLeft() {
        val old = File(dir, "drafts.json.1.tmp").apply { writeText("tajne"); setLastModified(System.currentTimeMillis() - 120_000) }
        val fresh = File(dir, "drafts.json.2.tmp").apply { writeText("x") }
        val other = File(dir, "settings.tmp").apply { writeText("x"); setLastModified(1) }
        DraftStore(file).load()
        assertEquals(listOf(false, true, true), listOf(old, fresh, other).map { it.exists() })
    }

    @Test fun nothingOfTheContentIsLogged() {
        val lines = mutableListOf<String>()
        val before = com.clauderemote.util.FileLogger.platformLog
        com.clauderemote.util.FileLogger.platformLog = { _, _, message, e -> synchronized(lines) { lines += "$message $e" } }
        try {
            file.writeText("{\"drafts\":[{\"tab\":\"a\",\"text\":\"tajemstvi\" oops}]}")
            DraftStore(file).load()
        } finally { com.clauderemote.util.FileLogger.platformLog = before }
        assertTrue(lines.any { "drafts not readable" in it }, "$lines"); assertTrue(lines.none { "tajemstvi" in it }, "$lines")
    }
}
