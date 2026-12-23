package com.clauderemote.session.service

import com.clauderemote.connection.ChannelOpen
import com.jcraft.jsch.StreamdScriptedExecChannel
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * B2c S4 (class (a)): streamd's channel is opened and closed through `ChannelOpen` (R15) — hand-overs open it more often than
 * before, and every late-confirmed bare open is an orphan in sshd's `MaxSessions`. `ChannelBudgetSitesTest` is not touched (new file).
 */
class StreamdChannelOpenSitesTest {
    private var h: StreamdK1Harness? = null
    @AfterTest fun tearDown() { h?.close(); ChannelOpen.resetForTest() }

    @Test fun theReaderOpensItsChannelThroughChannelOpenOnIo() {
        val x = StreamdK1Harness().also { h = it }
        val ch = x.prepare(StreamdScriptedExecChannel(confirmDelayMs = 1_500))
        x.addSession("s1", "u-s1", 100); x.svc.registerStreamWatch("s1")
        assertTrue(x.waitFor(3_000) { ChannelOpen.isPending(ch) }, "the open runs detached under ChannelOpen while it is unconfirmed")
        assertTrue(x.waitFor(5_000) { ch.connectCalls == 1 && !ChannelOpen.isPending(ch) })
        ch.feed("""{"t":"hello","v":1}""")
        assertTrue(x.waitFor(3_000) { x.daemonLive() }, "and once confirmed the reader goes on")
        ch.endInput()
    }

    @Test fun aStopWhileTheOpenIsUnconfirmedLeavesTheCloseToChannelOpenNotABareDisconnect() {
        val host = TxFakeHost()
        val x = StreamdK1Harness(true, { host }, 5_000).also { h = it }
        val ch = x.prepare(StreamdScriptedExecChannel(confirmDelayMs = 1_800))
        x.addSession("s1", "u-s1", 100); x.svc.registerStreamWatch("s1")
        assertTrue(x.waitFor(3_000) { ChannelOpen.isPending(ch) })
        assertTrue(x.waitFor(3_000) { host.watches.opens.get() == 1 && host.ensured.isNotEmpty() }, "bridged, lever on")
        host.watches.listener!!.onTxUp("srv-1", 1)             // the hand-over detaches streamd while its open is pending
        Thread.sleep(600)
        assertTrue(ChannelOpen.isPending(ch))
        assertEquals(0, ch.disconnectCalls, "ChannelOpen.disconnect leaves a pending open to the open itself (a bare disconnect would race it)")
        assertTrue(x.waitFor(6_000) { ch.disconnectCalls >= 1 }, "and the channel is closed once the open resolved")
    }

    @Test fun theStreamdRegionOfTheSourceHasNoBareConnectOrDisconnectOfItsChannel() {
        val src = File("src/commonMain/kotlin/com/clauderemote/session/service/TranscriptService.kt").readText()
        assertTrue(src.contains("ChannelOpen.connect(ch, 5000, "))
        assertFalse(Regex("""\bch\.connect\(""").containsMatchIn(src), "a bare ch.connect( is an unaccounted open")
        assertFalse(Regex("""\bchRef\.disconnect\(\)""").containsMatchIn(src), "a bare disconnect of the reader's channel")
        assertFalse(Regex("""\bch\.disconnect\(\)""").containsMatchIn(src))
    }
}
