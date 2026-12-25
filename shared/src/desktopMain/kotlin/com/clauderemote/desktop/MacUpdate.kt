package com.clauderemote.desktop

import java.io.File

/** Exit code and output (both streams) of a command. */
data class CommandResult(val code: Int, val output: String)

fun runCommand(cmd: List<String>): CommandResult {
    val process = ProcessBuilder(cmd).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText() // read first: a full pipe would block the command
    return CommandResult(process.waitFor(), output)
}

/** The app now in place and the one it replaced, still on the disk (null: there was none). */
data class InstalledBundle(val app: File, val replaced: File?)

/**
 * Puts [bundle] into [applications]: copied beside the old app first, swapped by two renames only when the copy is whole.
 * Any failure leaves the old app in its place and throws. The replaced app is left to [relaunchScript], for this process
 * still runs from it.
 */
fun installMacBundle(
    bundle: File,
    applications: File = File("/Applications"),
    rename: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
    run: (List<String>) -> CommandResult = ::runCommand,
): InstalledBundle {
    val app = File(applications, bundle.name)
    val fresh = File(applications, "${bundle.name}.new")
    val old = File(applications, "${bundle.name}.old")
    fun remove(f: File) { if (f.exists()) run(listOf("rm", "-rf", f.absolutePath)) }
    fun fail(why: String): Nothing {
        runCatching { remove(fresh) }
        throw Exception("instalace selhala: $why")
    }

    remove(fresh)
    val copy = try {
        run(listOf("ditto", bundle.absolutePath, fresh.absolutePath))
    } catch (e: Exception) {
        fail(e.message ?: "ditto")
    }
    if (copy.code != 0) fail(copy.output.trim().takeLast(300).ifEmpty { "ditto ${copy.code}" })
    runCatching { run(listOf("xattr", "-cr", fresh.absolutePath)) }

    val replacing = app.exists()
    if (replacing) {
        remove(old)
        if (!rename(app, old)) fail("${app.path} nejde přesunout")
    }
    if (!rename(fresh, app)) {
        if (replacing && !rename(old, app)) fail("původní aplikace zůstala v ${old.path}")
        fail("${fresh.path} nejde přesunout")
    }
    return InstalledBundle(app, old.takeIf { replacing })
}

/** Waits for process [pid] to end, removes the replaced app and opens the new one. */
fun relaunchScript(pid: Long, installed: InstalledBundle): String = buildString {
    fun q(f: File) = "'" + f.absolutePath.replace("'", "'\\''") + "'"
    append("#!/bin/bash\n")
    append("while kill -0 $pid 2>/dev/null; do sleep 0.5; done\n")
    installed.replaced?.let { append("rm -rf ${q(it)}\n") }
    append("open ${q(installed.app)}\n")
}
