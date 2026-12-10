package com.clauderemote.connection

import com.jcraft.jsch.FakeSession
import java.lang.ref.WeakReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Dodatek B2a-2 P1 (RK-1): the map from a transport's session to its Cloudflare proxy ([CloudflareProxy.queuedBytes])
 * never keeps a transport alive. The proxy reaches its session (keepalive), so the map holds the proxy only weakly and
 * [CloudflareProxy.close] takes the entry out: 50 Starlink reconnects a day must not leave 50 JSch sessions in the heap.
 */
class CloudflareProxyRegistryTest {
    @AfterTest fun clean() { CloudflareProxy.tunnelForTest = null }

    private fun tunnel() {
        CloudflareProxy.tunnelForTest = { _, _ ->
            object : CloudflareProxy.TestTunnel {
                override fun send(bytes: ByteArray) = true
                override fun close() {}
            }
        }
    }

    /** GC until [gone] or 5 s (a cancelled keepalive tick leaves the ticker queue only once due: 250 ms after the connect). */
    private fun gcUntil(gone: () -> Boolean): Boolean {
        repeat(100) {
            if (gone()) return true
            System.gc()
            Thread.sleep(50)
        }
        return gone()
    }

    private fun armedProxy(connect: Boolean): Pair<WeakReference<FakeSession>, CloudflareProxy> {
        val s = FakeSession()
        val p = CloudflareProxy("cf.example")
        if (connect) p.connect(null, "h", 22, 30_000)
        p.armKeepAlive(s)
        return WeakReference(s) to p
    }

    /** A connected, armed proxy, closed: only a weak reference to its session comes back (no local keeps the proxy). */
    private fun closedProxy(before: Int): WeakReference<FakeSession> {
        val (ref, p) = armedProxy(connect = true)
        assertEquals(before + 1, CloudflareProxy.registeredSessions())
        p.close()
        assertEquals(before, CloudflareProxy.registeredSessions(), "close takes the entry out")
        assertNull(ref.get()?.let { CloudflareProxy.queuedBytes(it) }, "a closed proxy has no queue")
        return ref
    }

    @Test fun aClosedProxyLeavesNoEntryAndNothingKeepsItsTransport() {
        tunnel()
        gcUntil { false }
        val before = CloudflareProxy.registeredSessions()
        val ref = closedProxy(before)
        assertEquals(true, gcUntil { ref.get() == null }, "the closed transport's session can be collected")
        assertEquals(before, CloudflareProxy.registeredSessions())
    }

    /** Dodatek B2a-3 Q8 (VT-3, V18): a proxy held by its caller says "no queue" once closed — not a stale count of its tunnel. */
    @Test fun aClosedProxyItselfHasNoQueue() {
        tunnel()
        val (_, p) = armedProxy(connect = true)
        kotlin.test.assertNotNull(p.queuedBytes(), "a connected proxy has a queue (empty)")
        p.close()
        assertNull(p.queuedBytes(), "closed: no queue")
    }
}
