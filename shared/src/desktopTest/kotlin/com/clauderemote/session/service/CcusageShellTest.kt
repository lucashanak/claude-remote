package com.clauderemote.session.service

import com.clauderemote.testsupport.safeDeleteTree
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * F5l: [ccusageCmd] run by bash and dash (zsh where installed) over a stand-in ccusage on a private PATH and HOME. The
 * logic tests use a stand-in systemd-run and a `cat` that answers for the scope's limits; the memory test uses the real
 * systemd-run where a user manager answers, with a 64 MB limit.
 */
class CcusageShellTest {
    private val root: File = Files.createTempDirectory("f5l").toFile()
    private val home = File(root, "h").apply { mkdirs() }
    private val bin = File(root, "bin").apply { mkdirs() }
    private val dir = File(home, ".claude-remote/usage")
    private val runs = File(root, "runs")
    private val shells = listOfNotNull("bash", "dash", listOf("/usr/bin/zsh", "/bin/zsh").firstOrNull { File(it).canExecute() })
    private val mem = 64L shl 20

    private val good = """{ "blocks": [ { "tokenCounts": { "inputTokens": 1, "outputTokens": 2, "cacheCreationInputTokens": 3, "cacheReadInputTokens": 4 } } ] }"""

    init {
        // only what the command needs, so a test can take one away (the box has a real ccusage in /usr/bin)
        for (t in listOf("sh", "mkdir", "date", "head", "tail", "mv", "cut", "flock", "timeout", "sleep", "python3")) link(t)
        tool("cat", "case \"\$1\" in */memory.max) echo $mem;; */memory.swap.max) echo 0;; esac")
        tool("systemd-run", "echo \"\$*\" >> '$root/scopes'; while [ \"\$1\" != sh ]; do shift; done; exec \"\$@\"")
        ccusage("printf '%s\\n' '$good'")
    }

    @AfterTest fun tearDown() = safeDeleteTree(root)

    private fun real(name: String) = listOf("/usr/bin", "/bin").map { File(it, name) }.firstOrNull { it.canExecute() } ?: fail("no $name here")
    /** A wrapper, never a link out of the test's root. */
    private fun link(name: String) = tool(name, "exec ${real(name)} \"\$@\"")
    private fun tool(name: String, body: String) = File(bin, name).run { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }
    private fun ccusage(body: String) = tool("ccusage", "echo run >> '$runs'\n$body")
    private fun runCount() = if (runs.exists()) runs.readLines().size else 0
    private fun reset() { dir.listFiles()?.forEach { it.delete() }; runs.delete() }
    /** The last attempt is [sec] seconds old. */
    private fun age(sec: Long) = File(dir, "ccusage.tried").writeText("${System.currentTimeMillis() / 1000 - sec}\n")

    private fun start(shell: String, limitSec: Int = 20): Process {
        val sh = if (shell.startsWith("/")) shell else real(shell).path
        return ProcessBuilder(sh, "-c", ccusageCmd(mem, limitSec)).redirectErrorStream(true).also {
            it.environment()["HOME"] = home.path
            it.environment()["PATH"] = bin.path
        }.start().also { it.outputStream.close() }
    }

