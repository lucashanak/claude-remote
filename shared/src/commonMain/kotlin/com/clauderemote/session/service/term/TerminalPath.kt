package com.clauderemote.session.service.term

import com.clauderemote.session.service.crp.codec.CrpSee
import com.clauderemote.session.service.crp.codec.CrpTermPty
import com.clauderemote.session.ClaudeInputBox
import com.clauderemote.session.ScreenStateSnapshot
import com.clauderemote.session.service.crp.conn.CrpLog
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** What [CrdTabs] needs of the app. Everything but [closeSsh] and the losses is called under the tab's lock: it must not wait. */
internal interface CrdTabsHost {
    fun activeTab(): String?
    fun serverOf(sessionId: String): String?
    fun tmuxNameOf(sessionId: String): String?
    fun markerOf(tmuxName: String): String
    fun sizeOf(sessionId: String): Pair<Int, Int>

    /** Text for the tab's emulator; [processed] once, false when nothing took it. */
    fun output(sessionId: String, text: String, processed: (Boolean) -> Unit)

    /** The screen of the tab's terminal as the emulator shows them; null = they cannot be read. Not called under a lock. */
    suspend fun screen(sessionId: String): ScreenStateSnapshot?

    /** The app knows, from a hook event or the transcript, of a dialog that waits in the tab. */
    fun dialogKnown(sessionId: String): Boolean

    /**
     * The tab's own SSH shell is live, all input it took has landed in it, and no connect or reconnect of the tab runs. While
     * some has not, asking here starts finding out (about a second and a round trip).
     */
    fun sshSettled(sessionId: String): Boolean

    /** Why [sshSettled] or [endSshInput] says no, one fixed word for the log. Asks nobody. */
    fun sshWaits(sessionId: String): String

    /** The SSH shell takes no input any more; false (and it goes on) when some it took has not landed yet. */
    fun endSshInput(sessionId: String): Boolean

    /** Takes the tab's SSH shell out of the registry at once and closes it off this thread, without a loss report. */
    fun closeSsh(sessionId: String)

    /** The shown tab lost its crd terminal: it goes on over SSH. */
    fun toSsh(sessionId: String)

    /** The daemon says the tmux session is gone: today's decision (forget or rebuild). */
    fun gone(sessionId: String)
    fun titleOf(sessionId: String): String

    /** The chat of [shownIn] tells that [what] did not go in, and [why]; null = nobody knows. */
    fun lostKeys(shownIn: String, what: String, why: String?)
}

/**
 * The tabs whose terminal goes through crd (B7). A tab has one path that may write, crd or SSH; it changes only under the
 * tab's lock. A tab is on the display when it is the active one, the terminal view (not the chat) is shown and the app is
 * not hidden: only then it holds a gen. Any other tab of crd is idle: no gen, no shell, and no loss to report.
 */
