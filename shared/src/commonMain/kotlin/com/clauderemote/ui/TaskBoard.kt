package com.clauderemote.ui

import com.clauderemote.session.transcript.TASK_REMINDER_SUBTYPE
import com.clauderemote.session.transcript.TranscriptEntry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** One of Claude's tasks. [subject] is null when only its number is known (it was created before what is loaded). */
internal data class TaskItem(
    val id: String,
    val subject: String?,
    val status: String,
    val activeForm: String? = null,
    val owner: String? = null,
) {
    val isDone: Boolean get() = status == "completed"
    val isRunning: Boolean get() = status == "in_progress"
}

internal data class TaskBoard(val items: List<TaskItem>) {
    val done: Int get() = items.count { it.isDone }
    val open: Int get() = items.size - done
}

private val CREATED = Regex("^Task #(\\S+) created")
private const val UPDATED = "Updated task #"

/**
 * Claude's task list as it stands at the end of [entries].
 *
 * A call counts where its result stands, and only when the result confirms it: calls run side by side, and the number of a
 * new task is said by the result alone. The calls are not the whole story: a subagent changes tasks without a word in this
 * transcript, and Claude drops a list once all of it is done. The `task_reminder` snapshots know both, so one replaces
 * everything before it (against the calls alone: 3 wrong lists instead of 97 in 5 long sessions).
 */
internal fun taskBoard(entries: List<TranscriptEntry>): TaskBoard {
    val items = LinkedHashMap<String, TaskItem>()
    val calls = HashMap<String, TranscriptEntry.ToolCall>()
    for (e in entries) when {
        e is TranscriptEntry.SystemNote && e.subtype == TASK_REMINDER_SUBTYPE -> {
            val tasks = tasksOf(e.text)
            if (tasks.isNotEmpty()) {
                items.clear()
                tasks.associateByTo(items) { it.id }
            }
        }
        e is TranscriptEntry.ToolCall && e.name in taskTools -> calls[e.toolUseId] = e
        e is TranscriptEntry.ToolResult && !e.isError -> calls.remove(e.toolUseId)?.let { apply(it, e.text, items) }
    }
    return TaskBoard(items.values.toList())
}

private val taskTools = setOf("TaskCreate", "TaskUpdate", "TodoWrite")

private fun apply(call: TranscriptEntry.ToolCall, result: String, items: LinkedHashMap<String, TaskItem>) {
    if (call.name == "TodoWrite") {
        val todos = parseTodoInput(call.fullInput)
        items.clear()
        todos.forEachIndexed { i, t -> items["${i + 1}"] = TaskItem("${i + 1}", t.content, t.status) }
        return
    }
    val input = objectOf(call.fullInput) ?: return
    if (call.name == "TaskCreate") {
        val id = CREATED.find(result)?.groupValues?.get(1) ?: return
        // A list that is all done has been dropped; this starts the next one, its numbers go on.
        if (items.values.all { it.isDone }) items.clear()
        items[id] = TaskItem(id, input.text("subject"), "pending", input.text("activeForm"))
        return
    }
    if (!result.startsWith(UPDATED)) return
    val id = input.text("taskId") ?: return
    val status = input.text("status")
    if (status == "deleted") {
        items.remove(id)
        return
    }
    val old = items[id] ?: TaskItem(id, null, "pending")
    items[id] = old.copy(
        subject = input.text("subject") ?: old.subject,
        status = status ?: old.status,
        activeForm = input.text("activeForm") ?: old.activeForm,
        owner = input.text("owner") ?: old.owner,
    )
}

private fun tasksOf(json: String): List<TaskItem> = try {
    (Json.parseToJsonElement(json) as? JsonArray).orEmpty().mapNotNull { t ->
        val o = t as? JsonObject ?: return@mapNotNull null
        TaskItem(o.text("id") ?: return@mapNotNull null, o.text("subject"), o.text("status") ?: "pending", o.text("activeForm"), o.text("owner"))
    }
} catch (_: Exception) {
    emptyList()
}

private fun objectOf(json: String): JsonObject? = try { Json.parseToJsonElement(json) as? JsonObject } catch (_: Exception) { null }

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
