package com.clauderemote.session.service.crp.install

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** D6 / 1F: the pin compiled into the app and what it offers. */
class CrdReleaseTest {
    private val sha = "ab".repeat(32)
    private val url = "https://github.com/lucashanak/claude-remote/releases/download/v1.0.600/crd-linux-amd64"

    @Test fun completeWellFormedPinIsAvailable() {
        assertTrue(CrdRelease.of("1.2.3", sha, url).available)
        assertTrue(CrdRelease.of("0.1.0", sha, "https://github.com/a-b/c.d/releases/download/v9/crd-linux-amd64").available)
    }

    @Test fun localBuildWithoutPinIsNotAvailable() {
        assertFalse(CrdRelease.of("", "", "").available)
        // the generator writes empty strings when -PcrdVer/-PcrdSha/-PcrdUrl are not given (desktopTest never gets them)
        if (CrdReleaseGenerated.VERSION.isEmpty()) {
            assertEquals("", CrdReleaseGenerated.SHA256)
            assertEquals("", CrdReleaseGenerated.URL)
            assertFalse(CrdRelease.current.available)
        } else {
            // a build given a pin: the generator validated it, so it is complete and offered
            assertTrue(CrdRelease.current.available, "pin ${CrdReleaseGenerated.VERSION} ${CrdReleaseGenerated.URL}")
        }
    }

    @Test fun anyMissingOrMalformedPartMakesItUnavailable() {
        assertFalse(CrdRelease.of("", sha, url).available)
        assertFalse(CrdRelease.of("1.2.3", "", url).available)
        assertFalse(CrdRelease.of("1.2.3", sha, "").available)
        assertFalse(CrdRelease.of("1.2", sha, url).available)
        assertFalse(CrdRelease.of("v1.2.3", sha, url).available)
        assertFalse(CrdRelease.of("1.2.3", sha.uppercase(), url).available)
        assertFalse(CrdRelease.of("1.2.3", sha.drop(2), url).available)
        assertFalse(CrdRelease.of("1.2.3", sha, url.replace("https://", "http://")).available)
        assertFalse(CrdRelease.of("1.2.3", sha, url.replace("crd-linux-amd64", "crd")).available)
        assertFalse(CrdRelease.of("1.2.3", sha, "https://example.com/releases/download/v1/crd-linux-amd64").available)
        assertFalse(CrdRelease.of("1.2.3", sha, "$url?x=1").available)
    }

    @Test fun versionsParseOnlyInTheInstallersShapeAndCompareNumerically() {
        assertEquals(CrdVersion(1, 2, 3), CrdVersion.parse("1.2.3"))
        for (bad in listOf(null, "", "1.2", "01.2.3", "1.02.3", "1.2.03", "1.2.3.4", " 1.2.3", "1.2.3\n", "1234567890.1.1", "a.b.c")) {
            assertNull(CrdVersion.parse(bad), "<$bad>")
        }
        assertTrue(CrdVersion(1, 10, 0) > CrdVersion(1, 9, 9))
        assertTrue(CrdVersion(2, 0, 0) > CrdVersion(1, 99, 99))
        assertTrue(CrdVersion(1, 2, 4) > CrdVersion(1, 2, 3))
        assertEquals(0, CrdVersion(1, 2, 3).compareTo(CrdVersion(1, 2, 3)))
        assertEquals("1.10.0", CrdVersion(1, 10, 0).toString())
    }

    @Test fun updateOnlyForAStrictlyNewerPin() {
        val pin = CrdRelease.of("1.10.0", sha, url)
        assertTrue(pin.offersUpdateOver(CrdVersion(1, 9, 0)))   // numeric, not lexicographic
        assertTrue(pin.offersUpdateOver(CrdVersion(1, 9, 99)))
        assertFalse(pin.offersUpdateOver(CrdVersion(1, 10, 0)))  // equal
        assertFalse(pin.offersUpdateOver(CrdVersion(1, 10, 1)))  // the server runs a newer one
        assertFalse(pin.offersUpdateOver(CrdVersion(2, 0, 0)))
        assertFalse(pin.offersUpdateOver(null))                  // nothing runs: that is Install, not Update
        assertFalse(CrdRelease.of("", "", "").offersUpdateOver(CrdVersion(0, 0, 1)))
        assertFalse(CrdRelease.of("9.9.9", "", url).offersUpdateOver(CrdVersion(0, 0, 1))) // incomplete pin
    }
}
