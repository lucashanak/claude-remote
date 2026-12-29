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
    private val isCompose: (java.awt.Component) -> Boolean = { it is org.jetbrains.skiko.swing.SkiaSwingLayer },
    private val covered: () -> Boolean,
) : javax.swing.RepaintManager() {
    override fun addDirtyRegion(c: javax.swing.JComponent, x: Int, y: Int, w: Int, h: Int) {
        // Compose repaints the root after every interop update (SwingInteropContainer.executeScheduledUpdates): the
        // moment a newly inserted terminal panel may have landed in front of the Compose canvas. That can be in the
        // middle of the root's paintChildren (Compose runs its updates from its own paint): the canvas may then render
        // twice in that pass; deferring the reorder instead would show the terminal over a menu for a frame.
        if (c === root && javax.swing.SwingUtilities.isEventDispatchThread()) {
            bringComposeToFront(root, isCompose)?.let { from ->
                // the log writes a file: not inside a paint that holds the tree lock
                javax.swing.SwingUtilities.invokeLater {
                    FileLogger.log("Desktop", "native Wayland: the terminal was in front of the Compose canvas (canvas at index $from) — canvas brought to the front")
                }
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
         * count that does not yet include the view's own pending insert, so every newly inserted SwingPanel lands one
         * place too high, in front of the canvas. At startup a second placement usually corrects it (this still logs
         * once per run); after Raw → Chat → Raw or back from Settings nothing did. With interop blending the canvas
         * must be in front: from then on the terminal covered every menu, dialog and the session drawer — only the
         * parts outside the terminal darkened, and a right-click reached the terminal (reproduced in a nested
         * Weston, v1.0.594). Only children of the canvas's own JLayeredPane layer count (a popup layer above stays
         * above). Moving a lightweight child within its own container keeps its peer (no removeNotify), as Compose's
         * own `changeInteropViewIndex` does. EDT only.
         */
        internal fun bringComposeToFront(
            root: java.awt.Container,
            isCompose: (java.awt.Component) -> Boolean = { it is org.jetbrains.skiko.swing.SkiaSwingLayer },
        ): Int? {
            val n = root.componentCount
            val at = (0 until n).firstOrNull { isCompose(root.getComponent(it)) } ?: return null
            if (at == 0) return null
            val canvas = root.getComponent(at)
            val layered = root as? javax.swing.JLayeredPane
            fun layerOf(c: java.awt.Component) = layered?.getLayer(c) ?: 0
            val inFront = (0 until at).map(root::getComponent)
                .filter { layerOf(it) == layerOf(canvas) && it.javaClass.name != INVISIBLE_COMPONENT }
            if (inFront.isEmpty()) return null
            if (layered != null) layered.setPosition(canvas, 0) else root.setComponentZOrder(canvas, 0)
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
class ComposeLayerProbe(private val panel: javax.swing.JComponent) {
    internal class Path(
        val container: java.lang.reflect.Field,
        val mediator: java.lang.reflect.Field,
        val scene: java.lang.reflect.Field,
        val layersOf: (Any) -> java.lang.reflect.Field,
    )

    private val path: Path? = resolve(panel.javaClass)

    @Volatile private var broken = path == null

    companion object {
        /** The reflective path into Compose, or null when this Compose version no longer has it. */
        internal fun resolve(host: Class<*> = androidx.compose.ui.awt.ComposePanel::class.java): Path? = runCatching {
            val container = host.getDeclaredField("_composeContainer")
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

        /** The probe of a window's own Compose panel (a `ComposeWindow`'s or an embedded `ComposePanel`); null without one. */
        fun of(window: java.awt.Container): ComposeLayerProbe? = window.components.firstNotNullOfOrNull { c ->
            if (c is javax.swing.JComponent && c.javaClass.declaredFields.any { it.name == "_composeContainer" }) ComposeLayerProbe(c)
            else (c as? java.awt.Container)?.let(::of)
        }

        private fun logFallback(t: Throwable) = FileLogger.log(
            "Desktop",
            "Compose layers not readable (${t.javaClass.simpleName}: ${t.message}) — open menus are not recognized",
        )
    }

    fun anyOpen(): Boolean = layers()?.isNotEmpty() ?: true

    /** A layer that takes the keys (a menu, a dialog; not a tooltip); null when the layers are not readable. */
    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    fun focusableOpen(): Boolean? = layers()?.any { (it as? androidx.compose.ui.scene.ComposeSceneLayer)?.focusable == true }

    private fun layers(): List<*>? {
        val p = path
        if (broken || p == null) return null
        return try {
            val container = p.container.get(panel) ?: return emptyList<Any>()  // not shown yet
            val lazyScene = p.scene.get(p.mediator.get(container)) as Lazy<*>
            if (!lazyScene.isInitialized()) return emptyList<Any>()
            val scene = lazyScene.value ?: return emptyList<Any>()
            // Read off the EDT too: a stale size costs at most one frame.
            p.layersOf(scene).get(scene) as List<*>
        } catch (t: Throwable) {
            broken = true
            logFallback(t)
            null
        }
    }
}
