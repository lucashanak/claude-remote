package com.clauderemote.session.service.crp.layer

import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.ExecUnavailableReason
import com.clauderemote.session.service.crp.rpc.CrpRefusal

/** What became of a command sent with a tag of [TaggedExec.CMD]. */
internal sealed interface CrpOutcome {
    /** The daemon answered `ok`; an `rc < 0` (the command did not end by itself) is still an unknown outcome to [crpNext]. */
    data class Done(val result: ExecResult) : CrpOutcome

    /** It certainly did not run: crd off, no connection, no clock, refused. [why] = [BUSY] when only the room was missing. */
    data class NotRun(val why: String) : CrpOutcome

    /** `E_EXPIRED`: it came behind its `exp` and did not run. */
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
        o is CrpOutcome.Expired -> CrpNext.FAIL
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

    /**
     * The output of [cmd], over crd when the server has it for [tag], else from [stageA], which gets what is left of [totalMs].
     * null = no answer, or a [periodic] call that leaves this turn out.
     */
    // Every call takes Stage A until the layer routes the tags of rpc.cmd.
    @Suppress("UNUSED_PARAMETER")
    suspend fun read(
        serverId: String, tag: String, cmd: String, totalMs: Long, periodic: Boolean = false,
        negative: ProbeAnswers? = null, stageA: suspend (leftMs: Long) -> String?,
    ): String? = stageA(totalMs)
}
