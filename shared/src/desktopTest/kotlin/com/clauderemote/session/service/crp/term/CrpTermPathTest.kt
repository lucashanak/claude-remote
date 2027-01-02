package com.clauderemote.session.service.crp.term

import com.clauderemote.session.service.LinkState
import com.clauderemote.session.service.crp.input.InOutcome
import com.clauderemote.session.service.crp.conn.CrpLink
import com.clauderemote.session.service.crp.conn.CrpPipe
import com.clauderemote.session.service.crp.conn.CrpState
import com.clauderemote.session.service.crp.conn.CrpStreamEnd
import com.clauderemote.session.service.crp.conn.CrpWriter
import com.clauderemote.session.service.crp.input.InputFence
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.session.service.term.TermNotice
import com.clauderemote.session.service.term.TermPhase
import com.clauderemote.util.Stopwatch
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What the terminals make of the end of a direct connection, and the input that may still be written behind any end ([InputFence]). */
class CrpTermPathTest {
    @BeforeTest fun fresh() = CrpProcessState.resetForTest()
    @AfterTest fun clean() = CrpProcessState.resetForTest()

    private val sid = "claude-server-a"
    private val key = 5_000L + InputFence.KEY_WRITE_MS

    private fun term(direct: Boolean = false, body: suspend TestScope.(CrpTermRig) -> Unit) = runTest {
        InputFence.clock = Stopwatch({ testScheduler.currentTime }, { testScheduler.currentTime })
        body(CrpTermRig(this, direct).up())
    }

    private fun CrpTermRig.left() = InputFence.leftMs(server, sid)

    // ---- the direct path ----

    /** Over SSH the fifth loss puts the terminals on SSH ones for half an hour. */
    @Test fun lossesOfTheDirectPathNeverPutTheTerminalsOnSsh() = term(direct = true) { r ->
        val t = r.term().live()
        repeat(12) {
            r.conn.eof(); r.run()
            assertEquals(TermPhase.HEALING, t.phase, "loss $it")
            assertEquals(emptyList(), t.sink.ended, "loss $it")
            r.pass(600)
            assertTrue(r.welcome(), "loss $it")
            t.attached(); t.out("$ ", painted = true)
            assertEquals(TermPhase.LIVE, t.phase, "loss $it")
            r.pass(11_000)
        }
        assertFalse(CrpProcessState.termOff(r.server, r.time))
        assertFalse(CrpProcessState.streamsOff(r.server))
        assertEquals(0, CrpProcessState.policy(r.server).strikes(r.time))
    }

    /** We end the connection ourselves, over SSH too: another name, or the way to the direct path. The fifth loss would count. */
    @Test fun aConnectionWeEndOurselvesIsNoLoss() {
        val ends = mapOf<String, (CrpTermRig, Int) -> Unit>(
            "renamed" to { r, n -> r.layer.connection(r.server)!!.renamed("d-$n") }, "moved" to { r, _ -> r.layer.connection(r.server)!!.moved { true } },
        )
        for ((what, end) in ends) {
            CrpProcessState.resetForTest()
            term { r ->
                val t = r.term().live()
                repeat(8) {
                    end(r, it); r.pass(600)
                    assertTrue(r.welcome(), "$what $it")
                    t.attached(); t.out("$ ", painted = true)
                    assertEquals(TermPhase.LIVE, t.phase, "$what $it")
                    r.pass(11_000)
                }
                assertEquals(emptyList(), t.sink.ended, what)
                assertFalse(CrpProcessState.termOff(r.server, r.time), what)
            }
        }
    }

    /** The word to move comes from beside the connection: by then it may run directly already. */
    @Test fun theWordToMoveLeavesADirectConnectionAlone() = term(direct = true) { r ->
        val t = r.term().live()
        r.layer.connection(r.server)!!.moved { true }
        r.pass(600)
        assertEquals(TermPhase.LIVE, t.phase)
        assertFalse(r.welcome())
    }

    /** Silence there says nothing of SSH: three of them would else bring the slow ping back for both. */
    @Test fun silenceOfTheDirectPathLeavesTheQuickPing() = term(direct = true) { r ->
        val t = r.term().live()
        repeat(4) {
            r.alive = false
            r.pass(20_000)
            assertEquals(TermPhase.HEALING, t.phase, "silence $it")
            r.alive = true
            r.pass(1_000)
            if (r.welcome()) { t.attached(); t.out("$ ", painted = true) }
        }
        assertFalse(CrpProcessState.policy(r.server).termPingSlow(r.time))
    }

