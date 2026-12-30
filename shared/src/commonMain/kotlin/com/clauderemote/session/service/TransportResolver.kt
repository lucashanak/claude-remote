package com.clauderemote.session.service

import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.SshServer
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TAG = "SessionOrchestrator"

/**
 * Tailscale / Cloudflare / direct transport selection + connection labels.
 * Extracted verbatim from SessionOrchestrator: the state, timing, ordering,
 * locking and atomic map operations are unchanged — a pure move so the public
 * API and runtime behavior stay identical.
 */
internal class TransportResolver(
    private val scope: CoroutineScope,
    private val registry: ConnectionRegistry,
    private val probeDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Monotonic ms (stands still in deep sleep): the decision deadline, the freeze detection and the cache TTL. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Runs on in deep sleep: the cache TTL must hold by it too. */
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val probeBanner: suspend (host: String, port: Int, onSocket: (java.io.Closeable) -> Unit) -> String? =
        { host, port, onSocket -> sshBannerProbe(host, port, onSocket) },
) {
    // Human-readable "how am I connected" label per session, e.g. "Tailscale · Mosh"
    // or "Cloudflare · SSH". Surfaced as a chip in the chat status bar so the
    // active transport + protocol is glanceable (the choice is otherwise only in
    // the device log). Set on each (re)connect, cleared on disconnect.
    private val _connectionLabels = kotlinx.coroutines.flow.MutableStateFlow<Map<String, String>>(emptyMap())
    val connectionLabels: kotlinx.coroutines.flow.StateFlow<Map<String, String>> = _connectionLabels

    /** Compute + publish the connection label from the resolved endpoint. */
    fun setConnectionLabel(
        sessionId: String,
        effective: com.clauderemote.model.SshServer,
        original: com.clauderemote.model.SshServer,
        proto: String,
    ) {
        setConnectionLabel(sessionId, ExecTransportPolicy.viaOf(original, effective), proto)
    }

    /** [via]: `ExecTransportPolicy.VIA_*`. */
    fun setConnectionLabel(sessionId: String, via: String, proto: String) {
        val transport = when (via) {
            ExecTransportPolicy.VIA_CF -> "Cloudflare"
            ExecTransportPolicy.VIA_TS -> "Tailscale"
            else -> "Direct"
        }
        _connectionLabels.update { it + (sessionId to "$transport · $proto") }
    }

    /**
     * Resolve a server's configured [ServerTransport] into the EFFECTIVE server
     * actually handed to the connection layer. AUTO prefers Tailscale when its
     * host is set and reachable (a quick TCP probe over the system VPN), else
     * falls back to the Cloudflare path — so a Starlink user with the Tailscale
     * VPN up gets the roaming-resilient path automatically, and anyone without
     * it still connects over CF. Resolved fresh on every (re)connect so the best
     * path is re-picked after a drop.
     */
    // AUTO transport: after a failed connect over Tailscale we prefer Cloudflare
    // for this long, so a flaky / unreachable tailnet path can't trap sessions in
    // a reconnect storm. It self-heals back to Tailscale once the cooldown lapses
    // and a connect succeeds. Keyed by server id.
    private val tailscaleCooldownUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    // 20 s, armed only after TWO consecutive failures. The old one-strike 60 s
    // ban meant a single slow KEX during a network blip downgraded the whole
    // server to Cloudflare for a minute — every minute, on a flaky link. Two
    // strikes tolerate the transient; 20 s still breaks probe/fail loops.
    private val TS_COOLDOWN_MS = 20_000L
    private val tailscaleFailStreak = java.util.concurrent.ConcurrentHashMap<String, Int>()

    // AUTO resolution cached per server for a short TTL: a reconnect wave used
    // to run the TS probe independently per session, straddling the cooldown
    // window — half the tabs landed on 100.x, half on CF (split-brain, two
    // transport pools to one box, extra KEX churn). One probe per wave.
    // A wave can still split when the probe takes longer than [DECIDE_AFTER_MS]: the tabs that
    // gave up are on Cloudflare, later ones take the probe's answer. Channels are counted per
    // transport (pool key host/port/proxy/role), so a split costs transports, not the accounting.
    //
    // Only real answers are cached (never "still probing"), and a cooldown or a missing Tailscale host.
    // [probeFailed]: the decision is Cloudflare because the probe failed. The exec transport does not take
    // such an entry from the cache (dávka B, F2): the probe ran on a network edge (1-2 ms after onAvailable)
    // and a second look is cheap, while a wrong "Cloudflare" there used to stick for the transport's whole life.
    private class ResolvedTransport(val at: Long, val wallAt: Long, val eff: com.clauderemote.model.SshServer, val probeFailed: Boolean)
    private val resolvedTransportCache = java.util.concurrent.ConcurrentHashMap<String, ResolvedTransport>()
    private val RESOLVE_TTL_MS = 10_000L

    /** When the last new network came ([clock]): the exec transport, which asks because of it, takes no older decision. */
    @Volatile private var availableAt = Long.MIN_VALUE

    /**
     * How long a caller of AUTO waits for the probe before it takes Cloudflare (dávka Q0a), counted from its own
     * arrival. From the phone log (9.-24. 12.): first attempt median 38 ms, p99 1 251 ms (a lost SYN retransmitted
     * after 1 s); an attempt refused at once and repeated after the 1.5 s pause ends at about 1.6 s.
     */
    private val DECIDE_AFTER_MS = 1_800L
    /** A probe discarded under a waiting caller starts its 1.8 s over, but no caller waits longer than this in all. */
    private val DECIDE_CAP_MS = 3_600L
    /** The wait is cut into slices; one that takes this much longer than planned means the process was frozen. */
    private val DECIDE_SLICE_MS = 200L
    private val FROZEN_GAP_MS = 1_000L
    /** A burst of "network available" must not discard the probe the previous one has just started. */
    private val YOUNG_PROBE_MS = 300L

    private enum class Answer { DIRECT, NO_ANSWER, DISCARDED }

    /**
     * The one running probe of a server. It belongs to the resolver, not to the caller that started it. It is current
     * while it is in [probes]; one taken out (network change, Tailscale failure) says nothing and caches nothing.
     */
    private class Probe(val startedAt: Long) {
        val answer = CompletableDeferred<Answer>()
        var job: Job? = null
        /** Guarded by [lock], as is [missed]. */
        var socket: java.io.Closeable? = null
        /** A caller went to Cloudflare without waiting for the answer. */
        var missed = false
    }
    private val probes = HashMap<String, Probe>()
    /** Guards [probes], the strikes and cooldowns, and every write of [resolvedTransportCache]. */
    private val lock = Any()

    private fun isTailscaleEffective(
        server: com.clauderemote.model.SshServer,
        eff: com.clauderemote.model.SshServer,
    ): Boolean = server.hasTailscale && !eff.useCloudflareProxy && eff.host == server.tailscaleHost

    private fun isCloudflareEffective(
        eff: com.clauderemote.model.SshServer,
    ): Boolean = eff.useCloudflareProxy

    /** Record a connect outcome so AUTO can avoid a dead Tailscale path. */
    fun noteConnectResult(
        server: com.clauderemote.model.SshServer,
        eff: com.clauderemote.model.SshServer,
        ok: Boolean,
    ) {
        if (!isTailscaleEffective(server, eff)) return
        // ok=true is NOT "healthy" — clearing the streak here let every
        // connect-then-instant-death cycle wipe the previous strike before
        // the death could be recorded, so the 2-strike cooldown could only
        // ever arm by the accident of two sessions dying in the same instant
        // (observed in the field: "strike 1/2" logged seven times in a row).
        // The streak is only cleared once a connection PROVES it survives
        // past the early-death window — see recordConnectSuccess's delayed
        // confirm. A connect failure still counts immediately.
        if (!ok) recordTailscaleFailure(server)
    }

    // V8 (dávka B): the tabs of ONE shared transport report its death within milliseconds, one onConnectionLost each;
    // every one used to be a strike, so a single death armed the 20 s cooldown at once (11:00:28: "failed 2×, 3×, 4×,
    // 5×" within 10 ms). Now one transport's death is at most one strike: a tab whose transport struck in the last
    // TS_STRIKE_DEBOUNCE_MS adds nothing. Two DIFFERENT transports dying together are still two strikes (a strike also
    // for a LAN death stays: the strike rule itself is unchanged, F3 waits for F4's causes).
    private val TS_STRIKE_DEBOUNCE_MS = 1_000L
    /** server id -> (transport identity -> time of its strike). Identity hash codes: no dead jsch session is kept alive. */
    private val lastTsStrikeByTransport = java.util.concurrent.ConcurrentHashMap<String, MutableMap<Int, Long>>()

    /** True when [transport] (null = unknown: one key per server) struck within the debounce window; else records it. */
    private fun tsStrikeDebounced(serverId: String, transport: Any?): Boolean {
        val now = System.currentTimeMillis()
        val key = transport?.let { System.identityHashCode(it) } ?: 0
        val seen = lastTsStrikeByTransport.getOrPut(serverId) { java.util.HashMap() }
        synchronized(seen) {
            seen.values.removeAll { now - it >= TS_STRIKE_DEBOUNCE_MS }
            if (seen.containsKey(key)) return true
            seen[key] = now
            return false
        }
    }

    /** One TS strike; two consecutive strikes arm the cooldown. Fed by both
     *  CONNECT failures and post-connect EARLY DEATHS (see below). */
    private fun recordTailscaleFailure(server: com.clauderemote.model.SshServer) {
        // A TS failure means the cached AUTO decision is wrong — drop it so
        // the next resolve re-decides instead of re-serving TS from cache.
        val streak = synchronized(lock) {
            resolvedTransportCache.remove(server.id)
            // a probe that started before this failure is older news than the failure
            discardProbe(server.id)
            val streak = (tailscaleFailStreak[server.id] ?: 0) + 1
            tailscaleFailStreak[server.id] = streak
            if (streak >= 2) tailscaleCooldownUntil[server.id] = System.currentTimeMillis() + TS_COOLDOWN_MS
            streak
        }
        if (streak >= 2) {
            FileLogger.log(TAG, "Tailscale failed ${streak}× for ${server.name} — using Cloudflare for ${TS_COOLDOWN_MS / 1000}s")
        } else {
            FileLogger.log(TAG, "Tailscale failed for ${server.name} (strike $streak/2)")
        }
    }

    // A Tailscale transport that CONNECTS fine but dies seconds later (bad
    // tunnel path: DERP relay choking on the tmux-redraw burst, MTU blackhole
    // through a subnet router, …) used to loop forever: the successful connect
    // cleared the strike streak, the instant death never counted as a failure,
    // and AUTO re-picked TS every ~2 s. Deaths within this window of a connect
    // now count as TS strikes so the existing 2-strike cooldown breaks the
    // loop and falls back to Cloudflare.
    private val TS_EARLY_DEATH_MS = 30_000L
    private val lastConnectAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val lastConnectTsEffective = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val lastConnectCfEffective = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    /**
     * When the first tab connected on each shared transport (its jsch session), keyed by identity, weakly: the transport's
     * age for metric M7 (review B-3 kod L4), which counts a TS transport that died YOUNG, not a young tab on an old one.
     */
    private val transportFirstConnectAt = java.util.Collections.synchronizedMap(java.util.WeakHashMap<Any, Long>())
    @Volatile private var lastNetworkTeardownAt = 0L

    // ── Cloudflare early-death brake ────────────────────────────────────
    // The Tailscale brake above breaks its loop by SWITCHING transport
    // (cooldown → fall back to Cloudflare). Cloudflare has nowhere to fall
    // back to — it IS the last-resort path — so a CF connection that
    // connects then dies almost instantly (the tmux-attach redraw burst
    // PMTUD-blackholing the just-opened tunnel) had NO brake at all:
    // autoReconnect's attempt-1 zero backoff refires immediately and the
    // session spins connect→die→connect forever, draining the battery. We
    // can't switch away, so instead we count these fast spin-deaths per
    // server and hand autoReconnect a reconnect-delay FLOOR once CF is
    // provably spinning — turning the tight loop into a gentle escalating
    // retry while still reconnecting a genuine single handover instantly.
    //
    // ONLY a FAST death counts (< CF_SPIN_DEATH_MS): a connection that lived
    // several seconds before dying is an occasional handover on an otherwise
    // usable link, not a battery-draining spin — flooring it would make a
    // link that drops every ~20 s but works between drops pay a needless
    // reconnect delay every time. The streak self-heals via lazy time-decay
    // (see cfEarlyDeathBackoffMs): once no spin-death has landed for
    // CF_STREAK_DECAY_MS the flap is over and reconnects go instant again.
    private val CF_SPIN_DEATH_MS = 8_000L
    private val CF_STREAK_DECAY_MS = 30_000L
    private val cfFailStreak = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val CF_STRIKE_DEBOUNCE_MS = 1_000L
    private val lastCfStrikeAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Record a successful connect for early-death attribution. */
    fun recordConnectSuccess(
        sessionId: String,
        server: com.clauderemote.model.SshServer,
        eff: com.clauderemote.model.SshServer,
        /** The shared transport the tab connected on (default: looked up in the registry), null when unknown. */
        transport: Any? = transportOf(sessionId),
    ) {
        val connectEpoch = System.currentTimeMillis()
        lastConnectAt[sessionId] = connectEpoch
        if (transport != null) transportFirstConnectAt.putIfAbsent(transport, connectEpoch)
        val tsEffective = isTailscaleEffective(server, eff)
        lastConnectTsEffective[sessionId] = tsEffective
        lastConnectCfEffective[sessionId] = isCloudflareEffective(eff)
        // Note: the CF strike streak is NOT cleared here — it self-heals via
        // lazy time-decay in cfEarlyDeathBackoffMs (no spin-death for
        // CF_STREAK_DECAY_MS ⇒ reset). That decays even on a link that never
        // reaches a full 30 s of uninterrupted uptime, which the delayed-
        // confirm gate the TS path uses below would not.
        if (tsEffective) {
            // Clear the TS strike streak only once THIS connection proves it
            // survives past the early-death window — not at connect time (see
            // noteConnectResult). Superseded by a newer connect (lastConnectAt
            // moved on) or already dead (isConnected false) ⇒ no-op; the death
            // was already counted by maybeCountTsEarlyDeath.
            scope.launch {
                kotlinx.coroutines.delay(TS_EARLY_DEATH_MS)
                if (lastConnectAt[sessionId] == connectEpoch && registry.ssh(sessionId)?.isConnected == true) {
                    clearStrikes(server.id)
                }
            }
        }
        // Fire-and-forget RTT sample the instant a TS connect succeeds, BEFORE
        // the tmux-attach burst that's been killing the transport — the
        // regular 15 s latency loop never gets a turn when a session is dying
        // every ~2 s. A round-trip of tens-hundreds of ms points at a DERP
        // relay hop (e.g. double-CGNAT hole-punch failure); low single-digit
        // ms points at a direct LAN path (rule out relay, look at MTU/offload
        // on the gateway instead). Bounded 3 s so a hung probe can't delay the
        // real tmux attach that follows.
        if (tsEffective) {
            scope.launch {
                try {
                    val sshSession = registry.ssh(sessionId)?.getSession() ?: return@launch
                    val start = System.currentTimeMillis()
                    execReadWithWatchdog(sshSession, "echo pong", totalMs = 3_000)
                    FileLogger.log(TAG, "TS pre-attach RTT for $sessionId: ${System.currentTimeMillis() - start}ms")
                } catch (e: Exception) {
                    FileLogger.log(TAG, "TS pre-attach RTT probe failed for $sessionId: ${e.message}")
                }
            }
        }
    }

    /** From onConnectionLost: count a fresh-connection death on the TS path
     *  as a TS strike — unless WE tore the transport down (network change).
     *  [transport] = the shared transport the tab rode (its jsch session), so all tabs of one dying transport are one
     *  strike (see [tsStrikeDebounced]); the default looks it up, null when unknown. */
    fun maybeCountTsEarlyDeath(session: ClaudeSession, transport: Any? = transportOf(session.id)) {
        val at = lastConnectAt[session.id] ?: return
        if (lastConnectTsEffective[session.id] != true) return
        val now = System.currentTimeMillis()
        if (now - at > TS_EARLY_DEATH_MS) return
        if (now - lastNetworkTeardownAt < 5_000) return
        // " on <server> transport=<id>": metric M7 counts TS transports that died young, so it tells the per-tab lines of one
        // transport from those of another by this id (V13, dávka B kolo 3); the id is the debounce key below, left out when unknown.
        // " transport_age=<ms>": how long the transport itself lived (from its first tab's connect, review B-3 kod L4): M7's
        // "young" is the transport's age; the strike rule stays on the tab's age, as before
        val id = transport?.let { " transport=" + Integer.toHexString(System.identityHashCode(it)) } ?: ""
        val age = transport?.let { transportFirstConnectAt[it] }?.let { " transport_age=${now - it}ms" } ?: ""
        FileLogger.log(TAG, "Tailscale transport died ${now - at}ms after connect for ${session.id} on ${session.server.name}$id$age")
        if (tsStrikeDebounced(session.server.id, transport)) return
        recordTailscaleFailure(session.server)
    }

    /** The shared transport (jsch session) [sessionId]'s tab rides; still set while its onConnectionLost runs. */
    private fun transportOf(sessionId: String): Any? = try { registry.ssh(sessionId)?.getSession() } catch (_: Throwable) { null }

    /**
     * A SERVER-level early death: the exec transport (not a tab) died [lifetimeMs] after it came
     * up (or failed to connect, lifetime 0). Feeds the same 2-strike TS→CF cooldown the tabs use.
     * Only a Tailscale endpoint strikes (Cloudflare is the last resort, there is nowhere to fall
     * back to), only a young one, and never one we tore down ourselves for a network change.
     */
    fun noteServerEarlyDeath(
        server: com.clauderemote.model.SshServer,
        eff: com.clauderemote.model.SshServer,
        lifetimeMs: Long,
    ) {
        if (!isTailscaleEffective(server, eff)) return
        if (lifetimeMs >= TS_EARLY_DEATH_MS) return
        if (System.currentTimeMillis() - lastNetworkTeardownAt < 5_000) return
        FileLogger.log(TAG, "Tailscale exec transport died ${lifetimeMs}ms after connect for ${server.name}")
        recordTailscaleFailure(server)
    }

    /**
     * The server's exec transport stayed up past the early-death window: the Tailscale path is proven
     * (the same confirmation a tab gives after 30 s), so the strike streak and any cooldown start over.
     */
    fun noteServerTransportStable(
        server: com.clauderemote.model.SshServer,
        eff: com.clauderemote.model.SshServer,
    ) {
        if (!isTailscaleEffective(server, eff)) return
        clearStrikes(server.id)
    }

    private fun clearStrikes(serverId: String) = synchronized(lock) {
        tailscaleCooldownUntil.remove(serverId)
        tailscaleFailStreak.remove(serverId)
    }

    /** One CF strike, fed by post-connect EARLY DEATHS on the Cloudflare path. */
    private fun recordCloudflareEarlyDeath(server: com.clauderemote.model.SshServer) {
        // Shells share a transport (SHELLS_PER_TRANSPORT), so one transport
        // death fires onConnectionLost for several sessions within
        // milliseconds. Debounce so a single death WAVE counts as one strike,
        // not one-per-tab — else a multi-tab user driving through a genuine
        // single handover would inflate the streak to the cap and eat the full
        // 15 s floor on a link that has actually already recovered.
        val now = System.currentTimeMillis()
        if (now - (lastCfStrikeAt[server.id] ?: 0L) < CF_STRIKE_DEBOUNCE_MS) return
        lastCfStrikeAt[server.id] = now
        val streak = (cfFailStreak[server.id] ?: 0) + 1
        cfFailStreak[server.id] = streak
        FileLogger.log(TAG, "Cloudflare transport early-death for ${server.name} (strike $streak)")
    }

    /** From onConnectionLost: count a fresh-connection death on the CF path so
     *  the next reconnect can back off — unless WE tore the transport down.
     *  Only a FAST death (a spin) counts; a connection that lived several
     *  seconds is a benign occasional handover, not a battery-draining loop. */
    fun maybeCountCfEarlyDeath(session: ClaudeSession) {
        val at = lastConnectAt[session.id] ?: return
        if (lastConnectCfEffective[session.id] != true) return
        val now = System.currentTimeMillis()
        val lifetime = now - at
        if (lifetime > TS_EARLY_DEATH_MS) return
        if (now - lastNetworkTeardownAt < 5_000) return
        // Log every attributable death with its timing (matches the TS path) —
        // the ms-after-connect is what tells a redraw-burst kill (sub-second)
        // apart from a genuine handover (seconds+) in the field logs.
        FileLogger.log(TAG, "Cloudflare transport died ${lifetime}ms after connect for ${session.id}")
        if (lifetime > CF_SPIN_DEATH_MS) return // lived a while ⇒ not a spin, don't floor
        recordCloudflareEarlyDeath(session.server)
    }

    /** Reconnect-delay floor (ms) for the next attempt on this server's CF
     *  path. Zero until CF has spin-died TWICE in a row — so a genuine single
     *  handover still reconnects instantly — then escalates 1s→2s→4s→8s→15s
     *  cap to defuse a connect→die spin. Lazily time-decays: once no spin-death
     *  has landed for CF_STREAK_DECAY_MS the flap is deemed over and the streak
     *  resets to zero, restoring instant reconnect even on a link that never
     *  reaches a full uninterrupted uptime window. */
    fun cfEarlyDeathBackoffMs(server: com.clauderemote.model.SshServer): Long {
        val streak = cfFailStreak[server.id] ?: 0
        if (streak < 2) return 0L
        val lastStrike = lastCfStrikeAt[server.id] ?: 0L
        if (System.currentTimeMillis() - lastStrike > CF_STREAK_DECAY_MS) {
            cfFailStreak.remove(server.id)
            return 0L
        }
        return (1000L shl (streak - 2).coerceAtMost(4)).coerceAtMost(15_000L)
    }

    suspend fun resolveTransport(server: com.clauderemote.model.SshServer): com.clauderemote.model.SshServer =
        avoidRefusedRoute(server, resolveByReachability(server))

    /** A route refused for its host key is left for the server's other one, which is held to the same saved key. */
    private fun avoidRefusedRoute(
        server: com.clauderemote.model.SshServer,
        chosen: com.clauderemote.model.SshServer,
    ): com.clauderemote.model.SshServer {
        val pins = com.clauderemote.connection.HostKeyPins.current ?: return chosen
        fun refused(s: com.clauderemote.model.SshServer) = pins.blocked(server.id, s.host, s.port) != null
        if (server.transport == com.clauderemote.model.ServerTransport.CLOUDFLARE || !refused(chosen)) return chosen
        val other = if (chosen.host == server.host) server.forTransport(com.clauderemote.model.ServerTransport.TAILSCALE) else server
        return if (refused(other)) chosen else other
    }

    private suspend fun resolveByReachability(server: com.clauderemote.model.SshServer): com.clauderemote.model.SshServer {
        // Fixed CLOUDFLARE is deterministic — no probe, no cooldown to check.
        if (server.transport == com.clauderemote.model.ServerTransport.CLOUDFLARE) {
            return server.forTransport(server.transport)
        }
        // Fixed TAILSCALE still respects the cooldown. Pinning the transport
        // is "prefer Tailscale", not "Tailscale no matter what" — without this
        // a bad tunnel path (DERP relay dying on bursty traffic, e.g.) looped
        // the app on zero-backoff reconnects forever, because only AUTO's
        // branch ever consulted tailscaleCooldownUntil. Same safety net AUTO
        // gets: fall back to whatever the base server config represents
        // (normally Cloudflare) for the cooldown window, then retry TS.
        if (server.transport == com.clauderemote.model.ServerTransport.TAILSCALE) {
            val cooling = System.currentTimeMillis() < (tailscaleCooldownUntil[server.id] ?: 0L)
            if (cooling) {
                FileLogger.log(TAG, "Tailscale (pinned) cooling down for ${server.name} — using Cloudflare")
                return server.forTransport(com.clauderemote.model.ServerTransport.CLOUDFLARE)
            }
            return server.forTransport(com.clauderemote.model.ServerTransport.TAILSCALE)
        }
        // AUTO: one probe per server, shared by every session reconnecting in the same wave; its answer is cached.
        // The exec transport (ResolveForExec in its context) does not take a cached FAILED probe, see ResolvedTransport.
        val context = kotlinx.coroutines.currentCoroutineContext()
        val forExec = context[ResolveForExec] != null
        val suffix = if (forExec) " [exec]" else ""
        // Only a server with Cloudflare to fall back to is decided early; without it there is nothing to gain.
        val decides = server.useCloudflareProxy && context[ResolveFully] == null
        val entered = clock()
        var deadline = entered + DECIDE_AFTER_MS
        var cap = entered + DECIDE_CAP_MS
        var thawed = false
        var probe: Probe? = null
        while (true) {
            cached(server.id, forExec)?.let { return it }
            // Skip Tailscale entirely while cooling down from recent failures — no probe, straight to Cloudflare.
            val cooling = System.currentTimeMillis() < (tailscaleCooldownUntil[server.id] ?: 0L)
            if (cooling || !server.hasTailscale) {
                val eff = server.forTransport(com.clauderemote.model.ServerTransport.CLOUDFLARE)
                val first = synchronized(lock) {
                    (cached(server.id, forExec) == null).also { if (it) cacheDecision(server.id, eff, probeFailed = false) }
                }
                // F2: a Cloudflare decision used to leave no line at all
                val why = if (cooling) "cooling down" else "no tailscale host"
                if (first) FileLogger.log(TAG, "Transport for ${server.name}: CLOUDFLARE ($why)$suffix")
                return eff
            }
            val current = probeOf(server, suffix)
            // the one we waited for was discarded: the new one gets its own time, within the cap
            if (probe != null && current !== probe) deadline = minOf(clock() + DECIDE_AFTER_MS, cap)
            probe = current
            if (!decides) current.answer.await()
            while (!current.answer.isCompleted) {
                val slice = minOf(deadline - clock(), DECIDE_SLICE_MS)
                if (slice <= 0) break
                val before = clock()
                kotlinx.coroutines.withTimeoutOrNull(slice) { current.answer.await() }
                val gap = clock() - before - slice
                // Frozen (cached-app freezer): the probe stood still too, so the time starts over, once.
                if (gap > FROZEN_GAP_MS && !thawed) {
                    thawed = true
                    cap += gap
                    deadline = minOf(clock() + DECIDE_AFTER_MS, cap)
                }
            }
            if (!current.answer.isCompleted) {
                // null = it answered meanwhile; true = the first to give up on it, which logs the decision
                val first = synchronized(lock) {
                    if (current.answer.isCompleted) null else (!current.missed).also { current.missed = true }
                } ?: continue
                if (first) {
                    FileLogger.log(TAG, "Transport for ${server.name}: CLOUDFLARE (probe still running after ${clock() - entered}ms)$suffix")
                }
                return server.forTransport(com.clauderemote.model.ServerTransport.CLOUDFLARE)
            }
            when (current.answer.await()) {
                Answer.DIRECT -> return server.forTransport(com.clauderemote.model.ServerTransport.TAILSCALE)
                Answer.NO_ANSWER -> return server.forTransport(com.clauderemote.model.ServerTransport.CLOUDFLARE)
                Answer.DISCARDED -> Unit
            }
        }
    }

    /** Young enough by both clocks: [clock] stands still in deep sleep, [wallClock] can be set back. */
    private fun cached(serverId: String, forExec: Boolean): com.clauderemote.model.SshServer? =
        resolvedTransportCache[serverId]?.takeIf {
            clock() - it.at in 0 until RESOLVE_TTL_MS && wallClock() - it.wallAt in 0 until RESOLVE_TTL_MS &&
                !(forExec && (it.probeFailed || it.at < availableAt))
        }?.eff

    private fun cacheDecision(serverId: String, eff: com.clauderemote.model.SshServer, probeFailed: Boolean) {
        resolvedTransportCache[serverId] = ResolvedTransport(clock(), wallClock(), eff, probeFailed)
    }

    /** The running probe of [server], or a new one. The probe itself caches and logs its answer. */
    private fun probeOf(server: com.clauderemote.model.SshServer, suffix: String): Probe = synchronized(lock) {
        probes[server.id]?.takeIf { !it.answer.isCompleted }?.let { return@synchronized it }
        val probe = Probe(clock())
        probes[server.id] = probe
        probe.job = scope.launch(probeDispatcher) {
            val direct = tailscaleReachable(server, probe)
            val chosen = if (direct) com.clauderemote.model.ServerTransport.TAILSCALE
            else com.clauderemote.model.ServerTransport.CLOUDFLARE
            val eff = server.forTransport(chosen)
            val missed = synchronized(lock) {
                if (probes[server.id] !== probe) return@launch
                probes.remove(server.id)
                cacheDecision(server.id, eff, probeFailed = !direct)
                probe.missed
            }
            if (!direct) FileLogger.log(TAG, "Transport for ${server.name}: CLOUDFLARE (probe failed)$suffix")
            probe.answer.complete(if (direct) Answer.DIRECT else Answer.NO_ANSWER)
            // [late]: somebody already connected over Cloudflare; the next connect takes this one
            if (direct) logDirect(server, eff, if (missed) " [late]" else "")
        }.also { job ->
            // ended by anything, an Error included: nobody waits for it forever and the next resolve probes anew
            job.invokeOnCompletion { probe.answer.complete(Answer.NO_ANSWER) }
        }
        probe
    }

    private suspend fun logDirect(server: com.clauderemote.model.SshServer, eff: com.clauderemote.model.SshServer, suffix: String) {
        if (eff.host == server.host && eff.useCloudflareProxy == server.useCloudflareProxy) return
        // route=: which kind of path a NEW connection takes (a Tailscale endpoint reached over the
        // LAN with the VPN off is not a tunnel); read from the routing table, nothing is sent.
        // Off the caller's thread and bounded: a hostname may need a DNS lookup.
        // A blocking DNS lookup cannot be interrupted, so the probe runs detached and we only
        // wait for it for a bounded time; a slow lookup ends up as "unknown" and finishes on its own.
        val probe = scope.async(probeDispatcher) {
            com.clauderemote.connection.RouteKind.probe(eff.host, eff.port, eff.useCloudflareProxy)
        }
        val route = kotlinx.coroutines.withTimeoutOrNull(1_500) { probe.await() } ?: "unknown"
        FileLogger.log(TAG, "Transport for ${server.name}: TAILSCALE -> ${eff.host} (cf=${eff.useCloudflareProxy}) route=$route$suffix")
    }

    /**
     * Reachability probe of the Tailscale endpoint (system VPN route),
     * validated by READING THE SSH BANNER — a bare TCP SYN/ACK used to pass
     * even when sshd/KEX would stall, flapping AUTO between TS and CF.
     * Two attempts with a settle pause: on HyperOS the WireGuard tunnel is
     * routinely still re-handshaking at onResume, and the old single 2 s
     * probe fired exactly then — AUTO practically never picked Tailscale on
     * a phone that had just woken up.
     */
    private suspend fun tailscaleReachable(server: com.clauderemote.model.SshServer, probe: Probe): Boolean {
        repeat(2) { attempt ->
            // F2 (sonda A traceru): every attempt is logged — how long, and how it ended. The network type is not
            // logged: shared has no seam for it (MainActivity's callback owns NetworkCapabilities, B1).
            val t0 = System.nanoTime()
            val outcome = probeBanner(server.tailscaleHost, server.port) { socket ->
                synchronized(lock) {
                    probe.socket = socket
                    if (probe.answer.isCompleted) runCatching { socket.close() }
                }
            }
            val ms = (System.nanoTime() - t0) / 1_000_000
            if (probe.answer.isCompleted) {
                // not an attempt line: its outcome is our own close, it says nothing about the path
                FileLogger.log(TAG, "Transport probe ${server.name} abandoned")
                return false
            }
            FileLogger.log(TAG, "Transport probe ${server.name} ${server.tailscaleHost}:${server.port} attempt ${attempt + 1}/2 " +
                if (outcome == null) "ok after ${ms}ms" else "failed after ${ms}ms: $outcome")
            if (outcome == null) return true
            if (attempt == 0) kotlinx.coroutines.delay(1_500) // let WG finish its handshake
        }
        return false
    }

    /** Takes the server's probe out, closes its socket and sends its waiters to start over. Called under [lock]. */
    private fun discardProbe(serverId: String) {
        val probe = probes.remove(serverId) ?: return
        probe.answer.complete(Answer.DISCARDED)
        probe.job?.cancel()
        runCatching { probe.socket?.close() }
    }

    /** Mark a self-initiated network teardown so post-teardown deaths don't
     *  count as Tailscale early-death strikes. */
    fun markNetworkTeardown() { lastNetworkTeardownAt = System.currentTimeMillis() }

    /** The network is gone: drop the cached AUTO decision of all servers and the probes running on it. */
    fun clearResolvedCache() = synchronized(lock) {
        probes.keys.toList().forEach(::discardProbe)
        resolvedTransportCache.clear()
    }

    /**
     * A default network appeared, possibly without the old one being reported lost (mobile data, then Wi-Fi): what a
     * probe could not reach a moment ago may be reachable now. A direct decision stays.
     */
    fun onNetworkAvailable(): Unit = synchronized(lock) {
        availableAt = clock()
        probes.filterValues { clock() - it.startedAt >= YOUNG_PROBE_MS }.keys.toList().forEach(::discardProbe)
        resolvedTransportCache.values.removeIf { it.probeFailed }
    }

    /** Drop a disconnected session's early-death connect attribution. */
    fun clearConnectData(sessionId: String) {
        lastConnectAt.remove(sessionId)
        lastConnectTsEffective.remove(sessionId)
        lastConnectCfEffective.remove(sessionId)
    }

    /** Drop a disconnected session's connection label. */
    fun clearConnectionLabel(sessionId: String) { _connectionLabels.update { it - sessionId } }
}

