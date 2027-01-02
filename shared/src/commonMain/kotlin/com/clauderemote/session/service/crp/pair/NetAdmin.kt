package com.clauderemote.session.service.crp.pair

import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import com.clauderemote.session.service.crp.carrier.KeyPin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** Where the user read the fingerprint the app's one was compared with. */
internal enum class ComparedWith {
    /** On the server itself: its screen or the console of its host. */
    CONSOLE,

    /** On another device that had itself been compared at the server. */
    DEVICE,
}

/**
 * The user's word that the SSH key saved for [server] is the server's own. Everything here rests on it: whoever sat on the
 * way at the first connection would otherwise answer `crd net` with a pin of their own. Without it no command can be made.
 */
internal data class ComparedSsh(val server: String, val fingerprint: String, val with: ComparedWith, val at: Long)

/** What became of one exec. */
internal sealed interface NetSent {
    /** [hostKey] is the fingerprint of the key of the Session the command went over, taken from that Session, never a copy of the one asked for. */
    class Answered(val result: ExecResult, val hostKey: String) : NetSent

    /** There is no connection to the server; nothing was sent. */
    data object NoRoute : NetSent

    /** The connection was made under another host key; nothing was sent. */
    data object OtherHostKey : NetSent
}

/**
 * One exec over the SSH of the server, never through crd. [hostKey] is the fingerprint the user compared: an implementation
 * compares it with the key of the very Session the command would go over and sends nothing when they differ. The saved key
 * is not enough: a connection made before the user accepted another key lives on, to whoever it was made to. The answer names
 * the key again and [NetAdmin] compares it itself: an implementation that forgets to is found out before anything is believed.
 */
internal fun interface NetExec {
    suspend fun run(serverId: String, hostKey: String, cmd: String, stdin: ByteArray?, totalMs: Long): NetSent
}

/** What a command came to. [now] = the server's list read after `on` and after an outcome that is unknown or `unsupported`, else null. */
internal data class NetOutcome(val answer: NetAnswer, val now: NetAnswer? = null)

/**
 * The client of `crd net` on one server (`protocol/crp/net/admin.json`): builds the command, sends it over [exec], reads the
 * answer and sends the very same command again where the contract allows it. It never logs, and whatever [exec] throws ends in the
 * answer, except a cancellation; a command cancelled on its way may still take effect.
 */
