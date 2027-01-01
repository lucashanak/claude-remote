package com.clauderemote.ui

import com.clauderemote.session.QuickAccess
import com.clauderemote.session.QuickTarget
import com.clauderemote.testsupport.safeDeleteTree
import com.clauderemote.voice.Microphone
import com.clauderemote.voice.assistant.FakeVoiceCapture
import com.clauderemote.voice.assistant.FakeVoiceLink
import com.clauderemote.voice.assistant.VoiceAssistant
import com.clauderemote.voice.assistant.VoiceHomeData
import com.clauderemote.voice.assistant.VoiceHomeFeed
import com.clauderemote.voice.assistant.VoiceHomeReminder
import com.clauderemote.voice.assistant.VoiceHomeStore
import com.clauderemote.voice.assistant.VoiceHomeTodo
import com.clauderemote.voice.assistant.VoiceChange
import com.clauderemote.voice.assistant.VoiceItem
import com.clauderemote.voice.assistant.VoiceItemState
import com.clauderemote.voice.assistant.VoiceKind
import com.clauderemote.voice.assistant.VoiceMode
import com.clauderemote.voice.assistant.VoiceOverview
import com.clauderemote.voice.assistant.VoicePhase
import com.clauderemote.voice.assistant.VoiceQueue
import com.clauderemote.voice.assistant.VoiceReminder
import com.clauderemote.voice.assistant.VoiceTodo
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.LocalTime
import java.util.TimeZone
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** The home screen widget: what it shows, when it redraws, what its file keeps, what a tap on it may do. */
class VoiceHomeTest {
    private val root = Files.createTempDirectory("cr-home").toFile()
    private val file = File(root, "widget.json")
    private val store = VoiceHomeStore(file)

    @AfterTest fun cleanup() = safeDeleteTree(root)

    private fun at(date: String, time: String? = null) = VoiceTime.ms(LocalDate.parse(date), time?.let(LocalTime::parse))
    private fun todo(text: String, date: String, time: String? = null) = VoiceHomeTodo(text, at(date, time), allDay = time == null)
    private fun data(
        vararg todos: VoiceHomeTodo, read: Long, wiki: Boolean = false, reminders: List<VoiceHomeReminder> = emptyList(),
    ) = VoiceHomeData(1, "s", read, wiki = wiki, todos = todos.toList(), reminders = reminders)

    private fun view(data: VoiceHomeData?, now: Long, on: Boolean = true, servers: Set<String> = setOf("s")) =
        VoiceHome.view(on, servers, data, now)

    @Test fun todayAndOverdueAsTheTasksScreenCountsThem() {
        val now = at("2027-01-05", "12:00")
        val d = data(
            todo("zítra", "2027-01-06"), todo("dnes celý den", "2027-01-05"), todo("ráno", "2027-01-05", "08:00"),
            todo("večer", "2027-01-05", "20:00"), todo("včera", "2027-01-04"), read = now,
            reminders = listOf(VoiceHomeReminder("zavolat", at("2027-01-05", "15:00")), VoiceHomeReminder("pozdější", at("2027-01-07", "09:00"))),
        )
        val v = view(d, now)
        assertEquals(listOf("včera", "ráno", "dnes celý den", "večer", "zavolat"), v.rows.map { it.text })
        assertEquals(listOf(true, true, false, false, false), v.rows.map { it.late })
        assertEquals(listOf("po termínu · po 4. 1.", "po termínu · 8:00", null, "20:00", "15:00"), v.rows.map { it.detail })
        assertNull(v.message)
        assertNull(v.age)
        assertEquals(QuickTarget.TASKS, v.opens)
    }

    @Test fun midnightMovesTodayAndTheRedrawIsAskedForIt() {
        val d = data(todo("zítřejší", "2027-01-06"), todo("dnešní", "2027-01-05"), read = at("2027-01-05", "23:00"))
        val before = at("2027-01-06") - 1
        assertEquals(listOf("dnešní" to false), view(d, before).rows.map { it.text to it.late })
        assertEquals(at("2027-01-06"), VoiceHome.nextRedrawMs(d, at("2027-01-05", "23:00")))
        val after = view(d, at("2027-01-06"))
        assertEquals(listOf("dnešní" to true, "zítřejší" to false), after.rows.map { it.text to it.late })
        assertEquals("Stav z út 5. 1. 23:00", after.age)
    }

