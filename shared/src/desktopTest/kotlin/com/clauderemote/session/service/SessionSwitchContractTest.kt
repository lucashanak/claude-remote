package com.clauderemote.session.service

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.TmuxNameParser
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * F5f kontrakt A from the client's side, against the golden fixtures of `shared/src/commonTest/resources/session-switch/`
 * (the server lane keeps the same shapes in `tools/jarvis/fixtures/session-switch/`; the lead compares them with `cmp`).
 */
class SessionSwitchContractTest {
    private fun fixture(name: String): String {
        val f = File("src/commonTest/resources/session-switch/$name")
        assertTrue(f.isFile, "fixture missing: ${f.absolutePath}")
        return f.readText()
    }

    private val golden = SessionSwitchRequest(
        id = "sw-20261207T071000-3f9a", at = 1796627400000, expires = 1796628000000,
        tmux = "claude-server-claude-remote-yolo--crd-b1b", claudeSessionId = "573641f8-f3de-48dc-9a85-51df9bceeb9f",
        from = "default", to = "lukas-kontexta-cz", why = "účet výchozí stojí na limitu",
        ops = "x-20261207T070958-1a2b",
    )

    @Test fun theGoldenRequestParsesToEveryField() {
        assertEquals(golden, SessionSwitch.parseRequest(fixture("request.json")))
        assertEquals(600_000, golden.expires - golden.at, "A1: expires = at + 10 min")
    }

    @Test fun theResultIsByteForByteTheGoldenOne() {
        // the file as the app writes it ([SessionSwitch.resultCommand]: the JSON and a newline)
        fun written(ok: Boolean, error: String?): String {
            val cmd = SessionSwitch.resultCommand(golden.id, SessionSwitch.resultJson(golden, "ddb2182869", 1796627442000, ok, error))
            return String(java.util.Base64.getDecoder().decode(Regex("printf %s '([A-Za-z0-9+/=]+)'").find(cmd)!!.groupValues[1]))
        }
        assertEquals(fixture("result-ok.json"), written(true, null))
        // the golden ok:false is what the app writes for a real refusal: the switch script's own token, parsed
        val run = SessionSwitch.parseSwitch("CR_REPLY IDLE\nCR_SSWITCH MISMATCH conversation\n\n${StdinScript.MARK}0\n")
        assertEquals(SessionSwitch.SwitchRun.Failed("mismatch: conversation"), run)
        assertEquals(fixture("result-false.json"), written(false, (run as SessionSwitch.SwitchRun.Failed).why))
        // A4: only an ok:true result is a fact other devices align with
        assertEquals(SessionSwitchDone(golden.id, golden.tmux, golden.to), SessionSwitch.parseDone(fixture("result-ok.json")))
        assertNull(SessionSwitch.parseDone(fixture("result-false.json")))
        assertNull(SessionSwitch.parseDone(fixture("result-ok.json").replace("\"ok\":true", "\"ok\":null")))
        assertNull(SessionSwitch.parseDone(fixture("result-ok.json").replace("\"ok\":true", "\"ok\":\"true\"")))
    }

    @Test fun theIdNeverCollidesWithTheOtherJarvisIds() {
        assertTrue(SessionSwitch.ID.matches(golden.id))
        // F5d s-, a wake w-, a proposal x-, mail m-, a task t-: none is a session-switch id
        for (other in listOf(
            "s-20261207T070200-3f9a", "w-20261206T151716-01da", "x-20261206T151720-0174", "m-20261207T070200-3f9a",
            "t-20261207T070200-3f9a", "sw-20261207T070200-3F9A", "sw-20261207T0702-3f9a", "sw-20261207T070200-3f9a ",
        )) {
            assertFalse(SessionSwitch.ID.matches(other), other)
            assertNull(SessionSwitch.parseRequest(fixture("request.json").replace(golden.id, other)), other)
        }
        // and F5d never takes ours (its own id regex)
        assertFalse(Regex("^s-[A-Za-z0-9-]{1,80}$").matches("sw-20261207T070200-3f9a"))
        assertFalse(Regex("^x-\\d{8}T\\d{6}-[0-9a-f]{4}$").matches("sw-20261207T070200-3f9a"))
    }

