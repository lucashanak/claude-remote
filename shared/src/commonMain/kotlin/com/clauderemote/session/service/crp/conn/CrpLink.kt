package com.clauderemote.session.service.crp.conn

import com.clauderemote.session.service.crp.codec.CrpCodec
import com.clauderemote.session.service.crp.codec.CrpFrame
import com.clauderemote.session.service.crp.codec.CrpType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.atomic.AtomicLong

/**
 * One established connection (after WELCOME) as the RPC layer sees it. RPC ids are unique within the link only
 * (B0-spec §2.5, §6.1): a result is routed only to a caller of the link it arrived on, so nothing of a lost connection
 * ever reaches a caller of the next one; when the link ends every waiting caller sees its channel closed (`IO`).
 */
internal class CrpLink internal constructor(
    val attempt: Long,
    val proto: Int,
    /** Features of WELCOME that this client also offered: nothing else may be used (§2.3). */
    val feats: List<String>,
    val maxFrame: Int,
    private val writer: CrpWriter,
    /** The connection's scope: a frame is written there, so a caller that gives up never stops it half-way. */
    private val scope: CoroutineScope,
) {
    private val ids = AtomicLong(0)
    private val pending = HashMap<Long, Channel<CrpFrame>>()
    private var ended = false

    /** A frame on its way to the writer; [started] = its first piece was handed to the pipe. */
    private class Send {
        @Volatile var started = false
        var job: Job? = null
    }

    private val sends = HashSet<Send>()

    fun nextId(): Long = ids.incrementAndGet()

    /** A channel for the frames of RPC [id]; null when the link has already ended. */
    fun register(id: Long): Channel<CrpFrame>? = synchronized(pending) {
        if (ended) null else Channel<CrpFrame>(Channel.UNLIMITED).also { pending[id] = it }
    }

    fun unregister(id: Long) {
        synchronized(pending) { pending.remove(id) }?.close()
    }

    /** RPCs still waiting for their result. */
    fun inFlight(): Int = synchronized(pending) { pending.size }

    val isEnded: Boolean get() = synchronized(pending) { ended }

    /** Hand an RPCPART/RPCRES to its caller; a frame for an id nobody waits for (late, after a timeout) is dropped. */
    internal fun route(id: Long, frame: CrpFrame): Boolean {
        val ch = synchronized(pending) { pending[id] } ?: return false
        return ch.trySend(frame).isSuccess
    }

    /**
     * The connection ended: every waiting caller's channel is closed, and a frame still waiting for its turn is given
     * up at once — its caller gets [CrpNotSent] (`NOT_UP`) instead of waiting behind a write that may never return.
     */
    internal fun end() {
        val (all, writing) = synchronized(pending) {
            ended = true
            (pending.values.toList() to sends.toList()).also { pending.clear() }
        }
        all.forEach { it.close() }
        writing.forEach { it.job?.cancel() } // one already being written goes on (NonCancellable) until the pipe closes
    }

    /** Frames handed to [send] whose write has not finished (tests: nothing is left behind). */
    internal fun sendsInFlight(): Int = synchronized(pending) { sends.size }

    /**
     * Write one frame. Waiting for it is cancellable (a caller's deadline, dodatek 2 P2 c): cancelled while the frame
     * still waits for the write lock, nothing is sent; once it is being written it is finished in the background or
     * ends with the pipe (the liveness closes a pipe whose write side stalls). Throws [CrpNotSent] when not one byte of
     * the frame was handed to the pipe (the link ended first, or the connection's scope is gone — VK-04, VK-05), any
     * other exception when the write failed.
     */
    suspend fun send(type: CrpType, header: JsonObject, blob: ByteArray? = null) {
        val bytes = CrpCodec.encode(type, header, blob)
        val done = CompletableDeferred<Unit>()
        val send = Send()
        // LAZY: nothing of the frame may run before it is registered, so a link that ended meanwhile sends nothing
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                writer.write(bytes) { send.started = true }
                done.complete(Unit)
            } catch (e: Throwable) {
                done.completeExceptionally(
                    when {
                        !send.started -> e as? CrpNotSent ?: CrpNotSent("crp frame given up before it was sent")
                        e is CancellationException -> java.io.IOException("crp write cancelled")
                        else -> e
                    },
                )
            }
        }
        send.job = job
        val admitted = synchronized(pending) { if (ended) false else sends.add(send) }
        if (!admitted) {
            job.cancel()
            throw CrpNotSent("crp link ended before the frame was sent")
        }
        // a scope that is already cancelled never runs the body: the frame was not sent, say so at once (VK-04)
        job.invokeOnCompletion {
            synchronized(pending) { sends.remove(send) }
            done.completeExceptionally(CrpNotSent("crp connection scope gone before the frame was sent")) // no-op once done
        }
        job.start()
        try {
            done.await()
        } catch (e: CancellationException) {
            job.cancel()
            throw e
        }
    }
}
