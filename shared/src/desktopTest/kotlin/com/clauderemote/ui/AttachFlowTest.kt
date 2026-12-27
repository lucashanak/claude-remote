package com.clauderemote.ui

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SshServer
import com.clauderemote.session.AttachKind
import com.clauderemote.session.AttachRequests
import com.clauderemote.session.Pick
import com.clauderemote.storage.DraftStore
import com.clauderemote.session.service.WaitingUploads
import com.clauderemote.testsupport.safeDeleteTree
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A photo, a picked picture or file on its way into a draft. Each [Phone] is one process over the same directory. */
@OptIn(ExperimentalCoroutinesApi::class)
class AttachFlowTest {
    private val dir = Files.createTempDirectory("attach").toFile()
    private val root = File(dir, "capture")
    private val draftFile = File(dir, "drafts.json")
    private var clock = System.currentTimeMillis()

    @AfterTest fun clean() = safeDeleteTree(dir)

    private fun tab(id: String, conversation: String? = "c-$id", server: String = "s") = ClaudeSession(
        id = id, server = SshServer(id = server, name = server, host = "127.0.0.1", username = "u"), folder = "/w", mode = ClaudeMode.YOLO,
        model = ClaudeModel.DEFAULT, tmuxSessionName = "claude-server-w", connectionType = ConnectionType.SSH, claudeSessionId = conversation,
    )

    private inner class Phone(test: TestScope, var tabs: List<ClaudeSession> = listOf(tab("a"), tab("b")), val seen: MutableSet<String> = HashSet(), login: String? = null) {
        val requests = AttachRequests(root) { clock }
        val drafts = PromptDrafts(test.backgroundScope, StandardTestDispatcher(test.testScheduler)) { clock }.apply { install(DraftStore(draftFile)); sync(tabs, seen, login) }
        val said = mutableListOf<String>()
        val uploaded = mutableListOf<String>()
        var upload: suspend (String) -> Unit = {}
        var read: (File) -> ByteArray = { it.readBytes() }
        val flow = AttachFlow(
            requests, drafts, test.backgroundScope, { tabs },
            prepare = { kind, file, name -> if (file.readText() == "broken") throw IOException("not a picture"); read(file) to if (kind == AttachKind.GALLERY) "$name.jpg" else name },
            upload = { session, bytes, name -> uploaded += "$session $name ${bytes.decodeToString()}"; upload(name); "/u/$name" },
            say = { said += it }, now = { clock },
        )
        fun photo(tab: String, content: String? = "foto") = flow.begin(AttachKind.PHOTO, tabs.single { it.id == tab })!!.also { r ->
            content?.let { flow.photoFile(r).writeText(it); flow.photoFile(r).setLastModified(clock) }
        }
        fun files(tab: String) = drafts.of(tab).files.map { it.replace(Regex("foto-\\d{8}-\\d{6}"), "foto") }
    }

    private fun picks(vararg names: String) = names.map { n -> Pick(n) { "obsah $n".byteInputStream() } }
    private fun leftOnPhone() = root.list().orEmpty().toList()

    /** Two sessions, the answers in the other order and with the other session on the screen: each goes home. */
    @Test fun aPhotoComesToTheSessionItWasTakenFor() = runTest {
        val p = Phone(this)
        val a = p.photo("a", "prvni"); val b = p.photo("b", "druha")
        p.flow.answered(b.id); p.flow.answered(a.id); runCurrent()
        assertEquals(listOf("/u/foto.jpg"), p.files("a")); assertEquals(listOf("/u/foto.jpg"), p.files("b"))
        assertEquals(setOf("a prvni", "b druha"), p.uploaded.map { it.replace(Regex(" foto\\S+"), "") }.toSet())
        assertEquals(emptyList(), leftOnPhone())
    }

    @Test fun theSameAnswerTwiceIsOneAttachment() = runTest {
        val p = Phone(this); val r = p.photo("a")
        p.flow.answered(r.id); p.flow.answered(r.id); runCurrent(); p.flow.answered(r.id); p.flow.cancelled(r.id); runCurrent()
        assertEquals(1, p.files("a").size); assertEquals(1, p.uploaded.size)
    }

    @Test fun comingBackWithoutAPhotoLeavesNothing() = runTest {
        val p = Phone(this); val r = p.photo("a", null)
        p.flow.cancelled(r.id); runCurrent()
        assertTrue(p.drafts.of("a").isEmpty); assertEquals(emptyList(), leftOnPhone()); assertEquals(emptyList(), p.said)
    }

    @Test fun aPhoneWithoutACameraSaysSo() = runTest {
        val p = Phone(this); p.flow.noApp(p.photo("a", null))
        assertEquals(listOf("V telefonu není aplikace fotoaparátu"), p.said); assertEquals(emptyList(), leftOnPhone())
    }

    /** The phone ended the app under the camera; the Activity created again gets the answer. */
    @Test fun theAnswerCountsAlsoAfterTheEndOfTheApp() = runTest {
        val old = Phone(this); old.drafts.of("a").setInput("popis"); val r = old.photo("a")
        runCurrent()
        val p = Phone(this)
        assertEquals(listOf(r.id), p.flow.expect().map { it.id })
        p.flow.recover(); runCurrent()
        assertEquals(emptyList(), p.uploaded, "its answer is still to come")
        p.flow.answered(r.id); runCurrent()
        assertEquals(listOf("/u/foto.jpg"), p.files("a")); assertEquals("popis", p.drafts.of("a").text.text)
        assertEquals(emptyList(), p.flow.expect())
    }

