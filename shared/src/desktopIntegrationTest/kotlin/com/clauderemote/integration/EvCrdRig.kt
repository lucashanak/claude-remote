package com.clauderemote.integration

import com.clauderemote.integration.testsupport.ThrottleRelay
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.ConnectionRegistry
import com.clauderemote.session.service.EvPath
import com.clauderemote.session.service.EventSink
import com.clauderemote.session.service.ExecTransportManager
import com.clauderemote.session.service.GatedExecChannels
import com.clauderemote.session.service.HookEventSink
import com.clauderemote.session.service.JarvisAlert
import com.clauderemote.session.service.JarvisAlertHub
import com.clauderemote.session.service.JarvisAlertSink
import com.clauderemote.session.service.JarvisFeed
import com.clauderemote.session.service.JarvisLeaseEdge
import com.clauderemote.session.service.LinkState
import com.clauderemote.session.service.NotificationService
import com.clauderemote.session.service.UngatedExecChannels
import com.clauderemote.session.service.crp.conn.CrpKeyValueStore
import com.clauderemote.session.service.crp.ev.EvPhase
import com.clauderemote.session.service.crp.layer.CrpAttach
import com.clauderemote.session.service.crp.layer.CrpLayer
import com.clauderemote.session.service.crp.layer.CrpProcessState
import com.clauderemote.storage.ServerStorage
import com.jcraft.jsch.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * B2b K5 rig (EV-1/EV-2, dodatek B2bc-4 §1.2): the REAL [NotificationService] (its Stage A watcher loop over a LONG exec channel of
 * a real sshd, the real sink, reducer, Jarvis hub and K4's [com.clauderemote.session.service.crp.layer.EvRoute]) with the REAL
 * [CrpLayer] (K's connection, BP's ev source) to the REAL crd of a [CrdFixture] — the daemon, its kill, restart, shim and
 * `crd.off` only through the fixture's C0i-4 API, never a `crd serve` of the rig. Private HOME/TMUX/XDG of the fixture, its
 * sandbox `ps`. The levers explicitly (dodatek 4 §1 rules): `crdOn = { true }`, `crdFlow` = an own flow with crd/crdEv/crdTx on
 * (never the global CommFlags); [leversOn] = false gives `crdFlow = { null }` (the mutant "levers off": nothing goes over CRP).
 *
 * Recording: every applied hook event by its `atMs` (the KBT-13 oracle: lost = never applied, a line the reducer dropped as older
 * included), Stop notifications, forget checks, Jarvis alerts; a decorator of the sink EvRoute hands CRP's road to (CRP road ups
 * and lines), every owner transition with its time, the CRP and `ev stats` lines.
 */
