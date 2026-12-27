package com.clauderemote.session.service

import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * One picture of a tool's result, read out of the transcript on the server when the user opens the result. It is never taken
 * from the path the tool was given: the file may have changed since.
 */
internal object ToolImageFetch {
    /** The largest picture sent, in base64 characters; the largest of 2467 measured had 683 kB. */
    const val MAX_BASE64 = 4 * 1024 * 1024

    /** The transcript does not hold the picture (any more): another try changes nothing. */
    val NOT_IN_TRANSCRIPT: ByteArray = ByteArray(0)

    private const val TAG = "ToolImageFetch"
    private const val END = "__IMG_END__"
    private const val LARGE = "__IMG_LARGE__"
    private val UUID = Regex("[0-9a-fA-F-]{36}")
    private val TOOL_USE_ID = Regex("[A-Za-z0-9_-]{1,128}")

    /** Two are read at once in the whole app, so a server that stopped answering does not hold up the pictures of the others. */
    private val reads = Semaphore(2)
    /** A picture is held as text and bytes at once: one at a time. */
    private val decoding = Mutex()
    /** One of each server at a time: the two [reads] are never of the same one, and those that wait leave its other transfers a turn. */
    private val ofServer = ConcurrentHashMap<String, Mutex>()

    /**
     * Prints the base64 of picture [index] (among those with a base64 source) of the result of [toolUseId], then [END].
     * Null when an argument is not what it should be: nothing of the kind goes into a shell command.
     *
     * The record is cut into lines at every bracket and comma. Neither is in base64, and a quote inside a text is escaped,
     * so a line that is exactly `"type":"image"` is a key of the record. A record may hold several results: the count starts
     * at the result's own id and ends at the next one. `data` stands before or after `media_type`.
     */
    fun command(uuid: String, toolUseId: String, index: Int): String? {
        if (!UUID.matches(uuid) || !TOOL_USE_ID.matches(toolUseId) || index !in 0..99) return null
        val id = "\"tool_use_id\":\"$toolUseId\""
        return "FILE=\$(ls \"\$HOME/.claude/projects/\"*/\"$uuid.jsonl\" 2>/dev/null | head -1); " +
            "[ ! -f \"\$FILE\" ] || LC_ALL=C grep -a -m1 -F '$id' \"\$FILE\" | LC_ALL=C tr '{}[],' '\\n\\n\\n\\n\\n' | " +
            "LC_ALL=C awk -v id='$id' -v n=$index -v max=$MAX_BASE64 '" +
            "\$0==id{on=1;next} !on{next} /^\"tool_use_id\":\"/||/^\"toolUseResult\":/{exit} " +
            "/^\"type\":\"/{if(\$0==\"\\\"type\\\":\\\"image\\\"\")img=1;else if(\$0!=\"\\\"type\\\":\\\"base64\\\"\")img=0;next} " +
            "img&&/^\"data\":\"/{img=0;if(i++==n){d=substr(\$0,9,length(\$0)-9);print(length(d)>max?\"$LARGE\":d);exit}}'; " +
            "printf '\\n$END\\n'"
    }

    /** The picture, [NOT_IN_TRANSCRIPT], [SessionOrchestrator.DOWNLOAD_TOO_LARGE], or null when the output is not whole. */
    fun parse(stdout: String): ByteArray? {
        val body = stdout.trimEnd()
        if (!body.endsWith(END)) return null
        val base64 = body.removeSuffix(END).trim()
        return when (base64) {
            "" -> NOT_IN_TRANSCRIPT
            LARGE -> SessionOrchestrator.DOWNLOAD_TOO_LARGE
            else -> try { java.util.Base64.getDecoder().decode(base64) } catch (_: IllegalArgumentException) { null }
        }
    }

    /**
     * [parse] of [command] run on [serverId], one of its heavy transfers. [onWait]: another transfer is in the way. Null =
     * not read within [totalMs] of getting the turn, another try may help. [decode] is [parse], but for the tests.
     */
    suspend fun fetch(
        registry: ConnectionRegistry,
        serverId: String,
        uuid: String,
        toolUseId: String,
        index: Int,
        totalMs: Long,
        decode: (String) -> ByteArray? = ::parse,
        onWait: (Boolean) -> Unit = {},
    ): ByteArray? {
        val cmd = command(uuid, toolUseId, index) ?: return NOT_IN_TRANSCRIPT
        return ofServer.getOrPut(serverId) { Mutex() }.inTurn(onWait) {
            withHeavyTransfer(serverId, onWait) {
                // Only with the turn: a busy server would hold up the pictures of all the others.
                reads.inTurn(onWait) { withContext(Dispatchers.IO) { read(registry, serverId, cmd, totalMs, decode) } }
            }
        }
    }

    private suspend fun <T> Mutex.inTurn(onWait: (Boolean) -> Unit, block: suspend () -> T): T {
        if (!tryLock()) {
            onWait(true)
            try { lock() } finally { onWait(false) }
        }
        try {
            return block()
        } finally {
            unlock()
        }
    }

    private suspend fun <T> Semaphore.inTurn(onWait: (Boolean) -> Unit, block: suspend () -> T): T {
        if (!tryAcquire()) {
            onWait(true)
            try { acquire() } finally { onWait(false) }
        }
        try {
            return block()
        } finally {
            release()
        }
    }

    private suspend fun read(registry: ConnectionRegistry, serverId: String, cmd: String, totalMs: Long, decode: (String) -> ByteArray?): ByteArray? = try {
        execHeavy(registry, serverId, cmd, totalMs, "tool-image")?.let { res ->
            decoding.withLock { decode(res.stdout) }.also { if (it == null) FileLogger.log(TAG, "cut answer: ${res.stdout.length} characters, exit ${res.exitStatus}") }
        }
    } catch (e: OutOfMemoryError) {
        FileLogger.error(TAG, "picture not read: out of memory", RuntimeException(e))
        SessionOrchestrator.DOWNLOAD_TOO_LARGE
    }
}
