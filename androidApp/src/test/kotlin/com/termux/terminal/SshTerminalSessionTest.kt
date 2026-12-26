package com.termux.terminal

import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** With the real emulator; only the main thread's queue is not there, so live output goes in by what the queue runs. */
class SshTerminalSessionTest {
    private val replies = StringBuilder()
    private val typed = StringBuilder()
    private val client = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TerminalSessionClient::class.java)) { _, _, _ -> null } as TerminalSessionClient
    private val session = SshTerminalSession(
        200, client, onUserInput = { typed.append(String(it)) }, onResize = { _, _ -> }, onEmulatorReply = { replies.append(String(it)) },
    ).also { it.initializeEmulator(80, 24) }

    private fun live(text: String) {
        SshTerminalSession::class.java.getDeclaredMethod("appendToEmulator", ByteArray::class.java).also { it.isAccessible = true }
            .invoke(session, text.toByteArray())
    }

    @Test fun storedOutputShownAgainAnswersNothingAndLiveOutputAroundItDoes() {
        live("\u001b[H\u001b[6n")
        assertEquals("\u001b[1;1R", replies.toString())
        session.replay("old\u001b[c\u001b[>c\u001b[5n\u001b[6n\u001b]10;?\u0007\u001b]11;?\u001b\\\u001b[".toByteArray())
        assertEquals("\u001b[1;1R", replies.toString())
        assertTrue("old" in session.readFullScreenText()!!)
        live("6n") // goes on where the stored output ends
        assertEquals("\u001b[1;1R\u001b[1;4R", replies.toString())
        assertEquals("", typed.toString())
        session.write("k")
        assertEquals("k", typed.toString())
    }
}
