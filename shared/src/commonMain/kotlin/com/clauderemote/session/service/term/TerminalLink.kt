package com.clauderemote.session.service.term

/**
 * Where the terminal of one tab goes right now: what is typed into it and the size of its view. Its output does not pass
 * through here (every source hands it to the orchestrator's `terminalEmitter`). Got from `ConnectionRegistry.terminal`, the
 * one place that knows the order of the sources; asked for anew at every use, never kept (a reconnect replaces the source).
 */
internal interface TerminalLink {
    /** Both: false = not taken. */
    fun text(data: String): Boolean
    fun bytes(data: ByteArray): Boolean
    /** An answer of the emulator to a query in the output. */
    fun reply(data: ByteArray) { bytes(data) }
    fun resize(cols: Int, rows: Int)
}
