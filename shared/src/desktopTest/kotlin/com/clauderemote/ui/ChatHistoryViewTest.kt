package com.clauderemote.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.clauderemote.model.SessionActivity
import com.clauderemote.session.transcript.HistoryPhase
import com.clauderemote.session.transcript.SKIPPED_RECORD_SUBTYPE
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.ui.TranscriptCardsDrawTest.Drawn
import java.io.File
import javax.swing.SwingUtilities
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TestRule
import org.junit.runners.model.Statement

/** Older messages put before the chat while somebody reads it. `CR_SHOTS=<dir>` also writes the shots there. */
@OptIn(InternalComposeUiApi::class)
class ChatHistoryViewTest {
    /** See TranscriptViewTest. */
    @get:Rule val onUiThread = TestRule { test, _ ->
        object : Statement() {
            override fun evaluate() {
                var failure: Throwable? = null
                SwingUtilities.invokeAndWait { failure = runCatching { test.evaluate() }.exceptionOrNull() }
                failure?.let { throw it }
            }
        }
    }

    private val t0 = "2026-01-01T10:00:00.000Z"
    private fun user(id: String, s: String) = TranscriptEntry.UserPrompt(id, t0, s)
    private fun text(id: String, s: String) = TranscriptEntry.AssistantText(id, t0, s, "claude-opus")
    private fun stop(id: String) = TranscriptEntry.SystemNote(id, t0, "stop_hook_summary", "")
    private fun turn(n: Int) = listOf(user("p$n", "dotaz číslo $n."), text("a$n", "odpověď číslo $n."), stop("s$n"))
    private fun turns(range: IntRange) = range.flatMap(::turn)

    private inner class Chat(entries: List<TranscriptEntry>, phase: HistoryPhase? = HistoryPhase.IDLE, w: Int = 360, h: Int = 640, font: Float = 1f, activity: SessionActivity? = null, wired: Boolean = true) : AutoCloseable {
        val entries = mutableStateOf(entries)
        val phase = mutableStateOf(phase)
        val asked = ArrayList<String>()
        val clock = FrameTime()
        val d = Drawn(w, h, Density(1f, font), clock) {
            CompositionLocalProvider(LocalLoadEarlier provides { id: String -> asked += id; this.phase.value = HistoryPhase.LOADING }.takeIf { wired }) {
                Box(Modifier.size(w.dp, h.dp)) {
                    TranscriptView(this@Chat.entries.value, claudeSessionId = "conv", imageScope = "tab-1", history = this@Chat.phase.value, activity = activity)
                }
            }
        }.also { settle(it) }

        fun settle(d: Drawn = this.d) = repeat(4) { d.settle() }
        fun y(part: String) = d.find(part).boundsInRoot.top
        fun has(part: String) = part in d.text
        /** To the very top, where the marker is. */
        fun toTop() { repeat(200) { if (!has("earlier messages") || y("earlier messages") < 34f) d.wheel(-20f) }; settle() }
        fun tap() { d.click(d.find("earlier messages").boundsInRoot.center); settle() }
        /** The part arrives, as from the stream: the entries first, the phase after. */
        fun arrives(older: List<TranscriptEntry>, then: HistoryPhase? = HistoryPhase.IDLE) {
            entries.value = older + entries.value; d.settle(); phase.value = then; settle()
        }
        fun shot(name: String) { System.getenv("CR_SHOTS")?.let { File(it, "f-B-$name.png").writeBytes(d.png()) } }
        override fun close() = d.close()
    }

    private fun assertStays(before: Float, after: Float, what: String) = assertTrue(abs(before - after) < 1.5f, "$what moved from $before to $after")

    /** Few rows are found by their key by the list itself, hundreds are not: both must hold. */
    @Test fun whatIsReadStaysInPlace() {
        for (n in listOf(5, 200)) Chat(turns(1_001..1_040)).use { c ->
            c.toTop()
            val y = c.y("číslo 1002.")
            c.tap()
            assertEquals(listOf("tab-1"), c.asked); assertTrue(c.has("Loading earlier messages"))
            c.arrives(turns(1_001 - n..1_000))
            assertStays(y, c.y("číslo 1002."), "$n turns came: the text read")
            assertTrue(c.has("číslo 1000."), "what came is right above")
            // Again, from the new top.
            c.toTop(); val y2 = c.y("číslo ${1_002 - n}."); c.tap(); c.arrives(turns(301..1_000 - n), then = null)
            assertStays(y2, c.y("číslo ${1_002 - n}."), "the second part")
            assertFalse(c.has("earlier messages"))
        }
    }

