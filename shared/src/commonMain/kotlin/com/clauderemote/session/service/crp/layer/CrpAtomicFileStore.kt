package com.clauderemote.session.service.crp.layer

import com.clauderemote.session.service.crp.conn.CrpAttemptStore
import com.clauderemote.session.service.crp.conn.CrpKeyValueStore
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties

/**
 * The desktop's durable store of the CRP handshake state (`att`, `ie`; B2a E4, KC-12): its own small properties file,
 * every write a temp file + fsync + atomic rename under one PROCESS-wide lock. `PlatformPreferences.save()` on the desktop
 * rewrites `settings.properties` in place without a lock (truncate + write from offset 0), so two writes at once — `att`
 * on IO and a Settings change on the UI thread — could leave a torn file; `att` must never go back (`stale`).
 *
 * Accepted limit (dodatek B2a-2 P8, RA-6): the lock is the JVM's. Two desktop PROCESSES of the same install over one home
 * (two app instances) may interleave their read-modify-write and hand out an `att` twice — the daemon then answers `stale`
 * or `superseded` and the next attempt sorts it out; `docs/connection.md` (CRP) says so.
 */
internal class CrpAtomicFileStore(private val file: File) {
    companion object {
        private val LOCK = Any()
    }

    fun read(key: String): String? = synchronized(LOCK) { load().getProperty(key) }

    fun writeSync(key: String, value: String): Unit = synchronized(LOCK) {
        val p = load()
        p.setProperty(key, value)
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, ".${file.name}.tmp.${java.util.UUID.randomUUID()}")
        var moved = false
        try {
            java.io.FileOutputStream(tmp).use { out ->
                p.store(out, "claude-remote crp state")
                out.fd.sync()
            }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            moved = true
        } finally {
            // P8 (RA-6): a failed write (full disk, a move refused) leaves no temp file behind — each attempt makes a new one
            if (!moved) tmp.delete()
        }
        Unit
    }

    private fun load(): Properties = Properties().also { p -> if (file.isFile) file.inputStream().use { p.load(it) } }

    /** The [CrpAttemptStore] over this file. */
    fun attemptStore(): CrpAttemptStore = CrpKeyValueStore(read = ::read, writeSync = ::writeSync)
}
