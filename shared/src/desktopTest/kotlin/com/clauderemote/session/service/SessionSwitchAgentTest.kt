package com.clauderemote.session.service

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.testsupport.safeDeleteTree
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * F5f kontrakt A, client side ([SessionSwitchAgent]), against the REAL poll, claim, give-back and result commands in
 * bash with a temp HOME: the claim is a real `mv`, so two clients racing is the file system's answer. No tmux, no live
 * file; the switch itself is a function here ([SessionSwitchShellTest] runs it).
 */
class SessionSwitchAgentTest {
    private val home: File = Files.createTempDirectory("session-switch").toFile()
    private val dir = File(home, ".claude-remote/jarvis/session-switch").apply { mkdirs() }
    private val ledger = File(home, ".claude-remote/jarvis/ops/ledger.jsonl").apply { parentFile.mkdirs() }

    @AfterTest fun cleanUp() = safeDeleteTree(home)

    private fun sh(cmd: String): String {
        val p = ProcessBuilder("bash", "-c", cmd).apply {
            environment()["HOME"] = home.absolutePath
            environment().remove("TMUX"); environment().remove("TMUX_PANE")
            redirectErrorStream(true)
        }.start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return out
    }

    private val now get() = System.currentTimeMillis()

    private val TMUX = "claude-server-claude-remote-yolo--crd-b1b"
    private val SID = "573641f8-f3de-48dc-9a85-51df9bceeb9f"

    private fun id(n: Int = 1) = "sw-20261207T0702%02d-3f9a".format(n)

    private fun approve(ops: String, ev: String = "approved") =
        ledger.appendText("""{"at": $now, "ev": "$ev", "id": "$ops", "kind": "switch", "target": "$TMUX"}""" + "\n")

    private fun writeRequest(
        n: Int = 1, to: String = "lukas-kontexta-cz", at: Long = now, expires: Long = at + 600_000,
        tmux: String = TMUX, sid: String = SID, ops: String? = "x-20261207T070158-7c2$n", approved: Boolean = true,
    ) {
        if (approved && ops != null) approve(ops)
        if (approved && ops == null) approve(id(n), ev = "started")
        File(dir, "${id(n)}.json").writeText(
            """{"v":1,"id":"${id(n)}","at":$at,"expires":$expires,"tmux":"$tmux","claudeSessionId":"$sid","from":"default",""" +
                """"to":"$to","why":"limit","ops":${ops?.let { "\"$it\"" } ?: "null"}}""",
        )
    }

    private fun kind(cmd: String) = when {
        cmd == SessionSwitch.POLL -> "poll"
        cmd == SessionSwitch.probeCommand(TMUX) -> "probe"
        "__cr_claimed__" in cmd -> "claim"
        "__cr_returned__" in cmd -> "return"
        "__cr_ok__" in cmd -> "result"
        else -> "?"
    }

    private fun onAccount(slot: String?, conversation: String? = SID) =
        "__cr_proc__ ${slot?.let { "/home/u/.claude-remote/accounts/$it" } ?: "__DEFAULT__"} ${conversation ?: "-"}\n"

    private fun result(n: Int = 1) = File(dir, "${id(n)}.result.json").takeIf { it.exists() }?.readText()

    private inner class Client(
        val name: String,
        var tab: SessionSwitchTab? = SessionSwitchTab(
            "tab-$name", "srv", TMUX, null, SID, "claude-remote", ClaudeMode.YOLO, ClaudeModel.OPUS, home = home.absolutePath,
        ),
        var appBusy: String? = null,
        var serverRun: SessionSwitch.SwitchRun = SessionSwitch.SwitchRun.Ok,
        var alignAnswer: Boolean = true,
        var clockMs: Long? = null,
        /** What the process probe of [TMUX] answers (the server's stdout; null = no answer). */
        var probe: String? = null,
    ) {
        val switches = CopyOnWriteArrayList<String>()
        val applied = CopyOnWriteArrayList<String>()
        val aligned = CopyOnWriteArrayList<Pair<String, String>>()
        /** Every exec: (the command's first marker, periodic). */
        val execs = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val agent = SessionSwitchAgent(
            installId = { "inst-$name" },
            servers = { setOf("srv") },
            run = { _, cmd, periodic ->
                execs += kind(cmd) to periodic
                // the probe reads tmux and /proc: never in this test (no tmux here at all) — its answer is the case's
                if (cmd == SessionSwitch.probeCommand(TMUX)) probe else sh(cmd)
            },
            tabs = { listOfNotNull(tab) },
            appCheck = { appBusy },
            switchNow = { t, req -> switches += "${t.sessionId}>${req.to}"; serverRun },
            applyOk = { t, req -> applied += "${t.sessionId}>${req.to}" },
            align = { t, to -> aligned += t.sessionId to to; alignAnswer },
            clock = { clockMs ?: System.currentTimeMillis() },
        )
    }

