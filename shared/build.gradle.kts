plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.android.library")
}

kotlin {
    androidTarget {
        compilations.all {
            kotlinOptions {
                jvmTarget = "17"
            }
        }
    }

    jvm("desktop")

    sourceSets {
        val commonMain by getting {
            dependencies {
                implementation(compose.runtime)
                implementation(compose.foundation)
                implementation(compose.material3)
                implementation(compose.materialIconsExtended)
                implementation(compose.components.resources)
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
                implementation("com.github.mwiede:jsch:0.2.21")
                implementation("com.squareup.okhttp3:okhttp:4.12.0")
                implementation("io.sigpipe:jbsdiff:1.0")
                implementation("org.json:json:20240303")
                implementation("com.mikepenz:multiplatform-markdown-renderer-m3:0.30.0")
                // JetBrains markdown parser (same one the renderer uses,
                // transitively) — used directly to convert message markdown to
                // HTML for rich clipboard copy.
                implementation("org.jetbrains:markdown:0.7.3")
            }
        }
        val androidMain by getting {
            dependencies {
                implementation("androidx.activity:activity-compose:1.9.3")
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
                implementation("com.github.k2-fsa:sherpa-onnx:1.13.1")
                // On-device wake-word engine (offline; AccessKey is a license
                // check only — no audio leaves the device).
                implementation("ai.picovoice:porcupine-android:3.0.2")
            }
        }
        val desktopMain by getting {
            dependencies {
                implementation(compose.desktop.currentOs)
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")
                // The desktop terminal's partial repaint (ui/terminal) extends jediterm's panel; the same version as
                // :desktopApp, which builds the widget around it.
                implementation("org.jetbrains.jediterm:jediterm-core:3.64")
                implementation("org.jetbrains.jediterm:jediterm-ui:3.64")
            }
        }
        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
                // Virtual-time test dispatchers: the session layer is built on
                // delays (quiescence windows, redraw coalescing, poll loops).
                // runTest fast-forwards them so timing tests stay instant.
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
            }
        }
    }

    // ---- Integration test layer: REAL sshd + REAL tmux + the real embedded
    // restore.sh/drift.sh. Sources live in src/desktopIntegrationTest/kotlin.
    //
    // Deliberately its OWN compilation rather than a filtered slice of
    // desktopTest: each test forks an sshd and a tmux server and takes seconds,
    // so it must never be pulled into (or slow down) the fast pure-logic lane.
    // `:shared:desktopTest` compiles only src/{common,desktop}Test, so it can't
    // see these classes at all — the separation is structural, not a filter
    // someone can forget to apply.
    //
    // associateWith(main) is what makes this worth doing: it grants `internal`
    // visibility into :shared, so the tests drive the actual production
    // TmuxProbes / ConnectionRegistry / INSTALL_RESTORE_COMMAND instead of
    // reimplementing them.
    val desktopTarget = targets.getByName("desktop") as
        org.jetbrains.kotlin.gradle.targets.jvm.KotlinJvmTarget
    desktopTarget.compilations.create("integrationTest") {
        associateWith(desktopTarget.compilations.getByName("main"))
        defaultSourceSet.dependencies {
            implementation(kotlin("test"))
            // Pinned to the JUnit4 runner explicitly (the Test task below calls
            // useJUnit()) so kotlin("test") can't resolve to a framework the
            // hand-registered task isn't configured for.
            implementation(kotlin("test-junit"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
            implementation("com.github.mwiede:jsch:0.2.21")
        }
        // LiveFileCanary (testsupport/) is shared with desktopTest; its self-test lives elsewhere.
        defaultSourceSet.kotlin.srcDir("src/desktopTest/kotlin/com/clauderemote/testsupport")
    }
}

// TmuxTargetSyntaxTest SCANS the Kotlin sources of every module at runtime, which
// Gradle cannot see — they are not on the test classpath as files. With the build
// cache on (org.gradle.caching), desktopTest could be restored FROM-CACHE while a
// scanned source has changed, so the guard would silently not run: exactly the
// failure mode it exists to prevent. Declaring the scanned trees as inputs makes a
// change to any of them invalidate the task.
tasks.named<Test>("desktopTest") {
    inputs.files(
        rootProject.layout.projectDirectory.let { root ->
            listOf("shared/src", "androidApp/src", "wearApp/src", "desktopApp/src")
                .map { root.dir(it) }
                .filter { it.asFile.isDirectory }
                .map { project.fileTree(it) { include("**/*.kt") } }
        }
    )
        .withPropertyName("tmuxTargetScanSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .ignoreEmptyDirectories()
}

// crp golden (B2 P): CrpGoldenVectorsTest and the other crp tests read the CRP/1 golden vectors straight from
// protocol/crp/golden/ (the same directory the Go tests read), so a regenerated vector must invalidate the task.
tasks.named<Test>("desktopTest") {
    val crpGolden = rootProject.layout.projectDirectory.dir("protocol/crp/golden")
    systemProperty("crp.golden", crpGolden.asFile.absolutePath)
    inputs.dir(crpGolden)
        .withPropertyName("crpGoldenVectors")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}
// end crp golden (B2 P)

// protocol/crp/net/: the vectors the network carrier shares with crd's listener; read by its tests, so an input as well.
tasks.withType<Test>().matching { it.name == "desktopTest" || it.name == "integrationTest" }.configureEach {
    inputs.dir(rootProject.layout.projectDirectory.dir("protocol/crp/net"))
        .withPropertyName("crpNetVectors")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

// ScreenGalleryTest draws the app's screens into CR_SHOTS (skipped without it). Read through the providers API, like
// CRD_BIN of integrationTest below: the configuration cache would otherwise hand the tests the environment it was stored with.
tasks.named<Test>("desktopTest") {
    for (name in listOf("CR_SHOTS", "CR_SHOTS_ONLY")) {
        val value = providers.environmentVariable(name).orNull
        if (value != null) environment(name, value) else environment.remove(name)
    }
    if (providers.environmentVariable("CR_SHOTS").orNull != null) {
        outputs.upToDateWhen { false } // the pictures are no declared output
        outputs.cacheIf { false }
    }
}

// ---- crd release (B2 I) ------------------------------------------------------------------------------------
// CrdReleaseGenerated.kt (commonMain, generated): the crd pin of this build and the installer script.
//  - Pin from Gradle properties `-PcrdVer=<x.y.z> -PcrdSha=<64 hex> -PcrdUrl=<release asset URL>` (or the
//    ORG_GRADLE_PROJECT_crd* environment variables the release workflow sets). None of them = a local build:
//    CrdRelease.available is false and Settings offers no install. Some of them, or a malformed one, fails the build;
//    `-PcrdPinRequired=true` (the release workflow) fails it when the pin is missing.
//    The rules are GenerateCrdRelease.pinProblem, byte-identical to CrdPinRules.pinProblem in commonMain between the
//    two "crd pin rules" marker lines: a build script cannot call the module it builds, so
//    CrdPinRulesTest tests the rules there and checks that this copy is the same text and that generate() throws on it.
//  - The installer: the bytes of crd/install/crd-install.sh (B1b) as a string constant, null while the file does not
//    exist; CrdInstallScriptFilesTest stays red until it does.
// The script, the unit template and the release workflow are desktopTest inputs too, so a change of any of them can
// never let the tests that read them come back FROM-CACHE.
abstract class GenerateCrdRelease : DefaultTask() {
    @get:Input abstract val crdVer: Property<String>
    @get:Input abstract val crdSha: Property<String>
    @get:Input abstract val crdUrl: Property<String>
    @get:Input abstract val pinRequired: Property<Boolean>
    @get:InputFiles @get:PathSensitive(PathSensitivity.NONE) abstract val installScript: ConfigurableFileCollection
    @get:OutputDirectory abstract val outDir: DirectoryProperty

    // >>> crd pin rules (byte-identical in shared/build.gradle.kts and CrdPinRules.kt; CrdPinRulesTest)
    fun pinProblem(ver: String, sha: String, url: String, required: Boolean): String? {
        val given = listOf(ver, sha, url).count { it.isNotEmpty() }
        if (given == 0) return if (required) "crd pin required (-PcrdPinRequired=true) but -PcrdVer/-PcrdSha/-PcrdUrl are missing" else null
        if (given != 3) return "crd pin: give all of -PcrdVer, -PcrdSha and -PcrdUrl, or none"
        if (!Regex("(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})").matches(ver)) return "crd pin: crdVer '$ver' is not x.y.z"
        if (!Regex("[0-9a-f]{64}").matches(sha)) return "crd pin: crdSha is not 64 lowercase hex"
        if (!Regex("https://github\\.com/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+/releases/download/[A-Za-z0-9._-]+/crd-linux-amd64").matches(url)) {
            return "crd pin: crdUrl '$url' is not a GitHub release asset crd-linux-amd64"
        }
        if (url.length > 2048) return "crd pin: crdUrl is longer than 2048 bytes"
        return null
    }
    // <<< crd pin rules

    @TaskAction
    fun generate() {
        val ver = crdVer.get().trim()
        val sha = crdSha.get().trim()
        val url = crdUrl.get().trim()
        pinProblem(ver, sha, url, pinRequired.get())?.let { throw GradleException(it) }
        val file = installScript.files.single()
        val script: String? = if (file.isFile) {
            val bytes = file.readBytes()
            val text = String(bytes, Charsets.UTF_8)
            // a byte that is not UTF-8 would be replaced on decoding: the constant would no longer be the file
            if (!text.toByteArray(Charsets.UTF_8).contentEquals(bytes)) throw GradleException("crd installer ${file.name} is not valid UTF-8")
            text
        } else null
        fun lit(s: String): String = buildString {
            append('"')
            for (ch in s) when {
                ch == '\\' -> append("\\\\")
                ch == '"' -> append("\\\"")
                ch == '$' -> append("\\$")
                ch in ' '..'~' -> append(ch)
                else -> append("\\u").append("%04x".format(ch.code))
            }
            append('"')
        }
        val scriptExpr = if (script == null) "null" else
            script.chunked(4000).joinToString(",\n            ", "listOf(\n            ", ",\n        ).joinToString(\"\")") { lit(it) }
        val dir = outDir.get().asFile.resolve("com/clauderemote/session/service/crp/install")
        dir.mkdirs()
        dir.resolve("CrdReleaseGenerated.kt").writeText(
            """
            |// Generated by :shared:generateCrdRelease (shared/build.gradle.kts, "crd release (B2 I)"). Do not edit.
            |package com.clauderemote.session.service.crp.install
            |
            |internal object CrdReleaseGenerated {
            |    const val VERSION: String = ${lit(ver)}
            |    const val SHA256: String = ${lit(sha)}
            |    const val URL: String = ${lit(url)}
            |
            |    /** crd/install/crd-install.sh at build time, byte for byte (UTF-8); null when the file did not exist. */
            |    val INSTALL_SCRIPT: String? = $scriptExpr
            |}
            |""".trimMargin()
        )
    }
}

val generateCrdRelease = tasks.register<GenerateCrdRelease>("generateCrdRelease") {
    crdVer.set(providers.gradleProperty("crdVer").orElse(""))
    crdSha.set(providers.gradleProperty("crdSha").orElse(""))
    crdUrl.set(providers.gradleProperty("crdUrl").orElse(""))
    pinRequired.set(providers.gradleProperty("crdPinRequired").map { it.toBoolean() }.orElse(false))
    installScript.from(rootProject.layout.projectDirectory.file("crd/install/crd-install.sh"))
    outDir.set(layout.buildDirectory.dir("generated/crdRelease/commonMain/kotlin"))
}
kotlin.sourceSets.getByName("commonMain").kotlin.srcDir(generateCrdRelease.map { it.outDir })

tasks.named<Test>("desktopTest") {
    val crdInstallDir = rootProject.layout.projectDirectory.dir("crd/install")
    val releaseWorkflow = rootProject.layout.projectDirectory.file(".github/workflows/build-and-release.yml")
    val crdDir = rootProject.layout.projectDirectory.dir("crd")
    val crdDocs = rootProject.layout.projectDirectory.file("docs/crd.md")
    // B1b's files the tests read (crd/build.sh and crd/VERSION: the release job runs them), the docs that define the
    // installer's tokens, this build script (CrdPinRulesTest compares its pin rules) and the release workflow
    inputs.files(
        crdInstallDir.file("crd-install.sh"), crdInstallDir.file("claude-remote-crd.service"), releaseWorkflow,
        crdDir.file("build.sh"), crdDir.file("VERSION"), crdDocs, layout.projectDirectory.file("build.gradle.kts"),
    )
        .withPropertyName("crdInstallSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("clauderemote.crd.installDir", crdInstallDir.asFile.absolutePath)
    systemProperty("clauderemote.crd.dir", crdDir.asFile.absolutePath)
    systemProperty("clauderemote.crd.docs", crdDocs.asFile.absolutePath)
    systemProperty("clauderemote.crd.releaseWorkflow", releaseWorkflow.asFile.absolutePath)
    systemProperty("clauderemote.crd.buildScript", layout.projectDirectory.file("build.gradle.kts").asFile.absolutePath)
    systemProperty("clauderemote.crd.pinRulesSource", layout.projectDirectory.file("src/commonMain/kotlin/com/clauderemote/session/service/crp/install/CrdPinRules.kt").asFile.absolutePath)
}
// ---- end crd release (B2 I) --------------------------------------------------------------------------------

// HARD SAFETY INVARIANT for EVERY Test task (TMUX/TMUX_PANE stripped, private TMUX_TMPDIR, PATH shim
// for `tmux`, sandbox HOME/user.home): configured once for ALL modules in the ROOT build.gradle.kts
// (`subprojects { tasks.withType<Test>() }`), not here, so no module can be left out. A fixture that
// sets its own TMUX_TMPDIR/HOME for a child process (SshdFixture) keeps precedence over it.

// `./gradlew :shared:integrationTest` — the slow lane. Not wired into `check`
// or `allTests`: it needs sshd/tmux/jq on the box, so it stays opt-in.
val integrationTest by tasks.registering(Test::class) {
    val compilation = (kotlin.targets.getByName("desktop") as
        org.jetbrains.kotlin.gradle.targets.jvm.KotlinJvmTarget)
        .compilations.getByName("integrationTest")

    group = "verification"
    description = "Integration tests against a real sshd + real tmux server (slow)."

    testClassesDirs = compilation.output.classesDirs
    classpath = compilation.output.allOutputs + compilation.runtimeDependencyFiles
    dependsOn(compilation.compileTaskProvider)

    useJUnit()
    // RealTranscriptHarnessTest holds one whole transcript's entries in memory
    // at a time — ~100 MiB of JSONL today, and Gradle's default test heap is
    // 512m. An OOM here would read as a parser defect, which is the one thing
    // this lane must never report falsely.
    maxHeapSize = "2g"
    // Real external processes: serial, and never skipped. These assert against
    // the ENVIRONMENT (a live sshd, a real tmux server, the installed restore.sh)
    // rather than against their declared inputs, so reusing a previous result is
    // always wrong.
    //
    // Both switches are needed: `upToDateWhen { false }` only defeats the
    // up-to-date check, and a task that is out-of-date can still be restored
    // FROM-CACHE once org.gradle.caching is on — which would "pass" this lane
    // without ever starting sshd.
    maxParallelForks = 1
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }

    // CrdIntegrationTest runs the crd binary named by CRD_BIN (skipped without it locally, FAILS without it when CI is
    // set). Both are read here through the providers API: with the configuration cache on, the environment a Test task
    // hands its JVM is the one stored with the cache entry, so a CRD_BIN set (or changed) after that never reached the
    // tests; read this way, a changed value invalidates the entry and the JVM gets exactly this run's value (or none).
    // CRD_OLD_BIN (optional, never in CI): an older crd, for the tests of a daemon without `in.once` (0.2.x), `term.pty` (0.3.0) or `rpc.cmd` (0.4.0).
    // NETPEER_BIN: crd's network entry with a talker behind it (crd/internal/netin/netpeer), for the NetCarrier classes.
    for (name in listOf("CRD_BIN", "CRD_OLD_BIN", "NETPEER_BIN", "CI")) {
        val value = providers.environmentVariable(name).orNull
        if (value != null) environment(name, value) else environment.remove(name)
    }

    // B2 C0i-5: which classes this run takes. JUnit4 has no tags and an `assume` would report a skip, so the split is a
    // class filter: an excluded class never appears in the results (`tests N, skipped 0`). Both properties are read
    // through the providers API (configuration-cache inputs, like CRD_BIN above).
    // - TxBurstMeasureTest (P5, ~20 min) runs only with -PcrBurst=true, e.g. `-PcrBurst=true --tests '*TxBurstMeasureTest'`.
    // - The heavy crd classes of round 2 run in their own CI job (tests.yml `integration-crd`, -PcrItHeavy=only) beside
    //   the job `integration` (-PcrItHeavy=false), so neither job pushes the Tests run past the release gate's 55 min. Without
    //   the property (local runs) every class runs. One list for both values: the two jobs together take every class
    //   but P5, and none twice. `only` with no class matching fails the build ("No tests found"): C0i-5 goes to main only
    //   together with the round 2 classes, and a green heavy job that ran nothing is exactly what must not happen.
    //   A pattern `*Name` matches the class, not its nested classes (`Name$Inner` stays in the job `integration`). The list
    //   and this block are pinned word for word in scripts/ci/test-tests-gate.sh, which also checks that each pattern
    //   names exactly one file `<Name>.kt` under src/desktopIntegrationTest.
    val crdHeavy = listOf("*CmdCrdIntegrationTest", "*CrdEvIntegrationTest", "*CrdNetPathIntegrationTest", "*InputCrdIntegrationTest", "*PathCrdIntegrationTest", "*StartCrdIntegrationTest", "*TermCrdIntegrationTest", "*TxCrdIntegrationTest", "*TxHandoverIntegrationTest")
    if (providers.gradleProperty("crBurst").orNull != "true") filter.excludeTestsMatching("*TxBurstMeasureTest")
    when (val heavy = providers.gradleProperty("crItHeavy").orNull) {
        null, "true" -> {}
        "false" -> crdHeavy.forEach { filter.excludeTestsMatching(it) }
        "only" -> crdHeavy.forEach { filter.includeTestsMatching(it) }
        else -> throw GradleException("-PcrItHeavy=$heavy: want true (default), false or only")
    }

    // TMUX/TMUX_PANE/TMUX_TMPDIR/HOME of the test JVM: see the root build.gradle.kts;
    // the fixture strips TMUX again from every child process it spawns.

    // The CI workflow uploads these paths on failure; keep them where it looks.
    reports.junitXml.outputLocation.set(layout.buildDirectory.dir("test-results/integrationTest"))
    reports.html.outputLocation.set(layout.buildDirectory.dir("reports/tests/integrationTest"))
    binaryResultsDirectory.set(layout.buildDirectory.dir("test-results/integrationTest/binary"))

    // sshd/tmux/restore logs land here so a CI-only failure is diagnosable.
    val logDir = layout.buildDirectory.dir("integration-logs").get().asFile
    systemProperty("clauderemote.integration.logDir", logDir.absolutePath)

    testLogging {
        events("passed", "skipped", "failed", "standardOut", "standardError")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStackTraces = true
        showCauses = true
    }

    val resultsDir = layout.buildDirectory.dir("test-results/integrationTest").get().asFile

    doFirst {
        // Start from empty so the CI artifact holds only THIS run's diagnostics,
        // and so the no-results check below cannot be satisfied by a stale XML
        // from an earlier run.
        logDir.deleteRecursively()
        logDir.mkdirs()
        resultsDir.deleteRecursively()
        // Fail LOUDLY on a box without the infrastructure instead of "passing"
        // by running nothing — a silent zero-test success is the failure mode
        // this whole lane exists to prevent.
        val missing = mutableListOf<String>()
        if (!File("/usr/sbin/sshd").canExecute()) missing += "/usr/sbin/sshd (openssh-server)"
        val path = (System.getenv("PATH") ?: "").split(File.pathSeparator)
        for (bin in listOf("tmux", "jq", "ssh-keygen", "flock")) {
            if (path.none { File(it, bin).canExecute() }) missing += bin
        }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "integrationTest cannot run — missing: ${missing.joinToString(", ")}. " +
                    "Install them (see .github/workflows/tests.yml) or run :shared:desktopTest instead."
            )
        }
    }

    doLast {
        val xml = resultsDir.listFiles { f: File -> f.name.endsWith(".xml") }
        if (xml == null || xml.isEmpty()) {
            throw GradleException(
                "integrationTest produced NO test results — the source set compiled but nothing ran. " +
                    "That is a wiring failure, not a pass."
            )
        }
    }
}

// ---- CI shards ---------------------------------------------------------------------------------------------
// `-PtestShard=<i>/<n>` runs the i-th of n parts of desktopTest or integrationTest; tests.yml runs the parts as a
// matrix. The part of a class follows from its name, n and the numbers below, which all parts of a commit share, so every
// class (also one nobody listed here) is in exactly one part. The seconds only balance the parts: classes measured above
// ~8 s on GHA (run 52419014518), the rest is spread by hash. A stale number makes a part slower, never incomplete.
// Without the property everything runs.
// The block and the class TestShard are pinned word for word in scripts/ci/test-tests-gate.sh.
// Each map is balanced apart: desktopTest, the job integration, the job integration-crd.
val testSeconds = listOf(mapOf(
    // desktopTest
    "DialogScriptShellTest" to 150, "OwnerDialogShellTest" to 107, "OldInputBannerTest" to 67, "ChatHistoryViewTest" to 64, "NetDevicesScreenTest" to 55,
    "OldInputTest" to 44, "SingleInstanceTest" to 42,
    "CrdTabWiringTest" to 46, "FallbackSettleWaitTest" to 43, "ReconnectLivenessTest" to 41,
    "ReplyServerCommandTest" to 39, "HookStateNotifyTest" to 34, "TxHandoverTest" to 34, "BackgroundParkTest" to 33,
    "TerminalScreenDialogTest" to 28, "EventSinkSeamTest" to 25, "TranscriptViewTest" to 23,
    "ChannelBudgetSitesTest" to 21, "FullTransportTest" to 19, "SessionOpsParseTest" to 19, "RenameReconnectTest" to 16,
    "TranscriptStreamPollTest" to 16, "TranscriptTasksAndPicturesTest" to 16, "LiveFileCanaryTest" to 15,
    "OpenedAdoptionWiringTest" to 15, "SockhealRefusalBrakeTest" to 15, "TerminalScreenDraftsTest" to 15,
    "AttachMenuTest" to 14, "FavoriteCommandsShellTest" to 14, "SshManagerInputOrderTest" to 14,
    "OrchestratorReleaseTest" to 13, "StdinScriptShellTest" to 13, "TranscriptCardsDrawTest" to 13,
    "HistoryLoaderTest" to 12, "LauncherScreenTest" to 12, "SessionSwitchShellTest" to 12,
    "CrpEvSourceThreadsTest" to 11, "CrpTxSourceThreadsTest" to 11, "GatedExecChannelsTest" to 11,
    "EvRouteServiceTest" to 10, "FreshCreateParseTest" to 10, "WatcherCharacterizationTest" to 10,
    "ChannelOpenTest" to 9, "ChannelSuspectTest" to 9, "JschCrpPipeTest" to 9, "AccountsScreenTest" to 8,
    "ExecNoFreshConnectionTest" to 8, "LegacyPollerBudgetTest" to 8, "RenameUncertainTest" to 8,
), mapOf(
    // integrationTest -PcrItHeavy=false
    "SshTransportIntegrationTest" to 443, "ChannelHealthIntegrationTest" to 207, "ChannelBudgetIntegrationTest" to 169,
    "DriftV20IdentityIntegrationTest" to 144, "DriftV20IntegrationTest" to 113, "ExecRerouteIntegrationTest" to 112,
    "RestoreScriptIntegrationTest" to 83, "CrdNewTransportIntegrationTest" to 34, "CrdIntegrationTest" to 81, "HasSessionNoServerIntegrationTest" to 76,
    "ExecWiringIntegrationTest" to 59, "SessionOpsIntegrationTest" to 53, "RenameDriftIntegrationTest" to 50,
    "HookScriptIntegrationTest" to 38, "ExecRoutingIntegrationTest" to 32, "ReconnectLivenessIntegrationTest" to 31,
    "CrdFixtureSelfTest" to 29, "NetCarrierWsIntegrationTest" to 130, "NetCarrierTcpIntegrationTest" to 24, "PoolV2IntegrationTest" to 28, "DriftPrefixesIntegrationTest" to 24,
    "DriftV22IntegrationTest" to 21, "CrdRetryNowIntegrationTest" to 17, "StreamdCharacterizationIntegrationTest" to 10,
    "LazyAttachIntegrationTest" to 9, "FreshLaunchIntegrationTest" to 8,
    "NetAdminLockIntegrationTest" to 63, "NetAdminIntegrationTest" to 39, "NetPairingIntegrationTest" to 67, "NetPairingWholeAppIntegrationTest" to 26,
), mapOf(
    // integrationTest -PcrItHeavy=only, measured on GHA with crd 0.5.0 (run 52498814761); a class without a file takes no
    // room in the balance.
    "TermCrdIntegrationTest" to 655, "CrdNetPathIntegrationTest" to 612, "CmdCrdIntegrationTest" to 394, "PathCrdIntegrationTest" to 180, "StartCrdIntegrationTest" to 127,
    "InputCrdIntegrationTest" to 104, "CrdEvIntegrationTest" to 95, "TxCrdIntegrationTest" to 79,
    "TxHandoverIntegrationTest" to 74,
).filterKeys { file("src/desktopIntegrationTest/kotlin/com/clauderemote/integration/$it.kt").exists() })

class TestShard(private val index: Int, count: Int, seconds: List<Map<String, Int>>) : Spec<FileTreeElement>, java.io.Serializable {
    private val parts = count
    private val placed = HashMap<String, Int>().also { placed ->
        // the slowest first, each to the least loaded part
        for (group in seconds) {
            val load = IntArray(count)
            for ((name, s) in group.entries.sortedWith(compareBy({ -it.value }, { it.key }))) {
                val part = load.indices.minByOrNull { load[it] }!!
                placed[name] = part; load[part] += s
            }
        }
    }
    override fun isSatisfiedBy(file: FileTreeElement): Boolean {
        if (file.isDirectory) return false
        val name = file.name.removeSuffix(".class").substringBefore('$') // a nested class goes with its outer one
        return (placed[name] ?: Math.floorMod(name.hashCode(), parts)) != index - 1
    }
}

providers.gradleProperty("testShard").orNull?.let { shard ->
    val m = Regex("([1-9])/([1-9])").matchEntire(shard) ?: throw GradleException("-PtestShard=$shard: want <i>/<n>")
    val (index, count) = m.destructured.let { (i, n) -> i.toInt() to n.toInt() }
    if (index > count) throw GradleException("-PtestShard=$shard: part $index of $count")
    tasks.withType<Test>().configureEach { exclude(TestShard(index, count, testSeconds)) }
}
// ---- end CI shards -----------------------------------------------------------------------------------------

android {
    namespace = "com.clauderemote.shared"
    compileSdk = 35
    defaultConfig {
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
