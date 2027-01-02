package com.clauderemote.storage

import java.io.File
import java.util.Properties

actual class PlatformPreferences : KeyValueStore {
    private val propsFile = File(System.getProperty("user.home"), ".claude-remote/settings.properties")
    private val props = Properties()

    init {
        propsFile.parentFile?.mkdirs()
        if (propsFile.exists()) {
            propsFile.inputStream().use { props.load(it) }
        }
    }

    /** Whole file or nothing (a temp file renamed over it), one writer at a time: a torn file would lose saved host keys. */
    @Synchronized
    private fun save() {
        val target = if (propsFile.exists()) propsFile.canonicalFile else propsFile
        val temp = java.nio.file.Files.createTempFile(target.parentFile.toPath(), "settings", ".tmp")
        try {
            temp.toFile().outputStream().use { props.store(it, "Claude Remote Settings") }
            java.nio.file.Files.move(
                temp, target.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            java.nio.file.Files.deleteIfExists(temp)
        }
    }

    override fun getString(key: String, default: String): String = props.getProperty(key, default)
    @Synchronized
    override fun putString(key: String, value: String) { props.setProperty(key, value); save() }
    // Already a blocking file write above — same implementation serves both.
    override fun putStringSync(key: String, value: String) { putString(key, value) }
    /** One hold of the lock from the old value to its return: no [save] of another key may write the refused value meanwhile. */
    @Synchronized
    override fun putStringOrThrow(key: String, value: String) {
        val old = props.getProperty(key)
        writeOrPutBack({ putString(key, value); true }, { if (old == null) props.remove(key) else props.setProperty(key, old) })
    }
    override fun getInt(key: String, default: Int): Int = props.getProperty(key)?.toIntOrNull() ?: default
    override fun putInt(key: String, value: Int) { props.setProperty(key, value.toString()); save() }
    override fun getBoolean(key: String, default: Boolean): Boolean = props.getProperty(key)?.toBooleanStrictOrNull() ?: default
    override fun putBoolean(key: String, value: Boolean) { props.setProperty(key, value.toString()); save() }
}
