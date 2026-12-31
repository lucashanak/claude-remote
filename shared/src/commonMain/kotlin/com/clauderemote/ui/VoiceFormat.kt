package com.clauderemote.ui

import com.clauderemote.voice.assistant.VoiceItemState
import com.clauderemote.voice.assistant.VoiceOverview
import com.clauderemote.voice.assistant.VoiceReminder
import com.clauderemote.voice.assistant.VoiceTodo
import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/** Days and hours of the voice assistant in words. Always Prague time: the server reads "zítra v deset" by it and keeps a whole day as its midnight. */
internal object VoiceTime {
    val ZONE: ZoneId = try { ZoneId.of("Europe/Prague") } catch (_: DateTimeException) { ZoneId.systemDefault() }

    private val DAYS = listOf("po", "út", "st", "čt", "pá", "so", "ne")
    val MONTHS = listOf("leden", "únor", "březen", "duben", "květen", "červen", "červenec", "srpen", "září", "říjen", "listopad", "prosinec")

    fun date(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(ZONE).toLocalDate()
    fun time(ms: Long): LocalTime = Instant.ofEpochMilli(ms).atZone(ZONE).toLocalTime()

    /** [time] null = the whole day. */
    fun ms(date: LocalDate, time: LocalTime?): Long =
        (if (time == null) date.atStartOfDay(ZONE) else date.atTime(time).atZone(ZONE)).toInstant().toEpochMilli()

    fun clock(t: LocalTime): String = "${t.hour}:${t.minute.toString().padStart(2, '0')}"

    /** "po 4. 1.", with the year when it is not this one. */
    fun day(d: LocalDate, now: Long): String {
        val year = if (d.year == date(now).year || d.toEpochDay() - date(now).toEpochDay() in 0..60) "" else " ${d.year}"
        return "${DAYS[d.dayOfWeek.value - 1]} ${d.dayOfMonth}. ${d.monthValue}.$year"
    }

    /** "dnes", "dnes v 17:30", "zítra, čt 31. 12. v 10:00", "po 4. 1." */
    fun whenText(ms: Long, allDay: Boolean, now: Long): String {
        val d = date(ms)
        val day = when (d.toEpochDay() - date(now).toEpochDay()) {
            0L -> "dnes"
            1L -> "zítra, ${day(d, now)}"
            -1L -> "včera"
            else -> day(d, now)
        }
        return if (allDay) day else "$day v ${clock(time(ms))}"
    }

    /** When something was said: "dnes 14:12", "včera 22:03", "út 29. 12. 16:20". */
    fun saidAt(ms: Long, now: Long): String = whenText(ms, allDay = false, now).replace(" v ", " ")

    /** "9", "9:30", "9.30", "930" and "0930" as an hour; null = none of them. */
    fun parseClock(s: String): LocalTime? {
        val t = s.trim()
        val m = CLOCK.matchEntire(t) ?: return null
        val h = m.groupValues[1].toInt()
        val min = m.groupValues[2].ifEmpty { "0" }.toInt()
        return if (h in 0..23 && min in 0..59) LocalTime.of(h, min) else null
    }
    private val CLOCK = Regex("(\\d{1,2})(?:[:.]?(\\d{2}))?")

    /** The offers when a dictated reminder has no hour that lies ahead: label and time. */
    fun quick(now: Long): List<Pair<String, Long>> {
        val today = date(now)
        val evening = ms(today, LocalTime.of(20, 0))
        // not tomorrow twice: on a Sunday it is the Monday after
        val monday = today.plusDays(1).with(TemporalAdjusters.next(DayOfWeek.MONDAY))
        return listOfNotNull(
            "Zítra 9:00" to ms(today.plusDays(1), LocalTime.of(9, 0)),
            ("Dnes 20:00" to evening).takeIf { evening - now > 30 * 60_000 },
            "Po ${monday.dayOfMonth}. ${monday.monthValue}. 9:00" to ms(monday, LocalTime.of(9, 0)),
        )
    }
}

/** 1 úkol, 2 úkoly, 5 úkolů. */
internal fun czech(n: Int, one: String, few: String, many: String): String = "$n " + when (n) { 1 -> one; 2, 3, 4 -> few; else -> many }

/** The tasks and reminders in the order and the groups the screen shows them. */
internal class VoiceLists(overview: VoiceOverview?, now: Long) {
    private val today = VoiceTime.date(now)
    private fun dayOf(t: VoiceTodo) = t.dueMs?.let(VoiceTime::date)

    /** The dated first, the earliest on top. */
    val open: List<VoiceTodo> = overview?.todos.orEmpty().filter { !it.done }
        .sortedWith(compareBy({ it.dueMs ?: Long.MAX_VALUE }, { it.createdAtMs ?: 0 }))
    val done: List<VoiceTodo> = overview?.todos.orEmpty().filter { it.done }.sortedByDescending { it.doneAtMs ?: 0 }
    val late: List<VoiceTodo> = open.filter { t -> dayOf(t)?.isBefore(today) == true || t.dueMs != null && !t.allDay && t.dueMs < now }
    val dueToday: List<VoiceTodo> = open.filter { t -> dayOf(t) == today && t !in late }
    val reminders: List<VoiceReminder> = overview?.reminders.orEmpty().sortedBy { it.whenMs ?: Long.MAX_VALUE }
    val todayReminders: List<VoiceReminder> = reminders.filter { r -> r.whenMs != null && !VoiceTime.date(r.whenMs).isAfter(today) }
}

/** What waits for the user: items to decide about, and dictations [pending] in this device. */
internal fun voiceWaiting(overview: VoiceOverview?, pending: Int): Int =
    overview?.inbox.orEmpty().sumOf { d -> d.items.count { it.state == VoiceItemState.WAITING }.coerceAtLeast(1) } + pending

/** The line under "Úkoly a poznámky" of the Launcher and the Velín. */
internal fun voiceSummary(overview: VoiceOverview?, now: Long): String {
    if (overview == null) return "diktát, úkoly, připomínky"
    val l = VoiceLists(overview, now)
    val due = l.late.size + l.dueToday.size
    return listOfNotNull(
        if (due > 0) "$due na dnes" else null,
        if (l.todayReminders.isNotEmpty()) czech(l.todayReminders.size, "připomínka", "připomínky", "připomínek") else null,
    ).joinToString(" · ").ifEmpty { if (l.open.isEmpty()) "nic na dnes" else "na dnes nic · " + czech(l.open.size, "úkol", "úkoly", "úkolů") }
}
