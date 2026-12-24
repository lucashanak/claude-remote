package com.clauderemote.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material.icons.filled.ZoomOut
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import com.clauderemote.util.decodeImageBitmapScaled
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The longest side a phone's GPU takes as one texture everywhere. */
private const val PREVIEW_MAX_DIMENSION = 8192

/** 64 MB decoded; Android refuses to draw a bitmap over 100 MB and ends the app. */
private const val PREVIEW_MAX_PIXELS = 16_000_000.0

/** The longest side to decode a picture of this shape at, within both limits. */
internal fun previewMaxDimension(width: Int, height: Int): Int {
    val ratio = max(width, height).toDouble() / min(width, height).coerceAtLeast(1)
    return min(PREVIEW_MAX_DIMENSION.toDouble(), sqrt(PREVIEW_MAX_PIXELS * ratio)).toInt()
}

/** 96 MB: just under what Android draws. */
private fun drawable(bitmap: ImageBitmap) = bitmap.width.toLong() * bitmap.height <= 24_000_000L

/** A smaller copy of a picture too large to draw. */
internal fun scaledForPreview(bitmap: ImageBitmap): ImageBitmap {
    val scale = previewMaxDimension(bitmap.width, bitmap.height).toFloat() / max(bitmap.width, bitmap.height)
    val size = IntSize((bitmap.width * scale).toInt().coerceAtLeast(1), (bitmap.height * scale).toInt().coerceAtLeast(1))
    return ImageBitmap(size.width, size.height).also {
        val paint = Paint().apply { filterQuality = FilterQuality.Medium }
        androidx.compose.ui.graphics.Canvas(it)
            .drawImageRect(bitmap, IntOffset.Zero, IntSize(bitmap.width, bitmap.height), IntOffset.Zero, size, paint)
    }
}

/** One picture at a time: each may take 64 MB, and closing the preview does not stop a decoder. */
private val decoding = Mutex()

/** Where a zoomed picture lies: [zoom] 1 is the whole picture in view, [pan] moves its centre from the view's. */
@Stable
internal class PreviewZoom {
    var zoom by mutableFloatStateOf(1f)
        private set
    var pan by mutableStateOf(Offset.Zero)
        private set
    var view by mutableStateOf(Size.Zero)
        private set
    private var ratio by mutableFloatStateOf(1f)

    /** Size of the picture at zoom 1. Its shape alone decides, so a sharper copy lies exactly where the first one did. */
    val fitted: Size
        get() = if (view.width < view.height * ratio) Size(view.width, view.width / ratio) else Size(view.height * ratio, view.height)

    /** The zoom at which the picture fills the view in both directions: a tall screenshot becomes readable there. */
    private val fill: Float get() = fitted.let { if (it.minDimension <= 0f) 1f else max(view.width / it.width, view.height / it.height) }

    val maxZoom: Float get() = max(MIN_LIMIT, fill * 3f)

    fun picture(width: Int, height: Int) { ratio = width.coerceAtLeast(1).toFloat() / height.coerceAtLeast(1); move(Offset.Zero) }

    /** A turned phone goes on showing the same place of the picture. */
    fun viewport(size: Size) {
        val before = fitted.width * zoom
        view = size
        zoom = zoom.coerceIn(1f, maxZoom)
        if (before > 0f) pan *= fitted.width * zoom / before
        move(Offset.Zero)
    }

    fun move(by: Offset) {
        val limitX = max(0f, (fitted.width * zoom - view.width) / 2f)
        val limitY = max(0f, (fitted.height * zoom - view.height) / 2f)
        val to = pan + by
        pan = Offset(to.x.coerceIn(-limitX, limitX) + 0f, to.y.coerceIn(-limitY, limitY) + 0f) // + 0f: no negative zero
    }

    /** The point of the picture under [at] stays there. */
    fun zoomBy(factor: Float, at: Offset = Offset(view.width / 2f, view.height / 2f)) {
        val next = (zoom * factor).coerceIn(1f, maxZoom)
        val fromCentre = at - Offset(view.width / 2f, view.height / 2f)
        val to = fromCentre - (fromCentre - pan) * (next / zoom)
        zoom = next
        move(to - pan)
    }

    /** Double tap: in to a readable size, and back to the whole picture. */
    fun toggle(at: Offset) = zoomBy(if (zoom > 1.01f) 1f / zoom else max(DOUBLE_TAP, fill), at)

    private companion object {
        const val MIN_LIMIT = 6f
        const val DOUBLE_TAP = 2.5f
    }
}

/**
 * Full-screen preview of a downloaded or inline image. The chat holds its pictures scaled down; a sharper one is decoded
 * from the file while that copy is already shown. [bitmap] null = the bytes could not be read as an image; Save remains.
 */
