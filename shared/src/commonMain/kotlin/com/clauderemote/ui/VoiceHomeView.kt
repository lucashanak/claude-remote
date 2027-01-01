package com.clauderemote.ui

import com.clauderemote.session.QuickTarget
import com.clauderemote.voice.assistant.VoiceHomeData
import com.clauderemote.voice.assistant.VoiceOverview
import com.clauderemote.voice.assistant.VoiceReminder
import com.clauderemote.voice.assistant.VoiceTodo

enum class VoiceHomeButton(val label: String, val short: String, val target: QuickTarget) {
    DICTATE("Diktovat", "Diktovat", QuickTarget.DICTATE),
    WRITE("Napsat", "Napsat", QuickTarget.WRITE),
    ASK("Zeptat se wiki", "Wiki", QuickTarget.ASK),
}

data class VoiceHomeRow(val text: String, val detail: String?, val late: Boolean)

/** What the widget says. [opens] = what a tap beside the buttons opens, null = just the app. */
data class VoiceHomeView(
    val buttons: List<VoiceHomeButton> = emptyList(),
    val message: String? = null,
    val rows: List<VoiceHomeRow> = emptyList(),
    /** How old the data are, when that is worth saying. */
    val age: String? = null,
    val opens: QuickTarget? = null,
)

/** How the buttons are labelled: [ICONS] where the words would be cut, [LONG] = the wiki's button says all of it. */
enum class VoiceHomeLabels { ICONS, SHORT, LONG }

/** What of the [view] has room: [more] rows do not. */
data class VoiceHomeFit(val rows: List<VoiceHomeRow>, val more: String?, val age: String?, val message: String?)

object VoiceHome {
    private const val OLD_MS = 3 * 3_600_000L
    /** The preference keys whose change the widget must follow at once. */
    val WATCHED = setOf("ssh_servers", "voice_assistant_enabled", "biometric_lock_enabled")
    /** "Diktovat", the longest short label, in bold 14 sp at scale 1, with room to spare. */
    private const val SHORT_DP = 62
    private const val LONG_FROM_DP = 330
    private const val LATE_WORDS_FROM_DP = 300
    private const val LATE = "po termínu"

    fun labels(widthDp: Int, fontScale: Float, buttons: Int): VoiceHomeLabels {
        // the widget's padding, the gaps and the button's own padding
        val text = (widthDp - 16 - 6 * (buttons - 1)) / buttons.coerceAtLeast(1) - 8
        return when {
            text < SHORT_DP * fontScale -> VoiceHomeLabels.ICONS
            widthDp < LONG_FROM_DP * fontScale -> VoiceHomeLabels.SHORT
            else -> VoiceHomeLabels.LONG
        }
    }

