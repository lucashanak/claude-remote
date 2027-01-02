package com.clauderemote.session.service.crp.conn

import kotlin.random.Random

/**
 * What a CRP connection does after an attempt ended (B0-spec §1.4 table, errata E1, dodatek D3 KH-1/KH-4/KH-17).
 * Pure and clock-driven, so every rule is tested in isolation:
 *
 * - backoff 5, 10, 20, 40, 60 s in the foreground; in the background from 10 s doubling up to 300 s;
 *   the step resets after a connection that stayed up ≥ [healthyUpMs];
 * - `hung`/`proto` are strikes: [strikeLimit] within [windowMs] ⇒ off until the app restarts;
 * - `absent`/`version`/`off` park until the next bootstrap or app start;
 * - `shutdown`: after `retryMs` (jittered, never shorter); a second one within [shutdownRepeatMs] takes the backoff;
 *   a `retryMs` above [capDelayMs] counts as [capDelayMs] and the wait never exceeds it (dodatek 2 P5, RA-3: a daemon's
 *   2^53 must not switch CRP off silently for the life of the app);
 * - `busy`: after `retryMs` (jittered), and the step advances, so a repeated failure continues on the backoff;
 * - `superseded`: nothing for [supersedeQuietMs]; [supersedeLimit] within [windowMs] ⇒ off (restored phone, same `dev`);
 * - `stale`, `eof`, `timeout`, `daemon-down`, `no-channel`: backoff, no strike;
 * - `gap` (B2b V1 a): at once (a durable stream lost its place; the daemon is fine), but a 4th within [windowMs] — after
 *   [gapLimit] — takes the normal backoff, without a strike (the wait is the lease and the watcher's bounce, KBK-11);
 * - cap: at most [reconnectCap] attempts within [windowMs], else the next waits at least [capDelayMs].
 * - a new exec transport ends the wait after an `eof`, `timeout`, `no-channel`, `term-silent` or `hung` at once, one
 *   attempt per transport ([CrpTransport.awaitReplaced]), but not a wait the cap below or the daemon asked for;
 * - with a terminal on the display (`terminal`, batch B7): `eof`, `timeout`, `no-channel`, `term-silent` are retried within
 *   0–500 ms, then after 1, 2 and 4 s, then by the backoff; from the start again when the transport came back or a terminal was
 *   shown ([terminalFresh]) or a connection held [termHealthyMs]. Such attempts have a cap of their own, [termCap] within
 *   [windowMs], and never count towards [reconnectCap].
 *
 * B2a E4: one instance per server and PROCESS (`CrpProcessState`), shared by every connection object of that server —
 * a recreated activity builds a new orchestrator and new connections, but the strikes, supersedes and the cap go on;
 * hence synchronized (two orchestrators may overlap for a moment).
 */
