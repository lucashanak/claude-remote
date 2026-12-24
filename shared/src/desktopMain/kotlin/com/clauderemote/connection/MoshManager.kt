package com.clauderemote.connection

import com.clauderemote.model.SshServer
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The ssh command `mosh` bootstraps with and the temporary known_hosts it names; null [command] = plain `ssh`. */
internal class MoshSsh(val command: String?, val knownHosts: java.io.File?)

/**
 * With a saved host key the system ssh accepts that key and no other, whatever the user's own known_hosts says;
 * without one it keeps its own checking. `mosh` splits `--ssh` like a shell, so the path is quoted for it and for ssh.
 */
internal fun moshSshCommand(port: Int, saved: PinnedHostKey?): MoshSsh {
    val args = mutableListOf("ssh")
    if (port != 22) args += listOf("-p", port.toString())
    var knownHosts: java.io.File? = null
    if (saved != null) {
        val file = java.io.File.createTempFile("claude-remote-hostkey", ".known_hosts").apply {
            deleteOnExit()
            writeText("$MOSH_HOST_ALIAS ${saved.type} ${saved.key}\n")
        }
        knownHosts = file
        val algorithms = if (saved.type == "ssh-rsa") "rsa-sha2-512,rsa-sha2-256" else saved.type
        args += listOf(
            "-o", "StrictHostKeyChecking=yes",
            "-o", "HostKeyAlias=$MOSH_HOST_ALIAS",
            "-o", "'UserKnownHostsFile=\"${file.absolutePath}\"'",
            "-o", "GlobalKnownHostsFile=/dev/null",
            "-o", "UpdateHostKeys=no",
            "-o", "HostKeyAlgorithms=$algorithms",
        )
    }
    return MoshSsh(if (args.size == 1) null else args.joinToString(" "), knownHosts)
}

private const val MOSH_HOST_ALIAS = "claude-remote-server"

actual class MoshManager {
    private var process: Process? = null
    private var readJob: Job? = null
    private var knownHosts: java.io.File? = null

    private fun removeKnownHosts() {
        knownHosts?.delete()
        knownHosts = null
    }

    actual val isConnected: Boolean get() = process?.isAlive == true

    actual suspend fun connect(
        server: SshServer,
        startupCommand: String,
        onOutput: (String) -> Unit,
        onDisconnect: () -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            // On desktop, use system mosh command directly
            val pins = HostKeyPins.current ?: return@withContext false
            // mosh runs the system ssh, whose refusal cannot be told apart from any other failure: ask for the key
            // over JSch first (throws on another key, which also raises the banner), then pin ssh to the saved one
            probeHostKey(server, pins)
            if (pins.damaged(server.id)) return@withContext false
            val cmd = mutableListOf("mosh", "${server.username}@${server.host}")
            val ssh = moshSshCommand(server.port, pins.saved(server.id))
            ssh.command?.let { cmd.add("--ssh=$it") }
            knownHosts = ssh.knownHosts

            // Pass startup command via mosh's -- separator
            cmd.addAll(listOf("--", startupCommand))

            val pb = ProcessBuilder(cmd)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            process = proc

            val scope = CoroutineScope(LongReads + SupervisorJob())  // the read blocks for the process's life (see LongReads)
            readJob = scope.launch {
                try {
                    readTerminal(proc.inputStream, onOutput)
                } catch (_: Exception) {}
                removeKnownHosts()
                onDisconnect()
            }

            true
        } catch (e: Exception) {
            FileLogger.log("MoshManager", "mosh not started: ${e.message}")
            removeKnownHosts()
            false
        }
    }

    actual fun sendInput(data: String) {
        try {
            process?.outputStream?.write(data.toByteArray(Charsets.UTF_8))
            process?.outputStream?.flush()
        } catch (_: Exception) {}
    }

    actual fun sendBytes(data: ByteArray) {
        try {
            process?.outputStream?.write(data)
            process?.outputStream?.flush()
        } catch (_: Exception) {}
    }

    actual fun resize(cols: Int, rows: Int) {
        // Desktop mosh handles resize through the terminal
    }

    actual suspend fun disconnect() {
        readJob?.cancel()
        readJob = null
        process?.destroyForcibly()
        process = null
        removeKnownHosts()
    }
}
