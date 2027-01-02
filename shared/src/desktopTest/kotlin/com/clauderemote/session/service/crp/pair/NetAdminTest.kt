package com.clauderemote.session.service.crp.pair

import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.ExecUnavailable
import com.clauderemote.session.service.ExecUnavailableReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What is sent again, what is not, and what an answer means after a lost one. */
class NetAdminTest {
    private val pin = "ab".repeat(32)
    private val sent = ArrayList<String>()
    private val seen = NetAnswer(NetResult.LISTED, switch = "?", server = "s", ssh = "SHA256:a")
    private var savedSsh: String? = "SHA256:a"
    private val listed = "CRD_NET listed\nCRD_NET_PIN -\nCRD_NET_ADDR -\nCRD_NET_SWITCH 0123456789abcdef\nCRD_NET_ENTRY closed crd-net.off\nCRD_NET_FILES dir=ok on=missing off=present crd-off=absent key=missing devices=missing\nCRD_END\n"

    /** Answers in turn; the last one again and again, `list` always with a list. */
    private fun admin(vararg outs: () -> String?): NetAdmin {
        val left = outs.toMutableList()
        return NetAdmin(ComparedSsh("s", "SHA256:a", ComparedWith.CONSOLE, 1), { savedSsh }) { _, _, cmd, _, _ ->
            val word = cmd.removePrefix(NetAdmin.CRD + " net ").substringBefore(' ')
            sent += word
            val out = if (word == "list" && left.isEmpty()) listed else (if (left.size > 1) left.removeAt(0) else left[0]).invoke()
            out?.let { NetSent.Answered(ExecResult(it, 0), "SHA256:a") } ?: NetSent.NoRoute
        }
    }

    private fun said(result: String): () -> String? = { "CRD_NET $result\nCRD_END\n" }
    private val lost: () -> String? = { throw ExecUnavailable(ExecUnavailableReason.TIMEOUT) }

    @Test
    fun aBusyServerIsAskedTwiceMoreAndNoMore() = runTest {
        val a = admin(said("refused busy")).off()
        assertEquals(NetReason.BUSY, a.answer.reason)
        assertNull(a.now)
        assertEquals(listOf("off", "off", "off"), sent)
    }

    @Test
    fun aLostAnswerIsAskedForOnceMore() = runTest {
        assertEquals(NetResult.OFF, admin(lost, said("off")).off().answer.result)
        assertEquals(listOf("off", "off"), sent)
    }

    @Test
    fun onAndResetAreNeverSentAgainByThemselves() = runTest {
        for (word in listOf("on", "reset")) {
            sent.clear()
            val left = ArrayDeque(listOf(lost))
            val admin = NetAdmin(ComparedSsh("s", "SHA256:a", ComparedWith.CONSOLE, 1), { savedSsh }) { _, _, cmd, _, _ ->
                sent += cmd.removePrefix(NetAdmin.CRD + " net ").substringBefore(' ')
                left.removeFirstOrNull()?.invoke()
                NetSent.Answered(ExecResult(listed, 0), "SHA256:a")
            }
            val from = currentTime
            val out = if (word == "on") admin.on("10.0.0.1:1", seen) else admin.reset()
            assertEquals(NetAction.UNKNOWN, out.answer.action)
            assertEquals(NetResult.LISTED, out.now?.result)
            assertEquals(listOf(word, "list"), sent)
            assertEquals(6_000, currentTime - from, "the list is read once the lost command cannot take effect any more")
        }
    }