    private fun out(p: Process): String {
        val text = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(30, TimeUnit.SECONDS)) { p.destroyForcibly(); fail("timeout") }
        return text
    }

    private fun run(shell: String, limitSec: Int = 20) = out(start(shell, limitSec))
    private fun tokens(answer: String) = UsageService.parseTokenReading(answer, System.currentTimeMillis())?.tokens?.inputTokens
    private fun each(block: (String) -> Unit) = shells.forEach { reset(); block(it) }

    @Test fun aRunIsStoredAndTheNextOneComesTenMinutesLater() = each { sh ->
        assertEquals(1L, tokens(run(sh)), sh)
        ccusage("printf '%s\\n' '${good.replace("\"inputTokens\": 1", "\"inputTokens\": 9")}'")
        age(590)
        assertEquals(1L, tokens(run(sh)), "$sh: the stored one")
        assertEquals(1, runCount(), "$sh: inside ten minutes")
        age(601)
        assertEquals(9L, tokens(run(sh)), sh)
        assertEquals(2, runCount(), sh)
        ccusage("printf '%s\\n' '$good'")
        for (odd in listOf("08", "junk", "")) {
            File(dir, "ccusage.tried").writeText("$odd\n")
            run(sh)
        }
        age(-86_400)
        run(sh)
        assertEquals(6, runCount(), "$sh: a broken or future time does not stop the runs for good")
    }

    @Test fun theStoredResultCarriesItsAge() = each { sh ->
        run(sh)
        val f = File(dir, "ccusage.json")
        f.writeText("${System.currentTimeMillis() / 1000 - 5_000}\n$good\n")
        val shown = run(sh).lineSequence().first().removePrefix("__cr_ccusage__ ").toLong()
        assertTrue(shown in 5_000..5_010, "$sh: $shown")
    }

    @Test fun twoClientsAtOnceMakeOneRunAndTheSecondDoesNotWait() = each { sh ->
        run(sh)
        age(601)
        ccusage("while [ ! -e '$root/go' ]; do sleep 0.05; done; printf '%s\\n' '${good.replace("\"inputTokens\": 1", "\"inputTokens\": 9")}'")
        val first = start(sh)
        val deadline = System.currentTimeMillis() + 10_000
        while (runCount() < 2) { if (System.currentTimeMillis() > deadline) fail("$sh: the first never ran"); Thread.sleep(20) }
        age(601) // only the lock can hold the second one back
        assertEquals(1L, tokens(run(sh)), "$sh: the last stored result, while the first still runs")
        assertTrue(first.isAlive, sh)
        File(root, "go").writeText("")
        assertEquals(9L, tokens(out(first)), sh)
        assertEquals(2, runCount(), sh)
        File(root, "go").delete()
        ccusage("printf '%s\\n' '$good'")
    }

    @Test fun aRunOverItsTimeIsStoppedAndCountsAsTheRun() = each { sh ->
        ccusage("exec sleep 25")
        val t0 = System.nanoTime()
        assertEquals("", run(sh, limitSec = 1), "$sh: nothing stored, nothing shown")
        assertTrue((System.nanoTime() - t0) / 1_000_000_000 < 10, "$sh: stopped")
        assertEquals("", run(sh, limitSec = 1), sh)
        assertEquals(1, runCount(), "$sh: a failed run is not repeated at once")
    }

    @Test fun aBrokenAnswerNeverReplacesTheStoredOne() = each { sh ->
        run(sh)
        val other = good.replace("\"inputTokens\": 1", "\"inputTokens\": 9")
        for (bad in listOf("printf '%s' '${other.dropLast(8)}'", "echo oops", ":", "echo '{ \"blocks\": [], \"message\": \"No active block\" }'",
            "printf '%s\\n' '${other.replace("cacheReadInputTokens", "x")}'", "printf '%s\\n' '$other'; exit 3")) {
            ccusage(bad)
            age(601)
            val n = runCount()
            assertEquals(1L, tokens(run(sh)), "$sh: $bad")
            assertEquals(n + 1, runCount(), "$sh: it did run")
        }
        ccusage("printf '%s\\n' '$good'")
    }

    @Test fun withoutAToolNothingRunsAndTheStoredResultStays() = each { sh ->
        for (t in listOf("ccusage", "systemd-run", "flock", "timeout")) {
            reset()
            val body = File(bin, t).readText()
            File(bin, t).delete()
            assertEquals("", run(sh), "$sh without $t")
            assertEquals(0, runCount(), "$sh without $t")
            assertTrue(!File(dir, "ccusage.tried").exists(), "$sh without $t: no attempt was made")
            dir.mkdirs()
            File(dir, "ccusage.json").writeText("1700000000\n$good\n")
            assertEquals(1L, tokens(run(sh)), "$sh without $t")
            File(bin, t).run { writeText(body); setExecutable(true) }
        }
    }

    @Test fun aScopeWithoutItsLimitsNeverStartsCcusage() = each { sh ->
        val body = File(bin, "cat").readText()
        for (answer in listOf("*/memory.max) echo max;; */memory.swap.max) echo 0;;", "*/memory.max) echo $mem;; */memory.swap.max) echo max;;", "x) ;;")) {
            reset()
            tool("cat", "case \"\$1\" in $answer esac")
            assertEquals("", run(sh), "$sh: $answer")
            assertEquals(0, runCount(), "$sh: $answer")
        }
        File(bin, "cat").run { writeText(body); setExecutable(true) }
        reset()
        tool("systemd-run", "exit 1") // no user manager
        assertEquals("", run(sh), sh)
        assertEquals(0, runCount(), sh)
        tool("systemd-run", "echo \"\$*\" >> '$root/scopes'; while [ \"\$1\" != sh ]; do shift; done; exec \"\$@\"")
        File(root, "scopes").delete()
        reset()
        run(sh)
        assertTrue(File(root, "scopes").readText().startsWith("--user --scope --collect --quiet -p MemoryMax=$mem -p MemorySwapMax=0 sh -c "), sh)
    }

    @Test fun aRunOverItsMemoryIsKilledAndTheLastResultStays() {
        val env = System.getenv("XDG_RUNTIME_DIR")
        val probe = "systemd-run --user --scope --collect --quiet -p MemoryMax=$mem -p MemorySwapMax=0 sh -c " +
            "'cat \"/sys/fs/cgroup\$(cut -d: -f3- /proc/self/cgroup)/memory.max\"'"
        val ok = env != null && ProcessBuilder("sh", "-c", probe).redirectErrorStream(true).start().let { out(it).trim() == "$mem" }
        if (!ok) { println("CcusageShellTest: no systemd user manager with a memory controller here — the real limit was not tested"); return }
        link("systemd-run"); link("cat")
        each { sh ->
            assertEquals(1L, tokens(run(sh)), "$sh: under the limit it runs")
            age(601)
            // takes 200 MB; it would then answer with 9
            ccusage("python3 -c 'b = bytearray(200 << 20); b[::4096] = b\"x\" * len(b[::4096]); print(\"past\", file=open(\"$root/past\", \"w\"))' && " +
                "printf '%s\\n' '${good.replace("\"inputTokens\": 1", "\"inputTokens\": 9")}'")
            assertEquals(1L, tokens(run(sh)), "$sh: the last result")
            assertEquals(2, runCount(), sh)
            assertTrue(!File(root, "past").exists(), "$sh: it never got its memory")
            ccusage("printf '%s\\n' '$good'")
        }
    }

    @Test fun theCommandFitsAnExecArgumentAndInstallsNothing() {
        assertTrue(ccusageCmd().toByteArray().size < 4096)
        val sources = File("src/commonMain/kotlin").walkTopDown().filter { it.extension == "kt" }.associate { it.name to it.readText() }
        assertEquals(emptyList(), sources.filterValues { "npm install -g ccusage" in it }.keys.toList())
        // one way to run it, and its only caller is the open dashboard
        fun callers(call: String) = sources.flatMap { (name, s) -> List(Regex("(?<!fun )" + Regex.escape(call)).findAll(s).count()) { name } }
        assertEquals(listOf("UsageService.kt"), callers("ccusageCmd("))
        assertEquals(listOf("SessionOrchestrator.kt"), callers("fetchTokensOnce("))
        assertEquals(listOf("App.kt"), callers("refreshUsageTokens("))
        val app = sources.getValue("App.kt")
        val effect = app.substringAfter("Screen.USAGE_DASHBOARD -> {\n").substringBefore("UsageDashboardScreen(")
        assertTrue("LaunchedEffect(activeServerId, tokensReload) {" in effect && "refreshUsageTokens(" in effect, "on open, on another server, on refresh")
        assertTrue(listOf("while", "delay(", "repeat(").none { it in effect }, "never in a loop")
    }
}
