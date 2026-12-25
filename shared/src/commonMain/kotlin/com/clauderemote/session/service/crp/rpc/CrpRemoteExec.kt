package com.clauderemote.session.service.crp.rpc

import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import com.clauderemote.session.service.PollSkipLog
import com.clauderemote.session.service.crp.codec.CrpCmd
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpType
import com.clauderemote.session.service.crp.conn.CrpConnection
import com.clauderemote.session.service.crp.conn.CrpLink
import com.clauderemote.session.service.crp.conn.CrpLog
import com.clauderemote.session.service.crp.conn.CrpLogLimiter
import com.clauderemote.session.service.crp.conn.CrpNotSent
import com.clauderemote.session.service.crp.layer.TaggedExec
import com.clauderemote.session.service.crp.layer.WriteFence
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Why a CRP call did not run although CRP was up: attached as the cause of an [ExecUnavailable] with
 * [ExecUnavailableReason.NOT_UP], which every caller already treats as "take Stage A" (B0-spec §9.2).
 * [rule] is already cut for a log line (`CrpLog.word`).
 */
internal class CrpRefusal(val kind: Kind, val rule: String) : Exception("crp ${kind.wire} rule=$rule", null, false, false) {
    enum class Kind(val wire: String) {
        /** The client's pre-scan refused before sending (§6.2, D4 size/m/nul/frame). */
        PRESCAN("prescan"),

        /**
         * The daemon's `E_DENIED` although the pre-scan passed (dodatek D4 KH-12): the two implementations disagree, the
         * child never ran, so the caller takes Stage A ONCE instead of failing with `REFUSED` (deviation from §9.2).
         */
        DENIED("denied"),

        /** The tag was denied [CrpRemoteExec.DENIED_LIMIT] times on this server and no longer rides CRP (KH-12). */
        TAG_OFF("tag-off"),

        /**
         * B2a E5 (KHC-07): the daemon's `E_BUSY` on a ONE-OFF call — refused before its fork (TasksMax, 16 per host), so the
         * child never ran and Stage A is as safe as after `E_DENIED`. A periodic call skips its tick instead.
         */
        BUSY("busy"),

        /** `E_EXPIRED`: a write came behind its `exp` and did not run. Cause of a `TIMEOUT`, not of a `NOT_UP`. */
        EXPIRED("expired"),
    }
}

/** The [CrpRefusal] of an answer of CRP that says the command did not run, else null. */
internal val ExecUnavailable.crpRefusal: CrpRefusal? get() = cause as? CrpRefusal

/**
 * `rpc exec` over the CRP connection of one server (B0-spec §6.1, §9.2; dodatek D4). Returns the same contract as
 * `RemoteExec.run` (`RemoteExec.kt`): a COMPLETE [ExecResult] or an [ExecUnavailable] — never a partial output.
 *
 * Mapping (§9.2 + D4): CRP not up, `rpc.exec` not negotiated, a pre-scan refusal, a frame that would not fit, a tag
 * switched off, and the daemon's `E_DENIED` ⇒ `NOT_UP` (the caller takes Stage A — for `E_DENIED` this deviates from
 * §9.2 by decision KH-12; the refusal is in [crpRefusal]); `E_TIMEOUT` or the client's own [totalMs] ⇒ `TIMEOUT`;
 * the connection lost before `RPCRES` ⇒ `IO`; `E_BUSY` ⇒ `GATE_TIMEOUT` on a periodic call (the tick is skipped), `NOT_UP`
 * with [CrpRefusal.Kind.BUSY] on a one-off (B2a E5: the child never ran, Stage A); a periodic result without an exit
 * status ⇒ `GATE_TIMEOUT` (skipped tick, E5); `E_OUTPUT` (and any unknown code) ⇒ `IO`.
 * A late `RPCRES` after a client timeout is dropped (the id is no longer registered).
 *
 * A call that sent nothing is `NOT_UP` (dodatek 2 P3): the link ended, was replaced or stopped while the call waited for
 * a slot ⇒ the caller takes Stage A; so is a frame of which not one byte went to the pipe ([CrpNotSent]: the link ended
 * while the frame waited for the writer, or the connection's scope was gone — dodatek 3 P14, VK-04/VK-05/VA-5); `IO`
 * only once the frame's first piece was handed to the pipe. Sending is inside the
 * call's [totalMs] (P2 c): a write that does not finish in time is `TIMEOUT`. The output is capped like the daemon's
 * (§2.6, P4): more than [CrpPrescan.MAX_STDOUT] in total, a piece over [CrpPrescan.MAX_PIECE] or a piece out of order
 * ⇒ `IO`, never a partial `ok`.
 *
 * Concurrency (D4 KK-09/KH-11): at most [MAX_IN_FLIGHT] calls per server, the last [INTERACTIVE_RESERVE] only for
 * one-off calls. A periodic caller or a [ExecKind.POLL] never waits: no slot = the tick is skipped (`GATE_TIMEOUT`,
 * counted in the `poll skipped` line); a one-off call waits for a slot at most `([totalMs] − routeFloorMs) / 2`, so Stage A
 * keeps at least the floor of its route (Q4).
 *
 * The tags behind `rpc.cmd` (batch B7, [TagRule.feature]) go only over a link that negotiated it. A one-off read of them takes
 * less than its [totalMs], so that Stage A can still answer when crd is silent. A write among them carries
 * `exp`, at most [MAX_WRITE_MS] ahead, and holds its group in [WriteFence] from right before its frame leaves until a certain
 * answer. `logship` never takes the interactive reserve, never waits and writes no log line: that line would be shipped again.
 */
