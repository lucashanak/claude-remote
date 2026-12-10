package com.clauderemote.session.service.crp.conn

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A frame of which not one byte was handed to the pipe (dodatek 3 P14, VK-04/VK-05/VA-5): its link had ended, the frame
 * was given up while it waited for its turn at the writer, or the connection's scope was gone. The daemon cannot have
 * run it, so an RPC is `NOT_UP` ([CrpLink.send]).
 */
internal class CrpNotSent(message: String) : java.io.IOException(message)

/**
 * The write side of one attempt's [CrpPipe] (dodatek 2 P2, RK-02/RA-2). One frame at a time (a [Mutex], FIFO); a frame
 * goes out in pieces of at most [CHUNK] bytes, and once its first piece started it is finished or the pipe is closed —
 * never half a frame on the wire (a caller cancelled meanwhile does not stop it).
 *
 * [stalledMs] = how long the write side has been busy (a write waiting for the lock or running) without a piece
 * completing. The connection's liveness closes the pipe when that passes `2 × pingMs` ([CrpConnection]); closing is what
 * releases a write blocked in the transport ([CrpPipe.write]). A slow link that still moves a piece now and then is
 * progress, not a stall: 16 KiB take ~2.3 s at the ~7 KB/s of a bad Starlink/Cloudflare uplink.
 *
 * What the stall limit does NOT cover (VK-02/VA-2, dodatek 3 P12): a control frame (PING) waits behind the whole frame in
 * front of it — a 256 KiB stdin needs ~37 s at that rate, longer than the dead limit of `2 × 15 + 5 s` counted from the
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
    }

    private val lock = Mutex()
    private var busy = 0
    private var progressAt = 0L

    private fun enter() = synchronized(this) { if (busy++ == 0) progressAt = clock() }

    private fun leave() = synchronized(this) { busy-- }

    private fun progressed() = synchronized(this) { progressAt = clock() }

    /** Q2: the time the write in progress sat in the transport with the window open ([CrpPipe.stuckInTransportMs]). */
    fun stuckInTransportMs(): Long? = pipe.stuckInTransportMs()

    /** How long the write side has been busy without a piece going out; 0 when nothing is being written. */
    fun stalledMs(now: Long): Long = synchronized(this) { if (busy > 0) now - progressAt else 0 }

    /**
     * Write one whole frame; throws when the pipe broke (or was closed under it). [onStart] runs right before the first
     * piece is handed to the pipe: until then nothing of the frame left (a cancellation while waiting for the lock sends
     * nothing).
     */
    suspend fun write(bytes: ByteArray, onStart: () -> Unit = {}) {
        enter()
        try {
            lock.withLock {
                // E1a/KHC-06: the frame starts only with room below the pipe (a PING then really goes out at onStart)
                try {
                    pipe.awaitRoom()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onFailure()
                    throw e
                }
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
            }
        } finally {
            leave()
        }
    }
}
