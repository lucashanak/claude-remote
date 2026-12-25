package com.clauderemote.session

import java.io.ByteArrayInputStream
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PickedFilesTest {
    private fun source(name: String, bytes: Int, size: Long? = bytes.toLong()) = PickSource(name, size) { ByteArrayInputStream(ByteArray(bytes)) }
    private fun PickedFiles.names() = files.map { it.second }

    @Test fun everyFileReadIsDeliveredAndNothingIsSaid() {
        val r = readPicked(listOf(source("a.txt", 3), source("b.txt", 0)), 10)
        assertEquals(listOf(3, 0), r.files.map { it.first.size })
        assertNull(r.problem)
    }

    @Test fun anUnreadableFileIsNamedAndTheOthersGo() {
        val r = readPicked(
            listOf(source("a.txt", 3), PickSource("cloud.pdf", 5) { throw IOException("offline") }, PickSource("gone.txt", null) { null }, source("b.txt", 2)), 10,
        )
        assertEquals(listOf("a.txt", "b.txt"), r.names())
        assertEquals("Nejde přečíst: cloud.pdf, gone.txt", r.problem)
    }

    @Test fun aTooLargeFileIsRefusedBeforeItIsOpened() {
        val r = readPicked(listOf(PickSource("film.mp4", 2 * PickedFiles.MB) { error("opened") }, source("a.txt", 3)), PickedFiles.MB)
        assertEquals(listOf("a.txt"), r.names())
        assertEquals("Příliš velké (nejvýš 1 MB): film.mp4", r.problem)
    }

    @Test fun theLimitHoldsForAMissingOrWrongSizeAndForThePickTogether() {
        assertEquals(listOf("long"), readPicked(listOf(source("long", 11, size = null)), 10).tooLarge)
        assertEquals(listOf("liar"), readPicked(listOf(source("liar", 11, size = 1)), 10).tooLarge)
        val r = readPicked(listOf(source("a", 6), source("b", 6), source("c", 4)), 10)
        assertEquals(listOf("a", "c"), r.names())
        assertEquals(listOf("b"), r.tooLarge)
    }

    @Test fun aLongListIsCut() {
        val r = readPicked((1..5).map { PickSource("f$it", null) { null } }, 10)
        assertEquals("Nejde přečíst: f1, f2, f3 a další (2)", r.problem)
    }
}
