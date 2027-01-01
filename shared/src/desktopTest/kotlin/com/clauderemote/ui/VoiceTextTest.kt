package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.clauderemote.testsupport.cancelAndWait
import com.clauderemote.testsupport.safeDeleteTree
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.voice.MicUser
import com.clauderemote.voice.Microphone
import com.clauderemote.voice.assistant.FakeVoiceCapture
import com.clauderemote.voice.assistant.FakeVoiceLink
import com.clauderemote.voice.assistant.VoiceAssistant
import com.clauderemote.voice.assistant.VoiceMode
import com.clauderemote.voice.assistant.VoicePhase
import com.clauderemote.voice.assistant.VoiceQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The panel's text mode. CR_SHOTS=<absolute folder> also keeps the pictures. */
class VoiceTextTest {
    private val now = 1_800_000_000_000
    private val root = Files.createTempDirectory("voice-text").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val link = FakeVoiceLink { now }
    private val capture = FakeVoiceCapture()
    private val mic = Microphone()
    private val dir = File(root, "voice")
    /** What the device remembers. */
    private var textMode = false
    private val assistant by lazy { newAssistant() }

    private fun newAssistant() = VoiceAssistant(
        scope, link, VoiceQueue(dir), microphone = mic, clock = { now }, mode = VoiceMode({ textMode }, { textMode = it }),
    )

    @AfterTest fun cleanup() { cancelAndWait(scope); safeDeleteTree(root) }

    private fun panel(w: Int = 500, h: Int = 900, font: Float = 1f, light: Boolean = false, keys: Boolean = true, act: suspend ComponentRig.() -> Unit) = ComponentRig.run(
        w, h, font,
        content = {
            Box(Modifier.fillMaxSize().then(if (light) Modifier.invertedColors() else Modifier).background(CRTheme.colors.bg)) {
                VoicePanel(assistant, capture, emptyList(), VoiceWikiUiTest.NoActs, onTasks = {}, clock = { now }, enterSaves = keys)
            }
        },
        test = act,
    )

