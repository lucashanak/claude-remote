package com.clauderemote.session.service.crp.pair

import com.clauderemote.connection.HostKeyLinks
import com.clauderemote.session.service.ConnectionRegistry
import com.clauderemote.session.service.ExecChannels
import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import com.clauderemote.session.service.PooledRemoteExec
import com.jcraft.jsch.Channel
import com.jcraft.jsch.Session

/**
 * [NetExec] of the app: over the server's SSH, on the way an untagged `execRun` takes (never crd), but with a look at the host
 * key of the Session each channel belongs to, before anything goes over that channel.
 */
internal class SshNetExec(private val registry: ConnectionRegistry) : NetExec {
    private class OtherKey : Exception(null, null, false, false)

    /** Runs commands only over a Session made under [hostKey]; with [oneSession] all of them over the same one. */
    private inner class Verified(private val hostKey: String, private val oneSession: Boolean) : ExecChannels {
        private var session: Session? = null

        /** Of the key of the Session used last, taken from that Session. */
        var over: String? = null
            private set

        private fun check(ch: Channel) {
            val s = ch.session
            val key = HostKeyLinks.fingerprintOf(s)
            if (key != hostKey || (oneSession && session != null && session !== s)) throw OtherKey()
            session = s
            over = key
        }

        override suspend fun <T> use(serverId: String, kind: ExecKind, acquireTimeoutMs: Long, block: suspend (Channel) -> T): T =
            registry.useChannel(serverId, kind, acquireTimeoutMs) { ch -> check(ch); block(ch) }

        override suspend fun <T> withPermit(serverId: String, kind: ExecKind, acquireTimeoutMs: Long, block: suspend (Session) -> T): T =
            throw UnsupportedOperationException()
    }

    override suspend fun run(serverId: String, hostKey: String, cmd: String, stdin: ByteArray?, totalMs: Long): NetSent {
        val way = Verified(hostKey, oneSession = false)
        return try {
            NetSent.Answered(PooledRemoteExec(way).run(serverId, cmd, stdin, totalMs), way.over!!)
        } catch (_: OtherKey) {
            NetSent.OtherHostKey
        } catch (e: ExecUnavailable) {
            if (e.reason == ExecUnavailableReason.NOT_UP) NetSent.NoRoute else throw e
        }
    }

    /**
     * `settle` of [Pairing]: [closeAll] closes the unfinished operations of `dev` with the commands it runs, and says whether
     * all are closed. They all go over one Session made under [hostKey]; its fingerprint comes back, or null when not all is
     * closed, nothing was asked, or that Session is gone.
     */
    suspend fun settle(serverId: String, hostKey: String, dev: String, closeAll: suspend (dev: String, exec: SettleExec) -> Boolean): String? {
        val way = Verified(hostKey, oneSession = true)
        val exec = PooledRemoteExec(way)
        return try {
            if (closeAll(dev) { cmd, stdin, totalMs -> exec.run(serverId, cmd, stdin, totalMs) }) way.over else null
        } catch (_: OtherKey) {
            null
        } catch (_: ExecUnavailable) {
            null
        }
    }
}

internal fun interface SettleExec {
    suspend fun run(cmd: String, stdin: ByteArray?, totalMs: Long): ExecResult
}