    @Test fun anHourPassingAndTheDataGettingOldAreRedraws() {
        val d = data(todo("v deset", "2027-01-05", "10:00"), read = at("2027-01-05", "09:00"))
        assertEquals(at("2027-01-05", "10:00") + 1, VoiceHome.nextRedrawMs(d, at("2027-01-05", "09:30")))
        assertFalse(view(d, at("2027-01-05", "10:00")).rows.single().late)
        assertTrue(view(d, at("2027-01-05", "10:00") + 1).rows.single().late)
        assertEquals(at("2027-01-05", "12:00") + 1, VoiceHome.nextRedrawMs(d, at("2027-01-05", "11:00")))
        assertNull(view(d, at("2027-01-05", "12:00")).age)
        assertEquals("Stav z 9:00", view(d, at("2027-01-05", "12:00") + 1).age)
        assertEquals(at("2027-01-06"), VoiceHome.nextRedrawMs(d, at("2027-01-05", "13:00")))
    }

    @Test fun theDaysOfTheClockChangeAndAnotherZoneOfTheDevice() {
        // 28 March 2027 has 23 hours in Prague, 25 October 2026 has 25
        for ((day, next, hours) in listOf(Triple("2027-03-28", "2027-03-29", 23), Triple("2026-10-25", "2026-10-26", 25))) {
            assertEquals(hours * 3_600_000L, at(next) - at(day))
            val d = data(todo("ten den", day), todo("potom", next), read = at(day))
            assertEquals(at(next), VoiceHome.nextRedrawMs(d, at(day, "12:00")))
            assertEquals(listOf("ten den"), view(d, at(next) - 1).rows.map { it.text })
            assertEquals(listOf(true, false), view(d, at(next)).rows.map { it.late })
        }
        val saved = TimeZone.getDefault()
        try {
            val d = data(todo("dnes", "2027-01-05"), read = at("2027-01-05", "23:00"))
            val here = view(d, at("2027-01-05", "23:30"))
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Auckland"))
            assertEquals(here, view(d, at("2027-01-05", "23:30")))
        } finally {
            TimeZone.setDefault(saved)
        }
    }

    @Test fun whatItSaysWithoutAnAssistantAServerOrData() {
        val now = at("2027-01-05", "12:00")
        val d = data(todo("tajné", "2027-01-05"), read = now, wiki = true)
        listOf(view(d, now, on = false), view(d, now, servers = emptySet()), view(d.copy(off = true), now)).forEach {
            assertTrue(it.buttons.isEmpty() && it.rows.isEmpty() && it.message != null, "$it")
            assertNull(it.opens)
        }
        // nothing read yet, or read from a server that is gone
        listOf(view(null, now), view(d, now, servers = setOf("other"))).forEach {
            assertEquals(listOf(VoiceHomeButton.DICTATE, VoiceHomeButton.WRITE), it.buttons)
            assertTrue(it.rows.isEmpty())
            assertEquals("Otevři aplikaci, ať se úkoly načtou.", it.message)
        }
        assertEquals(VoiceHomeButton.entries.toList(), view(d, now).buttons)
        assertEquals("Dnes nic", view(data(read = now), now).message)
    }

    @Test fun whatHasRoom() {
        val now = at("2027-01-05", "12:00")
        val v = view(data(*Array(9) { todo("u$it", "2027-01-05") }, read = now), now)
        assertTrue(VoiceHome.fit(v, 50, 1f).let { it.rows.isEmpty() && it.more == null && it.message == null })
        val tall = VoiceHome.fit(v, 400, 1f)
        assertEquals(9 to null, tall.rows.size to tall.more)
        val mid = VoiceHome.fit(v, 180, 1f)
        assertEquals(VoiceHome.lines(180, 1f) - 1, mid.rows.size)
        assertEquals("a další: ${9 - mid.rows.size}", mid.more)
        assertTrue(VoiceHome.fit(v, 180, 2f).rows.size < mid.rows.size, "big letters, fewer rows")
        assertEquals("Na dnes: 9", VoiceHome.fit(v, 95, 1f).more)
        // old data say so before they say anything else
        val old = VoiceHome.fit(view(data(todo("u", "2027-01-05"), read = at("2027-01-04")), now), 95, 1f)
        assertTrue(old.age != null && old.rows.isEmpty() && old.more == null, "$old")
        assertEquals("Hlasový asistent je vypnutý.", VoiceHome.fit(view(null, now, on = false), 40, 1f).message)
    }

