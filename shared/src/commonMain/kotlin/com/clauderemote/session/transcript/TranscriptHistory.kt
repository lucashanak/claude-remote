package com.clauderemote.session.transcript

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPInputStream

/** What the row above the oldest shown message says. No phase (null) = the whole conversation is shown, no row. */
enum class HistoryPhase {
    /** An older part exists and can be loaded. */
    IDLE,
    /** Another transfer of the server is in the way. */
    WAITING,
    LOADING,
    FAILED,
    /** The file is not the one the shown messages were read from. */
    CHANGED,
    /** No more fits into the app's memory. */
    LIMIT;

    val canLoad: Boolean get() = this == IDLE || this == FAILED || this == CHANGED
}

/** Entries of one conversation above which no older part is loaded: the chat walks all of them on every change. */
internal const val HISTORY_MAX_ENTRIES = 12_000

/** Subtype of the note that stands for a record too large to load. */
internal const val SKIPPED_RECORD_SUBTYPE = "skipped_record"

/**
 * Where the older part of a conversation goes on. Replaced as a whole whenever it stops holding, so an answer to a request
 * made from another one is recognized by identity.
 */
internal class HistoryCursor(
    /** Everything from this byte on was read. Null = not known, the server finds it by the oldest entry held. */
    val before: Long? = null,
    /** The conversation is held from its first record. */
    val whole: Boolean = false,
)

/** One part to read: records that end before [before], or before the record with [key]; [end] = how far the file was read. */
internal class HistoryRequest(val uuid: String, val cwd: String, val cursor: HistoryCursor, val end: Long, val before: Long?, val key: String?)

internal sealed interface HistoryAnswer {
    /** [records] from the oldest; null = one larger than [HistoryReadCommand.LINE_MAX]. [from] = where the next part ends. */
    class Page(val records: List<Record>, val from: Long) : HistoryAnswer {
        class Record(val offset: Long, val json: String?)

        fun entries(twins: PromptTwins): List<TranscriptEntry> {
            val out = ArrayList<TranscriptEntry>()
            var i = 0
            while (i < records.size) {
                val start = i
                while (i < records.size && records[i].json != null) i++
                out += TranscriptParser.parseLines(records.subList(start, i).asSequence().map { it.json!! }, twins)
                if (i < records.size) {
                    out += TranscriptEntry.SystemNote("skipped:${records[i].offset}", null, SKIPPED_RECORD_SUBTYPE, "A message too large to load was left out")
                    i++
                }
            }
            return out
        }
    }
    data object Changed : HistoryAnswer
    /** Cut off on the way, or the server lacks a tool. */
    data object Broken : HistoryAnswer
}

/** Reads one older part of a transcript; only reads, and the live reads ([TranscriptReadCommand]) know nothing of it. */
internal object HistoryReadCommand {
    /** How far back one part is searched. */
    const val SCAN_BYTES = 64L * 1024 * 1024
    const val LINES = 400
    /** A larger record comes cut and is left out; without the pictures none of the measured ones was. */
    const val LINE_MAX = 1024 * 1024
    const val PAGE_MAX = 3 * 1024 * 1024
    private const val MARK = "__HIST__ "
    private val KEY_VALUE = Regex("[A-Za-z0-9_-]{1,128}")

    /** What only the record of [entry] has, as it stands in the file (inside a text its quotes are escaped). Null = nothing. */
    fun keyOf(entry: TranscriptEntry): String? {
        val id = entry.id
        val (name, value) = when {
            entry is TranscriptEntry.SystemNote && entry.subtype == SKIPPED_RECORD_SUBTYPE -> return null
            id.startsWith("summary:") -> "leafUuid" to id.removePrefix("summary:")
            id.startsWith("summary#") -> return null
            entry is TranscriptEntry.ToolCall && '#' !in id -> "id" to id
            else -> "uuid" to id.substringBefore('#')
        }
        return if (KEY_VALUE.matches(value)) "\"$name\":\"$value\"" else null
    }

    fun command(req: HistoryRequest): String =
        TranscriptReadCommand.locate(TranscriptReadCommand.quoted(req.cwd), TranscriptReadCommand.quoted(req.uuid)) + "[ -f \"\$FILE\" ] || { printf '${MARK}CHANGED .\\n'; exit 0; }; " +
            body(req.end, req.before, req.key)

