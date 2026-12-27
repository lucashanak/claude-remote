package com.clauderemote.ui

import com.clauderemote.session.transcript.TASK_REMINDER_SUBTYPE
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.session.transcript.TranscriptParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TaskBoardTest {
    private var n = 0
    private fun call(id: String, name: String, input: String) = TranscriptEntry.ToolCall(id, null, id, name, "", input)
    private fun result(id: String, text: String, error: Boolean = false) = TranscriptEntry.ToolResult("r$id", null, id, text, error)
    private fun create(task: String, subject: String) = "c${n++}".let {
        listOf(
            call(it, "TaskCreate", """{"subject":"$subject","description":"d","activeForm":"$subject…"}"""),
            result(it, "Task #$task created successfully: $subject"),
        )
    }
    private fun update(task: String, rest: String, answer: String = "Updated task #$task status", error: Boolean = false) = "u${n++}".let {
        listOf(call(it, "TaskUpdate", """{"taskId":"$task",$rest}"""), result(it, answer, error))
    }
    private fun snapshot(json: String) = listOf(TranscriptEntry.SystemNote("n${n++}", null, TASK_REMINDER_SUBTYPE, json))
    private fun board(vararg parts: List<TranscriptEntry>) = taskBoard(parts.toList().flatten())
    private fun TaskBoard.short() = items.map { "${it.id} ${it.subject} ${it.status}" }

    private val done = """"status":"completed""""

    @Test fun aShorterTodoListReplacesTheLonger() {
        fun todo(id: String, n: Int) = listOf(
            call(id, "TodoWrite", """{"todos":[${(1..n).joinToString(",") { """{"content":"x$it","status":"pending"}""" }}]}"""), result(id, "ok"),
        )
        assertEquals(listOf("1 x1 pending"), board(todo("a", 3), todo("b", 1)).short())
    }

    @Test fun createdAndUpdatedTasksMakeOneList() {
        val b = board(create("1", "první"), create("2", "druhý"), update("1", done), update("2", """"status":"in_progress","owner":"bob""""))
        assertEquals(listOf("1 první completed", "2 druhý in_progress"), b.short())
        assertEquals(1 to 1, b.done to b.open)
        assertEquals("druhý…" to "bob", b.items[1].activeForm to b.items[1].owner)
        assertEquals(TaskBoard(emptyList()), board())
    }

    /** Calls run side by side: the number of a task is in the result, whatever the order. */
    @Test fun theNumberOfATaskIsTheOneItsResultSays() {
        val b = board(
            listOf(call("a", "TaskCreate", """{"subject":"první"}"""), call("b", "TaskCreate", """{"subject":"druhý"}""")),
            listOf(result("b", "Task #8 created successfully: druhý"), result("a", "Task #7 created successfully: první")),
            update("8", done),
        )
        assertEquals(setOf("7 první pending", "8 druhý completed"), b.short().toSet())
    }

    @Test fun aCallThatDidNotSucceedChangesNothing() {
        val b = board(
            create("1", "první"), listOf(call("x", "TaskCreate", """{"subject":"bez výsledku"}""")),
            listOf(call("y", "TaskCreate", """{"subject":"chyba"}"""), result("y", "Task #9 created", error = true)),
            update("1", done, answer = "Task not found"), update("1", done, error = true),
        )
        assertEquals(listOf("1 první pending"), b.short())
    }

    @Test fun aTaskCreatedBeforeWhatIsLoadedHasOnlyItsNumber() {
        assertEquals(listOf("5 null in_progress"), board(update("5", """"status":"in_progress"""")).short())
        assertEquals(listOf("5 jméno in_progress"), board(update("5", """"status":"in_progress""""), update("5", """"subject":"jméno"""")).short())
    }

    @Test fun aDeletedTaskIsGone() =
        assertEquals(listOf("2 b pending"), board(create("1", "a"), create("2", "b"), update("1", """"status":"deleted"""")).short())

    /** A subagent finished task 1 and added 3; this transcript has no call for it. */
    @Test fun aSnapshotReplacesTheWholeList() {
        val b = board(
            create("1", "první"), create("2", "druhý"),
            snapshot("""[{"id":"2","subject":"druhý","status":"in_progress"},{"id":"3","subject":"třetí","status":"pending","owner":"x"}]"""),
            update("3", done),
        )
        assertEquals(listOf("2 druhý in_progress", "3 třetí completed"), b.short())
        assertEquals("x", b.items[1].owner)
    }

    @Test fun anEmptyOrBrokenSnapshotSaysNothing() {
        for (json in listOf("[]", "", "{", "[1]")) assertEquals(listOf("1 a pending"), board(create("1", "a"), snapshot(json)).short(), json)
    }

    /** The snapshot was taken while the call ran: the result, further down, is the newer of the two. */
    @Test fun aCallCountsWhereItsResultStands() {
        val b = board(
            create("1", "a"), listOf(call("u", "TaskUpdate", """{"taskId":"1",$done}""")),
            snapshot("""[{"id":"1","subject":"a","status":"in_progress"}]"""), listOf(result("u", "Updated task #1 status")),
        )
        assertEquals(listOf("1 a completed"), b.short())
    }

    @Test fun aListThatIsAllDoneIsFollowedByANewOne() {
        val first = listOf(create("1", "a"), update("1", done)).flatten()
        assertEquals(listOf("1 a completed"), board(first).short())
        assertEquals(listOf("2 b pending"), board(first, create("2", "b")).short())
        assertEquals(listOf("1 a pending", "2 b pending"), board(create("1", "a"), create("2", "b")).short())
    }

    @Test fun todoWriteIsTheSameList() {
        val b = board(
            create("1", "a"),
            listOf(call("t", "TodoWrite", """{"todos":[{"content":"x","status":"completed"},{"content":"y","status":"pending"}]}"""), result("t", "ok")),
        )
        assertEquals(listOf("1 x completed", "2 y pending"), b.short())
    }

    /** From the records themselves, in the shape Claude 2.1.35x writes them. */
    @Test fun theListIsReadFromATranscript() {
        fun use(id: String, name: String, input: String) =
            """{"type":"assistant","uuid":"a$id","message":{"content":[{"type":"tool_use","id":"$id","name":"$name","input":$input}]}}"""
        fun answer(id: String, text: String, rest: String) =
            """{"type":"user","uuid":"b$id","message":{"role":"user","content":[{"tool_use_id":"$id","type":"tool_result","content":"$text"}]},"toolUseResult":$rest}"""
        val entries = TranscriptParser.parseLines(
            sequenceOf(
                use("t1", "TaskCreate", """{"subject":"Opravit","description":"popis","activeForm":"Opravuji"}"""),
                answer("t1", "Task #1 created successfully: Opravit", """{"task":{"id":"1","subject":"Opravit"}}"""),
                use("t2", "TaskUpdate", """{"taskId":"1","status":"in_progress"}"""),
                answer("t2", "Updated task #1 status", """{"success":true,"taskId":"1","updatedFields":["status"]}"""),
                """{"parentUuid":"p","attachment":{"type":"task_reminder","content":[{"id":"1","subject":"Opravit","description":"tajny popis",""" +
                    """"activeForm":"Opravuji","status":"in_progress","blocks":[],"blockedBy":[]},{"id":"2","subject":"Ověřit","description":"y",""" +
                    """"status":"pending","blocks":[],"blockedBy":["1"]}],"itemCount":2},"type":"attachment","uuid":"n1"}""",
                """{"parentUuid":"p","attachment":{"type":"task_reminder","content":[],"itemCount":0},"type":"attachment","uuid":"n2"}""",
            )
        )
        val b = taskBoard(entries)
        assertEquals(listOf("1 Opravit in_progress", "2 Ověřit pending"), b.short())
        assertEquals("Opravuji", b.items[0].activeForm)
        val notes = entries.filterIsInstance<TranscriptEntry.SystemNote>()
        assertEquals(listOf("n1"), notes.map { it.id }, "an empty reminder is no entry")
        assertFalse("popis" in notes[0].text, "the descriptions are not kept")
        for (system in listOf(true, false)) assertFalse(shouldShowEntry(notes[0], system, true, emptySet()), "a snapshot is never a row")
        assertTrue(shouldShowEntry(notes[0].copy(subtype = "turn_duration"), true, false, emptySet()))
        assertEquals(listOf("Opravit", "#1 → in_progress"), entries.filterIsInstance<TranscriptEntry.ToolCall>().map { it.inputSummary })
    }
}