    @Test
    fun anAnswerFromUnderAnotherKeyIsNoAnswer() = runTest {
        var over = "SHA256:old"
        val answers = mapOf("list" to listed, "off" to "CRD_NET off\nCRD_END\n", "on" to "CRD_NET on\nCRD_NET_PIN $pin\nCRD_NET_ADDR 10.0.0.1:1\nCRD_END\n", "revoke" to "")
        // an exec that does not look at the key it was given
        val admin = NetAdmin(ComparedSsh("s", "SHA256:a", ComparedWith.CONSOLE, 1), { savedSsh }) { _, _, cmd, _, _ ->
            val word = cmd.removePrefix(NetAdmin.CRD + " net ").substringBefore(' ')
            NetSent.Answered(ExecResult(answers.getValue(word), 127), over)
        }
        suspend fun all() = listOf(admin.list(), admin.off().answer, admin.on("10.0.0.1:1", seen).answer, admin.revoke("d", pin).answer).map { it.result }
        assertEquals(List(4) { NetResult.UNKNOWN }, all())
        over = "SHA256:a"
        assertEquals(listOf(NetResult.LISTED, NetResult.OFF, NetResult.ON, NetResult.UNKNOWN), all(), "no answer to `revoke`, but there is a list")
    }

    @Test
    fun theLimitIsGivenToTheExec() = runTest {
        var given = 0L
        NetAdmin(ComparedSsh("s", "SHA256:a", ComparedWith.CONSOLE, 1), { savedSsh }) { _, _, _, _, ms -> given = ms; NetSent.NoRoute }.off()
        assertEquals(NetAdmin.TOTAL_MS, given)
    }

    @Test
    fun aClearAnswerAfterALostOneCounts() = runTest {
        assertEquals(NetResult.OFF, admin(lost, said("refused busy"), said("off")).off().answer.result)
        assertEquals(listOf("off", "off", "off"), sent)
        val taken = admin(lost, { "CRD_NET refused dev-taken\nCRD_NET_DEVICE $pin d 1 x\nCRD_END\n" }).pair("cd".repeat(32), "d", "n")
        assertEquals(NetReason.DEV_TAKEN, taken.answer.reason)
    }

    @Test
    fun aListOfAnotherServerSwitchesNothingOn() = runTest {
        val list = admin({ listed }).list()
        assertEquals("s", list.server)
        sent.clear()
        for (other in listOf(list.copy(server = "t"), list.copy(server = null), list.copy(ssh = "SHA256:old"), list.copy(ssh = null))) {
            assertEquals(NetReason.CHANGED, admin(said("on")).on("10.0.0.1:1", other).answer.reason)
        }
        assertEquals(emptyList<String>(), sent)
        admin(said("on")).on("10.0.0.1:1", list)
        assertEquals("on", sent.first())
    }

    @Test
    fun anUnsupportedCrdIsConfirmedByItsList() = runTest {
        val none: () -> String? = { "" }
        var exit = 127
        fun over(vararg outs: () -> String?): NetAdmin {
            val left = ArrayDeque(outs.toList())
            return NetAdmin(ComparedSsh("s", "SHA256:a", ComparedWith.CONSOLE, 1), { savedSsh }) { _, _, cmd, _, _ ->
                sent += cmd.removePrefix(NetAdmin.CRD + " net ").substringBefore(' ')
                NetSent.Answered(ExecResult(left.removeFirst()()!!, exit), "SHA256:a")
            }
        }
        val out = over(none, none).off()
        assertEquals(listOf(NetResult.UNSUPPORTED, NetResult.UNSUPPORTED), listOf(out.answer.result, out.now?.result))
        assertEquals(listOf("off", "list"), sent)
        // there is a `net` after all: what the command did is not known, the list is read once it is settled
        val from = currentTime
        val lostOne = over(none, { listed }, { listed }).off()
        assertEquals(listOf(NetResult.UNKNOWN, NetResult.LISTED), listOf(lostOne.answer.result, lostOne.now?.result))
        assertEquals(6_000, currentTime - from)
    }

