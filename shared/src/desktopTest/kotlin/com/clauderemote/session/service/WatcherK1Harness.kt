package com.clauderemote.session.service

import com.clauderemote.model.SessionActivity
import com.clauderemote.session.TabManager
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.jcraft.jsch.FakeSession
import com.jcraft.jsch.WatcherScriptedExecChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList

/**
 * B2b K1 harness (C2): the real [NotificationService] with its real watcher loop, the real reducer and Jarvis hub, and
 * only the transport faked: every `exec` channel the loop opens is a [WatcherScriptedExecChannel] the test feeds. Records
 * every side effect the loop has (activity, alerts, hook sink, bootstrap, `hookActiveSessions` over time, Jarvis lease
 * edges). The same harness runs the same assertions on the K2 sink seam and on the K4 route (`cmp`, KCT-6): it touches
 * only what the loop does, never how it is built.
 */
internal class WatcherK1Harness(
    val hooksOn: Boolean = true,
    /** session id → tmux name, registered in this order. */
    val sessions: List<Pair<String, String>> = listOf("sess-1" to "claude-server-k1"),
    /** Real delay inside `connect` of the n-th channel (0 when absent). */
    private val connectDelaysMs: List<Long> = emptyList(),
    /** Builds the n-th channel when the delay list is not enough (K2 tests: gates, stalled disconnects). */
    private val newChannel: ((Int) -> WatcherScriptedExecChannel)? = null,
    /** The device's wall clock as the service reads it (B2b K2 seam); the real one unless a test moves it. */
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    /** The CRP streams side (K4); null = none, as in production until the layer binds it. */
    private val streams: com.clauderemote.session.service.crp.layer.CrpStreamHost? = null,
) {
    val serverId = "srv-k1"
    val tabs = TabManager()
    val registry = ConnectionRegistry(ServerStorage(FakeKeyValueStore()), tabs)
    val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    val channels = CopyOnWriteArrayList<WatcherScriptedExecChannel>()
    val activity: MutableList<Pair<String, SessionActivity>> = Collections.synchronizedList(mutableListOf())
    val needs: MutableList<Pair<String, NotifyKind>> = Collections.synchronizedList(mutableListOf())
    val hookCalls: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val bootstrapCalls: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val edges: MutableList<JarvisLeaseEdge> = Collections.synchronizedList(mutableListOf())
    val answers: MutableList<StopAnswer> = Collections.synchronizedList(mutableListOf())
    /** Every distinct value of `hookActiveSessions`, in order. */
    val activeTimeline: MutableList<Set<String>> = Collections.synchronizedList(mutableListOf())

    @Volatile var hubNow = 1_900_000_000_000L
    val hub = JarvisAlertHub { hubNow }.also {
        it.sink = object : JarvisAlertSink {
            override fun onAlert(alert: JarvisAlert, feed: JarvisFeed) {}
            override fun onCleared() {}
            override fun onLeaseChanged(edge: JarvisLeaseEdge) { edges += edge }
        }
    }

    private val session = FakeSession(channels = {
        val n = channels.size
        (newChannel?.invoke(n) ?: WatcherScriptedExecChannel(connectDelaysMs.getOrElse(n) { 0L })).also { channels += it }
    })

    val service: NotificationService

    init {
        CommFlags.resetForTest()
        if (!hooksOn) CommFlags.set(CommFlags.Raw(hooks = false))
        registry.execChannels = UngatedExecChannels { session }
        registry.bootstrap = object : ServerBootstrap {
            override suspend fun ensure(serverId: String) { bootstrapCalls += "ensure" }
            override fun invalidate(serverId: String) { bootstrapCalls += "invalidate" }
            override suspend fun refreshFlags(serverId: String) {}
        }
        service = NotificationService(
            scope = scope, registry = registry, tabManager = tabs, isBackground = { false },
            updateActivity = { id, a -> activity += id to a },
            lastAssistantEntry = { null }, entriesOf = { emptyList() }, streamOrNull = { null },
            onNeedsInput = { id, kind, _, _, _, _ -> needs += id to kind },
            jarvis = hub, wallClock = wallClock, streams = { streams },
        )
        service.hookSink = object : HookEventSink {
            override fun onActivity(serverId: String, tmuxName: String, atMs: Long) { hookCalls += "activity $tmuxName" }
            override fun onClaudeWorking(serverId: String, tmuxName: String, working: Boolean) { hookCalls += "working $tmuxName $working" }
            override fun onCheckUuid(serverId: String, tmuxName: String) { hookCalls += "uuid $tmuxName" }
            override fun onCheckClosed(serverId: String, tmuxName: String, delayMs: Long) { hookCalls += "closed $tmuxName" }
            override fun onNotify(serverId: String, tmuxName: String, kind: String, text: String?) { hookCalls += "notify $tmuxName $kind" }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { service.stopAnswers.collect { answers += it } }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            service.hookActiveSessions.collect { v -> if (activeTimeline.lastOrNull() != v) activeTimeline += v }
        }
    }

    /** Registers [sessions] (the first one starts the loop). */
    fun start() { for ((id, tmux) in sessions) service.startNotifyWatcher(id, tmux, serverId) }

    fun close() { scope.cancel(); CommFlags.resetForTest() }

    /** The n-th channel, waited for (the loop opens it on its own coroutine). */
    fun channel(n: Int = 0, ms: Long = 5_000): WatcherScriptedExecChannel {
        waitUntil(ms, "channel #$n opened and connected") { channels.size > n && channels[n].isConnected }
        return channels[n]
    }

    /** True while the loop has published itself live: every registered session is hook-active. */
    fun active(): Set<String> = service.hookActiveSessions.value

    /**
     * Whether Jarvis' hub thinks this server's tail is connected, read through the only door it has: a fresh heartbeat
     * raises the lease edge, which carries `watcherConnected`; a lapse then puts the lease back, so it can be asked again.
     */
    fun jarvisWatcherUp(): Boolean {
        edges.clear()
        hubNow += 10 * 60_000L
        hub.onLine(serverId, "claude-remote-jarvis hb $hubNow", 0L)
        val up = edges.single { it.alive }.watcherConnected
        hubNow += JarvisAlertHub.LEASE_MS + 1
        hub.tick()
        edges.clear()
        return up
    }

    /** Whether the hub holds this server's tail as connected, read without moving its clock (unlike [jarvisWatcherUp]). */
    fun jarvisTold(): Boolean {
        val f = JarvisAlertHub::class.java.getDeclaredField("watcherUp").also { it.isAccessible = true }
        return synchronized(hubLock()) { serverId in (f.get(hub) as Set<*>) }
    }

    private fun hubLock(): Any = JarvisAlertHub::class.java.getDeclaredField("lock").also { it.isAccessible = true }.get(hub)

    fun b64(s: String): String = java.util.Base64.getEncoder().encodeToString(s.toByteArray())

    /** A v2 hook line of [tmux] stamped [atMs] on the SERVER's clock. */
    fun hookLine(ev: String, atMs: Long, tmux: String = sessions.first().second, extra: String = ""): String =
        "claude-remote-ev $ev ${b64(tmux)} $atMs 4242" + if (extra.isEmpty()) "" else " " + b64(extra)

    fun stopLine(epochSec: Long, tmux: String = sessions.first().second) = "claude-remote-notify $tmux $epochSec"

    fun clockLine(epochSec: Long) = "claude-remote-clock $epochSec"

    fun waitUntil(ms: Long, what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (cond()) return
            Thread.sleep(10)
        }
        throw AssertionError("timed out waiting for $what")
    }

    /** Nothing more may happen in [ms]: [cond] must stay false. */
    fun stays(ms: Long, what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (cond()) throw AssertionError("unexpected: $what")
            Thread.sleep(10)
        }
    }
}
