package com.clauderemote.session.service.crp.conn

import com.clauderemote.session.service.crp.codec.Crp
import com.clauderemote.session.service.crp.codec.CrpType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * A frame of which not one byte was handed to the pipe (dodatek 3 P14, VK-04/VK-05/VA-5): its link had ended, the frame
 * was given up while it waited for its turn at the writer, a BYE was queued, or the connection's scope was gone. The daemon cannot have
 * run it, so an RPC is `NOT_UP` ([CrpLink.send]).
 */
internal class CrpNotSent(message: String) : java.io.IOException(message)

/**
 * The write side of one attempt's [CrpPipe] (dodatek 2 P2, RK-02/RA-2). One frame at a time; a frame goes out in pieces
 * of at most [CHUNK] bytes, and once its first piece started it is finished or the pipe is closed — never half a frame
 * on the wire (a caller cancelled meanwhile does not stop it), so nothing overtakes a frame that started.
 *
 * Which waiting frame goes next (batch B7): the control frames (HELLO, BYE, PING, PONG, STATE) before the short ones
 * before the bulk ones, an RPC that carries a stdin or is longer than one piece. Within a class first come, first served; every type but RPC
 * has one class whatever its size, so the SUB/UNSUB/ACK of a stream and the INs keep their order. Two RPCs have none: a
 * caller that needs one waits for the first answer. The choice is made when the pipe has room, not when the frame
 * came: one that arrives while a bulk frame still waits for room goes first. No class starves: a frame at the head of
 * its class lets at most [MAX_OVERTAKEN] others pass and is then next, before any higher class.
 *
 * A BYE ends the write side: from the moment it is queued no other frame starts, waiting or new — each gets
 * [CrpNotSent]. The daemon reads nothing behind a BYE and the client no answer, so a frame written then would only be
 * an unknown result; one that had started is finished in front of the BYE.
 *
 * [stalledMs] = how long the write side has been busy (a write waiting for its turn or running) without a piece
 * completing. The connection's liveness closes the pipe when that passes `2 × pingMs` ([CrpConnection]); closing is what
 * releases a write blocked in the transport ([CrpPipe.write]). A slow link that still moves a piece now and then is
 * progress, not a stall: 16 KiB take ~2.3 s at the ~7 KB/s of a bad Starlink/Cloudflare uplink.
 *
 * What the stall limit does NOT cover (VK-02/VA-2, dodatek 3 P12): a control frame (PING) waits behind the whole frame
 * being written — a 256 KiB stdin needs ~37 s at that rate, longer than the dead limit of `2 × 15 + 5 s` counted from the
 * last frame received. The connection therefore counts no silence while its PING still waits here: the dead limit runs
 * from the moment the PING really went to the pipe (`onStart` of [write], [CrpConnection]), and a frame in front that
 * stops moving is caught by the stall limit instead. Both rest on [CrpPipe.awaitRoom]/[CrpPipe.write] keeping at most
 * 128 KiB of our own data below the pipe (ZA-1, dodatek B2a-1 E1a): a transport that queues more makes a PING "go out"
 * before it can arrive.
 *
 * [onFailure] is told about every write the pipe refused (RK-07, VA-4: any failed write ends the attempt as `eof`).
 */
