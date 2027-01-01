package com.clauderemote.session.service.crp.pair

import com.clauderemote.session.service.crp.path.NetPathControl
import com.clauderemote.session.service.crp.path.NetPathState
import com.clauderemote.session.service.crp.path.pairing
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** What this device's pairing with a server is worth right now. */
internal enum class NetPaired {
    /** Not paired. */
    NO,

    /** Paired; [NetPairingState.record] says whether it is switched on. */
    YES,

    /** There was a pairing that does not count any more: offer a new one. */
    LAPSED,

    /** There is a pairing, but it cannot be checked now: offer nothing but switching off. Without [NetPairingState.ssh] connect over SSH first. */
    UNCHECKED,

    /** This device can hold no key: SSH only. */
    UNSUPPORTED,
}

/**
 * [ssh] = the fingerprint of the saved SSH key, the one the user compares; null = connect over SSH first. [running] = a pairing is under
 * way. [check] = what the server last said about [record] since the start of the app, null = nothing: with [PairingCheck.OTHER_KEY] and
 * [PairingCheck.NOT_LISTED] the pairing is saved here, but does not work any more. [ownPin] = the key of this device, by which its line
 * of the server's list is known also without a pairing; null = it has none that can be read.
 */
internal data class NetPairingState(
    val paired: NetPaired, val record: PairingRecord?, val ssh: String?, val running: Boolean, val check: PairingCheck?, val ownPin: String? = null,
)

/** Saved here, but the server has said that it does not count any more. */
internal val NetPairingState.void: Boolean get() = paired == NetPaired.YES && (check == PairingCheck.OTHER_KEY || check == PairingCheck.NOT_LISTED)

/** The server's [list] and what it [says][check] about this device's pairing; already acted upon. */
internal data class NetList(val list: NetAnswer, val check: PairingCheck)

/** What became of a change on this device. */
internal enum class NetSaved {
    DONE,

    /** No pairing that counts: offer a new one. */
    NOT_PAIRED,

    /** There is a pairing, but it cannot be checked now, see [NetPaired.UNCHECKED]. Nothing was changed. */
    UNCHECKED,

    /** The pairing stays switched as it was. */
    NOT_SAVED,

    /** Not switched on: the user has switched off or forgotten the pairing meanwhile, and the later word counts. */
    OVERTAKEN,
}

/** `settle` of [Pairing]. */
internal typealias NetSettle = suspend (serverId: String, hostKey: String, dev: String) -> String?

/**
 * For as long as the app starts no operations that crd remembers by the name of the device: nothing can be unfinished, so no
 * server is asked. The first production use of `OpClient` has to bring the real one and delete this (`NetPairingSettleTest`).
 */
internal val NOTHING_UNFINISHED: NetSettle = { _, hostKey, _ -> hostKey }

/**
 * Everything a screen needs for direct connections, for all servers. The commands go over the server's SSH, never through crd.
 * What changes a pairing also tells [path], after the change is saved. Nothing blocks the caller's thread; the questions of
 * [pair] come on a background one.
 *
 * The first device: [compared], [serverOn] with a list from [devices], then [pair]. A command returns null when the user has
 * not compared the saved SSH key: ask for [compared] and call again.
 */
