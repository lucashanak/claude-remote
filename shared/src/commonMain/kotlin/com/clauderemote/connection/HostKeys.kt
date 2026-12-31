package com.clauderemote.connection

import com.clauderemote.model.ServerTransport
import com.clauderemote.model.SshServer
import com.clauderemote.storage.KeyValueStore
import com.clauderemote.util.FileLogger
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.Base64

/** A server's public host key: its type and the whole key blob (base64). */
@Serializable
data class PinnedHostKey(val type: String, val key: String) {
    /** The OpenSSH form (`SHA256:…`), comparable with `ssh-keygen -lf` on the server. */
    val fingerprint: String get() = "SHA256:" + Base64.getEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(Base64.getDecoder().decode(key)))

    companion object {
        /** From an SSH wire blob, which starts with the length-prefixed key type. */
        fun of(blob: ByteArray): PinnedHostKey {
            val length = if (blob.size < 4) 0 else
                blob.take(4).fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) }
            val type = if (length in 1..(blob.size - 4)) String(blob, 4, length, Charsets.US_ASCII) else "unknown"
            return PinnedHostKey(type, Base64.getEncoder().encodeToString(blob))
        }
    }
}

/**
 * The server's key was not accepted: it differs from the saved one, or (with [saved] null) the saved one cannot be read.
 * Nothing was sent past the key exchange. [address] is the route that showed [offered].
 */
class HostKeyMismatchException(
    val serverId: String,
    val serverName: String,
    val address: String,
    val saved: PinnedHostKey?,
    val offered: PinnedHostKey,
    /** A fail-fast repeat of a refusal already reported (no connection was made). */
    val repeat: Boolean = false,
) : JSchException(
    if (saved == null) {
        "Saved host key is damaged: \"$serverName\" - not connecting. The record on this device cannot be read. " +
            "$address offers ${offered.type} ${offered.fingerprint}. Compare it in Edit server, then save it again."
    } else {
        "Host key of \"$serverName\" has CHANGED at $address - not connecting. On an unfamiliar network? Keep the saved " +
            "key: the address may belong to another machine there, or someone is intercepting. Reinstalled the server " +
            "yourself? Compare the fingerprint in Edit server, then confirm the new key. " +
            "Saved ${saved.type} ${saved.fingerprint}, offered ${offered.type} ${offered.fingerprint}."
    }
) {
    internal fun again() = HostKeyMismatchException(serverId, serverName, address, saved, offered, repeat = true)
}

/** `host:port`, the unit a refusal blocks. */
internal fun hostKeyAddress(host: String, port: Int): String = "$host:$port"

/**
 * The saved host keys, one per SERVER (its id, so every route to it - LAN, Tailscale, Cloudflare - is held to it).
 * The first key seen is saved without asking; afterwards only that key is accepted. A refusal blocks further connects
 * to that server AT THAT ADDRESS without touching the network until [trust] or [retry] (or an app restart); its other
 * routes may still be tried, against the same key.
 */
class HostKeyPins(private val store: KeyValueStore) {

    /** The saved key, or null when there is none OR it cannot be read ([damaged] tells them apart). */
    fun saved(serverId: String): PinnedHostKey? = synchronized(lock) { read(serverId).key }

    fun damaged(serverId: String): Boolean = synchronized(lock) { read(serverId).damaged }

    /** The newest refusal of [serverId] that still blocks a route, or null. */
    fun mismatch(serverId: String): HostKeyMismatchException? = refusals.value.lastOrNull { it.serverId == serverId }

    /** The refusal that blocks [serverId] at [host]:[port], or null. */
    fun blocked(serverId: String, host: String, port: Int): HostKeyMismatchException? =
        hostKeyAddress(host, port).let { a -> refusals.value.lastOrNull { it.serverId == serverId && it.address == a } }

    /** No route the app may take to [server] is left open: retrying cannot help until the user decides. */
    fun blocksEveryRoute(server: SshServer): Boolean {
        val routes = if (server.transport == ServerTransport.CLOUDFLARE) listOf(server)
        else listOf(server.forTransport(ServerTransport.TAILSCALE), server)
        return routes.all { blocked(server.id, it.host, it.port) != null }
    }

    /**
     * The user's explicit decision in the server editor: save the very key that was refused and shown. Whatever still runs to
     * that server under another key is closed ([HostKeyLinks]), in the background.
     */
    fun trust(refusal: HostKeyMismatchException) {
        synchronized(lock) {
            save(refusal.serverId, refusal.offered)
            unblock(refusal.serverId)
            FileLogger.log(TAG, "Host key of ${refusal.serverName} replaced by the user: ${refusal.offered.type} ${refusal.offered.fingerprint}")
        }
        HostKeyLinks.closeOthers(refusal.serverId, refusal.offered) // after the save: see connectVerified
    }

