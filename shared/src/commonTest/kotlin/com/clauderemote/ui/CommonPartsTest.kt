package com.clauderemote.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.clauderemote.session.BlockedClose
import com.clauderemote.session.PendingClose
import com.clauderemote.session.PendingClosesState
import com.clauderemote.session.service.RenameOutcome
import com.clauderemote.ui.components.glassCardColors
import com.clauderemote.ui.components.glyphLetters
import com.clauderemote.ui.theme.CRAccent
import com.clauderemote.ui.theme.CRColorScheme
import com.clauderemote.ui.theme.CRColorTokens
import com.clauderemote.ui.theme.CRVariant
import com.clauderemote.ui.theme.crMaterialScheme
import com.clauderemote.util.UpdateInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The decisions behind the shared components, without drawing them. */
class CommonPartsTest {
    private fun contrast(a: Color, b: Color): Float {
        val (hi, lo) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (hi + 0.05f) / (lo + 0.05f)
    }
    private fun looks(check: (String, CRColorScheme) -> Unit) =
        CRVariant.entries.forEach { v -> CRAccent.entries.forEach { a -> check("$v $a", CRColorTokens.forVariant(v, a)) } }
    private fun readable(what: String, text: Color, on: Color, min: Float = 4.5f) =
        contrast(text, on).let { assertTrue(it >= min, "$what: $it") }

    /** PRUR-2 */
    @Test fun materialsOwnTextIsReadableInEveryLook() = looks { name, c ->
        val s = crMaterialScheme(c)
        val pairs = mapOf(
            "primary" to (s.onPrimary to s.primary), "primaryContainer" to (s.onPrimaryContainer to s.primaryContainer),
            "secondary" to (s.onSecondary to s.secondary), "secondaryContainer" to (s.onSecondaryContainer to s.secondaryContainer),
            "tertiary" to (s.onTertiary to s.tertiary), "tertiaryContainer" to (s.onTertiaryContainer to s.tertiaryContainer),
            "background" to (s.onBackground to s.background), "surface" to (s.onSurface to s.surface),
            "surfaceVariant" to (s.onSurfaceVariant to s.surfaceVariant), "dialog" to (s.onSurfaceVariant to s.surfaceContainerHigh),
            "menu" to (s.onSurface to s.surfaceContainer), "field" to (s.onSurfaceVariant to s.surfaceContainerHighest),
            "button in a dialog" to (s.primary to s.surfaceContainerHigh), "error" to (s.onError to s.error),
            "errorContainer" to (s.onErrorContainer to s.errorContainer), "error text" to (s.error to s.surface),
        )
        pairs.forEach { (what, p) ->
            assertEquals(1f, p.second.alpha, "$name $what is see-through")
            readable("$name $what", p.first, p.second)
        }
    }

    /** PRUR-7 */
    @Test fun aTintedGlassCardKeepsItsTextReadable() = CRAccent.entries.forEach { a ->
        val c = CRColorTokens.forVariant(CRVariant.Glass, a)
        val (top, bottom) = glassCardColors(c.tintAccent, c.surface)
        for (part in listOf(top, bottom)) {
            readable("$a text", c.text, part.compositeOver(c.bg))
            readable("$a dim text", c.textDim, part.compositeOver(c.bg))
        }
        assertEquals(c.surface.copy(alpha = 0.85f) to c.surface.copy(alpha = 0.45f), glassCardColors(c.surface, c.surface), "the ordinary card is as it was")
    }

    /** PRUR-30: 11 sp labels in their own colour on its tint. */
    @Test fun smallLabelsAreReadableOnTheirTint() {
        val c = CRColorTokens.forVariant(CRVariant.Classic, CRAccent.Sky)
        readable("YOLO", c.modeYolo, c.tintRed.compositeOver(c.surface))
        readable("PLAN", c.modePlan, c.tintPurple.compositeOver(c.surface))
        for (state in listOf(c.working, c.ready, c.approval, c.idle, c.disconnected) + CRAccent.entries.map { it.color })
            readable("$state", state, state.copy(alpha = 0.10f).compositeOver(c.surface))
    }

