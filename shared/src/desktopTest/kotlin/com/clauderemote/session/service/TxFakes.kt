package com.clauderemote.session.service

import com.clauderemote.session.service.crp.layer.CrpStreamHost
import com.clauderemote.session.service.crp.ev.CrpEvents
import com.clauderemote.session.service.crp.tx.CrpTxListener
import com.clauderemote.session.service.crp.tx.CrpTxWatches
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * The `CrpTxWatches` of the addendum (§2.3), faked: records the calls CS makes, lets a test play CT's side. It models CT's hold
 * of wids (dodatek B2bc-2 V5): a `watch` holds the session until its `unwatch`, across attempts; [crpUp] plays CT's next Up —
 * it SUBs every wid it holds by itself (whatever CS thinks), then tells the listener.
 */
internal class TxFakeWatches(override val serverId: String = "srv-1") : CrpTxWatches {
    val calls = CopyOnWriteArrayList<String>()
    @Volatile var sink: TranscriptSink? = null
    @Volatile var listener: CrpTxListener? = null
    val activeIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Called at each `watch`, before it is recorded (a test samples the state of the service at that instant). */
    @Volatile var onWatch: (String) -> Unit = {}
    /** Called at each `unwatch`, before it is recorded (RACSc-1: a preemption right before the call reaches CT). */
    @Volatile var onUnwatch: (String) -> Unit = {}
    val opens = AtomicInteger()
    /** The wids CT holds now (sessionId), in the order of their first `watch()` since their last `unwatch` (R6). */
    val held: MutableSet<String> = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
    /** The SUBs CT sent by itself on an Up ("SUB <sessionId> @<attempt>"). */
    val subs = CopyOnWriteArrayList<String>()

    override fun open(sink: TranscriptSink, listener: CrpTxListener) {
        if (this.sink != null) return
        this.sink = sink; this.listener = listener; opens.incrementAndGet()
    }
    override fun close() { calls += "close"; sink = null; listener = null }
    override fun watch(sessionId: String, uuid: String, cwd: String, offset: () -> Long) {
        onWatch(sessionId)
        held += sessionId
        calls += "watch $sessionId $uuid $cwd off=${offset()}"
    }
    override fun unwatch(sessionId: String) { onUnwatch(sessionId); held -= sessionId; calls += "unwatch $sessionId" }
    override fun active(sessionId: String): Boolean = sessionId in activeIds

    /** CT's Up of [attempt]: a SUB for every wid it holds (it keeps them across attempts), then `onTxUp`. */
    fun crpUp(attempt: Long) {
        synchronized(held) { held.toList() }.forEach { subs += "SUB $it @$attempt" }
        listener!!.onTxUp(serverId, attempt)
    }
}

/** The `CrpStreamHost` of the addendum (§2.5), faked; levers and attach are flows the test sets. */
internal class TxFakeHost(val watches: TxFakeWatches = TxFakeWatches(), attached: Boolean = true, lever: Boolean = true) : CrpStreamHost {
    override val attachedFlow = MutableStateFlow(attached)
    @Volatile override var released: Boolean = false
    val lever = MutableStateFlow(lever)
    val ensured = CopyOnWriteArrayList<String>()
    @Volatile var ensureResult = true

    override fun ensure(serverId: String): Boolean { ensured += serverId; return ensureResult }
    override fun streamEnabled(serverId: String, st: String): StateFlow<Boolean> = lever
    override fun streamsOff(serverId: String): Boolean = false
    override fun events(serverId: String): CrpEvents? = null
    override fun txWatches(serverId: String): CrpTxWatches? = watches
}
