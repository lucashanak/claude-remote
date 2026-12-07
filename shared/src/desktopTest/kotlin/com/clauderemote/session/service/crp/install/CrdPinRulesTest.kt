package com.clauderemote.session.service.crp.install

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * RT-09 (dodatek 2 I6b): the pin rules of `:shared:generateCrdRelease`. The build script cannot call code of the module
 * it builds, so its task `GenerateCrdRelease` carries [CrdPinRules.pinProblem] as a byte-identical copy between the two
 * marker lines. This test (1) tests the rules on [CrdPinRules], (2) checks that the build script's copy is the same
 * text, and (3) that `generate()` throws on its answer before it writes anything. A rule changed only in the build
 * script (e.g. a partial pin let through) fails (2); a call removed fails (3).
 *
 * Why not Gradle TestKit: it would configure the whole Android/KMP build of `:shared` in a second daemon from inside
 * `desktopTest` (minutes and gigabytes on a box where several sessions build), for one regex function.
 */
class CrdPinRulesTest {
    private val sha = "0123456789abcdef".repeat(4)
    private val url = "https://github.com/lucashanak/claude-remote/releases/download/v1.0.700/crd-linux-amd64"

    private fun text(prop: String): String = File(System.getProperty(prop) ?: fail("system property $prop not set (shared/build.gradle.kts)")).readText()

    /** The lines from the opening marker to the closing one, both included. */
    private fun region(text: String, where: String): List<String> {
        val lines = text.lines()
        val open = lines.indexOfFirst { it.trimStart().startsWith("// >>> crd pin rules") }
        val close = lines.indexOfFirst { it.trimStart().startsWith("// <<< crd pin rules") }
        assertTrue(open >= 0 && close > open + 2, "$where: the crd pin rules markers")
        assertEquals(1, lines.count { it.trimStart().startsWith("// >>> crd pin rules") }, "$where: one region")
        return lines.subList(open, close + 1)
    }

    @Test fun theGeneratorCarriesTheseRulesByteForByte() {
        val gradle = text("clauderemote.crd.buildScript")
        val source = text("clauderemote.crd.pinRulesSource")
        val inGradle = region(gradle, "shared/build.gradle.kts")
        assertEquals(region(source, "CrdPinRules.kt"), inGradle, "GenerateCrdRelease.pinProblem must be CrdPinRules.pinProblem byte for byte")
        // ... inside the task class, and generate() throws on its answer before it writes the file
        val lines = gradle.lines()
        val cls = lines.indexOfFirst { it.startsWith("abstract class GenerateCrdRelease") }
        val end = (cls + 1 until lines.size).first { lines[it] == "}" }
        val at = lines.indexOf(inGradle.first())
        assertTrue(at in cls..end, "the rules are a member of GenerateCrdRelease")
        val action = (cls..end).first { lines[it].contains("@TaskAction") }
        val call = (action..end).filter { lines[it].trim() == "pinProblem(ver, sha, url, pinRequired.get())?.let { throw GradleException(it) }" }
        assertEquals(1, call.size, "generate() throws on pinProblem")
        val write = (action..end).first { lines[it].contains(".writeText(") }
        assertTrue(call.single() < write, "the check comes before the generated file is written")
        for (v in listOf("ver", "sha", "url")) {
            assertTrue((action until call.single()).any { lines[it].trim() == "val $v = crd${v.replaceFirstChar { c -> c.uppercase() }}.get().trim()" }, "$v read before the check")
        }
    }

    @Test fun aPartialPinStopsTheBuild() {
        val parts = listOf("1.2.3", sha, url)
        for (mask in 1..6) { // every non-empty proper subset of the three
            val (v, s, u) = parts.mapIndexed { i, p -> if (mask and (1 shl i) != 0) p else "" }
            for (required in listOf(false, true)) {
                val problem = assertNotNull(CrdPinRules.pinProblem(v, s, u, required), "mask $mask required=$required")
                assertTrue(problem.contains("give all of"), problem)
            }
        }
    }

    @Test fun noPinIsALocalBuildUnlessThePinIsRequired() {
        assertNull(CrdPinRules.pinProblem("", "", "", required = false))
        assertTrue(assertNotNull(CrdPinRules.pinProblem("", "", "", required = true)).contains("required"))
        assertNull(CrdPinRules.pinProblem("1.2.3", sha, url, required = true))
        assertNull(CrdPinRules.pinProblem("1.2.3", sha, url, required = false))
    }

    @Test fun everyMalformedPartStopsTheBuild() {
        for (v in listOf("1.2", "01.2.3", "1.02.3", "1.2.03", "1.2.3.4", "v1.2.3", " 1.2.3", "1234567890.0.0", "1.2.3\n")) {
            assertTrue(assertNotNull(CrdPinRules.pinProblem(v, sha, url, false), v).contains("crdVer"), v)
        }
        for (s in listOf(sha.uppercase(), sha.dropLast(1), sha + "0", "g" + sha.drop(1))) {
            assertTrue(assertNotNull(CrdPinRules.pinProblem("1.2.3", s, url, false), s).contains("crdSha"), s)
        }
        for (u in listOf(
            "http://github.com/a/b/releases/download/t/crd-linux-amd64",
            "https://example.com/a/b/releases/download/t/crd-linux-amd64",
            "https://github.com/a/b/releases/download/t/crd",
            "https://github.com/a/b/releases/download/t/crd-linux-amd64?x=1",
            "https://github.com/a b/b/releases/download/t/crd-linux-amd64",
            "https://github.com/" + "a".repeat(2100) + "/b/releases/download/t/crd-linux-amd64",
        )) {
            assertTrue(assertNotNull(CrdPinRules.pinProblem("1.2.3", sha, u, false), u).contains("crdUrl"), u)
        }
        assertNull(CrdPinRules.pinProblem("999999999.0.0", sha, url, false), "9 digits a part")
    }

    /** The build's rules, the app's ([CrdVersion], [CrdRelease]) and the installer's (`CRD_VER`, `CRD_SHA`) agree. */
    @Test fun theBuildAcceptsExactlyWhatTheAppAndTheInstallerAccept() {
        val versions = listOf("0.0.0", "0.2.0", "1.10.0", "999999999.999999999.999999999", "1.2", "01.0.0", "1.0.00", "1000000000.0.0", "1.2.3-rc1", "")
        for (v in versions.filter { it.isNotEmpty() }) {
            assertEquals(CrdVersion.isValid(v), CrdPinRules.pinProblem(v, sha, url, false) == null, v)
            assertEquals(CrdInstaller.isValidVer(v), CrdPinRules.pinProblem(v, sha, url, false) == null, v)
        }
        for (s in listOf(sha, sha.uppercase(), sha.drop(2))) {
            assertEquals(CrdInstaller.isValidSha(s), CrdPinRules.pinProblem("1.2.3", s, url, false) == null, s)
        }
        for (u in listOf(url, "https://github.com/a/b/releases/download/t/crd", "https://github.com/" + "a".repeat(2100) + "/b/releases/download/t/crd-linux-amd64")) {
            assertEquals(CrdRelease.of("1.2.3", sha, u).available, CrdPinRules.pinProblem("1.2.3", sha, u, false) == null, u.take(60))
        }
    }
}
