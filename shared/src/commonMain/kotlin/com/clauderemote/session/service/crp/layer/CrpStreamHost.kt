package com.clauderemote.session.service.crp.layer

import com.clauderemote.session.service.crp.ev.CrpEvents
import com.clauderemote.session.service.crp.tx.CrpTxWatches
import kotlinx.coroutines.flow.StateFlow

/** The streams side of the CRP layer (rez §1.2). Thread-safe, non-blocking. */
internal interface CrpStreamHost {
    /** True once the platform attached CRP (and not released); registration before attach waits on it (KBK-7). */
    val attachedFlow: StateFlow<Boolean>

    /** Terminal (R2): true after `close()`/`releaseExecLayer`, forever. */
    val released: Boolean

    /**
     * Start [serverId]'s connection without a tagged call, through exactly the gates of `route` (attached, !closed, crdOn — else
     * stopServer —, !offReason, windowReadable) and !streamsOff (KCK-6, KBK-7). true = a connection runs (or already ran);
     * false = a gate refused, the caller stays on Stage A. Idempotent.
     */
    fun ensure(serverId: String): Boolean

    /** crd ∧ the lever (`crd-ev` for "ev", `crd-tx` for "tx", L5) for [serverId], live. The app's only view of the levers. */
    fun streamEnabled(serverId: String, st: String): StateFlow<Boolean>

    /** R1: true once 6 flaps in 10 min put [serverId]'s streams on Stage A until the app restarts. */
    fun streamsOff(serverId: String): Boolean

    /** The server's ev source, stable for this layer's life; null = no ev in this build or released. */
    fun events(serverId: String): CrpEvents?

    /** The server's tx watches, stable for this layer's life; null = no tx in this build or released. */
    fun txWatches(serverId: String): CrpTxWatches?
}
