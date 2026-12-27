package com.clauderemote.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.clauderemote.model.SessionActivity
import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.session.service.ToolImageFetch
import com.clauderemote.session.service.WaitingUploads
import com.clauderemote.session.transcript.TASK_REMINDER_SUBTYPE
import com.clauderemote.session.transcript.ToolImage
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.ui.TranscriptCardsDrawTest.Drawn
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred

/** Claude's task list and the pictures of tool results in the whole chat. `CR_SHOTS=<dir>` also writes the shots there. */
@OptIn(InternalComposeUiApi::class)
class TranscriptTasksAndPicturesTest {
    private val t0 = "2026-01-01T10:00:00.000Z"
    private fun user(id: String, s: String) = TranscriptEntry.UserPrompt(id, t0, s)
    private fun text(id: String, s: String) = TranscriptEntry.AssistantText(id, t0, s, "claude-opus")
    private fun stop(id: String) = TranscriptEntry.SystemNote(id, t0, "stop_hook_summary", "")
    private fun tasks(vararg rows: String) = TranscriptEntry.SystemNote("n", t0, TASK_REMINDER_SUBTYPE, "[${rows.joinToString(",")}]")
    private fun task(id: Int, subject: String, status: String, more: String = "") = """{"id":"$id","subject":"$subject","status":"$status"$more}"""

    private class Asked(val uuid: String, val id: String, val index: Int)
    private val asked = mutableListOf<Asked>()
    private val opened = mutableListOf<String>()
    private var answer: suspend (Int, (Boolean) -> Unit) -> ByteArray? = { n, _ -> png(300, 160 + 20 * n) }

    private fun png(w: Int, h: Int): ByteArray = ByteArrayOutputStream().also { out ->
        val image = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().run {
            color = java.awt.Color(0x20, 0x90, 0xE0); fillRect(0, 0, w, h); color = java.awt.Color.WHITE; fillRect(w / 4, h / 4, w / 2, h / 2); dispose()
        }
        ImageIO.write(image, "png", out)
    }.toByteArray()

    private fun <T> chat(
        entries: List<TranscriptEntry>, activity: SessionActivity? = null, w: Int = 360, h: Int = 700, font: Float = 1f,
        /** The loaded pictures are cached for the whole process, per conversation. */
        uuid: String = "conv-${System.nanoTime()}", loader: Boolean = true, check: Drawn.(androidx.compose.runtime.MutableState<List<TranscriptEntry>>) -> T,
    ): T {
        val shown = mutableStateOf(entries)
        val load = ToolImageLoader { _, u, id, n, onWait -> asked += Asked(u, id, n); answer(n, onWait) }
        val open: OpenImagePreview = { name, _, _: ImageBitmap -> opened += name }
        return Drawn(w, h, Density(1f, font)) {
            CompositionLocalProvider(LocalToolImageLoader provides load.takeIf { loader }) {
                Box(Modifier.size((w).dp, (h).dp)) {
                    TranscriptView(shown.value, claudeSessionId = uuid, activity = activity, onOpenImage = open, imageScope = "s", onFileLink = { error("a file of the server") })
                }
            }
        }.use { it.settle(); it.check(shown) }
    }

    private fun Drawn.shot(name: String) { System.getenv("CR_SHOTS")?.let { File(it, "f-D-$name.png").writeBytes(png()) } }
    private fun Drawn.has(s: String) = s in text
    private fun Drawn.clickOn(part: String) { click(find(part).boundsInRoot.center); settle(); settle() }
    /** Loading and decoding run on other threads, for as long as a busy machine takes. */
    private fun Drawn.until(what: String, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + 20_000
        while (!ok()) { check(System.currentTimeMillis() < end) { "not in time: $what, in:\n$text" }; settle() }
        settle()
    }
    private fun Drawn.picture(name: String): SemanticsNode { until(name) { described(name).isNotEmpty() }; return described(name).single() }
    /** A second click right after the first one is lost on any row, so there is a moment between them. */
    private fun Drawn.closeAndOpen(closed: () -> Unit = {}) { clickOn("Read"); closed(); repeat(6) { settle() }; clickOn("Read") }
    private fun Drawn.awaitText(s: String) { until(s) { has(s) } }
    private fun Drawn.described(d: String): List<SemanticsNode> =
        nodes.filter { n -> n.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(d) == true }

    // ---- tasks ----

