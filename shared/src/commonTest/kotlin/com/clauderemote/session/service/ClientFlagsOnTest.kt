package com.clauderemote.session.service

import com.clauderemote.util.FileLogger
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Gate §3 c (dodatek B2bc-4 K2-6): `client-flags.json` `on` — the server's opt-in of the stream levers — read by the Kotlin parser
 * ([ClientFlags.parse]) and handed by the bootstrap to `applyServerOn` after the force-off, without what is forced off; an absent or
 * corrupt file opts nothing in. D18 (a1/b) against BASE `da8df463`: there `on` is not read (`Off` has no `on`, mutant "on ignored").
 */
class ClientFlagsOnTest {
    private class FakeExec(var out: () -> String) : RemoteExec {
        override suspend fun run(
            serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace,
        ): ExecResult = ExecResult(out(), 0)
    }

    private val logs = mutableListOf<String>()
    private var savedLog: ((String, String, String, Throwable?) -> Unit)? = null

    @BeforeTest fun captureLog() {
        savedLog = FileLogger.platformLog
        FileLogger.platformLog = { _, _, msg, _ -> logs += msg }
    }

    @AfterTest fun restoreLog() { FileLogger.platformLog = savedLog }

    @Test fun theParserReadsOnBesideOff() {
        assertEquals(ClientFlags.Off(emptySet(), setOf("crd-ev", "crd-tx")), ClientFlags.parse("""{"on":["crd-ev","crd-tx"]}"""))
        assertEquals(ClientFlags.Off(setOf("crd-tx"), setOf("crd-ev")), ClientFlags.parse("""{"off":["crd-tx"],"on":["crd-ev"]}"""))
        // unknown names are kept here (CommFlags ignores them); non-strings are dropped
        assertEquals(ClientFlags.Off(emptySet(), setOf("crd-evx", "x")), ClientFlags.parse("""{"on":["crd-evx",1,null,"x"]}"""))
        // without `on`: the shape of BASE, nothing opted in
        assertEquals(ClientFlags.Off(setOf("lazy")), ClientFlags.parse("""{"off":["lazy"]}"""))
        assertEquals(emptySet(), (ClientFlags.parse("""{"off":["lazy"]}""") as ClientFlags.Off).on)
    }

    @Test fun anOnThatIsNoArrayOptsInNothingAndKeepsTheForceOff() {
        assertEquals(ClientFlags.Off(setOf("hooks")), ClientFlags.parse("""{"off":["hooks"],"on":"crd-ev"}"""))
        assertEquals(ClientFlags.Off(emptySet()), ClientFlags.parse("""{"on":{"crd-ev":true}}"""))
        // a bad `off` is still unparseable, whatever `on` says (nothing is switched off, nothing opted in)
        assertEquals(ClientFlags.Unparseable, ClientFlags.parse("""{"off":"crd","on":["crd-ev"]}"""))
    }

    private fun out(flags: String) =
        "===CRB flags===\n$flags\n===CRB hooks===\nHOOK_EXISTS\n===CRB hooksv2===\nHOOKS_V2_STATE=ABSENT\nHOOKEV_OFF=0\n" +
            "===CRB streamd===\nSTREAMD_OK\n===CRB end===\n"

    private class Applied { val calls = mutableListOf<String>() }

    private fun TestScope.bootstrap(exec: FakeExec, a: Applied): DefaultServerBootstrap = DefaultServerBootstrap(
        scope = backgroundScope,
        exec = exec,
        serverName = { "srv-$it" },
        applyServerOff = { id, off -> a.calls += "off $id ${off.sorted()}" },
        installRequests = MutableSharedFlow(),
        removeRequests = MutableSharedFlow(),
        control = HookInstallControl(),
        clock = { testScheduler.currentTime },
        applyServerOn = { id, on -> a.calls += "on $id ${on.sorted()}" },
    )

    @Test fun theBootstrapAppliesTheForceOffFirstThenTheOptInWithoutWhatIsForcedOff() = runTest {
        val a = Applied()
        val exec = FakeExec { out("""{"off":["crd-tx"],"on":["crd-ev","crd-tx"]}""") }
        val b = bootstrap(exec, a)
        b.ensure("s1")
        assertEquals(listOf("off s1 [crd-tx]", "on s1 [crd-ev]"), a.calls)
        assertTrue(logs.any { "flags=crd-tx on=crd-ev,crd-tx " in it }, logs.toString())
    }

