package com.clauderemote.session.service

import com.clauderemote.model.ServerTransport
import com.clauderemote.model.SshServer
import com.clauderemote.session.TabManager
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Dávka Q0a, the goal itself on the real probe: an AUTO server whose direct endpoint does not answer gets Cloudflare
 * long before the probe gives up. The "endpoint" is a loopback socket that accepts and stays silent (two attempts of a
 * 3 s banner read, 1.5 s apart = 7.5 s), so only the public constructor is used and nothing leaves the machine.
 */
class TransportResolverDeadlineGoalTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val accepted = CopyOnWriteArrayList<Socket>()
    private val silent = ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())

    init {
        Thread {
            while (!silent.isClosed) accepted += runCatching { silent.accept() }.getOrNull() ?: break
        }.apply { isDaemon = true; start() }
    }

    @AfterTest fun tearDown() {
        scope.cancel()
        runCatching { silent.close() }
        accepted.forEach { runCatching { it.close() } }
    }

    private fun resolver() = TransportResolver(scope, ConnectionRegistry(ServerStorage(FakeKeyValueStore()), TabManager()))

    private val server = SshServer(
        id = "s", name = "box", host = "192.0.2.1", port = silent.localPort, username = "u",
        useCloudflareProxy = true, tailscaleHost = "127.0.0.1", transport = ServerTransport.AUTO,
    )

    @Test fun cloudflareIsChosenWithoutWaitingForTheWholeFailingProbe() {
        val t0 = System.nanoTime()
        val eff = runBlocking { resolver().resolveTransport(server) }
        val tookMs = (System.nanoTime() - t0) / 1_000_000
        assertTrue(eff.useCloudflareProxy)
        assertTrue(tookMs < 3_000, "the SSH connect could start only after ${tookMs}ms")
    }

    /** The exec transport asks because of the new network, so a decision made before it is no answer. */
    @Test fun aNewNetworkIsNotAnsweredWithAnOlderDecision() {
        val asked = java.util.concurrent.atomic.AtomicInteger()
        ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress()).use { sshd ->
            Thread {
                while (true) runCatching { sshd.accept().use { asked.incrementAndGet(); it.getOutputStream().write("SSH-2.0-test\r\n".toByteArray()); Thread.sleep(50) } }
                    .getOrNull() ?: if (sshd.isClosed) break else continue
            }.apply { isDaemon = true; start() }
            val r = resolver()
            val s = server.copy(port = sshd.localPort)
            fun ask(forExec: Boolean) = runBlocking { kotlinx.coroutines.withContext(if (forExec) ResolveForExec else kotlin.coroutines.EmptyCoroutineContext) { r.resolveTransport(s) } }
            ask(true); ask(true)
            assertEquals(1, asked.get(), "one probe for both")
            Thread.sleep(400)
            r.onNetworkAvailable()
            ask(false)
            assertEquals(1, asked.get(), "a tab takes the decision that is there")
            ask(true)
            assertEquals(2, asked.get(), "the exec transport asks again")
            ask(true)
            assertEquals(2, asked.get())
        }
    }

    /** The orchestrator has no unit seam for this: the resolver forgets "probe failed" BEFORE the exec transports wake. */
    @Test fun aNetworkThatAppearsReachesTheResolverBeforeTheExecTransports() {
        val body = java.io.File("src/commonMain/kotlin/com/clauderemote/session/SessionOrchestrator.kt").readText()
            .substringAfter("override fun onNetworkAvailable() {").substringBefore("\n    }")
        val resolver = body.indexOf("transportResolver.onNetworkAvailable()")
        assertTrue(resolver >= 0 && resolver < body.indexOf("execManager.onNetworkAvailable()"), body)
    }
}