    @Test
    fun anOffThatIsNotCertainIsNeverCalledOff() = runTest {
        val out = admin(said("unknown busy"), said("unknown busy"), { listed }).off()
        assertEquals(listOf("off", "off", "list"), sent)
        assertEquals(listOf(NetAction.UNKNOWN, NetAction.DONE), listOf(out.answer.action, out.now?.action))
        assertEquals(NetReason.BUSY, out.answer.detail)
        val text = PairTexts.of(out.answer)
        assertTrue("not known" in text && "may still change" in text, text)
        assertFalse("switched off" in text, text)
        assertEquals(NetResult.OFF, admin(said("unknown busy"), said("off")).off().answer.result)
    }

    @Test
    fun nothingChangedIsNotSaidAfterALostAnswer() = runTest {
        for (second in listOf(said("refused busy"), said("refused io"), said("refused incomplete"), { null })) {
            assertEquals(NetAction.UNKNOWN, admin(lost, second).off().answer.action)
        }
        assertEquals(NetReason.BAD_LIST, admin(lost, said("refused bad-list")).off().answer.reason)
    }

    @Test
    fun whatWasNeverSentIsNoUnknown() = runTest {
        for (r in listOf(ExecUnavailableReason.NOT_UP, ExecUnavailableReason.GATE_TIMEOUT, ExecUnavailableReason.REFUSED)) {
            assertEquals(NetResult.NOT_SENT, admin({ throw ExecUnavailable(r) }).reset().answer.result)
        }
        assertEquals(NetResult.NOT_SENT, admin({ null }).reset().answer.result)
        assertEquals(NetResult.NOT_SENT, admin({ throw ExecUnavailable(ExecUnavailableReason.TIMEOUT, belowFloor = true) }).reset().answer.result)
        assertEquals(NetResult.UNKNOWN, admin({ throw ExecUnavailable(ExecUnavailableReason.IO) }).reset().answer.result)
        assertEquals(NetResult.UNKNOWN, admin({ throw IllegalStateException("x") }).reset().answer.result)
    }

    @Test
    fun aCancelledCommandIsCancelledAndSomebodyElsesCancellationIsAnUnknown() = runTest {
        var out: NetOutcome? = null
        val job = launch {
            val self = coroutineContext.job
            out = admin({ self.cancel(); throw CancellationException("user") }).off()
        }
        job.join()
        assertNull(out)
        assertEquals(listOf("off"), sent)
        val inner = NetAdmin(ComparedSsh("s", "SHA256:a", ComparedWith.CONSOLE, 1), { savedSsh }) { _, _, _, _, _ ->
            withTimeout(10) { delay(20); NetSent.NoRoute }
        }
        assertEquals(NetAction.UNKNOWN, inner.off().answer.action)
    }

    @Test
    fun aConnectionUnderAnotherKeyIsNamedAndNeverCalledUnknown() = runTest {
        var asked: String? = null
        val admin = NetAdmin(ComparedSsh("s", "SHA256:a", ComparedWith.CONSOLE, 1), { savedSsh }) { _, hostKey, _, _, _ ->
            asked = hostKey
            NetSent.OtherHostKey
        }
        for (out in listOf(admin.off(), admin.reset(), admin.on("10.0.0.1:1", seen))) {
            assertEquals(NetResult.OTHER_HOST_KEY, out.answer.result)
            assertNull(out.now)
            assertTrue("nothing was sent" in PairTexts.of(out))
        }
        assertEquals("SHA256:a", asked)
    }

