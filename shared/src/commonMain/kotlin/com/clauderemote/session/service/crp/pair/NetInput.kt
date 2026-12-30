package com.clauderemote.session.service.crp.pair

import com.clauderemote.session.service.crp.carrier.KeyPin

/** What goes into the commands of `crd net`: checked here, so nothing odd ever reaches a shell or the server's list. */
internal object NetInput {
    private val DEV = Regex("[A-Za-z0-9._-]{1,64}")
    private val ADDR = Regex("""([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3}):([0-9]{1,5})""") // \d takes other digits on Android
    private const val NAME_BYTES = 128

    /** The invisible characters the server refuses in a name (`admin.json`, "hidden"); controls and surrogates apart. */
    private val HIDDEN = listOf(
        0xAD..0xAD, 0x600..0x605, 0x61C..0x61C, 0x6DD..0x6DD, 0x70F..0x70F,
        0x890..0x891, 0x8E2..0x8E2, 0x180E..0x180E, 0x200B..0x200F, 0x2028..0x202E,
        0x2060..0x2064, 0x2066..0x206F, 0xFEFF..0xFEFF, 0xFFF9..0xFFFB, 0x110BD..0x110BD,
        0x110CD..0x110CD, 0x13430..0x1343F, 0x1BCA0..0x1BCA3, 0x1D173..0x1D17A, 0xE0001..0xE0001,
        0xE0020..0xE007F,
    )

    /** Letters and symbols that show nothing (`admin.json`, "blank"). */
    private val BLANK = listOf(0x115F..0x1160, 0x2800..0x2800, 0x3164..0x3164, 0xFFA0..0xFFA0, 0x1D159..0x1D159)

    private val SWITCH = Regex("[0-9a-f]{16}|-|[?]")

    /** The value of `CRD_NET_SWITCH`. */
    fun isSwitch(s: String): Boolean = SWITCH.matches(s)

    /** A name as the server sent it, safe to show: what a name must not hold becomes U+FFFD, and it ends at 128 bytes. */
    fun shownName(raw: String): String = cut(codePoints(raw).map { if (allowed(it)) it else 0xFFFD })

    fun isDev(s: String): Boolean = DEV.matches(s)

    /** The shape `<IPv4>:<port>` without leading zeros. Whether the network is a private one is the server's to say. */
    fun isAddr(s: String): Boolean {
        val n = ADDR.matchEntire(s)?.groupValues?.drop(1) ?: return false
        return n.none { it.length > 1 && it[0] == '0' } && n.take(4).all { it.toInt() <= 255 } && n[4].toInt() in 1..65535
    }

    fun isHidden(codePoint: Int): Boolean = HIDDEN.any { codePoint in it }

    fun isBlank(codePoint: Int): Boolean = BLANK.any { codePoint in it }

    fun isName(s: String): Boolean =
        s.isNotEmpty() && s.toByteArray(Charsets.UTF_8).size <= NAME_BYTES &&
            !s.first().isWhitespace() && !s.last().isWhitespace() && codePoints(s).run { all(::allowed) && any(::visible) }

    /** A name made of [raw] (the model of the phone, the name of the computer): what is not allowed is left out. */
    fun cleanName(raw: String): String {
        return cut(codePoints(raw).filter(::allowed)).trim().takeIf(::isName) ?: "device"
    }

    private fun cut(points: List<Int>): String {
        val kept = StringBuilder()
        var bytes = 0
        for (cp in points) {
            val c = String(Character.toChars(cp))
            bytes += c.toByteArray(Charsets.UTF_8).size
            if (bytes > NAME_BYTES) break
            kept.append(c)
        }
        return kept.toString()
    }

    /** The whole stdin of `crd net pair`: the lines are told apart by their position, `end` closes them. */
    fun pair(pin: String, dev: String, name: String, replace: String? = null): ByteArray {
        require(KeyPin.isPin(pin) && isDev(dev) && isName(name) && (replace == null || KeyPin.isPin(replace))) { "not a pair input" }
        return listOfNotNull("crd-pair 1", pin, dev, name, replace?.let { "replace $it" }, "end")
            .joinToString("") { it + "\n" }.toByteArray(Charsets.UTF_8)
    }

    private fun allowed(cp: Int) = !Character.isISOControl(cp) && cp !in 0xD800..0xDFFF && !isHidden(cp)

    /** A letter, number, punctuation or symbol that shows something. */
    private fun visible(cp: Int) = !isBlank(cp) && cp.let(Character::getType).toByte() in SHOWN

    private val SHOWN = setOf(
        Character.UPPERCASE_LETTER, Character.LOWERCASE_LETTER, Character.TITLECASE_LETTER, Character.MODIFIER_LETTER,
        Character.OTHER_LETTER, Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER,
        Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION, Character.END_PUNCTUATION,
        Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION, Character.OTHER_PUNCTUATION,
        Character.MATH_SYMBOL, Character.CURRENCY_SYMBOL, Character.MODIFIER_SYMBOL, Character.OTHER_SYMBOL,
    )

    private fun codePoints(s: String): List<Int> {
        val out = ArrayList<Int>(s.length)
        var i = 0
        while (i < s.length) s.codePointAt(i).let { out += it; i += Character.charCount(it) }
        return out
    }
}