    /** Lift the blocks and keep the saved key (the user left the network that showed the other one). */
    fun retry(serverId: String) = synchronized(lock) { unblock(serverId) }

    /**
     * A duplicated server entry is the same box: its copy is held to the same key, for as long as it points at the same
     * [address] (`host:port`) - see [serverEdited].
     */
    fun copy(fromServerId: String, toServerId: String, address: String) = synchronized(lock) {
        val raw = store.getString(PREFIX + fromServerId, "")
        if (raw.isNotEmpty()) {
            store.putStringSync(PREFIX + toServerId, raw)
            store.putStringSync(COPIED + toServerId, address)
        }
    }

    /**
     * A saved server entry. Only a key COPIED from another entry is dropped when host or port change (the entry is now
     * another machine); a key this entry learned itself stays.
     */
    fun serverEdited(serverId: String, address: String) = synchronized(lock) {
        val copiedFor = store.getString(COPIED + serverId, "")
        if (copiedFor.isNotEmpty() && copiedFor != address) {
            store.putStringSync(PREFIX + serverId, "")
            store.putStringSync(COPIED + serverId, "")
            unblock(serverId)
        }
    }

    /** A deleted server entry takes its refusals (and their banner) with it. */
    fun serverDeleted(serverId: String) = synchronized(lock) { unblock(serverId) }

    /** True = [offered] may be used: it is the saved key, or there was none and it is saved now. */
    internal fun accept(serverId: String, serverName: String, address: String, offered: PinnedHostKey): Boolean = synchronized(lock) {
        val record = read(serverId)
        when {
            record.key == offered -> true
            record.key == null && !record.damaged -> {
                save(serverId, offered)
                FileLogger.log(TAG, "Host key of $serverName saved: ${offered.type} ${offered.fingerprint}")
                true
            }
            else -> {
                val refusal = HostKeyMismatchException(serverId, serverName, address, record.key, offered)
                blockedFlow.value = blockedFlow.value.filterNot { it.serverId == serverId && it.address == address } + refusal
                FileLogger.log(TAG, refusal.message.orEmpty())
                false
            }
        }
    }

    private fun unblock(serverId: String) { blockedFlow.value = blockedFlow.value.filterNot { it.serverId == serverId } }

    private class Record(val key: PinnedHostKey?, val damaged: Boolean)

    /** One record per server, so a damaged one takes no other server with it. Empty = never saved. */
    private fun read(serverId: String): Record {
        val raw = store.getString(PREFIX + serverId, "")
        if (raw.isEmpty()) return Record(null, damaged = false)
        val key = try {
            json.decodeFromString<PinnedHostKey>(raw)
                .takeIf { PinnedHostKey.of(Base64.getDecoder().decode(it.key)) == it }
        } catch (e: Exception) {
            null
        }
        if (key == null) FileLogger.log(TAG, "Saved host key of $serverId is unreadable - refusing until it is saved again")
        return Record(key, damaged = key == null)
    }

    /** A key saved for this entry itself is no longer a copied one. */
    private fun save(serverId: String, key: PinnedHostKey) {
        store.putStringSync(PREFIX + serverId, json.encodeToString(key))
        if (store.getString(COPIED + serverId, "").isNotEmpty()) store.putStringSync(COPIED + serverId, "")
    }

    companion object {
        private const val TAG = "HostKeys"
        internal const val PREFIX = "host_key_pin_"
        private const val COPIED = "host_key_copied_"
        private val json = Json { ignoreUnknownKeys = true }
        private val lock = Any()
        private val blockedFlow = MutableStateFlow<List<HostKeyMismatchException>>(emptyList())

        /** Every route blocked right now, for the UI. */
        val refusals: StateFlow<List<HostKeyMismatchException>> = blockedFlow

        /**
         * The pins of the app's store, for the connect sites that are handed no storage.
         * [com.clauderemote.storage.ServerStorage] binds it when it is created, before any connect; unbound, nothing
         * connects.
         */
        @Volatile var current: HostKeyPins? = null
            private set

        fun bind(store: KeyValueStore) { current = HostKeyPins(store) }

        internal fun unbind() { current = null }

        /**
         * The device changed networks: what answered at an address before may not be what answers now, so every refusal
         * is lifted and the next connect is checked again against the same saved key.
         */
        fun networkChanged() = clearBlocks()

        /** The blocks are process-wide: a test that reuses a server id starts clean with this. */
        internal fun clearBlocks() = synchronized(lock) { blockedFlow.value = emptyList() }
    }
}

