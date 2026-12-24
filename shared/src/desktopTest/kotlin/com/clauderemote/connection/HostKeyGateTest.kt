package com.clauderemote.connection

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Every JSch session of the app connects through [connectVerified]; nothing else decides about host keys. */
class HostKeyGateTest {

    private val sources: List<File> = run {
        var dir = File(".").absoluteFile
        while (!File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile
        listOf("shared/src", "androidApp/src", "desktopApp/src", "wearApp/src")
            .flatMap { File(dir, it).walkTopDown().toList() }
            .filter { it.extension == "kt" && !it.path.contains("Test") }
    }

    @Test
    fun hostKeyCheckingIsConfiguredInOnePlace() {
        assertTrue(sources.size > 50, "sources not found: ${sources.size}")
        val touching = sources.filter { f ->
            f.readText().let { "StrictHostKeyChecking\"" in it || "hostKeyRepository =" in it || "setHostKeyRepository" in it }
        }
        assertEquals(listOf("HostKeys.kt"), touching.map { it.name })
        assertTrue(sources.none { Regex("""StrictHostKeyChecking\W{1,6}no\b""").containsMatchIn(it.readText()) })
    }

    /** Sessions a file makes itself (also `JSch().getSession(...)` and `createSession`) and then connects by hand. */
    private fun connectsByHand(code: String): List<String> {
        val chained = Regex("""(getSession|createSession)\([^()\n]*\)\s*\.(connect\(|(also|apply|run|let)\s*\{[^}]*connect\()""")
        val named = Regex("""va[lr] (\w+)\s*(?::\s*[\w.]+\??\s*)?=\s*[\w.]*(?:JSch\(\)\.|jsch\.|[Ss]shSessionHelper\.)?(?:getSession|createSession)\(""")
            .findAll(code).map { it.groupValues[1] }
            .filter { Regex("""\b$it\??\.connect\(""").containsMatchIn(code) }
        return chained.findAll(code).map { it.value }.toList() + named.toList()
    }

    @Test
    fun noProductionCodeConnectsASessionByHand() {
        for (bad in listOf("JSch().getSession(u, h, p).connect()", "val s = JSch().getSession(u, h, p)\ns.connect(1)",
            "val x = jsch.getSession(u, h)\n x.connect()", "createSession(server).also { it.connect() }", "val s: Session = JSch().getSession(u, h, p)\ns.connect()",
            "var s: com.jcraft.jsch.Session? = jsch.getSession(u, h)\ns?.connect()")) {
            assertTrue(connectsByHand(bad).isNotEmpty(), "the rule misses: $bad")
        }
        assertEquals(emptyList(), sources.flatMap { f -> connectsByHand(f.readText()).map { "${f.name}: $it" } })
    }

    @Test
    fun aDuplicatedServerCopiesTheSavedKey() {
        val app = sources.single { it.name == "App.kt" && "onDuplicateServer" in it.readText() }.readText()
        assertTrue("hostKeys.copy(server.id, copy.id, " in app.substringAfter("onDuplicateServer = {").take(700))
    }

    @Test
    fun everyJschSessionConnectsThroughTheGate() {
        val made = Regex("""\bjsch\.getSession\(""")
        val gated = Regex("""\.connectVerified\(""")
        val sites = sources.filter { made.containsMatchIn(it.readText()) }
        assertEquals(
            listOf("MoshManager.kt", "ServerTransportPool.kt", "SshManager.kt", "SshSessionHelper.kt"),
            sites.map { it.name }.sorted(),
        )
        for (f in sites) {
            val text = f.readText()
            assertEquals(made.findAll(text).count(), gated.findAll(text).count(), "${f.name}: a session without the gate")
            assertTrue(!Regex("""\b(sess|own|sshSession|session)\.connect\(""").containsMatchIn(text), "${f.name}: connects past the gate")
        }
    }
}