    /** A notification over the camera opens a second Activity: it must leave alone what the first one waits for. */
    @Test fun aSecondActivityDoesNotTakeOrDeleteWhatTheFirstOneWaitsFor() = runTest {
        val p = Phone(this); val full = p.photo("a"); val empty = p.photo("b", null)
        clock += 25 * 3_600_000L
        p.flow.recover(); advanceTimeBy(60_000); runCurrent()
        assertEquals(setOf(full.id, empty.id), leftOnPhone().toSet()); assertEquals(emptyList(), p.uploaded)
        p.flow.answered(full.id); runCurrent()
        assertEquals(1, p.files("a").size)
    }

    /** The app was swiped away with the camera open, so the answer never comes; the photo is there. */
    @Test fun aPhotoWhoseAnswerNobodyGetsIsTakenOnceItIsWhole() = runTest {
        val old = Phone(this); val r = old.photo("a"); old.photo("b", null)
        val p = Phone(this)
        p.flow.recover(); runCurrent()
        assertEquals(emptyList(), p.uploaded, "it may still be being written")
        clock += 31_000; advanceTimeBy(32_000); runCurrent()
        assertEquals(listOf("/u/foto.jpg"), p.files("a")); assertTrue(p.drafts.of("b").isEmpty)
        p.flow.answered(r.id); runCurrent(); assertEquals(1, p.files("a").size, "the answer after all")
        assertEquals(1, leftOnPhone().size, "the one without a photo waits")
        clock += 24 * 3_600_000L
        Phone(this).flow.recover(); runCurrent(); assertEquals(emptyList(), leftOnPhone())
    }

    @Test fun aRequestThatNobodyWaitsForAnyMoreIsRecoveredInTheSameProcess() = runTest {
        val p = Phone(this); val r = p.photo("a"); clock += 60_000
        p.flow.release(listOf(r.id)); p.flow.recover(); runCurrent()
        assertEquals(1, p.files("a").size)
    }

    @Test fun anInterruptedUploadGoesOnInTheNextRun() = runTest {
        val old = Phone(this); val r = old.flow.begin(AttachKind.GALLERY, tab("a"))!!
        val never = CompletableDeferred<Unit>()
        old.upload = { if (it == "2.jpg") never.await() }
        old.flow.answered(r.id) { old.requests.fetch(it.id, it.kind, picks("1", "2", "3"), free = 1L shl 40) }; runCurrent()
        assertEquals(listOf("/u/1.jpg"), old.files("a"))
        val p = Phone(this); assertEquals(listOf("/u/1.jpg"), p.files("a"), "the draft was on the disk before the file was deleted")
        p.flow.recover(); runCurrent()
        assertEquals(listOf("/u/1.jpg", "/u/2.jpg", "/u/3.jpg"), p.files("a")); assertEquals(emptyList(), leftOnPhone())
        assertEquals(listOf("a 2.jpg obsah 2", "a 3.jpg obsah 3"), p.uploaded)
    }

    /** Too old to be uploaded without being asked; before it goes from the phone the user hears of it. */
    @Test fun anInterruptedUploadOlderThanADayIsSaidBeforeItGoes() = runTest {
        val p = Phone(this); p.upload = { awaitCancellation() }
        p.flow.answered(p.photo("a").id); val r = p.flow.begin(AttachKind.FILE, tab("b", server = "s2"))!!
        p.flow.answered(r.id) { p.requests.fetch(it.id, it.kind, picks("1", "2"), free = 1L shl 40) }; runCurrent()
        p.photo("b", null) // not answered: nothing was promised
        clock += 25 * 3_600_000L
        val n = Phone(this); n.flow.recover(); runCurrent()
        val said = n.said.single(); assertTrue(said.startsWith("Do 24 hodin se nenahrálo, přidej znovu: "), said)
        assertEquals(listOf("1", "2", "foto.jpg"), said.substringAfter(": ").replace(Regex("foto-\\d{8}-\\d{6}"), "foto").split(", ").sorted())
        assertEquals(emptyList(), n.uploaded); assertEquals(emptyList(), n.drafts.of("a").failed); assertEquals(emptyList(), leftOnPhone())
        advanceTimeBy(60_000); runCurrent(); assertEquals(1, n.said.size)
    }

    @Test fun whatIsLostIsToldWhileItIsStillInThePhone() {
        val old = AttachRequests(root) { clock }; old.take(old.open(AttachKind.PHOTO, tab("a")).id)
        clock += 25 * 3_600_000L; var there = -1
        AttachRequests(root) { clock }.left { there = leftOnPhone().size }
        assertEquals(1, there); assertEquals(emptyList(), leftOnPhone())
    }

