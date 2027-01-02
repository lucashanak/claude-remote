package com.clauderemote.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.WindowInfo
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
import com.clauderemote.ui.components.DesktopWindowing
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Surface
import kotlin.coroutines.ContinuationInterceptor

/**
 * A screen driven through its semantics, dialogs included (ImageComposeScene hides the semantics of its layers), on a
 * clock that moves only with [frames].
 *
 * It runs on the event thread, as the app does: snapshots are applied there, and a scene on another thread now and then never
 * drew the second of two quick changes.
 */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
internal class SceneRig private constructor(private val w: Int, private val h: Int, private val scene: androidx.compose.ui.scene.ComposeScene, private val owners: List<SemanticsOwner>) {
    private val surface = Surface.makeRasterN32Premul(w, h)
    private var time = 0L

    /** The window made [width] x [height], no larger than it started. */
    suspend fun resize(width: Int, height: Int) {
        scene.size = IntSize(width, height)
        frames(20)
    }

    /** What is drawn now, cut to the window, as a PNG into [to]. */
    fun png(to: java.io.File) {
        val size = scene.size!!
        surface.makeImageSnapshot(org.jetbrains.skia.IRect.makeWH(size.width, size.height))!!.use { image ->
            to.writeBytes(image.encodeToData()!!.bytes)
        }
    }

    /** [n] frames of [stepMs] each; the short real pause lets reads on other threads come back. */
    suspend fun frames(n: Int = 12, stepMs: Long = 100) = repeat(n) {
        time += stepMs * 1_000_000
        scene.render(surface.canvas.asComposeCanvas(), time)
        delay(3)
    }

    /** Frames until [text] is on screen: what comes from a read on another thread takes as long as the machine lets it. */
    suspend fun awaitShown(text: String, timeoutMs: Long = 10_000) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (!shows(text)) { check(System.nanoTime() < end) { "'$text' did not come" }; frames(1) }
    }

    fun nodes(): List<SemanticsNode> = owners.toList().flatMap { it.getAllSemanticsNodes(mergingEnabled = true) }

    private fun SemanticsNode.words(): List<String> = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
        listOfNotNull(config.getOrNull(SemanticsProperties.EditableText)?.text) + config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()

    fun shows(text: String): Boolean = nodes().any { n -> n.words().any { text in it } }

    fun find(label: String): List<SemanticsNode> = nodes().filter { n -> n.words().any { label in it } }

    fun enabled(label: String): Boolean = find(label).last { it.config.contains(SemanticsActions.OnClick) }.config.getOrNull(SemanticsProperties.Disabled) == null

    /** Presses the [index]-th control (negative: from the end) whose text or description contains [label]. */
    suspend fun click(label: String, index: Int = 0) {
        val all = find(label).filter { it.config.contains(SemanticsActions.OnClick) }
        val n = all.getOrNull(if (index < 0) all.size + index else index) ?: error("nothing to click says '$label'")
        check(SemanticsProperties.Disabled !in n.config) { "'$label' is disabled" }
        n.config[SemanticsActions.OnClick].action!!.invoke()
        frames()
    }

    suspend fun type(text: String, index: Int = 0) {
        nodes().filter { it.config.contains(SemanticsActions.SetText) }[index].config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(text))
        frames()
    }

    fun pointer(type: PointerEventType, at: Offset) { scene.sendPointerEvent(type, at) }

    fun key(key: Key, type: KeyEventType) { scene.sendKeyEvent(KeyEvent(key, type)) }

    companion object {
        fun run(w: Int = 500, h: Int = 1600, content: @Composable () -> Unit, act: suspend SceneRig.() -> Unit) = runBlocking(kotlinx.coroutines.Dispatchers.Main) {
            val owners = mutableListOf<SemanticsOwner>()
            val platform = object : PlatformContext by PlatformContext.Empty {
                override val windowInfo = object : WindowInfo {
                    override val isWindowFocused = true
                    override val containerSize = IntSize(w, h)
                }
                override val semanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
                    override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) { owners += semanticsOwner }
                    override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) { owners -= semanticsOwner }
                    override fun onSemanticsChange(semanticsOwner: SemanticsOwner) {}
                    override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) {}
                }
            }
            val was = DesktopWindowing.inWindowSurfaces
            DesktopWindowing.inWindowSurfaces = true
            val scene = CanvasLayersComposeScene(Density(1f), size = IntSize(w, h), coroutineContext = coroutineContext[ContinuationInterceptor]!!, composeSceneContext = object : ComposeSceneContext {
                override val platformContext = platform
            })
            try {
                scene.setContent { CRTheme(AppearanceState()) { content() } }
                val rig = SceneRig(w, h, scene, owners)
                rig.frames()
                rig.act()
            } finally {
                scene.close()
                DesktopWindowing.inWindowSurfaces = was
            }
        }
    }
}
