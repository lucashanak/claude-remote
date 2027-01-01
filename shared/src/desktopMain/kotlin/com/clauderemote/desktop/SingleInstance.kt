package com.clauderemote.desktop

import com.clauderemote.session.PendingCloses
import com.clauderemote.util.FileLogger
import java.awt.Desktop
import java.awt.Frame
import java.awt.KeyboardFocusManager
import java.io.File
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import javax.swing.JOptionPane
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

/**
 * One running desktop app per data folder: every app keeps the whole settings file in memory and writes it whole, so a second one
 * would put back what the first has changed. A second start asks the first one to show its window and ends.
 *
 * The lock is the kernel's and ends with the process, never earlier: nothing here releases it, so the last writes of a closing app
 * are still under it. The call goes over a Unix socket beside the lock, in a folder only the user may enter.
 */
object SingleInstance {
    sealed interface Start {
        /** This process is the app. [note]: what does not work (no lock, or no way to hear a second start), for the log. */
        data class Run(val note: String?, val locked: Boolean) : Start
        /** Another one runs and has shown its window. */
        data object Shown : Start
        /** Another one holds the lock and did not show its window in time. */
        data class Held(val pid: Long?) : Start
    }

    /** How long a second start waits for an app that says nothing. */
    const val QUIET_MS = 8_000L
    /** And for one that says it is starting or closing: the longest way out (the pending closes) and some room. */
    const val BUSY_MS = PendingCloses.EXIT_WAIT_MS + 5_000L

    /** What a second start says when the first one shows no window. That window may not be there to close, so it says how to end the app. */
    fun heldText(os: String = System.getProperty("os.name").orEmpty(), pid: Long? = null): String =
        "Claude Remote is already running, but it does not show its window.\n\n" +
            "Wait a moment and try again. If that does not help, end the running one and start Claude Remote again:\n" + when {
                os.contains("mac", ignoreCase = true) -> "press Cmd+Option+Esc, choose Claude Remote and click Force Quit."
                os.contains("windows", ignoreCase = true) -> "press Ctrl+Shift+Esc, choose Claude Remote and click End task."
                pid != null -> "end Claude Remote in the system monitor, or run this in a terminal: kill $pid"
                else -> "end Claude Remote in the system monitor."
            }

    /**
     * Called on the AWT thread for every second start that still waits. Says whether the user has the window (false
     * while the app is closing or has not drawn yet) and, if so and `raise` is true, brings it to the front. Null until there is a window.
     */
    @Volatile var onShow: ((raise: Boolean) -> Boolean)? = null

    /** What [claimOrExit] could not do, for the log, which starts later. */
    var note: String? = null
        private set

    /** This app runs without the lock: a second one would not be noticed. */
    var unguarded = false
        private set

    // A field, never a local: a collected channel closes its file, and with it the lock.
    private var held: FileLock? = null

    /** Returns only in the process that is to be the app. Before anything else in `main`: no setting may be read before the lock. */
    fun claimOrExit(quietMs: Long = QUIET_MS, busyMs: Long = BUSY_MS) {
        when (val start = claim(File(System.getProperty("user.home"), ".claude-remote/desktop"), quietMs, busyMs)) {
            is Start.Run -> {
                note = start.note
                unguarded = !start.locked
            }
            Start.Shown -> exitProcess(0)
            is Start.Held -> {
                val text = heldText(pid = start.pid)
                System.err.println(text)
                // no display: the line above is all there can be
                runCatching { JOptionPane.showMessageDialog(null, text, "Claude Remote", JOptionPane.WARNING_MESSAGE) }
                exitProcess(1)
            }
        }
    }