    @Test fun theClaimingClientSwitchesAppliesAndWritesTheResult() = runBlocking {
        writeRequest()
        val c = Client("a")
        assertEquals(listOf<SessionSwitchOutcome>(SessionSwitchOutcome.Switched(id(), true, null)), c.agent.tick())
        assertEquals(listOf("tab-a>lukas-kontexta-cz"), c.applied.toList())
        assertFalse(File(dir, "${id()}.json").exists(), "claimed")
        assertTrue(File(dir, "${id()}.taken").exists())
        val r = result()!!
        assertTrue(""""tmux":"$TMUX"""" in r && """"to":"lukas-kontexta-cz"""" in r && """"by":"app:inst-a"""" in r && """"ok":true""" in r, r)
        assertEquals("rw-------", sh("stat -c %A '${File(dir, "${id()}.result.json")}'").trim().drop(1), "A1: files 600")
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".tmp") })
        assertEquals(1, c.agent.switchesToday)
    }

    @Test fun twoClientsAtOnceOnlyOneSwitches() = runBlocking {
        repeat(5) { round ->
            dir.listFiles()!!.forEach { it.delete() }
            writeRequest(n = round + 1)
            val a = Client("a"); val b = Client("b")
            val outs = listOf(a, b).map { c -> async(Dispatchers.IO) { c.agent.tick() } }.awaitAll().flatten()
            assertEquals(1, outs.count { it is SessionSwitchOutcome.Switched }, "round $round: $outs")
            assertEquals(1, outs.count { it is SessionSwitchOutcome.LostClaim }, "round $round: $outs")
            assertEquals(1, a.switches.size + b.switches.size)
        }
    }

    @Test fun aRequestForAnotherSessionIsAnotherClientsAndJarvisIsNeverTaken() = runBlocking {
        writeRequest(tmux = "claude-server-claude-remote-yolo--crd-b2")
        assertEquals(listOf<SessionSwitchOutcome>(SessionSwitchOutcome.NotHere(id())), Client("a").agent.tick())
        dir.listFiles()!!.forEach { it.delete() }
        writeRequest()
        for ((what, c) in listOf(
            "jarvis" to Client("j").apply { tab = tab!!.copy(jarvis = true) },
            "the user's own account switch is pending" to Client("p").apply { tab = tab!!.copy(userSwitchPending = true) },
            "closing" to Client("c").apply { tab = tab!!.copy(closing = true) },
            "rename not settled" to Client("r").apply { tab = tab!!.copy(renameUncertain = true) },
            "conversation mismatch" to Client("m").apply { tab = tab!!.copy(claudeSessionId = "11111111-2222-3333-4444-555555555555") },
        )) {
            assertEquals(listOf<SessionSwitchOutcome>(SessionSwitchOutcome.Skipped(id(), what)), c.agent.tick(), what)
            assertTrue(c.switches.isEmpty(), what)
            assertTrue(File(dir, "${id()}.json").exists(), "$what: never claimed")
            assertEquals(null, result(), what)
        }
    }

    @Test fun expiryIsTheServersClockAndTheShellChecksItToo() = runBlocking {
        writeRequest(at = now - 700_000, expires = now - 100_000)
        val sent = CopyOnWriteArrayList<String>()
        val a = SessionSwitchAgent(
            installId = { "a" }, servers = { setOf("srv") }, run = { _, cmd, _ -> sent += cmd; sh(cmd) },
            tabs = { listOf(Client("a").tab!!) }, appCheck = { null }, switchNow = { _, _ -> SessionSwitch.SwitchRun.Ok },
            applyOk = { _, _ -> }, align = { _, _ -> false },
        )
        assertEquals(listOf<SessionSwitchOutcome>(SessionSwitchOutcome.Expired(id())), a.tick())
        assertEquals(listOf(SessionSwitch.POLL), sent.toList(), "an expired request costs no claim exec (every device, every tick)")
        assertTrue(File(dir, "${id()}.json").exists())
        // the claim's own shell refuses it as well (the app's decision is not the only one)
        val req = SessionSwitch.parseRequest(File(dir, "${id()}.json").readText())!!
        assertEquals(SessionSwitch.Claim.Expired, SessionSwitch.parseClaim(sh(SessionSwitch.claimCommand(req))))
        assertTrue(File(dir, "${id()}.json").exists(), "not taken")
    }

    @Test fun anActionNotApprovedInTheLedgerIsNeverTaken() = runBlocking {
        writeRequest(approved = false)
        assertEquals(listOf<SessionSwitchOutcome>(SessionSwitchOutcome.Unapproved(id())), Client("a").agent.tick())
        approve("x-20261207T070158-7c21", ev = "proposed")
        assertEquals(listOf<SessionSwitchOutcome>(SessionSwitchOutcome.Unapproved(id())), Client("a").agent.tick(), "proposed is not approved")
        assertTrue(File(dir, "${id()}.json").exists())
        approve("x-20261207T070158-7c21", ev = "started")
        assertEquals(listOf<SessionSwitchOutcome>(SessionSwitchOutcome.Switched(id(), true, null)), Client("a").agent.tick())
        // without ops, the request's own id is the ledger's key
        writeRequest(n = 2, ops = null)
        assertEquals(listOf<SessionSwitchOutcome>(SessionSwitchOutcome.Switched(id(2), true, null)), Client("b").agent.tick())
    }

    @Test fun busyIsNoResultTheRequestGoesBackAndThisDeviceWaitsAMinute() = runBlocking {
        writeRequest()
        var t = now
        val c = Client("a", serverRun = SessionSwitch.SwitchRun.Busy("PROMPT_CHANGED"), clockMs = t)
        val o = c.agent.tick().single()
        assertEquals(SessionSwitchOutcome.GivenBack(id(), "busy: PROMPT_CHANGED", true), o)
        assertTrue(File(dir, "${id()}.json").exists(), "A3: back for another device or tick")
        assertFalse(File(dir, "${id()}.taken").exists())
        assertEquals(null, result(), "A3: busy writes no result")
        assertTrue(c.applied.isEmpty())
        // the same device leaves it alone for 60 s; another device may take it at once
        t += 30_000; c.clockMs = t
        assertEquals(listOf<SessionSwitchOutcome>(SessionSwitchOutcome.Skipped(id(), "given back < 60 s ago")), c.agent.tick())
        assertEquals(listOf<SessionSwitchOutcome>(SessionSwitchOutcome.Switched(id(), true, null)), Client("b").agent.tick())
    }

    @Test fun aRefusalBeforeTheRespawnGoesBackAndAnAppSideDialogToo() = runBlocking {
        writeRequest()
        val c = Client("a", serverRun = SessionSwitch.SwitchRun.Refused("noclaude"))
        assertEquals(SessionSwitchOutcome.GivenBack(id(), "noclaude", true), c.agent.tick().single())
        assertEquals(null, result())
        val d = Client("d", appBusy = "a dialog was announced")
        assertEquals(SessionSwitchOutcome.GivenBack(id(), "busy: a dialog was announced", true), d.agent.tick().single())
        assertTrue(d.switches.isEmpty(), "never the switch with a dialog announced")
    }

    @Test fun aFileChangedBetweenTheReadAndTheClaimIsGivenBackNotRun() = runBlocking {
        writeRequest(to = "lukas-kontexta-cz")
        val switched = CopyOnWriteArrayList<String>()
        val a = SessionSwitchAgent(
            installId = { "a" }, servers = { setOf("srv") },
            run = { _, cmd, _ ->
                // the server rewrote the request (another target) after this device read it
                if ("__cr_claimed__" in cmd) File(dir, "${id()}.json").writeText(File(dir, "${id()}.json").readText().replace("lukas-kontexta-cz", "hanakl@nekrachni.cz"))
                sh(cmd)
            },
            tabs = { listOf(Client("a").tab!!) }, appCheck = { null },
            switchNow = { _, r -> switched += r.to; SessionSwitch.SwitchRun.Ok }, applyOk = { _, _ -> }, align = { _, _ -> false },
        )
        assertEquals(SessionSwitchOutcome.GivenBack(id(), "taken content differs", true), a.tick().single())
        assertTrue(switched.isEmpty(), "never a switch to what was not decided on")
        assertEquals(null, result())
    }

    @Test fun aGiveBackAfterExpiryLeavesItTakenForJarvisD() = runBlocking {
        writeRequest(expires = now + 1_500)
        val c = Client("a", serverRun = SessionSwitch.SwitchRun.Refused("nocwd"))
        val before = c.agent // the claim happens before expiry; the give-back after it
        val switched = SessionSwitchAgent(
            installId = { "x" }, servers = { setOf("srv") }, run = { _, cmd, _ -> sh(cmd) }, tabs = { listOf(c.tab!!) },
            appCheck = { null },
            switchNow = { _, _ -> Thread.sleep(2_000); SessionSwitch.SwitchRun.Refused("nocwd") },
            applyOk = { _, _ -> }, align = { _, _ -> false },
        )
        assertEquals(SessionSwitchOutcome.GivenBack(id(), "nocwd", false), switched.tick().single())
        assertTrue(File(dir, "${id()}.taken").exists(), "expired: stays taken, jarvis-d decides from the process")
        assertFalse(File(dir, "${id()}.json").exists())
        assertEquals(null, result())
        assertTrue(before.switchesToday == 0)
    }

    @Test fun aFinalFailureWritesOkFalseAndNeverAppliesTheModel() = runBlocking {
        writeRequest()
        val c = Client("a", serverRun = SessionSwitch.SwitchRun.Failed("mismatch: mode pm:"))
        assertEquals(listOf<SessionSwitchOutcome>(SessionSwitchOutcome.Switched(id(), false, "mismatch: mode pm:")), c.agent.tick())
        assertTrue(c.applied.isEmpty(), "B6: the model (and the push) only after Ok")
        assertTrue(""""ok":false""" in result()!! && "mismatch" in result()!!)
        writeRequest(n = 2)
        val u = Client("u", serverRun = SessionSwitch.SwitchRun.Unknown)
        assertEquals(listOf<SessionSwitchOutcome>(SessionSwitchOutcome.Switched(id(2), null, "unknown")), u.agent.tick())
        assertTrue(u.applied.isEmpty())
        assertTrue(""""ok":null""" in result(2)!!)
    }

    @Test fun b3I7AndThePolicyAreFinalNotallowedWithoutAnySwitch() = runBlocking {
        writeRequest(tmux = "claude-server-backendV2-yolo--DB-PROD")
        val p = Client("p").apply { tab = tab!!.copy(tmux = "claude-server-backendV2-yolo--DB-PROD") }
        val o = p.agent.tick().single() as SessionSwitchOutcome.Switched
        assertEquals(false, o.ok)
        assertTrue(o.error!!.startsWith("notallowed"), o.error)
        assertTrue(p.switches.isEmpty())
        // the server's folder policy: the target is not among the allowed accounts of the tab's folder
        File(home, ".claude-remote/folder-policies.json").writeText(
            """{"~/claude-remote":{"defaultAccountSlug":null,"allowedAccountSlugs":["hanakl@nekrachni.cz"]}}""",
        )
        File(home, ".claude-remote/accounts/hanakl@nekrachni.cz").mkdirs()
        writeRequest(n = 2)
        val c = Client("c")
        val r = c.agent.tick().single() as SessionSwitchOutcome.Switched
        assertTrue(r.ok == false && r.error!!.contains("outside the folder policy"), "$r")
        assertTrue(c.switches.isEmpty())
        // a torn policy file is unknown, not "no policy": given back
        File(home, ".claude-remote/folder-policies.json").writeText("{\"~/claude-rem")
        writeRequest(n = 3)
        assertEquals(SessionSwitchOutcome.GivenBack(id(3), SessionSwitch.POLICY_UNREADABLE, true), Client("t").agent.tick().single())
    }

    @Test fun twentySwitchesADayPerDeviceThenItLeavesThemToOthers() = runBlocking {
        val c = Client("a")
        repeat(SessionSwitch.DAILY_MAX) { i ->
            writeRequest(n = i + 1)
            assertEquals(SessionSwitchOutcome.Switched(id(i + 1), true, null), c.agent.tick().single())
        }
        writeRequest(n = 21)
        assertEquals(SessionSwitchOutcome.Skipped(id(21), "20 switches today"), c.agent.tick().single())
        assertTrue(File(dir, "${id(21)}.json").exists())
    }

    private fun okResult(n: Int, to: String = "lukas-kontexta-cz") = File(dir, "${id(n)}.result.json").writeText(
        """{"id":"${id(n)}","tmux":"$TMUX","to":"$to","by":"app:other","at":$now,"ok":true,"error":null}""",
    )

    @Test fun b7AnotherDevicesOkAlignsThisTabOncePerNewerIdWhenTheProcessRunsThere() = runBlocking {
        okResult(5)
        val c = Client("b", probe = onAccount("lukas-kontexta-cz"))
        assertEquals(listOf<SessionSwitchOutcome>(SessionSwitchOutcome.Aligned("tab-b", "lukas-kontexta-cz")), c.agent.tick())
        assertTrue(c.agent.tick().isEmpty(), "once per id")
        assertEquals(1, c.aligned.size)
        assertEquals(1, c.execs.count { it.first == "probe" }, "a settled result costs no probe")
        // a failed result is no fact
        File(dir, "${id(6)}.result.json").writeText(
            """{"id":"${id(6)}","tmux":"$TMUX","to":"default","by":"app:other","at":$now,"ok":false,"error":"nologin"}""",
        )
        assertTrue(c.agent.tick().isEmpty())
        assertEquals(1, c.aligned.size)
        // the user moved it again after the result: the process runs another account — settled, the tab stays
        okResult(7, to = "hanakl@nekrachni.cz")
        assertTrue(c.agent.tick().isEmpty())
        assertEquals(1, c.aligned.size)
        assertTrue(c.agent.tick().isEmpty())
        assertEquals(2, c.execs.count { it.first == "probe" }, "decided once, not probed again: ${c.execs}")
    }

    /** A tab that already runs the result's account (this device switched it, or the user did) costs no probe. */
    @Test fun b7ATabAlreadyOnTheTargetIsSettledWithoutAProbe() = runBlocking {
        okResult(5)
        val c = Client("b", probe = onAccount("lukas-kontexta-cz"))
        c.tab = c.tab!!.copy(accountSlug = "lukas-kontexta-cz")
        repeat(3) { assertTrue(c.agent.tick().isEmpty()) }
        assertEquals(0, c.execs.count { it.first == "probe" }, "${c.execs}")
        assertTrue(c.aligned.isEmpty())
    }

    /** N39: the give-back says `returned` only when the request file is really back, never when `mv -n` kept it. */
    @Test fun aGiveBackSaysReturnedOnlyWhenTheFileIsBack() {
        val taken = File(dir, "${id()}.taken")
        val back = File(dir, "${id()}.json")
        taken.writeText("""{"id":"${id()}","expires":${now + 600_000}}""")
        assertEquals("__cr_returned__", sh(SessionSwitch.returnCommand(id())).trim())
        assertTrue(back.isFile && !taken.exists())
        // a request of the same id is there again (another client's give-back): mv -n moves nothing
        taken.writeText("""{"id":"${id()}","expires":${now + 600_000}}""")
        assertEquals("__cr_kept__", sh(SessionSwitch.returnCommand(id())).trim())
        assertTrue(taken.isFile, "still taken")
    }

    /**
     * Dodatek A1 (kod-app H1): the B7 probe runs from the periodic tick, so it is a periodic exec (POLL, no fresh
     * handshake); no answer (none, no claude in the pane) is retried with a growing pause and after three probes the
     * result is settled with the tab unchanged — never a probe every tick for 24 h.
     */
    @Test fun b7TheProbeIsPeriodicAndGivesUpAfterThreeUnansweredTries() = runBlocking {
        okResult(5)
        var t = now
        val c = Client("b", probe = "__cr_noclaude__\n", clockMs = t)
        repeat(3) { assertTrue(c.agent.tick().isEmpty()) } // 1st probe, then 2 ticks inside the pause
        assertEquals(1, c.execs.count { it.first == "probe" })
        t += SessionSwitchAgent.ALIGN_RETRY_MS; c.clockMs = t
        c.probe = "" // an answer that says nothing counts the same (no answer at all does not: W2 below)
        c.agent.tick()
        assertEquals(2, c.execs.count { it.first == "probe" })
        t += SessionSwitchAgent.ALIGN_RETRY_MS; c.clockMs = t
        c.agent.tick()
        assertEquals(2, c.execs.count { it.first == "probe" }, "the second pause is twice as long")
        t += SessionSwitchAgent.ALIGN_RETRY_MS; c.clockMs = t
        c.agent.tick()
        assertEquals(3, c.execs.count { it.first == "probe" })
        repeat(5) { t += 10 * SessionSwitchAgent.ALIGN_RETRY_MS; c.clockMs = t; c.agent.tick() }
        assertEquals(3, c.execs.count { it.first == "probe" }, "settled after ${SessionSwitchAgent.ALIGN_TRIES}: ${c.execs}")
        assertTrue(c.aligned.isEmpty(), "the tab never moved on a guess")
        assertTrue(c.execs.filter { it.first == "probe" || it.first == "poll" }.all { it.second }, "probe and poll are periodic: ${c.execs}")
        // a newer result of the same session is a new fact: probed again
        okResult(6)
        c.probe = onAccount("lukas-kontexta-cz")
        assertEquals(listOf<SessionSwitchOutcome>(SessionSwitchOutcome.Aligned("tab-b", "lukas-kontexta-cz")), c.agent.tick())
    }

    /**
     * W2 (ověření LOW-1): a probe skipped for want of a POLL permit (`run` null) is no try — three skips in a row never
     * settle a result the process would confirm; the next answered probe aligns the tab.
     */
    @Test fun w2AProbeSkippedForWantOfAPermitIsNoTry() = runBlocking {
        okResult(5)
        var t = now
        val c = Client("b", probe = null, clockMs = t)
        repeat(6) { assertTrue(c.agent.tick().isEmpty()); t += 4 * 60_000; c.clockMs = t }
        assertEquals(6, c.execs.count { it.first == "probe" }, "asked every tick, never settled by skips: ${c.execs}")
        c.probe = onAccount("lukas-kontexta-cz")
        assertEquals(listOf<SessionSwitchOutcome>(SessionSwitchOutcome.Aligned("tab-b", "lukas-kontexta-cz")), c.agent.tick())
    }

    /** W2: but never forever — 30 min after the first wanted probe without any answer the result is settled, the tab stays. */
    @Test fun w2ThirtyMinutesWithoutAnyAnswerSettleTheResult() = runBlocking {
        okResult(5)
        val t0 = now
        var t = t0
        val c = Client("b", probe = null, clockMs = t)
        while (t - t0 < SessionSwitchAgent.ALIGN_GIVE_UP_MS) { c.agent.tick(); t += 4 * 60_000; c.clockMs = t }
        val asked = c.execs.count { it.first == "probe" }
        assertEquals(8, asked, "0, 4, …, 28 min: ${c.execs}")
        c.probe = onAccount("lukas-kontexta-cz")
        repeat(3) { assertTrue(c.agent.tick().isEmpty()); t += 4 * 60_000; c.clockMs = t }
        assertEquals(asked, c.execs.count { it.first == "probe" }, "settled at 30 min: no probe after it")
        assertTrue(c.aligned.isEmpty())
        // the 30 min count from the FIRST wanted probe, not from the last answered one: two answers without the
        // process (0, +1 min), then no answer — at +30.5 min it is settled
        okResult(6)
        val t1 = t
        c.probe = "__cr_noclaude__\n"; c.agent.tick()
        t = t1 + SessionSwitchAgent.ALIGN_RETRY_MS; c.clockMs = t; c.agent.tick()
        c.probe = null
        t = t1 + 3 * 60_000; c.clockMs = t; c.agent.tick()
        val before = c.execs.count { it.first == "probe" }
        assertEquals(asked + 3, before)
        t = t1 + SessionSwitchAgent.ALIGN_GIVE_UP_MS + 30_000; c.clockMs = t; c.agent.tick()
        assertEquals(before, c.execs.count { it.first == "probe" }, "settled 30 min after the first probe: ${c.execs}")
    }

    /**
     * Kolo 4 H1 (ověření 2 M10, M11, M14): the bound is exactly [SessionSwitchAgent.ALIGN_GIVE_UP_MS] — still probed at
     * 29 min and 1 ms before 30, settled AT 30 min — and the result is settled once: one log line, never one per tick.
     */
    @Test fun w2TheThirtyMinuteBoundIsExactAndSettledOnce() = runBlocking {
        val lines = CopyOnWriteArrayList<String>()
        val saved = com.clauderemote.util.FileLogger.platformLog
        com.clauderemote.util.FileLogger.platformLog = { _, _, m, _ -> if ("within" in m) lines += m }
        try {
            okResult(5)
            val t0 = now
            val c = Client("b", probe = null, clockMs = t0)
            fun probes() = c.execs.count { it.first == "probe" }
            assertTrue(c.agent.tick().isEmpty())
            assertEquals(1, probes(), "the first wanted probe: ${c.execs}")
            c.clockMs = t0 + 29 * 60_000; c.agent.tick()
            assertEquals(2, probes(), "29 min: still asked")
            c.clockMs = t0 + SessionSwitchAgent.ALIGN_GIVE_UP_MS - 1; c.agent.tick()
            assertEquals(3, probes(), "1 ms before 30 min: still asked")
            c.clockMs = t0 + SessionSwitchAgent.ALIGN_GIVE_UP_MS
            assertTrue(c.agent.tick().isEmpty())
            assertEquals(3, probes(), "at 30 min exactly: settled, no probe")
            assertEquals(1, lines.size, "settled with one line: $lines")
            assertTrue("${id(5)}: $TMUX not read on lukas-kontexta-cz within 30 min" in lines.single(), lines.single())
            // the process now runs there: a settled result is never probed or logged again
            c.probe = onAccount("lukas-kontexta-cz")
            for (m in 31..40) { c.clockMs = t0 + m * 60_000L; assertTrue(c.agent.tick().isEmpty()) }
            assertEquals(3, probes(), "${c.execs}")
            assertEquals(1, lines.size, "logged once, not every tick: $lines")
            assertTrue(c.aligned.isEmpty())
        } finally {
            com.clauderemote.util.FileLogger.platformLog = saved
        }
    }

    /**
     * Kontrakt `.running` (ověření adv 1): the switch found its `.taken` gone (jarvis-d decided the request) — nothing
     * ran: no result, nothing counted, nothing applied, and never put back as a request.
     */
    @Test fun aRevokedClaimWritesNoResultAndCountsNothing() = runBlocking {
        writeRequest()
        val applied = CopyOnWriteArrayList<String>()
        val a = SessionSwitchAgent(
            installId = { "a" }, servers = { setOf("srv") }, run = { _, cmd, _ -> sh(cmd) }, tabs = { listOf(Client("a").tab!!) },
            appCheck = { null },
            switchNow = { _, _ -> File(dir, "${id()}.taken").delete(); SessionSwitch.SwitchRun.Refused(SessionSwitch.REVOKED) },
            applyOk = { _, r -> applied += r.id }, align = { _, _ -> false },
        )
        assertEquals(SessionSwitchOutcome.GivenBack(id(), SessionSwitch.REVOKED, false), a.tick().single())
        assertEquals(null, result())
        assertEquals(0, a.switchesToday)
        assertTrue(applied.isEmpty())
        assertFalse(File(dir, "${id()}.json").exists(), "jarvis-d decided it: never a request again")
    }

    /**
     * Dodatek A6 (adv M4, p10): device B read at T and saw nothing; device A writes ok:true at T+5 s; B pushes at T+20 s.
     * The push reads first — one poll — and B's tab follows before the manifest goes out.
     */
    @Test fun p10APushTwentySecondsAfterARead() = runBlocking {
        var t = now
        val b = Client("b", probe = onAccount("lukas-kontexta-cz"), clockMs = t)
        assertTrue(b.agent.tick().isEmpty(), "T: nothing there yet")
        t += 5_000; b.clockMs = t
        okResult(5) // device A's switch lands
        t += 15_000; b.clockMs = t
        b.agent.confirmBeforePush("srv")
        assertEquals(listOf("tab-b" to "lukas-kontexta-cz"), b.aligned.toList(), "aligned before the push")
        assertEquals(2, b.execs.count { it.first == "poll" }, "the push read once")
        b.agent.confirmBeforePush("srv")
        assertEquals(3, b.execs.count { it.first == "poll" }, "every push reads once, no more")
        assertEquals(1, b.execs.count { it.first == "probe" })
        assertTrue(b.execs.none { it.first == "claim" }, "a push never claims")
    }

    @Test fun beforeAPushTheResultsAreReadAndARequestIsNeverClaimed() = runBlocking {
        writeRequest()
        val a = Client("a")
        a.agent.confirmBeforePush("srv")
        assertEquals(listOf("poll" to true), a.execs.toList())
        assertTrue(File(dir, "${id()}.json").exists(), "a push never claims")
        a.agent.confirmBeforePush("other-server")
        assertEquals(1, a.execs.size, "no tab there: nothing to check")
    }

    /** Dodatek A9 (kod-app L3): after an unknown run one probe; on the target with this conversation the tab follows. */
    @Test fun anUnknownRunTheProcessConfirmsIsAppliedAndTheResultStaysNull() = runBlocking {
        writeRequest()
        val c = Client("a", serverRun = SessionSwitch.SwitchRun.Unknown, probe = onAccount("lukas-kontexta-cz"))
        assertEquals(listOf<SessionSwitchOutcome>(SessionSwitchOutcome.Switched(id(), null, "unknown")), c.agent.tick())
        assertEquals(listOf("tab-a>lukas-kontexta-cz"), c.applied.toList())
        assertTrue(""""ok":null""" in result()!!, "the result is not rewritten")
        assertEquals(listOf("probe" to true), c.execs.filter { it.first == "probe" })
        // and other devices' results of this switch are not probed by this device again
        okResult(1)
        assertTrue(c.agent.tick().isEmpty())
        assertEquals(1, c.execs.count { it.first == "probe" })
        // still on the old account, another conversation, or no answer: nothing applied
        File(dir, "${id()}.result.json").delete()
        for ((n, answer) in listOf(2 to onAccount(null), 3 to onAccount("lukas-kontexta-cz", "11111111-2222-3333-4444-555555555555"), 4 to null, 5 to onAccount("lukas-kontexta-cz", null))) {
            writeRequest(n = n)
            val u = Client("u$n", serverRun = SessionSwitch.SwitchRun.Unknown, probe = answer)
            assertEquals(listOf<SessionSwitchOutcome>(SessionSwitchOutcome.Switched(id(n), null, "unknown")), u.agent.tick())
            assertTrue(u.applied.isEmpty(), "$answer")
        }
    }

    /** A13: the request's `why` is the server's text — no control character reaches the log (a forged log line). */
    @Test fun theReasonIsLoggedWithoutControlCharacters() = runBlocking {
        val lines = CopyOnWriteArrayList<String>()
        val saved = com.clauderemote.util.FileLogger.platformLog
        com.clauderemote.util.FileLogger.platformLog = { _, _, m, _ -> if ("moving" in m) lines += m }
        try {
            writeRequest()
            val f = File(dir, "${id()}.json")
            f.writeText(f.readText().replace("\"why\":\"limit\"", "\"why\":\"limit\\n12:00:00.000 D/SessionSwitch: forged\\u0007\""))
            assertEquals(SessionSwitchOutcome.Switched(id(), true, null), Client("a").agent.tick().single())
            assertEquals(1, lines.size, "$lines")
            assertTrue(lines.single().none { it.isISOControl() }, lines.single())
            assertTrue("forged" in lines.single())
        } finally {
            com.clauderemote.util.FileLogger.platformLog = saved
        }
    }

    /** N23: the daily cap is per UTC day — the next day this device takes requests again. */
    @Test fun theDailyCapEndsAtMidnight() = runBlocking {
        val day = 86_400_000L
        var t = (now / day) * day + day - 60_000 // a minute before midnight UTC
        val c = Client("a", clockMs = t)
        repeat(SessionSwitch.DAILY_MAX) { i ->
            writeRequest(n = i + 1)
            assertEquals(SessionSwitchOutcome.Switched(id(i + 1), true, null), c.agent.tick().single())
        }
        writeRequest(n = 21)
        assertEquals(SessionSwitchOutcome.Skipped(id(21), "20 switches today"), c.agent.tick().single())
        t += 120_000; c.clockMs = t
        assertEquals(0, c.agent.switchesToday)
        assertEquals(SessionSwitchOutcome.Switched(id(21), true, null), c.agent.tick().single())
        assertEquals(1, c.agent.switchesToday)
    }

    /** A10 (kod-app L5, adv L2): the policy as the claim shell reads it — anything not wholly readable gives back. */
    @Test fun aPolicyFileThatIsNotWhollyReadableGivesTheRequestBack() = runBlocking {
        val pf = File(home, ".claude-remote/folder-policies.json")
        var n = 0
        for ((what, content) in listOf(
            "empty" to "",
            "a value that is not an object" to """{"_note":"x","~/claude-remote":{"allowedAccountSlugs":["lukas-kontexta-cz"]}}""",
            "another shape" to """{"~/claude-remote":{"allowedAccountSlugs":"lukas-kontexta-cz"}}""",
            "no allowed account exists" to """{"~/claude-remote":{"allowedAccountSlugs":["lukas-kontexta-cz"]}}""",
        )) {
            n++
            dir.listFiles()!!.forEach { it.delete() } // the request given back before stays: one at a time here
            pf.writeText(content)
            writeRequest(n = n)
            val c = Client("c$n")
            assertEquals(SessionSwitchOutcome.GivenBack(id(n), SessionSwitch.POLICY_UNREADABLE, true), c.agent.tick().single(), what)
            assertTrue(c.switches.isEmpty(), what)
        }
        // unreadable (mode 000)
        dir.listFiles()!!.forEach { it.delete() }
        pf.writeText("{}"); pf.setReadable(false, false)
        writeRequest(n = 9)
        assertEquals(SessionSwitchOutcome.GivenBack(id(9), SessionSwitch.POLICY_UNREADABLE, true), Client("r").agent.tick().single(), "mode 000")
        pf.setReadable(true, true)
        // the account dir exists: the same rule allows the target; no file at all = no policy
        File(home, ".claude-remote/accounts/lukas-kontexta-cz").mkdirs()
        dir.listFiles()!!.forEach { it.delete() }
        writeRequest(n = 10)
        assertEquals(SessionSwitchOutcome.Switched(id(10), true, null), Client("ok").agent.tick().single())
        pf.delete()
        writeRequest(n = 11)
        assertEquals(SessionSwitchOutcome.Switched(id(11), true, null), Client("none").agent.tick().single())
    }
}