/** One connect's view of the pins. JSch asks [check] after the key exchange and before any authentication. */
/** Ends a key-exchange-only connect once the key is accepted, before JSch starts to authenticate. */
internal class HostKeyAccepted : RuntimeException()

internal class PinRepository(
    private val pins: HostKeyPins,
    private val serverId: String,
    private val serverName: String,
    private val address: String,
    private val stopAtKey: Boolean = false,
) : HostKeyRepository {
    override fun check(host: String?, key: ByteArray): Int {
        if (!pins.accept(serverId, serverName, address, PinnedHostKey.of(key))) return HostKeyRepository.CHANGED
        if (stopAtKey) throw HostKeyAccepted()
        return HostKeyRepository.OK
    }

    override fun add(hostkey: HostKey?, ui: UserInfo?) {}
    override fun remove(host: String?, type: String?) {}
    override fun remove(host: String?, type: String?, key: ByteArray?) {}
    override fun getKnownHostsRepositoryID(): String = "claude-remote"
    override fun getHostKey(): Array<HostKey> = emptyArray()
    override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
}

/** The signature algorithms under which a key of [type] is offered in the key exchange. */
private fun algorithmsOf(type: String): List<String> =
    if (type == "ssh-rsa") listOf("rsa-sha2-512", "rsa-sha2-256", "ssh-rsa") else listOf(type)

/** [offered] with the saved key's algorithms moved to the front, so a server with several keys shows the saved one. */
internal fun preferSavedType(offered: String, savedType: String): String {
    val all = offered.split(",")
    val first = algorithmsOf(savedType).filter { it in all }
    return (first + (all - first.toSet())).joinToString(",")
}

/**
 * The ONLY way this app connects a JSch session: the server's host key is checked against the saved one before any
 * password, signature or input leaves. Throws [HostKeyMismatchException] on another key, and at once - without a
 * connection - while an earlier mismatch of this server at this address is undecided.
 */
internal fun Session.connectVerified(
    serverId: String,
    serverName: String,
    timeoutMs: Int,
    pins: HostKeyPins? = HostKeyPins.current,
    /** Stop with [HostKeyAccepted] once the key is accepted: nothing is authenticated. */
    keyExchangeOnly: Boolean = false,
) {
    if (pins == null) throw JSchException("The store of saved host keys is not open - not connecting")
    pins.blocked(serverId, host, port)?.let { throw it.again() }
    setConfig("StrictHostKeyChecking", "yes")
    hostKeyRepository = PinRepository(pins, serverId, serverName, hostKeyAddress(host, port), keyExchangeOnly)
    pins.saved(serverId)?.let { setConfig("server_host_key", preferSavedType(getConfig("server_host_key"), it.type)) }
    try {
        connect(timeoutMs)
    } catch (e: JSchException) {
        // JSch only says "HostKey has been changed"; the refusal carries both fingerprints.
        val refusal = pins.blocked(serverId, host, port) ?: throw e
        try { disconnect() } catch (_: Exception) {}
        throw refusal
    }
    // the user may have accepted another key since ours was checked: whoever saves it ends the links registered by then
    HostKeyLinks.register(this, serverId)
    val now = pins.saved(serverId)
    if (now != null && HostKeyLinks.keyOf(this) != now) {
        try { disconnect() } catch (_: Exception) {}
        throw JSchException("The saved host key of \"$serverName\" was replaced while connecting")
    }
}

/**
 * The key exchange alone, with no credentials: saves the server's key on a first contact and throws
 * [HostKeyMismatchException] on another one. For a client that authenticates by itself (the desktop mosh bootstrap).
 * Any other failure (authentication, an alias only the system ssh knows) is not reported; the saved key, if any, tells.
 */
internal fun probeHostKey(server: SshServer, pins: HostKeyPins, timeoutMs: Int = 10_000) {
    val session = JSch().getSession(server.username, server.host, server.port)
    try {
        session.connectVerified(server.id, server.name, timeoutMs, pins, keyExchangeOnly = true)
    } catch (e: HostKeyAccepted) {
        // the key is the saved one (or is saved now): done, without an authentication attempt in sshd's log
    } catch (e: HostKeyMismatchException) {
        throw e
    } catch (e: JSchException) {
        FileLogger.log("HostKeys", "Host key probe of ${server.name} ended: ${e.message}")
    } finally {
        session.disconnect()
    }
}