internal class CrpWriter(
    private val pipe: CrpPipe,
    private val io: CoroutineDispatcher,
    private val clock: () -> Long,
    private val onFailure: () -> Unit = {},
) {
    companion object {
        const val CHUNK = 16 * 1024

        /** How many frames of other classes may pass the oldest waiting frame of a class (one more when a lower class is due too). */
        const val MAX_OVERTAKEN = 8

        private fun isBye(frame: ByteArray) = CrpType.of(frame[4].toInt() and 0xFF) == CrpType.BYE

        private const val CONTROL = 0
        private const val SHORT = 1
        private const val BULK = 2

        /** Bytes behind the header: length (4), type, flags, the header's length (2), the header. */
        private fun hasBlob(frame: ByteArray): Boolean =
            frame.size > 8 + ((frame[6].toInt() and 0xFF) shl 8 or (frame[7].toInt() and 0xFF))

        /** The class of an encoded frame, by the type byte behind its length; the HELLO alone comes behind the magic. */
        private fun classOf(frame: ByteArray): Int = when (CrpType.of(frame[4].toInt() and 0xFF)) {
            CrpType.BYE, CrpType.PING, CrpType.PONG, CrpType.STATE -> CONTROL
            CrpType.RPC -> if (frame.size > CHUNK || hasBlob(frame)) BULK else SHORT
            else -> if (frame[0] == Crp.MAGIC[0]) CONTROL else SHORT
        }
    }

    /** One frame waiting to start; [go] completes when it is its turn to wait for room and start. */
    private class Turn(val cls: Int, val bye: Boolean) {
        var go = CompletableDeferred<Unit>()
        var overtaken = 0
    }

    private val waiting = List(3) { ArrayDeque<Turn>() } // by class, in order of arrival; a frame leaves when it starts
    private var holder: Turn? = null // the one frame that may touch the pipe
    private var ending = false // a BYE was queued: nothing else starts any more
    private var busy = 0
    private var progressAt = 0L

    private fun enter() = synchronized(this) { if (busy++ == 0) progressAt = clock() }

    private fun leave() = synchronized(this) { busy-- }

    private fun progressed() = synchronized(this) { progressAt = clock() }

    /** Q2: the time the write in progress sat in the transport with the window open ([CrpPipe.stuckInTransportMs]). */
    fun stuckInTransportMs(): Long? = pipe.stuckInTransportMs()

    /** How long the write side has been busy without a piece going out; 0 when nothing is being written. */
    fun stalledMs(now: Long): Long = synchronized(this) { if (busy > 0) now - progressAt else 0 }

    /** Who goes next: the head of a class overtaken long enough (the lowest class first), else of the highest class. */
    private fun next(): Turn? {
        val heads = waiting.mapNotNull { it.firstOrNull() }
        return heads.lastOrNull { it.overtaken >= MAX_OVERTAKEN } ?: heads.firstOrNull()
    }

    // [Turn.go] is completed outside the monitor: on an unconfined dispatcher the frame is written inside `complete`

    private fun enqueue(me: Turn) {
        synchronized(this) {
            waiting[me.cls].addLast(me)
            if (me.bye) ending = true
            if (holder == null) me.also { holder = it } else null
        }?.go?.complete(Unit)
    }

    /**
     * The pipe has room: true = [me] starts now; false = a frame that came meanwhile goes first, [me] waits again.
     * Throws [CrpNotSent] when a BYE was queued; [finish] then hands the turn on, so the BYE gets it in the end.
     */
    private fun start(me: Turn): Boolean {
        val first = synchronized(this) {
            if (ending && !me.bye) throw CrpNotSent("crp frame given up: a BYE ends the connection")
            val n = next()!! // [me] at least
            if (n === me) {
                waiting[me.cls].removeFirst()
                waiting.forEachIndexed { cls, q -> if (cls != me.cls) q.firstOrNull()?.let { it.overtaken++ } }
            } else {
                me.go = CompletableDeferred()
                holder = n
            }
            n
        }
        if (first === me) return true
        first.go.complete(Unit)
        return false
    }

    /** [me] was written, failed or was given up while it waited; the next one gets the turn if [me] had it. */
    private fun finish(me: Turn) {
        synchronized(this) {
            waiting[me.cls].remove(me)
            if (holder === me) next().also { holder = it } else null
        }?.go?.complete(Unit)
    }

    /** E1a/KHC-06: a frame starts only with room below the pipe (a PING then really goes out at `onStart`). */
    private suspend fun awaitRoom() {
        try {
            pipe.awaitRoom()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            onFailure()
            throw e
        }
    }

    /**
     * Write one whole frame; throws when the pipe broke (or was closed under it). [onStart] runs right before the first
     * piece is handed to the pipe: until then nothing of the frame left (a cancellation while waiting for its turn sends
     * nothing).
     */
    suspend fun write(bytes: ByteArray, onStart: () -> Unit = {}) {
        val me = Turn(classOf(bytes), isBye(bytes))
        enter()
        try {
            enqueue(me)
            do {
                me.go.await()
                awaitRoom()
            } while (!start(me))
            onStart()
            withContext(io + NonCancellable) {
                var off = 0
                while (off < bytes.size) {
                    val n = minOf(CHUNK, bytes.size - off)
                    try {
                        pipe.write(if (off == 0 && n == bytes.size) bytes else bytes.copyOfRange(off, off + n))
                    } catch (e: Exception) {
                        onFailure()
                        throw e
                    }
                    off += n
                    progressed()
                }
            }
        } finally {
            finish(me)
            leave()
        }
    }
}
