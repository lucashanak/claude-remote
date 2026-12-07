package com.clauderemote.session.service.crp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * The CRP/1 golden vectors, read straight from `protocol/crp/golden/` (the path comes from the Gradle system property
 * `crp.golden`, block "crp golden (B2 P)" in `shared/build.gradle.kts`; the directory is a task input). Every read file
 * is recorded so a test can prove it looked at all of them.
 */
internal object CrpGolden {
    val dir: File by lazy {
        val p = System.getProperty("crp.golden") ?: error("system property crp.golden is not set (shared/build.gradle.kts)")
        File(p).also { require(File(it, "index.json").isFile) { "no index.json in $it" } }
    }

    val read: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())

    private val cache = HashMap<String, JsonObject>()

    fun index(): JsonObject = load("index")

    fun ids(): List<String> = index()["vectors"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }

    @Synchronized
    fun load(id: String): JsonObject = cache.getOrPut(id) {
        val f = File(dir, "$id.json")
        read += f.name
        Json.parseToJsonElement(f.readText(Charsets.UTF_8)).jsonObject
    }

    /** The vector whose id starts with [prefix] (`"17"` → `17-rpc-exec-allowed`). */
    fun byNumber(prefix: String): JsonObject = load(ids().single { it.startsWith("$prefix-") })

    fun hex(s: String): ByteArray = ByteArray(s.length / 2) { ((Character.digit(s[2 * it], 16) shl 4) or Character.digit(s[2 * it + 1], 16)).toByte() }

    fun toHex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    fun str(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** One frame of a positive vector. */
    class Frame(val conn: String, val dir: String, val hex: String, val typeName: String, val header: JsonObject, val blobHex: String?) {
        val blob: ByteArray? get() = blobHex?.let { hex(it) }
    }

    class Stream(val conn: String, val dir: String, val excerpt: Boolean, val maxFrame: Int, val hex: String, val junkHex: String?)

    fun frames(v: JsonObject): List<Frame> = v["frames"]!!.jsonArray.map {
        val o = it.jsonObject
        Frame(
            o["conn"]!!.jsonPrimitive.content, o["dir"]!!.jsonPrimitive.content, o["hex"]!!.jsonPrimitive.content,
            o["typeName"]!!.jsonPrimitive.content, o["header"]!!.jsonObject, str(o["blobHex"]),
        )
    }

    fun streams(v: JsonObject): List<Stream> = v["streams"]!!.jsonArray.map {
        val o = it.jsonObject
        Stream(
            o["conn"]!!.jsonPrimitive.content, o["dir"]!!.jsonPrimitive.content, o["excerpt"]!!.jsonPrimitive.content == "true",
            o["maxFrame"]!!.jsonPrimitive.content.toInt(), o["hex"]!!.jsonPrimitive.content, str(o["junkHex"]),
        )
    }

    fun expect(v: JsonObject): JsonObject = v["expect"]!!.jsonObject

    fun isNull(e: JsonElement?): Boolean = e == null || e is JsonNull

    fun arr(e: JsonElement?): JsonArray = e!!.jsonArray
}