    fun claim(dir: File, quietMs: Long, busyMs: Long): Start {
        val socket = File(dir, "show.sock").toPath()
        val file = try {
            Files.createDirectories(dir.toPath())
            ownerOnly(dir.toPath(), "rwx------")
            val path = File(dir, "app.lock").toPath()
            FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE).also { ownerOnly(path, "rw-------") }
        } catch (e: Exception) {
            return Start.Run("no lock, a second app would not be noticed: $e", locked = false)
        }
        val begun = System.nanoTime()
        var limitMs = quietMs
        var call: SocketChannel? = null
        while (true) {
            val lock = try {
                file.tryLock()
            } catch (e: Exception) { // a file system without locks
                return Start.Run("no lock, a second app would not be noticed: $e", locked = false)
            }
            if (lock != null) {
                held = lock
                runCatching { file.truncate(0).write(ByteBuffer.wrap("${ProcessHandle.current().pid()}".toByteArray())) } // only for [heldText]
                return Start.Run(listen(socket), locked = true)
            }
            if (call == null) call = connect(socket)
            val said = call?.let(::answer)
            if (said == SHOWN) return Start.Shown
            if (said == BUSY) limitMs = busyMs // starting or closing
            if (said != null) { // ask again; without an answer the app has just ended, and the lock decides
                runCatching { call?.close() }
                call = null
            }
            if (said == FAILED || (System.nanoTime() - begun) / 1_000_000 > limitMs) {
                runCatching { call?.close() } // or the window would still come, behind the message
                return Start.Held(runCatching { File(dir, "app.lock").readText().toLong() }.getOrNull())
            }
            Thread.sleep(TICK_MS)
        }
    }

    /** Only the holder of the lock gets here, so a socket left behind by a killed app is nobody's. */
    private fun listen(socket: Path): String? = try {
        Files.deleteIfExists(socket)
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        server.bind(UnixDomainSocketAddress.of(socket))
        ownerOnly(socket, "rw-------")
        Thread({ serve(server) }, "single-instance").apply { isDaemon = true }.start()
        null
    } catch (e: Exception) { // e.g. a path too long for a socket
        "a second start cannot call this window: $e"
    }

    /** A connection is the whole call: whatever it sends, nothing acts on it. */
    private fun serve(server: ServerSocketChannel) {
        while (true) {
            try {
                server.accept().use {
                    it.configureBlocking(false)
                    it.write(ByteBuffer.wrap(byteArrayOf(show(it).toByte())))
                }
            } catch (_: Exception) {
                Thread.sleep(TICK_MS) // the caller is gone, or no descriptor is free
            }
        }
    }

    /**
     * Waits for the AWT thread: a frozen app must not say that it has shown its window. By the time that thread is free the caller may
     * have given up; its call raises nothing then. A caller says nothing while it waits, so anything to read means its end.
     */
    private fun show(caller: SocketChannel): Int {
        val show = onShow ?: return BUSY
        var said = BUSY
        SwingUtilities.invokeAndWait {
            if (answer(caller) != null) return@invokeAndWait
            val now = System.nanoTime()
            val raise = raisedAt?.let { now - it >= RAISE_EVERY_MS * 1_000_000 } ?: true
            said = try {
                if (show(raise)) SHOWN.also { if (raise) raisedAt = now } else BUSY
            } catch (e: Throwable) {
                FileLogger.error("Desktop", "a second start: the window cannot be shown: ${e.message}", e)
                FAILED
            }
        }
        return said
    }

    private var raisedAt: Long? = null // the AWT thread only

    /** Never blocks, not even on a frozen app whose queue is full. */
    private fun connect(socket: Path): SocketChannel? {
        val channel = try { SocketChannel.open(StandardProtocolFamily.UNIX) } catch (_: Exception) { return null }
        return try {
            channel.configureBlocking(false)
            if (!channel.connect(UnixDomainSocketAddress.of(socket)) && !channel.finishConnect()) throw IOException("not connected")
            channel
        } catch (_: Exception) {
            runCatching { channel.close() }
            null
        }
    }

    /** What the other side has said so far; null = nothing yet. */
    private fun answer(channel: SocketChannel): Int? {
        val one = ByteBuffer.allocate(1)
        val n = try { channel.read(one) } catch (_: IOException) { -1 }
        return when (n) { 0 -> null; 1 -> one.get(0).toInt(); else -> ENDED }
    }

    /** Windows has no such permissions; the user's profile is closed to others there. */
    private fun ownerOnly(path: Path, mode: String) {
        runCatching { Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode)) }
    }

    private const val TICK_MS = 100L
    private const val SHOWN = 'S'.code
    private const val BUSY = 'B'.code
    private const val FAILED = 'F'.code
    private const val RAISE_EVERY_MS = 2_000L
    private const val ENDED = -1
}

/**
 * Whether the window has drawn. A start on native Wayland can end without a single frame: there is no window to show then, and a second
 * start must not be told there is. [expected]: this run can tell. Once it turns out that frames cannot be counted ([cannotTell]), the
 * window counts as drawn [GRACE_MS] after the start, so that a healthy app is never taken for a broken one.
 */
class FirstFrame(private val expected: Boolean, private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val begun = nowMs()
    @Volatile private var came = false
    @Volatile private var blind = false

    fun came() { came = true }
    fun cannotTell() { blind = true }

    val shown: Boolean get() = !expected || came || blind && nowMs() - begun >= GRACE_MS

    companion object { const val GRACE_MS = 15_000L }
}

/**
 * Brings [window] back from the minimized state and to the front. A compositor (Wayland) or a system that guards the focus may refuse:
 * [unseen] runs when no window of the app is active [afterMs] later.
 */
fun bringToFront(window: Frame, afterMs: Int = 1_000, unseen: () -> Unit) {
    window.extendedState = window.extendedState and Frame.ICONIFIED.inv()
    window.toFront()
    // macOS: toFront orders the window only within its own app
    runCatching {
        Desktop.getDesktop().takeIf { it.isSupported(Desktop.Action.APP_REQUEST_FOREGROUND) }?.requestForeground(true)
    }
    javax.swing.Timer(afterMs) {
        if (KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow == null) unseen()
    }.apply { isRepeats = false }.start()
}