internal class EvCrdRig(
    reapDelayMs: Long = 0,
    val hooksOn: Boolean = true,
    leversOn: Boolean = true,
    /** Down/up bytes per second of a [ThrottleRelay] between the app's session and sshd; null = direct. */
    throttle: Pair<Long, Long>? = null,
    statsEveryMs: Long = 1_000,
    /** EvRoute's hand-over cap (production 30 s). */
    overlapMaxMs: Long = 30_000,
    val dev: String = "desktop-d14d0402",
    existing: CrdFixture? = null,
) : AutoCloseable {
    val serverId = "srv-ev"
    val tmux = "claude-server-ev1"
    val sessionId = "sess-ev1"
    val fx: CrdFixture = existing ?: CrdFixture.start(reapDelayMs = reapDelayMs)
    private val ownsFixture = existing == null
    val f: SshdFixture = fx.f
    val relay: ThrottleRelay? = throttle?.let { ThrottleRelay(f.port, it.first, it.second) }
    val session: Session = openSession(relay?.port ?: f.port)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val logs = CopyOnWriteArrayList<String>()

    private class Manager(private val s: Session) : ExecTransportManager {
        override fun ensure(serverId: String) {}
        override fun session(serverId: String): Session? = s.takeIf { it.isConnected }
        override suspend fun await(serverId: String, ms: Long): Session? = session(serverId)
        override fun state(serverId: String): StateFlow<LinkState> = MutableStateFlow(LinkState.Up("test"))
        override fun close(serverId: String) {}
        override fun onNetworkLost() {}
        override fun onNetworkAvailable() {}
        override fun generation(serverId: String): Long = 1
        override fun setKeepAlive(ms: Int) {}
        override fun closeStuck(serverId: String, gen: Long): Boolean = false
    }

    private val mgr = Manager(session)
    val channels = GatedExecChannels(mgr, crdOn = { true })
    val levers = MutableStateFlow(
        CommFlags.Effective(
            pool = true, exec = true, hooks = hooksOn, lazy = false, fgDeadlink = false, warmTabs = 0, bgParkGraceS = 0,
            crd = true, crdEv = true, crdTx = true,
        ),
    )
    val layer = CrpLayer(
        parent = scope, manager = mgr, lease = { channels.leaseCrp(it) }, crdOn = { true },
        crdFlow = { if (leversOn) levers else null }, log = { logs += it },
    )

    /** atMs of an applied hook event → how often it was applied. */
    val applied = ConcurrentHashMap<Long, AtomicInteger>()
    val stops = CopyOnWriteArrayList<String>()
    val forgetChecks = CopyOnWriteArrayList<String>()
    val alerts = CopyOnWriteArrayList<String>()
    val crpLines = AtomicLong()
    /** Monotonic ms of every CRP road up in the sink (a source attempt's first Backlog/Live). */
    val crpUps = CopyOnWriteArrayList<Long>()
    val owners = CopyOnWriteArrayList<Pair<Long, EvPath?>>()
    /** EvRoute's road number of every CRP road up, in order. */
    val crpRoads = CopyOnWriteArrayList<Long>()
    /** Non-null: a CRP line of a road above this one waits in the sink until it is null again (a consumer that hangs). */
    @Volatile var holdCrpAboveRoad: Long? = null
    val service: NotificationService

    init {
        CrpProcessState.resetForTest()
        if (!hooksOn) CommFlags.set(CommFlags.Raw(hooks = false))
        val store = ConcurrentHashMap<String, String>()
        layer.attach(CrpAttach(CrpKeyValueStore(read = { store[it] }, writeSync = { k, v -> store[k] = v }), dev, ::nowMs, "1.0.600"))
        layer.setForeground(true)
        val tabs = TabManager()
        val registry = ConnectionRegistry(ServerStorage(InMemoryKeyValueStore()), tabs)
        registry.execChannels = UngatedExecChannels { session }
        val hub = JarvisAlertHub().also {
            it.sink = object : JarvisAlertSink {
                override fun onAlert(alert: JarvisAlert, feed: JarvisFeed) { alerts += alert.id }
                override fun onCleared() {}
                override fun onLeaseChanged(edge: JarvisLeaseEdge) {}
            }
        }
        service = NotificationService(
            scope = scope, registry = registry, tabManager = tabs, isBackground = { true },
            updateActivity = { _, _ -> }, lastAssistantEntry = { null }, entriesOf = { emptyList() }, streamOrNull = { null },
            onNeedsInput = { id, kind, _, _, _, _ -> stops += "$id $kind" }, jarvis = hub, streams = { layer },
        )
        service.hookSink = object : HookEventSink {
            override fun onActivity(serverId: String, tmuxName: String, atMs: Long) { applied.computeIfAbsent(atMs) { AtomicInteger() }.incrementAndGet() }
            override fun onCheckClosed(serverId: String, tmuxName: String, delayMs: Long) { forgetChecks += tmuxName }
        }
        service.evRouteLogForTest = { logs += it }
        service.evStatsEveryMsForTest = statsEveryMs
        service.evOverlapMaxMsForTest = overlapMaxMs
        service.afterEvOwnerForTest = { _, to -> owners += nowMs() to to }
        var wrapped: Pair<EventSink, EventSink>? = null
        service.evRouteSinkForTest = { s ->
            wrapped?.takeIf { it.first === s }?.second ?: Recording(s).also { wrapped = s to it }
        }
    }

    /** CRP's road as EvRoute feeds it: counted, then handed to the real sink. */
    private inner class Recording(private val d: EventSink) : EventSink {
        override fun onLive(serverId: String, path: EvPath, attempt: Long, up: Boolean, hooksOn: Boolean) {
            if (up && path == EvPath.CRP) { crpUps += nowMs(); crpRoads += attempt }
            d.onLive(serverId, path, attempt, up, hooksOn)
        }
        override fun onClock(serverId: String, path: EvPath, attempt: Long, skewMs: Long, errMs: Long) = d.onClock(serverId, path, attempt, skewMs, errMs)
        override fun onLine(serverId: String, path: EvPath, attempt: Long, src: String?, bytes: ByteArray) {
            if (path == EvPath.CRP) {
                while (holdCrpAboveRoad?.let { attempt > it } == true) Thread.sleep(10)
                crpLines.incrementAndGet()
            }
            d.onLine(serverId, path, attempt, src, bytes)
        }
    }

    private fun openSession(port: Int): Session {
        val jsch = com.jcraft.jsch.JSch()
        jsch.addIdentity("integration", f.privateKey.toByteArray(), null, null)
        val s = jsch.getSession(f.username, "127.0.0.1", port)
        s.setConfig("StrictHostKeyChecking", "no")
        s.timeout = 15_000
        s.connect(15_000)
        return s
    }

    /** The registration of the one session: the watcher starts, the route opens the source (crd and the lever on). */
    fun start() = service.startNotifyWatcher(sessionId, tmux, serverId)

    fun phase(): EvPhase? = layer.events(serverId)?.phase?.value
    fun live(): Boolean = phase() is EvPhase.Live
    fun owner(): EvPath? = service.evOwner(serverId)
    fun stageAChannel(): Any? = service.watcherChannelForTest(serverId)

    /** The sum of `handovers=` over every `ev stats` line so far. */
    fun handovers(): Int = logs.filter { "ev stats " in it }.sumOf { Regex("handovers=(\\d+)").find(it)?.groupValues?.get(1)?.toInt() ?: 0 }

    // ---- the four sources (R11): events, notify, forget, jarvis

    private val cache: File get() = File(f.home, ".cache/claude-remote").apply { mkdirs() }
    val eventsFile: File get() = File(cache, "events")
    val notifyFile: File get() = File(cache, "notify")
    val jarvisFile: File get() = File(cache, "jarvis-alerts")
    val forgetFile: File get() = File(f.home, ".claude-remote/forget.log").also { it.parentFile.mkdirs() }

    private var lastAt = 0L

    private fun append(file: File, line: String) {
        synchronized(this) { FileOutputStream(file, true).use { it.write("$line\n".toByteArray()) } }
    }

    private fun b64(s: String) = java.util.Base64.getEncoder().encodeToString(s.toByteArray())

    /** One v2 hook line with a unique, growing `atMs` (server clock = this box's); returns the `atMs`. */
    @Synchronized fun hookEvent(ev: String = "work"): Long {
        val at = maxOf(System.currentTimeMillis(), lastAt + 1)
        lastAt = at
        append(eventsFile, "claude-remote-ev $ev ${b64(tmux)} $at 4242")
        return at
    }

    fun stopMarker(epochSec: Long = System.currentTimeMillis() / 1000) = append(notifyFile, "claude-remote-notify $tmux $epochSec")

    fun forget(name: String = tmux) {
        val iso = java.time.format.DateTimeFormatter.ISO_INSTANT.format(java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS))
        append(forgetFile, "[$iso] forget: $name (durable=1)")
    }

    fun jarvisAlert(id: String) = append(jarvisFile, "claude-remote-jarvis $id info ${System.currentTimeMillis()} ${b64("k5 $id")} -")

    fun touchSources() { for (x in listOf(eventsFile, notifyFile, jarvisFile, forgetFile)) if (!x.exists()) x.writeText("") }

    fun await(what: String, ms: Long = 30_000, cond: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!cond()) {
            check(System.nanoTime() < end) { "timed out ($ms ms): $what; phase=${phase()} owner=${owner()} crpUps=${crpUps.size} crpLines=${crpLines.get()}" }
            Thread.sleep(20)
        }
    }

    override fun close() {
        runCatching { layer.close() }
        runCatching { scope.cancel() }
        runCatching { session.disconnect() }
        runCatching { relay?.close() }
        if (ownsFixture) runCatching { fx.close() }
        CrpProcessState.resetForTest()
        CommFlags.resetForTest()
    }

    companion object {
        fun nowMs(): Long = System.nanoTime() / 1_000_000
    }
}
