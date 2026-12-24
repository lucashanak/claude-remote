package com.clauderemote.session.service

import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The context-window size behind the ctx % follows the session's model instead of staying what it was at the first sighting. */
class ContextWindowTest {
    private val h = StreamdK1Harness()
    private var offset = 100L

    @AfterTest fun tearDown() = h.close()

    private fun answer(id: String, model: String, tokens: Long) = runBlocking {
        val line = """{"type":"assistant","uuid":"$id","message":{"model":"$model","usage":{"input_tokens":$tokens},""" +
            """"content":[{"type":"text","text":"x"}]}}"""
        h.stream("a").pushLines("u-a", listOf(line), newOffset = offset + 10, fromOffset = offset)
        offset += 10
    }

    private fun percent() = h.svc.contextPercents.value["a"]

    /** A session of a 200k model, its window learned from the statusline at 95 %. */
    private fun calibratedAt200k() {
        h.addSession("a", "u-a", 100)
        h.svc.markWorkSeen("a")
        answer("m1", "small", 180_000)
        assertTrue(h.waitFor(3_000) { h.svc.activeModels.value["a"] == "small" })
        assertTrue(h.waitFor(3_000) { h.svc.calibrateWindow("a", 90); !h.svc.needsWindowCalibration("a") })
        answer("m2", "small", 190_000)
        assertTrue(h.waitFor(3_000) { percent() == 95 }, "${percent()}")
    }

    @Test fun moreTokensThanTheKnownWindowMeanTheBigOne() {
        calibratedAt200k()
        answer("m3", "small", 300_000)
        h.waitFor(3_000) { percent() == 30 }
        assertEquals(30, percent())
    }

    @Test fun anotherModelsWindowIsLearnedAgain() {
        calibratedAt200k()
        assertFalse(h.svc.needsWindowCalibration("a"))
        answer("m3", "big", 150_000)
        assertTrue(h.waitFor(3_000) { h.svc.needsWindowCalibration("a") }, "the window of the previous model is still trusted")
        h.svc.calibrateWindow("a", 15)
        answer("m4", "big", 160_000)
        h.waitFor(3_000) { percent() == 16 }
        assertEquals(16, percent())
    }
}
