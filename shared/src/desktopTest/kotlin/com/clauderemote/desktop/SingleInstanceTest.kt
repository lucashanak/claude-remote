package com.clauderemote.desktop

import com.clauderemote.storage.PlatformPreferences
import com.clauderemote.testsupport.safeDeleteTree
import com.clauderemote.ui.handedToInstaller
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import java.io.File
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.Properties
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.concurrent.thread
import kotlin.system.exitProcess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Two starts of the desktop app over one data folder, as real processes ([SingleInstanceApp]). */
class SingleInstanceTest {
    private lateinit var home: File
    private val apps = mutableListOf<App>()

    @Before fun setUp() { home = Files.createTempDirectory("one").toFile() }

    @After fun tearDown() {
        apps.forEach { it.process.destroyForcibly().waitFor(10, TimeUnit.SECONDS) }
        safeDeleteTree(home)
    }

    private inner class App(home: File, quietMs: Long, busyMs: Long, vararg more: String) {
        private val out = StringBuffer()
        val process: Process = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path, "-Xmx128m", "-XX:+UseSerialGC", "-Djava.awt.headless=true",
            "-Duser.home=${home.path}", "-cp", System.getProperty("java.class.path"), SingleInstanceApp::class.java.name, "$quietMs", "$busyMs", *more,
        ).redirectErrorStream(true).apply { environment()["HOME"] = home.path }.start()
        private val reader = thread(isDaemon = true) { process.inputStream.bufferedReader().forEachLine { out.append(it).append('\n') } }

        init { apps += this }

        fun lines(): List<String> = out.toString().lines().filter { it.isNotEmpty() }

        fun await(line: String): App = apply {
            val until = System.nanoTime() + 30_000_000_000
            while (lines().none { it == line }) {
                check(System.nanoTime() < until && (process.isAlive || reader.isAlive)) { "no \"$line\" in:\n$out" }
                Thread.sleep(20)
            }
        }

        fun tell(command: String): App = apply {
            process.outputStream.write("$command\n".toByteArray())
            process.outputStream.flush()
            await("done $command")
        }

