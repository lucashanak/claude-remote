package com.clauderemote.storage

/**
 * Platform-agnostic key/value persistence contract. Exists so the storage layer
 * ([AppSettings], [ServerStorage], [SessionStorage]) can be unit-tested against
 * an in-memory implementation — the [PlatformPreferences] actuals have different
 * constructors per platform and the desktop one writes to the real user home.
 */
interface KeyValueStore {
    fun getString(key: String, default: String): String
    fun putString(key: String, value: String)
    /** Blocking write that's durable on disk before returning — use only where losing the
     *  write to a killed process would resurrect state the user just deleted (see
     *  SessionStorage.remove). Everything else should use [putString]'s fire-and-forget write. */
    fun putStringSync(key: String, value: String)
    /**
     * As [putStringSync], but a write that did not reach the disk THROWS ([java.io.IOException]) and leaves the old value in
     * force, in memory too: for what must not be reported as saved when it is not. [putStringSync] itself may lose a write
     * without a word (Android's `commit()` only returns false). The default is for stores in memory.
     *
     * One writer per key at a time, by a lock of the caller: on Android a second one that writes the same key meanwhile is
     * overwritten in memory when the old value is put back, and until then any other write may take the refused value to the
     * disk. The desktop holds one lock over all of it, [putString] included.
     */
    fun putStringOrThrow(key: String, value: String) = putStringSync(key, value)
    fun getInt(key: String, default: Int): Int
    fun putInt(key: String, value: Int)
    fun getBoolean(key: String, default: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
}

expect class PlatformPreferences : KeyValueStore

/** [write] says whether the value is on the disk; when it is not, [putBack] undoes what it changed in memory and this throws. */
internal fun writeOrPutBack(write: () -> Boolean, putBack: () -> Unit) {
    val failure = try {
        if (write()) return
        java.io.IOException("not saved")
    } catch (e: java.io.IOException) {
        e
    }
    putBack()
    throw failure
}
