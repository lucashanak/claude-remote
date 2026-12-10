import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("jvm")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

repositories {
    google()
    mavenCentral()
    maven("https://maven.pkg.jetbrains.space/public/p/compose/dev")
    maven("https://packages.jetbrains.team/maven/p/ij/intellij-dependencies")
}

dependencies {
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")

    // JediTerm — pure Swing terminal emulator (no WebView needed)
    implementation("org.jetbrains.jediterm:jediterm-core:3.64")
    implementation("org.jetbrains.jediterm:jediterm-ui:3.64")
}

compose.desktop {
    application {
        mainClass = "com.clauderemote.MainKt"

        // Force dark titlebar / system chrome on macOS to match the app theme.
        // Must be a JVM arg (set before AWT initialises) — setting the system
        // property from inside main() is too late.
        jvmArgs += listOf("-Dapple.awt.application.appearance=NSAppearanceNameDarkAqua")

        // A heap cap (the JVM default is a quarter of RAM: 8 GB on a 32 GB Mac) and an idle G1 cycle every minute,
        // which hands unused heap back to the system. The app used ~140 MB of a 320 MB heap with 72 tabs
        // (2026-12-10), so 1.5 GB leaves ten times the room.
        jvmArgs += listOf("-Xmx1536m", "-XX:G1PeriodicGCInterval=60000")

        // The runtime bundled into the package. Linux release builds set CR_PACKAGING_JDK to a JetBrains Runtime
        // (build-and-release.yml): its WLToolkit lets the window run natively on Wayland instead of through XWayland
        // (NativeWayland.kt). Unset = the Gradle JDK, as before (macOS, Windows, local builds).
        System.getenv("CR_PACKAGING_JDK")?.takeIf { it.isNotBlank() }?.let { javaHome = it }

        nativeDistributions {
            // Per-OS packaged formats. AppImage/Rpm are intentionally NOT listed:
            // Compose validates the whole targetFormats list against the host OS,
            // and TargetFormat.AppImage makes the macOS packageDmg configuration
            // fail ("Unexpected target format for MacOS: AppImage"). The Linux
            // build uses :createDistributable (a format-less app-image, also the
            // source for the Manjaro PKGBUILD) plus packageDeb, so Deb is enough.
            targetFormats(TargetFormat.Dmg, TargetFormat.Deb, TargetFormat.Msi)
            packageName = "Claude Remote"
            packageVersion = "1.0.0"
            description = "Claude Code Remote Controller"
            vendor = "Claude Remote"
            macOS {
                bundleID = "com.clauderemote.desktop"
                val icns = project.file("src/main/resources/icon.icns")
                val png = project.file("src/main/resources/icon.png")
                iconFile.set(if (icns.exists()) icns else png)
            }

            windows {
                iconFile.set(project.file("src/main/resources/icon.ico"))
                menuGroup = "Claude Remote"
                upgradeUuid = "e5a8b2c1-3d4f-4a6e-9b7c-8d2e1f0a3b5c"
                shortcut = true
                dirChooser = true
                perUserInstall = true
            }

            linux {
                iconFile.set(project.file("src/main/resources/icon.png"))
                debMaintainer = "clauderemote@example.com"
                appCategory = "Development"
            }
        }
    }
}
