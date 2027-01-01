package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.use
import com.clauderemote.model.SessionActivity
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRTheme
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import org.junit.Rule
import org.junit.rules.TestRule
import org.junit.runners.model.Statement

/**
 * The Chat view drawn for real and compared by pixels: where the list stands
 * after new content, scrolls and sends, and what lies over the cards.
 * `CR_SHOTS=<dir>` also writes every shot there.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class TranscriptViewTest {
    /**
     * On the UI thread, as in the app: Compose announces written state from that
     * thread too, and with the test on another one a write now and then never
     * recomposed (3 of 25 runs of a search hit inside collapsed steps).
     */
    @get:Rule
    val onUiThread = TestRule { test, _ ->
        object : Statement() {
            override fun evaluate() {
                var failure: Throwable? = null
                SwingUtilities.invokeAndWait { failure = runCatching { test.evaluate() }.exceptionOrNull() }
                failure?.let { throw it }
            }
        }
    }

    private val t0 = "2026-01-01T10:00:00.000Z"
    private fun text(id: String, s: String, error: Boolean = false) = TranscriptEntry.AssistantText(id, t0, s, "m", error)
    private fun user(id: String, s: String) = TranscriptEntry.UserPrompt(id, t0, s)
    private fun stop(id: String) = TranscriptEntry.SystemNote(id, t0, "stop_hook_summary", "")
    private fun call(id: String) = TranscriptEntry.ToolCall(id, t0, id, "Bash", "cmd $id", "{}")
    private fun result(id: String, of: String, s: String) = TranscriptEntry.ToolResult(id, t0, of, s, false)
    private fun png(side: Int, rgb: Int): ByteArray {
        val image = BufferedImage(side, side, 1).apply { for (x in 0 until side) for (y in 0 until side) setRGB(x, y, rgb) }
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }
    private fun freshPath() = "/tmp/z1-view-${System.nanoTime()}.png"
    private fun paragraphs(n: Int, word: String = "odstavec") = (1..n).joinToString("\n\n") { "$word $it" }

    private class Shot(val image: BufferedImage) {
        /** Equal below the status bar, which pulses and counts entries. */
        fun sameList(o: Shot, top: Int = 34, right: Int = image.width): Boolean =
            image.width == o.image.width && image.height == o.image.height &&
                (top until image.height).all { y -> (0 until right).all { x -> image.getRGB(x, y) == o.image.getRGB(x, y) } }
    }

    /** The frame of a search hit: a long line of its colour below the search field. */
    private fun marked(s: Shot, colour: Int) =
        (80 until s.image.height).any { y -> (100 until 400).all { x -> s.image.getRGB(x, y) == colour } }

    private inner class Chat(entries: List<TranscriptEntry>, val width: Int = 600, val height: Int = 400, loadImage: ServerImageLoader? = null, activity: SessionActivity? = null, reset: Int = 130) : AutoCloseable {
        val entries = mutableStateOf(entries)
        val sends = mutableStateOf(0)
        var hitColour = 0
        /**
         * Everything of the scene runs on the test's thread, in [settle], its
         * delay() too. The default context resumes one on a thread of its own,
         * which deadlocks with a frame being rendered here.
         */
        private val time = FrameTime()
        private val scene = ImageComposeScene(width, height, coroutineContext = time)
        /** An image is decoded on a thread of its own, on the real clock. */
        private val realTime = loadImage != null

        init {
            scene.setContent {
                CRTheme(AppearanceState()) {
                    hitColour = CRTheme.colors.working.toArgb()
                    TranscriptView(
                        this.entries.value, Modifier.fillMaxSize().background(CRTheme.colors.bg), claudeSessionId = "s", loadImage = loadImage,
                        activity = activity, ownSendTick = sends.value,
                        contextPercent = 62, sessionUsagePercent = 34, weekUsagePercent = 71, sessionResetMin = reset, weekResetMin = 3000,
                        connectionLabel = "SSH · LAN", accountLabel = "HA",
                    )
                }
            }
            settle()
        }

        fun settle(ms: Long = 1200) {
            val end = time.nanos + ms * 1_000_000
            while (time.nanos < end) {
                Snapshot.sendApplyNotifications() // else what the test wrote waits for the next frame drawn
                time.run()
                // As in a window: a frame is drawn only when something asks for one.
                if (scene.hasInvalidations()) scene.render(time.nanos).close()
                time.passNanos(16_000_000)
                if (realTime) Thread.sleep(4)
            }
        }

        fun set(e: List<TranscriptEntry>) { entries.value = e; settle() }
        fun wheel(dy: Float, times: Int = 1, pause: Long = 60) = repeat(times) {
            scene.sendPointerEvent(PointerEventType.Scroll, Offset(300f, height - 60f), scrollDelta = Offset(0f, dy)); settle(pause)
        }
        /**
         * The wheel's scroll is over and the view has seen it: the prompt arrows count down (1.5 s, the only long delay here).
         * Compose holds the scroll open for up to 50 ms after its last step in case another one comes, by the real clock
         * whatever the scene's is (its dispatcher leaves withTimeout to the default one), and until then refuses a scroll of ours.
         */
        fun wheelEnded() {
            val giveUp = System.nanoTime() + 20_000_000_000
            while (!time.hasDelay(1000)) {
                check(System.nanoTime() < giveUp) { "the scroll of the wheel did not end" }
                Thread.sleep(1)
                settle(16)
            }
        }
        /** A finger pulls the list down by [dy] and is held there for a while. */
        fun drag(dy: Float) {
            fun touch(e: PointerEventType, y: Float) = scene.sendPointerEvent(e, Offset(300f, y), type = PointerType.Touch)
            touch(PointerEventType.Press, 150f)
            touch(PointerEventType.Move, 150f + dy / 2)
            touch(PointerEventType.Move, 150f + dy); settle(200)
            touch(PointerEventType.Release, 150f + dy); settle(200)
        }
        fun click(x: Float, y: Float, ms: Long = 1200) {
            for (e in listOf(PointerEventType.Move, PointerEventType.Press, PointerEventType.Release)) scene.sendPointerEvent(e, Offset(x, y))
            settle(ms)
        }
        fun key(k: Key) {
            for (e in listOf(KeyEventType.KeyDown, KeyEventType.KeyUp)) scene.sendKeyEvent(KeyEvent(k, e))
            settle()
        }
        private fun typed(ch: Char) =
            java.awt.event.KeyEvent(javax.swing.JPanel(), java.awt.event.KeyEvent.KEY_TYPED, 0, 0, java.awt.event.KeyEvent.VK_UNDEFINED, ch)
        fun type(s: String) {
            for (ch in s) scene.sendKeyEvent(KeyEvent(Key.Unknown, KeyEventType.Unknown, ch.code, nativeEvent = typed(ch)))
            settle()
        }
        /** The arrows and a pressed button's ripple go away. */
        fun idle() { settle(600); time.pass(1700); settle(300) }
        fun openSearch() = click(width - 54f, 18f)
        fun shot(name: String): Shot {
            val png = scene.render(time.nanos).use { it.encodeToData()!!.bytes }
            System.getenv("CR_SHOTS")?.let { File(it, "$name.png").writeBytes(png) }
            return Shot(ImageIO.read(ByteArrayInputStream(png)))
        }
        override fun close() = scene.close()
    }

    /** The end of [entries], reached by the mouse wheel alone. */
    private fun fresh(entries: List<TranscriptEntry>, name: String) =
        Chat(entries).use { it.wheel(5f, 40, pause = 32); it.idle(); it.shot(name) }

    private val base = listOf(user("p0", "stary"), text("t0", "odp"), stop("s0"), user("p", "dotaz")) + (1..6).map { text("m$it", "mezi $it\n\nx") }

    // --- following the end -------------------------------------------------

    @Test
    fun theEndStaysInViewWhenTheAnswerReplacesTheSkeleton() {
        val after = base + text("fin", paragraphs(40)) + stop("s1")
        val got = Chat(base).use { it.set(after); it.shot("konec-odpoved") }
        assertTrue(got.sameList(fresh(after, "konec-odpoved-chci")))
        // The same two records in two batches.
        val two = Chat(base).use { it.set(after.dropLast(1)); it.set(after); it.shot("konec-dve-davky") }
        assertTrue(two.sameList(got), "two batches")
    }

    @Test
    fun theEndStaysInViewWhenTheLastMessageGrows() {
        val short = base + text("fin", "zacatek") + stop("s1")
        val long = base + text("fin", paragraphs(40)) + stop("s1")
        assertTrue(Chat(short).use { it.set(long); it.shot("konec-rust") }.sameList(fresh(long, "konec-rust-chci")))
    }

    @Test
    fun theEndStaysInViewWhenAnImageLoads() {
        // Also when the answer it is in was tapped (its copy button) some time before.
        for (tapped in listOf(false, true)) {
            val gate = CompletableDeferred<Unit>()
            // A path of its own: a loaded image stays cached for the life of the process.
            val e = listOf(user("p", "q"), text("a", paragraphs(12) + "\n\n![x](${freshPath()})\n\nZAVER"), stop("s"))
            Chat(e, loadImage = { gate.await(); png(600, 0) }).use {
                if (tapped) { it.click(125f, 370f); it.idle() }
                val loading = it.shot("obrazek-nacita-$tapped")
                gate.complete(Unit); it.settle(1600)
                val loaded = it.shot("obrazek-nacten-$tapped")
                assertFalse(loaded.sameList(loading), "the image was drawn")
                it.wheel(5f, 20); it.idle()
                assertTrue(it.shot("obrazek-konec-$tapped").sameList(loaded, right = 100), "the end was not on screen, tapped: $tapped")
            }
        }
    }

    @Test
    fun theEndStaysInViewWhenTheListGetsShorter() {
        // Opening the search takes a line of height; the end must not sink under the edge.
        Chat(base + text("fin", paragraphs(40)) + stop("s1")).use {
            it.openSearch()
            val opened = it.shot("hledani-konec")
            it.wheel(5f, 5); it.idle()
            assertTrue(it.shot("hledani-konec-chci").sameList(opened, top = 80))
        }
    }

    @Test
    fun readingInsideALongLastAnswerIsLeftAlone() {
        val e = listOf(user("p0", "stary"), text("t0", "odp"), stop("s0"), user("p", "dotaz"), text("m", paragraphs(60)))
        // The answer itself is the last item, or the skeleton under it is.
        for (tail in listOf(listOf(stop("s1")), emptyList())) Chat(e + tail).use {
            it.wheel(-5f, 8, pause = 150); it.idle()
            val reading = it.shot("cteni-pred")
            it.set(e + tail + call("c1"))
            assertTrue(it.shot("cteni-po").sameList(reading), "the reading position moved")
            it.click(570f, 370f) // the jump-to-bottom button, there because the end is not in view
            it.idle()
            assertFalse(it.shot("cteni-dolu").sameList(reading), "no way back to the end")
        }
    }

    @Test
    fun aShortScrollUpIsNotUndone() {
        val e = base + text("fin", paragraphs(40)) + stop("s1")
        Chat(e).use {
            val end = it.shot("kousek-konec")
            it.wheel(-2f); it.idle()
            val up = it.shot("kousek-nahoru")
            assertFalse(up.sameList(end, right = 500), "snapped back to the end")
            // Still at the bottom: the next message is followed.
            val after = e + user("p2", "dalsi") + text("a2", paragraphs(20)) + stop("s2")
            it.set(after); it.idle()
            assertTrue(it.shot("kousek-dalsi").sameList(fresh(after, "kousek-dalsi-chci")))
        }
    }

    @Test
    fun aScrollOfTheUsersDoesNotEndTheFollowing() {
        // A finger or the wheel in the middle of our own scroll cancels it. Many
        // new items at once: ours then takes several frames.
        val grown = (1..8).runningFold(base) { all, i -> all + (1..8).map { text("g$i-$it", paragraphs(4)) } }
        val after = grown.last() + text("fin", paragraphs(40)) + stop("s1")
        Chat(base).use {
            for (i in 1..8) {
                it.entries.value = grown[i]
                it.settle(16L * ((i + 1) / 2))
                if (i % 2 == 0) it.wheel(-1f, pause = 200) else it.drag(80f)
                // Back at the end, so that the next round follows again.
                it.wheel(5f, 60, pause = 32); it.idle()
            }
            it.set(after)
            assertTrue(it.shot("kolecko-behem").sameList(fresh(after, "kolecko-chci")))
        }
    }

    @Test
    fun anOwnSendGoesToTheEnd() {
        val e = listOf(user("p", "dotaz"), text("fin", paragraphs(60)), stop("s1"))
        val after = e + user("p2", "moje zprava") + text("a2", "odpoved") + stop("s2")
        Chat(e).use {
            it.wheel(-5f, 10); it.idle()
            val up = it.shot("odeslani-nahore")
            // Somebody else's message: the reader is left where they are.
            it.set(after)
            assertTrue(it.shot("odeslani-cizi").sameList(up))
            it.sends.value++; it.settle(); it.idle()
            assertTrue(it.shot("odeslani-moje").sameList(fresh(after, "odeslani-chci")))
        }
    }

    /** Conversations whose end is in view, with something to open at the given point. */
    private val openable = mapOf(
        "pokyn" to (listOf(user("p", (1..60).joinToString("\n") { "radek $it" }), text("a", "hotovo"), stop("s")) to Offset(500f, 240f)),
        "nastroj" to (listOf(user("p0", "x"), text("a0", paragraphs(9)), stop("s0"), user("p", "dotaz"), call("c"), result("r", "c", (1..60).joinToString("\n") { "radek $it" }), text("a", "hotovo"), stop("s")) to Offset(60f, 300f)),
        "kroky" to (listOf(user("p", "dotaz")) + (1..9).flatMap { listOf(text("m$it", paragraphs(3))) } + listOf(text("a", paragraphs(4)), stop("s"), user("p2", "a dal"), text("a2", "konec"), stop("s2")) to Offset(50f, 68f)),
    )

    @Test
    fun whatATapOpensStaysWhereItIs() {
        for ((name, case) in openable) Chat(case.first).use {
            val (e, at) = case
            it.idle()
            val before = it.shot("tuk-$name-pred")
            fun above(s: Shot) = (34 until at.y.toInt() - 12).all { y -> (0 until 590).all { x -> s.image.getRGB(x, y) == before.image.getRGB(x, y) } }
            it.click(at.x, at.y); it.idle()
            val open = it.shot("tuk-$name-po")
            assertFalse(open.sameList(before, right = 500), "$name: nothing opened")
            assertTrue(above(open), "$name: the view moved")
            // Being read: a new message does not take it away either.
            it.set(e + user("p9", "dalsi") + text("a9", paragraphs(20)) + stop("s9"))
            assertTrue(above(it.shot("tuk-$name-dalsi")), "$name: a new message moved the view")
        }
    }

    @Test
    fun aTapThatLeavesTheEndInViewDoesNotStopTheFollowing() {
        val next = listOf(user("p9", "dalsi"), text("a9", paragraphs(20)), stop("s9"))
        val (e, at) = openable.getValue("nastroj")
        val chci = fresh(e + next, "tuk-dalsi-chci")
        // Opened and closed again.
        Chat(e).use {
            repeat(2) { _ -> it.click(at.x, at.y) }
            it.set(e + next); it.idle()
            assertTrue(it.shot("tuk-zavreno").sameList(chci), "closed again")
        }
        // The copy button of the last answer, and the records come right after it.
        // The pointer stays on the new one's, so only the text left of it is compared.
        Chat(e).use {
            it.click(125f, 370f, ms = 50)
            it.set(e + next); it.idle()
            assertTrue(it.shot("tuk-kopie").sameList(chci, right = 100), "copied")
        }
        // The same, and what comes is an image of another answer.
        val gate = CompletableDeferred<Unit>()
        val pictured = listOf(user("p", "dotaz"), text("i", "![x](${freshPath()})"), text("a", "hotovo"), stop("s"))
        Chat(pictured, height = 300, loadImage = { gate.await(); png(600, 0x3366CC) }).use {
            it.click(125f, 270f, ms = 50)
            gate.complete(Unit); it.settle(1600); it.idle()
            val loaded = it.shot("tuk-obrazek")
            it.wheel(5f, 20); it.idle()
            assertTrue(it.shot("tuk-obrazek-konec").sameList(loaded, right = 100), "an image came")
        }
    }

    // --- over the cards ----------------------------------------------------

    @Test
    fun theCopyButtonIsNotUnderThePromptArrows() {
        Chat((1..8).map { user("p$it", "pokyn $it") }).use {
            it.wheel(-5f, 10)
            val scrolling = it.shot("sipky-pri-posunu")
            it.idle()
            val before = it.shot("sipky-v-klidu")
            assertFalse(scrolling.sameList(before), "the arrows show around a scroll and then go")
            it.click(566f, 247f) // the copy button of the third prompt, under the lower arrow
            it.idle()
            assertTrue(it.shot("sipky-po-kliku").sameList(before, right = 540), "the click jumped to another prompt")
            assertFalse(it.shot("sipky-zkopirovano").sameList(before), "the copy button was not hit")
        }
    }

    @Test
    fun thePromptArrowsStillJump() {
        val bubble = Chat(listOf(user("p", "x"))).use { it.shot("sipka-barva") }.image.getRGB(300, 60)
        val e = listOf(user("p1", "prvni"), text("a1", paragraphs(30)), stop("s1"), user("p2", "druha"), text("a2", paragraphs(30)), stop("s2"))
        Chat(e).use {
            // A prompt's bubble at the top of the list, by the colour of its background.
            fun promptOnTop(s: Shot) = s.image.getRGB(300, 60) == bubble
            it.wheel(-1f); it.wheelEnded()
            assertFalse(promptOnTop(it.shot("sipka-pred")))
            it.click(575f, 213f); it.idle()
            val second = it.shot("sipka-druha")
            assertTrue(promptOnTop(second), "the arrow goes to the last prompt")
            // No scroll before it: the arrows stay while the pointer is on them.
            it.click(575f, 213f); it.idle()
            val first = it.shot("sipka-prvni")
            assertTrue(promptOnTop(first) && !first.sameList(second), "and then to the one before")
        }
    }

    @Test
    fun aSearchHitInAFramedAnswerIsMarked() {
        val e = listOf(user("p", "dotaz"), text("a", "odpoved s hledanym slovem"), stop("s"))
        Chat(e).use {
            it.openSearch()
            it.type("slovex")
            val none = it.shot("nalez-zadny")
            it.key(Key.Backspace)
            val hit = it.shot("nalez")
            // Inside the card, off its corners: a tint behind it would not show there.
            val edge = { s: Shot -> (210..235).flatMap { y -> (8..14).map { x -> s.image.getRGB(x, y) } } }
            assertFalse(edge(hit) == edge(none), "the hit is not marked")
        }
    }

    @Test
    fun aSearchHitBetweenTwoAnswersOfATurnIsOpenedAndMarked() {
        val hidden = TranscriptEntry.ToolCall("t2", t0, "t2", "Bash", "hledane", "{}")
        val e = listOf(user("p", "dotaz"), call("t1"), text("a1", "prvni"), stop("s1"), hidden, text("a2", "druha"), stop("s2"), user("p2", "x"), text("a3", "y"), stop("s3"))
        Chat(e).use {
            it.openSearch()
            assertFalse(marked(it.shot("nalez-usek-pred"), it.hitColour))
            it.type("hledane"); it.idle()
            assertTrue(marked(it.shot("nalez-usek"), it.hitColour))
        }
    }

    @Test
    fun aSearchHitInAToolsResultMarksItsCall() {
        val e = listOf(user("p", "dotaz"), call("c"), text("a", "hotovo"), stop("s"))
        val answered = e.take(2) + result("r", "c", "radek\nhledane slovo") + e.drop(2)
        Chat(answered).use {
            it.openSearch(); it.type("hledane"); it.idle()
            assertTrue(marked(it.shot("nalez-vysledek"), it.hitColour))
        }
        // The result comes while the search is open: nothing else on screen changes.
        Chat(e).use {
            it.openSearch(); it.type("hledane"); it.idle()
            assertFalse(marked(it.shot("nalez-vysledek-pred"), it.hitColour))
            it.set(answered); it.idle()
            assertTrue(marked(it.shot("nalez-vysledek-prisel"), it.hitColour))
        }
    }

    @Test
    fun theSearchFieldTakesFocusEnterAndEscape() {
        val e = (1..12).flatMap { listOf(user("p$it", "nalez $it\n\nx\n\ny"), text("a$it", "odp $it"), stop("s$it")) }
        Chat(e).use {
            it.idle()
            val closed = it.shot("hledani-zavrene")
            it.openSearch()
            it.type("nalez")
            val last = it.shot("hledani-posledni")
            it.key(Key.Enter); it.idle()
            val first = it.shot("hledani-dalsi")
            assertFalse(first.sameList(last, top = 80), "Enter goes to the next hit")
            it.key(Key.Escape); it.idle()
            // The field's row is gone: the list starts right under the status bar again.
            val row = { s: Shot -> (0 until 300).map { x -> s.image.getRGB(x, 50) }.toSet() }
            assertFalse(row(it.shot("hledani-esc")) == row(first), "Escape closes the search")
            assertTrue(closed.image.height == first.image.height)
        }
    }

    // --- what a turn's end looks like --------------------------------------

    private val quiet = listOf(user("p", "q"), text("a", "odpoved"), stop("s"))

    @Test
    fun noWorkingSkeletonAfterATurnThatWasCutOff() {
        val tails = mapOf(
            "chyba-api" to listOf(user("p2", "dalsi"), text("e", "limit", error = true)),
            "prikaz-model" to listOf(TranscriptEntry.SlashCommand("c", t0, "model", "")),
            "preruseno" to listOf(user("p2", "dalsi"), text("b", "rozdelano"), TranscriptEntry.SystemNote("i", t0, "interrupted", "[Request interrupted by user]")),
        )
        for ((name, tail) in tails) {
            fun shot(e: List<TranscriptEntry>, n: String) = Chat(e, height = 300, activity = SessionActivity.WAITING_FOR_INPUT).use { it.settle(); it.shot(n) }
            assertTrue(shot(quiet + tail, name).sameList(shot(quiet + tail + stop("sx"), "$name-chci")), name)
        }
    }

    @Test
    fun theSkeletonFollowsTheTranscriptBeforeTheStatusline() {
        fun shot(e: List<TranscriptEntry>, a: SessionActivity, n: String) = Chat(e, height = 300, activity = a).use { it.shot(n) }
        val running = quiet + user("p2", "dalsi")
        assertFalse(shot(running, SessionActivity.WAITING_FOR_INPUT, "kostra-bezi").sameList(shot(running + stop("s2"), SessionActivity.WAITING_FOR_INPUT, "kostra-konec")), "Claude works")
        assertTrue(shot(quiet, SessionActivity.WORKING, "kostra-stary-stav").sameList(shot(quiet, SessionActivity.WAITING_FOR_INPUT, "kostra-hotovo")), "Claude is done")
    }

    @Test
    fun anInterruptionIsAThinLineNotARecordOfTheSystem() {
        fun shot(s: String, n: String) =
            Chat(quiet + user("p2", "dalsi") + text("b", "rozdelano") + TranscriptEntry.SystemNote("i", t0, "interrupted", s), height = 400).use { it.shot(n) }
        val got = shot("[Request interrupted by user]", "preruseno-linka")
        // The line has its own words; the record's text is not on it.
        assertTrue(got.sameList(shot("[Request interrupted by user for tool use] a neco navic", "preruseno-linka-2")))
        assertFalse(got.sameList(Chat(quiet + user("p2", "dalsi") + text("b", "rozdelano") + stop("x"), height = 400).use { it.shot("preruseno-bez") }), "nothing says why")
    }

    @Test
    fun anImageInAPlanIsDrawnOrNamed() {
        fun plan(s: String) = listOf(user("p", "naplanuj"), TranscriptEntry.ToolCall("t", t0, "t", "ExitPlanMode", "# Plan", "{\"plan\": \"$s\"}"), stop("s"))
        val path = freshPath()
        val asked = mutableListOf<String>()
        val shown = Chat(plan("Navrh\\n\\n![obrazovka]($path)\\n\\nkonec"), loadImage = { asked += it; png(200, 0xFF0000) }).use { it.settle(1600); it.shot("plan-obrazek") }
        assertEquals(listOf(path), asked)
        assertTrue((0 until 400).sumOf { y -> (0 until 600).count { x -> shown.image.getRGB(x, y) and 0xFFFFFF == 0xFF0000 } } > 20_000, "the image was not drawn")
        // Nobody to load it: the text stands in its place, not a gap.
        val named = Chat(plan("Navrh\\n\\n![obrazovka]($path)\\n\\nkonec")).use { it.settle(); it.shot("plan-obrazek-text") }
        assertTrue(named.sameList(Chat(plan("Navrh\\n\\nobrazovka ($path)\\n\\nkonec")).use { it.settle(); it.shot("plan-obrazek-chci") }))
    }

    @Test
    fun aPlanIsDrawnAsMarkdownWithItsVerdict() {
        fun plan(json: String, result: TranscriptEntry.ToolResult?, n: String) =
            Chat(listOf(user("p", "naplanuj"), TranscriptEntry.ToolCall("t", t0, "t", "ExitPlanMode", "# Plan", json)) + listOfNotNull(result) + stop("s"), width = 420).use { it.settle(); it.shot(n) }
        val body = "# Plan\\n\\n1. **prvni** krok\\n2. druhy krok v `soubor.kt`"
        val json = "{\"plan\": \"$body\"}"
        val asked = plan(json, null, "plan-ceka")
        val yes = plan(json, TranscriptEntry.ToolResult("r", t0, "t", "User has approved your plan.", false), "plan-schvalen")
        val no = plan(json, TranscriptEntry.ToolResult("r", t0, "t", "The user doesn't want to proceed: jinak", true), "plan-zamitnut")
        val raw = plan("{}", null, "plan-bez-textu")
        assertEquals(4, listOf(asked, yes, no, raw).distinctBy { s -> s.image.getRGB(0, 0, 420, 400, null, 0, 420).toList() }.size)
        // The markdown is laid out: its lines take more height than a tool row.
        fun drawnRows(s: Shot) = (0 until 400).count { y -> (40 until 300).any { x -> s.image.getRGB(x, y) != s.image.getRGB(415, 395) } }
        assertTrue(drawnRows(asked) > drawnRows(raw) + 40, "${drawnRows(asked)} vs ${drawnRows(raw)}")
    }

    @Test
    fun theFiveHourLimitFitsAPhoneWidth() {
        fun bar(w: Int, reset: Int) = Chat(quiet, width = w, height = 120, activity = SessionActivity.WORKING, reset = reset).use { it.shot("stav-$w-$reset") }.image
        fun column(a: BufferedImage, b: BufferedImage, x: Int) = (4..28).all { y -> a.getRGB(x, y) == b.getRGB(x, y) }
        val wide = bar(700, 130)
        val later = bar(700, 131)
        // The chip ends with "2h10m": its last digit, then an "m" of 8 px.
        val chipEnd = (0 until 600).last { x -> !column(wide, later, x) } + 8
        val phone = bar(360, 130)
        // The pulsing dot of the activity is left of x = 24.
        val cut = (24 until 360).first { x -> !column(phone, wide, x) }
        assertTrue(cut > chipEnd, "the bar is cut at $cut, the 5h chip ends at $chipEnd")
        // 292 is where the chips are clipped: the last ones before it fade out.
        assertTrue(cut <= 284, "nothing says that the bar goes on")
    }
}
