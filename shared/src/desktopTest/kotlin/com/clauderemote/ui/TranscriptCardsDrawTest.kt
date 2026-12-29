package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.scene.ComposeSceneContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import com.clauderemote.session.service.OutgoingMessage
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRTheme
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import javax.imageio.ImageIO
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Surface

/** The chat cards drawn off screen: what they say (the semantics tree), where it lies and what colour it has. */
@OptIn(InternalComposeUiApi::class)
class TranscriptCardsDrawTest {

    internal class Drawn(val width: Int, val height: Int, density: Density, private val clock: FrameTime? = null, content: @Composable () -> Unit) : AutoCloseable {
        private val owners = mutableListOf<SemanticsOwner>()
        private val platform = object : PlatformContext by PlatformContext.Empty {
            override val semanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
                override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) { owners += semanticsOwner }
                override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) { owners -= semanticsOwner }
                override fun onSemanticsChange(semanticsOwner: SemanticsOwner) = Unit
                override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) = Unit
            }
        }
        // The scene's coroutines run between its frames on this thread, so a busy machine cannot delay one past its frame.
        private val work = ConcurrentLinkedQueue<Runnable>()
        private val surface = Surface.makeRasterN32Premul(width, height)
        private val scene = CanvasLayersComposeScene(
            density = density,
            size = IntSize(width, height),
            coroutineContext = clock ?: object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) { work.add(block) }
            },
            composeSceneContext = object : ComposeSceneContext { override val platformContext = platform },
        )
        private var time = 0L

        init {
            // Scrolling like the chat's list: the markdown fills whatever height it is offered.
            scene.setContent {
                CRTheme(AppearanceState()) {
                    Box(Modifier.fillMaxSize().background(CRTheme.colors.bg).verticalScroll(rememberScrollState())) { content() }
                }
            }
            settle()
        }

        fun settle() = repeat(12) { frame() }

        /** One frame, 16 ms of the scene's own time. With a [clock] its `delay` runs on that time too, and as in a window it is drawn only when something asks for it. */
        fun frame() {
            if (clock != null) {
                Snapshot.sendApplyNotifications() // else what the test wrote waits for the next frame drawn
                clock.run()
                if (scene.hasInvalidations()) draw()
                time += 16_000_000
                return clock.passNanos(16_000_000)
            }
            while (true) (work.poll() ?: break).run()
            draw()
            time += 16_000_000
            Thread.sleep(4)
        }

        private fun draw() { surface.canvas.clear(0); scene.render(surface.canvas.asComposeCanvas(), time) }

        val nodes: List<SemanticsNode> get() = owners.flatMap { it.getAllSemanticsNodes(mergingEnabled = false) }
        val texts: List<SemanticsNode> get() = nodes.filter { it.config.getOrNull(SemanticsProperties.Text) != null }
        val SemanticsNode.string get() = config[SemanticsProperties.Text].joinToString("") { it.text }
        val text: String get() = texts.joinToString("\n") { it.string }
        fun find(part: String): SemanticsNode =
            texts.firstOrNull { part in it.string } ?: error("no <$part> in:\n$text")
        fun byDescription(d: String): SemanticsNode =
            nodes.first { n -> n.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(d) == true }
        fun layout(node: SemanticsNode): TextLayoutResult =
            mutableListOf<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action!!(it) }.first()

        fun pixel(x: Float, y: Float): Color {
            val image = surface.makeImageSnapshot()
            return Color(Bitmap.makeFromImage(image).getColor(x.toInt(), y.toInt())).also { check(it.alpha == 1f) { "nothing drawn at $x, $y" } }
        }

        fun png(): ByteArray = surface.makeImageSnapshot().encodeToData()!!.bytes

        fun click(at: Offset) {
            scene.sendPointerEvent(PointerEventType.Move, at)
            scene.sendPointerEvent(PointerEventType.Press, at, buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary)
            settle()
            scene.sendPointerEvent(PointerEventType.Release, at, buttons = PointerButtons(), button = PointerButton.Primary)
            settle()
        }

        fun wheel(dy: Float) {
            scene.sendPointerEvent(PointerEventType.Scroll, Offset(width / 2f, height - 60f), scrollDelta = Offset(0f, dy))
            settle()
        }

        /** A finger thrown down the list: it goes on scrolling up by itself. */
        fun fling() {
            var y = height / 4f
            fun send(type: PointerEventType) = scene.sendPointerEvent(
                type, Offset(width / 2f, y), timeMillis = time / 1_000_000, type = PointerType.Touch, buttons = PointerButtons(isPrimaryPressed = type != PointerEventType.Release),
            )
            send(PointerEventType.Press)
            repeat(8) { frame(); y += height / 16f; send(PointerEventType.Move) }
            send(PointerEventType.Release)
        }

        fun type(ch: Char) {
            val typed = java.awt.event.KeyEvent(javax.swing.JPanel(), java.awt.event.KeyEvent.KEY_TYPED, 0, 0, java.awt.event.KeyEvent.VK_UNDEFINED, ch)
            scene.sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(androidx.compose.ui.input.key.Key.Unknown, androidx.compose.ui.input.key.KeyEventType.Unknown, ch.code, nativeEvent = typed))
        }

        override fun close() { scene.close(); surface.close() }
    }

    private fun <T> draw(w: Int = 360, h: Int = 700, font: Float = 1f, content: @Composable () -> Unit, check: Drawn.() -> T): T =
        Drawn(w, h, Density(1f, font), content = content).use { it.check() }

    private fun answer(text: String) = TranscriptEntry.AssistantText("a", "2026-01-01T10:00:00.000Z", text, "claude-opus")
    private fun prompt(text: String) = TranscriptEntry.UserPrompt("u", null, text)
    private fun assertNear(a: Color, b: Color, what: String) = assertTrue(
        abs(a.red - b.red) < 0.03f && abs(a.green - b.green) < 0.03f && abs(a.blue - b.blue) < 0.03f, "$what: $a is not $b",
    )

    @Test fun aBlockOfHtmlIsShownWithItsText() {
        draw(content = {
            Column {
                AssistantTextCard(answer("PŘED\n\n<details>\n<summary>Souhrn</summary>\nobsah\n</details>\n\n- bod\n  <div>\n  v bodu\n  </div>\n\nPO"))
                UserPromptCard(prompt("<div class=\"x\">oprav tenhle div</div>\n<Button>Send</Button>"))
            }
        }) {
            for (s in listOf("PŘED", "<details>\n<summary>Souhrn</summary>\nobsah\n</details>", "<div>\nv bodu\n</div>", "PO",
                "<div class=\"x\">oprav tenhle div</div>\n<Button>Send</Button>")) find(s)
        }
    }

    @Test fun aLinkedPathInAnHtmlBlockIsShownAsWritten() {
        draw(content = { AssistantTextCard(answer("<div>\nviz /tmp/a.txt\n</div>"), onFileLink = {}, onVerifyPaths = { it.toSet() }) }) {
            find("<div>\nviz /tmp/a.txt\n</div>")
        }
    }

    @Test fun aQuoteInAQuoteIsDrawnWhole() {
        draw(content = { AssistantTextCard(answer("> vnější ~1\n>\n> > první\n> >\n> > druhý ~2\n>\n> | aa | bb |\n> |---|---|\n> | [cc](https://e.test) | dd |\n>\n> ```\n> kód\n> ```")) }) {
            for (s in listOf("vnější ~1", "první", "druhý ~2", "cc", "dd", "kód")) find(s)
        }
    }

    @Test fun aQuoteHundredsOfLevelsDeepIsStillText() {
        draw(content = { AssistantTextCard(answer("> ".repeat(400) + "dno")) }) { find("dno") }
    }

    @Test fun codeInAListItemIsCopiedWithoutTheItemsIndent() {
        draw(content = { AssistantTextCard(answer("1. bod\n\n   ```kotlin\n   fun a() {\n       b()\n   }\n   ```\n\nkonec")) }) {
            assertEquals("fun a() {\n    b()\n}", find("fun a()").string)
        }
    }

    @Test fun anImageUnderAListItemLeavesItsNameAndPath() {
        draw(content = { AssistantTextCard(answer("1. První\n\n    ![snímek](/tmp/a.png)\n\n2. Druhý"), loadImage = { null }) }) {
            find("snímek (/tmp/a.png)"); find("Druhý")
        }
    }

    @Test fun aRunOfBracketsIsShownAsItIs() {
        draw(content = { AssistantTextCard(answer("[".repeat(100_000))) }) { assertEquals(100_000, find("[[[").string.length) }
    }

    @Test fun aLinkToAPathGoesToTheServerAndAWebLinkToTheSystem() {
        val opened = mutableListOf<String>()
        val system = object : UriHandler { override fun openUri(uri: String) { opened += "WEB:$uri" } }
        draw(content = {
            CompositionLocalProvider(LocalUriHandler provides system) {
                AssistantTextCard(
                    answer("[AAAAAAAAAAAA](shared/App.kt:12)\n\n[BBBBBBBBBBBB](https://e.test/x)\n\n| h | k |\n|---|---|\n| [CCCCCCCC](https://e.test/t) | [DDDDDDDD](b/c.md) |"),
                    onFileLink = { opened += "FILE:$it" }, onVerifyPaths = { emptySet() },
                )
            }
        }) {
            for (label in listOf("AAAA", "BBBB", "CCCC", "DDDD")) click(find(label).boundsInRoot.run { Offset(left + 24f, center.y) })
        }
        assertEquals(listOf("FILE:shared/App.kt", "WEB:https://e.test/x", "WEB:https://e.test/t", "FILE:b/c.md"), opened)
    }

    @Test fun aLinkInTheOpenedTableClosesItFirst() {
        val opened = mutableListOf<String>()
        draw(content = { AssistantTextCard(answer("| h | k |\n|---|---|\n| [DDDDDDDD](b/c.md) | plain |"), onFileLink = { opened += it }, onVerifyPaths = { emptySet() }) }) {
            click(find("plain").boundsInRoot.center)
            find("Tabulka")
            click(texts.last { "DDDD" in it.string }.boundsInRoot.run { Offset(left + 24f, center.y) })
            assertTrue(texts.none { it.string == "Tabulka" }, "the dialog still covers what the link opened")
        }
        assertEquals(listOf("b/c.md"), opened)
    }

    @Test fun shortTableCellsFitOnOneLineAtAnyTextSize() {
        val table = "| Regál | Počet | Poznámka |\n|---|---|---|\n| 1 | 120 | sedmnáct kusů |"
        for ((w, font) in listOf(360 to 1f, 360 to 1.6f, 1600 to 1f)) {
            draw(w = w, font = font, content = { AssistantTextCard(answer(table)) }) {
                for (cell in listOf("Regál", "Počet", "Poznámka", "120", "sedmnáct kusů")) {
                    assertEquals(1, layout(find(cell)).lineCount, "<$cell> at $w dp, text $font")
                }
            }
        }
    }

    @Test fun theExpandHintLiesBesideTheTable() {
        val header = (1..8).joinToString("|", "|", "|") { "Sloupec $it" }
        draw(content = { AssistantTextCard(answer("$header\n${"|---".repeat(8)}|\n$header")) }) {
            val grid = texts.filter { "Sloupec" in it.string }.maxOf { min(it.boundsInRoot.right, width.toFloat()) }
            assertTrue(grid <= find("⤢").boundsInRoot.left, "the hint covers the header")
        }
    }

    @Test fun aDeclinedQuestionIsNotAnswered() {
        val ask = TranscriptEntry.ToolCall("t", null, "t", "AskUserQuestion", "Q", """{"questions":[{"question":"Smazat?","header":"H","options":[{"label":"Ano"}]}]}""")
        fun result(text: String, error: Boolean) = TranscriptEntry.ToolResult("r", null, "t", text, error)
        draw(content = { AskUserQuestionCard(ask, result("The user doesn't want to proceed", true)) }) {
            find("NOT ANSWERED"); find("doesn't want to proceed")
            assertTrue(texts.none { it.string == "ANSWERED" || it.string == "Answer" }, text)
        }
        draw(content = { AskUserQuestionCard(ask, result("\"Smazat?\"=\"Ano\".", false)) }) { find("ANSWERED"); find("Answer") }
        draw(content = { AskUserQuestionCard(ask, null) }) { find("CLAUDE ASKS") }
    }

    @Test fun pastedTextIsShownWithoutItsTags() {
        val pasted = (1..30).joinToString("\n") { "řádek $it" }
        draw(content = { UserPromptCard(prompt("dotaz\n<pasted_content id=\"a\">\n$pasted\n</pasted_content>")) }) {
            find("dotaz"); find("pasted text"); find("řádek 10")
            assertTrue("pasted_content" !in text && "řádek 11" !in text, text)
            click(find("show all").boundsInRoot.center)
            find("řádek 30")
        }
    }

    @Test fun everyLineOfAPromptStartsAtTheSamePlace() {
        draw(content = { UserPromptCard(prompt("krátký\ndelší řádek, který se nezalomí\nx")) }) {
            val l = layout(find("krátký"))
            assertEquals(1, (0 until l.lineCount).map { l.getLineLeft(it) }.distinct().size)
        }
    }

    @Test fun aLocalShellCommandHasNoSlash() {
        draw(content = { Column { SlashCommandRow(TranscriptEntry.SlashCommand("s", null, "!git status", "")); SlashCommandRow(TranscriptEntry.SlashCommand("c", null, "model", "opus")) } }) {
            assertEquals(listOf("!git status", "/model opus"), texts.map { it.string })
        }
    }

    @Test fun theMessageButtonsSurviveVeryLargeText() {
        draw(font = 2.56f, content = { AssistantTextCard(answer("x").copy(model = "claude-opus-5-20260101")) }) {
            val copy = byDescription("Copy message").boundsInRoot
            assertTrue(copy.width >= 14f && copy.right <= 360f, "copy: $copy")
            // The speaker button (24 dp) follows the copy button.
            assertTrue(copy.right + 24f <= 360f, "no room for read aloud: $copy")
        }
    }

    @Test fun aLongToolNameLeavesRoomForTheSummary() {
        fun row(name: String) = TranscriptEntry.ToolCall("t", null, "t", name, "SHRNUTÍ volání", "{}")
        draw(content = { ToolRow(row("mcp__nejaky-velmi-dlouhy-server__nastroj_s_velmi_dlouhym_nazvem"), null) }) {
            assertTrue(find("SHRNUTÍ").boundsInRoot.width > 100f, "${find("SHRNUTÍ").boundsInRoot}")
            assertTrue(find("mcp__").boundsInRoot.width <= 180f)
        }
        // A short name takes no more than it needs.
        draw(content = { ToolRow(row("Bash"), null) }) { assertTrue(find("SHRNUTÍ").boundsInRoot.left < 80f) }
    }

    @Test fun codeOnTheAnswerCardHasItsOwnBackground() {
        var card = Color.Unspecified
        for (framed in listOf(true, false)) draw(content = { card = if (framed) CRTheme.colors.surface2 else CRTheme.colors.bg; AssistantTextCard(answer("```\nkód\n```\n\ntext"), framed = framed) }) {
            val code = find("kód").boundsInRoot
            assertNotEquals(card.toArgb(), pixel(code.right + 60f, code.center.y).toArgb(), "framed=$framed: the block cannot be seen")
        }
    }

    @Test fun theQuoteBarCanBeSeenOnTheAnswerCard() {
        var card = Color.Unspecified
        draw(content = { card = CRTheme.colors.surface2; AssistantTextCard(answer("> citace"), framed = true) }) {
            val q = find("citace").boundsInRoot
            assertTrue(contrast(pixel(q.left - 9f, q.center.y), card) >= 2f, "${pixel(q.left - 9f, q.center.y)} on $card")
        }
    }

    private fun contrast(a: Color, b: Color): Float {
        fun lum(c: Color) = 0.2126f * lin(c.red) + 0.7152f * lin(c.green) + 0.0722f * lin(c.blue)
        return (max(lum(a), lum(b)) + 0.05f) / (min(lum(a), lum(b)) + 0.05f)
    }
    private fun lin(v: Float): Float = if (v <= 0.04045f) v / 12.92f else Math.pow((v + 0.055) / 1.055, 2.4).toFloat()

    @Test fun listNumbersLookLikeTheText() {
        draw(content = { AssistantTextCard(answer("1. jedna\n2. dva")) }) {
            val number = layout(texts.first { it.string.trim() == "1." }).layoutInput.style
            val item = layout(find("jedna")).layoutInput.style
            assertEquals(item.fontSize, number.fontSize)
            assertEquals(item.lineHeight, number.lineHeight)
        }
    }

    @Test fun anUnsentMessageStaysReadableAtLargeText() {
        val m = OutgoingMessage(1, "Dlouhá zpráva, která se do pruhu nevejde", OutgoingMessage.State.NOT_SENT, "Claude má otevřený dialog")
        val clicked = mutableListOf<String>()
        for (font in listOf(1f, 1.6f)) draw(font = font, content = {
            OutgoingStrip(listOf(m), { clicked += "restore" }, { clicked += "drop" })
        }) {
            val reason = layout(find("Nedošlo"))
            for (i in 0 until reason.lineCount - 1) {
                val end = reason.getLineEnd(i)
                assertTrue(reason.layoutInput.text[end - 1] == ' ', "text $font: broken inside a word at $end")
            }
            val drop = find("Zahodit").boundsInRoot
            assertTrue(drop.bottom < 140f, "text $font: one message is ${drop.bottom} high")
            // Well outside the letters, still on the button.
            click(Offset(drop.center.x, drop.center.y - 18f))
            click(Offset(find("Vrátit").boundsInRoot.center.x, drop.center.y + 18f))
        }
        assertEquals(listOf("drop", "restore", "drop", "restore"), clicked)
    }

    // ---- pictures under the inverted colours ---------------------------------

    private fun Modifier.inverted() = drawWithContent {
        val paint = Paint().apply {
            colorFilter = ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(-1f, 0f, 0f, 0f, 255f, 0f, -1f, 0f, 0f, 255f, 0f, 0f, -1f, 0f, 255f, 0f, 0f, 0f, 1f, 0f)))
        }
        drawIntoCanvas { it.saveLayer(Rect(Offset.Zero, size), paint); drawContent(); it.restore() }
    }

    private fun png(w: Int, h: Int): ByteArray = ByteArrayOutputStream().also { out ->
        val image = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().run { color = java.awt.Color(0x20, 0x90, 0xE0); fillRect(0, 0, w, h); dispose() }
        ImageIO.write(image, "png", out)
    }.toByteArray()

    @Test fun aPictureKeepsItsColoursInTheInvertedWindow() {
        val blue = Color(0xFF2090E0)
        for ((path, w, h) in listOf(Triple("/tmp/z2-plain.png", 300, 200), Triple("/tmp/z2.turntable-4x2c4.png", 1024, 512))) {
            for (inverted in listOf(false, true)) draw(content = {
                Box((if (inverted) Modifier.inverted() else Modifier).fillMaxWidth()) {
                    CompositionLocalProvider(LocalColorsInverted provides inverted) {
                        InlineImage("obr", path, "z2|$path|$inverted", { png(w, h) }, null, null)
                    }
                }
            }) {
                repeat(20) { settle() }
                assertNear(pixel(120f, 60f), blue, "$path inverted=$inverted")
            }
        }
    }

    // ---- nothing of the text is lost -----------------------------------------

    /** The same sentence in the body, a quote, a list and a prompt: each is drawn by a pass that could forget the annotator. */
    @Test fun everyBodyIsDrawnWithNothingLost() {
        val s = "trvá ~1 min, stojí \$5 nebo \$10, typ List<String>, pole m[0][1]"
        draw(content = {
            Column { AssistantTextCard(answer("A $s\n\n- B $s\n\n> C $s")); UserPromptCard(prompt("D $s")) }
        }) { for (where in "ABCD") find("$where $s") }
    }

    @Test fun aLinkTheSystemRefusesDoesNotCrash() {
        val asked = mutableListOf<String>()
        val system = object : UriHandler { override fun openUri(uri: String) { asked += uri; java.net.URI(uri) } }
        draw(content = {
            CompositionLocalProvider(LocalUriHandler provides system) {
                AssistantTextCard(
                    answer("[AAAAAAAA](https://a.cz/{id})\n\n| h | k |\n|---|---|\n| [BBBBBBBB](https://a.cz/%zz) | [CCCCCCCC](C:\\x.txt) |"),
                    onFileLink = {}, onVerifyPaths = { emptySet() },
                )
            }
        }) { for (label in listOf("AAAA", "BBBB", "CCCC")) click(find(label).boundsInRoot.run { Offset(left + 24f, center.y) }) }
        assertEquals(listOf("https://a.cz/{id}", "https://a.cz/%zz", "C:\\x.txt"), asked)
    }

    @Test fun aListContinuedBehindABlockKeepsItsNumbers() {
        fun Drawn.numbers() = texts.map { it.string.trim() }.filter { Regex("""\d+[.)]""").matches(it) }
        draw(content = { AssistantTextCard(answer("1. první\n\n```\nkód\n```\n\n2. druhý\n\n| a |\n|---|\n| b |\n\n3. třetí")) }) {
            assertEquals(listOf("1.", "2.", "3."), numbers())
        }
        draw(content = { AssistantTextCard(answer("- a\n  5. pět\n  6. šest\n\n> 7) sedm\n\n1. x\n1. y")) }) {
            assertEquals(listOf("5.", "6.", "7)", "1.", "2."), numbers())
        }
    }

    @Test fun aLineThatLooksLikeADefinitionIsShown() {
        draw(content = {
            Column {
                AssistantTextCard(answer("Výpis:\n\n[INFO]: start\n[ERROR]: selhalo_to\n\n- [bod]: v seznamu\n\nkonec"))
                UserPromptCard(prompt("[main]: hotovo"))
            }
        }) { for (s in listOf("[INFO]: start", "[ERROR]: selhalo_to", "[bod]: v", "[main]: hotovo", "konec")) find(s) }
        draw(content = { AssistantTextCard(answer("Výpis:\n\n   [INFO]: start\n\nkonec")) }) {
            find("[INFO]: start")
            assertTrue("\\" !in text, text)
        }
    }

    @Test fun aReferenceLinkOpensItsTargetAndHidesTheDefinition() {
        val opened = mutableListOf<String>()
        val system = object : UriHandler { override fun openUri(uri: String) { opened += uri } }
        draw(content = {
            CompositionLocalProvider(LocalUriHandler provides system) {
                AssistantTextCard(
                    answer("[AAAAAAAAAAAA][1]\n\n[BBBBBBBBBBBB][log]\n\n[1]: https://e.test/x\n[log]: /tmp/a.log"),
                    onFileLink = { opened += "FILE:$it" }, onVerifyPaths = { it.toSet() },
                )
            }
        }) {
            for (label in listOf("AAAA", "BBBB")) click(find(label).boundsInRoot.run { Offset(left + 24f, center.y) })
            assertTrue("[1]" !in text && "[log]" !in text, text)
        }
        assertEquals(listOf("https://e.test/x", "FILE:/tmp/a.log"), opened)
    }

    @Test fun anImageInAPromptIsItsNameAndPathNotAHole() {
        var plain = 0f
        draw(content = { UserPromptCard(prompt("text\n\nSchéma\n\nkonec")) }) { plain = find("konec").boundsInRoot.top }
        draw(content = { UserPromptCard(prompt("text\n\n![Schéma](/tmp/a.png)\n\nkonec")) }) {
            find("Schéma (/tmp/a.png)")
            assertEquals(plain, find("konec").boundsInRoot.top, 2f)
        }
    }

    /** On a thread with the stack of the desktop's event thread. */
    private fun onSmallStack(block: () -> Unit) {
        var failure: Throwable? = null
        Thread(null, { try { block() } catch (t: Throwable) { failure = t } }, "small", 1024 * 1024).run { start(); join() }
        failure?.let { throw AssertionError("$it", it) }
    }

    @Test fun deepNestingDoesNotOverflowTheStack() {
        // The deepest that is still drawn as markdown, and what overflowed.
        for (md in listOf("- ".repeat(30), "> ".repeat(15), "> - ".repeat(10), "- ".repeat(60), "> - ".repeat(300), "- ".repeat(3000))) {
            onSmallStack { draw(content = { AssistantTextCard(answer(md + "dno")) }) { find("dno") } }
        }
    }

    @Test fun aLinkWithParenthesesInATableLeadsWhereItSays() {
        val opened = mutableListOf<String>()
        val system = object : UriHandler { override fun openUri(uri: String) { opened += uri } }
        draw(content = {
            CompositionLocalProvider(LocalUriHandler provides system) { AssistantTextCard(answer("| [AAAAAAAA](https://e.test/A_(b)) | k |\n|---|---|\n| x | y |")) }
        }) { click(find("AAAA").boundsInRoot.run { Offset(left + 24f, center.y) }) }
        assertEquals(listOf("https://e.test/A_(b)"), opened)
    }
}
