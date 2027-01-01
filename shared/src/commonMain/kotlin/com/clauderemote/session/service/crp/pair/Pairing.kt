package com.clauderemote.session.service.crp.pair

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** The questions of a pairing. Null = the user cancelled; a cancelled coroutine ends it at any other place. */
internal interface PairQuestions {
    /** Is [fingerprint] the one read at the server ([PairTexts.COMPARE])? Null also for "no" and "I cannot tell". */
    suspend fun compared(fingerprint: String): ComparedWith?

    /** The key of this device cannot be read: make a new one ([PairTexts.NEW_KEY])? */
    suspend fun newKey(why: KeyFail): Boolean

    /** [name] is not allowed (or the server refused it): another one. */
    suspend fun name(name: String): String?

    /** [old] goes by the same name: does this device replace it ([PairTexts.REPLACES_OLD])? */
    suspend fun replacesOld(old: NetDevice): Boolean?

    /** The server's list or its network key has changed since the user decided; [now] is what it says, if it can be read: pair this device all the same ([PairTexts.pairAnyway])? */
    suspend fun pairAnyway(now: NetAnswer): Boolean
}

/** How a pairing ended. */
internal sealed interface PairEnd {
    /**
     * [stays] = the device the user agreed to replace, when that did not happen: the server knew this device under another
     * name already and it goes by that one. The other device keeps its access; the user has to hear of it ([PairTexts.of]).
     */
    data class Paired(val record: PairingRecord, val stays: NetDevice? = null) : PairEnd

    /** The user stopped. The server may already list this device: pairing again or its list tells. */
    data object Cancelled : PairEnd

    /** No SSH key is saved for the server yet (or it cannot be read): connect over SSH first. */
    data object NoSshKey : PairEnd

    /** The saved SSH key is not the compared one any more: compare again. */
    data object SshChanged : PairEnd

    /** The device has no usable key: [DeviceKeyState.Unsupported] or [DeviceKeyState.Failed]. */
    data class NoKey(val state: DeviceKeyState) : PairEnd

    /** Operations under the old name could not be closed, or it is not known where; the name was not changed. Try again later. */
    data object NotSettled : PairEnd

    /** A pairing with this server is running already; this one did nothing. */
    data object AlreadyRunning : PairEnd

    /**
     * The user switched off or forgot this server on this device meanwhile, and that counts. [sent] = the server was asked to list
     * the device and may do so; false = this pairing has changed nothing there.
     */
    data class Overtaken(val sent: Boolean) : PairEnd

    /** The server lists the device, but this device could not write it down: pair again. */
    data object NotSaved : PairEnd

    /** The server's answer, to be shown ([PairTexts.of]). [now] = its list, when the outcome is unknown. */
    data class Stopped(val answer: NetAnswer, val now: NetAnswer?) : PairEnd
}

/**
 * One pairing, from the comparison of the SSH key to the saved record. Nothing is sent and no key comes to be before the
 * user has confirmed the comparison. It can be cut off anywhere - by the user, by a crash - and started again: the server
 * answers a repeated pairing with `paired`, a key it knows under another name keeps that name, and here everything is
 * written at once, last. One pairing per server runs at a time.
 */