internal class CrdTabs(
    private val terminals: () -> CrdTerminals?,
    private val host: CrdTabsHost,
    private val scope: CoroutineScope,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Tab {
        /** The tab's path is crd: [link] carries it, or it has none until it is shown ([idle]) or taken over ([elsewhere]). */
        var crd = false
        var link: CrdTermLink? = null
        var feed: Feed? = null
        var elsewhere = false

        /** [link] came as a shadow. */
        var quiet = false

        /** The daemon writes its client into the marker of this device with the first key of a gen, not before. */
        var marked = false

        /** A SUB is out ([CrdTermLink.shown]), and whether anything of it reached the emulator. */
        var on = false
        var fed = false
        var gen = Any()

        /** Typed into while on the display without a SUB: [link] may hold the key for its image, and must know when the tab is left. */
        var typedEarly = false

        /** On SSH because of crd: since when, and the watch that looks for the way back. */
        var fellAt: Long? = null

        /**
         * It goes over as soon as it may, not after [UP_MS]: on SSH only because crd came later than its shell, and crd has not failed
         * it; or the app itself dropped the last shadow ([again]).
         */
        var early = false

        /** Of [again] since the tab came on the display. */
        var drops = 0
        var returnedAt: Long? = null

        /** The daemon refused the session for a reason that lasts ([LASTING]): since when. */
        var barredAt: Long? = null
        var keyAt: Long? = null
        var readySince: Long? = null
        var shadow: Shadow? = null
        var watch: Job? = null
        var kick: Job? = null
        var phases: Job? = null
        val bar = NoticeBar()
        var barJob: Job? = null
        var passJob: Job? = null
        var barAt: Long? = null

        /** [bar] tells of keys lost off the display: it stays at least until the terminal is shown. */
        var unseen = false
    }

    /** The first image of [link] is on its way; the tab is still on SSH. */
    private class Shadow(val link: CrdTermLink, val feed: Feed, val cols: Int, val rows: Int)

    private val tabs = ConcurrentHashMap<String, Tab>()

    /**
     * Tabs that got an SSH shell because crd was not ready (at the start of the app it never is), and when the user last typed into
     * each ([NEVER]): [came] makes them [Tab]s.
     */
    private val waiting = ConcurrentHashMap<String, Long>()

    /** When the log said why a tab stays on SSH, by the tab and the word ([stays]). */
    private val told = ConcurrentHashMap<String, Long>()
    @Volatile private var view = false
    @Volatile private var hidden = false

    private val _bars = MutableStateFlow<Map<String, TerminalBar>>(emptyMap())

    /** The line above each tab's terminal. */
    val bars: StateFlow<Map<String, TerminalBar>> = _bars

    // --- what the rest of the app asks ---

    fun onDisplay(sessionId: String): Boolean = view && !hidden && host.activeTab() == sessionId

    /** The tab's path is crd; also while it is idle or open elsewhere: nothing to reconnect. */
    fun holds(sessionId: String): Boolean = tabs[sessionId]?.crd == true

    /** The link that takes the tab's input; null when its path is not crd or it has none now. */
    fun linkOf(sessionId: String): CrdTermLink? = tabs[sessionId]?.let { t -> if (t.crd) t.link else null }

    /** Output of the tab is on its way here. */
    fun flowing(sessionId: String): Boolean = linkOf(sessionId)?.phase?.value?.running == true

    /** False: the marker of this device may still hold an older tty (the closed SSH shell, the gen before), not its client's. */
    fun marked(tmuxName: String): Boolean = tabs.none { (id, t) -> t.crd && !t.marked && host.tmuxNameOf(id) == tmuxName }

    /** Another object for every SUB: silence is counted from the newest one. */
    fun genOf(sessionId: String): Any? = tabs[sessionId]?.let { t -> if (t.crd) t.gen else null }

    // --- the display ---

    /** The terminal view came on or went off the screen (chat, another screen, a minimized window). */
    fun setView(on: Boolean) {
        if (view == on) return
        view = on
        displayChanged()
    }

    fun setHidden(on: Boolean) {
        if (hidden == on) return
        hidden = on
        displayChanged()
    }

    private fun displayChanged() {
        leaveOthers()
        host.activeTab()?.let { if (onDisplay(it)) { newVisit(it); show(it, kickComes = false) } }
    }

    /** Also a tab that lost the display without a switch: a new or a closed tab moves the active one by itself. */
    private fun leaveOthers() {
        for (id in tabs.keys) if (!onDisplay(id)) leave(id)
    }

    /** [to] is the active tab now. The platform clears the emulator and calls [kick]. */
    fun switched(to: String) {
        leaveOthers()
        newVisit(to)
        if (onDisplay(to)) show(to, kickComes = true)
        val t = tabs[to]
        when {
            t?.crd == true -> FileLogger.log(TAG, "Terminal of $to goes through crd")
            !onDisplay(to) -> stays(to, "hidden") // the chat is over it: decided when it is shown
            t?.fellAt == null -> stays(to, if (waiting.containsKey(to)) "crd-not-ready" else "own-path") // ET, mosh, a forced SSH shell
            else -> Unit // [show] said why, or the image that is on its way will
        }
    }

    /** One line about a tab that is not on crd, with a [why] of a fixed set of words; each once in a visit to the tab, and in [TOLD_MS]. */
    private fun stays(id: String, why: String) {
        if (told.putIfAbsent("$id $why", now()) == null) FileLogger.log(TAG, "Terminal of $id stays on SSH: $why")
    }

    private fun newVisit(id: String) { told.entries.removeIf { it.key.startsWith("$id ") && now() - it.value >= TOLD_MS } }

    private fun leave(id: String) = locked(id) { t ->
        t.kick?.cancel()
        t.watch?.cancel()
        t.watch = null
        dropShadow(id, t, "image-left")
        if (!t.on && t.typedEarly) t.link?.shown(false)
        t.typedEarly = false
        off(t)
        if (!t.crd && t.fellAt != null) host.sshSettled(id) // known by the time the user comes back
    }

    private fun off(t: Tab) {
        if (!t.on) return
        t.on = false
        t.marked = false
        t.link?.shown(false)
    }

    /** [id] came on the display. [kickComes]: the platform clears the emulator first; else the clear goes in the output. */
    private fun show(id: String, kickComes: Boolean) {
        var lost = false
        locked(id) { t ->
            if (t.unseen) { t.unseen = false; passLater(id, t) }
            if (!t.crd) {
                if (t.fellAt == null) return@locked
                t.drops = 0
                // the user has just come to the tab: at once, but the SSH shell stays until the first image is here
                if (kickComes && t.shadow == null) refusal(id, t)?.let { stays(id, it) } ?: startShadow(id, t)
                watchReturn(id, t)
                return@locked
            }
            if (t.elsewhere) return@locked
            // a link that came as a shadow is replaced before the first key of the visit: the new one would not know of a key it held or lost
            if (t.quiet && t.link?.leaving != true && t.link?.phase?.value != TermPhase.HEALING) closeLink(t)
            if (!ensureLink(id, t)) {
                fall(id, t)
                lost = true
                return@locked
            }
            if (kickComes) awaitKick(id, t) else subscribe(id, t)
        }
        if (lost) host.toSsh(id)
    }

    /** The emulator has just been cleared and laid out. True = the tab is crd's: no other redraw is wanted. */
    fun kick(id: String, cols: Int, rows: Int): Boolean {
        val t = tabs[id] ?: return false
        synchronized(t) {
            if (!t.crd) return false
            val link = t.link ?: return true
            if (cols > 1 && rows > 0) link.resize(cols, rows)
            if (!onDisplay(id)) return true
            t.kick?.cancel()
            // nothing of the running SUB was drawn yet: the emulator is still as empty as it asks for
            if (t.on && !t.fed) return true
            off(t)
            on(id, t)
            return true
        }
    }

    private fun awaitKick(id: String, t: Tab) {
        t.kick?.cancel()
        t.kick = scope.launch {
            delay(KICK_MS)
            locked(id) { if (it.crd && !it.on && onDisplay(id)) subscribe(id, it) }
        }
    }

    /** A SUB without a kick of the platform: the clear goes before it in the tab's own output. */
    private fun subscribe(id: String, t: Tab) {
        t.kick?.cancel()
        if (t.link == null) return
        off(t)
        host.output(id, CLEAR) {}
        on(id, t)
    }

    private fun on(id: String, t: Tab) {
        t.fed = false
        t.gen = Any()
        t.marked = false
        t.feed?.decoder?.reset()
        t.on = true
        t.link?.shown(true)
    }

    // --- the path ---

    /**
     * Makes crd the path of [id] when it can be. False = the caller builds the SSH shell, and the path is no longer crd.
     * A tab that has just lost crd gets its shell first.
     */
    fun attach(id: String): Boolean {
        leaveOthers()
        if (tryAttach(id)) return true
        locked(id) { if (it.crd) fall(id, it) }
        if (tabs[id]?.fellAt == null) {
            waiting[id] = NEVER
            host.serverOf(id)?.let { if (terminals()?.ready(it) == true) came(it) } // it came just now
        }
        return false
    }

    /** crd is ready on [server]: its tabs that are on SSH only because it was not may go over ([mayReturn]). */
    fun came(server: String) {
        for (id in tabs.keys) if (host.serverOf(id) == server) locked(id) { it.barredAt = null }
        for (id in waiting.keys) {
            if (host.serverOf(id) != server) continue
            synchronized(waiting) { waiting.remove(id)?.let { key -> tabs.getOrPut(id) { Tab() }.also { if (key != NEVER) it.keyAt = key } } } ?: continue
            locked(id) { t ->
                if (t.crd || t.fellAt != null) return@locked
                t.fellAt = now() - FELL_MS
                t.early = true
                if (onDisplay(id)) watchReturn(id, t) else host.sshSettled(id) // as in [leave]: known by its first switch
            }
        }
    }

    /** The SSH shell of [id] has just been built. crd may have come meanwhile, when there was no shell yet to ask ([came]). */
    fun sshUp(id: String) = locked(id) { t -> if (!t.crd && t.fellAt != null && !onDisplay(id)) host.sshSettled(id) }

    private fun tryAttach(id: String): Boolean {
        val server = host.serverOf(id) ?: return false
        if (terminals()?.ready(server) != true) return false
        val t = tabs.getOrPut(id) { Tab() }
        synchronized(t) {
            if (t.fellAt?.let { now() - it < FELL_MS || !rested(t) } == true || barred(t)) return false
            dropShadow(id, t)
            closeLink(t)
            t.elsewhere = false
            waiting.remove(id)
            if (!ensureLink(id, t)) return false
            if (t.fellAt != null) t.returnedAt = now()
            back(t)
            if (onDisplay(id)) subscribe(id, t)
        }
        return true
    }

    private fun ensureLink(id: String, t: Tab): Boolean {
        val server = host.serverOf(id) ?: return false
        val all = terminals()?.takeIf { it.ready(server) } ?: return t.link?.phase?.value == TermPhase.HEALING
        if (t.link != null) return true
        val feed = Feed(id)
        t.feed = feed
        val link = open(all, server, id, quiet = false, feed) ?: return false
        if (t.feed !== feed) return false // it ended before it began
        adopt(id, t, link)
        t.quiet = false
        return true
    }

    private fun open(all: CrdTerminals, server: String, id: String, quiet: Boolean, feed: Feed): CrdTermLink? {
        val name = host.tmuxNameOf(id) ?: return null
        val (cols, rows) = host.sizeOf(id)
        return all.attach(server, name, host.markerOf(name), cols, rows, quiet, feed).also { feed.link = it }
    }

    private fun adopt(id: String, t: Tab, link: CrdTermLink) {
        t.link = link
        t.feed?.adopted = true
        t.phases = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            link.phase.collect { p -> locked(id) { if (it.link === link && (p == TermPhase.LIVE || p == TermPhase.IDLE) && it.bar.settled()) publish(id, it, atOnce = true) } }
        }
    }

    private fun back(t: Tab) {
        t.crd = true
        t.fellAt = null
        t.early = false
        t.readySince = null
        t.watch?.cancel()
        t.watch = null
    }

    private fun closeLink(t: Tab) {
        t.phases?.cancel()
        t.feed = null
        t.on = false
        t.marked = false
        t.gen = Any()
        t.link?.let { t.link = null; it.close() }
    }

    private fun fall(id: String, t: Tab) {
        if (t.crd) FileLogger.log(TAG, "Terminal of $id goes back to SSH")
        closeLink(t)
        t.crd = false
        t.elsewhere = false
        t.fellAt = now()
        t.readySince = null
        if (onDisplay(id)) watchReturn(id, t)
    }

    /** The tab goes to another transport (ET, mosh, a forced SSH shell) or is closed. */
    fun release(id: String) {
        told.keys.removeIf { it.startsWith("$id ") }
        val t = synchronized(waiting) { waiting.remove(id); tabs.remove(id) } ?: return
        synchronized(t) {
            t.kick?.cancel()
            t.watch?.cancel()
            t.barJob?.cancel()
            t.passJob?.cancel()
            dropShadow(id, t)
            t.crd = false
            closeLink(t)
        }
        _bars.update { it - id }
    }

    fun releaseAll() = (tabs.keys + waiting.keys).forEach(::release)

    /** The tab's tmux session has another name: the gen under the old one ends, and a new one begins. */
    fun renamed(id: String) {
        var lost = false
        locked(id) { t ->
            dropShadow(id, t, "image-renamed")
            if (!t.crd || t.elsewhere) return@locked
            closeLink(t)
            if (!onDisplay(id)) return@locked
            if (ensureLink(id, t)) subscribe(id, t) else { fall(id, t); lost = true }
        }
        if (lost) host.toSsh(id)
    }

    /** "Převzít": the user wants the terminal here again. */
    fun takeOver(id: String) {
        var lost = false
        locked(id) { t ->
            if (!t.crd || !t.elsewhere) return@locked
            t.elsewhere = false
            t.bar.clear()
            publish(id, t, atOnce = true)
            if (!onDisplay(id)) return@locked
            if (ensureLink(id, t)) subscribe(id, t) else { fall(id, t); lost = true }
        }
        if (lost) host.toSsh(id)
    }

    private fun ended(feed: Feed, state: String?, reason: String?) {
        var after: ((String) -> Unit)? = null
        locked(feed.id) { t ->
            val shadow = t.shadow?.feed === feed
            if (!shadow && t.feed !== feed) return@locked
            if (state == "refused" && reason in LASTING) t.barredAt = now()
            if (shadow) { t.early = false; return@locked dropShadow(feed.id, t, "crd-" + CrpLog.word(reason ?: state ?: "gave-up")) }
            FileLogger.log(TAG, "crd terminal of ${feed.id} ended: ${state ?: "given up"} ${reason ?: ""}")
            if (state == "detached") {
                closeLink(t)
                t.elsewhere = true
                note(feed.id, t, TermNotice.Elsewhere)
                return@locked
            }
            val shown = onDisplay(feed.id)
            t.bar.stateOff()
            publish(feed.id, t, atOnce = true)
            when {
                state == "gone" -> { fall(feed.id, t); after = host::gone }
                shown -> { fall(feed.id, t); after = host::toSsh }
                else -> closeLink(t) // idle: decided when it is shown
            }
        }
        after?.invoke(feed.id)
    }

    // --- output ---

    private inner class Feed(val id: String) : CrdTermSink {
        val decoder = Utf8Pieces()
        var link: CrdTermLink? = null

        /** Its link was the tab's path: what became of the keys it took is told also when it is not any more. */
        var adopted = false

        override fun notice(n: TermNotice) = locked(id) { t ->
            if (adopted && (t.feed === this || n.lostKeys)) {
                if (!onDisplay(id)) away(id, t, n)
                note(id, t, n, if (n is TermNotice.Uncertain) link?.unsure() else null)
            }
        }

        override fun output(data: ByteArray, processed: (Boolean) -> Unit) {
            val told = AtomicBoolean()
            val once = { ok: Boolean -> if (told.compareAndSet(false, true)) processed(ok) }
            val t = tabs[id] ?: return once(false)
            var refused = false
            synchronized(t) {
                val s = t.shadow
                when {
                    s != null && s.feed === this -> refused = !takeScreen(id, t, s, data, once)
                    t.feed !== this || !t.crd || !t.on || !onDisplay(id) -> refused = true
                    else -> {
                        t.fed = true
                        host.output(id, decoder.next(data)) { ok -> once(ok && t.feed === this && t.on && onDisplay(id)) }
                    }
                }
            }
            if (refused) once(false)
        }

        override fun takesText(answer: (Boolean) -> Unit) =
            look({ answer(it == true) }) { ClaudeInputBox.takesText(it) && mine() && !host.dialogKnown(id) } // last: the app may have heard of one since the key was pressed

        override fun shows(answer: (CrpSee?) -> Unit) = look(answer, ClaudeInputBox::seen)

        private fun <T> look(answer: (T?) -> Unit, read: (ScreenStateSnapshot) -> T?) {
            scope.launch {
                val seen = try {
                    if (mine()) host.screen(id)?.let(read) else null
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                answer(seen)
            }
        }

        private fun mine() = tabs[id]?.feed === this && onDisplay(id)

        override fun arrived() = locked(id) { t ->
            // a line that has just come stays: the lost key may be one of the same word
            if (t.feed === this && t.barAt?.let { now() - it >= BAR_MS } == true && t.bar.arrived()) publish(id, t, atOnce = true)
        }

        override fun ended(state: String?, reason: String?) = this@CrdTabs.ended(this, state, reason)
    }

    // --- the way back from SSH ---

    /** The user typed into [id], whatever its path is: a shadow must not take the screen from under the keys. */
    fun typed(id: String) {
        synchronized(waiting) { waiting.computeIfPresent(id) { _, _ -> now() } }
        locked(id) { t ->
            t.keyAt = now()
            if (t.on) t.marked = true else t.typedEarly = true
            dropShadow(id, t, "image-typing")
        }
    }

    /**
     * The mouse moves over [id] with no button down: nobody types, and [send] does it. Not while an image is on its way: from then on the SSH
     * shell may close, and it closes only once every report it took is written.
     */
    fun hovers(id: String, send: () -> Unit) {
        val t = tabs[id] ?: return send()
        synchronized(t) { if (t.shadow == null) send() }
    }

    fun resized(id: String, cols: Int, rows: Int) = locked(id) { t ->
        t.shadow?.let { if (it.cols != cols || it.rows != rows) again(id, t, "image-size") }
    }

    /** Runs [emit] of an SSH shell of [id] unless the tab's path is crd: a shell being closed no longer draws. */
    fun fromSsh(id: String, emit: () -> Unit) {
        val t = tabs[id] ?: return emit()
        synchronized(t) { if (!t.crd) emit() }
    }

    /**
     * No attempt waits for input that has not landed in the SSH shell: the tab stays on SSH, and [watchReturn] looks again. A piece
     * that is not written within SshManager's 5 s ends that shell as a lost connection, and so does a server that no longer answers.
     */
    private fun mayReturn(id: String, t: Tab): Boolean = refusal(id, t) == null

    /** Why the tab may not go over now, for [stays]; null = it may. */
    private fun refusal(id: String, t: Tab): String? = when {
        t.crd || t.fellAt == null -> "own-path"
        host.serverOf(id)?.let { terminals()?.ready(it) } != true -> "crd-not-ready"
        !host.sshSettled(id) -> host.sshWaits(id)
        !rested(t) -> "returned-lately"
        barred(t) -> "crd-refused"
        else -> null
    }

    private fun barred(t: Tab): Boolean = t.barredAt?.let { now() - it < BARRED_MS } == true

    private fun rested(t: Tab): Boolean = t.returnedAt.let { it == null || now() - it >= RETURN_MS }

    /** Only while the tab is on the display: an idle app looks for nothing. */
    private fun watchReturn(id: String, t: Tab) {
        if (t.watch?.isActive == true) return
        t.watch = scope.launch {
            while (true) {
                delay(if (t.early) EARLY_MS else WATCH_MS)
                locked(id) { step(id, it) }
            }
        }
    }

    private fun step(id: String, t: Tab) {
        val ready = host.serverOf(id)?.let { terminals()?.ready(it) } == true
        if (!ready) t.readySince = null else if (t.readySince == null) t.readySince = now()
        val since = t.readySince ?: return
        if (t.shadow != null || !onDisplay(id)) return
        if (!t.early && now() - since < UP_MS) return
        if (t.keyAt?.let { now() - it < KEY_MS } == true) return stays(id, "typing")
        refusal(id, t)?.let { return stays(id, it) } // last: it may ask the server
        startShadow(id, t)
    }

    private fun startShadow(id: String, t: Tab) {
        val server = host.serverOf(id) ?: return
        val feed = Feed(id)
        val (cols, rows) = host.sizeOf(id)
        val link = open(terminals() ?: return, server, id, quiet = true, feed) ?: return stays(id, "no-link")
        t.shadow = Shadow(link, feed, cols, rows)
        link.shown(true)
    }

    /** [why] for [stays]; `image-…`: crd was free to go, and the image that was on its way was not taken. */
    private fun dropShadow(id: String, t: Tab, why: String? = null) {
        val s = t.shadow ?: return
        t.shadow = null
        t.readySince = null
        s.link.shown(false)
        s.link.close()
        why?.let { stays(id, it) }
    }

    /**
     * The app itself drops the shadow, for a reason that is over in a moment: the view got another size, or the shell is just taking an
     * answer of the emulator. tmux asks for the colours when its client gets another size more than 30 s after it asked last, so the first
     * switch to a tab met exactly that. The next shadow comes in [EARLY_MS], under the same rules; after [MAX_DROPS] in a row as ever.
     */
    private fun again(id: String, t: Tab, why: String) {
        dropShadow(id, t, why)
        t.early = ++t.drops <= MAX_DROPS
        t.watch?.cancel()
        t.watch = null
        watchReturn(id, t)
    }

    /** The whole [image] of the shadow [s] is here: the tab's path becomes crd. False = it may not any more. */
    private fun takeScreen(id: String, t: Tab, s: Shadow, image: ByteArray, processed: (Boolean) -> Unit): Boolean {
        if (!onDisplay(id)) { dropShadow(id, t, "image-left"); return false }
        (refusal(id, t) ?: if (host.endSshInput(id)) null else host.sshWaits(id))?.let { again(id, t, "image-$it"); return false }
        t.shadow = null
        t.feed = s.feed
        adopt(id, t, s.link)
        t.quiet = true
        back(t)
        t.returnedAt = now()
        FileLogger.log(TAG, "Terminal of $id goes through crd now, its SSH shell closes")
        t.on = true
        t.fed = true
        t.gen = Any()
        host.closeSsh(id)
        host.output(id, CLEAR + s.feed.decoder.next(image)) { ok -> processed(ok && t.feed === s.feed && t.on && onDisplay(id)) }
        return true
    }

    // --- the line above the terminal ---

    private fun note(id: String, t: Tab, n: TermNotice, keys: String? = null) {
        if (n is TermNotice.NotSent && n.count <= 0) return
        t.bar.add(n, keys)
        publish(id, t, atOnce = false)
    }

    /** Keys of [id] were lost and its terminal is not on the display: told where the user is, over the terminal of another tab or in a chat. */
    private fun away(id: String, t: Tab, n: TermNotice) {
        val (count, why) = when (n) {
            is TermNotice.NotSent -> n.count to NoticeBar.reasonOf(n.code)
            is TermNotice.Uncertain -> n.count to null
            else -> return
        }
        t.unseen = true
        val at = host.activeTab() ?: return
        val what = (if (at == id) "Klávesy z terminálu" else "Klávesy v záložce „${host.titleOf(id)}“") + if (count > 1) " (${count}×)" else ""
        if (!onDisplay(at)) return host.lostKeys(at, what, why)
        scope.launch { // not under the lock of [id]
            tabs.getOrPut(at) { Tab() }
            locked(at) { it.bar.others += if (why == null) "$what: možná nedošlo." else "$what: neodesláno, $why."; publish(at, it, atOnce = false) }
        }
    }

    /** At most one new line in [BAR_MS]; what came meanwhile is in the next one. */
    private fun publish(id: String, t: Tab, atOnce: Boolean) {
        val wait = if (atOnce) 0 else t.barAt?.let { BAR_MS - (now() - it) } ?: 0
        if (wait <= 0) return publishNow(id, t)
        if (t.barJob?.isActive == true) return
        t.barJob = scope.launch { delay(wait); locked(id) { publishNow(id, it) } }
    }

    private fun publishNow(id: String, t: Tab) {
        val bar = t.bar.line()
        if (tabs[id] !== t || _bars.value[id] == bar) return
        if (bar != null) t.barAt = now()
        _bars.update { if (bar == null) it - id else it + (id to bar) }
        passLater(id, t)
    }

    private fun passLater(id: String, t: Tab) {
        t.passJob?.cancel()
        if (t.bar.line()?.passing != true || t.unseen) return
        t.passJob = scope.launch {
            delay(PASSING_MS)
            locked(id) { if (it.bar.others.isEmpty()) it.bar.pass() else it.bar.others.clear(); publishNow(id, it) }
        }
    }

    /** Input for a tab off the display was dropped: true when the tab is crd's and its bar says so. */
    fun notSent(id: String): Boolean {
        if (!holds(id)) return false
        locked(id) { note(id, it, TermNotice.NotSent(1, HIDDEN, button = false)) }
        return true
    }

    /** A command for all sessions did not go to [count] of them; said above the terminal of [id]. */
    fun skipped(id: String, count: Int) {
        tabs.getOrPut(id) { Tab() }
        locked(id) { it.bar.skipped += count; publish(id, it, atOnce = false) }
    }

    /** "Pokračovat". */
    fun proceed(id: String) = locked(id) { t ->
        t.bar.pass()
        publish(id, t, atOnce = true)
        t.link?.proceed()
    }

    /** "Zobrazit": the keys that may not have arrived, for the display; the caller takes them off after [TerminalBar.REVEAL_MS]. */
    fun reveal(id: String): String? = tabs[id]?.let { t -> synchronized(t) { t.bar.unsureKeys() } }

    private inline fun locked(id: String, block: (Tab) -> Unit) {
        val t = tabs[id] ?: return
        synchronized(t) { if (tabs[id] === t) block(t) }
    }

    companion object {
        private const val TAG = "CrdTabs"
        /** Erases the screen and the scrollback and resets the emulator, in the output itself so that it keeps its order. */
        const val CLEAR = "\u001b[3J\u001b[2J\u001b[H\u001bc"
        /** Not a code of the wire: the tab itself refused, its terminal is not on the display. */
        const val HIDDEN = "hidden"
        /** Nor this one: the connection is being renewed. */
        const val HEALING = "healing"
        /** Nor this one: a key right behind a lost one. */
        const val PAUSE = "pause"
        /** Nor this one: another answer right behind one, to a dialog whose top edge is not on the display. */
        const val CUT = "cut"
        /** Nor this one: a second Enter right behind one, for a dialog that looks the same. */
        const val TWICE = "twice"
        const val KICK_MS = 1_000L
        const val FELL_MS = 30_000L
        const val RETURN_MS = 120_000L
        const val BARRED_MS = 30 * 60_000L
        /** Refusals that hold until the daemon or its tmux changes: another tmux than it knows, a session it has given up. */
        val LASTING = setOf("E_TERM_TMUX", "E_TERM_FAULT")
        const val UP_MS = 30_000L
        const val KEY_MS = 10_000L
        const val WATCH_MS = 5_000L
        /** [WATCH_MS] of a tab that waits only for its shell to settle. */
        const val EARLY_MS = 250L
        /** So many shadows dropped by the app get another one at once ([again]). */
        const val MAX_DROPS = 4
        const val TOLD_MS = 60_000L
        private const val NEVER = Long.MIN_VALUE
        const val BAR_MS = 2_000L
        const val PASSING_MS = 5_000L
    }
}

