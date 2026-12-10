package com.clauderemote.session.service.crp

import com.clauderemote.session.service.crp.layer.CrpAtomicFileStore
import com.clauderemote.testsupport.safeDeleteTree
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * B2a E4 (KC-12): the desktop's `att` store — temp file + fsync + atomic rename under a process-wide lock. Two stores over
 * one file (a recreated orchestrator) incrementing at once never hand out the same `att`, and a reader never sees a torn
 * file.
 */
class CrpAtomicFileStoreTest {
    @Test fun twoStoresOverOneFileNeverHandOutTheSameAttempt() {
        val dir = Files.createTempDirectory("crp-att").toFile()
        try {
            val f = java.io.File(dir, "crp-state.properties")
            val a = CrpAtomicFileStore(f).attemptStore()
            val b = CrpAtomicFileStore(f).attemptStore()
            val got = runBlocking(Dispatchers.IO) {
                (1..200).map { i -> async { (if (i % 2 == 0) a else b).nextAttempt("srv-1") } }.awaitAll()
            }
            assertEquals(200, got.toSet().size, "every attempt number once")
            assertEquals((1L..200L).toList(), got.sorted())
            assertEquals("200", CrpAtomicFileStore(f).read(com.clauderemote.session.service.crp.conn.CrpKeyValueStore.attKey("srv-1")))
            assertEquals(listOf("crp-state.properties"), dir.list()!!.toList(), "no temp file left behind")
        } finally {
            safeDeleteTree(dir)
        }
    }

    /**
     * RT-5 (M23): the per-server mutex of `CrpKeyValueStore` lets the `att` of TWO servers be written at once into the one
     * file — only the store's process-wide lock keeps one read-modify-write from dropping the other's value.
     */
    @Test fun twoServersWritingAtOnceLoseNothing() {
        val dir = Files.createTempDirectory("crp-att").toFile()
        try {
            val f = java.io.File(dir, "crp-state.properties")
            val a = CrpAtomicFileStore(f).attemptStore()
            val b = CrpAtomicFileStore(f).attemptStore()
            val got = runBlocking(Dispatchers.IO) {
                (1..400).map { i -> async { val srv = if (i % 2 == 0) "srv-1" else "srv-2"; srv to (if (i % 4 < 2) a else b).nextAttempt(srv) } }.awaitAll()
            }
            for (srv in listOf("srv-1", "srv-2")) {
                assertEquals((1L..200L).toList(), got.filter { it.first == srv }.map { it.second }.sorted(), "$srv: every attempt once")
                assertEquals("200", CrpAtomicFileStore(f).read(com.clauderemote.session.service.crp.conn.CrpKeyValueStore.attKey(srv)))
            }
        } finally {
            safeDeleteTree(dir)
        }
    }

    /** Dodatek B2a-2 P8 (RA-6): a write that fails (here the move: a directory stands where the file goes) leaves no temp file. */
    @Test fun aFailedWriteLeavesNoTempFile() {
        val dir = Files.createTempDirectory("crp-att").toFile()
        try {
            val f = java.io.File(dir, "crp-state.properties")
            java.io.File(f, "occupied").apply { parentFile.mkdirs(); writeText("x") }
            val s = CrpAtomicFileStore(f)
            repeat(3) { runCatching { s.writeSync("k", "$it") }.also { r -> assertTrue(r.isFailure, "the move cannot replace a directory") } }
            assertEquals(listOf("crp-state.properties"), dir.list()!!.toList(), "no .tmp file left behind")
        } finally {
            safeDeleteTree(dir)
        }
    }

    @Test fun aReaderNeverSeesATornFile() {
        val dir = Files.createTempDirectory("crp-att").toFile()
        try {
            val f = java.io.File(dir, "crp-state.properties")
            val s = CrpAtomicFileStore(f)
            s.writeSync("k", "0")
            val stop = java.util.concurrent.atomic.AtomicBoolean(false)
            val bad = java.util.concurrent.atomic.AtomicInteger()
            val reader = Thread {
                while (!stop.get()) {
                    // a plain read of the file, as another process (or PlatformPreferences) would do it
                    val p = java.util.Properties()
                    try { f.inputStream().use { p.load(it) } } catch (_: java.io.IOException) { bad.incrementAndGet() }
                    if (p.getProperty("k") == null) bad.incrementAndGet()
                }
            }.apply { start() }
            for (i in 1..300) { s.writeSync("pad", "x".repeat(4096)); s.writeSync("k", "$i") }
            stop.set(true)
            reader.join(5_000)
            assertEquals(0, bad.get(), "the file was always whole")
            assertEquals("300", s.read("k"))
        } finally {
            safeDeleteTree(dir)
        }
    }

    @Test fun theStoreWritesOnlyItsOwnFile() {
        val dir = Files.createTempDirectory("crp-att").toFile()
        try {
            val other = java.io.File(dir, "settings.properties").apply { writeText("a=1\n") }
            CrpAtomicFileStore(java.io.File(dir, "crp-state.properties")).writeSync("x", "y")
            assertEquals("a=1\n", other.readText(), "the settings file is never touched")
            assertTrue(java.io.File(dir, "crp-state.properties").isFile)
        } finally {
            safeDeleteTree(dir)
        }
    }
}