internal class NetAdmin(
    private val ssh: ComparedSsh,
    /** The fingerprint of the SSH key saved for a server right now, null = none (or it cannot be read). */
    private val sshNow: (String) -> String?,
    private val exec: NetExec,
) {
    suspend fun pair(pin: String, dev: String, name: String, replace: String? = null): NetOutcome =
        run("pair", NetInput.pair(pin, dev, name, replace), true, NetResult.PAIRED, NetResult.REPLACED)

    /**
     * [seen] is the list that was on the screen when the user decided, read in the same action of theirs. Its switch goes
     * along, so that whoever switched off since then wins (`changed`): show the new state and ask again, never call this
     * with a fresher list by yourself.
     */
    suspend fun on(addr: String, seen: NetAnswer): NetOutcome {
        if (!NetInput.isAddr(addr)) return NetOutcome(NetAnswer(NetResult.REFUSED, NetReason.BAD_ADDR)) // not for a shell to see
        val switch = seen.switch?.takeIf { NetInput.isSwitch(it) && seen.server == ssh.server && seen.ssh == ssh.fingerprint }
            ?: return NetOutcome(NetAnswer(NetResult.REFUSED, NetReason.CHANGED))
        return run("on $addr '$switch'", null, false, NetResult.ON) // quoted: a bare ? is a pattern to the shell
    }

    suspend fun off(): NetOutcome = run("off", null, true, NetResult.OFF)

    suspend fun revoke(dev: String, pin: String): NetOutcome {
        require(NetInput.isDev(dev) && KeyPin.isPin(pin)) { "not a line of the list" }
        return run("revoke $dev $pin", null, true, NetResult.REVOKED, NetResult.GONE)
    }

    suspend fun reset(): NetOutcome = run("reset", null, false, NetResult.RESET)

    suspend fun list(): NetAnswer = send("list", null, true, setOf(NetResult.LISTED)).copy(server = ssh.server, ssh = ssh.fingerprint)

    /** After an outcome that stays unknown the list is read, but only once the lost command can no longer take effect. */
    private suspend fun run(args: String, stdin: ByteArray?, repeat: Boolean, vararg results: NetResult): NetOutcome {
        val answer = send(args, stdin, repeat, results.toSet())
        if (answer.result == NetResult.ON) return NetOutcome(answer, list()) // who can get in now
        if (answer.result == NetResult.UNSUPPORTED) {
            // before anything else is written: is there really no `net`, or did only this answer get lost?
            val now = list()
            if (now.result == NetResult.UNSUPPORTED) return NetOutcome(answer, now)
        } else if (answer.action != NetAction.UNKNOWN) {
            return NetOutcome(answer)
        }
        delay(SETTLE_MS)
        return NetOutcome(if (answer.action == NetAction.UNKNOWN) answer else NetAnswer.UNKNOWN, list())
    }

    private suspend fun send(args: String, stdin: ByteArray?, repeat: Boolean, results: Set<NetResult>): NetAnswer {
        // `on` and `reset` never go again by themselves, not even after `busy`: a switch-off that came first would be undone
        var retries = if (repeat) RETRIES else 0
        var lost = false
        while (true) {
            val a = once(args, stdin, results)
            when {
                a.action == NetAction.RETRY && retries > 0 -> retries--
                // known limit: a `pair` that was done, then revoked before this second sending, puts the device back unasked
                a.action == NetAction.UNKNOWN && repeat && !lost -> lost = true
                // "nothing was changed" speaks of the last sending only: the lost one may have taken effect, or still may
                lost && a.action != NetAction.UNKNOWN && !tellsOfTheLostOne(a) -> return NetAnswer.UNKNOWN
                else -> return a
            }
        }
    }

    private fun tellsOfTheLostOne(a: NetAnswer): Boolean = a.action == NetAction.DONE || a.action == NetAction.ASK ||
        (a.result == NetResult.REFUSED && a.action == NetAction.SHOW && a.reason != NetReason.IO)

    private suspend fun once(args: String, stdin: ByteArray?, results: Set<NetResult>): NetAnswer {
        if (sshNow(ssh.server) != ssh.fingerprint) return NetAnswer(NetResult.SSH_CHANGED)
        val res = try {
            when (val sent = exec.run(ssh.server, ssh.fingerprint, "$CRD net $args", stdin, TOTAL_MS)) {
                is NetSent.Answered -> if (sent.hostKey == ssh.fingerprint) sent.result else return NetAnswer.UNKNOWN // of whoever that was
                NetSent.NoRoute -> return NetAnswer(NetResult.NOT_SENT)
                NetSent.OtherHostKey -> return NetAnswer(NetResult.OTHER_HOST_KEY)
            }
        } catch (e: ExecUnavailable) {
            return if (e.belowFloor || e.reason in NOTHING_SENT) NetAnswer(NetResult.NOT_SENT) else NetAnswer.UNKNOWN
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive() // cancelled by the user: that ends here
            return NetAnswer.UNKNOWN // somebody else's, e.g. a timeout inside the exec
        } catch (_: Exception) {
            return NetAnswer.UNKNOWN
        }
        val a = NetAnswer.read(res.stdout, res.exitStatus)
        // a success of another command is no answer to this one
        return if (a.action == NetAction.DONE && a.result !in results) NetAnswer.UNKNOWN else a
    }

    companion object {
        /** By its full path: the login shell of an exec need not have it on PATH. */
        const val CRD = "~/.claude-remote/crd/bin/crd"

        /** The server waits up to 10 s for the input and 5 s for its lock; the rest is for the way there and back. */
        const val TOTAL_MS = 25_000L

        /** How long a command whose answer was lost may still take effect. */
        const val SETTLE_MS = 6_000L
        const val RETRIES = 2

        private val NOTHING_SENT =
            setOf(ExecUnavailableReason.NOT_UP, ExecUnavailableReason.GATE_TIMEOUT, ExecUnavailableReason.REFUSED)
    }
}