    @Test fun withTheAppLockOnOnlyCounts() {
        val now = at("2027-01-05", "12:00")
        val d = data(
            todo("tajné A", "2027-01-04"), todo("tajné B", "2027-01-05"), todo("tajné C", "2027-01-05"), read = now,
            reminders = listOf(VoiceHomeReminder("tajné D", at("2027-01-05", "15:00"))),
        )
        val v = VoiceHome.view(true, setOf("s"), d, now, locked = true)
        assertEquals("Na dnes: 3, po termínu: 1", v.message)
        assertTrue(v.rows.isEmpty())
        assertFalse("tajné" in v.toString() + VoiceHome.fit(v, 400, 1f))
        assertEquals("Po termínu: 1", VoiceHome.view(true, setOf("s"), data(todo("x", "2027-01-04"), read = now), now, true).message)
        assertEquals("Dnes nic", VoiceHome.view(true, setOf("s"), data(read = now), now, true).message)
    }

    @Test fun theLockTheSwitchAndTheServersAreWatchedByTheirRealKeys() {
        val written = HashSet<String>()
        val prefs = object : com.clauderemote.storage.KeyValueStore {
            override fun getString(key: String, default: String) = default
            override fun putString(key: String, value: String) { written += key }
            override fun putStringSync(key: String, value: String) { written += key }
            override fun getInt(key: String, default: Int) = default
            override fun putInt(key: String, value: Int) { written += key }
            override fun getBoolean(key: String, default: Boolean) = default
            override fun putBoolean(key: String, value: Boolean) { written += key }
        }
        com.clauderemote.storage.AppSettings(prefs).apply { biometricLockEnabled = true; voiceAssistantEnabled = false }
        assertEquals(VoiceHome.WATCHED - "ssh_servers", written)
        written.clear()
        com.clauderemote.storage.ServerStorage(prefs).deleteServer("s")
        assertTrue("ssh_servers" in written)
    }

    @Test fun labelsGiveWayToIconsBeforeTheyAreCut() {
        for (scale in listOf(1.0f, 1.3f, 1.6f, 2.0f)) for (width in 180..530 step 5) for (n in 2..3) {
            val how = VoiceHome.labels(width, scale, n)
            val button = (width - 16 - 6 * (n - 1)) / n
            assertTrue(button >= 48, "touch target at $width")
            // some 6.8 dp a bold letter of 14 sp
            val word = when (how) { VoiceHomeLabels.ICONS -> 0; VoiceHomeLabels.SHORT -> 8; VoiceHomeLabels.LONG -> if (n == 3) 14 else 8 }
            assertTrue(word * 6.3f * scale <= button - 8, "$how at $width x $scale, $n buttons")
            if (width < 330 * scale) assertTrue(how != VoiceHomeLabels.LONG, "$width x $scale")
        }
        assertEquals(VoiceHomeLabels.ICONS, VoiceHome.labels(180, 1f, 3))
        assertEquals(VoiceHomeLabels.SHORT, VoiceHome.labels(250, 1f, 3))
        assertEquals(VoiceHomeLabels.LONG, VoiceHome.labels(330, 1f, 3))
        assertEquals(VoiceHomeLabels.ICONS, VoiceHome.labels(250, 1.3f, 3))
        assertEquals(VoiceHomeLabels.SHORT, VoiceHome.labels(420, 1.3f, 3))
        assertEquals(VoiceHomeLabels.LONG, VoiceHome.labels(530, 1.6f, 3))
        assertEquals(VoiceHomeLabels.ICONS, VoiceHome.labels(250, 2f, 2))
    }

    @Test fun aTempFileWithTextsDoesNotStay() {
        fun left(age: Long) = File(root, "widget.json.$age.tmp").apply { writeText("tajné"); setLastModified(System.currentTimeMillis() - age) }
        val old = left(120_000)
        val young = left(0)
        assertNull(store.read())
        assertFalse(old.exists())
        assertTrue(young.exists(), "another process may be at work")
        on = false; feed().check()
        assertFalse(young.exists())
    }

    @Test fun oneRedrawAtATimeAndAFailureStaysInside() {
        val inside = java.util.concurrent.atomic.AtomicInteger()
        var most = 0
        val redraw = com.clauderemote.voice.assistant.VoiceHomeRedraw {
            most = maxOf(most, inside.incrementAndGet()); Thread.sleep(5); inside.decrementAndGet()
        }
        List(8) { kotlin.concurrent.thread { redraw.now() } }.forEach { it.join() }
        assertEquals(1, most)
        val logged = ArrayList<String>()
        val saved = com.clauderemote.util.FileLogger.platformLog
        com.clauderemote.util.FileLogger.platformLog = { _, _, message, _ -> logged += message }
        try {
            com.clauderemote.voice.assistant.VoiceHomeRedraw { error("koupit mléko") }.now()
        } finally {
            com.clauderemote.util.FileLogger.platformLog = saved
        }
        assertTrue(logged.any { "IllegalStateException" in it } && logged.none { "mléko" in it }, "$logged")
    }

