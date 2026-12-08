package com.clauderemote.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * One limit-reset grant of a login ("Limit resets" in claude.ai's settings): a full reset (clears the weekly limit
 * too) or a Fable reset (the 5h window and Fable's weekly allowance, giving back what Fable used of the week).
 *
 * The data comes from the usage endpoint's `cedar_ember` block (`/api/oauth/usage?cedar_ember=1`), an internal,
 * experimental part of the API found in Claude Code 2.1.340: its shape can change without notice, so every field is
 * optional and a block that does not parse is ignored (the card then shows no resets, never wrong ones).
 */
data class LimitResetGrant(
    val id: String,
    val label: String?,
    /** Clears the weekly limit (`seven_day` in `clears`): a full reset. Otherwise a Fable reset. */
    val full: Boolean,
    val resetsLeft: Int,
    val resetsTotal: Int,
    /** Until when it can be used (epoch ms), null = not said. */
    val endsAtMs: Long?,
    val usableNow: Boolean,
    val unavailableReason: String?,
)

/** The limit resets of one login, keyed like the usage buckets ([com.clauderemote.session.service.UsageService.usageKey]). */
data class LimitResets(
    val grants: List<LimitResetGrant>,
    val nextGrantId: String?,
) {
    val fullLeft: Int get() = grants.filter { it.full }.sumOf { it.resetsLeft }
    val fableLeft: Int get() = grants.filterNot { it.full }.sumOf { it.resetsLeft }
    /** The soonest expiry among the grants of a kind that still have a reset left. */
    fun firstExpiryMs(full: Boolean): Long? =
        grants.filter { it.full == full && it.resetsLeft > 0 }.mapNotNull { it.endsAtMs }.minOrNull()
    /** The grant Claude Code's `/limit-reset` uses next, when the server named it. */
    val next: LimitResetGrant? get() = grants.firstOrNull { it.id == nextGrantId }

    companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        /**
         * The `cedar_ember` block of a usage-endpoint answer, or null: no block (a query without the switch, an old
         * cached answer, a login outside the experiment) or one that does not parse. [raw] may carry the probe's
         * trailing `HTTP:200` line.
         */
        fun parse(raw: String): LimitResets? {
            val body = raw.substringBeforeLast("\nHTTP:").trim()
            val root = try { json.parseToJsonElement(body) as? JsonObject } catch (_: Exception) { null } ?: return null
            val block = root["cedar_ember"] as? JsonObject ?: return null
            val grants = (block["grants"] as? JsonArray ?: return null).mapNotNull { el ->
                val g = el as? JsonObject ?: return@mapNotNull null
                val id = g.str("id") ?: return@mapNotNull null
                val clears = (g["clears"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                LimitResetGrant(
                    id = id,
                    label = g.str("label"),
                    full = "seven_day" in clears,
                    resetsLeft = g.int("resets_left") ?: 0,
                    resetsTotal = g.int("resets_total") ?: 0,
                    endsAtMs = g.str("ends_at")?.let(::isoToEpochMs),
                    usableNow = (g["usable_now"] as? JsonPrimitive)?.booleanOrNull == true,
                    unavailableReason = g.str("unavailable_reason"),
                )
            }
            return LimitResets(grants, block.str("next_grant_id"))
        }

        private fun JsonObject.str(k: String): String? =
            (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.contentOrNull
        private fun JsonObject.int(k: String): Int? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.intOrNull

        /** `2026-12-10T22:00:00.123+00:00` or `…Z` → epoch ms; null when it does not parse. */
        internal fun isoToEpochMs(iso: String): Long? = try {
            java.time.OffsetDateTime.parse(iso).toInstant().toEpochMilli()
        } catch (_: Exception) {
            try { java.time.Instant.parse(iso).toEpochMilli() } catch (_: Exception) { null }
        }
    }
}

