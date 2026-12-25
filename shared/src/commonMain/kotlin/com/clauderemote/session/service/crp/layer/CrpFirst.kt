package com.clauderemote.session.service.crp.layer

import com.clauderemote.connection.ChannelOpen
import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.ExecUnavailableReason
import com.clauderemote.session.service.crp.rpc.CrpRefusal
import kotlinx.coroutines.withTimeoutOrNull

/** What became of a command sent with a tag of [TaggedExec.CMD]. */
internal sealed interface CrpOutcome {
    /** The daemon answered `ok`; an `rc < 0` (the command did not end by itself) is still an unknown outcome to [crpNext]. */
    data class Done(val result: ExecResult) : CrpOutcome

    /** It certainly did not run: crd off, no connection, no clock, refused. [why] = [BUSY] when only the room was missing. */
    data class NotRun(val why: String) : CrpOutcome

    /** `E_EXPIRED`: by the daemon's clock it came behind its `exp`; it certainly did not run. */
    data object Expired : CrpOutcome

    /** It was sent and nobody knows what it did. */
    data class Unknown(val reason: ExecUnavailableReason) : CrpOutcome

    companion object {
        /** The [NotRun.why] of a full concurrency limit, the client's or the daemon's (`E_BUSY`). */
        val BUSY: String = CrpRefusal.Kind.BUSY.wire
    }
}

/** What the caller does with a [CrpOutcome]. */
internal enum class CrpNext {
    /** The result is the answer. */
    RESULT,

    /** A negative answer: Stage A is asked too, only its clear positive answer contradicts it ([ProbeAnswers]). */
    CONFIRM,

    /** The same command goes over Stage A, once. */
    STAGE_A,

    /** A periodic call leaves this turn out. */
    SKIP,

    /** The call failed; nothing is sent again. */
    FAIL,
}

/**
 * The one place that decides what follows [o] for a [tag] of [TaggedExec.CMD]; the older tags do not ask it. [leftMs] = what is
 * left of the caller's time: with none left, Stage A cannot run any more. A write is never sent twice, except `claudemd.save`:
 * the same save again ends in the same file.
 */
internal fun crpNext(tag: String, o: CrpOutcome, periodic: Boolean, leftMs: Long, negative: ProbeAnswers?): CrpNext {
    val write = tag in TaggedExec.WRITES
    val skips = periodic && !write
    val next = when {
        o is CrpOutcome.Done && o.result.exitStatus >= 0 ->
            if (!write && negative?.negative?.invoke(o.result.stdout) == true) CrpNext.CONFIRM else CrpNext.RESULT
        tag == TaggedExec.LOGSHIP -> CrpNext.FAIL // LogShipper keeps the lines and chooses the way of its next turn
        o is CrpOutcome.NotRun -> if (skips && o.why == CrpOutcome.BUSY) CrpNext.SKIP else CrpNext.STAGE_A
        skips -> CrpNext.SKIP
        o is CrpOutcome.Expired -> CrpNext.STAGE_A // the clocks disagree (a phone that slept), not the caller's time
        write && tag != TaggedExec.CLAUDEMD_SAVE -> CrpNext.FAIL
        else -> CrpNext.STAGE_A
    }
    return if (leftMs <= 0 && (next == CrpNext.STAGE_A || next == CrpNext.CONFIRM)) CrpNext.FAIL else next
}

/** The way over crd for the reads outside [com.clauderemote.session.service.ConnectionRegistry] (a shell of their own, a tab's). */
internal object CrpFirst {
    /** Set only by the setter of `ConnectionRegistry.crp`. */
    @Volatile
    var layer: CrpLayer? = null

    /** [gone] ended or its registry let go of it; the layer of another orchestrator stays. */
    fun drop(gone: CrpLayer) = synchronized(this) { if (layer === gone) layer = null }

    /**
     * The output of [cmd], over crd when the server has it for [tag], else from [stageA], which gets what is left of [totalMs].
     * null = no answer, or a [periodic] call that leaves this turn out. A negative answer of crd that Stage A could not confirm is
     * no answer either.
     */
    suspend fun read(
        serverId: String, tag: String, cmd: String, totalMs: Long, periodic: Boolean = false,
        negative: ProbeAnswers? = null, stageA: suspend (leftMs: Long) -> String?,
    ): String? {
        val started = System.nanoTime()
        val l = layer
        val t = l?.turn(serverId, tag, cmd, null, totalMs, periodic, negative)
        val done = (t?.outcome as? CrpOutcome.Done)?.result
        if (t?.next == CrpNext.RESULT || t?.next == CrpNext.CONFIRM) stat(serverId, ExecStats.CRP, tag, started)
        when (t?.next) {
            CrpNext.RESULT -> return done?.stdout
            CrpNext.SKIP, CrpNext.FAIL -> return null
            CrpNext.CONFIRM, CrpNext.STAGE_A, null -> Unit
        }
        val startedA = System.nanoTime()
        val out = stageA(t?.leftMs ?: totalMs) ?: return null
        stat(serverId, ExecStats.EXEC, tag, startedA)
        if (t?.next == CrpNext.CONFIRM && negative?.positive?.invoke(out) == true) l?.noteParityMismatch(serverId, tag)
        return out
    }

    /**
     * [block] of a Stage A within [leftMs], null = the time is up. With all of [totalMs] left crd took nothing: then the call has
     * only the limits it always had. [block] must end when it is cancelled.
     */
    suspend fun <T> within(leftMs: Long, totalMs: Long, block: suspend () -> T): T? =
        if (leftMs >= totalMs) block() else withTimeoutOrNull(leftMs) { block() }

    /** The time for a channel to open: never below the floor of an open, one that timed out leaves its slot taken in sshd. */
    fun openMs(leftMs: Long, atMost: Long): Int = leftMs.coerceIn(ChannelOpen.tuning.minOpenCfMs, atMost).toInt()

    private fun stat(serverId: String, route: String, tag: String, startedNanos: Long) =
        ExecStats.record(serverId, route, tag, (System.nanoTime() - startedNanos) / 1_000_000)
}