    /** No SSH either: today's state of a lost connection, the key is told as lost and never sent later. */
    @Test fun withoutSshTheTabHealsAndItsKeysAreRefusedAloud() = term(direct = true) { r ->
        val t = r.term().live()
        r.transport.value = LinkState.Down; r.conn.eof(); r.run()
        assertEquals(TermPhase.HEALING, t.phase)
        t.link.text("yes\r")
        r.pass(2_100)
        assertEquals(1, t.notices.count { it is TermNotice.NotSent }, "${t.notices}")
        r.pass(120_000)
        assertEquals(TermPhase.HEALING, t.phase)
        assertEquals(emptyList(), t.sink.ended)
        r.transport.value = LinkState.Up("test"); r.pass(1_000)
        assertTrue(r.welcome())
        assertEquals("SUB", r.types())
    }

    // ---- input behind an end ----

    @Test fun anAnsweredKeyLeavesNothingToWaitFor() = term { r ->
        val t = r.term().live()
        assertEquals(0, r.left())
        t.link.text("a"); r.take()
        assertEquals(key, r.left())
        t.ack(1, 1)
        assertEquals(0, r.left())
        t.link.text("b"); r.take()
        t.ack(2, 2, "refused", "E_TERM_PANE")
        assertEquals(0, r.left())
    }

    @Test fun anUnknownAnswerIsWaitedFor() = term { r ->
        val t = r.term().live()
        t.link.text("a"); r.take()
        t.ack(1, 1, "unknown", "E_TIMEOUT")
        assertEquals(key, r.left())
    }

    /** Every way the terminal ends, with a key on its way and without one. */
    @Test fun aKeyWithoutAnAnswerIsWaitedForWhateverEndedTheTerminal() {
        val ends = mapOf<String, (CrpTermRig, CrpTermRig.Term) -> Unit>(
            "crd off" to { r, _ -> r.flag.value = r.flags(crd = false); r.run() },
            "terminals off" to { r, _ -> r.flag.value = r.flags(term = false); r.run() },
            "off by the daemon" to { r, _ -> CrpProcessState.markOff(r.server, "off"); r.conn.eof(); r.run() },
            "flaps" to { r, _ -> repeat(4) { CrpProcessState.termLoss(r.server, r.time) }; r.conn.eof(); r.run() },
            "end of the terminal" to { r, t -> t.state("ended", "E_NO_SESSION"); r.run() },
            "tab closed" to { r, t -> t.link.close(); r.run() },
            "connection lost" to { r, _ -> r.conn.eof(); r.run() },
        )
        for ((what, end) in ends) for (typed in listOf(true, false)) {
            CrpProcessState.resetForTest()
            term { r ->
                val t = r.term().live()
                if (typed) { t.link.text("a"); r.take() }
                end(r, t)
                assertEquals(if (typed) key else 0, r.left(), "$what typed=$typed")
                val waited = async { InputFence.await(r.server, sid); r.time }
                val t0 = r.time
                r.pass(key + 1_000)
                assertTrue(waited.isCompleted, what)
                assertEquals(if (typed) key else 0, waited.await() - t0, "$what typed=$typed")
            }
        }
    }

    @Test fun otherSessionsAndServersDoNotWait() = term { r ->
        val t = r.term().live()
        t.link.text("a"); r.take()
        assertEquals(0, InputFence.leftMs(r.server, "claude-server-b"))
        assertEquals(0, InputFence.leftMs("srv-2", sid))
        val dev = r.layer.connection(r.server)!!.link()!!.dev
        assertEquals(0, InputFence.leftOfOthersMs(r.server, dev))
        assertEquals(key, InputFence.leftOfOthersMs(r.server, "another"))
    }

    @Test fun anAnswerDuringTheWaitEndsIt() = term { r ->
        val t = r.term().live()
        t.link.text("a"); r.take()
        val waited = async { InputFence.await(r.server, sid) }
        r.pass(2_000)
        assertFalse(waited.isCompleted)
        t.ack(1, 1); r.run()
        assertTrue(waited.isCompleted)
    }