    @Test fun liveNamesWithTildeAndUtf8AreTakenWhatTmuxCannotHoldIsNot() {
        for (name in listOf("claude-server-~-yolo--test", "claude-server-kontexta-deploy-yolo--směrovani", "claude-server-My Project")) {
            assertTrue(TmuxNameParser.isPlausibleName(name), name)
            assertEquals(name, SessionSwitch.parseRequest(fixture("request.json").replace(golden.tmux, name))?.tmux)
        }
        // F5d's charset refuses them (kritika P12: 10 of 67 live names) — the reason the parser differs
        assertFalse(Regex("^[A-Za-z0-9_.-]{1,160}$").matches("claude-server-~-yolo--test"))
        for (bad in listOf("a.b", "a:b", "=claude-server-x", "-t", "a\nb", "a\u0000b", "a b", "", " ", "x".repeat(201))) {
            assertFalse(TmuxNameParser.isPlausibleName(bad), bad)
        }
        assertNull(SessionSwitch.parseRequest(fixture("request.json").replace(golden.tmux, "claude-server-a.b")))
    }

    @Test fun aRequestThisAppMayNotActOnIsNoRequest() {
        val r = fixture("request.json")
        assertNull(SessionSwitch.parseRequest(r.replace("\"v\":1", "\"v\":2")))
        assertNull(SessionSwitch.parseRequest(r.replace("lukas-kontexta-cz", "../x")), "slot")
        assertNull(SessionSwitch.parseRequest(r.replace("\"expires\":1796628000000", "\"expires\":1796627400000")), "expires after at")
        assertNull(SessionSwitch.parseRequest(r.replace(golden.ops!!, "x-1'; rm -rf ~")), "ops charset")
        assertNull(SessionSwitch.parseRequest(r.dropLast(5)), "torn")
        assertEquals(null, SessionSwitch.parseRequest(r.replace("\"ops\":\"${golden.ops}\"", "\"ops\":null"))?.ops)
        assertNull(SessionSwitch.parseRequest(r.replace("573641f8-f3de-48dc-9a85-51df9bceeb9f", "a b"))!!.claudeSessionId, "a bad uuid is no uuid")
    }

    @Test fun thePollSplitsRequestsAndResultsAndAHalfAnswerIsNothing() {
        val out = "__cr_now__ 1796626930000\n\n__cr_swreq__\n${fixture("request.json")}\n__cr_swres__\n${fixture("result-ok.json")}" +
            "\n__cr_swres__\n${fixture("result-false.json")}\n__cr_swreq__\n{\"v\":1,\"id\":\"sw-2026\n__cr_swend__\n"
        val p = SessionSwitch.parsePoll(out)!!
        assertEquals(1796626930000, p.serverNowMs)
        assertEquals(listOf(golden), p.requests, "a file cut by the 16 KB cap is not parsed")
        assertEquals(listOf(SessionSwitchDone(golden.id, golden.tmux, golden.to)), p.done)
        assertNull(SessionSwitch.parsePoll(out.substringBefore("__cr_swend__")), "no end marker")
        assertEquals(SessionSwitch.Poll(1796626930000, emptyList(), emptyList()), SessionSwitch.parsePoll("__cr_now__ 1796626930000\n\n__cr_swend__\n"))
    }

    @Test fun i7IsTheSameRuleAsPython() {
        // jarvismail.HIGH_IMPACT = re.compile(r"prod(?!ej|ukt(?!i[ov]))|db-|deploy|proxmox", re.IGNORECASE); the names live on 2026-12-07
        val lines = fixture("i7-names.txt").lines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertTrue(lines.size >= 8)
        for (l in lines) assertEquals(l.startsWith("+"), SessionSwitch.highImpact(l.substring(1)), l)
    }