internal class Pairing(
    private val keys: DeviceKeys,
    private val records: PairingStore,
    private val sshNow: (String) -> String?,
    private val exec: NetExec,
    private val ask: PairQuestions,
    /**
     * Closes the unfinished operations this device has under `dev` at the server; null = could not, or not all. The
     * server keeps its record of them by that name, so afterwards nobody could ask. No new one may start until it has the new name.
     * All of it goes over one SSH connection made under `hostKey` (as [NetExec]), and what comes back is the fingerprint of
     * the key of that very connection: "all closed" from another machine must not cost the name.
     */
    private val settle: suspend (serverId: String, hostKey: String, dev: String) -> String?,
    private val now: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val randomDev: () -> String = { "d-" + UUID.randomUUID() },
) {
    /** Whether this pairing was written down, also when it was cancelled right behind that. */
    @Volatile
    var saved = false
        private set

    private class Stop(val end: PairEnd) : Exception(null, null, false, false)

    suspend fun run(serverId: String, name: String): PairEnd {
        if (!RUNNING.add(serverId)) return PairEnd.AlreadyRunning
        return try {
            pair(serverId, name)
        } catch (stop: Stop) {
            stop.end
        } finally {
            RUNNING.remove(serverId)
        }
    }

    private suspend fun pair(serverId: String, firstName: String): PairEnd {
        val changes = withContext(io) { records.changes(serverId) }
        val fingerprint = sshNow(serverId) ?: return PairEnd.NoSshKey
        val with = ask.compared(fingerprint) ?: return PairEnd.Cancelled
        if (sshNow(serverId) != fingerprint) return PairEnd.SshChanged
        val ssh = ComparedSsh(serverId, fingerprint, with, now())
        val admin = NetAdmin(ssh, sshNow, exec)
        var sent = false
        var overtaken = false
        // looked at before every sending, the repeated ones too: what the user has ended must not change the server any more
        val pairs = NetAdmin(ssh, sshNow) { id, hostKey, cmd, stdin, totalMs ->
            overtaken = withContext(io) { records.changes(serverId) } != changes
            if (overtaken) return@NetAdmin NetSent.NoRoute
            sent = true
            exec.run(id, hostKey, cmd, stdin, totalMs)
        }

        val ownPin = key().pin
        var name = firstName
        var dev = withContext(io) { records.dev(serverId) }
        var replace: NetDevice? = null // agreed to by the user
        var stays: NetDevice? = null
        var known = false
        while (true) {
            while (!NetInput.isName(name)) name = ask.name(name) ?: return PairEnd.Cancelled
            sent = false // what went before was refused
            val out = pairs.pair(ownPin, dev, name, replace?.pin)
            if (overtaken) return PairEnd.Overtaken(sent)
            val a = out.answer
            val old = a.devices.firstOrNull()
            val taken = a.reason == NetReason.DEV_TAKEN || a.reason == NetReason.KEY_TAKEN || a.reason == NetReason.CHANGED
            when {
                a.action == NetAction.DONE -> return save(ssh, a, dev, ownPin, changes, stays)
                a.action == NetAction.UNKNOWN && out.now?.lists(ownPin, dev) == true -> return save(ssh, out.now, dev, ownPin, changes, stays)
                a.result == NetResult.SSH_CHANGED -> return PairEnd.SshChanged
                a.reason == NetReason.BAD_NAME -> name = ask.name(name) ?: return PairEnd.Cancelled
                // the server knows this very key under another name: that one it is, and nothing is removed
                taken && old?.pin == ownPin && old.dev != dev && !known -> {
                    settled(ssh, dev)
                    // settling takes time: somebody may have removed this device meanwhile, and pairing would bring it back
                    val list = admin.list()
                    if (!list.lists(ownPin, old.dev) && !ask.pairAnyway(list)) return PairEnd.Cancelled
                    dev = old.dev
                    stays = replace
                    replace = null
                    known = true
                }
                // another device has the name; with `changed` it is yet another one than the user agreed to replace
                taken && old != null && old.dev == dev && old.pin != ownPin ->
                    if (ask.replacesOld(old) ?: return PairEnd.Cancelled) {
                        replace = old
                    } else {
                        settled(ssh, dev)
                        dev = randomDev()
                        replace = null
                    }
                // somebody wrote the list or reset the server meanwhile, maybe to remove this very device: not without the user
                a.reason == NetReason.CHANGED -> {
                    if (!ask.pairAnyway(admin.list())) return PairEnd.Cancelled
                    replace = null
                }
                else -> return PairEnd.Stopped(a, out.now)
            }
        }
    }

    private suspend fun key(): DeviceKeyState.Ready {
        var state = withContext(io) { keys.create() }
        if (state is DeviceKeyState.Failed) {
            if (state.why.passing) throw Stop(PairEnd.NoKey(state))
            if (!ask.newKey(state.why)) throw Stop(PairEnd.Cancelled)
            state = withContext(io) { keys.replace() }
        }
        return state as? DeviceKeyState.Ready ?: throw Stop(PairEnd.NoKey(state))
    }

    /** Before this device goes by another name than [dev]: nothing may be left open under that one. */
    private suspend fun settled(ssh: ComparedSsh, dev: String) {
        if (sshNow(ssh.server) != ssh.fingerprint) throw Stop(PairEnd.SshChanged)
        val over = try {
            settle(ssh.server, ssh.fingerprint, dev)
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        } catch (_: Exception) {
            null
        }
        if (over != ssh.fingerprint) throw Stop(PairEnd.NotSettled)
    }

    private fun NetAnswer.lists(pin: String, dev: String): Boolean =
        devicesKnown && this.pin != null && addr != null && devices.any { it.pin == pin && it.dev == dev }

    /** To the end even when it is cancelled now: the server lists the device, and what is written here is what is reported. */
    private suspend fun save(ssh: ComparedSsh, a: NetAnswer, dev: String, ownPin: String, changes: Int, stays: NetDevice?): PairEnd = withContext(NonCancellable) {
        if (sshNow(ssh.server) != ssh.fingerprint) return@withContext PairEnd.SshChanged
        val record = PairingRecord(
            server = ssh.server, ssh = ssh.fingerprint, pin = a.pin!!, addr = a.addr!!, dev = dev, ownPin = ownPin,
            on = true, comparedWith = ssh.with, comparedAt = ssh.at,
        )
        try {
            withContext(io) { saved = records.save(record, changes) }
            if (saved) PairEnd.Paired(record, stays) else PairEnd.Overtaken(sent = true)
        } catch (_: Exception) {
            PairEnd.NotSaved
        }
    }

    private companion object {
        /** Of the process, as the store is. */
        val RUNNING: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }
}
