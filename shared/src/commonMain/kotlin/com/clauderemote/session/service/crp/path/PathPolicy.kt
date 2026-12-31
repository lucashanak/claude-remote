package com.clauderemote.session.service.crp.path

import com.clauderemote.session.service.crp.carrier.CarrierFail

/** The two ways to one server's crd. SSH is the one that is always there; direct is an extra. */
internal enum class CrpPath { DIRECT, SSH }

/** What is going on with a server's connection right now, for [PathPolicy.quiet]. */
internal data class PathActivity(
    /** RPCs without an answer. */
    val inFlight: Int,
    /** Chat messages and other input on their way. */
    val sendsInFlight: Int,
    /** Terminal input the daemon has not acknowledged. */
    val terminalUnacked: Boolean,
    /** Keys that wait for their turn, or a paste that has not ended. */
    val terminalWaiting: Boolean,
    val dialogOpen: Boolean,
    /** When the last key was typed (the policy's clock), null = none yet. */
    val lastKeyAt: Long?,
)

/**
 * When one server's connection may go directly and when it stays on SSH. Pure rules: no IO, and every time comes in as `now`
 * (monotonic milliseconds). Direct is never chosen for being faster; whatever is unclear means SSH.
 */
internal class PathPolicy(private var foreground: Boolean = true) {
    /** The pairing the direct path is closed for until the user decides, null = none. [RefusedPairings] keeps it over a restart. */
    @get:Synchronized
    var refused: String? = null
        private set

    /** The pairing last asked about: the rests belong to it. */
    private var asked: String? = null

    /** How often the app went to the background: what was made before that and is not used yet may not be used any more. */
    @get:Synchronized
    var left = 0
        private set

    private class Fall(val at: Long, val silent: Boolean)

    private var unsupported = false

    /**
     * Rests: after a failed attempt (a return to the foreground ends it), and after falls (only time, or another network unless
     * both were silent). The user ends both ([userDecided], another pairing).
     */
    private var failRestUntil = Long.MIN_VALUE
    private var fallRestUntil = Long.MIN_VALUE
    private val attempts = ArrayDeque<Long>()
    private val falls = ArrayDeque<Fall>()
    private val moves = ArrayDeque<Long>()
    private var last: CrpPath? = null

    /** An event asked for a look at the direct path that has not been made yet. */
    private var probeWanted = false

    /**
     * Another network: what failed or fell in the old one says nothing about this one. Two things stay: a key mismatch (only the
     * user ends it) and the spacing of the attempts, so a network that flaps does not turn into a row of attempts. So do falls
     * by silence: each costs the user half a minute, and whatever swallows the bytes may sit at the server's end.
     */
    @Synchronized
    fun networkChanged() {
        failRestUntil = Long.MIN_VALUE
        falls.removeAll { !it.silent }
        if (falls.size < FALLS_MAX) fallRestUntil = Long.MIN_VALUE
        moves.clear()
        probeWanted = true
    }

    @Synchronized
    fun foreground(on: Boolean) {
        if (on && !foreground) {
            failRestUntil = Long.MIN_VALUE
            probeWanted = true
        }
        if (!on && foreground) left++
        foreground = on
    }

    /** A connection is needed now: may it be tried directly first? [pairing] names the pairing it would use. */
    @Synchronized
    fun mayOpen(pairing: String, now: Long): Boolean =
        allowed(pairing, now) && recent(attempts, now, OPEN_WINDOW_MS) < OPENS_IN_WINDOW

    /**
     * SSH carries the connection: may the direct path be looked at? Only once after a change of the network or a return to the
     * foreground, and at least [PROBE_SPACING_MS] after the last attempt; an event that came sooner waits for that moment.
     */
    @Synchronized
    fun mayProbe(pairing: String, now: Long): Boolean =
        allowed(pairing, now) && probeWanted && last == CrpPath.SSH && attempts.lastOrNull().let { it == null || now - it >= PROBE_SPACING_MS }