    // ── what the app saves gets to the widget ─────────────────────────────────

    private fun saved(state: VoiceItemState) = VoiceItem("i", VoiceKind.TODO, "mléko", state = state)

    private fun TestScope.reading(link: FakeVoiceLink): VoiceAssistant {
        val a = VoiceAssistant(backgroundScope, link, VoiceQueue(File(root, "r")), { true }, Microphone(), StandardTestDispatcher(testScheduler), { currentTime })
        a.refresh(); runCurrent()
        return a
    }

    @Test fun aSavedItemIsReadIntoTheListsAndSoAreItsUndoAndCorrection() = runTest {
        val link = FakeVoiceLink()
        link.sort = { _, _ -> listOf(saved(VoiceItemState.SAVED)) }
        val a = reading(link)
        fun reads() = link.calls.count { it == "state" }
        var before = reads()
        link.todos += VoiceTodo("t", "mléko", at("2027-01-05"), true, false, 1, null)
        a.submitText("mléko"); runCurrent(); testScheduler.advanceTimeBy(2_000); runCurrent()
        assertTrue(a.phase.value is VoicePhase.Card)
        assertEquals(listOf("mléko"), a.overview.value!!.todos.map { it.text })
        assertEquals(1, reads() - before)
        for (act in listOf({ a.undo(saved(VoiceItemState.SAVED)) }, { a.change(saved(VoiceItemState.SAVED), VoiceChange(text = "chléb")) })) {
            before = reads()
            act(); runCurrent(); testScheduler.advanceTimeBy(2_000); runCurrent()
            assertEquals(1, reads() - before)
        }
        testScheduler.advanceTimeBy(60_000); runCurrent()
        assertEquals(1, reads() - before, "no loop")
    }

    @Test fun askingTheWikiOverTheNoteKeepsTheWords() = runTest {
        val s = starter()
        for (text in listOf(true, false)) {
            textMode = true
            assistant.write(); runCurrent()
            assistant.draft = "kolik máme dovolené"
            textMode = text
            s.open(QuickTarget.ASK, true); runCurrent()
            assertEquals(VoicePhase.Writing(true), assistant.phase.value)
            assertEquals("kolik máme dovolené", assistant.draft)
            assertTrue(capture.calls.isEmpty())
            assistant.dismiss(); assistant.draft = ""; testScheduler.advanceTimeBy(5_000)
        }
    }

    // ── the file ───────────────────────────────────────────────────────────────

    private fun overview(enabled: Boolean = true, text: String = "koupit mléko") = VoiceOverview(
        enabled, at("2027-01-05", "12:00"),
        listOf(
            VoiceTodo("1", text, at("2027-01-05"), true, false, 1, null), VoiceTodo("2", "hotové", at("2027-01-05"), true, true, 1, 2),
            VoiceTodo("3", "bez termínu", null, false, false, 1, null), VoiceTodo("4", "smazané", at("2027-01-05"), true, false, 1, null, deleted = true),
        ),
        listOf(VoiceReminder("r", "zavolat", at("2027-01-05", "15:00"), "open")), emptyList(), emptyList(), wiki = true,
    )

    private var on = true
    private var servers = setOf("s", "t")
    private var redraws = 0
    private fun feed() = VoiceHomeFeed(store, { on }, { servers }, { redraws++ })

    @Test fun theFileKeepsOnlyWhatCanBeDueAndRedrawsOnAChange() {
        val feed = feed()
        feed.read(null, "s")
        feed.read(overview(), null)
        assertFalse(file.exists())
        feed.read(overview(), "s")
        val kept = store.read()!!
        assertEquals(listOf("koupit mléko"), kept.todos.map { it.text })
        assertEquals(listOf("zavolat"), kept.reminders.map { it.text })
        assertTrue(kept.wiki)
        assertEquals(at("2027-01-05", "12:00"), kept.readAtMs)
        feed.read(overview(), "s")
        assertEquals(1, redraws)
        // switched off on the server: no task stays
        feed.read(overview(enabled = false), "s")
        assertTrue(store.read()!!.let { it.off && it.todos.isEmpty() && it.reminders.isEmpty() })
        assertFalse("mléko" in file.readText())
    }

