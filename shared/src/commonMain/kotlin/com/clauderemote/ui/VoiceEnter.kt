package com.clauderemote.ui

/** The Enter that saved or asked: until it is released it is nobody else's, a raw terminal's least of all. UI thread. */
object VoiceEnter {
    /** X11 sends a held key as a release and a press in one moment. */
    private const val REPEAT_MS = 20L
    /** Longer than the wait before a held key repeats: a release that went elsewhere does not keep the key for ever. */
    private const val LOST_MS = 1_100L

    var spent = false
        private set
    private var pressedMs: Long? = null
    private var releasedMs: Long? = null

    /** By the press at [atMs]: the limit of a lost release counts from it. */
    fun spend(atMs: Long) {
        spent = true
        pressedMs = atMs
        releasedMs = null
    }

    /** An event of Enter: [down] true = pressed, false = released, null = the character. True = nobody gets it. */
    fun swallow(down: Boolean?, atMs: Long): Boolean {
        if (!spent) return false
        when (down) {
            true -> {
                val released = releasedMs
                val next = if (released != null) atMs - released > REPEAT_MS else pressedMs?.let { atMs - it > LOST_MS } == true
                if (next) { spent = false; return false }
                pressedMs = atMs
                releasedMs = null
            }
            false -> releasedMs = atMs
            null -> {}
        }
        return true
    }
}