    /** What this process still works on is neither old nor lost. */
    @Test fun anUploadThatRunsForADayIsLeftAlone() = runTest {
        val p = Phone(this); val gate = CompletableDeferred<Unit>(); p.upload = { gate.await() }
        p.flow.answered(p.photo("a").id); runCurrent(); clock += 25 * 3_600_000L
        p.flow.recover(); runCurrent(); assertEquals(emptyList(), p.said); assertEquals(1, leftOnPhone().size)
        gate.complete(Unit); runCurrent(); assertEquals(1, p.files("a").size)
    }

    /** A running upload is cancelled: the next file of that server has its turn. */
    @Test fun aCancelledUploadGivesItsTurnBack() = runTest {
        val p = Phone(this); val gate = CompletableDeferred<Unit>(); p.upload = { gate.await() }
        p.flow.answered(p.photo("a").id); runCurrent(); assertEquals(1, p.uploaded.size)
        p.drafts.of("a").cancelUpload(); runCurrent(); p.upload = {}
        p.flow.answered(p.photo("b").id); runCurrent(); assertEquals(1, p.files("b").size)
    }

    @Test fun aCancelAfterTheAnswerChangesNothing() = runTest {
        val p = Phone(this); val gate = CompletableDeferred<Unit>(); p.upload = { gate.await() }
        val r = p.flow.begin(AttachKind.FILE, p.tabs[0])!!
        p.flow.answered(r.id) { p.requests.fetch(it.id, it.kind, picks("1", "2"), free = 1L shl 40) }; runCurrent()
        p.flow.cancelled(r.id); gate.complete(Unit); runCurrent()
        assertEquals(listOf("/u/1", "/u/2"), p.files("a"))
    }

    @Test fun aPickThatCannotBeCopiedLeavesNothing() = runTest {
        val p = Phone(this); val r = p.flow.begin(AttachKind.FILE, p.tabs[0])!!
        p.flow.answered(r.id) { throw IllegalStateException("x") }; runCurrent()
        assertEquals(emptyList(), leftOnPhone()); assertFalse(p.drafts.of("a").uploading)
    }

    @Test fun anEmptyFileIsNamedAndNotTriedAgain() = runTest {
        val p = Phone(this); val r = p.flow.begin(AttachKind.FILE, p.tabs[0])!!
        p.flow.answered(r.id) { p.requests.fetch(it.id, it.kind, listOf(Pick("prazdny") { "".byteInputStream() }), free = 1L shl 40) }; runCurrent()
        assertEquals(listOf("prazdny"), p.drafts.of("a").failed); assertFalse(p.drafts.of("a").canRetry); assertEquals(emptyList(), leftOnPhone())
    }

    @Test fun anInterruptedPickIsSaid() = runTest {
        val old = Phone(this); val r = old.flow.begin(AttachKind.FILE, tab("a"))!!
        old.requests.take(r.id)
        val p = Phone(this); p.flow.recover(); runCurrent()
        assertEquals(listOf("Výběr příloh se přerušil, vyber je znovu"), p.said); assertEquals(emptyList(), leftOnPhone())
    }

    /** The name of the tmux session is the same for every session of the folder. */
    @Test fun aPhotoOfAClosedSessionGoesOnlyToTheSameConversation() = runTest {
        for ((now, home) in listOf(listOf(tab("n", "c-a")) to true, listOf(tab("n", "c-n")) to false, listOf(tab("n", "c-a", server = "s2")) to false, emptyList<ClaudeSession>() to false)) {
            val r = Phone(this).photo("a")
            val p = Phone(this, now); p.flow.expect(); p.flow.answered(r.id); runCurrent()
            assertEquals(if (home) listOf("/u/foto.jpg") else emptyList(), p.files("n"), "$now")
            assertEquals(if (home) emptyList() else listOf("Session už není otevřená, příloha se nepřidala"), p.said)
            assertEquals(emptyList(), leftOnPhone())
            File(dir, "drafts.json").delete() // the next round is another phone
        }
        val r = Phone(this, listOf(tab("a", null))).photo("a")
        val p = Phone(this, listOf(tab("n", null))); p.flow.answered(r.id); runCurrent()
        assertTrue(p.drafts.of("n").isEmpty, "not knowing the conversation is no match")
    }

    @Test fun aFailedUploadIsTriedThreeTimesAndCanBeTriedAgain() = runTest {
        val p = Phone(this); val r = p.photo("a"); val d = p.drafts.of("a")
        p.upload = { throw IOException("offline") }
        p.flow.answered(r.id); runCurrent()
        assertEquals(3, p.uploaded.size); assertTrue(d.canRetry); assertEquals(1, d.failed.size); assertFalse(d.uploading)
        d.setInput("neco jineho"); d.sent("neco jineho")
        assertEquals(1, d.failed.size, "a message sent meanwhile does not lose the photo")
        p.upload = {}
        d.retryFailed(); runCurrent()
        assertEquals(listOf("/u/foto.jpg"), p.files("a")); assertEquals(emptyList(), d.failed); assertEquals(emptyList(), leftOnPhone())
    }

    @Test fun closingTheFailureDeletesThePhoto() = runTest {
        val p = Phone(this); val r = p.photo("a"); p.upload = { throw IOException("offline") }
        p.flow.answered(r.id); runCurrent(); assertEquals(1, leftOnPhone().size)
        p.drafts.of("a").closeFailed()
        assertEquals(emptyList(), leftOnPhone()); assertEquals(emptyList(), p.drafts.of("a").failed)
    }