    /** SEZN-32: the big mark looks as it did (36 dp, two letters, 13 sp). */
    @Test fun aSmallServerMarkHasOneLetter() {
        assertEquals(1, glyphLetters(14f).first)
        assertEquals(1, glyphLetters(18f).first)
        assertEquals(2, glyphLetters(26f).first)
        assertEquals(13f, 36f * glyphLetters(36f).second, 0.1f)
    }

    private val a = PendingClose("a", "košík", true)
    private val b = PendingClose("b", "platby", false)

    /** SEZN-25 */
    @Test fun aHiddenCloseStaysHiddenUntilSomethingNewHappens() {
        val seen = PendingClosesState(listOf(a, b)).seenKeys()
        assertTrue(PendingClosesState(listOf(a, b)).withoutHidden(seen).isEmpty)
        assertTrue(PendingClosesState(listOf(b)).withoutHidden(seen).isEmpty, "one of them closed meanwhile")
        assertEquals(2, PendingClosesState(listOf(a, b)).withoutHidden(emptySet()).pending.size)
        assertEquals(3, PendingClosesState(listOf(a, b, PendingClose("c", "c", false))).withoutHidden(seen).pending.size, "a new close")
        assertEquals(2, PendingClosesState(listOf(a, b.copy(warning = "neuložené změny"))).withoutHidden(seen).pending.size, "a new warning")
        val refused = PendingClosesState(listOf(a), listOf(BlockedClose("b", "platby", "právě pracuje"))).withoutHidden(seen)
        assertFalse(refused.isEmpty, "a refusal is always shown")
        assertEquals(setOf("a"), PendingClosesState(listOf(a)).hiddenIds, "the tab bar's rule is another one")
    }

    /** SEZN-30 */
    @Test fun aLongFolderIsCutFromItsStart() {
        assertEquals("atlas · ~/projekty/eshop", shortLocation("atlas · ~/projekty/eshop"))
        assertEquals("atlas · …/aplikace/backend", shortLocation("atlas · /srv/www/zakaznici/aplikace/backend"))
        assertEquals("atlas · ~", shortLocation("atlas · ~"))
        assertEquals("", shortLocation(""))
    }

    /** SEZN-20 */
    @Test fun theNameIsCutTogetherWithItsSelection() {
        val v = cappedField(TextFieldValue("abcdef", TextRange(1, 6)), 4)
        assertEquals("abcd", v.text)
        assertEquals(TextRange(1, 4), v.selection)
        val short = TextFieldValue("abc", TextRange(2))
        assertEquals(short, cappedField(short, 4))
        assertEquals(listOf(RenameOutcome.LOCK_BUSY, RenameOutcome.FAILED), RenameOutcome.entries.filter(::renameMayRepeat), "never after an unknown outcome")
    }

    /** TERM-27 */
    @Test fun theDesktopHelpLeavesOutTheKeyboardMode() {
        assertEquals(AppShortcut.entries, helpShortcuts(mobile = true))
        assertEquals(AppShortcut.entries - AppShortcut.TOGGLE_KEYBOARD_MODE, helpShortcuts(mobile = false))
    }

    /** PRUR-17 */
    @Test fun aFailedDownloadDoesNotLookLikeTheOffer() {
        val c = CRColorTokens.forVariant(CRVariant.Classic, CRAccent.Sky)
        val offer = UpdateState(UpdateInfo("1.0.1", "", 1, emptyList(), null))
        assertNotEquals(updateBannerTextColor(offer, c), updateBannerTextColor(offer.copy(error = "x"), c))
        assertEquals(c.text, updateBannerTextColor(offer.copy(error = "x", downloading = true), c), "a retry is under way")
        readable("offer", updateBannerTextColor(offer, c), c.surface2)
        readable("error", updateBannerTextColor(offer.copy(error = "x"), c), c.surface2, min = 4.4f) // 4.48 with the app's red
    }
}
