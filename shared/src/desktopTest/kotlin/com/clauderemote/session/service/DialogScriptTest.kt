package com.clauderemote.session.service

import com.clauderemote.session.DialogFixtures
import com.clauderemote.session.DialogView
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** How the app reads what the server's script printed, whole or cut off. */
class DialogScriptTest {
    private fun state(fixture: String, event: String = "perm 1"): String {
        val z = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(DialogFixtures.ansi(fixture).toByteArray()) } }
        return "CR_DLG EV $event\nCR_DLG PANE %3:42\nCR_DLG FP abc\nCR_DLG MODE 0\nCR_DLG KIND ${DialogFixtures.kindLine(fixture)}\n" +
            "CR_DLG SCREEN\n${java.util.Base64.getEncoder().encodeToString(z.toByteArray())}\n\n__CR_END__0\n"
    }

    @Test fun aReadingHoldsTheTokenAndTheDialog() {
        val s = assertNotNull(DialogScript.parse(state("bash")).state)
        assertEquals(DialogToken("perm 1", "%3:42", "abc"), s.token)
        assertEquals(DialogFixtures.view("bash"), s.view)
    }

    @Test fun onlySentMeansSent() {
        for (o in DialogOutcome.entries.filter { it != DialogOutcome.OFFLINE })
            assertEquals(o, DialogScript.parse("CR_DLG SENDING\nCR_DLG $o\n" + state("box")).outcome)
        assertEquals(DialogOutcome.MAYBE, DialogScript.parse("CR_DLG SENDING\n").outcome, "broken off after the key may have gone")
        assertEquals(DialogOutcome.FAILED, DialogScript.parse(StdinScript.TRUNCATED + "\n").outcome, "nothing of it ran")
        assertNull(DialogScript.parse("").outcome, "nothing is known")
    }

    @Test fun aCaptureCutOffOnItsWayIsNoReading() {
        val whole = state("bash")
        assertNull(DialogScript.parse(whole.substring(0, whole.length - 200)).state)
        assertNull(DialogScript.parse(whole.substringBefore("CR_DLG SCREEN")).state)
    }

    @Test fun withoutAnEventTheDialogIsOnlyShown() {
        assertEquals(DialogView.Why.NO_HOOKS, assertIs<DialogView.Unknown>(DialogScript.parse(state("bash", "none")).state?.view).why)
        assertEquals<DialogView?>(DialogView.Gone, DialogScript.parse(state("box", "none")).state?.view)
    }

    /** What the user wrote and the session's name are data of the script, never a part of it. */
    @Test fun whatIsSentCannotBecomeAPartOfTheScript() {
        val script = DialogScript.step("a'b; touch x", DialogToken("perm 1", "%1:2", "ff"), DialogAct.Say(4, "'; touch y; '"))
        val head = script.lineSequence().first()
        assertTrue(head.startsWith("S='a'\\''b; touch x'; ACT=text; EV='perm 1'; FP='ff'; PN='%1:2'; N=4; X="), head)
        assertTrue("touch y" !in script)
    }
}
