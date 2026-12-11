pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://maven.pkg.jetbrains.space/public/p/compose/dev")
        maven("https://jitpack.io")
        // jediterm (the desktop terminal): :desktopApp and :shared's desktop target
        maven("https://packages.jetbrains.team/maven/p/ij/intellij-dependencies") {
            content { includeGroup("org.jetbrains.jediterm") }
        }
    }
}

rootProject.name = "claude-remote"

include(":shared")
include(":androidApp")
include(":desktopApp")
include(":terminal-emulator")
include(":terminal-view")
include(":wearApp")
