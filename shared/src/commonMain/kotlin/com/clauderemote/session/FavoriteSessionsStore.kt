package com.clauderemote.session

import com.clauderemote.session.service.ManifestCommands
import com.clauderemote.storage.FavoriteSessionsStorage
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Priority sessions (★, "Prioritní"): the tmux sessions the user marked as the ones they work on first, per server.
 * Keyed by tmux name, the one identity every device and a restore share (a tab id is local). Only ordering and a mark in
 * the lists depend on it — nothing else (notifications, the watch, drift) reads it.
 *
 * The truth is the server's `~/.claude-remote/favorites`, so a mark set on one device shows on the others:
 *  - a toggle is one operation on the server ([write] = `ManifestCommands.favoriteWrite`), whose answer is the whole file;
 *  - every reconcile round of a server reads the file too (section `fav`, [importFromServer]) — no reader of its own.
 *
 * [state] is the server's last answer per server ([confirmed], kept in [storage] for a cold start), overlaid with this
 * device's own toggles that the server has not answered yet ([pending]): a toggle shows at once, and goes back with an
 * error when its write fails. A reconcile round that STARTED before the last answer of its server is dropped: it may
 * have read the file before that write, and would put the old mark back for a period.
 *
 * Writes of one server go one at a time ([drain]): ten taps on one ★ send at most two writes, the one in flight and then
 * the last wanted state, if it still differs from what the server answered. All of it runs on [io], never on the
 * caller's (UI) thread.
 *
 * Time ([clock]) is monotonic, and must be the same source as the reconcile round's start ([MONOTONIC_MS], the default
 * of both): a wall clock set back (NTP after a boot) made every round look older than the last answer, so none was
 * imported until the clock caught up.
 */
