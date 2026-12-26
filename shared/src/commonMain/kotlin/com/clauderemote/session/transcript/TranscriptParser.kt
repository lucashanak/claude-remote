package com.clauderemote.session.transcript

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.clauderemote.util.isoToEpochMillis

/**
 * Parses Claude Code's JSONL transcripts into a flat list of UI-ready entries.
 *
 * Tolerant by design: unknown record types are dropped, partial/invalid lines
 * (transcript is append-only and may be mid-write) are skipped.
 *
 * Pairs assistant tool_use blocks with their following user tool_result blocks
 * via `sourceToolAssistantUUID` so the UI can collapse results under calls.
 */
object TranscriptParser {

    /**
     * How close two identical prompt texts must be to count as one prompt seen
     * twice (queued record + its `user` twin) rather than the user typing the
     * same thing again later.
     * A repeat can be closer than this, see [PromptTwins] for the rest of the rule.
     */
    internal const val DEDUP_WINDOW_MS = 15L * 60L * 1000L

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val prettyJson = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    /** The wrapper tags a slash command's record consists of, in whatever order Claude Code writes them. */
    private val commandTags = listOf("command-name", "command-message", "command-args")

    /** Wrapper tags that mark a user record as an injection, but only with their closing tag: an unclosed one was typed. */
    private val syntheticTags = listOf(
        "local-command-stdout", "local-command-stderr", "local-command-caveat",
        "system-reminder", "user-prompt-submit-hook", "bash-input", "bash-stdout", "bash-stderr",
    )

    /**
     * Bookkeeping for one [parseLines] call.
     *
     * Duplicates have to be caught while the list is being built, not after:
     * /resume re-emits whole records verbatim (measured 17 id collisions in
     * 137k entries, the copy thousands of lines later), and a queued prompt can
     * also surface as a `user` record with the same text, so the two kinds of
     * duplicate are only visible against what has already been emitted.
     */
    private class ParseState(val twins: PromptTwins) {
        val out = mutableListOf<TranscriptEntry>()
        private val ids = HashSet<String>()

        fun emit(entry: TranscriptEntry) {
            // A duplicate id is not merely redundant: the Android list keys off
            // it, and two items with one key is a hard crash there.
            if (ids.add(entry.id)) out += entry
        }

        /** Emits a human prompt unless it is the second record of one already emitted. */
        fun emitUserPrompt(id: String, timestamp: String?, text: String, fromQueue: Boolean = false) {
            if (!twins.admit(id, text, timestamp, fromQueue)) return
            emit(TranscriptEntry.UserPrompt(id = id, timestamp = timestamp, text = text, fromQueue = fromQueue))
        }

        /** Escape: the turn is over, without the stop record a finished one gets. */
        fun interrupted(id: String, timestamp: String?, text: String) {
            twins.turnEnded(id)
            emit(TranscriptEntry.SystemNote(id = id, timestamp = timestamp, subtype = "interrupted", text = text.trim()))
        }
    }

