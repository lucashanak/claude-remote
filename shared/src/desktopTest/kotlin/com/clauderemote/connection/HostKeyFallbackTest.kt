package com.clauderemote.connection

import com.clauderemote.model.ServerTransport
import com.clauderemote.model.SshServer
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.ConnectionRegistry
import com.clauderemote.session.service.TransportResolver
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/** A refused key on the Tailscale address counts as a failed connect there, so AUTO ends up on the other route. */
class HostKeyFallbackTest {

    private val server = SshServer(id = "fallback", name = "F", host = "lan.example", username = "u",
        tailscaleHost = "100.64.0.1", transport = ServerTransport.AUTO)

    private fun resolver() = TransportResolver(
        CoroutineScope(SupervisorJob() + Dispatchers.Default),
        ConnectionRegistry(ServerStorage(FakeKeyValueStore()), TabManager()),
    )

    private val key = PinnedHostKey("ssh-ed25519", "AAAAC3NzaC1lZDI1NTE5")
    private val otherKey = PinnedHostKey("ssh-ed25519", "AAAAC3NzaC1lZDI1NTE2")

    /** One refusal is enough, in both directions: no failure count has to fill up first (the LAN path has none). */
    @Test
    fun aRefusedRouteIsLeftForTheOtherOne() = runBlocking {
        val resolver = resolver()   // binds the store, so the pins come after it
        val pins = HostKeyPins.current!!
        pins.accept(server.id, "F", "lan.example:22", key)
        // AUTO cooling on Tailscale: the configured host is chosen
        val tailscale = server.forTransport(ServerTransport.TAILSCALE)
        repeat(2) { resolver.noteConnectResult(server, tailscale, ok = false) }
        assertEquals("lan.example", resolver.resolveTransport(server).host)
        pins.accept(server.id, "F", "lan.example:22", otherKey)
        assertEquals("100.64.0.1", resolver.resolveTransport(server).host, "the LAN address is refused")
        pins.accept(server.id, "F", "100.64.0.1:22", otherKey)
        assertEquals("lan.example", resolver.resolveTransport(server).host, "nothing open: the normal choice")

        HostKeyPins.clearBlocks()
        val pinned = server.copy(transport = ServerTransport.TAILSCALE)
        val fresh = resolver()
        val freshPins = HostKeyPins.current!!
        assertEquals("100.64.0.1", fresh.resolveTransport(pinned).host)
        freshPins.accept(server.id, "F", "100.64.0.1:22", key)
        freshPins.accept(server.id, "F", "100.64.0.1:22", otherKey)
        assertEquals("lan.example", fresh.resolveTransport(pinned).host, "a pinned Tailscale leaves a refused address too")
        HostKeyPins.clearBlocks()
    }
}