    private fun tab(folder: String = "~/kontexta", model: ClaudeModel = ClaudeModel.OPUS, tmux: String = golden.tmux) = SessionSwitchTab(
        "tab-1", "srv", tmux, null, golden.claudeSessionId, folder, ClaudeMode.YOLO, model, home = "/home/lucas",
    )

    private val ACC = setOf("lukas-kontexta-cz", "lukashanak@kontexta.cz", "hanakl@nekrachni.cz")

    @Test fun b3ThePolicyAndI7AndALocalModelBarTheMove() {
        val policy = """{"~/kontexta":{"defaultAccountSlug":"lukas-kontexta-cz","allowedAccountSlugs":["lukas-kontexta-cz","lukashanak@kontexta.cz"]}}"""
        assertNull(SessionSwitch.notAllowed(golden, tab(), policy, ACC))
        assertNull(SessionSwitch.notAllowed(golden, tab(folder = "/home/lucas/kontexta"), policy, ACC), "the app's own folder matching")
        assertTrue(SessionSwitch.notAllowed(golden.copy(to = "hanakl@nekrachni.cz"), tab(), policy, ACC)!!.startsWith("notallowed"))
        assertTrue(SessionSwitch.notAllowed(golden.copy(to = "default"), tab(), policy, ACC)!!.startsWith("notallowed"))
        assertNull(SessionSwitch.notAllowed(golden.copy(to = "hanakl@nekrachni.cz"), tab(folder = "~/jine"), policy, ACC), "no policy = all")
        assertNull(SessionSwitch.notAllowed(golden, tab(), SessionSwitch.NO_POLICIES, ACC))
        assertEquals(SessionSwitch.POLICY_UNREADABLE, SessionSwitch.notAllowed(golden, tab(), "{\"~/kont", ACC))
        assertEquals(SessionSwitch.POLICY_UNREADABLE, SessionSwitch.notAllowed(golden, tab(), null, ACC))
        assertTrue(SessionSwitch.notAllowed(golden, tab(tmux = "claude-server-backendV2-yolo--DB-PROD"), policy, ACC)!!.contains("PROD"))
        assertTrue(SessionSwitch.notAllowed(golden, tab(model = ClaudeModel.LOCAL), policy, ACC)!!.contains("local"))
    }

    @Test fun theFinalAnswersAreOnlyTheListedOnes() {
        fun out(vararg l: String) = l.joinToString("\n") + "\n\n${StdinScript.MARK}0\n"
        assertEquals(SessionSwitch.SwitchRun.Ok, SessionSwitch.parseSwitch(out("CR_REPLY IDLE", "CR_SSWITCH RESPAWNED")))
        assertEquals(SessionSwitch.SwitchRun.Failed("nologin"), SessionSwitch.parseSwitch(out("CR_SSWITCH NOLOGIN")))
        assertEquals(SessionSwitch.SwitchRun.Failed("mismatch: mode pm:"), SessionSwitch.parseSwitch(out("CR_REPLY IDLE", "CR_SSWITCH MISMATCH mode pm:")))
        assertEquals(SessionSwitch.SwitchRun.Failed("typefail"), SessionSwitch.parseSwitch(out("CR_REPLY IDLE", "CR_SSWITCH TYPEFAIL")))
        assertEquals(SessionSwitch.SwitchRun.Refused("noclaude"), SessionSwitch.parseSwitch(out("CR_REPLY IDLE", "CR_SSWITCH NOCLAUDE")))
        // W3 (LOW-2): no pane at the count = nothing ran, given back — never unknown (no ok:null, nothing counted)
        assertEquals(SessionSwitch.SwitchRun.Refused("nopane"), SessionSwitch.parseSwitch(out("CR_REPLY IDLE", "CR_SSWITCH NOPANE")))
        // kontrakt `.running`: the second claim found `.taken` gone — nothing ran, no result
        assertEquals(SessionSwitch.SwitchRun.Refused(SessionSwitch.REVOKED), SessionSwitch.parseSwitch(out("CR_REPLY IDLE", "CR_SSWITCH REVOKED")))
        assertEquals(SessionSwitch.SwitchRun.Busy("PROMPT_CHANGED"), SessionSwitch.parseSwitch(out("CR_REPLY STALE")))
        assertEquals(SessionSwitch.SwitchRun.Busy("DRAFT_IN_INPUT"), SessionSwitch.parseSwitch(out("CR_REPLY DRAFT")))
        assertEquals(SessionSwitch.SwitchRun.Refused("no_hooks"), SessionSwitch.parseSwitch(out("CR_REPLY NOHOOKS")))
        assertEquals(SessionSwitch.SwitchRun.Unknown, SessionSwitch.parseSwitch(out("CR_REPLY IDLE")), "idle, then nothing: may have respawned")
        assertEquals(SessionSwitch.SwitchRun.Unknown, SessionSwitch.parseSwitch("CR_REPLY IDLE\nCR_SSWITCH RESPAWNED\n"), "no end marker")
        assertEquals(SessionSwitch.SwitchRun.Unknown, SessionSwitch.parseSwitch(null))
    }

