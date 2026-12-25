package com.clauderemote.desktop

import com.clauderemote.util.FileLogger
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import javax.swing.JFileChooser
import javax.swing.JOptionPane
import javax.swing.SwingUtilities

private const val TITLE = "Save File"

/**
 * Asks where to save [bytes] and writes them. On Linux not the AWT dialog, which KDE opens as an empty window: zenity,
 * kdialog, or Swing's own chooser when neither is installed. [portal] runs such a tool and returns what it printed, "" on
 * cancel, null when it is not installed. A failure goes to [report]; a success only to the log.
 */
fun saveFile(
    bytes: ByteArray,
    suggestedName: String,
    linux: Boolean,
    parent: () -> Frame?,
    portal: (List<String>) -> String?,
    report: (String) -> Unit,
) {
    val name = saveName(suggestedName)

    fun write(target: File?) {
        if (target == null) return
        Thread({
            val error = writeBeside(target, bytes)
            if (error == null) FileLogger.log("Main", "Saved file: ${target.absolutePath}")
            else {
                FileLogger.error("Main", "Failed to write saved file: $error")
                report("Save failed: $error")
            }
        }, "save-file").start()
    }

    fun ask(dialog: () -> File?) = SwingUtilities.invokeLater {
        try {
            write(dialog())
        } catch (e: Throwable) {
            FileLogger.error("Main", "Save dialog failed: ${e.message}", e)
            report("Save failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    if (!linux) {
        ask { awtTarget(parent(), name) }
        return
    }
    // the tools block until the user is done
    Thread({
        when (val pick = pickSaveTarget(name, File(System.getProperty("user.home") ?: "."), portal)) {
            is SavePick.Target -> write(pick.file)
            SavePick.Cancelled -> {}
            SavePick.NoTool -> ask { swingTarget(parent(), name) }
        }
    }, "save-file-dialog").apply { isDaemon = true }.start()
}

/** A server's name for a file, as a name only: a slash in it would point into another folder. */
internal fun saveName(suggested: String): String =
    suggested.map { if (it == '/' || it == '\\' || it.isISOControl()) '_' else it }.joinToString("").trim()
        .takeUnless { it.isEmpty() || it == "." || it == ".." } ?: "file"

internal sealed interface SavePick {
    data class Target(val file: File) : SavePick
    data object Cancelled : SavePick
    data object NoTool : SavePick
}

internal fun zenitySave(target: File): List<String> =
    listOf("zenity", "--file-selection", "--save", "--confirm-overwrite", "--title=$TITLE", "--filename=${target.path}")

internal fun kdialogSave(target: File): List<String> = listOf("kdialog", "--title", TITLE, "--getsavefilename", target.path)

internal fun pickSaveTarget(name: String, dir: File, portal: (List<String>) -> String?): SavePick {
    val suggested = File(dir, name)
    val out = portal(zenitySave(suggested)) ?: portal(kdialogSave(suggested)) ?: return SavePick.NoTool
    val path = out.trimEnd('\n', '\r')
    return if (path.isBlank()) SavePick.Cancelled else SavePick.Target(File(path))
}

/**
 * Writes beside [target] and renames, so a failure never leaves half a file there. A file that was there keeps its
 * permissions: an export with passwords may go over one only its owner can read. The reason of a failure, or null.
 */
internal fun writeBeside(target: File, bytes: ByteArray): String? {
    var temp: File? = null
    return try {
        val real = if (target.exists()) target.canonicalFile else target.absoluteFile // a link stays a link
        temp = File(real.parentFile, ".${real.name.take(100)}.${System.nanoTime()}.part")
        val posix = "posix" in real.toPath().fileSystem.supportedFileAttributeViews()
        val kept = if (posix && real.exists()) Files.getPosixFilePermissions(real.toPath()) else null
        if (kept != null) Files.createFile(temp.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        temp.writeBytes(bytes)
        if (kept != null) Files.setPosixFilePermissions(temp.toPath(), kept)
        try {
            Files.move(temp.toPath(), real.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), real.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        null
    } catch (e: Exception) {
        temp?.delete()
        e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
    }
}

private fun awtTarget(parent: Frame?, name: String): File? {
    val dialog = FileDialog(parent, TITLE, FileDialog.SAVE)
    dialog.file = name
    dialog.isVisible = true
    return File(dialog.directory ?: return null, dialog.file ?: return null)
}

private fun swingTarget(parent: Frame?, name: String): File? {
    val chooser = JFileChooser(System.getProperty("user.home"))
    chooser.dialogTitle = TITLE
    chooser.selectedFile = File(chooser.currentDirectory, name)
    while (chooser.showSaveDialog(parent) == JFileChooser.APPROVE_OPTION) {
        val file = chooser.selectedFile ?: return null
        if (!file.exists()) return file
        val replace = JOptionPane.showConfirmDialog(parent, "${file.name} already exists. Replace it?", TITLE, JOptionPane.YES_NO_OPTION)
        if (replace == JOptionPane.YES_OPTION) return file
    }
    return null
}
