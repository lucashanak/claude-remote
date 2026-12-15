package com.clauderemote.session.service

import com.clauderemote.session.service.crp.ev.CrpEvents
import com.clauderemote.session.service.crp.layer.CrpStreamHost
import com.clauderemote.session.service.crp.tx.CrpTxWatches
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicInteger

/** B2b K4: a fake `CrpStreamHost` for one server's ev — gates and levers set by the test, no connection at all. */
internal class EvFakeHost(val events: EvFakeEvents = EvFakeEvents()) : CrpStreamHost {
    override val attachedFlow = MutableStateFlow(true)
    @Volatile override var released = false
    /** `crd ∧ crd-ev` of the server. */
    val lever = MutableStateFlow(true)
    @Volatile var off = false
    @Volatile var ensureOk = true
    val ensures = AtomicInteger()

    override fun ensure(serverId: String): Boolean { ensures.incrementAndGet(); return ensureOk }
    override fun streamEnabled(serverId: String, st: String): StateFlow<Boolean> = lever
    override fun streamsOff(serverId: String): Boolean = off
    override fun events(serverId: String): CrpEvents? = if (released) null else events
    override fun txWatches(serverId: String): CrpTxWatches? = null
}
