package com.clauderemote.session.service.crp.pair

import com.clauderemote.session.service.ExecResult
import com.clauderemote.storage.KeyValueStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

/** `protocol/crp/net/admin.json`, beside the golden vectors the build hands to the tests. */
internal object AdminVectors {
    val json: JsonObject = Json.parseToJsonElement(
        File(File(System.getProperty("crp.golden")).parentFile, "net/admin.json").readText(),
    ).jsonObject

    fun list(name: String): JsonArray = json[name]!!.jsonArray
}

internal fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

internal class MemoryStore : KeyValueStore {
    val map = LinkedHashMap<String, String>()
    var failWrites = false
    var onWrite: () -> Unit = {}
    override fun getString(key: String, default: String) = map[key] ?: default
    override fun putString(key: String, value: String) = error("not durable")
    /** Like Android's: a failed write is not told. */
    override fun putStringSync(key: String, value: String) { if (!failWrites) map[key] = value }
    override fun putStringOrThrow(key: String, value: String) {
        onWrite()
        if (failWrites) throw java.io.IOException("disk full")
        map[key] = value
    }
    override fun getInt(key: String, default: Int) = error("unused")
    override fun putInt(key: String, value: Int) = error("unused")
    override fun getBoolean(key: String, default: Boolean) = error("unused")
    override fun putBoolean(key: String, value: Boolean) = error("unused")
}

/** A device key in memory that counts what was asked of it. */
internal class MemoryKeys(var state: DeviceKeyState = DeviceKeyState.Missing) : DeviceKeys {
    var made = 0
    override fun read() = state
    override fun create(): DeviceKeyState { if (state == DeviceKeyState.Missing) make(); return state }
    override fun replace(): DeviceKeyState { make(); return state }
    private fun make() { made++; state = newKey() }
}

internal fun newKey(): DeviceKeyState.Ready =
    KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        .let { readyKey(it.private, it.public)!! }

/** The server's side of `crd net` as far as pairing needs it; [lose] says for the n-th command whether its answer is lost. */
internal class FakeNet : NetExec {
    var pin = "c5".repeat(32)
    var addr = "10.0.0.5:8443"
    /** The entry was set up once. */
    var isSetUp = true
    /** The switch-off that lies at the server, `-` = none. */
    var switch = "-"
    val devices = ArrayList<NetDevice>()
    val sent = ArrayList<String>()
    /** The key of the server this connection really goes to. */
    var hostKey = "SHA256:one"
    /** An exec that sends over any connection, whatever key it is given. */
    var careless = false
    var before: suspend (n: Int) -> Unit = {}
    var after: suspend (n: Int) -> Unit = {}
    var answer: (n: Int, cmd: String) -> String? = { _, _ -> null }

    override suspend fun run(serverId: String, hostKey: String, cmd: String, stdin: ByteArray?, totalMs: Long): NetSent {
        if (hostKey != this.hostKey && !careless) return NetSent.OtherHostKey
        val args = cmd.removePrefix(NetAdmin.CRD + " net ")
        sent += args
        val n = sent.size
        before(n)
        val out = answer(n, args) ?: handle(args.split(' '), stdin)
        after(n)
        return NetSent.Answered(ExecResult(out, 0), this.hostKey)
    }

    private fun handle(args: List<String>, stdin: ByteArray?): String = when (args[0]) {
        "pair" -> pair(stdin!!.decodeToString().split('\n'))
        "revoke" -> if (devices.removeAll { it.dev == args[1] && it.pin == args[2] }) end("revoked") else end("gone")
        "list" -> end(
            "listed", *(if (isSetUp) server() else arrayOf("CRD_NET_PIN -", "CRD_NET_ADDR -")), *devices.map(::line).toTypedArray(), "CRD_NET_SWITCH $switch",
            "CRD_NET_ENTRY " + if (switch != "-") "closed crd-net.off" else if (!isSetUp) "closed crd-net.on" else if (devices.isEmpty()) "closed no-devices" else "ready",
            "CRD_NET_FILES dir=ok on=${if (isSetUp) "ok" else "missing"} off=${if (switch == "-") "absent" else "present"} crd-off=absent key=${if (isSetUp) "ok" else "missing"} devices=ok",
        )
        "on" -> if (args[2] != "'$switch'") end("refused changed") else { addr = args[1]; isSetUp = true; switch = "-"; end("on", *server()) }
        "off" -> { switch = "0123456789abcdef"; end("off") }
        "reset" -> { devices.clear(); pin = "d6".repeat(32); isSetUp = false; switch = "fedcba9876543210"; end("reset") }
        else -> error("not in this fake: $args")
    }

    private fun pair(l: List<String>): String {
        if (!isSetUp) return end("refused not-set-up")
        val (_, key, dev, name) = l
        val replace = l[4].takeIf { it.startsWith("replace ") }?.removePrefix("replace ")
        val there = devices.firstOrNull { it.dev == dev }
        val own = devices.firstOrNull { it.pin == key }
        return when {
            own != null && own.dev != dev -> end("refused key-taken", line(own))
            own != null -> end("paired", *server())
            there == null && replace != null -> end("refused changed")
            there != null && replace == null -> end("refused dev-taken", line(there))
            there != null && there.pin != replace -> end("refused changed", line(there))
            else -> {
                devices.remove(there)
                devices += NetDevice(key, dev, 7, name)
                end(if (there == null) "paired" else "replaced", *server())
            }
        }
    }

    private fun server() = arrayOf("CRD_NET_PIN $pin", "CRD_NET_ADDR $addr")
    private fun line(d: NetDevice) = "CRD_NET_DEVICE ${d.pin} ${d.dev} ${d.added} ${d.name}"
    fun end(result: String, vararg lines: String) = (listOf("CRD_NET $result") + lines + "CRD_END").joinToString("") { it + "\n" }
}
