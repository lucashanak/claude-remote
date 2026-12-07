package com.clauderemote.session.service.crp.install

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * D6 / KK-07 / KH-10: the release workflow builds crd in a required job and no app or release can carry a pin
 * without its asset. Reads `.github/workflows/build-and-release.yml` (Gradle system property
 * `clauderemote.crd.releaseWorkflow`, a desktopTest input) as text: jobs are the two-space-indented keys under `jobs:`.
 */
class CrdReleaseWorkflowTest {
    private val text: String = run {
        val path = System.getProperty("clauderemote.crd.releaseWorkflow") ?: fail("system property clauderemote.crd.releaseWorkflow not set (shared/build.gradle.kts)")
        File(path).readText()
    }

    /** Job name -> its lines (the job's own key line excluded), in file order. Split at `\n` only, as the gate does. */
    private val jobs: Map<String, List<String>> = run {
        val lines = text.split("\n")
        val start = lines.indexOf("jobs:").also { check(it >= 0) { "no jobs:" } }
        val out = LinkedHashMap<String, MutableList<String>>()
        var cur: MutableList<String>? = null
        for (l in lines.drop(start + 1)) {
            val m = Regex("^  ([A-Za-z0-9_-]+):\\s*$").find(l)
            if (m != null) cur = mutableListOf<String>().also { out[m.groupValues[1]] = it }
            else if (l.isNotEmpty() && !l.startsWith(" ") && !l.startsWith("#")) break
            else cur?.add(l)
        }
        out
    }

    private fun job(name: String): List<String> = jobs[name] ?: fail("no job $name in the release workflow: ${jobs.keys}")

