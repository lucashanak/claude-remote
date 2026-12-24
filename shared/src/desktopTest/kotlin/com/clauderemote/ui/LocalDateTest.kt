package com.clauderemote.ui

import java.time.Instant
import java.time.ZoneId
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals

/** [localDate] against the real calendar, in zones on both sides of UTC. */
class LocalDateTest {
    @Test
    fun theDateIsTheLocalOne() {
        val before = TimeZone.getDefault()
        try {
            for (zone in listOf("Europe/Prague", "UTC", "Pacific/Honolulu", "Asia/Kolkata", "Pacific/Auckland", "America/St_Johns")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone))
                for (day in listOf("2024-02-28", "2024-02-29", "2024-12-31", "2026-01-01", "2026-03-29", "2026-10-25", "2100-02-28"))
                    for (h in 0..23) {
                        val iso = "${day}T${h.toString().padStart(2, '0')}:30:00.000Z"
                        assertEquals(Instant.parse(iso).atZone(ZoneId.of(zone)).toLocalDate().toString(), localDate(iso), "$iso in $zone")
                    }
            }
        } finally {
            TimeZone.setDefault(before)
        }
    }
}
