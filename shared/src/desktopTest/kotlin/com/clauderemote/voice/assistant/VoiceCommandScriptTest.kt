package com.clauderemote.voice.assistant

import com.clauderemote.session.service.StdinScript
import com.clauderemote.testsupport.safeDeleteTree
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The script of [VoiceCommand] run by a real bash as the exec runs it, with a fake `cr-voice` in a HOME of its own. */
class VoiceCommandScriptTest {
    private val home = Files.createTempDirectory("voice-cmd").toFile()

    @AfterTest fun cleanup() = safeDeleteTree(home)

    private fun run(c: VoiceCommand): String {
        val p = ProcessBuilder("bash", "-c", StdinScript.EXEC).also { b ->
            b.environment().keys.removeAll { it.startsWith("JARVIS_") || it.startsWith("CLAUDE") || it.startsWith("TMUX") }
            b.environment()["HOME"] = home.path
            b.directory(home)
        }.start()
        p.outputStream.use { it.write(StdinScript.stdin(c.script())) }
        return p.inputStream.bufferedReader().readText().also { p.waitFor() }
    }

    @Test fun theTextArrivesAsItWasSaidAndNothingOfItRuns() {
        File(home, ".local/bin").mkdirs()
        File(home, ".local/bin/cr-voice").apply {
            writeText("#!/bin/bash\necho \"\$*\" > ~/args\ncat > ~/stdin\necho noise >&2\necho '{\"ok\":true,\"id\":\"d1\",\"state\":\"sorted\",\"items\":[]}'\n")
            setExecutable(true)
        }
        val c = VoiceCommand.submit("d1", "řekni: '; touch ~/bad; \$(touch ~/bad) `touch ~/bad`\n${StdinScript.END}\n\"konec\"", 7)
        assertIs<VoiceReply.Ok<VoiceDictation>>(VoiceParse.reply(run(c), VoiceParse::dictation))
        assertEquals("submit\n", File(home, "args").readText())
        assertEquals(c.json.toString(), File(home, "stdin").readText())
        assertEquals(false, File(home, "bad").exists())
    }

    /** The real server tool, on the paths that ask neither the model nor the wiki. */
    @Test fun theRealServerToolUnderstandsTheseCommands() {
        val tool = File("../tools/jarvis/cr_voice.py").canonicalFile
        File(home, ".local/bin").mkdirs()
        File(home, ".local/bin/cr-voice").apply { writeText("#!/bin/bash\nexec python3 -B '$tool' \"\$@\"\n"); setExecutable(true) }
        fun op() = java.util.UUID.randomUUID().toString()
        fun state() = assertIs<VoiceReply.Ok<VoiceOverview>>(VoiceParse.reply(run(VoiceCommand.state()), VoiceParse::overview)).value
        fun act(op: String, action: String, id: String? = null, change: VoiceChange = VoiceChange()) =
            VoiceParse.reply(run(VoiceCommand.act(op, action, id, change)), VoiceParse::changed)
        assertEquals(emptyList(), state().todos)

        val add = op()
        repeat(2) { assertIs<VoiceReply.Ok<*>>(act(add, "add", change = VoiceChange(VoiceKind.TODO, "koupit „mléko“"))) }
        val todo = state().todos.single()
        assertEquals("koupit „mléko“", todo.text)
        assertIs<VoiceReply.Ok<*>>(act(op(), "done", todo.id))
        assertEquals(true, state().todos.single().done)
        val at = System.currentTimeMillis() + 3_600_000
        assertIs<VoiceReply.Ok<*>>(act(op(), "add", change = VoiceChange(VoiceKind.REMINDER, "zubař", whenMs = at)))
        assertEquals(at, state().reminders.single().whenMs)
        assertEquals("not-found", assertIs<VoiceReply.Refused>(act(op(), "undo", "nic-1")).error)

        fun submit(text: String) = op().let { id ->
            val reply = VoiceParse.reply(run(VoiceCommand.submit(id, text, System.currentTimeMillis())), VoiceParse::dictation)
            assertIs<VoiceReply.Ok<VoiceDictation>>(reply).value.also { assertEquals(id, it.id) }
        }
        assertEquals(VoiceSort.BLOCKED, submit("ano").state)
        File(home, ".claude-remote/voice.off").writeText("")
        assertEquals(VoiceSort.OFF, submit("koupit mléko").state)
        assertEquals(false, state().enabled)
    }

    @Test fun aServerWithoutItSaysSo() {
        assertEquals(VoiceReply.Missing, VoiceParse.reply(run(VoiceCommand.state()), VoiceParse::overview))
    }
}