/** The bytes of a terminal as text: a character cut by the end of a piece waits for the next one. */
internal class Utf8Pieces {
    private val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var rest = ByteArray(0)

    fun next(data: ByteArray): String {
        val input = ByteBuffer.wrap(rest + data)
        val out = CharBuffer.allocate(input.remaining() + 1)
        decoder.decode(input, out, false)
        rest = ByteArray(input.remaining()).also { input.get(it) }
        return out.flip().toString()
    }

    fun reset() {
        rest = ByteArray(0)
        decoder.reset()
    }
}

/** One line above the terminal: what happened, and what the user can do about it. */
data class TerminalBar(val text: String, val actions: List<Action> = emptyList(), internal val passing: Boolean = false) {
    enum class Action(val label: String) { SHOW("Zobrazit"), PROCEED("Pokračovat"), TAKE_OVER("Převzít") }

    companion object {
        /** How long "Zobrazit" shows the keys. */
        const val REVEAL_MS = 10_000L
    }
}

/** Adds up what [TermNotice]s say. A lost key is never covered by a state of the connection. */
internal class NoticeBar {
    private var state: TermNotice? = null
    private var refused: TermNotice.NotSent? = null
    private var unsure = 0
    private val keys = StringBuilder() // of [unsure]; gone with the line
    var skipped = 0

