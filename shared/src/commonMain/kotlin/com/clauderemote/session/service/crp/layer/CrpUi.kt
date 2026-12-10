package com.clauderemote.session.service.crp.layer

/**
 * The CRP line of a server in Settings (B2a E8, KHC-15), in English like the rest of Settings (E0). Pure, so the texts
 * are tested without Compose. Null = nothing to show (crd is off for the server).
 */
internal object CrpUi {
    fun statusText(s: CrpStatus?): String? {
        s ?: return null
        val base = when (s.kind) {
            "inactive" -> return null
            "waiting" -> "Relay channel: waiting for the app to finish starting"
            "up" -> "Relay channel: up"
            "connecting" -> "Relay channel: connecting"
            "down" -> when (s.cause) {
                null, "idle" -> "Relay channel: not connected yet (it connects with the next probe)"
                "absent" -> "Relay channel: crd is not installed there; probes use the exec channel (absent)"
                // dodatek B2a-4 R1: no new attempt until the stuck shim's channel ended or its transport went
                "shim-held" -> "Relay channel: down, the previous crd channel has not ended yet; probes use the exec channel (shim-held)"
                else -> "Relay channel: down, probes use the exec channel (${s.cause})"
            }
            "off" -> when (s.cause) {
                "strikes" -> "Relay channel: off until the app restarts after repeated failures (strikes)"
                "superseded" -> "Relay channel: off until the app restarts, another connection kept replacing it (superseded)"
                "jsch-window" -> "Relay channel: off, this build cannot read the SSH window (jsch-window)"
                else -> "Relay channel: off (${s.cause ?: "stopped"})"
            }
            else -> "Relay channel: ${s.kind}"
        }
        val tags = if (s.tagsOff.isEmpty()) "" else "; on the exec channel only: ${s.tagsOff.sorted().joinToString(", ")}"
        return base + tags
    }
}