    private suspend fun ComponentRig.until(what: String, ok: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!ok()) { check(System.nanoTime() < end) { "$what did not happen: ${texts()}" }; delay(5); frames(1) }
    }

    private fun ComponentRig.shows(label: String) = all(label).isNotEmpty()
    private fun ComponentRig.written() = field().config[SemanticsProperties.EditableText].text
    private fun ComponentRig.focused() = field().config.getOrNull(SemanticsProperties.Focused) == true
    private fun submits() = link.calls.count { it == "submit" }
    private fun onDisk() = File(dir, "draft.txt").takeIf { it.isFile }?.readText()

    @Test fun theKeyboardClosesTheMicrophoneAndKeepsTheHeardWords() = panel {
        assistant.dictate(capture); frames()
        capture.listener!!.onPartial("kup mléko"); frames()
        click("Napsat")
        assertEquals("cancel", capture.calls.last())
        assertEquals("kup mléko", written())
        assertTrue(focused(), "writing starts at once")
        assertTrue(textMode)
        assertEquals(0, submits())
    }

    @Test fun theMicrophoneIconGoesBackAndNothingWrittenIsLost() = panel {
        textMode = true
        assistant.dictate(capture); frames(); type("kup mléko")
        click("Nadiktovat")
        capture.listener!!.onOpen()
        assertFalse(textMode)
        assertTrue(shows("kup mléko"))
        capture.listener!!.onPartial("a"); frames()
        click("Napsat")
        assertEquals("kup mléko a", written(), "one misheard word erases nothing")
        click("Nadiktovat")
        capture.listener!!.onFinal("chleba")
        until("stored") { submits() == 1 }
        assertEquals("kup mléko a chleba", link.dictations.values.single().text)
        until("cleared") { assistant.draft.isEmpty() }
    }

    @Test fun inTextModeNothingEverOpensTheMicrophone() = panel {
        textMode = true
        assistant.dictate(capture); frames()
        val starter = VoiceStarter(assistant, capture, on = { true }, background = kotlinx.coroutines.flow.MutableStateFlow(false), notice = {})
        click("Zavřít"); starter.tile(); frames()
        click("Zavřít"); starter.key(); frames()
        assistant.dictate(capture); frames()
        type("x"); click("Uložit"); until("card") { assistant.phase.value is VoicePhase.Card }
        click("Další")
        assertTrue(assistant.phase.value is VoicePhase.Writing)
        assertEquals(emptyList<String>(), capture.calls.toList())
        assistant.dismiss(); assistant.speak(capture)
        assertEquals("start", capture.calls.last(), "a dictation asked for by name")
        capture.listener!!.onOpen()
        assertFalse(textMode)
    }

    @Test fun aTypedTextGoesOutOnce() = panel {
        textMode = true
        assistant.dictate(capture); frames(); type("Jarvisi, jak jsi na tom?")
        val save = all("Uložit").first { it.config.contains(SemanticsActions.OnClick) }.config[SemanticsActions.OnClick].action!!
        press(Key.Enter); save.invoke(); save.invoke(); press(Key.Enter)
        assistant.save()
        until("stored") { submits() == 1 }
        delay(100); frames()
        assertEquals(1, submits())
        assertEquals("Jarvisi, jak jsi na tom?", link.dictations.values.single().text)
        assertTrue(link.typed.isEmpty(), "nothing typed goes into a session without its tap")
    }

    /** The disk is slow: the field is closed, opened and saved again before the first save is through. */
    @Test fun aSecondSaveWhileTheFirstIsBeingStoredSendsNothing() = kotlinx.coroutines.runBlocking {
        val held = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        var holding = false
        val slow = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                if (holding) held.add(block) else Dispatchers.IO.dispatch(context, block)
            }
        }
        val a = VoiceAssistant(scope, link, VoiceQueue(dir), microphone = mic, io = slow, clock = { now })
        a.write(); delay(100); a.draft = "jen jednou"; delay(100)
        holding = true
        a.save()
        a.dismiss(); a.write(); a.save()
        delay(100)
        holding = false
        while (true) Dispatchers.IO.dispatch(coroutineContext, held.poll() ?: break)
        delay(500)
        assertEquals(1, submits())
    }

    @Test fun offlineItWaitsAsADictationDoesAndTheRetryIsTheSameOne() = panel {
        textMode = true
        link.server = false
        assistant.dictate(capture); frames(); type("zavolat účetní"); click("Uložit")
        until("queued") { (assistant.phase.value as? VoicePhase.Problem)?.queued == true }
        assertEquals("", assistant.draft)
        val id = assistant.pending.value.single().id
        link.server = true
        click("Zkusit znovu")
        until("sent") { link.dictations.isNotEmpty() }
        assertEquals(listOf(id), link.dictations.keys.toList())
    }

    @Test fun theTextOutlivesCloseAndRestartAndSecretsStayOffTheDisk() = panel {
        textMode = true
        assistant.dictate(capture); frames(); type("rozepsané")
        press(Key.Escape)
        assertEquals(VoicePhase.Idle, assistant.phase.value)
        until("written") { onDisk() == "rozepsané" }
        val again = newAssistant()
        until("read back") { again.draft == "rozepsané" }
        assistant.dictate(capture); frames()
        assertEquals("rozepsané", written())
        val key = "sk-ant-" + "x".repeat(30)
        type("klíč $key")
        until("removed") { onDisk() == null }
        click("Uložit")
        assertTrue(shows("Neuložím ho"))
        assertEquals("klíč $key", written())
        assertTrue(dir.walk().filter { it.isFile }.none { key in it.readText() })
        assertEquals(0, submits())
    }

    @Test fun aDictationStoredJustBeforeTheEndDoesNotComeBackAsADraft() = kotlinx.coroutines.runBlocking {
        link.server = false
        VoiceQueue(dir).put(com.clauderemote.voice.assistant.PendingDictation("p1", "dvakrát ne", now))
        VoiceQueue(dir).putDraft("dvakrát ne")
        val started = newAssistant()
        val end = System.nanoTime() + 10_000_000_000
        while (started.pending.value.size != 1 || onDisk() != null) { check(System.nanoTime() < end); delay(5) }
        assertEquals("", started.draft)
    }

    @Test fun enterSavesShiftEnterBreaksTheLineAndOnAPhoneEnterIsTheFields() {
        textMode = true
        panel {
            assistant.dictate(capture); frames(); type("a")
            press(Key.Enter, shift = true)
            assertEquals("a\n", written())
            assertEquals(0, submits())
        }
        assistant.dismiss(); assistant.draft = ""
        panel(keys = false) {
            assistant.dictate(capture); frames(); type("b")
            press(Key.Enter); delay(100); frames()
            assertEquals(0, submits())
            assertTrue(written().startsWith("b"))
        }
        assertEquals(null, voiceFieldKey(Key.Enter, shift = false, composing = true))
        assertEquals(VoiceFieldKey.SAVE, voiceFieldKey(Key.NumPadEnter, shift = false, composing = false))
    }

    @Test fun theShortcutOpensTheFieldDirectly() = panel {
        assertEquals(AppShortcut.WRITE, AppShortcuts.match(Key.I, keyDown = true, ctrl = true, shift = true, meta = false))
        VoiceStarter(assistant, capture, on = { true }, background = kotlinx.coroutines.flow.MutableStateFlow(false), notice = {}).write()
        frames()
        assertTrue(focused())
        assertTrue(textMode)
        assertEquals(emptyList<String>(), capture.calls.toList())
    }

    @Test fun writingNeedsNoMicrophone() = panel {
        val talk = mic.take(MicUser.JARVIS_TALK)!!
        assistant.dictate(capture); frames()
        click("Napsat")
        type("bez mikrofonu"); click("Nadiktovat")
        assertTrue(textMode, "a busy microphone changes nothing")
        assertEquals("bez mikrofonu", written())
        talk.release()
        capture.reason = "Chybí mikrofon."
        click("Uložit"); until("card") { submits() == 1 }
        assistant.dismiss(); assistant.dictate(capture); frames()
        assertEquals(emptyList<String>(), capture.calls.toList())
    }

    @Test fun theWikiIsAskedFromTheSameFieldOnlyWhereTheServerHasOne() {
        textMode = true
        panel {
            assistant.dictate(capture); frames(); type("kolik")
            assertFalse(shows("Zeptat se wiki"))
        }
        assistant.dismiss(); link.wiki = true; assistant.refresh()
        panel {
            assistant.dictate(capture)
            until("offered") { shows("Zeptat se wiki") }
            assertEquals("kolik", written())
            click("Zeptat se wiki")
            until("asked") { link.questions.isNotEmpty() }
            assertEquals("kolik", link.questions.values.single())
            until("cleared") { assistant.draft.isEmpty() }
        }
    }

    /** The desktop's window over a raw terminal: the field is a new window's and has the focus there. */
    @Test fun theOwnWindowHasTheFocusInTheField() = SceneRig.run(500, 1200, {
        VoicePanel(assistant, capture, emptyList(), VoiceWikiUiTest.NoActs, onTasks = {}, overTerminal = true, clock = { now }, enterSaves = true)
    }) {
        assistant.dictate(capture); frames()
        click("Napsat")
        frames(20)
        assertEquals(true, nodes().single { SemanticsActions.SetText in it.config }.config.getOrNull(SemanticsProperties.Focused))
    }

    @Test fun aTooLongQuestionIsRefusedAndStaysWhole() {
        textMode = true; link.wiki = true
        panel {
            assistant.refresh(); until("state") { assistant.overview.value != null }
            val long = "slovo ".repeat(400) + "konec"
            assistant.write(question = true); frames(); type(long)
            click("Zeptat se wiki")
            assertTrue(shows("moc dlouhé"))
            assertEquals(long, written())
            assertEquals(long, assistant.draft)
            assertTrue(link.questions.isEmpty())
            until("on disk") { onDisk() == long }
        }
    }

    @Test fun wordsDictatedAfterASecretAreNotLost() = panel {
        textMode = true
        assistant.dictate(capture); frames()
        val key = "sk-ant-" + "x".repeat(30)
        type(key); click("Nadiktovat")
        capture.listener!!.onFinal("a ještě chleba")
        until("back in the field") { shows("začíná") }
        assertEquals("$key a ještě chleba", written())
        assertTrue(shows("začíná „sk-a…“"))
        assertEquals(0, submits())
    }

    @Test fun aLinkToAHeadingIsNoSecretAndACodeIs() {
        val slug = "navod-k-instalaci-AbCdEf1234"
        val heading = "h-jak-na-to-po-restartu-serveru"
        assertEquals(null, com.clauderemote.storage.secretIn("viz https://wiki.example.com/doc/$slug#$heading ."))
        assertTrue(com.clauderemote.storage.secretIn("$slug#$heading") != null)
        listOf("?code=$slug", "?token=$slug", "?x=1&api_key=$slug", "?state=$slug").forEach {
            assertTrue(com.clauderemote.storage.secretIn("https://example.com/a$it#$heading") != null, it)
        }
        assertEquals("AbCd1234", com.clauderemote.storage.secretIn("http://localhost:1/callback?code=AbCd1234&state=zz"))
        assertTrue(com.clauderemote.storage.secretIn("https://example.com/$slug#$heading a $slug#$heading") != null)
    }

    @Test fun enterInAQuestionAsksAndInANoteSaves() {
        textMode = true; link.wiki = true
        panel {
            assistant.refresh(); until("state") { assistant.overview.value != null }
            assistant.write(question = true); frames(); type("kolik"); press(Key.Enter)
            until("asked") { link.questions.isNotEmpty() }
            assertEquals(0, submits())
            assistant.dismiss(); assistant.write(); frames(); type("poznámka"); press(Key.Enter)
            until("saved") { submits() == 1 }
            assertEquals(1, link.questions.size)
        }
    }

    @Test fun speakingIsRememberedOnlyOnceTheMicrophoneOpensAndAFailureReturnsToTheField() = panel {
        textMode = true
        assistant.dictate(capture); frames()
        click("Nadiktovat")
        assertTrue(textMode, "nothing is open yet")
        capture.listener!!.onError("Mikrofon není povolený."); frames()
        assertTrue(textMode)
        assertEquals(VoicePhase.Writing(question = false, note = "Mikrofon není povolený."), assistant.phase.value)
        click("Nadiktovat")
        capture.listener!!.onPartial("ahoj")
        assertFalse(textMode)
    }

    @Test fun theShortcutOverTheOpenFieldDoesNothingAndARefusalKeepsTheQuestion() = panel {
        assistant.write(question = true); frames(); type("sk-ant-abc")
        assistant.write(); frames()
        assertEquals(VoicePhase.Writing(question = true), assistant.phase.value)
        click("Uložit")
        assertEquals(true, (assistant.phase.value as VoicePhase.Writing).question)
    }

    @Test fun aHeldWriteShortcutStartsOnce() = panel {
        var at = 0L
        val starter = VoiceStarter(assistant, capture, on = { true }, background = kotlinx.coroutines.flow.MutableStateFlow(false), notice = {}, nowMs = { at })
        starter.write(); frames(); click("Zavřít")
        at += 600; starter.write(); frames()
        assertEquals(VoicePhase.Idle, assistant.phase.value)
        at += 2_000; starter.write()
        assertTrue(assistant.phase.value is VoicePhase.Writing)
    }

    @Test fun theDraftIsWrittenOnceTypingRestsAndAtOnceBeforeTheMicrophone() = kotlinx.coroutines.runBlocking {
        assistant.write(); delay(100)
        assistant.draft = "první"
        delay(200)
        assertEquals(null, onDisk(), "not with every letter")
        assistant.speak(capture)
        delay(200)
        assertEquals("první", onDisk())
        assistant.cancel()
        assistant.draft = "druhá"
        assistant.dismiss()
        delay(200)
        assertEquals("druhá", onDisk(), "the close of the panel")
    }

    @Test fun aFailedWriteIsTriedAgain() = kotlinx.coroutines.test.runTest {
        val io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)
        val a = VoiceAssistant(backgroundScope, link, VoiceQueue(dir), microphone = mic, io = io, clock = { now })
        testScheduler.runCurrent()
        File(dir, "draft.txt/x").mkdirs()
        a.draft = "drž se"
        testScheduler.advanceTimeBy(2_000); testScheduler.runCurrent()
        safeDeleteTree(File(dir, "draft.txt"))
        testScheduler.advanceTimeBy(20_000); testScheduler.runCurrent()
        assertEquals("drž se", onDisk())
    }

    @Test fun textTypedBeforeTheStoredDraftIsReadIsJoinedWithIt() = kotlinx.coroutines.runBlocking {
        VoiceQueue(dir).putDraft("uložené")
        val held = java.util.concurrent.ConcurrentLinkedQueue<Pair<kotlin.coroutines.CoroutineContext, Runnable>>()
        var holding = true
        val slow = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                if (holding) held.add(context to block) else Dispatchers.IO.dispatch(context, block)
            }
        }
        val a = VoiceAssistant(scope, link, VoiceQueue(dir), microphone = mic, io = slow, clock = { now })
        a.draft = "nové"
        a.flushDraft()
        delay(200)
        holding = false
        while (true) { val (c, b) = held.poll() ?: break; Dispatchers.IO.dispatch(c, b) }
        delay(1_500)
        assertEquals("uložené nové", a.draft)
        assertEquals("uložené nové", onDisk())
    }

    @Test fun theEnterThatSavedIsNobodyElsesUntilReleased() {
        val source = object : java.awt.Component() {}
        fun event(id: Int, at: Long) = java.awt.event.KeyEvent(
            source, id, at, 0,
            if (id == java.awt.event.KeyEvent.KEY_TYPED) java.awt.event.KeyEvent.VK_UNDEFINED else java.awt.event.KeyEvent.VK_ENTER, '\n',
        )
        fun pressed(at: Long) = com.clauderemote.desktop.swallowSpentEnter(event(java.awt.event.KeyEvent.KEY_PRESSED, at))
        fun released(at: Long) = com.clauderemote.desktop.swallowSpentEnter(event(java.awt.event.KeyEvent.KEY_RELEASED, at))
        textMode = true
        panel { assistant.dictate(capture); frames(); type("a"); press(Key.Enter) }
        assertTrue(com.clauderemote.desktop.swallowSpentEnter(event(java.awt.event.KeyEvent.KEY_TYPED, 1_000)))
        assertTrue(pressed(1_500), "the first repeat")
        assertTrue(released(1_530)); assertTrue(pressed(1_530), "X11 repeats as a release and a press")
        assertTrue(pressed(1_560))
        assertTrue(released(1_600))
        assertFalse(pressed(1_900), "the next press is anybody's")
        assertFalse(released(1_950))
    }

    @Test fun theEnterAndEscapeOfACompositionAreTheInputMethods() {
        assertEquals(null, voiceFieldKey(Key.Escape, shift = false, composing = true))
        assertEquals(VoiceFieldKey.CLOSE, voiceFieldKey(Key.Escape, shift = false, composing = false))
        val awt = java.awt.event.KeyEvent(object : java.awt.Component() {}, java.awt.event.KeyEvent.KEY_PRESSED, 0, java.awt.event.KeyEvent.CTRL_DOWN_MASK or java.awt.event.KeyEvent.SHIFT_DOWN_MASK, java.awt.event.KeyEvent.VK_I, 'I')
        assertEquals(null, com.clauderemote.desktop.shortcutOf(awt), "the main window's own dispatcher has it")
    }

    @Test fun overARawTerminalSavingKeepsTheWindow() {
        textMode = true
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        link.whileRunning = { if (it == "submit") held.await() }
        var windows = 0
        SceneRig.run(500, 1200, {
            VoicePanel(assistant, capture, emptyList(), VoiceWikiUiTest.NoActs, onTasks = {}, overTerminal = true, clock = { now }, enterSaves = true)
        }) {
            assistant.dictate(capture); frames(); type("a")
            val before = nodes().last().root
            click("Uložit")
            assertTrue(assistant.phase.value is VoicePhase.Sorting)
            if (nodes().last().root !== before) windows++
            held.complete(Unit)
        }
        assertEquals(0, windows)
    }

    private fun invented(n: Int, from: Int = 0) = "Ab3dE6gH9jK2mN5pQ8sT1vW4yZ7_-cF".let { a -> String(CharArray(n) { a[(it + from) % a.length] }) }

    @Test fun aKeyOrACodeBesideALinkIsStillASecret() {
        val code = invented(43)
        val state = invented(43, 7)
        val key = "sk-ant-api03-" + invented(93, 3)
        listOf(
            "https://example.com/navod-k-instalaci-abcdef#$key",
            "https://example.com/x-$key#h-nejaky-dlouhy-nadpis",
            "(https://example.com/a)$code#$state",
            "https://example.com/a,$code#$state",
            "https://example.com/a;$code#$state",
            "https://example.com/a|$code#$state",
            "https://example.com/a.$code#$state",
            "https://$code#$state",
            "https://example.com/doc/slug-AbCdEf1234567890#h-nadpis#$code#$state",
        ).forEach { assertTrue(com.clauderemote.storage.secretIn(it) != null, it) }
        assertEquals(null, com.clauderemote.storage.secretIn("viz (https://example.com/doc/navod-k-instalaci-AbCdEf1234#h-jak-na-to-po-restartu)."))
    }

    /** Whatever the rule before caught and this one lets through is a link to a heading. */
    @Test fun onlyHeadingLinksAreNewlyAllowed() {
        val before = Regex("(?<![A-Za-z0-9_-])[A-Za-z0-9_-]{20,}+#[A-Za-z0-9_-]{20}|sk-ant-")
        val path = Regex("(?s).*https?://[^/?#\\s,;)|]+/(?:[^?#\\s,;)|]*/)?")
        val heads = listOf(
            "", "viz ", "https://", "https://example.com/", "https://example.com/doc/", "(https://example.com/a)", "https://example.com/a,",
            "https://example.com/a;", "https://example.com/a|", "https://example.com/a.", "https://example.com/a#", "https://example.com/a ",
            "https://example.com/?x=", "https://example.com/p?token=1&y=/", "<https://example.com/a>", "https://example.com/a?/",
        )
        val code = invented(43)
        val bodies = listOf(
            "$code#${invented(43, 5)}", "sk-ant-api03-${invented(80)}", "x-sk-ant-api03-${invented(80)}#h-nejaky-dlouhy-nadpis",
            "navod-k-instalaci-AbCdEf1234#h-jak-na-to-po-restartu", "navod-k-instalaci-AbCdEf1234#sk-ant-${invented(40)}",
            "a/$code#${invented(43, 5)}", "$code#${invented(25, 2)}#$code#${invented(25)}",
        )
        val tails = listOf("", " .", ")", "#x", ",b", "?token=1", " $code#${invented(43, 9)}")
        var allowed = 0
        for (h in heads) for (b in bodies) for (t in tails) {
            val text = h + b + t
            if (!before.containsMatchIn(text) || com.clauderemote.storage.secretIn(text) != null) continue
            allowed++
            assertFalse("sk-ant-" in text, text)
            before.findAll(text).forEach { assertTrue(path.matches(text.substring(0, it.range.first)), text) }
        }
        assertTrue(allowed > 0)
    }

    @Test fun theEnterIsAskedWithTheTextAsItIsNow() {
        textMode = true; link.wiki = true
        panel {
            assistant.refresh(); until("state") { assistant.overview.value != null }
            assistant.write(question = true); frames(); type("kol")
            // no frame between the last letter and the key
            field().config[SemanticsActions.SetText].action!!.invoke(androidx.compose.ui.text.AnnotatedString("kolik"))
            press(Key.Enter)
            until("asked") { link.questions.isNotEmpty() }
            assertEquals("kolik", link.questions.values.single())
        }
    }

    @Test fun theLimitOfALostReleaseCountsFromTheSpendingPress() {
        VoiceEnter.spend(10_000)
        assertTrue(VoiceEnter.swallow(true, 10_900), "a held key's first repeat")
        VoiceEnter.spend(20_000)
        assertFalse(VoiceEnter.swallow(true, 21_200), "the release went elsewhere: a later Enter is wanted")
    }

    @Test fun quittingHasAJobToWaitFor() = kotlinx.coroutines.runBlocking {
        assistant.write(); delay(100)
        assistant.draft = "poslední písmena"
        assistant.flushDraft()!!.join()
        assertEquals("poslední písmena", onDisk())
    }

    @Test fun manyFailedWritesLeaveOneRetry() {
        var failed = 0
        val saved = com.clauderemote.util.FileLogger.platformLog
        com.clauderemote.util.FileLogger.platformLog = { _, _, message, _ -> if ("draft not written" in message) failed++ }
        try {
            kotlinx.coroutines.test.runTest {
                val io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)
                val a = VoiceAssistant(backgroundScope, link, VoiceQueue(dir), microphone = mic, io = io, clock = { now })
                testScheduler.runCurrent()
                File(dir, "draft.txt/x").mkdirs()
                a.draft = "x"
                repeat(3) { a.flushDraft(); testScheduler.advanceTimeBy(4_000); testScheduler.runCurrent() }
                val before = failed
                testScheduler.advanceTimeBy(15_000); testScheduler.runCurrent()
                assertEquals(1, failed - before)
            }
        } finally {
            com.clauderemote.util.FileLogger.platformLog = saved
        }
    }

    @Test fun pictures() {
        val out = System.getenv("CR_SHOTS")?.takeIf { it.isNotBlank() }?.let(::File)?.also { it.mkdirs() }
        link.wiki = true
        listOf(
            Triple("320-pismo16", 320 to 640, 1.6f), Triple("320-nad-klavesnici", 320 to 340, 1.6f), Triple("393", 393 to 800, 1f), Triple("desktop", 1280 to 800, 1f),
        ).forEach { (tag, size, font) ->
            listOf(true, false).forEach { light ->
                fun shot(name: String, prepare: suspend ComponentRig.() -> Unit) = panel(size.first, size.second, font, light) {
                    assistant.refresh(); until("state") { assistant.overview.value != null }
                    prepare(); frames()
                    // the buttons stay on the screen
                    all("Uložit").ifEmpty { all("Hotovo") }.forEach { assertTrue(it.boundsInRoot.bottom <= size.second && it.boundsInRoot.height > 20, "$name $tag ${it.boundsInRoot}") }
                    out?.let { File(it, "$name-$tag-${if (light) "svetle" else "tmave"}.png").writeBytes(Image.makeFromBitmap(pixels()).encodeToData(EncodedImageFormat.PNG)!!.bytes) }
                    assistant.cancel(); assistant.dismiss(); assistant.draft = ""
                }
                shot("posloucham") { textMode = false; assistant.speak(capture); capture.listener!!.onOpen(); capture.listener!!.onPartial("kup mléko a chleba") }
                shot("prazdne") { textMode = true; assistant.dictate(capture) }
                shot("napsane") { textMode = true; assistant.dictate(capture); frames(); type("Zítra v devět zavolat účetní kvůli daním a poslat jí faktury za prosinec.\nA koupit známky.") }
                shot("otazka") { textMode = true; assistant.write(question = true); frames(); type("Kolik platíme za hosting?") }
                shot("nizko") { textMode = true; assistant.dictate(capture); frames(); type("řádek\n".repeat(12)) }
            }
        }
    }
}