        /** The exit code, once all the output is read. */
        fun end(): Int {
            check(process.waitFor(40, TimeUnit.SECONDS)) { "still running:\n$out" }
            reader.join(5_000)
            return process.exitValue()
        }
    }

    private fun app(quietMs: Long = 8_000, busyMs: Long = 20_000, at: File = home, vararg more: String) = App(at, quietMs, busyMs, *more)
    private fun first(at: File = home) = app(at = at).await(RUNS).tell("window")

    private fun settings() = Properties().apply { File(home, ".claude-remote/settings.properties").inputStream().use { load(it) } }

    /** Every file of the data folder with its content and time. */
    private fun disk(): Map<String, String> = File(home, ".claude-remote").walkTopDown().associate {
        it.path to "${it.lastModified()} " + if (it.isFile) it.readText() else ""
    }

    @Test fun aSecondStartShowsTheFirstWindowAndEnds() {
        val first = first().tell("put a 1").tell("gc")
        val before = disk()
        val second = app()
        assertEquals(0, second.end())
        assertEquals(emptyList(), second.lines())
        assertEquals(1, first.lines().count { it == "SHOW" })
        assertEquals(before, disk())
        first.tell("put b 2")
        assertEquals(mapOf<Any, Any>("a" to "1", "b" to "2"), settings().toMap())
    }

    @Test fun aKilledAppLeavesNothingBehind() {
        val killed = first()
        killed.process.destroyForcibly().waitFor()
        val next = first()
        assertEquals(0, app().end())
        assertEquals(1, next.lines().count { it == "SHOW" })
    }

    /** An update or a quick restart: the new app starts while the old one still writes. */
    @Test fun aStartDuringTheEndWaitsForTheLastWrite() {
        val old = first().tell("put a old").tell("closing")
        val new = app(quietMs = 4_000)
        old.await("ASKED")
        Thread.sleep(4_500)
        assertTrue(new.process.isAlive)
        assertEquals(emptyList(), new.lines())
        old.tell("put a last").tell("exit")
        assertEquals(0, old.end())
        new.await(RUNS).tell("get a").await("a=last")
    }

    @Test fun anAppThatIsStillStartingIsWaitedFor() {
        val first = app().await(RUNS)
        val second = app(quietMs = 4_000)
        Thread.sleep(5_000)
        assertTrue(second.process.isAlive)
        first.tell("window")
        assertEquals(0, second.end())
        assertEquals(1, first.lines().count { it == "SHOW" })
    }

    @Test fun anAppThatDoesNotAnswerIsSaidSo() {
        val first = first().tell("put a 1").tell("freeze 600000")
        val before = disk()
        val second = app(quietMs = 1_000, busyMs = 40_000)
        assertEquals(1, second.end())
        assertEquals(SingleInstance.heldText(pid = first.process.pid()).lines().filter { it.isNotEmpty() }, second.lines())
        assertEquals(before, disk())
    }

    /** S1: the calls of starts that are over wait in the socket until the app thaws. */
    @Test fun aCallWhoseStartIsOverRaisesNothing() {
        val first = first().tell("freeze 12000")
        val ended = List(2) { app(quietMs = 500) }
        // this one is not over as a process, as with its message on the screen
        assertIs<SingleInstance.Start.Held>(SingleInstance.claim(File(home, ".claude-remote/desktop"), 500, 1_000))
        ended.forEach { assertEquals(1, it.end()) }
        assertEquals(emptyList(), first.lines().filter { it == "thawed" }, "the freeze was too short")
        first.await("thawed").tell("edt")
        Thread.sleep(500)
        assertEquals(0, first.lines().count { it == "SHOW" })
        assertEquals(0, app().end())
        assertEquals(1, first.lines().count { it == "SHOW" })
    }

    @Test fun manyStartsRaiseTheWindowOnceInAWhileAndAllHearTheTruth() {
        val first = first()
        repeat(3) { assertEquals(0, app().end()) }
        assertEquals(1, first.lines().count { it == "SHOW" })
        Thread.sleep(2_100)
        assertEquals(0, app().end())
        assertEquals(2, first.lines().count { it == "SHOW" })
        first.tell("closing")
        assertEquals(1, app(quietMs = 300, busyMs = 600).end())
    }

    /** An answer "not yet" is no raise: the one that follows it at once still brings the window to the front. */
    @Test fun aWindowThatDrawsLateIsRaisedThen() {
        val first = first().tell("closing")
        val second = app(quietMs = 20_000)
        first.await("ASKED").tell("window")
        assertEquals(0, second.end())
        assertEquals(1, first.lines().count { it == "SHOW" })
    }

    /** L3 */
    @Test fun aWindowThatCannotBeShownIsSaidAtOnceAndNotTriedAgain() {
        val first = first().tell("broken")
        val begun = System.nanoTime()
        val second = app(quietMs = 20_000)
        assertEquals(1, second.end())
        assertTrue(System.nanoTime() - begun < 15_000_000_000)
        assertEquals(1, first.lines().count { it == "THROW" })
        first.tell("window")
        assertEquals(0, app().end())
    }

    /** N3: a connection that ends without an answer says nothing about a window; only the lock tells whether the app still runs. */
    @Test fun anEndWithoutAnAnswerIsNotAShownWindow() {
        val mute = app(more = arrayOf("mute")).await(RUNS)
        val second = app(quietMs = 30_000)
        mute.await("HUNG UP")
        Thread.sleep(500)
        assertTrue(second.process.isAlive)
        assertEquals(emptyList(), second.lines())
        mute.process.destroyForcibly().waitFor()
        second.await(RUNS)
    }

    @Test fun aStartThatWaitsForAFrozenAppRunsWhenThatOneIsKilled() {
        val first = first().tell("freeze 600000")
        val second = app(quietMs = 30_000)
        Thread.sleep(2_000)
        assertEquals(emptyList(), second.lines())
        first.process.destroyForcibly().waitFor()
        second.await(RUNS)
    }

    /** S2 */
    @Test fun aWindowThatHasNotDrawnIsNotShown() {
        var now = 100L
        val x11 = FirstFrame(expected = false) { now }
        val drawn = FirstFrame(expected = true) { now }
        val blank = FirstFrame(expected = true) { now }
        val blind = FirstFrame(expected = true) { now }
        assertEquals(listOf(true, false), listOf(x11, drawn).map { it.shown })
        drawn.came()
        blind.cannotTell()
        now += 14_999
        assertEquals(listOf(true, false, false), listOf(drawn, blank, blind).map { it.shown })
        now += 1
        assertEquals(listOf(true, false, true), listOf(drawn, blank, blind).map { it.shown })
    }

    @Test fun theMessageSaysHowToEndTheApp() {
        assertTrue("Force Quit" in SingleInstance.heldText("Mac OS X", 7))
        assertTrue("End task" in SingleInstance.heldText("Windows 11", 7))
        assertTrue(SingleInstance.heldText("Linux", 7).endsWith("kill 7"))
        assertTrue(SingleInstance.heldText("Linux").endsWith("in the system monitor."))
    }

    @Test fun anAppThatNeverEndsIsSaidSo() {
        first().tell("closing")
        val second = app(quietMs = 500, busyMs = 2_000)
        assertEquals(1, second.end())
        assertTrue(RUNS !in second.lines())
    }

    @Test fun ofManyStartsAtOnceOneRuns() {
        repeat(3) {
            val all = List(4) { app(more = arrayOf("window")) }
            val until = System.nanoTime() + 40_000_000_000
            while (all.count { it.process.isAlive } > 1 && System.nanoTime() < until) Thread.sleep(50)
            val runs = all.single { it.process.isAlive }
            runs.await(RUNS)
            for (ended in all - runs) {
                assertEquals(0, ended.end())
                assertEquals(emptyList(), ended.lines())
            }
            runs.process.destroyForcibly().waitFor()
        }
    }

    @Test fun anotherHomeIsAnotherApp() {
        first()
        val other = File(home, "other").apply { mkdirs() }
        first(other)
    }

    @Test fun withoutALockTheAppRunsAndSaysWhy() {
        File(home, ".claude-remote").mkdirs()
        File(home, ".claude-remote/desktop").writeText("not a folder")
        val app = app().await(RUNS).tell("note")
        assertTrue(app.lines().any { it.startsWith("note=true no lock") }, "${app.lines()}")
        app.tell("put a 1")
        assertEquals("1", settings()["a"])
    }

    /** The lock itself throws, as on a file system that has none (here: this process holds it already). */
    @Test fun aFileSystemWithoutLocksDoesNotStopTheApp() {
        FileChannel.open(File(home, "app.lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { file ->
            file.lock()
            val start = assertIs<SingleInstance.Start.Run>(SingleInstance.claim(home, 1_000, 1_000))
            assertTrue(assertNotNull(start.note).startsWith("no lock") && !start.locked, start.note)
        }
    }

    /** A home too long for the path of a socket: the lock still holds, only the window cannot be called. */
    @Test fun withoutASocketASecondStartStillDoesNotRun() {
        val deep = File(home, "d".repeat(120)).apply { mkdirs() }
        val first = app(at = deep).await(RUNS).tell("note")
        assertTrue(first.lines().any { it.startsWith("note=false a second start cannot call") }, "${first.lines()}")
        assertEquals(1, app(quietMs = 1_000, at = deep).end())
    }

    @Test fun whateverTheCallSaysAtMostShowsTheWindow() {
        val first = first().tell("put a 1")
        val before = disk()
        val address = UnixDomainSocketAddress.of(File(home, ".claude-remote/desktop/show.sock").path)
        SocketChannel.open(StandardProtocolFamily.UNIX).use { silent ->
            silent.connect(address) // and never reads
            for (text in listOf("exit\n", "put a 2\n", "\u0000".repeat(50_000))) {
                runCatching { SocketChannel.open(StandardProtocolFamily.UNIX).use { it.connect(address); it.write(ByteBuffer.wrap(text.toByteArray())) } }
            }
            assertEquals(0, app().end())
        }
        assertEquals(1, first.lines().count { it == "SHOW" })
        assertEquals(before, disk())
        assertTrue(first.process.isAlive)
    }

    @Test fun onlyTheUserCanCall() {
        assumeTrue("posix" in home.toPath().fileSystem.supportedFileAttributeViews())
        first()
        val dir = File(home, ".claude-remote/desktop")
        fun mode(f: File) = PosixFilePermissions.toString(Files.getPosixFilePermissions(f.toPath()))
        assertEquals(listOf("rwx------", "rw-------", "rw-------"), listOf(dir, File(dir, "app.lock"), File(dir, "show.sock")).map(::mode))
    }

    /** An app that closes may take as long as its pending closes do, and the update ends it 2 s after that. */
    @Test fun theWaitCoversTheLongestWayOut() {
        assertTrue(SingleInstance.BUSY_MS > com.clauderemote.session.PendingCloses.EXIT_WAIT_MS + 2_000)
        assertTrue(SingleInstance.QUIET_MS in 3_000..10_000)
    }

    @Test fun aMinimizedWindowComesBackAndAnUnseenOneIsSaid() {
        assumeTrue("needs Xvfb", System.getenv("PATH").orEmpty().split(':').any { File(it, "Xvfb").canExecute() })
        val number = File(home, "display")
        val xvfb = ProcessBuilder("sh", "-c", "exec Xvfb -displayfd 3 -screen 0 800x600x24 -nolisten tcp 3>\"\$0\"", number.path)
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        try {
            val until = System.nanoTime() + 20_000_000_000
            while (!(number.isFile && number.readText().endsWith("\n")) && System.nanoTime() < until) Thread.sleep(50)
            val log = File(home, "window.log")
            val child = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/java").path, "-Xmx256m", "-Djava.awt.headless=false", "-Duser.home=${home.path}",
                "-cp", System.getProperty("java.class.path"), BringToFrontWindow::class.java.name,
            ).redirectError(File(home, "window.err")).redirectOutput(log) // GTK's warnings (no accessibility bus) are not the window's words
            child.environment()["DISPLAY"] = ":" + number.readText().trim()
            child.environment().remove("WAYLAND_DISPLAY")
            val process = child.start()
            try {
                assertTrue(process.waitFor(60, TimeUnit.SECONDS), log.readText() + File(home, "window.err").readText())
                assertEquals("state=${java.awt.Frame.MAXIMIZED_BOTH}\nfront\nunseen\n", log.readText(), File(home, "window.err").readText())
            } finally {
                process.destroyForcibly()
            }
        } finally {
            xvfb.destroyForcibly()
        }
    }

    // ---- what Main.kt does with it ----

    private val main = File("../desktopApp/src/main/kotlin/com/clauderemote/Main.kt").readText()

    @Test fun theLockComesBeforeAnythingElse() {
        val statements = main.substringAfter("\nfun main() {").substringBefore("\n}\n").lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("//") }
        assertEquals("com.clauderemote.desktop.SingleInstance.claimOrExit()", statements.first())
    }

    @Test fun theWindowAnswersUnlessItIsClosing() {
        val handler = main.substringAfter("SingleInstance.onShow = {").substringBefore("\n            }\n")
        assertTrue(handler.trim().startsWith("raise ->\n                val shown = !exiting && NativeWayland.firstFrame.shown\n                if (shown && raise) {"), handler)
        assertTrue(handler.trim().endsWith("if (!shown) window.repaint()\n                shown"), handler)
        assertTrue("windowState.isMinimized = false" in handler && "bringToFront(window) {" in handler && "sendDesktopNotification(" in handler, handler)
        assertTrue("SingleInstance.note?.let { FileLogger.warn(" in main)
        assertNull(SingleInstance.onShow)
    }

    /** S2: where the first frame is told, and where it turns out that it cannot be. */
    @Test fun nativeWaylandKnowsItsFirstFrame() {
        val dir = File("../desktopApp/src/main/kotlin/com/clauderemote")
        val wayland = File(dir, "NativeWayland.kt").readText()
        assertTrue("active = true\n        firstFrame = com.clauderemote.desktop.FirstFrame(expected = true)\n" in wayland)
        assertTrue("fun confirmStarted() {\n        firstFrame.came()\n" in wayland)
        assertTrue("FrameStats.onFirstFrame = { NativeWayland.confirmStarted() }" in main)
        val notFound = main.substringAfter("if (FrameStats.install(window)) return@LaunchedEffect").substringBefore("\n        }\n")
        assertTrue(notFound.trim().endsWith("NativeWayland.firstFrame.cannotTell()"), notFound)
        val stats = File(dir, "FrameStats.kt").readText()
        assertTrue("            counted = true\n        }\n        counted\n" in stats)
        val frame = stats.substringAfter("override fun onRender(").substringBefore("\n        }\n")
        assertTrue(frame.indexOf("inner.onRender(") in 0 until frame.indexOf("onFirstFrame?."), frame)
    }

    /** L5 */
    @Test fun anAppWithoutTheLockSaysSoOnce() {
        val said = main.substringAfter("LaunchedEffect(Unit) {\n        com.clauderemote.desktop.SingleInstance.note").substringBefore("\n    }\n")
        assertTrue("if (com.clauderemote.desktop.SingleInstance.unguarded) {\n            sendDesktopNotification(" in said, said)
    }

    /** L6 */
    @Test fun afterAPackageUpdateTheUserIsToldToQuit() {
        val text = com.clauderemote.ui.UpdateState().handedToInstaller(onAndroid = false).statusText
        assertTrue("quit Claude Remote and start it again" in text, text)
    }

    private companion object { const val RUNS = "RUNS" }
}