    /** Of the keys lost in other tabs; shown before what this tab has to say, and gone by itself. */
    val others = ArrayList<String>()

    fun unsureKeys(): String? = keys.toString().ifEmpty { null }

    fun add(n: TermNotice, keys: String? = null) {
        when (n) {
            is TermNotice.NotSent -> refused = n.copy(
                count = n.count + (refused?.count ?: 0),
                button = n.button || refused?.button == true,
                code = refused?.takeIf { it.button && !n.button }?.code ?: n.code,
            )
            is TermNotice.Uncertain -> { unsure += n.count; keys?.let(this.keys::append) }
            else -> state = n
        }
    }

    /** The terminal runs, or is not shown: true when a line about its state goes away. */
    fun settled(): Boolean = state != null && state != TermNotice.Elsewhere && stateOff()
    fun stateOff(): Boolean = (state != null).also { state = null }

    /** A key went in: the line about refused ones is over, unless it waits for the button. True when it was there. */
    fun arrived(): Boolean = (refused?.button == false).also { if (it) refused = null }

    /** What the user has seen, or answered. */
    fun pass() {
        refused = null
        unsure = 0
        keys.setLength(0)
        skipped = 0
    }

    fun clear() {
        pass()
        state = null
    }

    fun line(): TerminalBar? {
        val r = refused
        return when {
            others.isNotEmpty() -> TerminalBar(others.joinToString(" "), passing = true)
            state == TermNotice.Elsewhere -> TerminalBar("Terminál je otevřený jinde na tomto zařízení.", listOf(TerminalBar.Action.TAKE_OVER))
            unsure > 0 -> TerminalBar(
                (if (unsure == 1) "Poslední klávesa" else if (unsure < 5) "Poslední $unsure klávesy" else "Posledních $unsure kláves") +
                    " možná " + (if (unsure == 1) "nedošla" else if (unsure < 5) "nedošly" else "nedošlo") + ". Zkontroluj obrazovku.",
                if (keys.isNotEmpty()) listOf(TerminalBar.Action.SHOW, TerminalBar.Action.PROCEED) else listOf(TerminalBar.Action.PROCEED),
            )
            r != null && r.button -> TerminalBar(refusedText(r), listOf(TerminalBar.Action.PROCEED))
            r != null -> TerminalBar(refusedText(r), passing = true)
            skipped > 0 -> TerminalBar("Neodesláno do $skipped session: jejich terminál není na obrazovce.", passing = true)
            else -> when (state) {
                TermNotice.Loading -> TerminalBar("Načítám obrazovku, klávesy se zatím neposílají.")
                TermNotice.Healing -> TerminalBar("Neodesláno – spojení se obnovuje.")
                TermNotice.Checking -> TerminalBar("Spojení se ověřuje.")
                else -> null
            }
        }
    }

