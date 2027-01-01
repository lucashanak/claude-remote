package com.clauderemote.session.service.crp.layer

import com.clauderemote.session.service.crp.pair.DeviceKeys
import com.clauderemote.session.service.crp.pair.PairingStore
import com.clauderemote.session.service.crp.path.RefusedPairings
import com.clauderemote.storage.KeyValueStore

/** What the direct path needs of the device: its pairings and its key. Blocking. Whoever pairs works on the same [store] and the same [keys]. */
internal class CrpNet(
    store: KeyValueStore,
    installId: String,
    val keys: DeviceKeys,
    /** The fingerprint of the SSH key saved for a server right now, null = none (or it cannot be read). */
    sshNow: (String) -> String?,
) {
    val records = PairingStore(store, installId, sshNow)
    val refused = RefusedPairings(store)
}
