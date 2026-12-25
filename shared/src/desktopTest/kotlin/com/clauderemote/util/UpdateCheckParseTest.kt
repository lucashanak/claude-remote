package com.clauderemote.util

import com.clauderemote.ui.UpdateState
import com.clauderemote.ui.handedToInstaller
import com.clauderemote.ui.updateCheckNotice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdateCheckParseTest {
    private fun release(version: String, vararg files: String) = """{"tag_name":"v$version","body":"","assets":[${
        files.joinToString(",") { """{"name":"$it","browser_download_url":"https://example.com/$it","size":5}""" }
    }]}"""

    @Test fun aNewerReleaseWithItsPatchesIsAvailable() {
        val found = UpdateChecker.parseReleases("[${release("1.0.3", "ClaudeRemote.apk", "patch-1.0.2-to-1.0.3.bspatch")},${release("1.0.2", "ClaudeRemote.apk")}]", "1.0.2")
        val info = assertIs<UpdateCheck.Available>(found).info
        assertEquals("1.0.3" to "https://example.com/ClaudeRemote.apk", info.version to info.apkUrl)
        assertTrue(info.hasPatch)
        assertNull(updateCheckNotice(found, "1.0.2"), "the banner says it")
    }

    @Test fun theSameOrAnOlderReleaseIsUpToDateAndSaysSo() {
        for (latest in listOf("1.0.2", "1.0.1")) {
            val found = UpdateChecker.parseReleases("[${release(latest, "ClaudeRemote.apk")}]", "1.0.2")
            assertEquals(UpdateCheck.UpToDate, found)
            assertEquals("Máš poslední verzi (v1.0.2)", updateCheckNotice(found, "1.0.2"))
        }
        assertEquals(UpdateCheck.UpToDate, UpdateChecker.parseReleases("[]", "1.0.2"))
    }

    @Test fun aNewerReleaseWithoutFilesIsNotUpToDate() {
        val found = UpdateChecker.parseReleases("[${release("1.0.3", "notes.txt")}]", "1.0.2")
        assertIs<UpdateCheck.Failed>(found)
        assertTrue(updateCheckNotice(found, "1.0.2")!!.startsWith("Kontrola se nepodařila: "))
    }

    @Test fun theInstallerFreesTheBanner() {
        val s = UpdateState(downloading = true, progress = 100, statusText = "Installing...").handedToInstaller(onAndroid = true)
        assertTrue(s.handedOver && !s.downloading)
        assertFalse(s.statusText.startsWith("Installing"))
    }
}
