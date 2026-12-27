package com.clauderemote.session

/** Finds the questions for the default colours (OSC 10 and 11) in live output that no emulator gets, also one cut between two pieces. */
internal class ColorQueries {
    private var rest = ""

    /** What an emulator with these colours (RGB) answers to the questions that end in [text]; null = there is none. */
    fun answers(text: String, fg: Int, bg: Int): String? {
        val all = rest + text
        rest = CUT.find(all)?.value.orEmpty()
        if ("\u001b]1" !in all) return null
        return QUERY.findAll(all).joinToString("") { m ->
            val (which, end) = m.destructured
            "\u001b]$which;rgb:${hex(if (which == "10") fg else bg)}$end"
        }.ifEmpty { null }
    }

    private fun hex(rgb: Int) = listOf(16, 8, 0).joinToString("/") { (rgb shr it and 0xff).toString(16).padStart(2, '0').repeat(2) }

    private companion object {
        val QUERY = Regex("\u001b\\](1[01]);\\?(\u0007|\u001b\\\\)")
        /** The beginning of a question at the end of a piece. */
        val CUT = Regex("\u001b(\\](1([01](;(\\?\u001b?)?)?)?)?)?$")
    }
}