internal class CrpRetryPolicy(
    private val random: Random = Random.Default,
    private val fgSteps: LongArray = longArrayOf(5_000, 10_000, 20_000, 40_000, 60_000),
    private val bgFirstMs: Long = 10_000,
    private val bgMaxMs: Long = 300_000,
    private val strikeLimit: Int = 3,
    private val supersedeLimit: Int = 2,
    private val windowMs: Long = 600_000,
    private val reconnectCap: Int = 6,
    private val capDelayMs: Long = 300_000,
    private val supersedeQuietMs: Long = 60_000,
    private val shutdownRepeatMs: Long = 60_000,
    private val healthyUpMs: Long = 60_000,
    private val gapLimit: Int = 3,
    private val termSteps: LongArray = longArrayOf(500, 1_000, 2_000, 4_000),
    private val termCap: Int = 20,
    private val termHealthyMs: Long = 10_000,
    private val termSilentLimit: Int = 3,
) {
    companion object {
        /** The ends a waiting terminal is retried quickly after. */
        val TERM_QUICK = setOf(CrpCause.EOF, CrpCause.TIMEOUT, CrpCause.NO_CHANNEL, CrpCause.TERM_SILENT)

        /** The ends a dead transport brings about; their wait is not for the daemon. */
        val TRANSPORT_ENDS = TERM_QUICK + CrpCause.HUNG
    }

    sealed interface Decision {
        data class Retry(val delayMs: Long, /** Sooner than the backoff, for a terminal. */ val quick: Boolean = false) : Decision
        /** Wait for the next bootstrap or app start. */
        data object Park : Decision
        data class Off(val reason: String) : Decision
    }

    private var step = 0
    private val strikes = ArrayDeque<Long>()
    private val supersedes = ArrayDeque<Long>()
    private val attempts = ArrayDeque<Long>()
    private val gaps = ArrayDeque<Long>()
    private var lastShutdownAt: Long? = null
    private var termStep = 0
    private val termAttempts = ArrayDeque<Long>()
    private val termSilent = ArrayDeque<Long>()

    /** Strikes counted within the window at [now] (tests, diagnostics). */
    @Synchronized fun strikes(now: Long): Int { trim(strikes, now); return strikes.size }

    /** An attempt (a HELLO) starts at [now]. */
    @Synchronized fun onAttempt(now: Long, terminal: Boolean = false) {
        val q = if (terminal) termAttempts else attempts
        q.addLast(now)
        trim(q, now)
    }

    /** The quick steps begin again. */
    @Synchronized fun terminalFresh() { termStep = 0 }

    /** The next quick wait; null = none is left, or the terminals' cap is reached. */
    @Synchronized fun quick(now: Long): Long? {
        trim(termAttempts, now)
        if (termAttempts.size >= termCap || termStep >= termSteps.size) return null
        val i = termStep++
        return if (i == 0) random.nextLong(0, termSteps[0] + 1) else termSteps[i]
    }

    /** The terminals' 5 s ping found this connection silent [termSilentLimit] times within [windowMs]: the normal ping until those are old. */
    @Synchronized fun termPingSlow(now: Long): Boolean = termSilent.isNotEmpty() && now - termSilent.last() < windowMs && termSilent.size >= termSilentLimit

    /** A connection reached Up and stayed for [upMs] before it ended. */
    private fun onUpLasted(upMs: Long) { if (upMs >= healthyUpMs) step = 0; if (upMs >= termHealthyMs) termStep = 0 }

    @Synchronized fun decide(cause: CrpCause, retryMs: Long?, now: Long, foreground: Boolean, upMs: Long = 0, terminal: Boolean = false): Decision {
        onUpLasted(upMs)
        if (cause == CrpCause.TERM_SILENT) { trim(termSilent, now); termSilent.addLast(now) }
        if (terminal && cause in TERM_QUICK) quick(now)?.let { return Decision.Retry(it, quick = true) }
        val base: Long = when (cause) {
            CrpCause.ABSENT, CrpCause.VERSION, CrpCause.OFF -> return Decision.Park
            CrpCause.HUNG, CrpCause.PROTO -> {
                strikes.addLast(now); trim(strikes, now)
                if (strikes.size >= strikeLimit) return Decision.Off("strikes")
                backoff(foreground)
            }
            CrpCause.SUPERSEDED -> {
                supersedes.addLast(now); trim(supersedes, now)
                if (supersedes.size >= supersedeLimit) return Decision.Off("superseded")
                step++
                supersedeQuietMs
            }
            CrpCause.SHUTDOWN -> {
                val again = lastShutdownAt?.let { now - it < shutdownRepeatMs } == true
                lastShutdownAt = now
                if (again || retryMs == null) backoff(foreground) else jitter(retryMs)
            }
            CrpCause.BUSY -> if (retryMs == null) backoff(foreground) else { step++; jitter(retryMs) }
            CrpCause.GAP -> {
                gaps.addLast(now); trim(gaps, now)
                if (gaps.size > gapLimit) backoff(foreground) else 0
            }
            // SHIM_HELD (dodatek B2a-4 R1) never ends an attempt — the connection waits it out before the next one
            CrpCause.STALE, CrpCause.EOF, CrpCause.TIMEOUT, CrpCause.DAEMON_DOWN, CrpCause.NO_CHANNEL, CrpCause.IDLE,
            CrpCause.SHIM_HELD, CrpCause.TERM_SILENT ->
                backoff(foreground)
        }
        return Decision.Retry(if (atCap(now, terminal)) maxOf(base, capDelayMs) else base)
    }

    /**
     * The same after a connection that did not run over SSH ([CrpPipe.direct]). It says nothing about crd over SSH, so nothing is
     * counted: no strike, no supersede, no attempt towards a cap, no step of the backoff, and it never switches crd off. The way it
     * came by rests ([CrpTransport.ended]), so the next attempt is soon and goes over SSH. Only what the daemon says about itself
     * holds for both: `off`, and a shutdown.
     */
    @Synchronized fun decideDirect(cause: CrpCause, retryMs: Long?, now: Long, foreground: Boolean, upMs: Long = 0, terminal: Boolean = false): Decision {
        if (cause == CrpCause.OFF || cause == CrpCause.SHUTDOWN || cause == CrpCause.GAP) return decide(cause, retryMs, now, foreground, upMs, terminal)
        onUpLasted(upMs)
        return when {
            cause == CrpCause.SUPERSEDED -> Decision.Retry(supersedeQuietMs)
            terminal -> Decision.Retry(random.nextLong(0, termSteps[0] + 1), quick = true)
            else -> Decision.Retry(if (foreground) fgSteps[0] else bgFirstMs)
        }
    }

    private fun atCap(now: Long, terminal: Boolean): Boolean {
        trim(attempts, now)
        trim(termAttempts, now)
        return if (terminal) termAttempts.size >= termCap else attempts.size >= reconnectCap
    }

    /** Whether a new transport ends the wait after [cause]: not one the daemon asked for, nor once the attempts reached their cap. */
    @Synchronized fun cutByTransport(cause: CrpCause, now: Long, terminal: Boolean): Boolean = cause in TRANSPORT_ENDS && !atCap(now, terminal)

    private fun backoff(foreground: Boolean): Long {
        val i = step++
        return if (foreground) fgSteps[minOf(i, fgSteps.size - 1)]
        else minOf(bgMaxMs, bgFirstMs shl minOf(i, 20))
    }

    /**
     * [ms] (at most [capDelayMs]) plus up to half of it, the whole at most [capDelayMs]: never shorter than the daemon
     * asked for below the cap, spread so devices do not return together.
     */
    private fun jitter(ms: Long): Long {
        val base = ms.coerceIn(0, capDelayMs)
        return (base + random.nextLong(0, base / 2 + 1)).coerceAtMost(capDelayMs)
    }

    private fun trim(q: ArrayDeque<Long>, now: Long) {
        while (q.isNotEmpty() && now - q.first() >= windowMs) q.removeFirst()
    }
}
