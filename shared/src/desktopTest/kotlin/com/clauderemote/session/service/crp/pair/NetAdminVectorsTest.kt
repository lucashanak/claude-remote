package com.clauderemote.session.service.crp.pair

import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.crp.carrier.KeyPin
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The client of `crd net` against `protocol/crp/net/admin.json`, the contract it shares with crd. */
class NetAdminVectorsTest {
    private val ssh = ComparedSsh("s", "SHA256:a", ComparedWith.CONSOLE, 1)

    private fun seen(switch: String) = NetAnswer(NetResult.LISTED, switch = switch, server = "s", ssh = ssh.fingerprint)

    private fun check(read: JsonObject, a: NetAnswer, case: String) {
        val word = if (a.result == NetResult.UNSUPPORTED) "unsupported" else a.result.word
        assertEquals(read.str("result"), word, case)
        assertEquals(read.str("action"), a.action.name.lowercase(), case)
        assertEquals(read.str("reason"), a.reason?.word, case)
        assertEquals(read.str("pin"), a.pin, case)
        assertEquals(read.str("addr"), a.addr, case)
        assertEquals(read.str("switch"), a.switch, case)
        assertEquals(read.str("entry"), a.entry, case)
        assertEquals(read["files"]?.jsonObject?.mapValues { it.value.jsonPrimitive.content }.orEmpty(), a.files, case)
        val devices = read["devices"]?.jsonArray.orEmpty().map { it.jsonObject }
            .map { NetDevice(it.str("pin")!!, it.str("dev")!!, it["added"]!!.jsonPrimitive.long, it.str("name")!!) }
        assertEquals(devices, a.devices, case)
        if (a.result == NetResult.LISTED) assertEquals("devices" in read, a.devicesKnown, case)
        assertEquals(emptySet(), read.keys - setOf("result", "action", "reason", "pin", "addr", "switch", "entry", "files", "devices"), case)
    }

    @Test
    fun everyAnswerIsReadAsTheVectorsSay() {
        val answers = AdminVectors.list("answers").map { it.jsonObject }
        assertTrue(answers.size >= 97)
        for (v in answers) check(v["read"]!!.jsonObject, NetAnswer.read(v.str("stdout")!!, v["exit"]!!.jsonPrimitive.intOrNull), v.str("name")!!)
    }

    /** The vectors' own server never looks at `read`, so this is the only place that notices a wrong one. */
    @Test
    fun aChangeOfAnyPartOfAnAnswerIsNoticed() {
        fun changes(e: JsonElement): List<JsonElement> = when (e) {
            is JsonObject -> e.flatMap { (k, v) -> changes(v).map { JsonObject(e + (k to it)) } + JsonObject(e - k) }
            is JsonArray -> e.indices.flatMap { i -> changes(e[i]).map { JsonArray(e.toMutableList().apply { set(i, it) }) } + JsonArray(e - e[i]) }
            is JsonPrimitive -> listOf(JsonPrimitive(if (e.isString) e.content + "x" else "7"))
        }
        var tried = 0
        for (v in AdminVectors.list("answers").map { it.jsonObject }) {
            val answer = NetAnswer.read(v.str("stdout")!!, v["exit"]!!.jsonPrimitive.intOrNull)
            for (changed in changes(v["read"]!!)) {
                tried++
                assertTrue(runCatching { check(changed.jsonObject, answer, "") }.isFailure, "${v.str("name")}: $changed")
            }
        }
        assertTrue(tried > 300, "$tried")
    }

