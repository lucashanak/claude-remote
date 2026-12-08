package com.clauderemote.model

import com.clauderemote.session.service.UsageService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The usage endpoint's `cedar_ember` block (shape seen 2026-12-08 on three logins) → full and Fable resets. */
class LimitResetsTest {
    private fun grant(id: String, clears: String, left: Int, ends: String, usable: Boolean) =
        """{"id":"$id","label":null,"type":"full","resets_total":1,"resets_left":$left,"starts_at":null,"ends_at":"$ends",""" +
            """"clears":[$clears],"paused":false,"usable_now":$usable,"use_requires_limit":false,"percent_used":{"five_hour":2,"seven_day":83},""" +
            """"blocking":[],"arm":null,"unavailable_reason":${if (left == 0) "\"exhausted\"" else "null"},"gives_back_weekly":false}"""

    private val full = grant("full-reset-2611", "\"five_hour\",\"seven_day\",\"seven_day_overage_included\"", 1, "2026-12-10T22:00:00+00:00", true)
    private val fable = grant("launch-2610-fable", "\"five_hour\",\"seven_day_overage_included\"", 1, "2027-03-09T07:59:59.5+00:00", true)
    private val fable6 = grant("launch-2610-fable-6mo", "\"five_hour\",\"seven_day_overage_included\"", 1, "2027-03-09T07:59:59Z", false)

    private fun answer(grants: String, next: String = "full-reset-2611") =
        """{"five_hour":{"utilization":2.0,"resets_at":"2026-12-09T03:40:00.2+00:00"},"seven_day":{"utilization":83.0},""" +
            """"cedar_ember":{"eligible":true,"at_limit":false,"exhausted":[],"next_grant_id":"$next","grants":[$grants]},"limits":[]}""" +
            "\nHTTP:200"

    @Test fun countsFullAndFableResetsAndTheirExpiry() {
        val r = LimitResets.parse(answer("$full,$fable,$fable6"))!!
        assertEquals(1, r.fullLeft)
        assertEquals(2, r.fableLeft)
        assertEquals(java.time.Instant.parse("2026-12-10T22:00:00Z").toEpochMilli(), r.firstExpiryMs(full = true))
        assertEquals(java.time.Instant.parse("2027-03-09T07:59:59Z").toEpochMilli(), r.firstExpiryMs(full = false))
        assertEquals("full-reset-2611", r.next?.id)
        assertTrue(r.next!!.full)
    }

    @Test fun aUsedFullResetCountsZeroAndHasNoExpiry() {
        val used = grant("full-reset-2611", "\"five_hour\",\"seven_day\"", 0, "2026-12-10T22:00:00+00:00", false)
        val r = LimitResets.parse(answer("$used,$fable", next = "launch-2610-fable"))!!
        assertEquals(0, r.fullLeft)
        assertEquals(1, r.fableLeft)
        assertNull(r.firstExpiryMs(full = true))
        assertEquals("exhausted", r.grants.first().unavailableReason)
        assertEquals(false, r.next!!.full)
    }

    @Test fun noBlockOrGarbageIsNull() {
        assertNull(LimitResets.parse("""{"five_hour":{"utilization":2.0},"cedar_ember":null}"""))
        assertNull(LimitResets.parse("""{"five_hour":{"utilization":2.0}}"""))
        assertNull(LimitResets.parse("{}\nHTTP:429"))
        assertNull(LimitResets.parse("not json"))
        assertNull(LimitResets.parse("""{"cedar_ember":{"grants":"weird"}}"""))
        assertEquals(0, LimitResets.parse("""{"cedar_ember":{"grants":[{"no_id":1}]}}""")!!.grants.size)
    }

    @Test fun theBucketsParserIgnoresTheBlock() {
        // the grants' `percent_used` objects carry no `utilization`: no bogus bucket comes out of the new block
        val keys = UsageService.parseUsageBuckets(answer("$full,$fable"), 0).map { it.key }
        assertEquals(listOf("five_hour", "seven_day"), keys)
    }

    @Test fun theProbeAsksForTheResets() {
        assertTrue("oauth/usage?cedar_ember=1\"" in com.clauderemote.session.service.rateLimitCmd("\$HOME/.claude"))
    }
}