    @Test fun whatCannotBeReadIsNamedAndNotTriedAgain() = runTest {
        val p = Phone(this); val d = p.drafts.of("a")
        val r = p.flow.begin(AttachKind.GALLERY, tab("a"))!!
        p.flow.answered(r.id) { p.requests.fetch(it.id, it.kind, listOf(Pick("dobry") { "x".byteInputStream() }, Pick("spatny") { "broken".byteInputStream() }, Pick("zadny") { null }), free = 1L shl 40) }
        runCurrent()
        assertEquals(listOf("/u/dobry.jpg"), d.files); assertEquals(listOf("zadny", "spatny"), d.failed)
        assertFalse(d.canRetry); assertEquals(1, p.uploaded.size); assertEquals(emptyList(), leftOnPhone())
        p.flow.answered(p.photo("a", "").id); runCurrent()
        assertEquals(1, p.uploaded.size, "an empty photo"); assertEquals(3, d.failed.size)
    }

    @Test fun cancellingDeletesTheFilesAndSoDoesClosingTheSession() = runTest {
        val p = Phone(this); val d = p.drafts.of("a"); p.upload = { CompletableDeferred<Unit>().await() }
        p.flow.answered(p.photo("a").id); runCurrent(); assertTrue(d.uploading)
        d.cancelUpload(); runCurrent()
        assertFalse(d.uploading); assertEquals(emptyList(), leftOnPhone()); assertEquals(emptyList(), d.failed)
        p.flow.answered(p.photo("a").id); runCurrent()
        p.drafts.sync(listOf(tab("b")), hashSetOf("a", "b")); runCurrent()
        assertEquals(emptyList(), leftOnPhone())
    }

    /** Text written while the photo goes stays, and Send waits for the photo. */
    @Test fun theDraftGoesOnWhileThePhotoIsUploaded() = runTest {
        val p = Phone(this); val d = p.drafts.of("a"); val gate = CompletableDeferred<Unit>(); p.upload = { gate.await() }
        d.setInput("co je"); p.flow.answered(p.photo("a").id); runCurrent()
        d.setInput("co je na fotce"); assertTrue(d.uploading)
        gate.complete(Unit); runCurrent()
        assertEquals("co je na fotce", d.text.text); assertEquals(1, d.files.size); assertFalse(d.uploading)
    }

    // ---- the end of the app in the other moments ----

    @Test fun thePickIsKeptWhenTheAppEndsDuringItsFirstUpload() = runTest {
        val old = Phone(this); val r = old.flow.begin(AttachKind.GALLERY, tab("a"))!!; old.upload = { CompletableDeferred<Unit>().await() }
        old.flow.answered(r.id) { old.requests.fetch(it.id, it.kind, picks("1", "2"), free = 1L shl 40) }; runCurrent()
        val p = Phone(this); p.flow.recover(); runCurrent()
        assertEquals(emptyList(), p.said); assertEquals(listOf("/u/1.jpg", "/u/2.jpg"), p.files("a"))
    }

    @Test fun whatWasUploadedBeforeTheEndIsNotCalledFailed() = runTest {
        val old = Phone(this); val r = old.flow.begin(AttachKind.GALLERY, tab("a"))!!; old.upload = { if (it == "2.jpg") CompletableDeferred<Unit>().await() }
        old.flow.answered(r.id) { old.requests.fetch(it.id, it.kind, picks("1", "2"), free = 1L shl 40) }; runCurrent()
        val p = Phone(this); p.flow.recover(); runCurrent()
        assertEquals(listOf("/u/1.jpg", "/u/2.jpg"), p.files("a")); assertEquals(emptyList(), p.drafts.of("a").failed)
    }

    /** The second look of [AttachFlow.recover] comes while the upload it started still runs. */
    @Test fun aSlowUploadAfterARestartGoesOnce() = runTest {
        val old = Phone(this); old.upload = { CompletableDeferred<Unit>().await() }; old.flow.answered(old.photo("a").id); runCurrent()
        val p = Phone(this); val gate = CompletableDeferred<Unit>(); p.upload = { gate.await() }
        p.flow.recover(); runCurrent(); clock += 40_000; advanceTimeBy(40_000); runCurrent()
        gate.complete(Unit); runCurrent()
        assertEquals(1, p.uploaded.size); assertEquals(1, p.files("a").size)
    }

    @Test fun aFreshPhotoIsTakenLaterInTheSameRun() = runTest {
        Phone(this).photo("a"); clock += 2_000
        val p = Phone(this); p.flow.recover(); repeat(40) { clock += 1_000; advanceTimeBy(1_000); runCurrent() }
        assertEquals(1, p.files("a").size)
    }

    // ---- one Activity after another, in the order Android calls them ----

    /** One Activity of [phone]: the answers go through what it registered, as in the phone's registry. */
    private inner class Screen(val phone: Phone, val hasApp: Boolean = true) {
        val registered = mutableListOf<String>()
        val opened = mutableListOf<String>()
        val part = AttachActivity(phone.flow) { r -> registered += r.id; { opened += r.id; hasApp } }
        /** [answers] wait for the Activity from before; Android gives them between onCreate and onResume. */
        fun start(restored: Boolean, answers: Screen.() -> Unit = {}) = apply { part.created(restored); answers(); part.resumed() }
        fun photo(id: String, taken: Boolean = true) { if (id in registered) part.photo(id, taken) }
    }
    private fun Phone.write(id: String) = File(requests.dir(id), AttachRequests.PHOTO_FILE).apply { writeText("foto"); setLastModified(clock) }

