package com.clauderemote.session.service.crp.install

import java.io.File
import kotlin.test.fail

/**
 * The files of batch B1b (crd installer, release build, docs) that the B2 tests read. Until B1b is merged and this
 * tree rebased onto it they are missing, and every test that needs one FAILS — on purpose, never a skip: a build
 * without the installer must not look finished, and B2 must not reach `main` before B1b (RK-04 / RA-5: the release
 * job `build-crd` would stop every app release).
 */
internal object B1bFiles {
    private fun prop(name: String): String = System.getProperty(name) ?: fail("system property $name not set (shared/build.gradle.kts, block \"crd release (B2 I)\")")

    /** `crd/install/<name>` (the installer script, the unit template). */
    fun install(name: String): File = required(File(prop("clauderemote.crd.installDir"), name), "crd/install/$name")

    /** `crd/<name>` (`build.sh`, `VERSION`: the release job runs and reads them). */
    fun crd(name: String): File = required(File(prop("clauderemote.crd.dir"), name), "crd/$name")

    /** `docs/crd.md` with its section "Installer" (the installer's interface and tokens). */
    fun docsInstallerSection(): String {
        val f = required(File(prop("clauderemote.crd.docs")), "docs/crd.md")
        val lines = f.readLines()
        val start = lines.indexOf("## Installer")
        if (start < 0) missing("docs/crd.md section \"## Installer\"", f)
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    internal fun required(f: File, what: String): File {
        if (!f.isFile) missing(what, f)
        return f
    }

    private fun missing(what: String, f: File): Nothing = fail(
        "$what is missing ($f): it comes with B1b (docs/crd.md \"Installer\"). This test stays RED on purpose until this " +
            "tree is rebased onto the merge of B1b; B2 goes to main only after B1b (RK-04/RA-5)."
    )
}
