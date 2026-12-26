package com.clauderemote.session

import java.io.File

/**
 * Dialogs of Claude Code 2.1.358 recorded with `tools/dialog-rig` (invented texts): the first line is the `KIND` the server's script
 * gave for the screen, below it the coloured capture from the dialog's rule down.
 */
internal object DialogFixtures {
    val dir: File = File(DialogFixtures::class.java.getResource("/dialogs/bash.ansi")!!.toURI()).parentFile
    val names: List<String> = dir.list()!!.filter { it.endsWith(".ansi") }.map { it.removeSuffix(".ansi") }.sorted()

    fun ansi(name: String): String = File(dir, "$name.ansi").readText().substringAfter('\n')
    fun kindLine(name: String): String = File(dir, "$name.ansi").readText().substringBefore('\n').removePrefix("KIND ")
    fun kind(name: String): DialogKind = kindLine(name).split(' ').let {
        DialogKind(it[0], it[1].toInt(), it[2].toInt(), it[3] == "tabs", it[4].takeIf { f -> f != "-" }, it[5] == "1", it[6].takeIf { w -> w != "-" })
    }

    fun view(name: String): DialogView = DialogScreen.parse(ansi(name), kind(name))
}