    /** The photo was confirmed, the phone ended the app during the upload, the user came back from the recent apps. */
    @Test fun anInterruptedUploadGoesOnInARestoredActivity() = runTest {
        val old = Phone(this); old.upload = { CompletableDeferred<Unit>().await() }
        val s = Screen(old).start(restored = false); s.part.launch(AttachKind.PHOTO, tab("a")); old.write(s.opened.single()); s.photo(s.opened.single()); runCurrent()
        assertEquals(1, old.uploaded.size)
        val p = Phone(this); Screen(p).start(restored = true); runCurrent()
        assertEquals(listOf("/u/foto.jpg"), p.files("a")); assertEquals(emptyList(), leftOnPhone())
    }

    @Test fun anInterruptedPickIsSaidInARestoredActivity() = runTest {
        val old = Phone(this); old.requests.take(old.flow.begin(AttachKind.FILE, tab("a"))!!.id)
        val p = Phone(this); Screen(p).start(restored = true); runCurrent()
        assertEquals(listOf("Výběr příloh se přerušil, vyber je znovu"), p.said)
    }

    /** Ended under the camera while another upload stood: the answer comes to the new Activity, the upload goes on. */
    @Test fun aRestoredActivityGetsTheAnswerAndTheRestGoesOn() = runTest {
        val old = Phone(this); old.upload = { CompletableDeferred<Unit>().await() }
        old.flow.answered(old.photo("b").id); runCurrent()
        val s = Screen(old).start(restored = false); s.part.launch(AttachKind.PHOTO, tab("a")); val id = s.opened.single(); old.write(id)
        val p = Phone(this); clock += 60_000
        Screen(p).start(restored = true) { runCurrent(); assertEquals(emptyList(), p.uploaded, "before the answer"); photo(id) }; runCurrent()
        assertEquals(1, p.files("a").size); assertEquals(1, p.files("b").size); assertEquals(2, p.uploaded.size)
    }

    @Test fun aPhotoCancelledInARestoredActivityIsNotAttached() = runTest {
        val s = Screen(Phone(this)).start(restored = false); s.part.launch(AttachKind.PHOTO, tab("a")); val id = s.opened.single(); s.phone.write(id); clock += 60_000
        val p = Phone(this); Screen(p).start(restored = true) { photo(id, taken = false) }; runCurrent(); advanceTimeBy(60_000); runCurrent()
        assertEquals(emptyList(), p.uploaded); assertEquals(emptyList(), leftOnPhone())
    }

    /** A notification opens another Activity before the restored one has its answer. */
    @Test fun aSecondActivityDoesNotTakeWhatTheRestoredOneWaitsFor() = runTest {
        val s = Screen(Phone(this)).start(restored = false); s.part.launch(AttachKind.PHOTO, tab("a")); val id = s.opened.single(); s.phone.write(id); clock += 60_000
        val p = Phone(this); val first = Screen(p); first.part.created(restored = true); Screen(p).start(restored = false); runCurrent()
        first.photo(id, taken = false); runCurrent()
        assertEquals(emptyList(), p.uploaded)
    }

    /** Restored, and no answer came before it was resumed: none will. */
    @Test fun aPhotoWithoutAnAnswerIsTakenByTheRestoredActivity() = runTest {
        val s = Screen(Phone(this)).start(restored = false); s.part.launch(AttachKind.PHOTO, tab("a")); s.phone.write(s.opened.single()); clock += 60_000
        val p = Phone(this); Screen(p).start(restored = true); runCurrent()
        assertEquals(1, p.files("a").size)
    }

    /** Turned, or finished, while an upload runs: the same process works on it already. */
    @Test fun anotherActivityLeavesARunningUploadAlone() = runTest {
        val p = Phone(this); val gate = CompletableDeferred<Unit>(); p.upload = { gate.await() }
        val s = Screen(p).start(restored = false); s.part.launch(AttachKind.PHOTO, tab("a")); p.write(s.opened.single()); s.photo(s.opened.single()); runCurrent()
        s.part.destroyed(finishing = true); Screen(p).start(restored = true); Screen(p).start(restored = false)
        runCurrent(); clock += 40_000; advanceTimeBy(40_000); runCurrent(); gate.complete(Unit); runCurrent()
        assertEquals(1, p.uploaded.size); assertEquals(1, p.files("a").size)
    }

    /** Swiped away under the camera, the process lives on: the next start takes the photo. Turned: the answer is still to come. */
    @Test fun onlyAFinishedActivityGivesUpItsAnswers() = runTest {
        val p = Phone(this); val s = Screen(p).start(restored = false); s.part.launch(AttachKind.PHOTO, tab("a")); p.write(s.opened.single()); clock += 60_000
        s.part.destroyed(finishing = false); Screen(p).start(restored = false); runCurrent(); assertEquals(emptyList(), p.uploaded)
        s.part.destroyed(finishing = true); Screen(p).start(restored = false); runCurrent(); assertEquals(1, p.files("a").size)
    }

