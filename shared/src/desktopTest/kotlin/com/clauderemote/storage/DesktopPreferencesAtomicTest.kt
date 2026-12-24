package com.clauderemote.storage

import com.clauderemote.testsupport.safeDeleteTree
import java.io.File
import java.util.Properties
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopPreferencesAtomicTest {

    /** A reader (and a second start of the app) never sees a torn file, however many threads write. */
    @Test
    fun theFileIsAlwaysWhole() {
        val home = java.nio.file.Files.createTempDirectory("prefs").toFile()
        val before = System.getProperty("user.home")
        try {
            System.setProperty("user.home", home.absolutePath)
            val prefs = PlatformPreferences()
            System.setProperty("user.home", before)
            val file = File(home, ".claude-remote/settings.properties")
            prefs.putString("pin", "x".repeat(20_000))
            var torn = 0
            val writers = List(4) { w -> thread { repeat(150) { prefs.putString("w$w", "v$it") } } }
            while (writers.any { it.isAlive }) {
                val read = Properties().apply { file.inputStream().use { load(it) } }
                if (read.getProperty("pin")?.length != 20_000) torn++
            }
            writers.forEach { it.join() }
            assertEquals(0, torn)
            assertEquals(listOf("settings.properties"), file.parentFile.list()!!.toList(), "no temp file is left")
        } finally {
            System.setProperty("user.home", before)
            safeDeleteTree(home)
        }
    }
}
