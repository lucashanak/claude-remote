package com.clauderemote.integration

import com.clauderemote.connection.HostKeyMismatchException
import com.clauderemote.connection.HostKeyPins
import com.clauderemote.connection.PinnedHostKey
import com.clauderemote.connection.ServerTransportPool
import com.clauderemote.connection.SshManager
import com.clauderemote.connection.SshSessionHelper
import com.clauderemote.connection.connectVerified
import com.clauderemote.model.AuthMethod
import com.clauderemote.storage.ServerStorage
import com.jcraft.jsch.JSch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The host key check against a real private sshd (a new one per test: the tests replace its keys). */
class HostKeyIntegrationTest {

    private lateinit var fixture: SshdFixture
    private val storage = ServerStorage(InMemoryKeyValueStore())
    private val pins get() = storage.hostKeys
    private val id get() = fixture.server.id
    private val managers = java.util.Collections.synchronizedList(mutableListOf<SshManager>())

    @Before fun start() {
        HostKeyPins.clearBlocks()
        fixture = SshdFixture.start(extraHostKeys = listOf("ecdsa", "rsa"))
    }

    @After fun stop() {
        runBlocking { managers.forEach { runCatching { it.disconnect() } } }
        fixture.close()
        HostKeyPins.clearBlocks()
    }

    private fun manager(pool: ServerTransportPool? = null) = SshManager(storage, transportPool = pool).also { managers += it }

    private suspend fun connect(server: com.clauderemote.model.SshServer = fixture.server, output: StringBuilder? = null) =
        manager().connect(server, onOutput = { output?.append(it) }, onConnectionLost = {})

    private fun SshdFixture.jschSession() =
        JSch().apply { addIdentity("k", privateKey.toByteArray(), null, null) }.getSession(username, "127.0.0.1", port)

    private fun saved(type: String) = fixture.publicHostKey(type).let { PinnedHostKey(it.first, it.second) }

    @Test
    fun theFirstConnectAfterAnUpdateSavesTheKeyAndTheNextOneMatchesIt() = runBlocking {
        storage.addServer(fixture.server)   // an existing installation: a saved server, no saved key
        assertNull(pins.saved(id))
        assertTrue(connect(storage.getServer(id)!!).isConnected)
        assertEquals(saved("ed25519"), pins.saved(id))
        assertTrue(connect().isConnected)
        assertEquals(2, fixture.acceptedHandshakes())
    }

    @Test
    fun aChangedKeyStopsTheConnectBeforeAnyAuthentication() = runBlocking {
        connect()
        val before = saved("ed25519")
        fixture.replaceHostKey()
        val output = StringBuilder()
        val refusal = assertFailsWith<HostKeyMismatchException> { connect(output = output) }
        assertEquals(before, refusal.saved)
        assertEquals(saved("ed25519"), refusal.offered)
        assertTrue(before.fingerprint in output && refusal.offered.fingerprint in output, "said in the terminal: $output")
        assertEquals(before, pins.saved(id))
        assertEquals(1, fixture.acceptedHandshakes(), "the second connect never authenticated")
    }

    @Test
    fun aPasswordNeverLeavesTowardsAChangedKey() = runBlocking {
        connect()
        fixture.replaceHostKey()
        val sent = StringBuilder()
        val session = JSch().getSession(fixture.username, "127.0.0.1", fixture.port)
        session.setPassword("secret-password")
        session.logger = object : com.jcraft.jsch.Logger {
            override fun isEnabled(level: Int) = true
            override fun log(level: Int, message: String?) { sent.appendLine(message) }
        }
        assertFailsWith<HostKeyMismatchException> {
            session.connectVerified(id, "integration", 15_000, pins)
        }
        assertTrue("SSH_MSG_KEXINIT sent" in sent, "the log shows the exchange: $sent")
        for (past in listOf("SSH_MSG_NEWKEYS sent", "SSH_MSG_SERVICE_REQUEST sent", "Next authentication method", "secret-password")) {
            assertTrue(past !in sent, "'$past' after a changed key: $sent")
        }
    }