    @Test fun theFileGoesWithTheSwitchAndWithItsServer() {
        val feed = feed()
        feed.read(overview(), "s")
        feed.check()
        assertTrue(file.exists())
        on = false; feed.check()
        assertFalse(file.exists())
        feed.read(overview(), "s")
        assertFalse(file.exists(), "a late answer writes nothing while it is off")
        on = true; feed.read(overview(), "s")
        servers = setOf("t"); feed.check()
        assertFalse(file.exists(), "its server was removed")
        feed.read(overview(), "s")
        assertFalse(file.exists())
        servers = setOf("s"); feed.read(overview(), "s")
        servers = emptySet(); feed.check()
        assertFalse(file.exists())
    }

    @Test fun aBrokenOrOtherVersionsFileIsNoData() {
        for (content in listOf("", "{", "null", "[1]", "{\"version\":1}", "{\"version\":2,\"server\":\"s\",\"readAtMs\":1}", "\u0000\u0001")) {
            file.writeText(content)
            assertNull(store.read(), content)
            feed().check()
        }
        file.writeBytes(ByteArray(600 * 1024) { ' '.code.toByte() })
        assertNull(store.read())
        file.delete(); file.mkdirs()
        assertNull(store.read())
    }

    // ── taps ───────────────────────────────────────────────────────────────────

    @Test fun anIntentWithoutTheProofStartsNoListening() {
        for (target in listOf(QuickTarget.DICTATE, QuickTarget.ASK)) {
            for (asked in listOf(
                QuickAccess.targetOf(QuickAccess.actionOf(target), null),
                QuickAccess.targetOf("android.intent.action.MAIN", QuickAccess.extraValue(target)),
            )) {
                assertEquals(target, asked)
                assertTrue(target.listens)
                assertNull(QuickAccess.authorize(target, null))
                assertNull(QuickAccess.authorize(target, "guess"))
            }
            assertEquals(target, QuickAccess.authorize(target, QuickAccess.issueTalkToken(target)))
        }
        assertNull(QuickAccess.authorize(QuickTarget.ASK, QuickAccess.issueTalkToken(QuickTarget.DICTATE)))
        VoiceHomeButton.entries.forEach { assertEquals(it.target, QuickAccess.targetOf(QuickAccess.actionOf(it.target), null)) }
    }

    private val capture = FakeVoiceCapture()
    private val away = MutableStateFlow(false)
    private var textMode = false
    private lateinit var assistant: VoiceAssistant

    private fun TestScope.starter(): VoiceStarter {
        assistant = VoiceAssistant(
            backgroundScope, FakeVoiceLink(), VoiceQueue(File(root, "q")), { true }, Microphone(), StandardTestDispatcher(testScheduler),
            { currentTime }, mode = VoiceMode({ textMode }, { textMode = it }),
        )
        runCurrent()
        return VoiceStarter(assistant, capture, { true }, away, {}, { currentTime })
    }

    @Test fun writeNeverOpensTheMicrophone() = runTest {
        val s = starter()
        for (mobile in listOf(true, false)) {
            s.open(QuickTarget.WRITE, mobile); runCurrent()
            assertEquals(VoicePhase.Writing(false), assistant.phase.value)
            assertTrue(capture.calls.isEmpty())
            assistant.dismiss(); testScheduler.advanceTimeBy(5_000)
        }
    }

    @Test fun dictateAndAskFollowTheRememberedWay() = runTest {
        val s = starter()
        textMode = true
        s.open(QuickTarget.ASK, true); runCurrent()
        assertEquals(VoicePhase.Writing(true), assistant.phase.value)
        assistant.dismiss()
        s.open(QuickTarget.DICTATE, true); runCurrent()
        assertTrue(assistant.phase.value is VoicePhase.Writing)
        assistant.dismiss()
        assertTrue(capture.calls.isEmpty())
        textMode = false
        s.open(QuickTarget.ASK, true); runCurrent()
        assertEquals(listOf("start"), capture.calls)
        assertTrue((assistant.phase.value as VoicePhase.Listening).question)
        s.open(QuickTarget.ASK, true); runCurrent()
        assertEquals(listOf("start"), capture.calls, "a second tap does not end what is being said")
    }

    @Test fun aNarrowWidgetLeavesTheRoomToTheTask() {
        val late = VoiceHomeRow("zaplatit hosting", "po termínu · po 4. 1.", late = true)
        assertEquals("po 4. 1.", VoiceHome.shownDetail(late, 180, 1f))
        assertEquals("po termínu · po 4. 1.", VoiceHome.shownDetail(late, 320, 1f))
        assertEquals("po 4. 1.", VoiceHome.shownDetail(late, 320, 1.6f))
        assertEquals("po termínu", VoiceHome.shownDetail(late.copy(detail = "po termínu"), 180, 1f))
        assertEquals("", VoiceHome.shownDetail(late.copy(detail = null), 180, 1f))
    }
}
