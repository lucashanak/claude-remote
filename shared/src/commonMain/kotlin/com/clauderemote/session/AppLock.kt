package com.clauderemote.session

/** The decisions of the app lock (Settings → Biometric lock); the prompt itself is Android's BiometricPrompt. */
object AppLock {
    enum class State { LOCKED, UNLOCKED, CLOSE_APP }

    enum class Entry {
        ASK,
        /** The phone has no screen lock at all: nothing could ever unlock the app, so it may be switched off. */
        NO_SCREEN_LOCK,
    }

    /** BiometricPrompt.ERROR_USER_CANCELED and ERROR_NEGATIVE_BUTTON: the user gave up. */
    private const val USER_CANCELED = 10
    private const val NEGATIVE_BUTTON = 13

    /** A [recreated] activity keeps what this process already unlocked; a new start always asks. */
    fun lockedAtStart(enabled: Boolean, recreated: Boolean, unlockedBefore: Boolean): Boolean =
        enabled && !(recreated && unlockedBefore)

    /** What the prompt's end means: [errorCode] null = authenticated. Any error the user did not choose keeps the lock. */
    fun afterPrompt(errorCode: Int?): State = when (errorCode) {
        null -> State.UNLOCKED
        USER_CANCELED, NEGATIVE_BUTTON -> State.CLOSE_APP
        else -> State.LOCKED
    }

    /** With a screen lock set the prompt is always tried, whatever canAuthenticate says: its error keeps the lock. */
    fun entry(canAuthenticate: Boolean, deviceSecure: Boolean): Entry =
        if (canAuthenticate || deviceSecure) Entry.ASK else Entry.NO_SCREEN_LOCK
}