    /** The first thing asked: it is also what notices another pairing. */
    private fun allowed(pairing: String, now: Long): Boolean {
        if (asked != null && asked != pairing) endRests()
        asked = pairing
        return foreground && !unsupported && refused != pairing && now >= failRestUntil && now >= fallRestUntil &&
            (last != CrpPath.SSH || recent(moves, now, MOVES_WINDOW_MS) < MOVES_MAX)
    }

    private fun endRests() {
        failRestUntil = Long.MIN_VALUE
        fallRestUntil = Long.MIN_VALUE
        falls.clear()
    }

    /** A direct attempt begins. */
    @Synchronized
    fun tried(now: Long) {
        probeWanted = false
        attempts.addLast(now)
        while (attempts.size > OPENS_IN_WINDOW) attempts.removeFirst()
    }

    /**
     * A direct attempt ended before the daemon's magic. A key mismatch closes the direct path for [pairing] until the user
     * decides ([userDecided]) or pairs again; neither time nor another network opens it. It need not be an attack: in a foreign
     * network the same address may belong to another machine. Which of the two it was only the list read over SSH can tell.
     */
    @Synchronized
    fun failed(fail: CarrierFail, pairing: String, now: Long) {
        when (fail) {
            CarrierFail.UNSUPPORTED -> unsupported = true
            CarrierFail.PIN_MISMATCH -> refused = pairing
            // nobody there, or not in time: soon worth another try
            CarrierFail.UNREACHABLE, CarrierFail.TIMEOUT -> failRestUntil = now + REST_SHORT_MS
            // somebody answers, but not the way crd does, or it does not want this device
            CarrierFail.GATE, CarrierFail.ALPN, CarrierFail.TLS, CarrierFail.CLOSED_BEFORE_MAGIC ->
                failRestUntil = now + REST_LONG_MS
        }
    }

    /** The connection runs over [path] now. */
    @Synchronized
    fun opened(path: CrpPath, now: Long) {
        if (last != null && last != path) {
            moves.addLast(now)
            while (moves.size > MOVES_MAX) moves.removeFirst()
        }
        last = path
    }

    /**
     * A direct connection was lost after the magic, not by our own close; [silent] = it only stopped answering. The second time
     * within [FALLS_WINDOW_MS] SSH takes over for a while.
     */
    @Synchronized
    fun fell(now: Long, silent: Boolean = false) {
        falls.addLast(Fall(now, silent))
        while (falls.size > FALLS_MAX) falls.removeFirst()
        if (recent(falls.map { it.at }, now, FALLS_WINDOW_MS) >= FALLS_MAX) fallRestUntil = now + REST_LONG_MS
    }

    /** The user has seen the mismatch, or paired again, and wants the direct path back. The limits of attempts and moves still hold. */
    @Synchronized
    fun userDecided() {
        refused = null
        endRests()
        probeWanted = true
    }

    private fun recent(times: Collection<Long>, now: Long, window: Long): Int = times.count { now - it < window }

    companion object {
        /** A running connection may change its path only when nothing can get lost or arrive twice by it. */
        fun quiet(a: PathActivity, now: Long): Boolean =
            a.inFlight == 0 && a.sendsInFlight == 0 && !a.terminalUnacked && !a.terminalWaiting && !a.dialogOpen &&
                (a.lastKeyAt == null || now - a.lastKeyAt >= KEY_QUIET_MS)

        const val KEY_QUIET_MS = 3_000L
        const val PROBE_SPACING_MS = 60_000L

        /** Connections that are needed may try directly this often, however often the network changes. */
        const val OPENS_IN_WINDOW = 4
        const val OPEN_WINDOW_MS = 60_000L

        /** Changes of the path without a change of the network. A loss of the direct one leads to SSH also beyond them. */
        const val MOVES_MAX = 2
        const val MOVES_WINDOW_MS = 24 * 3_600_000L
        const val FALLS_MAX = 2
        const val FALLS_WINDOW_MS = 600_000L
        const val REST_SHORT_MS = 5 * 60_000L
        const val REST_LONG_MS = 30 * 60_000L
    }
}
