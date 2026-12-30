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
    private val channelVar = Regex("""\b(?:val|var)\s+(\w+)(?:\s*:[^=\n]+)?\s*=\s*[^\n]*(?:openChannel\(|WatchedShell\.open\(|\bas\??\s+(?:com\.jcraft\.jsch\.)?Channel\w*)""")
    private val direct = Regex("""(?:openChannel\([^)]*\)|as\??\s+(?:com\.jcraft\.jsch\.)?Channel\w*\))\s*(?:\.\w+\s*\{[^}]*\}\s*)?\.connect\(""")
    /** The one bare connect each: the meter's own, and the detached opener of ChannelOpen. */
    private val own = setOf("ChannelMeter.kt", "ChannelOpen.kt")

    private fun offenders(name: String, src: String): List<String> {
        if (name in own) return emptyList()
        val code = src.lines().joinToString("\n") { l -> if (l.trimStart().startsWith("//") || l.trimStart().startsWith("*")) "" else l }
        val names = channelVar.findAll(code).map { it.groupValues[1] }.toSet()
        val bare = names.filter { Regex("""\b${Regex.escape(it)}\s*(?:(?:\?|!!)?\s*\.|::)\s*connect\b""").containsMatchIn(code) }.map { "$name: $it.connect(" }
        val chained = direct.findAll(code).map { "$name: ${it.value}" }.toList()
        val unnamed = Regex("""ChannelOpen\.connect\([^\n]*""").findAll(code)
            .filter { "ChannelUse(" !in it.value && !Regex(""",\s*use\)""").containsMatchIn(it.value) }.map { "$name: ${it.value}" }.toList()
        val opens = Regex("""\.openChannel\(""").findAll(code).count()
        val inScope = scoped(name, code, names)
        return bare + chained + inScope + unnamed + if (opens > 0 && names.isEmpty() && chained.isEmpty() && inScope.isEmpty() && name !in handsOver) listOf("$name: openChannel into nothing this test can follow") else emptyList()
    }

    private val opened = """openChannel\([^)]*\)|\bas\??\s+(?:com\.jcraft\.jsch\.)?Channel\w*\s*\)"""
    private val scopeOf = Regex("""(?:\b(\w+)|($opened))\s*(?:\?|!!)?\s*\.\s*(?:apply|run|also|let)\s*\{""")
    private val withOf = Regex("""\bwith\s*\(\s*(?:(\w+)|([^{}\n]*(?:openChannel\(|\bas\??\s+(?:com\.jcraft\.jsch\.)?Channel)[^{}\n]*))\s*\)\s*\{""")

    /** A channel connected inside a scope function: by its bare name, `this`, `it` or the lambda's own name for it. */
    private fun scoped(name: String, code: String, names: Set<String>): List<String> =
        (scopeOf.findAll(code) + withOf.findAll(code)).filter { m -> m.groupValues[2].isNotEmpty() || m.groupValues[1] in names }.filter { m ->
            val body = blockFrom(code, m.range.last)
            val param = Regex("""^\{\s*(\w+)\s*->""").find(body)?.groupValues?.get(1) ?: "it"
            Regex("""(?<![.\w:])(?:(?:this|$param)\s*(?:\?|!!)?\s*\.\s*)?connect\(""").containsMatchIn(body)
        }.map { "$name: ${it.value} connect(" }.toList()

    /** The block whose `{` is at [open], up to its own `}`. */
    private fun blockFrom(code: String, open: Int): String {
        var depth = 0
        for (i in open until code.length) {
            if (code[i] == '{') depth++ else if (code[i] == '}' && --depth == 0) return code.substring(open, i + 1)
        }
        return code.substring(open)
    }

    /** Opens the channel and hands it, unconnected, to a block (`use`) or a caller that connects it. */
    private val handsOver = setOf("RemoteExec.kt", "WatchedShell.kt")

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
        assertEquals(1, hit("val c = com.jcraft.jsch.WatchedShell.open(s)\nc.connect(5000)"))
        assertEquals(0, hit("val ch = s.openChannel(\"exec\") as ChannelExec\nChannelMeter.connect(ch, 5000, \"x\")"))
        assertEquals(0, hit("val ch = s.openChannel(\"exec\") as ChannelExec\nChannelOpen.connect(ch, 5000, ChannelUse(\"x\"))\nsession.connect(9)"))
    }
    @Test fun theScanSeesASafeCallAndEveryScopeFunction() {
        fun hit(src: String) = offenders("X.kt", src).size
        val open = "val ch = s.openChannel(\"exec\") as? ChannelExec\n"
        assertEquals(1, hit("${open}ch?.connect(5000)"))
        assertEquals(1, hit("${open}ch!!.connect(5000)"))
        assertEquals(1, hit("${open}retry(ch::connect)"))
        assertEquals(1, hit("${open}ch.apply { setCommand(\"x\"); connect(5000) }"))
        assertEquals(1, hit("${open}ch?.run {\n if (a) { b() }\n this.connect(5000) }"))
        assertEquals(1, hit("${open}ch?.let { it.connect(5000) }"))
        assertEquals(1, hit("${open}ch.also { c -> c.connect(5000) }"))
        assertEquals(1, hit("${open}with(ch) { connect(5000) }"))
        assertEquals(1, hit("val ch = s.openChannel(\"exec\").apply { connect(5000) }"))
        assertEquals(1, hit("val ch = (s.openChannel(\"exec\") as ChannelExec).apply { if (a) { b() }; connect(5000) }"))
        assertEquals(1, hit("with(s.openChannel(\"exec\") as ChannelExec) { connect(5000) }"))
        assertEquals(0, hit("${open}ch?.apply { ChannelMeter.connect(this, 5000, \"x\") }\nwith(session) { connect(9) }\nsession.apply { connect(9) }"))
        assertEquals(0, hit("${open}ch.apply { setCommand(\"x\") }\nsession.also { it.connect(9) }"))
    }
}
