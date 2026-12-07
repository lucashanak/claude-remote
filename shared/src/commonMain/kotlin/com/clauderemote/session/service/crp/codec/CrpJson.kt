@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.clauderemote.session.service.crp.codec

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral

/**
 * The header JSON of CRP/1 (§3.1): a canonical writer and a strict reader, both over kotlinx [JsonElement]s.
 *
 * Writer: keys sorted by code point, no whitespace, strings in UTF-8 NOT `\u`-escaped (U+2028/2029, `<`, `>`, `&`, DEL
 * raw); only `"`, `\` and C0 controls are escaped (`\b \t \n \f \r` short, the rest `\u00xx` lowercase) — byte for byte
 * what `gen.py: canon` (`json.dumps(sort_keys, separators, ensure_ascii=False)`) writes. kotlinx `encodeToString` does
 * not sort keys and must not be used for headers.
 *
 * Reader: RFC 8259 JSON as Python's `json.loads` accepts it in strict mode (raw control characters inside a string are
 * an error), minus Python's `NaN`/`Infinity` extensions; numbers keep their literal text, so an integer check sees
 * exactly what arrived. kotlinx `parseToJsonElement` is not used because it takes unquoted literals (`{"a":abc}`)
 * that the reference rejects.
 */
internal object CrpJson {
    /** Canonical bytes of [obj]; the empty object is the empty header (`hlen` 0), as `gen.py: encode`. */
    fun canonicalHeader(obj: JsonObject): ByteArray =
        if (obj.isEmpty()) ByteArray(0) else canonical(obj).toByteArray(Charsets.UTF_8)

    fun canonical(e: JsonElement): String = StringBuilder().also { write(e, it) }.toString()

