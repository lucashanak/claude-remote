package com.clauderemote.session.service.crp.pair

import com.clauderemote.session.service.crp.carrier.KeyPin
import com.clauderemote.session.service.crp.conn.CrpIds
import com.clauderemote.storage.KeyValueStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap

/**
 * That this device is paired with a server. Holds nothing secret: pins are of public keys. It is worth something only as
 * long as the app holds the server to the same SSH key it was made under, and with the device key it names.
 */
@Serializable
internal data class PairingRecord(
    val server: String,
    /** The SSH fingerprint (`SHA256:…`) the pairing went over. */
    val ssh: String,
    /** The pin of the server's network key. Comes from `pair` only. */
    val pin: String,
    val addr: String,
    /** The name the server knows this device's key under; HELLO must say the same. */
    val dev: String,
    val ownPin: String,
    val on: Boolean,
    val comparedWith: ComparedWith,
    val comparedAt: Long,
) {
    fun compared() = ComparedSsh(server, ssh, comparedWith, comparedAt)

    internal fun valid(serverId: String): Boolean = server == serverId && ssh.startsWith("SHA256:") &&
        KeyPin.isPin(pin) && KeyPin.isPin(ownPin) && NetInput.isAddr(addr) && NetInput.isDev(dev)
}

/** What a list read just now says about a saved pairing. */
internal enum class PairingCheck {
    /** The server still has the paired key, and its list names this device or cannot be read; its address was taken over. */
    HOLDS,

    /** The server has another key or none any more: only a new pairing helps. */
    OTHER_KEY,

    /**
     * The server has the paired key, but its whole list does not name this device (any more): offer a new pairing. The
     * record stays, only the user ends a pairing.
     */
    NOT_LISTED,

    /** Not paired, the list is of another server, or it does not tell (no list, a directory or key that cannot be read): nothing to offer. */
    UNKNOWN,
}

/** What [listed], a list of this record's server, says about it. */
internal fun PairingRecord.checked(listed: NetAnswer): PairingCheck = when {
    listed.result != NetResult.LISTED -> PairingCheck.UNKNOWN
    listed.pin == pin -> if (listed.devicesKnown && listed.devices.none(::isOwn)) PairingCheck.NOT_LISTED else PairingCheck.HOLDS
    // the key is gone for sure only when its file is; `bad` is something to put right at the server
    listed.pin != null || listed.files["key"] == "missing" -> PairingCheck.OTHER_KEY
    else -> PairingCheck.UNKNOWN
}

/** [line] of the server's list is this pairing's: the same key under the same name. */
internal fun PairingRecord.isOwn(line: NetDevice): Boolean = line.pin == ownPin && line.dev == dev

/**
 * The pairings of this device, one entry of [store] per server: the name it goes by there and the pairing, in one write.
 * Blocking; not on the main thread. A write that fails throws and changes nothing.
 */
