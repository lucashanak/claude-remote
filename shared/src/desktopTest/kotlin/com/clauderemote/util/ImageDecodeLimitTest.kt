package com.clauderemote.util

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A picture of a few kB may claim any size; its pixels are not decoded to find out that there are too many. */
class ImageDecodeLimitTest {
    private fun png(w: Int, h: Int): ByteArray = ByteArrayOutputStream()
        .also { ImageIO.write(BufferedImage(w, h, BufferedImage.TYPE_BYTE_BINARY), "png", it) }.toByteArray()

    @Test fun morePixelsThanTheLimitAreRefused() {
        val huge = png(8_000, 8_000)
        assertTrue(huge.size < 100_000, "${huge.size}")
        assertNull(decodeImageBitmapScaled(huge, 2_048))
        assertNull(decodeImageBitmap(huge))
    }

    @Test fun aLargePictureUnderTheLimitIsScaled() {
        val b = decodeImageBitmapScaled(png(6_000, 1_000), 2_048)!!
        assertEquals(2_048 to 341, b.width to b.height)
        assertEquals(60 to 40, decodeImageBitmapScaled(png(60, 40), 2_048)!!.let { it.width to it.height })
        assertEquals(60 to 40, decodeImageBitmap(png(60, 40))!!.let { it.width to it.height })
    }
}
