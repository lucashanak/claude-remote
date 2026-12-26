package com.clauderemote.util

import kotlin.test.Test
import kotlin.test.assertEquals

class PicturePlanTest {
    @Test fun aPhotoIsMadeSmallerByItsLongerSide() {
        assertEquals(PicturePlan(2000, 1500, PictureFormat.JPEG), planPicture("image/jpeg", 4000, 3000))
        assertEquals(PicturePlan(1500, 2000, PictureFormat.JPEG), planPicture("image/jpeg", 3000, 4000))
        assertEquals(PicturePlan(2000, 1500, PictureFormat.JPEG), planPicture("image/heif", 16320, 12240))
        assertEquals(PicturePlan(2000, 1, PictureFormat.PNG), planPicture("image/png", 30_000, 4))
    }

    @Test fun aSmallOneKeepsItsSize() {
        assertEquals(PicturePlan(1080, 1999, PictureFormat.PNG), planPicture("image/png", 1080, 1999))
        assertEquals(PicturePlan(2000, 2000, PictureFormat.JPEG), planPicture("image/webp", 2000, 2000))
    }

    /** Claude takes no HEIC, and an unknown kind is a photo rather than a drawing. */
    @Test fun onlyADrawingStaysPng() {
        for ((mime, format) in listOf("image/heic" to PictureFormat.JPEG, "image/avif" to PictureFormat.JPEG, null to PictureFormat.JPEG, "image/gif" to PictureFormat.PNG)) {
            assertEquals(format, planPicture(mime, 10, 10).format, "$mime")
        }
    }

    @Test fun theNameSaysWhatTheFileIsNow() {
        assertEquals("IMG_1.2.jpg", pictureName("IMG_1.2.heic", PictureFormat.JPEG))
        assertEquals("snimek.png", pictureName("snimek", PictureFormat.PNG))
        assertEquals("foto.jpg", pictureName(".heic", PictureFormat.JPEG))
    }

    @Test fun theCoarseReadIsNeverSmallerThanThePlan() {
        assertEquals(2, planPicture("image/jpeg", 4000, 3000).sampleSize(4000, 3000))
        assertEquals(1, planPicture("image/jpeg", 3999, 3000).sampleSize(3999, 3000))
        assertEquals(8, planPicture("image/jpeg", 16320, 12240).sampleSize(16320, 12240))
        assertEquals(1, planPicture("image/jpeg", 100, 100).sampleSize(100, 100))
    }

    /** Where the first pixel of the file (its top left corner) ends: right, down; by the EXIF table. */
    @Test fun everyExifOrientationPutsTheFirstPixelWhereItBelongs() {
        val corner = mapOf(1 to (0 to 0), 2 to (1 to 0), 3 to (1 to 1), 4 to (0 to 1), 5 to (0 to 0), 6 to (1 to 0), 7 to (1 to 1), 8 to (0 to 1))
        val second = mapOf(1 to (1 to 0), 2 to (0 to 0), 3 to (0 to 1), 4 to (1 to 1), 5 to (0 to 1), 6 to (1 to 1), 7 to (1 to 0), 8 to (0 to 0))
        fun turned(o: Int, x: Int, y: Int): Pair<Int, Int> {
            val t = exifTurn(o); var p = (if (t.mirrored) 1 - x else x) to y
            repeat(t.degrees / 90) { p = (1 - p.second) to p.first }
            return p
        }
        for (o in 1..8) { assertEquals(corner[o], turned(o, 0, 0), "$o"); assertEquals(second[o], turned(o, 1, 0), "$o, the top right corner") }
        assertEquals(PictureTurn(0, false), exifTurn(0)); assertEquals(PictureTurn(0, false), exifTurn(9))
    }
}