    @Test
    fun aRefusedServerIsNotContactedAgainUntilTheUserDecides() = runBlocking {
        waitUntil(10_000, "the fixture's readiness probe in sshd's log") { fixture.tcpConnections() == 1 }
        val before = fixture.tcpConnections()
        connect()
        fixture.replaceHostKey()
        assertFailsWith<HostKeyMismatchException> { connect() }
        val contacted = fixture.tcpConnections()
        assertEquals(before + 2, contacted)
        repeat(3) { assertFailsWith<HostKeyMismatchException> { connect() } }
        assertFailsWith<HostKeyMismatchException> { SshSessionHelper.withSession(fixture.server) { it.isConnected } }
        assertEquals(contacted, fixture.tcpConnections(), "no retry reaches the network")

        pins.retry(id)
        assertFailsWith<HostKeyMismatchException> { connect() }
        assertEquals(contacted + 1, fixture.tcpConnections())

        pins.trust(assertNotNull(pins.mismatch(id)))
        assertTrue(connect().isConnected)
        assertEquals(saved("ed25519"), pins.saved(id))
    }

    @Test
    fun aRefusalBlocksOneAddressAndTheOtherRouteIsHeldToTheSameKey() = runBlocking {
        connect()
        val right = saved("ed25519")
        fixture.replaceHostKey()
        val otherRoute = fixture.server.copy(host = "localhost")
        assertFailsWith<HostKeyMismatchException> { connect(otherRoute) }
        // the other address is still asked, and it too must show the saved key
        val contacted = fixture.acceptedHandshakes()
        assertFailsWith<HostKeyMismatchException> { connect() }
        assertEquals(contacted, fixture.acceptedHandshakes())
        pins.retry(id)
        assertFailsWith<HostKeyMismatchException> { connect(otherRoute) }
        assertNull(pins.blocked(id, "127.0.0.1", fixture.port))
        assertEquals(right, pins.saved(id))
    }

    @Test
    fun theSavedKeyTypeIsAskedForFirst() = runBlocking {
        for (type in listOf("ecdsa", "rsa")) {
            pins.trust(HostKeyMismatchException(id, "integration", "h:22", saved("ed25519"), saved(type)))
            assertTrue(connect().isConnected, "the server has a $type key and must show it")
            assertEquals(saved(type), pins.saved(id))
        }
    }

    @Test
    fun aKeyOfAnotherTypeIsNeverLearnedSilently() = runBlocking {
        // saved: a type this server cannot show
        val foreign = PinnedHostKey.of(byteArrayOf(0, 0, 0, 7) + "ssh-dss".toByteArray() + byteArrayOf(1, 2, 3))
        pins.trust(HostKeyMismatchException(id, "integration", "h:22", saved("ed25519"), foreign))
        val refusal = assertFailsWith<HostKeyMismatchException> { connect() }
        assertEquals(foreign, refusal.saved)
        assertEquals(foreign, pins.saved(id))
        assertEquals(0, fixture.acceptedHandshakes())
    }

    @Test
    fun aTransportPoolAndTheHelperShareTheOneSavedKey() = runBlocking {
        val pool = ServerTransportPool(storage)
        coroutineScope {
            List(12) { async(Dispatchers.IO) { manager(pool).connect(fixture.server, onOutput = {}, onConnectionLost = {}) } }.awaitAll()
        }
        assertEquals(12, managers.size, "a lost manager would keep its lease, and the next connect would reuse that transport")
        assertEquals(saved("ed25519"), pins.saved(id))
        SshSessionHelper.withSession(fixture.server) { assertTrue(it.isConnected) }

        fixture.replaceHostKey()
        HostKeyPins.clearBlocks()
        assertFailsWith<HostKeyMismatchException> { SshSessionHelper.withSession(fixture.server) { it.isConnected } }
        HostKeyPins.clearBlocks()
        managers.forEach { it.disconnect() }
        managers.clear()
        assertFailsWith<HostKeyMismatchException> { manager(pool).connect(fixture.server, onOutput = {}, onConnectionLost = {}) }
        HostKeyPins.clearBlocks()
        assertFailsWith<HostKeyMismatchException> { manager().connectForCleanup(fixture.server) }
        pool.teardownAll()
    }

