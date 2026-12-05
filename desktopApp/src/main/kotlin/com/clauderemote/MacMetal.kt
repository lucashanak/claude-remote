package com.clauderemote

import com.clauderemote.util.FileLogger

/**
 * macOS: Java2D (the Swing terminal, JediTerm) renders through Metal instead of OpenGL.
 *
 * Why: the bundled JDK 17 still defaults to Java2D's OpenGL pipeline on macOS, which Apple only emulates over Metal
 * (`AppleMetalOpenGLRenderer`). Sampled on the user's Mac (v1.0.587, 2026-12-05): with the terminal drawing 7–9 frames
 * a second the app took ~25 % CPU, and almost all of it was the `Java2D Queue Flusher` thread inside that GL driver
 * (texture swizzling, render-pipeline lookups). JDK 17's Metal pipeline (JEP 382) skips the emulation layer: a probe
 * on the same Mac drawing a 1600×1000 screen of text into a VolatileImage 30 times a second cost 296 ms of CPU a
 * frame on OpenGL (78.5 % of a core, and it could not keep up) and 16 ms on Metal (12.5 %).
 * Compose itself (skiko) already draws with Metal; this only concerns Swing.
 *
 * Decided once in [decide], before anything touches AWT (Java2D picks its pipeline when it starts). On by default;
 * [com.clauderemote.storage.AppSettings.macMetalRendering] turns it off after a restart, and
 * `-Dsun.java2d.metal=true|false` given at launch wins over both.
 */
internal object MacMetal {
    private const val SETTING_KEY = "mac_metal_rendering"

    private val isMac: Boolean get() = System.getProperty("os.name").orEmpty().contains("mac", ignoreCase = true)

    fun decide() {
        if (!isMac || System.getProperty("sun.java2d.metal") != null) return
        val wanted = runCatching {
            com.clauderemote.storage.PlatformPreferences().getBoolean(SETTING_KEY, true)
        }.getOrDefault(true)
        if (wanted) System.setProperty("sun.java2d.metal", "true")
    }

    /** The pipeline Java2D actually runs (a fallback to OpenGL shows here); null off macOS. Touches AWT: call late. */
    fun pipeline(): String? {
        if (!isMac) return null
        val config = runCatching {
            java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration
                .javaClass.simpleName
        }.getOrNull() ?: return "unknown"
        return when {
            config.startsWith("MTL") -> "Metal"
            config.startsWith("CGL") -> "OpenGL"
            else -> config
        }
    }

    fun log() {
        if (!isMac) return
        FileLogger.log("Desktop", "java2d pipeline: ${pipeline()} (sun.java2d.metal=${System.getProperty("sun.java2d.metal")})")
    }
}
