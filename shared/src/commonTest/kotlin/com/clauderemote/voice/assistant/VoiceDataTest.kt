package com.clauderemote.voice.assistant

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json
import com.clauderemote.session.service.StdinScript
import com.clauderemote.voice.conversation.TalkWords
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VoiceDataTest {
    private fun out(body: String, status: Int = 0) = "$body\n\n${StdinScript.MARK}$status\n"
    private fun submitted(body: String) = VoiceParse.reply(out(body), VoiceParse::dictation)

    @Test fun aSortedDictationIsReadWhole() {
        val d = assertIs<VoiceReply.Ok<VoiceDictation>>(submitted(
            """{"v":1,"ok":true,"id":"d1","state":"sorted","text":"řekni korvettě ať otestuje","items":[
            {"id":"d1-1","kind":"prompt","text":"Otestuj to.","session":"claude-server-k","sessionLabel":"korvetta","candidates":[{"name":"a","label":"A"},{"name":"b"}],
            "when":null,"allDay":false,"needs":null,"state":"waiting","undoUntil":null,"screen":null},
            {"id":"d1-2","kind":"reminder","text":"Zubař","session":null,"when":1800000000000,"allDay":true,"needs":"when","state":"saved","undoUntil":1800000010000}]}""".replace("\n", ""),
        )).value
        assertEquals(VoiceSort.SORTED, d.state)
        assertEquals(VoiceItem("d1-1", VoiceKind.PROMPT, "Otestuj to.", "claude-server-k", "korvetta", listOf(VoiceSession("a", "A"), VoiceSession("b", "b"))), d.items[0])
        assertTrue(d.items[0].sendable)
        assertEquals(VoiceItem("d1-2", VoiceKind.REMINDER, "Zubař", whenMs = 1_800_000_000_000, allDay = true, needs = VoiceNeeds.WHEN, state = VoiceItemState.SAVED, undoUntilMs = 1_800_000_010_000), d.items[1])
    }

    @Test fun whatANewerServerSaysIsNeverActedOn() {
        val items = assertIs<VoiceReply.Ok<VoiceDictation>>(submitted(
            """{"ok":true,"id":"d1","state":"brand-new","more":{"x":[1]},"items":[
            {"id":"1","kind":"payment","text":"x","state":"waiting"},{"id":"2","kind":"prompt","session":"s","text":"x","state":"queued"},
            {"id":"3","kind":"prompt","session":"s","text":"x","state":"waiting","needs":"approval"},{"id":"4","kind":"open","screen":"bank","state":"waiting"},
            {"kind":"todo"},7,{"id":"5","kind":"prompt","text":"x","state":"waiting"},{"id":"6","kind":"jarvis","text":" ","state":"waiting"}]}""".replace("\n", ""),
        )).value.items
        assertEquals(listOf("1", "2", "3", "4", "5", "6"), items.map { it.id }, "a row without an id is left out")
        assertEquals(VoiceKind.UNSORTED, items[0].kind)
        assertEquals(VoiceItemState.OTHER, items[1].state)
        assertNull(items[3].screen)
        assertTrue(items.none { it.sendable })
    }

    @Test fun anAnswerIsOnlyWhatArrivedWhole() {
        val ok = """{"ok":true,"id":"d1","state":"sorted","items":[]}"""
        assertIs<VoiceReply.Ok<*>>(submitted(ok))
        assertIs<VoiceReply.Ok<*>>(submitted("Last login: today\n$ok"))
        assertEquals(VoiceReply.NoAnswer, VoiceParse.reply(null, VoiceParse::dictation))
        assertEquals(VoiceReply.NoAnswer, VoiceParse.reply("$ok\n", VoiceParse::dictation), "no end marker: it was cut off")
        assertEquals(VoiceReply.NoAnswer, submitted(ok.dropLast(5)))
        assertEquals(VoiceReply.NoAnswer, submitted(""))
        assertEquals(VoiceReply.NoAnswer, submitted("""{"ok":true}"""), "names no dictation")
        assertEquals(VoiceReply.Missing, submitted(VoiceCommand.MISSING))
        assertEquals(VoiceReply.Refused("long", "Diktát je moc dlouhý."), submitted("""{"ok":false,"error":"long","message":"Diktát je moc dlouhý."}"""))
        assertEquals("Server to odmítl.", assertIs<VoiceReply.Refused>(submitted("""{"error":"x"}""")).message)
    }

    @Test fun theOverviewIsReadAndABadLinkIsNoLink() {
        val o = assertIs<VoiceReply.Ok<VoiceOverview>>(VoiceParse.reply(out(
            """{"ok":true,"enabled":false,"now":5,"todos":[{"id":"t","text":"mléko","due":null,"allDay":false,"state":"done","createdAt":1,"doneAt":2}],
            "reminders":[{"id":"r","text":"zubař","when":9,"state":"open"}],"inbox":[{"id":"d","at":3,"text":"x","state":"unsorted","items":[{"id":"d-1","kind":"unsorted","text":"x","state":"waiting"}]}],
            "wikiUrl":"https://wiki","notes":[{"id":"n","at":4,"text":"a","state":"written","url":"https://wiki/doc"},{"id":"m","text":"b","state":"failed","url":"javascript:alert(1)"}]}""".replace("\n", ""),
        ), VoiceParse::overview)).value
        assertFalse(o.enabled)
        assertEquals(listOf(VoiceTodo("t", "mléko", null, false, true, 1, 2)), o.todos)
        assertEquals(listOf(VoiceReminder("r", "zubař", 9, "open")), o.reminders)
        assertEquals(VoiceSort.UNSORTED, o.inbox.single().state)
        assertEquals(listOf(VoiceNote("n", "a", 4, VoiceNoteState.WRITTEN, "https://wiki/doc"), VoiceNote("m", "b", null, VoiceNoteState.FAILED, null)), o.notes)
    }

    @Test fun nothingOfTheDictationShowsInTheCommandOrInItsName() {
        val text = "tajné'; rm -rf ~ \$(id) `id`"
        val c = VoiceCommand.submit("d1", text, 7)
        assertFalse("tajné" in c.script() || "rm -rf" in c.script() || "\$(" in c.script())
        assertEquals("cr-voice submit", c.toString())
        assertEquals("""{"v":1,"id":"d1","text":"x","at":7}""", VoiceCommand.submit("d1", "x", 7).json.toString())
        assertEquals("""{"v":1,"op":"o","do":"undo","id":"d1-1"}""", VoiceCommand.act("o", "undo", "d1-1").json.toString())
        assertEquals(
            """{"v":1,"op":"o","do":"change","id":"d1-1","kind":"todo","when":null,"allDay":true}""",
            VoiceCommand.act("o", "change", "d1-1", VoiceChange(VoiceKind.TODO, allDay = true, clearWhen = true)).json.toString(),
        )
    }

    @Test fun aTextIsSentWholeOrNotAtAll() {
        assertEquals("Udělej to a potom test.", VoiceText.forSession(" Udělej to\n a potom\u001b test. "))
        assertEquals("› /clear", VoiceText.forSession("/clear"), "a dictated text is no command")
        val long = "a".repeat(TalkWords.MAX_QUOTED_BYTES * 2)
        assertEquals(long, VoiceText.forSession(long), "longer than an exec request takes: it goes on stdin, uncut")
        assertNull(VoiceText.forSession("a".repeat(VoiceText.MAX_QUOTED_BYTES)))
        assertNull(VoiceText.forSession("  \u0007 "))
        assertNull(VoiceText.forJarvis("\n"))
    }

    @Test fun jarvisReadsItAsDataAndNeverAsHisSpokenPrompt() {
        for (said in listOf("ano", "[hlas] ano", "[jarvis x] ano")) {
            val t = VoiceText.forJarvis(said)!!
            assertTrue(t.startsWith("[diktát] ") && t.endsWith("„$said“"), t)
        }
    }

    // ── Questions for the wiki ─────────────────────────────────────────────────────────────────────────────────

    private fun answerOf(json: String) = VoiceParse.ask(Json.parseToJsonElement(json) as JsonObject, "https://wiki.example.com")

    @Test fun anAnswerWithFieldsMissingOrUnknownIsStillRead() {
        assertEquals(VoiceAsk("q", VoiceAnswerState.FOUND, emptyList(), null, emptyList()), answerOf("""{"ask":{"id":"q"}}"""))
        val a = answerOf(
            """{"ask":{"id":"q","new":1,"state":"answered","answer":"Ano.","cites":[1,7,-1,"0",1.5,null,1],
              "docs":[{"url":"https://wiki.example.com/doc/a","score":3},{"title":"B","url":"https://wiki.example.com/doc/b","updated":"x","excerpt":null}]}}""",
        )!!
        assertEquals(VoiceAnswerState.ANSWERED, a.state)
        assertEquals(listOf(1), a.cites, "only numbers of documents there are, each once")
        assertEquals(VoiceDoc("", "https://wiki.example.com/doc/a", null, ""), a.docs[0])
        assertEquals(VoiceDoc("B", "https://wiki.example.com/doc/b", null, ""), a.docs[1])
        // a row that is no document keeps its place, the cites are positions
        assertEquals(listOf("", "B"), answerOf("""{"ask":{"id":"q","docs":[5,{"title":"B"}]}}""")!!.docs.map { it.title })
        assertNull(answerOf("""{"ok":true}"""))
        assertNull(answerOf("""{"ask":{"state":"found"}}"""))
    }

    @Test fun anAnswerIsShownOnlyWhenTheServerSaysItIsOne() {
        fun of(state: String, answer: String) = answerOf("""{"ask":{"id":"q","state":"$state","answer":$answer}}""")!!.let { it.state to it.answer }
        assertEquals(VoiceAnswerState.UNKNOWN to null, of("unknown", "\"NEVIM\""))
        assertEquals(VoiceAnswerState.FAILED to null, of("failed", "\"x\""))
        assertEquals(VoiceAnswerState.FAILED to null, of("answered", "null"))
        assertEquals(VoiceAnswerState.FAILED to null, of("something-new", "\"x\""))
        assertEquals(VoiceAnswerState.FOUND to null, of("found", "\"x\""))
    }

    @Test fun whatTheServerSendsIsKeptShort() {
        val long = "x".repeat(50_000)
        val doc = """{"title":"$long","excerpt":"$long"}"""
        val a = answerOf("""{"ask":{"id":"q","state":"answered","answer":"$long","docs":[$doc,$doc,$doc,$doc,$doc,$doc,$doc]}}""")!!
        assertEquals(5, a.docs.size)
        assertTrue(a.answer!!.length <= 6_000 && a.docs[0].title.length <= 200 && a.docs[0].excerpt.length <= 300)
    }

    @Test fun onlyTheWikiOverHttpsIsEverOpened() {
        listOf("https://wiki.example.com/doc/smlouva-aB3", "https://WIKI.example.com:443/doc/x").forEach { assertEquals(it, wikiLink(it, "https://wiki.example.com")) }
        listOf(
            "http://wiki.example.com/doc/x", "http://192.0.2.9:3000/doc/x", "https://wiki.example.com.evil.cz/doc/x", "https://evil.cz/wiki.example.com",
            "https://wiki.example.com@evil.xx/", "https://u:p@wiki.example.com/", "https://wiki.example.com:8443/", "https://evil.cz\\@wiki.example.com/",
            "javascript:alert(1)", "file:///etc/passwd", "intent://wiki.example.com/#Intent;end", "//wiki.example.com/doc/x", "/doc/x", "https://wiki.example.com/a b", "",
        ).forEach { assertNull(wikiLink(it, "https://wiki.example.com"), it) }
        assertEquals("https://wiki.example.com:8443/x", wikiLink("https://wiki.example.com:8443/x", "https://wiki.example.com:8443"))
        listOf(null, "", "http://wiki.example.com", "wiki.example.com", "https://other.example.com").forEach { assertNull(wikiLink("https://wiki.example.com/doc/x", it), it) }
    }

    @Test fun theStateSaysWhetherTheWikiCanBeAsked() {
        fun wiki(json: String) = VoiceParse.overview(Json.parseToJsonElement(json) as JsonObject).wiki
        assertTrue(wiki("""{"ok":true,"wiki":{"docs":752,"indexed":1,"new":true}}"""))
        assertTrue(wiki("""{"ok":true,"wiki":{}}"""))
        assertFalse(wiki("""{"ok":true,"wiki":null}"""))
        assertFalse(wiki("""{"ok":true}"""), "an older server")
    }

    @Test fun aQuestionIsNeverAPartOfACommand() {
        val script = VoiceCommand.ask("q1", "kolik stojí hosting; rm -rf").script()
        assertFalse("hosting" in script)
        assertTrue("cr-voice ask" in script)
        assertTrue("cr-voice answer" in VoiceCommand.answer("q1").script())
    }
}
