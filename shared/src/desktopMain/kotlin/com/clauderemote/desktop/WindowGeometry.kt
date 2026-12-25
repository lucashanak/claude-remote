package com.clauderemote.desktop

import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.unit.dp
import com.clauderemote.storage.KeyValueStore
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapNotNull
import java.awt.GraphicsEnvironment
import java.awt.Rectangle

/** The main window as the user left it: its size and place when not maximized, in dp; no place = centred by the system. */
internal data class WindowGeometry(
    val width: Int = 1000,
    val height: Int = 700,
    val x: Int? = null,
    val y: Int? = null,
    val maximized: Boolean = false,
) {
    fun encode(): String = "$width,$height,${x ?: ""},${y ?: ""},$maximized"

    companion object {
        /** Null for anything [encode] did not write. */
        fun decode(raw: String?): WindowGeometry? {
            val p = raw?.split(',')?.takeIf { it.size == 5 } ?: return null
            val w = p[0].toIntOrNull()?.takeIf { it in 1..MAX_SIDE } ?: return null
            val h = p[1].toIntOrNull()?.takeIf { it in 1..MAX_SIDE } ?: return null
            val x = p[2].toIntOrNull()?.takeIf { it in -MAX_PLACE..MAX_PLACE }
            val y = p[3].toIntOrNull()?.takeIf { it in -MAX_PLACE..MAX_PLACE }
            return WindowGeometry(w, h, x.takeIf { y != null }, y.takeIf { x != null }, p[4].toBooleanStrictOrNull() ?: return null)
        }

        private const val MAX_SIDE = 20_000
        private const val MAX_PLACE = 100_000

        /**
         * What a start may use of [saved] on [screens]: a place only where at least 100 × 50 of the window is on a screen
         * (the monitor may be gone), a size no larger than that screen and no smaller than 400 × 300.
         */
        fun restore(saved: String?, screens: List<Rectangle>): WindowGeometry {
            val g = decode(saved) ?: return WindowGeometry()
            val home = if (g.x == null || g.y == null) null else screens
                .map { it to it.intersection(Rectangle(g.x, g.y, g.width, g.height)) }
                .filter { (_, shared) -> shared.width >= 100 && shared.height >= 50 }
                .maxByOrNull { (_, shared) -> shared.width.toLong() * shared.height }?.first
            val limit = home ?: screens.firstOrNull()
            return g.copy(
                width = g.width.coerceIn(400, maxOf(400, limit?.width ?: MAX_SIDE)),
                height = g.height.coerceIn(300, maxOf(300, limit?.height ?: MAX_SIDE)),
                x = g.x.takeIf { home != null },
                y = g.y.takeIf { home != null },
            )
        }
    }

    /** What to remember now; null = nothing. Maximized keeps the size to come back to. */
    fun next(minimized: Boolean, placement: WindowPlacement, size: Pair<Int, Int>?, place: Pair<Int, Int>?): WindowGeometry? = when {
        minimized || placement == WindowPlacement.Fullscreen -> null
        placement == WindowPlacement.Maximized -> copy(maximized = true)
        size == null -> null
        else -> WindowGeometry(size.first, size.second, place?.first, place?.second)
    }
}

/** Keeps the main window's [state] in [prefs]. [places]: whether the window system tells and takes a place (Wayland does not). */
class WindowMemory(private val prefs: KeyValueStore, private val places: Boolean) {
    private var known = WindowGeometry.restore(prefs.getString(KEY, ""), screens()).let { if (places) it else it.copy(x = null, y = null) }

    fun startState(): WindowState = WindowState(
        placement = if (known.maximized) WindowPlacement.Maximized else WindowPlacement.Floating,
        position = known.x?.let { x -> WindowPosition(x.dp, known.y!!.dp) } ?: WindowPosition.PlatformDefault,
        width = known.width.dp,
        height = known.height.dp,
    )

    @OptIn(FlowPreview::class)
    suspend fun follow(state: WindowState) {
        androidx.compose.runtime.snapshotFlow {
            val size = state.size.takeIf { it.width.value.isFinite() && it.height.value.isFinite() }
            val at = state.position.takeIf { places && it.isSpecified }
            Now(
                state.isMinimized, state.placement,
                size?.let { it.width.value.toInt() to it.height.value.toInt() },
                at?.let { it.x.value.toInt() to it.y.value.toInt() },
            )
        }.debounce(500).mapNotNull { known.next(it.minimized, it.placement, it.size, it.place) }.distinctUntilChanged().collect {
            if (it != known) prefs.putString(KEY, it.encode())
            known = it
        }
    }

    private data class Now(val minimized: Boolean, val placement: WindowPlacement, val size: Pair<Int, Int>?, val place: Pair<Int, Int>?)

    private companion object {
        const val KEY = "window_geometry"

        fun screens(): List<Rectangle> = runCatching {
            GraphicsEnvironment.getLocalGraphicsEnvironment().let { env ->
                listOf(env.defaultScreenDevice) + env.screenDevices.filter { it != env.defaultScreenDevice }
            }.map { it.defaultConfiguration.bounds }
        }.getOrDefault(emptyList())
    }
}
