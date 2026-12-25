package com.clauderemote.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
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
import com.clauderemote.ui.theme.ClaudeRemoteTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Surface
import kotlin.coroutines.ContinuationInterceptor

/**
 * A scene whose controls can be found, measured, pressed and typed into (ImageComposeScene hides the semantics). Sizes
 * are in dp: the density is 1. Dialogs are layers of it only with `DesktopWindowing.inWindowSurfaces` on.
 */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
internal class UiScene private constructor(private val scene: androidx.compose.ui.scene.ComposeScene, private val surface: Surface, private val owners: List<SemanticsOwner>) {
    private var time = 0L

    /** [n] frames of 100 ms of animation each; delays in the code under test run in real time. */
    suspend fun frames(n: Int = 10) = repeat(n) {
        time += 100_000_000L
        scene.render(surface.canvas.asComposeCanvas(), time)
        delay(5)
    }

    private fun nodes(merged: Boolean): List<SemanticsNode> = owners.toList().flatMap { it.getAllSemanticsNodes(merged) }

    private fun SemanticsNode.says(label: String) = config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } ||
        label in config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()

    /** Bounds of the text or description that is exactly [label], not cut by what scrolls around it; null = not there. */
    fun find(label: String): Rect? = nodes(merged = false).firstOrNull { it.says(label) }?.let {
        Rect(it.positionInRoot.x, it.positionInRoot.y, it.positionInRoot.x + it.size.width, it.positionInRoot.y + it.size.height)
    }

    fun bounds(label: String): Rect = find(label) ?: error("'$label' is not on the screen: ${texts()}")

    fun texts(): List<String> = nodes(merged = false).flatMap { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }

    private fun button(label: String): SemanticsNode =
        nodes(merged = true).firstOrNull { it.says(label) && SemanticsActions.OnClick in it.config } ?: error("nothing to press says '$label': ${texts()}")

    fun enabled(label: String): Boolean = SemanticsProperties.Disabled !in button(label).config

    fun buttonBounds(label: String): Rect = button(label).let { Rect(it.positionInRoot.x, it.positionInRoot.y, it.positionInRoot.x + it.size.width, it.positionInRoot.y + it.size.height) }

    suspend fun click(label: String) {
        check(enabled(label)) { "'$label' is disabled" }
        button(label).config[SemanticsActions.OnClick].action!!.invoke()
        frames()
    }

    /** The text field with the focus in the topmost layer, else the first one. */
    fun field(): SemanticsNode = nodes(merged = true).filter { SemanticsActions.SetText in it.config }
        .let { all -> all.lastOrNull { it.config.getOrNull(SemanticsProperties.Focused) == true } ?: all.firstOrNull() } ?: error("no text field")
    fun fieldText(): String = field().config[SemanticsProperties.EditableText].text

    fun fieldTexts(): List<String> = nodes(merged = true).mapNotNull { it.config.getOrNull(SemanticsProperties.EditableText)?.text }

    /** Types [text] as the keyboard would: over the selection. */
    suspend fun type(text: String) { field().config[SemanticsActions.InsertTextAtCursor].action!!.invoke(AnnotatedString(text)); frames() }
    suspend fun focusField() { field().config[SemanticsActions.OnClick].action!!.invoke(); frames() }

    suspend fun key(key: Key): Boolean {
        val used = scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
        scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
        frames()
        return used
    }

    companion object {
        fun run(w: Int, h: Int, font: Float = 1f, content: @Composable () -> Unit, act: suspend UiScene.() -> Unit) = runBlocking {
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
                scene.setContent { CRTheme(AppearanceState()) { ClaudeRemoteTheme(darkTheme = true) { Box(Modifier.fillMaxSize()) { content() } } } }
                UiScene(scene, surface, owners).apply { frames() }.act()
            } finally {
                scene.close()
                surface.close()
            }
        }
    }
}