    /** [locked] = the app's lock is on: how many, and none of the texts. */
    fun view(on: Boolean, servers: Set<String>, stored: VoiceHomeData?, now: Long, locked: Boolean = false): VoiceHomeView {
        if (!on) return VoiceHomeView(message = "Hlasový asistent je vypnutý.")
        if (servers.isEmpty()) return VoiceHomeView(message = "Není nastavený žádný server.")
        val both = listOf(VoiceHomeButton.DICTATE, VoiceHomeButton.WRITE)
        val data = stored?.takeIf { it.server in servers }
            ?: return VoiceHomeView(both, "Otevři aplikaci, ať se úkoly načtou.")
        if (data.off) return VoiceHomeView(message = "Hlasový asistent je na serveru vypnutý.")
        // the very lists of the tasks screen, so that the two never count differently
        val lists = VoiceLists(
            VoiceOverview(
                true, null, data.todos.mapIndexed { i, t -> VoiceTodo("$i", t.text, t.dueMs, t.allDay, false, t.createdAtMs, null) },
                data.reminders.mapIndexed { i, r -> VoiceReminder("$i", r.text, r.whenMs, "open") }, emptyList(), emptyList(),
            ),
            now,
        )
        val today = VoiceTime.date(now)
        fun detail(ms: Long, allDay: Boolean): String? {
            val d = VoiceTime.date(ms)
            return if (d.isBefore(today)) VoiceTime.day(d, now) else if (allDay) null else VoiceTime.clock(VoiceTime.time(ms))
        }
        fun overdue(ms: Long, allDay: Boolean) = listOfNotNull(LATE, detail(ms, allDay)).joinToString(" · ")
        val dueCount = lists.dueToday.size + lists.todayReminders.size
        val counts = listOfNotNull(
            if (dueCount > 0) "Na dnes: $dueCount" else null,
            if (lists.late.isNotEmpty()) "po termínu: ${lists.late.size}" else null,
        ).joinToString(", ").replaceFirstChar { it.uppercase() }.ifEmpty { "Dnes nic" }
        val rows = if (locked) emptyList() else lists.late.map { VoiceHomeRow(it.text, overdue(it.dueMs!!, it.allDay), late = true) } +
            lists.dueToday.map { VoiceHomeRow(it.text, detail(it.dueMs!!, it.allDay), late = false) } +
            lists.todayReminders.map { VoiceHomeRow(it.text, detail(it.whenMs!!, false), late = false) }
        val read = VoiceTime.date(data.readAtMs)
        val clock = VoiceTime.clock(VoiceTime.time(data.readAtMs))
        val age = when {
            read != today -> "Stav z ${VoiceTime.day(read, now)} $clock"
            now - data.readAtMs > OLD_MS -> "Stav z $clock"
            else -> null
        }
        return VoiceHomeView(
            if (data.wiki) both + VoiceHomeButton.ASK else both,
            if (locked) counts else if (rows.isEmpty()) "Dnes nic" else null, rows, age, QuickTarget.TASKS,
        )
    }

    /** The row's detail as drawn: in a narrow widget the words would leave no room for the task, the colour and TalkBack say them. */
    fun shownDetail(row: VoiceHomeRow, widthDp: Int, fontScale: Float): String =
        row.detail.orEmpty().let { if (widthDp < LATE_WORDS_FROM_DP * fontScale) it.removePrefix("$LATE · ") else it }

    /** Lines of the list a widget [heightDp] tall has under its buttons; 0 = buttons only. */
    fun lines(heightDp: Int, fontScale: Float): Int {
        val button = maxOf(48f, 20 * fontScale + 16)
        return ((heightDp - button - 22) / (22 * fontScale)).toInt().coerceAtLeast(0)
    }

    fun fit(view: VoiceHomeView, heightDp: Int, fontScale: Float): VoiceHomeFit {
        // without buttons the message is all the widget has
        if (view.buttons.isEmpty()) return VoiceHomeFit(emptyList(), null, null, view.message)
        var free = lines(heightDp, fontScale)
        if (free == 0) return VoiceHomeFit(emptyList(), null, null, null)
        val age = view.age
        if (age != null) free--
        if (view.message != null) return VoiceHomeFit(emptyList(), null, age, view.message.takeIf { free > 0 })
        if (view.rows.size <= free) return VoiceHomeFit(view.rows, null, age, null)
        val shown = view.rows.take((free - 1).coerceAtLeast(0))
        val rest = view.rows.size - shown.size
        val more = if (free == 0) null else if (shown.isEmpty()) "Na dnes: $rest" else "a další: $rest"
        return VoiceHomeFit(shown, more, age, null)
    }

    /** The next moment at which the same data read differently: midnight, an hour of today passing, the data getting old. */
    fun nextRedrawMs(data: VoiceHomeData?, now: Long): Long {
        val midnight = VoiceTime.ms(VoiceTime.date(now).plusDays(1), null)
        val hours = data?.todos.orEmpty().filter { !it.allDay }.map { it.dueMs + 1 }
        val old = data?.let { it.readAtMs + OLD_MS + 1 }
        return (hours + listOfNotNull(old) + midnight).filter { it > now }.min()
    }
}
