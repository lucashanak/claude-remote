package com.clauderemote.integration

import com.clauderemote.connection.SshSessionHelper
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.ConnectionType
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.OutgoingMessage
import com.clauderemote.session.service.crp.codec.CrpInOnce
import com.clauderemote.session.service.crp.conn.CrpKeyValueStore
import com.clauderemote.session.service.crp.layer.CrpNet
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.storage.ServerStorage
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Batch B6: the app's chat messages against the REAL crd behind a real sshd. Each [App] is a whole real [SessionOrchestrator]
 * (its own tabs, terminal shells attached to the private tmux, CRP layer and install id) that reads `client-flags.json` of the
 * fixture's HOME like the app does; the daemon runs only through [CrdFixture]. Claude is [Tui], a stand-in that draws the screens
 * recorded from the real one (`crd/internal/input/testdata/screens`).
 *
 * The oracle is what the pane got: crd pastes a message in brackets, today's path (Stage A) types it, so every message the TUI
 * took says which way it came ([Tui.sent]), and [Tui.raw] holds every byte of both.
 */
internal class InputCrdRig(
    /** The levers `client-flags.json` switches on; the live box has the two streams on. */
    on: List<String> = listOf("crd-ev", "crd-tx", "crd-in"),
    binary: File? = null,
) : AutoCloseable {
    val fx: CrdFixture = CrdFixture.start("MaxSessions 30\n", binary = binary)
    val f: SshdFixture = fx.f
    val serverId: String = f.server.id

    /** What the apps connect to; a test may put a way that falls in between. */
    var server: SshServer = f.server
    val logs = CopyOnWriteArrayList<String>()
    private val apps = CopyOnWriteArrayList<App>()
    private val savedLog = FileLogger.platformLog
    private val savedExecChannels = SshSessionHelper.execChannelsProvider
    private val savedLiveSession = SshSessionHelper.liveSessionProvider

    init {
        CrpProcessState.resetForTest()
        CommFlags.resetForTest()
        CommFlags.set(CommFlags.Raw(crdServers = setOf(serverId)))
        FileLogger.platformLog = { _, tag, message, _ -> logs += "$tag: $message" }
        File(f.home, ".claude-remote").mkdirs()
        File(f.home, ".claude-remote/client-flags.json").writeText("""{"on":[${on.joinToString(",") { "\"$it\"" }}]}""")
        File(f.root, "claude-tui").apply { writeText(TUI); setExecutable(true, true) }
    }

    /** One start of the app on one device. The same [store] and [install] again = the same device after a restart. */
    inner class App(val install: String = "desktop-b6000001", val store: ConcurrentHashMap<String, String> = ConcurrentHashMap(),
                    net: ((ServerStorage) -> CrpNet)? = null) {
        private val storage = ServerStorage(InMemoryKeyValueStore()).also { it.addServer(server) }
        val tabs = TabManager()
        val orch = SessionOrchestrator(storage, tabs)
        private var closed = false

        init {
            apps += this
            orch.attachCrp(CrpKeyValueStore(read = { store[it] }, writeSync = { k, v -> store[k] = v }), install, { System.nanoTime() / 1_000_000 }, "1.0.600", net?.invoke(storage))
        }

        /** A tab attached to the tmux session [tui]; ACTIVE when this returns. */
        fun open(tui: Tui, id: String = tui.name): String {
            tabs.addTab(ClaudeSession(
                id = id, server = server, folder = f.home.absolutePath, mode = ClaudeMode.NORMAL, model = ClaudeModel.DEFAULT,
                tmuxSessionName = tui.name, connectionType = ConnectionType.SSH,
            ))
            runBlocking { withTimeout(90_000) { orch.reconnectSession(id) } }
            waitUntil(30_000, "$id ACTIVE (${tabs.getTab(id)?.status})") { tabs.getTab(id)?.status == SessionStatus.ACTIVE }
            waitUntil(15_000, "a tmux client on ${tui.name}") { f.tmux("list-clients", "-t", "=${tui.name}").out.isNotBlank() }
            return id
        }

        fun feats(): List<String>? = orch.connectionRegistry.crp?.connection(serverId)?.link()?.feats?.toList()
        fun ready(): Boolean = orch.connectionRegistry.crp?.ready(serverId) == true
        fun awaitUp() = waitUntil(60_000, "CRP up (${orch.connectionRegistry.crp?.status(serverId)})") { feats() != null }
        fun awaitReady() = waitUntil(60_000, "crd ready for input (${orch.connectionRegistry.crp?.status(serverId)}, $install)") { ready() }

        /** What the chat's strip says about messages not certainly delivered. */
        fun strip(id: String): List<OutgoingMessage> = orch.chatOutbound.state.value[id].orEmpty()

        /** The last message in the strip of [id], once it has [state]. */
        fun awaitStrip(id: String, state: OutgoingMessage.State, ms: Long = 20_000): OutgoingMessage {
            waitUntil(ms, "$state in the strip (${strip(id)})") { strip(id).lastOrNull()?.state == state }
            return strip(id).last()
        }

        fun close() {
            if (closed) return
            closed = true
            orch.shutdownForTest()
            orch.connectionRegistry.teardownAllTransports()
            runCatching { orch.execManager.close(serverId) }
        }
    }

    class Sent(val text: String, /** `paste` (crd), `keys` (Stage A) or `mixed`. */ val via: String)

    /**
     * The stand-in claude as the first pane of the tmux session [name]. [wrap] is the pane's command around it: `%s` = claude
     * itself, [RESTORED] = the shape restore.sh gives a pane (claude under bash).
     */
    inner class Tui(val name: String, wrap: String = "exec %s") {
        val dir = File(f.root, "tui-${name.hashCode().toUInt()}").apply { mkdirs() }

        init {
            val cmd = wrap.replace("%s", "'${f.root}/claude-tui' '$dir' '$SCREENS'")
            val r = f.tmux("new-session", "-d", "-x", "120", "-y", "40", "-s", name, cmd)
            waitUntil(20_000, "the TUI of $name (${r.out})") { file("ready").exists() }
        }

        fun file(n: String) = File(dir, n)
        fun raw(): String = file("raw").readTextOrEmpty()
        /** The messages Enter sent, in order. */
        fun sent(): List<Sent> = file("sent").readTextOrEmpty().lines().filter { it.isNotEmpty() }.map {
            val o = Json.parseToJsonElement(it).jsonObject
            Sent(o.getValue("t").jsonPrimitive.content, o.getValue("via").jsonPrimitive.content)
        }
        fun texts(): List<String> = sent().map { it.text }
        fun awaitSent(n: Int) = waitUntil(20_000, "$n messages in $name (${sent().map { it.via to it.text.take(40) }})") { sent().size >= n }
        /** Escapes claude got as a key of their own. */
        fun escapes(): Int = file("escapes").readTextOrEmpty().length

        /** The recorded permission dialog is on the screen from now on. */
        fun openDialog() {
            file("dialog").writeText("")
            waitUntil(10_000, "the dialog of $name") { "Do you want to proceed?" in screen() }
        }
        /** Enter or a digit answered the dialog: exactly what a chat message must never do. */
        fun approved(): Boolean = file("approved").exists()
        fun screen(): String = f.tmux("capture-pane", "-p", "-t", "=$name:").out
        fun inMode(): String = f.tmux("display-message", "-p", "-t", "=$name:", "#{pane_in_mode}").out.trim()
    }

    /** The `in` lines of the daemon's own log: one per INACK. */
    fun daemonIns(): List<String> = File(f.home, ".claude-remote/crd/crd.log").readTextOrEmpty().lines().filter { " ev=in " in it }

    /** The client's log line of each IN that ended ("… result=applied …"). */
    fun results(): List<String> = logs.mapNotNull { Regex("""CRP \S+ in sid=.* result=(\S+)""").find(it)?.groupValues?.get(1) }

    /** Between the client and the daemon a filter that hides `in.once` in the HELLO: the daemon answers like one that never knew it. */
    fun hideInOnce() {
        val hidden = CrpInOnce.FEAT.dropLast(1) + "X"
        val filter = File(f.root, "stdio-filter").apply {
            writeText(FILTER.replace("@OLD@", CrpInOnce.FEAT).replace("@NEW@", hidden).replace("@REAL@", File(f.root, "crd-real").absolutePath))
            setExecutable(true, true)
        }
        val shim = File(f.home, ".claude-remote/crd/bin/crd")
        shim.writeText("#!/bin/sh\nCRD_TEST_ROOT='${f.root.absolutePath}'\nexport CRD_TEST_ROOT\nexec '${filter.absolutePath}' \"\$@\"\n")
    }

    fun dump(): String = "---- logs ----\n" + logs.takeLast(150).joinToString("\n") +
        "\n---- crd.log ----\n" + File(f.home, ".claude-remote/crd/crd.log").readTextOrEmpty().takeLast(6_000) +
        "\n---- crd serve ----\n" + (fx.daemonOut?.readTextOrEmpty()?.takeLast(3_000) ?: "")

    override fun close() {
        apps.forEach { runCatching { it.close() } }
        FileLogger.platformLog = savedLog
        SshSessionHelper.execChannelsProvider = savedExecChannels
        SshSessionHelper.liveSessionProvider = savedLiveSession
        val leak = runCatching { fx.close() }.exceptionOrNull()   // as TxCrdRig: the one leak alarm goes on after the cleanup
        CrpProcessState.resetForTest()
        CommFlags.resetForTest()
        if (leak != null) throw leak
    }

    companion object {
        /** `restore.sh`: the options, claude, then a login shell that keeps the pane. */
        const val RESTORED = "tmux set-option -g mouse on; tmux set-option -g history-limit 100000; %s; exec bash -l"

        /** The screens recorded from the real Claude Code, in this checkout. */
        private val SCREENS: String by lazy {
            val rel = "crd/internal/input/testdata/screens"
            generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
                .map { File(it, rel) }.firstOrNull { it.isDirectory }?.path ?: error("$rel not found")
        }

        private val FILTER = """
            #!/usr/bin/python3 -I
            import os, subprocess, sys, threading
            p = subprocess.Popen(["@REAL@"] + sys.argv[1:], stdin=subprocess.PIPE)
            def up():
                while True:
                    b = os.read(0, 65536)
                    if not b: break
                    p.stdin.write(b.replace(b'"@OLD@"', b'"@NEW@"')); p.stdin.flush()
                p.stdin.close()
            threading.Thread(target=up, daemon=True).start()
            sys.exit(p.wait())
        """.trimIndent() + "\n"

        /**
         * Claude's input box over the recorded screens: a bracketed paste and typed keys fill it, Enter sends it, a long text
         * shows as Claude's marker. Files in its directory: `raw` (every byte), `sent` (a JSON line per message), `escapes`;
         * it reads `dialog` (the permission dialog, for the file it names instead of APPROVED: Enter and digits answer it = `approved`, Escape denies), `paste-ms` (a paste
         * is drawn that late) and `enter-ms` (the box is cleared that late after Enter).
         */
        private val TUI = """
            #!/usr/bin/python3 -I
            import fcntl, json, os, re, select, struct, sys, termios, time, tty
            D, S = sys.argv[1:3]
            open("/proc/self/comm", "w").write("claude")  # what the kernel calls the real one
            tty.setraw(0)
            NB = "\u00a0"
            def path(n): return os.path.join(D, n)
            def add(n, b):
                with open(path(n), "ab") as f: f.write(b)
            def late(n):
                try: time.sleep(int(open(path(n)).read()) / 1000)
                except (OSError, ValueError): pass
            def rows(n):
                t = open(os.path.join(S, n + ".txt"), encoding="utf-8").read()
                head, body = t.split("\n", 1)
                return body.split("\n"), [int(x) for x in head.split(":")[4:6]]
            idle, _ = rows("empty")
            asked, askcur = rows("permission")
            at = next(i for i, r in enumerate(idle) if "\u276f" + NB in r)
            box, via, dialog, about = "", set(), False, ""
            def size():
                h, w = struct.unpack("HHHH", fcntl.ioctl(1, termios.TIOCGWINSZ, b"\0" * 8))[:2]
                return h, w
            def draw():
                h, w = size()
                if dialog:
                    ask = [r.replace("APPROVED", about or "APPROVED") for r in asked]
                    cut = max(0, len(ask) - 1 - h)
                    out, x, y = ask[cut:cut + h], askcur[0], askcur[1] - cut
                else:
                    n = box.count("\n")
                    shown = "[Pasted text #1 +%d lines]" % n if n > 3 else "[Pasted text #1]" if len(box) > 800 else box
                    inside = []
                    for line in shown.replace("\t", "    ").split("\n"):
                        inside += [line[i:i + w - 4] for i in range(0, max(1, len(line)), w - 4)]
                    under = idle[at + 1:at + 3]
                    top = idle[:at - 2][:max(0, h - len(inside) - len(under) - 2)] + idle[at - 2:at]
                    out = top + ["\x1b[39m" + ("  " if i else "\u276f" + NB) + r for i, r in enumerate(inside)] + under
                    x, y = 2 + len(inside[-1]), len(top) + len(inside) - 1
                    out[y] += "\x1b[7m \x1b[0m"
                s = "\x1b[?2004h\x1b[?7l\x1b[0m\x1b[H\x1b[2J" + "\r\n".join(out) + "\x1b[0m\x1b[%d;%dH" % (y + 1, x + 1)
                os.write(1, s.encode())
            def text(t, how):
                global box
                box += t; via.add(how)
            def answered(n):
                global dialog
                add(n, b"x"); os.unlink(path("dialog")); dialog = False
            last = None
            buf = b""
            while True:
                try: dialog, about = True, open(path("dialog")).read()
                except OSError: dialog, about = False, ""
                now = (size(), dialog, about, box)
                if now != last:
                    draw(); last = now
                    if not os.path.exists(path("ready")): add("ready", b"x")
                if not select.select([0], [], [], 0.05)[0]: continue
                b = os.read(0, 65536)
                if not b: break
                add("raw", b)
                buf += b
                while buf:
                    if buf.startswith(b"\x1b[200~"):
                        end = buf.find(b"\x1b[201~")
                        if end < 0: break
                        pasted, buf = buf[6:end], buf[end + 6:]
                        late("paste-ms")
                        if not dialog: text(pasted.decode(), "paste")
                        continue
                    csi = re.match(rb"\x1b\[[0-?]*[ -/]*[@-~]", buf)
                    if csi: buf = buf[csi.end():]; continue
                    if buf[:1] == b"\x1b":
                        if len(buf) > 1: add("alt", buf[1:2])
                        add("escapes", b"x"); buf = buf[1:]
                        if dialog: answered("denied")
                        continue
                    if dialog:
                        if buf[:1] in b"\r123y": answered("approved")
                        buf = buf[1:]; continue
                    if buf[:1] == b"\r":
                        buf = buf[1:]
                        if box:
                            how = via.pop() if len(via) == 1 else "mixed"
                            add("sent", (json.dumps({"t": box, "via": how}) + "\n").encode())
                            via.clear(); late("enter-ms"); box = ""
                        continue
                    need = 1 if buf[0] < 0xC0 else 2 if buf[0] < 0xE0 else 3 if buf[0] < 0xF0 else 4
                    if len(buf) < need: break
                    text(buf[:need].decode("utf-8", "replace"), "keys"); buf = buf[need:]
        """.trimIndent() + "\n"
    }
}
