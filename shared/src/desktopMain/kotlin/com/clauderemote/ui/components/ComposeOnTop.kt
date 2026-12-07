package com.clauderemote.ui.components

import com.clauderemote.util.FileLogger

/**
 * Native Wayland: while something Compose draws covers the terminal ([covered]), a repaint of any Swing component
 * inside [root] (the terminal in its SwingPanel) repaints that region of [root] instead, so the Compose layer is
 * painted again above it.
 *
 * Why: in this mode Compose draws through Swing `Graphics`, as a child of the `ComposePanel` placed above the
 * SwingPanel's component (interop blending), and its menus, dialogs and the session drawer are drawn on that layer.
 * The `ComposePanel` (a `JLayeredPane` whose children carry no layer) reports optimized drawing, so Swing painted a
 * terminal repaint on the terminal alone, over whatever Compose had drawn there: with output flowing (≤ 30 frames a
 * second) a menu showed for one frame and was gone (v1.0.588–591, reproduced in a nested Weston, 2026-12-05).
 * Painting from [root] paints its children bottom-up, the terminal first and the Compose layer last.
 *
 * Only while covered: each such paint renders the whole Compose scene again (skiko `SkiaSwingLayer.paint`), which
 * in the nested Weston took the app from 16 % to 27 % of a core while the terminal scrolled.
 *
 * `RepaintManager()` turns per-window buffer strategies off; WLToolkit (JBR 25.0.5.1) does not use them either
 * (`useBufferPerWindow()` is false), so painting is unchanged. [covered] may run off the EDT (a `repaint()` from any
 * thread): a stale answer costs at most one frame.
 */
class ComposeOnTopRepaintManager(
    private val root: javax.swing.JComponent,
    private val covered: () -> Boolean,
) : javax.swing.RepaintManager() {
    override fun addDirtyRegion(c: javax.swing.JComponent, x: Int, y: Int, w: Int, h: Int) {
        // Compose repaints the root after every interop update (SwingInteropContainer.executeScheduledUpdates): the
        // moment a recreated terminal panel may have landed above the Compose layer.
        if (c === root && javax.swing.SwingUtilities.isEventDispatchThread()) {
            bringComposeToFront(root)?.let { from ->
                FileLogger.log("Desktop", "native Wayland: the terminal was above the Compose layer (Compose at index $from) — Compose brought to the front")
                root.repaint()
            }
        }
        val r = redirect(root, c, x, y, w, h, covered)
        if (r != null) super.addDirtyRegion(root, r.x, r.y, r.width, r.height) else super.addDirtyRegion(c, x, y, w, h)
    }

    companion object {
        /** Compose's own focus helper in the panel; never drawn, so its place in the z-order does not matter. */
        internal const val INVISIBLE_COMPONENT = "androidx.compose.ui.scene.ComposeSceneMediator\$InvisibleComponent"

        /**
         * Puts Compose's canvas ([isCompose]) in front of every other child of [root] (Compose's invisible focus
         * helper aside) and returns its old index; null when it already is in front, or [root] holds none.
         *
         * Why: Compose 1.7.3 places an interop view (the terminal's SwingPanel) with an index computed from a child
         * count that does not yet include the view's own pending insert, so a SwingPanel created again (Raw → Chat →
         * Raw, back from Settings) lands one place too high, in front of the canvas. With interop blending the
         * canvas must be in front: from then on the terminal covered every menu, dialog and the session drawer —
         * only the parts outside the terminal darkened, and a right-click reached the terminal (reproduced in a
         * nested Weston, v1.0.594). Moving a lightweight child within its own container keeps its peer (no
         * removeNotify), as Compose's own `changeInteropViewIndex` does. EDT only.
         */
        internal fun bringComposeToFront(
            root: java.awt.Container,
            isCompose: (java.awt.Component) -> Boolean = { it is org.jetbrains.skiko.swing.SkiaSwingLayer },
        ): Int? {
            val children = root.components
            val at = children.indexOfFirst(isCompose)
            if (at <= 0) return null
            if ((0 until at).all { children[it].javaClass.name == INVISIBLE_COMPONENT }) return null
            root.setComponentZOrder(children[at], 0)
            return at
        }

        /** [c]'s dirty rectangle in [root]'s coordinates when it is painted from [root]; null to keep it on [c]. */
        internal fun redirect(
            root: javax.swing.JComponent,
            c: javax.swing.JComponent,
            x: Int, y: Int, w: Int, h: Int,
            covered: () -> Boolean,
        ): java.awt.Rectangle? {
            if (c === root || w <= 0 || h <= 0 || !javax.swing.SwingUtilities.isDescendingFrom(c, root)) return null
            if (!covered()) return null
            // Clamped to c first: markCompletelyDirty passes Int.MAX_VALUE, which would overflow once offset.
            val r = java.awt.Rectangle(x, y, w, h).intersection(java.awt.Rectangle(0, 0, c.width, c.height))
            if (r.isEmpty) return null
            val p = javax.swing.SwingUtilities.convertPoint(c, r.x, r.y, root)
            return java.awt.Rectangle(p.x, p.y, r.width, r.height)
        }
    }
}

