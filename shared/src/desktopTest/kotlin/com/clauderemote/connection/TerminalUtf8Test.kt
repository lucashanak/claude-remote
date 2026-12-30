package com.clauderemote.connection

import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** F5i I1: a character whose bytes arrive in two reads of a terminal stream comes out whole. */
class TerminalUtf8Test {

    @Test fun everyCutOfEveryCharacterComesOutWholeAndWithoutDelay() {
        val text = "až─😀b"
        val all = text.toByteArray(Charsets.UTF_8)
        for (cut in 0..all.size) {
            val d = Utf8Chunks(all.size)
            val first = d.decode(all.copyOf(cut), cut)
            assertEquals(String(all, 0, cut, Charsets.UTF_8).trimEnd('\uFFFD'), first, "cut at $cut: all that is complete, at once")
            val rest = all.copyOfRange(cut, all.size)
            assertEquals(text, first + d.decode(rest, rest.size), "cut at $cut")
        }
        val d = Utf8Chunks(1)
        assertEquals(text, all.joinToString("") { d.decode(byteArrayOf(it), 1) }, "byte by byte")
    }

    @Test fun aFullReadAfterACutCharacterFitsAndMalformedBytesAreReplaced() {
        val d = Utf8Chunks(4)
        val smile = "😀".toByteArray(Charsets.UTF_8)
        assertEquals("a", d.decode(byteArrayOf('a'.code.toByte()) + smile.copyOf(3), 4))
        assertEquals("😀bcd", d.decode(byteArrayOf(smile[3]) + "bcd".toByteArray(), 4))
        assertEquals("\uFFFDx", d.decode(byteArrayOf(0xFF.toByte(), 'x'.code.toByte()), 2))
        assertEquals("", d.decode(byteArrayOf(0xC5.toByte()), 1))
        assertEquals("\uFFFDy", d.decode(byteArrayOf('y'.code.toByte()), 1), "a character that never continues is not waited for")
        assertEquals("", d.decode(smile, 3))
        assertEquals("\uFFFDwxyz", d.decode("wxyz".toByteArray(), 4), "a full read behind 3 held bytes")
    }

    /** Runs the production [EtManager] with [script] in place of the bundled client; its output, chunk by chunk. */
    private fun etOutput(et: EtManager, script: String): List<String> {
        val bin = Files.createTempFile("f5i-et", ".sh").toFile()
        val field = EtManager::class.java.getDeclaredField("extractedPath").also { it.isAccessible = true }
        val before = field.get(null)
        try {
            bin.writeText("#!/bin/sh\n$script\n")
            bin.setExecutable(true)
            field.set(null, bin.absolutePath)
            val out = mutableListOf<String>()
            val ended = CountDownLatch(1)
            assertTrue(runBlocking {
                et.connect("k", "h", 1, 80, 24, "", onOutput = { synchronized(out) { out += it } }, onDisconnect = { ended.countDown() })
            })
            assertTrue(ended.await(20, TimeUnit.SECONDS), "the client ended")
            return synchronized(out) { out.toList() }
        } finally {
            field.set(null, before)
            bin.delete()
        }
    }

    @Test fun etKeepsACharacterSplitBetweenTwoReads() {
        val out = etOutput(EtManager(), "printf 'a\\305'; sleep 0.4; printf '\\276\\342\\224'; sleep 0.4; printf '\\200b'")
        assertEquals("až─b", out.joinToString(""))
        assertEquals("a", out.first(), "what is complete goes out at once, only the cut character waits")
    }

    @Test fun aNewEtConnectionStartsWithoutTheRestOfTheLastOne() {
        val et = EtManager()
        etOutput(et, "printf 'a\\342\\224'")
        assertEquals("\u017eb", etOutput(et, "printf '\\305\\276b'").joinToString(""))
    }

    /** The loop itself, as the desktop and Android ET and mosh managers all run it: every cut, on a real stream. */
    @Test fun theSharedReadLoopKeepsACharacterSplitAnywhere() {
        val text = "až─😀b"
        val all = text.toByteArray(Charsets.UTF_8)
        for (cut in 1 until all.size) {
            val reads = ArrayDeque(listOf(all.copyOf(cut), all.copyOfRange(cut, all.size)))
            val input = object : java.io.InputStream() {
                override fun read() = error("block reads only")
                override fun read(b: ByteArray, off: Int, len: Int): Int = reads.removeFirstOrNull()?.also { it.copyInto(b, off) }?.size ?: -1
            }
            val out = mutableListOf<String>()
            runBlocking { readTerminal(input) { out += it } }
            assertEquals(text, out.joinToString(""), "cut at $cut")
            assertFalse("" in out, "a read that only continues a character prints nothing")
        }
    }

    /**
     * Android's managers and mosh cannot run here, so the source is read: they hand their client's output to the tested
     * [readTerminal] and read or decode nothing of it themselves. SSH has its own loop (run against sshd in
     * SshTransportIntegrationTest). (streamd, the notify watcher and CRP read whole lines or frames; no terminal readers.)
     */
    @Test fun everyTerminalReaderKeepsTheRestBetweenReads() {
        fun code(path: String) = File(path).readText().replace(Regex("""//.*"""), "").replace(Regex("""\s+"""), " ")
        for (platform in listOf("desktopMain", "androidMain")) for (manager in listOf("EtManager", "MoshManager")) {
            val s = code("src/$platform/kotlin/com/clauderemote/connection/$manager.kt")
            assertTrue("scope.launch { try { readTerminal(proc.inputStream, onOutput) } catch" in s, "$platform $manager: the shared loop")
            assertEquals(1, Regex("""proc\w*\??\.inputStream""").findAll(s).count(), "$platform $manager: nobody else reads the client")
            assertFalse(Regex("""\.read\(|\bonOutput\(|decodeToString|\bString\(""").containsMatchIn(s), "$platform $manager: no loop of its own")
        }
        val ssh = code("src/commonMain/kotlin/com/clauderemote/connection/SshManager.kt").substringAfter("readJob = ").substringBefore("} catch")
        assertTrue("= Utf8Chunks(buf.size) while (" in ssh, "SSH: a new decoder for each read loop")
        assertTrue(ssh.endsWith("val text = decoder.decode(buf, n) if (text.isNotEmpty() && !ended.get()) onOutput(text) } "), "SSH: $ssh")
        assertEquals(1, Regex("""\bonOutput\(""").findAll(ssh).count(), "SSH: no other way out")
        val perRead = Regex("""\bString\(\s*\w+\s*,\s*0\s*,|\.decodeToString\(\s*0\s*,""")
        val roots = listOf("src/commonMain", "src/desktopMain", "src/androidMain", "../androidApp/src/main", "../desktopApp/src/main")
        val files = roots.flatMap { r -> File(r).walkTopDown().filter { it.extension == "kt" }.toList() }
        assertTrue(files.size > 100, "the sources were scanned")
        assertEquals(emptyList(), files.filter { perRead.containsMatchIn(it.readText()) }.map { it.path }, "a block decoded on its own")
    }
}
