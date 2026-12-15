package com.clauderemote.session.service

import com.clauderemote.session.service.crp.ev.CrpEvents
import com.clauderemote.session.service.crp.ev.EvConsumer
import com.clauderemote.session.service.crp.ev.EvPhase
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * B2b K4: a fake `CrpEvents` with the V2 semantics of dodatek B2bc-2 — [open]/[close] never wait: a short start lock guards
 * only the generation check of a call, never the call itself, so after [close] returned no call STARTS, one already running
 * may end after it. The test thread plays the source's worker ([phase], [clock], [line]). Every [open]/[close] records whether
 * its caller held [watched] monitors (the sink's): EvRoute must never call it under them.
 */
internal class EvFakeEvents(override val serverId: String = "srv-k1") : CrpEvents {
    override val phase = MutableStateFlow<EvPhase>(EvPhase.Closed)
    private val startLock = Any()
    private var consumer: EvConsumer? = null
    val opens = AtomicInteger()
    val closes = AtomicInteger()
    /** Monitors EvRoute must not hold while it calls open/close (V2, BA17). */
    @Volatile var watched: List<() -> Any?> = emptyList()
    val lockViolations = CopyOnWriteArrayList<String>()

    private fun checkLocks(what: String) {
        for (m in watched) m()?.let { if (Thread.holdsLock(it)) lockViolations += "$what under the monitor of ${it.javaClass.simpleName}" }
    }

    override fun open(consumer: EvConsumer) {
        checkLocks("open")
        synchronized(startLock) { if (this.consumer != null) return; this.consumer = consumer }
        opens.incrementAndGet()
        phase.value = EvPhase.Idle
    }

    override fun close() {
        checkLocks("close")
        synchronized(startLock) { consumer = null }
        closes.incrementAndGet()
        phase.value = EvPhase.Closed
    }

    val isOpen: Boolean get() = synchronized(startLock) { consumer != null }

    /** One call of the source's worker: started only while open (checked under the start lock), run outside it. */
    private fun call(block: (EvConsumer) -> Unit): Boolean {
        val c = synchronized(startLock) { consumer } ?: return false
        block(c)
        return true
    }

    fun phase(p: EvPhase): Boolean = call { phase.value = p; it.onPhase(p) }
    fun clock(attempt: Long, skewMs: Long = 0, errMs: Long = 1_000) = call { it.onClock(attempt, skewMs, errMs) }
    fun line(attempt: Long, src: String, text: String) = call { it.onLine(attempt, src, text.toByteArray()) }
}
