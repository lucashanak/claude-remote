package com.clauderemote.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.scene.ComposeSceneContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import javax.swing.SwingUtilities
import kotlin.coroutines.CoroutineContext

/**
 * A screen drawn off the display that is read by its semantics tree and driven by the pointer. All of it happens on the event thread:
 * what an earlier test left there (a snapshot observer of another window) applies snapshots on it, and must not do so amid a frame.
 */
@OptIn(InternalComposeUiApi::class)
internal class DrawnScreen(val width: Int, val height: Int, font: Float = 1f, private val clock: FrameTime? = null, content: @Composable () -> Unit) : AutoCloseable {
    private val owners = mutableListOf<SemanticsOwner>()
    private val platform = object : PlatformContext by PlatformContext.Empty {
        override val semanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
            override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) { owners += semanticsOwner }
            override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) { owners -= semanticsOwner }
            override fun onSemanticsChange(semanticsOwner: SemanticsOwner) = Unit
            override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) = Unit
        }
    }
    // everything of the scene runs between its frames on this thread
    private val work = ConcurrentLinkedQueue<Runnable>()
    private val surface = Surface.makeRasterN32Premul(width, height)
    private val scene = onEventThread { CanvasLayersComposeScene(
        density = Density(1f, font),
        size = IntSize(width, height),
        coroutineContext = clock ?: object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { work.add(block) }
        },
        composeSceneContext = object : ComposeSceneContext { override val platformContext = platform },
    ) }
    private val start = System.nanoTime()

    init { onEventThread { scene.setContent(content) }; settle() }

    private fun <T> onEventThread(block: () -> T): T {
        if (SwingUtilities.isEventDispatchThread()) return block()
        var result: Result<T>? = null
        SwingUtilities.invokeAndWait { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    /** Frames on the real clock, which `delay` runs on too. With a [clock] both run on that one, and as in a window a frame is drawn only when something asks for it. */
    fun settle(ms: Long = 150) = onEventThread {
        if (clock != null) {
            repeat(maxOf(10, (ms / 16 + 1).toInt())) {
                Snapshot.sendApplyNotifications()
                clock.run()
                if (scene.hasInvalidations()) { surface.canvas.clear(0); scene.render(surface.canvas.asComposeCanvas(), clock.nanos) }
                clock.passNanos(16_000_000)
            }
            return@onEventThread
        }
        val end = System.currentTimeMillis() + ms
        var frames = 0
        while (frames < 10 || System.currentTimeMillis() < end) {
            Snapshot.sendApplyNotifications()   // else what a test changed waits for the event thread
            while (true) (work.poll() ?: break).run()
            surface.canvas.clear(0)
            scene.render(surface.canvas.asComposeCanvas(), System.nanoTime() - start)
            frames++
            Thread.sleep(4)
        }
    }

    /** Frames until [cond] holds: a loaded machine takes its time. */
    fun until(what: String, sec: Int = 20, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + sec * 1000
        while (!cond()) { check(System.currentTimeMillis() < end) { "$what never came:\n${texts.joinToString("\n")}" }; settle(20) }
    }

    private val nodes: List<SemanticsNode> get() = owners.flatMap { it.getAllSemanticsNodes(mergingEnabled = false) }
    private val SemanticsNode.string get() = config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
    val texts: List<String> get() = onEventThread { nodes.mapNotNull { it.string } }
    fun has(part: String): Boolean = texts.any { part in it }
    fun find(text: String): SemanticsNode = onEventThread { nodes.firstOrNull { it.string == text } } ?: error("no <$text> in:\n${texts.joinToString("\n")}")

    /** Whether the button or the row around [text] takes a tap. */
    fun enabled(text: String): Boolean = onEventThread { button(text)?.config?.contains(SemanticsProperties.Disabled) == false }

    private fun button(text: String): SemanticsNode? {
        val at = find(text).boundsInRoot
        return nodes.filter { it.config.contains(SemanticsActions.OnClick) && it.boundsInRoot.contains(at.center) }.minByOrNull { it.size.height }
    }

    private fun pointer(type: PointerEventType, at: Offset) = onEventThread {
        scene.sendPointerEvent(type, at, buttons = PointerButtons(isPrimaryPressed = type == PointerEventType.Press), button = PointerButton.Primary)
    }

    /** Presses [text], a button once it takes taps. */
    fun press(text: String) {
        until("<$text> enabled") { onEventThread { button(text)?.config?.contains(SemanticsProperties.Disabled) != true } }
        val at = find(text).boundsInRoot.center
        onEventThread { scene.sendPointerEvent(PointerEventType.Move, at) }; pointer(PointerEventType.Press, at); settle(50)
    }
    fun release(at: Offset = Offset(1f, 1f)) { pointer(PointerEventType.Release, at); settle() }
    fun click(text: String) { val at = find(text).boundsInRoot.center; press(text); release(at) }
    fun hold(text: String, ms: Long = 1_900) { val at = find(text).boundsInRoot.center; press(text); settle(ms); release(at) }
    fun wheel(over: String, dy: Float) {
        val at = find(over).boundsInRoot.center
        onEventThread { scene.sendPointerEvent(PointerEventType.Scroll, at, scrollDelta = Offset(0f, dy)) }; settle()
    }
    /** Writes into the only (or the [n]th) text field on the screen. */
    fun write(text: String, n: Int = 0) {
        onEventThread { nodes.filter { it.config.contains(SemanticsActions.SetText) }[n].config[SemanticsActions.SetText].action!!(AnnotatedString(text)) }; settle()
    }

    fun save(file: File) { file.writeBytes(surface.makeImageSnapshot().encodeToData(EncodedImageFormat.PNG)!!.bytes) }

    override fun close() = onEventThread { scene.close(); surface.close() }
}