internal class CrpRemoteExec(
    private val conn: CrpConnection,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val log: (String) -> Unit = { FileLogger.log("CRP", it) },
    private val onPollSkipped: (String) -> Unit = { PollSkipLog.skipped(it, "crp") },
    /**
     * Every call's outcome for the per-server aggregate of 2J (dodatek D4 KK-08: one `exec stats` line per server and
     * 60 s instead of a line per call): [tag], wall time, and `rc=<n>`, `err=<code>` or `prescan=<rule>`.
     */
    private val onResult: (tag: String, ms: Long, outcome: String) -> Unit = { _, _, _ -> },
    /**
     * `E_DENIED` per tag (KH-12). B2a E4: the layer passes the map of the PROCESS (`CrpProcessState`), so three denials
     * switch a tag off for the life of the app, across reconnects and recreated orchestrators (RK-13).
     */
    private val denied: ConcurrentHashMap<String, Int> = ConcurrentHashMap(),
    /** E1b: the largest stdin sent over CRP ([MAX_STDIN]; tests of the writer's piece handling raise it to the daemon's 256 KiB). */
    private val maxStdin: Int = MAX_STDIN,
    /**
     * Dodatek B2a-3 Q4 (VK-3): the floor of Stage A's route (`ChannelOpen` minimum open: Cloudflare 1.5 s, LAN 0.3 s) — what
     * a one-off that found no slot must still leave Stage A. Default: the longer (Cloudflare) one.
     */
    private val routeFloorMs: () -> Long = { com.clauderemote.connection.ChannelOpen.tuning.minOpenCfMs },
) {
    companion object {
        const val MAX_IN_FLIGHT = 6
        const val INTERACTIVE_RESERVE = 2
        const val DENIED_LIMIT = 3

        /** 2^53, the largest integer a CRP header carries (§3.1): the id the pre-scan measures with. */
        const val PROBE_ID = 1L shl 53

        /**
         * B2a E1b (KHC-05, W-03): the largest stdin a call sends over CRP; a larger one goes to Stage A (`prescan=stdin-size`).
         * A frame of ≤ ~33 KiB takes 4.7 s at 7 KB/s — far below the daemon's 45 s idle per frame, and it holds the writer
         * (one frame at a time) for no longer than that in front of an interactive call.
         */
        const val MAX_STDIN = 32 * 1024

        /** The longest a write may take over CRP, `exp` included; the rest of its caller's time is Stage A's. */
        const val MAX_WRITE_MS = 15_000L

        /** How long the writes stay off a link whose clock was twice too early for them. */
        const val WRITES_OFF_MS = 1_800_000L
    }

    /**
     * The daemon's clock on one link, read off [clock] alone: `exp` must not move with the device's wall clock, or a delayed
     * write could still run after [WriteFence] let the next one go. [CrpLink.daemonTime] also follows a wall clock set forward,
     * so the smallest distance seen on the link counts. A sleep [clock] does not count makes this clock slow, `exp` early.
     */
    private inner class DaemonClock(val link: CrpLink) {
        private var ahead: Long? = null
        private var early = 0
        private var offUntil = Long.MIN_VALUE

        /** Daemon time minus [clock]; null = unknown. */
        @Synchronized fun ahead(): Long? {
            if (clock() < offUntil) return null
            val seen = (link.daemonTime() ?: return null) - clock()
            return minOf(ahead ?: seen, seen).also { ahead = it }
        }

        /**
         * The daemon called a write expired well before its time was up here. Once may be a frame held up; twice in a row, and
         * no write goes over this link for [WRITES_OFF_MS].
         */
        @Synchronized fun expiredEarly() {
            if (++early < 2) return
            early = 0
            offUntil = clock() + WRITES_OFF_MS
        }

        @Synchronized fun ran() { early = 0 }
    }

    private var daemonClock: DaemonClock? = null

    private fun clockOf(link: CrpLink): DaemonClock =
        synchronized(this) { daemonClock?.takeIf { it.link === link } ?: DaemonClock(link).also { daemonClock = it } }

    /** The connection may be up: reads the daemon's clock, the sooner the better ([DaemonClock]). */
    fun noteUp() { conn.link()?.let { clockOf(it).ahead() } }

    /** A call with [tag] would be sent now, as far as the connection goes. Starts nothing. */
    fun ready(tag: String): Boolean {
        val link = conn.link() ?: return false
        val rule = CrpPrescan.RULES[tag] ?: return false
        val ahead = clockOf(link).ahead()
        return speaks(link, rule) && (denied[tag] ?: 0) < DENIED_LIMIT && (!rule.exp || ahead != null)
    }

    private fun speaks(link: CrpLink, rule: TagRule?) = "rpc.exec" in link.feats && (rule?.feature != true || CrpCmd.FEAT in link.feats)

    private val serverId get() = conn.serverId
    private val inUse = MutableStateFlow(0)
    private val limiter = CrpLogLimiter(clock)

    /** Calls holding a slot now (tests, diagnostics). */
    fun inFlight(): Int = inUse.value

    /** Tags that no longer ride CRP on this server (denied [DENIED_LIMIT] times). */
    fun tagsOff(): Set<String> = denied.filterValues { it >= DENIED_LIMIT }.keys

    /**
     * Run [cmd] under [tag] on the daemon. [stdin] goes as the RPC blob. [kind] is `short`/`long` on the wire
     * (informational) and decides the priority class with [periodic].
     */
    suspend fun rpc(
        tag: String,
        cmd: String,
        stdin: ByteArray? = null,
        totalMs: Long = 15_000,
        kind: ExecKind = ExecKind.SHORT,
        periodic: Boolean = false,
    ): ExecResult {
        val start = clock()
        var outcome = "err=NOT_UP"
        try {
            return run(tag, cmd, stdin, start, totalMs, kind, periodic) { outcome = it }
        } finally {
            onResult(tag, clock() - start, outcome)
        }
    }

    private suspend fun run(
        tag: String, cmd: String, stdin: ByteArray?, start: Long, totalMs: Long, kind: ExecKind, periodic: Boolean,
        outcome: (String) -> Unit,
    ): ExecResult {
        val rule = CrpPrescan.RULES[tag]
        val budgetMs = when {
            rule?.exp == true -> minOf(totalMs, MAX_WRITE_MS)
            // a one-off read leaves Stage A the floor of its route twice, to open and to answer; of a short call half
            rule?.feature == true && !periodic && kind != ExecKind.POLL -> (totalMs - 2 * routeFloorMs()).coerceAtLeast(totalMs / 2)
            else -> totalMs
        }
        val deadline = start + budgetMs
        val link = conn.link() ?: throw ExecUnavailable(ExecUnavailableReason.NOT_UP, "crp not up")
        // asked of the very link the call uses: a daemon without rpc.cmd may know the tag and would run it unchecked
        if (!speaks(link, rule)) throw ExecUnavailable(ExecUnavailableReason.NOT_UP, "crp: rpc.exec or rpc.cmd not negotiated")
        val daemon = clockOf(link)
        val ahead = daemon.ahead()
        if (rule?.exp == true && ahead == null) throw ExecUnavailable(ExecUnavailableReason.NOT_UP, "crp: the daemon's clock is not known")
        if ((denied[tag] ?: 0) >= DENIED_LIMIT) {
            outcome("err=${CrpRefusal.Kind.TAG_OFF.wire}")
            throw refusal(CrpRefusal.Kind.TAG_OFF, "denied")
        }
        val wireKind = if (kind == ExecKind.LONG) "long" else "short"
        // measured with the largest id the wire allows and the full budget: the header actually sent (its id from the
        // link counter, its ms = what is left) is never longer, so a call that passed cannot exceed size/frame by a digit
        val probe = header(PROBE_ID, tag, cmd, budgetMs, wireKind, if (rule?.exp == true) PROBE_ID else null)
        // the daemon's own rules first (Go's order, RK-10), then our tighter stdin cap (E1b)
        (CrpPrescan.check(tag, cmd, "exec", probe, stdin, link.maxFrame) ?: if ((stdin?.size ?: 0) > maxStdin) "stdin-size" else null)?.let { why ->
            if (loud(tag)) note("rpc ${CrpLog.word(tag)} prescan=${CrpLog.word(why)}")
            outcome("prescan=${CrpLog.word(why)}")
            throw refusal(CrpRefusal.Kind.PRESCAN, why)
        }
        val interactive = !(periodic || kind == ExecKind.POLL || tag == TaggedExec.LOGSHIP)
        // P7 (RK-13) + Q4 (VK-3): a one-off waits for a slot at most half of what is left of its budget ABOVE the floor of
        // Stage A's route; no slot then is what E_BUSY is — nothing ran, Stage A takes it with at least that floor (half of
        // the rest on top). A periodic call never waits: its tick is skipped
        val slotWait = (((if (rule?.exp == true) budgetMs else totalMs) - routeFloorMs()) / 2).coerceAtLeast(0)
        if (!take(interactive, if (interactive) start + slotWait else deadline)) {
            if (interactive) {
                note("rpc ${CrpLog.word(tag)} err=no-slot")
                outcome("err=${CrpRefusal.Kind.BUSY.wire}")
                throw refusal(CrpRefusal.Kind.BUSY, "no-slot")
            }
            if (loud(tag)) onPollSkipped(serverId)
            outcome("err=${ExecUnavailableReason.GATE_TIMEOUT.name}")
            throw ExecUnavailable(ExecUnavailableReason.GATE_TIMEOUT, "crp: no rpc slot (the interactive reserve stays free), tick skipped")
        }
        try {
            val r = try {
                call(link, tag, cmd, stdin, deadline, wireKind, !interactive, if (rule?.exp == true) daemon else null)
            } catch (e: ExecUnavailable) {
                outcome("err=" + (e.crpRefusal?.kind?.wire ?: e.reason.name))
                throw e
            }
            outcome("rc=${r.exitStatus}")
            // B2a E5 (KC-15): no exit status on a periodic call = the tick is skipped (its previous state stays)
            // (a tag of rpc.cmd: its caller decides, crpNext)
            if (!interactive && r.exitStatus < 0 && rule?.feature != true) {
                onPollSkipped(serverId)
                throw ExecUnavailable(ExecUnavailableReason.GATE_TIMEOUT, "crp: no exit status, tick skipped")
            }
            return r
        } finally {
            inUse.update { it - 1 }
        }
    }

    private fun header(id: Long, tag: String, cmd: String, ms: Long, kind: String, exp: Long?) = buildJsonObject {
        put("id", id)
        put("m", "exec")
        put("tag", tag)
        put("cmd", cmd)
        put("ms", ms.coerceAtLeast(1))
        put("kind", kind)
        if (exp != null) put("exp", exp)
    }

    /**
     * One slot of [MAX_IN_FLIGHT]; a non-interactive caller only while more than the reserve are free, never waiting; an
     * interactive one waits until [deadline] at most.
     */
    private suspend fun take(interactive: Boolean, deadline: Long): Boolean {
        val cap = if (interactive) MAX_IN_FLIGHT else MAX_IN_FLIGHT - INTERACTIVE_RESERVE
        while (true) {
            val seen = inUse.value
            if (seen < cap && inUse.compareAndSet(seen, seen + 1)) return true
            if (seen < cap) continue
            if (!interactive) return false
            val left = deadline - clock()
            if (left <= 0) return false
            withTimeoutOrNull(left) { inUse.first { it < cap } }
        }
    }

    private suspend fun call(
        link: CrpLink, tag: String, cmd: String, stdin: ByteArray?, deadline: Long, wireKind: String, periodic: Boolean,
        /** Set for a write: its `exp` is [deadline] on this clock. */
        daemon: DaemonClock?,
    ): ExecResult {
        val id = link.nextId()
        // nothing was sent yet: a link that ended while this call waited for its slot is "CRP not up" (P3)
        val ch = link.register(id) ?: throw ExecUnavailable(ExecUnavailableReason.NOT_UP, "crp connection lost before the call was sent")
        try {
            if (conn.link() !== link) throw ExecUnavailable(ExecUnavailableReason.NOT_UP, "crp stopped or replaced before the call was sent")
            val left = deadline - clock()
            if (left <= 0) throw fail(tag, "client-timeout", ExecUnavailableReason.TIMEOUT)
            val exp = daemon?.let { d ->
                deadline + (d.ahead() ?: throw ExecUnavailable(ExecUnavailableReason.NOT_UP, "crp: the daemon's clock is not known"))
            }
            // stays open on every way out but a certain answer, a cancelled caller included
            val open = if (daemon != null) WriteFence.sent(serverId, TaggedExec.WRITES.getValue(tag), left) else null
            try {
                val sent = try {
                    withTimeoutOrNull(left) { link.send(CrpType.RPC, header(id, tag, cmd, left, wireKind, exp), stdin) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: CrpNotSent) { // not one byte left: the daemon cannot have run it, Stage A is safe
                    throw ExecUnavailable(ExecUnavailableReason.NOT_UP, "crp connection lost before the call was sent")
                } catch (_: Exception) {
                    throw fail(tag, "send", ExecUnavailableReason.IO)
                }
                if (sent == null) throw fail(tag, "client-timeout", ExecUnavailableReason.TIMEOUT) // the write did not finish in time
                val result = withTimeoutOrNull((deadline - clock()).coerceAtLeast(1)) { collect(ch, tag, periodic) }
                    ?: throw fail(tag, "client-timeout", ExecUnavailableReason.TIMEOUT)
                if (result.exitStatus >= 0) { open?.settled(); daemon?.ran() }
                return result
            } catch (e: ExecUnavailable) {
                // it certainly did not run: not sent, refused, expired, or the E_BUSY of a call that never waits (GATE_TIMEOUT)
                if (e.reason == ExecUnavailableReason.NOT_UP || e.reason == ExecUnavailableReason.GATE_TIMEOUT || e.crpRefusal != null) open?.settled()
                // our reading of its clock lags by the way of the WELCOME, so a frame held up may expire a little early
                if (e.crpRefusal?.kind == CrpRefusal.Kind.EXPIRED && clock() < deadline - WriteFence.GRACE_MS) daemon?.expiredEarly()
                throw e
            }
        } finally {
            link.unregister(id) // a late RPCRES finds no channel and is dropped
        }
    }

    /** RPCPART pieces in order, then RPCRES: the whole stdout or an [ExecUnavailable]; never a partial `ok`. */
    private suspend fun collect(ch: kotlinx.coroutines.channels.ReceiveChannel<CrpFrame>, tag: String, periodic: Boolean): ExecResult {
        val out = ByteArrayOutputStream()
        val maxOut = CrpPrescan.RULES[tag]?.stdout ?: CrpPrescan.MAX_STDOUT
        var expected = 0L
        fun take(blob: ByteArray?) {
            if (blob == null) return
            if (blob.size > CrpPrescan.MAX_PIECE) throw fail(tag, "piece", ExecUnavailableReason.IO)
            if (out.size().toLong() + blob.size > maxOut) throw fail(tag, "output", ExecUnavailableReason.IO)
            out.write(blob)
        }
        while (true) {
            val f = ch.receiveCatching().getOrNull() ?: throw fail(tag, "lost", ExecUnavailableReason.IO)
            when (f.type) {
                CrpType.RPCPART -> {
                    if (f.int("part") != expected) throw fail(tag, "part", ExecUnavailableReason.IO)
                    take(f.blob)
                    expected++
                }
                CrpType.RPCRES -> {
                    if (f.bool("ok") != true) throw failed(tag, f.str("code"), f.str("rule"), periodic)
                    val part = f.int("part")
                    if (part != null && part != expected) throw fail(tag, "part", ExecUnavailableReason.IO)
                    take(f.blob)
                    return ExecResult(String(out.toByteArray(), Charsets.UTF_8), f.int("rc")?.toInt() ?: -1)
                }
                CrpType.ERR -> throw failed(tag, f.str("code"), f.str("rule"), periodic)
                else -> Unit
            }
        }
    }

    /** `ok:false` (or ERR re:RPC) ⇒ the contract's reason. */
    private fun failed(tag: String, code: String?, rule: String?, periodic: Boolean): ExecUnavailable = when (code) {
        "E_TIMEOUT" -> fail(tag, "E_TIMEOUT", ExecUnavailableReason.TIMEOUT)
        CrpCmd.EXPIRED -> fail(tag, CrpCmd.EXPIRED, ExecUnavailableReason.TIMEOUT)
            .also { it.initCause(CrpRefusal(CrpRefusal.Kind.EXPIRED, CrpCmd.EXPIRED)) }
        "E_BUSY" -> if (periodic) {
            if (loud(tag)) onPollSkipped(serverId)
            fail(tag, "E_BUSY", ExecUnavailableReason.GATE_TIMEOUT)
        } else {
            note("rpc ${CrpLog.word(tag)} err=E_BUSY")
            refusal(CrpRefusal.Kind.BUSY, "E_BUSY") // E5: the child never ran — the caller takes Stage A
        }
        "E_DENIED" -> {
            val r = CrpLog.word(rule)
            val n = denied.merge(tag, 1, Int::plus) ?: 1
            if (loud(tag)) log("CRP $serverId rpc ${CrpLog.word(tag)} denied=$r")
            if (n == DENIED_LIMIT && loud(tag)) log("CRP $serverId rpc ${CrpLog.word(tag)} off denied=$n")
            refusal(CrpRefusal.Kind.DENIED, r)
        }
        else -> fail(tag, CrpLog.word(code ?: "none"), ExecUnavailableReason.IO) // E_OUTPUT, unknown: never a partial ok
    }

    private fun fail(tag: String, what: String, reason: ExecUnavailableReason): ExecUnavailable {
        if (loud(tag)) note("rpc ${CrpLog.word(tag)} err=$what")
        return ExecUnavailable(reason, "crp rpc failed: $what")
    }

    private fun refusal(kind: CrpRefusal.Kind, rule: String): ExecUnavailable =
        ExecUnavailable(ExecUnavailableReason.NOT_UP, "crp ${kind.wire}").also { it.initCause(CrpRefusal(kind, CrpLog.word(rule))) }

    /** A log line about `logship` would itself be shipped: its failures are only counted (`ExecStats`). */
    private fun loud(tag: String) = tag != TaggedExec.LOGSHIP

    private fun note(what: String) {
        limiter.admit(what)?.let { held -> log("CRP $serverId $what" + if (held > 0) " repeated=$held" else "") }
    }
}