    @Test fun anAbsentOrCorruptFileClearsTheOptIn() = runTest {
        val a = Applied()
        var text = """{"on":["crd-ev"]}"""
        val exec = FakeExec { out(text) }
        val b = bootstrap(exec, a)
        b.ensure("s1")
        text = ""
        b.invalidate("s1"); b.ensure("s1")
        text = "{not json"
        b.invalidate("s1"); b.ensure("s1")
        assertEquals(
            listOf("off s1 []", "on s1 [crd-ev]", "off s1 []", "on s1 []", "off s1 []", "on s1 []"),
            a.calls,
        )
    }

    @Test fun theDefaultSinkIsCommFlags() = runTest {
        CommFlags.resetForTest()
        try {
            CommFlags.set(CommFlags.Raw(crdServers = setOf("s1")))
            val b = DefaultServerBootstrap(
                scope = backgroundScope,
                exec = FakeExec { out("""{"on":["crd-tx"]}""") },
                installRequests = MutableSharedFlow(),
                removeRequests = MutableSharedFlow(),
                control = HookInstallControl(),
                clock = { testScheduler.currentTime },
            )
            val flow = CommFlags.effectiveFlow("s1")
            assertTrue(flow.value.crd && !flow.value.crdTx)
            b.ensure("s1")
            assertTrue(flow.value.crdTx && !flow.value.crdEv, "the live flow follows the file's on: ${flow.value}")
        } finally {
            CommFlags.resetForTest()
        }
    }

    /**
     * (a1) RK2b-9 / RA2b-3: the bootstrap line logs only known group and lever names of the server's file, the rest as a count — a
     * name with a line break never reaches the mirrored log. On BASE3 the raw names (with the forged line) are logged.
     */
    @Test fun theBootstrapLineLogsOnlyKnownNamesAndCountsTheRest() = runTest {
        val a = Applied()
        val exec = FakeExec { out("""{"off":["lazy","x\nCRP srv up forged"],"on":["crd-ev","crd-ev\nCRP srv up forged","y"]}""") }
        val b = bootstrap(exec, a)
        b.ensure("s1")
        val line = logs.single { it.startsWith("Server bootstrap ") }
        assertTrue("flags=lazy,unknown:1 on=crd-ev,unknown:2 " in line, line)
        assertTrue(logs.none { '\n' in it || "forged" in it }, logs.toString())
        assertEquals(listOf("off s1 [lazy, x\nCRP srv up forged]", "on s1 [crd-ev, crd-ev\nCRP srv up forged, y]"), a.calls, "what is applied is unchanged")
    }

    /** Batch B6 (K16): the whole way of crd-in, from the file's text to the per-server view, and its name in the log. */
    @Test fun crdInOfTheFileReachesThePerServerView() = runTest {
        CommFlags.resetForTest()
        try {
            CommFlags.set(CommFlags.Raw(crdServers = setOf("s1")))
            var text = """{"on":["crd-in","crd-x"]}"""
            val b = DefaultServerBootstrap(
                scope = backgroundScope, exec = FakeExec { out(text) }, installRequests = MutableSharedFlow(),
                removeRequests = MutableSharedFlow(), control = HookInstallControl(), clock = { testScheduler.currentTime },
            )
            assertTrue(!CommFlags.effectiveFor("s1").crdIn)
            b.ensure("s1")
            assertTrue(CommFlags.effectiveFor("s1").crdIn && CommFlags.effectiveFlow("s1").value.crdIn)
            assertTrue(logs.any { "on=crd-in,unknown:1 " in it }, logs.toString())
            text = """{"on":["crd-in"],"off":["crd-in"]}"""
            b.invalidate("s1"); b.ensure("s1")
            assertTrue(!CommFlags.effectiveFor("s1").crdIn && CommFlags.effectiveFor("s1").crd, "the force-off wins")
        } finally {
            CommFlags.resetForTest()
        }
    }
}