    /** Scrolled away from the marker before the part came: a row cut by the upper edge stays cut. */
    @Test fun theMiddleOfTheChatStaysInPlaceToo() = Chat(turns(1_001..1_060)).use { c ->
        c.toTop(); c.tap(); repeat(3) { c.d.wheel(4f) }; c.settle()
        val row = c.d.texts.map { with(c.d) { it.string } to it.boundsInRoot.top }.first { "číslo" in it.first && it.second > 200f }
        c.arrives(turns(601..1_000))
        assertStays(row.second, c.y(row.first), row.first)
    }

    /** Without its prompt a turn is drawn in full; with it, it would fold up into "N steps". */
    @Test fun anUnfinishedTurnDoesNotFoldUnderTheReader() = Chat(
        (1..8).map { text("m$it", "krok číslo $it.") } + text("fin", "závěr prvního.") + stop("s") + turns(1..10),
    ).use { c ->
        c.toTop(); val y = c.y("krok číslo 3."); c.tap()
        c.arrives(turns(101..300) + user("p", "zadání toho tahu") + (1..5).map { text("o$it", "starší krok $it.") })
        assertStays(y, c.y("krok číslo 3."), "the step read")
    }

    /** A chat that fits on the screen moves down to its lower edge, all of it still there: below the last message is nothing. */
    @Test fun aShortChatStaysOnTheScreen() = Chat(turns(1_001..1_002)).use { c ->
        c.tap(); c.arrives(turns(801..1_000))
        for (n in 1_000..1_002) assertTrue(c.y("odpověď číslo $n.") in 34f..640f)
    }

    /** Who went back to the end while the part was read stays there. */
    @Test fun theEndIsFollowedAfterAPartToo() {
        Chat(turns(1_001..1_040)).use { c ->
            c.toTop(); c.tap(); c.d.click(c.d.byDescription("Jump to bottom").boundsInRoot.center); c.settle(); c.settle()
            assertTrue(c.has("odpověď číslo 1040."))
            c.arrives(turns(801..1_000)); assertTrue(c.has("odpověď číslo 1040."))
            c.entries.value += turn(1_041); c.settle(); assertTrue(c.has("odpověď číslo 1041."), "and goes on following it")
        }
    }

    /** A cut head (memory) is the same thing the other way round. */
    @Test fun aCutHeadDoesNotMoveTheChatEither() = Chat(turns(1..400)).use { c ->
        repeat(6) { c.d.wheel(-10f) }; c.settle()
        val row = c.d.texts.map { with(c.d) { it.string } to it.boundsInRoot.top }.first { "číslo" in it.first && it.second > 200f }
        c.entries.value = c.entries.value.drop(600); c.settle()
        assertStays(row.second, c.y(row.first), row.first)
    }

    /** At the entry limit every new record cuts the head. A thrown list goes on as if nothing was cut, and ends at the same place. */
    @Test fun aCutHeadDoesNotStopAThrownList() {
        fun thrown(change: (List<TranscriptEntry>, Int) -> List<TranscriptEntry>): Pair<String, Float> = Chat(turns(1..400)).use { c ->
            fun top() = c.d.texts.map { with(c.d) { it.string } to it.boundsInRoot.top }.filter { "číslo" in it.first && it.second > 60f }.minBy { it.second }
            c.d.fling()
            var last = top(); var moved = 0
            repeat(120) { n ->
                if (n in 4..40 && n % 4 == 0) c.entries.value = change(c.entries.value, 1_000 + n)
                c.d.frame(); top().let { if (it != last) moved++; last = it }
            }
            assertTrue(moved > 30, "control: it was thrown, moved in $moved frames")
            last
        }
        val whole = thrown { e, n -> e + turn(n) }
        val cut = thrown { e, n -> e.drop(3) + turn(n) }
        assertEquals(whole.first, cut.first); assertStays(whole.second, cut.second, whole.first)
    }