/**
 * Marks a resolve made for the EXEC transport (its supervisor runs [TransportResolver.resolveTransport] inside
 * `withContext(ResolveForExec)`). The resolver's signature is the orchestrator's `resolve` lambda and B2 does not touch
 * the orchestrator (dávka B, contract K-B2), so the purpose travels in the coroutine context. Effect: a cached decision
 * that came from a FAILED probe is not served to the exec transport; it probes again (or joins the running probe).
 */
internal object ResolveForExec : kotlin.coroutines.CoroutineContext.Element, kotlin.coroutines.CoroutineContext.Key<ResolveForExec> {
    override val key: kotlin.coroutines.CoroutineContext.Key<*> get() = this
}

/**
 * With [ResolveForExec]: the resolve waits for the probe's own answer instead of taking Cloudflare at the deadline.
 * For the exec transport's reroute probe, which runs detached and only asks whether the direct path is back.
 */
internal object ResolveFully : kotlin.coroutines.CoroutineContext.Element, kotlin.coroutines.CoroutineContext.Key<ResolveFully> {
    override val key: kotlin.coroutines.CoroutineContext.Key<*> get() = this
}

/** null = the SSH banner arrived; otherwise why not. Blocking, bounded by 3.5 s connect + 3 s read. */
private fun sshBannerProbe(host: String, port: Int, onSocket: (java.io.Closeable) -> Unit): String? = try {
    java.net.Socket().use { s ->
        onSocket(s)
        s.connect(java.net.InetSocketAddress(host, port), 3_500)
        s.soTimeout = 3_000
        // sshd sends "SSH-2.0-…" immediately; any byte proves a
        // live, responsive daemon behind the route.
        if (s.getInputStream().read() > 0) null else "no banner"
    }
} catch (e: Exception) {
    "${e.javaClass.simpleName}: ${e.message}"
}
