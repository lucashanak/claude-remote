package com.clauderemote.session

/** How [SessionOrchestrator.restartClaude] ended; only [DONE] is a restart that surely ran. */
enum class RestartOutcome {
    DONE,
    /** No conversation id yet: nothing the new process could resume. */
    NO_CONVERSATION,
    NOT_CONNECTED,
    /** Not sent: the server had no free channel for it. */
    NO_ROOM,
    /** Sent, and no good answer came back: the pane may have been respawned or not. */
    UNCONFIRMED,
}