    @Test fun aPickOfNothingAndAPhoneWithoutTheApp() = runTest {
        val p = Phone(this); val s = Screen(p, hasApp = false).start(restored = false)
        s.part.launch(AttachKind.FILE, tab("a")); assertEquals(listOf("V telefonu není aplikace pro výběr souborů"), p.said); assertEquals(emptyList(), leftOnPhone())
        val r = p.flow.begin(AttachKind.GALLERY, tab("a"))!!
        s.part.picked(r.id, 0) { error("nothing to copy") }; runCurrent()
        assertEquals(emptyList(), leftOnPhone()); assertEquals(1, p.said.size); assertEquals(emptyList(), p.drafts.of("a").failed)
        val q = p.flow.begin(AttachKind.GALLERY, tab("a"))!!
        s.part.picked(q.id, 1) { p.requests.fetch(it.id, it.kind, picks("1"), free = 1L shl 40) }; runCurrent()
        assertEquals(listOf("/u/1.jpg"), p.files("a"))
    }

    // ---- a full phone ----

    /** Nothing can be written below [f], as on a full phone, until [block] ends. */
    private fun full(vararg f: File, block: () -> Unit) {
        f.forEach { it.mkdirs(); assertTrue(it.setWritable(false)) }
        try { block() } finally { f.forEach { it.setWritable(true) } }
    }

    @Test fun aTapOnAFullPhoneSaysSoAndOpensNothing() = runTest {
        val p = Phone(this); val s = Screen(p).start(restored = false)
        full(root) { s.part.launch(AttachKind.PHOTO, tab("a")); s.part.launch(AttachKind.FILE, tab("a")) }
        assertEquals(List(2) { "V telefonu není místo, příloha se nepřidala" }, p.said)
        assertEquals(emptyList(), s.registered); assertEquals(emptyList(), leftOnPhone())
        s.part.launch(AttachKind.PHOTO, tab("a")); assertEquals(1, s.opened.size, "with room again")
    }

    @Test fun aPhotoTakenWithTheLastRoomStillComes() = runTest {
        val p = Phone(this); val r = p.photo("a"); val s = p.photo("b")
        full(p.requests.dir(r.id), p.requests.dir(s.id)) { p.flow.answered(r.id); p.flow.answered(r.id); p.flow.cancelled(s.id); runCurrent() }
        assertEquals(1, p.uploaded.size, "an answer counts once also when it cannot be written"); assertEquals(1, p.files("a").size); assertTrue(p.drafts.of("b").isEmpty)
        assertEquals(listOf("V telefonu není místo"), p.said)
        p.flow.recover(); clock += 60_000; runCurrent(); advanceTimeBy(40_000); runCurrent()
        assertEquals(1, p.uploaded.size, "what could not be deleted is not taken again")
    }

    /** Photos an ended app left, and no room: the start goes on, says it once and takes them. */
    @Test fun aStartOnAFullPhoneDoesNotFail() = runTest {
        val old = Phone(this); val ids = listOf(old.photo("a").id, old.photo("b").id); clock += 60_000
        val p = Phone(this)
        full(*ids.map { p.requests.dir(it) }.toTypedArray()) { Screen(p).start(restored = false); runCurrent() }
        assertEquals(listOf("V telefonu není místo"), p.said); assertEquals(2, p.uploaded.size)
    }

    @Test fun oneRequestThatFailsDoesNotStopTheOthers() = runTest {
        val old = Phone(this); old.photo("a"); old.photo("b"); clock += 60_000
        val p = Phone(this); var asked = 0
        val flow = AttachFlow(p.requests, p.drafts, backgroundScope, { if (asked++ == 0) error("odd") else p.tabs }, { _, f, n -> f.readBytes() to n }, { _, _, n -> "/u/$n" }, {}, { clock })
        flow.recover(); runCurrent()
        assertEquals(1, p.files("a").size + p.files("b").size)
    }

    // ---- the phone deleted its cache under the camera ----

    @Test fun aPhotoThatIsGoneIsSaid() = runTest {
        val p = Phone(this); val r = p.photo("a"); safeDeleteTree(root)
        p.flow.answered(r.id); runCurrent()
        assertEquals(listOf(AttachFlow.GONE), p.said); assertTrue(p.drafts.of("a").isEmpty); assertEquals(emptyList(), p.drafts.of("a").failed)
        p.flow.answered(r.id); assertEquals(1, p.said.size, "a second answer does nothing")
        val q = Phone(this); q.flow.answered(r.id); assertEquals(listOf(AttachFlow.GONE), q.said, "also in another process")
    }

    @Test fun aPickIsStillCopied() = runTest {
        val p = Phone(this); val r = p.flow.begin(AttachKind.GALLERY, tab("a"))!!; safeDeleteTree(root)
        p.flow.answered(r.id) { p.requests.fetch(it.id, it.kind, picks("1"), free = 1L shl 40) }; runCurrent()
        assertEquals(listOf("/u/1.jpg"), p.files("a")); assertEquals(emptyList(), p.said)
    }

    // ---- memory ----

