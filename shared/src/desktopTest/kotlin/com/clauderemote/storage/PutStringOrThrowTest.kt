package com.clauderemote.storage

import com.clauderemote.testsupport.safeDeleteTree
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** [KeyValueStore.putStringOrThrow]: what did not reach the disk is told, and is not in memory either. */
class PutStringOrThrowTest {
    @Test
    fun aWriteThatSaysNoOrThrowsIsPutBack() {
        var undone = 0
        writeOrPutBack({ true }, { undone++ })
        assertEquals(0, undone)
        assertFailsWith<IOException> { writeOrPutBack({ false }, { undone++ }) }
        assertFailsWith<java.io.FileNotFoundException> { writeOrPutBack({ throw java.io.FileNotFoundException() }, { undone++ }) }
        assertEquals(2, undone)
    }

    @Test
    fun theDesktopKeepsTheOldValueWhenItsFileCannotBeWritten() {
        val root = Files.createTempDirectory("cr-prefs-").toFile()
        val home = System.getProperty("user.home")
        try {
            System.setProperty("user.home", root.path)
            val prefs = PlatformPreferences()
            prefs.putStringOrThrow("a", "1")
            assertEquals("1", PlatformPreferences().getString("a", ""))
            val file = File(root, ".claude-remote/settings.properties")
            assertTrue(file.delete() && File(file, "in-the-way").mkdirs())
            assertFailsWith<IOException> { prefs.putStringOrThrow("a", "2") }
            assertFailsWith<IOException> { prefs.putStringOrThrow("b", "2") }
            assertEquals(listOf("1", "none"), listOf("a", "b").map { prefs.getString(it, "none") })
        } finally {
            System.setProperty("user.home", home)
            safeDeleteTree(root)
        }
    }

    /** The lock is held here until the other thread stands at it, so what it did before it asked for the lock shows. */
    @Test
    fun aRefusedValueNeverReachesTheDiskThroughAnotherWrite() {
        val root = Files.createTempDirectory("cr-prefs-").toFile()
        val home = System.getProperty("user.home")
        try {
            System.setProperty("user.home", root.path)
            val prefs = PlatformPreferences()
            prefs.putString("a", "old")
            val other = Thread { prefs.putString("a", "other") }
            synchronized(prefs) {
                other.start()
                val end = System.nanoTime() + 10_000_000_000
                while (other.state != Thread.State.BLOCKED && System.nanoTime() < end) Thread.sleep(1)
                assertEquals("old", prefs.getString("a", ""), "another write waits before it touches the memory")
            }
            other.join(10_000)
            assertEquals(listOf("other", "other"), listOf(prefs, PlatformPreferences()).map { it.getString("a", "") })
            val refused = Thread { runCatching { prefs.putStringOrThrow("a", "refused") } }
            synchronized(prefs) {
                refused.start()
                val end = System.nanoTime() + 10_000_000_000
                while (refused.state != Thread.State.BLOCKED && System.nanoTime() < end) Thread.sleep(1)
                assertTrue(refused.state == Thread.State.BLOCKED)
                // by now it must not have read the old value either: this one is the newest
                prefs.putString("a", "newest")
                val file = File(root, ".claude-remote/settings.properties")
                assertTrue(file.delete() && File(file, "in-the-way").mkdirs())
            }
            refused.join(10_000)
            assertEquals("newest", prefs.getString("a", ""))
        } finally {
            System.setProperty("user.home", home)
            safeDeleteTree(root)
        }
    }

    @Test
    fun androidLooksAtWhatCommitSays() {
        val source = File("src/androidMain/kotlin/com/clauderemote/storage/PlatformPreferences.kt").readText()
        assertTrue("writeOrPutBack({ prefs.edit().putString(key, value).commit() }, { prefs.edit().putString(key, old).apply() })" in source)
    }
}