    private val codePointOrder = Comparator<String> { a, b ->
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a.codePointAt(i)
            val cb = b.codePointAt(j)
            if (ca != cb) return@Comparator ca.compareTo(cb)
            i += Character.charCount(ca)
            j += Character.charCount(cb)
        }
        (a.length - i).compareTo(b.length - j)
    }

    private fun write(e: JsonElement, out: StringBuilder) {
        when (e) {
            is JsonObject -> {
                out.append('{')
                var first = true
                for (k in e.keys.sortedWith(codePointOrder)) {
                    if (!first) out.append(',')
                    first = false
                    writeString(k, out)
                    out.append(':')
                    write(e.getValue(k), out)
                }
                out.append('}')
            }
            is JsonArray -> {
                out.append('[')
                e.forEachIndexed { i, v -> if (i > 0) out.append(','); write(v, out) }
                out.append(']')
            }
            is JsonNull -> out.append("null")
            is JsonPrimitive -> if (e.isString) writeString(e.content, out) else out.append(e.content)
        }
    }

    private fun writeString(s: String, out: StringBuilder) {
        out.append('"')
        for (c in s) {
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\b' -> out.append("\\b")
                c == '\t' -> out.append("\\t")
                c == '\n' -> out.append("\\n")
                c == '\u000C' -> out.append("\\f")
                c == '\r' -> out.append("\\r")
                c.code < 0x20 -> out.append("\\u00").append(HEX[c.code shr 4]).append(HEX[c.code and 0xF])
                else -> out.append(c)
            }
        }
        out.append('"')
    }

    private val HEX = "0123456789abcdef".toCharArray()

    /** Parse [text] strictly; any deviation throws [IllegalArgumentException]. */
    fun parse(text: String): JsonElement = Reader(text).run {
        ws()
        val v = value(0)
        ws()
        if (pos != text.length) fail("trailing characters")
        v
    }

    private const val MAX_DEPTH = 64

    private class Reader(val s: String) {
        var pos = 0

        fun fail(why: String): Nothing = throw IllegalArgumentException("JSON: $why at $pos")

        fun ws() {
            while (pos < s.length && (s[pos] == ' ' || s[pos] == '\t' || s[pos] == '\n' || s[pos] == '\r')) pos++
        }

        fun value(depth: Int): JsonElement {
            if (depth > MAX_DEPTH) fail("nesting too deep")
            if (pos >= s.length) fail("unexpected end")
            return when (val c = s[pos]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> JsonPrimitive(str())
                't' -> lit("true", JsonPrimitive(true))
                'f' -> lit("false", JsonPrimitive(false))
                'n' -> lit("null", JsonNull)
                else -> if (c == '-' || c in '0'..'9') num() else fail("unexpected '$c'")
            }
        }

        fun lit(word: String, v: JsonElement): JsonElement {
            if (!s.startsWith(word, pos)) fail("bad literal")
            pos += word.length
            return v
        }

        fun obj(depth: Int): JsonObject {
            pos++ // {
            val m = LinkedHashMap<String, JsonElement>()
            ws()
            if (pos < s.length && s[pos] == '}') { pos++; return JsonObject(m) }
            while (true) {
                ws()
                if (pos >= s.length || s[pos] != '"') fail("expected a key")
                val k = str()
                ws()
                if (pos >= s.length || s[pos] != ':') fail("expected ':'")
                pos++
                ws()
                m[k] = value(depth + 1) // a repeated key: the last one wins, as json.loads
                ws()
                if (pos >= s.length) fail("unterminated object")
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> { pos++; return JsonObject(m) }
                    else -> fail("expected ',' or '}'")
                }
            }
        }

        fun arr(depth: Int): JsonArray {
            pos++ // [
            val l = ArrayList<JsonElement>()
            ws()
            if (pos < s.length && s[pos] == ']') { pos++; return JsonArray(l) }
            while (true) {
                ws()
                l += value(depth + 1)
                ws()
                if (pos >= s.length) fail("unterminated array")
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> { pos++; return JsonArray(l) }
                    else -> fail("expected ',' or ']'")
                }
            }
        }

        fun str(): String {
            pos++ // opening quote
            val b = StringBuilder()
            while (true) {
                if (pos >= s.length) fail("unterminated string")
                val c = s[pos++]
                when {
                    c == '"' -> return b.toString()
                    c == '\\' -> {
                        if (pos >= s.length) fail("bad escape")
                        when (val e = s[pos++]) {
                            '"' -> b.append('"'); '\\' -> b.append('\\'); '/' -> b.append('/')
                            'b' -> b.append('\b'); 'f' -> b.append('\u000C'); 'n' -> b.append('\n')
                            'r' -> b.append('\r'); 't' -> b.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) fail("bad \\u escape")
                                val h = s.substring(pos, pos + 4)
                                if (!h.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) fail("bad \\u escape")
                                b.append(h.toInt(16).toChar())
                                pos += 4
                            }
                            else -> fail("bad escape '\\$e'")
                        }
                    }
                    c.code < 0x20 -> fail("control character in a string")
                    else -> b.append(c)
                }
            }
        }

        fun num(): JsonElement {
            val start = pos
            if (s[pos] == '-') pos++
            if (pos >= s.length) fail("bad number")
            if (s[pos] == '0') pos++
            else if (s[pos] in '1'..'9') { while (pos < s.length && s[pos] in '0'..'9') pos++ }
            else fail("bad number")
            if (pos < s.length && s[pos] == '.') {
                pos++
                if (pos >= s.length || s[pos] !in '0'..'9') fail("bad fraction")
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                if (pos >= s.length || s[pos] !in '0'..'9') fail("bad exponent")
                while (pos < s.length && s[pos] in '0'..'9') pos++
            }
            return JsonUnquotedLiteral(s.substring(start, pos))
        }
    }

    private val INT_LITERAL = Regex("-?(0|[1-9][0-9]*)")
    private val LIMIT_53 = java.math.BigInteger.ONE.shiftLeft(53)

    /** The value as an integer when [e] is a JSON integer literal within 53 bits (sign included), else null. */
    fun intValue(e: JsonElement?): Long? {
        if (e !is JsonPrimitive || e is JsonNull || e.isString) return null
        if (!INT_LITERAL.matches(e.content)) return null
        val v = e.content.toBigInteger()
        if (v.abs() > LIMIT_53) return null
        return v.toLong()
    }

    fun stringValue(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content

    fun boolValue(e: JsonElement?): Boolean? =
        (e as? JsonPrimitive)?.takeIf { !it.isString && e !is JsonNull }?.content?.let {
            when (it) { "true" -> true; "false" -> false; else -> null }
        }
}
