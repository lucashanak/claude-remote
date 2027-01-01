package com.clauderemote.voice.assistant

import com.clauderemote.util.FileLogger
import com.clauderemote.util.sweepTempFiles
import com.clauderemote.util.writeAtomically
import java.io.File
import java.io.IOException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable data class VoiceHomeTodo(val text: String, val dueMs: Long, val allDay: Boolean = false, val createdAtMs: Long? = null)

@Serializable data class VoiceHomeReminder(val text: String, val whenMs: Long)

/** What the home screen widget shows from: the last read state, cut down to what can ever be due. */
@Serializable data class VoiceHomeData(
    val version: Int,
    /** The id of the server it was read from: removing that server removes this. */
    val server: String,
    val readAtMs: Long,
    val off: Boolean = false,
    val wiki: Boolean = false,
    val todos: List<VoiceHomeTodo> = emptyList(),
    val reminders: List<VoiceHomeReminder> = emptyList(),
) {
    companion object { const val VERSION = 1 }
}

/** One small private file, outside the backup. It holds task texts: never log them. */
class VoiceHomeStore(private val file: File) {
    /** Null = none, or one that cannot be read (broken, another version). */
    fun read(): VoiceHomeData? = try {
        sweepTempFiles(file)
        if (!file.isFile || file.length() > MAX_BYTES) null
        else json.decodeFromString(VoiceHomeData.serializer(), file.readText()).takeIf { it.version == VoiceHomeData.VERSION }
    } catch (e: IOException) {
        unreadable(e)
    } catch (e: IllegalArgumentException) {
        unreadable(e)
    }

    private fun unreadable(e: Exception): VoiceHomeData? {
        FileLogger.log(TAG, "widget data not readable (${e::class.simpleName})")
        return null
    }

    fun write(data: VoiceHomeData) {
        try {
            writeAtomically(file, json.encodeToString(VoiceHomeData.serializer(), data).encodeToByteArray())
        } catch (e: IOException) {
            FileLogger.log(TAG, "widget data not written (${e::class.simpleName})")
            // an older list must not stay on the home screen as the present one
            delete()
        }
    }

    /** True = there was something to delete. */
    fun delete(): Boolean {
        // a temp file a killed process left holds the texts too, however young it is
        sweepTempFiles(file, olderThanMs = Long.MIN_VALUE)
        return file.exists() && file.delete().also { if (!it) FileLogger.log(TAG, "widget data not deleted") }
    }

    private companion object {
        const val TAG = "VoiceHome"
        const val MAX_BYTES = 512 * 1024L
        val json = Json { ignoreUnknownKeys = true }
    }
}

/** A widget that fails must not take the app with it. The class name only: a message could quote a task. */
fun voiceHomeGuarded(what: String, block: () -> Unit) {
    try {
        block()
    } catch (e: Exception) {
        FileLogger.log("VoiceHome", "$what failed (${e::class.simpleName})")
    }
}

/** [draw] reads and draws under one lock, so that what was read earlier is never drawn later. */
class VoiceHomeRedraw(private val draw: () -> Unit) {
    @Synchronized fun now() = voiceHomeGuarded("redraw", draw)
}

/** Keeps the widget's file in step with what the app reads and with what the user has since switched off or removed. */
class VoiceHomeFeed(
    private val store: VoiceHomeStore,
    /** The assistant's switch on this device. */
    private val on: () -> Boolean,
    private val servers: () -> Set<String>,
    private val redraw: () -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** The app has a (new) [overview], read from [serverId]. */
    @Synchronized fun read(overview: VoiceOverview?, serverId: String?) {
        if (!on()) return check()
        if (overview == null || serverId == null || serverId !in servers()) return
        val readAt = overview.nowMs ?: clock()
        val data = if (!overview.enabled) VoiceHomeData(VoiceHomeData.VERSION, serverId, readAt, off = true) else VoiceHomeData(
            VoiceHomeData.VERSION, serverId, readAt, wiki = overview.wiki,
            todos = overview.todos.filter { !it.done && !it.deleted && it.dueMs != null }.sortedBy { it.dueMs }.take(MAX_ROWS)
                .map { VoiceHomeTodo(it.text.take(MAX_TEXT), it.dueMs!!, it.allDay, it.createdAtMs) },
            reminders = overview.reminders.filter { it.whenMs != null }.sortedBy { it.whenMs }.take(MAX_ROWS)
                .map { VoiceHomeReminder(it.text.take(MAX_TEXT), it.whenMs!!) },
        )
        if (data == store.read()) return
        store.write(data)
        redraw()
    }

    /** The assistant was switched off or a server removed: what may not stay is deleted. */
    @Synchronized fun check() {
        val known = store.read()?.server
        // a file that cannot be read goes only when nothing may be kept at all
        val keep = on() && servers().let { it.isNotEmpty() && (known == null || known in it) }
        if (!keep) store.delete()
        redraw()
    }

    private companion object {
        const val MAX_ROWS = 100
        const val MAX_TEXT = 200
    }
}