    /**
     * [twins] carries the pairing of queued prompts with their `user` twins across calls: a stream that parses its file
     * batch by batch passes the same one every time (the twins are written a turn apart).
     */
    internal fun parseLines(lines: Sequence<String>, twins: PromptTwins): List<TranscriptEntry> {
        val state = ParseState(twins)
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val obj = try {
                json.parseToJsonElement(line) as? JsonObject ?: continue
            } catch (_: Throwable) {
                continue
            }
            // Per-line isolation: a record that parses as JSON but trips a
            // downstream coercion (e.g. an unexpected field shape) must not
            // abort the whole batch — that would blank every entry after the
            // first malformed line. `type` itself is read in here for the same
            // reason: a non-primitive `type` throws on .jsonPrimitive.
            try {
                when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                    "user" -> parseUser(obj, state)
                    "assistant" -> parseAssistant(obj, state)
                    "system" -> parseSystem(obj, state)
                    // Post-compaction conversation summary. Has no uuid/timestamp;
                    // keyed off leafUuid.
                    "summary" -> parseSummary(obj, state)
                    // Carries the prompt the user typed while Claude was busy;
                    // every other attachment subtype is metadata.
                    "attachment" -> parseAttachment(obj, state)
                    // Drop: file-history-snapshot, ai-title, last-prompt,
                    // queue-operation, permission-mode. `last-prompt` is a duplicate
                    // checkpoint that Claude Code re-emits with the same text every
                    // turn — using it as a fallback produced ghost user bubbles.
                    else -> {}
                }
            } catch (_: Throwable) {
                // Skip this line, keep the batch alive.
            }
        }
        return state.out
    }

    fun parseLines(lines: Sequence<String>): List<TranscriptEntry> = parseLines(lines, PromptTwins())

    /**
     * Context size in tokens of the MOST RECENT assistant message in [lines]
     * (input + cache-creation + cache-read), or null if none carries usage.
     * This is the exact figure Claude Code's statusline turns into `ctx:NN%`,
     * so the app can derive the context-window percentage from the same
     * transcript it already streams instead of scraping the TUI. Updates
     * naturally per assistant message — i.e. only while Claude is working.
     *
     * 0 = the conversation was compacted after the last usage: the older figure
     * no longer holds and the new one is unknown until Claude answers again.
     */
    fun latestContextTokens(lines: Sequence<String>): Long? {
        var result: Long? = null
        for (raw in lines) {
            val line = raw.trim()
            // Cheap pre-filter so we don't JSON-parse every line twice.
            if (!line.contains("\"usage\"") && !line.contains("\"compact_boundary\"")) continue
            // Same per-line isolation as parseLines: every accessor below can
            // throw on an unexpected field shape, and one such record must not
            // cost us the context figure for the whole file.
            try {
                val obj = json.parseToJsonElement(line) as? JsonObject ?: continue
                val type = obj["type"]?.jsonPrimitive?.contentOrNull
                if (type == "system" && obj["subtype"]?.jsonPrimitive?.contentOrNull == "compact_boundary") result = 0L
                if (type != "assistant") continue
                val usage = obj["message"]?.jsonObject?.get("usage")?.jsonObject ?: continue
                val input = usage["input_tokens"]?.jsonPrimitive?.longOrNull ?: 0L
                val cacheCreate = usage["cache_creation_input_tokens"]?.jsonPrimitive?.longOrNull ?: 0L
                val cacheRead = usage["cache_read_input_tokens"]?.jsonPrimitive?.longOrNull ?: 0L
                val total = input + cacheCreate + cacheRead
                if (total > 0L) result = total
            } catch (_: Throwable) {
                // Skip this line, keep scanning.
            }
        }
        return result
    }

    /**
     * True when a "user"-role message is actually a system/tool injection rather
     * than something the human typed. Claude Code logs these as user entries:
     * slash-command echoes, local-command output, background-task notifications,
     * system reminders, bash-tool I/O, prompt-submit hook output. They start
     * with a recognizable wrapper tag. Without this they render as bogus USER
     * bubbles (e.g. a <task-notification> showing the assistant's own summary).
     *
     * `internal` rather than private so RealTranscriptHarnessTest can ask the
     * real predicate why a queued prompt was dropped. Duplicating this tag list
     * in the harness would make the harness pass on a list that had rotted.
     */
    internal fun isSyntheticUserText(text: String): Boolean {
        val t = text.trim()
        // OMC inter-agent coordination: another Claude session's message is
        // injected as a user turn ("Another Claude session sent a message:
        // <teammate-message …>…" + a permission-laundering warning). Not
        // typed by the human — it's agent plumbing, so it shouldn't render
        // as a USER bubble in Chat. A prompt that only mentions the tag is.
        if (t.startsWith("<teammate-message")) return true
        if (t.startsWith("Another Claude session") && t.contains("<teammate-message")) return true
        // The one injection that goes on in plain words behind its tag ("Full output: …").
        if (t.startsWith("<task-notification>") && t.contains("</task-notification>")) return true
        // Wrappers and nothing after them; with a text behind them somebody quotes the tags.
        var rest = t
        while (true) {
            val tag = rest.takeIf { it.startsWith("<") }?.substring(1)?.substringBefore('>') ?: return false
            if (tag !in syntheticTags && !tag.startsWith("command-")) return false
            val end = rest.lastIndexOf("</$tag>")
            if (end < 0) return false
            rest = rest.substring(end + tag.length + 3).trimStart()
            if (rest.isEmpty()) return true
        }
    }

    /**
     * The slash command (or `!command`) a user record stands for, or null. The
     * tags must make up the whole text — a prompt that quotes them is a prompt.
     * Their order varies (a skill puts command-message first) and the arguments
     * hold whatever the user typed, `<` included, hence the LAST closing tag.
     */
    private fun parseCommand(id: String, timestamp: String?, text: String): TranscriptEntry.SlashCommand? {
        var rest = text.trim()
        if (rest.startsWith("<bash-input>") && rest.endsWith("</bash-input>")) {
            val command = rest.removePrefix("<bash-input>").removeSuffix("</bash-input>").trim()
            return if (command.isEmpty()) null else TranscriptEntry.SlashCommand(id, timestamp, name = "!$command", args = "")
        }
        val values = HashMap<String, String>()
        while (rest.isNotEmpty()) {
            val tag = commandTags.firstOrNull { rest.startsWith("<$it>") } ?: return null
            val close = "</$tag>"
            val end = if (tag == "command-args") rest.lastIndexOf(close) else rest.indexOf(close)
            if (end < 0) return null
            values[tag] = rest.substring(tag.length + 2, end).trim()
            rest = rest.substring(end + close.length).trimStart()
        }
        // The record's name has its slash, the chat draws one itself.
        val name = values["command-name"]?.removePrefix("/")?.takeIf { it.isNotEmpty() } ?: return null
        return TranscriptEntry.SlashCommand(id, timestamp, name = name, args = values["command-args"].orEmpty())
    }

    /** The line Claude Code logs in the user's name when a turn is stopped with Escape ("… by user for tool use" too). */
    private fun isInterruption(text: String): Boolean {
        val t = text.trim()
        return t.startsWith("[Request interrupted by user") && t.indexOf(']') == t.length - 1
    }

    /**
     * A queued command is a prompt the user typed while Claude was still
     * working. Measured: 219 of them across 59 sessions, and only 7 ever got a
     * `user` record too — so without this the other 97% are simply missing from
     * the conversation.
     */
    private fun parseAttachment(obj: JsonObject, state: ParseState) {
        val attachment = obj["attachment"]?.jsonObject ?: return
        when (attachment["type"]?.jsonPrimitive?.contentOrNull) {
            "queued_command" -> Unit
            TASK_REMINDER_SUBTYPE -> return parseTaskReminder(obj, attachment, state)
            else -> return
        }
        // Only a human origin is a prompt; `peer` and `task-notification`
        // queue entries are agent plumbing and stay dropped.
        val origin = attachment["origin"]?.jsonObject?.get("kind")?.jsonPrimitive?.contentOrNull
        if (origin != "human") return
        val text = attachment["prompt"]?.jsonPrimitive?.contentOrNull ?: return
        if (text.isBlank() || isSyntheticUserText(text)) return
        // The record's own uuid, not attachment.source_uuid — that never
        // resolves to a record in the same file, so it cannot key an entry.
        val uuid = obj["uuid"]?.jsonPrimitive?.contentOrNull ?: return
        val ts = obj["timestamp"]?.jsonPrimitive?.contentOrNull
            ?: attachment["timestamp"]?.jsonPrimitive?.contentOrNull
        state.emitUserPrompt(uuid, ts, text, fromQueue = true)
    }

    /** Claude's task list as it is reminded of it; an empty one is sent in every session that has no tasks, and dropped. */
    private fun parseTaskReminder(obj: JsonObject, attachment: JsonObject, state: ParseState) {
        val uuid = obj["uuid"]?.jsonPrimitive?.contentOrNull ?: return
        val tasks = (attachment["content"] as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
        if (tasks.isEmpty()) return
        // Without the descriptions: nothing shows them.
        val kept = JsonArray(tasks.map { task -> JsonObject(task.filterKeys { it in taskKeys }) })
        state.emit(
            TranscriptEntry.SystemNote(
                id = uuid,
                timestamp = obj["timestamp"]?.jsonPrimitive?.contentOrNull,
                subtype = TASK_REMINDER_SUBTYPE,
                text = kept.toString(),
            )
        )
    }

    private val taskKeys = setOf("id", "subject", "status", "activeForm", "owner")

    private fun parseUser(obj: JsonObject, state: ParseState) {
        val uuid = obj["uuid"]?.jsonPrimitive?.contentOrNull ?: return
        // Meta records are Claude Code's own synthetic injections (caveats,
        // reminders) — not something the human typed. Rendering them as user
        // bubbles is misleading.
        if (obj["isMeta"]?.jsonPrimitive?.booleanOrNull == true) return
        val ts = obj["timestamp"]?.jsonPrimitive?.contentOrNull
        val message = obj["message"]?.jsonObject ?: return
        val content = message["content"] ?: return

        // The post-compaction summary ("This session is being continued…") is
        // injected by Claude Code with role=user. As a UserPrompt it renders as
        // a multi-thousand-word bubble the human appears to have typed; it is a
        // system note about the conversation instead.
        if (obj["isCompactSummary"]?.jsonPrimitive?.booleanOrNull == true) {
            val text = plainText(content).trim()
            if (text.isNotEmpty()) {
                state.emit(
                    TranscriptEntry.SystemNote(
                        id = uuid,
                        timestamp = ts,
                        subtype = "compact_summary",
                        text = text
                    )
                )
            }
            return
        }

        when (content) {
            is JsonPrimitive -> {
                val text = content.contentOrNull ?: return
                val command = parseCommand(uuid, ts, text)
                when {
                    command != null -> state.emit(command)
                    isInterruption(text) -> state.interrupted(uuid, ts, text)
                    isSyntheticUserText(text) -> {
                        // Skip system/tool injections (local-command output,
                        // task notifications, system reminders, …) — not human input.
                    }
                    text.isBlank() -> Unit // never a bubble with nothing in it
                    else -> state.emitUserPrompt(uuid, ts, text)
                }
            }
            is JsonArray -> {
                val textParts = mutableListOf<String>()
                var images = 0
                content.jsonArray.forEachIndexed { idx, block ->
                    val b = block as? JsonObject ?: return@forEachIndexed
                    when (b["type"]?.jsonPrimitive?.contentOrNull) {
                        "tool_result" -> {
                            // Pair strictly on the tool_use block id. The old
                            // fallback to sourceToolAssistantUUID mixed a
                            // message-uuid into the toolUseId namespace, so it
                            // could never match a ToolCall and the result
                            // rendered as a permanent orphan.
                            val toolUseId = b["tool_use_id"]?.jsonPrimitive?.contentOrNull
                            val isError = b["is_error"]?.jsonPrimitive?.booleanOrNull ?: false
                            val images = ArrayList<ToolImage>()
                            val text = extractToolResultText(b["content"], images)
                            state.emit(
                                TranscriptEntry.ToolResult(
                                    id = "$uuid#$idx",
                                    timestamp = ts,
                                    toolUseId = toolUseId,
                                    text = text,
                                    isError = isError,
                                    images = images
                                )
                            )
                        }
                        // User input can arrive as a content-block array (pasted
                        // images, multi-part input) rather than a plain string —
                        // collect the text blocks so the prompt isn't dropped.
                        // Skip system/tool injections that arrive in array form.
                        "text" -> {
                            val text = b["text"]?.jsonPrimitive?.contentOrNull ?: return@forEachIndexed
                            if (isInterruption(text)) state.interrupted("$uuid#$idx", ts, text)
                            else if (!isSyntheticUserText(text)) textParts += text
                        }
                        "image" -> images++
                        else -> {}
                    }
                }
                if (textParts.any { it.isNotBlank() }) {
                    state.emitUserPrompt(uuid, ts, textParts.joinToString("\n"))
                } else if (images > 0 && images + textParts.size == content.size) {
                    // Nothing but pictures (not a tool's result, not an injection): still a prompt.
                    state.emitUserPrompt(uuid, ts, List(images) { "[image]" }.joinToString("\n"))
                }
            }
            else -> {}
        }
    }

    /** Text of a message body that may be a bare string or a content-block array. */
    private fun plainText(content: JsonElement): String = when (content) {
        is JsonPrimitive -> content.contentOrNull.orEmpty()
        is JsonArray -> content.jsonArray.mapNotNull { item ->
            val o = item as? JsonObject ?: return@mapNotNull null
            if (o["type"]?.jsonPrimitive?.contentOrNull == "text") {
                o["text"]?.jsonPrimitive?.contentOrNull
            } else null
        }.joinToString("\n")
        else -> ""
    }

    /** The result as text; the pictures that can be fetched are added to [images]. */
    private fun extractToolResultText(content: JsonElement?, images: MutableList<ToolImage>): String = when (content) {
        is JsonPrimitive -> content.contentOrNull ?: ""
        // Blocks with nothing to say are skipped (they would leave blank
        // lines), and an image-only result isn't rendered as an
        // empty body the user reads as "nothing happened".
        is JsonArray -> buildString {
            var first = true
            for (item in content) {
                val o = item as? JsonObject ?: continue
                val type = o["type"]?.jsonPrimitive?.contentOrNull
                val source = if (type == "image") o["source"] as? JsonObject else null
                val sourceType = (source?.get("type") as? JsonPrimitive)?.contentOrNull
                val part = when (type) {
                    "text" -> o["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
                    "image" -> if (sourceType == null || sourceType == "base64") "[image]" else "[image: $sourceType]"
                    "tool_reference" ->
                        o["tool_name"]?.jsonPrimitive?.contentOrNull?.let { "[tool: $it]" } ?: "[tool_reference]"
                    else -> null
                } ?: continue
                if (!first) append('\n')
                first = false
                if (sourceType == "base64") {
                    images += ToolImage((source?.get("media_type") as? JsonPrimitive)?.contentOrNull.orEmpty(), length)
                }
                append(part)
            }
        }
        else -> ""
    }

    private fun parseAssistant(
        obj: JsonObject,
        state: ParseState
    ) {
        val uuid = obj["uuid"]?.jsonPrimitive?.contentOrNull ?: return
        val ts = obj["timestamp"]?.jsonPrimitive?.contentOrNull
        val message = obj["message"]?.jsonObject ?: return
        val model = message["model"]?.jsonPrimitive?.contentOrNull
        val content = when (val c = message["content"]) {
            is JsonArray -> c
            is JsonPrimitive -> JsonArray(listOf(JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to c))))
            else -> return
        }
        val isError = obj["isApiErrorMessage"]?.jsonPrimitive?.booleanOrNull == true
        if (isError) state.twins.turnEnded(uuid) // the turn died, no stop record follows

        content.forEachIndexed { idx, block ->
            // One malformed block must not take the blocks after it along.
            try {
                parseAssistantBlock("$uuid#$idx", ts, model, isError, block, state)
            } catch (_: Throwable) {
                // Skip this block.
            }
        }
    }

    private fun parseAssistantBlock(
        id: String,
        ts: String?,
        model: String?,
        isError: Boolean,
        block: JsonElement,
        state: ParseState
    ) {
        val b = block as? JsonObject ?: return
        when (b["type"]?.jsonPrimitive?.contentOrNull) {
            "text" -> {
                val text = b["text"]?.jsonPrimitive?.contentOrNull ?: ""
                if (text.isNotBlank()) {
                    state.emit(
                        TranscriptEntry.AssistantText(
                            id = id,
                            timestamp = ts,
                            text = text,
                            model = model,
                            isError = isError
                        )
                    )
                }
            }
            "thinking" -> {
                val text = b["thinking"]?.jsonPrimitive?.contentOrNull ?: ""
                if (text.isNotBlank()) {
                    state.emit(
                        TranscriptEntry.AssistantThinking(
                            id = id,
                            timestamp = ts,
                            text = text
                        )
                    )
                }
            }
            "tool_use" -> {
                val toolUseId = b["id"]?.jsonPrimitive?.contentOrNull ?: id
                val name = b["name"]?.jsonPrimitive?.contentOrNull ?: "tool"
                val input = b["input"] as? JsonObject
                val (summary, full) = summarizeToolInput(name, input)
                state.emit(
                    TranscriptEntry.ToolCall(
                        // Key off the stable tool_use block id (toolu_…) rather
                        // than the array index — index keys collide / shift when
                        // Claude re-emits a line on re-tail, dropping or
                        // duplicating tool cards.
                        id = toolUseId,
                        timestamp = ts,
                        toolUseId = toolUseId,
                        name = name,
                        inputSummary = summary,
                        fullInput = full,
                        recordId = id.substringBefore('#')
                    )
                )
            }
            else -> {}
        }
    }

    /**
     * Keys worth showing as a tool's one-line summary, best first. Covers the
     * 8.64% of tool calls (3,885 of 44,959 measured) that no named branch below
     * handles — MCP tools, plugin tools, future built-ins — which used to show
     * their parameter NAMES instead of any of their arguments.
     */
    private val summaryKeys = listOf(
        "query", "prompt", "message", "description", "path",
        "file_path", "url", "command", "pattern", "name", "text"
    )

    private fun summarizeToolInput(name: String, input: JsonObject?): Pair<String, String> {
        // A missing `input` key is as argument-less as an empty one (see below)
        // — and returning "" here made the card look like a rendering failure,
        // which is exactly what the empty-object branch exists to prevent.
        if (input == null) return "(no arguments)" to "{}"
        // Claude Code stores arguments it could not parse as
        // {"__unparsedToolInput":{"raw":"<json>","len":N}}. Summarising THAT
        // wrapper yields a card with no content at all (measured on 5 of 150
        // AskUserQuestion calls), so unwrap it and treat the raw payload as the
        // real input — for every tool, not just the one we noticed it on.
        if (input.size == 1) {
            val wrapper = input["__unparsedToolInput"]
            if (wrapper != null) {
                val raw = when (wrapper) {
                    is JsonObject -> wrapper["raw"]?.jsonPrimitive?.contentOrNull
                    is JsonPrimitive -> wrapper.contentOrNull
                    else -> null
                }.orEmpty()
                val parsed = try {
                    json.parseToJsonElement(raw) as? JsonObject
                } catch (_: Throwable) {
                    null
                }
                // Truncated/invalid raw still beats nothing: show it verbatim.
                return if (parsed != null) summarizeToolInput(name, parsed)
                else raw.take(200) to raw
            }
        }
        // 169 measured tool_use blocks have no arguments at all; an empty
        // summary made the row look like a rendering failure.
        if (input.isEmpty()) return "(no arguments)" to "{}"
        val pretty = prettyJson.encodeToString(JsonObject.serializer(), input)
        val summary = when (name) {
            "Bash" -> input["command"]?.jsonPrimitive?.contentOrNull?.lines()?.firstOrNull { it.isNotBlank() }.orEmpty()
            "Read" -> {
                val path = input["file_path"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val offset = input["offset"]?.jsonPrimitive?.contentOrNull
                val limit = input["limit"]?.jsonPrimitive?.contentOrNull
                if (offset != null || limit != null) "$path:${offset ?: 0}+${limit ?: "*"}" else path
            }
            "Edit", "Write" -> input["file_path"]?.jsonPrimitive?.contentOrNull.orEmpty()
            "Grep" -> input["pattern"]?.jsonPrimitive?.contentOrNull.orEmpty()
            "Glob" -> input["pattern"]?.jsonPrimitive?.contentOrNull.orEmpty()
            "Agent", "Task" -> input["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
            "WebFetch" -> input["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
            "TaskCreate" -> input["subject"]?.jsonPrimitive?.contentOrNull.orEmpty()
            "TaskUpdate" -> listOfNotNull(
                input["taskId"]?.jsonPrimitive?.contentOrNull?.let { "#$it" },
                input["status"]?.jsonPrimitive?.contentOrNull?.let { "→ $it" },
                input["subject"]?.jsonPrimitive?.contentOrNull,
            ).joinToString(" ")
            "TodoWrite" -> "${(input["todos"] as? JsonArray)?.size ?: 0} todos"
            "WebSearch" -> input["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
            "AskUserQuestion" -> {
                // Summary = the first question's text so the collapsed/chat row
                // is readable ("questions" alone is meaningless). full stays the
                // pretty input JSON for the prominent card to re-parse.
                (input["questions"] as? JsonArray)
                    ?.firstOrNull()?.let { it as? JsonObject }
                    ?.get("question")?.jsonPrimitive?.contentOrNull
                    .orEmpty()
            }
            else -> fallbackSummary(input)
        }
        return summary.take(200) to pretty
    }

    /** Best readable argument of a tool we have no named branch for. */
    private fun fallbackSummary(input: JsonObject): String {
        for (key in summaryKeys) {
            val value = (input[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            if (!value.isNullOrBlank()) return value
        }
        // Any short string beats the key list; a long one (a file body, a diff)
        // would just be 200 characters of noise, so those fall through.
        val short = input.values.firstNotNullOfOrNull { element ->
            (element as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                ?.takeIf { it.isNotBlank() && it.length <= 200 }
        }
        return short ?: input.keys.joinToString(", ")
    }

    private fun parseSystem(obj: JsonObject, state: ParseState) {
        val uuid = obj["uuid"]?.jsonPrimitive?.contentOrNull ?: return
        val ts = obj["timestamp"]?.jsonPrimitive?.contentOrNull
        val subtype = obj["subtype"]?.jsonPrimitive?.contentOrNull ?: return
        // Different system subtypes carry their body in different fields.
        // turn_duration has neither content nor stopReason (only durationMs);
        // emitting a SystemNote with an empty body produced hundreds of blank
        // rows when the user toggled system notes on.
        val durationMs = obj["durationMs"]?.jsonPrimitive?.longOrNull
        val raw = obj["content"]?.jsonPrimitive?.contentOrNull
            ?: obj["stopReason"]?.jsonPrimitive?.contentOrNull
            ?: durationMs?.let { "turn took $it ms" }
            ?: ""
        val text = raw.trim()
        // stop_hook_summary marks the end of a turn (Claude stopped). Its body is
        // normally empty, but the UI relies on it as an in-band "Claude finished"
        // boundary — far more reliable in chat view than scraping the statusline —
        // so always emit it (with a label when blank).
        if (subtype == "stop_hook_summary") {
            state.twins.turnEnded(uuid)
            state.emit(
                TranscriptEntry.SystemNote(
                    id = uuid,
                    timestamp = ts,
                    subtype = subtype,
                    text = text.ifEmpty { "Claude finished" },
                )
            )
            return
        }
        // Drop empty bodies and internal local-command bookkeeping (same filter
        // as the user path) — neither is meaningful to show.
        if (text.isEmpty() ||
            text.startsWith("<command-") ||
            text.startsWith("<local-command-")
        ) return
        state.emit(
            TranscriptEntry.SystemNote(
                id = uuid,
                timestamp = ts,
                subtype = subtype,
                text = text,
                durationMs = durationMs
            )
        )
    }

    private fun parseSummary(obj: JsonObject, state: ParseState) {
        val text = obj["summary"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: return
        // Summary lines reference the conversation leaf they summarise; that
        // leafUuid is the stable id, prefixed because the leaf itself is an
        // entry of its own under the bare one. Fall back to a content+time hash only when
        // it's absent (rare) — folding the timestamp in lowers the chance two
        // distinct summaries collide and get dropped by the stream's id dedup.
        val ts = obj["timestamp"]?.jsonPrimitive?.contentOrNull
        val id = obj["leafUuid"]?.jsonPrimitive?.contentOrNull?.let { "summary:$it" }
            ?: ("summary#" + (text + (ts ?: "")).hashCode())
        state.emit(
            TranscriptEntry.SystemNote(
                id = id,
                timestamp = ts,
                subtype = "summary",
                text = text
            )
        )
    }
}

/**
 * Pairs a queued prompt with the `user` record Claude Code sometimes writes for
 * the same prompt, so it shows once. The pair may be in one batch or a turn
 * apart, in either order, so whoever parses a file in batches keeps one
 * instance for it. Not thread-safe.
 *
 * One record cancels at most one of the other kind, and none once the turn has
 * ended (stop, Escape, API error): "ano" typed again after Claude's next question is a new answer, and a
 * swallowed prompt is worse than a doubled bubble. Two records of the same kind
 * are never a pair — those are two prompts. Neither is a `user` record written
 * before the other prompt was queued: a queued record is stamped with the moment
 * of queueing (680 of 680 measured), a twin cannot be older than that.
 */
internal class PromptTwins {
    private class Prompt(val id: String, val text: String, val at: Long)

    /** Prompts without a twin yet, per kind. */
    private val queued = ArrayList<Prompt>()
    private val typed = ArrayList<Prompt>()
    /** What was said about each record: a re-read of the file (reconnect, /resume) must get the same answer and change nothing. */
    private val decided = LinkedHashMap<String, Boolean>()
    /** Shown prompts whose twin was dropped: they cancel no other. Few, a twin is rare. */
    private val paired = HashSet<String>()

    /** False when this record is the second one of a prompt that is already shown. */
    fun admit(id: String, text: String, timestamp: String?, fromQueue: Boolean): Boolean {
        decided[id]?.let { return it }
        val at = timestamp?.let { isoToEpochMillis(it) }
        // An unknown time cannot tell a twin from a repeat: both are shown.
        if (at == null) return remember(id, true)
        val key = text.trim()
        val others = if (fromQueue) typed else queued
        val twin = others.indexOfFirst {
            it.text == key && (if (fromQueue) inTime(at, it.at) else inTime(it.at, at))
        }
        if (twin >= 0) {
            paired += others.removeAt(twin).id
            return remember(id, false)
        }
        val own = if (fromQueue) queued else typed
        own += Prompt(id, key, at)
        if (own.size > MAX_WAITING) own.removeAt(0)
        return remember(id, true)
    }

    /** Claude stopped (record [id]): what still waits for a twin will not get one. */
    fun turnEnded(id: String) {
        if (id in decided) return
        remember(id, true)
        queued.clear()
        typed.clear()
    }

    private fun inTime(queuedAt: Long, typedAt: Long) = typedAt - queuedAt in -CLOCK_SLACK_MS..TranscriptParser.DEDUP_WINDOW_MS

    /** Record [id] was the second one of a prompt that is shown. */
    fun dropped(id: String): Boolean = decided[id] == false

    /** Takes over what [other] found in an older part of the same file. */
    fun adopt(other: PromptTwins) {
        other.decided.forEach { (id, shown) -> if (!shown) remember(id, false) }
        paired += other.paired
    }

    /**
     * Prompts at the end of [older] whose twin already stands at the beginning of [held], the part right after it: these are
     * the ones to drop. The same rule as in [admit], turns that ended in between included.
     */
    fun acrossSeam(older: List<TranscriptEntry>, held: List<TranscriptEntry>): Set<String> {
        val open = older.takeLastWhile { !endsTurn(it) }.filterIsInstance<TranscriptEntry.UserPrompt>()
            .filter { it.id !in paired }.groupBy { it.text.trim() }
        if (open.isEmpty()) return emptySet()
        val out = HashSet<String>()
        for (h in held) {
            if (endsTurn(h)) break
            if (h !is TranscriptEntry.UserPrompt || h.id in paired) continue
            val alike = open[h.text.trim()] ?: continue
            val at = h.timestamp?.let { isoToEpochMillis(it) } ?: continue
            val twin = alike.firstOrNull { o ->
                val oAt = o.timestamp?.let { isoToEpochMillis(it) }
                o.id !in out && o.fromQueue != h.fromQueue && oAt != null &&
                    (if (o.fromQueue) inTime(oAt, at) else inTime(at, oAt))
            } ?: continue
            out += twin.id
            paired += h.id
            remember(twin.id, false)
        }
        return out
    }

    private fun endsTurn(e: TranscriptEntry): Boolean = when (e) {
        is TranscriptEntry.SystemNote -> e.subtype == "stop_hook_summary" || e.subtype == "interrupted"
        is TranscriptEntry.AssistantText -> e.isError
        else -> false
    }

    private fun remember(id: String, shown: Boolean): Boolean {
        decided[id] = shown
        if (decided.size > MAX_DECIDED) decided.remove(decided.keys.first())
        return shown
    }

    private companion object {
        const val MAX_WAITING = 256
        /** Two records of one moment may be stamped in either order. */
        const val CLOCK_SLACK_MS = 1_000L
        /** More than one full read of the backlog holds, so a re-read finds every record of the previous one. */
        const val MAX_DECIDED = 8192
    }
}