    /** The mouse and the replies of the emulator are input as well: an answer behind the end of the terminal ends the wait for them too. */
    @Test fun anAnswerBehindTheEndOfTheTerminalEndsTheWait() {
        val input = mapOf<String, (CrpTermRig.Term) -> Unit>(
            "key" to { it.link.text("a") }, "click" to { it.link.bytes("\u001b[<0;5;5M".toByteArray()) }, "reply" to { it.link.reply("\u001b[0n".toByteArray()) },
        )
        for ((what, type) in input) for (st in listOf("applied", "refused", "unknown", null)) for (closed in listOf(true, false)) {
            CrpProcessState.resetForTest()
            term { r ->
                val t = r.term().live()
                type(t); r.take()
                if (closed) t.link.close() else r.flag.value = r.flags(term = false)
                r.pass(1)
                assertEquals(key - 1, r.left(), "$what $closed")
                if (st != null) t.ack(1, 1, st, if (st == "applied") null else "E_TERM_WRITE")
                r.run()
                assertEquals(if (st == "applied" || st == "refused") 0 else key - 1, r.left(), "$what $st $closed")
                r.pass(key)
                assertEquals(0, r.left(), "$what $st $closed")
                assertTrue((t.link as CrpTermLink).gone, "$what $st $closed: nobody holds an ended terminal for good")
                if (what != "key") assertTrue(t.notices.none { it is TermNotice.Uncertain || it is TermNotice.NotSent }, "$what $st: ${t.notices}")
            }
        }
    }

    /** A click and a key: the answer to the first alone leaves the wait for the other. */
    @Test fun oneAnswerDoesNotSettleWhatCameBehindIt() {
        for (keyFirst in listOf(false, true)) term { r ->
            val t = r.term().live()
            val click = { t.link.bytes("\u001b[<0;5;5M".toByteArray()) }
            if (!keyFirst) { click(); r.take() }
            t.link.text("a"); r.take()
            if (keyFirst) { click(); r.take() }
            t.link.close(); r.run()
            t.ack(1, 1); r.run()
            assertEquals(key, r.left(), "$keyFirst")
            t.ack(2, 2); r.run()
            assertEquals(0, r.left(), "$keyFirst")
        }
    }

    /** The user is told after 10 s that the key may be lost; the wait for it is longer, and so is the ear for its answer. */
    @Test fun anAnswerIsHeardAsLongAsItIsWaitedFor() = term { r ->
        val t = r.term().live()
        t.link.text("a"); r.take()
        t.link.close()
        r.pass(CrpTermLink.ANSWER_MS + 500)
        assertEquals(500, r.left())
        t.ack(1, 1); r.run()
        assertEquals(0, r.left())
    }

    @Test fun whatIsOnItsWayWhenTheConnectionEndsIsOverdueAtOnceAndKnownByItsTab() = term(direct = true) { r ->
        val t = r.term().live()
        t.link.text("a"); r.take()
        assertFalse(InputFence.overdue(r.server, sid))
        r.conn.eof(); r.run()
        assertTrue(InputFence.overdue(r.server, sid))
        assertTrue(InputFence.overdue(r.server, "renamed", "tab-of-$sid"))
        assertFalse(InputFence.overdue(r.server, "renamed", "another"))
    }

    /** A key or a click the connection took with it stops nobody any more once the next one is up; only a terminal of another way waits on. */
    @Test fun afterTheReturnOfTheConnectionNothingIsOverdue() {
        for (direct in listOf(false, true)) for (what in listOf("a", "\u001b[<0;5;5M")) {
            CrpProcessState.resetForTest()
            term(direct) { r ->
                val t = r.term().live()
                t.link.bytes(what.toByteArray()); r.take()
                r.conn.eof(); r.run()
                assertTrue(InputFence.overdue(r.server, sid))
                r.pass(600)
                assertTrue(InputFence.overdue(r.server, sid), "it is only being made")
                assertTrue(r.welcome())
                assertFalse(InputFence.overdue(r.server, sid), "$direct $what")
                assertTrue(r.left() > 9_000, "a new terminal waits as before")
                t.attached(); t.out("$ ", painted = true); r.take()
                r.pass(11_000)
                assertEquals(0, r.left())
                t.link.text("b")
                assertEquals(1, r.tins().size)
                assertFalse(InputFence.overdue(r.server, sid))
                r.pass(InputFence.ANSWER_MS)
                assertTrue(InputFence.overdue(r.server, sid), "a key of the new connection counts")
            }
        }
    }

