package com.clauderemote.connection

import com.clauderemote.storage.KeyValueStore
import com.jcraft.jsch.FakeSession
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HostKeyLinksTest {
    private fun key(b: Byte) = PinnedHostKey.of(byteArrayOf(0, 0, 0, 11) + "ssh-ed25519".toByteArray() + byteArrayOf(b))

    /** mosh without a saved key: nobody knows what it rests on, so whatever is accepted ends it. */
    @Test
    fun aLinkOfAnUnknownKeyEndsWithAnyAcceptedOne() = runBlocking {
        val ended = CountDownLatch(1)
        val link = HostKeyLinks.hold("links-1", null) { ended.countDown() }
        HostKeyLinks.closeOthers("links-1", key(1))
        assertTrue(ended.await(5, TimeUnit.SECONDS) && link.revoked)
    }

    @Test
    fun aSecondDecisionStillWaitsForWhatTheFirstOneCloses() = runBlocking {
        val gate = CountDownLatch(1)
        HostKeyLinks.hold("links-2", "one") { gate.await(20, TimeUnit.SECONDS) }
        HostKeyLinks.closeOthers("links-2", key(1))
        HostKeyLinks.hold("links-2", "two") {}
        HostKeyLinks.closeOthers("links-2", key(2))
        val waits = async { HostKeyLinks.awaitClosed("links-2", 20_000) }
        delay(300)
        assertFalse(waits.isCompleted)
        gate.countDown()
        waits.await()
    }

    /** A `disconnect()` waits behind a write stuck in the socket; only closing the socket ends that write. */
    @Test
    fun theSocketIsClosedBeforeTheSession() = runBlocking {
        val order = CopyOnWriteArrayList<String>()
        val s = FakeSession()
        LinkPulse.register(s, LinkPulse().also { it.abort = { order += "socket, session open=${s.connected}" } })
        HostKeyLinks.register(s, "links-3")
        HostKeyLinks.closeOthers("links-3", key(1))
        HostKeyLinks.awaitClosed("links-3")
        assertEquals(listOf("socket, session open=true"), order.toList())
        assertEquals(1, s.disconnects)
    }

    /** Whatever is ended may be made again at once, and has to be held to the new key then. */
    @Test
    fun theKeyIsSavedBeforeAnythingIsEnded() = runBlocking {
        val store = object : KeyValueStore {
            val map = java.util.concurrent.ConcurrentHashMap<String, String>()
            override fun getString(key: String, default: String) = map[key] ?: default
            override fun putString(key: String, value: String) = putStringSync(key, value)
            override fun putStringSync(key: String, value: String) { Thread.sleep(300); map[key] = value }
            override fun getInt(key: String, default: Int) = default
            override fun putInt(key: String, value: Int) {}
            override fun getBoolean(key: String, default: Boolean) = default
            override fun putBoolean(key: String, value: Boolean) {}
        }
        val pins = HostKeyPins(store)
        var savedThen: String? = "nothing"
        HostKeyLinks.hold("links-4", "old") { savedThen = store.map.values.joinToString() }
        pins.trust(HostKeyMismatchException("links-4", "x", "h:22", null, key(7)))
        HostKeyLinks.awaitClosed("links-4")
        assertTrue(key(7).key in savedThen!!, "saved when the old link was ended: $savedThen")
    }
}
