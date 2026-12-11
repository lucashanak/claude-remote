package com.clauderemote.ui.terminal

import java.awt.Color
import java.awt.Composite
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsConfiguration
import java.awt.Image
import java.awt.Paint
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Shape
import java.awt.Stroke
import java.awt.font.FontRenderContext
import java.awt.font.GlyphVector
import java.awt.geom.AffineTransform
import java.awt.geom.Area
import java.awt.image.BufferedImage
import java.awt.image.BufferedImageOp
import java.awt.image.ImageObserver
import java.awt.image.RenderedImage
import java.awt.image.renderable.RenderableImage
import java.text.AttributedCharacterIterator

/**
 * A [Graphics2D] for one paint of the terminal that leaves out what cannot change a pixel of [area] (the paint's
 * clip, in the user space the wrapper was made in):
 *
 * - **ops wholly outside [area]** — a terminal frame where one row changed is drawn by jediterm 3.64 as the whole
 *   screen, one `drawChars` per character, each after its own `setClip`; Java2D clips the pixels but still encodes
 *   every glyph for the GPU (on the Mac's Metal pipeline ~25 ms a frame, 2026-12-11). Culled here, only the ops
 *   near the changed rows reach the delegate.
 * - **text that is only spaces** — no glyph, no pixel; jediterm still draws every blank cell as a glyph.
 * - **clip changes no op uses** — jediterm sets a clip per character; the delegate gets the clip only when
 *   something is drawn under it.
 *
 * The clip the caller sets is always intersected with [area], and `setClip(null)` returns to [area] (jediterm
 * clears its clip after every line, which on the plain Graphics would let it draw outside the repainted region).
 *
 * Culling is conservative: text is culled only when its baseline is far enough from [area] that no glyph of the
 * current font can reach it. Once the caller changes the transform, nothing is culled any more and every clip call
 * goes straight to the delegate (`setClip(null)` still to [area], in the new user space); no op in jediterm's paint
 * transforms. Not thread-safe, like any Graphics.
 */