    /**
     * Kontrakt „kódy chyb“: every `error` the app writes is `<code>` or `<code>: <detail>` with one of the seven codes —
     * the server takes `err.split(":", 1)[0].strip()`; the mismatch details are the five listed ones.
     */
    @Test fun everyErrorTheAppWritesStartsWithAContractCode() {
        assertEquals(setOf("nologin", "mismatch", "notallowed", "respawnfail", "typefail", "transcript", "unknown"), SessionSwitch.ERROR_CODES)
        fun out(t: String) = "CR_REPLY IDLE\nCR_SSWITCH $t\n\n${StdinScript.MARK}0\n"
        val written = mutableListOf<String>()
        for (t in listOf("NOLOGIN", "RESPAWNFAIL", "TYPEFAIL", "TRANSCRIPT", "MISMATCH mode pm:", "MISMATCH mode yolo", "MISMATCH model opus",
            "MISMATCH conversation", "MISMATCH panes", "MISMATCH flags")) {
            written += (SessionSwitch.parseSwitch(out(t)) as SessionSwitch.SwitchRun.Failed).why
        }
        val policy = """{"~/kontexta":{"allowedAccountSlugs":["hanakl@nekrachni.cz"]}}"""
        written += SessionSwitch.notAllowed(golden, tab(), policy, setOf("hanakl@nekrachni.cz"))!!
        written += SessionSwitch.notAllowed(golden, tab(tmux = "claude-server-x-yolo--deploy"), null, null)!!
        written += SessionSwitch.notAllowed(golden, tab(model = ClaudeModel.LOCAL), null, null)!!
        written += "unknown" // the ok:null result (SessionSwitchAgent)
        for (e in written) {
            val code = e.split(":", limit = 2)[0].trim()
            assertTrue(code in SessionSwitch.ERROR_CODES, e)
            assertTrue(e == code || e.startsWith("$code: "), "<code> or <code>: <detail>: $e")
        }
        assertEquals(
            listOf("mode pm:", "mode yolo", "model opus", "conversation", "panes", "flags"),
            written.filter { it.startsWith("mismatch: ") }.map { it.removePrefix("mismatch: ") },
        )
        // a token the contract does not know is never a final answer
        assertEquals(SessionSwitch.SwitchRun.Unknown, SessionSwitch.parseSwitch(out("MISMATCHED")))
    }

