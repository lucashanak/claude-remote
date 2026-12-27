package com.clauderemote.util

/** How a picture goes to Claude, who takes only JPEG, PNG, GIF and WebP. */
enum class PictureFormat(val extension: String) { JPEG("jpg"), PNG("png") }

data class PicturePlan(val width: Int, val height: Int, val format: PictureFormat)

/** The longer side Claude reads without making it smaller itself (a photo of 4:3 meets his limit of tokens near 2200). */
const val PICTURE_SIDE = 2000

/** A screenshot stays PNG up to this size, a bigger one goes as JPEG. */
const val PNG_MAX_BYTES = 3_500_000

/**
 * [width] and [height] as the picture is looked at. It is always encoded anew, also when it is small enough: that turns it
 * the right way up for a reader that does not know EXIF, and leaves the place and the phone out.
 */
fun planPicture(mime: String?, width: Int, height: Int): PicturePlan {
    val scale = minOf(1.0, PICTURE_SIDE.toDouble() / maxOf(width, height))
    fun side(n: Int) = Math.round(n * scale).toInt().coerceAtLeast(1)
    val drawn = mime == "image/png" || mime == "image/gif"
    return PicturePlan(side(width), side(height), if (drawn) PictureFormat.PNG else PictureFormat.JPEG)
}

/** The largest power of two that still reads at least the planned size. */
fun PicturePlan.sampleSize(width: Int, height: Int): Int {
    var n = 1
    while (width / (n * 2) >= this.width && height / (n * 2) >= this.height) n *= 2
    return n
}

/** The name with the extension of what the file is now. */
fun pictureName(original: String, format: PictureFormat): String =
    original.substringBeforeLast('.').ifBlank { "foto" } + "." + format.extension

/** What an EXIF orientation asks for: mirror left to right first, then turn clockwise. */
data class PictureTurn(val degrees: Int, val mirrored: Boolean)

fun exifTurn(orientation: Int): PictureTurn = when (orientation) {
    2 -> PictureTurn(0, true)
    3 -> PictureTurn(180, false)
    4 -> PictureTurn(180, true)
    5 -> PictureTurn(270, true)
    6 -> PictureTurn(90, false)
    7 -> PictureTurn(90, true)
    8 -> PictureTurn(270, false)
    else -> PictureTurn(0, false)
}
