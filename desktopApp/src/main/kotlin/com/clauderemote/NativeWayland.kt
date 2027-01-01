package com.clauderemote

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.clauderemote.util.FileLogger
import java.io.File

/**
 * Native Wayland on Linux: the window runs on JetBrains Runtime's WLToolkit instead of going through XWayland.
 *
 * Why: on a KDE Wayland laptop (Intel N100, 2026-12-05) XWayland cost 30–40 % of a core whenever the terminal drew —
 * more than the app itself. A native Wayland client hands the compositor its buffers directly.
 *
 * How (measured, not assumed — Compose 1.7.3 / skiko 0.8.18 on JBR 25):
 *  - Compose's `Window {}` cannot run on WLToolkit: skiko's heavyweight `SkiaLayer` locks the AWT native drawing
 *    surface (JAWT) in `HardwareLayer.init` whatever the render API, and WLToolkit has none ("Can't lock
 *    DrawingSurface"). Skiko's master (2026-12-01) still does.
 *  - `ComposePanel` with `compose.swing.render.on.graphics=true` renders offscreen and paints through Swing `Graphics`
 *    (`SkiaSwingLayer`), which WLToolkit supports. So in this mode the main window is a `JFrame` holding a
 *    `ComposePanel` ([NativeWaylandWindow] in Main.kt), and popups/dialogs are layers on its canvas, blended above the
 *    Swing terminal (`compose.interop.blending`), instead of separate windows.
 *
 * Decided once, in [decide], before anything touches AWT (the toolkit is chosen when AWT starts and cannot change).
 * Only on Linux, with `WAYLAND_DISPLAY` set, on a runtime that has WLToolkit (JBR), and with the setting on
 * ([com.clauderemote.storage.AppSettings.nativeWayland]). A start in this mode that never drew its first frame leaves
 * [pendingMarker] behind; the next start of the same version then stays on X11 (XWayland) instead of failing again.
 */
internal object NativeWayland {
    /** This run uses WLToolkit. */
    var active: Boolean = false
        private set

    /** Why this run is (or is not) on native Wayland, for the log and Settings. */
    var reason: String = "not decided"
        private set

    /** Whether the window has drawn; X11 and the other systems do not ask. */
    var firstFrame = com.clauderemote.desktop.FirstFrame(expected = false)
        private set

    private val dir = File(System.getProperty("user.home"), ".claude-remote")
    private val pendingMarker = File(dir, "wayland-start.pending")
    private val version: String get() = System.getProperty("jpackage.app-version") ?: "dev"

    /** Settings key, shared with [com.clauderemote.storage.AppSettings.nativeWayland]. */
    private const val SETTING_KEY = "linux_native_wayland"

    fun decide() {
        val os = System.getProperty("os.name").orEmpty()
        val wantedBySetting = runCatching {
            com.clauderemote.storage.PlatformPreferences().getBoolean(SETTING_KEY, true)
        }.getOrDefault(true)
        // `-Dclauderemote.nativeWayland=true|false` overrides the setting (a measurement, or a way out). Not
        // awt.toolkit.name itself: JBR sets it to XToolkit at startup, so its value says nothing about a wish.
        val forced = System.getProperty("clauderemote.nativeWayland")?.toBooleanStrictOrNull()
        reason = when {
            !os.contains("linux", ignoreCase = true) -> "not Linux"
            System.getenv("WAYLAND_DISPLAY").isNullOrBlank() -> "no WAYLAND_DISPLAY (X11 session)"
            forced == false -> "off by -Dclauderemote.nativeWayland=false"
            forced == null && !wantedBySetting -> "off in Settings"
            !runtimeHasWlToolkit() -> "runtime without WLToolkit (${System.getProperty("java.vm.vendor")} " +
                "${System.getProperty("java.runtime.version")})"
            forced == null && previousStartFailed() ->
                "the last native Wayland start of v$version drew no frame — X11 until the next version"
            else -> ""
        }
        if (reason.isNotEmpty()) return
        System.setProperty("awt.toolkit.name", "WLToolkit")
        // The Wayland app_id: the compositor matches it to claude-remote.desktop (StartupWMClass) for name and icon.
        setIfAbsent("awt.app.id", "claude-remote")
        applyComposeProperties()
        runCatching { dir.mkdirs(); pendingMarker.writeText(version) }
        active = true
        firstFrame = com.clauderemote.desktop.FirstFrame(expected = true)
        reason = "WAYLAND_DISPLAY=${System.getenv("WAYLAND_DISPLAY")}" + if (forced == true) " (forced)" else ""
    }

    private fun applyComposeProperties() {
        // Offscreen render painted through Swing: the only Compose path that works without a native drawing surface.
        setIfAbsent("compose.swing.render.on.graphics", "true")
        // Popups, menus and dialogs on the window's own canvas, drawn above the Swing terminal (interop blending);
        // never as windows. Not `compose.layers.type=COMPONENT`: with a SwingPanel in the window, Compose 1.7.3 then
        // fails on the first popup (SwingInteropContainer.getClipRectForComponent: "Required value was null").
        setIfAbsent("compose.interop.blending", "true")
    }