internal class FavoriteSessionsStore(
    private val scope: CoroutineScope,
    /** Mark ([add]) or unmark [tmuxName] on [serverId]; the server's whole set afterwards, or null = not written / not known. */
    private val write: suspend (serverId: String, tmuxName: String, add: Boolean) -> Set<String>?,
    /** Move the mark of [oldName] to [newName] on [serverId] only when the server's file has it; the whole set, or null. */
    private val move: suspend (serverId: String, oldName: String, newName: String) -> Set<String>? = { _, _, _ -> null },
    private val storage: FavoriteSessionsStorage? = null,
    private val clock: () -> Long = MONOTONIC_MS,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /**
     * Returns once no earlier write of the marks of [serverId] can still run there. Waited for BEFORE a wish is picked, so
     * the taps made meanwhile end in one write, the last wish.
     */
    private val awaitWrites: suspend (serverId: String) -> Unit = {},
) {
    /**
     * One wanted state of one name, not yet answered by the server. [quiet] = a failure is logged, not shown. [from]
     * (kolo 5 W6): the name is wanted marked by moving [from]'s mark — the server's conditional move, never a blind add.
     */
    private data class Op(val add: Boolean, val quiet: Boolean, val from: String? = null)

    private val lock = Any()
    private val confirmed = HashMap<String, Set<String>>(storage?.load().orEmpty())
    private val pending = HashMap<String, LinkedHashMap<String, Op>>()
    private val lastAckAt = HashMap<String, Long>()
    private val writers = HashSet<String>()
    /** The write [drain] has on the wire per server: (name, wish). */
    private val inFlight = HashMap<String, Pair<String, Op>>()
    /**
     * Names whose last write got no answer: it may have landed, so [confirmed] says nothing about them and the next wish is
     * always sent. Only the answer of a later write ends it: a round may have read the file before the lost write landed.
     */
    private val unsure = HashMap<String, MutableSet<String>>()
    /** Servers deleted on this device: an answer or a round still under way for one never brings its key back. */
    private val forgotten = HashSet<String>()

    private val _state = MutableStateFlow(view())
    /** serverId → the tmux names marked as priority there, as the lists should show them now. */
    val state: StateFlow<Map<String, Set<String>>> = _state.asStateFlow()

    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** A toggle the server did not take (shown once, the mark is back where it was). */
    val errors: SharedFlow<String> = _errors.asSharedFlow()

    /** Writes sent so far (tests: coalescing). */
    val writeCount = java.util.concurrent.atomic.AtomicInteger()

    /** A write of [serverId] is still under way, its answer not yet taken (tests: wait for an answer). */
    internal fun writing(serverId: String): Boolean = synchronized(lock) { serverId in writers }

    fun isPriority(serverId: String, tmuxName: String): Boolean = tmuxName in _state.value[serverId].orEmpty()

    /** Flip the mark of [tmuxName] on [serverId] as the user sees it now. */
    fun toggle(serverId: String, tmuxName: String) = set(serverId, tmuxName, !isPriority(serverId, tmuxName))

    /** Want [tmuxName] marked ([add]) or not. Shows at once; the write follows on [io]. */
    fun set(serverId: String, tmuxName: String, add: Boolean, quiet: Boolean = false) {
        if (!ManifestCommands.isFavoriteNameOk(tmuxName)) {
            FileLogger.log(TAG, "Priority of an unusable tmux name refused on $serverId")
            if (!quiet) _errors.tryEmit("Tuhle session nejde označit (neplatné jméno)")
            return
        }
        val start = synchronized(lock) {
            if (serverId in forgotten) return
            pending.getOrPut(serverId) { LinkedHashMap() }[tmuxName] = Op(add, quiet)
            publish()
            writers.add(serverId)
        }
        if (start) scope.launch(io) { drain(serverId) }
    }

    /**
     * A NEW tmux session was just created under [tmuxName] (a fresh launch, after its create): a mark the server's file
     * still holds for the name belongs to an earlier session of it — closed elsewhere or killed outside the app — and
     * would make the new one priority by inheritance. Dropped, quietly; only when the server's answer holds it.
     */
    fun dropForFreshSession(serverId: String, tmuxName: String) {
        val marked = synchronized(lock) { tmuxName in confirmed[serverId].orEmpty() }
        if (marked) set(serverId, tmuxName, add = false, quiet = true)
    }

    /**
     * After a real close of [tmuxName] in this app (the undo window is over): its mark goes, best effort and quietly —
     * the names are deterministic, and a new session in the same folder would otherwise inherit it. Nothing is sent
     * for a name that is not marked.
     */
    fun removeAfterClose(serverId: String, tmuxName: String) {
        if (isPriority(serverId, tmuxName)) set(serverId, tmuxName, add = false, quiet = true)
    }

    /**
     * The `fav` section of a reconcile round of [serverId] that started at [roundStartedAtMs]. Null (unknown: the
     * section failed, was cut off, or the server's script predates it) never changes anything.
     */
    fun importFromServer(serverId: String, favorites: Set<String>?, roundStartedAtMs: Long) {
        if (favorites == null) return
        synchronized(lock) {
            if (serverId in forgotten) return
            val ack = lastAckAt[serverId]
            if (ack != null && roundStartedAtMs < ack) {
                FileLogger.log(TAG, "Priority sessions of $serverId: a round older than the last write answered, not imported")
                return
            }
            if (confirmed[serverId] == favorites) return
            confirmed[serverId] = favorites
            persist()
            publish()
        }
    }

    /** The answer of a write made elsewhere in the app (the rename's move of the mark): authoritative, like [drain]'s. */
    fun importAck(serverId: String, favorites: Set<String>) {
        synchronized(lock) {
            if (serverId in forgotten) return
            lastAckAt[serverId] = clock()
            unsure.remove(serverId)
            confirmed[serverId] = favorites
            persist()
            publish()
        }
    }

    /**
     * [oldName] was renamed to [newName] on [serverId] (the rename's move of the mark answered [favorites], null = not
     * known). A wish of this device for the old name follows the session to the new one: a waiting one is re-keyed, and
     * one already on the wire also gets a quiet removal of the old name queued — when it lands after the move, it adds
     * the old name back as an orphan, which that removal clears (when it landed before, the move took it along and the
     * removal is dropped unsent: the server's answer already says the name is not there).
     *
     * Without an answer ([favorites] null: the move did not get `favorites.lock` within 1 s, or its answer was lost)
     * and with no wish of this device for the old name, a name the server last said was marked moves from here: the
     * server's conditional move again (kolo 5 W6: [move], only a marked old name moves — a blind add of the new name
     * brought back a ★ another device had taken off meanwhile). Idempotent: a move that did land unanswered changes
     * nothing.
     */
    fun afterRename(serverId: String, oldName: String, newName: String, favorites: Set<String>?) {
        if (favorites != null) importAck(serverId, favorites)
        if (!ManifestCommands.isFavoriteNameOk(newName)) return
        val start = synchronized(lock) {
            if (serverId in forgotten) return
            val waiting = pending[serverId]?.remove(oldName)
            val flying = inFlight[serverId]?.takeIf { it.first == oldName }?.second
            val wish = waiting ?: flying
            if (wish == null) {
                if (favorites != null || oldName !in confirmed[serverId].orEmpty()) { publish(); return }
                pending.getOrPut(serverId) { LinkedHashMap() }.putIfAbsent(newName, Op(add = true, quiet = true, from = oldName))
                publish()
                return@synchronized writers.add(serverId)
            }
            val ops = pending.getOrPut(serverId) { LinkedHashMap() }
            ops.putIfAbsent(newName, wish)
            if (flying != null) ops[oldName] = Op(add = false, quiet = true)
            publish()
            writers.add(serverId)
        }
        if (start) scope.launch(io) { drain(serverId) }
    }

    /** A deleted server takes its marks with it (this device's copy only; the server file is the box's). */
    fun forgetServer(serverId: String) {
        synchronized(lock) {
            // server ids are random and never reused: what is still under way for this one must not bring it back
            forgotten.add(serverId)
            confirmed.remove(serverId)
            pending.remove(serverId)
            unsure.remove(serverId)
            lastAckAt.remove(serverId)
            persist()
            publish()
        }
    }

    /** One server's writes, one at a time, until nothing it wants differs from what the server answered. */
    private suspend fun drain(serverId: String) {
        var done = false
        try {
            while (true) {
                awaitWrites(serverId)
                val next = synchronized(lock) {
                    val ops = pending[serverId]
                    val have = confirmed[serverId].orEmpty()
                    // what the server already says needs no write (another device did it, or an answer covered it)
                    val open = unsure[serverId].orEmpty()
                    ops?.entries?.removeAll { (name, op) -> name !in open && (name in have) == op.add }
                    if (ops != null && ops.isEmpty()) pending.remove(serverId)
                    publish()
                    val e = ops?.entries?.firstOrNull()
                    if (e == null || serverId in forgotten) { writers.remove(serverId); done = true; return }
                    inFlight[serverId] = e.key to e.value
                    e.key to e.value
                }
                val (name, op) = next
                writeCount.incrementAndGet()
                val answer = try {
                    if (op.from != null) move(serverId, op.from, name) else write(serverId, name, op.add)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    FileLogger.log(TAG, "Priority write on $serverId failed: ${e.javaClass.simpleName}: ${e.message}")
                    null
                }
                synchronized(lock) {
                    inFlight.remove(serverId)
                    if (serverId in forgotten) { writers.remove(serverId); done = true; return }
                    val ops = pending[serverId]
                    if (answer != null) {
                        lastAckAt[serverId] = clock()
                        unsure.remove(serverId)
                        confirmed[serverId] = answer
                        // a later tap on the same name is a new wish and stays; the one just sent is answered
                        if (ops?.get(name) == op) ops.remove(name)
                        persist()
                    } else {
                        unsure.getOrPut(serverId) { HashSet() } += name
                        if (ops?.get(name) == op) {
                            ops.remove(name)
                            FileLogger.log(TAG, "Priority of a session on $serverId not saved (add=${op.add}), shown as before")
                            if (!op.quiet) _errors.tryEmit(if (op.add) "Prioritu se nepodařilo uložit na server" else "Prioritu se nepodařilo zrušit na serveru")
                        }
                    }
                    if (ops != null && ops.isEmpty()) pending.remove(serverId)
                    publish()
                }
            }
        } finally {
            // A cancelled or broken writer must not leave the server marked busy: the next toggle starts a new one. Not
            // after a normal end: a toggle right after it may already have started the next writer.
            if (!done) synchronized(lock) { writers.remove(serverId); inFlight.remove(serverId) }
        }
    }

    private fun view(): Map<String, Set<String>> {
        val out = HashMap<String, Set<String>>()
        for (id in confirmed.keys + pending.keys) {
            val s = confirmed[id].orEmpty().toMutableSet()
            pending[id]?.forEach { (name, op) ->
                if (op.from != null) { if (s.remove(op.from)) s.add(name) } else if (op.add) s.add(name) else s.remove(name)
            }
            if (s.isNotEmpty()) out[id] = s
        }
        return out
    }

    private fun publish() { _state.value = view() }

    private fun persist() {
        try {
            storage?.save(confirmed)
        } catch (e: Exception) {
            FileLogger.error(TAG, "Saving the priority sessions failed", e)
        }
    }

    internal companion object {
        private const val TAG = "Favorites"

        /**
         * The one clock of the priority sessions: this store's answers and the reconcile round's start
         * ([com.clauderemote.session.service.ExecServerReconciler]) compare against each other, so both read it.
         * Monotonic (not the wall clock, which can be set back).
         */
        val MONOTONIC_MS: () -> Long = { System.nanoTime() / 1_000_000 }
    }
}
