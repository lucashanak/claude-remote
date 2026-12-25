package com.clauderemote.ui

import java.text.Normalizer

/**
 * What typing into a list's filter finds: every word of the query, in any order and in any of the fields, without
 * regard to case and diacritics ("kosik eshop" finds "košík" in ~/eshop). A slash is an ordinary character ("/cl").
 */
internal object TextMatch {
    private val marks = Regex("\\p{M}+")
    private val spaces = Regex("\\s+")

    fun fold(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFD).replace(marks, "").lowercase()

    fun matches(query: String, vararg fields: String): Boolean {
        val words = fold(query).split(spaces).filter { it.isNotEmpty() }
        if (words.isEmpty()) return true
        val text = fields.joinToString("\n") { fold(it) }
        return words.all { it in text }
    }
}
