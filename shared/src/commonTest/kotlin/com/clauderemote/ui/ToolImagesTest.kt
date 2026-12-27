package com.clauderemote.ui

import com.clauderemote.session.transcript.ToolImage
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.session.transcript.TranscriptParser
import com.clauderemote.ui.ResultSegment.Image
import com.clauderemote.ui.ResultSegment.Text
import kotlin.test.Test
import kotlin.test.assertEquals

class ToolImagesTest {
    private fun parse(vararg blocks: String) = TranscriptParser.parseLines(
        sequenceOf(
            """{"type":"user","uuid":"u","message":{"content":[{"tool_use_id":"t","type":"tool_result","content":[${blocks.joinToString(",")}]}]}}"""
        )
    ).single() as TranscriptEntry.ToolResult
    private fun image(type: String) = """{"type":"image","source":{"type":"base64","data":"","media_type":"$type"}}"""
    private fun text(s: String) = """{"type":"text","text":"$s"}"""

    /** A picture by address has no base64: counted among the others it would shift every number behind it. */
    @Test fun onlyPicturesWithBase64AreNumbered() {
        val r = parse(text("nad"), """{"type":"image","source":{"type":"url","url":"https://a.cz/x"}}""", image("image/png"), text("[image]"), image("image/jpeg"))
        assertEquals("nad\n[image: url]\n[image]\n[image]\n[image]", r.text)
        assertEquals(listOf("image/png", "image/jpeg"), r.images.map { it.mediaType })
        assertEquals(
            listOf(Text("nad\n[image: url]"), Image(0, r.images[0]), Text("[image]"), Image(1, r.images[1])),
            resultSegments(r.text, r.images), "an [image] the tool printed stays a text",
        )
    }

    @Test fun aResultWithoutPicturesIsItsText() {
        assertEquals(emptyList(), parse(text("jen text")).images)
        assertEquals(emptyList(), parse("""{"type":"image"}""").images)
        assertEquals("[image]", parse("""{"type":"image"}""").text)
        assertEquals(listOf<ResultSegment>(Text("a\n[image]\nb")), resultSegments("a\n[image]\nb", emptyList()))
        // What does not fit the text is left out rather than drawn in a wrong place.
        assertEquals(listOf<ResultSegment>(Text("abc")), resultSegments("abc", listOf(ToolImage("image/png", 1), ToolImage("image/png", 99))))
    }

    @Test fun aPictureIsNamedAfterItsFileAndItsRealType() {
        fun call(name: String, input: String) = TranscriptEntry.ToolCall("t", null, "t", name, "", input)
        assertEquals("shot.png", imageBaseName(call("Read", """{"file_path":"/tmp/a b/shot.png"}""")))
        assertEquals("take_screenshot", imageBaseName(call("mcp__browser__take_screenshot", "{}")))
        assertEquals("Read", imageBaseName(call("Read", "{")))
        assertEquals("shot.png", toolImageName("shot.png", "image/png", 0))
        assertEquals("shot.JPEG", toolImageName("shot.JPEG", "image/jpeg", 0))
        assertEquals("shot.jpg", toolImageName("shot.png", "image/jpeg", 0))
        assertEquals("kniha-3.png", toolImageName("kniha.pdf", "image/png", 2))
        assertEquals("take_screenshot-2.webp", toolImageName("take_screenshot", "image/webp", 1))
    }
}