    @Test
    fun onNamesTheSwitchTheUserSawAndTellsWhoCanConnect() = runTest {
        val on = "CRD_NET on\nCRD_NET_PIN $pin\nCRD_NET_ADDR 10.0.0.1:1\nCRD_END\n"
        val cmds = ArrayList<String>()
        suspend fun text(list: String, switch: String? = "?"): String {
            val admin = NetAdmin(ComparedSsh("s", "SHA256:a", ComparedWith.CONSOLE, 1), { savedSsh }) { _, _, cmd, _, _ ->
                cmds += cmd.removePrefix(NetAdmin.CRD + " net ")
                NetSent.Answered(ExecResult(if (cmd.endsWith(" list")) list else on, 0), "SHA256:a")
            }
            return PairTexts.of(admin.on("10.0.0.1:1", NetAnswer(NetResult.LISTED, switch = switch, server = "s", ssh = "SHA256:a")))
        }
        val open = listed.replace("closed crd-net.off", "ready").replace("devices=missing", "devices=ok")
        fun with(n: Int) = open.replace("CRD_END", (1..n).joinToString("") { "CRD_NET_DEVICE ${"%064x".format(it)} d$it 7 x\n" } + "CRD_END")
        assertTrue("set up, for 1 paired device. Whether it can be reached shows once" in text(with(1)))
        assertTrue("set up, for 2 paired devices. Whether" in text(with(2)))
        for (none in listOf("devices", "no-devices")) assertTrue("No device is paired yet" in text(listed.replace("crd-net.off", none)), none)
        assertTrue("stays closed: crd is switched off on the server" in text(with(1).replace("ENTRY ready", "ENTRY closed crd.off")))
        assertTrue("stays closed: crd is switched off" in text(listed.replace("crd-net.off", "crd.off")), "the first one paired could not connect")
        assertTrue("not known" in text("").also { assertFalse("set up" in it) })
        assertEquals(listOf("on 10.0.0.1:1 '?'", "list"), cmds.take(2), "a bare ? is a pattern to the shell")
        cmds.clear()
        for (none in listOf(null, "", "; id", "0123456789ABCDEF")) assertTrue("Read the list again" in text(with(1), none))
        assertEquals(emptyList<String>(), cmds, "without a switch that was seen nothing is sent")
        assertTrue("may still do so" in PairTexts.of(NetAnswer.UNKNOWN), "a lost `on` can come late")
    }

    @Test
    fun whatTheServerSaysIsShownSafelyAndHasAnEnd() {
        fun read(rest: String) = NetAnswer.read(listed.replace("devices=missing", "devices=ok").replace("CRD_END", "CRD_NET_DEVICE $pin d $rest\nCRD_END"), 0)
        assertEquals("a\uFFFDb\uFFFD\uFFFDc\uFFFD", read("7 a\u202Eb\u001B\rc\u2028").devices.single().name)
        assertEquals(128, read("7 " + "x".repeat(1000)).devices.single().name.length)
        for (time in listOf("-5", "+5", "\u0665", "", "1".repeat(19))) assertEquals(NetAnswer.UNKNOWN, read("$time x"), time)
        assertEquals(NetAnswer.UNKNOWN, NetAnswer.read("noise\n".repeat(50_000) + listed, 0))
        assertEquals(NetResult.LISTED, NetAnswer.read("noise\n".repeat(1_000) + listed, 0).result)
    }

    @Test
    fun nothingGoesUnderAnotherSshKeyThanTheComparedOne() = runTest {
        for (now in listOf("SHA256:b", null)) {
            savedSsh = now
            val admin = admin(said("off"))
            assertEquals(NetResult.SSH_CHANGED, admin.off().answer.result)
            assertEquals(NetResult.SSH_CHANGED, admin.list().result)
        }
        assertEquals(emptyList<String>(), sent)
    }

    @Test
    fun aSuccessOfAnotherCommandIsNoSuccess() = runTest {
        assertEquals(NetAction.UNKNOWN, admin(said("revoked")).off().answer.action)
    }

    @Test
    fun anAddressThatIsNoneNeverReachesTheShell() = runTest {
        assertEquals(NetReason.BAD_ADDR, admin(said("on")).on("1.2.3.4:1; reboot", seen).answer.reason)
        assertFailsWith<IllegalArgumentException> { admin(said("gone")).revoke("a b", pin) }
        assertEquals(emptyList<String>(), sent)
    }