    /**
     * Prints the last [lines] records of `$FILE` before the byte [before] that matter, each behind its offset, as
     * gzip in base64, then where the read began and ended.
     *
     * Without [before] it is found by [key], at its LAST place: a record written twice (/resume) then means an overlap,
     * never a hole. Only among the records the chat reads, the dropped ones quote the ids of tool calls unescaped. The offset
     * is taken before [TranscriptReadCommand.CUT_IMAGES] and `cut`, so a record of any size lets the next part go on.
     */
    fun body(
        end: Long, before: Long?, key: String?,
        scan: Long = SCAN_BYTES, lines: Int = LINES, lineMax: Int = LINE_MAX, pageMax: Int = PAGE_MAX,
    ): String = buildString {
        append("export LC_ALL=C; END=").append(end).append("; H=").append(before ?: "").append("; KEY='").append(key ?: "").append("'; ")
        // busybox grep has no -b
        append("[ \"\$(printf 'a\\nx\\n' | grep -abF x 2>/dev/null)\" = '2:x' ] || { printf '${MARK}NOGREP .\\n'; exit 0; }; ")
        append("SZ=\$(wc -c < \"\$FILE\" 2>/dev/null || echo 0); SZ=\$((SZ)); ")
        append("[ \"\$SZ\" -ge \"\$END\" ] || { printf '${MARK}CHANGED .\\n'; exit 0; }; ")
        append("part() { tail -c +\$((\$1+1)) \"\$FILE\" 2>/dev/null | head -c \$((\$2-\$1)); }; ")
        append("records() { part \"\$1\" \"\$2\" | grep -abv")
        TranscriptReadCommand.DROPPED.forEach { append(" -e '").append(it).append("'") }
        append("; }; ")
        append("if [ -z \"\$H\" ]; then A=\$((END-").append(scan).append(")); [ \"\$A\" -gt 0 ] || A=0; while :; do ")
        append("O=\$(records \"\$A\" \"\$END\" | grep -aF -e \"\$KEY\" | tail -n 1 | head -c 20 | cut -d: -f1); ")
        append("[ -z \"\$O\" ] || { H=\$((A+O)); break; }; ")
        append("[ \"\$A\" -gt 0 ] || { printf '${MARK}LOST .\\n'; exit 0; }; A=0; done; fi; ")
        // The window begins at a record, unless one record fills it.
        append("FROM=\$((H-").append(scan).append(")); [ \"\$FROM\" -gt 0 ] || FROM=0; SKIP=0; ")
        append("[ \"\$FROM\" -eq 0 ] || SKIP=\$(part \$((FROM-1)) \"\$H\" | head -n 1 | wc -c); ")
        append("[ \"\$FROM\" -eq 0 ] || FROM=\$((FROM-1+SKIP)); ")
        append("[ \"\$FROM\" -lt \"\$H\" ] || [ \"\$H\" -eq 0 ] || FROM=\$((H-").append(scan).append(")); ")
        append("records \"\$FROM\" \"\$H\" | ").append(TranscriptReadCommand.CUT_IMAGES)
        append(" | cut -b 1-").append(lineMax).append(" | tail -n ").append(lines).append(" | tail -c ").append(pageMax)
        append(" | gzip -c | base64; ")
        append("printf '\\n${MARK}OK %s %s .\\n' \"\$FROM\" \"\$H\"")
    }

    /** The limits are those given to [body]. */
    fun parse(stdout: String, lines: Int = LINES, lineMax: Int = LINE_MAX, pageMax: Int = PAGE_MAX): HistoryAnswer {
        val at = stdout.lastIndexOf(MARK)
        val words = if (at < 0) emptyList() else stdout.substring(at + MARK.length).trim().split(' ')
        if (words.lastOrNull() != ".") return HistoryAnswer.Broken
        if (words[0] == "CHANGED" || words[0] == "LOST") return HistoryAnswer.Changed
        val from = words.getOrNull(1)?.toLongOrNull()
        val before = words.getOrNull(2)?.toLongOrNull()
        if (words[0] != "OK" || from == null || before == null) return HistoryAnswer.Broken
        val bytes = try {
            // `tail -c` of uutils sends a few per cent more than it was asked for.
            val limit = pageMax + pageMax / 4
            GZIPInputStream(ByteArrayInputStream(java.util.Base64.getMimeDecoder().decode(stdout.substring(0, at)))).use { unzip ->
                val out = ByteArrayOutputStream()
                val chunk = ByteArray(64 * 1024)
                while (true) {
                    val n = unzip.read(chunk)
                    if (n < 0) break
                    out.write(chunk, 0, n)
                    if (out.size() > limit) return HistoryAnswer.Broken
                }
                out.toByteArray()
            }
        } catch (_: IOException) {
            return HistoryAnswer.Broken
        } catch (_: IllegalArgumentException) {
            return HistoryAnswer.Broken
        }
        val records = ArrayList<HistoryAnswer.Page.Record>()
        val cut = bytes.size >= pageMax
        var start = 0
        while (start < bytes.size) {
            var stop = start
            while (stop < bytes.size && bytes[stop] != '\n'.code.toByte()) stop++
            // Of a part that hit the cap the first line is a rest of one.
            if (!cut || start > 0) {
                var colon = start
                while (colon < stop && bytes[colon] != ':'.code.toByte()) colon++
                val offset = String(bytes, start, colon - start, Charsets.US_ASCII).toLongOrNull() ?: return HistoryAnswer.Broken
                val whole = stop - start < lineMax
                records += HistoryAnswer.Page.Record(from + offset, if (whole) String(bytes, colon + 1, (stop - colon - 1).coerceAtLeast(0), Charsets.UTF_8) else null)
            }
            start = stop + 1
        }
        val next = if (cut || records.size >= lines) records.firstOrNull()?.offset ?: return HistoryAnswer.Broken else from
        // A part that does not get further back would be asked for forever.
        if (next >= before && before > 0) return HistoryAnswer.Broken
        return HistoryAnswer.Page(records, next)
    }
}

/** How much text an entry holds, for the memory limit of the loaded history. */
internal fun textLength(e: TranscriptEntry): Int = when (e) {
    is TranscriptEntry.UserPrompt -> e.text.length
    is TranscriptEntry.SlashCommand -> e.name.length + e.args.length
    is TranscriptEntry.AssistantText -> e.text.length
    is TranscriptEntry.AssistantThinking -> e.text.length
    is TranscriptEntry.ToolCall -> e.inputSummary.length + e.fullInput.length
    is TranscriptEntry.ToolResult -> e.text.length
    is TranscriptEntry.SystemNote -> e.text.length
}