    /** What an ended app left goes one by one: a file is read only when the one before it is uploaded. */
    @Test fun onlyOneFileOfAServerIsInTheMemory() = runTest {
        val old = Phone(this); old.upload = { CompletableDeferred<Unit>().await() }
        val tabs = listOf(tab("a"), tab("b"), tab("x", server = "s2")); old.tabs = tabs
        for (t in listOf("a", "a", "b", "x")) old.flow.answered(old.photo(t).id); runCurrent()
        val before = WaitingUploads.sessions.value // of the "ended" app
        val p = Phone(this, tabs); var read = 0; val gate = CompletableDeferred<Unit>()
        p.read = { read++; it.readBytes() }; p.upload = { gate.await() }
        p.flow.recover(); runCurrent()
        assertEquals(2, read, "one for each server"); assertEquals(setOf("a", "b", "x"), tabs.map { it.id }.filter { p.drafts.of(it).uploading }.toSet())
        assertEquals(before.size + 2, WaitingUploads.sessions.value.size, "the screen says that they wait")
        gate.complete(Unit); runCurrent()
        assertEquals(4, read); assertEquals(listOf(2, 1, 1), tabs.map { p.files(it.id).size }); assertEquals(before.sorted(), WaitingUploads.sessions.value.sorted())
    }

    @Test fun cancellingAWaitingUploadLeavesTheTurn() = runTest {
        val p = Phone(this); val gate = CompletableDeferred<Unit>(); p.upload = { gate.await() }
        p.flow.answered(p.photo("a").id); p.flow.answered(p.photo("b").id); runCurrent()
        p.drafts.of("b").cancelUpload(); runCurrent(); assertEquals(1, leftOnPhone().size); assertEquals(emptyList(), WaitingUploads.sessions.value)
        gate.complete(Unit); runCurrent(); assertEquals(1, p.files("a").size)
        p.flow.answered(p.photo("b").id); runCurrent(); assertEquals(1, p.files("b").size)
    }

    @Test fun aFileTooBigForTheMemoryIsNamedAndEnds() = runTest {
        for (inUpload in listOf(false, true)) {
            val p = Phone(this); val d = p.drafts.of("a")
            if (inUpload) p.upload = { throw OutOfMemoryError("test") } else p.read = { throw OutOfMemoryError("test") }
            p.flow.answered(p.photo("a").id); runCurrent()
            assertEquals(1, d.failed.size); assertFalse(d.canRetry); assertFalse(d.uploading); assertEquals(emptyList(), leftOnPhone(), "not again at the next start")
        }
    }

    // ---- the phone's copy goes only once the draft on the disk has the uploaded path ----

    @Test fun thePhotoStaysInThePhoneUntilTheDraftIsWritten() = runTest {
        val p = Phone(this); File(draftFile, "x").apply { parentFile.mkdirs(); writeText("") }
        p.flow.answered(p.photo("a").id); runCurrent()
        assertEquals(1, p.files("a").size); assertFalse(p.drafts.of("a").uploading, "the message can go meanwhile"); assertEquals(1, leftOnPhone().size)
        safeDeleteTree(draftFile); advanceTimeBy(40_000); runCurrent()
        assertEquals(emptyList(), leftOnPhone()); assertEquals(1, p.uploaded.size)
        assertEquals(p.files("a"), Phone(this).files("a"))
    }

    @Test fun aPhotoThatWentWithAMessageDoesNotStay() = runTest {
        val p = Phone(this); val d = p.drafts.of("a"); File(draftFile, "x").apply { parentFile.mkdirs(); writeText("") }
        p.flow.answered(p.photo("a").id); runCurrent(); assertEquals(1, leftOnPhone().size)
        d.sent(d.message()!!); advanceTimeBy(20_000); runCurrent()
        assertEquals(emptyList(), leftOnPhone())
    }

    /** One of a pick waits for the disk, another for "Zkusit znovu": neither takes the other with it. */
    @Test fun aRetryKeepsWhatIsNotWrittenYet() = runTest {
        val p = Phone(this); val d = p.drafts.of("a"); val r = p.flow.begin(AttachKind.GALLERY, tab("a"))!!
        File(draftFile, "x").apply { parentFile.mkdirs(); writeText("") }
        p.upload = { if (it == "2.jpg") throw IOException("offline") }
        p.flow.answered(r.id) { p.requests.fetch(it.id, it.kind, picks("1", "2"), free = 1L shl 40) }; runCurrent()
        assertEquals(listOf("/u/1.jpg"), d.files); assertTrue(d.canRetry)
        val phone = p.requests.dir(r.id)
        d.retryFailed(); runCurrent(); assertTrue(d.canRetry, "failed again")
        p.upload = {}; d.retryFailed(); runCurrent()
        assertEquals(listOf("/u/1.jpg", "/u/2.jpg"), d.files); assertEquals(setOf("0", "1", "request.json"), phone.list()!!.toSet())
        safeDeleteTree(draftFile); advanceTimeBy(40_000); runCurrent(); assertEquals(emptyList(), leftOnPhone())
        assertEquals(listOf("/u/1.jpg", "/u/2.jpg"), Phone(this).files("a"))
    }

