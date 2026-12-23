package com.clauderemote.connection

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * B7: "nothing outside crd" can only be shown when every SSH channel the app opens is in the log. So no production source
 * opens a channel with a bare `connect`: it goes through [ChannelMeter.connect], or through [ChannelOpen.connect] with a
 * [ChannelUse] of its own.
 */
class ChannelMeterSitesTest {
    private val roots = listOf("src/commonMain", "src/androidMain", "src/desktopMain", "../androidApp/src/main", "../desktopApp/src/main")
    private val channelVar = Regex("""\b(?:val|var)\s+(\w+)(?:\s*:[^=\n]+)?\s*=\s*[^\n]*(?:openChannel\(|\bas\??\s+(?:com\.jcraft\.jsch\.)?Channel\w*)""")
    private val direct = Regex("""(?:openChannel\([^)]*\)|as\??\s+(?:com\.jcraft\.jsch\.)?Channel\w*\))\s*(?:\.\w+\s*\{[^}]*\}\s*)?\.connect\(""")
    /** The one bare connect each: the meter's own, and the detached opener of ChannelOpen. */
    private val own = setOf("ChannelMeter.kt", "ChannelOpen.kt")

    private fun offenders(name: String, src: String): List<String> {
        if (name in own) return emptyList()
        val code = src.lines().joinToString("\n") { l -> if (l.trimStart().startsWith("//") || l.trimStart().startsWith("*")) "" else l }
        val names = channelVar.findAll(code).map { it.groupValues[1] }.toSet()
        val bare = names.filter { Regex("""\b${Regex.escape(it)}\s*\.\s*connect\(""").containsMatchIn(code) }.map { "$name: $it.connect(" }
        val chained = direct.findAll(code).map { "$name: ${it.value}" }.toList()
        val unnamed = Regex("""ChannelOpen\.connect\([^\n]*""").findAll(code)
            .filter { "ChannelUse(" !in it.value && !Regex(""",\s*use\)""").containsMatchIn(it.value) }.map { "$name: ${it.value}" }.toList()
        val opens = Regex("""\.openChannel\(""").findAll(code).count()
        return bare + chained + unnamed + if (opens > 0 && names.isEmpty() && chained.isEmpty() && name !in handsOver) listOf("$name: openChannel into nothing this test can follow") else emptyList()
    }

    /** Opens the channel and hands it, unconnected, to a block (`use`) that connects it. */
    private val handsOver = setOf("RemoteExec.kt")

    private val sources = roots.map(::File).filter { it.isDirectory }.flatMap { d -> d.walkTopDown().filter { it.isFile && it.extension == "kt" } }

    @Test fun everyChannelIsOpenedThroughTheMeter() {
        val opening = sources.filter { ".openChannel(" in it.readText() }
        assertTrue(opening.size >= 17, "the scan sees the sources: ${opening.map { it.name }}")
        assertEquals(emptyList(), sources.flatMap { offenders(it.name, it.readText()) })
    }

    @Test fun theScanSeesEachWayToBypassTheMeter() {
        fun hit(src: String) = offenders("X.kt", src).size
        assertEquals(1, hit("val ch = s.openChannel(\"exec\") as com.jcraft.jsch.ChannelExec\nch.connect(5000)"))
        assertEquals(1, hit("useChannel(id) { ch ->\n val sftp = ch as ChannelSftp\n sftp.connect(5000) }"))
        assertEquals(1, hit("(s.openChannel(\"sftp\") as ChannelSftp).connect(5000)"))
        assertEquals(1, hit("val ch = s.openChannel(\"exec\") as ChannelExec\nChannelOpen.connect(ch, 5000)"))
        assertEquals(1, hit("run(s.openChannel(\"exec\"))"))
        assertEquals(0, hit("val ch = s.openChannel(\"exec\") as ChannelExec\nChannelMeter.connect(ch, 5000, \"x\")"))
        assertEquals(0, hit("val ch = s.openChannel(\"exec\") as ChannelExec\nChannelOpen.connect(ch, 5000, ChannelUse(\"x\"))\nsession.connect(9)"))
    }
}
