package com.clauderemote.session.wear

/**
 * What the `/sessions` payload says about a row, reduced to what the watch reads (battery lane, 2026-12-05).
 * The wrist only looks at: APPROVAL_NEEDED rows (list, tile count, notification, with title/prompt/body), DISCONNECTED
 * (kept as is, no cancel), and a row leaving approval or the snapshot (WORKING/IDLE/WAITING only mean "not approval").
 * `status` is never read. While Claude streams, activity and status churn on ~51 rows the watch ignores, and every flip
 * changed the bytes, so the Data Layer synced them; projected, the bytes change only when something the wrist uses does.
 * Trade-off: a watch build older than 2026-11-08 that drew the full session list would show every non-approval row
 * as IDLE/ACTIVE; the current wearApp never reads those fields.
 * Applied to the encoded payload only: the phone's urgency edges and summaries keep seeing the real activity.
 */
object WatchPayloadProjection {
    const val APPROVAL = "APPROVAL_NEEDED"
    const val DISCONNECTED = "DISCONNECTED"
    const val PLACEHOLDER_ACTIVITY = "IDLE"
    const val CONSTANT_STATUS = "ACTIVE"

    fun activity(real: String): String =
        if (real == APPROVAL || real == DISCONNECTED) real else PLACEHOLDER_ACTIVITY

    fun status(@Suppress("UNUSED_PARAMETER") real: String): String = CONSTANT_STATUS

    /** The prompt identity only matters on an approval row (WaitingRules.isActionable). */
    fun prompt(realActivity: String, prompt: String?): String? = prompt.takeIf { realActivity == APPROVAL }
}
