package com.clauderemote.ui

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRTheme
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ImagePreviewTest {
    private fun picture(w: Int, h: Int) = ImageBitmap(w, h).also {
        Canvas(it).drawRect(0f, 0f, w.toFloat(), h.toFloat(), Paint().apply { color = Color.Red })
    }

    private fun near(expected: Float, actual: Float) = assertTrue(abs(expected - actual) < 1f, "$expected != $actual")

    @Test fun aTallScreenshotFillsTheHeightAndADoubleTapFillsTheWidth() {
        val s = PreviewZoom().apply { picture(1000, 5000); viewport(Size(1000f, 2000f)) }
        assertEquals(Size(400f, 2000f), s.fitted)
        s.toggle(Offset(500f, 0f))
        near(1000f, s.fitted.width * s.zoom)
        near((5000f - 2000f) / 2, s.pan.y) // tapped at the top: the top stays in view
        s.toggle(Offset(500f, 0f))
        assertEquals(1f, s.zoom); assertEquals(Offset.Zero, s.pan)
    }

    @Test fun zoomKeepsThePointUnderTheFingerAndThePictureInView() {
        val s = PreviewZoom().apply { picture(1000, 1000); viewport(Size(1000f, 1000f)) }
        s.zoomBy(2f, Offset(700f, 500f))
        near(-200f, s.pan.x) // the picture's point 700 lies at 500 + (200 * 2) - 200 = 700
        s.move(Offset(-9_000f, 9_000f))
        assertEquals(Offset(-500f, 500f), s.pan)
        s.zoomBy(100f); assertEquals(s.maxZoom, s.zoom)
        s.zoomBy(0.0001f); assertEquals(1f, s.zoom); assertEquals(Offset.Zero, s.pan)
    }

    @Test fun aSharperCopyAndATurnedPhoneKeepTheZoom() {
        // The chat's copy of a 1080 x 2400 screenshot is half as large; the view is larger than the copy.
        val s = PreviewZoom().apply { picture(540, 1200); viewport(Size(1440f, 2950f)) }
        s.zoomBy(3f, Offset(0f, 0f)); val zoom = s.zoom; val pan = s.pan; val size = s.fitted
        s.picture(1080, 2400)
        assertEquals(size, s.fitted); assertEquals(zoom, s.zoom); assertEquals(pan, s.pan)
        s.zoomBy(2f); s.move(Offset(0f, -100_000f)); s.move(Offset(0f, 1_000f))
        fun middle() = s.pan.y / (s.fitted.height * s.zoom)
        val at = middle()
        s.viewport(Size(2950f, 1440f))
        assertTrue(abs(at - middle()) < 0.001f, "$at -> ${middle()}")
    }

    @Test fun aPictureTooLargeToDrawIsMadeSmaller() {
        val small = scaledForPreview(picture(8000, 4000))
        assertTrue(small.width in 5_000..5_700 && small.height * 2 in small.width - 2..small.width + 2, "${small.width} x ${small.height}")
        assertTrue(small.asSkiaBitmap().getColor(small.width - 2, small.height - 2) shr 16 and 255 > 200, "empty")
    }

    @Test fun theSharpCopyStaysWithinWhatAPhoneDraws() {
        for ((w, h) in listOf(1000 to 1000, 1080 to 2400, 300 to 9000, 9000 to 300, 1 to 100_000)) {
            val longest = previewMaxDimension(w, h)
            assertTrue(longest <= 8192, "$w x $h: $longest")
            assertTrue(longest.toDouble() * longest * minOf(w, h) / maxOf(w, h) <= 16_100_000, "$w x $h: $longest")
        }
    }

    @Test fun thePreviewCoversTheScreenAndGivesTheWholePictureRoom() {
        val scene = ImageComposeScene(400, 800, Density(1f)) {
            CRTheme(AppearanceState()) { ImagePreview("a.png", picture(100, 400), {}, {}) }
        }
        try {
            fun shot() = scene.render().toComposeImageBitmap().asSkiaBitmap()
            fun red(b: org.jetbrains.skia.Bitmap, y: Int) = (0 until 400).count { x -> b.getColor(x, y).let { (it shr 16 and 255) > 200 && (it shr 8 and 255) < 60 } }
            val whole = shot()
            for (p in listOf(0 to 0, 399 to 799, 5 to 400)) assertEquals(255, whole.getColor(p.first, p.second) ushr 24, "$p shows what is behind")
            assertTrue((0 until 800).count { red(whole, it) > 0 } > 650, "the picture is small")
            for (t in listOf(0L, 100L)) {
                scene.sendPointerEvent(PointerEventType.Press, Offset(200f, 400f), timeMillis = 1000 + t)
                scene.sendPointerEvent(PointerEventType.Release, Offset(200f, 400f), timeMillis = 1020 + t)
            }
            scene.render(2_000_000L)
            assertTrue(red(shot(), 400) > 380, "a double tap fills the width: ${red(shot(), 400)}")
            val title = shot()
            assertEquals(0, red(title, 5), "the picture paints over the title")
        } finally { scene.close() }
    }
}
