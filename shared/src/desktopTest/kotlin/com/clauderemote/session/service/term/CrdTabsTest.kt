package com.clauderemote.session.service.term

import com.clauderemote.session.ClaudeInputBox
import com.clauderemote.session.RowSnapshot
import com.clauderemote.session.ScreenStateSnapshot
import com.clauderemote.session.service.crp.codec.CrpSee
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A [CrdTerminals] in memory: what a tab asked of it, and what a test makes it say. */
internal class FakeCrdTerminals : CrdTerminals {
    class Link(val sid: String, val marker: String, val quiet: Boolean, val sink: CrdTermSink, var size: Pair<Int, Int>, private val log: MutableList<String>) :
        CrdTermLink {
        override val phase = MutableStateFlow(TermPhase.IDLE)
        val typed = StringBuffer()
        val replies = StringBuffer()
        @Volatile var subs = 0
        @Volatile var closed = false
        @Volatile var proceeded = 0
        val acks = java.util.concurrent.CopyOnWriteArrayList<Pair<String, Boolean>>()

        var onTyped: () -> Unit = {}

        /** False: every key is refused at once. */
        var takes = true
        val lost = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
        val holds = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val fromUser = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        override fun text(data: String, hold: Boolean, typed: Boolean, lost: () -> Unit): Boolean {
            holds += hold
            fromUser += typed
            if (!takes) return false
            this.lost += lost; this.typed.append(data); onTyped()
            return true
        }
        override fun bytes(data: ByteArray, hold: Boolean, typed: Boolean, lost: () -> Unit) = text(String(data), hold, typed, lost)
        override fun reply(data: ByteArray) { replies.append(String(data)) }
        override fun resize(cols: Int, rows: Int) { size = cols to rows }
        override fun shown(on: Boolean) {
            if (on) subs++
            log += "$sid ${if (on) "SUB" else "UNSUB"}${if (quiet) " quiet" else ""}"
            phase.value = if (on) TermPhase.LOCKED else TermPhase.IDLE
        }
        override fun proceed() { proceeded++ }
        override var leaving = false
        override fun close() { closed = true; log += "$sid close" }
        override fun unsure(): String = "tajne"
        fun notice(n: TermNotice) = sink.notice(n)
        fun arrived() = sink.arrived()

        fun out(text: String) = out(text.toByteArray(), text)
        fun out(data: ByteArray, name: String) = sink.output(data) { acks += name to it }
        fun end(state: String?, reason: String? = null) { phase.value = TermPhase.DEAD; sink.ended(state, reason) }
    }

    @Volatile var up = true
    val links = java.util.concurrent.CopyOnWriteArrayList<Link>()
    val log = java.util.concurrent.CopyOnWriteArrayList<String>()
    var asked: (Int) -> Unit = {}
    private var times = 0
    override fun ready(serverId: String): Boolean { asked(++times); return up }
    override var onReady: ((String) -> Unit)? = null
    override fun attach(serverId: String, sid: String, marker: String, cols: Int, rows: Int, quiet: Boolean, sink: CrdTermSink): CrdTermLink =
        Link(sid, marker, quiet, sink, cols to rows, log).also { links += it }
}

@OptIn(ExperimentalCoroutinesApi::class)
class CrdTabsTest {
    private inner class Rig(scope: TestScope) : CrdTabsHost {
        val crd = FakeCrdTerminals()
        var active: String? = "a"
        val names = mutableMapOf("a" to "s-a", "b" to "s-b")
        val screen = StringBuilder()
        val toSsh = mutableListOf<String>()
        val gone = mutableListOf<String>()
        val sshClosed = mutableListOf<String>()
        var ssh = true
        /** False: the SSH shell still has input to write. */
        var written = true
        /** Null = the emulator works everything in at once; else the callbacks wait here. */
        var slow: MutableList<(Boolean) -> Unit>? = null
        val tabs = CrdTabs({ crd }, this, scope.backgroundScope) { scope.testScheduler.currentTime }

        override fun activeTab() = active
        override fun serverOf(sessionId: String) = "srv"
        override fun tmuxNameOf(sessionId: String) = names[sessionId]
        override fun markerOf(tmuxName: String) = "m-$tmuxName"
        override fun sizeOf(sessionId: String) = 80 to 24
        override fun output(sessionId: String, text: String, processed: (Boolean) -> Unit) {
            screen.append(text)
            slow?.add(processed) ?: processed(true)
        }
        var screen16: ScreenStateSnapshot? = null
        var onScreen: () -> Unit = {}
        var dialog = false
        override fun dialogKnown(sessionId: String) = dialog
        override suspend fun screen(sessionId: String): ScreenStateSnapshot? { onScreen(); return screen16 }
        val settledAsked = mutableListOf<String>()
        override fun sshSettled(sessionId: String): Boolean { settledAsked += sessionId; return ssh }
        override fun endSshInput(sessionId: String) = written
        var waits = "input"
        override fun sshWaits(sessionId: String) = waits
        override fun closeSsh(sessionId: String) { sshClosed += sessionId }
        override fun toSsh(sessionId: String) { toSsh += sessionId }
        override fun gone(sessionId: String) { gone += sessionId }
        override fun titleOf(sessionId: String) = "T-$sessionId"
        val chat = mutableListOf<String>()
        override fun lostKeys(shownIn: String, what: String, why: String?) { chat += "$shownIn: $what: $why" }

        val link get() = crd.links.last()
        fun shownText() = screen.toString().substringAfterLast(CrdTabs.CLEAR)
        fun bar(id: String = "a") = tabs.bars.value[id]?.text
        fun switchTo(id: String) { active = id; tabs.switched(id) }

        /** The tab has fallen to SSH and its shell is up. */
        fun fallen() {
            tabs.setView(true)
            assertTrue(tabs.attach("a"))
            link.end(null)
            assertEquals(listOf("a"), toSsh)
        }
    }

    private fun rig(block: TestScope.(Rig) -> Unit) = runTest { block(Rig(this)); runCurrent() }

    @Test fun aShellThatStillWritesIsNotLeftForTheImage() = rig { r ->
        r.fallen()
        advanceTimeBy(CrdTabs.FELL_MS + CrdTabs.UP_MS + CrdTabs.WATCH_MS); runCurrent()
        val shadow = r.link
        assertTrue(shadow.quiet)
        r.written = false
        shadow.out("image")
        assertEquals("image" to false, shadow.acks.single())
        assertFalse(r.tabs.holds("a")); assertTrue(shadow.closed); assertEquals(emptyList(), r.sshClosed)
        r.written = true
        advanceTimeBy(CrdTabs.UP_MS + 2 * CrdTabs.WATCH_MS); runCurrent()
        assertTrue(r.link !== shadow, "it looks again by itself")
        r.link.out("image")
        assertTrue(r.tabs.holds("a")); assertEquals(listOf("a"), r.sshClosed)
    }

    /** Finding out whether the typed input landed takes a second: it starts when the user leaves, and not while he types. */
    @Test fun aTabThatIsLeftFindsOutWhetherItsInputLanded() = rig { r ->
        r.fallen()
        repeat(30) { r.tabs.typed("a"); advanceTimeBy(2_000); runCurrent() }
        assertEquals(emptyList(), r.settledAsked)
        r.switchTo("b")
        assertEquals(listOf("a"), r.settledAsked)
    }

