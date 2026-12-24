package com.clauderemote.connection

import com.clauderemote.model.ServerTransport
import com.clauderemote.model.SshServer
import com.clauderemote.storage.KeyValueStore
import com.clauderemote.storage.ServerStorage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HostKeyPinsTest {

    private class Store : KeyValueStore {
        val values = ConcurrentHashMap<String, String>()
        @Volatile var durableWrites = 0
        override fun getString(key: String, default: String): String = values[key] ?: default
        override fun putString(key: String, value: String) { values[key] = value }
        override fun putStringSync(key: String, value: String) { durableWrites++; values[key] = value }
        override fun getInt(key: String, default: Int) = default
        override fun putInt(key: String, value: Int) {}
        override fun getBoolean(key: String, default: Boolean) = default
        override fun putBoolean(key: String, value: Boolean) {}
    }

    private fun blob(type: String, body: String): ByteArray =
        byteArrayOf(0, 0, 0, type.length.toByte()) + type.toByteArray() + body.toByteArray()

    private val first = PinnedHostKey.of(blob("ssh-ed25519", "first"))
    private val other = PinnedHostKey.of(blob("ssh-ed25519", "other"))

    @AfterTest fun clear() = HostKeyPins.clearBlocks()

    @Test
    fun theFirstKeyIsSavedDurablyAndSurvivesANewInstance() {
        val store = Store()
        assertTrue(HostKeyPins(store).accept("a", "A", "h:22", first))
        assertEquals(1, store.durableWrites)
        assertEquals(first, HostKeyPins(store).saved("a"))
        assertTrue(HostKeyPins(store).accept("a", "A", "h:22", first))
        assertNull(HostKeyPins(store).saved("b"))
    }

    @Test
    fun anotherKeyIsRefusedAndBlocksOnlyThatServer() {
        val pins = HostKeyPins(Store())
        pins.accept("a", "A", "h:22", first)
        assertTrue(!pins.accept("a", "A", "h:22", other))
        assertEquals(first, pins.saved("a"), "a refused key is never learned")
        val refusal = assertNotNull(pins.mismatch("a"))
        assertEquals(other, refusal.offered)
        assertTrue(first.fingerprint in refusal.message!! && other.fingerprint in refusal.message!!)
        assertTrue(first.key !in refusal.message!!, "only fingerprints are shown")
        assertNull(pins.mismatch("b"))
        assertNotNull(pins.blocked("a", "h", 22))
        assertNull(pins.blocked("a", "other", 22), "another route stays open")
        assertNull(pins.blocked("a", "h", 23))
    }

    @Test
    fun retryKeepsTheSavedKeyAndTrustReplacesIt() {
        val pins = HostKeyPins(Store())
        pins.accept("a", "A", "h:22", first)
        pins.accept("a", "A", "h:22", other)
        pins.retry("a")
        assertNull(pins.mismatch("a"))
        assertEquals(first, pins.saved("a"))
        pins.accept("a", "A", "h:22", other)
        pins.trust(pins.mismatch("a")!!)
        assertEquals(other, pins.saved("a"))
        assertNull(pins.mismatch("a"))
    }

    @Test
    fun manyFirstConnectsAtOnceSaveOneKey() {
        repeat(50) { round ->
            val store = Store()
            val start = CountDownLatch(1)
            val accepted = AtomicInteger()
            val threads = List(16) { i ->
                thread {
                    start.await()
                    val key = PinnedHostKey.of(blob("ssh-ed25519", "k$i"))
                    if (HostKeyPins(store).accept("s$round", "S", "h:22", key)) accepted.incrementAndGet()
                }
            }
            start.countDown()
            threads.forEach { it.join() }
            assertEquals(1, accepted.get(), "round $round")
        }
    }

    @Test
    fun theStorageBindsThePinsOfItsStore() {
        val store = Store()
        val storage = ServerStorage(store)
        storage.hostKeys.accept("a", "A", "h:22", first)
        assertEquals(first, HostKeyPins.current!!.saved("a"))
    }

    @Test
    fun theSavedKeysTravelWithTheRestOfTheSettings() {
        val old = Store()
        ServerStorage(old).hostKeys.accept("a", "A", "h:22", first)
        // a device-to-device transfer carries the preferences as they are
        val new = Store().also { it.values.putAll(old.values) }
        val pins = ServerStorage(new).hostKeys
        assertEquals(first, pins.saved("a"))
        assertTrue(!pins.accept("a", "A", "h:22", other))
    }

    @Test
    fun aDamagedRecordIsRefusedKeptAndAffectsNoOtherServer() {
        for (garbage in listOf("]not json[", "{\"type\":\"ssh-ed25519\",\"key\":\"%%%\"}", "{\"type\":\"ssh-rsa\",\"key\":\"${first.key}\"}")) {
            HostKeyPins.clearBlocks()
            val store = Store()
            val pins = HostKeyPins(store)
            pins.accept("b", "B", "h:22", first)
            store.values[HostKeyPins.PREFIX + "a"] = garbage
            assertTrue(pins.damaged("a"))
            assertTrue(!pins.accept("a", "A", "h:22", other), "not a first connect: $garbage")
            assertEquals(garbage, store.values[HostKeyPins.PREFIX + "a"], "not overwritten")
            assertNull(assertNotNull(pins.mismatch("a")).saved)
            assertTrue(pins.accept("b", "B", "h:22", first), "the other server is unaffected")
            pins.trust(pins.mismatch("a")!!)
            assertTrue(!pins.damaged("a"))
            assertEquals(other, pins.saved("a"))
        }
    }

    @Test
    fun aCopiedServerIsHeldToTheSameKey() {
        val pins = HostKeyPins(Store())
        pins.accept("a", "A", "h:22", first)
        pins.copy("a", "c", "h:22")
        assertEquals(first, pins.saved("c"))
        assertTrue(!pins.accept("c", "C", "h:22", other))
    }

    @Test
    fun withoutABoundStoreNothingConnects() {
        HostKeyPins.unbind()
        val session = com.jcraft.jsch.JSch().getSession("u", "127.0.0.1", 1)
        val e = kotlin.test.assertFailsWith<com.jcraft.jsch.JSchException> { session.connectVerified("a", "A", 1000) }
        assertTrue("not open" in e.message!!, e.message)
    }

    @Test
    fun theRetryLoopEndsOnlyWhenEveryRouteIsBlocked() {
        val pins = HostKeyPins(Store())
        val server = SshServer(id = "a", name = "A", host = "cf.example", username = "u", tailscaleHost = "100.64.0.1",
            transport = ServerTransport.AUTO)
        pins.accept("a", "A", "cf.example:22", first)
        assertTrue(!pins.blocksEveryRoute(server))
        pins.accept("a", "A", "100.64.0.1:22", other)
        assertTrue(!pins.blocksEveryRoute(server), "Cloudflare is still open")
        assertTrue(!pins.blocksEveryRoute(server.copy(transport = ServerTransport.TAILSCALE)), "a pinned Tailscale falls back too")
        pins.accept("a", "A", "cf.example:22", other)
        assertTrue(pins.blocksEveryRoute(server))
        pins.retry("a")
        pins.accept("a", "A", "cf.example:22", other)
        assertTrue(pins.blocksEveryRoute(server.copy(transport = ServerTransport.CLOUDFLARE)))
    }

    /** The wiring of the above into the orchestrator and the UI. */
    @Test
    fun theOrchestratorAndTheUiAreWired() {
        val ui = "src/commonMain/kotlin/com/clauderemote/"
        val orchestrator = java.io.File(ui + "session/SessionOrchestrator.kt").readText()
        val loop = orchestrator.substringAfter("private fun armReconnectRetry(").substringBefore("reconnectSession(sessionId)")
        assertTrue("hostKeyEndsRetries(it) } == true) break" in loop, "the retry loop ends on a blocked server")
        assertTrue("blocksEveryRoute(" in orchestrator.substringAfter("private fun hostKeyEndsRetries(").take(300))
        for (retrying in listOf("internal suspend fun autoReconnect(", "internal suspend fun reconnectEtCarrier(")) {
            val attempts = orchestrator.substringAfter(retrying).substringAfter("for (attempt in 1..maxAttempts) {").take(900)
            assertTrue("hostKeyEndsRetries(session.server)" in attempts, "$retrying goes on retrying a blocked server")
        }
        assertTrue("fun reconnectAfterHostKey(" in orchestrator)
        val mosh = java.io.File("src/desktopMain/kotlin/com/clauderemote/connection/MoshManager.kt").readText()
        assertTrue(mosh.indexOf("probeHostKey(server, pins)") in 0 until mosh.indexOf("ProcessBuilder(cmd)"), "mosh asks for the key first")
        val app = java.io.File(ui + "ui/App.kt").readText()
        assertTrue("HostKeyBannerColumn(onEditServer" in app)
        assertTrue("onHostKeyDecided = { sessionOrchestrator.reconnectAfterHostKey(it) }" in app)
    }

    @Test
    fun aDamagedRecordSpeaksOfDamageNotOfAChangedKey() {
        val damaged = HostKeyMismatchException("a", "A", "h:22", null, other).message!!
        assertTrue(damaged.startsWith("Saved host key is damaged"), damaged)
        for (wrong in listOf("CHANGED", "another", "intercept", "trust the new key", "Keep the saved")) {
            assertTrue(wrong !in damaged, "'$wrong' in: $damaged")
        }
    }

    @Test
    fun aChangedKeyExplainsKeepingBeforeReplacing() {
        val text = HostKeyMismatchException("a", "A", "lan.example:22", first, other).message!!
        assertTrue("at lan.example:22" in text, text)
        assertTrue(text.indexOf("Keep the saved key") in 0 until text.indexOf("confirm the new key"), text)
        assertTrue("trust the new key" !in text, text)
    }

    @Test
    fun aNetworkChangeLiftsTheBlocksAndKeepsTheKey() {
        val pins = HostKeyPins(Store())
        pins.accept("a", "A", "h:22", first)
        pins.accept("a", "A", "h:22", other)
        HostKeyPins.networkChanged()
        assertNull(pins.blocked("a", "h", 22))
        assertEquals(first, pins.saved("a"))
        assertTrue(!pins.accept("a", "A", "h:22", other), "checked again against the same key")
        val orchestrator = java.io.File("src/commonMain/kotlin/com/clauderemote/session/SessionOrchestrator.kt").readText()
        val online = orchestrator.substringAfter("override fun onNetworkAvailable() {").substringBefore("\n    }")
        assertTrue(online.indexOf("HostKeyPins.networkChanged()") in 0 until online.indexOf("openReconnectWave()"), online)
    }

    private fun server(id: String, host: String = "h", port: Int = 22) =
        SshServer(id = id, name = id, host = host, port = port, username = "u")

    @Test
    fun aCopiedKeyIsDroppedWhenTheCopyIsPointedElsewhere() {
        for (moved in listOf(server("c", host = "elsewhere"), server("c", port = 2222))) {
            val storage = ServerStorage(Store())
            storage.addServer(server("a"))
            storage.addServer(server("c"))
            storage.hostKeys.accept("a", "a", "h:22", first)
            storage.hostKeys.copy("a", "c", "h:22")
            storage.updateServer(server("c").copy(name = "renamed"))
            assertEquals(first, storage.hostKeys.saved("c"), "same address: the key stays")
            storage.updateServer(moved)
            assertNull(storage.hostKeys.saved("c"))
            assertEquals(first, storage.hostKeys.saved("a"), "the original keeps its key")
        }
    }

    @Test
    fun aKeyTheServerLearnedItselfSurvivesAnAddressChange() {
        val storage = ServerStorage(Store())
        storage.addServer(server("a"))
        storage.addServer(server("c"))
        storage.hostKeys.accept("a", "a", "h:22", first)
        storage.updateServer(server("a", host = "elsewhere"))
        assertEquals(first, storage.hostKeys.saved("a"))
        // a copy whose key the user then replaced is its own
        storage.hostKeys.copy("a", "c", "h:22")
        storage.hostKeys.trust(HostKeyMismatchException("c", "c", "h:22", first, other))
        storage.updateServer(server("c", host = "elsewhere"))
        assertEquals(other, storage.hostKeys.saved("c"))
    }

    @Test
    fun deletingAServerTakesItsRefusalAway() {
        val storage = ServerStorage(Store())
        storage.addServer(server("a"))
        storage.hostKeys.accept("a", "a", "h:22", first)
        storage.hostKeys.accept("a", "a", "h:22", other)
        storage.deleteServer("a")
        assertTrue(HostKeyPins.refusals.value.none { it.serverId == "a" })
    }

    /** JSch asks the repository before it authenticates, so a throw from there ends the probe with nothing sent. */
    @Test
    fun theProbeStopsAtTheAcceptedKey() {
        val pins = HostKeyPins(Store())
        val probe = PinRepository(pins, "a", "A", "h:22", stopAtKey = true)
        kotlin.test.assertFailsWith<HostKeyAccepted> { probe.check("h", blob("ssh-ed25519", "first")) }
        assertEquals(first, pins.saved("a"))
        assertEquals(com.jcraft.jsch.HostKeyRepository.CHANGED, probe.check("h", blob("ssh-ed25519", "other")))
        assertEquals(com.jcraft.jsch.HostKeyRepository.OK, PinRepository(pins, "a", "A", "h2:22").check("h", blob("ssh-ed25519", "first")))
        val source = java.io.File("src/commonMain/kotlin/com/clauderemote/connection/HostKeys.kt").readText()
        assertTrue("keyExchangeOnly = true)" in source.substringAfter("fun probeHostKey("))
    }

    @Test
    fun theFingerprintIsTheOpenSshOne() {
        // echo -n abc | sha256 = ba7816bf...; unpadded base64, as ssh-keygen -l prints it
        assertEquals("SHA256:ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0", PinnedHostKey("x", "YWJj").fingerprint)
    }

    @Test
    fun theSavedTypeIsOfferedFirstAndNothingIsDropped() {
        val offered = "ssh-ed25519,ecdsa-sha2-nistp256,rsa-sha2-512,rsa-sha2-256"
        assertEquals("ecdsa-sha2-nistp256,ssh-ed25519,rsa-sha2-512,rsa-sha2-256", preferSavedType(offered, "ecdsa-sha2-nistp256"))
        assertEquals("rsa-sha2-512,rsa-sha2-256,ssh-ed25519,ecdsa-sha2-nistp256", preferSavedType(offered, "ssh-rsa"))
        assertEquals(offered, preferSavedType(offered, "ssh-dss"))
    }

    @Test
    fun moshSshPinsTheSavedKeyAndStaysAsBeforeWithoutOne() {
        assertNull(moshSshCommand(22, null).command)
        assertEquals("ssh -p 2222", moshSshCommand(2222, null).command)
        val ssh = moshSshCommand(2222, first)
        val cmd = ssh.command!!
        assertTrue("StrictHostKeyChecking=yes" in cmd && "-p 2222" in cmd && "HostKeyAlgorithms=ssh-ed25519" in cmd, cmd)
        val file = ssh.knownHosts!!
        assertTrue("-o 'UserKnownHostsFile=\"${file.absolutePath}\"'" in cmd, "quoted for mosh and for ssh: $cmd")
        assertEquals("claude-remote-server ssh-ed25519 ${first.key}\n", file.readText())
        file.delete()
    }
}