    @Test
    fun aSuccessWithoutPinOrAddressIsUnknown() {
        val p = "CRD_NET_PIN $pin\n"
        val a = "CRD_NET_ADDR 10.0.0.1:1\n"
        fun read(body: String, head: String = "paired") = NetAnswer.read("CRD_NET $head\n${body}CRD_END\n", 0).action
        assertEquals(NetAction.DONE, read(p + a))
        for (bad in listOf("", p, a, p + p + a, p + "CRD_NET_ADDR -\n", "CRD_NET_PIN -\n$a", "CRD_NET_PIN ${pin.uppercase()}\n$a", "$p${a}CRD_NET_DEVICE x\n")) {
            assertEquals(NetAction.UNKNOWN, read(bad), bad)
        }
        assertEquals(NetAction.UNKNOWN, read(p + a, "listed"), "a list without its state")
        assertEquals(NetAction.UNKNOWN, read(p + a, "paired now"))
    }

    @Test
    fun aBrokenListIsUnknownNotEmpty() {
        fun list(devices: String) = NetAnswer.read(listed.replace("devices=missing", "devices=$devices"), 0)
        assertEquals(NetResult.LISTED, list("bad").result)
        assertFalse(list("bad").devicesKnown)
        assertFalse(list("later").devicesKnown)
        assertEquals(listOf(true, true), listOf(list("ok").devicesKnown, list("missing").devicesKnown))
        assertTrue(list("ok later=x").devicesKnown)
        assertFalse(NetAnswer.read(listed.replace("dir=ok", "dir=bad"), 0).devicesKnown)
    }

    @Test
    fun aTakenNameOrKeyWithoutItsLineIsUnknown() {
        val line = "CRD_NET_DEVICE $pin d 7 x\n"
        fun read(reason: String, lines: String) = NetAnswer.read("CRD_NET_BEGIN\nCRD_NET refused $reason\n${lines}CRD_END\n", 1).action
        for (reason in listOf("dev-taken", "key-taken")) {
            assertEquals(NetAction.ASK, read(reason, line))
            for (bad in listOf("", line + line, "CRD_NET_DEVICE $pin d\n")) assertEquals(NetAction.UNKNOWN, read(reason, bad), bad)
        }
        assertEquals(listOf(NetAction.ASK, NetAction.ASK, NetAction.UNKNOWN), listOf("", line, line + line).map { read("changed", it) })
    }

    @Test
    fun aCrdThatHasBegunIsNoMissingCrd() {
        for (exit in listOf(2, 126, 127)) {
            for (noise in listOf("", "CRD_NETWORK is up\n")) assertEquals(NetResult.UNSUPPORTED, NetAnswer.read(noise, exit).result)
            for (cut in listOf("CRD_NET_BEGIN\n", "noiseCRD_NET_BEGIN", "CRD_NET pai")) assertEquals(NetAnswer.UNKNOWN, NetAnswer.read(cut, exit), cut)
        }
        assertEquals(NetResult.OFF, NetAnswer.read("noiseCRD_NET_BEGIN\nCRD_NET off\nCRD_END\n", 0).result)
    }

    @Test
    fun aListWithAFieldMissingTwiceOrBrokenIsUnknown() {
        assertEquals(NetResult.LISTED, NetAnswer.read(listed, 0).result)
        for (line in listed.lines().filter { it.startsWith("CRD_NET_") }) {
            assertEquals(NetAnswer.UNKNOWN, NetAnswer.read(listed.replace(line + "\n", ""), 0), "without $line")
            assertEquals(NetAnswer.UNKNOWN, NetAnswer.read(listed.replace(line, "$line\n$line"), 0), "twice $line")
        }
        for ((a, b) in listOf(" key=missing" to "", "key=missing" to "key=ok key=missing", "key=missing" to "key=", "key=missing" to "key")) {
            assertEquals(NetAnswer.UNKNOWN, NetAnswer.read(listed.replace(a, b), 0), b)
        }
    }
}