internal class PairingStore(
    private val store: KeyValueStore,
    private val installId: String,
    /** The fingerprint of the SSH key saved for a server right now, null = none (or it cannot be read). */
    private val sshNow: (String) -> String?,
) {
    @Serializable
    private data class Entry(val v: Int, val dev: String, val paired: PairingRecord?)

    /**
     * The pairing with [serverId] under the device key [key], or null = not paired: nothing saved, damaged, of a later
     * version, made under another SSH key, or without the device key it names (a phone restored from another one).
     */
    fun paired(serverId: String, key: DeviceKeyState): PairingRecord? = synchronized(LOCK) {
        entry(serverId)?.paired?.takeIf { it.ssh == sshNow(serverId) && key is DeviceKeyState.Ready && key.pin == it.ownPin }
    }

    /** There is or was a pairing with [serverId]: only then does anything beside [dev] matter. Looks at nothing but the store. */
    fun known(serverId: String): Boolean = store.getString(key(serverId), "").isNotEmpty()

    /** A pairing with [serverId] is saved, whether or not it counts; not any more once it was forgotten. */
    fun saved(serverId: String): Boolean = synchronized(LOCK) { entry(serverId)?.paired != null }

    /** There was a pairing, but it does not count any more (see [paired]): "pair again", never "paired". */
    fun lapsed(serverId: String, key: DeviceKeyState): Boolean = synchronized(LOCK) {
        entry(serverId)?.paired != null && paired(serverId, key) == null && !unchecked(serverId, key)
    }

    /** There is a pairing, but whether it counts cannot be told right now: "cannot be checked now", neither "paired" nor "pair again". */
    fun unchecked(serverId: String, key: DeviceKeyState): Boolean = synchronized(LOCK) {
        entry(serverId)?.paired != null && (sshNow(serverId) == null || key is DeviceKeyState.Failed && key.why.passing)
    }

    /** Counts what the user did to the pairing with [serverId] beside a pairing that is just running: switching off ([setOn]) and [forget]. */
    fun changes(serverId: String): Int = synchronized(LOCK) { CHANGES[serverId] ?: 0 }

    /** False = not saved, for the user has switched off or forgotten this pairing since [changes] was read. */
    fun save(record: PairingRecord, changes: Int): Boolean = synchronized(LOCK) {
        require(record.valid(record.server)) { "not a pairing" }
        if (changes(record.server) != changes) return false
        write(record.server, record.dev, record)
        true
    }

    /**
     * False = there is no pairing to switch, nothing was written. Switching off needs no [key]: it must work also while the
     * key cannot be read or another SSH key is saved, for either may pass and the pairing would count again, switched on. Switching on
     * is also refused when the user has switched off or forgotten this pairing since [changes] was read.
     */
    fun setOn(serverId: String, key: DeviceKeyState, on: Boolean, changes: Int = changes(serverId)): Boolean = synchronized(LOCK) {
        if (!on) count(serverId) else if (changes(serverId) != changes) return false
        val record = (if (on) paired(serverId, key) else entry(serverId)?.paired) ?: return false
        if (!on || !record.on) write(serverId, record.dev, record.copy(on = on))
        true
    }

    /**
     * Ends the pairing on this device; the name stays, the server knows the unfinished work by it. What this version cannot
     * read goes as well, name and all: a later version would find its pairing again.
     */
    fun forget(serverId: String) = synchronized(LOCK) {
        count(serverId)
        if (store.getString(key(serverId), "").isNotEmpty()) write(serverId, dev(serverId), null)
    }

    /** [listed] has to be asked for after the last pairing and the last `on`: an older one speaks of a state that is gone. */
    fun refresh(serverId: String, key: DeviceKeyState, listed: NetAnswer): PairingCheck = synchronized(LOCK) {
        if (listed.server != serverId) return PairingCheck.UNKNOWN
        val record = paired(serverId, key) ?: return PairingCheck.UNKNOWN
        record.checked(listed).also {
            if (it == PairingCheck.HOLDS && listed.addr != null && listed.addr != record.addr) write(serverId, record.dev, record.copy(addr = listed.addr))
        }
    }

    /**
     * The name this device goes by at [serverId], over SSH as well as directly: the one of the last finished pairing. A
     * new phone set up from an old one has the same install id, so a pairing may have given it a name of its own.
     */
    fun dev(serverId: String): String = synchronized(LOCK) { entry(serverId)?.dev ?: CrpIds.dev(installId) }

    private fun entry(serverId: String): Entry? {
        val raw = store.getString(key(serverId), "")
        if (raw.isEmpty()) return null
        val e = try {
            json.decodeFromString<Entry>(raw)
        } catch (_: Exception) {
            return null
        }
        return e.takeIf { it.v == VERSION && NetInput.isDev(it.dev) && (it.paired == null || (it.paired.valid(serverId) && it.paired.dev == it.dev)) }
    }

    private fun write(serverId: String, dev: String, record: PairingRecord?) =
        store.putStringOrThrow(key(serverId), json.encodeToString(Entry(VERSION, dev, record)))

    private fun count(serverId: String) { CHANGES[serverId] = changes(serverId) + 1 }

    companion object {
        private const val VERSION = 1

        // of the process, not of an instance: a recreated activity has another one over the same store
        private val LOCK = Any()
        private val CHANGES = ConcurrentHashMap<String, Int>()

        // strict: a field this version does not know makes the entry one of a later version
        private val json = Json

        fun key(serverId: String) = "crp.pair." + CrpIds.link(serverId)
    }
}
