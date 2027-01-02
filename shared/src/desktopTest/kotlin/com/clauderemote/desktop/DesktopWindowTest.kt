package com.clauderemote.desktop

import androidx.compose.ui.window.WindowPlacement
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.testsupport.safeDeleteTree
import com.clauderemote.ui.AppShortcut
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.awt.Rectangle
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.JPanel
import javax.swing.KeyStroke
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the desktop window does outside Compose: keys, files, leaving, updates, its place, notifications. */
class DesktopWindowTest {
    private val root: File = Files.createTempDirectory("desktop-window").toFile()
    @AfterTest fun tearDown() = safeDeleteTree(root)

    // ---- shortcuts over the terminal ----

    private val panel = JPanel()
    private val ctrl = InputEvent.CTRL_DOWN_MASK
    private val shift = InputEvent.SHIFT_DOWN_MASK
    private fun press(code: Int, mods: Int, at: Long = 0) = KeyEvent(panel, KeyEvent.KEY_PRESSED, at, mods, code, KeyEvent.CHAR_UNDEFINED)
    private fun release(code: Int, mods: Int, at: Long = 0) = KeyEvent(panel, KeyEvent.KEY_RELEASED, at, mods, code, KeyEvent.CHAR_UNDEFINED)
    private fun typed(ch: Char, mods: Int, at: Long = 0) = KeyEvent(panel, KeyEvent.KEY_TYPED, at, mods, KeyEvent.VK_UNDEFINED, ch)

