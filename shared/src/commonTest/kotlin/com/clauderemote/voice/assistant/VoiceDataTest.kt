package com.clauderemote.voice.assistant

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
            """{"v":1,"ok":true,"id":"d1","state":"sorted","text":"řekni kontextě ať otestuje","items":[
            {"id":"d1-1","kind":"prompt","text":"Otestuj to.","session":"claude-server-k","sessionLabel":"kontexta","candidates":[{"name":"a","label":"A"},{"name":"b"}],
            "when":null,"allDay":false,"needs":null,"state":"waiting","undoUntil":null,"screen":null},
            {"id":"d1-2","kind":"reminder","text":"Zubař","session":null,"when":1800000000000,"allDay":true,"needs":"when","state":"saved","undoUntil":1800000010000}]}""".replace("\n", ""),
        )).value
        assertEquals(VoiceSort.SORTED, d.state)
        assertEquals(VoiceItem("d1-1", VoiceKind.PROMPT, "Otestuj to.", "claude-server-k", "kontexta", listOf(VoiceSession("a", "A"), VoiceSession("b", "b"))), d.items[0])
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
            "notes":[{"id":"n","at":4,"text":"a","state":"written","url":"https://wiki/doc"},{"id":"m","text":"b","state":"failed","url":"javascript:alert(1)"}]}""".replace("\n", ""),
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
}
