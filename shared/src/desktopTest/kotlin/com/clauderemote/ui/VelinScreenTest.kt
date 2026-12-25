package com.clauderemote.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.SessionActivity
import com.clauderemote.session.service.JarvisAlert
import com.clauderemote.session.service.JarvisAlertKind
import com.clauderemote.session.service.JarvisFeed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import com.clauderemote.ui.GalleryData as D

class VelinScreenTest {
    private val rig = GalleryRig(D.servers)
    private var openSeq by mutableStateOf(0)
    private val notices = mutableListOf<String>()
    private val replies = VelinReplies(CoroutineScope(Dispatchers.Unconfined))
    private var open by mutableStateOf(true)

    @AfterTest fun tearDown() = rig.close()

    private fun velin(
        tabs: List<ClaudeSession> = D.sessions, act: Map<String, SessionActivity> = D.activities, tab: VelinTab = VelinTab.PREHLED,
        loading: Boolean = false, h: Int = 1600, body: suspend SceneRig.() -> Unit,
    ) {
        rig.show(tabs, act)
        SceneRig.run(h = h, content = {
            if (open) VelinScreen(tabs, emptyList(), loading, rig.orch, emptyMap(), {}, {}, {}, {}, {}, null, initialTab = tab, openSeq = openSeq, replies = replies, onNotice = { notices += it })
        }, act = body)
    }

    @Test fun aHalfWrittenAnswerSurvivesAnotherTab() = velin(tab = VelinTab.CEKA) {
        type("rozepsaná odpověď")
        click("Přehled")
        assertFalse(shows("rozepsaná odpověď"))
        click("Čeká")
        assertTrue(shows("rozepsaná odpověď"))
    }

    /** VELI-8 */
    @Test fun aHalfWrittenAnswerSurvivesLeavingTheVelin() = velin(tab = VelinTab.CEKA) {
        type("rozepsaná odpověď")
        open = false
        frames()
        assertFalse(shows("rozepsaná odpověď"))
        open = true
        frames()
        assertTrue(shows("rozepsaná odpověď"))
    }

    @Test fun openingTheVelinAgainShowsTheAskedTabEvenWhenItIsTheSame() = velin(tab = VelinTab.CEKA) {
        click("Přehled")
        frames()
        assertFalse(shows("Podržet pro schválení"), "the user's own choice stays")
        openSeq++
        frames()
        assertTrue(shows("Podržet pro schválení"))
    }

    @Test fun anAlertOfAGoneSessionSaysSo() {
        val alert = JarvisAlert("a1", JarvisAlertKind.INFO, D.now, D.now, "Mapy jsou hotové.", "claude-atlas-mapy--dlazdice", D.atlas.id)
        GalleryRig.flow<JarvisFeed>(rig.orch.jarvisAlerts.state).value = JarvisFeed(alive = true, serverId = D.atlas.id, pending = listOf(alert))
        velin(tab = VelinTab.JARVIS) { click("Mapy jsou hotové.") }
        assertEquals(listOf("Session dlazdice už neběží"), notices)
        velin(tab = VelinTab.JARVIS, loading = true) { click("Mapy jsou hotové.") }
        assertEquals("Seznam sessions se ještě načítá, zkus to za chvíli", notices.last())
    }

    @Test fun theIdleRowsFoldBack() {
        val tabs = listOf("a1", "a2", "a3").map { D.session(it, D.atlas, "~/projekty/mapy", "mapa $it") } + D.session("w", D.atlas, "~/projekty/mapy", "pracuje")
        velin(tabs, tabs.associate { it.id to if (it.id == "w") SessionActivity.WORKING else SessionActivity.IDLE }) {
            assertFalse(shows("mapa a1"))
            click("3 nečinné")
            assertTrue(shows("mapa a1"))
            click("skrýt nečinné")
            assertFalse(shows("mapa a1"))
        }
    }

    @Test fun aWaitingRowLeadsToItsOwnCard() {
        // GalleryRig.show: the i-th waiting session waits (i + 1) × 130 s, every (3n + 1)-th for a question.
        val order = D.manySessions.filter { D.manyActivities[it.id] == SessionActivity.APPROVAL_NEEDED }.withIndex()
            .sortedWith(compareBy({ if (it.index % 3 == 1) 1 else 0 }, { -it.index })).map { it.value.displayLabel }
        velin(D.manySessions, D.manyActivities, h = 900) {
            click(order[2])
            assertTrue(shows(order[2]), "$order")
            assertFalse(shows(order[0]), "scrolled past the first card: $order")
        }
    }

    @Test fun aLongCommandCanBeReadWhole() {
        val lines = (1..10).joinToString("\n") { "krok $it" }
        SceneRig.run(content = { PromptText("▲", lines) }) {
            click("Zobrazit celé")
            assertFalse(shows("Zobrazit celé"), "all of it is on screen")
        }
        SceneRig.run(content = { PromptText("▲", "ls", cut = true) }) {
            assertFalse(shows("Zobrazit celé"))
            assertTrue(shows("zkráceno, celé v terminálu"))
        }
    }

    // ── hold to approve ───────────────────────────────────────────────────────────────────────────────────────

    private fun hold(body: suspend SceneRig.(count: () -> Int) -> Unit) {
        var confirmed = 0
        SceneRig.run(content = { Box { HoldToConfirmButton("Podržet pro schválení", true) { confirmed++ } } }) { body { confirmed } }
    }

    private val at = Offset(20f, 15f)

    @Test fun onlyAHoldOfTheWholeTimeApproves() = hold { count ->
        pointer(PointerEventType.Press, at)
        frames(1) // the countdown starts with this frame
        frames(14)
        pointer(PointerEventType.Release, at)
        frames(3)
        assertEquals(0, count(), "1.4 s")
        assertTrue(shows("Drž 1,5 s"))
        kotlinx.coroutines.delay(2_100) // the hint stays 2 s of real time
        frames(3)
        assertFalse(shows("Drž 1,5 s"))
        pointer(PointerEventType.Press, at)
        frames(17)
        assertEquals(1, count())
        pointer(PointerEventType.Release, at)
        frames(20)
        assertEquals(1, count())
        assertFalse(shows("Drž 1,5 s"), "nothing was let go too early")
    }

    @Test fun theKeyboardHoldsTheSameWay() = hold { count ->
        nodes().first { it.config.contains(SemanticsActions.RequestFocus) }.config[SemanticsActions.RequestFocus].action!!.invoke()
        frames(2)
        key(Key.Spacebar, KeyEventType.KeyDown)
        frames(3)
        key(Key.Spacebar, KeyEventType.KeyUp)
        frames(20)
        assertEquals(0, count(), "a short press")
        repeat(17) { key(Key.Enter, KeyEventType.KeyDown); frames(1) } // as a held key repeats
        assertEquals(1, count())
        key(Key.Enter, KeyEventType.KeyUp)
    }

    @Test fun aScreenReaderHasAButtonWithTheLongPressAction() = hold { count ->
        val n = nodes().single { it.config.contains(SemanticsActions.OnLongClick) }
        assertEquals(androidx.compose.ui.semantics.Role.Button, n.config.getOrNull(SemanticsProperties.Role))
        assertEquals("Podržet pro schválení", n.config[SemanticsActions.OnLongClick].label)
        n.config[SemanticsActions.OnLongClick].action!!.invoke()
        assertEquals(1, count())
    }
}
