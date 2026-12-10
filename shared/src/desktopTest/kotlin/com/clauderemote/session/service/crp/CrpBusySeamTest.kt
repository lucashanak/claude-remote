package com.clauderemote.session.service.crp

import com.clauderemote.connection.CloudflareProxy
import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecLease
import com.clauderemote.session.service.ExecTransportManager
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.GatedExecChannels
import com.clauderemote.session.service.LinkState
import com.clauderemote.session.service.Pace
import com.clauderemote.session.service.PooledRemoteExec
import com.clauderemote.session.service.TransportBusy
import com.clauderemote.session.service.UngatedExecChannels
import com.clauderemote.session.service.crp.conn.CrpTransport
import com.clauderemote.session.service.crp.layer.CrpLayer
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.FakeSession
import com.jcraft.jsch.Session
import com.jcraft.jsch.StdinPumpExecChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * B2a E1d in the production wiring (dodatek B2a-2 RT-2, RK-5): the seams the CRP liveness reads — a stdin pump of
 * `PooledRemoteExec` and an SFTP channel mark their transport busy ([TransportBusy]) while they run and never after; the
 * Cloudflare queue of a transport is found by its session ([CloudflareProxy.queuedBytes]); and the layer's busy check
 * ([CrpLayer.Srv.busy]) reads both for the transport of the attempt's lease, with the 64 KiB line exactly.
 */
class CrpBusySeamTest {
    @AfterTest fun clean() { CloudflareProxy.tunnelForTest = null }

    private fun bounded(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) { runBlocking { withTimeout(20_000) { block() } } }

    @Test fun aStdinPumpMarksItsTransportBusyWhileItRunsAndNeverAfter() = bounded {
        lateinit var ch: StdinPumpExecChannel
        val s = FakeSession(channels = { ch })
        ch = StdinPumpExecChannel(s, writeDelayMs = 40)
        val exec = PooledRemoteExec(UngatedExecChannels { s })
        assertFalse(TransportBusy.busy(s))
        val run = async(Dispatchers.IO) {
            exec.run("srv", "cat >/dev/null", stdin = ByteArray(64 * 1024), totalMs = 15_000, paceStdin = Pace(chunkBytes = 8 * 1024, delayMs = 30))
        }
        while (ch.writes < 2) delay(5)
        assertTrue(TransportBusy.busy(s), "the pump's transport is busy while its stdin goes out")
        assertEquals(0, run.await().exitStatus)
        assertFalse(TransportBusy.busy(s), "and no longer once the pump ended")
    }

    @Test fun aPumpThatFailsLeavesItsTransportNotBusy() = bounded {
        lateinit var ch: StdinPumpExecChannel
        val s = FakeSession(channels = { ch })
        ch = StdinPumpExecChannel(s, writeDelayMs = 10, failAfterWrites = 3)
        val exec = PooledRemoteExec(UngatedExecChannels { s })
        assertFailsWith<ExecUnavailable> {
            exec.run("srv", "cat >/dev/null", stdin = ByteArray(64 * 1024), totalMs = 15_000, paceStdin = Pace(chunkBytes = 4 * 1024, delayMs = 1))
        }
        assertFalse(TransportBusy.busy(s), "a pump that broke gives the busy mark back")
    }

    private class Manager(private val s: Session) : ExecTransportManager {
        override fun ensure(serverId: String) {}
        override fun session(serverId: String): Session? = s
        override suspend fun await(serverId: String, ms: Long): Session? = s
        override fun state(serverId: String): StateFlow<LinkState> = MutableStateFlow(LinkState.Up("test"))
        override fun close(serverId: String) {}
        override fun onNetworkLost() {}
        override fun onNetworkAvailable() {}
        override fun generation(serverId: String): Long = 1
        override fun setKeepAlive(ms: Int) {}
    }

    @Test fun anSftpChannelMarksItsTransportBusyAndAnExecDoesNot() = bounded {
        val s = FakeSession(channels = { type ->
            if (type == "sftp") object : ChannelSftp() { override fun disconnect() {} } else object : ChannelExec() { override fun disconnect() {} }
        })
        val g = GatedExecChannels(Manager(s), { null })
        assertTrue(g.use("srv", ExecKind.SFTP) { TransportBusy.busy(s) }, "an SFTP transfer fills the transport's queue")
        assertFalse(TransportBusy.busy(s), "only while it runs")
        assertFalse(g.use("srv", ExecKind.SHORT) { TransportBusy.busy(s) }, "a plain exec is no busy mark")
    }

    /** The Cloudflare queue of a transport by its session: armed, read through the tunnel, null once closed. */
    @Test fun theCloudflareQueueIsFoundByTheTransportsSession() {
        var queued = 0L
        CloudflareProxy.tunnelForTest = { _, _ ->
            object : CloudflareProxy.TestTunnel {
                override fun send(bytes: ByteArray) = true
                override fun close() {}
                override fun queued(): Long = queued
            }
        }
        val s = FakeSession()
        val p = CloudflareProxy("cf.example")
        p.connect(null, "h", 22, 30_000)
        assertNull(CloudflareProxy.queuedBytes(s), "not armed yet: not a Cloudflare transport")
        p.armKeepAlive(s)
        queued = 70_000
        assertEquals(70_000L, CloudflareProxy.queuedBytes(s))
        assertNull(CloudflareProxy.queuedBytes(FakeSession()), "another transport has no queue")
        p.close()
        assertNull(CloudflareProxy.queuedBytes(s), "a closed proxy has no queue")
    }

    /** RT-8: the layer's busy check — the lease's transport, TransportBusy, the queue above 64 KiB (not at it). */
    @Test fun theLayersBusyCheckReadsTheLeasesTransportWithTheSixtyFourKiBLine() = runBlocking {
        val s = FakeSession()
        var queue: Long? = null
        var srv: CrpLayer.Srv? = null
        val layer = CrpLayer(
            parent = this, manager = Manager(s), lease = { error("no lease") }, crdOn = { true }, crdFlow = { null },
            log = {}, windowReadable = { true },
            transportOf = { _, x -> srv = x; CrpTransport { error("never opened in this test") } },
            queuedBytes = { if (it === s) queue else null },
        )
        layer.attach(com.clauderemote.session.service.crp.layer.CrpAttach(FakeAttemptStore(), "desktop-1", { 0L }))
        layer.route("srv", "health", "echo pong", null, 1_000, false)
        val x = assertNotNull(srv)
        assertFalse(x.busy(), "no lease: nothing to be busy")
        x.lease = ExecLease("srv", s, 1) {}
        assertFalse(x.busy())
        // the line itself, spelled out (RT-8): a changed constant moves no literal here
        assertEquals(65_536L, CrpLayer.BUSY_QUEUE_BYTES)
        queue = 65_536L
        assertFalse(x.busy(), "64 KiB queued is not busy yet")
        queue = 65_537L
        assertTrue(x.busy(), "64 KiB + 1 is")
        queue = 0
        TransportBusy.enter(s)
        try {
            assertTrue(x.busy(), "a pump or SFTP on the lease's transport")
        } finally {
            TransportBusy.leave(s)
        }
        assertFalse(x.busy())
        queue = 65_537L
        x.lease!!.close()
        assertFalse(x.busy(), "a closed lease's transport is none of ours")
        layer.close()
    }
}
