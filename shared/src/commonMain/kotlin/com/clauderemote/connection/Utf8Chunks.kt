package com.clauderemote.connection

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/**
 * Decodes one terminal stream read by read: a character cut by the end of a read waits for its remaining bytes (at most 3
 * are held), everything before it goes out at once. Malformed bytes become U+FFFD. One instance per channel, made in its
 * read loop: the rest of a stream that ended never reaches the next one. Not thread-safe.
 */
internal class Utf8Chunks(maxRead: Int) {
    private val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private val bytes = ByteBuffer.allocate(maxRead + 3)
    private val chars = CharBuffer.allocate(maxRead + 3)   // never more chars than bytes

    /** The text that is complete with the first [n] bytes of [buf]; empty when they only continue a character. */
    fun decode(buf: ByteArray, n: Int): String {
        bytes.put(buf, 0, n)
        bytes.flip()
        chars.clear()
        decoder.decode(bytes, chars, false)
        bytes.compact()   // the cut character stays for the next read
        chars.flip()
        return chars.toString()
    }
}

/** The read loop of a terminal client process (ET, mosh): [input] to its end as text, each read passed on at once. */
internal fun CoroutineScope.readTerminal(input: InputStream, onOutput: (String) -> Unit) {
    val buffer = ByteArray(8192)
    val decoder = Utf8Chunks(buffer.size)
    while (isActive) {
        val len = input.read(buffer)
        if (len < 0) break
        val text = decoder.decode(buffer, len)
        if (text.isNotEmpty()) onOutput(text)
    }
}
