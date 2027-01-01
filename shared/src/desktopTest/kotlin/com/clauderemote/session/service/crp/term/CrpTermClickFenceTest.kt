package com.clauderemote.session.service.crp.term

import com.clauderemote.session.service.crp.codec.*
import com.clauderemote.session.service.crp.layer.CrpProcessState
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class CrpTermClickFenceTest {
    @BeforeTest fun fresh() = CrpProcessState.resetForTest()
    @AfterTest fun clean() = CrpProcessState.resetForTest()

    /** A click between two answers does not make the second one a new answer. */
    @Test fun aClickBetweenTwoAnswersFreesNothing() = runTest {
        val r = CrpTermRig(this).up(listOf("ev", "tx", "in.once", "term.pty", "term.see", "rpc.exec", "gzip"))
        for ((i, d) in listOf(CrpSee.dialog("make a", "a".repeat(64)), CrpSee.part("make a", "a".repeat(64))).withIndex())
            for ((j, m) in listOf("0;5;5M", "0;5;5m", "32;6;5M", "64;5;5M", "35;5;5M").withIndex()) {
                val t = r.term(sid = "s$i$j"); t.sink.box = true; t.live(); r.pass(100)
                t.sink.box = false; t.sink.other = d; t.out("x"); r.pass(1_500)
                assertTrue(t.link.text("\r", typed = true)); r.pass(300); t.link.text("\u001b[<$m", typed = true); r.pass(300)
                assertFalse(t.link.text("\r", typed = true), "$i $m")
            }
    }

    /** Over a dialog neither a click nor an arrow says anything of it: they still share no frame. */
    @Test fun aClickAndAnArrowOverADialogAreTwoFrames() = runTest {
        val r = CrpTermRig(this).up(listOf("ev", "tx", "in.once", "term.pty", "term.see", "rpc.exec", "gzip"))
        val t = r.term(); t.sink.box = true; t.live(); r.pass(100)
        t.sink.box = false; t.sink.other = CrpSee.dialog("make a", "a".repeat(64)); t.out("x"); r.pass(1_500); r.take()
        r.conn.writeDelayMs = 900
        t.link.text("a", typed = true); r.pass(50)
        t.link.text("\u001b[<0;5;5M", typed = true); t.link.text("\u001b[B", typed = true); t.link.text("\u001b[<0;5;5m", typed = true)
        r.conn.writeDelayMs = 0; r.pass(3_000)
        assertEquals(listOf("k:a", "m:\u001b[<0;5;5M", "k:\u001b[B", "m:\u001b[<0;5;5m"), r.tins())
    }
}