    @Test
    fun everyCommandIsRepeatedAsTheVectorsSay() = runTest {
        val pin = "a".repeat(64)
        for ((name, c) in AdminVectors.json["commands"]!!.jsonObject) {
            val v = c.jsonObject
            for (word in listOf("results", "refusals", "unknowns")) for (w in v[word]!!.jsonArray.map { it.jsonPrimitive.content }) {
                assertTrue(if (word == "results") NetResult.entries.any { it.word == w } else NetReason.entries.any { it.word == w }, w)
            }
            val repeats = v.str("after_unknown") == "repeat"
            for ((answer, times) in listOf("unknown io" to if (repeats) 2 else 1, "refused busy" to if (repeats) 3 else 1)) {
                val sent = ArrayList<String>()
                val admin = NetAdmin(ssh, { ssh.fingerprint }) { _, _, cmd, _, _ ->
                    sent += cmd.split(' ')[2]
                    NetSent.Answered(ExecResult("CRD_NET_BEGIN\nCRD_NET $answer\nCRD_END\n", 3), ssh.fingerprint)
                }
                when (name) {
                    "pair" -> admin.pair(pin, "d", "n")
                    "on" -> admin.on("10.0.0.1:1", seen("-"))
                    "off" -> admin.off()
                    "list" -> admin.list()
                    "revoke" -> admin.revoke("d", pin)
                    "reset" -> admin.reset()
                    else -> error("a command this client does not know: $name")
                }
                assertEquals(times, sent.count { it == name }, "$name after $answer")
                assertEquals(name != "list" && answer == "unknown io", name != "list" && "list" in sent, "$name after $answer")
            }
        }
    }

    @Test
    fun everyFlowIsSentAndReadAsTheVectorsSay() = runTest {
        val notOurs = ArrayList<String>()
        var steps = 0
        for (flow in AdminVectors.list("flows").map { it.jsonObject }) for (step in flow["steps"]!!.jsonArray.map { it.jsonObject }) {
            val argv = step["argv"]!!.jsonArray.map { it.jsonPrimitive.content }
            val case = "${flow.str("name")}: $argv"
            var sent = 0
            val admin = NetAdmin(ssh, { ssh.fingerprint }) { server, hostKey, cmd, stdin, _ ->
                assertEquals("s", server)
                assertEquals(ssh.fingerprint, hostKey)
                if (sent > 0 && step["read"]!!.jsonObject.str("result") in setOf("unknown", "on") && cmd.endsWith(" list")) return@NetAdmin NetSent.NoRoute
                sent++
                assertEquals("~/.claude-remote/crd/bin/crd " + argv.take(3).joinToString(" ") + argv.drop(3).joinToString("") { if (argv[1] == "on") " '$it'" else " $it" }, cmd, case)
                assertEquals(step.str("stdin"), stdin?.decodeToString(), case)
                NetSent.Answered(ExecResult(step.str("stdout")!!, step["exit"]!!.jsonPrimitive.intOrNull ?: -1), ssh.fingerprint)
            }
            val answer = when (argv.drop(1).firstOrNull().takeIf { argv.size == SIZES[argv.getOrNull(1)] }) {
                "list" -> admin.list()
                "on" -> if (NetInput.isSwitch(argv[3])) admin.on(argv[2], seen(argv[3])).answer else null
                "off" -> admin.off().answer
                "reset" -> admin.reset().answer
                "revoke" -> if (NetInput.isDev(argv[2]) && KeyPin.isPin(argv[3])) admin.revoke(argv[2], argv[3]).answer else null
                "pair" -> step.str("stdin")!!.split('\n').let { l ->
                    admin.pair(l[1], l[2], l[3], l[4].takeIf { it != "end" }?.removePrefix("replace ")).answer
                }
                else -> null
            }
            if (answer == null) { notOurs += case; continue }
            steps++
            check(step["read"]!!.jsonObject, answer, case)
            assertTrue(sent > 0 || answer.reason == NetReason.BAD_ADDR, case)
        }
        assertTrue(steps >= 40, "only $steps steps ran")
        assertTrue(notOurs.all { it.startsWith("wrong use: ") || it.startsWith("arguments of revoke that are no dev and pin: ") ||
            it.startsWith("a switch in the command that is none: ") }, notOurs.toString())
    }

