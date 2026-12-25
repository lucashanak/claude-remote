package com.clauderemote.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.scene.ComposeScene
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
import org.jetbrains.skia.Surface
import kotlin.coroutines.ContinuationInterceptor

/** Draws [content] off screen at density 1 and lets a test work it by what it says (semantics) or by coordinates. */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
internal fun formScene(w: Int, h: Int, font: Float = 1f, content: @Composable () -> Unit, act: suspend FormStage.() -> Unit) = runBlocking {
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
    val surface = Surface.makeRasterN32Premul(w, h)
    val scene = CanvasLayersComposeScene(
        Density(1f, font), size = IntSize(w, h), coroutineContext = coroutineContext[ContinuationInterceptor]!!,
        composeSceneContext = object : ComposeSceneContext { override val platformContext = platform },
    )
    try {
        scene.setContent { CRTheme(AppearanceState()) { content() } }
        FormStage(scene, surface, owners).run { frames(14); act() }
    } finally {
        scene.close()
        surface.close()
    }
}

@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
internal class FormStage(private val scene: ComposeScene, private val surface: Surface, private val owners: List<SemanticsOwner>) {
    private var time = 0L

    /** 100 ms of animation each; the short real pause lets work on other threads come back. */
    suspend fun frames(n: Int) = repeat(n) { time += 100_000_000L; scene.render(surface.canvas.asComposeCanvas(), time); delay(8) }

    private fun nodes(merged: Boolean = true): List<SemanticsNode> = owners.toList().flatMap { it.getAllSemanticsNodes(mergingEnabled = merged) }

    private fun SemanticsNode.says(label: String) =
        config.getOrNull(SemanticsProperties.Text).orEmpty().any { label in it.text } ||
            config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { label in it }

    fun shows(label: String): Boolean = nodes(merged = false).any { it.says(label) }

    /** The control (or else the text) that says [label], as much of it as is not clipped away. */
    fun bounds(label: String): Rect = find(label).boundsInRoot

    fun find(label: String): SemanticsNode = nodes().filter { it.says(label) }
        .sortedBy { n -> n.config.getOrNull(SemanticsProperties.Text)?.none { it.text == label } ?: true } // "Auto" before "Auto-accept"
        .let { all -> all.firstOrNull { SemanticsActions.OnClick in it.config } ?: all.firstOrNull() ?: error("nothing says '$label'") }

    fun enabled(label: String): Boolean = SemanticsProperties.Disabled !in find(label).config

    suspend fun click(label: String) {
        val node = nodes().lastOrNull { it.says(label) && SemanticsActions.OnClick in it.config } ?: error("nothing to click says '$label'")
        check(SemanticsProperties.Disabled !in node.config) { "'$label' is disabled" }
        node.config[SemanticsActions.OnClick].action!!.invoke()
        frames(12)
    }

    suspend fun tap(x: Float, y: Float) {
        val at = Offset(x, y)
        for (type in listOf(PointerEventType.Move, PointerEventType.Press, PointerEventType.Release)) scene.sendPointerEvent(type, at)
        frames(3)
    }

    /** The text field labelled [label] (null = the first one). */
    private fun field(label: String?): SemanticsNode =
        nodes().firstOrNull { SemanticsActions.SetText in it.config && (label == null || it.says(label)) } ?: error("no field '$label'")

    suspend fun type(text: String, label: String? = null) {
        field(label).config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(text))
        frames(6)
    }

    suspend fun imeAction(label: String? = null) {
        field(label).config[SemanticsActions.OnImeAction].action!!.invoke()
        frames(6)
    }

    /** How far the first scrolled column is. */
    fun scrolled(): Float = nodes(merged = false).firstNotNullOf { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) }.value()

    fun drawnText(label: String? = null): String = field(label).config[SemanticsProperties.EditableText].text

    fun focused(label: String? = null): Boolean = field(label).config.getOrNull(SemanticsProperties.Focused) == true
}
