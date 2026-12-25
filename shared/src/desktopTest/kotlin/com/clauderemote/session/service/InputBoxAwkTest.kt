package com.clauderemote.session.service

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [InputBoxAwk] on the screens it shares with `jarvismail.screen_facts` (`tools/jarvis/fixtures/input-box.json`, read by
 * `test_jarvismail.py` as well): the session's name in the upper rule (F6a A1), and what must stay "no box".
 */
class InputBoxAwkTest {

    private fun read(screen: String): String {
        val p = ProcessBuilder("bash", "-c", InputBoxAwk.command()).redirectErrorStream(true).start()
        p.outputStream.use { it.write((screen + "\n").toByteArray(Charsets.UTF_8)) }
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(20, TimeUnit.SECONDS))
        return out.trim()
    }

    @Test fun theSharedScreensReadTheSameAsInPython() {
        val vectors = Json.parseToJsonElement(File("../tools/jarvis/fixtures/input-box.json").readText()).jsonArray
        assertTrue(vectors.size > 60, "${vectors.size}")
        val wrong = vectors.map { it.jsonObject }.mapNotNull { v ->
            val want = when {
                !v.getValue("box").jsonPrimitive.boolean -> "-"
                v.getValue("text").jsonPrimitive.content.isEmpty() -> "0"
                else -> "1"
            }
            val got = read(v.getValue("screen").jsonPrimitive.content)
            if (got == want) null else "${v.getValue("name")}: $got, not $want"
        }
        assertEquals(emptyList(), wrong)
    }

    @Test fun anEmptyCaptureIsNoBox() = assertEquals("-", read(""))

    /** `cr-session` keeps its text (its hash is bound to its version); only what the app sends itself reads the new way. */
    @Test fun theAppsFactsReadTheNewWayAndTheScriptOfTheServerIsUntouched() {
        val cmd = CloseFactsCommands.closeFactsCommand("claude-server-x")
        assertTrue(InputBoxAwk.command() in cmd)
        assertFalse(InputBoxAwk.command() in CloseFactsCommands.closeFactsBody())
        assertFalse("@@" in cmd, "a placeholder left")
    }
}