    /** A transport verified earlier keeps running and is shared; it is not a new connection to the server. */
    @Test
    fun aLiveVerifiedTransportIsReusedButEveryNewConnectionIsChecked() = runBlocking {
        val pool = ServerTransportPool(storage)
        val held = manager(pool)
        held.connect(fixture.server, onOutput = {}, onConnectionLost = {})
        waitUntil(10_000, "sshd's log to catch up") { fixture.tcpConnections() >= 2 }
        fixture.replaceHostKey()
        val before = fixture.tcpConnections()
        val second = manager(pool)
        assertTrue(second.connect(fixture.server, onOutput = {}, onConnectionLost = {}).isConnected)
        assertEquals(before, fixture.tcpConnections(), "no new connection: the lease of the live transport")

        second.disconnect()
        held.disconnect()   // the last lease: the pool drops the transport, nothing stays reserved
        repeat(20) { round ->
            HostKeyPins.clearBlocks()
            val seen = fixture.tcpConnections()
            assertFailsWith<HostKeyMismatchException>("round $round") {
                manager(pool).connect(fixture.server, onOutput = {}, onConnectionLost = {})
            }
            waitUntil(10_000, "the new connection of round $round in sshd's log") { fixture.tcpConnections() == seen + 1 }
        }
        assertEquals(1, fixture.acceptedHandshakes())
    }

    /** [pins] refuse the new key first, as in the app; then the user accepts it. */
    private suspend fun acceptTheNewKey() {
        assertFailsWith<HostKeyMismatchException> { connect() }
        pins.trust(assertNotNull(pins.mismatch(id)))
    }

    @Test
    fun acceptingANewKeyEndsEveryConnectionMadeUnderTheOldOne() = runBlocking {
        val lost = java.util.concurrent.atomic.AtomicInteger()
        val pool = ServerTransportPool(storage)
        val old = List(3) { manager(pool).connect(fixture.server, onOutput = {}, onConnectionLost = { lost.incrementAndGet() }) } +
            manager().connect(fixture.server, onOutput = {}, onConnectionLost = { lost.incrementAndGet() })
        // the same machine under another entry: nobody accepted anything for that one
        val other = manager().connect(fixture.server.copy(id = "other-entry"), onOutput = {}, onConnectionLost = {})
        val helper = async(Dispatchers.IO) {
            SshSessionHelper.withSession(fixture.server) { s -> val end = System.nanoTime() + 20_000_000_000; while (s.isConnected && System.nanoTime() < end) Thread.sleep(20); s.isConnected }
        }
        waitUntil(10_000, "the helper's connection") { fixture.acceptedHandshakes() == 4 }
        fixture.replaceHostKey()
        assertFailsWith<HostKeyMismatchException> { connect() }
        assertTrue(old.all { it.isConnected }, "a refusal alone ends nothing")
        pins.retry(id)
        Thread.sleep(500)
        assertTrue(old.all { it.isConnected }, "neither does keeping the saved key")
        acceptTheNewKey()
        com.clauderemote.connection.HostKeyLinks.awaitClosed(id)
        assertEquals(emptyList(), old.filter { it.isConnected })
        assertEquals(false, helper.await())
        assertTrue(other.isConnected)
        waitUntil(10_000, "every tab told of its loss") { lost.get() == 4 }
        val fresh = manager(pool).connect(fixture.server, onOutput = {}, onConnectionLost = {})
        assertEquals(saved("ed25519").fingerprint, com.clauderemote.connection.HostKeyLinks.fingerprintOf(fresh))
        pins.trust(HostKeyMismatchException(id, "integration", "h:22", null, saved("ed25519")))
        Thread.sleep(500)
        assertTrue(fresh.isConnected, "what stands on the accepted key stays")
        pool.teardownAll()
    }

    /** Closing runs in the background and may take a while; the pool must not hand the old transport out meanwhile. */
    @Test
    fun aTransportOfTheOldKeyTakesNobodyWhileItIsBeingClosed() = runBlocking {
        val pool = ServerTransportPool(storage)
        val old = manager(pool).connect(fixture.server, onOutput = {}, onConnectionLost = {})
        fixture.replaceHostKey()
        val pulse = assertNotNull(com.clauderemote.connection.LinkPulse.of(old))
        val abort = pulse.abort
        val gate = java.util.concurrent.CountDownLatch(1)
        pulse.abort = { gate.await(20, java.util.concurrent.TimeUnit.SECONDS); abort() }
        try {
            acceptTheNewKey()
            assertTrue(old.isConnected, "its close is held")
            val fresh = manager(pool).connect(fixture.server, onOutput = {}, onConnectionLost = {})
            assertEquals(saved("ed25519").fingerprint, com.clauderemote.connection.HostKeyLinks.fingerprintOf(fresh))
        } finally {
            gate.countDown()
        }
        com.clauderemote.connection.HostKeyLinks.awaitClosed(id)
        assertEquals(false, old.isConnected)
        pool.teardownAll()
    }

