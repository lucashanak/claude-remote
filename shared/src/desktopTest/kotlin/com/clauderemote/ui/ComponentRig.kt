package com.clauderemote.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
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
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Surface
import kotlin.coroutines.ContinuationInterceptor

/** A drawn piece of UI that a test finds by its semantics (every layer, dialogs too) and drives by clicks and keys. */
@OptIn(InternalComposeUiApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
internal class ComponentRig private constructor(private val scene: androidx.compose.ui.scene.ComposeScene, private val owners: List<SemanticsOwner>, private val surface: Surface) {
    private var time = 0L

    suspend fun frames(n: Int = 10) = repeat(n) {
        time += 100_000_000L
        surface.canvas.clear(0)
        scene.render(surface.canvas.asComposeCanvas(), time)
        delay(4)
    }

    fun nodes(merged: Boolean = true): List<SemanticsNode> = owners.toList().flatMap { it.getAllSemanticsNodes(mergingEnabled = merged) }
    fun texts(): List<String> = nodes(false).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
    private fun SemanticsNode.says(label: String) = config.getOrNull(SemanticsProperties.Text).orEmpty().any { label in it.text } ||
        config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { label in it }
    fun all(label: String, merged: Boolean = true) = nodes(merged).filter { it.says(label) }
    fun node(label: String, merged: Boolean = true): SemanticsNode = all(label, merged).firstOrNull() ?: error("nothing says '$label': ${texts()}")
    fun box(label: String): Rect = node(label, merged = false).boundsInRoot

    suspend fun click(label: String) {
        val n = all(label).firstOrNull { it.config.contains(SemanticsActions.OnClick) } ?: error("nothing to click says '$label': ${texts()}")
        check(SemanticsProperties.Disabled !in n.config) { "'$label' is disabled" }
        n.config[SemanticsActions.OnClick].action!!.invoke()
        frames()
    }

    fun field(): SemanticsNode = nodes().single { it.config.contains(SemanticsActions.SetText) }
    suspend fun type(text: String) { field().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(text)); frames() }

    suspend fun press(key: Key, shift: Boolean = false) {
        for (type in listOf(KeyEventType.KeyDown, KeyEventType.KeyUp)) scene.sendKeyEvent(KeyEvent(key, type, isShiftPressed = shift))
        frames()
    }

    /** A real tap on the first character of [part] of a drawn text: a link has no node of its own to click. */
    suspend fun tapText(part: String) {
        val node = nodes(false).first { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { part in it.text } }
        val layouts = ArrayList<androidx.compose.ui.text.TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        val layout = layouts.single()
        val at = layout.getBoundingBox(layout.layoutInput.text.text.indexOf(part) + 1).center + node.positionInRoot
        scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Press, at)
        frames(1)
        scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Release, at)
        frames()
    }

    fun pixels(): Bitmap = surface.makeImageSnapshot().use { Bitmap.makeFromImage(it) }

    companion object {
        fun run(width: Int = 400, height: Int = 800, font: Float = 1f, look: AppearanceState = AppearanceState(), content: @Composable () -> Unit, test: suspend ComponentRig.() -> Unit): Unit =
            runOn(kotlin.coroutines.EmptyCoroutineContext, width, height, font, look, content, test)

        /** [on] = `Dispatchers.Main` where state changes on other threads while the rig looks: Compose sends its apply notifications there. */
        fun runOn(
            on: kotlin.coroutines.CoroutineContext, width: Int, height: Int, font: Float, look: AppearanceState,
            content: @Composable () -> Unit, test: suspend ComponentRig.() -> Unit,
        ): Unit = runBlocking(on) {
            val owners = mutableListOf<SemanticsOwner>()
            val platform = object : PlatformContext by PlatformContext.Empty {
                override val windowInfo = object : WindowInfo {
                    override val isWindowFocused = true
                    override val containerSize = IntSize(width, height)
                }
                override val semanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
                    override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) { owners += semanticsOwner }
                    override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) { owners -= semanticsOwner }
                    override fun onSemanticsChange(semanticsOwner: SemanticsOwner) {}
                    override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) {}
                }
            }
            val scene = CanvasLayersComposeScene(
                Density(1f, font), size = IntSize(width, height), coroutineContext = coroutineContext[ContinuationInterceptor]!!,
                composeSceneContext = object : ComposeSceneContext { override val platformContext = platform },
            )
            val surface = Surface.makeRasterN32Premul(width, height)
            try {
                scene.setContent { CRTheme(look) { content() } }
                ComponentRig(scene, owners, surface).apply { frames(); test() }
            } finally {
                scene.close(); surface.close()
            }
        }
    }
}