@Composable
fun ImagePreviewDialog(
    fileName: String,
    bitmap: ImageBitmap?,
    onSave: () -> Unit,
    onClose: () -> Unit,
) {
    // A file link brings the picture as large as it is.
    var shown by remember(bitmap) { mutableStateOf(bitmap?.takeIf { drawable(it) }) }
    var failed by remember(bitmap) { mutableStateOf(bitmap == null) }
    LaunchedEffect(bitmap) {
        if (bitmap == null) return@LaunchedEffect
        val bytes = InlineImageCache.bytesOf(bitmap)
        val better = decoding.withLock {
            withContext(Dispatchers.Default) {
                when {
                    !drawable(bitmap) -> try { scaledForPreview(bitmap) } catch (_: OutOfMemoryError) { null }
                    bytes != null -> decodeImageBitmapScaled(bytes, previewMaxDimension(bitmap.width, bitmap.height))
                    else -> null
                }
            }
        }
        if (better != null && (shown == null || better.width > bitmap.width)) shown = better
        failed = shown == null
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        ImagePreview(fileName, shown, onSave, onClose, loading = !failed)
    }
}

@Composable
internal fun ImagePreview(
    fileName: String,
    bitmap: ImageBitmap?,
    onSave: () -> Unit,
    onClose: () -> Unit,
    loading: Boolean = false,
) {
    val c = CRTheme.colors
    val state = remember { PreviewZoom() }
    Surface(modifier = Modifier.fillMaxSize(), color = c.bg) {
        // A Dialog inherits the selection scope of its call site; see the table dialog in TranscriptCards.
        DisableSelection {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        fileName, style = CRType.cardTitle, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(start = 4.dp),
                    )
                    TextButton(onClick = onSave) { Text("Save", color = c.text) }
                    IconButton(onClick = onClose) { Icon(Icons.Default.Close, "Close", tint = c.text) }
                }
                Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (bitmap == null) {
                        Text(if (loading) "Loading…" else "Can't preview this file.", style = CRType.bodyDim, color = c.textDim)
                    } else {
                        ZoomablePicture(bitmap, fileName, state)
                        ZoomButtons(state, Modifier.align(Alignment.TopEnd).padding(8.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun ZoomablePicture(bitmap: ImageBitmap, name: String, state: PreviewZoom) {
    remember(bitmap) { state.picture(bitmap.width, bitmap.height) }
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            // Zoomed in, the picture is larger than the canvas and would paint over the title bar.
            .clipToBounds()
            .onSizeChanged { state.viewport(it.toSize()) }
            .semantics {
                contentDescription = name
                customActions = listOf(
                    CustomAccessibilityAction("Zoom in") { state.zoomBy(1.5f); true },
                    CustomAccessibilityAction("Zoom out") { state.zoomBy(1 / 1.5f); true },
                )
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    // A tap that trembles must not count as a drag: consumed moves would cancel the double tap.
                    var slop = 0f
                    do {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.size >= 2) {
                            slop = viewConfiguration.touchSlop
                            state.move(event.calculatePan())
                            val centroid = event.calculateCentroid(useCurrent = true)
                            if (centroid != Offset.Unspecified) state.zoomBy(event.calculateZoom(), centroid)
                            event.changes.forEach { it.consume() }
                        } else if (pressed.size == 1) {
                            val d = pressed[0].positionChange()
                            if (slop < viewConfiguration.touchSlop) slop += d.getDistance()
                            if (d != Offset.Zero && slop >= viewConfiguration.touchSlop) {
                                state.move(d)
                                pressed[0].consume()
                            }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { state.toggle(it) }) }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type != PointerEventType.Scroll) continue
                        val change = event.changes.firstOrNull() ?: continue
                        // One event of a precise trackpad must not jump to the limit.
                        state.zoomBy(1.15f.pow(-change.scrollDelta.y.coerceIn(-3f, 3f)), change.position)
                        change.consume()
                    }
                }
            },
    ) {
        val shown = state.fitted * state.zoom
        if (shown.minDimension <= 0f) return@Canvas
        val topLeft = center + state.pan - Offset(shown.width / 2f, shown.height / 2f)
        drawImage(
            image = bitmap,
            dstOffset = IntOffset(topLeft.x.roundToInt(), topLeft.y.roundToInt()),
            dstSize = IntSize(shown.width.roundToInt().coerceAtLeast(1), shown.height.roundToInt().coerceAtLeast(1)),
            filterQuality = FilterQuality.High,
        )
    }
}

@Composable
private fun ZoomButtons(state: PreviewZoom, modifier: Modifier) {
    val c = CRTheme.colors
    Row(modifier = modifier.background(c.surface.copy(alpha = 0.7f), RoundedCornerShape(6.dp))) {
        IconButton(onClick = { state.zoomBy(1 / 1.5f) }, enabled = state.zoom > 1f, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Default.ZoomOut, "Zoom out", tint = if (state.zoom > 1f) c.text else c.textDim)
        }
        IconButton(onClick = { state.zoomBy(1.5f) }, enabled = state.zoom < state.maxZoom, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Default.ZoomIn, "Zoom in", tint = if (state.zoom < state.maxZoom) c.text else c.textDim)
        }
    }
}
