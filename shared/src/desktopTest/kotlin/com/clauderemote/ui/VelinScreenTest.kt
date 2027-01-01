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

    // ── what an answer leaves behind ──────────────────────────────────────────────────────────────────────────

    /** K3-2: the screen tells the replies what still waits. */
    @Test fun theResultOfAnAnswerGoesWithItsPrompt() = velin(tab = VelinTab.CEKA) {
        click("Zamítnout")
        frames(30)
        assertTrue(replies.outcomes.values.single() is ReplyOutcome.Refused, "no server is connected here: ${replies.outcomes.toMap()}")
        assertTrue(shows((replies.outcomes.values.single() as ReplyOutcome.Refused).why.message), "on its card")
        // another session stops waiting: the first card still waits for the same thing
        GalleryRig.flow<Map<String, SessionActivity>>(rig.orch.sessionActivities).value = D.activities + ("s5" to SessionActivity.WORKING)
        frames()
        assertTrue(shows((replies.outcomes.values.single() as ReplyOutcome.Refused).why.message), "still on its card")
        GalleryRig.flow<Map<String, SessionActivity>>(rig.orch.sessionActivities).value = emptyMap()
        frames()
        assertFalse(shows("Zamítnout"))
        assertEquals(emptyMap(), replies.outcomes.toMap())
    }

    // ── Jarvis' proposals ─────────────────────────────────────────────────────────────────────────────────────

    private fun SceneRig.top(label: String) = find(label).first().positionInRoot.y

    /** VELI-13 */
    @Test fun waitingProposalsStandAboveTheSettings() {
        GalleryRig.flow<JarvisFeed>(rig.orch.jarvisAlerts.state).value = JarvisFeed(alive = true, serverId = D.atlas.id)
        velin(tab = VelinTab.JARVIS) {
            awaitShown("Zahodit")
            frames(40)
            assertTrue(top("Zahodit") < top("Rušit"), "${top("Zahodit")} / ${top("Rušit")}")
            click("Zahodit")
            frames(40)
            assertTrue(shows("Zahodit"), "the server did not take it")
            assertTrue(top("stav ověř obnovením") < top("Zahodit"), "what became of it is by the proposals")
            assertEquals(1, find("stav ověř obnovením").size)
            click("Jen blokující")
            frames(40)
            assertTrue(shows("Zahodit"))
            assertTrue(top("stav ověř obnovením") > top("Zahodit"), "what became of the mode is by the mode")
        }
    }

    /** On a phone lying on its side the conversation stands beside, and a proposal shows with its buttons. */
    @Test fun aProposalIsWholeOnAPhoneLyingOnItsSide() {
        val tabs = D.sessions + D.jarvis
        rig.show(tabs, D.activities)
        GalleryRig.flow<JarvisFeed>(rig.orch.jarvisAlerts.state).value = JarvisFeed(alive = true, serverId = D.atlas.id)
        SceneRig.run(852, 393, content = {
            VelinScreen(tabs, emptyList(), false, rig.orch, emptyMap(), {}, {}, {}, {}, {}, null, initialTab = VelinTab.JARVIS, replies = replies)
        }) {
            awaitShown("Zahodit")
            frames(40)
            val upper = nodes().filter { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }.minBy { it.positionInRoot.x }
            assertTrue(upper.size.width < 426, "beside the conversation: ${upper.size}")
            val button = find("Zahodit").first()
            assertTrue(button.positionInRoot.y + button.size.height <= upper.positionInRoot.y + upper.size.height, "${button.boundsInRoot} in ${upper.boundsInRoot}")
            assertTrue(button.boundsInRoot.height >= button.size.height, "cut off: ${button.boundsInRoot}")
        }
    }

    /** VELI-13: standing up, the conversation below keeps at least the other half. */
    @Test fun theUpperPartTakesHalfOfTheHeightAtMost() {
        for ((w, h) in listOf(393 to 852, 500 to 1600)) {
            val tabs = D.sessions + D.jarvis
            rig.show(tabs, D.activities)
            GalleryRig.flow<JarvisFeed>(rig.orch.jarvisAlerts.state).value = JarvisFeed(alive = true, serverId = D.atlas.id)
            SceneRig.run(w, h, content = {
                VelinScreen(tabs, emptyList(), false, rig.orch, emptyMap(), {}, {}, {}, {}, {}, null, initialTab = VelinTab.JARVIS, replies = replies)
            }) {
                awaitShown("Zahodit")
                frames(40)
                val upper = nodes().filter { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }.minBy { it.positionInRoot.y }
                val room = h - 8 - upper.positionInRoot.y
                val height = upper.size.height
                assertTrue(height <= room / 2 + 1, "$w x $h: $height of $room")
                if (h < 1000) assertTrue(height >= room / 2 - 2, "$w x $h: $height of $room, with more to scroll to")
                else assertTrue(height > 400, "all of it, as there is room: $height")
                assertTrue(top("Zahodit") < top("Rušit"))
            }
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