internal class NetPairingService(
    private val keys: DeviceKeys,
    private val records: PairingStore,
    /** The fingerprint of the SSH key saved for a server right now, null = none (or it cannot be read). */
    private val sshNow: (String) -> String?,
    private val exec: NetExec,
    private val path: NetPathControl,
    private val settle: NetSettle = NOTHING_UNFINISHED,
    private val now: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val randomDev: () -> String = { "d-" + UUID.randomUUID() },
    private val log: (String) -> Unit = { FileLogger.log("CRP", it) },
) {
    /** The user's comparisons since the app was started. Each counts only for the fingerprint it was made of. */
    private val words = ConcurrentHashMap<String, ComparedSsh>()

    suspend fun state(serverId: String): NetPairingState = withContext(io) {
        val key = keys.read()
        val record = records.paired(serverId, key)
        val paired = when {
            record != null -> NetPaired.YES
            key == DeviceKeyState.Unsupported -> NetPaired.UNSUPPORTED
            records.unchecked(serverId, key) -> NetPaired.UNCHECKED
            records.lapsed(serverId, key) -> NetPaired.LAPSED
            else -> NetPaired.NO
        }
        NetPairingState(paired, record, sshNow(serverId), serverId in PAIRING, record?.let(::said), (key as? DeviceKeyState.Ready)?.pin)
    }

    fun path(serverId: String): StateFlow<NetPathState> = path.state(serverId)

    /** The user's word that [fingerprint] is the server's own ([PairTexts.COMPARE]). */
    fun compared(serverId: String, fingerprint: String, with: ComparedWith) {
        words[serverId] = ComparedSsh(serverId, fingerprint, with, now())
    }

    /**
     * Pairs this device, see [Pairing]. A comparison made since the start of the app is not asked for again. Cancelling it ends the
     * pairing, but what was saved by then is told to [path] all the same. [saved] is called as soon as the pairing is saved: from then on
     * there is nothing left to cancel.
     */
    suspend fun pair(serverId: String, name: String, ask: PairQuestions, saved: () -> Unit = {}): PairEnd = withContext(io) {
        if (!PAIRING.add(serverId)) return@withContext PairEnd.AlreadyRunning
        try {
            changing(serverId) {
                val changes = records.changes(serverId)
                val onePairing = Pairing(keys, records, sshNow, exec, Once(serverId, ask), settle, now, io, randomDev)
                try {
                    onePairing.run(serverId, name).also { log("CRP $serverId net pairing ended: ${spoken(it)}") }
                } finally {
                    if (onePairing.saved) {
                        saved()
                        withContext(NonCancellable) { tell(serverId, changes) }
                    }
                }
            }
        } finally {
            PAIRING -= serverId
        }
    }

    /** A new pairing was saved. The user may have switched it off or forgotten it since: that lifts no refusal, but the name stays. */
    private suspend fun tell(serverId: String, changes: Int) {
        if (records.changes(serverId) == changes) decided(serverId) // a refusal is of the old pairing, so one that stays does not matter
        path.recheck(serverId)
        // crd opens its port for the first device, and lets any new one in, only once it has looked at its list again; a probe before
        // that finds nobody, and the direct path would rest for minutes right after the pairing
        delay(ENTRY_NOTICES_MS)
        path.reconnect(serverId)
    }

    /** A pairing with [serverId] is saved here, whether or not it still counts. Looks at nothing but the store, so it asks no keystore. */
    fun saved(serverId: String): Boolean = records.saved(serverId)

    /** Asks for the comparison only when the user has not made it yet. */
    private inner class Once(private val serverId: String, private val ask: PairQuestions) : PairQuestions by ask {
        override suspend fun compared(fingerprint: String): ComparedWith? = word(serverId, fingerprint)?.with
            ?: ask.compared(fingerprint)?.also { compared(serverId, fingerprint, it) }
    }

    /**
     * Whether this device uses its pairing. Switching off needs neither the key nor a pairing that counts, and wins over a pairing that
     * is running; the connection comes back over SSH.
     */
    suspend fun setOn(serverId: String, on: Boolean): NetSaved = saved(serverId, now = on) {
        val changes = records.changes(serverId) // first of all: what the user does from here on is the later word
        val key = if (on) keys.read() else DeviceKeyState.Missing
        val end = when {
            on && records.paired(serverId, key) == null -> if (records.unchecked(serverId, key)) NetSaved.UNCHECKED else NetSaved.NOT_PAIRED
            // before the switch: what is reported as not saved must not be on
            on && !decided(serverId) -> NetSaved.NOT_SAVED
            records.setOn(serverId, key, on, changes) -> NetSaved.DONE
            !on -> NetSaved.NOT_PAIRED
            records.changes(serverId) != changes -> NetSaved.OVERTAKEN
            // nobody switched it off: the pairing stopped counting meanwhile, e.g. another SSH key was saved
            else -> if (records.unchecked(serverId, key)) NetSaved.UNCHECKED else NetSaved.NOT_PAIRED
        }
        log("CRP $serverId net switched ${if (on) "on" else "off"}: $end")
        end
    }

    /**
     * Ends the pairing on this device only; the server lists it until [revoke]. Also for a server that was removed from the app. False =
     * not saved, the pairing still counts.
     */
    suspend fun forget(serverId: String): Boolean = saved(serverId) {
        words -= serverId
        records.forget(serverId)
        log("CRP $serverId net forgotten")
        NetSaved.DONE
    } == NetSaved.DONE

    /** The user wants the direct path back after a mismatch, and now. False = not saved, nothing has changed. */
    suspend fun userDecided(serverId: String): Boolean = withContext(NonCancellable + io) { decided(serverId).also { if (it) path.reconnect(serverId) } }

    /**
     * The change and the word about it belong together: a screen that is closed meanwhile cuts neither off. [now] = the direct path is tried
     * at once, not only with the next connection.
     */
    private suspend fun saved(serverId: String, now: Boolean = false, change: suspend () -> NetSaved): NetSaved = withContext(NonCancellable + io) {
        val end = try {
            change()
        } catch (_: java.io.IOException) {
            log("CRP $serverId net change not saved")
            NetSaved.NOT_SAVED
        }
        if (end != NetSaved.OVERTAKEN) path.recheck(serverId) // else whoever came later tells
        if (now && end == NetSaved.DONE) path.reconnect(serverId)
        end
    }

    private suspend fun decided(serverId: String): Boolean = try {
        path.userDecided(serverId)
        true
    } catch (_: java.io.IOException) {
        log("CRP $serverId net decision not saved")
        false
    }

    /**
     * The server's list. When it says that this pairing is void, the direct connection ends; an address it names is taken over.
     * A list that crossed another command says nothing about the pairing ([PairingCheck.UNKNOWN]).
     */
    suspend fun devices(serverId: String): NetList? = withContext(io) {
        val admin = admin(serverId) ?: return@withContext null
        val turn = turn(serverId)
        val list = admin.list()
        // a screen that is closed now must not part what the list changes from the word about it: the next list would find no change
        withContext(NonCancellable) { NetList(list, taken(serverId, list, turn)) }
    }

    private suspend fun taken(serverId: String, list: NetAnswer, turn: Turn): PairingCheck {
        val key = keys.read()
        var moved = false
        val check = synchronized(TURNS) {
            if (turn.running > 0 || turn(serverId) != turn) return@synchronized PairingCheck.UNKNOWN
            val was = records.paired(serverId, key)
            try {
                records.refresh(serverId, key, list).also {
                    moved = records.paired(serverId, key) != was
                    if (was != null && it != PairingCheck.UNKNOWN) SAID[serverId] = was.pairing() to it
                }
            } catch (_: java.io.IOException) {
                log("CRP $serverId net address not saved")
                PairingCheck.UNKNOWN
            }
        }
        if (check == PairingCheck.OTHER_KEY || check == PairingCheck.NOT_LISTED) {
            log("CRP $serverId net list says $check")
            path.recheck(serverId, denied = true)
        } else if (moved) {
            path.recheck(serverId)
        }
        return check
    }

    /** What the server last said about [record]; about an earlier pairing it does not count. */
    private fun said(record: PairingRecord): PairingCheck? = SAID[record.server]?.takeIf { it.first == record.pairing() }?.second

    /** Opens the server's entry for all paired devices. [seen] = the list that was on the screen when the user decided, see [NetAdmin.on]. */
    suspend fun serverOn(serverId: String, addr: String, seen: NetAnswer): NetOutcome? = command(serverId) { it.on(addr, seen) }

    /** Closes the server's entry for all devices. */
    suspend fun serverOff(serverId: String): NetOutcome? = command(serverId) { it.off() }

    /** Takes [device], a line of the list, off the server's list; its SSH login stays ([PairTexts.LOST_DEVICE]). For this very device that ends the direct connection. */
    suspend fun revoke(serverId: String, device: NetDevice): NetOutcome? = command(serverId, PairingCheck.NOT_LISTED, device) { it.revoke(device.dev, device.pin) }

    /** Deletes the server's network key and its list ([PairTexts.RESET_WARNING]). */
    suspend fun reset(serverId: String): NetOutcome? = command(serverId, PairingCheck.OTHER_KEY) { it.reset() }

    /** [voids] = what this device's pairing is worth once the command is done; with [line] only when that is its line of the list. */
    private suspend fun command(
        serverId: String, voids: PairingCheck? = null, line: NetDevice? = null, send: suspend (NetAdmin) -> NetOutcome,
    ): NetOutcome? = withContext(io) {
        val admin = admin(serverId) ?: return@withContext null
        // a command that voids nothing asks for no key here, so it works while the keystore hangs - once the user has compared the SSH key
        // since the start of the app; before that [admin] takes the comparison from the record, and for that one it reads the key
        val was = if (voids != null) records.paired(serverId, keys.read())?.takeIf { line == null || it.isOwn(line) } else null
        changing(serverId) {
            val end = try {
                send(admin)
            } catch (e: CancellationException) {
                if (was != null) SAID -= serverId // it may have taken effect: what was said before it does not count
                throw e
            }
            end.also {
                val check = when (it.answer.action) {
                    NetAction.DONE -> voids
                    NetAction.UNKNOWN -> it.now?.let { list -> was?.checked(list) }
                    else -> null
                }
                if (was != null && check != null) withContext(NonCancellable) { void(was, check) }
            }
        }
    }

    /** The record stays, only the user ends a pairing. One that was made while the command was under way is for the next list to judge. */
    private suspend fun void(was: PairingRecord, check: PairingCheck) {
        if (records.paired(was.server, keys.read())?.pairing() != was.pairing()) return
        if (check != PairingCheck.OTHER_KEY && check != PairingCheck.NOT_LISTED) {
            SAID -= was.server // the lost command may still take effect: what was said before it does not count
            return
        }
        SAID[was.server] = was.pairing() to check
        path.recheck(was.server, denied = true)
    }

    private fun admin(serverId: String): NetAdmin? {
        val ssh = sshNow(serverId)?.let { word(serverId, it) } ?: records.paired(serverId, keys.read())?.compared() ?: return null
        return NetAdmin(ssh, sshNow, exec)
    }

    private fun word(serverId: String, fingerprint: String): ComparedSsh? = words[serverId]?.takeIf { it.fingerprint == fingerprint }

    /** Never the record: it holds the address and the pins. */
    private fun spoken(end: PairEnd): String = when (end) {
        is PairEnd.Paired -> "Paired"
        is PairEnd.NoKey -> if (end.state is DeviceKeyState.Failed) "NoKey ${end.state.why}" else "NoKey"
        is PairEnd.Stopped -> "Stopped ${end.answer.result} ${end.answer.reason ?: end.answer.detail ?: ""}".trim()
        else -> end.toString()
    }

    private suspend fun <T> changing(serverId: String, change: suspend () -> T): T {
        synchronized(TURNS) { turn(serverId).let { TURNS[serverId] = Turn(it.begun + 1, it.running + 1) } }
        try {
            return change()
        } finally {
            synchronized(TURNS) { turn(serverId).let { TURNS[serverId] = Turn(it.begun, it.running - 1) } }
        }
    }

    private fun turn(serverId: String): Turn = synchronized(TURNS) { TURNS[serverId] ?: Turn(0, 0) }

    /** How many commands that change the server's state were begun, and how many are still on their way. */
    private data class Turn(val begun: Int, val running: Int)

    private companion object {
        /** crd looks at its files twice a second (`netin`, `tick`). */
        const val ENTRY_NOTICES_MS = 1_500L

        // of the process, as the store is
        val PAIRING: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val TURNS = HashMap<String, Turn>()

        /** Per server: the pairing ([pairing]) and what the server last said about it. */
        val SAID = ConcurrentHashMap<String, Pair<String, PairingCheck>>()
    }
}
