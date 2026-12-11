package com.clauderemote.ui.terminal

import com.jediterm.terminal.HyperlinkStyle
import com.jediterm.terminal.StyledTextConsumer
import com.jediterm.terminal.TextStyle
import com.jediterm.terminal.model.CharBuffer
import com.jediterm.terminal.model.StyleState
import com.jediterm.terminal.model.TerminalTextBuffer
import com.jediterm.terminal.ui.TerminalPanel
import com.jediterm.terminal.ui.settings.SettingsProvider
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.event.FocusEvent
import java.awt.event.InputMethodEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import javax.swing.SwingUtilities

/**
 * A jediterm 3.64 [TerminalPanel] that repaints only the rows that changed.
 *
 * jediterm repaints the whole component on every tick of its repaint timer that saw any change, and draws every cell
 * of every row one glyph at a time. While Claude works, its spinner changes one row a few times a second, and the Mac
 * spent ~25 ms of GPU-driver CPU on each of those full frames (2026-12-11).
 *
 * How:
 * - [repaint] of the whole panel (the timer's tick) hashes each visible row (text and styles, as the paint reads
 *   them) and compares the hashes with what each row showed at its last paint. Only the band from the first to the
 *   last changed row — plus the row under it (a glyph may hang into it), and the cursor's rows — is handed to Swing.
 * - [paintComponent] draws through [CullingGraphics2D], so jediterm's full-screen loop reaches the GPU only for ops
 *   that touch the clip; in the same lock hold it records the hashes of the rows it painted.
 *
 * It falls back to a full repaint whenever the rows alone cannot tell: the first paint, a size, font, colour, focus or
 * scroll change, a selection or find result on screen now or at the last paint, blinking text, the user's own input in
 * the last [INPUT_QUIET_MS] (hover highlights, typing echo), more than half the rows changed, at least every
 * [FULL_EVERY_MS] while frames come, and once [IDLE_FULL_MS] after the last partial frame, so whatever the rows
 * missed never outlasts the output that caused it. `-Dclauderemote.partialRepaint=false` (or [partialRepaintEnabled])
 * turns all of it off.
 *
 * Known limit: a glyph that hangs more than one row down (stacked combining marks) may leave pixels in the second
 * row under it until the next full frame.
 */