    @Test fun aStdinThatDidNotArriveWholeRanNothingAndGoesBack() {
        // StdinScript.EXEC prints only __CR_TRUNCATED__ (exit 97) when the end line did not arrive: the body never ran (A8)
        assertEquals(SessionSwitch.SwitchRun.Refused("truncated"), SessionSwitch.parseSwitch("${StdinScript.TRUNCATED}\n"))
        assertEquals(SessionSwitch.SwitchRun.Refused("truncated"), SessionSwitch.parseSwitch("Last login: x\n${StdinScript.TRUNCATED}\n"))
        // the marker inside a completed body's output is no truncation; a cut-off output is still unknown
        assertEquals(SessionSwitch.SwitchRun.Unknown, SessionSwitch.parseSwitch("CR_REPLY IDLE\n"))
        assertEquals(SessionSwitch.SwitchRun.Unknown, SessionSwitch.parseSwitch("x${StdinScript.TRUNCATED}\n"))
    }

    @Test fun aConversationIdIsAUuidAndNothingElse() {
        val r = fixture("request.json")
        for (bad in listOf("--dangerously-skip-permissions", "-573641f8-f3de-48dc-9a85-51df9bceeb9", "573641F8-F3DE-48DC-9A85-51DF9BCEEB9F",
            "573641f8f3de48dc9a8551df9bceeb9f", "573641f8-f3de-48dc-9a85-51df9bceeb9f0", "abcdefgh")) {
            assertNull(SessionSwitch.parseRequest(r.replace(golden.claudeSessionId!!, bad))!!.claudeSessionId, bad)
        }
        assertEquals(golden.claudeSessionId, SessionSwitch.parseRequest(r)!!.claudeSessionId)
    }

    @Test fun thePolicyFailsClosedOnAnythingNotWhollyReadable() {
        val ok = """{"~/kontexta":{"defaultAccountSlug":null,"allowedAccountSlugs":["lukas-kontexta-cz"]}}"""
        val have = setOf("lukas-kontexta-cz")
        assertNull(SessionSwitch.notAllowed(golden, tab(), ok, have))
        for (bad in listOf(
            "", "[]", "\"x\"", "null",
            """{"_note":"hand edited","~/kontexta":{"allowedAccountSlugs":["lukas-kontexta-cz"]}}""",
            """{"~/old":null,"~/kontexta":{"allowedAccountSlugs":["lukas-kontexta-cz"]}}""",
            """{"~/kontexta":{"allowedAccountSlugs":"lukas-kontexta-cz"}}""",
            """{"~/kontexta":{"allowedAccountSlugs":[1]}}""",
        )) assertEquals(SessionSwitch.POLICY_UNREADABLE, SessionSwitch.notAllowed(golden, tab(), bad, have), bad)
        // the folder's allowed accounts exist on the server no more: nothing is allowed, never everything
        assertEquals(SessionSwitch.POLICY_UNREADABLE, SessionSwitch.notAllowed(golden, tab(), ok, setOf("hanakl@nekrachni.cz")))
        assertEquals(SessionSwitch.POLICY_UNREADABLE, SessionSwitch.notAllowed(golden, tab(), ok, null))
        // `default` always exists; a folder without a rule and an empty rule are unrestricted
        val dflt = """{"~/kontexta":{"allowedAccountSlugs":["default","gone"]}}"""
        assertTrue(SessionSwitch.notAllowed(golden, tab(), dflt, emptySet())!!.startsWith("notallowed: "))
        assertNull(SessionSwitch.notAllowed(golden.copy(to = "default"), tab(), dflt, emptySet()))
        assertNull(SessionSwitch.notAllowed(golden, tab(folder = "~/jine"), ok, emptySet()))
        assertNull(SessionSwitch.notAllowed(golden, tab(), """{"~/kontexta":{}}""", emptySet()))
    }

    @Test fun theModeClassesNeverLetOneModeRunAsAnother() {
        assertEquals("yolo", SessionSwitch.modePatterns(ClaudeMode.YOLO))
        for (m in ClaudeMode.entries.filter { it != ClaudeMode.YOLO }) assertFalse("yolo" in SessionSwitch.modePatterns(m), m.name)
        assertNotNull(SessionSwitch.modePatterns(ClaudeMode.AUTO_ACCEPT).takeIf { "acceptEdits" in it })
    }
}