/** What the desktop's `main` does with [SingleInstance] and the settings, driven over stdin. */
object SingleInstanceApp {
    /** Holds the lock and hangs up on every call, as an app that is just being killed. */
    private fun mute() {
        val dir = File(System.getProperty("user.home"), ".claude-remote/desktop").apply { mkdirs() }
        FileChannel.open(File(dir, "app.lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { file ->
            file.lock()
            val server = java.nio.channels.ServerSocketChannel.open(StandardProtocolFamily.UNIX)
            server.bind(UnixDomainSocketAddress.of(File(dir, "show.sock").path))
            println("RUNS")
            while (true) { server.accept().close(); println("HUNG UP") }
        }
    }

    @JvmStatic fun main(args: Array<String>) {
        if ("mute" in args) return mute()
        SingleInstance.claimOrExit(args[0].toLong(), args[1].toLong())
        val prefs = PlatformPreferences()
        println("RUNS")
        fun answer(shows: Boolean) { SingleInstance.onShow = { raise -> if (!shows) println("ASKED") else if (raise) println("SHOW"); shows } }
        if ("window" in args) answer(true)
        while (true) {
            val line = readlnOrNull() ?: break
            val word = line.split(' ')
            when (word[0]) {
                "window" -> answer(true)
                "closing" -> answer(false)
                "put" -> prefs.putString(word[1], word[2])
                "get" -> println("${word[1]}=${prefs.getString(word[1], "")}")
                "broken" -> SingleInstance.onShow = { println("THROW"); throw AssertionError("no window") }
                "note" -> println("note=${SingleInstance.unguarded} ${SingleInstance.note}")
                "gc" -> repeat(5) { System.gc(); Thread.sleep(100) }
                "freeze" -> SwingUtilities.invokeLater { Thread.sleep(word[1].toLong()); println("thawed") }
                "edt" -> SwingUtilities.invokeAndWait {}
            }
            println("done $line")
            if (word[0] == "exit") exitProcess(0)
        }
    }
}

/** A minimized window on a display without a window manager, where no window ever becomes active. */
object BringToFrontWindow {
    @JvmStatic fun main(args: Array<String>) {
        val window = object : java.awt.Frame() {
            override fun getExtendedState() = ICONIFIED or MAXIMIZED_BOTH
            override fun setExtendedState(state: Int) { println("state=$state") }
            override fun toFront() { println("front") }
        }
        SwingUtilities.invokeAndWait { bringToFront(window, 300) { println("unseen") } }
        Thread.sleep(2_000) // N4: said once
        exitProcess(0)
    }
}
