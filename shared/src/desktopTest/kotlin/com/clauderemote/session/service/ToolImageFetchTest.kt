package com.clauderemote.session.service

import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.testsupport.safeDeleteTree
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** [ToolImageFetch]'s command run by a local `sh` over a transcript of the real shape. */
class ToolImageFetchTest {
    private val home: File = Files.createTempDirectory("toolimg").toFile()
    private val uuid = "aaaaaaaa-0000-4000-8000-000000000001"
    private val file = File(home, ".claude/projects/-w/$uuid.jsonl").also { it.parentFile.mkdirs() }

    @AfterTest fun end() = safeDeleteTree(home)

    private fun bytes(seed: Int, size: Int = 900) = Random(seed).nextBytes(size)
    private fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)
    private fun image(b: ByteArray, typeFirst: Boolean = false) =
        if (typeFirst) """{"type":"image","source":{"type":"base64","media_type":"image/png","data":"${b64(b)}"}}"""
        else """{"type":"image","source":{"type":"base64","data":"${b64(b)}","media_type":"image/png"}}"""
    private fun text(s: String) = """{"type":"text","text":"$s"}"""
    private fun result(id: String, vararg blocks: String) = """{"tool_use_id":"$id","type":"tool_result","content":[${blocks.joinToString(",")}]}"""
    private fun record(vararg results: String, extra: String = "") =
        """{"parentUuid":"p","isSidechain":false,"type":"user","message":{"role":"user","content":[${results.joinToString(",")}]},"uuid":"u"$extra}""" + "\n"

    private fun run(id: String, index: Int, uuid: String = this.uuid): String {
        val p = ProcessBuilder("sh", "-c", assertNotNull(ToolImageFetch.command(uuid, id, index)))
            .apply { environment()["HOME"] = home.path; redirectError(ProcessBuilder.Redirect.DISCARD) }.start()
        return p.inputStream.readBytes().toString(Charsets.UTF_8)
    }
    private fun get(id: String, index: Int) = ToolImageFetch.parse(run(id, index))

    @Test fun eachPictureOfAResultIsFoundByItsNumber() {
        val (a, b, c) = List(3) { bytes(it) }
        file.writeText(record(result("toolu_1", image(a), text("mezi, [tim] {x}"), image(b, typeFirst = true), image(c))))
        assertContentEquals(a, get("toolu_1", 0))
        assertContentEquals(b, get("toolu_1", 1))
        assertContentEquals(c, get("toolu_1", 2))
        assertSame(ToolImageFetch.NOT_IN_TRANSCRIPT, get("toolu_1", 3))
    }

    @Test fun aRecordWithMoreResultsGivesTheRightOne() {
        val (a, b) = List(2) { bytes(10 + it) }
        val copy = bytes(12)
        file.writeText(
            record(
                result("toolu_a", image(a)), result("toolu_b", text("nic")), result("toolu_c", image(b)),
                extra = ""","toolUseResult":{"type":"image","file":{"base64":"${b64(copy)}"},"content":[${image(copy)}]}""",
            )
        )
        assertContentEquals(a, get("toolu_a", 0))
        assertContentEquals(b, get("toolu_c", 0))
        assertSame(ToolImageFetch.NOT_IN_TRANSCRIPT, get("toolu_b", 0), "the next result's picture is not this one's")
        assertSame(ToolImageFetch.NOT_IN_TRANSCRIPT, get("toolu_c", 1), "nor is the copy behind the message")
    }

    /** The parser numbers only what has base64 in an image: a document and a picture by address must not shift it. */
    @Test fun whatIsNotAPictureHereIsNotCounted() {
        val a = bytes(20)
        file.writeText(
            record(
                result(
                    "toolu_1", """{"type":"image","source":{"type":"url","url":"https://a.cz/x.png"}}""",
                    """{"type":"document","source":{"type":"base64","data":"${b64(bytes(21))}","media_type":"application/pdf"}}""",
                    text("""\"type\":\"image\",\"data\":\"QUJD\","""), image(a),
                )
            )
        )
        assertContentEquals(a, get("toolu_1", 0))
        assertSame(ToolImageFetch.NOT_IN_TRANSCRIPT, get("toolu_1", 1))
    }

    @Test fun aMissingIdOrFileIsNotATemporaryFailure() {
        file.writeText(record(result("toolu_1", image(bytes(1)))))
        assertSame(ToolImageFetch.NOT_IN_TRANSCRIPT, get("toolu_12", 0))
        assertSame(ToolImageFetch.NOT_IN_TRANSCRIPT, ToolImageFetch.parse(run("toolu_1", 0, uuid = uuid.replace('1', '2'))))
    }

    @Test fun aCutAnswerIsNeverAPicture() {
        file.writeText(record(result("toolu_1", image(bytes(1)))))
        val whole = run("toolu_1", 0)
        assertNotNull(ToolImageFetch.parse(whole))
        for (n in listOf(0, 1, 400, whole.length / 2, whole.indexOf("__IMG_END__"), whole.trimEnd().length - 1)) {
            assertNull(ToolImageFetch.parse(whole.take(n)), "cut at $n")
        }
    }

    @Test fun aPictureOverTheCapDoesNotCrossTheLink() {
        val over = ByteArray(ToolImageFetch.MAX_BASE64 / 4 * 3 + 3)
        file.writeText(record(result("toolu_1", image(over))) + record(result("toolu_2", image(over.copyOf(over.size - 3)))))
        val out = run("toolu_1", 0)
        assertTrue(out.length < 100, "${out.length}")
        assertSame(SessionOrchestrator.DOWNLOAD_TOO_LARGE, ToolImageFetch.parse(out))
        assertEquals(over.size - 3, get("toolu_2", 0)?.size, "exactly the cap is sent")
    }

    @Test fun nothingButAnIdGoesIntoTheCommand() {
        for (id in listOf("", "a'b", "a b", "a\"b", "\$(id)", "a\n", "a;b", "x".repeat(129))) assertNull(ToolImageFetch.command(uuid, id, 0), id)
        for (u in listOf("", "../../etc/passwd", "*", uuid + "a", uuid.replace('-', '/'), "$uuid\n")) assertNull(ToolImageFetch.command(u, "toolu_1", 0), u)
        for (n in listOf(-1, 100)) assertNull(ToolImageFetch.command(uuid, "toolu_1", n))
        assertTrue(ToolImageFetch.command(uuid, "x".repeat(128), 99)!!.length < 4_096)
    }
}
