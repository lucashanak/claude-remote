package com.clauderemote.session.service.crp.pair

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The sentences safety rests on, and the two rules about the Android key only its source can show here. */
class PairTextsTest {
    @Test
    fun theComparisonIsMadeAtTheServer() {
        for (part in listOf("directly on the server", "not in this app", "not over SSH from the same network")) {
            assertTrue(part in PairTexts.COMPARE, part)
        }
        assertTrue("the console of its host" in PairTexts.COMPARE)
        assertTrue("compared at the server myself" in PairTexts.COMPARED_DEVICE)
        assertTrue("already at the first connection" in PairTexts.COMPARE_WHY)
        assertTrue("everything on the server that you can" in PairTexts.WHAT_IT_GIVES)
    }

    @Test
    fun aNewNameIsForThisServerOnly() {
        assertTrue("with this server" in PairTexts.REPLACES_OLD)
        assertTrue("on this server only" in PairTexts.REPLACES_OLD_NO)
    }

    @Test
    fun aChangeMeanwhileMayBeOfTheListOrOfTheKey() {
        for (part in listOf("list of devices or its network key has changed", "removed a device, or switched direct connections on or reset them")) assertTrue(part in PairTexts.PAIR_ANYWAY, part)
    }

    @Test
    fun aListThatCannotBeReadIsNotToBeLookedAt() {
        val read = NetAnswer(NetResult.LISTED, files = mapOf("dir" to "ok", "devices" to "ok"), entry = "ready")
        assertEquals(PairTexts.PAIR_ANYWAY, PairTexts.pairAnyway(read))
        for (unread in listOf(NetAnswer.UNKNOWN, read.copy(files = mapOf("dir" to "ok", "devices" to "bad")))) {
            val text = PairTexts.pairAnyway(unread)
            assertTrue("cannot be read" in text && "Look at" !in text, text)
        }
        assertFalse("switched on" in PairTexts.of(NetOutcome(NetAnswer.UNKNOWN, read)), "a list does not make an unknown outcome a success")
        assertTrue("may already list this device" in PairTexts.of(PairEnd.SshChanged))
        assertTrue("The server may list it" in PairTexts.of(PairEnd.Overtaken(sent = true)))
        assertTrue("changed nothing on the server" in PairTexts.of(PairEnd.Overtaken(sent = false)))
    }

    @Test
    fun aLostDeviceLosesItsSshFirst() {
        assertTrue(PairTexts.LOST_DEVICE[0].startsWith("First cancel its SSH login"))
        assertTrue("list of paired devices" in PairTexts.LOST_DEVICE[1])
        assertTrue("both lists" in PairTexts.LOST_DEVICE[2])
        assertTrue("SSH login still works" in PairTexts.REVOKED)
    }

    @Test
    fun everyAnswerHasASentence() {
        val answers = NetResult.entries.filter { it != NetResult.REFUSED }.map { NetAnswer(it) } +
            NetReason.entries.map { NetAnswer(NetResult.REFUSED, it) }
        for (a in answers) assertTrue(PairTexts.of(a).isNotBlank(), a.toString())
        assertFalse("Nothing was changed" in PairTexts.of(NetAnswer.UNKNOWN))
    }

    @Test
    fun theAndroidKeyIsNotBoundToAFingerAndTakesTheDigestsGiven() {
        val source = File("src/androidMain/kotlin/com/clauderemote/session/service/crp/pair/AndroidDeviceKeys.kt").readText()
        assertTrue(".setDigests(*digests.toTypedArray())" in source)
        for (no in listOf("setIsStrongBoxBacked", "setUserAuthenticationRequired", "setUnlockedDeviceRequired")) {
            assertEquals(false, no in source, no)
        }
    }
}