    @Test fun onlyTheTerminalOnTheDisplayHoldsAGen() = rig { r ->
        assertTrue(r.tabs.attach("a")); assertTrue(r.tabs.attach("b"))
        assertEquals(emptyList(), r.crd.log.toList(), "the terminal view is not shown yet")
        r.tabs.setView(true)
        assertEquals(listOf("s-a SUB"), r.crd.log.toList())
        r.tabs.setView(false) // the chat
        assertEquals("s-a UNSUB", r.crd.log.last())
        r.tabs.setView(true)
        r.tabs.setHidden(true)
        assertEquals("s-a UNSUB", r.crd.log.last(), "at once, without a grace")
        val image = r.screen.length
        r.tabs.setHidden(false)
        assertEquals("s-a SUB", r.crd.log.last(), "the shown tab subscribes again by itself")
        assertEquals(CrdTabs.CLEAR, r.screen.substring(image), "on an empty emulator")
        assertTrue(r.tabs.holds("b") && r.tabs.holds("a"))
        assertEquals(0, r.crd.links[1].subs)
    }

    @Test fun outputOffTheDisplayIsNeitherShownNorConfirmed() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a")
        r.link.out("one")
        r.tabs.setView(false)
        r.link.out("two")
        assertEquals("one", r.shownText())
        assertEquals(listOf("one" to true, "two" to false), r.link.acks.toList())
    }

    /** Worked in only after the chat came over the terminal: nobody saw it. */
    @Test fun aPieceWorkedInAfterTheTerminalWentAwayIsNotConfirmed() = rig { r ->
        r.tabs.setView(true); r.slow = mutableListOf(); r.tabs.attach("a")
        r.slow!!.clear()
        r.link.out("one")
        r.tabs.setView(false)
        r.slow!!.single()(true)
        r.slow!!.single()(true)
        assertEquals(listOf("one" to false), r.link.acks.toList(), "and told once")
    }

    @Test fun aSwitchSubscribesOnTheKickOrAfterASecond() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a"); r.tabs.attach("b")
        r.crd.log.clear()
        r.switchTo("b")
        assertEquals(listOf("s-a UNSUB"), r.crd.log.toList(), "the switch itself only leaves the old tab")
        assertTrue(r.tabs.kick("b", 100, 30))
        assertEquals("s-b SUB", r.crd.log.last())
        assertEquals(100 to 30, r.link.size)
        advanceTimeBy(5_000); runCurrent()
        assertEquals(1, r.crd.links[1].subs, "no second SUB after the kick")
        r.switchTo("a")
        advanceTimeBy(CrdTabs.KICK_MS - 1); runCurrent()
        assertEquals(1, r.crd.links[0].subs)
        advanceTimeBy(2); runCurrent()
        assertEquals(2, r.crd.links[0].subs, "nobody kicked")
    }

    /** A new tab becomes the active one without a switch. */
    @Test fun aTabThatLostTheDisplayToANewOneLeaves() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a")
        r.active = "b"
        r.tabs.attach("b")
        assertEquals(listOf("s-a SUB", "s-a UNSUB", "s-b SUB"), r.crd.log.toList())
    }

    /** A kick means that the emulator was cleared: the image drawn before it is gone. */
    @Test fun aKickAfterOutputAsksForTheImageAgain() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a")
        r.tabs.kick("a", 80, 24)
        assertEquals(1, r.link.subs, "nothing was drawn yet")
        r.link.out("image")
        r.tabs.kick("a", 80, 24)
        assertEquals(2, r.link.subs)
    }

    @Test fun aLossBuildsSshOnlyForTheShownTab() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a"); r.tabs.attach("b")
        r.crd.up = false
        r.crd.links[1].end(null)
        assertEquals(emptyList(), r.toSsh)
        assertTrue(r.tabs.holds("b"), "idle: nothing is lost")
        r.crd.links[0].end("refused", "off")
        assertEquals(listOf("a"), r.toSsh)
        assertFalse(r.tabs.holds("a"))
        r.switchTo("b")
        assertEquals(listOf("a", "b"), r.toSsh, "decided when it is shown")
        r.crd.up = true
        assertFalse(r.tabs.attach("a"), "its shell first: crd has just failed it")
    }

    @Test fun aGoneSessionIsDecidedAsToday() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a")
        r.link.end("gone", "exit")
        assertEquals(listOf("a"), r.gone)
        assertEquals(emptyList(), r.toSsh)
        assertFalse(r.tabs.attach("a"), "the decision is made over SSH")
    }

    @Test fun aTerminalOpenElsewhereWaitsForTheUser() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a"); r.tabs.attach("b")
        r.crd.links[0].end("detached", "other")
        assertEquals("Terminál je otevřený jinde na tomto zařízení.", r.bar())
        r.switchTo("b"); r.switchTo("a"); r.tabs.kick("a", 80, 24)
        advanceTimeBy(300_000); runCurrent()
        assertEquals(2, r.crd.links.size, "no attach by itself")
        assertEquals(emptyList(), r.toSsh)
        assertTrue(r.tabs.holds("a"))
        r.tabs.takeOver("a")
        assertEquals(3, r.crd.links.size)
        assertEquals(1, r.link.subs)
        assertNull(r.bar())
    }

    @Test fun aRenameSubscribesUnderTheNewName() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a")
        val old = r.link
        r.names["a"] = "s-new"
        r.tabs.renamed("a")
        assertTrue(old.closed)
        assertEquals("s-new" to "m-s-new", r.link.sid to r.link.marker)
        assertEquals(1, r.link.subs)
        old.out("late"); old.end("gone")
        assertEquals(emptyList(), r.gone, "the old link has no say")
        assertFalse("late" in r.screen)
    }

    @Test fun aClosedTabClosesItsLink() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a"); r.tabs.attach("b")
        r.tabs.release("a")
        assertTrue(r.crd.links[0].closed)
        r.tabs.releaseAll()
        assertTrue(r.crd.links[1].closed)
        assertFalse(r.tabs.holds("b"))
    }

    // --- the way back from SSH ---

    @Test fun theShadowTakesTheScreenOnlyWithTheWholeImage() = rig { r ->
        r.fallen()
        advanceTimeBy(29_000); runCurrent()
        assertEquals(1, r.crd.links.size, "not up for 30 s yet")
        advanceTimeBy(10_000); runCurrent()
        val s = r.link
        assertTrue(s.quiet); assertEquals(1, s.subs)
        assertFalse(r.tabs.holds("a")); assertEquals(emptyList(), r.sshClosed)
        r.slow = mutableListOf()
        s.out("image")
        assertTrue(r.tabs.holds("a")); assertEquals(listOf("a"), r.sshClosed)
        assertEquals("image", r.shownText())
        assertEquals(0, s.acks.size, "nothing is confirmed before the emulator has the whole image")
        r.slow!!.single()(true)
        assertEquals("image" to true, s.acks.single())
        assertEquals(s, r.tabs.linkOf("a"))
        assertFalse(s.closed)
        r.slow = null
        r.tabs.setView(false); r.tabs.setView(true)
        assertTrue(s.closed); assertFalse(r.link.quiet, "the next SUB takes the window and the marker")
        assertEquals(1, r.link.subs)
    }

    private fun shadowed(then: TestScope.(Rig, FakeCrdTerminals.Link) -> Unit) = rig { r ->
        r.fallen()
        advanceTimeBy(37_000); runCurrent()
        assertTrue(r.link.quiet); assertFalse(r.link.closed)
        val s = r.link
        then(r, s)
        assertTrue(s.closed, "the shadow is over")
        assertEquals("s-a close", r.crd.log.last { it == "s-a close" })
        s.out("late")
        assertEquals("late" to false, s.acks.last())
        assertEquals(emptyList(), r.sshClosed, "the tab stays on SSH")
        assertFalse(r.tabs.holds("a"))
    }

    @Test fun aKeyEndsTheShadow() = shadowed { r, _ -> r.tabs.typed("a") }
    @Test fun aNewSizeEndsTheShadow() = shadowed { r, s -> r.tabs.resized("a", 80, 24); assertFalse(s.closed); r.tabs.resized("a", 81, 24) }
    @Test fun aSwitchEndsTheShadow() = shadowed { r, _ -> r.switchTo("b") }
    @Test fun theChatEndsTheShadow() = shadowed { r, _ -> r.tabs.setView(false) }
    @Test fun anImageThatComesWhileTheShellIsBeingRebuiltEndsTheShadow() = shadowed { r, s ->
        r.ssh = false
        s.out("image")
        assertEquals("image" to false, s.acks.last())
        assertFalse("image" in r.screen)
    }
    @Test fun theEndOfTheGenEndsTheShadow() = shadowed { r, s ->
        s.notice(TermNotice.NotSent(1, "E_TERM_GEN", false))
        s.end("refused", "off")
        assertEquals(listOf("a"), r.toSsh)
        assertNull(r.bar(), "the tab never was on it")
    }

    /** The app starts: every tab is attached before crd is up (and before its switch is known). */
    @Test fun tabsAttachedBeforeCrdWasReadyGoOverOnceItIs() = rig { r ->
        r.crd.up = false
        r.tabs.setView(true)
        for (id in listOf("a", "b", "c")) { r.names[id] = "s-$id"; assertFalse(r.tabs.attach(id)) }
        r.tabs.release("c") // a forced SSH shell, ET
        r.switchTo("b"); r.switchTo("a")
        advanceTimeBy(60_000); runCurrent()
        assertEquals(0, r.crd.links.size)
        r.crd.up = true
        r.tabs.came("other"); r.switchTo("b"); r.switchTo("a")
        assertEquals(0, r.crd.links.size, "another server")
        r.tabs.came("srv")
        assertEquals(0, r.crd.links.size, "the shown one is not torn from the user")
        r.switchTo("b"); r.link.out("image")
        assertTrue(r.tabs.holds("b")); assertEquals(listOf("b"), r.sshClosed)
        r.names["d"] = "s-d"; r.crd.up = false; assertFalse(r.tabs.attach("d"))
        r.crd.up = true; r.tabs.came("srv")
        assertTrue(r.tabs.attach("d"), "a reconnect takes it at once: crd did not fail here")
        r.switchTo("c")
        assertFalse(r.tabs.holds("c"))
        r.active = "a"; r.tabs.setView(false); r.tabs.setView(true)
        advanceTimeBy(40_000); runCurrent()
        assertTrue(r.link.quiet && r.link.sid == "s-a", "by a shadow")
    }

    /** Its shell took the attach line, and nobody has left the tab since: without the question its first switch finds nothing out. */
    @Test fun aTabFromBeforeCrdFindsOutWhetherItsInputLandedAsSoonAsCrdComes() = rig { r ->
        r.crd.up = false
        r.tabs.setView(true)
        assertFalse(r.tabs.attach("a")); assertFalse(r.tabs.attach("b"))
        r.crd.up = true
        assertEquals(emptyList(), r.settledAsked)
        r.tabs.came("srv")
        assertEquals(listOf("b"), r.settledAsked, "not the shown one: the user may type there")
        r.tabs.came("srv")
        assertEquals(listOf("b"), r.settledAsked, "once")
        assertEquals(0, r.crd.links.size, "asking moves nothing")
        advanceTimeBy(CrdTabs.UP_MS + 2 * CrdTabs.WATCH_MS); runCurrent()
        assertEquals("s-a", r.link.sid, "the shown one goes over by itself")
    }

    /** The start of the app: many tabs connect, and crd comes at another moment of each of them. */
    @Test fun theShownTabGoesOverWithinASecondOfItsShellWheneverCrdCame() {
        for (shellAt in listOf(0L, 700L, 3_000L)) for (crdAt in listOf(0L, 600L, 2_900L, 9_000L)) rig { r ->
            r.crd.up = false; r.ssh = false
            r.tabs.setView(true)
            for (i in 0 until 30) r.names["t$i"] = "s-t$i"
            for (id in r.names.keys) assertFalse(r.tabs.attach(id))
            launch { delay(shellAt); r.ssh = true; r.names.keys.forEach(r.tabs::sshUp) }
            launch { delay(crdAt); r.crd.up = true; r.tabs.came("srv") }
            advanceTimeBy(maxOf(shellAt, crdAt)); runCurrent()
            assertEquals(0, r.crd.links.count { it.sid != "s-a" })
            advanceTimeBy(1_000); runCurrent()
            assertEquals("s-a", r.crd.links.single().sid, "shell $shellAt, crd $crdAt")
            r.link.out("image")
            assertTrue(r.tabs.holds("a")); assertEquals(listOf("a"), r.sshClosed)
            advanceTimeBy(60_000); runCurrent()
            assertEquals(1, r.crd.links.size, "only the shown one")
        }
    }

    /** Its shell came up after crd: then it is asked, once, and not under the user's hands. */
    @Test fun aShellBuiltAfterCrdCameIsAskedAtOnce() = rig { r ->
        r.crd.up = false; r.tabs.setView(true)
        r.tabs.sshUp("a"); assertFalse(r.tabs.attach("a")); assertFalse(r.tabs.attach("b"))
        r.tabs.sshUp("b")
        assertEquals(emptyList(), r.settledAsked, "crd has not come")
        r.crd.up = true; r.tabs.came("srv"); r.settledAsked.clear()
        r.tabs.sshUp("a"); r.tabs.sshUp("b")
        assertEquals(listOf("b"), r.settledAsked)
    }

    /** Keys typed before crd came count too: the tab waits until the user has let go for 10 s. */
    @Test fun aTabTheUserTypesIntoDoesNotGoOverUnderHisHands() = rig { r ->
        r.crd.up = false; r.tabs.setView(true)
        assertFalse(r.tabs.attach("a"))
        advanceTimeBy(1_000); r.tabs.typed("a")
        advanceTimeBy(2_000); r.crd.up = true; r.tabs.came("srv")
        advanceTimeBy(CrdTabs.KEY_MS - 2_000 - 1); runCurrent()
        assertEquals(0, r.crd.links.size); assertEquals(emptyList(), r.settledAsked)
        advanceTimeBy(500); runCurrent()
        val first = r.link
        r.tabs.typed("a")
        assertTrue(first.closed)
        advanceTimeBy(CrdTabs.KEY_MS - 1); runCurrent()
        assertEquals(1, r.crd.links.size)
        advanceTimeBy(500); runCurrent()
        assertEquals(2, r.crd.links.size); r.link.out("image"); assertTrue(r.tabs.holds("a"))
    }

    /** Hurrying is for a crd that has not failed the tab: then it is the 30 s again, and no storm of shadows. */
    @Test fun aTabWhoseShadowFailedOrThatFellWaitsAgain() = rig { r ->
        r.crd.up = false; r.tabs.setView(true); assertFalse(r.tabs.attach("a"))
        r.crd.up = true; r.tabs.came("srv")
        advanceTimeBy(500); runCurrent()
        r.link.end("refused", "E_BUSY")
        advanceTimeBy(CrdTabs.UP_MS - 1_000); runCurrent()
        assertEquals(1, r.crd.links.size)
        advanceTimeBy(3 * CrdTabs.WATCH_MS); runCurrent()
        assertEquals(2, r.crd.links.size)
        r.link.out("image"); assertTrue(r.tabs.holds("a"))
        r.link.end(null)
        advanceTimeBy(100_000); runCurrent()
        assertEquals(2, r.crd.links.size, "one way back in two minutes")
    }

    /** Z-6: b is on SSH from before crd and has never been shown; the size of the view makes tmux ask, and the emulator answers. */
    private fun firstShown(then: TestScope.(Rig) -> Unit) = rig { r ->
        r.crd.up = false; r.tabs.setView(true)
        assertFalse(r.tabs.attach("a")); assertFalse(r.tabs.attach("b"))
        r.crd.up = true; r.tabs.came("srv")
        r.switchTo("b")
        assertEquals("s-b", r.link.sid)
        then(r)
    }

    @Test fun aShellTakingAnAnswerOfTheEmulatorLetsTheNextImageInAtOnce() = firstShown { r ->
        val first = r.link
        r.written = false; r.waits = "reply"; first.out("image"); r.written = true
        assertEquals("image" to false, first.acks.single()); assertTrue(first.closed)
        assertFalse(r.tabs.holds("b")); assertEquals(emptyList(), r.sshClosed)
        advanceTimeBy(CrdTabs.EARLY_MS + 1); runCurrent()
        assertTrue(r.link !== first && r.link.sid == "s-b")
        r.link.out("image")
        assertTrue(r.tabs.holds("b")); assertEquals(listOf("b"), r.sshClosed)
    }

    @Test fun anotherSizeOfTheViewCostsAMomentToo() = firstShown { r ->
        val first = r.link
        r.tabs.resized("b", 246, 72)
        assertTrue(first.closed)
        advanceTimeBy(CrdTabs.EARLY_MS + 1); runCurrent()
        assertTrue(r.link !== first)
        r.link.out("image"); assertTrue(r.tabs.holds("b"))
    }

    /** The watch of a tab that fell is in its long pause, and the switch asked for the image. */
    @Test fun aTabThatFellHurriesToo() {
        for (size in listOf(false, true)) rig { r ->
            r.fallen(); r.switchTo("b"); r.switchTo("a"); runCurrent()
            if (size) r.tabs.resized("a", 246, 72) else { r.written = false; r.link.out("image"); r.written = true }
            advanceTimeBy(CrdTabs.EARLY_MS + 1); runCurrent()
            r.link.out("image"); assertTrue(r.tabs.holds("a"), "size $size")
        }
    }

    @Test fun aShellThatNeverLetsTheImageInGetsNoStormOfThem() = firstShown { r ->
        val before = r.crd.links.size
        r.written = false
        repeat(CrdTabs.MAX_DROPS) { r.link.out("image"); advanceTimeBy(CrdTabs.EARLY_MS + 1); runCurrent() }
        assertEquals(before + CrdTabs.MAX_DROPS, r.crd.links.size)
        r.link.out("image")
        advanceTimeBy(CrdTabs.UP_MS); runCurrent()
        assertEquals(before + CrdTabs.MAX_DROPS, r.crd.links.size, "the long wait again")
        advanceTimeBy(2 * CrdTabs.WATCH_MS); runCurrent()
        assertEquals(before + CrdTabs.MAX_DROPS + 1, r.crd.links.size)
        r.switchTo("a"); r.switchTo("b"); r.link.out("image")
        val n = r.crd.links.size
        advanceTimeBy(CrdTabs.EARLY_MS + 1); runCurrent()
        assertEquals(n + 1, r.crd.links.size, "a new visit, new tries")
    }

    /** The rule about input stays: nothing hurries while it has not landed, or under the user's keys. */
    @Test fun inputThatHasNotLandedStillKeepsTheShell() = firstShown { r ->
        r.ssh = false; r.link.out("image")
        val n = r.crd.links.size
        advanceTimeBy(20_000); runCurrent()
        assertEquals(n, r.crd.links.size); assertEquals(emptyList(), r.sshClosed)
        r.ssh = true; r.tabs.typed("b")
        advanceTimeBy(CrdTabs.KEY_MS - 1); runCurrent()
        assertEquals(n, r.crd.links.size)
        advanceTimeBy(CrdTabs.EARLY_MS + 1); runCurrent()
        assertEquals(n + 1, r.crd.links.size)
    }

    /** The pointer moves over the terminal all the time: the tab goes over as if it did not, and the closing shell gets none of it. */
    @Test fun theMouseWithoutAButtonDoesNotKeepTheTabOnSsh() = firstShown { r ->
        var sent = 0
        fun move() = r.tabs.hovers("b") { sent++ }
        move(); assertEquals(0, sent, "an image is on its way"); assertFalse(r.link.closed)
        r.tabs.resized("b", 246, 72)
        move(); assertEquals(1, sent, "none is on its way now")
        repeat(10) { advanceTimeBy(CrdTabs.EARLY_MS / 5); runCurrent(); move() }
        val image = r.link; val before = sent
        assertFalse(image.closed); move(); assertEquals(before, sent)
        image.out("image"); assertTrue(r.tabs.holds("b")); assertEquals(listOf("b"), r.sshClosed)
        move(); assertEquals(before + 1, sent, "over crd the link decides")
        r.tabs.hovers("nobody") { sent = -1 }; assertEquals(-1, sent)
    }

    @Test fun theMouseWithoutAButtonIsNoTypingWhileTheUserOnlyLooks() = rig { r ->
        r.fallen()
        repeat(((CrdTabs.FELL_MS + CrdTabs.UP_MS) / 1_000).toInt()) { advanceTimeBy(1_000); runCurrent(); r.tabs.hovers("a") {} }
        assertEquals(2, r.crd.links.size)
        r.link.out("image"); assertTrue(r.tabs.holds("a"))
    }

    /** A new or a closed tab moves the active one by itself, before anybody tells the tabs of it. */
    @Test fun anImageForATabThatIsNoLongerTheActiveOneIsNotTaken() = firstShown { r ->
        val image = r.link
        r.active = "a"
        image.out("image")
        assertFalse(r.tabs.holds("b")); assertTrue(image.closed)
        assertEquals(emptyList(), r.sshClosed); assertEquals(listOf("image" to false), image.acks.toList())
    }

    /** It hurried because crd came late. Once it was there, a crd that is lost is not run after. */
    @Test fun aTabThatWasOverAndFellNoLongerHurries() = firstShown { r ->
        r.link.out("image"); assertTrue(r.tabs.holds("b"))
        advanceTimeBy(CrdTabs.RETURN_MS + 1); runCurrent()
        r.link.end(null); val n = r.crd.links.size
        advanceTimeBy(CrdTabs.UP_MS - 1); runCurrent()
        assertEquals(n, r.crd.links.size)
        advanceTimeBy(2 * CrdTabs.WATCH_MS); runCurrent()
        assertEquals(n + 1, r.crd.links.size)
    }

    // --- the log ---

    private fun logged(block: TestScope.(Rig, () -> List<String>) -> Unit) {
        val saved = FileLogger.platformLog
        val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
        FileLogger.platformLog = { _, _, message, _ -> lines += message }
        try { rig { r -> block(r) { lines.filter { it.startsWith("Terminal of ") }.map { it.removePrefix("Terminal of ") }.also { lines.clear() } } } } finally { FileLogger.platformLog = saved }
    }

    @Test fun everySwitchSaysWhereTheTabWentAndWhy() = logged { r, said ->
        r.tabs.setView(true); r.tabs.attach("a"); r.names["c"] = "s-c"
        r.switchTo("a"); assertEquals(listOf("a goes through crd"), said())
        r.switchTo("c"); assertEquals(listOf("c stays on SSH: own-path"), said())
        r.crd.up = false; r.tabs.attach("b"); said()
        r.switchTo("b"); assertEquals(listOf("b stays on SSH: crd-not-ready"), said())
        r.crd.up = true; r.tabs.came("srv"); r.switchTo("c"); said()
        r.ssh = false; r.waits = "input"; r.switchTo("b"); assertEquals(listOf("b stays on SSH: input"), said())
        r.ssh = true; r.switchTo("c"); r.switchTo("b"); assertEquals(emptyList(), said(), "the image will tell")
        r.written = false; r.waits = "reply"; r.link.out("image"); r.written = true
        assertEquals(listOf("b stays on SSH: image-reply"), said())
        advanceTimeBy(CrdTabs.EARLY_MS + 1); runCurrent()
        r.tabs.resized("b", 81, 24); assertEquals(listOf("b stays on SSH: image-size"), said())
        advanceTimeBy(CrdTabs.EARLY_MS + 1); runCurrent()
        r.tabs.typed("b"); assertEquals(listOf("b stays on SSH: image-typing"), said())
        r.switchTo("c"); r.switchTo("b"); r.switchTo("a")
        assertEquals(listOf("b stays on SSH: image-left", "a goes through crd"), said())
        r.switchTo("b"); r.link.end("refused", "E_TERM_TMUX"); assertEquals(listOf("b stays on SSH: crd-E_TERM_TMUX"), said())
        r.switchTo("c"); r.switchTo("b"); assertEquals(listOf("b stays on SSH: crd-refused"), said())
        r.tabs.came("srv"); r.switchTo("c"); r.switchTo("b"); r.link.out("image")
        assertEquals(listOf("b goes through crd now, its SSH shell closes"), said())
        r.link.end(null); said()
        r.switchTo("c"); r.switchTo("b"); assertEquals(listOf("b stays on SSH: returned-lately"), said())
        r.switchTo("c"); r.tabs.setView(false); said()
        r.switchTo("b"); assertEquals(listOf("b stays on SSH: hidden"), said())
    }

    @Test fun whatWasSaidOfATabGoesWithIt() = logged { r, said ->
        r.tabs.setView(true); r.switchTo("b"); assertEquals(listOf("b stays on SSH: own-path"), said())
        r.switchTo("a"); r.tabs.release("b"); said()
        r.switchTo("b"); assertEquals(listOf("b stays on SSH: own-path"), said())
    }

    @Test fun theSameReasonIsSaidOnceAMinute() = logged { r, said ->
        r.tabs.setView(true)
        repeat(20) { r.switchTo("b"); r.switchTo("a"); advanceTimeBy(2_900) }
        assertEquals(listOf("b stays on SSH: own-path", "a stays on SSH: own-path"), said())
        advanceTimeBy(2_100)
        r.switchTo("b"); r.switchTo("a")
        assertEquals(2, said().size)
        r.crd.up = false; r.tabs.attach("a"); r.crd.up = true; r.tabs.came("srv"); r.ssh = false
        advanceTimeBy(600_000); runCurrent()
        assertEquals(listOf("a stays on SSH: input"), said(), "and once in a visit")
    }

    /** Ready between the question and the note that the tab waits. */
    @Test fun crdThatComesDuringTheAttachIsNotMissed() = rig { r ->
        r.tabs.setView(true)
        r.crd.up = false
        r.crd.asked = { if (it == 2) r.crd.up = true }
        assertFalse(r.tabs.attach("a"))
        r.switchTo("b"); r.switchTo("a"); r.link.out("image")
        assertTrue(r.tabs.holds("a"))
    }

    @Test fun noShadowWhileTheUserTypesOrCrdIsDown() = rig { r ->
        r.fallen()
        repeat(12) { advanceTimeBy(5_000); runCurrent(); r.tabs.typed("a") }
        assertEquals(1, r.crd.links.size)
        r.crd.up = false
        advanceTimeBy(60_000); runCurrent()
        r.crd.up = true
        advanceTimeBy(29_000); runCurrent()
        assertEquals(1, r.crd.links.size, "up for less than 30 s")
        advanceTimeBy(10_000); runCurrent()
        assertEquals(2, r.crd.links.size)
    }

    @Test fun aSwitchGoesBackAtOnceButNotTwiceInTwoMinutes() = rig { r ->
        r.fallen()
        r.switchTo("b"); r.switchTo("a")
        assertTrue(r.link.quiet && r.link.subs == 1, "at once")
        assertFalse(r.tabs.holds("a")); assertEquals(emptyList(), r.sshClosed, "the shell stays until the crd terminal is here")
        r.link.out("image")
        assertTrue(r.tabs.holds("a")); assertEquals(listOf("a"), r.sshClosed); assertEquals("image", r.shownText())
        r.tabs.kick("a", 90, 25)
        assertEquals(2, r.link.subs, "the same link: its next SUB is an ordinary one"); assertEquals(90 to 25, r.link.size)
        r.link.end(null)
        advanceTimeBy(60_000); runCurrent()
        r.switchTo("b"); r.switchTo("a")
        assertFalse(r.tabs.holds("a"))
        assertFalse(r.tabs.attach("a"))
        assertEquals(2, r.crd.links.size, "nor a shadow")
        advanceTimeBy(61_000); runCurrent()
        r.switchTo("b"); r.switchTo("a")
        r.link.out("image")
        assertTrue(r.tabs.holds("a"))
    }

    /** M1: the daemon refuses this session for good; trying again at every switch cost a working SSH shell each time. */
    @Test fun aLastingRefusalIsNotTriedAgainUntilCrdComesAnewOrForHalfAnHour() {
        for (code in listOf("E_TERM_TMUX", "E_TERM_FAULT")) for (unbar in listOf(true, false)) rig { r ->
            r.tabs.setView(true); r.tabs.attach("a")
            r.link.end("refused", code)
            fun visits(n: Int) = repeat(n) { advanceTimeBy(125_000); runCurrent(); r.switchTo("b"); r.switchTo("a") }
            visits(5)
            assertFalse(r.tabs.attach("a"), "nor at a reconnect")
            assertEquals(1, r.crd.links.size); assertEquals(emptyList(), r.sshClosed); assertEquals(listOf("a"), r.toSsh)
            // then at the next switch, or by itself while the user looks
            if (unbar) { r.tabs.came("srv"); r.switchTo("b"); r.switchTo("a") } else { advanceTimeBy(1_200_000); runCurrent() }
            assertEquals(2, r.crd.links.size, "$code $unbar")
            r.link.end("refused", code) // the shadow is refused as well
            visits(5)
            assertEquals(2, r.crd.links.size); assertEquals(emptyList(), r.sshClosed)
        }
    }

    /** Any other refusal may be over the next time. */
    @Test fun aPassingRefusalCostsNoShellEither() = rig { r ->
        r.fallen()
        repeat(3) { r.switchTo("b"); r.switchTo("a"); r.link.end("refused", "E_BUSY") }
        assertEquals(4, r.crd.links.size); assertEquals(emptyList(), r.sshClosed)
    }

    @Test fun aTabWhoseShellIsBeingBuiltDoesNotGoBack() = rig { r ->
        r.fallen(); r.ssh = false
        r.switchTo("b"); r.switchTo("a")
        advanceTimeBy(100_000); runCurrent()
        assertFalse(r.tabs.holds("a")); assertEquals(1, r.crd.links.size)
    }

    @Test fun aClosingShellNoLongerDraws() = rig { r ->
        var drawn = 0
        r.tabs.fromSsh("a") { drawn++ }
        r.fallen()
        r.tabs.fromSsh("a") { drawn++ }
        assertEquals(2, drawn)
        r.switchTo("b"); r.switchTo("a"); r.link.out("image")
        r.tabs.fromSsh("a") { drawn++ }
        assertEquals(2, drawn)
    }

    // --- text ---

    @Test fun aCharacterCutByAPieceIsWhole() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a")
        val bytes = "příliš €😀".toByteArray()
        for (b in bytes) r.link.out(byteArrayOf(b), "b")
        assertEquals("příliš €😀", r.shownText())
        r.link.out(byteArrayOf(0xE2.toByte()), "cut")
        r.tabs.kick("a", 80, 24)
        r.link.out("new")
        assertTrue(r.screen.endsWith("new") && '\uFFFD' !in r.screen, "a new gen starts whole")
        assertTrue(r.link.acks.all { it.second })
    }

    @Test fun silenceIsCountedPerGen() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a")
        assertTrue(r.tabs.flowing("a"))
        val gen = r.tabs.genOf("a")
        r.tabs.setView(false)
        assertFalse(r.tabs.flowing("a")); assertTrue(r.tabs.holds("a"))
        r.tabs.setView(true)
        assertNotSame(gen, r.tabs.genOf("a"))
    }

    // --- the notice line ---

    @Test fun oneKeyIsAKeyAndFiveAreKeysOfAnotherCase() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a"); runCurrent()
        r.link.notice(TermNotice.Uncertain(1))
        assertEquals("Poslední klávesa možná nedošla. Zkontroluj obrazovku.", r.bar())
        r.link.notice(TermNotice.Uncertain(3)); advanceTimeBy(CrdTabs.BAR_MS + 1); runCurrent()
        assertEquals("Poslední 4 klávesy možná nedošly. Zkontroluj obrazovku.", r.bar())
    }

    /** The count of refused answers ends with one that went in; a line that has just come, or waits for the button, stays. */
    @Test fun aKeyThatWentInEndsTheLineAboutRefusedOnes() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a"); runCurrent()
        r.link.notice(TermNotice.NotSent(3, "E_TERM_GEN", false))
        val line = r.bar(); assertTrue("(3×)" in line!!)
        r.link.arrived(); assertEquals(line, r.bar(), "typed on past a lost key")
        advanceTimeBy(CrdTabs.BAR_MS); runCurrent()
        r.link.arrived(); assertNull(r.bar())
        r.link.notice(TermNotice.NotSent(1, "E_TERM_GEN", false)); runCurrent()
        assertFalse("×" in r.bar()!!, "counted anew")
        r.link.notice(TermNotice.NotSent(1, "E_TERM_HALT", true)); r.link.notice(TermNotice.Uncertain(1))
        advanceTimeBy(CrdTabs.BAR_MS * 2); runCurrent()
        r.link.arrived(); assertEquals("Poslední klávesa možná nedošla. Zkontroluj obrazovku.", r.bar())
    }

    @Test fun aLineThatWaitsForTheButtonStaysWhenAKeyWentIn() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a"); runCurrent()
        r.link.notice(TermNotice.NotSent(1, "E_TERM_HALT", true))
        val line = r.bar(); advanceTimeBy(CrdTabs.BAR_MS * 2); runCurrent()
        r.link.arrived(); assertEquals(line, r.bar())
    }

    @Test fun countsAddUpInOneLinePerTwoSeconds() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a"); runCurrent()
        r.link.notice(TermNotice.Uncertain(2))
        assertEquals("Poslední 2 klávesy možná nedošly. Zkontroluj obrazovku.", r.bar())
        r.link.notice(TermNotice.Uncertain(3)); r.link.notice(TermNotice.Loading)
        assertEquals("Poslední 2 klávesy možná nedošly. Zkontroluj obrazovku.", r.bar())
        advanceTimeBy(CrdTabs.BAR_MS + 1); runCurrent()
        assertEquals("Posledních 5 kláves možná nedošlo. Zkontroluj obrazovku.", r.bar(), "and no state covers it")
        assertEquals(listOf(TerminalBar.Action.SHOW, TerminalBar.Action.PROCEED), r.tabs.bars.value["a"]!!.actions)
        assertEquals("tajnetajne", r.tabs.reveal("a"))
        assertFalse("tajne" in r.tabs.bars.value.toString())
        r.tabs.proceed("a")
        assertEquals(1, r.link.proceeded)
        assertNull(r.tabs.reveal("a"), "forgotten with the line")
        assertEquals("Načítám obrazovku, klávesy se zatím neposílají.", r.bar())
        r.link.phase.value = TermPhase.LIVE; runCurrent()
        assertNull(r.bar())
    }

    /** N1: the state goes with the image, the lost keys stay for their 5 s, as one line with the sum. */
    @Test fun lostKeysOutliveTheStateTheyWereLostIn() = rig { r ->
        for ((state, code, why) in listOf(
            Triple(TermNotice.Loading, "E_TERM_LOCKED", "načítám obrazovku"), Triple(TermNotice.Healing, CrdTabs.HEALING, "spojení se obnovuje"),
        )) {
            r.tabs.setView(true); r.tabs.attach("a"); runCurrent()
            r.link.phase.value = TermPhase.LOCKED; runCurrent()
            r.link.notice(TermNotice.NotSent(1, code, false)); r.link.notice(state)
            assertEquals("Neodesláno: $why.", r.bar())
            r.link.phase.value = TermPhase.LIVE; runCurrent()
            assertEquals("Neodesláno: $why.", r.bar())
            advanceTimeBy(CrdTabs.BAR_MS); r.link.notice(TermNotice.NotSent(7, code, false)); runCurrent()
            assertEquals("Neodesláno (8×): $why.", r.bar())
            advanceTimeBy(CrdTabs.PASSING_MS - 1); runCurrent()
            assertEquals("Neodesláno (8×): $why.", r.bar())
            advanceTimeBy(2); runCurrent()
            assertNull(r.bar(), "the state is over")
        }
    }

    @Test fun everyRefusalSaysWhy() {
        fun text(code: String, button: Boolean) = NoticeBar().also { it.add(TermNotice.NotSent(1, code, button)) }.line()!!
        assertEquals("Neodesláno: posouval ses v historii.", text("E_TERM_SCROLL", false).text)
        assertEquals("Neodesláno: přepnul se panel.", text("E_TERM_PANE", false).text)
        assertEquals("Neodesláno: obrazovka se mezitím změnila.", text("E_TERM_SEEN", false).text)
        assertEquals("Neodesláno: načítám obrazovku.", text("E_TERM_LOCKED", false).text)
        assertTrue(text("E_TERM_LOCKED", false).passing)
        for ((code, why) in listOf(
            "E_PANE_MODE" to "session je ve výběru oken", "E_BUSY" to "právě se odesílá zpráva z chatu",
            "E_IN_SIZE" to "vložení je větší než 1 MiB", "E_IN_UNSUPPORTED" to "klávesu neumím poslat",
        )) assertEquals(TerminalBar("Neodesláno: $why.", listOf(TerminalBar.Action.PROCEED)), text(code, true))
        assertEquals("Neodesláno: spojení je moc pomalé.", text("E_IN_EXPIRED", true).text)
        assertEquals("Neodesláno: terminál se mezitím obnovil.", text("E_TERM_GEN", false).text)
        assertEquals("Neodesláno: psaní stojí, dokud nepokračuješ.", text("E_TERM_HALT", true).text)
        fun state(n: TermNotice) = NoticeBar().also { it.add(n) }.line()!!.text
        assertEquals("Neodesláno: předchozí klávesa nedošla, na chvíli přestaň psát.", text(CrdTabs.PAUSE, false).text)
        assertEquals("Neodesláno: Enter už tu odpověděl, na chvíli přestaň psát.", text(CrdTabs.TWICE, false).text)
        assertEquals("Neodesláno: dialog není vidět celý a jednu klávesu už dostal, na chvíli přestaň psát.", text(CrdTabs.CUT, false).text)
        assertEquals("Neodesláno – spojení se obnovuje.", state(TermNotice.Healing))
        assertEquals("Spojení se ověřuje.", state(TermNotice.Checking))
    }

    /** The terminal ends for good: what it says about lost keys on its way out is on the bar of the tab that goes on over SSH. */
    @Test fun lostKeysAreToldAlsoAfterTheEndOfTheirLink() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a")
        val old = r.link
        old.notice(TermNotice.Loading)
        old.notice(TermNotice.Uncertain(2))
        old.end(null)
        assertFalse(r.tabs.holds("a"))
        assertEquals(1, r.toSsh.size)
        advanceTimeBy(CrdTabs.BAR_MS + 1); runCurrent()
        assertEquals("Poslední 2 klávesy možná nedošly. Zkontroluj obrazovku.", r.bar())
        assertEquals("tajne", r.tabs.reveal("a"))
        old.notice(TermNotice.Uncertain(1)); old.notice(TermNotice.Healing)
        advanceTimeBy(CrdTabs.BAR_MS + 1); runCurrent()
        assertEquals("Poslední 3 klávesy možná nedošly. Zkontroluj obrazovku.", r.bar())
        r.tabs.proceed("a")
        assertNull(r.bar(), "but its state is nobody's any more")
        old.notice(TermNotice.NotSent(3, CrdTabs.PAUSE, false)); advanceTimeBy(CrdTabs.BAR_MS + 1); runCurrent()
        assertEquals("Neodesláno (3×): předchozí klávesa nedošla, na chvíli přestaň psát.", r.bar())
    }

    @Test fun aRefusalWithoutAButtonGoesAwayByItself() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a"); r.tabs.attach("b")
        assertTrue(r.tabs.notSent("b"))
        assertEquals("Neodesláno: terminál není na obrazovce.", r.bar("b"))
        advanceTimeBy(CrdTabs.PASSING_MS + 1); runCurrent()
        assertNull(r.bar("b"))
        assertFalse(r.tabs.notSent("other"), "not a crd tab: today's line")
    }

    /** The keys of a terminal that is not on the display are told where the user is, and stay on its own bar until it is shown. */
    @Test fun keysLostOffTheDisplayAreToldWhereTheUserIs() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a"); r.tabs.attach("b"); runCurrent()
        val a = r.crd.links.first { it.sid == "s-a" }
        a.notice(TermNotice.NotSent(1, "E_TERM_PANE", false))
        assertEquals(emptyList(), r.chat, "on the display the bar is enough")
        r.tabs.setView(false) // the chat
        a.notice(TermNotice.NotSent(2, "E_IN_EXPIRED", false)); a.notice(TermNotice.Uncertain(1)); a.notice(TermNotice.Healing)
        assertEquals(listOf("a: Klávesy z terminálu (2×): spojení je moc pomalé", "a: Klávesy z terminálu: null"), r.chat)
        r.chat.clear()
        r.switchTo("b")
        a.notice(TermNotice.NotSent(1, "E_IN_EXPIRED", false))
        assertEquals(listOf("b: Klávesy v záložce „T-a“: spojení je moc pomalé"), r.chat)
        r.chat.clear()
        r.tabs.setView(true)
        a.notice(TermNotice.Uncertain(3)); a.notice(TermNotice.NotSent(1, CrdTabs.HEALING, false)); runCurrent()
        advanceTimeBy(CrdTabs.BAR_MS + 1); runCurrent()
        assertEquals("Klávesy v záložce „T-a“ (3×): možná nedošlo. Klávesy v záložce „T-a“: neodesláno, spojení se obnovuje.", r.bar("b"))
        assertEquals(emptyList(), r.chat)
        advanceTimeBy(CrdTabs.PASSING_MS + 1); runCurrent()
        assertNull(r.bar("b"))
    }

    /** The other terminal is one of a server without crd; and a key dropped behind a lost one is told off the display too. */
    @Test fun keysLostOffTheDisplayAreToldOverAnyTerminal() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a"); runCurrent()
        r.switchTo("b")
        r.link.notice(TermNotice.NotSent(12, CrdTabs.PAUSE, false)); runCurrent()
        assertEquals("Klávesy v záložce „T-a“ (12×): neodesláno, předchozí klávesa nedošla, na chvíli přestaň psát.", r.bar("b"))
        r.tabs.setView(false)
        r.link.notice(TermNotice.NotSent(3, CrdTabs.PAUSE, false))
        assertEquals(listOf("b: Klávesy v záložce „T-a“ (3×): předchozí klávesa nedošla, na chvíli přestaň psát"), r.chat)
    }

    @Test fun aLineAboutKeysLostOffTheDisplayWaitsUntilItIsSeen() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a"); runCurrent()
        r.tabs.setHidden(true)
        r.link.notice(TermNotice.NotSent(1, "E_IN_EXPIRED", false))
        advanceTimeBy(600_000); runCurrent()
        assertEquals("Neodesláno: spojení je moc pomalé.", r.bar())
        r.tabs.setHidden(false)
        advanceTimeBy(CrdTabs.PASSING_MS - 1); runCurrent()
        assertEquals("Neodesláno: spojení je moc pomalé.", r.bar())
        advanceTimeBy(2); runCurrent()
        assertNull(r.bar())
    }

    /** 2 keys before the image, 6 of the held ones and 12 behind them: one line with all 20. */
    @Test fun theLineCountsEveryKeyThatDidNotGoIn() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a"); runCurrent()
        r.link.notice(TermNotice.NotSent(2, "E_TERM_LOCKED", false)); r.link.notice(TermNotice.NotSent(6, "E_TERM_LOCKED", false))
        r.link.notice(TermNotice.NotSent(12, CrdTabs.PAUSE, false)); advanceTimeBy(CrdTabs.BAR_MS + 1); runCurrent()
        assertEquals("Neodesláno (20×): předchozí klávesa nedošla, na chvíli přestaň psát.", r.bar())
    }

    /** A key right after the switch, before the kick, goes to the link that gets the SUB; the one of the way back is replaced before it. */
    @Test fun theFirstKeyOfAVisitGoesToTheLinkThatGetsTheSub() = rig { r ->
        r.fallen(); r.switchTo("b"); r.switchTo("a")
        val shadow = r.link; shadow.out("image"); assertTrue(r.tabs.holds("a"))
        r.switchTo("b"); r.switchTo("a")
        val at = r.tabs.linkOf("a")
        assertTrue(shadow.closed); assertFalse(at === shadow); assertFalse(r.link.quiet); assertEquals(0, r.link.subs)
        r.tabs.kick("a", 80, 24)
        assertTrue(r.tabs.linkOf("a") === at); assertEquals(1, r.link.subs)
    }

    /** One that waits for its connection is kept: it goes on by itself. */
    @Test fun aHealingLinkIsNotReplaced() = rig { r ->
        r.fallen(); r.switchTo("b"); r.switchTo("a")
        val l = r.link; l.out("image"); r.switchTo("b")
        l.phase.value = TermPhase.HEALING; r.crd.up = false; r.toSsh.clear()
        r.switchTo("a")
        assertTrue(r.tabs.linkOf("a") === l); assertFalse(l.closed); assertEquals(emptyList(), r.toSsh)
    }

    /** The tab is left before its SUB: the link must hear of it when a key was typed into it, else the key would go in at the next visit. */
    @Test fun aTabLeftBeforeItsSubTellsTheLink() = rig { r ->
        r.tabs.setView(true); r.tabs.attach("a"); r.tabs.attach("b"); r.switchTo("b")
        val a = r.crd.links.first { it.sid == "s-a" }
        r.crd.log.clear(); r.switchTo("a"); r.switchTo("b")
        assertEquals(0, r.crd.log.count { it == "s-a UNSUB" }, "nothing was typed")
        r.switchTo("a"); r.tabs.typed("a"); r.switchTo("b"); r.tabs.setView(false)
        assertEquals(1, r.crd.log.count { it == "s-a UNSUB" }); assertFalse(a.closed)
    }

    @Test fun theBoxIsReadOnTheShownTabOnly() = rig { r ->
        fun rows(vararg s: String) = ScreenStateSnapshot(s.map { RowSnapshot(it.padEnd(20), BooleanArray(20)) }, 20, 1)
        r.tabs.setView(true); r.tabs.attach("a"); runCurrent()
        val said = mutableListOf<Boolean>()
        fun ask(l: FakeCrdTerminals.Link = r.link) { l.sink.takesText { said += it }; assertEquals(0, said.size, "not under the caller"); runCurrent() }
        val box = rows("────", "❯\u00a0", "────")
        for ((s, want) in listOf(box to true, rows("$ ") to false, null to false)) { r.screen16 = s; ask(); assertEquals(listOf(want), said); said.clear() }
        r.screen16 = box
        r.onScreen = { error("no") }; ask(); assertEquals(listOf(false), said); said.clear()
        r.onScreen = { r.dialog = true }; ask(); assertEquals(listOf(false), said, "a dialog the app hears of while the screen is read"); said.clear()
        r.dialog = false; r.onScreen = {}; ask(); assertEquals(listOf(true), said); said.clear()
        r.onScreen = { r.active = "b" }; ask(); assertEquals(listOf(false), said, "left meanwhile"); said.clear()
        r.onScreen = { said += true }; ask(); assertEquals(listOf(false), said, "another tab: not even read"); said.clear()
        r.active = "a"; r.onScreen = {}
        val old = r.link; r.tabs.renamed("a"); runCurrent(); ask(old); assertEquals(listOf(false), said, "not its link any more")
    }

    /** `term.see`: only what the display shows counts, a dialog the app heard of is no reason to say that the box is not there. */
    @Test fun whatIsShownIsReadFromTheScreenAlone() = rig { r ->
        fun rows(vararg s: String) = ScreenStateSnapshot(s.map { RowSnapshot(it.padEnd(20), BooleanArray(20)) }, 20, 1)
        r.tabs.setView(true); r.tabs.attach("a"); runCurrent()
        val said = mutableListOf<CrpSee?>()
        fun ask(want: CrpSee?, why: String) { r.link.sink.shows { said += it }; assertEquals(0, said.size, "not under the caller"); runCurrent(); assertEquals(listOf(want), said, why); said.clear() }
        r.screen16 = rows("────", "❯\u00a0", "────"); ask(CrpSee.BOX, "the box")
        r.dialog = true; ask(CrpSee.BOX, "a dialog that is not on the display yet"); r.dialog = false
        r.screen16 = rows("$ "); ask(CrpSee.NONE, "a shell")
        r.screen16 = rows("────", " Bash command", " ❯ 1. Yes"); ask(ClaudeInputBox.seen(r.screen16!!)!!.also { assertEquals("Bash command", it.saw) }, "a dialog")
        r.screen16 = null; ask(null, "no screen")
        r.screen16 = rows("────", "❯\u00a0", "────"); r.onScreen = { error("no") }; ask(null, "unreadable")
        r.onScreen = {}; r.active = "b"; ask(null, "another tab")
    }

    /** The first gen after the way back is quiet, the next one is not; but one that still has keys on their way goes on. */
    @Test fun aQuietLinkWithKeysOnTheirWayIsKept() = rig { r ->
        for (leaving in listOf(true, false)) {
            r.fallen()
            advanceTimeBy(CrdTabs.RETURN_MS + CrdTabs.UP_MS); runCurrent()
            val quiet = r.link
            assertTrue(quiet.quiet); quiet.out("image"); assertTrue(r.tabs.holds("a"))
            r.tabs.setView(false); quiet.leaving = leaving
            r.tabs.setView(true)
            assertEquals(leaving, r.link === quiet); assertEquals(!leaving, quiet.closed)
            r.tabs.release("a"); r.toSsh.clear(); r.tabs.setView(false)
        }
    }
}
