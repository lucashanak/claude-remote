package com.clauderemote.session.service.crp.install

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * D2 / D7 / D8 / KH-7 / KH-21: the files of B1b in `crd/install/` as the app uses them. RED until B1b's
 * `crd/install/crd-install.sh` and `crd/install/claude-remote-crd.service` arrive (rebase onto the merge of B1b) — on
 * purpose a failure, never a skip: a build without the installer must not look finished.
 *
 * The directory comes from the Gradle system property `clauderemote.crd.installDir`; both files are inputs of
 * desktopTest (`crdInstallSources`), so a change of either reruns these tests.
 */
class CrdInstallScriptFilesTest {
    private fun required(name: String): File = B1bFiles.install(name)

    @Test fun embeddedInstallerIsTheFileByteForByte() {
        val file = required("crd-install.sh").readBytes()
        val embedded = assertNotNull(CrdReleaseGenerated.INSTALL_SCRIPT, "the build embedded no installer although the file exists (generateCrdRelease)")
        val bytes = embedded.toByteArray(Charsets.UTF_8)
        assertEquals(file.size, bytes.size, "length")
        assertTrue(file.contentEquals(bytes), "first difference at byte ${file.indices.firstOrNull { it >= bytes.size || file[it] != bytes[it] }}")
        assertEquals(embedded, CrdInstaller.script)
    }

    /** KH-7: the shim of a test must not be bypassed — systemctl only by its bare name, never an absolute path or `command -p`. */
    @Test fun installerCallsSystemctlOnlyByItsBareName() {
        val text = required("crd-install.sh").readText()
        val code = text.lines().filterNot { it.trimStart().startsWith("#") }
        val bad = code.filter { l ->
            Regex("/(usr/)?(s)?bin/systemctl").containsMatchIn(l) || Regex("""\bcommand\s+-p\b""").containsMatchIn(l) ||
                Regex("""\benv\s+-i\b""").containsMatchIn(l) || Regex("""\$\{?[A-Za-z_][A-Za-z_0-9]*}?\s+systemctl""").containsMatchIn(l)
        }
        assertTrue(bad.isEmpty(), "systemctl not by its bare name:\n${bad.joinToString("\n")}")
        assertTrue(code.any { Regex("""\bsystemctl\s+--user\b""").containsMatchIn(it) }, "the installer calls systemctl --user")
        assertTrue(code.none { it.contains("daemon-reload") }, "never a daemon-reload")
        assertTrue(code.none { Regex("""\bsystemctl\s+(--user\s+)?enable\b""").containsMatchIn(it) }, "never systemctl enable (it reloads)")
    }

    /** KH-21 / D8: hardening that would hide the tmux socket from rpc children never appears; restore runs first. */
    @Test fun unitTemplateHasNoHidingKeysAndStartsAfterRestore() {
        val unit = required("claude-remote-crd.service").readText()
        val keys = unit.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith(";") && '=' in it }
            .map { it.substringBefore('=').trim() }
        val forbidden = listOf("PrivateTmp", "ProtectHome", "ProtectSystem", "InaccessiblePaths", "TemporaryFileSystem", "PrivateUsers", "ReadOnlyPaths")
        val found = keys.filter { it in forbidden }
        assertTrue(found.isEmpty(), "forbidden keys in the unit: $found")
        val after = unit.lines().map { it.trim() }.filter { it.startsWith("After=") }.flatMap { it.removePrefix("After=").split(' ', '\t') }
        assertTrue("claude-remote-restore.service" in after, "After= must name claude-remote-restore.service (erratum B1b): $after")
        // the installer carries the template as a heredoc: the same text
        val script = required("crd-install.sh").readText()
        assertTrue(script.contains(unit.trimEnd('\n')), "the unit heredoc in crd-install.sh is the template byte for byte")
    }
}
