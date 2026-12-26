package com.clauderemote.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import com.clauderemote.session.service.WaitingUploads
import com.clauderemote.session.transcript.ToolImage
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Fetches a picture of a tool's result from the transcript (SessionOrchestrator.toolImage). Provided once, by App. */
internal fun interface ToolImageLoader {
    suspend fun load(sessionId: String, uuid: String, toolUseId: String, index: Int, onWait: (Boolean) -> Unit): ByteArray?
}

internal val LocalToolImageLoader = staticCompositionLocalOf<ToolImageLoader?> { null }

/** What the pictures in one chat need to be fetched and opened. */
internal class ToolImageSource(
    val sessionId: String,
    /** The conversation on the screen: after /clear the loads of the old one go on asking the old file. */
    val uuid: String,
    val loader: ToolImageLoader,
    val onOpen: OpenImagePreview?,
)

/** Null = pictures cannot be shown here and stay the text "[image]". */
internal val LocalToolImages = staticCompositionLocalOf<ToolImageSource?> { null }

/** A result's text cut at its pictures. */
internal sealed interface ResultSegment {
    data class Text(val text: String) : ResultSegment
    data class Image(val index: Int, val image: ToolImage) : ResultSegment
}

private const val IMAGE_MARK = "[image]"

/** [ToolImage.at] says where each picture's own mark is, so an "[image]" the tool printed stays a text. */
internal fun resultSegments(text: String, images: List<ToolImage>): List<ResultSegment> {
    val out = ArrayList<ResultSegment>()
    var from = 0
    fun text(to: Int) {
        val part = text.substring(from, to).trim('\n')
        if (part.isNotBlank()) out += ResultSegment.Text(part)
    }
    images.forEachIndexed { index, image ->
        if (image.at < from || !text.startsWith(IMAGE_MARK, image.at)) return@forEachIndexed
        text(image.at)
        out += ResultSegment.Image(index, image)
        from = image.at + IMAGE_MARK.length
    }
    text(text.length)
    return out
}

/** The name a picture of this call goes by: the file `Read` was given, else the tool. */
internal fun imageBaseName(call: TranscriptEntry.ToolCall): String {
    val path = if (call.name != "Read") null else try {
        ((Json.parseToJsonElement(call.fullInput) as? JsonObject)?.get("file_path") as? JsonPrimitive)?.contentOrNull
    } catch (_: Exception) {
        null
    }
    return path?.takeIf { it.isNotBlank() }?.let(::fileNameFromPath) ?: call.name.substringAfterLast("__").ifBlank { "image" }
}

/** [base] with the ending of what the picture really is (a page of a PDF is a PNG), and a number from the second one on. */
internal fun toolImageName(base: String, mediaType: String, index: Int): String {
    val endings = when (mediaType.substringAfter('/').lowercase()) {
        "jpeg", "jpg" -> listOf("jpg", "jpeg")
        "webp" -> listOf("webp")
        "gif" -> listOf("gif")
        else -> listOf("png")
    }
    val ending = base.substringAfterLast('.', "").takeIf { it.lowercase() in endings } ?: endings.first()
    val stem = if ('.' in base.drop(1)) base.substringBeforeLast('.') else base
    return if (index == 0) "$stem.$ending" else "$stem-${index + 1}.$ending"
}

/** The body of an opened tool result: [text] draws its texts, its pictures are loaded where they stand. */
@Composable
internal fun ToolResultBody(result: TranscriptEntry.ToolResult, baseName: String, text: @Composable (String) -> Unit) {
    val source = LocalToolImages.current
    val toolUseId = result.toolUseId
    if (source == null || toolUseId == null || result.images.isEmpty()) {
        text(result.text)
        return
    }
    val segments = remember(result.text, result.images) { resultSegments(result.text, result.images) }
    Column(Modifier.fillMaxWidth()) {
        for (segment in segments) when (segment) {
            is ResultSegment.Text -> text(segment.text)
            is ResultSegment.Image ->
                ToolImageThumb(source, toolUseId, segment.index, toolImageName(baseName, segment.image.mediaType, segment.index))
        }
    }
}

@Composable
private fun ToolImageThumb(source: ToolImageSource, toolUseId: String, index: Int, name: String) {
    var waiting by remember(toolUseId, index) { mutableStateOf(false) }
    // As wide as the other pictures of the chat on a phone, not across a whole desktop window.
    Column(Modifier.widthIn(max = 480.dp)) {
        InlineImage(
            alt = "",
            path = name,
            cacheKey = InlineImageCache.key("${source.sessionId}|${source.uuid}", toolUseId, "tool:$index"),
            load = { source.loader.load(source.sessionId, source.uuid, toolUseId, index) { waiting = it } },
            onOpen = source.onOpen,
            onFileLink = null,
            fromTranscript = true,
            waiting = waiting,
        )
    }
}

/** On a closed row: the result holds pictures. */
@Composable
internal fun ImageCountMark(count: Int) {
    Text(
        "▣ $count",
        style = CRType.monoTiny,
        color = CRTheme.colors.textDim,
        maxLines = 1,
        modifier = Modifier.padding(start = 6.dp).clearAndSetSemantics {
            contentDescription = if (count == 1) "1 image" else "$count images"
        },
    )
}

/** Above the message field while the attachment of [sessionId] waits for its turn among the server's heavy transfers. */
@Composable
internal fun UploadWaitNotice(sessionId: String?) {
    val waiting by WaitingUploads.sessions.collectAsState()
    if (sessionId == null || sessionId !in waiting) return
    Text(
        "Příloha čeká, až doběhne jiný přenos",
        style = CRType.pill,
        color = CRTheme.colors.textDim,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    )
}