    @Test fun closingAFailureKeepsWhatIsNotWrittenYet() = runTest {
        val p = Phone(this); val d = p.drafts.of("a"); val r = p.flow.begin(AttachKind.GALLERY, tab("a"))!!
        File(draftFile, "x").apply { parentFile.mkdirs(); writeText("") }
        p.upload = { if (it == "2.jpg") throw IOException("offline") }
        p.flow.answered(r.id) { p.requests.fetch(it.id, it.kind, picks("1", "2"), free = 1L shl 40) }; runCurrent()
        d.retryFailed(); runCurrent(); d.closeFailed()
        assertEquals(setOf("0", "request.json"), p.requests.dir(r.id).list()!!.toSet())
    }

    @Test fun cancellingAfterAFailureLeavesNothingInThePhone() = runTest {
        val p = Phone(this); val r = p.flow.begin(AttachKind.GALLERY, tab("a"))!!
        p.upload = { if (it == "1.jpg") throw IOException("offline") else CompletableDeferred<Unit>().await() }
        p.flow.answered(r.id) { p.requests.fetch(it.id, it.kind, picks("1", "2", "3"), free = 1L shl 40) }; runCurrent()
        p.drafts.of("a").cancelUpload(); runCurrent()
        assertEquals(emptyList(), leftOnPhone())
    }

    @Test fun duringALoginThePathOfThePhotoIsWrittenAndTheTextIsNot() = runTest {
        val p = Phone(this, login = "a"); val d = p.drafts.of("a"); d.setInput("mozna kod")
        p.flow.answered(p.photo("a").id); runCurrent()
        assertEquals(emptyList(), leftOnPhone())
        val next = Phone(this); assertEquals(1, next.files("a").size); assertEquals("", next.drafts.of("a").text.text)
    }

    // ---- what is copied from a pick ----

    private fun fetched(kind: AttachKind, free: Long, vararg sizes: Long): Pair<List<String>, List<String>> {
        val requests = AttachRequests(root) { clock }; val r = requests.open(kind, tab("a"))
        val picked = requests.fetch(r.id, kind, sizes.mapIndexed { i, n -> Pick("$i") { zeros(n) } }, free)
        for (f in picked.files) assertEquals(sizes[f.name.toInt()], File(requests.dir(r.id), f.file).length())
        assertEquals(picked.files.size + 1, requests.dir(r.id).list()!!.size, "nothing of a refused file stays")
        requests.done(r.id)
        return picked.files.map { it.name } to picked.refused
    }
    private fun zeros(size: Long) = object : java.io.InputStream() {
        var left = size
        override fun read(): Int = if (left-- > 0) 0 else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int { if (left <= 0) return -1; val n = minOf(left, len.toLong()).toInt(); left -= n; return n }
    }

    @Test fun aFileTooBigIsRefusedAndNotCut() {
        val mb = 1L shl 20; val plenty = 1L shl 40
        assertEquals(listOf("0") to listOf("1 (nad 50 MB, spolu nad 100 MB)"), fetched(AttachKind.FILE, plenty, 50 * mb, 50 * mb + 1))
        assertEquals(listOf("0", "1", "3") to listOf("2 (nad 50 MB, spolu nad 100 MB)"), fetched(AttachKind.FILE, plenty, 50 * mb, 40 * mb, 11 * mb, 10 * mb))
        assertEquals(listOf("0") to emptyList<String>(), fetched(AttachKind.GALLERY, plenty, 60 * mb))
    }

    @Test fun aFullPhoneKeepsSomeRoom() {
        val mb = 1L shl 20
        assertEquals(listOf("0") to listOf("1 (v telefonu není místo)"), fetched(AttachKind.FILE, 210 * mb, 6 * mb, 5 * mb))
        assertEquals(emptyList<String>() to listOf("0 (v telefonu není místo)"), fetched(AttachKind.FILE, 100 * mb, 1))
    }

    @Test fun aDamagedRequestIsNotReadAndGoesAfterADay() {
        val requests = AttachRequests(root) { clock }; val r = requests.open(AttachKind.PHOTO, tab("a"))
        File(requests.dir(r.id), "request.json").writeText("{")
        val next = AttachRequests(root) { clock }
        assertNull(next.take(r.id)); assertEquals(emptyList(), next.left()); assertEquals(1, leftOnPhone().size)
        clock += 25 * 3_600_000L; next.left(); assertEquals(emptyList(), leftOnPhone())
    }

    /** What the phone's build says; that the camera works without the permission only a phone shows. */
    @Test fun theManifestAsksForNoCameraAndTheProviderGivesOnlyItsOwnDirectories() {
        val main = File(generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }, "androidApp/src/main")
        assertFalse("permission.CAMERA" in File(main, "AndroidManifest.xml").readText())
        val paths = Regex("<(\\S+) name=\"(\\w+)\" path=\"(\\S+)\"").findAll(File(main, "res/xml/file_provider_paths.xml").readText()).map { it.groupValues.drop(1) }.toList()
        assertEquals(listOf("updates", "exports", "logs", "capture").map { listOf("cache-path", it, "$it/") }, paths)
        assertTrue("File(context.cacheDir, \"capture\")" in File(main, "kotlin/com/clauderemote/PhoneAttach.kt").readText())
    }
}