    private fun refusedText(n: TermNotice.NotSent): String = "Neodesláno" + (if (n.count > 1) " (${n.count}×)" else "") + ": " + reasonOf(n.code) + "."

    companion object {
        fun reasonOf(code: String): String = when (code) {
            "E_TERM_SCROLL" -> "posouval ses v historii"
            "E_TERM_PANE" -> "přepnul se panel"
            CrpTermPty.SEEN -> "obrazovka se mezitím změnila"
            "E_TERM_LOCKED" -> "načítám obrazovku"
            "E_PANE_MODE" -> "session je ve výběru oken"
            "E_BUSY" -> "právě se odesílá zpráva z chatu"
            CrdTabs.HIDDEN -> "terminál není na obrazovce"
            CrdTabs.HEALING -> "spojení se obnovuje"
            CrdTabs.CUT -> "dialog není vidět celý a jednu klávesu už dostal, na chvíli přestaň psát"
            CrdTabs.TWICE -> "Enter už tu odpověděl, na chvíli přestaň psát"
            CrdTabs.PAUSE -> "předchozí klávesa nedošla, na chvíli přestaň psát"
            "E_IN_SIZE" -> "vložení je větší než 1 MiB"
            "E_IN_UNSUPPORTED", "E_IN_UTF8" -> "klávesu neumím poslat"
            "E_IN_EXPIRED" -> "spojení je moc pomalé"
            "E_TERM_HALT" -> "psaní stojí, dokud nepokračuješ"
            else -> "terminál se mezitím obnovil"
        }
    }
}
