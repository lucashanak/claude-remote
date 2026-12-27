package com.clauderemote.util

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.Image

/** 200 MB decoded. A small file can claim any size, and skia takes the memory for all of it before the first pixel. */
private const val MAX_PIXELS = 50_000_000L

/** The picture, its pixels not decoded yet; null when there would be too many of them. */
private fun open(bytes: ByteArray): Image? =
    Image.makeFromEncoded(bytes).takeIf { it.width.toLong() * it.height <= MAX_PIXELS }

actual fun decodeImageBitmap(bytes: ByteArray): ImageBitmap? = try {
    open(bytes)?.toComposeImageBitmap()
} catch (_: Throwable) {
    null
}

actual fun decodeImageBitmapScaled(bytes: ByteArray, maxDimension: Int): ImageBitmap? = try {
    val image = open(bytes)
    val longest = image?.let { maxOf(it.width, it.height) } ?: 0
    if (image == null) {
        null
    } else if (longest <= maxDimension) {
        image.toComposeImageBitmap()
    } else {
        val scale = maxDimension.toFloat() / longest
        val w = (image.width * scale).toInt().coerceAtLeast(1)
        val h = (image.height * scale).toInt().coerceAtLeast(1)
        val surface = org.jetbrains.skia.Surface.makeRasterN32Premul(w, h)
        surface.canvas.drawImageRect(image, org.jetbrains.skia.Rect.makeWH(w.toFloat(), h.toFloat()))
        surface.makeImageSnapshot().toComposeImageBitmap()
    }
} catch (_: Throwable) {
    null
}
