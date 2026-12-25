package com.clauderemote.desktop

import com.clauderemote.util.FileLogger

/**
 * The `notify-send` call. With [clickable] a click on the notification prints "default" (see [isClick]), and the command
 * then runs until the notification is gone.
 */
internal fun notifySendCommand(title: String, body: String, clickable: Boolean): List<String> = buildList {
    add("notify-send")
    // The icon and the desktop entry make KDE/GNOME attribute the notification to the app.
    addAll(listOf("-a", "Claude Remote", "-i", "claude-remote", "-h", "string:desktop-entry:claude-remote"))
    if (clickable) add("--action=default=Otevřít")
    // `--` so a summary or body that happens to start with `-` is read as a positional argument and not as an option.
    add("--")
    add(title)
    add(body)
}

internal fun isClick(output: String): Boolean = output.lineSequence().any { it.trim() == "default" }

internal fun knowsActions(help: String): Boolean = "--action" in help

/** The newest [max] running commands: a further one ends the oldest, whose notification only loses its click. */
internal class NewestProcesses(private val max: Int) {
    private val running = ArrayDeque<Process>()

    fun add(p: Process) {
        val over = synchronized(running) {
            running.addLast(p)
            if (running.size > max) running.removeFirst() else null
        }
        over?.destroy()
    }

    fun remove(p: Process) { synchronized(running) { running.remove(p) } }
}

object LinuxNotification {
    private val clicks: Boolean by lazy {
        runCatching { knowsActions(runCommand(listOf("notify-send", "--help")).output) }.getOrDefault(false)
    }
    private val waiting = NewestProcesses(20)

    /** Shows a notification; [onClick] runs on another thread when the user clicks it, if this notify-send can tell. */
    fun send(title: String, body: String, onClick: (() -> Unit)?) {
        Thread({
            try {
                val clickable = onClick != null && clicks
                val process = ProcessBuilder(notifySendCommand(title, body, clickable)).start()
                if (!clickable) return@Thread
                waiting.add(process)
                val output = try {
                    process.inputStream.bufferedReader().readText()
                } finally {
                    waiting.remove(process)
                }
                if (isClick(output)) onClick?.invoke()
            } catch (e: Exception) {
                // Skipped rather than shown as the AWT balloon: no notification is better than the ugly one.
                FileLogger.log("Desktop", "notify-send unavailable, notification skipped: ${e.message}")
            }
        }, "notify-send").apply { isDaemon = true }.start()
    }
}