    /** The row at the upper edge went with the head: the chat goes on from the first one left, not from the old row's number. */
    @Test fun aCutThatTakesTheTopRowShowsTheNextOne() = Chat(turns(1..40)).use { c ->
        fun top() = c.d.texts.map { with(c.d) { it.string } to it.boundsInRoot }.filter { "číslo" in it.first && it.second.bottom > 34f }.minBy { it.second.top }.first
        fun number() = Regex("číslo (\\d+)").find(top())!!.groupValues[1].toInt()
        c.toTop(); repeat(50) { if (number() < 10) c.d.wheel(4f) }; c.settle()
        val n = number()
        val y = c.y("číslo ${n + 1}.")
        c.entries.value = c.entries.value.drop(3 * n); c.settle()
        assertTrue(n in 10..20 && !c.has("číslo $n."), "control: $n")
        assertTrue(c.y("číslo ${n + 1}.") in 34f..y, "the first row left moved from $y to ${c.y("číslo ${n + 1}.")}")
    }

    @Test fun aSearchKeepsItsHitAndFindsWhatCame() = Chat(turns(1_001..1_010) + user("x", "jehla prvni") + text("xa", "ok") + user("x2", "jehla druha") + text("xb", "ok"), w = 700).use { c ->
        c.toTop(); c.tap()
        c.d.click(Offset(700 - 54f, 18f)); c.settle()
        for (ch in "jehla") c.type(ch)
        c.settle()
        assertTrue(c.has("2/2"), c.d.text)
        c.arrives(turns(601..800) + user("o", "jehla stara") + turns(801..1_000))
        assertTrue(c.has("3/3"), "the hit the user stands on is the last one still: ${c.d.texts.map { with(c.d) { it.string } }.filter { '/' in it }}")
    }

    private fun Chat.type(ch: Char) = d.type(ch)

    /** 45 s of "working" after new content: older messages are none. */
    @Test fun olderMessagesAreNoSignOfWork() {
        val e = (1..4).map { text("m$it", "text $it.") }
        Chat(e, activity = SessionActivity.WORKING).use { c ->
            assertTrue(c.has("Claude is working"))
            c.stale(); assertFalse(c.has("Claude is working"), "control: nothing came for long")
            c.tap(); c.arrives(listOf(text("o1", "starsi 1."), text("o2", "starsi 2.")))
            assertFalse(c.has("Claude is working"))
        }
    }
    /** The view reads the machine's clock, so these seconds are real ones; its `delay` runs on the clock of the frames. */
    private fun Chat.stale() { Thread.sleep(46_000); clock.pass(46_000); settle() }

    @Test fun eachPhaseSaysWhatItIsAndOnlySomeCanBeTapped() {
        val said = mapOf(
            HistoryPhase.IDLE to "Load earlier messages", HistoryPhase.WAITING to "Waiting for another transfer", HistoryPhase.LOADING to "Loading earlier messages",
            HistoryPhase.FAILED to "Couldn't load earlier messages · Retry", HistoryPhase.CHANGED to "The transcript changed · Retry", HistoryPhase.LIMIT to "Older messages stay on the server",
        )
        for ((w, font, name) in listOf(Triple(360, 1f, "360"), Triple(360, 1.6f, "360-pismo16"), Triple(1200, 1f, "siroke"))) for ((phase, words) in said) {
            Chat(turns(1..2), phase, w = w, font = font).use { c ->
                val b = c.d.find(words).boundsInRoot
                assertTrue(b.left >= 0 && b.right <= w, "$phase at $name: $b")
                c.shot("${phase.name.lowercase()}-$name")
                c.d.click(b.center); c.settle()
                assertEquals(if (phase in setOf(HistoryPhase.IDLE, HistoryPhase.FAILED, HistoryPhase.CHANGED)) 1 else 0, c.asked.size, "$phase")
            }
        }
        Chat(turns(1..2), null).use { assertFalse(it.has("earlier")) }
        Chat(turns(1..2), wired = false).use { c -> c.d.click(c.d.find("earlier messages not loaded").boundsInRoot.center); assertEquals(0, c.asked.size) }
    }

    @Test fun aRecordLeftOutIsSaidSo() = Chat(
        turns(1..1) + TranscriptEntry.SystemNote("skipped:7", null, SKIPPED_RECORD_SUBTYPE, "A message too large to load was left out") + turns(2..3), null,
    ).use { c -> assertTrue(c.has("too large to load")); c.shot("vynechana-360") }

    @Test fun shotsBeforeAndAfter() {
        for ((w, font, name) in listOf(Triple(360, 1f, "360"), Triple(360, 1.6f, "360-pismo16"), Triple(1200, 1f, "siroke"))) Chat(turns(1_001..1_040), w = w, font = font).use { c ->
            c.toTop(); c.shot("pred-$name"); c.tap(); c.arrives(turns(801..1_000)); c.shot("po-$name")
        }
    }
}