    /** What [events] asked for, and which of them were kept from the terminal. */
    private fun run(vararg events: KeyEvent): Pair<List<AppShortcut>, List<Boolean>> = runBlocking {
        val s = DesktopShortcuts()
        val seen = mutableListOf<AppShortcut>()
        val job = async(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { s.requests.toList(seen) }
        val kept = events.map { s.consume(it) }
        job.cancel()
        seen to kept
    }

    @Test fun awtKeysMeanTheSameAsInTheTable() {
        val both = ctrl or shift
        listOf(
            press(KeyEvent.VK_K, both) to AppShortcut.PALETTE, press(KeyEvent.VK_N, both) to AppShortcut.NEW_SESSION,
            press(KeyEvent.VK_W, both) to AppShortcut.CLOSE_SESSION, press(KeyEvent.VK_T, both) to AppShortcut.REOPEN_CLOSED,
            press(KeyEvent.VK_B, both) to AppShortcut.TOGGLE_SIDEBAR, press(KeyEvent.VK_R, both) to AppShortcut.TOGGLE_VIEW,
            press(KeyEvent.VK_M, both) to AppShortcut.MODEL, press(KeyEvent.VK_E, both) to AppShortcut.EFFORT, press(KeyEvent.VK_H, both) to AppShortcut.HELP,
            press(KeyEvent.VK_TAB, ctrl) to AppShortcut.NEXT_SESSION, press(KeyEvent.VK_TAB, both) to AppShortcut.PREV_SESSION,
            press(KeyEvent.VK_K, InputEvent.META_DOWN_MASK) to AppShortcut.PALETTE,
            // the terminal's own, and the ones the window catches everywhere
            press(KeyEvent.VK_W, ctrl) to null, press(KeyEvent.VK_K, both or InputEvent.ALT_DOWN_MASK) to null, press(KeyEvent.VK_A, both) to null,
            press(KeyEvent.VK_J, both) to null, press(KeyEvent.VK_D, both) to null, press(KeyEvent.VK_P, both) to null, press(KeyEvent.VK_S, both) to null,
        ).forEach { (event, expected) -> assertEquals(expected, shortcutOf(event), KeyEvent.getKeyText(event.keyCode)) }
    }

    @Test fun nothingOfAShortcutReachesTheTerminal() {
        val both = ctrl or shift
        assertEquals(
            listOf(AppShortcut.CLOSE_SESSION) to listOf(true, true, true),
            run(press(KeyEvent.VK_W, both), typed('\u0017', both), release(KeyEvent.VK_W, both)),
        )
        assertEquals(
            emptyList<AppShortcut>() to listOf(false, false, false),
            run(press(KeyEvent.VK_W, ctrl), typed('\u0017', ctrl), release(KeyEvent.VK_W, ctrl)),
        )
        // the release went to another window: ordinary typing afterwards is not eaten
        assertEquals(listOf(true, false, false), run(press(KeyEvent.VK_K, both), press(KeyEvent.VK_A, 0, 50), typed('a', 0, 50)).second)
    }

    @Test fun aHeldKeyClosesOneSession() {
        val both = ctrl or shift
        val w = KeyEvent.VK_W
        assertEquals(listOf(AppShortcut.CLOSE_SESSION), run(press(w, both, 0), press(w, both, 500), press(w, both, 530), release(w, both, 560)).first, "macOS, Windows")
        assertEquals(listOf(AppShortcut.CLOSE_SESSION), run(press(w, both, 0), release(w, both, 500), press(w, both, 500), release(w, both, 530), press(w, both, 531)).first, "X11")
        assertEquals(2, run(press(w, both, 0), release(w, both, 80), press(w, both, 200)).first.size, "pressed twice")
        assertEquals(2, run(press(w, both, 0), press(w, both, 5_000)).first.size, "its release was lost")
        assertEquals(3, run(press(KeyEvent.VK_TAB, ctrl, 0), press(KeyEvent.VK_TAB, ctrl, 500), press(KeyEvent.VK_TAB, ctrl, 530)).first.size, "stepping repeats")
    }

    @Test fun findLeavesCtrlFToTheTerminal() {
        org.junit.Assume.assumeFalse(System.getProperty("os.name").startsWith("Mac"))
        assertEquals(listOf(KeyStroke.getKeyStroke(KeyEvent.VK_F, ctrl or InputEvent.ALT_DOWN_MASK)), TerminalSettings().findActionPresentation.keyStrokes)
    }

    // ---- saving a file ----

    @Test fun theSaveDialogsGetTheFolderAndACleanName() {
        assertEquals("a_b_c.txt", saveName("a/b\\c.txt"))
        assertEquals("file", saveName(" .. "))
        val asked = mutableListOf<List<String>>()
        val pick = pickSaveTarget("zpráva 1.pdf", root) { asked += it; if (it[0] == "zenity") null else "$root/jiná.pdf\n" }
        assertEquals(SavePick.Target(File(root, "jiná.pdf")), pick)
        assertEquals("--filename=$root/zpráva 1.pdf", asked[0].last())
        assertTrue("--save" in asked[0])
        assertEquals(listOf("--getsavefilename", "$root/zpráva 1.pdf"), asked[1].takeLast(2))
        assertEquals(SavePick.Cancelled, pickSaveTarget("a", root) { "" })
        assertEquals(SavePick.NoTool, pickSaveTarget("a", root) { null })
    }

    @Test fun aFailedWriteIsReportedAndLeavesNothing() {
        val target = File(root, "a.txt").apply { writeText("old") }
        assertNull(writeBeside(target, "new".toByteArray()))
        assertContentEquals("new".toByteArray(), target.readBytes())
        assertNotNull(writeBeside(File(root, "no/such/folder/a.txt"), ByteArray(3)))
        val folder = File(root, "folder").apply { mkdir(); File(this, "x").writeText("x") }
        assertNotNull(writeBeside(folder, ByteArray(3)))
        assertEquals(emptyList(), root.list()!!.filter { it.endsWith(".part") })

        val reported = Collections.synchronizedList(mutableListOf<String>())
        val done = CountDownLatch(1)
        saveFile(ByteArray(3), "a.txt", linux = true, parent = { null }, portal = { "$root/no/a.txt" }, report = { reported += it; done.countDown() })
        assertTrue(done.await(10, TimeUnit.SECONDS), "nothing was reported")
        assertTrue(reported.single().startsWith("Save failed: "))
    }

    @Test fun aReplacedFileKeepsItsPermissions() {
        org.junit.Assume.assumeTrue("posix" in root.toPath().fileSystem.supportedFileAttributeViews())
        for (mode in listOf("rw-------", "rw-r-----")) {
            val target = File(root, "servers.json").apply { writeText("old") }
            Files.setPosixFilePermissions(target.toPath(), PosixFilePermissions.fromString(mode))
            assertNull(writeBeside(target, "new".toByteArray()))
            assertEquals("new", target.readText())
            assertEquals(mode, PosixFilePermissions.toString(Files.getPosixFilePermissions(target.toPath())))
        }
    }

    // ---- what Main.kt does with it ----

    private val main = File("../desktopApp/src/main/kotlin/com/clauderemote/Main.kt").readText()

    /** TERM-1 */
    @Test fun theTerminalsKeysGoThroughTheShortcuts() {
        val dispatcher = main.substringAfter("KeyEventDispatcher { e ->").substringBefore("\n            }\n")
        assertTrue(dispatcher.trim().endsWith("chord.swallowed || inTerminal && shortcuts.consume(e) || sideKeys.swallows(inTerminal)"), dispatcher)
        assertTrue("val inTerminal = termWidget?.let { javax.swing.SwingUtilities.isDescendingFrom(e.component, it) } == true" in dispatcher, dispatcher)
        assertTrue("externalShortcuts = shortcuts.requests," in main)
    }

    /** K-2: one place moves the focus after a switch ([com.clauderemote.ui.TabFocusWindowTest] has the behaviour). */
    @Test fun nothingButTheTabFocusMovesTheFocusToTheTerminal() {
        assertFalse("requestFocus" in main)
        assertTrue("DesktopTabFocus(window) { termWidget?.terminalPanel }" in main)
        val effect = main.substringAfter("DisposableEffect(tabFocus) {").substringBefore("\n        }\n")
        assertTrue("tabFocus.install()" in effect && "onDispose { tabFocus.uninstall() }" in effect, effect)
        assertTrue("onFocusTerminal = tabFocus::focusTerminal," in main && "tabFocus = tabFocus," in main)
    }

    /** A session picked on another screen gets the keys; everything else that opens the terminal's screen does not. */
    @Test fun aSessionPickedOnAnotherScreenIsThePickOfTheUser() {
        val app = File("src/commonMain/kotlin/com/clauderemote/ui/App.kt").readText()
        assertTrue("tabFocus?.let { FocusMoves(it) }" in app && "focusMoves = focusMoves," in app)
        assertEquals(1, app.split("focusMoves?.picked(").size - 1)
        assertTrue("focusMoves?.picked(id)\n        switchActiveSession(id)" in app)
        assertTrue("onResumeSession = { session -> openPicked(session.id) }" in app)
        for (rest in listOf("onOpenSession = { session ->", "onAttachLive = { hist ->", "fun goToRunning("))
            assertTrue("openPicked(" in app.substringAfter(rest).substringBefore("\n        }"), rest)
        // a tap on the voice assistant's card that shows a session
        assertTrue("showTab = { openPicked(it.id) }" in app)
        // a session picked for a wiki document, or opened from its notice
        assertTrue("open = { id -> openPicked(id) }" in app)
        assertEquals(7, app.split("openPicked(").size - 1)
    }

    /** TERM-6 */
    @Test fun linuxGetsItsOwnSaveDialog() =
        assertTrue("saveFile(bytes, suggestedName, IS_LINUX, ::appDialogParent, ::runPortal, ::showDesktopMessage)" in main)

    // ---- leaving ----

    @Test fun everyWayOutWaitsForTheOneFlush() {
        val job = Job()
        var flushes = 0
        val exit = ExitFlush(20_000) { flushes++; job }
        val log = Collections.synchronizedList(mutableListOf<String>())
        val both = CountDownLatch(2)
        exit.then { log += "window"; both.countDown() }
        exit.then { log += "quit"; both.countDown() }
        assertFalse(both.await(200, TimeUnit.MILLISECONDS))
        assertEquals(emptyList(), log.toList())
        job.complete()
        assertTrue(both.await(10, TimeUnit.SECONDS))
        val late = CountDownLatch(1)
        exit.then { late.countDown() }
        assertTrue(late.await(10, TimeUnit.SECONDS), "asked after the flush")
        assertEquals(1, flushes)
    }

    @Test fun aStuckFlushDoesNotHoldTheExit() {
        val out = CountDownLatch(1)
        ExitFlush(100) { Job() }.then { out.countDown() }
        assertTrue(out.await(10, TimeUnit.SECONDS))
    }

    // ---- the Mac update ----

    private val bundle = File(root, "dmg/App.app").apply { mkdirs(); File(this, "v").writeText("new") }
    private val apps = File(root, "apps").apply { mkdirs() }
    private val app = File(apps, "App.app")
    private fun oldApp() { app.mkdirs(); File(app, "v").writeText("old") }
    /** ditto and xattr do not exist here; rm runs for real, inside [root]. */
    private fun tools(ditto: Int = 0): (List<String>) -> CommandResult = { cmd ->
        when (cmd[0]) {
            "ditto" -> { File(cmd[2]).mkdirs(); File(cmd[1], "v").copyTo(File(cmd[2], "v")); CommandResult(ditto, "ditto: No space left on device\n") }
            "xattr" -> CommandResult(0, "")
            else -> { check(cmd.last().startsWith(apps.path + "/")); runCommand(cmd) }
        }
    }

    @Test fun anUpdateSwapsTheAppAndKeepsTheOldOneForTheScript() {
        oldApp()
        File(apps, "App.app.new").mkdirs()
        val done = installMacBundle(bundle, apps, run = tools())
        assertEquals("new", File(app, "v").readText())
        assertEquals(File(apps, "App.app.old"), done.replaced)
        assertEquals(setOf("App.app", "App.app.old"), apps.list()!!.toSet())
        val script = relaunchScript(42, InstalledBundle(File("/Applications/It's.app"), done.replaced)).lines()
        assertTrue("kill -0 42" in script[1])
        assertEquals("rm -rf '${done.replaced}'", script[2])
        assertEquals("open '/Applications/It'\\''s.app'", script[3])
    }

    @Test fun aFailedUpdateLeavesTheOldApp() {
        oldApp()
        val copy = assertFailsWith<Exception> { installMacBundle(bundle, apps, run = tools(ditto = 1)) }
        assertTrue(copy.message!!.startsWith("instalace selhala: ") && "No space left" in copy.message!!)
        val swap = assertFailsWith<Exception> { installMacBundle(bundle, apps, rename = { a, b -> !a.path.endsWith(".new") && a.renameTo(b) }, run = tools()) }
        assertTrue(swap.message!!.startsWith("instalace selhala: "))
        assertEquals("old", File(app, "v").readText())
        assertEquals(listOf("App.app"), apps.list()!!.toList())
    }

    // ---- the window's place ----

    private val laptop = Rectangle(0, 0, 1440, 900)
    private val monitor = Rectangle(1440, 0, 2560, 1440)

    @Test fun theWindowComesBackOnlyWhereItCanBeSeen() {
        val there = WindowGeometry(1800, 1200, 1600, 100, maximized = true)
        assertEquals(there, WindowGeometry.restore(there.encode(), listOf(laptop, monitor)))
        assertEquals(WindowGeometry(1440, 900, maximized = true), WindowGeometry.restore(there.encode(), listOf(laptop)), "the monitor is gone")
        assertEquals(WindowGeometry(400, 300, 10, 10), WindowGeometry.restore("20,20,10,10,false".replace("20,20", "120,60"), listOf(laptop)))
        assertNull(WindowGeometry.restore(WindowGeometry(800, 600, 1400, 0).encode(), listOf(laptop)).x, "40 dp of it would show")
        for (broken in listOf(null, "", "a,b,,,false", "800,600", "-5,600,0,0,false", "99999999999,1,,,true", "800,600,0,0,maybe")) {
            assertEquals(WindowGeometry(), WindowGeometry.restore(broken, listOf(laptop)), "$broken")
        }
    }

    @Test fun onlyTheNormalSizeIsRemembered() {
        val known = WindowGeometry(900, 650, 5, 6)
        assertNull(known.next(true, WindowPlacement.Floating, 1 to 1, 0 to 0))
        assertNull(known.next(false, WindowPlacement.Fullscreen, 1440 to 900, 0 to 0))
        assertEquals(known.copy(maximized = true), known.next(false, WindowPlacement.Maximized, 1440 to 900, 0 to 0))
        assertEquals(WindowGeometry(700, 500, 1, 2), known.copy(maximized = true).next(false, WindowPlacement.Floating, 700 to 500, 1 to 2))
        assertNull(WindowMemory(FakeKeyValueStore(mapOf("window_geometry" to "800,600,3,4,false")), places = false).startState().position.takeIf { it.isSpecified })
    }

    // ---- notifications on Linux ----

    @Test fun aNotificationIsClickableOnlyWhereNotifySendKnowsHow() {
        val plain = notifySendCommand("-t", "-b", clickable = false)
        assertEquals(listOf("--", "-t", "-b"), plain.takeLast(3))
        assertTrue(plain.none { it.startsWith("--action") })
        val click = notifySendCommand("t", "b", clickable = true)
        assertTrue(click.indexOf("--action=default=Otevřít") in 1 until click.indexOf("--"))
        assertTrue(knowsActions("  -A, --action=[NAME=]Text...\n")); assertFalse(knowsActions("  -u, --urgency=LEVEL\n"))
        assertTrue(isClick("default\n")); assertFalse(isClick("")); assertFalse(isClick("0\n"))
    }

    @Test fun onlyTheNewestNotificationsWait() {
        val ended = mutableListOf<Int>()
        class P(val n: Int) : Process() {
            override fun destroy() { ended += n }
            override fun getOutputStream() = java.io.OutputStream.nullOutputStream()
            override fun getInputStream() = java.io.InputStream.nullInputStream()
            override fun getErrorStream() = java.io.InputStream.nullInputStream()
            override fun waitFor() = 0
            override fun exitValue() = 0
        }
        val all = List(5) { P(it) }
        val waiting = NewestProcesses(3)
        all.take(3).forEach(waiting::add)
        waiting.remove(all[1])
        waiting.add(all[3])
        assertEquals(emptyList(), ended)
        waiting.add(all[4])
        assertEquals(listOf(0), ended)
    }
}
