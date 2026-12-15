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
 * The text rules of I11–I13 and RA6-1 live in [CrdReleaseWorkflowText], so the tests also run them on edited copies of
 * the workflow: harmless edits pass, edits that drop or override the pin are refused (B2a T2).
 */
class CrdReleaseWorkflowTest {
    private val text: String = run {
        val path = System.getProperty("clauderemote.crd.releaseWorkflow") ?: fail("system property clauderemote.crd.releaseWorkflow not set (shared/build.gradle.kts)")
        File(path).readText()
    }
    private val wf = CrdReleaseWorkflowText(text)
    private val golden: String by lazy { (javaClass.getResource("/golden/crd-pin-step.yml") ?: fail("no golden/crd-pin-step.yml on the test classpath")).readText() }

    private fun job(name: String): List<String> = wf.job(name) ?: fail("no job $name in the release workflow: ${wf.jobNames}")

    private fun needs(name: String): List<String> {
        val l = job(name).firstOrNull { Regex("^    needs:").containsMatchIn(it) } ?: return emptyList()
        return l.substringAfter("needs:").trim().removePrefix("[").removeSuffix("]").split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** Code lines of [name] (comments dropped). */
    private fun code(name: String): List<String> = job(name).filterNot { it.trimStart().startsWith("#") }

    @Test fun crdJobIsRequiredAndUnconditional() {
        val crd = code("build-crd")
        assertTrue(crd.none { it.contains("continue-on-error") }, "build-crd tolerates no failure")
        assertTrue(crd.none { Regex("^    if:").containsMatchIn(it) }, "build-crd has no condition")
        assertEquals(listOf("version"), needs("build-crd"))
        for (j in CrdReleaseWorkflowText.APPS + "release") {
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
        assertEquals(emptyList(), wf.pinStepProblems(golden))
    }

    /**
     * I12 (dodatek 7, QA-1 of B2-5): the text rules of [thePinStepIsTheGoldenCopy] see lines split at `\n` and keys a
     * regex matches; YAML (and GitHub) reads more. A lone `\r` breaks a line for YAML only; a quoted key
     * (`"defaults":`), a `?` key, an anchor, alias, `<<` merge, tag or flow mapping matches no key regex. Refused
     * here: any `\r`; at the top level (a first line `---` excepted) and in build-crd (block scalar bodies excepted) a
     * line that does not start, after its indent and any `- `, with a letter, digit or `_`; in build-crd a `shell:` or
     * `working-directory:` key. A comment indented less than the line after it (QA q1, q13: YAML reads the next key
     * into the step or the job env) is no longer refused here (B2a T2, RA6-2: a step commented out in column 0 is
     * harmless): no text cut ends at a comment, so the golden and known-block comparisons see such a key.
     * The structure as YAML reads it (keys of the pin step, of build-crd and of the top level) is checked by the gate
     * (`scripts/ci/test-tests-gate.sh`, case `crd_pin_step_yaml`), which this text test cannot do.
     */
    @Test fun theWorkflowHidesNoYamlFromTheTextRules() {
        assertEquals(emptyList(), wf.hiddenYamlProblems())
    }

    /**
     * I13 (dodatek 7, QA-2 of B2-5): `-PcrdSha=` on a gradlew line, an `ORG_GRADLE_PROJECT_crd*` env of a step or a
     * `systemProp.org.gradle.project.crd*` would override the job env that [everyAppBuildGetsTheRequiredPin] checks.
     * The pin's property names (any case, as a word), `-Pcrd`, `ORG_GRADLE_PROJECT_crd` and `org.gradle.project.crd`
     * stand only on the lines of the four pin entries of the app builds' job env, however that env is written (block
     * with blank lines and comments, flow, an anchor and its aliases: B2a T2, R-1, RA6-3). As text: an escape in a quoted
     * YAML key (`"ORG_GRADLE_PROJECT_\x63rdSha"`) or value, an anchor on a single entry and an override in the root
     * `gradle.properties` are seen only by the gate (`crd_app_pin_only_from_build_crd`,
     * `crd_app_pin_not_in_gradle_properties`), and a name split by shell quoting by neither.
     */
    @Test fun theAppsGetThePinOnlyFromTheirJobEnv() {
        assertEquals(emptyList(), wf.pinElsewhereProblems())
    }

    /** Each app build's job env has each of the four pin entries once, with the pin's value; `'true'` or `"true"`, never a plain (boolean) `true`. */
    @Test fun everyAppBuildGetsTheRequiredPin() {
        assertEquals(emptyList(), wf.pinEnvProblems())
    }

    /** RA6-1 (B2a T2): an app build is what it runs; a job whose `run` calls gradle and that is not one of [CrdReleaseWorkflowText.APPS] would build an app without the pin. */
    @Test fun everyJobThatRunsGradleIsAnAppBuild() {
        assertEquals(emptyList(), wf.gradleProblems())
    }

    /** B2a T2 (R-1, RA6-2, RA6-3): edits that YAML and GitHub read as the same workflow pass every text rule. */
    @Test fun harmlessEditsPassTheTextRules() {
        val cases = harmless()
        assertEquals(14, cases.size)
        for ((name, v) in cases) assertEquals(emptyList(), CrdReleaseWorkflowText(v).problems(golden), "harmless edit $name")
    }

    /** B2a T2: the loosened rules still refuse what drops, hides or overrides the pin; each edit names the rule it has to trip. */
    @Test fun editsThatDropHideOrOverrideThePinAreRefused() {
        val cases = refused()
        assertEquals(15, cases.size)
        for ((name, v, want) in cases) {
            val p = CrdReleaseWorkflowText(v).problems(golden)
            assertTrue(p.any { want in it }, "edit $name: want a problem with '$want', got $p")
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

    /**
     * RA-3 (dodatek B2bc-1 K6.3): every app build reads the pin out of what it built (`scripts/ci/crd-pin-check.sh check`, after
     * its build step, receipt uploaded) and the release job compares the three receipts against build-crd's outputs before it
     * creates the release. The shell test of the script and `scripts/ci/test-tests-gate.sh` (`pin_receipts`) hold the same
     * rules on edited copies of the workflow; this is the text test next to the other release rules.
     */
    @Test fun everyAppBuildChecksItsCompiledInPinAndTheReleaseComparesTheReceipts() {
        val d = "$"
        val args = "\"${d}PIN_VERSION\" \"${d}PIN_SHA256\" \"${d}PIN_URL\""
        for ((job, app, build) in listOf(Triple("build-android", "android", ":androidApp:assembleRelease"),
            Triple("build-macos", "macos", ":desktopApp:packageDmg"), Triple("build-linux", "linux", ":desktopApp:packageDeb"))) {
            val c = code(job)
            val check = c.indexOfFirst { it.contains("bash scripts/ci/crd-pin-check.sh check $args crd-pin-$app.txt ") }
            assertTrue(check > 0, "$job checks the pin of its built app")
            assertTrue(c.indexOfFirst { it.contains(build) } in 0 until check, "$job checks after it built ($build)")
            val up = c.indexOfFirst { it.trim() == "name: crd-pin-$app" }
            assertTrue(up > check, "$job uploads the receipt crd-pin-$app after the check")
            assertTrue(c.subList(check - 8, minOf(up + 4, c.size)).none { it.contains("continue-on-error") }, "$job: the check and its upload tolerate no failure")
            for (k in listOf("crd_version", "crd_sha256", "crd_url")) {
                assertTrue(c.drop(check - 8).take(12).any { it.contains("needs.build-crd.outputs.$k") }, "$job's check takes $k from build-crd")
            }
        }
        val rel = code("release")
        val cmp = rel.indexOfFirst { it.contains("bash scripts/ci/crd-pin-check.sh compare $args crd-pin-android.txt crd-pin-macos.txt crd-pin-linux.txt") }
        val dl = rel.indexOfFirst { it.trim() == "pattern: crd-pin-*" }
        val create = rel.indexOfFirst { it.contains("gh release create") }
        assertTrue(dl > 0 && cmp > dl && create > cmp, "release: receipts downloaded, compared, and only then the release created ($dl, $cmp, $create)")
        assertTrue(rel.subList(dl - 4, cmp + 10).none { it.contains("continue-on-error") }, "the receipts download and comparison tolerate no failure")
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

    // Edited copies of the real workflow (the gate's ok-* and refusal cases are the same kinds of edit). Anchors are
    // found, not hard-coded lines; the app env edits replace an app build's env, however it is written today, by a
    // known one, so restyling the real env cannot break them.
    private data class Edit(val at: Int, val add: String?, val drop: Int = 0)

    private val ls: List<String> get() = wf.lines

    private fun at(rx: String, after: Int = 0): Int = (after until ls.size).firstOrNull { Regex(rx).containsMatchIn(ls[it]) } ?: fail("anchor $rx not found")

    private fun edit(vararg e: Edit): String {
        val w = ls.toMutableList()
        for (x in e.sortedByDescending { it.at }) {
            repeat(x.drop) { w.removeAt(x.at) }
            if (x.add != null) w.addAll(x.at, x.add.split("\n"))
        }
        return w.joinToString("\n")
    }

    private val pinEntries = CrdReleaseWorkflowText.PIN.map { (k, v) -> "ORG_GRADLE_PROJECT_$k" to (if (v == "true") "'true'" else v) }

    private fun blockEnv(head: String = "    env:", entries: List<String> = pinEntries.map { (k, v) -> "      $k: $v" }) = (listOf(head) + entries).joinToString("\n")

    private fun flowEnv(sep: String) = "    env: {" + sep + pinEntries.joinToString(",$sep") { (k, v) -> if (v.startsWith("'")) "$k: $v" else "$k: '$v'" } + "}"

    /** The lines of [job]'s job env however it is written (block, flow, alias), as (start, count). */
    private fun envSpan(job: String): Pair<Int, Int> = (wf.envSpan(job) ?: fail("$job has no job env the text rules read")).let { it.first to it.last - it.first + 1 }

    private fun pinEnd(): Int {
        val crd = at("^  build-crd:$")
        val last = golden.trimEnd('\n').split("\n").last()
        return (crd until ls.size).firstOrNull { ls[it] == last }?.plus(1) ?: fail("the golden copy's last line is not in build-crd")
    }

    private fun harmless(): List<Pair<String, String>> {
        val crd = at("^  build-crd:$")
        val upload = at("^      - name: Upload crd binary$", crd)
        val goflags = at("^      GOFLAGS: ", crd)
        val (le, ln) = envSpan("build-linux")
        val (ae, an) = envSpan("build-android")
        val (me, mn) = envSpan("build-macos")
        val e = pinEntries.map { (k, v) -> "      $k: $v" }
        val manjaro = at("^    steps:$", at("^  package-manjaro:$"))
        return listOf(
            "comment-names-gradle-in-a-script" to edit(Edit(manjaro + 1, "      - run: |\n          # no gradle here: the deb from build-linux is repacked\n          true")),
            "doc-start" to (if (ls[0] == "---") text else edit(Edit(0, "---"))),
            "app-env-blank-line" to edit(Edit(le, blockEnv(entries = e.take(1) + "" + e.drop(1)), ln)),
            "app-env-comments" to edit(Edit(le, blockEnv(entries = e.take(2) + listOf("# col 0", "    # col 4", "      # col 6") + e.drop(2)), ln)),
            "app-env-trailing-comment" to edit(Edit(le, blockEnv() + "  # an empty pin fails the build", ln)),
            "app-env-double-quoted-true" to edit(Edit(le, blockEnv().replace("'true'", "\"true\""), ln)),
            "app-env-flow" to edit(Edit(le, flowEnv(" "), ln)),
            "app-env-flow-lines" to edit(Edit(le, flowEnv("\n      "), ln)),
            "app-env-anchor-alias" to edit(Edit(ae, blockEnv("    env: &crdpin"), an), Edit(me, "    env: *crdpin", mn), Edit(le, "    env: *crdpin", ln)),
            "comment-crdVersion" to edit(Edit(le, "    # the crdVersion comes from crd/VERSION, CRD_VERSIONS and crdUrls are other names")),
            "crd-col0-commented-step" to edit(Edit(upload, "#      - name: Debug listing\n#        run: ls -l crd-out")),
            "crd-col0-todo" to edit(Edit(upload, "# TODO: sign the binary")),
            "crd-comment-after-pin" to edit(Edit(pinEnd(), "        # end of the pin step")),
            "crd-env-comments" to edit(Edit(goflags, "# from crd/go.version\n      GOFLAGS: -mod=readonly  # no module downloads", 1)),
        )
    }

    private fun refused(): List<Triple<String, String, String>> {
        val crd = at("^  build-crd:$")
        val goflags = at("^      GOFLAGS: ", crd)
        val pinEnd = pinEnd()
        val android = at("^    steps:$", at("^  build-android:$")) + 1
        val manjaro = at("^    steps:$", at("^  package-manjaro:$"))
        val (le, ln) = envSpan("build-linux")
        val (ae, an) = envSpan("build-android")
        val e = pinEntries.map { (k, v) -> "      $k: $v" }
        return listOf(
            Triple("new-app-job-without-pin", edit(Edit(at("^  package-manjaro:$"), "  build-windows:\n    runs-on: windows-latest\n    needs: [version, build-crd]\n    steps:\n      - uses: actions/checkout@v4\n      - run: ./gradlew :desktopApp:packageMsi")), "unknown app build: build-windows"),
            Triple("gradle-in-other-job", edit(Edit(manjaro + 1, "      - run: ./gradlew :desktopApp:createDistributable")), "unknown app build: package-manjaro"),
            Triple("gradle-path-in-a-script", edit(Edit(manjaro + 1, "      - run: |\n          set -e\n          # the desktop build again\n          /usr/bin/gradle help")), "unknown app build: package-manjaro"),
            Triple("col0-comment-then-shell", edit(Edit(pinEnd, "# c\n        shell: bash .github/wrap.sh {0}")), "shell or working-directory"),
            Triple("col0-comment-then-timeout", edit(Edit(pinEnd, "# c\n        timeout-minutes: 1")), "not the golden copy"),
            Triple("col0-comment-then-job-env-path", edit(Edit(goflags + 1, "# c\n      PATH: /tmp/evil:/usr/bin:/bin")), "build-crd env"),
            Triple("blank-then-job-env-path", edit(Edit(goflags + 1, "\n      PATH: /tmp/evil:/usr/bin:/bin")), "build-crd env"),
            Triple("comment-in-app-env-names-P", edit(Edit(le, blockEnv(entries = e.take(2) + "      # -PcrdSha=0" + e.drop(2)), ln)), "outside the app jobs' env"),
            Triple("cmdline-P", edit(Edit(android, "      - run: ./gradlew help -PcrdSha=0")), "outside the app jobs' env"),
            Triple("pin-required-false", edit(Edit(le, blockEnv().replace("'true'", "'false'"), ln)), "crdPinRequired is 'false'"),
            Triple("pin-required-plain-true", edit(Edit(le, blockEnv().replace("'true'", "true"), ln)), "crdPinRequired is true"),
            Triple("duplicate-entry", edit(Edit(le, blockEnv(entries = e + e[1]), ln)), "2 entries ORG_GRADLE_PROJECT_crdSha"),
            Triple("missing-entry", edit(Edit(le, blockEnv(entries = e.take(3)), ln)), "0 entries ORG_GRADLE_PROJECT_crdPinRequired"),
            Triple("flow-entry-names-the-pin", edit(Edit(le, flowEnv(" ").removeSuffix("}") + ", X: -PcrdSha=0}", ln)), "entry X names the app pin"),
            Triple("alias-in-other-job", edit(Edit(ae, blockEnv("    env: &crdpin"), an), Edit(manjaro, "    env: *crdpin")), "alias *crdpin"),
        )
    }
}

/**
 * The release workflow as the text rules read it (the gate's `crd_pin_step_is_golden` reads it the same way): lines
 * split at `\n`, jobs the two-space-indented keys under `jobs:`. A comment line never ends a text cut (a step, a
 * block, an env), as it ends no YAML node either (B2a T2, RA6-2). Each check returns its problems (empty = passes).
 */
private class CrdReleaseWorkflowText(val text: String) {
    val lines: List<String> = text.split("\n")

    /** Job name -> indices into [lines] of its lines (the job's own key line excluded), in file order. */
    private val jobIdx: Map<String, List<Int>> = run {
        val out = LinkedHashMap<String, MutableList<Int>>()
        val start = lines.indexOf("jobs:")
        if (start < 0) return@run out
        var cur: MutableList<Int>? = null
        for (i in start + 1 until lines.size) {
            val l = lines[i]
            val m = JOB.find(l)
            if (m != null) cur = mutableListOf<Int>().also { out[m.groupValues[1]] = it }
            else if (l.isNotEmpty() && !l.startsWith(" ") && !l.startsWith("#")) break
            else cur?.add(i)
        }
        out
    }

    val jobNames: Set<String> get() = jobIdx.keys

    fun job(name: String): List<String>? = jobIdx[name]?.map { lines[it] }

    fun problems(golden: String): List<String> =
        pinStepProblems(golden) + hiddenYamlProblems() + pinEnvProblems() + pinElsewhereProblems() + gradleProblems()

    /** The lines under the single `    key:` line of [job] that are indented six or more, blank lines and comments skipped (they end no block) and a trailing ` # …` dropped; null if the key is not there once. */
    private fun block(job: List<String>, key: String): List<String>? {
        val at = job.withIndex().filter { it.value == "    $key:" }.map { it.index }
        if (at.size != 1) return null
        return job.drop(at.single() + 1).takeWhile { it.isBlank() || isComment(it) || it.startsWith("      ") }
            .filterNot { it.isBlank() || isComment(it) }.map { stripComment(it) }
    }

    /** I11: the pin step is the golden copy, and what surrounds it is known (see CrdReleaseWorkflowTest.thePinStepIsTheGoldenCopy). */
    fun pinStepProblems(golden: String): List<String> {
        val p = mutableListOf<String>()
        val top = lines.mapNotNull { TOP_KEY.find(it)?.groupValues?.get(1) }
        if (top != listOf("name", "on", "permissions", "concurrency", "jobs")) p += "top-level keys are not the known ones (no env or defaults): $top"
        val job = job("build-crd") ?: return p + "no job build-crd"
        val keys = job.mapNotNull { Regex("^    ([A-Za-z0-9_-]+):").find(it)?.groupValues?.get(1) }
        if (keys != listOf("runs-on", "timeout-minutes", "needs", "outputs", "env", "steps")) p += "build-crd keys are not the known ones (no defaults, container, services): $keys"
        val outputs = listOf("crd_version", "crd_sha256", "crd_url").map { "      $it: \${{ steps.pin.outputs.$it }}" }
        if (block(job, "outputs") != outputs) p += "build-crd outputs are not exactly the pin step's: ${block(job, "outputs")}"
        if (block(job, "env") != listOf("      GOTOOLCHAIN: local", "      GOFLAGS: -mod=readonly")) p += "build-crd env is not the known one: ${block(job, "env")}"
        for (tok in listOf("GITHUB_ENV", "GITHUB_PATH", "BASH_ENV")) if (job.any { tok in it }) p += "build-crd mentions $tok"
        val uses = job.filter { Regex("""^\s*(- )?uses:""").containsMatchIn(it) }.map { it.substringAfter("uses:").trim() }
        if (uses != listOf("actions/checkout@v4", "actions/setup-go@v5", "actions/upload-artifact@v4")) p += "build-crd uses other actions: $uses"
        val steps = mutableListOf<MutableList<String>>()
        var cur: MutableList<String>? = null
        for (l in job) {
            if (l.startsWith("      - ")) cur = mutableListOf(l).also { steps += it }
            else if (cur != null && (l.isBlank() || l.startsWith("       ") || isComment(l))) cur.add(l)
            else cur = null
        }
        // blank lines and comments at the step's end, at most as deep as its keys (deeper ones are lines of the run body)
        for (s in steps) while (s.isNotEmpty() && (s.last().isBlank() || (isComment(s.last()) && indent(s.last()) <= 8))) s.removeAt(s.lastIndex)
        val pins = steps.filter { s -> s.any { Regex("""^\s*(- )?id:\s*["']?pin["']?\s*(#.*)?$""").matches(it) } }
        if (pins.size != 1) p += "build-crd has ${pins.size} steps with id pin"
        else if (pins.single().joinToString("\n") + "\n" != golden) p += "the pin step is not the golden copy golden/crd-pin-step.yml"
        return p
    }

    /** I12: lines YAML reads otherwise than the text rules (see CrdReleaseWorkflowTest.theWorkflowHidesNoYamlFromTheTextRules). */
    fun hiddenYamlProblems(): List<String> {
        val p = mutableListOf<String>()
        if ('\r' in text) p += "the workflow has a \\r: YAML breaks lines there, the text rules do not"
        lines.withIndex().filter { (i, l) -> l.isNotEmpty() && !l.startsWith(" ") && !l.startsWith("#") && !(i == 0 && DOC_START.matches(l)) }
            .filterNot { PLAIN.containsMatchIn(it.value) }.forEach { p += "a top-level line that does not start with a plain key: ${it.value}" }
        val crd = job("build-crd") ?: return p + "no job build-crd"
        var body = -1 // indent of the key whose block scalar the lines belong to, -1 outside one
        for (l in crd) {
            val ind = indent(l)
            if (body >= 0 && (l.isBlank() || ind > body)) continue
            body = -1
            if (l.isBlank() || isComment(l)) continue
            if (!PLAIN.containsMatchIn(l)) p += "build-crd: not a plain key: $l"
            if (SHELL.containsMatchIn(l)) p += "build-crd: a step's own shell or working-directory: $l"
            SCALAR.find(l)?.let { body = it.groupValues[1].length }
        }
        return p
    }

    data class Entry(val key: String, val value: String, val quoted: Boolean, val line: Int)

    /**
     * The entries of [job]'s job env as the text reads them: a block (blank lines and comments skipped, a trailing
     * ` # …` dropped), a flow mapping on one or more lines, either with an anchor, or an alias of such an env
     * elsewhere (its anchor is noted in [anchors]); null with a problem in [p] when it is none of these.
     */
    fun env(job: String, p: MutableList<String>, anchors: MutableSet<String> = mutableSetOf()): List<Entry>? {
        val idx = jobIdx[job] ?: run { p += "no job $job"; return null }
        val at = idx.filter { ENV.matches(lines[it]) }
        if (at.size != 1) { p += "$job has ${at.size} job env keys"; return null }
        return mapping(at.single(), ENV.find(lines[at.single()])!!.groupValues[1], "$job job env", p, anchors, alias = false)
    }

    /** The lines of [job]'s job env: its key line through its last entry or the end of its flow mapping, or the key line alone for an alias; null when [env] cannot read it. */
    fun envSpan(job: String): IntRange? {
        val at = jobIdx[job]?.filter { ENV.matches(lines[it]) }?.singleOrNull() ?: return null
        val rest = stripComment(ENV.find(lines[at])!!.groupValues[1]).trim().replace(ANCHOR, "").trim()
        if (ALIAS.matches(rest)) return at..at
        flowEnd = -1
        val entries = env(job, mutableListOf()) ?: return null
        return if (rest.startsWith("{")) at..flowEnd else at..(entries.maxOfOrNull { it.line } ?: at)
    }

    private var flowEnd = -1 // the line on which the last flow mapping read ended

    private fun mapping(keyLine: Int, after: String, what: String, p: MutableList<String>, anchors: MutableSet<String>, alias: Boolean): List<Entry>? {
        var rest = stripComment(after).trim()
        ANCHOR.find(rest)?.let { anchors += it.groupValues[1]; rest = rest.substring(it.value.length).trim() }
        ALIAS.matchEntire(rest)?.let { m ->
            val name = m.groupValues[1]
            val def = Regex("""^\s*[A-Za-z0-9_-]+:\s*&${Regex.escape(name)}(\s.*)?$""")
            val defs = lines.indices.filter { def.matches(lines[it]) }
            if (defs.size != 1 || alias) { p += "$what: the alias *$name has ${defs.size} anchors the text rules read"; return null }
            return mapping(defs.single(), lines[defs.single()].substringAfter("&$name"), what, p, anchors, alias = true)
        }
        if (rest.isEmpty()) {
            val out = mutableListOf<Entry>()
            val ind = indent(lines[keyLine])
            for (i in keyLine + 1 until lines.size) {
                val l = lines[i]
                if (l.isBlank() || isComment(l)) continue
                if (indent(l) <= ind) break
                val m = ENTRY.matchEntire(stripComment(l)) ?: run { p += "$what: a line the text rules do not read as an entry: ${l.trim()}"; return null }
                out += entry(m.groupValues[1], m.groupValues[2], i)
            }
            return out
        }
        if (rest.startsWith("{")) return flow(keyLine, rest, what, p)
        p += "$what is no mapping the text rules read: ${lines[keyLine].trim()}"
        return null
    }

    /** A flow mapping `{k: v, …}` from [first] (its start on [keyLine]) on, over as many lines as it takes. */
    private fun flow(keyLine: Int, first: String, what: String, p: MutableList<String>): List<Entry>? {
        val out = mutableListOf<Entry>()
        val cur = StringBuilder()
        var curLine = -1
        var quote: Char? = null
        var depth = 0
        var line = keyLine
        var s = first
        while (true) {
            var j = 0
            while (j < s.length) {
                val c = s[j]
                if (quote != null) {
                    cur.append(c)
                    if (quote == '"' && c == '\\' && j + 1 < s.length) { cur.append(s[j + 1]); j++ }
                    else if (c == quote) { if (quote == '\'' && j + 1 < s.length && s[j + 1] == '\'') { cur.append('\''); j++ } else quote = null }
                } else when (c) {
                    '\'', '"' -> { quote = c; if (curLine < 0) curLine = line; cur.append(c) }
                    '{' -> if (++depth > 1) { p += "$what: a nested flow mapping"; return null }
                    ',', '}' -> {
                        if (cur.isNotBlank()) {
                            val m = FLOW_ENTRY.matchEntire(cur.toString().trim()) ?: run { p += "$what: an entry the text rules do not read: ${cur.trim()}"; return null }
                            out += entry(m.groupValues[1], m.groupValues[2], curLine)
                        }
                        cur.clear(); curLine = -1
                        if (c == '}') { flowEnd = line; return if (s.substring(j + 1).isBlank()) out else { p += "$what: text after the flow mapping"; null } }
                    }
                    else -> { if (curLine < 0 && !c.isWhitespace()) curLine = line; cur.append(c) }
                }
                j++
            }
            if (++line >= lines.size) { p += "$what: the flow mapping does not end"; return null }
            s = " " + stripComment(lines[line])
        }
    }

    private fun entry(key: String, raw: String, line: Int): Entry {
        val v = raw.trim()
        return when {
            v.length >= 2 && v.startsWith("'") && v.endsWith("'") -> Entry(key, v.substring(1, v.length - 1).replace("''", "'"), true, line)
            v.length >= 2 && v.startsWith("\"") && v.endsWith("\"") -> Entry(key, v.substring(1, v.length - 1), true, line)
            else -> Entry(key, v, false, line)
        }
    }

    /** Each app build's job env has each pin entry once, with the pin's value (`true` a string, so quoted). */
    fun pinEnvProblems(): List<String> {
        val p = mutableListOf<String>()
        for (app in APPS) {
            val env = env(app, p) ?: continue
            for ((k, v) in PIN) {
                val hit = env.filter { it.key == "ORG_GRADLE_PROJECT_$k" }
                if (hit.size != 1) { p += "$app job env has ${hit.size} entries ORG_GRADLE_PROJECT_$k"; continue }
                val e = hit.single()
                if (e.value != v || (v == "true" && !e.quoted)) p += "$app job env ORG_GRADLE_PROJECT_$k is ${if (e.quoted) "'${e.value}'" else e.value}, want ${if (v == "true") "'true'" else v}"
            }
        }
        return p
    }

    /** I13: the pin is named only on the lines of the app builds' pin entries (see CrdReleaseWorkflowTest.theAppsGetThePinOnlyFromTheirJobEnv). */
    fun pinElsewhereProblems(): List<String> {
        val p = mutableListOf<String>()
        val allowed = HashSet<Int>()
        val anchors = mutableSetOf<String>()
        val envLines = HashSet<Int>()
        for (app in APPS) {
            val env = env(app, mutableListOf(), anchors) ?: continue // an unreadable env is pinEnvProblems'
            envLines += jobIdx.getValue(app).filter { ENV.matches(lines[it]) }
            for (e in env) {
                val pinKey = e.key.startsWith("ORG_GRADLE_PROJECT_") && e.key.removePrefix("ORG_GRADLE_PROJECT_") in PIN
                if (pinKey) allowed += e.line
                else if (TOK.containsMatchIn(e.key) || TOK.containsMatchIn(e.value)) p += "$app job env entry ${e.key} names the app pin"
            }
        }
        lines.forEachIndexed { i, l -> if (TOK.containsMatchIn(l) && i !in allowed) p += "line ${i + 1} names the app pin outside the app jobs' env: ${l.trim().take(120)}" }
        for (a in anchors) {
            val use = Regex("""(:|^\s*-)\s*\*${Regex.escape(a)}\s*(#.*)?$""")
            lines.forEachIndexed { i, l -> if (i !in envLines && !isComment(l) && use.containsMatchIn(l)) p += "line ${i + 1}: the alias *$a of the pin env outside the app jobs' env: ${l.trim()}" }
        }
        return p
    }

    /** RA6-1: a job that runs gradle and is not one of [APPS] is an unknown app build. */
    fun gradleProblems(): List<String> = jobIdx.keys.filter { it !in APPS }.mapNotNull { j ->
        runLines(j).firstOrNull { GRADLE.containsMatchIn(it) }?.let {
            "unknown app build: $j runs gradle (${it.trim().take(80)}) but is not one of $APPS: add it to APPS here and in scripts/ci/test-tests-gate.sh, with the pin in its job env"
        }
    }

    /** The commands [job]'s steps run: each `run:` value or the lines of its block scalar (the script's comment lines dropped); a gradle-build-action step as `gradle`. */
    fun runLines(job: String): List<String> {
        val js = job(job) ?: return emptyList()
        val out = mutableListOf<String>()
        var i = 0
        while (i < js.size) {
            val l = js[i++]
            if (BUILD_ACTION.containsMatchIn(l)) out += "gradle"
            val m = RUN.find(l) ?: continue
            val col = m.groups[2]!!.range.first
            val rest = stripComment(m.groupValues[3]).trim()
            if (BLOCK_SCALAR.matches(rest)) {
                while (i < js.size && (js[i].isBlank() || indent(js[i]) > col)) { if (!isComment(js[i])) out += js[i]; i++ }
            } else out += rest
        }
        return out
    }

    companion object {
        /** The app builds: the jobs that get the crd pin in their job env (the gate's APPS in scripts/ci/test-tests-gate.sh). */
        val APPS = listOf("build-android", "build-macos", "build-linux")

        /** The pin's Gradle properties and their values in each app build's job env (as YAML reads them). */
        val PIN = linkedMapOf(
            "crdVer" to "\${{ needs.build-crd.outputs.crd_version }}",
            "crdSha" to "\${{ needs.build-crd.outputs.crd_sha256 }}",
            "crdUrl" to "\${{ needs.build-crd.outputs.crd_url }}",
            "crdPinRequired" to "true",
        )

        /** The pin's property names (any case, as a word), `-Pcrd`, `ORG_GRADLE_PROJECT_crd` and `org.gradle.project.crd` (the gate's `tok`). */
        val TOK = Regex("(?<![A-Za-z0-9])crd(ver|sha|url|pinrequired)(?![A-Za-z0-9])|-pcrd|org[._]gradle[._]project[._]crd", RegexOption.IGNORE_CASE)

        /** gradle or gradlew as a command (the gate's `gradle`): not build.gradle.kts, ~/.gradle, setup-gradle. */
        val GRADLE = Regex("""(?:^|[\s;&|(`'"/])(?:gradlew(?:\.bat)?|gradle)(?=$|[\s;&|)`'"])""")

        private val JOB = Regex("^  ([A-Za-z0-9_-]+):\\s*$")
        private val TOP_KEY = Regex("^([A-Za-z0-9_-]+):")
        private val DOC_START = Regex("^---\\s*$")
        private val PLAIN = Regex("""^ *(- +)*[A-Za-z0-9_]""")
        private val SCALAR = Regex("""^( *(- +)*)[A-Za-z0-9_-]+: *[|>][-+0-9]* *(#.*)?$""")
        private val SHELL = Regex("""^ *(- +)*(shell|working-directory):""")
        private val ENV = Regex("^    env:(.*)$")
        private val ANCHOR = Regex("^&(\\S+)")
        private val ALIAS = Regex("^\\*(\\S+)$")
        private val ENTRY = Regex("""^\s+([A-Za-z0-9_]+):\s*(.*?)\s*$""")
        private val FLOW_ENTRY = Regex("""^([A-Za-z0-9_]+)\s*:\s*(.*)$""", RegexOption.DOT_MATCHES_ALL)
        private val RUN = Regex("""^(\s*(?:-\s+)?)(run):\s*(.*)$""")
        private val BLOCK_SCALAR = Regex("^[|>][-+0-9]*$")
        private val BUILD_ACTION = Regex("""uses:\s*gradle/gradle-build-action""")

        private fun isComment(l: String) = l.trimStart(' ').startsWith("#")
        private fun indent(l: String) = l.length - l.trimStart(' ').length
        private fun stripComment(l: String) = l.replace(Regex("""\s+#.*$"""), "")
    }
}
