package com.termux.terminal

import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** With the real emulator; only the main thread's queue is not there, so live output goes in by what the queue runs. */
class SshTerminalSessionTest {
    private val replies = StringBuilder()
    private val typed = StringBuilder()
    private val asked = mutableListOf<String>()
    private val client = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TerminalSessionClient::class.java)) { _, _, _ -> null } as TerminalSessionClient
    private val session = SshTerminalSession(
        200, client, onUserInput = { typed.append(String(it)) }, onResize = { _, _ -> }, onEmulatorReply = { from, bytes -> replies.append(String(bytes)); asked += from },
    ).also { it.initializeEmulator(80, 24) }

    private fun live(text: String, from: String = "a") {
        SshTerminalSession::class.java.getDeclaredMethod("appendToEmulator", String::class.java, ByteArray::class.java).also { it.isAccessible = true }
            .invoke(session, from, text.toByteArray())
    }

    /** The user has gone to another tab, and output of the one before still waited for the main thread. */
    @Test fun anAnswerNamesTheTabWhoseOutputAsked() {
        live("\u001b[c", "b"); session.replay("\u001b[c".toByteArray()); live("\u001b[c", "a"); live("\u001b[c", "b")
        assertEquals(listOf("b", "a", "b"), asked)
    }

    /** `ClaudeInputBox` finds the box by its no-break space, and wants the cursor in it. */
    @Test fun theSnapshotKeepsTheNoBreakSpaceOfTheBoxAndTellsTheRowOfTheCursor() {
        live("\u001b[22;1H\u276f\u00a0ano\u001b[23;1H\u2500\u2500")
        val all = session.readScreenSnapshot()!!; val rows = all.rows.map { it.text }
        assertEquals(22, all.cursorRow); assertEquals(24, rows.size)
        assertTrue(rows[21].startsWith("\u276f\u00a0ano")); assertTrue(rows[22].startsWith("\u2500\u2500"))
        live("\u001b[22;3H"); assertEquals(21, session.readScreenSnapshot()!!.cursorRow)
        live("\u001b[H"); session.readScreenSnapshot()!!.let { assertEquals(0, it.cursorRow); assertTrue(it.bottom(16).cursorRow < 0, "above them") }
    }

    /** tmux sends a letter and its marks (NFD) as it holds them; the sum of a dialog has the one letter. */
    @Test fun aLetterAndItsMarksAreOneSignOfTheSnapshot() {
        live("\u001b[Hpr\u030ci\u0301loha e\u0302\u0301 q \u2764\ufe0f =\u0338 x\u001b[2;79He\u0301")
        val rows = session.readScreenSnapshot()!!.rows.map { it.text }
        assertTrue(rows[0].startsWith("příloha ế q \u2764"), rows[0]); assertEquals('x', rows[0].trimEnd().last()); assertTrue('=' in rows[0], "no letter: the sum has the bare sign"); assertEquals(78, rows[1].indexOf('é'))
        assertTrue(rows.all { it.length == 80 })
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
