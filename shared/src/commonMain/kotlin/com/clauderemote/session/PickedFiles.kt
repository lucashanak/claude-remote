package com.clauderemote.session

import com.clauderemote.util.FileLogger
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** A picked document: [size] as its provider says (null = it does not), [open] null or throwing = it cannot be read. */
class PickSource(val name: String, val size: Long?, val open: () -> InputStream?)

/** What came of reading a pick: the files, and the names of those left out. */
class PickedFiles(val files: List<Pair<ByteArray, String>>, val unreadable: List<String>, val tooLarge: List<String>, private val maxBytes: Long) {
    /** What to tell the user about the files left out, null when all were read. */
    val problem: String? = listOfNotNull(
        unreadable.takeIf { it.isNotEmpty() }?.let { "Nejde přečíst: ${named(it)}" },
        tooLarge.takeIf { it.isNotEmpty() }?.let { "Příliš velké (nejvýš ${maxBytes / MB} MB): ${named(it)}" },
    ).joinToString("\n").ifEmpty { null }

    private fun named(names: List<String>): String =
        names.take(SHOWN).joinToString(", ") + if (names.size > SHOWN) " a další (${names.size - SHOWN})" else ""

    companion object {
        const val MB = 1024L * 1024

        /** One pick is held in memory whole, and the upload itself has no limit of its own (about 200 KB/s). */
        const val ATTACH_MAX_BYTES = 50 * MB
        const val KEY_MAX_BYTES = 1 * MB
        private const val SHOWN = 3
    }
}

/** Reads [sources] whole, together at most [maxBytes]; blocking, so never on the UI thread. */
fun readPicked(sources: List<PickSource>, maxBytes: Long): PickedFiles {
    val files = ArrayList<Pair<ByteArray, String>>()
    val unreadable = ArrayList<String>()
    val tooLarge = ArrayList<String>()
    var room = maxBytes
    for (s in sources) {
        if (s.size != null && s.size > room) { tooLarge += s.name; continue }
        try {
            val input = s.open()
            if (input == null) { unreadable += s.name; continue }
            val bytes = input.use { readAtMost(it, room) }
            if (bytes == null) { tooLarge += s.name; continue }
            room -= bytes.size
            files += bytes to s.name
        } catch (e: Exception) {
            FileLogger.error("PickedFiles", "Failed to read a picked file", e)
            unreadable += s.name
        }
    }
    return PickedFiles(files, unreadable, tooLarge, maxBytes)
}

/** null once [input] turns out longer than [max]: a provider's size may be missing or wrong. */
private fun readAtMost(input: InputStream, max: Long): ByteArray? {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(64 * 1024)
    while (true) {
        val n = input.read(buf)
        if (n < 0) return out.toByteArray()
        if (out.size() + n > max) return null
        out.write(buf, 0, n)
    }
}
