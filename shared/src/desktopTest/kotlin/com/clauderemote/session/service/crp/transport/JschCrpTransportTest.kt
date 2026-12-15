package com.clauderemote.session.service.crp.transport

import com.clauderemote.connection.ChannelOpen
import com.clauderemote.session.service.ExecLease
import com.jcraft.jsch.ClosingSlowOpenExecChannel
import com.jcraft.jsch.FakeSession
import com.jcraft.jsch.SlowOpenExecChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Dodatek B2a-2 P3 (RK-3, RA-2): `JschCrpTransport.open` cancelled while its channel open still runs (CRP switched off, the
 * layer released). The open runs to its end; the confirmed channel is closed — never left open on sshd outside every
 * count — and the lease (the CRP permit) goes back. (While the transport lives the lease goes back only after the close,
 * `JschCrpPipeTest.theLeaseGoesBackOnlyAfterTheDisconnectReturned`; this fake's transport counts as gone, and then the
 * lease goes first — dodatek B2a-5 S3.)
 */
class JschCrpTransportTest {
    @BeforeTest fun fresh() = ChannelOpen.resetForTest()
    @AfterTest fun clean() = ChannelOpen.resetForTest()

    @Test fun aCancelDuringTheOpenOfAGoneTransportGivesTheLeaseBackAndClosesTheChannel() = runBlocking {
        withTimeout(20_000) {
            val ch = SlowOpenExecChannel(openMs = 600)
            val s = FakeSession(channels = { ch })
            val released = CompletableDeferred<Unit>()
            // this fake's command never ends (no EOF, no exit status): only its transport going ends the session (Q1, see
            // JschCrpPipeTest) — here it counts as gone, so the lease goes back at once and the close runs on its own (S3)
            ChannelOpen.tuning = ChannelOpen.Tuning(closeWaitMs = 200)
            val t = JschCrpTransport(
                lease = { ExecLease("srv", s, 1) { released.complete(Unit) } }, connectMs = 5_000,
                transportGone = { true },
            )
            var opened = false
            val opening = launch(Dispatchers.Default) { t.open(); opened = true }
            delay(200)
            opening.cancel()
            withTimeout(10_000) { released.await() }
            assertTrue(ch.opened, "the open ran to its end")
            withTimeout(5_000) { while (!ch.closedAfterOpen) delay(10) }   // the channel confirmed after the cancel is closed
            assertTrue(!ch.openInterrupted && !opened, "no interrupt; the cancelled caller got no pipe")
        }
    }

    /**
     * K6.1 (V3-2, M22): the same cancel while the transport LIVES. The confirmed channel is closed first — its disconnect
     * takes 300 ms here — and only after it returned does the lease go back: a lease given back before the close would
     * let the next channel open while sshd still counts this one. The shim ends on our EOF, as the real one does.
     */
    @Test fun aCancelDuringTheOpenOfALiveTransportClosesTheChannelBeforeTheLeaseGoesBack() = runBlocking {
        withTimeout(20_000) {
            val ch = ClosingSlowOpenExecChannel(openMs = 600, disconnectMs = 300)
            val s = FakeSession(channels = { ch })
            val releasedAt = CompletableDeferred<Long>()
            val t = JschCrpTransport(
                lease = { ExecLease("srv", s, 1) { releasedAt.complete(System.nanoTime()) } }, connectMs = 5_000,
                // the default transportGone: !session.isConnected, and the fake session stays connected
            )
            var opened = false
            val opening = launch(Dispatchers.Default) { t.open(); opened = true }
            delay(200)
            opening.cancel()
            val released = withTimeout(10_000) { releasedAt.await() }
            assertTrue(ch.opened, "the open ran to its end")
            assertTrue(ch.eofFromClient, "the close sent the EOF the shim ends on")
            assertTrue(ch.disconnectReturnedNanos != 0L, "the channel was disconnected")
            assertTrue(released >= ch.disconnectReturnedNanos,
                "the lease went back ${(ch.disconnectReturnedNanos - released) / 1_000_000} ms BEFORE the disconnect returned")
            assertTrue(!opened, "the cancelled caller got no pipe")
        }
    }
}