    /** Under another name the daemon lets the old connection live on. */
    @Test fun aConnectionUnderAnotherNameLeavesTheInputOverdue() = runTest {
        InputFence.clock = Stopwatch({ testScheduler.currentTime }, { testScheduler.currentTime })
        for ((dev, overdue) in listOf("d-one" to false, "d-two" to true)) {
            val server = CrpTermServer("srv-1", backgroundScope, CrpTermEnv({ testScheduler.currentTime }, {}, { true }, { 1 }, { false }, {}, {}))
            val writer = CrpWriter(object : CrpPipe {
                override suspend fun read(): ByteArray? = null
                override suspend fun write(bytes: ByteArray) = Unit
                override fun exitStatus(): Int? = null
                override fun close() = Unit
            }, StandardTestDispatcher(testScheduler), { testScheduler.currentTime }) {}
            fun link(n: Long, name: String) = CrpLink(n, 1, listOf("term.pty"), 1 shl 20, writer, backgroundScope, { 0 }, name)
            val port = server.port()
            port.onUp(link(1, "d-one"))
            val key = server.fence(sid, null)
            port.onDown(CrpStreamEnd.RETRY)
            port.onUp(link(2, dev))
            testScheduler.advanceTimeBy(InputFence.ANSWER_MS)
            assertEquals(overdue, InputFence.overdue("srv-1", sid), dev)
            key.settled()
        }
    }

    // ---- one message of the chat ----

    @Test fun aMessageIsWaitedForUnlessItsAnswerCame() {
        for (answer in listOf("applied", "refused", "unknown", "late", null)) {
            CrpProcessState.resetForTest()
            term { r ->
                r.flag.value = r.flag.value.copy(crdIn = true); r.run()
                assertIs<CrpState.Up>(r.layer.connection(r.server)!!.state.value)
                val sent = async { r.layer.send(r.server, sid, "hi\r".toByteArray(), 10_000) }
                r.run()
                val f = r.take().single { it.type == com.clauderemote.session.service.crp.codec.CrpType.IN }
                assertEquals(10_000 + InputFence.IN_WRITE_MS, r.left())
                assertEquals(r.left(), InputFence.leftMs(r.server, "renamed", "tab-of-$sid"))
                assertFalse(InputFence.overdue(r.server, sid))
                val lost = answer == null || answer == "late"
                if (lost) {
                    if (answer == "late") {
                        r.pass(InputFence.ANSWER_MS)
                        assertTrue(InputFence.overdue(r.server, sid), "it hangs in a connection that lives")
                    }
                    r.conn.eof(); r.run()
                    assertTrue(InputFence.overdue(r.server, sid), "nobody will answer")
                } else r.conn.frame(
                    com.clauderemote.session.service.crp.codec.CrpType.INACK,
                    kotlinx.serialization.json.buildJsonObject {
                        put("sid", kotlinx.serialization.json.JsonPrimitive(sid))
                        put("iseq", kotlinx.serialization.json.JsonPrimitive(f.int("iseq")!!))
                        put("st", kotlinx.serialization.json.JsonPrimitive(answer))
                        if (answer == "refused") put("code", kotlinx.serialization.json.JsonPrimitive("E_DIALOG"))
                        if (answer == "unknown") put("code", kotlinx.serialization.json.JsonPrimitive("E_IN_PARTIAL"))
                    },
                )
                r.run()
                val out = sent.await()
                assertEquals(lost || answer == "unknown", out is InOutcome.Unknown, "$answer $out")
                assertEquals(out is InOutcome.Unknown, r.left() > 0, "$answer")
                if (!lost) return@term
                assertTrue((1..20).any { r.pass(500); r.welcome() })
                assertFalse(InputFence.overdue(r.server, sid), "the daemon has ended the connection it came over")
                assertTrue(r.left() > 0, "a terminal over SSH still waits")
            }
        }
    }
}