    /** The user decides while a handshake with the old key is past the check but not finished. */
    @Test
    fun aConnectionThatWasBeingMadeUnderTheOldKeyDoesNotComeUp() = runBlocking {
        connect()
        val foreign = PinnedHostKey.of(byteArrayOf(0, 0, 0, 11) + "ssh-ed25519".toByteArray() + byteArrayOf(1, 2, 3))
        for (moment in listOf("SSH_MSG_NEWKEYS sent", "SSH_MSG_SERVICE_ACCEPT received")) {
            pins.trust(HostKeyMismatchException(id, "integration", "h:22", null, saved("ed25519")))
            val session = fixture.jschSession()
            var decided = false
            session.logger = object : com.jcraft.jsch.Logger {
                override fun isEnabled(level: Int) = true
                override fun log(level: Int, message: String?) {
                    if (decided || message?.startsWith(moment) != true) return
                    decided = true
                    pins.trust(HostKeyMismatchException(id, "integration", "h:22", null, foreign))
                }
            }
            assertFailsWith<com.jcraft.jsch.JSchException>(moment) { session.connectVerified(id, "integration", 15_000, pins) }
            assertTrue(decided, moment)
            assertEquals(false, session.isConnected, moment)
        }
    }

    /** Accepted between the last look at the saved key and the answer: whoever accepts it must already find the connection. */
    @Test
    fun aKeyAcceptedDuringTheLastLookAtTheSavedOneEndsTheConnection() = runBlocking {
        val session = fixture.jschSession()
        val foreign = PinnedHostKey.of(byteArrayOf(0, 0, 0, 11) + "ssh-ed25519".toByteArray() + byteArrayOf(1, 2, 3))
        lateinit var own: HostKeyPins
        var decided = false
        val kept = InMemoryKeyValueStore()
        own = HostKeyPins(object : com.clauderemote.storage.KeyValueStore by kept {
            override fun getString(key: String, default: String): String {
                val then = kept.getString(key, default)
                if (session.isConnected && !decided && then.isNotEmpty()) {
                    decided = true
                    own.trust(HostKeyMismatchException(id, "integration", "h:22", null, foreign))
                }
                return then
            }
        })
        try { session.connectVerified(id, "integration", 15_000, own) } catch (_: com.jcraft.jsch.JSchException) {}
        assertTrue(decided)
        com.clauderemote.connection.HostKeyLinks.awaitClosed(id)
        waitUntil(5_000, "the connection ended") { !session.isConnected }
    }

    /** The rule of the old input holds for this end as for any other: the new shell comes only once the old one's is sure. */
    @Test
    fun theNewShellTakesNoInputBeforeTheOldConnectionHasEnded() = runBlocking {
        val pool = ServerTransportPool(storage, serverId = id)
        val into = ServerTransportPool.Target("tab", "tmux-name")
        val a = manager(pool)
        val old = a.connect(fixture.server, onOutput = {}, onConnectionLost = {}, into = into)
        fixture.replaceHostKey()
        acceptTheNewKey()
        a.announceEnd()
        val new = manager(pool).connect(fixture.server, onOutput = {}, onConnectionLost = {}, into = into)
        assertTrue(new.isConnected)
        assertEquals(false, old.isConnected)
        assertEquals(false, pool.oldInputPending(into))
        pool.teardownAll()
    }

    /** The probe the desktop mosh runs before the system ssh: no credentials, the same check. */
    @Test
    fun theHostKeyProbeSavesAndRefusesWithoutAuthenticating() {
        com.clauderemote.connection.probeHostKey(fixture.server, pins)
        assertEquals(saved("ed25519"), pins.saved(id))
        fixture.replaceHostKey()
        assertFailsWith<HostKeyMismatchException> { com.clauderemote.connection.probeHostKey(fixture.server, pins) }
        assertEquals(0, fixture.acceptedHandshakes())
    }

    @Test
    fun theRefusalIsPrintedOnceNotAtEveryRetry() = runBlocking {
        connect()
        fixture.replaceHostKey()
        val output = StringBuilder()
        repeat(4) { assertFailsWith<HostKeyMismatchException> { connect(output = output) } }
        assertEquals(1, output.split("has CHANGED").size - 1, output.toString())
    }

    @Test
    fun aPasswordServerIsCheckedTheSameWay() = runBlocking {
        connect()
        fixture.replaceHostKey()
        val byPassword = fixture.server.copy(authMethod = AuthMethod.PASSWORD, password = "secret-password", privateKey = null)
        assertFailsWith<HostKeyMismatchException> { connect(byPassword) }
        Unit
    }
}
