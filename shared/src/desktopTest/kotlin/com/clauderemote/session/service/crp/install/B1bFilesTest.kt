package com.clauderemote.session.service.crp.install

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** I7 (dodatek 2): a test that misses a file of B1b says which file, that it comes with B1b, and why it stays red. */
class B1bFilesTest {
    @Test fun aMissingFileNamesB1bAndTheFile() {
        val nowhere = File(System.getProperty("java.io.tmpdir"), "b1b-files-test-${System.nanoTime()}/crd-install.sh")
        val e = assertFailsWith<AssertionError> { B1bFiles.required(nowhere, "crd/install/crd-install.sh") }
        val m = e.message.orEmpty()
        for (part in listOf("crd/install/crd-install.sh is missing", nowhere.path, "it comes with B1b", "docs/crd.md \"Installer\"", "RED on purpose", "B2 goes to main only after B1b")) {
            assertTrue(m.contains(part), "message names <$part>: $m")
        }
    }
}
