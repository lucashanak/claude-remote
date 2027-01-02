package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.TextRange
import com.clauderemote.testsupport.cancelAndWait
import com.clauderemote.testsupport.safeDeleteTree
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.voice.Microphone
import com.clauderemote.voice.assistant.FakeVoiceCapture
import com.clauderemote.voice.assistant.FakeVoiceLink
import com.clauderemote.voice.assistant.VoiceAssistant
import com.clauderemote.voice.assistant.VoiceQueue
import com.clauderemote.voice.assistant.WikiPage
import com.clauderemote.voice.assistant.WikiReader
import com.clauderemote.voice.assistant.WikiRecent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Reading the wiki: the reader over a fake `cr-voice`, drawn. CR_SHOTS=<folder> also writes the pictures. */
class WikiReaderUiTest {
    private val now = 1_800_000_000_000
    private val root = Files.createTempDirectory("wiki-reader").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val link = FakeVoiceLink { now }.also { it.wiki = true; it.wikiRead = true }
    private var stored = ""
    private val outside = ArrayList<String>()
    private var left = 0
    private var n = 0
    private val assistant by lazy { newAssistant() }
    private val reader: WikiReader get() = assistant.reader
    private val shots = System.getenv("CR_SHOTS")?.takeIf { it.isNotBlank() }?.let(::File)

    private fun newAssistant() = VoiceAssistant(
        scope, link, VoiceQueue(File(root, "voice${n++}")), microphone = Microphone(), clock = { now },
        wikiRecent = WikiRecent({ stored }, { stored = it }),
    )

    @AfterTest fun cleanup() { cancelAndWait(scope); safeDeleteTree(root) }

    private fun url(id: String) = "https://wiki.example.com/doc/$id"
    private fun page(id: String, title: String, text: String, cut: Boolean = false, excerpt: String = "") {
        link.pages[id] = FakeVoiceLink.FakePage(title, text, url(id), cut, excerpt)
    }

    private fun filler(what: String, lines: Int = 40) = (1..lines).joinToString("\n\n") { "$what, odstavec $it." }

    private fun screen(w: Int = 400, h: Int = 800, font: Float = 1f, light: Boolean = false, act: suspend ComponentRig.() -> Unit) = ComponentRig.run(
        w, h, font,
        content = {
            Box(Modifier.fillMaxSize().then(if (light) Modifier.invertedColors() else Modifier).background(CRTheme.colors.bg)) {
                WikiScreen(reader, "https://wiki.example.com", onBack = { if (!reader.back()) left++ }, openOutside = { outside += it }, clock = { now })
            }
        },
        test = act,
    )

