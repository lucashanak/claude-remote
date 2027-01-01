package com.clauderemote.util

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

private const val TMP_SUFFIX = ".tmp"
private const val TMP_LEFT_MS = 60_000L

/** Replaces [file] as a whole: a temp file only its owner may read, fsync, rename. A failed write leaves the old content and no temp file. */
internal fun writeAtomically(file: File, content: ByteArray) {
    val dir = file.absoluteFile.parentFile!!
    dir.mkdirs()
    // createTempFile gives 0600 where the file system knows it, and the rename keeps it
    val tmp = Files.createTempFile(dir.toPath(), "${file.name}.", TMP_SUFFIX)
    try {
        FileOutputStream(tmp.toFile()).use { it.write(content); it.fd.sync() }
        Files.move(tmp, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(tmp)
    }
}

/** Deletes the temp files of [file] that a killed process left; a fresh one may belong to another process at work. */
internal fun sweepTempFiles(file: File, now: Long = System.currentTimeMillis(), olderThanMs: Long = TMP_LEFT_MS) {
    file.absoluteFile.parentFile!!
        ?.listFiles { f -> f.name.startsWith("${file.name}.") && f.name.endsWith(TMP_SUFFIX) && now - f.lastModified() > olderThanMs }
        ?.forEach { it.delete() }
}
