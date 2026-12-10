package com.clauderemote.integration

import java.io.File

/**
 * Dodatek B2a-3 Q6 (VK-4): a `ps` first on the sandbox's PATH that shows only the processes of [this] fixture — the
 * descendants of its sshd (`sshd.pid`), of its private tmux server (asked on its own socket) and of the extra roots in
 * [pidFiles] (a daemon a test started) — so the reconcile probe never reads the config dirs of the box's LIVE claude
 * processes. Chosen by the process tree (`pid`/`ppid` of `ps`), never by reading another process's `/proc/<pid>/environ`:
 * no file of a process outside the fixture is opened. Output lines as before (`<pid> <rest>`, header dropped).
 */
internal fun SshdFixture.writeSandboxPs(vararg pidFiles: File) {
    fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"
    val pidFileArgs = (listOf(File(root, "sshd.pid")) + pidFiles).joinToString(" ") { q(it.absolutePath) }
    val script = """
        #!/bin/sh
        roots="§(cat $pidFileArgs 2>/dev/null) §(tmux -S ${q(tmuxSocket.absolutePath)} list-sessions -F '#{pid}' 2>/dev/null | head -1)"
        keep=" §(/bin/ps -eo pid=,ppid= 2>/dev/null | awk -v roots="§roots" '
          BEGIN { n = split(roots, r, " "); for (i = 1; i <= n; i++) if (r[i] ~ /^[0-9]+§/) q[t++] = r[i] }
          { kids[§2] = kids[§2] " " §1 }
          END { while (h < t) { p = q[h++]; if (p in seen) continue; seen[p] = 1; printf "%s ", p; m = split(kids[p], c, " "); for (i = 1; i <= m; i++) q[t++] = c[i] } }') "
        /bin/ps "§@" | while read -r pid rest; do
          case "§keep" in *" §pid "*) echo "§pid §rest" ;; esac
        done
    """.trimIndent().replace('§', '$') + "\n"
    File(shims, "ps").apply {
        writeText(script)
        setExecutable(true)
    }
}
