package com.clauderemote.session.service.crp.pair

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * The commands for a server's entry as the screen gives them. They run in [scope], that of the orchestrator: a command goes on when the screen is
 * left, but ends with the orchestrator (a recreated activity), and then nobody learns what came of it; the next screen reads the list. What came of a
 * command is kept per server until the user has seen it, and after every command the list is read again. Nothing is repeated by
 * itself, and one command per server runs at a time; only closing the entry does not wait for an opening under way.
 */
internal class NetCommands(private val service: NetPairingService, private val scope: CoroutineScope) {
    enum class Kind { ON, OFF, REVOKE, RESET }

    /** [outcome] null = nothing was sent, the saved SSH key has to be compared (again). */
    data class Done(
        val kind: Kind, val outcome: NetOutcome?,
        /** The device a [Kind.REVOKE] was for. */
        internal val pin: String? = null,
        internal val seen: Boolean = false,
        /** The reading that belongs to it: only a later one makes it old. */
        internal val until: Long = 0,
    )

    data class State(
        /** The newest command, while it runs. */
        val running: Kind? = null,
        /** What came of the last command; gone with the next one, and as soon as something newer is known ([stands]). */
        val done: Done? = null,
        /** The newest list that could be read. Null = none yet, or the saved SSH key has to be compared first ([compare]). */
        val list: NetList? = null,
        /** What came instead of a list when it was last asked for: [list] is an older one then. */
        val failed: NetAnswer? = null,
        val compare: Boolean = false,
        /** How many lists are on their way. */
        val reading: Int = 0,
        /** The number of the reading [list], [failed] and [compare] come from. */
        internal val from: Long = 0,
        internal val command: Long = 0,
        /** The number of an opening whose answer is not here yet. */
        internal val opening: Long? = null,
    ) {
        /** [list] is what the server says now, not only what it said last. */
        val fresh: Boolean get() = list != null && failed == null && reading == 0
    }

    private val states = MutableStateFlow<Map<String, State>>(emptyMap())
    private val numbers = AtomicLong()

    fun state(serverId: String): State = states.value[serverId] ?: State()
    fun flow(serverId: String): Flow<State> = states.map { it[serverId] ?: State() }.distinctUntilChanged()

    /** Reads the server's list. A result nobody has seen yet outlives it, unless the list says otherwise. */
    fun refresh(serverId: String) {
        val n = numbers.incrementAndGet()
        change(serverId) { s -> s.copy(done = s.done?.let { if (it.seen) it else it.copy(until = n) }) }
        scope.launch { read(serverId, n) }
    }

    /** The result is on the screen, and somebody looks at it. */
    fun seen(serverId: String) = change(serverId) { it.copy(done = it.done?.copy(seen = true)) }

    /** The screen is left: a result that was seen has done its work. */
    fun left(serverId: String) = change(serverId) { if (it.done?.seen == true) it.copy(done = null) else it }

    /** The user has compared the SSH key, or paired: the last result is of the time before. */
    fun outdated(serverId: String) = change(serverId) { it.copy(done = null) }

    /** [seen] = the list that was on the screen when the user decided, never a fresher one ([NetAdmin.on]). */
    fun on(serverId: String, addr: String, seen: NetAnswer): Boolean = start(serverId, Kind.ON) { service.serverOn(serverId, addr, seen) }

    /**
     * Also beside an opening under way: whichever reaches the server first, it ends closed ([NetAdmin.on] names the switch it saw). A close that
     * is not certainly done leaves that opening where it was: it may still open the port, so it is shown and can be closed again.
     */
    fun off(serverId: String): Boolean = start(serverId, Kind.OFF) { service.serverOff(serverId) }
    fun revoke(serverId: String, device: NetDevice): Boolean = start(serverId, Kind.REVOKE, device.pin) { service.revoke(serverId, device) }
    fun reset(serverId: String): Boolean = start(serverId, Kind.RESET) { service.reset(serverId) }

    /** False = another command for this server is running, nothing was started. */
    private fun start(serverId: String, kind: Kind, pin: String? = null, send: suspend () -> NetOutcome?): Boolean {
        val n = numbers.incrementAndGet()
        var started = false
        change(serverId) { s ->
            started = s.running == null || (kind == Kind.OFF && s.running == Kind.ON)
            if (started) s.copy(running = kind, done = null, command = n, opening = if (kind == Kind.ON) n else s.opening) else s
        }
        if (!started) return false
        scope.launch {
            val outcome = try {
                send()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                NetOutcome(NetAnswer.UNKNOWN) // it may have been sent
            }
            val list = numbers.incrementAndGet()
            // overtaken by a close: that one speaks, also beside the list this one brings
            change(serverId) { s ->
                val opening = s.opening?.takeIf { it != n }
                val done = Done(kind, outcome, pin, until = list)
                when {
                    s.command != n -> s.copy(done = s.done?.copy(until = list), opening = opening)
                    kind == Kind.OFF && opening != null && outcome?.answer?.action != NetAction.DONE -> s.copy(done = done, running = Kind.ON, command = opening)
                    else -> s.copy(done = done, opening = null)
                }
            }
            try {
                read(serverId, list)
            } finally {
                change(serverId) { if (it.command == n) it.copy(running = null) else it }
            }
        }
        return true
    }

    /** Of two lists on their way the one asked for later ([n]) counts, in whatever order they come. */
    private suspend fun read(serverId: String, n: Long) {
        change(serverId) { it.copy(reading = it.reading + 1) }
        try {
            val read = try {
                service.devices(serverId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                NetList(NetAnswer.UNKNOWN, PairingCheck.UNKNOWN)
            }
            change(serverId) { s ->
                when {
                    n <= s.from -> s
                    read == null -> s.copy(list = null, failed = null, compare = true, from = n)
                    read.list.result != NetResult.LISTED -> s.copy(failed = read.list, compare = false, from = n)
                    else -> s.copy(list = read, failed = null, compare = false, from = n, done = s.done?.takeIf { n <= it.until && it.stands(read.list) })
                }
            }
        } finally {
            change(serverId) { it.copy(reading = it.reading - 1) }
        }
    }

    /** [list], read after the command, does not say the opposite of what the command reported. */
    private fun Done.stands(list: NetAnswer): Boolean = when {
        outcome == null || outcome.answer.action != NetAction.DONE -> true
        kind == Kind.ON -> outcome.now?.takeIf { it.devicesKnown }.let { now ->
            if (now == null) list.files["off"] != "present" else list.entry == now.entry && list.devices.size == now.devices.size
        }
        kind == Kind.OFF -> list.files["off"] == "present" // closed for another reason it opens with the next pairing
        kind == Kind.REVOKE -> list.devices.none { it.pin == pin }
        else -> list.devices.isEmpty()
    }

    private fun change(serverId: String, how: (State) -> State) = states.update { it + (serverId to how(it[serverId] ?: State())) }
}
