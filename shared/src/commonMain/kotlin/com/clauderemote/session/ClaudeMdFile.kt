package com.clauderemote.session

/**
 * The CLAUDE.md the editor read, whole and verified: the one of the project's [folder] or, when the project has none, the
 * [global] one. A save goes to this file on this server, whatever tab is active by then. [sha] is the SHA-256 of the
 * content that was read, null = no such file yet.
 */
data class ClaudeMdFile(
    val serverId: String,
    val serverName: String,
    val folder: String,
    val global: Boolean,
    val text: String,
    val sha: String?,
) {
    val path: String get() = if (global) GLOBAL_PATH else "$folder/CLAUDE.md"

    /** The project's own file, to be created: it was read only as missing. */
    fun newInProject(): ClaudeMdFile = copy(global = false, text = "", sha = null)

    companion object {
        const val GLOBAL_PATH = "~/.claude/CLAUDE.md"
    }
}

/** How a save of a [ClaudeMdFile] ended. */
sealed interface ClaudeMdSave {
    /** The server confirmed it; [file] is what the file holds now. */
    data class Saved(val file: ClaudeMdFile) : ClaudeMdSave
    /** Not written: the file is no longer the one that was read. */
    data object Changed : ClaudeMdSave
    /** No confirmation from the server. */
    data object Failed : ClaudeMdSave
}