/**
 * Whether a Compose dialog, popup or dropdown menu is open in [panel]: the size of its scene's layer list
 * (`ComposePanel._composeContainer.mediator.scene$delegate.layers`, Compose 1.7.3 internals, read by reflection; no
 * public API; a scene that does not exist yet is not created here). If that path is gone (a Compose upgrade), every
 * moment counts as covered: menus stay correct and only the CPU saving is lost; the log says so once.
 */
class ComposeLayerProbe(private val panel: androidx.compose.ui.awt.ComposePanel) {
    internal class Path(
        val container: java.lang.reflect.Field,
        val mediator: java.lang.reflect.Field,
        val scene: java.lang.reflect.Field,
        val layersOf: (Any) -> java.lang.reflect.Field,
    )

    private val path: Path? = resolve()

    @Volatile private var broken = path == null

    companion object {
        /** The reflective path into Compose, or null when this Compose version no longer has it. */
        internal fun resolve(): Path? = runCatching {
            val container = androidx.compose.ui.awt.ComposePanel::class.java.getDeclaredField("_composeContainer")
                .apply { isAccessible = true }
            val mediator = Class.forName("androidx.compose.ui.scene.ComposeContainer").getDeclaredField("mediator")
                .apply { isAccessible = true }
            val scene = Class.forName("androidx.compose.ui.scene.ComposeSceneMediator")
                .getDeclaredField("scene\$delegate")
                .apply { isAccessible = true }
            val fields = java.util.concurrent.ConcurrentHashMap<Class<*>, java.lang.reflect.Field>()
            Path(container, mediator, scene) { s ->
                fields.getOrPut(s.javaClass) { s.javaClass.getDeclaredField("layers").apply { isAccessible = true } }
            }
        }.onFailure { logFallback(it) }.getOrNull()

        private fun logFallback(t: Throwable) = FileLogger.log(
            "Desktop",
            "native Wayland: Compose layers not readable (${t.javaClass.simpleName}: ${t.message}) — the terminal " +
                "repaints under Compose all the time",
        )
    }

    fun anyOpen(): Boolean {
        val p = path
        if (broken || p == null) return true
        return try {
            val container = p.container.get(panel) ?: return false  // not shown yet
            val lazyScene = p.scene.get(p.mediator.get(container)) as Lazy<*>
            if (!lazyScene.isInitialized()) return false
            val scene = lazyScene.value ?: return false
            // Read off the EDT too: a stale size costs at most one frame.
            (p.layersOf(scene).get(scene) as List<*>).isNotEmpty()
        } catch (t: Throwable) {
            broken = true
            logFallback(t)
            true
        }
    }
}
