package com.clauderemote.session.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Heavy transfers of one server that run at once. */
internal const val HEAVY_PER_SERVER = 2

private val slots = ConcurrentHashMap<String, Semaphore>()

/**
 * Marks work whose exec and SFTP channels leave the interactive reserve alone: [GatedExecChannels] gives them a SHORT permit
 * only while more than `interactiveReserve` are free, as it does a poll, but they wait for one. The count alone would not
 * do: with crd on there are 5 SHORT permits, and two transfers with three polls beside them are all of them.
 */
internal object KeepsReserve : AbstractCoroutineContextElement(Key) {
    object Key : CoroutineContext.Key<KeepsReserve>
}

/**
 * [block] as one of at most [HEAVY_PER_SERVER] heavy transfers of [serverId]: an upload, a picture out of a transcript, a
 * part of its history. They take many seconds each, and all of them at once left no channel for the answer to a dialog.
 * What does not fit waits its turn, first come first served, and [onWait] hears true when the wait begins and false when it
 * ends, so that the screen can say so. A time limit of the transfer belongs inside [block]. Do not nest.
 */
internal suspend fun <T> withHeavyTransfer(serverId: String, onWait: (Boolean) -> Unit = {}, block: suspend () -> T): T {
    val slot = slots.getOrPut(serverId) { Semaphore(HEAVY_PER_SERVER) }
    if (!slot.tryAcquire()) {
        onWait(true)
        try { slot.acquire() } finally { onWait(false) }
    }
    try {
        return withContext(KeepsReserve) { block() }
    } finally {
        slot.release()
    }
}

/** The sessions whose upload waits for its turn, one entry per upload. */
internal object WaitingUploads {
    private val ids = MutableStateFlow<List<String>>(emptyList())
    val sessions: StateFlow<List<String>> get() = ids
    fun set(sessionId: String, waits: Boolean) = ids.update { if (waits) it + sessionId else it - sessionId }
}