class CullingGraphics2D private constructor(
    private val g: Graphics2D,
    private val area: Rectangle,
    private val owns: Boolean,
    /** The clip the caller set, in user space; null = none set (the delegate is clipped to [area]). */
    private var userClip: Shape?,
    private var transformed: Boolean,
    private val counters: Counters,
    /** The delegate's transform when the wrapper was made: the space [area] is in. */
    private val base: AffineTransform,
) : Graphics2D() {

    constructor(g: Graphics2D, area: Rectangle) : this(g, Rectangle(area), false, null, false, Counters(), g.transform) {
        g.clip(area)
    }

    /** What this paint left out (shared with the graphics [create] made). */
    class Counters {
        var culled = 0
        var blank = 0
        var drawn = 0
    }

    val stats: Counters get() = counters

    private var clipPending = false

    private fun applyClip() {
        if (!clipPending) return
        clipPending = false
        val c = userClip
        g.clip = area
        if (c != null) g.clip(c)
    }

    /** True (and counted) when a box in user space cannot touch [area]. */
    private fun outside(x: Double, y: Double, w: Double, h: Double, pad: Double): Boolean {
        if (transformed) return false
        val x0 = minOf(x, x + w) - pad
        val x1 = maxOf(x, x + w) + pad
        val y0 = minOf(y, y + h) - pad
        val y1 = maxOf(y, y + h) + pad
        val out = x1 < area.x || x0 > area.x + area.width || y1 < area.y || y0 > area.y + area.height
        if (out) counters.culled++
        return out
    }

    private fun outside(x: Int, y: Int, w: Int, h: Int): Boolean =
        outside(x.toDouble(), y.toDouble(), w.toDouble(), h.toDouble(), STROKE_PAD)

    private fun outside(s: Shape): Boolean {
        if (transformed) return false
        val b = s.bounds2D
        return outside(b.x, b.y, b.width, b.height, STROKE_PAD + strokePad())
    }

    private fun strokePad(): Double = (g.stroke as? java.awt.BasicStroke)?.lineWidth?.toDouble() ?: STROKE_PAD

    /**
     * Text drawn at baseline ([x], [y]): culled when no glyph of the current font can reach [area]. A glyph rises at
     * most ~1.2 sizes above its baseline and falls ~0.5 below (fallbacks such as emoji and CJK included); the margins
     * here are 2 and 1.2 sizes. Horizontally only text that starts right of [area] is culled.
     */
    private fun textOutside(x: Double, y: Double): Boolean {
        if (transformed) return false
        val size = g.font?.size2D?.toDouble() ?: 12.0
        val up = size * 2.0 + 2
        val down = size * 1.2 + 2
        val out = y + down < area.y || y - up > area.y + area.height || x - size * 2 > area.x + area.width
        if (out) counters.culled++
        return out
    }

    private fun blank(chars: CharArray, offset: Int, length: Int): Boolean {
        for (i in offset until offset + length) if (chars[i] != ' ') return false
        counters.blank++
        return true
    }

    private fun blank(s: String): Boolean {
        for (ch in s) if (ch != ' ') return false
        counters.blank++
        return true
    }

    private inline fun draw(block: () -> Unit) {
        applyClip()
        counters.drawn++
        block()
    }

    // ---- text ----

    override fun drawChars(data: CharArray, offset: Int, length: Int, x: Int, y: Int) {
        if (length <= 0 || blank(data, offset, length) || textOutside(x.toDouble(), y.toDouble())) return
        draw { g.drawChars(data, offset, length, x, y) }
    }

    override fun drawBytes(data: ByteArray, offset: Int, length: Int, x: Int, y: Int) {
        if (length <= 0 || textOutside(x.toDouble(), y.toDouble())) return
        draw { g.drawBytes(data, offset, length, x, y) }
    }

    override fun drawString(str: String, x: Int, y: Int) {
        if (blank(str) || textOutside(x.toDouble(), y.toDouble())) return
        draw { g.drawString(str, x, y) }
    }

    override fun drawString(str: String, x: Float, y: Float) {
        if (blank(str) || textOutside(x.toDouble(), y.toDouble())) return
        draw { g.drawString(str, x, y) }
    }

    override fun drawString(iterator: AttributedCharacterIterator, x: Int, y: Int) {
        if (textOutside(x.toDouble(), y.toDouble())) return
        draw { g.drawString(iterator, x, y) }
    }

    override fun drawString(iterator: AttributedCharacterIterator, x: Float, y: Float) {
        if (textOutside(x.toDouble(), y.toDouble())) return
        draw { g.drawString(iterator, x, y) }
    }

    override fun drawGlyphVector(gv: GlyphVector, x: Float, y: Float) {
        if (textOutside(x.toDouble(), y.toDouble())) return
        draw { g.drawGlyphVector(gv, x, y) }
    }

    // ---- shapes ----

    override fun drawLine(x1: Int, y1: Int, x2: Int, y2: Int) {
        if (outside(x1, y1, x2 - x1, y2 - y1)) return
        draw { g.drawLine(x1, y1, x2, y2) }
    }

    override fun fillRect(x: Int, y: Int, width: Int, height: Int) {
        if (outside(x, y, width, height)) return
        draw { g.fillRect(x, y, width, height) }
    }

    override fun drawRect(x: Int, y: Int, width: Int, height: Int) {
        if (outside(x, y, width, height)) return
        draw { g.drawRect(x, y, width, height) }
    }

    override fun clearRect(x: Int, y: Int, width: Int, height: Int) {
        if (outside(x, y, width, height)) return
        draw { g.clearRect(x, y, width, height) }
    }

    override fun drawRoundRect(x: Int, y: Int, width: Int, height: Int, arcWidth: Int, arcHeight: Int) {
        if (outside(x, y, width, height)) return
        draw { g.drawRoundRect(x, y, width, height, arcWidth, arcHeight) }
    }

    override fun fillRoundRect(x: Int, y: Int, width: Int, height: Int, arcWidth: Int, arcHeight: Int) {
        if (outside(x, y, width, height)) return
        draw { g.fillRoundRect(x, y, width, height, arcWidth, arcHeight) }
    }

    override fun drawOval(x: Int, y: Int, width: Int, height: Int) {
        if (outside(x, y, width, height)) return
        draw { g.drawOval(x, y, width, height) }
    }

    override fun fillOval(x: Int, y: Int, width: Int, height: Int) {
        if (outside(x, y, width, height)) return
        draw { g.fillOval(x, y, width, height) }
    }

    override fun drawArc(x: Int, y: Int, width: Int, height: Int, startAngle: Int, arcAngle: Int) {
        if (outside(x, y, width, height)) return
        draw { g.drawArc(x, y, width, height, startAngle, arcAngle) }
    }

    override fun fillArc(x: Int, y: Int, width: Int, height: Int, startAngle: Int, arcAngle: Int) {
        if (outside(x, y, width, height)) return
        draw { g.fillArc(x, y, width, height, startAngle, arcAngle) }
    }

    override fun drawPolyline(xPoints: IntArray, yPoints: IntArray, nPoints: Int) =
        draw { g.drawPolyline(xPoints, yPoints, nPoints) }

    override fun drawPolygon(xPoints: IntArray, yPoints: IntArray, nPoints: Int) =
        draw { g.drawPolygon(xPoints, yPoints, nPoints) }

    override fun fillPolygon(xPoints: IntArray, yPoints: IntArray, nPoints: Int) =
        draw { g.fillPolygon(xPoints, yPoints, nPoints) }

    override fun draw(s: Shape) {
        if (outside(s)) return
        draw { g.draw(s) }
    }

    override fun fill(s: Shape) {
        if (outside(s)) return
        draw { g.fill(s) }
    }

    override fun copyArea(x: Int, y: Int, width: Int, height: Int, dx: Int, dy: Int) =
        draw { g.copyArea(x, y, width, height, dx, dy) }

    // ---- images (never culled: jediterm's paint draws none) ----

    override fun drawImage(img: Image?, xform: AffineTransform?, obs: ImageObserver?): Boolean {
        applyClip(); counters.drawn++
        return g.drawImage(img, xform, obs)
    }

    override fun drawImage(img: BufferedImage?, op: BufferedImageOp?, x: Int, y: Int) =
        draw { g.drawImage(img, op, x, y) }

    override fun drawRenderedImage(img: RenderedImage?, xform: AffineTransform?) =
        draw { g.drawRenderedImage(img, xform) }

    override fun drawRenderableImage(img: RenderableImage?, xform: AffineTransform?) =
        draw { g.drawRenderableImage(img, xform) }

    override fun drawImage(img: Image?, x: Int, y: Int, observer: ImageObserver?): Boolean {
        applyClip(); counters.drawn++
        return g.drawImage(img, x, y, observer)
    }

    override fun drawImage(img: Image?, x: Int, y: Int, width: Int, height: Int, observer: ImageObserver?): Boolean {
        applyClip(); counters.drawn++
        return g.drawImage(img, x, y, width, height, observer)
    }

    override fun drawImage(img: Image?, x: Int, y: Int, bgcolor: Color?, observer: ImageObserver?): Boolean {
        applyClip(); counters.drawn++
        return g.drawImage(img, x, y, bgcolor, observer)
    }

    override fun drawImage(
        img: Image?, x: Int, y: Int, width: Int, height: Int, bgcolor: Color?, observer: ImageObserver?,
    ): Boolean {
        applyClip(); counters.drawn++
        return g.drawImage(img, x, y, width, height, bgcolor, observer)
    }

    override fun drawImage(
        img: Image?, dx1: Int, dy1: Int, dx2: Int, dy2: Int, sx1: Int, sy1: Int, sx2: Int, sy2: Int,
        observer: ImageObserver?,
    ): Boolean {
        applyClip(); counters.drawn++
        return g.drawImage(img, dx1, dy1, dx2, dy2, sx1, sy1, sx2, sy2, observer)
    }

    override fun drawImage(
        img: Image?, dx1: Int, dy1: Int, dx2: Int, dy2: Int, sx1: Int, sy1: Int, sx2: Int, sy2: Int,
        bgcolor: Color?, observer: ImageObserver?,
    ): Boolean {
        applyClip(); counters.drawn++
        return g.drawImage(img, dx1, dy1, dx2, dy2, sx1, sy1, sx2, sy2, bgcolor, observer)
    }

    // ---- clip ----

    /** [area] in the delegate's current user space. */
    private fun areaNow(): Shape = runCatching {
        g.transform.createInverse().createTransformedShape(base.createTransformedShape(area))
    }.getOrElse { Rectangle(area) }

    override fun getClip(): Shape? {
        if (transformed) return g.clip
        val c = userClip ?: return Rectangle(area)
        return Area(area).apply { intersect(Area(c)) }
    }

    override fun getClipBounds(): Rectangle? = clip?.bounds

    override fun setClip(clip: Shape?) {
        if (transformed) {
            g.clip = clip ?: areaNow()
            return
        }
        userClip = when (clip) {
            null -> null
            is Rectangle -> Rectangle(clip)
            else -> Area(clip)
        }
        clipPending = true
    }

    override fun setClip(x: Int, y: Int, width: Int, height: Int) = setClip(Rectangle(x, y, width, height))

    override fun clip(s: Shape?) {
        if (s == null) { setClip(null); return }
        if (transformed) { g.clip(s); return }
        val current = userClip
        userClip = when {
            current == null -> if (s is Rectangle) Rectangle(s) else Area(s)
            current is Rectangle && s is Rectangle -> current.intersection(s)
            else -> Area(current).apply { intersect(Area(s)) }
        }
        clipPending = true
    }

    override fun clipRect(x: Int, y: Int, width: Int, height: Int) = clip(Rectangle(x, y, width, height))

    override fun hit(rect: Rectangle, s: Shape, onStroke: Boolean): Boolean { applyClip(); return g.hit(rect, s, onStroke) }

    // ---- transform: from here on the wrapper only passes through ----

    private fun leaveUserSpace() {
        if (transformed) return
        applyClip()
        transformed = true
        userClip = null
    }

    override fun translate(x: Int, y: Int) { leaveUserSpace(); g.translate(x, y) }
    override fun translate(tx: Double, ty: Double) { leaveUserSpace(); g.translate(tx, ty) }
    override fun rotate(theta: Double) { leaveUserSpace(); g.rotate(theta) }
    override fun rotate(theta: Double, x: Double, y: Double) { leaveUserSpace(); g.rotate(theta, x, y) }
    override fun scale(sx: Double, sy: Double) { leaveUserSpace(); g.scale(sx, sy) }
    override fun shear(shx: Double, shy: Double) { leaveUserSpace(); g.shear(shx, shy) }
    override fun transform(tx: AffineTransform?) { leaveUserSpace(); g.transform(tx) }
    override fun setTransform(tx: AffineTransform?) { leaveUserSpace(); g.transform = tx }
    override fun getTransform(): AffineTransform = g.transform

    // ---- state: passed through ----

    override fun create(): Graphics {
        applyClip()
        return CullingGraphics2D(g.create() as Graphics2D, area, true, if (transformed) null else userClip, transformed, counters, base)
    }

    override fun dispose() { if (owns) g.dispose() }

    override fun getColor(): Color? = g.color
    override fun setColor(c: Color?) { g.color = c }
    override fun setPaintMode() = g.setPaintMode()
    override fun setXORMode(c1: Color?) = g.setXORMode(c1)
    override fun getFont(): Font? = g.font
    override fun setFont(font: Font?) { g.font = font }
    override fun getFontMetrics(f: Font?): FontMetrics = g.getFontMetrics(f)
    override fun getDeviceConfiguration(): GraphicsConfiguration? = g.deviceConfiguration
    override fun setComposite(comp: Composite?) { g.composite = comp }
    override fun getComposite(): Composite? = g.composite
    override fun setPaint(paint: Paint?) { g.paint = paint }
    override fun getPaint(): Paint? = g.paint
    override fun setStroke(s: Stroke?) { g.stroke = s }
    override fun getStroke(): Stroke? = g.stroke
    override fun setRenderingHint(hintKey: RenderingHints.Key?, hintValue: Any?) = g.setRenderingHint(hintKey, hintValue)
    override fun getRenderingHint(hintKey: RenderingHints.Key?): Any? = g.getRenderingHint(hintKey)
    override fun setRenderingHints(hints: MutableMap<*, *>?) = g.setRenderingHints(hints)
    override fun addRenderingHints(hints: MutableMap<*, *>?) = g.addRenderingHints(hints)
    override fun getRenderingHints(): RenderingHints = g.renderingHints
    override fun setBackground(color: Color?) { g.background = color }
    override fun getBackground(): Color? = g.background
    override fun getFontRenderContext(): FontRenderContext = g.fontRenderContext

    private companion object {
        /** Antialiased edges and a stroke reach a pixel past the box. */
        const val STROKE_PAD = 2.0
    }
}