    private fun needs(name: String): List<String> {
        val l = job(name).firstOrNull { Regex("^    needs:").containsMatchIn(it) } ?: return emptyList()
        return l.substringAfter("needs:").trim().removePrefix("[").removeSuffix("]").split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** The lines under the single `    key:` line of [job] that are indented six or more; null if the key is not there once. */
    private fun block(job: List<String>, key: String): List<String>? {
        val at = job.withIndex().filter { it.value == "    $key:" }.map { it.index }
        if (at.size != 1) return null
        return job.drop(at.single() + 1).takeWhile { it.startsWith("      ") }
    }

    /** Code lines of [name] (comments dropped). */
    private fun code(name: String): List<String> = job(name).filterNot { it.trimStart().startsWith("#") }

    @Test fun crdJobIsRequiredAndUnconditional() {
        val crd = code("build-crd")
        assertTrue(crd.none { it.contains("continue-on-error") }, "build-crd tolerates no failure")
        assertTrue(crd.none { Regex("^    if:").containsMatchIn(it) }, "build-crd has no condition")
        assertEquals(listOf("version"), needs("build-crd"))
        for (j in listOf("build-android", "build-macos", "build-linux", "release")) {
            assertTrue("build-crd" in needs(j), "$j needs build-crd: ${needs(j)}")
        }
    }

    /**
     * I3 (dodatek 2): `crd/build.sh [outdir]` (B1b, no version argument) is called with an explicit outdir and the pin
     * step takes the binary from there — never a `find` over the tree; crd/VERSION is the version and the binary must
     * print exactly `crd <VERSION>`, else the job fails.
     */
    @Test fun crdIsBuiltByTheB1bScriptIntoAnExplicitOutdirAndChecked() {
        val run = code("build-crd").joinToString("\n")
        val build = Regex("""^\s*bash crd/build\.sh(.*)$""", RegexOption.MULTILINE).findAll(run).map { it.groupValues[1].trim() }.toList()
        assertEquals(listOf("\"\$RUNNER_TEMP/crd-build\""), build, "crd/build.sh once, with the explicit outdir and no version")
        assertTrue(run.contains("BIN=\"\$RUNNER_TEMP/crd-build/crd-linux-amd64\""), "the binary from that outdir")
        assertTrue(Regex("""\bfind\b""").find(run) == null, "no find over the tree")
        assertTrue(run.contains("VER=\$(cat crd/VERSION)"), "the version comes from crd/VERSION, not the app version")
        assertTrue(run.contains("[[ \$VER =~ ^(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})$ ]]"), "crd/VERSION in the installer's CRD_VER shape")
        assertTrue(run.contains("[ \"\$SAYS\" = \"crd \$VER\" ] || {"), "the binary prints exactly `crd <VERSION>` or the job fails")
        val says = run.lines().indexOfFirst { it.contains("SAYS=\$(\"\$BIN\" version)") }
        val pinOut = run.lines().indexOfFirst { it.contains("crd_sha256=") }
        assertTrue(says in 0 until pinOut, "the version is checked before the pin is output")
        assertTrue(run.contains("sha256sum"), "the pin's SHA is computed from the binary")
        assertTrue(run.contains("statically linked"), "static binary")
        for (o in listOf("crd_version", "crd_sha256", "crd_url")) assertTrue(run.contains("$o:"), "output $o")
        assertTrue(run.contains("https://github.com/\$REPO/releases/download/\$TAG/crd-linux-amd64"), "the URL is this release's asset")
    }

    /**
     * I10 (dodatek 4, W-01): the pin's values, not just its presence. Each output carries exactly the value checked
     * above (`crd_version=$VER`, `crd_sha256=$SHA`, `crd_url=$URL`), each variable is set once before the outputs (SHA
     * of the binary, URL of this release's asset with TAG = the release tag), and the job passes the pin step's
     * outputs on unchanged.
     */
    @Test fun thePinOutputsCarryExactlyTheCheckedValues() {
        val crd = code("build-crd").map { it.trim() }
        val outs = listOf("crd_version" to "VER", "crd_sha256" to "SHA", "crd_url" to "URL")
        for ((o, v) in outs) {
            assertEquals(listOf("echo \"$o=\$$v\" >> \"\$GITHUB_OUTPUT\""), crd.filter { it.startsWith("echo \"$o=") }, "output $o is exactly \$$v")
            assertEquals(listOf("$o: \${{ steps.pin.outputs.$o }}"), crd.filter { it.startsWith("$o:") }, "the job passes the pin step's $o on")
        }
        val firstOut = crd.indexOfFirst { l -> outs.any { l.startsWith("echo \"${it.first}=") } }
        val srcs = mapOf(
            "VER" to "VER=\$(cat crd/VERSION)",
            "SHA" to "SHA=\$(sha256sum \"\$BIN\" | cut -d' ' -f1)",
            "URL" to "URL=\"https://github.com/\$REPO/releases/download/\$TAG/crd-linux-amd64\"",
        )
        for ((v, line) in srcs) {
            val set = crd.withIndex().filter { Regex("""^((export|readonly|local|declare)(\s+-\S+)*\s+)?$v\+?=""").containsMatchIn(it.value) }
            assertEquals(listOf(line), set.map { it.value }, "$v is set once, to the checked value")
            assertTrue(set.single().index < firstOut, "$v is set before the pin is output")
        }
        assertEquals(listOf("id: pin"), crd.filter { it.startsWith("id:") }, "the outputs come from the step with id pin")
        assertEquals(listOf("TAG: \${{ needs.version.outputs.tag }}"), crd.filter { it.startsWith("TAG:") }, "TAG is the release tag")
        assertEquals(listOf("REPO: \${{ github.repository }}"), crd.filter { it.startsWith("REPO:") }, "REPO is this repository")
    }

    /**
     * I11 (dodatek 6, ZA-3): the pin step is a golden text. The step with `id: pin` of build-crd, as written in the
     * workflow (name, id, env, the whole run body with its comments), equals `golden/crd-pin-step.yml` byte for byte,
     * so no other write to `$GITHUB_OUTPUT` (printf, heredoc), no later reassignment (`SHA[0]=`, `typeset`, `read`,
     * `for`) and no `exit 0` before the checked lines can slip in; changing the step means changing the golden copy.
     * `scripts/ci/test-tests-gate.sh` (case `crd_pin_step_is_golden`) reads the same file and applies the same text
     * rules. Around the step: the job's outputs are exactly the pin step's, its keys and env are the known ones, it uses
     * only the known actions, nothing in it writes `$GITHUB_ENV`/`$GITHUB_PATH` or sets `BASH_ENV` (a step before the
     * pin could make bash source a file or put other tools on the pin step's PATH), and the workflow has no top-level
     * env or defaults. These are text rules; what YAML reads beyond them is refused by [theWorkflowHidesNoYamlFromTheTextRules].
     */
    @Test fun thePinStepIsTheGoldenCopy() {
        val golden = (javaClass.getResource("/golden/crd-pin-step.yml") ?: fail("no golden/crd-pin-step.yml on the test classpath")).readText()
        val top = text.split("\n").mapNotNull { Regex("^([A-Za-z0-9_-]+):").find(it)?.groupValues?.get(1) }
        assertEquals(listOf("name", "on", "permissions", "concurrency", "jobs"), top, "no top-level env or defaults")
        val job = job("build-crd")
        val keys = job.mapNotNull { Regex("^    ([A-Za-z0-9_-]+):").find(it)?.groupValues?.get(1) }
        assertEquals(listOf("runs-on", "timeout-minutes", "needs", "outputs", "env", "steps"), keys, "build-crd keys (no defaults, container, services)")
        assertEquals(listOf("crd_version", "crd_sha256", "crd_url").map { "      $it: \${{ steps.pin.outputs.$it }}" }, block(job, "outputs"), "the job's outputs are exactly the pin step's")
        assertEquals(listOf("      GOTOOLCHAIN: local", "      GOFLAGS: -mod=readonly"), block(job, "env"), "build-crd env")
        for (tok in listOf("GITHUB_ENV", "GITHUB_PATH", "BASH_ENV")) assertTrue(job.none { tok in it }, "build-crd mentions $tok")
        val uses = job.filter { Regex("""^\s*(- )?uses:""").containsMatchIn(it) }.map { it.substringAfter("uses:").trim() }
        assertEquals(listOf("actions/checkout@v4", "actions/setup-go@v5", "actions/upload-artifact@v4"), uses, "build-crd uses only the known actions")
        val steps = mutableListOf<MutableList<String>>()
        var cur: MutableList<String>? = null
        for (l in job) {
            if (l.startsWith("      - ")) cur = mutableListOf(l).also { steps += it }
            else if (cur != null && (l.isBlank() || l.startsWith("       "))) cur.add(l)
            else cur = null
        }
        for (s in steps) while (s.isNotEmpty() && s.last().isBlank()) s.removeAt(s.lastIndex)
        val pins = steps.filter { s -> s.any { Regex("""^\s*(- )?id:\s*["']?pin["']?\s*(#.*)?$""").matches(it) } }
        assertEquals(1, pins.size, "build-crd has one step with id pin")
        assertEquals(golden, pins.single().joinToString("\n") + "\n", "the pin step is the golden copy golden/crd-pin-step.yml")
    }

    /**
     * I12 (dodatek 7, QA-1 of B2-5): the text rules of [thePinStepIsTheGoldenCopy] see lines split at `\n` and keys a
     * regex matches; YAML (and GitHub) reads more. A lone `\r` breaks a line for YAML only; a quoted key
     * (`"defaults":`), a `?` key, an anchor, alias, `<<` merge, tag or flow mapping matches no key regex; a comment
     * indented less than the line after it ends the cut step (or block) while YAML still reads the next key into it, so
     * the pin step got a `shell:` that runs the golden script as `{0}` (QA q1) or the job env a `PATH` (q13). Refused
     * here: any `\r`; at the top level and in build-crd (block scalar bodies excepted) a line that does not start, after
     * its indent and any `- `, with a letter, digit or `_`; in build-crd a comment indented less than the next line,
     * and a `shell:` or `working-directory:` key.
     * The structure as YAML reads it (keys of the pin step, of build-crd and of the top level) is checked by the gate
     * (`scripts/ci/test-tests-gate.sh`, case `crd_pin_step_yaml`), which this text test cannot do.
     */
    @Test fun theWorkflowHidesNoYamlFromTheTextRules() {
        assertTrue('\r' !in text, "the workflow has a \\r: YAML breaks lines there, the text rules do not")
        val plain = Regex("""^ *(- +)*[A-Za-z0-9_]""")
        val top = text.split("\n").filter { it.isNotEmpty() && !it.startsWith(" ") && !it.startsWith("#") }
        assertEquals(emptyList(), top.filterNot { plain.containsMatchIn(it) }, "top-level lines start with a plain key")
        val crd = job("build-crd")
        val scalar = Regex("""^( *(- +)*)[A-Za-z0-9_-]+: *[|>][-+0-9]* *(#.*)?$""")
        val shell = Regex("""^ *(- +)*(shell|working-directory):""")
        val bad = mutableListOf<String>()
        var body = -1 // indent of the key whose block scalar the lines belong to, -1 outside one
        for ((i, l) in crd.withIndex()) {
            val ind = l.length - l.trimStart(' ').length
            if (body >= 0 && (l.isBlank() || ind > body)) continue
            body = -1
            if (l.isBlank()) continue
            if (l.trimStart(' ').startsWith("#")) {
                val next = crd.drop(i + 1).firstOrNull { it.isNotBlank() } ?: continue
                if (next.length - next.trimStart(' ').length > ind) bad += "a comment indented less than the next line: $l"
                continue
            }
            if (!plain.containsMatchIn(l)) bad += "not a plain key: $l"
            if (shell.containsMatchIn(l)) bad += "a step's own shell or working-directory: $l"
            scalar.find(l)?.let { body = it.groupValues[1].length }
        }
        assertEquals(emptyList(), bad, "build-crd lines that YAML reads otherwise than the text rules")
    }

    /**
     * I13 (dodatek 7, QA-2 of B2-5): `-PcrdSha=` on a gradlew line, an `ORG_GRADLE_PROJECT_crd*` env of a step or a
     * `systemProp.org.gradle.project.crd*` would override the job env that [everyAppBuildGetsTheRequiredPin] checks.
     * The pin's property names (any case), `-Pcrd`, `ORG_GRADLE_PROJECT_crd` and `org.gradle.project.crd` stand only in
     * the job env of the three app builds, each of the four lines exactly once there. As text: an escape in a quoted
     * YAML key (`"ORG_GRADLE_PROJECT_\x63rdSha"`) is seen only by the gate (`crd_app_pin_only_from_build_crd`), and a
     * name split by shell quoting by neither.
     */
    @Test fun theAppsGetThePinOnlyFromTheirJobEnv() {
        val want = listOf(
            "crdVer" to "\${{ needs.build-crd.outputs.crd_version }}",
            "crdSha" to "\${{ needs.build-crd.outputs.crd_sha256 }}",
            "crdUrl" to "\${{ needs.build-crd.outputs.crd_url }}",
            "crdPinRequired" to "'true'",
        ).map { (k, v) -> "      ORG_GRADLE_PROJECT_$k: $v" }
        val apps = listOf("build-android", "build-macos", "build-linux")
        for (j in apps) {
            val env = block(job(j), "env") ?: fail("$j has no single job env block")
            for (w in want) assertEquals(1, env.count { it == w }, "$j job env has once: $w")
        }
        val tok = Regex("crd(ver|sha|url|pinrequired)|-pcrd|org[._]gradle[._]project[._]crd", RegexOption.IGNORE_CASE)
        val named = text.split("\n").filter { tok.containsMatchIn(it) }
        assertEquals(apps.size * want.size, named.size, "the app pin is named only in the app jobs' env: $named")
    }

    @Test fun everyAppBuildGetsTheRequiredPin() {
        for (j in listOf("build-android", "build-macos", "build-linux")) {
            val c = code(j).joinToString("\n")
            assertTrue(c.contains("ORG_GRADLE_PROJECT_crdVer: \${{ needs.build-crd.outputs.crd_version }}"), "$j crdVer")
            assertTrue(c.contains("ORG_GRADLE_PROJECT_crdSha: \${{ needs.build-crd.outputs.crd_sha256 }}"), "$j crdSha")
            assertTrue(c.contains("ORG_GRADLE_PROJECT_crdUrl: \${{ needs.build-crd.outputs.crd_url }}"), "$j crdUrl")
            assertTrue(c.contains("ORG_GRADLE_PROJECT_crdPinRequired: 'true'"), "$j: an empty pin fails the build")
        }
    }

    @Test fun releaseUploadsTheCrdAssetNeverReplacedByOtherBytesAndVerifiesIt() {
        val rel = code("release")
        val all = rel.joinToString("\n")
        // the download of the crd artifact is a step of its own without continue-on-error ("may be absent" is not for crd)
        val dl = rel.indexOfFirst { it.contains("name: crd-linux") }
        assertTrue(dl > 0, "release downloads the crd-linux artifact")
        val stepStart = (dl downTo 0).first { rel[it].trimStart().startsWith("- name:") || rel[it].trimStart().startsWith("- uses:") }
        val stepEnd = (dl + 1 until rel.size).firstOrNull { rel[it].trimStart().startsWith("- ") } ?: rel.size
        assertTrue(rel.subList(stepStart, stepEnd).none { it.contains("continue-on-error") }, "crd download may not be absent")
        // the artifact must be the pinned bytes before anything is published
        assertTrue(all.contains("[ \"\$(sha256sum crd-linux-amd64 | cut -d' ' -f1)\" = \"\$CRD_PIN\" ]"), "artifact checked against the pin")
        assertTrue(Regex("""gh release create "\${'$'}TAG" \${'$'}CRD \${'$'}ASSETS""").containsMatchIn(all), "crd first in a new release")
        // no line that uploads crd uses --clobber
        val crdUploads = rel.filter { it.contains("gh release upload") && it.contains("\$CRD") }
        assertTrue(crdUploads.isNotEmpty(), "an existing release gets the crd asset")
        assertTrue(crdUploads.none { it.contains("--clobber") }, "crd is never clobbered: $crdUploads")
        assertTrue(all.contains("not replacing it"), "an existing crd asset with another SHA fails the run")
        // after publishing: the public URL downloads and matches the pin
        val verify = rel.indexOfFirst { it.contains("Verify the published crd asset") }
        val create = rel.indexOfFirst { it.contains("gh release create") }
        assertTrue(verify > create && create > 0, "verification runs after the release is created")
        val tail = rel.drop(verify).joinToString("\n")
        assertTrue(tail.contains("curl") && tail.contains("\"\$CRD_URL\"") && tail.contains("sha256sum") && tail.contains("\$CRD_PIN"), "download + sha256sum against the pin")
        assertTrue(tail.lines().none { it.contains("continue-on-error") }, "verification failure fails the release job")
    }

    @Test fun etserverMayBeAbsentButCrdNot() {
        // the etserver pattern exists and stays; crd never copies it
        val rel = code("release").joinToString("\n")
        assertNotNull(Regex("etserver.*may be absent").find(rel))
        assertTrue(Regex("crd[^\n]*may be absent").find(rel) == null)
    }

    /**
     * RK-04 / RA-5: the release job runs `crd/build.sh` and reads `crd/VERSION`, which come with B1b. Until B1b is
     * merged this test is RED (and so would `build-crd` be: every app release stops) — B2 goes to main only after B1b.
     */
    @Test fun theFilesTheReleaseJobRunsAreThere() {
        val build = B1bFiles.crd("build.sh").readText()
        assertTrue(build.contains("[outdir]"), "crd/build.sh takes an outdir (B1b): usage line")
        val ver = B1bFiles.crd("VERSION").readText().removeSuffix("\n")
        assertTrue(CrdVersion.isValid(ver), "crd/VERSION '$ver' is one line x.y.z in the installer's shape")
    }
}