    @Test
    fun theWordsAndTheirActionsAreThoseOfTheVectors() {
        fun actions(name: String) = AdminVectors.json[name]!!.jsonObject.mapValues { it.value.jsonObject.str("action")?.uppercase() }
        assertEquals(actions("results"), NetResult.entries.filter { it.word != null }.associate { it.word!! to it.action?.name })
        assertEquals(actions("reasons"), NetReason.entries.associate { it.word to it.action.name })
        assertEquals(AdminVectors.json["actions"]!!.jsonObject.keys, NetAction.entries.map { it.name.lowercase() }.toSet())
        assertEquals(AdminVectors.json["limits"]!!.jsonObject["settle_s"]!!.jsonPrimitive.long * 1000, NetAdmin.SETTLE_MS)
        val limits = AdminVectors.json["limits"]!!.jsonObject
        fun limit(name: String) = limits[name]!!.jsonPrimitive.long
        assertTrue(NetAdmin.TOTAL_MS >= (limit("input_wait_s") + limit("lock_wait_s") + 5) * 1000, "the server may take its time, and so may the way")
        assertTrue(NetInput.isName("x".repeat(limit("name_bytes").toInt())))
        assertTrue(!NetInput.isName("x".repeat(limit("name_bytes").toInt() + 1)))
    }

    @Test
    fun theInputOfPairIsByteForByteThatOfTheVectors() {
        var good = 0
        var badNames = 0
        for (v in AdminVectors.list("pair_input").map { it.jsonObject }) {
            val bytes = v.str("hex")!!.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val case = v.str("name")!!
            val p = v["pair"]?.jsonObject
            if (p != null) {
                good++
                val made = NetInput.pair(p.str("pin")!!, p.str("dev")!!, p.str("name")!!, p.str("replace"))
                val sent = if (case == "nothing after end is read") bytes.copyOf(made.size) else bytes
                assertContentEquals(sent, made, case)
            } else if (v.str("refused") == "bad-name") {
                // not UTF-8 cannot come out of a String; a lone surrogate can
                val name = if ("surrogate" in case) "a\uD800b" else bytes.decodeToString().split('\n')[3]
                if (case == "name is not UTF-8") continue
                badNames++
                assertTrue(!NetInput.isName(name), case)
                assertFailsWith<IllegalArgumentException>(case) { NetInput.pair("a".repeat(64), "p", name) }
                assertTrue(NetInput.isName(NetInput.cleanName(name)), case)
            }
        }
        assertTrue(good >= 7 && badNames >= 20, "$good $badNames")
        val limit = AdminVectors.json["limits"]!!.jsonObject["input_bytes"]!!.jsonPrimitive.long
        assertTrue(NetInput.pair("a".repeat(64), "d".repeat(64), "x".repeat(128), "b".repeat(64)).size < limit)
    }

    @Test
    fun theHiddenAndBlankCharactersAreThoseOfTheVectors() {
        fun ranges(name: String) = AdminVectors.list(name).map { r -> r.jsonArray.map { it.jsonPrimitive.content.toInt(16) }.let { it[0]..it[1] } }
        val hidden = ranges("hidden")
        val blank = ranges("blank")
        for (cp in 0..0x10FFFF) {
            assertEquals(hidden.any { cp in it }, NetInput.isHidden(cp), "U+%04X".format(cp))
            assertEquals(blank.any { cp in it }, NetInput.isBlank(cp), "U+%04X".format(cp))
        }
    }

    @Test
    fun addressesAndNames() {
        for (ok in listOf("192.168.1.10:8443", "127.0.0.1:1", "10.0.0.1:65535")) assertTrue(NetInput.isAddr(ok), ok)
        for (bad in listOf("", "h:1", "1.2.3.4", "1.2.3.4:0", "1.2.3.4:65536", "1.2.3.256:1", "01.2.3.4:1", "1.2.3.4:1;id", "1.2.3.4:1\n", "::1:1", "\u0661.2.3.4:1", "1.2.3.4:\u0661")) {
            assertTrue(!NetInput.isAddr(bad), bad)
        }
        assertEquals("Pixel 9", NetInput.cleanName(" Pixel\u200B 9\n"))
        assertEquals("device", NetInput.cleanName("\u0000 \u00A0"))
        assertEquals(126, NetInput.cleanName("\uD83D\uDCF1".repeat(31) + "xx" + "\uD83D\uDCF1").toByteArray().size)
    }

    private companion object {
        val SIZES = mapOf("list" to 2, "on" to 4, "off" to 2, "reset" to 2, "revoke" to 4, "pair" to 2)
    }
}
