package com.clauderemote.session.service.crp.conn

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Per (install, serverId) state of the handshake that must survive the app (B0-spec §2.3, §2.5; dodatek D3 KH-18/KK-20):
 * the attempt counter `att`, incremented and DURABLY written before every HELLO, and the input epoch `ie`.
 * The implementation over `AppSettings` is celek 2; [CrpKeyValueStore] is the shape it takes.
 */
internal interface CrpAttemptStore {
    /** The next `att` for [serverId]; returns only after the new value is durably stored. Never on the main thread. */
    suspend fun nextAttempt(serverId: String): Long

    /** The `ie` of [serverId] (16 hex): created and stored on first use, the same afterwards. */
    suspend fun inputEpoch(serverId: String): String
}

/** Identities of the handshake (B0-spec §2.3). */
internal object CrpIds {
    /** First 16 hex of SHA-256 of the client's `serverId`: the daemon keys a connection by `(dev, link)`. */
    fun link(serverId: String): String =
        MessageDigest.getInstance("SHA-256").digest(serverId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)

    /** The device key from `AppSettings.installId`: at most 64 characters `[A-Za-z0-9._-]`. */
    fun dev(installId: String): String =
        installId.filter { it.isLetterOrDigit() && it.code < 128 || it == '.' || it == '_' || it == '-' }
            .take(64).ifEmpty { "device" }
}

/**
 * [CrpAttemptStore] over a key-value store: one key per value and server (never a shared JSON blob), the increment
 * under a mutex per server, the write through [writeSync] (on Android `putStringSync` = `commit`, not `apply`) on [io].
 */
internal class CrpKeyValueStore(
    private val read: (String) -> String?,
    private val writeSync: (String, String) -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val randomHex16: () -> String = {
        ByteArray(8).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    },
) : CrpAttemptStore {
    /**
     * B2a E4 (KHC-08): the mutex per server is the PROCESS's, not this instance's — a recreated activity builds a new
     * orchestrator and a new store over the same preferences while the old one may still be closing; two increments must
     * never read the same `att`.
     */
    private fun lock(serverId: String) = LOCKS.getOrPut(serverId) { Mutex() }

    override suspend fun nextAttempt(serverId: String): Long = withContext(io) {
        lock(serverId).withLock {
            val key = attKey(serverId)
            val next = (read(key)?.toLongOrNull() ?: 0L) + 1
            writeSync(key, next.toString())
            next
        }
    }

    override suspend fun inputEpoch(serverId: String): String = withContext(io) {
        lock(serverId).withLock {
            val key = ieKey(serverId)
            read(key)?.takeIf { IE.matches(it) } ?: randomHex16().also { writeSync(key, it) }
        }
    }

    companion object {
        private val LOCKS = ConcurrentHashMap<String, Mutex>()
        private val IE = Regex("[0-9a-f]{16}")
        fun attKey(serverId: String) = "crp.att." + CrpIds.link(serverId)
        fun ieKey(serverId: String) = "crp.ie." + CrpIds.link(serverId)
    }
}