    private fun setIfAbsent(key: String, value: String) {
        if (System.getProperty(key) == null) System.setProperty(key, value)
    }

    /** What Settings shows under the switch; null off Linux (the switch is not shown there). */
    fun settingsNote(): String? = when {
        !System.getProperty("os.name").orEmpty().contains("linux", ignoreCase = true) -> null
        active -> "native Wayland"
        else -> "X11/XWayland — $reason"
    }

    /** Called once the window has drawn: this version starts fine on Wayland, so the marker goes. */
    fun confirmStarted() {
        firstFrame.came()
        if (active && pendingMarker.exists()) runCatching { pendingMarker.delete() }
    }

    private fun previousStartFailed(): Boolean =
        runCatching { pendingMarker.isFile && pendingMarker.readText().trim() == version }.getOrDefault(false)

    /** Class lookup without initializing it: WLToolkit's static init connects to the compositor. */
    private fun runtimeHasWlToolkit(): Boolean =
        runCatching { Class.forName("sun.awt.wl.WLToolkit", false, ClassLoader.getSystemClassLoader()); true }
            .getOrDefault(false)

    fun log() {
        FileLogger.log(
            "Desktop",
            "window system: " + (if (active) "native Wayland (WLToolkit)" else "AWT default") +
                " — $reason; toolkit=${runCatching { java.awt.Toolkit.getDefaultToolkit().javaClass.simpleName }.getOrNull()}",
        )
    }
}

/**
 * The main window under native Wayland ([NativeWayland]): a `JFrame` holding a `ComposePanel` (which renders through
 * Swing `Graphics` in this mode), with what `Window {}` would give the rest of the app: close request, title, icon and
 * [state]'s minimized/maximized flags. The window's size starts at [state]'s size. [content] runs in the panel's own
 * composition and gets the frame, as the `Window {}` branch passes its `ComposeWindow`.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@androidx.compose.runtime.Composable
internal fun NativeWaylandWindow(
    onCloseRequest: () -> Unit,
    visible: Boolean,
    title: String,
    icon: java.awt.Image?,
    state: androidx.compose.ui.window.WindowState,
    content: @androidx.compose.runtime.Composable (javax.swing.JFrame) -> Unit,
) {
    val currentClose = androidx.compose.runtime.rememberUpdatedState(onCloseRequest)
    val currentContent = androidx.compose.runtime.rememberUpdatedState(content)
    androidx.compose.ui.window.AwtWindow(
        visible = visible,
        create = {
            javax.swing.JFrame(title).apply {
                val frame = this
                defaultCloseOperation = javax.swing.WindowConstants.DO_NOTHING_ON_CLOSE
                if (icon != null) iconImage = icon
                addWindowListener(object : java.awt.event.WindowAdapter() {
                    override fun windowClosing(e: java.awt.event.WindowEvent) { currentClose.value() }
                })
                addWindowStateListener { e ->
                    state.isMinimized = (e.newState and java.awt.Frame.ICONIFIED) != 0
                    state.placement =
                        if ((e.newState and java.awt.Frame.MAXIMIZED_BOTH) == java.awt.Frame.MAXIMIZED_BOTH)
                            androidx.compose.ui.window.WindowPlacement.Maximized
                        else androidx.compose.ui.window.WindowPlacement.Floating
                }
                val panel = androidx.compose.ui.awt.ComposePanel()
                // Logged first, as the Window {} branch does; then the default (rethrow to the EDT's crash logging).
                panel.exceptionHandler = androidx.compose.ui.window.WindowExceptionHandler { t ->
                    FileLogger.error("Desktop", "Compose panel exception: ${t.message}", t)
                    throw t
                }
                contentPane.add(panel, java.awt.BorderLayout.CENTER)
                val layers = com.clauderemote.ui.components.ComposeLayerProbe(panel)
                javax.swing.RepaintManager.setCurrentManager(
                    com.clauderemote.ui.components.ComposeOnTopRepaintManager(panel) {
                        com.clauderemote.ui.TerminalOverlays.open > 0 || layers.anyOpen()
                    },
                )
                panel.setContent { currentContent.value(frame) }
                // the size goes back to [state], for the next start; a maximized one is not the window's own
                addComponentListener(object : java.awt.event.ComponentAdapter() {
                    override fun componentResized(e: java.awt.event.ComponentEvent) {
                        if (extendedState and java.awt.Frame.MAXIMIZED_BOTH == 0) state.size = DpSize(width.dp, height.dp)
                    }
                })
                val w = state.size.width.value.takeIf { it.isFinite() }?.toInt() ?: 1000
                val h = state.size.height.value.takeIf { it.isFinite() }?.toInt() ?: 700
                setSize(w, h)
                setLocationRelativeTo(null)
                if (state.placement == androidx.compose.ui.window.WindowPlacement.Maximized) extendedState = java.awt.Frame.MAXIMIZED_BOTH
            }
        },
        dispose = { it.dispose() },
        update = { if (it.title != title) it.title = title },
    )
}
