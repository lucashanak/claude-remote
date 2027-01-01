package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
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
        while (!ok()) { check(System.nanoTime() < end) { "$what did not happen: ${texts()}" }; delay(5); frames(1) }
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
            until("the newer answer") { reader.foundFor == "faktury" }
            slow.complete(Unit)
            repeat(20) { delay(5); frames(1) }
            assertEquals("faktury", reader.foundFor)
            assertEquals(listOf("Faktury"), reader.found!!.docs.map { it.title })
            assertFalse(shows("Hosting"))
        }
    }

    @Test fun typingIsAskedOnceItRests() = screen {
        awaitShown("Naposledy změněné")
        "kolik".indices.forEach { reader.type("kolik".take(it + 1)) }
        until("asked") { reader.foundFor == "kolik" }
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
        assertTrue(parts.blocks.all { "[z]: /doc/znacka" in it })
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
        assertEquals(listOf("d5", "d11", "d10"), reader.recent.take(3).map { it.id })
        assertEquals(10, reader.recent.size)
        assertFalse("OBSAH" in stored)
        // another run of the app reads the same
        assertEquals(reader.recent, newAssistant().reader.recent)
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
            assertEquals(emptyList(), reader.recent)
            click("Zpět")
            type("začátek")
            awaitShown("Model byl zaneprázdněný, hledáno jen podle slov.")
            link.loseAnswers = 1
            click("Zkrácený")
            awaitShown("Bez spojení se serverem.")
            click("Zkusit znovu")
            awaitShown("Dokument je zkrácený, konec je jen v prohlížeči.")
            click("Otevřít v prohlížeči")
            assertEquals(listOf(url("a")), outside)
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