open class PartialRepaintTerminalPanel(
    settingsProvider: SettingsProvider,
    textBuffer: TerminalTextBuffer,
    styleState: StyleState,
) : TerminalPanel(settingsProvider, textBuffer, styleState) {

    // jediterm's constructor runs before these are set: every field below is null/0/false until it returned, and
    // every override treats that as "not ready" (a plain jediterm repaint).
    private val settings: SettingsProvider? = settingsProvider
    private val buffer: TerminalTextBuffer? = textBuffer
    private val ready: Boolean = true

    @Volatile private var enabled: Boolean = System.getProperty("clauderemote.partialRepaint") != "false"

    /** Off: jediterm's own full repaints. Switching it on again starts from a full frame. */
    var partialRepaintEnabled: Boolean
        get() = enabled
        set(value) {
            if (value && !enabled) forgetScreen()
            enabled = value
        }

    /** What each visible row showed at its last paint (row hash); null = unknown, the next frame paints everything. */
    private var shown: LongArray? = null
    private var shownGlobal: Long = 0
    /** A selection or find result was drawn at the last paint: the frame that takes it away must be full. */
    private var overlayShown = false
    /** Rows a cursor may still be drawn on. */
    private var cursorRowsShown: MutableSet<Int> = HashSet()
    private var hadFull = false
    private var lastFullNs: Long = 0
    @Volatile private var hadInput = false
    @Volatile private var lastInputNs: Long = 0
    /** Bumped by every [setCursor]: a move during a paint leaves both rows in doubt. */
    @Volatile private var cursorMoves: Int = 0
    /** Set by the idle timer: the next whole-panel repaint is a full one. */
    private var fullRequested = false
    private var idleTimer: javax.swing.Timer? = null

    /** Monotonic nanoseconds; tests move it. */
    internal var clock: () -> Long = System::nanoTime

    /** After the last partial frame, a full one this much later (tests shorten it). */
    internal var idleFullMs: Long = IDLE_FULL_MS

    /** What the culling graphics of the last paint left out (tests). */
    internal var lastPaintStats: CullingGraphics2D.Counters? = null

    /** A paint was recorded: [full], or a band that left [rows] whole rows current; [rows] < 0: it was not usable. */
    protected open fun onFramePainted(full: Boolean, rows: Int) {}

    /** A repaint of the whole panel found nothing changed and asked Swing for nothing (EDT). */
    protected open fun onFrameSkipped() {}

    private fun forgetScreen() {
        shown = null
        cursorRowsShown.clear()
    }

    // ---- what the user does: rows alone cannot tell what changed on screen ----

    private fun touched() {
        lastInputNs = clock()
        hadInput = true
    }

    override fun processMouseEvent(e: MouseEvent) { touched(); super.processMouseEvent(e) }
    override fun processMouseMotionEvent(e: MouseEvent) { touched(); super.processMouseMotionEvent(e) }
    override fun processMouseWheelEvent(e: MouseWheelEvent) { touched(); super.processMouseWheelEvent(e) }
    override fun processKeyEvent(e: KeyEvent) { touched(); super.processKeyEvent(e) }
    override fun processFocusEvent(e: FocusEvent) { touched(); super.processFocusEvent(e) }
    override fun processInputMethodEvent(e: InputMethodEvent) { touched(); super.processInputMethodEvent(e) }

    override fun setCursor(x: Int, y: Int) {
        cursorMoves++
        super.setCursor(x, y)
    }

    // ---- planning a frame ----

    override fun repaint(tm: Long, x: Int, y: Int, width: Int, height: Int) {
        val whole = x <= 0 && y <= 0 && width >= this.width && height >= this.height
        val band = if (whole && ready) planFrame() else null
        when {
            band == null -> super.repaint(tm, x, y, width, height)
            band.isEmpty -> onFrameSkipped()
            else -> super.repaint(tm, band.x, band.y, band.width, band.height)
        }
    }

    /** The band to repaint; null = everything, an empty rectangle = nothing changed. EDT only. */
    internal fun planFrame(): Rectangle? {
        if (!enabled || !supported || !SwingUtilities.isEventDispatchThread()) return null
        if (fullRequested) return null
        val now = clock()
        if (hadInput && now - lastInputNs < INPUT_QUIET_MS * 1_000_000) return null
        if (!hadFull || now - lastFullNs > FULL_EVERY_MS * 1_000_000) return null
        if (overlayShown || selection != null || findResult != null) return null
        val prev = shown ?: return null
        val geo = geometry() ?: return null
        if (prev.size != geo.rows || shownGlobal != globalKey(geo)) return null
        val buf = buffer ?: return null
        val cur = buf.locked { hashRows(geo) } ?: return null
        var first = -1
        var last = -1
        fun mark(r: Int) {
            if (r !in 0 until geo.rows) return
            if (first < 0 || r < first) first = r
            if (r > last) last = r
        }
        for (r in 0 until geo.rows) if (cur[r] != prev[r]) mark(r)
        if (first >= 0 && last - first + 1 > geo.rows / 2) return null
        mark(cursorRow(geo))
        for (r in cursorRowsShown) mark(r)
        if (first < 0) return Rectangle()
        // A glyph of the last row may hang into the row under it (its old pixels too); a stroke on a row's top edge
        // (the unfocused cursor's frame) reaches half a pixel into the row above: on a 2x screen, its last pixel row.
        last = minOf(last + 1, geo.rows - 1)
        val top = maxOf(0, first * geo.charH - 1)
        return Rectangle(0, top, width, (last + 1) * geo.charH - top)
    }

    // ---- painting ----

    /** jediterm's own paint, recording nothing (tests: what a full paint looks like now). */
    internal fun paintUnrecorded(g: Graphics) = super.paintComponent(g)

    override fun paintComponent(g: Graphics) {
        val buf = buffer
        if (!ready || buf == null || !enabled || g !is Graphics2D || isPaintingForPrint) {
            super.paintComponent(g)
            return
        }
        val clip = g.clipBounds ?: Rectangle(0, 0, width, height)
        val full = clip.contains(Rectangle(0, 0, width, height))
        // A copy: Swing goes on painting with the Graphics it passed (border, children), unchanged by the wrapper.
        val own = g.create() as Graphics2D
        buf.lock()
        try {
            val geo = geometry()
            val rows = geo?.let { hashRows(it) }
            val overlay = selection != null || findResult != null
            val movesBefore = cursorMoves
            val cursorBefore = geo?.let { cursorRow(it) }
            val culling = CullingGraphics2D(own, clip)
            super.paintComponent(culling)
            lastPaintStats = culling.stats
            // jediterm's paint may scroll first (updateScrolling): then the hashes above are not what it drew.
            val after = geometry()
            val cursorAfter = after?.let { cursorRow(it) }
            val cursorMoved = cursorMoves != movesBefore || cursorAfter != cursorBefore
            record(if (after == geo) geo else null, rows, clip, full, overlay, cursorBefore, cursorAfter, cursorMoved)
        } finally {
            buf.unlock()
            own.dispose()
        }
    }

    private fun record(
        geo: Geometry?, rows: LongArray?, clip: Rectangle, full: Boolean, overlay: Boolean,
        cursorBefore: Int?, cursorAfter: Int?, cursorMoved: Boolean,
    ) {
        if (geo == null || rows == null) {
            forgetScreen()
            onFramePainted(full, -1)
            return
        }
        if (full) {
            shown = rows
            shownGlobal = globalKey(geo)
            overlayShown = overlay
            hadFull = true
            lastFullNs = clock()
            fullRequested = false
            idleTimer?.stop()
            cursorRowsShown = HashSet<Int>().apply {
                cursorAfter?.let { add(it) }
                if (cursorMoved) cursorBefore?.let { add(it) }
            }
            onFramePainted(true, geo.rows)
            return
        }
        if (overlay) overlayShown = true
        val prev = shown
        if (prev == null || prev.size != geo.rows || shownGlobal != globalKey(geo)) {
            forgetScreen()
            onFramePainted(false, -1)
            return
        }
        fun inside(r: Int): Boolean {
            val top = r * geo.charH
            return top >= clip.y && top + geo.charH <= clip.y + clip.height
        }
        var painted = 0
        for (r in 0 until geo.rows) {
            // A row is current only when the row under it was painted as well: what it hangs into the next row was
            // clipped away otherwise (and the next frame would not know).
            if (inside(r) && (r == geo.rows - 1 || inside(r + 1))) {
                prev[r] = rows[r]
                if (!cursorMoved) cursorRowsShown.remove(r)
                painted++
            }
        }
        // The cursor drawn now. When it moved during the paint it may have been drawn on any row it passed: every
        // row the clip touched stays in doubt (the next frame repaints the same band once more).
        fun touched(r: Int): Boolean {
            val top = r * geo.charH
            return top < clip.y + clip.height && top + geo.charH > clip.y
        }
        if (cursorMoved) {
            for (r in 0 until geo.rows) if (touched(r)) cursorRowsShown.add(r)
        } else if (cursorAfter != null && cursorAfter in 0 until geo.rows && touched(cursorAfter)) {
            cursorRowsShown.add(cursorAfter)
        }
        onFramePainted(false, painted)
        scheduleIdleFull()
    }

    /** One full frame [idleFullMs] after the last partial one: nothing the rows missed outlasts the output. EDT. */
    private fun scheduleIdleFull() {
        val t = idleTimer ?: javax.swing.Timer(idleFullMs.toInt()) {
            fullRequested = true
            repaint(0, 0, 0, width, height)
        }.apply { isRepeats = false }.also { idleTimer = it }
        t.initialDelay = idleFullMs.toInt()
        t.restart()
    }

    override fun removeNotify() {
        idleTimer?.stop()
        super.removeNotify()
    }

    // ---- what a row shows ----

    private data class Geometry(val charW: Int, val charH: Int, val rows: Int, val cols: Int, val scrollOrigin: Int,
                                val width: Int, val height: Int)

    private fun geometry(): Geometry? {
        val size = CHAR_SIZE?.get(this) as? Dimension ?: return null
        val term = TERM_SIZE?.get(this) as? com.jediterm.core.util.TermSize ?: return null
        val origin = SCROLL_ORIGIN?.getInt(this) ?: return null
        if (size.height <= 0 || term.rows <= 0) return null
        return Geometry(size.width, size.height, term.rows, term.columns, origin, width, height)
    }

    /** The screen row jediterm draws the cursor on (`TerminalCursor.getCoordY`), read from the cursor itself. */
    private fun cursorRow(geo: Geometry): Int {
        val y1 = runCatching {
            (CURSOR_COORDS?.get(CURSOR?.get(this)) as? com.jediterm.core.compatibility.Point)?.y
        }.getOrNull() ?: return -1
        return y1 - 1 - geo.scrollOrigin
    }

    /** Everything outside the rows that the paint reads; a change repaints the whole panel. */
    private fun globalKey(geo: Geometry): Long {
        val s = settings
        var h = geo.hashCode().toLong()
        h = mix(h, (if (isFocusOwner) 1 else 0).toLong())
        h = mix(h, background?.rgb?.toLong() ?: 0)
        h = mix(h, NORMAL_FONT?.get(this)?.hashCode()?.toLong() ?: 0)
        if (s != null) {
            h = mix(h, s.terminalFontSize.toBits().toLong())
            h = mix(h, styleHash(s.defaultStyle))
            h = mix(h, styleHash(s.selectionColor))
            h = mix(h, styleHash(s.foundPatternColor))
            h = mix(h, styleHash(s.hyperlinkColor))
            h = mix(h, runCatching { s.terminalColorPalette }.getOrNull()?.let { System.identityHashCode(it).toLong() } ?: 0)
            h = mix(h, if (s.useAntialiasing()) 1L else 0L)
            h = mix(h, if (s.useInverseSelectionColor()) 1L else 0L)
            h = mix(h, if (s.ambiguousCharsAreDoubleWidth()) 1L else 0L)
            h = mix(h, if (s.DECCompatibilityMode()) 1L else 0L)
        }
        return h
    }

    /** One hash per visible row, read the way the paint reads it; null when the screen has blinking text. Lock held. */
    private fun hashRows(geo: Geometry): LongArray? {
        val buf = buffer ?: return null
        val out = LongArray(geo.rows) { SEED }
        var blinking = false
        fun add(row: Int, v: Long) { if (row in out.indices) out[row] = mix(out[row], v) }
        fun addChars(row: Int, c: CharBuffer) {
            if (row !in out.indices) return
            var h = out[row]
            val a = c.buf
            for (i in c.start until c.start + c.length) h = mix(h, a[i].code.toLong())
            out[row] = mix(h, c.length.toLong())
        }
        fun addStyle(row: Int, style: TextStyle?) {
            if (style != null &&
                (style.hasOption(TextStyle.Option.SLOW_BLINK) || style.hasOption(TextStyle.Option.RAPID_BLINK))
            ) blinking = true
            add(row, styleHash(style))
        }
        buf.processHistoryAndScreenLines(geo.scrollOrigin, geo.rows, object : StyledTextConsumer {
            override fun consume(x: Int, y: Int, style: TextStyle, characters: CharBuffer, startRow: Int) {
                val row = y - startRow
                add(row, 1); add(row, x.toLong()); addStyle(row, style); addChars(row, characters)
            }

            override fun consumeNul(x: Int, y: Int, nulIndex: Int, style: TextStyle, characters: CharBuffer, startRow: Int) {
                val row = y - startRow
                add(row, 2); add(row, x.toLong()); add(row, nulIndex.toLong()); addStyle(row, style); addChars(row, characters)
            }

            override fun consumeQueue(x: Int, y: Int, nulIndex: Int, startRow: Int) {
                val row = y - startRow
                add(row, 3); add(row, x.toLong()); add(row, nulIndex.toLong())
            }
        })
        return if (blinking) null else out
    }

    private inline fun <T> TerminalTextBuffer.locked(block: () -> T): T {
        lock()
        try { return block() } finally { unlock() }
    }

    companion object {
        /** Input this recent repaints in full: hover highlights and typed echo change pixels the rows do not show. */
        const val INPUT_QUIET_MS = 1_000L
        /** A full frame at least this often while frames come: whatever the rows missed lasts no longer. */
        const val FULL_EVERY_MS = 5_000L
        /** A full frame this long after the last partial one, when output stopped. */
        const val IDLE_FULL_MS = 1_500L

        private const val SEED = -0x340d631b7bdddcdbL

        private fun mix(h: Long, v: Long): Long {
            var x = (h xor v) * -0x61c8864680b583ebL
            x = x xor (x ushr 29)
            return x
        }

        /** A style's colours and options mixed one by one (jediterm's own hashCode is a 32-bit `Objects.hash`). */
        private fun styleHash(style: TextStyle?): Long {
            if (style == null) return 0x5eed
            var h = mix(SEED, style.javaClass.hashCode().toLong())
            h = mix(h, colorHash(style.foreground))
            h = mix(h, colorHash(style.background))
            var bits = 0L
            for (o in TextStyle.Option.values()) if (style.hasOption(o)) bits = bits or (1L shl o.ordinal)
            h = mix(h, bits)
            if (style is HyperlinkStyle) {
                h = mix(h, style.highlightMode.ordinal.toLong())
                h = mix(h, System.identityHashCode(style.linkInfo).toLong())
                if (style.highlightStyle !== style) h = mix(h, styleHash(style.highlightStyle))
            }
            return h
        }

        private fun colorHash(c: com.jediterm.terminal.TerminalColor?): Long {
            if (c == null) return 0x1
            return if (c.isIndexed) mix(0x2, c.colorIndex.toLong()) else mix(0x3, c.toColor().rgb.toLong())
        }

        private fun field(owner: Class<*>, name: String) = runCatching {
            owner.getDeclaredField(name).apply { isAccessible = true }
        }.getOrNull()

        private val CHAR_SIZE = field(TerminalPanel::class.java, "myCharSize")
        private val TERM_SIZE = field(TerminalPanel::class.java, "myTermSize")
        private val SCROLL_ORIGIN = field(TerminalPanel::class.java, "myClientScrollOrigin")
        private val NORMAL_FONT = field(TerminalPanel::class.java, "myNormalFont")
        private val CURSOR = field(TerminalPanel::class.java, "myCursor")
        private val CURSOR_COORDS = CURSOR?.type?.let { field(it, "myCursorCoordinates") }

        /** False when this jediterm lacks a field the planner reads: then every frame is a full one. */
        val supported: Boolean
            get() = CHAR_SIZE != null && TERM_SIZE != null && SCROLL_ORIGIN != null &&
                CURSOR_COORDS?.type == com.jediterm.core.compatibility.Point::class.java
    }
}
