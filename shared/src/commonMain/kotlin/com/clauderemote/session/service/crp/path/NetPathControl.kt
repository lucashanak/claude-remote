package com.clauderemote.session.service.crp.path

import kotlinx.coroutines.flow.StateFlow

/** Why a server's crd connection takes the path it takes. [wire] is a word for the log; none of them names an address or a key. */
internal enum class NetPathWhy(val wire: String) {
    /** Nothing is known yet: no connection since the start of the app. */
    NONE("none"),

    /** `crd-net` is off for this server. */
    FLAG_OFF("flag-off"),

    /** No pairing that counts right now, or it is switched off on this device. */
    NOT_PAIRED("not-paired"),

    /** The direct path carries the connection. */
    DIRECT("direct"),

    /** The last direct attempt found nobody, or was too slow. A rest; time, another network or the foreground end it. */
    UNREACHABLE("unreachable"),

    /** Somebody answered, but not as this server's crd does, or it does not want this device. A longer rest. */
    TURNED_AWAY("turned-away"),

    /** Another key at that address. Closed until [NetPathControl.userDecided]; it may be another machine in a foreign network. */
    OTHER_KEY("other-key"),

    /** Direct connections were lost, or went silent, too often. A rest. */
    FELL("fell"),

    /** This device has no TLS 1.3. For good. */
    UNSUPPORTED("unsupported"),

    /** Allowed, but not used: too many attempts or changes of the path lately, the app was in the background, or not asked yet. */
    WAITS("waits"),
}

/** [path] = what carries the connection now, null = no connection is up. [sinceMs] = the device's wall clock when this became so. */
internal data class NetPathState(val path: CrpPath?, val why: NetPathWhy, val sinceMs: Long)

/**
 * What whoever pairs devices may ask of the running crd connections. Every operation may be called at any time, also for a server
 * without a connection or without a pairing, and again: then it does nothing. None of them starts a connection, ends crd over
 * SSH for good or touches a terminal's tab. They do not block the caller's thread; the store is read and written on IO.
 */
internal interface NetPathControl {
    /** The path of [serverId] and why. Never completes; the same flow for every call. */
    fun state(serverId: String): StateFlow<NetPathState>

    /**
     * The saved pairing has changed (switched on or off, forgotten, paired, another address or SSH key): call it AFTER the change
     * is saved. A direct connection the pairing no longer allows ends, and crd comes back over SSH. Another address ends the rest of a
     * path where nobody answered. [denied] = a list read over SSH
     * says that the server has another key or does not name this device: the direct connection ends whatever the saved
     * pairing says, and the direct path rests, also when nothing is connected.
     */
    suspend fun recheck(serverId: String, denied: Boolean = false)

    /**
     * The name of this device at [serverId] (`PairingStore.dev`) has changed: call it AFTER the new one is saved. A connection
     * that said another name ends and is made again under the new one, once what was typed over the old one can no longer be
     * written. When it said this name already and runs over SSH (the first pairing), it moves to the direct path as soon as that answers and
     * nothing is under way. Else it does nothing, so a repeated call costs nothing. Returns at once.
     */
    suspend fun reconnect(serverId: String)

    /**
     * The user wants the direct path (again): after a mismatch he has seen, after switching it on, after a new pairing. Lifts
     * the refusal, every rest and the spacing of the looks; for a minute nobody at the address is asked again after seconds, twice. Throws when that cannot be saved, also before the app is attached; then nothing has changed.
     */
    suspend fun userDecided(serverId: String)
}
