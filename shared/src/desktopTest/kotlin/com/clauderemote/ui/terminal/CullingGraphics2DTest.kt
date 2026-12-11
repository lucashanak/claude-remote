package com.clauderemote.ui.terminal

import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class CullingGraphics2DTest {
    private val w = 400
    private val h = 300
    private val area = Rectangle(0, 120, w, 40)

    /** A terminal-like scene: rows of backgrounds and text, each char under its own clip, cleared after each row. */
    private fun scene(g: Graphics2D) {
        g.font = Font(Font.MONOSPACED, Font.PLAIN, 14)
        g.color = Color.BLACK
        g.fillRect(0, 0, w, h)
        for (row in 0 until 15) {
            val y = row * 20
            g.color = if (row % 2 == 0) Color(30, 30, 60) else Color(60, 30, 30)
            g.fillRect(0, y, w, 20)
            g.color = Color(200, 220, 140)
            val text = "row $row: the quick brown fox  ✻ gjpq"
            for ((i, ch) in text.withIndex()) {
                g.setClip(i * 9, y, w - i * 9, h - y)
                g.drawChars(charArrayOf(ch), 0, 1, i * 9, y + 15)
            }
            g.setClip(null)
            g.drawLine(0, y + 18, w, y + 18)
        }
    }

    /** The scene through a [CullingGraphics2D] clipped to [clip], over a stale magenta screen. */
    private fun culled(clip: Rectangle): Pair<BufferedImage, CullingGraphics2D.Counters> {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = Color.MAGENTA
        g.fillRect(0, 0, w, h)
        g.clip = clip
        val c = CullingGraphics2D(g, clip)
        scene(c)
        g.dispose()
        return img to c.stats
    }

    /** The whole scene drawn plainly, then only [clip] of it over the stale magenta screen. */
    private fun expected(clip: Rectangle): BufferedImage {
        val full = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        full.createGraphics().apply { scene(this); dispose() }
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until h) for (x in 0 until w) {
            img.setRGB(x, y, if (clip.contains(x, y)) full.getRGB(x, y) else Color.MAGENTA.rgb)
        }
        return img
    }

    private fun assertSame(a: BufferedImage, b: BufferedImage) {
        for (y in 0 until h) for (x in 0 until w) if (a.getRGB(x, y) != b.getRGB(x, y)) {
            fail("pixel ($x,$y): ${Integer.toHexString(a.getRGB(x, y))} vs ${Integer.toHexString(b.getRGB(x, y))}")
        }
    }

    @Test
    fun theClipGetsExactlyWhatAPlainPaintClippedToItWouldDrawAndLittleElse() {
        val (culled, s) = culled(area)
        assertSame(expected(area), culled)
        assertTrue(s.culled > s.drawn, "culled ${s.culled}, drawn ${s.drawn}")
        assertTrue(s.blank > 0, "spaces are not drawn")
        // Outside the clip nothing changed: the stale magenta is still there.
        assertEquals(Color.MAGENTA.rgb, culled.getRGB(5, 5))
        assertEquals(Color.MAGENTA.rgb, culled.getRGB(5, h - 5))
    }

    @Test
    fun aFullClipDrawsTheWholeSceneLikeAPlainGraphics() {
        val all = Rectangle(0, 0, w, h)
        val (culled, stats) = culled(all)
        assertSame(expected(all), culled)
        assertEquals(0, stats.culled)
    }

    @Test
    fun setClipNullNeverReachesOutsideTheArea() {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        val c = CullingGraphics2D(g, area)
        c.setClip(null)
        c.color = Color.WHITE
        c.fill(Rectangle(0, 0, w, h))
        g.dispose()
        assertEquals(Color.BLACK.rgb, img.getRGB(5, 5))
        assertEquals(Color.WHITE.rgb, img.getRGB(5, area.y + 1))
        assertEquals(Color.BLACK.rgb, img.getRGB(5, area.y + area.height + 1))
    }

    @Test
    fun afterATransformNothingIsCulled() {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        val c = CullingGraphics2D(g, area)
        c.translate(0, 100)
        c.color = Color.WHITE
        c.fillRect(0, 25, 10, 10) // y 125 after the translation: inside the area
        g.dispose()
        assertEquals(Color.WHITE.rgb, img.getRGB(5, 130))
        assertEquals(0, c.stats.culled)
    }

    @Test
    fun textBelowTheAreaWhoseGlyphsRiseIntoItIsDrawn() {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        val c = CullingGraphics2D(g, area)
        c.font = Font(Font.MONOSPACED, Font.BOLD, 40)
        c.color = Color.WHITE
        // Baseline 20 px under the area: a 40 px "H" rises ~28 px, into the area's last rows.
        c.drawString("HHHH", 10, area.y + area.height + 20)
        g.dispose()
        val lit = (area.y until area.y + area.height).any { y -> (10 until 120).any { x -> img.getRGB(x, y) == Color.WHITE.rgb } }
        assertTrue(lit, "the glyphs' tops inside the area were culled")
    }

    @Test
    fun textAboveTheAreaWhoseDescendersHangIntoItIsDrawn() {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        val c = CullingGraphics2D(g, area)
        c.font = Font(Font.MONOSPACED, Font.PLAIN, 40)
        c.color = Color.WHITE
        // Baseline 4 px above the area: the descenders of "gjpqy" reach ~8 px down, into its first rows.
        c.drawString("gjpqy", 10, area.y - 4)
        g.dispose()
        val lit = (area.y until area.y + 6).any { y -> (10 until 150).any { x -> img.getRGB(x, y) == Color.WHITE.rgb } }
        assertTrue(lit, "the descenders inside the area were culled")
    }

    @Test
    fun createWithABoxClipsLikeAPlainGraphics() {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        val c = CullingGraphics2D(g, area)
        // Swing's Graphics.create(x, y, w, h): create() + translate + clipRect.
        val child = c.create(0, area.y, w, area.height) as Graphics2D
        child.color = Color.WHITE
        child.fillRect(0, 5, 20, 10) // y 125..135 on the image
        child.setClip(null) // back to the area, in the child's own (translated) space
        child.fillRect(30, -50, 10, 200) // only the area's rows of it
        child.dispose()
        g.dispose()
        assertEquals(Color.WHITE.rgb, img.getRGB(5, area.y + 8))
        assertEquals(Color.WHITE.rgb, img.getRGB(35, area.y + 1))
        assertEquals(Color.BLACK.rgb, img.getRGB(35, area.y - 2))
        assertEquals(Color.BLACK.rgb, img.getRGB(35, area.y + area.height + 2))
    }
}