    private val working = listOf(
        user("p", "oprav to"),
        tasks(
            task(1, "Najít příčinu", "completed"), task(2, "Napsat test", "completed"),
            task(3, "Dopsat dokumentaci", "pending", ""","owner":"pomocnik""""),
            task(4, "Spustit testy parseru", "in_progress", ""","activeForm":"Pouštím testy parseru""""),
        ),
        text("a", "Jdu na to."),
    )

    @Test fun theListIsTheLastThingButTheWorkingCardAndOpenWhileClaudeWorks() = chat(working, SessionActivity.WORKING) {
        val card = find("Tasks 2/4").boundsInRoot
        assertTrue(card.top > find("Jdu na to.").boundsInRoot.bottom)
        assertTrue(find("Claude is working").boundsInRoot.top > card.bottom)
        find("2 done"); find("@pomocnik")
        assertTrue(find("Pouštím testy parseru").boundsInRoot.top < find("Dopsat dokumentaci").boundsInRoot.top, "what runs is first")
        assertFalse(has("\"subject\""), "the snapshot itself is not a row")
        find("tasks 2/4")
        shot("ukoly-360")
        // The user closes it, and it stays closed whatever comes.
        clickOn("Tasks 2/4")
        find("· 2 open"); assertFalse(has("2 done"))
        it.value = working + text("b", "Další krok"); settle(); settle()
        assertFalse(has("2 done")); find("Další krok")
        shot("ukoly-sbalene-360")
    }

    @Test fun aWaitingDialogStaysBelowTheList() = chat(working, SessionActivity.APPROVAL_NEEDED) {
        assertTrue(find("Claude is asking you a question").boundsInRoot.top > find("Tasks 2/4").boundsInRoot.bottom)
    }

    @Test fun aFinishedTurnLeavesOnlyWhatIsOpen() {
        chat(working + stop("s"), SessionActivity.WAITING_FOR_INPUT) {
            find("Tasks 2/4"); assertFalse(has("2 done"), "closed once the turn is over")
            clickOn("Tasks 2/4"); find("2 done")
        }
        val all = listOf(user("p", "x"), tasks(task(1, "a", "completed")), text("a", "hotovo"))
        chat(all + stop("s")) { assertFalse(has("Tasks") || has("tasks 1/1"), text) }
        chat(all, SessionActivity.WORKING) { find("Tasks 1/1"); find("tasks 1/1") }
        chat(listOf(user("p", "x"), text("a", "y")), SessionActivity.WORKING) { assertFalse(has("asks "), text) }
    }

    @Test fun aLongListIsCut() {
        val many = tasks(*(1..9).map { task(it, "Úkol číslo $it s delším názvem, který se na telefon nevejde na jeden řádek", "pending") }.toTypedArray())
        for ((w, font, name) in listOf(Triple(360, 1f, "360"), Triple(360, 1.6f, "360-pismo16"), Triple(1200, 1f, "siroke"))) {
            chat(listOf(user("p", "x"), many), SessionActivity.WORKING, w = w, font = font, h = 800) {
                find("číslo 6"); find("+3 more"); assertFalse(has("číslo 7"))
                for (t in texts.filter { "číslo" in it.string }) assertTrue(t.boundsInRoot.right <= w)
                shot("ukoly-dlouhe-$name")
            }
        }
    }

    @Test fun theCounterLeadsToTheList() {
        val long = working + (1..30).map { text("m$it", "odstavec $it") }
        chat(long, SessionActivity.WORKING, w = 900) {
            repeat(25) { wheel(-5f) }
            repeat(4) { settle() }
            assertFalse(has("Tasks 2/4"), "the card is still in view")
            clickOn("tasks 2/4"); repeat(6) { settle() }
            find("Tasks 2/4")
        }
    }

    @Test fun aTaskNotStartedSaysItsSubject() = chat(
        listOf(user("p", "x"), tasks(task(1, "Dopsat dokumentaci", "pending", ""","activeForm":"Dopisuji dokumentaci""""))), SessionActivity.WORKING,
    ) {
        find("Dopsat dokumentaci"); assertFalse(has("Dopisuji"))
    }

    // ---- pictures ----

    private fun read(id: String, path: String) = TranscriptEntry.ToolCall(id, t0, id, "Read", path, """{"file_path":"$path"}""")
    private fun pictures(id: String, vararg types: String) = "[image]".let { mark ->
        TranscriptEntry.ToolResult("r$id", t0, id, types.joinToString("\n") { mark }, false, types.mapIndexed { i, t -> ToolImage(t, i * (mark.length + 1)) })
    }
    private fun withPicture(path: String = "/tmp/shot.png") = listOf(user("p", "ukaž"), read("t1", path), pictures("t1", "image/png"), text("a", "Vidím to."), stop("s"))

    @Test fun aPictureIsLoadedWhenItsResultIsOpenedAndOnlyOnce() = chat(withPicture(), uuid = "conv-x-${System.nanoTime()}") {
        assertEquals(1, described("1 image").size)
        repeat(5) { settle() }
        assertEquals(0, asked.size, "a closed row loads nothing")
        shot("obrazek-sbaleny-360")
        clickOn("/tmp/shot.png")
        val picture = picture("shot.png").boundsInRoot
        assertEquals(listOf("t1" to 0), asked.map { it.id to it.index })
        assertTrue(asked[0].uuid.startsWith("conv-x-"))
        assertTrue(picture.width > 200 && picture.height > 100, "$picture")
        assertFalse(has("[image]"))
        shot("obrazek-360")
        closeAndOpen { assertEquals(0, described("shot.png").size) }
        click(picture("shot.png").boundsInRoot.center)
        assertEquals(1, asked.size, "closed and opened again: from the cache")
        assertEquals(listOf("shot.png"), opened)
    }

    @Test fun picturesOfOneResultAreEachTheirOwn() {
        val e = listOf(user("p", "q"), read("t1", "/tmp/kniha.pdf"), pictures("t1", "image/png", "image/jpeg"), stop("s"))
        for ((w, font, name) in listOf(Triple(360, 1.6f, "360-pismo16"), Triple(1200, 1f, "siroke"))) {
            asked.clear()
            chat(e, w = w, font = font, h = 900) {
                assertEquals(1, described("2 images").size); clickOn("kniha.pdf")
                fun both() = listOf("kniha.png", "kniha-2.jpg").map { picture(it).boundsInRoot }
                val (a, b) = both()
                assertEquals(listOf(0, 1), asked.map { it.index }.sorted())
                closeAndOpen()
                assertEquals(listOf(a, b), both(), "from the cache, each its own again")
                assertEquals(2, asked.size)
                assertTrue(a.height != b.height && b.top > a.bottom, "$a $b")
                assertTrue(a.width <= 480f)
                shot("obrazky-$name")
            }
        }
    }

    /** Taken for a turntable sheet it would ask the server for detail files that belong to another picture. */
    @Test fun aPictureNamedLikeATurntableSheetIsAPlainPicture() {
        answer = { _, _ -> png(1024, 512) }
        chat(withPicture("/tmp/dil.turntable-4x2c4.png")) {
            clickOn("Read")
            click(picture("dil.turntable-4x2c4.png").boundsInRoot.center)
            assertEquals(listOf("dil.turntable-4x2c4.png"), opened)
        }
    }

    @Test fun aFailureSaysWhatCanBeDone() {
        // A picture that cannot get better offers nothing: above all not the file of that name, which may be another picture by now.
        for ((bytes, says) in listOf(
            ToolImageFetch.NOT_IN_TRANSCRIPT to "Image shot.png is not in the transcript",
            SessionOrchestrator.DOWNLOAD_TOO_LARGE to "Image shot.png is too large to show here",
            byteArrayOf(1, 2, 3) to "Image shot.png cannot be shown here",
        )) {
            answer = { _, _ -> bytes }
            asked.clear()
            chat(withPicture()) {
                clickOn("Read"); awaitText("Image shot.png")
                assertEquals(says, find("Image shot.png").string)
                clickOn("Image shot.png"); repeat(4) { settle() }
                assertEquals(1, asked.size, says)
                if (bytes === ToolImageFetch.NOT_IN_TRANSCRIPT) shot("obrazek-neni-360")
            }
        }
        answer = { _, _ -> if (asked.size < 2) null else png(300, 200) }
        asked.clear()
        chat(withPicture()) {
            clickOn("Read"); awaitText("Image shot.png")
            assertEquals("Image shot.png could not be loaded — tap to retry", find("Image shot.png").string)
            clickOn("Image shot.png"); picture("shot.png")
        }
    }

    @Test fun aPictureBehindAnotherTransferSaysSo() {
        val turn = CompletableDeferred<Unit>()
        answer = { _, onWait -> onWait(true); turn.await(); onWait(false); png(300, 200) }
        chat(withPicture()) {
            clickOn("Read"); awaitText("Waiting for another transfer…"); shot("obrazek-ceka-360")
            turn.complete(Unit); picture("shot.png")
        }
    }

    /** A result whose call is not loaded: a card of its own, closed as long as nobody taps it. */
    @Test fun aResultWithoutItsCallShowsItsPicturesToo() = chat(listOf(user("p", "q"), pictures("zzz", "image/png"), stop("s"))) {
        repeat(4) { settle() }; assertEquals(0, asked.size)
        assertEquals(1, described("1 image").size); clickOn("▶"); picture("image.png")
        assertEquals(listOf("zzz"), asked.map { it.id })
    }

    @Test fun withoutALoaderThePictureStaysAWord() = chat(withPicture(), loader = false) {
        clickOn("Read"); find("[image]"); assertEquals(0, asked.size)
    }

    // ---- uploads ----

    @Test fun anUploadBehindAnotherTransferSaysSo() {
        WaitingUploads.set("s1", true)
        try {
            Drawn(360, 100, Density(1f, 1.6f)) { UploadWaitNotice("s1") }.use {
                assertTrue("Příloha čeká" in it.text); it.shot("nahrani-ceka-360-pismo16")
                WaitingUploads.set("s1", false); it.settle()
                assertEquals("", it.text)
            }
            WaitingUploads.set("s1", true)
            Drawn(360, 100, Density(1f)) { UploadWaitNotice("s2") }.use { assertEquals("", it.text, "another session's upload") }
        } finally {
            WaitingUploads.set("s1", false)
        }
    }
}