    private suspend fun ComponentRig.until(what: String, ok: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!ok()) { check(System.nanoTime() < end) { "$what did not happen: ${texts()} STATE=${reader.state.value} CALLS=${link.calls} SEARCHED=${link.searched}" }; delay(5); frames(1) }
        frames()
    }

    private fun ComponentRig.shows(label: String) = all(label).isNotEmpty()
    private suspend fun ComponentRig.awaitShown(label: String) = until("'$label' on the screen") { shows(label) }

    @Test fun anOlderAnswerNeverReplacesANewerOne() {
        page("hosting", "Hosting", "smlouva")
        page("faktury", "Faktury", "smlouvy a faktury")
        val slow = CompletableDeferred<Unit>()
        link.whileFinding = { if (it == "smlouva") slow.await() }
        screen {
            awaitShown("Naposledy změněné")
            type("smlouva")
            until("the first search is on its way") { "smlouva" in link.searched }
            type("faktury")
            until("the newer answer") { reader.state.value.foundFor == "faktury" }
            slow.complete(Unit)
            repeat(20) { delay(5); frames(1) }
            assertEquals("faktury", reader.state.value.foundFor)
            assertEquals(listOf("Faktury"), reader.state.value.found!!.docs.map { it.title })
            assertFalse(shows("Hosting"))
        }
    }

    @Test fun typingIsAskedOnceItRests() = screen {
        awaitShown("Naposledy změněné")
        "kolik".indices.forEach { reader.type("kolik".take(it + 1)) }
        until("asked") { reader.state.value.foundFor == "kolik" }
        assertEquals(listOf("", "kolik"), link.searched)
    }

    @Test fun backThroughThreeLinkedDocumentsReturnsToTheSamePlaces() {
        page("a", "Dokument A", filler("Áčko") + "\n\n[dál na béčko](/doc/b)\n\n" + filler("Áčko potom"))
        page("b", "Dokument B", filler("Béčko", 25) + "\n\n[dál na céčko](${url("c")})\n\n" + filler("Béčko potom"))
        page("c", "Dokument C", filler("Céčko"))
        screen {
            awaitShown("Naposledy změněné")
            click("Dokument A")
            awaitShown("Áčko, odstavec 1.")
            suspend fun follow(label: String): Pair<Int, Int> {
                val entry = reader.current!!
                val at = (entry.page as WikiPage.Loaded).parts.blocks.indexOfFirst { label in it }
                entry.list.scrollToItem(at - 2, 7)
                frames()
                val place = entry.list.firstVisibleItemIndex to entry.list.firstVisibleItemScrollOffset
                tapText(label)
                return place
            }
            val a = follow("dál na béčko")
            awaitShown("Béčko, odstavec 1.")
            val b = follow("dál na céčko")
            awaitShown("Céčko, odstavec 1.")
            click("Zpět")
            awaitShown("dál na céčko")
            assertEquals(b, reader.current!!.list.firstVisibleItemIndex to reader.current!!.list.firstVisibleItemScrollOffset)
            click("Zpět")
            awaitShown("dál na béčko")
            assertEquals(a, reader.current!!.list.firstVisibleItemIndex to reader.current!!.list.firstVisibleItemScrollOffset)
            // the texts are still there: nothing was read again
            assertEquals(listOf("a", url("b"), url("c")), link.fetched)
            click("Zpět")
            awaitShown("Naposledy otevřené")
            assertEquals(0, left)
            click("Zpět")
            assertEquals(1, left)
        }
    }

    @Test fun aDocumentOfAnAnswerOpensAtItsHeadingAndBackLeaves() {
        page("a", "Smlouvy", filler("Úvod") + "\n\n## Výpovědní lhůta\n\nTři měsíce.\n\n" + filler("Zbytek"))
        assistant.reader.openFromOutside(url("a") + "#h-x", "Výpovědní lhůta")
        screen {
            awaitShown("Tři měsíce.")
            assertTrue(reader.current!!.list.firstVisibleItemIndex > 30)
            assertEquals(listOf(url("a")), link.fetched)
            click("Zpět")
            assertEquals(1, left)
        }
    }

    @Test fun aLinkToAnotherHostGoesOnlyToTheBrowser() {
        page("a", "Odkazy", "[jinam](https://evil.example.org/doc/a)\n\n[soubor](/api/attachments.redirect?id=1)\n\n[skript](javascript:alert)\n\n![nákres](/api/x.png)\n\n| sloupec |\n|---|\n| [v tabulce](file:///etc/passwd) |")
        screen {
            click("Odkazy")
            awaitShown("jinam")
            tapText("jinam")
            tapText("soubor")
            tapText("skript")
            tapText("nákres")
            assertEquals(
                listOf("https://evil.example.org/doc/a", "https://wiki.example.com/api/attachments.redirect?id=1", "https://wiki.example.com/api/x.png"),
                outside,
            )
            assertEquals(listOf("a"), link.fetched)
        }
    }

    @Test fun whereALinkLeads() {
        val wiki = "https://wiki.example.com"
        assertEquals(WikiLinkTarget.Doc("$wiki/doc/b-1", "h-nadpis"), wikiTarget("/doc/b-1#h-nadpis", wiki))
        assertEquals(WikiLinkTarget.Anchor("h-čeština"), wikiTarget("#h-%C4%8De%C5%A1tina", wiki))
        for (other in listOf("https://evil.example.org/doc/a", "https://wiki.example.com.evil.example.org/doc/a", "http://wiki.example.com/doc/a", "https://wiki.example.com:444/doc/a")) {
            assertEquals(WikiLinkTarget.Outside(other), wikiTarget(other, wiki), other)
        }
        for (no in listOf("https://wiki.example.com@evil.example.org/doc/a", "javascript:alert(1)", "file:///etc/passwd", "intent://x", "//evil.example.org/doc/a", "doc/a", "https://a b")) {
            assertEquals(WikiLinkTarget.Refused, wikiTarget(no, wiki), no)
        }
        assertEquals(WikiLinkTarget.Refused, wikiTarget("/doc/a", null))
    }

    @Test fun htmlAndScriptsStayText() {
        page("a", "Data", "<script>alert(1)</script>\n\nPřed <b onclick=x>tučně</b> po.\n\n```\n![kód](/x.png)\n```")
        screen {
            click("Data")
            awaitShown("<script>alert(1)</script>")
            assertTrue(shows("<b onclick=x>tučně</b>"))
            assertTrue(shows("![kód](/x.png)"))
        }
    }

    @Test fun theContentsAndTheJumpToAHeading() {
        val parts = splitWikiDocument("# Přehled\n\nx\n\n## Žluťoučký kůň\n\na\n\n## Platby\n\nb\n\n## Platby\n\nc\n\n- jedna\n\n```\n# ne\n```\n\nPodtržený\n---")
        assertEquals(listOf("Přehled", "Žluťoučký kůň", "Platby", "Platby", "Podtržený"), parts.headings.map { it.text })
        val blocks = parts.headings.map { it.block }
        assertEquals(blocks[1], headingBlock(parts, "Žluťoučký kůň"))
        assertEquals(blocks[1], headingBlock(parts, "## **Žluťoučký** kůň"))
        assertEquals(blocks[1], headingBlock(parts, "h-zlutoucky-kun"))
        assertEquals(blocks[2], headingBlock(parts, "Platby"))
        assertEquals(blocks[3], headingBlock(parts, "h-platby-1"))
        assertEquals(null, headingBlock(parts, "Není tu"))
        assertEquals(null, headingBlock(parts, ""))
        page("a", "Dlouhý", filler("Začátek") + "\n\n## Cíl cesty\n\nTady.\n\n" + filler("Konec"))
        screen {
            click("Dlouhý")
            awaitShown("Začátek, odstavec 1.")
            click("Obsah")
            click("Cíl cesty")
            awaitShown("Tady.")
        }
    }

    @Test fun aLongListAndReferenceLinksSurviveTheCutting() {
        val md = (1..300).joinToString("\n") { "$it. položka číslo $it se [značkou][z]" } + "\n\n[z]: /doc/znacka"
        val parts = splitWikiDocument(md)
        assertTrue(parts.blocks.size > 3)
        assertTrue(parts.blocks.all { "[značkou](/doc/znacka)" in it && "[z]" !in it })
        assertTrue(parts.blocks[1].first().isDigit() && !parts.blocks[1].startsWith("1."))
        // too costly for the parser: still cut into pieces, with its headings
        val bad = splitWikiDocument("## Nadpis\n\n" + "[".repeat(2000) + "\n\n" + filler("x", 400))
        assertEquals(listOf("Nadpis"), bad.headings.map { it.text })
        assertTrue(bad.blocks.size > 3)
    }

    @Test fun recentlyOpenedKeepsIdsAndTitlesOnly() {
        repeat(12) { page("d$it", "Dokument $it", "TAJNÝ OBSAH $it") }
        screen {
            repeat(12) { reader.open("d$it"); until("read") { reader.current!!.page is WikiPage.Loaded } }
            reader.open("d5")
            until("read") { reader.current!!.page is WikiPage.Loaded }
        }
        assertEquals(listOf("d5", "d11", "d10"), reader.state.value.recent.take(3).map { it.id })
        assertEquals(10, reader.state.value.recent.size)
        assertFalse("OBSAH" in stored)
        // another run of the app reads the same
        assertEquals(reader.state.value.recent, newAssistant().reader.state.value.recent)
    }

    @Test fun goneOfflineCutAndWordsOnlyAreSaid() {
        page("a", "Zkrácený", "Začátek.", cut = true)
        page("b", "Smazaný", "x")
        link.words = true
        screen {
            click("Smazaný")
            awaitShown("x")
            click("Zpět")
            link.pages.remove("b")
            awaitShown("Naposledy otevřené")
            reader.open("b")
            awaitShown("Dokument už ve wiki není.")
            assertEquals(emptyList(), reader.state.value.recent)
            click("Zpět")
            type("začátek")
            awaitShown("Hledáno podle slov.")
            link.loseAnswers = 1
            click("Zkrácený")
            awaitShown("Bez spojení se serverem.")
            click("Zkusit znovu")
            awaitShown("Dokument je zkrácený, konec je jen v prohlížeči.")
            click("Otevřít v prohlížeči")
            assertEquals(listOf(url("a")), outside)
        }
    }

    @Test fun aFailedOrGoneDocumentStillLeadsToTheBrowser() {
        page("a", "Nedošlý", "x")
        screen {
            awaitShown("Naposledy změněné")
            link.loseAnswers = 1
            click("Nedošlý")
            awaitShown("Bez spojení se serverem.")
            click("Otevřít v prohlížeči")
            click("Zpět")
            link.pages.clear()
            reader.open("zzz", url = url("zzz"))
            awaitShown("Dokument už ve wiki není.")
            click("Otevřít v prohlížeči")
            assertEquals(listOf(url("a"), url("zzz")), outside)
        }
    }

    @Test fun referencesAreResolvedOnceAndCannotGrowTheDocument() {
        val long = "https://example.com/" + "a".repeat(1_900)
        val grown = splitWikiDocument("[x][d]\n\n".repeat(500) + "\n\n[d]: $long")
        assertTrue(grown.blocks.sumOf { it.length } < 200_000, "${grown.blocks.sumOf { it.length }}")
        val huge = splitWikiDocument("[x][d]\n\n[d]: https://example.com/" + "a".repeat(3_000))
        // too long to be a link: the reference stays as written and the address stays as text
        assertEquals("[x][d]", huge.blocks.first())
        assertTrue(huge.blocks.drop(1).single().startsWith("\\[d]: https://example.com/aaa"))
    }

    @Test fun imagesOfEveryKindAreLinksAndCodeIsLeftAlone() {
        val parts = splitWikiDocument(
            "![a](/x.png) ![][r] ![dva][r]\n\n[![nákres](/s.png)](/doc/b) [![r][r]][r]\n\n`![v kódu](/y.png)`\n\n- bod\n\n      ![odsazený](/z.png)\n\n[r]: /i.png",
        )
        val all = parts.blocks.joinToString("\n")
        assertEquals("[a](/x.png) [obrázek](/i.png) [dva](/i.png)", parts.blocks[0])
        assertEquals("[nákres](/doc/b) [r](/i.png)", parts.blocks[1])
        assertTrue("`![v kódu](/y.png)`" in all && "![odsazený](/z.png)" in all, all)
    }

    @Test fun contentsTakeTheHeadingsWordsFromTheParser() {
        val parts = splitWikiDocument("## C#\n\n## Ceny &amp; sazby ##\n\n## [Wiki](https://en.example.org/wiki/A_(b)) a `kód` **dnes**\n\n##\n\n## F\\# [1]")
        assertEquals(listOf("C#", "Ceny & sazby", "Wiki a kód dnes", "F# [1]"), parts.headings.map { it.text })
        assertEquals(parts.headings[1].block, headingBlock(parts, "Ceny &amp; sazby"))
    }

    @Test fun addressesAsPeopleWriteThem() {
        val wiki = "https://wiki.example.com"
        assertEquals(WikiLinkTarget.Outside("https://www.example.org/a"), wikiTarget("www.example.org/a", wiki))
        assertEquals(WikiLinkTarget.Outside("https://example.org/a%7Cb?q=%7Bx%7D&p=100%25&r=%20"), wikiTarget("https://example.org/a|b?q={x}&p=100%&r=%20", wiki))
    }

    @Test fun aRefusedLinkAndAMissingHeadingAreSaid() {
        page("a", "Odkazy", "[skript](javascript:alert) [kotva](#h-neni)")
        screen {
            click("Odkazy")
            awaitShown("skript")
            tapText("skript")
            awaitShown("Tenhle odkaz appka neotvírá.")
            tapText("kotva")
            awaitShown("Nadpis v dokumentu není.")
            reader.open("a", "Taky není")
            awaitShown("Nadpis v dokumentu není.")
            assertEquals(null, reader.current!!.jump)
        }
    }

    @Test fun aSecondTapWhileTheDocumentLoadsAddsNothing() {
        page("a", "Pomalý", "x")
        val held = CompletableDeferred<Unit>()
        link.whileRunning = { if (it == "wiki-doc") held.await() }
        reader.start()
        repeat(3) { reader.open("a") }
        assertEquals(1, reader.state.value.stack.size)
        held.complete(Unit)
    }

    @Test fun noticesAreQuotesWithoutTheirMarkers() {
        val parts = splitWikiDocument(":::info\nPozor na *tohle*.\n\nA druhé.\n:::\n\n```\n:::tip\n```")
        assertTrue(parts.blocks[0].startsWith("> Pozor") && "> A druhé." in parts.blocks[0], parts.blocks[0])
        assertEquals("```\n:::tip\n```", parts.blocks[1])
        assertEquals(2, parts.blocks.size)
    }

    private val rows = "| číslo | název |\n|---|---|\n" + (1..1500).joinToString("\n") { "| $it | " + (if (it == 900) "ta nejdelší hodnota ze všech" else "x") + " |" }

    @Test fun aLongTableIsCutWithItsHeaderAndTheColumnsLineUp() {
        val parts = splitWikiDocument(rows)
        assertEquals(30, parts.blocks.size)
        assertTrue(parts.blocks.all { it.startsWith("| číslo | název |\n|---|---|\n|") && it.lines().size == 52 })
        assertEquals(1, parts.tables.values.map { it.measure }.distinct().size)
        page("a", "Tabulka", rows)
        screen {
            click("Tabulka")
            awaitShown("číslo")
            // two pieces on the screen at once: the second column starts at the same place in both
            reader.current!!.list.scrollToItem(1, 0)
            var at = emptyList<Float>()
            until("two headers") {
                at = all("název", merged = false).filter { it.size.height > 0 }.map { it.positionInRoot.x }
                if (at.size < 2) reader.current!!.list.dispatchRawDelta(300f)
                at.size >= 2
            }
            assertEquals(1, at.distinct().size, "$at")
        }
    }

    @Test fun longQuotesNestedListsCodeAndParagraphsAreCutToo() {
        val quote = splitWikiDocument((1..200).joinToString("\n>\n") { "> odstavec $it " + "slovo ".repeat(10) })
        assertTrue(quote.blocks.size > 3 && quote.blocks.all { it.startsWith(">") })
        val nested = splitWikiDocument("- nahoře\n" + (1..300).joinToString("\n") { "  - vnořený bod $it " + "slovo ".repeat(5) })
        assertTrue(nested.blocks.size > 3, "${nested.blocks.size}")
        assertTrue(nested.blocks.drop(1).all { it.startsWith("- vnořený") })
        assertTrue((1 until nested.blocks.size).all { nested.depths[it] == 1 })
        val code = splitWikiDocument("```sh\n" + (1..900).joinToString("\n") { "echo $it" } + "\n```")
        assertTrue(code.blocks.size > 2 && code.blocks.all { it.startsWith("```sh\n") && it.endsWith("\n```") })
        val one = splitWikiDocument("slovo ".repeat(10_000))
        assertTrue(one.cut == setOf(0) && one.blocks.single().length < 13_000)
        page("a", "Dlouhý", "slovo ".repeat(10_000))
        screen {
            click("Dlouhý")
            awaitShown("Dlouhý")
            until("loaded") { reader.current?.page is WikiPage.Loaded }
            reader.current!!.list.scrollToItem(1, 100_000)
            awaitShown("Tady je text zkrácený")
        }
    }

    @Test fun theDocumentBehindTheContentsIsNotRead() {
        page("a", "Dok", "## Kapitola\n\nText pod tím.")
        screen {
            click("Dok")
            awaitShown("Text pod tím.")
            click("Obsah")
            assertFalse(shows("Text pod tím."))
            click("Kapitola")
            awaitShown("Text pod tím.")
        }
    }

    /** What is found and for what change as one: no reader of the state sees one without the other. */
    @Test fun everyStateOfASearchIsWhole() {
        page("h", "hosting", "x")
        page("f", "faktury", "x")
        val seen = java.util.concurrent.ConcurrentLinkedQueue<com.clauderemote.voice.assistant.WikiUi>()
        val watch = scope.launch(Dispatchers.Unconfined) { reader.state.collect { seen += it } }
        screen {
            for (q in listOf("hosting", "faktury")) {
                type(q)
                until("found $q") { reader.state.value.foundFor == q }
            }
        }
        watch.cancel()
        assertTrue(seen.filter { it.foundFor.isNotEmpty() }.all { ui -> ui.found!!.docs.single().title == ui.foundFor })
    }

    @Test fun theSearchByMeaningGoesOnlyOnATapAndKeepsTheWordsMeanwhile() {
        page("h", "Hosting", "smlouva")
        link.words = true
        val held = CompletableDeferred<Unit>()
        screen {
            awaitShown("Naposledy změněné")
            type("smlouva")
            awaitShown("Hledat i podle významu")
            assertEquals(emptyList(), link.deep)
            link.busy = true
            click("Hledat i podle významu")
            awaitShown("Model je zaneprázdněný, zkus to za chvíli.")
            assertTrue(shows("Hosting"))
            link.busy = false
            link.whileFinding = { if (it.startsWith("deep:")) held.await() }
            click("Hledat i podle významu")
            awaitShown("Hledám i podle významu")
            assertTrue(shows("Hosting"))
            held.complete(Unit)
            until("replaced") { reader.state.value.found?.words == false }
            assertFalse(shows("Hledáno podle slov."))
            assertEquals(listOf("smlouva", "smlouva"), link.deep)
            // nothing found: the button is there all the same
            type("nic takového")
            awaitShown("Nic jsem nenašel.")
            assertTrue(shows("Hledat i podle významu"))
        }
    }

    @Test fun typingDropsASearchByMeaningOnItsWay() {
        page("h", "Hosting", "smlouva")
        page("f", "Faktury", "faktury")
        link.words = true
        val held = CompletableDeferred<Unit>()
        link.whileFinding = { if (it.startsWith("deep:")) held.await() }
        screen {
            awaitShown("Naposledy změněné")
            type("smlouva")
            until("words") { reader.state.value.foundFor == "smlouva" }
            click("Hledat i podle významu")
            type("faktury")
            until("newer") { reader.state.value.foundFor == "faktury" }
            held.complete(Unit)
            repeat(20) { delay(5); frames(1) }
            assertEquals(listOf("Faktury"), reader.state.value.found!!.docs.map { it.title })
            assertFalse(reader.state.value.deepening)
        }
    }

    @Test fun theServersHeadingsAreComparedByLettersAndDigits() {
        val parts = splitWikiDocument("## Úvod\n\nx\n\n## 2) Ceny – *od* ledna!\n\ny")
        assertEquals(parts.headings[1].block, headingBlock(parts, "2 ceny od ledna"))
        page("a", "Dok", filler("Začátek") + "\n\n## Jiný")
        screen {
            reader.open("a", "Takový není")
            awaitShown("Nadpis v dokumentu není.")
            assertEquals(0, reader.current!!.list.firstVisibleItemIndex)
        }
    }

    @Test fun withoutAnIndexADocumentIsStillReadAndTheSearchSaysWhy() {
        link.wiki = false
        link.noIndex = "Wiki ještě není zaindexovaná."
        page("a", "Smlouvy", "Tři měsíce.")
        stored = """[{"id":"a","title":"Smlouvy"}]"""
        screen {
            awaitShown("Wiki ještě není zaindexovaná.")
            click("Smlouvy")
            awaitShown("Tři měsíce.")
        }
        kotlinx.coroutines.runBlocking { assistant.refresh().await() }
        val overview = assistant.overview.value!!
        assertTrue(overview.wikiRead && !overview.wiki)
        assertEquals("https://wiki.example.com", overview.wikiUrl)
    }

    @Test fun aZoomedPieceShowsTheWholeTableAndSaysWhichRows() {
        page("a", "Tabulka", rows)
        screen {
            click("Tabulka")
            awaitShown("číslo")
            click("⤢")
            awaitShown("Řádky 1–300 z 1500")
            assertTrue(shows("200"), "rows of other pieces")
        }
    }

    @Test fun aSearchByMeaningThatCameBackByWordsSaysSo() {
        page("h", "Hosting", "smlouva")
        link.words = true
        screen {
            awaitShown("Naposledy změněné")
            type("smlouva")
            awaitShown("Hledat i podle významu")
            link.meaningBroken = true
            click("Hledat i podle významu")
            awaitShown("Hledání podle významu teď nejde.")
        }
    }

    /** The field has its own text: the reader's comes back a frame later and would take an input method's composition. */
    @Test fun whatIsBeingComposedInTheSearchFieldStays() = screen {
        awaitShown("Naposledy změněné")
        type("sm")
        val before = field().config[SemanticsProperties.EditableText]
        field().config[SemanticsActions.SetSelection].action!!.invoke(1, 1, false)
        frames()
        assertEquals(before, field().config[SemanticsProperties.EditableText])
        assertEquals(TextRange(1), field().config[SemanticsProperties.TextSelectionRange])
    }

    /** What the renderer itself draws: the numbers of the document, not its own counting. */
    @Test fun theWrittenNumbersAreOnTheScreen() {
        page(
            "a", "Čísla",
            "12. ledna\n24. ledna\n\ntext\n\n5. 1. 2027\n12. 1. 2027\n\ntext\n\n- termíny:\n  12. prosince\n  24. prosince\n\ntext\n\n" +
                "31. konec roku\n1. ledna\n\ntext\n\n- Krok B\n  1. c\n  2. d\n\n:::info\n7. a\n8. b\n\nmezi\n\n1. zas\n:::",
        )
        screen(h = 2000) {
            click("Čísla")
            awaitShown("ledna")
            val drawn = texts().map { it.trim() }
            for (n in listOf("12.", "24.", "5.", "31.", "7.", "8.")) assertTrue(n in drawn, "$n in $drawn")
            // "5. 1. 2027" and "12. 1. 2027" are each a number inside a number; then "1. ledna" and the notice's
            assertEquals(5, drawn.count { it == "1." }, "$drawn")
            assertEquals(2, drawn.count { it == "12." } - 1, "$drawn")
        }
    }

    @Test fun aSplitterThatThrowsStillShowsTheDocument() {
        reader.splitter = { throw IndexOutOfBoundsException("splitter") }
        page("b", "Rozbitý", "1. první řádek")
        screen {
            click("Rozbitý")
            awaitShown("první řádek")
        }
    }

    private val acts = ArrayList<Pair<String, String?>>()

    private fun answerPanel(act: suspend ComponentRig.() -> Unit) = ComponentRig.run(
        500, 1200,
        content = {
            Box(Modifier.fillMaxSize().background(CRTheme.colors.bg)) {
                VoicePanel(
                    assistant, FakeVoiceCapture(), emptyList(), VoiceWikiUiTest.NoActs, onTasks = {}, clock = { now }, onOpenUrl = { outside += it },
                    onWiki = { left++ }, onWikiDoc = { u, h -> acts += u to h },
                )
            }
        },
        test = act,
    )

    @Test fun aDocumentOfAnAnswerOpensInTheApp() {
        link.docs = listOf(FakeVoiceLink.FakeDoc("Smlouvy", url("a"), heading = "Výpovědní lhůta"))
        assistant.write(question = true)
        assistant.ask("kolik")
        answerPanel {
            awaitShown("Procházet wiki")
            awaitShown("1. Smlouvy")
            click("1. Smlouvy")
            assertEquals(listOf(url("a") to "Výpovědní lhůta"), acts.toList())
            assertEquals(emptyList(), outside)
        }
    }

    @Test fun aServerWithoutReadingBehavesAsBefore() {
        link.wikiRead = false
        link.docs = listOf(FakeVoiceLink.FakeDoc("Smlouvy", url("a"), heading = "Výpovědní lhůta"))
        assistant.write(question = true)
        assistant.ask("kolik")
        answerPanel {
            awaitShown("1. Smlouvy")
            until("the address is known") { assistant.overview.value?.wikiUrl != null }
            assertFalse(shows("Procházet wiki"))
            click("1. Smlouvy")
            assertEquals(listOf(url("a")), outside)
            assertEquals(emptyList(), acts.toList())
        }
    }
}
